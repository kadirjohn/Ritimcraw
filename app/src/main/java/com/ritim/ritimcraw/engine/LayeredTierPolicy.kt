package com.ritim.ritimcraw.engine

import com.ritim.ritimcraw.data.timeline.FrameSamples
import com.ritim.ritimcraw.data.timeline.LayerTrack
import com.ritim.ritimcraw.data.timeline.RenderRun

/**
 * WP 1.4: the layered preview's resolution / rate ladder. While PLAYING, a run whose decode cost
 * (active layers x source kind) exceeds the decoder budget steps down: long edge 960 -> 640,
 * then the preview frame rate halves (every second output frame is rendered; the order is kept
 * and the audio clock still leads — never a backlog). PAUSED is always the caller's full tier.
 * Pure.
 */
object LayeredTierPolicy {

    const val PLAYBACK_MAX_DIM = 960
    const val REDUCED_MAX_DIM = 640

    /** [maxDim] = long-edge cap of the composite canvas and its layers; [frameStride] = render every Nth frame. */
    data class Tier(val maxDim: Int, val frameStride: Int = 1)

    /** A layer source's decode weight: an encoded decoder 1, an MCRAW CPU develop 2, a still 0 (decoded once). */
    enum class SourceCost(val units: Int) { STILL(0), ENCODED(1), MCRAW(2) }

    /** The decode cost of one output frame of [run] (a frame-blend pair and both transition sides count twice). */
    fun cost(run: RenderRun?, costOf: (sourceId: String) -> SourceCost): Int {
        if (run == null) return 0
        fun of(l: LayerTrack?): Int = when (l) {
            is LayerTrack.Clip -> costOf(l.sourceId).units * (if (l.samples is FrameSamples.Blend) 2 else 1)
            is LayerTrack.Still -> SourceCost.STILL.units
            is LayerTrack.Transition -> of(l.a) + of(l.b)
            null -> 0
        }
        return run.layers.sumOf { of(it) }
    }

    /**
     * The tier for one frame. [budget] = the decoder budget in cost units
     * ([LayerBudget.previewConcurrentDecoders]); [pausedMaxDim] = the paused request's own tier.
     */
    fun tier(playing: Boolean, cost: Int, budget: Int, pausedMaxDim: Int): Tier {
        if (!playing) return Tier(pausedMaxDim, 1)
        val b = budget.coerceAtLeast(1)
        return when {
            cost <= b -> Tier(PLAYBACK_MAX_DIM, 1)
            cost <= 2 * b -> Tier(REDUCED_MAX_DIM, 1)
            else -> Tier(REDUCED_MAX_DIM, 2)
        }
    }
}
