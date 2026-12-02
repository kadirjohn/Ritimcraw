package com.ritim.ritimcraw.data.timeline

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 4.1 (inventory §7.4 G8): ONE source-position formula. The streaming
 * mixer's fractional position and AudioPlan.sourceSampleAtMixOffset are the
 * same real number, differing only by the latter's rounding.
 */
class AudioPositionTest {

    private fun clip(srcStart: Double, srcEnd: Double, tlStart: Double, tlEnd: Double) = TimelineClip(
        id = "a", trackId = "t1", sourceId = "s",
        sourceRange = FrameRange(srcStart, srcEnd),
        timelineRange = FrameRange(tlStart, tlEnd),
    )

    @Test
    fun the_position_rounds_to_sourceSampleAtMixOffset_across_rates_and_grids() {
        // Includes fps that do not divide the rates, and trims that land between samples.
        val cases = listOf(
            Triple(44100, 48000, 30), Triple(44100, 48000, 24), Triple(44100, 48000, 25),
            Triple(48000, 44100, 60), Triple(96000, 48000, 24), Triple(22050, 48000, 50),
            Triple(32000, 48000, 24), Triple(44100, 96000, 120),
        )
        for ((src, mix, fps) in cases) {
            for (srcStart in listOf(0.0, 7.0, 31.0, 113.0)) {
                val c = clip(srcStart, srcStart + 240.0, 10.0, 250.0)
                val p = AudioPlan.placementOf(c, src, mix, fps)
                for (offset in listOf(0L, 1L, 2L, 3L, 41L, 1599L, 1600L, 9973L, 100_003L)) {
                    val pos = AudioPlan.sourcePositionAtMixOffset(p, offset)
                    val rounded = AudioPlan.sourceSampleAtMixOffset(c, p, offset, fps)
                    assertTrue(pos.frac >= 0.0 && pos.frac < 1.0)
                    assertTrue(
                        "src=$src mix=$mix fps=$fps start=$srcStart off=$offset pos=${pos.toDouble()} rounded=$rounded",
                        abs(pos.toDouble() - rounded) <= 0.5 + 1e-6,
                    )
                }
            }
        }
    }

    @Test
    fun equal_rates_are_the_identity_with_no_fraction() {
        val c = clip(5.5, 95.5, 0.0, 90.0)
        val p = AudioPlan.placementOf(c, 48000, 48000, 30)
        for (offset in listOf(0L, 1L, 1600L, 159_999L, 3_000_000_000L)) {
            val pos = AudioPlan.sourcePositionAtMixOffset(p, offset)
            assertEquals(p.sourceStartSample + offset, pos.index)
            assertEquals(0.0, pos.frac, 0.0)
            assertEquals(p.sourceStartSample + offset, AudioPlan.sourceSampleAtMixOffset(c, p, offset, 30))
        }
    }

    @Test
    fun exactSampleAt_is_the_unrounded_twin_of_sampleAt() {
        for (g in listOf(0.0, 1.0, 7.5, 120.25, 999.0)) for (rate in listOf(44100, 48000, 96000)) for (fps in listOf(24, 25, 30, 60)) {
            assertEquals(
                AudioPlan.sampleAt(g, rate, fps),
                kotlin.math.round(AudioPlan.exactSampleAt(g, rate, fps)).toLong(),
            )
        }
    }

    @Test
    fun exact_rational_offsets_survive_huge_indices() {
        // 44.1 -> 48 kHz: 147/160 per sample, exact in Long arithmetic far beyond 2^31.
        val p = AudioPlacement(44100, 48000, 1_000_000_000_000L, 2_000_000_000_000L, 0L, 3_000_000_000_000L)
        val offset = 2_000_000_000_000L // 160 * 12.5e9: a whole number of 160-sample cycles
        val pos = AudioPlan.sourcePositionAtMixOffset(p, offset)
        assertEquals(1_000_000_000_000L + 2_000_000_000_000L / 160 * 147, pos.index)
        assertEquals(0.0, pos.frac, 0.0)
        val one = AudioPlan.sourcePositionAtMixOffset(p, offset + 1)
        assertEquals(pos.index, one.index) // + 147/160 stays below the next sample
        assertEquals(147.0 / 160.0, one.frac, 1e-15)
    }

    @Test
    fun negative_residual_borrows_from_the_index() {
        val p = AudioPlacement(44100, 48000, 100L, 200L, 0L, 300L, sourceStartResidual = -0.25)
        val pos = AudioPlan.sourcePositionAtMixOffset(p, 0L)
        assertEquals(99L, pos.index)
        assertEquals(0.75, pos.frac, 1e-12)
    }

    @Test
    fun mixPlan_records_the_track_of_each_placed_clip() {
        val a = clip(0.0, 30.0, 0.0, 30.0).copy(id = "a1", trackId = "tA")
        val b = clip(0.0, 30.0, 0.0, 30.0).copy(id = "b1", trackId = "tB")
        val project = TimelineProject(
            output = TimelineOutput(fps = 30),
            tracks = listOf(
                TimelineTrack("tA", TrackKind.AUDIO, 0),
                TimelineTrack("tB", TrackKind.AUDIO, 1),
            ),
            clips = listOf(a, b),
        )
        val plan = AudioPlan.mixPlan(project, { ClipAudioState.UNITY }, { 48000 })
        assertEquals(listOf("tA", "tB"), plan.placed.sortedBy { it.clipId }.map { it.trackId })
    }
}
