package org.usvm.machine.expr

import org.jacodb.ets.model.EtsFile
import org.jacodb.ets.model.EtsLocal
import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.utils.getDeclaredLocals
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.isFalse
import org.usvm.machine.call.isBuiltinGlobalType
import org.usvm.machine.interpreter.getGlobals
import org.usvm.machine.state.TsState
import org.usvm.util.mkFieldLValue

private const val MATH_E = 2.718281828459045
private const val MATH_LN10 = 2.302585092994046
private const val MATH_LN2 = 0.6931471805599453
private const val MATH_LOG10E = 0.4342944819032518
private const val MATH_LOG2E = 1.4426950408889634
private const val MATH_PI = 3.141592653589793
private const val MATH_SQRT1_2 = 0.7071067811865476
private const val MATH_SQRT2 = 1.4142135623730951

private val nativeMathConstants = mapOf(
    "E" to MATH_E,
    "LN10" to MATH_LN10,
    "LN2" to MATH_LN2,
    "LOG10E" to MATH_LOG10E,
    "LOG2E" to MATH_LOG2E,
    "PI" to MATH_PI,
    "SQRT1_2" to MATH_SQRT1_2,
    "SQRT2" to MATH_SQRT2,
)

private fun EtsFile.hasMathBinding(): Boolean =
    getGlobals().any { it.name == "Math" } || importInfos.any { it.name == "Math" }

internal fun TsState.resolveMathLocal(method: EtsMethod, local: EtsLocal): UHeapRef? {
    val parameter = method.parameters.any { it.name == local.name }
    val assigned = method.getDeclaredLocals().any { it.name == local.name }
    if (parameter || assigned) return null

    val file = method.enclosingClass?.declaringFile ?: return null
    if (file.hasMathBinding()) return null

    // The frontend includes both implicit globals and uninitialized declarations in the local table.
    val binding = method.locals.firstOrNull { it.name == local.name }
    val nativeType = (binding ?: local).type.isBuiltinGlobalType(expectedName = "Math")
    if (nativeType) return nativeMathObject()
    if (binding != null) return ctx.mkUndefinedValue()

    return null
}

internal fun TsState.nativeMathGlobal(file: EtsFile, name: String): UConcreteHeapRef? {
    if (name != "Math" || file.hasMathBinding()) return null
    return nativeMathObject()
}

/** The implicit Math global is one ordinary SDK object shared by all aliases. */
private fun TsState.nativeMathObject(): UConcreteHeapRef? {
    val owner = ctx.scene.sdkClasses.singleOrNull { it.name == "Math" } ?: return null
    val existing = staticStorage[owner]
    if (existing != null) return existing

    val instance = getStaticInstance(owner)
    with(ctx) {
        for ((field, value) in nativeMathConstants) {
            memory.write(mkFieldLValue(fp64Sort, instance, field), mkFp64(value), guard = trueExpr)
        }
    }
    return instance
}

/** Property descriptors of the native constants are not mutable ordinary field storage. */
internal fun TsState.isNativeMathConstant(instance: UHeapRef, field: String): Boolean {
    if (field !in nativeMathConstants) return false
    val owner = ctx.scene.sdkClasses.singleOrNull { it.name == "Math" } ?: return false
    return staticStorage[owner] == instance
}

/** Only the original method of the actual Math object may bypass virtual lookup. */
internal fun TsState.isNativeMathMethod(receiver: UExpr<*>, fieldName: String): Boolean {
    val owner = ctx.scene.sdkClasses.singleOrNull { it.name == "Math" } ?: return false
    val instance = staticStorage[owner] ?: return false
    if (receiver != instance) return false

    val written = ctx.writtenPropertyLValue(instance, fieldName = fieldName)
    val deleted = ctx.deletedFieldLValue(instance, fieldName = fieldName)
    val untouched = memory.read(written).isFalse && memory.read(deleted).isFalse
    return untouched && (instance to fieldName) !in writtenConcreteFields
}
