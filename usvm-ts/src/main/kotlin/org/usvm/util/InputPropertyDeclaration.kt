package org.usvm.util

import org.jacodb.ets.model.EtsAliasType
import org.jacodb.ets.model.EtsAnyType
import org.jacodb.ets.model.EtsArrayType
import org.jacodb.ets.model.EtsBigIntType
import org.jacodb.ets.model.EtsClass
import org.jacodb.ets.model.EtsClassCategory
import org.jacodb.ets.model.EtsClassType
import org.jacodb.ets.model.EtsClassValueType
import org.jacodb.ets.model.EtsField
import org.jacodb.ets.model.EtsFieldImpl
import org.jacodb.ets.model.EtsFileSignature
import org.jacodb.ets.model.EtsGenericType
import org.jacodb.ets.model.EtsIntersectionType
import org.jacodb.ets.model.EtsNeverType
import org.jacodb.ets.model.EtsPrimitiveType
import org.jacodb.ets.model.EtsSymbolType
import org.jacodb.ets.model.EtsTupleType
import org.jacodb.ets.model.EtsType
import org.jacodb.ets.model.EtsUnclearRefType
import org.jacodb.ets.model.EtsUnionType
import org.jacodb.ets.model.EtsUnknownType

/** Resolved own or inherited data-field metadata for a declared receiver type. */
data class InputPropertyDeclaration(val type: EtsType, val optional: Boolean)

/** Keep absent fields distinct from declarations that cannot be resolved consistently. */
sealed interface InputPropertyResolution {
    data class Declared(val property: InputPropertyDeclaration) : InputPropertyResolution

    /** No matching instance field exists for any resolved receiver candidate. */
    data object Absent : InputPropertyResolution

    /** The receiver or its candidate field declarations cannot be resolved consistently. */
    data object Unresolved : InputPropertyResolution
}

/** Resolve receiver-local metadata; independent declarations must agree on type and optionality. */
fun resolveInstanceProperty(
    type: EtsType?,
    name: String,
    hierarchy: EtsHierarchy,
): InputPropertyResolution {
    if (type !is EtsClassType && type !is EtsUnclearRefType) return InputPropertyResolution.Unresolved

    val declarations = hierarchy.classesForType(type).map { receiver ->
        val fieldOwners = hierarchy.getAncestors(receiver).filter { owner ->
            owner.fields.any { !it.isStatic && it.hasStringName(name) }
        }
        // A class field defines the value even when an implemented interface has a weaker contract.
        val classOwners = fieldOwners.filter { it.category != EtsClassCategory.INTERFACE }
        val owners = classOwners.ifEmpty { fieldOwners }

        // A redeclaration shadows the ancestor's type and optional flag.
        val nearestOwners = owners.filter { owner ->
            owners.none { descendant -> owner != descendant && owner in hierarchy.getAncestors(descendant) }
        }
        val nearestFields = nearestOwners.flatMap { owner ->
            owner.fields.filter { field -> !field.isStatic && field.hasStringName(name) }
        }
        val nearestDeclarations = nearestFields
            .map { field ->
                val fieldType = field.inheritedInputType(receiver, hierarchy)
                InputPropertyDeclaration(fieldType, optional = (field as? EtsFieldImpl)?.isOptional == true)
            }
            .distinct()
        when (nearestDeclarations.size) {
            0 -> InputPropertyResolution.Absent
            1 -> InputPropertyResolution.Declared(nearestDeclarations.single())
            else -> InputPropertyResolution.Unresolved
        }
    }
    // An unresolved receiver may denote several classes. Every candidate must agree on one outcome.
    return declarations.distinct().singleOrNull() ?: InputPropertyResolution.Unresolved
}

private fun EtsField.inheritedInputType(receiver: EtsClass, hierarchy: EtsHierarchy): EtsType {
    val generic = type as? EtsGenericType ?: return type
    val owner = declaringClass ?: return type
    if (receiver == owner) return type

    // Class declarations can fix parameters along an extends chain. Use-site annotations may be casts.
    var bindings = emptyMap<String, EtsType?>()
    var current = receiver
    val visited = mutableSetOf<EtsClass>()
    while (current != owner) {
        if (!visited.add(current)) return type

        val parentType = current.superClassType ?: return type
        val signature = parentType.signature
        if (signature != current.superClass || signature.file == EtsFileSignature.UNKNOWN) return type

        val parent = hierarchy.classesForType(parentType).singleOrNull() ?: return type
        if (parent.signature != signature) return type

        val parameters = parent.typeParameters.filterIsInstance<EtsGenericType>()
        val hasCompleteParameters = parameters.size == parent.typeParameters.size &&
            parameters.size == parentType.typeParameters.size
        if (!hasCompleteParameters) return type

        val arguments = parentType.typeParameters.map { it.resolveTypeArgument(bindings) }
        bindings = parameters.map { it.typeName }.zip(arguments).toMap()
        current = parent
    }

    return bindings[generic.typeName] ?: type
}

private fun EtsType.resolveTypeArgument(bindings: Map<String, EtsType?>): EtsType? = when (this) {
    is EtsGenericType -> bindings[typeName]
    is EtsAliasType -> originalType.resolveTypeArgument(bindings)?.let { copy(originalType = it) }
    is EtsArrayType -> elementType.resolveTypeArgument(bindings)?.let { copy(elementType = it) }
    is EtsClassType -> typeParameters.resolveTypeArguments(bindings)?.let { copy(typeParameters = it) }
    is EtsUnclearRefType -> typeParameters.resolveTypeArguments(bindings)?.let { copy(typeParameters = it) }
    is EtsTupleType -> types.resolveTypeArguments(bindings)?.let { copy(types = it) }
    is EtsUnionType -> types.resolveTypeArguments(bindings)?.let { copy(types = it) }
    is EtsIntersectionType -> types.resolveTypeArguments(bindings)?.let { copy(types = it) }
    EtsBigIntType, EtsSymbolType, EtsNeverType -> null
    is EtsPrimitiveType, EtsAnyType, EtsUnknownType, is EtsClassValueType -> this
    else -> null
}

private fun List<EtsType>.resolveTypeArguments(bindings: Map<String, EtsType?>): List<EtsType>? {
    val resolved = mapNotNull { it.resolveTypeArgument(bindings) }
    return resolved.takeIf { it.size == size }
}

fun declaredInstanceProperty(
    type: EtsType?,
    name: String,
    hierarchy: EtsHierarchy,
): InputPropertyDeclaration? = when (val resolution = resolveInstanceProperty(type, name, hierarchy)) {
    is InputPropertyResolution.Declared -> resolution.property
    InputPropertyResolution.Absent, InputPropertyResolution.Unresolved -> null
}
