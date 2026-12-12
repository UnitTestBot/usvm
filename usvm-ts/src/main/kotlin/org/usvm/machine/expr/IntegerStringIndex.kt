package org.usvm.machine.expr

import io.ksmt.expr.KBvToFpExpr
import io.ksmt.expr.KFp64Value
import io.ksmt.expr.KFpAddExpr
import io.ksmt.expr.KFpDivExpr
import io.ksmt.expr.KFpMulExpr
import io.ksmt.expr.KFpNegationExpr
import io.ksmt.expr.KFpRemExpr
import io.ksmt.expr.KFpRoundToIntegralExpr
import io.ksmt.expr.KFpRoundingMode
import io.ksmt.expr.KFpSubExpr
import io.ksmt.expr.KIteExpr
import io.ksmt.sort.KFp64Sort
import io.ksmt.utils.asExpr
import org.usvm.UExpr
import org.usvm.machine.TsContext
import org.usvm.machine.TsSizeSort
import org.usvm.machine.operator.TsBinaryOperator
import kotlin.math.abs

private const val MAX_INDEX_NODES = 64

/**
 * Recover an exact signed index without a floating point round trip. Each intermediate must be
 * integral and fit the signed backing index. Both zero signs name the same string property.
 * The caller still checks the actual string length and keeps the undefined alternative.
 */
internal fun TsContext.integerStringIndex(number: UExpr<KFp64Sort>): UExpr<TsSizeSort>? {
    if (number is KFp64Value) return null

    return IndexDecoder(this).decode(number)?.bits
}

/**
 * Signed order is exact for two finite binary64 integers in the Int range, including Int.MIN_VALUE.
 * The decoder checks each arithmetic intermediate before narrowing. In particular it refuses to
 * negate a possible Int.MIN_VALUE. Relational comparisons regard both signs of zero as equal.
 */
internal fun TsContext.exactIntegerOperands(
    lhs: UExpr<KFp64Sort>,
    rhs: UExpr<KFp64Sort>,
): Pair<UExpr<TsSizeSort>, UExpr<TsSizeSort>>? {
    // Leave constant folding to KSMT. Raw divisions need the separate ratio proof below.
    if (lhs is KFp64Value && rhs is KFp64Value) return null
    if (lhs is KFpDivExpr || rhs is KFpDivExpr) return null

    val decoder = IndexDecoder(this, allowNegation = true, shiftPowerOfTwoDivisors = true)
    val left = decoder.decode(lhs) ?: return null
    val right = decoder.decode(rhs) ?: return null

    return left.bits to right.bits
}

/**
 * Return signed products for comparing a/d and b/e, with integral numerators and positive
 * constant divisors. The decoded bounds must prove that a*e and b*d each fit in signed 32 bits.
 *
 * Nonzero quotients are normal binary64 numbers. Distinct exact quotients differ by at least
 * 1/(d*e). With round-to-nearest-even their combined absolute error is at most
 * (|a*e| + |b*d|) * 2^-53 / (d*e), strictly below that gap. Equal quotients round identically
 * and both signs of zero compare equal. Compare the products directly, as their difference
 * could overflow even when neither product does.
 */
internal fun TsContext.exactRatioProducts(
    lhs: UExpr<KFp64Sort>,
    rhs: UExpr<KFp64Sort>,
): Pair<UExpr<TsSizeSort>, UExpr<TsSizeSort>>? {
    if (lhs !is KFpDivExpr || rhs !is KFpDivExpr) return null

    val nearest = mkFpRoundingModeExpr(KFpRoundingMode.RoundNearestTiesToEven)
    if (lhs.roundingMode != nearest || rhs.roundingMode != nearest) return null

    // KSMT can normalize subtraction in a numerator to addition with a negated operand.
    val decoder = IndexDecoder(this, allowNegation = true)
    val leftDivisor = decoder.positiveDivisor(lhs.arg1) ?: return null
    val rightDivisor = decoder.positiveDivisor(rhs.arg1) ?: return null
    val left = decoder.decode(lhs.arg0) ?: return null
    val right = decoder.decode(rhs.arg0) ?: return null

    // Magnitudes are at most 2^31, so the bound calculation itself fits in Long.
    val leftBound = left.magnitude * rightDivisor
    val rightBound = right.magnitude * leftDivisor
    if (leftBound > Int.MAX_VALUE || rightBound > Int.MAX_VALUE) return null

    val leftProduct = mkBvMulExpr(left.bits, mkBv(rightDivisor))
    val rightProduct = mkBvMulExpr(right.bits, mkBv(leftDivisor))
    return leftProduct to rightProduct
}

private data class IntegerKey(val bits: UExpr<TsSizeSort>, val magnitude: Long)

private class IndexDecoder(
    private val ctx: TsContext,
    private val allowNegation: Boolean = false,
    private val shiftPowerOfTwoDivisors: Boolean = false,
) {
    private var remaining = MAX_INDEX_NODES

    fun decode(value: UExpr<KFp64Sort>): IntegerKey? {
        // Count visits, including shared subtrees, to bound both recursion and work.
        if (remaining-- <= 0) return null

        return when (value) {
            is KFp64Value -> integerLiteral(value)
            is KBvToFpExpr -> fromBits(value)
            is KFpNegationExpr -> negation(value)
            is KFpAddExpr -> arithmetic(value.arg0, value.arg1, Operation.ADD)
            is KFpSubExpr -> arithmetic(value.arg0, value.arg1, Operation.SUBTRACT)
            is KFpMulExpr -> arithmetic(value.arg0, value.arg1, Operation.MULTIPLY)
            is KFpRoundToIntegralExpr -> floorDivision(value)
            is KIteExpr -> remainder(value)
            else -> null
        }
    }

    private fun negation(value: KFpNegationExpr<KFp64Sort>): IntegerKey? {
        if (!allowNegation) return null

        val operand = decode(value.value) ?: return null
        if (operand.magnitude > Int.MAX_VALUE) return null

        return IntegerKey(ctx.mkBvNegationExpr(operand.bits), operand.magnitude)
    }

    private fun integerLiteral(value: KFp64Value): IntegerKey? {
        val n = value.value.toInt()
        if (value.value != n.toDouble()) return null

        return IntegerKey(ctx.mkBv(n), abs(n.toLong()))
    }

    private fun fromBits(value: KBvToFpExpr<KFp64Sort>): IntegerKey? = with(ctx) {
        val width = value.value.sort.sizeBits.toInt()
        val magnitudeBits = if (value.signed) width - 1 else width
        if (width < 2 || magnitudeBits >= Int.SIZE_BITS) return null

        val bits = mkEcmaScriptToUint32(value).asExpr(bv32Sort)
        val magnitude = (1L shl magnitudeBits) - if (value.signed) 0L else 1L
        IntegerKey(bits, magnitude)
    }

    private enum class Operation { ADD, SUBTRACT, MULTIPLY }

    private fun arithmetic(
        lhs: UExpr<KFp64Sort>,
        rhs: UExpr<KFp64Sort>,
        operation: Operation,
    ): IntegerKey? = with(ctx) {
        val left = decode(lhs) ?: return null
        val right = decode(rhs) ?: return null
        val magnitude = when (operation) {
            Operation.MULTIPLY -> left.magnitude * right.magnitude
            else -> left.magnitude + right.magnitude
        }
        if (magnitude > Int.MAX_VALUE) return null

        val bits = when (operation) {
            Operation.ADD -> mkBvAddExpr(left.bits, right.bits)
            Operation.SUBTRACT -> mkBvSubExpr(left.bits, right.bits)
            Operation.MULTIPLY -> mkBvMulExpr(left.bits, right.bits)
        }
        IntegerKey(bits, magnitude)
    }

    private fun floorDivision(round: KFpRoundToIntegralExpr<KFp64Sort>): IntegerKey? = with(ctx) {
        val down = mkFpRoundingModeExpr(KFpRoundingMode.RoundTowardNegative)
        if (round.roundingMode != down) return null

        val division = round.value as? KFpDivExpr ?: return null
        val d = positiveDivisor(division.arg1) ?: return null
        val input = decode(division.arg0) ?: return null

        // A non-integral quotient is at least 1/d from an integer. With a signed 32-bit
        // numerator the binary64 rounding error is less than 2^-20/d. Exact quotients fit.
        val magnitude = (input.magnitude + d - 1) / d
        val powerOfTwo = d.countOneBits() == 1
        if (shiftPowerOfTwoDivisors && powerOfTwo) {
            // An arithmetic shift rounds toward negative infinity, including for negative dividends.
            val shift = mkBv(d.countTrailingZeroBits())
            return IntegerKey(mkBvArithShiftRightExpr(input.bits, shift), magnitude)
        }

        val divisor = mkBv(d)
        val truncated = mkBvSignedDivExpr(input.bits, divisor)
        val remainder = mkBvSignedRemExpr(input.bits, divisor)
        val negativeFraction = mkBvSignedLessExpr(remainder, mkBv(0))
        val quotient = mkIte(negativeFraction, mkBvSubExpr(truncated, mkBv(1)), truncated)

        IntegerKey(quotient, magnitude)
    }

    private fun remainder(conditional: KIteExpr<KFp64Sort>): IntegerKey? = with(ctx) {
        val ieee = conditional.falseBranch as? KFpRemExpr ?: return null
        val d = positiveDivisor(ieee.arg1) ?: return null

        // Only recognize the complete JS correction. A bare IEEE remainder can differ in sign.
        val corrected = with(TsBinaryOperator.Rem) { ctx.apply(ieee.arg0, ieee.arg1) }
        if (conditional != corrected) return null

        val input = decode(ieee.arg0) ?: return null
        IntegerKey(mkBvSignedRemExpr(input.bits, mkBv(d)), magnitude = d - 1L)
    }

    fun positiveDivisor(value: UExpr<KFp64Sort>): Int? {
        val constant = (value as? KFp64Value)?.value ?: return null
        val integer = constant.toInt()
        return integer.takeIf { it > 0 && it.toDouble() == constant }
    }
}
