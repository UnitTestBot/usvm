package org.usvm.ts.pbt.campaign

import org.junit.jupiter.api.Test
import org.usvm.ts.pbt.backend.CoverageScope
import org.usvm.ts.pbt.backend.PropertyCoverageRequest
import org.usvm.ts.pbt.backend.PropertyRunConfiguration
import org.usvm.ts.pbt.backend.PropertyRunStatus
import org.usvm.ts.pbt.backend.WitnessAdmission
import org.usvm.ts.pbt.backend.WitnessOracleOutcome
import org.usvm.ts.pbt.backend.WitnessReplayStatus
import org.usvm.ts.pbt.model.BooleanDomain
import org.usvm.ts.pbt.model.IntegerDomain
import org.usvm.ts.pbt.model.JsConcreteValue
import org.usvm.ts.pbt.model.PropertyDefinition
import org.usvm.ts.pbt.model.PropertyId
import org.usvm.ts.pbt.model.PropertyInput
import org.usvm.ts.pbt.model.TypeScriptEntryPoint
import org.usvm.ts.pbt.observation.ObservationAdmission
import org.usvm.ts.pbt.observation.ObservationOutcome
import org.usvm.ts.pbt.testResourcesRoot
import org.usvm.ts.pbt.usvm.UsvmPropertySearchStatus
import org.usvm.ts.pbt.usvm.UsvmPropertyViolationTarget
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoveredPathCampaignTest {
    private val runner = PropertyCampaignRunner(sourceRoot = testResourcesRoot().resolve("properties/covered-paths"))
    private val examples = listOf(listOf(JsConcreteValue.number(1.0)), listOf(JsConcreteValue.number(-1.0)))

    @Test
    fun `a late branch gets a representative without changing the native run or the record limit`() {
        val samples = ((1..64).map { -it.toDouble() } + 1.0).map { listOf(JsConcreteValue.number(it)) }

        fun observe(preferCoverage: Boolean) = runCampaign(
            predicate = "resultIsNonzero",
            precondition = "nonzeroInput",
            samples = samples,
            maxCoveredPaths = 2,
            preferCoverage = preferCoverage,
        )

        val prefix = observe(preferCoverage = false)
        val selected = observe(preferCoverage = true)

        for (result in listOf(prefix, selected)) {
            val concrete = assertNotNull(result.concrete, result.diagnostic)
            assertEquals(PropertyRunStatus.SUCCESS, concrete.status)
            assertEquals(65, concrete.coverage?.admittedInvocations)
            val observations = assertNotNull(concrete.observations)
            assertEquals(64, observations.invocations.size)
            assertEquals(1, observations.droppedInvocations)
            assertFalse(result.confirmedViolation)
        }
        val before = assertNotNull(prefix.symbolic?.edgeGuidance)
        val after = assertNotNull(selected.symbolic?.edgeGuidance)
        assertEquals(2, before.initialCovered.size)
        assertEquals(before.initialCovered, after.initialCovered)
        assertEquals(1, before.coveredPaths?.representedEdges?.size)
        assertEquals(after.initialCovered, after.coveredPaths?.representedEdges)
        assertEquals(2, after.coveredPaths?.checkedPaths)

        val last = assertNotNull(selected.concrete?.observations).invocations.last()
        assertEquals(64, last.invocationId)
        assertEquals(JsConcreteValue.Array(samples.last()), last.input.value)
    }

    @Test
    fun `a covered path can violate a property with a different input`() {
        val result = runCampaign(predicate = "resultIsNonzero")

        assertSaturatedSubject(result)
        assertZeroConfirmedOnRoute(result)
    }

    @Test
    fun `the successful predicate branch is not forced when searching for a violation`() {
        val result = runCampaign(predicate = "checkWithBranch")

        assertSaturatedSubject(result)
        assertZeroConfirmedOnRoute(result, released = true)
    }

    @Test
    fun `one covered path pays for both branches of the predicate`() {
        val result = runCampaign(
            predicate = "checkWithBranch",
            samples = listOf(listOf(JsConcreteValue.number(1.0))),
            maxCoveredPaths = 1,
        )

        val guidance = assertNotNull(result.symbolic?.edgeGuidance)
        val paths = assertNotNull(guidance.coveredPaths)
        assertEquals(1, paths.checkedPaths)
        assertEquals(1, guidance.initialCovered.size)
        assertEquals(guidance.initialCovered, paths.representedEdges)
        assertZeroConfirmedOnRoute(result, released = true)
    }

    @Test
    fun `generated fast-check examples supply models without explicit samples`() {
        val result = runCampaign(
            predicate = "resultIsNonzero",
            precondition = "nonzeroInput",
            samples = emptyList(),
            numRuns = 16,
        )

        val guidance = assertNotNull(result.symbolic?.edgeGuidance)
        val paths = assertNotNull(guidance.coveredPaths)
        assertTrue(paths.startedInputs > 0)
        assertEquals(2, guidance.initialCovered.size)
        assertEquals(2, paths.checkedPaths)
        assertEquals(guidance.initialCovered, paths.representedEdges)
        assertFalse(result.confirmedViolation)
    }

    @Test
    fun `two samples on the same path only consume one path from the budget`() {
        val inputs = listOf(1.0, 2.0, -1.0).map { listOf(JsConcreteValue.number(it)) }

        val result = runCampaign(
            predicate = "resultIsNonzero",
            precondition = "nonzeroInput",
            samples = inputs,
            maxCoveredPaths = 2,
        )

        val guidance = assertNotNull(result.symbolic?.edgeGuidance)
        val paths = assertNotNull(guidance.coveredPaths)
        assertEquals(3, paths.startedInputs)
        assertEquals(2, paths.checkedPaths)
        assertEquals(2, guidance.initialCovered.size)
        assertEquals(guidance.initialCovered, paths.representedEdges)
        assertFalse(result.confirmedViolation)
    }

    @Test
    fun `the original selector can find a violation outside the sampled route`() {
        val result = runCampaign(
            predicate = "resultIsNonzero",
            samples = listOf(listOf(JsConcreteValue.number(-1.0))),
            maxCoveredPaths = 1,
        )

        val guidance = assertNotNull(result.symbolic?.edgeGuidance)
        val paths = assertNotNull(guidance.coveredPaths)
        assertTrue(guidance.initialGoals.isNotEmpty())
        assertFalse(paths.confirmedOnRoute)
        assertFalse(paths.confirmedAfterRelease)
        assertTrue(result.confirmedViolation)
        assertEquals(listOf(JsConcreteValue.number(0.0)), result.confirmation?.candidate?.inputs)
    }

    @Test
    fun `the precondition still excludes zero on a covered path`() {
        val result = runCampaign(predicate = "resultIsNonzero", precondition = "nonzeroInput")

        assertSaturatedSubject(result)
        val symbolic = assertNotNull(result.symbolic)
        val routes = assertNotNull(symbolic.edgeGuidance?.coveredPaths)
        assertEquals(2, routes.startedInputs)
        assertEquals(2, routes.checkedPaths)
        assertFalse(routes.incompleteReplay)
        assertEquals(symbolic.edgeGuidance?.initialCovered, routes.representedEdges)
        assertFalse(routes.confirmedOnRoute)
        assertEquals(UsvmPropertySearchStatus.NO_VIOLATION_REACHED, symbolic.status)
        assertNull(symbolic.target)
        assertNull(result.confirmation)
        assertFalse(result.confirmedViolation)
    }

    @Test
    fun `paths sharing covered edges remain distinct after two independent decisions`() {
        val property = PropertyDefinition(
            id = PropertyId("covered.paths.bucketIsPositive"),
            inputs = listOf(
                PropertyInput(name = "value", domain = IntegerDomain(min = -100, max = 100)),
                PropertyInput(name = "priority", domain = BooleanDomain),
            ),
            predicate = TypeScriptEntryPoint(module = "bucket-property.ts", exportName = "bucketIsPositive"),
        )
        // The first two inputs cover all edges. The last two add only new combinations.
        val samples = listOf(
            listOf(JsConcreteValue.number(1.0), JsConcreteValue.Boolean(value = true)),
            listOf(JsConcreteValue.number(-1.0), JsConcreteValue.Boolean(value = false)),
            listOf(JsConcreteValue.number(1.0), JsConcreteValue.Boolean(value = false)),
            listOf(JsConcreteValue.number(-1.0), JsConcreteValue.Boolean(value = true)),
        )
        val configuration = PropertyRunConfiguration(
            seed = 355,
            numRuns = samples.size,
            examples = samples,
            timeoutMillis = 60_000,
            coverageRequest = PropertyCoverageRequest(scopes = setOf(CoverageScope.SOURCE_UNDER_TEST)),
        )

        val result = runner.runArtifact(
            property = property,
            mode = PropertyCampaignMode.COVERAGE_FEEDBACK,
            configuration = configuration,
            pbtAllocationMillis = 15_000,
            maxCoveredPaths = 4,
        ).result

        val concrete = assertNotNull(result.concrete, result.diagnostic)
        assertEquals(PropertyRunStatus.SUCCESS, concrete.status)
        assertEquals(4, concrete.coverage?.admittedInvocations)
        val symbolic = assertNotNull(result.symbolic, result.diagnostic)
        val guidance = assertNotNull(symbolic.edgeGuidance)
        val paths = assertNotNull(guidance.coveredPaths)
        assertEquals(4, guidance.initialCovered.size)
        assertTrue(guidance.initialGoals.isEmpty())
        assertEquals(4, paths.startedInputs)
        assertEquals(4, paths.checkedPaths)
        assertEquals(guidance.initialCovered, paths.representedEdges)
        assertFalse(paths.incompleteReplay)
        assertEquals(UsvmPropertySearchStatus.NO_VIOLATION_REACHED, symbolic.status)
        assertFalse(result.confirmedViolation)
    }

    private fun assertSaturatedSubject(result: PropertyCampaignResult) {
        assertEquals(PropertyCampaignStop.COMPLETED, result.stop, result.diagnostic)
        val concrete = assertNotNull(result.concrete, result.diagnostic)
        assertEquals(PropertyRunStatus.SUCCESS, concrete.status)
        val observations = assertNotNull(concrete.observations)
        assertEquals(examples.map { JsConcreteValue.Array(it) }, observations.invocations.map { it.input.value })
        observations.invocations.forEach { invocation ->
            assertEquals(ObservationAdmission.ADMITTED, invocation.admission)
            assertEquals(ObservationOutcome.HOLDS, invocation.outcome)
        }

        val trace = assertNotNull(result.symbolic?.edgeGuidance)
        assertEquals(setOf(true, false), trace.initialCovered.map { it.outcome }.toSet(), trace.toString())
        assertTrue(trace.initialGoals.isEmpty(), trace.toString())
    }

    private fun assertZeroConfirmedOnRoute(result: PropertyCampaignResult, released: Boolean = false) {
        val symbolic = assertNotNull(result.symbolic)
        val routes = assertNotNull(symbolic.edgeGuidance?.coveredPaths)
        assertTrue(routes.startedInputs > 0)
        assertTrue(routes.checkedPaths > 0)
        assertEquals(!released, routes.confirmedOnRoute, routes.toString())
        assertEquals(released, routes.confirmedAfterRelease)
        assertEquals(UsvmPropertySearchStatus.VIOLATION_REACHED, symbolic.status)
        assertEquals(UsvmPropertyViolationTarget.PREDICATE_FALSE, symbolic.target)
        assertEquals(listOf(JsConcreteValue.number(0.0)), symbolic.inputs)

        val confirmation = assertNotNull(result.confirmation)
        assertEquals(symbolic.inputs, confirmation.candidate.inputs)
        assertEquals(WitnessReplayStatus.CONFIRMED_PROPERTY_VIOLATION, confirmation.status)
        assertEquals(WitnessAdmission.ADMITTED, confirmation.originalReplay?.admission)
        assertEquals(WitnessOracleOutcome.FALSE, confirmation.originalReplay?.outcome)
        assertTrue(result.confirmedViolation)
    }

    private fun runCampaign(
        predicate: String,
        precondition: String? = null,
        samples: List<List<JsConcreteValue>> = examples,
        maxCoveredPaths: Int = 8,
        numRuns: Int = samples.size,
        preferCoverage: Boolean = false,
    ): PropertyCampaignResult {
        val property = PropertyDefinition(
            id = PropertyId("covered.paths.$predicate"),
            inputs = listOf(PropertyInput(name = "value", domain = IntegerDomain(min = -100, max = 100))),
            predicate = TypeScriptEntryPoint(module = "property.ts", exportName = predicate),
            precondition = precondition?.let { TypeScriptEntryPoint(module = "property.ts", exportName = it) },
        )
        val configuration = PropertyRunConfiguration(
            seed = 355,
            numRuns = numRuns,
            examples = samples,
            timeoutMillis = 60_000,
            coverageRequest = PropertyCoverageRequest(scopes = setOf(CoverageScope.SOURCE_UNDER_TEST)),
        )

        return runner.runArtifact(
            property = property,
            mode = PropertyCampaignMode.COVERAGE_FEEDBACK,
            configuration = configuration,
            pbtAllocationMillis = 15_000,
            shrinkWitness = false,
            maxCoveredPaths = maxCoveredPaths,
            preferCoverage = preferCoverage,
        ).result
    }
}
