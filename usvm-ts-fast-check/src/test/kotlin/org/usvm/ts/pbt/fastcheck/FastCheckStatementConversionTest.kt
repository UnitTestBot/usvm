package org.usvm.ts.pbt.fastcheck

import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.usvm.ts.pbt.FastCheckDiagnosticCode
import org.usvm.ts.pbt.backend.CoverageScope
import org.usvm.ts.pbt.backend.PropertyCoverageRequest
import org.usvm.ts.pbt.backend.PropertyRunConfiguration
import org.usvm.ts.pbt.backend.PropertyRunStatus
import org.usvm.ts.pbt.backend.SourcePosition
import org.usvm.ts.pbt.backend.SourceRange
import org.usvm.ts.pbt.manifest.toManifest
import org.usvm.ts.pbt.model.BooleanDomain
import org.usvm.ts.pbt.model.PropertyDefinition
import org.usvm.ts.pbt.model.PropertyId
import org.usvm.ts.pbt.model.PropertyInput
import org.usvm.ts.pbt.model.TypeScriptEntryPoint
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FastCheckStatementConversionTest {
    @Test
    fun `inline assignments have separate counts with and without a following statement`(@TempDir directory: Path) {
        val property = PropertyDefinition(
            id = PropertyId("example.inline-statements"),
            inputs = listOf(PropertyInput(name = "value", domain = BooleanDomain)),
            predicate = TypeScriptEntryPoint(module = "property.ts", exportName = "predicate"),
        )
        val configuration = PropertyRunConfiguration(
            seed = 42,
            numRuns = 1,
            timeoutMillis = 5_000,
            coverageRequest = PropertyCoverageRequest(
                scopes = setOf(CoverageScope.PROPERTY_ENTRY_POINTS),
                admittedOnly = true,
            ),
        )
        val backend = FastCheckBackend(sourceRoots = listOf(directory))

        for (taken in listOf(false, true)) {
            val source = """
                class Box {
                    height = 1;
                    depth = 1;
                    clean(value: boolean) {
                        if (value) this.height = 0;
                        if (value) this.depth = 0;
                    }
                }
                export function predicate(_input: boolean): boolean {
                    const box = new Box();
                    box.clean(false);
                    box.clean($taken);
                    const expected = $taken ? 0 : 1;
                    return box.height === expected && box.depth === expected;
                }
            """.trimIndent()
            directory.resolve("property.ts").writeText(source)

            val result = backend.run(property, configuration)

            assertEquals(PropertyRunStatus.SUCCESS, result.status)
            val statements = assertNotNull(result.coverage).files.single().statements
            assertEquals(statements.size, statements.distinctBy { it.statementId }.size)
            val expectedHits = if (taken) 1L else 0L
            for (body in listOf("this.height = 0;", "this.depth = 0;")) {
                val range = inlineRange(source, body)
                assertEquals(expectedHits, statements.single { it.location == range }.hits, body)
            }
        }
    }

    private fun inlineRange(source: String, body: String): SourceRange {
        val lines = source.lines()
        val index = lines.indexOfFirst { it.contains(body) }
        val column = lines[index].indexOf(body)
        return SourceRange(
            start = SourcePosition(line = index + 1, column = column),
            end = SourcePosition(line = index + 1, column = column + body.length),
        )
    }

    @Test
    fun `large TypeScript statement reports use the remaining coverage budget`() {
        val directory = createTempDirectory(prefix = "large-admitted-statements-")
        val marker = directory.resolve("completed")
        val increments = 20_000
        val largeFunction = "    count++;\n".repeat(increments)
        val source = """
            import { writeFileSync } from 'node:fs';
            function unused(): number {
                return -1;
            }
            export function predicate(_value: boolean): boolean {
                let count = 0;
            ${largeFunction.trimEnd()}
                writeFileSync(${JsonPrimitive(marker.toString())}, String(count));
                return count === $increments;
            }
        """.trimIndent()
        directory.resolve("property.ts").writeText(source)
        val coverageRequest = PropertyCoverageRequest(
            scopes = setOf(CoverageScope.PROPERTY_ENTRY_POINTS),
            admittedOnly = true,
        )
        val configuration = PropertyRunConfiguration(
            seed = 42,
            numRuns = 1,
            timeoutMillis = 10_000,
            coverageRequest = coverageRequest,
        )
        val property = PropertyDefinition(
            id = PropertyId("example.large-statements"),
            inputs = listOf(PropertyInput(name = "value", domain = BooleanDomain)),
            predicate = TypeScriptEntryPoint(module = "property.ts", exportName = "predicate"),
        )
        val backend = FastCheckBackend(sourceRoots = listOf(directory))
        val client = FastCheckProcessClient(adapterEntryPoint = FastCheckRuntime.executionEntryPoint())
        val request = FastCheckExecutionRequest(
            manifest = property.toManifest(),
            seed = configuration.seed,
            sourceRoots = listOf(directory.toRealPath().toString()),
            numRuns = configuration.numRuns,
            timeoutMillis = configuration.timeoutMillis,
            coverageRequest = coverageRequest,
            admittedCoverage = true,
        )

        try {
            val completed = backend.run(property, configuration)

            assertEquals(PropertyRunStatus.SUCCESS, completed.status)
            assertEquals(increments.toString(), marker.readText())
            val hits = assertNotNull(completed.coverage).files.single().statements
            val lines = source.lines().map(String::trim)
            val coveredIncrements = hits.count { statement ->
                lines[statement.location.start.line - 1] == "count++;" && statement.hits == 1L
            }
            assertEquals(increments, coveredIncrements)
            val uncalledLine = lines.indexOf("return -1;") + 1
            assertEquals(0L, hits.single { it.location.start.line == uncalledLine }.hits)

            marker.deleteIfExists()
            var readsAfterProperty = 0
            val partial = client.check(request = request, remainingMillis = {
                if (Files.exists(marker) && readsAfterProperty++ >= 1) 0L else 20_000L
            })

            assertEquals(PropertyRunStatus.SUCCESS, partial.status)
            assertEquals(1, partial.numRuns)
            assertEquals(increments.toString(), marker.readText())
            val coverage = assertNotNull(partial.coverage)
            assertEquals(1, coverage.admittedInvocations)
            assertTrue(coverage.files.single().statements.isEmpty())
            val hasPartialStatements = coverage.diagnostics.any { diagnostic ->
                diagnostic.code == FastCheckDiagnosticCode.COVERAGE_STATEMENT_PARTIAL
            }
            assertTrue(hasPartialStatements)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
