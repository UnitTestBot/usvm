package org.usvm.samples.types

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.usvm.api.TsTestValue
import org.usvm.machine.TsMachine
import org.usvm.util.TsMethodTestRunner
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ObjectPrototypeMethod : TsMethodTestRunner() {
    override val scene = loadScene("/samples/types/ObjectPrototypeMethod.ts")

    @Test
    fun `reading the same native method twice preserves function identity`() {
        discoverProperties<TsTestValue.TsBoolean>(
            method = getMethod("captured"),
            { it.value },
            invariants = arrayOf({ it.value }),
        )
    }

    @Test
    fun `a shadowed Object uses its own fields`() {
        discoverProperties<TsTestValue.TsBoolean>(
            method = getMethod("shadowed"),
            { it.value },
            invariants = arrayOf({ it.value }),
        )
    }

    @Test
    fun `calling the captured native function remains unsupported`() {
        assertUnsupported(name = "detachedCall", reason = "Calling a captured Object.prototype.hasOwnProperty")
    }

    @ParameterizedTest
    @ValueSource(strings = ["mutated", "escaped", "arrayPrototype"])
    fun `prototype escapes and mutations remain unsupported`(name: String) {
        assertUnsupported(name, reason = "prototype access is not modeled")
    }

    private fun assertUnsupported(name: String, reason: String) {
        val method = getMethod(name)

        val result = TsMachine(scene, options, tsOptions).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(method))
        }

        assertFalse(result.engineFailed)
        assertTrue(result.states.isEmpty())
        assertTrue(result.unsupportedPaths.any { reason in it })
    }
}
