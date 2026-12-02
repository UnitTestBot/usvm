package org.usvm.machine.lifecycle

import org.jacodb.ets.model.EtsAssignStmt
import org.jacodb.ets.model.EtsEntity
import org.jacodb.ets.model.EtsInstanceFieldRef
import org.jacodb.ets.model.EtsLocal
import org.jacodb.ets.model.EtsMethod
import org.jacodb.ets.model.EtsParameterRef
import org.jacodb.ets.model.EtsStrictEqExpr
import org.jacodb.ets.model.EtsStringConstant
import org.jacodb.ets.model.EtsStringType
import org.jacodb.ets.utils.getOperands

/** A nearby comparison suggests a candidate string; the constructor still decides whether it accepts it. */
internal fun TsLifecycleInput.Constructed.withComparisonStringSeed(
    method: EtsMethod,
    parameterIndex: Int,
): TsLifecycleInput.Constructed? {
    val definitions = method.cfg.stmts.filterIsInstance<EtsAssignStmt>()
        .mapNotNull { assignment ->
            val local = assignment.lhv as? EtsLocal ?: return@mapNotNull null
            local.name to assignment.rhv
        }
        .groupBy(keySelector = { it.first }, valueTransform = { it.second })

    return method.cfg.stmts.asSequence()
        .flatMap { it.getOperands() }
        .filterIsInstance<EtsStrictEqExpr>()
        .firstNotNullOfOrNull { comparison ->
            val leftSeed = comparison.left as? EtsStringConstant
            val rightSeed = comparison.right as? EtsStringConstant
            val seed = leftSeed ?: rightSeed ?: return@firstNotNullOfOrNull null
            if (seed.value.length > MAX_SEED_LENGTH) return@firstNotNullOfOrNull null

            val otherOperand = if (leftSeed == null) comparison.left else comparison.right
            val refersToParameter = otherOperand.originatesAtParameter(parameterIndex, definitions, depth = 0)
            if (!refersToParameter) return@firstNotNullOfOrNull null
            withFirstBroadString(seed)
        }
}

private fun EtsEntity.originatesAtParameter(
    parameterIndex: Int,
    definitions: Map<String, List<EtsEntity>>,
    depth: Int,
): Boolean {
    if (depth >= MAX_OPERAND_DEPTH) return false

    return when (this) {
        is EtsParameterRef -> index == parameterIndex
        is EtsInstanceFieldRef -> instance.originatesAtParameter(parameterIndex, definitions, depth + 1)
        is EtsLocal -> {
            val definition = definitions[name]?.singleOrNull() ?: return false
            definition.originatesAtParameter(parameterIndex, definitions, depth + 1)
        }
        else -> false
    }
}

private fun TsLifecycleInput.Constructed.withFirstBroadString(
    seed: EtsStringConstant,
): TsLifecycleInput.Constructed? {
    for ((index, argument) in arguments.withIndex()) {
        val replacement = when (argument) {
            is TsLifecycleInput.Constructed -> argument.withFirstBroadString(seed)
            is TsLifecycleInput.Literal -> {
                val replaceable = argument.declaredType == EtsStringType && argument.value != seed
                if (replaceable) argument.copy(value = seed) else null
            }
            is TsLifecycleInput.Callback, is TsLifecycleInput.Structural, is TsLifecycleInput.SingletonArray -> null
        } ?: continue

        val updated = arguments.toMutableList()
        updated[index] = replacement
        return copy(arguments = updated)
    }
    return null
}

private const val MAX_SEED_LENGTH = 32
private const val MAX_OPERAND_DEPTH = 12
