package com.ritim.ritimcraw.data.timeline

/**
 * The laid-out shape of one title block (plan F2, WP 5.2) — the one layout both
 * the export compositor and the preview overlay consume (WP 5.3).
 *
 * Coordinates are pixels of the TIGHT text block: origin = the top-left of the
 * union of the laid-out lines, [widthPx] x [heightPx] its size. The block's
 * centre sits on [TitleStyle.position] on the canvas.
 *
 * [graphemeStarts] are the UTF-16 start offsets of the user-perceived characters
 * (extended grapheme clusters) of [text]; grapheme g spans
 * `[graphemeStarts[g], graphemeEnd(g))`. [graphemeBounds] holds 4 floats per
 * grapheme (left, top, right, bottom) in block pixels; a grapheme with no ink
 * box (a line break) has an empty box (`left == right`).
 */
class TitleLayout(
    val text: String,
    val widthPx: Int,
    val heightPx: Int,
    /** The font size the block was laid out with (`sizeFraction * canvasH`). */
    val fontPx: Float,
    val graphemeStarts: IntArray,
    val graphemeBounds: FloatArray,
) {
    init {
        require(graphemeBounds.size == graphemeStarts.size * 4) { "graphemeBounds must hold 4 floats per grapheme" }
    }

    /** G, the count [TitleAnimator.evaluate] staggers / reveals over. */
    val graphemeCount: Int get() = graphemeStarts.size

    /** Exclusive UTF-16 end of grapheme [g]. */
    fun graphemeEnd(g: Int): Int = if (g + 1 < graphemeStarts.size) graphemeStarts[g + 1] else text.length
}

/**
 * Extended grapheme clusters (UAX #29) from a platform character break iterator.
 *
 * On device the boundaries come from `android.icu.text.BreakIterator`, which is
 * already cluster-correct; older character iterators (the JVM's, used by unit
 * tests) split emoji sequences. [starts] therefore re-applies the emoji
 * no-break rules over the raw boundaries — a no-op on correct input:
 *  - GB9 / GB9a: never break before ZWJ, variation selectors, emoji modifiers
 *    (skin tones), tag characters, the keycap combiner or nonspacing marks;
 *  - GB11: never break between ZWJ and an extended pictographic;
 *  - GB12 / GB13: regional indicators pair up (flags).
 */
object GraphemeClusters {

    /**
     * Cluster start offsets of [text] from [rawBoundaries] — sorted UTF-16
     * offsets that include 0 and `text.length` (what a character break
     * iterator walks). Empty text → empty array.
     */
    fun starts(text: String, rawBoundaries: IntArray): IntArray {
        if (text.isEmpty()) return IntArray(0)
        val out = ArrayList<Int>(rawBoundaries.size)
        out += 0
        for (b in rawBoundaries) {
            if (b <= 0 || b >= text.length) continue
            if (b <= out.last()) continue
            if (Character.isLowSurrogate(text[b]) && Character.isHighSurrogate(text[b - 1])) continue
            if (noBreak(text, b)) continue
            out += b
        }
        return out.toIntArray()
    }

    private fun noBreak(text: String, at: Int): Boolean {
        val next = text.codePointAt(at)
        val prev = text.codePointBefore(at)
        if (isExtend(next) || next == ZWJ) return true
        if (prev == ZWJ && isExtendedPictographic(next)) return true
        if (isRegionalIndicator(prev) && isRegionalIndicator(next)) {
            // Count the regional indicators immediately before [at]: odd = mid-pair.
            var n = 0
            var i = at
            while (i > 0) {
                val cp = text.codePointBefore(i)
                if (!isRegionalIndicator(cp)) break
                n++
                i -= Character.charCount(cp)
            }
            return n % 2 == 1
        }
        return false
    }

    private const val ZWJ = 0x200D

    private fun isRegionalIndicator(cp: Int): Boolean = cp in 0x1F1E6..0x1F1FF

    private fun isExtend(cp: Int): Boolean =
        cp in 0xFE00..0xFE0F || cp in 0xE0100..0xE01EF || // variation selectors
            cp in 0x1F3FB..0x1F3FF || // emoji modifiers (skin tones)
            cp in 0xE0020..0xE007F || // tags (subdivision flags)
            cp == 0x20E3 || // combining enclosing keycap
            Character.getType(cp).let {
                it == Character.NON_SPACING_MARK.toInt() || it == Character.ENCLOSING_MARK.toInt()
            }

    private fun isExtendedPictographic(cp: Int): Boolean =
        cp in 0x1F000..0x1FAFF || cp in 0x1FC00..0x1FFFD ||
            cp in 0x2600..0x27BF || cp in 0x2300..0x23FF || cp in 0x2B00..0x2BFF ||
            cp in 0x2194..0x21AA || cp == 0x00A9 || cp == 0x00AE || cp == 0x203C || cp == 0x2049 ||
            cp == 0x2122 || cp == 0x2139 || cp == 0x3030 || cp == 0x303D || cp == 0x3297 || cp == 0x3299
}
