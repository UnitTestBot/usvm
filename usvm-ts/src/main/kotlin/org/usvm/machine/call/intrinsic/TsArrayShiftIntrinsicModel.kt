package org.usvm.machine.call.intrinsic

import io.ksmt.utils.asExpr
import org.jacodb.ets.model.EtsArrayType
import org.usvm.UAddressSort
import org.usvm.UExpr
import org.usvm.USort
import org.usvm.isFalse
import org.usvm.isTrue
import org.usvm.machine.TsSizeSort
import org.usvm.machine.call.TsUnknownCall
import org.usvm.machine.call.TsUnknownCallFailureReason
import org.usvm.machine.call.TsUnknownCallModelCompletion
import org.usvm.machine.call.TsUnknownCallModelExecution
import org.usvm.machine.call.TsUnknownCallModelSuccessor
import org.usvm.machine.call.TsUnknownCallTarget
import org.usvm.machine.expr.TsUnresolvedSort
import org.usvm.machine.state.TsState
import org.usvm.machine.types.EtsFakeType
import org.usvm.machine.types.TsUnresolvedValue
import org.usvm.machine.types.iteUnresolvedValue
import org.usvm.machine.types.readUnresolvedArrayElement
import org.usvm.util.arrayStorageType
import org.usvm.util.copyArrayElements
import org.usvm.util.knownArrayIndexPresence
import org.usvm.util.mkArrayLengthLValue
import org.usvm.util.moveInitializedArrayIndices
import org.usvm.util.readTypedArrayElement
import org.usvm.util.truncateKnownArrayIndices

/** Engine intrinsic for `Array.shift`, whose bulk move is implemented by symbolic-memory `memcpy`. */
internal object TsArrayShiftIntrinsicModel : TsBuiltInUnknownCallModel {
    const val MODEL_ID: String = "ts.array.shift"

    override val id: String = MODEL_ID
    override val target = TsUnknownCallTarget(
        methodName = "shift",
        failureReason = TsUnknownCallFailureReason.PARTIAL_APPROXIMATION,
    )

    override fun apply(state: TsState, call: TsUnknownCall): TsUnknownCallModelExecution? = with(state.ctx) {
        val input = resolveInput(state, call) ?: return@with null
        val lengthLValue = mkArrayLengthLValue(input.array, input.arrayType)
        val length = state.memory.read(lengthLValue)
        val zero = mkBv(0)
        val one = mkBv(1)
        val emptyGuard = mkEq(length, zero)
        val nonEmptyGuard = mkNot(emptyGuard)
        val newLength = mkBvSubExpr(length, one)
        val firstElementCompletion = state.firstElementCompletion(input, zero)

        val emptySuccessor = TsUnknownCallModelSuccessor(
            guard = emptyGuard,
            completion = TsUnknownCallModelCompletion.Normal { ctx.mkUndefinedValue() },
        )
        val nonEmptySuccessor = TsUnknownCallModelSuccessor(
            guard = nonEmptyGuard,
            completion = firstElementCompletion,
            applyStateChanges = {
                copyArrayElements(
                    srcRef = input.array,
                    dstRef = input.array,
                    arrayType = input.arrayType,
                    fromSrc = one,
                    fromDst = zero,
                    length = newLength,
                )
                memory.write(lengthLValue, newLength, guard = trueExpr)
                moveInitializedArrayIndices(input.array) { index -> mkBvSubExpr(index, one) }
                truncateKnownArrayIndices(input.array, newLength)
            },
        )

        TsUnknownCallModelExecution(successors = listOf(emptySuccessor, nonEmptySuccessor))
    }

    private fun resolveInput(state: TsState, call: TsUnknownCall): ArrayShiftInput? = with(state.ctx) {
        val receiver = call.receiver ?: return@with null
        val receiverValue = receiver.resolved ?: return@with null
        if (receiverValue.sort != addressSort) {
            return@with null
        }

        val array = receiverValue.asExpr(addressSort)
        val arrayType = state.arrayStorageType(array, receiver.source.type) as? EtsArrayType
            ?: return@with null
        if (arrayType.dimensions != 1) {
            return@with null
        }

        val elementSort = typeToSort(arrayType.elementType)
        ArrayShiftInput(array, arrayType, elementSort)
    }

    private fun TsState.firstElementCompletion(
        input: ArrayShiftInput,
        index: UExpr<TsSizeSort>,
    ): TsUnknownCallModelCompletion = with(ctx) {
        val present = knownArrayIndexPresence(input.array, index)
        if (present?.isFalse == true) return@with TsUnknownCallModelCompletion.Normal { ctx.mkUndefinedValue() }

        val element = if (input.elementSort !is TsUnresolvedSort) {
            val typed = readTypedArrayElement(input.array, index, input.arrayType)
            val unboxedPresent = (present == null || present.isTrue) && typed.hasBoxedValue.isFalse
            if (unboxedPresent) {
                return@with TsUnknownCallModelCompletion.Normal { typed.nativeValue }
            }
            typed.unresolvedValue
        } else {
            readUnresolvedArrayElement(memory, input.array, index) { value ->
                if (present != null && !present.isTrue) {
                    throw UnsupportedOperationException("Conditional BigInt array slot presence is not modeled")
                }
                return@with TsUnknownCallModelCompletion.Normal { value }
            }
        }
        if (present == null || present.isTrue) return@with TsUnknownCallModelCompletion.Unresolved(element)

        val absent = TsUnresolvedValue(
            boolValue = falseExpr,
            fpValue = mkFp64(0.0),
            refValue = mkUndefinedValue(),
            type = EtsFakeType.mkRef(ctx),
        )
        TsUnknownCallModelCompletion.Unresolved(iteUnresolvedValue(present, element, absent))
    }

    private class ArrayShiftInput(
        val array: UExpr<UAddressSort>,
        val arrayType: EtsArrayType,
        val elementSort: USort,
    )
}
