package org.usvm.machine.lifecycle

import org.jacodb.ets.model.EtsAliasType
import org.jacodb.ets.model.EtsAnyType
import org.jacodb.ets.model.EtsArrayAccess
import org.jacodb.ets.model.EtsArrayType
import org.jacodb.ets.model.EtsAssignStmt
import org.jacodb.ets.model.EtsBinaryExpr
import org.jacodb.ets.model.EtsBooleanType
import org.jacodb.ets.model.EtsCallExpr
import org.jacodb.ets.model.EtsCastExpr
import org.jacodb.ets.model.EtsClassSignature
import org.jacodb.ets.model.EtsClassType
import org.jacodb.ets.model.EtsEntity
import org.jacodb.ets.model.EtsInstanceCallExpr
import org.jacodb.ets.model.EtsInstanceFieldRef
import org.jacodb.ets.model.EtsLocal
import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsNumberType
import org.jacodb.ets.model.EtsParameterRef
import org.jacodb.ets.model.EtsPropertyRef
import org.jacodb.ets.model.EtsPtrCallExpr
import org.jacodb.ets.model.EtsStrictEqExpr
import org.jacodb.ets.model.EtsStrictNotEqExpr
import org.jacodb.ets.model.EtsStringConstant
import org.jacodb.ets.model.EtsStringType
import org.jacodb.ets.model.EtsThis
import org.jacodb.ets.model.EtsToPropertyKeyExpr
import org.jacodb.ets.model.EtsTupleType
import org.jacodb.ets.model.EtsType
import org.jacodb.ets.model.EtsTypeOfExpr
import org.jacodb.ets.model.EtsUnclearRefType
import org.jacodb.ets.model.EtsUnknownType
import org.jacodb.ets.utils.callExpr
import org.jacodb.ets.utils.getOperands
import org.usvm.machine.expr.PROTOTYPE_PROPERTY_NAME

/** Single-definition locals let source-lowered operations retain evidence of their receiver and input. */
internal class TsLifecycleMethodEvidence(method: EtsMethod) {
    private val statements = method.cfg.stmts
    private val definitions = statements.filterIsInstance<EtsAssignStmt>()
        .mapNotNull { assignment ->
            val local = assignment.lhv as? EtsLocal ?: return@mapNotNull null
            local.name to assignment.rhv
        }
        .groupBy(keySelector = { it.first }, valueTransform = { it.second })
    private val operands
        get() = statements.asSequence().flatMap { it.getOperands() }
            .flatMap { it.andOperands(depth = 0) }

    data class ReceiverEffects(val reads: Set<String>, val writes: Set<String>)

    fun receiverEffects(sdkClasses: Set<EtsClassSignature>, projectClassNames: Set<String>): ReceiverEffects {
        val reads = statements.asSequence().flatMap { statement ->
            val target = (statement as? EtsAssignStmt)?.lhv
            statement.getOperands().asSequence().filter { it !== target }
        }
            .flatMap { it.andOperands(depth = 0) }
            .mapNotNull { it.receiverField(depth = 0) }
            .toSet()
        val writes = mutableSetOf<String>()
        for (statement in statements) {
            val assigned = (statement as? EtsAssignStmt)?.lhv
            val assignedField = assigned?.receiverField(depth = 0)
            if (assignedField != null) writes += assignedField

            val mutatedField = collectionMutationField(statement.callExpr, sdkClasses, projectClassNames)
            if (mutatedField != null) writes += mutatedField
        }
        return ReceiverEffects(reads, writes)
    }

    private fun collectionMutationField(
        call: EtsCallExpr?,
        sdkClasses: Set<EtsClassSignature>,
        projectClassNames: Set<String>,
    ): String? {
        val (receiver, name) = when (call) {
            is EtsInstanceCallExpr -> {
                if (call.wellKnownSymbol != null) return null
                call.instance to call.callee.name
            }
            is EtsPtrCallExpr -> {
                val receiver = call.receiver ?: return null
                val member = source(call.ptr).namedMember() ?: return null
                if (source(member.instance) != source(receiver)) return null
                receiver to member.name
            }
            else -> return null
        }

        val collection = source(receiver)
        val mutatesCollection = collection.type.isCollectionMutation(name, sdkClasses, projectClassNames)
        if (!mutatesCollection) return null

        return collection.receiverField(depth = 0)
    }

    fun structuralWitness(type: EtsType, parameterIndex: Int, fieldLimit: Int): TsLifecycleInput.Structural? {
        val broadInput = type.unaliased()
        if (broadInput != EtsUnknownType && broadInput != EtsAnyType) return null

        val typedReads = linkedMapOf<String, MutableSet<EtsType>>()
        val typeTests = linkedMapOf<String, MutableSet<EtsType>>()
        for (operand in operands) {
            val member = operand.namedMember()
            val primitive = operand.type.structuralPrimitive()
            if (member != null && primitive != null && member.isOnParameter(parameterIndex)) {
                typedReads.getOrPut(member.name, ::mutableSetOf).add(primitive)
            }

            val typeTest = operand.testedParameterField(parameterIndex)
            if (typeTest != null) {
                val (testedName, testedType) = typeTest
                typeTests.getOrPut(testedName, ::mutableSetOf).add(testedType)
            }
        }

        val fields = (typeTests + typedReads.filterKeys { it !in typeTests }).asSequence()
            .filter { (name, _) -> name != PROTOTYPE_PROPERTY_NAME }
            .mapNotNull { (name, types) -> types.singleOrNull()?.let { name to it } }
            .take(fieldLimit)
            .toMap()
        return if (fields.isEmpty()) null else TsLifecycleInput.Structural(fields)
    }

    private fun EtsEntity.testedParameterField(parameterIndex: Int): Pair<String, EtsType>? {
        val comparison = when (this) {
            is EtsStrictEqExpr, is EtsStrictNotEqExpr -> this as EtsBinaryExpr
            else -> return null
        }
        val left = source(comparison.left)
        val right = source(comparison.right)
        val typeOf = (left as? EtsTypeOfExpr) ?: (right as? EtsTypeOfExpr) ?: return null
        val compared = if (typeOf === left) right else left
        val tested = compared as? EtsStringConstant ?: return null
        val type = when (tested.value) {
            "number" -> EtsNumberType
            "string" -> EtsStringType
            "boolean" -> EtsBooleanType
            else -> return null
        }

        val member = source(typeOf.arg).namedMember() ?: return null
        if (!member.isOnParameter(parameterIndex)) return null

        return member.name to type
    }

    private data class NamedMember(val instance: EtsLocal, val name: String)

    private fun EtsEntity.namedMember(): NamedMember? = when (this) {
        is EtsInstanceFieldRef -> NamedMember(instance, field.name)
        is EtsPropertyRef -> {
            val key = source(key) as? EtsStringConstant
            key?.let { NamedMember(instance, it.value) }
        }
        else -> null
    }

    private fun NamedMember.isOnParameter(parameterIndex: Int): Boolean =
        (source(instance) as? EtsParameterRef)?.index == parameterIndex

    private fun EtsEntity.receiverField(depth: Int): String? {
        if (depth >= MAX_OPERAND_DEPTH) return null

        val member = namedMember()
        if (member != null) {
            val base = source(member.instance)
            return if (base is EtsThis) member.name else base.receiverField(depth + 1)
        }
        return if (this is EtsArrayAccess) source(array).receiverField(depth + 1) else null
    }

    private fun source(value: EtsEntity): EtsEntity {
        var current = value
        repeat(MAX_OPERAND_DEPTH) {
            current = when (val operand = current) {
                is EtsLocal -> definitions[operand.name]?.singleOrNull() ?: return operand
                is EtsCastExpr -> operand.arg
                is EtsToPropertyKeyExpr -> operand.arg
                else -> return operand
            }
        }
        return current
    }
}

private fun EtsEntity.andOperands(depth: Int): Sequence<EtsEntity> = sequence {
    yield(this@andOperands)
    if (depth < MAX_OPERAND_DEPTH) {
        for (operand in getOperands()) yieldAll(operand.andOperands(depth + 1))
    }
}

internal fun EtsType.unaliased(): EtsType {
    var type = this
    repeat(MAX_OPERAND_DEPTH) {
        val alias = type as? EtsAliasType ?: return type
        type = alias.originalType
    }
    return type
}

private fun EtsType.structuralPrimitive(): EtsType? = when (val primitive = unaliased()) {
    EtsNumberType, EtsStringType, EtsBooleanType -> primitive
    else -> null
}

private fun EtsType.isCollectionMutation(
    method: String,
    sdkClasses: Set<EtsClassSignature>,
    projectClassNames: Set<String>,
): Boolean {
    val name = when (val type = unaliased()) {
        is EtsArrayType, is EtsTupleType -> "Array"
        is EtsClassType -> {
            val signature = type.signature
            val ownerUnknown = signature.file == EtsClassSignature.UNKNOWN.file
            val implicitBuiltin = ownerUnknown && signature.name !in projectClassNames
            val builtin = signature in sdkClasses || implicitBuiltin
            if (!builtin) return false
            signature.name
        }
        is EtsUnclearRefType -> type.name.takeUnless { it in projectClassNames }
        else -> null
    }

    return when (name) {
        "Array" -> method in ARRAY_MUTATIONS
        "Map" -> method in MAP_MUTATIONS
        "Set" -> method in SET_MUTATIONS
        else -> false
    }
}

private val ARRAY_MUTATIONS = setOf(
    "copyWithin", "fill", "pop", "push", "reverse", "shift", "sort", "splice", "unshift",
)
private val MAP_MUTATIONS = setOf("set", "delete", "clear")
private val SET_MUTATIONS = setOf("add", "delete", "clear")
private const val MAX_OPERAND_DEPTH = 12
