package com.ritim.ritimcraw.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * B1 (12-parity, night 2026-11-28): the keyframe-first DRAG fast path's pure
 * half — [EncodedSource.keyframeIndexAtOrBefore] snaps a drag target to the
 * sync frame at-or-before it (the session's renderCached develops THAT frame,
 * so a drag step costs one keyframe decode instead of a whole GOP catch-up; the
 * drag-end settle renders the exact frame through the unchanged pipeline).
 */
class EncodedKeyframeDragTest {

    // Samples at 30 fps with a keyframe every 15 frames (0.5 s GOP): frames
    // 0, 15, 30, 45 are sync; a drag target of 16..29 must snap to 15.
    private fun source(): EncodedSource = EncodedSource(reader(), FakeDecoder(), FakeDeveloper(), gpuDeveloper = null)

    private fun reader() = object : EncodedTrackReader {
        var released = false
        override fun open(fd: Int): EncodedOpenOutcome = EncodedOpenOutcome.Opened(
            format = EncodedVideoFormat("video/avc", 4, 4, 0, EncodedColorSpec.legacy8bit()),
            index = EncodedSampleIndex(
                ptsUs = LongArray(60) { it * 33_333L },
                sync = BooleanArray(60) { it % 15 == 0 },
            ),
            sampleRate = 0, channels = 0,
        )
        override fun seekTo(ptsUs: Long) { check(!released) }
        override fun readSample(): EncodedSample? = null
        override fun release() { released = true }
    }

    private class FakeDecoder : EncodedFrameDecoder {
        override fun configure(format: EncodedVideoFormat): String? = null
        override fun flush() {}
        override fun queueSample(sample: EncodedSample) {}
        override fun queueEos() {}
        override fun dequeueFrame(timeoutUs: Long): YuvPlanes? = null
        override fun release() {}
    }

    private class FakeDeveloper : EncodedDeveloper {
        override fun develop(
            frame: YuvFrameK, color: EncodedColorSpec, orientationDeg: Int,
            grade: com.ritim.ritimcraw.data.GradeK, lutPath: String?, chainWire: FloatArray?,
        ): IntArray? = intArrayOf(4, 4, Int.MIN_VALUE)
        override fun code(): Int = 0
        override fun stage(): Int = 0
        override fun detail(): String? = null
    }

    @Test
    fun keyframeIndexAtOrBefore_snaps_to_the_sync_frame() {
        val source = source()
        source.open(7)
        assertEquals(0, source.keyframeIndexAtOrBefore(0))
        assertEquals(0, source.keyframeIndexAtOrBefore(14))
        assertEquals(15, source.keyframeIndexAtOrBefore(15))
        assertEquals(15, source.keyframeIndexAtOrBefore(29))
        assertEquals(30, source.keyframeIndexAtOrBefore(44))
        assertEquals(45, source.keyframeIndexAtOrBefore(59))
    }

    @Test
    fun keyframeIndexAtOrBefore_rejects_out_of_range() {
        val source = source()
        source.open(7)
        try {
            source.keyframeIndexAtOrBefore(60)
            fail("out of range must throw")
        } catch (e: IllegalArgumentException) {
            // the ptsUs contract's own message
        }
    }
}
