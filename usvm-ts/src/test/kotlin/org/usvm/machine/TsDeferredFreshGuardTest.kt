package org.usvm.machine

import org.jacodb.ets.model.EtsBooleanType
import org.jacodb.ets.model.EtsClassSignature
import org.jacodb.ets.model.EtsPtrCallExpr
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.model.EtsType
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.callExpr
import org.jacodb.ets.utils.loadEtsFileAutoConvert
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.usvm.SolverType
import org.usvm.UBoolExpr
import org.usvm.UMachineOptions
import org.usvm.api.makeSymbolicPrimitive
import org.usvm.forkblacklists.UForkBlackList
import org.usvm.machine.call.TsBuiltInUnknownCallModels
import org.usvm.machine.call.TsEtsIrUnknownCallModel
import org.usvm.machine.call.TsEtsIrUnknownCallModelInputAdapter
import org.usvm.machine.call.TsModelUnknownCallDispatcher
import org.usvm.machine.call.TsResidualCallPolicy
import org.usvm.machine.call.TsUnknownCall
import org.usvm.machine.call.TsUnknownCallEvent
import org.usvm.machine.call.TsUnknownCallFailureReason
import org.usvm.machine.call.TsUnknownCallModelCatalog
import org.usvm.machine.call.TsUnknownCallModelSelection
import org.usvm.machine.call.TsUnknownCallOutcome
import org.usvm.machine.call.TsUnknownCallValue
import org.usvm.machine.call.intrinsic.TsStringEtsIrModelFamily
import org.usvm.machine.interpreter.TsInterpreter
import org.usvm.machine.interpreter.TsStepScope
import org.usvm.machine.state.TsMethodResult
import org.usvm.machine.state.TsState
import org.usvm.machine.state.newStmt
import org.usvm.machine.types.TsTypeSystem
import org.usvm.ps.BfsPathSelector
import org.usvm.solver.USatResult
import org.usvm.solver.UUnsatResult
import org.usvm.statistics.CoverageStatistics
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.getResourcePath
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Prepared dispatcher and interpreter steps. Source-level reachability of the joined argument is outside this test. */
class TsDeferredFreshGuardTest : TsMethodTestRunner() {
    override val scene = EtsScene(
        projectFiles = listOf(
            loadEtsFileAutoConvert(
                getResourcePath("/models/SymbolicStringModels.ts"),
                provider = EtsIrProvider.TS_FRONTEND,
            ),
        ),
    )
    private val method = getMethod(methodName = "searches", className = "SymbolicStringModels")
    private val site = method.cfg.stmts.single { it.callExpr?.callee?.name == "includes" }
    private val graph = TsGraph(scene)
    private val components = TsComponents(
        typeSystem = TsTypeSystem(scene, typeOperationsTimeout = 1.seconds, hierarchy = graph.hierarchy),
        options = UMachineOptions(solverType = SolverType.YICES),
    )
    private val ctx = TsContext(scene, components)
    private val models = TsBuiltInUnknownCallModels.catalog(
        selection = TsUnknownCallModelSelection.Only(setOf("ts.string.includes")),
    ).materializeForMachine()

    @AfterAll
    fun closeContext() {
        components.close()
        ctx.close()
    }

    @Test
    fun `the ordinary residual and the resumed fresh call partition the search argument domain`() {
        val run = PreparedCall()
        val residual = run.dispatch()
        val alternative = run.selector.peek()
        val outside = ctx.mkNot(run.isString)
        assertIs<USatResult<*>>(alternative.checkWith(run.isString))
        assertIs<USatResult<*>>(alternative.checkWith(outside))

        val step = run.interpreter.step(alternative)

        assertTrue(step.originalStateAlive)
        assertTrue(step.forkedStates.none())
        assertNull(alternative.pendingFreshCall)
        assertIs<TsMethodResult.Success.MockedCall>(alternative.methodResult)
        assertIs<USatResult<*>>(alternative.checkWith(run.isString))
        assertIs<UUnsatResult<*>>(alternative.checkWith(outside))
        assertIs<USatResult<*>>(residual.checkWith(outside))
        assertIs<UUnsatResult<*>>(residual.checkWith(run.isString))
        assertEquals(listOf(TsUnknownCallOutcome.FRESH_SYMBOLIC_RETURN), run.events)
    }

    @Test
    fun `a rejected guard consumes the pending step without creating a fresh result`() {
        val run = PreparedCall()
        run.dispatch()
        val alternative = run.selector.peek()
        val scope = TsStepScope(alternative, UForkBlackList.createDefault())
        assertNotNull(scope.assert(ctx.mkNot(run.isString)))

        val step = run.interpreter.step(alternative)

        assertFalse(step.originalStateAlive)
        assertTrue(step.forkedStates.none())
        assertNull(alternative.pendingFreshCall)
        assertEquals(TsMethodResult.NoCall, alternative.methodResult)
        assertTrue(run.events.isEmpty())
        assertEquals(TsDeferredFreshStatus.GUARD_FAILED, run.selector.statistics().sites.single().status)
    }

    @Test
    fun `a client reusing the string guard with a different adapter cannot defer`() {
        val original = TsStringEtsIrModelFamily.models.filterIsInstance<TsEtsIrUnknownCallModel>()
            .single { it.id == "ts.string.includes" }
        val client = TsEtsIrUnknownCallModel(
            id = original.id,
            target = original.target,
            artifact = original.artifact,
            domainGuard = original.domainGuard,
            inputAdapter = TsEtsIrUnknownCallModelInputAdapter { state, call ->
                original.inputAdapter.adapt(state, call)
            },
        )

        val run = PreparedCall(TsUnknownCallModelCatalog(models = listOf(client)).materializeForMachine())

        run.dispatch()

        assertTrue(run.selector.isEmpty())
        assertEquals(TsDeferredFreshStatus.REJECTED, run.selector.statistics().sites.single().status)
    }

    private fun TsState.checkWith(condition: UBoolExpr) = clone().let { copy ->
        copy.pathConstraints += condition
        ctx.solver<EtsType>().check(copy.pathConstraints)
    }

    private inner class PreparedCall(catalog: TsUnknownCallModelCatalog = models) {
        val selector = TsDeferredFreshSelector(
            primary = BfsPathSelector(),
            limit = 1,
            priorityAfterSteps = null,
            graph = graph,
            coverage = CoverageStatistics(methods = setOf(method), applicationGraph = graph),
            externallyCovered = emptySet(),
            currentStep = { 1uL },
        )
        val events = mutableListOf<TsUnknownCallOutcome>()
        private val observer = object : TsInterpreterObserver {
            override fun onUnknownCall(event: TsUnknownCallEvent) {
                events += event.outcome
            }
        }
        private val dispatcher = TsModelUnknownCallDispatcher(
            models = catalog,
            fallback = TsResidualCallPolicy.FRESH_SYMBOLIC_RETURN,
            observer = observer,
        )
        val interpreter = TsInterpreter(
            ctx = ctx,
            graph = graph,
            options = TsOptions(maxArraySize = 3),
            unknownCallDispatcher = dispatcher,
            throwExceptionOnStepFailure = true,
        )
        private val state = interpreter.getInitialState(method, targets = emptyList())
        val isString = state.makeSymbolicPrimitive(ctx.boolSort)
        private val call: TsUnknownCall

        init {
            val expression = assertIs<EtsPtrCallExpr>(site.callExpr)
            val receiver = state.mkInitializedStringConstant(value = "abc")
            val part = state.mkInitializedStringConstant(value = "b")
            val search = ctx.mkIte(isString, part, ctx.mkTsNullValue())
            // Allow the built-in guard to inspect both alternatives before either branch is selected.
            state.boundedStringBackingRefs += search to 1
            state.newStmt(site)
            call = TsUnknownCall(
                callee = expression.callee.copy(enclosingClass = EtsClassSignature.UNKNOWN.copy(name = "String")),
                receiver = TsUnknownCallValue(assertNotNull(expression.receiver), receiver),
                arguments = listOf(TsUnknownCallValue(expression.args.single(), search)),
                resultType = EtsBooleanType,
                callSite = site,
                failureReason = TsUnknownCallFailureReason.PARTIAL_APPROXIMATION,
            )
            dispatcher.deferredFresh = selector
        }

        fun dispatch(): TsState {
            val scope = TsStepScope(state, UForkBlackList.createDefault())

            val outcome = dispatcher.dispatch(scope, call)
            val step = scope.stepResult()

            assertEquals(TsUnknownCallOutcome.MODEL_APPLIED, outcome)
            assertTrue(step.originalStateAlive)
            assertTrue(state.hasActiveUnknownCallModel)
            val residual = step.forkedStates.single()
            assertIs<TsMethodResult.Success.MockedCall>(residual.methodResult)
            assertNull(residual.deferredFreshCallSite)
            assertEquals(
                listOf(TsUnknownCallOutcome.MODEL_APPLIED, TsUnknownCallOutcome.FRESH_SYMBOLIC_RETURN),
                events,
            )
            events.clear()
            return residual
        }
    }
}
