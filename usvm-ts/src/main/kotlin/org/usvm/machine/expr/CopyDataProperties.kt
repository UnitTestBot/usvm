package org.usvm.machine.expr

import io.ksmt.utils.asExpr
import org.jacodb.ets.model.EtsAnyType
import org.jacodb.ets.model.EtsCopyDataPropertiesStmt
import org.jacodb.ets.model.EtsFieldSignature
import org.jacodb.ets.model.EtsValue
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.isAllocatedConcreteHeapRef
import org.usvm.machine.TsRuntimeFeatureLimitationReason
import org.usvm.machine.call.intrinsic.TsObjectOwnPropertyModels
import org.usvm.machine.throwTypeError
import org.usvm.machine.types.TsUnresolvedValue
import org.usvm.machine.types.mkFakeValue

/** Object spread and object rest use the same operation, with different nullish handling. */
internal fun TsExprResolver.handleCopyDataProperties(stmt: EtsCopyDataPropertiesStmt): Unit? = with(ctx) {
    val source = copyOperand(stmt.source) ?: return null
    if (source.sort == fp64Sort || source.sort == boolSort) return Unit
    if (source.sort != addressSort) return unsupportedCopy("Unknown source representation")

    val reference = resolveHeapRef(scope, source.asExpr(addressSort)) ?: return null
    if (reference == mkTsNullValue() || reference == mkUndefinedValue()) {
        if (!stmt.throwOnNullishSource) return Unit
        scope.doWithState { throwTypeError() }
        return null
    }

    if (reference !is UConcreteHeapRef || !isAllocatedConcreteHeapRef(reference)) {
        return unsupportedCopy("Source has no complete inventory of own properties")
    }
    val properties = scope.calcOnState { TsObjectOwnPropertyModels.snapshotForCopy(this, reference) }
        ?: return unsupportedCopy("Source needs unsupported descriptors or key order")
    val excluded = excludedNames(stmt.excludedKeys) ?: return null

    defineCopiedProperties(stmt, properties, excluded)
}

private fun TsExprResolver.copyOperand(operand: EtsValue): UExpr<*>? = with(ctx) {
    val value = resolve(operand) ?: return null
    if (!value.isFakeObject()) return value

    val payload = value.extractSingleValueFromFakeObjectOrNull(scope)
    if (payload == null) unsupportedCopy("Unresolved runtime kind in object copy")
    payload
}

private fun TsExprResolver.excludedNames(keys: List<EtsValue>): Set<String>? {
    val names = mutableSetOf<String>()
    for (key in keys) {
        val value = copyOperand(key) ?: return null
        val name = concreteStringValue(value)
        if (name == null) {
            unsupportedCopy("Symbolic exclusion key in object rest")
            return null
        }
        names += name
    }
    return names
}

private fun TsExprResolver.defineCopiedProperties(
    stmt: EtsCopyDataPropertiesStmt,
    properties: Map<String, TsUnresolvedValue>,
    excluded: Set<String>,
): Unit? = with(ctx) {
    val target = copyOperand(stmt.target) ?: return null
    if (target.sort != addressSort) return unsupportedCopy("Non-object destination")
    val reference = resolveHeapRef(scope, target.asExpr(addressSort)) ?: return null
    val literal = objectLiteralClass(scope, reference, hierarchy)
        ?: return unsupportedCopy("Destination is not an allocated literal")

    // The frontend also lists fields initialized *after* this copy. Only earlier writes are present.
    val ambiguousPrototype = scope.calcOnState { (reference to PROTOTYPE_PROPERTY_NAME) in writtenConcreteFields }
    if (ambiguousPrototype) return unsupportedCopy("Destination has an ambiguous prototype")

    for ((name, payload) in properties) {
        if (name in excluded) continue
        val value = scope.calcOnState { mkFakeValue(scope, payload) } ?: return null
        val field = EtsFieldSignature(enclosingClass = literal.signature, name = name, type = EtsAnyType)
        assignToInstanceField(scope, stmt.target, reference, field, value, hierarchy) ?: return null
    }
    Unit
}

private fun TsExprResolver.unsupportedCopy(detail: String): Unit? {
    stopRuntimeFeatureLimitation(reason = TsRuntimeFeatureLimitationReason.OBJECT_COPY_PROPERTIES_UNSUPPORTED, detail)
    return null
}
