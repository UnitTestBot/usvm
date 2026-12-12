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
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import org.usvm.util.assertNodeReplay
import org.usvm.util.getResourcePath
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Int32ArrayFrom : TsMethodTestRunner() {
    private val sample = "/samples/types/Int32ArrayFrom.ts"
    private val source = getResourcePath(sample)
    override val scene = EtsScene(listOf(loadEtsFileAutoConvert(source, provider = EtsIrProvider.TS_FRONTEND)))

    // The default test runner uses compatibility dispatch, bypassing the semantic model catalog.
    override val runner: (EtsMethod, UMachineOptions) -> List<TsTest> = { method, settings ->
        val exhaustive = settings.copy(stateCollectionStrategy = StateCollectionStrategy.ALL, stopOnCoverage = 0)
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
    @ValueSource(strings = ["signed", "independent", "sharedBuffer", "empty", "shadowed"])
    fun `numeric copies and local bindings agree with JavaScript`(name: String) {
        discoverProperties<TsTestValue.TsBoolean>(
            method = getMethod(name),
            { it.value },
            invariants = arrayOf({ it.value }),
        )
    }

    @Test
    fun `a finite lookup compares the word with each copied element`() {
        val words = listOf(0x07c94, 0x085bc, 0x09a99)

        discoverProperties<TsTestValue.TsNumber, TsTestValue.TsNumber>(
            method = getMethod("lookup"),
            { _, result -> result.number == 7.0 },
            { _, result -> result.number == 8.0 },
            { _, result -> result.number == 9.0 },
            { _, result -> result.number == -1.0 },
            invariants = arrayOf({ word, result ->
                val index = words.indexOfFirst { it.toDouble() == word.number }
                val expected = if (index < 0) -1.0 else index + 7.0
                result.number == expected
            }),
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["withMapper", "sparse", "oversized"])
    fun `unsupported forms cannot yield an invented lookup result`(name: String) {
        val method = getMethod(name)

        val outcome = TsMachine(scene, options, tsOptions).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(method))
        }

        assertFalse(outcome.engineFailed)
        assertTrue(outcome.states.isEmpty())
        assertTrue(outcome.unsupportedCall)
    }

    @Test
    fun `Node executes the same boundary and lookup examples`(@TempDir directory: Path) {
        val assertions = """
            const sample = new Int32ArrayFrom();
            for (const method of ["signed", "independent", "sharedBuffer", "empty", "shadowed"]) {
                if (!sample[method]()) throw new Error(method);
            }
            for (const [word, version] of [[0, -1], [0x07c94, 7], [0x085bc, 8], [0x09a99, 9]]) {
                if (sample.lookup(word) !== version) throw new Error(String(word));
            }
        """.trimIndent()

        assertNodeReplay(
            source = source.readText() + "\n" + assertions,
            directory = directory,
            name = "int32-from",
            timeoutMessage = "Int32Array.from replay timed out",
        )
    }
}
