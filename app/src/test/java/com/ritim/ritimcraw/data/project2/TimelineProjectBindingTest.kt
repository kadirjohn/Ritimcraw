package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.ProjectFile
import com.ritim.ritimcraw.data.audio.AudioClip
import com.ritim.ritimcraw.data.audio.AudioLinkRecord
import com.ritim.ritimcraw.data.audio.AudioLinkState
import com.ritim.ritimcraw.data.audio.AudioProject
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineStore
import com.ritim.ritimcraw.data.timeline.TimelineWire
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * WP 1.3: the timeline bound to a project — start order and the migration
 * race, the default "İsimsiz proje", the flush policy, per-project audio,
 * the manifest bond, R1.10 read-only, the conflict policy and the media
 * check's lifetime.
 */
class TimelineProjectBindingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val writer = TestWriter()
    private val clock = TestClock(now = 5_000L)
    private val delayer = ManualDelayer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val projectsRoot: File by lazy { File(tmp.root, "projects") }
    private val repo: ProjectRepository by lazy {
        ProjectRepository(projectsRoot, clock, SeqIds(), writer, Dispatchers.IO, appVersion = "test-1")
    }
    private val logs = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private val migratedId = ProjectId.of(LegacyTimelineMigration.PROJECT_ID)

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
        global: File,
        check: MediaCheck? = null,
        migrate: (suspend () -> LegacyTimelineMigration.Outcome)? = null,
    ) = TimelineProjectBinding(
        repo = repo,
        globalFile = global,
        mediaCheck = check,
        scope = scope,
        io = Dispatchers.IO,
        clock = clock,
        debounceMillis = 500,
        delayer = delayer,
        log = { m, _ -> logs += m },
        conflictCopyName = { "$it (copy)" },
        migrate = migrate ?: { LegacyTimelineMigration.runIfNeeded(global, repo, clock) },
    ).also { it.catalog = catalog }

    private val legacyText =
        """{"version":2,"sources":[{"id":"src1"}],""" +
            """"timeline":{"version":1,"tracks":[{"id":"v","kind":"VIDEO","index":0},{"id":"a","kind":"AUDIO","index":1}],"clips":[""" +
            """{"id":"c1","trackId":"v","sourceId":"src1","sourceStart":0,"sourceEnd":10,"timelineStart":0,"timelineEnd":10},""" +
            """{"id":"c2","trackId":"v","sourceId":"src1","sourceStart":10,"sourceEnd":20,"timelineStart":10,"timelineEnd":20}],""" +
            """"output":{"width":1920,"height":1080,"fps":30}},""" +
            """"audio":{"version":1,"links":[{"sourceId":"src1","state":"REMOVED"}],"clips":[{"id":"a1","sourceId":"src1","sampleRateHz":48000,"gainDb":-6.5}]}}"""

    private fun global(text: String? = legacyText): File =
        File(tmp.newFolder(), "project.json").also { f -> text?.let { f.writeText(it, Charsets.UTF_8) } }

    private fun sections(id: ProjectId): Map<String, JsonValue> = runBlocking { repo.open(id).document.sections }

    private fun clipIds(id: ProjectId): List<String> =
        TimelineWire.decodeSection(sections(id)["timeline"]!!).project.clips.map { it.id }

    private fun clip(id: String, src: String = "src1", start: Double = 0.0) =
        TimelineClip(id, "v", src, FrameRange(start, start + 5), FrameRange(start, start + 5))

    private fun TimelineProject.plus(c: TimelineClip) = copy(clips = clips + c)

    private fun waitUntil(what: String, cond: () -> Boolean) = runBlocking {
        withTimeout(10_000) { while (!cond()) delay(10) }
        assertTrue(what, cond())
    }

    // ------------------------------------------------------------ start order / race

    @Test
    fun opening_while_the_migration_runs_waits_for_it_and_gets_the_migrated_clips() = runBlocking {
        val g = global()
        val gate = CompletableDeferred<Unit>()
        val b = binding(g) { gate.await(); LegacyTimelineMigration.runIfNeeded(g, repo, clock) }
        b.start() // returns at once
        val opening = scope.async { b.open() }
        delay(150)
        assertFalse("open must wait for the running migration", opening.isCompleted)
        assertFalse("nothing copied yet", repo.exists(migratedId))
        gate.complete(Unit)
        val lease = opening.await()
        assertEquals(LegacyTimelineMigration.PROJECT_ID, lease.projectId)
        assertEquals(listOf("c1", "c2"), lease.timeline.load().clips.map { it.id })
        // R1.7: the audio state travelled with it.
        assertEquals(AudioLinkState.REMOVED, lease.audio.load().link("src1").state)
        assertEquals(-6.5f, lease.audio.load().clips.single().gainDb, 0f)
        assertTrue(b.migrationOutcome.value is LegacyTimelineMigration.Outcome.Migrated)
        assertTrue(logs.any { it.startsWith("legacy timeline migration: Migrated") })
        // Edits go to the project; the legacy file is never written by the bound path.
        val before = g.readText()
        lease.timeline.save(lease.timeline.load().plus(clip("c3", start = 20.0)))
        assertTrue(lease.flush(FlushPoint.SCREEN_EXIT))
        lease.release()
        assertEquals(listOf("c1", "c2", "c3"), clipIds(migratedId))
        assertEquals(before, g.readText())
    }

    @Test
    fun the_migration_runs_once_per_process_and_is_idempotent_across_processes() = runBlocking {
        val g = global()
        val runs = AtomicInteger()
        val b = binding(g) { runs.incrementAndGet(); LegacyTimelineMigration.runIfNeeded(g, repo, clock) }
        b.start(); b.start()
        val l = b.open()
        l.timeline.save(l.timeline.load().plus(clip("mine", start = 30.0)))
        l.release()
        assertEquals(1, runs.get())
        // "Next app start": a new binding, the real migration — already done, the user's edit survives.
        val b2 = binding(g)
        val l2 = b2.open()
        assertTrue(b2.migrationOutcome.value is LegacyTimelineMigration.Outcome.AlreadyDone)
        assertEquals(listOf("c1", "c2", "mine"), l2.timeline.load().clips.map { it.id })
        l2.release()
    }

    @Test
    fun a_failed_or_throwing_migration_never_crashes_and_keeps_the_old_path() = runBlocking {
        val g = global()
        val b = binding(g) { throw IllegalStateException("boom") }
        b.start()
        val lease = b.open()
        assertTrue(b.migrationOutcome.value is LegacyTimelineMigration.Outcome.Failed)
        assertTrue(logs.any { it.contains("boom") })
        assertNull("legacy path", lease.projectId)
        assertEquals(listOf("c1", "c2"), lease.timeline.load().clips.map { it.id })
        assertTrue(lease.timeline.save(lease.timeline.load().plus(clip("c9", start = 40.0))))
        assertEquals(listOf("c1", "c2", "c9"), TimelineStore(g).load().clips.map { it.id })
        assertFalse(repo.exists(migratedId))
        assertEquals(AudioLinkState.REMOVED, lease.audio.load().link("src1").state)
    }

    // ------------------------------------------------------------ the default project

    @Test
    fun without_a_migrated_project_one_unnamed_project_is_made_and_reused() = runBlocking {
        for (g in listOf(global("""{"version":2,"sources":[]}"""), global(null))) {
            val b = binding(g)
            val l = b.open()
            assertEquals(TimelineBindingPolicy.DEFAULT_PROJECT_ID, l.projectId)
            assertEquals(ProjectDocumentCodec.DEFAULT_NAME, repo.open(ProjectId.of(l.projectId!!)).meta.name)
            l.release()
            val again = b.open()
            assertEquals(TimelineBindingPolicy.DEFAULT_PROJECT_ID, again.projectId)
            again.release()
            assertEquals(1, repo.list().size)
        }
        // The user deleted it: a fresh one is made, the deleted one is not touched.
        repo.softDelete(ProjectId.of(TimelineBindingPolicy.DEFAULT_PROJECT_ID))
        val b = binding(global(null))
        val l = b.open()
        assertNotEquals(TimelineBindingPolicy.DEFAULT_PROJECT_ID, l.projectId)
        assertEquals(1, repo.listDeleted().size)
        l.release()
    }

    @Test
    fun an_open_project_is_shared_and_closed_by_its_last_holder() = runBlocking {
        val b = binding(global())
        val a = b.open()
        val c = b.open()
        assertSame(a, c)
        a.release()
        assertEquals(1, b.openLeaseCount())
        c.release()
        assertEquals(0, b.openLeaseCount())
    }

    // ------------------------------------------------------------ flush policy

    @Test
    fun saves_are_coalesced_and_every_flush_point_writes_now() = runBlocking {
        val b = binding(global())
        val lease = b.open()
        val rev0 = repo.open(migratedId).meta.revision

        // 1) edits wait for the debounce ...
        lease.timeline.save(lease.timeline.load().plus(clip("e1", start = 20.0)))
        lease.timeline.save(lease.timeline.load().plus(clip("e2", start = 25.0)))
        delay(100)
        assertEquals(listOf("c1", "c2"), clipIds(migratedId))
        // ... and the debounce writes ONCE, the latest state.
        delayer.fire()
        waitUntil("debounced write") { clipIds(migratedId) == listOf("c1", "c2", "e1", "e2") }
        assertEquals(rev0 + 1, repo.open(migratedId).meta.revision)

        // 2) export start
        lease.timeline.save(lease.timeline.load().plus(clip("x", start = 30.0)))
        assertTrue(lease.flush(FlushPoint.EXPORT_START))
        assertTrue("x" in clipIds(migratedId))

        // 3) app background (every open project)
        lease.timeline.save(lease.timeline.load().plus(clip("bg", start = 35.0)))
        b.flushAll(FlushPoint.APP_BACKGROUND)
        assertTrue("bg" in clipIds(migratedId))

        // 4) screen exit (the composition is gone: the binding's own scope does it)
        lease.timeline.save(lease.timeline.load().plus(clip("exit", start = 40.0)))
        b.releaseLater(lease, FlushPoint.SCREEN_EXIT).join()
        assertTrue("exit" in clipIds(migratedId))
        assertEquals(0, b.openLeaseCount())
    }

    // ------------------------------------------------------------ audio + manifest

    @Test
    fun audio_and_manifest_live_in_the_project_and_the_readers_follow_it() = runBlocking {
        val g = global()
        val b = binding(g)
        val globalAudioBefore = com.ritim.ritimcraw.data.audio.AudioStore(g).load()
        // Readers are primed from the migrated project before any timeline opens.
        b.awaitMigration()
        waitUntil("reader audio primed") { b.readerAudio != null }
        assertEquals(AudioLinkState.REMOVED, b.readerAudioStore.load().link("src1").state)

        val lease = b.open()
        val next = AudioProject(
            links = mapOf("src1" to AudioLinkRecord(AudioLinkState.DETACHED)),
            clips = listOf(AudioClip("a1", "src1", 48000, gainDb = 2f)),
        )
        lease.audio.save(next)
        assertEquals(next, b.readerAudioStore.load())
        lease.timeline.save(lease.timeline.load().plus(clip("n", src = "src2", start = 20.0)))
        assertTrue(lease.flush(FlushPoint.CLOSE))
        lease.release()

        val s = sections(migratedId)
        assertEquals(next, TimelineBindingPolicy.audioOf(s["audio"]))
        assertEquals(globalAudioBefore, com.ritim.ritimcraw.data.audio.AudioStore(g).load()) // global untouched
        val manifest = MediaManifest.fromSection(s[MediaManifest.SECTION])
        assertEquals("content://lib/src1", manifest.fingerprint("src1")!!.uri)
        assertEquals("content://lib/src2", manifest.fingerprint("src2")!!.uri)
        assertTrue(manifest["src1"]!!.inUse)
    }

    @Test
    fun the_open_time_media_check_adopts_ready_baselines() = runBlocking {
        val (io, shutdown) = testIoDispatcher()
        try {
            val probe = FakeMediaProbe()
            probe.files["content://lib/src1"] = FakeFile(size = 4_096, name = "clip.mp4", durationMs = 2_000)
            val b = binding(global(), MediaCheck(probe, io))
            val lease = b.open() as ProjectLease
            lease.mediaJob()!!.join()
            assertEquals(MediaState.READY, lease.mediaStatus.value["src1"]!!.state)
            assertTrue(lease.flush(FlushPoint.CLOSE))
            lease.release()
            val fp = MediaManifest.fromSection(sections(migratedId)[MediaManifest.SECTION]).fingerprint("src1")!!
            assertEquals(4_096L, fp.sizeBytes)
            assertTrue(fp.hasHash)
        } finally {
            shutdown()
        }
    }

    @Test
    fun the_media_check_is_cancelled_when_the_project_closes() = runBlocking {
        val (io, shutdown) = testIoDispatcher()
        try {
            val probe = FakeMediaProbe()
            probe.files["content://lib/src1"] = FakeFile(size = 4_096)
            probe.existsLatencyMs = 20_000
            val b = binding(global(), MediaCheck(probe, io, quickTimeoutMs = 60_000))
            val lease = b.open() as ProjectLease
            waitUntil("probe asked") { probe.existsCalls.get() >= 1 }
            lease.release()
            val job = lease.mediaJob()!!
            waitUntil("check cancelled") { job.isCancelled && job.isCompleted }
            waitUntil("blocked probe call interrupted") { probe.interrupted.get() >= 1 }
            assertNull(MediaManifest.fromSection(sections(migratedId)[MediaManifest.SECTION]).fingerprint("src1"))
        } finally {
            shutdown()
        }
    }

    // ------------------------------------------------------------ R1.10 read-only

    @Test
    fun a_project_from_a_newer_build_is_read_only_with_a_visible_notice() = runBlocking {
        val newer = ProjectRepository(projectsRoot, clock, SeqIds(listOf("future")), writer, Dispatchers.IO, supportedSchemaVersion = 3)
        val id = newer.create("Future", mapOf("timeline" to TimelineWire.encodeSection(TimelineProject(clips = listOf(clip("f1")))))).id
        val file = File(projectsRoot, "future/project.json")
        val bytes = file.readText()
        val b = binding(global())
        val lease = b.open(id)
        assertEquals(ProjectNotice.ReadOnlyNewer, lease.notice.value)
        lease.dismissNotice()
        assertNull(lease.notice.value)
        assertFalse(lease.timeline.save(lease.timeline.load().plus(clip("no", start = 9.0))))
        assertEquals("the refusal is shown again", ProjectNotice.ReadOnlyNewer, lease.notice.value)
        lease.audio.save(AudioProject(links = mapOf("s" to AudioLinkRecord(AudioLinkState.REMOVED))))
        assertTrue(lease.flush(FlushPoint.CLOSE))
        lease.release()
        assertEquals(bytes, file.readText())
    }

    @Test
    fun a_newer_timeline_section_inside_a_project_is_protected() = runBlocking {
        val future = JsonValues.parse("""{"version":3,"tracks":[],"clips":[],"hologram":true}""")
        val id = repo.create("P", mapOf("timeline" to future)).id
        val b = binding(global())
        val lease = b.open(id)
        assertEquals(ProjectNotice.ReadOnlyNewer, lease.notice.value)
        assertFalse(lease.timeline.save(TimelineProject(clips = listOf(clip("x")))))
        lease.release()
        assertEquals(future, sections(id)["timeline"])
    }

    // ------------------------------------------------------------ conflict policy

    @Test
    fun a_revision_conflict_saves_the_editor_state_as_a_copy_and_leaves_the_newer_file_alone() = runBlocking {
        val b = binding(global())
        val lease = b.open()
        // Someone else writes the project (the single-writer rule was broken).
        val external = TimelineWire.encodeSection(TimelineProject(clips = listOf(clip("theirs"))))
        repo.save(migratedId, mapOf("timeline" to external), repo.open(migratedId).meta.revision)

        lease.timeline.save(lease.timeline.load().plus(clip("mine", start = 20.0)))
        assertTrue(lease.flush(FlushPoint.SCREEN_EXIT))

        assertEquals(external, sections(migratedId)["timeline"]) // the newer file is untouched
        val copyId = ProjectId.of(lease.projectId!!)
        assertNotEquals(migratedId, copyId)
        assertEquals(listOf("c1", "c2", "mine"), clipIds(copyId))
        assertEquals(ProjectDocumentCodec.DEFAULT_NAME + " (copy)", repo.open(copyId).meta.name)
        assertEquals(ProjectNotice.ConflictCopy(ProjectDocumentCodec.DEFAULT_NAME + " (copy)"), lease.notice.value)
        // The copy also carries the audio state.
        assertEquals(AudioLinkState.REMOVED, TimelineBindingPolicy.audioOf(sections(copyId)["audio"]).link("src1").state)

        // The editor goes on in the copy.
        lease.timeline.save(lease.timeline.load().plus(clip("later", start = 30.0)))
        assertTrue(lease.flush(FlushPoint.CLOSE))
        lease.release()
        assertEquals(listOf("c1", "c2", "mine", "later"), clipIds(copyId))
        assertEquals(external, sections(migratedId)["timeline"])
    }

    @Test
    fun a_failed_last_flush_keeps_the_lease_and_its_edits_for_the_next_open() = runBlocking {
        val b = binding(global())
        val lease = b.open()
        writer.failWhen = { it.name == "project.json" }
        lease.timeline.save(lease.timeline.load().plus(clip("keep", start = 20.0)))
        lease.release()
        assertEquals(ProjectNotice.SaveFailed, lease.notice.value)
        assertEquals("kept open with its edits", 1, b.openLeaseCount())
        assertEquals(listOf("c1", "c2"), clipIds(migratedId))

        writer.failWhen = null
        val again = b.open()
        assertSame(lease, again)
        assertEquals(listOf("c1", "c2", "keep"), again.timeline.load().clips.map { it.id })
        again.release()
        assertEquals(0, b.openLeaseCount())
        assertEquals(listOf("c1", "c2", "keep"), clipIds(migratedId))
    }

    @Test
    fun the_legacy_path_shows_the_read_only_notice_when_the_process_is_read_only() = runBlocking {
        val g = global()
        ProjectFile.open(File(tmp.newFolder(), "project.json").also { it.writeText("""{"version":99}""") })
        assertTrue(ProjectFile.readOnly)
        val b = binding(g)
        val lease = b.open()
        assertTrue(b.migrationOutcome.value is LegacyTimelineMigration.Outcome.Skipped)
        assertNull(lease.projectId)
        assertEquals(ProjectNotice.ReadOnlyNewer, lease.notice.value)
        lease.dismissNotice()
        assertFalse(lease.timeline.save(TimelineProject()))
        assertNotNull(lease.notice.value)
        assertEquals(listOf("c1", "c2"), TimelineStore(g).load().clips.map { it.id })
        Unit
    }
}
