package org.usvm.machine.call.intrinsic

import io.ksmt.sort.KFp64Sort
import io.ksmt.utils.asExpr
import org.jacodb.ets.model.EtsArrayType
import org.jacodb.ets.model.EtsLocal
import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsMethodSignature
import org.jacodb.ets.model.EtsNumberType
import org.jacodb.ets.model.EtsUnclearRefType
import org.jacodb.ets.utils.getDeclaredLocals
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.api.typeStreamOf
import org.usvm.getIntValue
import org.usvm.isFalse
import org.usvm.isTrue
import org.usvm.machine.call.TsResidualCallPolicy
import org.usvm.machine.call.TsUnknownCall
import org.usvm.machine.call.TsUnknownCallFailureReason
import org.usvm.machine.call.TsUnknownCallModel
import org.usvm.machine.call.TsUnknownCallModelCompletion
import org.usvm.machine.call.TsUnknownCallModelExecution
import org.usvm.machine.call.TsUnknownCallModelSuccessor
import org.usvm.machine.call.TsUnknownCallTarget
import org.usvm.machine.expr.TsByteObjectKind
import org.usvm.machine.expr.initializeByteObject
import org.usvm.machine.expr.mkEcmaScriptToUint32
import org.usvm.machine.interpreter.getGlobals
import org.usvm.machine.state.TsState
import org.usvm.types.singleOrNull
import org.usvm.util.knownArrayIndexPresence
import org.usvm.util.mkArrayLengthLValue
import org.usvm.util.readTypedArrayElement
import java.nio.ByteOrder

internal val nativeLittleEndian = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN

/** A source binding typed as typeof globalThis.Int32Array may still hold a user-defined function. */
internal fun EtsMethod.isNativeInt32ArrayFrom(source: EtsLocal, callee: EtsMethodSignature): Boolean {
    if (source.name != "Int32Array" || callee.name != "from") return false

    val constructor = source.type as? EtsUnclearRefType ?: return false
    val result = callee.returnType as? EtsUnclearRefType ?: return false
    if (constructor.name != "Int32ArrayConstructor" || result.name != "Int32Array") return false

    val file = enclosingClass?.declaringFile ?: return false
    val shadowed = parameters.any { it.name == source.name } ||
        getDeclaredLocals().any { it.name == source.name } ||
        file.getGlobals().any { it.name == source.name } ||
        file.importInfos.any { it.name == source.name }

    return !shadowed
}

internal object TsInt32ArrayFrom : TsUnknownCallModel {
    override val id = "ts.int32Array.from"
    override val target = TsUnknownCallTarget(
        methodName = "%int32Array.from",
        failureReason = TsUnknownCallFailureReason.PARTIAL_APPROXIMATION,
    )

    // Only the lookup key changes. Ordinary Array.from and user methods keep their original target.
    fun canonicalModelCall(state: TsState, call: TsUnknownCall): TsUnknownCall? {
        if (call.callee.name != "from" || call.failureReason != target.failureReason) return null

        val source = call.receiver?.source as? EtsLocal ?: return null
        if (!state.lastEnteredMethod.isNativeInt32ArrayFrom(source, call.callee)) return null

        return call.copy(callee = call.callee.copy(name = target.methodName))
    }

    override fun residualPolicy(state: TsState, call: TsUnknownCall): TsResidualCallPolicy =
        TsResidualCallPolicy.STOP_PATH

    override fun apply(state: TsState, call: TsUnknownCall): TsUnknownCallModelExecution? {
        val array = call.arguments.singleOrNull()?.resolved as? UConcreteHeapRef ?: return null
        val numbers = state.denseNumbers(array) ?: return null

        val copy = TsUnknownCallModelSuccessor(
            guard = state.ctx.trueExpr,
            completion = TsUnknownCallModelCompletion.Normal { copyInt32Array(numbers) },
        )
        return TsUnknownCallModelExecution(listOf(copy))
    }
}

private fun TsState.denseNumbers(source: UConcreteHeapRef): List<UExpr<KFp64Sort>>? = with(ctx) {
    if (source in unsupportedIteratorArrays || source.hasFakeValueBranch()) return null

    val type = memory.typeStreamOf(source).singleOrNull() as? EtsArrayType ?: return null
    if (type.dimensions != 1 || type.elementType != EtsNumberType) return null

    val length = getIntValue(memory.read(mkArrayLengthLValue(source, type))) ?: return null
    if (length !in 0..(BUFFER_CAPACITY / Int.SIZE_BYTES)) return null

    List(length) { index ->
        val key = mkBv(index)
        val present = knownArrayIndexPresence(source, key)
        if (present?.isTrue != true) return null

        val value = readTypedArrayElement(source, key, type)
        if (!value.hasBoxedValue.isFalse) return null

        value.nativeValue.asExpr(fp64Sort)
    }
}

private fun TsState.copyInt32Array(values: List<UExpr<KFp64Sort>>): UConcreteHeapRef = with(ctx) {
    val kind = TsByteObjectKind.INT32_ARRAY
    val view = memory.allocConcrete(kind.type())
    val buffer = memory.allocConcrete(TsByteObjectKind.ARRAY_BUFFER.type())
    initializeByteObject(buffer, TsByteObjectKind.ARRAY_BUFFER, buffer, mkBv(0), mkBv(values.size * Int.SIZE_BYTES))
    initializeByteObject(view, kind, buffer, mkBv(0), mkBv(values.size))

    for ((index, number) in values.withIndex()) {
        val bits = mkEcmaScriptToUint32(number)
        writeViewBytes(
            buffer = buffer,
            offset = mkBv(index * Int.SIZE_BYTES),
            bits = bits,
            count = Int.SIZE_BYTES,
            littleEndian = mkBool(nativeLittleEndian),
        )
    }

    view
}
