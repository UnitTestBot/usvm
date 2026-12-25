package org.usvm.ts.pbt.campaign

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import org.usvm.ts.pbt.backend.PropertyRunConfiguration
import org.usvm.ts.pbt.backend.PropertyRunResult
import org.usvm.ts.pbt.backend.PropertyRunStatus
import org.usvm.ts.pbt.model.JsConcreteValue
import org.usvm.ts.pbt.model.PropertyId
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class DecisionHistoryReaderTest {
    private val examples = listOf(listOf(JsConcreteValue.number(1.0)), listOf(JsConcreteValue.number(-1.0)))
    private val configuration = PropertyRunConfiguration(numRuns = 2, examples = examples)
    private val result = PropertyRunResult(
        propertyId = PropertyId("decision.history"),
        status = PropertyRunStatus.SUCCESS,
        seed = 1,
        replayPath = null,
        counterexample = null,
        numRuns = 2,
        numSkips = 0,
        numShrinks = 0,
        failure = null,
        executionTimeMillis = 1,
    )

    @Test
    fun `a skipped or incomplete history never reads a trace`(@TempDir root: Path) {
        withTrace(root.resolve("absent.json")) {
            assertNull(decisionHistoryForExamples(configuration, null))
            assertNull(decisionHistoryForExamples(configuration, result.copy(numSkips = 1)))
            assertNull(decisionHistoryForExamples(configuration, result.copy(numRuns = 1)))
            assertNull(decisionHistoryForExamples(configuration.copy(numRuns = 3), result))
            assertNull(decisionHistoryForExamples(configuration.copy(replayPath = "0"), result))
        }
    }

    @Test
    fun `the same values in a different order cannot reuse the trace`(@TempDir root: Path) {
        val trace = root.resolve("trace.json")
        // SHA-256 of the raw binary64 hex strings for 1 then -1, separated by one newline.
        Files.writeString(
            trace,
            """
                {
                  "mode":"full","sha256":"${"a".repeat(64)}","count":2,
                  "inputHash":"c0c4474851476470b34fe32d148b4553f86f3f170dbbad20f36158fc965b7457",
                  "sites":[{"id":1,"kind":"if","start":4,"end":8}],"hits":[1,-1],"pairs":[]
                }
            """.trimIndent(),
        )
        val reversed = configuration.copy(examples = examples.reversed())

        withTrace(trace) {
            val history = decisionHistoryForExamples(configuration, result)

            assertEquals(setOf(1, -1), history?.hits)
            assertEquals(emptyList(), history?.pairs)
            assertFailsWith<IllegalArgumentException> { decisionHistoryForExamples(reversed, result) }
        }
    }

    private fun withTrace(trace: Path, action: () -> Unit) {
        val key = "usvm.pbt.decisionHistory"
        val previous = System.setProperty(key, trace.toString())
        try {
            action()
        } finally {
            if (previous == null) System.clearProperty(key) else System.setProperty(key, previous)
        }
    }
}
