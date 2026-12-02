package com.ritim.ritimcraw.data

/**
 * The ONE JSON string writer for every Ritimcraw store (WP 1.0).
 *
 * RFC 8259 §7: a string may not contain a raw control character (< 0x20).
 * Until WP 1.0 six hand-copied `quote` helpers escaped only `"` and `\`, so
 * the app wrote files strict readers (Python, jq, backup tools) rejected, and
 * every unrelated store write re-rendered other sections through the same
 * helper and turned a valid file invalid again. This is the single correct
 * shape; every writer routes here.
 *
 *  - `"` `\` → `\"` `\\`
 *  - BS, FF, LF, CR, TAB → `\b \f \n \r \t`
 *  - any other < 0x20 → `\u00XX` (lower-case hex, 4 digits)
 *  - everything else, UTF-16 surrogate pairs included, is written as-is
 *    (valid JSON in a UTF-8 file; lone surrogates are the caller's problem
 *    and round-trip unchanged through the lenient parsers).
 *
 * Readers already decode all of these escapes, so old and new builds read
 * each other's output; this object is write-side only.
 */
internal object JsonWire {

    /** [s] as a double-quoted JSON string literal. */
    fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2)
        quoteTo(s, sb)
        return sb.toString()
    }

    /** Appends [s] as a double-quoted JSON string literal to [sb]. */
    fun quoteTo(s: String, sb: StringBuilder) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c < ' ') {
                    sb.append("\\u00")
                    sb.append(HEX[c.code shr 4])
                    sb.append(HEX[c.code and 0xF])
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
    }

    private const val HEX = "0123456789abcdef"
}
