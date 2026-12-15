package org.usvm.machine

import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.utils.DEFAULT_ARK_CLASS_NAME
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.loadEtsFileAutoConvert
import org.junit.jupiter.api.Test
import org.usvm.CoverageZone
import org.usvm.PathSelectionStrategy
import org.usvm.SolverType
import org.usvm.StateCollectionStrategy
import org.usvm.UMachineOptions
import org.usvm.UPathSelector
import org.usvm.machine.call.TsResidualCallPolicy
import org.usvm.machine.call.TsUnknownCallEvent
import org.usvm.machine.call.TsUnknownCallOutcome
import org.usvm.machine.state.TsMethodResult
import org.usvm.machine.state.TsState
import org.usvm.statistics.UMachineObserver
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.getResourcePath
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** Machine queue and step accounting only. An opaque result does not establish JavaScript reachability. */
class TsDeferredFreshBudgetTest : TsMethodTestRunner() {
    override val scene = EtsScene(
        projectFiles = listOf(
            loadEtsFileAutoConvert(
                getResourcePath("/models/NumericIntrinsicModels.ts"),
                provider = EtsIrProvider.TS_FRONTEND,
            ),
        ),
    )

    @Test
    fun `the last model step leaves a dormant snapshot and one extra step resumes it exactly once`() {
        val abs = getMethod(methodName = "symbolicAbs", className = DEFAULT_ARK_CLASS_NAME)
        val methods = listOf(abs)
        val modelSteps = countModelSteps(methods)

        val waiting = analyze(methods, stepLimit = modelSteps)
        val started = analyze(methods, stepLimit = modelSteps + 1uL)

        assertEquals(expected = TsAnalysisStopReason.STOPPED, actual = waiting.result.stopReason)
        assertEquals(expected = modelSteps, actual = waiting.steps)
        assertEquals(expected = TsUnknownCallOutcome.MODEL_APPLIED, actual = waiting.calls.single().outcome)
        val waitingStats = assertNotNull(waiting.result.deferredFresh)
        assertEquals(expected = 1, actual = waitingStats.snapshots)
        assertEquals(expected = 1, actual = waitingStats.queued)
        assertEquals(expected = 1, actual = waitingStats.pending)
        assertEquals(expected = 0, actual = waitingStats.resumed)
        assertFalse(waitingStats.primaryRemaining)
        assertFalse(waitingStats.alternativesRemaining)
        assertNull(waitingStats.sites.single().resumedAtStep)
        assertTrue(waiting.suspended.isEmpty())

        assertEquals(expected = TsAnalysisStopReason.STOPPED, actual = started.result.stopReason)
        assertEquals(expected = modelSteps + 1uL, actual = started.steps)
        assertEquals(
            expected = listOf(TsUnknownCallOutcome.MODEL_APPLIED, TsUnknownCallOutcome.FRESH_SYMBOLIC_RETURN),
            actual = started.calls.map { it.outcome },
        )
        val startedStats = assertNotNull(started.result.deferredFresh)
        assertEquals(expected = 1, actual = startedStats.resumed)
        assertEquals(expected = 0, actual = startedStats.pending)
        assertEquals(expected = 0, actual = startedStats.skipped)
        assertFalse(startedStats.primaryRemaining)
        assertTrue(startedStats.alternativesRemaining)
        assertEquals(expected = modelSteps + 1uL, actual = startedStats.sites.single().resumedAtStep)

        val active = started.suspended.single()
        assertSame(abs, active.entrypoint)
        assertSame(started.calls.first().callSite, active.deferredFreshCallSite)
        assertIs<TsMethodResult.Success.MockedCall>(active.methodResult)
        assertTrue(active.callStack.isNotEmpty())
        assertEquals(expected = waiting.result.states.size, actual = started.result.states.size)
    }

    @Test
    fun `priority starts one step after the threshold and draining preserves both live queues`() {
        val abs = getMethod(methodName = "symbolicAbs", className = DEFAULT_ARK_CLASS_NAME)
        val methods = listOf(abs)
        val control = analyze(methods, stepLimit = null)
        val threshold = control.priorityThreshold()

        val waiting = analyze(methods, stepLimit = threshold, deferredFreshAfterSteps = threshold)
        val started = analyze(methods, stepLimit = threshold + 1uL, deferredFreshAfterSteps = threshold)

        assertEquals(expected = TsAnalysisStopReason.STOPPED, actual = waiting.result.stopReason)
        assertEquals(expected = threshold, actual = waiting.steps)
        assertEquals(expected = TsUnknownCallOutcome.MODEL_APPLIED, actual = waiting.calls.single().outcome)
        val waitingStats = assertNotNull(waiting.result.deferredFresh)
        assertTrue(waitingStats.primaryRemaining)
        assertFalse(waitingStats.alternativesRemaining)
        assertEquals(expected = 1, actual = waitingStats.pending)
        assertNull(waitingStats.sites.single().resumedAtStep)
        assertNull(waiting.suspended.single().deferredFreshCallSite)

        assertEquals(expected = TsAnalysisStopReason.STOPPED, actual = started.result.stopReason)
        assertEquals(expected = threshold + 1uL, actual = started.steps)
        assertEquals(
            expected = listOf(TsUnknownCallOutcome.MODEL_APPLIED, TsUnknownCallOutcome.FRESH_SYMBOLIC_RETURN),
            actual = started.calls.map { it.outcome },
        )
        val startedStats = assertNotNull(started.result.deferredFresh)
        assertTrue(startedStats.primaryRemaining)
        assertTrue(startedStats.alternativesRemaining)
        assertEquals(expected = 0, actual = startedStats.pending)
        assertEquals(expected = 1, actual = startedStats.resumed)
        assertEquals(expected = threshold + 1uL, actual = startedStats.sites.single().resumedAtStep)

        val primary = started.suspended.single { it.deferredFreshCallSite == null }
        val alternative = started.suspended.single { it.deferredFreshCallSite != null }
        assertSame(started.selected[threshold.toInt() - 1], primary)
        assertSame(started.selected.last(), alternative)
        assertSame(started.calls.first().callSite, alternative.deferredFreshCallSite)
        assertIs<TsMethodResult.Success.MockedCall>(alternative.methodResult)
    }

    @Test
    fun `exhausting the prioritized alternative returns to the interrupted model state`() {
        val abs = getMethod(methodName = "symbolicAbs", className = DEFAULT_ARK_CLASS_NAME)
        val methods = listOf(abs)
        val control = analyze(methods, stepLimit = null)
        val threshold = control.priorityThreshold()

        val run = analyze(methods, stepLimit = null, deferredFreshAfterSteps = threshold)

        assertEquals(expected = TsAnalysisStopReason.EXHAUSTED, actual = run.result.stopReason)
        assertEquals(expected = control.steps, actual = run.steps)
        assertTrue(run.suspended.isEmpty())
        val stats = assertNotNull(run.result.deferredFresh)
        assertFalse(stats.primaryRemaining)
        assertFalse(stats.alternativesRemaining)
        assertEquals(expected = threshold + 1uL, actual = stats.sites.single().resumedAtStep)

        val afterThreshold = run.selected.drop(threshold.toInt())
        val alternatives = afterThreshold.takeWhile { it.deferredFreshCallSite != null }
        val remaining = afterThreshold.drop(alternatives.size)
        assertTrue(alternatives.isNotEmpty())
        assertTrue(remaining.isNotEmpty())
        assertSame(run.selected[threshold.toInt() - 1], remaining.first())
        assertTrue(remaining.all { it.deferredFreshCallSite == null })
        assertTrue(run.result.states.any { it.deferredFreshCallSite != null })
        assertNull(run.result.states.last().deferredFreshCallSite)
    }

    @Test
    fun `a priority threshold rejects multiple entry points`() {
        val abs = getMethod(methodName = "symbolicAbs", className = DEFAULT_ARK_CLASS_NAME)
        val integer = getMethod(methodName = "symbolicInteger", className = DEFAULT_ARK_CLASS_NAME)

        assertFailsWith<IllegalArgumentException> {
            analyze(listOf(abs, integer), stepLimit = null, deferredFreshAfterSteps = 1uL)
        }
    }

    @Test
    fun `both entry points finish their model turns before sharing the last step with FRESH`() {
        val abs = getMethod(methodName = "symbolicAbs", className = DEFAULT_ARK_CLASS_NAME)
        val integer = getMethod(methodName = "symbolicInteger", className = DEFAULT_ARK_CLASS_NAME)
        val methods = listOf(abs, integer)
        val modelSteps = countModelSteps(methods)

        val run = analyze(methods, stepLimit = modelSteps + 1uL)

        assertEquals(expected = TsAnalysisStopReason.STOPPED, actual = run.result.stopReason)
        assertEquals(expected = modelSteps + 1uL, actual = run.steps)
        assertEquals(expected = methods.toSet(), actual = run.turns.map { it.first }.toSet())
        assertEquals(expected = modelSteps, actual = run.turns.last().second)
        assertEquals(expected = methods.toSet(), actual = run.result.states.map { it.entrypoint }.toSet())
        assertEquals(expected = TsUnknownCallOutcome.FRESH_SYMBOLIC_RETURN, actual = run.calls.last().outcome)
        assertSame(abs, run.suspended.single().entrypoint)
        val stats = assertNotNull(run.result.deferredFresh)
        assertEquals(expected = 2, actual = stats.queued)
        assertEquals(expected = 1, actual = stats.resumed)
        assertEquals(expected = 1, actual = stats.skipped)
        assertEquals(expected = 0, actual = stats.pending)
    }

    @Test
    fun `coverage reported at the end of the last model turn cancels the pending alternative`() {
        val abs = getMethod(methodName = "symbolicAbs", className = DEFAULT_ARK_CLASS_NAME)
        val integer = getMethod(methodName = "symbolicInteger", className = DEFAULT_ARK_CLASS_NAME)
        val methods = listOf(abs, integer)
        val modelSteps = countModelSteps(methods)
        var reported = false

        val run = analyze(methods, stepLimit = modelSteps + 1uL) { machine, steps ->
            if (steps == modelSteps) {
                reported = machine.markCovered(abs.cfg.stmts)
            }
        }

        assertTrue(reported)
        assertEquals(expected = modelSteps, actual = run.steps)
        assertEquals(expected = TsAnalysisStopReason.EXHAUSTED, actual = run.result.stopReason)
        assertEquals(expected = 2, actual = run.calls.size)
        assertTrue(run.calls.all { it.outcome == TsUnknownCallOutcome.MODEL_APPLIED })
        assertTrue(run.suspended.isEmpty())
        val stats = assertNotNull(run.result.deferredFresh)
        assertEquals(expected = 2, actual = stats.skipped)
        assertEquals(expected = 0, actual = stats.resumed)
        assertEquals(expected = 0, actual = stats.pending)
    }

    private fun Run.priorityThreshold(): ULong {
        assertEquals(expected = TsAnalysisStopReason.EXHAUSTED, actual = result.stopReason)
        val site = assertNotNull(result.deferredFresh).sites.single()

        // Leave the snapshot waiting for one model step so an early switch at N is observable.
        val threshold = site.capturedAtStep + 1uL
        assertTrue(threshold + 1uL < assertNotNull(site.resumedAtStep))

        return threshold
    }

    private fun countModelSteps(methods: List<EtsMethod>): ULong {
        val control = analyze(methods, stepLimit = null, maxDeferredFreshCalls = 0)

        assertEquals(expected = TsAnalysisStopReason.EXHAUSTED, actual = control.result.stopReason)
        assertNull(control.result.deferredFresh)
        assertTrue(control.suspended.isEmpty())
        assertEquals(expected = methods.size, actual = control.calls.size)
        assertTrue(control.calls.all { it.outcome == TsUnknownCallOutcome.MODEL_APPLIED })
        return control.steps
    }

    private fun analyze(
        methods: List<EtsMethod>,
        stepLimit: ULong?,
        maxDeferredFreshCalls: Int = 8,
        deferredFreshAfterSteps: ULong? = null,
        onTurnEnd: (TsMachine, ULong) -> Unit = { _, _ -> },
    ): Run {
        val options = UMachineOptions(
            solverType = SolverType.YICES,
            pathSelectionStrategies = listOf(PathSelectionStrategy.BFS),
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            coverageZone = CoverageZone.CLASS,
            removeCoveredEntryPoints = false,
            stopOnCoverage = 0,
            timeout = Duration.INFINITE,
            solverTimeout = Duration.INFINITE,
            maxEntryPointTimeQuantum = 1.milliseconds,
            stepLimit = stepLimit,
            throwExceptionOnStepFailure = true,
        )
        val tsOptions = TsOptions(
            unknownCallFallback = TsResidualCallPolicy.FRESH_SYMBOLIC_RETURN,
            maxDeferredFreshCalls = maxDeferredFreshCalls,
            deferredFreshAfterSteps = deferredFreshAfterSteps,
        )

        val initialized = mutableListOf<EtsMethod>()
        var starts = 0
        var steps = 0uL
        var solverQueries = 0
        val calls = mutableListOf<TsUnknownCallEvent>()
        val turns = mutableListOf<Pair<EtsMethod, ULong>>()
        val selected = mutableListOf<TsState>()
        val suspended = mutableListOf<TsState>()
        val stopped = TsStoppedStatesObserver { suspended += it }
        lateinit var selector: UPathSelector<TsState>
        lateinit var machine: TsMachine
        val recorder = object : UMachineObserver<TsState>, TsInterpreterObserver by stopped {
            override fun onMachineStarted() {
                starts++
            }

            override fun onStatePeeked(state: TsState) {
                selected += state
            }

            override fun onState(parent: TsState, forks: Sequence<TsState>) {
                steps++
            }

            override fun onSolverQuery(event: TsSolverQueryEvent) {
                solverQueries++
            }

            override fun onUnknownCall(event: TsUnknownCallEvent) {
                calls += event
            }

            override fun onEntryPointTimeQuantum(event: TsEntryPointTimeQuantumEvent) {
                turns += event.entrypoint to steps
                onTurnEnd(machine, steps)
            }
        }

        machine = TsMachine(
            scene = scene,
            options = options,
            tsOptions = tsOptions,
            machineObserver = recorder,
            observer = recorder,
            machineObserverFactory = {
                selector = it
                stopped.createMachineObserver(it)
            },
        )

        return machine.use {
            val result = machine.analyzeWithMetadata(
                methods = methods,
                configureInitialState = { method, _ -> initialized += method },
            )
            val queriesAtStop = solverQueries
            val callsAtStop = calls.toList()
            val stepsAtStop = steps

            assertEquals(expected = 1, actual = starts)
            assertEquals(expected = methods, actual = initialized)
            assertFalse(result.timedOut)
            assertFalse(result.engineFailed)
            assertTrue(suspended.isEmpty())

            val exhausted = result.stopReason == TsAnalysisStopReason.EXHAUSTED
            repeat(times = 2) { assertEquals(expected = exhausted, actual = selector.isEmpty()) }
            stopped.collectRemainingStates()
            val firstDrain = suspended.toList()
            stopped.collectRemainingStates()

            assertEquals(expected = firstDrain, actual = suspended)
            assertTrue(selector.isEmpty())
            assertEquals(expected = queriesAtStop, actual = solverQueries)
            assertEquals(expected = callsAtStop, actual = calls)
            assertEquals(expected = stepsAtStop, actual = steps)
            assertEquals(expected = stepsAtStop, actual = selected.size.toULong())

            Run(result, steps, calls, turns, selected, suspended)
        }
    }

    private data class Run(
        val result: TsMachineAnalysisResult,
        val steps: ULong,
        val calls: List<TsUnknownCallEvent>,
        val turns: List<Pair<EtsMethod, ULong>>,
        val selected: List<TsState>,
        val suspended: List<TsState>,
    )
}
