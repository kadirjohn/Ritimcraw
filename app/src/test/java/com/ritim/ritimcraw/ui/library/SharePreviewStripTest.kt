package com.ritim.ritimcraw.ui.library

import com.ritim.ritimcraw.data.ShareIntents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * TL-I1 · the pure decisions behind the share dialogs' preview strip:
 * which URIs the strip shows (and how many hide behind the "+N" chip),
 * and which shared files are even worth a preview (never a photo, a
 * log, a PDF — only video-shaped files).
 */
class SharePreviewStripTest {

    // ---- plan -------------------------------------------------------------

    @Test
    fun plan_of_nothing_is_empty_with_no_overflow() {
        val plan = SharePreviewStrip.plan(emptyList(), maxVisible = 6)
        assertEquals(emptyList<String>(), plan.visible)
        assertEquals(0, plan.overflow)
    }

    @Test
    fun plan_of_one_shows_it_with_no_overflow() {
        val plan = SharePreviewStrip.plan(listOf("content://a"), maxVisible = 6)
        assertEquals(listOf("content://a"), plan.visible)
        assertEquals(0, plan.overflow)
    }

    @Test
    fun plan_below_the_cap_shows_all_in_order() {
        val uris = listOf("content://c", "content://a", "content://b")
        val plan = SharePreviewStrip.plan(uris, maxVisible = 6)
        assertEquals(uris, plan.visible)
        assertEquals(0, plan.overflow)
    }

    @Test
    fun plan_exactly_at_the_cap_has_no_overflow() {
        val uris = (1..6).map { "content://$it" }
        val plan = SharePreviewStrip.plan(uris, maxVisible = 6)
        assertEquals(uris, plan.visible)
        assertEquals(0, plan.overflow)
    }

    @Test
    fun plan_above_the_cap_keeps_the_first_n_and_counts_the_rest() {
        val uris = (1..10).map { "content://$it" }
        val plan = SharePreviewStrip.plan(uris, maxVisible = 6)
        assertEquals(uris.take(6), plan.visible)
        assertEquals(4, plan.overflow)
    }

    @Test
    fun plan_collapses_repeated_uris_keeping_first_occurrence_order() {
        val uris = listOf("content://a", "content://b", "content://a", "content://c", "content://b")
        val plan = SharePreviewStrip.plan(uris, maxVisible = 6)
        assertEquals(listOf("content://a", "content://b", "content://c"), plan.visible)
        assertEquals(0, plan.overflow)
    }

    @Test
    fun plan_overflow_counts_distinct_uris_only() {
        val uris = listOf("content://1", "content://1", "content://2", "content://3", "content://3")
        val plan = SharePreviewStrip.plan(uris, maxVisible = 2)
        assertEquals(listOf("content://1", "content://2"), plan.visible)
        assertEquals(1, plan.overflow)
    }

    @Test
    fun plan_skips_blank_uris() {
        val plan = SharePreviewStrip.plan(listOf("", "content://a", "  "), maxVisible = 6)
        assertEquals(listOf("content://a"), plan.visible)
        assertEquals(0, plan.overflow)
    }

    @Test
    fun plan_with_a_zero_or_negative_cap_shows_none_and_everything_overflows() {
        val uris = listOf("content://a", "content://b", "content://c")
        for (cap in listOf(0, -3)) {
            val plan = SharePreviewStrip.plan(uris, maxVisible = cap)
            assertEquals(emptyList<String>(), plan.visible)
            assertEquals(3, plan.overflow)
        }
    }

    @Test
    fun plan_with_a_cap_of_one_shows_one_and_overflows_the_rest() {
        val plan = SharePreviewStrip.plan(listOf("content://a", "content://b"), maxVisible = 1)
        assertEquals(listOf("content://a"), plan.visible)
        assertEquals(1, plan.overflow)
    }

    // ---- previewName: the "is it worth a preview" gate ---------------------

    @Test
    fun an_mp4_or_mov_name_previews_under_its_own_name() {
        assertEquals("clip.mp4", SharePreviewStrip.previewName("video/mp4", "clip.mp4"))
        assertEquals("CLIP.MOV", SharePreviewStrip.previewName(null, "CLIP.MOV"))
    }

    @Test
    fun an_mcraw_name_previews_even_under_the_octet_stream_back_door() {
        assertEquals(
            "burst.mcraw",
            SharePreviewStrip.previewName("application/octet-stream", "burst.mcraw"),
        )
    }

    @Test
    fun a_video_mime_with_no_usable_name_previews_as_an_encoded_container() {
        val synthetic = SharePreviewStrip.previewName("video/mp4", null)
        assertEquals("mp4", synthetic!!.substringAfterLast('.'))
        assertEquals(synthetic, SharePreviewStrip.previewName("video/quicktime", "IMG_0001"))
    }

    @Test
    fun a_photo_a_pdf_or_a_log_never_previews() {
        assertNull(SharePreviewStrip.previewName("image/jpeg", "photo.jpg"))
        assertNull(SharePreviewStrip.previewName("application/pdf", "doc.pdf"))
        assertNull(SharePreviewStrip.previewName("application/octet-stream", "notes.bin"))
        assertNull(SharePreviewStrip.previewName("application/octet-stream", null))
        assertNull(SharePreviewStrip.previewName(null, null))
    }

    @Test
    fun dng_and_milog_names_never_preview_even_with_a_video_mime() {
        assertNull(SharePreviewStrip.previewName("video/mp4", "frame.dng"))
        assertNull(SharePreviewStrip.previewName("video/mp4", "gyro.milog"))
    }

    @Test
    fun an_image_named_like_a_video_still_previews_by_its_extension() {
        // The name decides when it speaks: the same extension rule the
        // folder browser routes by. (The byte gate rejects it at import.)
        assertEquals("a.mp4", SharePreviewStrip.previewName("image/jpeg", "a.mp4"))
    }

    // ---- target: the per-URI resolution the dialog tiles run -------------

    @Test
    fun target_carries_the_display_name_and_the_preview_name() {
        val t = SharePreviewStrip.target("video/mp4", "video/*", "clip.mp4")
        assertEquals("clip.mp4", t.displayName)
        assertEquals("clip.mp4", t.previewName)
    }

    @Test
    fun target_prefers_the_providers_own_mime_over_the_intents_hint() {
        // The intent says video, the provider says it is a PDF: no preview.
        val t = SharePreviewStrip.target("application/pdf", "video/*", "doc")
        assertEquals("doc", t.displayName)
        assertNull(t.previewName)
    }

    @Test
    fun target_falls_back_on_the_intents_mime_when_the_provider_is_silent() {
        val t = SharePreviewStrip.target(null, "video/mp4", null)
        assertNull(t.displayName)
        assertEquals("mp4", t.previewName!!.substringAfterLast('.'))
    }

    @Test
    fun target_of_an_unknown_file_has_no_preview() {
        val t = SharePreviewStrip.target(null, null, null)
        assertNull(t.displayName)
        assertNull(t.previewName)
    }

    // ---- the byte gate (audit finding #1) ----------------------------------
    // A preview must never feed an UNVERIFIED shared file to the decoder:
    // the name/MIME verdict is only a hint, the file's own head bytes
    // (ShareIntents.sniff — the import's own gate) decide.

    private val mp4Target = SharePreviewStrip.Target(displayName = "a.mp4", previewName = "a.mp4")

    @Test
    fun gate_keeps_the_preview_for_an_encoded_container() {
        val t = SharePreviewStrip.gateBySniff(mp4Target, ShareIntents.Sniff.ENCODED)
        assertEquals("a.mp4", t.previewName)
        assertEquals("a.mp4", t.displayName)
    }

    @Test
    fun gate_keeps_the_preview_for_an_mcraw_container() {
        val t = SharePreviewStrip.gateBySniff(
            SharePreviewStrip.Target("c.mcraw", "c.mcraw"),
            ShareIntents.Sniff.MCRAW,
        )
        assertEquals("c.mcraw", t.previewName)
    }

    @Test
    fun gate_drops_the_preview_when_the_bytes_are_not_a_clip() {
        // a "video.mp4" that is really a JPEG / text / garbage: UNKNOWN
        val t = SharePreviewStrip.gateBySniff(mp4Target, ShareIntents.Sniff.UNKNOWN)
        assertNull(t.previewName)
        // the tile's accessibility label survives (the file is still named)
        assertEquals("a.mp4", t.displayName)
    }

    @Test
    fun gate_drops_the_preview_for_a_dng_even_under_a_video_name() {
        // DNG imports through the MCRAW path but the preview engine does
        // not develop it: a DNG under an .mp4 name earns no preview.
        val t = SharePreviewStrip.gateBySniff(mp4Target, ShareIntents.Sniff.DNG)
        assertNull(t.previewName)
    }

    @Test
    fun gate_leaves_an_already_refused_target_refused() {
        val refused = SharePreviewStrip.Target("pic.jpg", null)
        for (sniffed in ShareIntents.Sniff.values()) {
            assertNull(SharePreviewStrip.gateBySniff(refused, sniffed).previewName)
        }
    }
}
