package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineOutput
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineWire
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** WP 1.5 — the pure rules behind the Projects screen (docs/PROJECTS_SCREEN.md). */
class ProjectsRulesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun pid(s: String) = ProjectId.of(s)

    private fun meta(id: String, name: String = id, modified: Long = 1, deleted: Long? = null) =
        ProjectMeta(pid(id), name, 1, modified, 1, deletedAt = deleted)

    private fun live(id: String, modified: Long = 1, deleted: Long? = null, readOnly: Boolean = false) =
        ProjectListing.Available(meta(id, modified = modified, deleted = deleted), readOnly, false)

    private val catalog = object : SourceCatalog {
        override fun uriOf(sourceId: SourceId): String? = "content://lib/$sourceId"
    }

    // ---------------------------------------------------------------- naming

    @Test
    fun numbered_names_skip_taken_ones_case_insensitively() {
        assertEquals("İsimsiz proje", ProjectsRules.numbered("İsimsiz proje", listOf("Başka")))
        assertEquals("İsimsiz proje 2", ProjectsRules.numbered("İsimsiz proje", listOf("İsimsiz proje")))
        assertEquals("Untitled project 3", ProjectsRules.numbered("Untitled project", listOf("untitled PROJECT ", "Untitled project 2")))
        // a gap is reused
        assertEquals("A 2", ProjectsRules.numbered("A", listOf("A", "A 3")))
    }

    @Test
    fun copy_names_use_the_template_and_number_when_taken() {
        val tpl: (String) -> String = { "$it kopyası" }
        assertEquals("Film kopyası", ProjectsRules.copyName("Film", tpl, listOf("Film")))
        assertEquals("Film kopyası 2", ProjectsRules.copyName("Film", tpl, listOf("Film", "Film kopyası")))
        // a very long name is cut so the copy is still a valid name
        val long = "x".repeat(ProjectNames.MAX_CODE_POINTS)
        val copy = ProjectsRules.copyName(long, tpl, emptyList())
        assertEquals(ProjectNames.normalize(copy), copy)
        assertTrue(copy.endsWith(" kopyası"))
        // never splits a surrogate pair
        val emoji = "🎬".repeat(ProjectNames.MAX_CODE_POINTS)
        ProjectNames.normalize(ProjectsRules.copyName(emoji, tpl, emptyList()))
    }

    // ---------------------------------------------------------------- badges

    @Test
    fun media_health_counts_hard_and_soft_problems_separately() {
        val h = MediaHealth.of(
            mapOf(
                "a" to MediaStatus(MediaState.NOT_FOUND),
                "b" to MediaStatus(MediaState.ACCESS_REQUIRED),
                "c" to MediaStatus(MediaState.DIFFERENT_FILE),
                "d" to MediaStatus(MediaState.TEMPORARILY_UNAVAILABLE),
                "e" to MediaStatus(MediaState.READY),
                "f" to MediaStatus.Checking,
            ),
        )
        assertEquals(MediaHealth(missing = 3, unavailable = 1), h)
        assertEquals(MediaLine.Missing(3, 1), ProjectsRules.mediaLine(h))
        assertEquals(MediaLine.Unavailable(2), ProjectsRules.mediaLine(MediaHealth(0, 2)))
        assertNull(ProjectsRules.mediaLine(MediaHealth.Ok))
        assertNull(ProjectsRules.mediaLine(null))
    }

    @Test
    fun corrupt_wins_over_read_only_and_a_writable_project_has_no_pill() {
        assertEquals(ProjectPill.CANNOT_OPEN, ProjectsRules.pill(corrupt = true, readOnly = true))
        assertEquals(ProjectPill.READ_ONLY, ProjectsRules.pill(corrupt = false, readOnly = true))
        assertNull(ProjectsRules.pill(corrupt = false, readOnly = false))
    }

    @Test
    fun purge_cutoff_is_thirty_days_and_sorting_is_newest_first() {
        assertEquals(1_000L * 24 * 60 * 60 * 30, ProjectsRules.PURGE_AFTER_MS / 1000 * 1000)
        assertEquals(100L - ProjectsRules.PURGE_AFTER_MS, ProjectsRules.purgeCutoff(100L))
        val sorted = ProjectsRules.sort(listOf(live("b", 5), live("c", 9), live("a", 5)))
        assertEquals(listOf("c", "a", "b"), sorted.map { it.id.value })
    }

    @Test
    fun fps_text_is_exact_and_short() {
        assertEquals("30", ProjectsRules.fpsText(com.ritim.ritimcraw.data.timeline.FrameRate(30, 1)))
        assertEquals("29.97", ProjectsRules.fpsText(com.ritim.ritimcraw.data.timeline.FrameRate.NTSC_29_97))
        assertEquals("23.976", ProjectsRules.fpsText(com.ritim.ritimcraw.data.timeline.FrameRate.NTSC_23_976))
        assertEquals("25", ProjectsRules.fpsText(com.ritim.ritimcraw.data.timeline.FrameRate(50, 2)))
    }

    // ---------------------------------------------------------------- summary

    private fun clip(id: String, track: String, src: String?, start: Double, end: Double) =
        TimelineClip(id, track, src, FrameRange(0.0, end - start), FrameRange(start, end))

    private fun doc(listing: ProjectListing.Available, sections: Map<String, JsonValue>) =
        ProjectDocument(listing.meta, sections)

    @Test
    fun summary_takes_the_first_video_clip_as_poster_and_the_length_at_the_project_rate() {
        val tl = TimelineProject(
            output = TimelineOutput(fps = 30, fpsNum = 30000, fpsDen = 1001),
            clips = listOf(
                clip("late", "t0", "srcLate", 50.0, 80.0),
                clip("audio", "t1", "srcAudio", 0.0, 300.0),
                clip("first", "t0", "srcFirst", 10.0, 40.0),
                clip("text", "t2", null, 0.0, 5.0),
            ),
        )
        val l = live("p1", modified = 77)
        val s = ProjectsRules.summarize(l, doc(l, mapOf("timeline" to TimelineWire.encodeSection(tl))), catalog)
        assertEquals("srcFirst", s.posterSourceId)
        assertEquals(300.0, s.lengthFrames, 0.0)
        // 300 frames at 30000/1001 = 10.01 s
        assertEquals(10_010L, s.lengthMs)
        assertEquals(77L, s.modifiedAt)
        assertEquals(setOf("srcLate", "srcAudio", "srcFirst"), s.mediaRequests.map { it.sourceId }.toSet())
        assertEquals("content://lib/srcFirst", s.mediaRequests.first { it.sourceId == "srcFirst" }.uri)
        assertFalse(s.readOnly)
        assertFalse(s.timelineUnreadable)
    }

    @Test
    fun an_empty_or_missing_timeline_is_length_zero_without_poster() {
        val l = live("p1")
        val empty = ProjectsRules.summarize(l, doc(l, emptyMap()), catalog)
        assertEquals(0L, empty.lengthMs)
        assertNull(empty.posterSourceId)
        assertTrue(empty.mediaRequests.isEmpty())
        assertEquals(30, empty.rate.num)
    }

    @Test
    fun a_damaged_timeline_section_is_reported_never_thrown() {
        val l = live("p1")
        val s = ProjectsRules.summarize(l, doc(l, mapOf("timeline" to JsonValue.Str("not a timeline"))), catalog)
        assertTrue(s.timelineUnreadable)
        assertNull(s.posterSourceId)
        assertTrue(s.mediaRequests.isEmpty())
    }

    @Test
    fun a_newer_timeline_section_or_project_is_read_only() {
        val l = live("p1")
        val future = JsonValues.parse("""{"version":99,"tracks":[],"clips":[]}""")
        assertTrue(ProjectsRules.summarize(l, doc(l, mapOf("timeline" to future)), catalog).readOnly)
        val ro = live("p2", readOnly = true)
        assertTrue(ProjectsRules.summarize(ro, doc(ro, emptyMap()), catalog).readOnly)
    }

    // ---------------------------------------------------------------- reader audio

    @Test
    fun readers_follow_the_last_opened_live_project_else_the_pre_1_5_project_else_none() {
        val migrated = LegacyTimelineMigration.PROJECT_ID
        val def = TimelineBindingPolicy.DEFAULT_PROJECT_ID
        val all = listOf(live("p7", 90), live(migrated, 1), live(def, 2))
        assertEquals(pid("p7"), ProjectsRules.readerAudioProject(LastOpened.Project(pid("p7")), all))
        // never recorded (first start after the update): the project every id-less open went to
        assertEquals(pid(migrated), ProjectsRules.readerAudioProject(LastOpened.Never, all))
        assertEquals(pid(def), ProjectsRules.readerAudioProject(LastOpened.Never, listOf(live("p7"), live(def))))
        assertNull(ProjectsRules.readerAudioProject(LastOpened.Never, listOf(live("p7"))))
        // the last opened one was deleted / is gone: ATTACHED (null), never another project
        assertNull(ProjectsRules.readerAudioProject(LastOpened.Project(pid("p7")), listOf(live("p7", deleted = 5), live(migrated))))
        assertNull(ProjectsRules.readerAudioProject(LastOpened.Project(pid("gone")), all))
    }

    @Test
    fun id_less_open_prefers_the_last_opened_live_project() {
        val migrated = LegacyTimelineMigration.PROJECT_ID
        val listings = listOf(live("p7", 90), live(migrated, 1))
        assertEquals(
            TimelineBindingPolicy.DefaultChoice.Open(pid("p7")),
            TimelineBindingPolicy.chooseDefault(listings, lastOpened = pid("p7")),
        )
        // a deleted last-opened project falls back to the WP 1.3 order
        assertEquals(
            TimelineBindingPolicy.DefaultChoice.Open(pid(migrated)),
            TimelineBindingPolicy.chooseDefault(listOf(live("p7", 90, deleted = 91), live(migrated, 1)), lastOpened = pid("p7")),
        )
    }

    // ---------------------------------------------------------------- last-opened store

    @Test
    fun last_opened_store_round_trips_and_tolerates_damage() {
        val f = File(tmp.root, "projects/${LastOpenedStore.FILE_NAME}")
        assertEquals(LastOpened.Never, LastOpenedStore(f).get())
        LastOpenedStore(f).put(pid("p3"))
        assertEquals(LastOpened.Project(pid("p3")), LastOpenedStore(f).get())
        f.writeText("{garbage")
        assertEquals(LastOpened.Never, LastOpenedStore(f).get())
        f.writeText("""{"version":1,"projectId":"../evil"}""")
        assertEquals(LastOpened.Never, LastOpenedStore(f).get())
        // the store never makes the folder scan see a project
        kotlinx.coroutines.runBlocking {
            assertTrue(ProjectRepository(File(tmp.root, "projects")).list().isEmpty())
        }
    }
}
