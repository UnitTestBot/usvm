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

class MapCapacityTest : TsMethodTestRunner() {
    private val source = getResourcePath("/models/map-capacity")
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
    fun `large known arrays preserve holes, explicit undefined, and callback changes`() {
        for ((method, applicationCount) in mapOf("sparseMutationAndUndefined" to 2, "atCapacity" to 1)) {
            val (numbers, applications, _) = analyze(method)

            assertEquals(setOf(1.0), numbers, method)
            assertEquals(applicationCount, applications.count { it == MAP_ID }, method)
        }
    }

    @Test
    fun `larger bound stays confined to built-in map`() {
        val (customReturn, customApplications, _) = analyze("customMap")
        assertEquals(setOf(1.0), customReturn)
        assertTrue(customApplications.isEmpty())

        for (method in listOf("aboveCapacity", "unrelatedArrayRoutine")) {
            val (numbers, applications, events) = analyze(method)

            assertTrue(numbers.isEmpty(), method)
            assertTrue(applications.isEmpty(), method)
            assertTrue(events.any { it.outcome == TsUnknownCallOutcome.PATH_STOPPED }, method)
        }
    }

    @Test
    fun `Node confirms fixture results`() {
        val methods = listOf(
            "sparseMutationAndUndefined",
            "atCapacity",
            "aboveCapacity",
            "customMap",
            "unrelatedArrayRoutine",
        )
        val assertions = methods.joinToString(separator = "\n") { method ->
            "if (MapCapacityCases.$method() !== 1) throw Error('$method');"
        }
        assertNodeReplay(
            source = source.resolve("MapCapacityCases.ts").readText() + "\n" + assertions,
            directory = directory,
            name = "native-map-capacity",
            timeoutMessage = "Native map capacity check timed out",
        )
    }

    private fun analyze(methodName: String): Triple<Set<Double>, List<String>, List<TsUnknownCallEvent>> {
        val method = getMethod(methodName, className = "MapCapacityCases")
        val events = mutableListOf<TsUnknownCallEvent>()
        val observer = object : TsInterpreterObserver {
            override fun onUnknownCall(event: TsUnknownCallEvent) {
                events += event
            }
        }
        val tsOptions = TsOptions(
            eraseTypeAssertions = true,
            unknownCallModelSelection = TsUnknownCallModelSelection.Only(setOf(MAP_ID, "ts.array.reverse")),
            unknownCallFallback = TsResidualCallPolicy.STOP_PATH,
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
        val numbers = outcome.states.map { state ->
            assertIs<TsTestValue.TsNumber>(TsTestResolver().resolve(method, state).returnValue).number
        }.toSet()
        val applications = events.mapNotNull { (it.decision as? TsUnknownCallDecision.ModelApplied)?.modelId }
        return Triple(numbers, applications, events)
    }

    private companion object {
        const val MAP_ID = "ts.array.map"
    }
}
