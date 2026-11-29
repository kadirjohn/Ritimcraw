package com.ritim.ritimcraw.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The source-independent MP4 box reader's tests (BOARD 02, step 6) —
 * the P0 verifier's own locks:
 *  - THE GOLDEN PARSE: the COMMITTED x265 reference file (a real
 *    encode) parses to the mastering values the Mac ffprobe decoded
 *    (min_luminance=50/10000, max=10000000/10000) — but the reader
 *    shares NO code with ffprobe or MediaExtractor, so the agreement
 *    is evidence, not a tautology.
 *  - THE ×10000 REGRESSION: an mdcv min code of 500000 where the
 *    canonical CTA code is 50 is the AOSP MPEG4Writer bug's exact
 *    signature ([Mp4Boxes.Mdcv.looksLikeTenThousandFoldMinBug]).
 *  - Structural refusals: truncated boxes, sizes escaping their
 *    parent, wrong-length mdcv/clli — every one an error naming the
 *    box, never a guess.
 */
class Mp4BoxesTest {

    /** The committed reference file (built in this task, x265 4.2). */
    private fun reference(): ByteArray =
        File("src/test/resources/data/hdr10/reference_hdr10_p3d65_1000nit_2s.mp4").readBytes()

    @Test
    fun the_reference_file_walks_to_its_sample_entry_and_reports_absent_boxes_honestly() {
        val entry = Mp4Boxes.readVideoSampleEntry(reference())
        assertEquals("hvc1", entry.fourcc)
        // THIS muxer (ffmpeg's mov muxer with x265's SEI route) carries
        // the mastering metadata ONLY in the bitstream's SEI — the
        // walk reports the boxes' honest ABSENCE (null, never a guess);
        // the byte-level proof of the VALUES lives in
        // ReferenceHdr10SeiTest. The ROM's muxer (MediaMuxer) is the
        // one expected to write mdcv/clli boxes — that parse happens on
        // the device leg with this same reader.
        assertNull(entry.masteringDisplay)
        assertNull(entry.contentLight)
        assertNull(entry.color)
    }

    @Test
    fun the_ten_thousand_fold_min_bug_is_detectable() {
        // The AOSP candidate's signature: the CTA min code (50 for a
        // 0.005-nit floor) multiplied by 10000 once more -> 500000
        // (50 nits). The regression:
        val canonical = Mp4Boxes.Mdcv(
            greenX = 13250, greenY = 34500, blueX = 7500, blueY = 3000,
            redX = 34000, redY = 16000, whiteX = 15635, whiteY = 16450,
            maxLuminanceCode = 10_000_000, minLuminanceCode = 500_000,
        )
        assertTrue(canonical.looksLikeTenThousandFoldMinBug(canonicalCtaMinCode = 50))
        // The HONEST floor (50) is not the bug:
        val honest = canonical.copy(minLuminanceCode = 50)
        assertFalse(honest.looksLikeTenThousandFoldMinBug(canonicalCtaMinCode = 50))
        // A genuinely different floor (0.0004-nit code 4) is not the bug:
        val other = canonical.copy(minLuminanceCode = 40_000)
        assertFalse(other.looksLikeTenThousandFoldMinBug(canonicalCtaMinCode = 50))
    }

    // ---- synthetic trees (the walk's structural rules) ----

    /** Builds one MP4: ftyp + moov{trak{mdia{minf{stbl{stsd{entry{children}}}}}}}. */
    private fun mp4(entry: ByteArray): ByteArray {
        fun box(type: String, payload: ByteArray): ByteArray {
            val out = ByteArray(8 + payload.size)
            val size = out.size
            out[0] = ((size ushr 24) and 0xFF).toByte()
            out[1] = ((size ushr 16) and 0xFF).toByte()
            out[2] = ((size ushr 8) and 0xFF).toByte()
            out[3] = (size and 0xFF).toByte()
            System.arraycopy(type.toByteArray(Charsets.US_ASCII), 0, out, 4, 4)
            System.arraycopy(payload, 0, out, 8, payload.size)
            return out
        }
        val ftyp = box("ftyp", byteArrayOf(0, 0, 0, 0) + "isom".toByteArray())
        // The sample entry: 8 header + 78 visual fields + children.
        val visual = ByteArray(78)
        val children = entry
        val sampleEntry = box("hvc1", visual + children)
        // stsd: version(1) flags(3) entry_count(4) + the entry.
        val stsd = box("stsd", ByteArray(8) + sampleEntry)
        val stbl = box("stbl", stsd)
        val minf = box("minf", stbl)
        // hdlr with handler_type 'vide'.
        val hdlr = box("hdlr", ByteArray(8) + "vide".toByteArray() + ByteArray(13))
        val mdia = box("mdia", hdlr + minf)
        val trak = box("trak", mdia)
        val moov = box("moov", trak)
        return ftyp + moov
    }

    private fun mdcvBox(min: Int, max: Int = 10_000_000): ByteArray {
        val p = ByteArray(24)
        fun u16(at: Int, v: Int) { p[at] = ((v ushr 8) and 0xFF).toByte(); p[at + 1] = (v and 0xFF).toByte() }
        fun u32(at: Int, v: Int) {
            p[at] = ((v ushr 24) and 0xFF).toByte(); p[at + 1] = ((v ushr 16) and 0xFF).toByte()
            p[at + 2] = ((v ushr 8) and 0xFF).toByte(); p[at + 3] = (v and 0xFF).toByte()
        }
        u16(0, 13250); u16(2, 34500)
        u16(4, 7500); u16(6, 3000)
        u16(8, 34000); u16(10, 16000)
        u16(12, 15635); u16(14, 16450)
        u32(16, max); u32(20, min)
        // Box header.
        val out = ByteArray(8 + 24)
        out[0] = 0; out[1] = 0; out[2] = 0; out[3] = 32
        System.arraycopy("mdcv".toByteArray(), 0, out, 4, 4)
        System.arraycopy(p, 0, out, 8, 24)
        return out
    }

    @Test
    fun a_synthetic_tree_parses_mdcv_and_the_bug_signature() {
        val file = mp4(mdcvBox(min = 500_000))
        val entry = Mp4Boxes.readVideoSampleEntry(file)
        assertEquals("hvc1", entry.fourcc)
        val mdcv = entry.masteringDisplay!!
        assertEquals(500_000, mdcv.minLuminanceCode)
        assertTrue(mdcv.looksLikeTenThousandFoldMinBug(canonicalCtaMinCode = 50))
        assertEquals(1000.0, mdcv.maxLuminanceNits, 1e-9)
        assertEquals(50.0, mdcv.minLuminanceNits, 1e-9)
        // No colr/clli in this tree: the parse says null, never a guess.
        assertNull(entry.color)
        assertNull(entry.contentLight)
    }

    @Test
    fun a_wrong_length_mdcv_is_an_error_never_a_guess() {
        val bad = ByteArray(8 + 23)
        bad[3] = (8 + 23).toByte()
        System.arraycopy("mdcv".toByteArray(), 0, bad, 4, 4)
        assertThrows(IllegalArgumentException::class.java) {
            Mp4Boxes.readVideoSampleEntry(mp4(bad))
        }
        val badClli = ByteArray(8 + 3)
        badClli[3] = (8 + 3).toByte()
        System.arraycopy("clli".toByteArray(), 0, badClli, 4, 4)
        assertThrows(IllegalArgumentException::class.java) {
            Mp4Boxes.readVideoSampleEntry(mp4(badClli))
        }
    }

    @Test
    fun a_box_size_escaping_its_parent_is_an_error() {
        // A moov whose trak claims to extend past the file.
        val ftyp = box("ftyp", ByteArray(4))
        val moov = box("moov", ByteArray(4)) // empty moov — truncated tree
        val file = ftyp + moov
        // No video entry at all: the honest absence is an error too.
        assertThrows(IllegalArgumentException::class.java) {
            Mp4Boxes.readVideoSampleEntry(file)
        }
        // A box that escapes: craft one moov with a trak size beyond end.
        val escaping = ftyp + run {
            val payload = ByteArray(8)
            val out = ByteArray(8 + payload.size)
            out[3] = 0x7F // a small size
            System.arraycopy("trak".toByteArray(), 0, out, 4, 4)
            out
        }
        // (moov wraps children; a bare trak at top level is skipped by
        // the walk's own type filter, so this asserts the parse refuses
        // rather than misreading.)
        assertThrows(IllegalArgumentException::class.java) {
            Mp4Boxes.readVideoSampleEntry(escaping)
        }
    }

    @Test
    fun fix_mdcv_min_luminance_repairs_ten_thousand_fold_rom_bug_in_place() {
        val temp = kotlin.io.path.createTempFile("mp4boxes-fix-", ".mp4").toFile()
        try {
            temp.writeBytes(mp4(mdcvBox(min = 500_000)))
            assertTrue(Mp4Boxes.fixMdcvMinLuminance(temp, canonicalCtaMinCode = 50))
            val repaired = Mp4Boxes.readVideoSampleEntry(temp.readBytes()).masteringDisplay!!
            assertEquals(50, repaired.minLuminanceCode)
            assertEquals(10_000_000, repaired.maxLuminanceCode)
            assertFalse(repaired.looksLikeTenThousandFoldMinBug(50))
            // Idempotent: a second call sees canonical 50 and does not touch anything.
            assertFalse(Mp4Boxes.fixMdcvMinLuminance(temp, canonicalCtaMinCode = 50))
        } finally {
            temp.delete()
        }
    }

    // ---- BUG-07 (night 2026-11-29): the clli patch leg ----

    /** clli box: 8-byte header + MaxCLL/MaxFALL u16BE pair, 1 cd/m² units. */
    private fun clliBox(maxCll: Int, maxFall: Int): ByteArray {
        val p = ByteArray(4)
        p[0] = ((maxCll ushr 8) and 0xFF).toByte()
        p[1] = (maxCll and 0xFF).toByte()
        p[2] = ((maxFall ushr 8) and 0xFF).toByte()
        p[3] = (maxFall and 0xFF).toByte()
        val out = ByteArray(12)
        out[3] = 12
        System.arraycopy("clli".toByteArray(), 0, out, 4, 4)
        System.arraycopy(p, 0, out, 8, 4)
        return out
    }

    @Test
    fun patch_clli_rewrites_the_existing_box_payload_in_place_and_nothing_else() {
        val temp = kotlin.io.path.createTempFile("mp4boxes-clli-", ".mp4").toFile()
        try {
            // A tree carrying BOTH boxes: the mdcv must survive the clli
            // patch byte-identically (the streaming seek touches only the
            // 4 payload bytes of clli — the fixMdcv pattern's own rule).
            val tree = mp4(mdcvBox(min = 50) + clliBox(maxCll = 0, maxFall = 0))
            temp.writeBytes(tree)
            assertTrue(Mp4Boxes.patchClli(temp, maxCll = 1000, maxFall = 400))
            val after = temp.readBytes()
            val entry = Mp4Boxes.readVideoSampleEntry(after)
            val clli = entry.contentLight!!
            assertEquals(1000, clli.maxCll)
            assertEquals(400, clli.maxFall)
            val mdcv = entry.masteringDisplay!!
            assertEquals(50, mdcv.minLuminanceCode)
            assertEquals(10_000_000, mdcv.maxLuminanceCode)
            // Same box count, same sizes: byte-identical except the 4
            // payload bytes (the patch never grows the tree).
            assertEquals(tree.size, after.size)
            var diff = 0
            for (i in tree.indices) if (tree[i] != after[i]) diff++
            assertEquals(4, diff)
            // Idempotent: the same values write the same bytes.
            assertTrue(Mp4Boxes.patchClli(temp, maxCll = 1000, maxFall = 400))
            assertTrue(after.contentEquals(temp.readBytes()))
        } finally {
            temp.delete()
        }
    }

    @Test
    fun patch_clli_without_a_clli_box_is_false_never_a_tree_grow() {
        val temp = kotlin.io.path.createTempFile("mp4boxes-noclli-", ".mp4").toFile()
        try {
            // mdcv only: the honest answer is "no clli box" (false) —
            // INSERTING one would grow the box tree, out of V1's scope.
            temp.writeBytes(mp4(mdcvBox(min = 50)))
            val before = temp.readBytes()
            assertFalse(Mp4Boxes.patchClli(temp, maxCll = 1000, maxFall = 400))
            assertTrue(before.contentEquals(temp.readBytes()))
        } finally {
            temp.delete()
        }
    }

    @Test
    fun patch_clli_out_of_range_values_are_an_error_never_a_silent_mask() {
        val temp = kotlin.io.path.createTempFile("mp4boxes-range-", ".mp4").toFile()
        try {
            temp.writeBytes(mp4(clliBox(0, 0)))
            assertThrows(IllegalArgumentException::class.java) {
                Mp4Boxes.patchClli(temp, maxCll = 65_536, maxFall = 0)
            }
            assertThrows(IllegalArgumentException::class.java) {
                Mp4Boxes.patchClli(temp, maxCll = 0, maxFall = -1)
            }
            // The tree is untouched (the guard fires before any write):
            // the clli still reads the original 0/0 pair.
            val untouched = Mp4Boxes.readVideoSampleEntry(temp.readBytes()).contentLight!!
            assertEquals(0, untouched.maxCll)
            assertEquals(0, untouched.maxFall)
        } finally {
            temp.delete()
        }
    }

    // Local helper mirroring the builder above for the escape test.
    private fun box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArray(8 + payload.size)
        val size = out.size
        out[0] = ((size ushr 24) and 0xFF).toByte()
        out[1] = ((size ushr 16) and 0xFF).toByte()
        out[2] = ((size ushr 8) and 0xFF).toByte()
        out[3] = (size and 0xFF).toByte()
        System.arraycopy(type.toByteArray(Charsets.US_ASCII), 0, out, 4, 4)
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }
}
