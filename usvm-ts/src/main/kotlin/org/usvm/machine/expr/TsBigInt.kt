package org.usvm.machine.expr

import io.ksmt.expr.KBitVecCustomValue
import io.ksmt.expr.KFpRoundingMode.RoundTowardZero
import io.ksmt.sort.KBvSort
import io.ksmt.sort.KFp64Sort
import io.ksmt.utils.asExpr
import org.jacodb.ets.model.EtsBitAndExpr
import org.jacodb.ets.model.EtsBitOrExpr
import org.jacodb.ets.model.EtsBitXorExpr
import org.jacodb.ets.model.EtsBitwiseExpr
import org.jacodb.ets.model.EtsLeftShiftExpr
import org.jacodb.ets.model.EtsRightShiftExpr
import org.jacodb.ets.model.EtsUnsignedRightShiftExpr
import org.jacodb.ets.model.EtsValue
import org.usvm.UBoolExpr
import org.usvm.UExpr
import org.usvm.isTrue
import org.usvm.machine.TS_RANGE_ERROR_TYPE
import org.usvm.machine.TsContext
import org.usvm.machine.allocateRangeError
import org.usvm.machine.interpreter.TsStepScope
import org.usvm.machine.operator.TsBinaryOperator
import org.usvm.machine.state.TsMethodResult
import org.usvm.machine.throwTypeError
import java.math.BigInteger

/** A signed value with space for a uint64 read and the product of two binary64 significands. */
internal const val BIGINT_BITS = 128

private val signedLimit = BigInteger.ONE.shiftLeft(BIGINT_BITS - 1)
private val modulus = signedLimit.shiftLeft(1)

internal fun KBitVecCustomValue.signedBigIntValue(): BigInteger {
    require(sizeBits.toInt() == BIGINT_BITS)
    val unsigned = value.mod(modulus)
    return if (unsigned >= signedLimit) unsigned - modulus else unsigned
}

internal fun TsContext.bigIntLiteral(scope: TsStepScope, value: BigInteger): UExpr<KBvSort>? {
    if (value.bitLength() >= BIGINT_BITS) {
        scope.doWithState {
            terminateAsUnsupported(reason = "BigInt literal outside the signed $BIGINT_BITS-bit domain")
        }
        return null
    }

    return mkBv(value, bigIntSort)
}

private fun TsStepScope.failBigIntType(): Nothing? {
    doWithState { throwTypeError() }
    return null
}

private fun TsContext.checkedBigInt(
    scope: TsStepScope,
    result: UExpr<KBvSort>,
    fits: UBoolExpr,
): UExpr<KBvSort>? {
    if (fits.isTrue) return result

    scope.fork(fits, blockOnFalseState = {
        terminateAsUnsupported(reason = "BigInt result outside the signed $BIGINT_BITS-bit domain")
    }) ?: return null

    return result
}

/** All sums, differences and products fit exactly when the signed widths are doubled. */
private fun TsContext.narrowBigInt(scope: TsStepScope, wide: UExpr<KBvSort>): UExpr<KBvSort>? {
    val narrowed = mkBvExtractExpr(high = BIGINT_BITS - 1, low = 0, value = wide)
    val fits = mkEq(mkBvSignExtensionExpr(BIGINT_BITS, narrowed), wide)

    return checkedBigInt(scope, narrowed, fits)
}

internal fun TsExprResolver.resolveBigIntOperator(
    operator: TsBinaryOperator,
    lhs: UExpr<*>,
    rhs: UExpr<*>,
): UExpr<*>? = with(ctx) {
    if (lhs.sort != bigIntSort || rhs.sort != bigIntSort) {
        val bigIntFirst = lhs.sort == bigIntSort
        val bigInt = if (bigIntFirst) lhs else rhs
        val other = if (bigIntFirst) rhs else lhs
        return mixedBigIntOperation(operator, bigInt.asExpr(bigIntSort), other, bigIntFirst)
    }

    val left = lhs.asExpr(bigIntSort)
    val right = rhs.asExpr(bigIntSort)

    when (operator) {
        TsBinaryOperator.Eq, TsBinaryOperator.StrictEq -> mkEq(left, right)
        TsBinaryOperator.Neq, TsBinaryOperator.StrictNeq -> mkNot(mkEq(left, right))
        TsBinaryOperator.Lt -> mkBvSignedLessExpr(left, right)
        TsBinaryOperator.Gt -> mkBvSignedGreaterExpr(left, right)
        TsBinaryOperator.LtEq -> mkBvSignedLessOrEqualExpr(left, right)
        TsBinaryOperator.GtEq -> mkBvSignedGreaterOrEqualExpr(left, right)
        TsBinaryOperator.Div -> bigIntDivision(scope, left, right, remainder = false)
        TsBinaryOperator.Rem -> bigIntDivision(scope, left, right, remainder = true)
        else -> bigIntArithmetic(scope, operator, left, right)
    }
}

private fun TsExprResolver.mixedBigIntOperation(
    operator: TsBinaryOperator,
    integer: UExpr<KBvSort>,
    input: UExpr<*>,
    bigIntFirst: Boolean,
): UBoolExpr? = with(ctx) {
    if (operator == TsBinaryOperator.StrictEq) return falseExpr
    if (operator == TsBinaryOperator.StrictNeq) return trueExpr

    val other = input.extractSingleValueFromFakeObjectOrNull(scope) ?: input
    val nullish = other == mkTsNullValue() || other == mkUndefinedValue()
    val numeric = other.sort == fp64Sort || other.sort == boolSort || nullish
    if (!numeric) throw UnsupportedOperationException("Mixed BigInt operation $operator needs a primitive conversion")

    val arithmetic = operator == TsBinaryOperator.Add || operator is TsBinaryOperator.TsArithmeticOperator
    if (arithmetic) return scope.failBigIntType()
    if (nullish && operator == TsBinaryOperator.Eq) return falseExpr
    if (nullish && operator == TsBinaryOperator.Neq) return trueExpr

    val number = mkNumericExpr(other, scope)
    compareBigIntAndNumber(operator, integer, number, bigIntFirst)
}

/** Compare mathematical values without rounding a BigInt to binary64, even above 2^53. */
private fun TsContext.compareBigIntAndNumber(
    operator: TsBinaryOperator,
    integer: UExpr<KBvSort>,
    number: UExpr<KFp64Sort>,
    bigIntFirst: Boolean,
): UBoolExpr {
    val rounding = mkFpRoundingModeExpr(RoundTowardZero)
    val limit = signedLimit.toDouble()
    val inRange = mkAnd(mkFpLessOrEqualExpr(mkFp64(-limit), number), mkFpLessExpr(number, mkFp64(limit)))
    val safeNumber = mkIte(inRange, number, mkFp64(0.0))
    val truncated = mkFpRoundToIntegralExpr(rounding, safeNumber)
    val bits = mkFpToBvExpr(roundingMode = rounding, value = safeNumber, bvSize = BIGINT_BITS, isSigned = true)

    // Outside the domain, including NaN, classify the original number without using its truncated bits.
    val sameInteger = mkEq(integer, bits)
    val equal = mkAnd(inRange, sameInteger, mkFpEqualExpr(number, truncated))
    val smaller = mkOr(mkBvSignedLessExpr(integer, bits), mkAnd(sameInteger, mkFpLessExpr(truncated, number)))
    val larger = mkOr(mkBvSignedGreaterExpr(integer, bits), mkAnd(sameInteger, mkFpGreaterExpr(truncated, number)))
    val below = mkOr(mkFpGreaterOrEqualExpr(number, mkFp64(limit)), mkAnd(inRange, smaller))
    val above = mkOr(mkFpLessExpr(number, mkFp64(-limit)), mkAnd(inRange, larger))
    val less = if (bigIntFirst) below else above
    val greater = if (bigIntFirst) above else below

    return when (operator) {
        TsBinaryOperator.Eq -> equal
        TsBinaryOperator.Neq -> mkNot(equal)
        TsBinaryOperator.Lt -> less
        TsBinaryOperator.Gt -> greater
        TsBinaryOperator.LtEq -> mkOr(less, equal)
        TsBinaryOperator.GtEq -> mkOr(greater, equal)
        else -> throw UnsupportedOperationException("Mixed BigInt comparison $operator is not modeled")
    }
}

private fun TsStepScope.requireBigIntRange(valid: UBoolExpr): Unit? {
    if (valid.isTrue) return Unit

    return fork(valid, blockOnFalseState = {
        methodResult = TsMethodResult.TsException(allocateRangeError(), TS_RANGE_ERROR_TYPE)
    })
}

private fun TsContext.bigIntDivision(
    scope: TsStepScope,
    lhs: UExpr<KBvSort>,
    rhs: UExpr<KBvSort>,
    remainder: Boolean,
): UExpr<KBvSort>? {
    val nonzero = mkNot(mkEq(rhs, mkBv(0, bigIntSort)))
    scope.requireBigIntRange(nonzero) ?: return null
    if (remainder) return mkBvSignedRemExpr(lhs, rhs)

    // Truncation toward zero agrees with signed BV division except at MIN_VALUE / -1.
    val overflows = mkAnd(mkEq(lhs, mkBv(-signedLimit, bigIntSort)), mkEq(rhs, mkBv(-1, bigIntSort)))
    return checkedBigInt(scope, mkBvSignedDivExpr(lhs, rhs), mkNot(overflows))
}

private fun TsContext.bigIntArithmetic(
    scope: TsStepScope,
    operator: TsBinaryOperator,
    lhs: UExpr<KBvSort>,
    rhs: UExpr<KBvSort>,
): UExpr<KBvSort>? {
    val left = mkBvSignExtensionExpr(BIGINT_BITS, lhs)
    val right = mkBvSignExtensionExpr(BIGINT_BITS, rhs)
    val result = when (operator) {
        TsBinaryOperator.Add -> mkBvAddExpr(left, right)
        TsBinaryOperator.Sub -> mkBvSubExpr(left, right)
        TsBinaryOperator.Mul -> mkBvMulExpr(left, right)
        else -> throw UnsupportedOperationException("BigInt operation $operator is not modeled")
    }
    return narrowBigInt(scope, result)
}

internal fun TsExprResolver.resolveBigIntBits(
    expr: EtsBitwiseExpr,
    lhs: UExpr<*>,
    rhs: UExpr<*>,
): UExpr<KBvSort>? = with(ctx) {
    if (lhs.sort != bigIntSort || rhs.sort != bigIntSort) {
        val other = if (lhs.sort == bigIntSort) rhs else lhs
        if (other.sort == fp64Sort || other.sort == boolSort) return scope.failBigIntType()
        throw UnsupportedOperationException("Mixed BigInt bitwise operation is not modeled")
    }

    val left = lhs.asExpr(bigIntSort)
    val right = rhs.asExpr(bigIntSort)

    when (expr) {
        is EtsBitAndExpr -> mkBvAndExpr(left, right)
        is EtsBitOrExpr -> mkBvOrExpr(left, right)
        is EtsBitXorExpr -> mkBvXorExpr(left, right)
        is EtsUnsignedRightShiftExpr -> scope.failBigIntType()
        is EtsLeftShiftExpr -> bigIntShift(scope, left, right, shiftLeft = true)
        is EtsRightShiftExpr -> bigIntShift(scope, left, right, shiftLeft = false)
        else -> throw UnsupportedOperationException("BigInt bitwise operation is not modeled")
    }
}

private fun TsContext.bigIntShift(
    scope: TsStepScope,
    value: UExpr<KBvSort>,
    distance: UExpr<KBvSort>,
    shiftLeft: Boolean,
): UExpr<KBvSort>? {
    val negative = mkBvSignedLessExpr(distance, mkBv(0, bigIntSort))
    val towardLeft = if (shiftLeft) mkNot(negative) else negative
    // Shift counts are unsigned in SMT. This also handles abs(MIN_VALUE).
    val magnitude = mkIte(negative, mkBvNegationExpr(distance), distance)
    val width = mkBv(BIGINT_BITS, bigIntSort)
    // Saturating before the shift avoids converting huge constant counts to a host-language Int.
    val count = mkIte(mkBvUnsignedLessExpr(magnitude, width), magnitude, width)
    val left = mkBvShiftLeftExpr(value, count)
    val right = mkBvArithShiftRightExpr(value, count)
    val fits = mkOr(mkNot(towardLeft), mkEq(mkBvArithShiftRightExpr(left, count), value))

    return checkedBigInt(scope, mkIte(towardLeft, left, right), fits)
}

internal fun TsContext.negateBigInt(scope: TsStepScope, value: UExpr<*>): UExpr<KBvSort>? {
    val wide = mkBvSignExtensionExpr(BIGINT_BITS, value.asExpr(bigIntSort))
    return narrowBigInt(scope, mkBvNegationExpr(wide))
}

internal fun TsExprResolver.handleBigIntConverter(args: List<EtsValue>): UExpr<*>? = with(ctx) {
    if (args.isEmpty()) return scope.failBigIntType()
    val input = resolve(args.first()) ?: return null
    for (arg in args.drop(1)) {
        resolve(arg) ?: return null
    }

    val value = input.extractSingleValueFromFakeObjectOrNull(scope) ?: input
    when (value.sort) {
        bigIntSort -> value
        boolSort -> mkIte(value.asExpr(boolSort), mkBv(1, bigIntSort), mkBv(0, bigIntSort))
        fp64Sort -> numberToBigInt(scope, value.asExpr(fp64Sort))
        else -> {
            if (value == mkTsNullValue() || value == mkUndefinedValue()) return scope.failBigIntType()

            scope.doWithState { terminateAsUnsupported(reason = "BigInt conversion needs a modeled primitive") }
            null
        }
    }
}

private fun TsContext.numberToBigInt(scope: TsStepScope, value: UExpr<KFp64Sort>): UExpr<KBvSort>? {
    val rounding = mkFpRoundingModeExpr(RoundTowardZero)
    val truncated = mkFpRoundToIntegralExpr(rounding, value)
    val integral = mkAnd(mkNot(mkFpIsInfiniteExpr(value)), mkFpEqualExpr(value, truncated))
    scope.requireBigIntRange(integral) ?: return null

    // The powers of two bounding this half-open interval are both exactly representable in binary64.
    val limit = signedLimit.toDouble()
    val fits = mkAnd(mkFpLessOrEqualExpr(mkFp64(-limit), value), mkFpLessExpr(value, mkFp64(limit)))
    val safeNumber = mkIte(fits, value, mkFp64(0.0))
    val bits = mkFpToBvExpr(roundingMode = rounding, value = safeNumber, bvSize = BIGINT_BITS, isSigned = true)
    return checkedBigInt(scope, bits, fits)
}
