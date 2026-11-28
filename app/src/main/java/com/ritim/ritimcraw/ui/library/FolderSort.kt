package com.ritim.ritimcraw.ui.library

import com.ritim.ritimcraw.data.VideoTree

/**
 * The folder import browser's ordering rule (owner request 2026-11-28:
 * "sort by.. seçenekleri olmalı, size, ad vs."), pure and JVM-testable —
 * the [LibrarySort] twin for [VideoTree.VideoDocument]. The composable
 * stays a thin shell; the ordering is one call on every composition.
 *
 * The three keys map to the DOCUMENT's own columns (the same child query
 * fills them):
 *  - NAME -> the display name, case-folded (the [LibrarySort] name rule:
 *    a name is user-facing text, "b.mp4" belongs between "A.mp4" and
 *    "C.mp4", not after both).
 *  - SIZE -> [VideoTree.VideoDocument.sizeBytes] (null = the provider
 *    did not report one).
 *  - DATE -> [VideoTree.VideoDocument.lastModifiedMs] (null = same).
 *
 * NULLS SORT LAST IN BOTH DIRECTIONS ("unknown does not measure"): a
 * file with no size is not the smallest nor the largest — it is
 * UNMEASURED, so it never claims a rank a measured file deserves. The
 * same holds for a null date. A fake-0 model would pin every unknown to
 * one end; null-last keeps the measured ordering intact whatever the
 * direction.
 *
 * Direction: [ascending] false reverses the CHOSEN FIELD's comparison
 * only — the name tiebreak stays ascending in BOTH directions (the
 * [LibrarySort] determinism rule), so two files with the same size are
 * always in name order, never in whatever order a stable sort left
 * them. For NAME itself the tiebreak is the same value (a full name tie
 * falls through to the stable enumeration order).
 */
object FolderSort {

    /** The browser's sort fields (the menu's own order). */
    enum class Key { NAME, SIZE, DATE }

    /** The never-touched default: name ascending (a folder scans in
     *  provider order; the browser names that state honestly by
     *  always having A-Z as its baseline). */
    val DEFAULT_KEY: Key = Key.NAME
    const val DEFAULT_ASCENDING: Boolean = true

    /**
     * The visible folder's order for the given key + direction. Pure:
     * no mutation, no state — the browser calls it on every
     * composition with the enumeration's docs and the toolbar's
     * remembered pair.
     */
    fun apply(
        docs: List<VideoTree.VideoDocument>,
        key: Key,
        ascending: Boolean,
    ): List<VideoTree.VideoDocument> {
        // DIRECTION vs NULL-PLACEMENT: the direction flips ONLY the
        // known-vs-known comparison. Flipping the whole field result
        // would flip the null side too (a null would jump from last to
        // FIRST in descending — the opposite of the rule), so the null
        // test is applied AFTER the direction: known values compare
        // through the directed comparator, and any null-vs-known /
        // known-vs-null pair resolves straight to nulls-last, never
        // through the negation.
        // The name TIEBREAK: ALWAYS ascending in both directions (the
        // LibrarySort rule) — descending flips the chosen field, never
        // the tiebreak, so two equal-size files stay in name order.
        val nameTiebreak: (VideoTree.VideoDocument, VideoTree.VideoDocument) -> Int =
            { a, b -> nameOf(a).compareTo(nameOf(b)) }
        val knownCompare: (Long, Long) -> Int =
            if (ascending) { x, y -> x.compareTo(y) } else { x, y -> y.compareTo(x) }
        val field: (VideoTree.VideoDocument, VideoTree.VideoDocument) -> Int = when (key) {
            // NAME's own field comparison carries the direction; its
            // tiebreak is the same value (a full name tie falls through
            // to the stable enumeration order).
            Key.NAME -> if (ascending) nameTiebreak else { a, b -> -nameTiebreak(a, b) }
            Key.SIZE -> { a, b -> nullsLast(a.sizeBytes, b.sizeBytes, knownCompare) }
            Key.DATE -> { a, b -> nullsLast(a.lastModifiedMs, b.lastModifiedMs, knownCompare) }
        }
        return docs.sortedWith { a, b ->
            field(a, b).let { if (it != 0) it else nameTiebreak(a, b) }
        }
    }

    /**
     * The tiebreak's (and NAME's) value: the display name, case-folded
     * — one definition so the name ordering is identical in both
     * places (the [LibrarySort.nameOf] rule).
     */
    private fun nameOf(doc: VideoTree.VideoDocument): String =
        doc.displayName.lowercase()

    /**
     * Nulls-last comparison: both non-null compare through [compare];
     * a null always sorts AFTER the other, in every direction (the
     * caller reverses the FIELD result, and null-vs-null returns 0 so
     * the tiebreak takes over).
     */
    private inline fun nullsLast(
        a: Long?,
        b: Long?,
        compare: (Long, Long) -> Int,
    ): Int = when {
        a == null && b == null -> 0
        a == null -> 1
        b == null -> -1
        else -> compare(a, b)
    }

    /**
     * The list row's size text (pure, JVM-tested): "1.2 MB" style, the
     * export report's own [com.ritim.ritimcraw.export.ExportReport]
     * megabytes convention (MiB spelled MB, 2^20) — a folder file's row
     * reads in the unit the rest of the app already shows. Bytes under
     * a MiB show in KB (the same 2^10 step down), 0 bytes is the honest
     * "0 KB", and NULL is an empty string (the row's date shows alone —
     * an unknown size never renders a fake number).
     */
    fun sizeText(sizeBytes: Long?): String {
        if (sizeBytes == null) return ""
        val kib = sizeBytes / 1024.0
        if (kib < 1.0) return "0 KB"
        if (kib < 1024.0) {
            return if (kib >= 100.0) {
                String.format(java.util.Locale.ROOT, "%.0f KB", kib)
            } else {
                String.format(java.util.Locale.ROOT, "%.1f KB", kib)
            }
        }
        val mib = sizeBytes / 1_048_576.0
        return if (mib >= 100.0) {
            String.format(java.util.Locale.ROOT, "%.0f MB", mib)
        } else {
            String.format(java.util.Locale.ROOT, "%.1f MB", mib)
        }
    }

    /**
     * The list row's date text (pure, JVM-tested): the locale's own
     * MEDIUM date + SHORT time through
     * [java.text.DateFormat.getDateTimeInstance] — the device's own
     * calendar spelling, not a hardcoded "2026-11-28" shape, and the
     * user's 12/24-hour preference for free. NULL is an empty string
     * (the row's size shows alone). Note: a DEVICE-formatting rule, so
     * the JVM tests pin only the null/blank behavior and the non-blank
     * shape's stability across equal timestamps — never an exact
     * locale's text.
     */
    fun dateText(lastModifiedMs: Long?): String {
        if (lastModifiedMs == null) return ""
        return java.text.DateFormat.getDateTimeInstance(
            java.text.DateFormat.MEDIUM,
            java.text.DateFormat.SHORT,
        ).format(java.util.Date(lastModifiedMs))
    }
}
