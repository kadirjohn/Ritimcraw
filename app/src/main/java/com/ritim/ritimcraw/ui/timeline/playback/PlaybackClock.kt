package com.ritim.ritimcraw.ui.timeline.playback

import com.ritim.ritimcraw.data.timeline.PcmTime
import java.util.concurrent.atomic.AtomicLong

/**
 * The timeline transport's clock contract (WP 4.4, docs/PREVIEW_AUDIO.md §3). The
 * playback loop picks every video frame from [positionUs] and the playhead follows it;
 * nothing else in the loop reads the wall clock.
 *
 * Position = microseconds on the PROJECT timeline (0 = output frame 0, the same origin
 * as `TimelinePreviewPlan.ptsUs()` and the export's PTS grid). Main-thread API.
 */
interface PlaybackClock {

    /** The current transport position (µs). Never decreases while running between [seek]s. */
    fun positionUs(): Long

    val isRunning: Boolean

    /** Starts/resumes advancing from the current position. */
    fun start()

    /** Freezes at the current position. */
    fun pause()

    /** Moves to [positionUs]; a running clock keeps running from there. */
    fun seek(positionUs: Long)
}

/**
 * The wall-clock fallback: `anchor + (now − anchorNanos)`. Used when there is no audio
 * to follow (no output device, a project without placed audio, audio focus denied, a
 * stalled sink). [nanoTime] is injectable for host tests (default System.nanoTime).
 */
class MonotonicPlaybackClock(private val nanoTime: () -> Long = System::nanoTime) : PlaybackClock {

    private var anchorUs = 0L
    private var anchorNanos = 0L

    override var isRunning = false
        private set

    override fun positionUs(): Long =
        if (isRunning) anchorUs + (nanoTime() - anchorNanos) / 1000L else anchorUs

    override fun start() {
        if (isRunning) return
        anchorNanos = nanoTime()
        isRunning = true
    }

    override fun pause() {
        if (!isRunning) return
        anchorUs = positionUs()
        isRunning = false
    }

    override fun seek(positionUs: Long) {
        anchorUs = positionUs
        anchorNanos = nanoTime()
    }
}

/** One presentation timestamp of the sink (AudioTrack.getTimestamp): frame [framePosition] was presented at [nanoTime]. */
class SinkTimestamp {
    var framePosition: Long = 0L
    var nanoTime: Long = 0L
}

/**
 * What the clock reads from the audio sink. Both calls may come from the MAIN thread while
 * the feeder thread writes (AudioTrack's getters are safe to call concurrently); after a
 * release they must answer "nothing" (false / the last value) rather than throw.
 */
interface SinkClockSource {
    /** The latest presentation timestamp into [out]; false while the device has none. */
    fun readTimestamp(out: SinkTimestamp): Boolean

    /** Frames the device has consumed since the sink was created (AudioTrack.playbackHeadPosition, widened). */
    fun headPositionFrames(): Long
}

/**
 * One audio start, published by the feeder when it calls `play()` on the primed sink:
 * transport generation [generation], mix sample [originSample] is the first frame written,
 * the sink's frame counter read [baseFrames] at that moment (after the flush — whether
 * the platform resets the counter on flush or not, positions are taken RELATIVE to it),
 * at [startNanos]. [writtenFrames] counts the frames written for this start (the clock
 * never runs past audio that does not exist — an underrun freezes the picture with the
 * sound).
 */
class AudioEpoch(
    val generation: Int,
    val originSample: Long,
    val baseFrames: Long,
    val startNanos: Long,
    val sampleRateHz: Int,
    val source: SinkClockSource,
    val writtenFrames: AtomicLong,
)

/** The feeder → clock seam (called from the feeder thread). */
interface ClockLink {
    /** The audio for [epoch]'s generation is now playing: follow the sink. */
    fun onEpochStarted(epoch: AudioEpoch)

    /** Generation [generation] has no audio to follow (no device, silent project, stall): run on the wall clock from [nowNanos]. */
    fun onAudioUnavailable(generation: Int, nowNanos: Long)
}

/**
 * Pure position math of the audio clock (host-tested).
 */
object AudioClockMath {

    /**
     * Frames presented since [epoch] started, at [nowNanos], extrapolated from one
     * timestamp (frame [tsFrame] presented at [tsNanos]): `(tsFrame − base) +
     * (now − tsNanos)·rate/1e9`, never negative. −1 when the timestamp is STALE — taken
     * before this start (`tsNanos < startNanos`) or below the post-flush base — so a
     * pre-seek timestamp can never jump the picture.
     */
    fun framesFromTimestamp(epoch: AudioEpoch, tsFrame: Long, tsNanos: Long, nowNanos: Long): Long {
        if (tsNanos < epoch.startNanos || tsFrame < epoch.baseFrames) return -1L
        val sinceNs = nowNanos - tsNanos
        val extra = Math.floorDiv(sinceNs * epoch.sampleRateHz, 1_000_000_000L)
        return (tsFrame - epoch.baseFrames + extra).coerceAtLeast(0L)
    }

    /** Frames consumed since [epoch] started from the head position (the fallback; ahead by the output latency). −1 = no progress yet. */
    fun framesFromHead(epoch: AudioEpoch, head: Long): Long =
        if (head > epoch.baseFrames) head - epoch.baseFrames else -1L

    /** The transport position for [frames] presented in [epoch], clamped to what was written (µs, from the sample index — never a running sum). */
    fun positionUs(epoch: AudioEpoch, frames: Long, writtenFrames: Long): Long {
        val f = frames.coerceIn(0L, writtenFrames.coerceAtLeast(0L))
        return PcmTime.ptsUs(epoch.originSample + f, epoch.sampleRateHz)
    }
}

/**
 * The timeline's playback clock (WP 4.4): the AUDIO clock while preview audio plays, the
 * monotonic clock otherwise. docs/PREVIEW_AUDIO.md §3 has the full contract; in short,
 * for the current start (generation):
 *
 *  1. **pending** (the feeder is still priming, no epoch yet): HOLD the start position
 *     — the picture waits for the sound, so both start together. After [graceNanos]
 *     without an epoch the clock runs on the wall clock from there (a hung decoder must
 *     not freeze the preview forever).
 *  2. **audio** (an [AudioEpoch] for this generation): position = origin + frames
 *     presented, from `getTimestamp` extrapolated to now; while no fresh timestamp
 *     exists (the first ~100–300 ms of a start) the head position; while neither has
 *     moved, HOLD at the origin. Always clamped to the frames written.
 *  3. **monotonic** (the feeder reported no audio for this generation — also AFTER an
 *     epoch, when the sink stalls): the wall clock from the position shown when the
 *     report was seen, from `max(anchorNanos, reportNanos)`.
 *
 * The result never decreases within one start (a head-position estimate is ahead of
 * the timestamp by the output latency; when timestamps arrive the picture holds rather
 * than steps back). Generations: every [start]/running [seek] begins a new one; an
 * epoch or report for an older generation is ignored.
 *
 * Threading: [start]/[pause]/[seek]/[positionUs] on the main thread; the [ClockLink]
 * callbacks on the feeder thread (volatile hand-over).
 */
class TransportClock(
    private val nanoTime: () -> Long = System::nanoTime,
    private val graceNanos: Long = DEFAULT_GRACE_NANOS,
) : PlaybackClock, ClockLink {

    private var anchorUs = 0L
    private var anchorNanos = 0L
    private var lastUs = 0L
    private val ts = SinkTimestamp()
    private var monoGeneration = -1
    private var monoBaseUs = 0L
    private var monoBaseNanos = 0L

    /** The current start's generation (main-thread writes; the engine hands it to the feeder). */
    var generation = 0
        private set

    @Volatile private var epoch: AudioEpoch? = null
    @Volatile private var unavailableGeneration = -1
    @Volatile private var unavailableNanos = 0L

    override var isRunning = false
        private set

    /** How the current position is being derived (diagnostics / tests). */
    enum class Mode { PAUSED, PENDING, AUDIO, MONOTONIC }

    val mode: Mode
        get() = when {
            !isRunning -> Mode.PAUSED
            unavailableGeneration == generation -> Mode.MONOTONIC
            epoch?.generation == generation -> Mode.AUDIO
            else -> Mode.PENDING
        }

    override fun positionUs(): Long {
        if (!isRunning) return anchorUs
        val now = nanoTime()
        val e = epoch
        val raw = when {
            // A report beats an epoch of the same generation (a stalled sink reports
            // AFTER its epoch): continue on the wall clock from where the picture is.
            unavailableGeneration == generation -> {
                if (monoGeneration != generation) {
                    monoGeneration = generation
                    monoBaseUs = lastUs
                    monoBaseNanos = maxOf(anchorNanos, unavailableNanos)
                }
                monoBaseUs + (now - monoBaseNanos).coerceAtLeast(0L) / 1000L
            }
            e != null && e.generation == generation -> audioPositionUs(e, now)
            else -> {
                val waited = now - anchorNanos
                if (waited < graceNanos) anchorUs else anchorUs + (waited - graceNanos) / 1000L
            }
        }
        if (raw > lastUs) lastUs = raw
        return lastUs
    }

    private fun audioPositionUs(e: AudioEpoch, now: Long): Long {
        val written = e.writtenFrames.get()
        var frames = -1L
        val haveTs = try {
            e.source.readTimestamp(ts)
        } catch (_: Throwable) {
            false
        }
        if (haveTs) frames = AudioClockMath.framesFromTimestamp(e, ts.framePosition, ts.nanoTime, now)
        if (frames < 0L) {
            val head = try {
                e.source.headPositionFrames()
            } catch (_: Throwable) {
                e.baseFrames
            }
            frames = AudioClockMath.framesFromHead(e, head)
        }
        if (frames < 0L) frames = 0L // nothing presented yet: hold at the origin
        return AudioClockMath.positionUs(e, frames, written)
    }

    override fun start() {
        if (isRunning) return
        isRunning = true
        newGeneration()
    }

    override fun pause() {
        if (!isRunning) return
        anchorUs = positionUs()
        isRunning = false
    }

    override fun seek(positionUs: Long) {
        anchorUs = positionUs
        lastUs = positionUs
        if (isRunning) newGeneration()
    }

    private fun newGeneration() {
        generation++
        anchorNanos = nanoTime()
        lastUs = anchorUs
    }

    override fun onEpochStarted(epoch: AudioEpoch) {
        this.epoch = epoch
    }

    override fun onAudioUnavailable(generation: Int, nowNanos: Long) {
        // nanos BEFORE the generation: a reader that sees the generation sees its nanos.
        unavailableNanos = nowNanos
        unavailableGeneration = generation
    }

    companion object {
        /** How long a start may wait for its audio before the picture runs on the wall clock. */
        const val DEFAULT_GRACE_NANOS = 500_000_000L
    }
}
