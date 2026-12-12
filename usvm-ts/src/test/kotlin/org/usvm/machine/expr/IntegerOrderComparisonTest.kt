package org.usvm.machine.expr

import io.ksmt.expr.KFpRoundingMode
import io.ksmt.sort.KFp64Sort
import io.ksmt.utils.asExpr
import io.ksmt.utils.cast
import org.jacodb.ets.model.EtsScene
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.usvm.UBoolExpr
import org.usvm.UExpr
import org.usvm.UMachineOptions
import org.usvm.machine.TsComponents
import org.usvm.machine.TsContext
import org.usvm.machine.operator.TsBinaryOperator.Relational.Comparison
import org.usvm.machine.operator.numericComparison
import org.usvm.machine.types.TsTypeSystem
import org.usvm.util.EtsHierarchy
import kotlin.math.floor
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

class IntegerOrderComparisonTest {
    private val scene = EtsScene(projectFiles = emptyList())
    private val types = TsTypeSystem(scene, typeOperationsTimeout = 1.seconds, hierarchy = EtsHierarchy(scene))
    private val components = TsComponents(types, options = UMachineOptions(useSolverForForks = false))
    private val ctx = TsContext(scene = scene, components = components)
    private val mode = ctx.fpRoundingModeSortDefaultValue()
    private val down = ctx.mkFpRoundingModeExpr(KFpRoundingMode.RoundTowardNegative)

    @AfterEach
    fun close() {
        components.close()
        ctx.close()
    }

    @Test
    fun `eight nested base four steps and the final loop guard stay in signed bit vectors`() = with(ctx) {
        val width = 18
        val bits = mkConst("code", mkBvSort(width.toUInt()))
        var code = mkBvToFpExpr(fp64Sort, mode, bits.cast(), signed = true)
        var expected = mkBvSignExtensionExpr(Int.SIZE_BITS - width, bits).asExpr(bv32Sort)

        val firstGuard = numericComparison(code, mkFp64(0.0), Comparison.GT)

        assertEquals(mkBvSignedGreaterExpr(expected, mkBv(0)), firstGuard)
        for (step in 1..8) {
            val previous = mkFpSubExpr(mode, code, mkFp64(1.0))
            code = mkFpRoundToIntegralExpr(down, mkFpDivExpr(mode, previous, mkFp64(4.0)))

            val guard = numericComparison(code, mkFp64(0.0), Comparison.GT)

            expected = mkBvArithShiftRightExpr(mkBvSubExpr(expected, mkBv(1)), mkBv(2))
            assertEquals(mkBvSignedGreaterExpr(expected, mkBv(0)), guard, "guard $step")
        }
    }

    @Test
    fun `positive test stops at the exact iteration on both sides of each length boundary`() = with(ctx) {
        var last = 0
        for (length in 1..8) {
            val first = last + 1
            last = first * 4

            val firstGuards = loopGuards(first, length)
            val lastGuards = loopGuards(last, length)

            val expected = List<UBoolExpr>(length) { trueExpr } + falseExpr
            assertEquals(expected, firstGuards, "code $first")
            assertEquals(expected, lastGuards, "code $last")
        }
    }

    @Test
    fun `normalized differences and two independent decoded operands keep all four orderings`() = with(ctx) {
        val x = mkConst("x", bv16Sort)
        val y = mkConst("y", bv16Sort)
        val a = mkBvToFpExpr(fp64Sort, mode, x.cast(), signed = true)
        val b = mkBvToFpExpr(fp64Sort, mode, y.cast(), signed = true)
        val lhs = mkFpSubExpr(mode, a, b)
        val rhs = mkFpRoundToIntegralExpr(down, mkFpDivExpr(mode, b, mkFp64(8.0)))

        val comparisons = compareAll(lhs, rhs)

        val x32 = mkBvSignExtensionExpr(Int.SIZE_BITS - Short.SIZE_BITS, x).asExpr(bv32Sort)
        val y32 = mkBvSignExtensionExpr(Int.SIZE_BITS - Short.SIZE_BITS, y).asExpr(bv32Sort)
        val left = mkBvSubExpr(x32, y32)
        val right = mkBvArithShiftRightExpr(y32, mkBv(3))
        assertEquals(mkBvSignedLessExpr(left, right), comparisons[Comparison.LT])
        assertEquals(mkBvSignedGreaterExpr(left, right), comparisons[Comparison.GT])
        assertEquals(mkBvSignedLessOrEqualExpr(left, right), comparisons[Comparison.LTE])
        assertEquals(mkBvSignedGreaterOrEqualExpr(left, right), comparisons[Comparison.GTE])
    }

    @Test
    fun `power of two and ordinary floor agree with binary64 for negative and positive values`() = with(ctx) {
        for (n in -128..127) {
            val value = mkBvToFpExprNoSimplify(fp64Sort, mode, mkBv(n, bv8Sort), signed = true)
            val previous = mkFpSubExprNoSimplify(mode, value, mkFp64(1.0))
            val lhs = quotient(previous, divisor = 4.0)
            val rhs = quotient(value, divisor = 5.0)

            val comparisons = compareAll(lhs, rhs)

            val left = floor((n - 1) / 4.0)
            val right = floor(n / 5.0)
            assertEquals(mkBool(left < right), comparisons[Comparison.LT], "n=$n")
            assertEquals(mkBool(left > right), comparisons[Comparison.GT], "n=$n")
            assertEquals(mkBool(left <= right), comparisons[Comparison.LTE], "n=$n")
            assertEquals(mkBool(left >= right), comparisons[Comparison.GTE], "n=$n")
        }
    }

    @Test
    fun `signed minimum is valid for ordering and floor but its negation can overflow`() = with(ctx) {
        val bits = mkConst("n", bv32Sort)
        val signed = mkBvToFpExpr(fp64Sort, mode, bits.cast(), signed = true)
        val minimum = mkFp64(Int.MIN_VALUE.toDouble())
        val negative = mkFpNegationExpr(signed)
        val zero = mkFp64(0.0)

        val atLeast = numericComparison(signed, minimum, Comparison.GTE)
        val shifted = numericComparison(quotient(signed, divisor = 2.0), zero, Comparison.LT)

        assertEquals(mkBvSignedGreaterOrEqualExpr(bits, mkBv(Int.MIN_VALUE)), atLeast)
        assertEquals(mkBvSignedLessExpr(mkBvArithShiftRightExpr(bits, mkBv(1)), mkBv(0)), shifted)
        assertFloatingPoint(negative, zero)
        assertFloatingPoint(quotient(negative, divisor = 4.0), zero)
        assertFloatingPoint(mkFpSubExpr(mode, signed, mkFp64(1.0)), zero)
    }

    @Test
    fun `both zero signs preserve strict and inclusive order`() = with(ctx) {
        val value = mkBvToFpExprNoSimplify(fp64Sort, mode, mkBv(0, bv8Sort), signed = true)
        val negativeZero = mkFp64(-0.0)

        val direct = compareAll(value, negativeZero)
        val reversed = compareAll(negativeZero, value)

        assertEquals(direct, reversed)
        assertEquals(falseExpr, direct[Comparison.LT])
        assertEquals(falseExpr, direct[Comparison.GT])
        assertEquals(trueExpr, direct[Comparison.LTE])
        assertEquals(trueExpr, direct[Comparison.GTE])
    }

    @Test
    fun `unsupported operands and bounded traversal exhaustion retain floating point comparisons`() = with(ctx) {
        val bits = mkConst("bits", bv32Sort)
        val unsigned = mkBvToFpExpr(fp64Sort, mode, bits.cast(), signed = false)
        val value = mkBvToFpExpr(fp64Sort, mode, mkConst("small", bv8Sort).cast(), signed = true)
        var deep = value
        repeat(32) {
            deep = quotient(mkFpSubExpr(mode, deep, mkFp64(1.0)), divisor = 4.0)
        }
        val unsupported = listOf(
            deep,
            unsigned,
            mkConst("unknown", fp64Sort),
            mkFp64(Double.NaN),
            mkFp64(Double.NEGATIVE_INFINITY),
            mkFp64(1.5),
            mkFpDivExpr(mode, value, mkFp64(4.0)),
            mkFpMulExpr(mode, value, mkFp64(Int.MAX_VALUE.toDouble())),
            quotient(value, divisor = -2.0),
            quotient(value, divisor = 0.0),
            quotient(value, divisor = 0.5),
        )

        for (other in unsupported) {
            assertFloatingPoint(value, other)
            assertFloatingPoint(other, value)
        }
    }

    private fun loopGuards(value: Int, length: Int): List<UBoolExpr> = with(ctx) {
        val bits = mkBv(value, mkBvSort(18u))
        var code: UExpr<KFp64Sort> = mkBvToFpExprNoSimplify(fp64Sort, mode, bits, signed = true)
        val guards = mutableListOf(numericComparison(code, mkFp64(0.0), Comparison.GT))
        repeat(length) {
            val previous = mkFpSubExprNoSimplify(mode, code, mkFp64(1.0))
            code = quotient(previous, divisor = 4.0)
            guards += numericComparison(code, mkFp64(0.0), Comparison.GT)
        }
        guards
    }

    private fun quotient(value: UExpr<KFp64Sort>, divisor: Double): UExpr<KFp64Sort> = with(ctx) {
        mkFpRoundToIntegralExprNoSimplify(down, mkFpDivExprNoSimplify(mode, value, mkFp64(divisor)))
    }

    private fun compareAll(lhs: UExpr<KFp64Sort>, rhs: UExpr<KFp64Sort>) =
        Comparison.entries.associateWith { ctx.numericComparison(lhs, rhs, it) }

    private fun assertFloatingPoint(lhs: UExpr<KFp64Sort>, rhs: UExpr<KFp64Sort>) = with(ctx) {
        val comparisons = compareAll(lhs, rhs)

        assertNull(exactIntegerOperands(lhs, rhs))
        assertEquals(mkFpLessExpr(lhs, rhs), comparisons[Comparison.LT])
        assertEquals(mkFpGreaterExpr(lhs, rhs), comparisons[Comparison.GT])
        assertEquals(mkFpLessOrEqualExpr(lhs, rhs), comparisons[Comparison.LTE])
        assertEquals(mkFpGreaterOrEqualExpr(lhs, rhs), comparisons[Comparison.GTE])
    }
}
