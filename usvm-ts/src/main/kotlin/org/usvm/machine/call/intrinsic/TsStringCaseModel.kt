package org.usvm.machine.call.intrinsic

import io.ksmt.expr.KBitVec16Value
import io.ksmt.expr.KBitVec32Value
import io.ksmt.sort.KBv16Sort
import io.ksmt.utils.asExpr
import org.jacodb.ets.model.EtsStringType
import org.usvm.UBoolExpr
import org.usvm.UExpr
import org.usvm.api.evalTypeEquals
import org.usvm.isFalse
import org.usvm.isTrue
import org.usvm.machine.TsContext
import org.usvm.machine.call.TsUnknownCall
import org.usvm.machine.call.TsUnknownCallFailureReason
import org.usvm.machine.call.TsUnknownCallModel
import org.usvm.machine.call.TsUnknownCallModelCompletion
import org.usvm.machine.call.TsUnknownCallModelExecution
import org.usvm.machine.call.TsUnknownCallModelSuccessor
import org.usvm.machine.call.TsUnknownCallTarget
import org.usvm.machine.state.TsState
import org.usvm.util.allocateBoundedString
import org.usvm.util.mkStringBackingElementLValue
import org.usvm.util.stringCharacters
import org.usvm.util.stringLength

/** Length-preserving default Unicode case mappings for bounded Latin-1 primitive strings. */
internal enum class TsStringCaseModel(private val member: String) : TsUnknownCallModel {
    UPPER("toUpperCase"),
    LOWER("toLowerCase"),
    ;

    override val id = "ts.string.$member"
    override val target = TsUnknownCallTarget(
        methodName = member,
        enclosingClassName = "String",
        failureReason = TsUnknownCallFailureReason.PARTIAL_APPROXIMATION,
    )

    override fun apply(state: TsState, call: TsUnknownCall): TsUnknownCallModelExecution? = with(state.ctx) {
        val value = call.receiver?.resolved ?: return null
        if (value.sort != addressSort) return null
        val receiver = value.asExpr(addressSort)
        val bound = state.boundedStringBackingRefs[receiver] ?: return null
        if (receiver.hasFakeValueBranch()) return null

        val length = state.stringLength(receiver)
        val capacity = minOf(bound, MAX_CODE_UNITS)
        val lengthFits = mkBvUnsignedLessOrEqualExpr(length, mkBv(capacity))
        if (lengthFits.isFalse) return null

        val backing = state.stringCharacters(receiver)
        val units = List(capacity) { index ->
            state.memory.read(mkStringBackingElementLValue(ref = backing, index = mkBv(index)))
        }
        val admissibleUnits = units.mapIndexed { index, unit ->
            val beyondLength = mkBvUnsignedGreaterOrEqualExpr(mkBv(index), length)
            val inLatin1 = mkBvUnsignedLessOrEqualExpr(unit, mkBv(MAX_LATIN1_CODE_UNIT, bv16Sort))
            val supported = if (this@TsStringCaseModel == UPPER) {
                // Uppercasing sharp s produces two code units.
                mkAnd(inLatin1, mkNot(mkEq(unit, mkBv('ß'.code, bv16Sort))))
            } else {
                inLatin1
            }
            mkOr(beyondLength, supported)
        }
        val primitive = state.memory.types.evalTypeEquals(receiver, EtsStringType)
        val guard = mkAnd(primitive, lengthFits, mkAnd(admissibleUnits))
        if (guard.isFalse) return null

        val mapped = units.map { unit -> mapUnit(state.ctx, unit) }
        val concreteLength = (length as? KBitVec32Value)?.intValue
        val literal = concreteLength?.let { size -> readConstant(mapped.take(size)) }
        val successor = TsUnknownCallModelSuccessor(
            guard = guard,
            completion = TsUnknownCallModelCompletion.Normal {
                when {
                    mapped == units -> receiver
                    literal != null -> mkInitializedStringConstant(literal)
                    else -> allocateBoundedString(length = length, codeUnits = mapped)
                }
            },
        )
        TsUnknownCallModelExecution(
            successors = listOf(successor),
            residualGuard = if (guard.isTrue) null else mkNot(guard),
        )
    }

    private fun mapUnit(ctx: TsContext, unit: UExpr<KBv16Sort>): UExpr<KBv16Sort> = with(ctx) {
        fun inRange(first: Char, last: Char): UBoolExpr {
            val lower = mkBv(first.code, bv16Sort)
            val upper = mkBv(last.code, bv16Sort)
            return mkAnd(mkBvUnsignedGreaterOrEqualExpr(unit, lower), mkBvUnsignedLessOrEqualExpr(unit, upper))
        }

        val caseOffset = mkBv('a'.code - 'A'.code, bv16Sort)
        when (this@TsStringCaseModel) {
            LOWER -> {
                val hasOffset = mkOr(inRange('A', 'Z'), inRange('À', 'Ö'), inRange('Ø', 'Þ'))
                mkIte(hasOffset, mkBvAddExpr(unit, caseOffset), unit)
            }
            UPPER -> {
                val hasOffset = mkOr(inRange('a', 'z'), inRange('à', 'ö'), inRange('ø', 'þ'))
                val ordinary = mkIte(hasOffset, mkBvSubExpr(unit, caseOffset), unit)
                val isYDiaeresis = mkEq(unit, mkBv('ÿ'.code, bv16Sort))
                val yDiaeresis = mkIte(isYDiaeresis, mkBv('Ÿ'.code, bv16Sort), ordinary)
                val isMicroSign = mkEq(unit, mkBv('µ'.code, bv16Sort))
                mkIte(isMicroSign, mkBv('Μ'.code, bv16Sort), yDiaeresis)
            }
        }
    }

    private fun readConstant(units: List<UExpr<KBv16Sort>>): String? = buildString {
        for (unit in units) {
            val concrete = unit as? KBitVec16Value ?: return null
            append(concrete.shortValue.toUShort().toInt().toChar())
        }
    }

    companion object {
        private const val MAX_CODE_UNITS = 16
        private const val MAX_LATIN1_CODE_UNIT = 0xff
    }
}
