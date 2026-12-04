package org.usvm.machine.call

import org.jacodb.ets.utils.loadEtsProjectAutoConvert
import org.junit.jupiter.api.io.TempDir
import org.usvm.PathSelectionStrategy
import org.usvm.StateCollectionStrategy
import org.usvm.api.TsTestValue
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

class ExperimentalFunctionBindTest : TsMethodTestRunner() {
    private val resource = getResourcePath("/models/function-bind-experiment")
    override val scene = loadEtsProjectAutoConvert(resource, useArkAnalyzerTypeInference = null)

    @TempDir
    lateinit var directory: Path

    init {
        options = options.copy(
            pathSelectionStrategies = listOf(PathSelectionStrategy.BFS),
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            stopOnCoverage = 0,
            throwExceptionOnStepFailure = true,
        )
    }

    @Test
    fun `enabled prototype returns the same five values as Node`() {
        for ((method, expected) in expectedReturns) {
            val run = analyze(method, enabled = true)

            assertEquals(setOf(expected), run.values, method)
            assertEquals(method != "userMethod", run.applied, method)
        }

        val assertions = expectedReturns.entries.joinToString(separator = "\n") { (method, expected) ->
            "if (BindContract.$method() !== $expected) throw Error('$method');"
        }
        assertNodeReplay(
            source = resource.resolve("BindContract.ts").readText() + "\n" + assertions,
            directory = directory,
            name = "function-bind-experiment",
            timeoutMessage = "Native bind checks did not finish",
        )
    }

    @Test
    fun `disabled prototype leaves native bind to the configured fallback`() {
        val nativeMethod = analyze("prefixAndThis", enabled = false)
        val projectMethod = analyze("userMethod", enabled = false)

        assertTrue(nativeMethod.stopped)
        assertFalse(nativeMethod.applied)
        assertTrue(nativeMethod.values.isEmpty())
        assertFalse(projectMethod.applied)
        assertEquals(setOf(201.0), projectMethod.values)
    }

    private fun analyze(name: String, enabled: Boolean): BindingRun {
        val method = getMethod(name, className = "BindContract")
        val events = mutableListOf<TsUnknownCallEvent>()
        val observer = object : TsInterpreterObserver {
            override fun onUnknownCall(event: TsUnknownCallEvent) {
                events += event
            }
        }
        val selected = if (enabled) setOf(modelId) else emptySet()
        val tsOptions = TsOptions(
            eraseTypeAssertions = true,
            unknownCallModelSelection = TsUnknownCallModelSelection.Only(selected),
            unknownCallFallback = TsResidualCallPolicy.STOP_PATH,
        )

        val run = TsMachine(scene = scene, options = options, tsOptions = tsOptions, observer = observer).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(method))
        }

        assertFalse(run.engineFailed, name)
        val values = run.states.map { state ->
            when (val result = TsTestResolver().resolve(method, state).returnValue) {
                is TsTestValue.TsNumber -> result.number
                is TsTestValue.TsBoolean -> result.value
                else -> error("Unexpected $name result: $result")
            }
        }.toSet()
        val applied = events.any { (it.decision as? TsUnknownCallDecision.ModelApplied)?.modelId == modelId }
        val stopped = events.any { it.callee.name == "bind" && it.outcome == TsUnknownCallOutcome.PATH_STOPPED }
        return BindingRun(values, applied, stopped)
    }

    private data class BindingRun(val values: Set<Any>, val applied: Boolean, val stopped: Boolean)

    private companion object {
        const val modelId = "ts.function.bind"
        val expectedReturns = linkedMapOf(
            "prefixAndThis" to 30.0,
            "secondBindKeepsReceiver" to 123.0,
            "lexicalThis" to 34.0,
            "distinctIdentity" to true,
            "userMethod" to 201.0,
        )
    }
}
