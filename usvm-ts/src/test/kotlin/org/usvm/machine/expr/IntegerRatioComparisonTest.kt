package org.usvm.machine.expr

import io.ksmt.expr.KFpRoundingMode
import io.ksmt.sort.KFp64Sort
import io.ksmt.utils.asExpr
import io.ksmt.utils.cast
import org.jacodb.ets.model.EtsScene
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.usvm.UExpr
import org.usvm.UMachineOptions
import org.usvm.machine.TsComponents
import org.usvm.machine.TsContext
import org.usvm.machine.operator.TsBinaryOperator.Relational.Comparison
import org.usvm.machine.operator.numericComparison
import org.usvm.machine.types.TsTypeSystem
import org.usvm.util.EtsHierarchy
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

class IntegerRatioComparisonTest {
    private val scene = EtsScene(projectFiles = emptyList())
    private val types = TsTypeSystem(scene, typeOperationsTimeout = 1.seconds, hierarchy = EtsHierarchy(scene))
    private val components = TsComponents(types, options = UMachineOptions(useSolverForForks = false))
    private val ctx = TsContext(scene = scene, components = components)

    @AfterEach
    fun close() {
        components.close()
        ctx.close()
    }

    @Test
    fun `symbolic differences compare signed cross products without floating point division`() = with(ctx) {
        val mode = fpRoundingModeSortDefaultValue()
        val a = mkConst("a", bv16Sort)
        val b = mkConst("b", bv16Sort)
        val base = mkConst("base", bv8Sort)
        val origin = mkBvToFpExpr(fp64Sort, mode, base.cast(), signed = true)
        val x = mkFpSubExpr(mode, mkBvToFpExpr(fp64Sort, mode, a.cast(), signed = true), origin)
        val y = mkFpSubExpr(mode, mkBvToFpExpr(fp64Sort, mode, b.cast(), signed = true), origin)
        val lhs = mkFpDivExpr(mode, x, mkFp64(23.0))
        val rhs = mkFpDivExpr(mode, y, mkFp64(37.0))

        val comparisons = compareAll(lhs, rhs)

        val base32 = mkBvSignExtensionExpr(Int.SIZE_BITS - Byte.SIZE_BITS, base).asExpr(bv32Sort)
        val a32 = mkBvSignExtensionExpr(Int.SIZE_BITS - Short.SIZE_BITS, a).asExpr(bv32Sort)
        val b32 = mkBvSignExtensionExpr(Int.SIZE_BITS - Short.SIZE_BITS, b).asExpr(bv32Sort)
        val left = mkBvMulExpr(mkBvSubExpr(a32, base32), mkBv(37))
        val right = mkBvMulExpr(mkBvSubExpr(b32, base32), mkBv(23))
        assertEquals(mkBvSignedLessExpr(left, right), comparisons[Comparison.LT])
        assertEquals(mkBvSignedGreaterExpr(left, right), comparisons[Comparison.GT])
        assertEquals(mkBvSignedLessOrEqualExpr(left, right), comparisons[Comparison.LTE])
        assertEquals(mkBvSignedGreaterOrEqualExpr(left, right), comparisons[Comparison.GTE])
    }

    @Test
    fun `all orderings agree with binary64 over small signed domains and nontrivial ties`() = with(ctx) {
        val divisors = listOf(1 to 1, 2 to 3, 7 to 5, 113 to 79)
        val numerators = (-8..7).flatMap { a -> (-8..7).map { b -> a to b } }
        val mode = fpRoundingModeSortDefaultValue()

        for ((d, e) in divisors) {
            for ((a, b) in numerators) {
                val x = mkBvToFpExprNoSimplify(fp64Sort, mode, mkBv(a, bv8Sort), signed = true)
                val y = mkBvToFpExprNoSimplify(fp64Sort, mode, mkBv(b, bv8Sort), signed = true)
                val lhs = mkFpDivExprNoSimplify(mode, x, mkFp64(d.toDouble()))
                val rhs = mkFpDivExprNoSimplify(mode, y, mkFp64(e.toDouble()))

                val comparisons = compareAll(lhs, rhs)

                val left = a.toDouble() / d
                val right = b.toDouble() / e
                val label = "$a/$d and $b/$e"
                assertEquals(mkBool(left < right), comparisons[Comparison.LT], label)
                assertEquals(mkBool(left > right), comparisons[Comparison.GT], label)
                assertEquals(mkBool(left <= right), comparisons[Comparison.LTE], label)
                assertEquals(mkBool(left >= right), comparisons[Comparison.GTE], label)
            }
        }
    }

    @Test
    fun `individual signed products may fit even when their difference does not`() = with(ctx) {
        val maximum = Int.MAX_VALUE.toDouble()
        val positive = ratio(numerator = 1.0, divisor = maximum)
        val negative = ratio(numerator = -1.0, divisor = maximum)
        val zero = ratio(numerator = 0.0, divisor = 7.0)
        val negativeZero = ratio(numerator = -0.0, divisor = 3.0)

        val large = numericComparison(positive, negative, Comparison.GT)
        val strict = numericComparison(negativeZero, zero, Comparison.LT)
        val inclusive = numericComparison(negativeZero, zero, Comparison.GTE)

        assertNotNull(exactRatioProducts(positive, negative))
        assertEquals(trueExpr, large)
        assertEquals(falseExpr, strict)
        assertEquals(trueExpr, inclusive)
    }

    @Test
    fun `divisions that round distinct fractions to the same number use floating point`() {
        val n = Int.MAX_VALUE.toDouble()
        val lhs = ratio(numerator = n - 1, divisor = n)
        val rhs = ratio(numerator = n - 2, divisor = n - 1)

        val comparisons = compareAll(lhs, rhs)

        // (n - 1)^2 and n*(n - 2) differ by one.
        assertEquals((n - 1) / n, (n - 2) / (n - 1))
        assertNull(ctx.exactRatioProducts(lhs, rhs))
        assertEquals(ctx.mkFpGreaterExpr(lhs, rhs), comparisons[Comparison.GT])
    }

    @Test
    fun `unproven inputs rounding modes and either overflowing product retain the original formula`() = with(ctx) {
        val mode = fpRoundingModeSortDefaultValue()
        val down = mkFpRoundingModeExpr(KFpRoundingMode.RoundTowardNegative)
        val variable = mkConst("x", fp64Sort)
        val signed = mkBvToFpExpr(fp64Sort, mode, mkConst("wide", bv32Sort).cast(), signed = true)
        val valid = ratio(numerator = 1.0, divisor = 2.0)
        val invalid = listOf(
            variable,
            mkFpDivExprNoSimplify(mode, variable, mkFp64(3.0)),
            mkFpDivExprNoSimplify(mode, signed, mkFp64(3.0)),
            mkFpDivExprNoSimplify(mode, mkFpNegationExpr(signed), mkFp64(3.0)),
            mkFpDivExprNoSimplify(mode, mkFp64(3.0), variable),
            mkFpDivExprNoSimplify(down, mkFp64(3.0), mkFp64(5.0)),
            ratio(numerator = 1.5, divisor = 2.0),
            ratio(numerator = 1_073_741_824.0, divisor = 3.0),
            ratio(numerator = Double.NaN, divisor = 3.0),
            ratio(numerator = Double.POSITIVE_INFINITY, divisor = 3.0),
        )
        val divisors = listOf(0.0, -0.0, -1.0, 0.5, 2_147_483_648.0, Double.NaN, Double.POSITIVE_INFINITY)
        val unsupported = invalid + divisors.map { ratio(numerator = 1.0, divisor = it) }

        for (other in unsupported) {
            assertFloatingPoint(valid, other)
            assertFloatingPoint(other, valid)
        }
    }

    private fun ratio(numerator: Double, divisor: Double): UExpr<KFp64Sort> = with(ctx) {
        mkFpDivExprNoSimplify(fpRoundingModeSortDefaultValue(), mkFp64(numerator), mkFp64(divisor))
    }

    private fun compareAll(lhs: UExpr<KFp64Sort>, rhs: UExpr<KFp64Sort>) =
        Comparison.entries.associateWith { ctx.numericComparison(lhs, rhs, it) }

    private fun assertFloatingPoint(lhs: UExpr<KFp64Sort>, rhs: UExpr<KFp64Sort>) = with(ctx) {
        val comparisons = compareAll(lhs, rhs)

        assertNull(exactRatioProducts(lhs, rhs))
        assertEquals(mkFpLessExpr(lhs, rhs), comparisons[Comparison.LT])
        assertEquals(mkFpGreaterExpr(lhs, rhs), comparisons[Comparison.GT])
        assertEquals(mkFpLessOrEqualExpr(lhs, rhs), comparisons[Comparison.LTE])
        assertEquals(mkFpGreaterOrEqualExpr(lhs, rhs), comparisons[Comparison.GTE])
    }
}
