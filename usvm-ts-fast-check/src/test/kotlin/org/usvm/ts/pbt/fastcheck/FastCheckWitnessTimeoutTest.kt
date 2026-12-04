package org.usvm.ts.pbt.fastcheck

import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test
import org.usvm.ts.pbt.FastCheckDiagnosticCode
import org.usvm.ts.pbt.backend.CoverageScope
import org.usvm.ts.pbt.backend.PropertyCoverageArtifact
import org.usvm.ts.pbt.backend.PropertyCoverageRequest
import org.usvm.ts.pbt.backend.WitnessTarget
import org.usvm.ts.pbt.manifest.toManifest
import org.usvm.ts.pbt.model.IntegerDomain
import org.usvm.ts.pbt.model.JsConcreteValue
import org.usvm.ts.pbt.model.PropertyDefinition
import org.usvm.ts.pbt.model.PropertyId
import org.usvm.ts.pbt.model.PropertyInput
import org.usvm.ts.pbt.model.TypeScriptEntryPoint
import org.usvm.ts.pbt.observation.PropertyObservationSource
import org.usvm.ts.pbt.testResourcesRoot
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class FastCheckWitnessTimeoutTest {
    @Test
    fun `short replay budget reserves shutdown before starting a supervised adapter`() {
        val client = FastCheckProcessClient(
            nodeExecutable = "definitely-not-a-node-executable",
            adapterEntryPoint = Path.of("unused"),
        )

        val result = client.witness(request = request(), remainingMillis = { 250L })

        assertIs<FastCheckOperationResult.TimedOut>(result)
    }

    @Test
    fun `expired replay budget returns timeout without starting a process`() {
        val client = FastCheckProcessClient(
            nodeExecutable = "definitely-not-a-node-executable",
            adapterEntryPoint = Path.of("unused"),
        )

        val result = client.witness(request = request(), remainingMillis = { 0L })

        assertIs<FastCheckOperationResult.TimedOut>(result)
    }

    @Test
    fun `expired runtime probe budget returns timeout without starting a process`() {
        val result = FastCheckCoverageSession.prepareWithinBudget(
            nodeExecutable = "definitely-not-a-node-executable",
            adapterEntryPoint = Path.of("unused"),
            request = request().copy(coverageRequest = PropertyCoverageRequest()),
            remainingMillis = { 0L },
        )

        assertIs<FastCheckOperationResult.TimedOut>(result)
    }

    @Test
    fun `budget expiry after runtime probe releases its coverage workspace`() {
        val before = coverageWorkspaces()
        var budgetReads = 0
        val client = FastCheckProcessClient(adapterEntryPoint = FastCheckRuntime.executionEntryPoint())

        val result = client.witness(
            request = request().copy(coverageRequest = PropertyCoverageRequest()),
            remainingMillis = {
                budgetReads += 1
                if (budgetReads <= 2) 5_000L else 0L
            },
        )

        assertIs<FastCheckOperationResult.TimedOut>(result)
        assertEquals(3, budgetReads)
        assertEquals(before, coverageWorkspaces())
    }

    @Test
    fun `expired collection budget returns timeout before reading the primary report`() {
        var remaining = 5_000L
        val preparation = FastCheckCoverageSession.prepareWithinBudget(
            nodeExecutable = "node",
            adapterEntryPoint = FastCheckRuntime.executionEntryPoint(),
            request = request().copy(coverageRequest = PropertyCoverageRequest()),
            remainingMillis = { remaining },
        )
        val session = assertIs<FastCheckOperationResult.Completed<FastCheckCoverageSession>>(preparation).value
        remaining = 0L

        session.use {
            val result = it.readArtifact()

            assertIs<FastCheckOperationResult.TimedOut>(result)
        }
    }

    @Test
    fun `branch deadline retains admitted statements from a published report`() {
        val request = request().copy(
            coverageRequest = PropertyCoverageRequest(
                scopes = setOf(CoverageScope.PROPERTY_ENTRY_POINTS),
                admittedOnly = true,
            ),
        )
        var readingReport = false
        var budgetReads = 0
        val preparation = FastCheckCoverageSession.prepareWithinBudget(
            nodeExecutable = "node",
            adapterEntryPoint = FastCheckRuntime.executionEntryPoint(),
            request = request,
            remainingMillis = { if (!readingReport || budgetReads++ == 0) 5_000L else 0L },
        )
        val session = assertIs<FastCheckOperationResult.Completed<FastCheckCoverageSession>>(preparation).value

        session.use {
            val reports = it.adapterCommand.single { argument -> argument.startsWith("--reports-dir=") }
            val raw = it.adapterCommand.single { argument -> argument.startsWith("--temp-directory=") }
            val reportDirectory = Files.createDirectories(Path.of(reports.substringAfter('=')))
            val rawDirectory = Files.createDirectories(Path.of(raw.substringAfter('=')))
            val path = JsonPrimitive(testResourcesRoot().resolve(request.manifest.predicate.module).toString())
            val range = """{"start":{"line":1,"column":0},"end":{"line":1,"column":1}}"""
            reportDirectory.resolve("coverage-final.json").writeText(
                """
                {$path: {
                    "path": $path,
                    "statementMap": {"0": $range}, "s": {"0": 3},
                    "fnMap": {}, "f": {},
                    "branchMap":{"0":{"type":"branch","loc":$range,"locations":[$range]}}, "b":{"0":[3]}
                }}
                """.trimIndent()
            )
            rawDirectory.resolve("coverage-1-1-1.json").writeText("""{"result":[]}""")
            val admittedCount = rawDirectory.resolve("admitted-count.txt")
            admittedCount.writeText("3")
            val statementEvidence = rawDirectory.resolve("admitted-statement-lines.ndjson")
            val completedFile = """{"path":$path,"hits":{"1":3},"partial":false}"""
            val cutOffPath = """{"path":"/tmp/café""".encodeToByteArray().dropLast(1).toByteArray()
            Files.write(statementEvidence, (completedFile + "\n").encodeToByteArray() + cutOffPath)
            readingReport = true

            val result = it.readArtifact()

            val artifact = assertIs<FastCheckOperationResult.Completed<PropertyCoverageArtifact>>(result).value
            assertEquals(3, artifact.admittedInvocations)
            val file = artifact.files.single()
            assertEquals(3L, file.statements.single().hits)
            assertTrue(file.branches.isEmpty())
            assertEquals(FastCheckDiagnosticCode.COVERAGE_COLLECTION_TIMEOUT, artifact.diagnostics.single().code)

            Files.delete(statementEvidence)
            budgetReads = 0

            val legacyResult = it.readArtifact()
            val legacyArtifact = assertIs<FastCheckOperationResult.Completed<PropertyCoverageArtifact>>(
                legacyResult
            ).value
            assertTrue(legacyArtifact.files.single().statements.isEmpty())
            val hasPartialStatements = legacyArtifact.diagnostics.any { diagnostic ->
                diagnostic.code == FastCheckDiagnosticCode.COVERAGE_STATEMENT_PARTIAL
            }
            assertTrue(hasPartialStatements)

            Files.delete(admittedCount)
            budgetReads = 0

            assertIs<FastCheckOperationResult.TimedOut>(it.readArtifact())
        }
    }

    @Test
    fun `running witness timeout returns a result and terminates its process`() {
        val directory = createTempDirectory(prefix = "witness-timeout-")
        val adapter = directory.resolve("adapter.mjs")
        val pidFile = directory.resolve("pid")
        adapter.writeText(
            """
            import { writeFileSync } from 'node:fs';
            writeFileSync(${jsString(pidFile.toString())}, String(process.pid));
            setInterval(() => {}, 1000);
            """.trimIndent(),
        )
        val executionBudgetMillis = 500L
        val shutdownGraceMillis = 250L
        val client = FastCheckProcessClient(adapterEntryPoint = adapter, shutdownGraceMillis = shutdownGraceMillis)

        try {
            val result = client.witness(
                request = request(),
                remainingMillis = { executionBudgetMillis + shutdownGraceMillis },
            )

            assertIs<FastCheckOperationResult.TimedOut>(result)
            assertTrue(Files.isRegularFile(pidFile), "The supervised adapter did not start")
            val pid = pidFile.readText().toLong()
            assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `witness timeout lets its command complete cleanup within the existing shutdown grace`() {
        val directory = createTempDirectory(prefix = "witness-timeout-cleanup-")
        val adapter = directory.resolve("adapter.mjs")
        val pidFile = directory.resolve("pid")
        val cleanupFile = directory.resolve("cleaned")
        adapter.writeText(
            """
            import { writeFileSync } from 'node:fs';
            writeFileSync(${jsString(pidFile.toString())}, String(process.pid));
            process.on('SIGTERM', () => setTimeout(() => {
                writeFileSync(${jsString(cleanupFile.toString())}, 'cleaned');
                process.exit(0);
            }, 50));
            setInterval(() => {}, 1000);
            """.trimIndent(),
        )
        val client = FastCheckProcessClient(adapterEntryPoint = adapter, shutdownGraceMillis = 250)

        try {
            val result = client.witness(request = request(), remainingMillis = { 1_000L })

            assertIs<FastCheckOperationResult.TimedOut>(result)
            assertTrue(Files.isRegularFile(pidFile), "The supervised adapter did not start")
            assertTrue(Files.isRegularFile(cleanupFile), "Timeout skipped the configured graceful shutdown")
            val pid = pidFile.readText().toLong()
            assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `direct transport timeout still terminates and waits for its own process`() {
        val directory = createTempDirectory(prefix = "direct-timeout-")
        val adapter = directory.resolve("adapter.mjs")
        val pidFile = directory.resolve("pid")
        adapter.writeText(
            """
            import { writeFileSync } from 'node:fs';
            writeFileSync(${jsString(pidFile.toString())}, String(process.pid));
            setInterval(() => {}, 1000);
            """.trimIndent(),
        )
        val transport = FastCheckProcessTransport(
            nodeExecutable = "node",
            maxRequestBytes = 1_024,
            maxStdoutBytes = 1_024,
            maxStderrBytes = 1_024,
            shutdownGraceMillis = 250,
            useProcessSupervisor = false,
        )

        try {
            val result = transport.invokeWithResult(
                command = listOf("node", adapter.toString()),
                request = "{}",
                timeoutMillis = 500,
                reportedTimeoutMillis = 500,
                description = "direct timeout adapter",
            )

            assertIs<FastCheckOperationResult.TimedOut>(result)
            assertTrue(Files.isRegularFile(pidFile), "The direct adapter did not start")
            val pid = pidFile.readText().toLong()
            assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun request(): FastCheckExecutionRequest {
        val module = "properties/witness/ExternalWitness.ts"
        val property = PropertyDefinition(
            id = PropertyId(value = "witness.timeout"),
            inputs = listOf(PropertyInput(name = "value", domain = IntegerDomain(min = 0, max = 100))),
            predicate = TypeScriptEntryPoint(module = module, exportName = "threshold"),
        )

        return FastCheckExecutionRequest(
            manifest = property.toManifest(),
            sourceRoots = listOf(testResourcesRoot().toString()),
            numRuns = 1,
            timeoutMillis = 5_000,
            witness = FastCheckWitnessOperation(
                mode = "replay",
                inputs = listOf(JsConcreteValue.number(80.0)),
                target = WitnessTarget(id = "threshold"),
                sources = listOf(PropertyObservationSource(module = module, sha256 = "0".repeat(64))),
            ),
        )
    }

    private fun coverageWorkspaces(): Set<Path> = Files.list(
        Path.of(System.getProperty("java.io.tmpdir"))
    ).use { files ->
        files.iterator().asSequence()
            .filter { path -> path.fileName.toString().startsWith("usvm-ts-fast-check-coverage-") }
            .toHashSet()
    }

    private fun jsString(value: String): String = "'${value.replace("\\", "\\\\").replace("'", "\\'")}'"
}
