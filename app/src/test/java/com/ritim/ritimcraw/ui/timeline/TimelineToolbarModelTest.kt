package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.ui.timeline.TimelineToolbarModel.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TL-M4b: the contextual bottom toolbar's CONTENT (pure JVM). What the bar
 * offers depends on the selection: nothing selected -> the project-level
 * tools; a clip selected -> the clip tools, each enabled only when the
 * model would accept it at the playhead. The list is the extension point
 * for the later speed / rotate / flip / reverse / hold tools — a tool that
 * does not exist yet is never listed (no dead buttons).
 */
class TimelineToolbarModelTest {

    private fun clip(start: Double = 100.0, end: Double = 200.0) = TimelineClip(
        id = "c1",
        trackId = "v",
        sourceId = "s",
        sourceRange = FrameRange(start, end),
        timelineRange = FrameRange(start, end),
    )

    private fun items(
        selected: TimelineClip? = null,
        playhead: Double = 0.0,
        hasAudioHalf: Boolean = false,
        hasClips: Boolean = true,
    ) = TimelineToolbarModel.items(
        TimelineToolbarModel.State(
            selected = selected,
            playheadFrame = playhead,
            hasAudioHalf = hasAudioHalf,
            hasClips = hasClips,
        ),
    )

    private fun actions(list: List<TimelineToolbarModel.Item>) = list.map { it.action }

    private fun enabled(list: List<TimelineToolbarModel.Item>, action: Action): Boolean =
        list.first { it.action == action }.enabled

    // ---- no selection ----

    @Test
    fun with_no_selection_the_bar_offers_add_and_fit() {
        assertEquals(listOf(Action.ADD, Action.FIT, Action.SETTINGS), actions(items(selected = null)))
    }

    @Test
    fun with_no_selection_every_listed_item_is_enabled() {
        assertTrue(items(selected = null).all { it.enabled })
    }

    @Test
    fun an_empty_timeline_offers_add_and_settings() {
        // Fit has nothing to fit: it is not listed (never a dead button); Settings stays.
        assertEquals(listOf(Action.ADD, Action.SETTINGS), actions(items(selected = null, hasClips = false)))
    }

    @Test
    fun with_no_selection_no_clip_tool_is_listed() {
        val a = actions(items(selected = null))
        listOf(Action.SPLIT, Action.TRIM_START, Action.TRIM_END, Action.DUPLICATE, Action.REMOVE, Action.AUDIO, Action.CAPTIONS)
            .forEach { assertFalse("$it", it in a) }
    }

    // ---- a clip selected ----

    @Test
    fun a_selected_clip_offers_the_clip_tools_in_order() {
        val list = items(selected = clip(), playhead = 150.0)
        assertEquals(
            listOf(
                Action.SPLIT, Action.TRIM_START, Action.TRIM_END,
                Action.DUPLICATE, Action.REMOVE, Action.CAPTIONS, Action.ADD, Action.SETTINGS,
            ),
            actions(list),
        )
    }

    @Test
    fun a_selected_clip_with_an_audio_half_also_offers_audio_before_captions() {
        val list = items(selected = clip(), playhead = 150.0, hasAudioHalf = true)
        assertEquals(
            listOf(
                Action.SPLIT, Action.TRIM_START, Action.TRIM_END,
                Action.DUPLICATE, Action.REMOVE, Action.AUDIO, Action.CAPTIONS, Action.ADD, Action.SETTINGS,
            ),
            actions(list),
        )
    }

    @Test
    fun a_selected_clip_still_offers_add_last_but_not_fit() {
        // (audit) adding the next clip must stay one tap away while a clip is
        // selected: a new clip is auto-selected, so without ADD in the clip
        // toolbar every second add needs a deselect or a scroll to the end.
        val list = items(selected = clip(), playhead = 150.0)
        val a = actions(list)
        assertEquals(Action.ADD, a[a.size - 2])
        assertTrue(enabled(list, Action.ADD))
        assertFalse(Action.FIT in a)
    }

    @Test
    fun settings_is_always_listed_last_and_enabled_with_or_without_a_selection() {
        // TL-P1: the project settings sheet opens without deselecting.
        for (list in listOf(
            items(selected = null),
            items(selected = null, hasClips = false),
            items(selected = clip(), playhead = 150.0),
            items(selected = clip(), playhead = 0.0, hasAudioHalf = true),
        )) {
            assertEquals(Action.SETTINGS, list.last().action)
            assertTrue(list.last().enabled)
        }
    }

    @Test
    fun the_clip_tools_without_a_playhead_rule_are_always_enabled() {
        val list = items(selected = clip(), playhead = 0.0, hasAudioHalf = true)
        assertTrue(enabled(list, Action.DUPLICATE))
        assertTrue(enabled(list, Action.REMOVE))
        assertTrue(enabled(list, Action.AUDIO))
        assertTrue(enabled(list, Action.CAPTIONS))
    }

    // ---- playhead-dependent enables ----

    @Test
    fun split_and_both_trims_are_enabled_with_the_playhead_strictly_inside() {
        val list = items(selected = clip(), playhead = 150.0)
        assertTrue(enabled(list, Action.SPLIT))
        assertTrue(enabled(list, Action.TRIM_START))
        assertTrue(enabled(list, Action.TRIM_END))
    }

    @Test
    fun split_and_both_trims_are_disabled_with_the_playhead_outside_the_clip() {
        val before = items(selected = clip(), playhead = 50.0)
        val after = items(selected = clip(), playhead = 250.0)
        for (list in listOf(before, after)) {
            assertFalse(enabled(list, Action.SPLIT))
            assertFalse(enabled(list, Action.TRIM_START))
            assertFalse(enabled(list, Action.TRIM_END))
        }
    }

    @Test
    fun split_and_both_trims_are_disabled_exactly_on_a_clip_edge() {
        for (edge in listOf(100.0, 200.0)) {
            val list = items(selected = clip(), playhead = edge)
            assertFalse("split @ $edge", enabled(list, Action.SPLIT))
            assertFalse("trim start @ $edge", enabled(list, Action.TRIM_START))
            assertFalse("trim end @ $edge", enabled(list, Action.TRIM_END))
        }
    }

    @Test
    fun a_nan_playhead_disables_the_playhead_tools_but_not_the_rest() {
        val list = items(selected = clip(), playhead = Double.NaN)
        assertFalse(enabled(list, Action.SPLIT))
        assertFalse(enabled(list, Action.TRIM_START))
        assertFalse(enabled(list, Action.TRIM_END))
        assertTrue(enabled(list, Action.DUPLICATE))
    }

    @Test
    fun a_one_frame_clip_cannot_be_split_or_trimmed() {
        val one = clip(start = 100.0, end = 101.0)
        val list = items(selected = one, playhead = 100.5)
        assertFalse(enabled(list, Action.TRIM_START))
        assertFalse(enabled(list, Action.TRIM_END))
    }

    @Test
    fun the_audio_flag_is_ignored_without_a_selection() {
        assertEquals(
            listOf(Action.ADD, Action.FIT, Action.SETTINGS),
            actions(items(selected = null, hasAudioHalf = true)),
        )
    }

    @Test
    fun no_item_appears_twice() {
        val list = actions(items(selected = clip(), playhead = 150.0, hasAudioHalf = true))
        assertEquals(list.size, list.toSet().size)
    }
}
