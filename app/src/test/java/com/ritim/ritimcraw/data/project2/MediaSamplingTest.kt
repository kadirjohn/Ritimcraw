package com.ritim.ritimcraw.data.project2

import java.io.EOFException
import java.io.IOException
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MediaSamplingTest {

    private val S = MediaSampling.SAMPLE_BYTES

    private fun sha(size: Long, bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        val len = ByteArray(8) { i -> ((size ushr (8 * (7 - i))) and 0xFF).toByte() }
        md.update(len)
        md.update(bytes)
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun hashOf(f: FakeFile, counter: LongArray? = null): String =
        MediaSampling.hash(f.size) { o, l ->
            f.read(o, l).also { if (counter != null) counter[0] += it.size.toLong() }
        }

    @Test
    fun smallFilesAreHashedWholeAndMatchAnIndependentDigest() {
        // < 3 x 64 KiB, exactly 3 x 64 KiB, and the empty file: whole content, exact.
        for (size in listOf(0L, 1L, 100L, S - 1L, S.toLong(), 2L * S + 17, 3L * S)) {
            val f = FakeFile(size)
            val whole = f.read(0, size.toInt())
            assertEquals("size $size", sha(size, whole), hashOf(f))
        }
    }

    @Test
    fun smallFileChangeAnywhereChangesTheHash() {
        val f = FakeFile(2L * S + 5)
        val before = hashOf(f)
        f.edits[S.toLong() + 10] = (f.byteAt(S.toLong() + 10) + 1).toByte()
        assertNotEquals(before, hashOf(f))
    }

    @Test
    fun windowsNeverOverlapAndStayInsideTheFile() {
        for (size in listOf(3L * S + 1, 3L * S + 2, 4L * S, 1_000_001L, 5_000_000_000L, 8_000_000_000_000L)) {
            val w = MediaSampling.windows(size)
            assertEquals(3, w.size)
            assertEquals(0L, w[0].first)
            assertEquals(size, w[2].first + w[2].second)
            for (i in 0 until 2) assertTrue("size $size gap $i", w[i].first + w[i].second <= w[i + 1].first)
            w.forEach { assertEquals(S, it.second) }
        }
    }

    @Test
    fun largeFileReadsAtMostThreeWindowsAndNeverTheWholeFile() {
        val f = FakeFile(8_000_000_000_000L) // 8 TB of virtual bytes
        val read = LongArray(1)
        hashOf(f, read)
        assertEquals(3L * S, read[0])
        assertTrue(read[0] <= MediaSampling.MAX_BYTES_READ)
    }

    @Test
    fun onlySampledWindowsInfluenceTheHashOfALargeFile() {
        val f = FakeFile(10L * S)
        val base = hashOf(f)
        val w = MediaSampling.windows(f.size)

        // A byte between head and middle windows is NOT covered (documented trade-off).
        f.edits[w[0].first + w[0].second + 1] = (f.byteAt(w[0].first + w[0].second + 1) + 1).toByte()
        assertEquals(base, hashOf(f))

        // Each window's first and last byte IS covered.
        for ((o, l) in w) for (p in listOf(o, o + l - 1)) {
            val g = FakeFile(10L * S)
            g.edits[p] = (g.byteAt(p) + 1).toByte()
            assertNotEquals("edit at $p", base, hashOf(g))
        }
    }

    @Test
    fun sizeIsPartOfTheDigest() {
        // Same sampled bytes, different length: windows may coincide in content but the size differs.
        val a = FakeFile(0L)
        val b = MediaSampling.hash(1L) { _, l -> ByteArray(l) }
        assertNotEquals(hashOf(a), b)
    }

    @Test
    fun shortOrOversizedReadsAreIoErrorsNotDifferentFiles() {
        try {
            MediaSampling.hash(1000L) { _, l -> ByteArray(l - 1) }
            fail("short read must throw")
        } catch (e: EOFException) {
            // expected: transient, the checker maps IOException to TEMPORARILY_UNAVAILABLE
        }
        try {
            MediaSampling.hash(1000L) { _, l -> ByteArray(l + 1) }
            fail("oversized read must throw")
        } catch (e: IOException) {
        }
    }

    @Test
    fun hashIsLowerCaseHexOfSha256Length() {
        val h = hashOf(FakeFile(12345))
        assertEquals(64, h.length)
        assertTrue(h.all { it in '0'..'9' || it in 'a'..'f' })
    }
}
