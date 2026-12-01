package com.ritim.ritimcraw.ui.timeline

import kotlin.math.floor

/**
 * TL-M4b: the transport's one-frame step and press-and-hold repeat, as pure
 * rules (JVM-testable headless; the pointer wiring lives in TimelineChrome
 * and is device-verified). No Android imports.
 *
 * The concept (a frame-accurate editor steps by exactly one frame, and holding
 * the button auto-repeats, accelerating) is the industry-standard transport
 * behaviour; the numbers are this app's own device-feel guesses, named below
 * so the owner tunes ONE place.
 */
object TimelineFrameStep {

    /** Which way a step walks. [sign] is the frame delta of one step. */
    enum class Direction(val sign: Int) { BACK(-1), FORWARD(1) }

    /** Held this long before the first repeat step (a tap is one step only). */
    const val INITIAL_DELAY_MS = 400L

    /** Wait between repeat steps after the initial hold: ~10 frames/s. */
    const val SLOW_INTERVAL_MS = 100L

    /** Wait between repeat steps once held [FAST_AFTER_MS]: ~20 frames/s. */
    const val FAST_INTERVAL_MS = 50L

    /** Total held time (from the press) at which the repeat accelerates. */
    const val FAST_AFTER_MS = 1500L

    /**
     * The last WHOLE frame the playhead may rest on: `floor(length)` for a
     * usable length, 0 for an empty / NaN / infinite one (the rest position is
     * always a whole frame — a 100.5-frame timeline ends at 100).
     */
    private fun lastFrame(length: Double): Double =
        if (length.isFinite() && length > 0.0) floor(length) else 0.0

    /** The nearest whole frame to [frame], NaN reading as frame 0. */
    private fun wholeFrame(frame: Double): Double =
        if (frame.isNaN()) 0.0 else Math.round(frame).toDouble()

    /**
     * The playhead after ONE step: the playhead first sits on the nearest
     * whole frame (a mid-scrub fraction never survives a step), then moves
     * exactly one frame in [direction], held to 0..[length]. At an end the
     * step does not move (it clamps — the playhead never leaves the axis).
     * A NaN playhead reads as 0; an empty/NaN length pins the answer to 0.
     */
    fun next(playheadFrame: Double, direction: Direction, length: Double): Double {
        val top = lastFrame(length)
        val seated = wholeFrame(playheadFrame).coerceIn(0.0, top)
        return (seated + direction.sign).coerceIn(0.0, top)
    }

    /**
     * Is the playhead on the end [direction] walks into (0 for BACK, the last
     * whole frame for FORWARD)? An empty timeline is at both ends. The input
     * of [TimelineHaptics.shouldBoundaryTick].
     */
    fun atBoundary(frame: Double, direction: Direction, length: Double): Boolean {
        val top = lastFrame(length)
        val seated = wholeFrame(frame).coerceIn(0.0, top)
        return when (direction) {
            Direction.BACK -> seated <= 0.0
            Direction.FORWARD -> seated >= top
        }
    }

    /**
     * How long the repeat loop waits before its NEXT step, given the total
     * time the button has been held so far ([heldMs], from the press):
     *  - before [INITIAL_DELAY_MS]: the remainder of the initial hold (so the
     *    first repeat lands exactly at 400 ms);
     *  - then [SLOW_INTERVAL_MS] (~10 frames/s) until [FAST_AFTER_MS];
     *  - then [FAST_INTERVAL_MS] (~20 frames/s).
     * Always >= 1 so the loop always yields; a negative held time counts as
     * just pressed. The loop accumulates the returned waits into [heldMs].
     */
    fun repeatIntervalMs(heldMs: Long): Long {
        val held = heldMs.coerceAtLeast(0L)
        return when {
            held < INITIAL_DELAY_MS -> INITIAL_DELAY_MS - held
            held < FAST_AFTER_MS -> SLOW_INTERVAL_MS
            else -> FAST_INTERVAL_MS
        }
    }
}
