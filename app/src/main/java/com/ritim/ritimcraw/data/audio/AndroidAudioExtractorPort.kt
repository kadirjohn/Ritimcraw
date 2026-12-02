package com.ritim.ritimcraw.data.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Looper
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer

/**
 * The device implementation of [AudioExtractorPort] over `MediaExtractor` /
 * `MediaCodec`. Host tests never call it (they use a fake); it only has to
 * compile, and the owner exercises it on a device (docs/AUDIO_PROBE.md lists
 * what only a device can confirm). Every call refuses to run on the main thread.
 *
 * Handles a plain absolute path, `file://` and `content://` (SAF, MediaStore).
 */
internal class AndroidAudioExtractorPort(context: Context) : AudioExtractorPort {

    private val app = context.applicationContext

    override fun readHeader(uri: String, maxBytes: Int): ByteArray {
        assertNotMain()
        return openStream(uri).use { stream ->
            val buf = ByteArray(maxBytes)
            var n = 0
            while (n < maxBytes) {
                val r = stream.read(buf, n, maxBytes - n)
                if (r < 0) break
                n += r
            }
            if (n == maxBytes) buf else buf.copyOf(n)
        }
    }

    override fun open(uri: String): AudioExtractorSession {
        assertNotMain()
        val u = parse(uri)
        val extractor = MediaExtractor()
        try {
            if (u.scheme == "content") extractor.setDataSource(app, u, null) else extractor.setDataSource(fileOf(u).path)
        } catch (e: SecurityException) {
            extractor.release()
            throw e
        } catch (e: FileNotFoundException) {
            extractor.release()
            throw e
        } catch (e: Exception) {
            // The caller just read this file's header successfully, so a failure here is the parser's refusal.
            extractor.release()
            throw AudioSourceRejectedException("MediaExtractor.setDataSource failed: ${e.message}", e)
        }
        return AndroidAudioExtractorSession(extractor, sizeOf(u))
    }

    private fun sizeOf(u: Uri): Long = try {
        if (u.scheme == "content") {
            app.contentResolver.openAssetFileDescriptor(u, "r")?.use { it.length.takeIf { n -> n >= 0 } ?: -1L } ?: -1L
        } else {
            fileOf(u).let { if (it.exists()) it.length() else -1L }
        }
    } catch (e: SecurityException) {
        throw e
    } catch (e: Exception) {
        -1L
    }

    private fun openStream(uri: String): InputStream {
        val u = parse(uri)
        return if (u.scheme == "content") {
            app.contentResolver.openInputStream(u) ?: throw FileNotFoundException("provider returned no stream for $uri")
        } else {
            FileInputStream(fileOf(u))
        }
    }

    private fun parse(uri: String): Uri = if (uri.startsWith("/")) Uri.fromFile(File(uri)) else Uri.parse(uri)

    private fun fileOf(u: Uri): File = File(u.path ?: throw FileNotFoundException("no path in $u"))

    private fun assertNotMain() {
        check(Looper.myLooper() != Looper.getMainLooper()) { "audio probe IO must not run on the main thread" }
    }
}

/** One opened `MediaExtractor`. */
internal class AndroidAudioExtractorSession(
    private val extractor: MediaExtractor,
    override val sizeBytes: Long,
) : AudioExtractorSession {

    override val trackCount: Int get() = extractor.trackCount

    override val isDrmProtected: Boolean
        get() = try {
            !extractor.psshInfo.isNullOrEmpty()
        } catch (e: Exception) {
            false
        }

    override fun trackFormat(index: Int): AudioTrackFormat {
        val f = extractor.getTrackFormat(index)
        val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
        val kind = when {
            mime.startsWith("audio/") -> AudioTrackKind.AUDIO
            mime.startsWith("video/") -> AudioTrackKind.VIDEO
            else -> AudioTrackKind.OTHER
        }
        return AudioTrackFormat(
            index = index,
            kind = kind,
            mime = mime,
            sampleRateHz = f.int(MediaFormat.KEY_SAMPLE_RATE, 0),
            channels = f.int(MediaFormat.KEY_CHANNEL_COUNT, 0),
            channelMask = f.int(MediaFormat.KEY_CHANNEL_MASK, 0),
            durationUs = f.long(MediaFormat.KEY_DURATION, -1L),
            bitrate = f.int(MediaFormat.KEY_BIT_RATE, -1),
            encoderDelayFrames = f.int(MediaFormat.KEY_ENCODER_DELAY, -1),
            encoderPaddingFrames = f.int(MediaFormat.KEY_ENCODER_PADDING, -1),
            pcmEncoding = f.int(MediaFormat.KEY_PCM_ENCODING, -1),
            language = if (f.containsKey(MediaFormat.KEY_LANGUAGE)) f.getString(MediaFormat.KEY_LANGUAGE) else null,
            isDefault = f.int(MediaFormat.KEY_IS_DEFAULT, 0) != 0,
        )
    }

    override fun selectTrack(index: Int) {
        for (i in 0 until extractor.trackCount) if (i != index) extractor.unselectTrack(i)
        extractor.selectTrack(index)
        extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
    }

    override fun seekToStart() {
        extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
    }

    override fun sampleTimeUs(): Long = extractor.sampleTime

    override fun sampleSize(): Long = extractor.sampleSize

    override fun advance(): Boolean = extractor.advance()

    override fun trialDecode(index: Int, timeoutMs: Long): TrialDecode {
        val format = extractor.getTrackFormat(index)
        val name = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
        } catch (e: Exception) {
            null
        } ?: return TrialDecode.NoDecoder

        selectTrack(index)
        var codec: MediaCodec? = null
        try {
            codec = MediaCodec.createByCodecName(name)
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            val deadline = System.nanoTime() + timeoutMs * 1_000_000L
            var inputDone = false
            while (System.nanoTime() < deadline) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("trial decode cancelled")
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(TRIAL_POLL_US)
                    if (inIdx >= 0) {
                        val buf: ByteBuffer = codec.getInputBuffer(inIdx) ?: return TrialDecode.Failed("no input buffer")
                        if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) return TrialDecode.Encrypted
                        val n = extractor.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, TRIAL_POLL_US)
                if (outIdx >= 0) {
                    val out = codec.getOutputFormat(outIdx)
                    val produced = info.size > 0
                    codec.releaseOutputBuffer(outIdx, false)
                    if (produced) {
                        return TrialDecode.Decoded(
                            sampleRateHz = out.int(MediaFormat.KEY_SAMPLE_RATE, 0),
                            channels = out.int(MediaFormat.KEY_CHANNEL_COUNT, 0),
                            channelMask = out.int(MediaFormat.KEY_CHANNEL_MASK, 0),
                        )
                    }
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return TrialDecode.Failed("decoder produced no PCM")
                }
            }
            return TrialDecode.Failed("no decoded output within ${timeoutMs}ms")
        } catch (e: MediaCodec.CodecException) {
            return TrialDecode.Failed("codec error: ${e.diagnosticInfo}")
        } catch (e: IllegalStateException) {
            return TrialDecode.Failed("codec state: ${e.message}")
        } catch (e: IllegalArgumentException) {
            return TrialDecode.Failed("codec rejected the format: ${e.message}")
        } catch (e: IOException) {
            return TrialDecode.NoDecoder
        } finally {
            try { codec?.stop() } catch (_: Exception) { }
            try { codec?.release() } catch (_: Exception) { }
        }
    }

    override fun close() {
        try { extractor.release() } catch (_: Exception) { }
    }

    private fun MediaFormat.int(key: String, default: Int): Int = if (containsKey(key)) getInteger(key) else default

    private fun MediaFormat.long(key: String, default: Long): Long {
        if (!containsKey(key)) return default
        return try {
            getLong(key)
        } catch (e: ClassCastException) {
            getInteger(key).toLong() // some extractors store the duration as an int
        }
    }

    private companion object {
        const val TRIAL_POLL_US = 10_000L
    }
}

/** `MediaCodecList`-backed [CodecAvailability]: any non-encoder codec whose supported types include the MIME. */
internal class AndroidCodecAvailability : CodecAvailability {

    private val decoderTypes: Set<String> by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { !it.isEncoder }
            .flatMap { it.supportedTypes.asList() }
            .map { it.lowercase() }
            .toSet()
    }

    override fun hasDecoder(mime: String): Boolean = mime.lowercase() in decoderTypes
}
