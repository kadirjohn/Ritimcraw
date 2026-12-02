package com.ritim.ritimcraw.ui.projects

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.metadata.AudioSummary
import com.ritim.ritimcraw.data.metadata.Field
import com.ritim.ritimcraw.data.metadata.MetadataBuilder
import com.ritim.ritimcraw.data.project2.AspectChoice
import com.ritim.ritimcraw.data.project2.AspectShape
import com.ritim.ritimcraw.data.project2.DeliveryProfile
import com.ritim.ritimcraw.data.project2.FrameOrientation
import com.ritim.ritimcraw.data.project2.ProjectFormats
import com.ritim.ritimcraw.data.project2.ProjectSuggestion
import com.ritim.ritimcraw.data.project2.ResolutionTier
import com.ritim.ritimcraw.data.project2.SourceFacts
import com.ritim.ritimcraw.data.project2.Suggestion
import com.ritim.ritimcraw.data.timeline.FrameRate
import com.ritim.ritimcraw.data.timeline.TimelineOutputFields
import com.ritim.ritimcraw.data.timeline.TimelineWire
import com.ritim.ritimcraw.data.timeline.TrackKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 2.4 · the create sheet's pure form: edits, validation, dirtiness, the creation plan (docs/CREATE_PROJECT.md §4, §6). */
class CreateProjectFormTest {

    private val proposed = "Untitled project 2"
    private val r = CreateProjectRules

    private fun video(id: String = "v1", frames: Int = 300, access: Access = Access.OK) = MediaSource(
        id = id, uri = "content://$id", fingerprint = "fp-$id", kind = SourceKind.ENCODED, access = access,
        width = 1920, height = 1080, frameCount = frames, containerOrientationDeg = 90,
    )

    private fun suggestionOf(s: MediaSource): Suggestion = ProjectSuggestion.suggest(
        SourceFacts(s.kind, s.width, s.height, 90, 29.97, 29.97, null, false),
    )

    private fun ids(): () -> String {
        var n = 0
        return { "n${n++}" }
    }

    // ------------------------------------------------------------ state

    @Test
    fun a_fresh_form_is_the_blank_project_and_not_dirty() {
        val f = r.initial(proposed)
        assertEquals(proposed, f.name)
        assertEquals(CreateMode.BLANK, f.mode)
        assertEquals(ProjectFormats.BLANK, f.format)
        assertEquals(3_000_000L, f.stillDurationUs)
        assertEquals(0x000000, f.backgroundRgb)
        assertFalse(r.isDirty(f, r.initial(proposed)))
        assertTrue(r.isDirty(r.withName(f, "Trip"), r.initial(proposed)))
        assertTrue(r.isDirty(r.withRate(f, FrameRate(60)), r.initial(proposed)))
        assertTrue(r.canCreate(f))
    }

    @Test
    fun field_errors() {
        val f = r.initial(proposed)
        assertEquals(setOf(CreateFieldError.NAME_BLANK), r.errors(r.withName(f, "   ")))
        assertEquals(setOf(CreateFieldError.NAME_TOO_LONG), r.errors(r.withName(f, "x".repeat(101))))
        assertEquals(setOf(CreateFieldError.SOURCE_MISSING), r.errors(f.copy(mode = CreateMode.FROM_VIDEO)))
        val custom = r.withAspect(f, null)
        assertEquals(setOf(CreateFieldError.WIDTH_INVALID), r.errors(r.withCustomWidthText(custom, "1921")))
        assertEquals(setOf(CreateFieldError.HEIGHT_INVALID), r.errors(r.withCustomHeightText(custom, "64")))
        assertEquals(setOf(CreateFieldError.WIDTH_INVALID), r.errors(r.withCustomWidthText(custom, "")))
        assertEquals(setOf(CreateFieldError.BACKGROUND_INVALID), r.errors(r.withBackgroundText(f, "#12")))
        assertTrue(r.errors(r.withBackgroundText(f, "#123456")).isEmpty())
        // a typed-but-invalid custom side never reaches the format
        assertEquals(1920, r.withCustomWidthText(custom, "1921").format.width)
        assertEquals(2000, r.withCustomWidthText(custom, "2000").format.width)
        assertEquals(r.sideOf("8192"), 8192)
        assertNull(r.sideOf("8194"))
        assertNull(r.sideOf("abc"))
    }

    // ------------------------------------------------------------ edits

    @Test
    fun aspect_orientation_and_tier_edits() {
        var f = r.initial(proposed)
        f = r.withAspect(f, AspectChoice(AspectShape.WIDE_16_9, FrameOrientation.PORTRAIT))
        assertEquals(1080 to 1920, f.format.width to f.format.height)
        f = r.withTier(f, ResolutionTier.P2160)
        assertEquals(2160 to 3840, f.format.width to f.format.height)
        f = r.withOrientation(f, FrameOrientation.LANDSCAPE)
        assertEquals(3840 to 2160, f.format.width to f.format.height)
        // a square ignores orientation
        val sq = r.withAspect(f, AspectChoice(AspectShape.SQUARE_1_1, FrameOrientation.PORTRAIT))
        assertEquals(FrameOrientation.LANDSCAPE, sq.format.orientation)
        assertEquals(sq, r.withOrientation(sq, FrameOrientation.PORTRAIT))
        // Custom starts at the current size; flipping swaps it
        val custom = r.withAspect(f, null)
        assertNull(custom.format.shape)
        assertEquals("3840" to "2160", custom.customWidthText to custom.customHeightText)
        val flipped = r.withOrientation(custom, FrameOrientation.PORTRAIT)
        assertEquals(2160 to 3840, flipped.format.width to flipped.format.height)
        assertEquals("2160" to "3840", flipped.customWidthText to flipped.customHeightText)
        assertEquals(FrameOrientation.PORTRAIT, r.orientationOf(flipped))
        // back to a preset keeps the tier
        val back = r.withAspect(flipped, AspectChoice(AspectShape.CLASSIC_4_3, FrameOrientation.LANDSCAPE))
        assertEquals(2880 to 2160, back.format.width to back.format.height)
    }

    @Test
    fun a_flipped_aspect_outside_the_six_joins_the_chips_selected() {
        var f = r.withAspect(r.initial(proposed), AspectChoice(AspectShape.SOCIAL_5_4, FrameOrientation.PORTRAIT))
        assertEquals(ProjectFormats.ASPECT_CHOICES, r.aspectChoices(f))
        f = r.withOrientation(f, FrameOrientation.LANDSCAPE) // 4:5 → 5:4
        val chips = r.aspectChoices(f)
        assertEquals(7, chips.size)
        assertEquals("5:4", chips.last().label)
        assertEquals(chips.last(), r.aspectOf(f))
    }

    @Test
    fun rate_choices_delivery_still_and_background() {
        var f = r.initial(proposed)
        assertEquals(ProjectFormats.FPS_PRESETS, r.rateChoices(f))
        assertNull(r.fractionalGrid(f))
        f = r.withRate(f, FrameRate.NTSC_59_94)
        assertEquals(60, r.fractionalGrid(f))
        val odd = f.copy(format = f.format.copy(rate = FrameRate(48)))
        assertEquals(10, r.rateChoices(odd).size)
        f = r.withDelivery(f, DeliveryProfile.PQ)
        assertEquals(DeliveryProfile.PQ, f.format.delivery)
        f = r.withStillSeconds(f, 5)
        assertEquals(5_000_000L, f.stillDurationUs)
        f = r.withBackground(f, 0xFFFFFF)
        assertEquals("#FFFFFF", f.backgroundText)
        assertFalse(f.backgroundCustom)
        f = r.withCustomBackground(f)
        assertTrue(f.backgroundCustom)
        f = r.withBackgroundText(f, "#ff0000")
        assertEquals(0xFF0000, f.backgroundRgb)
        f = r.withBackgroundText(f, "#ff00") // invalid: the last valid colour stays
        assertEquals(0xFF0000, f.backgroundRgb)
    }

    @Test
    fun picking_a_video_takes_its_whole_suggestion_and_blank_undoes_an_untouched_one() {
        val v = video()
        val s = suggestionOf(v)
        val base = r.withStillSeconds(r.withName(r.initial(proposed), "Trip"), 2)
        val picked = r.withSource(base, v.id, s)
        assertEquals(CreateMode.FROM_VIDEO, picked.mode)
        assertEquals("v1", picked.sourceId)
        assertEquals(1080 to 1920, picked.format.width to picked.format.height) // rotated phone clip
        assertEquals(FrameRate(30000, 1001), picked.format.rate)
        assertEquals("Trip", picked.name) // name / still / background are not the suggestion's
        assertEquals(2_000_000L, picked.stillDurationUs)

        val suggestionFor: (String) -> Suggestion? = { if (it == "v1") s else null }
        val blank = r.withMode(picked, CreateMode.BLANK, suggestionFor)
        assertNull(blank.sourceId)
        assertEquals(ProjectFormats.BLANK, blank.format) // untouched suggestion → blank defaults

        val edited = r.withRate(picked, FrameRate(25))
        val keep = r.withMode(edited, CreateMode.BLANK, suggestionFor)
        assertEquals(FrameRate(25), keep.format.rate) // the user's edit is kept
        assertEquals(1080 to 1920, keep.format.width to keep.format.height)

        val toVideo = r.withMode(r.initial(proposed), CreateMode.FROM_VIDEO, suggestionFor)
        assertEquals(CreateMode.FROM_VIDEO, toVideo.mode)
        assertEquals(setOf(CreateFieldError.SOURCE_MISSING), r.errors(toVideo))
    }

    // ------------------------------------------------------------ plan

    @Test
    fun a_blank_plan_writes_the_output_settings_and_no_clip() {
        val f = r.withBackground(r.withRate(r.initial(proposed), FrameRate.NTSC_23_976), 0x333333)
        val plan = r.plan(f, proposed, null, { false }, ids()) as CreatePlan.Ready
        val p = plan.request.project
        assertTrue(plan.request.autoNumber)
        assertEquals(proposed, plan.request.name)
        // WP 3.1: a created project carries the default 3 audio tracks (docs/TRACKS.md §3).
        assertEquals(listOf(TrackKind.VIDEO, TrackKind.AUDIO, TrackKind.AUDIO, TrackKind.AUDIO), p.tracks.map { it.kind })
        assertTrue(p.clips.isEmpty())
        assertEquals(1920 to 1080, p.output.width to p.output.height)
        assertEquals(24, p.output.fps)
        assertEquals(FrameRate(24000, 1001), p.output.rate)
        assertEquals(0x333333, TimelineOutputFields.backgroundRgb(p.output))
        assertEquals(3_000_000L, TimelineOutputFields.stillDurationUs(p.output))
        // and the file reads it back exactly
        assertEquals(p, TimelineWire.decodeSection(TimelineWire.encodeSection(p)).project)
    }

    @Test
    fun a_typed_name_is_kept_verbatim_and_an_invalid_form_does_not_plan() {
        val named = r.plan(r.withName(r.initial(proposed), "  Trip  "), proposed, null, { false }, ids()) as CreatePlan.Ready
        assertEquals("Trip", named.request.name)
        assertFalse(named.request.autoNumber)
        val bad = r.plan(r.withName(r.initial(proposed), ""), proposed, null, { false }, ids())
        assertEquals(CreatePlan.Invalid(setOf(CreateFieldError.NAME_BLANK)), bad)
    }

    @Test
    fun from_video_places_the_clip_with_its_linked_audio_in_the_same_project() {
        val v = video(frames = 300)
        val f = r.withSource(r.initial(proposed), v.id, suggestionOf(v))
        val plan = r.plan(f, proposed, v, { true }, ids()) as CreatePlan.Ready
        val p = plan.request.project
        val vid = p.clips.single { it.trackId == "v" }
        val aud = p.clips.single { it.trackId == "a" }
        assertEquals("v1", vid.sourceId)
        assertEquals(0.0, vid.timelineRange.start, 0.0)
        assertEquals(300.0, vid.timelineRange.end, 0.0)
        assertEquals(aud.id, vid.linkedAudioId)
        assertEquals(vid.timelineRange, aud.timelineRange)
        assertEquals(1080 to 1920, p.output.width to p.output.height)
        assertEquals(FrameRate(30000, 1001), p.output.rate)

        val noAudio = (r.plan(f, proposed, v, { false }, ids()) as CreatePlan.Ready).request.project
        assertEquals(1, noAudio.clips.size)
        assertNull(noAudio.clips.single().linkedAudioId)
    }

    @Test
    fun a_vanished_or_offline_video_cannot_be_planned() {
        val v = video()
        val f = r.withSource(r.initial(proposed), v.id, suggestionOf(v))
        assertEquals(CreatePlan.SourceUnavailable, r.plan(f, proposed, null, { false }, ids()))
        assertEquals(CreatePlan.SourceUnavailable, r.plan(f, proposed, video(access = Access.GONE), { false }, ids()))
        assertEquals(CreatePlan.SourceUnavailable, r.plan(f, proposed, video(id = "other"), { false }, ids()))
    }

    @Test
    fun the_audio_pair_gate_is_the_timelines_known_only_rule() {
        val base = MetadataBuilder.notVideo("v1", SourceKind.ENCODED)
        assertFalse(r.hasAudioPair(null))
        assertFalse(r.hasAudioPair(base))
        assertTrue(r.hasAudioPair(base.copy(audio = Field.known(AudioSummary(true, "audio/mp4a-latm", 2, 48_000)))))
        assertFalse(r.hasAudioPair(base.copy(audio = Field.known(AudioSummary(true, "audio/mp4a-latm", 2, 0)))))
        assertFalse(r.hasAudioPair(base.copy(audio = Field.known(AudioSummary(false, "", 0, 0)))))
    }

    // ------------------------------------------------------------ saved state

    @Test
    fun the_form_survives_its_saved_string() {
        val v = video()
        var f = r.withSource(r.initial("Line\nbreak \\ name"), v.id, suggestionOf(v))
        f = r.withAspect(f, null)
        f = r.withCustomWidthText(f, "12a")
        f = r.withBackgroundText(r.withCustomBackground(f), "#00ff0")
        f = r.withDelivery(r.withStillSeconds(f, 10), DeliveryProfile.HLG)
        assertEquals(f, CreateProjectFormCodec.decode(CreateProjectFormCodec.encode(f)))
        val blank = r.initial(proposed)
        assertEquals(blank, CreateProjectFormCodec.decode(CreateProjectFormCodec.encode(blank)))
    }

    @Test
    fun a_garbage_saved_string_falls_back_to_defaults() {
        val d = CreateProjectFormCodec.decode("mode=WHAT\nrateNum=0\nshape=NOPE\nstill=x\nnoise")
        assertEquals(CreateMode.BLANK, d.mode)
        assertEquals(FrameRate(30), d.format.rate)
        assertNull(d.format.shape) // an unknown shape name reads as Custom at the default size
        assertEquals(1920 to 1080, d.format.width to d.format.height)
        assertEquals(3_000_000L, d.stillDurationUs)
        assertEquals(CreateProjectForm(), CreateProjectFormCodec.decode(""))
    }
}
