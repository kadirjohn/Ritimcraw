package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.export.ExportIssue.Kind
import com.ritim.ritimcraw.export.hevc.HdrStaticInfoCta
import com.ritim.ritimcraw.export.hevc.HevcPreflight
import com.ritim.ritimcraw.export.hevc.HevcProfile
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

    // ---- (fix-hdr10-gate-pick) the plan's encoder can RUN the HDR10 contract ----

    /**
     * The owner's DEVICE SHAPE (supervisor measurement 2026-11-28): the
     * general encoder carries hlg-editing only; the .hdr variant carries
     * hdr-editing but is limited to 4096x2176. Both directions of the
     * gate-to-plan consistency are pinned here.
     */
    private val deviceShape = listOf(
        EncoderFacts(
            "c2.qti.hevc.encoder", "video/hevc", hardware = true,
            profiles = setOf(1, 4, 2, 4096, 8192, 32),
            colorFormats = setOf(SURFACE, P010, RGBA1010102),
            bitrateModes = setOf(1, 2), bitrateRangeBps = 1_000_000..160_000_000,
            maxWidth = 8192, maxHeight = 8192, features = setOf("hlg-editing"),
            sizeRate = probe(8192, 8192, 480.0),
        ),
        EncoderFacts(
            "c2.qti.hevc.encoder.hdr", "video/hevc", hardware = true,
            profiles = setOf(1, 4, 2, 4096, 8192, 32),
            colorFormats = setOf(SURFACE, P010, RGBA1010102),
            bitrateModes = setOf(1, 2), bitrateRangeBps = 1_000_000..160_000_000,
            maxWidth = 4096, maxHeight = 2176, features = setOf("hdr-editing"),
            sizeRate = probe(4096, 2176, 120.0),
        ),
    )

    @Test
    fun the_hdr10_gate_opens_through_the_variant_and_the_general_encoder_stays_the_pick() {
        // The gate fold reads the HDR-CAPABLE pick (the variant's feature),
        // and the PLAN still runs on the general encoder — the device leg's
        // own proof (2026-11-28: the general encoder accepts and writes the
        // full HDR10 contract — hdr-static-info in the output format,
        // ST2084/BT2020 accepted — even without the hdr-editing feature
        // flag), so the variant is the gate's ANSWER, never a forced
        // encoder switch.
        val gate = HevcProbeSource.fromFacts(deviceShape, 3840, 2160, 30.0, apiLevel = 37)
        val ctx = ExportContext(tenBitPathAvailable = true, hlgGate = gate, hdr10Gate = gate)
        val plan = ExportPlanner.resolve(hdr10Settings(), uhd30, deviceShape, ctx)
        assertTrue(gate.hdrEditingSupported)
        assertEquals(ExportDynamicRange.HDR10, plan.effective.dynamicRange)
        assertEquals("c2.qti.hevc.encoder", plan.encoderName)
        assertEquals(4096, plan.profile)
        assertTrue(plan.ok)
        assertFalse(Kind.DYNAMIC_RANGE_UNAVAILABLE in plan.kinds())
    }

    @Test
    fun an_hdr10_plan_falls_to_the_variant_only_when_no_general_encoder_fits() {
        // THE CONSISTENCY PIN (why the planner needs NO variant rule — the
        // supervisor's "check the planner" question answered in a test):
        // when the general HEVC encoder does NOT fit the job, the GATE
        // itself already refuses — the fold's sizeRateAccepted is the
        // GENERAL pick's own probe (the named encoder the verdict and the
        // plan share), so HevcPreflight's SIZE_RATE stage closes the gate
        // BEFORE the planner ever sees an open HDR10 request. A plan that
        // handed the job to the .hdr variant on such a device would be a
        // plan the gate never opened (the silent half-file the fix's
        // honesty rule forbids) — the two walls stay LOCKED TOGETHER, and
        // the plan degrades to SDR exactly as it did before this fix.
        val variantFitsOnly = deviceShape.map {
            if (it.name == "c2.qti.hevc.encoder") EncoderFacts(
                it.name, it.mime, it.hardware, it.profiles, it.colorFormats, it.bitrateModes,
                it.bitrateRangeBps, 4096, 4096, it.supportedFps, it.features,
                // A general box that CANNOT make 4096x2176 (the job below):
                SizeRateProbe { w, h, fps -> (w <= 3840 && h <= 2160) && fps <= 120.0 },
            ) else it
        }
        val job = ExportInput(4096, 2176, 30.0)
        val gate = HevcProbeSource.fromFacts(variantFitsOnly, 4096, 2176, 30.0, apiLevel = 37)
        // The gate's flag opens (a hdr-editing encoder exists)...
        assertTrue(gate.hdrEditingSupported)
        // ...but the fold's size/rate fact is the NAMED (general) pick's —
        // the honest SIZE_RATE refusal, so the verdict closes the gate.
        assertFalse(gate.sizeRateAccepted)
        val verdict = HevcPreflight.decide(HevcProfile.HDR10, gate)
        assertTrue(verdict is HevcPreflight.HevcVerdict.Refused)
        assertEquals(
            HevcPreflight.HevcRefusalStage.SIZE_RATE,
            (verdict as HevcPreflight.HevcVerdict.Refused).stage,
        )
        // ...and the plan takes the wall's honest SDR path, never a silent
        // variant pick the gate did not open.
        val ctx = ExportContext(tenBitPathAvailable = true, hlgGate = gate, hdr10Gate = gate)
        val plan = ExportPlanner.resolve(
            ExportSettings(codec = ExportCodec.HEVC, bitDepth = 10, dynamicRange = ExportDynamicRange.HDR10),
            job, variantFitsOnly, ctx,
        )
        assertEquals(ExportDynamicRange.SDR, plan.effective.dynamicRange)
        assertTrue(Kind.DYNAMIC_RANGE_UNAVAILABLE in plan.kinds())
    }

    @Test
    fun an_hdr10_plan_never_falls_to_the_variant_when_the_general_encoder_carries_the_feature() {
        // The precedence is over FIT, never a forced switch: when the
        // general encoder itself carries hdr-editing (the 15 Ultra's
        // earlier shape, ultra's own features=[hlg-editing, hdr-editing]),
        // it stays the plan's encoder for the HDR10 job.
        val gate = HevcProbeSource.fromFacts(ultra, 3840, 2160, 30.0, apiLevel = 37)
        val ctx = ExportContext(tenBitPathAvailable = true, hlgGate = gate, hdr10Gate = gate)
        val plan = ExportPlanner.resolve(hdr10Settings(), uhd30, ultra, ctx)
        assertEquals("c2.qti.hevc.encoder", plan.encoderName)
    }

    @Test
    fun sdr_and_hlg_plans_still_never_pick_the_hdr_variant() {
        // The variant's eligibility is the HDR10 plan's own: an SDR/10-bit
        // and an HLG plan keep today's GENERAL-only select (the variant
        // would be a wrong encoder for a non-HDR job).
        val gate = HevcProbeSource.fromFacts(deviceShape, 3840, 2160, 30.0, apiLevel = 37)
        val ctx = ExportContext(tenBitPathAvailable = true, hlgGate = gate, hdr10Gate = gate)
        val sdr10 = ExportPlanner.resolve(
            ExportSettings(codec = ExportCodec.HEVC, bitDepth = 10), uhd30, deviceShape, ctx,
        )
        assertEquals("c2.qti.hevc.encoder", sdr10.encoderName)
        val hlg = ExportPlanner.resolve(
            ExportSettings(codec = ExportCodec.HEVC, bitDepth = 10, dynamicRange = ExportDynamicRange.HLG),
            uhd30, deviceShape, ctx,
        )
        assertEquals("c2.qti.hevc.encoder", hlg.encoderName)
        assertEquals(ExportColorTags.Hlg, hlg.colorTags)
    }

    @Test
    fun an_hdr10_request_on_a_device_with_no_hdr_editing_at_all_degrades_to_sdr_with_the_wall() {
        // The gate's honest refusal still reaches the plan: no encoder
        // carries hdr-editing -> the FEATURE_QUERY refusal -> the plan
        // degrades to SDR with DYNAMIC_RANGE_UNAVAILABLE (the wall's own
        // issue, never a silent SDR file with an HDR10 request).
        val noHdr = deviceShape.map {
            if (it.name == "c2.qti.hevc.encoder.hdr") EncoderFacts(
                it.name, it.mime, it.hardware, it.profiles, it.colorFormats, it.bitrateModes,
                it.bitrateRangeBps, it.maxWidth, it.maxHeight, it.supportedFps,
                emptySet(), it.sizeRate,
            ) else it
        }
        val gate = HevcProbeSource.fromFacts(noHdr, 3840, 2160, 30.0, apiLevel = 37)
        assertFalse(gate.hdrEditingSupported)
        val ctx = ExportContext(tenBitPathAvailable = true, hlgGate = gate, hdr10Gate = gate)
        val plan = ExportPlanner.resolve(hdr10Settings(), uhd30, noHdr, ctx)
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
