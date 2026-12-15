package org.usvm.machine.expr

import org.usvm.SolverType
import org.usvm.StateCollectionStrategy
import org.usvm.api.TsTestValue
import org.usvm.machine.TsMachine
import org.usvm.machine.TsOptions
import org.usvm.util.TsMethodTestRunner
import org.usvm.util.TsTestResolver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class CollectionIteratorLimitTest : TsMethodTestRunner() {
    override val scene = loadScene("/models/CollectionIteratorLimit.ts")
    override val tsOptions = TsOptions(eraseTypeAssertions = true)

    @Test
    fun `each map iterator owns its limit and leaves later entries readable`() {
        checkReturns(methodName = "live", expected = listOf(0, 1, 2, 2))
    }

    @Test
    fun `implicit set traversal respects zero one two and unlimited yields`() {
        checkReturns(methodName = "implicit", expected = listOf(0, 11, 30, 30))
    }

    @Test
    fun `reject negative iterator limit`() {
        assertFailsWith<IllegalArgumentException> { TsOptions(maxCollectionIteratorYields = -1) }
    }

    private fun checkReturns(methodName: String, expected: List<Int>) {
        val method = getMethod(methodName = methodName, className = "CollectionIteratorLimit")
        val config = options.copy(
            solverType = SolverType.YICES,
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            collectedStatesLimit = null,
            stopOnCoverage = 0,
            stepLimit = 3_500uL,
            timeout = 30.seconds,
            solverTimeout = 1.seconds,
            throwExceptionOnStepFailure = true,
        )

        for ((limit, answer) in listOf(0, 1, 2, null).zip(expected)) {
            val settings = tsOptions.copy(maxCollectionIteratorYields = limit)

            TsMachine(scene = scene, options = config, tsOptions = settings).use { machine ->
                val analysis = machine.analyzeWithMetadata(methods = listOf(method))
                val actual = analysis.states.map { state ->
                    val value = TsTestResolver().resolve(method, state).returnValue
                    assertIs<TsTestValue.TsNumber>(value).number
                }

                assertFalse(analysis.engineFailed)
                assertTrue(analysis.unsupportedPaths.isEmpty(), analysis.unsupportedPaths.toString())
                assertEquals(setOf(answer.toDouble()), actual.toSet(), "Yield limit $limit")
            }
        }
    }
}
