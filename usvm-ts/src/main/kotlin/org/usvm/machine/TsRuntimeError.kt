package org.usvm.machine

import org.jacodb.ets.model.EtsClassSignature
import org.jacodb.ets.model.EtsClassType
import org.jacodb.ets.model.EtsFileSignature
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.collection.field.UFieldLValue
import org.usvm.machine.interpreter.TsStepScope
import org.usvm.machine.state.TsMethodResult
import org.usvm.machine.state.TsState

private fun runtimeError(name: String): EtsClassType {
    val file = EtsFileSignature(projectName = "usvm.ts.runtime", fileName = name)
    return EtsClassType(EtsClassSignature(name = name, file = file))
}

/** Runtime identities are separate from user classes with the same spelling. */
internal val TS_TYPE_ERROR_TYPE = runtimeError(name = "TypeError")
internal val TS_RANGE_ERROR_TYPE = runtimeError(name = "RangeError")
private object RangeErrorName

internal fun TsState.throwTypeError() {
    val exception = memory.allocConcrete(TS_TYPE_ERROR_TYPE)
    methodResult = TsMethodResult.TsException(exception, TS_TYPE_ERROR_TYPE)
}

internal fun TsContext.readRangeErrorName(scope: TsStepScope, ref: UHeapRef, name: String): UExpr<*>? {
    if (name != "name" || ref !is UConcreteHeapRef) return null

    val storedName = scope.calcOnState { memory.read(UFieldLValue(addressSort, ref, RangeErrorName)) }
    return storedName.takeIf { it is UConcreteHeapRef && getStringConstantValue(it) == "RangeError" }
}

internal fun TsState.allocateRangeError(): UConcreteHeapRef = with(ctx) {
    val error = memory.allocConcrete(TS_RANGE_ERROR_TYPE)
    val name = mkInitializedStringConstant("RangeError")
    memory.write(UFieldLValue(addressSort, error, RangeErrorName), name, guard = trueExpr)

    error
}
