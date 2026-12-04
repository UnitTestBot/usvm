package org.usvm.machine.call

import org.jacodb.ets.utils.loadEtsProjectAutoConvert
import org.junit.jupiter.api.io.TempDir
import org.usvm.PathSelectionStrategy
import org.usvm.StateCollectionStrategy
import org.usvm.api.TsTestValue
import org.usvm.machine.TsInterpreterObserver
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import org.usvm.util.assertNodeReplay
import org.usvm.util.getResourcePath
import java.nio.file.Path
import kotlin.io.path.copyTo
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TsArrayPredicateEtsIrModelTest : TsMethodTestRunner() {
    private val source = getResourcePath("/models/array-predicates")
    override val scene = loadEtsProjectAutoConvert(source, useArkAnalyzerTypeInference = null)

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
    fun `predicate models run independently with native callback order and effects`() {
        for ((method, modelId) in modeledOperations) {
            val result = analyze(method, selectedIds = setOf(modelId))

            assertEquals(setOf(1.0), result.returnedNumbers(), method)
            assertTrue(modelId in result.appliedModels, "$method: ${result.events}")
        }
    }

    @Test
    fun `old model selection leaves each predicate residual`() {
        val predicates = modeledOperations.values.toSet()
        val previousIds = TsBuiltInUnknownCallModels.catalog().modelIds.toSet() - predicates
        val operations = listOf(
            "someStopsOnTruthy",
            "everyStopsOnFalsy",
            "filterCompactsVisitedValues",
            "findVisitsHolesAndReturnsOriginalValue",
            "findIndexVisitsTruncatedSlots",
        )
        for (method in operations) {
            val result = analyze(method, selectedIds = previousIds)

            assertTrue(result.values.isEmpty(), method)
            assertEquals(TsUnknownCallOutcome.PATH_STOPPED, result.events.last().outcome, method)
            assertTrue(result.appliedModels.none { it in predicates }, method)
        }
    }

    @Test
    fun `nondefault callback receiver and arrays beyond the length bound stay residual`() {
        val cases = mapOf("nonUndefinedThisArg" to "ts.array.some", "overCapacity" to "ts.array.every")
        for ((method, modelId) in cases) {
            val result = analyze(method, selectedIds = setOf(modelId))

            assertTrue(result.values.isEmpty(), method)
            assertEquals(TsUnknownCallOutcome.PATH_STOPPED, result.events.last().outcome, method)
            assertTrue(modelId !in result.appliedModels, method)
        }
    }

    @Test
    fun `sloppy unbound callback stays residual`() {
        val result = analyze(
            methodName = "sloppyCallback",
            selectedIds = setOf("ts.array.some"),
            className = "ArrayPredicateSloppy",
        )

        assertTrue(result.values.isEmpty())
        assertEquals(TsUnknownCallOutcome.PATH_STOPPED, result.events.last().outcome)
        assertTrue(result.appliedModels.isEmpty())
    }

    @Test
    fun `same-named project method retains its executable body`() {
        val result = analyze(methodName = "projectSome", selectedIds = setOf("ts.array.some"))

        assertEquals(setOf(1.0), result.returnedNumbers())
        assertTrue(result.appliedModels.isEmpty())
    }

    @Test
    fun `Node confirms the source-level predicate outcomes`() {
        source.resolve("Predicates.ts").copyTo(directory.resolve("Predicates.ts"))
        val methods = modeledOperations.keys + listOf("nonUndefinedThisArg", "overCapacity", "projectSome")
        val assertions = methods.joinToString(separator = "\n") { method ->
            "if (ArrayPredicateOperations.$method() !== 1) throw Error('$method');"
        }

        val sloppySource = source.resolve("ArrayPredicateSloppy.ts").readText()
        assertNodeReplay(
            source = sloppySource + "\nif (!ArrayPredicateSloppy.sloppyCallback()) throw Error('sloppyCallback');",
            directory = directory,
            name = "native-array-predicate-sloppy",
            timeoutMessage = "Native sloppy callback regression timed out",
        )
        assertNodeReplay(
            source = source.resolve("ArrayPredicateOperations.ts").readText() + "\n" + assertions,
            directory = directory,
            name = "native-array-predicates",
            timeoutMessage = "Native array predicate regression timed out",
        )
    }

    private fun analyze(
        methodName: String,
        selectedIds: Set<String>,
        className: String = "ArrayPredicateOperations",
    ): AnalysisResult {
        val method = getMethod(methodName, className = className)
        val events = mutableListOf<TsUnknownCallEvent>()
        val observer = object : TsInterpreterObserver {
            override fun onUnknownCall(event: TsUnknownCallEvent) {
                events += event
            }
        }
        val tsOptions = TsOptions(
            eraseTypeAssertions = true,
            unknownCallModelSelection = TsUnknownCallModelSelection.Only(selectedIds),
        )

        val outcome = TsMachine(
            scene = scene,
            options = options,
            tsOptions = tsOptions,
            observer = observer,
        ).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(method))
        }

        assertFalse(outcome.engineFailed, methodName)
        val values = outcome.states.map { state -> TsTestResolver().resolve(method, state).returnValue }
        return AnalysisResult(values, events)
    }

    private data class AnalysisResult(val values: List<TsTestValue>, val events: List<TsUnknownCallEvent>) {
        val appliedModels = events.mapNotNull { event ->
            (event.decision as? TsUnknownCallDecision.ModelApplied)?.modelId
        }

        fun returnedNumbers(): Set<Double> = values.map { assertIs<TsTestValue.TsNumber>(it).number }.toSet()
    }

    private val modeledOperations = mapOf(
        "someStopsOnTruthy" to "ts.array.some",
        "everyStopsOnFalsy" to "ts.array.every",
        "everyUsesOriginalLength" to "ts.array.every",
        "filterCompactsVisitedValues" to "ts.array.filter",
        "filterCallsNamedImport" to "ts.array.filter",
        "findVisitsHolesAndReturnsOriginalValue" to "ts.array.find",
        "findIndexVisitsTruncatedSlots" to "ts.array.findIndex",
        "findIndexIgnoresAppendedSlots" to "ts.array.findIndex",
        "findReturnsUndefinedWithoutMatch" to "ts.array.find",
        "callbackThrows" to "ts.array.some",
    )
}
