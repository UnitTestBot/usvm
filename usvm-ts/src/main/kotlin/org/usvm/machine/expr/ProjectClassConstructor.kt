package org.usvm.machine.expr

import org.jacodb.ets.model.EtsAssignStmt
import org.jacodb.ets.model.EtsClass
import org.jacodb.ets.model.EtsClassCategory
import org.jacodb.ets.model.EtsClassSignature
import org.jacodb.ets.model.EtsClassType
import org.jacodb.ets.model.EtsReturnStmt
import org.jacodb.ets.model.EtsThis
import org.jacodb.ets.utils.CONSTRUCTOR_NAME
import org.jacodb.ets.utils.STATIC_INIT_METHOD_NAME
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.api.typeStreamOf
import org.usvm.isAllocatedConcreteHeapRef
import org.usvm.isFalse
import org.usvm.isTrue
import org.usvm.machine.TsContext
import org.usvm.machine.interpreter.TsStepScope
import org.usvm.machine.interpreter.isInitialized
import org.usvm.types.singleOrNull
import org.usvm.util.canonicalizeExecutableOverloads
import org.usvm.util.hasStringName

/** Named source classes have a constructor identity, even while a base initializer is running. */
internal fun TsContext.namedProjectClass(signature: EtsClassSignature): EtsClass? {
    if (signature.name.isEmpty() || signature.name.startsWith('%') || isSourceModelClass(signature)) return null

    return scene.projectClasses.singleOrNull { owner ->
        owner.signature == signature && owner.category == EtsClassCategory.CLASS && !owner.isDeclare
    }
}

internal fun TsContext.namedProjectConstructor(reference: UHeapRef): EtsClass? {
    val concrete = reference as? UConcreteHeapRef ?: return null
    val signature = classConstructorSignature(concrete) ?: return null
    return namedProjectClass(signature)
}

internal fun TsContext.allocatedNamedProjectClass(scope: TsStepScope, receiver: UHeapRef): EtsClass? {
    if (!isAllocatedConcreteHeapRef(receiver)) return null

    val type = scope.calcOnState { memory.typeStreamOf(receiver).singleOrNull() } as? EtsClassType ?: return null
    return namedProjectClass(type.signature)
}

internal fun TsContext.readProjectClassConstructorField(
    scope: TsStepScope,
    receiver: UHeapRef,
    name: String,
): UExpr<*>? = when (name) {
    CONSTRUCTOR_NAME -> readProjectConstructor(scope, receiver)
    "name" -> readProjectConstructorName(scope, receiver)
    else -> null
}

private fun TsContext.readProjectConstructor(scope: TsStepScope, receiver: UHeapRef): UExpr<*>? {
    val clazz = allocatedNamedProjectClass(scope, receiver) ?: return null
    val hasPrototypeWrite = scope.calcOnState { (receiver to PROTOTYPE_PROPERTY_NAME) in writtenConcreteFields }
    val wasWritten = scope.calcOnState { (receiver to CONSTRUCTOR_NAME) in writtenConcreteFields }
    val deleted = scope.calcOnState { memory.read(deletedFieldLValue(receiver, CONSTRUCTOR_NAME)) }
    val unsupportedLookup = when {
        hasPrototypeWrite -> "Project class constructor lookup after prototype mutation is unsupported"
        wasWritten && !deleted.isFalse && !deleted.isTrue -> {
            "Conditional deletion of a project class constructor property is unsupported"
        }
        else -> null
    }
    if (unsupportedLookup != null) throw UnsupportedOperationException(unsupportedLookup)
    if (wasWritten && deleted.isFalse) return null

    ensureOrdinaryProjectConstructor(scope, clazz)
    val constructors = clazz.methods.filter { !it.isStatic && it.hasStringName(CONSTRUCTOR_NAME) }
        .canonicalizeExecutableOverloads()
    val hasDeclaredOwnConstructor = clazz.fields.any {
        !it.isStatic && !it.isDeclare && it.hasStringName(CONSTRUCTOR_NAME)
    }
    if (constructors.size != 1 || hasDeclaredOwnConstructor) {
        throw UnsupportedOperationException("Project class constructor property may be shadowed: ${clazz.signature}")
    }

    return classConstructorRef(clazz.signature, scope)
}

private fun TsContext.readProjectConstructorName(scope: TsStepScope, receiver: UHeapRef): UExpr<*>? {
    val clazz = namedProjectConstructor(receiver) ?: return null
    ensureOrdinaryProjectConstructor(scope, clazz)
    if (clazz.declaresStaticName()) {
        throw UnsupportedOperationException(
            "Project class constructor name is shadowed by a static member: ${clazz.signature}",
        )
    }

    return mkStringConstant(clazz.name, scope)
}

private fun ensureOrdinaryProjectConstructor(scope: TsStepScope, clazz: EtsClass) {
    val hasDecorator = clazz.decorators.isNotEmpty() || clazz.methods.any { it.decorators.isNotEmpty() } ||
        clazz.fields.any { it.decorators.isNotEmpty() }
    if (hasDecorator) {
        throw UnsupportedOperationException("Project class constructor reflection with decorators is unsupported")
    }

    val initializer = clazz.methods.singleOrNull { it.name == STATIC_INIT_METHOD_NAME }
    val initializerCanHaveEffects = initializer?.cfg?.stmts.orEmpty().any { stmt ->
        stmt !is EtsReturnStmt && (stmt !is EtsAssignStmt || stmt.rhv !is EtsThis)
    }
    if (initializerCanHaveEffects && !scope.calcOnState { isInitialized(clazz) }) {
        throw UnsupportedOperationException("Project class constructor may be changed by pending static initialization")
    }
}

private fun EtsClass.declaresStaticName(): Boolean =
    fields.any { it.isStatic && !it.isDeclare && it.hasStringName("name") } ||
        methods.any { it.isStatic && !it.isDeclare && it.hasStringName("name") }

internal fun TsContext.ensureProjectConstructorPropertyUnmodified(receiver: UHeapRef, name: String) {
    if (name != "name" && name != "prototype") return
    val clazz = namedProjectConstructor(receiver) ?: return

    if (name == "prototype" || !clazz.declaresStaticName()) {
        throw UnsupportedOperationException("Mutating project class constructor property '$name' is unsupported")
    }
}
