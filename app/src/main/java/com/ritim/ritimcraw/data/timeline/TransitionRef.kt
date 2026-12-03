package com.ritim.ritimcraw.data.timeline

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * WP 2.2: the CPU reference twin of the native transition catalog
 * (app/src/main/cpp/gles/TransitionShaders.h + TimelineCompositor::drawTransition),
 * double precision, small frames only (tests, the GpuParity transition case).
 *
 * MIX, MASK and MOTION families are pixel-complete. HEAVY (BLUR_DISSOLVE, WHIP_PAN_*)
 * is twinned only in its per-frame numbers — the radii, the pyramid level pick and
 * weights, the whip offset / length and tap positions ([blurRadii], [blurLevels],
 * [whip], [whipTaps]) — not in pixels (plan WP 2.2).
 *
 * Frames are [LayerCompositorRef] canvases: premultiplied DWG linear RGBA, row 0 first;
 * uv = (pixel + 0.5) / canvas, y down. A null side is opaque black.
 */
object TransitionRef {

    /** The native rc::TransitionKind code (the shaders' uType); never renumber. */
    fun code(t: TransitionType): Int = when (t) {
        TransitionType.CROSSFADE -> 0
        TransitionType.DIP_BLACK -> 1
        TransitionType.DIP_WHITE -> 2
        TransitionType.ADDITIVE_DISSOLVE -> 3
        TransitionType.FLASH -> 4
        TransitionType.WIPE_LEFT -> 5
        TransitionType.WIPE_RIGHT -> 6
        TransitionType.WIPE_UP -> 7
        TransitionType.WIPE_DOWN -> 8
        TransitionType.PUSH_LEFT -> 9
        TransitionType.PUSH_RIGHT -> 10
        TransitionType.PUSH_UP -> 11
        TransitionType.PUSH_DOWN -> 12
        TransitionType.IRIS_OPEN -> 13
        TransitionType.IRIS_CLOSE -> 14
        TransitionType.LUMA_WIPE -> 15
        TransitionType.BLUR_DISSOLVE -> 16
        TransitionType.WHIP_PAN_LEFT -> 17
        TransitionType.WHIP_PAN_RIGHT -> 18
    }

    /**
     * The JNI layout of [TransitionParams] (jni_compositor.cpp -> rc::TransitionParams):
     * [softness, intensity, radiusFraction, blurLengthFraction, logSpace, lumaFromIncoming, invert, 0].
     */
    fun packParams(p: TransitionParams): FloatArray = floatArrayOf(
        p.softness, p.intensity, p.radiusFraction, p.blurLengthFraction,
        if (p.mixSpace == MixSpace.LOG) 1f else 0f,
        if (p.lumaFromIncoming) 1f else 0f,
        if (p.invert) 1f else 0f,
        0f,
    )

    /** The edge / picture motion direction (y down): RIGHT (1, 0), LEFT (-1, 0), DOWN (0, 1), UP (0, -1). */
    fun direction(t: TransitionType): DoubleArray = when (t) {
        TransitionType.WIPE_LEFT, TransitionType.PUSH_LEFT, TransitionType.WHIP_PAN_LEFT -> doubleArrayOf(-1.0, 0.0)
        TransitionType.WIPE_RIGHT, TransitionType.PUSH_RIGHT, TransitionType.WHIP_PAN_RIGHT -> doubleArrayOf(1.0, 0.0)
        TransitionType.WIPE_UP, TransitionType.PUSH_UP -> doubleArrayOf(0.0, -1.0)
        TransitionType.WIPE_DOWN, TransitionType.PUSH_DOWN -> doubleArrayOf(0.0, 1.0)
        else -> doubleArrayOf(0.0, 0.0)
    }

    /** The smallest edge softness (a zero-width smoothstep is undefined in GLSL). */
    const val MIN_SOFTNESS = 0.0001

    // ---- drawTransition twin -----------------------------------------------------------

    /**
     * The whole drawTransition: sample A and B (PUSH through shifted placements), the
     * catalog pass, then the layer composite onto [cv]. HEAVY types throw (not twinned).
     */
    fun draw(
        cv: LayerCompositorRef.Canvas,
        type: TransitionType,
        p: Double,
        a: LayerCompositorRef.Source?,
        b: LayerCompositorRef.Source?,
        params: TransitionParams,
        opacity: Double,
        mode: CompositeMode,
    ) = LayerCompositorRef.composite(cv, frame(type, p, a, b, cv.width, cv.height, params), opacity, mode)

    /** The transition layer (premultiplied DWG linear RGBA) for [type] at eased progress [p]. */
    fun frame(
        type: TransitionType,
        p: Double,
        a: LayerCompositorRef.Source?,
        b: LayerCompositorRef.Source?,
        w: Int,
        h: Int,
        params: TransitionParams,
    ): DoubleArray {
        val pc = p.coerceIn(0.0, 1.0)
        return when (type.family) {
            TransitionType.Family.MOTION -> {
                val d = direction(type)
                val sa = a?.let { shift(it, -d[0] * pc * w, -d[1] * pc * h) }
                val sb = b?.let { shift(it, d[0] * (1.0 - pc) * w, d[1] * (1.0 - pc) * h) }
                push(type, pc, side(sa, w, h), side(sb, w, h), w, h)
            }
            TransitionType.Family.MIX -> mix(type, pc, side(a, w, h), side(b, w, h), params)
            TransitionType.Family.MASK -> mask(type, pc, side(a, w, h), side(b, w, h), w, h, params)
            TransitionType.Family.HEAVY ->
                throw UnsupportedOperationException("$type pixels are not twinned (levels / weights only)")
        }
    }

    /** A sampled side, or opaque black. */
    fun side(s: LayerCompositorRef.Source?, w: Int, h: Int): DoubleArray {
        if (s != null) return LayerCompositorRef.sample(s, w, h)
        val out = DoubleArray(w * h * 4)
        for (i in 0 until w * h) out[i * 4 + 3] = 1.0
        return out
    }

    /** [s] seen from a canvas shifted by (tx, ty) output pixels: source(x) = placement(x + t). */
    fun shift(s: LayerCompositorRef.Source, tx: Double, ty: Double): LayerCompositorRef.Source {
        val pl = s.placement
        val moved = CompositorPlacement(
            pl.a, pl.b, pl.a * tx + pl.b * ty + pl.c,
            pl.d, pl.e, pl.d * tx + pl.e * ty + pl.f,
            pl.clip, pl.srcW, pl.srcH,
        )
        return LayerCompositorRef.Source(s.codes, s.width, s.height, moved)
    }

    // ---- MIX -------------------------------------------------------------------------

    fun mix(type: TransitionType, p: Double, a: DoubleArray, b: DoubleArray, params: TransitionParams): DoubleArray {
        val log = params.mixSpace == MixSpace.LOG
        val intensity = params.intensity.toDouble()
        val out = DoubleArray(a.size)
        val white = toSpace(doubleArrayOf(1.0, 1.0, 1.0, 1.0), log)
        val dipW = if (type == TransitionType.DIP_WHITE) intensity else 0.0
        val dip = toSpace(doubleArrayOf(dipW, dipW, dipW, 1.0), log)
        val o = DoubleArray(4)
        for (i in 0 until a.size / 4) {
            val av = toSpace(a.copyOfRange(i * 4, i * 4 + 4), log)
            val bv = toSpace(b.copyOfRange(i * 4, i * 4 + 4), log)
            when (type) {
                TransitionType.DIP_BLACK, TransitionType.DIP_WHITE -> {
                    val wa = (1.0 - 2.0 * p).coerceIn(0.0, 1.0)
                    val wb = (2.0 * p - 1.0).coerceIn(0.0, 1.0)
                    for (c in 0 until 4) o[c] = wa * av[c] + wb * bv[c] + (1.0 - wa - wb) * dip[c]
                }
                TransitionType.ADDITIVE_DISSOLVE -> {
                    val wa = min(1.0, 2.0 * (1.0 - p))
                    val wb = min(1.0, 2.0 * p)
                    for (c in 0 until 4) o[c] = wa * av[c] + wb * bv[c]
                    o[3] = min(o[3], 1.0)
                }
                TransitionType.FLASH -> {
                    val base = if (p < 0.5) av else bv
                    val z = (p - 0.5) / 0.12
                    val f = intensity * exp(-z * z)
                    for (c in 0 until 3) o[c] = base[c] + f * white[c] * base[3]
                    o[3] = base[3]
                }
                else -> for (c in 0 until 4) o[c] = av[c] + (bv[c] - av[c]) * p // CROSSFADE
            }
            val r = fromSpace(o, log)
            for (c in 0 until 4) out[i * 4 + c] = r[c]
        }
        return out
    }

    // ---- MASK ------------------------------------------------------------------------

    fun mask(
        type: TransitionType,
        p: Double,
        a: DoubleArray,
        b: DoubleArray,
        w: Int,
        h: Int,
        params: TransitionParams,
    ): DoubleArray {
        val log = params.mixSpace == MixSpace.LOG
        val s = max(params.softness.toDouble(), MIN_SOFTNESS)
        val e = p * (1.0 + 2.0 * s) - s
        val ec = (1.0 - p) * (1.0 + 2.0 * s) - s
        val d = direction(type)
        val aspect = w.toDouble() / h
        val norm = sqrt(aspect * 0.5 * aspect * 0.5 + 0.25)
        val out = DoubleArray(a.size)
        for (y in 0 until h) for (x in 0 until w) {
            val i = (y * w + x) * 4
            val u = (x + 0.5) / w
            val v = (y + 0.5) / h
            val mB = when (type) {
                TransitionType.IRIS_OPEN, TransitionType.IRIS_CLOSE -> {
                    val dx = (u - 0.5) * aspect
                    val dy = v - 0.5
                    val r = sqrt(dx * dx + dy * dy) / norm
                    if (type == TransitionType.IRIS_OPEN) 1.0 - smoothstep(e - s, e + s, r)
                    else smoothstep(ec - s, ec + s, r)
                }
                TransitionType.LUMA_WIPE -> {
                    val src = if (params.lumaFromIncoming) b else a
                    val al = src[i + 3]
                    var luma = 0.0
                    if (al > 0.0) for (c in 0 until 3) luma += LayerCompositorRef.DWG_Y[c] * src[i + c] / al
                    var l = LayerCompositorRef.DiLog.encode(luma).coerceIn(0.0, 1.0)
                    if (params.invert) l = 1.0 - l
                    1.0 - smoothstep(e - s, e + s, l)
                }
                else -> { // WIPE_*
                    val c = (u - 0.5) * d[0] + (v - 0.5) * d[1] + 0.5
                    1.0 - smoothstep(e - s, e + s, c)
                }
            }
            val ta = toSpace(a.copyOfRange(i, i + 4), log)
            val tb = toSpace(b.copyOfRange(i, i + 4), log)
            val r = fromSpace(DoubleArray(4) { ta[it] + (tb[it] - ta[it]) * mB }, log)
            for (c in 0 until 4) out[i + c] = r[c]
        }
        return out
    }

    // ---- MOTION ----------------------------------------------------------------------

    /** PUSH selection over the already shifted sides [a] / [b]. */
    fun push(type: TransitionType, p: Double, a: DoubleArray, b: DoubleArray, w: Int, h: Int): DoubleArray {
        val d = direction(type)
        val out = DoubleArray(a.size)
        for (y in 0 until h) for (x in 0 until w) {
            val i = (y * w + x) * 4
            val qx = (x + 0.5) / w - d[0] * p
            val qy = (y + 0.5) / h - d[1] * p
            val inA = qx >= 0.0 && qx <= 1.0 && qy >= 0.0 && qy <= 1.0
            val src = if (inA) a else b
            for (c in 0 until 4) out[i + c] = src[i + c]
        }
        return out
    }

    // ---- HEAVY: numbers only -----------------------------------------------------------

    /** The pyramid depth (levels below the unblurred side) and the base radius r0 (px). */
    const val BLUR_LEVELS = 5
    const val BLUR_R0 = 1.0
    const val WHIP_TAPS = 24

    /** BLUR_DISSOLVE radii in px: rA = R * SMOOTH(p), rB = R * (1 - p), R = radiusFraction * canvas height. */
    fun blurRadii(p: Double, canvasHeight: Int, params: TransitionParams): DoubleArray {
        val r = params.radiusFraction.toDouble() * canvasHeight
        val pc = p.coerceIn(0.0, 1.0)
        return doubleArrayOf(r * EasingMath.apply(Easing.SMOOTH, pc), r * (1.0 - pc))
    }

    /** Level pick: [k0] and [k1] (level 0 = the unblurred side) blended by [w]; k1 == k0 when w == 0. */
    data class BlurLevels(val k0: Int, val k1: Int, val w: Double)

    /** L = log2(max(r, 1) / r0), clamped to 0..[BLUR_LEVELS], linear blend between neighbours. */
    fun blurLevels(radiusPx: Double): BlurLevels {
        val l = (ln(max(radiusPx, 1.0) / BLUR_R0) / ln(2.0)).coerceIn(0.0, BLUR_LEVELS.toDouble())
        val k0 = floor(l).toInt()
        val w = l - k0
        if (k0 >= BLUR_LEVELS || w <= 0.0) return BlurLevels(k0, k0, 0.0)
        return BlurLevels(k0, k0 + 1, w)
    }

    /** The pyramid level sizes (levels 1..[BLUR_LEVELS]): each max(1, ceil(prev / 2)). */
    fun pyramidSizes(w: Int, h: Int): List<Pair<Int, Int>> {
        var cw = w
        var ch = h
        return List(BLUR_LEVELS) {
            cw = max(1, (cw + 1) / 2)
            ch = max(1, (ch + 1) / 2)
            cw to ch
        }
    }

    /** The 13-tap downsample: (dx, dy, weight) in source pixels; the weights sum to 1. */
    val BLUR_DOWN_TAPS: List<Triple<Double, Double, Double>> = listOf(
        Triple(0.0, 0.0, 0.125),
        Triple(-2.0, -2.0, 0.03125), Triple(2.0, -2.0, 0.03125), Triple(-2.0, 2.0, 0.03125), Triple(2.0, 2.0, 0.03125),
        Triple(0.0, -2.0, 0.0625), Triple(-2.0, 0.0, 0.0625), Triple(2.0, 0.0, 0.0625), Triple(0.0, 2.0, 0.0625),
        Triple(-1.0, -1.0, 0.125), Triple(1.0, -1.0, 0.125), Triple(-1.0, 1.0, 0.125), Triple(1.0, 1.0, 0.125),
    )

    /** WHIP: the push offset q = EASE_IN_OUT(p) and blur length L = blurLengthFraction * sin(pi p). */
    fun whip(p: Double, params: TransitionParams): DoubleArray {
        val pc = p.coerceIn(0.0, 1.0)
        return doubleArrayOf(EasingMath.apply(Easing.EASE_IN_OUT, pc), params.blurLengthFraction * sin(PI * pc))
    }

    /** WHIP tap positions t_j = (j + 0.5) / 24 - 0.5 (equal weights 1 / 24). */
    fun whipTaps(): DoubleArray = DoubleArray(WHIP_TAPS) { (it + 0.5) / WHIP_TAPS - 0.5 }

    // ---- shared ------------------------------------------------------------------------

    fun smoothstep(e0: Double, e1: Double, x: Double): Double {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    /** MixSpace.LOG: premultiplied DI-log codes (rgb = DI(c / a) * a); LINEAR: as is. */
    fun toSpace(c: DoubleArray, log: Boolean): DoubleArray {
        if (!log) return c
        if (c[3] <= 0.0) return DoubleArray(4)
        return doubleArrayOf(
            LayerCompositorRef.DiLog.encode(c[0] / c[3]) * c[3],
            LayerCompositorRef.DiLog.encode(c[1] / c[3]) * c[3],
            LayerCompositorRef.DiLog.encode(c[2] / c[3]) * c[3],
            c[3],
        )
    }

    fun fromSpace(c: DoubleArray, log: Boolean): DoubleArray {
        if (!log) return c.copyOf()
        if (c[3] <= 0.0) return DoubleArray(4)
        return doubleArrayOf(
            LayerCompositorRef.DiLog.decode(c[0] / c[3]) * c[3],
            LayerCompositorRef.DiLog.decode(c[1] / c[3]) * c[3],
            LayerCompositorRef.DiLog.decode(c[2] / c[3]) * c[3],
            c[3],
        )
    }
}
