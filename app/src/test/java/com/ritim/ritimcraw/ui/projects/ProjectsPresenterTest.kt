package com.ritim.ritimcraw.ui.projects

import com.ritim.ritimcraw.data.ProjectFile
import com.ritim.ritimcraw.data.audio.AudioLinkRecord
import com.ritim.ritimcraw.data.audio.AudioLinkState
import com.ritim.ritimcraw.data.audio.AudioProject
import com.ritim.ritimcraw.data.project2.FakeFile
import com.ritim.ritimcraw.data.project2.FakeMediaProbe
import com.ritim.ritimcraw.data.project2.FlushPoint
import com.ritim.ritimcraw.data.project2.LastOpened
import com.ritim.ritimcraw.data.project2.LastOpenedStore
import com.ritim.ritimcraw.data.project2.LegacyTimelineMigration
import com.ritim.ritimcraw.data.project2.ManualDelayer
import com.ritim.ritimcraw.data.project2.MediaCheck
import com.ritim.ritimcraw.data.project2.MediaHealth
import com.ritim.ritimcraw.data.project2.MediaLine
import com.ritim.ritimcraw.data.project2.ProjectError
import com.ritim.ritimcraw.data.project2.ProjectId
import com.ritim.ritimcraw.data.project2.ProjectPill
import com.ritim.ritimcraw.data.project2.ProjectRepository
import com.ritim.ritimcraw.data.project2.ProjectsRules
import com.ritim.ritimcraw.data.project2.SeqIds
import com.ritim.ritimcraw.data.project2.SourceCatalog
import com.ritim.ritimcraw.data.project2.SourceId
import com.ritim.ritimcraw.data.project2.TestClock
import com.ritim.ritimcraw.data.project2.TestWriter
import com.ritim.ritimcraw.data.project2.TimelineBindingPolicy
import com.ritim.ritimcraw.data.project2.TimelineProjectBinding
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.FrameRate
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineWire
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * WP 1.5 — the Projects screen's presenter over a REAL repository and
 * binding (temp folders): list model, quick create + numbering, rename /
 * duplicate / delete + undo, read-only and corrupt rows, the quick media
 * badge, the legacy row, the last-opened record, the reader-audio rule, the
 * purge policy and the screen-exit race.
 */
class ProjectsPresenterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val writer = TestWriter()
    private val clock = TestClock(now = 10_000L)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val projectsRoot: File by lazy { File(tmp.root, "projects") }
    private val repo: ProjectRepository by lazy {
        ProjectRepository(projectsRoot, clock, SeqIds(), writer, Dispatchers.IO, appVersion = "test-1")
    }
    private val probe = FakeMediaProbe()
    private val logs = java.util.concurrent.ConcurrentLinkedQueue<String>()

    @Before
    fun gateOpen() = ProjectFile.resetForTest()

    @After
    fun tearDown() {
        scope.cancel()
        ProjectFile.resetForTest()
    }

    private val catalog = object : SourceCatalog {
        override fun uriOf(sourceId: SourceId): String? = "content://lib/$sourceId"
    }

    private fun binding(
        migrate: (suspend () -> LegacyTimelineMigration.Outcome)? = null,
        lastOpenedFile: File? = File(projectsRoot, LastOpenedStore.FILE_NAME),
    ): TimelineProjectBinding {
        val global = File(tmp.newFolder(), "project.json") // absent: a clean install
        return TimelineProjectBinding(
            repo = repo,
            globalFile = global,
            mediaCheck = MediaCheck(probe, Dispatchers.IO),
            scope = scope,
            io = Dispatchers.IO,
            clock = clock,
            debounceMillis = 500,
            delayer = ManualDelayer(),
            log = { m, _ -> logs += m },
            conflictCopyName = { "$it (conflict copy)" },
            lastOpened = LastOpenedStore(lastOpenedFile),
            migrate = migrate ?: { LegacyTimelineMigration.runIfNeeded(global, repo, clock) },
        ).also { it.catalog = catalog }
    }

    private fun presenter(b: TimelineProjectBinding = binding()) = ProjectsPresenter(b, scope)

    private fun waitUntil(what: String, cond: () -> Boolean) = runBlocking {
        withTimeout(10_000) { while (!cond()) delay(10) }
        assertTrue(what, cond())
    }

    private suspend fun ProjectsPresenter.nextEvent(): ProjectsEvent = withTimeout(10_000) { events.first() }

    private fun ProjectsPresenter.projects() = state.value.rows.filterIsInstance<ProjectRow.Project>()

    private fun ProjectsPresenter.names() = projects().map { it.summary.name }

    private fun clip(id: String, src: String, start: Double = 0.0, track: String = "t0") =
        TimelineClip(id, track, src, FrameRange(0.0, 30.0), FrameRange(start, start + 30.0))

    private suspend fun project(name: String, vararg clips: TimelineClip): ProjectId =
        repo.create(name, mapOf("timeline" to TimelineWire.encodeSection(TimelineProject(clips = clips.toList())))).id

    // ------------------------------------------------------------ list

    @Test
    fun an_empty_install_is_the_empty_state() = runBlocking {
        val p = presenter()
        assertEquals(ListPhase.LOADING, p.state.value.phase)
        p.refresh().join()
        assertTrue(p.state.value.isEmpty)
    }

    @Test
    fun rows_are_newest_first_with_name_length_poster_and_conflict_copies() = runBlocking {
        val a = project("Alpha", clip("c1", "srcA", 0.0), clip("c2", "srcB", 30.0))
        project("Beta")
        val copy = repo.duplicate(a, "Alpha (conflict copy)").id
        val p = presenter()
        p.refresh().join()
        assertEquals(listOf("Alpha (conflict copy)", "Beta", "Alpha"), p.names())
        val alpha = p.projects().first { it.summary.id == a }
        assertEquals("srcA", alpha.summary.posterSourceId)
        assertEquals(2_000L, alpha.summary.lengthMs) // 60 frames at 30 fps
        assertEquals(FrameRate(30, 1), alpha.summary.rate)
        // FIND_MEDIA joins the menu once the background quick media check has reported the
        // (fake, missing) sources — it may or may not have landed by now, so it is not pinned here.
        assertEquals(
            listOf(RowAction.RENAME, RowAction.DUPLICATE, RowAction.EXPORT_ARCHIVE, RowAction.DELETE),
            alpha.actions - RowAction.FIND_MEDIA,
        )
        assertTrue(p.projects().any { it.summary.id == copy })
    }

    @Test
    fun a_corrupt_project_is_listed_with_its_path_and_never_opens() = runBlocking {
        val dir = File(projectsRoot, "broken1").apply { mkdirs() }
        File(dir, "project.json").writeText("garbage")
        val p = presenter()
        p.refresh().join()
        val row = p.state.value.rows.single() as ProjectRow.Broken
        assertEquals(ProjectPill.CANNOT_OPEN, row.pill)
        assertTrue(row.projectFile.endsWith("broken1/project.json"))
        p.open(row)
        // nothing is emitted for a broken row; a later valid event arrives first
        p.open(ProjectRow.LegacyTimeline)
        assertEquals(ProjectsEvent.Open(null), p.nextEvent())
        assertEquals("garbage", File(dir, "project.json").readText())
    }

    @Test
    fun a_newer_schema_project_is_read_only_with_no_write_actions() = runBlocking {
        val newer = ProjectRepository(projectsRoot, clock, SeqIds(listOf("future")), writer, Dispatchers.IO, supportedSchemaVersion = 3)
        newer.create("Future")
        val p = presenter()
        p.refresh().join()
        val row = p.projects().single()
        assertTrue(row.summary.readOnly)
        assertEquals(ProjectPill.READ_ONLY, row.pill)
        assertTrue(row.actions.isEmpty())
        // opening it still works (read-only banner is the timeline's job)
        p.open(row)
        assertEquals(ProjectsEvent.Open("future"), p.nextEvent())
    }

    @Test
    fun the_quick_media_check_counts_missing_and_unavailable_without_reading_content() = runBlocking {
        probe.files["content://lib/ok"] = FakeFile(size = 1000)
        probe.unreachable += "content://lib/away"
        project("Media", clip("c1", "ok"), clip("c2", "gone", 30.0), clip("c3", "away", 60.0))
        val p = presenter()
        p.refresh().join()
        waitUntil("health arrives") { p.projects().single().health != null }
        val row = p.projects().single()
        assertEquals(MediaHealth(missing = 1, unavailable = 1), row.health)
        assertEquals(MediaLine.Missing(1, 1), row.mediaLine)
        assertEquals("deep=false reads no content", 0, probe.sampleCalls.get())
    }

    @Test
    fun the_legacy_route_shows_the_old_timeline_row_which_opens_id_less() = runBlocking {
        val b = binding(migrate = { LegacyTimelineMigration.Outcome.Failed("boom", null) })
        project("Existing")
        val p = presenter(b)
        p.refresh().join()
        assertEquals(ProjectRow.LegacyTimeline, p.state.value.rows.first())
        assertEquals(2, p.state.value.rows.size)
        p.open(p.state.value.rows.first())
        assertEquals(ProjectsEvent.Open(null), p.nextEvent())
    }

    // ------------------------------------------------------------ create

    private fun request(name: String, auto: Boolean, project: TimelineProject = TimelineWire.defaultProject()) =
        CreateProjectRequest(name = name, autoNumber = auto, project = project)

    @Test
    fun create_makes_a_numbered_project_and_opens_it_by_id() = runBlocking {
        val p = presenter()
        p.refresh().join()
        assertEquals("İsimsiz proje", p.proposedName("İsimsiz proje"))
        p.create(request("İsimsiz proje", auto = true), "İsimsiz proje").join()
        val first = p.nextEvent() as ProjectsEvent.Open
        // the sheet proposed the SAME name before the list refreshed: re-numbered at write time
        p.create(request("İsimsiz proje", auto = true), "İsimsiz proje").join()
        val second = p.nextEvent() as ProjectsEvent.Open
        assertEquals(setOf("İsimsiz proje", "İsimsiz proje 2"), p.names().toSet())
        assertEquals("İsimsiz proje 3", p.proposedName("İsimsiz proje"))
        val opened = repo.open(ProjectId.of(second.projectId!!))
        assertEquals("İsimsiz proje 2", opened.meta.name)
        val tl = TimelineWire.decodeSection(opened.document.sections["timeline"]!!).project
        assertTrue(tl.clips.isEmpty())
        assertTrue(first.projectId != second.projectId)
        assertFalse(p.state.value.working)
    }

    @Test
    fun create_writes_the_sheets_timeline_in_the_first_revision_and_keeps_a_typed_name() = runBlocking {
        project("Trip")
        val p = presenter()
        p.refresh().join()
        val tl = TimelineWire.defaultProject().let { d ->
            d.copy(
                output = d.output.copy(width = 1080, height = 1920).withRate(FrameRate(30000, 1001)),
                clips = listOf(clip("c1", "srcA", track = "v")),
            )
        }
        p.create(request("Trip", auto = false, project = tl), "İsimsiz proje").join()
        val opened = repo.open(ProjectId.of((p.nextEvent() as ProjectsEvent.Open).projectId!!))
        assertEquals("Trip", opened.meta.name) // names are not unique; a typed name is kept
        assertEquals(1L, opened.meta.revision)
        val back = TimelineWire.decodeSection(opened.document.sections["timeline"]!!).project
        assertEquals(tl, back)
        assertEquals(FrameRate(30000, 1001), back.output.rate)
    }

    // ------------------------------------------------------------ rename

    @Test
    fun rename_validates_and_saves() = runBlocking {
        val id = project("Old")
        val p = presenter()
        p.refresh().join()
        assertEquals(RenameResult.Invalid(ProjectError.InvalidName.Reason.BLANK), p.rename(id, "   "))
        assertEquals(RenameResult.Invalid(ProjectError.InvalidName.Reason.TOO_LONG), p.rename(id, "x".repeat(101)))
        assertEquals(RenameResult.Invalid(ProjectError.InvalidName.Reason.INVALID_CHARACTERS), p.rename(id, "a\uD800b"))
        assertEquals(RenameResult.Unchanged, p.rename(id, "  Old "))
        assertEquals(1L, repo.open(id).meta.revision) // nothing written so far
        assertEquals(RenameResult.Saved, p.rename(id, " Yeni ad "))
        assertEquals("Yeni ad", repo.open(id).meta.name)
        assertEquals(listOf("Yeni ad"), p.names())
    }

    // ------------------------------------------------------------ duplicate

    @Test
    fun duplicate_names_the_copy_and_numbers_further_copies() = runBlocking {
        val id = project("Film", clip("c1", "s1"))
        val p = presenter()
        p.refresh().join()
        p.duplicate(id) { "$it kopyası" }.join()
        p.duplicate(id) { "$it kopyası" }.join()
        assertEquals(setOf("Film", "Film kopyası", "Film kopyası 2"), p.names().toSet())
        val copy = p.projects().first { it.summary.name == "Film kopyası" }
        assertEquals("s1", copy.summary.posterSourceId)
    }

    // ------------------------------------------------------------ delete + undo

    @Test
    fun delete_is_soft_with_an_undo_that_restores() = runBlocking {
        val id = project("Gidecek")
        project("Kalacak")
        val p = presenter()
        p.refresh().join()
        p.delete(id).join()
        assertEquals(ProjectsEvent.Deleted(id, "Gidecek"), p.nextEvent())
        assertEquals(listOf("Kalacak"), p.names())
        assertEquals(listOf(id), repo.listDeleted().map { it.id })
        p.undoDelete(id).join()
        assertEquals(setOf("Gidecek", "Kalacak"), p.names().toSet())
        assertTrue(repo.listDeleted().isEmpty())
    }

    @Test
    fun a_failed_action_is_reported_not_thrown() = runBlocking {
        val p = presenter()
        p.refresh().join()
        p.delete(ProjectId.of("nope")).join()
        assertEquals(ProjectsEvent.Failed(ProjectsAction.DELETE), p.nextEvent())
        assertFalse(p.state.value.working)
    }

    // ------------------------------------------------------------ screen-exit race

    @Test
    fun renaming_right_after_leaving_the_timeline_keeps_the_edit_and_makes_no_conflict_copy() = runBlocking {
        val id = project("Edit")
        val b = binding()
        val p = presenter(b)
        val lease = b.open(id)
        lease.timeline.save(lease.timeline.load().copy(clips = listOf(clip("late-edit", "s9"))))
        b.releaseLater(lease, FlushPoint.SCREEN_EXIT) // not joined: the Projects screen acts at once
        assertEquals(RenameResult.Saved, p.rename(id, "Renamed"))
        val doc = repo.open(id).document
        assertEquals("Renamed", doc.meta.name)
        assertEquals(listOf("late-edit"), TimelineWire.decodeSection(doc.sections["timeline"]!!).project.clips.map { it.id })
        assertEquals(listOf("Renamed"), repo.list().map { (it as com.ritim.ritimcraw.data.project2.ProjectListing.Available).meta.name })
    }

    // ------------------------------------------------------------ last opened + reader audio

    @Test
    fun opening_records_the_last_project_which_id_less_opens_and_readers_follow() = runBlocking {
        val a = project("A")
        val bId = repo.create(
            "B",
            mapOf(
                "timeline" to TimelineWire.encodeSection(TimelineProject()),
                "audio" to TimelineBindingPolicy.audioSection(AudioProject(links = mapOf("s1" to AudioLinkRecord(AudioLinkState.REMOVED)))),
            ),
        ).id
        val b = binding()
        b.awaitMigration()
        val lb = b.open(bId)
        lb.release()
        assertEquals(LastOpened.Project(bId), LastOpenedStore(File(projectsRoot, LastOpenedStore.FILE_NAME)).get())
        // the share flow's id-less open lands in the last opened project
        val idLess = b.open()
        assertEquals(bId.value, idLess.projectId)
        idLess.release()
        assertEquals(AudioLinkState.REMOVED, b.readerAudioStore.load().link("s1").state)

        // deleting the last opened project: readers fall back to ATTACHED
        val p = presenter(b)
        p.refresh().join()
        p.delete(bId).join()
        assertEquals(AudioLinkState.ATTACHED, b.readerAudioStore.load().link("s1").state)
        p.undoDelete(bId).join()
        assertEquals(AudioLinkState.REMOVED, b.readerAudioStore.load().link("s1").state)
        assertNotNull(a)
    }

    @Test
    fun a_new_process_primes_readers_from_the_last_opened_record() = runBlocking {
        val bId = repo.create(
            "B",
            mapOf("audio" to TimelineBindingPolicy.audioSection(AudioProject(links = mapOf("s1" to AudioLinkRecord(AudioLinkState.DETACHED))))),
        ).id
        LastOpenedStore(File(projectsRoot, LastOpenedStore.FILE_NAME)).put(bId)
        val b = binding()
        b.awaitMigration()
        waitUntil("primed") { b.readerAudio != null }
        assertEquals(AudioLinkState.DETACHED, b.readerAudioStore.load().link("s1").state)
    }

    // ------------------------------------------------------------ purge policy

    @Test
    fun app_start_purges_projects_deleted_over_thirty_days_ago_only() = runBlocking {
        val old = project("Eski")
        val recent = project("Yeni")
        val liveOne = project("Canlı")
        clock.now = 1_000_000L
        repo.softDelete(old)
        clock.now = 1_000_000L + 10L * 24 * 60 * 60 * 1000
        repo.softDelete(recent)
        clock.now = 1_000_000L + ProjectsRules.PURGE_AFTER_MS + 5_000L
        val b = binding()
        b.awaitMigration()
        assertFalse(repo.exists(old))
        assertTrue(repo.exists(recent))
        assertTrue(repo.exists(liveOne))
    }

    @Test
    fun a_read_only_process_purges_nothing() = runBlocking {
        val old = project("Eski")
        clock.now = 1_000L
        repo.softDelete(old)
        clock.now = 1_000L + ProjectsRules.PURGE_AFTER_MS * 2
        markProcessReadOnly()
        binding().awaitMigration()
        assertTrue(repo.exists(old))
    }

    private fun markProcessReadOnly() {
        // A newer build's global file makes the whole process read-only (the WP 1.3 gate).
        val f = File(tmp.newFolder(), "project.json")
        f.writeText("""{"version":999}""")
        ProjectFile.open(f, nowMillis = 1L)
        assertTrue(ProjectFile.readOnly)
    }
}
