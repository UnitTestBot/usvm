package org.usvm.machine.expr

import org.jacodb.ets.model.EtsClassType
import org.jacodb.ets.model.EtsLocal
import org.jacodb.ets.model.EtsUnclearRefType
import org.usvm.UHeapRef
import org.usvm.machine.TsContext
import org.usvm.machine.interpreter.TsStepScope
import org.usvm.util.EtsHierarchy
import org.usvm.util.arrayStorageType
import org.usvm.util.getAllFields
import org.usvm.util.hasStringName

/** A write can shadow an ordinary prototype method, but an accessor needs descriptor semantics. */
internal fun TsContext.ensureSupportedDeclaredMemberAccess(
    scope: TsStepScope,
    instance: UHeapRef,
    local: EtsLocal,
    fieldName: String,
    hierarchy: EtsHierarchy,
    isWrite: Boolean = false,
) {
    val runtimeType = scope.calcOnState { arrayStorageType(instance, local.type) }
    if (runtimeType !is EtsClassType && runtimeType !is EtsUnclearRefType) return

    val owners = hierarchy.classesForType(runtimeType)
    val requiresPrototypeMember = owners.any { owner ->
        val hasDataField = owner.getAllFields(hierarchy).any { !it.isStatic && it.hasStringName(fieldName) }
        val method = hierarchy.nearestInstanceMethod(owner, methodName = fieldName)
        !hasDataField && method != null && (method.isAccessor || !isWrite)
    }
    if (requiresPrototypeMember) {
        throw UnsupportedOperationException(
            "Declared class member '$fieldName' needs accessor or method-value semantics",
        )
    }
}
