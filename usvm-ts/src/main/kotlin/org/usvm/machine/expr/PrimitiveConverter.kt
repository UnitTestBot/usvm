package org.usvm.machine.expr

import org.jacodb.ets.model.EtsAnyType
import org.jacodb.ets.model.EtsAssignStmt
import org.jacodb.ets.model.EtsBigIntType
import org.jacodb.ets.model.EtsBooleanLiteralType
import org.jacodb.ets.model.EtsBooleanType
import org.jacodb.ets.model.EtsClassSignature
import org.jacodb.ets.model.EtsFunctionType
import org.jacodb.ets.model.EtsLocal
import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsMethodSignature
import org.jacodb.ets.model.EtsNumberType
import org.jacodb.ets.model.EtsPtrCallExpr
import org.jacodb.ets.model.EtsStringType
import org.jacodb.ets.model.EtsType
import org.jacodb.ets.model.EtsUnionType
import org.jacodb.ets.model.EtsValue
import org.jacodb.ets.utils.DEFAULT_ARK_CLASS_NAME
import org.jacodb.ets.utils.DEFAULT_ARK_METHOD_NAME
import org.jacodb.ets.utils.getDeclaredLocals
import org.usvm.UExpr

internal enum class PrimitiveConverter { STRING, NUMBER, BIGINT }

/** Match implicit lib declarations only. A user binding may have exactly the same callable type. */
internal fun TsExprResolver.builtInConverter(expr: EtsPtrCallExpr): PrimitiveConverter? {
    if (expr.receiver != null || expr.callee.enclosingClass != EtsClassSignature.UNKNOWN) return null

    val method = scope.calcOnState { lastEnteredMethod }
    val converter = method.implicitConverter(expr.callee.name, expr.ptr.type) ?: return null
    val pointer = method.originalPointer(expr.ptr) ?: return null

    return converter.takeIf { pointer.name == expr.callee.name }
}

internal fun TsExprResolver.invokeConverter(converter: PrimitiveConverter, args: List<EtsValue>): UExpr<*>? =
    when (converter) {
        PrimitiveConverter.STRING -> handleStringConverter(args)
        PrimitiveConverter.NUMBER -> handleNumberConverter(args)
        PrimitiveConverter.BIGINT -> handleBigIntConverter(args)
    }

internal fun EtsMethod.implicitConverter(name: String, type: EtsType): PrimitiveConverter? {
    val converter = when (name) {
        "String" -> PrimitiveConverter.STRING
        "Number" -> PrimitiveConverter.NUMBER
        "BigInt" -> PrimitiveConverter.BIGINT
        else -> return null
    }
    val signature = (type as? EtsFunctionType)?.signature ?: return null
    if (!signature.matchesConverter(converter) || hasConverterBinding(name)) return null

    return converter
}

private fun EtsMethod.originalPointer(callee: EtsLocal): EtsLocal? {
    if (!callee.name.startsWith("%")) return callee

    val assignments = cfg.stmts.filterIsInstance<EtsAssignStmt>()
    val visited = mutableSetOf<EtsLocal>()
    var pointer = callee
    while (pointer.name.startsWith("%") && visited.add(pointer)) {
        val definition = assignments.singleOrNull { it.lhv == pointer } ?: return null
        pointer = definition.rhv as? EtsLocal ?: return null
    }
    return pointer
}

internal fun EtsMethod.hasConverterBinding(name: String): Boolean {
    val file = enclosingClass?.declaringFile ?: return true
    val topLevel = file.classes.firstOrNull { it.name == DEFAULT_ARK_CLASS_NAME && it.signature.namespace == null }
    val initializer = topLevel?.methods?.firstOrNull { it.name == DEFAULT_ARK_METHOD_NAME }
    return parameters.any { it.name == name } ||
        getDeclaredLocals().any { it.name == name } ||
        initializer?.getDeclaredLocals()?.any { it.name == name } == true ||
        topLevel?.methods?.any { it.name == name } == true ||
        file.classes.any { it.name == name } ||
        file.importInfos.any { it.name == name }
}

private fun EtsMethodSignature.matchesConverter(converter: PrimitiveConverter): Boolean {
    val parameter = parameters.singleOrNull() ?: return false
    val ambient = enclosingClass == EtsClassSignature.UNKNOWN && name.isEmpty() && !parameter.isRest
    if (!ambient) return false

    val optionalAny = parameter.type == EtsAnyType && parameter.isOptional
    return when (converter) {
        PrimitiveConverter.STRING -> returnType == EtsStringType && optionalAny
        PrimitiveConverter.NUMBER -> returnType == EtsNumberType && optionalAny
        PrimitiveConverter.BIGINT -> {
            returnType == EtsBigIntType && !parameter.isOptional && parameter.type.isBigIntInput()
        }
    }
}

private fun EtsType.isBigIntInput(): Boolean {
    val union = this as? EtsUnionType ?: return false
    val types = union.types.toSet()
    val primitives = setOf(EtsBigIntType, EtsNumberType, EtsStringType)
    // The TypeScript checker can expand boolean into the two boolean literal types.
    val expanded = primitives + setOf(EtsBooleanLiteralType(value = true), EtsBooleanLiteralType(value = false))
    return types == primitives + EtsBooleanType || types == expanded
}
