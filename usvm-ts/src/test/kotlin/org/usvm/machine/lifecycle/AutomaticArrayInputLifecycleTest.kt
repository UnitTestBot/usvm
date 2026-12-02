package org.usvm.machine.lifecycle

import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsScene
import org.junit.jupiter.api.Test
import org.usvm.StateCollectionStrategy
import org.usvm.api.TsTestValue
import org.usvm.machine.TsInterpreterObserver
import org.usvm.machine.TsMachine
import org.usvm.machine.TsMachineAnalysisResult
import org.usvm.machine.TsOptions
import org.usvm.machine.buildTsLifecycleScenarios
import org.usvm.machine.call.TsUnknownCallDecision
import org.usvm.machine.call.TsUnknownCallEvent
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AutomaticArrayInputLifecycleTest : TsMethodTestRunner() {
    override val scene: EtsScene = loadScene(resourcePath = "/samples/lang/AutomaticArrayInputLifecycle.ts")

    @Test
    fun `dense singleton input invokes the callback on a symbolic element`() {
        val target = scene.projectClasses.single { it.name == "AutomaticArrayInputLifecycle" }
        val scenarios = buildTsLifecycleScenarios(scene = scene, target = target)
        val direct = scenarios.methods.single { it.name == "array.call.classify" }
        val stateful = scenarios.methods.single { it.name == "array.state.record.report" }

        val (directAnalysis, directEvents) = analyze(scenarios.scene, direct)
        val (statefulAnalysis, statefulEvents) = analyze(scenarios.scene, stateful)

        assertFalse(directAnalysis.unsupportedCall)
        assertFalse(statefulAnalysis.unsupportedCall)
        assertEquals(setOf(0.0, 1.0), directAnalysis.returnedNumbers())
        assertEquals(setOf(11.0, 17.0), statefulAnalysis.returnedNumbers())
        assertTrue(directEvents.any { it.decision == TsUnknownCallDecision.ModelApplied("ts.array.forEach") })
        assertTrue(statefulEvents.any { it.decision == TsUnknownCallDecision.ModelApplied("ts.array.forEach") })
    }

    @Test
    fun `disabling array witnesses preserves prior driver entries and the symbolic array residual`() {
        val target = scene.projectClasses.single { it.name == "AutomaticArrayInputLifecycle" }
        val default = buildTsLifecycleScenarios(scene = scene, target = target)
        val disabled = buildTsLifecycleScenarios(scene = scene, target = target, materializeArrayInputs = false)
        val originalMethod = target.methods.single { it.name == "classify" }

        val (analysis, events) = analyze(disabled.scene, originalMethod)

        val expectedEntries = default.methods.filterNot { it.name.startsWith("array.") }.map { it.signature }
        assertEquals(expectedEntries, disabled.methods.map { it.signature })
        assertTrue(disabled.methods.any { it.name == "state.record.report" })
        assertTrue(analysis.states.isEmpty())
        assertTrue(analysis.unsupportedCall)
        assertTrue(events.any { it.callee.name == "forEach" && it.decision is TsUnknownCallDecision.ResidualFallback })
    }

    private fun analyze(scene: EtsScene, method: EtsMethod): Pair<TsMachineAnalysisResult, List<TsUnknownCallEvent>> {
        val machineOptions = options.copy(
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            stopOnCoverage = 0,
            throwExceptionOnStepFailure = true,
        )
        val events = mutableListOf<TsUnknownCallEvent>()
        val observer = object : TsInterpreterObserver {
            override fun onUnknownCall(event: TsUnknownCallEvent) {
                events += event
            }
        }
        val tsOptions = TsOptions(eraseTypeAssertions = true)

        val analysis = TsMachine(
            scene = scene,
            options = machineOptions,
            tsOptions = tsOptions,
            observer = observer,
        ).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(method))
        }

        assertFalse(analysis.engineFailed)
        return analysis to events
    }

    private fun TsMachineAnalysisResult.returnedNumbers(): Set<Double> {
        val resolver = TsTestResolver()
        return states.map { assertIs<TsTestValue.TsNumber>(resolver.resolveReturnedValue(it)).number }.toSet()
    }
}
