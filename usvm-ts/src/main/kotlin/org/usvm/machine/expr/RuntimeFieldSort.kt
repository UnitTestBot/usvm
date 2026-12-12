package org.usvm.machine.expr

import org.jacodb.ets.model.EtsAssignStmt
import org.jacodb.ets.model.EtsClass
import org.jacodb.ets.model.EtsClassCategory
import org.jacodb.ets.model.EtsClassType
import org.jacodb.ets.model.EtsField
import org.jacodb.ets.model.EtsNumberConstant
import org.jacodb.ets.model.EtsStaticFieldRef
import org.jacodb.ets.utils.STATIC_INIT_METHOD_NAME
import org.usvm.UHeapRef
import org.usvm.USort
import org.usvm.api.typeStreamOf
import org.usvm.isAllocatedConcreteHeapRef
import org.usvm.machine.TsContext
import org.usvm.machine.interpreter.TsStepScope
import org.usvm.types.singleOrNull
import org.usvm.util.EtsHierarchy

internal fun TsContext.resolveAmbiguousFieldSort(
    scope: TsStepScope,
    instance: UHeapRef,
    fields: List<EtsField>,
    hierarchy: EtsHierarchy,
): USort {
    // The allocated class determines storage even when a union or any-typed local
    // (including a computed property access) leaves the frontend field ambiguous.
    if (!isAllocatedConcreteHeapRef(instance)) {
        return unresolvedSort
    }

    val runtimeType = scope.calcOnState { memory.typeStreamOf(instance).singleOrNull() }
    val runtimeClassType = runtimeType as? EtsClassType ?: return unresolvedSort
    val runtimeClass = scene.projectAndSdkClasses.singleOrNull { it.signature == runtimeClassType.signature }
        ?: return unresolvedSort

    val ancestors = hierarchy.getAncestors(runtimeClass)
    // Scene-wide resolution repeats a declaration for every class inheriting it.
    val runtimeFields = fields.filter { it.declaringClass in ancestors }.distinct()
    val runtimeField = runtimeFields.singleOrNull() ?: return unresolvedSort
    return declaredFieldSort(runtimeField, hierarchy)
}

// A field annotated with an enum is lowered to ClassType, even though a numeric enum
// member is a number. Keep ordinary class references and unproven initializers unchanged.
internal fun TsContext.declaredFieldSort(field: EtsField, hierarchy: EtsHierarchy): USort {
    val type = field.type
    if (field.isStatic || type !is EtsClassType) return typeToSort(type)

    val declaration = hierarchy.classesForType(type).singleOrNull { it.signature == type.signature }
    if (declaration?.category != EtsClassCategory.ENUM) return typeToSort(type)

    return if (declaration.hasNumericMembers()) fp64Sort else typeToSort(type)
}

private fun EtsClass.hasNumericMembers(): Boolean {
    val initializer = methods.singleOrNull { it.name == STATIC_INIT_METHOD_NAME } ?: return false
    val remaining = fields.mapTo(mutableSetOf()) { it.signature }
    if (remaining.isEmpty()) return false

    for (stmt in initializer.cfg.stmts) {
        if (stmt !is EtsAssignStmt) continue
        val target = stmt.lhv as? EtsStaticFieldRef ?: continue
        if (target.field.enclosingClass != signature) continue
        if (stmt.rhv !is EtsNumberConstant) return false

        remaining.remove(target.field)
    }

    return remaining.isEmpty()
}
