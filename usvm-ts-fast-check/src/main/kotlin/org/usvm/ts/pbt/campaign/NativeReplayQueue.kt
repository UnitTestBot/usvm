package org.usvm.ts.pbt.campaign

import kotlinx.serialization.Serializable
import org.usvm.ts.pbt.backend.WitnessOracleOutcome
import org.usvm.ts.pbt.usvm.UsvmCompletedInput

/** Priority is only a scheduling decision. Native evidence remains in the referenced replay. */
@Serializable
enum class NativeReplayPriority { FAULT, LIVE_GOAL, NEW_TRANSITION, REMAINING }

/** Optional decisions about passing inputs after symbolic search. Skips carry no native evidence. */
@Serializable
enum class DeferredNativeReplay { ATTEMPTED, SKIPPED_BY_LIMIT, SKIPPED_PBT_DUPLICATE }

/** Zero-based indices into completedInputs and symbolicInputReplays. An absent replayIndex means unchecked. */
@Serializable
data class NativeReplayEntry(
    val inputIndices: List<Int>,
    val priority: NativeReplayPriority,
    val replayIndex: Int? = null,
    val deferredReplay: DeferredNativeReplay? = null,
    /** Zero-based position in this campaign's concrete observation list. */
    val pbtInputIndex: Int? = null,
) {
    init {
        require(inputIndices.isNotEmpty()) { "A queue entry must reference at least one completed input" }
        require((pbtInputIndex != null) == (deferredReplay == DeferredNativeReplay.SKIPPED_PBT_DUPLICATE))
        require(pbtInputIndex == null || pbtInputIndex >= 0 && replayIndex == null)
    }
}

/** Reject dangling references and links to evidence for an unrelated input. */
internal fun PropertyCampaignResult.validateReplayQueue(
    limit: Int,
    maxDeferredNativeReplays: Int?,
    knownPbtInputs: KnownPbtInputs?,
) {
    require(maxDeferredNativeReplays == null || nativeReplayQueue != null && maxDeferredNativeReplays >= 0)
    val entries = nativeReplayQueue ?: return
    require(mode == PropertyCampaignMode.COVERAGE_FEEDBACK && limit > 0)
    require(entries.size <= limit)

    val inputs = symbolic?.completedInputs.orEmpty()
    val duplicates = entries.filter { it.pbtInputIndex != null }.map { entry ->
        val completion = requireNotNull(inputs.getOrNull(entry.inputIndices.first()))
        completion.inputs
    }
    val known = knownPbtInputs?.matches(duplicates).orEmpty()
    val matching = if (duplicates.isEmpty()) {
        emptyMap()
    } else {
        inputs.indices.groupBy { nativeInputKey(inputs[it].inputs) }
    }
    val references = entries.mapNotNull { it.replayIndex }
    require(references == symbolicInputReplays.indices.toList()) { "Invalid native receipt indices" }
    val seen = hashSetOf<Int>()
    var deferredAttempts = 0
    for (entry in entries) {
        val group = entry.inputIndices.map { index ->
            require(index in inputs.indices && seen.add(index)) { "Invalid completed input index" }
            inputs[index]
        }
        val input = group.first().inputs
        require(group.all { it.inputs == input }) { "A queue entry spans distinct inputs" }

        if (entry.pbtInputIndex != null) {
            require(maxDeferredNativeReplays == null || deferredAttempts < maxDeferredNativeReplays)
            val eligible = entry.priority == NativeReplayPriority.NEW_TRANSITION ||
                entry.priority == NativeReplayPriority.REMAINING
            require(eligible && group.all { it.expectedOutcome == WitnessOracleOutcome.HOLDS })
            val key = nativeInputKey(input)
            require(known[key] == entry.pbtInputIndex) { "Missing or mismatched PBT observation" }
            require(matching[key] == entry.inputIndices) { "A PBT skip must include every matching prediction" }
            continue
        }

        if (entry.deferredReplay != null) {
            val maximum = requireNotNull(maxDeferredNativeReplays)
            require(group.all { it.expectedOutcome == WitnessOracleOutcome.HOLDS })
            require(entry.priority != NativeReplayPriority.FAULT)
            if (entry.deferredReplay == DeferredNativeReplay.SKIPPED_BY_LIMIT) {
                require(entry.replayIndex == null && deferredAttempts == maximum)
            } else {
                val index = requireNotNull(entry.replayIndex)
                require(!symbolicInputReplays[index].reusedConfirmation && deferredAttempts < maximum)
                deferredAttempts++
            }
        }

        val replayIndex = entry.replayIndex ?: continue
        val record = symbolicInputReplays[replayIndex]
        require(record.candidate.inputs == input) { "Native receipt belongs to another input" }
        require(record.predictedOutcomes == group.map { it.expectedOutcome }.toSet())
    }
}

internal data class NativeReplayGroup(
    val key: String,
    val entry: NativeReplayEntry,
    val predictions: Set<WitnessOracleOutcome>,
)

/** Preserve capture order inside each priority and keep conflicting predictions for the same immutable input. */
internal fun nativeReplayGroups(
    inputs: List<UsvmCompletedInput>,
    keys: List<String>,
    liveKeys: Set<String>,
    newTransitionInputs: Set<Int>,
    limit: Int,
    prioritize: Boolean,
): List<NativeReplayGroup> {
    val unique = inputs.indices.groupBy { keys[it] }
    val groups = unique.entries.take(limit).map { (key, indices) ->
        val predictions = indices.mapTo(linkedSetOf()) { inputs[it].expectedOutcome }
        val predictsFault = predictions.any { it != WitnessOracleOutcome.HOLDS }
        val newTransition = indices.any { it in newTransitionInputs }
        val priority = when {
            predictsFault -> NativeReplayPriority.FAULT
            key in liveKeys -> NativeReplayPriority.LIVE_GOAL
            newTransition -> NativeReplayPriority.NEW_TRANSITION
            else -> NativeReplayPriority.REMAINING
        }
        NativeReplayGroup(
            key = key,
            entry = NativeReplayEntry(inputIndices = indices, priority = priority),
            predictions = predictions,
        )
    }
    return if (prioritize) groups.sortedBy { it.entry.priority } else groups
}
