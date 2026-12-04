package com.ritim.ritimcraw.data.audio

import com.ritim.ritimcraw.data.timeline.AudioPlan
import com.ritim.ritimcraw.data.timeline.ClipAudioState
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Timeline geometry -> waveform source window (WP 4.5): which SOURCE samples
 * a visible slice of a clip block shows. The clip's trim lives in its
 * `sourceRange` (project frames); a clip-local pixel x is the source frame
 * `sourceRange.start + x / pxPerFrame`, mapped to samples through
 * [AudioPlan.exactSampleAt] — the SAME rule the mixer uses for the clip's
 * source window, so a trimmed clip shows exactly the part of the source it
 * plays (pinned by test). Allocation-free: results go into a caller array.
 */
object WaveformMapping {

    /**
     * Writes `[startSample, endSample)` of the source that the clip-local
     * pixel span `[fromPx, toPx)` shows into [out] (`out[0]`, `out[1]`):
     * start floored, end ceiled (the visible part is fully covered).
     */
    fun sourceSpan(
        sourceStartFrame: Double,
        fromPx: Double,
        toPx: Double,
        pxPerFrame: Double,
        fps: Int,
        rateHz: Int,
        out: LongArray,
    ) {
        require(fps > 0) { "project fps $fps is not a usable timebase" }
        sourceSpan(sourceStartFrame, fromPx, toPx, pxPerFrame, com.ritim.ritimcraw.data.timeline.FrameRate(fps), rateHz, out)
    }

    /** WP 3.0: [sourceSpan] on the exact project rate. */
    fun sourceSpan(
        sourceStartFrame: Double,
        fromPx: Double,
        toPx: Double,
        pxPerFrame: Double,
        fps: com.ritim.ritimcraw.data.timeline.FrameRate,
        rateHz: Int,
        out: LongArray,
    ) {
        require(pxPerFrame > 0.0) { "pxPerFrame must be > 0" }
        val a = AudioPlan.exactSampleAt(sourceStartFrame + fromPx / pxPerFrame, rateHz, fps)
        val b = AudioPlan.exactSampleAt(sourceStartFrame + toPx / pxPerFrame, rateHz, fps)
        out[0] = floor(a).toLong()
        out[1] = maxOf(ceil(b).toLong(), out[0])
    }

    /**
     * The VISUAL amplitude scale of a clip: its linear gain (the mixer's
     * dB -> linear step). Drawn values are clamped to the lane, so a boosted
     * clip that would clip reads as flat-topped (honest). Mute does not
     * flatten the shape (the content is still worth seeing); the lane dims it.
     */
    fun visualGain(state: ClipAudioState): Float = AudioPlan.linearGain(state.gainDb)
}
