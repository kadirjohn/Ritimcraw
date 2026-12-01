package com.ritim.ritimcraw.ui.timeline

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * TL-M3: the timeline's ZOOM rules — pinch scaling, fit-to-screen and the
 * focal-point-anchored scroll, as pure arithmetic (JVM-testable headless;
 * the gesture/animation WIRING lives in TimelineScreen and is
 * device-verified, the same split as [TimelineGeometry]). No Android
 * imports.
 *
 * UNIT: zoom is stored as DP PER FRAME (a density-independent Float that
 * survives rotation and process death in rememberSaveable); the screen
 * converts to pxPerFrame (dp * density) and feeds it to
 * [TimelineGeometry] exactly as the fixed scale used to flow.
 *
 * THE RANGE, and why:
 *  - [DEFAULT_DP_PER_FRAME] = 4: the pre-zoom fixed scale, so first open
 *    looks exactly like it always did.
 *  - [MAX_DP_PER_FRAME] = 64: one frame ≈ 64dp wide — frame-level (and
 *    with the ruler's centisecond labels, sub-second) detail.
 *  - [MIN_DP_PER_FRAME] = 0.0001: the ABSOLUTE floor. The brief's 0.02-0.05
 *    cannot fit a long timeline (2h @ 60fps = 432000 frames: 0.02 dp/frame
 *    would be 8640dp wide), so the floor is derived from "the longest
 *    realistic timeline still fits a narrow phone": 432000 * 0.0001 =
 *    43dp (even 8h @ 60fps = 173dp). The USER-facing floor is higher:
 *    [clamp] never lets a pinch go below the fit zoom (everything
 *    visible) — zooming out past "all of it on screen" shows only empty
 *    space.
 *
 * THE CONTENT-WIDTH CAP (the crash trap): Compose layout constraints
 * represent a size on one axis in at most ~18 bits (262143px); a
 * Modifier.width / horizontalScroll child wider than that crashes with
 * "Can't represent a size of N". The timeline's content width is
 * length * pxPerFrame + tail, so the MAX zoom is additionally bounded by
 * [SAFE_CONTENT_PX] / (length * density) — a long timeline simply cannot
 * be zoomed as far as a short one. (The alternative — virtualised lanes
 * with a custom layout — is a much larger change; the cap is the v1
 * answer. The same cap also protects a SAVED zoom after the timeline
 * grows: [effectiveDpPerFrame].) 200000 leaves ~60000px of slack under
 * the hard ceiling for the tail and rounding.
 */
object TimelineZoom {

    const val DEFAULT_DP_PER_FRAME = 4f
    const val MAX_DP_PER_FRAME = 64f
    const val MIN_DP_PER_FRAME = 0.0001f

    /** Content-width budget in px (see the object KDoc, the crash trap). */
    const val SAFE_CONTENT_PX = 200_000f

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
     * The highest zoom the content-width cap allows for [lengthFrames]
     * (and never above [MAX_DP_PER_FRAME]). Never below the absolute min.
     */
    fun maxDpPerFrame(lengthFrames: Double, density: Float): Float {
        val len = safeLength(lengthFrames)
        if (len <= 0.0) return MAX_DP_PER_FRAME
        val cap = (SAFE_CONTENT_PX / (len * safeDensity(density))).toFloat()
        return min(MAX_DP_PER_FRAME, cap).coerceAtLeast(MIN_DP_PER_FRAME)
    }

    /**
     * The zoom that makes the whole timeline fit the visible width:
     * (viewport - tail) / length, in dp per frame, within the legal range
     * (never below the absolute min, never above the cap). An empty
     * timeline or an unmeasured/too-small viewport answers
     * [DEFAULT_DP_PER_FRAME].
     */
    fun fitDpPerFrame(
        lengthFrames: Double,
        viewportPx: Float,
        density: Float,
        tailPx: Float,
    ): Float {
        val len = safeLength(lengthFrames)
        val usable = (if (viewportPx.isFinite()) viewportPx else 0f) -
            (if (tailPx.isFinite() && tailPx > 0f) tailPx else 0f)
        if (len <= 0.0 || usable <= 0f) return DEFAULT_DP_PER_FRAME
        val raw = (usable / len / safeDensity(density)).toFloat()
        return raw.coerceIn(MIN_DP_PER_FRAME, maxDpPerFrame(len, density))
    }

    /**
     * The user-facing LOWER bound: the fit zoom, but never forcing a
     * short timeline BELOW the default (when fit > default the floor is
     * the default — pinching out of a 90-frame timeline stops at the
     * familiar scale).
     */
    fun minDpPerFrame(
        lengthFrames: Double,
        viewportPx: Float,
        density: Float,
        tailPx: Float,
    ): Float {
        val upper = maxDpPerFrame(lengthFrames, density)
        val fit = fitDpPerFrame(lengthFrames, viewportPx, density, tailPx)
        return min(DEFAULT_DP_PER_FRAME, max(MIN_DP_PER_FRAME, fit)).coerceAtMost(upper)
    }

    /**
     * A zoom request mapped into the legal range: NaN/∞/non-positive
     * answers the default first, then the value is held to
     * [[minDpPerFrame], [maxDpPerFrame]].
     */
    fun clamp(
        dpPerFrame: Float,
        lengthFrames: Double,
        viewportPx: Float,
        density: Float,
        tailPx: Float = 0f,
    ): Float {
        val upper = maxDpPerFrame(lengthFrames, density)
        val lower = minDpPerFrame(lengthFrames, viewportPx, density, tailPx)
        val value = when {
            dpPerFrame.isNaN() -> DEFAULT_DP_PER_FRAME
            dpPerFrame == Float.POSITIVE_INFINITY -> upper
            dpPerFrame <= 0f -> lower
            else -> dpPerFrame
        }
        return value.coerceIn(lower, upper)
    }

    /**
     * The zoom the screen RENDERS with: only the crash cap and the
     * absolute floor — deliberately NOT the fit floor. A saved zoom must
     * not be silently re-fitted when the timeline grows (that would
     * change the scale under the user's finger); it only must never
     * exceed the content-width ceiling.
     */
    fun effectiveDpPerFrame(dpPerFrame: Float, lengthFrames: Double, density: Float): Float {
        val value = if (dpPerFrame.isNaN()) DEFAULT_DP_PER_FRAME else dpPerFrame
        return value.coerceIn(MIN_DP_PER_FRAME, maxDpPerFrame(lengthFrames, density))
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
        tailPx: Float = 0f,
    ): Float {
        val factor = if (scaleFactor.isFinite() && scaleFactor > 0f) scaleFactor else 1f
        val base = if (current.isFinite() && current > 0f) current else DEFAULT_DP_PER_FRAME
        return clamp(base * factor, lengthFrames, viewportPx, density, tailPx)
    }

    /** Is [dpPerFrame] (within tolerance) the fit zoom? (The fit toggle's test.) */
    fun isFit(
        dpPerFrame: Float,
        lengthFrames: Double,
        viewportPx: Float,
        density: Float,
        tailPx: Float,
    ): Boolean {
        val fit = fitDpPerFrame(lengthFrames, viewportPx, density, tailPx)
        return abs(dpPerFrame - fit) <= fit * FIT_TOLERANCE
    }

    /**
     * Which end of the legal range [dpPerFrame] sits at (within a small
     * relative tolerance) — the haptic limit-tick's input. A value held
     * down by the content-width cap counts as MAX (the user cannot go
     * further in).
     */
    fun limitOf(
        dpPerFrame: Float,
        lengthFrames: Double,
        viewportPx: Float,
        density: Float,
        tailPx: Float = 0f,
    ): Limit {
        val lower = minDpPerFrame(lengthFrames, viewportPx, density, tailPx)
        val upper = maxDpPerFrame(lengthFrames, density)
        return when {
            dpPerFrame >= upper * (1f - LIMIT_TOLERANCE) -> Limit.MAX
            dpPerFrame <= lower * (1f + LIMIT_TOLERANCE) -> Limit.MIN
            else -> Limit.NONE
        }
    }

    /**
     * The new horizontal scroll (px) that keeps the FRAME under the
     * focal point fixed across a scale change:
     *   focalFrame = (oldScroll + focalX) / oldPx
     *   newScroll  = focalFrame * newPx - focalX, floored at 0.
     * [focalX] is relative to the scroll viewport's left edge (not the
     * content). Degenerate input (non-positive/NaN scales) leaves the
     * scroll as it was; a NaN/negative old scroll is treated as 0.
     */
    fun anchoredScroll(oldScroll: Float, oldPxPerFrame: Float, newPxPerFrame: Float, focalX: Float): Float {
        val scroll = if (oldScroll.isFinite() && oldScroll > 0f) oldScroll else 0f
        val focal = if (focalX.isFinite()) focalX else 0f
        if (!oldPxPerFrame.isFinite() || oldPxPerFrame <= 0f ||
            !newPxPerFrame.isFinite() || newPxPerFrame <= 0f
        ) {
            return if (oldScroll.isFinite() && oldScroll > 0f) oldScroll else 0f
        }
        val focalFrame = (scroll + focal) / oldPxPerFrame
        return (focalFrame * newPxPerFrame - focal).coerceAtLeast(0f)
    }
}
