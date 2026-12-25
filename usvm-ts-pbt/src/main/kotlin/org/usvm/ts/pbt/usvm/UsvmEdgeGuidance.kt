package org.usvm.ts.pbt.usvm

import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.model.EtsStmt
import org.usvm.UPathSelector
import org.usvm.machine.TsConcreteMethodCallStmt
import org.usvm.machine.TsEntryPointGuardResultStmt
import org.usvm.machine.TsGraph
import org.usvm.machine.TsMethodCall
import org.usvm.machine.state.TsState
import org.usvm.ps.BfsPathSelector
import org.usvm.ps.createClosestToUncoveredRandomPathSelector
import org.usvm.ts.pbt.backend.PropertyCoverageArtifact
import org.usvm.ts.pbt.backend.PropertyFailureKind
import org.usvm.ts.pbt.backend.PropertyRunResult
import org.usvm.ts.pbt.backend.PropertyRunStatus
import org.usvm.ts.pbt.backend.WitnessAdmission
import org.usvm.ts.pbt.backend.WitnessNativeReplay
import org.usvm.ts.pbt.backend.WitnessOracleOutcome
import org.usvm.ts.pbt.coverage.captureCoverageIdentity
import org.usvm.ts.pbt.manifest.PropertyManifest
import org.usvm.ts.pbt.mapping.EtsCoverageMapping
import org.usvm.ts.pbt.mapping.EtsMappingStatus
import org.usvm.ts.pbt.mapping.PropertyEtsMapper
import org.usvm.ts.pbt.mapping.PropertyEtsMappingArtifact
import org.usvm.ts.pbt.model.JsConcreteValue
import java.nio.file.Path
import java.util.concurrent.CancellationException
import kotlin.random.Random
import kotlin.time.TimeSource

/** Schedules goals derived from concrete coverage without adding path constraints. */
internal class UsvmEdgeGuidance(
    private val scene: EtsScene,
    private val manifest: PropertyManifest,
    mapping: PropertyEtsMappingArtifact,
    private val feedback: UsvmCoverageFeedback,
    private val selectionSupported: Boolean,
    private val random: Random,
) {
    private val roots = mapping.provenance.sourceRoots.map(Path::of)
    private val started = TimeSource.Monotonic.markNow()
    private val identity = captureCoverageIdentity(manifest, roots)
    private val targets = linkedMapOf<Goal, GoalTarget>()
    private val goalsBySite = hashMapOf<EtsStmt, MutableSet<Goal>>()
    private val crossings = PathGoalIndex<EtsStmt, Goal>(
        isBoundary = { it is TsEntryPointGuardResultStmt },
        goalsAt = { goalsBySite[it].orEmpty() },
        requiredSuccessor = { targets.getValue(it).successor },
    )
    private val covered = linkedSetOf<Goal>()
    private val attempted = linkedSetOf<Goal>()
    private val attemptsByGoal = hashMapOf<Goal, Int>()
    private val policy = CoverageSelector.configured()
    private val approachLimit: Int?
    private val approaches: ApproachBudget<Goal>
    private val hints: CoverageHints<Goal>?
    private val crossingSnapshots = hashSetOf<Goal>()
    private val crossingCandidates = linkedMapOf<List<JsConcreteValue>, MutableSet<Goal>>()
    private val replayedInputs = hashSetOf<List<JsConcreteValue>>()
    private val history = SelectionHistory(limit = MAX_RECORDED_SELECTIONS)
    private val replays = mutableListOf<UsvmEdgeReplay>()
    private val diagnostics = mutableListOf<String>()
    private var revision = 0
    private val evidenceStatus: UsvmCoverageEvidenceStatus
    private val initialCovered: Set<Goal>
    private val initialGoals: Set<Goal>
    private var available: Set<Goal>
    private var paths: CoveredPathSelector? = null
    private var decisionRanking: DecisionRanking? = null
    private var rejectedCandidates = 0
    val onRoute: Boolean get() = paths?.onRoute == true

    init {
        val evidence = evaluateEvidence(feedback.initialCoverage)
        evidenceStatus = evidence.status
        evidence.observations.forEach { (goal, target, hits) ->
            addTarget(goal, target)
            if (hits > 0) covered += goal
        }
        initialCovered = covered.toSet()
        initialGoals = pendingGoals()
        available = initialGoals
        hints = if (policy.usesHints(evidenceStatus)) CoverageHints(initialCovered) else null
        approachLimit = feedback.maxApproachReroutesPerGoal.takeIf { hints == null }
        approaches = ApproachBudget(approachLimit)
        if (policy == CoverageSelector.HINT) {
            val activePolicy = when {
                !selectionSupported -> "original"
                hints == null -> "BFS"
                else -> policy.name
            }
            diagnostics += "Coverage selector: $activePolicy (requested $policy, evidence $evidenceStatus)"
        }
        if (hints != null && feedback.maxApproachReroutesPerGoal != null) {
            diagnostics += "maxApproachReroutesPerGoal applies only to MIX"
        }
    }

    fun inputRetry(deadlineReached: (() -> Boolean)?): InputModelRetry? {
        val hints = feedback.inputHints ?: return null
        if (!compatible(hints)) return null

        return InputModelRetry(hints, deadlineReached)
    }

    private fun compatible(hints: UsvmInputHints): Boolean {
        val fresh = evidenceStatus == UsvmCoverageEvidenceStatus.EXACT ||
            evidenceStatus == UsvmCoverageEvidenceStatus.PARTIAL
        val modules = hints.sources.map { it.module }
        val compatible = fresh && hints.propertyId.value == manifest.propertyId &&
            manifest.predicate.module in modules && modules.distinct().size == modules.size &&
            hints.sources.all { source ->
                roots.count { root ->
                    val path = root.resolve(source.module).normalize()
                    path.startsWith(root) && identity.sourceSha256[path.toString()] == source.sha256
                } == 1
            }
        if (!compatible) {
            diagnostics += "Skipped PBT input restrictions because source or coverage evidence is incompatible"
            return false
        }

        return true
    }

    private fun addTarget(goal: Goal, target: GoalTarget) {
        if (targets.putIfAbsent(goal, target) != null) return

        target.sites.forEach { site -> goalsBySite.getOrPut(site) { linkedSetOf() } += goal }
        // Native replay can reveal a previously unmapped edge on an already visited prefix.
        crossings.clear()
    }

    private fun evaluateEvidence(coverage: PropertyCoverageArtifact?): CoverageEvidence {
        if (!selectionSupported) {
            diagnostics += "Edge scheduling does not support state merging or selector loop bounds; " +
                "original selection retained"
            return CoverageEvidence(status = UsvmCoverageEvidenceStatus.UNSUPPORTED)
        }
        if (coverage == null) return CoverageEvidence(status = UsvmCoverageEvidenceStatus.ABSENT)
        if (!coverage.provenance.request.admittedOnly || coverage.identity == null) {
            return CoverageEvidence(status = UsvmCoverageEvidenceStatus.UNSUPPORTED)
        }
        val stale = coverage.identity != identity || coverage.propertyId.value != manifest.propertyId ||
            coverage.diagnostics.any { it.code == "coverage.source.stale" }
        if (stale) return CoverageEvidence(status = UsvmCoverageEvidenceStatus.STALE)
        if (coverage.admittedInvocations == null) {
            return CoverageEvidence(status = UsvmCoverageEvidenceStatus.UNSUPPORTED)
        }
        if (coverage.admittedInvocations == 0) {
            return CoverageEvidence(status = UsvmCoverageEvidenceStatus.NO_ADMITTED_INPUTS)
        }

        val mapped = mapper().map(manifest, coverage).coverage
        val exact = observations(mapped)
        val mappingDiagnostics = mapped.diagnostics + mapped.branches.flatMap { branch ->
            branch.mapping.diagnostics + branch.arms.flatMap { it.mapping.diagnostics }
        }
        diagnostics += mappingDiagnostics.map { "${it.code}: ${it.message}" }.distinct()
        val decisions = feedback.decisionHistory
        if (decisions != null && policy == CoverageSelector.HINT) {
            val aligned = decisions.sha256 == identity.sourceSha256.values.singleOrNull() &&
                coverage.admittedInvocations == decisions.count
            if (aligned) decisionRanking = DecisionRanking.create(scene, decisions)
            if (decisionRanking == null) diagnostics += "Decision ranking unavailable: source or branch mismatch"
        }
        if (exact.isEmpty() && decisionRanking != null) {
            diagnostics += "Only supplemental decision evidence available, no mapped V8 goals"
            return CoverageEvidence(status = UsvmCoverageEvidenceStatus.PARTIAL)
        }
        if (exact.isEmpty()) return CoverageEvidence(status = UsvmCoverageEvidenceStatus.UNSUPPORTED)

        val unknownBranches = mapped.branches.any { it.mapping.status != EtsMappingStatus.EXACT }
        val unknownStatements = feedback.includeStatements && mapped.statements.any {
            it.mapping.status != EtsMappingStatus.EXACT
        }
        val status = if (unknownBranches || unknownStatements || mapped.diagnostics.isNotEmpty()) {
            UsvmCoverageEvidenceStatus.PARTIAL
        } else {
            UsvmCoverageEvidenceStatus.EXACT
        }
        return CoverageEvidence(status = status, observations = exact)
    }

    private fun mapper() = PropertyEtsMapper(scene = scene, sourceRoots = roots)

    private fun observations(mapped: EtsCoverageMapping): List<Observation> {
        val edges = exactEdges(mapped)
        if (!feedback.includeStatements) return edges

        val statements = mapped.statements.mapNotNull { statement ->
            val sourcePath = statement.location?.path ?: return@mapNotNull null
            if (sourcePath !in identity.sourceSha256) return@mapNotNull null
            if (statement.mapping.status != EtsMappingStatus.EXACT) return@mapNotNull null

            val id = UsvmCoverageStatement(path = sourcePath, range = statement.coverage.location)
            val sites = statement.mapping.targets.mapTo(linkedSetOf()) { it.statement }
            Observation(goal = Goal.Statement(id), target = GoalTarget(sites), hits = statement.coverage.hits)
        }
        return edges + statements
    }

    private fun exactEdges(mapped: EtsCoverageMapping): List<Observation> {
        return mapped.branches.flatMap { branch ->
            val sourcePath = branch.location?.path
            if (sourcePath !in identity.sourceSha256) return@flatMap emptyList()

            branch.arms.flatMap { arm ->
                if (arm.mapping.status != EtsMappingStatus.EXACT) return@flatMap emptyList()

                arm.mapping.targets.mapNotNull { target ->
                    val method = target.condition.location.method
                    val successors = method.cfg.successors(target.condition)
                    if (successors.distinct().size != 2) return@mapNotNull null

                    val edge = UsvmCoverageEdge(
                        method = method.signature.toString(),
                        conditionIndex = method.cfg.stmts.indexOf(target.condition),
                        successorIndex = method.cfg.stmts.indexOf(target.successor),
                        outcome = target.outcome,
                    )
                    val edgeTarget = GoalTarget(sites = setOf(target.condition), successor = target.successor)
                    Observation(
                        goal = Goal.Edge(edge),
                        target = edgeTarget,
                        hits = arm.coverage.hits,
                    )
                }
            }
        }
    }

    fun selectorFactory(
        projection: () -> UsvmDeclaredDomainProjection,
    ): ((Map<EtsMethod, TsState>, TsGraph) -> UPathSelector<TsState>)? {
        if (!selectionSupported) return null

        return { initial, graph -> selector(initial, graph, projection()) }
    }

    private fun selector(
        initialStates: Map<EtsMethod, TsState>,
        graph: TsGraph,
        projection: UsvmDeclaredDomainProjection,
    ): UPathSelector<TsState> {
        val ordinary = ordinarySelector(initialStates, graph)
        val samples = feedback.coveredPathInputs ?: return ordinary
        if (!compatible(samples)) return ordinary

        val initial = initialStates.values.single()
        val models = coveredPathModels(initial, projection, manifest.inputs, samples)
        if (models.isEmpty()) {
            diagnostics += "No compatible admitted scalar inputs for covered paths"
            return ordinary
        }

        val selector = CoveredPathSelector(ordinary, initial, models, pathLimit = samples.limit) { state ->
            traversedGoals(state, initialCovered).edges()
        }
        paths = selector
        return selector
    }

    fun checkPredicate(state: TsState): Boolean {
        val selector = paths ?: return true
        return !selector.onRoute || selector.checkPath(state)
    }

    fun verify(candidate: UsvmPropertySearchResult): Boolean {
        val verify = feedback.verifyViolation ?: return true
        val accepted = candidate.status == UsvmPropertySearchStatus.VIOLATION_REACHED && verify(candidate)
        if (accepted) {
            paths?.accepted()
        } else {
            rejectedCandidates++
        }
        return accepted
    }

    val requiresConfirmation: Boolean get() = feedback.verifyViolation != null

    private fun ordinarySelector(initialStates: Map<EtsMethod, TsState>, graph: TsGraph): UPathSelector<TsState> {
        val landmarks = hints ?: return EdgePathSelector(initialStates.values, graph)
        val index = HintDistances<Goal>(
            graph = graph,
            sites = { targets.getValue(it).sites },
            statementLimit = MAX_DISTANCE_STATEMENTS,
        )
        return HintPathSelector(
            initial = initialStates.values,
            active = { landmarks.active(available) },
            point = index::point,
            crossed = ::traversedGoals,
            distances = index::reverse,
            prioritize = decisionRanking?.let { it::prefer },
            record = { size, head, choice ->
                recordSelection(
                    state = choice.state,
                    pendingStates = size,
                    coverageTurnHeadId = head.id,
                    goal = choice.goal,
                    distance = choice.distance,
                )
            },
        )
    }

    fun rememberHintCompletion(state: TsState) {
        decisionRanking?.complete(state)
        hints?.completed { traversedGoals(state, it) }
    }

    fun confirm(state: TsState, inputs: List<JsConcreteValue>, expectsViolation: Boolean) {
        confirm(
            inputs = inputs,
            claimed = traversedGoals(state),
            expectsViolation = expectsViolation,
            crossedBeforeCompletion = false,
            nativeReplay = feedback.nativeReplay,
        )
    }

    fun rememberCrossing(state: TsState, resolveInputs: () -> List<JsConcreteValue>?) {
        if (feedback.nativeCrossingReplay == null || crossingCandidates.size >= feedback.crossingInputLimit) return

        // An exact statement can be selected without an exact CFG edge (for example a switch arm).
        // Snapshot at its site, without rescanning the path for every pending statement on every step.
        val atSite = goalsBySite[state.currentStatement].orEmpty()
        val pending = available.filterTo(linkedSetOf()) { goal ->
            goal !in crossingSnapshots && (goal is Goal.Edge || goal in atSite)
        }
        val crossed = traversedGoals(state, pending)
        if (crossed.isEmpty()) return

        crossingSnapshots += crossed
        val inputs = resolveInputs()
        if (inputs == null) {
            diagnostics += "Could not resolve the original inputs at a symbolic coverage goal"
            return
        }
        crossingCandidates.getOrPut(inputs) { linkedSetOf() }.addAll(crossed)
    }

    fun confirmCrossings(completedInputs: List<UsvmCompletedInput>) {
        val nativeCrossingReplay = feedback.nativeCrossingReplay ?: return
        val completedKeys = completedInputs.mapTo(hashSetOf()) { it.inputs }
        for ((inputs, claimed) in crossingCandidates) {
            if (inputs in completedKeys) continue

            val pending = claimed.intersect(available)
            confirm(inputs, pending, expectsViolation = false, crossedBeforeCompletion = true) { candidate ->
                nativeCrossingReplay(candidate, completedInputs)
            }
        }
    }

    private fun confirm(
        inputs: List<JsConcreteValue>,
        claimed: Set<Goal>,
        expectsViolation: Boolean,
        crossedBeforeCompletion: Boolean,
        nativeReplay: ((List<JsConcreteValue>) -> WitnessNativeReplay?)?,
    ) {
        if (claimed.isEmpty() || !replayedInputs.add(inputs)) return
        attempted += claimed
        claimed.forEach { goal -> attemptsByGoal[goal] = (attemptsByGoal[goal] ?: 0) + 1 }

        val replayStarted = TimeSource.Monotonic.markNow()
        val decision = replay(inputs, claimed, expectsViolation, nativeReplay)
        // A successful replay can add sites. A failed attempt can exhaust its allowance.
        available = eligibleAfterReplay()

        replays += UsvmEdgeReplay(
            inputs = inputs,
            status = decision.status,
            additions = decision.additions.edges(),
            remainingGoals = pendingGoals().edges(),
            statementAdditions = decision.additions.statements(),
            remainingStatementGoals = pendingGoals().statements(),
            elapsedMillis = replayStarted.elapsedNow().inWholeMilliseconds,
            crossedBeforeCompletion = crossedBeforeCompletion,
        )
    }

    // Feedback is optional: an arbitrary backend/transport exception must not
    // abort the original symbolic property objective or manufacture coverage.
    @Suppress("TooGenericExceptionCaught")
    private fun replay(
        inputs: List<JsConcreteValue>,
        claimed: Set<Goal>,
        expectsViolation: Boolean,
        nativeReplay: ((List<JsConcreteValue>) -> WitnessNativeReplay?)?,
    ): ReplayDecision = try {
        if (nativeReplay != null) {
            val result = nativeReplay(inputs)
            if (result == null) {
                ReplayDecision(status = UsvmEdgeReplayStatus.NOT_RUN)
            } else {
                confirmNativeReplay(result, claimed, expectsViolation)
            }
        } else {
            val result = feedback.replay(inputs)
            if (result == null) {
                ReplayDecision(status = UsvmEdgeReplayStatus.NOT_RUN)
            } else {
                confirmReplay(result, inputs, claimed, expectsViolation)
            }
        }
    } catch (error: InterruptedException) {
        Thread.currentThread().interrupt()
        throw error
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        if (Thread.currentThread().isInterrupted) throw error

        diagnostics += "Concrete replay failed: ${error.message}"
        ReplayDecision(status = UsvmEdgeReplayStatus.REPLAY_FAILED)
    }

    private fun confirmReplay(
        result: PropertyRunResult,
        inputs: List<JsConcreteValue>,
        claimed: Set<Goal>,
        expectsViolation: Boolean,
    ): ReplayDecision {
        val coverage = result.coverage
        val compatible = coverage != null && isCompatible(coverage)
        val matchesOracle = matchesOracle(result, inputs, expectsViolation)
        if (!matchesOracle || !compatible) {
            return ReplayDecision(status = UsvmEdgeReplayStatus.REJECTED_OR_INCOMPATIBLE)
        }

        return confirmCoverage(requireNotNull(coverage), claimed)
    }

    private fun confirmNativeReplay(
        result: WitnessNativeReplay,
        claimed: Set<Goal>,
        expectsViolation: Boolean,
    ): ReplayDecision {
        result.diagnostic?.let { diagnostics += "Native replay: $it" }
        val coverage = result.coverage
        val violated = result.outcome == WitnessOracleOutcome.FALSE || result.outcome == WitnessOracleOutcome.THREW
        val completed = result.outcome == WitnessOracleOutcome.HOLDS || violated
        val matchesOracle = result.admission == WitnessAdmission.ADMITTED && completed &&
            violated == expectsViolation && result.diagnostic == null
        val compatible = coverage != null && isCompatible(coverage)
        if (!matchesOracle || !compatible) {
            return ReplayDecision(status = UsvmEdgeReplayStatus.REJECTED_OR_INCOMPATIBLE)
        }

        return confirmCoverage(requireNotNull(coverage), claimed)
    }

    private fun confirmCoverage(
        coverage: PropertyCoverageArtifact,
        claimed: Set<Goal>,
    ): ReplayDecision {
        val mapped = mapper().map(manifest, coverage).coverage
        val observed = observations(mapped)
        val confirmed = observed.filter { observation ->
            // Native replay can discover new edges. Statement goals are frozen by the PBT report.
            observation.hits > 0 && (observation.goal is Goal.Edge || observation.goal in targets)
        }.mapTo(hashSetOf()) { it.goal }
        val unmatched = claimed - confirmed
        if (unmatched.isNotEmpty()) {
            val status = if (unmatched.any { it is Goal.Edge }) {
                UsvmEdgeReplayStatus.EDGE_MISMATCH
            } else {
                UsvmEdgeReplayStatus.STATEMENT_MISMATCH
            }
            return ReplayDecision(status = status)
        }

        observed.forEach { observation ->
            if (observation.goal is Goal.Edge) addTarget(observation.goal, observation.target)
        }
        val additions = confirmed - covered
        covered += additions
        if (additions.isNotEmpty()) revision += 1
        return ReplayDecision(status = UsvmEdgeReplayStatus.CONFIRMED, additions = additions)
    }

    private fun matchesOracle(
        result: PropertyRunResult,
        inputs: List<JsConcreteValue>,
        expectsViolation: Boolean,
    ): Boolean {
        val propertyFailure = result.failure?.kind == PropertyFailureKind.PROPERTY
        val completed = result.status == PropertyRunStatus.SUCCESS ||
            (propertyFailure && result.counterexample == inputs)
        val exact = result.numSkips == 0 && result.numRuns == 1 && result.numShrinks == 0
        return exact && completed && propertyFailure == expectsViolation
    }

    private fun isCompatible(coverage: PropertyCoverageArtifact): Boolean {
        val original = feedback.initialCoverage ?: return false
        val sameBackend = coverage.backendId == original.backendId &&
            coverage.backendVersion == original.backendVersion && coverage.kind == original.kind
        val fresh = coverage.identity == identity && captureCoverageIdentity(manifest, roots) == identity &&
            coverage.diagnostics.none { it.code == "coverage.source.stale" }
        val sameRuntime = coverage.provenance == original.provenance && coverage.admittedInvocations == 1
        return sameBackend && fresh && sameRuntime
    }

    private fun pendingGoals(): Set<Goal> = targets.keys - covered

    // Failed attempts remain uncovered. Try at most two distinct concrete inputs
    // per goal. MIX reserves half the turns for the original objective.
    private fun eligibleAfterReplay(): Set<Goal> = pendingGoals().filterTo(linkedSetOf()) {
        (attemptsByGoal[it] ?: 0) < MAX_REPLAY_ATTEMPTS_PER_GOAL
    }

    private fun traversedGoals(state: TsState, available: Set<Goal> = this.available): Set<Goal> {
        if (state.entryPointGuardActive || available.isEmpty()) return emptySet()

        val crossed = crossings.onPath(state.pathNode)
        if (crossed.isEmpty()) return emptySet()

        // Preserve the native report's tie order, irrespective of the order of traversal.
        return available.filterTo(linkedSetOf()) { it in crossed }
    }

    fun snapshot() = UsvmEdgeGuidanceTrace(
        evidenceStatus = evidenceStatus,
        initialCovered = initialCovered.edges(),
        initialGoals = initialGoals.edges(),
        confirmedCovered = covered.edges(),
        remainingGoals = pendingGoals().edges(),
        attemptedGoals = attempted.edges(),
        attemptLimitPerGoal = MAX_REPLAY_ATTEMPTS_PER_GOAL,
        selections = history.selections.toList(),
        omittedSelections = history.omitted,
        selectionCounts = history.counts(),
        maxApproachReroutesPerGoal = approachLimit,
        approachReroutes = approaches.total.takeIf { hints == null },
        goalsAtApproachLimit = if (hints == null) {
            targets.keys.count { !approaches.canApproach(it) }
        } else {
            null
        },
        replays = replays.toList(),
        diagnostics = diagnostics + listOfNotNull(decisionRanking?.summary()),
        initialStatementGoals = initialGoals.statements(),
        confirmedStatements = (covered - initialCovered).statements(),
        remainingStatementGoals = pendingGoals().statements(),
        attemptedStatementGoals = attempted.statements(),
        elapsedMillis = started.elapsedNow().inWholeMilliseconds,
        coveredPaths = paths?.snapshot(rejectedCandidates),
    )

    private data class CoverageEvidence(
        val status: UsvmCoverageEvidenceStatus,
        val observations: List<Observation> = emptyList(),
    )

    private sealed interface Goal {
        data class Edge(val id: UsvmCoverageEdge) : Goal
        data class Statement(val id: UsvmCoverageStatement) : Goal
    }

    private data class GoalTarget(val sites: Set<EtsStmt>, val successor: EtsStmt? = null)
    private data class Observation(val goal: Goal, val target: GoalTarget, val hits: Long)
    private data class GoalDistance(val goal: Goal, val distance: Int)

    private fun Set<Goal>.edges() = filterIsInstance<Goal.Edge>().mapTo(linkedSetOf()) { it.id }
    private fun Set<Goal>.statements() = filterIsInstance<Goal.Statement>().mapTo(linkedSetOf()) { it.id }

    private data class ReplayDecision(
        val status: UsvmEdgeReplayStatus,
        val additions: Set<Goal> = emptySet(),
    )

    private fun recordSelection(
        state: TsState,
        pendingStates: Int,
        coverageTurnHeadId: UInt?,
        goal: Goal?,
        distance: Int?,
    ) {
        history.record(
            pendingStates = pendingStates,
            coverageTurnHeadId = coverageTurnHeadId,
            selectedId = state.id,
            hasGoal = goal != null,
        ) {
            val traversed = traversedGoals(state)
            UsvmEdgeSelection(
                coverageTurnHeadId = coverageTurnHeadId,
                evidenceRevision = revision,
                stateId = state.id,
                statement = state.currentStatement.toString(),
                pendingStates = pendingStates,
                goal = (goal as? Goal.Edge)?.id,
                statementGoal = (goal as? Goal.Statement)?.id,
                distance = distance,
                originalObjectiveTurn = goal == null,
                traversedGoals = traversed.edges(),
                traversedStatementGoals = traversed.statements(),
            )
        }
    }

    private inner class EdgePathSelector(
        initialStates: Collection<TsState>,
        private val graph: TsGraph,
    ) : UPathSelector<TsState> {
        private val states = hashSetOf<TsState>()
        private val original = BfsPathSelector<TsState>()
        private val coverage = createClosestToUncoveredRandomPathSelector<TsState>(
            distance = { state -> nearestGoal(state)?.distance?.toUInt() ?: UInt.MAX_VALUE },
            random = random,
        )
        private var turn = 0L

        init {
            add(initialStates)
        }

        override fun isEmpty(): Boolean = states.isEmpty()
        override fun add(states: Collection<TsState>) {
            this.states.addAll(states)
            original.add(states)
            coverage.add(states)
        }
        override fun update(state: TsState) = coverage.update(state)
        override fun remove(state: TsState) {
            states.remove(state)
            original.remove(state)
            coverage.remove(state)
        }

        override fun drain(): Sequence<TsState> = sequence {
            for (state in coverage.drain()) {
                states.remove(state)
                original.remove(state)
                yield(state)
            }
        }

        override fun peek(): TsState {
            val originalTurn = turn % 2L == 1L
            val guidedState = if (originalTurn) null else coverage.peek()
            val goal = guidedState?.let { nearestGoal(it) }
            val head = original.peek()
            val state = if (goal == null) head else requireNotNull(guidedState)
            val coverageTurnHeadId = if (originalTurn) null else head.id
            if (goal != null && state !== head && goal.distance > 0) {
                approaches.charge(goal.goal)
            }

            original.remove(state)
            original.add(listOf(state))
            turn += 1

            recordSelection(
                state = state,
                pendingStates = states.size,
                coverageTurnHeadId = coverageTurnHeadId,
                goal = goal?.goal,
                distance = goal?.distance,
            )
            return state
        }

        private fun nearestGoal(state: TsState): GoalDistance? {
            val pending = available
            if (pending.isEmpty()) return null

            val crossed = traversedGoals(state, pending).firstOrNull()
            if (crossed != null) return GoalDistance(goal = crossed, distance = 0)

            // A crossed goal remains eligible for selection, snapshots and native replay.
            val eligible = if (approachLimit == null) {
                pending
            } else {
                pending.filterTo(hashSetOf(), approaches::canApproach)
            }
            if (eligible.isEmpty()) return null

            val queue = ArrayDeque<Pair<EtsStmt, Int>>()
            val visited = hashSetOf<EtsStmt>()
            val returnSites = hashMapOf<EtsMethod, MutableSet<EtsStmt>>()
            state.callStack.forEach { frame ->
                val returnSite = frame.returnSite
                if (returnSite != null) returnSites.getOrPut(frame.method) { hashSetOf() } += returnSite
            }
            queue += state.currentStatement to 0
            while (queue.isNotEmpty() && visited.size < MAX_DISTANCE_STATEMENTS) {
                val (statement, distance) = queue.removeFirst()
                if (!visited.add(statement)) continue
                if (statement is TsEntryPointGuardResultStmt) {
                    queue += statement.entryPoint to distance + 1
                    continue
                }

                val goal = goalsBySite[statement]?.firstOrNull { it in eligible }
                if (goal != null) return GoalDistance(goal = goal, distance = distance + 1)

                graph.successors(statement).forEach { queue += it to distance + 1 }
                val callees = when (statement) {
                    is TsConcreteMethodCallStmt -> sequenceOf(statement.callee)
                    is TsMethodCall -> graph.callees(statement.returnSite)
                    else -> graph.callees(statement)
                }
                callees.forEach { callee ->
                    returnSites.getOrPut(callee) { hashSetOf() }.addAll(graph.successors(statement))
                    graph.entryPoints(callee).forEach { queue += it to distance + 1 }
                }
                // Returns are an overapproximation for priority only, never a reachability claim.
                val method = graph.methodOf(statement)
                if (statement in graph.exitPoints(method)) {
                    returnSites[method].orEmpty().forEach { queue += it to distance + 1 }
                }
            }
            return null
        }
    }

    private companion object {
        const val MAX_RECORDED_SELECTIONS = 4096
        const val MAX_DISTANCE_STATEMENTS = 20_000
        const val MAX_REPLAY_ATTEMPTS_PER_GOAL = 2
    }
}

/** Spending priority cannot remove a pending goal or a symbolic state. */
internal class ApproachBudget<G>(private val limit: Int?) {
    private val counts = hashMapOf<G, Int>()
    var total = 0L
        private set

    fun canApproach(goal: G): Boolean = limit == null || counts.getOrDefault(goal, 0) < limit

    fun charge(goal: G) {
        total++
        if (limit != null) counts[goal] = counts.getOrDefault(goal, 0) + 1
    }
}

/** Reading the current BFS head is local to this decision. Earlier guidance may have changed the queue. */
internal class SelectionHistory(private val limit: Int) {
    val selections = mutableListOf<UsvmEdgeSelection>()
    var omitted = 0
        private set

    private var original = 0L
    private var single = 0L
    private var fallback = 0L
    private var agreement = 0L
    private var reroute = 0L

    fun record(
        pendingStates: Int,
        coverageTurnHeadId: UInt?,
        selectedId: UInt,
        hasGoal: Boolean,
        describe: () -> UsvmEdgeSelection,
    ) {
        when {
            coverageTurnHeadId == null -> original++
            pendingStates == 1 -> single++
            !hasGoal -> fallback++
            coverageTurnHeadId == selectedId -> agreement++
            else -> reroute++
        }

        if (selections.size < limit) {
            selections += describe()
        } else {
            omitted++
        }
    }

    fun counts() = UsvmSelectionCounts(
        originalTurns = original,
        singleStateCoverageTurns = single,
        multiStateFallbacks = fallback,
        multiStateAgreements = agreement,
        multiStateReroutes = reroute,
    )
}
