package org.usvm.machine.expr

import org.jacodb.ets.model.EtsAssignStmt
import org.jacodb.ets.model.EtsBooleanType
import org.jacodb.ets.model.EtsClass
import org.jacodb.ets.model.EtsClassType
import org.jacodb.ets.model.EtsInstanceFieldRef
import org.jacodb.ets.model.EtsLocal
import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsNumberType
import org.jacodb.ets.model.EtsStringType
import org.jacodb.ets.model.EtsUnclearRefType
import org.jacodb.ets.utils.CONSTRUCTOR_NAME
import org.usvm.UHeapRef
import org.usvm.machine.TsContext
import org.usvm.machine.interpreter.TsStepScope
import org.usvm.util.EtsHierarchy
import org.usvm.util.arrayStorageType
import org.usvm.util.getAllFields
import org.usvm.util.hasStringName

/** EtsIR currently represents accessors and ordinary prototype methods with the same method metadata. */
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
        val writesOrdinaryMethod = isWrite && method?.hasOrdinaryMethodSignature() == true
        !hasDataField && method != null && !writesOrdinaryMethod
    }
    if (requiresPrototypeMember) {
        throw UnsupportedOperationException(
            "Declared class member '$fieldName' needs accessor or method-value semantics",
        )
    }
}

/** Identifies constructor-created own data slots on concrete project classes without a superclass. */
internal fun TsContext.constructorOwnFieldOwner(
    scope: TsStepScope,
    instance: UHeapRef,
    name: String,
): EtsClass? {
    if (name in OBJECT_PROTOTYPE_PROPERTIES) return null

    val owner = allocatedNamedProjectClass(scope, instance) ?: return null
    if (owner.superClass != null) return null

    val hasDeclaredField = owner.fields.any { !it.isStatic && it.hasStringName(name) }
    val hasPrototypeMethod = owner.methods.any { !it.isStatic && it.hasStringName(name) }
    if (hasDeclaredField || hasPrototypeMethod) return null

    val writesField = owner.methods.filter { !it.isStatic && it.name == CONSTRUCTOR_NAME }.any { constructor ->
        constructor.cfg.stmts.any { stmt ->
            val field = (stmt as? EtsAssignStmt)?.lhv as? EtsInstanceFieldRef
            field != null && field.instance.name == "this" &&
                field.field.name == name && field.field.wellKnownSymbol == null
        }
    }

    return owner.takeIf { writesField }
}

private fun EtsMethod.hasOrdinaryMethodSignature(): Boolean {
    // A TypeScript getter has no parameters; a setter has one parameter and returns void.
    val returnsPrimitiveValue = returnType == EtsBooleanType || returnType == EtsNumberType ||
        returnType == EtsStringType
    return when (parameters.size) {
        0 -> false
        1 -> returnsPrimitiveValue
        else -> true
    }
}
