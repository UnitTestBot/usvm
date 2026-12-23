package org.usvm.machine.call

import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.loadEtsFileAutoConvert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.usvm.StateCollectionStrategy
import org.usvm.UMachineOptions
import org.usvm.api.TsTest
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
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class TsPrimitiveStringMethodsTest : TsMethodTestRunner() {
    @TempDir
    lateinit var directory: Path

    private val source = getResourcePath("/models/PrimitiveStringMethods.ts")
    override val scene = EtsScene(listOf(loadEtsFileAutoConvert(source, provider = EtsIrProvider.TS_FRONTEND)))
    override val tsOptions = TsOptions(eraseTypeAssertions = true)
    override val runner: (EtsMethod, UMachineOptions) -> List<TsTest> = { method, machineOptions ->
        TsMachine(scene = scene, options = machineOptions, tsOptions = tsOptions).use { machine ->
            val analysis = machine.analyzeWithOutcome(listOf(method))

            assertTrue(analysis.unsupportedPaths.isEmpty(), analysis.unsupportedPaths.toString())
            analysis.states.map { state -> TsTestResolver().resolve(method, state) }
        }
    }

    init {
        options = options.copy(
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            stopOnCoverage = 0,
            timeout = 30.seconds,
            throwExceptionOnStepFailure = true,
        )
    }

    @Test
    fun `format symbolic safe integers in decimal and hexadecimal`() {
        val hex = getMethod("hex", className = "PrimitiveStringMethods")
        discoverProperties<TsTestValue.TsNumber, TsTestValue.TsString>(
            method = hex,
            { value, result -> value.number == 255.0 && result.value == "ff" },
            { value, result -> value.number == -16.0 && result.value == "-10" },
            { value, result -> value.number == 9_007_199_254_740_991.0 && result.value == "1fffffffffffff" },
            invariants = arrayOf({ value, result ->
                val expected = when (value.number) {
                    0.0 -> "0"
                    255.0 -> "ff"
                    -16.0 -> "-10"
                    9_007_199_254_740_991.0 -> "1fffffffffffff"
                    else -> ""
                }
                result.value == expected
            }),
        )

        val decimal = getMethod("decimal", className = "PrimitiveStringMethods")
        discoverProperties<TsTestValue.TsNumber, TsTestValue.TsString>(
            method = decimal,
            { value, result -> value.number == 42.0 && result.value == "42" },
            { value, result -> value.number == -123.0 && result.value == "-123" },
            { value, result -> value.number == 9_007_199_254_740_991.0 && result.value == "9007199254740991" },
            invariants = arrayOf({ value, result ->
                val expected = when (value.number) {
                    42.0 -> "42"
                    -123.0 -> "-123"
                    9_007_199_254_740_991.0 -> "9007199254740991"
                    else -> ""
                }
                result.value == expected
            }),
        )
    }

    @Test
    fun `preserve special numbers UTF-16 padding and project dispatch`() {
        val methods = mapOf("literals" to "ok", "padding" to "ok", "projectMethod" to "from project")
        for ((name, expected) in methods) {
            val method = getMethod(name, className = "PrimitiveStringMethods")

            discoverProperties<TsTestValue.TsString>(
                method = method,
                { result -> result.value == expected },
                invariants = arrayOf({ result -> result.value == expected }),
            )
        }

        val string = getMethod("backingIdentity", className = "PrimitiveStringMethods")
        discoverProperties<TsTestValue.TsString, TsTestValue.TsString>(
            method = string,
            { input, output -> input.value == output.value },
            invariants = arrayOf({ input, output -> input.value == output.value }),
        )
    }

    @Test
    fun `leave radices outside the admitted domain to normal fallback`() {
        val method = getMethod("radix36", className = "PrimitiveStringMethods")
        val outcomes = mutableListOf<TsUnknownCallOutcome>()
        val observer = object : TsInterpreterObserver {
            override fun onUnknownCall(event: TsUnknownCallEvent) {
                if (event.callee.name == "toString") outcomes += event.outcome
            }
        }

        TsMachine(scene = scene, options = options, tsOptions = tsOptions, observer = observer).use { machine ->
            machine.analyzeWithOutcome(listOf(method))
        }

        assertEquals(listOf(TsUnknownCallOutcome.PATH_STOPPED), outcomes)
    }

    @Test
    fun `validate the same contract against native Node`() {
        val invocation = """
            const methods = PrimitiveStringMethods;
            if (methods.hex(255) !== "ff" || methods.hex(-16) !== "-10") throw new Error("hex");
            if (methods.decimal(9007199254740991) !== "9007199254740991") throw new Error("decimal");
            if (methods.literals() !== "ok" || methods.padding() !== "ok") throw new Error("literals");
            if (methods.backingIdentity("Ñµ😀") !== "Ñµ😀") throw new Error("identity");
            if (methods.projectMethod() !== "from project") throw new Error("project override");
            if (methods.radix36(35) !== "z") throw new Error("radix 36");
            if (methods.rejected(255) !== "range error") throw new Error("radix error");
        """.trimIndent()

        assertNodeReplay(
            source = source.readText() + "\n" + invocation,
            directory = directory,
            name = "primitive-string-methods",
            timeoutMessage = "Primitive string contract timed out in Node",
        )
    }
}
