package org.usvm.machine.interpreter

import io.ksmt.utils.asExpr
import org.jacodb.ets.model.EtsArrayType
import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.utils.CONSTRUCTOR_NAME
import org.usvm.machine.TsConcreteMethodCallStmt
import org.usvm.machine.TsContext
import org.usvm.machine.expr.mkNotNullOrUndefined
import org.usvm.util.arrayStorageType

internal fun ensureForwardedRestIsPacked(
    ctx: TsContext,
    scope: TsStepScope,
    stmt: TsConcreteMethodCallStmt,
    callee: EtsMethod,
): Boolean = with(ctx) {
    val restParameter = callee.parameters.lastOrNull()
    val expectsPackedArguments = stmt.location.method.name == CONSTRUCTOR_NAME &&
        callee.name == CONSTRUCTOR_NAME && restParameter?.isRest == true &&
        stmt.args.size == callee.parameters.size
    if (!expectsPackedArguments) {
        throw UnsupportedOperationException("Invalid rest-argument forwarding to ${callee.signature}")
    }

    val argument = stmt.args.last()
    if (argument.sort != addressSort) {
        throw UnsupportedOperationException("Forwarded rest arguments need array storage for ${callee.signature}")
    }

    val reference = argument.asExpr(addressSort)
    val arrayType = scope.calcOnState {
        arrayStorageType(reference, requireNotNull(restParameter).type)
    } as? EtsArrayType
    val isPacked = if (arrayType != null) {
        scope.calcOnState {
            mkAnd(mkNotNullOrUndefined(reference), memory.types.evalIsSubtype(reference, arrayType))
        }
    } else {
        falseExpr
    }
    return scope.fork(isPacked, blockOnFalseState = {
        terminateAsUnsupported(reason = "Forwarded rest arguments need array storage for ${callee.signature}")
    }) != null
}
