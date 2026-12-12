package org.usvm.machine.expr

import org.jacodb.ets.model.EtsClassSignature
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

// Creating a closure captures every alternative, even if only the byte constructor is used.
// Keep the other identities distinct so that selecting a wider view remains unsupported.
private val unsignedConstructors = listOf(
    uint8ConstructorSignature,
    uint8ConstructorSignature.copy(name = "Uint16Array"),
    uint8ConstructorSignature.copy(name = "Uint32Array"),
).associateBy { it.name }

internal fun EtsClassSignature.isUnsignedArrayConstructor(): Boolean = unsignedConstructors[name] == this

/** The frontend also lists references to ambient globals among method.locals. Check actual declarations. */
internal fun TsContext.nativeUnsignedConstructor(local: EtsLocal, method: EtsMethod): EtsClassSignature? {
    val signature = unsignedConstructors[local.name] ?: return null
    val type = local.type as? EtsUnclearRefType ?: return null
    if (type.name != "${local.name}Constructor") return null

    val file = method.enclosingClass?.declaringFile ?: return null
    val shadowed = method.parameters.any { it.name == local.name } ||
        method.getDeclaredLocals().any { it.name == local.name } ||
        file.getGlobals().any { it.name == local.name } ||
        file.importInfos.any { it.name == local.name } ||
        scene.projectClasses.any { it.name == local.name }

    return signature.takeUnless { shadowed }
}
