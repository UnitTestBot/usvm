package org.usvm.machine

import org.jacodb.ets.model.EtsIfStmt
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.model.EtsStmt
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.loadEtsFileAutoConvert
import org.junit.jupiter.api.Test
import org.usvm.PathSelectionStrategy
import org.usvm.SolverType
import org.usvm.StateCollectionStrategy
import org.usvm.UMachineOptions
import org.usvm.api.TsTestValue
import org.usvm.forkblacklists.UForkBlackList
import org.usvm.machine.state.TsState
import org.usvm.machine.state.lastStmt
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import org.usvm.util.getResourcePath
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class TsForkBlackListTest : TsMethodTestRunner() {
    override val scene = EtsScene(
        projectFiles = listOf(
            loadEtsFileAutoConvert(
                getResourcePath("/models/ForkBlackList.ts"),
                provider = EtsIrProvider.TS_FRONTEND,
            ),
        ),
    )
    private val method = getMethod(methodName = "route", className = "ForkBlackList")
    private val machineOptions = UMachineOptions(
        solverType = SolverType.YICES,
        pathSelectionStrategies = listOf(PathSelectionStrategy.BFS),
        stateCollectionStrategy = StateCollectionStrategy.ALL,
        stopOnCoverage = 0,
        stepLimit = 3_500uL,
        timeout = 3.seconds,
        throwExceptionOnStepFailure = true,
    )

    @Test
    fun `a filter may follow the shared prefix and keep both completions after the target`() {
        val graph = TsGraph(scene)
        val (early, target) = method.cfg.stmts.filterIsInstance<EtsIfStmt>()
        val prefix = graph.successors(early).last()
        val goal = graph.successors(target).first()
        val filter = object : UForkBlackList<TsState, EtsStmt> {
            override fun shouldForkTo(state: TsState, stmt: EtsStmt): Boolean = when (state.lastStmt) {
                early -> stmt == prefix
                target -> stmt == goal
                else -> true
            }
        }

        val control = TsMachine(scene, machineOptions, tsOptions).returns()
        val filtered = TsMachine(scene, machineOptions, tsOptions, forkBlackList = filter).returns()

        assertEquals(listOf(1.0, 2.0, 3.0, 4.0), control)
        assertEquals(listOf(3.0, 4.0), filtered)
    }

    @Test
    fun `rejecting both successors produces no test for the unfinished prefix`() {
        val filter = object : UForkBlackList<TsState, EtsStmt> {
            override fun shouldForkTo(state: TsState, stmt: EtsStmt): Boolean = false
        }

        val filtered = TsMachine(scene, machineOptions, tsOptions, forkBlackList = filter).returns()

        assertTrue(filtered.isEmpty())
    }

    private fun TsMachine.returns(): List<Double> = use { machine ->
        val result = machine.analyzeWithMetadata(methods = listOf(method))
        assertEquals(TsAnalysisStopReason.EXHAUSTED, result.stopReason)
        assertFalse(result.engineFailed)
        assertTrue(result.unsupportedPaths.isEmpty())

        result.states.map { state ->
            val value = TsTestResolver().resolve(method, state).returnValue
            assertIs<TsTestValue.TsNumber>(value).number
        }.sorted()
    }
}
