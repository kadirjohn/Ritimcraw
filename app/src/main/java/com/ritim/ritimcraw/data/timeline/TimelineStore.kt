package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.ProjectFile
import com.ritim.ritimcraw.data.ProjectJson
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Persists the timeline editing model into `files/project.json`'s
 * "timeline" section (TL-16: save/load, atomic writes, version
 * migration), following the same store pattern as GradeStore /
 * SourceRepository: every save re-renders only the "timeline" section and
 * preserves the others via [ProjectJson.withSection], so stores sharing
 * project.json never clobber each other.
 *
 * SECTION SHAPE — schema v2 (WP 1.2; the section is an OBJECT). The wire
 * format itself lives in [TimelineWire]; docs/TIMELINE_SCHEMA_V2.md is the
 * field list. In short:
 *
 *   { "version": 2,
 *     "tracks": [ { "id", "kind", "index", "name"?, "muted"?, "hidden"?, "solo"?, "locked"? }, ... ],
 *     "clips":  [ { "id", "trackId", "sourceId", "sourceStart", "sourceEnd",
 *                   "timelineStart", "timelineEnd", "colorEncoding"?, "colorSpace"?,
 *                   "colorTransfer"?, "text"?, "subtitleCues"?, "linkedAudioId"?,
 *                   "kind"?, "linkId"?, "grade"?, "transform"? }, ... ],
 *     "output": { "width", "height", "fps", "orientationDeg", "colorSpace",
 *                 "transfer", "hdr", "fpsNum", "fpsDen" },
 *     "projectEnd"?, "backgroundDuration"? }
 *
 * Frame numbers render as Doubles (the model's timebase), integral values
 * without a trailing ".0".
 *
 * READ TOLERANCE (plan D17). The reader is row-tolerant and never drops
 * what it does not understand: unknown fields, unknown track kinds and
 * damaged rows are KEPT (model: extras / unknownTracks / quarantined) and
 * written back unchanged; v1 files (no v2 fields) read with defaults; a
 * section from a NEWER schema, or one whose container is damaged, is
 * read-only — [save] refuses to overwrite it and returns false. An
 * unparseable FILE still loads as the default project and the raw text
 * stays on disk until the next save (the project.json-wide rule, unchanged).
 *
 * ATOMICITY: writes go through [ProjectFile.writeTextIfWritable]
 * (tmp + fsync + atomic rename).
 *
 * IDs: persisted verbatim — the model's ID STABILITY rule means the store
 * never regenerates an id; what was saved is what reloads.
 */
class TimelineStore internal constructor(private val backend: Backend) {

    /** The file-backed store: the global `files/project.json` (the legacy path, and the fallback of WP 1.3). */
    constructor(file: File) : this(FileBackend(file))

    /**
     * Where the section lives. The file backend is the original behavior;
     * WP 1.3 adds a project-bound one (`TimelineProjectBinding`) that holds
     * the section of the open project's `project.json`.
     */
    internal interface Backend {
        fun loadResult(): TimelineDecoded

        /** False = nothing was written (protected section / read-only process or project). */
        fun save(project: TimelineProject): Boolean
    }

    /** Loads the timeline section; default empty project when absent. */
    fun load(): TimelineProject = loadResult().project

    /**
     * Loads the section together with the read report (what was kept,
     * quarantined or flagged) and whether it is protected from saving.
     */
    internal fun loadResult(): TimelineDecoded = backend.loadResult()

    /**
     * Persists immediately (every save persists — the GradeStore rule).
     * Returns false — and writes nothing — when the stored section is
     * protected ([TimelineReadOnly]) or the process is read-only.
     * (A project-bound store hands the section to its project session, which
     * writes it 500 ms later or at the next flush; false still means "refused".)
     */
    fun save(project: TimelineProject): Boolean = backend.save(project)

    private class FileBackend(private val file: File) : Backend {
        private val lock = Any()

        override fun loadResult(): TimelineDecoded = synchronized(lock) {
            if (!file.exists()) return@synchronized fresh()
            try {
                TimelineWire.decodeDocument(file.readText(StandardCharsets.UTF_8))
            } catch (e: IllegalArgumentException) {
                // Corrupt store: keep the app usable; the project loads as
                // empty (the raw text survives on disk untouched).
                fresh()
            }
        }

        override fun save(project: TimelineProject): Boolean = synchronized(lock) { write(project) }

        private fun fresh() = TimelineDecoded(defaultProject(), emptyList(), TimelineWire.SCHEMA_VERSION, null)

        private fun write(project: TimelineProject): Boolean {
            file.parentFile?.mkdirs()
            val text = file.takeIf { it.exists() }?.readText(StandardCharsets.UTF_8)
            if (text != null && protectedOnDisk(text)) return false
            val merged = ProjectJson.withSection(
                existingText = text,
                section = "timeline",
                renderedSection = renderTimeline(project),
                version = SCHEMA_VERSION,
            )
            // AtomicFiles via the single write gate (plan §6.5/F1-2): tmp +
            // fsync + atomic rename, and an observable no-op when the process
            // is read-only (a newer build's project file).
            return ProjectFile.writeTextIfWritable(file, merged)
        }
    }

    companion object {
        /** True when the section on disk is one this build must not replace. */
        private fun protectedOnDisk(text: String): Boolean = try {
            TimelineWire.decodeDocument(text).readOnly != null
        } catch (e: IllegalArgumentException) {
            false // an unparseable file has no section to protect (see the class KDoc)
        }

        /** Section schema version (see the class KDoc). */
        const val SCHEMA_VERSION = TimelineWire.SCHEMA_VERSION

        internal fun defaultProject(): TimelineProject = TimelineWire.defaultProject()

        // ---- writer ----

        /**
         * Renders the whole project.json with the given timeline, preserving
         * every other section already in [existingText] (see
         * [ProjectJson.withSection]).
         */
        internal fun mergeInto(existingText: String?, project: TimelineProject): String =
            ProjectJson.withSection(
                existingText = existingText,
                section = "timeline",
                renderedSection = renderTimeline(project),
                version = SCHEMA_VERSION,
            )

        internal fun renderTimeline(p: TimelineProject): String = TimelineWire.render(p)

        // ---- reader ----

        /**
         * Parses the "timeline" section of a project.json. Throws
         * IllegalArgumentException on malformed JSON; returns the DEFAULT
         * project when the section is missing (a fresh project). Damage
         * inside the section is kept and reported, not thrown — see
         * [parseTimelineReport].
         */
        internal fun parseTimeline(text: String): TimelineProject = parseTimelineReport(text).project

        /** [parseTimeline] with the read report and read-only verdict. */
        internal fun parseTimelineReport(text: String): TimelineDecoded = TimelineWire.decodeDocument(text)
    }
}
