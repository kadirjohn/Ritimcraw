package com.ritim.ritimcraw.ui.timeline.playback

import com.ritim.ritimcraw.data.timeline.PcmBlockSource
import com.ritim.ritimcraw.data.timeline.RetimeAudioCache
import com.ritim.ritimcraw.export.ExportAudioSources
import com.ritim.ritimcraw.export.PcmSourcePool
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The timeline's real-time preview audio (WP 4.4, docs/PREVIEW_AUDIO.md): ONE feeder
 * thread renders the shared timeline mix ([PreviewMix]: every audio-track clip — a
 * video's linked sound and independent audio clips alike; stills are silent) into ONE
 * sink ([PreviewPcmSink] = one `AudioTrack`, MODE_STREAM, float stereo 48 kHz), and the
 * transport's [clock] follows that sink.
 *
 * Main-thread API ([prepare] / [play] / [pause] / [stop] / [onRouteChanged] / [release]);
 * every decoder, mixer and sink call happens on the feeder thread, in command order. The
 * clock moves on the main thread FIRST (a new generation per start), then the command
 * carries that generation to the feeder, so a late epoch from an older start can never
 * steer the picture.
 *
 * [sources] is created lazily ON the feeder thread (probing does I/O) and lives as long
 * as the engine, with one bounded [PcmSourcePool] (at most [maxOpenDecoders] decoders,
 * the export's pool): decoders stay warm across project rebuilds; a source that failed
 * once stays silent (one warning) until the screen is reopened. [onFeederThread] runs
 * first on the feeder thread (the device build raises it to THREAD_PRIORITY_AUDIO).
 */
class PreviewAudioEngine(
    private val sources: () -> ExportAudioSources,
    private val newSink: () -> PreviewPcmSink?,
    val clock: TransportClock = TransportClock(),
    private val log: (String) -> Unit = {},
    private val onFeederThread: () -> Unit = {},
    private val maxOpenDecoders: Int = 3,
    private val nanoTime: () -> Long = System::nanoTime,
    /** WP 4.3: the project's retimed-audio cache (created on the feeder thread); null = none. */
    private val retimeCache: () -> RetimeAudioCache? = { null },
) {

    private val preparing = MutableStateFlow(false)

    /** WP 4.3: true while a retimed clip's audio is still rendering (the "preparing audio" badge). */
    val preparingAudio: StateFlow<Boolean> = preparing.asStateFlow()

    private val commands = LinkedBlockingQueue<Command>()
    private val threadStarted = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    /** Builds the mix for [input] ahead of the first play (probing happens off the main thread). */
    fun prepare(input: PreviewMixInput) = post(Command.Prepare(input))

    /**
     * Starts playback at [fromUs] (µs on the project timeline) with the mix of [input].
     * [audible] false (audio focus denied) = the clock runs on the wall clock, no sound.
     */
    fun play(fromUs: Long, input: PreviewMixInput, audible: Boolean = true) {
        if (released.get()) return
        clock.seek(fromUs)
        clock.start()
        post(Command.Start(clock.generation, fromUs, input, audible))
    }

    fun pause() {
        clock.pause()
        post(Command.Pause)
    }

    /** The movie's end: silence now, nothing queued. */
    fun stop() {
        clock.pause()
        post(Command.Stop)
    }

    /** An output device came or went: a new sink, the same position (and play state). */
    fun onRouteChanged() {
        if (released.get()) return
        if (clock.isRunning) {
            val pos = clock.positionUs()
            clock.seek(pos) // a new generation: the picture holds until the new sink plays
            post(Command.Rebuild(clock.generation, pos))
        } else {
            post(Command.Rebuild(null, 0L))
        }
    }

    /** Exactly-once teardown (sink, decoders, provider, thread). */
    fun release() {
        if (released.compareAndSet(false, true)) {
            clock.pause()
            if (threadStarted.get()) commands.add(Command.Release)
        }
    }

    private fun post(cmd: Command) {
        if (released.get()) return
        if (threadStarted.compareAndSet(false, true)) {
            Thread({ loop() }, "ritimcraw-preview-audio").apply { isDaemon = true }.start()
        }
        commands.add(cmd)
    }

    private fun loop() {
        try {
            onFeederThread()
        } catch (_: Throwable) {
        }
        val feeder = Feeder()
        try {
            var wait = PreviewFeederCore.IDLE_WAIT_MS
            while (true) {
                var cmd = commands.poll(wait, TimeUnit.MILLISECONDS)
                while (cmd != null) {
                    if (cmd is Command.Release) return
                    feeder.handle(cmd)
                    cmd = commands.poll()
                }
                wait = feeder.step()
            }
        } catch (t: Throwable) {
            log("preview audio: the feeder stopped (${t.message ?: t.javaClass.simpleName}) — wall clock from here")
            clock.onAudioUnavailable(clock.generation, nanoTime())
        } finally {
            feeder.close()
        }
    }

    /** Feeder-thread state: the provider, the pool, the current mix and the core. */
    private inner class Feeder {
        private val core = PreviewFeederCore(newSink, clock, nanoTime, log)
        private var provider: ExportAudioSources? = null
        private var pool: PcmSourcePool? = null
        private var input: PreviewMixInput? = null
        private var mix: PreviewMix? = null
        private val reportedMissing = HashSet<String>()
        private var retime: RetimeAudioCache? = null

        /** [sid] on a fresh provider, both closed by the retime cache after its render. */
        private fun openOwned(sid: String): PcmBlockSource? {
            val prov = try { sources() } catch (_: Throwable) { return null }
            val src = try { prov.open(sid) } catch (_: Throwable) {
                runCatching { prov.close() }
                return null
            }
            return object : PcmBlockSource by src, AutoCloseable {
                override fun close() {
                    runCatching { src.close() }
                    runCatching { prov.close() }
                }
            }
        }

        fun handle(cmd: Command) {
            when (cmd) {
                is Command.Prepare -> ensureMix(cmd.input)
                is Command.Start -> {
                    ensureMix(cmd.input)
                    if (cmd.audible) {
                        core.start(cmd.generation, cmd.fromUs)
                    } else {
                        core.stop()
                        clock.onAudioUnavailable(cmd.generation, nanoTime())
                    }
                }
                Command.Pause -> core.pause()
                Command.Stop -> core.stop()
                is Command.Rebuild -> {
                    core.rebuildSink()
                    if (cmd.generation != null) core.start(cmd.generation, cmd.fromUs)
                }
                Command.Release -> Unit
            }
        }

        fun step(): Long {
            val wait = core.step()
            val prep = mix?.preparingAudio == true
            if (preparing.value != prep) preparing.value = prep
            mix?.missingClips?.let { missing ->
                if (missing.size > reportedMissing.size) {
                    for (id in missing) if (reportedMissing.add(id)) log("preview audio: clip $id has no readable source — silent")
                }
            }
            return wait
        }

        private fun ensureMix(next: PreviewMixInput) {
            if (mix != null && next == input) return
            val built = try {
                val prov = provider ?: sources().also { provider = it }
                val p = pool ?: PcmSourcePool(
                    maxOpen = maxOpenDecoders,
                    probe = { prov.probe(it) },
                    // WP 4.8: the real-time open — a whole-PCM source (MCRAW) never blocks
                    // this thread: silent until its background load lands, then audible.
                    factory = { prov.openRealtime(it) },
                    onWarning = log,
                ).also { pool = it }
                PreviewMix.build(
                    next, { prov.probe(it) }, p, prefetch = { prov.prefetch(it) },
                    retime = retime ?: retimeCache().also { retime = it },
                    // A retime render opens its own provider + decoder (closed together after).
                    openForRetime = { sid -> openOwned(sid) },
                )
            } catch (t: Throwable) {
                log("preview audio: the mix could not be built (${t.message ?: t.javaClass.simpleName}) — silent")
                null
            }
            input = next
            mix = built
            core.mix = built
            built?.warnings?.forEach { log("preview audio: $it") }
        }

        fun close() {
            core.release()
            try {
                pool?.close()
            } catch (_: Throwable) {
            }
            try {
                provider?.close()
            } catch (_: Throwable) {
            }
        }
    }

    private sealed class Command {
        class Prepare(val input: PreviewMixInput) : Command()
        class Start(val generation: Int, val fromUs: Long, val input: PreviewMixInput, val audible: Boolean) : Command()
        object Pause : Command()
        object Stop : Command()
        class Rebuild(val generation: Int?, val fromUs: Long) : Command()
        object Release : Command()
    }
}
