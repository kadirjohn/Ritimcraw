package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** TL-S1: the add-a-clip row's second line (pure JVM). Unknown facts are never written. */
class AddClipRowTest {

    @Test
    fun resolution_and_duration_join_with_a_middle_dot() {
        assertEquals("1920×1080 · 0:12", AddClipRow.subtitle(1920, 1080, 12_000_000L))
    }

    @Test
    fun unknown_resolution_is_skipped() {
        assertEquals("0:12", AddClipRow.subtitle(0, 0, 12_000_000L))
        assertEquals("0:12", AddClipRow.subtitle(1920, 0, 12_000_000L))
        assertEquals("0:12", AddClipRow.subtitle(0, 1080, 12_000_000L))
        assertEquals("0:12", AddClipRow.subtitle(-1, -1, 12_000_000L))
    }

    @Test
    fun unknown_duration_is_skipped() {
        assertEquals("1920×1080", AddClipRow.subtitle(1920, 1080, 0L))
        assertEquals("1920×1080", AddClipRow.subtitle(1920, 1080, -5L))
    }

    @Test
    fun nothing_known_means_no_line_at_all() {
        assertNull(AddClipRow.subtitle(0, 0, 0L))
        assertNull(AddClipRow.subtitle(-1, 0, -1L))
    }

    @Test
    fun duration_is_minutes_and_two_digit_seconds() {
        assertEquals("0:05", AddClipRow.formatDuration(5_000_000L))
        assertEquals("1:00", AddClipRow.formatDuration(60_000_000L))
        assertEquals("12:34", AddClipRow.formatDuration((12 * 60 + 34) * 1_000_000L))
        assertEquals("59:59", AddClipRow.formatDuration((59 * 60 + 59) * 1_000_000L))
    }

    @Test
    fun duration_from_one_hour_gains_the_hour_field() {
        assertEquals("1:00:00", AddClipRow.formatDuration(3_600_000_000L))
        assertEquals("1:02:03", AddClipRow.formatDuration((3600 + 2 * 60 + 3) * 1_000_000L))
    }

    @Test
    fun duration_rounds_to_the_nearest_second_but_never_to_zero() {
        // 0:00 would read as "empty"; a real clip of 0.4s is shown as the second it occupies.
        assertEquals("0:01", AddClipRow.formatDuration(400_000L))
        assertEquals("0:12", AddClipRow.formatDuration(11_600_000L))
    }

    // ---- TL-S2: which sources still need a thumbnail ----

    private fun src(id: String) = MediaSource(
        id = id, uri = "content://$id", fingerprint = "fp-$id",
        kind = SourceKind.ENCODED, access = Access.OK,
    )

    @Test
    fun missing_lists_only_sources_without_a_thumbnail_in_list_order() {
        val all = listOf(src("a"), src("b"), src("c"), src("d"))
        val have = setOf("b", "d")
        val out = AddClipThumbnailQueue.missing(all) { id -> if (id in have) "/t/$id.png" else null }
        assertEquals(listOf("a", "c"), out.map { it.id })
    }

    @Test
    fun missing_is_empty_when_everything_has_a_thumbnail_or_the_list_is_empty() {
        assertTrue(AddClipThumbnailQueue.missing(listOf(src("a"))) { "/t.png" }.isEmpty())
        assertTrue(AddClipThumbnailQueue.missing(emptyList()) { null }.isEmpty())
    }

    @Test
    fun missing_never_repeats_a_source_id() {
        val all = listOf(src("a"), src("a"), src("b"), src("a"))
        val out = AddClipThumbnailQueue.missing(all) { null }
        assertEquals(listOf("a", "b"), out.map { it.id })
    }

    @Test
    fun missing_treats_a_blank_path_as_missing() {
        assertEquals(listOf("a"), AddClipThumbnailQueue.missing(listOf(src("a"))) { "" }.map { it.id })
    }

    // ---- TL-S2: the decode cache policy ----

    @Test
    fun cache_returns_a_value_only_for_the_stamp_it_was_stored_under() {
        val c = AddClipThumbCache<String>(maxEntries = 4)
        c.put("a", "s1", "bmp1")
        assertEquals("bmp1", c.get("a", "s1"))
        assertNull(c.get("a", "s2"))
        assertNull(c.get("zzz", "s1"))
    }

    @Test
    fun cache_peek_gives_the_last_value_whatever_its_stamp() {
        val c = AddClipThumbCache<String>(maxEntries = 4)
        c.put("a", "s1", "bmp1")
        assertEquals("bmp1", c.peek("a"))
        assertNull(c.peek("b"))
    }

    @Test
    fun a_new_stamp_replaces_the_old_value() {
        val c = AddClipThumbCache<String>(maxEntries = 4)
        c.put("a", "s1", "old")
        c.put("a", "s2", "new")
        assertEquals(1, c.size)
        assertEquals("new", c.get("a", "s2"))
        assertNull(c.get("a", "s1"))
    }

    @Test
    fun invalidate_drops_one_entry() {
        val c = AddClipThumbCache<String>(maxEntries = 4)
        c.put("a", "s", "x")
        c.put("b", "s", "y")
        c.invalidate("a")
        assertNull(c.peek("a"))
        assertEquals("y", c.get("b", "s"))
        c.invalidate("never-there") // no-op
        assertEquals(1, c.size)
    }

    @Test
    fun cache_is_bounded_and_drops_the_oldest_first() {
        val c = AddClipThumbCache<String>(maxEntries = 3)
        for (id in listOf("a", "b", "c", "d", "e")) c.put(id, "s", "v-$id")
        assertEquals(3, c.size)
        assertNull(c.peek("a"))
        assertNull(c.peek("b"))
        assertEquals("v-c", c.peek("c"))
        assertEquals("v-e", c.peek("e"))
    }

    @Test
    fun refreshing_an_entry_makes_it_the_newest() {
        val c = AddClipThumbCache<String>(maxEntries = 2)
        c.put("a", "s", "1")
        c.put("b", "s", "2")
        c.put("a", "s2", "1b") // a is now newest
        c.put("c", "s", "3") // evicts b, not a
        assertNull(c.peek("b"))
        assertEquals("1b", c.peek("a"))
    }

    @Test
    fun default_cache_limit_is_48() {
        val c = AddClipThumbCache<Int>()
        for (i in 0 until 100) c.put("id$i", "s", i)
        assertEquals(48, c.size)
        assertNull(c.peek("id51"))
        assertEquals(52, c.peek("id52"))
    }

    @Test
    fun a_degenerate_limit_still_holds_one_entry() {
        val c = AddClipThumbCache<String>(maxEntries = 0)
        c.put("a", "s", "x")
        assertEquals(1, c.size)
    }
}
