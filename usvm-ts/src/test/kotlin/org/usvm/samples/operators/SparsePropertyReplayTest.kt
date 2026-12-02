package org.usvm.samples.operators

import org.junit.jupiter.api.Test
import org.usvm.api.TsParametersState
import org.usvm.api.TsTest
import org.usvm.api.TsTestValue
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

class SparsePropertyReplayTest : PropertyTestRunner("/samples/operators/SparsePropertyReplay.ts") {
    @Test
    fun `node replay preserves missing slots and shared array identity`() {
        val method = getMethod(methodName = "inspect", className = "SparsePropertyReplay")
        val input = TsTestValue.TsArray(
            values = List(size = 3) { TsTestValue.TsUndefined },
            holeIndices = setOf(0, 2),
        )
        val state = TsParametersState(thisInstance = null, parameters = listOf(input, input), globals = emptyMap())
        val test = TsTest(method = method, before = state, after = state, returnValue = TsTestValue.TsBoolean(value = true))

        replay(method = method, tests = listOf(test))
    }

    @Test
    fun `a missing slot differs from an empty array and a hidden own property`() {
        val state = TsParametersState(thisInstance = null, parameters = emptyList(), globals = emptyMap())
        val hole = TsTestValue.TsArray(values = listOf(TsTestValue.TsUndefined), holeIndices = setOf(0))

        for (name in listOf("empty", "hidden")) {
            val method = getMethod(methodName = name, className = "SparsePropertyReplay")
            val wrong = TsTest(method = method, before = state, after = state, returnValue = hole)

            val failure = assertFailsWith<AssertionError> { replay(method = method, tests = listOf(wrong)) }
            assertContains(failure.message.orEmpty(), "$name result 0")
        }
    }

    @Test
    fun `two distinct arrays cannot witness a shared return value`() {
        val method = getMethod(methodName = "distinct", className = "SparsePropertyReplay")
        val state = TsParametersState(thisInstance = null, parameters = emptyList(), globals = emptyMap())
        val shared = TsTestValue.TsArray<TsTestValue>(values = emptyList())
        val expected = TsTestValue.TsArray(values = listOf(shared, shared))
        val wrong = TsTest(method = method, before = state, after = state, returnValue = expected)

        val failure = assertFailsWith<AssertionError> { replay(method = method, tests = listOf(wrong)) }
        assertContains(failure.message.orEmpty(), "distinct result 0")
    }
}
