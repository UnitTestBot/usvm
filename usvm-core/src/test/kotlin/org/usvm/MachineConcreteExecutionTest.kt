package org.usvm

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.usvm.ps.BfsPathSelector
import org.usvm.statistics.UMachineObserver
import org.usvm.stopstrategies.StopStrategy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class MachineConcreteExecutionTest {
    private val options = UMachineOptions()
    private val executed = mutableListOf<TestState>()
    private val executor = UConcreteExecutor<TestState> { state, _ -> executed += state }
    private val unlimitedStrategy = UConcreteExecutionStrategy { _, _, _ ->
        ConcreteExecutionOptions(timeout = Duration.INFINITE, totalTimeout = Duration.INFINITE)
    }

    @Test
    fun `reserve concrete time only for enabled execution and at most half the machine budget`() {
        val shortRun = options.copy(timeout = 4.seconds)
        val longRun = options.copy(timeout = 20.seconds)
        val capped = longRun.copy(concreteExecutionTotalTimeout = 2.seconds)
        val noReserve = longRun.copy(concreteExecutionReserve = Duration.ZERO)
        val unlimited = options.copy(timeout = Duration.INFINITE)

        val shortBudget = shortRun.forSymbolicExecution(executor)
        val longBudget = longRun.forSymbolicExecution(executor)

        assertEquals(expected = 2.seconds, actual = shortBudget.timeout)
        assertEquals(expected = 15.seconds, actual = longBudget.timeout)
        assertEquals(expected = 18.seconds, actual = capped.forSymbolicExecution(executor).timeout)
        assertEquals(noReserve, noReserve.forSymbolicExecution(executor))
        assertEquals(unlimited, unlimited.forSymbolicExecution(executor))
        assertEquals(longRun, longRun.forSymbolicExecution(executor = null))
    }

    @Test
    fun `an early fork limit gives concrete execution the unused symbolic time`() {
        val earlyStop = options.copy(
            timeout = 20.seconds,
            forkLimit = 0UL,
            concreteExecutionTimeout = Duration.INFINITE,
        )
        val machine = TestMachine(earlyStop)
        val timeouts = mutableListOf<Duration>()
        val recorder = UConcreteExecutor<TestState> { _, timeout -> timeouts += timeout }

        val result = machine.execute(queue(state()), recorder)

        assertEquals(UMachineStopReason.FORK_LIMIT, result.stopReason)
        val timeout = timeouts.single()
        assertTrue(timeout > 15.seconds && timeout <= earlyStop.timeout, "Received $timeout")
    }

    @Test
    fun `an unlimited machine uses the reserve unless the queue has its own limit`() {
        val unlimited = options.copy(timeout = Duration.INFINITE, concreteExecutionTimeout = Duration.INFINITE)
        val capped = unlimited.copy(concreteExecutionTotalTimeout = 10.seconds)
        val timeouts = mutableListOf<Duration>()
        val recorder = UConcreteExecutor<TestState> { _, timeout -> timeouts += timeout }

        TestMachine(unlimited).execute(queue(state()), recorder)
        TestMachine(capped).execute(queue(state()), recorder)

        val (defaultTimeout, explicitTimeout) = timeouts
        assertTrue(defaultTimeout.isPositive() && defaultTimeout <= 5.seconds)
        assertTrue(explicitTimeout > 5.seconds && explicitTimeout <= 10.seconds)
    }

    @Test
    fun `the strategy configures both pending inputs once after the observers stop`() {
        val machine = TestMachine(options.copy(forkLimit = 0UL))
        val first = state()
        val selector = queue(first, state())
        val results = mutableListOf<UMachineRunResult>()
        val timeouts = mutableListOf<Duration>()
        val recorder = UConcreteExecutor<TestState> { _, timeout -> timeouts += timeout }
        val strategy = UConcreteExecutionStrategy { result, remaining, configuration ->
            assertTrue(machine.stopped)
            assertSame(first, selector.peek())
            assertTrue(remaining.isPositive() && remaining <= configuration.timeout)
            results += result
            ConcreteExecutionOptions(timeout = 1.seconds, totalTimeout = remaining)
        }

        val result = machine.execute(selector, recorder, strategy)

        assertEquals(UMachineStopReason.FORK_LIMIT, result.stopReason)
        assertEquals(expected = listOf(result), actual = results)
        assertEquals(expected = listOf(1.seconds, 1.seconds), actual = timeouts)
    }

    @Test
    fun `a strategy can decline replay without consuming the queue`() {
        val first = state()
        val selector = queue(first)
        val machine = TestMachine(options)
        val strategy = UConcreteExecutionStrategy { _, _, configuration ->
            ConcreteExecutionOptions(timeout = configuration.concreteExecutionTimeout, totalTimeout = Duration.ZERO)
        }

        machine.execute(selector, executor, strategy)

        assertSame(first, selector.peek())
        assertTrue(executed.isEmpty())
    }

    @Test
    fun `fork limit hands off both pending states after symbolic observers stop`() {
        val root = state()
        val sibling = state()
        val selector = queue(root)
        val machine = TestMachine(options.copy(forkLimit = 1UL))
        val stoppedAtExecution = mutableListOf<Boolean>()
        val recorder = UConcreteExecutor<TestState> { state, _ ->
            stoppedAtExecution += machine.stopped
            executed += state
        }

        val result = machine.execute(selector, recorder) {
            StepResult(forkedStates = sequenceOf(sibling), originalStateAlive = true)
        }

        assertEquals(UMachineStopReason.FORK_LIMIT, result.stopReason)
        assertEquals(expected = 1UL, actual = result.generatedForks)
        assertEquals(expected = listOf(root, sibling), actual = executed)
        assertTrue(stoppedAtExecution.all { it })
        assertTrue(machine.terminated.isEmpty())
        assertTrue(selector.isEmpty())
    }

    @Test
    fun `ordinary stop skips states without models and preserves the stop reason`() {
        val pending = state()
        val selector = queue(state(hasModel = false), pending)
        val machine = TestMachine(options)

        val result = machine.execute(selector, executor)

        assertEquals(UMachineStopReason.STOPPED, result.stopReason)
        assertEquals(expected = listOf(pending), actual = executed)
        assertTrue(machine.terminated.isEmpty())
        assertTrue(selector.isEmpty())
    }

    @Test
    fun `exhaustion never starts a drain`() {
        val root = state()
        val selector = object : UPathSelector<TestState> by queue(root) {
            override fun drain(): Sequence<TestState> = error("No pending states after exhaustion")
        }
        val machine = TestMachine(options)

        val result = machine.execute(selector, executor) {
            StepResult(forkedStates = emptySequence(), originalStateAlive = false)
        }

        assertEquals(UMachineStopReason.EXHAUSTED, result.stopReason)
        assertEquals(expected = listOf(root), actual = machine.terminated)
        assertTrue(executed.isEmpty())
    }

    @Test
    fun `no executor leaves the queue untouched`() {
        val root = state()
        val selector = queue(root)
        val machine = TestMachine(options)

        machine.execute(selector, concreteExecutor = null)

        assertSame(root, selector.peek())
    }

    @Test
    fun `disabled execution or a spent budget leaves the queue untouched`() {
        val unexpected = UConcreteExecutionStrategy { _, _, _ -> error("Replay is disabled") }
        val configurations = listOf(
            options.copy(executeRemainingStates = false),
            options.copy(concreteExecutionTimeout = Duration.ZERO),
            options.copy(concreteExecutionTotalTimeout = Duration.ZERO),
            options.copy(timeout = Duration.ZERO),
        )
        for (configuration in configurations) {
            val root = state()
            val selector = queue(root)
            val machine = TestMachine(configuration)

            machine.execute(selector, executor, unexpected)

            assertEquals(configuration, configuration.forSymbolicExecution(executor))
            assertSame(root, selector.peek())
            assertTrue(executed.isEmpty())
        }
    }

    @Test
    fun `escaping step failure stops observers without handing off pending states`() {
        val root = state()
        val selector = queue(root)
        val machine = TestMachine(options.copy(throwExceptionOnStepFailure = true))
        val failure = IllegalStateException("Symbolic step failed")

        val thrown = assertFailsWith<IllegalStateException> {
            machine.execute(selector, executor) { throw failure }
        }

        assertSame(failure, thrown)
        assertTrue(machine.stopped)
        assertSame(root, selector.peek())
        assertTrue(executed.isEmpty())
    }

    @Test
    fun `executor cancellation propagates and leaves the rest of the queue available`() {
        val second = state()
        val selector = queue(state(), second)
        val machine = TestMachine(options)
        val cancelled = UConcreteExecutor<TestState> { _, _ ->
            throw CancellationException("Replay cancelled")
        }

        assertFailsWith<CancellationException> { machine.execute(selector, cancelled) }

        assertTrue(machine.stopped)
        assertSame(second, selector.peek())
    }

    @Test
    @Timeout(value = 10)
    fun `a per-state timeout cancels the stalled execution and allows the next one`() {
        val first = state()
        val second = state()
        val selector = queue(first, second)
        val budget = 150.milliseconds
        val machine = TestMachine(options.copy(concreteExecutionTimeout = budget))
        val timeouts = mutableListOf<Duration>()
        val stalled = UConcreteExecutor<TestState> { state, timeout ->
            executed += state
            timeouts += timeout
            if (state === first) awaitCancellation()
        }

        machine.execute(selector, stalled, unlimitedStrategy)

        assertEquals(expected = listOf(first, second), actual = executed)
        assertEquals(expected = listOf(budget, budget), actual = timeouts)
        assertTrue(selector.isEmpty())
    }

    @Test
    @Timeout(value = 10)
    fun `the machine deadline and explicit queue limit hold even for an unlimited strategy`() {
        val budget = 350.milliseconds
        val configurations = listOf(
            options.copy(concreteExecutionTotalTimeout = budget),
            options.copy(timeout = budget),
        )
        for (configuration in configurations) {
            val first = state()
            val second = state()
            val selector = queue(first, second)
            val machine = TestMachine(configuration)
            val started = mutableListOf<TestState>()
            val stalled = UConcreteExecutor<TestState> { state, timeout ->
                started += state
                assertTrue(timeout.isPositive() && timeout <= budget)
                awaitCancellation()
            }

            machine.execute(selector, stalled, unlimitedStrategy)

            assertEquals(expected = listOf(first), actual = started)
            assertSame(second, selector.peek())
        }
    }

    private fun state(hasModel: Boolean = true): TestState {
        val state = mockk<TestState>()
        every { state.models } returns if (hasModel) listOf(mockk()) else emptyList()
        return state
    }

    private fun queue(vararg states: TestState) = BfsPathSelector<TestState>().apply {
        add(states = states.toList())
    }

    private class TestMachine(override val options: UMachineOptions) :
        UMachine<TestState>(), UMachineObserver<TestState> {
        var stopped = false
        val terminated = mutableListOf<TestState>()

        override fun onMachineStopped() {
            stopped = true
        }

        override fun onStateTerminated(state: TestState, stateReachable: Boolean) {
            terminated += state
        }

        fun execute(
            selector: UPathSelector<TestState>,
            concreteExecutor: UConcreteExecutor<TestState>?,
            strategy: UConcreteExecutionStrategy = UConcreteExecutionStrategy.Default,
            symbolicStep: (() -> StepResult<TestState>)? = null,
        ): UMachineRunResult {
            var stepped = false
            val interpreter = object : UInterpreter<TestState>() {
                override fun step(state: TestState): StepResult<TestState> {
                    stepped = true
                    return checkNotNull(symbolicStep).invoke()
                }
            }

            return run(
                interpreter = interpreter,
                pathSelector = selector,
                observer = this,
                isStateTerminated = { false },
                stopStrategy = StopStrategy { symbolicStep == null || stepped },
                concreteExecutor = concreteExecutor,
                concreteExecutionStrategy = strategy,
            )
        }

        override fun close() = Unit
    }
}
