package com.ritim.ritimcraw.data.text

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The caption LAYOUT rules (F4-1): the pure, JVM-testable geometry that
 * turns styled cues into the EXACT pixel recipe the draw adapter paints
 * — line splits, block size, band placement, background box. Every
 * downstream number is derived here so the preview overlay and the
 * export burn-in CANNOT disagree: both draw the same [CaptionLayout]
 * the same way (the preview in Compose space, the export in bitmap
 * space, both through THIS file's arithmetic).
 *
 * INPUT ABSTRACTION: the font METRICS arrive as parameters
 * ([measureText] per line, [lineHeightPx] for the block), so the pure
 * math never touches a Typeface — the adapter owns the real font, this
 * file owns the RULES (the brief's "sahte codec/renderer gerçek
 * kuralları zorlar" clause: the JVM tests drive these rules with a
 * monospace-shaped fake measurer and the real font's quirks stay in the
 * device leg, honestly marked in TEST-INSTRUCTIONS).
 *
 * LAYOUT RULES (v1, locked by test):
 *  - SPLITTING: text splits on '\n' the payload already carries (the
 *    editor keeps its own lines); NO auto-wrap (a line that overflows
 *    the safe width is reported in [CaptionLayout.overflowPx] — the
 *    adapter still draws it, an honest signal the author overfilled,
 *    never a silent reflow).
 *  - MARGIN: the text block insets from the frame's side edges by
 *    [CueStyle.marginFraction] of the SHORTER edge (the subtitle norm).
 *  - BANDS: TOP seats the block's top below the top margin; MIDDLE
 *    centers the block in the frame; BOTTOM anchors the block's bottom
 *    above the bottom margin (the classic subtitle seat).
 *  - BACKGROUND BOX: [CueStyle.backgroundAlpha] > 0 draws a box around
 *    the text block, padded [BOX_PADDING_FRACTION] of the shorter edge;
 *    the box hugs the measured text, never the full frame.
 */
object SubtitleLayout {

    /** The background box's padding, a fraction of the frame's shorter edge (v1 constant). */
    const val BOX_PADDING_FRACTION = 0.012f

    /** The maximum text lines one cue renders (the rest is refused — reported, never truncated silently). */
    const val MAX_LINES = 4

    /** The background box's rectangle in frame px: (left, top, right, bottom). */
    data class BoxRect(val left: Int, val top: Int, val right: Int, val bottom: Int)

    /**
     * One laid-out cue: the exact pixel recipe. All coordinates are in
     * the OUTPUT frame's space — the adapter draws at the same size, so
     * what the layout computed is what lands on the pixel.
     */
    data class CaptionLayout(
        /** The cue's payload lines, in order (already split, never re-wrapped). */
        val lines: List<String>,
        /** Each line's measured width, px, parallel to [lines]. */
        val lineWidthsPx: List<Int>,
        /** The line height the adapter draws with, px (includes spacing). */
        val lineHeightPx: Int,
        /** The text block's top-left, px. */
        val textLeftPx: Int,
        val textTopPx: Int,
        /** The background box's rect, or null when the style's alpha is 0. */
        val boxRect: BoxRect?,
        /** The widest line minus the legal width — > 0 when a line overflows (the honest signal). */
        val overflowPx: Int,
        /** True when the payload had more than [MAX_LINES] lines (refused: the layout uses the first [MAX_LINES]). */
        val linesRefused: Boolean,
    )

    /**
     * Lays ONE styled cue's text block out at the output frame's size.
     *
     * @param styled the cue with its style.
     * @param frameW the output frame width, px (even-snapped already).
     * @param frameH the output frame height, px.
     * @param fontSizePx the resolved font size, px (the style's
     *   sizeFraction x shorter edge — resolved by the caller so this
     *   file stays free of frame-vs-fraction arithmetic).
     * @param lineHeightPx the line height, px (the adapter's font metric).
     * @param measureText measures one line's width at the resolved
     *   font size — the ADAPTER's own font (Android Paint on device,
     *   the fake's monospace rule in JVM tests).
     */
    fun layout(
        styled: StyledCue,
        frameW: Int,
        frameH: Int,
        fontSizePx: Int,
        lineHeightPx: Int,
        measureText: (String) -> Int,
    ): CaptionLayout {
        require(frameW > 0 && frameH > 0) { "frame $frameW x $frameH is empty" }
        require(fontSizePx > 0) { "font size $fontSizePx is not usable" }
        require(lineHeightPx >= fontSizePx) {
            "line height $lineHeightPx below font size $fontSizePx"
        }
        val style = styled.style
        val shorter = minOf(frameW, frameH)
        val marginPx = (style.marginFraction * shorter).roundToInt()
        val legalWidth = frameW - 2 * marginPx
        require(legalWidth > 0) { "margin leaves no width at $frameW px wide" }

        // Line splitting: payload lines, kept in order. More than
        // MAX_LINES is REFUSED (honest): the layout renders the first
        // MAX_LINES and reports linesRefused — never a silent truncate.
        val all = styled.cue.cleanText.split('\n')
        val lines = all.take(MAX_LINES)
        val refused = all.size > MAX_LINES
        val widths = lines.map(measureText)
        val blockW = widths.maxOrNull() ?: 0
        val blockH = lines.size * lineHeightPx
        val overflow = max(0, blockW - legalWidth)

        // The band anchor: TOP seats the block below the top margin,
        // MIDDLE centers it in the frame, BOTTOM anchors it above the
        // bottom margin. The block centers horizontally in the frame
        // (the subtitle convention).
        val top: Int = when (style.position) {
            CueStyle.Position.TOP -> marginPx
            CueStyle.Position.MIDDLE -> (frameH - blockH) / 2
            CueStyle.Position.BOTTOM -> frameH - marginPx - blockH
        }.coerceAtLeast(0)
        val left = ((frameW - blockW) / 2).coerceAtLeast(0)

        val box = if (style.backgroundAlpha > 0f) {
            val pad = (BOX_PADDING_FRACTION * shorter).roundToInt()
            BoxRect(
                left = left - pad,
                top = top - pad,
                right = left + blockW + pad,
                bottom = top + blockH + pad,
            )
        } else {
            null
        }
        return CaptionLayout(
            lines = lines,
            lineWidthsPx = widths,
            lineHeightPx = lineHeightPx,
            textLeftPx = left,
            textTopPx = top,
            boxRect = box,
            overflowPx = overflow,
            linesRefused = refused,
        )
    }

    /**
     * The font size a style resolves to at one frame size, px: the
     * style's sizeFraction x the frame's SHORTER edge, rounded. One
     * place, so the preview and the export resolve the SAME px from the
     * same style at the same frame size (the plan's single-conversion
     * rule, the size leg of it).
     */
    fun fontSizePx(style: CueStyle, frameW: Int, frameH: Int): Int {
        require(frameW > 0 && frameH > 0) { "frame $frameW x $frameH is empty" }
        return (style.sizeFraction * minOf(frameW, frameH)).roundToInt().coerceAtLeast(1)
    }
}
