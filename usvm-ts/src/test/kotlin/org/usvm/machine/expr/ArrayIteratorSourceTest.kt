package org.usvm.machine.expr

import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.utils.EtsIrProvider
import org.jacodb.ets.utils.loadEtsFileAutoConvert
import org.usvm.StateCollectionStrategy
import org.usvm.api.TsTestValue
import org.usvm.machine.TsAnalysisStopReason
import org.usvm.machine.TsInterpreterObserver
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.machine.TsRuntimeFeatureLimitationEvent
import org.usvm.machine.TsRuntimeFeatureLimitationReason
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.getResourcePath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ArrayIteratorSourceTest : TsMethodTestRunner() {
    override val scene = EtsScene(
        projectFiles = listOf(
            loadEtsFileAutoConvert(
                getResourcePath("/models/ArrayIteratorSource.ts"),
                provider = EtsIrProvider.TS_FRONTEND,
            ),
        ),
    )
    override val tsOptions = TsOptions(maxArraySize = 6)

    init {
        options = options.copy(stateCollectionStrategy = StateCollectionStrategy.ALL, stopOnCoverage = 0)
    }

    @Test
    fun `class iteration uses symbol identity and the nearest prototype implementation`() {
        discoverProperties<TsTestValue.TsNumber>(
            method = getMethod(methodName = "classIterators", className = "ArrayIteratorSource"),
            { result -> result.number == 719.0 },
            invariants = arrayOf({ result -> result.number == 719.0 }),
        )
    }

    @Test
    fun `symbolic class inputs retain inherited and overridden iterator bodies`() {
        discoverProperties<TsTestValue.TsClass, TsTestValue.TsNumber>(
            method = getMethod(methodName = "iterateInput", className = "ArrayIteratorSource"),
            { _, result -> result.number == 7.0 },
            { _, result -> result.number == 19.0 },
            invariants = arrayOf({ _, result -> result.number == 7.0 || result.number == 19.0 }),
        )
    }

    @Test
    fun `a symbolic own iterator shadow reports its unmatched branch`() {
        val method = getMethod(methodName = "iterateInput", className = "ArrayIteratorSource")
        val reasons = mutableListOf<TsRuntimeFeatureLimitationReason>()
        val observer = object : TsInterpreterObserver {
            override fun onRuntimeFeatureLimitation(event: TsRuntimeFeatureLimitationEvent) {
                reasons += event.reason
            }
        }
        val limitation = TsRuntimeFeatureLimitationReason.ARRAY_ITERATOR_UNSUPPORTED

        val outcome = TsMachine(scene = scene, options = options, tsOptions = tsOptions, observer = observer).use {
            it.analyzeWithMetadata(methods = listOf(method))
        }

        assertTrue(outcome.states.isNotEmpty())
        assertTrue(outcome.unsupportedPaths.any { limitation.name in it })
        assertEquals(listOf(limitation), reasons)
    }

    @Test
    fun `explicit iterator calls use the runtime symbol only for the library binding`() {
        val cases = mapOf("explicitIteratorKey" to 1.0, "explicitShadowedKey" to 17.0)
        for ((name, expected) in cases) {
            discoverProperties<TsTestValue.TsNumber>(
                method = getMethod(methodName = name, className = "ArrayIteratorSource"),
                { result -> result.number == expected },
                invariants = arrayOf({ result -> result.number == expected }),
            )
        }
    }

    @Test
    fun `native array iteration preserves values evaluation order and live length`() {
        val methods = listOf(
            "literalSpread", "destructure", "preserveKindsAndAliases", "evaluationOrder",
            "liveLength", "shortenedLength", "exhaustedDestructuring",
            "reversedMixedAlias", "unshiftedMixedAlias", "shiftedMixedAlias",
            "localSymbolShadow",
        )

        for (methodName in methods) {
            discoverProperties<TsTestValue.TsNumber>(
                method = getMethod(methodName = methodName, className = "ArrayIteratorSource"),
                { result -> result.number == 1.0 },
                invariants = arrayOf({ result -> result.number == 1.0 }),
            )
        }
    }

    @Test
    fun `symbolic array inputs retain both feasible branches`() {
        discoverProperties<TsTestValue.TsArray<TsTestValue.TsNumber>, TsTestValue.TsNumber>(
            method = getMethod(methodName = "symbolicInput", className = "ArrayIteratorSource"),
            { _, result -> result.number == 0.0 },
            { _, result -> result.number == 1.0 },
            invariants = arrayOf({ _, result -> result.number == 0.0 || result.number == 1.0 }),
        )
    }

    @Test
    fun `custom iterables retain explicit limitations`() {
        val methods = listOf("stringNamedLookalike")
        for (methodName in methods) {
            val method = getMethod(methodName = methodName, className = "ArrayIteratorSource")
            val reasons = mutableListOf<TsRuntimeFeatureLimitationReason>()
            val observer = object : TsInterpreterObserver {
                override fun onRuntimeFeatureLimitation(event: TsRuntimeFeatureLimitationEvent) {
                    reasons += event.reason
                }
            }

            TsMachine(scene = scene, options = options, tsOptions = tsOptions, observer = observer).use { machine ->
                val outcome = machine.analyzeWithOutcome(methods = listOf(method))

                assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason, methodName)
                assertTrue(outcome.states.isEmpty(), methodName)
                assertEquals(listOf(TsRuntimeFeatureLimitationReason.ARRAY_ITERATOR_UNSUPPORTED), reasons, methodName)
            }
        }
    }

    @Test
    fun `own symbol overrides cannot silently use the native array iterator`() {
        val methodNames = listOf(
            "customSymbolOverride",
            "builtinSymbolKey",
            "aliasedSymbolOverride",
            "bracketSymbolOverride",
        )

        for (methodName in methodNames) {
            val method = getMethod(methodName = methodName, className = "ArrayIteratorSource")

            TsMachine(scene = scene, options = options, tsOptions = tsOptions).use { machine ->
                val outcome = machine.analyzeWithOutcome(methods = listOf(method))

                assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason, methodName)
                assertTrue(outcome.states.isEmpty(), methodName)
                assertTrue(outcome.unsupportedPaths.isNotEmpty(), "$methodName: $outcome")
            }
        }
    }
}
