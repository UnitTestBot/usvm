package org.usvm.samples.types

import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.loadEtsFileAutoConvert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.usvm.StateCollectionStrategy
import org.usvm.UMachineOptions
import org.usvm.api.TsTest
import org.usvm.api.TsTestValue
import org.usvm.machine.TsAnalysisStopReason
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import org.usvm.util.assertNodeReplay
import org.usvm.util.getResourcePath
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Uint8Constructor : TsMethodTestRunner() {
    override val tsOptions = TsOptions(eraseTypeAssertions = true)
    private val sample = "/samples/types/Uint8Constructor.ts"
    private val source = getResourcePath(sample)
    override val scene = EtsScene(listOf(loadEtsFileAutoConvert(source, provider = EtsIrProvider.TS_FRONTEND)))

    // The default test runner uses compatibility dispatch, bypassing the semantic model catalog.
    override val runner: (EtsMethod, UMachineOptions) -> List<TsTest> = { method, settings ->
        val exhaustive = settings.copy(
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            stopOnCoverage = 0,
            exceptionsPropagation = true,
            throwExceptionOnStepFailure = true,
        )
        TsMachine(scene = scene, options = exhaustive, tsOptions = tsOptions).use { machine ->
            val result = machine.analyzeWithMetadata(methods = listOf(method))

            assertEquals(TsAnalysisStopReason.EXHAUSTED, result.stopReason)
            assertFalse(result.engineFailed)
            assertFalse(result.unsupportedCall)
            assertTrue(result.unsupportedPaths.isEmpty(), result.unsupportedPaths.toString())
            result.states.map { TsTestResolver().resolve(method, it) }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["localAlias", "parameter", "defaultValue", "shadowed", "typedShadow", "negative", "captured", "capturedShadow"])
    fun `evaluated constructors preserve storage and identity`(name: String) {
        discoverProperties<TsTestValue.TsBoolean>(
            method = getMethod(name),
            { it.value },
            invariants = arrayOf({ it.value }),
        )
    }

    @Test
    fun `the selected constructor controls the new receiver even at one call site`() {
        discoverProperties<TsTestValue.TsBoolean, TsTestValue.TsBoolean>(
            method = getMethod("selected"),
            { native, result -> native.value && result.value },
            { native, result -> !native.value && !result.value },
            invariants = arrayOf({ native, result -> native.value == result.value }),
        )
    }

    @Test
    fun `native prototype access cannot return an invented value`() {
        val method = getMethod("prototypeAccess")

        val outcome = TsMachine(scene, options, tsOptions).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(method))
        }

        assertFalse(outcome.engineFailed)
        assertTrue(outcome.states.isEmpty())
        assertTrue(outcome.unsupportedPaths.any { "Uint8Array.prototype" in it })
    }

    @Test
    fun `oversized allocation cannot produce a fabricated result`() {
        val method = getMethod("oversized")

        val outcome = TsMachine(scene, options, tsOptions).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(method))
        }

        assertFalse(outcome.engineFailed)
        assertTrue(outcome.states.isEmpty())
        assertTrue(outcome.unsupportedCall)
    }

    @Test
    fun `captured wide constructors cannot allocate byte arrays`() {
        val method = getMethod("wide")

        val outcome = TsMachine(scene, options, tsOptions).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(method))
        }

        assertFalse(outcome.engineFailed)
        assertTrue(outcome.states.isEmpty())
        assertTrue(outcome.unsupportedPaths.any { "Uint16Array" in it })
    }

    @Test
    fun `Node confirms the constructor cases`(@TempDir directory: Path) {
        val assertions = """
            const sample = new Uint8Constructor();
            for (const method of ["localAlias", "parameter", "defaultValue", "shadowed", "typedShadow", "negative", "captured", "capturedShadow"]) {
                if (!sample[method]()) throw new Error(method);
            }
            if (!sample.selected(true) || sample.selected(false)) throw new Error("selected");
            if (sample.wide()) throw new Error("wide");
            if (!sample.prototypeAccess()) throw new Error("prototype");
            if (sample.oversized() !== 257) throw new Error("oversized");
        """.trimIndent()

        assertNodeReplay(
            source = source.readText() + "\n" + assertions,
            directory = directory,
            name = "uint8-constructor",
            timeoutMessage = "Uint8Array constructor replay timed out",
        )
    }
}
