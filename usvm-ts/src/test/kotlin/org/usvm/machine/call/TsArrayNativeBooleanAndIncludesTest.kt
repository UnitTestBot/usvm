package org.usvm.machine.call

import org.jacodb.ets.model.EtsMethod
import org.junit.jupiter.api.io.TempDir
import org.usvm.PathSelectionStrategy
import org.usvm.StateCollectionStrategy
import org.usvm.UMachineOptions
import org.usvm.api.TsTest
import org.usvm.api.TsTestValue.TsBoolean
import org.usvm.api.TsTestValue.TsNumber
import org.usvm.machine.TsAnalysisStopReason
import org.usvm.machine.TsInterpreterObserver
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import org.usvm.util.assertNodeReplay
import org.usvm.util.getResourcePath
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TsArrayNativeBooleanAndIncludesTest : TsMethodTestRunner() {
    override val scene = loadScene("/models/ArrayNativeBooleanAndIncludes.ts")
    override val tsOptions = TsOptions(
        eraseTypeAssertions = true,
        unknownCallFallback = TsResidualCallPolicy.STOP_PATH,
    )

    override val runner: (EtsMethod, UMachineOptions) -> List<TsTest> = { method, machineOptions ->
        val events = mutableListOf<TsUnknownCallEvent>()
        val observer = object : TsInterpreterObserver {
            override fun onUnknownCall(event: TsUnknownCallEvent) {
                events += event
            }
        }

        val outcome = TsMachine(
            scene = scene,
            options = machineOptions,
            tsOptions = tsOptions,
            observer = observer,
        ).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(method))
        }

        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason, method.name)
        assertFalse(outcome.engineFailed, method.name)
        assertTrue(outcome.unsupportedPaths.isEmpty(), "${method.name}: ${outcome.unsupportedPaths}")
        val targetModel = if (method.name.startsWith("filter")) "ts.array.filter" else "ts.array.includes"
        val appliedModel = events.any { event ->
            (event.decision as? TsUnknownCallDecision.ModelApplied)?.modelId == targetModel
        }
        assertEquals(method.name != "includesProjectMethod", appliedModel, "${method.name}: $events")

        outcome.states.map { state -> TsTestResolver().resolve(method, state) }
    }

    @TempDir
    lateinit var directory: Path

    init {
        options = options.copy(
            pathSelectionStrategies = listOf(PathSelectionStrategy.BFS),
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            stopOnCoverage = 0,
            throwExceptionOnStepFailure = true,
        )
    }

    @Test
    fun `native Boolean filters known strings with both symbolic inputs`() {
        val expected: (TsBoolean, TsNumber) -> Boolean = { input, result ->
            result.number == if (input.value) 2.0 else 1.0
        }

        discoverProperties<TsBoolean, TsNumber>(
            getMethod("filterNative", className = "ArrayNativeBooleanAndIncludes"),
            { input, result -> !input.value && expected(input, result) },
            { input, result -> input.value && expected(input, result) },
            invariants = arrayOf(expected),
        )
    }

    @Test
    fun `native Boolean aliases use truthiness and retain original values in order`() {
        checkBooleanEntryPoint("filterNativeAliasAndHoles")
    }

    @Test
    fun `shadowing Boolean calls the source callback`() {
        checkBooleanEntryPoint("filterShadowedBoolean")
    }

    @Test
    fun `replacing globalThis Boolean stops before using the native callback`() {
        val method = getMethod("filterReplacedGlobalBoolean", className = "ArrayNativeBooleanAndIncludes")

        val outcome = TsMachine(scene = scene, options = options, tsOptions = tsOptions).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(method))
        }

        assertFalse(outcome.engineFailed)
        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
        assertTrue(outcome.states.isEmpty())
        assertTrue(outcome.unsupportedPaths.single().contains("globalThis"))
    }

    @Test
    fun `a local object named globalThis leaves native Boolean intact`() {
        checkBooleanEntryPoint("filterShadowedGlobalThis")
    }

    @Test
    fun `a nested write blocks only the affected path and preserves saved predicates`() {
        val method = getMethod("filterAfterCall", className = "ArrayNativeBooleanAndIncludes")

        val outcome = TsMachine(scene = scene, options = options, tsOptions = tsOptions).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(method))
        }
        val test = TsTestResolver().resolve(method, outcome.states.single())

        assertFalse(outcome.engineFailed)
        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
        assertTrue(outcome.unsupportedPaths.single().contains("Boolean binding"))
        assertEquals(TsBoolean(value = false), test.before.parameters.single())
        assertEquals(2.0, (test.returnValue as TsNumber).number)
        checkBooleanEntryPoint("filterSavedPredicate")
    }

    @Test
    fun `parameter named Boolean keeps a callback with the same signature`() {
        checkBooleanEntryPoint("filterBooleanParameter")
    }

    @Test
    fun `includes compares callback object arguments by identity`() {
        val expected: (TsBoolean, TsBoolean) -> Boolean = { input, result -> input.value == result.value }

        discoverProperties<TsBoolean, TsBoolean>(
            getMethod("includesReferenceInCallback", className = "ArrayNativeBooleanAndIncludes"),
            { input, result -> !input.value && expected(input, result) },
            { input, result -> input.value && expected(input, result) },
            invariants = arrayOf(expected),
        )
    }

    @Test
    fun `includes treats tracked numeric and boolean holes as undefined`() {
        checkBooleanEntryPoint("includesTrackedHoles")
    }

    @Test
    fun `includes respects a project method with the same name`() {
        checkBooleanEntryPoint("includesProjectMethod")
    }

    @Test
    fun `disabling each model leaves the corresponding original call FRESH`() {
        checkFreshFallback("filterNative", modelId = "ts.array.filter")
        checkFreshFallback("includesReferenceInCallback", modelId = "ts.array.includes")
    }

    @Test
    fun `Node confirms behavior on the same TypeScript entry points`() {
        val source = getResourcePath("/models/ArrayNativeBooleanAndIncludes.ts").readText()
        val assertions = """
            const subject = ArrayNativeBooleanAndIncludes;
            if (subject.filterNative(false) !== 1 || subject.filterNative(true) !== 2) throw Error("filterNative");
            if (!subject.filterNativeAliasAndHoles()) throw Error("filterNativeAliasAndHoles");
            if (!subject.filterShadowedBoolean()) throw Error("filterShadowedBoolean");
            if (!subject.filterReplacedGlobalBoolean()) throw Error("filterReplacedGlobalBoolean");
            if (!subject.filterShadowedGlobalThis()) throw Error("filterShadowedGlobalThis");
            const saved = Boolean;
            try {
                if (subject.filterAfterCall(false) !== 2 || subject.filterAfterCall(true) !== 1) throw Error("nested");
                globalThis.Boolean = saved;
                if (!subject.filterSavedPredicate()) throw Error("saved predicate");
            } finally {
                globalThis.Boolean = saved;
            }
            if (!subject.filterBooleanParameter()) throw Error("filterBooleanParameter");
            if (subject.includesReferenceInCallback(false) || !subject.includesReferenceInCallback(true)) {
                throw Error("includesReferenceInCallback");
            }
            if (!subject.includesTrackedHoles()) throw Error("includesTrackedHoles");
            if (!subject.includesProjectMethod()) throw Error("includesProjectMethod");
        """.trimIndent()

        assertNodeReplay(
            source = "$source\n$assertions",
            directory = directory,
            name = "native-boolean-includes",
            timeoutMessage = "Native array regression timed out",
        )
    }

    private fun checkBooleanEntryPoint(methodName: String) {
        val isTrue: (TsBoolean) -> Boolean = { result -> result.value }

        discoverProperties<TsBoolean>(
            getMethod(methodName, className = "ArrayNativeBooleanAndIncludes"),
            isTrue,
            invariants = arrayOf(isTrue),
        )
    }

    private fun checkFreshFallback(methodName: String, modelId: String) {
        val method = getMethod(methodName, className = "ArrayNativeBooleanAndIncludes")
        val events = mutableListOf<TsUnknownCallEvent>()
        val observer = object : TsInterpreterObserver {
            override fun onUnknownCall(event: TsUnknownCallEvent) {
                events += event
            }
        }
        val selectedIds = TsBuiltInUnknownCallModels.catalog().modelIds.toSet() - modelId
        val fallbackOptions = tsOptions.copy(
            unknownCallFallback = TsResidualCallPolicy.FRESH_SYMBOLIC_RETURN,
            unknownCallModelSelection = TsUnknownCallModelSelection.Only(selectedIds),
        )

        val outcome = TsMachine(
            scene = scene,
            options = options,
            tsOptions = fallbackOptions,
            observer = observer,
        ).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(method))
        }

        assertFalse(outcome.engineFailed, methodName)
        val residualCall = events.any { event ->
            event.callee.name == modelId.substringAfterLast('.') &&
                event.outcome == TsUnknownCallOutcome.FRESH_SYMBOLIC_RETURN
        }
        val appliedModel = events.any { event ->
            (event.decision as? TsUnknownCallDecision.ModelApplied)?.modelId == modelId
        }
        assertTrue(residualCall, "$methodName: $events")
        assertFalse(appliedModel, "$methodName: $events")
    }
}
