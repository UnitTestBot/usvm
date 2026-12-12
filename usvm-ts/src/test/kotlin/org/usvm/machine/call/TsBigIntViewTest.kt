package org.usvm.machine.call

import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.loadEtsFileAutoConvert
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.function.Executable
import org.junit.jupiter.api.io.TempDir
import org.usvm.SolverType
import org.usvm.StateCollectionStrategy
import org.usvm.UMachineOptions
import org.usvm.api.TsTest
import org.usvm.api.TsTestValue
import org.usvm.machine.TsAnalysisStopReason
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.util.TsTestResolver
import org.usvm.util.assertNodeReplay
import org.usvm.util.getResourcePath
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TsBigIntViewTest {
    @TempDir
    lateinit var directory: Path

    private val source = getResourcePath("/models/BigIntView.ts")
    private val scene = loadScene(source)
    private val machineOptions = UMachineOptions(
        stateCollectionStrategy = StateCollectionStrategy.ALL,
        solverType = SolverType.YICES,
        stopOnCoverage = 0,
        timeout = 30.seconds,
        exceptionsPropagation = true,
        throwExceptionOnStepFailure = true,
    )

    private val owner = scene.projectClasses.single { it.name == "BigIntView" }
    private val tsOptions = TsOptions(eraseTypeAssertions = true, boundedBigIntInputs = true)

    @Test
    fun `concrete words and arithmetic agree with Node`() {
        val expected = listOf(
            "arithmetic", "signed", "floats", "updates", "shifts", "conversions", "compareNumbers",
            "shadowed", "shadowedCapture", "capturedGlobal", "capturedTypeof", "savedIdentity", "savedCall",
            "savedDynamicCall", "userView", "tuple", "splitAndAlign",
        )
        val cases = buildMap {
            put("read", TsTestValue.TsBigInt(value = "9223372036854775809"))
            for (name in expected) {
                put(name, TsTestValue.TsBoolean(value = true))
            }
        }
        val invocations = mutableListOf<String>()

        machine().use { machine ->
            val checks = cases.map { (name, result) ->
                Executable {
                    val tests = machine.analyze(name)

                    assertEquals(listOf(result), tests.map { it.returnValue }, name)
                    invocations += tests.single().invocation()
                }
            }

            assertAll(checks)
        }

        replay(name = "concrete", invocations = invocations)
    }

    @Test
    fun `solver witnesses preserve signed inputs and endian branches in Node`() {
        val invocations = mutableListOf<String>()
        for (solver in listOf(SolverType.YICES, SolverType.Z3)) {
            machine(solver).use { machine ->
                val endian = machine.analyze(name = "endian")
                val fromInput = machine.analyze(name = "fromInput")
                val shifts = machine.analyze(name = "shiftInput")

                val words = setOf("-9223372036854775809", "129")
                assertEquals(words, endian.map { (it.returnValue as TsTestValue.TsBigInt).value }.toSet())
                val matched = fromInput.single { it.returnValue == TsTestValue.TsBoolean(value = true) }
                assertEquals(TsTestValue.TsBigInt(value = "9007199254740993"), matched.before.parameters.single())
                assertTrue(fromInput.any { it.returnValue == TsTestValue.TsBoolean(value = false) })

                val results = shifts.map { (it.returnValue as TsTestValue.TsBigInt).value }.toSet()
                assertEquals(setOf("0", "2", "4", "8"), results)

                invocations += (endian + fromInput + shifts).map { it.invocation() }
            }
        }

        replay(name = "symbolic", invocations = invocations)
    }

    @Test
    fun `invalid operations raise the same exception as Node`() {
        val cases = mapOf(
            "pastEnd" to "RangeError",
            "fraction" to "RangeError",
            "divisionByZero" to "RangeError",
            "mixed" to "TypeError",
            "badOffset" to "TypeError",
            "unsignedShift" to "TypeError",
            "infinite" to "RangeError",
            "rethrowDivisionByZero" to "RangeError",
        )
        val invocations = mutableListOf<String>()

        machine().use { machine ->
            val checks = cases.map { (name, error) ->
                Executable {
                    val result = machine.analyze(name).single().returnValue

                    val expected = TsTestValue.TsClass(name = error, properties = emptyMap())
                    assertEquals(TsTestValue.TsException.ObjectException(expected), result, name)
                    invocations += "assert.throws(() => BigIntView.$name(), $error)"
                }
            }

            assertAll(checks)
        }

        replay(name = "exceptions", invocations = invocations)
    }

    @Test
    fun `default cast constraints preserve bigint and stop unsupported targets`() {
        val unsupported = owner.methods.single { it.name == "unsupportedCast" }

        val witness = TsMachine(scene = scene, options = machineOptions, tsOptions = TsOptions()).use { machine ->
            val cast = machine.analyze(name = "bigintCast").single()
            val result = machine.analyzeWithMetadata(listOf(unsupported))

            assertEquals(TsTestValue.TsBigInt(value = "1"), cast.returnValue)
            assertTrue(result.states.isEmpty())
            assertFalse(result.engineFailed)
            assertTrue(result.unsupportedPaths.any { "BigInt type assertion" in it })
            cast
        }

        replay(name = "cast", invocations = listOf(witness.invocation()))
    }

    @Test
    fun `out of domain paths produce no wrapped witness`() {
        val cases = listOf("shiftOverflow", "productOverflow", "divisionOverflow", "literalOverflow", "numberOverflow")

        machine().use { machine ->
            for (name in cases) {
                val method = owner.methods.single { it.name == name }

                val result = machine.analyzeWithMetadata(listOf(method))

                assertTrue(result.states.isEmpty(), name)
                assertFalse(result.engineFailed, name)
                assertTrue(result.unsupportedPaths.any { "outside the signed 128-bit domain" in it }, name)
            }
        }
    }

    @Test
    fun `symbolic overflow is retained alongside the in-range path`() {
        val method = owner.methods.single { it.name == "addInput" }

        val tests = machine().use { machine ->
            val result = machine.analyzeWithMetadata(listOf(method))

            assertTrue(result.unsupportedPaths.any { "outside the signed 128-bit domain" in it })
            assertFalse(result.engineFailed)
            assertEquals(1, result.states.size)
            result.states.map { TsTestResolver().resolve(method, it) }
        }

        replay(name = "overflow", invocations = tests.map { it.invocation() })
    }

    @Test
    fun `only direct bigint parameters allow the bounded opt-in`() {
        for (enabled in listOf(false, true)) {
            val options = tsOptions.copy(boundedBigIntInputs = enabled)
            val name = if (enabled) "arrayInput" else "addInput"
            val method = owner.methods.single { it.name == name }

            val result = TsMachine(scene = scene, options = machineOptions, tsOptions = options).use {
                it.analyzeWithMetadata(listOf(method))
            }

            assertTrue(result.states.isEmpty(), name)
            assertTrue(result.unsupportedPaths.any { "BigInt" in it && "input parameter" in it }, name)
            assertFalse(result.engineFailed, name)
        }
    }

    private fun machine(solver: SolverType = SolverType.YICES) =
        TsMachine(scene = scene, options = machineOptions.copy(solverType = solver), tsOptions = tsOptions)

    private fun TsMachine.analyze(name: String): List<TsTest> {
        val method = owner.methods.single { it.name == name }

        val outcome = analyzeWithMetadata(listOf(method))

        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason, name)
        assertFalse(outcome.engineFailed, name)
        assertFalse(outcome.unsupportedCall, name)
        assertTrue(outcome.unsupportedPaths.isEmpty(), "$name: ${outcome.unsupportedPaths}")
        assertTrue(outcome.states.isNotEmpty(), name)
        return outcome.states.map { TsTestResolver().resolve(method, it) }
    }

    private fun TsTest.invocation(): String {
        val input = before.parameters.joinToString { it.asJs() }
        return "assert.equal(BigIntView.${method.name}($input), ${returnValue.asJs()}, '${method.name}')"
    }

    private fun TsTestValue.asJs(): String = when (this) {
        is TsTestValue.TsBigInt -> "${value}n"
        is TsTestValue.TsBoolean -> value.toString()
        else -> error("Unexpected witness: $this")
    }

    private fun replay(name: String, invocations: List<String>) {
        val script = buildString {
            appendLine("import assert from 'node:assert/strict'")
            appendLine(source.readText())
            invocations.forEach { appendLine(it) }
        }

        assertNodeReplay(
            source = script,
            directory = directory,
            name = "bigint-$name",
            timeoutMessage = "BigInt view replay timed out in Node",
        )
    }

    private fun loadScene(path: Path): EtsScene =
        EtsScene(listOf(loadEtsFileAutoConvert(path, provider = EtsIrProvider.TS_FRONTEND)))
}
