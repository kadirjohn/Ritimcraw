package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.timeline.TimelineProject

/**
 * WP 1.6 (docs/OFFLINE_MEDIA.md): how a clip whose source the open project's
 * MediaCheck could not confirm reads on the timeline. The clip itself is
 * never touched: its length, place and edits stay; only the look changes.
 */
enum class ClipOffline {
    /** NOT_FOUND / ACCESS_REQUIRED / DIFFERENT_FILE: hatched + warning; the preview shows the offline card. */
    OFFLINE,

    /** TEMPORARILY_UNAVAILABLE: a soft hint only ("şu an ulaşılamıyor") — never called missing. */
    UNREACHABLE,
}

/** Pure WP 1.6 decisions (host-tested). */
object OfflineMedia {

    /** Per-source look; OFFLINE wins over UNREACHABLE when a source somehow sits in both. */
    fun looks(offline: Map<String, MediaOffline>, unreachable: Set<String>): Map<String, ClipOffline> {
        if (offline.isEmpty() && unreachable.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, ClipOffline>()
        unreachable.forEach { out[it] = ClipOffline.UNREACHABLE }
        offline.keys.forEach { out[it] = ClipOffline.OFFLINE }
        return out
    }

    /**
     * The offline sources the project's clips use, once each, in timeline
     * order (first use). Empty = nothing missing: export starts directly.
     * TEMPORARILY_UNAVAILABLE is not here ([offline] never carries it).
     */
    fun missingSources(project: TimelineProject, offline: Map<String, MediaOffline>): List<String> {
        if (offline.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        project.clips
            .sortedWith(compareBy({ it.timelineRange.start }, { it.id }))
            .forEach { c -> c.sourceId?.takeIf { it in offline }?.let(out::add) }
        return out.toList()
    }
}

/**
 * WP 1.6 in-screen autosave: every COMMITTED timeline step (an edit, undo,
 * redo, a Light step once the finger is up) goes to [save] — the store's
 * `save` schedules it on the project session (500 ms coalescing, latest wins).
 * Drag frames never come here: the screen's drag preview is a separate
 * project, and a Light drag calls [commit] with `dragging = true` until the
 * finger lifts.
 *
 * A refused save (read-only project, closed session) pauses autosave: the
 * lease already shows its banner; back / export still try their own save.
 */
class TimelineAutosave(initial: TimelineProject, private val save: (TimelineProject) -> Boolean) {
    private var last: TimelineProject = initial

    /** False after a refused save (no more autosave tries this screen). */
    var active: Boolean = true
        private set

    /** Saves [project] when it is a new committed state; returns true when a save was scheduled. */
    fun commit(project: TimelineProject, dragging: Boolean = false): Boolean {
        if (!active || dragging || project === last) return false
        last = project
        if (!save(project)) active = false
        return active
    }
}
