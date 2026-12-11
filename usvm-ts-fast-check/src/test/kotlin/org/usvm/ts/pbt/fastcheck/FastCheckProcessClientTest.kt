package org.usvm.ts.pbt.fastcheck

import org.junit.jupiter.api.Test
import org.usvm.ts.pbt.FastCheckDiagnosticCode
import org.usvm.ts.pbt.backend.CoverageScope
import org.usvm.ts.pbt.backend.PropertyCoverageRequest
import org.usvm.ts.pbt.backend.PropertyFailureKind
import org.usvm.ts.pbt.backend.PropertyRunConfiguration
import org.usvm.ts.pbt.backend.PropertyRunStatus
import org.usvm.ts.pbt.manifest.toManifest
import org.usvm.ts.pbt.model.BooleanDomain
import org.usvm.ts.pbt.model.PropertyDefinition
import org.usvm.ts.pbt.model.PropertyId
import org.usvm.ts.pbt.model.PropertyInput
import org.usvm.ts.pbt.model.TypeScriptEntryPoint
import org.usvm.ts.pbt.testResourcesRoot
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.createTempDirectory
import kotlin.io.path.createTempFile
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FastCheckProcessClientTest {
    @Test
    fun `coverage deadline expiry retains the native violation with an incomplete artifact`() {
        val directory = createTempDirectory(prefix = "completed-property-coverage-timeout-")
        val marker = directory.resolve("completed")
        directory.resolve("property.ts").writeText(
            """
            import { writeFileSync } from 'node:fs';
            export function predicate(value: boolean): boolean {
                writeFileSync(${marker.toJavaScriptStringLiteral()}, 'done');
                return false;
            }
            """.trimIndent(),
        )
        val client = FastCheckProcessClient(adapterEntryPoint = FastCheckRuntime.executionEntryPoint())

        try {
            val result = client.check(
                request = validRequest.copy(
                    sourceRoots = listOf(directory.toString()),
                    coverageRequest = PropertyCoverageRequest(),
                ),
                remainingMillis = { if (Files.exists(marker)) 0L else 10_000L },
            )

            assertEquals(PropertyRunStatus.FAILURE, result.status)
            assertEquals(PropertyFailureKind.PROPERTY, result.failure?.kind)
            assertNotNull(result.counterexample)
            val coverage = assertNotNull(result.coverage)
            assertTrue(coverage.files.isEmpty())
            assertEquals(FastCheckDiagnosticCode.COVERAGE_COLLECTION_TIMEOUT, coverage.diagnostics.single().code)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `admitted statement lines require evidence from their own execution scope even after a branch timeout`() {
        val directory = createTempDirectory(prefix = "admitted-statement-lines-")
        val marker = directory.resolve("completed")
        val source = """
            import { writeFileSync } from 'node:fs';
            class Subject {
                select(trace: string[]): void {
                    const invoke = () => {
                        trace.push('called nested body');
                    };
                    const skip = () => {
                        trace.push('uncalled nested body');
                    };
                    invoke();
                    trace.push('before guard');
                    if (trace.length === 2) {
                        trace.push('taken arm');
                    } else {
                        trace.push('untaken arm');
                    }
                    if (trace.length === 0) trace.push('same line, untaken');
                }

                clear(trace: string[]): void {
                    trace.push('uncalled method body');
                }
            }

            export function predicate(_value: boolean): boolean {
                const trace: string[] = [];
                new Subject().select(trace);
                writeFileSync(${marker.toJavaScriptStringLiteral()}, trace.join(';'));
                return trace.join(';') === 'called nested body;before guard;taken arm';
            }
        """.trimIndent()
        directory.resolve("property.ts").writeText(source)
        val client = FastCheckProcessClient(adapterEntryPoint = FastCheckRuntime.executionEntryPoint())
        val backend = FastCheckBackend(sourceRoots = listOf(directory))
        val coverageRequest = PropertyCoverageRequest(
            scopes = setOf(CoverageScope.PROPERTY_ENTRY_POINTS),
            admittedOnly = true,
        )
        val configuration = PropertyRunConfiguration(
            seed = 42,
            numRuns = 1,
            timeoutMillis = 5_000,
            coverageRequest = coverageRequest,
        )
        val request = validRequest.copy(
            sourceRoots = listOf(directory.toRealPath().toString()),
            numRuns = configuration.numRuns,
            timeoutMillis = configuration.timeoutMillis,
            coverageRequest = coverageRequest,
            admittedCoverage = true,
        )

        try {
            for (expireBeforeBranchConversion in listOf(false, true)) {
                marker.deleteIfExists()
                val result = if (expireBeforeBranchConversion) {
                    var readsAfterProperty = 0
                    client.check(request = request, remainingMillis = {
                        if (Files.exists(marker) && readsAfterProperty++ >= 2) 0L else 10_000L
                    })
                } else {
                    backend.run(property, configuration)
                }

                assertEquals(PropertyRunStatus.SUCCESS, result.status)
                assertEquals("called nested body;before guard;taken arm", marker.readText())
                val coverage = assertNotNull(result.coverage)
                assertEquals(1, coverage.admittedInvocations)
                val file = coverage.files.single()
                val hits = file.statements.filter { it.location.start.column == 0 }
                    .associate { statement -> statement.location.start.line to statement.hits }
                assertScopedStatementHits(source, hits)
                val inlineLine = source.lines().indexOfFirst { it.contains("same line, untaken") } + 1
                val inlineBody = file.statements.single { it.location.start.line == inlineLine }
                assertEquals(0L, inlineBody.hits)
                assertEquals(source.lines()[inlineLine - 1].indexOf("trace.push"), inlineBody.location.start.column)
                assertTrue(coverage.diagnostics.any { it.code == FastCheckDiagnosticCode.COVERAGE_STATEMENT_PARTIAL })
                val branchTimedOut = coverage.diagnostics.any {
                    it.code == FastCheckDiagnosticCode.COVERAGE_COLLECTION_TIMEOUT
                }
                assertEquals(expireBeforeBranchConversion, branchTimedOut)
                if (expireBeforeBranchConversion) assertTrue(file.branches.isEmpty())
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun assertScopedStatementHits(source: String, hits: Map<Int, Long>) {
        val lines = source.lines().map { it.trim() }
        val expectedHits = mapOf(
            "trace.push('called nested body');" to 1L,
            "trace.push('uncalled nested body');" to 0L,
            "trace.push('before guard');" to 1L,
            "if (trace.length === 2) {" to 1L,
            "trace.push('taken arm');" to 1L,
            "trace.push('untaken arm');" to 0L,
            "trace.push('uncalled method body');" to 0L,
        )
        for ((statement, expected) in expectedHits) {
            val line = lines.indexOf(statement) + 1
            assertTrue(line > 0, statement)
            assertEquals(expected, hits[line], statement)
        }
        val mixedLine = lines.indexOf("if (trace.length === 0) trace.push('same line, untaken');") + 1
        assertTrue(mixedLine > 0)
        assertFalse(mixedLine in hits)
    }

    @Test
    fun `admitted statement evidence omits mixed field and method lines in every TypeScript module format`() {
        val directory = createTempDirectory(prefix = "admitted-mixed-statement-lines-")
        val backend = FastCheckBackend(sourceRoots = listOf(directory))
        val configuration = PropertyRunConfiguration(
            seed = 42,
            numRuns = 1,
            timeoutMillis = 5_000,
            coverageRequest = PropertyCoverageRequest(
                scopes = setOf(CoverageScope.PROPERTY_ENTRY_POINTS),
                admittedOnly = true,
            ),
        )

        try {
            for (extension in listOf("ts", "mts", "cts", "tsx")) {
                val module = "mixed.$extension"
                directory.resolve(module).writeText(
                    """
                    let trace = '';
                    class Subject {
                        value = (trace += 'field', 1); skip() { trace += 'unexpected'; }
                    }
                    export function predicate(_value: boolean) {
                        const subject = new Subject();
                        return subject.value === 1 && trace === 'field';
                    }
                    """.trimIndent()
                )
                val definition = property.copy(
                    predicate = TypeScriptEntryPoint(module = module, exportName = "predicate"),
                )

                val result = backend.run(definition, configuration)

                assertEquals(PropertyRunStatus.SUCCESS, result.status, module)
                val coverage = assertNotNull(result.coverage)
                val hits = coverage.files.single().statements.associate { it.location.start.line to it.hits }
                assertFalse(3 in hits, module)
                assertEquals(1L, hits[7], module)
                assertTrue(coverage.diagnostics.any { it.code == FastCheckDiagnosticCode.COVERAGE_STATEMENT_PARTIAL })
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `interrupted coverage version probe terminates its process and preserves interruption`() {
        val runtime = createTempDirectory(prefix = "interrupted-version-probe-")
        val node = runtime.resolve("fake-node")
        val pidFile = runtime.resolve("pid")
        val failure = AtomicReference<Throwable>()
        val interrupted = AtomicBoolean()
        node.writeText("#!/bin/sh\necho ${'$'}${'$'} > '$pidFile'\nexec sleep 30\n")
        check(node.toFile().setExecutable(true))
        val worker = thread(name = "interrupted-version-probe") {
            try {
                FastCheckProcessClient(
                    nodeExecutable = node.toString(),
                    adapterEntryPoint = runtime.resolve("unused.js"),
                ).check(validRequest.copy(coverageRequest = PropertyCoverageRequest()))
            } catch (error: Exception) {
                failure.set(error)
                interrupted.set(Thread.currentThread().isInterrupted)
            }
        }

        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!processIsAlive(pidFile) && worker.isAlive && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            assertTrue(processIsAlive(pidFile), "Version probe did not start")

            worker.interrupt()
            worker.join(2_000)

            assertFalse(worker.isAlive, "Interrupted version probe did not finish")
            assertEquals("backend.process.interrupted", (failure.get() as PbtBackendException).code)
            assertTrue(interrupted.get())
            assertFalse(processIsAlive(pidFile), "Version probe process survived interruption")
        } finally {
            worker.interrupt()
            terminateProcess(pidFile)
            worker.join(2_000)
            runtime.toFile().deleteRecursively()
        }
    }

    @Test
    fun `process client rejects a shutdown grace period outside the Node timer range`() {
        assertFailsWith<IllegalArgumentException> {
            FastCheckProcessClient(
                adapterEntryPoint = Path.of("unused"),
                shutdownGraceMillis = 2_147_483_648L,
            )
        }
    }

    @Test
    fun `process startup failure is typed`() {
        val startup = assertFailsWith<PbtBackendException> {
            FastCheckProcessClient(
                nodeExecutable = "definitely-not-a-node-executable",
                adapterEntryPoint = Path.of("missing-adapter.mjs"),
            ).check(validRequest)
        }

        assertEquals(BackendErrorKind.PROCESS_FAILURE, startup.kind)
        assertEquals("backend.process.start.failed", startup.code)
    }

    @Test
    fun `coverage workspace is removed when process startup fails`() {
        val runtime = createTempDirectory(prefix = "fast-check-runtime-")
        val adapter = runtime.resolve("dist/src/execution-cli.js")
        val c8 = runtime.resolve("node_modules/c8/bin/c8.js")
        val fakeNode = runtime.resolve("fake-node")
        adapter.parent.createDirectories()
        c8.parent.createDirectories()
        adapter.createFile()
        c8.createFile()
        fakeNode.writeText(
            """
            #!/bin/sh
            if [ "${'$'}1" = "--version" ]; then
                printf 'v22.14.0\n'
                rm "${'$'}0"
                exit 0
            fi
            exit 1
            """.trimIndent(),
        )
        check(fakeNode.toFile().setExecutable(true))
        val workspacesBefore = coverageWorkspaces()

        try {
            val error = assertFailsWith<PbtBackendException> {
                FastCheckProcessClient(
                    nodeExecutable = fakeNode.toString(),
                    adapterEntryPoint = adapter,
                ).check(
                    validRequest.copy(coverageRequest = PropertyCoverageRequest()),
                )
            }

            assertEquals(BackendErrorKind.PROCESS_FAILURE, error.kind)
            assertEquals(workspacesBefore, coverageWorkspaces())
        } finally {
            runtime.toFile().deleteRecursively()
            coverageWorkspaces()
                .minus(workspacesBefore)
                .forEach { workspace -> workspace.toFile().deleteRecursively() }
        }
    }

    @Test
    fun `coverage rejects an unsupported Node runtime before starting c8`() {
        val runtime = createTempDirectory(prefix = "fast-check-runtime-")
        val adapter = runtime.resolve("dist/src/execution-cli.js")
        val c8 = runtime.resolve("node_modules/c8/bin/c8.js")
        val collectorStarted = runtime.resolve("collector-started")
        val fakeNode = runtime.resolve("fake-node")
        adapter.parent.createDirectories()
        c8.parent.createDirectories()
        adapter.createFile()
        c8.createFile()
        fakeNode.writeText(
            """
            #!/bin/sh
            if [ "${'$'}1" = "--version" ]; then
                printf 'v16.20.2\n'
                exit 0
            fi
            touch "$collectorStarted"
            exit 1
            """.trimIndent(),
        )
        check(fakeNode.toFile().setExecutable(true))

        try {
            val error = assertFailsWith<PbtBackendException> {
                FastCheckProcessClient(
                    nodeExecutable = fakeNode.toString(),
                    adapterEntryPoint = adapter,
                ).check(
                    validRequest.copy(coverageRequest = PropertyCoverageRequest()),
                )
            }

            assertEquals(BackendErrorKind.COVERAGE, error.kind)
            assertEquals("coverage.runtime.unsupported", error.code)
            assertTrue(Files.notExists(collectorStarted))
        } finally {
            runtime.toFile().deleteRecursively()
        }
    }

    @Test
    fun `coverage collector preserves the caller working directory`() {
        val runtime = createTempDirectory(prefix = "fast-check-runtime-")
        val adapter = runtime.resolve("dist/src/execution-cli.js")
        val c8 = runtime.resolve("node_modules/c8/bin/c8.js")
        val collectorDirectory = runtime.resolve("collector-directory")
        val fakeNode = runtime.resolve("fake-node")
        adapter.parent.createDirectories()
        c8.parent.createDirectories()
        adapter.createFile()
        c8.createFile()
        fakeNode.writeText(
            """
            #!/bin/sh
            if [ "${'$'}1" = "--version" ]; then
                printf 'v22.14.0\n'
                exit 0
            fi
            pwd > "$collectorDirectory"
            exit 1
            """.trimIndent(),
        )
        check(fakeNode.toFile().setExecutable(true))
        val callerDirectory = Path.of("").toAbsolutePath().normalize()

        try {
            val error = assertFailsWith<PbtBackendException> {
                FastCheckProcessClient(
                    nodeExecutable = fakeNode.toString(),
                    adapterEntryPoint = adapter,
                ).check(
                    validRequest.copy(coverageRequest = PropertyCoverageRequest()),
                )
            }
            val startedDirectory = Path.of(collectorDirectory.readText().trim())

            assertEquals(BackendErrorKind.PROCESS_FAILURE, error.kind)
            assertEquals(callerDirectory, startedDirectory)
        } finally {
            runtime.toFile().deleteRecursively()
        }
    }

    @Test
    fun `coverage collector uses an explicit empty configuration`() {
        val runtime = createTempDirectory(prefix = "fast-check-runtime-")
        val adapter = runtime.resolve("dist/src/execution-cli.js")
        val c8 = runtime.resolve("node_modules/c8/bin/c8.js")
        val collectorArguments = runtime.resolve("collector-arguments")
        val collectorConfiguration = runtime.resolve("collector-configuration")
        val fakeNode = runtime.resolve("fake-node")
        adapter.parent.createDirectories()
        c8.parent.createDirectories()
        adapter.createFile()
        c8.createFile()
        fakeNode.writeText(
            """
            #!/bin/sh
            if [ "${'$'}1" = "--version" ]; then
                printf 'v22.14.0\n'
                exit 0
            fi
            printf '%s\n' "${'$'}@" > "$collectorArguments"
            for argument in "${'$'}@"; do
                case "${'$'}argument" in
                    --config=*)
                        config_path="${'$'}{argument#--config=}"
                        cat "${'$'}config_path" > "$collectorConfiguration"
                        ;;
                esac
            done
            exit 1
            """.trimIndent(),
        )
        check(fakeNode.toFile().setExecutable(true))

        try {
            val error = assertFailsWith<PbtBackendException> {
                FastCheckProcessClient(
                    nodeExecutable = fakeNode.toString(),
                    adapterEntryPoint = adapter,
                ).check(
                    validRequest.copy(coverageRequest = PropertyCoverageRequest()),
                )
            }
            val configArguments = collectorArguments.readText()
                .lineSequence()
                .filter { argument -> argument.startsWith("--config=") }
                .toList()

            assertEquals(BackendErrorKind.PROCESS_FAILURE, error.kind)
            assertEquals(1, configArguments.size)
            assertEquals("{}", collectorConfiguration.readText())
        } finally {
            runtime.toFile().deleteRecursively()
        }
    }

    @Test
    fun `non-zero exit retains stderr`() {
        withTemporaryAdapter(source = "process.stderr.write('adapter failed'); process.exit(3)") { client ->
            val exit = assertFailsWith<PbtBackendException> { client.check(validRequest) }

            assertEquals(BackendErrorKind.PROCESS_FAILURE, exit.kind)
            assertEquals("backend.process.failed", exit.code)
            assertTrue(exit.message.orEmpty().contains("adapter failed"))
        }
    }

    @Test
    fun `empty malformed and unknown responses are protocol errors`() {
        val cases = listOf(
            InvalidResponseCase(script = "", expectedCode = "backend.response.empty"),
            InvalidResponseCase(
                script = "process.stdout.write('not-json')",
                expectedCode = "backend.response.invalid",
            ),
            InvalidResponseCase(
                script = """
                    process.stdout.write(JSON.stringify({
                      status: 'unknown'
                    }))
                """.trimIndent(),
                expectedCode = "backend.response.invalid",
            ),
        )

        cases.forEach { case ->
            withTemporaryAdapter(source = case.script) { client ->
                val error = assertFailsWith<PbtBackendException> { client.check(validRequest) }

                assertEquals(BackendErrorKind.PROTOCOL_ERROR, error.kind)
                assertEquals(case.expectedCode, error.code)
            }
        }
    }

    @Test
    fun `Node diagnostic category does not depend on code naming`() {
        withTemporaryAdapter(
            source = """
            process.stdout.write(JSON.stringify({
              status: 'error',
              diagnostics: [{
                kind: 'entry-point',
                code: 'adapter.module.failure',
                message: 'module missing',
                path: 'manifest.predicate.module'
              }]
            }))
            """.trimIndent(),
        ) { client ->
            val error = assertFailsWith<PbtBackendException> { client.check(validRequest) }

            assertEquals(BackendErrorKind.ENTRY_POINT, error.kind)
            assertEquals("adapter.module.failure", error.code)
            assertEquals("manifest.predicate.module", error.path)
        }
    }

    @Test
    fun `hard timeout terminates a stuck Node process`() {
        withTemporaryAdapter(
            source = "setInterval(() => undefined, 1000)",
            transportGraceMillis = 25,
        ) { client ->
            val startedAt = System.nanoTime()
            val error = assertFailsWith<PbtBackendException> {
                client.check(validRequest.copy(timeoutMillis = 25))
            }
            val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000

            assertEquals(BackendErrorKind.TIMEOUT, error.kind)
            assertEquals("backend.process.timeout", error.code)
            assertTrue(elapsedMillis < 2_000, "Process timeout took $elapsedMillis ms")
        }
    }

    @Test
    fun `successful adapter exit terminates a descendant retaining an inherited pipe`() {
        val childPidFile = createTempFile(prefix = "fast-check-inherited-pipe-pid-", suffix = ".txt")
        val naturalExitFile = createTempFile(prefix = "fast-check-inherited-pipe-exit-", suffix = ".txt")
        childPidFile.deleteIfExists()
        naturalExitFile.deleteIfExists()

        try {
            withTemporaryAdapter(
                source = """
                    import { spawn } from 'node:child_process'
                    import { writeFileSync } from 'node:fs'

                    const childSource = `setTimeout(
                      () => require('node:fs').writeFileSync(
                        ${naturalExitFile.toJavaScriptStringLiteral()},
                        'done'
                      ),
                      30000
                    )`
                    const child = spawn(
                      process.execPath,
                      ['-e', childSource],
                      { stdio: ['ignore', 'inherit', 'inherit'] }
                    )
                    writeFileSync(${childPidFile.toJavaScriptStringLiteral()}, String(child.pid))
                    child.unref()

                    process.stdout.write(JSON.stringify({
                      status: 'ok',
                      result: {
                        propertyId: 'example.property',
                        status: 'success',
                        seed: 42,
                        replayPath: null,
                        counterexample: null,
                        numRuns: 1,
                        numSkips: 0,
                        numShrinks: 0,
                        failure: null,
                        executionTimeMillis: 1
                      }
                    }))
                """.trimIndent(),
            ) { client ->
                val result = client.check(validRequest.copy(timeoutMillis = 100))

                assertEquals(PropertyRunStatus.SUCCESS, result.status)
                assertFalse(Files.exists(naturalExitFile), "Inherited-pipe descendant reached its natural exit")
                assertFalse(processIsAlive(childPidFile), "Inherited-pipe descendant is still running")
            }
        } finally {
            terminateProcess(childPidFile)
            childPidFile.deleteIfExists()
            naturalExitFile.deleteIfExists()
        }
    }

    private fun withTemporaryAdapter(
        source: String,
        transportGraceMillis: Long = 2_000,
        block: (FastCheckProcessClient) -> Unit,
    ) {
        val script = createTempFile(prefix = "fast-check-execution-", suffix = ".mjs")

        try {
            script.writeText(source)
            block(
                FastCheckProcessClient(
                    adapterEntryPoint = script,
                    transportGraceMillis = transportGraceMillis,
                ),
            )
        } finally {
            script.deleteIfExists()
        }
    }

    private fun coverageWorkspaces(): Set<Path> {
        val temporaryRoot = Path.of(System.getProperty("java.io.tmpdir"))
        return Files.newDirectoryStream(temporaryRoot, "usvm-ts-fast-check-coverage-*").use { entries ->
            entries.toHashSet()
        }
    }

    private fun Path.toJavaScriptStringLiteral(): String = "'${toString().replace("\\", "\\\\").replace("'", "\\'")}'"

    private fun processIsAlive(pidFile: Path): Boolean {
        val pid = pidFile.takeIf(Files::exists)?.readText()?.trim()?.toLongOrNull() ?: return false
        val process = ProcessHandle.of(pid).orElse(null) ?: return false

        return process.isAlive
    }

    private fun terminateProcess(pidFile: Path) {
        val pid = pidFile.takeIf(Files::exists)?.readText()?.trim()?.toLongOrNull() ?: return
        val process = ProcessHandle.of(pid).orElse(null) ?: return

        process.destroyForcibly()
        process.onExit().get(1, TimeUnit.SECONDS)
    }

    private companion object {
        data class InvalidResponseCase(
            val script: String,
            val expectedCode: String,
        )

        val property = PropertyDefinition(
            id = PropertyId("example.property"),
            inputs = listOf(PropertyInput(name = "value", domain = BooleanDomain)),
            predicate = TypeScriptEntryPoint(
                module = "property.ts",
                exportName = "predicate",
            ),
        )

        val validRequest = FastCheckExecutionRequest(
            manifest = property.toManifest(),
            sourceRoots = listOf(testResourcesRoot().toString()),
            seed = 42,
            numRuns = 10,
            timeoutMillis = 1_000,
        )
    }
}
