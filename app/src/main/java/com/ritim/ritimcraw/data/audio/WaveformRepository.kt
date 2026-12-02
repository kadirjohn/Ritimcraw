package com.ritim.ritimcraw.data.audio

import com.ritim.ritimcraw.data.timeline.PcmBlockSource
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The platform seam of the waveform pipeline (WP 4.5). Both calls are
 * BLOCKING and run on the repository's worker threads, never on main.
 */
interface WaveformBackend {
    /**
     * The content key of [sourceId] (its fingerprint), or null when the
     * content cannot be identified right now (unreachable, no grant). Null
     * means "no waveform this session", never a crash.
     */
    fun keyFor(sourceId: String): WaveformKey?

    /**
     * Decoded PCM of [sourceId]'s audio track, or null when the source has NO
     * audio track (a silent video, a `.mcraw`): that is the honest "no
     * waveform", not an error. Throws when a track exists but cannot be
     * decoded. A returned [AutoCloseable] is closed by the repository.
     */
    fun open(sourceId: String): PcmBlockSource?
}

/** What the repository knows about one source's waveform. */
sealed interface WaveformState {
    /** Being loaded or generated; [partial] is the drawable part made so far (null at first). */
    data class Loading(val partial: Waveform?) : WaveformState

    data class Ready(val waveform: Waveform) : WaveformState

    /** The source has no audio track: no waveform, the plain lane stays. */
    data object NoAudio : WaveformState

    /** Unidentifiable or undecodable: no waveform this session (no retry loop). */
    data class Failed(val reason: String) : WaveformState
}

/**
 * Loads / generates waveforms for the sources the timeline SHOWS (WP 4.5,
 * docs/WAVEFORM.md §Önbellek):
 *
 *  - INTEREST: a clip block [acquire]s its source while composed and
 *    [release]s it when it leaves; when no block wants a source any more its
 *    running generation is CANCELLED (the next block poll, ≤ one PCM block).
 *    [close] (project closed) cancels everything.
 *  - ORDER of a load: memory LRU → disk file (by content key) → decode +
 *    generate (bounded by the executor's threads: 1–2 decoders) → disk write.
 *  - PARTIAL: while generating, [waveform] returns the latest snapshot, so the
 *    lane fills in as the decode advances.
 *  - Settled answers ([WaveformState.NoAudio] / [WaveformState.Failed]) are
 *    remembered per source for the repository's lifetime (one screen session).
 *
 * [onChanged] fires (on a worker thread, or the caller's) after every state
 * change; the UI turns it into a redraw. Thread-safe.
 */
class WaveformRepository(
    private val backend: WaveformBackend,
    private val disk: WaveformDiskCache?,
    private val executor: Executor,
    private val memory: WaveformMemoryCache = WaveformMemoryCache(),
    private val blockFrames: Int = WaveformGenerator.BLOCK_FRAMES,
    private val publishEveryBins: Int = WaveformGenerator.PUBLISH_EVERY_BINS,
    private val onWarning: (String) -> Unit = {},
    private val onChanged: () -> Unit = {},
) : AutoCloseable {

    private class Entry {
        var refs = 0
        var state: WaveformState = WaveformState.Loading(null)
        var job: Job? = null
    }

    private val lock = Any()
    private val entries = HashMap<String, Entry>()
    private val settled = HashMap<String, WaveformState>()
    private val keys = HashMap<String, WaveformKey>()
    private var closed = false
    private var ownedExecutor: ExecutorService? = null

    private val generationCount = AtomicInteger()

    /** Generations (decodes) started (tests / diagnostics). */
    val generations: Int get() = generationCount.get()

    /** One unit of work for one source; [cancelled] is polled per PCM block. */
    private inner class Job(val sourceId: String) : Runnable {
        @Volatile
        var cancelled = false

        override fun run() {
            if (cancelled) return finishCancelled()
            try {
                val key = keyOf(sourceId)
                if (key == null) {
                    settle(WaveformState.Failed("the source cannot be identified"))
                    return
                }
                memory.get(key)?.let { return ready(it) }
                disk?.read(key)?.let {
                    memory.put(key, it)
                    return ready(it)
                }
                if (cancelled) return finishCancelled()
                val src = backend.open(sourceId)
                if (src == null) {
                    settle(WaveformState.NoAudio)
                    return
                }
                generationCount.incrementAndGet()
                val wf = try {
                    WaveformGenerator.generate(
                        src,
                        blockFrames = blockFrames,
                        publishEveryBins = publishEveryBins,
                        cancelled = { cancelled },
                        onPartial = { partial(it) },
                    )
                } finally {
                    (src as? AutoCloseable)?.let { runCatching { it.close() } }
                }
                if (wf == null) return finishCancelled()
                memory.put(key, wf)
                try {
                    disk?.write(key, wf)
                } catch (e: Exception) {
                    onWarning("waveform cache write failed for $sourceId: ${e.message}")
                }
                ready(wf)
            } catch (t: Throwable) {
                if (cancelled) return finishCancelled()
                onWarning("waveform for $sourceId failed: ${t.message ?: t.javaClass.simpleName}")
                settle(WaveformState.Failed(t.message ?: t.javaClass.simpleName))
            }
        }

        private fun current(): Entry? = entries[sourceId]?.takeIf { it.job === this && !cancelled }

        private fun partial(wf: Waveform) {
            synchronized(lock) {
                val e = current() ?: return
                e.state = WaveformState.Loading(wf)
            }
            onChanged()
        }

        private fun ready(wf: Waveform) {
            synchronized(lock) {
                val e = current() ?: return
                e.state = WaveformState.Ready(wf)
                e.job = null
            }
            onChanged()
        }

        private fun settle(s: WaveformState) {
            synchronized(lock) {
                if (closed) return
                settled[sourceId] = s
                val e = entries[sourceId]
                if (e != null && e.job === this) {
                    e.state = s
                    e.job = null
                }
            }
            onChanged()
        }

        private fun finishCancelled() {
            synchronized(lock) {
                val e = entries[sourceId]
                if (e != null && e.job === this) {
                    e.job = null
                    if (e.refs <= 0) entries.remove(sourceId)
                }
            }
        }
    }

    private fun keyOf(sourceId: String): WaveformKey? {
        synchronized(lock) { keys[sourceId]?.let { return it } }
        val k = backend.keyFor(sourceId) ?: return null
        synchronized(lock) { keys[sourceId] = k }
        return k
    }

    /** A clip block that shows [sourceId] appeared: load/generate unless known. */
    fun acquire(sourceId: String) {
        var changed = false
        var start: Job? = null
        synchronized(lock) {
            if (closed) return
            val e = entries.getOrPut(sourceId) { Entry() }
            e.refs++
            val s = e.state
            if (s is WaveformState.Ready || s is WaveformState.NoAudio || s is WaveformState.Failed) return
            val running = e.job
            if (running != null && !running.cancelled) return
            settled[sourceId]?.let {
                e.state = it
                return
            }
            val known = keys[sourceId]?.let { memory.get(it) }
            if (known != null) {
                e.state = WaveformState.Ready(known)
                changed = true
            } else {
                e.state = WaveformState.Loading(null)
                val job = Job(sourceId)
                e.job = job
                start = job
            }
        }
        // Submitted outside the lock: a direct executor (tests) runs it inline.
        start?.let { executor.execute(it) }
        if (changed) onChanged()
    }

    /** The block left: when nobody shows [sourceId] any more, its generation is cancelled. */
    fun release(sourceId: String) {
        synchronized(lock) {
            val e = entries[sourceId] ?: return
            e.refs--
            if (e.refs > 0) return
            val job = e.job
            if (job != null) {
                job.cancelled = true
                // The entry stays until the job notices (finishCancelled removes it).
            } else {
                entries.remove(sourceId)
            }
        }
    }

    fun state(sourceId: String): WaveformState? = synchronized(lock) {
        entries[sourceId]?.state ?: settled[sourceId]
    }

    /** The drawable waveform of [sourceId]: complete, or the partial part made so far; null when none. */
    fun waveform(sourceId: String): Waveform? = when (val s = state(sourceId)) {
        is WaveformState.Ready -> s.waveform
        is WaveformState.Loading -> s.partial
        else -> null
    }

    /** Cancels every generation; later calls are no-ops. Idempotent. */
    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            for (e in entries.values) e.job?.cancelled = true
            entries.clear()
        }
        ownedExecutor?.shutdown()
    }

    companion object {
        /**
         * A repository with its OWN bounded worker pool ([threads] decoders at
         * most, low-priority daemon threads) that [close] shuts down.
         */
        fun withWorkers(
            backend: WaveformBackend,
            disk: WaveformDiskCache?,
            threads: Int = 1,
            memory: WaveformMemoryCache = WaveformMemoryCache(),
            onWarning: (String) -> Unit = {},
            onChanged: () -> Unit = {},
        ): WaveformRepository {
            require(threads in 1..2) { "1–2 waveform decoders" }
            val pool = ThreadPoolExecutor(
                threads, threads, 30, TimeUnit.SECONDS, LinkedBlockingQueue(),
            ) { r ->
                Thread(r, "ritim-waveform").apply {
                    isDaemon = true
                    priority = Thread.MIN_PRIORITY
                }
            }
            pool.allowCoreThreadTimeOut(true)
            return WaveformRepository(
                backend, disk, pool, memory, onWarning = onWarning, onChanged = onChanged,
            ).also { it.ownedExecutor = pool }
        }
    }
}
