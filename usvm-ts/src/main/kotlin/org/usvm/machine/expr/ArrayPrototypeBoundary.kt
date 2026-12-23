package org.usvm.machine.expr

import io.ksmt.utils.asExpr
import org.jacodb.ets.model.EtsArrayType
import org.jacodb.ets.model.EtsUnknownType
import org.usvm.UBoolExpr
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.UIteExpr
import org.usvm.isFalse
import org.usvm.machine.TsVirtualMethodCallStmt
import org.usvm.machine.throwTypeError
import org.usvm.util.arrayStorageType

/** Missing own array slots may yield undefined only while prototype changes stay outside the supported domain. */
internal fun TsExprResolver.ensureSupportedArrayPrototypeAccess(receiver: UHeapRef, fieldName: String): Boolean {
    if (receiver is UIteExpr<*>) {
        val resolved = ctx.resolveHeapRef(scope, receiver) ?: return false
        return ensureSupportedArrayPrototypeAccess(resolved, fieldName)
    }

    if (receiver == ctx.mkTsNullValue() || receiver == ctx.mkUndefinedValue()) return true

    if (fieldName == "__proto__") {
        val runtimeType = scope.calcOnState { arrayStorageType(receiver, EtsUnknownType) }
        if (runtimeType is EtsArrayType) {
            throw UnsupportedOperationException("Array prototype access and mutation are not modeled")
        }
    }
    if (fieldName != "prototype" || receiver !is UConcreteHeapRef) return true

    val signature = ctx.classConstructorSignature(receiver) ?: return true
    val coreConstructor = ctx.scene.sdkClasses.any { clazz ->
        clazz.signature == signature && clazz.name in setOf("Object", "Array")
    }
    if (coreConstructor) {
        throw UnsupportedOperationException("Builtin Object and Array prototype access is not modeled")
    }
    return true
}

internal fun TsExprResolver.ensureSupportedObjectMutation(stmt: TsVirtualMethodCallStmt): Boolean = with(ctx) {
    val changesOrExposesProperties = stmt.call.callee.name in setOf(
        "setPrototypeOf", "getPrototypeOf", "defineProperty", "defineProperties", "assign",
        "freeze", "seal", "preventExtensions",
    )
    if (!changesOrExposesProperties) return true

    val receiver = stmt.instance as? UConcreteHeapRef ?: return true
    val signature = ctx.classConstructorSignature(receiver) ?: return true
    val builtinObject = ctx.scene.sdkClasses.any { clazz -> clazz.name == "Object" && clazz.signature == signature }
    if (!builtinObject) return true

    if (stmt.call.callee.name == "getPrototypeOf") {
        // Even an ordinary object can expose Object.prototype, which supplies inherited array indexes.
        throw UnsupportedOperationException("Builtin prototype reflection is not modeled")
    }

    val target = stmt.args.firstOrNull() ?: mkUndefinedValue()
    val requiresCoercibleTarget = stmt.call.callee.name in setOf(
        "assign", "defineProperty", "defineProperties", "setPrototypeOf",
    )
    if (requiresCoercibleTarget && !ensureObjectTargetCoercible(target)) return false

    val changesDescriptors = stmt.call.callee.name in setOf(
        "defineProperty", "defineProperties", "freeze", "seal", "preventExtensions",
    )
    val changedKey = if (stmt.call.callee.name == "defineProperty") {
        (stmt.args.getOrNull(1) as? UConcreteHeapRef)?.let(::getStringConstantValue)
    } else {
        null
    }
    if (changesDescriptors) {
        val affectsConstructorField = objectTargetCondition(target) { reference ->
            constructorOwnFieldOwner(scope, reference, name = changedKey) != null
        }
        scope.fork(mkNot(affectsConstructorField), blockOnFalseState = {
            terminateAsUnsupported(reason = "Changing constructor-created property descriptors is unsupported")
        }) ?: return false
    }

    val changesPropertyLookup = stmt.call.callee.name in setOf("setPrototypeOf", "defineProperty", "defineProperties")
    if (changesPropertyLookup) {
        val targetsClassAccessor = objectTargetCondition(target, ::hasClassAccessors)
        scope.fork(mkNot(targetsClassAccessor), blockOnFalseState = {
            terminateAsUnsupported(reason = "Reflective mutations on classes with accessors are unsupported")
        }) ?: return false
    }

    // Object.assign skips nullish sources. With no other source it cannot change lookup.
    val mayCopyProperties = stmt.call.callee.name == "assign" && stmt.args.drop(1).any { source ->
        source != mkTsNullValue() && source != mkUndefinedValue()
    }
    if (changesPropertyLookup || mayCopyProperties) {
        val targetsProjectConstructorLookup = objectTargetCondition(target) { reference ->
            val isConstructor = namedProjectConstructor(reference) != null
            if (isConstructor) {
                changedKey == null || changedKey == "name" || changedKey == "prototype"
            } else {
                val mayChangeLookup = changedKey == null || changedKey == "constructor" || changedKey == "__proto__"
                mayChangeLookup && allocatedNamedProjectClass(scope, reference) != null
            }
        }
        scope.fork(mkNot(targetsProjectConstructorLookup), blockOnFalseState = {
            terminateAsUnsupported(reason = "Reflective mutation of project class constructor lookup is unsupported")
        }) ?: return false
    }

    val staticType = stmt.call.args.firstOrNull()?.type ?: EtsUnknownType
    val targetsArray = objectTargetCondition(target) { reference ->
        val runtimeType = scope.calcOnState { arrayStorageType(reference, staticType) }
        runtimeType is EtsArrayType
    }
    if (targetsArray.isFalse) return true

    // Ordinary object targets retain their existing dispatcher/model behavior.
    scope.fork(mkNot(targetsArray), blockOnFalseState = {
        terminateAsUnsupported(reason = "Reflective Object operations on arrays are not modeled")
    }) != null
}

private fun TsExprResolver.objectTargetCondition(
    target: UExpr<*>,
    matches: (UHeapRef) -> Boolean,
): UBoolExpr = with(ctx) {
    if (target.sort != addressSort) return falseExpr
    if (target == mkTsNullValue() || target == mkUndefinedValue()) return falseExpr
    if (target.isFakeObject()) {
        val referenceKind = target.getFakeType(scope).refTypeExpr
        val reference = target.extractRef(scope)
        return mkAnd(referenceKind, objectTargetCondition(reference, matches))
    }
    if (target is UIteExpr<*>) {
        return mkIte(
            target.condition,
            objectTargetCondition(target.trueBranch, matches),
            objectTargetCondition(target.falseBranch, matches),
        )
    }

    mkBool(matches(target.asExpr(addressSort)))
}

private fun TsExprResolver.ensureObjectTargetCoercible(target: UExpr<*>): Boolean = with(ctx) {
    if (target.sort != addressSort) return true

    val nullish = if (target.isFakeObject()) {
        val referenceKind = target.getFakeType(scope).refTypeExpr
        val reference = target.extractRef(scope)
        mkAnd(referenceKind, mkIsNullOrUndefined(reference))
    } else {
        mkIsNullOrUndefined(target.asExpr(addressSort))
    }

    return scope.fork(mkNot(nullish), blockOnFalseState = { throwTypeError() }) != null
}
