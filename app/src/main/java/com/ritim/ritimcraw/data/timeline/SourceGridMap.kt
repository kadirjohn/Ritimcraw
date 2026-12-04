package com.ritim.ritimcraw.data.timeline

import kotlin.math.ceil
import kotlin.math.floor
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
     * from the frame that CONTAINS [start] to the last frame that begins before
     * the range ends (never below the frame the identity mapping would show at
     * `start + length - 1`), clamped to the real bounds.
     *
     * WP 4.2: the low edge is the frame containing [start] (floor), not the
     * frame rounded to it: a split of a retimed clip starts its right piece at
     * a fractional source position, and the frame the unsplit clip showed
     * there must stay reachable (the pieces' frames concatenate to the
     * unsplit clip's). It differs from the old rounded bound only when the
     * start falls past a frame's middle (fractional starts, retimed pieces).
     */
    fun coveredFrames(start: Double, length: Double): IntRange {
        val lo = floor(sourcePosAt(start) + 1e-9).toInt().coerceIn(0, frameCount - 1)
        val endSrc = ceil(sourcePosAt(start + length) - 1e-9).toInt() - 1
        val hi = maxOf(lo, sourceFrameAt(start + length - 1.0), endSrc).coerceIn(0, frameCount - 1)
        return lo..maxOf(lo, hi)
    }
}
