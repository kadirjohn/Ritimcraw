package com.ritim.ritimcraw.ui.timeline.playback

import com.ritim.ritimcraw.data.timeline.PcmTime
import java.util.concurrent.atomic.AtomicLong

/**
 * The preview's ONE audio output (WP 4.4): interleaved stereo float32 at the mix rate.
 * The device implementation is [AudioTrackPreviewSink] (`AudioTrack`, MODE_STREAM); host
 * tests use fakes. Every call except the [SinkClockSource] getters comes from the feeder
 * thread.
 */
interface PreviewPcmSink : SinkClockSource {

    /** The device buffer in frames (what one priming fill holds). */
    val bufferFrames: Int

    /**
     * NON-BLOCKING write of [frames] frames from [interleaved] starting at frame
     * [offsetFrames]: the frames accepted (0 = buffer full), < 0 = the sink is dead.
     */
    fun write(interleaved: FloatArray, offsetFrames: Int, frames: Int): Int

    fun play()

    /** Stops output; keeps the position and the queued frames. */
    fun pause()

    /** Drops the queued frames (only while paused). */
    fun flush()

    /** Releases the device. Exactly-once; the clock getters answer "nothing" afterwards. */
    fun release()

    /** The device's underrun count since creation (AudioTrack.getUnderrunCount). */
    fun underrunCount(): Int
}

/** The mix the feeder renders: the shared timeline mixer in the device build ([PreviewMix]), a fake in tests. */
interface PreviewMixSource {
    val mixRateHz: Int

    /** One past the last mix sample of the movie (AudioMixPlan.totalMixSamples). */
    val endSample: Long

    /** False when no clip is placed (a silent project): the transport runs on the wall clock. */
    val hasAudio: Boolean

    /** Forgets voices + limiter state: the next render starts clean (a seek's limiter reset). */
    fun reset()

    /** Renders [frames] stereo frames from mix sample [startSample] into [out] (offset 0). Allocation-free. */
    fun render(startSample: Long, frames: Int, out: FloatArray)
}

/**
 * The feeder's state machine (WP 4.4, docs/PREVIEW_AUDIO.md §4-5) — host-tested, NOT
 * thread-safe: every call arrives on the feeder thread ([PreviewAudioEngine]).
 *
 *  - [start] (play, resume, seek, route rebuild): pause + FLUSH the sink (old samples
 *    go away), reset the mixer (limiter re-primed), position the render cursor at the
 *    start sample, enter PRIMING. No mix / no placed clip / no device → UNAVAILABLE and
 *    the clock is told to run on the wall clock.
 *  - [step]: write blocks NON-BLOCKING until the device buffer is full. PRIMING ends when
 *    the buffer is full (or the movie's audio ends): `play()`, and the [AudioEpoch] goes
 *    to the clock. PLAYING keeps the buffer topped up, counts device underruns, and
 *    detects a STALLED sink (queued frames, head not moving for [stallNanos]) → release
 *    + UNAVAILABLE (the picture continues on the wall clock). Returns how long the
 *    caller may wait before the next step.
 *  - [pause]: sink pause, queued frames kept (the next start flushes them anyway).
 *  - [stop] (movie end): pause + flush. [rebuildSink] (route change): release; the next
 *    start opens a fresh sink. [release]: exactly-once teardown.
 *
 * Render blocks are [blockFrames] (512 = 10.7 ms @ 48 kHz) into ONE preallocated buffer;
 * a partially accepted block is finished before the next one renders (no frame is
 * rendered twice or dropped).
 */
class PreviewFeederCore(
    private val newSink: () -> PreviewPcmSink?,
    private val clock: ClockLink,
    private val nanoTime: () -> Long,
    private val log: (String) -> Unit = {},
    val blockFrames: Int = BLOCK_FRAMES,
    private val stallNanos: Long = STALL_NANOS,
) {
    enum class State { IDLE, PRIMING, PLAYING, PAUSED, UNAVAILABLE }

    var state = State.IDLE
        private set

    /** The mix the next [start] renders (the engine swaps it when the project changes). */
    var mix: PreviewMixSource? = null

    /** Underruns reported by the device(s) over this feeder's life (also logged). */
    var underruns = 0L
        private set

    private val buf = FloatArray(blockFrames * 2)
    private var sink: PreviewPcmSink? = null
    private var released = false

    private var generation = 0
    private var originSample = 0L
    private var nextSample = 0L
    private var pendingOffset = 0
    private var pendingFrames = 0
    private var written = AtomicLong(0L)
    private var lastHead = 0L
    private var lastHeadMoveNanos = 0L
    private var baseFrames = 0L
    private var lastUnderrunCount = 0

    /** (Re-)starts the audio of transport [generation] at [fromUs] (µs on the project timeline). */
    fun start(generation: Int, fromUs: Long) {
        if (released) return
        this.generation = generation
        val m = mix
        if (m == null || !m.hasAudio) {
            idleSink()
            unavailable(if (m == null) "no mix" else null)
            return
        }
        val s = sink ?: openSink() ?: run {
            unavailable("no audio output device — the preview runs on the wall clock")
            return
        }
        s.pause()
        s.flush()
        m.reset()
        originSample = PcmTime.sampleIndexAtOrAfterUs(fromUs.coerceAtLeast(0L), m.mixRateHz)
        nextSample = originSample
        pendingOffset = 0
        pendingFrames = 0
        written = AtomicLong(0L)
        state = State.PRIMING
    }

    fun pause() {
        if (state == State.PRIMING || state == State.PLAYING) {
            sink?.pause()
            state = State.PAUSED
        }
    }

    /** The movie's end (or a hard stop): silence now, nothing queued. */
    fun stop() {
        idleSink()
        state = State.IDLE
    }

    /** Route change: drop the device; the next [start] opens a sink on the new route. */
    fun rebuildSink() {
        releaseSink()
        if (state != State.UNAVAILABLE) state = State.IDLE
    }

    fun release() {
        if (released) return
        released = true
        releaseSink()
        state = State.IDLE
    }

    /** One feeding pass; returns the milliseconds the caller may wait before the next. */
    fun step(): Long {
        if (state != State.PRIMING && state != State.PLAYING) return IDLE_WAIT_MS
        val s = sink ?: return IDLE_WAIT_MS
        val m = mix ?: return IDLE_WAIT_MS
        var full = false
        while (true) {
            if (pendingFrames == 0) {
                if (nextSample >= m.endSample) break
                val n = minOf(blockFrames.toLong(), m.endSample - nextSample).toInt()
                m.render(nextSample, n, buf)
                pendingOffset = 0
                pendingFrames = n
                nextSample += n
            }
            val w = s.write(buf, pendingOffset, pendingFrames)
            if (w < 0) {
                log("preview audio: the sink write failed — releasing it, wall clock from here")
                releaseSink()
                unavailable(null)
                return IDLE_WAIT_MS
            }
            if (w == 0) {
                full = true
                break
            }
            pendingOffset += w
            pendingFrames -= w
            written.addAndGet(w.toLong())
        }
        val now = nanoTime()
        val atEnd = pendingFrames == 0 && nextSample >= m.endSample
        if (state == State.PRIMING) {
            if (full || atEnd) {
                baseFrames = s.headPositionFrames()
                s.play()
                state = State.PLAYING
                lastHead = baseFrames
                lastHeadMoveNanos = now
                clock.onEpochStarted(
                    AudioEpoch(generation, originSample, baseFrames, now, m.mixRateHz, s, written),
                )
            }
        } else {
            val head = s.headPositionFrames()
            if (head != lastHead) {
                lastHead = head
                lastHeadMoveNanos = now
            } else if (head - baseFrames < written.get() && now - lastHeadMoveNanos > stallNanos) {
                log("preview audio: the sink stalled (${(now - lastHeadMoveNanos) / 1_000_000} ms without progress) — wall clock from here")
                releaseSink()
                unavailable(null)
                return IDLE_WAIT_MS
            }
            val u = s.underrunCount()
            if (u > lastUnderrunCount) {
                underruns += (u - lastUnderrunCount).toLong()
                log("preview audio: underrun (+${u - lastUnderrunCount}, total $underruns)")
            }
            lastUnderrunCount = u
        }
        return when {
            atEnd -> END_WAIT_MS
            full -> FULL_WAIT_MS
            else -> 0L
        }
    }

    private fun openSink(): PreviewPcmSink? {
        val s = try {
            newSink()
        } catch (t: Throwable) {
            log("preview audio: opening the sink failed (${t.message ?: t.javaClass.simpleName})")
            null
        }
        sink = s
        lastUnderrunCount = 0
        return s
    }

    private fun idleSink() {
        sink?.let {
            it.pause()
            it.flush()
        }
    }

    private fun releaseSink() {
        val s = sink ?: return
        sink = null
        try {
            s.release()
        } catch (_: Throwable) {
        }
    }

    private fun unavailable(why: String?) {
        if (why != null) log("preview audio: $why")
        state = State.UNAVAILABLE
        clock.onAudioUnavailable(generation, nanoTime())
    }

    companion object {
        /** 512 frames = 10.7 ms at 48 kHz: small enough that a command lands between blocks. */
        const val BLOCK_FRAMES = 512

        /** The device buffer is full: about half a block's duration before trying again. */
        const val FULL_WAIT_MS = 5L

        /** Everything up to the movie's end is queued. */
        const val END_WAIT_MS = 20L

        /** Nothing to feed (the engine parks on its command queue). */
        const val IDLE_WAIT_MS = 100L

        /** Queued frames + a head that does not move for this long = a stalled device. */
        const val STALL_NANOS = 750_000_000L
    }
}
