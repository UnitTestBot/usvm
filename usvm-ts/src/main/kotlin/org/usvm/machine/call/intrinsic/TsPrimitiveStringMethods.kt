package org.usvm.machine.call.intrinsic

import io.ksmt.expr.KFp64Value
import io.ksmt.expr.KFpRoundingMode.RoundTowardZero
import io.ksmt.sort.KFp64Sort
import io.ksmt.utils.asExpr
import io.ksmt.utils.cast
import org.jacodb.ets.model.EtsStringType
import org.usvm.UBoolExpr
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.api.evalTypeEquals
import org.usvm.machine.TsSizeSort
import org.usvm.machine.call.TsUnknownCall
import org.usvm.machine.call.TsUnknownCallFailureReason
import org.usvm.machine.call.TsUnknownCallModel
import org.usvm.machine.call.TsUnknownCallModelCompletion
import org.usvm.machine.call.TsUnknownCallModelExecution
import org.usvm.machine.call.TsUnknownCallModelSuccessor
import org.usvm.machine.call.TsUnknownCallTarget
import org.usvm.machine.expr.toEcmaScriptString
import org.usvm.machine.state.TsState
import org.usvm.util.allocateBoundedString
import org.usvm.util.mkStringBackingElementLValue
import org.usvm.util.stringCharacters
import org.usvm.util.stringLength

private const val DECIMAL_RADIX = 10
private const val HEXADECIMAL_RADIX = 16
private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L
private const val MAX_PADDING_LENGTH = 64

/**
 * Resolves the residual primitive call after ordinary project method dispatch.
 * Objects and boxed primitives need their own receiver contracts.
 */
internal object TsPrimitiveToStringModel : TsUnknownCallModel {
    override val id = "ts.primitive.toString"
    override val target = TsUnknownCallTarget(
        methodName = "toString",
        failureReason = TsUnknownCallFailureReason.PARTIAL_APPROXIMATION,
    )

    override fun apply(state: TsState, call: TsUnknownCall): TsUnknownCallModelExecution? = with(state.ctx) {
        val receiver = call.receiver?.resolved ?: return null
        val string = state.backedString(receiver)
        if (string != null) {
            val guard = state.primitiveStringGuard(string)
            return state.stringMethodExecution(normalString(guard) { string })
        }
        if (receiver.sort != fp64Sort) return null

        val radixArgument = call.arguments.firstOrNull()
        val radix = when (val argument = radixArgument?.resolved) {
            mkUndefinedValue() -> mkFp64(DECIMAL_RADIX.toDouble())
            null -> if (radixArgument == null) mkFp64(DECIMAL_RADIX.toDouble()) else return null
            else -> if (argument.sort == fp64Sort) {
                mkFpRoundToIntegralExpr(mkFpRoundingModeExpr(RoundTowardZero), argument.asExpr(fp64Sort))
            } else {
                return null
            }
        }
        val number = receiver.asExpr(fp64Sort)
        val decimal = mkFpEqualExpr(radix, mkFp64(DECIMAL_RADIX.toDouble()))
        val hexadecimal = mkFpEqualExpr(radix, mkFp64(HEXADECIMAL_RADIX.toDouble()))
        val supportedRadix = mkOr(decimal, hexadecimal)
        if (supportedRadix == falseExpr) return null

        val concreteNumber = (number as? KFp64Value)?.value
        val integer = state.isFormattableInteger(number)
        val successors = mutableListOf<TsUnknownCallModelSuccessor>()
        if (concreteNumber != null) {
            successors += normalString(decimal) {
                mkInitializedStringConstant(concreteNumber.toEcmaScriptString())
            }
        } else {
            successors += normalString(mkAnd(decimal, integer)) {
                formatSafeInteger(number, radix = DECIMAL_RADIX)
            }
        }
        successors += normalString(mkAnd(hexadecimal, integer)) {
            if (concreteNumber != null) {
                mkInitializedStringConstant(concreteNumber.toLong().toString(HEXADECIMAL_RADIX))
            } else {
                formatSafeInteger(number, radix = HEXADECIMAL_RADIX)
            }
        }

        val specialValues = listOf(
            mkFpIsNaNExpr(number) to "NaN",
            mkFpEqualExpr(number, mkFpInf(signBit = false, sort = fp64Sort)) to "Infinity",
            mkFpEqualExpr(number, mkFpInf(signBit = true, sort = fp64Sort)) to "-Infinity",
        )
        val specialRadix = if (concreteNumber != null) hexadecimal else supportedRadix
        for ((condition, text) in specialValues) {
            successors += normalString(mkAnd(specialRadix, condition)) {
                mkInitializedStringConstant(text)
            }
        }

        state.stringMethodExecution(*successors.toTypedArray())
    }
}

private fun TsState.isFormattableInteger(number: UExpr<KFp64Sort>): UBoolExpr = with(ctx) {
    val truncated = mkFpRoundToIntegralExpr(mkFpRoundingModeExpr(RoundTowardZero), number)
    val withinSafeInteger = mkFpLessOrEqualExpr(mkFpAbsExpr(number), mkFp64(MAX_SAFE_INTEGER.toDouble()))
    mkAnd(withinSafeInteger, mkFpEqualExpr(number, truncated))
}

/** Renders a safe integer through UTF-16 code units, with no floating point arithmetic on digits. */
private fun TsState.formatSafeInteger(number: UExpr<KFp64Sort>, radix: Int): UHeapRef = with(ctx) {
    val magnitude = mkFpToBvExpr(
        roundingMode = mkFpRoundingModeExpr(RoundTowardZero),
        value = mkFpAbsExpr(number),
        bvSize = bv64Sort.sizeBits.toInt(),
        isSigned = false,
    ).asExpr(bv64Sort)
    val negative = mkFpLessExpr(number, mkFp64(0.0))
    val signLength = mkIte(negative, mkBv(1), mkBv(0))
    val powers = generateSequence(1L) { power -> (power * radix).takeIf { it <= MAX_SAFE_INTEGER } }.toList()
    val base = mkBv(radix, bv64Sort)

    var digitCount: UExpr<TsSizeSort> = mkBv(1)
    val digits = powers.mapIndexed { index, power ->
        val quotient = if (index == 0) magnitude else mkBvUnsignedDivExpr(magnitude, mkBv(power, bv64Sort))
        if (index != 0) {
            val hasDigit = mkBvUnsignedGreaterOrEqualExpr(magnitude, mkBv(power, bv64Sort))
            digitCount = mkIte(hasDigit, mkBv(index + 1), digitCount)
        }
        val digit = mkBvUnsignedRemExpr(quotient, base)
        val code = mkBvExtractExpr(high = 15, low = 0, value = digit).asExpr(bv16Sort)
        val isDecimalDigit = mkBvUnsignedLessExpr(code, mkBv(DECIMAL_RADIX, bv16Sort))
        val offset = mkIte(
            isDecimalDigit,
            mkBv('0'.code, bv16Sort),
            mkBv('a'.code - DECIMAL_RADIX, bv16Sort),
        )
        mkBvAddExpr(code, offset)
    }
    val length = mkBvAddExpr(digitCount, signLength)
    val chars = List(powers.size + 1) { index ->
        val position = mkBv(index)
        val rank = mkBvSubExpr(mkBvSubExpr(length, position), mkBv(1))
        val digit = digits.foldIndexed(mkBv(0, bv16Sort).asExpr(bv16Sort)) { i, result, code ->
            mkIte(mkEq(rank, mkBv(i)), code, result)
        }
        if (index == 0) mkIte(negative, mkBv('-'.code, bv16Sort), digit) else digit
    }

    allocateBoundedString(length = length, codeUnits = chars)
}

/** UTF-16 padding over primitive inputs, with a bound on the materialized result. */
internal object TsStringPadStartModel : TsUnknownCallModel {
    override val id = "ts.string.padStart"
    override val target = TsUnknownCallTarget(
        methodName = "padStart",
        enclosingClassName = "String",
        failureReason = TsUnknownCallFailureReason.PARTIAL_APPROXIMATION,
    )

    override fun apply(state: TsState, call: TsUnknownCall): TsUnknownCallModelExecution? = with(state.ctx) {
        val string = state.backedString(call.receiver?.resolved) ?: return null
        val stringGuard = state.primitiveStringGuard(string)
        val targetArgument = call.arguments.firstOrNull()
        val target = state.numericPadTarget(targetArgument?.resolved, missing = targetArgument == null) ?: return null
        val length = state.stringLength(string)
        val numericLength = mkBvToFpExpr(
            sort = fp64Sort,
            roundingMode = fpRoundingModeSortDefaultValue(),
            value = length.cast(),
            signed = false,
        )
        val unchanged = mkOr(mkFpIsNaNExpr(target), mkFpLessOrEqualExpr(target, numericLength))
        val outputDoesNotNeedFill = normalString(mkAnd(stringGuard, unchanged)) { string }

        val fillArgument = call.arguments.getOrNull(1)
        val defaultFill = fillArgument == null || fillArgument.resolved == mkUndefinedValue()
        val filler = state.backedString(fillArgument?.resolved)
        if (!defaultFill && filler == null) return state.stringMethodExecution(outputDoesNotNeedFill)

        val fillerGuard = filler?.let { state.primitiveStringGuard(it) } ?: trueExpr
        val fillerLength = filler?.let { state.stringLength(it) } ?: mkBv(1)
        val emptyFill = mkEq(fillerLength, mkBv(0))
        val requiresPadding = mkAnd(stringGuard, mkNot(unchanged), fillerGuard)
        val emptyFillResult = normalString(mkAnd(requiresPadding, emptyFill)) { string }

        val concreteTarget = (target as? KFp64Value)?.value
        val capacity = when {
            concreteTarget == null -> MAX_PADDING_LENGTH
            concreteTarget <= 0.0 -> 0
            else -> minOf(concreteTarget, MAX_PADDING_LENGTH.toDouble()).toInt()
        }
        val withinBound = mkFpLessOrEqualExpr(target, mkFp64(capacity.toDouble()))
        val canMaterialize = mkAnd(requiresPadding, mkNot(emptyFill), withinBound)
        val padded = normalString(canMaterialize) {
            val paddedLength = ctx.mkFpToBvExpr(
                roundingMode = ctx.mkFpRoundingModeExpr(RoundTowardZero),
                value = target,
                bvSize = ctx.bv32Sort.sizeBits.toInt(),
                isSigned = false,
            ).asExpr(ctx.bv32Sort)
            materializePadding(string, length, filler, fillerLength, paddedLength, capacity)
        }

        state.stringMethodExecution(outputDoesNotNeedFill, emptyFillResult, padded)
    }
}

private fun TsState.numericPadTarget(target: UExpr<*>?, missing: Boolean): UExpr<KFp64Sort>? = with(ctx) {
    when {
        missing || target == mkUndefinedValue() || target == mkTsNullValue() -> mkFp64(0.0)
        target?.sort == fp64Sort -> mkFpRoundToIntegralExpr(
            roundingMode = mkFpRoundingModeExpr(RoundTowardZero),
            value = target.asExpr(fp64Sort),
        )
        target?.sort == boolSort -> mkIte(target.asExpr(boolSort), mkFp64(1.0), mkFp64(0.0))
        else -> null
    }
}

private fun TsState.materializePadding(
    string: UHeapRef,
    length: UExpr<TsSizeSort>,
    filler: UHeapRef?,
    fillerLength: UExpr<TsSizeSort>,
    paddedLength: UExpr<TsSizeSort>,
    capacity: Int,
): UHeapRef = with(ctx) {
    val prefixLength = mkBvSubExpr(paddedLength, length)
    val stringBacking = stringCharacters(string)
    val fillerBacking = filler?.let(::stringCharacters)
    val chars = List(capacity) { index ->
        val position = mkBv(index)
        val belongsToPrefix = mkBvUnsignedLessExpr(position, prefixLength)
        val prefixCharacter = if (fillerBacking == null) {
            mkBv(' '.code, bv16Sort)
        } else {
            val repeatingPosition = mkBvUnsignedRemExpr(position, fillerLength)
            memory.read(mkStringBackingElementLValue(fillerBacking, repeatingPosition))
        }
        val originalPosition = mkBvSubExpr(position, prefixLength)
        val originalCharacter = memory.read(mkStringBackingElementLValue(stringBacking, originalPosition))
        mkIte(belongsToPrefix, prefixCharacter, originalCharacter)
    }

    allocateBoundedString(length = paddedLength, codeUnits = chars)
}

private fun TsState.backedString(value: UExpr<*>?): UHeapRef? = with(ctx) {
    if (value?.sort != addressSort) return null

    val reference = value.asExpr(addressSort)
    val directStringBacking = reference in boundedStringBackingRefs && !reference.hasFakeValueBranch()
    reference.takeIf { directStringBacking }
}

private fun TsState.primitiveStringGuard(string: UHeapRef): UBoolExpr =
    memory.types.evalTypeEquals(string, EtsStringType)

private fun normalString(
    guard: UBoolExpr,
    result: TsState.() -> UHeapRef,
): TsUnknownCallModelSuccessor = TsUnknownCallModelSuccessor(
    guard = guard,
    completion = TsUnknownCallModelCompletion.Normal(result),
)

private fun TsState.stringMethodExecution(
    vararg candidates: TsUnknownCallModelSuccessor,
): TsUnknownCallModelExecution? = with(ctx) {
    val successors = candidates.filterNot { it.guard == falseExpr }
    if (successors.isEmpty()) return null

    val domain = mkOr(successors.map { it.guard })
    TsUnknownCallModelExecution(successors, residualGuard = domain.takeUnless { it == trueExpr }?.let(::mkNot))
}
