package com.ritim.ritimcraw.ui.timeline

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * TL-M3/TL-M4a: the timeline's ZOOM rules — pinch scaling and
 * fit-to-screen — as pure arithmetic (JVM-testable headless; the
 * gesture/animation WIRING lives in TimelineScreen and is device-verified,
 * the same split as [TimelineGeometry]). No Android imports.
 *
 * UNIT: zoom is stored as DP PER FRAME (a density-independent Float that
 * survives rotation and process death in rememberSaveable); the screen
 * converts to pxPerFrame (dp * density) and feeds it to
 * [TimelineGeometry]/[TimelineViewport].
 *
 * THE RANGE (TL-M4a: FIXED, independent of the timeline's length):
 *  - [DEFAULT_DP_PER_FRAME] = 4: the pre-zoom fixed scale, so first open
 *    looks exactly like it always did.
 *  - [MAX_DP_PER_FRAME] = 64: one frame ≈ 64dp wide — frame-level (and
 *    with the ruler's centisecond labels, sub-second) detail.
 *  - [MIN_DP_PER_FRAME] = 0.0001: the ABSOLUTE floor (432000 frames — 2h @
 *    60fps — still spans only 43dp at it). The USER-facing floor is higher:
 *    [clamp] never lets a pinch go below the FIT zoom (everything
 *    visible) — zooming out past "all of it on screen" shows only empty
 *    space.
 *
 * THE CAP IS GONE. TL-M3 additionally bounded MAX by `200000px / (length *
 * density)` because Compose cannot lay out a size above ~262143px and the
 * timeline was one `length * pxPerFrame`-wide content box: a 10-minute
 * project topped out at 3.7dp/frame, a 2-hour one at ~0.3dp/frame (no
 * frame-accurate cut, no sub-second ruler label). TL-M4a's centre-fixed
 * playhead and virtualised viewport ([TimelineViewport]) lay out nothing
 * wider than the viewport, so the range above holds for every length.
 */
object TimelineZoom {

    const val DEFAULT_DP_PER_FRAME = 4f
    const val MAX_DP_PER_FRAME = 64f
    const val MIN_DP_PER_FRAME = 0.0001f

    /** Relative tolerance for "is at a limit" / "is at fit" comparisons. */
    private const val LIMIT_TOLERANCE = 0.005f
    private const val FIT_TOLERANCE = 0.025f

    /** Which end of the zoom range a value sits at (the haptic's data). */
    enum class Limit { NONE, MIN, MAX }

    private fun safeDensity(density: Float): Float =
        if (density.isFinite() && density > 0f) density else 1f

    private fun safeLength(lengthFrames: Double): Double =
        if (lengthFrames.isFinite() && lengthFrames > 0.0) lengthFrames else 0.0

    /**
     * The zoom that makes the whole timeline span the visible width:
     * viewport / length, in dp per frame, within the legal range. There is
     * NO scroll tail (the playhead is centre-fixed; nothing needs to
     * breathe past the end). An empty timeline or an unmeasured viewport
     * answers [DEFAULT_DP_PER_FRAME].
     */
    fun fitDpPerFrame(lengthFrames: Double, viewportPx: Float, density: Float): Float {
        val len = safeLength(lengthFrames)
        val usable = if (viewportPx.isFinite()) viewportPx else 0f
        if (len <= 0.0 || usable <= 0f) return DEFAULT_DP_PER_FRAME
        val raw = (usable / len / safeDensity(density)).toFloat()
        return raw.coerceIn(MIN_DP_PER_FRAME, MAX_DP_PER_FRAME)
    }

    /**
     * The user-facing LOWER bound: the fit zoom, but never forcing a
     * short timeline BELOW the default (when fit > default the floor is
     * the default — pinching out of a 90-frame timeline stops at the
     * familiar scale).
     */
    fun minDpPerFrame(lengthFrames: Double, viewportPx: Float, density: Float): Float {
        val fit = fitDpPerFrame(lengthFrames, viewportPx, density)
        return min(DEFAULT_DP_PER_FRAME, max(MIN_DP_PER_FRAME, fit))
    }

    /**
     * A zoom request mapped into the legal range: NaN/∞/non-positive
     * answers the default first, then the value is held to
     * [[minDpPerFrame], [MAX_DP_PER_FRAME]].
     */
    fun clamp(dpPerFrame: Float, lengthFrames: Double, viewportPx: Float, density: Float): Float {
        val lower = minDpPerFrame(lengthFrames, viewportPx, density)
        val value = when {
            dpPerFrame.isNaN() -> DEFAULT_DP_PER_FRAME
            dpPerFrame == Float.POSITIVE_INFINITY -> MAX_DP_PER_FRAME
            dpPerFrame <= 0f -> lower
            else -> dpPerFrame
        }
        return value.coerceIn(lower, MAX_DP_PER_FRAME)
    }

    /**
     * The zoom the screen RENDERS with: only the fixed range — deliberately
     * NOT the fit floor. A saved zoom must not be silently re-fitted when
     * the timeline grows (that would change the scale under the user's
     * finger).
     */
    fun effectiveDpPerFrame(dpPerFrame: Float): Float {
        val value = if (dpPerFrame.isNaN()) DEFAULT_DP_PER_FRAME else dpPerFrame
        return value.coerceIn(MIN_DP_PER_FRAME, MAX_DP_PER_FRAME)
    }

    /**
     * A pinch step: [current] times [scaleFactor], clamped. A NaN,
     * infinite, zero or negative factor is "no change" (the gesture
     * detector can hand degenerate ratios when two pointers coincide) —
     * the current value comes back clamped, never a poisoned zoom.
     */
    fun applyPinch(
        current: Float,
        scaleFactor: Float,
        lengthFrames: Double,
        viewportPx: Float,
        density: Float,
    ): Float {
        val factor = if (scaleFactor.isFinite() && scaleFactor > 0f) scaleFactor else 1f
        val base = if (current.isFinite() && current > 0f) current else DEFAULT_DP_PER_FRAME
        return clamp(base * factor, lengthFrames, viewportPx, density)
    }

    /** Is [dpPerFrame] (within tolerance) the fit zoom? (The fit toggle's test.) */
    fun isFit(dpPerFrame: Float, lengthFrames: Double, viewportPx: Float, density: Float): Boolean {
        val fit = fitDpPerFrame(lengthFrames, viewportPx, density)
        return abs(dpPerFrame - fit) <= fit * FIT_TOLERANCE
    }

    /**
     * Which end of the legal range [dpPerFrame] sits at (within a small
     * relative tolerance) — the haptic limit-tick's input.
     */
    fun limitOf(dpPerFrame: Float, lengthFrames: Double, viewportPx: Float, density: Float): Limit {
        val lower = minDpPerFrame(lengthFrames, viewportPx, density)
        return when {
            dpPerFrame >= MAX_DP_PER_FRAME * (1f - LIMIT_TOLERANCE) -> Limit.MAX
            dpPerFrame <= lower * (1f + LIMIT_TOLERANCE) -> Limit.MIN
            else -> Limit.NONE
        }
    }
}
