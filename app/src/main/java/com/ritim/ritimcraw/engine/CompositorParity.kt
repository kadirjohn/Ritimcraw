package com.ritim.ritimcraw.engine

import com.ritim.ritimcraw.data.timeline.Affine2D
import com.ritim.ritimcraw.data.timeline.CompositeMode
import com.ritim.ritimcraw.data.timeline.CompositorPlacement
import com.ritim.ritimcraw.data.timeline.LayerCompositorRef
import com.ritim.ritimcraw.data.timeline.PixelRect
import com.ritim.ritimcraw.data.timeline.TransitionType
import kotlin.math.abs

/**
 * WP 1.2: the GpuParity harness's compositorParity case — one fixed small scene
 * (a 48 x 32 canvas, three Working16 sources, every pass kind: placed layers with
 * opacity, a rotated layer, the linear Add and DI-log artistic modes, the frame-blend
 * pair and a CROSSFADE to black) composed by the native [NativeCompositor] and by the
 * CPU twin [LayerCompositorRef], compared in the Working16 code domain. The C++ side
 * reports nothing here: Kotlin drives both and owns the numbers; the verdict is
 * [GpuParityRules.runtimeVerdict] (max 1 LSB). Runs on a device only (the Measure
 * block, PreviewMetrics leg 4e); the scene and the compare are pure.
 */
object CompositorParity {

    const val WIDTH = 48
    const val HEIGHT = 32

    private val BG = doubleArrayOf(0.02, 0.03, 0.04)

    /** A deterministic Working16 gradient (codes spread over the DI span's useful range). */
    fun gradient(w: Int, h: Int, seed: Int): ShortArray {
        val out = ShortArray(w * h * 3)
        for (y in 0 until h) for (x in 0 until w) for (ch in 0 until 3) {
            val v = 12000 + ((x * (37 + 11 * ch) + y * (53 + 7 * seed) + 977 * seed + 3001 * ch) % 30000)
            out[(y * w + x) * 3 + ch] = v.toShort()
        }
        return out
    }

    private fun placement(canvasToSource: Affine2D, w: Int, h: Int) = CompositorPlacement(
        canvasToSource.a, canvasToSource.b, canvasToSource.c,
        canvasToSource.d, canvasToSource.e, canvasToSource.f,
        PixelRect(0.0, 0.0, w.toDouble(), h.toDouble()), w, h,
    )

    /** The scene's sources: (codes, w, h, placement). Slots 0..2. */
    fun sources(): List<LayerCompositorRef.Source> {
        val s0 = gradient(40, 24, 0)
        val s1 = gradient(16, 16, 1)
        val s2 = gradient(40, 24, 2)
        // Source 0/2: 40x24 scaled up to fill the 48x32 canvas.
        val fill = Affine2D.scale(48.0 / 40.0, 32.0 / 24.0).inverse()
        // Source 1: 16x16 rotated 30 degrees around the canvas point (30, 14), scaled 1.25.
        val rot = Affine2D.translate(-8.0, -8.0)
            .then(Affine2D.scale(1.25, 1.25))
            .then(Affine2D.rotate(30.0))
            .then(Affine2D.translate(30.0, 14.0))
            .inverse()
        return listOf(
            LayerCompositorRef.Source(s0, 40, 24, placement(fill, 40, 24)),
            LayerCompositorRef.Source(s1, 16, 16, placement(rot, 16, 16)),
            LayerCompositorRef.Source(s2, 40, 24, placement(fill, 40, 24)),
        )
    }

    /** The CPU twin's frame for the scene. */
    fun reference(): ShortArray {
        val src = sources()
        val cv = LayerCompositorRef.begin(WIDTH, HEIGHT, BG)
        LayerCompositorRef.drawLayer(cv, src[0], 1.0, CompositeMode.NORMAL)
        LayerCompositorRef.drawLayer(cv, src[1], 0.5, CompositeMode.SCREEN)
        LayerCompositorRef.drawBlendPair(cv, src[0], src[2], 0.25, 0.6, CompositeMode.ADD)
        LayerCompositorRef.drawLayer(cv, src[1], 0.8, CompositeMode.LUMINOSITY)
        LayerCompositorRef.drawLayer(cv, src[2], 0.7, CompositeMode.SOFT_LIGHT)
        LayerCompositorRef.drawTransition(cv, src[1], null, 0.3, 1.0, CompositeMode.NORMAL)
        return LayerCompositorRef.readWorking16(cv)
    }

    /** The same scene through the native compositor (calling thread; RGBA32F required). */
    fun gpu(): ShortArray {
        val src = sources()
        NativeCompositor.create(WIDTH, HEIGHT, src.size, preferFloat32 = true).use { c ->
            check(c.float32) { "RGBA32F accumulation unavailable (parity needs it)" }
            src.forEachIndexed { i, s -> c.upload(i, s.codes, s.width, s.height) }
            c.begin(floatArrayOf(BG[0].toFloat(), BG[1].toFloat(), BG[2].toFloat()))
            c.drawLayer(0, src[0].placement, 1f, CompositeMode.NORMAL)
            c.drawLayer(1, src[1].placement, 0.5f, CompositeMode.SCREEN)
            c.drawBlendPair(0, 2, 0.25f, src[0].placement, 0.6f, CompositeMode.ADD)
            c.drawLayer(1, src[1].placement, 0.8f, CompositeMode.LUMINOSITY)
            c.drawLayer(2, src[2].placement, 0.7f, CompositeMode.SOFT_LIGHT)
            c.drawTransition(TransitionType.CROSSFADE, 0.3f, 1, src[1].placement, -1, null, 1f, CompositeMode.NORMAL)
            val out = ShortArray(WIDTH * HEIGHT * 3)
            c.readWorking16(out)
            return out
        }
    }

    /** Working16 compare: [ran=1, maxDiffLsb, mismatchCount, samples]. */
    fun compare(gpu: ShortArray, ref: ShortArray): GlesParityResult {
        require(gpu.size == ref.size) { "size mismatch ${gpu.size} vs ${ref.size}" }
        var maxDiff = 0
        var mismatch = 0L
        for (i in gpu.indices) {
            val d = abs((gpu[i].toInt() and 0xFFFF) - (ref[i].toInt() and 0xFFFF))
            if (d != 0) mismatch++
            if (d > maxDiff) maxDiff = d
        }
        return GlesParityResult(ran = true, maxDiffLsb = maxDiff, mismatchCount = mismatch, samples = gpu.size.toLong())
    }

    /** Measure-leg entry: never throws for a GPU failure (ran = false + the detail instead). */
    fun run(): Pair<GlesParityResult, String?> = try {
        compare(gpu(), reference()) to null
    } catch (e: IllegalStateException) {
        GlesParityResult(ran = false, maxDiffLsb = 0, mismatchCount = 0, samples = 0) to e.message
    }
}
