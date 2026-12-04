package com.ritim.ritimcraw.export

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.TextPaint
import com.ritim.ritimcraw.data.timeline.TitleLayout
import com.ritim.ritimcraw.data.timeline.TitleStyle
import com.ritim.ritimcraw.engine.NativeSource
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * One rasterized title (WP 5.2): sRGB-coded, PREMULTIPLIED RGBA8 bitmaps of
 * [width] x [height] bytes `* 4`, tightly packed (the [GraphicsSprite] layout).
 *
 * - [glyphs]: shadow, stroke and fill of the text.
 * - [box]: the background plate alone (null = no box); same size and placement, drawn
 *   below [glyphs] with the block alpha, so per-grapheme animation never slices it.
 * - [glyphRects]: 4 ints per grapheme (x0, y0, x1, y1, half-open sprite pixels) for
 *   [composeGlyphs]: the grapheme boxes of [layout] offset by [padPx], tiling each line
 *   (shared edges, no overlap); the first / last line and the line ends grow by the pad
 *   so stroke and shadow travel with their grapheme. Empty boxes stay empty.
 *
 * The sprite is the tight text block plus [padPx] on every side, so its centre is the
 * block centre: top-left on the canvas = `position * canvas - size / 2` ([placementX] /
 * [placementY]) before the animator's tx / ty / scale.
 */
class TitleSprite(
    val layout: TitleLayout,
    val width: Int,
    val height: Int,
    val padPx: Int,
    val glyphs: ByteArray,
    val box: ByteArray?,
    val glyphRects: IntArray,
) {
    val byteCount: Int get() = glyphs.size + (box?.size ?: 0)

    fun placementX(style: TitleStyle, canvasW: Int): Float = (style.position.x * canvasW - width / 2.0).toFloat()
    fun placementY(style: TitleStyle, canvasH: Int): Float = (style.position.y * canvasH - height / 2.0).toFloat()

    /**
     * The glyph sprite for one frame through core `composeGlyphs`: grapheme g drawn with
     * [alpha] g, shifted down [dy] g sprite pixels, only g < [reveal] (negative = all);
     * then blurred by [blurPx] (core `boxBlur3`) when > 0. Returns a new buffer.
     */
    fun composeFrame(alpha: FloatArray?, dy: FloatArray?, reveal: Int, blurPx: Float): ByteArray {
        val perGlyph = alpha != null || dy != null || reveal >= 0
        val out = if (perGlyph) {
            ByteArray(glyphs.size).also {
                NativeSource.jniComposeGlyphs(glyphs, width, height, glyphRects, alpha, dy, reveal, it)
            }
        } else {
            glyphs.copyOf()
        }
        if (blurPx > 0f) NativeSource.jniBoxBlur3(out, width, height, blurPx)
        return out
    }
}

/**
 * WP 5.2 — title rasterization (plan F2): box, then shadow (`setShadowLayer`), stroke
 * (`STROKE`) and fill, into ARGB_8888 premultiplied sprites.
 *
 * Padding = `max(stroke, shadow blur + |offset|, box padding, animation margin)` plus a
 * small ink allowance (overhangs above / below the line box). [animMarginPx] is the
 * largest per-frame blur or grapheme drop the clip's animation needs (WP 5.3 passes it);
 * it is part of the cache key.
 *
 * Cache: LRU by bytes ([maxCacheBytes]), keyed by (clipId, text, style, canvas size,
 * margin) — the sanitized style itself, so equal styles hit and no hash collision can
 * return a wrong sprite. Thread-safe.
 */
class TitleRasterizer(
    private val engine: TitleLayoutEngine,
    private val maxCacheBytes: Long = DEFAULT_CACHE_BYTES,
) {
    private data class Key(
        val clipId: String,
        val text: String,
        val style: TitleStyle,
        val canvasW: Int,
        val canvasH: Int,
        val animMarginPx: Int,
    )

    private val cache = LinkedHashMap<Key, TitleSprite>(16, 0.75f, true)
    private var cacheBytes = 0L

    fun sprite(clipId: String, text: String, style: TitleStyle, canvasW: Int, canvasH: Int, animMarginPx: Float = 0f): TitleSprite {
        val margin = if (animMarginPx.isFinite()) ceil(max(0f, animMarginPx)).toInt() else 0
        val key = Key(clipId, text, style.sanitized(), canvasW, canvasH, margin)
        synchronized(this) { cache[key]?.let { return it } }
        val sprite = rasterize(engine.layout(text, key.style, canvasW, canvasH), margin)
        synchronized(this) {
            cache.put(key, sprite)?.let { cacheBytes -= it.byteCount }
            cacheBytes += sprite.byteCount
            val it = cache.entries.iterator()
            while (cacheBytes > maxCacheBytes && cache.size > 1 && it.hasNext()) {
                val e = it.next()
                if (e.key == key) continue
                cacheBytes -= e.value.byteCount
                it.remove()
            }
        }
        return sprite
    }

    @Synchronized
    fun clear() {
        cache.clear()
        cacheBytes = 0
    }

    private fun rasterize(p: PreparedTitle, animMarginPx: Int): TitleSprite {
        val s = p.style
        val tl = p.layout
        val fontPx = tl.fontPx
        val strokePx = s.stroke?.let { it.widthEm * fontPx } ?: 0f
        val shadowPx = s.shadow?.let { (it.blurEm + max(abs(it.dxEm), abs(it.dyEm))) * fontPx } ?: 0f
        val boxPadPx = s.box?.let { it.paddingEm * fontPx } ?: 0f
        val pad = ceil(maxOf(strokePx, shadowPx, boxPadPx, animMarginPx.toFloat()) + INK_ALLOWANCE_EM * fontPx).toInt() + 1
        val w = tl.widthPx + 2 * pad
        val h = tl.heightPx + 2 * pad

        val box = s.box?.let { b ->
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val r = b.paddingEm * fontPx
            val rect = RectF(pad - r, pad - r, pad + tl.widthPx + r, pad + tl.heightPx + r)
            val corner = b.cornerEm * fontPx
            Canvas(bmp).drawRoundRect(rect, corner, corner, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = argb(b.colorSrgb) })
            bytesOf(bmp)
        }

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.translate(pad - p.contentLeft, pad.toFloat())
        val sl = p.staticLayout
        val paint: TextPaint = sl.paint
        val shadow = s.shadow
        val stroke = s.stroke
        // Shadow under the whole outlined glyph: the outer pass (stroke when present,
        // else fill) carries the shadow layer, the passes above do not.
        if (stroke != null && strokePx > 0f) {
            paint.style = Paint.Style.FILL_AND_STROKE
            paint.strokeWidth = strokePx
            paint.strokeJoin = Paint.Join.ROUND
            paint.color = argb(stroke.colorSrgb)
            if (shadow != null) paint.setShadowLayer(max(SHADOW_MIN_RADIUS, shadow.blurEm * fontPx), shadow.dxEm * fontPx, shadow.dyEm * fontPx, argb(shadow.colorSrgb))
            sl.draw(canvas)
            paint.clearShadowLayer()
            paint.style = Paint.Style.FILL
            paint.strokeWidth = 0f
            paint.color = argb(s.colorSrgb)
            sl.draw(canvas)
        } else {
            paint.style = Paint.Style.FILL
            paint.color = argb(s.colorSrgb)
            if (shadow != null) paint.setShadowLayer(max(SHADOW_MIN_RADIUS, shadow.blurEm * fontPx), shadow.dxEm * fontPx, shadow.dyEm * fontPx, argb(shadow.colorSrgb))
            sl.draw(canvas)
            paint.clearShadowLayer()
        }

        return TitleSprite(
            layout = tl,
            width = w,
            height = h,
            padPx = pad,
            glyphs = bytesOf(bmp),
            box = box,
            glyphRects = glyphRects(tl, pad, w, h),
        )
    }

    private fun bytesOf(bmp: Bitmap): ByteArray {
        val out = ByteArray(bmp.width * bmp.height * 4)
        bmp.copyPixelsToBuffer(ByteBuffer.wrap(out)) // ARGB_8888 = premultiplied R, G, B, A bytes
        bmp.recycle()
        return out
    }

    companion object {
        const val DEFAULT_CACHE_BYTES = 48L * 1024 * 1024

        /** Extra pad for ink outside the line box (accents, italic overhang). */
        private const val INK_ALLOWANCE_EM = 0.15f

        /** setShadowLayer(0, ...) removes the shadow; a hard shadow keeps a tiny radius. */
        private const val SHADOW_MIN_RADIUS = 0.01f

        private fun argb(c: Long): Int = (c and 0xFFFFFFFFL).toInt()

        /**
         * Grapheme tiles in sprite pixels: boxes rounded to whole pixels (shared edges
         * stay shared), the outer edges of the block (top of the first line, bottom of
         * the last, each line's leftmost / rightmost box) grown to the sprite edge.
         */
        internal fun glyphRects(tl: TitleLayout, pad: Int, w: Int, h: Int): IntArray {
            val g = tl.graphemeCount
            val b = tl.graphemeBounds
            val out = IntArray(g * 4)
            var minTop = Float.MAX_VALUE
            var maxBottom = -Float.MAX_VALUE
            for (i in 0 until g) {
                if (b[i * 4] >= b[i * 4 + 2]) continue
                minTop = minOf(minTop, b[i * 4 + 1])
                maxBottom = maxOf(maxBottom, b[i * 4 + 3])
            }
            for (i in 0 until g) {
                val l = b[i * 4]; val t = b[i * 4 + 1]; val r = b[i * 4 + 2]; val bt = b[i * 4 + 3]
                if (l >= r) continue
                // Leftmost / rightmost on its line = no other box on the same line reaches past it.
                var leftmost = true
                var rightmost = true
                for (j in 0 until g) {
                    if (j == i || b[j * 4] >= b[j * 4 + 2] || b[j * 4 + 1] != t) continue
                    if (b[j * 4] < l) leftmost = false
                    if (b[j * 4 + 2] > r) rightmost = false
                }
                out[i * 4] = if (leftmost) 0 else (l + pad).roundToInt()
                out[i * 4 + 1] = if (t <= minTop) 0 else (t + pad).roundToInt()
                out[i * 4 + 2] = if (rightmost) w else (r + pad).roundToInt()
                out[i * 4 + 3] = if (bt >= maxBottom) h else (bt + pad).roundToInt()
            }
            return out
        }
    }
}
