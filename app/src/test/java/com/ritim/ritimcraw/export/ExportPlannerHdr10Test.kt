package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.export.ExportIssue.Kind
import com.ritim.ritimcraw.export.hevc.HdrStaticInfoCta
import com.ritim.ritimcraw.export.hevc.HevcPreflight
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The planner's HDR10 branch (feat-hdr10-export, BOARD 02): the HLG
 * branch's own shape — dynamicRange=HDR10 crossing ITS gate into a
 * Main10HDR10/BT2020/PQ plan with the 25-byte CTA blob riding the
 * format, the E1 wall standing when the gate is absent, and the honest
 * HDR10_UNVERIFIED info the report carries until the coordinator's
 * device leg confirms the encoder. Pure JVM; the gate facts are
 * SYNTHETIC (the device leg probes them live).
 */
class ExportPlannerHdr10Test {

    private val SURFACE = 0x7F000789
    private val P010 = 54
    private val RGBA1010102 = 0x7F00AAA2

    private fun probe(maxW: Int, maxH: Int, maxFps: Double) = SizeRateProbe { w, h, fps ->
        (w <= maxW && h <= maxH || w <= maxH && h <= maxW) && fps <= maxFps
    }

    /** The 15 Ultra's general HEVC encoder + the AVC baseline (plan 13.13). */
    private val ultra = listOf(
        EncoderFacts(
            "c2.qti.hevc.encoder", "video/hevc", hardware = true,
            profiles = setOf(1, 2, 4096), colorFormats = setOf(SURFACE, P010, RGBA1010102),
            bitrateModes = setOf(1, 2), bitrateRangeBps = 1_000_000..160_000_000,
            maxWidth = 8192, maxHeight = 8192, features = setOf("hlg-editing", "hdr-editing"),
            sizeRate = probe(8192, 8192, 480.0),
        ),
        EncoderFacts(
            "c2.qti.avc.encoder", "video/avc", hardware = true,
            profiles = setOf(1, 2, 8), colorFormats = setOf(SURFACE, P010, RGBA1010102),
            bitrateModes = setOf(1, 2), bitrateRangeBps = 1_000_000..220_000_000,
            maxWidth = 8192, maxHeight = 4320, sizeRate = probe(8192, 4320, 240.0),
        ),
    )

    private val uhd30 = ExportInput(3840, 2160, 30.0)

    /** A SYNTHETIC API-37 gate verdict: hdr-editing probed true (Main10HDR10 listed). */
    private fun gate(api: Int = 37, hdr: Boolean = true): HevcPreflight.HevcProbeResult =
        HevcPreflight.HevcProbeResult(
            hevcEncoderName = "c2.qti.hevc.encoder",
            listedProfiles = listOf(1, 2, 4096),
            acceptsP010 = true,
            sizeRateAccepted = true,
            deviceApiLevel = api,
            hdrEditingSupported = hdr,
            hlgEditingSupported = true,
            avcEncoderName = "c2.qti.avc.encoder",
        )

    private fun hdr10Settings() = ExportSettings(
        codec = ExportCodec.HEVC, bitDepth = 10, dynamicRange = ExportDynamicRange.HDR10,
    )

    private fun ExportPlan.kinds() = issues.map { it.kind }

    // ---- the gate open: HDR10 lands in the plan ----

    @Test
    fun hdr10_with_the_gate_resolves_to_hevc_main10hdr10_with_pq_color_tags() {
        val ctx = ExportContext(tenBitPathAvailable = true, hdr10Gate = gate())
        val plan = ExportPlanner.resolve(hdr10Settings(), uhd30, ultra, ctx)
        assertEquals(ExportDynamicRange.HDR10, plan.effective.dynamicRange)
        assertEquals(ExportCodec.HEVC, plan.effective.codec)
        assertEquals("video/hevc", plan.mime)
        assertEquals(10, plan.bitDepth)
        assertEquals(4096, plan.profile)               // Main10HDR10
        assertEquals(ExportColorTags.Pq, plan.colorTags)
        assertEquals(6, plan.colorTags.colorStandard)   // BT2020
        assertEquals(6, plan.colorTags.colorTransfer)   // ST2084 (PQ)
        assertEquals(2, plan.colorTags.colorRange)
        assertEquals("c2.qti.hevc.encoder", plan.encoderName)
        assertTrue(plan.ok)
        assertFalse(Kind.DYNAMIC_RANGE_UNAVAILABLE in plan.kinds())
        // The honest stamp: the encoder is UNVERIFIED on this device
        // until the coordinator's leg runs (INFO, never a silent pass).
        assertTrue(Kind.HDR10_UNVERIFIED in plan.kinds())
        assertEquals(ExportIssue.Severity.INFO, plan.issues.first { it.kind == Kind.HDR10_UNVERIFIED }.severity)
    }

    @Test
    fun hdr10_carries_the_pq_tags_and_the_25_byte_cta_blob_into_the_format_spec() {
        val ctx = ExportContext(tenBitPathAvailable = true, hdr10Gate = gate())
        val plan = ExportPlanner.resolve(hdr10Settings(), uhd30, ultra, ctx)
        val spec = ExportFormats.video(plan, surface = true)
        // The PQ contract: BT2020 / limited / ST2084, profile Main10HDR10.
        assertEquals(6, spec.int(android.media.MediaFormat.KEY_COLOR_STANDARD))
        assertEquals(2, spec.int(android.media.MediaFormat.KEY_COLOR_RANGE))
        assertEquals(6, spec.int(android.media.MediaFormat.KEY_COLOR_TRANSFER))
        assertEquals(4096, spec.int(android.media.MediaFormat.KEY_PROFILE))
        // THE byte channel: the 25-byte CTA-861.3 Type 1 blob, under the
        // framework's exact key string — the golden bytes the CTA model's
        // own test pins (descriptor 0, P3-D65 pairs, max 1000, min 50,
        // CLL/FALL 0 = unknown until measured).
        val blob = spec.byteValues[HdrStaticInfoCta.KEY_HDR_STATIC_INFO]
        assertEquals(25, blob?.size)
        assertArrayEquals(HdrStaticInfoCta.P3_D65_1000NITS.blob(HdrStaticInfoCta.P3_D65), blob)
        // The number channel never carries the key (it is not a number).
        assertNull(spec.values[android.media.MediaFormat.KEY_HDR_STATIC_INFO])
    }

    @Test
    fun sdr_and_hlg_plans_never_carry_the_byte_channel() {
        // SDR: empty (today's behavior, byte-identical).
        val sdr = ExportPlanner.resolve(ExportSettings(), uhd30, ultra, ExportContext(tenBitPathAvailable = true))
        assertTrue(ExportFormats.video(sdr, surface = true).byteValues.isEmpty())
        // HLG: empty too — scene-referred, no static metadata (the HLG
        // branch's own contract, unchanged by this task).
        val hlg = ExportPlanner.resolve(
            ExportSettings(codec = ExportCodec.HEVC, bitDepth = 10, dynamicRange = ExportDynamicRange.HLG),
            uhd30, ultra, ExportContext(tenBitPathAvailable = true, hlgGate = gate()),
        )
        assertEquals(ExportColorTags.Hlg, hlg.colorTags)
        assertTrue(ExportFormats.video(hlg, surface = true).byteValues.isEmpty())
    }

    @Test
    fun hdr10_overrides_a_lower_request_depth_and_codec_never_silently() {
        val ctx = ExportContext(tenBitPathAvailable = true, hdr10Gate = gate())
        val plan = ExportPlanner.resolve(
            ExportSettings(codec = ExportCodec.AVC, bitDepth = 8, dynamicRange = ExportDynamicRange.HDR10),
            uhd30, ultra, ctx,
        )
        assertEquals(ExportDynamicRange.HDR10, plan.effective.dynamicRange)
        assertEquals(ExportCodec.HEVC, plan.effective.codec)
        assertEquals(10, plan.bitDepth)
        assertEquals(4096, plan.profile)
        assertTrue(plan.ok)
    }

    // ---- the wall (the honest refusal cases) ----

    @Test
    fun hdr10_without_the_gate_degrades_to_sdr_with_the_wall_issue() {
        // No gate: today's E1 wall — SDR with DYNAMIC_RANGE_UNAVAILABLE,
        // the exact behavior a pre-HDR10 build had for the request.
        val plan = ExportPlanner.resolve(
            hdr10Settings(), uhd30, ultra, ExportContext(tenBitPathAvailable = true),
        )
        assertEquals(ExportDynamicRange.SDR, plan.effective.dynamicRange)
        assertEquals(ExportColorTags.SDR, plan.colorTags)
        assertTrue(Kind.DYNAMIC_RANGE_UNAVAILABLE in plan.kinds())
        val issue = plan.issues.first { it.kind == Kind.DYNAMIC_RANGE_UNAVAILABLE }
        // The fix offers the SDR range (the user's explicit choice).
        assertEquals(ExportDynamicRange.SDR, issue.fix?.dynamicRange)
    }

    @Test
    fun hdr10_when_the_preflight_refuses_degrades_to_sdr() {
        // hdr-editing missing: the gate's verdict refuses, the plan
        // degrades — never a silent HDR10 file without the feature.
        val ctx = ExportContext(tenBitPathAvailable = true, hdr10Gate = gate(hdr = false))
        val plan = ExportPlanner.resolve(hdr10Settings(), uhd30, ultra, ctx)
        assertEquals(ExportDynamicRange.SDR, plan.effective.dynamicRange)
        assertTrue(Kind.DYNAMIC_RANGE_UNAVAILABLE in plan.kinds())
    }

    @Test
    fun hdr10_when_main10hdr10_is_not_listed_degrades_to_sdr() {
        // The encoder does not list profile 4096: the preflight's
        // PROFILE_LEVEL stage refuses (the probe's own refusal), and the
        // plan degrades with the wall issue.
        val g = gate().copy(listedProfiles = listOf(1, 2))
        val ctx = ExportContext(tenBitPathAvailable = true, hdr10Gate = g)
        val plan = ExportPlanner.resolve(hdr10Settings(), uhd30, ultra, ctx)
        assertEquals(ExportDynamicRange.SDR, plan.effective.dynamicRange)
        assertTrue(Kind.DYNAMIC_RANGE_UNAVAILABLE in plan.kinds())
    }

    // ---- the format's 10-bit rule still applies to the HDR10 plan ----

    @Test
    fun an_hdr10_plan_is_a_10_bit_gpu_job_ten_bit_unavailable_degrades_honestly() {
        // No 10-bit render path: the HDR10 branch resolved at step 1, so
        // the plan keeps the PQ tags and the format's own require() (10
        // bit needs the Surface) protects the encode — the exporter's
        // TenBitUnavailable re-plan then degrades the whole range, the
        // HLG branch's own behavior.
        val ctx = ExportContext(tenBitPathAvailable = false, hdr10Gate = gate())
        val plan = ExportPlanner.resolve(hdr10Settings(), uhd30, ultra, ctx)
        // The gate passed and the plan IS HDR10 (the probe's size/rate +
        // profile carried the verdict; the 10-bit RENDER path is an
        // exporter-runtime fact the run's fix handles, not a plan wall).
        assertEquals(ExportDynamicRange.HDR10, plan.effective.dynamicRange)
        assertEquals(10, plan.bitDepth)
    }

    // ---- regression: the HLG branch is untouched by the new one ----

    @Test
    fun the_hlg_branch_behaves_identically_with_the_hdr10_gate_present() {
        // The same context carrying BOTH gates: HLG still resolves HLG.
        val ctx = ExportContext(tenBitPathAvailable = true, hlgGate = gate(), hdr10Gate = gate())
        val hlg = ExportPlanner.resolve(
            ExportSettings(codec = ExportCodec.HEVC, bitDepth = 10, dynamicRange = ExportDynamicRange.HLG),
            uhd30, ultra, ctx,
        )
        assertEquals(ExportDynamicRange.HLG, hlg.effective.dynamicRange)
        assertEquals(ExportColorTags.Hlg, hlg.colorTags)
        assertEquals(2, hlg.profile) // Main10, NOT Main10HDR10
        assertFalse(Kind.HDR10_UNVERIFIED in hlg.kinds())
        // And HDR10 in the same context resolves HDR10.
        val hdr10 = ExportPlanner.resolve(hdr10Settings(), uhd30, ultra, ctx)
        assertEquals(ExportDynamicRange.HDR10, hdr10.effective.dynamicRange)
        assertEquals(4096, hdr10.profile)
    }
}
