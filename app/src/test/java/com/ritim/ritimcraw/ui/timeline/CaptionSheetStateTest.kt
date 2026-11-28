package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.text.CueStyle
import com.ritim.ritimcraw.data.text.StyledCue
import com.ritim.ritimcraw.data.text.TextCue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F4-1 CAPTION SHEET STATE tests: the edit session's pure rules —
 * timing edits (seconds <-> µs, refused shapes), the style ladders, the
 * commit's surviving rule (blank text = delete), and the playhead's
 * second (the frame -> second conversion the sheet's Add uses).
 */
class CaptionSheetStateTest {

    private fun cue(
        text: String = "Hello",
        startUs: Long = 1_000_000,
        endUs: Long = 3_000_000,
        style: CueStyle = CueStyle.DEFAULT,
    ) = StyledCue(TextCue(startUs, endUs, text, text), style)

    // ---- timing (seconds <-> µs) ----

    @Test
    fun timing_edit_rounds_seconds_to_whole_micros() {
        val next = CaptionSheetState.withTiming(cue(), 1.5, 2.25)!!
        assertEquals(1_500_000L, next.cue.startUs)
        assertEquals(2_250_000L, next.cue.endUs)
    }

    @Test
    fun timing_edit_refuses_the_data_layer_illegal_shapes() {
        // end <= start, negative start, NaN/Infinity: all refused with
        // null (the sheet shows its honest hint), never a clamped cue.
        assertNull(CaptionSheetState.withTiming(cue(), 2.0, 2.0))
        assertNull(CaptionSheetState.withTiming(cue(), 2.0, 1.0))
        assertNull(CaptionSheetState.withTiming(cue(), -0.5, 1.0))
        assertNull(CaptionSheetState.withTiming(cue(), Double.NaN, 1.0))
        assertNull(CaptionSheetState.withTiming(cue(), 0.0, Double.POSITIVE_INFINITY))
    }

    @Test
    fun timing_of_reads_back_in_seconds() {
        val t = CaptionSheetState.timingOf(cue(startUs = 1_500_000, endUs = 2_250_000))
        assertEquals(1.5, t.startSec, 1e-9)
        assertEquals(2.25, t.endSec, 1e-9)
    }

    // ---- the new-cue seed ----

    @Test
    fun new_cue_seeds_the_default_window_at_the_playhead() {
        val seeded = CaptionSheetState.newCueAt(4.0)
        assertEquals(4_000_000L, seeded.cue.startUs)
        assertEquals(
            (4.0 + CaptionSheetState.DEFAULT_DURATION_SEC).toLong() * 1_000_000,
            seeded.cue.endUs,
        )
        assertEquals("", seeded.cue.cleanText)
        assertEquals(CueStyle.DEFAULT, seeded.style)
        // A negative playhead clamps to 0 (the movie's axis starts there).
        assertEquals(0L, CaptionSheetState.newCueAt(-1.0).cue.startUs)
    }

    // ---- the style ladders ----

    @Test
    fun style_steps_apply_and_refuse_out_of_ladder() {
        val sized = CaptionSheetState.withSize(cue(), 0.07f)!!
        assertEquals(0.07f, sized.style.sizeFraction, 0f)
        // A hand-built out-of-range size is REFUSED (the model's own
        // guard, surfaced as null — the sheet keeps the working cue).
        assertNull(CaptionSheetState.withSize(cue(), 0.5f))
        val positioned = CaptionSheetState.withPosition(cue(), CueStyle.Position.MIDDLE)
        assertEquals(CueStyle.Position.MIDDLE, positioned.style.position)
        val colored = CaptionSheetState.withColor(cue(), 0xFFFFFF00L)!!
        assertEquals(0xFFFFFF00L, colored.style.colorArgb)
        assertNull(CaptionSheetState.withColor(cue(), 0x80FFFFFFL))
        val boxed = CaptionSheetState.withBackground(cue(), 0.6f)!!
        assertEquals(0.6f, boxed.style.backgroundAlpha, 0f)
        assertNull(CaptionSheetState.withBackground(cue(), 1.0f))
    }

    // ---- the session commit ----

    @Test
    fun commit_removes_blank_text_cues_and_all_survive_otherwise() {
        val working = listOf(
            cue("kept one"),
            cue("   "),          // blank: the delete gesture
            cue("kept two"),
        )
        val surviving = CaptionSheetState.commitOf(working)!!
        assertEquals(listOf("kept one", "kept two"), surviving.map { it.cue.cleanText })
        assertEquals(2, CaptionSheetState.survivingCount(working))
    }

    @Test
    fun commit_all_blank_answers_null_the_session_cancels() {
        // Nothing survives: null — the screen stores the no-cues state
        // (SetClipCues with null), never an empty list.
        assertNull(CaptionSheetState.commitOf(listOf(cue("  "), cue(""))))
        assertNull(CaptionSheetState.commitOf(emptyList()))
    }

    @Test
    fun commit_preserves_styles_and_times_verbatim() {
        val styled = cue("x", style = CueStyle(position = CueStyle.Position.MIDDLE, backgroundAlpha = 0.5f))
        val surviving = CaptionSheetState.commitOf(listOf(styled))!!
        assertEquals(styled, surviving.single())
    }

    // ---- the playhead's second (the Add position) ----

    @Test
    fun playhead_second_maps_the_frame_through_us() {
        // Frame 45 at 30fps = 1.5s: the one conversion (frame -> us -> s),
        // the same grid the export's burn-in walks.
        assertEquals(1.5, CaptionSheetState.playheadSec(45.0, 30), 1e-9)
        // 24 fps: frame 12 = 0.5s.
        assertEquals(0.5, CaptionSheetState.playheadSec(12.0, 24), 1e-9)
    }

    // ---- display format ----

    @Test
    fun format_sec_is_root_locale_two_decimals() {
        assertEquals("1.50", CaptionSheetState.formatSec(1.5))
        assertEquals("0.00", CaptionSheetState.formatSec(0.0))
        assertEquals("12.34", CaptionSheetState.formatSec(12.34))
    }
}
