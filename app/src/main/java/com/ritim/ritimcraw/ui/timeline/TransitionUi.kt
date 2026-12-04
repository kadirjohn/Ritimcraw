package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineSourceFacts
import com.ritim.ritimcraw.data.timeline.TimelineTransition
import com.ritim.ritimcraw.data.timeline.TransitionAlignment
import com.ritim.ritimcraw.data.timeline.TransitionGeometry
import com.ritim.ritimcraw.data.timeline.TransitionHandles
import com.ritim.ritimcraw.data.timeline.TransitionType
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** WP 2.3: a cut between two meeting clips of one track (the new hit-test target). */
data class CutTarget(val leftId: String, val rightId: String)

/**
 * WP 2.3: where a transition sits or would sit — a cut (both ids) or a clip's
 * open edge (one id null: fade in from / out to black). The sheet's address.
 */
data class TransitionSlot(val trackId: String, val leftId: String?, val rightId: String?) {
    init {
        require(leftId != null || rightId != null) { "slot has neither side" }
    }

    val isCut: Boolean get() = leftId != null && rightId != null

    /** The transition at this slot in [project], if any. */
    fun find(project: TimelineProject): TimelineTransition? =
        project.transitions.firstOrNull { it.trackId == trackId && it.leftClipId == leftId && it.rightClipId == rightId }

    companion object {
        fun of(t: TimelineTransition) = TransitionSlot(t.trackId, t.leftClipId, t.rightClipId)
    }
}

/**
 * WP 2.3 (plan F1, §10 Q1): the transition UI's pure rules — hit testing of
 * cuts / chips / chip handles, the handle drag's duration and the sheet's
 * clamp. No Android imports (JVM-tested); the screen and the surface only
 * hand values in.
 */
object TransitionUi {

    /** The tap zone around a bare cut, total width in dp (half each side). */
    const val CUT_ZONE_DP = 24f

    /** A chip's minimum touch width, in dp (a 1-frame chip zoomed out is a few px). */
    const val CHIP_MIN_TOUCH_DP = 32f

    /** §10 Q1: the default duration, `round(0.5 · fps)`, at least one frame. */
    fun defaultDurationFrames(fps: Double): Int =
        if (!fps.isFinite() || fps <= 0.0) 1 else max(1, (0.5 * fps).roundToInt())

    /** A requested duration kept inside `[1, max]` (a max below 1 still yields 1 — the caller decides). */
    fun clampDuration(requested: Int, maxFrames: Int): Int = requested.coerceIn(1, max(1, maxFrames))

    /** The meeting clip pairs of one track's clips (sorted by start), left to right. */
    fun cuts(trackClips: List<TimelineClip>): List<CutTarget> {
        val sorted = trackClips.sortedBy { it.timelineRange.start }
        val out = ArrayList<CutTarget>()
        for (i in 0 until sorted.size - 1) {
            if (TransitionGeometry.adjacent(sorted[i], sorted[i + 1])) out += CutTarget(sorted[i].id, sorted[i + 1].id)
        }
        return out
    }

    /**
     * The bare cut under pointer [x], or null. A cut's zone is [zonePx] wide
     * centred on the cut, but each half is capped at a quarter of the
     * neighbouring clip's on-screen width — zoomed out, the clips' bodies stay
     * tappable and the cut zone shrinks to nothing. The nearest cut wins.
     * Cuts already carrying a transition are skipped (their chip is the target).
     */
    fun cutAt(
        trackClips: List<TimelineClip>,
        x: Float,
        playhead: Double,
        centerX: Float,
        pxPerFrame: Float,
        zonePx: Float,
        occupied: Set<CutTarget> = emptySet(),
    ): CutTarget? {
        if (!zonePx.isFinite() || zonePx <= 0f || !pxPerFrame.isFinite() || pxPerFrame <= 0f) return null
        val byId = trackClips.associateBy { it.id }
        var best: CutTarget? = null
        var bestDist = Double.MAX_VALUE
        for (cut in cuts(trackClips)) {
            if (cut in occupied) continue
            val l = byId.getValue(cut.leftId)
            val r = byId.getValue(cut.rightId)
            val cx = TimelineViewport.frameToScreenXDouble(l.timelineRange.end, playhead, centerX, pxPerFrame)
            val leftHalf = min(zonePx / 2.0, l.timelineRange.duration * pxPerFrame / 4.0)
            val rightHalf = min(zonePx / 2.0, r.timelineRange.duration * pxPerFrame / 4.0)
            val d = x - cx
            if (d < -leftHalf || d > rightHalf) continue
            if (abs(d) < bestDist) {
                best = cut
                bestDist = abs(d)
            }
        }
        return best
    }

    /** A transition chip's span in frames (`[start, end)`), its cut, and its id. */
    data class Chip(val id: String, val start: Int, val end: Int, val cut: Int)

    /** Every drawable chip of [trackId] in [project] (a transition whose interval is unresolvable is skipped). */
    fun chips(project: TimelineProject, trackId: String): List<Chip> =
        project.transitions.filter { it.trackId == trackId }.mapNotNull { t ->
            TransitionGeometry.interval(project, t)?.let { Chip(t.id, it.start, it.end, it.cut) }
        }

    /** A cut with no transition: its frame and the shorter neighbour's length (the marker's room). */
    data class BareCut(val frame: Double, val minNeighbourFrames: Double)

    /** The bare cuts of [trackId] (meeting clips with no transition between them). */
    fun bareCuts(project: TimelineProject, trackId: String): List<BareCut> {
        val clips = project.clips.filter { it.trackId == trackId }
        val byId = clips.associateBy { it.id }
        val occupied = occupiedCuts(project, trackId)
        return cuts(clips).filter { it !in occupied }.map { c ->
            val l = byId.getValue(c.leftId)
            val r = byId.getValue(c.rightId)
            BareCut(l.timelineRange.end, min(l.timelineRange.duration, r.timelineRange.duration))
        }
    }

    /** The cuts of [trackId] already carrying a transition (skipped by [cutAt]). */
    fun occupiedCuts(project: TimelineProject, trackId: String): Set<CutTarget> =
        project.transitions.filter { it.trackId == trackId && it.isCut }
            .map { CutTarget(it.leftClipId!!, it.rightClipId!!) }.toSet()

    /** A chip's on-screen touch span (widened around its centre to [minWidthPx]). */
    private fun chipSpan(c: Chip, playhead: Double, centerX: Float, pxPerFrame: Float, minWidthPx: Float): Pair<Double, Double> {
        var l = TimelineViewport.frameToScreenXDouble(c.start.toDouble(), playhead, centerX, pxPerFrame)
        var r = TimelineViewport.frameToScreenXDouble(c.end.toDouble(), playhead, centerX, pxPerFrame)
        if (r - l < minWidthPx) {
            val m = (l + r) / 2.0
            l = m - minWidthPx / 2.0
            r = m + minWidthPx / 2.0
        }
        return l to r
    }

    /** What a pointer hit on a track's transitions: a chip body or a selected chip's edge handle. */
    data class ChipHit(val transitionId: String, val handle: Handle?)

    enum class Handle { START, END }

    /**
     * The transition hit at [x]: the SELECTED chip's two edge handles first
     * ([TimelineGestures.edgeHit] zones, [zonePx] wide, half outside), then any
     * chip's body (widened to [minWidthPx]). Null = no chip there.
     */
    fun chipAt(
        chips: List<Chip>,
        selectedId: String?,
        x: Float,
        playhead: Double,
        centerX: Float,
        pxPerFrame: Float,
        zonePx: Float,
        minWidthPx: Float,
    ): ChipHit? {
        if (!pxPerFrame.isFinite() || pxPerFrame <= 0f) return null
        chips.firstOrNull { it.id == selectedId }?.let { sel ->
            val (l, r) = chipSpan(sel, playhead, centerX, pxPerFrame, minWidthPx)
            when (TimelineGestures.edgeHit(x.toDouble(), l, r, zonePx)) {
                TimelineGestures.Hit.TRIM_START -> return ChipHit(sel.id, Handle.START)
                TimelineGestures.Hit.TRIM_END -> return ChipHit(sel.id, Handle.END)
                else -> Unit
            }
        }
        for (c in chips.asReversed()) {
            val (l, r) = chipSpan(c, playhead, centerX, pxPerFrame, minWidthPx)
            if (x >= l && x < r) return ChipHit(c.id, null)
        }
        return null
    }

    /**
     * The duration a handle drag asks for with the finger at [fingerFrame]:
     * for a CENTER cut transition the chip grows on both sides, so the
     * duration is twice the finger's signed distance from the cut on the
     * dragged handle's side ([atStart] = the left handle); a one-sided or an
     * edge transition takes the finger's distance from its cut (clip edge).
     * At least 1; the caller clamps to the handles.
     */
    fun durationFromHandle(t: TimelineTransition, cutFrame: Int, atStart: Boolean, fingerFrame: Double): Int {
        val d = if (t.isCut && t.alignment == TransitionAlignment.CENTER) {
            2.0 * (if (atStart) cutFrame - fingerFrame else fingerFrame - cutFrame)
        } else {
            abs(fingerFrame - cutFrame)
        }
        return max(1, d.roundToInt())
    }

    /** The longest duration [t] may take (the handle clamp); at least 1 when [t] may freeze its edges. */
    fun maxDuration(project: TimelineProject, facts: TimelineSourceFacts?, t: TimelineTransition): Int =
        TransitionHandles.maxDuration(project, facts, t)

    /**
     * The sheet's / handle drag's clamp: [t] with [requested] frames, limited
     * to [maxDuration]. Returns null when not even one frame fits (no handle
     * media and no freeze, or no clip room) — the caller then offers "freeze".
     */
    fun withDuration(project: TimelineProject, facts: TimelineSourceFacts?, t: TimelineTransition, requested: Int): TimelineTransition? {
        val max = maxDuration(project, facts, t)
        if (max < 1) return null
        val d = clampDuration(requested, max)
        return if (d == t.durationFrames) t else t.copy(durationFrames = d)
    }

    /**
     * A NEW transition for [slot] (§10 Q1: 0.5 s, CENTER, LINEAR), its
     * duration clamped to the handles. When even one frame does not fit
     * without handle media, the new transition holds its edge frames
     * (`freezeHandles = true`, D7's optional freeze) — a cut of two whole
     * clips has no handle media at all, and the user still gets a transition.
     */
    fun create(
        project: TimelineProject,
        facts: TimelineSourceFacts?,
        slot: TransitionSlot,
        type: TransitionType,
        id: String,
    ): TimelineTransition {
        val base = TimelineTransition(
            id = id,
            trackId = slot.trackId,
            leftClipId = slot.leftId,
            rightClipId = slot.rightId,
            type = type,
            durationFrames = defaultDurationFrames(project.output.rate.value),
        )
        withDuration(project, facts, base, base.durationFrames)?.let { return it }
        val frozen = base.copy(freezeHandles = true)
        return withDuration(project, facts, frozen, frozen.durationFrames) ?: frozen
    }

    /** The 19 types grouped by family, in the sheet's order. */
    val families: List<Pair<TransitionType.Family, List<TransitionType>>> =
        TransitionType.Family.entries.map { f -> f to TransitionType.entries.filter { it.family == f } }

    /** Seconds of [frames] at [fps], two decimals ("0.50"). */
    fun secondsText(frames: Int, fps: Double): String =
        if (!fps.isFinite() || fps <= 0.0) "0.00" else String.format(java.util.Locale.ROOT, "%.2f", frames / fps)

    /**
     * The clip's open edge under [x] for the long-press fade menu: a START
     * edge with no clip ending there, or an END edge with no clip starting
     * there, within [zonePx] (inward reach capped at 40% of the clip like a
     * trim zone). Null when the edge meets a neighbour or the finger is in the body.
     */
    fun openEdgeAt(
        trackClips: List<TimelineClip>,
        clip: TimelineClip,
        x: Float,
        playhead: Double,
        centerX: Float,
        pxPerFrame: Float,
        zonePx: Float,
    ): TransitionSlot? {
        val l = TimelineViewport.frameToScreenXDouble(clip.timelineRange.start, playhead, centerX, pxPerFrame)
        val r = TimelineViewport.frameToScreenXDouble(clip.timelineRange.end, playhead, centerX, pxPerFrame)
        val hit = TimelineGestures.edgeHit(x.toDouble(), l, r, zonePx) ?: return null
        val others = trackClips.filter { it.id != clip.id }
        return when (hit) {
            TimelineGestures.Hit.TRIM_START ->
                if (others.any { TransitionGeometry.adjacent(it, clip) }) null
                else TransitionSlot(clip.trackId, null, clip.id)
            TimelineGestures.Hit.TRIM_END ->
                if (others.any { TransitionGeometry.adjacent(clip, it) }) null
                else TransitionSlot(clip.trackId, clip.id, null)
            else -> null
        }
    }
}

/**
 * WP 2.3: a long press on a clip's open edge (a body long press, which also
 * starts the move): released in place, it opens the fade menu instead. A
 * plain holder mutated in the pointer callbacks; never recomposes.
 */
internal class EdgeLongPressArm {
    var slot: TransitionSlot? = null
    var downX: Float = 0f
}
