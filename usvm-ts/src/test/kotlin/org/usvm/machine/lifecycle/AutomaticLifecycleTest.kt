package org.usvm.machine.lifecycle

import org.jacodb.ets.model.EtsScene
import org.junit.jupiter.api.Test
import org.usvm.CoverageZone
import org.usvm.SolverType
import org.usvm.StateCollectionStrategy
import org.usvm.UMachineOptions
import org.usvm.api.TsTestValue
import org.usvm.machine.TsAnalysisStopReason
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.machine.buildTsLifecycleScenarios
import org.usvm.machine.call.TsResidualCallPolicy
import org.usvm.machine.call.TsUnknownCallModelSelection
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class AutomaticLifecycleTest : TsMethodTestRunner() {
    override val scene: EtsScene = loadScene(resourcePath = "/samples/lang/AutomaticLifecycle.ts")

    @Test
    fun `automatic scenarios use actual bindings and an initialized receiver`() {
        val target = scene.projectClasses.single { it.name == "AutomaticLifecycle" }
        val originalSignatures = target.methods.map { it.signature }
        val ordinary = target.methods.single { it.name == "factory" }
        val scenarios = buildTsLifecycleScenarios(scene = scene, target = target)
        val options = UMachineOptions(
            solverType = SolverType.YICES,
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            coverageZone = CoverageZone.CLASS,
            stopOnCoverage = 0,
            removeCoveredEntryPoints = false,
            timeout = 33.seconds,
        )
        val tsOptions = TsOptions(
            classCoverageTargets = setOf(target.signature),
            unknownCallModelSelection = TsUnknownCallModelSelection.Only(emptySet()),
            unknownCallFallback = TsResidualCallPolicy.FRESH_SYMBOLIC_RETURN,
        )

        val (analysis, results) = TsMachine(scene = scenarios.scene, options = options, tsOptions = tsOptions).use {
            val analysis = it.analyzeWithMetadata(methods = listOf(ordinary) + scenarios.methods)
            val values = analysis.states.filter { state -> state.entrypoint in scenarios.methods }
                .groupBy(keySelector = { state -> state.entrypoint.name }) { state ->
                    TsTestResolver().resolve(method = state.entrypoint, state = state).returnValue
                }
            analysis to values
        }

        assertFalse(analysis.engineFailed)
        assertFalse(analysis.unsupportedCall)
        assertTrue(analysis.unsupportedPaths.isEmpty(), analysis.unsupportedPaths.toString())
        assertEquals(TsAnalysisStopReason.EXHAUSTED, analysis.stopReason)
        assertEquals(originalSignatures, target.methods.map { it.signature })
        assertTrue(scenarios.methods.flatMap { it.cfg.stmts }.all { it.location.origin == null })
        assertTrue(analysis.states.any { it.entrypoint == ordinary })
        assertEquals(setOf(41.0), results.getValue("return.factory").numericValues())
        assertEquals(setOf(11.0), results.getValue("field.field").numericValues())
        assertEquals(listOf(TsTestValue.TsUndefined), results.getValue("field.optional"))
        assertEquals(setOf(11.0), results.getValue("instance.read").numericValues())
        assertEquals(setOf(13.0), results.getValue("sequence.increase.read").numericValues())
        val maybeResults = results.getValue("return.maybeFactory")
        assertEquals(expected = 2, actual = maybeResults.size)
        assertEquals(setOf(9.0), maybeResults.filterIsInstance<TsTestValue.TsNumber>().numericValues())
        assertTrue(maybeResults.any { it == TsTestValue.TsUndefined })
        val hasPrivateFactory = scenarios.methods.any { it.name.contains("privateFactory") }
        assertFalse(hasPrivateFactory)

        val returned = scenarios.returnedCallableScenarios.entries.single { (entry, _) ->
            entry.name == "return.maybeFactory"
        }
        val enteredMethods = analysis.states.filter { it.entrypoint == returned.key }
            .map { returned.value.enteredCallable(it) }
        assertEquals(expected = 1, actual = enteredMethods.count { it != null })
    }

    @Test
    fun `an argument witness runs after construction of the method receiver`() {
        val target = scene.projectClasses.single { it.name == "AutomaticOrder" }
        val scenarios = buildTsLifecycleScenarios(scene = scene, target = target)
        val entry = scenarios.methods.single { it.name == "witness.observe" }

        val values = TsMachine(scene = scenarios.scene, tsOptions = TsOptions()).use { machine ->
            val analysis = machine.analyzeWithMetadata(methods = listOf(entry))
            assertFalse(analysis.engineFailed)
            assertTrue(analysis.unsupportedPaths.isEmpty(), analysis.unsupportedPaths.toString())
            analysis.states.map { TsTestResolver().resolve(method = entry, state = it).returnValue }
        }

        assertEquals(setOf(13.0), values.numericValues())
    }

    @Test
    fun `a source comparison adds one candidate beside the default construction`() {
        val target = scene.projectClasses.single { it.name == "AutomaticComparison" }
        val scenarios = buildTsLifecycleScenarios(scene = scene, target = target)

        val values = TsMachine(scene = scenarios.scene, tsOptions = TsOptions()).use { machine ->
            val analysis = machine.analyzeWithMetadata(methods = scenarios.methods)
            assertFalse(analysis.engineFailed)
            assertTrue(analysis.unsupportedPaths.isEmpty(), analysis.unsupportedPaths.toString())
            analysis.states.associate { state ->
                val entry = state.entrypoint
                val result = TsTestResolver().resolve(method = entry, state = state).returnValue
                entry.name to (result as TsTestValue.TsNumber).number
            }
        }

        assertEquals(mapOf("witness.classify" to 0.0, "witness.classify.comparison" to 1.0), values)
    }

    private fun List<TsTestValue>.numericValues(): Set<Double> = map { (it as TsTestValue.TsNumber).number }.toSet()
}
