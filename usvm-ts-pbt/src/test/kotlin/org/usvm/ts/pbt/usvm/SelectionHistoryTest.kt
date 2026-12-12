package org.usvm.ts.pbt.usvm

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SelectionHistoryTest {
    @Test
    fun `only the charged goal loses priority at the limit`() {
        val budget = ApproachBudget<String>(limit = 2)

        budget.charge("first")
        val beforeLimit = budget.canApproach("first")
        budget.charge("first")
        budget.charge("second")

        assertEquals(true, beforeLimit)
        assertEquals(false, budget.canApproach("first"))
        assertEquals(true, budget.canApproach("second"))
        assertEquals(3L, budget.total)
    }

    @Test
    fun `counts classify each turn even when no descriptions are retained`() {
        val history = SelectionHistory(limit = 0)
        val skip = { error("Do not build a description beyond the history limit") }

        history.record(pendingStates = 2, coverageTurnHeadId = null, selectedId = 1u, hasGoal = false, describe = skip)
        history.record(pendingStates = 1, coverageTurnHeadId = 1u, selectedId = 1u, hasGoal = true, describe = skip)
        history.record(pendingStates = 2, coverageTurnHeadId = 1u, selectedId = 1u, hasGoal = false, describe = skip)
        history.record(pendingStates = 2, coverageTurnHeadId = 1u, selectedId = 1u, hasGoal = true, describe = skip)
        val beforeChange = history.counts()
        history.record(pendingStates = 2, coverageTurnHeadId = 1u, selectedId = 2u, hasGoal = true, describe = skip)

        val counts = history.counts()
        assertEquals(5, history.omitted)
        assertEquals(0L, beforeChange.multiStateReroutes)
        assertEquals(1L, counts.originalTurns)
        assertEquals(1L, counts.singleStateCoverageTurns)
        assertEquals(1L, counts.multiStateFallbacks)
        assertEquals(1L, counts.multiStateAgreements)
        assertEquals(1L, counts.multiStateReroutes)
    }

    @Test
    fun `an old trace has unknown counts even when it contains selections`() {
        val previous = """
            {
              "evidenceStatus": "ABSENT", "initialCovered": [], "initialGoals": [], "confirmedCovered": [],
              "remainingGoals": [], "attemptedGoals": [], "attemptLimitPerGoal": 2,
              "selections": [{"evidenceRevision": 0, "stateId": 0, "statement": "return true",
                "pendingStates": 1, "goal": null, "distance": null, "originalObjectiveTurn": true, "traversedGoals": []}],
              "omittedSelections": 0, "replays": [], "diagnostics": [], "elapsedMillis": 0
            }
        """.trimIndent()

        val trace = Json.decodeFromString<UsvmEdgeGuidanceTrace>(previous)

        assertNull(trace.selectionCounts)
        assertNull(trace.selections.single().coverageTurnHeadId)
    }
}
