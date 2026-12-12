package org.usvm.ts.pbt.campaign

import org.junit.jupiter.api.Test
import org.usvm.SolverType
import org.usvm.UMachineOptions
import org.usvm.ts.pbt.backend.PropertyCoverageRequest
import org.usvm.ts.pbt.backend.PropertyRunConfiguration
import org.usvm.ts.pbt.backend.WitnessOracleOutcome
import org.usvm.ts.pbt.model.IntegerDomain
import org.usvm.ts.pbt.model.JsConcreteValue
import org.usvm.ts.pbt.model.PropertyDefinition
import org.usvm.ts.pbt.model.PropertyId
import org.usvm.ts.pbt.model.PropertyInput
import org.usvm.ts.pbt.model.TypeScriptEntryPoint
import org.usvm.ts.pbt.testResourcesRoot
import org.usvm.ts.pbt.usvm.UsvmEdgeReplayStatus
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class StatementCrossingTest {
    @Test
    fun `only native replay confirms a switch statement on an unfinished symbolic path`() {
        val expected = listOf(JsConcreteValue.number(42.0))

        val baseline = run(includeStatements = false)
        val guided = run(includeStatements = true)

        assertTrue(baseline.symbolicGoalReplays.isEmpty())
        val symbolic = assertNotNull(guided.symbolic)
        val trace = assertNotNull(symbolic.edgeGuidance)
        assertTrue(trace.initialGoals.isEmpty())
        val rare = trace.initialStatementGoals.single { goal ->
            goal.path.endsWith("subject.ts") && goal.range.start.line == 5
        }
        assertTrue(symbolic.completedInputs.none { it.inputs == expected })
        val decision = trace.replays.single { it.crossedBeforeCompletion && rare in it.statementAdditions }
        assertEquals(UsvmEdgeReplayStatus.CONFIRMED, decision.status)
        assertTrue(rare in trace.confirmedStatements)
        assertFalse(rare in trace.remainingStatementGoals)

        val receipt = guided.symbolicGoalReplays.single { it.candidate.inputs == expected }
        assertNotNull(receipt.admittedCoverage)
        assertEquals(WitnessOracleOutcome.HOLDS, receipt.replay.outcome)
        assertFalse(guided.confirmedViolation)
    }

    @Test
    fun `a failing native oracle cannot confirm a statement crossing or a symbolic violation`() {
        val expected = listOf(JsConcreteValue.number(42.0))

        val guided = run(includeStatements = true, exportName = "failsForLongPath")

        val trace = assertNotNull(guided.symbolic?.edgeGuidance)
        val decision = trace.replays.single { it.crossedBeforeCompletion && it.inputs == expected }
        assertEquals(UsvmEdgeReplayStatus.REJECTED_OR_INCOMPATIBLE, decision.status)
        assertTrue(trace.confirmedStatements.isEmpty())
        assertEquals(trace.initialStatementGoals, trace.remainingStatementGoals)
        assertTrue(guided.symbolicGoalReplays.isEmpty())
        assertFalse(guided.confirmedViolation)
    }

    @Test
    fun `priority mode checks the unfinished goal before draining completed paths`() {
        val result = run(includeStatements = true, prioritizeNativeReplay = true)

        val expected = listOf(JsConcreteValue.number(42.0))
        val replay = result.symbolicGoalReplays.single { it.candidate.inputs == expected }
        assertNotNull(replay.admittedCoverage)
        assertTrue(result.symbolicInputReplays.none { it.candidate.inputs == expected })
        assertNotNull(result.nativeReplayQueue)
        assertFalse(result.confirmedViolation)
    }

    private fun run(
        includeStatements: Boolean,
        exportName: String = "holds",
        prioritizeNativeReplay: Boolean = false,
    ): PropertyCampaignResult {
        val runner = PropertyCampaignRunner(
            sourceRoot = testResourcesRoot().resolve("properties/statement-crossing"),
            machineOptions = UMachineOptions(solverType = SolverType.YICES, stepLimit = 150u),
        )
        val property = PropertyDefinition(
            id = PropertyId("statement.crossing"),
            inputs = listOf(PropertyInput(name = "value", domain = IntegerDomain(min = -100, max = 100))),
            predicate = TypeScriptEntryPoint(module = "property.ts", exportName = exportName),
        )
        val configuration = PropertyRunConfiguration(
            seed = 42,
            numRuns = 1,
            examples = listOf(listOf(JsConcreteValue.number(1.0))),
            timeoutMillis = 60_000,
            coverageRequest = PropertyCoverageRequest(admittedOnly = true),
        )

        return runner.runArtifact(
            property = property,
            mode = PropertyCampaignMode.COVERAGE_FEEDBACK,
            configuration = configuration,
            pbtAllocationMillis = 15_000,
            completedInputLimit = 8,
            statementCoverageFeedback = includeStatements,
            prioritizeNativeReplay = prioritizeNativeReplay,
        ).result
    }
}
