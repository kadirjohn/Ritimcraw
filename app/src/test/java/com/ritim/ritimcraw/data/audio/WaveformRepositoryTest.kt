package com.ritim.ritimcraw.data.audio

import com.ritim.ritimcraw.data.timeline.PcmBlockSource
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** WP 4.5: load order, settled states, cancellation, partial progress, fingerprint invalidation. */
class WaveformRepositoryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** A sine source that counts reads and closes; [onRead] may act mid-decode. */
    private class FakeSource(
        override val frameCount: Long,
        override val channels: Int = 1,
        override val sampleRateHz: Int = 48000,
        val onRead: (Int) -> Unit = {},
        val failAt: Int = -1,
    ) : PcmBlockSource, AutoCloseable {
        var reads = 0
        var closed = false
        override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
            reads++
            onRead(reads)
            if (reads == failAt) throw IOException("decoder died")
            for (f in 0 until frames) {
                val v = 0.5f * kotlin.math.sin((sourceSampleStart + f) * 0.05).toFloat()
                for (c in 0 until channels) out[outOffset + f * channels + c] = v
            }
        }

        override fun close() {
            closed = true
        }
    }

    private class FakeBackend : WaveformBackend {
        val keys = HashMap<String, WaveformKey?>()
        val sources = HashMap<String, () -> PcmBlockSource?>()
        val opened = ArrayList<String>()
        override fun keyFor(sourceId: String): WaveformKey? = keys[sourceId]
        override fun open(sourceId: String): PcmBlockSource? {
            opened.add(sourceId)
            return sources[sourceId]?.invoke()
        }
    }

    /** Runs submitted jobs only when asked (deterministic interleavings). */
    private class ManualExecutor : Executor {
        val queue = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) {
            queue.addLast(command)
        }

        fun runAll() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }

    private val direct = Executor { it.run() }

    private fun repo(
        backend: WaveformBackend,
        executor: Executor = direct,
        disk: WaveformDiskCache? = WaveformDiskCache(tmp.root),
        publishEveryBins: Int = WaveformGenerator.PUBLISH_EVERY_BINS,
        onChanged: () -> Unit = {},
    ) = WaveformRepository(
        backend, disk, executor, blockFrames = 4096, publishEveryBins = publishEveryBins, onChanged = onChanged,
    )

    @Test
    fun generates_once_writes_disk_and_a_new_session_loads_from_disk() {
        val b = FakeBackend()
        b.keys["s"] = WaveformKey("h:1:100")
        b.sources["s"] = { FakeSource(100_000) }
        val r1 = repo(b)
        r1.acquire("s")
        val st = r1.state("s")
        assertTrue(st is WaveformState.Ready)
        assertTrue((st as WaveformState.Ready).waveform.complete)
        assertEquals(1, r1.generations)
        assertTrue(WaveformDiskCache(tmp.root).fileFor(WaveformKey("h:1:100")).isFile)

        val b2 = FakeBackend()
        b2.keys["s"] = WaveformKey("h:1:100")
        val r2 = repo(b2)
        r2.acquire("s")
        assertNotNull(r2.waveform("s"))
        assertEquals(0, r2.generations)
        assertTrue(b2.opened.isEmpty()) // the decoder was never opened
    }

    @Test
    fun two_sources_with_the_same_content_share_one_generation() {
        val b = FakeBackend()
        b.keys["a"] = WaveformKey("same")
        b.keys["b"] = WaveformKey("same")
        b.sources["a"] = { FakeSource(10_000) }
        b.sources["b"] = { FakeSource(10_000) }
        val r = repo(b, disk = null)
        r.acquire("a")
        r.acquire("b")
        assertNotNull(r.waveform("b"))
        assertEquals(1, r.generations)
    }

    @Test
    fun no_audio_track_is_no_waveform_not_an_error_and_is_not_retried() {
        val b = FakeBackend()
        b.keys["v"] = WaveformKey("silent-video")
        b.sources["v"] = { null }
        val r = repo(b)
        r.acquire("v")
        assertEquals(WaveformState.NoAudio, r.state("v"))
        assertNull(r.waveform("v"))
        r.release("v")
        r.acquire("v")
        assertEquals(1, b.opened.size)
    }

    @Test
    fun unidentifiable_or_undecodable_sources_fail_quietly() {
        val b = FakeBackend()
        b.keys["x"] = null
        b.keys["d"] = WaveformKey("d")
        val src = FakeSource(100_000, failAt = 3)
        b.sources["d"] = { src }
        val warnings = ArrayList<String>()
        val r = WaveformRepository(b, WaveformDiskCache(tmp.root), direct, onWarning = { warnings.add(it) })
        r.acquire("x")
        r.acquire("d")
        assertTrue(r.state("x") is WaveformState.Failed)
        assertTrue(r.state("d") is WaveformState.Failed)
        assertNull(r.waveform("d"))
        assertTrue(src.closed)
        assertTrue(warnings.any { "decoder died" in it })
        assertFalse(WaveformDiskCache(tmp.root).fileFor(WaveformKey("d")).exists())
    }

    @Test
    fun a_changed_fingerprint_regenerates() {
        val b = FakeBackend()
        b.keys["s"] = WaveformKey("v1")
        b.sources["s"] = { FakeSource(20_000) }
        repo(b).acquire("s")
        // The file's bytes changed: a new fingerprint, a new key -> no stale hit.
        b.keys["s"] = WaveformKey("v2")
        val r = repo(b)
        r.acquire("s")
        assertEquals(1, r.generations)
        assertEquals(2, b.opened.size)
    }

    @Test
    fun a_corrupt_cache_file_is_regenerated_over() {
        val b = FakeBackend()
        val k = WaveformKey("c")
        b.keys["s"] = k
        b.sources["s"] = { FakeSource(20_000) }
        repo(b).acquire("s")
        val f = WaveformDiskCache(tmp.root).fileFor(k)
        f.writeBytes(byteArrayOf(1, 2, 3))
        val r = repo(b)
        r.acquire("s")
        assertEquals(1, r.generations)
        assertNotNull(WaveformDiskCache(tmp.root).read(k))
    }

    @Test
    fun release_before_the_job_runs_cancels_without_decoding() {
        val b = FakeBackend()
        b.keys["s"] = WaveformKey("s")
        b.sources["s"] = { FakeSource(20_000) }
        val ex = ManualExecutor()
        val r = repo(b, ex)
        r.acquire("s")
        assertTrue(r.state("s") is WaveformState.Loading)
        r.release("s")
        ex.runAll()
        assertTrue(b.opened.isEmpty())
        assertNull(r.state("s"))
    }

    @Test
    fun release_mid_generation_stops_it_and_writes_nothing() {
        val b = FakeBackend()
        b.keys["s"] = WaveformKey("s")
        lateinit var r: WaveformRepository
        val src = FakeSource(1_000_000, onRead = { if (it == 3) r.release("s") })
        b.sources["s"] = { src }
        r = repo(b)
        r.acquire("s")
        assertEquals(3, src.reads) // the next block poll saw the cancel
        assertTrue(src.closed)
        assertNull(r.state("s"))
        assertFalse(WaveformDiskCache(tmp.root).fileFor(WaveformKey("s")).exists())
        // Scrolled back in: a fresh generation runs to the end.
        b.sources["s"] = { FakeSource(20_000) }
        r.acquire("s")
        assertTrue(r.state("s") is WaveformState.Ready)
    }

    @Test
    fun reacquire_after_a_cancel_starts_a_new_job_and_the_old_one_is_ignored() {
        val b = FakeBackend()
        b.keys["s"] = WaveformKey("s")
        b.sources["s"] = { FakeSource(20_000) }
        val ex = ManualExecutor()
        val r = repo(b, ex)
        r.acquire("s")
        r.release("s") // job 1 cancelled, still queued
        r.acquire("s") // job 2
        assertEquals(2, ex.queue.size)
        ex.runAll()
        assertTrue(r.state("s") is WaveformState.Ready)
        assertEquals(1, b.opened.size)
    }

    @Test
    fun a_second_viewer_keeps_the_generation_alive() {
        val b = FakeBackend()
        b.keys["s"] = WaveformKey("s")
        b.sources["s"] = { FakeSource(20_000) }
        val ex = ManualExecutor()
        val r = repo(b, ex)
        r.acquire("s")
        r.acquire("s") // the linked pair's second block, same source
        r.release("s")
        ex.runAll()
        assertTrue(r.state("s") is WaveformState.Ready)
    }

    @Test
    fun close_cancels_everything() {
        val b = FakeBackend()
        b.keys["s"] = WaveformKey("s")
        b.sources["s"] = { FakeSource(20_000) }
        val ex = ManualExecutor()
        val r = repo(b, ex)
        r.acquire("s")
        r.close()
        ex.runAll()
        assertTrue(b.opened.isEmpty())
        assertNull(r.state("s"))
        r.acquire("s") // after close: a no-op
        assertTrue(ex.queue.isEmpty())
    }

    @Test
    fun partial_progress_is_published_and_drawable() {
        val b = FakeBackend()
        b.keys["s"] = WaveformKey("s")
        b.sources["s"] = { FakeSource(256L * 400) }
        val seen = ArrayList<Waveform>()
        lateinit var r: WaveformRepository
        r = repo(b, publishEveryBins = 50, onChanged = { r.waveform("s")?.let { seen.add(it) } })
        r.acquire("s")
        val partials = seen.filter { !it.complete }
        assertTrue(partials.size >= 3)
        assertTrue(partials.zipWithNext().all { (a, c) -> c.binCount(0) > a.binCount(0) })
        assertTrue(seen.last().complete)
        assertEquals(400, seen.last().binCount(0))
    }

    @Test
    fun the_owned_worker_pool_runs_jobs_off_the_caller_thread() {
        val b = FakeBackend()
        b.keys["s"] = WaveformKey("s")
        b.sources["s"] = { FakeSource(50_000) }
        val done = CountDownLatch(1)
        lateinit var r: WaveformRepository
        r = WaveformRepository.withWorkers(b, WaveformDiskCache(tmp.root), threads = 1, onChanged = {
            if (r.state("s") is WaveformState.Ready) done.countDown()
        })
        r.acquire("s")
        assertTrue(done.await(10, TimeUnit.SECONDS))
        r.close()
    }
}
