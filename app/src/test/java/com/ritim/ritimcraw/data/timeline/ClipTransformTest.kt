package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.project2.JsonValues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 3.3: the ClipTransform model, the D4 source orientations, and the
 * tolerant `transform` wire (missing -> default FILL, unknown keys kept,
 * malformed keys fall back alone, old files never grow the field).
 */
class ClipTransformTest {

    // ---- D4 ----

    @Test
    fun orientations_form_a_closed_group_with_inverses() {
        assertEquals(8, SourceOrientation.ALL.toSet().size)
        for (a in SourceOrientation.ALL) {
            assertEquals(SourceOrientation.IDENTITY, a.then(a.inverse()))
            assertEquals(SourceOrientation.IDENTITY, a.inverse().then(a))
            for (b in SourceOrientation.ALL) {
                assertTrue(a.then(b) in SourceOrientation.ALL)
                // Associativity spot check.
                for (c in SourceOrientation.ALL) {
                    assertEquals(a.then(b).then(c), a.then(b.then(c)))
                }
            }
        }
        // Four quarter turns are the identity; two mirrors cancel.
        val q = SourceOrientation(1)
        assertEquals(SourceOrientation.IDENTITY, q.then(q).then(q).then(q))
        val m = SourceOrientation(0, true)
        assertEquals(SourceOrientation.IDENTITY, m.then(m))
        // Mirror then a quarter turn is not a quarter turn then mirror.
        assertFalse(m.then(q) == q.then(m))
    }

    @Test
    fun container_tags_round_to_quarter_turns() {
        assertEquals(SourceOrientation(1), SourceOrientation.fromDegrees(90))
        assertEquals(SourceOrientation(3), SourceOrientation.fromDegrees(-90))
        assertEquals(SourceOrientation(0), SourceOrientation.fromDegrees(360))
        assertEquals(SourceOrientation(2), SourceOrientation.fromDegrees(170))
        assertTrue(SourceOrientation(1).swapsAxes)
        assertFalse(SourceOrientation(2, true).swapsAxes)
    }

    // ---- model ----

    @Test
    fun default_is_fill_and_the_legacy_look() {
        val d = ClipTransform.DEFAULT
        assertEquals(ClipTransform.Mode.FILL, d.mode)
        assertNull(d.sourceOrientation)
        for (o in SourceOrientation.ALL) assertTrue(d.isLegacyFill(o))
        assertFalse(d.copy(mode = ClipTransform.Mode.FIT).isLegacyFill(SourceOrientation.IDENTITY))
        assertFalse(d.copy(rotationDeg = 0.5).isLegacyFill(SourceOrientation.IDENTITY))
        assertFalse(d.copy(flipX = true).isLegacyFill(SourceOrientation.IDENTITY))
        assertFalse(d.copy(crop = NormRect(0.0, 0.0, 0.5, 1.0)).isLegacyFill(SourceOrientation.IDENTITY))
        assertFalse(d.copy(sourceOrientation = SourceOrientation(2)).isLegacyFill(SourceOrientation(1)))
        assertTrue(d.copy(sourceOrientation = SourceOrientation(1)).isLegacyFill(SourceOrientation(1)))
    }

    @Test
    fun sanitize_wraps_rotation_and_clamps_everything() {
        assertEquals(180.0, ClipTransform.wrapDegrees(-180.0), 0.0)
        assertEquals(-90.0, ClipTransform.wrapDegrees(270.0), 0.0)
        assertEquals(10.0, ClipTransform.wrapDegrees(730.0), 1e-12)
        val s = ClipTransform(scale = 1e9, crop = NormRect(-1.0, 2.0, 5.0, 5.0)).sanitized()
        assertEquals(ClipTransform.MAX_SCALE, s.scale, 0.0)
        assertTrue(s.crop.x >= 0 && s.crop.x + s.crop.w <= 1.0 + 1e-12)
        assertTrue(s.crop.y >= 0 && s.crop.y + s.crop.h <= 1.0 + 1e-12)
        assertTrue(s.crop.w >= NormRect.MIN_SIZE && s.crop.h >= NormRect.MIN_SIZE)
    }

    // ---- wire ----

    @Test
    fun missing_or_malformed_transform_decodes_to_the_default() {
        assertEquals(ClipTransform.DEFAULT, ClipTransformWire.decode(null))
        assertEquals(ClipTransform.DEFAULT, ClipTransformWire.decode(JsonValue.Null))
        assertEquals(ClipTransform.DEFAULT, ClipTransformWire.decode(JsonValue.Str("fit")))
        assertEquals(ClipTransform.DEFAULT, ClipTransformWire.decode(JsonValues.parse("{}")))
    }

    @Test
    fun each_bad_key_falls_back_alone() {
        val t = ClipTransformWire.decode(
            JsonValues.parse(
                """{"mode":"hologram","crop":[0,0,1],"anchor":["a",1],"scale":2.5,"rot":"x",""" +
                    """"flipX":true,"orient":{"turns":7}}""",
            ),
        )
        assertEquals(ClipTransform.Mode.FILL, t.mode) // unknown mode -> default
        assertEquals(NormRect.FULL, t.crop)
        assertEquals(NormPoint.CENTER, t.anchor)
        assertEquals(2.5, t.scale, 0.0) // a good key survives its bad neighbors
        assertEquals(0.0, t.rotationDeg, 0.0)
        assertTrue(t.flipX)
        assertNull(t.sourceOrientation)
    }

    @Test
    fun encode_decode_round_trips_every_field() {
        val t = ClipTransform(
            mode = ClipTransform.Mode.CUSTOM,
            sourceOrientation = SourceOrientation(3, true),
            crop = NormRect(0.1, 0.2, 0.5, 0.25),
            anchor = NormPoint(0.3, 0.7),
            position = NormPoint(-0.125, 0.0625),
            scale = 1.75,
            rotationDeg = -33.5,
            flipX = true,
            flipY = false,
        )
        val wire = ClipTransformWire.encode(t)!!
        assertEquals(t, ClipTransformWire.decode(wire))
        // Through text too (the project file).
        assertEquals(t, ClipTransformWire.decode(JsonValues.parse(JsonValues.render(wire))))
    }

    @Test
    fun default_encodes_to_absent_and_unknown_keys_are_kept() {
        assertNull(ClipTransformWire.encode(ClipTransform.DEFAULT))
        val previous = JsonValues.parse("""{"mode":"fit","keyframes":[1,2],"v":9}""")
        val again = ClipTransformWire.encode(ClipTransform(mode = ClipTransform.Mode.FIT), previous) as JsonValue.Obj
        assertEquals(JsonValues.parse("[1,2]"), again["keyframes"])
        assertEquals("fit", (again["mode"] as JsonValue.Str).value)
        // Even the default keeps a newer build's unknown keys.
        val kept = ClipTransformWire.encode(ClipTransform.DEFAULT, previous) as JsonValue.Obj
        assertEquals(JsonValues.parse("[1,2]"), kept["keyframes"])
    }

    @Test
    fun a_legacy_project_without_transform_stays_without_it() {
        // Old file: no transform field -> decodes to FILL, and a save does
        // not add the field (TimelineClip.transform stays null).
        val project = TimelineProject(
            output = TimelineOutput(width = 1920, height = 1080, fps = 30),
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)),
            clips = listOf(TimelineClip("a", "v", "s1", FrameRange(0.0, 3.0), FrameRange(0.0, 3.0))),
        )
        val text = """{"timeline":${TimelineStore.renderTimeline(project)}}"""
        assertFalse(text.contains("\"transform\""))
        val back = TimelineStore.parseTimeline(text)
        assertNull(back.clips.single().transform)
        assertEquals(ClipTransform.DEFAULT, ClipTransformWire.decode(back.clips.single().transform))
    }

    @Test
    fun a_set_transform_survives_the_project_file_and_a_split() {
        val t = ClipTransform(mode = ClipTransform.Mode.FIT, rotationDeg = 90.0, flipY = true)
        val project = TimelineProject(
            output = TimelineOutput(width = 1080, height = 1920, fps = 30),
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)),
            clips = listOf(
                TimelineClip(
                    "a", "v", "s1", FrameRange(0.0, 10.0), FrameRange(0.0, 10.0),
                    transform = ClipTransformWire.encode(t),
                ),
            ),
        )
        val back = TimelineStore.parseTimeline("""{"timeline":${TimelineStore.renderTimeline(project)}}""")
        assertEquals(t, ClipTransformWire.decode(back.clips.single().transform))
        val split = TimelineOps.split(back, "a", 4.0, "b")!!
        for (c in split.clips) assertEquals(t, ClipTransformWire.decode(c.transform))
    }
}
