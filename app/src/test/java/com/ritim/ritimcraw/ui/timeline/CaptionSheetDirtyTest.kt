package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.text.CueStyle
import com.ritim.ritimcraw.data.text.StyledCue
import com.ritim.ritimcraw.data.text.TextCue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 2.1 · when the caption sheet counts as "dirty" (the shell then asks
 * "Discard changes?" before a swipe / scrim / back / X closes it).
 */
class CaptionSheetDirtyTest {

    private fun cue(text: String = "Hello", startUs: Long = 1_000_000, endUs: Long = 3_000_000) =
        StyledCue(TextCue(startUs, endUs, text, text), CueStyle.DEFAULT)

    @Test
    fun an_untouched_session_is_clean() {
        val cues = listOf(cue("a"), cue("b", 4_000_000, 5_000_000))
        assertFalse(CaptionSheetState.isDirty(cues, cues.toList()))
    }

    @Test
    fun no_cues_at_all_is_clean_whether_null_or_empty() {
        assertFalse(CaptionSheetState.isDirty(null, emptyList()))
        assertFalse(CaptionSheetState.isDirty(emptyList(), emptyList()))
    }

    @Test
    fun an_added_cue_makes_it_dirty() {
        assertTrue(CaptionSheetState.isDirty(null, listOf(cue())))
        assertTrue(CaptionSheetState.isDirty(listOf(cue("a")), listOf(cue("a"), cue("b"))))
    }

    @Test
    fun a_removed_cue_makes_it_dirty() {
        assertTrue(CaptionSheetState.isDirty(listOf(cue("a"), cue("b")), listOf(cue("a"))))
        assertTrue(CaptionSheetState.isDirty(listOf(cue("a")), emptyList()))
    }

    @Test
    fun an_edited_text_timing_or_style_makes_it_dirty() {
        val base = cue("a")
        assertTrue(CaptionSheetState.isDirty(listOf(base), listOf(cue("b"))))
        assertTrue(CaptionSheetState.isDirty(listOf(base), listOf(cue("a", 1_000_000, 4_000_000))))
        val restyled = base.copy(style = CueStyle.DEFAULT.copy(sizeFraction = 0.08f))
        assertTrue(CaptionSheetState.isDirty(listOf(base), listOf(restyled)))
    }

    @Test
    fun editing_a_cue_back_to_its_original_is_clean_again() {
        val base = cue("a")
        val edited = cue("b")
        assertTrue(CaptionSheetState.isDirty(listOf(base), listOf(edited)))
        assertFalse(CaptionSheetState.isDirty(listOf(base), listOf(cue("a"))))
    }
}
