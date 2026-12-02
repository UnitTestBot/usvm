package org.usvm.machine.lifecycle

import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsScene
import org.junit.jupiter.api.Test
import org.usvm.StateCollectionStrategy
import org.usvm.api.TsTestValue
import org.usvm.machine.TsAnalysisStopReason
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.machine.buildTsLifecycleScenarios
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class AutomaticStateLifecycleTest : TsMethodTestRunner() {
    override val scene: EtsScene = loadScene(resourcePath = "/samples/lang/AutomaticStateLifecycle.ts")

    @Test
    fun `a nonadjacent read observes a collection mutation on the same receiver`() {
        val target = scene.projectClasses.single { it.name == "AutomaticStateLifecycle" }
        val scenarios = buildTsLifecycleScenarios(scene = scene, target = target)
        val entries = scenarios.methods.associateBy { it.name }
        val read = entries.getValue("instance.status")
        val writeThenRead = assertNotNull(entries["state.record.status"])

        val values = returnedNumbers(scene = scenarios.scene, methods = listOf(read, writeThenRead))

        assertFalse("state.record.version" in entries)
        assertEquals(expected = setOf(-1.0), actual = values.getValue(read))
        assertEquals(expected = setOf(41.0), actual = values.getValue(writeThenRead))
    }

    @Test
    fun `writing one field does not pair with a reader of another field`() {
        val target = scene.projectClasses.single { it.name == "IndependentStateLifecycle" }

        val scenarios = buildTsLifecycleScenarios(scene = scene, target = target)

        val entries = scenarios.methods.map { it.name }
        assertTrue("instance.revise" in entries)
        assertTrue("instance.readLimit" in entries)
        assertFalse(entries.any { it.startsWith("state.") }, entries.toString())
    }

    @Test
    fun `a shaped reader input can take either branch after a configurable write`() {
        val target = scene.projectClasses.single { it.name == "StructuralStateLifecycle" }
        val scenarios = buildTsLifecycleScenarios(scene = scene, target = target)
        val writeThenRead = scenarios.methods.single { it.name == "state.configure.classify" }

        val values = returnedNumbers(scene = scenarios.scene, methods = listOf(writeThenRead))

        assertEquals(expected = setOf(10.0, 20.0), actual = values.getValue(writeThenRead))
    }

    private fun returnedNumbers(scene: EtsScene, methods: List<EtsMethod>): Map<EtsMethod, Set<Double>> {
        val machineOptions = options.copy(
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            stopOnCoverage = 0,
            timeout = 33.seconds,
        )
        val sourceOptions = TsOptions(eraseTypeAssertions = true)

        return TsMachine(scene = scene, options = machineOptions, tsOptions = sourceOptions).use { machine ->
            val analysis = machine.analyzeWithMetadata(methods = methods)
            assertEquals(expected = TsAnalysisStopReason.EXHAUSTED, actual = analysis.stopReason)
            assertFalse(analysis.engineFailed)
            assertFalse(analysis.unsupportedCall)
            assertTrue(analysis.unsupportedPaths.isEmpty(), analysis.unsupportedPaths.toString())

            val resolver = TsTestResolver()
            val values = analysis.states.groupBy(keySelector = { state -> state.entrypoint }) { state ->
                val result = resolver.resolveReturnedValue(state)
                assertIs<TsTestValue.TsNumber>(result).number
            }
            values.mapValues { (_, returns) -> returns.toSet() }
        }
    }
}
