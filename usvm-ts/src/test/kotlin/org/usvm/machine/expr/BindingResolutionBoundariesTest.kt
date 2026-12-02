package org.usvm.machine.expr

import org.usvm.machine.TsAnalysisStopReason
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.machine.TsRuntimeFeatureLimitationReason
import org.usvm.machine.TsStoppedStatesObserver
import org.usvm.machine.state.TsState
import org.usvm.util.TsMethodTestRunner
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BindingResolutionBoundariesTest : TsMethodTestRunner() {
    override val scene = loadScene("/models/BindingResolutionBoundaries.ts")

    @Test
    fun `unresolved bindings outside the local register layout retain feasible diagnostic prefixes`() {
        val missingBindings = listOf(
            Triple("readUnavailableImport", "unavailableMarker", "UnavailableDependency"),
            Triple("readUnavailableHostValue", "unavailableHostNumber", "unavailableHostNumber"),
        )

        for ((methodName, localName, missingBinding) in missingBindings) {
            val method = getMethod(methodName = methodName, className = "BindingResolutionBoundaries")
            // The DTO currently registers even read-only unresolved names as locals. Exercise the
            // fallback resolver contract for IR producers that omit such names from the register layout.
            method.body.locals = method.locals.filterNot { it.name == localName }
            val prefixes = mutableListOf<TsState>()
            val stoppedObserver = TsStoppedStatesObserver { prefixes += it }

            val outcome = TsMachine(
                scene = scene,
                options = options.copy(stopOnCoverage = 0, throwExceptionOnStepFailure = true),
                tsOptions = TsOptions(),
                observer = stoppedObserver,
                machineObserverFactory = stoppedObserver::createMachineObserver,
            ).use { machine -> machine.analyzeWithMetadata(methods = listOf(method)) }

            assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
            assertFalse(outcome.engineFailed)
            assertFalse(outcome.unsupportedCall)
            assertTrue(outcome.states.isEmpty())
            val reason = outcome.unsupportedPaths.single()
            assertContains(reason, TsRuntimeFeatureLimitationReason.VARIABLE_BINDING_RESOLUTION.name)
            assertContains(reason, missingBinding)
            val prefix = prefixes.single()
            assertEquals(reason, prefix.unsupportedReason)
            assertTrue(prefix.models.isNotEmpty())
        }
    }
}
