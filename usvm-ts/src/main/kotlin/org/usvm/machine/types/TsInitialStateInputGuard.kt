package org.usvm.machine.types

import org.jacodb.ets.model.EtsAliasType
import org.jacodb.ets.model.EtsArrayType
import org.jacodb.ets.model.EtsBigIntType
import org.jacodb.ets.model.EtsFunctionType
import org.jacodb.ets.model.EtsGenericType
import org.jacodb.ets.model.EtsIntersectionType
import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsTupleType
import org.jacodb.ets.model.EtsType
import org.jacodb.ets.model.EtsUnionType
import org.usvm.util.humanReadableSignature

/** Bounds only input types whose initial-state construction has no implemented domain. */
internal class TsInitialStateInputGuard(private val boundedBigIntInputs: Boolean) {
    fun unsupportedReason(method: EtsMethod): String? {
        val genericParameters = method.typeParameters.filterIsInstance<EtsGenericType>().associateBy { it.typeName }
        for (parameter in method.parameters) {
            if (boundedBigIntInputs && parameter.type == EtsBigIntType) continue

            val inputType = parameter.type.initialInputType(genericParameters)
            val domain = inputType.unsupportedInitialDomain() ?: continue

            return "$domain input parameter '${parameter.name}' in ${method.humanReadableSignature} is not modeled"
        }

        return null
    }
}

private fun EtsType.unsupportedInitialDomain(): String? = when (this) {
    is EtsFunctionType -> "Callable"
    EtsBigIntType -> "BigInt"
    is EtsAliasType -> originalType.unsupportedInitialDomain()
    is EtsArrayType, is EtsTupleType, is EtsUnionType -> if (containsBigInt()) "BigInt aggregate" else null
    // Intersections use each member's sort.
    is EtsIntersectionType -> types.firstNotNullOfOrNull { it.unsupportedInitialDomain() }
    else -> null
}

internal fun EtsType.containsBigInt(): Boolean = when (this) {
    EtsBigIntType -> true
    is EtsAliasType -> originalType.containsBigInt()
    is EtsArrayType -> elementType.containsBigInt()
    is EtsTupleType -> types.any { it.containsBigInt() }
    is EtsUnionType -> types.any { it.containsBigInt() }
    is EtsIntersectionType -> types.any { it.containsBigInt() }
    else -> false
}
