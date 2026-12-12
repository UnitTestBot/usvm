package org.usvm.machine.expr

import org.jacodb.ets.model.EtsInstanceFieldRef
import org.jacodb.ets.model.EtsMethodSignature
import org.jacodb.ets.model.EtsUnknownType
import org.usvm.UConcreteHeapRef
import org.usvm.collection.field.UFieldLValue
import org.usvm.isFalse
import org.usvm.machine.TsContext
import org.usvm.machine.call.TsUnknownCall
import org.usvm.machine.runtimeFunctionType
import org.usvm.machine.state.TsState
import org.usvm.machine.types.extractValue

private val objectMutators = setOf("assign", "defineProperty", "defineProperties", "setPrototypeOf")

/** These Object methods ignore this, so extraction retains the native target even after a later replacement. */
internal fun TsExprResolver.tryCaptureNativeObjectMutation(field: EtsInstanceFieldRef): TsExprApproximationResult {
    if (field.field.name !in objectMutators) return TsExprApproximationResult.NoApproximation
    val receiver = resolve(field.instance) ?: return TsExprApproximationResult.ResolveFailure
    if (receiver !is UConcreteHeapRef) return TsExprApproximationResult.NoApproximation
    if (!ctx.isNativeObjectConstructor(receiver)) return TsExprApproximationResult.NoApproximation

    val changed = scope.calcOnState {
        val written = memory.read(ctx.writtenPropertyLValue(receiver, field.field.name))
        val deleted = memory.read(ctx.deletedFieldLValue(receiver, field.field))
        !written.isFalse || !deleted.isFalse
    }
    if (changed) {
        val stored = ctx.resolveField(scope, field.instance, receiver, field.field, hierarchy)
            ?: return TsExprApproximationResult.ResolveFailure
        return TsExprApproximationResult.SuccessfulApproximation(stored)
    }

    val owner = requireNotNull(ctx.classConstructorSignature(receiver))
    val prior = scope.calcOnState {
        capturedInstanceCalls.firstOrNull { (_, captured) ->
            val native = captured.nativeCallee
            native != null && native.enclosingClass == owner && native.name == field.field.name
        }?.key
    }
    if (prior != null) return TsExprApproximationResult.SuccessfulApproximation(prior)

    val callee = EtsMethodSignature(
        enclosingClass = owner,
        name = field.field.name,
        parameters = emptyList(),
        returnType = EtsUnknownType,
    )
    val pointer = scope.calcOnState { memory.allocConcrete(ctx.scene.runtimeFunctionType()) }
    scope.doWithState {
        capturedInstanceCalls = capturedInstanceCalls.put(
            pointer,
            TsCapturedInstanceCall(
                receiver = receiver,
                sourceReceiver = field.instance,
                nativeCallee = callee,
            ),
            ownership,
        )
    }
    return TsExprApproximationResult.SuccessfulApproximation(pointer)
}

private fun TsContext.isNativeObjectConstructor(instance: UConcreteHeapRef): Boolean {
    val signature = classConstructorSignature(instance) ?: return false
    return scene.sdkClasses.any { clazz -> clazz.name == "Object" && clazz.signature == signature }
}

/** A fresh return does not describe writes to the target. Keep the marker separate from user properties. */
private object UnknownOwnProperties

internal fun TsState.invalidateOwnPropertiesAfterResidual(call: TsUnknownCall) {
    val method = call.callee.name
    if (method !in objectMutators) return
    if (method == "assign" && call.arguments.size < 2) return

    val receiver = call.receiver?.resolved as? UConcreteHeapRef ?: return
    if (!ctx.isNativeObjectConstructor(receiver)) return

    val target = call.arguments.firstOrNull()?.resolved ?: return
    val (reference, isReference) = extractValue(target, ctx.addressSort, ctx::getIntermediateRefLValue)
    if (reference == null || isReference.isFalse) return

    val marker = UFieldLValue(ctx.boolSort, reference, UnknownOwnProperties)
    memory.write(marker, ctx.trueExpr, guard = isReference)
}

internal fun TsState.mayHaveUnknownOwnProperties(reference: UConcreteHeapRef): Boolean {
    val marker = UFieldLValue(ctx.boolSort, reference, UnknownOwnProperties)
    return !memory.read(marker).isFalse
}
