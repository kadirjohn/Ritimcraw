package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.ProjectFile
import com.ritim.ritimcraw.data.StrictJson
import com.ritim.ritimcraw.data.project2.JsonValue.Arr
import com.ritim.ritimcraw.data.project2.JsonValue.Num
import com.ritim.ritimcraw.data.project2.JsonValue.Obj
import com.ritim.ritimcraw.data.project2.JsonValue.Str
import com.ritim.ritimcraw.data.timeline.QuarantineSlot
import com.ritim.ritimcraw.data.timeline.TimelineIssueCode
import com.ritim.ritimcraw.data.timeline.TimelineStore
import com.ritim.ritimcraw.data.timeline.TimelineWire
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * WP 1.2: the legacy timeline -> "İsimsiz proje" migration. Inputs are the
 * real (anonymised) WP 0.2 fixtures; the properties under test are the ones
 * that protect user data: idempotent, verified, marked, legacy file kept,
 * nothing lost, nothing resurrected.
 */
class LegacyTimelineMigrationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    fun gateOpen() = ProjectFile.resetForTest()

    @After
    fun gateReset() = ProjectFile.resetForTest()

    private val writer = TestWriter()
    private val clock = TestClock(now = 5_000L)
    private val projectsRoot: File by lazy { File(tmp.root, "projects") }
    private val repo: ProjectRepository by lazy {
        ProjectRepository(projectsRoot, clock, SeqIds(), writer, Dispatchers.IO, appVersion = "test-1")
    }
    private val id = ProjectId.of(LegacyTimelineMigration.PROJECT_ID)

    private fun fixture(name: String): String =
        (javaClass.classLoader!!.getResourceAsStream("fixtures/project/$name") ?: error("fixture missing: $name"))
            .use { String(it.readBytes(), Charsets.UTF_8) }

    private fun global(text: String): File =
        File(tmp.newFolder(), "project.json").also { it.writeText(text, Charsets.UTF_8) }

    private fun install(name: String): File = global(fixture(name))

    private fun run(f: File, afterCreate: suspend (ProjectId) -> Unit = {}) =
        runBlocking { LegacyTimelineMigration.runIfNeeded(f, repo, clock, afterCreate) }

    private fun root(f: File): Obj = JsonValues.parse(f.readText(Charsets.UTF_8)) as Obj

    private fun projectTimeline(): JsonValue? = runBlocking { repo.open(id).document.sections["timeline"] }

    private fun marker(f: File): Obj = ((root(f)["migration"] as Obj)["timelineToProject"]) as Obj

    private val device = "device_project_anonymised_escaped.json"

    /** Value-level comparison: other sections go through the stores' Double-based merge (1.0 -> 1), as for any store write. */
    private fun sem(v: JsonValue?): Any? = v?.let { TimelineWire.toLegacy(it) }

    // ------------------------------------------------------------ the real file

    @Test
    fun the_real_device_file_migrates_into_a_named_stable_project() {
        val f = install(device)
        val out = run(f)

        assertTrue(out.toString(), out is LegacyTimelineMigration.Outcome.Migrated)
        out as LegacyTimelineMigration.Outcome.Migrated
        assertEquals("migrated-legacy-timeline", out.projectId.value)

        val opened = runBlocking { repo.open(id) }
        assertEquals("İsimsiz proje", opened.meta.name)
        assertEquals(1L, opened.meta.revision)
        assertEquals(2, opened.meta.schemaVersion)
        assertFalse(opened.readOnly)

        val legacy = TimelineStore.parseTimeline(f.readText())
        val migrated = TimelineWire.decodeSection(opened.document.sections.getValue("timeline"))
        assertNull(migrated.readOnly)
        assertEquals(2, migrated.project.tracks.size)
        assertEquals(legacy.clips.size, migrated.project.clips.size)
        assertEquals(5, migrated.project.clips.size)
        // Content equality, clip by clip: only the dangling link differs.
        for ((a, b) in legacy.clips.zip(migrated.project.clips)) {
            assertEquals(a.copy(linkedAudioId = null, extras = emptyMap()), b.copy(linkedAudioId = null, extras = emptyMap()))
        }
        assertEquals(legacy.output, migrated.project.output)
        assertEquals(legacy.tracks, migrated.project.tracks)
        assertAllJsonStrict(projectsRoot)
    }

    @Test
    fun the_dangling_link_is_cleared_reported_and_its_old_value_kept() {
        val f = install(device)
        val legacy = TimelineStore.parseTimeline(f.readText())
        val dangling = TimelineWire.danglingLinks(legacy).single()

        val out = run(f) as LegacyTimelineMigration.Outcome.Migrated
        assertEquals(listOf(dangling), out.report.clearedDanglingLinks)
        assertTrue(out.report.issues.any { it.code == TimelineIssueCode.DANGLING_LINK_CLEARED && it.subject == dangling.first })

        val migrated = TimelineWire.decodeSection(projectTimeline()!!).project
        val clip = migrated.clip(dangling.first)!!
        assertNull(clip.linkedAudioId)
        assertEquals(Str(dangling.second), clip.extras["droppedLinkedAudioId"])
        // The two links that DO resolve are untouched.
        assertEquals(2, migrated.clips.count { it.linkedAudioId != null })
        // The migrated project has no dangling link left.
        assertTrue(TimelineWire.danglingLinks(migrated).isEmpty())
    }

    @Test
    fun orphans_are_reported_not_fixed_and_stay_in_the_legacy_file() {
        val f = install(device)
        val before = root(f)
        val out = run(f) as LegacyTimelineMigration.Outcome.Migrated
        assertEquals(18, out.report.orphanMetadataSources.size) // inventory §6
        assertEquals(4, out.report.orphanExportIds.size)
        assertEquals(0, out.report.clipsWithoutLibrarySource.size)
        val after = root(f)
        assertEquals(sem(before["metadata"]), sem(after["metadata"]))
        assertEquals(sem(before["exports"]), sem(after["exports"]))
        val m = marker(f)
        assertEquals(Num("18"), m["orphanMetadata"]); assertEquals(Num("4"), m["orphanExports"])
        assertEquals(Num("1"), m["danglingLinksCleared"])
    }

    @Test
    fun the_legacy_file_keeps_every_section_and_only_gains_the_marker() {
        for (name in listOf(device, "device_project_anonymised.json", "timeline_v1_multi_clip_captions.json", "timeline_v1_linked_audio.json")) {
            val f = install(name)
            val before = root(f)
            val fresh = ProjectRepository(File(tmp.newFolder(), "projects"), clock, SeqIds(), writer, Dispatchers.IO, appVersion = "test-1")
            val out = runBlocking { LegacyTimelineMigration.runIfNeeded(f, fresh, clock) }
            assertTrue("$name: $out", out is LegacyTimelineMigration.Outcome.Migrated)
            val after = root(f)
            assertEquals("$name keys", before.fields.keys + "migration", after.fields.keys)
            for ((k, v) in before.fields) assertEquals("$name section $k", sem(v), sem(after[k]))
            assertTrue("$name strict JSON", StrictJson.isValid(f.readText()))
            val m = marker(f)
            assertEquals(Str("migrated"), m["status"])
            assertEquals(Str("migrated-legacy-timeline"), m["projectId"])
            assertTrue(m["migratedAt"] is Num)
            assertEquals(Num("1"), m["sourceTimelineVersion"])
            assertEquals(Num("2"), m["sourceFileVersion"])
        }
    }

    // -------------------------------------------------------------- idempotence

    @Test
    fun a_second_run_changes_nothing_at_all() {
        val f = install(device)
        run(f)
        val globalBytes = f.readText()
        val projectBytes = File(File(projectsRoot, id.value), "project.json").readText()
        val listing = projectsRoot.walkTopDown().filter { it.isFile }.map { it.relativeTo(projectsRoot).path to it.length() }.toSortedSet(compareBy { it.first })

        val again = run(f)
        assertEquals(LegacyTimelineMigration.Outcome.AlreadyDone("migrated-legacy-timeline"), again)
        assertEquals(globalBytes, f.readText())
        assertEquals(projectBytes, File(File(projectsRoot, id.value), "project.json").readText())
        assertEquals(listing.toList(), projectsRoot.walkTopDown().filter { it.isFile }.map { it.relativeTo(projectsRoot).path to it.length() }.toSortedSet(compareBy { it.first }).toList())
        assertEquals(1, runBlocking { repo.list() }.size)
    }

    @Test
    fun many_runs_in_a_row_and_in_parallel_still_make_one_project() {
        val f = install(device)
        val outcomes = (1..6).map { Thread { run(f) } }.onEach { it.start() }.onEach { it.join() }
        assertEquals(6, outcomes.size)
        assertEquals(1, runBlocking { repo.list() }.size)
        assertTrue(run(f) is LegacyTimelineMigration.Outcome.AlreadyDone)
        assertEquals(1L, runBlocking { repo.open(id).meta.revision })
        assertTrue(StrictJson.isValid(f.readText()))
    }

    @Test
    fun a_project_the_user_deleted_is_never_resurrected() {
        val f = install(device)
        run(f)
        runBlocking { repo.softDelete(id) }
        assertTrue(run(f) is LegacyTimelineMigration.Outcome.AlreadyDone)
        assertEquals(0, runBlocking { repo.list() }.size)
        runBlocking { repo.purgeDeleted() }
        assertTrue(run(f) is LegacyTimelineMigration.Outcome.AlreadyDone)
        assertFalse(runBlocking { repo.exists(id) })
    }

    @Test
    fun user_edits_to_the_migrated_project_survive_a_later_run() {
        val f = install(device)
        run(f)
        runBlocking { repo.save(id, mapOf("timeline" to Obj(mapOf("version" to Num.of(2)))), 1) }
        val bytes = File(File(projectsRoot, id.value), "project.json").readText()
        run(f)
        assertEquals(bytes, File(File(projectsRoot, id.value), "project.json").readText())
    }

    // ------------------------------------------------------------- empty timelines

    @Test
    fun an_empty_timeline_creates_no_project_but_is_marked() {
        for (name in listOf("timeline_v1_empty.json", "project_v2_library_only_no_timeline.json")) {
            val f = install(name)
            val before = root(f)
            val out = run(f)
            assertTrue("$name: $out", out is LegacyTimelineMigration.Outcome.EmptyMarked)
            assertFalse(name, runBlocking { repo.exists(id) })
            assertFalse(name, projectsRoot.exists() && projectsRoot.listFiles()?.isNotEmpty() == true)
            assertEquals(Str("empty"), marker(f)["status"])
            assertNull(marker(f)["projectId"])
            for ((k, v) in before.fields) assertEquals("$name $k", sem(v), sem(root(f)[k]))
            assertTrue(run(f) is LegacyTimelineMigration.Outcome.AlreadyDone)
        }
    }

    @Test
    fun a_timeline_with_only_custom_settings_still_migrates() {
        val f = global("""{"version":2,"timeline":{"version":1,"tracks":[{"id":"v","kind":"VIDEO","index":0},{"id":"a","kind":"AUDIO","index":1}],"clips":[],"output":{"width":3840,"height":2160,"fps":24}}}""")
        assertTrue(run(f) is LegacyTimelineMigration.Outcome.Migrated)
    }

    // ----------------------------------------------------- failure never hurts the legacy file

    @Test
    fun a_failed_verification_rolls_the_copy_back_marks_nothing_and_leaves_the_old_file_alone() {
        val f = install(device)
        val before = f.readText()
        val out = run(f) { pid ->
            // Corrupt the project right after it was written: same size class, different content.
            val pf = File(File(projectsRoot, pid.value), "project.json")
            pf.writeText(pf.readText().replaceFirst("c-csfjxv6f3csfj", "c-tampered"))
        }
        assertTrue(out.toString(), out is LegacyTimelineMigration.Outcome.Failed)
        assertEquals(before, f.readText())
        assertFalse("rolled back", runBlocking { repo.exists(id) })
        // Nothing is stuck: the next, healthy run migrates.
        assertTrue(run(f) is LegacyTimelineMigration.Outcome.Migrated)
        assertNotNull(marker(f))
    }

    @Test
    fun an_unreadable_copy_after_the_write_also_fails_cleanly() {
        val f = install(device)
        val before = f.readText()
        val out = run(f) { pid -> File(File(projectsRoot, pid.value), "project.json").writeText("{ torn") }
        assertTrue(out.toString(), out is LegacyTimelineMigration.Outcome.Failed)
        assertEquals(before, f.readText())
        assertNull(root(f)["migration"])
    }

    @Test
    fun a_disk_failure_while_writing_the_project_leaves_no_project_and_no_marker() {
        val f = install(device)
        val before = f.readText()
        writer.failWhen = { it.name == "project.json" }
        val out = run(f)
        writer.failWhen = null
        assertTrue(out.toString(), out is LegacyTimelineMigration.Outcome.Failed)
        assertEquals(before, f.readText())
        assertFalse(runBlocking { repo.exists(id) })
        assertFalse(File(projectsRoot, id.value).exists())
        assertTrue(run(f) is LegacyTimelineMigration.Outcome.Migrated)
    }

    @Test
    fun a_crash_before_the_marker_is_healed_by_adopting_the_identical_project() {
        val f = install(device)
        val first = run(f) as LegacyTimelineMigration.Outcome.Migrated
        // Simulate "crash before the marker": strip it.
        val stripped = root(f).fields.filterKeys { it != "migration" }
        f.writeText(JsonValues.render(Obj(stripped)))
        val projectBytes = File(File(projectsRoot, id.value), "project.json").readText()

        val second = run(f)
        assertTrue(second.toString(), second is LegacyTimelineMigration.Outcome.AdoptedExisting)
        assertEquals(first.report.clipCount, (second as LegacyTimelineMigration.Outcome.AdoptedExisting).report.clipCount)
        assertEquals(projectBytes, File(File(projectsRoot, id.value), "project.json").readText())
        assertEquals(Str("adopted-existing"), marker(f)["status"])
        assertTrue(run(f) is LegacyTimelineMigration.Outcome.AlreadyDone)
    }

    @Test
    fun a_different_project_under_the_migration_id_is_never_overwritten() {
        val f = install(device)
        runBlocking { repo.createWithId(id, "Başkasının projesi", mapOf("timeline" to Obj(mapOf("version" to Num.of(2))))) }
        val theirs = File(File(projectsRoot, id.value), "project.json").readText()
        val before = f.readText()

        val out = run(f)
        assertTrue(out.toString(), out is LegacyTimelineMigration.Outcome.Failed)
        assertEquals(theirs, File(File(projectsRoot, id.value), "project.json").readText())
        assertEquals(before, f.readText())
    }

    // -------------------------------------------------------- skipped, never forced

    @Test
    fun a_newer_global_file_is_not_touched_and_not_migrated() {
        val text = """{"version":99,"timeline":{"version":1,"tracks":[],"clips":[]}}"""
        val f = global(text)
        assertEquals(ProjectFile.Outcome.TooNew(99), ProjectFile.open(f))
        assertTrue(run(f) is LegacyTimelineMigration.Outcome.Skipped)
        assertEquals(text, f.readText())
        assertFalse(runBlocking { repo.exists(id) })
        ProjectFile.resetForTest()
        // Even without the process gate, a version above ours is skipped.
        assertTrue(run(f) is LegacyTimelineMigration.Outcome.Skipped)
        assertEquals(text, f.readText())
    }

    @Test
    fun a_newer_timeline_schema_or_a_damaged_container_is_skipped_unmarked() {
        for (text in listOf(
            """{"version":2,"timeline":{"version":9,"tracks":[],"clips":[],"output":{}}}""",
            """{"version":2,"timeline":{"version":2,"tracks":{},"clips":[]}}""",
            """{"version":2,"timeline":"nope"}""",
        )) {
            val f = global(text)
            val out = run(f)
            assertTrue("$text -> $out", out is LegacyTimelineMigration.Outcome.Skipped)
            assertEquals(text, f.readText())
            assertFalse(runBlocking { repo.exists(id) })
        }
    }

    @Test
    fun a_missing_or_unparseable_global_file_is_skipped_and_never_created_or_changed() {
        val missing = File(tmp.newFolder("none"), "project.json")
        assertTrue(run(missing) is LegacyTimelineMigration.Outcome.Skipped)
        assertFalse(missing.exists())
        val torn = global("{ not json")
        assertTrue(run(torn) is LegacyTimelineMigration.Outcome.Skipped)
        assertEquals("{ not json", torn.readText())
        assertFalse(projectsRoot.exists())
    }

    // ------------------------------------------------ nothing the app cannot read is lost

    private val trackV = """{"id":"v","kind":"VIDEO","index":0}"""
    private fun clip(id: String, track: String = "v", tail: String = "") =
        """{"id":"$id","trackId":"$track","sourceId":"src1","sourceStart":0,"sourceEnd":10,"timelineStart":0,"timelineEnd":10$tail}"""

    @Test
    fun unknown_tracks_damaged_rows_and_unknown_fields_travel_into_the_project_verbatim() {
        val still = """{"id":"s","kind":"STILL","index":1,"z":[1,2.50]}"""
        val bad = """{"id":"bad","trackId":"v","sourceId":"src1","sourceStart":10,"sourceEnd":5,"timelineStart":10,"timelineEnd":5}"""
        val onStill = clip("onStill", track = "s")
        val c1 = clip("c1", tail = ",\"grade\":{\"v2\":2,\"x\":1.0},\"transform\":{\"r\":90},\"kind\":\"IMAGE\",\"futureClip\":[null]")
        val text = """{"version":2,"sources":[{"id":"src1"}],"timeline":{"version":2,"tracks":[$trackV,$still],""" +
            """"clips":[$c1,$bad,$onStill],""" +
            """"output":{"width":1280,"height":720,"fps":29.97,"extraOut":1},"projectEnd":99,"futureSection":{"k":"v"}}}"""
        val f = global(text)
        val out = run(f)
        assertTrue(out.toString(), out is LegacyTimelineMigration.Outcome.Migrated)

        val sec = projectTimeline() as Obj
        val clips = (sec["clips"] as Arr).items
        val tracks = (sec["tracks"] as Arr).items
        assertTrue(JsonValues.parse(still) in tracks)
        assertTrue(JsonValues.parse(bad) in clips)
        assertTrue(JsonValues.parse(onStill) in clips)
        val migratedC1 = clips.map { it as Obj }.first { it["id"] == Str("c1") }
        assertEquals(JsonValues.parse("""{"v2":2,"x":1.0}"""), migratedC1["grade"])
        assertEquals(JsonValues.parse("[null]"), migratedC1["futureClip"])
        assertEquals(Str("IMAGE"), migratedC1["kind"])
        assertEquals(JsonValues.parse("""{"k":"v"}"""), sec["futureSection"])
        val output = sec["output"] as Obj
        assertEquals(Num("1"), output["extraOut"])
        assertEquals(Num("30000"), output["fpsNum"]); assertEquals(Num("1001"), output["fpsDen"])

        val m = marker(f)
        assertEquals(Num("2"), m["quarantinedRows"])
        assertEquals(Num("1"), m["unknownTracks"])
        // The quarantined rows are also in the report.
        val back = TimelineWire.decodeSection(sec).project
        assertEquals(2, back.quarantined.count { it.slot == QuarantineSlot.CLIP })
        assertEquals(1, back.unknownTracks.size)
    }

    @Test
    fun a_clip_whose_source_left_the_library_is_reported() {
        val text = """{"version":2,"sources":[{"id":"other"}],"metadata":{"version":1,"ghost":{}},"exports":[{"id":"e1","sourceId":"ghost"},{"id":"e2","sourceId":"timeline"}],""" +
            """"timeline":{"version":1,"tracks":[$trackV],"clips":[${clip("c1")}],"output":{"width":1920,"height":1080,"fps":30}}}"""
        val out = run(global(text)) as LegacyTimelineMigration.Outcome.Migrated
        assertEquals(listOf("c1"), out.report.clipsWithoutLibrarySource)
        assertEquals(listOf("ghost"), out.report.orphanMetadataSources)
        assertEquals(listOf("e1"), out.report.orphanExportIds) // a timeline export row is not an orphan
    }

    @Test
    fun the_pure_plan_is_deterministic_and_does_not_touch_its_input() {
        val root = JsonValues.parse(fixture(device)) as Obj
        val snapshot = JsonValues.parse(JsonValues.render(root))
        val a = LegacyTimelineMigration.plan(root) as LegacyTimelineMigration.Plan.Migrate
        val b = LegacyTimelineMigration.plan(root) as LegacyTimelineMigration.Plan.Migrate
        assertEquals(a.project, b.project)
        assertEquals(a.report, b.report)
        assertEquals(snapshot, root)
    }

    // ------------------------------------------------------------ repository additions

    @Test
    fun createWithId_never_overwrites_and_reuses_only_an_empty_leftover_folder() = runBlocking {
        val pid = ProjectId.of("fixed-1")
        val m = repo.createWithId(pid, "A", mapOf("s" to Num.of(1)))
        assertEquals(1L, m.revision)
        try {
            repo.createWithId(pid, "B")
            org.junit.Assert.fail("must refuse")
        } catch (e: ProjectError.AlreadyExists) {
            assertEquals(pid, e.id)
        }
        assertEquals("A", repo.open(pid).meta.name)

        // A crash before the first write leaves only a stray temp file: the id is still usable.
        val stale = File(File(projectsRoot, "fixed-2"), "project.json.tmp").also { it.parentFile.mkdirs(); it.writeText("half") }
        assertTrue(stale.exists())
        repo.createWithId(ProjectId.of("fixed-2"), "C")
        assertEquals("C", repo.open(ProjectId.of("fixed-2")).meta.name)
        // A soft-deleted project still occupies its id.
        repo.softDelete(pid)
        try {
            repo.createWithId(pid, "D")
            org.junit.Assert.fail("must refuse")
        } catch (e: ProjectError.AlreadyExists) { /* ok */ }
        assertAllJsonStrict(projectsRoot)
    }

    @Test
    fun discardUnedited_only_removes_a_project_nothing_has_touched() = runBlocking {
        val a = repo.createWithId(ProjectId.of("d1"), "A")
        assertTrue(repo.discardUnedited(a.id))
        assertFalse(repo.exists(a.id))
        val b = repo.createWithId(ProjectId.of("d2"), "B")
        repo.rename(b.id, "B2")
        assertFalse("edited projects are never discarded", repo.discardUnedited(b.id))
        assertTrue(repo.exists(b.id))
        assertFalse(repo.discardUnedited(ProjectId.of("nope")))
    }
}
