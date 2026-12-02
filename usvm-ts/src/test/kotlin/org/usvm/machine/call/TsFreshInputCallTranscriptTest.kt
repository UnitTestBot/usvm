package org.usvm.machine.call

import org.usvm.StateCollectionStrategy
import org.usvm.UExpr
import org.usvm.api.TsTestValue
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.machine.state.TsMethodResult
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsResolvedResidualInputs
import org.usvm.util.TsTestResolver
import org.usvm.util.mkRegisterStackLValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TsFreshInputCallTranscriptTest : TsMethodTestRunner() {
    override val scene = loadScene(resourcePath = "/models/TsFreshInputCallTranscript.ts")
    override val tsOptions = TsOptions(
        unknownCallModelSelection = TsUnknownCallModelSelection.Only(emptySet()),
        unknownCallFallback = TsResidualCallPolicy.FRESH_SYMBOLIC_RETURN,
    )

    @Test
    fun `forked paths record only their own calls in order with a shared receiver`() {
        val entries = analyze(recordTranscript = true)

        val shortPath = entries.getValue(-1.0).first { it.calls.isSuccess }
        assertEquals(expected = 1, actual = shortPath.calls.getOrThrow().size)

        val completePath = entries.getValue(23.0).first { it.calls.isSuccess }
        val calls = completePath.calls.getOrThrow()
        assertEquals(listOf("choose", "choose"), calls.map { it.methodName })
        val arguments = calls.map { assertIs<TsTestValue.TsNumber>(it.arguments.single()).number }
        val returnedValues = calls.map { assertIs<TsTestValue.TsNumber>(it.returnedValue).number }
        assertEquals(listOf(11.0, 7.0), arguments)
        assertEquals(listOf(7.0, 5.0), returnedValues)
        calls.forEach { assertSame(completePath.inputs.parameters.single(), it.receiver) }
    }

    @Test
    fun `disabled recording still resolves original inputs and does not present an empty transcript`() {
        val entries = analyze(recordTranscript = false)

        val returned = entries.getValue(23.0)
        assertTrue(returned.all { it.inputs.parameters.size == 1 && it.calls.isFailure })
    }

    private fun analyze(recordTranscript: Boolean): Map<Double, List<TsResolvedResidualInputs>> {
        val method = getMethod(methodName = "chooseTwice", className = "TsFreshInputCallTranscript")
        val analysisOptions = options.copy(stateCollectionStrategy = StateCollectionStrategy.ALL, stopOnCoverage = 0)
        lateinit var receiver: UExpr<*>
        lateinit var adapter: UExpr<*>

        return TsMachine(scene = scene, options = analysisOptions, tsOptions = tsOptions).use { machine ->
            val analysis = machine.analyzeWithMetadata(methods = listOf(method), configureInitialState = { _, state ->
                receiver = state.memory.read(mkRegisterStackLValue(state.ctx.addressSort, idx = 0))
                val inputSort = checkNotNull(state.getSortForLocal(idx = 1))
                adapter = state.memory.read(mkRegisterStackLValue(inputSort, idx = 1))
                if (recordTranscript) state.recordFreshInputMethodsForReplay()
            })
            assertFalse(analysis.engineFailed)
            val resolver = TsTestResolver()

            val returns = analysis.states.filter { it.methodResult is TsMethodResult.Success.RegularCall }
            val resolved = returns.map { state ->
                val result = assertIs<TsTestValue.TsNumber>(resolver.resolveReturnedValue(state))
                val inputs = resolver.resolveInputsWithResidualCalls(
                    state = state,
                    inputValues = listOf(adapter),
                    receiverValue = receiver,
                    resolveEnvironment = false,
                )
                result.number to inputs
            }
            resolved.groupBy(keySelector = { it.first }, valueTransform = { it.second })
        }
    }
}
