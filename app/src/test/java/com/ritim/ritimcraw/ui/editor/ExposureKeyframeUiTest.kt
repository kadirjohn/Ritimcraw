package com.ritim.ritimcraw.ui.editor

import com.ritim.ritimcraw.data.ExposureKeyframe
import com.ritim.ritimcraw.data.ExposureKeyframes
import com.ritim.ritimcraw.data.GradeK
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F-16: the exposure keyframe UI's pure logic — the add/delete/move/nudge edits (the
 * never-duplicate rule, the absorb rule, the id-gap rule), the transport bridge (frame index <->
 * source time, the fraction mapping, VFR honesty), and THE RENDER FOLD (gradeAtFrame: the
 * empty-lane identity, the term's addition, the hold-at-zero fast path, the no-timeline first-key
 * hold).
 */
class ExposureKeyframeUiTest {

    private val instant = ExposureKeyframe.Transition.Instant

    private fun lane(vararg keys: ExposureKeyframe) = ExposureKeyframes(keys.toList())

    // ---- the edits ----

    @Test
    fun add_at_a_free_time_plants_an_instant_key_with_a_unique_id() {
        val before = lane(ExposureKeyframe("kf-1", 1_000_000, 0.5f))
        val after = ExposureKeyframeUi.addAt(before, 2_000_000, -1f)
        assertEquals(2, after.lane.keys.size)
        val added = after.lane.keys.first { it.id != "kf-1" }
        assertEquals(2_000_000L, added.timeUs)
        assertEquals(-1f, added.ev, 0f)
        assertTrue(added.transition is ExposureKeyframe.Transition.Instant)
        // The existing key is untouched.
        assertEquals(0.5f, after.lane.keys.first { it.id == "kf-1" }.ev, 0f)
    }

    @Test
    fun add_at_an_occupied_time_edits_never_duplicates() {
        val before = lane(ExposureKeyframe("kf-1", 1_000_000, 0.5f))
        val after = ExposureKeyframeUi.addAt(before, 1_000_000, 1.5f)
        assertEquals(1, after.lane.keys.size) // no duplicate key planted
        assertEquals(1.5f, after.lane.keys.single().ev, 0f) // the existing key's value moved
        assertTrue(ExposureKeyframeUi.hasKeyAt(before, 1_000_000))
    }

    @Test
    fun delete_removes_only_the_key_at_the_time() {
        val before = lane(
            ExposureKeyframe("kf-1", 1_000_000, 0.5f),
            ExposureKeyframe("kf-2", 2_000_000, 1f),
        )
        val after = ExposureKeyframeUi.deleteAt(before, 1_000_000)
        assertEquals(listOf("kf-2"), after.lane.keys.map { it.id })
        // A lane without a key there is unchanged (the object identity).
        assertSame(before, ExposureKeyframeUi.deleteAt(before, 3_000_000).lane)
    }

    @Test
    fun move_reorders_and_keeps_the_value() {
        val before = lane(
            ExposureKeyframe("kf-1", 1_000_000, 0.5f),
            ExposureKeyframe("kf-2", 3_000_000, 1f),
        )
        val after = ExposureKeyframeUi.moveKey(before, 1_000_000, 4_000_000)
        assertEquals(listOf("kf-2" to 3_000_000L, "kf-1" to 4_000_000L), after.lane.keys.map { it.id to it.timeUs })
        assertEquals(0.5f, after.lane.keys.last().ev, 0f)
    }

    @Test
    fun move_onto_an_occupied_time_absorbs_never_stacks() {
        val before = lane(
            ExposureKeyframe("kf-1", 1_000_000, 0.5f),
            ExposureKeyframe("kf-2", 3_000_000, 1f),
        )
        val after = ExposureKeyframeUi.moveKey(before, 1_000_000, 3_000_000)
        assertEquals(1, after.lane.keys.size) // two diamonds never stack on one time
        assertEquals(3_000_000L, after.lane.keys.single().timeUs)
        assertEquals(0.5f, after.lane.keys.single().ev, 0f) // the MOVED key's value wins
    }

    @Test
    fun nudge_moves_the_current_key_by_the_slider_delta_not_the_absolute() {
        val before = lane(ExposureKeyframe("kf-1", 1_000_000, 0.5f))
        val after = ExposureKeyframeUi.nudgeCurrent(before, 1_000_000, sliderWas = 0.2f, sliderNow = 0.7f)
        assertEquals(0.5f + 0.5f, after.lane.keys.single().ev, 1e-6f)
        // A playhead without a key nudges nothing.
        assertSame(before, ExposureKeyframeUi.nudgeCurrent(before, 9_000_000, 0f, 1f).lane)
    }

    @Test
    fun new_id_fills_the_first_gap() {
        val before = lane(
            ExposureKeyframe("kf-1", 0, 0f),
            ExposureKeyframe("kf-3", 1_000_000, 0f),
        )
        assertEquals("kf-2", ExposureKeyframeUi.newId(before))
        // An empty lane starts at 1.
        assertEquals("kf-1", ExposureKeyframeUi.newId(ExposureKeyframes()))
    }

    // ---- the transport bridge ----

    private val pts = longArrayOf(0L, 40_000L, 80_000L, 200_000L) // VFR: 25, 25, 16.6 fps-ish

    @Test
    fun source_time_is_the_frames_own_pts_not_a_frame_index_product() {
        assertEquals(0L, ExposureKeyframeUi.sourceTimeUs(pts, 0))
        assertEquals(40_000L, ExposureKeyframeUi.sourceTimeUs(pts, 1))
        assertEquals(200_000L, ExposureKeyframeUi.sourceTimeUs(pts, 3))
        // Out-of-range clamps (the transport's own rule).
        assertEquals(200_000L, ExposureKeyframeUi.sourceTimeUs(pts, 99))
        assertNull(ExposureKeyframeUi.sourceTimeUs(LongArray(0), 0))
    }

    @Test
    fun fraction_maps_the_key_onto_the_seek_bars_own_scale() {
        val key = ExposureKeyframe("k", 100_000L, 0f)
        assertEquals(0.5f, ExposureKeyframeUi.fractionFor(key, 200_000L), 1e-6f)
        // A degenerate timeline pins to 0, never a divide-by-zero.
        assertEquals(0f, ExposureKeyframeUi.fractionFor(key, 0L), 0f)
    }

    @Test
    fun key_at_touch_finds_the_nearest_key_within_tolerance() {
        val lane = lane(
            ExposureKeyframe("a", 0L, 0f),
            ExposureKeyframe("b", 100_000L, 0f),
        )
        // 0.5 of a 200ms strip is 100ms — key b dead on.
        assertEquals("b", ExposureKeyframeUi.keyAtTouch(lane, 0.5f, 200_000L)?.id)
        // Just off key a.
        assertEquals("a", ExposureKeyframeUi.keyAtTouch(lane, 0.01f, 200_000L)?.id)
        // Between two keys, far from both: nothing grabbed.
        assertNull(ExposureKeyframeUi.keyAtTouch(lane, 0.26f, 200_000L))
    }

    // ---- THE RENDER FOLD ----

    @Test
    fun an_empty_lane_returns_the_grade_object_verbatim() {
        val grade = GradeK(exposureEv = 0.7f)
        val folded = ExposureKeyframeUi.gradeAtFrame(grade, ExposureKeyframes(), 3, pts)
        assertSame(grade, folded) // the identity: no parcel re-encode, bit-identical render
        assertTrue(ExposureKeyframeUi.laneIsNeutral(ExposureKeyframes()))
    }

    @Test
    fun the_lanes_term_adds_onto_the_base_slider_at_the_frames_own_time() {
        val lane = lane(
            ExposureKeyframe("a", 40_000L, 1f), // frame 1's time: term +1
            ExposureKeyframe("b", 200_000L, -0.5f), // frame 3's time: term -0.5
        )
        val grade = GradeK(exposureEv = 0.5f)
        // Frame 1: the instant key at its own time applies (last-wins at the time).
        assertEquals(1.5f, ExposureKeyframeUi.gradeAtFrame(grade, lane, 1, pts).exposureEv, 0f)
        // Frame 3: the last key's value.
        assertEquals(0f, ExposureKeyframeUi.gradeAtFrame(grade, lane, 3, pts).exposureEv, 0f)
        // Frame 0: BEFORE the first key — the first value holds (evAt's own rule).
        assertEquals(1.5f, ExposureKeyframeUi.gradeAtFrame(grade, lane, 0, pts).exposureEv, 0f)
        // Frame 2 (80ms): between the keys — the instant transition holds the PREVIOUS value.
        assertEquals(1.5f, ExposureKeyframeUi.gradeAtFrame(grade, lane, 2, pts).exposureEv, 0f)
    }

    @Test
    fun a_smooth_ramp_interpolates_between_the_keys() {
        val lane = lane(
            ExposureKeyframe("a", 40_000L, 0f),
            ExposureKeyframe("b", 80_000L, 2f, ExposureKeyframe.Transition.Smooth(40_000L)),
        )
        // Frame 2 (80ms) is the ramp's END: the value 2 arrived.
        val grade = GradeK(exposureEv = 0f)
        assertEquals(2f, ExposureKeyframeUi.gradeAtFrame(grade, lane, 2, pts).exposureEv, 1e-6f)
        // The ramp spans [40, 80]: frame 1.5 does not exist, but frame 1
        // (40ms, the start) holds 0.
        assertEquals(0f, ExposureKeyframeUi.gradeAtFrame(grade, lane, 1, pts).exposureEv, 0f)
    }

    @Test
    fun a_lane_term_of_zero_returns_the_grade_unchanged() {
        // A key AT the frame's time with ev 0: the hold is byte-identical.
        val lane = lane(ExposureKeyframe("a", 40_000L, 0f))
        val grade = GradeK(exposureEv = 0.5f)
        val folded = ExposureKeyframeUi.gradeAtFrame(grade, lane, 1, pts)
        assertEquals(0.5f, folded.exposureEv, 0f)
    }

    @Test
    fun a_missing_timeline_holds_the_first_key_at_time_zero() {
        val lane = lane(ExposureKeyframe("a", 50_000L, 1f))
        val grade = GradeK(exposureEv = 0.25f)
        // No pts: time 0, before the first key — the first value holds.
        assertEquals(1.25f, ExposureKeyframeUi.gradeAtFrame(grade, lane, 0, null).exposureEv, 0f)
        // An empty pts array is the same honest read.
        assertEquals(1.25f, ExposureKeyframeUi.gradeAtFrame(grade, lane, 0, LongArray(0)).exposureEv, 0f)
    }

    @Test
    fun the_total_composes_and_bounds_only_the_correction() {
        // AE-09 + AE-05: the bound limits the LANE's term, never the base.
        val lane = lane(ExposureKeyframe("a", 40_000L, 2f))
        val t = ExposureKeyframeUi.totalEv(1f, lane, 40_000L, maxAbsEv = 0.5f)
        assertEquals(1.5f, t, 0f)
        // Without a bound the composition is the plain sum.
        assertEquals(3f, ExposureKeyframeUi.totalEv(1f, lane, 40_000L), 0f)
    }

    @Test
    fun the_readout_uses_the_gain_sliders_own_format() {
        assertEquals("+0.3 EV", ExposureKeyframeUi.evReadout(0.3f))
    }

    @Test
    fun the_smooth_default_is_half_the_gap_to_the_previous_key() {
        val lane = lane(
            ExposureKeyframe("a", 0L, 0f),
            ExposureKeyframe("b", 1_000_000L, 1f),
        )
        assertEquals(500_000L, ExposureKeyframeUi.defaultSmoothRampUs(lane, lane.keys[1]))
        // A first key seeds one second.
        val first = ExposureKeyframes().add(ExposureKeyframe("solo", 0L, 0f))
        assertEquals(1_000_000L, ExposureKeyframeUi.defaultSmoothRampUs(first, first.keys.single()))
    }
}
