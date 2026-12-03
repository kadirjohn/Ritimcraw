package com.ritim.ritimcraw.data.timeline

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * WP 1.2: the layered composite's blend modes. [code] is the wire to the native
 * compositor (rc::BlendMode) and the shaders' uMode; never renumber. WP 3.1 maps
 * the model's [BlendMode] onto these.
 */
enum class CompositeMode(val code: Int) {
    NORMAL(0), ADD(1), MULTIPLY(2), SCREEN(3), OVERLAY(4), SOFT_LIGHT(5), DIFFERENCE(6), LUMINOSITY(7),
}

/**
 * The native rc::Placement: [CanvasPlacement]'s canvasToSource already in OUTPUT
 * canvas pixels (the preview-tier scale folded into the matrix), the source clip
 * and the buffer size it was made for.
 */
class CompositorPlacement(
    /** canvasToSource, a b c d e f (x' = a*x + b*y + c, y' = d*x + e*y + f). */
    val a: Double, val b: Double, val c: Double,
    val d: Double, val e: Double, val f: Double,
    val clip: PixelRect,
    val srcW: Int,
    val srcH: Int,
) {
    /** The JNI layout: [row-major 3x3 (9), clipL, clipT, clipR, clipB, srcW, srcH]. */
    fun toFloatArray(): FloatArray = floatArrayOf(
        a.toFloat(), b.toFloat(), c.toFloat(),
        d.toFloat(), e.toFloat(), f.toFloat(),
        0f, 0f, 1f,
        clip.left.toFloat(), clip.top.toFloat(), clip.right.toFloat(), clip.bottom.toFloat(),
        srcW.toFloat(), srcH.toFloat(),
    )

    companion object {
        /** [p] sampled onto an [outW] x [outH] canvas (CanvasCompositor's kx/ky rescale, folded). */
        fun from(p: CanvasPlacement, outW: Int, outH: Int): CompositorPlacement {
            val kx = p.canvasWidth / outW
            val ky = p.canvasHeight / outH
            val m = p.canvasToSource
            return CompositorPlacement(
                m.a * kx, m.b * ky, m.c, m.d * kx, m.e * ky, m.f,
                p.sourceClip, p.bufferWidth, p.bufferHeight,
            )
        }
    }
}

/**
 * WP 1.2: the CPU reference twin of the native TimelineCompositor
 * (app/src/main/cpp/gles/TimelineCompositor.cpp + CompositorShaders.h): the
 * same passes and the same math in double precision, for small frames (tests,
 * the GpuParity compositorParity case). Not a production path.
 *
 * Canvas = premultiplied DWG-linear RGBA, row-major, row 0 first.
 *  - sample: [CanvasCompositor.composeWorking16]'s map / clip test / span clamp /
 *    tap order, bilinear on the Working16 CODES, then code -> DI -> DWG linear;
 *    outside the clip alpha 0 (the layer below shows through).
 *  - mix (CROSSFADE, the frame-blend pair): premultiplied linear lerp.
 *  - composite: Normal = premultiplied source-over; Add in scene linear; the
 *    artistic modes are W3C formulas on DI-log codes clamped to 0..1 (blendSpace
 *    "di-log-v1"), Luminosity with the DWG Y row:
 *    c_o = (1 - a_s) c_b + a_s (1 - a_b) C_s + a_s a_b B(C_b, C_s).
 *  - read: DI encode -> ProjectStage.h's encodeWorkingDi16.
 */
object LayerCompositorRef {

    /**
     * DI-log (Intermediate log): core/src/Color.cpp's pinned constants and ProjectStage.h's
     * Working16 span. CompositorShadersTest asserts these against both C++ sources and the
     * shader literals, so the three copies cannot drift.
     */
    object DiLog {
        const val A = 0.0075
        const val B = 7.0
        const val C = 0.07329248
        const val M = 10.44426855
        const val LIN_CUT = 0.00262409
        const val LOG_CUT = 0.02740668
        const val WORKING_DI_MIN = -0.25
        const val WORKING_DI_MAX = 1.75

        fun encode(x: Double): Double = if (x <= LIN_CUT) x * M else C * (log2(x + A) + B)
        fun decode(c: Double): Double = if (c <= LOG_CUT) c / M else 2.0.pow(c / C - B) - A

        fun codeToDi(code: Double): Double = WORKING_DI_MIN + code * ((WORKING_DI_MAX - WORKING_DI_MIN) / 65535.0)

        /** encodeWorkingDi16: NaN -> the code of linear 0. */
        fun workingCode(di: Double): Int {
            if (di.isNaN()) return workingCode(encode(0.0))
            val c = (di - WORKING_DI_MIN) / (WORKING_DI_MAX - WORKING_DI_MIN) * 65535.0 + 0.5
            if (!(c > 0.0)) return 0
            if (c >= 65535.0) return 65535
            return c.toInt()
        }

        private fun log2(v: Double) = ln(v) / ln(2.0)
    }

    /** The DWG -> XYZ Y row (Color.cpp kMDwgToXyz): "Luminosity (DWG)". */
    val DWG_Y = doubleArrayOf(0.27411851, 0.87363190, -0.14775041)

    class Canvas(val width: Int, val height: Int) {
        /** Premultiplied DWG linear RGBA, 4 per pixel. */
        val rgba = DoubleArray(width * height * 4)
    }

    /** One Working16 source frame and where it goes. */
    class Source(val codes: ShortArray, val width: Int, val height: Int, val placement: CompositorPlacement)

    fun begin(width: Int, height: Int, bgLinear: DoubleArray): Canvas {
        val cv = Canvas(width, height)
        for (i in 0 until width * height) {
            cv.rgba[i * 4] = bgLinear[0]
            cv.rgba[i * 4 + 1] = bgLinear[1]
            cv.rgba[i * 4 + 2] = bgLinear[2]
            cv.rgba[i * 4 + 3] = 1.0
        }
        return cv
    }

    fun drawLayer(cv: Canvas, src: Source, opacity: Double, mode: CompositeMode) =
        composite(cv, sample(src, cv.width, cv.height), opacity, mode)

    /** CROSSFADE (the full catalog's twin is [TransitionRef]). A null side is black. */
    fun drawTransition(cv: Canvas, a: Source?, b: Source?, p: Double, opacity: Double, mode: CompositeMode) =
        composite(cv, mix(sampleOrBlack(a, cv), sampleOrBlack(b, cv), p), opacity, mode)

    /** F3 frame blend: (1 - w) * A + w * B in linear, both through one placement. */
    fun drawBlendPair(cv: Canvas, a: Source, b: Source, w: Double, opacity: Double, mode: CompositeMode) =
        composite(cv, mix(sample(a, cv.width, cv.height), sample(b, cv.width, cv.height), w), opacity, mode)

    fun readWorking16(cv: Canvas): ShortArray {
        val out = ShortArray(cv.width * cv.height * 3)
        for (i in 0 until cv.width * cv.height) {
            for (ch in 0 until 3) {
                out[i * 3 + ch] = DiLog.workingCode(DiLog.encode(cv.rgba[i * 4 + ch])).toShort()
            }
        }
        return out
    }

    private fun sampleOrBlack(s: Source?, cv: Canvas): DoubleArray {
        if (s != null) return sample(s, cv.width, cv.height)
        val out = DoubleArray(cv.width * cv.height * 4)
        for (i in 0 until cv.width * cv.height) out[i * 4 + 3] = 1.0
        return out
    }

    /** LAYER_SAMPLE: premultiplied DWG linear RGBA of [src] on an [outW] x [outH] canvas. */
    fun sample(src: Source, outW: Int, outH: Int): DoubleArray {
        val pl = src.placement
        require(pl.srcW == src.width && pl.srcH == src.height) { "placement made for another frame size" }
        val out = DoubleArray(outW * outH * 4)
        val clip = pl.clip
        val xFirst = max(0, floor(clip.left).toInt())
        val xLast = min(src.width - 1, ceil(clip.right).toInt() - 1)
        val yFirst = max(0, floor(clip.top).toInt())
        val yLast = min(src.height - 1, ceil(clip.bottom).toInt() - 1)
        val stride = src.width * 3
        for (y in 0 until outH) {
            val cy = y + 0.5
            for (x in 0 until outW) {
                val cx = x + 0.5
                val sx = pl.a * cx + pl.b * cy + pl.c
                val sy = pl.d * cx + pl.e * cy + pl.f
                val o = (y * outW + x) * 4
                if (xFirst > xLast || yFirst > yLast ||
                    sx < clip.left || sx >= clip.right || sy < clip.top || sy >= clip.bottom
                ) {
                    continue // transparent: rgba stays 0
                }
                val fx = (sx - 0.5).coerceIn(xFirst.toDouble(), xLast.toDouble())
                val fy = (sy - 0.5).coerceIn(yFirst.toDouble(), yLast.toDouble())
                val x0 = floor(fx).toInt()
                val y0 = floor(fy).toInt()
                val x1 = if (x0 + 1 <= xLast) x0 + 1 else x0
                val y1 = if (y0 + 1 <= yLast) y0 + 1 else y0
                val ax = fx - x0
                val ay = fy - y0
                for (ch in 0 until 3) {
                    val v00 = (src.codes[y0 * stride + x0 * 3 + ch].toInt() and 0xFFFF).toDouble()
                    val v01 = (src.codes[y0 * stride + x1 * 3 + ch].toInt() and 0xFFFF).toDouble()
                    val v10 = (src.codes[y1 * stride + x0 * 3 + ch].toInt() and 0xFFFF).toDouble()
                    val v11 = (src.codes[y1 * stride + x1 * 3 + ch].toInt() and 0xFFFF).toDouble()
                    val top = v00 + (v01 - v00) * ax
                    val bot = v10 + (v11 - v10) * ax
                    out[o + ch] = DiLog.decode(DiLog.codeToDi(top + (bot - top) * ay))
                }
                out[o + 3] = 1.0
            }
        }
        return out
    }

    /** TRANSITION (CROSSFADE): premultiplied linear lerp a -> b by [p]. */
    fun mix(a: DoubleArray, b: DoubleArray, p: Double): DoubleArray =
        DoubleArray(a.size) { i -> a[i] + (b[i] - a[i]) * p }

    /** BLEND: [layer] over the canvas with [opacity] (clamped 0..1) and [mode]. */
    fun composite(cv: Canvas, layer: DoubleArray, opacity: Double, mode: CompositeMode) {
        val op = opacity.coerceIn(0.0, 1.0)
        val dst = cv.rgba
        val sc = DoubleArray(3)
        val bc = DoubleArray(3)
        val mixed = DoubleArray(3)
        for (i in 0 until cv.width * cv.height) {
            val o = i * 4
            val sa = layer[o + 3] * op
            if (sa <= 0.0) continue
            val ba = dst[o + 3]
            if (mode == CompositeMode.NORMAL) {
                for (ch in 0 until 3) dst[o + ch] = layer[o + ch] * op + (1.0 - sa) * dst[o + ch]
                dst[o + 3] = sa + (1.0 - sa) * ba
                continue
            }
            for (ch in 0 until 3) {
                sc[ch] = layer[o + ch] * op / sa
                bc[ch] = if (ba > 0.0) dst[o + ch] / ba else 0.0
            }
            if (mode == CompositeMode.ADD) {
                for (ch in 0 until 3) mixed[ch] = bc[ch] + sc[ch]
            } else {
                val lb = DoubleArray(3) { DiLog.encode(bc[it]).coerceIn(0.0, 1.0) }
                val ls = DoubleArray(3) { DiLog.encode(sc[it]).coerceIn(0.0, 1.0) }
                val bl = blendLog(mode, lb, ls)
                for (ch in 0 until 3) mixed[ch] = DiLog.decode(bl[ch])
            }
            for (ch in 0 until 3) {
                dst[o + ch] = (1.0 - sa) * dst[o + ch] + sa * (1.0 - ba) * sc[ch] + sa * ba * mixed[ch]
            }
            dst[o + 3] = sa + (1.0 - sa) * ba
        }
    }

    /** W3C separable / Luminosity formulas on DI-log codes (0..1). */
    fun blendLog(mode: CompositeMode, cb: DoubleArray, cs: DoubleArray): DoubleArray {
        if (mode == CompositeMode.LUMINOSITY) {
            val d = lum(cs) - lum(cb)
            return clipColor(DoubleArray(3) { cb[it] + d })
        }
        return DoubleArray(3) { blendCh(mode, cb[it], cs[it]) }
    }

    private fun blendCh(mode: CompositeMode, cb: Double, cs: Double): Double = when (mode) {
        CompositeMode.MULTIPLY -> cb * cs
        CompositeMode.SCREEN -> cb + cs - cb * cs
        CompositeMode.OVERLAY -> if (cb <= 0.5) 2.0 * cb * cs else 1.0 - 2.0 * (1.0 - cb) * (1.0 - cs)
        CompositeMode.SOFT_LIGHT -> if (cs <= 0.5) {
            cb - (1.0 - 2.0 * cs) * cb * (1.0 - cb)
        } else {
            val dd = if (cb <= 0.25) ((16.0 * cb - 12.0) * cb + 4.0) * cb else sqrt(cb)
            cb + (2.0 * cs - 1.0) * (dd - cb)
        }
        CompositeMode.DIFFERENCE -> abs(cb - cs)
        else -> error("not a separable DI-log mode: $mode")
    }

    private fun lum(c: DoubleArray) = DWG_Y[0] * c[0] + DWG_Y[1] * c[1] + DWG_Y[2] * c[2]

    private fun clipColor(c: DoubleArray): DoubleArray {
        val l = lum(c)
        val n = min(min(c[0], c[1]), c[2])
        val x = max(max(c[0], c[1]), c[2])
        var r = c
        if (n < 0.0) r = DoubleArray(3) { l + (r[it] - l) * l / (l - n) }
        if (x > 1.0) r = DoubleArray(3) { l + (r[it] - l) * (1.0 - l) / (x - l) }
        return r
    }
}
