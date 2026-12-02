package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.RotationState
import com.ritim.ritimcraw.export.RgbScale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.floor
import kotlin.random.Random

/**
 * WP 3.3: the CPU canvas sampler — black outside the clip, crop edges that
 * never bleed, the default transform agreeing with the legacy rotate +
 * aspect-fill pair, and the GL pass (GlesShaderSources.CANVAS_TRANSFORM,
 * transcribed below with FLOAT math) agreeing with the CPU twin.
 */
class CanvasCompositorTest {

    private fun noise(w: Int, h: Int, seed: Int): ByteArray {
        val r = Random(seed)
        return ByteArray(w * h * 3) { r.nextInt(256).toByte() }
    }

    private fun solid(w: Int, h: Int, r: Int, g: Int, b: Int) = ByteArray(w * h * 3) { i ->
        when (i % 3) { 0 -> r; 1 -> g; else -> b }.toByte()
    }

    private fun compose(src: ByteArray, w: Int, h: Int, t: ClipTransform, outW: Int, outH: Int, deg: Int = 0): ByteArray {
        val p = TransformMath.place(
            t, SourceFrame(w, h, SourceOrientation.IDENTITY, SourceOrientation.fromDegrees(deg)),
            outW.toDouble(), outH.toDouble(),
        )
        val out = ByteArray(outW * outH * 3) { 77 }
        CanvasCompositor.composeRgb888(src, w, h, p, out, outW, outH)
        return out
    }

    private fun maxDiff(a: ByteArray, b: ByteArray): Int {
        assertEquals(a.size, b.size)
        var m = 0
        for (i in a.indices) m = maxOf(m, abs((a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)))
        return m
    }

    @Test
    fun default_transform_through_the_compositor_matches_the_legacy_pair() {
        // The exporter never takes this path for the default (it keeps the
        // byte-exact seam), but the general sampler must agree with it: the
        // SAME sample points, at most 1 LSB of float rounding apart.
        var exact = 0
        var total = 0
        for ((w, h, outW, outH) in listOf(
            listOf(40, 30, 32, 18), listOf(30, 40, 32, 18), listOf(64, 36, 48, 27),
            listOf(17, 9, 8, 8), listOf(6, 4, 4, 4), listOf(20, 20, 50, 30),
        )) {
            for (deg in listOf(0, 90, 180, 270)) {
                val src = noise(w, h, w * 31 + h + deg)
                val up = RotationState.rotateRgb888(src, w, h, deg)
                val legacy = RgbScale.aspectFill(up.rgb, up.width, up.height, outW, outH)
                val general = compose(src, w, h, ClipTransform.DEFAULT, outW, outH, deg)
                assertTrue("w=$w h=$h deg=$deg", maxDiff(legacy, general) <= 1)
                for (i in legacy.indices) if (legacy[i] == general[i]) exact++
                total += legacy.size
            }
        }
        // Agreement is overwhelmingly exact; the rare 1 LSB is rounding.
        assertTrue("exact $exact of $total", exact >= total * 0.98)
    }

    @Test
    fun fit_letterboxes_with_black_and_keeps_the_picture() {
        // A 2:1 gray source into a 1:1 canvas: rows above/below are black.
        val out = compose(solid(20, 10, 200, 100, 50), 20, 10, ClipTransform(mode = ClipTransform.Mode.FIT), 10, 10)
        for (y in 0 until 10) for (x in 0 until 10) {
            val i = (y * 10 + x) * 3
            val inside = y in 3..6 // content rows 2.5..7.5
            if (y <= 1 || y >= 8) assertEquals("bar ($x,$y)", 0, out[i].toInt())
            if (inside) assertEquals("pic ($x,$y)", 200, out[i].toInt() and 0xFF)
        }
    }

    @Test
    fun custom_zoom_out_leaves_the_uncovered_canvas_black() {
        val t = ClipTransform(mode = ClipTransform.Mode.CUSTOM, scale = 0.5)
        val out = compose(solid(8, 8, 255, 255, 255), 8, 8, t, 8, 8)
        assertEquals(0, out[0].toInt()) // corner: outside the content
        assertEquals(255, out[(4 * 8 + 4) * 3].toInt() and 0xFF) // center: content
    }

    @Test
    fun crop_edge_never_bleeds_the_cropped_away_pixels() {
        // Left half red, right half blue; crop the right half and upscale it
        // 4x: not one red-tinted pixel may appear (clamp to the clip span).
        val w = 8
        val h = 4
        val src = ByteArray(w * h * 3)
        for (y in 0 until h) for (x in 0 until w) {
            val i = (y * w + x) * 3
            if (x < 4) src[i] = 255.toByte() else src[i + 2] = 255.toByte()
        }
        val t = ClipTransform(mode = ClipTransform.Mode.FIT, crop = NormRect(0.5, 0.0, 0.5, 1.0))
        val out = compose(src, w, h, t, 16, 16)
        for (i in out.indices step 3) assertEquals("red at ${i / 3}", 0, out[i].toInt())
    }

    @Test
    fun a_placement_for_a_larger_canvas_rescales_to_the_output() {
        // The preview-size placement used on a smaller buffer: same picture.
        val src = noise(12, 8, 5)
        val t = ClipTransform(mode = ClipTransform.Mode.CUSTOM, rotationDeg = 30.0, scale = 1.3)
        val frame = SourceFrame(12, 8, SourceOrientation.IDENTITY, SourceOrientation.IDENTITY)
        val big = TransformMath.place(t, frame, 32.0, 18.0)
        val small = TransformMath.place(t, frame, 16.0, 9.0)
        val a = ByteArray(16 * 9 * 3)
        val b = ByteArray(16 * 9 * 3)
        CanvasCompositor.composeRgb888(src, 12, 8, big, a, 16, 9)
        CanvasCompositor.composeRgb888(src, 12, 8, small, b, 16, 9)
        assertTrue(maxDiff(a, b) <= 1)
    }

    /**
     * GlesShaderSources.CANVAS_TRANSFORM transcribed verbatim with FLOAT
     * math (the shader's precision), the uniforms packed exactly as the
     * caller uploads them (Affine2D.toRowMajor3x3, the clip, the span).
     * The GPU writes a float the target quantizes by rounding; the CPU twin
     * truncates like RgbScale — so the two agree within 1 LSB.
     */
    private fun glTwin(src: ByteArray, w: Int, p: CanvasPlacement, outW: Int, outH: Int): ByteArray {
        val m = FloatArray(9)
        p.canvasToSource.toRowMajor3x3(m)
        val clip = p.sourceClip
        val uClip = floatArrayOf(clip.left.toFloat(), clip.top.toFloat(), clip.right.toFloat(), clip.bottom.toFloat())
        val xs = TransformMath.pixelSpan(clip.left, clip.right, p.bufferWidth)
        val ys = TransformMath.pixelSpan(clip.top, clip.bottom, p.bufferHeight)
        val uSpan = intArrayOf(xs.first, ys.first, xs.last, ys.last)
        val out = ByteArray(outW * outH * 3)
        for (gy in 0 until outH) for (gx in 0 until outW) {
            val fcx = gx + 0.5f
            val fcy = gy + 0.5f
            val px = m[0] * fcx + m[1] * fcy + m[2]
            val py = m[3] * fcx + m[4] * fcy + m[5]
            val o = (gy * outW + gx) * 3
            if (uSpan[0] > uSpan[2] || uSpan[1] > uSpan[3] ||
                px < uClip[0] || px >= uClip[2] || py < uClip[1] || py >= uClip[3]
            ) continue // black
            val fx = (px - 0.5f).coerceIn(uSpan[0].toFloat(), uSpan[2].toFloat())
            val fy = (py - 0.5f).coerceIn(uSpan[1].toFloat(), uSpan[3].toFloat())
            val x0 = floor(fx).toInt()
            val y0 = floor(fy).toInt()
            val x1 = if (x0 + 1 <= uSpan[2]) x0 + 1 else x0
            val y1 = if (y0 + 1 <= uSpan[3]) y0 + 1 else y0
            val ax = fx - x0
            val ay = fy - y0
            for (c in 0 until 3) {
                fun t(x: Int, y: Int) = (src[(y * w + x) * 3 + c].toInt() and 0xFF) / 255f
                val top = t(x0, y0) + (t(x1, y0) - t(x0, y0)) * ax
                val bot = t(x0, y1) + (t(x1, y1) - t(x0, y1)) * ax
                val v = top + (bot - top) * ay
                out[o + c] = Math.round(v * 255f).coerceIn(0, 255).toByte()
            }
        }
        return out
    }

    @Test
    fun gl_pass_transcription_agrees_with_the_cpu_twin() {
        val cases = listOf(
            ClipTransform.DEFAULT,
            ClipTransform(mode = ClipTransform.Mode.FIT, rotationDeg = 17.0),
            ClipTransform(mode = ClipTransform.Mode.CUSTOM, scale = 1.8, anchor = NormPoint(0.3, 0.7), position = NormPoint(0.1, 0.0), flipX = true),
            ClipTransform(crop = NormRect(0.2, 0.1, 0.5, 0.6), sourceOrientation = SourceOrientation(3, true)),
        )
        for ((n, t) in cases.withIndex()) {
            val w = 24
            val h = 16
            val src = noise(w, h, 100 + n)
            val p = TransformMath.place(t, SourceFrame(w, h, SourceOrientation.IDENTITY, SourceOrientation.fromDegrees(90)), 20.0, 12.0)
            val cpu = ByteArray(20 * 12 * 3)
            CanvasCompositor.composeRgb888(src, w, h, p, cpu, 20, 12)
            val gl = glTwin(src, w, p, 20, 12)
            assertTrue("case $n", maxDiff(cpu, gl) <= 1)
        }
    }
}
