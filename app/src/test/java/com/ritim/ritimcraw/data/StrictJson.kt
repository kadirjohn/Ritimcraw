package com.ritim.ritimcraw.data

/**
 * A deliberately STRICT RFC 8259 reader for tests (the app's own [JsonParser]
 * is lenient on purpose and cannot prove a file is valid for Python/jq).
 * Rejects raw control characters in strings, bad escapes, trailing commas,
 * leading zeros, non-finite tokens and trailing garbage. Produces the same
 * shapes as [JsonParser] (Map / List / String / Double / Boolean / null) so
 * trees can be compared directly.
 */
internal object StrictJson {

    class Invalid(msg: String) : IllegalArgumentException(msg)

    fun parse(text: String): Any? {
        val p = P(text)
        p.ws()
        val v = p.value()
        p.ws()
        if (p.i != text.length) throw Invalid("trailing garbage at ${p.i}")
        return v
    }

    fun isValid(text: String): Boolean = try {
        parse(text); true
    } catch (e: Invalid) {
        false
    }

    private class P(val s: String) {
        var i = 0

        fun ws() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\n' || s[i] == '\r' || s[i] == '\t')) i++
        }

        fun value(): Any? {
            if (i >= s.length) throw Invalid("unexpected end")
            return when (val c = s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> if (c == '-' || c in '0'..'9') num() else throw Invalid("bad value '$c' at $i")
            }
        }

        fun lit(word: String, v: Any?): Any? {
            if (!s.startsWith(word, i)) throw Invalid("bad literal at $i")
            i += word.length
            return v
        }

        fun obj(): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            i++
            ws()
            if (i < s.length && s[i] == '}') { i++; return m }
            while (true) {
                ws()
                if (i >= s.length || s[i] != '"') throw Invalid("object key expected at $i")
                val k = str()
                ws()
                if (i >= s.length || s[i] != ':') throw Invalid("':' expected at $i")
                i++
                ws()
                m[k] = value()
                ws()
                if (i >= s.length) throw Invalid("unterminated object")
                when (s[i++]) {
                    ',' -> continue
                    '}' -> return m
                    else -> throw Invalid("',' or '}' expected at ${i - 1}")
                }
            }
        }

        fun arr(): List<Any?> {
            val l = ArrayList<Any?>()
            i++
            ws()
            if (i < s.length && s[i] == ']') { i++; return l }
            while (true) {
                ws()
                l.add(value())
                ws()
                if (i >= s.length) throw Invalid("unterminated array")
                when (s[i++]) {
                    ',' -> continue
                    ']' -> return l
                    else -> throw Invalid("',' or ']' expected at ${i - 1}")
                }
            }
        }

        fun str(): String {
            val sb = StringBuilder()
            i++
            while (true) {
                if (i >= s.length) throw Invalid("unterminated string")
                val c = s[i++]
                when {
                    c == '"' -> return sb.toString()
                    c.code < 0x20 -> throw Invalid("raw control char 0x%02x in string at %d".format(c.code, i - 1))
                    c == '\\' -> {
                        if (i >= s.length) throw Invalid("unterminated escape")
                        when (val e = s[i++]) {
                            '"', '\\', '/' -> sb.append(e)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) throw Invalid("truncated \\u escape")
                                val hex = s.substring(i, i + 4)
                                if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                                    throw Invalid("bad \\u escape '$hex'")
                                }
                                sb.append(hex.toInt(16).toChar())
                                i += 4
                            }
                            else -> throw Invalid("bad escape \\$e at ${i - 1}")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        fun num(): Double {
            val start = i
            if (s[i] == '-') i++
            if (i >= s.length) throw Invalid("bad number at $start")
            if (s[i] == '0') {
                i++
            } else if (s[i] in '1'..'9') {
                while (i < s.length && s[i] in '0'..'9') i++
            } else throw Invalid("bad number at $start")
            if (i < s.length && s[i] == '.') {
                i++
                val d = i
                while (i < s.length && s[i] in '0'..'9') i++
                if (i == d) throw Invalid("bad fraction at $start")
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                val d = i
                while (i < s.length && s[i] in '0'..'9') i++
                if (i == d) throw Invalid("bad exponent at $start")
            }
            return s.substring(start, i).toDouble()
        }
    }
}
