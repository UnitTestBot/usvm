package org.usvm.machine.expr

import io.ksmt.utils.asExpr
import org.jacodb.ets.model.EtsClassSignature
import org.jacodb.ets.model.EtsFieldSignature
import org.jacodb.ets.model.EtsFileSignature
import org.jacodb.ets.model.EtsStaticCallExpr
import org.jacodb.ets.model.EtsValue
import org.usvm.UBoolExpr
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.isFalse
import org.usvm.isTrue
import org.usvm.machine.operator.TsBinaryOperator

// Generated only for a stable import-equals binding. The package path is relative to node_modules.
// The digest is for the raw bytes of the resolved CommonJS entry, not its package.json.
private val shallowEqualEntry = EtsClassSignature(
    name = "%commonjs",
    file = EtsFileSignature(
        projectName = "sha256:9b3e054c49fda8b75d8b79d6472c3116d3ac43347d6439ae07a9a4c105075f76",
        fileName = "shallowequal@1.1.0/index.js",
    ),
)

internal fun TsExprResolver.handleCommonJsCall(expr: EtsStaticCallExpr): UBoolExpr? {
    val callee = expr.callee
    val supported = callee.name == "%exports" && callee.enclosingClass == shallowEqualEntry
    if (!supported) {
        throw UnsupportedOperationException("Unmodeled CommonJS export: $callee")
    }
    if (expr.args.size != 2) {
        throw UnsupportedOperationException("shallowequal requires two records without a custom comparator")
    }

    val left = literalRecord(expr.args[0]) ?: return null
    val right = literalRecord(expr.args[1]) ?: return null
    if (left.instance == right.instance) return ctx.mkTrue()
    if (left.fields.keys != right.fields.keys) return ctx.mkFalse()

    var equal: UBoolExpr = ctx.mkTrue()
    for (key in left.fields.keys) {
        val a = readOwnValue(left, key) ?: return null
        val b = readOwnValue(right, key) ?: return null
        val same = with(TsBinaryOperator.StrictEq) { ctx.resolve(a, b, scope) } ?: return null
        val condition = same.asExpr(ctx.boolSort)
        equal = ctx.mkAnd(equal, condition)
        if (equal.isFalse) break
    }
    return equal
}

private class LiteralRecord(
    val instance: UHeapRef,
    val fields: Map<String, EtsFieldSignature>,
)

private fun TsExprResolver.literalRecord(argument: EtsValue): LiteralRecord? = with(ctx) {
    val value = resolve(argument) ?: return null
    if (value.sort != addressSort) unsupportedRecord()

    val reference = value.asExpr(addressSort)
    val raw = resolveHeapRef(scope, reference) ?: return null
    val instance = if (raw.isFakeObject()) {
        val referenceKind = raw.getFakeType(scope).refTypeExpr
        if (!referenceKind.isTrue) unsupportedRecord()
        val unboxed = raw.extractRef(scope)
        resolveHeapRef(scope, unboxed) ?: return null
    } else {
        raw
    }

    val type = objectLiteralClass(scope, instance, hierarchy) ?: unsupportedRecord()
    scope.ensureNoPrototypeMutation(instance, type)

    // Only accept complete, unambiguous sets of own data properties. A deleted key is not
    // equivalent to an own key whose value is undefined.
    val fields = type.fields.associate { it.name to it.signature }
    val written = scope.calcOnState {
        writtenConcreteFields.mapNotNullTo(mutableSetOf()) { (owner, name) ->
            name.takeIf { owner == instance }
        }
    }
    val complete = fields.size == type.fields.size && type.methods.isEmpty() && fields.keys == written
    if (!complete) unsupportedRecord()

    for (key in written) {
        val deletion = deletedFieldLValue(instance, key)
        val deleted = scope.calcOnState { memory.read(deletion) }
        if (!deleted.isFalse) unsupportedRecord()
    }

    LiteralRecord(instance, fields)
}

private fun TsExprResolver.readOwnValue(record: LiteralRecord, name: String): UExpr<*>? {
    val field = record.fields.getValue(name)
    return ctx.resolveField(
        scope = scope,
        instanceLocal = null,
        instance = record.instance,
        field = field,
        hierarchy = hierarchy,
    )
}

private fun unsupportedRecord(): Nothing =
    throw UnsupportedOperationException("shallowequal requires object literals with known own data properties")
