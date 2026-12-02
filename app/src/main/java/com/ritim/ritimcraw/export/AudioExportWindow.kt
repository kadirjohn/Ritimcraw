package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.timeline.AudioPlan

/**
 * The slice of the project mix an export encodes (WP 4.2, docs/AUDIO_EXPORT.md §3):
 * `[startSample, endSample)` on the ABSOLUTE project mix grid ([rateHz]).
 *
 * RULES (all pure, sample-exact — host-tested):
 *  - The window starts at the In frame and ends at the Out frame, both mapped
 *    through [AudioPlan.sampleAt] (the project's one frame<->sample rule, edge-nearest).
 *  - AUDIO NEVER OUTLASTS THE VIDEO: the end is `min(totalMixSamples, sampleAt(outFrame))`
 *    — an audio tail past the last video frame is clamped to the last frame's end.
 *  - A gap without video clips is just the mix of whatever is placed there (silence when
 *    nothing is) — the window itself never shortens for gaps.
 *  - EDGE FADES: where the window CUTS real content (start > 0, or the end clamps below the
 *    mix plan's own end) a linear fade of [EDGE_FADE_MS] (2 ms, never longer) ramps 0->1
 *    after the in-cut and 1->0 before the out-cut, so the cut cannot click. A window that
 *    starts at 0 / ends at the plan's natural end has NO fade (the content's own edge).
 *  - The window's PTS origin is [startSample]: the first encoded sample is PTS 0, like
 *    the first video frame (both clocks start at the same project instant).
 */
data class AudioExportWindow(
    val startSample: Long,
    val endSample: Long,
    val rateHz: Int,
    val fadeInFrames: Int,
    val fadeOutFrames: Int,
) {
    init {
        require(rateHz > 0) { "rate $rateHz must be > 0 (AUD-06)" }
    }

    /** Samples in the window (0 for an empty / inverted one). */
    val frames: Long get() = (endSample - startSample).coerceAtLeast(0L)

    /** Edge-fade gain (1 = untouched) for the ABSOLUTE mix sample [index]. */
    fun gainAt(index: Long): Float {
        var g = 1f
        if (fadeInFrames > 0) {
            val k = index - startSample
            if (k in 0 until fadeInFrames) g *= k.toFloat() / fadeInFrames
        }
        if (fadeOutFrames > 0) {
            val k = endSample - 1 - index
            if (k in 0 until fadeOutFrames) g *= k.toFloat() / fadeOutFrames
        }
        return g
    }

    companion object {
        /** The longest edge fade (the owner's brief: <= 2 ms). */
        const val EDGE_FADE_MS = 2

        fun of(
            totalMixSamples: Long,
            totalFrames: Int,
            fps: Int,
            mixRateHz: Int,
            inFrame: Int = 0,
            outFrame: Int = totalFrames,
        ): AudioExportWindow {
            require(fps > 0) { "project fps $fps is not a usable timebase" }
            return of(totalMixSamples, totalFrames, com.ritim.ritimcraw.data.timeline.FrameRate(fps), mixRateHz, inFrame, outFrame)
        }

        /** WP 3.0: the window on the exact project rate (29.97: frame edges at i * 1001 / 30000 s). */
        fun of(
            totalMixSamples: Long,
            totalFrames: Int,
            rate: com.ritim.ritimcraw.data.timeline.FrameRate,
            mixRateHz: Int,
            inFrame: Int = 0,
            outFrame: Int = totalFrames,
        ): AudioExportWindow {
            val inF = inFrame.coerceIn(0, totalFrames)
            val outF = outFrame.coerceIn(0, totalFrames)
            val start = AudioPlan.sampleAt(inF.toDouble(), mixRateHz, rate).coerceIn(0L, totalMixSamples)
            val videoEnd = AudioPlan.sampleAt(outF.toDouble(), mixRateHz, rate)
            val end = minOf(totalMixSamples, videoEnd).coerceAtLeast(start)
            val frames = end - start
            val edge = (mixRateHz.toLong() * EDGE_FADE_MS / 1000).toInt().coerceAtLeast(1)
            // Both fades together must fit the window (each at most half of it).
            val maxFade = (frames / 2).coerceAtMost(edge.toLong()).toInt()
            val fadeIn = if (start > 0) maxFade else 0
            val fadeOut = if (end < totalMixSamples && frames > 0) maxFade else 0
            return AudioExportWindow(start, end, mixRateHz, fadeIn, fadeOut)
        }
    }
}
