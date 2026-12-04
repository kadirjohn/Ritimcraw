package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.metadata.Field
import com.ritim.ritimcraw.data.metadata.LogDiagnosis
import com.ritim.ritimcraw.data.metadata.MetadataBuilder
import com.ritim.ritimcraw.data.timeline.FrameRate
import com.ritim.ritimcraw.data.timeline.TimelineOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 2.4 · the project format vocabulary and the source-based suggestion (docs/CREATE_PROJECT.md §3–4). */
class ProjectSuggestionTest {

    private fun facts(
        w: Int = 1920,
        h: Int = 1080,
        rotation: Int = 0,
        nominal: Double? = 30.0,
        measured: Double? = 30.0,
        transfer: String? = null,
        log: Boolean = false,
        kind: SourceKind = SourceKind.ENCODED,
    ) = SourceFacts(kind, w, h, rotation, nominal, measured, transfer, log)

    private fun suggest(f: SourceFacts) = ProjectSuggestion.suggest(f)

    private fun size(f: ProjectFormat) = f.width to f.height

    // ------------------------------------------------------------ vocabulary

    @Test
    fun the_blank_project_is_16_9_1080p_30_fps_709_sdr() {
        val b = ProjectFormats.BLANK
        assertEquals(1920 to 1080, size(b))
        assertEquals(FrameRate(30), b.rate)
        assertEquals(DeliveryProfile.SDR_709, b.delivery)
        assertEquals("16:9", AspectShape.WIDE_16_9.label(FrameOrientation.LANDSCAPE))
    }

    @Test
    fun derived_sizes_keep_exact_even_long_sides_and_round_the_rest_to_16() {
        fun s(shape: AspectShape, o: FrameOrientation, t: ResolutionTier) = ProjectFormats.sizeFor(shape, o, t)
        val l = FrameOrientation.LANDSCAPE
        val p = FrameOrientation.PORTRAIT
        assertEquals(1280 to 720, s(AspectShape.WIDE_16_9, l, ResolutionTier.P720))
        assertEquals(3840 to 2160, s(AspectShape.WIDE_16_9, l, ResolutionTier.P2160))
        assertEquals(7680 to 4320, s(AspectShape.WIDE_16_9, l, ResolutionTier.P4320))
        assertEquals(1080 to 1920, s(AspectShape.WIDE_16_9, p, ResolutionTier.P1080))
        assertEquals(1080 to 1350, s(AspectShape.SOCIAL_5_4, p, ResolutionTier.P1080)) // 4:5 feed standard, exact
        assertEquals(1440 to 1080, s(AspectShape.CLASSIC_4_3, l, ResolutionTier.P1080))
        assertEquals(2560 to 1080, s(AspectShape.ULTRA_21_9, l, ResolutionTier.P1080))
        assertEquals(5120 to 2160, s(AspectShape.ULTRA_21_9, l, ResolutionTier.P2160))
        assertEquals(1712 to 720, s(AspectShape.ULTRA_21_9, l, ResolutionTier.P720)) // 1706.67 → nearest 16
        assertEquals(1080 to 1080, s(AspectShape.SQUARE_1_1, p, ResolutionTier.P1080)) // a square ignores orientation
        for (shape in AspectShape.entries) for (o in FrameOrientation.entries) for (t in ResolutionTier.entries) {
            val (w, h) = s(shape, o, t)
            assertTrue("$shape $o $t even", w % 2 == 0 && h % 2 == 0)
            assertEquals("$shape $o $t short side = tier", t.short, minOf(w, h))
        }
    }

    @Test
    fun aspect_labels_follow_the_orientation() {
        assertEquals("9:16", AspectShape.WIDE_16_9.label(FrameOrientation.PORTRAIT))
        assertEquals("4:5", AspectShape.SOCIAL_5_4.label(FrameOrientation.PORTRAIT))
        assertEquals("21:9", AspectShape.ULTRA_21_9.label(FrameOrientation.LANDSCAPE))
        assertEquals("9:21", AspectShape.ULTRA_21_9.label(FrameOrientation.PORTRAIT))
        assertEquals(
            listOf("16:9", "9:16", "4:5", "1:1", "21:9", "4:3"),
            ProjectFormats.ASPECT_CHOICES.map { it.label },
        )
    }

    @Test
    fun a_format_writes_size_rate_and_delivery_into_the_output_and_reads_back() {
        val extras = mapOf("future" to JsonValue.Str("kept"))
        val f = ProjectFormats.BLANK.copy(
            shape = AspectShape.WIDE_16_9,
            orientation = FrameOrientation.PORTRAIT,
            tier = ResolutionTier.P2160,
            rate = FrameRate.NTSC_29_97,
            delivery = DeliveryProfile.HLG,
        )
        val out = f.applyTo(TimelineOutput(extras = extras))
        assertEquals(2160 to 3840, out.width to out.height)
        assertEquals(30, out.fps)
        assertEquals(FrameRate(30000, 1001), out.rate)
        assertEquals("rec2020", out.colorSpace)
        assertEquals("hlg", out.transfer)
        assertTrue(out.hdr)
        assertEquals(extras, out.extras)
        // read back: same choice; the Custom pair remembers the size (switching to Custom starts there)
        assertEquals(f.copy(customWidth = 2160, customHeight = 3840), ProjectFormats.fromOutput(out))
        // whole rate: no fraction stored
        val whole = ProjectFormats.BLANK.applyTo(TimelineOutput())
        assertEquals(0 to 0, whole.fpsNum to whole.fpsDen)
        assertEquals(DeliveryProfile.PQ, DeliveryProfile.of(TimelineOutput(transfer = "pq")))
        assertEquals(DeliveryProfile.SDR_709, DeliveryProfile.of(TimelineOutput(transfer = "srgb")))
    }

    @Test
    fun every_preset_round_trips_and_an_odd_output_reads_as_custom() {
        for (shape in AspectShape.entries) for (o in FrameOrientation.entries) for (t in ResolutionTier.entries) {
            val f = ProjectFormats.BLANK.copy(shape = shape, orientation = if (shape == AspectShape.SQUARE_1_1) FrameOrientation.LANDSCAPE else o, tier = t)
            val back = ProjectFormats.fromOutput(f.applyTo(TimelineOutput()))
            assertEquals("$shape $o $t", size(f), size(back))
            assertEquals(shape, back.shape)
        }
        val odd = ProjectFormats.fromOutput(TimelineOutput(width = 1000, height = 1500))
        assertNull(odd.shape)
        assertEquals(FrameOrientation.PORTRAIT, odd.orientation)
        assertEquals(1000 to 1500, size(odd))
    }

    @Test
    fun fps_presets_are_the_owner_list_with_rational_ntsc_rates() {
        assertEquals(
            listOf("23.976", "24", "25", "29.97", "30", "50", "59.94", "60", "120"),
            ProjectFormats.FPS_PRESETS.map { ProjectFormats.rateLabel(it) },
        )
        assertEquals(FrameRate(24000, 1001), ProjectFormats.FPS_PRESETS.first())
    }

    // ------------------------------------------------------------ size rules

    @Test
    fun a_rotated_phone_clip_suggests_a_vertical_project() {
        // stored 1920x1080, container orientation 90 → the viewer sees 1080x1920
        val s = suggest(facts(rotation = 90))
        assertEquals(1080 to 1920, s.visibleSize)
        assertEquals(AspectShape.WIDE_16_9, s.format.shape)
        assertEquals(FrameOrientation.PORTRAIT, s.format.orientation)
        assertEquals(1080 to 1920, size(s.format))
        // 180 does not swap
        assertEquals(1920 to 1080, size(suggest(facts(rotation = 180)).format))
    }

    @Test
    fun source_facts_apply_container_and_manual_rotation() {
        val src = MediaSource(
            id = "s", uri = "content://s", fingerprint = "fp", kind = SourceKind.ENCODED, access = Access.OK,
            width = 3840, height = 2160, containerOrientationDeg = 90, manualRotationDeg = 270,
        )
        val f = SourceFacts.of(src, null)
        assertEquals(0, f.rotationDeg) // 90 + 270 = 360
        assertEquals(3840 to 2160, f.visibleSize)
        val unknownOrientation = SourceFacts.of(src.copy(containerOrientationDeg = -1, manualRotationDeg = 90), null)
        assertEquals(2160 to 3840, unknownOrientation.visibleSize)
    }

    @Test
    fun the_tier_never_exceeds_the_source() {
        assertEquals(ResolutionTier.P2160, suggest(facts(3840, 2160)).format.tier)
        assertEquals(ResolutionTier.P1440, suggest(facts(2704, 1520)).format.tier) // 2.7K action-camera size
        assertEquals(ResolutionTier.P1080, suggest(facts(1920, 1072)).format.tier) // within 2 %
        assertEquals(ResolutionTier.P720, suggest(facts(1600, 900)).format.tier)
        assertEquals(ResolutionTier.P4320, suggest(facts(7680, 4320)).format.tier)
    }

    @Test
    fun a_source_below_720p_gets_720p_and_says_so() {
        val s = suggest(facts(640, 360))
        assertEquals(ResolutionTier.P720, s.format.tier)
        assertTrue(SuggestionNote.BelowSmallestTier(640, 360) in s.notes)
    }

    @Test
    fun near_standard_ratios_snap_and_others_become_custom() {
        assertEquals(AspectShape.ULTRA_21_9, suggest(facts(2048, 858)).format.shape) // 2.39 cinema → 21:9
        assertEquals(AspectShape.CLASSIC_4_3, suggest(facts(4032, 3024)).format.shape)
        assertEquals(AspectShape.SQUARE_1_1, suggest(facts(1080, 1080)).format.shape)
        assertEquals(AspectShape.SOCIAL_5_4, suggest(facts(1080, 1350)).format.shape)
        assertEquals(FrameOrientation.PORTRAIT, suggest(facts(1080, 1350)).format.orientation)

        val threeTwo = suggest(facts(6000, 4000))
        assertNull(threeTwo.format.shape)
        assertEquals(6000 to 4000, size(threeTwo.format))
        assertTrue(SuggestionNote.CustomAspect(6000, 4000) in threeTwo.notes)

        val huge = suggest(facts(12000, 8000))
        assertEquals(7680 to 5120, size(huge.format)) // scaled to an 8K long side, even
        val odd = suggest(facts(1001, 667))
        assertTrue(odd.format.width % 2 == 0 && odd.format.height % 2 == 0)
    }

    @Test
    fun an_unknown_size_keeps_the_blank_size_with_a_note() {
        val s = suggest(facts(0, 0))
        assertNull(s.visibleSize)
        assertEquals(1920 to 1080, size(s.format))
        assertTrue(SuggestionNote.SizeUnknown in s.notes)
    }

    @Test
    fun the_metadata_resolution_fills_a_record_without_stats() {
        val src = MediaSource(id = "s", uri = "u", fingerprint = "f", kind = SourceKind.ENCODED, access = Access.OK)
        val rec = MetadataBuilder.notVideo("s", SourceKind.ENCODED).copy(resolution = Field.known("1280x720"))
        assertEquals(1280 to 720, SourceFacts.of(src, rec).visibleSize)
        assertNull(SourceFacts.parseSize("1280"))
        assertNull(SourceFacts.parseSize("ax720"))
    }

    // ------------------------------------------------------------ rate rules

    @Test
    fun a_reliable_declared_rate_maps_to_the_rational_preset() {
        assertEquals(FrameRate(30000, 1001), suggest(facts(nominal = 29.97, measured = 29.97003)).format.rate)
        assertEquals(FrameRate(24000, 1001), suggest(facts(nominal = 23.976, measured = 23.976)).format.rate)
        assertEquals(FrameRate(60000, 1001), suggest(facts(nominal = 59.94, measured = 59.94)).format.rate)
        assertEquals(FrameRate(25), suggest(facts(nominal = 25.0, measured = 25.0)).format.rate)
        val thirty = suggest(facts(nominal = 30.0, measured = 29.98))
        assertEquals(FrameRate(30), thirty.format.rate)
        assertTrue(thirty.notes.none { it is SuggestionNote.VariableRate || it is SuggestionNote.RateMeasured })
        assertEquals(30.0, thirty.sourceRate!!, 0.0)
    }

    @Test
    fun a_measured_only_rate_snaps_to_the_nearest_preset_with_a_note() {
        val s = suggest(facts(nominal = null, measured = 30.002, kind = SourceKind.MCRAW))
        assertEquals(FrameRate(30), s.format.rate)
        assertTrue(s.notes.contains(SuggestionNote.RateMeasured(30.002, FrameRate(30))))
        assertEquals(FrameRate(24000, 1001), suggest(facts(nominal = null, measured = 23.9761)).format.rate)
    }

    @Test
    fun declared_and_measured_disagreeing_is_variable_frame_rate() {
        val s = suggest(facts(nominal = 30.0, measured = 24.3))
        assertEquals(FrameRate(30), s.format.rate) // the declared rate's preset
        assertEquals(SuggestionNote.VariableRate(30.0, 24.3, FrameRate(30)), s.notes.single { it is SuggestionNote.VariableRate })
    }

    @Test
    fun non_standard_high_and_unknown_rates() {
        val fifteen = suggest(facts(nominal = 15.0, measured = 15.0))
        assertEquals(FrameRate(24), fifteen.format.rate) // nearest WHOLE preset, not 23.976
        assertTrue(SuggestionNote.NonStandardRate(15.0, FrameRate(24)) in fifteen.notes)
        assertEquals(FrameRate(50), suggest(facts(nominal = 48.0, measured = 48.0)).format.rate)

        val fast = suggest(facts(nominal = 240.0, measured = 239.9))
        assertEquals(FrameRate(120), fast.format.rate)
        assertTrue(SuggestionNote.HighRate(240.0, FrameRate(120)) in fast.notes)
        assertEquals(FrameRate(120), suggest(facts(nominal = 120.0, measured = 120.0)).format.rate)

        val none = suggest(facts(nominal = null, measured = null))
        assertEquals(FrameRate(30), none.format.rate)
        assertTrue(SuggestionNote.RateUnknown in none.notes)
        assertNull(none.sourceRate)
    }

    // ------------------------------------------------------------ delivery rules

    @Test
    fun raw_and_log_sources_never_switch_hdr_on_by_themselves() {
        val raw = suggest(facts(kind = SourceKind.MCRAW, nominal = null))
        assertEquals(DeliveryProfile.SDR_709, raw.format.delivery)
        assertTrue(SuggestionNote.RawHdrOptional in raw.notes)
        val log = suggest(facts(log = true, transfer = "hlg")) // a log flag wins over any tag
        assertEquals(DeliveryProfile.SDR_709, log.format.delivery)
        assertTrue(SuggestionNote.LogHdrOptional in log.notes)
    }

    @Test
    fun hlg_and_pq_tagged_encodes_suggest_the_same_delivery() {
        val hlg = suggest(facts(transfer = "hlg"))
        assertEquals(DeliveryProfile.HLG, hlg.format.delivery)
        assertTrue(SuggestionNote.HdrTagged(DeliveryProfile.HLG) in hlg.notes)
        assertEquals(DeliveryProfile.PQ, suggest(facts(transfer = "st2084")).format.delivery)
        val sdr = suggest(facts(transfer = "sdr-video"))
        assertEquals(DeliveryProfile.SDR_709, sdr.format.delivery)
        assertTrue(sdr.notes.isEmpty())
    }

    @Test
    fun source_facts_read_only_known_metadata() {
        val src = MediaSource(
            id = "s", uri = "u", fingerprint = "f", kind = SourceKind.ENCODED, access = Access.OK,
            width = 1920, height = 1080,
        )
        val rec = MetadataBuilder.notVideo("s", SourceKind.ENCODED).copy(
            fpsNominal = Field.known(29.97),
            fpsMeasured = Field.estimated(29.97, "span"),
            transfer = Field.known("hlg"),
            logProfile = LogDiagnosis.INSUFFICIENT_DATA,
        )
        val f = SourceFacts.of(src, rec)
        assertEquals(29.97, f.fpsNominal!!, 0.0)
        assertEquals(29.97, f.fpsMeasured!!, 0.0)
        assertEquals("hlg", f.transfer)
        assertEquals(false, f.log)
        assertTrue(SourceFacts.of(src, rec.copy(logProfile = LogDiagnosis.LOG_DETECTED)).log)
        // no record: nothing invented
        val bare = SourceFacts.of(src, null)
        assertNull(bare.fpsNominal)
        assertNull(bare.fpsMeasured)
        assertNull(bare.transfer)
    }
}
