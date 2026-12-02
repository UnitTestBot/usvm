package org.usvm.machine.lifecycle

import org.jacodb.ets.model.EtsAliasType
import org.jacodb.ets.model.EtsArrayType
import org.jacodb.ets.model.EtsBooleanConstant
import org.jacodb.ets.model.EtsBooleanLiteralType
import org.jacodb.ets.model.EtsBooleanType
import org.jacodb.ets.model.EtsClass
import org.jacodb.ets.model.EtsClassCategory
import org.jacodb.ets.model.EtsClassSignature
import org.jacodb.ets.model.EtsClassType
import org.jacodb.ets.model.EtsClassValueRef
import org.jacodb.ets.model.EtsClassValueType
import org.jacodb.ets.model.EtsConstant
import org.jacodb.ets.model.EtsFunctionType
import org.jacodb.ets.model.EtsImmediate
import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsMethodParameter
import org.jacodb.ets.model.EtsNeverType
import org.jacodb.ets.model.EtsNullConstant
import org.jacodb.ets.model.EtsNullType
import org.jacodb.ets.model.EtsNumberConstant
import org.jacodb.ets.model.EtsNumberLiteralType
import org.jacodb.ets.model.EtsNumberType
import org.jacodb.ets.model.EtsParameterRef
import org.jacodb.ets.model.EtsRawStmt
import org.jacodb.ets.model.EtsScene
import org.jacodb.ets.model.EtsStringConstant
import org.jacodb.ets.model.EtsStringLiteralType
import org.jacodb.ets.model.EtsStringType
import org.jacodb.ets.model.EtsTupleType
import org.jacodb.ets.model.EtsType
import org.jacodb.ets.model.EtsUndefinedConstant
import org.jacodb.ets.model.EtsUndefinedType
import org.jacodb.ets.model.EtsUnionType
import org.jacodb.ets.model.EtsValue
import org.jacodb.ets.model.EtsVoidType
import org.jacodb.ets.utils.CONSTRUCTOR_NAME
import org.usvm.machine.types.requiresConstructorWitness

internal sealed interface TsLifecycleInput {
    data class Literal(val value: EtsImmediate, val declaredType: EtsType = value.type) : TsLifecycleInput
    data class Constructed(
        val type: EtsClassType,
        val constructor: EtsMethod,
        val arguments: List<TsLifecycleInput>,
    ) : TsLifecycleInput

    data class Callback(val functionType: EtsFunctionType, val returnOperand: EtsValue?) : TsLifecycleInput

    data class Structural(val fields: Map<String, EtsType>) : TsLifecycleInput

    data class SingletonArray(val type: EtsArrayType, val element: TsLifecycleInput?) : TsLifecycleInput
}

/** Plans one source-level construction candidate. A constructor still runs its own validation at execution time. */
internal class TsLifecycleInputPlanner(scene: EtsScene) {
    private val classes = scene.projectClasses.groupBy { it.signature }

    fun plan(type: EtsType): TsLifecycleInput? = Search().plan(type, depth = 0, constructing = emptySet())

    fun singletonArray(type: EtsType): TsLifecycleInput.SingletonArray? {
        val array = type.unaliased() as? EtsArrayType ?: return null
        val elementType = array.elementType.unaliased()
        val supportedElement = elementType != EtsNeverType && elementType !is EtsArrayType
        if (array.dimensions != 1 || !supportedElement) return null

        val needsWitness = elementType is EtsFunctionType || elementType.requiresConstructorWitness()
        val element = if (needsWitness) plan(elementType) ?: return null else null
        return TsLifecycleInput.SingletonArray(array, element)
    }

    fun comparisonAlternative(
        input: TsLifecycleInput.Constructed,
        method: EtsMethod,
        parameterIndex: Int,
    ): TsLifecycleInput.Constructed? = input.withComparisonStringSeed(method, parameterIndex)

    fun booleanAlternative(input: TsLifecycleInput.Callback): TsLifecycleInput.Callback? {
        if (input.returnOperand != EtsBooleanConstant.FALSE) return null

        val trueResult = Search().constantReturn(input.functionType.signature.returnType, depth = 0) { type ->
            when (type) {
                EtsBooleanType -> EtsBooleanConstant.TRUE
                is EtsBooleanLiteralType -> EtsBooleanConstant.TRUE.takeIf { type.value }
                else -> null
            }
        } ?: return null
        return input.copy(returnOperand = trueResult)
    }

    private inner class Search {
        private var remainingVisits = MAX_TYPE_VISITS

        fun plan(type: EtsType, depth: Int, constructing: Set<EtsClassSignature>): TsLifecycleInput? {
            if (!consumeTypeVisit(depth)) return null

            val literal = primitiveLiteral(type)
            if (literal != null) return TsLifecycleInput.Literal(literal, declaredType = type)

            return when (type) {
                is EtsAliasType -> plan(type.originalType, depth + 1, constructing)
                is EtsUnionType -> {
                    val concrete = type.types.asSequence().filter { it != EtsNullType && it != EtsUndefinedType }
                    val nullish = type.types.asSequence().filter { it == EtsNullType || it == EtsUndefinedType }
                    (concrete + nullish).firstNotNullOfOrNull { plan(it, depth + 1, constructing) }
                }
                is EtsClassType -> construct(type, depth, constructing)
                is EtsClassValueType -> classValue(type)
                is EtsFunctionType -> callback(type, depth)
                else -> null
            }
        }

        private fun construct(
            type: EtsClassType,
            depth: Int,
            constructing: Set<EtsClassSignature>,
        ): TsLifecycleInput.Constructed? {
            if (type.signature in constructing) return null

            val clazz = sourceClass(type.signature) ?: return null
            val constructor = publicConstructor(clazz) ?: return null
            val hasMatchingArity = clazz.typeParameters.size == type.typeParameters.size
            if (!hasMatchingArity || constructor.typeParameters.isNotEmpty()) return null

            val candidates = constructorArgumentTypes(constructor.parameters)
                .filter { it.size <= MAX_CONSTRUCTOR_ARGUMENTS }
                .take(MAX_REST_TUPLE_VARIANTS)
            val active = constructing + type.signature
            for (types in candidates) {
                val arguments = planArguments(types, depth + 1, active) ?: continue
                return TsLifecycleInput.Constructed(type, constructor, arguments)
            }
            return null
        }

        private fun planArguments(
            types: List<EtsType>,
            depth: Int,
            constructing: Set<EtsClassSignature>,
        ): List<TsLifecycleInput>? {
            val result = mutableListOf<TsLifecycleInput>()
            for (type in types) {
                val argument = plan(type, depth, constructing) ?: return null
                result += argument
            }
            return result
        }

        private fun callback(type: EtsFunctionType, depth: Int): TsLifecycleInput.Callback? {
            val parameters = type.signature.parameters
            val explicitReceiver = parameters.any { it.name == "this" }
            if (explicitReceiver) return null

            val returnType = type.signature.returnType
            if (returnType == EtsVoidType || returnType == EtsUndefinedType) {
                return TsLifecycleInput.Callback(type, returnOperand = null)
            }

            val requiredMatchingParameter = parameters.firstOrNull {
                !it.isOptional && !it.isRest && it.type == returnType
            }
            val returnOperand = when {
                requiredMatchingParameter != null -> EtsParameterRef(
                    index = requiredMatchingParameter.index,
                    type = returnType,
                )
                returnType is EtsUnionType || returnType is EtsAliasType -> constantReturn(returnType, depth + 1)
                else -> primitiveLiteral(returnType)
            } ?: return null
            return TsLifecycleInput.Callback(type, returnOperand)
        }

        fun constantReturn(
            type: EtsType,
            depth: Int,
            literal: (EtsType) -> EtsConstant? = ::primitiveLiteral,
        ): EtsConstant? {
            if (!consumeTypeVisit(depth)) return null

            if (type is EtsAliasType) return constantReturn(type.originalType, depth + 1, literal)
            if (type !is EtsUnionType) return literal(type)

            var nullishFallback: EtsConstant? = null
            for (member in type.types) {
                if (remainingVisits == 0) break

                val candidate = constantReturn(member, depth + 1, literal) ?: continue
                val isNullish = candidate == EtsNullConstant || candidate == EtsUndefinedConstant
                if (!isNullish) return candidate
                if (nullishFallback == null) nullishFallback = candidate
            }
            return nullishFallback
        }

        private fun consumeTypeVisit(depth: Int): Boolean {
            if (depth >= MAX_TYPE_DEPTH || remainingVisits == 0) return false

            remainingVisits--
            return true
        }
    }

    private fun classValue(type: EtsClassValueType): TsLifecycleInput? {
        val clazz = sourceClass(type.signature) ?: return null
        publicConstructor(clazz) ?: return null
        return TsLifecycleInput.Literal(EtsClassValueRef(type.signature))
    }

    private fun sourceClass(signature: EtsClassSignature): EtsClass? =
        classes[signature]?.singleOrNull()?.takeIf { it.category == EtsClassCategory.CLASS }

    private fun publicConstructor(clazz: EtsClass): EtsMethod? {
        if (clazz.isAbstract || clazz.isDeclare) return null

        val declarations = clazz.methods.filter { it.name == CONSTRUCTOR_NAME }
        // Bodyless overload declarations need their own admissible-signature selection.
        val constructor = declarations.singleOrNull() ?: return null
        if (constructor.isPrivate || constructor.isProtected) return null

        val statements = constructor.cfg.stmts
        val hasExecutableBody = statements.isNotEmpty() && statements.none { it is EtsRawStmt }
        return constructor.takeIf { hasExecutableBody }
    }

    private fun constructorArgumentTypes(parameters: List<EtsMethodParameter>): Sequence<List<EtsType>> {
        val rest = parameters.lastOrNull()?.takeIf { it.isRest }
        if (rest == null) {
            val required = parameters.dropLastWhile { it.isOptional }
            return sequenceOf(required.map { it.type })
        }

        val fixed = parameters.dropLast(1)
        return restArgumentTypes(rest.type).map { restTypes ->
            val prefix = if (restTypes.isEmpty()) fixed.dropLastWhile { it.isOptional } else fixed
            prefix.map { it.type } + restTypes
        }
    }

    private fun restArgumentTypes(type: EtsType): Sequence<List<EtsType>> = when (type) {
        is EtsArrayType -> sequenceOf(emptyList())
        is EtsTupleType -> sequenceOf(type.types)
        is EtsUnionType -> type.types.asSequence().filterIsInstance<EtsTupleType>().map { it.types }
        else -> emptySequence()
    }

    private fun primitiveLiteral(type: EtsType): EtsConstant? = when (type) {
        EtsBooleanType -> EtsBooleanConstant.FALSE
        EtsNumberType -> EtsNumberConstant(value = 1.0)
        EtsStringType -> EtsStringConstant(value = "x")
        EtsNullType -> EtsNullConstant
        EtsUndefinedType -> EtsUndefinedConstant
        is EtsBooleanLiteralType -> EtsBooleanConstant(type.value)
        is EtsNumberLiteralType -> EtsNumberConstant(type.value)
        is EtsStringLiteralType -> EtsStringConstant(type.value)
        else -> null
    }

    private companion object {
        const val MAX_TYPE_DEPTH = 6
        const val MAX_TYPE_VISITS = 48
        const val MAX_CONSTRUCTOR_ARGUMENTS = 4
        const val MAX_REST_TUPLE_VARIANTS = 4
    }
}
