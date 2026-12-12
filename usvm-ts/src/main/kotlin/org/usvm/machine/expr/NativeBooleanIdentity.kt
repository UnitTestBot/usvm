package org.usvm.machine.expr

import org.jacodb.ets.model.EtsBooleanType
import org.jacodb.ets.model.EtsClassSignature
import org.jacodb.ets.model.EtsFunctionType
import org.jacodb.ets.model.EtsGenericType
import org.jacodb.ets.model.EtsLocal
import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsUndefinedType
import org.jacodb.ets.model.EtsUnionType
import org.jacodb.ets.model.EtsValue
import org.jacodb.ets.utils.DEFAULT_ARK_CLASS_NAME
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.collection.field.UFieldLValue
import org.usvm.isTrue
import org.usvm.machine.TsContext
import org.usvm.machine.interpreter.TsStepScope
import org.usvm.util.EtsHierarchy

private val nativeBooleanSignature = EtsHierarchy.OBJECT_CLASS.signature.copy(name = "Boolean")
private object BooleanBindingWritten

/** The frontend emits an anonymous generic signature when reading the standard Boolean binding. */
private fun EtsLocal.matchesNativeBoolean(): Boolean {
    if (name != nativeBooleanSignature.name) return false

    val functionType = type as? EtsFunctionType ?: return false
    val signature = functionType.signature
    val parameter = signature.parameters.singleOrNull() ?: return false
    val generic = functionType.typeParameters.singleOrNull() as? EtsGenericType ?: return false
    // Under strictNullChecks the optional parameter of Boolean<T>(value?: T) includes undefined.
    val parameterType = parameter.type
    val optionalGeneric = parameterType is EtsUnionType && parameterType.types.size == 2 &&
        generic in parameterType.types && EtsUndefinedType in parameterType.types
    return signature.enclosingClass == EtsClassSignature.UNKNOWN &&
        signature.name.isEmpty() && signature.returnType == EtsBooleanType && !functionType.isArrow &&
        (parameterType == generic || optionalGeneric) && parameter.isOptional && !parameter.isRest &&
        generic.constraint == null && generic.defaultType == null
}

// The frontend represents writes to a free global as a local assignment in the writing method.
internal fun TsContext.recordPossibleBooleanWrite(scope: TsStepScope, local: EtsLocal, method: EtsMethod) {
    if (!local.matchesNativeBoolean()) return
    val parameter = method.parameters.any { it.name == local.name }
    if (parameter) return

    val constructor = classConstructorRef(nativeBooleanSignature, scope)
    val marker = UFieldLValue(boolSort, constructor, BooleanBindingWritten)
    scope.doWithState { memory.write(marker, trueExpr, guard = trueExpr) }
}

internal fun TsContext.booleanBindingWasWritten(scope: TsStepScope, constructor: UConcreteHeapRef): Boolean {
    // The unwritten field on a static reference is symbolic. Only our unconditional write sets it to true.
    val marker = UFieldLValue(boolSort, constructor, BooleanBindingWritten)
    return scope.calcOnState { memory.read(marker).isTrue }
}

internal fun TsContext.nativeBooleanGlobal(
    scope: TsStepScope,
    local: EtsLocal,
    currentMethod: EtsMethod,
): UConcreteHeapRef? {
    if (!local.matchesNativeBoolean()) return null

    val sourceFile = currentMethod.enclosingClass?.declaringFile ?: return null
    val moduleClass = sourceFile.classes.firstOrNull { it.name == DEFAULT_ARK_CLASS_NAME } ?: return null
    val hasModuleBinding = moduleClass.fields.any { it.name == local.name } ||
        moduleClass.methods.any { it.name == local.name }
    if (hasModuleBinding) return null

    return classConstructorRef(nativeBooleanSignature, scope)
}

internal fun TsContext.isNativeBoolean(value: UExpr<*>): Boolean =
    value is UConcreteHeapRef && classConstructorSignature(value) == nativeBooleanSignature

internal fun TsExprResolver.callNativeBoolean(arguments: List<EtsValue>): UExpr<*>? = with(ctx) {
    if (arguments.isEmpty()) return falseExpr

    val value = resolve(arguments.first()) ?: return null
    for (argument in arguments.drop(1)) {
        resolve(argument) ?: return null
    }

    scope.ensureTruthinessSupported(value) ?: return null
    mkTruthyExpr(value, scope)
}
