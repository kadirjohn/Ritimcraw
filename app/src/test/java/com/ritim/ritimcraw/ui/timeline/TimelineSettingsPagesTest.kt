package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.ui.components.RitimSheetPages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 2.1 · the settings sheet's sub-pages ride the shell's saved page
 * stack: each page has a stable string key, and a stale key (an old
 * saved state) resolves to the root list instead of crashing.
 */
class TimelineSettingsPagesTest {

    @Test
    fun every_page_key_round_trips() {
        for (page in SettingsPage.values()) {
            assertEquals(page, SettingsPage.fromKey(page.key))
        }
    }

    @Test
    fun keys_are_unique_and_non_blank() {
        val keys = SettingsPage.values().map { it.key }
        assertEquals(keys.size, keys.toSet().size)
        assertTrue(keys.all { it.isNotBlank() })
    }

    @Test
    fun root_and_unknown_keys_resolve_to_no_page() {
        assertNull(SettingsPage.fromKey(null))
        assertNull(SettingsPage.fromKey(""))
        assertNull(SettingsPage.fromKey("removed_page_from_an_old_build"))
    }

    @Test
    fun opening_a_row_then_choosing_returns_to_the_root_list() {
        // The sheet pushes the row's key, and a choice resets the stack.
        val opened = RitimSheetPages().push(SettingsPage.FRAME_RATE.key)
        assertEquals(SettingsPage.FRAME_RATE, SettingsPage.fromKey(opened.current))
        assertNull(SettingsPage.fromKey(opened.reset().current))
    }
}
