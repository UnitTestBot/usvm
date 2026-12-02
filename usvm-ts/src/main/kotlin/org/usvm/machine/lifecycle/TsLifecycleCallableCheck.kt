package org.usvm.machine.lifecycle

import org.jacodb.ets.model.EtsBooleanType
import org.jacodb.ets.model.EtsEntity
import org.jacodb.ets.model.EtsLocal
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.machine.expr.TsExprResolver

/** Prevents a generated follow-up from invoking a value without an executable runtime binding. */
internal data class TsLifecycleCallableCheck(val pointer: EtsLocal) : EtsEntity {
    override val type = EtsBooleanType

    override fun <R> accept(visitor: EtsEntity.Visitor<R>): R {
        if (visitor is EtsEntity.Visitor.Default) return visitor.defaultVisit(this)
        error("A lifecycle guard must be resolved by the TypeScript expression resolver")
    }
}

internal fun TsExprResolver.resolveLifecycleCallableCheck(check: TsLifecycleCallableCheck): UExpr<*>? = with(ctx) {
    val value = resolve(check.pointer) ?: return null
    val (reference, guard) = if (value.isFakeObject()) {
        value.extractRef(scope) to value.getFakeType(scope).refTypeExpr
    } else {
        value to trueExpr
    }
    val hasBody = reference is UConcreteHeapRef && scope.calcOnState { associatedFunction[reference] != null }
    if (hasBody) guard else falseExpr
}
