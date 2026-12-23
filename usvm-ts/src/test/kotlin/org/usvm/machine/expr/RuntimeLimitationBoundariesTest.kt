package org.usvm.machine.expr

import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.loadEtsFileAutoConvert
import org.usvm.PathSelectionStrategy
import org.usvm.SolverType
import org.usvm.StateCollectionStrategy
import org.usvm.UMachineOptions
import org.usvm.api.TsTestValue
import org.usvm.machine.TsAnalysisStopReason
import org.usvm.machine.TsInterpreterObserver
import org.usvm.machine.TsMachine
import org.usvm.machine.TsMachineAnalysisResult
import org.usvm.machine.TsOptions
import org.usvm.machine.TsRuntimeFeatureLimitationEvent
import org.usvm.machine.TsRuntimeFeatureLimitationReason
import org.usvm.machine.state.TsMethodResult
import org.usvm.machine.state.TsState
import org.usvm.statistics.UMachineObserver
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import org.usvm.util.getResourcePath
import org.usvm.util.mkRegisterStackLValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val UNMODELED_NUMERIC_CONVERSION_REASON =
    "Numeric conversion needs a modeled StringToNumber or ToPrimitive conversion"
private const val DYNAMIC_STRING_ADDITION_REASON =
    "Dynamic string addition needs a modeled mixed-kind result"

class RuntimeLimitationBoundariesTest : TsMethodTestRunner() {
    override val scene = EtsScene(
        listOf(
            loadEtsFileAutoConvert(
                getResourcePath("/models/RuntimeLimitationBoundaries.ts"),
                provider = EtsIrProvider.TS_FRONTEND,
            ),
        ),
    )

    @Test
    fun `regular expression limitation terminates once with its exact reason`() {
        val observer = RecordingObserver()
        val target = method("regularExpressionLiteral")

        TsMachine(
            scene = scene,
            options = UMachineOptions(
                solverType = SolverType.YICES,
                throwExceptionOnStepFailure = true,
                stepsFromLastCovered = 128L
            ),
            tsOptions = TsOptions(),
            observer = observer,
        ).use { machine ->
            val outcome = machine.analyzeWithOutcome(listOf(target))

            assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
            assertTrue(outcome.states.isEmpty())
            assertTrue(
                outcome.unsupportedPaths.any { "REGULAR_EXPRESSION_LITERAL" in it },
                outcome.unsupportedPaths.toString(),
            )
        }
        assertEquals(listOf(TsRuntimeFeatureLimitationReason.REGULAR_EXPRESSION_LITERAL), observer.reasons)
    }

    @Test
    fun `throwing limitation observer preserves unsupported path metadata`() {
        var callbackCount = 0
        val observer = object : TsInterpreterObserver {
            override fun onRuntimeFeatureLimitation(event: TsRuntimeFeatureLimitationEvent) {
                callbackCount++
                error("Injected runtime limitation observer failure")
            }
        }
        val target = method("regularExpressionLiteral")

        val result = TsMachine(
            scene = scene,
            options = UMachineOptions(
                solverType = SolverType.YICES,
                throwExceptionOnStepFailure = true,
                stepsFromLastCovered = 128L,
            ),
            tsOptions = TsOptions(),
            observer = observer,
        ).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(target))
        }

        assertEquals(1, callbackCount)
        assertTrue(result.states.isEmpty())
        assertTrue(result.runtimeLimited)
        assertFalse(result.engineFailed)
        assertTrue(
            result.unsupportedPaths.any { "REGULAR_EXPRESSION_LITERAL" in it },
            result.unsupportedPaths.toString(),
        )
    }

    @Test
    fun `unsupported operand conversion terminates while a supported sibling still returns`() {
        val observer = RecordingObserver()
        val target = method("unsupportedConversionOrSupportedSibling")

        TsMachine(
            scene = scene,
            options = UMachineOptions(
                solverType = SolverType.YICES,
                throwExceptionOnStepFailure = true,
                stepsFromLastCovered = 128L
            ),
            tsOptions = TsOptions(),
            observer = observer,
        ).use { machine ->
            val outcome = machine.analyzeWithOutcome(listOf(target))
            val values = outcome.states.map { state -> TsTestResolver().resolve(target, state).returnValue }

            assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
            assertTrue(
                outcome.unsupportedPaths.any { "STRING_CONCAT_OPERAND_CONVERSION" in it },
                outcome.unsupportedPaths.toString(),
            )
            assertTrue(values.any { value -> value is TsTestValue.TsString && value.value == "supported" })
        }
        assertTrue(observer.reasons.isNotEmpty())
        assertTrue(
            observer.reasons.all { reason ->
                reason == TsRuntimeFeatureLimitationReason.STRING_CONCAT_OPERAND_CONVERSION
            },
        )
        assertTrue(observer.reasons.size < 128)
    }

    @Test
    fun `ordinary numeric object key is not an array storage limitation`() {
        discoverProperties<TsTestValue.TsNumber>(
            method = method("ordinaryNumericKeyField"),
            { result -> result.number == 17.0 },
            invariants = arrayOf({ result -> result.number == 17.0 }),
        )
    }

    @Test
    fun `ordinary object length is read as its actual field`() {
        discoverProperties<TsTestValue.TsNumber>(
            method = method("ordinaryLengthField"),
            { result -> result.number == 17.0 },
            invariants = arrayOf({ result -> result.number == 17.0 }),
        )
    }

    @Test
    fun `unmodeled numeric conversion stops while a stored numeric sibling returns`() {
        assertUnsupportedNumericSibling(methodName = "unsupportedNumericConversionOrSupportedSibling", expected = 7.0)
    }

    @Test
    fun `unmodeled binary numeric conversion stops while a stored numeric sibling returns`() {
        assertUnsupportedNumericSibling(
            methodName = "unsupportedNumericBinaryConversionOrSupportedSibling",
            expected = 6.0,
        )
    }

    @Test
    fun `dynamic string addition stops while numeric sibling returns`() {
        assertUnsupportedNumericSibling(
            methodName = "dynamicStringAdditionOrSupportedNumericSibling",
            expected = 9.0,
            unsupportedReason = DYNAMIC_STRING_ADDITION_REASON,
        )
    }

    private fun assertUnsupportedNumericSibling(
        methodName: String,
        expected: Double,
        unsupportedReason: String = UNMODELED_NUMERIC_CONVERSION_REASON,
    ) {
        val target = method(name = methodName)
        val options = UMachineOptions(
            pathSelectionStrategies = listOf(PathSelectionStrategy.BFS),
            solverType = SolverType.YICES,
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            throwExceptionOnStepFailure = false,
            stepsFromLastCovered = 128L,
        )

        TsMachine(scene = scene, options = options, tsOptions = TsOptions()).use { machine ->
            val outcome = machine.analyzeWithOutcome(listOf(target))
            val witnesses = outcome.states.map { state -> TsTestResolver().resolve(target, state) }

            assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
            assertTrue(unsupportedReason in outcome.unsupportedPaths)
            assertTrue(witnesses.isNotEmpty())
            witnesses.forEach { witness ->
                val unsupportedBranch = witness.before.parameters.single() as TsTestValue.TsBoolean
                val result = witness.returnValue as TsTestValue.TsNumber

                assertTrue(!unsupportedBranch.value)
                assertEquals(expected, result.number)
            }
        }
    }

    @Test
    fun `stored primitives and zero or one code unit strings keep numeric conversions`() {
        discoverProperties<TsTestValue.TsBoolean>(
            method = method(name = "modeledNumericConversions"),
            { result -> result.value },
            invariants = arrayOf({ result -> result.value }),
        )
    }

    @Test
    fun `concrete oversized allocation is an unsupported terminal path`() {
        val analysis = analyzeRuntimeBoundary(methodName = "oversizedArray")
        val (outcome, reasons, reached) = analysis

        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
        assertFalse(outcome.engineFailed)
        assertTrue(outcome.states.isEmpty())
        assertEquals(0, analysis.unreachable)
        assertEquals(listOf(TsRuntimeFeatureLimitationReason.ARRAY_LENGTH_CAPACITY), reasons)
        assertEquals(listOf(reached.single().unsupportedReason), outcome.unsupportedPaths)
    }

    @Test
    fun `symbolic allocation keeps valid returns invalid length errors and an oversized prefix`() {
        val methodName = "arrayFromLength"
        val target = method(name = methodName)

        val (outcome, reasons, reached) = analyzeRuntimeBoundary(methodName = methodName)
        val unsupported = reached.single { it.unsupportedReason != null }
        val parameter = mkRegisterStackLValue(unsupported.ctx.fp64Sort, idx = 1)
        val model = unsupported.models.first()
        val oversizedLength = model.eval(model.read(parameter)).extractDouble()

        assertFalse(outcome.engineFailed)
        assertEquals(listOf(TsRuntimeFeatureLimitationReason.ARRAY_LENGTH_CAPACITY), reasons)
        assertEquals(listOf(unsupported.unsupportedReason), outcome.unsupportedPaths)
        assertTrue(oversizedLength in 4.0..4_294_967_295.0 && oversizedLength % 1 == 0.0)
        assertTrue(outcome.states.any { it.methodResult is TsMethodResult.TsException })
        val returned = outcome.states.filter { it.methodResult is TsMethodResult.Success.RegularCall }
        assertTrue(returned.isNotEmpty())
        for (state in returned) {
            val witness = TsTestResolver().resolve(method = target, state = state)
            val length = assertIs<TsTestValue.TsNumber>(witness.before.parameters.single()).number
            val value = assertIs<TsTestValue.TsNumber>(witness.returnValue).number

            assertTrue(length in 0.0..3.0 && length % 1 == 0.0)
            assertEquals(length, value)
        }
    }

    @Test
    fun `speculative array capacity branch does not report a runtime limitation`() {
        val (outcome, reasons, reached) = analyzeRuntimeBoundary(
            methodName = "infeasibleArrayCapacityBranch",
            useSolverForForks = false,
        )

        assertFalse(outcome.engineFailed)
        assertTrue(reached.isNotEmpty())
        assertTrue(reached.all { it.unsupportedReason == null })
        assertTrue(reasons.isEmpty())
        assertTrue(outcome.unsupportedPaths.isEmpty())
    }

    @Test
    fun `a forwarded Promise executor receives a typed unsupported reason`() {
        val (outcome, reasons, reached) = analyzeRuntimeBoundary(methodName = "forwardExecutor")

        assertFalse(outcome.engineFailed)
        assertFalse(outcome.unsupportedCall)
        assertTrue(outcome.states.isEmpty())
        assertEquals(listOf(TsRuntimeFeatureLimitationReason.PROMISE_EXECUTOR_RESOLUTION), reasons)
        assertEquals(listOf(reached.single().unsupportedReason), outcome.unsupportedPaths)
    }

    @Test
    fun `a nonnumeric length write retains its unsupported prefix`() {
        val (outcome, reasons, reached) = analyzeRuntimeBoundary(methodName = "assignStringLength")

        assertFalse(outcome.engineFailed)
        assertTrue(outcome.states.isEmpty())
        assertEquals(listOf(TsRuntimeFeatureLimitationReason.ARRAY_LENGTH_VALUE_CONVERSION), reasons)
        assertEquals(listOf(reached.single().unsupportedReason), outcome.unsupportedPaths)
    }

    @Test
    fun `deleting nonconfigurable array length does not complete as an ordinary property deletion`() {
        val (outcome, reasons, reached) = analyzeRuntimeBoundary(methodName = "deleteLength")

        assertFalse(outcome.engineFailed)
        assertTrue(outcome.states.isEmpty())
        assertEquals(listOf(TsRuntimeFeatureLimitationReason.ARRAY_ELEMENT_DELETE), reasons)
        assertEquals(listOf(reached.single().unsupportedReason), outcome.unsupportedPaths)
    }

    private fun analyzeRuntimeBoundary(
        methodName: String,
        useSolverForForks: Boolean = true,
    ): RuntimeBoundaryAnalysis {
        val target = method(name = methodName)
        val observer = RecordingObserver()
        val reached = mutableListOf<TsState>()
        var unreachable = 0
        val options = options.copy(
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            stopOnCoverage = 0,
            throwExceptionOnStepFailure = true,
            useSolverForForks = useSolverForForks,
        )

        return TsMachine(
            scene = scene,
            options = options,
            tsOptions = TsOptions(maxArraySize = 3),
            observer = observer,
            machineObserverFactory = {
                object : UMachineObserver<TsState> {
                    override fun onStateTerminated(state: TsState, stateReachable: Boolean) {
                        if (stateReachable) {
                            reached += state
                        } else {
                            unreachable++
                        }
                    }
                }
            },
        ).use { machine ->
            val result = machine.analyzeWithMetadata(methods = listOf(target))

            RuntimeBoundaryAnalysis(
                outcome = result,
                reasons = observer.reasons,
                reached = reached,
                unreachable = unreachable,
            )
        }
    }

    private data class RuntimeBoundaryAnalysis(
        val outcome: TsMachineAnalysisResult,
        val reasons: List<TsRuntimeFeatureLimitationReason>,
        val reached: List<TsState>,
        val unreachable: Int,
    )

    private fun method(name: String): EtsMethod = getMethod(
        methodName = name,
        className = "RuntimeLimitationBoundaries",
    )

    private class RecordingObserver : TsInterpreterObserver {
        val reasons = mutableListOf<TsRuntimeFeatureLimitationReason>()

        override fun onRuntimeFeatureLimitation(event: TsRuntimeFeatureLimitationEvent) {
            reasons += event.reason
        }
    }
}
