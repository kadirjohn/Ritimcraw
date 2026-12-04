package com.ritim.ritimcraw.data

import com.ritim.ritimcraw.data.audio.AudioLinkState
import com.ritim.ritimcraw.data.audio.AudioStore
import com.ritim.ritimcraw.data.metadata.MetadataStore
import com.ritim.ritimcraw.data.timeline.FrameRate
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineStore
import com.ritim.ritimcraw.data.timeline.TrackKind
import com.ritim.ritimcraw.export.ExportStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Faz 0 / WP 0.2 (docs/TIMELINE_REFRESH_PLAN.md): the project.json FIXTURE
 * LOADER. Every file under `fixtures/project/` goes through the parsers the
 * app uses today (the [ProjectFile] gate, [TimelineStore]'s parse path and
 * the per-section stores) and the expected counts are asserted, so the
 * Faz 1 migration (WP 1.2) starts from files that are proven to load.
 *
 * Fixtures:
 *  - `device_project_anonymised.json` — a real device file, anonymised
 *    (ids, file names, URIs, LUT/gyro names replaced; structure, field
 *    names, number distribution and section order kept). It is byte-for-byte
 *    what the app wrote BEFORE WP 1.0, including 20 RAW control characters
 *    inside string values (kept as the legacy file the lenient reader must
 *    still open; see [quote_escapes_control_characters_since_wp_1_0]).
 *  - `device_project_anonymised_escaped.json` — the same file with only
 *    those control characters escaped (strict-JSON-valid).
 *  - `timeline_v1_*.json` / `project_v2_*.json` — small hand-made files in
 *    the compact style the writers emit.
 *
 * Counts below were measured from the committed files.
 */
class ProjectFixturesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    fun resetGate() = ProjectFile.resetForTest()

    @After
    fun resetGateAfter() = ProjectFile.resetForTest()

    // ---------------------------------------------------------------- helpers

    private fun text(name: String): String =
        (javaClass.classLoader!!.getResourceAsStream("fixtures/project/$name")
            ?: error("fixture missing: $name")).use { String(it.readBytes(), Charsets.UTF_8) }

    /** Copies a fixture into a fresh `files/project.json`. */
    private fun install(name: String): File {
        val f = File(tmp.newFolder(), "project.json")
        f.writeText(text(name), Charsets.UTF_8)
        return f
    }

    private fun root(text: String): Map<*, *> = JsonParser(text).parseValue() as Map<*, *>

    private fun section(file: File, name: String): Any? = root(file.readText(Charsets.UTF_8))[name]

    /** True when a RAW control character (< 0x20) sits inside a JSON string. */
    private fun hasRawControlInString(t: String): Boolean {
        var inStr = false
        var esc = false
        for (c in t) {
            if (inStr) {
                when {
                    esc -> esc = false
                    c == '\\' -> esc = true
                    c == '"' -> inStr = false
                    c.code < 0x20 -> return true
                }
            } else if (c == '"') inStr = true
        }
        return false
    }

    private val handMade = listOf(
        "timeline_v1_empty.json",
        "timeline_v1_single_clip.json",
        "timeline_v1_linked_audio.json",
        "timeline_v1_multi_clip_captions.json",
        "project_v2_library_only_no_timeline.json",
    )
    private val device = listOf(
        "device_project_anonymised.json",
        "device_project_anonymised_escaped.json",
    )

    // ---------------------------------------------------- the gate, per fixture

    @Test
    fun every_current_fixture_opens_through_the_gate_without_migration() {
        for (name in handMade + device) {
            ProjectFile.resetForTest()
            val f = install(name)
            val before = f.readText(Charsets.UTF_8)
            assertEquals(name, ProjectFile.Outcome.Open, ProjectFile.open(f))
            assertEquals("$name: the gate must not touch a current file", before, f.readText(Charsets.UTF_8))
            assertFalse(name, ProjectFile.readOnly)
            assertEquals(name, 2, ProjectMigrations.versionOf(root(before)))
        }
    }

    @Test
    fun legacy_root_v1_with_a_timeline_migrates_and_keeps_the_timeline_section_equal() {
        val f = install("timeline_v1_legacy_root_v1.json")
        val original = f.readText(Charsets.UTF_8)
        val timelineBefore = TimelineStore(f).load()

        val outcome = ProjectFile.open(f, nowMillis = 1_700_000_000_000L)

        assertTrue(outcome is ProjectFile.Outcome.Migrated)
        outcome as ProjectFile.Outcome.Migrated
        assertEquals(1, outcome.fromVersion)
        // K4: the unmigrated bytes survive, verbatim, in files/backups.
        assertEquals(original, outcome.backup.readText(Charsets.UTF_8))
        assertEquals(File(f.parentFile, "backups"), outcome.backup.parentFile)
        // The root is now CURRENT and the grade became the v2 nested record...
        assertEquals(2, ProjectMigrations.versionOf(root(f.readText(Charsets.UTF_8))))
        val srcId = TimelineStore(f).load().clips.single().sourceId!!
        assertNotNull(GradeStore(f).getV2(srcId))
        // ...and the timeline section is semantically untouched (Faz 1.2's baseline).
        assertEquals(timelineBefore, TimelineStore(f).load())
        assertEquals(
            root(original)["timeline"],
            root(f.readText(Charsets.UTF_8))["timeline"],
        )
    }

    // ------------------------------------------------- timeline: counts + shape

    @Test
    fun timeline_counts_per_fixture() {
        data class Expect(val tracks: Int, val clips: Int, val sources: Int)
        val expected = mapOf(
            "timeline_v1_empty.json" to Expect(tracks = 2, clips = 0, sources = 0),
            "timeline_v1_single_clip.json" to Expect(2, 1, 1),
            "timeline_v1_linked_audio.json" to Expect(2, 2, 1),
            "timeline_v1_multi_clip_captions.json" to Expect(3, 5, 3),
            // No "timeline" section: the store's default project (v + a, no clips).
            "project_v2_library_only_no_timeline.json" to Expect(2, 0, 1),
            "device_project_anonymised.json" to Expect(2, 5, 23),
            "device_project_anonymised_escaped.json" to Expect(2, 5, 23),
            "timeline_v1_legacy_root_v1.json" to Expect(2, 1, 1),
        )
        for ((name, e) in expected) {
            val f = install(name)
            val p = TimelineStore(f).load()
            assertEquals("$name tracks", e.tracks, p.tracks.size)
            assertEquals("$name clips", e.clips, p.clips.size)
            val sources = (section(f, "sources") as? List<*>)?.size ?: 0
            assertEquals("$name sources", e.sources, sources)
            // The repository reads the same sources section the raw parse saw.
            assertEquals(
                "$name SourceRepository",
                e.sources,
                SourceRepository(FakeResolver(), f).all().size,
            )
        }
    }

    @Test
    fun saving_the_loaded_timeline_is_a_fixed_point_and_preserves_every_other_section() {
        for (name in handMade + device) {
            val f = install(name)
            val others = root(f.readText(Charsets.UTF_8)).filterKeys { it != "timeline" && it != "version" }
            val loaded = TimelineStore(f).load()

            TimelineStore(f).save(loaded)
            val afterFirst = f.readText(Charsets.UTF_8)
            assertEquals("$name reload equals", loaded, TimelineStore(f).load())
            TimelineStore(f).save(TimelineStore(f).load())
            assertEquals("$name second save is byte-identical", afterFirst, f.readText(Charsets.UTF_8))

            val after = root(afterFirst)
            for ((k, v) in others) assertEquals("$name section '$k' preserved", v, after[k])
            assertEquals("$name version stamp", 2, ProjectMigrations.versionOf(after))
        }
    }

    @Test
    fun hand_made_single_clip_and_empty() {
        val single = TimelineStore(install("timeline_v1_single_clip.json")).load()
        val c = single.clips.single()
        assertEquals("c-single", c.id)
        assertEquals(0.0, c.timelineRange.start, 0.0)
        assertEquals(90.0, c.timelineRange.end, 0.0)
        assertEquals(null, c.linkedAudioId)
        assertEquals(listOf(TrackKind.VIDEO, TrackKind.AUDIO), single.tracks.map { it.kind })

        val empty = TimelineStore(install("timeline_v1_empty.json")).load()
        assertTrue(empty.clips.isEmpty())
        assertEquals(1920, empty.output.width)
        assertEquals(30, empty.output.fps)
    }

    @Test
    fun hand_made_linked_audio_pair_and_its_audio_section() {
        val f = install("timeline_v1_linked_audio.json")
        val p = TimelineStore(f).load()
        val video = p.clip("c-vid")!!
        val audio = p.clip("c-aud")!!
        assertEquals("c-aud", video.linkedAudioId)
        assertEquals(null, audio.linkedAudioId)
        assertEquals(TrackKind.VIDEO, p.track(video.trackId)!!.kind)
        assertEquals(TrackKind.AUDIO, p.track(audio.trackId)!!.kind)
        assertEquals(video.sourceId, audio.sourceId)
        assertEquals(video.sourceRange, audio.sourceRange)

        val a = AudioStore(f).load()
        val row = a.clip("c-aud")!!
        assertEquals(48000, row.sampleRateHz)
        assertEquals(-3.5f, row.gainDb, 0f)
        assertEquals(-0.25f, row.pan, 0f)
        assertEquals(200, row.fadeInMs)
        assertEquals(400, row.fadeOutMs)
        assertEquals(-1.5f, a.masterGainDb, 0f)
        assertEquals(AudioLinkState.ATTACHED, a.link(video.sourceId!!).state)

        val meta = MetadataStore(f).get(video.sourceId!!)!!
        assertTrue(meta.audio.value!!.present)
        assertEquals(48000, meta.audio.value!!.sampleRateHz)
    }

    @Test
    fun hand_made_multi_clip_with_captions_text_and_output_fields() {
        val p = TimelineStore(install("timeline_v1_multi_clip_captions.json")).load()
        assertEquals(listOf(TrackKind.VIDEO, TrackKind.AUDIO, TrackKind.TEXT), p.tracks.map { it.kind })
        assertEquals(listOf("c-1", "c-2", "c-3", "c-2a", "c-title"), p.clips.map { it.id })
        // the same source used twice, trimmed differently
        assertEquals(p.clip("c-1")!!.sourceId, p.clip("c-3")!!.sourceId)
        assertEquals(45.0, p.clip("c-3")!!.sourceRange.start, 0.0)
        // text clip: no source, text kept
        assertEquals(null, p.clip("c-title")!!.sourceId)
        assertEquals("Title", p.clip("c-title")!!.text)
        // colour definition
        val cd = p.clip("c-2")!!.colorDefinition
        assertEquals("mcraw-raw", cd.encoding)
        assertEquals("bt2020", cd.colorSpace)
        assertEquals("hlg", cd.transfer)
        // captions: two cues, µs times, newline preserved, second cue styled
        val cues = p.clip("c-1")!!.subtitleCues!!
        assertEquals(2, cues.size)
        assertEquals("Line one\nLine two", cues[0].cue.cleanText)
        assertEquals(0L, cues[0].cue.startUs)
        assertEquals(1_500_000L, cues[0].cue.endUs)
        assertEquals(0.07f, cues[1].style.sizeFraction, 0f)
        assertEquals(null, p.clip("c-2")!!.subtitleCues)
        // output + the two optional project fields
        assertEquals(3840, p.output.width)
        assertEquals(24, p.output.fps)
        assertEquals(90, p.output.orientationDeg)
        assertTrue(p.output.hdr)
        assertEquals(300.0, p.projectEnd!!, 0.0)
        assertEquals(150.0, p.backgroundDuration!!, 0.0)
    }

    // --------------------------------------------- the real (anonymised) device file

    @Test
    fun device_file_section_inventory() {
        val f = install("device_project_anonymised_escaped.json")
        val r = root(f.readText(Charsets.UTF_8))
        // Section order exactly as the stores wrote it (ProjectJson.SECTION_ORDER, then
        // unknown/scalar sections in encounter order).
        assertEquals(
            listOf(
                "version", "grades", "sources", "exports", "luts", "timeline", "metadata",
                "gyroFolder", "gyros", "customTheme", "renderBackend", "autoHidePlayerBar",
                "previewQuality", "importFolder", "proxyMode", "theme",
            ),
            r.keys.toList(),
        )
        assertEquals(23, (r["sources"] as List<*>).size)
        assertEquals(21, (r["grades"] as Map<*, *>).size)
        assertEquals(12, (r["exports"] as List<*>).size)
        assertEquals(4, (r["luts"] as List<*>).size)
        assertEquals(13, (r["gyros"] as List<*>).size)
        // metadata: a "version" key plus one record per sourceId
        assertEquals(41, (r["metadata"] as Map<*, *>).size)
        assertEquals(40, MetadataStore(f).load().size)
        // every export row parses through the production parser
        assertEquals(12, ExportStore(f).all().size)
        // the grade of a graded source resolves as a v2 record
        val gradedId = (r["grades"] as Map<*, *>).keys.first() as String
        assertNotNull(GradeStore(f).getV2(gradedId))
    }

    @Test
    fun device_file_real_data_oddities_the_migration_must_survive() {
        val f = install("device_project_anonymised_escaped.json")
        val r = root(f.readText(Charsets.UTF_8))
        val sourceIds = (r["sources"] as List<*>).map { (it as Map<*, *>)["id"] }.toSet()
        val p = TimelineStore(f).load()

        // Every timeline clip points at a library source...
        assertTrue(p.clips.all { it.sourceId in sourceIds })
        // ...but a linkedAudioId can DANGLE: 3 video clips carry a link, only 2 targets exist.
        val links = p.clips.mapNotNull { it.linkedAudioId }
        assertEquals(3, links.size)
        assertEquals(2, links.count { p.clip(it) != null })

        // Export HISTORY keeps rows whose source left the library (4 of 12).
        val exportSources = (r["exports"] as List<*>).map { (it as Map<*, *>)["sourceId"] }
        assertEquals(4, exportSources.count { it !in sourceIds })

        // Metadata is never garbage-collected: 18 of 40 records have no library source.
        val metaKeys = (r["metadata"] as Map<*, *>).keys.filter { it != "version" }
        assertEquals(18, metaKeys.count { it !in sourceIds })

        // Two library rows are unreachable (access GONE) yet stay in the file.
        val gone = (r["sources"] as List<*>).count { (it as Map<*, *>)["access"] == "GONE" }
        assertEquals(2, gone)

        // No node chain / OpenDRT record in this real file: every grade is mode "legacy".
        val grades = (r["grades"] as Map<*, *>).values.map { it as Map<*, *> }
        assertTrue(grades.all { (it["nodes"] as List<*>).isEmpty() })
        assertTrue(grades.all { ((it["output"] as Map<*, *>)["mode"]) == "legacy" })
    }

    // -------------------------------- FINDING: raw control characters in strings

    @Test
    fun as_is_and_escaped_device_fixtures_are_the_same_data_for_the_apps_parser() {
        val raw = text("device_project_anonymised.json")
        val escaped = text("device_project_anonymised_escaped.json")
        assertTrue("as-is fixture must carry raw control chars", hasRawControlInString(raw))
        assertFalse("escaped fixture must be strict-JSON clean", hasRawControlInString(escaped))
        // The app's own parser is lenient: both parse to the identical tree.
        assertEquals(root(raw), root(escaped))
        // And through the production export reader (the strings live in exports[].report).
        val fa = install("device_project_anonymised.json")
        val fb = install("device_project_anonymised_escaped.json")
        assertEquals(ExportStore(fa).all(), ExportStore(fb).all())
        val steps = ExportStore(fa).all().flatMap { it.report?.steps.orEmpty() }
        assertTrue("a decoded step holds a real newline", steps.any { it.contains('\n') })
    }

    /**
     * FIXED in WP 1.0 (docs/TIMELINE_REFRESH_INVENTORY.md §1.4, plan D16): the
     * app used to write control characters RAW (invalid JSON, RFC 8259 §7).
     * [ProjectJson.quote] now routes to the one [JsonWire.quote] writer; the
     * full matrix lives in JsonWireTest.
     */
    @Test
    fun quote_escapes_control_characters_since_wp_1_0() {
        assertEquals("\"a\\nb\"", ProjectJson.quote("a\nb"))
        assertEquals("\"t\\tb\"", ProjectJson.quote("t\tb"))
        assertEquals("\"q\\\"b\\\\\"", ProjectJson.quote("q\"b\\"))
        assertEquals("\"\\u0001\"", ProjectJson.quote("\u0001"))
    }

    /**
     * FIXED in WP 1.0, second half: every store re-renders the OTHER sections
     * through [ProjectJson.renderRaw] (-> quote); a strictly VALID file used to
     * be de-escaped by the next unrelated write. It now stays valid.
     */
    @Test
    fun a_store_write_keeps_a_valid_file_valid() {
        val f = install("device_project_anonymised_escaped.json")
        assertFalse(hasRawControlInString(f.readText(Charsets.UTF_8)))
        assertTrue(StrictJson.isValid(f.readText(Charsets.UTF_8)))
        TimelineStore(f).save(TimelineStore(f).load())
        assertFalse(hasRawControlInString(f.readText(Charsets.UTF_8)))
        assertTrue(StrictJson.isValid(f.readText(Charsets.UTF_8)))
        assertEquals(12, ExportStore(f).all().size)
    }

    /**
     * The LEGACY raw file (written by builds before WP 1.0) is still read by
     * the lenient parser, with identical data, and the first store write heals
     * it into strict JSON.
     */
    @Test
    fun legacy_raw_file_still_reads_and_is_healed_by_the_next_write() {
        val f = install("device_project_anonymised.json")
        assertTrue(hasRawControlInString(f.readText(Charsets.UTF_8)))
        assertFalse(StrictJson.isValid(f.readText(Charsets.UTF_8)))
        val before = ExportStore(f).all()
        assertEquals(12, before.size)
        TimelineStore(f).save(TimelineStore(f).load())
        assertTrue(StrictJson.isValid(f.readText(Charsets.UTF_8)))
        assertEquals(before, ExportStore(f).all())
    }

    /** SubtitleCueWire's correct escape now survives a later unrelated merge. */
    @Test
    fun caption_cue_text_stays_escaped_through_a_later_merge() {
        val f = install("timeline_v1_multi_clip_captions.json")
        assertFalse(hasRawControlInString(f.readText(Charsets.UTF_8)))
        assertTrue(f.readText(Charsets.UTF_8).contains("Line one\\nLine two"))
        // An unrelated store (AudioStore) rewrites the file: the cue's escape is KEPT.
        AudioStore(f).save(AudioStore(f).load())
        assertFalse(hasRawControlInString(f.readText(Charsets.UTF_8)))
        assertTrue(f.readText(Charsets.UTF_8).contains("Line one\\nLine two"))
        assertTrue(StrictJson.isValid(f.readText(Charsets.UTF_8)))
        assertEquals(
            "Line one\nLine two",
            TimelineStore(f).load().clip("c-1")!!.subtitleCues!![0].cue.cleanText,
        )
    }

    // ------------- parser tolerance (WP 1.2 / plan D17: these used to be characterisations of
    // the data-loss bugs; they now pin the fixed behavior — see TimelineSchemaV2Test for the rest)

    private fun timelineWith(tracks: String, clips: String): String =
        "{\"version\":2,\"timeline\":{\"version\":1,\"tracks\":[$tracks],\"clips\":[$clips]," +
            "\"output\":{\"width\":1920,\"height\":1080,\"fps\":30}}}"

    private val trackV = "{\"id\":\"v\",\"kind\":\"VIDEO\",\"index\":0}"

    private fun loadText(t: String): TimelineProject {
        val f = File(tmp.newFolder(), "project.json")
        f.writeText(t)
        return TimelineStore(f).load()
    }

    @Test
    fun an_unknown_track_kind_no_longer_empties_the_timeline_and_is_kept() {
        // WAS: enumOrThrow threw -> the DEFAULT empty project, overwritten by the next save.
        // NOW (D17): the unknown track is kept verbatim, its clips are quarantined, the rest loads.
        val t = timelineWith(
            "$trackV,{\"id\":\"s\",\"kind\":\"STILL\",\"index\":1}",
            "{\"id\":\"c1\",\"trackId\":\"v\",\"sourceId\":\"x\",\"sourceStart\":0,\"sourceEnd\":10," +
                "\"timelineStart\":0,\"timelineEnd\":10}",
        )
        val p = loadText(t)
        assertEquals(listOf("c1"), p.clips.map { it.id })
        assertEquals(listOf("v"), p.tracks.map { it.id })
        assertEquals(listOf("s"), p.unknownTracks.map { it.id })
    }

    @Test
    fun a_reversed_clip_range_quarantines_only_that_row() {
        // WAS: FrameRange.init threw for the WHOLE section -> every clip lost.
        val bad = "{\"id\":\"bad\",\"trackId\":\"v\",\"sourceId\":\"x\",\"sourceStart\":10,\"sourceEnd\":5," +
            "\"timelineStart\":10,\"timelineEnd\":5}"
        val good = "{\"id\":\"ok\",\"trackId\":\"v\",\"sourceId\":\"x\",\"sourceStart\":0,\"sourceEnd\":10," +
            "\"timelineStart\":0,\"timelineEnd\":10}"
        val p = loadText(timelineWith(trackV, "$good,$bad"))
        assertEquals(listOf("ok"), p.clips.map { it.id })
        assertEquals(1, p.quarantined.size)
    }

    @Test
    fun a_mismatched_duration_row_is_quarantined_and_the_rest_loads() {
        val mismatch = "{\"id\":\"m\",\"trackId\":\"v\",\"sourceId\":\"x\",\"sourceStart\":0,\"sourceEnd\":10," +
            "\"timelineStart\":0,\"timelineEnd\":12}"
        val good = "{\"id\":\"ok\",\"trackId\":\"v\",\"sourceId\":\"x\",\"sourceStart\":0,\"sourceEnd\":10," +
            "\"timelineStart\":0,\"timelineEnd\":10}"
        val p = loadText(timelineWith(trackV, "$mismatch,$good"))
        assertEquals(listOf("ok"), p.clips.map { it.id })
        assertEquals(1, p.quarantined.size) // WAS: silently dropped
    }

    @Test
    fun fps_fraction_is_rounded_with_an_exact_rational_and_unknown_fields_survive_a_save() {
        // WAS: 29.97 read as 29 (toInt) and futureField/futureSection lost on re-save.
        // NOW: 29.97 -> nominal 30 over 30000/1001; unknown fields are kept (extras).
        val t = "{\"version\":2,\"timeline\":{\"version\":1,\"tracks\":[$trackV],\"clips\":[" +
            "{\"id\":\"c\",\"trackId\":\"v\",\"sourceId\":\"x\",\"sourceStart\":0,\"sourceEnd\":10," +
            "\"timelineStart\":0,\"timelineEnd\":10,\"futureField\":{\"a\":1}}]," +
            "\"output\":{\"width\":1920,\"height\":1080,\"fps\":29.97},\"futureSection\":true}}"
        val f = File(tmp.newFolder(), "project.json").also { it.writeText(t) }
        val p = TimelineStore(f).load()
        assertEquals(30, p.output.fps)
        assertEquals(FrameRate.NTSC_29_97, p.output.rate)
        TimelineStore(f).save(p)
        val saved = f.readText()
        assertTrue(saved.contains("\"futureField\":{\"a\":1}"))
        assertTrue(saved.contains("\"futureSection\":true"))
        assertTrue(StrictJson.isValid(saved))
    }
}
