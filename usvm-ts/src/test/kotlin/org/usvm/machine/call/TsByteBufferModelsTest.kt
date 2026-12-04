package org.usvm.machine.call

import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.loadEtsFileAutoConvert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.usvm.StateCollectionStrategy
import org.usvm.UMachineOptions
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
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class TsByteBufferModelsTest {
    @TempDir
    lateinit var directory: Path

    private val source = getResourcePath("/models/ByteBufferContract.ts")
    private val scene = loadScene(source)
    private val machineOptions = UMachineOptions(
        stateCollectionStrategy = StateCollectionStrategy.ALL,
        stopOnCoverage = 0,
        timeout = 30.seconds,
        exceptionsPropagation = true,
        throwExceptionOnStepFailure = true,
    )

    @Test
    fun `source calculations preserve bytes aliasing bounds and endian`() {
        val owner = scene.projectClasses.single { it.name == "ByteBufferContract" }
        val options = TsOptions(eraseTypeAssertions = true)
        TsMachine(scene = scene, options = machineOptions, tsOptions = options).use { machine ->
            for (name in listOf("identity", "rejectInvalid", "deleteInheritedMethod", "smallIntegers", "floatBits")) {
                val method = owner.methods.single { it.name == name }
                val outcome = machine.analyzeWithOutcome(listOf(method))
                val results = outcome.states.map { TsTestResolver().resolve(method, it).returnValue }

                assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason, name)
                assertTrue(outcome.unsupportedPaths.isEmpty(), outcome.unsupportedPaths.toString())
                assertEquals(listOf(TsTestValue.TsString("ok")), results, name)
            }
        }
    }

    @Test
    fun `unmodeled calls invalidate old buffer aliases after another allocation`() {
        val escape = loadScene(getResourcePath("/models/ByteEpochProbe.ts"))
        val owner = escape.projectClasses.single { it.name == "ByteEpochProbe" }
        val method = owner.methods.single { it.name == "invalidated" }
        val options = TsOptions(unknownCallFallback = TsResidualCallPolicy.FRESH_SYMBOLIC_RETURN)
        TsMachine(scene = escape, options = machineOptions, tsOptions = options).use { machine ->
            val outcome = machine.analyzeWithOutcome(listOf(method))

            assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
            val invalidated = outcome.unsupportedPaths.any { "Byte buffer escaped" in it }
            assertTrue(invalidated, outcome.unsupportedPaths.toString())
        }
    }

    @Test
    fun `attempted method overwrite leaves the modeled domain`() {
        val owner = scene.projectClasses.single { it.name == "ByteBufferContract" }
        val method = owner.methods.single { it.name == "shadowAndDeleteMethod" }
        val options = TsOptions(eraseTypeAssertions = true)
        TsMachine(scene = scene, options = machineOptions, tsOptions = options).use { machine ->
            val outcome = machine.analyzeWithOutcome(listOf(method))

            val stopped = outcome.unsupportedPaths.any { "Writing a modeled byte-buffer method" in it }
            assertTrue(stopped, outcome.unsupportedPaths.toString())
        }
    }

    @Test
    fun `Node agrees with the same source scenarios`() {
        val invocation = """
            const methods = [
                "identity", "rejectInvalid", "shadowAndDeleteMethod", "deleteInheritedMethod", "smallIntegers", "floatBits"
            ];
            for (const method of methods) {
                if (ByteBufferContract[method]() !== "ok") throw new Error(method);
            }
        """.trimIndent()

        assertNodeReplay(
            source = source.readText() + "\n" + invocation,
            directory = directory,
            name = "byte-buffer",
            timeoutMessage = "Byte buffer contract timed out in Node",
        )
    }

    private fun loadScene(path: Path): EtsScene =
        EtsScene(listOf(loadEtsFileAutoConvert(path, provider = EtsIrProvider.TS_FRONTEND)))
}
