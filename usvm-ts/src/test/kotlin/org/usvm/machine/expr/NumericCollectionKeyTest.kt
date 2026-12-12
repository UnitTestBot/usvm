package org.usvm.machine.expr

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
}
