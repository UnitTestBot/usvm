package org.usvm.ts.pbt.campaign

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import org.usvm.ts.pbt.FastCheckDiagnosticCode
import org.usvm.ts.pbt.backend.ExternalWitnessCandidate
import org.usvm.ts.pbt.backend.PropertyCoverageArtifact
import org.usvm.ts.pbt.backend.PropertyCoverageRequest
import org.usvm.ts.pbt.backend.WitnessAdmission
import org.usvm.ts.pbt.backend.WitnessEvidenceDelta
import org.usvm.ts.pbt.backend.WitnessNativeReplay
import org.usvm.ts.pbt.backend.WitnessOracleOutcome
import org.usvm.ts.pbt.backend.WitnessReplayDeadline
import org.usvm.ts.pbt.backend.WitnessReplayStatus
import org.usvm.ts.pbt.backend.WitnessTarget
import org.usvm.ts.pbt.backend.captureWitness
import org.usvm.ts.pbt.coverage.captureCoverageIdentity
import org.usvm.ts.pbt.fastcheck.FastCheckBackend
import org.usvm.ts.pbt.fastcheck.PbtBackendException
import org.usvm.ts.pbt.manifest.PropertyManifestJson
import org.usvm.ts.pbt.manifest.toManifest
import org.usvm.ts.pbt.model.JsConcreteValue
import org.usvm.ts.pbt.model.PropertyDefinition
import org.usvm.ts.pbt.observation.PropertyObservationSource
import org.usvm.ts.pbt.usvm.UsvmCompletedInput
import org.usvm.ts.pbt.usvm.UsvmEdgeGuidanceTrace
import org.usvm.ts.pbt.usvm.UsvmEdgeReplayStatus
import java.io.IOException
import java.nio.file.Path
import kotlin.time.TimeSource

/** A fixed-input receipt. Only the canonical confirmation contributes fault evidence. */
@Serializable
data class SymbolicInputReplay(
    val candidate: ExternalWitnessCandidate,
    val replay: WitnessNativeReplay,
    val elapsedMillis: Long,
    val completedWithinDeadline: Boolean,
    val predictedOutcomes: Set<WitnessOracleOutcome> = emptySet(),
    /** No additional operation or coverage charge when the canonical confirmation supplied the receipt. */
    val reusedConfirmation: Boolean = false,
    /** Monotonic campaign time when the receipt became available, including the PBT prefix and search. */
    val recordedAtMillis: Long? = null,
    /** Campaign offset of a native receipt. Local failures and transport timeouts have no Node result. */
    val nativeValidationFinishedAtMillis: Long? = null,
) {
    /** Only an admitted, repeatable, fresh and timely native receipt contributes coverage. */
    val admittedCoverage: PropertyCoverageArtifact?
        get() {
            val coverage = replay.coverage ?: return null
            val crossedGoal = candidate.provenance == GOAL_CROSSING_PROVENANCE && predictedOutcomes.isEmpty()
            val matchesPrediction = crossedGoal || predictedOutcomes == setOf(WitnessOracleOutcome.HOLDS)
            val stale = coverage.diagnostics.any { it.code == "coverage.source.stale" }
            val exact = !stale && coverage.identity != null && coverage.provenance.request.admittedOnly &&
                coverage.admittedInvocations == 1 && coverage.propertyId == candidate.propertyId
            val admitted = completedWithinDeadline && replay.admission == WitnessAdmission.ADMITTED &&
                matchesPrediction && replay.outcome == WitnessOracleOutcome.HOLDS && exact && replay.diagnostic == null
            return if (admitted) coverage else null
        }
}

/** Owns immutable input snapshots and the bounded same-phase cache shared by capture and edge guidance. */
internal class SymbolicInputReplayCollector(
    private val property: PropertyDefinition,
    private val backend: FastCheckBackend,
    private val root: Path,
    sources: List<PropertyObservationSource>,
    private val coverageRequest: PropertyCoverageRequest,
    private val deadline: WitnessReplayDeadline,
    private val validationReserveMillis: Long,
    private val limit: Int,
    private val prioritizeNativeReplay: Boolean = false,
    private val maxDeferredNativeReplays: Int? = null,
    private val knownPbtInputs: KnownPbtInputs? = null,
    private val elapsedCampaignMillis: () -> Long? = { null },
) {
    private val identity = if (limit > 0) captureCoverageIdentity(property.toManifest(), listOf(root)) else null
    val sources = identity?.sourceSha256?.map { (path, hash) ->
        val source = Path.of(path)
        require(source.startsWith(root)) { "Native capture source escapes its source root: $path" }
        PropertyObservationSource(module = root.relativize(source).toString().replace('\\', '/'), sha256 = hash)
    } ?: sources
    private val cache = linkedMapOf<String, SymbolicInputReplay>()
    private val crossingCache = linkedMapOf<String, SymbolicInputReplay>()
    private val completed = mutableListOf<SymbolicInputReplay>()
    private val crossedGoals = mutableListOf<SymbolicInputReplay>()
    private var collectedCompleted = false
    private val queueEntries = mutableListOf<NativeReplayEntry>()
    private val liveGoalKeys = hashSetOf<String>()

    val queue: List<NativeReplayEntry>
        get() = queueEntries.toList()

    val replays: List<SymbolicInputReplay>
        get() = completed.toList()

    val goalReplays: List<SymbolicInputReplay>
        get() = crossedGoals.toList()

    var diagnostic: String? = null
        private set

    var timedOut: Boolean = false
        private set

    fun captureForValidation(input: UsvmCompletedInput) {
        // In priority mode only the exact-goal callback can spend native time during symbolic execution.
        if (prioritizeNativeReplay) return

        // A fault must reach canonical confirmation before optional input coverage consumes its budget.
        if (input.expectedOutcome != WitnessOracleOutcome.HOLDS) return
        if (deadline.remainingMillis() <= validationReserveMillis) return

        // The search cutoff already reserves validation time; do not subtract it from this operation again.
        replay(input.inputs, reserveMillis = 0)
    }

    fun replayForGuidance(inputs: List<JsConcreteValue>): WitnessNativeReplay? {
        if (prioritizeNativeReplay && liveGoalKeys.size < limit) liveGoalKeys += key(inputs)

        val record = replay(inputs, reserveMillis = validationReserveMillis) ?: return null
        return if (record.completedWithinDeadline) {
            record.replay
        } else {
            record.replay.copy(coverage = null, diagnostic = "campaign.native-replay.deadline")
        }
    }

    fun replayCrossedGoal(
        inputs: List<JsConcreteValue>,
        completedInputs: List<UsvmCompletedInput>,
    ): WitnessNativeReplay? {
        if (!prioritizeNativeReplay) collect(completedInputs)

        val record = replay(inputs, reserveMillis = 0, provenance = GOAL_CROSSING_PROVENANCE) ?: return null
        return record.replay.takeIf { record.completedWithinDeadline }
    }

    fun collectCrossedGoals(trace: UsvmEdgeGuidanceTrace?, completedInputs: List<UsvmCompletedInput>) {
        val completedKeys = completedInputs.mapTo(hashSetOf()) { key(it.inputs) }
        for (decision in trace?.replays.orEmpty()) {
            if (!decision.crossedBeforeCompletion || decision.status != UsvmEdgeReplayStatus.CONFIRMED) continue

            val inputKey = key(decision.inputs)
            if (inputKey in completedKeys) continue

            val record = crossingCache[inputKey] ?: continue
            if (record.admittedCoverage != null) crossedGoals += record
        }
    }

    fun reuseConfirmation(
        confirmation: WitnessEvidenceDelta,
        inputs: List<UsvmCompletedInput>,
        finishedAtMillis: Long? = null,
    ) {
        if (identity == null || deadline.remainingMillis() <= 0) return
        if (confirmation.status != WitnessReplayStatus.CONFIRMED_PROPERTY_VIOLATION) return

        val native = confirmation.originalReplay ?: return
        val coverage = native.coverage ?: return
        val violation = native.outcome == WitnessOracleOutcome.FALSE || native.outcome == WitnessOracleOutcome.THREW
        val stale = coverage.diagnostics.any { it.code == "coverage.source.stale" }
        val confirmed = violation && !stale && native.admission == WitnessAdmission.ADMITTED && native.targetMatched &&
            native.diagnostic == null && confirmation.diagnostic == null
        val sameCoverage = coverage.identity == identity && coverage.propertyId == property.id &&
            coverage.provenance.request == coverageRequest && coverage.admittedInvocations == 1
        if (!confirmed || !sameCoverage) return

        val candidate = confirmation.candidate
        val original = candidate.inputs ?: return
        val inputKey = key(original)
        if (inputKey in cache) return

        val predictions = inputs.filter { key(it.inputs) == inputKey }.map { it.expectedOutcome }.toSet()
        if (predictions.singleOrNull() != native.outcome) return

        val completedCandidate = completedCandidate(inputKey, COMPLETED_INPUT_PROVENANCE)
        val expected = completedCandidate.copy(
            target = completedCandidate.target.copy(expectedOutcome = native.outcome),
            provenance = candidate.provenance,
        )
        if (candidate != expected || deadline.remainingMillis() <= 0) return

        cache[inputKey] = SymbolicInputReplay(
            candidate = completedCandidate,
            replay = native.copy(coverage = null),
            elapsedMillis = 0,
            completedWithinDeadline = true,
            reusedConfirmation = true,
            recordedAtMillis = elapsedCampaignMillis(),
            nativeValidationFinishedAtMillis = finishedAtMillis.takeIf { native.runtimeVersion != null },
        )
    }

    fun collect(inputs: List<UsvmCompletedInput>, newTransitionInputs: Set<Int> = emptySet()) {
        if (collectedCompleted) return
        collectedCompleted = true

        val groups = nativeReplayGroups(
            inputs = inputs,
            keys = inputs.map { key(it.inputs) },
            liveKeys = liveGoalKeys,
            newTransitionInputs = newTransitionInputs,
            limit = limit,
            prioritize = prioritizeNativeReplay,
        )
        cache.keys.retainAll(groups.mapTo(hashSetOf()) { it.key })
        val known = knownPbtInputs?.takeIf { it.identity == identity }
        val duplicates = when {
            known == null || maxDeferredNativeReplays == 0 || deadline.remainingMillis() <= 0 -> emptyMap()
            else -> known.matches(groups.map { inputs[it.entry.inputIndices.first()].inputs })
        }
        var deferredAttempts = 0
        for (group in groups) {
            // An earlier timeout must not hide a timely result already captured by guidance.
            val captured = cache[group.key]
            // A bounded queue must check crossings before deciding to skip. Without a limit,
            // replay() still handles crossing reuse after the original timeout guard.
            val lookUpCrossing = maxDeferredNativeReplays != null || group.key in duplicates
            val crossing = if (lookUpCrossing) crossingCache[group.key] else null
            val cached = captured ?: crossing
            val passing = group.predictions.singleOrNull() == WitnessOracleOutcome.HOLDS
            val deferred = passing && cached == null && !timedOut
            val maximum = if (deferred) maxDeferredNativeReplays else null
            if (maximum != null && deferredAttempts >= maximum) {
                queueEntries += group.entry.copy(deferredReplay = DeferredNativeReplay.SKIPPED_BY_LIMIT)
                continue
            }

            val duplicate = duplicates[group.key]
            val eligible = deferred && group.entry.priority != NativeReplayPriority.LIVE_GOAL
            val skip = eligible && duplicate != null && deadline.remainingMillis() > 0 &&
                known?.isFresh(property, root) == true && deadline.remainingMillis() > 0
            if (skip) {
                queueEntries += group.entry.copy(
                    deferredReplay = DeferredNativeReplay.SKIPPED_PBT_DUPLICATE,
                    pbtInputIndex = duplicate,
                )
                continue
            }

            val record = if (timedOut || cached != null) {
                cached
            } else {
                replay(inputs[group.entry.inputIndices.first()].inputs, reserveMillis = 0)
            }
            if (prioritizeNativeReplay) {
                val attempted = maximum != null && record != null
                if (attempted) deferredAttempts++
                queueEntries += group.entry.copy(
                    replayIndex = if (record == null) null else completed.size,
                    deferredReplay = if (attempted) DeferredNativeReplay.ATTEMPTED else null,
                )
            }

            if (record == null) {
                timedOut = true
            } else {
                publish(record, group.predictions, capturedDuringSearch = prioritizeNativeReplay && captured != null)
            }
            if (timedOut && !prioritizeNativeReplay) break
        }
        if (timedOut) {
            val skipped = queueEntries.count {
                it.deferredReplay == DeferredNativeReplay.SKIPPED_BY_LIMIT || it.pbtInputIndex != null
            }
            val unchecked = groups.size - completed.size - skipped
            diagnostic = "Native verification deadline reached; $unchecked inputs remain unchecked"
        }
    }

    private fun publish(
        record: SymbolicInputReplay,
        predictions: Set<WitnessOracleOutcome>,
        capturedDuringSearch: Boolean,
    ) {
        val native = record.replay
        val outcomeMatches = predictions.singleOrNull() == native.outcome
        val replay = if (native.admission == WitnessAdmission.ADMITTED && !outcomeMatches) {
            native.copy(diagnostic = native.diagnostic ?: "symbolic.native.oracle-mismatch")
        } else {
            native
        }
        completed += record.copy(replay = replay, predictedOutcomes = predictions)

        val operationTimedOut = native.diagnostic?.contains(FastCheckDiagnosticCode.BACKEND_PROCESS_TIMEOUT) == true
        // A live check has a shorter budget. Its timeout must not cancel the reserved final phase.
        val expired = !record.completedWithinDeadline || operationTimedOut
        val finalBudgetExhausted = !capturedDuringSearch || deadline.remainingMillis() <= 0
        if (expired && finalBudgetExhausted) timedOut = true

        val admitted = replay.admission == WitnessAdmission.ADMITTED && replay.diagnostic == null
        if (!admitted) {
            diagnostic = "Native input verification incomplete: " +
                (replay.diagnostic ?: "${replay.admission}/${replay.outcome}")
        }
    }

    private fun replay(
        inputs: List<JsConcreteValue>,
        reserveMillis: Long,
        provenance: String = COMPLETED_INPUT_PROVENANCE,
    ): SymbolicInputReplay? {
        val key = key(inputs)
        cache[key]?.let { return it }
        crossingCache[key]?.let { return it }
        if (provenance == GOAL_CROSSING_PROVENANCE && crossingCache.size >= limit) return null

        if (deadline.remainingMillis() <= reserveMillis) return null
        val candidate = completedCandidate(key, provenance)
        val remaining = deadline.remainingMillis() - reserveMillis
        if (remaining <= 0) return null

        val started = TimeSource.Monotonic.markNow()
        val operationDeadline = WitnessReplayDeadline(timeoutMillis = remaining)
        val native = invoke(candidate, operationDeadline)
        val recordedAtMillis = elapsedCampaignMillis()
        val nativeCoverage = native.coverage
        val fresh = identity == null || nativeCoverage == null || nativeCoverage.identity == identity
        val record = SymbolicInputReplay(
            candidate = candidate,
            replay = if (fresh) {
                native
            } else {
                native.copy(diagnostic = listOfNotNull(native.diagnostic, "coverage.source.stale").joinToString("; "))
            },
            elapsedMillis = started.elapsedNow().inWholeMilliseconds,
            recordedAtMillis = recordedAtMillis,
            nativeValidationFinishedAtMillis = recordedAtMillis.takeIf { native.runtimeVersion != null },
            completedWithinDeadline = deadline.remainingMillis() > reserveMillis,
        )
        if (provenance == GOAL_CROSSING_PROVENANCE) {
            crossingCache[key] = record
        } else if (cache.size < limit) {
            cache[key] = record
        }
        return record
    }

    private fun completedCandidate(key: String, provenance: String): ExternalWitnessCandidate =
        property.captureWitness(
            inputs = PropertyManifestJson.json.decodeFromString<List<JsConcreteValue>>(key),
            target = WitnessTarget(id = property.predicate.exportName),
            sources = sources,
            provenance = provenance,
        )

    private fun invoke(
        candidate: ExternalWitnessCandidate,
        operationDeadline: WitnessReplayDeadline,
    ): WitnessNativeReplay = try {
        backend.replayInput(property, candidate, coverageRequest, operationDeadline)
    } catch (error: PbtBackendException) {
        unavailable("${error.code}: ${error.message}")
    } catch (error: IOException) {
        unavailable("Native source snapshot failed: ${error.message}")
    } catch (error: IllegalArgumentException) {
        unavailable("Native input is unsupported: ${error.message}")
    }

    private fun unavailable(diagnostic: String) = WitnessNativeReplay(
        admission = WitnessAdmission.UNKNOWN,
        outcome = WitnessOracleOutcome.UNKNOWN,
        targetMatched = false,
        diagnostic = diagnostic,
    )

    private fun key(inputs: List<JsConcreteValue>): String =
        nativeInputKey(inputs)
}

private const val COMPLETED_INPUT_PROVENANCE = "usvm:completed-input"
private const val GOAL_CROSSING_PROVENANCE = "usvm:goal-crossing"
