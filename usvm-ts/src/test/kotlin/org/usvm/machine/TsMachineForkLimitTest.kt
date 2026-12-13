package org.usvm.machine

import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.loadEtsFileAutoConvert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.usvm.PathSelectionStrategy
import org.usvm.StateCollectionStrategy
import org.usvm.UConcreteExecutionStrategy
import org.usvm.UConcreteExecutor
import org.usvm.UPathSelector
import org.usvm.api.TsTestValue
import org.usvm.isTrue
import org.usvm.machine.state.TsState
import org.usvm.statistics.UMachineObserver
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import org.usvm.util.assertNodeReplay
import org.usvm.util.getResourcePath
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class TsMachineForkLimitTest : TsMethodTestRunner() {
    private val source = getResourcePath("/models/MachineForkLimit.ts")
    private val file = loadEtsFileAutoConvert(source, provider = EtsIrProvider.TS_FRONTEND)
    override val scene = EtsScene(listOf(file))

    init {
        options = options.copy(
            stopOnCoverage = 0,
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            pathSelectionStrategies = listOf(PathSelectionStrategy.BFS),
            throwExceptionOnStepFailure = true,
        )
    }

    @Test
    fun `fork limit reports the exact reason and leaves source prefixes pending`() {
        val method = getMethod(methodName = "binary", className = "MachineForkLimit")
        var selector: UPathSelector<TsState>? = null
        val machineOptions = options.copy(forkLimit = 1UL)

        TsMachine(
            scene = scene,
            options = machineOptions,
            tsOptions = TsOptions(),
            machineObserverFactory = { queue ->
                selector = queue
                object : UMachineObserver<TsState> {}
            },
        ).use { machine ->
            val result = machine.analyzeWithOutcome(methods = listOf(method))
            val pending = requireNotNull(selector).drain().toList()

            assertEquals(TsAnalysisStopReason.FORK_LIMIT, result.stopReason)
            assertEquals(expected = 1UL, actual = result.generatedForks)
            assertEquals(expected = 1UL, actual = result.forkLimit)
            assertTrue(result.states.isEmpty())
            assertTrue(result.unsupportedPaths.isEmpty())
            assertEquals(expected = 2, actual = pending.size)
            assertTrue(pending.all { it.callStack.isNotEmpty() })
            assertTrue(pending.all { it.unsupportedReason == null && it.engineFailureReason == null })
            assertTrue(pending.none { it.pathConstraints.isFalse })
        }
    }

    @Test
    fun `fork limit replays both pending inputs in Node without completing symbolic paths`(@TempDir directory: Path) {
        val method = getMethod(methodName = "binary", className = "MachineForkLimit")
        val machineOptions = options.copy(
            forkLimit = 1UL,
            timeout = 20.seconds,
            concreteExecutionTimeout = 10.seconds,
            concreteExecutionReserve = 1.seconds,
        )
        val strategy = UConcreteExecutionStrategy { result, remaining, configuration ->
            val defaults = UConcreteExecutionStrategy.Default.configure(result, remaining, configuration)
            defaults.copy(timeout = 5.seconds)
        }

        val program = source.readText()
        val inputs = mutableListOf<Boolean>()
        val executor = UConcreteExecutor<TsState> { state, timeout ->
            val flag = state.ctx.mkRegisterReading(idx = 1, sort = state.ctx.boolSort)
            val input = state.models.first().eval(flag).isTrue
            val expected = if (input) 1 else 2
            val check = "if (new MachineForkLimit().binary($input) !== $expected) throw Error('binary($input)');"

            assertEquals(expected = 5.seconds, actual = timeout)
            assertNodeReplay(
                source = "$program\n$check",
                directory = directory,
                name = "binary-$input",
                timeoutMessage = "Node timed out replaying binary($input)",
                timeout = timeout,
            )
            inputs += input
        }

        val result = TsMachine(
            scene = scene,
            options = machineOptions,
            tsOptions = TsOptions(),
            concreteExecutor = executor,
            concreteExecutionStrategy = strategy,
        ).use { machine -> machine.analyzeWithMetadata(methods = listOf(method)) }

        assertEquals(expected = TsAnalysisStopReason.FORK_LIMIT, actual = result.stopReason)
        assertEquals(expected = 1UL, actual = result.generatedForks)
        assertEquals(expected = 1UL, actual = result.forkLimit)
        assertFalse(result.timedOut)
        assertTrue(result.states.isEmpty())
        assertEquals(expected = listOf(false, true), actual = inputs.sorted())
    }

    @Test
    fun `provider-pruned infeasible alternatives do not spend the fork budget`() {
        val method = getMethod(methodName = "infeasible", className = "MachineForkLimit")

        val result = TsMachine(scene = scene, options = options.copy(forkLimit = 2UL), tsOptions = TsOptions())
            .use { machine -> machine.analyzeWithOutcome(methods = listOf(method)) }
        val tests = result.states.map { state -> TsTestResolver().resolve(method, state) }

        assertEquals(TsAnalysisStopReason.EXHAUSTED, result.stopReason)
        assertEquals(expected = 1UL, actual = result.generatedForks)
        assertEquals(expected = 2, actual = tests.size)
        assertTrue(
            tests.all { test ->
                val flag = test.before.parameters.single() as TsTestValue.TsBoolean
                val value = test.returnValue as TsTestValue.TsNumber
                value.number == if (flag.value) 1.0 else 2.0
            },
        )
        assertTrue(result.unsupportedPaths.isEmpty())
    }
}
