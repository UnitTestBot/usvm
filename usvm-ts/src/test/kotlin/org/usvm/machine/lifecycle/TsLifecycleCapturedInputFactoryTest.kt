package org.usvm.machine.lifecycle

import org.jacodb.ets.model.EtsScene
import org.junit.jupiter.api.Test
import org.usvm.StateCollectionStrategy
import org.usvm.api.TsTestValue
import org.usvm.machine.TsMachine
import org.usvm.machine.buildTsLifecycleScenarios
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.usvm.test.util.checkers.eq as exactly

class TsLifecycleCapturedInputFactoryTest : TsMethodTestRunner() {
    private val sourceScene = loadScene(resourcePath = "/samples/lang/CapturedInputFactory.ts")
    private val factory = sourceScene.projectClasses.single { it.name == "CapturedInputFactory" }
    private val scenarios = buildTsLifecycleScenarios(scene = sourceScene, target = factory)
    override val scene: EtsScene = scenarios.scene

    init {
        options = options.copy(
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            stopOnCoverage = 0,
        )
    }

    @Test
    fun `calls update the captured counter without changing its input object`() {
        val method = getMethod(methodName = "observe", className = "CapturedInputFactory")
        val expected = listOf(22.0, 21.0, 21.0)

        checkMatches<TsTestValue.TsArray<TsTestValue.TsNumber>>(
            method = method,
            analysisResultNumberMatches = exactly(count = 1),
            { result -> result.values.map { it.number } == expected },
        )
    }

    @Test
    fun `factory witness constructs the input and invokes the returned closure`() {
        val method = scenarios.methods.single { it.name == "witness.return.create" }

        checkMatches<TsTestValue.TsNumber, TsTestValue.TsNumber>(
            method = method,
            analysisResultNumberMatches = exactly(count = 2),
            { direction, result -> direction.number == -1.0 && result.number == 0.0 },
            { direction, result -> direction.number != -1.0 && result.number == 2.0 },
        )
    }

    @Test
    fun `generated call passes separate numeric inputs to the factory and closure`() {
        val primitiveFactory = sourceScene.projectClasses.single { it.name == "PrimitiveCaptureFactory" }
        val primitiveScenarios = buildTsLifecycleScenarios(scene = sourceScene, target = primitiveFactory)
        val method = primitiveScenarios.methods.single { it.name == "return.create" }

        val (analysis, tests) = TsMachine(
            scene = primitiveScenarios.scene,
            options = options,
            tsOptions = tsOptions,
        ).use { machine ->
            val analysis = machine.analyzeWithMetadata(methods = listOf(method))
            analysis to analysis.states.map { state -> TsTestResolver().resolve(method = method, state = state) }
        }

        assertFalse(analysis.engineFailed)
        assertFalse(analysis.unsupportedCall)
        assertTrue(analysis.unsupportedPaths.isEmpty(), analysis.unsupportedPaths.toString())
        assertEquals(expected = 2, actual = method.parameters.size)
        assertEquals(expected = 2, actual = tests.size)
        assertEquals(setOf(0.0, 1.0), tests.map { (it.returnValue as TsTestValue.TsNumber).number }.toSet())
        for (test in tests) {
            val (expected, value) = test.before.parameters.map { (it as TsTestValue.TsNumber).number }
            val result = (test.returnValue as TsTestValue.TsNumber).number
            assertEquals(expected = if (value == expected) 1.0 else 0.0, actual = result)
        }
    }
}
