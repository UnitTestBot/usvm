package org.usvm.ts.pbt.campaign

import org.junit.jupiter.api.Test
import org.usvm.ts.pbt.backend.CoverageScope
import org.usvm.ts.pbt.backend.PropertyCoverageRequest
import org.usvm.ts.pbt.backend.PropertyRunConfiguration
import org.usvm.ts.pbt.backend.PropertyRunStatus
import org.usvm.ts.pbt.backend.WitnessReductionStatus
import org.usvm.ts.pbt.backend.WitnessReplayStatus
import org.usvm.ts.pbt.model.ExecutionKind
import org.usvm.ts.pbt.model.IntegerDomain
import org.usvm.ts.pbt.model.JsConcreteValue
import org.usvm.ts.pbt.model.PropertyDefinition
import org.usvm.ts.pbt.model.PropertyId
import org.usvm.ts.pbt.model.PropertyInput
import org.usvm.ts.pbt.model.TypeScriptEntryPoint
import org.usvm.ts.pbt.testResourcesRoot
import org.usvm.ts.pbt.usvm.UsvmEdgeReplayStatus
import org.usvm.ts.pbt.usvm.UsvmPropertySearchStatus
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GuidedPropertyCampaignTest {
    private val root = testResourcesRoot().resolve("properties/campaign")
    private val runner = PropertyCampaignRunner(sourceRoot = root)
    private val configuration = PropertyRunConfiguration(seed = 355, numRuns = 1, timeoutMillis = 60_000)

    @Test
    fun `one real PBT batch changes the next symbolic work for the same original property`() {
        val positive = run(exportName = "branchHolds", examples = listOf(1))
        val negative = run(exportName = "branchHolds", examples = listOf(-1))

        val positiveTrace = assertNotNull(positive.result.symbolic?.edgeGuidance)
        val negativeTrace = assertNotNull(negative.result.symbolic?.edgeGuidance)
        val positiveChoice = positiveTrace.selections.first { it.pendingStates > 1 && it.distance == 0 }
        val negativeChoice = negativeTrace.selections.first { it.pendingStates > 1 && it.distance == 0 }
        assertEquals(false, positiveChoice.goal?.outcome)
        assertEquals(true, negativeChoice.goal?.outcome)
        assertTrue(positiveTrace.replays.any { it.status == UsvmEdgeReplayStatus.CONFIRMED })
        assertTrue(negativeTrace.replays.any { it.status == UsvmEdgeReplayStatus.CONFIRMED })
        assertTrue(positiveTrace.remainingGoals.isEmpty())
        assertTrue(negativeTrace.remainingGoals.isEmpty())
        assertEquals(1, positive.result.concrete?.numRuns)
        val observations = assertNotNull(positive.result.concrete?.observations)
        assertEquals(1, observations.invocations.size)
        assertEquals(UsvmPropertySearchStatus.NO_VIOLATION_REACHED, positive.result.symbolic?.status)
    }

    @Test
    fun `covered prefixes remain traversable for an uncovered nested edge`() {
        val artifact = run(exportName = "nestedHolds", examples = listOf(1))

        val trace = assertNotNull(artifact.result.symbolic?.edgeGuidance)
        val missingNested = trace.initialGoals.single { it.outcome }
        assertTrue(trace.replays.any { missingNested in it.additions }, trace.toString())
        assertTrue(trace.remainingGoals.isEmpty(), trace.toString())
        assertEquals(UsvmPropertySearchStatus.NO_VIOLATION_REACHED, artifact.result.symbolic?.status)
    }

    @Test
    fun `native statement evidence directs a replay when the source switch supplies no exact edge`() {
        val baseline = run(exportName = "severityHolds", examples = listOf(1))
        val combined = run(
            exportName = "severityHolds",
            examples = listOf(1),
            statementCoverageFeedback = true,
        )

        val baselineTrace = assertNotNull(baseline.result.symbolic?.edgeGuidance)
        val combinedTrace = assertNotNull(combined.result.symbolic?.edgeGuidance)
        assertTrue(baselineTrace.initialGoals.isEmpty())
        assertTrue(baselineTrace.replays.isEmpty())
        assertTrue(combinedTrace.initialGoals.isEmpty())
        val rare = combinedTrace.initialStatementGoals.single { statement ->
            val sourceLine = Files.readAllLines(root.resolve("GuidedSubject.ts"))[statement.range.start.line - 1]
            sourceLine.trim() == "return 3;"
        }
        val selected = combinedTrace.selections.any { it.statementGoal == rare && !it.originalObjectiveTurn }
        assertTrue(selected, combinedTrace.toString())
        val replay = combinedTrace.replays.single { rare in it.statementAdditions }
        assertEquals(UsvmEdgeReplayStatus.CONFIRMED, replay.status)
        assertEquals(listOf(JsConcreteValue.number(42.0)), replay.inputs)
        assertTrue(rare in combinedTrace.attemptedStatementGoals)
        assertTrue(rare in combinedTrace.confirmedStatements)
        assertTrue(rare !in combinedTrace.remainingStatementGoals)
        assertEquals(UsvmPropertySearchStatus.NO_VIOLATION_REACHED, combined.result.symbolic?.status)
    }

    @Test
    fun `saturated coverage still finds and natively confirms an original defect and saves the full trace`() {
        val artifact = run(exportName = "branchDifferent", examples = listOf(-1, 3), shrinkWitness = false)
        val path = Files.createTempFile("guided-campaign-", ".json")

        try {
            artifact.write(path)
            val restored = PropertyCampaignArtifact.read(path)

            val symbolic = assertNotNull(restored.result.symbolic)
            val trace = assertNotNull(symbolic.edgeGuidance)
            assertTrue(trace.initialGoals.isEmpty(), trace.toString())
            assertTrue(trace.selections.isNotEmpty())
            assertTrue(trace.selections.all { it.originalObjectiveTurn })
            assertEquals(UsvmPropertySearchStatus.VIOLATION_REACHED, symbolic.status)
            assertEquals(WitnessReplayStatus.CONFIRMED_PROPERTY_VIOLATION, restored.result.confirmation?.status)
            assertEquals(WitnessReductionStatus.DISABLED, restored.result.confirmation?.reduction?.status)
            assertEquals(artifact.result.symbolic?.edgeGuidance, trace)
            assertEquals(artifact.result.symbolic?.diagnostics, symbolic.diagnostics)
            assertEquals(15_000L, restored.pbtAllocationMillis)
            assertTrue(restored.result.confirmedViolation)
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun `sequential retains the no guidance control with the same explicit allocation`() {
        val artifact = runner.runArtifact(
            property = property(exportName = "branchHolds"),
            mode = PropertyCampaignMode.SEQUENTIAL,
            configuration = configuration.copy(examples = examples(1)),
            pbtAllocationMillis = 15_000,
        )

        assertEquals(PropertyRunStatus.SUCCESS, artifact.result.concrete?.status)
        assertNull(artifact.result.symbolic?.edgeGuidance)
        assertEquals(UsvmPropertySearchStatus.NO_VIOLATION_REACHED, artifact.result.symbolic?.status)
    }

    @Test
    fun `PBT phase timeout leaves an explicit diagnostic and does not consume the symbolic remainder`() {
        val property = property(exportName = "delayedHolds").copy(
            predicate = TypeScriptEntryPoint(
                module = MODULE,
                exportName = "delayedHolds",
                executionKind = ExecutionKind.ASYNC,
            ),
        )

        val artifact = runner.runArtifact(
            property = property,
            mode = PropertyCampaignMode.COVERAGE_FEEDBACK,
            configuration = configuration.copy(timeoutMillis = 30_000),
            pbtAllocationMillis = 1_000,
        )

        assertNull(artifact.result.concrete)
        assertEquals(UsvmPropertySearchStatus.UNSUPPORTED, artifact.result.symbolic?.status)
        assertTrue(artifact.result.diagnostic?.contains("PBT allocation expired") == true)
        assertEquals(PropertyCampaignStop.COMPLETED, artifact.result.stop)
    }

    @Test
    fun `runtime limitation reason and source survive the ordinary artifact roundtrip`() {
        val property = property(exportName = "growthLimit").copy(
            inputs = listOf(PropertyInput(name = "value", domain = IntegerDomain(min = 1000, max = 1000))),
        )
        val artifact = runner.runArtifact(
            property = property,
            mode = PropertyCampaignMode.SYMBOLIC_ONLY,
            configuration = configuration,
        )
        val path = Files.createTempFile("runtime-limitation-campaign-", ".json")

        try {
            artifact.write(path)
            val restored = PropertyCampaignArtifact.read(path)

            assertEquals(UsvmPropertySearchStatus.UNSUPPORTED, restored.result.symbolic?.status)
            val diagnostic = assertNotNull(restored.result.symbolic).diagnostics
                .single { it.code == "usvm.runtime.array-index-growth" }
            assertTrue(diagnostic.message.contains("array index write"), diagnostic.message)
            assertTrue(diagnostic.path.contains(MODULE), diagnostic.toString())
            assertEquals(artifact.result.symbolic?.diagnostics, restored.result.symbolic?.diagnostics)
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun `generated tuples reach the symbolic query without restricting a satisfiable search`() {
        val inputs = listOf("left", "right").map { name ->
            PropertyInput(name = name, domain = IntegerDomain(min = -100, max = 100))
        }
        val property = property(exportName = "pairHolds").copy(inputs = inputs)

        val artifact = runner.runArtifact(
            property = property,
            mode = PropertyCampaignMode.COVERAGE_FEEDBACK,
            configuration = configuration.copy(numRuns = 8),
            pbtAllocationMillis = 15_000,
            maxInputRetries = 2,
        )

        val observations = assertNotNull(artifact.result.concrete?.observations)
        val retries = assertNotNull(artifact.result.symbolic?.solverStatistics?.inputRetries)
        val distinct = observations.invocations.map { it.input.value }.distinct()
        assertTrue(distinct.isNotEmpty())
        assertEquals(distinct.size, retries.distinctTuples)
        assertEquals(2, retries.limit)
        assertTrue(retries.retries <= retries.limit)
        assertEquals(UsvmPropertySearchStatus.NO_VIOLATION_REACHED, artifact.result.symbolic?.status)
    }

    private fun run(
        exportName: String,
        examples: List<Int>,
        shrinkWitness: Boolean = true,
        statementCoverageFeedback: Boolean = false,
    ) = runner.runArtifact(
        property = property(exportName),
        mode = PropertyCampaignMode.COVERAGE_FEEDBACK,
        configuration = configuration.copy(
            numRuns = examples.size,
            examples = examples.map { listOf(JsConcreteValue.number(it.toDouble())) },
            coverageRequest = PropertyCoverageRequest(scopes = setOf(CoverageScope.SOURCE_UNDER_TEST)),
        ),
        pbtAllocationMillis = 15_000,
        shrinkWitness = shrinkWitness,
        statementCoverageFeedback = statementCoverageFeedback,
    )

    private fun property(exportName: String) = PropertyDefinition(
        id = PropertyId("campaign.guided.$exportName"),
        inputs = listOf(PropertyInput(name = "value", domain = IntegerDomain(min = -100, max = 100))),
        predicate = TypeScriptEntryPoint(module = MODULE, exportName = exportName),
    )

    private fun examples(value: Int) = listOf(listOf(JsConcreteValue.number(value.toDouble())))

    private companion object {
        const val MODULE = "GuidedProperties.ts"
    }
}
