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
 *    [clamp] never lets a pinch go below the FIT zoom, the zoom at which
 *    EVERY clip is on screen at EVERY playhead position (TL-Z1). It is finite
 *    and length-based, so the zoom-out is bounded ("not forever"), yet any
 *    number of clips can be shrunk onto one screen.
 *
 * WHY THE FIT IS HALF A VIEWPORT (TL-Z1): the playhead is centre-FIXED, and a
 * frame sits at `centerX + (frame - playhead) * pxPerFrame`. The timeline's
 * visible part therefore depends on the playhead: with the playhead at frame
 * 0 only the right half of the screen shows content, at the end only the
 * left half. The whole timeline is visible at every playhead position only
 * while `px <= (viewport/2 - margin) / length`. The old fit
 * (`viewport / length`) made the content exactly one viewport wide, so with
 * the playhead at an end HALF of it (10 clips: the last 5) was off-screen —
 * the owner's "there seems to be a limit to zooming out".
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

    /**
     * The breathing room kept between the timeline's far edge and the
     * screen's edge at the fit zoom (the end clip must not sit flush on
     * the bezel). In dp, so it scales with density.
     */
    const val FIT_MARGIN_DP = 12f

    /** Which end of the zoom range a value sits at (the haptic's data). */
    enum class Limit { NONE, MIN, MAX }

    private fun safeDensity(density: Float): Float =
        if (density.isFinite() && density > 0f) density else 1f

    private fun safeLength(lengthFrames: Double): Double =
        if (lengthFrames.isFinite() && lengthFrames > 0.0) lengthFrames else 0.0

    /**
     * The FIT zoom (TL-Z1), in dp per frame, within the legal range: the one
     * at which the whole timeline is on screen with the playhead ANYWHERE,
     * `px = (viewport/2 - margin) / length` ([FIT_MARGIN_DP] converted to px
     * by [density]). The playhead is centre-fixed, so content reaches at most
     * `viewport/2` to each side of it; the old `viewport / length` made the
     * content one full viewport wide and cut half of it off with the playhead
     * at an end. The Fit button's target.
     *
     * Degenerate inputs: an empty timeline or an unmeasured/non-finite
     * viewport answers [DEFAULT_DP_PER_FRAME]; a viewport so narrow that the
     * margin eats the half-viewport falls back to a quarter of the viewport
     * (`viewport/2 * 0.5`) so the answer stays positive.
     */
    fun fitDpPerFrame(lengthFrames: Double, viewportPx: Float, density: Float): Float {
        val len = safeLength(lengthFrames)
        val usable = if (viewportPx.isFinite()) viewportPx else 0f
        if (len <= 0.0 || usable <= 0f) return DEFAULT_DP_PER_FRAME
        val d = safeDensity(density)
        val half = usable / 2f
        val room = half - FIT_MARGIN_DP * d
        val span = if (room > 0f) room else half * 0.5f
        val raw = (span / len / d).toFloat()
        return if (raw.isFinite()) raw.coerceIn(MIN_DP_PER_FRAME, MAX_DP_PER_FRAME) else MIN_DP_PER_FRAME
    }

    /**
     * The user-facing LOWER bound: the fit zoom ([fitDpPerFrame], everything
     * visible at any playhead position), but never forcing a short timeline
     * BELOW the default (when fit > default the floor is the default — pinching
     * out of a 90-frame timeline stops at the familiar scale, and a single
     * clip does not shrink needlessly). Finite and length-based: zooming out
     * is bounded, just never short of "all of it on one screen".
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
