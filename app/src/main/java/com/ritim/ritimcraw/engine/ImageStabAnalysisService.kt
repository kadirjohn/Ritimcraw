package com.ritim.ritimcraw.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import java.util.concurrent.ConcurrentHashMap

/** Why a running analysis stands down (the Paused status carries it). */
enum class ImageStabPause { EXPORT, PLAYBACK, THERMAL }

/** One clip's analysis state (the S5 card's state machine reads this). */
sealed interface ImageStabStatus {
    /** No analysis. [hasPartial]: a checkpoint exists and a run resumes from it. */
    data class Idle(val hasPartial: Boolean = false) : ImageStabStatus
    data object Queued : ImageStabStatus
    data class Running(val done: Long, val total: Long) : ImageStabStatus
    data class Paused(val reason: ImageStabPause, val done: Long, val total: Long) : ImageStabStatus
    data object Done : ImageStabStatus
    data class Failed(val code: Int) : ImageStabStatus
}

/**
 * The pure run/stand-down decision (owner decision 2026-11-23, plan section
 * 6 item 9): the analysis pauses while an export runs or the editor plays,
 * and stops while the device's thermal headroom is high; it resumes from
 * its checkpoint. [headroom] is PowerManager.getThermalHeadroom (1.0 = the
 * throttling threshold); null = unknown = no thermal objection. The
 * thermal limit has hysteresis so a reading hovering at the edge does not
 * flap between runs.
 */
object ImageStabRunPolicy {
    const val THERMAL_PAUSE_AT = 0.85f
    const val THERMAL_RESUME_BELOW = 0.70f

    /** null = run; otherwise the reason to stand down (export > playback > thermal). */
    fun decide(
        exporting: Boolean,
        playing: Boolean,
        headroom: Float?,
        thermalPaused: Boolean,
    ): ImageStabPause? = when {
        exporting -> ImageStabPause.EXPORT
        playing -> ImageStabPause.PLAYBACK
        headroom != null && !headroom.isNaN() &&
            (headroom >= THERMAL_PAUSE_AT || (thermalPaused && headroom >= THERMAL_RESUME_BELOW)) ->
            ImageStabPause.THERMAL
        else -> null
    }
}

/** The live signals the policy reads. */
interface ImageStabSignals {
    fun exporting(): Boolean
    fun playing(): Boolean
    fun thermalHeadroom(): Float?
}

/** The native analysis door, as an interface so the service is JVM-testable. */
interface ImageStabBackend {
    fun jobNew(): Int
    fun jobFree(job: Int)
    fun jobCancel(job: Int)
    fun jobProgress(job: Int): LongArray?

    /** Blocking. 0 Done, 1 Cancelled (checkpoint kept), 2 Failed, 3 I/O failure. */
    fun analyze(fd: Int, finalFile: String, job: Int, threads: Int): Int

    // ---- Push-mode (encoded/MP4 leg, audit item 3-1) ----
    /** Opens a push session on the slot; -1 when busy/bad. */
    fun pushBegin(finalFile: String, expectedFrames: Int, job: Int): Int

    /** Pushes one frame's tight 8-bit luma. 0 ok, 1 cancelled, 2 bad, 3 checkpoint I/O. */
    fun pushFrame(slot: Int, luma: ByteArray, w: Int, h: Int, ptsUs: Long): Int

    /** Re-seeds a resumed session with its last analyzed frame. */
    fun pushSeed(slot: Int, luma: ByteArray, w: Int, h: Int): Int

    /** Closes the session. 0 Done, 1 Cancelled, 2 incomplete, 3 I/O. */
    fun pushEnd(slot: Int): Int
}

internal object NativeImageStabBackend : ImageStabBackend {
    override fun jobNew(): Int = NativeSource.jniImageStabJobNew()
    override fun jobFree(job: Int) = NativeSource.jniImageStabJobFree(job)
    override fun jobCancel(job: Int) = NativeSource.jniImageStabJobCancel(job)
    override fun jobProgress(job: Int): LongArray? = NativeSource.jniImageStabJobProgress(job)
    override fun analyze(fd: Int, finalFile: String, job: Int, threads: Int): Int =
        NativeSource.jniImageStabAnalyze(fd, finalFile, job, threads)

    override fun pushBegin(finalFile: String, expectedFrames: Int, job: Int): Int =
        NativeSource.jniImageStabPushAnalyzeBegin(finalFile, expectedFrames, job)

    override fun pushFrame(slot: Int, luma: ByteArray, w: Int, h: Int, ptsUs: Long): Int =
        NativeSource.jniImageStabPushAnalyzeFrame(slot, luma, w, h, ptsUs)

    override fun pushSeed(slot: Int, luma: ByteArray, w: Int, h: Int): Int =
        NativeSource.jniImageStabPushAnalyzeSeed(slot, luma, w, h)

    override fun pushEnd(slot: Int): Int = NativeSource.jniImageStabPushAnalyzeEnd(slot)
}

/** Opens (and closes) a descriptor on the clip; the native side dup()s it. */
class ImageStabFdSource(val open: () -> Int, val close: (Int) -> Unit)

/**
 * The encoded (MP4) analysis feeder (audit item 3-1): decodes the clip's
 * frames on the ANALYSIS's own thread (a fresh descriptor + a fresh
 * [EncodedSource], never the editor's session), converts each Y plane to
 * the ~640 working luma ([ImageStabYuvLuma.yPlaneToLuma] — no full-frame
 * RGB) and pushes it into the native push-mode session.
 *
 * [open]/[close] run on the analysis coroutine; [frames] is the clip's
 * presentation-order count; [frame] decodes + downsamples one frame
 * (its pts travels with it, so the plan's PTS-based smoothing and the
 * clip handle's frame indexing agree).
 */
class ImageStabEncodedSource(
    private val fdOpener: () -> Int,
    private val sourceFactory: () -> EncodedSource = { EncodedSource(readAhead = false) },
) {
    private var source: EncodedSource? = null
    private var fd: Int = -1

    val frames: Int
        get() = source?.frameCount ?: 0

    /** Opens the clip; null on success, an error message on failure. */
    fun open(): String? {
        val f = fdOpener()
        if (f < 0) return "could not open the clip"
        return try {
            fd = f
            source = sourceFactory().also { it.open(f) }
            if ((source?.frameCount ?: 0) < 2) "the clip has fewer than two frames" else null
        } catch (e: Throwable) {
            close()
            e.message ?: e.javaClass.simpleName
        }
    }

    /**
     * Frame [index]'s tight 8-bit luma + its pts (presentation order —
     * the same index domain the clip handle's resolves use). Null on a
     * decode failure (the caller stops honestly).
     */
    fun frame(index: Int): Frame? {
        val s = source ?: return null
        return try {
            val planes = s.decodePlanesPublic(index) ?: return null
            val yp = planes.y
            val luma = ImageStabYuvLuma.yPlaneToLuma(
                planes.y.buffer,
                planes.width,
                planes.height,
                yp.rowStride,
                yp.pixelStride,
                planes.bitDepth,
            ) ?: return null
            s.recyclePlanesPublic(planes)
            Frame(luma.first, luma.second, luma.third, planes.ptsUs)
        } catch (e: Throwable) {
            null
        }
    }

    /** One frame's analysis payload: the luma, its dims and the frame's pts. */
    class Frame(val luma: ByteArray, val w: Int, val h: Int, val ptsUs: Long)

    fun close() {
        try {
            source?.close()
        } catch (e: Throwable) {
            // best effort
        }
        source = null
        if (fd >= 0) {
            try {
                android.os.ParcelFileDescriptor.adoptFd(fd).close()
            } catch (e: Throwable) {
                // already closed
            }
            fd = -1
        }
    }
}

/**
 * Whole-clip image-stabilization analysis, run in the app's coroutines (no
 * foreground service: plan section 6 item 9). ONE analysis at a time, each
 * using two threads (decode on a native producer thread, tracking on the
 * IO thread that calls in; the result is bit-identical to one thread). It
 * stands down while [ImageStabSignals] say export / playback / thermal,
 * keeps the native checkpoint, and resumes from it. The analysis file is
 * keyed by fingerprint + analysis version ([ImageStabCache]); changing the
 * grade never re-runs it.
 *
 * [request] is the editor's (low priority, pausable); [ensure] is the
 * export pre-stage's (urgent: ignores the policy, because the export
 * itself is what is waiting). The [requestEncoded]/[ensureEncoded] twins
 * feed the analyzer from the DECODER (audit item 3-1, the encoded/MP4
 * leg): the raw push-mode session replaces the fd-based analyze call, the
 * pause/resume/checkpoint contract is identical.
 */
class ImageStabAnalysisService(
    private val cache: ImageStabCache,
    private val backend: ImageStabBackend,
    private val signals: ImageStabSignals,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val pollMs: Long = 500L,
    private val threads: Int = 2,
) : com.ritim.ritimcraw.data.ImageStabCleanup {
    private val statuses = MutableStateFlow<Map<String, ImageStabStatus>>(emptyMap())
    private val runLock = Mutex()
    private val running = ConcurrentHashMap<String, Job>()
    private val userCancelled = ConcurrentHashMap.newKeySet<String>()
    private val deleted = ConcurrentHashMap.newKeySet<String>()

    /** The current state: Done when a complete file exists, else the live status. */
    fun status(fingerprint: String): ImageStabStatus = statuses.value[fingerprint] ?: initial(fingerprint)

    fun statusFlow(fingerprint: String): Flow<ImageStabStatus> =
        statuses.map { it[fingerprint] ?: initial(fingerprint) }.distinctUntilChanged()

    private fun initial(fingerprint: String): ImageStabStatus =
        if (cache.isComplete(fingerprint)) ImageStabStatus.Done
        else ImageStabStatus.Idle(cache.hasPartial(fingerprint))

    private fun set(fingerprint: String, s: ImageStabStatus) {
        statuses.value = statuses.value + (fingerprint to s)
    }

    /**
     * Starts (or joins) the analysis of [fingerprint] in the background and
     * returns immediately. A complete analysis is Done at once.
     */
    fun request(fingerprint: String, fd: ImageStabFdSource): Job? =
        launchRun(fingerprint, Feeder.Raw(fd), urgent = false)

    /** The encoded twin of [request] (audit item 3-1, the MP4 leg). */
    fun requestEncoded(fingerprint: String, src: ImageStabEncodedSource): Job? =
        launchRun(fingerprint, Feeder.Encoded(src), urgent = false)

    /**
     * The export pre-stage: runs (or joins) the analysis ignoring the
     * pause policy and returns true when a complete analysis exists
     * afterwards. False = failed/cancelled (the export must fail loudly).
     */
    suspend fun ensure(fingerprint: String, fd: ImageStabFdSource): Boolean {
        launchRun(fingerprint, Feeder.Raw(fd), urgent = true)?.join()
        return cache.isComplete(fingerprint)
    }

    /** The encoded twin of [ensure] (the export pre-stage's MP4 leg). */
    suspend fun ensureEncoded(fingerprint: String, src: ImageStabEncodedSource): Boolean {
        launchRun(fingerprint, Feeder.Encoded(src), urgent = true)?.join()
        return cache.isComplete(fingerprint)
    }

    /** The two ways frames reach the analyzer (the MCRAW leg's fd vs the encoded decoder). */
    private sealed interface Feeder {
        data class Raw(val fd: ImageStabFdSource) : Feeder
        data class Encoded(val src: ImageStabEncodedSource) : Feeder
    }

    /** User cancel: the native run stops at the next frame and keeps its checkpoint. */
    fun cancel(fingerprint: String) {
        userCancelled.add(fingerprint)
        running[fingerprint]?.cancel(CancellationException("image stabilization analysis cancelled"))
    }

    /**
     * The clip is gone: stop any run of [fingerprint] and make sure none of
     * its files outlive it (a run still stopping would otherwise write one
     * last checkpoint after the delete). Safe when nothing runs.
     */
    override fun forget(fingerprint: String) {
        val job = running[fingerprint]
        if (job != null && job.isActive) {
            deleted.add(fingerprint)
            cancel(fingerprint)
        } else {
            cache.delete(fingerprint)
        }
        set(fingerprint, ImageStabStatus.Idle())
    }

    /** Loads the clip's complete analysis into [handle] through [loader] (engine thread). */
    suspend fun attach(
        handle: Long,
        fingerprint: String,
        loader: suspend (handle: Long, path: String) -> Int,
    ): Boolean {
        if (!cache.isComplete(fingerprint)) return false
        val ok = loader(handle, cache.fileFor(fingerprint).absolutePath) == 0
        if (ok) ImageStabLoads.markLoaded(handle)
        return ok
    }

    /** Suspends until the status of [fingerprint] is terminal (Done / Failed / Idle). */
    suspend fun awaitTerminal(fingerprint: String): ImageStabStatus =
        statusFlow(fingerprint).first {
            it is ImageStabStatus.Done || it is ImageStabStatus.Failed || it is ImageStabStatus.Idle
        }

    /**
     * The path of [fingerprint]'s COMPLETE analysis file, or null when
     * none exists (the export pre-stage's answer after [ensure]: the
     * same cache that ran the analysis owns the name).
     */
    fun analysisPath(fingerprint: String): String? =
        cache.fileFor(fingerprint).takeIf { cache.isComplete(fingerprint) }?.absolutePath

    private fun launchRun(fingerprint: String, feeder: Feeder, urgent: Boolean): Job? {
        if (cache.isComplete(fingerprint)) {
            set(fingerprint, ImageStabStatus.Done)
            return null
        }
        synchronized(running) {
            running[fingerprint]?.let { if (it.isActive) return it }
            userCancelled.remove(fingerprint)
            set(fingerprint, ImageStabStatus.Queued)
            val job = scope.launch {
                try {
                    runLock.withLock { runOne(fingerprint, feeder, urgent) }
                } catch (e: CancellationException) {
                    set(fingerprint, ImageStabStatus.Idle(cache.hasPartial(fingerprint)))
                    throw e
                } finally {
                    running.remove(fingerprint)
                    if (deleted.remove(fingerprint)) cache.delete(fingerprint)
                }
            }
            running[fingerprint] = job
            return job
        }
    }

    private suspend fun runOne(fingerprint: String, feeder: Feeder, urgent: Boolean) {
        lastProgress = 0L to 0L
        when (feeder) {
            is Feeder.Raw -> runOneRaw(fingerprint, feeder.fd, urgent)
            is Feeder.Encoded -> runOneEncoded(fingerprint, feeder.src, urgent)
        }
    }

    private suspend fun runOneRaw(fingerprint: String, src: ImageStabFdSource, urgent: Boolean) {
        var thermalPaused = false
        while (true) {
            while (!urgent) {
                val why = ImageStabRunPolicy.decide(
                    signals.exporting(), signals.playing(), signals.thermalHeadroom(), thermalPaused,
                )
                thermalPaused = why == ImageStabPause.THERMAL
                if (why == null) break
                val p = lastProgress
                set(fingerprint, ImageStabStatus.Paused(why, p.first, p.second))
                delay(pollMs)
            }
            val job = backend.jobNew()
            if (job < 0) {
                set(fingerprint, ImageStabStatus.Failed(CODE_NO_JOB_SLOT))
                return
            }
            val fd = src.open()
            if (fd < 0) {
                backend.jobFree(job)
                set(fingerprint, ImageStabStatus.Failed(CODE_OPEN))
                return
            }
            set(fingerprint, ImageStabStatus.Running(lastProgress.first, lastProgress.second))
            var stoodDown = false
            val result: Int
            try {
                result = coroutineScope {
                    val monitor = launch {
                        while (isActive) {
                            delay(pollMs)
                            backend.jobProgress(job)?.let {
                                lastProgress = it[0] to it[1]
                                set(fingerprint, ImageStabStatus.Running(it[0], it[1]))
                            }
                            if (!urgent && ImageStabRunPolicy.decide(
                                    signals.exporting(), signals.playing(),
                                    signals.thermalHeadroom(), thermalPaused,
                                ) != null
                            ) {
                                stoodDown = true
                                backend.jobCancel(job)
                                return@launch
                            }
                        }
                    }
                    val work = async(ioDispatcher) {
                        backend.analyze(fd, cache.targetPath(fingerprint), job, threads)
                    }
                    try {
                        val r = work.await()
                        monitor.cancel()
                        r
                    } catch (e: CancellationException) {
                        // Native analyze is blocking: ask it to stop, let it
                        // checkpoint, THEN propagate.
                        backend.jobCancel(job)
                        work.join()
                        throw e
                    }
                }
            } finally {
                src.close(fd)
                backend.jobFree(job)
            }
            when (result) {
                0 -> {
                    lastProgress = 0L to 0L
                    set(fingerprint, ImageStabStatus.Done)
                    return
                }
                1 -> {
                    if (stoodDown && !userCancelled.contains(fingerprint)) continue // resume from the checkpoint
                    set(fingerprint, ImageStabStatus.Idle(cache.hasPartial(fingerprint)))
                    return
                }
                else -> {
                    set(fingerprint, ImageStabStatus.Failed(result))
                    return
                }
            }
        }
    }

    /**
     * The encoded leg (audit item 3-1): decode + downscale on the analysis
     * coroutine, push each frame's luma into the native session. The pause
     * gate re-checks between frames (a stand-down stops the FEEDING; the
     * checkpoint keeps what was pushed); a resumed run re-opens the source
     * and pushes the frames after the checkpoint's count.
     */
    private suspend fun runOneEncoded(fingerprint: String, src: ImageStabEncodedSource, urgent: Boolean) {
        var thermalPaused = false
        while (true) {
            while (!urgent) {
                val why = ImageStabRunPolicy.decide(
                    signals.exporting(), signals.playing(), signals.thermalHeadroom(), thermalPaused,
                )
                thermalPaused = why == ImageStabPause.THERMAL
                if (why == null) break
                val p = lastProgress
                set(fingerprint, ImageStabStatus.Paused(why, p.first, p.second))
                delay(pollMs)
            }
            val job = backend.jobNew()
            if (job < 0) {
                set(fingerprint, ImageStabStatus.Failed(CODE_NO_JOB_SLOT))
                return
            }
            val openError = src.open()
            if (openError != null) {
                backend.jobFree(job)
                set(fingerprint, ImageStabStatus.Failed(CODE_OPEN))
                return
            }
            val total = src.frames
            val slot = backend.pushBegin(cache.targetPath(fingerprint), total, job)
            if (slot < 0) {
                src.close()
                backend.jobFree(job)
                set(fingerprint, ImageStabStatus.Failed(CODE_NO_JOB_SLOT))
                return
            }
            // The resumed count (the begin reports it through the progress slot).
            val done = backend.jobProgress(job)?.getOrNull(0) ?: 0L
            set(fingerprint, ImageStabStatus.Running(done, total.toLong()))
            var stoodDown = false
            var failedCode = 0
            try {
                var index = done.toInt()
                if (index > 0) {
                    // Re-seed: the analyzer needs its last analyzed frame.
                    val seedFrame = src.frame(index - 1)
                    if (seedFrame == null || backend.pushSeed(slot, seedFrame.luma, seedFrame.w, seedFrame.h) != 0) {
                        failedCode = CODE_OPEN
                    }
                }
                while (failedCode == 0 && index < total) {
                    if (!urgent) {
                        val why = ImageStabRunPolicy.decide(
                            signals.exporting(), signals.playing(),
                            signals.thermalHeadroom(), thermalPaused,
                        )
                        if (why != null) {
                            stoodDown = true
                            break
                        }
                    }
                    val frame = src.frame(index)
                    if (frame == null) {
                        failedCode = CODE_DECODE
                        break
                    }
                    val r = backend.pushFrame(slot, frame.luma, frame.w, frame.h, frame.ptsUs)
                    if (r == 1) { stoodDown = true; break }
                    if (r != 0) {
                        failedCode = if (r == 3) CODE_IO else CODE_DECODE
                        break
                    }
                    ++index
                    if (index % 4 == 0 || index == total) {
                        set(fingerprint, ImageStabStatus.Running(index.toLong(), total.toLong()))
                    }
                    yield()
                }
            } catch (e: CancellationException) {
                // The coroutine is being cancelled: ask the session to keep
                // its checkpoint, then rethrow (launchRun's catch sets Idle).
                backend.jobCancel(job)
                backend.pushEnd(slot)
                src.close()
                backend.jobFree(job)
                throw e
            }
            // Close the session: 0 writes the final file, 1 keeps the partial.
            val end = if (failedCode != 0) 2 else backend.pushEnd(slot)
            src.close()
            backend.jobFree(job)
            when {
                failedCode != 0 -> {
                    set(fingerprint, ImageStabStatus.Failed(failedCode))
                    return
                }
                end == 0 -> {
                    lastProgress = 0L to 0L
                    set(fingerprint, ImageStabStatus.Done)
                    return
                }
                end == 1 && stoodDown && !userCancelled.contains(fingerprint) ->
                    continue  // resume from the checkpoint
                end == 1 -> {
                    set(fingerprint, ImageStabStatus.Idle(cache.hasPartial(fingerprint)))
                    return
                }
                else -> {
                    set(fingerprint, ImageStabStatus.Failed(if (end == 3) CODE_IO else end))
                    return
                }
            }
        }
    }

    @Volatile private var lastProgress: Pair<Long, Long> = 0L to 0L

    companion object {
        const val CODE_NO_JOB_SLOT = 100
        const val CODE_OPEN = 101
        const val CODE_DECODE = 102
        const val CODE_IO = 103
    }
}
