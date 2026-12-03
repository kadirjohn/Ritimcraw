package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.timeline.CanvasPlacement
import com.ritim.ritimcraw.data.timeline.ClipKind
import com.ritim.ritimcraw.data.timeline.ClipTransform
import com.ritim.ritimcraw.data.timeline.NormPoint
import com.ritim.ritimcraw.data.timeline.SourceFrame
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TransformMath
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * WP 3.4: Frame mode's pure rules (no Android; host-tested). The composables
 * (FrameModeOverlay.kt) only feed pointer deltas in and draw what comes out.
 * Every result is a [ClipTransform] — the preview and the export place it
 * through the same [TransformMath.place] (WP 3.3), so nothing here renders.
 *
 * GESTURE: [applyGesture] composes one pointer event's pan + pinch + rotate
 * onto a CUSTOM transform in the on-screen canvas box's pixels: the content
 * point under the two-finger centroid stays under it (zoom and rotate are
 * about the centroid, the pan moves it). The first event of a gesture starts
 * from [TransformMath.toCustom] of the committed transform (no jump).
 *
 * SNAP: [snap] runs on the RAW accumulated transform every event (it never
 * feeds back into the raw state, so a snap releases as soon as the finger
 * moves past the threshold): angle -> nearest quarter turn, content bounding
 * box center -> canvas center, box edges -> canvas edges; each axis takes the
 * nearest candidate within [SNAP_POS].
 */
object FrameModeMath {

    /** Position snap threshold, in canvas widths/heights. */
    const val SNAP_POS = 0.015

    /** Angle snap threshold to 0/90/180/270, in degrees. */
    const val SNAP_DEG = 2.0

    enum class Guide { CENTER_X, CENTER_Y, EDGE_LEFT, EDGE_RIGHT, EDGE_TOP, EDGE_BOTTOM, ANGLE }

    data class Snapped(val transform: ClipTransform, val guides: Set<Guide>)

    /** Frame mode applies to picture clips only (video / still), never audio or text. */
    fun canFrame(clip: TimelineClip): Boolean =
        clip.sourceId != null && (clip.kind == ClipKind.VIDEO || clip.kind == ClipKind.IMAGE)

    /**
     * [t] (CUSTOM) after one pointer event on a [boxW] x [boxH] canvas box:
     * pan ([panX], [panY] px), [zoom] factor and [rotDeg] (clockwise) about the
     * centroid ([cx], [cy] px from the box's top-left).
     */
    fun applyGesture(
        t: ClipTransform,
        boxW: Double,
        boxH: Double,
        panX: Double,
        panY: Double,
        zoom: Double,
        rotDeg: Double,
        cx: Double,
        cy: Double,
    ): ClipTransform {
        if (boxW <= 0.0 || boxH <= 0.0) return t
        val newScale = (t.scale * zoom).coerceIn(ClipTransform.MIN_SCALE, ClipTransform.MAX_SCALE)
        val z = if (t.scale > 0.0) newScale / t.scale else 1.0
        // The pivot in box px, moved by the similarity about the centroid.
        val px = (0.5 + t.position.x) * boxW
        val py = (0.5 + t.position.y) * boxH
        val vx = px - cx
        val vy = py - cy
        val r = Math.toRadians(rotDeg)
        val c = cos(r)
        val s = sin(r)
        val nx = cx + z * (c * vx - s * vy) + panX
        val ny = cy + z * (s * vx + c * vy) + panY
        return t.copy(
            mode = ClipTransform.Mode.CUSTOM,
            scale = newScale,
            rotationDeg = ClipTransform.wrapDegrees(t.rotationDeg + rotDeg),
            position = NormPoint(nx / boxW - 0.5, ny / boxH - 0.5),
        )
    }

    /** [raw] with the angle / center / edge snaps applied (see the class KDoc). */
    fun snap(raw: ClipTransform, frame: SourceFrame, canvasW: Double, canvasH: Double): Snapped {
        val guides = mutableSetOf<Guide>()
        var t = raw
        val quarter = (t.rotationDeg / 90.0).roundToInt() * 90.0
        if (abs(t.rotationDeg - quarter) < SNAP_DEG && t.rotationDeg != quarter) {
            t = t.copy(rotationDeg = ClipTransform.wrapDegrees(quarter))
        }
        if (abs(t.rotationDeg - quarter) < SNAP_DEG) guides += Guide.ANGLE
        if (t.mode != ClipTransform.Mode.CUSTOM) return Snapped(t, guides)

        val box = contentBounds(TransformMath.place(t, frame, canvasW, canvasH))
        val l = box[0] / canvasW
        val tp = box[1] / canvasH
        val r = box[2] / canvasW
        val b = box[3] / canvasH
        val dx = nearest(
            listOf(Guide.CENTER_X to 0.5 - (l + r) / 2, Guide.EDGE_LEFT to -l, Guide.EDGE_RIGHT to 1.0 - r),
        )
        val dy = nearest(
            listOf(Guide.CENTER_Y to 0.5 - (tp + b) / 2, Guide.EDGE_TOP to -tp, Guide.EDGE_BOTTOM to 1.0 - b),
        )
        var px = t.position.x
        var py = t.position.y
        dx?.let { (g, d) -> px += d; guides += g }
        dy?.let { (g, d) -> py += d; guides += g }
        return Snapped(t.copy(position = NormPoint(px, py)), guides)
    }

    private fun nearest(candidates: List<Pair<Guide, Double>>): Pair<Guide, Double>? =
        candidates.filter { abs(it.second) < SNAP_POS }.minByOrNull { abs(it.second) }

    /** One haptic tick when a snap ENGAGES (a guide not held by the previous event). */
    fun shouldTick(previous: Set<Guide>, now: Set<Guide>): Boolean = (now - previous).isNotEmpty()

    /** The content's 4 corners on the canvas (x0,y0 .. x3,y3), in drawing order. */
    fun contentQuad(p: CanvasPlacement): DoubleArray {
        val c = p.sourceClip
        val xs = doubleArrayOf(c.left, c.right, c.right, c.left)
        val ys = doubleArrayOf(c.top, c.top, c.bottom, c.bottom)
        val out = DoubleArray(8)
        for (i in 0 until 4) {
            out[2 * i] = p.sourceToCanvas.mapX(xs[i], ys[i])
            out[2 * i + 1] = p.sourceToCanvas.mapY(xs[i], ys[i])
        }
        return out
    }

    /** The content's axis-aligned bounds on the canvas: [left, top, right, bottom]. */
    fun contentBounds(p: CanvasPlacement): DoubleArray {
        val q = contentQuad(p)
        var l = Double.POSITIVE_INFINITY
        var t = Double.POSITIVE_INFINITY
        var r = Double.NEGATIVE_INFINITY
        var b = Double.NEGATIVE_INFINITY
        for (i in 0 until 4) {
            l = min(l, q[2 * i]); r = max(r, q[2 * i])
            t = min(t, q[2 * i + 1]); b = max(b, q[2 * i + 1])
        }
        return doubleArrayOf(l, t, r, b)
    }

    /**
     * True when part of the canvas shows NO content (black in the export):
     * a canvas corner (inset half a pixel — sub-pixel slivers do not count)
     * samples outside the crop. The content is a convex quad, so the corners decide.
     */
    fun leavesCanvasUncovered(p: CanvasPlacement): Boolean {
        val w = p.canvasWidth
        val h = p.canvasHeight
        val c = p.sourceClip
        val e = 1e-6
        for ((x, y) in listOf(0.5 to 0.5, w - 0.5 to 0.5, w - 0.5 to h - 0.5, 0.5 to h - 0.5)) {
            val sx = p.canvasToSource.mapX(x, y)
            val sy = p.canvasToSource.mapY(x, y)
            if (sx < c.left - e || sx > c.right + e || sy < c.top - e || sy > c.bottom + e) return true
        }
        return false
    }

    // ---- the toolbar commands (each one undo step) ----

    /** Automatic FIT (letterbox); keeps rotation, flips, crop, orientation. */
    fun fit(t: ClipTransform) = t.copy(
        mode = ClipTransform.Mode.FIT, anchor = NormPoint.CENTER, position = NormPoint.ZERO, scale = 1.0,
    )

    /** Automatic FILL (cover); keeps rotation, flips, crop, orientation. */
    fun fill(t: ClipTransform) = t.copy(
        mode = ClipTransform.Mode.FILL, anchor = NormPoint.CENTER, position = NormPoint.ZERO, scale = 1.0,
    )

    /** WP 3.2: the four picture-in-picture corners of Frame mode's shortcuts. */
    enum class PipCorner { TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }

    /** PiP size: a third of the FIT size (CUSTOM scale). */
    const val PIP_SCALE = 0.33

    /** PiP margin from the canvas edges, in canvas widths / heights. */
    const val PIP_MARGIN = 0.04

    /**
     * WP 3.2 PiP shortcut: CUSTOM, [PIP_SCALE] of fit, the content's [corner] pinned
     * [PIP_MARGIN] in from that canvas corner. The anchor is the content corner that
     * faces the canvas corner (flips mirror about the anchor, so a flipped axis takes
     * the opposite content edge); rotation is reset so the corner sits flush. Crop,
     * flips and the orientation override are kept.
     */
    fun pip(t: ClipTransform, corner: PipCorner): ClipTransform {
        val right = corner == PipCorner.TOP_RIGHT || corner == PipCorner.BOTTOM_RIGHT
        val bottom = corner == PipCorner.BOTTOM_LEFT || corner == PipCorner.BOTTOM_RIGHT
        val edge = 0.5 - PIP_MARGIN
        return t.copy(
            mode = ClipTransform.Mode.CUSTOM,
            anchor = NormPoint(if (right != t.flipX) 1.0 else 0.0, if (bottom != t.flipY) 1.0 else 0.0),
            position = NormPoint(if (right) edge else -edge, if (bottom) edge else -edge),
            scale = PIP_SCALE,
            rotationDeg = 0.0,
        )
    }

    /** WP 3.2 "Tam ekran": back from a PiP to the automatic full-canvas FILL. */
    fun fullScreen(t: ClipTransform) = fill(t)

    /** A quarter turn clockwise (FIT/FILL re-fit the turned content by themselves). */
    fun rotate90(t: ClipTransform) = t.copy(rotationDeg = ClipTransform.wrapDegrees(t.rotationDeg + 90.0))

    fun flipHorizontal(t: ClipTransform) = t.copy(flipX = !t.flipX)

    fun flipVertical(t: ClipTransform) = t.copy(flipY = !t.flipY)

    /** "Reset": pan / zoom / rotation back to the default FILL; flips, crop and orientation stay. */
    fun resetFraming(t: ClipTransform) = ClipTransform.DEFAULT.copy(
        sourceOrientation = t.sourceOrientation, crop = t.crop, flipX = t.flipX, flipY = t.flipY,
    )

    /** "Back to original": everything default (the missing-field transform). */
    fun original(): ClipTransform = ClipTransform.DEFAULT

    /** The numeric sheet's values for a CUSTOM [t]: scale %, X %, Y % (of the canvas), angle. */
    data class Numeric(val scalePct: Double, val xPct: Double, val yPct: Double, val angleDeg: Double)

    fun numericOf(t: ClipTransform) = Numeric(t.scale * 100.0, t.position.x * 100.0, t.position.y * 100.0, t.rotationDeg)

    fun withNumeric(t: ClipTransform, n: Numeric) = t.copy(
        mode = ClipTransform.Mode.CUSTOM,
        scale = n.scalePct / 100.0,
        position = NormPoint(n.xPct / 100.0, n.yPct / 100.0),
        rotationDeg = n.angleDeg,
    ).sanitized()
}
