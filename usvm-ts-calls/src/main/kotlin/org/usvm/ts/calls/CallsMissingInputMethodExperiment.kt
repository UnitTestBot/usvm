package org.usvm.ts.calls

import kotlinx.serialization.Serializable
import org.usvm.ts.pbt.model.JsConcreteValue

private val methodPathToken = Regex("[A-Za-z_$][A-Za-z0-9_$]*")

@Serializable
internal data class CallsMissingInputMethodObservation(
    val fields: List<String>,
    val errorMessage: String,
) {
    init {
        val validNames = fields.isNotEmpty() && fields.all { it.matches(methodPathToken) }
        require(validNames) { "The observation must name a literal property chain relative to this" }
        require(errorMessage == "this.${fields.joinToString(".")} is not a function") {
            "The observed TypeError message must name the same missing method"
        }
    }
}

@Serializable
internal data class CallsMissingInputMethodExecution(val fields: List<String>, val install: Boolean)

@Serializable
internal data class CallsMissingInputMethodDecision(
    val status: String,
    val installed: Boolean,
    val calls: Int,
    val ownerCalls: Int,
    val ownerId: Int? = null,
    val method: String? = null,
)

@Serializable
internal data class CallsMissingInputMethodRejection(
    val errorType: String,
    val message: String,
    val handledWithinWindow: Boolean,
)

@Serializable
internal data class CallsMissingInputMethodTrace(
    val atCompletion: CallsMissingInputMethodDecision,
    val afterDrain: CallsMissingInputMethodDecision,
    val typeError: Boolean,
    val returnedPromise: Boolean,
    val unhandledRejections: List<CallsMissingInputMethodRejection>,
)

@Serializable
internal data class CallsMissingInputMethodRun(
    val replay: CallsSavedInputReplayResult,
    val trace: CallsMissingInputMethodTrace?,
) {
    fun text(name: String): String? {
        val value = replay.observation?.observation?.values?.get(name)
        return (value as? JsConcreteValue.String)?.value
    }
}

@Serializable
internal enum class CallsMissingInputMethodVerdict {
    ORIGINAL_UNAVAILABLE,
    NO_MATCHING_ORIGINAL_ERROR,
    OWNER_INELIGIBLE,
    ALTERNATIVE_UNAVAILABLE,
    ADDED_METHOD_NOT_INVOKED_WITH_OWNER,
    ALTERNATIVE_THREW,
    RETURNED_PROMISE,
    RETURNED_WITH_UNHANDLED_REJECTION,
    RETURNED,
}

/** Each run restores its own copy of the recorded heap in a fresh native process. */
@Serializable
internal data class CallsMissingInputMethodResult(
    val original: CallsMissingInputMethodRun,
    val alternative: CallsMissingInputMethodRun?,
    val verdict: CallsMissingInputMethodVerdict,
)

internal fun replayMissingInputMethod(
    observation: CallsMissingInputMethodObservation,
    replay: (CallsMissingInputMethodExecution) -> CallsSavedInputReplayResult,
): CallsMissingInputMethodResult {
    val original = replay(CallsMissingInputMethodExecution(observation.fields, install = false)).missingMethodRun()
    val originalTrace = original.trace
    if (originalTrace == null) {
        return CallsMissingInputMethodResult(
            original = original,
            alternative = null,
            verdict = CallsMissingInputMethodVerdict.ORIGINAL_UNAVAILABLE,
        )
    }

    val matchesOriginal = original.text("completion") == "THREW" && originalTrace.typeError &&
        original.text("diagnostic") == "TypeError: ${observation.errorMessage}"
    if (!matchesOriginal) {
        return CallsMissingInputMethodResult(
            original = original,
            alternative = null,
            verdict = CallsMissingInputMethodVerdict.NO_MATCHING_ORIGINAL_ERROR,
        )
    }
    if (originalTrace.atCompletion.status != "ELIGIBLE") {
        return CallsMissingInputMethodResult(
            original = original,
            alternative = null,
            verdict = CallsMissingInputMethodVerdict.OWNER_INELIGIBLE,
        )
    }

    val alternative = replay(CallsMissingInputMethodExecution(observation.fields, install = true)).missingMethodRun()
    val trace = alternative.trace
    val completion = alternative.text("completion")
    val verdict = when {
        trace == null || !trace.atCompletion.installed -> CallsMissingInputMethodVerdict.ALTERNATIVE_UNAVAILABLE
        trace.atCompletion.ownerCalls == 0 -> CallsMissingInputMethodVerdict.ADDED_METHOD_NOT_INVOKED_WITH_OWNER
        completion == "THREW" -> CallsMissingInputMethodVerdict.ALTERNATIVE_THREW
        completion != "RETURNED" -> CallsMissingInputMethodVerdict.ALTERNATIVE_UNAVAILABLE
        trace.returnedPromise -> CallsMissingInputMethodVerdict.RETURNED_PROMISE
        trace.unhandledRejections.isNotEmpty() -> CallsMissingInputMethodVerdict.RETURNED_WITH_UNHANDLED_REJECTION
        else -> CallsMissingInputMethodVerdict.RETURNED
    }
    return CallsMissingInputMethodResult(original, alternative, verdict)
}

private fun CallsSavedInputReplayResult.missingMethodRun(): CallsMissingInputMethodRun {
    val observation = observation ?: return CallsMissingInputMethodRun(this, trace = null)
    val values = observation.observation.values
    val encoded = values["missingMethod"] as? JsConcreteValue.String
        ?: return CallsMissingInputMethodRun(this, trace = null)

    val trace = CallsExperimentJson.json.decodeFromString<CallsMissingInputMethodTrace>(encoded.value)
    val report = observation.copy(observation = observation.observation.copy(values = values - "missingMethod"))
    return CallsMissingInputMethodRun(copy(observation = report), trace)
}

internal fun missingInputMethodSource(): String =
    checkNotNull(CallsMissingInputMethodObservation::class.java.getResourceAsStream("missing-input-method.js"))
        .bufferedReader().use { it.readText() }
