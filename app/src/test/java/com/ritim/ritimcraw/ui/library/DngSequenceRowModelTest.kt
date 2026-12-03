package com.ritim.ritimcraw.ui.library

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.SourceKindRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 7.6: a DNG sequence's Library row and its video routing. */
class DngSequenceRowModelTest {

    @Test
    fun dng_sequence_row_and_rules() {
        val s = MediaSource(
            id = "d1", uri = "file:///data/sources/d1/dngseq.idx", fingerprint = "f", kind = SourceKind.DNG_SEQUENCE,
            access = Access.OK, displayName = "A001.C003", width = 4096, height = 2160,
            frameCount = 240, durationUs = 10_000_000L,
        )
        assertEquals(LibraryRowModel.Badge(LibraryRowModel.BadgeStyle.NEUTRAL, "DNG"), LibraryRowModel.kindBadge(s))
        // A sequence name has no extension: the dot stays.
        assertEquals("A001.C003", LibraryRowModel.listDisplayName(s))
        assertEquals("4096×2160 · 0:10", LibraryRowModel.supportingLine(s, LibraryRowModel.durationText(s)))
        // WP 7.6 lifts the WP 7.3 guards: editor, export, proxy, thumbnail, timeline.
        assertTrue(SourceKindRules.isVideo(s.kind))
        assertTrue(SourceKindRules.opensEditor(s.kind))
        assertTrue(SourceKindRules.canProxy(s.kind))
        assertTrue(SourceKindRules.canAddToTimeline(s.kind))
        assertTrue(SourceKindRules.hasBitmapThumbnail(s.kind))
        assertTrue(LibraryFilter.VIDEO.matches(s))
    }
}
