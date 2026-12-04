package com.ritim.ritimcraw.export

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import com.ritim.ritimcraw.data.MediaSignatures
import com.ritim.ritimcraw.data.timeline.PcmTime
import com.ritim.ritimcraw.engine.NativeSource
import java.io.IOException
import java.nio.ByteOrder
import java.util.concurrent.Executors

/**
 * The device half of the timeline's source audio (WP 4.2, docs/AUDIO_EXPORT.md §6) —
 * the ONE provider the export, the real-time preview (WP 4.4) and the waveform
 * (WP 4.5) all construct. WP 4.8: it ROUTES by container type
 * ([RoutedExportAudioSources]): a `.mcraw` (header "MOTION " v3, sniffed once per
 * source) goes to the native whole-clip PCM path ([McrawExportAudioSources] over the
 * process-wide [NativeMcrawAudio.sharedCache]); everything else to the
 * MediaExtractor + MediaCodec decoder ([MediaCodecDecoderAudioSources]).
 *
 * A THIN adapter — every decision (routing, windowing, seek/pre-roll/skip-ahead,
 * pool/LRU, cache cap, load states, failure handling) lives in host-tested code. This
 * file only speaks MediaExtractor / MediaCodec / ContentResolver / the native bridge
 * and CANNOT run on the JVM, so it is compiled, not unit-tested: device verification
 * is listed in the docs.
 *
 * [uriFor] maps a sourceId to its content/file URI (null = unknown source).
 */
class MediaCodecExportAudioSources(
    context: Context,
    uriFor: (String) -> String?,
) : ExportAudioSources by RoutedExportAudioSources(
    isMcraw = { sid -> uriFor(sid)?.let { NativeMcrawAudio.isMcraw(context, it) } == true },
    mcraw = McrawExportAudioSources(NativeMcrawAudio.sharedCache(context), uriFor),
    other = MediaCodecDecoderAudioSources(context, uriFor),
)

/**
 * The native MCRAW audio seam on device (WP 4.8): the header sniff, the process-wide
 * PCM cache and its single loader thread. The reader calls the SAME one-shot fd
 * entries the Library's CinemaDNG export uses (nativeAudioInfoForFd /
 * nativeReadAudioForFd: each opens its own throwaway native Source, the fd is dup'd
 * natively and closed here right after) — no C++ change.
 */
object NativeMcrawAudio {

    @Volatile
    private var cache: McrawPcmCache? = null

    /** The one cache of the process (256 MB cap; loads on the "ritim-mcraw-audio" thread). */
    fun sharedCache(context: Context): McrawPcmCache =
        cache ?: synchronized(this) {
            cache ?: McrawPcmCache(
                reader = NativeMcrawAudioReader(context.applicationContext),
                loader = Executors.newSingleThreadExecutor { r ->
                    Thread(r, "ritim-mcraw-audio").apply { isDaemon = true }
                },
            ).also { cache = it }
        }

    /** True when [uri]'s first 8 bytes are the MCRAW header. Any I/O failure = false. */
    fun isMcraw(context: Context, uri: String): Boolean = try {
        context.contentResolver.openInputStream(Uri.parse(uri))?.use { s ->
            val head = ByteArray(8)
            var n = 0
            while (n < head.size) {
                val r = s.read(head, n, head.size - n)
                if (r < 0) break
                n += r
            }
            MediaSignatures.detect(head.copyOf(n)) == MediaSignatures.Signature.MCRAW
        } ?: false
    } catch (e: Exception) {
        Log.w("ritim-export", "audio source sniff failed for $uri: ${e.message}")
        false
    }
}

/** [McrawAudioReader] over the native one-shot fd entries (thin; device-verified). */
internal class NativeMcrawAudioReader(private val context: Context) : McrawAudioReader {

    override fun info(uri: String): McrawAudioFormat? = withFd(uri) { fd ->
        val a = NativeSource.jniAudioInfoFor(fd)
        if (a == null || a.size < 2 || a[0] <= 0 || a[1] <= 0) null else McrawAudioFormat(a[0], a[1])
    }

    override fun readAll(uri: String): ShortArray? = withFd(uri) { fd -> NativeSource.jniReadAudioFor(fd) }

    private inline fun <T> withFd(uri: String, block: (Int) -> T?): T? {
        if (!NativeSource.nativeAvailable) return null
        val pfd = context.contentResolver.openFileDescriptor(Uri.parse(uri), "r") ?: return null
        return pfd.use { block(it.fd) }
    }
}

/**
 * The MediaExtractor + MediaCodec half (WP 4.2): sources the platform can demux.
 * Sources it cannot read as audio simply have no audio track here: [probe] returns
 * null and the plan skips them honestly.
 */
internal class MediaCodecDecoderAudioSources(
    private val context: Context,
    private val uriFor: (String) -> String?,
) : ExportAudioSources {

    private val probes = HashMap<String, AudioTrackInfo?>()

    override fun probe(sourceId: String): AudioTrackInfo? =
        probes.getOrPut(sourceId) { probeNow(sourceId) }

    private fun probeNow(sourceId: String): AudioTrackInfo? {
        val uri = uriFor(sourceId) ?: return null
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(context, Uri.parse(uri), null)
            val track = audioTrackIndex(ex) ?: return null
            val f = ex.getTrackFormat(track)
            val rate = f.getIntegerOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: return null
            val ch = f.getIntegerOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: return null
            val durationUs = if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) else return null
            if (rate <= 0 || ch <= 0 || durationUs <= 0) return null
            // ceil(duration * rate): a hair long is fine (the decoder ends first -> silence),
            // a hair short would clip the tail.
            val frames = (durationUs * rate + 999_999L) / 1_000_000L
            AudioTrackInfo(rate, ch, frames)
        } catch (e: Exception) {
            Log.w(TAG, "audio probe failed for $sourceId: ${e.message}")
            null
        } finally {
            ex.release()
        }
    }

    override fun open(sourceId: String): ClosablePcmBlockSource {
        val info = probe(sourceId) ?: throw IOException("source $sourceId has no readable audio track")
        val uri = uriFor(sourceId) ?: throw IOException("source $sourceId has no uri")
        val decoder = MediaCodecForwardPcmDecoder(context, Uri.parse(uri), info)
        return DecodedPcmSource(decoder, info.sampleRateHz, info.channels, info.frameCount)
    }

    override fun close() {
        probes.clear()
    }

    private companion object {
        const val TAG = "ritim-export"
    }
}

internal fun audioTrackIndex(ex: MediaExtractor): Int? {
    for (i in 0 until ex.trackCount) {
        val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
        if (mime.startsWith("audio/")) return i
    }
    return null
}

private fun MediaFormat.getIntegerOrNull(key: String): Int? = if (containsKey(key)) getInteger(key) else null

/**
 * MediaExtractor + MediaCodec decoder behind [ForwardPcmDecoder]: sync (polling) mode,
 * 16-bit or float PCM out, converted to normalized interleaved float.
 *
 *  - [seekTo]: `extractor.seekTo(ptsUs(sample), SEEK_TO_PREVIOUS_SYNC)` then `codec.flush()`;
 *    the chunks that follow carry their real PTS-derived indices, so landing before the
 *    target is fine (the source discards what it does not need).
 *  - Chunk start index = `PcmTime.sampleIndexAtOrAfterUs(presentationTimeUs, outRate)` — the
 *    exact inverse of the PTS rule, so a source decoded at 44.1 kHz round-trips.
 *  - The decoder's OUTPUT rate/channels must equal the probe's; otherwise (e.g. HE-AAC
 *    reporting its core rate in the container) the open FAILS and the source is silent with
 *    a warning — never a mis-stretched mix. (Known gap, in the doc.)
 */
internal class MediaCodecForwardPcmDecoder(
    context: Context,
    uri: Uri,
    private val info: AudioTrackInfo,
) : ForwardPcmDecoder {

    private val extractor = MediaExtractor()
    private var codec: MediaCodec? = null
    private val bufferInfo = MediaCodec.BufferInfo()
    private var inputDone = false
    private var outputRate = info.sampleRateHz
    private var outputChannels = info.channels
    private var pcmFloat = false
    private var formatChecked = false

    init {
        try {
            extractor.setDataSource(context, uri, null)
            val track = audioTrackIndex(extractor) ?: throw IOException("no audio track")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: throw IOException("audio track without a mime")
            val c = MediaCodec.createDecoderByType(mime)
            codec = c
            c.configure(format, null, null, 0)
            c.start()
        } catch (e: Throwable) {
            close()
            throw if (e is IOException) e else IOException("audio decoder open failed: ${e.message}", e)
        }
    }

    override fun seekTo(sampleIndex: Long) {
        val c = codec ?: throw IOException("decoder closed")
        extractor.seekTo(PcmTime.ptsUs(sampleIndex.coerceAtLeast(0), info.sampleRateHz), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        c.flush()
        inputDone = false
    }

    override fun nextChunk(): PcmChunk? {
        val c = codec ?: return null
        var idle = 0
        while (true) {
            if (!inputDone) feedInput(c)
            val out = c.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)
            when {
                out == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (++idle > MAX_IDLE_POLLS) throw IOException("audio decoder produced no output")
                }
                out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> readOutputFormat(c.outputFormat)
                out >= 0 -> {
                    idle = 0
                    val eos = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    var chunk: PcmChunk? = null
                    if (bufferInfo.size > 0) {
                        if (!formatChecked) readOutputFormat(c.outputFormat)
                        chunk = toChunk(c.getOutputBuffer(out)!!)
                    }
                    c.releaseOutputBuffer(out, false)
                    if (chunk != null) return chunk
                    if (eos) return null
                }
            }
        }
    }

    private fun feedInput(c: MediaCodec) {
        val idx = c.dequeueInputBuffer(0)
        if (idx < 0) return
        val buf = c.getInputBuffer(idx) ?: return
        val n = extractor.readSampleData(buf, 0)
        if (n < 0) {
            c.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            inputDone = true
        } else {
            c.queueInputBuffer(idx, 0, n, extractor.sampleTime, 0)
            extractor.advance()
        }
    }

    private fun readOutputFormat(f: MediaFormat) {
        outputRate = if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) f.getInteger(MediaFormat.KEY_SAMPLE_RATE) else info.sampleRateHz
        outputChannels = if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else info.channels
        pcmFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
            f.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
        formatChecked = true
        if (outputRate != info.sampleRateHz || outputChannels != info.channels) {
            throw IOException(
                "decoder output ${outputRate} Hz/${outputChannels} ch differs from the container's " +
                    "${info.sampleRateHz} Hz/${info.channels} ch",
            )
        }
    }

    private fun toChunk(buf: java.nio.ByteBuffer): PcmChunk {
        buf.position(bufferInfo.offset)
        buf.limit(bufferInfo.offset + bufferInfo.size)
        buf.order(ByteOrder.nativeOrder())
        val bytesPerSample = if (pcmFloat) 4 else 2
        val frames = bufferInfo.size / (bytesPerSample * outputChannels)
        val data = FloatArray(frames * outputChannels)
        if (pcmFloat) {
            buf.asFloatBuffer().get(data, 0, data.size)
        } else {
            val sb = buf.asShortBuffer()
            for (i in data.indices) data[i] = sb.get(i) / 32768f
        }
        val start = PcmTime.sampleIndexAtOrAfterUs(bufferInfo.presentationTimeUs, outputRate)
        return PcmChunk(start, frames, data)
    }

    override fun close() {
        codec?.let {
            try { it.stop() } catch (_: Throwable) {}
            try { it.release() } catch (_: Throwable) {}
        }
        codec = null
        try { extractor.release() } catch (_: Throwable) {}
    }

    private companion object {
        const val DEQUEUE_TIMEOUT_US = 10_000L
        /** 10 ms polls: ~5 s without any decoder output = stuck, fail the source (not the export). */
        const val MAX_IDLE_POLLS = 500
    }
}
