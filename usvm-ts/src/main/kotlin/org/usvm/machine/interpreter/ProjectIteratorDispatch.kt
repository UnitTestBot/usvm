package org.usvm.machine.interpreter

import io.ksmt.utils.asExpr
import org.jacodb.ets.model.EtsClassType
import org.jacodb.ets.model.EtsWellKnownSymbol
import org.usvm.api.typeStreamOf
import org.usvm.machine.TsContext
import org.usvm.machine.TsInterpreterObserver
import org.usvm.machine.TsRuntimeFeatureLimitationEvent
import org.usvm.machine.TsRuntimeFeatureLimitationReason
import org.usvm.machine.TsVirtualMethodCallStmt
import org.usvm.machine.expr.TsExprResolver
import org.usvm.machine.onRuntimeFeatureLimitationSafely
import org.usvm.machine.state.TsState
import org.usvm.machine.state.lastStmt
import org.usvm.machine.state.newStmt
import org.usvm.types.TypesResult
import org.usvm.util.EtsHierarchy
import org.usvm.util.isResolved

internal fun TsContext.tryDispatchProjectIterator(
    scope: TsStepScope,
    stmt: TsVirtualMethodCallStmt,
    hierarchy: EtsHierarchy,
    observer: TsInterpreterObserver?,
    resolver: TsExprResolver,
): Boolean {
    if (stmt.call.wellKnownSymbol != EtsWellKnownSymbol.ITERATOR) return false

    val reason = TsRuntimeFeatureLimitationReason.ARRAY_ITERATOR_UNSUPPORTED
    val instance = stmt.instance
    if (instance.sort != addressSort) {
        resolver.stopRuntimeFeatureLimitation(reason = reason, detail = "No modeled iterator for this receiver")
        return true
    }

    val receiver = instance.asExpr(addressSort)
    val types = scope.calcOnState { memory.typeStreamOf(receiver).take(scene.projectAndSdkClasses.size + 1) }
    val projectTypes = if (types is TypesResult.SuccessfulTypesResult) {
        types.types.filterIsInstance<EtsClassType>().distinct()
    } else {
        emptyList()
    }

    val declaredType = stmt.call.instance.type as? EtsClassType
    val declaredOwners = if (declaredType?.isResolved() == true) {
        hierarchy.classesForType(declaredType)
    } else {
        emptyList()
    }
    val exactRuntimeType = if (types is TypesResult.SuccessfulTypesResult) {
        types.types.singleOrNull() as? EtsClassType
    } else {
        null
    }

    val targets = projectTypes.mapNotNull { type ->
        val owner = hierarchy.classesForType(type).singleOrNull() ?: return@mapNotNull null
        val hasOwnerEvidence = type == exactRuntimeType ||
            declaredOwners.any { it in hierarchy.getAncestors(owner) }
        if (!hasOwnerEvidence) return@mapNotNull null

        val method = hierarchy.instanceSymbolMethod(owner, EtsWellKnownSymbol.ITERATOR)
            ?: return@mapNotNull null
        if (method.enclosingClass !in scene.projectClasses) return@mapNotNull null

        val matchesType = scope.calcOnState {
            mkAnd(memory.types.evalIsSubtype(receiver, type), memory.types.evalIsSupertype(receiver, type))
        }
        val enter: (TsState) -> Unit = { state -> state.newStmt(stmt.toConcrete(method)) }
        matchesType to enter
    }

    val detail = "No modeled or declared Symbol.iterator method for this receiver"
    if (targets.isEmpty()) {
        resolver.stopRuntimeFeatureLimitation(reason = reason, detail = detail)
        return true
    }

    val unmatched = mkNot(mkOr(targets.map { it.first }))
    val unsupported: (TsState) -> Unit = { state ->
        observer?.onRuntimeFeatureLimitationSafely(
            TsRuntimeFeatureLimitationEvent(statement = state.lastStmt, reason = reason, detail = detail),
        )
        state.terminateAsUnsupported(reason = "$reason: $detail")
    }
    scope.forkMulti(targets + (unmatched to unsupported))
    return true
}
