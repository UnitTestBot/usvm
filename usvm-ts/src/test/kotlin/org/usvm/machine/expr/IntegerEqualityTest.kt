package org.usvm.machine.expr

import io.ksmt.sort.KFp64Sort
import io.ksmt.utils.asExpr
import io.ksmt.utils.cast
import io.mockk.mockk
import org.jacodb.ets.model.EtsScene
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.usvm.UBoolExpr
import org.usvm.UExpr
import org.usvm.UMachineOptions
import org.usvm.machine.TsComponents
import org.usvm.machine.TsContext
import org.usvm.machine.interpreter.TsStepScope
import org.usvm.machine.operator.TsBinaryOperator
import org.usvm.machine.types.TsTypeSystem
import org.usvm.util.EtsHierarchy
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** Formula-level checks after type dispatch. No assumptions about the input generator. */
class IntegerEqualityTest {
    private val scene = EtsScene(projectFiles = emptyList())
    private val types = TsTypeSystem(scene, typeOperationsTimeout = 1.seconds, hierarchy = EtsHierarchy(scene))
    private val components = TsComponents(types, options = UMachineOptions(useSolverForForks = false))
    private val ctx = TsContext(scene = scene, components = components)
    private val mode = ctx.fpRoundingModeSortDefaultValue()
    private val scope = mockk<TsStepScope>()

    @AfterEach
    fun close() {
        components.close()
        ctx.close()
    }

    @Test
    fun `packed absolute positions use bit vector equality for both numeric operators`() = with(ctx) {
        val page = mkConst("page", bv16Sort)
        val offset = mkConst("offset", bv8Sort)
        val row = mkConst("row", bv32Sort)
        val origin = mkBvToFpExpr(fp64Sort, mode, page.cast(), signed = true)
        val local = mkBvToFpExpr(fp64Sort, mode, offset.cast(), signed = false)
        val lhs = mkFpAddExpr(mode, mkFpMulExpr(mode, origin, mkFp64(256.0)), local)
        val rhs = mkBvToFpExpr(fp64Sort, mode, row.cast(), signed = true)

        val signedPage = mkBvSignExtensionExpr(Int.SIZE_BITS - Short.SIZE_BITS, page).asExpr(bv32Sort)
        val localRow = mkBvZeroExtensionExpr(Int.SIZE_BITS - Byte.SIZE_BITS, offset).asExpr(bv32Sort)
        val packed = mkBvAddExpr(mkBvMulExpr(signedPage, mkBv(256)), localRow)

        checkOperators(lhs, rhs, expected = mkEq(packed, row))
        checkOperators(rhs, lhs, expected = mkEq(row, packed))
    }

    @Test
    fun `equal ratios use the same two bounded products as order`() = with(ctx) {
        val a = mkConst("a", bv16Sort)
        val b = mkConst("b", bv16Sort)
        val x = mkBvToFpExpr(fp64Sort, mode, a.cast(), signed = true)
        val y = mkBvToFpExpr(fp64Sort, mode, b.cast(), signed = true)
        val lhs = mkFpDivExpr(mode, x, mkFp64(1000.0))
        val rhs = mkFpDivExpr(mode, y, mkFp64(1609.0))

        val left = mkBvSignExtensionExpr(Int.SIZE_BITS - Short.SIZE_BITS, a).asExpr(bv32Sort)
        val right = mkBvSignExtensionExpr(Int.SIZE_BITS - Short.SIZE_BITS, b).asExpr(bv32Sort)
        val productsEqual = mkEq(mkBvMulExpr(left, mkBv(1609)), mkBvMulExpr(right, mkBv(1000)))

        checkOperators(lhs, rhs, expected = productsEqual)
    }

    @Test
    fun `rounding collisions and unproven intermediates keep floating point equality`() = with(ctx) {
        val n = Int.MAX_VALUE.toDouble()
        val a = mkFpDivExprNoSimplify(mode, mkFp64(n - 1), mkFp64(n))
        val b = mkFpDivExprNoSimplify(mode, mkFp64(n - 2), mkFp64(n - 1))
        val bits = mkConst("wide", bv32Sort)
        val x = mkBvToFpExpr(fp64Sort, mode, bits.cast(), signed = true)
        val zero = mkFp64(0.0)
        val unproven = listOf(
            mkFpAddExpr(mode, x, mkFp64(1.0)),
            mkFpNegationExpr(x),
            mkFpMulExpr(mode, x, mkFp64(2.0)),
            mkFpDivExpr(mode, x, mkFp64(2.0)),
            mkBvToFpExpr(fp64Sort, mode, bits.cast(), signed = false),
            mkConst("unknown", fp64Sort),
        )

        assertEquals((n - 1) / n, (n - 2) / (n - 1))
        checkOperators(a, b, expected = mkFpEqualExpr(a, b))
        for (value in unproven) {
            checkOperators(value, zero, expected = mkFpEqualExpr(value, zero))
        }
    }

    @Test
    fun `cancellation signed zero NaN and infinities follow Number equality`() = with(ctx) {
        val negativeZero = mkFp64(-0.0)
        val nan = mkFp64(Double.NaN)
        val infinity = mkFp64(Double.POSITIVE_INFINITY)
        val negativeInfinity = mkFp64(Double.NEGATIVE_INFINITY)
        val x = mkBvToFpExprNoSimplify(fp64Sort, mode, mkBv(-8, bv8Sort), signed = true)
        val cancelled = mkFpAddExprNoSimplify(mode, x, mkFp64(8.0))

        checkOperators(cancelled, negativeZero, expected = trueExpr)
        checkOperators(nan, nan, expected = falseExpr)
        checkOperators(infinity, infinity, expected = trueExpr)
        checkOperators(negativeInfinity, infinity, expected = falseExpr)
    }

    @Test
    fun `binary64 agreements include signed and unsigned inputs and both outcomes`() = with(ctx) {
        for (i in -16..15) {
            val signed = mkBvToFpExprNoSimplify(fp64Sort, mode, mkBv(i, bv8Sort), signed = true)
            val lhs = mkFpAddExprNoSimplify(mode, signed, mkFp64(16.0))
            for (j in 0..31) {
                val rhs = mkBvToFpExprNoSimplify(fp64Sort, mode, mkBv(j, bv8Sort), signed = false)

                checkOperators(lhs, rhs, expected = mkBool(i.toDouble() + 16.0 == j.toDouble()))
            }
        }
    }

    private fun checkOperators(lhs: UExpr<KFp64Sort>, rhs: UExpr<KFp64Sort>, expected: UBoolExpr) {
        val loose = with(TsBinaryOperator.Eq) { ctx.onFp(lhs, rhs, scope) }
        val strict = with(TsBinaryOperator.StrictEq) { ctx.onFp(lhs, rhs, scope) }
        val unequal = with(TsBinaryOperator.Neq) { ctx.onFp(lhs, rhs, scope) }
        val strictUnequal = with(TsBinaryOperator.StrictNeq) { ctx.onFp(lhs, rhs, scope) }

        assertEquals(expected, loose)
        assertEquals(expected, strict)
        assertEquals(ctx.mkNot(expected), unequal)
        assertEquals(ctx.mkNot(expected), strictUnequal)
    }
}
