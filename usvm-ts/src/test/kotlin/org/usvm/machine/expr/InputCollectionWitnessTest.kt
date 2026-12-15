package org.usvm.machine.expr

import org.usvm.PathSelectionStrategy
import org.usvm.SolverType
import org.usvm.StateCollectionStrategy
import org.usvm.api.TsTest
import org.usvm.api.TsTestValue
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.machine.call.TsUnknownCallModelSelection
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import org.usvm.util.TsUnsupportedWitnessException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Resolve real source-entry states, comparing input extraction with the completed execution. */
class InputCollectionWitnessTest : TsMethodTestRunner() {
    override val scene = loadScene("/models/InputCollectionWitness.ts")
    override val tsOptions = TsOptions(eraseTypeAssertions = true, maxInputCollectionSize = 2)

    init {
        options = options.copy(
            solverType = SolverType.YICES,
            pathSelectionStrategies = listOf(PathSelectionStrategy.BFS),
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            stopOnCoverage = 0,
            stepLimit = 3_500uL,
            timeout = 30.seconds,
            solverTimeout = 1.seconds,
            collectedStatesLimit = null,
            throwExceptionOnStepFailure = true,
        )
    }

    @Test
    fun `size and input domain are independent of has registration`() {
        for (ids in listOf(emptySet(), setOf("ts.collection.has"))) {
            val selection = TsUnknownCallModelSelection.Only(ids = ids)
            for (capacity in listOf(0, 2)) {
                val config = tsOptions.copy(maxInputCollectionSize = capacity, unknownCallModelSelection = selection)

                val tests = runEntry(methodName = "sizeOnly", config = config)

                assertEquals((0..capacity).toSet(), tests.map { it.returnValue.number().toInt() }.toSet())
                for (test in tests) {
                    val map = assertIs<TsTestValue.TsMap>(test.before.parameters.single())
                    assertEquals(test.returnValue.number(), map.entries.size.toDouble())
                }
            }
        }
    }

    @Test
    fun `clear and reinsertion preserve the initial slots and expose the new order only after execution`() {
        val tests = runEntry(methodName = "overwrite")

        assertEquals(setOf(0.0, 1.0, 2.0), tests.map { it.returnValue.number() }.toSet())
        for (test in tests) {
            val before = assertIs<TsTestValue.TsMap>(test.before.parameters.single())
            val after = assertIs<TsTestValue.TsMap>(test.after.parameters.single())
            assertEquals(test.returnValue.number(), before.entries.size.toDouble())
            assertEquals(listOf(8.0 to 13.0, 7.0 to 17.0), after.numberPairs())
        }
    }

    @Test
    fun `the solver assignment for an initial value survives overwriting the live map`() {
        val tests = runEntry(methodName = "overwriteKnown")

        val overwritten = tests.filter { it.returnValue.number() == 1.0 }
        assertTrue(overwritten.isNotEmpty())
        for (test in overwritten) {
            val before = assertIs<TsTestValue.TsMap>(test.before.parameters.single())
            val after = assertIs<TsTestValue.TsMap>(test.after.parameters.single())
            assertEquals(19.0, before.numberPairs().single { it.first == 7.0 }.second)
            assertEquals(23.0, after.numberPairs().single { it.first == 7.0 }.second)
        }
    }

    @Test
    fun `set witnesses keep their original cardinality and normalize signed zero`() {
        val tests = runEntry(methodName = "replaceSet")

        assertEquals(setOf(0.0, 1.0, 2.0), tests.map { it.returnValue.number() }.toSet())
        for (test in tests) {
            val before = assertIs<TsTestValue.TsSet>(test.before.parameters.single())
            val after = assertIs<TsTestValue.TsSet>(test.after.parameters.single())
            assertEquals(test.returnValue.number(), before.values.size.toDouble())
            assertEquals(listOf(0.0, Double.NaN), after.values.map { it.number() })
        }
    }

    @Test
    fun `equal receivers share one object while distinct ones do not`() {
        val tests = runEntry(methodName = "aliases", config = tsOptions.copy(maxInputCollectionSize = 0))

        assertEquals(setOf(0.0, 1.0), tests.map { it.returnValue.number() }.toSet())
        for (test in tests) {
            val shared = test.returnValue.number() == 1.0
            for (snapshot in listOf(test.before, test.after)) {
                val (left, right) = snapshot.parameters
                assertEquals(shared, left === right)
            }
            val right = assertIs<TsTestValue.TsMap>(test.after.parameters.last())
            assertEquals(shared, right.entries.isNotEmpty())
        }
    }

    @Test
    fun `a map can be both its own key and value`() {
        val test = runEntry(methodName = "cycle", config = tsOptions.copy(maxInputCollectionSize = 0)).single()

        val before = assertIs<TsTestValue.TsMap>(test.before.parameters.single())
        val after = assertIs<TsTestValue.TsMap>(test.after.parameters.single())
        assertTrue(before.entries.isEmpty())
        assertSame(after, test.returnValue)
        assertSame(after, after.entries.single().first)
        assertSame(after, after.entries.single().second)
    }

    @Test
    fun `a static initializer captures its empty map before insertion`() {
        val test = runEntry(methodName = "update", owner = "StaticCollectionWitness", environment = true).single()

        val before = assertIs<TsTestValue.TsMap>(
            test.before.globals.values
                .flatten()
                .single()
                .value,
        )
        val after = assertIs<TsTestValue.TsMap>(
            test.after.globals.values
                .flatten()
                .single()
                .value,
        )
        assertEquals(0.0, test.returnValue.number())
        assertTrue(before.entries.isEmpty())
        assertEquals(listOf(5.0 to 17.0), after.numberPairs())
    }

    @Test
    fun `native maps with additional own properties must not silently lose them`() {
        val config = tsOptions.copy(maxInputCollectionSize = 0)

        val error = assertFailsWith<TsUnsupportedWitnessException> {
            runEntry(methodName = "ownProperty", config = config)
        }

        assertTrue(error.message.orEmpty().contains("own properties"))
    }

    private fun runEntry(
        methodName: String,
        config: TsOptions = tsOptions,
        owner: String = "InputCollectionWitness",
        environment: Boolean = false,
    ): List<TsTest> {
        val method = getMethod(methodName = methodName, className = owner)
        val outcome = TsMachine(scene = scene, options = options, tsOptions = config).use { machine ->
            machine.analyzeWithMetadata(methods = listOf(method))
        }

        assertFalse(outcome.engineFailed, methodName)
        assertFalse(outcome.unsupportedCall, outcome.unsupportedPaths.toString())
        assertTrue(outcome.states.isNotEmpty(), methodName)
        return outcome.states.map { state ->
            val resolver = TsTestResolver()
            val inputs = resolver.resolveInputs(method = method, state = state, resolveEnvironment = environment)
            val test = resolver.resolve(method = method, state = state, resolveEnvironment = environment)

            for ((index, input) in inputs.parameters.withIndex()) {
                val before = test.before.parameters[index]
                when (input) {
                    is TsTestValue.TsMap -> assertEquals(input.entries, assertIs<TsTestValue.TsMap>(before).entries)
                    is TsTestValue.TsSet -> assertEquals(input.values, assertIs<TsTestValue.TsSet>(before).values)
                    else -> error("Expected a native collection input")
                }
            }
            test
        }
    }

    private fun TsTestValue.number() = assertIs<TsTestValue.TsNumber>(this).number

    private fun TsTestValue.TsMap.numberPairs() = entries.map { it.first.number() to it.second.number() }
}
