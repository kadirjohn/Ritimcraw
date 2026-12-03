package com.ritim.ritimcraw.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 4.4: a descending walk over a fake forward decoder serves every frame in order, single- and multi-pass. */
class DescendingFrameAccessTest {

    /** Fake forward decoder: GOPs of [gop] frames, a "frame" is its index; counts decoded frames. */
    private class FakeDecoder(val index: SyncIndex) : DescendingFrameAccess.ForwardDecoder<IntArray> {
        var decoded = 0
        override fun decode(keepFrom: Int, target: Int, sink: (Int, IntArray) -> Unit) {
            for (i in index.keyframeAtOrBefore(target)..target) {
                decoded++
                if (i >= keepFrom) sink(i, intArrayOf(i))
            }
        }
    }

    private fun walk(frames: Int, gop: Int, budgetFrames: Int): Triple<List<Int>, Int, FakeDecoder> {
        val index = SyncIndex(BooleanArray(frames) { it % gop == 0 })
        val released = ArrayList<Int>()
        val access = DescendingFrameAccess<IntArray>(index, budgetFrames * 100L) { released.add(it[0]) }
        val dec = FakeDecoder(index)
        val served = (frames - 1 downTo 0).map { t ->
            // A slow reverse repeats each frame once: the repeat is served from the ring.
            access.frame(t, 100L, dec)[0].also { assertEquals(t, access.frame(t, 100L, dec)[0]) }
        }
        access.clear()
        assertEquals((0 until frames).toSet(), released.toSet())
        return Triple(served, access.passes, dec)
    }

    @Test
    fun single_and_multi_pass_serve_descending_order() {
        // Single pass: a 10-frame GOP fits a 16-frame budget -> one pass per GOP.
        val (single, singlePasses, singleDec) = walk(frames = 30, gop = 10, budgetFrames = 16)
        assertEquals((29 downTo 0).toList(), single)
        assertEquals(3, singlePasses)
        assertEquals(30, singleDec.decoded)

        // Multi pass: windows of 4 over the same GOPs -> ceil(10/4) = 3 passes per GOP, O(gop²/W) decodes.
        val (multi, multiPasses, multiDec) = walk(frames = 30, gop = 10, budgetFrames = 4)
        assertEquals((29 downTo 0).toList(), multi)
        assertEquals(9, multiPasses)
        assertEquals(3 * ReverseStrategy.decodedPerGop(10, 4), multiDec.decoded.toLong())
        assertTrue(!ReverseStrategy.choose(10, 100L, 400L).singlePass)
    }
}
