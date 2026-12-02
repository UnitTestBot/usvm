package org.usvm.machine.expr

import org.usvm.UBoolExpr
import org.usvm.machine.TsRuntimeFeatureLimitationReason
import org.usvm.machine.interpreter.TsStepScope

/** Continue within the modeled domain and terminate its feasible complement as unsupported. */
internal fun TsStepScope.forkSupportedRuntimeFeature(
    condition: UBoolExpr,
    reason: TsRuntimeFeatureLimitationReason,
    detail: String,
): Unit? = fork(
    condition,
    blockOnFalseState = { terminateAsUnsupported(reason = reason, detail = detail) },
)
