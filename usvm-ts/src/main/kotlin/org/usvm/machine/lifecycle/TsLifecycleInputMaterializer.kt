package org.usvm.machine.lifecycle

import org.jacodb.ets.model.BasicBlock
import org.jacodb.ets.model.EtsBlockCfg
import org.jacodb.ets.model.EtsLocal
import org.jacodb.ets.model.EtsMethodImpl
import org.jacodb.ets.model.EtsModifier
import org.jacodb.ets.model.EtsModifiers
import org.jacodb.ets.model.EtsReturnStmt
import org.jacodb.ets.model.EtsStmtLocation
import org.jacodb.ets.utils.NAMED_FUNCTION_REFERENCE_PREFIX

internal fun TsLifecycleMethodBuilder.materialize(input: TsLifecycleInput): EtsLocal = when (input) {
    is TsLifecycleInput.Literal -> {
        val local = newLocal(input.value.type)
        assign(target = local, value = input.value)
        local
    }
    is TsLifecycleInput.Constructed -> {
        val arguments = input.arguments.map { materialize(it) }
        construct(constructor = input.constructor, arguments = arguments, type = input.type)
    }
    is TsLifecycleInput.Callback -> materializeCallback(input)
}

private fun TsLifecycleMethodBuilder.materializeCallback(input: TsLifecycleInput.Callback): EtsLocal {
    val signature = input.functionType.signature.copy(enclosingClass = owner, name = callbackName())
    val callback = EtsMethodImpl(
        signature = signature,
        typeParameters = input.functionType.typeParameters,
        modifiers = EtsModifiers.of(EtsModifier.STATIC),
        isStrictMode = true,
    )
    val returnStatement = EtsReturnStmt(
        location = EtsStmtLocation(method = callback, index = 0),
        returnValue = input.returnOperand,
    )
    val body = BasicBlock(id = 0, statements = listOf(returnStatement))
    callback.body.cfg = EtsBlockCfg(
        blocks = listOf(body),
        successors = mapOf(0 to emptyList()),
    )
    registerCallback(callback)

    val referenceType = input.functionType.copy(signature = signature, isArrow = true)
    val reference = EtsLocal(name = "$NAMED_FUNCTION_REFERENCE_PREFIX${signature.name}", type = referenceType)
    val local = newLocal(input.functionType)
    assign(target = local, value = reference)
    return local
}
