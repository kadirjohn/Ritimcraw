package com.ritim.ritimcraw.ui.timeline.playback

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack

/**
 * The preview's ONE device output (WP 4.4): `AudioTrack`, MODE_STREAM, PCM float, stereo,
 * at the mix rate. A THIN adapter — every decision lives in the host-tested
 * [PreviewFeederCore] / [TransportClock]; framework classes cannot run on the JVM, so
 * this file is compiled, not unit-tested (docs/PREVIEW_AUDIO.md §9: device checks).
 *
 * BUFFER (docs/PREVIEW_AUDIO.md §5): `max(2 × getMinBufferSize, 100 ms)` — 4800 frames
 * at 48 kHz unless the device minimum is larger. Latency is invisible to A/V sync (the
 * clock reads what the device PRESENTS, `getTimestamp`) and to pause/seek (pause stops
 * at once, a seek flushes), so the buffer is sized for underrun safety on the shared
 * render thread: 100 ms rides through a MediaCodec seek / decoder open at a clip
 * boundary (tens of ms) while keeping play-start priming short. No
 * PERFORMANCE_MODE_LOW_LATENCY: it would shrink the buffer we want.
 *
 * Writes are NON-BLOCKING (the feeder paces itself and stays responsive to commands).
 * [release] is exactly-once; the clock getters (main thread) answer "nothing" afterwards.
 */
class AudioTrackPreviewSink private constructor(
    private val track: AudioTrack,
    override val bufferFrames: Int,
) : PreviewPcmSink {

    @Volatile private var released = false
    private val stamp = AudioTimestamp()

    // playbackHeadPosition is an unsigned 32-bit counter: widen it (wraps after ~24.8 h at 48 kHz).
    private var headHigh = 0L
    private var lastHeadRaw = 0L

    override fun write(interleaved: FloatArray, offsetFrames: Int, frames: Int): Int {
        if (released) return -1
        val n = try {
            track.write(interleaved, offsetFrames * CHANNELS, frames * CHANNELS, AudioTrack.WRITE_NON_BLOCKING)
        } catch (e: Exception) {
            return -1
        }
        return if (n < 0) n else n / CHANNELS
    }

    override fun play() {
        if (!released) runCatching { track.play() }
    }

    override fun pause() {
        if (!released) runCatching { track.pause() }
    }

    override fun flush() {
        if (!released) runCatching { track.flush() }
    }

    override fun release() {
        if (released) return
        released = true
        runCatching { track.pause() }
        runCatching { track.flush() }
        runCatching { track.release() }
    }

    override fun underrunCount(): Int =
        if (released) 0 else runCatching { track.underrunCount }.getOrDefault(0)

    /** Main thread (the clock). */
    override fun readTimestamp(out: SinkTimestamp): Boolean {
        if (released) return false
        val ok = runCatching { track.getTimestamp(stamp) }.getOrDefault(false)
        if (!ok) return false
        out.framePosition = stamp.framePosition
        out.nanoTime = stamp.nanoTime
        return true
    }

    /** Main thread (the clock) AND the feeder (stall check). */
    @Synchronized
    override fun headPositionFrames(): Long {
        if (released) return headHigh + lastHeadRaw
        val raw = runCatching { track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL }.getOrDefault(lastHeadRaw)
        if (raw < lastHeadRaw && lastHeadRaw - raw > 0x8000_0000L) headHigh += 0x1_0000_0000L
        lastHeadRaw = raw
        return headHigh + raw
    }

    companion object {
        const val CHANNELS = 2
        const val TARGET_BUFFER_MS = 100

        /** Opens the sink, or null when the device cannot play float stereo at [sampleRateHz] (no output / unsupported). */
        fun open(sampleRateHz: Int): AudioTrackPreviewSink? {
            val mask = AudioFormat.CHANNEL_OUT_STEREO
            val enc = AudioFormat.ENCODING_PCM_FLOAT
            val minBytes = AudioTrack.getMinBufferSize(sampleRateHz, mask, enc)
            if (minBytes <= 0) return null
            val frameBytes = CHANNELS * 4
            val targetFrames = maxOf(2 * minBytes / frameBytes, sampleRateHz * TARGET_BUFFER_MS / 1000)
            val track = try {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(enc)
                            .setSampleRate(sampleRateHz)
                            .setChannelMask(mask)
                            .build(),
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(targetFrames * frameBytes)
                    .build()
            } catch (e: Exception) {
                return null
            }
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                runCatching { track.release() }
                return null
            }
            // The platform may round the buffer: report what it really holds.
            val frames = runCatching { track.bufferSizeInFrames }.getOrDefault(targetFrames)
            return AudioTrackPreviewSink(track, if (frames > 0) frames else targetFrames)
        }
    }
}
