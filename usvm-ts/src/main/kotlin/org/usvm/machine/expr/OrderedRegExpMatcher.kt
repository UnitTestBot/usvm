package org.usvm.machine.expr

import io.ksmt.sort.KBv16Sort
import org.usvm.UBoolExpr
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.isFalse
import org.usvm.isTrue
import org.usvm.machine.TsSizeSort
import org.usvm.machine.state.TsState
import org.usvm.util.mkStringBackingElementLValue
import org.usvm.util.stringCharacters
import org.usvm.util.stringLength

internal class OrderedRegExpMatcher(
    private val state: TsState,
    string: UHeapRef,
    private val bound: Int,
) {
    private val ctx = state.ctx
    private val length = state.stringLength(string)
    private val characters = state.stringCharacters(string)

    fun match(program: OrderedRegExpProgram): RegExpMatch = with(ctx) {
        val missing = RegExpMatch(falseExpr, mkBv(0), mkBv(0), emptyMap())
        var later = Array(program.instructions.size) { missing }
        var leftmost = missing
        // A consuming edge reads the next row. Every zero-width edge points to an earlier instruction.
        for (offset in bound downTo 0) {
            val position = mkBv(offset)
            val withinInput = mkBvSignedLessExpr(position, length)
            val unit = state.memory.read(mkStringBackingElementLValue(characters, position))
            val row = Array(program.instructions.size) { missing }
            for ((address, instruction) in program.instructions.withIndex()) {
                row[address] = matchInstruction(instruction, row, later, position, unit, withinInput)
            }

            val current = row[program.entry]
            val validStart = mkBvSignedLessOrEqualExpr(position, length)
            val candidate = current.copy(success = mkAnd(validStart, current.success), start = position)
            leftmost = prefer(candidate, leftmost)
            later = row
        }

        // String.match and RegExp.exec expose every capture index, including unchosen alternatives.
        val absent = RegExpCapture(present = falseExpr, start = mkBv(0), end = mkBv(0))
        leftmost.copy(captures = (0 until program.captureCount).associateWith { leftmost.captures[it] ?: absent })
    }

    private fun matchInstruction(
        instruction: RegExpInstruction,
        row: Array<RegExpMatch>,
        later: Array<RegExpMatch>,
        position: UExpr<TsSizeSort>,
        unit: UExpr<KBv16Sort>,
        withinInput: UBoolExpr,
    ): RegExpMatch = with(ctx) {
        when (instruction) {
            RegExpInstruction.Accept -> RegExpMatch(trueExpr, position, position, emptyMap())
            is RegExpInstruction.Consume -> {
                val continuation = later[instruction.next]
                val matches = characterMatches(instruction.ranges, unit)
                continuation.copy(success = mkAnd(withinInput, matches, continuation.success))
            }
            is RegExpInstruction.Split -> prefer(row[instruction.preferred], row[instruction.alternative])
            is RegExpInstruction.Boundary -> {
                val next = row[instruction.next]
                val boundary = if (instruction.start) mkBv(0) else length
                next.copy(success = mkAnd(mkEq(position, boundary), next.success))
            }
            is RegExpInstruction.Capture -> {
                val next = row[instruction.next]
                val capture = if (instruction.start) {
                    next.captures[instruction.id]?.copy(start = position)
                        ?: RegExpCapture(present = falseExpr, start = position, end = position)
                } else {
                    RegExpCapture(present = trueExpr, start = position, end = position)
                }
                next.copy(captures = next.captures + (instruction.id to capture))
            }
        }
    }

    private fun prefer(first: RegExpMatch, second: RegExpMatch): RegExpMatch = with(ctx) {
        val selected = first.success
        if (selected.isTrue) return first
        if (selected.isFalse) return second

        val absent = RegExpCapture(present = falseExpr, start = mkBv(0), end = mkBv(0))
        val captures = (first.captures.keys + second.captures.keys).associateWith { id ->
            val preferred = first.captures[id] ?: absent
            val alternative = second.captures[id] ?: absent
            RegExpCapture(
                present = mkIte(selected, preferred.present, alternative.present),
                start = mkIte(selected, preferred.start, alternative.start),
                end = mkIte(selected, preferred.end, alternative.end),
            )
        }
        RegExpMatch(
            success = mkOr(selected, second.success),
            start = mkIte(selected, first.start, second.start),
            end = mkIte(selected, first.end, second.end),
            captures = captures,
        )
    }

    private fun characterMatches(ranges: List<IntRange>, value: UExpr<KBv16Sort>): UBoolExpr = with(ctx) {
        val alternatives = ranges.map { range ->
            if (range.first == range.last) {
                mkEq(value, mkBv(range.first, bv16Sort))
            } else {
                val lowerBound = mkBv(range.first, bv16Sort)
                val upperBound = mkBv(range.last, bv16Sort)
                mkAnd(mkBvUnsignedGreaterOrEqualExpr(value, lowerBound), mkBvUnsignedLessOrEqualExpr(value, upperBound))
            }
        }
        mkOr(alternatives)
    }
}
