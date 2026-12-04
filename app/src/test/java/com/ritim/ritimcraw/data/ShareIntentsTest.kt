package com.ritim.ritimcraw.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ShareIntents tests (F-01, the pure rules — the VideoTreeTest shape:
 * the intent ADAPTER is device-gated, everything JVM-testable is
 * tested here). What each half proves:
 *
 *  - THE MIME SET: the claimed set matches the report's [R-T8] list
 *    exactly, wildcards match their family (video/mp4, video/quicktime,
 *    a DNG spelled image/tiff, audio since WP 2.2), and unclaimed types
 *    (text/plain, application/pdf, a null/blank) answer false — a text share never enters
 *    the import flow.
 *  - THE COLLECTION: each of the three carrying places (VIEW data,
 *    EXTRA_STREAM single + multiple, ClipData items) is collected,
 *    duplicates across places collapse (order-preserving), a blank or
 *    null entry is skipped, and a request with NO uri is null (the
 *    EXTRA_TEXT-only share, the non-share action).
 *  - THE BYTE GATE (the [R-T8] core — the accept decision is the
 *    FILE's bytes): a real MCRAW head ("MOTION " + version 3), a DNG
 *    (byte-order + magic 42 + IFD0 with the DNGVersion tag) in BOTH
 *    byte orders, an ftyp container head, a JPEG / PNG as IMAGE (WP 2.2,
 *    MediaSignaturesTest covers the full audio / image table), and the
 *    honest rejects — a plain TIFF (no DNGVersion), a version-4 MCRAW
 *    (the decoder accepts version 3 only), a text file through
 *    the octet-stream back door, an empty head, a truncated-but-real
 *    MCRAW prefix (honestly UNKNOWN — never a crash).
 *  - THE KIND ROUTING: MCRAW/DNG -> MCRAW (the DNG-through-MCRAW
 *    contract, VideoTree's .dng rule), ENCODED -> ENCODED, UNKNOWN ->
 *    null (the reject — the file never reaches the library).
 *
 * The byte fixtures are SYNTHETIC: real header constants (the
 * motioncam Container.hpp spellings, the TIFF magic and tag values)
 * assembled in the test, not copied media — no third-party content.
 */
class ShareIntentsTest {

    // ---- the claimed mime set -------------------------------------------

    @Test
    fun claimed_mimes_match_the_r_t8_design_exactly() {
        assertEquals(
            setOf("video/*", "audio/*", "image/*", "image/x-adobe-dng", "application/octet-stream"),
            ShareIntents.CLAIMED_MIMES,
        )
    }

    @Test
    fun wildcards_claim_their_family() {
        listOf(
            "video/mp4", "video/quicktime", "video/x-matroska", "VIDEO/MP4",
            "image/tiff", "image/x-adobe-dng", "image/png",
            "application/octet-stream",
            // WP 2.2: audio sources.
            "audio/mpeg", "audio/mp4", "AUDIO/FLAC",
        ).forEach { mime ->
            assertTrue("$mime should be claimed", ShareIntents.isClaimedMime(mime))
        }
    }

    @Test
    fun unclaimed_and_missing_mimes_are_refused() {
        listOf(
            "text/plain", "application/pdf",
            "", "   ", null,
        ).forEach { mime ->
            assertFalse("${mime ?: "null"} must not be claimed", ShareIntents.isClaimedMime(mime))
        }
    }

    @Test
    fun every_image_subtype_is_claimed_by_the_wildcard() {
        // The wildcard claims the WHOLE family — an image/svg+xml share
        // matches too, and the BYTE GATE (not the mime) rejects the file
        // itself. That is the [R-T8] design: the filter claims broadly,
        // the bytes decide.
        listOf("image/svg+xml", "image/heic", "image/webp").forEach { mime ->
            assertTrue("$mime should be claimed by the image wildcard", ShareIntents.isClaimedMime(mime))
        }
    }

    @Test
    fun the_actions_cover_send_multiple_and_view() {
        assertEquals(
            setOf(
                "android.intent.action.SEND",
                "android.intent.action.SEND_MULTIPLE",
                "android.intent.action.VIEW",
            ),
            ShareIntents.ACTIONS,
        )
    }

    // ---- S-CONF · the multi-share confirmation rule ----------------------

    @Test
    fun an_empty_uri_list_never_asks() {
        // [collect] never hands out an empty list (it answers null), but the
        // rule must stay honest on its own: nothing to import, no dialog.
        assertNull(ShareIntents.multiShareConfirmation(emptyList()))
    }

    @Test
    fun a_single_uri_share_keeps_the_existing_no_dialog_path() {
        // One file = the current behavior: import, then the single-clip
        // editor-or-timeline question. No pre-import confirmation.
        assertNull(
            ShareIntents.multiShareConfirmation(listOf("content://file/clip.mcraw")),
        )
    }

    @Test
    fun two_uris_ask_before_importing_with_the_count() {
        assertEquals(
            2,
            ShareIntents.multiShareConfirmation(
                listOf("content://file/a.mcraw", "content://file/b.mcraw"),
            ),
        )
    }

    @Test
    fun three_uris_ask_before_importing_with_the_count() {
        assertEquals(
            3,
            ShareIntents.multiShareConfirmation(
                listOf("content://file/a.mp4", "content://file/b.mcraw", "content://file/c.dng"),
            ),
        )
    }

    // ---- the uri collection ---------------------------------------------

    @Test
    fun an_action_view_data_uri_is_collected() {
        val r = ShareIntents.collect(
            action = "android.intent.action.VIEW",
            mime = "video/mp4",
            data = "content://media/external/video/42",
            extraStreams = emptyList(),
            clipUris = emptyList(),
        )
        assertNotNull(r)
        assertEquals(listOf("content://media/external/video/42"), r!!.uris)
        assertEquals("video/mp4", r.mime)
    }

    @Test
    fun an_extra_stream_single_share_is_collected() {
        val r = ShareIntents.collect(
            action = "android.intent.action.SEND",
            mime = "application/octet-stream",
            data = null,
            extraStreams = listOf("content://file/clip.mcraw"),
            clipUris = emptyList(),
        )
        assertNotNull(r)
        assertEquals(listOf("content://file/clip.mcraw"), r!!.uris)
    }

    @Test
    fun a_send_multiple_batch_is_collected_in_order() {
        val r = ShareIntents.collect(
            action = "android.intent.action.SEND_MULTIPLE",
            mime = "video/*",
            data = null,
            extraStreams = listOf(
                "content://file/a.mp4",
                "content://file/b.mp4",
                "content://file/c.mcraw",
            ),
            clipUris = emptyList(),
        )
        assertNotNull(r)
        assertEquals(
            listOf("content://file/a.mp4", "content://file/b.mp4", "content://file/c.mcraw"),
            r!!.uris,
        )
    }

    @Test
    fun clip_data_uris_are_collected() {
        val r = ShareIntents.collect(
            action = "android.intent.action.SEND",
            mime = "image/x-adobe-dng",
            data = null,
            extraStreams = emptyList(),
            clipUris = listOf("content://file/frame.dng", "content://file/frame2.dng"),
        )
        assertNotNull(r)
        assertEquals(2, r!!.uris.size)
    }

    @Test
    fun the_same_uri_across_places_dedupes_keeping_first_order() {
        // The chooser's classic re-packaging: EXTRA_STREAM and ClipData
        // carry the SAME document. One import, never two.
        val r = ShareIntents.collect(
            action = "android.intent.action.SEND",
            mime = "video/mp4",
            data = "content://media/42",
            extraStreams = listOf("content://media/99", "content://media/42"),
            clipUris = listOf("content://media/99", "content://media/13"),
        )
        assertNotNull(r)
        assertEquals(
            listOf("content://media/42", "content://media/99", "content://media/13"),
            r!!.uris,
        )
    }

    @Test
    fun blank_and_null_entries_are_skipped() {
        val r = ShareIntents.collect(
            action = "android.intent.action.SEND",
            mime = "application/octet-stream",
            data = "  ",
            extraStreams = listOf(null, "", "content://file/x"),
            clipUris = listOf(null, "content://file/y"),
        )
        assertNotNull(r)
        assertEquals(listOf("content://file/x", "content://file/y"), r!!.uris)
    }

    @Test
    fun a_request_with_no_uri_at_all_is_null() {
        // EXTRA_TEXT-only: text, never an import.
        assertNull(
            ShareIntents.collect(
                action = "android.intent.action.SEND",
                mime = "text/plain",
                data = null,
                extraStreams = emptyList(),
                clipUris = emptyList(),
            ),
        )
    }

    @Test
    fun a_non_share_action_is_null() {
        assertNull(
            ShareIntents.collect(
                action = "android.intent.action.MAIN",
                mime = null,
                data = "content://media/42",
                extraStreams = emptyList(),
                clipUris = emptyList(),
            ),
        )
        assertNull(
            ShareIntents.collect(
                action = null,
                mime = "video/mp4",
                data = "content://media/42",
                extraStreams = emptyList(),
                clipUris = emptyList(),
            ),
        )
    }

    // ---- the byte gate: MCRAW --------------------------------------------

    @Test
    fun a_real_mcraw_header_is_accepted() {
        val head = ByteArray(64)
        "MOTION ".toByteArray().copyInto(head, 0)
        head[7] = 3
        assertEquals(ShareIntents.Sniff.MCRAW, ShareIntents.sniff(head, 4_000_000_000L))
    }

    @Test
    fun a_version_four_mcraw_is_honestly_unknown() {
        // The decoder accepts version 3 only (Container.hpp); a future
        // version-4 file is not something we can open.
        val head = ByteArray(64)
        "MOTION ".toByteArray().copyInto(head, 0)
        head[7] = 4
        assertEquals(ShareIntents.Sniff.UNKNOWN, ShareIntents.sniff(head, 4_000_000L))
    }

    @Test
    fun an_empty_or_short_head_is_unknown() {
        assertEquals(ShareIntents.Sniff.UNKNOWN, ShareIntents.sniff(ByteArray(0), 100L))
        assertEquals(ShareIntents.Sniff.UNKNOWN, ShareIntents.sniff(ByteArray(4), 100L))
    }

    // ---- the byte gate: DNG / TIFF ---------------------------------------

    /**
     * A minimal little-endian TIFF/DNG head: byte-order mark, magic 42,
     * IFD0 at offset 8 with [entries] 12-byte TIFF entries. The tag
     * [dngVersionTag] (default: DNGVersion, 50706) makes it a DNG; any
     * other tags make it a plain TIFF.
     */
    private fun tiffHead(
        little: Boolean,
        tags: Map<Int, Int>,
        fileSize: Long = 10_000_000L,
    ): ByteArray {
        val head = ByteArray(256)
        if (little) {
            head[0] = 'I'.code.toByte(); head[1] = 'I'.code.toByte()
            head[2] = 0x2A; head[3] = 0x00
            head[4] = 8; head[5] = 0; head[6] = 0; head[7] = 0
        } else {
            head[0] = 'M'.code.toByte(); head[1] = 'M'.code.toByte()
            head[2] = 0x00; head[3] = 0x2A
            head[4] = 0; head[5] = 0; head[6] = 0; head[7] = 8
        }
        fun put16(at: Int, v: Int) {
            if (little) {
                head[at] = (v and 0xFF).toByte(); head[at + 1] = ((v shr 8) and 0xFF).toByte()
            } else {
                head[at] = ((v shr 8) and 0xFF).toByte(); head[at + 1] = (v and 0xFF).toByte()
            }
        }
        put16(8, tags.size)
        var at = 10
        for ((tag, type) in tags) {
            put16(at, tag)
            put16(at + 2, type)
            // count + value: zeros are fine — the sniff reads tag/type only.
            at += 12
        }
        return head
    }

    @Test
    fun a_little_endian_dng_with_dng_version_is_accepted() {
        val head = tiffHead(
            little = true,
            tags = mapOf(
                256 to 3,      // ImageWidth
                257 to 3,      // ImageLength
                258 to 3,      // BitsPerSample
                50706 to 1,    // DNGVersion (the DNG marker)
            ),
        )
        assertEquals(ShareIntents.Sniff.DNG, ShareIntents.sniff(head, 10_000_000L))
    }

    @Test
    fun a_big_endian_dng_with_dng_version_is_accepted() {
        val head = tiffHead(
            little = false,
            tags = mapOf(
                256 to 3,
                50706 to 1,
            ),
        )
        assertEquals(ShareIntents.Sniff.DNG, ShareIntents.sniff(head, 10_000_000L))
    }

    @Test
    fun a_plain_tiff_without_dng_version_is_rejected() {
        // A TIFF photo shared through the image-wildcard door is not a DNG —
        // honestly UNKNOWN, never imported to fail at open.
        val head = tiffHead(
            little = true,
            tags = mapOf(
                256 to 3, 257 to 3, 258 to 3, 259 to 3, 262 to 3,
            ),
        )
        assertEquals(ShareIntents.Sniff.UNKNOWN, ShareIntents.sniff(head, 10_000_000L))
    }

    @Test
    fun a_tiff_signature_with_an_impossible_ifd_offset_is_rejected() {
        // The IFD0 offset must be >= 8 and inside the file: a corrupt
        // offset is UNKNOWN, never a crash.
        val head = ByteArray(64)
        head[0] = 'I'.code.toByte(); head[1] = 'I'.code.toByte()
        head[2] = 0x2A; head[3] = 0x00
        // offset 4 = 1 (below the 8-byte header itself)
        head[4] = 1
        assertEquals(ShareIntents.Sniff.UNKNOWN, ShareIntents.sniff(head, 10_000_000L))
    }

    @Test
    fun a_head_too_short_to_walk_the_ifd_accepts_on_the_signature() {
        // The [R-T8] tolerance bar: the signature is real but the IFD
        // entries do not fit in the sniffed head — accept (the open
        // decides), never a crash, never a silent reject of a real DNG.
        val head = ByteArray(10)
        head[0] = 'I'.code.toByte(); head[1] = 'I'.code.toByte()
        head[2] = 0x2A; head[3] = 0x00
        head[4] = 8 // IFD at 8: count bytes sit at 8..9 but entries run past the head
        head[8] = 0x10; head[9] = 0x00 // 16 entries -> far past 10 bytes
        assertEquals(ShareIntents.Sniff.DNG, ShareIntents.sniff(head, 10_000_000L))
    }

    @Test
    fun an_unknown_file_size_skips_the_size_sanity_checks() {
        // The provider would not spell SIZE (-1): the signature checks
        // still run — never a fake "too small" reject.
        val head = tiffHead(little = true, tags = mapOf(50706 to 1))
        assertEquals(ShareIntents.Sniff.DNG, ShareIntents.sniff(head, -1L))
        val mcraw = ByteArray(64)
        "MOTION ".toByteArray().copyInto(mcraw, 0)
        mcraw[7] = 3
        assertEquals(ShareIntents.Sniff.MCRAW, ShareIntents.sniff(mcraw, -1L))
    }

    // ---- the byte gate: encoded containers --------------------------------

    @Test
    fun an_ftyp_container_head_is_accepted() {
        val head = ByteArray(64)
        // ISO-BMFF: 4-byte box size, then the box type "ftyp" at 4,
        // then brand + version + compatible brands.
        head[0] = 0; head[1] = 0; head[2] = 0; head[3] = 0x18
        "ftyp".toByteArray().copyInto(head, 4)
        "isom".toByteArray().copyInto(head, 8)
        assertEquals(ShareIntents.Sniff.ENCODED, ShareIntents.sniff(head, 2_000_000L))
    }

    @Test
    fun a_quicktime_mov_ftyp_head_is_accepted() {
        val head = ByteArray(64)
        head[3] = 0x20
        "ftyp".toByteArray().copyInto(head, 4)
        "qt  ".toByteArray().copyInto(head, 8)
        assertEquals(ShareIntents.Sniff.ENCODED, ShareIntents.sniff(head, 2_000_000L))
    }

    // ---- the honest rejects -------------------------------------------------

    @Test
    fun a_jpeg_is_an_image_since_wp_2_2() {
        val head = ByteArray(64)
        head[0] = 0xFF.toByte(); head[1] = 0xD8.toByte(); head[2] = 0xFF.toByte()
        assertEquals(ShareIntents.Sniff.IMAGE, ShareIntents.sniff(head, 4_000_000L))
        assertEquals(SourceKind.IMAGE, ShareIntents.kindFor(ShareIntents.Sniff.IMAGE))
    }

    @Test
    fun a_png_is_an_image_since_wp_2_2() {
        val head = ByteArray(64)
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        sig.copyInto(head, 0)
        assertEquals(ShareIntents.Sniff.IMAGE, ShareIntents.sniff(head, 4_000_000L))
    }

    @Test
    fun a_text_file_through_the_octet_stream_back_door_is_rejected() {
        val head = "Hello, world! This is a text file.".toByteArray()
        assertEquals(ShareIntents.Sniff.UNKNOWN, ShareIntents.sniff(head, 40L))
    }

    @Test
    fun a_truncated_mcraw_prefix_shorter_than_the_header_is_unknown() {
        // 6 bytes of "MOTION " — the file was cut before the header
        // could even be read: honestly UNKNOWN, never a partial match.
        assertEquals(ShareIntents.Sniff.UNKNOWN, ShareIntents.sniff("MOTION".toByteArray(), 6L))
    }

    // ---- the kind routing -----------------------------------------------------

    @Test
    fun mcraw_and_dng_route_to_the_mcraw_kind() {
        // DNG imports through the MCRAW path (the VideoTree contract for
        // .dng names: the named-but-future importer means the file lands
        // through the same MCRAW path today).
        assertEquals(SourceKind.MCRAW, ShareIntents.kindFor(ShareIntents.Sniff.MCRAW))
        assertEquals(SourceKind.MCRAW, ShareIntents.kindFor(ShareIntents.Sniff.DNG))
    }

    @Test
    fun an_encoded_container_routes_to_the_encoded_kind() {
        assertEquals(SourceKind.ENCODED, ShareIntents.kindFor(ShareIntents.Sniff.ENCODED))
    }

    @Test
    fun an_unknown_sniff_is_rejected_before_the_library() {
        assertNull(ShareIntents.kindFor(ShareIntents.Sniff.UNKNOWN))
    }

    @Test
    fun the_sniff_head_budget_stays_cheap_against_the_fingerprint() {
        // 4 KiB against the fingerprint's 1 MiB: 256x cheaper for the
        // same one-stream-open shape.
        assertEquals(4096, ShareIntents.SNIFF_HEAD_BYTES)
        assertTrue(ShareIntents.SNIFF_HEAD_BYTES < 1024 * 1024 / 100)
    }
}
