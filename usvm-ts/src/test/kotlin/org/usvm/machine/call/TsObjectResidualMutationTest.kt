package org.usvm.machine.call

import org.junit.jupiter.api.io.TempDir
import org.usvm.StateCollectionStrategy
import org.usvm.api.TsTestValue
import org.usvm.api.TsTestValue.TsBoolean
import org.usvm.machine.TsAnalysisStopReason
import org.usvm.machine.TsInterpreterObserver
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import org.usvm.util.assertNodeReplay
import org.usvm.util.getResourcePath
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TsObjectResidualMutationTest : TsMethodTestRunner() {
    override val scene = loadScene("/models/ObjectResidualMutation.ts")
    override val tsOptions = TsOptions(unknownCallFallback = TsResidualCallPolicy.FRESH_SYMBOLIC_RETURN)

    private val copies = mapOf(
        "hiddenProperty" to "defineProperty",
        "assignedProperty" to "assign",
        "aliasAndBoxedTarget" to "assign",
        "extractedDefinition" to "defineProperty",
        "changedPrototype" to "setPrototypeOf",
    )
    private val queries = mapOf(
        "keysAfterDefinition" to listOf("defineProperties", "keys"),
        "valuesAfterAssignment" to listOf("assign", "values"),
        "entriesAfterAssignment" to listOf("assign", "entries"),
        "hasOwnAfterDefinition" to listOf("defineProperty", "hasOwn"),
    )

    @Test
    fun `spread stops before copying stale own properties`() {
        for ((name, mutation) in copies) {
            val result = analyze(name)

            val event = result.events.single()
            assertEquals(mutation, event.callee.name, name)
            assertEquals(TsUnknownCallOutcome.FRESH_SYMBOLIC_RETURN, event.outcome, name)
            assertTrue(result.values.isEmpty(), name)
            assertTrue(result.unsupportedPaths.single().contains("OBJECT_COPY_PROPERTIES_UNSUPPORTED"), name)
        }
    }

    @Test
    fun `own property queries remain residual on the affected target`() {
        for ((name, calls) in queries) {
            val result = analyze(name)

            assertEquals(calls, result.events.map { it.callee.name }, name)
            assertTrue(result.events.all { it.outcome == TsUnknownCallOutcome.FRESH_SYMBOLIC_RETURN }, name)
        }
    }

    @Test
    fun `the assign source and a project method keep their ordinary semantics`() {
        val source = analyze(name = "unaffectedSource")
        val shadow = analyze(name = "shadowedObject")

        assertTrue(source.unsupportedPaths.isEmpty())
        assertEquals(TsBoolean(value = true), source.values.single())
        assertEquals(TsUnknownCallOutcome.FRESH_SYMBOLIC_RETURN, source.events.first().outcome)
        assertEquals(TsUnknownCallDecision.ModelApplied(modelId = "ts.object.values"), source.events.last().decision)

        assertTrue(shadow.unsupportedPaths.isEmpty())
        assertEquals(TsBoolean(value = true), shadow.values.single())
        assertTrue(shadow.events.isEmpty())
    }

    @Test
    fun `Node confirms the native mutations`(@TempDir directory: Path) {
        val names = copies.keys + queries.keys + listOf("unaffectedSource", "shadowedObject")
        val checks = names.joinToString(separator = "\n") { name ->
            "if (!ObjectResidualMutation.$name()) throw Error('$name');"
        }
        val source = getResourcePath("/models/ObjectResidualMutation.ts").readText()

        assertNodeReplay(
            source = "$source\n$checks",
            directory = directory,
            name = "object-residual-mutation",
            timeoutMessage = "Native Object mutation replay timed out",
        )
    }

    private data class AnalysisResult(
        val values: List<TsTestValue>,
        val events: List<TsUnknownCallEvent>,
        val unsupportedPaths: List<String>,
    )

    private fun analyze(name: String): AnalysisResult {
        val method = getMethod(name, className = "ObjectResidualMutation")
        val events = mutableListOf<TsUnknownCallEvent>()
        val observer = object : TsInterpreterObserver {
            override fun onUnknownCall(event: TsUnknownCallEvent) {
                events += event
            }
        }
        val machineOptions = options.copy(
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            stopOnCoverage = 0,
            throwExceptionOnStepFailure = true,
        )

        val result = TsMachine(scene, machineOptions, tsOptions, observer = observer).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(method))
        }

        assertFalse(result.engineFailed, name)
        assertEquals(TsAnalysisStopReason.EXHAUSTED, result.stopReason, name)

        val values = result.states.map { state -> TsTestResolver().resolve(method, state).returnValue }
        return AnalysisResult(values, events, result.unsupportedPaths)
    }
}
