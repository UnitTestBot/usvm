package org.usvm.machine.expr

import io.ksmt.expr.KBitVec32Value
import io.ksmt.expr.KFpRoundingMode.RoundTowardZero
import io.ksmt.sort.KBv8Sort
import io.ksmt.sort.KBvSort
import io.ksmt.sort.KFp64Sort
import io.ksmt.utils.asExpr
import io.ksmt.utils.cast
import org.jacodb.ets.model.EtsClassSignature
import org.jacodb.ets.model.EtsClassType
import org.jacodb.ets.model.EtsUnknownType
import org.usvm.UBoolExpr
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.collection.array.UArrayIndexLValue
import org.usvm.collection.field.UFieldLValue
import org.usvm.isAllocatedConcreteHeapRef
import org.usvm.isFalse
import org.usvm.isTrue
import org.usvm.machine.TsContext
import org.usvm.machine.TsSizeSort
import org.usvm.machine.call.intrinsic.TsByteBufferModels
import org.usvm.machine.call.intrinsic.nativeLittleEndian
import org.usvm.machine.call.intrinsic.readViewNumber
import org.usvm.machine.call.intrinsic.writeViewBytes
import org.usvm.machine.interpreter.TsStepScope
import org.usvm.machine.state.TsState
import org.usvm.machine.types.iteWriteIntoFakeObject

internal enum class TsByteObjectKind(val tag: Int, val className: String) {
    ARRAY_BUFFER(tag = 1, className = "ArrayBuffer"),
    UINT8_ARRAY(tag = 2, className = "Uint8Array"),
    DATA_VIEW(tag = 3, className = "DataView"),
    INT32_ARRAY(tag = 4, className = "Int32Array"),
    ;

    val isTypedArray: Boolean get() = this == UINT8_ARRAY || this == INT32_ARRAY
    val elementBytes: Int get() = if (this == INT32_ARRAY) Int.SIZE_BYTES else 1
}

private enum class ByteObjectSlot { KIND, BUFFER, OFFSET, LENGTH, EPOCH }
private object BufferBytes
private object ByteRangeErrorName
private object ActiveByteEpoch
private const val NEGATIVE_ZERO_KEY = "-0"
private const val NEGATIVE_ZERO = -0.0

internal val BYTE_RANGE_ERROR_TYPE = EtsClassType(EtsClassSignature.UNKNOWN.copy(name = "RangeError"))

internal data class TsByteObject(
    val kind: TsByteObjectKind,
    val ref: UConcreteHeapRef,
    val buffer: UConcreteHeapRef,
    val offset: UExpr<TsSizeSort>,
    val length: UExpr<TsSizeSort>,
)

internal fun TsState.byteObject(reference: UExpr<*>?): TsByteObject? = with(ctx) {
    val ref = reference as? UConcreteHeapRef ?: return null
    if (ref.isFakeObject()) return null

    val tag = memory.read(UFieldLValue(bv32Sort, ref, ByteObjectSlot.KIND)) as? KBitVec32Value ?: return null
    val kind = TsByteObjectKind.entries.firstOrNull { candidate -> candidate.tag == tag.intValue } ?: return null
    val buffer = memory.read(UFieldLValue(addressSort, ref, ByteObjectSlot.BUFFER)) as? UConcreteHeapRef ?: return null
    val offset = memory.read(UFieldLValue(bv32Sort, ref, ByteObjectSlot.OFFSET))
    val length = memory.read(UFieldLValue(bv32Sort, ref, ByteObjectSlot.LENGTH))
    TsByteObject(kind, ref, buffer, offset, length)
}

private fun TsContext.activeByteEpochSlot() =
    UFieldLValue(addressSort, mkStringConstantRef(""), ActiveByteEpoch)

internal fun TsState.byteStorageUsable(view: TsByteObject): Boolean = with(ctx) {
    val currentEpoch = memory.read(activeByteEpochSlot())
    val bufferEpoch = memory.read(UFieldLValue(addressSort, view.buffer, ByteObjectSlot.EPOCH))
    currentEpoch == bufferEpoch && isAllocatedConcreteHeapRef(currentEpoch)
}

private fun TsState.startByteEpochIfNeeded(): UHeapRef = with(ctx) {
    val slot = activeByteEpochSlot()
    val previous = memory.read(slot)
    if (isAllocatedConcreteHeapRef(previous)) return previous

    val token = memory.allocConcrete(EtsUnknownType)
    memory.write(slot, token, guard = trueExpr)

    token
}

internal fun TsState.initializeByteObject(
    ref: UConcreteHeapRef,
    kind: TsByteObjectKind,
    buffer: UConcreteHeapRef,
    offset: UExpr<TsSizeSort>,
    length: UExpr<TsSizeSort>,
) = with(ctx) {
    memory.write(UFieldLValue(bv32Sort, ref, ByteObjectSlot.KIND), mkBv(kind.tag), guard = trueExpr)
    memory.write(UFieldLValue(addressSort, ref, ByteObjectSlot.BUFFER), buffer, guard = trueExpr)
    memory.write(UFieldLValue(bv32Sort, ref, ByteObjectSlot.OFFSET), offset, guard = trueExpr)
    memory.write(UFieldLValue(bv32Sort, ref, ByteObjectSlot.LENGTH), length, guard = trueExpr)
    if (kind == TsByteObjectKind.ARRAY_BUFFER) {
        val epoch = startByteEpochIfNeeded()
        memory.write(UFieldLValue(addressSort, ref, ByteObjectSlot.EPOCH), epoch, guard = trueExpr)
    }
}

private fun TsContext.byteSlot(buffer: UHeapRef, index: UExpr<TsSizeSort>) =
    UArrayIndexLValue(bv8Sort, buffer, index, BufferBytes)

internal fun TsState.readByte(buffer: UHeapRef, index: UExpr<TsSizeSort>): UExpr<KBv8Sort> =
    memory.read(ctx.byteSlot(buffer, index))

internal fun TsState.writeByte(
    buffer: UHeapRef,
    index: UExpr<TsSizeSort>,
    byte: UExpr<KBv8Sort>,
    guard: UBoolExpr = ctx.trueExpr,
) {
    memory.write(ctx.byteSlot(buffer, index), byte, guard = guard)
}

internal fun TsState.initializeZeroBytes(buffer: UConcreteHeapRef, capacity: Int) = with(ctx) {
    for (index in 0 until capacity) {
        writeByte(buffer, mkBv(index), mkBv(0, bv8Sort))
    }
}

internal fun TsContext.byteIndexAsNumber(
    index: UExpr<out KBvSort>,
    signed: Boolean = false,
): UExpr<KFp64Sort> =
    mkBvToFpExpr(
        sort = fp64Sort,
        roundingMode = fpRoundingModeSortDefaultValue(),
        value = index.cast(),
        signed = signed,
    )

internal fun TsContext.numberAsSmallByteIndex(number: UExpr<KFp64Sort>): UExpr<TsSizeSort> =
    mkFpToBvExpr(
        roundingMode = mkFpRoundingModeExpr(RoundTowardZero),
        value = number,
        bvSize = bv32Sort.sizeBits.toInt(),
        isSigned = false,
    ).asExpr(bv32Sort)

internal fun TsContext.byteIndexNumber(
    value: UExpr<*>?,
    default: UExpr<KFp64Sort>,
): UExpr<KFp64Sort>? = when {
    value == null || value == mkUndefinedValue() -> default
    value == mkTsNullValue() -> mkFp64(0.0)
    value.sort == fp64Sort -> value.asExpr(fp64Sort)
    value.sort == boolSort -> mkIte(value.asExpr(boolSort), mkFp64(1.0), mkFp64(0.0))
    else -> null
}

internal fun TsContext.integerOrZero(value: UExpr<KFp64Sort>): UExpr<KFp64Sort> {
    val truncated = mkFpRoundToIntegralExpr(mkFpRoundingModeExpr(RoundTowardZero), value)
    return mkIte(mkFpIsNaNExpr(value), mkFp64(0.0), truncated)
}

/** A residual call may mutate bytes through aliases unreachable from its top-level operands. */
internal fun TsState.invalidateBytesAfterResidual() = with(ctx) {
    val slot = activeByteEpochSlot()
    val previous = memory.read(slot)
    if (!isAllocatedConcreteHeapRef(previous)) return

    memory.write(slot, mkUndefinedValue(), guard = trueExpr)
}

internal fun TsContext.readByteMetadata(
    scope: TsStepScope,
    ref: UHeapRef,
    name: String,
): TsIntrinsicFieldResult<UExpr<*>> {
    val view = scope.calcOnState { byteObject(ref) } ?: return TsIntrinsicFieldResult.NotApplicable
    val numericKey = name.canonicalByteIndex()
    if (view.kind.isTypedArray && numericKey != null) {
        return readByteElement(scope, view, index = mkFp64(numericKey), negativeZeroKey = name == NEGATIVE_ZERO_KEY)
    }

    val isViewMetadata = view.kind != TsByteObjectKind.ARRAY_BUFFER && name in setOf("buffer", "byteOffset")
    val isTypedArrayLength = view.kind.isTypedArray && name == "length"
    val recognized = name == "byteLength" || isViewMetadata || isTypedArrayLength
    if (!recognized) return TsIntrinsicFieldResult.NotApplicable

    val live = scope.calcOnState { byteStorageUsable(view) }
    if (!live) {
        scope.doWithState { terminateAsUnsupported(reason = "Byte buffer escaped to an unmodeled operation") }
        return TsIntrinsicFieldResult.Stopped
    }

    val value = when (name) {
        "buffer" -> view.buffer
        "byteOffset" -> byteIndexAsNumber(view.offset)
        "byteLength" -> byteIndexAsNumber(mkBvMulExpr(view.length, mkBv(view.kind.elementBytes)))
        else -> byteIndexAsNumber(view.length)
    }
    return TsIntrinsicFieldResult.Handled(value)
}

internal fun TsContext.readByteRangeErrorName(scope: TsStepScope, ref: UHeapRef, name: String): UExpr<*>? {
    if (name != "name" || ref !is UConcreteHeapRef) return null

    val storedName = scope.calcOnState { memory.read(UFieldLValue(addressSort, ref, ByteRangeErrorName)) }
    return storedName.takeIf { it is UConcreteHeapRef && getStringConstantValue(it) == "RangeError" }
}

internal fun TsState.allocateByteRangeError(): UConcreteHeapRef = with(ctx) {
    val error = memory.allocConcrete(BYTE_RANGE_ERROR_TYPE)
    val name = mkInitializedStringConstant("RangeError")
    memory.write(UFieldLValue(addressSort, error, ByteRangeErrorName), name, guard = trueExpr)

    error
}

internal fun TsContext.tryReadByteElement(
    scope: TsStepScope,
    ref: UHeapRef,
    index: UExpr<*>,
): TsIntrinsicFieldResult<UExpr<*>> {
    val view = scope.calcOnState { byteObject(ref) } ?: return TsIntrinsicFieldResult.NotApplicable
    if (!view.kind.isTypedArray) return TsIntrinsicFieldResult.NotApplicable

    if (index.sort == fp64Sort) {
        return readByteElement(scope, view, index.asExpr(fp64Sort), negativeZeroKey = false)
    }

    val key = (index as? UConcreteHeapRef)?.let(::getStringConstantValue)
    if (key == null) {
        return unsupportedByteUse(scope, "Typed array indexing requires a known property key")
    }

    val numeric = key.canonicalByteIndex()
    if (numeric != null) {
        return readByteElement(scope, view, mkFp64(numeric), negativeZeroKey = key == NEGATIVE_ZERO_KEY)
    }

    return TsIntrinsicFieldResult.NotApplicable
}

private fun TsContext.readByteElement(
    scope: TsStepScope,
    view: TsByteObject,
    index: UExpr<KFp64Sort>,
    negativeZeroKey: Boolean,
): TsIntrinsicFieldResult<UExpr<*>> {
    if (!scope.calcOnState { byteStorageUsable(view) }) {
        return unsupportedByteUse(scope, "Byte buffer escaped to an unmodeled operation")
    }

    val valid = byteElementExists(view, index)
    if (valid.isFalse || negativeZeroKey) return TsIntrinsicFieldResult.Handled(mkUndefinedValue())

    val relative = mkBvMulExpr(numberAsSmallByteIndex(index), mkBv(view.kind.elementBytes))
    val absolute = mkBvAddExpr(view.offset, relative)
    val element = scope.calcOnState {
        readViewNumber(
            buffer = view.buffer,
            offset = absolute,
            count = view.kind.elementBytes,
            littleEndian = mkBool(nativeLittleEndian),
            signed = view.kind == TsByteObjectKind.INT32_ARRAY,
        )
    }
    if (valid.isTrue) return TsIntrinsicFieldResult.Handled(element)

    val result = iteWriteIntoFakeObject(
        scope = scope,
        condition = valid,
        trueBranchValue = element,
        falseBranchValue = mkUndefinedValue(),
    )
    return TsIntrinsicFieldResult.from(result)
}

internal fun TsContext.tryWriteByteElement(
    scope: TsStepScope,
    ref: UHeapRef,
    index: UExpr<*>,
    value: UExpr<*>,
): TsIntrinsicFieldResult<Unit> {
    val view = scope.calcOnState { byteObject(ref) } ?: return TsIntrinsicFieldResult.NotApplicable
    if (!view.kind.isTypedArray) return TsIntrinsicFieldResult.NotApplicable

    if (index.sort == fp64Sort) {
        return writeByteElement(scope, view, index.asExpr(fp64Sort), value, negativeZeroKey = false)
    }

    val key = (index as? UConcreteHeapRef)?.let(::getStringConstantValue)
    if (key == null) {
        return unsupportedByteUse(scope, "Typed array assignment requires a known property key")
    }

    val numeric = key.canonicalByteIndex()
    if (numeric != null) {
        return writeByteElement(scope, view, mkFp64(numeric), value, negativeZeroKey = key == NEGATIVE_ZERO_KEY)
    }

    return TsIntrinsicFieldResult.NotApplicable
}

internal fun TsContext.tryWriteByteNamedProperty(
    scope: TsStepScope,
    ref: UHeapRef,
    name: String,
    value: UExpr<*>,
): TsIntrinsicFieldResult<Unit> {
    val view = scope.calcOnState { byteObject(ref) } ?: return TsIntrinsicFieldResult.NotApplicable
    val numeric = name.canonicalByteIndex()
    if (view.kind.isTypedArray && numeric != null) {
        return writeByteElement(scope, view, mkFp64(numeric), value, negativeZeroKey = name == NEGATIVE_ZERO_KEY)
    }

    if (readByteMetadata(scope, ref, name) != TsIntrinsicFieldResult.NotApplicable) {
        return unsupportedByteUse(scope, "Writing readonly byte-buffer metadata is unsupported")
    }
    val modifiesBuiltin = name == "constructor" || TsByteBufferModels.includesMethod(view.kind, name)
    if (modifiesBuiltin) {
        return unsupportedByteUse(scope, "Writing a modeled byte-buffer method is unsupported")
    }

    return TsIntrinsicFieldResult.NotApplicable
}

private fun TsContext.writeByteElement(
    scope: TsStepScope,
    view: TsByteObject,
    index: UExpr<KFp64Sort>,
    value: UExpr<*>,
    negativeZeroKey: Boolean,
): TsIntrinsicFieldResult<Unit> {
    if (!scope.calcOnState { byteStorageUsable(view) }) {
        return unsupportedByteUse(scope, "Byte buffer escaped to an unmodeled operation")
    }

    // IntegerIndexedElementSet performs ToNumber before checking whether the index is valid.
    val numericValue = byteIndexNumber(value, default = mkFp64NaN())
    if (numericValue == null) {
        return unsupportedByteUse(scope, "Typed array assignment requires a modeled primitive value conversion")
    }
    if (negativeZeroKey) return TsIntrinsicFieldResult.Handled(Unit)

    val valid = byteElementExists(view, index)
    val relative = mkBvMulExpr(numberAsSmallByteIndex(index), mkBv(view.kind.elementBytes))
    val absolute = mkBvAddExpr(view.offset, relative)
    val bits = mkEcmaScriptToUint32(numericValue)
    scope.doWithState {
        writeViewBytes(
            buffer = view.buffer,
            offset = absolute,
            bits = bits,
            count = view.kind.elementBytes,
            littleEndian = mkBool(nativeLittleEndian),
            guard = valid,
        )
    }
    return TsIntrinsicFieldResult.Handled(Unit)
}

internal fun String.canonicalByteIndex(): Double? {
    if (this == NEGATIVE_ZERO_KEY) return NEGATIVE_ZERO

    val numeric = toDoubleOrNull() ?: return null
    return numeric.takeIf { it.toEcmaScriptString() == this }
}

private fun unsupportedByteUse(scope: TsStepScope, detail: String): TsIntrinsicFieldResult.Stopped {
    scope.doWithState { terminateAsUnsupported(reason = detail) }
    return TsIntrinsicFieldResult.Stopped
}

private fun TsContext.byteElementExists(view: TsByteObject, numericIndex: UExpr<KFp64Sort>): UBoolExpr {
    val integer = integerOrZero(numericIndex)
    val length = byteIndexAsNumber(view.length)
    val zero = mkFp64(0.0)
    return mkAnd(
        mkFpEqualExpr(integer, numericIndex),
        mkFpGreaterOrEqualExpr(numericIndex, zero),
        mkFpLessExpr(numericIndex, length),
    )
}
