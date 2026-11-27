package com.ritim.ritimcraw.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The encoded leg's Y-plane downscaler (audit item 3-1): the MP4
 * analysis feeder's pure math. The 8-bit path must be the exact area
 * average of f×f blocks; the 10-bit path must shift the MSB-aligned word
 * first; degenerate planes must be refused (null), never a made-up frame.
 */
class ImageStabYuvLumaTest {

    @Test
    fun `8-bit area average of a flat plane is the flat value`() {
        // 1280x720 -> 640 target: f = 2, output 640x360, every block 128.
        val w = 1280
        val h = 720
        val y = ByteArray(w * h) { 128.toByte() }
        val out = ImageStabYuvLuma.yPlaneToLuma(y, w, h, rowStride = w, pixelStride = 1, bitDepth = 8)
        assertNotNull(out)
        val (luma, ow, oh) = out!!
        assertEquals(640, ow)
        assertEquals(360, oh)
        assertEquals(w * h / 4, luma.size)
        assertTrue(luma.all { it == 128.toByte() })
    }

    @Test
    fun `8-bit area average of a gradient matches the closed form`() {
        // y(x, row) = x: every f×f block's mean is the block's center
        // coordinate sum: for f=2, mean(x..x+1, same per row) = x + 0.5
        // rounded -> the block's FIRST x (0.5 rounds up in the +0.5f bias).
        val w = 64
        val h = 64
        val y = ByteArray(w * h) { i -> (i % w).toByte() }  // 0..63, fits a Byte
        val out = ImageStabYuvLuma.yPlaneToLuma(y, w, h, w, 1, 8, targetLongSide = 32)
        assertNotNull(out)
        val (luma, ow, oh) = out!!
        assertEquals(32, ow)
        assertEquals(32, oh)
        // Block (ox, oy) covers x in [2ox, 2ox+1]: values 2ox and 2ox+1,
        // mean 2ox + 0.5, the +0.5 rounding bias lands on 2ox + 1.
        for (ox in 0 until ow) {
            assertEquals((2 * ox + 1).toByte(), luma[ox])
        }
        // Rows are identical (the value does not depend on y).
        for (oy in 1 until oh) {
            for (ox in 0 until ow) {
                assertEquals(luma[ox], luma[oy * ow + ox])
            }
        }
    }

    @Test
    fun `row stride is honored (a padded plane reads only its samples)`() {
        // 64x64 samples in a 100-byte row stride: row y starts at y*100.
        val w = 64
        val h = 64
        val stride = 100
        val y = ByteArray(stride * h)
        for (row in 0 until h) {
            for (x in 0 until w) {
                y[row * stride + x] = (row % 2 * 255).toByte()  // horizontal stripes
            }
        }
        val out = ImageStabYuvLuma.yPlaneToLuma(y, w, h, stride, 1, 8, targetLongSide = 32)
        assertNotNull(out)
        val (luma, ow, oh) = out!!
        // f = 2: each output row averages two input rows -> alternating
        // 128 lines... rows pair (0,1) = 0..255 -> 128; row pair 1 = 0/255
        // mean 128 everywhere except first+last pairs are pure.
        assertEquals(32, oh)
        assertEquals(luma[0], 128.toByte())
    }

    @Test
    fun `10-bit P010 words land in 8 bits`() {
        // A 10-bit value v is stored MSB-aligned in 16 bits: word = v << 6.
        // The downscaler must read the word and bring it to 8 bits:
        // 512 (10-bit mid) -> 128 (8-bit mid).
        val w = 64
        val h = 64
        val y = ByteArray(w * 2 * h)
        val v = 512  // mid-gray in 10 bits; raw word 32768
        for (i in 0 until w * h) {
            val word = v shl 6
            y[i * 2] = (word and 0xFF).toByte()
            y[i * 2 + 1] = ((word shr 8) and 0xFF).toByte()
        }
        val out = ImageStabYuvLuma.yPlaneToLuma(y, w, h, w * 2, 2, 10, targetLongSide = 32)
        assertNotNull(out)
        val (luma, _, _) = out!!
        // The 10-bit 512 maps to the 8-bit 512/4 = 128.
        assertTrue(luma.all { it == 128.toByte() })
    }

    @Test
    fun `degenerate planes are refused`() {
        // Too small (below the analyzer's 16x16 minimum).
        assertNull(
            ImageStabYuvLuma.yPlaneToLuma(ByteArray(8 * 8), 8, 8, 8, 1, 8)
        )
        // A stride that cannot address the last sample.
        assertNull(
            ImageStabYuvLuma.yPlaneToLuma(ByteArray(100), 64, 64, 10, 1, 8)
        )
        // A buffer too short for the declared plane.
        assertNull(
            ImageStabYuvLuma.yPlaneToLuma(ByteArray(10), 64, 64, 64, 1, 8)
        )
    }

    @Test
    fun `the long side lands near the target`() {
        // 3840x2160 -> 640: f = ceil(3840/640) = 6, output 640x360.
        val w = 3840
        val h = 2160
        val y = ByteArray(w * h)
        val out = ImageStabYuvLuma.yPlaneToLuma(y, w, h, w, 1, 8)
        assertNotNull(out)
        assertEquals(640, out!!.second)
        assertEquals(360, out.third)
    }
}
