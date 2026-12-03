package com.ritim.ritimcraw.export

import android.content.Context
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.FontStyle
import android.icu.text.BreakIterator
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.util.Log
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.timeline.GraphemeClusters
import com.ritim.ritimcraw.data.timeline.TitleAlign
import com.ritim.ritimcraw.data.timeline.TitleLayout
import com.ritim.ritimcraw.data.timeline.TitleStyle
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A laid-out title: the shared [layout] (block size + grapheme boxes) plus the
 * platform objects the [TitleRasterizer] draws with. [contentLeft] is the x of
 * the tight block's left edge inside [staticLayout] (lines are aligned inside
 * the wrap width; the block is the union of the lines).
 */
class PreparedTitle(
    val layout: TitleLayout,
    val style: TitleStyle,
    val staticLayout: StaticLayout,
    val paint: TextPaint,
    val contentLeft: Float,
)

/**
 * WP 5.2 — title layout on the platform text stack (plan F2).
 *
 * - Size: `textSize = sizeFraction * canvasH`; wrap width `maxWidthFraction * canvasW`;
 *   `letterSpacing` (em), line spacing multiplier `lineHeight`, alignment (LEFT/RIGHT are
 *   visual, whatever the paragraph direction).
 * - Typeface: `inter` = the bundled Inter Variable (`res/font/inter_variable.ttf`) at the
 *   style weight through the `wght` axis (italic is a synthetic skew: the upright file is
 *   bundled); `serif` / `mono` = the system families. Missing glyphs (emoji, scripts the
 *   font lacks) fall back to the system fonts.
 * - Graphemes: `android.icu.text.BreakIterator.getCharacterInstance(locale)` →
 *   [GraphemeClusters]; one box per grapheme from `getSelectionPath` (correct for RTL and
 *   mixed direction).
 *
 * Thread-safe: typefaces are cached per (family, weight, italic); each call builds its
 * own paint and layout.
 */
class TitleLayoutEngine(private val context: Context) {

    private val typefaces = HashMap<Triple<String, Int, Boolean>, Typeface>()

    fun layout(text: String, style: TitleStyle, canvasW: Int, canvasH: Int, locale: Locale = Locale.getDefault()): PreparedTitle {
        require(canvasW > 0 && canvasH > 0) { "canvas ${canvasW}x$canvasH" }
        val s = style.sanitized()
        val fontPx = s.sizeFraction * canvasH
        val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
            textSize = fontPx
            typeface = typeface(s.fontFamily, s.weight, s.italic)
            letterSpacing = s.letterSpacingEm
            if (s.italic && isInter(s.fontFamily)) textSkewX = ITALIC_SKEW
            color = (s.colorSrgb and 0xFFFFFFFFL).toInt()
        }
        val wrap = max(1, (s.maxWidthFraction * canvasW).roundToInt())
        val rtl = text.isNotEmpty() && TextDirectionHeuristics.FIRSTSTRONG_LTR.isRtl(text, 0, text.length)
        val alignment = when (s.align) {
            TitleAlign.CENTER -> Layout.Alignment.ALIGN_CENTER
            TitleAlign.LEFT -> if (rtl) Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL
            TitleAlign.RIGHT -> if (rtl) Layout.Alignment.ALIGN_NORMAL else Layout.Alignment.ALIGN_OPPOSITE
        }
        val sl = StaticLayout.Builder.obtain(text, 0, text.length, paint, wrap)
            .setAlignment(alignment)
            .setLineSpacing(0f, s.lineHeight)
            .setIncludePad(false)
            .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
            .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .build()

        var left = Float.MAX_VALUE
        var right = -Float.MAX_VALUE
        for (i in 0 until sl.lineCount) {
            left = min(left, sl.getLineLeft(i))
            right = max(right, sl.getLineRight(i))
        }
        if (left > right) { left = 0f; right = 0f }
        val contentLeft = floor(left)
        val widthPx = max(1, ceil(right - contentLeft).toInt())
        val heightPx = max(1, sl.height)

        val starts = GraphemeClusters.starts(text, icuBoundaries(text, locale))
        val bounds = FloatArray(starts.size * 4)
        val path = Path()
        val r = RectF()
        for (g in starts.indices) {
            val st = starts[g]
            val en = if (g + 1 < starts.size) starts[g + 1] else text.length
            if (text[st] == '\n' || text[st] == '\r') continue // no ink box: stays empty
            path.reset()
            sl.getSelectionPath(st, en, path)
            path.computeBounds(r, true)
            if (r.isEmpty) continue
            bounds[g * 4] = r.left - contentLeft
            bounds[g * 4 + 1] = r.top
            bounds[g * 4 + 2] = r.right - contentLeft
            bounds[g * 4 + 3] = r.bottom
        }
        return PreparedTitle(
            layout = TitleLayout(text, widthPx, heightPx, fontPx, starts, bounds),
            style = s,
            staticLayout = sl,
            paint = paint,
            contentLeft = contentLeft,
        )
    }

    private fun icuBoundaries(text: String, locale: Locale): IntArray {
        if (text.isEmpty()) return IntArray(0)
        val it = BreakIterator.getCharacterInstance(locale)
        it.setText(text)
        val out = ArrayList<Int>(text.length + 1)
        var b = it.first()
        while (b != BreakIterator.DONE) {
            out += b
            b = it.next()
        }
        return out.toIntArray()
    }

    private fun isInter(family: String) = family.equals(FAMILY_INTER, ignoreCase = true)

    @Synchronized
    private fun typeface(family: String, weight: Int, italic: Boolean): Typeface {
        val key = Triple(family.lowercase(Locale.ROOT), weight, italic)
        typefaces[key]?.let { return it }
        val tf = when (key.first) {
            FAMILY_SERIF -> Typeface.create(Typeface.SERIF, weight, italic)
            FAMILY_MONO -> Typeface.create(Typeface.MONOSPACE, weight, italic)
            FAMILY_INTER -> interVariable(weight) ?: Typeface.create(Typeface.SANS_SERIF, weight, italic)
            else -> Typeface.create(Typeface.SANS_SERIF, weight, italic)
        }
        typefaces[key] = tf
        return tf
    }

    /** The bundled Inter Variable at [weight] on its `wght` axis; null when it cannot load. */
    private fun interVariable(weight: Int): Typeface? = try {
        val font = Font.Builder(context.resources, R.font.inter_variable)
            .setFontVariationSettings("'wght' $weight")
            .setWeight(weight)
            .setSlant(FontStyle.FONT_SLANT_UPRIGHT)
            .build()
        Typeface.CustomFallbackBuilder(FontFamily.Builder(font).build())
            .setSystemFallback("sans-serif")
            .setStyle(FontStyle(weight, FontStyle.FONT_SLANT_UPRIGHT))
            .build()
    } catch (e: Exception) {
        Log.w(TAG, "Inter Variable did not load; using the system sans-serif", e)
        null
    }

    companion object {
        private const val TAG = "TitleLayoutEngine"
        const val FAMILY_INTER = "inter"
        const val FAMILY_SERIF = "serif"
        const val FAMILY_MONO = "mono"

        /** Synthetic oblique for Inter (the upright variable file is bundled). */
        private const val ITALIC_SKEW = -0.2f
    }
}
