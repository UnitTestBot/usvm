package org.usvm.samples.lang

import org.jacodb.ets.model.EtsScene
import org.usvm.api.TsTestValue
import org.usvm.machine.TsMachine
import org.usvm.machine.call.TsCompatibilityUnknownCallDispatcher
import org.usvm.machine.call.TsUnknownCallFailureReason
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.eq
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StaticMethodValues : TsMethodTestRunner() {
    override val scene: EtsScene = loadScene("/samples/lang/StaticMethodValues.ts")

    init {
        options = options.copy(throwExceptionOnStepFailure = true)
    }

    @Test
    fun `an instance field does not hide a static method with the same name`() {
        assertResult(methodName = "sameNameAsInstanceField", expected = -3)
    }

    @Test
    fun `constructor stores the exact static method as its default argument`() {
        val method = getMethod(methodName = "storeDefault")

        discoverProperties<TsTestValue.TsBoolean>(
            method = method,
            { result -> result.value },
            invariants = arrayOf({ result -> result.value }),
        )
    }

    @Test
    fun `invokes the default comparator through a private field`() {
        assertResult(methodName = "callDefault", expected = -3)
    }

    @Test
    fun `an explicit comparator overrides the default`() {
        assertResult(methodName = "callExplicit", expected = 3)
    }

    @Test
    fun `same named methods from different owners stay distinct per instance`() {
        assertResult(methodName = "distinctInstances", expected = -27)
    }

    @Test
    fun `replacing the static method affects only subsequent reads`() {
        assertResult(methodName = "replaceMethod", expected = -27)
    }

    @Test
    fun `a non-callable argument does not acquire the default implementation`() {
        assertUnknownPointer(methodName = "invalidTarget")
    }

    @Test
    fun `a non-callable replacement does not restore the declared method`() {
        assertUnknownPointer(methodName = "invalidReplacement")
    }

    private fun assertUnknownPointer(methodName: String) {
        val method = getMethod(methodName = methodName)
        val failures = mutableListOf<TsUnknownCallFailureReason>()

        val states = TsMachine(
            scene = scene,
            options = options,
            // Like Node, erase the deliberately invalid assertion and reach the actual pointer call.
            tsOptions = tsOptions.copy(eraseTypeAssertions = true),
            unknownCallDispatcher = { scope, call ->
                failures += call.failureReason
                TsCompatibilityUnknownCallDispatcher.dispatch(scope, call)
            },
        ).use { it.analyze(listOf(method)) }

        assertTrue(states.isEmpty())
        assertEquals(TsUnknownCallFailureReason.POINTER_TARGET_NOT_FOUND, failures.single())
    }

    private fun assertResult(methodName: String, expected: Int) {
        val method = getMethod(methodName = methodName)

        discoverProperties<TsTestValue.TsNumber>(
            method = method,
            { result -> result eq expected },
            invariants = arrayOf({ result -> result eq expected }),
        )
    }
}
