package com.ritim.ritimcraw.export.hevc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * THE independent verifier's JVM half (BOARD 02, step 3's Mac oracle):
 * reads the COMMITTED reference HDR10 file — a real x265 4.2 encode of
 * a 2-second PQ clip carrying the exact mastering metadata this task
 * declares — and asserts the SEI 137/144 payload bytes OUR model would
 * write match the bytes a REAL encoder put in the file. The file was
 * produced and probed on this Mac (ffmpeg 8.1.1 + libx265 4.2):
 *
 *   ffmpeg ... -c:v libx265 -x265-params "colorprim=bt2020:
 *   transfer=smpte2084:colormatrix=bt2020nc:repeat-headers=1:
 *   master-display=G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,
 *   16450)L(10000000,50):max-cll=700,123" -tag:v hvc1
 *
 * ffprobe (frame side_data) decodes it to: Mastering display metadata
 * r(0.6800,0.3200) g(0.2650,0.6900) b(0.1500 0.0600) wp(0.3127,0.3290)
 * min_luminance=0.005000, max_luminance=1000.000000; Content light
 * level metadata MaxCLL=700, MaxFALL=123; codec hevc, profile Main 10,
 * pix_fmt yuv420p10le, transfer smpte2084, primaries bt2020, matrix
 * bt2020nc, range tv.
 *
 * This test does not RUN ffprobe (the JVM has none); it parses the MP4
 * bytes directly with a minimal, box-aware reader — the same class of
 * "kaynaktan bağımsız" parse the device leg's mdcv/clli verifier must
 * do (step 6's regression: the AOSP writer's min × 10000 candidate).
 *
 * CİHAZDA DOĞRULANMADI: this is the MAC oracle; the phone's own
 * encoder/muxer behavior is the coordinator's device leg.
 */
class ReferenceHdr10SeiTest {

    /** The committed reference file (8887 bytes). */
    private fun reference(): File {
        val f = File("src/test/resources/data/hdr10/reference_hdr10_p3d65_1000nit_2s.mp4")
        assertTrue("the reference HDR10 file must exist at ${f.path}", f.isFile)
        return f
    }

    @Test
    fun the_reference_file_carries_the_declared_mastering_metadata_in_its_sei() {
        val bytes = reference().readBytes()
        // The SEI 137 payload: NAL header (4E 01) + type 137 + size 24 +
        // the mdcv body — exactly the byte sequence HdrStaticMetadata
        // produces for the P3-D65 1000-nit/0.005-nit master.
        val sei137 = findSei(bytes, payloadType = 137)
        assertNotNull("the reference file must carry the mastering-display SEI (137)", sei137)
        val body = sei137!!
        // The SEI body's chromaticity order is G, B, R, WP (the SEI's
        // own order — NOT the CTA blob's R, G, B, WP), at the SEI's
        // 1/50000 chromaticity scale — the SAME numbers the CTA block
        // carries (13250, 34500, 7500, 3000, 34000, 16000, 15635,
        // 16450). The raw pins below ARE the assertion; E4's 0.16 model
        // sees them as doubles (x = code/50000).
        fun u16(b: ByteArray, i: Int) = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
        assertEquals(13250, u16(body, 0)); assertEquals(34500, u16(body, 2))
        assertEquals(7500, u16(body, 4)); assertEquals(3000, u16(body, 6))
        assertEquals(34000, u16(body, 8)); assertEquals(16000, u16(body, 10))
        assertEquals(15635, u16(body, 12)); assertEquals(16450, u16(body, 14))
        // The luminances: max 10 000 000 (1000 nits), min 50
        // (0.005 nits) — the corrected 0.0001-nit units.
        fun u32(b: ByteArray, i: Int) = ((b[i].toInt() and 0xFF) shl 24) or ((b[i + 1].toInt() and 0xFF) shl 16) or
            ((b[i + 2].toInt() and 0xFF) shl 8) or (b[i + 3].toInt() and 0xFF)
        assertEquals(10_000_000, u32(body, 16))
        assertEquals(50, u32(body, 20))
    }

    @Test
    fun the_reference_file_carries_the_distinctive_content_light_sei() {
        val bytes = reference().readBytes()
        val sei144 = findSei(bytes, payloadType = 144)
        assertNotNull("the reference file must carry the content-light SEI (144)", sei144)
        // The P6 probe-matrix golden pair: MaxCLL 700, MaxFALL 123.
        assertEquals(
            HdrStaticMetadata.ContentLightLevel(700, 123),
            HdrStaticMetadata.ContentLightLevel.parse(sei144!!),
        )
    }

    /**
     * THE unit regression the P0 candidate is made of: the file's mdcv
     * min code is 50 = 0.005 cd/m² — an AOSP-style writer that
     * multiplied the CTA code by 10000 again would have written
     * 500000 (50 cd/m²). Any verifier built on this file must read 50.
     */
    @Test
    fun the_reference_mdv_min_code_is_50_not_the_ten_thousand_fold_bug() {
        val bytes = reference().readBytes()
        val sei137 = findSei(bytes, payloadType = 137)!!
        val md = HdrStaticMetadata.MasteringDisplay.parse(sei137)
        assertEquals(50, md.minLuminanceCode)
        assertEquals(0.005, md.minLuminanceNits, 1e-9)
        // And the max: 10 000 000 = 1000 cd/m², not 256000 (the old
        // 24.8 encoding would read as 25.6 cd/m² here).
        assertEquals(10_000_000, md.maxLuminanceCode)
        assertEquals(1000.0, md.maxLuminanceNits, 1e-9)
    }

    // ---- the minimal source-independent SEI reader ----

    /**
     * Finds one SEI payload in the FILE's bytes (the hvcC copy is the
     * stable one; x265 with repeat-headers also repeats SEI in samples):
     * the NAL header for prefix SEI is 0x4E 0x01; the payload starts
     * with the type byte and size byte (single-byte forms for 137/24 and
     * 144/4; the 0xFF chains belong to user-data SEI). The returned body
     * is RBSP-DECODED — the emulation-prevention sequences (00 00 03 →
     * 00 00) the encoder inserts are removed, the step a naive byte
     * reader gets wrong and exactly why the reference decode must be
     * independent of any single parser (our first raw read of this file
     * showed min=768 until the 03 was dropped: 00 00 03 00 → 00 00 00,
     * min code 50).
     */
    private fun findSei(bytes: ByteArray, payloadType: Int): ByteArray? {
        var i = 0
        while (true) {
            val j = bytes.indexOf(0x4E, i)
            if (j == -1 || j + 6 > bytes.size) return null
            if (bytes[j + 1].toInt() and 0xFF == 0x01) {
                val t = bytes[j + 2].toInt() and 0xFF
                if (t == payloadType) {
                    val size = bytes[j + 3].toInt() and 0xFF
                    // Read size + up to 8 extra bytes (EP removal can
                    // only shrink), then de-EP and take exactly `size`.
                    val rawEnd = minOf(bytes.size, j + 4 + size + 8)
                    val rbsp = deEmulationPrevent(bytes.copyOfRange(j + 4, rawEnd))
                    if (rbsp.size >= size) return rbsp.copyOf(size)
                }
            }
            i = j + 1
        }
    }

    /** RBSP decode: every 00 00 03 becomes 00 00 (the encoder's escape). */
    private fun deEmulationPrevent(raw: ByteArray): ByteArray {
        val out = ByteArray(raw.size)
        var o = 0
        var i = 0
        while (i < raw.size) {
            if (i + 2 < raw.size && raw[i].toInt() == 0 && raw[i + 1].toInt() == 0 && raw[i + 2].toInt() == 3) {
                out[o++] = 0
                out[o++] = 0
                i += 3
            } else {
                out[o++] = raw[i]
                i += 1
            }
        }
        return out.copyOf(o)
    }

    private fun ByteArray.indexOf(b: Int, from: Int): Int {
        var i = from
        while (i < size) {
            if (this[i].toInt() and 0xFF == b) return i
            i++
        }
        return -1
    }
}
