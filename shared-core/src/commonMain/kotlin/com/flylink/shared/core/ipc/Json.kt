package com.flylink.shared.core.ipc

/**
 * Minimal, bounded JSON codec for the engine IPC envelope.
 *
 * The IPC contract (04-ipc-contracts.md) is a flat envelope with a small
 * payload object; pulling a serialization framework into Shared Core for
 * that is unnecessary weight and a version-coupling risk across hosts.
 * This codec supports exactly JSON objects / arrays / strings / numbers /
 * booleans / null, rejects trailing garbage, caps nesting depth, and is
 * covered by round-trip and malformed-input tests. Values map to
 * Map<String, Any?> / List<Any?> / String / Long / Double / Boolean / null.
 */
object Json {
    private const val MAX_DEPTH = 32

    fun encode(value: Any?): String {
        val sb = StringBuilder()
        write(sb, value, 0)
        return sb.toString()
    }

    private fun write(sb: StringBuilder, value: Any?, depth: Int) {
        require(depth <= MAX_DEPTH) { "json nesting too deep" }
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(value.toString())
            is Int, is Long -> sb.append(value.toString())
            is Double -> {
                require(value.isFinite()) { "non-finite number" }
                sb.append(value.toString())
            }
            is String -> writeString(sb, value)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    require(k is String) { "json object key must be string" }
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k)
                    sb.append(':')
                    write(sb, v, depth + 1)
                }
                sb.append('}')
            }
            is List<*> -> {
                sb.append('[')
                value.forEachIndexed { i, v ->
                    if (i > 0) sb.append(',')
                    write(sb, v, depth + 1)
                }
                sb.append(']')
            }
            else -> throw IllegalArgumentException("unsupported json value: ${value::class}")
        }
    }

    private fun writeString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '' -> sb.append("\\f")
                else -> if (c.code < 0x20) {
                    sb.append("\\u")
                    sb.append(c.code.toString(16).padStart(4, '0'))
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
    }

    /** Parses [text] or throws [IllegalArgumentException] on malformed input. */
    fun parse(text: String): Any? {
        val p = Parser(text)
        p.skipWs()
        val v = p.value(0)
        p.skipWs()
        require(p.atEnd()) { "trailing characters after json value" }
        return v
    }

    private class Parser(private val s: String) {
        private var i = 0

        fun atEnd(): Boolean = i >= s.length

        fun skipWs() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\n' || s[i] == '\r' || s[i] == '\t')) i++
        }

        private fun fail(msg: String): Nothing =
            throw IllegalArgumentException("$msg at offset $i")

        fun value(depth: Int): Any? {
            if (depth > MAX_DEPTH) fail("nesting too deep")
            if (atEnd()) fail("unexpected end")
            return when (s[i]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> number()
            }
        }

        private fun literal(word: String, v: Any?): Any? {
            if (!s.startsWith(word, i)) fail("bad literal")
            i += word.length
            return v
        }

        private fun obj(depth: Int): Map<String, Any?> {
            i++ // {
            val out = LinkedHashMap<String, Any?>()
            skipWs()
            if (!atEnd() && s[i] == '}') { i++; return out }
            while (true) {
                skipWs()
                if (atEnd() || s[i] != '"') fail("object key must be string")
                val key = string()
                skipWs()
                if (atEnd() || s[i] != ':') fail("expected ':'")
                i++
                skipWs()
                out[key] = value(depth + 1)
                skipWs()
                if (atEnd()) fail("unterminated object")
                when (s[i]) {
                    ',' -> i++
                    '}' -> { i++; return out }
                    else -> fail("expected ',' or '}'")
                }
            }
        }

        private fun arr(depth: Int): List<Any?> {
            i++ // [
            val out = ArrayList<Any?>()
            skipWs()
            if (!atEnd() && s[i] == ']') { i++; return out }
            while (true) {
                skipWs()
                out.add(value(depth + 1))
                skipWs()
                if (atEnd()) fail("unterminated array")
                when (s[i]) {
                    ',' -> i++
                    ']' -> { i++; return out }
                    else -> fail("expected ',' or ']'")
                }
            }
        }

        private fun string(): String {
            i++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (atEnd()) fail("unterminated string")
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (atEnd()) fail("unterminated escape")
                        when (val e = s[i++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('')
                            'u' -> {
                                if (i + 4 > s.length) fail("bad unicode escape")
                                val hex = s.substring(i, i + 4)
                                val code = hex.toIntOrNull(16) ?: fail("bad unicode escape")
                                sb.append(code.toChar())
                                i += 4
                            }
                            else -> fail("bad escape '\\$e'")
                        }
                    }
                    else -> {
                        if (c.code < 0x20) fail("raw control character in string")
                        sb.append(c)
                    }
                }
            }
        }

        private fun number(): Any {
            val start = i
            if (!atEnd() && s[i] == '-') i++
            var digits = 0
            while (!atEnd() && s[i].isDigit()) { i++; digits++ }
            var isDouble = false
            if (!atEnd() && s[i] == '.') {
                isDouble = true
                i++
                var frac = 0
                while (!atEnd() && s[i].isDigit()) { i++; frac++ }
                if (frac == 0) fail("bad number")
            }
            if (!atEnd() && (s[i] == 'e' || s[i] == 'E')) {
                isDouble = true
                i++
                if (!atEnd() && (s[i] == '+' || s[i] == '-')) i++
                var exp = 0
                while (!atEnd() && s[i].isDigit()) { i++; exp++ }
                if (exp == 0) fail("bad number")
            }
            if (digits == 0) fail("bad value")
            val text = s.substring(start, i)
            return if (isDouble) {
                text.toDoubleOrNull() ?: fail("bad number")
            } else {
                text.toLongOrNull() ?: text.toDoubleOrNull() ?: fail("bad number")
            }
        }
    }
}
