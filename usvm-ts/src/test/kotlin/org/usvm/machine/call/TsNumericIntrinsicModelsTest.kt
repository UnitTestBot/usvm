package org.usvm.machine.call

import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.utils.DEFAULT_ARK_CLASS_NAME
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.loadEtsFileAutoConvert
import org.junit.jupiter.api.io.TempDir
import org.usvm.PathSelectionStrategy
import org.usvm.SolverType
import org.usvm.StateCollectionStrategy
import org.usvm.UMachineOptions
import org.usvm.api.TsTestValue
import org.usvm.machine.TsInterpreterObserver
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.machine.call.intrinsic.TsNumericIntrinsicModelFamily
import org.usvm.util.TsTestResolver
import org.usvm.util.assertNodeReplay
import org.usvm.util.getResourcePath
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration

class TsNumericIntrinsicModelsTest {
    private val sourceFile = loadEtsFileAutoConvert(
        getResourcePath("/models/NumericIntrinsicModels.ts"),
        provider = EtsIrProvider.TS_FRONTEND,
    )
    private val scene = EtsScene(projectFiles = listOf(sourceFile))

    @Test
    fun `primary Math models preserve binary64 special values and signed zero`() {
        val expected = linkedMapOf(
            "absNegativeZero" to numberToken(0.0),
            "absNaN" to NAN,
            "absNegativeInfinity" to numberToken(Double.POSITIVE_INFINITY),
            "minSignedZero" to numberToken(-0.0),
            "minNaN" to NAN,
            "minNoArguments" to numberToken(Double.POSITIVE_INFINITY),
            "maxSignedZero" to numberToken(0.0),
            "maxInfinity" to numberToken(Double.POSITIVE_INFINITY),
            "maxNoArguments" to numberToken(Double.NEGATIVE_INFINITY),
            "roundNegativeHalf" to numberToken(-0.0),
            "roundPositiveHalf" to numberToken(1.0),
            "roundNegativeOneHalf" to numberToken(-1.0),
            "roundNaN" to NAN,
            "ceilNegativeFraction" to numberToken(-0.0),
            "ceilInfinity" to numberToken(Double.POSITIVE_INFINITY),
            "absNoArguments" to NAN,
            "absExtraArgument" to numberToken(2.0),
        )

        val result = analyze(expected.keys.toList())

        expected.forEach { (methodName, expectedToken) ->
            val actual = assertIs<TsTestValue.TsNumber>(result.values.getValue(methodName).single()).number

            assertEquals(expectedToken, numberToken(actual), methodName)
        }
        assertEquals(expected.size, result.events.size)
        assertTrue(result.events.all { event -> event.outcome == TsUnknownCallOutcome.MODEL_APPLIED })
    }

    @Test
    fun `Number isInteger handles finite boundaries and non numbers`() {
        val expected = linkedMapOf(
            "integerPositiveZero" to true,
            "integerNegativeZero" to true,
            "integerFraction" to false,
            "integerNaN" to false,
            "integerInfinity" to false,
            "integerLargeBinary64" to true,
            "integerBoolean" to false,
            "integerNoArguments" to false,
            "integerExtraArgument" to true,
        )

        val result = analyze(expected.keys.toList())

        expected.forEach { (methodName, expectedValue) ->
            val actual = assertIs<TsTestValue.TsBoolean>(result.values.getValue(methodName).single()).value

            assertEquals(expectedValue, actual, methodName)
        }
        assertEquals(
            List(expected.size) { TsNumericIntrinsicModelFamily.NUMBER_IS_INTEGER_ID },
            result.modelIds,
        )
    }

    @Test
    fun `symbolic numeric calls use intrinsic models`() {
        val methodNames = listOf("symbolicAbs", "symbolicInteger")

        val result = analyze(methodNames)

        val absValues = result.values.getValue("symbolicAbs")
            .map { value -> assertIs<TsTestValue.TsNumber>(value).number }
        val integerValues = result.values.getValue("symbolicInteger")
            .map { value -> assertIs<TsTestValue.TsNumber>(value).number }

        assertEquals(setOf(1.0), absValues.toSet())
        assertEquals(setOf(0.0, 1.0), integerValues.toSet())
        assertEquals(
            setOf(
                TsNumericIntrinsicModelFamily.MATH_ABS_ID,
                TsNumericIntrinsicModelFamily.NUMBER_IS_INTEGER_ID,
            ),
            result.modelIds.toSet(),
        )
        assertTrue(result.events.all { event -> event.outcome == TsUnknownCallOutcome.MODEL_APPLIED })
    }

    @Test
    fun `unsupported Math domain uses residual fallback`() {
        val methodNames = listOf("unsupportedAbsDomain")

        val result = analyze(methodNames)

        assertTrue(result.values.values.all { values -> values.isEmpty() })
        assertTrue(result.modelIds.isEmpty())
        assertEquals(
            List(methodNames.size) { TsUnknownCallOutcome.PATH_STOPPED },
            result.events.map { event -> event.outcome },
        )
    }

    @Test
    fun `disabled numeric model uses configured fallback`() {
        val result = analyze(
            methodNames = listOf("absNegativeZero"),
            tsOptions = TsOptions(
                unknownCallModelSelection = TsUnknownCallModelSelection.Only(emptySet()),
                unknownCallFallback = TsResidualCallPolicy.STOP_PATH,
            ),
        )

        assertTrue(result.values.getValue("absNegativeZero").isEmpty())
        assertTrue(result.modelIds.isEmpty())
        assertEquals(listOf(TsUnknownCallOutcome.PATH_STOPPED), result.events.map { event -> event.outcome })
    }

    @Test
    fun `adjacent Math models preserve special values`() {
        val expected = linkedMapOf(
            "floorNegativeFraction" to numberToken(-2.0),
            "floorNegativeZero" to numberToken(-0.0),
            "floorInfinity" to numberToken(Double.POSITIVE_INFINITY),
            "truncNegativeFraction" to numberToken(-1.0),
            "truncNegativeSmall" to numberToken(-0.0),
            "truncNaN" to NAN,
            "sqrtFour" to numberToken(2.0),
            "sqrtNegative" to NAN,
            "sqrtNegativeZero" to numberToken(-0.0),
            "sqrtInfinity" to numberToken(Double.POSITIVE_INFINITY),
        )

        val result = analyze(expected.keys.toList())

        expected.forEach { (methodName, expectedToken) ->
            val actual = assertIs<TsTestValue.TsNumber>(result.values.getValue(methodName).single()).number

            assertEquals(expectedToken, numberToken(actual), methodName)
        }
        assertEquals(
            setOf(
                TsNumericIntrinsicModelFamily.MATH_FLOOR_ID,
                TsNumericIntrinsicModelFamily.MATH_TRUNC_ID,
                TsNumericIntrinsicModelFamily.MATH_SQRT_ID,
            ),
            result.modelIds.toSet(),
        )
    }

    @Test
    fun `adjacent Number predicates handle special and non number values`() {
        val expected = linkedMapOf(
            "finiteNumber" to true,
            "finiteNaN" to false,
            "finiteInfinity" to false,
            "finiteBoolean" to false,
            "nanNaN" to true,
            "nanNumber" to false,
            "nanBoolean" to false,
            "safeIntegerMaximum" to true,
            "safeIntegerAboveMaximum" to false,
            "safeIntegerFraction" to false,
            "safeIntegerInfinity" to false,
            "safeIntegerBoolean" to false,
        )

        val result = analyze(expected.keys.toList())

        expected.forEach { (methodName, expectedValue) ->
            val actual = assertIs<TsTestValue.TsBoolean>(result.values.getValue(methodName).single()).value

            assertEquals(expectedValue, actual, methodName)
        }
        assertEquals(
            setOf(
                TsNumericIntrinsicModelFamily.NUMBER_IS_FINITE_ID,
                TsNumericIntrinsicModelFamily.NUMBER_IS_NAN_ID,
                TsNumericIntrinsicModelFamily.NUMBER_IS_SAFE_INTEGER_ID,
            ),
            result.modelIds.toSet(),
        )
    }

    @Test
    fun `Math sign matches native JavaScript for binary64 boundaries and primitive conversions`(
        @TempDir directory: Path,
    ) {
        val names = listOf(
            "signPositiveZero", "signNegativeZero", "signNaN", "signNegativeInfinity", "signPositiveInfinity",
            "signNegativeTiny", "signPositiveTiny", "signAlias", "signBoolean", "signNull", "signUndefined",
            "signMissing", "signExtra",
        )

        val result = analyze(methodNames = names)

        assertNativeNumbers(names, result, directory, operation = "sign")
        assertEquals(List(names.size) { "ts.math.sign" }, result.modelIds)
    }

    @Test
    fun `Math sign preserves all five symbolic classes including signed zeros and NaN`() {
        val result = analyze(methodNames = listOf("signSymbolic", "signTerrain"))

        val signs = result.values.getValue("signSymbolic").map { assertIs<TsTestValue.TsNumber>(it).number }
        val terrain = result.values.getValue("signTerrain").map { assertIs<TsTestValue.TsNumber>(it).number }
        assertEquals(setOf(-2.0, -1.0, 1.0, 2.0, 9.0), signs.toSet())
        assertTrue(terrain.containsAll(listOf(-2.0, 2.0, 8.0)))
        assertEquals(setOf("ts.math.sign"), result.modelIds.toSet())
    }

    @Test
    fun `Math sign leaves project receivers and overwritten methods alone`() {
        val shadows = analyze(methodNames = listOf("signLocalShadow", "signParameterShadow"))
        val changed = analyze(methodNames = listOf("signReplaced", "signDeleted"))
        val local = shadows.values.getValue("signLocalShadow").single()
        val parameter = shadows.values.getValue("signParameterShadow").single()

        assertTrue(shadows.modelIds.isEmpty())
        assertTrue(changed.modelIds.isEmpty())
        assertEquals(19.0, assertIs<TsTestValue.TsNumber>(local).number)
        assertEquals(17.0, assertIs<TsTestValue.TsNumber>(parameter).number)
    }

    @Test
    fun `Math sign does not invent object conversion or bypass model selection`() {
        val options = TsOptions(
            unknownCallModelSelection = TsUnknownCallModelSelection.Only(emptySet()),
            unknownCallFallback = TsResidualCallPolicy.STOP_PATH,
        )

        val disabled = analyze(methodNames = listOf("signPositiveTiny"), tsOptions = options)
        val method = method(name = "signRecord")
        val control = machineOptions.copy(throwExceptionOnStepFailure = false)
        val outcome = TsMachine(scene = scene, options = control, tsOptions = TsOptions()).use { machine ->
            machine.analyzeWithOutcome(methods = listOf(method))
        }

        assertTrue(disabled.values.getValue("signPositiveTiny").isEmpty())
        assertTrue(disabled.modelIds.isEmpty())
        assertTrue(outcome.states.isEmpty())
        assertTrue(outcome.unsupportedPaths.any { "Numeric conversion" in it })
    }

    @Test
    fun `Math pow matches Node for exact powers of two and consumed primitive arguments`(
        @TempDir directory: Path,
    ) {
        val names = listOf(
            "powRecoveryFactor",
            "powAlias",
            "powNegativeZero",
            "powSmallest",
            "powLargest",
            "powBoolean",
            "powNull",
            "powExtra",
        )

        val result = analyze(methodNames = names)

        assertNativeNumbers(names, result, directory, operation = "pow")
        assertEquals(List(names.size) { "ts.math.pow" }, result.modelIds)
    }

    @Test
    fun `Math pow leaves unsupported powers to the configured residual policy`() {
        val names = listOf(
            "powOtherBase",
            "powFractional",
            "powOverflow",
            "powUnderflow",
            "powNaN",
            "powMissing",
            "powSymbolic",
        )
        val options = TsOptions(
            unknownCallModelSelection = TsUnknownCallModelSelection.Only(emptySet()),
            unknownCallFallback = TsResidualCallPolicy.STOP_PATH,
        )

        val unsupported = analyze(methodNames = names)
        val disabled = analyze(methodNames = listOf("powRecoveryFactor"), tsOptions = options)

        assertTrue(unsupported.values.values.all { it.isEmpty() })
        assertTrue(unsupported.modelIds.isEmpty())
        assertEquals(List(names.size) { TsUnknownCallOutcome.PATH_STOPPED }, unsupported.events.map { it.outcome })
        assertTrue(disabled.values.getValue("powRecoveryFactor").isEmpty())
        assertTrue(disabled.modelIds.isEmpty())
    }

    @Test
    fun `Math pow respects project receivers and changes to the native property`() {
        val shadows = analyze(methodNames = listOf("powLocalShadow", "powParameterShadow"))
        val changed = analyze(methodNames = listOf("powReplaced", "powDeleted"))

        val local = shadows.values.getValue("powLocalShadow").single()
        val parameter = shadows.values.getValue("powParameterShadow").single()
        assertEquals(18.0, assertIs<TsTestValue.TsNumber>(local).number)
        assertEquals(9.0, assertIs<TsTestValue.TsNumber>(parameter).number)
        assertTrue(shadows.modelIds.isEmpty())
        assertTrue(changed.modelIds.isEmpty())
    }

    private fun assertNativeNumbers(
        names: List<String>,
        result: AnalysisResult,
        directory: Path,
        operation: String,
    ) {
        val source = getResourcePath("/models/NumericIntrinsicModels.ts").readText()

        val replay = names.joinToString(separator = "\n") { name ->
            val actual = assertIs<TsTestValue.TsNumber>(result.values.getValue(name).single(), name).number
            val token = numberToken(actual)
            "if (token($name()) !== '$token') throw Error('$name');"
        }
        val check = """
            function token(x: number): string {
                if (Number.isNaN(x)) return "nan";
                const view = new DataView(new ArrayBuffer(8));
                view.setFloat64(0, x);
                return view.getBigUint64(0).toString(16).padStart(16, "0");
            }
            $replay
        """.trimIndent()
        assertNodeReplay(
            source = source + "\n" + check,
            directory = directory,
            name = operation,
            timeoutMessage = "Native Math.$operation comparison timed out",
        )
    }

    private fun analyze(
        methodNames: List<String>,
        tsOptions: TsOptions = TsOptions(),
    ): AnalysisResult {
        val methods = methodNames.associateWith(::method)
        val observer = RecordingUnknownCallObserver()

        return TsMachine(
            scene = scene,
            options = machineOptions,
            tsOptions = tsOptions,
            observer = observer,
        ).use { machine ->
            val states = machine.analyze(methods.values.toList())
            val values = methods.mapValues { (_, method) ->
                states.filter { state -> state.entrypoint === method }
                    .map { state -> TsTestResolver().resolve(method, state).returnValue }
            }

            AnalysisResult(
                values = values,
                events = observer.events.toList(),
            )
        }
    }

    private fun method(name: String): EtsMethod = scene.projectClasses
        .single { clazz -> clazz.name == DEFAULT_ARK_CLASS_NAME && clazz.declaringFile === sourceFile }
        .methods
        .single { method -> method.name == name }

    private class RecordingUnknownCallObserver : TsInterpreterObserver {
        val events = mutableListOf<TsUnknownCallEvent>()

        override fun onUnknownCall(event: TsUnknownCallEvent) {
            events += event
        }
    }

    private data class AnalysisResult(
        val values: Map<String, List<TsTestValue>>,
        val events: List<TsUnknownCallEvent>,
    ) {
        val modelIds: List<String> = events.mapNotNull { event ->
            (event.decision as? TsUnknownCallDecision.ModelApplied)?.modelId
        }
    }

    private companion object {
        const val NAN: String = "nan"

        fun numberToken(value: Double): String =
            if (value.isNaN()) NAN else value.toRawBits().toULong().toString(radix = 16).padStart(16, '0')

        val machineOptions = UMachineOptions(
            pathSelectionStrategies = listOf(PathSelectionStrategy.BFS),
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            exceptionsPropagation = true,
            throwExceptionOnStepFailure = true,
            timeout = Duration.INFINITE,
            stepsFromLastCovered = 3_500L,
            solverType = SolverType.YICES,
            solverTimeout = Duration.INFINITE,
            typeOperationsTimeout = Duration.INFINITE,
        )
    }
}
