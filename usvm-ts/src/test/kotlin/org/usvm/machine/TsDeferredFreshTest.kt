package org.usvm.machine

import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.model.EtsStmt
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.loadEtsFileAutoConvert
import org.junit.jupiter.api.Test
import org.usvm.SolverType
import org.usvm.StateCollectionStrategy
import org.usvm.UMachineOptions
import org.usvm.api.TsTestValue
import org.usvm.machine.call.TsResidualCallPolicy
import org.usvm.machine.call.TsUnknownCallEvent
import org.usvm.machine.call.TsUnknownCallOutcome
import org.usvm.machine.interpreter.TsStepScope
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import org.usvm.util.getResourcePath
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration

/** Deliberately impossible branches distinguish exploration from a real JavaScript witness. */
class TsDeferredFreshTest : TsMethodTestRunner() {
    override val scene = EtsScene(
        projectFiles = listOf(
            loadEtsFileAutoConvert(
                getResourcePath("/models/DeferredFresh.ts"),
                provider = EtsIrProvider.TS_FRONTEND,
            ),
        ),
    )

    private val modelOptions = TsOptions(
        unknownCallFallback = TsResidualCallPolicy.FRESH_SYMBOLIC_RETURN,
        maxDeferredFreshCalls = 8,
    )
    private val machineOptions = UMachineOptions(
        solverType = SolverType.YICES,
        stateCollectionStrategy = StateCollectionStrategy.ALL,
        stopOnCoverage = 0,
        throwExceptionOnStepFailure = true,
        timeout = Duration.INFINITE,
    )

    @Test
    fun `one alternative preserves prefix effects and closes the gap for both sites`() {
        val method = target("twoCalls")
        val calls = mutableListOf<TsUnknownCallOutcome>()
        var starts = 0
        val observer = object : TsInterpreterObserver {
            override fun onStatementEntered(stmt: EtsStmt, scope: TsStepScope) {
                if (stmt === method.cfg.stmts.first()) starts++
            }

            override fun onUnknownCall(event: TsUnknownCallEvent) {
                calls += event.outcome
            }
        }

        machine(observer = observer).use { machine ->
            val result = runToCompletion(machine, method)
            val stats = assertNotNull(result.deferredFresh)

            assertEquals(expected = 1, actual = starts)
            assertEquals(expected = 2, actual = stats.snapshots)
            assertEquals(expected = 1, actual = stats.resumed)
            assertEquals(expected = 1, actual = stats.skipped)
            val first = stats.sites.first()
            assertTrue(first.capturedAtStep < assertNotNull(first.resumedAtStep))
            val applied = TsUnknownCallOutcome.MODEL_APPLIED
            assertEquals(listOf(applied, applied, TsUnknownCallOutcome.FRESH_SYMBOLIC_RETURN, applied), calls)

            val primary = result.values(method, deferred = false)
            val alternatives = result.values(method, deferred = true)
            assertEquals(listOf(3.0), primary)
            assertEquals(listOf(-1.0, 3.0), alternatives.sorted())
        }
    }

    @Test
    fun `a symbolic string guard keeps its domain when resuming a modeled call`() {
        val method = target("stringDomain")

        machine().use { machine ->
            val result = runToCompletion(machine, method)
            val stats = assertNotNull(result.deferredFresh)

            assertEquals(TsDeferredFreshStatus.RESUMED, stats.sites.single().status)
            assertEquals(setOf(1.0), result.values(method, deferred = false).toSet())
            assertEquals(setOf(-1.0, 1.0), result.values(method, deferred = true).toSet())
        }
    }

    @Test
    fun `snapshot precedes the array mutation and excludes calls within its model`() {
        val method = target("arrayEffect")

        machine().use { machine ->
            val result = runToCompletion(machine, method)
            val stats = assertNotNull(result.deferredFresh)

            assertEquals(expected = 1, actual = stats.snapshots)
            assertEquals(expected = 1, actual = stats.resumed)
            assertEquals(listOf(2.0), result.values(method, deferred = false))
            assertEquals(listOf(1.0), result.values(method, deferred = true))
        }
    }

    @Test
    fun `an uncovered return before the call does not start an alternative`() {
        val method = target("upstreamGap")

        machine().use { machine ->
            val result = runToCompletion(machine, method)
            val stats = assertNotNull(result.deferredFresh)

            assertEquals(expected = 1, actual = stats.skipped)
            assertEquals(expected = 0, actual = stats.resumed)
            assertEquals(listOf(1.0, 2.0), result.values(method, deferred = false).sorted())
        }
    }

    @Test
    fun `external coverage suppresses continuations only and snapshots are local to an analysis`() {
        val method = target("twoCalls")

        machine().use { machine ->
            val original = runToCompletion(machine, method)
            assertEquals(expected = 1, actual = original.deferredFresh?.resumed)
            machine.markCovered(method.cfg.stmts)

            repeat(times = 2) {
                val result = runToCompletion(machine, method)
                val stats = assertNotNull(result.deferredFresh)

                assertEquals(expected = 2, actual = stats.skipped)
                assertEquals(expected = 0, actual = stats.resumed)
                assertEquals(listOf(3.0), result.values(method, deferred = false))
                assertTrue(result.values(method, deferred = true).isEmpty())
            }
        }
    }

    @Test
    fun `a hard cap covers all attempted snapshots`() {
        val method = target("twoCalls")

        machine(limit = 1).use { machine ->
            val result = runToCompletion(machine, method)
            val stats = assertNotNull(result.deferredFresh)

            assertEquals(expected = 1, actual = stats.snapshots)
            assertEquals(expected = 1, actual = stats.resumed)
        }
    }

    @Test
    fun `invalid combinations cannot silently switch execution policy`() {
        assertFailsWith<IllegalArgumentException> { TsOptions(maxDeferredFreshCalls = 1) }
        assertFailsWith<IllegalArgumentException> { modelOptions.copy(maxDeferredFreshCalls = -1) }
        assertFailsWith<IllegalArgumentException> {
            TsMachine(scene, options = machineOptions.copy(loopIterationLimit = 1), tsOptions = modelOptions).close()
        }
    }

    private fun target(name: String) = getMethod(methodName = name, className = "DeferredFresh")

    private fun machine(limit: Int = 8, observer: TsInterpreterObserver? = null) = TsMachine(
        scene = scene,
        options = machineOptions,
        tsOptions = modelOptions.copy(maxDeferredFreshCalls = limit),
        observer = observer,
    )

    private fun runToCompletion(machine: TsMachine, method: EtsMethod): TsMachineAnalysisResult {
        val result = machine.analyzeWithMetadata(methods = listOf(method))

        assertEquals(expected = TsAnalysisStopReason.EXHAUSTED, actual = result.stopReason)
        assertFalse(result.engineFailed)
        assertTrue(result.unsupportedPaths.isEmpty(), result.unsupportedPaths.toString())
        return result
    }

    private fun TsMachineAnalysisResult.values(method: EtsMethod, deferred: Boolean) =
        states.filter { (it.deferredFreshCallSite != null) == deferred }.map { state ->
            val value = TsTestResolver().resolve(method, state).returnValue
            assertIs<TsTestValue.TsNumber>(value).number
        }
}
