package com.ritim.ritimcraw.ui.library

import com.ritim.ritimcraw.data.VideoTree
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [FolderSort] tests (owner request 2026-11-28): each key in each
 * direction, the always-ascending name tiebreak, and the nulls-last
 * rule ("unknown does not measure" — a provider that did not report a
 * size/date never claims a rank a measured file deserves). The record
 * helper is the [VideoTree.VideoDocument] shape with the sort fields as
 * named args.
 */
class FolderSortTest {

    private fun doc(
        name: String,
        size: Long? = null,
        date: Long? = null,
    ) = VideoTree.VideoDocument(
        displayName = name,
        uri = "content://x/$name",
        sizeBytes = size,
        lastModifiedMs = date,
    )

    private fun names(list: List<VideoTree.VideoDocument>): List<String> =
        list.map { it.displayName }

    // ---- NAME ----

    @Test
    fun name_ascending_sorts_case_insensitively() {
        // The LibrarySort name rule: a name is user-facing text, so
        // "b.mp4" belongs between "A.mp4" and "c.mp4".
        val list = listOf(
            doc("beach.mp4", size = 1, date = 1),
            doc("Apple.dng", size = 2, date = 2),
            doc("city.mp4", size = 3, date = 3),
        )
        assertEquals(
            listOf("Apple.dng", "beach.mp4", "city.mp4"),
            names(FolderSort.apply(list, FolderSort.Key.NAME, ascending = true)),
        )
    }

    @Test
    fun name_descending_reverses_the_field() {
        val list = listOf(
            doc("a.mp4", size = 1, date = 1),
            doc("b.mp4", size = 2, date = 2),
            doc("c.mp4", size = 3, date = 3),
        )
        assertEquals(
            listOf("c.mp4", "b.mp4", "a.mp4"),
            names(FolderSort.apply(list, FolderSort.Key.NAME, ascending = false)),
        )
    }

    @Test
    fun name_sort_ignores_size_and_date() {
        // The NAME key orders by NAME only — a size/date difference must
        // not leak into the ordering (the fields ride the same record).
        val list = listOf(
            doc("z.mp4", size = 1, date = 100),
            doc("a.mp4", size = 999, date = 200),
        )
        assertEquals(
            listOf("a.mp4", "z.mp4"),
            names(FolderSort.apply(list, FolderSort.Key.NAME, ascending = true)),
        )
    }

    // ---- SIZE ----

    @Test
    fun size_ascending_orders_by_bytes() {
        val list = listOf(
            doc("huge.mcraw", size = 900_000_000),
            doc("tiny.mp4", size = 900),
            doc("mid.mp4", size = 90_000),
        )
        assertEquals(
            listOf("tiny.mp4", "mid.mp4", "huge.mcraw"),
            names(FolderSort.apply(list, FolderSort.Key.SIZE, ascending = true)),
        )
    }

    @Test
    fun size_descending_reverses_the_field() {
        val list = listOf(
            doc("tiny.mp4", size = 900),
            doc("huge.mcraw", size = 900_000_000),
        )
        assertEquals(
            listOf("huge.mcraw", "tiny.mp4"),
            names(FolderSort.apply(list, FolderSort.Key.SIZE, ascending = false)),
        )
    }

    @Test
    fun size_ties_break_by_name_ascending() {
        val list = listOf(
            doc("c.mp4", size = 5_000),
            doc("a.mp4", size = 5_000),
            doc("b.mp4", size = 5_000),
        )
        assertEquals(
            listOf("a.mp4", "b.mp4", "c.mp4"),
            names(FolderSort.apply(list, FolderSort.Key.SIZE, ascending = true)),
        )
    }

    @Test
    fun size_ties_still_name_ascending_when_descending() {
        // The LibrarySort rule verbatim: the tiebreak never flips with
        // the direction.
        val list = listOf(
            doc("c.mp4", size = 5_000),
            doc("a.mp4", size = 5_000),
            doc("z.mp4", size = 9_000),
            doc("b.mp4", size = 5_000),
        )
        assertEquals(
            listOf("z.mp4", "a.mp4", "b.mp4", "c.mp4"),
            names(FolderSort.apply(list, FolderSort.Key.SIZE, ascending = false)),
        )
    }

    @Test
    fun unknown_size_sorts_last_when_ascending() {
        // Nulls-last: an unmeasured file never claims the front rank a
        // 0-byte fake would have taken.
        val list = listOf(
            doc("unknown.mcraw"),
            doc("known.mp4", size = 100),
        )
        assertEquals(
            listOf("known.mp4", "unknown.mcraw"),
            names(FolderSort.apply(list, FolderSort.Key.SIZE, ascending = true)),
        )
    }

    @Test
    fun unknown_size_sorts_last_when_descending() {
        // ...and never the top of a descending size order either — the
        // rule holds in BOTH directions.
        val list = listOf(
            doc("unknown.mcraw"),
            doc("known.mp4", size = 100),
        )
        assertEquals(
            listOf("known.mp4", "unknown.mcraw"),
            names(FolderSort.apply(list, FolderSort.Key.SIZE, ascending = false)),
        )
    }

    @Test
    fun all_unknown_sizes_fall_through_to_the_name_tiebreak() {
        // null-vs-null compares equal, so the name tiebreak takes over
        // — not the enumeration accident.
        val list = listOf(
            doc("c.mp4"),
            doc("a.mp4"),
            doc("b.mp4"),
        )
        assertEquals(
            listOf("a.mp4", "b.mp4", "c.mp4"),
            names(FolderSort.apply(list, FolderSort.Key.SIZE, ascending = true)),
        )
    }

    // ---- DATE ----

    @Test
    fun date_ascending_orders_oldest_first() {
        val list = listOf(
            doc("newest.mp4", date = 300),
            doc("oldest.mp4", date = 100),
            doc("mid.mp4", date = 200),
        )
        assertEquals(
            listOf("oldest.mp4", "mid.mp4", "newest.mp4"),
            names(FolderSort.apply(list, FolderSort.Key.DATE, ascending = true)),
        )
    }

    @Test
    fun date_descending_orders_newest_first() {
        val list = listOf(
            doc("oldest.mp4", date = 100),
            doc("newest.mp4", date = 300),
        )
        assertEquals(
            listOf("newest.mp4", "oldest.mp4"),
            names(FolderSort.apply(list, FolderSort.Key.DATE, ascending = false)),
        )
    }

    @Test
    fun date_ties_break_by_name_ascending() {
        val list = listOf(
            doc("c.mp4", date = 5_000),
            doc("a.mp4", date = 5_000),
            doc("b.mp4", date = 5_000),
        )
        assertEquals(
            listOf("a.mp4", "b.mp4", "c.mp4"),
            names(FolderSort.apply(list, FolderSort.Key.DATE, ascending = true)),
        )
    }

    @Test
    fun unknown_date_sorts_last_in_both_directions() {
        val unknownFirst = listOf(
            doc("unknown.mcraw"),
            doc("known.mp4", date = 100),
        )
        assertEquals(
            listOf("known.mp4", "unknown.mcraw"),
            names(FolderSort.apply(unknownFirst, FolderSort.Key.DATE, ascending = true)),
        )
        assertEquals(
            listOf("known.mp4", "unknown.mcraw"),
            names(FolderSort.apply(unknownFirst, FolderSort.Key.DATE, ascending = false)),
        )
    }

    // ---- degenerate shapes ----

    @Test
    fun empty_folder_stays_empty() {
        assertEquals(
            emptyList<VideoTree.VideoDocument>(),
            FolderSort.apply(emptyList(), FolderSort.Key.NAME, ascending = true),
        )
    }

    @Test
    fun single_doc_stays_single() {
        val one = listOf(doc("only.mp4", size = 1, date = 1))
        for (key in FolderSort.Key.entries) {
            for (ascending in listOf(true, false)) {
                assertEquals(
                    listOf("only.mp4"),
                    names(FolderSort.apply(one, key, ascending)),
                )
            }
        }
    }

    @Test
    fun mixed_nulls_and_values_sort_honestly() {
        // The real folder shape: some files report both columns, some
        // report neither (a provider that spells them null), some one.
        // Ascending size: measured ascending, then the unknowns in name
        // order.
        val list = listOf(
            doc("both-new.mp4", size = 40, date = 900),
            doc("size-only.mp4", size = 10),
            doc("neither.mcraw"),
            doc("both-old.mp4", size = 70, date = 100),
        )
        assertEquals(
            listOf("size-only.mp4", "both-new.mp4", "both-old.mp4", "neither.mcraw"),
            names(FolderSort.apply(list, FolderSort.Key.SIZE, ascending = true)),
        )
    }

    // ---- stability ----

    @Test
    fun full_name_ties_keep_enumeration_order() {
        // Same display name: the comparator returns 0 and the stable
        // sort keeps the enumeration order (asserted on uris — the
        // names are identical, so only the uris can show a swap).
        val list = listOf(
            doc("dup.mp4", size = 1, date = 1),
            VideoTree.VideoDocument(
                displayName = "dup.mp4",
                uri = "content://x/dup-elsewhere.mp4",
                sizeBytes = 2,
                lastModifiedMs = 2,
            ),
        )
        assertEquals(
            listOf("content://x/dup.mp4", "content://x/dup-elsewhere.mp4"),
            FolderSort.apply(list, FolderSort.Key.NAME, ascending = true).map { it.uri },
        )
    }

    // ---- the list row's display texts ----

    @Test
    fun size_text_is_empty_for_unknown() {
        // A provider that did not report a size never renders a fake
        // number — the row's date shows alone.
        assertEquals("", FolderSort.sizeText(null))
    }

    @Test
    fun size_text_uses_the_export_report_convention() {
        // MiB spelled MB (2^20), the ExportReport.megabytes convention;
        // under a MiB steps down to KB (2^10).
        assertEquals("0 KB", FolderSort.sizeText(0))
        assertEquals("0 KB", FolderSort.sizeText(512))
        assertEquals("1.0 KB", FolderSort.sizeText(1024))
        assertEquals("10.2 KB", FolderSort.sizeText(10_450))
        assertEquals("100 KB", FolderSort.sizeText(102_400))
        assertEquals("1.5 MB", FolderSort.sizeText(1_572_864))
        assertEquals("35.9 MB", FolderSort.sizeText(37_644_800))
        assertEquals("988 MB", FolderSort.sizeText(1_036_308_480))
    }

    @Test
    fun date_text_is_empty_for_unknown() {
        assertEquals("", FolderSort.dateText(null))
    }

    @Test
    fun date_text_is_stable_for_equal_timestamps_and_nonblank_when_known() {
        // A DEVICE-formatting rule (the locale's own spelling): the
        // JVM tests pin only that a known date is non-blank and that
        // equal timestamps format identically — never an exact
        // locale's text.
        val known = 1_764_596_400_000L // 2025-12-01T05:00:00Z
        val text = FolderSort.dateText(known)
        org.junit.Assert.assertTrue(text.isNotBlank())
        assertEquals(text, FolderSort.dateText(known))
    }
}
