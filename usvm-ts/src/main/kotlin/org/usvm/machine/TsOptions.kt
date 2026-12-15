package org.usvm.machine

import org.jacodb.ets.model.EtsClassSignature
import org.usvm.machine.call.TsResidualCallPolicy
import org.usvm.machine.call.TsUnknownCallModelSelection

/** Initial own-property assumptions for symbolic input objects; writes and deletes always take precedence. */
enum class TsInputPropertyPresence {
    /** Required declared fields are present; optional and undeclared fields remain symbolic. */
    DECLARED_FIELDS,

    /** Every queried own property may initially be present or absent, independently of annotations. */
    SYMBOLIC,

    /** Every queried own property is initially present, possibly with an undefined value. */
    ASSUME_PRESENT,

    /** Every queried own property is initially absent. */
    ASSUME_ABSENT,
}

data class TsOptions(
    val interproceduralAnalysis: Boolean = true,
    val enableVisualization: Boolean = false,
    val maxArraySize: Int = 1_000,
    val inputPropertyPresence: TsInputPropertyPresence = TsInputPropertyPresence.DECLARED_FIELDS,
    val unknownCallModelSelection: TsUnknownCallModelSelection = TsUnknownCallModelSelection.All,
    val unknownCallFallback: TsResidualCallPolicy = TsResidualCallPolicy.STOP_PATH,
    /** Fixed experiment clock used by `Date.now()` and `new Date()`; `null` leaves those calls unsupported. */
    val dateNowMilliseconds: Double? = null,
    /** Erase TypeScript assertions; false retains the existing ETS cast constraints and unsupported casts. */
    val eraseTypeAssertions: Boolean = false,
    /** CLASS coverage targets for wrapper entry points; null uses the entry points' declaring classes. */
    val classCoverageTargets: Set<EtsClassSignature>? = null,
    /**
     * Maximum pre-model snapshots per analysis, including rejected attempts. Zero disables deferral.
     * Each alternative replaces one modeled call and is eligible only with uncovered local CFG goals.
     * Alternative paths contribute to the same coverage and stopping criteria as ordinary paths.
     * To compare witnesses from both, collect ALL states and disable coverage-based early stopping.
     */
    val maxDeferredFreshCalls: Int = 0,
    /**
     * Give eligible continuations priority after this many total steps, even with ordinary paths left.
     * Single entry point only. Null leaves the primary selector in control until it is exhausted.
     */
    val deferredFreshAfterSteps: ULong? = null,
) {
    init {
        require(maxDeferredFreshCalls >= 0) { "The deferred call limit must be non-negative" }
        val allowsFresh = unknownCallFallback == TsResidualCallPolicy.FRESH_SYMBOLIC_RETURN
        require(maxDeferredFreshCalls == 0 || allowsFresh) { "Deferred calls require FRESH_SYMBOLIC_RETURN" }
        require(deferredFreshAfterSteps == null || maxDeferredFreshCalls > 0) {
            "A deferred call threshold requires a positive snapshot limit"
        }

        val hasCoverageTargets = classCoverageTargets == null || classCoverageTargets.isNotEmpty()
        require(hasCoverageTargets) { "Explicit class coverage targets must not be empty" }

        val isValidDateNow = dateNowMilliseconds == null ||
            dateNowMilliseconds.isFinite() &&
            dateNowMilliseconds % 1.0 == 0.0 &&
            dateNowMilliseconds in -DATE_TIME_CLIP_BOUND_MILLIS..DATE_TIME_CLIP_BOUND_MILLIS
        require(isValidDateNow) {
            "The fixed Date clock must be an integral TimeClip-range millisecond timestamp"
        }
    }

    private companion object {
        const val DATE_TIME_CLIP_BOUND_MILLIS = 8_640_000_000_000_000.0
    }
}
