package org.usvm.samples.types

import org.jacodb.ets.model.EtsScene
import org.junit.jupiter.api.Test
import org.usvm.SolverType
import org.usvm.StateCollectionStrategy
import org.usvm.UMachineOptions
import org.usvm.api.TsTestValue
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.machine.call.TsResidualCallPolicy
import org.usvm.util.TsMethodTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ConstructorOwnFieldsTest : TsMethodTestRunner() {
    override val scene: EtsScene = loadScene("/samples/types/ConstructorOwnFields.ts")

    @Test
    fun `constructor created fields retain initial values and accept later updates`() {
        val check = getMethod(methodName = "check", className = "ConstructorOwnFieldScenarios")

        discoverProperties<TsTestValue.TsBoolean, TsTestValue.TsBoolean>(
            method = check,
            { positive, result -> positive.value && result.value },
            { positive, result -> !positive.value && result.value },
            invariants = arrayOf({ _, result -> result.value }),
        )
    }

    @Test
    fun `a caller can overwrite a field created by the constructor`() {
        val method = getMethod(methodName = "overwriteExisting", className = "ConstructorOwnFieldScenarios")

        discoverProperties<TsTestValue.TsBoolean, TsTestValue.TsNumber>(
            method = method,
            { positive, result -> positive.value && result.number == 7.0 },
            { positive, result -> !positive.value && result.number == -4.0 },
            invariants = arrayOf({ positive, result -> result.number == (if (positive.value) 7.0 else -4.0) }),
        )
    }

    @Test
    fun `unknown descriptor changes cannot expose stale constructor fields`() {
        val fresh = TsOptions(unknownCallFallback = TsResidualCallPolicy.FRESH_SYMBOLIC_RETURN)
        val settings = options.copy(throwExceptionOnStepFailure = false)

        for (name in listOf("redefineSlot", "defineDeletedSlot", "freezeBeforeWrite")) {
            val method = getMethod(methodName = name, className = "ConstructorOwnFieldScenarios")

            val result = TsMachine(scene = scene, options = settings, tsOptions = fresh).use { machine ->
                machine.analyzeWithMetadata(methods = listOf(method))
            }

            assertFalse(result.engineFailed, name)
            assertTrue(result.states.isEmpty(), name)
            assertEquals(listOf("Changing constructor-created property descriptors is unsupported"), result.unsupportedPaths)
        }
    }

    @Test
    fun `recreating a deleted constructor field outside its constructor is unsupported`() {
        val method = getMethod(methodName = "recreateAfterDelete", className = "ConstructorOwnFieldScenarios")

        val analysis = TsMachine(
            scene = scene,
            options = UMachineOptions(
                solverType = SolverType.YICES,
                stateCollectionStrategy = StateCollectionStrategy.ALL,
                stopOnCoverage = 0,
                timeout = 20.seconds,
            ),
            tsOptions = TsOptions(),
        ).use { it.analyzeWithMetadata(methods = listOf(method)) }

        assertTrue(analysis.states.isEmpty())
        assertFalse(analysis.engineFailed)
        assertEquals(
            listOf("Creating undeclared field 'slot' outside its constructor is unsupported"),
            analysis.unsupportedPaths,
        )
    }
}
