package com.ritim.ritimcraw.ui.projects

import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.project2.MediaFingerprint
import com.ritim.ritimcraw.data.project2.RelinkOutcome
import com.ritim.ritimcraw.data.project2.RelinkTarget
import com.ritim.ritimcraw.data.project2.SourceId
import com.ritim.ritimcraw.ui.timeline.MediaOffline
import com.ritim.ritimcraw.data.project2.MediaHealth
import com.ritim.ritimcraw.data.project2.MediaLine
import com.ritim.ritimcraw.data.project2.ProjectError
import com.ritim.ritimcraw.data.project2.ProjectId
import com.ritim.ritimcraw.data.project2.ProjectListing
import com.ritim.ritimcraw.data.project2.ProjectNames
import com.ritim.ritimcraw.data.project2.ProjectPill
import com.ritim.ritimcraw.data.project2.ProjectSummary
import com.ritim.ritimcraw.data.project2.ProjectsRules
import com.ritim.ritimcraw.data.project2.TimelineProjectBinding
import com.ritim.ritimcraw.data.timeline.TimelineWire
import com.ritim.ritimcraw.data.project2.ArchiveExportSummary
import com.ritim.ritimcraw.data.project2.ArchiveFormat
import com.ritim.ritimcraw.data.project2.ArchiveImportReport
import com.ritim.ritimcraw.data.project2.ArchiveLibrary
import com.ritim.ritimcraw.data.project2.ArchiveProblem
import com.ritim.ritimcraw.data.project2.ArchiveRejected
import com.ritim.ritimcraw.data.project2.ProjectArchive
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What a row's menu offers. */
internal enum class RowAction { FIND_MEDIA, RENAME, DUPLICATE, EXPORT_ARCHIVE, DELETE }

/** One row of the Projects list. */
internal sealed interface ProjectRow {
    val key: String

    /** A readable project. [health] is null until its quick media check answers. */
    data class Project(val summary: ProjectSummary, val health: MediaHealth?) : ProjectRow {
        override val key: String get() = summary.id.value
        val pill: ProjectPill? get() = ProjectsRules.pill(corrupt = false, readOnly = summary.readOnly)
        val mediaLine: MediaLine? get() = ProjectsRules.mediaLine(health)

        /** A newer-schema project refuses every write: its menu only explains. */
        val actions: List<RowAction>
            get() = when {
                summary.readOnly -> emptyList()
                // WP 2.6: "Eksik medyayı bul" leads while the quick check reports missing media.
                (health?.missing ?: 0) > 0 -> listOf(RowAction.FIND_MEDIA, RowAction.RENAME, RowAction.DUPLICATE, RowAction.EXPORT_ARCHIVE, RowAction.DELETE)
                else -> listOf(RowAction.RENAME, RowAction.DUPLICATE, RowAction.EXPORT_ARCHIVE, RowAction.DELETE)
            }
    }

    /** Neither `project.json` nor its backup is readable: listed, never opened, never deleted; the path helps rescue. */
    data class Broken(
        val id: ProjectId,
        val reason: String,
        val projectFile: String,
        val backupFile: String,
        val modifiedAt: Long,
    ) : ProjectRow {
        override val key: String get() = id.value
        val pill: ProjectPill get() = ProjectPill.CANNOT_OPEN
    }

    /**
     * The pre-project single timeline, shown while the migration has not
     * completed (WP 1.3 LEGACY route): opening it uses the id-less path, which
     * then serves the old global file. It disappears once a later start moves
     * it into a project.
     */
    data object LegacyTimeline : ProjectRow {
        override val key: String get() = "legacy-timeline"
    }
}

internal enum class ListPhase { LOADING, READY, ERROR }

internal data class ProjectsUiState(
    val phase: ListPhase = ListPhase.LOADING,
    val rows: List<ProjectRow> = emptyList(),
    /** A create/duplicate/delete is running: the primary action is disabled (no double create). */
    val working: Boolean = false,
) {
    val isEmpty: Boolean get() = phase == ListPhase.READY && rows.isEmpty()
}

internal enum class ProjectsAction { CREATE, DUPLICATE, DELETE, RESTORE, EXPORT_ARCHIVE, IMPORT_ARCHIVE }

internal sealed interface ProjectsEvent {
    /** Open the timeline on [projectId]; null = the id-less path (only the legacy row uses it). */
    data class Open(val projectId: String?) : ProjectsEvent

    /** Soft-deleted: the screen offers Undo ([ProjectsPresenter.undoDelete]). */
    data class Deleted(val id: ProjectId, val name: String) : ProjectsEvent

    data class Failed(val action: ProjectsAction) : ProjectsEvent

    /** WP 7.1: [name] was written as a `.ritimproj` archive. */
    data class ArchiveExported(val name: String, val summary: ArchiveExportSummary) : ProjectsEvent

    /** WP 7.1: an archive became the new project [report].projectId. */
    data class ArchiveImported(val report: ArchiveImportReport) : ProjectsEvent

    /** WP 7.1: the picked file was refused (nothing was written). */
    data class ArchiveRefused(val problem: ArchiveProblem) : ProjectsEvent
}

/**
 * WP 7.1: the device side of `.ritimproj` export/import — SAF streams, the
 * app libraries and the poster bytes. Blocking; the presenter calls it on IO.
 */
internal interface ProjectArchiveHost {
    val library: ArchiveLibrary
    val appVersion: String
    fun openInput(uri: String): InputStream
    fun openOutput(uri: String): OutputStream
    /** The poster entry (`poster.png`/`poster.jpg`, bytes) for [posterSourceId], or null. */
    fun poster(posterSourceId: SourceId?): Pair<String, ByteArray>?
}

internal sealed interface RenameResult {
    data object Saved : RenameResult

    /** Same name (after trimming): nothing written. */
    data object Unchanged : RenameResult

    data class Invalid(val reason: ProjectError.InvalidName.Reason) : RenameResult

    data object Failed : RenameResult
}

/**
 * WP 1.5 — the Projects screen's state and actions, Android-free (host-tested
 * in ProjectsPresenterTest). The Compose screen only renders [state], forwards
 * taps and turns [events] into navigation and snackbars.
 *
 * Disk IO runs in the repository (its own IO dispatcher); the list's media
 * check is the quick pass (`deep = false`: permission, exists, size) — the
 * deep identity check stays with the project's open (WP 1.4). Mutations run
 * one at a time ([working]) and first [TimelineProjectBinding.quiesce] the
 * project, so a timeline still being written on screen exit never meets a
 * newer revision.
 */
internal class ProjectsPresenter(
    private val binding: TimelineProjectBinding,
    private val scope: CoroutineScope,
    /** WP 7.1; null = no archive actions (tests, hosts without SAF). */
    private val archive: ProjectArchiveHost? = null,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    val archiveEnabled: Boolean get() = archive != null

    private val repo get() = binding.repo
    private val _state = MutableStateFlow(ProjectsUiState())
    val state: StateFlow<ProjectsUiState> = _state.asStateFlow()

    private val _events = Channel<ProjectsEvent>(Channel.BUFFERED)
    val events: Flow<ProjectsEvent> = _events.receiveAsFlow()

    private val mutations = Mutex()
    private var listJob: Job? = null
    private var mediaJob: Job? = null

    /** The last known media health per project id (kept across refreshes so badges do not flicker). */
    private val health = HashMap<String, MediaHealth>()

    /** WP 2.6: per project id, the sources the quick check found missing (the relink sheet's targets). */
    private val missing = HashMap<String, Set<SourceId>>()

    /** Reloads the list (background), then re-runs the quick media check. */
    fun refresh(): Job {
        listJob?.cancel()
        return scope.launch { load() }.also { listJob = it }
    }

    private suspend fun load() {
        val rows = try {
            buildRows()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            binding.log("projects list failed", e)
            _state.update { it.copy(phase = ListPhase.ERROR) }
            return
        }
        _state.update { it.copy(phase = ListPhase.READY, rows = rows) }
        startMediaCheck(rows)
    }

    private suspend fun buildRows(): List<ProjectRow> {
        val out = ArrayList<ProjectRow>()
        binding.awaitReleases() // a timeline just closed: list its flushed state (date, poster, length)
        if (binding.isLegacyRoute()) out += ProjectRow.LegacyTimeline
        for (l in ProjectsRules.sort(repo.list())) {
            out += when (l) {
                is ProjectListing.Corrupt -> broken(l)
                is ProjectListing.Available -> try {
                    val doc = repo.open(l.id).document
                    val s = ProjectsRules.summarize(l, doc, binding.catalog)
                    ProjectRow.Project(s, synchronized(health) { health[s.id.value] }?.takeIf { s.mediaRequests.isNotEmpty() })
                } catch (e: ProjectError.Corrupt) {
                    ProjectRow.Broken(l.id, e.reason, e.projectFile.path, e.backupFile.path, l.modifiedAt)
                } catch (e: ProjectError.NotFound) {
                    continue // deleted under us (another process): the next refresh agrees
                }
            }
        }
        return out
    }

    private fun broken(l: ProjectListing.Corrupt) =
        ProjectRow.Broken(l.id, l.reason, l.projectFile.path, l.backupFile.path, l.modifiedAt)

    private fun startMediaCheck(rows: List<ProjectRow>) {
        mediaJob?.cancel()
        val check = binding.listMediaCheck ?: return
        val todo = rows.filterIsInstance<ProjectRow.Project>().filter { it.summary.mediaRequests.isNotEmpty() }
        if (todo.isEmpty()) return
        mediaJob = scope.launch {
            for (row in todo) {
                val statuses = try {
                    check.checkAll(row.summary.mediaRequests, deep = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    binding.log("quick media check failed for ${row.key}", e)
                    continue
                }
                val h = MediaHealth.of(statuses)
                val gone = statuses.filterValues { MediaOffline.of(it.state) != null }.keys
                synchronized(health) {
                    health[row.key] = h
                    missing[row.key] = gone
                }
                _state.update { st ->
                    st.copy(rows = st.rows.map { r -> if (r is ProjectRow.Project && r.key == row.key) r.copy(health = h) else r })
                }
            }
        }
    }

    /** Taps a row: projects open by id, the legacy row by the id-less path; a broken one never opens. */
    fun open(row: ProjectRow) {
        when (row) {
            is ProjectRow.Project -> _events.trySend(ProjectsEvent.Open(row.summary.id.value))
            ProjectRow.LegacyTimeline -> _events.trySend(ProjectsEvent.Open(null))
            is ProjectRow.Broken -> Unit
        }
    }

    /**
     * The create sheet's "Create" (WP 2.4, docs/CREATE_PROJECT.md): writes
     * [request]'s timeline (output settings + the first video, if any) in
     * the project's FIRST revision, then opens it by id. A kept proposal
     * ([CreateProjectRequest.autoNumber]) is re-numbered from [baseName]
     * against the live names NOW, so two quick creates never share a name.
     */
    fun create(request: CreateProjectRequest, baseName: String): Job = mutate(ProjectsAction.CREATE) {
        val name = if (request.autoNumber) ProjectsRules.numbered(baseName, liveNames()) else request.name
        val sections = mapOf(TimelineProjectBinding.TIMELINE_SECTION to (TimelineWire.encodeSection(request.project) as JsonValue))
        val meta = repo.create(name, sections)
        _events.trySend(ProjectsEvent.Open(meta.id.value))
    }

    /** The name the create sheet proposes: [baseName] numbered against the rows on screen (re-checked at write). */
    fun proposedName(baseName: String): String =
        ProjectsRules.numbered(baseName, _state.value.rows.filterIsInstance<ProjectRow.Project>().map { it.summary.name })

    /** Renames [id]; the sheet shows [RenameResult.Invalid] inline and stays open. */
    suspend fun rename(id: ProjectId, raw: String): RenameResult {
        val clean = try {
            ProjectNames.normalize(raw)
        } catch (e: ProjectError.InvalidName) {
            return RenameResult.Invalid(e.reason)
        }
        return mutations.withLock {
            val current = currentName(id)
            if (current == clean) return@withLock RenameResult.Unchanged
            try {
                binding.quiesce(id)
                repo.rename(id, clean)
                load()
                RenameResult.Saved
            } catch (e: ProjectError.InvalidName) {
                RenameResult.Invalid(e.reason)
            } catch (e: ProjectError) {
                binding.log("rename of $id failed", e)
                RenameResult.Failed
            }
        }
    }

    /** "Çoğalt": a copy named by [template] ("<ad> kopyası"), numbered when taken. */
    fun duplicate(id: ProjectId, template: (String) -> String): Job = mutate(ProjectsAction.DUPLICATE) {
        binding.quiesce(id)
        val name = currentName(id) ?: repo.open(id).meta.name
        repo.duplicate(id, ProjectsRules.copyName(name, template, liveNames()))
    }

    /** Soft delete + Undo event. The files stay until the 30-day purge. */
    fun delete(id: ProjectId): Job = mutate(ProjectsAction.DELETE) {
        binding.quiesce(id)
        val name = currentName(id) ?: repo.open(id).meta.name
        repo.softDelete(id)
        _state.update { st -> st.copy(rows = st.rows.filterNot { it.key == id.value }) }
        _events.trySend(ProjectsEvent.Deleted(id, name))
        binding.refreshReaderAudio()
    }

    /** Undo of [delete]. */
    fun undoDelete(id: ProjectId): Job = mutate(ProjectsAction.RESTORE) {
        repo.restore(id)
        binding.refreshReaderAudio()
    }

    /**
     * WP 2.6: the relink sheet's targets for [row] — every source its quick
     * check found missing, with the manifest's fingerprint as the baseline.
     */
    fun relinkTargets(row: ProjectRow.Project, nameOf: (SourceId) -> String?): List<RelinkTarget> {
        val ids = synchronized(health) { missing[row.key] }.orEmpty()
        return row.summary.mediaRequests.filter { it.sourceId in ids }.map { r ->
            val baseline = r.baseline ?: MediaFingerprint(uri = r.uri)
            RelinkTarget(r.sourceId, nameOf(r.sourceId) ?: baseline.displayName.ifEmpty { r.sourceId }, baseline)
        }
    }

    /** WP 2.6: the sheet relinked [outcome]'s sources: the project's manifest accepts them, then the list re-checks. */
    fun relinkApplied(id: ProjectId, outcome: RelinkOutcome): Job = scope.launch {
        if (outcome.linked.isNotEmpty()) {
            try {
                binding.acceptRelinked(id, outcome.linked)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                binding.log("relink manifest update failed for $id", e)
            }
        }
        load()
    }

    /** WP 7.1: the file name the export picker proposes (`<ad>.ritimproj`, path characters replaced). */
    fun archiveFileName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().ifEmpty { "project" } + "." + ArchiveFormat.EXTENSION

    /** WP 7.1 "Arşiv olarak dışa aktar": writes [row]'s project to the SAF document [uri]. */
    fun exportArchive(row: ProjectRow.Project, uri: String): Job = mutate(ProjectsAction.EXPORT_ARCHIVE) {
        val host = archive ?: return@mutate
        val id = row.summary.id
        binding.quiesce(id)
        val doc = repo.open(id).document
        val summary = withContext(io) {
            host.openOutput(uri).use { out ->
                ProjectArchive.export(doc, host.library, host.appVersion, binding.clock(), host.poster(row.summary.posterSourceId), out)
            }
        }
        _events.trySend(ProjectsEvent.ArchiveExported(doc.meta.name, summary))
    }

    /** WP 7.1 "İçe aktar": validates the picked archive, then adds it as a NEW project (never overwrites). */
    fun importArchive(uri: String): Job = mutate(ProjectsAction.IMPORT_ARCHIVE) {
        val host = archive ?: return@mutate
        try {
            val report = withContext(io) {
                host.openInput(uri).use { input ->
                    ProjectArchive.import(
                        input = input,
                        library = host.library,
                        nameFor = { base -> ProjectsRules.numbered(base, liveNames()) },
                        create = { name, doc, files, thumb -> repo.createImported(name, doc, files, thumb) },
                    )
                }
            }
            _events.trySend(ProjectsEvent.ArchiveImported(report))
        } catch (e: ArchiveRejected) {
            binding.log("archive import refused", e)
            _events.trySend(ProjectsEvent.ArchiveRefused(e.problem))
        }
    }

    /** Stops the background media check (the screen left). */
    fun close() {
        mediaJob?.cancel()
        listJob?.cancel()
    }

    private fun currentName(id: ProjectId): String? =
        _state.value.rows.filterIsInstance<ProjectRow.Project>().firstOrNull { it.summary.id == id }?.summary?.name

    private suspend fun liveNames(): List<String> =
        repo.list().filterIsInstance<ProjectListing.Available>().filter { !it.meta.isDeleted }.map { it.meta.name }

    /** One mutation at a time; failures become [ProjectsEvent.Failed]; the list reloads afterwards. */
    private fun mutate(action: ProjectsAction, block: suspend () -> Unit): Job = scope.launch {
        mutations.withLock {
            _state.update { it.copy(working = true) }
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                binding.log("projects $action failed", e)
                _events.trySend(ProjectsEvent.Failed(action))
            } finally {
                _state.update { it.copy(working = false) }
            }
            try {
                load()
            } catch (e: CancellationException) {
                throw e
            }
        }
    }
}
