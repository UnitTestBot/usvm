package org.usvm.machine.call

import org.usvm.UExpr

/** Symbolic values for a missing input method, to be concretized together at a terminal path. */
internal data class TsFreshResidualCall(
    val name: String,
    val receiver: UExpr<*>,
    val arguments: List<UExpr<*>>,
    val result: UExpr<*>,
)
