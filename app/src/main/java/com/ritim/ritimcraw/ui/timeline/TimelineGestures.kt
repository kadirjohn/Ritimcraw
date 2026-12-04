package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineOps.TrimEdge
import kotlin.math.abs
import kotlin.math.min

/**
 * TL-M4a: the timeline's ONE touch decision table, as pure rules
 * (JVM-testable; the pointer plumbing lives in TimelineScreen's single
 * gesture detector and is device-verified). No Android imports.
 *
 * WHY ONE TABLE. The v1/TL-M3 lane stacked a body-move drag, two edge-trim
 * drags, a ruler scrub, a horizontal scroll and a pinch detector as nested
 * pointerInputs that raced each other for the same finger. TL-M4a makes
 * the centre-fixed playhead's drag a SCRUB, which every one of those
 * would also claim — so the race is replaced by: ONE hit test at pointer-
 * down ([targetAt]), ONE detector that feeds facts (how many fingers, did
 * the finger move past the touch slop, did the long-press timer fire) into
 * ONE table ([classify]).
 *
 * THE RULES (the owner's 2026-12 brief):
 *  - two or more fingers → [Action.Pinch], whatever they landed on;
 *  - ruler: a tap [Action.Seek]s (jump to that frame), a drag [Action.Scrub]s;
 *  - empty lane / unselected clip: a drag scrubs, a body tap selects;
 *  - MOVING a clip needs a LONG PRESS on its body first (so a plain drag
 *    over a clip scrubs instead of dragging it away);
 *  - TRIM: only the SELECTED clip's edge zones ([edgeHit], 48dp) trim.
 */
object TimelineGestures {

    /**
     * What the finger landed on. WP 2.3: [CUT] = a bare cut between two
     * meeting video clips, [TRANSITION] = a transition chip's body,
     * [TRANSITION_START] / [TRANSITION_END] = the SELECTED chip's edge handles.
     */
    enum class Hit { BODY, EMPTY, TRIM_START, TRIM_END, RULER, CUT, TRANSITION, TRANSITION_START, TRANSITION_END }

    /** What the gesture means. */
    sealed interface Action {
        /** Drag: move the playhead (content follows the finger) + fling. */
        data object Scrub : Action

        /** Tap on a clip body: select / deselect it. */
        data object SelectTap : Action

        /** Long press + drag on a clip body: move the clip. */
        data object MoveClip : Action

        /** Drag from a selected clip's edge zone: trim that edge. */
        data class Trim(val edge: TrimEdge) : Action

        /** Tap on the ruler: jump the playhead to that frame. */
        data object Seek : Action

        /** Two or more fingers: pinch zoom around the playhead. */
        data object Pinch : Action

        /** Nothing to do (a tap on empty lane / on a trim zone). */
        data object None : Action

        /** WP 2.3: tap on a bare cut: open the transition sheet for it. */
        data object CutTap : Action

        /** WP 2.3: tap on a transition chip: select it / open its sheet. */
        data object TransitionTap : Action

        /** WP 2.3: drag from the selected chip's edge handle: change its duration. */
        data class TransitionResize(val atStart: Boolean) : Action
    }

    /**
     * A hit-tested target: what was hit and which clip (if any). WP 2.3:
     * [cut] = the cut under the finger (also set on a selected clip's trim
     * zone that covers a cut — a TAP there opens the cut's sheet, a drag
     * still trims); [transitionId] = the chip hit; [edgeSlot] = the clip's
     * open edge under the finger (a long press there offers the fades).
     */
    data class Target(
        val hit: Hit,
        val clipId: String? = null,
        val cut: CutTarget? = null,
        val transitionId: String? = null,
        val edgeSlot: TransitionSlot? = null,
    )

    /**
     * The table. [moved] = the finger has travelled past the touch slop;
     * [longPressed] = the long-press timer fired before it did. [selected]
     * = the hit clip is the selected one (a trim zone of an UNSELECTED clip
     * is never produced by [targetAt], but the table is total: it behaves
     * like the body).
     */
    fun classify(
        hit: Hit,
        selected: Boolean,
        longPressed: Boolean,
        pointerCount: Int,
        moved: Boolean = false,
    ): Action {
        if (pointerCount >= 2) return Action.Pinch
        return when (hit) {
            Hit.RULER -> if (moved) Action.Scrub else Action.Seek
            Hit.EMPTY -> if (moved) Action.Scrub else Action.None
            Hit.BODY -> bodyAction(longPressed, moved)
            Hit.TRIM_START ->
                if (selected) trimAction(TrimEdge.START, moved) else bodyAction(longPressed, moved)
            Hit.TRIM_END ->
                if (selected) trimAction(TrimEdge.END, moved) else bodyAction(longPressed, moved)
            Hit.CUT -> if (moved) Action.Scrub else Action.CutTap
            Hit.TRANSITION -> if (moved) Action.Scrub else Action.TransitionTap
            Hit.TRANSITION_START -> if (moved) Action.TransitionResize(atStart = true) else Action.TransitionTap
            Hit.TRANSITION_END -> if (moved) Action.TransitionResize(atStart = false) else Action.TransitionTap
        }
    }

    private fun bodyAction(longPressed: Boolean, moved: Boolean): Action = when {
        longPressed -> Action.MoveClip
        moved -> Action.Scrub
        else -> Action.SelectTap
    }

    private fun trimAction(edge: TrimEdge, moved: Boolean): Action =
        if (moved) Action.Trim(edge) else Action.None

    /**
     * Which trim zone of a clip spanning screen x [left]..[right] (the
     * clip's TRUE edges, Double — an offscreen edge can lie millions of px
     * away and is then simply not reachable) the pointer [x] is in, or null
     * for the body. The zone is [zonePx] wide in total, half OUTSIDE the
     * edge (so a 1-frame clip's handle is still grabbable) and the inward
     * reach capped at 40% of the clip width (so a narrow clip keeps a body
     * in the middle: the two zones can never touch).
     */
    fun edgeHit(x: Double, left: Double, right: Double, zonePx: Float): Hit? {
        if (!zonePx.isFinite() || zonePx <= 0f || !x.isFinite()) return null
        val half = zonePx / 2.0
        val inward = min(half, (right - left) * 0.4)
        return when {
            x >= left - half && x <= left + inward -> Hit.TRIM_START
            x >= right - inward && x <= right + half -> Hit.TRIM_END
            else -> null
        }
    }

    /**
     * TL-S2 · the minimum touch width, in dp. Zoomed out (TL-Z1 fits ten
     * clips on one screen) a short clip can be a few px wide — too thin to
     * land a finger on. Its touch target is widened around its centre to at
     * least this (the caller converts to px); the drawn clip, its time
     * range, snapping and edits are untouched — only WHERE a touch lands.
     */
    const val MIN_TOUCH_WIDTH_DP = 32f

    /**
     * The hit test for ONE lane's [clips] at pointer [x]: the SELECTED
     * clip's edge zones first (they extend outside the clip, so they must
     * win over a neighbour's body), then the topmost (last) clip containing
     * the point as its BODY, else EMPTY. Positions come from the playhead
     * model ([TimelineViewport]) in Double, so a huge playhead stays exact.
     *
     * [minWidthPx] (TL-S2, 0 = off): a clip narrower than this has an
     * EFFECTIVE touch rectangle widened symmetrically around its centre.
     *  - REAL spans always win: a point inside any clip's true span is that
     *    clip's, so a widening only claims FREE space (the gaps).
     *  - A widening never leaps over a neighbour: it is clamped at the
     *    nearest other clip's true edge on each side.
     *  - Two widenings that meet in one gap: the nearer CENTRE wins, a tie
     *    goes to the left clip.
     *  - The selected clip's trim zones are positioned on its widened edges
     *    (the 40% inward cap then follows the widened width).
     * Honest limit: touching narrow clips leave no gap, so widening cannot
     * help them — they need zooming in.
     */
    fun targetAt(
        clips: List<TimelineClip>,
        selectedId: String?,
        x: Float,
        playhead: Double,
        centerX: Float,
        pxPerFrame: Float,
        zonePx: Float,
        minWidthPx: Float = 0f,
    ): Target {
        val minW = if (
            minWidthPx.isFinite() && minWidthPx > 0f && pxPerFrame.isFinite() && pxPerFrame > 0f
        ) minWidthPx.toDouble() else 0.0
        if (selectedId != null) {
            val sel = clips.firstOrNull { it.id == selectedId }
            if (sel != null) {
                var l = TimelineViewport.frameToScreenXDouble(sel.timelineRange.start, playhead, centerX, pxPerFrame)
                var r = TimelineViewport.frameToScreenXDouble(sel.timelineRange.end, playhead, centerX, pxPerFrame)
                if (minW > 0.0 && r - l < minW) {
                    val c = (l + r) / 2.0
                    l = c - minW / 2.0
                    r = c + minW / 2.0
                }
                val edge = edgeHit(x.toDouble(), l, r, zonePx)
                if (edge != null) return Target(edge, sel.id)
            }
        }
        for (i in clips.indices.reversed()) {
            val c = clips[i]
            val l = TimelineViewport.frameToScreenXDouble(c.timelineRange.start, playhead, centerX, pxPerFrame)
            val r = TimelineViewport.frameToScreenXDouble(c.timelineRange.end, playhead, centerX, pxPerFrame)
            if (x >= l && x < r) return Target(Hit.BODY, c.id)
        }
        if (minW > 0.0) widenedBodyAt(clips, x.toDouble(), playhead, centerX, pxPerFrame, minW)?.let {
            return Target(Hit.BODY, it)
        }
        return Target(Hit.EMPTY, null)
    }

    /**
     * The free-space half of the min-touch rule: which NARROW clip's widened
     * rectangle holds [x] (the point is already known to be outside every
     * true span). Null when none does.
     */
    private fun widenedBodyAt(
        clips: List<TimelineClip>,
        x: Double,
        playhead: Double,
        centerX: Float,
        pxPerFrame: Float,
        minW: Double,
    ): String? {
        val n = clips.size
        val lefts = DoubleArray(n)
        val rights = DoubleArray(n)
        for (i in 0 until n) {
            lefts[i] = TimelineViewport.frameToScreenXDouble(clips[i].timelineRange.start, playhead, centerX, pxPerFrame)
            rights[i] = TimelineViewport.frameToScreenXDouble(clips[i].timelineRange.end, playhead, centerX, pxPerFrame)
        }
        var bestId: String? = null
        var bestDist = Double.MAX_VALUE
        var bestCentre = Double.MAX_VALUE
        for (i in 0 until n) {
            if (rights[i] - lefts[i] >= minW) continue
            val centre = (lefts[i] + rights[i]) / 2.0
            var lo = centre - minW / 2.0
            var hi = centre + minW / 2.0
            if (x < lo || x >= hi) continue
            // Never leap over a neighbour: clamp at the nearest other true edge.
            for (j in 0 until n) {
                if (j == i) continue
                if (rights[j] <= lefts[i] && rights[j] > lo) lo = rights[j]
                if (lefts[j] >= rights[i] && lefts[j] < hi) hi = lefts[j]
            }
            if (x < lo || x >= hi) continue
            val dist = abs(x - centre)
            // Nearer centre wins; a tie goes to the LEFT clip (then the later one).
            if (dist < bestDist || (dist == bestDist && centre <= bestCentre)) {
                bestId = clips[i].id
                bestDist = dist
                bestCentre = centre
            }
        }
        return bestId
    }
}
