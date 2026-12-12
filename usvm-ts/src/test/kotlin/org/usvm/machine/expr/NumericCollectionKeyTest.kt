package org.usvm.machine.expr

import io.ksmt.utils.asExpr
import io.ksmt.utils.cast
import org.jacodb.ets.model.EtsScene
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.usvm.UMachineOptions
import org.usvm.machine.TsComponents
import org.usvm.machine.TsContext
import org.usvm.machine.types.TsTypeSystem
import org.usvm.util.EtsHierarchy
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

class NumericCollectionKeyTest {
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
    fun `looking up the inserted symbolic expression needs no floating point query`() = with(ctx) {
        val symbol = mkConst("key", fp64Sort)
        val mode = fpRoundingModeSortDefaultValue()
        val packed = mkFpAddExpr(mode, mkFpMulExpr(mode, symbol, mkFp64(60.0)), mkConst("delta", fp64Sort))

        for (key in listOf(symbol, packed)) {
            val stored = canonicalNumberKey(key)

            assertEquals(trueExpr, sameNumberKey(stored, key))
            assertEquals(trueExpr, sameNumberKey(key, stored))
            assertEquals(trueExpr, sameNumberKey(stored, stored))
        }
    }

    @Test
    fun `independent keys keep the case where both are NaN`() = with(ctx) {
        val x = mkConst("x", fp64Sort)
        val y = mkConst("y", fp64Sort)
        val expected = mkOr(mkFpEqualExpr(x, y), mkAnd(mkFpIsNaNExpr(x), mkFpIsNaNExpr(y)))

        val actual = sameNumberKey(canonicalNumberKey(x), canonicalNumberKey(y))

        assertEquals(expected, actual)
    }

    @Test
    fun `an arbitrary conditional remains observable even with zero on one arm`() = with(ctx) {
        val x = mkConst("x", fp64Sort)
        val y = mkConst("y", fp64Sort)
        val zero = mkFp64(0.0)
        val otherGuard = mkIte(mkFpEqualExpr(y, zero), zero, x)
        val otherResult = mkIte(mkFpEqualExpr(x, zero), mkFp64(1.0), x)

        for (key in listOf(otherGuard, otherResult)) {
            val expected = mkOr(mkFpEqualExpr(key, x), mkAnd(mkFpIsNaNExpr(key), mkFpIsNaNExpr(x)))

            assertEquals(expected, sameNumberKey(key, x))
        }
    }

    @Test
    fun `storage canonicalizes negative zero and every lookup agrees with SameValueZero`() = with(ctx) {
        val values = listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -0.0, 0.0, -1.0, 1.0)
        val storedZero = canonicalNumberKey(mkFp64(-0.0))

        assertEquals(mkFp64(0.0), storedZero)
        for (x in values) {
            for (y in values) {
                val matches = x == y || x.isNaN() && y.isNaN()
                val stored = canonicalNumberKey(mkFp64(x))

                assertEquals(mkBool(matches), sameNumberKey(stored, mkFp64(y)))
            }
        }
    }

    @Test
    fun `stored minute and second keys use integer equality for absolute lookups`() = with(ctx) {
        val minute = mkConst("minute", bv16Sort)
        val second = mkConst("second", bv8Sort)
        val elapsed = mkConst("elapsed", bv32Sort)
        val mode = fpRoundingModeSortDefaultValue()
        val high = mkBvToFpExpr(fp64Sort, mode, minute.cast(), signed = true)
        val low = mkBvToFpExpr(fp64Sort, mode, second.cast(), signed = false)
        val packed = mkFpAddExpr(mode, mkFpMulExpr(mode, high, mkFp64(60.0)), low)
        val absolute = mkBvToFpExpr(fp64Sort, mode, elapsed.cast(), signed = true)
        val signedMinute = mkBvSignExtensionExpr(Int.SIZE_BITS - Short.SIZE_BITS, minute).asExpr(bv32Sort)
        val unsignedSecond = mkBvZeroExtensionExpr(Int.SIZE_BITS - Byte.SIZE_BITS, second).asExpr(bv32Sort)
        val key = mkBvAddExpr(mkBvMulExpr(signedMinute, mkBv(60)), unsignedSecond)

        val forward = sameNumberKey(canonicalNumberKey(packed), absolute)
        val reverse = sameNumberKey(canonicalNumberKey(absolute), packed)

        assertEquals(mkEq(key, elapsed), forward)
        assertEquals(mkEq(elapsed, key), reverse)
    }

    @Test
    fun `separated bounded ratios compare exact products for lookup`() = with(ctx) {
        val u = mkConst("u", bv16Sort)
        val v = mkConst("v", bv16Sort)
        val mode = fpRoundingModeSortDefaultValue()
        val a = mkBvToFpExpr(fp64Sort, mode, u.cast(), signed = true)
        val b = mkBvToFpExpr(fp64Sort, mode, v.cast(), signed = true)
        val lhs = mkFpDivExpr(mode, a, mkFp64(1000.0))
        val rhs = mkFpDivExpr(mode, b, mkFp64(1609.0))
        val first = mkBvSignExtensionExpr(Int.SIZE_BITS - Short.SIZE_BITS, u).asExpr(bv32Sort)
        val second = mkBvSignExtensionExpr(Int.SIZE_BITS - Short.SIZE_BITS, v).asExpr(bv32Sort)
        val expected = mkEq(mkBvMulExpr(first, mkBv(1609)), mkBvMulExpr(second, mkBv(1000)))

        val actual = sameNumberKey(canonicalNumberKey(lhs), rhs)

        assertEquals(expected, actual)
    }

    @Test
    fun `possible integer overflow keeps floating point key comparison`() = with(ctx) {
        val bits = mkConst("bits", bv32Sort)
        val mode = fpRoundingModeSortDefaultValue()
        val x = mkBvToFpExpr(fp64Sort, mode, bits.cast(), signed = true)
        val y = mkFpAddExpr(mode, x, mkFp64(1.0))
        val bothNaN = mkAnd(mkFpIsNaNExpr(x), mkFpIsNaNExpr(y))
        val expected = mkOr(mkFpEqualExpr(x, y), bothNaN)

        val actual = sameNumberKey(canonicalNumberKey(x), y)

        assertEquals(expected, actual)
    }
}
