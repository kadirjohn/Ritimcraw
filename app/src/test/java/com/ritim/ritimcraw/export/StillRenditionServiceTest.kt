package com.ritim.ritimcraw.export

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 9.1 acceptance: both outputs of a still are made from the same working frame and stage arguments. */
class StillRenditionServiceTest {

    private class Call(val working: ShortArray, val chain: FloatArray?, val displayEncode: Boolean, val frame: Int)

    private class FakeStage : ProjectStageSession {
        val sdrCalls = ArrayList<Call>()
        val hdrCalls = ArrayList<Pair<Call, HdrDelivery>>()

        override fun projectToDisplay(working: ShortArray, width: Int, height: Int, chainWire: FloatArray?): ByteArray? =
            error("the still must use the film-aware door")

        override fun projectToDisplay(
            working: ShortArray, width: Int, height: Int, chainWire: FloatArray?,
            film: FilmStageArgs?, displayEncode: Boolean, frameIndex: Int,
        ): ByteArray? {
            sdrCalls += Call(working, chainWire, displayEncode, frameIndex)
            return ByteArray(width * height * 3) { 7 }
        }

        override fun projectToHdr(
            working: ShortArray, width: Int, height: Int, chainWire: FloatArray?,
            film: FilmStageArgs?, displayEncode: Boolean, frameIndex: Int, delivery: HdrDelivery,
        ): ShortArray? {
            hdrCalls += Call(working, chainWire, displayEncode, frameIndex) to delivery
            return ShortArray(width * height * 3) { 9 }
        }

        override fun displayToWorking(rgb: ByteArray): ShortArray? = null
    }

    @Test
    fun sdrAndHdrReceiveTheSameWorkingFrame() {
        val stage = FakeStage()
        val chain = floatArrayOf(1f, 2f, 3f)
        val working = ShortArray(4 * 2 * 3) { (it * 1000).toShort() }
        var closed = false
        val source = StillWorkingSource { s ->
            assertSame(stage, s)
            StillWorkingFrame(working, 4, 2, chain, null, true, 12, orientationDeg = 90, onClose = { closed = true })
        }
        val r = StillRenditionService(stage, java.util.concurrent.Executors.newSingleThreadExecutor())
            .render(source, HdrDelivery.PQ)

        assertEquals(1, stage.sdrCalls.size)
        assertEquals(1, stage.hdrCalls.size)
        val sdr = stage.sdrCalls[0]
        val (hdr, delivery) = stage.hdrCalls[0]
        assertSame(sdr.working, hdr.working)
        assertArrayEquals(working, hdr.working)
        assertSame(chain, sdr.chain)
        assertSame(chain, hdr.chain)
        assertTrue(sdr.displayEncode && hdr.displayEncode)
        assertEquals(12, sdr.frame)
        assertEquals(12, hdr.frame)
        assertEquals(HdrDelivery.PQ, delivery)
        assertNotNull(r.sdr)
        assertNotNull(r.hdr)
        assertEquals(90, r.orientationDeg)
        assertTrue("the frame (and its film tables) is released", closed)
    }
}
