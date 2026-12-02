package com.ritim.ritimcraw.data.timeline

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * A 2D affine map in CONTINUOUS pixel coordinates (y down; pixel i covers
 * [i, i+1), its center is i + 0.5):
 *
 *   x' = a*x + b*y + c
 *   y' = d*x + e*y + f
 *
 * The 3x3 form is [[a, b, c], [d, e, f], [0, 0, 1]] (row-major).
 */
data class Affine2D(
    val a: Double, val b: Double, val c: Double,
    val d: Double, val e: Double, val f: Double,
) {
    fun mapX(x: Double, y: Double): Double = a * x + b * y + c
    fun mapY(x: Double, y: Double): Double = d * x + e * y + f

    /** This map, then [next] (next * this). */
    fun then(next: Affine2D): Affine2D = Affine2D(
        a = next.a * a + next.b * d,
        b = next.a * b + next.b * e,
        c = next.a * c + next.b * f + next.c,
        d = next.d * a + next.e * d,
        e = next.d * b + next.e * e,
        f = next.d * c + next.e * f + next.f,
    )

    val determinant: Double get() = a * e - b * d

    fun inverse(): Affine2D {
        val det = determinant
        require(det != 0.0 && det.isFinite()) { "singular affine (det=$det)" }
        val ia = e / det
        val ib = -b / det
        val id = -d / det
        val ie = a / det
        return Affine2D(ia, ib, -(ia * c + ib * f), id, ie, -(id * c + ie * f))
    }

    /** Row-major 3x3 (9 floats) — the WARP-style `uniform mat3` upload with transpose=GL_TRUE. */
    fun toRowMajor3x3(out: FloatArray) {
        require(out.size >= 9)
        out[0] = a.toFloat(); out[1] = b.toFloat(); out[2] = c.toFloat()
        out[3] = d.toFloat(); out[4] = e.toFloat(); out[5] = f.toFloat()
        out[6] = 0f; out[7] = 0f; out[8] = 1f
    }

    companion object {
        val IDENTITY = Affine2D(1.0, 0.0, 0.0, 0.0, 1.0, 0.0)
        fun translate(tx: Double, ty: Double) = Affine2D(1.0, 0.0, tx, 0.0, 1.0, ty)
        fun scale(sx: Double, sy: Double) = Affine2D(sx, 0.0, 0.0, 0.0, sy, 0.0)

        /** Clockwise on screen (y down) by [deg]. */
        fun rotate(deg: Double): Affine2D {
            // Exact at the quarter turns (cos(90 deg) is 6e-17 otherwise).
            val (cs, sn) = when (ClipTransform.wrapDegrees(deg)) {
                0.0 -> 1.0 to 0.0
                90.0 -> 0.0 to 1.0
                180.0 -> -1.0 to 0.0
                -90.0 -> 0.0 to -1.0
                else -> {
                    val r = Math.toRadians(deg)
                    cos(r) to sin(r)
                }
            }
            return Affine2D(cs, -sn, 0.0, sn, cs, 0.0)
        }
    }
}

/** An axis-aligned rectangle in continuous pixel coordinates. */
data class PixelRect(val left: Double, val top: Double, val right: Double, val bottom: Double) {
    val width: Double get() = right - left
    val height: Double get() = bottom - top
}

/**
 * The decoded frame [TransformMath.place] receives — the DOUBLE-ORIENTATION
 * GUARD's input: [applied] is what the decoder ALREADY did to the pixels
 * (the timeline preview's session renders container-upright frames, so it
 * passes the metadata orientation; the export's session renders the coded
 * orientation, so it passes [SourceOrientation.IDENTITY]); [metadata] is the
 * source's own tag. The math applies only the REMAINING orientation, so the
 * effective orientation lands exactly once whichever path decoded the frame.
 */
data class SourceFrame(
    val width: Int,
    val height: Int,
    val applied: SourceOrientation,
    val metadata: SourceOrientation,
)

/**
 * The placement of one clip on the project canvas: the ONE result both the
 * preview (drawn by the UI with [sourceToCanvas]) and the export (sampled
 * by [CanvasCompositor] / the GL twin with [canvasToSource]) consume.
 */
class CanvasPlacement(
    /** Buffer px -> canvas px (continuous coordinates). */
    val sourceToCanvas: Affine2D,
    /** Canvas px -> buffer px: the inverse-sampling map (the shader's uM). */
    val canvasToSource: Affine2D,
    /** The visible source region (the crop) in BUFFER px; samples outside are black. */
    val sourceClip: PixelRect,
    val bufferWidth: Int,
    val bufferHeight: Int,
    val canvasWidth: Double,
    val canvasHeight: Double,
    /** The orientation still applied to the buffer (effective after [SourceFrame.applied]). */
    val remaining: SourceOrientation,
    /** The orientation the clip shows (override ?: metadata). */
    val effective: SourceOrientation,
    /**
     * True when this placement is EXACTLY the pre-WP-3.3 export geometry
     * (default FILL, orientation from metadata, nothing applied by the
     * decoder): the exporter then keeps the old byte-exact rotate +
     * aspect-fill seam, so old projects export bit-identically.
     */
    val legacyFill: Boolean,
) {
    /** Where buffer point ([x], [y]) lands on the canvas. */
    fun toCanvas(x: Double, y: Double): Pair<Double, Double> =
        sourceToCanvas.mapX(x, y) to sourceToCanvas.mapY(x, y)

    /** Which buffer point canvas point ([x], [y]) samples. */
    fun toSource(x: Double, y: Double): Pair<Double, Double> =
        canvasToSource.mapX(x, y) to canvasToSource.mapY(x, y)
}

/** The project canvas in pixels — the export plan's even-snapped output size. */
data class CanvasSize(val width: Int, val height: Int) {
    val aspect: Float get() = width.toFloat() / height

    companion object {
        /**
         * [output]'s canvas: width/height rounded down to even (the
         * TimelineExportPlan rule, the encoder's 4:2:0 requirement), or null
         * when the output is not a usable size (the plan refuses it too).
         */
        fun of(output: TimelineOutput): CanvasSize? {
            val w = (output.width / 2) * 2
            val h = (output.height / 2) * 2
            return if (w >= 2 && h >= 2) CanvasSize(w, h) else null
        }
    }
}

/**
 * WP 3.3: the ONE geometry function of the project-canvas render. Pure
 * Kotlin, host-tested; see docs/CLIP_TRANSFORM.md for the full contract.
 */
object TransformMath {

    /**
     * Places [transform] for a [frame] on a [canvasW] x [canvasH] canvas.
     * The canvas size may be any resolution of the project's aspect (the
     * export's pixels, the preview's on-screen box): every parameter is
     * normalized, so the same transform frames the same picture at any size.
     */
    fun place(
        transform: ClipTransform,
        frame: SourceFrame,
        canvasW: Double,
        canvasH: Double,
    ): CanvasPlacement {
        require(frame.width > 0 && frame.height > 0) { "frame ${frame.width}x${frame.height} is empty" }
        require(canvasW > 0.0 && canvasH > 0.0 && canvasW.isFinite() && canvasH.isFinite()) {
            "canvas ${canvasW}x$canvasH is empty"
        }
        val t = transform.sanitized()
        val effective = t.sourceOrientation ?: frame.metadata
        // The double-orientation guard: only what the decoder has NOT done yet.
        val remaining = frame.applied.inverse().then(effective)

        val bw = frame.width.toDouble()
        val bh = frame.height.toDouble()
        val uw = if (remaining.swapsAxes) bh else bw
        val uh = if (remaining.swapsAxes) bw else bh

        // 1. buffer -> upright (about the centers; D4 is exact).
        val m = remaining.matrix()
        val upright = Affine2D.translate(-bw / 2, -bh / 2)
            .then(Affine2D(m[0].toDouble(), m[1].toDouble(), 0.0, m[2].toDouble(), m[3].toDouble(), 0.0))
            .then(Affine2D.translate(uw / 2, uh / 2))

        // 2. crop (normalized, of the upright frame).
        val cropX = t.crop.x * uw
        val cropY = t.crop.y * uh
        val cw = t.crop.w * uw
        val ch = t.crop.h * uh

        // 3. the pivot: the anchor (CUSTOM) or the content center (FIT/FILL).
        val custom = t.mode == ClipTransform.Mode.CUSTOM
        val anchor = if (custom) t.anchor else NormPoint.CENTER
        val position = if (custom) t.position else NormPoint.ZERO
        val s = when (t.mode) {
            ClipTransform.Mode.FIT -> fitScale(cw, ch, t.rotationDeg, canvasW, canvasH)
            ClipTransform.Mode.FILL -> fillScale(cw, ch, t.rotationDeg, canvasW, canvasH)
            ClipTransform.Mode.CUSTOM -> fitScale(cw, ch, 0.0, canvasW, canvasH) * t.scale
        }

        val forward = upright
            .then(Affine2D.translate(-(cropX + anchor.x * cw), -(cropY + anchor.y * ch)))
            .then(Affine2D.scale(if (t.flipX) -1.0 else 1.0, if (t.flipY) -1.0 else 1.0))
            .then(Affine2D.scale(s, s))
            .then(Affine2D.rotate(t.rotationDeg))
            .then(Affine2D.translate((0.5 + position.x) * canvasW, (0.5 + position.y) * canvasH))

        // The crop rectangle back in BUFFER px (D4 keeps it axis-aligned).
        val toBuffer = upright.inverse()
        val xs = doubleArrayOf(cropX, cropX + cw)
        val ys = doubleArrayOf(cropY, cropY + ch)
        var l = Double.POSITIVE_INFINITY
        var tp = Double.POSITIVE_INFINITY
        var r = Double.NEGATIVE_INFINITY
        var b = Double.NEGATIVE_INFINITY
        for (x in xs) for (y in ys) {
            val px = toBuffer.mapX(x, y)
            val py = toBuffer.mapY(x, y)
            l = min(l, px); r = max(r, px)
            tp = min(tp, py); b = max(b, py)
        }
        // Snap away the 1e-13 noise of the D4 round trip (the matrix is integer).
        val clip = PixelRect(snap(l), snap(tp), snap(r), snap(b))

        return CanvasPlacement(
            sourceToCanvas = forward,
            canvasToSource = forward.inverse(),
            sourceClip = clip,
            bufferWidth = frame.width,
            bufferHeight = frame.height,
            canvasWidth = canvasW,
            canvasHeight = canvasH,
            remaining = remaining,
            effective = effective,
            legacyFill = frame.applied == SourceOrientation.IDENTITY && t.isLegacyFill(frame.metadata),
        )
    }

    /**
     * FIT: the largest scale at which the content, rotated by [rotDeg], fits
     * inside the canvas (its rotated bounding box touches the canvas).
     * At 0 degrees: min(W/w, H/h).
     */
    fun fitScale(w: Double, h: Double, rotDeg: Double, canvasW: Double, canvasH: Double): Double {
        val (c, s) = absCosSin(rotDeg)
        val bw = w * c + h * s
        val bh = w * s + h * c
        return min(canvasW / bw, canvasH / bh)
    }

    /**
     * FILL: the smallest scale at which the content, rotated by [rotDeg],
     * covers the whole canvas (the canvas rotated back fits inside the
     * content). At 0 degrees: max(W/w, H/h) — RgbScale.aspectFill's cover.
     */
    fun fillScale(w: Double, h: Double, rotDeg: Double, canvasW: Double, canvasH: Double): Double {
        val (c, s) = absCosSin(rotDeg)
        return max((canvasW * c + canvasH * s) / w, (canvasW * s + canvasH * c) / h)
    }

    /**
     * [transform] (FIT/FILL) as the CUSTOM transform with the identical
     * placement — what Frame mode (WP 3.4) switches to on the first pan or
     * pinch, so the picture never jumps. CUSTOM answers itself.
     */
    fun toCustom(
        transform: ClipTransform,
        frame: SourceFrame,
        canvasW: Double,
        canvasH: Double,
    ): ClipTransform {
        val t = transform.sanitized()
        if (t.mode == ClipTransform.Mode.CUSTOM) return t
        val effective = t.sourceOrientation ?: frame.metadata
        val remaining = frame.applied.inverse().then(effective)
        val uw = if (remaining.swapsAxes) frame.height.toDouble() else frame.width.toDouble()
        val uh = if (remaining.swapsAxes) frame.width.toDouble() else frame.height.toDouble()
        val cw = t.crop.w * uw
        val ch = t.crop.h * uh
        val base = if (t.mode == ClipTransform.Mode.FIT) {
            fitScale(cw, ch, t.rotationDeg, canvasW, canvasH)
        } else {
            fillScale(cw, ch, t.rotationDeg, canvasW, canvasH)
        }
        return t.copy(
            mode = ClipTransform.Mode.CUSTOM,
            anchor = NormPoint.CENTER,
            position = NormPoint.ZERO,
            scale = base / fitScale(cw, ch, 0.0, canvasW, canvasH),
        )
    }

    private fun absCosSin(deg: Double): Pair<Double, Double> {
        // Exact zeros at the quarter turns (cos(90 deg) is 6e-17 otherwise,
        // which would perturb FIT/FILL's exact min/max at 90/180/270).
        val w = ClipTransform.wrapDegrees(deg)
        return when (w) {
            0.0, 180.0 -> 1.0 to 0.0
            90.0, -90.0 -> 0.0 to 1.0
            else -> {
                val r = Math.toRadians(w)
                abs(cos(r)) to abs(sin(r))
            }
        }
    }

    private fun snap(v: Double): Double {
        val r = Math.rint(v)
        return if (abs(v - r) < 1e-9) r else v
    }

    /** The whole-pixel index span [lo, hi) covers inside 0 until [size] (the samplers' clamp range). */
    internal fun pixelSpan(lo: Double, hi: Double, size: Int): IntRange {
        val first = max(0, floor(lo).toInt())
        val last = min(size - 1, ceil(hi).toInt() - 1)
        return first..last
    }
}
