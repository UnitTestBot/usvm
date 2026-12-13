package org.usvm.util

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import org.jacodb.api.jvm.JcClasspath
import org.jacodb.api.jvm.JcTypedMethod
import org.jacodb.api.jvm.LocationType
import org.jacodb.impl.fs.BuildFolderLocation
import org.jacodb.impl.fs.JarLocation
import org.usvm.api.JcConcreteExecutor
import org.usvm.api.JcCoverage
import org.usvm.api.JcParametersState
import org.usvm.api.JcTest
import org.usvm.api.StaticFieldValue
import org.usvm.api.createUTest
import org.usvm.api.util.JcTestResolver
import org.usvm.instrumentation.executor.UTestConcreteExecutor
import org.usvm.instrumentation.testcase.api.UTestExecutionExceptionResult
import org.usvm.instrumentation.testcase.api.UTestExecutionFailedResult
import org.usvm.instrumentation.testcase.api.UTestExecutionResult
import org.usvm.instrumentation.testcase.api.UTestExecutionSuccessResult
import org.usvm.instrumentation.testcase.descriptor.Descriptor2ValueConverter
import org.usvm.machine.state.JcState

/**
 * A class, responsible for resolving a single [JcTest] for a specific method from a symbolic state.
 *
 * Uses concrete execution
 *
 * @param classLoader a class loader to load target classes.
 */
class JcTestExecutor(
    private val classLoader: ClassLoader = ClassLoader.getSystemClassLoader(),
    val classpath: JcClasspath,
) : JcTestResolver {

    private val runner: UTestConcreteExecutor
        get() {
            if (!UTestRunner.isInitialized()) {
                val pathToJars =
                    classpath.locations
                        .filter { it is BuildFolderLocation || (it is JarLocation && it.type == LocationType.APP) }
                        .map { it.path }
                UTestRunner.initRunner(pathToJars, classpath)
            }
            return UTestRunner.runner
        }

    private val descriptor2ValueConverter = Descriptor2ValueConverter(classLoader)

    /**
     * Resolves a [JcTest] from a [method] from a [state].
     */
    override fun resolve(
        method: JcTypedMethod,
        state: JcState,
    ): JcTest {
        val uTest = createUTest(method, state)
        val execResult = runBlocking { runner.executeAsync(uTest) }

        return toJcTest(method, execResult)
    }

    fun pendingExecutor(consume: (JcTest) -> Unit) = JcConcreteExecutor { method, test, timeout ->
        // The machine bounds both worker startup and execution in the current coroutine.
        currentCoroutineContext().ensureActive()
        val result = runner.executeAsync(test, timeout)

        val executed = result is UTestExecutionSuccessResult || result is UTestExecutionExceptionResult
        if (executed) {
            val concreteTest = toJcTest(method, result)
            currentCoroutineContext().ensureActive()
            consume(concreteTest)
        }
    }

    private fun toJcTest(method: JcTypedMethod, execResult: UTestExecutionResult): JcTest {
        val before: JcParametersState
        val after: JcParametersState

        descriptor2ValueConverter.clear()
        val result =
            when (execResult) {
                is UTestExecutionSuccessResult -> {
                    val thisBeforeDescr = execResult.initialState.instanceDescriptor
                    val thisBefore = thisBeforeDescr?.let { descriptor2ValueConverter.buildObjectFromDescriptor(it) }
                    val beforeArgsDescr = execResult.initialState.argsDescriptors.map { it }
                    val argsBefore = beforeArgsDescr.let { descriptors ->
                        descriptors.map { descr ->
                            descr?.let { descriptor2ValueConverter.buildObjectFromDescriptor(it) }
                        }
                    }

                    val staticsBefore = execResult
                        .initialState
                        .statics.map { it.key to descriptor2ValueConverter.buildObjectFromDescriptor(it.value) }
                        .groupBy(keySelector = { it.first.enclosingClass }) { StaticFieldValue(it.first, it.second) }

                    before = JcParametersState(thisBefore, argsBefore, staticsBefore)

                    val thisAfterDescr = execResult.resultState.instanceDescriptor
                    val thisAfter = thisAfterDescr?.let { descriptor2ValueConverter.buildObjectFromDescriptor(it) }
                    val afterArgsDescr = execResult.resultState.argsDescriptors.map { it }
                    val argsAfter = afterArgsDescr.let { descriptors ->
                        descriptors.map { descr ->
                            descr?.let { descriptor2ValueConverter.buildObjectFromDescriptor(it) }
                        }
                    }

                    val staticsAfter = execResult
                        .resultState
                        .statics.map { it.key to descriptor2ValueConverter.buildObjectFromDescriptor(it.value) }
                        .groupBy(keySelector = { it.first.enclosingClass }) { StaticFieldValue(it.first, it.second) }

                    after = JcParametersState(thisAfter, argsAfter, staticsAfter)

                    Result.success(execResult.result?.let { descriptor2ValueConverter.buildObjectFromDescriptor(it) })
                }

                is UTestExecutionExceptionResult -> {
                    val exceptionInstance =
                        descriptor2ValueConverter.buildObjectFromDescriptor(execResult.cause) as? Throwable
                            ?: error("Exception building error")
                    val thisBeforeDescr = execResult.initialState.instanceDescriptor
                    val thisBefore = thisBeforeDescr?.let { descriptor2ValueConverter.buildObjectFromDescriptor(it) }
                    val beforeArgsDescr = execResult.initialState.argsDescriptors.map { it }
                    val argsBefore = beforeArgsDescr.let { descriptors ->
                        descriptors.map { descr ->
                            descr?.let { descriptor2ValueConverter.buildObjectFromDescriptor(it) }
                        }
                    }
                    val staticsBefore = execResult
                        .initialState
                        .statics.map { it.key to descriptor2ValueConverter.buildObjectFromDescriptor(it.value) }
                        .groupBy(keySelector = { it.first.enclosingClass }) { StaticFieldValue(it.first, it.second) }


                    before = JcParametersState(thisBefore, argsBefore, staticsBefore)

                    val thisAfterDescr = execResult.resultState.instanceDescriptor
                    val thisAfter = thisAfterDescr?.let { descriptor2ValueConverter.buildObjectFromDescriptor(it) }
                    val afterArgsDescr = execResult.resultState.argsDescriptors.map { it }
                    val argsAfter = afterArgsDescr.let { descriptors ->
                        descriptors.map { descr ->
                            descr?.let { descriptor2ValueConverter.buildObjectFromDescriptor(it) }
                        }
                    }
                    val staticsAfter = execResult
                        .resultState
                        .statics.map { it.key to descriptor2ValueConverter.buildObjectFromDescriptor(it.value) }
                        .groupBy(keySelector = { it.first.enclosingClass }) { StaticFieldValue(it.first, it.second) }

                    after = JcParametersState(thisAfter, argsAfter, staticsAfter)
                    if (execResult.cause.raisedByUserCode) {
                        Result.success(exceptionInstance)
                    } else {
                        Result.failure(exceptionInstance)
                    }
                }

                is UTestExecutionFailedResult -> {
                    val exceptionInstance =
                        descriptor2ValueConverter.buildObjectFromDescriptor(execResult.cause) as? Throwable
                            ?: error("Exception building error")
                    before = emptyJcParametersState()
                    after = emptyJcParametersState()
                    if (execResult.cause.raisedByUserCode) {
                        Result.success(exceptionInstance)
                    } else {
                        Result.failure(exceptionInstance)
                    }
                }

                else -> {
                    error("No result")
                }
            }

        // TODO: extract coverage
        return JcTest(method, before, after, result, coverage = JcCoverage(emptyMap()))
    }

    private fun emptyJcParametersState() = JcParametersState(null, listOf(), emptyMap())
}
