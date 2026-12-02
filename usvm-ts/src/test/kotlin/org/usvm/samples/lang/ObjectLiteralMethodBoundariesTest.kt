package org.usvm.samples.lang

import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.utils.DEFAULT_ARK_CLASS_NAME
import org.junit.jupiter.api.Test
import org.usvm.api.TsTestValue
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.machine.TsRuntimeFeatureLimitationReason
import org.usvm.machine.call.TsResidualCallPolicy
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.eq
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ObjectLiteralMethodBoundariesTest : TsMethodTestRunner() {
    override val scene: EtsScene = loadScene("/samples/lang/ObjectLiteralMethodBoundaries.ts")

    @Test
    fun `a sloppy method uses its actual object receiver and reports missing global receiver on extraction`() {
        val memberCall = getMethod(methodName = "callSloppyMember", className = DEFAULT_ARK_CLASS_NAME)

        discoverProperties<TsTestValue.TsNumber>(
            method = memberCall,
            { result -> result eq 3 },
            invariants = arrayOf({ result -> result eq 3 }),
        )
        assertUnsupported(
            methodName = "callSloppyDetached",
            reason = TsRuntimeFeatureLimitationReason.OBJECT_METHOD_RECEIVER.name,
        )
    }

    @Test
    fun `a method with super is created and stops only if invoked`() {
        val create = getMethod(methodName = "createMethodWithSuper", className = DEFAULT_ARK_CLASS_NAME)

        discoverProperties<TsTestValue.TsBoolean>(
            method = create,
            { result -> result.value },
            invariants = arrayOf({ result -> result.value }),
        )
        assertUnsupported(methodName = "callMethodWithSuper", reason = "super.toString")
    }

    private fun assertUnsupported(methodName: String, reason: String) {
        val entry = getMethod(methodName = methodName, className = DEFAULT_ARK_CLASS_NAME)
        val options = options.copy(throwExceptionOnStepFailure = false)
        val tsOptions = TsOptions(unknownCallFallback = TsResidualCallPolicy.FRESH_SYMBOLIC_RETURN)

        val result = TsMachine(scene = scene, options = options, tsOptions = tsOptions).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(entry))
        }

        assertFalse(result.engineFailed)
        assertTrue(result.states.isEmpty(), result.toString())
        assertTrue(result.unsupportedPaths.any { reason in it }, result.unsupportedPaths.toString())
    }
}
