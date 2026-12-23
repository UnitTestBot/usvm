package org.usvm.machine.expr

import org.junit.jupiter.api.io.TempDir
import org.usvm.PathSelectionStrategy
import org.usvm.StateCollectionStrategy
import org.usvm.api.TsTest
import org.usvm.api.TsTestValue
import org.usvm.machine.TsMachine
import org.usvm.machine.TsMachineAnalysisResult
import org.usvm.machine.TsOptions
import org.usvm.machine.call.TsResidualCallPolicy
import org.usvm.machine.call.TsUnknownCallModelSelection
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import org.usvm.util.assertNodeReplay
import org.usvm.util.getResourcePath
import org.usvm.util.jsString
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class OrderedRegExpRuntimeTest : TsMethodTestRunner() {
    private val source = "/models/OrderedRegExpRuntime.ts"
    override val scene = loadScene(source)
    private val regressionMethods = listOf(
        "moveCaptures",
        "findLeftmostAndFirst",
        "backtrackingPreservesCaptureOrder",
        "whitespaceDotAndAbsoluteEnd",
        "nativeExecOnLinearPattern",
    )

    @TempDir
    lateinit var directory: Path

    init {
        options = options.copy(
            pathSelectionStrategies = listOf(PathSelectionStrategy.BFS),
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            stopOnCoverage = 0,
            throwExceptionOnStepFailure = true,
        )
    }

    @Test
    fun capturesAndBacktracking() {
        for (name in regressionMethods) {
            val tests = analyze(name)

            assertEquals(setOf(1.0), tests.map { assertIs<TsTestValue.TsNumber>(it.returnValue).number }.toSet(), name)
        }
    }

    @Test
    fun symbolicResultsReplay() {
        val tests = analyze("symbolic")
        val outcomes = tests.map { assertIs<TsTestValue.TsBoolean>(it.returnValue).value }.toSet()

        assertEquals(setOf(false, true), outcomes)
        val witnesses = tests.joinToString(separator = "\n") { test ->
            val input = assertIs<TsTestValue.TsString>(test.before.parameters.single()).value
            val value = assertIs<TsTestValue.TsBoolean>(test.returnValue).value
            val sourceString = jsString(input)
            "if (OrderedRegExpRuntime.symbolic($sourceString) !== $value) throw Error('symbolic mismatch');"
        }
        nativeReplay(witnesses)
    }

    @Test
    fun literalTestRemainsPrecise() {
        val tests = analyze("plainTest")

        val values = tests.map { assertIs<TsTestValue.TsBoolean>(it.returnValue).value }.toSet()
        assertEquals(setOf(true), values)
    }

    @Test
    fun nativeConformance() {
        val assertions = regressionMethods.joinToString(separator = "\n") { name ->
            "if (OrderedRegExpRuntime.$name() !== 1) throw Error('$name');"
        }
        nativeReplay(assertions)
    }

    @Test
    fun unsupportedFlagsRemainResidual() {
        assertTrue(analyze("flagsStayResidual").isEmpty())
    }

    @Test
    fun oversizedInputIsStoppedWithoutTruncation() {
        val outcome = analyzeOutcome("overBudget", maxArraySize = 256)

        assertTrue(outcome.states.isEmpty())
        val hitOrderedMatchLimit = outcome.unsupportedPaths.any { "exceeds UTF-16 bound 128" in it }
        assertTrue(hitOrderedMatchLimit, outcome.unsupportedPaths.toString())
        nativeReplay("if (!OrderedRegExpRuntime.overBudget()) throw Error('overBudget');")
    }

    private fun analyze(name: String): List<TsTest> {
        val method = getMethod(name, className = "OrderedRegExpRuntime")
        val outcome = analyzeOutcome(name, maxArraySize = 8)
        return outcome.states.map { state -> TsTestResolver().resolve(method, state) }
    }

    private fun analyzeOutcome(name: String, maxArraySize: Int): TsMachineAnalysisResult {
        val method = getMethod(name, className = "OrderedRegExpRuntime")
        val runtime = TsOptions(
            maxArraySize = maxArraySize,
            unknownCallModelSelection = TsUnknownCallModelSelection.Only(emptySet()),
            unknownCallFallback = TsResidualCallPolicy.FRESH_SYMBOLIC_RETURN,
        )

        val outcome = TsMachine(scene = scene, options = options, tsOptions = runtime).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(method))
        }

        assertFalse(outcome.engineFailed, name)
        return outcome
    }

    private fun nativeReplay(assertions: String) {
        assertNodeReplay(
            source = getResourcePath(source).readText() + "\n" + assertions,
            directory = directory,
            name = "ordered-regexp",
            timeoutMessage = "Ordered RegExp native validation timed out",
        )
    }
}
