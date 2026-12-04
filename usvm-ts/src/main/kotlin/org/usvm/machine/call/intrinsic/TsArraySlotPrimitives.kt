package org.usvm.machine.call.intrinsic

import io.ksmt.expr.KBitVec32Value
import io.ksmt.utils.asExpr
import org.jacodb.ets.model.EtsArrayType
import org.jacodb.ets.model.EtsUnknownType
import org.usvm.UBoolExpr
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.machine.call.TsEtsIrUnknownCallModelDomainGuard
import org.usvm.machine.call.TsUnknownCall
import org.usvm.machine.call.TsUnknownCallModelCompletion
import org.usvm.machine.call.TsUnknownCallModelExecution
import org.usvm.machine.call.TsUnknownCallModelSuccessor
import org.usvm.machine.expr.mkFpToUint32AfterValidation
import org.usvm.machine.expr.mkValidArrayIndexProperty
import org.usvm.machine.state.TsState
import org.usvm.sizeSort
import org.usvm.util.arrayStorageType
import org.usvm.util.hasDenseArrayShape
import org.usvm.util.knownArrayIndexPresence
import org.usvm.util.markDenseArrayOwnSlots
import org.usvm.util.mkArrayLengthLValue

internal const val MAX_CONCRETE_MAP_LENGTH = 64

/** Own-slot metadata operations used by the source reverse and unshift algorithms. */
internal object TsArraySlotPrimitives {
    val reverseDomain = TsEtsIrUnknownCallModelDomainGuard { state, call, inputs ->
        knownSlotGuard(state, call, inputs, additionalSlots = 0)
    }

    val mapDomain = TsEtsIrUnknownCallModelDomainGuard { state, call, inputs ->
        knownSlotGuard(state, call, inputs, additionalSlots = 0, allowLargerMap = true)
    }

    val unshiftDomain = TsEtsIrUnknownCallModelDomainGuard { state, call, inputs ->
        knownSlotGuard(state, call, inputs, additionalSlots = call.arguments.size)
    }

    private fun knownSlotGuard(
        state: TsState,
        call: TsUnknownCall,
        inputs: List<UExpr<*>>,
        additionalSlots: Int,
        allowLargerMap: Boolean = false,
    ): UBoolExpr {
        val (array, type) = state.concreteArray(call, inputs) ?: return state.ctx.falseExpr
        val hasSlotProof = array in state.knownArrayPropertyPresence || state.hasDenseArrayShape(array, type)
        if (!hasSlotProof) return state.ctx.falseExpr

        val capacity = ownSlotCapacity(state, array, type, allowLargerMap)
        return state.boundedArrayGuard(array, type, maximumLength = capacity - additionalSlots)
    }

    fun prepareOwnSlots(state: TsState, inputs: List<UExpr<*>>): TsUnknownCallModelExecution? =
        prepareOwnSlots(state, inputs, allowLargerMap = false)

    fun prepareMapOwnSlots(state: TsState, inputs: List<UExpr<*>>): TsUnknownCallModelExecution? =
        prepareOwnSlots(state, inputs, allowLargerMap = true)

    private fun prepareOwnSlots(
        state: TsState,
        inputs: List<UExpr<*>>,
        allowLargerMap: Boolean,
    ): TsUnknownCallModelExecution? {
        val array = inputs.single() as? UConcreteHeapRef ?: return null
        val type = state.arrayStorageType(array, EtsArrayType(EtsUnknownType, dimensions = 1)) as? EtsArrayType
            ?: return null
        val hasKnownSlots = array in state.knownArrayPropertyPresence
        val hasSlotProof = hasKnownSlots || state.hasDenseArrayShape(array, type)
        if (!hasSlotProof) return null

        val capacity = ownSlotCapacity(state, array, type, allowLargerMap)
        val guard = state.boundedArrayGuard(array, type, maximumLength = capacity)
        val successor = TsUnknownCallModelSuccessor(
            guard = guard,
            completion = TsUnknownCallModelCompletion.Normal {
                if (!hasKnownSlots) {
                    val length = memory.read(mkArrayLengthLValue(array, type))
                    markDenseArrayOwnSlots(array = array, length = length, capacity = SOURCE_ARRAY_MODEL_CAPACITY)
                }

                ctx.mkUndefinedValue()
            },
        )

        return TsUnknownCallModelExecution(
            successors = listOf(successor),
            residualGuard = state.ctx.mkNot(guard),
        )
    }

    private fun ownSlotCapacity(
        state: TsState,
        array: UConcreteHeapRef,
        type: EtsArrayType,
        allowLargerMap: Boolean,
    ): Int {
        if (!allowLargerMap || array !in state.knownArrayPropertyPresence) return SOURCE_ARRAY_MODEL_CAPACITY

        val length = state.memory.read(mkArrayLengthLValue(array, type))
        return if (length is KBitVec32Value) MAX_CONCRETE_MAP_LENGTH else SOURCE_ARRAY_MODEL_CAPACITY
    }

    fun hasOwnSlot(state: TsState, inputs: List<UExpr<*>>): TsUnknownCallModelExecution? = with(state.ctx) {
        val array = inputs[0] as? UConcreteHeapRef ?: return null
        val number = inputs[1].takeIf { it.sort == fp64Sort }?.asExpr(fp64Sort) ?: return null
        val guard = mkValidArrayIndexProperty(number)
        val index = mkFpToUint32AfterValidation(number, guard).asExpr(sizeSort)
        val present = state.knownArrayIndexPresence(array, index) ?: return null
        val successor = TsUnknownCallModelSuccessor(
            guard = guard,
            completion = TsUnknownCallModelCompletion.Normal { present },
        )

        TsUnknownCallModelExecution(
            successors = listOf(successor),
            residualGuard = mkNot(guard),
        )
    }
}
