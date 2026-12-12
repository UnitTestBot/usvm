package org.usvm.machine.operator

import io.ksmt.expr.KBvSignedRemExpr
import io.ksmt.expr.KBvToFpExpr
import io.ksmt.expr.KFp64Value
import io.ksmt.expr.KFpRemExpr
import io.ksmt.expr.KIteExpr
import io.ksmt.utils.asExpr
import org.jacodb.ets.model.EtsScene
import org.junit.jupiter.api.Test
import org.usvm.UMachineOptions
import org.usvm.machine.TsComponents
import org.usvm.machine.TsContext
import org.usvm.machine.types.TsTypeSystem
import org.usvm.util.EtsHierarchy
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

class TsRemainderOperatorTest {
    @Test
    fun `a signed int32 converted to number uses a bitvector remainder`() = withContext {
        val value = mkConst(name = "dividend", sort = bv32Sort)
        val input = mkBvToFpExpr(fp64Sort, fpRoundingModeSortDefaultValue(), value.asExpr(bv32Sort), signed = true)

        val result = with(TsBinaryOperator.Rem) { apply(lhs = input, rhs = mkFp64(1440.0)) }

        val ordinaryRemainder = assertIs<KBvToFpExpr<*>>(assertIs<KIteExpr<*>>(result).falseBranch)
        assertIs<KBvSignedRemExpr<*>>(ordinaryRemainder.value)
    }

    @Test
    fun `int32 remainder preserves truncation and negative zero`() = withContext {
        val cases = listOf(
            IntCase(dividend = 2881, divisor = 1440),
            IntCase(dividend = -2881, divisor = 1440),
            IntCase(dividend = 2881, divisor = -1440),
            IntCase(dividend = -2881, divisor = -1440),
            IntCase(dividend = 0, divisor = 3),
            IntCase(dividend = -6, divisor = 3),
            IntCase(dividend = Int.MIN_VALUE, divisor = -1),
            IntCase(dividend = Int.MIN_VALUE, divisor = Int.MIN_VALUE),
            IntCase(dividend = Int.MAX_VALUE, divisor = Int.MIN_VALUE),
        )

        for ((dividend, divisor) in cases) {
            // Keep the originating cast so this executes the same path as a symbolic dividend.
            val input = mkBvToFpExprNoSimplify(
                sort = fp64Sort,
                roundingMode = fpRoundingModeSortDefaultValue(),
                value = mkBv(dividend).asExpr(bv32Sort),
                signed = true,
            )
            val result = with(TsBinaryOperator.Rem) { apply(lhs = input, rhs = mkFp64(divisor.toDouble())) }

            val expected = dividend.toDouble() % divisor.toDouble()
            assertEquals(expected.toBits(), assertIs<KFp64Value>(result).value.toBits(), "$dividend % $divisor")
        }
    }

    @Test
    fun `unsupported conversions and divisors retain the floating point operation`() = withContext {
        val value = mkConst(name = "dividend", sort = bv32Sort)
        val unsigned = mkBvToFpExpr(fp64Sort, fpRoundingModeSortDefaultValue(), value.asExpr(bv32Sort), signed = false)
        val signed = mkBvToFpExpr(fp64Sort, fpRoundingModeSortDefaultValue(), value.asExpr(bv32Sort), signed = true)
        val unrestricted = mkConst(name = "number", sort = fp64Sort)

        val unsignedResult = with(TsBinaryOperator.Rem) { apply(lhs = unsigned, rhs = mkFp64(2.0)) }
        val outOfRangeResult = with(TsBinaryOperator.Rem) { apply(lhs = signed, rhs = mkFp64(2_147_483_648.0)) }
        val fractionalDivisorResult = with(TsBinaryOperator.Rem) { apply(lhs = signed, rhs = mkFp64(1.5)) }
        val unrestrictedResult = with(TsBinaryOperator.Rem) { apply(lhs = unrestricted, rhs = mkFp64(2.0)) }

        for (result in listOf(unsignedResult, outOfRangeResult, fractionalDivisorResult, unrestrictedResult)) {
            assertIs<KFpRemExpr<*>>(assertIs<KIteExpr<*>>(result).falseBranch)
        }
    }

    @Test
    fun `floating point remainder retains exceptional results`() = withContext {
        val cases = listOf(
            NumberCase(dividend = Double.NaN, divisor = 2.0),
            NumberCase(dividend = Double.POSITIVE_INFINITY, divisor = 2.0),
            NumberCase(dividend = 3.0, divisor = Double.NaN),
            NumberCase(dividend = 3.0, divisor = Double.POSITIVE_INFINITY),
            NumberCase(dividend = 3.0, divisor = 0.0),
            NumberCase(dividend = -0.0, divisor = 2.0),
            NumberCase(dividend = 3.5, divisor = 2.0),
        )

        for ((dividend, divisor) in cases) {
            val result = with(TsBinaryOperator.Rem) { apply(lhs = mkFp64(dividend), rhs = mkFp64(divisor)) }

            val expected = dividend % divisor
            assertEquals(expected.toBits(), assertIs<KFp64Value>(result).value.toBits(), "$dividend % $divisor")
        }
    }

    private fun withContext(block: TsContext.() -> Unit) {
        val scene = EtsScene(projectFiles = emptyList())
        val typeSystem = TsTypeSystem(scene, typeOperationsTimeout = 1.seconds, hierarchy = EtsHierarchy(scene))
        val components = TsComponents(typeSystem, options = UMachineOptions())
        try {
            TsContext(scene = scene, components = components).use(block)
        } finally {
            components.close()
        }
    }

    private data class IntCase(val dividend: Int, val divisor: Int)
    private data class NumberCase(val dividend: Double, val divisor: Double)
}
