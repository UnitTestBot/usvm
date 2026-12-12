package org.usvm.machine.expr

import io.ksmt.expr.KFpRoundingMode
import io.ksmt.sort.KFp64Sort
import io.ksmt.utils.cast
import org.jacodb.ets.model.EtsScene
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.usvm.UExpr
import org.usvm.UMachineOptions
import org.usvm.machine.TsComponents
import org.usvm.machine.TsContext
import org.usvm.machine.operator.TsBinaryOperator
import org.usvm.machine.types.TsTypeSystem
import org.usvm.util.EtsHierarchy
import kotlin.math.floor
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

class IntegerStringIndexTest {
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
    fun `exact integer keys preserve signed decimal and base four digits`() = with(ctx) {
        val mode = fpRoundingModeSortDefaultValue()
        val down = mkFpRoundingModeExpr(KFpRoundingMode.RoundTowardNegative)
        val ten = mkFp64(10.0)

        for (n in -128..127) {
            val value = mkBvToFpExprNoSimplify(fp64Sort, mode, mkBv(n, bv8Sort), signed = true)
            val division = mkFpDivExprNoSimplify(mode, value, ten)
            val quotient = mkFpRoundToIntegralExprNoSimplify(down, division)
            val prior = mkFpSubExprNoSimplify(mode, value, mkFp64(1.0))
            val shifted = mkFpAddExprNoSimplify(mode, value, mkFpMulExprNoSimplify(mode, value, ten))

            val decimal = integerStringIndex(jsRemainder(quotient, ten))
            val baseFour = integerStringIndex(jsRemainder(prior, mkFp64(4.0)))
            val multiplied = integerStringIndex(shifted)

            assertEquals(mkBv(floor(n / 10.0).toInt() % 10), decimal, "decimal $n")
            assertEquals(mkBv((n - 1) % 4), baseFour, "base four $n")
            assertEquals(mkBv(11 * n), multiplied, "arithmetic $n")
        }
    }

    @Test
    fun `unsupported shapes and possible overflow keep the generic conversion`() = with(ctx) {
        val mode = fpRoundingModeSortDefaultValue()
        val bits = mkConst("bits", bv32Sort)
        val signed = mkBvToFpExpr(fp64Sort, mode, bits.cast(), signed = true)
        val unsigned = mkBvToFpExpr(fp64Sort, mode, bits.cast(), signed = false)
        val divisor = mkFp64(4.0)
        val ieee = mkFpRemExpr(signed, divisor)
        val different = mkIte(mkConst("condition", boolSort), signed, ieee)
        val overflow = mkFpAddExpr(mode, signed, mkFp64(1.0))
        val fraction = mkFpDivExpr(mode, signed, divisor)
        val symbolicNumber = mkConst("number", fp64Sort)

        val invalid = listOf(unsigned, overflow, fraction, symbolicNumber, ieee, different)
        val divisors = listOf(0.0, -0.0, -4.0, 0.5, Double.NaN, Double.POSITIVE_INFINITY)
        val results = invalid.map { integerStringIndex(it) }
        val remainders = divisors.map { integerStringIndex(jsRemainder(signed, mkFp64(it))) }

        assertEquals(bits, integerStringIndex(signed))
        results.forEach { assertNull(it) }
        remainders.forEach { assertNull(it) }
    }

    private fun jsRemainder(lhs: UExpr<KFp64Sort>, rhs: UExpr<KFp64Sort>) =
        with(TsBinaryOperator.Rem) { ctx.apply(lhs, rhs) }
}
