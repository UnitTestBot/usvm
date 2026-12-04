package org.usvm.machine.call

import io.ksmt.utils.asExpr
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.loadEtsFileAutoConvert
import org.usvm.StateCollectionStrategy
import org.usvm.api.TsTestValue
import org.usvm.api.makeSymbolicPrimitive
import org.usvm.machine.TsInterpreterObserver
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.sizeSort
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import org.usvm.util.allocateBoundedString
import org.usvm.util.getResourcePath
import org.usvm.util.mkRegisterStackLValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TsStringCaseRelationTest : TsMethodTestRunner() {
    private val file = loadEtsFileAutoConvert(
        getResourcePath("/models/CaseRelation.ts"),
        provider = EtsIrProvider.TS_FRONTEND,
    )
    override val scene = EtsScene(listOf(file))

    @Test
    fun `default Latin-1 mappings preserve symbolic contents and stop at the expansion boundary`() {
        val modelIds = mapOf("upper" to "ts.string.toUpperCase", "lower" to "ts.string.toLowerCase")
        val options = options.copy(stateCollectionStrategy = StateCollectionStrategy.ALL, stopOnCoverage = 0)

        for ((name, modelId) in modelIds) {
            val method = getMethod(methodName = name, className = "CaseRelation")
            val decisions = mutableListOf<TsUnknownCallOutcome>()
            val observer = object : TsInterpreterObserver {
                override fun onUnknownCall(event: TsUnknownCallEvent) {
                    decisions += event.outcome
                }
            }
            val tsOptions = TsOptions(unknownCallModelSelection = TsUnknownCallModelSelection.Only(setOf(modelId)))
            val machine = TsMachine(scene = scene, options = options, tsOptions = tsOptions, observer = observer)

            val result = machine.use {
                it.analyzeWithMetadata(methods = listOf(method), configureInitialState = { _, state ->
                    with(state.ctx) {
                        val length = state.makeSymbolicPrimitive(sizeSort)
                        val unit = state.makeSymbolicPrimitive(bv16Sort)
                        state.pathConstraints += mkBvUnsignedLessOrEqualExpr(length, mkBv(1))
                        val allowed = listOf('a', 'µ', 'ß').map { ch -> mkEq(unit, mkBv(ch.code, bv16Sort)) }
                        state.pathConstraints += mkOr(allowed)

                        // The second code unit is outside the live string and must not narrow the input domain.
                        val storage = listOf(unit, mkBv(0xd800, bv16Sort))
                        val input = state.allocateBoundedString(length = length, codeUnits = storage)
                        val parameter = mkRegisterStackLValue(addressSort, idx = 1)
                        state.memory.write(parameter, input.asExpr(addressSort), guard = trueExpr)
                    }
                })
            }

            assertFalse(result.engineFailed, name)
            val returned = result.states.map { state ->
                val value = TsTestResolver().resolve(method, state).returnValue
                assertIs<TsTestValue.TsNumber>(value).number
            }.toSet()
            val expected = if (name == "upper") setOf(0.0, 1.0, 2.0) else setOf(0.0, 1.0, 2.0, 3.0)
            assertEquals(expected, returned, name)
            assertTrue(TsUnknownCallOutcome.MODEL_APPLIED in decisions, name)
            assertEquals(name == "upper", TsUnknownCallOutcome.PATH_STOPPED in decisions, name)
        }
    }
}
