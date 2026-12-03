package com.ritim.ritimcraw.engine

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.FileDescriptor
import java.nio.ByteBuffer

/** One decoder instance the probe holds open while it counts. */
interface ProbeDecoder {
    /**
     * Configure + start, then feed the clip until the first decoded frame.
     * Returns true on a frame, false on a timeout / no frame. A codec-level
     * refusal throws [ProbeCodecException] with the platform error code.
     */
    fun startUntilFirstFrame(timeoutMs: Long): Boolean

    fun release()
}

/** Makes one fresh decoder per call (the probe's only codec seam). */
fun interface ProbeDecoderFactory {
    fun create(): ProbeDecoder
}

/** A codec refusal; [errorCode] is MediaCodec.CodecException's code (0 = none). */
class ProbeCodecException(val errorCode: Int, message: String?) : Exception(message)

/**
 * WP 0.3 — how many decoders of one stream shape run at once. Opens up to
 * [maxDecoders] decoders, each held started (configured, started and
 * decoded to its first frame) while the next one opens; stops at the first
 * [ERROR_INSUFFICIENT_RESOURCE] (or any other refusal / no frame). All
 * decoders are released before [run] returns. Background-only: it blocks
 * for up to [maxDecoders] x [timeoutMs].
 */
class DecoderConcurrencyProbe(
    private val factory: ProbeDecoderFactory,
    private val maxDecoders: Int = 4,
    private val timeoutMs: Long = 3_000,
) {
    data class Result(val maxConcurrent: Int, val stoppedBy: String)

    fun run(): Result {
        val held = ArrayList<ProbeDecoder>(maxDecoders)
        var stoppedBy = STOP_MAX
        try {
            while (held.size < maxDecoders) {
                val d = try {
                    factory.create()
                } catch (e: ProbeCodecException) {
                    stoppedBy = stopReason(e)
                    break
                } catch (e: Exception) {
                    stoppedBy = STOP_ERROR
                    break
                }
                held += d
                val ok = try {
                    d.startUntilFirstFrame(timeoutMs)
                } catch (e: ProbeCodecException) {
                    stoppedBy = stopReason(e)
                    false
                } catch (e: Exception) {
                    stoppedBy = STOP_ERROR
                    false
                }
                if (!ok) {
                    if (stoppedBy == STOP_MAX) stoppedBy = STOP_NO_FRAME
                    held.removeAt(held.size - 1)
                    runCatching { d.release() }
                    break
                }
            }
            return Result(held.size, stoppedBy)
        } finally {
            held.forEach { runCatching { it.release() } }
        }
    }

    private fun stopReason(e: ProbeCodecException): String =
        if (e.errorCode == ERROR_INSUFFICIENT_RESOURCE) STOP_INSUFFICIENT_RESOURCE else STOP_ERROR

    companion object {
        /** MediaCodec.CodecException.ERROR_INSUFFICIENT_RESOURCE. */
        const val ERROR_INSUFFICIENT_RESOURCE = 1100
        const val STOP_MAX = "max"
        const val STOP_INSUFFICIENT_RESOURCE = "insufficient-resource"
        const val STOP_NO_FRAME = "no-frame"
        const val STOP_ERROR = "error"
    }
}

/**
 * The real clip the probe decodes: its video track format plus the first
 * samples (a keyframe onward), read ONCE so every decoder instance gets the
 * same bytes without re-opening the file.
 */
class MediaCodecProbeClip private constructor(
    val format: MediaFormat,
    val codecName: String,
    val stream: DecoderConcurrency,
    val samples: List<Pair<ByteArray, Long>>,
) {
    companion object {
        private const val MAX_SAMPLES = 30
        private const val MAX_BYTES = 48L * 1024 * 1024

        /** null when the file has no decodable video track. */
        fun read(fd: FileDescriptor): MediaCodecProbeClip? {
            val ex = MediaExtractor()
            try {
                ex.setDataSource(fd)
                val track = (0 until ex.trackCount).firstOrNull {
                    ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
                } ?: return null
                val format = ex.getTrackFormat(track)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
                ex.selectTrack(track)
                val samples = ArrayList<Pair<ByteArray, Long>>()
                var bytes = 0L
                val buf = ByteBuffer.allocate(
                    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(1 shl 20)
                    } else {
                        8 shl 20
                    },
                )
                while (samples.size < MAX_SAMPLES && bytes < MAX_BYTES) {
                    buf.clear()
                    val n = ex.readSampleData(buf, 0)
                    if (n < 0) break
                    val arr = ByteArray(n)
                    buf.get(arr, 0, n)
                    samples += arr to ex.sampleTime
                    bytes += n
                    ex.advance()
                }
                if (samples.isEmpty()) return null
                val codecName = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                    .findDecoderForFormat(stripRate(format)) ?: return null
                val profile = if (format.containsKey(MediaFormat.KEY_PROFILE)) {
                    format.getInteger(MediaFormat.KEY_PROFILE)
                } else {
                    0
                }
                val fps = if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                    runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE) }
                        .getOrElse { format.getFloat(MediaFormat.KEY_FRAME_RATE).toInt() }
                } else {
                    0
                }
                val tenBit = profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                    profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                    profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
                val stream = DecoderConcurrency(
                    mime = mime,
                    profile = profile,
                    width = format.getInteger(MediaFormat.KEY_WIDTH),
                    height = format.getInteger(MediaFormat.KEY_HEIGHT),
                    fps = fps,
                    tenBit = tenBit,
                    maxConcurrent = 0,
                    codecName = codecName,
                )
                return MediaCodecProbeClip(format, codecName, stream, samples)
            } finally {
                ex.release()
            }
        }

        // findDecoderForFormat rejects formats that carry KEY_FRAME_RATE on some API levels.
        private fun stripRate(f: MediaFormat): MediaFormat {
            val copy = MediaFormat(f)
            copy.removeKey(MediaFormat.KEY_FRAME_RATE)
            return copy
        }
    }
}

/** ByteBuffer-output MediaCodec decoders for [clip] (no surface: no display resources). */
class MediaCodecProbeFactory(private val clip: MediaCodecProbeClip) : ProbeDecoderFactory {
    override fun create(): ProbeDecoder {
        val codec = try {
            MediaCodec.createByCodecName(clip.codecName)
        } catch (e: MediaCodec.CodecException) {
            throw ProbeCodecException(e.errorCode, e.message)
        }
        return MediaCodecProbeDecoder(codec, clip)
    }
}

private class MediaCodecProbeDecoder(
    private val codec: MediaCodec,
    private val clip: MediaCodecProbeClip,
) : ProbeDecoder {
    override fun startUntilFirstFrame(timeoutMs: Long): Boolean = try {
        codec.configure(clip.format, null, null, 0)
        codec.start()
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        val info = MediaCodec.BufferInfo()
        var next = 0
        var eosSent = false
        var frame = false
        while (!frame && System.nanoTime() < deadline) {
            if (!eosSent) {
                val inIdx = codec.dequeueInputBuffer(5_000)
                if (inIdx >= 0) {
                    if (next < clip.samples.size) {
                        val (data, pts) = clip.samples[next++]
                        codec.getInputBuffer(inIdx)!!.apply { clear(); put(data) }
                        codec.queueInputBuffer(inIdx, 0, data.size, pts, 0)
                    } else {
                        codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosSent = true
                    }
                }
            }
            val outIdx = codec.dequeueOutputBuffer(info, 5_000)
            if (outIdx >= 0) {
                val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (!isConfig && info.size > 0) frame = true
                val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                codec.releaseOutputBuffer(outIdx, false)
                if (eos && !frame) break
            }
        }
        frame
    } catch (e: MediaCodec.CodecException) {
        throw ProbeCodecException(e.errorCode, e.message)
    }

    override fun release() {
        runCatching { codec.stop() }
        codec.release()
    }
}
