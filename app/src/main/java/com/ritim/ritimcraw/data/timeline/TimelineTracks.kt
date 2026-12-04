package com.ritim.ritimcraw.data.timeline

/**
 * WP 3.1 track rules (docs/TRACKS.md) — pure, no Android.
 *
 *  - LIMITS: at most [MAX_AUDIO_TRACKS] audio tracks, [MAX_VIDEO_TRACKS] video tracks
 *    (WP 3.2, plan Q12: the layered compositor stacks them, index ascending = bottom to
 *    top), [MAX_TEXT_TRACKS] text track (captions live on clips; the text track has no
 *    lane). A project already above a limit (hand edited) is shown as is; only adding is
 *    refused.
 *  - VIDEO ROWS (WP 3.2): shown TOP = highest layer, so V1 (the primary track, lowest
 *    index) sits right above the audio section and "the track above" is the row above.
 *  - DEFAULT AUDIO: a project is CREATED with [DEFAULT_AUDIO_TRACKS] real audio tracks
 *    ([withDefaultAudioTracks]). Older/migrated projects are NOT rewritten on open: the
 *    header column shows VIRTUAL audio rows up to the default ([rows]); a virtual row
 *    writes nothing until a header action (flag, rename, lock, "add") turns it into a real
 *    track ([materialize]) — the same undo step as that action.
 *  - LOCK: an edit that would add, move, trim, split or delete a clip on a locked track
 *    is refused ([lockedTrackFor]); clip properties (grade, captions, color definition)
 *    stay editable. A locked track cannot be deleted.
 */
object TimelineTracks {

    const val MAX_AUDIO_TRACKS = 8
    const val MAX_VIDEO_TRACKS = 4
    const val MAX_TEXT_TRACKS = 1
    const val DEFAULT_AUDIO_TRACKS = 3

    /** Longest stored track name (longer input is cut). */
    const val MAX_NAME_LENGTH = 32

    fun limitOf(kind: TrackKind): Int = when (kind) {
        TrackKind.VIDEO -> MAX_VIDEO_TRACKS
        TrackKind.AUDIO -> MAX_AUDIO_TRACKS
        TrackKind.TEXT -> MAX_TEXT_TRACKS
    }

    fun ofKind(project: TimelineProject, kind: TrackKind): List<TimelineTrack> =
        project.tracks.filter { it.kind == kind }.sortedBy { it.index }

    fun canAdd(project: TimelineProject, kind: TrackKind): Boolean =
        project.tracks.count { it.kind == kind } < limitOf(kind)

    /** A new track of [kind] stacked after every existing one (caller-minted [id]). */
    fun newTrack(project: TimelineProject, kind: TrackKind, id: String): TimelineTrack =
        TimelineTrack(id = id, kind = kind, index = (project.tracks.maxOfOrNull { it.index } ?: -1) + 1)

    /** [project] with real audio tracks added up to [DEFAULT_AUDIO_TRACKS] (project creation only). */
    fun withDefaultAudioTracks(project: TimelineProject, newId: () -> String): TimelineProject {
        var p = project
        while (p.tracks.count { it.kind == TrackKind.AUDIO } < DEFAULT_AUDIO_TRACKS) {
            p = p.copy(tracks = p.tracks + newTrack(p, TrackKind.AUDIO, newId()))
        }
        return p
    }

    /** The cleaned name: trimmed, cut to [MAX_NAME_LENGTH]; blank = null (the generated label). */
    fun normalizeName(name: String?): String? =
        name?.trim()?.take(MAX_NAME_LENGTH)?.takeIf { it.isNotEmpty() }

    // ------------------------------------------------------------------ rows

    /** One header/lane row: a real track, or a virtual (not yet written) audio row. */
    sealed interface Row {
        val kind: TrackKind

        /** 1-based position among the rows of its kind (V1, A1, A2 …). */
        val ordinal: Int

        data class Real(val track: TimelineTrack, override val ordinal: Int) : Row {
            override val kind: TrackKind get() = track.kind
        }

        data class Virtual(override val ordinal: Int) : Row {
            override val kind: TrackKind get() = TrackKind.AUDIO
        }
    }

    /**
     * The video rows (top, fixed) of [project], in DISPLAY order: the highest layer first,
     * V1 last (WP 3.2). Ordinals stay bottom-up (V1 = lowest index).
     */
    fun videoRows(project: TimelineProject): List<Row> =
        ofKind(project, TrackKind.VIDEO).mapIndexed { i, t -> Row.Real(t, i + 1) }.asReversed()

    /** V1: the lowest-index video track (the default target of adds), or null. */
    fun primaryVideo(project: TimelineProject): TimelineTrack? = ofKind(project, TrackKind.VIDEO).firstOrNull()

    /** The video track stacked right above [trackId] (next higher index), or null. */
    fun videoTrackAbove(project: TimelineProject, trackId: String): TimelineTrack? {
        val video = ofKind(project, TrackKind.VIDEO)
        val i = video.indexOfFirst { it.id == trackId }
        return if (i < 0) null else video.getOrNull(i + 1)
    }

    /**
     * WP 3.2 drag between video tracks: the track a MOVE drag of [clipId] drops it on when
     * the finger is over [rowTrack] (null = no real row there). Only a video clip moves,
     * only onto ANOTHER, unlocked VIDEO track; anything else keeps the clip's own track
     * (returned as is), so a drag over the audio rows never changes the track.
     */
    fun dropTrack(project: TimelineProject, clipId: String, rowTrack: TimelineTrack?): String? {
        val clip = project.clip(clipId) ?: return null
        val own = project.track(clip.trackId) ?: return clip.trackId
        if (own.kind != TrackKind.VIDEO || rowTrack == null) return own.id
        if (rowTrack.kind != TrackKind.VIDEO || rowTrack.locked) return own.id
        return rowTrack.id
    }

    /**
     * WP 3.2 layer budget chip: how many rendered video layers hold a decoded clip at
     * timeline frame [frame] (stills are not decoder sessions and do not count).
     */
    fun activeVideoLayers(project: TimelineProject, frame: Double): Int {
        val rendered = TimelineRenderPlan.renderedVideoTracks(project).map { it.id }.toSet()
        return project.clips
            .filter {
                it.trackId in rendered && it.sourceId != null && !StillClips.isStill(it) &&
                    frame >= it.timelineRange.start && frame < it.timelineRange.end
            }
            .map { it.trackId }
            .toSet()
            .size
    }

    /** The audio rows (the scrolling section): real tracks, then virtual rows up to the default. */
    fun audioRows(project: TimelineProject): List<Row> {
        val real = ofKind(project, TrackKind.AUDIO).mapIndexed { i, t -> Row.Real(t, i + 1) }
        val virtual = (real.size + 1..DEFAULT_AUDIO_TRACKS).map { Row.Virtual(it) }
        return real + virtual
    }

    /**
     * WP 5.4: the TEXT (title) rows, shown ABOVE the video rows (titles composite over
     * every video layer). Empty until a title is added (no project has a TEXT track
     * before that), so a project without titles keeps its rows exactly.
     */
    fun textRows(project: TimelineProject): List<Row> =
        ofKind(project, TrackKind.TEXT).mapIndexed { i, t -> Row.Real(t, i + 1) }

    /** The fixed (non-scrolling) rows: the title rows, then the video rows. */
    fun topRows(project: TimelineProject): List<Row> = textRows(project) + videoRows(project)

    /** Every row top to bottom: titles, video (highest layer first), then audio. */
    fun rows(project: TimelineProject): List<Row> = topRows(project) + audioRows(project)

    /** "V1" / "A2" — the short generated label (the UI shows [TimelineTrack.name] when set). */
    fun shortLabel(row: Row): String = when (row.kind) {
        TrackKind.VIDEO -> "V${row.ordinal}"
        TrackKind.AUDIO -> "A${row.ordinal}"
        TrackKind.TEXT -> "T${row.ordinal}"
    }

    /**
     * The edits that make virtual audio row [ordinal] real: real audio tracks are added
     * until there are [ordinal] of them. Returns the edits and the id of the track that
     * now stands at that row. Empty edits when the row is already real.
     */
    fun materialize(project: TimelineProject, ordinal: Int, newId: () -> String): Pair<List<TimelineEdit>, String?> {
        val audio = ofKind(project, TrackKind.AUDIO)
        if (ordinal <= audio.size) return emptyList<TimelineEdit>() to audio.getOrNull(ordinal - 1)?.id
        val edits = ArrayList<TimelineEdit>()
        var p = project
        var lastId: String? = null
        while (p.tracks.count { it.kind == TrackKind.AUDIO } < ordinal && canAdd(p, TrackKind.AUDIO)) {
            val t = newTrack(p, TrackKind.AUDIO, newId())
            val e = TimelineEdit.AddTrack(t)
            p = e.apply(p)
            edits.add(e)
            lastId = t.id
        }
        return edits to lastId
    }

    // ------------------------------------------------------------------ lock

    /**
     * The locked track [edit] would change a clip on, or null when the edit is allowed.
     * Covers add / pair add / still add / remove / move (both tracks) / duplicate / trim /
     * split (and their linked audio halves) and every edit inside a [TimelineEdit.Batch].
     */
    fun lockedTrackFor(project: TimelineProject, edit: TimelineEdit): TimelineTrack? {
        fun locked(trackId: String?): TimelineTrack? = trackId?.let { project.track(it) }?.takeIf { it.locked }
        fun clipTrack(id: String?): TimelineTrack? = id?.let { project.clip(it) }?.trackId?.let { locked(it) }
        // WP 4.3: either half of a linked pair reaches the other (both directions).
        fun withLink(id: String): TimelineTrack? =
            clipTrack(id) ?: clipTrack(TimelineOps.linkedPartner(project, id)?.id)
        return when (edit) {
            is TimelineEdit.AddClip -> locked(edit.clip.trackId)
            is TimelineEdit.AddClipPair -> locked(edit.video.trackId) ?: locked(edit.audio.trackId)
            is TimelineEdit.AddStill -> locked(edit.clip.trackId)
            is TimelineEdit.RemoveClip -> clipTrack(edit.clipId)
            is TimelineEdit.RemoveClipPair -> clipTrack(edit.videoId) ?: clipTrack(edit.audioId)
            is TimelineEdit.MoveClip -> withLink(edit.clipId) ?: locked(edit.newTrackId)
            is TimelineEdit.DuplicateClip ->
                if (edit.partnerNewId != null) withLink(edit.clipId) else clipTrack(edit.clipId)
            is TimelineEdit.DetachAudio -> withLink(edit.clipId)
            is TimelineEdit.ReplaceAudioSource -> withLink(edit.clipId)
            is TimelineEdit.TrimClip -> withLink(edit.clipId)
            is TimelineEdit.SplitClip -> withLink(edit.clipId)
            is TimelineEdit.SetClipTimeMap -> withLink(edit.clipId)
            is TimelineEdit.FreezeFrameAt -> withLink(edit.clipId)
            is TimelineEdit.DeleteTrack -> locked(edit.trackId)
            is TimelineEdit.SetClipTransform -> clipTrack(edit.clipId)
            // WP 2.1: a transition belongs to its track.
            is TimelineEdit.AddTransition -> locked(edit.transition.trackId)
            is TimelineEdit.UpdateTransition -> locked(edit.transition.trackId)
                ?: locked(project.transition(edit.transition.id)?.trackId)
            is TimelineEdit.RemoveTransition -> locked(project.transition(edit.transitionId)?.trackId)
            is TimelineEdit.ApplyTransitionToAllCuts -> locked(edit.trackId)
            is TimelineEdit.Batch -> {
                var p = project
                for (e in edit.edits) {
                    lockedTrackFor(p, e)?.let { return it }
                    p = e.apply(p)
                }
                null
            }
            else -> null
        }
    }

    // ------------------------------------------------------------------ scroll

    /**
     * The audio section's "first–last / total" indicator (1-based, inclusive) for a
     * vertical scroll of [scrollPx] over rows of [stridePx] (lane + spacing) in a
     * viewport of [viewportPx]. A row counts as visible when at least half of it shows.
     */
    data class Window(val first: Int, val last: Int, val total: Int) {
        val scrollable: Boolean get() = first > 1 || last < total
    }

    fun visibleWindow(total: Int, scrollPx: Float, stridePx: Float, viewportPx: Float): Window {
        if (total <= 0 || stridePx <= 0f || viewportPx <= 0f) return Window(0, 0, total.coerceAtLeast(0))
        val first = (kotlin.math.floor((scrollPx + stridePx / 2f) / stridePx).toInt() + 1).coerceIn(1, total)
        val last = kotlin.math.floor((scrollPx + viewportPx + stridePx / 2f) / stridePx).toInt().coerceIn(first, total)
        return Window(first, last, total)
    }

    /**
     * The row under a y inside the lane area (below the ruler): video rows are fixed at
     * the top, audio rows scroll by [audioScrollPx] inside a viewport of [audioViewportPx].
     * Returns the index into [rows] (display) order, or -1 for no row.
     */
    fun rowIndexAt(
        y: Float,
        videoCount: Int,
        audioCount: Int,
        stridePx: Float,
        audioScrollPx: Float,
        audioViewportPx: Float,
    ): Int {
        if (y < 0f || stridePx <= 0f) return -1
        val videoPx = videoCount * stridePx
        if (y < videoPx) return (y / stridePx).toInt().coerceIn(0, videoCount - 1)
        val inAudio = y - videoPx
        if (inAudio >= audioViewportPx) return -1
        val i = ((inAudio + audioScrollPx) / stridePx).toInt()
        return if (i in 0 until audioCount) videoCount + i else -1
    }
}
