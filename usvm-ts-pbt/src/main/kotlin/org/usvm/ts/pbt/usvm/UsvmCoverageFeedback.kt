package org.usvm.ts.pbt.usvm

import kotlinx.serialization.Serializable
import org.usvm.ts.pbt.backend.PropertyCoverageArtifact
import org.usvm.ts.pbt.backend.PropertyRunResult
import org.usvm.ts.pbt.backend.SourceRange
import org.usvm.ts.pbt.backend.WitnessNativeReplay
import org.usvm.ts.pbt.model.JsConcreteValue

/** Concrete feedback for the original property analysis. A replay must execute exactly [inputs]. */
data class UsvmCoverageFeedback(
    val initialCoverage: PropertyCoverageArtifact?,
    val nativeReplay: ((inputs: List<JsConcreteValue>) -> WitnessNativeReplay?)? = null,
    val replay: (inputs: List<JsConcreteValue>) -> PropertyRunResult? = { null },
    /** Also replay original inputs available at edges or enabled statement goals on unfinished paths. */
    val nativeCrossingReplay: ((List<JsConcreteValue>, List<UsvmCompletedInput>) -> WitnessNativeReplay?)? = null,
    val crossingInputLimit: Int = 0,
    /** Also guide on exactly mapped source statement records with zero native hits. */
    val includeStatements: Boolean = false,
    val inputHints: UsvmInputHints? = null,
    /** Only reroutes toward sites ahead of this path count. Null retains unrestricted guidance. */
    val maxApproachReroutesPerGoal: Int? = null,
    /** When set, only an accepted native replay can discharge the violation target. */
    val verifyViolation: ((UsvmPropertySearchResult) -> Boolean)? = null,
    /** Admitted examples used to evaluate symbolic branches, independently of solver retries. */
    val coveredPathInputs: UsvmInputHints? = null,
    /** Optional branch observations for ordering the ordinary search, never for confirming an edge. */
    val decisionHistory: DecisionHistory? = null,
) {
    init {
        require(maxApproachReroutesPerGoal == null || maxApproachReroutesPerGoal >= 0)
        require(coveredPathInputs == null || verifyViolation != null) {
            "Covered path search requires native confirmation"
        }
    }

    constructor(
        initialCoverage: PropertyCoverageArtifact?,
        replay: (inputs: List<JsConcreteValue>) -> PropertyRunResult?,
    ) : this(initialCoverage = initialCoverage, nativeReplay = null, replay = replay)
}

/** Why a report can or cannot supply exact coverage goals for this property/source snapshot. */
@Serializable
enum class UsvmCoverageEvidenceStatus {
    ABSENT,
    STALE,
    UNSUPPORTED,
    NO_ADMITTED_INPUTS,
    EXACT,
    PARTIAL,
}

/** Distinguishes a CFG edge from either of its endpoint statements. */
@Serializable
data class UsvmCoverageEdge(
    val method: String,
    val conditionIndex: Int,
    val successorIndex: Int,
    val outcome: Boolean,
)

/** The exact native source record used to confirm a statement goal. */
@Serializable
data class UsvmCoverageStatement(val path: String, val range: SourceRange)

/** A real queue decision made during the original predicate analysis. */
@Serializable
data class UsvmEdgeSelection(
    val evidenceRevision: Int,
    val stateId: UInt,
    val statement: String,
    val pendingStates: Int,
    val goal: UsvmCoverageEdge?,
    val distance: Int?,
    val originalObjectiveTurn: Boolean,
    val traversedGoals: Set<UsvmCoverageEdge>,
    val statementGoal: UsvmCoverageStatement? = null,
    val traversedStatementGoals: Set<UsvmCoverageStatement> = emptySet(),
    /** BFS head before a coverage turn, including fallback. Absent on original turns and in older traces. */
    val coverageTurnHeadId: UInt? = null,
)

/** Disjoint counts across the entire search, including decisions omitted from the bounded trace. */
@Serializable
data class UsvmSelectionCounts(
    val originalTurns: Long,
    val singleStateCoverageTurns: Long,
    val multiStateFallbacks: Long,
    val multiStateAgreements: Long,
    val multiStateReroutes: Long,
)

/** Concrete confirmation outcomes; none except CONFIRMED can add edges. */
@Serializable
enum class UsvmEdgeReplayStatus {
    CONFIRMED,
    EDGE_MISMATCH,
    STATEMENT_MISMATCH,
    REJECTED_OR_INCOMPATIBLE,
    NOT_RUN,
    REPLAY_FAILED,
}

/** A bounded exact-input native replay and its effect on the shared edge set. */
@Serializable
data class UsvmEdgeReplay(
    val inputs: List<JsConcreteValue>,
    val status: UsvmEdgeReplayStatus,
    val additions: Set<UsvmCoverageEdge>,
    val remainingGoals: Set<UsvmCoverageEdge>,
    val elapsedMillis: Long,
    val statementAdditions: Set<UsvmCoverageStatement> = emptySet(),
    val remainingStatementGoals: Set<UsvmCoverageStatement> = emptySet(),
    val crossedBeforeCompletion: Boolean = false,
)

/** Bounded history; symbolic reachability never updates [confirmedCovered]. */
@Serializable
data class UsvmEdgeGuidanceTrace(
    val evidenceStatus: UsvmCoverageEvidenceStatus,
    val initialCovered: Set<UsvmCoverageEdge>,
    val initialGoals: Set<UsvmCoverageEdge>,
    val confirmedCovered: Set<UsvmCoverageEdge>,
    val remainingGoals: Set<UsvmCoverageEdge>,
    val attemptedGoals: Set<UsvmCoverageEdge>,
    val attemptLimitPerGoal: Int,
    val selections: List<UsvmEdgeSelection>,
    val omittedSelections: Int,
    val replays: List<UsvmEdgeReplay>,
    val diagnostics: List<String>,
    val elapsedMillis: Long,
    val initialStatementGoals: Set<UsvmCoverageStatement> = emptySet(),
    /** Previously zero-hit source records confirmed by native replay. */
    val confirmedStatements: Set<UsvmCoverageStatement> = emptySet(),
    val remainingStatementGoals: Set<UsvmCoverageStatement> = emptySet(),
    val attemptedStatementGoals: Set<UsvmCoverageStatement> = emptySet(),
    /** Null when the producer did not track the original queue head. */
    val selectionCounts: UsvmSelectionCounts? = null,
    val maxApproachReroutesPerGoal: Int? = null,
    val approachReroutes: Long? = null,
    val goalsAtApproachLimit: Int? = null,
    val coveredPaths: UsvmCoveredPathStatistics? = null,
)

/** Paths are reconstructed in USVM. Only the native backend can certify a violation. */
@Serializable
data class UsvmCoveredPathStatistics(
    val startedInputs: Int,
    val checkedPaths: Int,
    val representedEdges: Set<UsvmCoverageEdge>,
    val incompleteReplay: Boolean,
    val rejectedCandidates: Int,
    val confirmedOnRoute: Boolean,
    /** A predicate branch was explored freely after following a model through the subject. */
    val confirmedAfterRelease: Boolean,
)
