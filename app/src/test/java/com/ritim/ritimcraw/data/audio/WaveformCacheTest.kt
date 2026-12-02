package com.ritim.ritimcraw.data.audio

import com.ritim.ritimcraw.data.project2.MediaFingerprint
import com.ritim.ritimcraw.data.timeline.FloatPcmBlockSource
import java.nio.ByteBuffer
import java.util.zip.CRC32
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** WP 4.5: the .wfm format, the content key, the disk + memory caches. */
class WaveformCacheTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val key = WaveformKey("sha256-3x64k-v1:abcdef:12345")

    private fun waveform(frames: Int = 50_000, ch: Int = 2, rate: Int = 44100): Waveform {
        val r = java.util.Random(frames.toLong())
        val pcm = FloatArray(frames * ch) { (r.nextGaussian() * 0.4).toFloat() }
        return WaveformGenerator.generate(FloatPcmBlockSource(rate, ch, pcm))!!
    }

    private fun assertSame(a: Waveform, b: Waveform) {
        assertEquals(a.sampleRateHz, b.sampleRateHz)
        assertEquals(a.channels, b.channels)
        assertEquals(a.samplesPerBin, b.samplesPerBin)
        assertEquals(a.framesAnalyzed, b.framesAnalyzed)
        assertEquals(a.levelCount, b.levelCount)
        for (l in 0 until a.levelCount) {
            assertEquals(a.binCount(l), b.binCount(l))
            for (i in 0 until a.binCount(l)) {
                assertEquals(a.minAt(l, i), b.minAt(l, i))
                assertEquals(a.maxAt(l, i), b.maxAt(l, i))
            }
        }
    }

    /** Rewrites the trailing CRC so only the edited field is "wrong". */
    private fun reCrc(bytes: ByteArray): ByteArray {
        val body = bytes.size - 4
        val crc = CRC32().apply { update(bytes, 0, body) }.value.toInt()
        ByteBuffer.wrap(bytes).putInt(body, crc)
        return bytes
    }

    // ---- format -------------------------------------------------------

    @Test
    fun encode_decode_round_trips_every_level() {
        val wf = waveform()
        val back = WaveformCacheFile.decode(WaveformCacheFile.encode(key, wf), key)
        assertNotNull(back)
        assertTrue(back!!.complete)
        assertSame(wf, back)
    }

    @Test
    fun the_file_is_small_two_bytes_per_base_bin() {
        val wf = waveform(frames = 48_000 * 10, ch = 1, rate = 48000)
        val bytes = WaveformCacheFile.encode(key, wf)
        assertEquals(1875, wf.binCount(0)) // 10 s at 48 kHz / 256
        assertTrue(bytes.size < 2 * 1875 + 128)
    }

    @Test
    fun an_empty_waveform_round_trips() {
        val wf = WaveformGenerator.generate(FloatPcmBlockSource(48000, 1, FloatArray(0)))!!
        val back = WaveformCacheFile.decode(WaveformCacheFile.encode(key, wf), key)!!
        assertEquals(0, back.binCount(0))
    }

    @Test
    fun any_flipped_byte_is_rejected() {
        val bytes = WaveformCacheFile.encode(key, waveform(frames = 3000))
        for (i in bytes.indices) {
            val bad = bytes.copyOf()
            bad[i] = (bad[i].toInt() xor 0x5A).toByte()
            assertNull("byte $i", WaveformCacheFile.decode(bad, key))
        }
    }

    @Test
    fun truncated_files_are_rejected() {
        val bytes = WaveformCacheFile.encode(key, waveform(frames = 3000))
        for (n in intArrayOf(0, 3, 8, 20, bytes.size / 2, bytes.size - 1)) {
            assertNull("len $n", WaveformCacheFile.decode(bytes.copyOf(n), key))
        }
    }

    @Test
    fun a_version_mismatch_is_rejected_even_with_a_valid_crc() {
        val good = WaveformCacheFile.encode(key, waveform(frames = 3000))
        val format = good.copyOf().also { ByteBuffer.wrap(it).putShort(4, 2) }
        assertNull(WaveformCacheFile.decode(reCrc(format), key))
        val analysis = good.copyOf().also { ByteBuffer.wrap(it).putShort(6, 99) }
        assertNull(WaveformCacheFile.decode(reCrc(analysis), key))
        val quant = good.copyOf().also { it[8] = 2 }
        assertNull(WaveformCacheFile.decode(reCrc(quant), key))
    }

    @Test
    fun another_identity_is_rejected() {
        val bytes = WaveformCacheFile.encode(key, waveform(frames = 3000))
        assertNull(WaveformCacheFile.decode(bytes, WaveformKey("sha256-3x64k-v1:abcdef:12346")))
    }

    @Test
    fun a_partial_waveform_is_never_written() {
        val b = WaveformBuilder(48000, 1)
        b.appendBin(0f, 0.5f)
        try {
            WaveformCacheFile.encode(key, b.snapshot())
            throw AssertionError("expected a refusal")
        } catch (e: IllegalArgumentException) {
            // ok
        }
    }

    // ---- key ----------------------------------------------------------

    @Test
    fun the_key_follows_the_content_fingerprint_not_the_location() {
        val fp = MediaFingerprint(sizeBytes = 1000, sampleHash = "aa", hashAlgorithm = "sha256-3x64k-v1", uri = "content://a")
        val k = WaveformKey.of(fp)!!
        assertEquals(k, WaveformKey.of(fp.copy(uri = "file:///b", displayName = "moved.mp4", modifiedAtMs = 5)))
        assertNotEquals(k.fileName, WaveformKey.of(fp.copy(sampleHash = "ab"))!!.fileName)
        assertNotEquals(k.fileName, WaveformKey.of(fp.copy(sizeBytes = 1001))!!.fileName)
        assertNotEquals(k.fileName, WaveformKey.of(fp.copy(hashAlgorithm = "other"))!!.fileName)
        assertTrue(k.fileName.matches(Regex("[0-9a-f]{40}\\.wfm")))
    }

    @Test
    fun a_fingerprint_without_hash_or_size_has_no_key() {
        assertNull(WaveformKey.of(MediaFingerprint(sizeBytes = 10)))
        assertNull(WaveformKey.of(MediaFingerprint(sampleHash = "aa", hashAlgorithm = "x")))
    }

    // ---- disk ---------------------------------------------------------

    @Test
    fun disk_write_then_read_and_a_corrupt_file_is_deleted() {
        val dir = tmp.newFolder("waveforms")
        val disk = WaveformDiskCache(dir)
        val wf = waveform()
        disk.write(key, wf)
        assertTrue(disk.fileFor(key).isFile)
        assertFalse(dir.listFiles()!!.any { it.name.endsWith(".tmp") })
        assertSame(wf, disk.read(key)!!)
        val bytes = disk.fileFor(key).readBytes()
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 1).toByte()
        disk.fileFor(key).writeBytes(bytes)
        assertNull(disk.read(key))
        assertFalse(disk.fileFor(key).exists())
        assertNull(disk.read(key)) // a miss stays a miss
    }

    @Test
    fun disk_trim_drops_the_least_recently_used_files() {
        val dir = tmp.newFolder("w")
        val one = WaveformCacheFile.encode(WaveformKey("k0"), waveform(frames = 20_000)).size.toLong()
        val disk = WaveformDiskCache(dir, maxBytes = one * 2 + one / 2)
        val keys = (0 until 4).map { WaveformKey("k$it") }
        for ((i, k) in keys.withIndex()) {
            disk.write(k, waveform(frames = 20_000))
            disk.fileFor(k).setLastModified(1_000_000L * (i + 1))
        }
        disk.trim()
        val left = dir.listFiles()!!.map { it.name }.toSet()
        assertEquals(setOf(keys[2].fileName, keys[3].fileName), left)
    }

    // ---- memory -------------------------------------------------------

    @Test
    fun memory_lru_evicts_by_bytes_oldest_first() {
        val wf = waveform(frames = 20_000)
        val per = wf.byteSize + 64
        val mem = WaveformMemoryCache(maxBytes = per * 3)
        val k = (0 until 5).map { WaveformKey("m$it") }
        mem.put(k[0], wf)
        mem.put(k[1], wf)
        mem.put(k[2], wf)
        assertNotNull(mem.get(k[0])) // touch: k1 becomes the eldest
        mem.put(k[3], wf)
        assertEquals(3, mem.size)
        assertNull(mem.get(k[1]))
        assertNotNull(mem.get(k[0]))
        assertTrue(mem.totalBytes <= per * 3)
    }

    @Test
    fun memory_lru_keeps_a_single_oversized_entry() {
        val wf = waveform(frames = 20_000)
        val mem = WaveformMemoryCache(maxBytes = 10)
        mem.put(WaveformKey("big"), wf)
        assertNotNull(mem.get(WaveformKey("big")))
    }
}
