package org.usvm.samples.types

import org.jacodb.ets.model.EtsScene
import org.usvm.api.TsTestValue
import org.usvm.machine.TsAnalysisStopReason
import org.usvm.machine.TsMachine
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import org.usvm.util.eq
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EnumFieldStorage : TsMethodTestRunner() {
    override val scene: EtsScene = loadScene("/samples/types/EnumFieldStorage.ts")

    @Test
    fun `a constructor parameter property retains the numeric enum value`() {
        assertTextValue(methodName = "read")
    }

    @Test
    fun `an any typed local resolves the field by its runtime owner`() {
        assertTextValue(methodName = "indirect")
    }

    private fun assertTextValue(methodName: String) {
        val method = getMethod(methodName = methodName)

        discoverProperties<TsTestValue.TsNumber>(
            method = method,
            { result -> result eq 5 },
            invariants = arrayOf({ result -> result eq 5 }),
        )
    }

    @Test
    fun `replacing an enum member preserves other instances`() {
        val method = getMethod(methodName = "replace")

        discoverProperties<TsTestValue.TsBoolean, TsTestValue.TsNumber>(
            method = method,
            { flag, result -> flag.value && (result eq 265) },
            { flag, result -> !flag.value && (result eq 5) },
            invariants = arrayOf({ flag, result -> result eq (if (flag.value) 265 else 5) }),
        )
    }

    @Test
    fun `same named string enum and object fields keep their reference values`() {
        val method = getMethod(methodName = "readOtherFields")

        discoverProperties<TsTestValue.TsBoolean>(
            method = method,
            { result -> result.value },
            invariants = arrayOf({ result -> result.value }),
        )
    }

    @Test
    fun `an incompatible write to a numeric enum is explicitly unsupported`() {
        assertIncompatibleWrite(methodName = "incompatibleEnumWrite")
    }

    @Test
    fun `a numeric write to an unrelated object field is explicitly unsupported`() {
        assertIncompatibleWrite(methodName = "incompatibleObjectWrite")
    }

    private fun assertIncompatibleWrite(methodName: String) {
        val method = getMethod(methodName = methodName)

        val outcome = TsMachine(scene = scene, options = options, tsOptions = tsOptions).use { machine ->
            machine.analyzeWithOutcome(methods = listOf(method))
        }

        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
        val expectedReason = "Assignment changes runtime sort of field 'type'"
        assertTrue(outcome.unsupportedPaths.any { expectedReason in it }, outcome.unsupportedPaths.toString())

        val valid = TsTestResolver().resolve(method, outcome.states.single())
        val write = assertIs<TsTestValue.TsBoolean>(valid.before.parameters.single())
        assertFalse(write.value)
    }
}
