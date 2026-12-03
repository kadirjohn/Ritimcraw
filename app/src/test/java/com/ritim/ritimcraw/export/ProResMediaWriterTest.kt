package com.ritim.ritimcraw.export

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/** WP 8.2: the ProRes adapter keeps the exporter's frame/audio order through its double buffer (fake JNI). */
class ProResMediaWriterTest {

    /** Records every native call in order; convert* runs on the caller, the rest on the worker. */
    private class FakeNative : ProResNative {
        val calls: MutableList<String> = Collections.synchronizedList(ArrayList())
        var wire: IntArray? = null
        override fun available() = true
        override fun open(path: String, wire: IntArray): Long { this.wire = wire; calls += "open"; return 7L }
        override fun convertRgb8(handle: Long, slot: Int, rgb: ByteArray, w: Int, h: Int): Boolean { calls += "rgb8@$slot"; return true }
        override fun convertRgb16(handle: Long, slot: Int, rgb: ShortArray, w: Int, h: Int): Boolean { calls += "rgb16@$slot"; return true }
        override fun convertI420(handle: Long, slot: Int, i420: ByteArray, w: Int, h: Int): Boolean { calls += "i420@$slot"; return true }
        override fun convertYuv10(handle: Long, slot: Int, yuv: ShortArray, w: Int, h: Int): Boolean { calls += "yuv10@$slot"; return true }
        override fun encodeSlot(handle: Long, slot: Int, ptsFrames: Long): Boolean {
            Thread.sleep(2) // a slow encode: the next convert must still never overtake the order below
            calls += "encode@$slot pts=$ptsFrames"; return true
        }
        override fun writeAudio(handle: Long, pcm: ShortArray, frames: Int, ptsSamples: Long): Boolean {
            calls += "audio frames=$frames pts=$ptsSamples first=${pcm[0]}"; return true
        }
        override fun finish(handle: Long): Boolean { calls += "finish"; return true }
        override fun release(handle: Long) { calls += "release" }
        override fun lastError(): String? = null
    }

    @Test
    fun framesAndAudioReachTheMuxerInCallOrderThroughAlternatingSlots() {
        val fake = FakeNative()
        val w = ProResMediaWriter(fake)
        val plan = ExportPlanner.resolve(
            ExportSettings(codec = ExportCodec.PRORES), ExportInput(1920, 1080, 25.0), emptyList(),
        )
        w.expectVideoConfig()
        w.configureVideo(plan)
        w.start("/tmp/x.mov.partial", 1920, 1080, 0, 48_000, 2)
        assertTrue(w.takesRgbFrames())

        val pcm = ShortArray(1024 * 2) { 5 }
        assertTrue(w.writeVideoFrameRgb(0L, ByteArray(3), 1920, 1080))
        w.writeAudioBlock(0L, pcm)
        pcm[0] = 9 // the caller reuses its block buffer: the queued block must be the copy
        assertTrue(w.writeVideoFrameRgb16(40_000L, ShortArray(3), 1920, 1080))
        w.writeVideoFrame(80_000L, ByteArray(3)) // a gap frame, already I420
        w.writeAudioBlock(21_333L, pcm)
        w.writeVideoFrame10(120_000L, ShortArray(3))
        assertTrue(w.finish())
        w.release()

        // The worker's calls (encode / audio / finish) in exactly the order the exporter made them.
        val worker = fake.calls.filter { it.startsWith("encode") || it.startsWith("audio") || it == "finish" }
        assertEquals(
            listOf(
                "encode@0 pts=0",
                "audio frames=1024 pts=0 first=5",
                "encode@1 pts=1",
                "encode@0 pts=2",
                "audio frames=1024 pts=1024 first=9",
                "encode@1 pts=3",
                "finish",
            ),
            worker,
        )
        // Each frame converts into the slot the previous frame is NOT encoding from.
        assertEquals(
            listOf("rgb8@0", "rgb16@1", "i420@0", "yuv10@1"),
            fake.calls.filter { it.contains("@") && !it.startsWith("encode") },
        )
        // A convert of frame N never comes after the encode of frame N (frame N is encoded from its own slot).
        val order = fake.calls
        assertTrue(order.indexOf("i420@0") < order.indexOf("encode@0 pts=2"))
        assertEquals("open", order.first())
        assertEquals("release", order.last())
        // The default plan: 422 HQ, BT.709 tags, 25/1, PCM 24-bit stereo.
        val wire = fake.wire!!
        assertArrayEquals(intArrayOf(1920, 1080, 25, 1, ProResProfile.HQ.id, 1, 1, 1, 0), wire.copyOfRange(0, 9))
        assertArrayEquals(intArrayOf(48_000, 2, 24), wire.copyOfRange(11, 14))
    }
}
