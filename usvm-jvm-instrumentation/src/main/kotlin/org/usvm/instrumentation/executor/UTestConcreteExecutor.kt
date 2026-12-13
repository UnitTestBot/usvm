package org.usvm.instrumentation.executor

import com.jetbrains.rd.util.lifetime.LifetimeDefinition
import com.jetbrains.rd.util.lifetime.isAlive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.jacodb.api.jvm.JcClasspath
import org.usvm.instrumentation.instrumentation.JcInstrumenterFactory
import org.usvm.instrumentation.testcase.api.UTestExecutionResult
import org.usvm.instrumentation.testcase.descriptor.UTestUnexpectedExecutionBuilder
import org.usvm.instrumentation.util.InstrumentationModuleConstants
import org.usvm.instrumentation.util.UTestExecutorInitException
import org.usvm.test.api.UTest
import java.io.File
import kotlin.reflect.KClass
import kotlin.time.Duration

class UTestConcreteExecutor(
    instrumentationClassFactory: KClass<out JcInstrumenterFactory<*>>,
    testingProjectClasspath: String,
    private val jcClasspath: JcClasspath,
    private val timeout: Duration
) : AutoCloseable {

    constructor(
        instrumentationClassFactory: KClass<out JcInstrumenterFactory<*>>,
        testingProjectClasspath: List<String>,
        jcClasspath: JcClasspath,
        timeout: Duration
    ) : this(instrumentationClassFactory, testingProjectClasspath.joinToString(File.pathSeparator), jcClasspath, timeout)

    private val lifetime = LifetimeDefinition()

    private val instrumentationProcessRunner =
        InstrumentationProcessRunner(testingProjectClasspath, jcClasspath, instrumentationClassFactory)
    private val uTestUnexpectedExecutionBuilder = UTestUnexpectedExecutionBuilder(jcClasspath)

    suspend fun ensureRunnerAlive() {
        check(lifetime.isAlive) { "Executor already closed" }

        var lastFailure: Exception? = null
        for (i in 0..InstrumentationModuleConstants.triesToRecreateExecutorRdProcess) {
            if (instrumentationProcessRunner.isAlive()) {
                return
            }
            try {
                instrumentationProcessRunner.init(lifetime)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastFailure = e
            }
        }

        if (!instrumentationProcessRunner.isAlive()) {
            throw UTestExecutorInitException().apply { initCause(lastFailure) }
        }
    }

    fun executeSync(uTest: UTest): UTestExecutionResult {
        return try {
            instrumentationProcessRunner.executeUTestSync(uTest, timeout)
        } catch (e: Exception) {
            uTestUnexpectedExecutionBuilder.build(e)
        }
    }

    suspend fun executeAsync(uTest: UTest): UTestExecutionResult = executeAsync(uTest, timeout)

    /** The RPC is bounded by both timeouts. Caller cancellation also covers worker startup. */
    suspend fun executeAsync(uTest: UTest, timeout: Duration): UTestExecutionResult {
        ensureRunnerAlive()
        return try {
            withTimeout(minOf(timeout, this.timeout)) {
                instrumentationProcessRunner.executeUTestAsync(uTest)
            }
        } catch (e: TimeoutCancellationException) {
            instrumentationProcessRunner.destroy()
            // Preserve a caller's timeout. Only our own timeout is an execution result.
            currentCoroutineContext().ensureActive()
            uTestUnexpectedExecutionBuilder.build(e)
        } catch (e: CancellationException) {
            instrumentationProcessRunner.destroy()
            throw e
        } catch (e: Exception) {
            uTestUnexpectedExecutionBuilder.build(e)
        }
    }

    override fun close() {
        lifetime.terminate()
    }

}
