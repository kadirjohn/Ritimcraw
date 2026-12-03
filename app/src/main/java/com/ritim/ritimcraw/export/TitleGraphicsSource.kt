package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.timeline.TimelineRenderPlan
import com.ritim.ritimcraw.data.timeline.TitleFrameSchedule
import com.ritim.ritimcraw.data.timeline.TitleFrames
import com.ritim.ritimcraw.data.timeline.TitleMetrics
import com.ritim.ritimcraw.data.timeline.TitleSpan
import kotlin.math.ceil
import kotlin.math.max

/**
 * WP 5.3 (plan F2, D4): the export's title sprites, per output frame.
 *
 * Each active title of [plan] ([TitleFrameSchedule], the state the preview reads too):
 * the cached [TitleSprite] ([rasterizer], canvas-sized layout) -> `composeGlyphs` with the
 * per-grapheme alpha / drop / typewriter reveal -> `boxBlur3` when the frame blurs
 * ([TitleSprite.composeFrame]) -> placed by [TitleFrames.placement]. Bottom to top per
 * title: the box plate (block alpha, never sliced), the glyphs, the typewriter caret.
 * [NativeGraphicsOverStage] composites them over the delivery signal at graphics white.
 *
 * A title that cannot be laid out / rasterized is skipped (logged once): the frame still
 * exports, without that title. Export engine thread only.
 */
class TitleGraphicsSource(
    private val plan: TimelineRenderPlan,
    private val rasterizer: TitleRasterizer,
    private val log: ((String) -> Unit)? = null,
) : GraphicsSpriteSource {

    private val schedule = TitleFrameSchedule(plan)
    private val failed = HashSet<String>()
    private val carets = HashMap<String, Caret>()

    private class Caret(val rgba: ByteArray, val width: Int, val height: Int)

    override fun spritesAt(outputFrame: Int): List<GraphicsSprite> {
        if (schedule.isEmpty) return emptyList()
        val sprites = HashMap<String, TitleSprite>()
        val active = schedule.statesAt(outputFrame) { span ->
            spriteFor(span)?.let {
                sprites[span.clipId] = it
                TitleMetrics(it.layout.graphemeCount, it.layout.fontPx)
            }
        }
        if (active.isEmpty()) return emptyList()
        val out = ArrayList<GraphicsSprite>(active.size * 2)
        for (a in active) {
            val sprite = sprites[a.span.clipId] ?: continue
            val st = a.state
            if (!(st.alpha > 0f)) continue
            val p = TitleFrames.placement(a.span.style, st, plan.width, plan.height)
            val bw = sprite.layout.widthPx
            val bh = sprite.layout.heightPx
            val x = p.x(-sprite.padPx.toDouble(), bw).toFloat()
            val y = p.y(-sprite.padPx.toDouble(), bh).toFloat()
            val s = p.scale.toFloat()
            sprite.box?.let { out += GraphicsSprite(it, sprite.width, sprite.height, x, y, s, st.alpha) }
            val reveal = st.revealCount ?: -1
            if (reveal != 0) {
                val glyphs = sprite.composeFrame(st.graphemeAlpha, st.graphemeDy, reveal, st.blurPx)
                out += GraphicsSprite(glyphs, sprite.width, sprite.height, x, y, s, st.alpha)
            }
            if (st.cursorOn) {
                val r = TitleFrames.caretRect(sprite.layout, st.revealCount ?: sprite.layout.graphemeCount) ?: continue
                val c = caretFor(a.span, r)
                out += GraphicsSprite(
                    c.rgba, c.width, c.height,
                    p.x(r[0].toDouble(), bw).toFloat(), p.y(r[1].toDouble(), bh).toFloat(), s, st.alpha,
                )
            }
        }
        return out
    }

    private fun spriteFor(span: TitleSpan): TitleSprite? {
        if (span.clipId in failed) return null
        return try {
            val fontPx = TitleFrames.fontPx(span.style, plan.height)
            rasterizer.sprite(
                span.clipId, span.text, span.style, plan.width, plan.height,
                TitleFrames.animMarginPx(span.animation, fontPx),
            )
        } catch (e: Exception) {
            failed += span.clipId
            log?.invoke("timeline title: clip=${span.clipId} could not be rasterized (${e.message}) — skipped")
            null
        }
    }

    /** A solid caret in the title's fill colour (sRGB-coded, premultiplied RGBA8). */
    private fun caretFor(span: TitleSpan, r: FloatArray): Caret {
        val w = max(1, ceil(r[2] - r[0]).toInt())
        val h = max(1, ceil(r[3] - r[1]).toInt())
        val key = span.clipId
        carets[key]?.takeIf { it.width == w && it.height == h }?.let { return it }
        val argb = span.style.sanitized().colorSrgb
        val a = ((argb shr 24) and 0xFF).toInt()
        fun pm(c: Int) = ((c * a + 127) / 255).toByte()
        val px = byteArrayOf(
            pm(((argb shr 16) and 0xFF).toInt()),
            pm(((argb shr 8) and 0xFF).toInt()),
            pm((argb and 0xFF).toInt()),
            a.toByte(),
        )
        val rgba = ByteArray(w * h * 4)
        for (i in 0 until w * h) System.arraycopy(px, 0, rgba, i * 4, 4)
        return Caret(rgba, w, h).also { carets[key] = it }
    }
}
