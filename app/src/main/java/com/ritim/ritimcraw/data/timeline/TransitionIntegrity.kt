package com.ritim.ritimcraw.data.timeline

import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * A transition's output-frame interval `[start, end)` and its cut (plan WP 2.1).
 * For an edge transition [cut] is the clip edge the transition touches.
 */
data class TransitionInterval(val start: Int, val end: Int, val cut: Int) {
    val length: Int get() = end - start
}

/**
 * Where transitions sit on the timeline (plan WP 2.1, "Aralık"). Clip edges
 * are snapped with `roundToInt` — the render walk's own rule — so the
 * interval lands on the very frames the plan draws.
 */
object TransitionGeometry {

    /** Two clips meet when the left's end equals the right's start (within this tolerance). */
    const val ADJACENT_EPS = 1e-6

    /** [left] ends exactly where [right] starts, on the same track. */
    fun adjacent(left: TimelineClip, right: TimelineClip): Boolean =
        left.id != right.id && left.trackId == right.trackId &&
            kotlin.math.abs(left.timelineRange.end - right.timelineRange.start) < ADJACENT_EPS

    /**
     * The interval of [t] with duration [d] (default: its own), or null when its
     * clips are missing or (for a cut transition) no longer adjacent.
     */
    fun interval(project: TimelineProject, t: TimelineTransition, d: Int = t.durationFrames): TransitionInterval? {
        val left = t.leftClipId?.let { project.clip(it) ?: return null }
        val right = t.rightClipId?.let { project.clip(it) ?: return null }
        return when {
            left != null && right != null -> {
                if (!adjacent(left, right)) return null
                val c = left.timelineRange.end.roundToInt()
                when (t.alignment) {
                    TransitionAlignment.CENTER -> TransitionInterval(c - d / 2, c + (d + 1) / 2, c)
                    TransitionAlignment.END_AT_CUT -> TransitionInterval(c - d, c, c)
                    TransitionAlignment.START_AT_CUT -> TransitionInterval(c, c + d, c)
                }
            }
            left != null -> left.timelineRange.end.roundToInt().let { e -> TransitionInterval(e - d, e, e) }
            right != null -> right.timelineRange.start.roundToInt().let { s -> TransitionInterval(s, s + d, s) }
            else -> null
        }
    }

    /** A clip's snapped output length (the render walk's rounding). */
    fun clipFrames(c: TimelineClip): Int = c.timelineRange.end.roundToInt() - c.timelineRange.start.roundToInt()
}

/** Handle frames a transition needs / has: past the left clip's out point, before the right clip's in point. */
data class HandleNeed(val leftAfterOut: Int, val rightBeforeIn: Int)

/**
 * Transition handle media (plan WP 2.1, D7). Pure.
 *
 * A two-sided transition shows the left clip PAST its out point over
 * `[cut, end)` and the right clip BEFORE its in point over `[start, cut)`;
 * those frames come from the source beyond the clip's used range.
 */
object TransitionHandles {

    /** "No limit" (a still, a frozen edge, or a source whose facts are unknown). */
    const val UNLIMITED = Int.MAX_VALUE / 4

    fun need(t: TimelineTransition): HandleNeed = need(t, t.durationFrames)

    fun need(t: TimelineTransition, d: Int): HandleNeed {
        if (!t.isCut) return HandleNeed(0, 0)
        return when (t.alignment) {
            TransitionAlignment.CENTER -> HandleNeed((d + 1) / 2, d / 2)
            TransitionAlignment.END_AT_CUT -> HandleNeed(0, d)
            TransitionAlignment.START_AT_CUT -> HandleNeed(d, 0)
        }
    }

    /**
     * The source frames left on each side, in project frames: for the left
     * clip `(source frame count → project grid) - sourceRange.end`, for the
     * right `sourceRange.start`. A time-mapped clip's remaining source is
     * divided by its edge speed (the [TimeMapMath] edge extension; a reverse
     * map swaps the sides; a frozen edge is unlimited). A still is unlimited.
     *
     * Unknown facts ([facts] null, source missing, fps or frame count
     * unknown) are UNLIMITED: integrity never shortens or deletes a
     * transition because media is offline — the renderer holds the edge
     * frame instead.
     */
    fun available(project: TimelineProject, facts: TimelineSourceFacts?, t: TimelineTransition): HandleNeed {
        val left = t.leftClipId?.let { project.clip(it) }
        val right = t.rightClipId?.let { project.clip(it) }
        return HandleNeed(
            leftAfterOut = if (t.isCut && left != null) clipHandle(project, facts, left, tail = true) else UNLIMITED,
            rightBeforeIn = if (t.isCut && right != null) clipHandle(project, facts, right, tail = false) else UNLIMITED,
        )
    }

    /**
     * The longest duration [t] can have: limited by the handles and by the
     * clips themselves (the part of the interval inside a clip never exceeds
     * that clip). For CENTER, `d <= min(2·after, 2·before + 1)`.
     */
    fun maxDuration(project: TimelineProject, facts: TimelineSourceFacts?, t: TimelineTransition): Int {
        val left = t.leftClipId?.let { project.clip(it) }
        val right = t.rightClipId?.let { project.clip(it) }
        if (!t.isCut) return (left ?: right)?.let { TransitionGeometry.clipFrames(it) }?.coerceAtLeast(0) ?: 0
        if (left == null || right == null) return 0
        val avail = available(project, facts, t)
        val freeze = t.freezeHandles
        // Frames after the cut (left shown past its out point, inside the right clip).
        val after = minOf(if (freeze) UNLIMITED else avail.leftAfterOut, TransitionGeometry.clipFrames(right)).coerceAtLeast(0)
        // Frames before the cut (right shown before its in point, inside the left clip).
        val before = minOf(if (freeze) UNLIMITED else avail.rightBeforeIn, TransitionGeometry.clipFrames(left)).coerceAtLeast(0)
        val max = when (t.alignment) {
            TransitionAlignment.CENTER -> minOf(2L * after, 2L * before + 1L)
            TransitionAlignment.END_AT_CUT -> before.toLong()
            TransitionAlignment.START_AT_CUT -> after.toLong()
        }
        return max.coerceIn(0L, UNLIMITED.toLong()).toInt()
    }

    private fun clipHandle(project: TimelineProject, facts: TimelineSourceFacts?, clip: TimelineClip, tail: Boolean): Int {
        if (StillClips.isStill(clip)) return UNLIMITED
        val sid = clip.sourceId ?: return UNLIMITED
        facts ?: return UNLIMITED
        if (sid !in facts.sources) return UNLIMITED
        val fps = facts.fpsMeasured(sid)?.takeIf { it > 0.0 } ?: return UNLIMITED
        val frames = facts.frameCount(sid)?.takeIf { it > 0 } ?: return UNLIMITED
        val sourceOnGrid = frames * project.output.rate.value / fps
        val map = ClipTimeMapWire.decode(clip.timeMap)
        val reverse = map?.reverse == true
        // Source beyond the used range on the side the clip's tail / head plays into.
        val towardsEnd = tail != reverse
        val remaining = (if (towardsEnd) sourceOnGrid - clip.sourceRange.end else clip.sourceRange.start).coerceAtLeast(0.0)
        val speed = if (map == null) 1.0 else {
            val seg = if (tail) map.segments.last() else map.segments.first()
            if (tail) seg.endSpeed else seg.startSpeed
        }
        if (speed <= 0.0) return UNLIMITED
        return floor(remaining / speed + TimeMapMath.EPS).coerceAtMost(UNLIMITED.toDouble()).toInt()
    }
}

/** What [TransitionIntegrity.reconcile] changed (the UI may tell the user). */
data class TransitionNotice(val code: Code, val transitionId: String, val detail: String) {
    enum class Code { REMOVED_CLIP_MISSING, REMOVED_NOT_ADJACENT, REMOVED_NO_ROOM, DURATION_CLAMPED }
}

/**
 * Keeps transitions valid after every edit (plan WP 2.1). Run by
 * [TimelineEdit.applyWithIntegrity] (the history's apply / redo path), so
 * its deletions and clamps land in the same undo step as the edit:
 *
 *  (a) a cut transition whose clips no longer meet is removed;
 *  (b) the duration is clamped to [TransitionHandles.maxDuration] (unless
 *      `freezeHandles`), and shortened so it never overlaps an earlier
 *      transition on the same track; nothing left = removed;
 *  (c) a transition whose clip was deleted (or moved to another track) is removed;
 *  (d) split moves the transition at the old clip's out point to the right
 *      piece — done by [TimelineOps.split] itself, where the piece's identity
 *      is known; this pass then validates it like any other.
 *
 * A project without transitions is returned as the same instance.
 */
object TransitionIntegrity {

    fun reconcile(project: TimelineProject, facts: TimelineSourceFacts?): Pair<TimelineProject, List<TransitionNotice>> {
        if (project.transitions.isEmpty()) return project to emptyList()
        val notices = ArrayList<TransitionNotice>()
        val kept = ArrayList<TimelineTransition>(project.transitions.size)
        for (t in project.transitions) {
            val left = t.leftClipId?.let { project.clip(it) }
            val right = t.rightClipId?.let { project.clip(it) }
            if ((t.leftClipId != null && left == null) || (t.rightClipId != null && right == null) ||
                (left != null && left.trackId != t.trackId) || (right != null && right.trackId != t.trackId)
            ) {
                notices += TransitionNotice(TransitionNotice.Code.REMOVED_CLIP_MISSING, t.id, "its clip is gone or left the track")
                continue
            }
            if (left != null && right != null && !TransitionGeometry.adjacent(left, right)) {
                notices += TransitionNotice(TransitionNotice.Code.REMOVED_NOT_ADJACENT, t.id, "its clips no longer meet")
                continue
            }
            kept += t
        }

        // (b) clamp to handles / clips, then resolve overlaps per track in time order.
        val clamped = ArrayList<TimelineTransition>(kept.size)
        for (t in kept) {
            val max = TransitionHandles.maxDuration(project, facts, t)
            val d = minOf(t.durationFrames, max)
            if (d < 1) {
                notices += TransitionNotice(TransitionNotice.Code.REMOVED_NO_ROOM, t.id, "no room for any frame")
                continue
            }
            clamped += if (d != t.durationFrames) {
                notices += TransitionNotice(TransitionNotice.Code.DURATION_CLAMPED, t.id, "${t.durationFrames} -> $d frames")
                t.copy(durationFrames = d)
            } else t
        }
        val result = ArrayList<TimelineTransition>(clamped.size)
        val lastEnd = HashMap<String, Int>()
        val order = clamped.sortedBy { TransitionGeometry.interval(project, it)?.start ?: Int.MAX_VALUE }
        val accepted = HashMap<String, TimelineTransition>()
        for (t in order) {
            val prevEnd = lastEnd[t.trackId] ?: Int.MIN_VALUE
            var d = t.durationFrames
            var iv = TransitionGeometry.interval(project, t, d)
            while (iv != null && d >= 1 && iv.start < prevEnd) {
                d--
                iv = if (d >= 1) TransitionGeometry.interval(project, t, d) else null
            }
            if (iv == null || d < 1) {
                notices += TransitionNotice(TransitionNotice.Code.REMOVED_NO_ROOM, t.id, "overlaps another transition")
                continue
            }
            if (d != t.durationFrames) {
                notices += TransitionNotice(TransitionNotice.Code.DURATION_CLAMPED, t.id, "${t.durationFrames} -> $d frames (overlap)")
            }
            accepted[t.id] = if (d != t.durationFrames) t.copy(durationFrames = d) else t
            lastEnd[t.trackId] = iv.end
        }
        // Keep the project's own order (stable bytes).
        for (t in clamped) accepted[t.id]?.let { result += it }
        if (result == project.transitions) return project to notices
        return project.copy(transitions = result) to notices
    }
}

/** The shared validity / placement rule of the transition edits (WP 2.1). */
internal object TransitionEdits {

    /**
     * [project] with [t] placed: it replaces the transition with its id (in
     * place) and any transition at the same clip edge (same left clip = the
     * same out point, same right clip = the same in point). Null = refused:
     * not a video track, a clip missing or on another track, a cut whose clips
     * do not meet, or a duration < 1.
     */
    fun put(project: TimelineProject, t: TimelineTransition): TimelineProject? {
        if (t.durationFrames < 1) return null
        if (project.track(t.trackId)?.kind != TrackKind.VIDEO) return null
        val left = t.leftClipId?.let { project.clip(it) ?: return null }
        val right = t.rightClipId?.let { project.clip(it) ?: return null }
        if (left != null && left.trackId != t.trackId) return null
        if (right != null && right.trackId != t.trackId) return null
        if (left != null && right != null && !TransitionGeometry.adjacent(left, right)) return null
        fun clash(o: TimelineTransition) = o.id != t.id &&
            ((t.leftClipId != null && o.leftClipId == t.leftClipId) || (t.rightClipId != null && o.rightClipId == t.rightClipId))
        val out = ArrayList<TimelineTransition>(project.transitions.size + 1)
        var placed = false
        for (o in project.transitions) {
            when {
                o.id == t.id -> { out += t; placed = true }
                clash(o) -> Unit
                else -> out += o
            }
        }
        if (!placed) out += t
        return project.copy(transitions = out)
    }
}
