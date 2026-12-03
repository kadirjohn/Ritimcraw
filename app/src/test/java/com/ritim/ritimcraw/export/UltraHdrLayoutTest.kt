package com.ritim.ritimcraw.export

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** WP 9.2 acceptance: the JPEG/R input geometry (P010 row stride, even-dimension rule). */
class UltraHdrLayoutTest {

    @Test
    fun sizesAndStrides() {
        assertEquals(UltraHdrLayout.Size(4030, 3022), UltraHdrLayout.evenSize(4031, 3023))
        assertEquals(UltraHdrLayout.Size(4032, 3024), UltraHdrLayout.evenSize(4032, 3024))
        assertArrayEquals(intArrayOf(8064, 8064), UltraHdrLayout.p010Strides(4032))
        assertEquals(4032 * 3024 * 3, UltraHdrLayout.p010Size(4032, 3024))
        assertArrayEquals(intArrayOf(4032, 2016, 2016), UltraHdrLayout.sdrStrides(4032))
        assertEquals(4032 * 3024 * 3 / 2, UltraHdrLayout.sdrSize(4032, 3024))
    }

    @Test(expected = IllegalArgumentException::class)
    fun belowTwoByTwoIsRefused() {
        UltraHdrLayout.evenSize(1, 9)
    }

    @Test
    fun p010PacksTenBitsHighLittleEndian() {
        // 2x2 black: Y 64, Cb/Cr 512 (limited range) -> 64 << 6 = 0x1000, 512 << 6 = 0x8000.
        val bytes = UltraHdrLayout.p010(ShortArray(2 * 2 * 3), 2, 2)
        assertEquals(UltraHdrLayout.p010Size(2, 2), bytes.size)
        for (p in 0 until 4) {
            assertEquals(0x00, bytes[p * 2].toInt() and 0xFF)
            assertEquals(0x10, bytes[p * 2 + 1].toInt() and 0xFF)
        }
        // The interleaved CbCr row starts after the Y plane: Cb then Cr.
        assertEquals(0x80, bytes[9].toInt() and 0xFF)
        assertEquals(0x80, bytes[11].toInt() and 0xFF)
    }
}
