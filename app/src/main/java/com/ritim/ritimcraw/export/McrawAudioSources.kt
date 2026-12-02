package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.timeline.PcmBlockReads
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/*
 * WP 4.8 — MCRAW embedded audio as a PcmBlockSource (docs/AUDIO_EXPORT.md §6.1,
 * docs/PREVIEW_AUDIO.md §8). The platform's MediaExtractor cannot demux a .mcraw
 * container, so its sound comes from the native decoder — the SAME calls the
 * Library's clip export and the clip editor use (nativeAudioInfo* = [rate, channels],
 * nativeReadAudio* = the WHOLE clip's interleaved 16-bit PCM, all audio chunks
 * concatenated). Library = timeline: the raw PCM at the clip's own rate and channel
 * layout, NO loudness normalization and NO reshape (those two run in the Library
 * export only when the job's delivery settings ask for a loudness target / output
 * rate — they are output choices, not the clip's sound; the clip editor plays the raw
 * PCM). The mixer resamples to the 48 kHz mix and maps the layout (WP 4.1).
 *
 * Everything here is pure Kotlin behind the [McrawAudioReader] seam (host-tested with
 * a fake reader); the native calls live in the thin NativeMcrawAudioReader.
 */

/** The embedded audio's format as the MCRAW header reports it (nativeAudioInfo*). */
data class McrawAudioFormat(val sampleRateHz: Int, val channels: Int)

/** The native seam, keyed by the source's uri. Implementations may block (I/O). */
interface McrawAudioReader {
    /** The embedded audio's format, or null when the clip has none / cannot be opened. Cheap (header only). */
    fun info(uri: String): McrawAudioFormat?

    /** The WHOLE clip's interleaved signed-16 PCM, or null on failure. Expensive. */
    fun readAll(uri: String): ShortArray?
}

/**
 * One MCRAW clip's decoded PCM, held OFF the Java heap (a direct buffer: the app has
 * no `largeHeap`, and a 256 MB cache of ShortArrays would fight the ~256 MB Java heap
 * limit). Immutable once built; [read] uses absolute gets only, so concurrent readers
 * (the preview feeder, the waveform worker, an export) are safe.
 */
class McrawPcm private constructor(
    val format: McrawAudioFormat,
    private val data: ShortBuffer,
) {
    /** Whole frames (a trailing partial frame, if any, is dropped). */
    val frameCount: Long = (data.capacity() / format.channels).toLong()

    /** Resident bytes (what the cache cap counts). */
    val bytes: Long = data.capacity() * 2L

    /** The [com.ritim.ritimcraw.data.timeline.PcmBlockSource] read contract over the whole clip. */
    fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int, scratch: IntArray) {
        PcmBlockReads.split(sourceSampleStart, frames, frameCount, scratch)
        val lead = scratch[0]
        val copy = scratch[1]
        val ch = format.channels
        java.util.Arrays.fill(out, outOffset, outOffset + lead * ch, 0f)
        var dst = outOffset + lead * ch
        val end = dst + copy * ch
        if (copy > 0) {
            var src = Math.multiplyExact(sourceSampleStart + lead, ch.toLong()).toInt()
            while (dst < end) out[dst++] = data.get(src++) / 32768f
        }
        java.util.Arrays.fill(out, end, outOffset + frames * ch, 0f)
    }

    companion object {
        /** Copies [pcm] into a native-ordered direct buffer (the on-heap array can then be collected). */
        fun of(format: McrawAudioFormat, pcm: ShortArray): McrawPcm {
            require(format.sampleRateHz > 0 && format.channels > 0) { "bad MCRAW audio format $format" }
            val buf = ByteBuffer.allocateDirect(pcm.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
            buf.put(pcm)
            buf.clear()
            return McrawPcm(format, buf)
        }
    }
}

/**
 * The process-wide MCRAW PCM cache: each source's whole-clip PCM is read ONCE (on the
 * single [loader] thread — native reads never run on the preview's feeder thread)
 * and shared by every reader (preview, waveform, export) until evicted.
 *
 * MEMORY CAP (D: 256 MB default, [DEFAULT_CAP_BYTES]): the sum of resident PCM
 * ([McrawPcm.bytes]) never exceeds [capBytes]; inserting a new clip evicts the
 * least-recently-used ones first. 256 MB = ~24 min of 48 kHz stereo 16-bit
 * (11 MiB/min) — a whole multi-clip timeline of camera takes stays warm, while the
 * memory is native (off the Java heap) and bounded. A single clip larger than the cap
 * FAILS its load (silent + warning) instead of breaking the bound. An evicted entry
 * still held by an open source lives until that source closes (the decoder pools
 * keep ≤ 3 open per user), so the worst case is the cap + a few open clips.
 *
 * FAILURES are not remembered here: a failed load completes its future exceptionally
 * and is forgotten, so a later screen retries (the pool above remembers the failure
 * for its own lifetime — "silent until the screen reopens").
 *
 * Thread-safe.
 */
class McrawPcmCache(
    private val reader: McrawAudioReader,
    private val loader: Executor,
    val capBytes: Long = DEFAULT_CAP_BYTES,
) {
    init {
        require(capBytes > 0) { "capBytes must be > 0" }
    }

    private val lock = Any()
    private val loaded = LinkedHashMap<String, McrawPcm>(16, 0.75f, true)
    private val inFlight = HashMap<String, CompletableFuture<McrawPcm>>()

    /** Sum of resident PCM bytes (≤ [capBytes]). */
    var residentBytes = 0L
        private set

    /** Entries dropped to stay under the cap (diagnostics / tests). */
    var evictions = 0
        private set

    /** Loads started (diagnostics / tests: a hit or an in-flight join does not count). */
    var loadsStarted = 0
        private set

    /** The header facts of [uri] (passes through to the reader; the providers memoize). */
    fun info(uri: String): McrawAudioFormat? = reader.info(uri)

    /** The resident PCM of [uri], or null (refreshes its recency). Never blocks on a load. */
    fun peek(uri: String): McrawPcm? = synchronized(lock) { loaded[uri] }

    /**
     * The PCM of [uri]: a completed future when resident, the in-flight load when one
     * is running, else a NEW load on the loader thread. Never blocks.
     */
    fun request(uri: String): CompletableFuture<McrawPcm> {
        val started: CompletableFuture<McrawPcm>
        synchronized(lock) {
            loaded[uri]?.let { return CompletableFuture.completedFuture(it) }
            inFlight[uri]?.let { return it }
            started = CompletableFuture()
            inFlight[uri] = started
            loadsStarted++
        }
        try {
            loader.execute { load(uri, started) }
        } catch (e: RejectedExecutionException) {
            synchronized(lock) { inFlight.remove(uri) }
            started.completeExceptionally(IOException("the MCRAW audio loader is shut down", e))
        }
        return started
    }

    /** Starts [uri]'s load if it is neither resident nor loading. Allocation-free on a hit. */
    fun prefetch(uri: String) {
        synchronized(lock) {
            if (loaded[uri] != null || inFlight.containsKey(uri)) return
        }
        request(uri)
    }

    /** BLOCKING load (export, waveform): waits for the PCM, or throws [IOException]. */
    fun load(uri: String, timeoutMs: Long = LOAD_TIMEOUT_MS): McrawPcm {
        val f = request(uri)
        return try {
            f.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: ExecutionException) {
            val c = e.cause ?: e
            throw if (c is IOException) c else IOException(c.message ?: c.javaClass.simpleName, c)
        } catch (e: TimeoutException) {
            throw IOException("the MCRAW audio load timed out after $timeoutMs ms", e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("interrupted while loading MCRAW audio", e)
        }
    }

    private fun load(uri: String, f: CompletableFuture<McrawPcm>) {
        val pcm = try {
            val fmt = reader.info(uri) ?: throw IOException("the clip has no embedded audio")
            val raw = reader.readAll(uri) ?: throw IOException("the native audio read failed")
            if (raw.size < fmt.channels) throw IOException("the native audio read returned no samples")
            val bytes = raw.size * 2L
            if (bytes > capBytes) {
                throw IOException("its PCM (${bytes / MB} MB) exceeds the ${capBytes / MB} MB audio cache")
            }
            McrawPcm.of(fmt, raw)
        } catch (t: Throwable) {
            synchronized(lock) { inFlight.remove(uri) }
            f.completeExceptionally(if (t is IOException) t else IOException(t.message ?: t.javaClass.simpleName, t))
            return
        }
        synchronized(lock) {
            inFlight.remove(uri)
            insert(uri, pcm)
        }
        f.complete(pcm)
    }

    private fun insert(uri: String, pcm: McrawPcm) {
        loaded.remove(uri)?.let { residentBytes -= it.bytes }
        while (residentBytes + pcm.bytes > capBytes && loaded.isNotEmpty()) {
            val eldest = loaded.entries.first()
            loaded.remove(eldest.key)
            residentBytes -= eldest.value.bytes
            evictions++
        }
        loaded[uri] = pcm
        residentBytes += pcm.bytes
    }

    /** Drops every resident entry (memory pressure / tests). In-flight loads still land. */
    fun clear() {
        synchronized(lock) {
            loaded.clear()
            residentBytes = 0
        }
    }

    companion object {
        private const val MB = 1024L * 1024L

        /** 256 MB: see the class KDoc (MEMORY CAP). */
        const val DEFAULT_CAP_BYTES = 256L * MB

        /** A blocking load that takes longer than this fails the source (silent + warning). */
        const val LOAD_TIMEOUT_MS = 120_000L
    }
}

/**
 * [ExportAudioSources] for MCRAW sources over the shared [McrawPcmCache].
 *
 *  - [probe]: the header's rate/channels (memoized per provider). The header does not
 *    give the audio's LENGTH, so the frame count is [OPEN_ENDED_FRAMES]: the placement
 *    bounds every read, and past the clip's real end the source reads silence (the
 *    PcmBlockSource contract) — the length is never guessed short.
 *  - [open] (export, waveform): BLOCKS until the whole PCM is resident, then reads it
 *    (real [com.ritim.ritimcraw.data.timeline.PcmBlockSource.frameCount]).
 *  - [openRealtime] (preview feeder): never blocks — SILENCE until the background load
 *    lands, then the real samples from the next read on; a failed load THROWS from
 *    read, so the pool marks the source failed (one warning, silent, not retried).
 *  - [prefetch]: starts the load early (memoized format only: no I/O on the caller).
 */
class McrawExportAudioSources(
    private val cache: McrawPcmCache,
    private val uriFor: (String) -> String?,
) : ExportAudioSources {

    private val formats = HashMap<String, McrawAudioFormat?>()

    private fun format(sourceId: String): McrawAudioFormat? = synchronized(formats) {
        if (formats.containsKey(sourceId)) return formats[sourceId]
        val f = uriFor(sourceId)?.let { uri ->
            try {
                cache.info(uri)?.takeIf { it.sampleRateHz > 0 && it.channels > 0 }
            } catch (_: Throwable) {
                null
            }
        }
        formats[sourceId] = f
        f
    }

    override fun probe(sourceId: String): AudioTrackInfo? {
        val f = format(sourceId) ?: return null
        return AudioTrackInfo(f.sampleRateHz, f.channels, OPEN_ENDED_FRAMES)
    }

    override fun open(sourceId: String): ClosablePcmBlockSource {
        val f = format(sourceId) ?: throw IOException("source $sourceId has no embedded MCRAW audio")
        val uri = uriFor(sourceId) ?: throw IOException("source $sourceId has no uri")
        val pcm = cache.load(uri)
        checkFormat(sourceId, f, pcm)
        return LoadedSource(pcm)
    }

    override fun openRealtime(sourceId: String): ClosablePcmBlockSource {
        val f = format(sourceId) ?: throw IOException("source $sourceId has no embedded MCRAW audio")
        val uri = uriFor(sourceId) ?: throw IOException("source $sourceId has no uri")
        return StreamingSource(sourceId, uri, f)
    }

    override fun prefetch(sourceId: String) {
        synchronized(formats) { formats[sourceId] } ?: return
        val uri = uriFor(sourceId) ?: return
        cache.prefetch(uri)
    }

    /** The cache is process-wide: nothing of this provider's own to release. */
    override fun close() {}

    private fun checkFormat(sourceId: String, f: McrawAudioFormat, pcm: McrawPcm) {
        if (pcm.format != f) {
            throw IOException("source $sourceId: MCRAW audio changed from $f to ${pcm.format}")
        }
    }

    /** The blocking open's source: the resident PCM, real length. */
    private class LoadedSource(private val pcm: McrawPcm) : ClosablePcmBlockSource {
        override val sampleRateHz = pcm.format.sampleRateHz
        override val channels = pcm.format.channels
        override val frameCount = pcm.frameCount
        private val scratch = IntArray(2)
        override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) =
            pcm.read(sourceSampleStart, frames, out, outOffset, scratch)
        override fun close() {}
    }

    /** The real-time open's source: silence until the load lands (see the class KDoc). */
    private inner class StreamingSource(
        private val sourceId: String,
        private val uri: String,
        private val f: McrawAudioFormat,
    ) : ClosablePcmBlockSource {
        override val sampleRateHz = f.sampleRateHz
        override val channels = f.channels
        override val frameCount = OPEN_ENDED_FRAMES
        private val scratch = IntArray(2)
        private var pcm: McrawPcm? = cache.peek(uri)
        private var pending: CompletableFuture<McrawPcm>? = null

        override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
            val p = pcm ?: ready()
            if (p == null) {
                java.util.Arrays.fill(out, outOffset, outOffset + frames * channels, 0f)
                return
            }
            p.read(sourceSampleStart, frames, out, outOffset, scratch)
        }

        private fun ready(): McrawPcm? {
            val fut = pending ?: cache.request(uri).also { pending = it }
            if (!fut.isDone) return null
            pending = null
            val loadedPcm = try {
                fut.get()
            } catch (e: ExecutionException) {
                val c = e.cause ?: e
                throw IOException("the MCRAW audio could not be loaded (${c.message ?: c.javaClass.simpleName})", c)
            }
            checkFormat(sourceId, f, loadedPcm)
            pcm = loadedPcm
            return loadedPcm
        }

        override fun close() {
            pcm = null
            pending = null
        }
    }

    companion object {
        /**
         * The probe's frame count for a clip whose audio length the header does not
         * give: 2^40 frames (~260 days at 48 kHz) — "longer than any placement", far
         * from any Long overflow in the mixer's index math.
         */
        const val OPEN_ENDED_FRAMES = 1L shl 40
    }
}

/**
 * Routes each source to the provider of its CONTAINER TYPE (WP 4.8): [isMcraw] (a
 * header sniff on device) picks [mcraw], everything else goes to [other] (the
 * MediaExtractor + MediaCodec path). The decision is memoized per source; a sniff
 * that throws counts as "not MCRAW". [prefetch] only forwards to a source already
 * routed (never sniffs: it runs on the preview's render thread).
 */
class RoutedExportAudioSources(
    private val isMcraw: (String) -> Boolean,
    private val mcraw: ExportAudioSources,
    private val other: ExportAudioSources,
) : ExportAudioSources {

    private val routes = HashMap<String, Boolean>()

    /** True when [sourceId] goes to the MCRAW provider (sniffs once). */
    fun routesToMcraw(sourceId: String): Boolean = synchronized(routes) {
        routes.getOrPut(sourceId) {
            try {
                isMcraw(sourceId)
            } catch (_: Throwable) {
                false
            }
        }
    }

    private fun route(sourceId: String): ExportAudioSources = if (routesToMcraw(sourceId)) mcraw else other

    override fun probe(sourceId: String): AudioTrackInfo? = route(sourceId).probe(sourceId)

    override fun open(sourceId: String): ClosablePcmBlockSource = route(sourceId).open(sourceId)

    override fun openRealtime(sourceId: String): ClosablePcmBlockSource = route(sourceId).openRealtime(sourceId)

    override fun prefetch(sourceId: String) {
        val known = synchronized(routes) { routes[sourceId] } ?: return
        (if (known) mcraw else other).prefetch(sourceId)
    }

    override fun close() {
        try {
            mcraw.close()
        } finally {
            other.close()
        }
    }
}
