package com.ritim.ritimcraw.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The export sheet's pure decisions (E1c): produced line, estimates, choices, remembered settings. */
class ExportSheetModelTest {

    private val subject = ExportSheetModel.Subject(1920, 1080, 30.0, 60.0)
    private val hevcFacts = listOf(
        EncoderFacts("c2.t.hevc", "video/hevc", true, maxWidth = 8192, maxHeight = 8192, bitrateRangeBps = 1_000_000..160_000_000),
        EncoderFacts("c2.t.avc", "video/avc", true, maxWidth = 8192, maxHeight = 8192, bitrateRangeBps = 1_000_000..200_000_000),
    )

    @Test
    fun the_default_is_the_compatible_preset_and_the_plan_says_what_is_produced() {
        val s = ExportSheetModel.defaultSettings()
        assertEquals(ExportPreset.COMPATIBLE, ExportPreset.of(s))
        val p = ExportSheetModel.plan(s, subject, hevcFacts)
        assertTrue(p.ok)
        assertEquals("video/avc", p.mime)
        assertEquals(1920, p.width)
        assertEquals(30.0, p.fps, 0.0)
        assertEquals(8, p.bitDepth)
        // size estimate = (video + audio) bits over the clip length
        assertEquals(p.estimatedBytes(60.0), ((p.bitrateBps + 192_000L) * 60 / 8))
    }

    @Test
    fun a_preset_without_hevc_on_the_device_falls_back_to_avc() {
        val avcOnly = hevcFacts.filter { it.mime == "video/avc" }
        assertFalse(ExportSheetModel.hevcAvailable(avcOnly))
        assertTrue(ExportSheetModel.hevcAvailable(hevcFacts))
        assertTrue(ExportSheetModel.hevcAvailable(emptyList())) // unknown facts: the encode decides
        assertEquals(ExportCodec.AVC, ExportSheetModel.applyPreset(ExportSettings(), ExportPreset.SMALLER, avcOnly).codec)
        assertEquals(ExportCodec.HEVC, ExportSheetModel.applyPreset(ExportSettings(), ExportPreset.SMALLER, hevcFacts).codec)
    }

    @Test
    fun a_changed_setting_makes_the_preset_custom() {
        val s = ExportSheetModel.defaultSettings().copy(rateMode = ExportRateMode.CBR)
        assertEquals(ExportPreset.CUSTOM, ExportPreset.of(s))
    }

    @Test
    fun a_device_without_facts_still_plans_by_mime() {
        val p = ExportSheetModel.plan(ExportSettings(codec = ExportCodec.HEVC), subject, emptyList())
        assertTrue(p.ok)
        assertNull(p.encoderName)
        assertEquals("video/hevc", p.mime)
    }

    @Test
    fun the_time_estimate_comes_only_from_a_measured_export() {
        assertNull(ExportSheetModel.estimatedSeconds(subject, null))
        assertNull(ExportSheetModel.rateOf(null))
        // last export: 1080p30 for 30 s took 15 s of wall time -> 2x real time
        val report = ExportReport(
            "e", true, "video/avc", 1920, 1080, 30.0, 8, "VBR", null, 1f, 1, 128, 1, 30.0,
            emptyList(), emptyList(), wallMs = 15_000,
        )
        val rate = ExportSheetModel.rateOf(report)
        assertNotNull(rate)
        // a 60 s clip of the same size: 30 s
        assertEquals(30.0, ExportSheetModel.estimatedSeconds(subject, rate)!!, 1e-6)
        // 4K costs 4x the pixels -> 4x the time
        val uhd = subject.copy(width = 3840, height = 2160)
        assertEquals(120.0, ExportSheetModel.estimatedSeconds(uhd, rate)!!, 1e-6)
        // no wall time recorded -> no rate
        assertNull(ExportSheetModel.rateOf(report.copy(wallMs = null)))
    }

    @Test
    fun the_latest_rate_is_the_newest_done_mp4_with_a_report() {
        fun job(id: String, state: State, t: Target, wall: Long?) = ExportJob(
            id, "s", com.ritim.ritimcraw.data.GradeK(), t, state,
            report = ExportReport("e", true, "video/avc", 1000, 1000, 10.0, 8, "VBR", null, 1f, 1, 128, 1, 10.0, emptyList(), emptyList(), wallMs = wall),
        )
        val jobs = listOf(job("a", State.DONE, Target.MP4, 10_000), job("b", State.DONE, Target.MP4, 20_000), job("c", State.FAILED, Target.MP4, 1_000))
        // c failed, so b (the newest DONE) wins: 1000*1000*10*10 px over 20 s
        assertEquals(1000.0 * 1000 * 10 * 10 / 20.0, ExportSheetModel.latestRate(jobs)!!.pixelsPerSecond, 1e-6)
        assertNull(ExportSheetModel.latestRate(emptyList()))
    }

    @Test
    fun profile_choices_per_codec_start_with_auto() {
        assertEquals(listOf(null, 2, 8), ExportSheetModel.profileChoices(ExportCodec.AVC))
        assertEquals(listOf(null, 1), ExportSheetModel.profileChoices(ExportCodec.HEVC))
        assertEquals("High", ExportSheetModel.profileName(ExportCodec.AVC, 8))
        assertEquals("Main", ExportSheetModel.profileName(ExportCodec.HEVC, 1))
    }

    @Test
    fun remembered_settings_round_trip_and_unreadable_text_is_not_guessed() {
        val s = ExportSettings(
            codec = ExportCodec.HEVC, rateMode = ExportRateMode.CBR, bitrateLevel = BitrateLevel.CUSTOM,
            customMbps = 42.5, keyframe = KeyframeInterval.HALF, profile = 1, audioKbps = 256,
        )
        assertEquals(s, ExportSettingsPrefs.decode(ExportSettingsPrefs.encode(s)))
        assertNull(ExportSettingsPrefs.decode(null))
        assertNull(ExportSettingsPrefs.decode("not json"))
        assertNull(ExportSettingsPrefs.decode("{\"v\":99,\"codec\":\"AVC\"}")) // a newer version
    }

    @Test
    fun the_ten_bit_context_needs_every_condition() {
        fun ctx(probe: Boolean = true, orig: Boolean = true, crop: Boolean = true, straight: Boolean = true, gpu: Boolean = true) =
            ExportSheetModel.tenBitContext(probe, orig, crop, straight, gpu).tenBitPathAvailable
        assertTrue(ctx())
        assertFalse(ctx(probe = false))
        assertFalse(ctx(orig = false))
        assertFalse(ctx(crop = false))
        assertFalse(ctx(straight = false))
        assertFalse(ctx(gpu = false))
    }

    @Test
    fun quality_is_10_bit_only_where_the_path_and_the_encoder_allow_it() {
        val tenEnc = listOf(
            EncoderFacts("c2.t.hevc", "video/hevc", true, profiles = setOf(1, 2), colorFormats = setOf(54), maxWidth = 8192, maxHeight = 8192),
        )
        val noTen = listOf(
            EncoderFacts("c2.t.hevc", "video/hevc", true, profiles = setOf(1), colorFormats = setOf(0x7F420888), maxWidth = 8192, maxHeight = 8192),
        )
        assertEquals(10, ExportSheetModel.applyPreset(ExportSettings(), ExportPreset.QUALITY, tenEnc, tenBit = true).bitDepth)
        assertEquals(8, ExportSheetModel.applyPreset(ExportSettings(), ExportPreset.QUALITY, tenEnc, tenBit = false).bitDepth)
        assertEquals(8, ExportSheetModel.applyPreset(ExportSettings(), ExportPreset.QUALITY, noTen, tenBit = true).bitDepth)
        // the 10-bit and 8-bit variants are the same preset, so a resolution change does not turn it Custom
        val q10 = ExportSheetModel.applyPreset(ExportSettings(), ExportPreset.QUALITY, tenEnc, tenBit = true)
        assertEquals(ExportPreset.QUALITY, ExportPreset.of(q10))
        assertEquals(ExportPreset.QUALITY, ExportPreset.of(q10.copy(bitDepth = 8)))
        // 10-bit without HEVC does not exist
        assertEquals(8, ExportPreset.QUALITY.apply(ExportSettings(), hevcAvailable = false, tenBitAvailable = true).bitDepth)
    }

    @Test
    fun a_ten_bit_request_the_path_cannot_serve_plans_8_bit_with_a_fix() {
        val facts = listOf(
            EncoderFacts("c2.t.hevc", "video/hevc", true, profiles = setOf(1, 2), colorFormats = setOf(54), maxWidth = 8192, maxHeight = 8192),
        )
        val s = ExportSettings(codec = ExportCodec.HEVC, bitDepth = 10)
        val no = ExportSheetModel.plan(s, subject, facts, ExportContext(tenBitPathAvailable = false))
        assertEquals(8, no.bitDepth)
        val issue = no.issues.single { it.kind == ExportIssue.Kind.TEN_BIT_UNAVAILABLE }
        assertEquals(8, issue.fix!!.bitDepth)
        val yes = ExportSheetModel.plan(s, subject, facts, ExportContext(tenBitPathAvailable = true))
        assertEquals(10, yes.bitDepth)
        assertEquals(2, yes.profile)
    }

    // ---- bitrate ladder up to the encoder's ceiling (P2, 2026-11-25) ----

    private val uhd = ExportSheetModel.Subject(3840, 2160, 30.0, 60.0)
    private fun hevcUhd(level: BitrateLevel, extra: ExportSettings.() -> ExportSettings = { this }) =
        ExportSheetModel.plan(
            ExportSettings(codec = ExportCodec.HEVC, bitrateLevel = level).extra(), uhd, hevcFacts,
        )

    @Test
    fun the_sheet_offers_the_extra_steps_when_the_encoder_lists_a_ceiling() {
        val plan = hevcUhd(BitrateLevel.STANDARD)
        assertEquals(
            listOf("LOW", "STANDARD", "HIGH", "MAX", "HIGHER", "CEILING", "CUSTOM"),
            ExportSheetModel.offeredBitrateLevels(plan, hevcFacts, BitrateLevel.STANDARD).map { it.name },
        )
    }

    @Test
    fun without_a_listed_ceiling_the_extra_steps_are_not_offered_unless_already_chosen() {
        val noCeiling = hevcFacts.map { EncoderFacts(it.name, it.mime, it.hardware, maxWidth = 8192, maxHeight = 8192) }
        val plan = ExportSheetModel.plan(ExportSettings(codec = ExportCodec.HEVC), uhd, noCeiling)
        assertEquals(
            listOf("LOW", "STANDARD", "HIGH", "MAX", "CUSTOM"),
            ExportSheetModel.offeredBitrateLevels(plan, noCeiling, BitrateLevel.STANDARD).map { it.name },
        )
        // A saved CEILING pick never vanishes from its own picker.
        assertTrue(BitrateLevel.CEILING in ExportSheetModel.offeredBitrateLevels(plan, noCeiling, BitrateLevel.CEILING))
    }

    @Test
    fun the_ceiling_step_plans_exactly_the_listed_ceiling_with_no_warning() {
        val p = hevcUhd(BitrateLevel.CEILING)
        assertEquals(160_000_000, p.bitrateBps)
        assertTrue(p.issues.none { it.kind == ExportIssue.Kind.BITRATE_ABOVE_CEILING })
        val h = hevcUhd(BitrateLevel.HIGHER)
        assertEquals(117_500_000, h.bitrateBps)
        // MAX itself is untouched (preset meaning does not change).
        assertEquals(75_000_000, hevcUhd(BitrateLevel.MAX).bitrateBps)
    }

    @Test
    fun custom_is_free_up_to_the_ceiling_and_above_it_only_with_uncapped() {
        fun custom(mbps: Double, uncapped: Boolean) =
            hevcUhd(BitrateLevel.CUSTOM) { copy(customMbps = mbps, uncapped = uncapped) }
        assertEquals(160_000_000, custom(160.0, false).bitrateBps)
        assertTrue(custom(160.0, false).issues.none { it.kind == ExportIssue.Kind.BITRATE_ABOVE_CEILING })
        val clamped = custom(200.0, false)
        assertEquals(160_000_000, clamped.bitrateBps)
        assertTrue(clamped.issues.any { it.kind == ExportIssue.Kind.BITRATE_ABOVE_CEILING })
        val over = custom(200.0, true)
        assertEquals(200_000_000, over.bitrateBps)
        assertTrue(over.issues.any { it.kind == ExportIssue.Kind.BITRATE_UNCAPPED_RISK })
    }

    @Test
    fun the_quality_level_is_listed_only_while_it_is_the_current_choice() {
        val plan = hevcUhd(BitrateLevel.QUALITY)
        assertTrue(BitrateLevel.QUALITY in ExportSheetModel.offeredBitrateLevels(plan, hevcFacts, BitrateLevel.QUALITY))
        assertTrue(BitrateLevel.QUALITY !in ExportSheetModel.offeredBitrateLevels(plan, hevcFacts, BitrateLevel.STANDARD))
    }

    // ---- E1f-2 (G2): the plan's output fps, the output count/duration ----

    @Test
    fun the_plan_resolves_at_the_target_fps_when_converting() {
        // §3.4: a converting export plans at the TARGET's EXACT rate — the
        // bitrate table and the capability queries model the stream the
        // encoder really makes. The 29.97 label is a display string; the
        // plan's rate is the rational 30000/1001.
        val converting = ExportSettings(targetFps = TargetFps.FPS_29_97)
        val p = ExportSheetModel.plan(converting, subject, hevcFacts)
        assertEquals(30_000.0 / 1001.0, p.fps, 1e-9)
        // SOURCE keeps the subject's measured fps, untouched.
        val source = ExportSheetModel.plan(ExportSettings(targetFps = TargetFps.SOURCE), subject, hevcFacts)
        assertEquals(30.0, source.fps, 0.0)
        assertEquals(30.0, ExportSheetModel.planFps(subject, TargetFps.SOURCE), 0.0)
        for (t in TargetFps.entries.filter { it != TargetFps.SOURCE }) {
            assertEquals(t.num.toDouble() / t.den, ExportSheetModel.planFps(subject, t), 0.0)
        }
    }

    @Test
    fun the_converted_subject_carries_the_output_count_and_duration() {
        // The worker note's framesTotal/durationSec table, on the
        // production mapping (no inline copy): a 60 s 30 fps clip (1800
        // real frames, span 59.97 s) at each target answers the OUTPUT's
        // own facts. 30->24: lastJ = floor(59_970_000*24/1e6) = 1439 ->
        // 1440 output frames; duration = 1439*41_667/1e6 + 1/24 s.
        val src = ExportSheetModel.Subject(1920, 1080, 30.0, 59.97, frames = 1800)
        val table = listOf(
            // target -> (fps, outputFrames, durationSec)
            TargetFps.FPS_24 to 1440,
            TargetFps.FPS_25 to 1500, // floor(59.97*25)=1499 -> 1500
            TargetFps.FPS_30 to 1800, // identity count at an exact 30 span
            TargetFps.FPS_50 to 2999, // floor(59.97*50)=2998 -> 2999
            TargetFps.FPS_60 to 3599, // floor(59.97*60)=3598 -> 3599
        )
        for ((target, frames) in table) {
            val out = ExportSheetModel.converted(src, target)
            assertEquals("frames $target", frames, FrameRateMap.map(target, 30.0, 1800, 59_970_000L).outputFrames)
            assertEquals("fps $target", target.num.toDouble() / target.den, out.fps, 0.0)
            // duration = last grid pts + one target period — the exporter's
            // own durationSec rule, on the target's exact grid.
            val lastPts = FrameRateMap.gridPtsUs(frames - 1, target)
            assertEquals(
                "duration $target",
                lastPts / 1_000_000.0 + 1.0 / (target.num.toDouble() / target.den),
                out.durationSec,
                1e-9,
            )
            // The source's own facts never leak into the converted subject.
            assertTrue("duration $target", kotlin.math.abs(out.durationSec - 59.97) < 0.05)
        }
    }

    @Test
    fun the_converted_subject_never_guesss_an_unknown_frame_count() {
        // frames 0 (unknown): NO conversion facts — the subject comes back
        // untouched (the sheet then estimates from the source's own facts,
        // the honest fallback), and SOURCE never converts at all.
        val noFrames = ExportSheetModel.Subject(1920, 1080, 30.0, 59.97, frames = 0)
        assertEquals(noFrames, ExportSheetModel.converted(noFrames, TargetFps.FPS_24))
        assertEquals(subject, ExportSheetModel.converted(subject, TargetFps.SOURCE))
        // A zero-span MULTI-frame subject is the §4.2 rule's own answer,
        // never a guess: zero span is a single instant, so the conversion
        // says one output frame at one target period.
        val zeroSpan = ExportSheetModel.Subject(1920, 1080, 30.0, 0.0, frames = 1800)
        val out = ExportSheetModel.converted(zeroSpan, TargetFps.FPS_24)
        assertEquals(24.0, out.fps, 0.0)
        assertEquals(1.0 / 24.0, out.durationSec, 1e-12)
    }

    @Test
    fun a_single_frame_clip_converts_to_one_frame_at_one_target_period() {
        // span 0: floor+1 gives 1 output frame (the §4.2 corrected count
        // — ceil would drop the ONLY frame), duration = 1/target.
        val one = ExportSheetModel.Subject(1920, 1080, 30.0, 0.0, frames = 1)
        val out = ExportSheetModel.converted(one, TargetFps.FPS_60)
        assertEquals(60.0, out.fps, 0.0)
        assertEquals(1.0 / 60.0, out.durationSec, 1e-12)
    }

    @Test
    fun the_size_estimate_uses_the_converted_duration() {
        // The summary's size line answers the MOVIE the encode makes: with
        // a conversion the estimatedBytes run over the OUTPUT duration
        // (the converted subject), never the source's — pinned on the 60 s
        // 30 fps clip converting to 24 (1440 frames, 60.000 - ish s: the
        // grid's last point + 1/24).
        val s = ExportSheetModel.defaultSettings()
        val src = ExportSheetModel.Subject(1920, 1080, 30.0, 59.97, frames = 1800)
        val out = ExportSheetModel.converted(src, TargetFps.FPS_24)
        val plan = ExportSheetModel.plan(s.copy(targetFps = TargetFps.FPS_24), src, hevcFacts)
        assertEquals(
            plan.estimatedBytes(out.durationSec),
            ((plan.bitrateBps + 192_000L) * out.durationSec / 8).toLong(),
        )
        // And the two durations really differ (the grid answer is not the
        // source's wall span).
        assertTrue(kotlin.math.abs(out.durationSec - src.durationSec) > 0.0)
    }

    @Test
    fun prores_and_apv_hide_bitrate_offer_their_choices_and_plan_hdr_honestly() {
        // ProRes selected: no bitrate / rate-mode / keyframe rows; its profile is a main row (LT..4444).
        val pr = ExportSettings(codec = ExportCodec.PRORES)
        val adv = com.ritim.ritimcraw.ui.editor.ExportSheetState.advancedRows(pr.codec).map { it.name }
        assertFalse("BITRATE" in adv || "RATE_MODE" in adv || "KEYFRAME" in adv || "PROFILE" in adv)
        assertTrue("PROFILE" in com.ritim.ritimcraw.ui.editor.ExportSheetState.mainRows(false, pr.codec).map { it.name })
        assertTrue("BITRATE" in com.ritim.ritimcraw.ui.editor.ExportSheetState.advancedRows(ExportCodec.HEVC).map { it.name })
        assertEquals(listOf(1, 2, 3, 4), ExportSheetModel.profileChoices(ExportCodec.PRORES))
        assertTrue(ExportSheetModel.profileSelected(pr, ProResProfile.HQ.id))
        // The list: ProRes only with the FFmpeg build, APV only on API 36+.
        assertEquals(listOf(ExportCodec.AVC, ExportCodec.HEVC), ExportSheetModel.codecChoices(35, proResBuilt = false))
        assertEquals(ExportCodec.entries.toList(), ExportSheetModel.codecChoices(36, proResBuilt = true))
        // HDR: an HLG pick keeps ProRes (the HdrDelivery fold); the clip sheet plans it SDR with the
        // issue (no 16-bit delivery frame), the timeline context (16-bit frames) delivers HLG.
        val hlg = ExportSheetModel.withRange(pr, ExportDynamicRange.HLG)
        assertEquals(ExportCodec.PRORES, hlg.codec)
        val clip = ExportSheetModel.plan(hlg, subject, emptyList(), ExportSheetModel.sheetContext(hlg.codec, ExportContext(tenBitPathAvailable = true)))
        assertEquals(ExportDynamicRange.SDR, clip.effective.dynamicRange)
        assertTrue(clip.issues.any { it.kind == ExportIssue.Kind.DYNAMIC_RANGE_UNAVAILABLE })
        val timeline = ExportSheetModel.plan(hlg, subject, emptyList(), ExportContext(tenBitPathAvailable = true))
        assertEquals(ExportColorTags.Hlg, timeline.colorTags)
        assertEquals(ExportCodec.HEVC, ExportSheetModel.withRange(ExportSettings(), ExportDynamicRange.HDR10).codec)
        assertTrue(ExportSheetModel.gbPerMinute(clip) > 1.0) // 422 HQ 1080p30 ≈ 221 Mb/s ≈ 1.7 GB/min
        // APV badge states.
        assertEquals(ExportSheetModel.ApvBadge.CHECKING, ExportSheetModel.apvBadge(null))
        assertEquals(ExportSheetModel.ApvBadge.HARDWARE, ExportSheetModel.apvBadge(ApvEncoderChoice.MediaCodec("c2.x.apv", true)))
        assertEquals(ExportSheetModel.ApvBadge.SOFTWARE, ExportSheetModel.apvBadge(ApvEncoderChoice.MediaCodec("c2.android.apv", false)))
        assertEquals(ExportSheetModel.ApvBadge.SOFTWARE, ExportSheetModel.apvBadge(ApvEncoderChoice.Software))
        val none = ExportSheetModel.apvBadge(ApvEncoderChoice.Unavailable(ApvEncoderChoice.Reason.FAILED))
        assertEquals(ExportSheetModel.ApvBadge.UNAVAILABLE, none)
        assertFalse(ExportSheetModel.apvSelectable(none))
        assertFalse(ExportSheetModel.apvSelectable(ExportSheetModel.ApvBadge.CHECKING))
    }
}
