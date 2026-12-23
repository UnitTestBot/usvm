package org.usvm.machine.expr

import org.jacodb.ets.model.EtsAssignStmt
import org.jacodb.ets.model.EtsEntity
import org.jacodb.ets.model.EtsFunctionType
import org.jacodb.ets.model.EtsInstanceFieldRef
import org.jacodb.ets.model.EtsLocal
import org.jacodb.ets.model.EtsStmt
import org.jacodb.ets.utils.AbstractHandler
import org.usvm.UConcreteHeapRef
import org.usvm.UHeapRef
import org.usvm.machine.state.lastStmt

/** Capture a native method without making the mutable prototype available to user code. */
internal fun TsExprResolver.readObjectPrototypeMember(
    receiver: UHeapRef,
    fieldName: String,
): UConcreteHeapRef? {
    if (receiver !is UConcreteHeapRef) return null

    if (fieldName == "hasOwnProperty" && receiver == ctx.objectPrototypeRef) {
        val owner = ctx.scene.sdkClasses.single { it.name == "Object" }
        val method = owner.methods.singleOrNull { it.name == fieldName }
            ?: throw UnsupportedOperationException("Object.prototype.hasOwnProperty declaration is unavailable")
        return scope.calcOnState { getMethodRef(method) }
    }

    if (fieldName != "prototype") return null

    val signature = ctx.classConstructorSignature(receiver) ?: return null
    val nativeObject = ctx.scene.sdkClasses.singleOrNull { it.name == "Object" } ?: return null
    if (signature != nativeObject.signature) return null
    if (!isPrototypeMethodRead()) return null

    return ctx.objectPrototypeRef
}

private fun TsExprResolver.isPrototypeMethodRead(): Boolean {
    val assignment = scope.calcOnState { lastStmt } as? EtsAssignStmt ?: return false
    val target = assignment.lhv as? EtsLocal ?: return false
    if (!target.name.startsWith("%")) return false

    val statements = scope.calcOnState { lastEnteredMethod.cfg.stmts }
    val index = statements.indexOfFirst { it === assignment }
    if (index < 0) return false

    val next = statements.getOrNull(index + 1) as? EtsAssignStmt ?: return false
    val read = next.rhv as? EtsInstanceFieldRef ?: return false
    val capturesMethod = read.instance == target && read.field.name == "hasOwnProperty" &&
        read.field.type is EtsFunctionType
    if (!capturesMethod) return false

    // Only the initial assignment and the method lookup may refer to this temporary.
    val references = object : AbstractHandler() {
        var count = 0

        override fun handle(stmt: EtsStmt) = Unit

        override fun handle(value: EtsEntity) {
            if (value == target) count++
        }
    }
    statements.forEach { it.accept(references) }
    return references.count == 2
}
