package org.usvm.machine.expr

import org.jacodb.ets.model.EtsClass
import org.jacodb.ets.model.EtsClassCategory
import org.jacodb.ets.model.EtsClassType
import org.jacodb.ets.model.EtsFieldSignature
import org.jacodb.ets.model.EtsInstanceCallExpr
import org.jacodb.ets.model.EtsInstanceFieldRef
import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.utils.INSTANCE_INIT_METHOD_NAME
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.api.typeStreamOf
import org.usvm.isAllocatedConcreteHeapRef
import org.usvm.isFalse
import org.usvm.machine.TsConcreteMethodCallStmt
import org.usvm.machine.interpreter.TsStepScope
import org.usvm.machine.state.TsMethodResult
import org.usvm.machine.state.lastStmt
import org.usvm.machine.state.newStmt
import org.usvm.types.singleOrNull
import org.usvm.util.EtsHierarchy

/** Only source allocations carry an exact runtime class. Symbolic inputs retain the prototype boundary. */
private fun EtsHierarchy.allocatedClass(scope: TsStepScope, receiver: UHeapRef): EtsClass? {
    if (!isAllocatedConcreteHeapRef(receiver)) return null

    val type = scope.calcOnState { memory.typeStreamOf(receiver).singleOrNull() } as? EtsClassType ?: return null
    return classesForType(type).singleOrNull()?.takeIf { it.category == EtsClassCategory.CLASS }
}

internal fun TsExprResolver.completedClassGetter(field: EtsInstanceFieldRef): UExpr<*>? {
    val result = scope.calcOnState { methodResult } as? TsMethodResult.Success.RegularCall ?: return null
    val method = result.method
    if (!method.isAccessor || method.parameters.isNotEmpty() || method.name != field.field.name) return null

    scope.doWithState { methodResult = TsMethodResult.NoCall }
    return result.value
}

internal fun TsExprResolver.readClassAccessor(
    field: EtsInstanceFieldRef,
    receiver: UHeapRef,
): TsIntrinsicFieldResult<UExpr<*>> {
    val name = field.field.name
    val clazz = hierarchy.allocatedClass(scope, receiver) ?: return TsIntrinsicFieldResult.NotApplicable
    val members = hierarchy.classPrototypeAccessors(clazz, name) ?: return TsIntrinsicFieldResult.NotApplicable
    if (scope.hasWrittenOwnProperty(receiver, name)) return TsIntrinsicFieldResult.NotApplicable

    val couldHaveOwnDeclaration = hierarchy.getAncestors(clazz).any { owner ->
        owner.category == EtsClassCategory.CLASS &&
            owner.fields.any { !it.isStatic && !it.isDeclare && it.name == name }
    }
    if (couldHaveOwnDeclaration) {
        throw UnsupportedOperationException("Own data property '$name' may shadow a class accessor")
    }

    val hasChangedPrototype = scope.calcOnState { (receiver to PROTOTYPE_PROPERTY_NAME) in writtenConcreteFields }
    if (hasChangedPrototype) {
        throw UnsupportedOperationException("Reading class accessor '$name' after prototype mutation is unsupported")
    }

    val getter = resolveClassGetter(members, name)
    if (getter == null) return TsIntrinsicFieldResult.Handled(ctx.mkUndefinedValue())

    val call = EtsInstanceCallExpr(
        instance = field.instance,
        callee = getter.signature,
        args = emptyList(),
        type = field.type,
    )
    val returnSite = scope.calcOnState { lastStmt }
    val getterCall = TsConcreteMethodCallStmt(
        callee = getter,
        call = call,
        resolvedReceiver = receiver,
        instance = receiver,
        args = emptyList(),
        returnSite = returnSite,
    )
    scope.doWithState { newStmt(getterCall) }
    return TsIntrinsicFieldResult.Stopped
}

private fun resolveClassGetter(members: List<EtsMethod>, name: String): EtsMethod? {
    val accessorsAreUnambiguous = members.all { it.isAccessor && it.parameters.size <= 1 } &&
        members.count { it.parameters.isEmpty() } <= 1 &&
        members.count { it.parameters.size == 1 } <= 1
    if (!accessorsAreUnambiguous) {
        throw UnsupportedOperationException("Class prototype property '$name' needs accessor or method-value lookup")
    }

    val getter = members.singleOrNull { it.parameters.isEmpty() } ?: return null
    if (getter.cfg.stmts.isEmpty()) {
        throw UnsupportedOperationException("Class accessor '$name' has no executable getter")
    }
    return getter
}

internal fun TsExprResolver.needsClassAccessorRead(receiver: UHeapRef, name: String): Boolean {
    val clazz = hierarchy.allocatedClass(scope, receiver) ?: return false
    return hierarchy.classPrototypeAccessors(clazz, name)?.any { it.isAccessor } == true
}

internal fun TsExprResolver.hasClassAccessors(receiver: UHeapRef): Boolean {
    val clazz = hierarchy.allocatedClass(scope, receiver) ?: return false
    return hierarchy.hasClassAccessors(clazz)
}

internal fun TsExprResolver.ensureClassPrototypeIsNotExposed(receiver: UHeapRef, name: String) {
    val unsupportedAccess = when (name) {
        PROTOTYPE_PROPERTY_NAME -> ctx.allocatedNamedProjectClass(scope, receiver) != null
        "prototype" -> hasProtectedClassPrototype(receiver)
        else -> false
    }
    if (unsupportedAccess) throw UnsupportedOperationException("Project class prototype access is unsupported")
}

private fun TsExprResolver.hasProtectedClassPrototype(receiver: UHeapRef): Boolean {
    val constructor = receiver as? UConcreteHeapRef ?: return false
    val signature = ctx.classConstructorSignature(constructor) ?: return false
    if (ctx.namedProjectClass(signature) != null) return true

    val clazz = hierarchy.classesForType(EtsClassType(signature)).singleOrNull() ?: return false
    return hierarchy.hasClassAccessors(clazz)
}

private fun EtsHierarchy.hasClassAccessors(clazz: EtsClass): Boolean = getAncestors(clazz).any { owner ->
    owner.category == EtsClassCategory.CLASS && owner.methods.any { !it.isStatic && it.isAccessor }
}

internal fun TsStepScope.ensureNoClassAccessorWrite(
    receiver: UHeapRef,
    field: EtsFieldSignature,
    hierarchy: EtsHierarchy,
) {
    val clazz = hierarchy.allocatedClass(this, receiver) ?: return
    if (field.name == PROTOTYPE_PROPERTY_NAME && hierarchy.hasClassAccessors(clazz)) {
        throw UnsupportedOperationException("Prototype mutation on classes with accessors is unsupported")
    }

    val members = hierarchy.classPrototypeAccessors(clazz, field.name) ?: return
    if (members.none { it.isAccessor } || hasWrittenOwnProperty(receiver, field.name)) return

    val method = calcOnState { lastEnteredMethod }
    val definingClassField = method.name == INSTANCE_INIT_METHOD_NAME &&
        method.signature.enclosingClass == field.enclosingClass &&
        method.enclosingClass?.fields?.any { !it.isStatic && it.name == field.name } == true
    if (definingClassField) return

    throw UnsupportedOperationException("Writing class accessor '${field.name}' is unsupported")
}

private fun TsStepScope.hasWrittenOwnProperty(receiver: UHeapRef, name: String): Boolean = calcOnState {
    val written = (receiver to name) in writtenConcreteFields
    written && memory.read(ctx.deletedFieldLValue(receiver, name)).isFalse
}
