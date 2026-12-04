package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.ProjectFile
import com.ritim.ritimcraw.data.audio.AudioProject
import com.ritim.ritimcraw.data.audio.AudioStore
import com.ritim.ritimcraw.data.timeline.TimelineDecoded
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineReadOnly
import com.ritim.ritimcraw.data.timeline.TimelineStore
import com.ritim.ritimcraw.data.timeline.TimelineWire
import com.ritim.ritimcraw.data.timeline.TimelineIds
import com.ritim.ritimcraw.data.timeline.TimelineTracks
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * WP 1.3 — the timeline bound to a project identity. See docs/PROJECT_BINDING.md.
 *
 * Three layers, so everything but a thin Android glue is host-testable:
 *  - [TimelineBindingPolicy]: pure decisions (route after the migration, which
 *    project "open the timeline" means, which notice a refusal shows, what the
 *    manifest / media check get).
 *  - [TimelineProjectBinding]: the process-wide coordinator — runs the legacy
 *    migration once, off the main thread, and hands out [TimelineLease]s.
 *  - [TimelineLease]: one open timeline (a project session, or the legacy
 *    global file when the migration did not complete).
 */

/** Library facts the binding needs; AppNav supplies them from the SourceRepository. */
internal interface SourceCatalog {
    /** The source's current location (the library's uri), null when unknown. */
    fun uriOf(sourceId: SourceId): String?

    companion object {
        val Empty = object : SourceCatalog {
            override fun uriOf(sourceId: SourceId): String? = null
        }
    }
}

/** Something the timeline screen must tell the user (R1.10 and the save contract). */
internal sealed interface ProjectNotice {
    /** The project (or its timeline section, or the whole app's project file) belongs to a newer build: nothing is saved. */
    data object ReadOnlyNewer : ProjectNotice

    /** The project's timeline section is structurally damaged: shown, never written. */
    data object ReadOnlyUnreadable : ProjectNotice

    /** A write failed (disk, permission); the edits stay queued and are retried at the next flush. */
    data object SaveFailed : ProjectNotice

    /** The file moved on under the editor; the editor's state was saved as a new project [copyName]. */
    data class ConflictCopy(val copyName: String) : ProjectNotice
}

/** Where an explicit flush comes from (the flush policy; all three write NOW). */
internal enum class FlushPoint { SCREEN_EXIT, APP_BACKGROUND, EXPORT_START, CLOSE }

/** Pure decisions of the binding (host-tested in TimelineBindingPolicyTest). */
internal object TimelineBindingPolicy {

    /** Stable id of the empty "İsimsiz proje" made when no migrated project exists. */
    const val DEFAULT_PROJECT_ID = "unnamed-default"

    enum class Route {
        /** The timeline lives in a project (`files/projects/<id>/project.json`). */
        PROJECT,

        /** The migration did not complete: the old global-file path is used, unchanged. */
        LEGACY,
    }

    /**
     * Which path an id-less "open the timeline" takes once the migration has
     * answered. Only a COMPLETED run (or a fresh install with nothing legacy)
     * moves to projects; every failure or skip keeps the old path, so the
     * user's data is wherever the user last saw it.
     */
    fun route(outcome: LegacyTimelineMigration.Outcome): Route = when (outcome) {
        is LegacyTimelineMigration.Outcome.Migrated,
        is LegacyTimelineMigration.Outcome.AdoptedExisting,
        is LegacyTimelineMigration.Outcome.EmptyMarked,
        is LegacyTimelineMigration.Outcome.AlreadyDone,
        -> Route.PROJECT
        is LegacyTimelineMigration.Outcome.Skipped ->
            if (outcome.kind == LegacyTimelineMigration.SkipKind.NO_FILE) Route.PROJECT else Route.LEGACY
        is LegacyTimelineMigration.Outcome.Failed -> Route.LEGACY
    }

    sealed interface DefaultChoice {
        data class Open(val id: ProjectId) : DefaultChoice

        /** Nothing usable: make an empty "İsimsiz proje" ([DEFAULT_PROJECT_ID]). */
        data object Create : DefaultChoice
    }

    /**
     * "Open the timeline" with no project id (the transition until the
     * Projects screen, WP 1.5): the migrated project; else the empty default
     * one made earlier; else the most recently modified live project; else
     * create. Soft-deleted and corrupt rows are never chosen (a deleted
     * migrated project is not resurrected, and a fresh default is made).
     * [listings] is [ProjectRepository.list] (newest first).
     *
     * WP 1.5: the Projects screen always opens by id; this id-less path stays
     * for the share flow ("add to timeline") and old callers. [lastOpened]
     * (the "son açılan proje" record) goes first while it is live, so a share
     * lands in the project the user last worked in.
     */
    fun chooseDefault(listings: List<ProjectListing>, lastOpened: ProjectId? = null): DefaultChoice {
        val live = listings.filterIsInstance<ProjectListing.Available>().filter { !it.meta.isDeleted }
        if (lastOpened != null) live.firstOrNull { it.id == lastOpened }?.let { return DefaultChoice.Open(it.id) }
        live.firstOrNull { it.id.value == LegacyTimelineMigration.PROJECT_ID }?.let { return DefaultChoice.Open(it.id) }
        live.firstOrNull { it.id.value == DEFAULT_PROJECT_ID }?.let { return DefaultChoice.Open(it.id) }
        live.maxByOrNull { it.modifiedAt }?.let { return DefaultChoice.Open(it.id) }
        return DefaultChoice.Create
    }

    /** The notice a project opened with these flags shows from the start (null = writable). */
    fun readOnlyNotice(projectReadOnly: Boolean, timeline: TimelineReadOnly?): ProjectNotice? = when {
        projectReadOnly -> ProjectNotice.ReadOnlyNewer
        timeline == TimelineReadOnly.FUTURE_SCHEMA -> ProjectNotice.ReadOnlyNewer
        timeline == TimelineReadOnly.UNREADABLE_SECTION -> ProjectNotice.ReadOnlyUnreadable
        else -> null
    }

    /** Why the legacy file store refused a save: its section, else the process-wide read-only gate. */
    fun legacyRefusalNotice(timeline: TimelineReadOnly?): ProjectNotice =
        readOnlyNotice(projectReadOnly = false, timeline = timeline) ?: ProjectNotice.ReadOnlyNewer

    /** Source ids the timeline references (placed clips), in first-use order. */
    fun usedSources(project: TimelineProject): Set<SourceId> =
        project.clips.mapNotNullTo(LinkedHashSet()) { it.sourceId }

    /**
     * The `used` map for [MediaManifest.reconcile]. A source the manifest
     * already knows keeps its OWN fingerprint (a save must never replace a
     * verified baseline with the library's thinner facts); a new one starts
     * from its location only — size/hash/duration are adopted from the first
     * READY media check ([MediaManifest.adoptObserved]), never guessed.
     */
    fun manifestUse(project: TimelineProject, manifest: MediaManifest, catalog: SourceCatalog): Map<SourceId, MediaFingerprint> {
        val out = LinkedHashMap<SourceId, MediaFingerprint>()
        for (id in usedSources(project)) {
            out[id] = manifest.fingerprint(id) ?: MediaFingerprint(uri = catalog.uriOf(id).orEmpty())
        }
        return out
    }

    /** What the open-time media check asks: every used source at its library location (else the remembered one). */
    fun checkRequests(project: TimelineProject, manifest: MediaManifest, catalog: SourceCatalog): List<MediaCheckRequest> =
        usedSources(project).mapNotNull { id ->
            val uri = catalog.uriOf(id)?.takeIf { it.isNotEmpty() } ?: manifest.fingerprint(id)?.uri.orEmpty()
            if (uri.isEmpty()) null else MediaCheckRequest(id, uri, manifest.fingerprint(id))
        }

    // ---- section codecs for the audio section (R1.7) ----

    fun audioOf(section: JsonValue?): AudioProject {
        if (section == null || section == JsonValue.Null) return AudioProject()
        return try {
            AudioStore.parseAudio("{\"audio\":" + JsonValues.renderCompact(section) + "}")
        } catch (e: IllegalArgumentException) {
            AudioProject() // the AudioStore corrupt rule; the raw section stays in the file until a save
        }
    }

    fun audioSection(p: AudioProject): JsonValue = JsonValues.parse(AudioStore.renderAudio(p))
}

/** One open timeline. Obtained from [TimelineProjectBinding.open]; give it back with [release]. */
internal interface TimelineLease {
    /** The bound project (it can change once: a conflict moves the editor to its copy); null on the legacy path. */
    val projectId: String?
    val timeline: TimelineStore
    val audio: AudioStore
    val notice: StateFlow<ProjectNotice?>

    /** Open-time media health of the used sources (empty until the check runs; WP 1.6/2.6 show it). */
    val mediaStatus: StateFlow<Map<SourceId, MediaStatus>>

    fun dismissNotice()

    /** WP 2.6: the manifest's remembered fingerprint of [id] (the relink baseline); null = none / legacy. */
    fun baselineOf(id: SourceId): MediaFingerprint? = null

    /**
     * WP 2.6: the user relinked these sources (ids unchanged): the manifest
     * accepts the new fingerprints ([MediaManifest.accepting]) and the media
     * check runs again. No-op on the legacy path.
     */
    fun acceptRelinked(fingerprints: Map<SourceId, MediaFingerprint>) = Unit

    /** Writes everything pending NOW. False = not on disk (the notice says why; edits stay queued). */
    suspend fun flush(point: FlushPoint): Boolean

    /** Flush + close (the last holder closes the session and cancels the media check). */
    suspend fun release()
}

/**
 * Process-wide coordinator (one instance: `TimelineProjectsHost`).
 *
 * Start order: [start] (app start, after the global file gate) runs
 * [LegacyTimelineMigration.runIfNeeded] ONCE on [io]; it never throws and never
 * blocks the caller. [open] waits for that run, then routes. So a user who
 * opens the timeline while the migration is still copying simply waits for it
 * (local file work, milliseconds) — the old path is never written while the
 * copy is being taken, and the copy is never taken from a half-saved file.
 */
internal class TimelineProjectBinding(
    internal val repo: ProjectRepository,
    private val globalFile: File,
    private val mediaCheck: MediaCheck?,
    internal val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    internal val clock: () -> Long = System::currentTimeMillis,
    internal val debounceMillis: Long = ProjectSession.DEFAULT_DEBOUNCE_MS,
    internal val delayer: Delayer = Delayer.Real,
    internal val log: (String, Throwable?) -> Unit = { _, _ -> },
    internal val conflictCopyName: (String) -> String = { "$it (conflict copy)" },
    /** WP 1.5 "son açılan proje" record; null file = in memory only (tests). */
    internal val lastOpened: LastOpenedStore = LastOpenedStore(null),
    private val migrate: suspend () -> LegacyTimelineMigration.Outcome = {
        LegacyTimelineMigration.runIfNeeded(globalFile, repo, clock)
    },
) {
    /** The media check, shared with the Projects screen's quick (`deep = false`) list check. */
    internal val listMediaCheck: MediaCheck? get() = mediaCheck

    /** Library facts; AppNav installs the real catalog when its stores exist. */
    @Volatile
    var catalog: SourceCatalog = SourceCatalog.Empty

    private val legacyTimeline = TimelineStore(globalFile)
    private val legacyAudio = AudioStore(globalFile)

    private val startLock = Any()
    private var migration: Deferred<LegacyTimelineMigration.Outcome>? = null
    private val _migrationOutcome = MutableStateFlow<LegacyTimelineMigration.Outcome?>(null)

    /** The run's result once known (logged too). The success report itself lives in the global file's marker. */
    val migrationOutcome: StateFlow<LegacyTimelineMigration.Outcome?> = _migrationOutcome.asStateFlow()

    private val leasesLock = Mutex()
    private val leases = ArrayList<ProjectLease>()

    /** The audio state the project-less readers see (editor, per-clip export): the last bound project's. */
    @Volatile
    internal var readerAudio: AudioProject? = null

    /** Starts the migration (idempotent). Never blocks; never throws. */
    fun start() {
        startOrGet()
    }

    private fun startOrGet(): Deferred<LegacyTimelineMigration.Outcome> = synchronized(startLock) {
        migration ?: scope.async(io) {
            val outcome = try {
                migrate()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                LegacyTimelineMigration.Outcome.Failed("${e.javaClass.simpleName}: ${e.message}", e)
            }
            log("legacy timeline migration: $outcome", (outcome as? LegacyTimelineMigration.Outcome.Failed)?.cause)
            _migrationOutcome.value = outcome
            try {
                primeReaderAudio(outcome)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("reader audio priming failed; the global audio section is read until a project opens", e)
            }
            try {
                purgeExpired()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("purge of old deleted projects failed; retried at the next start", e)
            }
            outcome
        }.also { migration = it }
    }

    /**
     * WP 1.5 purge policy: soft-deleted projects older than
     * [ProjectsRules.PURGE_AFTER_MS] (30 days) are removed for good, once per
     * app start, after the migration. A read-only process (a newer build's
     * data) deletes nothing.
     */
    private suspend fun purgeExpired() {
        if (ProjectFile.readOnly) return
        val purged = repo.purgeDeleted(ProjectsRules.purgeCutoff(clock()))
        if (purged.isNotEmpty()) log("purged ${purged.size} project(s) deleted over 30 days ago: $purged", null)
    }

    suspend fun awaitMigration(): LegacyTimelineMigration.Outcome = startOrGet().await()

    /** The project the readers' audio comes from, without creating anything. */
    private suspend fun primeReaderAudio(outcome: LegacyTimelineMigration.Outcome) {
        if (TimelineBindingPolicy.route(outcome) != TimelineBindingPolicy.Route.PROJECT) return
        val audio = readerAudioFromRecord()
        if (readerAudio == null) readerAudio = audio
    }

    /**
     * The readers' audio per [ProjectsRules.readerAudioProject]: the last
     * opened project's, else (no project to follow) the ATTACHED default.
     */
    private suspend fun readerAudioFromRecord(): AudioProject {
        val id = ProjectsRules.readerAudioProject(lastOpened.get(), repo.list()) ?: return AudioProject()
        return try {
            TimelineBindingPolicy.audioOf(repo.open(id).document.sections[LegacyTimelineMigration.AUDIO_SECTION])
        } catch (e: ProjectError) {
            AudioProject()
        }
    }

    /**
     * Re-derives the readers' audio after the Projects screen changed what
     * they follow (delete / restore of the last opened project). An open
     * timeline is the active project and wins: nothing changes then. The
     * legacy route keeps the global section, as before.
     */
    suspend fun refreshReaderAudio() {
        val outcome = awaitMigration()
        if (TimelineBindingPolicy.route(outcome) != TimelineBindingPolicy.Route.PROJECT) return
        if (openLeaseCount() > 0) return
        readerAudio = readerAudioFromRecord()
    }

    /**
     * The audio store the project-less readers use (`audioLinkFor` of the
     * per-clip export, the editor's link state): the bound project's state,
     * falling back to the global section until a project is known (identical
     * right after the migration, which copied it). Writes go to the global file
     * exactly as before (no production code writes through it).
     */
    val readerAudioStore: AudioStore = AudioStore(
        object : AudioStore.Backend {
            override fun load(): AudioProject = readerAudio ?: legacyAudio.load()
            override fun save(project: AudioProject) = legacyAudio.save(project)
        },
    )

    /**
     * Opens [projectId], or — when null — the default timeline: the legacy
     * global file if the migration did not complete, else the project chosen by
     * [TimelineBindingPolicy.chooseDefault] (created empty when none). A project
     * already open is shared (reference counted).
     *
     * @throws ProjectError when the project cannot be opened (corrupt, storage).
     */
    suspend fun open(projectId: ProjectId? = null, rememberOpened: Boolean = true): TimelineLease {
        val outcome = awaitMigration()
        if (projectId == null && TimelineBindingPolicy.route(outcome) == TimelineBindingPolicy.Route.LEGACY) {
            return LegacyLease(legacyTimeline, legacyAudio)
        }
        val lease = leasesLock.withLock {
            val id = projectId ?: resolveDefaultLocked()
            leases.firstOrNull { it.projectId == id.value }?.let {
                it.refs++
                return@withLock it
            }
            val lease = ProjectLease.open(this, id)
            lease.refs = 1
            leases += lease
            readerAudio = lease.currentAudio()
            lease.startMediaCheck(mediaCheck)
            lease
        }
        // WP 1.5: the "son açılan proje" record (share target + readers' audio).
        if (rememberOpened) withContext(io) { lastOpened.put(ProjectId.of(lease.projectId)) }
        return lease
    }

    /** True when the migration did not complete: id-less opens use the old global timeline (the Projects screen shows it as its own row). */
    suspend fun isLegacyRoute(): Boolean =
        TimelineBindingPolicy.route(awaitMigration()) == TimelineBindingPolicy.Route.LEGACY

    /**
     * Before the Projects screen writes [id] (rename / duplicate / delete):
     * waits for every screen-exit release still running, then flushes the
     * project's lease if one is still registered — so a pending timeline
     * write never meets a newer revision (which would make a conflict copy).
     */
    suspend fun quiesce(id: ProjectId) {
        awaitReleases()
        val open = leasesLock.withLock { leases.firstOrNull { it.projectId == id.value } }
        open?.flush(FlushPoint.CLOSE)
    }

    /** Waits for every screen-exit release still running (the Projects list then reads the flushed state). */
    suspend fun awaitReleases() {
        for (job in pendingReleases.keys.toList()) job.join()
    }

    private val pendingReleases = java.util.concurrent.ConcurrentHashMap<Job, Unit>()

    private suspend fun resolveDefaultLocked(): ProjectId =
        when (val c = TimelineBindingPolicy.chooseDefault(repo.list(), (lastOpened.get() as? LastOpened.Project)?.id)) {
            is TimelineBindingPolicy.DefaultChoice.Open -> c.id
            TimelineBindingPolicy.DefaultChoice.Create -> {
                // WP 3.1: a created project carries the default 3 real audio tracks (docs/TRACKS.md).
                val fresh = TimelineTracks.withDefaultAudioTracks(TimelineStore.defaultProject()) { TimelineIds.newId("a") }
                val sections = mapOf(TIMELINE_SECTION to TimelineWire.encodeSection(fresh))
                try {
                    repo.createWithId(ProjectId.of(TimelineBindingPolicy.DEFAULT_PROJECT_ID), ProjectDocumentCodec.DEFAULT_NAME, sections).id
                } catch (e: ProjectError.AlreadyExists) {
                    // The stable id is taken by a deleted/corrupt project: never touch it, make a fresh one.
                    repo.create(ProjectDocumentCodec.DEFAULT_NAME, sections).id
                }
            }
        }

    /**
     * WP 2.6 from the Projects screen: [TimelineLease.acceptRelinked] on
     * [projectId] (shared with an open timeline, if any) and written now. Does
     * not count as "opening" the project.
     */
    suspend fun acceptRelinked(projectId: ProjectId, fingerprints: Map<SourceId, MediaFingerprint>): Boolean {
        val lease = open(projectId, rememberOpened = false)
        return try {
            lease.acceptRelinked(fingerprints)
            lease.flush(FlushPoint.CLOSE)
        } finally {
            lease.release()
        }
    }

    /** Flushes every open project (the app went to the background). */
    suspend fun flushAll(point: FlushPoint = FlushPoint.APP_BACKGROUND) {
        val open = leasesLock.withLock { leases.toList() }
        for (l in open) l.flush(point)
    }

    /** [flushAll] for callers without a coroutine (a lifecycle callback). */
    fun flushAllLater(): Job = scope.launch { flushAll(FlushPoint.APP_BACKGROUND) }

    /** [TimelineLease.release] for callers without a coroutine (a screen being disposed). */
    fun releaseLater(lease: TimelineLease, point: FlushPoint = FlushPoint.SCREEN_EXIT): Job {
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            lease.flush(point)
            lease.release()
        }
        pendingReleases[job] = Unit
        job.invokeOnCompletion { pendingReleases.remove(job) }
        job.start()
        return job
    }

    /** Fire-and-forget flush (export start, background). */
    fun flushLater(lease: TimelineLease, point: FlushPoint): Job = scope.launch { lease.flush(point) }

    internal suspend fun releaseProject(lease: ProjectLease) {
        leasesLock.withLock {
            if (lease.refs > 0) lease.refs--
            if (lease.refs > 0) return
            val ok = lease.flush(FlushPoint.CLOSE)
            if (!ok && lease.hasPending) {
                // Keep it registered with its edits: the next open of this
                // project gets the same lease (and the edits) back, and the
                // next flush retries. Closing it would drop them.
                log("project ${lease.projectId} kept open: its last flush failed and edits are pending", null)
                return
            }
            lease.closeNow()
            leases.remove(lease)
        }
    }

    internal suspend fun openLeaseCount(): Int = leasesLock.withLock { leases.size }

    companion object {
        const val TIMELINE_SECTION = "timeline"
    }
}

/** The old path: the global `files/project.json` stores, plus the R1.10 notice. */
private class LegacyLease(
    private val file: TimelineStore,
    override val audio: AudioStore,
) : TimelineLease {
    private val _notice = MutableStateFlow<ProjectNotice?>(
        file.loadResult().readOnly?.let { TimelineBindingPolicy.legacyRefusalNotice(it) }
            ?: if (ProjectFile.readOnly) ProjectNotice.ReadOnlyNewer else null,
    )
    override val notice: StateFlow<ProjectNotice?> = _notice.asStateFlow()
    override val mediaStatus: StateFlow<Map<SourceId, MediaStatus>> = MutableStateFlow<Map<SourceId, MediaStatus>>(emptyMap())
    override val projectId: String? get() = null

    override val timeline: TimelineStore = TimelineStore(
        object : TimelineStore.Backend {
            override fun loadResult(): TimelineDecoded = file.loadResult()
            override fun save(project: TimelineProject): Boolean {
                val ok = file.save(project)
                if (!ok) _notice.value = TimelineBindingPolicy.legacyRefusalNotice(file.loadResult().readOnly)
                return ok
            }
        },
    )

    override fun dismissNotice() {
        _notice.value = null
    }

    override suspend fun flush(point: FlushPoint): Boolean = true // every legacy save is already on disk
    override suspend fun release() = Unit
}

/**
 * A project-bound timeline: the `timeline`, `audio` and `manifest` sections of
 * one project, written through a [ProjectSession] (500 ms coalescing; explicit
 * flushes at screen exit / background / export start / close).
 *
 * CONFLICT POLICY ([ProjectError.RevisionConflict]: the file moved on under
 * the single writer — rare): the project on disk is left exactly as it is
 * (the newer version wins its own file), and the editor's state — every
 * section it holds plus whatever was pending — is saved as a NEW project
 * ("<name> (conflict copy)") via [ProjectRepository.duplicate]; the lease then
 * continues on that copy and shows [ProjectNotice.ConflictCopy]. Nothing is
 * overwritten and nothing is dropped. If even the copy cannot be written, the
 * edits go back into the queue and [ProjectNotice.SaveFailed] is shown.
 */
internal class ProjectLease private constructor(
    private val binding: TimelineProjectBinding,
    @Volatile private var session: ProjectSession,
    initialTimeline: TimelineDecoded,
    initialAudio: AudioProject,
    initialManifest: MediaManifest,
) : TimelineLease {

    private val lock = Any()
    private var current: TimelineProject = initialTimeline.project
    private var audioState: AudioProject = initialAudio
    private var manifest: MediaManifest = initialManifest
    private val refusal: ProjectNotice? =
        TimelineBindingPolicy.readOnlyNotice(session.readOnly, initialTimeline.readOnly)
    private val conflictGate = Mutex()
    private var mediaJob: Job? = null
    private var mediaCheck: MediaCheck? = null

    /** Holders; guarded by the binding's lease lock. */
    var refs: Int = 0

    private val _notice = MutableStateFlow(refusal)
    override val notice: StateFlow<ProjectNotice?> = _notice.asStateFlow()
    private val _media = MutableStateFlow<Map<SourceId, MediaStatus>>(emptyMap())
    override val mediaStatus: StateFlow<Map<SourceId, MediaStatus>> = _media.asStateFlow()

    override val projectId: String get() = session.id.value
    val hasPending: Boolean get() = session.hasPending

    /** The decoded read report of the open (quarantine etc.; 1.6 shows it). */
    val readReport: TimelineDecoded = initialTimeline

    internal fun currentManifest(): MediaManifest = synchronized(lock) { manifest }
    internal fun currentAudio(): AudioProject = synchronized(lock) { audioState }

    override val timeline: TimelineStore = TimelineStore(
        object : TimelineStore.Backend {
            override fun loadResult(): TimelineDecoded = synchronized(lock) { initialTimeline.copy(project = current) }

            override fun save(project: TimelineProject): Boolean {
                refusal?.let { _notice.value = it; return false }
                val sections = synchronized(lock) {
                    current = project
                    val out = LinkedHashMap<String, JsonValue>()
                    out[TimelineProjectBinding.TIMELINE_SECTION] = TimelineWire.encodeSection(project)
                    val use = TimelineBindingPolicy.manifestUse(project, manifest, binding.catalog)
                    val m = manifest.reconcile(use, binding.clock())
                    if (m != manifest) {
                        manifest = m
                        out[MediaManifest.SECTION] = m.toSection()
                    }
                    out
                }
                return schedule(sections)
            }
        },
    )

    override val audio: AudioStore = AudioStore(
        object : AudioStore.Backend {
            override fun load(): AudioProject = synchronized(lock) { audioState }

            override fun save(project: AudioProject) {
                refusal?.let { _notice.value = it; return }
                synchronized(lock) { audioState = project }
                binding.readerAudio = project
                schedule(mapOf(LegacyTimelineMigration.AUDIO_SECTION to TimelineBindingPolicy.audioSection(project)))
            }
        },
    )

    private fun schedule(sections: Map<String, JsonValue>): Boolean = try {
        session.schedule(sections)
        true
    } catch (e: IllegalStateException) {
        // A closed session (a save racing the close): nothing may be lost silently.
        binding.log("save after close refused for project $projectId", e)
        _notice.value = ProjectNotice.SaveFailed
        false
    }

    override fun dismissNotice() {
        _notice.value = null
    }

    override suspend fun flush(point: FlushPoint): Boolean {
        return try {
            session.flush()
            true
        } catch (e: ProjectError.RevisionConflict) {
            resolveConflict()
            try {
                session.flush()
                !session.hasPending
            } catch (e2: ProjectError) {
                noteError(e2)
                false
            }
        } catch (e: ProjectError) {
            noteError(e)
            false
        }
    }

    override suspend fun release() = binding.releaseProject(this)

    private fun onSessionError(e: ProjectError) {
        if (e is ProjectError.RevisionConflict) {
            binding.scope.launch { resolveConflict() }
        } else {
            noteError(e)
        }
    }

    private fun noteError(e: ProjectError) {
        binding.log("project $projectId: save failed (${e.javaClass.simpleName}: ${e.message})", e)
        _notice.value = if (e is ProjectError.ReadOnlyFutureSchema) ProjectNotice.ReadOnlyNewer else ProjectNotice.SaveFailed
    }

    /** See the class KDoc (CONFLICT POLICY). Idempotent: a second call finds nothing pending. */
    internal suspend fun resolveConflict() = conflictGate.withLock {
        val s = session
        if (!s.hasPending) return@withLock
        val (pending, removed) = s.takePending()
        val overrides = LinkedHashMap<String, JsonValue>()
        synchronized(lock) {
            overrides[TimelineProjectBinding.TIMELINE_SECTION] = TimelineWire.encodeSection(current)
            overrides[LegacyTimelineMigration.AUDIO_SECTION] = TimelineBindingPolicy.audioSection(audioState)
            overrides[MediaManifest.SECTION] = manifest.toSection()
        }
        overrides.putAll(pending)
        val copyName = binding.conflictCopyName(s.meta.name.take(MAX_BASE_NAME))
        val copy = try {
            binding.repo.duplicate(s.id, copyName, overrides)
        } catch (e: ProjectError) {
            s.restorePending(pending, removed)
            noteError(e)
            return@withLock
        }
        session = ProjectSession(
            binding.repo, copy.id, copy, false, binding.scope, binding.debounceMillis, binding.delayer, ::onSessionError,
        )
        try {
            s.close() // nothing pending any more
        } catch (e: ProjectError) {
            binding.log("closing the conflicted session failed", e)
        }
        binding.log("project ${s.id}: revision conflict; the editor's state was saved as ${copy.id} '$copyName'", null)
        _notice.value = ProjectNotice.ConflictCopy(copyName)
    }

    /**
     * Starts the open-time media check (WP 1.4) for the used sources; its
     * final READY answers become the manifest baseline ([MediaManifest.adoptObserved],
     * which never re-baselines a changed file). Cancelled by [closeNow].
     */
    fun startMediaCheck(check: MediaCheck?) {
        if (check == null) return
        mediaCheck = check
        val requests = synchronized(lock) { TimelineBindingPolicy.checkRequests(current, manifest, binding.catalog) }
        if (requests.isEmpty()) return
        mediaJob = binding.scope.launch {
            var last: Map<SourceId, MediaStatus> = emptyMap()
            try {
                check.check(requests).collect {
                    _media.value = it
                    last = it
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                binding.log("media check failed for project $projectId", e)
                return@launch
            }
            adoptObserved(last)
        }
    }

    override fun baselineOf(id: SourceId): MediaFingerprint? = synchronized(lock) { manifest.fingerprint(id) }

    override fun acceptRelinked(fingerprints: Map<SourceId, MediaFingerprint>) {
        if (refusal != null || fingerprints.isEmpty()) return
        val section = synchronized(lock) {
            val used = TimelineBindingPolicy.usedSources(current)
            var m = manifest
            for ((id, fp) in fingerprints) if (id in used || m[id] != null) m = m.accepting(id, fp)
            if (m == manifest) return
            manifest = m
            m.toSection()
        }
        schedule(mapOf(MediaManifest.SECTION to section))
        mediaJob?.cancel()
        startMediaCheck(mediaCheck)
    }

    internal fun adoptObserved(statuses: Map<SourceId, MediaStatus>) {
        if (refusal != null) return
        val section = synchronized(lock) {
            val m = manifest.adoptObserved(statuses)
            if (m == manifest) return
            manifest = m
            m.toSection()
        }
        schedule(mapOf(MediaManifest.SECTION to section))
    }

    internal fun mediaJob(): Job? = mediaJob

    internal suspend fun closeNow() {
        mediaJob?.cancel()
        try {
            session.close()
        } catch (e: ProjectError) {
            noteError(e)
        }
    }

    companion object {
        private const val MAX_BASE_NAME = 80

        suspend fun open(binding: TimelineProjectBinding, id: ProjectId): ProjectLease {
            val opened = binding.repo.open(id)
            val sections = opened.document.sections
            val tl = sections[TimelineProjectBinding.TIMELINE_SECTION]
            val decoded = if (tl == null || tl == JsonValue.Null) {
                TimelineDecoded(TimelineStore.defaultProject(), emptyList(), TimelineWire.SCHEMA_VERSION, null)
            } else {
                TimelineWire.decodeSection(tl)
            }
            var lease: ProjectLease? = null
            val session = ProjectSession(
                binding.repo, id, opened.meta, opened.readOnly, binding.scope, binding.debounceMillis, binding.delayer,
            ) { e -> lease?.onSessionError(e) }
            lease = ProjectLease(
                binding,
                session,
                decoded,
                TimelineBindingPolicy.audioOf(sections[LegacyTimelineMigration.AUDIO_SECTION]),
                MediaManifest.fromSection(sections[MediaManifest.SECTION]),
            )
            return lease
        }
    }
}
