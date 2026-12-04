package com.ritim.ritimcraw.export

import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 4.8: the MCRAW PCM cache's memory bound (LRU under a byte cap). The provider's
 * two opens and the loading rule are pinned in PreviewExportParityTest. A fake
 * [McrawAudioReader] stands in for the native calls.
 */
class McrawAudioSourcesTest {

    /** uri -> (format, pcm); counts calls; [failReads] fail their readAll. */
    private class FakeReader(
        val clips: MutableMap<String, Pair<McrawAudioFormat, ShortArray>> = HashMap(),
        val failReads: MutableSet<String> = HashSet(),
    ) : McrawAudioReader {
        val infoCalls = ArrayList<String>()
        val readCalls = ArrayList<String>()
        override fun info(uri: String): McrawAudioFormat? {
            synchronized(infoCalls) { infoCalls.add(uri) }
            return clips[uri]?.first
        }
        override fun readAll(uri: String): ShortArray? {
            synchronized(readCalls) { readCalls.add(uri) }
            if (uri in failReads) return null
            return clips[uri]?.second
        }
    }

    private val direct = Executor { it.run() }

    private fun ramp(frames: Int, channels: Int): ShortArray =
        ShortArray(frames * channels) { i -> ((i % 1000) * 10).toShort() }

    @Test
    fun the_byte_cap_evicts_the_least_recently_used_clip() {
        // 500 frames mono = 1000 bytes each; cap 3000.
        val mono = McrawAudioFormat(48_000, 1)
        val reader = FakeReader(listOf("a", "b", "c", "d").associateWith { mono to ramp(500, 1) }.toMutableMap())
        val cache = McrawPcmCache(reader, direct, capBytes = 3000)
        cache.load("a")
        cache.load("b")
        cache.load("c")
        assertEquals(3000L, cache.residentBytes)
        assertNotNull(cache.peek("a")) // touch a: b is now the eldest
        cache.load("d")
        assertEquals(3000L, cache.residentBytes)
        assertEquals(1, cache.evictions)
        assertNull(cache.peek("b"))
        assertNotNull(cache.peek("a"))
        assertNotNull(cache.peek("c"))
        assertNotNull(cache.peek("d"))
        // An evicted clip reloads on demand (read again from the native side).
        cache.load("b")
        assertEquals(2, reader.readCalls.count { it == "b" })
        assertTrue(cache.residentBytes <= 3000L)
    }
}
