package org.usvm.machine.operator

import io.ksmt.KContext
import io.ksmt.expr.KFpRoundingMode
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class NumberEqualityTest {
    @Test
    fun `the equality formula for a commuted sum needs no adder even on exceptional values`() {
        val values = listOf(
            Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY,
            -Double.MAX_VALUE, Double.MAX_VALUE, Double.MIN_VALUE, -0.0, 0.0, 1.0,
        )
        KContext().use { ctx ->
            val rounding = ctx.mkFpRoundingModeExpr(KFpRoundingMode.RoundNearestTiesToEven)
            for (a in values) {
                for (b in values) {
                    val left = ctx.mkFp64(a)
                    val right = ctx.mkFp64(b)
                    val sum = ctx.mkFpAddExprNoSimplify(rounding, left, right)
                    val reversed = ctx.mkFpAddExprNoSimplify(rounding, right, left)

                    val actual = ctx.mkNumberEquality(sum, reversed)
                    val expected = ctx.mkBool(!(a + b).isNaN())

                    assertEquals(expected, actual, "a=$a, b=$b")
                    assertEquals(expected, ctx.mkNumberEquality(sum, sum))
                }
            }
        }
    }

    @Test
    fun `different rounding modes and operands retain floating point equality`() {
        KContext().use { ctx ->
            val nearest = ctx.mkFpRoundingModeExpr(KFpRoundingMode.RoundNearestTiesToEven)
            val upward = ctx.mkFpRoundingModeExpr(KFpRoundingMode.RoundTowardPositive)
            val a = ctx.mkConst("a", ctx.fp64Sort)
            val b = ctx.mkConst("b", ctx.fp64Sort)
            val sum = ctx.mkFpAddExpr(nearest, a, b)

            val changedMode = ctx.mkFpAddExpr(upward, b, a)
            val changedOperand = ctx.mkFpAddExpr(nearest, a, a)

            assertEquals(ctx.mkFpEqualExpr(sum, changedMode), ctx.mkNumberEquality(sum, changedMode))
            assertEquals(ctx.mkFpEqualExpr(sum, changedOperand), ctx.mkNumberEquality(sum, changedOperand))
        }
    }
}
