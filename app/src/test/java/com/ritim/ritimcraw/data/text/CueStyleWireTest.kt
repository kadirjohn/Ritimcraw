package com.ritim.ritimcraw.data.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

/**
 * F4-1 caption STYLE + WIRE tests: the style model's invariants, the
 * project.json wire's round trip, the honest rejection of malformed
 * rows (reported, never guessed), and the µs -> frame-grid mapping's
 * frame-nearest rule (the single conversion point every render plane
 * shares).
 */
class CueStyleWireTest {

    // ---- CueStyle invariants ----

    @Test
    fun style_rejects_out_of_range_values() {
        // Each guard fires with its own range message — the style never
        // silently clamps a hand-edited value into a different look.
        for (bad in listOf(0.019f, 0.121f)) {
            try {
                CueStyle(sizeFraction = bad)
                fail("sizeFraction $bad must throw")
            } catch (e: IllegalArgumentException) {
            }
        }
        try {
            CueStyle(marginFraction = 0.31f)
            fail("marginFraction out of range must throw")
        } catch (e: IllegalArgumentException) {
        }
        try {
            CueStyle(backgroundAlpha = 0.91f)
            fail("backgroundAlpha out of range must throw")
        } catch (e: IllegalArgumentException) {
        }
        // Semi-transparent text color is refused: the text color is a
        // SOLID choice, alpha belongs to the background box only.
        try {
            CueStyle(colorArgb = 0x80FFFFFFL)
            fail("non-opaque color must throw")
        } catch (e: IllegalArgumentException) {
        }
    }

    @Test
    fun style_bounds_are_inclusive() {
        // The legal edges all construct: 0.02/0.12 size, 0/0.3 margin,
        // 0/0.9 background.
        CueStyle(sizeFraction = 0.02f)
        CueStyle(sizeFraction = 0.12f)
        CueStyle(marginFraction = 0f)
        CueStyle(marginFraction = 0.3f)
        CueStyle(backgroundAlpha = 0f)
        CueStyle(backgroundAlpha = 0.9f)
    }

    @Test
    fun preset_seeds_are_legal_values() {
        // DEFAULT and TITLE are the two code-internal seeds; both must
        // satisfy the model's own invariants (they do by construction,
        // but the test pins the values so a later edit cannot quietly
        // move the default look).
        assertEquals(0.055f, CueStyle.DEFAULT.sizeFraction, 0f)
        assertEquals(CueStyle.Position.BOTTOM, CueStyle.DEFAULT.position)
        assertEquals(0f, CueStyle.DEFAULT.backgroundAlpha, 0f)
        assertEquals(CueStyle.Position.MIDDLE, CueStyle.TITLE.position)
        assertEquals(0.08f, CueStyle.TITLE.sizeFraction, 0f)
    }

    // ---- CueStyleOps (pure edit rules) ----

    private fun cue(text: String = "Hello", start: Long = 1_000_000, end: Long = 2_000_000) =
        StyledCue(TextCue(start, end, text, text))

    @Test
    fun ops_blank_text_is_rejected_never_guessed() {
        // A blank cue is a DELETE, not an edit — the op refuses so the
        // caller removes the cue instead of storing an invisible one.
        assertNull(CueStyleOps.withText(cue(), "   "))
        assertNull(CueStyleOps.withText(cue(), ""))
    }

    @Test
    fun ops_text_edit_replaces_both_fields() {
        // The clean payload is what renders; raw stays identical (a
        // timeline cue has no markup by construction — the wire's own
        // faithfulness rule).
        val edited = CueStyleOps.withText(cue("old"), "new line")!!
        assertEquals("new line", edited.cue.cleanText)
        assertEquals("new line", edited.cue.rawText)
    }

    @Test
    fun ops_timing_edit_enforces_the_data_layer_contract() {
        // end <= start and negative start are refused with null (the
        // caller shows the honest error), never clamped into a cue the
        // model's init would reject anyway.
        assertNull(CueStyleOps.withTiming(cue(), 2_000_000, 2_000_000))
        assertNull(CueStyleOps.withTiming(cue(), 2_000_000, 1_000_000))
        assertNull(CueStyleOps.withTiming(cue(), -1, 1_000_000))
        val moved = CueStyleOps.withTiming(cue(), 5_000_000, 9_000_000)!!
        assertEquals(5_000_000L, moved.cue.startUs)
        assertEquals(9_000_000L, moved.cue.endUs)
    }

    // ---- SubtitleCueWire round trip ----

    @Test
    fun wire_round_trip_is_byte_identical_and_lossless() {
        val styled = listOf(
            StyledCue(TextCue(0, 1_500_000, "A first cue", "A first cue")),
            StyledCue(
                TextCue(2_000_000, 4_000_000, "Multi\nline", "Multi\nline"),
                CueStyle(sizeFraction = 0.08f, position = CueStyle.Position.MIDDLE, backgroundAlpha = 0.5f),
            ),
        )
        val rendered = SubtitleCueWire.renderList(styled)
        // Parse back through the same reader the store uses (map values
        // from the project's JsonParser conventions: Double numbers,
        // String keys).
        val parsed = parseList(rendered)
        assertEquals(styled, parsed)
        // And render again: byte-identical (deterministic wire).
        assertEquals(rendered, SubtitleCueWire.renderList(parsed))
    }

    @Test
    fun wire_omits_style_when_default_minimal_rows() {
        val minimal = SubtitleCueWire.render(StyledCue(TextCue(0, 1, "x", "x")))
        assertEquals("{\"startUs\":0,\"endUs\":1,\"text\":\"x\"}", minimal)
    }

    @Test
    fun wire_malformed_rows_are_rejected_never_repaired() {
        // Each broken row answers null: negative start, end <= start,
        // blank text, missing fields, fractional µs (a hand-edit), an
        // out-of-range style value, an unknown position.
        assertNull(SubtitleCueWire.parse(mapOf("startUs" to -1.0, "endUs" to 5.0, "text" to "x")))
        assertNull(SubtitleCueWire.parse(mapOf("startUs" to 5.0, "endUs" to 5.0, "text" to "x")))
        assertNull(SubtitleCueWire.parse(mapOf("startUs" to 0.0, "endUs" to 5.0, "text" to " ")))
        assertNull(SubtitleCueWire.parse(mapOf("startUs" to 0.0, "endUs" to 5.0)))
        assertNull(SubtitleCueWire.parse(mapOf("startUs" to 0.5, "endUs" to 5.0, "text" to "x")))
        assertNull(
            SubtitleCueWire.parse(
                mapOf(
                    "startUs" to 0.0, "endUs" to 5.0, "text" to "x",
                    "style" to mapOf(
                        "size" to 0.5, "color" to 4294967295.0, "position" to "BOTTOM",
                        "margin" to 0.0, "bgAlpha" to 0.0,
                    ),
                ),
            ),
        )
        assertNull(
            SubtitleCueWire.parse(
                mapOf(
                    "startUs" to 0.0, "endUs" to 5.0, "text" to "x",
                    "style" to mapOf(
                        "size" to 0.05, "color" to 4294967295.0, "position" to "NOWHERE",
                        "margin" to 0.0, "bgAlpha" to 0.0,
                    ),
                ),
            ),
        )
        assertNull(SubtitleCueWire.parse(null))
        assertNull(SubtitleCueWire.parse("not a map"))
    }

    @Test
    fun wire_escapes_payload_text() {
        // Quotes and newlines escape and round-trip; a timeline cue's
        // clean and raw fields are identical by construction.
        val withQuotes = StyledCue(TextCue(0, 1, "say \"hi\"\nnew line", "say \"hi\"\nnew line"))
        val rendered = SubtitleCueWire.render(withQuotes)
        val parsed = parseList(rendered)
        assertEquals(withQuotes, parsed.single())
    }

    // ---- SubtitleGrid (the single µs -> frame conversion point) ----

    @Test
    fun grid_us_to_frame_is_frame_nearest_exact() {
        // 30 fps: one frame is 33333.33us. FRAME-NEAREST means the
        // boundary sits at the half-frame line 16666.67us: 16666 rounds
        // DOWN to frame 0, 16667 rounds UP to frame 1, and an exact line
        // (1e6us = frame 30) stays exact.
        assertEquals(0, SubtitleGrid.frameOf(0, 30))
        assertEquals(0, SubtitleGrid.frameOf(16_666, 30))
        assertEquals(1, SubtitleGrid.frameOf(16_667, 30))
        assertEquals(30, SubtitleGrid.frameOf(1_000_000, 30))
        // Ties round toward the LATER frame: 0.5s at 1 fps is exactly
        // halfway between frames 0 and 1 -> 1 (the preview plan's own
        // round() rule).
        assertEquals(1, SubtitleGrid.frameOf(500_000, 1))
        // 24 fps: frame 1's line is 41666.67us; 41667 rounds to 1.
        assertEquals(1, SubtitleGrid.frameOf(41_667, 24))
        // 25 fps divides exactly: frame 1 IS 40000us.
        assertEquals(1, SubtitleGrid.frameOf(40_000, 25))
        try {
            SubtitleGrid.frameOf(0, 0)
            fail("fps 0 must throw (unusable timebase)")
        } catch (e: IllegalArgumentException) {
        }
    }

    @Test
    fun grid_span_clips_to_the_movie_and_keeps_one_frame_minimum() {
        // A 500000us (0.5s) cue at 30fps covers frames 0..14 (the end
        // edge rounds to frame 15, exclusive) — the sub-frame MINIMUM
        // rule shows with a truly sub-frame cue below.
        val half = StyledCue(TextCue(0, 500_000, "half", "half"))
        assertEquals(0..14, SubtitleGrid.spanOf(half, 30, 100))
        // A 10000us cue (< one frame at 30fps) still covers ONE frame.
        val tiny = StyledCue(TextCue(0, 10_000, "tiny", "tiny"))
        assertEquals(0..0, SubtitleGrid.spanOf(tiny, 30, 10))
        // Past-the-end cues answer null; straddling ones clip.
        // 10_000_000us at 30fps starts at frame 300 — past a 10-frame
        // movie entirely -> null. A cue starting at frame 9 (300000us)
        // and running past the end clips to 9..9.
        val pastEnd = StyledCue(TextCue(10_000_000, 11_000_000, "x", "x"))
        assertNull(SubtitleGrid.spanOf(pastEnd, 30, 10))
        val straddling = StyledCue(TextCue(300_000, 12_000_000, "x", "x"))
        assertEquals(9..9, SubtitleGrid.spanOf(straddling, 30, 10))
    }

    @Test
    fun grid_cuesAt_finds_every_covering_cue_including_overlaps() {
        val a = StyledCue(TextCue(0, 2_000_000, "a", "a"))
        val b = StyledCue(TextCue(1_000_000, 3_000_000, "b", "b")) // overlaps a (reported at import, kept)
        val c = StyledCue(TextCue(4_000_000, 5_000_000, "c", "c"))
        val cues = listOf(a, b, c)
        // Frame 0 (0..33333us): only a. Frame 30 (1s): a and b BOTH.
        assertEquals(listOf(a), SubtitleGrid.cuesAt(cues, 0, 30))
        assertEquals(listOf(a, b), SubtitleGrid.cuesAt(cues, 30, 30))
        assertEquals(listOf(b), SubtitleGrid.cuesAt(cues, 60, 30))
        assertEquals(listOf(c), SubtitleGrid.cuesAt(cues, 120, 30))
        assertEquals(emptyList<StyledCue>(), SubtitleGrid.cuesAt(cues, 105, 30))
    }

    /** Parses a rendered list through JsonParser-shaped maps (the store's own reader path). */
    private fun parseList(rendered: String): List<StyledCue> {
        val parser = com.ritim.ritimcraw.data.JsonParser("[$rendered]")
        val value = parser.parseValue()
        @Suppress("UNCHECKED_CAST")
        return (value as List<Any?>).mapNotNull { SubtitleCueWire.parse(it) }
    }
}
