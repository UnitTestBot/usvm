package org.usvm.samples.types

import org.jacodb.ets.model.EtsScene
import org.junit.jupiter.api.Test
import org.usvm.api.TsTestValue
import org.usvm.machine.TsAnalysisStopReason
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.machine.call.TsResidualCallPolicy
import org.usvm.util.TsMethodTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ProjectConstructorReflectionTest : TsMethodTestRunner() {
    override val scene: EtsScene = loadScene("/samples/types/ProjectConstructorReflection.ts")

    @Test
    fun `base initializer sees actual derived constructor identity and name`() {
        assertTrueResult("actualClassAfterBaseInitialization")
    }

    @Test
    fun `a written own constructor shadows the prototype property`() {
        assertTrueResult("ownConstructorIsUsed")
    }

    @Test
    fun `constructor lookup respects structural input and prototype mutation boundaries`() {
        assertUnsupported(methodName = "structuralInput", reason = "unsupported prototype lookup")
        assertUnsupported(methodName = "assignConstructor", reason = "Reflective mutation of project class")
        assertUnsupported(methodName = "afterPrototypeMutation", reason = "Reflective mutation of project class")
    }

    private fun assertTrueResult(methodName: String) {
        val method = getMethod(methodName, className = "ProjectConstructorReflection")

        discoverProperties<TsTestValue.TsBoolean>(
            method = method,
            { result -> result.value },
            invariants = arrayOf({ result -> result.value }),
        )
    }

    private fun assertUnsupported(methodName: String, reason: String) {
        val method = getMethod(methodName, className = "ProjectConstructorReflection")
        val options = options.copy(timeout = 33.seconds, throwExceptionOnStepFailure = false)
        val tsOptions = TsOptions(unknownCallFallback = TsResidualCallPolicy.FRESH_SYMBOLIC_RETURN)

        val result = TsMachine(scene = scene, options = options, tsOptions = tsOptions).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(method))
        }

        assertEquals(TsAnalysisStopReason.EXHAUSTED, result.stopReason)
        assertFalse(result.engineFailed)
        assertTrue(result.states.isEmpty(), result.toString())
        assertTrue(result.unsupportedPaths.any { reason in it }, result.unsupportedPaths.toString())
    }
}
