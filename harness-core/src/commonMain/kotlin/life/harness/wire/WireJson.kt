package life.harness.wire

/**
 * Bounded JSON object profile shared with the C receiver. Field names are
 * unescaped ASCII identifiers. Per-kind schemas and permissions are separate.
 * Retain number lexemes to avoid rounding IDs or treating a decimal as an integer.
 */
internal class WireJson private constructor(private val input: String) {
    internal data class NumberToken(val text: String)

    companion object {
        private const val MAX_DEPTH = 12
        private const val MAX_KEYS_ON_PATH = 48
        private const val MAX_FIELD_BYTES = 96

        fun parse(input: String): Map<String, Any?> {
            require(input.length in 2..HarnessWire.MAX_BODY)
            val parser = WireJson(input)
            parser.space()
            val result = parser.readObject(1, 0)
            parser.space()
            require(parser.pos == input.length) { "Trailing data" }
            return result
        }
    }

    private var pos = 0
    private val current: Char get() = input.getOrNull(pos) ?: '\u0000'

    private fun take(c: Char): Boolean {
        if (current != c) return false
        pos++
        return true
    }

    private fun space() {
        while (current in " \t\r\n") pos++
    }

    private fun readObject(depth: Int, keys: Int): Map<String, Any?> {
        require(depth <= MAX_DEPTH && take('{'))
        val fields = mutableMapOf<String, Any?>()
        space()
        if (take('}')) return fields
        do {
            space()
            require(keys + fields.size < MAX_KEYS_ON_PATH && take('"'))
            val start = pos
            while (current in 'a'..'z' || current in 'A'..'Z' || current in '0'..'9' || current in "_.-") pos++
            require(pos - start in 1..MAX_FIELD_BYTES)
            val name = input.substring(start, pos)
            require(take('"') && name !in fields) { "Bad or duplicate field" }
            space()
            require(take(':'))
            fields[name] = value(depth, keys + fields.size + 1)
            space()
        } while (take(','))
        require(take('}'))
        return fields
    }

    private fun readArray(depth: Int, keys: Int): List<Any?> {
        require(depth <= MAX_DEPTH && take('['))
        val items = mutableListOf<Any?>()
        space()
        if (take(']')) return items
        do {
            items.add(value(depth, keys))
            space()
        } while (take(','))
        require(take(']'))
        return items
    }

    private fun value(depth: Int, keys: Int): Any? {
        space()
        return when (current) {
            '{' -> readObject(depth + 1, keys)
            '[' -> readArray(depth + 1, keys)
            '"' -> readString()
            'n' -> literal("null", null)
            't' -> literal("true", true)
            'f' -> literal("false", false)
            else -> number()
        }
    }

    private fun literal(text: String, value: Boolean?): Boolean? {
        require(input.startsWith(text, pos))
        pos += text.length
        return value
    }

    private fun number(): NumberToken {
        val start = pos
        take('-')
        if (!take('0')) digits()
        if (take('.')) digits()
        if (take('e') || take('E')) {
            if (!take('+')) take('-')
            digits()
        }
        return NumberToken(input.substring(start, pos))
    }

    private fun digits() {
        require(current in '0'..'9')
        while (current in '0'..'9') pos++
    }

    private fun readString(): String {
        require(take('"'))
        return buildString {
            while (!take('"')) {
                require(current >= ' ')
                append(if (take('\\')) escape() else input[pos++])
            }
        }
    }

    private fun StringBuilder.escape(): Char {
        require(pos < input.length)
        return when (val c = input[pos++]) {
            '"', '/', '\\' -> c
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'b' -> '\b'
            'f' -> '\u000c'
            'u' -> {
                val unit = hexUnit()
                require(!unit.isLowSurrogate() && unit != '\u0000')
                if (unit.isHighSurrogate()) {
                    require(take('\\') && take('u'))
                    append(unit)
                    hexUnit().also { require(it.isLowSurrogate()) }
                } else unit
            }
            else -> throw IllegalArgumentException("Unknown string escape")
        }
    }

    private fun hexUnit(): Char {
        var unit = 0
        repeat(4) {
            require(current in "0123456789abcdefABCDEF")
            unit = unit * 16 + input[pos++].digitToInt(16)
        }
        return unit.toChar()
    }
}
