package org.usvm.ts.pbt.fastcheck

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import org.usvm.ts.pbt.FastCheckDiagnosticCode
import org.usvm.ts.pbt.backend.BranchCoverage
import org.usvm.ts.pbt.backend.CoverageDiagnostic
import org.usvm.ts.pbt.backend.CoverageProvenance
import org.usvm.ts.pbt.backend.CoverageScope
import org.usvm.ts.pbt.backend.PropertyCoverageArtifact
import org.usvm.ts.pbt.backend.PropertyRunResult
import org.usvm.ts.pbt.backend.SourceRange
import org.usvm.ts.pbt.backend.StatementCoverage
import org.usvm.ts.pbt.coverage.CoverageArtifactException
import org.usvm.ts.pbt.coverage.IstanbulCoverageContext
import org.usvm.ts.pbt.coverage.decodeIstanbulCoverageReport
import org.usvm.ts.pbt.coverage.inspectRawV8SourceMapDiagnostics
import org.usvm.ts.pbt.coverage.mergeCoverageDiagnostics
import org.usvm.ts.pbt.manifest.PropertyManifestJson
import org.usvm.ts.pbt.model.PropertyId
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.Path

/** Prepared c8 invocation and the temporary artifacts produced by one property run. */
internal class FastCheckCoverageSession private constructor(
    private val nodeExecutable: String,
    private val adapterEntryPoint: Path,
    private val request: FastCheckExecutionRequest,
    private val runtimeVersion: String,
    private val workspace: CoverageWorkspace,
    private val remainingMillis: (() -> Long)?,
) : AutoCloseable {
    val adapterCommand: List<String>
        get() = buildList {
            add(nodeExecutable)
            add(workspace.c8EntryPoint.toString())
            add("--config=${workspace.configPath}")
            add("--reporter=json")
            add("--reports-dir=${workspace.reportDirectory}")
            add("--temp-directory=${workspace.rawDirectory}")
            add("--exclude-after-remap")
            add("--allowExternal")
            add("--exclude=__usvm_no_default_excludes__")
            val coverageRequest = requireNotNull(request.coverageRequest)
            if (coverageRequest.admittedOnly) {
                // Keep c8's default extensions and include tsx's other TypeScript module formats.
                for (extension in listOf("js", "cjs", "mjs", "jsx") + TYPESCRIPT_EXTENSIONS) {
                    add("--extension=.$extension")
                }
            }
            if (coverageRequest.includeUnexecutedSources) {
                add("--all")
                request.sourceRoots.forEach { sourceRoot -> add("--src=$sourceRoot") }
                coverageRequest.includePatterns.forEach { pattern ->
                    val include = Path.of(pattern)
                    if (include.isAbsolute) {
                        add("--include=$include")
                    } else {
                        request.sourceRoots.forEach { sourceRoot ->
                            add("--include=${Path.of(sourceRoot).resolve(include)}")
                        }
                    }
                }
            }
            if (CoverageScope.DEPENDENCIES in coverageRequest.scopes) {
                add("--exclude-node-modules=false")
            }

            val admittedWitness = request.witness?.mode == "replay" && coverageRequest.admittedOnly
            val directBootstrap = admittedWitness && Files.isExecutable(ENV_COMMAND)
            if (directBootstrap) {
                // As in coverage-launcher, disable the native exit collector before the fresh isolate starts.
                add(ENV_COMMAND.toString())
                add("NODE_V8_COVERAGE=")
                add("USVM_V8_COVERAGE_DIRECTORY=${workspace.rawDirectory}")
                add(nodeExecutable)
                add("--enable-source-maps")
                add(workspace.adapterRoot.resolve("dist/src/execution-coverage-bootstrap.js").toString())
            } else {
                add(nodeExecutable)
                add(workspace.adapterRoot.resolve("dist/src/coverage-launcher.js").toString())
            }
            add(adapterEntryPoint.toString())
        }

    fun attachTo(result: PropertyRunResult): PropertyRunResult {
        check(remainingMillis == null) { "Ordinary property runs require an unbounded coverage session" }
        val artifact = readArtifact()
        check(artifact is FastCheckOperationResult.Completed)

        return result.copy(coverage = artifact.value)
    }

    /** Keeps a completed property result usable when its secondary coverage collection cannot finish. */
    fun incompleteArtifact(message: String) = PropertyCoverageArtifact(
        backendId = FastCheckBackend.FAST_CHECK_BACKEND_ID,
        backendVersion = FastCheckRuntimeMetadata.fastCheckVersion,
        propertyId = PropertyId(request.manifest.propertyId),
        provenance = CoverageProvenance(
            collector = FastCheckRuntimeMetadata.coverageCollector,
            runtimeId = "node",
            runtimeVersion = runtimeVersion,
            sourceRoots = request.sourceRoots,
            request = requireNotNull(request.coverageRequest),
        ),
        files = emptyList(),
        diagnostics = listOf(
            CoverageDiagnostic(code = FastCheckDiagnosticCode.COVERAGE_COLLECTION_TIMEOUT, message = message),
        ),
    )

    fun readArtifact(): FastCheckOperationResult<PropertyCoverageArtifact> {
        val remaining = remainingMillis?.invoke()
        if (remaining != null && remaining <= 0) {
            return FastCheckOperationResult.TimedOut(
                message = "External witness deadline expired before reading coverage"
            )
        }

        val coverageRequest = requireNotNull(request.coverageRequest)
        val entryPointPaths = propertyEntryPointPaths()

        return try {
            val context = IstanbulCoverageContext(
                backendId = FastCheckBackend.FAST_CHECK_BACKEND_ID,
                backendVersion = FastCheckRuntimeMetadata.fastCheckVersion,
                propertyId = PropertyId(request.manifest.propertyId),
                sourceRoots = request.sourceRoots,
                propertyEntryPointPaths = entryPointPaths,
                adapterRoot = workspace.adapterRoot.toString(),
                runtimeVersion = runtimeVersion,
                collector = FastCheckRuntimeMetadata.coverageCollector,
                request = coverageRequest,
            )
            val finalArtifact = decodeIstanbulCoverageReport(
                reportPath = workspace.reportDirectory.resolve("coverage-final.json"),
                context = context,
            )
            val rawDiagnostics = inspectRawV8SourceMapDiagnostics(
                rawDirectory = workspace.rawDirectory,
                sourceRoots = request.sourceRoots,
            )
            val diagnostics = mergeCoverageDiagnostics(
                finalDiagnostics = finalArtifact.diagnostics,
                rawDiagnostics = rawDiagnostics,
            )

            val artifactWithDiagnostics = finalArtifact.copy(diagnostics = diagnostics)
            val typeScriptFiles = if (coverageRequest.admittedOnly) {
                finalArtifact.files.map { it.path }.filter(::isTypeScript)
            } else {
                emptyList()
            }
            val conversion = convertAdmittedStatements(typeScriptFiles)
            val coveredArtifact = if (typeScriptFiles.isEmpty()) {
                artifactWithDiagnostics
            } else {
                applyAdmittedStatementEvidence(artifactWithDiagnostics, conversion.failure)
            }

            val branchReport = if (coveredArtifact.files.isEmpty()) {
                FastCheckOperationResult.Completed(
                    value = RawBranchReport(files = emptyList(), diagnostics = emptyList()),
                )
            } else {
                convertBranches(conversion.branches)
            }
            val branchTimeout = branchReport as? FastCheckOperationResult.TimedOut
            val admittedInvocations = if (coverageRequest.admittedOnly) {
                readAdmittedInvocations(branchTimedOut = branchTimeout != null)
            } else {
                null
            }
            if (coverageRequest.admittedOnly && admittedInvocations == null && branchTimeout != null) {
                return branchTimeout
            }

            val artifact = coveredArtifact.copy(admittedInvocations = admittedInvocations)

            val withBranches = when (branchReport) {
                is FastCheckOperationResult.Completed -> appendExactBranches(artifact, branchReport.value)
                is FastCheckOperationResult.TimedOut -> artifact.copy(
                    files = artifact.files.map { file -> file.copy(branches = emptyList()) },
                    diagnostics = artifact.diagnostics + CoverageDiagnostic(
                        code = FastCheckDiagnosticCode.COVERAGE_COLLECTION_TIMEOUT,
                        message = "Exact TypeScript branch coverage unavailable: ${branchReport.message}",
                    ),
                )
            }
            FastCheckOperationResult.Completed(value = withBranches)
        } catch (error: CoverageArtifactException) {
            fail(
                code = error.diagnostic.code,
                message = error.diagnostic.message,
                path = error.diagnostic.path,
                cause = error,
            )
        }
    }

    private fun readAdmittedInvocations(branchTimedOut: Boolean): Int? {
        val count = try {
            Files.readString(workspace.rawDirectory.resolve("admitted-count.txt")).trim()
        } catch (error: IOException) {
            if (branchTimedOut) return null
            throw error
        }

        if (branchTimedOut) return count.toIntOrNull()?.takeIf { it >= 0 }
        return count.toInt()
    }

    private fun applyAdmittedStatementEvidence(
        artifact: PropertyCoverageArtifact,
        converterFailure: String?,
    ): PropertyCoverageArtifact {
        val evidence = readAdmittedStatementLines().groupBy { it.path }
        val diagnostics = artifact.diagnostics.toMutableList()
        val files = artifact.files.map { file ->
            val source = evidence[file.path]?.singleOrNull()
            val hasUnverifiedHits = file.statements.any { it.hits > 0 }
            if (!isTypeScript(file.path) || source == null && !hasUnverifiedHits) return@map file
            if (source == null || source.partial) {
                diagnostics += CoverageDiagnostic(
                    code = FastCheckDiagnosticCode.COVERAGE_STATEMENT_PARTIAL,
                    message = converterFailure
                        ?: "Some TypeScript statement lines have no unambiguous admitted-execution evidence",
                    path = file.path,
                )
            }

            // Istanbul's entries here are source lines. Keep their ranges and IDs,
            // but only use counts backed by a mapped statement in its own V8 scope.
            val statements = file.statements.mapNotNull { statement ->
                val hits = source?.hits?.get(statement.location.start.line) ?: return@mapNotNull null
                statement.copy(hits = hits)
            }

            // Reserve all of Istanbul's IDs even when ambiguous lines were dropped.
            val firstBodyId = (file.statements.maxOfOrNull { it.statementId } ?: -1) + 1
            val bodies = source?.inlineBodies.orEmpty().mapIndexed { index, body ->
                StatementCoverage(statementId = firstBodyId + index, location = body.location, hits = body.hits)
            }
            file.copy(statements = statements + bodies)
        }

        return artifact.copy(files = files, diagnostics = diagnostics)
    }

    private fun isTypeScript(path: String): Boolean =
        path.substringAfterLast('.', missingDelimiterValue = "") in TYPESCRIPT_EXTENSIONS

    private fun convertAdmittedStatements(sourceFiles: List<String>): StatementConversion {
        if (sourceFiles.isEmpty()) return StatementConversion()

        val input = workspace.rawDirectory.resolve("statement-inputs.ndjson")
        if (!Files.isRegularFile(input)) return StatementConversion()

        val timeoutMillis = remainingMillis?.invoke() ?: DEFAULT_STATEMENT_CONVERSION_TIMEOUT_MILLIS
        if (timeoutMillis <= 0) {
            return StatementConversion(failure = "Coverage deadline expired before TypeScript statement conversion")
        }

        // Share one TypeScript load only when the full remaining budget also fits the branch converter cap.
        val combine = request.witness?.mode == "replay" && timeoutMillis <= BRANCH_CONVERSION_TIMEOUT_MILLIS
        val converter = workspace.adapterRoot.resolve("dist/src/admitted-statement-converter.js")
        val command = listOf(nodeExecutable, converter.toString(), workspace.rawDirectory.toString())
        val transport = FastCheckProcessTransport(
            nodeExecutable = nodeExecutable,
            maxRequestBytes = MAX_BRANCH_REPORT_BYTES,
            maxStdoutBytes = if (combine) MAX_BRANCH_REPORT_BYTES else 1,
            maxStderrBytes = MAX_BRANCH_ERROR_BYTES,
            shutdownGraceMillis = BRANCH_SHUTDOWN_GRACE_MILLIS,
        )
        val result = try {
            transport.invokeWithResult(
                command = if (combine) command + request.sourceRoots else command,
                request = PropertyManifestJson.json.encodeToString(sourceFiles),
                timeoutMillis = timeoutMillis,
                reportedTimeoutMillis = timeoutMillis,
                description = "TypeScript statement converter",
            )
        } catch (error: FastCheckTransportException) {
            return StatementConversion(failure = "Cannot convert TypeScript statements: ${error.message}")
        }

        val output = when (result) {
            is FastCheckOperationResult.TimedOut -> return StatementConversion(failure = result.message)
            is FastCheckOperationResult.Completed -> result.value
        }
        if (output.exitCode != 0) {
            return StatementConversion(failure = "TypeScript statement conversion failed: ${output.stderr.trim()}")
        }

        // A separately packaged older adapter may accept the extra arguments but emit only statement lines.
        val hasBranches = combine && output.stdout.isNotBlank()
        val branches = if (hasBranches) decodeBranches(output.stdout) else null
        return StatementConversion(branches = branches)
    }

    private fun readAdmittedStatementLines(): List<AdmittedStatementLines> {
        val report = workspace.rawDirectory.resolve("admitted-statement-lines.ndjson")
        if (Files.isRegularFile(report)) {
            val records = mutableListOf<AdmittedStatementLines>()
            try {
                // Split on the ASCII line delimiter before decoding UTF-8. A truncated
                // multibyte character must only invalidate its own record.
                Files.newBufferedReader(report, Charsets.ISO_8859_1).useLines { lines ->
                    lines.mapNotNull(::decodeStatementLine).toCollection(records)
                }
            } catch (_: IOException) {
                // Retain records read before the I/O error.
            }
            return records
        }

        val legacyReport = workspace.rawDirectory.resolve("admitted-statement-lines.txt")
        return try {
            PropertyManifestJson.json.decodeFromString<List<AdmittedStatementLines>>(Files.readString(legacyReport))
        } catch (_: IOException) {
            emptyList()
        } catch (_: SerializationException) {
            emptyList()
        }
    }

    private fun decodeStatementLine(line: String): AdmittedStatementLines? {
        return try {
            val bytes = ByteBuffer.wrap(line.toByteArray(Charsets.ISO_8859_1))
            val record = Charsets.UTF_8.newDecoder().decode(bytes).toString()
            PropertyManifestJson.json.decodeFromString<AdmittedStatementLines>(record)
        } catch (_: CharacterCodingException) {
            null
        } catch (_: SerializationException) {
            null
        }
    }

    private fun propertyEntryPointPaths(): Set<String> {
        val paths = hashSetOf<String>()
        val entryPoints = listOfNotNull(request.manifest.predicate, request.manifest.precondition)

        for (sourceRoot in request.sourceRoots) {
            val root = Path.of(sourceRoot)
            for (entryPoint in entryPoints) {
                val entryPointPath = root.resolve(entryPoint.module).normalize()
                paths += canonicalizeExistingEntryPoint(entryPointPath)
            }
        }

        return paths
    }

    private fun convertBranches(combined: RawBranchReport?): FastCheckOperationResult<RawBranchReport> {
        val timeoutMillis = boundedTimeout(BRANCH_CONVERSION_TIMEOUT_MILLIS)
        if (timeoutMillis <= 0) {
            return FastCheckOperationResult.TimedOut(
                message = "External witness deadline expired during coverage collection"
            )
        }

        // The shared converter may finish just as the caller's budget expires.
        if (combined != null) return FastCheckOperationResult.Completed(value = combined)

        val converter = workspace.adapterRoot.resolve("dist/src/coverage-branches.js")
        val transport = FastCheckProcessTransport(
            nodeExecutable = nodeExecutable,
            maxRequestBytes = 1,
            maxStdoutBytes = MAX_BRANCH_REPORT_BYTES,
            maxStderrBytes = MAX_BRANCH_ERROR_BYTES,
            shutdownGraceMillis = BRANCH_SHUTDOWN_GRACE_MILLIS,
        )
        val outputResult = try {
            transport.invokeWithResult(
                command = listOf(nodeExecutable, converter.toString(), workspace.rawDirectory.toString()) +
                    request.sourceRoots,
                request = "",
                timeoutMillis = timeoutMillis,
                reportedTimeoutMillis = timeoutMillis,
                description = "TypeScript branch converter",
            )
        } catch (error: FastCheckTransportException) {
            return FastCheckOperationResult.Completed(
                value = unsupportedBranches("Cannot convert TypeScript branches: ${error.message}"),
            )
        }
        val output = when (outputResult) {
            is FastCheckOperationResult.Completed -> {
                outputResult.value
            }
            is FastCheckOperationResult.TimedOut -> {
                if (remainingMillis != null) return outputResult

                return FastCheckOperationResult.Completed(value = unsupportedBranches(outputResult.message))
            }
        }
        if (output.exitCode != 0) {
            return FastCheckOperationResult.Completed(
                value = unsupportedBranches("TypeScript branch conversion failed: ${output.stderr.trim()}"),
            )
        }

        return FastCheckOperationResult.Completed(value = decodeBranches(output.stdout))
    }

    private fun decodeBranches(stdout: String): RawBranchReport = runCatching {
        PropertyManifestJson.json.decodeFromString<RawBranchReport>(stdout)
    }.getOrElse { error ->
        unsupportedBranches("Cannot read TypeScript branch coverage: ${error.message}")
    }

    private fun appendExactBranches(
        artifact: PropertyCoverageArtifact,
        report: RawBranchReport,
    ): PropertyCoverageArtifact {
        val exactByPath = report.files.associate { file -> file.path to file.branches }
        val retainedPaths = artifact.files.mapTo(hashSetOf()) { file -> file.path }
        val files = artifact.files.map { file ->
            val nextId = (file.branches.maxOfOrNull(BranchCoverage::branchId) ?: -1) + 1
            val exactBranches = exactByPath[file.path].orEmpty().mapIndexed { index, branch ->
                branch.copy(branchId = nextId + index)
            }

            file.copy(branches = file.branches + exactBranches)
        }

        return artifact.copy(
            files = files,
            diagnostics = artifact.diagnostics + report.diagnostics.filter { diagnostic ->
                diagnostic.path == null || diagnostic.path in retainedPaths
            },
        )
    }

    private fun unsupportedBranches(message: String) = RawBranchReport(
        files = emptyList(),
        diagnostics = listOf(
            CoverageDiagnostic(
                code = "coverage.branch.unsupported",
                message = message,
            ),
        ),
    )

    override fun close() {
        workspace.root.toFile().deleteRecursively()
    }

    private fun boundedTimeout(limitMillis: Long): Long {
        val remaining = remainingMillis?.invoke() ?: return limitMillis
        return minOf(limitMillis, remaining.coerceAtLeast(0))
    }

    private fun canonicalizeExistingEntryPoint(candidate: Path): String =
        if (Files.exists(candidate)) candidate.toRealPath().toString() else candidate.toString()

    private fun fail(
        code: String,
        message: String,
        path: String? = null,
        cause: Throwable? = null,
    ): Nothing = throw PbtBackendException(
        kind = BackendErrorKind.COVERAGE,
        code = code,
        message = message,
        propertyId = request.manifest.propertyId,
        path = path,
        cause = cause,
    )

    internal companion object {
        fun prepare(
            nodeExecutable: String,
            adapterEntryPoint: Path,
            request: FastCheckExecutionRequest,
        ): FastCheckCoverageSession {
            val version = readSupportedNodeVersion(nodeExecutable, request, timeoutMillis = NODE_VERSION_TIMEOUT_MILLIS)
            val runtimeVersion = when (version) {
                is FastCheckOperationResult.Completed -> version.value
                is FastCheckOperationResult.TimedOut -> failPreparation(
                    request = request,
                    code = FastCheckDiagnosticCode.COVERAGE_RUNTIME_VERSION_UNAVAILABLE,
                    message = version.message,
                )
            }

            return createSession(nodeExecutable, adapterEntryPoint, request, runtimeVersion, remainingMillis = null)
        }

        fun prepareWithinBudget(
            nodeExecutable: String,
            adapterEntryPoint: Path,
            request: FastCheckExecutionRequest,
            remainingMillis: () -> Long,
        ): FastCheckOperationResult<FastCheckCoverageSession> {
            val remaining = remainingMillis()
            if (remaining <= 0) {
                return FastCheckOperationResult.TimedOut(
                    message = "External witness deadline expired before the runtime probe"
                )
            }

            val version = readSupportedNodeVersion(
                nodeExecutable = nodeExecutable,
                request = request,
                timeoutMillis = minOf(NODE_VERSION_TIMEOUT_MILLIS, remaining),
            )

            return when (version) {
                is FastCheckOperationResult.Completed -> FastCheckOperationResult.Completed(
                    value = createSession(nodeExecutable, adapterEntryPoint, request, version.value, remainingMillis),
                )
                is FastCheckOperationResult.TimedOut -> version
            }
        }

        private fun createSession(
            nodeExecutable: String,
            adapterEntryPoint: Path,
            request: FastCheckExecutionRequest,
            runtimeVersion: String,
            remainingMillis: (() -> Long)?,
        ): FastCheckCoverageSession {
            val adapterRoot = adapterEntryPoint.parent?.parent?.parent
                ?: throw IllegalArgumentException("Adapter entry point has no runtime root: $adapterEntryPoint")
            val c8EntryPoint = adapterRoot.resolve("node_modules/c8/bin/c8.js")
            if (!Files.isRegularFile(c8EntryPoint)) {
                failPreparation(
                    request = request,
                    code = FastCheckDiagnosticCode.COVERAGE_COLLECTOR_NOT_FOUND,
                    message = "Cannot locate c8 ${FastCheckRuntimeMetadata.coverageCollector.version} " +
                        "in the fast-check adapter runtime",
                    path = c8EntryPoint.toString(),
                )
            }

            val workspace = createWorkspace(c8EntryPoint, adapterRoot)

            return FastCheckCoverageSession(
                nodeExecutable = nodeExecutable,
                adapterEntryPoint = adapterEntryPoint,
                request = request,
                runtimeVersion = runtimeVersion,
                workspace = workspace,
                remainingMillis = remainingMillis,
            )
        }

        private fun createWorkspace(c8EntryPoint: Path, adapterRoot: Path): CoverageWorkspace {
            val root = Files.createTempDirectory("usvm-ts-fast-check-coverage-")

            try {
                val configPath = Files.writeString(root.resolve("c8-config.json"), "{}")

                return CoverageWorkspace(
                    root = root,
                    configPath = configPath,
                    rawDirectory = root.resolve("raw"),
                    reportDirectory = root.resolve("report"),
                    c8EntryPoint = c8EntryPoint,
                    adapterRoot = adapterRoot,
                )
            } catch (error: IOException) {
                root.toFile().deleteRecursively()
                throw error
            }
        }

        private fun readSupportedNodeVersion(
            nodeExecutable: String,
            request: FastCheckExecutionRequest,
            timeoutMillis: Long,
        ): FastCheckOperationResult<String> {
            val transport = FastCheckProcessTransport(
                nodeExecutable = nodeExecutable,
                maxRequestBytes = 1,
                maxStdoutBytes = MAX_VERSION_OUTPUT_BYTES,
                maxStderrBytes = MAX_VERSION_OUTPUT_BYTES,
                shutdownGraceMillis = VERSION_SHUTDOWN_GRACE_MILLIS,
                useProcessSupervisor = false,
            )
            val outputResult = try {
                transport.invokeWithResult(
                    command = listOf(nodeExecutable, "--version"),
                    request = "",
                    timeoutMillis = timeoutMillis,
                    reportedTimeoutMillis = timeoutMillis,
                    description = "Node.js version probe",
                )
            } catch (error: FastCheckTransportException) {
                val interrupted = error.code == FastCheckDiagnosticCode.BACKEND_PROCESS_INTERRUPTED
                failPreparation(
                    request = request,
                    code = if (interrupted) {
                        error.code
                    } else {
                        FastCheckDiagnosticCode.COVERAGE_RUNTIME_VERSION_UNAVAILABLE
                    },
                    message = "Cannot query the Node.js runtime version: ${error.message}",
                    kind = if (interrupted) BackendErrorKind.PROCESS_FAILURE else BackendErrorKind.COVERAGE,
                    cause = error,
                )
            }
            val output = when (outputResult) {
                is FastCheckOperationResult.Completed -> outputResult.value
                is FastCheckOperationResult.TimedOut -> return outputResult
            }
            val version = output.stdout.trim()
            if (output.exitCode != 0 || version.isBlank()) {
                failPreparation(
                    request = request,
                    code = FastCheckDiagnosticCode.COVERAGE_RUNTIME_VERSION_UNAVAILABLE,
                    message = "Cannot query the Node.js runtime version",
                )
            }

            return FastCheckOperationResult.Completed(value = requireSupportedNodeVersion(version, request))
        }

        private fun requireSupportedNodeVersion(version: String, request: FastCheckExecutionRequest): String {
            val match = NODE_VERSION_PATTERN.matchEntire(version)
            val major = match?.groupValues?.get(1)?.toIntOrNull()
            val minor = match?.groupValues?.get(2)?.toIntOrNull()
            if (major == null || minor == null) {
                failPreparation(
                    request = request,
                    code = FastCheckDiagnosticCode.COVERAGE_RUNTIME_VERSION_UNAVAILABLE,
                    message = "Cannot parse the Node.js runtime version: $version",
                )
            }

            val hasNewerMajorVersion = major > MINIMUM_NODE_MAJOR_VERSION
            val hasMinimumVersion = major == MINIMUM_NODE_MAJOR_VERSION && minor >= MINIMUM_NODE_MINOR_VERSION
            val supported = hasNewerMajorVersion || hasMinimumVersion
            if (!supported) {
                failPreparation(
                    request = request,
                    code = FastCheckDiagnosticCode.COVERAGE_RUNTIME_UNSUPPORTED,
                    message = "Coverage requires Node.js 18.18 or newer; found $version",
                )
            }

            return version
        }

        private fun failPreparation(
            request: FastCheckExecutionRequest,
            code: String,
            message: String,
            kind: BackendErrorKind = BackendErrorKind.COVERAGE,
            path: String? = null,
            cause: Throwable? = null,
        ): Nothing = throw PbtBackendException(
            kind = kind,
            code = code,
            message = message,
            propertyId = request.manifest.propertyId,
            path = path,
            cause = cause,
        )

        private val ENV_COMMAND = Path.of("/usr/bin/env")
        private val TYPESCRIPT_EXTENSIONS = setOf("ts", "tsx", "mts", "cts")

        private const val NODE_VERSION_TIMEOUT_MILLIS = 5_000L
        private const val VERSION_SHUTDOWN_GRACE_MILLIS = 100L
        private const val MAX_VERSION_OUTPUT_BYTES = 1_000

        private const val DEFAULT_STATEMENT_CONVERSION_TIMEOUT_MILLIS = 60_000L
        private const val BRANCH_CONVERSION_TIMEOUT_MILLIS = 10_000L
        private const val BRANCH_SHUTDOWN_GRACE_MILLIS = 500L
        private const val MAX_BRANCH_REPORT_BYTES = 10_000_000
        private const val MAX_BRANCH_ERROR_BYTES = 1_000
        private const val MINIMUM_NODE_MAJOR_VERSION = 18
        private const val MINIMUM_NODE_MINOR_VERSION = 18
        private val NODE_VERSION_PATTERN = Regex("""^v(\d+)\.(\d+)\.(\d+)(?:[-+].*)?$""")
    }
}

private data class StatementConversion(
    val failure: String? = null,
    val branches: RawBranchReport? = null,
)

@Serializable
private data class RawBranchReport(
    val files: List<RawBranchFile>,
    val diagnostics: List<CoverageDiagnostic>,
)

@Serializable
private data class RawBranchFile(
    val path: String,
    val branches: List<BranchCoverage>,
)

private data class CoverageWorkspace(
    val root: Path,
    val configPath: Path,
    val rawDirectory: Path,
    val reportDirectory: Path,
    val c8EntryPoint: Path,
    val adapterRoot: Path,
)

@Serializable
private data class AdmittedStatementLines(
    val path: String,
    val hits: Map<Int, Long>,
    val partial: Boolean,
    val inlineBodies: List<InlineBodyCoverage> = emptyList(),
)

@Serializable
private data class InlineBodyCoverage(val location: SourceRange, val hits: Long)
