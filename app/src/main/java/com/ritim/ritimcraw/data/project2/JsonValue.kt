package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.JsonWire

/**
 * Lossless JSON value tree for the project file (WP 1.1).
 *
 * The repository does NOT know the timeline schema: sections are opaque
 * [JsonValue]s that come back byte-for-byte equivalent. That is why this is
 * not the app's older `JsonParser` (which turns every number into a Double:
 * `3` would come back `3.0` and an int64 above 2^53 would lose digits).
 * [Num] keeps the original token, so unknown fields and sections round-trip
 * exactly (plan D17). Public since WP 1.2: the timeline model carries opaque
 * [JsonValue]s (unknown fields, grade/transform placeholders) it must hand back
 * unchanged.
 *
 * Reading is deliberately lenient where old Ritimcraw builds were sloppy
 * (raw control characters inside strings, a UTF-8 BOM, `\u` lone surrogates)
 * and strict where leniency would hide damage (truncation, trailing garbage,
 * bad literals, bad numbers). All writing goes through [JsonWire.quoteTo], the
 * single correct string escaper.
 */
sealed interface JsonValue {

    data class Obj(val fields: Map<String, JsonValue>) : JsonValue {
        operator fun get(key: String): JsonValue? = fields[key]
    }

    data class Arr(val items: List<JsonValue>) : JsonValue

    data class Str(val value: String) : JsonValue

    /** A JSON number kept as its source token. */
    data class Num(val raw: String) : JsonValue {
        init {
            require(NUMBER.matches(raw)) { "not a JSON number: $raw" }
        }

        /** The value as a Long when it is integral (`5`, `5.0`, `5e2`), else null. */
        fun asLong(): Long? {
            raw.toLongOrNull()?.let { return it }
            val d = raw.toDoubleOrNull() ?: return null
            return if (d == Math.rint(d) && Math.abs(d) < 9.0e15) d.toLong() else null
        }

        fun asDouble(): Double = raw.toDouble()

        companion object {
            private val NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
            fun of(v: Long) = Num(v.toString())
            fun of(v: Int) = Num(v.toString())
            fun of(v: Double): Num {
                require(v.isFinite()) { "JSON has no NaN/Infinity" }
                return Num(v.toString())
            }
        }
    }

    data class Bool(val value: Boolean) : JsonValue

    data object Null : JsonValue
}

internal class JsonSyntaxException(message: String) : IllegalArgumentException(message)

internal object JsonValues {

    private const val MAX_DEPTH = 200

    /** @throws JsonSyntaxException on any structural damage. */
    fun parse(text: String): JsonValue {
        val p = Parser(text)
        p.skipBom()
        p.ws()
        val v = p.value(0)
        p.ws()
        if (p.i != text.length) throw JsonSyntaxException("trailing garbage at ${p.i}")
        return v
    }

    /** Compact (no whitespace) deterministic rendering, key order preserved; no trailing newline. */
    fun renderCompact(v: JsonValue): String {
        val sb = StringBuilder()
        writeCompact(v, sb)
        return sb.toString()
    }

    private fun writeCompact(v: JsonValue, sb: StringBuilder) {
        when (v) {
            is JsonValue.Obj -> {
                sb.append('{')
                var first = true
                for ((k, x) in v.fields) {
                    if (!first) sb.append(',')
                    first = false
                    JsonWire.quoteTo(k, sb)
                    sb.append(':')
                    writeCompact(x, sb)
                }
                sb.append('}')
            }
            is JsonValue.Arr -> {
                sb.append('[')
                var first = true
                for (x in v.items) {
                    if (!first) sb.append(',')
                    first = false
                    writeCompact(x, sb)
                }
                sb.append(']')
            }
            is JsonValue.Str -> JsonWire.quoteTo(v.value, sb)
            is JsonValue.Num -> sb.append(v.raw)
            is JsonValue.Bool -> sb.append(if (v.value) "true" else "false")
            JsonValue.Null -> sb.append("null")
        }
    }

    /** Deterministic pretty rendering (2-space indent, key order preserved). */
    fun render(v: JsonValue): String {
        val sb = StringBuilder()
        write(v, sb, 0)
        sb.append('\n')
        return sb.toString()
    }

    private fun write(v: JsonValue, sb: StringBuilder, depth: Int) {
        when (v) {
            is JsonValue.Obj -> {
                if (v.fields.isEmpty()) { sb.append("{}"); return }
                sb.append("{\n")
                var first = true
                for ((k, x) in v.fields) {
                    if (!first) sb.append(",\n")
                    first = false
                    indent(sb, depth + 1)
                    JsonWire.quoteTo(k, sb)
                    sb.append(": ")
                    write(x, sb, depth + 1)
                }
                sb.append('\n')
                indent(sb, depth)
                sb.append('}')
            }
            is JsonValue.Arr -> {
                if (v.items.isEmpty()) { sb.append("[]"); return }
                sb.append("[\n")
                var first = true
                for (x in v.items) {
                    if (!first) sb.append(",\n")
                    first = false
                    indent(sb, depth + 1)
                    write(x, sb, depth + 1)
                }
                sb.append('\n')
                indent(sb, depth)
                sb.append(']')
            }
            is JsonValue.Str -> JsonWire.quoteTo(v.value, sb)
            is JsonValue.Num -> sb.append(v.raw)
            is JsonValue.Bool -> sb.append(if (v.value) "true" else "false")
            JsonValue.Null -> sb.append("null")
        }
    }

    private fun indent(sb: StringBuilder, depth: Int) {
        repeat(depth) { sb.append("  ") }
    }

    private class Parser(val s: String) {
        var i = 0

        fun skipBom() {
            if (s.isNotEmpty() && s[0] == '﻿') i = 1
        }

        fun ws() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\n' || s[i] == '\r' || s[i] == '\t')) i++
        }

        fun value(depth: Int): JsonValue {
            if (depth > MAX_DEPTH) throw JsonSyntaxException("nesting deeper than $MAX_DEPTH")
            if (i >= s.length) throw JsonSyntaxException("unexpected end")
            return when (val c = s[i]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> JsonValue.Str(str())
                't' -> lit("true", JsonValue.Bool(true))
                'f' -> lit("false", JsonValue.Bool(false))
                'n' -> lit("null", JsonValue.Null)
                else -> if (c == '-' || c in '0'..'9') num() else throw JsonSyntaxException("unexpected '$c' at $i")
            }
        }

        private fun lit(word: String, v: JsonValue): JsonValue {
            if (!s.startsWith(word, i)) throw JsonSyntaxException("bad literal at $i")
            i += word.length
            return v
        }

        private fun obj(depth: Int): JsonValue {
            i++
            val m = LinkedHashMap<String, JsonValue>()
            ws()
            if (i < s.length && s[i] == '}') { i++; return JsonValue.Obj(m) }
            while (true) {
                ws()
                if (i >= s.length || s[i] != '"') throw JsonSyntaxException("key expected at $i")
                val k = str()
                ws()
                if (i >= s.length || s[i] != ':') throw JsonSyntaxException("':' expected at $i")
                i++
                ws()
                m[k] = value(depth + 1)
                ws()
                if (i >= s.length) throw JsonSyntaxException("unterminated object")
                when (s[i++]) {
                    ',' -> continue
                    '}' -> return JsonValue.Obj(m)
                    else -> throw JsonSyntaxException("',' or '}' expected at ${i - 1}")
                }
            }
        }

        private fun arr(depth: Int): JsonValue {
            i++
            val l = ArrayList<JsonValue>()
            ws()
            if (i < s.length && s[i] == ']') { i++; return JsonValue.Arr(l) }
            while (true) {
                ws()
                l.add(value(depth + 1))
                ws()
                if (i >= s.length) throw JsonSyntaxException("unterminated array")
                when (s[i++]) {
                    ',' -> continue
                    ']' -> return JsonValue.Arr(l)
                    else -> throw JsonSyntaxException("',' or ']' expected at ${i - 1}")
                }
            }
        }

        private fun str(): String {
            i++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) throw JsonSyntaxException("unterminated string")
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) throw JsonSyntaxException("unterminated escape")
                        when (val e = s[i++]) {
                            '"', '\\', '/' -> sb.append(e)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) throw JsonSyntaxException("truncated \\u escape")
                                val code = s.substring(i, i + 4).toIntOrNull(16)
                                    ?: throw JsonSyntaxException("bad \\u escape at $i")
                                sb.append(code.toChar())
                                i += 4
                            }
                            else -> throw JsonSyntaxException("bad escape \\$e at ${i - 1}")
                        }
                    }
                    // Raw control characters are tolerated on READ: builds
                    // before WP 1.0 wrote them. They are never written.
                    else -> sb.append(c)
                }
            }
        }

        private fun num(): JsonValue {
            val start = i
            while (i < s.length && (s[i] in '0'..'9' || s[i] == '-' || s[i] == '+' || s[i] == '.' || s[i] == 'e' || s[i] == 'E')) i++
            val tok = s.substring(start, i)
            return try {
                JsonValue.Num(tok)
            } catch (e: IllegalArgumentException) {
                throw JsonSyntaxException("bad number '$tok' at $start")
            }
        }
    }
}
