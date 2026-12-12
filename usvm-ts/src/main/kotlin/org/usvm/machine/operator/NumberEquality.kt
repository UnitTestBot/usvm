package org.usvm.machine.operator

import io.ksmt.KContext
import io.ksmt.expr.KFpAddExpr
import io.ksmt.sort.KFp64Sort
import org.usvm.UBoolExpr
import org.usvm.UExpr

internal fun KContext.mkNumberEquality(lhs: UExpr<KFp64Sort>, rhs: UExpr<KFp64Sort>): UBoolExpr {
    if (lhs !is KFpAddExpr || rhs !is KFpAddExpr) return mkFpEqualExpr(lhs, rhs)

    val swapped = lhs.arg0 == rhs.arg1 && lhs.arg1 == rhs.arg0
    val sameSum = lhs == rhs || (swapped && lhs.roundingMode == rhs.roundingMode)
    if (!sameSum) return mkFpEqualExpr(lhs, rhs)

    // After evaluation, exchanging two numeric addends preserves the result except for
    // possible NaN payloads. JavaScript equality rejects every NaN and equates signed zeros.
    val a = lhs.arg0
    val b = lhs.arg1
    val oppositeSigns = mkNot(mkEq(mkFpIsNegativeExpr(a), mkFpIsNegativeExpr(b)))
    val cancelInfinities = mkAnd(mkFpIsInfiniteExpr(a), mkFpIsInfiniteExpr(b), oppositeSigns)
    return mkNot(mkOr(mkFpIsNaNExpr(a), mkFpIsNaNExpr(b), cancelInfinities))
}
