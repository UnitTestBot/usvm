package org.usvm.samples.types

import org.jacodb.ets.model.EtsScene
import org.junit.jupiter.api.Test
import org.usvm.SolverType
import org.usvm.StateCollectionStrategy
import org.usvm.UMachineOptions
import org.usvm.api.TsTestValue
import org.usvm.machine.TsAnalysisStopReason
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.util.TsMethodTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ClassAccessorReadsTest : TsMethodTestRunner() {
    override val scene: EtsScene = loadScene("/samples/types/ClassAccessorReads.ts")

    @Test
    fun `inherited getter uses its receiver on every read and preserves exceptions`() {
        val expected = mapOf(
            "inheritedReads" to 56.0,
            "ownDataShadow" to 17.0,
            "getterException" to 47.0,
            "ordinaryCall" to 4.0,
        )

        for ((method, value) in expected) {
            discoverProperties<TsTestValue.TsNumber>(
                method = getMethod(method, className = "ClassAccessorReads"),
                { result -> result.number == value },
                invariants = arrayOf({ result -> result.number == value }),
            )
        }
    }

    @Test
    fun `input reads inherit the numeric type through the superclass chain`() {
        val method = getMethod(methodName = "inheritedInputField", className = "ClassAccessorReads")

        discoverProperties<TsTestValue.TsClass, TsTestValue.TsNumber>(
            method = method,
            { _, result -> result.number == 0.0 },
            { _, result -> result.number == 1.0 },
            invariants = arrayOf({ input, _ -> input.properties["value"] is TsTestValue.TsNumber }),
        )
    }

    @Test
    fun `setter only property reads as undefined`() {
        val method = getMethod("setterOnlyRead", className = "ClassAccessorReads")

        discoverProperties<TsTestValue.TsBoolean>(
            method = method,
            { result -> result.value },
            invariants = arrayOf({ result -> result.value }),
        )
    }

    @Test
    fun `accessor writes and symbolic receivers remain explicit limitations`() {
        val limitations = mapOf(
            "unsupportedAccessorWrite" to "Writing class accessor 'next' is unsupported",
            "unsupportedPrototypeMutation" to "Project class prototype mutation is unsupported",
            "symbolicInput" to "Input property 'next' requires unsupported class prototype lookup",
        )

        for ((name, message) in limitations) {
            val method = getMethod(name, className = "ClassAccessorReads")
            val analysis = TsMachine(
                scene = scene,
                options = UMachineOptions(
                    solverType = SolverType.YICES,
                    stateCollectionStrategy = StateCollectionStrategy.ALL,
                    stopOnCoverage = 0,
                    timeout = 20.seconds,
                ),
                tsOptions = TsOptions(),
            ).use { it.analyzeWithMetadata(methods = listOf(method)) }

            assertEquals(TsAnalysisStopReason.EXHAUSTED, analysis.stopReason, name)
            assertTrue(analysis.states.isEmpty(), name)
            assertFalse(analysis.engineFailed, name)
            assertEquals(listOf(message), analysis.unsupportedPaths, name)
        }
    }
}
