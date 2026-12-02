package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.timeline.PcmBlockSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 4.2: bounded decoder pool — lazy handles, LRU eviction, failure memory, warnings. */
class PcmSourcePoolTest {

    private class FakeSource(
        val id: String,
        override val sampleRateHz: Int = 48_000,
        override val channels: Int = 2,
        override val frameCount: Long = 100_000,
        private val level: Float,
    ) : ClosablePcmBlockSource {
        var closed = false
        var reads = 0
        override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
            reads++
            check(!closed) { "read after close" }
            for (i in 0 until frames * channels) out[outOffset + i] = level
        }
        override fun close() {
            closed = true
        }
    }

    private class Harness(
        val infos: Map<String, AudioTrackInfo?>,
        val failOpen: MutableSet<String> = mutableSetOf(),
        val failRead: MutableSet<String> = mutableSetOf(),
        maxOpen: Int = 2,
    ) {
        val warnings = ArrayList<String>()
        val opens = ArrayList<String>()
        val live = HashSet<FakeSource>()
        var maxLive = 0
        val pool = PcmSourcePool(
            maxOpen = maxOpen,
            probe = { infos[it] },
            factory = { id ->
                opens.add(id)
                if (id in failOpen) throw java.io.IOException("decoder refused $id")
                val s = object : ClosablePcmBlockSource {
                    val inner = FakeSource(id, level = id.length * 0.1f)
                    override val sampleRateHz get() = inner.sampleRateHz
                    override val channels get() = inner.channels
                    override val frameCount get() = inner.frameCount
                    override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
                        if (id in failRead) throw java.io.IOException("decoder died on $id")
                        inner.read(sourceSampleStart, frames, out, outOffset)
                    }
                    override fun close() {
                        inner.close()
                        live.removeIf { it === inner }
                    }
                }
                live.add(s.inner)
                maxLive = maxOf(maxLive, live.size)
                s
            },
            onWarning = warnings::add,
        )
    }

    private val info = AudioTrackInfo(48_000, 2, 100_000)

    private fun readOne(src: PcmBlockSource): Float {
        val out = FloatArray(8)
        src.read(0, 4, out, 0)
        return out[0]
    }

    @Test
    fun handles_carry_the_probed_metadata_without_opening_a_decoder() {
        val h = Harness(mapOf("a" to AudioTrackInfo(44_100, 1, 12_345)))
        val handle = h.pool.handle("a")!!
        assertEquals(44_100, handle.sampleRateHz)
        assertEquals(1, handle.channels)
        assertEquals(12_345L, handle.frameCount)
        assertTrue(h.opens.isEmpty())
    }

    @Test
    fun a_source_without_an_audio_track_has_no_handle() {
        val h = Harness(mapOf("a" to null))
        assertNull(h.pool.handle("a"))
        assertNull(h.pool.handle("unknown"))
    }

    @Test
    fun repeated_reads_reuse_one_decoder() {
        val h = Harness(mapOf("a" to info))
        val handle = h.pool.handle("a")!!
        repeat(5) { assertEquals(0.1f, readOne(handle), 1e-6f) }
        assertEquals(listOf("a"), h.opens)
    }

    @Test
    fun open_decoders_never_exceed_the_limit_and_evicted_ones_reopen_on_demand() {
        val ids = listOf("a", "bb", "ccc", "dddd")
        val h = Harness(ids.associateWith { info }, maxOpen = 2)
        val handles = ids.associateWith { h.pool.handle(it)!! }
        // Round-robin over four sources with a pool of two: evicts every time, stays correct.
        repeat(3) { for (id in ids) assertEquals(id.length * 0.1f, readOne(handles.getValue(id)), 1e-6f) }
        assertTrue("max live ${h.maxLive}", h.maxLive <= 2)
        assertEquals(12, h.opens.size)
        assertEquals(10, h.pool.evictions)
        assertTrue(h.warnings.isEmpty())
    }

    @Test
    fun least_recently_used_is_the_one_evicted() {
        val h = Harness(listOf("a", "bb", "ccc").associateWith { info }, maxOpen = 2)
        val a = h.pool.handle("a")!!
        val b = h.pool.handle("bb")!!
        val c = h.pool.handle("ccc")!!
        readOne(a); readOne(b); readOne(a) // b is now LRU
        readOne(c) // evicts b
        assertEquals(listOf("a", "bb", "ccc"), h.opens)
        readOne(a) // still open
        assertEquals(3, h.opens.size)
        readOne(b) // reopen
        assertEquals(4, h.opens.size)
    }

    @Test
    fun a_failed_open_is_silent_warns_once_and_is_not_retried() {
        val h = Harness(mapOf("a" to info), failOpen = mutableSetOf("a"))
        val handle = h.pool.handle("a")!!
        val out = FloatArray(8) { 9f }
        handle.read(0, 4, out, 0)
        assertTrue(out.all { it == 0f })
        handle.read(0, 4, out, 0)
        assertEquals(1, h.opens.size)
        assertEquals(1, h.warnings.size)
        assertTrue(h.warnings[0].contains("a"))
        assertEquals(setOf("a"), h.pool.failedSources)
    }

    @Test
    fun a_decoder_dying_mid_read_goes_silent_and_closes() {
        val h = Harness(mapOf("a" to info), failRead = mutableSetOf("a"))
        val handle = h.pool.handle("a")!!
        val out = FloatArray(8) { 9f }
        handle.read(0, 4, out, 0)
        assertTrue(out.all { it == 0f })
        assertEquals(1, h.warnings.size)
        assertTrue(h.live.isEmpty())
        handle.read(0, 4, out, 0)
        assertEquals(1, h.opens.size) // no retry
        assertEquals(1, h.warnings.size)
    }

    @Test
    fun preflight_reports_openability_and_leaves_nothing_open() {
        val h = Harness(mapOf("a" to info, "bb" to info, "x" to null), failOpen = mutableSetOf("bb"))
        assertTrue(h.pool.preflight("a"))
        assertFalse(h.pool.preflight("bb"))
        assertFalse(h.pool.preflight("x"))
        assertTrue(h.live.isEmpty())
        assertNotNull(h.warnings.firstOrNull { it.contains("bb") })
        // A later real read of the good source still works.
        assertEquals(0.1f, readOne(h.pool.handle("a")!!), 1e-6f)
    }

    @Test
    fun close_closes_every_open_decoder_and_later_reads_are_silent() {
        val h = Harness(mapOf("a" to info, "bb" to info), maxOpen = 3)
        val a = h.pool.handle("a")!!
        val b = h.pool.handle("bb")!!
        readOne(a); readOne(b)
        assertEquals(2, h.live.size)
        h.pool.close()
        h.pool.close()
        assertTrue(h.live.isEmpty())
        val out = FloatArray(8) { 5f }
        a.read(0, 4, out, 0)
        assertTrue(out.all { it == 0f })
        assertEquals(2, h.opens.size) // not reopened after close
    }
}
