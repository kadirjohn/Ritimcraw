package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.timeline.FrameRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 2.4 · the encoder capability verdict over FAKE device encoders (docs/CREATE_PROJECT.md §5). */
class EncoderCapabilityCheckTest {

    /** A fake encoder: sizes up to [maxLong]×[maxShort] (either orientation), [maxPixelRate] pixels per second. */
    private class Fake(
        override val mime: String,
        val maxLong: Int,
        val maxShort: Int,
        val maxPixelRate: Double,
        override val widthAlignment: Int = 2,
        override val heightAlignment: Int = 2,
    ) : VideoEncoderCaps {
        override fun supportsSize(width: Int, height: Int): Boolean =
            maxOf(width, height) <= maxLong && minOf(width, height) <= maxShort

        override fun supports(width: Int, height: Int, fps: Double): Boolean =
            supportsSize(width, height) && width.toDouble() * height * fps <= maxPixelRate + 1.0
    }

    private val avc = Fake(EncoderCapabilityCheck.AVC, 3840, 2160, 3840.0 * 2160 * 60)
    private val hevc = Fake(EncoderCapabilityCheck.HEVC, 3840, 2160, 3840.0 * 2160 * 120)
    private val phone = listOf(avc, hevc)

    private fun fmt(tier: ResolutionTier, rate: FrameRate, shape: AspectShape = AspectShape.WIDE_16_9) =
        ProjectFormats.BLANK.copy(shape = shape, tier = tier, rate = rate)

    @Test
    fun no_encoder_list_is_unknown_with_only_the_static_ceiling() {
        assertEquals(EncoderVerdict.Unknown(false), EncoderCapabilityCheck.check(ProjectFormats.BLANK, null))
        assertEquals(EncoderVerdict.Unknown(false), EncoderCapabilityCheck.check(ProjectFormats.BLANK, emptyList()))
        assertEquals(EncoderVerdict.Unknown(true), EncoderCapabilityCheck.check(fmt(ResolutionTier.P4320, FrameRate(120)), null))
        assertEquals(EncoderVerdict.Unknown(true), EncoderCapabilityCheck.check(fmt(ResolutionTier.P4320, FrameRate(60)), null))
        assertEquals(EncoderVerdict.Unknown(false), EncoderCapabilityCheck.check(fmt(ResolutionTier.P2160, FrameRate(120)), null))
        // a non-video mime is ignored → unknown
        assertTrue(EncoderCapabilityCheck.check(ProjectFormats.BLANK, listOf(Fake("video/vp9", 9999, 9999, 1e12))) is EncoderVerdict.Unknown)
    }

    @Test
    fun a_supported_choice_lists_its_encoders_and_flags_hevc_only() {
        val both = EncoderCapabilityCheck.check(ProjectFormats.BLANK, phone) as EncoderVerdict.Supported
        assertEquals(listOf(EncoderCapabilityCheck.AVC, EncoderCapabilityCheck.HEVC), both.mimes)
        assertFalse(both.hevcOnly)
        val uhd120 = EncoderCapabilityCheck.check(fmt(ResolutionTier.P2160, FrameRate(120)), phone) as EncoderVerdict.Supported
        assertTrue(uhd120.hevcOnly)
    }

    @Test
    fun eight_k_at_120_is_refused_with_the_nearest_supported_size() {
        val v = EncoderCapabilityCheck.check(fmt(ResolutionTier.P4320, FrameRate(120)), phone) as EncoderVerdict.Unsupported
        assertEquals(EncoderVerdict.Unsupported.Reason.SIZE, v.reason)
        assertEquals(ResolutionTier.P2160, v.sameRate!!.tier) // HEVC makes 2160p120
        assertEquals(FrameRate(120), v.sameRate!!.rate)
        assertNull("no rate makes 8K on this phone", v.sameSize)
    }

    @Test
    fun a_rate_above_every_encoder_at_that_size_proposes_both_ways() {
        val avcOnly = listOf(avc)
        val v = EncoderCapabilityCheck.check(fmt(ResolutionTier.P2160, FrameRate(120)), avcOnly) as EncoderVerdict.Unsupported
        assertEquals(EncoderVerdict.Unsupported.Reason.RATE, v.reason)
        assertEquals(ResolutionTier.P1440, v.sameRate!!.tier) // 2560x1440x120 < 3840x2160x60
        assertEquals(FrameRate(60), v.sameSize!!.rate) // the highest preset below 120 at 2160p
        assertEquals(ResolutionTier.P2160, v.sameSize!!.tier)
        assertEquals("2560×1440 · 120", EncoderCapabilityCheck.proposalText(v.sameRate!!))
    }

    @Test
    fun the_same_size_proposal_walks_rational_presets_too() {
        val tight = listOf(Fake(EncoderCapabilityCheck.AVC, 3840, 2160, 3840.0 * 2160 * 59.95))
        val v = EncoderCapabilityCheck.check(fmt(ResolutionTier.P2160, FrameRate(60)), tight) as EncoderVerdict.Unsupported
        assertEquals(FrameRate.NTSC_59_94, v.sameSize!!.rate)
    }

    @Test
    fun a_custom_size_off_the_encoder_alignment_is_aligned() {
        val strict = listOf(Fake(EncoderCapabilityCheck.AVC, 4096, 4096, 1e12, widthAlignment = 16, heightAlignment = 16))
        val custom = ProjectFormats.BLANK.copy(shape = null, customWidth = 1000, customHeight = 1000)
        val v = EncoderCapabilityCheck.check(custom, strict) as EncoderVerdict.Unsupported
        assertEquals(EncoderVerdict.Unsupported.Reason.ALIGNMENT, v.reason)
        assertEquals(1008 to 1008, v.sameRate!!.width to v.sameRate!!.height) // tie rounds up
        assertTrue(EncoderCapabilityCheck.check(custom.copy(customWidth = 1008, customHeight = 992), strict) is EncoderVerdict.Supported)
    }

    @Test
    fun a_too_large_custom_size_scales_down_keeping_its_ratio() {
        val custom = ProjectFormats.BLANK.copy(shape = null, customWidth = 6000, customHeight = 4000)
        val v = EncoderCapabilityCheck.check(custom, phone) as EncoderVerdict.Unsupported
        assertEquals(EncoderVerdict.Unsupported.Reason.SIZE, v.reason)
        val p = v.sameRate!!
        assertEquals(3240 to 2160, p.width to p.height) // short side 2160, 3:2 kept
    }

    @Test
    fun alignment_and_smaller_sizes_helpers() {
        assertEquals(1008, EncoderCapabilityCheck.alignNearest(1000, 16))
        assertEquals(1072, EncoderCapabilityCheck.alignNearest(1079, 16))
        assertEquals(1080, EncoderCapabilityCheck.alignNearest(1080, 2))
        assertEquals(16, EncoderCapabilityCheck.alignNearest(3, 16))
        val tiers = EncoderCapabilityCheck.smallerSizes(fmt(ResolutionTier.P2160, FrameRate(30)), phone).map { it.tier }
        assertEquals(listOf(ResolutionTier.P1440, ResolutionTier.P1080, ResolutionTier.P720), tiers)
        assertTrue(EncoderCapabilityCheck.smallerSizes(fmt(ResolutionTier.P720, FrameRate(30)), phone).isEmpty())
    }
}
