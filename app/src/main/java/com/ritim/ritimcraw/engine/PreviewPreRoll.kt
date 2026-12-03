package com.ritim.ritimcraw.engine

import com.ritim.ritimcraw.data.timeline.FrameSamples
import com.ritim.ritimcraw.data.timeline.LayerTrack
import com.ritim.ritimcraw.data.timeline.RenderRun
import com.ritim.ritimcraw.data.timeline.TimelineRenderPlan

/**
 * WP 1.4: pre-roll of the layered preview. While playing, [preRollMs] before the playhead
 * reaches the next run boundary, that run's missing sessions are opened and their first frame
 * is rendered once (the result is discarded: the decoder warms up) — so the boundary frame does
 * not wait for an open + a GOP's worth of decode.
 *
 * Pure: the clock is the playback clock's position ([positionUs], the audio clock while
 * playing), so the timing is JVM-tested with a fake clock.
 */
class PreviewPreRoll(
    private val plan: TimelineRenderPlan,
    /** The pre-roll lead of [sourceId] (see [preRollMs]). */
    private val leadMsFor: (sourceId: String) -> Int,
    /** True when [sourceId] already has an open session (nothing to warm). */
    private val isOpen: (sourceId: String) -> Boolean,
) {
    /** One warm-up: open [sourceId] and render [sourceFrame] once (discarded). */
    data class Warm(val runIndex: Int, val clipId: String, val sourceId: String, val sourceFrame: Int)

    private var warmedRun = -1

    /**
     * The warm-ups due at playback position [positionUs]: the NEXT run's not-yet-open video
     * sources, once per run, as soon as `boundary - position <= lead` (the largest lead of those
     * sources). Empty when nothing is due.
     */
    fun poll(positionUs: Long): List<Warm> {
        val fps = plan.rate
        if (plan.runs.isEmpty()) return emptyList()
        val frame = Math.floor(fps.usToFrame(positionUs.toDouble()) + 1e-9).toInt().coerceIn(0, plan.totalFrames - 1)
        val idx = plan.runIndexAt(frame)
        val nextIdx = idx + 1
        if (idx < 0 || nextIdx >= plan.runs.size || nextIdx <= warmedRun) return emptyList()
        val next = plan.runs[nextIdx]
        val wanted = firstFrames(next).filter { !isOpen(it.sourceId) }.distinctBy { it.sourceId }
        if (wanted.isEmpty()) return emptyList()
        val lead = wanted.maxOf { leadMsFor(it.sourceId) }
        val boundaryUs = fps.frameToUs(next.outputStart.toLong())
        if ((boundaryUs - positionUs) / 1000L > lead) return emptyList()
        warmedRun = nextIdx
        return wanted.map { Warm(nextIdx, it.clipId, it.sourceId, it.frame) }
    }

    /** A seek / play restart: the next boundary may warm again. */
    fun reset() {
        warmedRun = -1
    }

    private data class First(val clipId: String, val sourceId: String, val frame: Int)

    private fun firstFrames(run: RenderRun): List<First> {
        val out = ArrayList<First>()
        fun add(l: LayerTrack?) {
            when (l) {
                is LayerTrack.Clip -> {
                    val f = when (val s = l.samples) {
                        is FrameSamples.Nearest -> s.frames.firstOrNull()
                        is FrameSamples.Blend -> s.a.firstOrNull()
                    } ?: return
                    out.add(First(l.clipId, l.sourceId, f))
                }
                is LayerTrack.Transition -> { add(l.a); add(l.b) }
                is LayerTrack.Still, null -> Unit
            }
        }
        run.layers.forEach { add(it) }
        return out
    }

    companion object {
        /** MCRAW has no GOP: every frame decodes on its own. */
        const val MCRAW_PRE_ROLL_MS = 300
        const val MIN_PRE_ROLL_MS = 600
        const val DECODE_MARGIN_MS = 250

        /**
         * The plan's lead: MCRAW 300 ms; an encoded source `max(600, gop*1000/fps + 250)`.
         * Unknown GOP ([gopFrames] null / <= 0) assumes a one-second GOP (gop = fps).
         */
        fun preRollMs(mcraw: Boolean, gopFrames: Int?, fps: Double): Int {
            if (mcraw) return MCRAW_PRE_ROLL_MS
            val rate = if (fps > 0.0) fps else 30.0
            val gop = gopFrames?.takeIf { it > 0 }?.toDouble() ?: rate
            return maxOf(MIN_PRE_ROLL_MS, (gop * 1000.0 / rate).toInt() + DECODE_MARGIN_MS)
        }
    }
}
