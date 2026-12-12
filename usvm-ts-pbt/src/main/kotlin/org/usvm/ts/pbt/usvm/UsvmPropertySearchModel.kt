package org.usvm.ts.pbt.usvm

import kotlinx.serialization.Serializable
import org.usvm.ts.pbt.backend.CapabilityDiagnostic
import org.usvm.ts.pbt.backend.WitnessOracleOutcome
import org.usvm.ts.pbt.model.JsConcreteValue
import org.usvm.ts.pbt.model.PropertyId

/** Terminal outcome of one USVM property-violation search. */
@Serializable
enum class UsvmPropertySearchStatus {
    VIOLATION_REACHED,
    NO_VIOLATION_REACHED,
    PRECONDITION_REJECTED,
    PROPERTY_ERROR,
    TIMEOUT,
    SOLVER_UNKNOWN,
    UNSUPPORTED,
    ENGINE_FAILURE,
    FAILED_INPUT_RESOLUTION,
}

/** Supported ways in which a mapped predicate can violate its property. */
@Serializable
enum class UsvmPropertyViolationTarget {
    PREDICATE_FALSE,
    UNEXPECTED_EXCEPTION,
    ASSERTION_FAILURE,
}

/** Predicted completion for one original immutable input; native replay remains a separate observation. */
@Serializable
data class UsvmCompletedInput(
    val inputs: List<JsConcreteValue>,
    val expectedOutcome: WitnessOracleOutcome,
) {
    init {
        require(
            expectedOutcome == WitnessOracleOutcome.HOLDS || expectedOutcome == WitnessOracleOutcome.FALSE ||
                expectedOutcome == WitnessOracleOutcome.THREW
        )
    }
}

/** Backend-neutral result of searching one mapped TypeScript property with USVM. */
@Serializable
data class UsvmPropertySearchResult(
    val propertyId: PropertyId,
    val status: UsvmPropertySearchStatus,
    val target: UsvmPropertyViolationTarget?,
    val inputs: List<JsConcreteValue>?,
    val capability: UsvmPropertyProjectionCapability,
    val diagnostics: List<CapabilityDiagnostic>,
    val edgeGuidance: UsvmEdgeGuidanceTrace? = null,
    val completedInputs: List<UsvmCompletedInput> = emptyList(),
    val omittedCompletedInputs: Int = 0,
    val solverStatistics: UsvmSolverStatistics? = null,
) {
    init {
        require(omittedCompletedInputs >= 0)

        when (status) {
            UsvmPropertySearchStatus.VIOLATION_REACHED -> {
                requireNotNull(target) { "A reached violation requires its target" }
                requireNotNull(inputs) { "A resolved violation requires candidate inputs" }
            }

            UsvmPropertySearchStatus.FAILED_INPUT_RESOLUTION -> {
                requireNotNull(target) { "An input-resolution failure requires its reached target" }
                require(inputs == null) { "An input-resolution failure cannot contain candidate inputs" }
            }

            UsvmPropertySearchStatus.PROPERTY_ERROR,
            UsvmPropertySearchStatus.UNSUPPORTED,
            UsvmPropertySearchStatus.ENGINE_FAILURE,
            -> {
                require(inputs == null || target != null) {
                    "Resolved candidate inputs require their reached target"
                }
            }

            else -> {
                require(target == null) { "A result without a violation cannot contain a target" }
                require(inputs == null) { "A result without a violation cannot contain candidate inputs" }
            }
        }
    }
}
