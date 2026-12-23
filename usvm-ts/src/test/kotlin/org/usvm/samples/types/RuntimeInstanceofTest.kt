package org.usvm.samples.types

import org.jacodb.ets.model.EtsClassType
import org.jacodb.ets.model.EtsGenericType
import org.jacodb.ets.model.EtsNumberType
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.model.EtsStringType
import org.jacodb.ets.model.EtsTupleType
import org.jacodb.ets.model.EtsUnclearRefType
import org.jacodb.ets.model.EtsUnionType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.usvm.SolverType
import org.usvm.StateCollectionStrategy
import org.usvm.UMachineOptions
import org.usvm.api.TsTestValue
import org.usvm.isAllocatedConcreteHeapRef
import org.usvm.machine.TsAnalysisStopReason
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.machine.state.TsMethodResult
import org.usvm.util.EtsHierarchy
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import org.usvm.util.assertNodeReplay
import org.usvm.util.declaredInstanceProperty
import org.usvm.util.getResourcePath
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class RuntimeInstanceofTest : TsMethodTestRunner() {
    @TempDir
    lateinit var directory: Path

    private val tsPath = "/samples/types/RuntimeInstanceof.ts"

    override val scene: EtsScene = loadScene(tsPath)

    @Test
    fun `dynamic constructor value selects both outcomes`() {
        val method = getMethod(methodName = "dynamicConstructor", className = "RuntimeInstanceof")

        discoverProperties<TsTestValue.TsBoolean, TsTestValue.TsNumber>(
            method = method,
            { input, result -> input.value && result.number == 1.0 },
            { input, result -> !input.value && result.number == 0.0 },
            invariants = arrayOf({ input, result -> result.number == (if (input.value) 1.0 else 0.0) }),
        )

        val outcome = analyze("dynamicConstructor")

        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
        assertTrue(outcome.unsupportedPaths.isEmpty(), "${outcome.unsupportedPaths}")
        val cases = outcome.states.map { state ->
            assertIs<TsMethodResult.Success>(state.methodResult)
            val test = TsTestResolver().resolve(method, state)
            val input = assertIs<TsTestValue.TsBoolean>(test.before.parameters.single()).value
            val actual = assertIs<TsTestValue.TsNumber>(test.returnValue).number
            assertEquals(if (input) 1.0 else 0.0, actual)
            input to actual
        }
        assertEquals(setOf(false, true), cases.map { it.first }.toSet())

        replay(cases.map { (input, actual) ->
            "if (new RuntimeInstanceof().dynamicConstructor($input) !== ${actual.toInt()}) throw Error('dynamic $input');"
        })
    }

    @Test
    fun `returned class value keeps constructor identity`() {
        val method = getMethod(methodName = "returnedConstructor", className = "RuntimeInstanceof")

        discoverConstant("returnedConstructor", expected = 1.0)

        val outcome = analyze("returnedConstructor")

        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
        assertTrue(outcome.unsupportedPaths.isEmpty(), "${outcome.unsupportedPaths}")
        assertTrue(outcome.states.isNotEmpty())
        outcome.states.forEach { state ->
            assertIs<TsMethodResult.Success>(state.methodResult)
            val test = TsTestResolver().resolve(method, state)
            assertEquals(1.0, assertIs<TsTestValue.TsNumber>(test.returnValue).number)
        }

        replay(listOf(
            "if (new RuntimeInstanceof().returnedConstructor() !== 1) throw Error('returned constructor');"
        ))
    }

    @Test
    fun `typeof recognizes constructor values stored in a local`() {
        val method = getMethod(methodName = "aliasedClassTypeof", className = "RuntimeInstanceof")

        discoverProperties<TsTestValue.TsBoolean, TsTestValue.TsNumber>(
            method = method,
            { input, result -> input.value && result.number == 1.0 },
            { input, result -> !input.value && result.number == 1.0 },
            invariants = arrayOf({ _, result -> result.number == 1.0 }),
        )

        val outcome = analyze("aliasedClassTypeof")

        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
        assertTrue(outcome.unsupportedPaths.isEmpty(), "${outcome.unsupportedPaths}")
        val inputs = outcome.states.map { state ->
            assertIs<TsMethodResult.Success>(state.methodResult)
            val test = TsTestResolver().resolve(method, state)
            assertEquals(1.0, assertIs<TsTestValue.TsNumber>(test.returnValue).number)
            assertIs<TsTestValue.TsBoolean>(test.before.parameters.single()).value
        }
        assertEquals(setOf(false, true), inputs.toSet())

        replay(inputs.map { input ->
            "if (new RuntimeInstanceof().aliasedClassTypeof($input) !== 1) throw Error('typeof $input');"
        })
    }

    @Test
    fun `direct and inherited checks use declared class identity`() {
        val expected = mapOf(
            "directConstructor" to 1.0,
            "castConstructor" to 1.0,
            "nonNullConstructor" to 1.0,
            "anyConstructor" to 1.0,
            "unknownConstructor" to 1.0,
            "objectConstructor" to 1.0,
            "unrelatedConstructor" to 0.0,
            "classTypeof" to 1.0,
            "primitiveLeft" to 0.0,
        )

        expected.forEach { (methodName, expectedResult) ->
            val method = getMethod(methodName = methodName, className = "RuntimeInstanceof")

            discoverConstant(methodName, expected = expectedResult)

            val outcome = analyze(methodName)

            assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason, methodName)
            assertTrue(outcome.unsupportedPaths.isEmpty(), "$methodName: ${outcome.unsupportedPaths}")
            assertTrue(outcome.states.isNotEmpty(), "$methodName: ${outcome.unsupportedPaths}")
            outcome.states.forEach { state ->
                assertIs<TsMethodResult.Success>(state.methodResult, methodName)
                val test = TsTestResolver().resolve(method, state)
                assertEquals(expectedResult, assertIs<TsTestValue.TsNumber>(test.returnValue).number, methodName)
            }
        }

        replay(expected.map { (methodName, expectedResult) ->
            "if (new RuntimeInstanceof().$methodName() !== ${expectedResult.toInt()}) throw Error('$methodName');"
        })
    }

    @Test
    fun `nullish left operands are not class instances`() {
        val methods = listOf("undefinedLeft", "nullLeft")

        methods.forEach { methodName ->
            val method = getMethod(methodName = methodName, className = "RuntimeInstanceof")

            discoverConstant(methodName, expected = 0.0)

            val outcome = analyze(methodName)

            assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason, methodName)
            assertTrue(outcome.unsupportedPaths.isEmpty(), "$methodName: ${outcome.unsupportedPaths}")
            assertTrue(outcome.states.isNotEmpty(), methodName)
            outcome.states.forEach { state ->
                assertIs<TsMethodResult.Success>(state.methodResult)
                val test = TsTestResolver().resolve(method, state)
                assertEquals(0.0, assertIs<TsTestValue.TsNumber>(test.returnValue).number, methodName)
            }
        }

        replay(methods.map { methodName ->
            "if (new RuntimeInstanceof().$methodName() !== 0) throw Error('$methodName');"
        })
    }

    @Test
    fun `any receiver can contain an instance of the checked class`() {
        val method = getMethod(methodName = "anyLeft", className = "RuntimeInstanceof")

        discoverProperties<TsTestValue, TsTestValue.TsNumber>(
            method = method,
            { _, result -> result.number == 0.0 },
            { _, result -> result.number == 1.0 },
            invariants = arrayOf({ _, result -> result.number == 0.0 || result.number == 1.0 }),
        )

        val outcome = analyze("anyLeft")

        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
        assertTrue(outcome.unsupportedPaths.isEmpty(), "${outcome.unsupportedPaths}")
        val cases = outcome.states.map { state ->
            assertIs<TsMethodResult.Success>(state.methodResult)
            val test = TsTestResolver().resolve(method, state)
            val input = test.before.parameters.single()
            val actual = assertIs<TsTestValue.TsNumber>(test.returnValue).number
            input to actual
        }
        assertEquals(setOf(0.0, 1.0), cases.map { it.second }.toSet(), "$cases")

        val generatedAssertions = cases.mapIndexed { index, (input, actual) ->
            val argument = when (input) {
                is TsTestValue.TsClass -> "new ${input.name}()"
                is TsTestValue.TsBoolean -> input.value.toString()
                is TsTestValue.TsNumber -> input.number.toString()
                TsTestValue.TsNull -> "null"
                TsTestValue.TsUndefined -> "undefined"
                else -> error("Cannot replay generated instanceof input: $input")
            }

            "if (new RuntimeInstanceof().anyLeft($argument) !== ${actual.toInt()}) " +
                "throw Error('generated instanceof case $index');"
        }
        replay(generatedAssertions + listOf(
            "if (new RuntimeInstanceof().anyLeft(new InstanceA()) !== 1) throw Error('A instance');",
            "if (new RuntimeInstanceof().anyLeft(new InstanceB()) !== 0) throw Error('B instance');",
            "if (new RuntimeInstanceof().anyLeft(42) !== 0) throw Error('primitive');",
        ))
    }

    @Test
    fun `class constructor values are not instances of project classes`() {
        val methods = listOf("constructorLeft", "constructorAliasLeft", "anyConstructorLeft")

        methods.forEach { methodName ->
            val method = getMethod(methodName = methodName, className = "RuntimeInstanceof")
            if (methodName == "constructorAliasLeft") {
                discoverProperties<TsTestValue.TsBoolean, TsTestValue.TsNumber>(
                    method = method,
                    { input, result -> input.value && result.number == 0.0 },
                    { input, result -> !input.value && result.number == 0.0 },
                    invariants = arrayOf({ _, result -> result.number == 0.0 }),
                )
            } else {
                discoverConstant(methodName, expected = 0.0)
            }

            val outcome = analyze(methodName)

            assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason, methodName)
            assertTrue(outcome.unsupportedPaths.isEmpty(), "$methodName: ${outcome.unsupportedPaths}")
            assertTrue(outcome.states.isNotEmpty(), methodName)

            val tests = outcome.states.map { state ->
                assertIs<TsMethodResult.Success>(state.methodResult, methodName)
                val test = TsTestResolver().resolve(method, state)
                assertEquals(0.0, assertIs<TsTestValue.TsNumber>(test.returnValue).number, methodName)
                test
            }

            if (methodName == "constructorAliasLeft") {
                val inputs = tests.map { test ->
                    assertIs<TsTestValue.TsBoolean>(test.before.parameters.single()).value
                }
                assertEquals(setOf(false, true), inputs.toSet())
            }
        }

        replay(listOf(
            "if (new RuntimeInstanceof().constructorLeft() !== 0) throw Error('direct ctor LHS');",
            "if (new RuntimeInstanceof().constructorAliasLeft(true) !== 0) throw Error('A ctor LHS');",
            "if (new RuntimeInstanceof().constructorAliasLeft(false) !== 0) throw Error('B ctor LHS');",
            "if (new RuntimeInstanceof().anyConstructorLeft() !== 0) throw Error('any ctor LHS');",
        ))
    }

    @Test
    fun `subclass instance belongs to declared parent constructor`() {
        val method = getMethod(methodName = "inheritedConstructor", className = "RuntimeInstanceof")

        discoverProperties<TsTestValue.TsClass, TsTestValue.TsNumber>(
            method = method,
            { _, result -> result.number == 1.0 },
            invariants = arrayOf({ _, result -> result.number == 1.0 }),
        )

        val outcome = analyze("inheritedConstructor")

        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
        assertTrue(outcome.unsupportedPaths.isEmpty(), "${outcome.unsupportedPaths}")
        assertTrue(outcome.states.isNotEmpty())
        outcome.states.forEach { state ->
            assertIs<TsMethodResult.Success>(state.methodResult)
            val test = TsTestResolver().resolve(method, state)
            assertEquals(1.0, assertIs<TsTestValue.TsNumber>(test.returnValue).number)
        }

        replay(listOf(
            "if (new RuntimeInstanceof().inheritedConstructor(new InstanceChild()) !== 1) throw Error('parent');"
        ))
    }

    @Test
    fun `non callable RHS throws a TypeError object`() {
        val methods = listOf(
            "nonCallableRight",
            "booleanRight",
            "stringRight",
            "nullRight",
            "undefinedRight",
            "objectRight",
            "classInstanceRight",
        )

        methods.forEach { methodName ->
            val method = getMethod(methodName = methodName, className = "RuntimeInstanceof")
            val outcome = analyze(methodName)

            assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason, methodName)
            assertTrue(outcome.unsupportedPaths.isEmpty(), "$methodName: ${outcome.unsupportedPaths}")
            assertTrue(outcome.states.isNotEmpty(), methodName)
            outcome.states.forEach { state ->
                val exception = assertIs<TsMethodResult.TsException>(state.methodResult)
                assertEquals("TypeError", exception.type.typeName)
                assertTrue(isAllocatedConcreteHeapRef(exception.value))

                val test = TsTestResolver().resolve(method, state)
                val objectException = assertIs<TsTestValue.TsException.ObjectException>(test.returnValue)
                assertEquals("TypeError", assertIs<TsTestValue.TsClass>(objectException.value).name)
            }
        }

        replay(methods.map { methodName ->
            "let caught$methodName = false; try { new RuntimeInstanceof().$methodName(); } " +
                "catch (error) { caught$methodName = error instanceof TypeError; } " +
                "if (!caught$methodName) throw Error('$methodName TypeError');"
        })
    }

    @Test
    fun `non callable RHS TypeError reaches the catch block`() {
        discoverConstant(methodName = "caughtNonCallableRight", expected = 1.0)

        replay(listOf(
            "if (new RuntimeInstanceof().caughtNonCallableRight() !== 1) throw Error('caught TypeError');"
        ))
    }

    @Test
    fun `custom hasInstance method class construction is rejected by the frontend`() {
        assertFrontendRejectedValue(
            methodName = "customHasInstance",
            kindName = "NewExpression",
            text = "new InstanceCustom()",
        )

        replay(listOf(
            "if (new RuntimeInstanceof().customHasInstance() !== false) throw Error('custom hasInstance');",
        ))
    }

    @Test
    fun `inherited hasInstance method constructor value is rejected by the frontend`() {
        assertFrontendRejectedValue(
            methodName = "inheritedHasInstance",
            kindName = "Identifier",
            text = "InstanceHasInstanceChild",
        )

        replay(listOf(
            "if (new RuntimeInstanceof().inheritedHasInstance(new InstanceHasInstanceChild()) !== false) " +
                "throw Error('inherited hasInstance');",
        ))
    }

    @Test
    fun `custom hasInstance field class construction is rejected by the frontend`() {
        assertFrontendRejectedValue(
            methodName = "customHasInstanceField",
            kindName = "NewExpression",
            text = "new InstanceCustomField()",
        )

        replay(listOf(
            "if (new RuntimeInstanceof().customHasInstanceField() !== false) " +
                "throw Error('field hasInstance');",
        ))
    }

    @Test
    fun `inherited hasInstance field constructor value is rejected by the frontend`() {
        assertFrontendRejectedValue(
            methodName = "inheritedHasInstanceField",
            kindName = "Identifier",
            text = "InstanceHasInstanceFieldChild",
        )

        replay(listOf(
            "if (new RuntimeInstanceof().inheritedHasInstanceField(new InstanceHasInstanceFieldChild()) !== false) " +
                "throw Error('inherited field hasInstance');",
        ))
    }

    @Test
    fun `symbolic RHS stays explicitly unsupported until callability is modeled`() {
        val outcome = analyze("unresolvedRight")

        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
        assertTrue(outcome.states.isEmpty())
        assertTrue(outcome.unsupportedPaths.any { "Unresolved instanceof RHS callability" in it },
            "${outcome.unsupportedPaths}")

        replay(listOf(
            "if (new RuntimeInstanceof().unresolvedRight(InstanceA) !== true) throw Error('callable RHS');",
            "let threwTypeError = false; try { new RuntimeInstanceof().unresolvedRight(42); } " +
                "catch (error) { threwTypeError = error instanceof TypeError; } " +
                "if (!threwTypeError) throw Error('non-callable RHS');",
        ))
    }

    @Test
    fun `unused constructor fields do not exclude structural input objects`() {
        val methods = listOf(
            "unreadConstructorField",
            "unreadNestedConstructorField",
            "unreadGenericConstructorField",
            "unreadInheritedGenericConstructorField",
        )

        methods.forEach { methodName ->
            discoverProperties<TsTestValue.TsClass, TsTestValue.TsNumber>(
                method = getMethod(methodName = methodName, className = "RuntimeInstanceof"),
                { _, result -> result.number == 1.0 },
                { _, result -> result.number == 0.0 },
                invariants = arrayOf({ input, result ->
                    val marker = input.properties["marker"] as? TsTestValue.TsNumber
                    result.number == if (marker?.number == 7.0) 1.0 else 0.0
                }),
            )
        }

        replay(methods.flatMap { methodName ->
            listOf(
                "if (new RuntimeInstanceof().$methodName({ marker: 7 } as any) !== 1) throw Error('$methodName 7');",
                "if (new RuntimeInstanceof().$methodName({ marker: 3 } as any) !== 0) throw Error('$methodName 3');",
            )
        })
    }

    @Test
    fun `writing a constructor field before reading it needs no callable input witness`() {
        discoverProperties<TsTestValue.TsClass, TsTestValue.TsNumber>(
            method = getMethod(methodName = "overwrittenConstructorField", className = "RuntimeInstanceof"),
            { _, result -> result.number == 1.0 },
            invariants = arrayOf({ _, result -> result.number == 1.0 }),
        )

        replay(listOf(
            "if (new RuntimeInstanceof().overwrittenConstructorField({} as any) !== 1) throw Error('overwritten ctor');"
        ))
    }

    @Test
    fun `unsupported field read preserves paths that do not read the constructor`() {
        val method = getMethod(methodName = "conditionalConstructorField", className = "RuntimeInstanceof")

        discoverProperties<TsTestValue.TsClass, TsTestValue.TsBoolean, TsTestValue.TsNumber>(
            method = method,
            { _, read, result -> !read.value && result.number == 1.0 },
            { _, read, result -> !read.value && result.number == 0.0 },
            invariants = arrayOf({ input, read, result ->
                val marker = input.properties["marker"] as? TsTestValue.TsNumber
                val expected = if (marker?.number == 7.0) 1.0 else 0.0

                read.value == false && result.number == expected
            }),
        )

        val outcome = analyze("conditionalConstructorField")

        assertTrue(outcome.unsupportedPaths.any { "Constructor-typed input field" in it },
            "${outcome.unsupportedPaths}")
        assertTrue(outcome.states.isNotEmpty())
        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
    }

    @Test
    fun `constructor typed input has an explicit unsupported outcome`() {
        val outcome = analyze("constructorParameter")

        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
        assertTrue(outcome.states.isEmpty())
        assertTrue(outcome.unsupportedPaths.any { "Constructor-typed parameter" in it },
            "${outcome.unsupportedPaths}")

        replay(listOf(
            "if (new RuntimeInstanceof().constructorParameter(InstanceA) !== true) throw Error('A input');",
            "if (new RuntimeInstanceof().constructorParameter(InstanceB) !== false) throw Error('B input');",
        ))
    }

    @Test
    fun `constructor containing input types have explicit unsupported outcomes`() {
        val methods = listOf(
            "constructorUnionParameter",
            "nullableConstructorParameter",
            "constructorAliasParameter",
            "constructorIntersectionParameter",
            "genericConstructorParameter",
        )

        methods.forEach { methodName ->
            val outcome = analyze(methodName)

            assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason, methodName)
            assertTrue(outcome.states.isEmpty(), "$methodName: ${outcome.states}")
            assertTrue(outcome.unsupportedPaths.any { "Constructor-typed parameter" in it },
                "$methodName: ${outcome.unsupportedPaths}")
        }

        replay(listOf(
            "if (new RuntimeInstanceof().constructorUnionParameter(InstanceA) !== true) throw Error('union A');",
            "if (new RuntimeInstanceof().constructorUnionParameter(InstanceB) !== true) throw Error('union B');",
            "if (new RuntimeInstanceof().nullableConstructorParameter(null) !== true) throw Error('nullable null');",
            "if (new RuntimeInstanceof().nullableConstructorParameter(InstanceA) !== true) throw Error('nullable A');",
            "if (new RuntimeInstanceof().constructorAliasParameter(InstanceA) !== true) throw Error('alias');",
            "if (new RuntimeInstanceof().constructorIntersectionParameter(InstanceA) !== true) throw Error('intersection');",
            "if (new RuntimeInstanceof().genericConstructorParameter(InstanceA) !== true) throw Error('generic');",
        ))
    }

    @Test
    fun `constructor generic default permits inferred number input`() {
        val methodName = "genericDefaultConstructorParameter"
        val method = getMethod(methodName = methodName, className = "RuntimeInstanceof")

        discoverProperties<TsTestValue, TsTestValue.TsNumber>(
            method = method,
            { input, result -> input is TsTestValue.TsNumber && result.number == 1.0 },
            invariants = arrayOf({ input, result ->
                val expected = if (input is TsTestValue.TsNumber) 1.0 else 0.0
                result.number == expected
            }),
        )

        val outcome = analyze(methodName)

        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
        assertTrue(outcome.unsupportedPaths.isEmpty(), "${outcome.unsupportedPaths}")
        assertTrue(outcome.states.isNotEmpty())

        replay(listOf(
            "if (new RuntimeInstanceof().genericDefaultConstructorParameter(7) !== 1) " +
                "throw Error('inferred number despite constructor default');",
        ))
    }

    @Test
    fun `constructor arrays have an explicit unsupported outcome`() {
        val methods = listOf("constructorArrayParameter", "constructorNestedArrayParameter")

        methods.forEach { methodName ->
            val outcome = analyze(methodName)

            assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason, methodName)
            assertTrue(outcome.states.isEmpty(), "$methodName: ${outcome.states}")
            assertTrue(outcome.unsupportedPaths.any { "Constructor-typed parameter" in it },
                "$methodName: ${outcome.unsupportedPaths}")
        }

        replay(listOf(
            "if (new RuntimeInstanceof().constructorArrayParameter([InstanceA]) !== true) throw Error('array');",
            "if (new RuntimeInstanceof().constructorNestedArrayParameter([[InstanceA]]) !== true) " +
                "throw Error('nested array');",
        ))
    }

    @Test
    fun `constructor tuple has an explicit unsupported outcome`() {
        val outcome = analyze("constructorTupleParameter")

        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
        assertTrue(outcome.states.isEmpty())
        assertTrue(outcome.unsupportedPaths.any { "Constructor-typed parameter" in it },
            "${outcome.unsupportedPaths}")

        replay(listOf(
            "if (new RuntimeInstanceof().constructorTupleParameter([InstanceA]) !== true) throw Error('tuple');"
        ))
    }

    @Test
    fun `reading an unresolved generic field has an explicit unsupported outcome`() {
        val outcome = analyze("constructorBoxParameter")

        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
        assertTrue(outcome.states.isEmpty(), "${outcome.states}")
        assertTrue(outcome.unsupportedPaths.any { "Unresolved generic input field" in it },
            "${outcome.unsupportedPaths}")

        replay(listOf(
            "const box = new InstanceConstructorBox(); box.value = InstanceA; " +
                "if (new RuntimeInstanceof().constructorBoxParameter(box) !== true) throw Error('box');",
        ))
    }

    @Test
    fun `constructor values in object fields have explicit unsupported outcomes`() {
        val methods = listOf(
            "structuralConstructorParameter",
            "recursiveConstructorParameter",
            "inheritedConstructorParameter",
        )

        methods.forEach { methodName ->
            val outcome = analyze(methodName)

            assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason, methodName)
            assertTrue(outcome.states.isEmpty(), "$methodName: ${outcome.states}")
            assertTrue(outcome.unsupportedPaths.any { "Constructor-typed input field" in it },
                "$methodName: ${outcome.unsupportedPaths}")
        }

        replay(listOf(
            "if (new RuntimeInstanceof().structuralConstructorParameter({ ctor: InstanceA }) !== true) " +
                "throw Error('structural');",
            "const holder = new InstanceRecursiveHolder(); holder.ctor = InstanceA; " +
                "if (new RuntimeInstanceof().recursiveConstructorParameter(holder) !== true) throw Error('recursive');",
            "const inherited = new InstanceInheritedHolder(); inherited.ctor = InstanceA; " +
                "if (new RuntimeInstanceof().inheritedConstructorParameter(inherited) !== true) throw Error('inherited');",
        ))
    }

    @Test
    fun `an inherited generic field still rejects constructor input`() {
        val outcome = analyze("inheritedGenericConstructorParameter")

        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
        assertTrue(outcome.states.isEmpty(), "${outcome.states}")
        assertTrue(outcome.unsupportedPaths.any { "Constructor-typed input field" in it }, "${outcome.unsupportedPaths}")

        replay(listOf(
            "const holder = new InstanceInheritedGenericConstructor(); holder.ctor = InstanceA; " +
                "if (new RuntimeInstanceof().inheritedGenericConstructorParameter(holder) !== true) " +
                "throw Error('inherited generic');",
        ))
    }

    @Test
    fun `an inherited field uses the type fixed by extends`() {
        val methodName = "inheritedGenericNumberParameter"
        val method = getMethod(methodName = methodName, className = "RuntimeInstanceof")

        val outcome = analyze(methodName)

        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
        assertTrue(outcome.unsupportedPaths.isEmpty(), "${outcome.unsupportedPaths}")
        assertTrue(outcome.states.isNotEmpty())
        for (state in outcome.states) {
            assertIs<TsMethodResult.Success>(state.methodResult)
            val test = TsTestResolver().resolve(method, state)
            assertTrue(assertIs<TsTestValue.TsBoolean>(test.returnValue).value)
        }

        replay(listOf(
            "const holder = new InstanceInheritedGenericNumber(); holder.ctor = 1; " +
                "if (new RuntimeInstanceof().inheritedGenericNumberParameter(holder) !== true) " +
                "throw Error('inherited generic number');",
        ))
    }

    @Test
    fun `extends forwards tuple arguments through the declaring classes`() {
        val hierarchy = EtsHierarchy(scene)
        val fixed = scene.projectClasses.single { it.name == "InstanceInheritedTuple" }
        val forwarder = scene.projectClasses.single { it.name == "InstanceTupleForwarder" }
        val useSite = EtsClassType(forwarder.signature, typeParameters = listOf(EtsNumberType))

        val fixedType = declaredInstanceProperty(EtsClassType(fixed.signature), "values", hierarchy)?.type
        val useSiteType = declaredInstanceProperty(useSite, "values", hierarchy)?.type

        assertEquals(EtsTupleType(listOf(EtsNumberType)), fixedType)
        assertIs<EtsGenericType>(useSiteType)
    }

    @Test
    fun `an inherited tuple may contain a named reference from the default library`() {
        val hierarchy = EtsHierarchy(scene)
        val fixed = scene.projectClasses.single { it.name == "InstanceInheritedMapTuple" }
        val mapType = EtsUnclearRefType(name = "Map", typeParameters = listOf(EtsStringType, EtsNumberType))

        val resolved = declaredInstanceProperty(EtsClassType(fixed.signature), "values", hierarchy)?.type

        val tuple = assertIs<EtsTupleType>(resolved)
        val element = assertIs<EtsUnionType>(tuple.types.single())
        assertEquals(setOf(EtsStringType, mapType), element.types.toSet())
    }

    @Test
    fun `concrete inherited number input is not excluded by the constructor guard`() {
        val outcome = analyze("inheritedConcreteNumberParameter")

        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
        assertTrue(outcome.unsupportedPaths.isEmpty(), "${outcome.unsupportedPaths}")
        assertTrue(outcome.states.isNotEmpty())

        replay(listOf(
            "const holder = new InstanceInheritedConcreteNumber(); holder.value = 1; " +
                "if (new RuntimeInstanceof().inheritedConcreteNumberParameter(holder) !== true) " +
                "throw Error('inherited concrete number');",
        ))
    }

    @Test
    fun `unsupported constructor input does not hide another entrypoint`() {
        val methods = listOf("constructorParameter", "directConstructor")
            .map { getMethod(methodName = it, className = "RuntimeInstanceof") }
        val outcome = TsMachine(scene, options = machineOptions, tsOptions = TsOptions()).use { machine ->
            machine.analyzeWithOutcome(methods = methods)
        }

        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason)
        assertTrue(outcome.unsupportedPaths.any { "constructorParameter" in it }, "${outcome.unsupportedPaths}")
        assertTrue(outcome.states.isNotEmpty())
        outcome.states.forEach { state -> assertIs<TsMethodResult.Success>(state.methodResult) }
    }

    private fun assertFrontendRejectedValue(methodName: String, kindName: String, text: String) {
        val method = getMethod(methodName = methodName, className = "RuntimeInstanceof")

        val outcome = TsMachine(scene, options = machineOptions, tsOptions = TsOptions()).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(method))
        }

        assertEquals(TsAnalysisStopReason.EXHAUSTED, outcome.stopReason, methodName)
        assertTrue(outcome.states.isEmpty(), methodName)
        assertFalse(outcome.timedOut, methodName)
        assertFalse(outcome.engineFailed, methodName)
        assertFalse(outcome.unsupportedCall, methodName)
        assertEquals(expected = 1, actual = outcome.unsupportedPaths.size, message = methodName)

        val unsupportedValue = outcome.unsupportedPaths.single()
        val rejectedExpectedValue =
            unsupportedValue.startsWith("FRONTEND_UNSUPPORTED_VALUE: Unsupported frontend value: UnsupportedValue") &&
                "\"kindName\":\"$kindName\"" in unsupportedValue && "\"text\":\"$text\"" in unsupportedValue
        assertTrue(rejectedExpectedValue, "$methodName: $unsupportedValue")
    }

    private fun discoverConstant(methodName: String, expected: Double) {
        discoverProperties<TsTestValue.TsNumber>(
            method = getMethod(methodName = methodName, className = "RuntimeInstanceof"),
            { result -> result.number == expected },
            invariants = arrayOf({ result -> result.number == expected }),
        )
    }

    private fun analyze(methodName: String) = TsMachine(scene, options = machineOptions, tsOptions = TsOptions()).use { machine ->
        machine.analyzeWithOutcome(methods = listOf(getMethod(methodName = methodName, className = "RuntimeInstanceof")))
    }

    private fun replay(assertions: List<String>) {
        val source = buildString {
            appendLine(getResourcePath(tsPath).readText())
            assertions.forEach(::appendLine)
        }

        assertNodeReplay(
            source = source,
            directory = directory,
            name = "runtime-instanceof",
            timeoutMessage = "Node replay timed out",
        )
    }

    private val machineOptions = UMachineOptions(
        solverType = SolverType.YICES,
        stateCollectionStrategy = StateCollectionStrategy.ALL,
        stopOnCoverage = 0,
        timeout = 30.seconds,
    )
}
