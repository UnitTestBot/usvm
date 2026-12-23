package org.usvm.machine.expr

import org.jacodb.ets.model.EtsAssignStmt
import org.jacodb.ets.model.EtsClass
import org.jacodb.ets.model.EtsClassType
import org.jacodb.ets.model.EtsInstanceFieldRef
import org.jacodb.ets.model.EtsLocal
import org.jacodb.ets.model.EtsUnclearRefType
import org.jacodb.ets.utils.CONSTRUCTOR_NAME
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

/** A null key asks whether a descriptor operation could affect any constructor-created data slot. */
internal fun TsContext.constructorOwnFieldOwner(
    scope: TsStepScope,
    instance: UHeapRef,
    name: String?,
): EtsClass? {
    val owner = allocatedNamedProjectClass(scope, instance) ?: return null
    if (owner.superClass != null) return null

    val constructors = owner.methods.filter { !it.isStatic && it.name == CONSTRUCTOR_NAME }
    val writesField = constructors.any { constructor ->
        constructor.cfg.stmts.any { stmt ->
            val field = (stmt as? EtsAssignStmt)?.lhv as? EtsInstanceFieldRef
            field != null && field.instance.name == "this" && field.field.wellKnownSymbol == null &&
                (name == null || field.field.name == name) && owner.isUndeclaredDataSlot(field.field.name)
        }
    }

    return owner.takeIf { writesField }
}

private fun EtsClass.isUndeclaredDataSlot(name: String): Boolean {
    if (name in OBJECT_PROTOTYPE_PROPERTIES) return false

    val hasDeclaredField = fields.any { !it.isStatic && it.hasStringName(name) }
    val hasPrototypeMethod = methods.any { !it.isStatic && it.hasStringName(name) }
    return !hasDeclaredField && !hasPrototypeMethod
}
