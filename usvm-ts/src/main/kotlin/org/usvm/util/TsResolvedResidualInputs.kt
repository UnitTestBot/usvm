package org.usvm.util

import org.usvm.api.TsParametersState
import org.usvm.api.TsTestValue

/** Resolved input values share identities with objects referenced by residual calls. */
data class TsResolvedResidualInputs(
    val inputs: TsParametersState,
    val calls: Result<List<TsResolvedInputMethodCall>>,
)

/** A missing method call on an original input object, resolved in the path's satisfying model. */
data class TsResolvedInputMethodCall(
    val methodName: String,
    val receiver: TsTestValue.TsClass,
    val arguments: List<TsTestValue>,
    val returnedValue: TsTestValue,
)
