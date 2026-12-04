package com.ritim.ritimcraw.export

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * WP 0.4 — the Android edge of [EncoderTrialProbe]: MediaCodecList
 * candidates, a buffer-input MediaCodec encoder, MediaMuxer (MP4) and a
 * MediaExtractor + decoder decode-back. Device-gated (no JVM test loads
 * it); every decision on top of it is pure and JVM-tested.
 *
 * Surface (GL) input is not wired here: the probe answers SURFACE intents
 * with a non-transient CONFIGURE fail before this class is asked.
 */
class AndroidTrialCodecs(private val cacheDir: File) : CodecFactory {

    override fun candidates(intent: TrialIntent): List<String> = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && !it.isAlias && it.supportedTypes.any { t -> t.equals(intent.mime, ignoreCase = true) } }
            .sortedBy { if (it.isHardwareAccelerated) 0 else 1 } // stable: list order within each group
            .map { it.name }
    }.getOrDefault(emptyList())

    override fun encoder(codecName: String): TrialEncoder = BufferEncoder(MediaCodec.createByCodecName(codecName))

    override fun tempFile(): File {
        val dir = File(cacheDir, "encoder-trial").also { it.mkdirs() }
        return File.createTempFile("trial", ".mp4", dir)
    }

    override fun mux(file: File, stream: EncodedStream) {
        val format = (stream.format as AndroidFormat).format
        val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val track = muxer.addTrack(format)
            muxer.start()
            val info = MediaCodec.BufferInfo()
            for (s in stream.samples) {
                info.set(0, s.bytes.size, s.ptsUs, if (s.keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                muxer.writeSampleData(track, ByteBuffer.wrap(s.bytes), info)
            }
            muxer.stop()
        } finally {
            muxer.release()
        }
    }

    override fun decodeBack(file: File, intent: TrialIntent): DecodedTrial {
        val ex = MediaExtractor()
        var dec: MediaCodec? = null
        try {
            ex.setDataSource(file.path)
            val track = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: error("muxed file has no video track")
            ex.selectTrack(track)
            val trackFormat = ex.getTrackFormat(track)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME)!!
            var d = MediaCodec.createDecoderByType(mime)
            dec = d
            // A 10-bit ask decodes to 16-bit words when the decoder can (else its default; the verify then
            // honestly reports the decoded depth).
            val wideOut = when {
                intent.bitDepth != 10 -> null
                intent.chroma == Chroma.C422 -> COLOR_FORMAT_P210.takeIf { Build.VERSION.SDK_INT >= 36 }
                else -> MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010
            }
            val configured = wideOut != null && runCatching {
                d.configure(MediaFormat(trackFormat).apply { setInteger(MediaFormat.KEY_COLOR_FORMAT, wideOut) }, null, null, 0)
            }.isSuccess
            if (!configured) {
                if (wideOut != null) {
                    runCatching { d.release() }
                    d = MediaCodec.createDecoderByType(mime)
                    dec = d
                }
                d.configure(trackFormat, null, null, 0)
            }
            d.start()
            val pts = ArrayList<Long>()
            var outFormat: MediaFormat? = null
            var bitDepth = 8
            var ramp = IntArray(0)
            var dark = IntArray(0)
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            val deadline = System.nanoTime() + TIMEOUT_NS
            while (true) {
                if (System.nanoTime() > deadline) error("decode-back timed out after ${pts.size} frames")
                if (!inputDone) {
                    val i = d.dequeueInputBuffer(POLL_US)
                    if (i >= 0) {
                        val buf = d.getInputBuffer(i)!!
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) {
                            d.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            d.queueInputBuffer(i, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val o = d.dequeueOutputBuffer(info, POLL_US)
                when {
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> outFormat = d.outputFormat
                    o >= 0 -> {
                        if (info.size > 0 || (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) == 0) {
                            if (pts.size == EncoderTrialProbe.FRAMES / 2) {
                                d.getOutputImage(o)?.use { img ->
                                    val y = img.planes[0]
                                    bitDepth = if (y.pixelStride >= 2) 10 else 8
                                    ramp = lumaRow(y.buffer, y.rowStride, y.pixelStride, img.width, TrialPattern.rampRow(intent.height))
                                    dark = lumaRow(y.buffer, y.rowStride, y.pixelStride, img.width, TrialPattern.darkRow(intent.height))
                                }
                            }
                            pts += info.presentationTimeUs
                        }
                        d.releaseOutputBuffer(o, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }
            val f = outFormat ?: runCatching { d.outputFormat }.getOrNull()
            return DecodedTrial(
                bitDepth = bitDepth,
                cicp = Cicp(
                    standard = colorKey(f, trackFormat, MediaFormat.KEY_COLOR_STANDARD),
                    transfer = colorKey(f, trackFormat, MediaFormat.KEY_COLOR_TRANSFER),
                    range = colorKey(f, trackFormat, MediaFormat.KEY_COLOR_RANGE),
                ),
                ptsUs = pts,
                rampRow = ramp,
                darkRow = dark,
            )
        } finally {
            dec?.let { runCatching { it.stop() }; runCatching { it.release() } }
            ex.release()
        }
    }

    override fun classify(t: Throwable): TrialError {
        val ce = t as? MediaCodec.CodecException ?: t.cause as? MediaCodec.CodecException
        if (ce != null) {
            val transient = ce.isTransient || ce.errorCode == MediaCodec.CodecException.ERROR_INSUFFICIENT_RESOURCE ||
                ce.errorCode == MediaCodec.CodecException.ERROR_RECLAIMED
            return TrialError("${ce.diagnosticInfo} (error ${ce.errorCode})", transient)
        }
        return TrialError(t.message ?: t.javaClass.simpleName, transient = t is java.io.IOException)
    }

    /** (WP 8.3) Internal so the APV software trial ([ApvTrialCodecs]) hands [mux] the same wrapper. */
    internal class AndroidFormat(val format: MediaFormat) : TrialFormat {
        override fun describe(): Map<String, String> = format.keys.associateWith { k ->
            when (format.getValueTypeForKey(k)) {
                MediaFormat.TYPE_INTEGER -> format.getInteger(k).toString()
                MediaFormat.TYPE_LONG -> format.getLong(k).toString()
                MediaFormat.TYPE_FLOAT -> format.getFloat(k).toString()
                MediaFormat.TYPE_STRING -> format.getString(k).orEmpty()
                MediaFormat.TYPE_BYTE_BUFFER -> "bytes[${format.getByteBuffer(k)?.remaining() ?: 0}]"
                else -> "?"
            }
        }
    }

    /** Buffer-input encoder: P010 / P210 (16-bit words, value << 6) or flexible 8-bit 4:2:0. */
    private class BufferEncoder(private val codec: MediaCodec) : TrialEncoder {
        private lateinit var intent: TrialIntent
        private val samples = ArrayList<EncodedSample>()
        private var format: MediaFormat? = null
        private var eos = false
        private val info = MediaCodec.BufferInfo()

        override fun configure(intent: TrialIntent) {
            this.intent = intent
            val f = MediaFormat.createVideoFormat(intent.mime, intent.width, intent.height)
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat(intent.input))
            val fps = intent.rate.nominal
            val bps = (intent.width.toLong() * intent.height * fps / 2).coerceIn(2_000_000L, 400_000_000L)
            f.setInteger(MediaFormat.KEY_BIT_RATE, bps.toInt())
            f.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            f.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, 1f)
            if (intent.profile > 0) f.setInteger(MediaFormat.KEY_PROFILE, intent.profile)
            val c = Cicp.expected(intent.transfer)
            f.setInteger(MediaFormat.KEY_COLOR_STANDARD, c.standard)
            f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, c.transfer)
            f.setInteger(MediaFormat.KEY_COLOR_RANGE, c.range)
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }

        override fun start() = codec.start()

        override fun feed(frame: TrialFrame, ptsUs: Long) {
            val deadline = System.nanoTime() + TIMEOUT_NS
            var index: Int
            while (true) {
                index = codec.dequeueInputBuffer(POLL_US)
                if (index >= 0) break
                drain()
                if (System.nanoTime() > deadline) error("no input buffer within ${TIMEOUT_NS / 1_000_000} ms")
            }
            val wide = intent.input != TrialInput.YUV420
            val image = codec.getInputImage(index)
            val size: Int
            if (image != null) {
                val yP = image.planes[0]
                val uP = image.planes[1]
                val vP = image.planes[2]
                val cw = frame.chromaWidth
                val ch = frame.chromaHeight
                val cbBase = frame.width * frame.height
                put(yP.buffer, frame.planes, 0, frame.width, frame.height, yP.rowStride, yP.pixelStride, wide)
                put(uP.buffer, frame.planes, cbBase, cw, ch, uP.rowStride, uP.pixelStride, wide)
                put(vP.buffer, frame.planes, cbBase + cw * ch, cw, ch, vP.rowStride, vP.pixelStride, wide)
                val bytes = if (wide) 2 else 1
                val chromaBase = frame.height * yP.rowStride
                size = if (uP.pixelStride >= 2 * bytes) {
                    chromaBase + (ch - 1) * uP.rowStride + cw * 2 * bytes // semi-planar: V rides U's plane
                } else {
                    chromaBase + ch * uP.rowStride + (ch - 1) * vP.rowStride + cw * vP.pixelStride
                }
            } else {
                // No input Image: the canonical semi-planar layout of the input format's stride.
                val buf = codec.getInputBuffer(index) ?: error("no input buffer for frame")
                val fmt = codec.inputFormat
                val bytes = if (wide) 2 else 1
                val stride = if (fmt.containsKey(MediaFormat.KEY_STRIDE)) fmt.getInteger(MediaFormat.KEY_STRIDE) else frame.width * bytes
                val slice = if (fmt.containsKey(MediaFormat.KEY_SLICE_HEIGHT)) fmt.getInteger(MediaFormat.KEY_SLICE_HEIGHT) else frame.height
                val uvBase = stride * maxOf(slice, frame.height)
                val cw = frame.chromaWidth
                val ch = frame.chromaHeight
                val cbBase = frame.width * frame.height
                buf.clear()
                put(buf, frame.planes, 0, frame.width, frame.height, stride, bytes, wide)
                put(buf.duplicate().also { it.position(uvBase) }.slice(), frame.planes, cbBase, cw, ch, stride, 2 * bytes, wide)
                put(buf.duplicate().also { it.position(uvBase + bytes) }.slice(), frame.planes, cbBase + cw * ch, cw, ch, stride, 2 * bytes, wide)
                size = uvBase + (ch - 1) * stride + cw * 2 * bytes
            }
            codec.queueInputBuffer(index, 0, size, ptsUs, 0)
            drain()
        }

        override fun finish(): EncodedStream {
            val deadline = System.nanoTime() + TIMEOUT_NS
            var index: Int
            while (true) {
                index = codec.dequeueInputBuffer(POLL_US)
                if (index >= 0) break
                drain()
                if (System.nanoTime() > deadline) error("no input buffer for end of stream")
            }
            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            while (!eos) {
                drain()
                if (System.nanoTime() > deadline) error("drain did not reach end of stream (${samples.size} samples)")
            }
            return EncodedStream(AndroidFormat(format ?: error("no output format")), samples)
        }

        private fun drain() {
            while (!eos) {
                val o = codec.dequeueOutputBuffer(info, POLL_US)
                when {
                    o == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> format = codec.outputFormat
                    o >= 0 -> {
                        val config = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (!config && info.size > 0) {
                            val b = codec.getOutputBuffer(o)!!
                            b.position(info.offset)
                            b.limit(info.offset + info.size)
                            val bytes = ByteArray(info.size).also { b.get(it) }
                            samples += EncodedSample(bytes, info.presentationTimeUs, (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0)
                        }
                        codec.releaseOutputBuffer(o, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) eos = true
                    }
                }
            }
        }

        override fun close() {
            runCatching { codec.stop() }
            codec.release()
        }
    }

    private companion object {
        const val POLL_US = 10_000L
        const val TIMEOUT_NS = 5_000_000_000L

        /** COLOR_FormatYUVP210 (API 36); literal so the build does not depend on the constant's SDK. */
        const val COLOR_FORMAT_P210 = 0x3c

        fun colorFormat(input: TrialInput): Int = when (input) {
            TrialInput.P010 -> MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010
            TrialInput.P210 -> {
                if (Build.VERSION.SDK_INT < 36) throw IllegalStateException("P210 input needs API 36")
                COLOR_FORMAT_P210
            }
            TrialInput.YUV420 -> MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            TrialInput.SURFACE -> throw IllegalStateException(EncoderTrialProbe.SURFACE_NOT_WIRED)
        }

        /** One plane from the planar 10-bit frame: 16-bit LE words (value << 6) or bytes (value >> 2). */
        fun put(buf: ByteBuffer, src: ShortArray, offset: Int, pw: Int, ph: Int, rowStride: Int, pixelStride: Int, wide: Boolean) {
            val b = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            for (row in 0 until ph) {
                var dst = row * rowStride
                var i = offset + row * pw
                for (col in 0 until pw) {
                    val v = src[i].toInt() and 0x3FF
                    if (wide) b.putShort(dst, (v shl 6).toShort()) else b.put(dst, (v shr 2).toByte())
                    dst += pixelStride
                    i++
                }
            }
        }

        fun lumaRow(buf: ByteBuffer, rowStride: Int, pixelStride: Int, width: Int, row: Int): IntArray {
            val b = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            return IntArray(width) { x ->
                val at = row * rowStride + x * pixelStride
                if (pixelStride >= 2) (b.getShort(at).toInt() and 0xFFFF) shr 6 else b.get(at).toInt() and 0xFF
            }
        }

        fun colorKey(out: MediaFormat?, track: MediaFormat, key: String): Int =
            out?.takeIf { it.containsKey(key) }?.getInteger(key)
                ?: track.takeIf { it.containsKey(key) }?.getInteger(key)
                ?: 0
    }
}
