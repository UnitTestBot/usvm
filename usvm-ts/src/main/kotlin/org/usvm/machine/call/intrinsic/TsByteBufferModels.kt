package org.usvm.machine.call.intrinsic

import io.ksmt.expr.KFp64Value
import io.ksmt.sort.KBvSort
import io.ksmt.sort.KFp64Sort
import io.ksmt.utils.asExpr
import io.ksmt.utils.cast
import org.jacodb.ets.model.EtsClassSignature
import org.jacodb.ets.model.EtsClassType
import org.jacodb.ets.utils.CONSTRUCTOR_NAME
import org.usvm.UBoolExpr
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.api.typeStreamOf
import org.usvm.isTrue
import org.usvm.machine.TS_RANGE_ERROR_TYPE
import org.usvm.machine.TS_TYPE_ERROR_TYPE
import org.usvm.machine.TsContext
import org.usvm.machine.TsSizeSort
import org.usvm.machine.allocateRangeError
import org.usvm.machine.call.TsUnknownCall
import org.usvm.machine.call.TsUnknownCallModel
import org.usvm.machine.call.TsUnknownCallModelCompletion
import org.usvm.machine.call.TsUnknownCallModelExecution
import org.usvm.machine.call.TsUnknownCallModelSuccessor
import org.usvm.machine.call.TsUnknownCallTarget
import org.usvm.machine.expr.BIGINT_BITS
import org.usvm.machine.expr.TsByteObject
import org.usvm.machine.expr.TsByteObjectKind
import org.usvm.machine.expr.byteIndexAsNumber
import org.usvm.machine.expr.byteIndexNumber
import org.usvm.machine.expr.byteObject
import org.usvm.machine.expr.byteStorageUsable
import org.usvm.machine.expr.deletedFieldLValue
import org.usvm.machine.expr.initializeByteObject
import org.usvm.machine.expr.initializeZeroBytes
import org.usvm.machine.expr.integerOrZero
import org.usvm.machine.expr.mkEcmaScriptToUint32
import org.usvm.machine.expr.numberAsSmallByteIndex
import org.usvm.machine.expr.readByte
import org.usvm.machine.expr.uint8InstanceType
import org.usvm.machine.expr.writeByte
import org.usvm.machine.state.TsState
import org.usvm.types.singleOrNull

internal const val BUFFER_CAPACITY = 256
private const val MAX_SAFE_INDEX = 9_007_199_254_740_991.0
private const val BITS_PER_BYTE = 8
private const val UINT16_BYTES = 2
private const val UINT32_BYTES = 4
private const val WORD64_BYTES = 8
private const val SETTER_ARGUMENT_COUNT = 3

private enum class ViewElement { UNSIGNED, FLOAT, BIGINT, BIGUINT }

internal object TsByteBufferModels : TsBuiltInUnknownCallModelFamily {
    /** Dynamic new through a local can lack a declared owner. Only use the allocated receiver's identity. */
    fun canonicalConstructorCall(state: TsState, call: TsUnknownCall): TsUnknownCall? {
        val callee = call.callee
        if (callee.name != CONSTRUCTOR_NAME || callee.enclosingClass != EtsClassSignature.UNKNOWN) return null

        val receiver = call.receiver?.resolved as? UConcreteHeapRef ?: return null
        val type = state.memory.typeStreamOf(receiver).singleOrNull()
        if (type != uint8InstanceType || state.byteObject(receiver) != null) return null

        return call.copy(callee = callee.copy(enclosingClass = uint8InstanceType.signature))
    }

    fun includesMethod(kind: TsByteObjectKind, name: String): Boolean {
        val prefix = "ts.${kind.className.replaceFirstChar(Char::lowercaseChar)}."
        return models.any { model -> model.id.startsWith(prefix) && model.target.methodName == name }
    }

    override val models: List<TsUnknownCallModel> = buildList {
        add(TsInt32ArrayFrom)
        for (kind in TsByteObjectKind.entries) {
            add(
                BufferModel(
                    id = "ts.${kind.className.replaceFirstChar(Char::lowercaseChar)}.constructor",
                    name = CONSTRUCTOR_NAME,
                    owner = kind.className,
                ) { state, call -> state.constructByteObject(kind, call) },
            )
        }
        add(
            BufferModel(id = "ts.uint8Array.subarray", name = "subarray", owner = null, TsState::subarray),
        )
        val integers = listOf("Uint8" to 1, "Uint16" to UINT16_BYTES, "Uint32" to UINT32_BYTES)
        for ((suffix, bytes) in integers) {
            add(
                BufferModel(id = "ts.dataView.get$suffix", name = "get$suffix", owner = null) { state, call ->
                    state.dataViewAccess(call, bytes = bytes, write = false, element = ViewElement.UNSIGNED)
                },
            )
            add(
                BufferModel(id = "ts.dataView.set$suffix", name = "set$suffix", owner = null) { state, call ->
                    state.dataViewAccess(call, bytes = bytes, write = true, element = ViewElement.UNSIGNED)
                },
            )
        }
        val wideIntegers = listOf("BigInt64" to ViewElement.BIGINT, "BigUint64" to ViewElement.BIGUINT)
        for ((suffix, element) in wideIntegers) {
            add(
                BufferModel(id = "ts.dataView.get$suffix", name = "get$suffix", owner = null) { state, call ->
                    state.dataViewAccess(call, bytes = WORD64_BYTES, write = false, element = element)
                },
            )
        }

        val floats = listOf("Float32" to UINT32_BYTES, "Float64" to WORD64_BYTES)
        for ((suffix, bytes) in floats) {
            add(
                BufferModel(id = "ts.dataView.set$suffix", name = "set$suffix", owner = null) { state, call ->
                    state.dataViewAccess(call, bytes = bytes, write = true, element = ViewElement.FLOAT)
                },
            )
        }
    }
}

private class BufferModel(
    override val id: String,
    name: String,
    owner: String?,
    private val implementation: (TsState, TsUnknownCall) -> TsUnknownCallModelExecution?,
) : TsUnknownCallModel {
    override val target = TsUnknownCallTarget(methodName = name, enclosingClassName = owner)
    override fun apply(state: TsState, call: TsUnknownCall): TsUnknownCallModelExecution? = implementation(state, call)
}

internal fun TsByteObjectKind.type(): EtsClassType =
    EtsClassType(EtsClassSignature.UNKNOWN.copy(name = className))

private fun TsState.constructByteObject(kind: TsByteObjectKind, call: TsUnknownCall): TsUnknownCallModelExecution? {
    val nativeType = kind.type()
    val receiver = call.receiver?.resolved as? UConcreteHeapRef ?: return null
    val identity = memory.typeStreamOf(receiver).singleOrNull()
    val looksLikeBuiltin = call.callee.enclosingClass == nativeType.signature && identity == nativeType
    if (!looksLikeBuiltin) return null

    val hasShadow = ctx.scene.projectClasses.any { candidate -> candidate.name == kind.className }
    if (hasShadow || byteObject(receiver) != null) return null

    val arguments = call.arguments.map { argument -> argument.resolved ?: return null }
    val input = arguments.firstOrNull()
    if (kind == TsByteObjectKind.INT32_ARRAY) {
        // Only the numeric length overload. Existing buffers need alignment and offset checks.
        val numericLengthOnly = arguments.size <= 1 && (input == null || input.sort == ctx.fp64Sort)
        if (!numericLengthOnly) return null
        return constructZeroedStorage(kind, receiver, input)
    }

    val buffer = byteObject(input)
    if (buffer?.kind == TsByteObjectKind.ARRAY_BUFFER && kind != TsByteObjectKind.ARRAY_BUFFER) {
        if (!byteStorageUsable(buffer)) return null

        return constructView(kind, receiver, buffer, arguments)
    }
    if (kind == TsByteObjectKind.DATA_VIEW) return null

    // An options object may request a resizable ArrayBuffer.
    val hasArrayBufferOptions = kind == TsByteObjectKind.ARRAY_BUFFER &&
        arguments.getOrNull(1)?.let { value -> value != ctx.mkUndefinedValue() } == true
    if (hasArrayBufferOptions) return null

    return constructZeroedStorage(kind, receiver, input)
}

private fun TsState.constructZeroedStorage(
    kind: TsByteObjectKind,
    receiver: UConcreteHeapRef,
    rawLength: UExpr<*>?,
): TsUnknownCallModelExecution? = with(ctx) {
    val number = byteIndexNumber(rawLength, default = mkFp64(0.0)) ?: return null
    val length = integerOrZero(number)
    val concrete = (length as? KFp64Value)?.value
    val limit = BUFFER_CAPACITY / kind.elementBytes
    val capacity = concrete?.coerceIn(0.0, limit.toDouble())?.toInt() ?: limit
    val valid = isToIndexValue(length)
    val modeled = mkAnd(valid, mkFpLessOrEqualExpr(length, mkFp64(capacity.toDouble())))
    val success = ok(modeled) {
        val buffer = if (kind == TsByteObjectKind.ARRAY_BUFFER) {
            receiver
        } else {
            memory.allocConcrete(TsByteObjectKind.ARRAY_BUFFER.type())
        }
        val elements = numberAsSmallByteIndex(length)
        val bytes = mkBvMulExpr(elements, mkBv(kind.elementBytes))
        initializeByteObject(buffer, TsByteObjectKind.ARRAY_BUFFER, buffer, mkBv(0), bytes)
        initializeZeroBytes(buffer, capacity * kind.elementBytes)
        if (kind.isTypedArray) {
            initializeByteObject(receiver, kind, buffer, mkBv(0), elements)
        }

        receiver
    }

    byteExecution(success, rangeError(mkNot(valid)))
}

private fun TsState.constructView(
    kind: TsByteObjectKind,
    view: UConcreteHeapRef,
    buffer: TsByteObject,
    arguments: List<UExpr<*>>,
): TsUnknownCallModelExecution? = with(ctx) {
    val offsetInput = byteIndexNumber(arguments.getOrNull(1), default = mkFp64(0.0)) ?: return null
    val offset = integerOrZero(offsetInput)
    val bufferLength = byteIndexAsNumber(buffer.length)
    val offsetFits = mkAnd(isToIndexValue(offset), mkFpLessOrEqualExpr(offset, bufferLength))
    val available = mkBvSubExpr(buffer.length, numberAsSmallByteIndex(offset))
    val lengthArgument = arguments.getOrNull(2)
    val defaultLength = lengthArgument == null || lengthArgument == mkUndefinedValue()
    val requestedLength = byteIndexNumber(lengthArgument, default = byteIndexAsNumber(available)) ?: return null
    val length = integerOrZero(requestedLength)
    val lengthFits = if (defaultLength) {
        trueExpr
    } else {
        val availableNumber = byteIndexAsNumber(available)
        mkAnd(isToIndexValue(length), mkFpLessOrEqualExpr(length, availableNumber))
    }
    val valid = mkAnd(offsetFits, lengthFits)
    val success = ok(valid) {
        initializeByteObject(view, kind, buffer.ref, numberAsSmallByteIndex(offset), numberAsSmallByteIndex(length))
        view
    }

    byteExecution(success, rangeError(mkNot(valid)))
}

private fun TsState.subarray(call: TsUnknownCall): TsUnknownCallModelExecution? = with(ctx) {
    val view = supportedReceiver(call, TsByteObjectKind.UINT8_ARRAY) ?: return null
    val mayOverrideSpecies = mayHaveOwnByteProperty(view.ref, name = "constructor")
    if (mayOverrideSpecies) return null

    val arguments = call.arguments.take(2).map { argument -> argument.resolved ?: return null }
    val length = byteIndexAsNumber(view.length)
    val start = relativeIndex(arguments.getOrNull(0), default = mkFp64(0.0), length = length) ?: return null
    val end = relativeIndex(arguments.getOrNull(1), default = length, length = length) ?: return null
    val derivedOffset = mkBvAddExpr(view.offset, start)
    val size = mkIte(mkBvUnsignedLessOrEqualExpr(end, start), mkBv(0), mkBvSubExpr(end, start))

    val slice = ok(trueExpr) {
        val result = memory.allocConcrete(TsByteObjectKind.UINT8_ARRAY.type())
        initializeByteObject(result, TsByteObjectKind.UINT8_ARRAY, view.buffer, derivedOffset, size)
        result
    }
    byteExecution(slice)
}

private fun TsContext.relativeIndex(
    value: UExpr<*>?,
    default: UExpr<KFp64Sort>,
    length: UExpr<KFp64Sort>,
): UExpr<TsSizeSort>? {
    val raw = byteIndexNumber(value, default) ?: return null
    val integer = integerOrZero(raw)
    val zero = mkFp64(0.0)
    val relativeToEnd = mkFpAddExpr(fpRoundingModeSortDefaultValue(), length, integer)
    val negative = mkIte(mkFpLessOrEqualExpr(relativeToEnd, zero), zero, relativeToEnd)
    val positive = mkIte(mkFpGreaterOrEqualExpr(integer, length), length, integer)
    return numberAsSmallByteIndex(mkIte(mkFpLessExpr(integer, zero), negative, positive))
}

private fun TsState.dataViewAccess(
    call: TsUnknownCall,
    bytes: Int,
    write: Boolean,
    element: ViewElement,
): TsUnknownCallModelExecution? = with(ctx) {
    val view = supportedReceiver(call, TsByteObjectKind.DATA_VIEW) ?: return null
    val argumentCount = if (write) SETTER_ARGUMENT_COUNT else 2
    val arguments = call.arguments.take(argumentCount).map { argument -> argument.resolved ?: return null }
    if (arguments.firstOrNull()?.sort == bigIntSort) return byteIndexTypeError()

    val rawOffset = byteIndexNumber(arguments.firstOrNull(), default = mkFp64(0.0)) ?: return null
    val offset = integerOrZero(rawOffset)
    val absolute = mkBvAddExpr(view.offset, numberAsSmallByteIndex(offset))
    val length = byteIndexAsNumber(view.length)
    val lastOffset = mkFpSubExpr(fpRoundingModeSortDefaultValue(), length, mkFp64(bytes.toDouble()))
    val valid = mkAnd(isToIndexValue(offset), mkFpLessOrEqualExpr(offset, lastOffset))

    val endianIndex = if (write) 2 else 1
    val littleEndian = if (bytes == 1) falseExpr else primitiveEndian(arguments.getOrNull(endianIndex)) ?: return null
    if (!write) {
        val result = ok(valid) {
            val bits = readViewBits(view.buffer, absolute, bytes, littleEndian)
            val extension = BIGINT_BITS - bits.sort.sizeBits.toInt()
            when (element) {
                ViewElement.BIGINT -> mkBvSignExtensionExpr(extension, bits)
                ViewElement.BIGUINT -> mkBvZeroExtensionExpr(extension, bits)
                ViewElement.UNSIGNED -> byteIndexAsNumber(bits)
                ViewElement.FLOAT -> error("Floating-point DataView reads are not registered")
            }
        }
        return byteExecution(result, rangeError(mkNot(valid)))
    }

    val number = byteIndexNumber(arguments.getOrNull(1), default = mkFp64NaN()) ?: return null
    // V8 may preserve NaN payload bits. The symbolic IEEE NaN does not carry that payload.
    val float = element == ViewElement.FLOAT
    val hasRepresentableBits = if (float) mkNot(mkFpIsNaNExpr(number)) else trueExpr
    val canWrite = mkAnd(valid, hasRepresentableBits)
    val setter = ok(canWrite) {
        val bits = if (float) floatBits(number, bytes) else mkEcmaScriptToUint32(number)
        writeViewBytes(view.buffer, absolute, bits, bytes, littleEndian)
        mkUndefinedValue()
    }
    byteExecution(setter, rangeError(mkNot(valid)))
}

private fun TsState.byteIndexTypeError(): TsUnknownCallModelExecution? {
    val completion = TsUnknownCallModelCompletion.Exceptional {
        memory.allocConcrete(TS_TYPE_ERROR_TYPE) to TS_TYPE_ERROR_TYPE
    }
    val failure = TsUnknownCallModelSuccessor(guard = ctx.trueExpr, completion = completion)
    return byteExecution(failure)
}

private fun TsState.supportedReceiver(call: TsUnknownCall, kind: TsByteObjectKind): TsByteObject? {
    val view = byteObject(call.receiver?.resolved) ?: return null
    if (view.kind != kind || !byteStorageUsable(view)) return null

    val shadowed = mayHaveOwnByteProperty(view.ref, call.callee.name)
    return view.takeUnless { shadowed }
}

private fun TsState.mayHaveOwnByteProperty(ref: UConcreteHeapRef, name: String): Boolean {
    if ((ref to name) !in writtenConcreteFields) return false

    val deleted = memory.read(ctx.deletedFieldLValue(ref, name))
    return !deleted.isTrue
}

private fun TsContext.primitiveEndian(value: UExpr<*>?): UBoolExpr? = when {
    value == null || value == mkUndefinedValue() || value == mkTsNullValue() -> falseExpr
    value.sort == boolSort -> value.asExpr(boolSort)
    value.sort == bigIntSort -> mkNot(mkEq(value.asExpr(bigIntSort), mkBv(0, bigIntSort)))
    value.sort == fp64Sort -> {
        val number = value.asExpr(fp64Sort)
        mkAnd(mkNot(mkFpIsNaNExpr(number)), mkNot(mkFpEqualExpr(number, mkFp64(0.0))))
    }
    else -> null
}

internal fun TsState.readViewNumber(
    buffer: UHeapRef,
    offset: UExpr<TsSizeSort>,
    count: Int,
    littleEndian: UBoolExpr,
    signed: Boolean,
): UExpr<KFp64Sort> = ctx.byteIndexAsNumber(readViewBits(buffer, offset, count, littleEndian), signed = signed)

private fun TsState.readViewBits(
    buffer: UHeapRef,
    offset: UExpr<TsSizeSort>,
    count: Int,
    littleEndian: UBoolExpr,
): UExpr<KBvSort> = with(ctx) {
    val bytes = List(count) { i -> readByte(buffer, mkBvAddExpr(offset, mkBv(i))) }
    fun combine(ordered: List<UExpr<out KBvSort>>): UExpr<KBvSort> {
        var result: UExpr<KBvSort> = ordered.first().cast()
        for (byte in ordered.drop(1)) result = mkBvConcatExpr(result, byte)
        return result
    }
    mkIte(littleEndian, combine(bytes.reversed()), combine(bytes))
}

private fun TsContext.floatBits(number: UExpr<KFp64Sort>, bytes: Int): UExpr<KBvSort> {
    if (bytes == UINT32_BYTES) {
        val single = mkFpToFpExpr(
            sort = fp32Sort,
            roundingMode = fpRoundingModeSortDefaultValue(),
            value = number,
        )
        return mkFpToIEEEBvExpr(single)
    }
    return mkFpToIEEEBvExpr(number)
}

internal fun TsState.writeViewBytes(
    buffer: UHeapRef,
    offset: UExpr<TsSizeSort>,
    bits: UExpr<KBvSort>,
    count: Int,
    littleEndian: UBoolExpr,
    guard: UBoolExpr = ctx.trueExpr,
) = with(ctx) {
    val bytes = List(count) { i ->
        val low = i * BITS_PER_BYTE
        mkBvExtractExpr(high = low + BITS_PER_BYTE - 1, low = low, value = bits).asExpr(bv8Sort)
    }
    for ((index, little) in bytes.withIndex()) {
        val absolute = mkBvAddExpr(offset, mkBv(index))
        val big = bytes[count - index - 1]
        writeByte(buffer, absolute, mkIte(littleEndian, little, big), guard = guard)
    }
}

private fun TsContext.isToIndexValue(index: UExpr<KFp64Sort>): UBoolExpr =
    mkAnd(mkFpGreaterOrEqualExpr(index, mkFp64(0.0)), mkFpLessOrEqualExpr(index, mkFp64(MAX_SAFE_INDEX)))

private fun ok(guard: UBoolExpr, result: TsState.() -> UExpr<*>) = TsUnknownCallModelSuccessor(
    guard = guard,
    completion = TsUnknownCallModelCompletion.Normal(result),
)

private fun rangeError(guard: UBoolExpr) = TsUnknownCallModelSuccessor(
    guard = guard,
    completion = TsUnknownCallModelCompletion.Exceptional {
        allocateRangeError() to TS_RANGE_ERROR_TYPE
    },
)

private fun TsState.byteExecution(
    vararg candidates: TsUnknownCallModelSuccessor,
): TsUnknownCallModelExecution? = with(ctx) {
    val successors = candidates.filterNot { it.guard == falseExpr }
    if (successors.isEmpty()) return null

    val domain = mkOr(successors.map { it.guard })
    TsUnknownCallModelExecution(successors, residualGuard = domain.takeUnless { it == trueExpr }?.let(::mkNot))
}
