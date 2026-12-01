package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineOps
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * TL-M4a: the CENTER-FIXED playhead's virtual viewport, as pure
 * arithmetic (JVM-testable headless; the pointer/animation WIRING lives in
 * TimelineScreen and is device-verified — the same split as
 * [TimelineGeometry]). No Android imports.
 *
 * THE MODEL. The playhead sits at the lane area's horizontal centre
 * ([centerX]); "scrolling" IS changing the playhead frame. Every on-screen
 * x is derived from the frame DISTANCE to the playhead:
 *
 *     x = centerX + (frame - playhead) * pxPerFrame
 *
 * so no layout anywhere is as wide as the timeline. The old design laid out
 * a `length * pxPerFrame` content box inside a horizontalScroll and hit
 * Compose's ~262143px layout ceiling, which forced a zoom cap that shrank
 * with the timeline's length (a 2h project could not zoom to frame level at
 * all). Here the widest thing ever laid out is the viewport.
 *
 * PRECISION. A frame × pxPerFrame product is not safe in Float for big
 * numbers (6e7 > 2^24: a Float frame loses whole frames). Everything here
 * subtracts the playhead in DOUBLE first — the RELATIVE distance is small
 * even when the absolute frame is huge — and only then narrows to Float.
 */
object TimelineViewport {

    /** Largest on-screen offset handed back (keeps every result finite). */
    private const val PX_LIMIT = 1.0e12

    private fun validScale(pxPerFrame: Float): Boolean = pxPerFrame.isFinite() && pxPerFrame > 0f

    /**
     * The screen x of [frame] as a Double (hit tests compare edges that can
     * lie far outside the viewport, where a Float would round). A degenerate
     * scale/frame/playhead collapses the distance to 0 → [centerX].
     */
    fun frameToScreenXDouble(frame: Double, playhead: Double, centerX: Float, pxPerFrame: Float): Double {
        if (!validScale(pxPerFrame) || !frame.isFinite() || !playhead.isFinite()) return centerX.toDouble()
        val offset = ((frame - playhead) * pxPerFrame).coerceIn(-PX_LIMIT, PX_LIMIT)
        return centerX.toDouble() + offset
    }

    /** [frameToScreenXDouble], narrowed to Float for drawing/placement. */
    fun frameToScreenX(frame: Double, playhead: Double, centerX: Float, pxPerFrame: Float): Float =
        frameToScreenXDouble(frame, playhead, centerX, pxPerFrame).toFloat()

    /**
     * The (continuous) frame under screen x [x] — the inverse of
     * [frameToScreenX]. A degenerate scale answers the playhead itself.
     */
    fun screenXToFrame(x: Float, playhead: Double, centerX: Float, pxPerFrame: Float): Double {
        if (!validScale(pxPerFrame) || !x.isFinite() || !playhead.isFinite()) {
            return if (playhead.isFinite()) playhead else 0.0
        }
        return playhead + (x.toDouble() - centerX.toDouble()) / pxPerFrame
    }

    /**
     * The frames a lane viewport shows: the playhead ± half the viewport,
     * widened by [marginPx] each side (so a label centred on a just-
     * offscreen tick still paints). NOT floored at 0 — the playhead may sit
     * near the start and the left half of the viewport then shows frames
     * before 0 (empty); consumers (the ruler) clamp to 0..length
     * themselves. A degenerate scale answers the empty window at the
     * playhead.
     */
    fun visibleFrameRange(
        playhead: Double,
        viewportPx: Float,
        pxPerFrame: Float,
        marginPx: Float,
    ): TimelineGeometry.FrameWindow {
        if (!validScale(pxPerFrame) || !playhead.isFinite() || !viewportPx.isFinite()) {
            val p = if (playhead.isFinite()) playhead else 0.0
            return TimelineGeometry.FrameWindow(p, p)
        }
        val margin = if (marginPx.isFinite() && marginPx > 0f) marginPx else 0f
        val half = (viewportPx.toDouble() / 2.0 + margin) / pxPerFrame
        return TimelineGeometry.FrameWindow(playhead - half, playhead + half)
    }

    /** The playhead held to 0..[length] (NaN and an empty/NaN length → 0). */
    fun clampPlayhead(frame: Double, length: Double): Double {
        if (!frame.isFinite()) return 0.0
        val top = if (length.isFinite() && length > 0.0) length else 0.0
        return frame.coerceIn(0.0, top)
    }

    /**
     * The frames the PLAYHEAD moves for a finger drag of [dxPx]: the content
     * follows the finger, so a drag to the right brings EARLIER time under
     * the centre — `playhead += scrubDelta(dx)` is negative for dx > 0.
     * Degenerate input is 0 (no movement).
     */
    fun scrubDelta(dxPx: Float, pxPerFrame: Float): Double {
        if (!validScale(pxPerFrame) || !dxPx.isFinite()) return 0.0
        return -(dxPx.toDouble() / pxPerFrame)
    }

    /**
     * A clip's rectangle on the lane viewport, CLIPPED to it. [left]/[right]
     * are the visible slice in viewport px (0..viewportPx); [fullLeft]/
     * [fullRight] are the clip's true edges (Double — may lie millions of px
     * outside). The block is laid out as the SLICE only (never the full
     * width: a 64dp/frame × 1h clip is tens of millions of px), and
     * [clippedStart]/[clippedEnd] say which end of the clip is NOT the slice
     * edge (so the block rounds/borders only the true ends).
     */
    data class ClipScreenRect(
        val left: Float,
        val right: Float,
        val fullLeft: Double,
        val fullRight: Double,
    ) {
        val clippedStart: Boolean get() = left.toDouble() > fullLeft
        val clippedEnd: Boolean get() = right.toDouble() < fullRight
        val width: Float get() = right - left
    }

    /**
     * [clip]'s viewport-clipped rectangle, or null when nothing of it is
     * on screen (completely outside, merely touching an edge, zero width,
     * or a degenerate scale/viewport).
     */
    fun clipRectOnScreen(
        clip: TimelineClip,
        playhead: Double,
        centerX: Float,
        pxPerFrame: Float,
        viewportPx: Float,
    ): ClipScreenRect? {
        if (!validScale(pxPerFrame) || !viewportPx.isFinite() || viewportPx <= 0f) return null
        val fullLeft = frameToScreenXDouble(clip.timelineRange.start, playhead, centerX, pxPerFrame)
        val fullRight = frameToScreenXDouble(clip.timelineRange.end, playhead, centerX, pxPerFrame)
        val left = max(fullLeft, 0.0)
        val right = min(fullRight, viewportPx.toDouble())
        if (right <= left) return null
        return ClipScreenRect(left.toFloat(), right.toFloat(), fullLeft, fullRight)
    }

    /**
     * The playhead's auto-scroll speed in FRAMES PER SECOND while a clip is
     * dragged with the finger at [fingerX]: 0 in the middle, ramping
     * linearly from 0 at the edge zone's inner boundary to ±[maxFramesPerSec]
     * at (and beyond) the viewport edge. Positive = time moves forward (the
     * finger is at the right edge). The zones are capped at half the
     * viewport so they never overlap. Degenerate input is 0.
     */
    fun autoScrollVelocity(
        fingerX: Float,
        viewportPx: Float,
        edgeZonePx: Float,
        maxFramesPerSec: Double,
    ): Double {
        if (!fingerX.isFinite() || !viewportPx.isFinite() || viewportPx <= 0f) return 0.0
        if (!edgeZonePx.isFinite() || edgeZonePx <= 0f) return 0.0
        if (!maxFramesPerSec.isFinite() || maxFramesPerSec <= 0.0) return 0.0
        val zone = min(edgeZonePx, viewportPx / 2f)
        return when {
            fingerX < zone -> -maxFramesPerSec * ((zone - fingerX) / zone).coerceAtMost(1f)
            fingerX > viewportPx - zone ->
                maxFramesPerSec * ((fingerX - (viewportPx - zone)) / zone).coerceAtMost(1f)
            else -> 0.0
        }
    }

    /**
     * Does a ruler label centred at [labelCenter] (half its width
     * [labelHalfWidth]) collide with a blocked horizontal band
     * [[bandStart], [bandEnd]] — the playhead's timecode, the pinned total
     * duration — once [gutterPx] of air is required between them? Colliding
     * labels are not drawn. An empty (end < start) or non-finite band blocks
     * nothing.
     */
    fun overlapsBand(
        labelCenter: Float,
        labelHalfWidth: Float,
        bandStart: Float,
        bandEnd: Float,
        gutterPx: Float,
    ): Boolean {
        if (!labelCenter.isFinite() || !labelHalfWidth.isFinite() ||
            !bandStart.isFinite() || !bandEnd.isFinite() || bandEnd < bandStart
        ) {
            return false
        }
        val gutter = if (gutterPx.isFinite() && gutterPx > 0f) gutterPx else 0f
        return labelCenter + labelHalfWidth + gutter > bandStart &&
            labelCenter - labelHalfWidth - gutter < bandEnd
    }

    /**
     * TL-S1: the opacity (0..1) of a ruler label (or dot) whose centre is
     * [distancePx] from a readout band's centre. Inside the band
     * (distance <= [bandHalfPx]) it is 0; past [bandHalfPx] + [fadeWidthPx] it
     * is 1; between, a smoothstep — so a label sliding toward the playhead's
     * timecode fades out instead of popping. Monotone, symmetric around the
     * middle of the fade zone (0.5 there). A [fadeWidthPx] <= 0 is the old
     * hard step. NaN / infinite input cannot be judged: fully visible (the
     * [overlapsBand] garbage rule). Allocation-free.
     */
    fun labelFade(distancePx: Float, bandHalfPx: Float, fadeWidthPx: Float): Float {
        if (!distancePx.isFinite() || !bandHalfPx.isFinite() || !fadeWidthPx.isFinite()) return 1f
        val distance = abs(distancePx)
        val half = if (bandHalfPx > 0f) bandHalfPx else 0f
        if (fadeWidthPx <= 0f) return if (distance > half) 1f else 0f
        val t = ((distance - half) / fadeWidthPx).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /**
     * TL-S1: [labelFade] for a label centred at [labelCenter] (half width
     * [labelHalfWidth]) against the band [[bandStart], [bandEnd]] with
     * [gutterPx] of air — exactly the [overlapsBand] collision rule as the
     * fade's zero point (fade == 0 iff the label would have been blocked), so
     * the fade only softens the old cut. An empty / non-finite band is 1.
     */
    fun bandFade(
        labelCenter: Float,
        labelHalfWidth: Float,
        bandStart: Float,
        bandEnd: Float,
        gutterPx: Float,
        fadeWidthPx: Float,
    ): Float {
        if (!labelCenter.isFinite() || !labelHalfWidth.isFinite() ||
            !bandStart.isFinite() || !bandEnd.isFinite() || bandEnd < bandStart
        ) {
            return 1f
        }
        val gutter = if (gutterPx.isFinite() && gutterPx > 0f) gutterPx else 0f
        val bandCenter = (bandStart + bandEnd) / 2f
        val reach = (bandEnd - bandStart) / 2f + labelHalfWidth + gutter
        return labelFade(labelCenter - bandCenter, reach, fadeWidthPx)
    }

    /**
     * TL-M4a follow-up F5: one auto-scroll step of the MOVE drag. The playhead
     * advances by [velocityFramesPerSec] x [dtSec] and is held to
     * 0..min([liveLength], [moveLimit]) — [moveLimit] is the bound frozen at
     * gesture start ([TimelineGeometry.moveStartLimit]); the live length grows
     * with the dragged clip, so bounding by it alone let the scroll chase the
     * clip forever. NaN velocity/dt = no movement.
     */
    fun autoScrollPlayhead(
        current: Double,
        velocityFramesPerSec: Double,
        dtSec: Double,
        liveLength: Double,
        moveLimit: Double,
    ): Double {
        val ceiling = min(
            if (liveLength.isFinite()) liveLength else 0.0,
            if (moveLimit.isFinite()) moveLimit else 0.0,
        )
        val delta = if (velocityFramesPerSec.isFinite() && dtSec.isFinite()) {
            velocityFramesPerSec * dtSec
        } else {
            0.0
        }
        return clampPlayhead(current + delta, ceiling)
    }

    /**
     * TL-M4a follow-up F6: a TalkBack / accessibility `scrollBy` of [dxPx]
     * (positive = later content = time forward) -> the new playhead, rounded
     * to a whole frame and held to 0..[length]; null when nothing moved (a
     * wall, a sub-frame scroll, garbage input) so the semantics action can
     * answer `false`.
     */
    fun scrollByPixels(playhead: Double, dxPx: Float, pxPerFrame: Float, length: Double): Double? {
        if (!playhead.isFinite() || !dxPx.isFinite() || !validScale(pxPerFrame)) return null
        if (!length.isFinite() || length <= 0.0) return null
        val target = clampPlayhead(Math.round(playhead + dxPx.toDouble() / pxPerFrame).toDouble(), length)
        return if (target == playhead) null else target
    }

    /**
     * TL-M4b: the left px of the "+" add button — [gapPx] right of the last
     * clip's end — or null when that end is not inside the viewport
     * (0..[viewportPx], edges included) or, with a [sizePx], when the whole
     * button would not fit before the right edge: the button belongs to the
     * visible clip end and is not drawn when the end has scrolled away.
     * Garbage = null.
     */
    fun addButtonLeft(
        endFrame: Double,
        playhead: Double,
        centerX: Float,
        pxPerFrame: Float,
        viewportPx: Float,
        gapPx: Float,
        sizePx: Float = 0f,
    ): Float? {
        if (!endFrame.isFinite() || !playhead.isFinite() || !validScale(pxPerFrame)) return null
        if (!viewportPx.isFinite() || viewportPx <= 0f || !centerX.isFinite()) return null
        val endX = frameToScreenXDouble(endFrame, playhead, centerX, pxPerFrame)
        if (endX < 0.0 || endX > viewportPx.toDouble()) return null
        val gap = if (gapPx.isFinite() && gapPx > 0f) gapPx else 0f
        val size = if (sizePx.isFinite() && sizePx > 0f) sizePx else 0f
        // (audit) the WHOLE button must fit: a half-cut "+" at the right edge
        // is hidden until the end scrolls in (the toolbar's Add stays).
        if (size > 0f && endX + gap + size > viewportPx.toDouble()) return null
        return (endX + gap).toFloat()
    }

    /**
     * TL-M4a follow-up F8: may the pinned total-duration readout be drawn? It
     * yields (is hidden) when it would come within [gutterPx] of the playhead
     * timecode in the middle — a big font scale makes the two readouts wide
     * enough to collide on a phone. [playheadHalfPx] is the playhead
     * readout's half width, [totalBandPx] the total readout's whole width.
     * An unmeasured/garbage viewport cannot be judged: it stays visible.
     */
    fun totalTimecodeFits(
        viewportPx: Float,
        playheadHalfPx: Float,
        totalBandPx: Float,
        gutterPx: Float,
    ): Boolean {
        if (!viewportPx.isFinite() || viewportPx <= 0f ||
            !playheadHalfPx.isFinite() || !totalBandPx.isFinite()
        ) {
            return true
        }
        val center = viewportPx / 2f
        return !overlapsBand(
            labelCenter = viewportPx - totalBandPx / 2f,
            labelHalfWidth = totalBandPx / 2f,
            bandStart = center - playheadHalfPx,
            bandEnd = center + playheadHalfPx,
            gutterPx = gutterPx,
        )
    }

    /**
     * The playhead's snap: [TimelineOps.snap] (the SAME loop and tie rule
     * the clip drags use), named for what it snaps. A candidate within
     * [thresholdFrames] wins, ties toward the earlier point.
     */
    fun snapPlayhead(frame: Double, candidates: List<Double>, thresholdFrames: Double): Double =
        TimelineOps.snap(frame, candidates, thresholdFrames)

    // -----------------------------------------------------------------
    // Virtualisation: which clips are COMPOSED
    // -----------------------------------------------------------------

    /**
     * The coarse bucket the playhead is in: `round(playhead / stepFrames)`.
     * The composed clip set is a function of the BUCKET, so during playback
     * (the playhead moves every frame) the set — and with it every lane /
     * block recomposition — changes only once per [stepFrames], never per
     * frame. Degenerate step/playhead → bucket 0.
     */
    fun windowBucket(playhead: Double, stepFrames: Double): Long {
        if (!playhead.isFinite() || !stepFrames.isFinite() || stepFrames <= 0.0) return 0L
        return floor(playhead / stepFrames + 0.5).toLong()
    }

    /**
     * The frame window a [bucket] composes: the bucket centre ± (half the
     * viewport + [marginPx]) ± half a step. The half-step slack is exactly
     * the playhead's maximum distance from its bucket centre, so the window
     * ALWAYS covers [visibleFrameRange] (+ margin) for every playhead in the
     * bucket — nothing on screen is ever uncomposed.
     */
    fun composeWindow(
        bucket: Long,
        stepFrames: Double,
        viewportPx: Float,
        pxPerFrame: Float,
        marginPx: Float,
    ): TimelineGeometry.FrameWindow {
        val centre = if (stepFrames.isFinite() && stepFrames > 0.0) bucket * stepFrames else 0.0
        val slack = if (stepFrames.isFinite() && stepFrames > 0.0) stepFrames / 2.0 else 0.0
        if (!validScale(pxPerFrame) || !viewportPx.isFinite()) {
            return TimelineGeometry.FrameWindow(centre - slack, centre + slack)
        }
        val margin = if (marginPx.isFinite() && marginPx > 0f) marginPx else 0f
        val half = (viewportPx.toDouble() / 2.0 + margin) / pxPerFrame + slack
        return TimelineGeometry.FrameWindow(centre - half, centre + half)
    }

    /** True when the clip overlaps [window] (shared edges don't count). */
    fun intersects(clip: TimelineClip, window: TimelineGeometry.FrameWindow): Boolean =
        clip.timelineRange.end > window.start && clip.timelineRange.start < window.end
}
