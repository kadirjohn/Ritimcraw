package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.StrictJson
import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.project2.JsonValue.Arr
import com.ritim.ritimcraw.data.project2.JsonValue.Num
import com.ritim.ritimcraw.data.project2.JsonValue.Obj
import com.ritim.ritimcraw.data.project2.JsonValue.Str
import com.ritim.ritimcraw.data.project2.JsonValues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * WP 1.2: timeline schema v2 — v1 -> v2 reading, round trips that lose
 * nothing, the D17 read tolerance (unknown kind/field, reversed range,
 * dangling link, damaged rows), the read-only guards and the rational fps.
 * Real fixtures (WP 0.2) are the inputs wherever a real shape matters.
 */
class TimelineSchemaV2Test {

    @get:Rule
    val tmp = TemporaryFolder()

    // ------------------------------------------------------------ helpers

    private fun fixture(name: String): String =
        (javaClass.classLoader!!.getResourceAsStream("fixtures/project/$name") ?: error("fixture missing: $name"))
            .use { String(it.readBytes(), Charsets.UTF_8) }

    private fun install(name: String): File = file(fixture(name))

    private fun file(text: String): File =
        File(tmp.newFolder(), "project.json").also { it.writeText(text, Charsets.UTF_8) }

    private val fixtures = listOf(
        "timeline_v1_empty.json",
        "timeline_v1_single_clip.json",
        "timeline_v1_linked_audio.json",
        "timeline_v1_multi_clip_captions.json",
        "timeline_v1_legacy_root_v1.json",
        "project_v2_library_only_no_timeline.json",
        "device_project_anonymised.json",
        "device_project_anonymised_escaped.json",
    )

    private fun sectionOf(text: String): Obj =
        (JsonValues.parse(text) as Obj)["timeline"] as Obj

    private fun rows(section: Obj, key: String): List<Obj> = (section[key] as Arr).items.map { it as Obj }

    private fun doc(tracks: String, clips: String, output: String = """{"width":1920,"height":1080,"fps":30}""", extra: String = "", version: Int = 1) =
        """{"version":2,"timeline":{"version":$version,"tracks":[$tracks],"clips":[$clips],"output":$output$extra}}"""

    private val trackV = """{"id":"v","kind":"VIDEO","index":0}"""
    private fun clip(id: String, track: String = "v", s: Int = 0, e: Int = 10, tail: String = "") =
        """{"id":"$id","trackId":"$track","sourceId":"x","sourceStart":$s,"sourceEnd":$e,"timelineStart":$s,"timelineEnd":$e$tail}"""

    // ------------------------------------------------- v1 -> v2, per fixture

    @Test
    fun every_v1_fixture_reads_with_v2_defaults_and_no_issues_beyond_the_known_dangling_link() {
        for (name in fixtures) {
            val r = TimelineStore.parseTimelineReport(fixture(name))
            assertNull("$name must not be protected", r.readOnly)
            assertTrue("$name: nothing quarantined", r.project.quarantined.isEmpty())
            assertTrue("$name: no unknown tracks", r.project.unknownTracks.isEmpty())
            assertTrue("$name: no extras", r.project.extras.isEmpty())
            for (t in r.project.tracks) {
                assertEquals(null, t.name); assertFalse(t.muted); assertFalse(t.hidden)
                assertFalse(t.solo); assertFalse(t.locked); assertTrue(t.extras.isEmpty())
            }
            for (c in r.project.clips) {
                assertEquals(ClipKind.VIDEO, c.kind); assertNull(c.linkId)
                assertNull(c.grade); assertNull(c.transform)
                assertTrue("$name ${c.id} extras", c.extras.isEmpty())
            }
            assertTrue(r.project.output.extras.isEmpty())
            assertEquals(FrameRate(r.project.output.fps, 1), r.project.output.rate)
            // The only issue the real fixtures raise is the one inventory §6 documents.
            val unexpected = r.issues.filter { it.code != TimelineIssueCode.DANGLING_LINKED_AUDIO }
            assertTrue("$name: $unexpected", unexpected.isEmpty())
        }
    }

    @Test
    fun the_device_fixture_dangling_link_is_reported_by_the_read_and_left_alone() {
        val r = TimelineStore.parseTimelineReport(fixture("device_project_anonymised_escaped.json"))
        assertEquals(5, r.project.clips.size)
        val links = r.project.clips.mapNotNull { it.linkedAudioId }
        assertEquals(3, links.size) // the read does NOT clear it
        val dangling = r.issues.filter { it.code == TimelineIssueCode.DANGLING_LINKED_AUDIO }
        assertEquals(1, dangling.size)
        assertTrue(dangling.single().subject!! in r.project.clips.map { it.id })
    }

    @Test
    fun saving_a_v1_fixture_writes_v2_strict_json_and_changes_nothing_else() {
        for (name in fixtures) {
            val f = install(name)
            val before = TimelineStore(f).load()
            assertTrue(TimelineStore(f).save(before))
            val text = f.readText(Charsets.UTF_8)
            assertTrue("$name strict JSON", StrictJson.isValid(text))
            assertEquals("$name reload equals", before, TimelineStore(f).load())
            if ("timeline" in JsonValues.parse(text).let { (it as Obj).fields }) {
                assertEquals("$name section stamp", Num.of(2), sectionOf(text)["version"])
            }
            // Fixed point: a second save is byte-identical.
            TimelineStore(f).save(TimelineStore(f).load())
            assertEquals("$name second save", text, f.readText(Charsets.UTF_8))
        }
    }

    @Test
    fun v1_clip_rows_keep_their_exact_numbers_through_the_upgrade() {
        val f = install("timeline_v1_multi_clip_captions.json")
        TimelineStore(f).save(TimelineStore(f).load())
        val after = rows(sectionOf(f.readText()), "clips")
        val before = rows(sectionOf(fixture("timeline_v1_multi_clip_captions.json")), "clips")
        for ((b, a) in before.zip(after)) {
            for (k in listOf("id", "trackId", "sourceId", "sourceStart", "sourceEnd", "timelineStart", "timelineEnd")) {
                assertEquals("${b["id"]} $k", b[k], a[k])
            }
        }
    }

    // ----------------------------------------------- new fields round-trip

    @Test
    fun v2_fields_round_trip_and_are_omitted_while_default() {
        val grade = JsonValues.parse("""{"v2":2,"develop":{"exposureEv":1.50,"big":12345678901234567890}}""")
        val transform = JsonValues.parse("""{"rot":90,"fit":"fill"}""")
        val p = TimelineProject(
            tracks = listOf(
                TimelineTrack("v", TrackKind.VIDEO, 0, name = "Ana", muted = true, solo = true),
                TimelineTrack("a", TrackKind.AUDIO, 1, hidden = true, locked = true),
            ),
            clips = listOf(
                TimelineClip(
                    "c1", "v", "src", FrameRange(0.0, 10.0), FrameRange(0.0, 10.0),
                    kind = ClipKind.IMAGE, linkId = "L1", grade = grade, transform = transform,
                ),
                TimelineClip("c2", "v", "src", FrameRange(0.0, 5.0), FrameRange(10.0, 15.0)),
            ),
        )
        val text = TimelineStore.renderTimeline(p)
        assertTrue(StrictJson.isValid(text))
        assertEquals(p, TimelineStore.parseTimeline("""{"timeline":$text}"""))
        val sec = JsonValues.parse(text) as Obj
        // Plain clip c2 / plain fields stay as small as v1 wrote them.
        val c2 = rows(sec, "clips")[1]
        assertEquals(setOf("id", "trackId", "sourceId", "sourceStart", "sourceEnd", "timelineStart", "timelineEnd"), c2.fields.keys)
        val a = rows(sec, "tracks")[1]
        assertFalse("name" in a.fields); assertFalse("muted" in a.fields); assertFalse("solo" in a.fields)
        assertEquals(Num("12345678901234567890"), ((rows(sec, "clips")[0]["grade"] as Obj)["develop"] as Obj)["big"])
        assertEquals(Num("1.50"), ((rows(sec, "clips")[0]["grade"] as Obj)["develop"] as Obj)["exposureEv"])
    }

    @Test
    fun a_grade_placeholder_is_opaque_and_survives_edits_and_a_split() {
        val grade = JsonValues.parse("""{"anything":[1,2.0,{"k":null}]}""")
        val c = TimelineClip(
            "c1", "v", "s", FrameRange(0.0, 20.0), FrameRange(0.0, 20.0),
            kind = ClipKind.VIDEO, linkId = "L", grade = grade, transform = grade,
            extras = mapOf("future" to Str("x")),
        )
        val project = TimelineProject(tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)), clips = listOf(c))
        val split = TimelineOps.split(project, "c1", 10.0, "c2")!!
        val left = split.clip("c1")!!
        val right = split.clip("c2")!!
        assertEquals(grade, left.grade); assertEquals(grade, right.grade)
        assertEquals(grade, right.transform)
        assertEquals(mapOf("future" to Str("x")), right.extras)
        assertEquals("L", left.linkId)
        assertNull("a new half is a new pair", right.linkId)
        val dup = TimelineOps.duplicate(project, "c1", "c3").clip("c3")!!
        assertNull(dup.linkId)
        assertEquals(grade, dup.grade)
    }

    // --------------------------------------------- unknown data round-trip

    @Test
    fun unknown_fields_at_every_level_survive_a_load_save_load() {
        val t = doc(
            trackV.dropLast(1) + ""","futureTrack":{"a":[1,2.50]}}""",
            clip("c1", tail = ""","futureClip":{"deep":[true,null,12345678901234567890]}"""),
            output = """{"width":1920,"height":1080,"fps":30,"futureOut":"é\n"}""",
            extra = ""","futureSection":{"n":1.0}""",
            version = 2,
        )
        val f = file(t)
        val p = TimelineStore(f).load()
        assertEquals(1, p.extras.size); assertEquals(1, p.tracks[0].extras.size)
        assertEquals(1, p.clips[0].extras.size); assertEquals(1, p.output.extras.size)
        TimelineStore(f).save(p)
        val sec = sectionOf(f.readText())
        assertEquals(JsonValues.parse("""{"n":1.0}"""), sec["futureSection"])
        assertEquals(JsonValues.parse("""{"a":[1,2.50]}"""), rows(sec, "tracks")[0]["futureTrack"])
        assertEquals(
            JsonValues.parse("""{"deep":[true,null,12345678901234567890]}"""),
            rows(sec, "clips")[0]["futureClip"],
        )
        assertEquals(Str("é\n"), (sec["output"] as Obj)["futureOut"])
        assertTrue(StrictJson.isValid(f.readText()))
    }

    @Test
    fun an_edit_changes_only_what_it_touches_unknown_siblings_stay() {
        val f = file(doc(trackV, clip("c1", tail = ""","futureClip":7"""), extra = ""","futureSection":true""", version = 2))
        val p = TimelineStore(f).load()
        val moved = p.copy(clips = p.clips.map { it.copy(timelineRange = FrameRange(5.0, 15.0)) })
        TimelineStore(f).save(moved)
        val sec = sectionOf(f.readText())
        val c = rows(sec, "clips")[0]
        assertEquals(Num("5"), c["timelineStart"]); assertEquals(Num("15"), c["timelineEnd"])
        assertEquals(Num("7"), c["futureClip"]); assertEquals(JsonValue.Bool(true), sec["futureSection"])
    }

    @Test
    fun an_unknown_track_kind_is_kept_verbatim_and_its_clips_are_quarantined_not_dropped() {
        val still = """{"id":"s","kind":"STILL","index":1,"zorder":[3,2.0]}"""
        val f = file(doc("$trackV,$still", "${clip("c1")},${clip("c2", track = "s")}", version = 2))
        val r = TimelineStore(f).loadResult()
        assertEquals(listOf("v"), r.project.tracks.map { it.id })
        assertEquals(listOf("s"), r.project.unknownTracks.map { it.id })
        assertEquals("STILL", r.project.unknownTracks.single().kind)
        assertEquals(listOf("c1"), r.project.clips.map { it.id })
        assertEquals(QuarantineCode.ON_UNKNOWN_TRACK, r.project.quarantined.single().code)
        assertTrue(r.issues.any { it.code == TimelineIssueCode.UNKNOWN_TRACK_KIND })
        assertTrue(TimelineStore(f).save(r.project))
        val sec = sectionOf(f.readText())
        assertEquals(JsonValues.parse(still), rows(sec, "tracks").first { (it["id"] as Str).value == "s" })
        val back = rows(sec, "clips").first { (it["id"] as Str).value == "c2" }
        assertEquals(Str("s"), back["trackId"])
        // ... and it still survives a SECOND generation untouched.
        TimelineStore(f).save(TimelineStore(f).load())
        assertEquals(sec, sectionOf(f.readText()))
    }

    @Test
    fun a_reversed_range_is_quarantined_reported_and_written_back_as_it_was() {
        val bad = """{"id":"bad","trackId":"v","sourceId":"x","sourceStart":10,"sourceEnd":5,"timelineStart":10,"timelineEnd":5}"""
        val f = file(doc(trackV, "${clip("ok")},$bad"))
        val r = TimelineStore(f).loadResult()
        assertEquals(listOf("ok"), r.project.clips.map { it.id })
        val q = r.project.quarantined.single()
        assertEquals(QuarantineCode.REVERSED_RANGE, q.code)
        assertEquals(QuarantineSlot.CLIP, q.slot)
        assertEquals(JsonValues.parse(bad), q.rawJson)
        assertTrue(r.issues.any { it.code == TimelineIssueCode.QUARANTINED_CLIP && it.subject == "bad" })
        TimelineStore(f).save(r.project)
        assertEquals(JsonValues.parse(bad), rows(sectionOf(f.readText()), "clips").last())
    }

    @Test
    fun damaged_rows_of_every_shape_are_quarantined_and_none_empties_the_timeline() {
        val damaged = listOf(
            "7", "\"text\"", "[]",
            """{"trackId":"v"}""",
            """{"id":"noTrack"}""",
            """{"id":"strRange","trackId":"v","sourceStart":"0","sourceEnd":10,"timelineStart":0,"timelineEnd":10}""",
            """{"id":"huge","trackId":"v","sourceStart":0,"sourceEnd":1e999,"timelineStart":0,"timelineEnd":1e999}""",
            """{"id":"mismatch","trackId":"v","sourceStart":0,"sourceEnd":10,"timelineStart":0,"timelineEnd":12}""",
            """{"id":"kind","trackId":"v","kind":"HOLOGRAM","sourceStart":0,"sourceEnd":10,"timelineStart":0,"timelineEnd":10}""",
        )
        val f = file(doc(trackV, (listOf(clip("good")) + damaged).joinToString(",")))
        val r = TimelineStore(f).loadResult()
        assertEquals(listOf("good"), r.project.clips.map { it.id })
        assertEquals(damaged.size, r.project.quarantined.size)
        assertEquals(damaged.size, r.issues.count { it.code == TimelineIssueCode.QUARANTINED_CLIP })
        TimelineStore(f).save(r.project)
        // Every damaged row is still in the file, byte-equivalent as JSON.
        val after = (sectionOf(f.readText())["clips"] as Arr).items
        for (d in damaged) assertTrue("lost: $d", JsonValues.parse(d) in after)
        // A second generation changes nothing.
        val text = f.readText()
        TimelineStore(f).save(TimelineStore(f).load())
        assertEquals(text, f.readText())
    }

    @Test
    fun a_damaged_track_row_is_quarantined_and_the_rest_loads() {
        val f = file(doc("""$trackV,{"index":3},{"id":"k","kind":5,"index":2},"x"""", clip("c1")))
        val r = TimelineStore(f).loadResult()
        assertEquals(listOf("v"), r.project.tracks.map { it.id })
        assertEquals(3, r.project.quarantined.count { it.slot == QuarantineSlot.TRACK })
        TimelineStore(f).save(r.project)
        assertEquals(4, rows0(sectionOf(f.readText()), "tracks").size)
    }

    private fun rows0(section: Obj, key: String) = (section[key] as Arr).items

    @Test
    fun a_wrong_typed_optional_field_is_ignored_but_kept_until_the_user_sets_it() {
        val f = file(
            doc(
                """{"id":"v","kind":"VIDEO","index":0,"muted":"yes","name":7}""",
                clip("c1", tail = ""","linkedAudioId":5,"text":["a"]"""),
                version = 2,
            ),
        )
        val r = TimelineStore(f).loadResult()
        val t = r.project.tracks.single()
        assertFalse(t.muted); assertNull(t.name)
        assertEquals(Str("yes"), t.extras["muted"])
        assertEquals(Num("5"), r.project.clips.single().extras["linkedAudioId"])
        assertEquals(4, r.issues.count { it.code == TimelineIssueCode.FIELD_IGNORED }) // muted, name, linkedAudioId, text
        TimelineStore(f).save(r.project)
        val back = rows(sectionOf(f.readText()), "tracks").single()
        assertEquals(Str("yes"), back["muted"]); assertEquals(Num("7"), back["name"])
        // Setting the field wins over the kept raw value.
        TimelineStore(f).save(r.project.copy(tracks = listOf(t.copy(muted = true))))
        assertEquals(JsonValue.Bool(true), rows(sectionOf(f.readText()), "tracks").single()["muted"])
    }

    @Test
    fun a_damaged_caption_row_is_kept_in_the_clip_extras_not_dropped() {
        val cues = """[{"startUs":0,"endUs":1000000,"text":"ok"},{"startUs":5,"endUs":1,"text":"backwards"},"junk"]"""
        val f = file(doc(trackV, clip("c1", tail = ""","subtitleCues":$cues"""), version = 2))
        val r = TimelineStore(f).loadResult()
        assertEquals(1, r.project.clips.single().subtitleCues!!.size)
        assertTrue(r.issues.any { it.code == TimelineIssueCode.QUARANTINED_CUE })
        TimelineStore(f).save(r.project)
        val c = rows(sectionOf(f.readText()), "clips").single()
        val kept = (c["quarantinedCues"] as Arr).items
        assertEquals(listOf(JsonValues.parse("""{"startUs":5,"endUs":1,"text":"backwards"}"""), Str("junk")), kept)
        // Stable: the next generation does not duplicate them.
        TimelineStore(f).save(TimelineStore(f).load())
        assertEquals(2, ((rows(sectionOf(f.readText()), "clips").single()["quarantinedCues"]) as Arr).items.size)
    }

    // ------------------------------------------------ protection (read-only)

    @Test
    fun a_newer_timeline_schema_reads_but_is_never_overwritten() {
        val text = doc(trackV, clip("c1", tail = ""","futureField":1"""), version = 3)
        val f = file(text)
        val r = TimelineStore(f).loadResult()
        assertEquals(TimelineReadOnly.FUTURE_SCHEMA, r.readOnly)
        assertEquals(3, r.sectionVersion)
        assertEquals(listOf("c1"), r.project.clips.map { it.id }) // still shown
        assertFalse(TimelineStore(f).save(r.project.copy(clips = emptyList())))
        assertEquals("the file is byte-identical", text, f.readText())
    }

    @Test
    fun a_damaged_container_is_protected_not_replaced_by_an_empty_default() {
        for (bad in listOf("""{"version":2,"timeline":{"version":2,"tracks":{},"clips":[]}}""",
            """{"version":2,"timeline":{"version":2,"tracks":[],"clips":"nope"}}""",
            """{"version":2,"timeline":[1,2]}""")) {
            val f = file(bad)
            val r = TimelineStore(f).loadResult()
            assertEquals(TimelineReadOnly.UNREADABLE_SECTION, r.readOnly)
            assertEquals(TimelineStore.defaultProject(), r.project)
            assertFalse(TimelineStore(f).save(TimelineStore.defaultProject()))
            assertEquals(bad, f.readText())
        }
    }

    @Test
    fun an_unparseable_file_keeps_the_pre_v2_behavior_default_and_raw_text_on_disk() {
        val f = file("{ not json")
        assertEquals(TimelineStore.defaultProject(), TimelineStore(f).load())
        assertEquals("{ not json", f.readText())
    }

    @Test
    fun text_the_lenient_legacy_parser_accepted_still_reads_instead_of_emptying_the_timeline() {
        // A leading-zero number is not RFC 8259; the old JsonParser read it, the strict tree does not.
        val f = file(doc("""{"id":"v","kind":"VIDEO","index":01}""", clip("c1")))
        val p = TimelineStore(f).load()
        assertEquals(listOf("c1"), p.clips.map { it.id })
        assertEquals(1, p.tracks.single().index)
    }

    // --------------------------------------------------------- rational fps

    private fun rateOf(fpsText: String): FrameRate =
        TimelineStore.parseTimeline(doc(trackV, clip("c"), output = """{"fps":$fpsText}""")).output.rate

    @Test
    fun decimal_fps_maps_to_the_exact_rate() {
        val table = mapOf(
            "29.97" to (FrameRate(30000, 1001) to 30),
            "23.976" to (FrameRate(24000, 1001) to 24),
            "59.94" to (FrameRate(60000, 1001) to 60),
            "47.952" to (FrameRate(48000, 1001) to 48),
            "119.88" to (FrameRate(120000, 1001) to 120),
            "25" to (FrameRate(25, 1) to 25),
            "25.0" to (FrameRate(25, 1) to 25),
            "30" to (FrameRate(30, 1) to 30),
            "60" to (FrameRate(60, 1) to 60),
            "24" to (FrameRate(24, 1) to 24),
            "12.5" to (FrameRate(25, 2) to 13),
        )
        for ((text, want) in table) {
            val p = TimelineStore.parseTimeline(doc(trackV, clip("c"), output = """{"fps":$text}"""))
            assertEquals(text, want.first, p.output.rate)
            assertEquals(text, want.second, p.output.fps)
            assertEquals(text, FrameRate.fromDecimal(text.toDouble()), p.output.rate)
        }
    }

    @Test
    fun the_rational_pair_is_written_always_and_round_trips() {
        for (r in listOf(FrameRate.NTSC_23_976, FrameRate.NTSC_29_97, FrameRate.NTSC_59_94, FrameRate(25), FrameRate(30), FrameRate(60))) {
            val p = TimelineProject(output = TimelineOutput().withRate(r))
            assertEquals(r, p.output.rate)
            assertEquals(r.nominal, p.output.fps)
            val sec = JsonValues.parse(TimelineStore.renderTimeline(p)) as Obj
            val o = sec["output"] as Obj
            assertEquals(Num.of(r.num), o["fpsNum"]); assertEquals(Num.of(r.den), o["fpsDen"]); assertEquals(Num.of(r.nominal), o["fps"])
            assertEquals(p, TimelineStore.parseTimeline("""{"timeline":${TimelineStore.renderTimeline(p)}}"""))
        }
    }

    @Test
    fun a_stale_rational_pair_never_overrides_the_integer_fps() {
        val ntsc = TimelineOutput().withRate(FrameRate.NTSC_29_97)
        val edited = ntsc.copy(fps = 24) // an editor that only knows the Int
        assertEquals(FrameRate(24, 1), edited.rate)
        // A file whose pair disagrees with its fps: the integer wins, the pair is reported and kept.
        val r = TimelineStore.parseTimelineReport(doc(trackV, clip("c"), output = """{"fps":25,"fpsNum":30000,"fpsDen":1001}"""))
        assertEquals(FrameRate(25, 1), r.project.output.rate)
        assertTrue(r.issues.any { it.code == TimelineIssueCode.FPS_RATIONAL_INCONSISTENT })
        assertEquals(Num("30000"), r.project.output.extras["invalid:fpsNum"])
        // Only the pair (no fps): the pair defines both.
        val only = TimelineStore.parseTimeline(doc(trackV, clip("c"), output = """{"fpsNum":24000,"fpsDen":1001}"""))
        assertEquals(FrameRate.NTSC_23_976, only.output.rate); assertEquals(24, only.output.fps)
        // Garbage pairs never crash and never zero the rate.
        for (bad in listOf("""{"fps":30,"fpsNum":0,"fpsDen":1}""", """{"fps":30,"fpsNum":-5,"fpsDen":1}""", """{"fps":30,"fpsNum":"x","fpsDen":1}""", """{"fps":30,"fpsNum":30}""")) {
            val q = TimelineStore.parseTimeline(doc(trackV, clip("c"), output = bad))
            assertEquals(bad, FrameRate(30, 1), q.output.rate)
        }
        // Absurd fps never reaches the timing math.
        for (bad in listOf("0", "-3", "1e9", "\"x\"")) {
            val q = TimelineStore.parseTimeline(doc(trackV, clip("c"), output = """{"fps":$bad}"""))
            assertEquals(bad, 30, q.output.fps)
        }
    }

    @Test
    fun the_frame_rate_value_is_exact_and_nominal_rounds_half_up() {
        assertEquals(29.97002997, FrameRate.NTSC_29_97.value, 1e-8)
        assertEquals(30, FrameRate.NTSC_29_97.nominal); assertEquals(24, FrameRate.NTSC_23_976.nominal)
        assertEquals(60, FrameRate.NTSC_59_94.nominal)
        assertNull(FrameRate.fromDecimal(0.0)); assertNull(FrameRate.fromDecimal(Double.NaN)); assertNull(FrameRate.fromDecimal(-1.0))
        assertNotNull(FrameRate.fromDecimal(1000.5))
    }

    // ------------------------------------------------------- misc guarantees

    @Test
    fun the_exporter_snapshot_wrapper_still_reads_after_the_upgrade() {
        // TimelineRef wraps {"timeline": <section>}; an OLD queue row (retry!) has version 1 and no v2 fields.
        val old = """{"timeline":{"version":1,"tracks":[{"id":"v","kind":"VIDEO","index":0}],"clips":[${clip("c", e = 9)}],"output":{"width":1920,"height":1080,"fps":30}}}"""
        val p = TimelineStore.parseTimeline(old)
        assertEquals(listOf("c"), p.clips.map { it.id })
        assertEquals(FrameRange(0.0, 9.0), p.clips.single().timelineRange)
        // ... and a v2 snapshot written by this build reads back equal.
        val v2 = TimelineStore.parseTimeline("""{"timeline":${TimelineStore.renderTimeline(p)}}""")
        assertEquals(p, v2)
    }

    @Test
    fun written_json_is_always_strict_even_for_hostile_text() {
        val nasty = "line1\nline2\t\"q\" \\ \u0001   😀"
        val p = TimelineProject(
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0, name = nasty)),
            clips = listOf(TimelineClip("t", "v", null, FrameRange(0.0, 5.0), FrameRange(0.0, 5.0), text = nasty, extras = mapOf(nasty to Str(nasty)))),
        )
        val text = TimelineStore.renderTimeline(p)
        assertTrue(StrictJson.isValid(text))
        assertEquals(p, TimelineStore.parseTimeline("""{"timeline":$text}"""))
    }

    @Test
    fun non_finite_numbers_in_the_model_never_reach_the_file() {
        val c = TimelineClip("c", "v", "s", FrameRange(0.0, 5.0), FrameRange(0.0, 5.0))
        val p = TimelineProject(clips = listOf(c), projectEnd = Double.NaN, backgroundDuration = Double.POSITIVE_INFINITY)
        assertTrue(StrictJson.isValid(TimelineStore.renderTimeline(p)))
    }
}
