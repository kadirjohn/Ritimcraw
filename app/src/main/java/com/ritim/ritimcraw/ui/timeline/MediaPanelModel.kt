package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceImportGate
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.SourceKindRules
import com.ritim.ritimcraw.data.VideoTree
import com.ritim.ritimcraw.data.project2.MediaState
import com.ritim.ritimcraw.data.timeline.ClipKind
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.StillClips
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineEdit
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineTracks
import com.ritim.ritimcraw.data.timeline.TrackKind
import com.ritim.ritimcraw.ui.components.RitimSheetLayout
import com.ritim.ritimcraw.ui.components.RitimSheetSize
import kotlin.math.floor

/*
 * WP 2.3 · the media panel's PURE half (docs/MEDIA_PANEL.md). Everything the
 * panel DECIDES lives here as plain Kotlin, host-tested without Compose:
 *
 *  - [MediaPanelType]      — the three kinds the "+" offers and their filters;
 *  - [MediaPanelModel]     — the list (type filter, search, newest first, the
 *                            "In project" and offline badges);
 *  - [MediaPanelSelection] — the ordered multi-selection;
 *  - [MediaPanelMemory]    — the long-press quick path's "last used type";
 *  - [MediaPanelPlanner]   — WHERE the picked sources land (track + frame) and
 *                            the ONE recorded edit that puts them there;
 *  - [MediaPanelStage]     — the saveable open/close state of the two sheets;
 *  - [MediaPanelLayout]    — the list's fixed height inside the Tall sheet.
 *
 * The Compose layer (MediaPanelSheet.kt) only reads these answers and draws.
 */

/** The three media kinds the timeline's "+" offers (the owner's Video / Audio / Image). */
enum class MediaPanelType {
    VIDEO,
    AUDIO,
    IMAGE,
    ;

    /**
     * Pure: is a source of [kind] listed under this type? The SAME rule as
     * the Library's own Video / Audio / Image filter (LibraryFilter.matches):
     * Video = MCRAW + ENCODED. UNKNOWN (a newer build's kind) is never listed.
     */
    fun matches(kind: SourceKind): Boolean = when (this) {
        VIDEO -> SourceKindRules.isVideo(kind)
        AUDIO -> kind == SourceKind.AUDIO
        IMAGE -> kind == SourceKind.IMAGE
    }

    /**
     * Pure: may this type's sources be placed on the timeline in this build?
     * Rides [SourceKindRules.canAddToTimeline] — WP 3.2 flips IMAGE through
     * its ONE switch ([SourceKindRules.IMAGE_CLIPS_ENABLED]), nothing here.
     */
    val addable: Boolean
        get() = SourceKindRules.canAddToTimeline(
            when (this) {
                VIDEO -> SourceKind.MCRAW
                AUDIO -> SourceKind.AUDIO
                IMAGE -> SourceKind.IMAGE
            },
        )

    /**
     * Pure: does the Folder tab's browser list a document of this name? The
     * existing folder flow's own video rule for VIDEO; the WP 2.2 import
     * gate's name claims (the WP 4.7 audio matrix / the still-image list)
     * for AUDIO / IMAGE. Content still wins at import: the gate sniffs the
     * bytes and the repository classifies them (docs/SOURCE_KINDS.md §2).
     */
    internal fun acceptsName(name: String): Boolean = when (this) {
        VIDEO -> VideoTree.isSupportedVideoName(name)
        AUDIO -> SourceImportGate.nameClaimsAudio(name)
        IMAGE -> SourceImportGate.nameClaimsImage(name)
    }

    /** The import kind a folder document of this type starts with (the bytes may still correct it). */
    fun importKind(name: String): SourceKind = when (this) {
        VIDEO -> VideoTree.kindFor(name)
        AUDIO -> SourceKind.AUDIO
        IMAGE -> SourceKind.IMAGE
    }
}

/** The panel's two tabs. */
enum class MediaPanelTab { LIBRARY, FOLDER }

/**
 * Why a listed source cannot be added (the owner's "çevrimdışı"): the
 * project-level MediaCheck verdict (WP 1.4) when the open project uses it,
 * else the Library's own access state. TEMPORARILY_UNAVAILABLE and
 * CHECKING are NOT offline (a slow SSD is not a missing file — MediaCheck's
 * own rule), so those rows stay addable.
 */
enum class MediaOffline {
    NOT_FOUND,
    ACCESS_REQUIRED,
    DIFFERENT_FILE,
    ;

    companion object {
        /** The MediaCheck states the panel treats as offline; null = not offline. */
        internal fun of(state: MediaState): MediaOffline? = when (state) {
            MediaState.NOT_FOUND -> NOT_FOUND
            MediaState.ACCESS_REQUIRED -> ACCESS_REQUIRED
            MediaState.DIFFERENT_FILE -> DIFFERENT_FILE
            MediaState.CHECKING, MediaState.READY, MediaState.TEMPORARILY_UNAVAILABLE -> null
        }
    }
}

/** One row of the panel's list. */
data class MediaPanelItem(
    val source: MediaSource,
    /** The open project already uses this source ("In project"); never blocks a re-add. */
    val inProject: Boolean,
    /** Non-null = offline: the row shows the reason and cannot be selected. */
    val offline: MediaOffline?,
    /** The type may be added at all in this build (false for IMAGE until WP 3.2). */
    val typeAddable: Boolean,
) {
    val id: String get() = source.id

    /** May the user check this row? Online AND of an addable type. */
    val selectable: Boolean get() = offline == null && typeAddable
}

object MediaPanelModel {

    /**
     * The list for [type]: only sources of that type (UNKNOWN never), the
     * [query] applied (see [matchesQuery]), NEWEST FIRST — the catalog is
     * kept in import order (LibrarySort's default), so newest = reversed.
     * [used] are the source ids the open project's clips reference;
     * [projectOffline] the project MediaCheck verdicts by source id.
     */
    fun items(
        sources: List<MediaSource>,
        type: MediaPanelType,
        query: String,
        used: Set<String>,
        projectOffline: Map<String, MediaOffline>,
    ): List<MediaPanelItem> {
        val addable = type.addable
        return sources.asReversed()
            .filter { type.matches(it.kind) && matchesQuery(it, query) }
            .map { s ->
                MediaPanelItem(
                    source = s,
                    inProject = s.id in used,
                    offline = offlineOf(s, projectOffline[s.id]),
                    typeAddable = addable,
                )
            }
    }

    /**
     * The search rule: blank = everything; otherwise the trimmed query is a
     * case-insensitive substring of the name the row shows
     * ([MediaSource.displayOrId]) or of the file's original name.
     */
    fun matchesQuery(source: MediaSource, query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return true
        return source.displayOrId.contains(q, ignoreCase = true) ||
            (source.originalName.isNotEmpty() && source.originalName.contains(q, ignoreCase = true))
    }

    /**
     * The offline reason: the project's MediaCheck verdict wins (it is the
     * open project's fresher, per-file answer); without one, the Library's
     * access state (LOST = the grant dropped, GONE = the document is gone).
     */
    fun offlineOf(source: MediaSource, project: MediaOffline?): MediaOffline? =
        project ?: when (source.access) {
            Access.OK -> null
            Access.LOST -> MediaOffline.ACCESS_REQUIRED
            Access.GONE -> MediaOffline.NOT_FOUND
        }

    /** The source ids the project's clips use (the "In project" badge). */
    fun usedSourceIds(project: TimelineProject): Set<String> =
        project.clips.mapNotNullTo(HashSet()) { it.sourceId }

    /**
     * The Library ids a folder import landed on: every source whose uri (or
     * document id) is one of [documentUris] — the folder flow's own
     * [VideoTree.sourcesFor] match, so a bulk import (which reports counts,
     * not ids) is resolved the same way the browser dims imported cells.
     */
    fun importedSourceIds(documentUris: Collection<String>, sources: List<MediaSource>): List<String> {
        val out = LinkedHashSet<String>()
        for (uri in documentUris) {
            for (s in VideoTree.sourcesFor(uri, sources)) out.add(s.id)
        }
        return out.toList()
    }

    /**
     * The remembered folder's short label: the last segment of the tree's
     * document id ("primary:DCIM/MotionCam" → "MotionCam"; a volume root
     * "primary:" → "primary"). Null for a blank uri.
     */
    fun folderLabel(treeUri: String?): String? {
        if (treeUri.isNullOrBlank()) return null
        val id = VideoTree.documentIdOf(treeUri) ?: return null
        val tail = id.trimEnd('/').substringAfterLast('/')
        val label = if (':' in tail) {
            tail.substringAfter(':').ifEmpty { tail.substringBefore(':') }
        } else {
            tail
        }
        return label.ifEmpty { null }
    }
}

/**
 * The panel's multi-selection: source ids in the order they were CHECKED —
 * the order "Add (N)" places them in (the first checked lands first).
 * Immutable; every operation returns the next selection.
 */
data class MediaPanelSelection(val ids: List<String> = emptyList()) {

    val size: Int get() = ids.size

    operator fun contains(id: String): Boolean = id in ids

    /** Checks / unchecks [item]; an unselectable row can only be unchecked. */
    fun toggle(item: MediaPanelItem): MediaPanelSelection = when {
        item.id in ids -> MediaPanelSelection(ids - item.id)
        item.selectable -> MediaPanelSelection(ids + item.id)
        else -> this
    }

    /** Single-pick mode (WP 2.4): [item] becomes the whole selection; an unselectable row changes nothing. */
    fun only(item: MediaPanelItem): MediaPanelSelection =
        if (item.selectable) MediaPanelSelection(listOf(item.id)) else this

    /**
     * Drops every id that is no longer selectable — deleted from the
     * Library, gone offline, or of another type. [selectable] is computed
     * WITHOUT the search query: searching never unchecks a row.
     */
    fun prune(selectable: Set<String>): MediaPanelSelection {
        val kept = ids.filter { it in selectable }
        return if (kept.size == ids.size) this else MediaPanelSelection(kept)
    }

    /** Folder imports join the selection (in import order), only the selectable ones, never twice. */
    fun adopt(imported: List<String>, selectable: Set<String>): MediaPanelSelection {
        val add = imported.filter { it in selectable && it !in ids }.distinct()
        return if (add.isEmpty()) this else MediaPanelSelection(ids + add)
    }
}

/**
 * The long-press quick path's memory: the type of the LAST successful add
 * ("son kullanılan tür"). Updated only when an add really happened — a type
 * merely opened (an Image list browsed while image clips are off) never
 * becomes the shortcut. Before any add the shortcut is VIDEO.
 *
 * Lifetime: the app process ([session]) — it survives closing and reopening
 * the timeline; a process restart falls back to VIDEO (not persisted; the
 * doc names the seam if the owner wants it on disk).
 */
class MediaPanelMemory {
    var last: MediaPanelType? = null
        private set

    /** The type the long press opens. */
    fun quickType(): MediaPanelType = last ?: MediaPanelType.VIDEO

    /** Records a successful add of [type]. */
    fun added(type: MediaPanelType) {
        last = type
    }

    companion object {
        /** The process-wide instance the timeline screen uses. */
        val session = MediaPanelMemory()
    }
}

/**
 * Which sheet is open, as a saveable string: null = none, [PICKER] = the
 * Compact type picker, otherwise the [MediaPanelType] name of the Tall panel.
 */
object MediaPanelStage {
    const val PICKER = "PICKER"

    fun panel(type: MediaPanelType): String = type.name

    /** The panel type of a stage, or null (closed / the picker / a foreign value). */
    fun typeOf(stage: String?): MediaPanelType? =
        MediaPanelType.entries.firstOrNull { it.name == stage }
}

/**
 * WP 7.5: a DNG sequence's paired WAV (an AUDIO source) and its sync —
 * placed as the video clip's LINKED audio half at the timecode offset.
 */
data class PairedAudio(val source: MediaSource, val sync: com.ritim.ritimcraw.engine.DngWavSync)

/** WP 7.5: reads a DNG sequence's paired WAV from its sidecar (sources/<id>/dngseq.meta). */
object DngAudioPairs {
    fun of(filesDir: java.io.File, source: MediaSource, sources: List<MediaSource>): PairedAudio? {
        if (source.kind != SourceKind.DNG_SEQUENCE) return null
        val meta = com.ritim.ritimcraw.data.DngSequenceMeta.read(
            com.ritim.ritimcraw.data.DngSequenceMeta.fileFor(filesDir, source.id),
        )
        if (!meta.hasWav) return null
        val wav = sources.firstOrNull { it.id == meta.wavSourceId && it.kind == SourceKind.AUDIO } ?: return null
        return PairedAudio(wav, com.ritim.ritimcraw.engine.DngWavSync(meta.wavOffsetSeconds, meta.wavFromBwf))
    }
}

/** The result of a planned add: ONE recorded edit, and the clip to select after it. */
data class MediaAddPlan(
    val edit: TimelineEdit,
    /** The clips that land, in placement order (the pair's audio halves excluded). */
    val placed: List<TimelineClip>,
    /** The clip the screen selects afterwards (the last one placed). */
    val selectClipId: String,
)

/**
 * WHERE picked sources land (docs/MEDIA_PANEL.md §4). Pure: ids come from
 * [newId], the audio-pair gate from [hasAudioPair] (the screen's honest
 * metadata gate, AUD-06), the project fps from the project itself.
 *
 * VIDEO — the pre-WP 2.3 add verbatim: each source is APPENDED at the end of
 * the first video track ([TimelineGeometry.appendStart]), duration =
 * [TimelineGeometry.addDuration] (the probed frame count or the documented
 * placeholder), and a source whose metadata says KNOWN-present audio with a
 * real rate enters as the LINKED PAIR (video + same-range audio clip on the
 * first audio track). Several sources go back to back, in selection order.
 *
 * AUDIO — an AUDIO source becomes a standalone [ClipKind.AUDIO] clip on an
 * audio track. Its length is the probed duration on the project grid
 * (floor(durationUs × fps / 1e6), at least one frame; the placeholder while
 * unprobed). Placement: the EARLIEST start at or after the playhead where
 * the clip fits on some existing audio track without overlapping a clip
 * there; a tie goes to the upper track (lowest index). So the playhead wins
 * whenever any audio track is free there; when all are busy, the clip moves
 * right to the first gap that holds it (or the end of the shortest-busy
 * track). No track is ever created. Several sources go back to back: each
 * next one searches from the previous one's end.
 *
 * IMAGE — not placeable before WP 3.2 ([MediaPanelType.addable]); [plan]
 * returns null.
 *
 * Several clips are ONE [TimelineEdit.Batch]: one "Add (N)" = one undo step.
 *
 * GRADE (WP 5.1, docs/CLIP_GRADE_SNAPSHOT.md): with [gradeSnapshotFor] wired,
 * every VIDEO clip copies its source's library grade AT ADD TIME (the audio
 * half of a pair and audio/still clips carry none). Unwired (null), the clip is
 * added without one and the snapshot store freezes it at the next save.
 */
object MediaPanelPlanner {

    fun plan(
        project: TimelineProject,
        type: MediaPanelType,
        picked: List<MediaSource>,
        playhead: Double,
        hasAudioPair: (MediaSource) -> Boolean,
        newId: () -> String,
        gradeSnapshotFor: ((sourceId: String) -> com.ritim.ritimcraw.data.project2.JsonValue?)? = null,
        /** WP 3.0: the source's measured fps (null = unknown: derived from durationUs, else the frame count). */
        sourceFps: (MediaSource) -> Double? = { null },
        /**
         * WP 4.6 "Ses ekle" from an audio track's menu: AUDIO goes to THIS track only
         * (earliest free start at/after the playhead there). Null = any audio track.
         */
        targetTrackId: String? = null,
        /**
         * WP 3.2 "Seçili şeride ekle / Üst şeride ekle": VIDEO and IMAGE go to THIS video
         * track at the playhead (the first free span at/after it). Null = V1, appended.
         */
        videoTrackId: String? = null,
        /** WP 7.5: a DNG sequence's paired WAV (null = none; the metadata pair rule then applies). */
        pairedAudio: (MediaSource) -> PairedAudio? = { null },
    ): MediaAddPlan? {
        if (!type.addable) return null
        val sources = picked.filter { type.matches(it.kind) && it.access == Access.OK }
        if (sources.isEmpty()) return null
        val edits = ArrayList<TimelineEdit>()
        val placed = ArrayList<TimelineClip>()
        var current = project
        when (type) {
            MediaPanelType.VIDEO -> {
                val chosen = videoTrackId?.takeIf { project.track(it)?.kind == TrackKind.VIDEO }
                val trackId = chosen ?: TimelineTracks.primaryVideo(project)?.id ?: return null
                val audioTracks = TimelineTracks.ofKind(project, TrackKind.AUDIO)
                var from = playhead.coerceAtLeast(0.0)
                for (s in sources) {
                    val duration = TimelineGeometry.addDuration(s.frameCount, sourceFps(s), s.durationUs, project.output.rate)
                    val start = if (chosen != null) {
                        firstFit(current, trackId, from, duration)
                    } else {
                        TimelineGeometry.appendStart(current, trackId)
                    }
                    // The audio half: the first audio track free over the span (an
                    // appended clip keeps the old rule: the first audio track).
                    val audioTrackId = if (chosen != null) {
                        (audioTracks.firstOrNull { firstFit(current, it.id, start, duration) == start } ?: audioTracks.firstOrNull())?.id
                    } else {
                        project.tracks.firstOrNull { it.kind == TrackKind.AUDIO }?.id
                    }
                    from = start + duration
                    val clip = TimelineClip(
                        id = newId(),
                        trackId = trackId,
                        sourceId = s.id,
                        sourceRange = FrameRange(0.0, duration),
                        timelineRange = FrameRange(start, start + duration),
                        grade = gradeSnapshotFor?.invoke(s.id),
                    )
                    val paired = if (audioTrackId != null) pairedAudio(s) else null
                    val placement = paired?.sync?.placement(clip.timelineRange, paired.source.durationUs, project.output.rate)
                    val edit = if (audioTrackId != null && paired != null && placement != null) {
                        TimelineEdit.AddClipPair(
                            video = clip,
                            audio = TimelineClip(
                                id = newId(),
                                trackId = audioTrackId,
                                sourceId = paired.source.id,
                                sourceRange = placement.sourceRange,
                                timelineRange = placement.timelineRange,
                                kind = ClipKind.AUDIO,
                            ),
                        )
                    } else if (audioTrackId != null && hasAudioPair(s)) {
                        TimelineEdit.AddClipPair(
                            video = clip,
                            audio = TimelineClip(
                                id = newId(),
                                trackId = audioTrackId,
                                sourceId = s.id,
                                sourceRange = clip.sourceRange,
                                timelineRange = clip.timelineRange,
                            ),
                        )
                    } else {
                        TimelineEdit.AddClip(clip)
                    }
                    current = edit.apply(current)
                    edits.add(edit)
                    placed.add(clip)
                }
            }
            MediaPanelType.AUDIO -> {
                val audioTracks = project.tracks
                    .filter { it.kind == TrackKind.AUDIO && (targetTrackId == null || it.id == targetTrackId) }
                    .sortedBy { it.index }
                if (audioTracks.isEmpty()) return null
                var from = playhead.coerceAtLeast(0.0)
                for (s in sources) {
                    val duration = audioDurationFrames(s.durationUs, project.output.rate)
                    var bestTrack = audioTracks[0].id
                    var bestStart = Double.POSITIVE_INFINITY
                    for (t in audioTracks) {
                        val start = firstFit(current, t.id, from, duration)
                        if (start < bestStart) {
                            bestStart = start
                            bestTrack = t.id
                        }
                    }
                    val clip = TimelineClip(
                        id = newId(),
                        trackId = bestTrack,
                        sourceId = s.id,
                        sourceRange = FrameRange(0.0, duration),
                        timelineRange = FrameRange(bestStart, bestStart + duration),
                        kind = ClipKind.AUDIO,
                    )
                    val edit = TimelineEdit.AddClip(clip)
                    current = edit.apply(current)
                    edits.add(edit)
                    placed.add(clip)
                    from = clip.timelineRange.end
                }
            }
            MediaPanelType.IMAGE -> {
                // WP 3.2 still clips (docs/STILL_CLIPS.md §8): each image becomes
                // a still on the video track, 3 s by default; the first one goes to
                // the playhead if that span is free, every next one right after the
                // previous still (StillClips falls back to the track end when the
                // span is taken, like the video add).
                var from = playhead
                for (s in sources) {
                    val edit = StillClips.addStillEdit(current, s, from, newId(), targetTrackId = videoTrackId) ?: continue
                    current = edit.apply(current)
                    edits.add(edit)
                    placed.add(edit.clip)
                    from = edit.clip.timelineRange.end
                }
                if (edits.isEmpty()) return null
            }
        }
        val edit = edits.singleOrNull() ?: TimelineEdit.Batch(edits)
        return MediaAddPlan(edit = edit, placed = placed, selectClipId = placed.last().id)
    }

    /**
     * An audio source's length on the project grid: floor(durationUs × fps /
     * 1e6) — never longer than the file (a hair short loses under a frame; a
     * hair long would only add silence) — at least one frame; the documented
     * placeholder ([TimelineGeometry.UNKNOWN_DURATION_FRAMES]) while the
     * facts pass has not written the duration.
     */
    fun audioDurationFrames(durationUs: Long, fps: Int): Double {
        if (durationUs <= 0L || fps <= 0) return TimelineGeometry.UNKNOWN_DURATION_FRAMES
        return floor(durationUs.toDouble() * fps / 1_000_000.0).coerceAtLeast(1.0)
    }

    /** WP 3.0: [audioDurationFrames] on the exact project rate (floor(durationUs * num / (den * 1e6))). */
    fun audioDurationFrames(durationUs: Long, rate: com.ritim.ritimcraw.data.timeline.FrameRate): Double {
        if (durationUs <= 0L) return TimelineGeometry.UNKNOWN_DURATION_FRAMES
        return floor(rate.usToFrame(durationUs.toDouble())).coerceAtLeast(1.0)
    }

    /**
     * The earliest start ≥ [from] on [trackId] where a [duration]-long clip
     * overlaps nothing (half-open ranges: touching edges do not overlap).
     */
    /**
     * WP 3.2: the video track a [placement] lands on for a selection on [selectedTrackId]
     * (a video track), plus the edits that must run first (a new track above when the
     * selected one is the top track and the cap allows). Null track = not possible.
     */
    fun placementTrack(
        project: TimelineProject,
        selectedTrackId: String,
        placement: MediaTrackPlacement,
        newTrackId: () -> String,
    ): Pair<List<TimelineEdit>, String?> {
        if (project.track(selectedTrackId)?.kind != TrackKind.VIDEO) return emptyList<TimelineEdit>() to null
        return when (placement) {
            MediaTrackPlacement.SELECTED_TRACK -> emptyList<TimelineEdit>() to selectedTrackId
            MediaTrackPlacement.TRACK_ABOVE -> {
                TimelineTracks.videoTrackAbove(project, selectedTrackId)?.let { return emptyList<TimelineEdit>() to it.id }
                if (!TimelineTracks.canAdd(project, TrackKind.VIDEO)) return emptyList<TimelineEdit>() to null
                val t = TimelineTracks.newTrack(project, TrackKind.VIDEO, newTrackId())
                listOf<TimelineEdit>(TimelineEdit.AddTrack(t)) to t.id
            }
        }
    }

    /** WP 3.2: whether "add to the track above" can land for a selection on [selectedTrackId]. */
    fun canPlaceAbove(project: TimelineProject, selectedTrackId: String): Boolean =
        TimelineTracks.videoTrackAbove(project, selectedTrackId) != null || TimelineTracks.canAdd(project, TrackKind.VIDEO)

    fun firstFit(project: TimelineProject, trackId: String, from: Double, duration: Double): Double {
        var start = from
        for (c in project.clips.filter { it.trackId == trackId }.sortedBy { it.timelineRange.start }) {
            val r = c.timelineRange
            if (r.end <= start) continue
            if (r.start >= start + duration) break
            start = r.end
        }
        return start
    }
}

/**
 * The list's height inside the Tall sheet. The shell scrolls its body as one
 * column, so a lazy list needs a FIXED height to stay lazy (only the visible
 * rows decode a thumbnail, TL-S1): the Tall sheet's height minus the panel's
 * own chrome (drag handle, title row, tabs, search field, the pinned "Add"
 * bar — scaled by the font scale), never below [MIN_LIST_DP]. A chrome
 * taller than estimated only lets the body scroll a little; nothing is cut.
 */
object MediaPanelLayout {
    /** Handle 48 + title 56 + tabs 48 + search 72 + bar 64 + paddings 16. */
    const val CHROME_DP = 304f
    const val MIN_LIST_DP = 160f

    fun listHeightDp(windowHeightDp: Float, fontScale: Float): Float {
        val sheet = RitimSheetLayout.bounds(RitimSheetSize.Tall, windowHeightDp).minHeightDp
        if (!(sheet > 0f)) return MIN_LIST_DP
        val chrome = CHROME_DP * fontScale.coerceIn(1f, 2f)
        return (sheet - chrome).coerceAtLeast(MIN_LIST_DP)
    }
}

/** WP 3.2: where the media panel puts VIDEO / IMAGE when a video clip is selected. */
enum class MediaTrackPlacement { SELECTED_TRACK, TRACK_ABOVE }
