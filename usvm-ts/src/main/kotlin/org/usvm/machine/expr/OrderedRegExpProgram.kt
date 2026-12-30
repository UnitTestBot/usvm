package org.usvm.machine.expr

/** Ordered branches retain ECMAScript leftmost-first and greedy matching priorities. */
internal data class OrderedRegExpProgram(
    val entry: Int,
    val instructions: List<RegExpInstruction>,
    val captureCount: Int,
) {
    fun inputBound(backingBound: Int): Int =
        minOf(backingBound, MAX_INPUT_LENGTH, MAX_POSITION_INSTRUCTIONS / instructions.size - 1)
}

private const val MAX_PATTERN_LENGTH = 256
private const val MAX_GROUP_NESTING = 16
private const val MAX_CAPTURE_COUNT = 12
private const val MAX_INPUT_LENGTH = 128
private const val MAX_POSITION_INSTRUCTIONS = 16_384

internal sealed interface RegExpInstruction {
    object Accept : RegExpInstruction
    data class Consume(val ranges: List<IntRange>, val next: Int) : RegExpInstruction
    data class Split(val preferred: Int, val alternative: Int) : RegExpInstruction
    data class Boundary(val start: Boolean, val next: Int) : RegExpInstruction
    data class Capture(val id: Int, val start: Boolean, val next: Int) : RegExpInstruction
}

internal fun compileOrderedRegExp(source: String): OrderedRegExpProgram? {
    if (source.length > MAX_PATTERN_LENGTH) return null

    val parser = OrderedRegExpParser(source)
    val result = parser.parse() ?: return null
    val program = RegExpProgramBuilder()
    val accept = program.emit(RegExpInstruction.Accept)
    val entry = program.compile(result, accept)
    return OrderedRegExpProgram(entry, program.instructions, captureCount = parser.captureCount)
}

private enum class Repeat { ONCE, PLUS, STAR, OPTIONAL }

private sealed interface RegExpFragment {
    val nullable: Boolean

    data class Sequence(val items: List<RegExpFragment>) : RegExpFragment {
        override val nullable: Boolean = items.all { it.nullable }
    }

    data class Choice(val alternatives: List<Sequence>) : RegExpFragment {
        override val nullable: Boolean = alternatives.any { it.nullable }
    }

    data class Atom(val ranges: List<IntRange>, val repeat: Repeat) : RegExpFragment {
        override val nullable: Boolean = repeat == Repeat.STAR || repeat == Repeat.OPTIONAL
    }

    data class Group(val body: Choice, val capture: Int?, val optional: Boolean) : RegExpFragment {
        override val nullable: Boolean = optional || body.nullable
    }

    data class Boundary(val start: Boolean) : RegExpFragment {
        override val nullable: Boolean = true
    }
}

private class RegExpProgramBuilder {
    private val code = mutableListOf<RegExpInstruction>()
    val instructions: List<RegExpInstruction> get() = code.toList()

    fun emit(instruction: RegExpInstruction): Int {
        val address = code.size
        code += instruction
        return address
    }

    fun compile(fragment: RegExpFragment, next: Int): Int = when (fragment) {
        is RegExpFragment.Sequence -> fragment.items.foldRight(next, ::compile)
        is RegExpFragment.Choice -> {
            val branches = fragment.alternatives.map { compile(it, next) }
            branches.dropLast(1).foldRight(branches.last()) { preferred, fallback ->
                emit(RegExpInstruction.Split(preferred, fallback))
            }
        }
        is RegExpFragment.Atom -> compileAtom(fragment, next)
        is RegExpFragment.Group -> compileGroup(fragment, next)
        is RegExpFragment.Boundary -> emit(RegExpInstruction.Boundary(start = fragment.start, next = next))
    }

    private fun compileAtom(fragment: RegExpFragment.Atom, next: Int): Int {
        if (fragment.repeat == Repeat.ONCE) return emit(RegExpInstruction.Consume(fragment.ranges, next))

        val atom = emit(RegExpInstruction.Consume(fragment.ranges, next))
        val first = emit(RegExpInstruction.Split(preferred = atom, alternative = next))
        if (fragment.repeat == Repeat.OPTIONAL) return first

        // The back edge is reached only after consuming a code unit. All zero-width edges go backward.
        code[atom] = RegExpInstruction.Consume(fragment.ranges, next = first)
        return if (fragment.repeat == Repeat.PLUS) atom else first
    }

    private fun compileGroup(group: RegExpFragment.Group, next: Int): Int {
        val capture = group.capture
        if (capture == null) {
            val body = compile(group.body, next)
            return if (group.optional) emit(RegExpInstruction.Split(preferred = body, alternative = next)) else body
        }

        val close = emit(RegExpInstruction.Capture(capture, start = false, next = next))
        val body = compile(group.body, close)
        val open = emit(RegExpInstruction.Capture(capture, start = true, next = body))
        return if (group.optional) emit(RegExpInstruction.Split(preferred = open, alternative = next)) else open
    }
}

private val lineTerminators = listOf('\n'.code..'\n'.code, '\r'.code..'\r'.code, '\u2028'.code..'\u2029'.code)
private val whiteSpace = listOf(
    '\t'.code..'\r'.code,
    ' '.code..' '.code,
    '\u00A0'.code..'\u00A0'.code,
    '\u1680'.code..'\u1680'.code,
    '\u2000'.code..'\u200A'.code,
    '\u2028'.code..'\u2029'.code,
    '\u202F'.code..'\u202F'.code,
    '\u205F'.code..'\u205F'.code,
    '\u3000'.code..'\u3000'.code,
    '\uFEFF'.code..'\uFEFF'.code,
)
private val digits = listOf('0'.code..'9'.code)
private val wordCharacters = digits + listOf('A'.code..'Z'.code, '_'.code..'_'.code, 'a'.code..'z'.code)

private fun complement(ranges: List<IntRange>): List<IntRange> {
    val result = mutableListOf<IntRange>()
    var low = 0
    for (range in ranges.sortedBy { it.first }) {
        if (low < range.first) result += low until range.first
        low = maxOf(low, range.last + 1)
    }
    if (low <= Char.MAX_VALUE.code) result += low..Char.MAX_VALUE.code
    return result
}

private class OrderedRegExpParser(private val source: String) {
    private var index = 0
    var captureCount = 0
        private set

    fun parse(): RegExpFragment.Choice? {
        val result = choice(depth = 0) ?: return null
        return result.takeIf { index == source.length }
    }

    private fun choice(depth: Int): RegExpFragment.Choice? {
        val choices = mutableListOf<RegExpFragment.Sequence>()
        do {
            val parts = mutableListOf<RegExpFragment>()
            while (index < source.length && source[index] !in ")|") {
                val part = fragment(depth) ?: return null
                parts += part
            }
            choices += RegExpFragment.Sequence(parts)
        } while (consume('|'))

        return RegExpFragment.Choice(choices)
    }

    private fun fragment(depth: Int): RegExpFragment? {
        val char = source[index]
        if (char == '(') return group(depth)
        if (char == '^' || char == '$') {
            index++
            return RegExpFragment.Boundary(start = char == '^')
        }

        val ranges = when (char) {
            '.' -> {
                index++
                complement(lineTerminators)
            }
            '[' -> characterClass()
            else -> character(inClass = false)
        } ?: return null

        val repeat = when {
            consume('+') -> Repeat.PLUS
            consume('*') -> Repeat.STAR
            consume('?') -> Repeat.OPTIONAL
            else -> Repeat.ONCE
        }
        return RegExpFragment.Atom(ranges, repeat)
    }

    private fun group(depth: Int): RegExpFragment.Group? {
        if (depth >= MAX_GROUP_NESTING) return null
        index++
        val capture = if (source.startsWith("?:", startIndex = index)) {
            index += 2
            null
        } else {
            if (source.getOrNull(index) == '?' || captureCount == MAX_CAPTURE_COUNT) return null
            captureCount++
        }
        val body = choice(depth + 1) ?: return null
        if (!consume(')')) return null
        val optional = consume('?')
        // RepeatMatcher skips zero-width repetitions at minimum zero. Leave nullable optional groups residual.
        if (optional && body.nullable) return null
        return RegExpFragment.Group(body, capture, optional)
    }

    private fun characterClass(): List<IntRange>? {
        index++
        val negated = consume('^')
        val ranges = mutableListOf<IntRange>()
        while (index < source.length && source[index] != ']') {
            val left = character(inClass = true) ?: return null
            val hasRange = source.getOrNull(index) == '-' && source.getOrNull(index + 1) != ']'
            if (!hasRange) {
                ranges += left
                continue
            }

            index++
            val right = character(inClass = true) ?: return null
            val from = left.singleOrNull() ?: return null
            val to = right.singleOrNull() ?: return null
            if (from.first != from.last || to.first != to.last || from.first > to.first) return null
            ranges += from.first..to.first
        }
        if (!consume(']')) return null
        return if (negated) complement(ranges) else ranges
    }

    private fun character(inClass: Boolean): List<IntRange>? {
        val value = source.getOrNull(index) ?: return null
        index++
        if (value != '\\') {
            if (!inClass && value in ".*+?()[]{}^$|") return null
            return listOf(value.code..value.code)
        }

        val escaped = source.getOrNull(index) ?: return null
        index++
        return when (escaped) {
            'd' -> digits
            'D' -> complement(digits)
            'w' -> wordCharacters
            'W' -> complement(wordCharacters)
            's' -> whiteSpace
            'S' -> complement(whiteSpace)
            'u' -> hexadecimal(digits = 4)
            'x' -> hexadecimal(digits = 2)
            'n' -> point('\n')
            'r' -> point('\r')
            't' -> point('\t')
            'f' -> point('\u000C')
            'v' -> point('\u000B')
            'b' -> if (inClass) point('\b') else null
            in "\\/.*+?()[]{}^$|-" -> point(escaped)
            else -> null
        }
    }

    private fun hexadecimal(digits: Int): List<IntRange>? {
        if (index + digits > source.length) return null
        val text = source.substring(index, index + digits)
        val isHexadecimal = text.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        if (!isHexadecimal) return null

        index += digits
        val code = text.toInt(radix = 16)
        return listOf(code..code)
    }

    private fun consume(expected: Char): Boolean {
        if (source.getOrNull(index) != expected) return false
        index++
        return true
    }

    private fun point(character: Char): List<IntRange> = listOf(character.code..character.code)
}
