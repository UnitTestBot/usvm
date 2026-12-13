package org.usvm.samples.invokes

import org.junit.jupiter.api.Test
import org.usvm.ConcreteExecutionOptions
import org.usvm.UConcreteExecutionStrategy
import org.usvm.UConcreteExecutor
import org.usvm.UMachineStopReason
import org.usvm.api.JcConcreteExecutor
import org.usvm.machine.JcMachine
import org.usvm.machine.extractInt
import org.usvm.machine.state.JcState
import org.usvm.samples.JavaMethodTestRunner
import org.usvm.samples.loops.Loops
import org.usvm.test.api.UTest
import org.usvm.test.api.UTestIntExpression
import org.usvm.util.JcTestResolverType
import org.usvm.util.getJcMethodByName
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal class PendingConcreteExecutionTest : JavaMethodTestRunner() {
    override val resolverType = JcTestResolverType.CONCRETE_EXECUTOR

    @Test
    fun pendingReplayUsesTheEntryPointEvenInsideACallee() {
        val method = cp.getJcMethodByName(StaticInvokeExample::maxForThree)
        val tests = mutableListOf<UTest>()
        var entryArgument: Int? = null
        val adapter = JcConcreteExecutor { _, test, _ -> tests += test }
        val executor = UConcreteExecutor<JcState> { state, timeout ->
            assertEquals(expected = "maxForTwo", actual = state.callStack.lastMethod().name)

            // The callee initially receives the same first argument. Overwrite its local copy.
            val sort = state.ctx.integerSort
            val input = state.models.first().stack.readRegister(index = 0, sort = sort)
            val value = requireNotNull(extractInt(input))
            entryArgument = value
            state.memory.stack.writeRegister(index = 0, value = state.ctx.mkBv(value.inv(), sort))

            adapter.execute(state, timeout)
        }

        // Enter maxForThree, resolve its static call and enter maxForTwo.
        val limited = options.copy(stepLimit = 3uL)

        val states = JcMachine(cp, limited, concreteExecutor = executor).use { machine ->
            machine.analyze(method.method)
        }

        assertTrue(states.isEmpty())

        val call = tests.single().callMethodExpression
        assertEquals(method.method, call.method)
        assertEquals(expected = 3, actual = call.args.size)
        assertEquals(entryArgument, (call.args.first() as UTestIntExpression).value)
    }

    @Test
    fun stepLimitPassesTheReplayBudgetToTheConcreteRunner() {
        val method = cp.getJcMethodByName(Loops::loopWithConcreteBound)
        val limited = options.copy(stepLimit = 0uL)
        val timeouts = mutableListOf<Duration>()
        val executor = JcConcreteExecutor { _, _, timeout -> timeouts += timeout }
        val strategy = UConcreteExecutionStrategy { result, _, configuration ->
            assertEquals(UMachineStopReason.STOPPED, result.stopReason)
            ConcreteExecutionOptions(timeout = configuration.concreteExecutionTimeout, totalTimeout = 1.seconds)
        }

        JcMachine(cp, limited, concreteExecutor = executor, concreteExecutionStrategy = strategy).use { machine ->
            machine.analyze(method.method)
        }

        val timeout = timeouts.single()
        assertTrue(timeout.isPositive() && timeout <= 1.seconds)
    }

    @Test
    fun concreteRunnerExecutesThePendingInputWithoutASymbolicResult() {
        val limited = options.copy(stepLimit = 0uL)

        val tests = runner(Loops::loopWithConcreteBound, limited)

        assertEquals(expected = 45, actual = tests.single().result.getOrThrow())
    }
}
