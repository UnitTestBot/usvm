package org.usvm.machine.expr

import io.ksmt.utils.asExpr
import org.jacodb.ets.model.EtsStmt
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.usvm.SolverType
import org.usvm.StateCollectionStrategy
import org.usvm.machine.TsInterpreterObserver
import org.usvm.machine.TsMachine
import org.usvm.machine.TsMachineAnalysisResult
import org.usvm.machine.TsOptions
import org.usvm.machine.call.TsBuiltInUnknownCallModels
import org.usvm.machine.call.TsResidualCallPolicy
import org.usvm.machine.call.TsUnknownCallDecision
import org.usvm.machine.call.TsUnknownCallEvent
import org.usvm.machine.call.TsUnknownCallFailureReason
import org.usvm.machine.call.TsUnknownCallModelSelection
import org.usvm.machine.call.intrinsic.TsIteratorModelFamily
import org.usvm.machine.interpreter.TsStepScope
import org.usvm.machine.state.TsMethodResult
import org.usvm.util.TsMethodTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class CollectionIteratorFallbackTest : TsMethodTestRunner() {
    override val scene = loadScene("/models/CollectionIteratorFallback.ts")

    // These three models transitively enable the native iterator. Keep them off in every arm.
    private val iteratorId = TsIteratorModelFamily.COLLECTION_ITERATOR_ID
    private val dependents = setOf("ts.array.fromIterable", "ts.map.fromIterable", "ts.set.fromIterable")
    private val baselineIds = TsBuiltInUnknownCallModels.catalog().modelIds.toSet() - dependents
    private val withoutIterator = TsUnknownCallModelSelection.Only(ids = baselineIds - iteratorId)
    override val tsOptions = TsOptions(
        eraseTypeAssertions = true,
        maxInputCollectionSize = 1,
        unknownCallModelSelection = TsUnknownCallModelSelection.Only(ids = baselineIds),
    )

    init {
        val effectiveIds = TsBuiltInUnknownCallModels.catalog(withoutIterator).modelIds
        check(iteratorId !in effectiveIds)

        options = options.copy(
            solverType = SolverType.YICES,
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            collectedStatesLimit = null,
            stopOnCoverage = 0,
            stepLimit = 3_500uL,
            timeout = 30.seconds,
            solverTimeout = 1.seconds,
            throwExceptionOnStepFailure = true,
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["inputMap", "localSet"])
    fun `registered iterator yields the inserted element and keeps size`(methodName: String) {
        val observer = IteratorObserver()

        val outcome = analyze(methodName, tsOptions, observer)

        observer.assertDecision(TsUnknownCallDecision.ModelApplied(iteratorId))
        val returns = outcome.states.map { state ->
            val result = state.methodResult as TsMethodResult.Success
            state.models.first().eval(result.value.asExpr(state.ctx.fp64Sort)).extractDouble()
        }
        assertEquals(setOf(1.0), returns.toSet(), "$outcome")
    }

    @ParameterizedTest
    @ValueSource(strings = ["inputMap", "localSet"])
    fun `disabled iterator stops at the native call under STOP`(methodName: String) {
        val observer = IteratorObserver()
        val fallback = TsResidualCallPolicy.STOP_PATH
        val config = tsOptions.copy(unknownCallModelSelection = withoutIterator, unknownCallFallback = fallback)

        val outcome = analyze(methodName, config, observer)

        observer.assertDecision(TsUnknownCallDecision.ResidualFallback(fallback))
        assertTrue(outcome.states.isEmpty())
        assertTrue(observer.sizesAtReturn.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(strings = ["inputMap", "localSet"])
    fun `disabled iterator returns an opaque value without invalidating the collection`(methodName: String) {
        val observer = IteratorObserver()
        val fallback = TsResidualCallPolicy.FRESH_SYMBOLIC_RETURN
        val config = tsOptions.copy(unknownCallModelSelection = withoutIterator, unknownCallFallback = fallback)

        analyze(methodName, config, observer)

        observer.assertDecision(TsUnknownCallDecision.ResidualFallback(fallback))
        assertEquals(listOf(1.0), observer.sizesAtReturn)
    }

    private fun analyze(
        methodName: String,
        config: TsOptions,
        observer: IteratorObserver,
    ): TsMachineAnalysisResult {
        val method = getMethod(methodName = methodName, className = "CollectionIteratorFallback")
        val outcome = TsMachine(
            scene = scene,
            options = options,
            tsOptions = config,
            observer = observer,
        ).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(method))
        }

        assertFalse(outcome.engineFailed, methodName)
        return outcome
    }

    private class IteratorObserver : TsInterpreterObserver {
        private val events = mutableListOf<TsUnknownCallEvent>()
        val sizesAtReturn = mutableListOf<Double>()

        override fun onUnknownCall(event: TsUnknownCallEvent) {
            if (event.callee.name == TsIteratorModelFamily.COLLECTION_ITERATOR_METHOD) events += event
        }

        // Check size before .next() consumes the opaque result. It need not be a usable iterator.
        override fun onStatementEntered(stmt: EtsStmt, scope: TsStepScope) {
            val result = scope.calcOnState { methodResult } as? TsMethodResult.Success.MockedCall ?: return
            if (result.methodSignature.name != TsIteratorModelFamily.COLLECTION_ITERATOR_METHOD) return

            val size = scope.calcOnState {
                val collection = modeledCollections.values.single()
                models.first().eval(collectionSize(collection).asExpr(ctx.fp64Sort)).extractDouble()
            }
            sizesAtReturn += size
        }

        fun assertDecision(expected: TsUnknownCallDecision) {
            assertEquals(listOf(expected), events.map { it.decision })
            assertEquals(TsUnknownCallFailureReason.PARTIAL_APPROXIMATION, events.single().failureReason)
        }
    }
}
