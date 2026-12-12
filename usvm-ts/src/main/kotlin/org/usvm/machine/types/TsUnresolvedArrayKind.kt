package org.usvm.machine.types

import io.ksmt.sort.KBvSort
import org.jacodb.ets.model.EtsArrayType
import org.jacodb.ets.model.EtsBooleanType
import org.jacodb.ets.model.EtsNumberType
import org.jacodb.ets.model.EtsUnknownType
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.api.readArrayIndex
import org.usvm.machine.TsContext
import org.usvm.machine.TsSizeSort
import org.usvm.memory.UReadOnlyMemory

/** Kind selectors live with input elements, so copying elements also preserves their runtime types. */
internal enum class TsUnresolvedArrayKind {
    BOOLEAN,
    NUMBER,
}

/** BigInt is a primitive. Its private cell identity must never escape as a JavaScript reference. */
internal inline fun TsContext.readUnresolvedArrayElement(
    memory: UReadOnlyMemory<*>,
    array: UHeapRef,
    index: UExpr<TsSizeSort>,
    onBigInt: (UExpr<KBvSort>) -> Nothing = {
        throw UnsupportedOperationException("This operation requires a boxed array value and cannot carry BigInt")
    },
): TsUnresolvedValue {
    val unknownArrayType = EtsArrayType(EtsUnknownType, dimensions = 1)
    val refValue = memory.readArrayIndex(array, index, unknownArrayType, addressSort)
    val bigInt = bigIntArrayPayload(refValue)
    if (bigInt != null) onBigInt(bigInt)

    val boolArrayType = EtsArrayType(EtsBooleanType, dimensions = 1)
    val numberArrayType = EtsArrayType(EtsNumberType, dimensions = 1)
    val boolKind = memory.readArrayIndex(array, index, TsUnresolvedArrayKind.BOOLEAN, boolSort)
    val fpKind = memory.readArrayIndex(array, index, TsUnresolvedArrayKind.NUMBER, boolSort)
    // Default allocated cells represent references (undefined), including cells written with complete fake wrappers.
    val refKind = mkNot(mkOr(boolKind, fpKind))
    val type = EtsFakeType(
        boolTypeExpr = boolKind,
        fpTypeExpr = fpKind,
        refTypeExpr = refKind,
    )
    val boolValue = memory.readArrayIndex(array, index, boolArrayType, boolSort)
    val fpValue = memory.readArrayIndex(array, index, numberArrayType, fp64Sort)

    return TsUnresolvedValue(
        boolValue = boolValue,
        fpValue = fpValue,
        refValue = refValue,
        type = type,
    )
}
