package com.ritim.ritimcraw.data.timeline

import kotlin.math.max

/** The layout facts [TitleAnimator.evaluate] needs from a laid-out title ([TitleLayout]). */
data class TitleMetrics(val graphemeCount: Int, val fontPx: Float)

/** One title visible on one output frame, with its evaluated animation state. */
data class ActiveTitle(val span: TitleSpan, val state: TitleFrameState)

/**
 * WP 5.3 (plan F2, §0 "preview = export"): the ONE place a title's per-frame state is
 * decided. The export's graphics source ([com.ritim.ritimcraw.export.TitleGraphicsSource])
 * and the preview's `TitleOverlay` both ask [statesAt]; the preview reaches it through
 * [forPreview] (the playhead -> output frame rule of [TimelinePreviewPlan]). Same plan,
 * same clip-local frame, same fps, same layout metrics -> the same [TitleFrameState].
 */
class TitleFrameSchedule(private val plan: TimelineRenderPlan) {

    val isEmpty: Boolean get() = plan.titles.isEmpty()

    /**
     * The titles on [outputFrame], bottom to top. [metrics] gives a span's layout facts
     * (grapheme count, font px); a null answer (layout not ready / failed) leaves that title out.
     */
    fun statesAt(outputFrame: Int, metrics: (TitleSpan) -> TitleMetrics?): List<ActiveTitle> {
        if (plan.titles.isEmpty()) return emptyList()
        val out = ArrayList<ActiveTitle>(2)
        for (span in plan.titlesAt(outputFrame)) {
            val m = metrics(span) ?: continue
            val state = TitleAnimator.evaluate(
                anim = span.animation,
                k = span.localFrame(outputFrame),
                n = span.frameCount,
                graphemeCount = m.graphemeCount,
                fontPx = m.fontPx,
                fps = plan.rate.value,
            )
            out += ActiveTitle(span, state)
        }
        return out
    }

    companion object {
        /** The preview's view of the schedule: [previewPlan]'s render plan at the playhead's output frame. */
        fun forPreview(
            previewPlan: TimelinePreviewPlan,
            playheadFrame: Double,
            metrics: (TitleSpan) -> TitleMetrics?,
        ): List<ActiveTitle> {
            val rp = previewPlan.renderPlan ?: return emptyList()
            return TitleFrameSchedule(rp).statesAt(previewPlan.outputFrameOf(playheadFrame), metrics)
        }
    }
}

/**
 * WP 5.3: the shared title geometry (canvas pixels) both consumers draw with.
 *
 * Block coordinates are [TitleLayout] pixels (origin = the tight block's top-left). The
 * block centre rests on `style.position * canvas`; the animator's `tx` / `ty` (canvas
 * fractions: tx of the width, ty of the height) move it, `scale` scales around it.
 */
object TitleFrames {

    /** `sizeFraction * canvasH` — the font px [com.ritim.ritimcraw.export.TitleLayoutEngine] lays out with. */
    fun fontPx(style: TitleStyle, canvasH: Int): Float = style.sanitized().sizeFraction * canvasH

    /**
     * The sprite margin the animation needs ([com.ritim.ritimcraw.export.TitleRasterizer]'s
     * `animMarginPx`): BLUR spreads up to 3 box radii (core `boxBlur3` = three box passes),
     * LETTER_BY_LETTER drops a grapheme by up to `0.3 * fontPx`.
     */
    fun animMarginPx(anim: TitleAnimation, fontPx: Float): Float {
        var m = 0f
        for (s in listOfNotNull(anim.enter, anim.exit)) {
            m = when (s.type) {
                TitleAnimType.BLUR -> max(m, 3f * (TitleAnimator.BLUR_FONT_FACTOR * fontPx).toFloat())
                TitleAnimType.LETTER_BY_LETTER -> max(m, (TitleAnimator.LETTER_DY_FONT_FACTOR * fontPx).toFloat())
                else -> m
            }
        }
        return m
    }

    /** The animated block on the canvas: centre ([cx], [cy]) in canvas px and uniform [scale]. */
    data class Placement(val cx: Double, val cy: Double, val scale: Double) {
        /** Canvas x of block x [bx] for a block [blockW] wide. */
        fun x(bx: Double, blockW: Int): Double = cx + scale * (bx - blockW / 2.0)
        fun y(by: Double, blockH: Int): Double = cy + scale * (by - blockH / 2.0)
    }

    fun placement(style: TitleStyle, state: TitleFrameState, canvasW: Int, canvasH: Int): Placement {
        val p = style.sanitized().position
        return Placement(
            cx = p.x * canvasW + state.tx.toDouble() * canvasW,
            cy = p.y * canvasH + state.ty.toDouble() * canvasH,
            scale = state.scale.toDouble().takeIf { it.isFinite() && it > 0.0 } ?: 1.0,
        )
    }

    /** Caret width as a fraction of the font size. */
    const val CARET_WIDTH_EM = 0.06f

    /**
     * The TYPEWRITER caret in block px (left, top, right, bottom): just after the last
     * revealed grapheme with an ink box (before the first one when none is revealed), as tall
     * as that grapheme's box. Null when the text has no ink box at all.
     */
    fun caretRect(layout: TitleLayout, reveal: Int): FloatArray? {
        val b = layout.graphemeBounds
        val g = layout.graphemeCount
        val w = max(1f, CARET_WIDTH_EM * layout.fontPx)
        fun inked(i: Int) = b[i * 4] < b[i * 4 + 2]
        var anchor = -1
        for (i in minOf(reveal, g) - 1 downTo 0) if (inked(i)) { anchor = i; break }
        if (anchor >= 0) {
            val x = b[anchor * 4 + 2]
            return floatArrayOf(x, b[anchor * 4 + 1], x + w, b[anchor * 4 + 3])
        }
        val first = (0 until g).firstOrNull { inked(it) } ?: return null
        val x = b[first * 4]
        return floatArrayOf(x - w, b[first * 4 + 1], x, b[first * 4 + 3])
    }
}
