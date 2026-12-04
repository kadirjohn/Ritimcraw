package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.JsonParser
import com.ritim.ritimcraw.data.ProjectFile
import com.ritim.ritimcraw.data.ProjectJson
import com.ritim.ritimcraw.data.ProjectMigrations
import com.ritim.ritimcraw.data.project2.JsonValue.Arr
import com.ritim.ritimcraw.data.project2.JsonValue.Num
import com.ritim.ritimcraw.data.project2.JsonValue.Obj
import com.ritim.ritimcraw.data.project2.JsonValue.Str
import com.ritim.ritimcraw.data.timeline.QuarantineSlot
import com.ritim.ritimcraw.data.timeline.TimelineDecoded
import com.ritim.ritimcraw.data.timeline.TimelineIssue
import com.ritim.ritimcraw.data.timeline.TimelineIssueCode
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineReadOnly
import com.ritim.ritimcraw.data.timeline.TimelineStore
import com.ritim.ritimcraw.data.timeline.TimelineWire
import java.io.File
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CancellationException

/**
 * What a migration noticed. Nothing in here was "fixed" in the legacy file:
 * the legacy `project.json` is only ever COPIED from (plus one marker).
 */
internal data class MigrationReport(
    /** Read-time findings plus the migration's own (cleared links, orphans). */
    val issues: List<TimelineIssue>,
    val trackCount: Int,
    val clipCount: Int,
    /** Rows kept verbatim in the new project because this build cannot interpret them. */
    val quarantinedCount: Int,
    val unknownTrackCount: Int,
    /** (clipId, target) pairs: a `linkedAudioId` that pointed at nothing and was cleared (the old value stays in the clip's extras). */
    val clearedDanglingLinks: List<Pair<String, String>>,
    /** Clip ids whose source is not in the library. */
    val clipsWithoutLibrarySource: List<String>,
    /** Metadata records whose source is not in the library (left in the legacy file). */
    val orphanMetadataSources: List<String>,
    /** Export rows whose source is not in the library (left in the legacy file). */
    val orphanExportIds: List<String>,
    /** (WP 1.3, R1.7) rows of the legacy `audio` section copied into the project (0 = none copied). */
    val audioLinkRows: Int = 0,
    val audioClipRows: Int = 0,
)

/**
 * WP 1.2: the old single global `files/project.json` timeline section becomes
 * a project ("İsimsiz proje") in the [ProjectRepository].
 *
 * Contract (plan D17 + WP 1.2 brief):
 *  - IDEMPOTENT: a stable project id ([PROJECT_ID]) plus a marker in the
 *    global file (`migration.timelineToProject`). A second run finds the
 *    marker and does nothing — it never re-creates a project the user
 *    deleted.
 *  - VERIFIED: the project is read back and compared (section tree, decoded
 *    model, clip/track counts, against the legacy decode) BEFORE the marker
 *    is written. On any mismatch the fresh copy is rolled back, nothing is
 *    marked, and the legacy file is left byte-identical.
 *  - MARKED: the global file gets a `migration` section: target project id,
 *    time, source versions, counts and the issue list.
 *  - LEGACY KEPT: the global `timeline` section (and everything else) stays
 *    where it is — the old path keeps working as the fallback when a run
 *    does not complete (WP 1.3 binds the new one: docs/PROJECT_BINDING.md).
 *  - AUDIO (WP 1.3, owner decision R1.7): the `audio` section is per project,
 *    so a non-trivial legacy `audio` section (links and/or clips and/or
 *    master) is copied VERBATIM (lossless tree) into the project next to the
 *    timeline and verified the same way. The legacy section stays in place.
 *    A legacy file with audio but an empty timeline is therefore NOT "empty".
 *  - NO DATA LOSS: unknown fields/tracks and damaged rows travel into the
 *    project (extras / unknownTracks / quarantined); a dangling
 *    `linkedAudioId` is cleared but its old value is kept in the clip's
 *    extras (`droppedLinkedAudioId`) and listed in the report. An EMPTY
 *    timeline creates no project, but is still marked.
 *
 * Structure: [plan] is a pure function over the parsed legacy root;
 * [runIfNeeded] is the thin file/repository layer (the single entry point
 * WP 1.3 wires into app start).
 */
internal object LegacyTimelineMigration {

    /** Stable id of the migrated project: the idempotency key. */
    const val PROJECT_ID = "migrated-legacy-timeline"

    const val MARKER_SECTION = "migration"
    const val MARKER_KEY = "timelineToProject"
    private const val MARKER_VERSION = 1
    private const val MAX_ISSUES_IN_MARKER = 200
    private const val DROPPED_LINK_KEY = "droppedLinkedAudioId"

    // ================================================================ plan

    enum class BlockReason { FUTURE_SCHEMA, UNREADABLE_SECTION }

    sealed interface Plan {
        /** [project] is what the new project's timeline section will hold. */
        class Migrate(
            val project: TimelineProject,
            val report: MigrationReport,
            val legacy: TimelineDecoded,
            val legacyFileVersion: Int?,
            /** The legacy `audio` section to copy (null = nothing to copy). */
            val audio: JsonValue? = null,
        ) : Plan

        /** No timeline content: no project is made, the run is only marked. */
        class Empty(val report: MigrationReport, val legacyFileVersion: Int?) : Plan

        /** The legacy section must not be interpreted by this build; nothing is migrated or marked. */
        class Blocked(val reason: BlockReason, val detail: String) : Plan
    }

    /** Pure: the migration decision for a parsed legacy `project.json`. */
    fun plan(legacyRoot: Obj): Plan {
        val fileVersion = (legacyRoot["version"] as? Num)?.asLong()?.toInt()
        val sectionValue = legacyRoot["timeline"]
        val audio = audioToCopy(legacyRoot)
        val timelineAbsent = sectionValue == null || sectionValue == JsonValue.Null
        if (timelineAbsent && audio == null) {
            return Plan.Empty(emptyReport(), fileVersion)
        }
        val legacy = if (timelineAbsent) {
            TimelineDecoded(TimelineStore.defaultProject(), emptyList(), TimelineWire.SCHEMA_VERSION, null)
        } else {
            TimelineWire.decodeSection(sectionValue!!)
        }
        when (legacy.readOnly) {
            TimelineReadOnly.FUTURE_SCHEMA ->
                return Plan.Blocked(BlockReason.FUTURE_SCHEMA, "timeline schema ${legacy.sectionVersion} is newer than this build understands")
            TimelineReadOnly.UNREADABLE_SECTION ->
                return Plan.Blocked(BlockReason.UNREADABLE_SECTION, legacy.issues.firstOrNull()?.detail ?: "timeline section is unreadable")
            null -> Unit
        }

        val (cleaned, cleared) = clearDanglingLinks(legacy.project)
        val issues = ArrayList<TimelineIssue>(legacy.issues)
        // The read already reported each dangling link; the migration
        // reports that it ACTED on it (the old target is kept in extras).
        for ((clipId, target) in cleared) {
            issues += TimelineIssue(
                TimelineIssueCode.DANGLING_LINK_CLEARED, clipId,
                "clip '$clipId': linkedAudioId '$target' pointed at nothing and was cleared (old value kept in extras.$DROPPED_LINK_KEY)",
            )
        }

        // ---- orphan analysis against the legacy library (report only)
        val libraryIds: Set<String>? = (legacyRoot["sources"] as? Arr)?.items
            ?.mapNotNull { ((it as? Obj)?.get("id") as? Str)?.value }?.toSet()
        val clipsWithoutSource = ArrayList<String>()
        val orphanMeta = ArrayList<String>()
        val orphanExports = ArrayList<String>()
        if (libraryIds != null) {
            for (c in cleaned.clips) {
                val s = c.sourceId ?: continue
                if (s !in libraryIds) {
                    clipsWithoutSource += c.id
                    issues += TimelineIssue(
                        TimelineIssueCode.CLIP_SOURCE_NOT_IN_LIBRARY, c.id,
                        "clip '${c.id}' uses source '$s', which is not in the library",
                    )
                }
            }
            (legacyRoot["metadata"] as? Obj)?.fields?.keys?.forEach { k ->
                if (k != "version" && k !in libraryIds) {
                    orphanMeta += k
                    issues += TimelineIssue(TimelineIssueCode.ORPHAN_METADATA, k, "metadata record '$k' has no library source")
                }
            }
            (legacyRoot["exports"] as? Arr)?.items?.forEach { row ->
                val o = row as? Obj ?: return@forEach
                val s = (o["sourceId"] as? Str)?.value ?: return@forEach
                if (s != TIMELINE_EXPORT_SOURCE && s !in libraryIds) {
                    val id = (o["id"] as? Str)?.value ?: "?"
                    orphanExports += id
                    issues += TimelineIssue(TimelineIssueCode.ORPHAN_EXPORT, id, "export '$id' refers to source '$s', which is not in the library")
                }
            }
        }

        val report = MigrationReport(
            issues = issues,
            trackCount = cleaned.tracks.size,
            clipCount = cleaned.clips.size,
            quarantinedCount = cleaned.quarantined.size,
            unknownTrackCount = cleaned.unknownTracks.size,
            clearedDanglingLinks = cleared,
            clipsWithoutLibrarySource = clipsWithoutSource,
            orphanMetadataSources = orphanMeta,
            orphanExportIds = orphanExports,
            audioLinkRows = audio?.let { rowCount(it, "links") } ?: 0,
            audioClipRows = audio?.let { rowCount(it, "clips") } ?: 0,
        )
        // "Empty" = exactly what a fresh app holds: nothing the user made
        // (no timeline content AND no audio state).
        if (legacy.project == TimelineStore.defaultProject() && audio == null) return Plan.Empty(report, fileVersion)
        return Plan.Migrate(cleaned, report, legacy, fileVersion, audio)
    }

    /** The legacy `audio` section when it holds anything (links, clips or master state); else null. */
    private fun audioToCopy(legacyRoot: Obj): JsonValue? {
        val a = legacyRoot[AUDIO_SECTION] as? Obj ?: return null
        val links = (a["links"] as? Arr)?.items?.isNotEmpty() == true
        val clips = (a["clips"] as? Arr)?.items?.isNotEmpty() == true
        val master = (a["master"] as? Obj)?.fields?.isNotEmpty() == true
        return if (links || clips || master) a else null
    }

    private fun rowCount(section: JsonValue, key: String): Int = ((section as? Obj)?.get(key) as? Arr)?.items?.size ?: 0

    const val AUDIO_SECTION = "audio"

    private const val TIMELINE_EXPORT_SOURCE = "timeline"

    private fun emptyReport() = MigrationReport(emptyList(), 0, 0, 0, 0, emptyList(), emptyList(), emptyList(), emptyList())

    /**
     * Clears every `linkedAudioId` whose target is neither a clip nor a
     * quarantined row. The cleared value is kept in the clip's extras so the
     * information is never destroyed. Returns the new project and the
     * (clipId, target) pairs.
     */
    fun clearDanglingLinks(p: TimelineProject): Pair<TimelineProject, List<Pair<String, String>>> {
        val dangling = TimelineWire.danglingLinks(p)
        if (dangling.isEmpty()) return p to emptyList()
        val byClip = dangling.toMap()
        val clips = p.clips.map { c ->
            val target = byClip[c.id] ?: return@map c
            c.copy(linkedAudioId = null, extras = c.extras + (DROPPED_LINK_KEY to Str(target)))
        }
        return p.copy(clips = clips) to dangling
    }

    // ============================================================ the run

    /** Why a run was [Outcome.Skipped] (WP 1.3: the binding routes on it). */
    enum class SkipKind {
        /** There is no global `project.json`: nothing legacy exists (a fresh install). */
        NO_FILE,

        /** The process is read-only (a newer build owns the global file). */
        READ_ONLY_PROCESS,

        /** The global file is not parseable JSON / not an object, or its version is newer than this build's. */
        UNREADABLE_OR_TOO_NEW,

        /** The legacy timeline section is protected (newer schema / damaged container). */
        LEGACY_BLOCKED,

        OTHER,
    }

    sealed interface Outcome {
        /** A project was created, verified and the marker written. */
        data class Migrated(val projectId: ProjectId, val report: MigrationReport) : Outcome

        /** Nothing to migrate (empty timeline); the marker was written. */
        data class EmptyMarked(val report: MigrationReport) : Outcome

        /** The project already existed with identical content (an earlier run stopped before marking); the marker was written. */
        data class AdoptedExisting(val projectId: ProjectId, val report: MigrationReport) : Outcome

        /** Marker present: nothing was done. */
        data class AlreadyDone(val projectId: String?) : Outcome

        /** Deliberately not run (read-only global file, newer schema, unreadable file, no file). Nothing written. */
        data class Skipped(val reason: String, val kind: SkipKind = SkipKind.OTHER) : Outcome

        /** Something went wrong; the legacy file is unchanged and no marker was written (the next run retries). */
        data class Failed(val reason: String, val cause: Throwable? = null) : Outcome
    }

    /**
     * Runs the migration once per legacy file. Safe to call at every app
     * start. [globalFile] is `files/project.json`; [repo] the project
     * repository. [afterCreate] is a test seam (runs right after the project
     * is written, before it is verified).
     */
    suspend fun runIfNeeded(
        globalFile: File,
        repo: ProjectRepository,
        clock: () -> Long = System::currentTimeMillis,
        afterCreate: suspend (ProjectId) -> Unit = {},
    ): Outcome = try {
        run(globalFile, repo, clock, afterCreate)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Outcome.Failed("${e.javaClass.simpleName}: ${e.message}", e)
    }

    private suspend fun run(
        globalFile: File,
        repo: ProjectRepository,
        clock: () -> Long,
        afterCreate: suspend (ProjectId) -> Unit,
    ): Outcome {
        if (ProjectFile.readOnly) return Outcome.Skipped("project.json belongs to a newer build (read-only)", SkipKind.READ_ONLY_PROCESS)
        if (!globalFile.isFile) return Outcome.Skipped("no project.json", SkipKind.NO_FILE)
        val text = globalFile.readText(StandardCharsets.UTF_8)
        val root = try {
            TimelineWire.parseTree(text) as? Obj ?: return Outcome.Skipped("project.json is not a JSON object", SkipKind.UNREADABLE_OR_TOO_NEW)
        } catch (e: IllegalArgumentException) {
            return Outcome.Skipped("project.json is not readable JSON: ${e.message}", SkipKind.UNREADABLE_OR_TOO_NEW)
        }
        val fileVersion = (root["version"] as? Num)?.asLong()
        if (fileVersion != null && fileVersion > ProjectMigrations.CURRENT_VERSION) {
            return Outcome.Skipped("project.json version $fileVersion is newer than ${ProjectMigrations.CURRENT_VERSION}", SkipKind.UNREADABLE_OR_TOO_NEW)
        }
        markerOf(root)?.let { return Outcome.AlreadyDone((it["projectId"] as? Str)?.value) }

        return when (val plan = plan(root)) {
            is Plan.Blocked -> Outcome.Skipped("legacy timeline not migrated: ${plan.detail}", SkipKind.LEGACY_BLOCKED)
            is Plan.Empty -> {
                val ok = writeMarker(globalFile, entry(null, "empty", plan.report, plan.legacyFileVersion, null, clock()))
                if (ok) Outcome.EmptyMarked(plan.report) else Outcome.Failed("the empty-timeline marker could not be written")
            }
            is Plan.Migrate -> migrate(plan, globalFile, repo, clock, afterCreate)
        }
    }

    private suspend fun migrate(
        plan: Plan.Migrate,
        globalFile: File,
        repo: ProjectRepository,
        clock: () -> Long,
        afterCreate: suspend (ProjectId) -> Unit,
    ): Outcome {
        val id = ProjectId.of(PROJECT_ID)
        val expected = TimelineWire.encodeSection(plan.project)
        val sections = LinkedHashMap<String, JsonValue>()
        sections[TIMELINE_SECTION] = expected
        plan.audio?.let { sections[AUDIO_SECTION] = it }

        val created = try {
            repo.createWithId(id, ProjectDocumentCodec.DEFAULT_NAME, sections)
            true
        } catch (e: ProjectError.AlreadyExists) {
            false
        }
        if (created) afterCreate(id)

        val problem = verify(repo, id, plan, expected)
        if (problem != null) {
            val rolledBack = created && repo.discardUnedited(id)
            val tail = when {
                !created -> "; the existing project under that id was left untouched"
                rolledBack -> "; the fresh copy was removed"
                else -> "; the fresh copy could not be removed and was left in place"
            }
            return Outcome.Failed("verification failed: $problem$tail")
        }

        val status = if (created) "migrated" else "adopted-existing"
        if (!writeMarker(globalFile, entry(id, status, plan.report, plan.legacyFileVersion, plan.legacy.sectionVersion, clock()))) {
            // The project is complete and verified; only the marker is
            // missing, so the next run adopts it and marks. Never delete it.
            return Outcome.Failed("project ${id.value} was ${if (created) "created" else "found"} and verified, but the marker could not be written")
        }
        return if (created) Outcome.Migrated(id, plan.report) else Outcome.AdoptedExisting(id, plan.report)
    }

    private const val TIMELINE_SECTION = "timeline"

    /** Null when the stored project matches the plan exactly; else why not. */
    private suspend fun verify(repo: ProjectRepository, id: ProjectId, plan: Plan.Migrate, expected: Obj): String? {
        val opened = try {
            repo.open(id)
        } catch (e: ProjectError) {
            return "the project cannot be read back (${e.message})"
        }
        if (opened.document.meta.isDeleted) return "the project is in the trash"
        val stored = opened.document.sections[TIMELINE_SECTION] ?: return "the project has no timeline section"
        if (stored != expected) return "the stored timeline section differs from what was written"
        if (plan.audio != null && opened.document.sections[AUDIO_SECTION] != plan.audio) {
            return "the stored audio section differs from the legacy one"
        }
        val decoded = TimelineWire.decodeSection(stored)
        if (decoded.readOnly != null) return "the stored section reads back as protected (${decoded.readOnly})"
        val back = decoded.project
        if (back != plan.project) return "the stored timeline decodes to a different model"
        // Independent count check against the LEGACY decode (clips: known +
        // quarantined; tracks: known + unknown + quarantined).
        val legacy = plan.legacy.project
        fun clipRows(p: TimelineProject) = p.clips.size + p.quarantined.count { it.slot == QuarantineSlot.CLIP }
        fun trackRows(p: TimelineProject) = p.tracks.size + p.unknownTracks.size + p.quarantined.count { it.slot == QuarantineSlot.TRACK }
        if (clipRows(back) != clipRows(legacy)) return "clip count ${clipRows(back)} != legacy ${clipRows(legacy)}"
        if (trackRows(back) != trackRows(legacy)) return "track count ${trackRows(back)} != legacy ${trackRows(legacy)}"
        return null
    }

    // ============================================================== marker

    private fun markerOf(root: Obj): Obj? {
        val section = root[MARKER_SECTION] as? Obj ?: return null
        val entry = section[MARKER_KEY] ?: return null
        if (entry == JsonValue.Null) return null
        // Present = done, even if its shape is not what this build wrote.
        return entry as? Obj ?: Obj(emptyMap())
    }

    private fun entry(
        projectId: ProjectId?,
        status: String,
        report: MigrationReport,
        fileVersion: Int?,
        timelineVersion: Int?,
        now: Long,
    ): Obj {
        val f = LinkedHashMap<String, JsonValue>()
        f["status"] = Str(status)
        projectId?.let { f["projectId"] = Str(it.value) }
        f["migratedAt"] = Num.of(now)
        fileVersion?.let { f["sourceFileVersion"] = Num.of(it) }
        timelineVersion?.let { f["sourceTimelineVersion"] = Num.of(it) }
        f["tracks"] = Num.of(report.trackCount)
        f["clips"] = Num.of(report.clipCount)
        f["quarantinedRows"] = Num.of(report.quarantinedCount)
        f["unknownTracks"] = Num.of(report.unknownTrackCount)
        f["danglingLinksCleared"] = Num.of(report.clearedDanglingLinks.size)
        f["clipsWithoutLibrarySource"] = Num.of(report.clipsWithoutLibrarySource.size)
        f["orphanMetadata"] = Num.of(report.orphanMetadataSources.size)
        f["orphanExports"] = Num.of(report.orphanExportIds.size)
        f["audioLinkRows"] = Num.of(report.audioLinkRows)
        f["audioClipRows"] = Num.of(report.audioClipRows)
        f["issueCount"] = Num.of(report.issues.size)
        f["issues"] = Arr(
            report.issues.take(MAX_ISSUES_IN_MARKER).map {
                Obj(
                    linkedMapOf(
                        "code" to Str(it.code.name),
                        "subject" to (it.subject?.let { s -> Str(s) } ?: JsonValue.Null),
                        "detail" to Str(it.detail),
                    ),
                )
            },
        )
        return Obj(f)
    }

    /**
     * Adds the marker to the global file. Re-reads the file right before the
     * write (no suspension in between) so a section another store wrote
     * meanwhile is carried over, and refuses to rewrite a file the stores'
     * merge helper could not parse (it would drop every other section).
     * False when the process is read-only or the file is not safely mergeable.
     */
    private fun writeMarker(globalFile: File, entry: Obj): Boolean = synchronized(markerLock) {
        writeMarkerLocked(globalFile, entry)
    }

    /** Serialises marker writes inside the process (two runs must not interleave one temp file). */
    private val markerLock = Any()

    private fun writeMarkerLocked(globalFile: File, entry: Obj): Boolean {
        val text = globalFile.readText(StandardCharsets.UTF_8)
        if (runCatching { JsonParser(text).parseValue() as? Map<*, *> }.getOrNull() == null) return false
        val root = TimelineWire.parseTree(text) as? Obj ?: return false
        if (markerOf(root) != null) return true // someone else just marked it
        val section = LinkedHashMap<String, JsonValue>()
        val existing = root[MARKER_SECTION] as? Obj
        if (existing != null) section.putAll(existing.fields)
        section.putIfAbsent("version", Num.of(MARKER_VERSION))
        section[MARKER_KEY] = entry
        val merged = ProjectJson.withSection(
            existingText = text,
            section = MARKER_SECTION,
            renderedSection = JsonValues.renderCompact(Obj(section)),
            version = 0,
        )
        return ProjectFile.writeTextIfWritable(globalFile, merged)
    }
}
