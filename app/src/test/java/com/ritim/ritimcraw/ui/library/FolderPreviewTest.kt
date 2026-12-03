package com.ritim.ritimcraw.ui.library

import com.ritim.ritimcraw.data.SourceKind
import org.junit.Assert.assertEquals
import org.junit.Test

/** The folder browser's tap-preview routing: only encoded video plays, RAW shows its first frame. */
class FolderPreviewTest {

    @Test
    fun every_kind_maps_to_its_preview_mode() {
        assertEquals(FolderPreviewMode.PLAYER, FolderPreview.modeFor(SourceKind.ENCODED))
        assertEquals(FolderPreviewMode.FIRST_FRAME, FolderPreview.modeFor(SourceKind.MCRAW))
        assertEquals(FolderPreviewMode.FIRST_FRAME, FolderPreview.modeFor(SourceKind.DNG_SEQUENCE))
        assertEquals(FolderPreviewMode.FIRST_FRAME, FolderPreview.modeFor(SourceKind.UNKNOWN))
        assertEquals(FolderPreviewMode.AUDIO, FolderPreview.modeFor(SourceKind.AUDIO))
        assertEquals(FolderPreviewMode.IMAGE, FolderPreview.modeFor(SourceKind.IMAGE))
    }
}
