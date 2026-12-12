package org.usvm.machine.expr

import org.jacodb.ets.model.EtsLocal
import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsUnclearRefType
import org.jacodb.ets.utils.getDeclaredLocals
import org.usvm.machine.TsContext
import org.usvm.machine.call.intrinsic.type
import org.usvm.machine.interpreter.getGlobals
import org.usvm.util.EtsHierarchy

internal val uint8ConstructorSignature = EtsHierarchy.OBJECT_CLASS.signature.copy(name = "Uint8Array")
internal val uint8InstanceType = TsByteObjectKind.UINT8_ARRAY.type()

/** The frontend also lists references to ambient globals among method.locals. Check actual declarations. */
internal fun TsContext.isNativeUint8Constructor(local: EtsLocal, method: EtsMethod): Boolean {
    val type = local.type as? EtsUnclearRefType ?: return false
    if (local.name != uint8ConstructorSignature.name || type.name != "Uint8ArrayConstructor") return false

    val file = method.enclosingClass?.declaringFile ?: return false
    val shadowed = method.parameters.any { it.name == local.name } ||
        method.getDeclaredLocals().any { it.name == local.name } ||
        file.getGlobals().any { it.name == local.name } ||
        file.importInfos.any { it.name == local.name } ||
        scene.projectClasses.any { it.name == local.name }

    return !shadowed
}
