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
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TsObjectOwnPropertyModelsTest : TsMethodTestRunner() {
    private val source = getResourcePath("/models/object-own-properties")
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
    fun `own property models agree with Node on values and effects`() {
        for ((method, modelIds) in cases) {
            val outcome = analyze(method, selectedIds = modelIds)

            assertEquals(setOf(1.0), outcome.numbers(), method)
            assertEquals(modelIds, outcome.appliedModels(), method)
        }
    }

    @Test
    fun `project-owned targets retain their methods`() {
        val shadow = analyze("projectObjectRetainsItsMethod", selectedIds = allIds)

        assertEquals(setOf(1.0), shadow.numbers())
        assertTrue(shadow.appliedModels().isEmpty())
    }

    @Test
    fun `undetermined reinsertion order and disabled models stay residual`() {
        val reinserted = analyze("reinsertedKeyOrder", selectedIds = allIds)
        val disabled = analyze("keysInNativeOrder", selectedIds = emptySet())

        for (outcome in listOf(reinserted, disabled)) {
            assertTrue(outcome.values.isEmpty(), "$outcome")
            assertEquals(TsUnknownCallOutcome.PATH_STOPPED, outcome.events.last().outcome)
            assertTrue(outcome.appliedModels().isEmpty())
        }
    }

    @Test
    fun `Node confirms test program outcomes`() {
        val nativeMethods = cases.keys + listOf(
            "projectObjectRetainsItsMethod", "reinsertedKeyOrder",
        )
        val assertions = nativeMethods.joinToString(separator = "\n") { method ->
            "if (OwnProperties.$method() !== 1) throw Error('$method');"
        }

        assertNodeReplay(
            source = source.resolve("OwnProperties.ts").readText() + "\n" + assertions,
            directory = directory,
            name = "native-object-own-properties",
            timeoutMessage = "Native Object own-property regression timed out",
        )
    }

    private fun analyze(methodName: String, selectedIds: Set<String>): AnalysisResult {
        val method = getMethod(methodName, className = "OwnProperties")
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
        return AnalysisResult(outcome.states.map { TsTestResolver().resolve(method, it).returnValue }, events)
    }

    private data class AnalysisResult(val values: List<TsTestValue>, val events: List<TsUnknownCallEvent>) {
        fun appliedModels(): Set<String> = events.mapNotNull { event ->
            (event.decision as? TsUnknownCallDecision.ModelApplied)?.modelId
        }.toSet()

        fun numbers(): Set<Double> = values.map { assertIs<TsTestValue.TsNumber>(it).number }.toSet()
    }

    private val cases = mapOf(
        "keysInNativeOrder" to setOf("ts.object.keys"),
        "appendingAndOverwritingPreserveOrder" to setOf("ts.object.entries"),
        "valuesPreserveKindsAndIdentity" to setOf("ts.object.values"),
        "entriesFromSparseArray" to setOf("ts.object.entries"),
        "hasOwnDistinguishesUndefinedAndHoles" to setOf("ts.object.hasOwn"),
        "primitiveEnumerability" to setOf("ts.object.keys", "ts.object.values"),
        "nullishThrows" to setOf("ts.object.keys", "ts.object.values", "ts.object.entries", "ts.object.hasOwn"),
    )
    private val allIds = cases.values.flatten().toSet()
}
