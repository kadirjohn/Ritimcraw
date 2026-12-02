package com.ritim.ritimcraw.ui.components

import com.ritim.ritimcraw.ui.components.RitimSheetDismissDecision.BLOCK
import com.ritim.ritimcraw.ui.components.RitimSheetDismissDecision.CONFIRM_DISCARD
import com.ritim.ritimcraw.ui.components.RitimSheetDismissDecision.DISMISS
import com.ritim.ritimcraw.ui.components.RitimSheetDismissDecision.POP_PAGE
import com.ritim.ritimcraw.ui.components.RitimSheetDismissSource.BACK
import com.ritim.ritimcraw.ui.components.RitimSheetDismissSource.BACK_BUTTON
import com.ritim.ritimcraw.ui.components.RitimSheetDismissSource.CLOSE_BUTTON
import com.ritim.ritimcraw.ui.components.RitimSheetDismissSource.DRAG
import com.ritim.ritimcraw.ui.components.RitimSheetDismissSource.SCRIM
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 2.1 · the RitimSheet shell's pure rules: the page stack, the
 * dirty-close decision table and the size modes. No Compose here — the
 * composable only draws these answers.
 */
class RitimSheetStateTest {

    // ---- page stack ----

    @Test
    fun a_new_stack_is_the_root_page() {
        val p = RitimSheetPages()
        assertEquals(null, p.current)
        assertEquals(0, p.depth)
        assertFalse(p.canPop)
    }

    @Test
    fun push_then_pop_walks_the_stack() {
        val a = RitimSheetPages().push("fps")
        assertEquals("fps", a.current)
        assertEquals(1, a.depth)
        assertTrue(a.canPop)
        val b = a.push("fps_detail")
        assertEquals("fps_detail", b.current)
        assertEquals(2, b.depth)
        assertEquals("fps", b.pop().current)
        assertEquals(null, b.pop().pop().current)
    }

    @Test
    fun pop_at_the_root_is_a_no_op() {
        val root = RitimSheetPages()
        assertSame(root, root.pop())
        assertEquals(0, root.pop().depth)
    }

    @Test
    fun pushing_the_page_on_top_again_does_not_stack_it() {
        val a = RitimSheetPages().push("fps")
        assertSame(a, a.push("fps"))
        assertEquals(1, a.push("fps").depth)
        // The same key deeper in the stack is a different step and is allowed.
        assertEquals(3, a.push("other").push("fps").depth)
    }

    @Test
    fun a_blank_key_is_refused() {
        val root = RitimSheetPages()
        assertSame(root, root.push(""))
        assertSame(root, root.push("   "))
    }

    @Test
    fun reset_returns_to_the_root_from_any_depth() {
        val deep = RitimSheetPages().push("a").push("b").push("c")
        assertEquals(RitimSheetPages(), deep.reset())
        val root = RitimSheetPages()
        assertSame(root, root.reset())
    }

    @Test
    fun pop_to_keeps_the_target_and_ignores_unknown_keys() {
        val deep = RitimSheetPages().push("a").push("b").push("c")
        assertEquals(listOf("a", "b"), deep.popTo("b").keys)
        assertEquals(listOf("a"), deep.popTo("a").keys)
        assertSame(deep, deep.popTo("zzz"))
    }

    @Test
    fun the_stack_round_trips_through_its_saved_key_list() {
        // rememberSaveable stores `keys`; restoring wraps the list back.
        val before = RitimSheetPages().push("resolution").push("custom")
        val after = RitimSheetPages(before.keys.toList())
        assertEquals(before, after)
        assertEquals("custom", after.current)
    }

    @Test
    fun system_back_walks_pages_then_closes() {
        // The shell's loop: back on a sub-page pops, back on the root closes.
        var pages = RitimSheetPages().push("a").push("b")
        val seen = mutableListOf<RitimSheetDismissDecision>()
        while (true) {
            val d = RitimSheetDismiss.decide(BACK, dirty = false, depth = pages.depth)
            seen += d
            if (d != POP_PAGE) break
            pages = pages.pop()
        }
        assertEquals(listOf(POP_PAGE, POP_PAGE, DISMISS), seen)
        assertEquals(0, pages.depth)
    }

    // ---- dirty-close decision table ----

    @Test
    fun root_page_clean_every_close_gesture_dismisses() {
        for (source in listOf(SCRIM, DRAG, BACK, CLOSE_BUTTON, BACK_BUTTON)) {
            assertEquals("$source", DISMISS, RitimSheetDismiss.decide(source, dirty = false, depth = 0))
        }
    }

    @Test
    fun root_page_dirty_every_close_gesture_asks_to_discard() {
        for (source in listOf(SCRIM, DRAG, BACK, CLOSE_BUTTON, BACK_BUTTON)) {
            assertEquals("$source", CONFIRM_DISCARD, RitimSheetDismiss.decide(source, dirty = true, depth = 0))
        }
    }

    @Test
    fun back_on_a_sub_page_always_pops_clean_or_dirty() {
        for (dirty in listOf(false, true)) {
            for (depth in 1..3) {
                assertEquals(POP_PAGE, RitimSheetDismiss.decide(BACK, dirty, depth))
                assertEquals(POP_PAGE, RitimSheetDismiss.decide(BACK_BUTTON, dirty, depth))
            }
        }
    }

    @Test
    fun scrim_drag_and_close_button_on_a_sub_page_follow_the_dirty_flag() {
        for (source in listOf(SCRIM, DRAG, CLOSE_BUTTON)) {
            assertEquals("$source clean", DISMISS, RitimSheetDismiss.decide(source, dirty = false, depth = 2))
            assertEquals("$source dirty", CONFIRM_DISCARD, RitimSheetDismiss.decide(source, dirty = true, depth = 2))
        }
    }

    @Test
    fun a_blocked_sheet_ignores_every_close_but_still_steps_back_between_pages() {
        for (source in listOf(SCRIM, DRAG, BACK, CLOSE_BUTTON)) {
            for (dirty in listOf(false, true)) {
                assertEquals(
                    "$source dirty=$dirty",
                    BLOCK,
                    RitimSheetDismiss.decide(source, dirty, depth = 0, dismissEnabled = false),
                )
            }
        }
        assertEquals(BLOCK, RitimSheetDismiss.decide(SCRIM, true, depth = 1, dismissEnabled = false))
        assertEquals(POP_PAGE, RitimSheetDismiss.decide(BACK, false, depth = 1, dismissEnabled = false))
        assertEquals(POP_PAGE, RitimSheetDismiss.decide(BACK_BUTTON, true, depth = 2, dismissEnabled = false))
    }

    // ---- size modes ----

    @Test
    fun compact_wraps_the_content_and_is_bounded_by_the_window() {
        val b = RitimSheetLayout.bounds(RitimSheetSize.Compact, 800f)
        assertEquals(0f, b.minHeightDp, 0f)
        assertEquals(800f, b.maxHeightDp, 0f)
    }

    @Test
    fun tall_is_85_percent_of_a_normal_window() {
        val b = RitimSheetLayout.bounds(RitimSheetSize.Tall, 800f)
        assertEquals(680f, b.minHeightDp, 0.001f)
        assertEquals(680f, b.maxHeightDp, 0.001f)
    }

    @Test
    fun full_takes_the_whole_window() {
        val b = RitimSheetLayout.bounds(RitimSheetSize.Full, 800f)
        assertEquals(800f, b.minHeightDp, 0f)
        assertEquals(800f, b.maxHeightDp, 0f)
    }

    @Test
    fun tall_escalates_to_full_on_a_short_landscape_window() {
        assertEquals(RitimSheetSize.Full, RitimSheetLayout.effectiveSize(RitimSheetSize.Tall, 360f))
        assertEquals(RitimSheetSize.Full, RitimSheetLayout.effectiveSize(RitimSheetSize.Tall, 480f))
        assertEquals(RitimSheetSize.Tall, RitimSheetLayout.effectiveSize(RitimSheetSize.Tall, 481f))
        val b = RitimSheetLayout.bounds(RitimSheetSize.Tall, 360f)
        assertEquals(360f, b.minHeightDp, 0f)
    }

    @Test
    fun compact_and_full_never_change_with_window_height() {
        for (h in listOf(200f, 360f, 480f, 900f)) {
            assertEquals(RitimSheetSize.Compact, RitimSheetLayout.effectiveSize(RitimSheetSize.Compact, h))
            assertEquals(RitimSheetSize.Full, RitimSheetLayout.effectiveSize(RitimSheetSize.Full, h))
        }
    }

    @Test
    fun width_is_capped_the_same_in_every_mode() {
        for (size in RitimSheetSize.values()) {
            assertEquals(640f, RitimSheetLayout.bounds(size, 900f).maxWidthDp, 0f)
        }
    }

    @Test
    fun a_degenerate_window_height_yields_a_wrap_content_sheet() {
        for (h in listOf(0f, -10f, Float.NaN)) {
            for (size in RitimSheetSize.values()) {
                val b = RitimSheetLayout.bounds(size, h)
                assertEquals("$size $h", 0f, b.minHeightDp, 0f)
                assertEquals("$size $h", Float.POSITIVE_INFINITY, b.maxHeightDp, 0f)
                assertEquals("$size $h", 640f, b.maxWidthDp, 0f)
            }
        }
    }
}
