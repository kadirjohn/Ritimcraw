package com.ritim.ritimcraw.data.timeline

import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * THE project-grid -> source-frame conversion (plan WP 4.1): one function
 * both [TimelineExportPlan] and [TimelineRenderPlan] call, so the two plans
 * can never drift apart. A project-grid position `p` (sourceRange units, the
 * timebase contract) shows source frame
 *
 *   round(p * sourceFps / projectRate)   clamped to [0, frameCount - 1]
 *
 * — the export plan's frame-nearest mapping, the exact same expression
 * (same operand order, same roundToInt), so every existing project keeps its
 * bytes. A time-mapped clip feeds the fractional position its time map
 * produces ([ClipTimeSampler]); a plain clip feeds `sourceRange.start + j`.
 */
class SourceGridMap(
    /** The source's MEASURED fps (the honest gate already passed). */
    val sourceFps: Double,
    /** The project's exact grid rate (`output.rate.value`). */
    val projectRate: Double,
    /** The source's real frame count (> 0). */
    val frameCount: Int,
) {
    /** The source frame shown at project-grid position [projectPos]. */
    fun sourceFrameAt(projectPos: Double): Int =
        (projectPos * sourceFps / projectRate).roundToInt().coerceIn(0, frameCount - 1)

    /** [projectPos] on the source's own grid (fractional source frame), unclamped. */
    fun sourcePosAt(projectPos: Double): Double = projectPos * sourceFps / projectRate

    /**
     * The source frames a project-grid range [start, start + length) covers:
     * from the frame shown at [start] to the last frame that begins before the
     * range ends (never below the frame the identity mapping would show at
     * `start + length - 1`), clamped to the real bounds.
     */
    fun coveredFrames(start: Double, length: Double): IntRange {
        val lo = sourceFrameAt(start)
        val endSrc = ceil(sourcePosAt(start + length) - 1e-9).toInt() - 1
        val hi = maxOf(lo, sourceFrameAt(start + length - 1.0), endSrc).coerceIn(0, frameCount - 1)
        return lo..maxOf(lo, hi)
    }
}
