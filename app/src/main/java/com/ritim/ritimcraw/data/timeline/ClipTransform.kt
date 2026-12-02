package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.project2.JsonValue

/**
 * WP 3.3: the clip's PARAMETRIC transform — how one clip's source frame is
 * placed on the PROJECT CANVAS (TimelineOutput's even-snapped width x
 * height). Pure data, no Android; the one geometry function that turns it
 * into pixels is [TransformMath.place] (preview AND export both call it),
 * the full contract is docs/CLIP_TRANSFORM.md.
 *
 * ORDER (fixed; every field means the same thing in every mode):
 *  1. source orientation — the decoded buffer is made UPRIGHT exactly once
 *     ([sourceOrientation] when set, else the source's own metadata; the
 *     double-orientation guard lives in [TransformMath]);
 *  2. [crop] — a normalized rectangle of the UPRIGHT source;
 *  3. [anchor] — a normalized point of the CROPPED content, the pivot of
 *     everything below;
 *  4. [flipX]/[flipY] — mirrored about the anchor;
 *  5. scale — the mode's base scale (FIT/FILL, recomputed for every canvas)
 *     times [scale] in CUSTOM;
 *  6. [rotationDeg] — free rotation about the anchor, clockwise on screen;
 *  7. the anchor lands at canvas point (0.5 + position.x, 0.5 + position.y)
 *     in canvas-normalized units; everything outside the canvas is cropped,
 *     every canvas pixel the content does not cover is black.
 *
 * MODES: [Mode.FIT] and [Mode.FILL] are fully automatic — anchor, position
 * and scale are IGNORED (centered, base scale), so a canvas (aspect /
 * resolution) change re-fits by construction. [Mode.CUSTOM] keeps the
 * user's anchor + normalized position + fit-relative scale, so a canvas
 * change keeps the framing RELATIVE (the anchor stays at the same relative
 * canvas point, the content keeps its size relative to the canvas' fit).
 *
 * DEFAULT ([DEFAULT], also what a missing `transform` field decodes to) is
 * FILL with nothing else set — EXACTLY the geometry every timeline export
 * produced before WP 3.3 (rotate upright by the container orientation, then
 * RgbScale.aspectFill's center-crop cover). Old projects therefore do not
 * change visually; the exporter even keeps the old byte-exact rotate+fill
 * seam for this transform (TransformMath's legacyFill flag).
 */
data class ClipTransform(
    val mode: Mode = Mode.FILL,
    /**
     * A user OVERRIDE of the source's orientation (a mis-tagged file), or
     * null = trust the source's metadata (the default). It REPLACES the
     * metadata orientation, it is never added on top of it.
     */
    val sourceOrientation: SourceOrientation? = null,
    /** Normalized crop of the UPRIGHT source; [NormRect.FULL] = no crop. */
    val crop: NormRect = NormRect.FULL,
    /** CUSTOM: the pivot, normalized within the cropped content (0.5, 0.5 = center). */
    val anchor: NormPoint = NormPoint.CENTER,
    /** CUSTOM: the anchor's offset from the canvas center, in canvas widths/heights. */
    val position: NormPoint = NormPoint.ZERO,
    /** CUSTOM: zoom relative to the FIT scale of the cropped content (1.0 = fit). */
    val scale: Double = 1.0,
    /** Free rotation in degrees, clockwise on screen, about the anchor. */
    val rotationDeg: Double = 0.0,
    val flipX: Boolean = false,
    val flipY: Boolean = false,
) {

    enum class Mode(val wire: String) {
        FIT("fit"),
        FILL("fill"),
        CUSTOM("custom");

        companion object {
            fun ofWire(s: String?): Mode? = entries.firstOrNull { it.wire == s }
        }
    }

    /**
     * This transform with every field made finite and in range: NaN/Infinity
     * fall back to the default, crop is clamped inside [0,1] with a minimum
     * size, scale is clamped to [MIN_SCALE, MAX_SCALE], rotation is wrapped
     * into (-180, 180]. [TransformMath] always works on the sanitized form,
     * so a hand-edited or corrupt file can never produce a singular matrix.
     */
    fun sanitized(): ClipTransform = copy(
        crop = crop.sanitized(),
        anchor = anchor.sanitized(NormPoint.CENTER),
        position = position.sanitized(NormPoint.ZERO),
        scale = if (scale.isFinite()) scale.coerceIn(MIN_SCALE, MAX_SCALE) else 1.0,
        rotationDeg = wrapDegrees(rotationDeg),
    )

    /** True when this is the legacy look ([DEFAULT]'s geometry) for a source whose metadata says [metadata]. */
    fun isLegacyFill(metadata: SourceOrientation): Boolean {
        val s = sanitized()
        return s.mode == Mode.FILL &&
            (s.sourceOrientation == null || s.sourceOrientation == metadata) &&
            s.crop == NormRect.FULL &&
            s.rotationDeg == 0.0 &&
            !s.flipX && !s.flipY
    }

    companion object {
        /** The missing-field default: FILL, the pre-WP-3.3 export geometry. */
        val DEFAULT = ClipTransform()

        const val MIN_SCALE = 0.01
        const val MAX_SCALE = 100.0

        /** [deg] wrapped into (-180, 180]; non-finite -> 0. */
        fun wrapDegrees(deg: Double): Double {
            if (!deg.isFinite()) return 0.0
            var d = deg % 360.0
            if (d <= -180.0) d += 360.0
            if (d > 180.0) d -= 360.0
            return if (d == -0.0) 0.0 else d
        }
    }
}

/** A normalized point (0..1 in its reference box, unclamped for positions). */
data class NormPoint(val x: Double, val y: Double) {
    internal fun sanitized(fallback: NormPoint): NormPoint =
        if (x.isFinite() && y.isFinite()) {
            NormPoint(x.coerceIn(-LIMIT, LIMIT), y.coerceIn(-LIMIT, LIMIT))
        } else {
            fallback
        }

    companion object {
        val CENTER = NormPoint(0.5, 0.5)
        val ZERO = NormPoint(0.0, 0.0)

        /** Far beyond any useful framing; keeps the matrix finite. */
        private const val LIMIT = 100.0
    }
}

/** A normalized rectangle (x, y = top-left; w, h = size; all in 0..1 of the reference box). */
data class NormRect(val x: Double, val y: Double, val w: Double, val h: Double) {
    /** Clamped inside [0,1]^2 with each side at least [MIN_SIZE]; non-finite -> FULL. */
    fun sanitized(): NormRect {
        if (!(x.isFinite() && y.isFinite() && w.isFinite() && h.isFinite())) return FULL
        val cx = x.coerceIn(0.0, 1.0 - MIN_SIZE)
        val cy = y.coerceIn(0.0, 1.0 - MIN_SIZE)
        val cw = w.coerceIn(MIN_SIZE, 1.0 - cx)
        val ch = h.coerceIn(MIN_SIZE, 1.0 - cy)
        return NormRect(cx, cy, cw, ch)
    }

    companion object {
        val FULL = NormRect(0.0, 0.0, 1.0, 1.0)
        const val MIN_SIZE = 0.01
    }
}

/**
 * One of the 8 lossless source orientations (the dihedral group D4): first
 * an optional horizontal [mirror], then [quarterTurns] clockwise quarter
 * turns — the order a container rotation tag + a front-camera mirror take.
 * It maps a STORED frame to its UPRIGHT presentation.
 *
 * Acting on centered pixel coordinates (y down), the element is the integer
 * matrix R^k * M^m with R = [[0,-1],[1,0]] (one turn clockwise) and
 * M = [[-1,0],[0,1]] (mirror x); [then] composes, [inverse] undoes, and
 * every product lands back on one of the 8 (locked by test).
 */
data class SourceOrientation(val quarterTurns: Int, val mirror: Boolean = false) {
    init {
        require(quarterTurns in 0..3) { "quarterTurns $quarterTurns outside 0..3" }
    }

    /** Odd quarter turns swap the frame's width and height. */
    val swapsAxes: Boolean get() = quarterTurns % 2 == 1

    /** The clockwise rotation in degrees (0/90/180/270). */
    val degrees: Int get() = quarterTurns * 90

    /** The centered-coordinate matrix [m00, m01, m10, m11] (x' = m00 x + m01 y, y' = m10 x + m11 y). */
    fun matrix(): IntArray {
        // M^m first: mirror negates x.
        var m00 = if (mirror) -1 else 1
        var m01 = 0
        var m10 = 0
        var m11 = 1
        repeat(quarterTurns) {
            // R * current, R = [[0,-1],[1,0]].
            val n00 = -m10
            val n01 = -m11
            val n10 = m00
            val n11 = m01
            m00 = n00; m01 = n01; m10 = n10; m11 = n11
        }
        return intArrayOf(m00, m01, m10, m11)
    }

    /** This orientation, then [next] (the matrix product next * this). */
    fun then(next: SourceOrientation): SourceOrientation {
        val a = matrix()
        val b = next.matrix()
        return fromMatrix(
            intArrayOf(
                b[0] * a[0] + b[1] * a[2], b[0] * a[1] + b[1] * a[3],
                b[2] * a[0] + b[3] * a[2], b[2] * a[1] + b[3] * a[3],
            ),
        )
    }

    /** The element that undoes this one. */
    fun inverse(): SourceOrientation {
        val m = matrix()
        // Orthogonal integer matrix: the inverse is the transpose.
        return fromMatrix(intArrayOf(m[0], m[2], m[1], m[3]))
    }

    companion object {
        val IDENTITY = SourceOrientation(0, false)

        /** All 8 elements (test and UI enumeration). */
        val ALL: List<SourceOrientation> =
            listOf(false, true).flatMap { m -> (0..3).map { SourceOrientation(it, m) } }

        /**
         * A container rotation tag (degrees clockwise to upright) as an
         * orientation. Tags are multiples of 90 in practice; anything else
         * rounds to the nearest quarter turn (never throws on a bad tag).
         */
        fun fromDegrees(deg: Int, mirror: Boolean = false): SourceOrientation {
            val wrapped = ((deg % 360) + 360) % 360
            val turns = ((wrapped + 45) / 90) % 4
            return SourceOrientation(turns, mirror)
        }

        fun fromMatrix(m: IntArray): SourceOrientation =
            ALL.firstOrNull { it.matrix().contentEquals(m) }
                ?: throw IllegalArgumentException("not a D4 matrix: ${m.toList()}")
    }
}

/**
 * The `transform` wire (WP 3.3) inside a clip's opaque `transform` JSON
 * value (schema v2 placeholder, docs/TIMELINE_SCHEMA_V2.md):
 *
 * ```
 * "transform": { "v": 1, "mode": "fit"|"fill"|"custom",
 *                "orient": { "turns": 0..3, "mirror": bool },   // optional override
 *                "crop": [x, y, w, h], "anchor": [x, y], "pos": [x, y],
 *                "scale": n, "rot": deg, "flipX": bool, "flipY": bool, ...unknown }
 * ```
 *
 * TOLERANT (plan D17): every key is optional (missing -> the [ClipTransform]
 * default), a malformed key falls back to its default alone, an unknown
 * mode string decodes as the default mode, unknown keys are KEPT by
 * [encode] (merged from the previous value). A missing `transform` decodes
 * to [ClipTransform.DEFAULT]; [encode] of the default with nothing unknown
 * to keep answers null, so untouched clips never grow the field.
 */
object ClipTransformWire {

    const val VERSION = 1

    private val KNOWN = setOf(
        "v", "mode", "orient", "crop", "anchor", "pos", "scale", "rot", "flipX", "flipY",
    )

    /** [value] (a clip's opaque transform, or null) as a transform. Never throws. */
    fun decode(value: JsonValue?): ClipTransform {
        val o = value as? JsonValue.Obj ?: return ClipTransform.DEFAULT
        val d = ClipTransform.DEFAULT
        return ClipTransform(
            mode = ClipTransform.Mode.ofWire((o["mode"] as? JsonValue.Str)?.value) ?: d.mode,
            sourceOrientation = orientation(o["orient"]),
            crop = doubles(o["crop"], 4)?.let { NormRect(it[0], it[1], it[2], it[3]) } ?: d.crop,
            anchor = doubles(o["anchor"], 2)?.let { NormPoint(it[0], it[1]) } ?: d.anchor,
            position = doubles(o["pos"], 2)?.let { NormPoint(it[0], it[1]) } ?: d.position,
            scale = number(o["scale"]) ?: d.scale,
            rotationDeg = number(o["rot"]) ?: d.rotationDeg,
            flipX = (o["flipX"] as? JsonValue.Bool)?.value ?: d.flipX,
            flipY = (o["flipY"] as? JsonValue.Bool)?.value ?: d.flipY,
        ).sanitized()
    }

    /**
     * [t] as the clip's transform value, keeping every key of [previous]
     * this build does not know. Null when [t] is the default and nothing
     * unknown needs keeping (the field stays absent).
     */
    fun encode(t: ClipTransform, previous: JsonValue? = null): JsonValue? {
        val s = t.sanitized()
        val unknown = (previous as? JsonValue.Obj)?.fields?.filterKeys { it !in KNOWN }.orEmpty()
        if (s == ClipTransform.DEFAULT && unknown.isEmpty()) return null
        val f = LinkedHashMap<String, JsonValue>()
        f["v"] = JsonValue.Num.of(VERSION)
        f["mode"] = JsonValue.Str(s.mode.wire)
        s.sourceOrientation?.let {
            f["orient"] = JsonValue.Obj(
                linkedMapOf(
                    "turns" to JsonValue.Num.of(it.quarterTurns),
                    "mirror" to JsonValue.Bool(it.mirror),
                ),
            )
        }
        f["crop"] = arr(s.crop.x, s.crop.y, s.crop.w, s.crop.h)
        f["anchor"] = arr(s.anchor.x, s.anchor.y)
        f["pos"] = arr(s.position.x, s.position.y)
        f["scale"] = JsonValue.Num.of(s.scale)
        f["rot"] = JsonValue.Num.of(s.rotationDeg)
        f["flipX"] = JsonValue.Bool(s.flipX)
        f["flipY"] = JsonValue.Bool(s.flipY)
        f.putAll(unknown)
        return JsonValue.Obj(f)
    }

    private fun arr(vararg v: Double): JsonValue =
        JsonValue.Arr(v.map { JsonValue.Num.of(it) })

    private fun number(v: JsonValue?): Double? =
        (v as? JsonValue.Num)?.asDouble()?.takeIf { it.isFinite() }

    private fun doubles(v: JsonValue?, n: Int): DoubleArray? {
        val items = (v as? JsonValue.Arr)?.items ?: return null
        if (items.size != n) return null
        val out = DoubleArray(n)
        for (i in 0 until n) out[i] = number(items[i]) ?: return null
        return out
    }

    private fun orientation(v: JsonValue?): SourceOrientation? {
        val o = v as? JsonValue.Obj ?: return null
        val turns = (o["turns"] as? JsonValue.Num)?.asLong() ?: return null
        if (turns !in 0L..3L) return null
        val mirror = (o["mirror"] as? JsonValue.Bool)?.value ?: false
        return SourceOrientation(turns.toInt(), mirror)
    }
}
