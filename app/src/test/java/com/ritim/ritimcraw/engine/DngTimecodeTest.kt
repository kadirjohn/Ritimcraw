package com.ritim.ritimcraw.engine

import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.FrameRate
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 7.5: SMPTE BCD timecode, BWF TimeReference and the sync offset. */
class DngTimecodeTest {

    @Test
    fun bcd_timecode_decodes_with_drop_frame_flag() {
        // 10:56:34:12 non-drop: frames 0x12, seconds 0x34, minutes 0x56, hours 0x10.
        val tc = CinemaDngTimecode.decode(byteArrayOf(0x12, 0x34, 0x56, 0x10, 0, 0, 0, 0), "A001")!!
        assertEquals("10:56:34:12", tc.text)
        assertFalse(tc.dropFrame)
        assertEquals("A001", tc.reelName)
        assertEquals(10 * 3600 + 56 * 60 + 34 + 12 / 24.0, tc.toSeconds(24000.0 / 1001), 1e-9)

        // 00:01:00;02 drop-frame at 29.97: the first label after minute 1's two dropped ones = frame 1800.
        val df = CinemaDngTimecode.decode(byteArrayOf(0x42, 0x00, 0x01, 0x00, 0, 0, 0, 0))!!
        assertTrue(df.dropFrame)
        assertEquals("00:01:00;02", df.text)
        assertEquals(1800L, df.frameCount(30000.0 / 1001))

        // Not BCD (a units nibble of 0xA): no guessed label.
        assertNull(CinemaDngTimecode.decode(byteArrayOf(0x1A, 0, 0, 0, 0, 0, 0, 0)))
    }

    @Test
    fun bwf_offset_and_placement() {
        // 48 kHz BWF whose first sample is 10:00:01.000; the frames start at 10:00:00:00 (24 fps).
        val wav = wave(rate = 48_000, timeReference = 36_001L * 48_000)
        val bwf = BwfReader.read(wav)!!
        assertEquals(48_000, bwf.sampleRate)
        val tc = CinemaDngTimecode.decode(byteArrayOf(0x00, 0x00, 0x00, 0x10, 0, 0, 0, 0))
        val sync = DngWavSync.resolve(bwf, tc, 24.0)
        assertTrue(sync.fromBwf)
        assertEquals(1.0, sync.offsetSeconds, 1e-9)

        // Audio 1 s later: on a 24 fps grid the audio half starts 24 frames in, from its own sample 0.
        val p = sync.placement(FrameRange(100.0, 340.0), audioDurationUs = 60_000_000L, rate = FrameRate(24))!!
        assertEquals(FrameRange(124.0, 340.0), p.timelineRange)
        assertEquals(FrameRange(0.0, 216.0), p.sourceRange)

        // Midnight crossing: audio 23:59:58, video 00:00:01 → audio 3 s EARLIER, never -24 h.
        assertEquals(-3.0, DngWavSync.offsetSeconds(86_398.0, 1.0), 1e-9)
        // No bext: offset 0 and the verify-sync hint.
        val plain = BwfReader.read(wave(rate = 44_100, timeReference = null))!!
        assertNull(plain.timeReference)
        assertEquals(DngWavSync.UNVERIFIED, DngWavSync.resolve(plain, tc, 24.0))
    }

    private fun wave(rate: Int, timeReference: Long?): ByteArray {
        val body = ByteArrayOutputStream()
        fun le32(v: Long) = ByteArray(4) { ((v shr (8 * it)) and 0xFF).toByte() }
        fun chunk(id: String, data: ByteArray) {
            body.write(id.toByteArray(Charsets.US_ASCII)); body.write(le32(data.size.toLong())); body.write(data)
            if (data.size % 2 == 1) body.write(0)
        }
        val fmt = ByteArray(16).also {
            it[0] = 1; it[2] = 2
            le32(rate.toLong()).copyInto(it, 4)
        }
        chunk("fmt ", fmt)
        if (timeReference != null) {
            val bext = ByteArray(602)
            le32(timeReference and 0xFFFFFFFFL).copyInto(bext, 338)
            le32(timeReference ushr 32).copyInto(bext, 342)
            chunk("bext", bext)
        }
        chunk("data", ByteArray(64))
        val b = body.toByteArray()
        return "RIFF".toByteArray() + le32(b.size + 4L) + "WAVE".toByteArray() + b
    }
}
