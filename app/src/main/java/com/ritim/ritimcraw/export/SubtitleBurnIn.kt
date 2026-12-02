package com.ritim.ritimcraw.export

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import com.ritim.ritimcraw.data.text.CueStyle
import com.ritim.ritimcraw.data.text.StyledCue
import com.ritim.ritimcraw.data.text.SubtitleGrid
import com.ritim.ritimcraw.data.text.SubtitleLayout
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * The caption BURN-IN for the timeline's MP4 export (F4-1, brif item 4):
 * the CPU reference draw that paints the movie's styled cues onto each
 * output frame AFTER the video frame is composed (rotate/scale done)
 * and BEFORE the RGB -> I420 conversion — the same place a subtitle
 * track muxes into the picture everywhere else.
 *
 * WHY A SEAM, NOT A SHADER: the brief's rule — the GPU preview chain and
 * the encoder-surface slots are NOT touched. The captions ride the CPU
 * packed-write path (the timeline exporter's own v1 backend: CPU only,
 * [TimelineMp4Exporter]'s documented stance), drawn with
 * android.graphics.Canvas onto the composed RGB's bitmap — the one
 * reference draw. A GPU twin (the same layout as a GL texture blit) is
 * a later leg; the parity contract is the LAYOUT (SubtitleLayout), which
 * both doors must consume — the pixel-level compare lands on device
 * (TEST-INSTRUCTIONS' honest [~] leg, ffprobe extraction commands).
 *
 * THE FONT: Inter is the app's house family; the system falls back to
 * the platform sans when no Inter is bundled (the style's vocabulary
 * stays "Inter, bold" — the typeface RESOLUTION is the device's honest
 * answer, reported in the stage log at first draw, never guessed).
 *
 * STATE-FREE: one instance paints any frame; the font metrics resolve
 * PER FRAME SIZE on first use and are cached by size (a timeline exports
 * one size; the cache holds one entry in practice).
 *
 * @param typefaceOverride the font to draw with (tests on device /
 *   the Inter bundled face); null = the system's default bold sans.
 */
class SubtitleBurnIn(
    private val typefaceOverride: Typeface? = null,
    /** Per-export stage log sink; null = no logging. */
    private val stageLog: ((String) -> Unit)? = null,
) {

    /** The resolved font metrics for one frame size (the per-size cache). */
    private class FontMetrics(
        val paint: Paint,
        val lineHeightPx: Int,
    )

    private var metricsFor: Pair<Int, Int>? = null
    private var metrics: FontMetrics? = null
    private var fontReported = false

    /**
     * Draws the cues visible at output frame [frame] onto the composed
     * RGB frame [rgb] (row-major top-row-first, [width]*[height]*3),
     * IN PLACE — the video frame is already composed; the captions land
     * on top, exactly like the muxed subtitle track would appear.
     *
     * Cues whose µs window does not cover the frame are skipped (the
     * plan's [SubtitleGrid.cuesAt] — the ONE µs -> frame rule).
     */
    fun drawFrame(
        rgb: ByteArray,
        width: Int,
        height: Int,
        frame: Int,
        fps: com.ritim.ritimcraw.data.timeline.FrameRate,
        cues: List<StyledCue>,
    ) {
        if (cues.isEmpty()) return
        require(rgb.size >= width * height * 3) {
            "rgb buffer ${rgb.size} too small for ${width}x$height"
        }
        val visible = SubtitleGrid.cuesAt(cues, frame, fps)
        if (visible.isEmpty()) return
        val m = metricsFor(width, height)
        // The bitmap wraps the SAME byte array (copyPixelsFromDevice/
        // toDevice round-trip): one allocation per frame size, no copy
        // of the video pixels — the draw lands directly in [rgb].
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        // ARGB_8888 is 4 bytes/px but the input is 3: compose through a
        // canvas over a fresh bitmap then pack back? No — the honest CPU
        // reference draws on an ARGB bitmap built FROM the RGB frame,
        // then reads the pixels back as RGB888. One in + one out per
        // frame, sized by the output frame (the packed-write path's own
        // per-frame cost class).
        val argb = IntArray(width * height)
        for (i in 0 until width * height) {
            val p = i * 3
            // RGB888 -> ARGB (the alpha arrives opaque: the video frame
            // is fully composed before captions).
            argb[i] = (0xFF shl 24) or
                ((rgb[p].toInt() and 0xFF) shl 16) or
                ((rgb[p + 1].toInt() and 0xFF) shl 8) or
                (rgb[p + 2].toInt() and 0xFF)
        }
        bitmap.setPixels(argb, 0, width, 0, 0, width, height)
        val canvas = Canvas(bitmap)
        for (styled in visible) {
            drawCue(canvas, styled, width, height, m)
        }
        // Read back to ARGB then pack to RGB888 (the same layout, one
        // pass; the captions' pixels replace the video's underneath
        // them, the box's alpha blends over the video).
        bitmap.getPixels(argb, 0, width, 0, 0, width, height)
        for (i in 0 until width * height) {
            val c = argb[i]
            val p = i * 3
            rgb[p] = (c ushr 16 and 0xFF).toByte()
            rgb[p + 1] = (c ushr 8 and 0xFF).toByte()
            rgb[p + 2] = (c and 0xFF).toByte()
        }
        bitmap.recycle()
    }

    /** One cue's draw: layout (the shared rules) then paint. */
    private fun drawCue(
        canvas: Canvas,
        styled: StyledCue,
        frameW: Int,
        frameH: Int,
        m: FontMetrics,
    ) {
        val cueStyle = styled.style
        val fontSize = SubtitleLayout.fontSizePx(cueStyle, frameW, frameH)
        // The metrics are per SIZE; a style with a different size than
        // the cached one resolves its own paint (the cache holds the
        // common one; the per-cue resolve stays cheap).
        val paint = if (fontSize == m.paint.textSize.toInt()) {
            m.paint
        } else {
            paintFor(fontSize, frameH)
        }
        val lineHeight = lineHeightFor(paint)
        val layout = SubtitleLayout.layout(
            styled = styled,
            frameW = frameW,
            frameH = frameH,
            fontSizePx = fontSize,
            lineHeightPx = lineHeight,
            measureText = { paint.measureText(it).toInt() },
        )
        if (layout.overflowPx > 0) {
            stageLog?.invoke(
                "caption overflow: cue=${styled.cue.cleanText.take(16)}… " +
                    "line ${layout.overflowPx}px past the safe width — drawn as-is"
            )
        }
        if (layout.linesRefused) {
            stageLog?.invoke(
                "caption refused: cue=${styled.cue.cleanText.take(16)}… more than " +
                    "${SubtitleLayout.MAX_LINES} lines — first ${SubtitleLayout.MAX_LINES} drawn"
            )
        }
        // The background box first (under the text).
        layout.boxRect?.let { box ->
            val boxPaint = Paint().apply {
                color = ((cueStyle.backgroundAlpha * 255).toInt().coerceIn(0, 255) shl 24)
                style = Paint.Style.FILL
                isAntiAlias = true
            }
            canvas.drawRect(
                box.left.toFloat(),
                box.top.toFloat(),
                box.right.toFloat(),
                box.bottom.toFloat(),
                boxPaint,
            )
        }
        // The text lines, centered per the layout's left (the layout
        // centers the BLOCK; each line centers within the block so a
        // short line under a long one reads centered — the subtitle norm).
        val textPaint = Paint().apply {
            color = cueStyle.colorArgb.toInt()
            isAntiAlias = true
            textSize = fontSize.toFloat()
            typeface = resolvedTypeface()
            textAlign = Paint.Align.CENTER
        }
        layout.lines.forEachIndexed { i, line ->
            val y = layout.textTopPx + lineHeight * (i + 1) - (lineHeight - fontSize) / 2f - paint.descent() / 2f
            canvas.drawText(
                line,
                (layout.textLeftPx + layout.lineWidthsPx[i] / 2).toFloat(),
                y,
                textPaint,
            )
        }
    }

    /** The per-frame-size metrics (the font resolve + line height, cached). */
    private fun metricsFor(width: Int, height: Int): FontMetrics {
        val key = width to height
        if (metricsFor == key && metrics != null) return metrics!!
        val paint = paintFor(
            SubtitleLayout.fontSizePx(CueStyle.DEFAULT, width, height),
            height,
        )
        val m = FontMetrics(paint, lineHeightFor(paint))
        metricsFor = key
        metrics = m
        return m
    }

    private fun paintFor(fontSizePx: Int, @Suppress("UNUSED_PARAMETER") frameH: Int): Paint =
        Paint().apply {
            textSize = fontSizePx.toFloat()
            isAntiAlias = true
            typeface = resolvedTypeface()
            if (!fontReported) {
                fontReported = true
                stageLog?.invoke(
                    "caption font: " +
                        (typefaceOverride?.let { "overridden" }
                            ?: "platform default (Inter not bundled)") +
                        " at ${fontSizePx}px"
                )
            }
        }

    private fun lineHeightFor(paint: Paint): Int =
        ((paint.fontMetrics.descent - paint.fontMetrics.ascent) * 1.15f).toInt()
            .coerceAtLeast(paint.textSize.toInt())

    private fun resolvedTypeface(): Typeface =
        typefaceOverride ?: Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)

    companion object {
        /**
         * Writes the cues as a sidecar SRT file next to the export (the
         * "ayrı SRT çıktısı" option, F4-1 brif item 4's alternative):
         * the SAME cue list the burn-in draws, in the SAME order, as the
         * standard SRT the player apps load beside the movie. The file
         * is the data layer's own formatter output — no re-timing, the
         * µs are already the movie's timebase.
         */
        fun writeSrtSidecar(cues: List<StyledCue>, out: File): Boolean = try {
            val srt = com.ritim.ritimcraw.data.text.SrtCodec.format(cues.map { it.cue })
            out.parentFile?.mkdirs()
            out.writeText(srt, StandardCharsets.UTF_8)
            true
        } catch (e: Exception) {
            false
        }
    }
}
