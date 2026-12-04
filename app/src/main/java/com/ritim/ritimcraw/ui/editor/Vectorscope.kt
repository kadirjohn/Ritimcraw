package com.ritim.ritimcraw.ui.editor

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * WP 5.8 (docs/HSL_CURVES_SCOPES.md): the vectorscope — pure Kotlin compute over the published preview frame
 * (display-coded ARGB, the frame the scopes already read), drawn on a Compose Canvas.
 *
 * Signal: BT.709 Y'CbCr from the 8-bit R'G'B' codes — Cb = (B' − Y') / 1.8556, Cr = (R' − Y') / 1.5748, both in
 * −0.5..0.5; Cb runs right, Cr up, ±0.5 = the graph's rim. The frame is read on a regular grid of at most
 * [MAX_SAMPLES] pixels (low resolution, on a background dispatcher); [accumulate] writes into caller-owned
 * buffers ([Buffers]) and allocates nothing per frame.
 *
 * Graticule: the six 75 % colour targets ([TARGETS_75], small boxes) and the skin-tone line at
 * [SKIN_LINE_DEG] (the classic I-line, between red and yellow).
 */
object Vectorscope {

    const val SIZE = 128
    const val MAX_SAMPLES = 16_384
    const val SKIN_LINE_DEG = 123f

    /** A target on the Cb/Cr plane (label = the colour's initial). */
    data class Target(val label: String, val cb: Float, val cr: Float, val color: Color)

    /** One frame's density grid + its two alternating pixel buffers (UI reads one while the next fills). */
    class Buffers {
        val bins = IntArray(SIZE * SIZE)
        private val pixelsA = IntArray(SIZE * SIZE)
        private val pixelsB = IntArray(SIZE * SIZE)
        private var flip = false

        /** The pixel buffer for the NEXT render (alternates A/B). */
        fun nextPixels(): IntArray {
            flip = !flip
            return if (flip) pixelsA else pixelsB
        }
    }

    /** A rendered frame: straight ARGB [SIZE]×[SIZE] pixels; [seq] changes every render. */
    class Rendered(val pixels: IntArray, val seq: Long)

    fun cb(r: Float, g: Float, b: Float): Float = (b - luma(r, g, b)) / 1.8556f
    fun cr(r: Float, g: Float, b: Float): Float = (r - luma(r, g, b)) / 1.5748f
    private fun luma(r: Float, g: Float, b: Float): Float = 0.2126f * r + 0.7152f * g + 0.0722f * b

    /** The grid cell of a (Cb, Cr) pair, or -1 off the plane. */
    fun binOf(cb: Float, cr: Float): Int {
        val x = ((cb + 0.5f) * SIZE).toInt()
        val y = ((0.5f - cr) * SIZE).toInt()
        if (x !in 0 until SIZE || y !in 0 until SIZE) return -1
        return y * SIZE + x
    }

    /**
     * Clears [bins] and accumulates the frame's chroma into it. Returns the number of sampled pixels; an empty
     * or mismatched frame leaves the grid zeroed. Allocation-free.
     */
    fun accumulate(argb: IntArray, w: Int, h: Int, bins: IntArray, maxSamples: Int = MAX_SAMPLES): Int {
        bins.fill(0)
        if (w <= 0 || h <= 0 || argb.size < w * h || bins.size < SIZE * SIZE) return 0
        val step = max(1, sqrt((w.toLong() * h / maxSamples.coerceAtLeast(1)).toDouble()).toInt())
        var n = 0
        var y = step / 2
        while (y < h) {
            var x = step / 2
            val row = y * w
            while (x < w) {
                val c = argb[row + x]
                val r = ((c shr 16) and 0xFF) / 255f
                val g = ((c shr 8) and 0xFF) / 255f
                val b = (c and 0xFF) / 255f
                val i = binOf(cb(r, g, b), cr(r, g, b))
                if (i >= 0) bins[i]++
                n++
                x += step
            }
            y += step
        }
        return n
    }

    /** Density → pixels (the waveform's sqrt ramp as alpha, intensity floor), tinted by the cell's own chroma. */
    fun render(bins: IntArray, out: IntArray): IntArray {
        var peak = 0
        for (v in bins) if (v > peak) peak = v
        for (i in 0 until SIZE * SIZE) {
            val a = WaveformDisplay.intensity(bins[i], peak)
            if (a == 0) {
                out[i] = 0
                continue
            }
            // The cell's chroma at a mid luma, lifted toward white so the trace reads on black.
            val cbv = (i % SIZE + 0.5f) / SIZE - 0.5f
            val crv = 0.5f - (i / SIZE + 0.5f) / SIZE
            val yv = 0.7f
            val r = (yv + 1.5748f * crv).coerceIn(0f, 1f) * 0.5f + 0.5f
            val b = (yv + 1.8556f * cbv).coerceIn(0f, 1f) * 0.5f + 0.5f
            val g = ((yv - 0.2126f * r - 0.0722f * b) / 0.7152f).coerceIn(0f, 1f) * 0.5f + 0.5f
            // Straight (non-premultiplied) ARGB: Bitmap.setPixels premultiplies itself.
            out[i] = (a shl 24) or ((r * 255f).toInt() shl 16) or ((g * 255f).toInt() shl 8) or (b * 255f).toInt()
        }
        return out
    }

    /** The six 75 % targets (R, Y, G, C, B, M at code 0.75). */
    val TARGETS_75: List<Target> = listOf(
        t("R", 0.75f, 0f, 0f, Color(0xFFFF5A5A)),
        t("Y", 0.75f, 0.75f, 0f, Color(0xFFFFE15A)),
        t("G", 0f, 0.75f, 0f, Color(0xFF4FD67A)),
        t("C", 0f, 0.75f, 0.75f, Color(0xFF5AE6F0)),
        t("B", 0f, 0f, 0.75f, Color(0xFF4A8DFF)),
        t("M", 0.75f, 0f, 0.75f, Color(0xFFE65AF0)),
    )

    private fun t(l: String, r: Float, g: Float, b: Float, c: Color) = Target(l, cb(r, g, b), cr(r, g, b), c)
}

/**
 * The vectorscope graph: a square Canvas — rim circle, crosshair, the 75 % target boxes, the skin-tone line and
 * the density image. [rendered] null = the empty graticule. The bitmap is one reused [Vectorscope.SIZE]² buffer
 * (setPixels per draw), never a per-frame allocation.
 */
@Composable
internal fun VectorscopeGraph(rendered: Vectorscope.Rendered?, modifier: Modifier = Modifier) {
    val bitmap = remember { Bitmap.createBitmap(Vectorscope.SIZE, Vectorscope.SIZE, Bitmap.Config.ARGB_8888) }
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    Canvas(modifier.aspectRatio(1f)) {
        val side = size.minDimension
        val left = (size.width - side) / 2f
        val top = (size.height - side) / 2f
        val c = Offset(left + side / 2f, top + side / 2f)
        val rim = side / 2f
        drawCircle(Color.Black.copy(alpha = 0.55f), radius = rim, center = c)
        val grid = Color.White.copy(alpha = 0.22f)
        drawCircle(grid, radius = rim - 0.5f, center = c, style = Stroke(1f))
        drawLine(grid, Offset(c.x - rim, c.y), Offset(c.x + rim, c.y), 1f)
        drawLine(grid, Offset(c.x, c.y - rim), Offset(c.x, c.y + rim), 1f)
        if (rendered != null) {
            bitmap.setPixels(rendered.pixels, 0, Vectorscope.SIZE, 0, 0, Vectorscope.SIZE, Vectorscope.SIZE)
            drawImage(
                image,
                srcOffset = IntOffset.Zero,
                srcSize = IntSize(Vectorscope.SIZE, Vectorscope.SIZE),
                dstOffset = IntOffset(left.toInt(), top.toInt()),
                dstSize = IntSize(side.toInt(), side.toInt()),
            )
        }
        // Skin-tone line (from the centre to the rim).
        val a = Math.toRadians(Vectorscope.SKIN_LINE_DEG.toDouble())
        drawLine(
            Color(0xFFF2C29B).copy(alpha = 0.7f),
            c,
            Offset(c.x + rim * cos(a).toFloat(), c.y - rim * sin(a).toFloat()),
            1f,
        )
        // The 75 % targets: small boxes.
        val box = max(4f, side * 0.06f)
        for (t in Vectorscope.TARGETS_75) {
            val p = Offset(c.x + t.cb * 2f * rim, c.y - t.cr * 2f * rim)
            drawRect(
                t.color.copy(alpha = 0.85f),
                topLeft = Offset(p.x - box / 2f, p.y - box / 2f),
                size = Size(box, box),
                style = Stroke(1f),
            )
        }
    }
}
