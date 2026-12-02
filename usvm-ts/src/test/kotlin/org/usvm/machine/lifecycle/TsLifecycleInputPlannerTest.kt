package org.usvm.machine.lifecycle

import org.jacodb.ets.model.EtsBooleanConstant
import org.jacodb.ets.model.EtsClassValueRef
import org.jacodb.ets.model.EtsParameterRef
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.model.EtsStringConstant
import org.junit.jupiter.api.Test
import org.usvm.api.TsTestValue
import org.usvm.machine.buildTsLifecycleScenarios
import org.usvm.util.TsMethodTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class TsLifecycleInputPlannerTest : TsMethodTestRunner() {
    private val sourceScene = loadScene(resourcePath = "/samples/types/LifecycleInputPlanning.ts")
    private val target = sourceScene.projectClasses.single { it.name == "LifecycleInputPlanning" }
    private val scenarios = buildTsLifecycleScenarios(sourceScene, target)
    override val scene: EtsScene = scenarios.scene
    private val planner = TsLifecycleInputPlanner(sourceScene)

    @Test
    fun `plans public constructors through an admissible rest tuple`() {
        val plan = planner.plan(parameterType("constructed"))

        val restChoice = assertIs<TsLifecycleInput.Constructed>(plan)
        assertEquals("RestChoice", restChoice.constructor.signature.enclosingClass.name)
        val atom = assertIs<TsLifecycleInput.Constructed>(restChoice.arguments.single())
        assertEquals("Atom", atom.constructor.signature.enclosingClass.name)
        val argument = assertIs<TsLifecycleInput.Literal>(atom.arguments.single())
        assertEquals(EtsStringConstant(value = "atom"), argument.value)
    }

    @Test
    fun `does not invent instances for unavailable constructors or recursive types`() {
        val unavailable = listOf("privateConstructor", "abstractClass", "interfaceValue", "cycle")

        for (method in unavailable) {
            assertNull(planner.plan(parameterType(method)), method)
        }
    }

    @Test
    fun `uses an exact class reference and callbacks with explicit behavior`() {
        val classValue = planner.plan(parameterType("classValue"))
        val identity = planner.plan(parameterType("identity"))
        val noOp = planner.plan(parameterType("noOp"))
        val predicate = planner.plan(parameterType("predicate"))
        val unsupportedReturn = planner.plan(parameterType("unsupportedReturn"))

        val reference = assertIs<TsLifecycleInput.Literal>(classValue)
        assertEquals("Atom", assertIs<EtsClassValueRef>(reference.value).signature.name)
        val parameter = assertIs<EtsParameterRef>(assertIs<TsLifecycleInput.Callback>(identity).returnOperand)
        assertEquals(0, parameter.index)
        assertNull(assertIs<TsLifecycleInput.Callback>(noOp).returnOperand)
        assertEquals(EtsBooleanConstant.FALSE, assertIs<TsLifecycleInput.Callback>(predicate).returnOperand)
        assertNull(unsupportedReturn)
    }

    @Test
    fun `generated witnesses run constructors and callback bodies`() {
        val constructed = witnessMethod("constructed")
        val classValue = witnessMethod("classValue")
        val identity = witnessMethod("identity")
        val noOp = witnessMethod("noOp")

        for (method in listOf(constructed, classValue)) {
            discoverProperties<TsTestValue.TsString>(
                method = method,
                { result -> result.value == "atom" },
                invariants = arrayOf({ result -> result.value == "atom" }),
            )
        }
        discoverProperties<TsTestValue.TsNumber>(
            method = identity,
            { result -> result.number == 37.0 },
            invariants = arrayOf({ result -> result.number == 37.0 }),
        )
        discoverProperties<TsTestValue.TsBoolean>(
            method = noOp,
            { result -> result.value },
            invariants = arrayOf({ result -> result.value }),
        )
    }

    @Test
    fun `strict comparison gives a second seed for a broad constructor string`() {
        val compared = sourceMethod("stringSeed")
        val fixed = sourceMethod("fixedLiteral")
        val unrelated = sourceMethod("unrelatedSeed")
        val original = assertIs<TsLifecycleInput.Constructed>(planner.plan(compared.parameters.single().type))
        val fixedInput = assertIs<TsLifecycleInput.Constructed>(planner.plan(fixed.parameters.single().type))

        val seeded = planner.comparisonAlternative(original, compared, parameterIndex = 0)
        val rejectedFixed = planner.comparisonAlternative(fixedInput, fixed, parameterIndex = 0)
        val rejectedUnrelated = planner.comparisonAlternative(original, unrelated, parameterIndex = 0)

        val changedInput = assertIs<TsLifecycleInput.Constructed>(seeded)
        val changedArgument = assertIs<TsLifecycleInput.Literal>(changedInput.arguments.single())
        val originalArgument = assertIs<TsLifecycleInput.Literal>(original.arguments.single())
        assertEquals(EtsStringConstant(value = "branch"), changedArgument.value)
        assertEquals(EtsStringConstant(value = "x"), originalArgument.value)
        assertNull(rejectedFixed)
        assertNull(rejectedUnrelated)
    }

    private fun witnessMethod(method: String) = scenarios.methods.single { it.name == "witness.$method" }

    private fun sourceMethod(method: String) = getMethod(method, className = "LifecycleInputPlanning")

    private fun parameterType(method: String) = sourceMethod(method).parameters.single().type
}
