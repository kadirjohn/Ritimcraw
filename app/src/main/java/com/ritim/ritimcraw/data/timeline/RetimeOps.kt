package com.ritim.ritimcraw.data.timeline

import kotlin.math.abs
import kotlin.math.floor

/**
 * WP 4.2: the edit rules of a RETIMED clip (one with a readable time map,
 * [ClipTimeMap] / [TimeMapMath]). Pure, like [TimelineOps], which calls in
 * here whenever the clip it edits carries a map — a clip without one never
 * reaches this file, so its edits stay exactly what they were.
 *
 * Units: clip-local timeline time t (project frames), consumed source s(t)
 * (project grid, from `sourceRange.start`); L = s(D) = `sourceRange.duration`.
 *
 *  - SPEED CHANGE ([setTimeMap]): the consumed source L is kept, the new
 *    duration is D' = t'(L) under the new map (L / v at constant speed),
 *    rounded DOWN to a whole frame (never consumes more source than before).
 *    With ripple the clips after it on its track move by D' - D; without
 *    ripple a D' that would run into the next clip is clamped to the gap
 *    and the clip consumes less.
 *  - TRIM ([trim]): a timeline delta Δ off an edge cuts Δ off that end of
 *    the segment list; the source edge moves by s(Δ) (the START edge) or to
 *    s(D - Δ) (the END edge). A reversed clip plays its source backwards, so
 *    its timeline start is the source END: the source edges swap.
 *  - SPLIT ([split]): the segment list is cut at local t (left = prefix,
 *    right = suffix); the right piece's source starts at start + s(t) (a
 *    reversed clip's right piece is the source's LOWER part). The pieces'
 *    frames concatenate to the unsplit clip's frames. One corner keeps WP
 *    4.1's in-range rule instead: a split INSIDE a freeze whose held instant
 *    is exactly a source-frame boundary — the left piece then ends on that
 *    instant and its held frames show the last frame inside its range.
 *  - FREEZE ([freezeFrameAt]): a [SpeedSegment.Freeze] holding local frame k
 *    is inserted and the rest ripples.
 *  - LINKED AUDIO gets the same map, the same duration change and the same
 *    trims (either half of a pair edits the pair through its video). A
 *    detached audio clip is independent: it never follows.
 */
object RetimeOps {

    /** FreezeFrameAt's default hold (plan WP 4.2: 2 s). */
    const val DEFAULT_FREEZE_SECONDS = 2.0

    /** Snap distance for frame-grid rounding (a bisection result a hair off a whole frame). */
    private const val SNAP = 1e-6

    /** Shorter pieces are float noise, not segments. */
    private const val TINY = 1e-9

    /** [clip]'s readable time map, or null (none, or one this build cannot read: plays 1x). */
    fun mapOf(clip: TimelineClip): ClipTimeMap? = ClipTimeMapWire.decode(clip.timeMap)

    /** True when [clipId] or its linked partner carries a readable time map. */
    fun isRetimed(project: TimelineProject, clipId: String): Boolean {
        val c = project.clip(clipId) ?: return false
        if (mapOf(c) != null) return true
        return TimelineOps.linkedPartner(project, clipId)?.let { mapOf(it) != null } ?: false
    }

    /**
     * Plan Q3: ripple is ON for a clip on the MAIN video track (the first video
     * track by index — V1) and OFF on upper tracks (and independent audio).
     * The audio half of a pair answers for its video.
     */
    fun defaultRipple(project: TimelineProject, clipId: String): Boolean {
        val clip = TimelineOps.boundVideo(project, clipId) ?: project.clip(clipId) ?: return false
        val main = TimelineTracks.ofKind(project, TrackKind.VIDEO).firstOrNull() ?: return false
        return clip.trackId == main.id
    }

    /** [DEFAULT_FREEZE_SECONDS] on [project]'s grid, whole frames (>= 1). */
    fun defaultFreezeFrames(project: TimelineProject): Double =
        maxOf(1.0, Math.round(DEFAULT_FREEZE_SECONDS * project.output.rate.value).toDouble())

    // ------------------------------------------------------------------ map algebra

    /**
     * The part of [map] over clip-local time [from, to): the segments cut at
     * both ends (a ramp piece keeps the parent curve exactly — LINEAR as a
     * new ramp between its edge speeds, SMOOTH as a window), extended past
     * the map's end at its end speed (the [TimeMapMath] edge extension).
     * Reverse / interp / audio carry over.
     */
    fun slice(map: ClipTimeMap, from: Double, to: Double): ClipTimeMap {
        require(from >= 0.0 && to > from) { "slice $from..$to" }
        val out = ArrayList<SpeedSegment>(map.segments.size + 1)
        var t0 = 0.0
        for (seg in map.segments) {
            val t1 = t0 + seg.durationFrames
            val a = maxOf(from, t0)
            val b = minOf(to, t1)
            if (b - a > TINY) out += piece(seg, a - t0, b - t0)
            t0 = t1
        }
        val ext = to - maxOf(from, t0)
        if (ext > TINY) {
            val last = map.segments.last()
            val v = last.endSpeed
            val lastOut = out.lastOrNull()
            // The last segment is in the slice: lengthen it when it already runs at that speed.
            out += when {
                from < t0 && last is SpeedSegment.Constant && lastOut is SpeedSegment.Constant -> {
                    out.removeAt(out.lastIndex)
                    SpeedSegment.Constant(lastOut.durationFrames + ext, lastOut.speed)
                }
                from < t0 && last is SpeedSegment.Freeze && lastOut is SpeedSegment.Freeze -> {
                    out.removeAt(out.lastIndex)
                    SpeedSegment.Freeze(lastOut.durationFrames + ext)
                }
                v > 0.0 -> SpeedSegment.Constant(ext, v)
                else -> SpeedSegment.Freeze(ext)
            }
        }
        return map.copy(segments = out)
    }

    /** [seg] over [a, b) of its own time (0 <= a < b <= its duration). */
    private fun piece(seg: SpeedSegment, a: Double, b: Double): SpeedSegment {
        val d = b - a
        val whole = a <= TINY && seg.durationFrames - b <= TINY
        return when (seg) {
            is SpeedSegment.Constant -> if (whole) seg else SpeedSegment.Constant(d, seg.speed)
            is SpeedSegment.Freeze -> if (whole) seg else SpeedSegment.Freeze(d)
            is SpeedSegment.Ramp -> when {
                whole -> seg
                // Speed is linear in time: the piece is the ramp between its edge speeds, exactly.
                seg.curve == RampCurve.LINEAR ->
                    SpeedSegment.Ramp(d, TimeMapMath.speed(seg, a), TimeMapMath.speed(seg, b), RampCurve.LINEAR)
                else -> {
                    val w = seg.phaseEnd - seg.phaseStart
                    val p0 = if (a <= TINY) seg.phaseStart else seg.phaseStart + w * (a / seg.durationFrames)
                    val p1 = if (seg.durationFrames - b <= TINY) seg.phaseEnd else seg.phaseStart + w * (b / seg.durationFrames)
                    seg.copy(durationFrames = d, phaseStart = p0, phaseEnd = p1)
                }
            }
        }
    }

    /**
     * [map] fitted to consume [consumed] source: the whole-frame duration D'
     * (>= 1) at which it has used [consumed] (rounded down, so never more),
     * and the map cut / extended to exactly D'. A map that consumes exactly
     * [consumed] keeps its trailing freezes; one that ends frozen before
     * reaching it continues at 1x.
     */
    fun fitToConsumption(map: ClipTimeMap, consumed: Double): Pair<ClipTimeMap, Double> {
        val table = TimeMapMath.Table(map)
        var base = map
        val t = when {
            abs(table.totalConsumed - consumed) <= SNAP -> table.duration
            consumed < table.totalConsumed || map.segments.last().endSpeed > 0.0 -> table.timeAt(consumed)
            else -> {
                val rest = consumed - table.totalConsumed
                base = map.copy(segments = map.segments + SpeedSegment.Constant(rest, 1.0))
                table.duration + rest
            }
        }
        val d = maxOf(1.0, floor(t + SNAP))
        return slice(base, 0.0, d) to d
    }

    // ------------------------------------------------------------------ edits

    /**
     * Sets (or with null removes) [clipId]'s time map ([TimelineEdit.SetClipTimeMap]).
     * [map]'s segments give the SHAPE; it is fitted to the clip's consumed source
     * ([fitToConsumption]). Removing a map plays the consumed source at 1x
     * (whole frames). Null = nothing to do (missing clip, still, text, unchanged).
     */
    fun setTimeMap(project: TimelineProject, clipId: String, map: ClipTimeMap?, ripple: Boolean): TimelineProject? {
        val clip = editable(project, clipId) ?: return null
        if (map == null && clip.timeMap == null) return null
        val consumed = clip.sourceRange.duration
        if (consumed <= 0.0) return null
        return if (map == null) {
            commit(project, clip, null, maxOf(1.0, floor(consumed + SNAP)), ripple)
        } else {
            val (fitted, d) = fitToConsumption(map, consumed)
            commit(project, clip, fitted, d, ripple)
        }
    }

    /**
     * Freezes local frame [localFrame] of [clipId] for [holdFrames] more frames
     * ([TimelineEdit.FreezeFrameAt]): the map is split around that frame and a
     * [SpeedSegment.Freeze] goes in; the clip grows by the hold and the rest
     * ripples. The cut sits at the frame's CENTRE (local k + 0.5), so the held
     * sample is exactly the one frame k shows (D5 centre sampling) at any
     * source / project rate. A clip without a map gets a 1x map around it.
     */
    fun freezeFrameAt(
        project: TimelineProject,
        clipId: String,
        localFrame: Double,
        holdFrames: Double,
        ripple: Boolean = true,
    ): TimelineProject? {
        val clip = editable(project, clipId) ?: return null
        val d = clip.timelineRange.duration
        val k = floor(localFrame + SNAP)
        val hold = floor(holdFrames + SNAP)
        if (!k.isFinite() || !hold.isFinite() || k < 0.0 || k >= d || hold < 1.0) return null
        val base = mapOf(clip) ?: ClipTimeMap.constant(d, 1.0)
        val cut = k + 0.5
        val segments = slice(base, 0.0, cut).segments + SpeedSegment.Freeze(hold) + slice(base, cut, d).segments
        return commit(project, clip, base.copy(segments = segments), d + hold, ripple)
    }

    /**
     * Trims [delta] TIMELINE frames off [edge] of a retimed [clip] (the
     * [TimelineOps.trim] path for a clip with a map; START shrinks with
     * delta > 0, END with delta < 0, the "one delta" sign rule). The linked
     * audio follows with the same delta. Null = would extend or empty it.
     */
    internal fun trim(
        project: TimelineProject,
        clip: TimelineClip,
        map: ClipTimeMap,
        edge: TimelineOps.TrimEdge,
        delta: Double,
    ): TimelineProject? {
        val cut = if (edge == TimelineOps.TrimEdge.START) delta else -delta
        if (!(cut > 0.0 && cut < clip.timelineRange.duration)) return null
        val trimmed = trimClip(clip, map, edge, cut)
        val audio = clip.linkedAudioId?.let { project.clip(it) }
        val audioTrimmed = audio?.let { a ->
            val am = mapOf(a)
            if (am != null && cut < a.timelineRange.duration) trimClip(a, am, edge, cut)
            else if (am == null && cut < a.timelineRange.duration) TimelineOps.trimClipOnly(a, edge, delta)
            else a
        }
        val clips = project.clips.map {
            when (it.id) {
                clip.id -> trimmed
                audio?.id -> audioTrimmed ?: it
                else -> it
            }
        }
        return transitionHook(project.copy(clips = clips), listOfNotNull(clip.id, audio?.id))
    }

    /** One retimed clip with [cut] timeline frames off [edge] (0 < cut < D). */
    private fun trimClip(clip: TimelineClip, map: ClipTimeMap, edge: TimelineOps.TrimEdge, cut: Double): TimelineClip {
        val d = clip.timelineRange.duration
        val s = clip.sourceRange
        val t = clip.timelineRange
        val table = TimeMapMath.Table(map)
        return when (edge) {
            TimelineOps.TrimEdge.START -> {
                val c = table.s(cut).coerceIn(0.0, s.duration)
                clip.copy(
                    sourceRange = if (map.reverse) FrameRange(s.start, s.end - c) else FrameRange(s.start + c, s.end),
                    timelineRange = FrameRange(t.start + cut, t.end),
                    timeMap = ClipTimeMapWire.encode(slice(map, cut, d), clip.timeMap),
                )
            }
            TimelineOps.TrimEdge.END -> {
                val keep = table.s(d - cut).coerceIn(0.0, s.duration)
                clip.copy(
                    sourceRange = if (map.reverse) FrameRange(s.end - keep, s.end) else FrameRange(s.start, s.start + keep),
                    timelineRange = FrameRange(t.start, t.end - cut),
                    timeMap = ClipTimeMapWire.encode(slice(map, 0.0, d - cut), clip.timeMap),
                )
            }
        }
    }

    /** The two pieces of a retimed clip split [offset] frames in: source ranges and maps. */
    internal data class SplitPieces(
        val leftSource: FrameRange,
        val rightSource: FrameRange,
        val leftMap: com.ritim.ritimcraw.data.project2.JsonValue?,
        val rightMap: com.ritim.ritimcraw.data.project2.JsonValue?,
    )

    /** [clip] (carrying [map]) split at local time [offset] (0 < offset < D). */
    internal fun split(clip: TimelineClip, map: ClipTimeMap, offset: Double): SplitPieces {
        val s = clip.sourceRange
        val c = TimeMapMath.Table(map).s(offset).coerceIn(0.0, s.duration)
        val left = slice(map, 0.0, offset)
        val right = slice(map, offset, clip.timelineRange.duration)
        return if (map.reverse) {
            SplitPieces(
                FrameRange(s.end - c, s.end),
                FrameRange(s.start, s.end - c),
                ClipTimeMapWire.encode(left, clip.timeMap),
                ClipTimeMapWire.encode(right, clip.timeMap),
            )
        } else {
            SplitPieces(
                FrameRange(s.start, s.start + c),
                FrameRange(s.start + c, s.end),
                ClipTimeMapWire.encode(left, clip.timeMap),
                ClipTimeMapWire.encode(right, clip.timeMap),
            )
        }
    }

    /** [map] stretched by [k] in time (project fps change): speeds unchanged, durations x k. */
    internal fun scaled(map: ClipTimeMap, k: Double): ClipTimeMap = map.copy(
        segments = map.segments.map {
            when (it) {
                is SpeedSegment.Constant -> it.copy(durationFrames = it.durationFrames * k)
                is SpeedSegment.Ramp -> it.copy(durationFrames = it.durationFrames * k)
                is SpeedSegment.Freeze -> it.copy(durationFrames = it.durationFrames * k)
            }
        },
    )

    // ------------------------------------------------------------------ shared

    /** The clip a retime edit acts on: the pair's VIDEO for either half; never a still or text. */
    private fun editable(project: TimelineProject, clipId: String): TimelineClip? {
        val target = project.clip(clipId) ?: return null
        val clip = TimelineOps.boundVideo(project, clipId) ?: target
        if (StillClips.isStill(clip) || clip.sourceId == null || clip.kind == ClipKind.TEXT) return null
        return clip
    }

    /**
     * Puts [map] (null = none) on [clip] with timeline duration [wanted]: clamps
     * to the gap before the next clip when not rippling, recomputes the consumed
     * source L' = s(D') (the source edge the clip's first frame shows stays put),
     * applies the same to the linked audio, ripples, re-validates transitions.
     */
    private fun commit(
        project: TimelineProject,
        clip: TimelineClip,
        map: ClipTimeMap?,
        wanted: Double,
        ripple: Boolean,
    ): TimelineProject? {
        var d = wanted
        var m = map
        if (!ripple) {
            val gap = nextStartOnTrack(project, clip)?.let { it - clip.timelineRange.start }
            if (gap != null && d > gap) {
                d = maxOf(1.0, floor(gap + SNAP))
                m = m?.let { slice(it, 0.0, d) }
            }
        }
        val oldL = clip.sourceRange.duration
        var consumed = m?.let { TimeMapMath.Table(it).s(d) } ?: d
        if (abs(consumed - oldL) <= SNAP) consumed = oldL
        val reverse = m?.reverse ?: false
        fun retimed(c: TimelineClip): TimelineClip {
            val s = c.sourceRange
            return c.copy(
                timeMap = ClipTimeMapWire.encode(m, c.timeMap),
                sourceRange = if (reverse) FrameRange(s.end - consumed, s.end) else FrameRange(s.start, s.start + consumed),
                timelineRange = FrameRange(c.timelineRange.start, c.timelineRange.start + d),
            )
        }
        val newClip = retimed(clip)
        if (newClip == clip) return null
        val audio = clip.linkedAudioId?.let { project.clip(it) }?.takeIf { !StillClips.isStill(it) }
        var clips = project.clips.map {
            when (it.id) {
                clip.id -> newClip
                audio?.id -> retimed(it)
                else -> it
            }
        }
        val delta = d - clip.timelineRange.duration
        if (ripple && delta != 0.0) {
            clips = rippled(project, clips, clip, delta, skip = setOfNotNull(clip.id, audio?.id))
        }
        return transitionHook(project.copy(clips = clips), listOfNotNull(clip.id, audio?.id))
    }

    /** The start of the first OTHER clip on [clip]'s track at or after its end; null = none. */
    private fun nextStartOnTrack(project: TimelineProject, clip: TimelineClip): Double? =
        project.clips
            .filter { it.id != clip.id && it.trackId == clip.trackId && it.timelineRange.start >= clip.timelineRange.end - SNAP }
            .minOfOrNull { it.timelineRange.start }

    /**
     * RIPPLE: every clip on [edited]'s track that starts at or after its OLD end
     * moves by [delta], and so does each moved clip's linked partner (A/V stay
     * in sync). [skip] = the edited pair itself.
     */
    private fun rippled(
        project: TimelineProject,
        clips: List<TimelineClip>,
        edited: TimelineClip,
        delta: Double,
        skip: Set<String>,
    ): List<TimelineClip> {
        val movers = HashSet<String>()
        for (c in project.clips) {
            if (c.id in skip || c.trackId != edited.trackId) continue
            if (c.timelineRange.start < edited.timelineRange.end - SNAP) continue
            movers += c.id
            TimelineOps.linkedPartner(project, c.id)?.let { if (it.id !in skip) movers += it.id }
        }
        if (movers.isEmpty()) return clips
        return clips.map {
            if (it.id in movers) {
                it.copy(timelineRange = FrameRange(it.timelineRange.start + delta, it.timelineRange.end + delta))
            } else {
                it
            }
        }
    }

    /**
     * HOOK (WP 2.1): a retime edit changes clip edges and the source a clip
     * consumes, so the transitions around [clipIds] are re-validated here
     * with [TransitionIntegrity] (no source facts at this level: adjacency
     * and clip-length limits; the history's pass with facts clamps handles).
     * A project without transitions comes back as the same instance.
     */
    @Suppress("UNUSED_PARAMETER")
    internal fun transitionHook(project: TimelineProject, clipIds: List<String>): TimelineProject =
        TransitionIntegrity.reconcile(project, null).first
}
