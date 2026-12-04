package com.ritim.ritimcraw.data.timeline

/**
 * Pure timeline edit operations (TL-03..TL-07, TL-17) — the functional
 * core TimelineEdit's transaction objects call into. All functions are
 * pure: they take a TimelineProject (or a clip) and return the edited
 * copy; nothing mutates in place. The transaction layer (TimelineEdit)
 * wraps these with inverse generation for undo; the UI mission calls the
 * transactions, not these directly, except for read-only queries (snap
 * candidates, resolved length) which are safe to call anywhere.
 *
 * SOURCE-LINKED AUDIO (TL-05). A video clip may carry linkedAudioId — the
 * id of its attached audio clip (same source, split from the import).
 * split splits the linked audio at the SAME edit point (frame-precise on
 * the shared timebase), and trim of a video clip trims its linked audio
 * by the same delta so A/V stay in sync. The link is by id, not position,
 * so it survives every edit (the ID STABILITY rule).
 */

object TimelineOps {

    // ---------------------------------------------------------------
    // TL-03: add, move, duplicate, delete
    // ---------------------------------------------------------------

    /**
     * Adds a clip to the project. The clip must already carry its stable
     * id (TimelineIds.newId at the UI's insert point) — the model never
     * mints or regenerates ids.
     */
    fun add(project: TimelineProject, clip: TimelineClip): TimelineProject =
        project.copy(clips = project.clips + clip)

    /**
     * Moves a clip by delta frames on the timeline (same track) or to a
     * different track (trackId change). Timeline placement moves; the
     * source range does NOT (moving a clip on the timeline never changes
     * which part of the source it uses). Id preserved.
     */
    fun move(
        project: TimelineProject,
        clipId: String,
        timelineStart: Double,
        trackId: String? = null,
    ): TimelineProject {
        val clip = project.clip(clipId) ?: return project
        // WP 4.3: a linked A/V pair moves TOGETHER — the partner shifts by the same
        // delta on its OWN track (moving the audio half to another audio track keeps
        // the video where it is). The delta never pushes either half before frame 0.
        val partner = linkedPartner(project, clipId)
        var delta = timelineStart - clip.timelineRange.start
        if (partner != null) {
            delta = maxOf(delta, -minOf(clip.timelineRange.start, partner.timelineRange.start))
        }
        val start = clip.timelineRange.start + delta
        val moved = clip.copy(
            trackId = trackId ?: clip.trackId,
            timelineRange = FrameRange(start, start + clip.timelineRange.duration),
        )
        return project.copy(
            clips = project.clips.map {
                when (it.id) {
                    clipId -> moved
                    partner?.id -> it.copy(
                        timelineRange = FrameRange(it.timelineRange.start + delta, it.timelineRange.end + delta),
                    )
                    else -> it
                }
            },
        )
    }

    // ---------------------------------------------------------------
    // WP 4.3: linked A/V pairs
    // ---------------------------------------------------------------

    /**
     * The other half of [clipId]'s linked A/V pair, or null. The join is the
     * video's `linkedAudioId` (TL-05, the authority); `linkId` mirrors it on both
     * halves ([pairLinkId]) for the schema. A dangling link has no partner.
     */
    fun linkedPartner(project: TimelineProject, clipId: String): TimelineClip? {
        val clip = project.clip(clipId) ?: return null
        clip.linkedAudioId?.let { return project.clip(it) }
        return boundVideo(project, clipId)
    }

    /** The VIDEO clip whose `linkedAudioId` points at [audioClipId], or null. */
    fun boundVideo(project: TimelineProject, audioClipId: String): TimelineClip? =
        project.clips.firstOrNull { it.linkedAudioId == audioClipId }

    /** The shared `linkId` of the pair whose video half is [videoId] (deterministic: redo-safe). */
    fun pairLinkId(videoId: String): String = "l-$videoId"

    /**
     * "Sesi ayır" (WP 4.3): breaks [clipId]'s pair (either half may be given). The
     * audio clip becomes INDEPENDENT (it keeps playing, now movable on its own); the
     * video loses the link and gets [AudioPlan.DETACHED_AUDIO_EXTRA], so its own
     * source sound does NOT come back — never double audio. Null = not a live pair.
     */
    fun detachAudio(project: TimelineProject, clipId: String): TimelineProject? {
        val clip = project.clip(clipId) ?: return null
        val video = if (clip.linkedAudioId != null) clip else boundVideo(project, clipId) ?: return null
        val audioId = video.linkedAudioId ?: return null
        if (project.clip(audioId) == null) return null
        return project.copy(
            clips = project.clips.map {
                when (it.id) {
                    video.id -> it.copy(
                        linkedAudioId = null,
                        linkId = null,
                        extras = it.extras + (AudioPlan.DETACHED_AUDIO_EXTRA to
                            com.ritim.ritimcraw.data.project2.JsonValue.Str(audioId)),
                    )
                    audioId -> it.copy(linkId = null)
                    else -> it
                }
            },
        )
    }

    /**
     * WP 4.6 "Kaynağı değiştir": [clipId] (an audio clip) plays [sourceId] from its
     * start in the SAME timeline slot, shortened to [sourceFrames] when the new file
     * is shorter. A linked half is detached first (the video must not fall back to
     * its own sound, nor play the new file). Null = no such clip / nothing changes.
     */
    fun replaceSource(project: TimelineProject, clipId: String, sourceId: String, sourceFrames: Double): TimelineProject? {
        val base = detachAudio(project, clipId) ?: project
        val clip = base.clip(clipId) ?: return null
        val duration = minOf(clip.timelineRange.duration, sourceFrames).coerceAtLeast(1.0)
        val replaced = clip.copy(
            sourceId = sourceId,
            sourceRange = FrameRange(0.0, duration),
            timelineRange = FrameRange(clip.timelineRange.start, clip.timelineRange.start + duration),
            // WP 4.2: the new file plays from its start at 1x (the old map described the old source).
            timeMap = null,
        )
        if (replaced == clip && base === project) return null
        return base.copy(clips = base.clips.map { if (it.id == clipId) replaced else it })
    }

    /**
     * Duplicates a clip with a FRESH id (a duplicate is a new object; the
     * original keeps its id — two clips must never share an id). The copy
     * starts at the SAME timeline position (an in-place twin the caller
     * then moves — the model does not guess a drop offset). Linked audio
     * is NOT auto-duplicated (the caller decides whether the duplicate
     * carries a link; the model does not guess a second audio clip into
     * existence), so the copy's linkedAudioId is null.
     */
    fun duplicate(project: TimelineProject, clipId: String, newId: String, partnerNewId: String? = null): TimelineProject {
        val clip = project.clip(clipId) ?: return project
        // WP 4.3: with [partnerNewId], a linked half duplicates the WHOLE pair — both
        // copies get fresh ids and a NEW pair link (never the original's).
        val partner = partnerNewId?.let { linkedPartner(project, clipId) }
        if (partner != null && partnerNewId != null) {
            val clipIsVideo = clip.linkedAudioId != null
            val video = if (clipIsVideo) clip else partner
            val audio = if (clipIsVideo) partner else clip
            val vId = if (clipIsVideo) newId else partnerNewId
            val aId = if (clipIsVideo) partnerNewId else newId
            val lid = pairLinkId(vId)
            return project.copy(
                clips = project.clips +
                    video.copy(id = vId, linkedAudioId = aId, linkId = lid) +
                    audio.copy(id = aId, linkedAudioId = null, linkId = lid),
            )
        }
        // linkId (schema v2) names one A/V pair; the twin is not part of it.
        val copy = clip.copy(id = newId, linkedAudioId = null, linkId = null)
        return project.copy(clips = project.clips + copy)
    }

    /**
     * Deletes a clip by id. Missing id is a no-op (the delete-then-refresh
     * race rule from ClipDeletion). Ids of other clips are untouched.
     */
    fun delete(project: TimelineProject, clipId: String): TimelineProject =
        project.copy(clips = project.clips.filterNot { it.id == clipId })

    /**
     * Adds a track. Track ids are stable strings minted by the caller.
     */
    fun addTrack(project: TimelineProject, track: TimelineTrack): TimelineProject {
        if (project.tracks.any { it.id == track.id }) return project
        return project.copy(tracks = project.tracks + track)
    }

    /**
     * Deletes a track AND its clips (a track delete empties the lane).
     * Clips on other tracks are untouched.
     */
    fun deleteTrack(project: TimelineProject, trackId: String): TimelineProject =
        project.copy(
            tracks = project.tracks.filterNot { it.id == trackId },
            clips = project.clips.filterNot { it.trackId == trackId },
        )

    // ---------------------------------------------------------------
    // TL-04: trim from start and end — the same time contract
    // ---------------------------------------------------------------

    /**
     * TRIM, the TL-04 contract in one function: both edges use the same
     * time contract, so ONE function trims either edge on the SAME
     * numbers. [edge] picks the edge; [newPosition] is the edge's new
     * position on the project frame grid — for START it is the new first
     * frame USED in the source (and the new timeline start), for END it
     * is the new exclusive last frame.
     *
     * The invariant kept: sourceRange and timelineRange keep EQUAL
     * duration, and the untouched edge stays fixed. Trimming start by d
     * moves BOTH sourceRange.start and timelineRange.start by +d (the
     * source skips its first d frames; the timeline slot shrinks by d).
     * Trimming end by d moves BOTH sourceRange.end and timelineRange.end
     * by -d. No unit conversion anywhere — the timebase contract.
     *
     * The linked audio clip (linkedAudioId) is trimmed by the SAME delta
     * at the same edge so A/V stay in sync (TL-05's link rule).
     *
     * Returns null when the clip is missing, the trim would empty or
     * invert the clip, or the new position is outside the clip's current
     * range (trims only shrink; extending is a different operation).
     */
    fun trim(
        project: TimelineProject,
        clipId: String,
        edge: TrimEdge,
        newPosition: Double,
    ): TimelineProject? {
        val clip = project.clip(clipId) ?: return null
        // WP 3.2: a still has no source-duration limit — its edges trim AND
        // extend (clamped to 0 / the neighbours, >= 1 frame), see StillClips.trim.
        if (StillClips.isFreeLength(clip)) return StillClips.trim(project, clipId, edge, newPosition)
        // WP 4.3: trimming the AUDIO half of a pair trims the pair — the video drives
        // (same edge, same delta), and the video's own rule drags the audio along.
        boundVideo(project, clipId)?.takeIf { !StillClips.isStill(it) }?.let { v ->
            val d = deltaFor(edge, clip.sourceRange, newPosition)
            val vEdge = if (edge == TrimEdge.START) v.sourceRange.start else v.sourceRange.end
            return trim(project, v.id, edge, vEdge + d)
        }
        // WP 4.2: a RETIMED clip trims on its timeline axis — the delta (newPosition
        // minus the edge's current source position, the UI's "one delta") is
        // TIMELINE frames, cut off the segment list; the source edge follows s(t).
        RetimeOps.mapOf(clip)?.let { map ->
            return RetimeOps.trim(project, clip, map, edge, deltaFor(edge, clip.sourceRange, newPosition))
        }
        val range = clip.sourceRange
        // Both edges share ONE validity rule (the TL-04 contract, made
        // symmetric): the new edge position must be STRICTLY inside the
        // current range — at either edge the clip would be empty, outside
        // it the trim would extend or invert. Trims only shrink.
        if (newPosition <= range.start || newPosition >= range.end) return null
        val trimmed: TimelineClip = when (edge) {
            TrimEdge.START -> clip.copy(
                sourceRange = FrameRange(newPosition, range.end),
                timelineRange = FrameRange(clip.timelineRange.start + (newPosition - range.start), clip.timelineRange.end),
            )
            TrimEdge.END -> clip.copy(
                sourceRange = FrameRange(range.start, newPosition),
                timelineRange = FrameRange(clip.timelineRange.start, clip.timelineRange.end - (range.end - newPosition)),
            )
        }
        var clips = project.clips.map { if (it.id == clipId) trimmed else it }
        // Linked audio follows the same edit (TL-05): same edge, same
        // delta, so the attached audio stays in sync with the video.
        clip.linkedAudioId?.let { audioId ->
            val audio = clips.firstOrNull { it.id == audioId }
            if (audio != null) {
                val audioTrimmed = trimClipOnly(audio, edge, deltaFor(edge, range, newPosition))
                clips = clips.map { if (it.id == audio.id) audioTrimmed else it }
            }
        }
        return project.copy(clips = clips)
    }

    /** Which edge a trim acts on. */
    enum class TrimEdge { START, END }

    /**
     * The UNDO path for trim: restores an edge to its pre-trim position,
     * bypassing the shrink-only guard (an undo legitimately EXTENDS the
     * clip back). Same dual-edge contract as [trim] — both ranges move
     * by the same delta — and the linked audio follows the same way.
     * Internal: only TimelineEdit.TrimClip's inverse builds one.
     */
    internal fun trimRestore(
        project: TimelineProject,
        clipId: String,
        edge: TrimEdge,
        oldPosition: Double,
    ): TimelineProject? {
        val clip = project.clip(clipId) ?: return null
        val s = clip.sourceRange
        // WP 4.3: the audio half's trim was the pair's — restore the pair through the video.
        boundVideo(project, clipId)?.takeIf { !StillClips.isStill(it) }?.let { v ->
            val d = when (edge) {
                TrimEdge.START -> oldPosition - s.start
                TrimEdge.END -> oldPosition - s.end
            }
            val vEdge = if (edge == TrimEdge.START) v.sourceRange.start else v.sourceRange.end
            return trimRestore(project, v.id, edge, vEdge + d)
        }
        // The restore delta: how far the edge moves back. The linked
        // audio follows by the SAME delta (the forward trim's rule,
        // mirrored) — one number, both clips, no separate inversion.
        val delta = when (edge) {
            TrimEdge.START -> oldPosition - s.start // restoring start: +d
            TrimEdge.END -> oldPosition - s.end // restoring end: +d
        }
        val restored: TimelineClip = when (edge) {
            TrimEdge.START -> clip.copy(
                sourceRange = FrameRange(s.start + delta, s.end),
                timelineRange = FrameRange(clip.timelineRange.start + delta, clip.timelineRange.end),
            )
            TrimEdge.END -> clip.copy(
                sourceRange = FrameRange(s.start, s.end + delta),
                timelineRange = FrameRange(clip.timelineRange.start, clip.timelineRange.end + delta),
            )
        }
        var clips = project.clips.map { if (it.id == clipId) restored else it }
        clip.linkedAudioId?.let { audioId ->
            val audio = clips.firstOrNull { it.id == audioId }
            if (audio != null) {
                clips = clips.map { if (it.id == audioId) trimClipOnly(audio, edge, delta) else it }
            }
        }
        return project.copy(clips = clips)
    }

    private fun deltaFor(edge: TrimEdge, old: FrameRange, newPosition: Double): Double =
        when (edge) {
            TrimEdge.START -> newPosition - old.start
            TrimEdge.END -> newPosition - old.end
        }

    /** Trims one clip (no linked-audio follow) by a delta at an edge. */
    internal fun trimClipOnly(clip: TimelineClip, edge: TrimEdge, delta: Double): TimelineClip {
        val s = clip.sourceRange
        val t = clip.timelineRange
        return when (edge) {
            TrimEdge.START -> clip.copy(
                sourceRange = FrameRange(s.start + delta, s.end),
                timelineRange = FrameRange(t.start + delta, t.end),
            )
            TrimEdge.END -> clip.copy(
                sourceRange = FrameRange(s.start, s.end + delta),
                timelineRange = FrameRange(t.start, t.end + delta),
            )
        }
    }

    // ---------------------------------------------------------------
    // TL-05: frame-precise split at the playhead
    // ---------------------------------------------------------------

    /**
     * Splits a clip at [frame] (the playhead, project frame grid) into a
     * LEFT and a RIGHT piece. Frame precision (TL-05, "kare
     * hassasiyetinde"): the split lands on the frame grid, and the two
     * pieces' source ranges REJOIN to EXACTLY the old range —
     * left.sourceRange ∪ right.sourceRange == old.sourceRange with no
     * gap and no overlap, at frame precision (locked by the rejoin test).
     *
     * The LEFT piece keeps the clip's id (the clip continues; the right
     * piece is the new one) — the convention that keeps grades and links
     * anchored to the surviving left piece, documented so the UI shows
     * "split" as one clip becoming two, not a delete+add. The right piece
     * gets [rightId] (minted by the caller, so the caller can pre-book
     * the id for its own bookkeeping before applying — and so the
     * transaction layer knows the id for undo).
     *
     * Linked audio (linkedAudioId) splits at the SAME edit point (TL-05):
     * the audio's own playhead-relative position is the video's frame -
     * video.timelineRange.start + audio.timelineRange.start (the shared
     * timebase), and the audio's left piece keeps the audio clip's id.
     * The new audio right piece gets [audioRightId] when supplied (the
     * transaction layer supplies it so undo can address the piece), else
     * a freshly minted id. The new pieces carry the new cross-link
     * (left.video.linkedAudioId = audio left id, right.video.linkedAudioId
     * = audio right id).
     *
     * Returns the split result, or null when the clip is missing or the
     * frame is not strictly inside the clip (edges and outside are
     * no-ops — a split at the boundary produces nothing to split). A
     * linked audio whose mapped edit point falls outside the audio clip
     * is left UNSPLIT (the video still splits; the link survives on the
     * piece that covers it — mismatched A/V ranges are the caller's data
     * problem, not a reason to refuse the video edit).
     */
    fun split(
        project: TimelineProject,
        clipId: String,
        frame: Double,
        rightId: String,
        audioRightId: String? = null,
    ): TimelineProject? {
        val clip = project.clip(clipId) ?: return null
        val t = clip.timelineRange
        if (frame <= t.start || frame >= t.end) return null
        val raw = splitClip(clip, frame, rightId)
        // WP 3.2: a still's halves both keep the meaningless source offset at 0.
        val splitPair = SplitResult(StillClips.normalized(raw.left), StillClips.normalized(raw.right))
        var clips = ArrayList<TimelineClip>(project.clips.size + 1)
        // Replace the original with left, insert right after it.
        for (c in project.clips) {
            if (c.id == clipId) {
                clips.add(splitPair.left)
                clips.add(splitPair.right)
            } else {
                clips.add(c)
            }
        }
        // Linked audio splits at the same edit point (TL-05).
        clip.linkedAudioId?.let { audioId ->
            val audio = clips.firstOrNull { it.id == audioId }
            if (audio != null) {
                val audioFrame = frame - clip.timelineRange.start + audio.timelineRange.start
                if (audioFrame > audio.timelineRange.start && audioFrame < audio.timelineRange.end) {
                    val audioPair = splitClip(audio, audioFrame, audioRightId ?: TimelineIds.newId())
                    val idx = clips.indexOfFirst { it.id == audioId }
                    clips[idx] = audioPair.left
                    clips.add(idx + 1, audioPair.right)
                    // Re-link: each video piece to its audio piece.
                    // WP 4.3: the right pieces are a NEW pair (new linkId); the left keeps its own.
                    val rightLink = pairLinkId(splitPair.right.id)
                    clips = clips.map { c ->
                        when (c.id) {
                            splitPair.left.id -> c.copy(linkedAudioId = audioPair.left.id)
                            splitPair.right.id -> c.copy(linkedAudioId = audioPair.right.id, linkId = rightLink)
                            audioPair.right.id -> c.copy(linkId = rightLink)
                            else -> c
                        }
                    }.let { ArrayList(it) }
                }
            }
        }
        // WP 2.1 (d): the transition at the old clip's out point now belongs to the right piece.
        val transitions = if (project.transitions.none { it.leftClipId == clipId }) project.transitions
        else project.transitions.map { if (it.leftClipId == clipId) it.copy(leftClipId = splitPair.right.id) else it }
        val result = project.copy(clips = clips, transitions = transitions)
        return if (clip.timeMap != null) RetimeOps.transitionHook(result, listOf(clipId, splitPair.right.id)) else result
    }

    /**
     * The result of a split: the two pieces. [rejoinedRange] is the
     * union range the pieces recombine into — equals the original clip's
     * source range exactly (the TL-05 rejoin rule).
     */
    data class SplitResult(val left: TimelineClip, val right: TimelineClip) {
        val rejoinedRange: FrameRange
            get() = FrameRange(left.sourceRange.start, right.sourceRange.end)
    }

    private fun splitClip(clip: TimelineClip, frame: Double, rightId: String): SplitResult {
        val s = clip.sourceRange
        val t = clip.timelineRange
        // Offset of the split inside the clip — identical in both grids
        // (the timebase contract), so one offset splits both ranges.
        val offset = frame - t.start
        // WP 4.2: a RETIMED clip splits its segment list at the offset (left =
        // prefix, right = suffix) and its source at s(offset), reverse-aware.
        val retimed = RetimeOps.mapOf(clip)?.let { RetimeOps.split(clip, it, offset) }
        val left = clip.copy(
            sourceRange = retimed?.leftSource ?: FrameRange(s.start, s.start + offset),
            timelineRange = FrameRange(t.start, frame),
            timeMap = if (retimed != null) retimed.leftMap else clip.timeMap,
        )
        val right = TimelineClip(
            id = rightId,
            trackId = clip.trackId,
            sourceId = clip.sourceId,
            sourceRange = retimed?.rightSource ?: FrameRange(s.start + offset, s.end),
            timelineRange = FrameRange(frame, t.end),
            colorDefinition = clip.colorDefinition,
            text = clip.text,
            linkedAudioId = clip.linkedAudioId,
            // Schema v2 (WP 1.2): the clip's kind, grade/transform placeholders
            // and unknown fields are properties of the clip's LOOK, so both
            // halves carry them. linkId is deliberately NOT copied: a link id
            // names one A/V pair, and the right half is a new pair.
            kind = clip.kind,
            grade = clip.grade,
            transform = clip.transform,
            // An unreadable map (plays 1x) is carried verbatim to both halves.
            timeMap = if (retimed != null) retimed.rightMap else clip.timeMap,
            extras = clip.extras,
        )
        return SplitResult(left, right)
    }

    // ---------------------------------------------------------------
    // TL-07: snap — clip edges, playhead, defined edit points
    // ---------------------------------------------------------------

    /**
     * Snaps [value] to the nearest snap point among the candidates
     * (TL-07): clip edges (every clip's timelineRange start and end),
     * the playhead, and other DEFINED edit points (markers — any
     * frame-line value the caller considers an edit point; the model
     * takes them as an argument so it stays UI-agnostic).
     *
     * Pure: returns the snapped value, or [value] unchanged when nothing
     * is within [threshold] frames. No hidden global snap config — the
     * caller passes the candidates and the threshold.
     */
    fun snap(value: Double, candidates: List<Double>, threshold: Double): Double {
        var best = value
        var bestDist = threshold
        for (c in candidates) {
            val d = kotlin.math.abs(c - value)
            if (d < bestDist || (d == bestDist && c < best)) {
                best = c
                bestDist = d
            }
        }
        return best
    }

    /**
     * All snap candidates of a project (TL-07): every clip edge, plus
     * [extra] (the playhead and markers the caller defines). Sorted.
     */
    fun snapCandidates(project: TimelineProject, extra: List<Double> = emptyList()): List<Double> {
        val pts = ArrayList<Double>(project.clips.size * 2 + extra.size)
        for (c in project.clips) {
            pts.add(c.timelineRange.start)
            pts.add(c.timelineRange.end)
        }
        pts.addAll(extra)
        return pts.sorted()
    }

    // ---------------------------------------------------------------
    // TL-P1: project fps change (re-sampling the frame grid)
    // ---------------------------------------------------------------

    /**
     * Changes the project fps to [newFps] WITHOUT changing any real-time
     * duration. Every range in the model is a frame number on the project
     * grid (the TIMEBASE CONTRACT), so a bare `output.copy(fps = ...)`
     * would silently stretch or squash the whole movie (30 -> 24 with the
     * same frame numbers = 25% longer). This re-samples instead:
     * frame' = round(frame * newFps / oldFps) for every clip's timeline
     * and source range, [TimelineProject.projectEnd] and
     * [TimelineProject.backgroundDuration].
     *
     * Rules (locked by TimelineRetimeTest):
     *  - Edges round INDEPENDENTLY on the timeline, so clips that shared an
     *    edge keep sharing it (no gap, no overlap appears from rounding).
     *  - The source range keeps its rounded START and takes the timeline
     *    range's new DURATION — the model's equal-duration invariant (and
     *    the TL-04 one-timebase trim rule) hold by construction.
     *  - A clip never collapses: a non-empty clip stays at least 1 frame
     *    (it may then overlap its neighbour by that frame — shorter-than-
     *    a-frame content is not representable on the new grid). An
     *    originally empty clip stays empty.
     *  - Subtitle cues are microseconds and track/clip ids and links are
     *    not grid values: all untouched.
     *  - Resolved length in seconds is preserved to within one new frame
     *    per edge; going back and forth is within one frame, not exact
     *    (rounding is lossy) — the undo transaction therefore restores
     *    a SNAPSHOT, never retimes back ([TimelineEdit.Retime]).
     *
     * Same fps returns the SAME instance (a no-op).
     */
    fun retime(project: TimelineProject, newFps: Int): TimelineProject {
        require(newFps > 0) { "project fps $newFps is not a usable timebase" }
        return retime(project, FrameRate(newFps))
    }

    /**
     * WP 3.0: [retime] to an EXACT rate (29.97 = 30000/1001 included). The
     * scale is the ratio of the real rates, so every clip keeps its position
     * and length in SECONDS, each edge rounded to the new grid (the rules
     * above, unchanged). Whole -> whole runs the very same Double scale as the
     * Int overload. The same exact rate is a no-op (the same instance); a
     * nominal-equal but different rate (30 <-> 29.97) DOES re-sample.
     */
    fun retime(project: TimelineProject, newRate: FrameRate): TimelineProject {
        require(project.output.fps > 0) { "project fps ${project.output.fps} is not a usable timebase" }
        val oldRate = project.output.rate
        if (newRate == oldRate) return project
        val scale = newRate.num.toDouble() * oldRate.den / (newRate.den.toDouble() * oldRate.num)
        fun grid(frame: Double): Double = kotlin.math.floor(frame * scale + 0.5)
        val clips = project.clips.map { clip ->
            val t = clip.timelineRange
            val start = grid(t.start)
            var end = grid(t.end)
            if (t.duration > 0.0 && end <= start) end = start + 1.0
            if (t.duration <= 0.0) end = start
            // WP 3.2: a still's source offset stays 0 (it has no source timeline).
            val srcStart = if (StillClips.isStill(clip)) 0.0 else grid(clip.sourceRange.start)
            // WP 4.2: a retimed clip's map stretches with its new duration (speeds
            // are grid-free ratios); the consumed source follows from the map.
            val tm = if (StillClips.isStill(clip) || t.duration <= 0.0) null else RetimeOps.mapOf(clip)
            if (tm != null) {
                val scaled = RetimeOps.scaled(tm, (end - start) / t.duration)
                val consumed = TimeMapMath.Table(scaled).s(end - start)
                return@map clip.copy(
                    timelineRange = FrameRange(start, end),
                    sourceRange = FrameRange(srcStart, srcStart + consumed),
                    timeMap = ClipTimeMapWire.encode(scaled, clip.timeMap),
                )
            }
            clip.copy(
                timelineRange = FrameRange(start, end),
                sourceRange = FrameRange(srcStart, srcStart + (end - start)),
            )
        }
        return project.copy(
            output = project.output.withRate(newRate),
            clips = clips,
            projectEnd = project.projectEnd?.let(::grid),
            backgroundDuration = project.backgroundDuration?.let(::grid),
        )
    }

    // ---------------------------------------------------------------
    // TL-17: timeline length resolution
    // ---------------------------------------------------------------

    /**
     * Resolves the timeline's length (TL-17): max of the last AUDIBLE
     * audio end, the last video end, the last TITLE end, and the open
     * project end. "Son duyulabilir ses, video, title ve açık proje
     * bitişi" — every content class contributes its own last end, and
     * the longest wins.
     *
     * The video-early-end rule: when the last video ends before the
     * resolved length, the project's BACKGROUND definition runs to that
     * length ("video erken biterse projenin arka plan tanımı ... kullanılır").
     * When NO background is defined, the audio (or title) duration is
     * used as-is — the timeline simply ends where the audio ends.
     *
     * Returns 0 for an empty project with no project end and no
     * background (nothing to show, length zero).
     */
    fun resolveLength(project: TimelineProject): Double {
        val lastVideoEnd = project.clips
            .filter { project.track(it.trackId)?.kind == TrackKind.VIDEO }
            .maxOfOrNull { it.timelineRange.end } ?: 0.0
        val lastAudioEnd = project.clips
            .filter { project.track(it.trackId)?.kind == TrackKind.AUDIO }
            .maxOfOrNull { it.timelineRange.end } ?: 0.0
        val lastTextEnd = project.clips
            .filter { project.track(it.trackId)?.kind == TrackKind.TEXT }
            .maxOfOrNull { it.timelineRange.end } ?: 0.0
        val contentEnd = maxOf(lastVideoEnd, lastAudioEnd, lastTextEnd)
        val projectEnd = project.projectEnd ?: 0.0
        val length = maxOf(contentEnd, projectEnd)
        // Video-early-end: with a background DEFINED, the background
        // duration is the floor for the video realm — the resolved
        // length covers the background definition's duration when the
        // video content ends earlier. Without one, audio/title rules.
        val bg = project.backgroundDuration
        return if (bg != null && bg > length) bg else length
    }
}
