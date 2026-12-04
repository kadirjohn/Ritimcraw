package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.ExposureKeyframe
import com.ritim.ritimcraw.data.ExposureKeyframes
import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.grade2.ClipGradeLibraryCompare
import com.ritim.ritimcraw.data.grade2.ClipGradeSnapshot
import com.ritim.ritimcraw.data.grade2.ClipGradeV2
import com.ritim.ritimcraw.data.grade2.GradeNodeV2
import com.ritim.ritimcraw.data.grade2.LibraryGrade
import com.ritim.ritimcraw.data.grade2.LibraryMatch
import com.ritim.ritimcraw.data.grade2.NodeWheelV2
import com.ritim.ritimcraw.data.grade2.OpenDrtParamsV2
import com.ritim.ritimcraw.data.grade2.OutputTransformV2
import com.ritim.ritimcraw.data.grade2.toClipGradeV2
import com.ritim.ritimcraw.data.grade2.toGradeKLenient
import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.project2.JsonValue.Obj
import com.ritim.ritimcraw.data.project2.JsonValue.Str
import com.ritim.ritimcraw.data.project2.JsonValues
import com.ritim.ritimcraw.ui.timeline.MediaPanelPlanner
import com.ritim.ritimcraw.ui.timeline.MediaPanelType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** WP 5.1 — clip grade snapshots: wire, copy moments, refresh, D14 migration (docs/CLIP_GRADE_SNAPSHOT.md). */
class ClipGradeSnapshotTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ---- fixtures ----

    /** A library grade that exercises every v2 part: sliders, a node chain, OpenDRT output, LUT, exposure lane. */
    private fun richGrade(ev: Float = 0.7f): ClipGradeV2 =
        GradeK(exposureEv = ev, contrast = 12f, saturation = -8f, lutId = "lut-out", lutStrength = 60f)
            .toClipGradeV2()
            .let { g ->
                g.copy(
                    develop = g.develop.copy(
                        exposureKeys = ExposureKeyframes(listOf(ExposureKeyframe("k1", 0L, 0.5f), ExposureKeyframe("k2", 66_000L, -0.5f))),
                    ),
                    nodes = listOf(
                        GradeNodeV2(gain = NodeWheelV2(0.1f, -0.05f, 0.2f), sat = 1.2f, name = "Warm"),
                        GradeNodeV2(contrast = 1.1f, lutId = "lut-node", lutMix = 0.5f),
                    ),
                    output = OutputTransformV2(
                        mode = OutputTransformV2.MODE_OPENDRT,
                        legacy = g.output.legacy,
                        opendrt = OpenDrtParamsV2(look = 1, grey = 12f),
                    ),
                )
            }

    private class MapLibrary(
        var grades: Map<String, LibraryGrade>,
        var luts: Set<String> = setOf("lut-out", "lut-node"),
    ) : GradeLibrary {
        override fun gradeFor(sourceId: String): LibraryGrade =
            grades[sourceId] ?: LibraryGrade(ClipGradeSnapshot.NEUTRAL_GRADE)

        override fun lutExists(lutId: String): Boolean = lutId in luts
    }

    private fun project(vararg clips: TimelineClip): TimelineProject = TimelineProject(
        tracks = listOf(
            TimelineTrack("v", TrackKind.VIDEO, 0),
            TimelineTrack("a", TrackKind.AUDIO, 1),
            TimelineTrack("t", TrackKind.TEXT, 2),
        ),
        clips = clips.toList(),
    )

    private fun clip(id: String, track: String = "v", source: String? = "s1", start: Double = 0.0, kind: ClipKind = ClipKind.VIDEO, grade: JsonValue? = null) =
        TimelineClip(id, track, source, FrameRange(0.0, 10.0), FrameRange(start, start + 10.0), kind = kind, grade = grade)

    private fun typed(c: TimelineClip): ClipGradeSnapshot =
        (ClipGradeSnapshots.read(c) as ClipGradeRead.Typed).snapshot

    // ---- wire ----

    @Test
    fun encode_then_read_round_trips_the_full_v2_grade_and_the_snapshot_facts() {
        val s = ClipGradeSnapshot.of(LibraryGrade(richGrade()), nowMs = 1_700_000_000_123L)
        val v = ClipGradeSnapshotWire.encode(s)
        val back = ClipGradeSnapshotWire.read(v) as ClipGradeRead.Typed
        assertEquals(s, back.snapshot)
        assertTrue(back.unsupported.isEmpty())
        // Through the timeline section's own text and back: still the same value.
        val p = project(clip("c1", grade = v))
        val decoded = TimelineWire.decodeSection(JsonValues.parse(TimelineWire.render(p))).project
        assertEquals(s, typed(decoded.clips[0]))
        // The value IS a v2 grade record (marker first) plus the one snapshot member.
        val o = v as Obj
        assertEquals("v2", o.fields.keys.first())
        assertEquals(setOf("v2", "develop", "legacy", "nodes", "output", "transform", "snapshot"), o.fields.keys)
        assertEquals(Str(ClipGradeSnapshot.revisionOf(richGrade())), (o["snapshot"] as Obj)["rev"])
    }

    @Test
    fun encode_carries_unknown_members_of_the_previous_value() {
        val prev = JsonValues.parse(
            """{"v2":2,"nodes":[],"film":{"stock":"x","v":3},"snapshot":{"v":1,"rev":"old","future":[1,2.50]}}""",
        )
        val v = ClipGradeSnapshotWire.encode(ClipGradeSnapshot.of(LibraryGrade(richGrade()), 5L), prev) as Obj
        assertEquals(JsonValues.parse("""{"stock":"x","v":3}"""), v["film"])
        val meta = v["snapshot"] as Obj
        assertEquals(JsonValues.parse("[1,2.50]"), meta["future"])
        assertEquals(Str(ClipGradeSnapshot.revisionOf(richGrade())), meta["rev"]) // ours wins
    }

    @Test
    fun read_classifies_absent_bare_damaged_and_newer_values() {
        assertSame(ClipGradeRead.Absent, ClipGradeSnapshotWire.read(null))
        assertSame(ClipGradeRead.Absent, ClipGradeSnapshotWire.read(JsonValue.Null))
        // A bare v2 record (no wrapper) is readable; its revision is unknown.
        val bare = ClipGradeSnapshotWire.read(JsonValues.parse("""{"v2":2,"x":1.0}""")) as ClipGradeRead.Typed
        assertNull(bare.snapshot.sourceGradeRevision)
        assertEquals(listOf("'x'"), bare.unsupported)
        fun unreadable(text: String): ClipGradeRead.Unreadable =
            ClipGradeSnapshotWire.read(JsonValues.parse(text)) as ClipGradeRead.Unreadable
        assertFalse(unreadable("[1,2]").newer)
        assertFalse(unreadable("""{"develop":{}}""").newer)
        assertTrue(unreadable("""{"v2":3}""").newer)
        assertTrue(unreadable("""{"v2":2,"snapshot":{"v":2}}""").newer)
        assertFalse(unreadable("""{"v2":2,"develop":5}""").newer)
        assertFalse(unreadable("""{"v2":2,"nodes":{}}""").newer)
        assertFalse(unreadable("""{"v2":2,"snapshot":"x"}""").newer)
        assertTrue(unreadable("""{"v2":2,"snapshot":{"v":1,"legacyRenderer":7}}""").newer)
        // Node entries it cannot read are listed (kept, not rendered).
        val odd = ClipGradeSnapshotWire.read(JsonValues.parse("""{"v2":2,"nodes":[5,{"enabled":true,"grain":1}]}""")) as ClipGradeRead.Typed
        assertEquals(listOf("node 1 (not a node record)", "node 2 fields grain"), odd.unsupported)
    }

    @Test
    fun revision_is_the_content_hash_and_the_library_match_says_who_moved() {
        val a = richGrade(0.7f)
        val b = richGrade(0.9f)
        assertEquals(ClipGradeSnapshot.revisionOf(a), ClipGradeSnapshot.revisionOf(richGrade(0.7f)))
        assertNotEquals(ClipGradeSnapshot.revisionOf(a), ClipGradeSnapshot.revisionOf(b))
        val s = ClipGradeSnapshot.of(LibraryGrade(a), 1L)
        assertEquals(LibraryMatch.SAME, ClipGradeLibraryCompare.match(s, LibraryGrade(a)))
        assertEquals(LibraryMatch.LIBRARY_CHANGED, ClipGradeLibraryCompare.match(s, LibraryGrade(b)))
        val edited = s.copy(grade = richGrade(0.1f))
        assertEquals(LibraryMatch.CLIP_EDITED, ClipGradeLibraryCompare.match(edited, LibraryGrade(a)))
        assertEquals(LibraryMatch.BOTH_CHANGED, ClipGradeLibraryCompare.match(edited, LibraryGrade(b)))
        assertEquals(LibraryMatch.DIFFERENT_UNKNOWN_ORIGIN, ClipGradeLibraryCompare.match(s.copy(sourceGradeRevision = null), LibraryGrade(b)))
        assertFalse(ClipGradeLibraryCompare.differsFromLibrary(s, LibraryGrade(a)))
        assertTrue(ClipGradeLibraryCompare.differsFromLibrary(s, LibraryGrade(b)))
    }

    // ---- which clips carry a snapshot ----

    @Test
    fun only_video_clips_with_a_source_on_a_video_track_take_a_snapshot() {
        val p = project(
            clip("v1"),
            clip("pairAudio", track = "a"), // the audio half of an A/V pair: kind VIDEO, audio track
            clip("aud", track = "a", kind = ClipKind.AUDIO),
            clip("still", kind = ClipKind.IMAGE),
            clip("title", track = "t", source = null, kind = ClipKind.TEXT),
        )
        val lib = MapLibrary(mapOf("s1" to LibraryGrade(richGrade())))
        val out = ClipGradeSnapshots.attachMissing(p, lib, 9L)
        assertEquals(richGrade(), typed(out.clip("v1")!!).grade)
        for (id in listOf("pairAudio", "aud", "still", "title")) assertNull(id, out.clip(id)!!.grade)
    }

    // ---- copy at add, split/duplicate inheritance ----

    @Test
    fun attach_copies_the_library_grade_once_and_never_retakes_it() {
        val lib = MapLibrary(mapOf("s1" to LibraryGrade(richGrade(0.7f))))
        val p = project(clip("c1"))
        val first = ClipGradeSnapshots.attachMissing(p, lib, 100L)
        val s = typed(first.clip("c1")!!)
        assertEquals(richGrade(0.7f), s.grade)
        assertEquals(100L, s.takenAtMs)
        assertEquals(ClipGradeSnapshot.revisionOf(richGrade(0.7f)), s.sourceGradeRevision)
        // The library moves on: the clip keeps ITS copy (idempotent: same instance).
        lib.grades = mapOf("s1" to LibraryGrade(richGrade(1.5f)))
        assertSame(first, ClipGradeSnapshots.attachMissing(first, lib, 200L))
        assertTrue(ClipGradeSnapshots.differsFromLibrary(first.clip("c1")!!, lib))
        assertEquals(LibraryMatch.LIBRARY_CHANGED, ClipGradeSnapshots.libraryMatch(first.clip("c1")!!, lib))
    }

    @Test
    fun split_and_duplicate_inherit_the_snapshot_as_independent_copies() {
        val lib = MapLibrary(mapOf("s1" to LibraryGrade(richGrade(0.7f))))
        val p = ClipGradeSnapshots.attachMissing(project(clip("c1")), lib, 1L)
        val split = TimelineEdit.SplitClip("c1", 4.0, "c2").apply(p)
        val dup = TimelineEdit.DuplicateClip("c1", "c3").apply(split)
        val g = p.clip("c1")!!.grade
        assertEquals(g, dup.clip("c1")!!.grade)
        assertEquals(g, dup.clip("c2")!!.grade)
        assertEquals(g, dup.clip("c3")!!.grade)
        // Refreshing one piece leaves the others alone.
        lib.grades = mapOf("s1" to LibraryGrade(richGrade(1.5f)))
        val refreshed = ClipGradeSnapshots.refreshEdit(dup, listOf("c2"), lib, 2L).apply(dup)
        assertEquals(richGrade(1.5f), typed(refreshed.clip("c2")!!).grade)
        assertEquals(g, refreshed.clip("c1")!!.grade)
        assertEquals(g, refreshed.clip("c3")!!.grade)
    }

    @Test
    fun media_panel_add_copies_the_grade_at_add_time_when_the_seam_is_wired() {
        val lib = MapLibrary(mapOf("s1" to LibraryGrade(richGrade())))
        val src = com.ritim.ritimcraw.data.MediaSource(
            id = "s1", uri = "content://x/s1", fingerprint = "fp", kind = com.ritim.ritimcraw.data.SourceKind.MCRAW,
            access = com.ritim.ritimcraw.data.Access.OK, frameCount = 10,
        )
        var n = 0
        val plan = MediaPanelPlanner.plan(
            project = project(), type = MediaPanelType.VIDEO, picked = listOf(src), playhead = 0.0,
            hasAudioPair = { true }, newId = { "id${n++}" },
            gradeSnapshotFor = { id -> ClipGradeSnapshots.snapshotValue(id, lib, 42L) },
        )!!
        val after = plan.edit.apply(project())
        val video = after.clips.first { it.trackId == "v" }
        val audio = after.clips.first { it.trackId == "a" }
        assertEquals(richGrade(), typed(video).grade)
        assertEquals(42L, typed(video).takenAtMs)
        assertNull(audio.grade)
        // Unwired: no grade (the snapshot store freezes it at the next save).
        val plain = MediaPanelPlanner.plan(project(), MediaPanelType.VIDEO, listOf(src), 0.0, { false }, { "x${n++}" })!!
        assertNull(plain.edit.apply(project()).clips.single().grade)
    }

    // ---- "Library rengini yeniden al" ----

    @Test
    fun refresh_replaces_the_snapshot_and_undo_restores_the_exact_value() {
        val lib = MapLibrary(mapOf("s1" to LibraryGrade(richGrade(0.7f))))
        val p = ClipGradeSnapshots.attachMissing(project(clip("c1"), clip("c2", start = 10.0), clip("a1", track = "a")), lib, 1L)
        val before = p.clip("c1")!!.grade
        lib.grades = mapOf("s1" to LibraryGrade(richGrade(1.5f)))
        val h = TimelineHistory(p)
        h.apply(ClipGradeSnapshots.refreshEdit(p, listOf("c1", "c2", "a1"), lib, 50L))
        assertEquals(richGrade(1.5f), typed(h.project.clip("c1")!!).grade)
        assertEquals(richGrade(1.5f), typed(h.project.clip("c2")!!).grade)
        assertEquals(50L, typed(h.project.clip("c1")!!).takenAtMs)
        assertFalse(ClipGradeSnapshots.differsFromLibrary(h.project.clip("c1")!!, lib))
        assertNull(h.project.clip("a1")!!.grade) // the audio clip has no grade
        val refreshed = h.project
        h.undo()
        assertEquals(p, h.project)
        assertEquals(before, h.project.clip("c1")!!.grade)
        h.redo()
        assertEquals(refreshed, h.project) // the same resolved values, the same stamp
    }

    @Test
    fun refresh_on_an_up_to_date_clip_is_a_no_op_and_is_not_recorded() {
        val lib = MapLibrary(mapOf("s1" to LibraryGrade(richGrade())))
        val p = ClipGradeSnapshots.attachMissing(project(clip("c1")), lib, 1L)
        val h = TimelineHistory(p)
        h.apply(ClipGradeSnapshots.refreshEdit(p, listOf("c1"), lib, 99L))
        assertSame(p, h.project)
        assertFalse(h.canUndo)
    }

    @Test
    fun refresh_keeps_a_newer_grade_and_quarantines_a_damaged_one() {
        val newer = JsonValues.parse("""{"v2":3,"future":true}""")
        val damaged = JsonValues.parse("""{"v2":2,"develop":"broken"}""")
        val lib = MapLibrary(mapOf("s1" to LibraryGrade(richGrade())))
        val p = project(clip("n", grade = newer), clip("d", start = 10.0, grade = damaged))
        val out = ClipGradeSnapshots.refreshEdit(p, listOf("n", "d"), lib, 1L).apply(p)
        assertEquals(newer, out.clip("n")!!.grade)
        assertEquals(richGrade(), typed(out.clip("d")!!).grade)
        assertEquals(damaged, out.clip("d")!!.extras[TimelineEdit.RefreshGradeFromLibrary.QUARANTINED_GRADE])
        // Undo puts the damaged value back exactly (and drops the quarantine copy).
        val undone = TimelineEdit.RefreshGradeFromLibrary(listOf("n", "d"), mapOf("s1" to LibraryGrade(richGrade())), 1L)
            .inverse(p).apply(out)
        assertEquals(p, undone)
    }

    // ---- D14 migration ----

    private fun sectionText(p: TimelineProject): String = "{\"timeline\":" + TimelineWire.render(p) + "}"

    @Test
    fun migration_gives_pre_snapshot_clips_the_full_library_grade_and_reports_it() {
        val lib = MapLibrary(
            mapOf("s1" to LibraryGrade(richGrade()), "s2" to LibraryGrade(richGrade(0.2f), legacyRenderer = 1)),
        )
        val old = project(clip("c1"), clip("c2", source = "s2", start = 10.0), clip("c3", source = "none", start = 20.0), clip("a1", track = "a"))
        val decoded = TimelineWire.decodeDocument(sectionText(old))
        val m = ClipGradeSnapshots.migrate(decoded, lib, 7L)
        assertEquals(richGrade(), typed(m.project.clip("c1")!!).grade)
        val legacy = typed(m.project.clip("c2")!!)
        assertEquals(richGrade(0.2f), legacy.grade)
        assertEquals(ClipGradeSnapshot.LEGACY_RENDERER_FLAT_GRADEK, legacy.legacyRenderer)
        // A source without a library grade: the neutral snapshot.
        assertEquals(ClipGradeSnapshot.NEUTRAL_GRADE, typed(m.project.clip("c3")!!).grade)
        assertNull(m.project.clip("a1")!!.grade)
        val summary = m.issues.single { it.code == TimelineIssueCode.GRADE_SNAPSHOT_MIGRATED }
        assertTrue(summary.detail, summary.detail.startsWith("3 clip(s)"))
        assertTrue(summary.detail, summary.detail.contains("1 use the legacy renderer"))
        // Idempotent: a second pass over the migrated project changes nothing and reports no migration.
        val again = ClipGradeSnapshots.migrate(m.copy(issues = emptyList()), lib, 8L)
        assertSame(m.project, again.project)
        assertTrue(again.issues.none { it.code == TimelineIssueCode.GRADE_SNAPSHOT_MIGRATED })
    }

    @Test
    fun migration_never_touches_a_protected_section_or_an_existing_grade() {
        val lib = MapLibrary(mapOf("s1" to LibraryGrade(richGrade())))
        val unreadable = JsonValues.parse("""{"v2":2,"develop":"x","n":1.50}""")
        val p = project(clip("u", grade = unreadable), clip("c", start = 10.0))
        val ro = TimelineDecoded(p, emptyList(), 2, TimelineReadOnly.FUTURE_SCHEMA)
        assertSame(p, ClipGradeSnapshots.migrate(ro, lib, 1L).project)
        val m = ClipGradeSnapshots.migrate(TimelineDecoded(p, emptyList(), 2, null), lib, 1L)
        // The unreadable grade rides byte-for-byte (number source text too) and is reported.
        val written = TimelineWire.encodeSection(m.project)
        val row = ((written["clips"] as JsonValue.Arr).items[0] as Obj)
        assertEquals(unreadable, row["grade"])
        assertEquals(JsonValue.Num("1.50"), (row["grade"] as Obj)["n"])
        assertEquals(1, m.issues.count { it.code == TimelineIssueCode.GRADE_UNREADABLE && it.subject == "u" })
    }

    @Test
    fun migration_reports_missing_luts_and_unsupported_parts() {
        val lib = MapLibrary(mapOf("s1" to LibraryGrade(richGrade())), luts = setOf("lut-out"))
        val odd = JsonValues.parse("""{"v2":2,"nodes":[],"film":{"stock":"x"}}""")
        val p = project(clip("c1"), clip("c2", start = 10.0, grade = odd))
        val m = ClipGradeSnapshots.migrate(TimelineDecoded(p, emptyList(), 2, null), lib, 1L)
        val lut = m.issues.single { it.code == TimelineIssueCode.GRADE_LUT_MISSING }
        assertEquals("c1", lut.subject)
        assertTrue(lut.detail.contains("lut-node"))
        val part = m.issues.single { it.code == TimelineIssueCode.GRADE_PART_UNSUPPORTED }
        assertEquals("c2", part.subject)
        assertTrue(part.detail.contains("'film'"))
    }

    @Test
    fun the_snapshot_store_migrates_on_load_persists_on_save_and_stays_idempotent() {
        val file = File(tmp.root, "project.json")
        val inner = TimelineStore(file)
        assertTrue(inner.save(project(clip("c1"))))
        val lib = MapLibrary(mapOf("s1" to LibraryGrade(richGrade(0.7f))))
        var now = 10L
        val store = ClipGradeSnapshots.store(inner, { lib }, { now })
        val loaded = store.load()
        assertEquals(richGrade(0.7f), typed(loaded.clip("c1")!!).grade)
        // Nothing is written by a read; the save makes it permanent.
        assertNull(inner.load().clip("c1")!!.grade)
        assertTrue(store.save(loaded))
        val onDisk = inner.load().clip("c1")!!.grade
        assertNotNull(onDisk)
        // The library moves on: a re-open keeps the clip's copy (no re-migration).
        lib.grades = mapOf("s1" to LibraryGrade(richGrade(2.0f)))
        now = 20L
        val reopened = store.loadResult()
        assertEquals(onDisk, reopened.project.clip("c1")!!.grade)
        assertTrue(reopened.issues.none { it.code == TimelineIssueCode.GRADE_SNAPSHOT_MIGRATED })
        // A clip added in the session without a library seam is frozen at save, with the CURRENT library.
        val added = reopened.project.copy(clips = reopened.project.clips + clip("c2", start = 10.0))
        assertTrue(store.save(added))
        assertEquals(richGrade(2.0f), typed(inner.load().clip("c2")!!).grade)
        assertEquals(20L, typed(inner.load().clip("c2")!!).takenAtMs)
    }

    // ---- what the export renders ----

    @Test
    fun render_grade_uses_the_snapshot_and_falls_back_to_the_library_honestly() {
        val lib = MapLibrary(mapOf("s1" to LibraryGrade(richGrade(0.7f))))
        val snap = ClipGradeSnapshots.attachMissing(project(clip("c1")), lib, 1L).clip("c1")!!
        lib.grades = mapOf("s1" to LibraryGrade(richGrade(1.5f)))
        val r = ClipGradeSnapshots.renderGrade(snap, lib)
        assertEquals(ClipRenderGrade.Origin.SNAPSHOT, r.origin)
        assertEquals(richGrade(0.7f), r.grade)
        assertEquals(richGrade(0.7f).toGradeKLenient(), r.gradeK)
        assertFalse(r.legacyRenderer)
        val absent = ClipGradeSnapshots.renderGrade(clip("x"), lib)
        assertEquals(ClipRenderGrade.Origin.LIBRARY_NO_SNAPSHOT, absent.origin)
        assertEquals(richGrade(1.5f), absent.grade)
        val bad = ClipGradeSnapshots.renderGrade(clip("y", grade = Str("?")), lib)
        assertEquals(ClipRenderGrade.Origin.LIBRARY_UNREADABLE_SNAPSHOT, bad.origin)
        assertEquals(richGrade(1.5f), bad.grade)
        val still = ClipGradeSnapshots.renderGrade(clip("s", kind = ClipKind.IMAGE), lib)
        assertEquals(ClipRenderGrade.Origin.NEUTRAL, still.origin)
        // A missing node LUT is bypassed for that node only; the node's other knobs stay.
        lib.luts = setOf("lut-out")
        val bypass = ClipGradeSnapshots.renderGrade(snap, lib)
        assertNull(bypass.grade.nodes[1].lutId)
        assertEquals(1.1f, bypass.grade.nodes[1].contrast)
        assertEquals(richGrade(0.7f).nodes[0], bypass.grade.nodes[0])
        // A legacy-renderer snapshot renders on the flat path.
        val legacyClip = clip("l", grade = ClipGradeSnapshotWire.encode(ClipGradeSnapshot.of(LibraryGrade(richGrade(), 1), 1L)))
        assertTrue(ClipGradeSnapshots.renderGrade(legacyClip, lib).legacyRenderer)
    }
}
