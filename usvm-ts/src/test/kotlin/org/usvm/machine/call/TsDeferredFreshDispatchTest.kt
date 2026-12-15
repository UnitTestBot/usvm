package org.usvm.machine.call

import io.ksmt.utils.asExpr
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.loadEtsFileAutoConvert
import org.junit.jupiter.api.Test
import org.usvm.PathSelectionStrategy
import org.usvm.SolverType
import org.usvm.StateCollectionStrategy
import org.usvm.UBoolExpr
import org.usvm.UExpr
import org.usvm.UMachineOptions
import org.usvm.machine.TsAnalysisStopReason
import org.usvm.machine.TsInterpreterObserver
import org.usvm.machine.TsMachine
import org.usvm.machine.TsMachineAnalysisResult
import org.usvm.machine.TsOptions
import org.usvm.machine.state.TsMethodResult
import org.usvm.machine.state.TsState
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.getResourcePath
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration

class TsDeferredFreshDispatchTest : TsMethodTestRunner() {
    override val scene = EtsScene(
        projectFiles = listOf(
            loadEtsFileAutoConvert(
                getResourcePath("/baseline/CallFallbackBaseline.ts"),
                provider = EtsIrProvider.TS_FRONTEND,
            ),
        ),
    )

    @Test
    fun `inapplicable model falls back once without deferring the call`() {
        val model = model(methodName = "external") { _, _ -> null }

        val (result, outcomes) = analyze(model, methodName = "declaredMethodWithoutBodyContinues")

        assertEquals(expected = 1, actual = result.deferredFresh?.snapshots)
        assertEquals(expected = 0, actual = result.deferredFresh?.queued)
        assertEquals(TsUnknownCallOutcome.FRESH_SYMBOLIC_RETURN, outcomes.single())
        assertIs<TsMethodResult.Success>(result.states.single().methodResult)
    }

    @Test
    fun `a model with a stop policy cannot produce a deferred fresh alternative`() {
        val model = model(methodName = "external", policy = TsResidualCallPolicy.STOP_PATH) { state, _ ->
            normal(guard = state.ctx.trueExpr)
        }

        val (result, outcomes) = analyze(model, methodName = "declaredMethodWithoutBodyContinues")

        assertEquals(expected = 0, actual = result.deferredFresh?.snapshots)
        assertEquals(expected = 0, actual = result.deferredFresh?.queued)
        assertEquals(TsUnknownCallOutcome.MODEL_APPLIED, outcomes.single())
        assertIs<TsMethodResult.Success>(result.states.single().methodResult)
    }

    @Test
    fun `partial model keeps its ordinary residual without a deferred third path`() {
        val model = model(methodName = "convert") { state, call ->
            val argument = requireNotNull(call.arguments.single().resolved).asExpr(state.ctx.boolSort)
            normal(guard = argument, residualGuard = state.ctx.mkNot(argument)) { argument }
        }

        val (result, outcomes) = analyze(model, methodName = "modeledUnknownCallForks")

        assertEquals(expected = 1, actual = result.deferredFresh?.snapshots)
        assertEquals(expected = 0, actual = result.deferredFresh?.queued)
        assertEquals(expected = 2, actual = result.states.size)
        assertTrue(result.states.all { it.deferredFreshCallSite == null })
        assertEquals(listOf(TsUnknownCallOutcome.MODEL_APPLIED, TsUnknownCallOutcome.FRESH_SYMBOLIC_RETURN), outcomes)
    }

    @Test
    fun `complete model with an assume false guard prunes without deferring a fresh return`() {
        val model = model(methodName = "value") { state, _ ->
            normal(guard = state.ctx.falseExpr)
        }

        val (result, outcomes) = analyze(model, methodName = "freshUnknownCallResult")

        assertEquals(expected = 1, actual = result.deferredFresh?.snapshots)
        assertEquals(expected = 0, actual = result.deferredFresh?.queued)
        assertEquals(TsUnknownCallOutcome.MODEL_APPLIED, outcomes.single())
        assertTrue(result.states.isEmpty())
    }

    private fun model(
        methodName: String,
        policy: TsResidualCallPolicy? = null,
        execution: (TsState, TsUnknownCall) -> TsUnknownCallModelExecution?,
    ): TsUnknownCallModel = object : TsUnknownCallModel {
        override val id = "test-$methodName"
        override val target = TsUnknownCallTarget(methodName = methodName)

        override fun residualPolicy(state: TsState, call: TsUnknownCall) = policy
        override fun apply(state: TsState, call: TsUnknownCall) = execution(state, call)
    }

    private fun normal(
        guard: UBoolExpr,
        residualGuard: UBoolExpr? = null,
        result: TsState.() -> UExpr<*> = { ctx.mkUndefinedValue() },
    ): TsUnknownCallModelExecution {
        val successor = TsUnknownCallModelSuccessor(
            guard = guard,
            completion = TsUnknownCallModelCompletion.Normal(result),
        )
        return TsUnknownCallModelExecution(successors = listOf(successor), residualGuard = residualGuard)
    }

    private fun analyze(
        model: TsUnknownCallModel,
        methodName: String,
    ): Pair<TsMachineAnalysisResult, List<TsUnknownCallOutcome>> {
        val method = getMethod(methodName = methodName, className = "CallFallbackBaseline")
        val outcomes = mutableListOf<TsUnknownCallOutcome>()
        val observer = object : TsInterpreterObserver {
            override fun onUnknownCall(event: TsUnknownCallEvent) {
                outcomes += event.outcome
            }
        }
        val machineOptions = UMachineOptions(
            pathSelectionStrategies = listOf(PathSelectionStrategy.BFS),
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            stopOnCoverage = 0,
            stopOnTargetsReached = false,
            stepsFromLastCovered = 3_500L,
            timeout = Duration.INFINITE,
            solverType = SolverType.YICES,
            solverTimeout = Duration.INFINITE,
            typeOperationsTimeout = Duration.INFINITE,
        )

        val result = TsMachine(
            scene = scene,
            options = machineOptions,
            tsOptions = TsOptions(
                unknownCallFallback = TsResidualCallPolicy.FRESH_SYMBOLIC_RETURN,
                maxDeferredFreshCalls = 1,
            ),
            observer = observer,
            unknownCallModels = TsUnknownCallModelCatalog(models = listOf(model)),
        ).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(method))
        }

        assertEquals(TsAnalysisStopReason.EXHAUSTED, result.stopReason)
        assertFalse(result.engineFailed)
        assertFalse(result.unsupportedCall)
        assertTrue(result.unsupportedPaths.isEmpty())
        return result to outcomes
    }
}
