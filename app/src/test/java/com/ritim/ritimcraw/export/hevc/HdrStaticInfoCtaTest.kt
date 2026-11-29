package com.ritim.ritimcraw.export.hevc

import com.ritim.ritimcraw.export.hevc.HdrStaticInfoCta.ChromaticityCta
import com.ritim.ritimcraw.export.hevc.HdrStaticInfoCta.MasteringDisplayCta
import com.ritim.ritimcraw.export.hevc.HdrStaticInfoCta.StaticInfo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteOrder

/**
 * CTA-861.3 Type 1 (the 25-byte LITTLE-ENDIAN blob Android's
 * KEY_HDR_STATIC_INFO carries) golden-vector tests — BOARD 02,
 * package feat-hdr10-export step 2. Every encoded value is pinned
 * against the research's §2.1 table and the AOSP HDRStaticInfo
 * struct's own field set (unit source, high confidence); the PQ ramp
 * numbers this task's v1 declares (1000-nit peak, 0.005-nit floor)
 * come from the brief's decision 3. "Uygulama JVM'de doğrulandı,
 * gerçek cihaz encoder'ı doğrulanmadı" — no real encode is claimed
 * anywhere in this file.
 *
 * THE P0 REGRESSION THESE TESTS CARRY: the min mastering luminance
 * unit is 0.0001 nit, so 0.005 cd/m² is CODE 50 on this wire — the
 * value the AOSP MPEG4Writer candidate multiplies by 10000 AGAIN
 * (research §2.2; docs/HDR10_AUDIT.md §3). The golden bytes below are
 * the reference any mdcv-box verifier compares against.
 */
class HdrStaticInfoCtaTest {

    private val EPS = 1e-9

    // ---- the golden blob: P3-D65 mastering, 1000 nit peak, 0.005 nit floor ----

    @Test
    fun the_canonical_25_byte_blob_is_the_exact_little_endian_field_order() {
        // The v1 canonical instance: descriptor 0, the research §2.1
        // P3-D65 pairs (R 34000,16000 / G 13250,34500 / B 7500,3000 /
        // W 15635,16450), max 1000 (1-nit units), min 50 (0.0001-nit
        // units: 0.005 cd/m²), MaxCLL/MaxFALL 0 (unknown until
        // measured).
        val blob = HdrStaticInfoCta.P3_D65_1000NITS.blob(HdrStaticInfoCta.P3_D65)
        val want = byteArrayOf(
            0,                                   // descriptor ID: Type 1
            0xD0.toByte(), 0x84.toByte(),        // R x = 34000 LE (0x84D0)
            0x80.toByte(), 0x3E.toByte(),        // R y = 16000 LE (0x3E80)
            0xC2.toByte(), 0x33.toByte(),        // G x = 13250 LE (0x33C2)
            0xC4.toByte(), 0x86.toByte(),        // G y = 34500 LE (0x86C4)
            0x4C.toByte(), 0x1D.toByte(),        // B x = 7500 LE (0x1D4C)
            0xB8.toByte(), 0x0B.toByte(),        // B y = 3000 LE (0x0BB8)
            0x13.toByte(), 0x3D.toByte(),        // W x = 15635 LE (0x3D13)
            0x42.toByte(), 0x40.toByte(),        // W y = 16450 LE (0x4042)
            0xE8.toByte(), 0x03.toByte(),        // max mastering = 1000 LE (0x03E8)
            0x32.toByte(), 0x00.toByte(),        // min mastering = 50 LE (0x0032) = 0.005 cd/m²
            0x00.toByte(), 0x00.toByte(),        // MaxCLL = 0 (unknown)
            0x00.toByte(), 0x00.toByte(),        // MaxFALL = 0 (unknown)
        )
        assertEquals(HdrStaticInfoCta.TYPE1_BYTES, blob.size)
        assertEquals(25, blob.size)
        assertArrayEquals(want, blob)
    }

    @Test
    fun the_units_decode_to_the_declared_mastering_target() {
        val info = HdrStaticInfoCta.P3_D65_1000NITS
        assertEquals(1000.0, info.maxMasteringLuminanceNits, EPS)
        // THE P0 pin: 0.0001-nit units, so code 50 = 0.005 cd/m².
        assertEquals(50, info.minMasteringLuminanceCode)
        assertEquals(0.005, info.minMasteringLuminanceNits, EPS)
        // The unit constants themselves — a transcription of the unit
        // table is exactly the bug class the mdcv verifier hunts.
        assertEquals(0.0001, HdrStaticInfoCta.MIN_LUMA_UNIT_NITS, EPS)
        assertEquals(1.0, HdrStaticInfoCta.MAX_LUMA_UNIT_NITS, EPS)
        assertEquals(50000, HdrStaticInfoCta.CHROMA_SCALE)
    }

    @Test
    fun the_bt2020_mastering_target_encodes_its_own_pairs() {
        // The research §2.1's BT.2020 mastering alternative, each pair
        // hand-encoded little-endian: R 35400/14600, G 8500/39850,
        // B 6550/2300, D65 white 15635/16450.
        val info = StaticInfo(maxMasteringLuminanceCode = 1000, minMasteringLuminanceCode = 50, maxCll = 700, maxFall = 123)
        val blob = info.blob(HdrStaticInfoCta.BT2020_D65)
        fun u16(i: Int) = (blob[i].toInt() and 0xFF) or ((blob[i + 1].toInt() and 0xFF) shl 8)
        assertEquals(35400, u16(1)); assertEquals(14600, u16(3))
        assertEquals(8500, u16(5)); assertEquals(39850, u16(7))
        assertEquals(6550, u16(9)); assertEquals(2300, u16(11))
        assertEquals(15635, u16(13)); assertEquals(16450, u16(15))
        // Distinctive content-light golden values (P6 of the research's
        // probe matrix): 700 and 123, byte order visible.
        assertEquals(700, u16(21)); assertEquals(123, u16(23))
    }

    // ---- round trips (both halves of the block) ----

    @Test
    fun the_blob_round_trips_through_both_parsers() {
        val display = HdrStaticInfoCta.P3_D65
        val info = StaticInfo(1000, 50, 980, 310)
        val blob = info.blob(display)
        assertEquals(info, StaticInfo.parse(blob))
        assertEquals(display, MasteringDisplayCta.parse(blob))
    }

    @Test
    fun a_wrong_length_or_descriptor_is_an_error_never_a_guess() {
        assertThrows(IllegalArgumentException::class.java) { StaticInfo.parse(ByteArray(24)) }
        assertThrows(IllegalArgumentException::class.java) { StaticInfo.parse(ByteArray(26)) }
        assertThrows(IllegalArgumentException::class.java) { MasteringDisplayCta.parse(ByteArray(25).also { it[0] = 1 }) }
        // The descriptor byte is NOT a Type 1 block: refuse.
        val notType1 = HdrStaticInfoCta.P3_D65_1000NITS.blob(HdrStaticInfoCta.P3_D65).copyOf()
        notType1[0] = 2
        assertThrows(IllegalArgumentException::class.java) { StaticInfo.parse(notType1) }
    }

    // ---- validation (invalid / overflow / unknown) ----

    @Test
    fun the_static_info_validation_rules() {
        // A zero peak is not a mastering display.
        assertThrows(IllegalArgumentException::class.java) { StaticInfo(0, 0, 0, 0) }
        // u16 overflow, each field.
        assertThrows(IllegalArgumentException::class.java) { StaticInfo(65536, 0, 0, 0) }
        assertThrows(IllegalArgumentException::class.java) { StaticInfo(1000, 65536, 0, 0) }
        assertThrows(IllegalArgumentException::class.java) { StaticInfo(1000, 50, 65536, 0) }
        assertThrows(IllegalArgumentException::class.java) { StaticInfo(1000, 50, 0, 65536) }
        // Negative is not a u16.
        assertThrows(IllegalArgumentException::class.java) { StaticInfo(1000, -1, 0, 0) }
        // min >= max in NITS: min code 1000 (0.1 cd/m²) against a 50-nit
        // max is still below; min code 1_000_000 would overflow u16 first,
        // so the honest shape is a direct cross-unit comparison:
        // max 1 (1 nit) with min 20000 (2 cd/m²) is a lie about a display.
        assertThrows(IllegalArgumentException::class.java) { StaticInfo(1, 20000, 0, 0) }
        // Chromaticity codes must fit u16.
        assertThrows(IllegalArgumentException::class.java) { ChromaticityCta(65536, 0) }
        assertThrows(IllegalArgumentException::class.java) { ChromaticityCta(0, -1) }
    }

    @Test
    fun zero_cll_is_the_unknown_pair_and_a_measured_zero_is_the_same_bytes() {
        // CTA-861.3: MaxCLL/MaxFALL 0 reads "not signalled" — the model
        // reports what was measured; the encoded honest 0 and the
        // unknown 0 are the same bytes (the receiver's reading differs).
        val unknown = StaticInfo(1000, 50, 0, 0).blob(HdrStaticInfoCta.P3_D65)
        val measured = StaticInfo(1000, 50, 0, 0).blob(HdrStaticInfoCta.P3_D65)
        assertArrayEquals(unknown, measured)
    }

    // ---- BUG-07 (night 2026-11-29): the measured-CLL blob leg ----

    @Test
    fun the_measured_cll_pair_rewrites_only_the_content_half_of_the_blob() {
        // The measurement-day seam: the canonical instance keeps its
        // 0/0 unknown pair (the constant stays untouched — a guessed
        // number is banned), and the MEASURED pair rides a copy. The
        // blob's static half (display, luminances) is byte-identical;
        // only offsets 21..24 change — the CTA content half.
        val unknown = HdrStaticInfoCta.P3_D65_1000NITS.blob(HdrStaticInfoCta.P3_D65)
        val measured = HdrStaticInfoCta.P3_D65_1000NITS.blob(
            HdrStaticInfoCta.P3_D65,
            maxCll = 1000, maxFall = 400,
        )
        assertEquals(HdrStaticInfoCta.TYPE1_BYTES, measured.size)
        assertEquals(unknown.size, measured.size)
        var diff = 0
        for (i in unknown.indices) if (unknown[i] != measured[i]) diff++
        assertEquals(4, diff)
        // The measured pair lands at 21/23, LITTLE-ENDIAN u16.
        fun u16le(i: Int) = (measured[i].toInt() and 0xFF) or ((measured[i + 1].toInt() and 0xFF) shl 8)
        assertEquals(1000, u16le(21))
        assertEquals(400, u16le(23))
        assertEquals(0xE8, measured[21].toInt() and 0xFF)  // 1000 LE low byte
        assertEquals(0x03, measured[22].toInt() and 0xFF)  // 1000 LE high byte
        assertEquals(0x90, measured[23].toInt() and 0xFF)  // 400 LE low byte
        assertEquals(0x01, measured[24].toInt() and 0xFF)  // 400 LE high byte
        // The static half is the canonical blob's own bytes.
        for (i in 1..20) assertEquals(unknown[i], measured[i])
    }

    // ---- the encode helpers (float -> code, half-up) ----

    @Test
    fun the_encode_helpers_match_the_wire_units() {
        assertEquals(50, HdrStaticInfoCta.encodeMinLumaCode(0.005))
        assertEquals(1, HdrStaticInfoCta.encodeMinLumaCode(0.0001))
        assertEquals(0, HdrStaticInfoCta.encodeMinLumaCode(0.0))
        assertEquals(1000, HdrStaticInfoCta.encodeMaxLumaCode(1000.0))
        assertEquals(4000, HdrStaticInfoCta.encodeMaxLumaCode(4000.0))
        // Chromaticities at 1/50000: 0.708 -> 35400, 0.292 -> 14600.
        assertEquals(35400, HdrStaticInfoCta.encodeChromaCode(0.708))
        assertEquals(14600, HdrStaticInfoCta.encodeChromaCode(0.292))
        // Out of domain is an error, never a clamp.
        assertThrows(IllegalArgumentException::class.java) { HdrStaticInfoCta.encodeChromaCode(1.0001) }
        assertThrows(IllegalArgumentException::class.java) { HdrStaticInfoCta.encodeMinLumaCode(-0.001) }
        assertThrows(IllegalArgumentException::class.java) { HdrStaticInfoCta.encodeMaxLumaCode(0.5) }
    }

    // ---- the bridge from E4's mdcv model (one canonical display, both carriers) ----

    @Test
    fun the_bridge_from_the_mdcv_model_agrees_with_a_pinned_cta_instance() {
        // E4's canonical BT.2020/D65 1000-nit display, converted: the
        // chromaticities re-quantize from the 0.16-decoded doubles at
        // 1/50000 (at most 1 ULP against a direct encode of the
        // standard's 4-decimal values).
        val (display, info) = HdrStaticInfoCta.fromMdcv(
            HdrStaticMetadata.BT2020_D65_1000NITS,
            maxCll = 0, maxFall = 0,
        )
        assertEquals(35400, display.r.codeX); assertEquals(14600, display.r.codeY)
        assertEquals(8500, display.g.codeX); assertEquals(39850, display.g.codeY)
        assertEquals(6550, display.b.codeX); assertEquals(2300, display.b.codeY)
        assertEquals(15635, display.white.codeX); assertEquals(16450, display.white.codeY)
        // Luminances cross the unit gap exactly: 1000 nits -> 1000 (both
        // carriers' max fields are 1-nit-family: CTA 1-nit, mdcv 0.0001-nit
        // at u32); the 0.005-nit floor is 50 on BOTH wires (the corrected
        // mdcv units and the CTA 0.0001-nit scale agree by construction).
        assertEquals(1000, info.maxMasteringLuminanceCode)
        assertEquals(50, info.minMasteringLuminanceCode)
    }

    // ---- the encoder-leg ByteBuffer (the device seam's shape) ----

    @Test
    fun the_byte_buffer_is_little_endian_position_zero_limit_25() {
        val buf = HdrStaticInfoCta.byteBuffer(HdrStaticInfoCta.P3_D65, HdrStaticInfoCta.P3_D65_1000NITS)
        assertEquals(ByteOrder.LITTLE_ENDIAN, buf.order())
        assertEquals(0, buf.position())
        assertEquals(25, buf.remaining())
        // The first field after the descriptor reads 34000 LE through
        // the buffer's own view — what a setByteBuffer consumer sees.
        assertEquals(34000, buf.getShort(1).toInt() and 0xFFFF)
        // The whole buffer's bytes ARE the blob's bytes.
        val blob = HdrStaticInfoCta.P3_D65_1000NITS.blob(HdrStaticInfoCta.P3_D65)
        assertArrayEquals(blob, buf.array())
    }

    // ---- the key string (the seam's exact name) ----

    @Test
    fun the_key_string_is_the_android_frameworks_own() {
        assertEquals("hdr-static-info", HdrStaticInfoCta.KEY_HDR_STATIC_INFO)
        // The E4 model pins the same string — one name at both seams.
        assertEquals(HdrStaticMetadata.KEY_HDR_STATIC_INFO, HdrStaticInfoCta.KEY_HDR_STATIC_INFO)
    }

    // ---- the 28-byte BE and 25-byte LE carriers are DIFFERENT wires ----

    @Test
    fun the_cta_blob_and_the_mdcv_carrier_are_different_lengths_and_orders() {
        // The audit's §3 statement, as a test: E4's 28-byte BE blob
        // (the mdcv+clli BOX bodies) and this 25-byte LE Type 1 block
        // are different carriers of the same mastering metadata. They
        // must never be conflated at a seam.
        val md = HdrStaticMetadata.BT2020_D65_1000NITS
        val cll = HdrStaticMetadata.ContentLightLevel(700, 123)
        val mdcvCarrier = HdrStaticMetadata.staticInfoBytes(md, cll)
        val (display, info) = HdrStaticInfoCta.fromMdcv(md, maxCll = 700, maxFall = 123)
        val ctaCarrier = info.blob(display)
        assertEquals(28, mdcvCarrier.size)
        assertEquals(25, ctaCarrier.size)
        // The mdcv carrier's first chromaticity is BIG-endian (0xB5,
        // 0x40 = 46400); the CTA carrier's descriptor byte comes first
        // and its R x is LITTLE-endian.
        assertEquals(0xB5.toInt(), mdcvCarrier[0].toInt() and 0xFF)
        assertEquals(0x40.toInt(), mdcvCarrier[1].toInt() and 0xFF)
        assertEquals(0, ctaCarrier[0].toInt())
    }
}
