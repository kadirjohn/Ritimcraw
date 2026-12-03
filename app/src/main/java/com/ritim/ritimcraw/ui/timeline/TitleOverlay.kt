package com.ritim.ritimcraw.ui.timeline

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import com.ritim.ritimcraw.data.timeline.ActiveTitle
import com.ritim.ritimcraw.data.timeline.TimelinePreviewPlan
import com.ritim.ritimcraw.data.timeline.TitleFrameSchedule
import com.ritim.ritimcraw.data.timeline.TitleFrames
import com.ritim.ritimcraw.data.timeline.TitleMetrics
import com.ritim.ritimcraw.data.timeline.TitleSpan
import com.ritim.ritimcraw.export.TitleLayoutEngine
import com.ritim.ritimcraw.export.TitleRasterizer
import com.ritim.ritimcraw.export.TitleSprite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer

/**
 * WP 5.3 (plan F2): the title overlay over the timeline preview — the canvas box's
 * overlay slot, like [CaptionPreviewOverlay].
 *
 * PREVIEW = EXPORT: the same canvas-sized [TitleSprite] (the export's [TitleRasterizer]:
 * same layout, same grapheme tiles, same pad) and the same [TitleFrameSchedule] state the
 * export's TitleGraphicsSource reads for this output frame. The draw is the export's
 * composition in Compose terms: the box plate with the block alpha, then per grapheme
 * `clipRect + translate + alpha` (composeGlyphs), blur as a layer [BlurEffect]
 * (RenderEffect, the boxBlur3 sigma in screen px), the typewriter caret. Pixel parity
 * (colour space of the edges, blur kernel) is a device check (plan §9).
 *
 * Sprites rasterize off the main thread; a title whose sprite is not ready yet is simply
 * not drawn on that frame. A plan without titles composes nothing.
 */
@Composable
fun TitleOverlay(
    plan: TimelinePreviewPlan?,
    playheadFrame: Double,
    modifier: Modifier = Modifier,
) {
    val rp = plan?.renderPlan ?: return
    val titles = rp.titles
    // The export's canvas (the plan's even-snapped output size): the layout is laid out at it.
    val canvasW = rp.width
    val canvasH = rp.height
    if (titles.isEmpty() || canvasW <= 0 || canvasH <= 0) return
    val context = LocalContext.current
    val rasterizer = remember {
        TitleRasterizer(TitleLayoutEngine(context.applicationContext), PREVIEW_CACHE_BYTES)
    }
    val ready = remember { mutableStateMapOf<SpriteKey, PreviewSprite>() }

    // The sprites of every title in the plan, rasterized once per (text, style, margin, canvas).
    LaunchedEffect(titles, canvasW, canvasH) {
        val wanted = titles.map { SpriteKey.of(it, canvasW, canvasH) }.toSet()
        ready.keys.filter { it !in wanted }.forEach { ready.remove(it) }
        for (span in titles) {
            val key = SpriteKey.of(span, canvasW, canvasH)
            if (key in ready) continue
            val ps = withContext(Dispatchers.Default) {
                runCatching {
                    val fontPx = TitleFrames.fontPx(span.style, canvasH)
                    val s = rasterizer.sprite(
                        span.clipId, span.text, span.style, canvasW, canvasH,
                        TitleFrames.animMarginPx(span.animation, fontPx),
                    )
                    PreviewSprite(s, s.glyphs.toImage(s.width, s.height), s.box?.toImage(s.width, s.height))
                }.onFailure { android.util.Log.w("TitleOverlay", "title ${span.clipId} not rasterized", it) }
                    .getOrNull()
            } ?: continue
            ready[key] = ps
        }
    }

    val active = TitleFrameSchedule.forPreview(plan, playheadFrame) { span ->
        ready[SpriteKey.of(span, canvasW, canvasH)]?.sprite?.layout?.let { TitleMetrics(it.graphemeCount, it.fontPx) }
    }
    if (active.isEmpty()) return

    Box(modifier = modifier.fillMaxSize().clipToBounds()) {
        for (a in active) {
            val ps = ready[SpriteKey.of(a.span, canvasW, canvasH)] ?: continue
            if (!(a.state.alpha > 0f)) continue
            if (ps.box != null) {
                Canvas(Modifier.fillMaxSize()) { drawBox(a, ps, canvasW, canvasH) }
            }
            val blurPx = a.state.blurPx
            Canvas(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        renderEffect = if (blurPx > 0f) {
                            // boxBlur3's sigma ~ radius (sprite px) -> screen px, then the
                            // RenderEffect radius whose sigma it is (sigma = 0.57735 r + 0.5).
                            val sigma = blurPx * a.state.scale * (size.width / canvasW)
                            val r = ((sigma - 0.5f) / 0.57735f).coerceAtLeast(0f)
                            if (r > 0f) BlurEffect(r, r, TileMode.Decal) else null
                        } else {
                            null
                        }
                    },
            ) { drawGlyphs(a, ps, canvasW, canvasH) }
        }
    }
}

private const val PREVIEW_CACHE_BYTES = 16L * 1024 * 1024

/** A preview sprite: the export's sprite plus its bitmaps for the UI draw. */
private class PreviewSprite(val sprite: TitleSprite, val glyphs: ImageBitmap, val box: ImageBitmap?)

/** What a title's sprite depends on (the rasterizer's own key, minus timing). */
private data class SpriteKey(
    val clipId: String,
    val text: String,
    val style: com.ritim.ritimcraw.data.timeline.TitleStyle,
    val margin: Float,
    val canvasW: Int,
    val canvasH: Int,
) {
    companion object {
        fun of(span: TitleSpan, w: Int, h: Int) = SpriteKey(
            span.clipId, span.text, span.style,
            TitleFrames.animMarginPx(span.animation, TitleFrames.fontPx(span.style, h)), w, h,
        )
    }
}

/** Premultiplied RGBA8 (the sprite layout) -> an ARGB_8888 bitmap (the same byte order). */
private fun ByteArray.toImage(w: Int, h: Int): ImageBitmap {
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    bmp.copyPixelsFromBuffer(ByteBuffer.wrap(this))
    return bmp.asImageBitmap()
}

/** Canvas px -> this box's px, then the sprite's top-left and the animator's scale. */
private inline fun DrawScope.inSprite(a: ActiveTitle, ps: PreviewSprite, canvasW: Int, canvasH: Int, block: DrawScope.() -> Unit) {
    val k = size.width / canvasW
    val p = TitleFrames.placement(a.span.style, a.state, canvasW, canvasH)
    val pad = ps.sprite.padPx.toDouble()
    val x = p.x(-pad, ps.sprite.layout.widthPx).toFloat() * k
    val y = p.y(-pad, ps.sprite.layout.heightPx).toFloat() * k
    val s = p.scale.toFloat() * k
    withTransform({
        translate(x, y)
        scale(s, s, pivot = Offset.Zero)
    }) { block() }
}

private fun DrawScope.drawBox(a: ActiveTitle, ps: PreviewSprite, canvasW: Int, canvasH: Int) {
    val box = ps.box ?: return
    inSprite(a, ps, canvasW, canvasH) { drawImage(box, alpha = a.state.alpha.coerceIn(0f, 1f)) }
}

private fun DrawScope.drawGlyphs(a: ActiveTitle, ps: PreviewSprite, canvasW: Int, canvasH: Int) {
    val st = a.state
    val sprite = ps.sprite
    val alpha = st.alpha.coerceIn(0f, 1f)
    val reveal = st.revealCount
    inSprite(a, ps, canvasW, canvasH) {
        if (st.graphemeAlpha == null && st.graphemeDy == null && reveal == null) {
            drawImage(ps.glyphs, alpha = alpha)
        } else {
            // composeGlyphs: tile g, shifted down dy[g], alpha[g], only g < reveal, inside the sprite.
            val r = sprite.glyphRects
            val n = sprite.layout.graphemeCount
            val limit = if (reveal == null || reveal < 0) n else minOf(reveal, n)
            for (g in 0 until limit) {
                val x0 = r[g * 4].toFloat(); val y0 = r[g * 4 + 1].toFloat()
                val x1 = r[g * 4 + 2].toFloat(); val y1 = r[g * 4 + 3].toFloat()
                if (x1 <= x0 || y1 <= y0) continue
                val ga = (st.graphemeAlpha?.getOrNull(g) ?: 1f).coerceIn(0f, 1f) * alpha
                if (ga <= 0f) continue
                val dy = st.graphemeDy?.getOrNull(g) ?: 0f
                clipRect(x0, y0 + dy, x1, minOf(y1 + dy, sprite.height.toFloat())) {
                    drawImage(ps.glyphs, topLeft = Offset(0f, dy), alpha = ga)
                }
            }
        }
        if (st.cursorOn) {
            val c = TitleFrames.caretRect(sprite.layout, reveal ?: sprite.layout.graphemeCount) ?: return@inSprite
            val pad = sprite.padPx.toFloat()
            val argb = (a.span.style.sanitized().colorSrgb and 0xFFFFFFFFL).toInt()
            drawRect(
                color = Color(argb),
                topLeft = Offset(c[0] + pad, c[1] + pad),
                size = Size(c[2] - c[0], c[3] - c[1]),
                alpha = alpha,
            )
        }
    }
}
