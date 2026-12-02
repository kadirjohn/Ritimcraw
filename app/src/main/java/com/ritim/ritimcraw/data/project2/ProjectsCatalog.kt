package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.timeline.FrameRate
import com.ritim.ritimcraw.data.timeline.TimelineOps
import com.ritim.ritimcraw.data.timeline.TimelineReadOnly
import com.ritim.ritimcraw.data.timeline.TimelineStore
import com.ritim.ritimcraw.data.timeline.TimelineWire
import com.ritim.ritimcraw.data.timeline.TrackKind
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets

/**
 * WP 1.5 — the facts and pure rules behind the Projects screen. See
 * docs/PROJECTS_SCREEN.md. Everything here is host-testable; the screen and
 * its presenter only arrange it.
 */

/** What one project row shows, read from the project file (no media IO). */
internal data class ProjectSummary(
    val id: ProjectId,
    val name: String,
    val modifiedAt: Long,
    /** Resolved timeline length in the project's own frames (TL-17 rule); 0 = empty. */
    val lengthFrames: Double,
    /** The project's exact frame rate (the timeline section's output). */
    val rate: FrameRate,
    /** The first video clip's source (timeline order): the poster comes from its library thumbnail. */
    val posterSourceId: SourceId?,
    /** Newer schema (project or timeline section): opens read-only; rename/duplicate/delete refused. */
    val readOnly: Boolean,
    /** The timeline section is damaged: opens read-only (R1.10). Length/poster are then unknown. */
    val timelineUnreadable: Boolean,
    /** The project file was unreadable and the backup was used. */
    val recoveredFromBackup: Boolean,
    /** The used sources to check (location + remembered fingerprint); empty = nothing to check. */
    val mediaRequests: List<MediaCheckRequest>,
) {
    /** The length in milliseconds at the project's own rate. */
    val lengthMs: Long
        get() = if (lengthFrames <= 0.0) 0L else Math.round(lengthFrames * rate.den * 1000.0 / rate.num)
}

/** How a project's used media looks right now (quick check, `deep = false`). */
internal data class MediaHealth(
    /** NOT_FOUND / ACCESS_REQUIRED / DIFFERENT_FILE: the user has to act (relink, grant). */
    val missing: Int = 0,
    /** TEMPORARILY_UNAVAILABLE: card/cloud away; soft, never "deleted". */
    val unavailable: Int = 0,
) {
    companion object {
        val Ok = MediaHealth()

        fun of(statuses: Map<SourceId, MediaStatus>): MediaHealth {
            var missing = 0
            var unavailable = 0
            for (s in statuses.values) when (s.state) {
                MediaState.NOT_FOUND, MediaState.ACCESS_REQUIRED, MediaState.DIFFERENT_FILE -> missing++
                MediaState.TEMPORARILY_UNAVAILABLE -> unavailable++
                MediaState.CHECKING, MediaState.READY -> Unit
            }
            return MediaHealth(missing, unavailable)
        }
    }
}

/** The pill on a row (one at most; the media line is separate). */
internal enum class ProjectPill {
    /** Corrupt: listed, never opened, never deleted; the file path is offered for rescue. */
    CANNOT_OPEN,

    /** Newer schema: opens read-only. */
    READ_ONLY,
}

/** The media line under a row (null = nothing to say). */
internal sealed interface MediaLine {
    /** "N media missing" — hard, the user has to act. [unavailable] rides along in the description. */
    data class Missing(val count: Int, val unavailable: Int) : MediaLine

    /** "N media unavailable" — soft (storage away), never called missing. */
    data class Unavailable(val count: Int) : MediaLine
}

/** Pure rules of the Projects screen (host-tested in ProjectsRulesTest). */
internal object ProjectsRules {

    /** Soft-deleted projects are purged at app start once they are this old. */
    const val PURGE_AFTER_MS: Long = 30L * 24 * 60 * 60 * 1000

    /** `purgeDeleted(olderThan = …)` for "now": everything deleted at least [PURGE_AFTER_MS] ago. */
    fun purgeCutoff(now: Long): Long = now - PURGE_AFTER_MS

    /** Longest base kept before a copy/number suffix, so the result stays under [ProjectNames.MAX_CODE_POINTS]. */
    const val MAX_BASE_CODE_POINTS = 80

    /**
     * A user-friendly free name: [base] itself when no live project uses it,
     * else "base 2", "base 3", … (the first free one). Uniqueness is NOT a
     * rule (identity is the id) — this only avoids a list of identical rows.
     * Comparison is trimmed and case-insensitive.
     */
    fun numbered(base: String, taken: Collection<String>): String {
        val b = clip(base.trim(), ProjectNames.MAX_CODE_POINTS - NUMBER_ROOM)
        val used = taken.mapTo(HashSet()) { key(it) }
        if (key(b) !in used) return b
        var n = 2
        while (key("$b $n") in used) n++
        return "$b $n"
    }

    /** "<name> copy" (localized by [template]), numbered when that is taken too. */
    fun copyName(original: String, template: (String) -> String, taken: Collection<String>): String =
        numbered(template(clip(original.trim(), MAX_BASE_CODE_POINTS)), taken)

    /** Room kept for a " NNNN" number suffix. */
    private const val NUMBER_ROOM = 5

    private fun key(s: String): String = s.trim().lowercase()

    private fun clip(s: String, max: Int): String {
        if (s.codePointCount(0, s.length) <= max) return s
        return s.substring(0, s.offsetByCodePoints(0, max)).trimEnd()
    }

    /** The pill a row shows: corrupt wins over read-only. */
    fun pill(corrupt: Boolean, readOnly: Boolean): ProjectPill? = when {
        corrupt -> ProjectPill.CANNOT_OPEN
        readOnly -> ProjectPill.READ_ONLY
        else -> null
    }

    /** The media line: hard problems win; storage that is merely away is said separately and softly. */
    fun mediaLine(health: MediaHealth?): MediaLine? = when {
        health == null -> null
        health.missing > 0 -> MediaLine.Missing(health.missing, health.unavailable)
        health.unavailable > 0 -> MediaLine.Unavailable(health.unavailable)
        else -> null
    }

    /** The row's rate text: 30 → "30", 30000/1001 → "29.97", 24000/1001 → "23.976". */
    fun fpsText(rate: FrameRate): String =
        if (rate.den == 1) rate.num.toString()
        else String.format(java.util.Locale.ROOT, "%.3f", rate.value).trimEnd('0').trimEnd('.')

    /** Newest first; ties by id so the order is stable. */
    fun sort(listings: List<ProjectListing>): List<ProjectListing> =
        listings.sortedWith(compareByDescending<ProjectListing> { it.modifiedAt }.thenBy { it.id.value })

    /**
     * The row facts of one readable project. Never throws: a damaged
     * timeline section yields an unknown length and no poster.
     */
    fun summarize(listing: ProjectListing.Available, doc: ProjectDocument, catalog: SourceCatalog): ProjectSummary {
        val tl = doc.sections[TimelineProjectBinding.TIMELINE_SECTION]
        val decoded = try {
            if (tl == null || tl == JsonValue.Null) {
                null
            } else {
                TimelineWire.decodeSection(tl)
            }
        } catch (e: RuntimeException) {
            null
        }
        val project = decoded?.project ?: TimelineStore.defaultProject()
        val unreadable = tl != null && tl != JsonValue.Null &&
            (decoded == null || decoded.readOnly == TimelineReadOnly.UNREADABLE_SECTION)
        val futureTimeline = decoded?.readOnly == TimelineReadOnly.FUTURE_SCHEMA
        val manifest = MediaManifest.fromSection(doc.sections[MediaManifest.SECTION])
        val poster = project.clips
            .filter { it.sourceId != null && project.track(it.trackId)?.kind == TrackKind.VIDEO }
            .minWithOrNull(compareBy({ it.timelineRange.start }, { project.track(it.trackId)?.index ?: 0 }))
            ?.sourceId
        return ProjectSummary(
            id = listing.id,
            name = listing.meta.name,
            modifiedAt = listing.modifiedAt,
            lengthFrames = if (unreadable) 0.0 else TimelineOps.resolveLength(project),
            rate = project.output.rate,
            posterSourceId = if (unreadable) null else poster,
            readOnly = listing.readOnly || futureTimeline,
            timelineUnreadable = unreadable,
            recoveredFromBackup = listing.recoveredFromBackup,
            mediaRequests = if (unreadable) emptyList() else TimelineBindingPolicy.checkRequests(project, manifest, catalog),
        )
    }

    /**
     * Which project the project-less audio readers (the single-clip editor,
     * the per-clip export) follow when no timeline is open (the WP 1.3 note,
     * decided in 1.5): the LAST OPENED project while it is live; with no
     * record yet (first start after the update) the project every id-less
     * open went to before 1.5 (the migrated "İsimsiz proje", else the empty
     * default); otherwise none — the readers then see the ATTACHED default
     * (no project-scoped audio decision applies). A deleted or corrupt
     * project is never followed.
     */
    fun readerAudioProject(record: LastOpened, listings: List<ProjectListing>): ProjectId? {
        val live = listings.filterIsInstance<ProjectListing.Available>().filter { !it.meta.isDeleted }
        fun liveId(v: String) = live.firstOrNull { it.id.value == v }?.id
        return when (record) {
            is LastOpened.Project -> liveId(record.id.value)
            LastOpened.Never ->
                liveId(LegacyTimelineMigration.PROJECT_ID) ?: liveId(TimelineBindingPolicy.DEFAULT_PROJECT_ID)
        }
    }
}

/** The last-opened record: never written yet, or a project id. */
internal sealed interface LastOpened {
    data object Never : LastOpened

    data class Project(val id: ProjectId) : LastOpened
}

/**
 * "Son açılan proje" — a tiny app setting kept next to the projects
 * (`files/projects/last-opened.json`, atomic write) instead of the shared
 * global `project.json`, so it never races the library stores' writes. The
 * folder scan ignores it (a dotted name is not a project id). Unreadable =
 * [LastOpened.Never] (a convenience, never data).
 */
internal class LastOpenedStore(private val file: File?) {
    @Volatile
    private var cached: LastOpened? = null

    fun get(): LastOpened = cached ?: read().also { cached = it }

    /** Records [id] (no write when it is already the record). Errors are swallowed: it is only a hint. */
    fun put(id: ProjectId) {
        if ((get() as? LastOpened.Project)?.id == id) return
        cached = LastOpened.Project(id)
        val f = file ?: return
        try {
            f.parentFile?.mkdirs()
            com.ritim.ritimcraw.data.AtomicFiles.writeText(f, "{\"version\":1,\"projectId\":\"${id.value}\"}")
        } catch (_: IOException) {
        } catch (_: SecurityException) {
        }
    }

    private fun read(): LastOpened {
        val f = file ?: return LastOpened.Never
        return try {
            if (!f.isFile) return LastOpened.Never
            val root = JsonValues.parse(String(f.readBytes(), StandardCharsets.UTF_8)) as? JsonValue.Obj
            val raw = (root?.get("projectId") as? JsonValue.Str)?.value
            raw?.let(ProjectId::parse)?.let { LastOpened.Project(it) } ?: LastOpened.Never
        } catch (e: Exception) {
            LastOpened.Never
        }
    }

    companion object {
        const val FILE_NAME = "last-opened.json"
    }
}
