package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.ProjectFile
import com.ritim.ritimcraw.data.audio.AudioLinkState
import com.ritim.ritimcraw.data.project2.JsonValue.Obj
import com.ritim.ritimcraw.data.project2.JsonValue.Str
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * WP 1.3, owner decision R1.7: the `audio` section is PER PROJECT, so the
 * legacy migration copies it (links AND clips) next to the timeline — same
 * idempotency, same verification, legacy section left in place.
 */
class LegacyAudioMigrationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    fun gateOpen() = ProjectFile.resetForTest()

    @After
    fun gateReset() = ProjectFile.resetForTest()

    private val clock = TestClock(now = 5_000L)
    private val repo: ProjectRepository by lazy {
        ProjectRepository(File(tmp.root, "projects"), clock, SeqIds(), TestWriter(), Dispatchers.IO)
    }
    private val id = ProjectId.of(LegacyTimelineMigration.PROJECT_ID)

    private val audio =
        """{"version":1,"links":[{"sourceId":"src1","state":"REMOVED"},{"sourceId":"src2","state":"DETACHED","futureField":1.50}],""" +
            """"clips":[{"id":"a1","sourceId":"src1","sampleRateHz":48000,"gainDb":-6.5,"fadeInMs":120}],"master":{"gainDb":1.5}}"""
    private val timeline =
        """{"version":1,"tracks":[{"id":"v","kind":"VIDEO","index":0}],"clips":[{"id":"c1","trackId":"v","sourceId":"src1","sourceStart":0,"sourceEnd":10,"timelineStart":0,"timelineEnd":10}],"output":{"width":1920,"height":1080,"fps":30}}"""

    private fun global(text: String) = File(tmp.newFolder(), "project.json").also { it.writeText(text, Charsets.UTF_8) }
    private fun run(f: File) = runBlocking { LegacyTimelineMigration.runIfNeeded(f, repo, clock) }
    private fun projectAudio(): JsonValue? = runBlocking { repo.open(id).document.sections["audio"] }
    private fun marker(f: File) = ((JsonValues.parse(f.readText()) as Obj)["migration"] as Obj)["timelineToProject"] as Obj

    @Test
    fun links_and_clips_are_copied_verbatim_and_the_legacy_section_stays() {
        val f = global("""{"version":2,"timeline":$timeline,"audio":$audio}""")
        val out = run(f)
        assertTrue(out.toString(), out is LegacyTimelineMigration.Outcome.Migrated)
        assertEquals(JsonValues.parse(audio), projectAudio()) // lossless, unknown fields and 1.50 included
        val decoded = TimelineBindingPolicy.audioOf(projectAudio())
        assertEquals(AudioLinkState.REMOVED, decoded.link("src1").state)
        assertEquals(AudioLinkState.DETACHED, decoded.link("src2").state)
        assertEquals(120, decoded.clips.single().fadeInMs)
        // legacy section still there
        assertTrue((JsonValues.parse(f.readText()) as Obj)["audio"] is Obj)
        assertEquals(JsonValue.Num.of(2), marker(f)["audioLinkRows"])
        assertEquals(JsonValue.Num.of(1), marker(f)["audioClipRows"])
        val report = (out as LegacyTimelineMigration.Outcome.Migrated).report
        assertEquals(2, report.audioLinkRows); assertEquals(1, report.audioClipRows)
    }

    @Test
    fun the_audio_copy_is_idempotent() {
        val f = global("""{"version":2,"timeline":$timeline,"audio":$audio}""")
        assertTrue(run(f) is LegacyTimelineMigration.Outcome.Migrated)
        val rev = runBlocking { repo.open(id).meta.revision }
        assertTrue(run(f) is LegacyTimelineMigration.Outcome.AlreadyDone)
        assertEquals(rev, runBlocking { repo.open(id).meta.revision })
        assertEquals(1, runBlocking { repo.list().size })
    }

    @Test
    fun audio_without_timeline_content_is_not_empty_and_still_migrates() {
        val f = global("""{"version":2,"audio":$audio}""")
        val out = run(f)
        assertTrue(out.toString(), out is LegacyTimelineMigration.Outcome.Migrated)
        assertEquals(JsonValues.parse(audio), projectAudio())
        // an empty audio section is nothing to copy
        val g = global("""{"version":2,"audio":{"version":1,"links":[],"clips":[]}}""")
        assertTrue(run(g) is LegacyTimelineMigration.Outcome.EmptyMarked)
    }

    @Test
    fun a_timeline_without_audio_makes_no_audio_section() {
        val f = global("""{"version":2,"timeline":$timeline}""")
        assertTrue(run(f) is LegacyTimelineMigration.Outcome.Migrated)
        assertNull(projectAudio())
        assertEquals(JsonValue.Num.of(0), marker(f)["audioLinkRows"])
    }

    @Test
    fun an_existing_project_with_different_audio_is_never_adopted_or_overwritten() {
        val f = global("""{"version":2,"timeline":$timeline,"audio":$audio}""")
        // A crash-before-marker leftover whose timeline matches but whose audio differs.
        val section = com.ritim.ritimcraw.data.timeline.TimelineWire.encodeSection(
            LegacyTimelineMigration.clearDanglingLinks(
                com.ritim.ritimcraw.data.timeline.TimelineWire.decodeSection(JsonValues.parse(timeline)).project,
            ).first,
        )
        val other = JsonValues.parse("""{"version":1,"links":[],"clips":[]}""")
        runBlocking { repo.createWithId(id, "x", mapOf("timeline" to section, "audio" to other)) }
        val out = run(f)
        assertTrue(out.toString(), out is LegacyTimelineMigration.Outcome.Failed)
        assertTrue((out as LegacyTimelineMigration.Outcome.Failed).reason.contains("audio"))
        assertEquals(other, projectAudio())
        assertFalse((JsonValues.parse(f.readText()) as Obj).fields.containsKey("migration"))
        // and when it matches, it is adopted
        runBlocking { repo.save(id, mapOf("audio" to JsonValues.parse(audio)), repo.open(id).meta.revision) }
        assertTrue(run(f) is LegacyTimelineMigration.Outcome.AdoptedExisting)
        assertEquals(Str("adopted-existing"), marker(f)["status"])
    }
}
