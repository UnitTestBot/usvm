package org.usvm.machine.expr

import io.ksmt.utils.asExpr
import org.jacodb.ets.model.EtsValue
import org.usvm.UExpr
import org.usvm.machine.TsRuntimeFeatureLimitationReason

/** String identity and existing exact primitive conversions; broader ToPrimitive remains explicit. */
internal fun TsExprResolver.handleStringConverter(args: List<EtsValue>): UExpr<*>? = with(ctx) {
    val arguments = buildList {
        for (argument in args) {
            val value = resolve(argument) ?: return null
            add(value)
        }
    }
    if (arguments.isEmpty()) return mkStringConstant("", scope)

    val input = arguments.first()
    val value = if (input.isFakeObject()) {
        val payload = input.extractSingleValueFromFakeObjectOrNull(scope)
        if (payload == null) {
            stopRuntimeFeatureLimitation(
                reason = TsRuntimeFeatureLimitationReason.STRING_PRIMITIVE_CONVERSION,
                detail = "String conversion of a mixed runtime kind requires a ToPrimitive model",
            )
            return null
        }
        payload
    } else {
        input
    }

    val constant = concreteStringValue(value)
    if (constant != null) return mkStringConstant(constant, scope)

    if (value.sort == boolSort) {
        val text = mkIte(value.asExpr(boolSort), mkStringConstant("true", scope), mkStringConstant("false", scope))
        return resolveHeapRef(scope, text)
    }
    if (value.sort == addressSort) {
        val reference = resolveHeapRef(scope, value.asExpr(addressSort)) ?: return null
        val referenceConstant = concreteStringValue(reference)
        if (referenceConstant != null) return mkStringConstant(referenceConstant, scope)

        val hasStringBacking = scope.calcOnState { reference in boundedStringBackingRefs }
        if (hasStringBacking) return reference
    }

    stopRuntimeFeatureLimitation(
        reason = TsRuntimeFeatureLimitationReason.STRING_PRIMITIVE_CONVERSION,
        detail = "String conversion requires a modeled string or exact primitive: $value",
    )
    null
}
