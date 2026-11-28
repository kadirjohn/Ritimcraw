package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.util.FeatureFlags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * (perf-encoder-prewarm) The pure decision table of the encoder
 * prewarm: the spec identity (every field a mismatch would bake into a
 * job's stream), the single-slot take policy (hit / empty / mismatch /
 * expired — the honest-miss contract), the TTL rule and the trace line
 * formats the owner greps. JVM-pure: the Android pool object
 * ([EncoderWarmupPool]) is never loaded here (the thin-adapter
 * contract, the MediaCodecMp4Writer rule).
 */
class EncoderWarmupPolicyTest {

    private fun hevc(
        width: Int = 1080,
        height: Int = 1920,
        bitrateBps: Int = 8_400_000,
        frameRateHint: Int = 30,
        keyframeIntervalSec: Float = 0.5f,
        tenBitMain10: Boolean = true,
        colorStandard: Int = android.media.MediaFormat.COLOR_STANDARD_BT709,
        colorRange: Int = android.media.MediaFormat.COLOR_RANGE_LIMITED,
        colorTransfer: Int = android.media.MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
        rateMode: Int = android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
    ) = EncoderWarmupSpec(
        mime = "video/hevc", width = width, height = height, bitrateBps = bitrateBps,
        frameRateHint = frameRateHint, keyframeIntervalSec = keyframeIntervalSec,
        tenBitMain10 = tenBitMain10,
        colorStandard = colorStandard, colorRange = colorRange, colorTransfer = colorTransfer,
        rateMode = rateMode,
    )

    // ---- the spec identity ----

    @Test fun equalSpecsAreEqual() {
        assertEquals(hevc(), hevc())
    }

    @Test fun everyFormatFieldSeparatesTwoSpecs() {
        // any single field's change is a DIFFERENT codec configuration —
        // none of the eleven fields may be dropped from the identity
        val base = hevc()
        assertTrue(base != hevc(width = 1078))
        assertTrue(base != hevc(height = 1080))
        assertTrue(base != hevc(bitrateBps = 8_400_001))
        assertTrue(base != hevc(frameRateHint = 60))
        assertTrue(base != hevc(keyframeIntervalSec = 1f))
        assertTrue(base != hevc(tenBitMain10 = false))
        assertTrue(base != base.copy(mime = "video/avc"))
        // the COLOR TAGS are identity (the 9f95 lesson: a wrong-tagged
        // Main10 codec must never be handed over) — BT2020/ST2084 is an
        // HDR10-shaped ask, BT2020/HLG an HLG one, and each mismatches
        // the SDR-tagged warm entry the app actually holds
        assertTrue(base != hevc(colorStandard = android.media.MediaFormat.COLOR_STANDARD_BT2020))
        assertTrue(base != hevc(colorRange = android.media.MediaFormat.COLOR_RANGE_FULL))
        assertTrue(base != hevc(colorTransfer = android.media.MediaFormat.COLOR_TRANSFER_ST2084))
        // the rate mode is identity too: a CBR ask must not take a
        // VBR-configured codec
        assertTrue(base != hevc(rateMode = android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR))
    }

    @Test fun degenerateSpecsAreRefused() {
        assertThrows(IllegalArgumentException::class.java) { hevc(width = 0) }
        assertThrows(IllegalArgumentException::class.java) { hevc(height = 0) }
        assertThrows(IllegalArgumentException::class.java) { hevc(bitrateBps = 0) }
        assertThrows(IllegalArgumentException::class.java) { hevc(frameRateHint = 0) }
        assertThrows(IllegalArgumentException::class.java) { hevc(keyframeIntervalSec = 0f) }
    }

    // ---- the take policy (the single-slot table) ----

    @Test fun emptySlotIsAnHonestMiss() {
        val decision = EncoderWarmupPolicy.take(held = null, ageMs = 0, requested = hevc())
        assertTrue(decision is EncoderWarmupPolicy.Verdict.Miss)
        assertEquals(EncoderWarmupPolicy.Verdict.Miss.Reason.EMPTY, (decision as EncoderWarmupPolicy.Verdict.Miss).reason)
        assertEquals(null, decision.held)
    }

    @Test fun exactMatchAndYoungEntryIsATake() {
        val decision = EncoderWarmupPolicy.take(held = hevc(), ageMs = 1_000, requested = hevc())
        assertTrue(decision is EncoderWarmupPolicy.Verdict.Hit)
        assertEquals(1_000L, (decision as EncoderWarmupPolicy.Verdict.Hit).ageMs)
    }

    @Test fun mismatchedSpecIsAMissThatNamesTheHeldEntry() {
        val decision = EncoderWarmupPolicy.take(held = hevc(), ageMs = 1_000, requested = hevc(frameRateHint = 60))
        assertTrue(decision is EncoderWarmupPolicy.Verdict.Miss)
        val miss = decision as EncoderWarmupPolicy.Verdict.Miss
        assertEquals(EncoderWarmupPolicy.Verdict.Miss.Reason.MISMATCH, miss.reason)
        assertEquals(hevc(), miss.held) // the held spec travels with the miss: the caller frees it
    }

    // ---- the color-tag identity (the 9f95 device-proven lesson) ----

    @Test fun anHdr10TaggedAskNeverTakesAnSdrTaggedWarmEntry() {
        // the export side's real shape: an HDR10 plan asks BT2020/limited/
        // ST2084; the pool holds the SDR-tagged entry the app-open warm /
        // the SDR refill built. The WRONG-tagged codec is never handed
        // over — an honest MISMATCH and the entry is released.
        val hdr10Ask = hevc(
            colorStandard = android.media.MediaFormat.COLOR_STANDARD_BT2020,
            colorTransfer = android.media.MediaFormat.COLOR_TRANSFER_ST2084,
        )
        val decision = EncoderWarmupPolicy.take(held = hevc(), ageMs = 1_000, requested = hdr10Ask)
        assertTrue(decision is EncoderWarmupPolicy.Verdict.Miss)
        assertEquals(
            EncoderWarmupPolicy.Verdict.Miss.Reason.MISMATCH,
            (decision as EncoderWarmupPolicy.Verdict.Miss).reason,
        )
    }

    @Test fun anHlgTaggedAskNeverTakesAnSdrTaggedWarmEntry() {
        // the HLG contract: BT2020/limited/HLG(7) — same rule, its own tags
        val hlgAsk = hevc(
            colorStandard = android.media.MediaFormat.COLOR_STANDARD_BT2020,
            colorTransfer = android.media.MediaFormat.COLOR_TRANSFER_HLG,
        )
        assertTrue(
            EncoderWarmupPolicy.take(held = hevc(), ageMs = 1_000, requested = hlgAsk)
                is EncoderWarmupPolicy.Verdict.Miss,
        )
    }

    @Test fun sameTagsButDifferentRateModeIsAMismatch() {
        // CBR vs VBR: the bitrate MODE is a stream property, not a detail
        val cbrAsk = hevc(rateMode = android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        val decision = EncoderWarmupPolicy.take(held = hevc(), ageMs = 1_000, requested = cbrAsk)
        assertEquals(
            EncoderWarmupPolicy.Verdict.Miss.Reason.MISMATCH,
            (decision as EncoderWarmupPolicy.Verdict.Miss).reason,
        )
    }

    @Test fun aPlanTaggedWarmEntryServesItsOwnTaggedAsk() {
        // the honest HIT side of the same rule: an HDR10 refill warms a
        // BT2020/ST2084 entry and the NEXT HDR10 job of the same shape
        // takes it — the tags are identity, not a blanket refusal
        val hdr10 = hevc(
            colorStandard = android.media.MediaFormat.COLOR_STANDARD_BT2020,
            colorTransfer = android.media.MediaFormat.COLOR_TRANSFER_ST2084,
        )
        assertTrue(
            EncoderWarmupPolicy.take(held = hdr10, ageMs = 1_000, requested = hdr10)
                is EncoderWarmupPolicy.Verdict.Hit,
        )
    }

    @Test fun theExportPlanTagFoldCarriesThePlansOwnTags() {
        // the writer-side spec shape (createVideoEncoder / the refill):
        // an SDR plan's tags land in the spec EXACTLY (BT709/limited/SDR),
        // and the VBR default (the settings' own rate mode) matches the
        // pool's configured mode — the SDR 10-bit HEVC shape is warmable
        val ultra = listOf(
            EncoderFacts(
                "c2.qti.hevc.encoder", "video/hevc", hardware = true,
                profiles = setOf(1, 2, 4096),
                bitrateModes = setOf(1, 2), bitrateRangeBps = 1_000_000..160_000_000,
                maxWidth = 8192, maxHeight = 8192,
            ),
        )
        val sdrPlan = ExportPlanner.resolve(
            ExportSettings(codec = ExportCodec.HEVC, bitDepth = 10),
            ExportInput(1920, 1080, 30.0), ultra,
            ExportContext(tenBitPathAvailable = true),
        )
        assertEquals(ExportColorTags.SDR, sdrPlan.colorTags)
        assertEquals(android.media.MediaFormat.COLOR_STANDARD_BT709, sdrPlan.colorTags.colorStandard)
        assertEquals(android.media.MediaFormat.COLOR_RANGE_LIMITED, sdrPlan.colorTags.colorRange)
        assertEquals(android.media.MediaFormat.COLOR_TRANSFER_SDR_VIDEO, sdrPlan.colorTags.colorTransfer)
        assertEquals(
            android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
            sdrPlan.effective.rateMode.mediaCodecMode,
        )
    }

    @Test fun expiredEntryIsAMissEvenOnExactMatch() {
        val decision = EncoderWarmupPolicy.take(
            held = hevc(), ageMs = EncoderWarmup.TTL_MS + 1, requested = hevc(),
        )
        assertTrue(decision is EncoderWarmupPolicy.Verdict.Miss)
        assertEquals(
            EncoderWarmupPolicy.Verdict.Miss.Reason.EXPIRED,
            (decision as EncoderWarmupPolicy.Verdict.Miss).reason,
        )
    }

    @Test fun theTtlBoundaryIsInclusive() {
        // age == TTL is still trusted; one ms past it is not
        assertTrue(
            EncoderWarmupPolicy.take(hevc(), EncoderWarmup.TTL_MS, hevc())
                is EncoderWarmupPolicy.Verdict.Hit,
        )
        assertFalse(EncoderWarmupPolicy.expired(EncoderWarmup.TTL_MS))
        assertTrue(EncoderWarmupPolicy.expired(EncoderWarmup.TTL_MS + 1))
        assertFalse(EncoderWarmupPolicy.expired(EncoderWarmup.TTL_MS - 1))
    }

    @Test fun expiredBeatsMismatchReportingWhenBothApply() {
        // a mismatched AND expired entry names EXPIRED first: the entry
        // is dropped either way, and expired is the reason that says
        // "the pool would have had to rebuild it anyway"
        val decision = EncoderWarmupPolicy.take(
            held = hevc(), ageMs = EncoderWarmup.TTL_MS + 1, requested = hevc(frameRateHint = 60),
        )
        assertEquals(
            EncoderWarmupPolicy.Verdict.Miss.Reason.EXPIRED,
            (decision as EncoderWarmupPolicy.Verdict.Miss).reason,
        )
    }

    // ---- the gate resolution (FeatureFlags' own rule) ----

    @Test fun prewarmGateDefaultsOnAndCanOnlyTurnOffInDebug() {
        // default ON in release AND debug (the property is the kill switch)
        assertTrue(FeatureFlags.resolvePrewarmEnabled(isDebug = false) { "0" })
        assertTrue(FeatureFlags.resolvePrewarmEnabled(isDebug = false) { "1" })
        assertTrue(FeatureFlags.resolvePrewarmEnabled(isDebug = true) { null })
        assertTrue(FeatureFlags.resolvePrewarmEnabled(isDebug = true) { "1" })
        // the ONLY way off: debug + the explicit 0
        assertFalse(FeatureFlags.resolvePrewarmEnabled(isDebug = true) { "0" })
        // anything else the property might carry is not "0": the default stands
        assertTrue(FeatureFlags.resolvePrewarmEnabled(isDebug = true) { "" })
        assertTrue(FeatureFlags.resolvePrewarmEnabled(isDebug = true) { "off" })
    }

    // ---- the trace lines (the owner's grep format) ----

    @Test fun theSpecLineCarriesEveryField() {
        val line = hevc().specLine()
        assertEquals("hevc-1080x1920 br=8400000 fps=30 kfi=0.5 m10", line)
    }

    @Test fun theSpecLineOmitsTheMain10TagForEightBit() {
        val line = hevc(tenBitMain10 = false).specLine()
        assertEquals("hevc-1080x1920 br=8400000 fps=30 kfi=0.5", line)
    }

    @Test fun theTraceLinesAreStable() {
        assertEquals(
            "warm spec=hevc-1080x1920 br=8400000 fps=30 kfi=0.5 m10",
            EncoderWarmupTrace.prewarm(hevc()),
        )
        assertEquals(
            "warm failed reason=resource",
            EncoderWarmupTrace.prewarmFailed("resource"),
        )
        assertEquals(
            "take hit spec=hevc-1080x1920 br=8400000 fps=30 kfi=0.5 m10 ageMs=42",
            EncoderWarmupTrace.taken(hevc(), 42),
        )
        assertEquals(
            "take miss reason=empty spec=hevc-1080x1920 br=8400000 fps=30 kfi=0.5 m10",
            EncoderWarmupTrace.missed(hevc(), "empty"),
        )
        assertEquals("release reason=clear", EncoderWarmupTrace.released("clear"))
    }

    // ---- the app-open default shape ----

    @Test fun theDefaultWarmIsTheMcrawProxyShape() {
        // HEVC Main10, the 1080 portrait grid, the reference-rate bitrate
        // (ProxyGpuSpec.hevcBitrateBps(30.0)), the settings' own 0.5 s GOP —
        // the proxy queue is the app's own first automatic encoder consumer
        val spec = EncoderWarmupDefaults.mcrawProxyHevc()
        assertEquals("video/hevc", spec.mime)
        assertEquals(1080, spec.width)
        assertEquals(1920, spec.height)
        assertEquals(8_400_000, spec.bitrateBps)
        assertEquals(30, spec.frameRateHint)
        assertEquals(0.5f, spec.keyframeIntervalSec)
        assertTrue(spec.tenBitMain10)
        // and the bitrate really is the proxy table's reference answer
        assertEquals(
            com.ritim.ritimcraw.proxy.ProxyGpuSpec.hevcBitrateBps(30.0),
            spec.bitrateBps,
        )
        // and it MATCHES the spec a 30 fps 1080-portrait MCRAW proxy job asks for
        assertTrue(
            EncoderWarmupPolicy.take(spec, ageMs = 0, requested = spec)
                is EncoderWarmupPolicy.Verdict.Hit,
        )
    }
}
