package com.ritim.ritimcraw.data.timeline

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 4.3 — the retimed audio render: exact length, a seamless ramp, a map-sensitive key. */
class RetimeAudioTest {

    private val rate = FrameRate(30)
    private val mix = 48_000

    /** A 440 Hz stereo sine at 48 kHz, [seconds] long. */
    private fun sine(seconds: Int): PcmBlockSource {
        val n = mix * seconds
        val pcm = FloatArray(n * 2)
        for (i in 0 until n) {
            val v = (0.5 * sin(2.0 * PI * 440.0 * i / mix)).toFloat()
            pcm[i * 2] = v
            pcm[i * 2 + 1] = v
        }
        return FloatPcmBlockSource(mix, 2, pcm)
    }

    private fun clipFor(map: ClipTimeMap): TimelineClip {
        val d = map.durationFrames
        val l = TimeMapMath.consumed(map, d)
        return TimelineClip(
            id = "a", trackId = "t2", sourceId = "s",
            sourceRange = FrameRange(30.0, 30.0 + l),
            timelineRange = FrameRange(0.0, d),
            timeMap = ClipTimeMapWire.encode(map),
        )
    }

    private fun render(map: ClipTimeMap): Pair<RetimeSpec, FloatArray> {
        val spec = RetimeAudio.spec(clipFor(map), "s", map, rate, mix, 2)
        val out = ArrayList<Float>()
        RetimeAudioRenderer(sine(8), spec).render({ buf, off, n -> for (i in 0 until n * 2) out.add(buf[off + i]) })
        return spec to out.toFloatArray()
    }

    @Test
    fun constantTwoXRendersExactlyNTotal() {
        // 60 project frames at 30 fps = 2 s on the timeline -> N_total = round(2 * 48000).
        val (spec, pcm) = render(ClipTimeMap.constant(60.0, 2.0))
        assertEquals(96_000L, spec.totalSamples)
        assertEquals(spec.totalSamples, pcm.size / 2L)
        // Real audio, not padding: the middle carries the sine's level.
        val mid = pcm.copyOfRange(40_000 * 2, 41_000 * 2)
        assertTrue(mid.maxOf { abs(it) } > 0.3f)
    }

    @Test
    fun rampBoundaryHasNoDiscontinuity() {
        val map = ClipTimeMap(
            listOf(
                SpeedSegment.Constant(30.0, 1.0),
                SpeedSegment.Ramp(30.0, 1.0, 2.0, RampCurve.LINEAR),
            ),
        )
        val (spec, pcm) = render(map)
        assertEquals(spec.totalSamples, pcm.size / 2L)
        val edge = spec.boundaries[1].toInt()
        // The natural step of a 0.5-amplitude 440 Hz sine is <= 0.029 per sample.
        var maxStep = 0f
        for (i in edge - 960 until edge + 960) maxStep = maxOf(maxStep, abs(pcm[(i + 1) * 2] - pcm[i * 2]))
        assertTrue("step $maxStep at the ramp boundary", maxStep < 0.08f)
    }

    @Test
    fun keyChangesWithTheMap() {
        val a = RetimeAudio.spec(clipFor(ClipTimeMap.constant(60.0, 2.0)), "s", ClipTimeMap.constant(60.0, 2.0), rate, mix, 2)
        val m = ClipTimeMap.constant(60.0, 2.0).copy(reverse = true)
        val b = RetimeAudio.spec(clipFor(m), "s", m, rate, mix, 2)
        assertNotEquals(a.key, b.key)
        assertNotEquals(a.key.stem, b.key.stem)
    }
}
