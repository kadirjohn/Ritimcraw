package com.ritim.ritimcraw.proxy

import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import com.ritim.ritimcraw.engine.EncodedErrors
import com.ritim.ritimcraw.engine.EncodedOpenOutcome
import com.ritim.ritimcraw.engine.EncodedVideoFormat
import com.ritim.ritimcraw.engine.MediaExtractorTrackReader
import com.ritim.ritimcraw.engine.NativeSource
import java.nio.ByteBuffer

/**
 * Hardware-decode -> native C++ direct YUV downscale -> hardware-encode [ProxyEncoder]
 * for ENCODED sources (docs/PROXY_PLAN.md §2.1).
 *
 * Replaces Media3 Transformer when the encoder supports YUV buffer input
 * (`COLOR_FormatYUVP010` for 10-bit HEVC Main10; `COLOR_FormatYUV420Flexible`
 * for 8-bit) so untagged Mi-Log `BT.2020 Full` clips NEVER drop through
 * Media3's 8-bit SDR `RGBA_8888` `BT.709 Limited` path. Y, Cb, Cr codes travel
 * 10-bit YUV-to-YUV with exact `rawColor` metadata (`standard`, `range`, and
 * null `transfer` untouched) and upright orientation baked in (`orientationHint = 0`).
 */
internal class ProxyYuvEncoder(
    private val openFd: (spec: ProxyBuildSpec) -> Int,
) : ProxyEncoder {

    override fun run(
        spec: ProxyBuildSpec,
        handle: ProxyWriteHandle,
        onProgress: (framesDone: Long, framesTotal: Long) -> Unit,
        isCancelled: () -> Boolean,
        pacer: () -> Unit,
    ): ProxyEncodeResult {
        val reader = MediaExtractorTrackReader()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            val fd = openFd(spec)
            if (fd < 0) return ProxyEncodeResult.Failed("the clip could not be opened (descriptor refused)")
            val opened = reader.open(fd)
            if (opened is EncodedOpenOutcome.Failed) {
                return ProxyEncodeResult.Failed(EncodedErrors.openFailure(opened.kind, opened.detail))
            }
            val info = opened as EncodedOpenOutcome.Opened
            val source = info.format
            val frames = info.index.frameCount.toLong()
            if (frames <= 0L) return ProxyEncodeResult.Failed("the clip holds no video frames")

            val settings = spec.settings
            val tenBit = ProxyGpuSpec.encodeTenBit(settings.bitDepth, source.color.declaredBitDepth)
            val mime = if (tenBit) "video/hevc" else settings.codec
            val encoderInfo = findEncoder(mime, tenBit)
                ?: return ProxyEncodeResult.Failed(
                    markFallbackIfTenBit(
                        "no ${if (tenBit) "10-bit P010 " else ""}$mime encoder is available",
                        tenBit,
                        mime,
                    ),
                )

            val (outW, outH) = ProxyGpuSpec.gpuOutputSize(
                source.width,
                source.height,
                source.orientationDeg,
                settings.shortSide,
            )
            val fps = measuredFps(info.index.ptsUs)
            val bitrate =
                if (mime == "video/hevc") ProxyGpuSpec.hevcBitrateBps(fps)
                else ProxyGpuSpec.h264BitrateBps(fps)

            muxer = MediaMuxer(handle.videoFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(0)

            encoder = configureEncoder(encoderInfo, mime, tenBit, outW, outH, fps, bitrate, settings, source)
            val enc = encoder

            decoder = configureDecoder(source)
            val dec = decoder

            var track = -1
            var written = 0L
            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()

            fun drainEncoder(expectEos: Boolean): Boolean {
                var emptyPolls = 0
                while (true) {
                    val idx = enc.dequeueOutputBuffer(encInfo, if (expectEos) EOS_POLL_US else DRAIN_TIMEOUT_US)
                    if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (!expectEos) return false
                        if (++emptyPolls > EOS_GUARD_POLLS) {
                            throw IllegalStateException("the proxy encoder did not finish within the deadline")
                        }
                        continue
                    }
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = muxer.addTrack(enc.outputFormat)
                        muxer.start()
                        muxerStarted = true
                        continue
                    }
                    if (idx >= 0) {
                        emptyPolls = 0
                        val buf = enc.getOutputBuffer(idx)
                        if (buf != null && encInfo.size > 0 &&
                            encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && muxerStarted
                        ) {
                            buf.position(encInfo.offset)
                            buf.limit(encInfo.offset + encInfo.size)
                            muxer.writeSampleData(track, buf, encInfo)
                        }
                        val eos = encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        enc.releaseOutputBuffer(idx, false)
                        if (eos) return true
                    }
                }
            }

            fun feedEncoder(srcImg: Image, ptsUs: Long) {
                var encIdx = -1
                var polls = 0
                while (encIdx < 0) {
                    if (isCancelled()) return
                    drainEncoder(expectEos = false)
                    encIdx = enc.dequeueInputBuffer(POLL_US)
                    if (encIdx < 0 && ++polls > STUCK_POLLS) {
                        throw IllegalStateException("the proxy encoder gave no input buffer")
                    }
                }
                val srcPlanes = srcImg.planes
                val srcTenBit = srcImg.format == ImageFormat.YCBCR_P010 || srcPlanes[0].pixelStride == 2
                val srcW = source.width
                val srcH = source.height

                val dstImg = runCatching { enc.getInputImage(encIdx) }.getOrNull()
                val queueSize: Int
                val ok: Boolean
                if (dstImg != null) {
                    val dstPlanes = dstImg.planes
                    val dstBps = if (tenBit) 2 else 1
                    ok = NativeSource.jniDownscaleYuvDirect(
                        srcYBuf = srcPlanes[0].buffer, srcYPos = srcPlanes[0].buffer.position(),
                        srcYRowStride = srcPlanes[0].rowStride, srcYPixStride = srcPlanes[0].pixelStride,
                        srcUBuf = srcPlanes[1].buffer, srcUPos = srcPlanes[1].buffer.position(),
                        srcURowStride = srcPlanes[1].rowStride, srcUPixStride = srcPlanes[1].pixelStride,
                        srcVBuf = srcPlanes[2].buffer, srcVPos = srcPlanes[2].buffer.position(),
                        srcVRowStride = srcPlanes[2].rowStride, srcVPixStride = srcPlanes[2].pixelStride,
                        srcW = srcW, srcH = srcH,
                        dstYBuf = dstPlanes[0].buffer, dstYPos = dstPlanes[0].buffer.position(),
                        dstYRowStride = dstPlanes[0].rowStride, dstYPixStride = dstPlanes[0].pixelStride,
                        dstUBuf = dstPlanes[1].buffer, dstUPos = dstPlanes[1].buffer.position(),
                        dstURowStride = dstPlanes[1].rowStride, dstUPixStride = dstPlanes[1].pixelStride,
                        dstVBuf = dstPlanes[2].buffer, dstVPos = dstPlanes[2].buffer.position(),
                        dstVRowStride = dstPlanes[2].rowStride, dstVPixStride = dstPlanes[2].pixelStride,
                        dstW = outW, dstH = outH,
                        orientationDeg = source.orientationDeg,
                        srcTenBit = srcTenBit,
                        dstTenBit = tenBit,
                    )
                    queueSize = yuvInputSize(
                        width = outW,
                        height = outH,
                        yRowStride = dstPlanes[0].rowStride,
                        uRowStride = dstPlanes[1].rowStride,
                        uPixelStride = dstPlanes[1].pixelStride,
                        vRowStride = dstPlanes[2].rowStride,
                        vPixelStride = dstPlanes[2].pixelStride,
                        bps = dstBps,
                    )
                } else {
                    // Tight/strided P010 ByteBuffer fallback when getInputImage returns null.
                    val inBuf = enc.getInputBuffer(encIdx)
                        ?: throw IllegalStateException("the proxy encoder gave neither InputImage nor InputBuffer")
                    val inFmt = runCatching { enc.inputFormat }.getOrNull()
                    val bps = if (tenBit) 2 else 1
                    val stride = inFmt?.let {
                        if (it.containsKey(MediaFormat.KEY_STRIDE)) it.getInteger(MediaFormat.KEY_STRIDE) else null
                    }?.takeIf { it >= outW } ?: outW
                    val sliceHeight = inFmt?.let {
                        if (it.containsKey(MediaFormat.KEY_SLICE_HEIGHT)) it.getInteger(MediaFormat.KEY_SLICE_HEIGHT) else null
                    }?.takeIf { it >= outH } ?: outH
                    val yRowStride = stride * bps
                    val yBytes = yRowStride * sliceHeight
                    val uvRowStride = stride * bps
                    val uPixStride = 2 * bps
                    val basePos = inBuf.position()
                    ok = NativeSource.jniDownscaleYuvDirect(
                        srcYBuf = srcPlanes[0].buffer, srcYPos = srcPlanes[0].buffer.position(),
                        srcYRowStride = srcPlanes[0].rowStride, srcYPixStride = srcPlanes[0].pixelStride,
                        srcUBuf = srcPlanes[1].buffer, srcUPos = srcPlanes[1].buffer.position(),
                        srcURowStride = srcPlanes[1].rowStride, srcUPixStride = srcPlanes[1].pixelStride,
                        srcVBuf = srcPlanes[2].buffer, srcVPos = srcPlanes[2].buffer.position(),
                        srcVRowStride = srcPlanes[2].rowStride, srcVPixStride = srcPlanes[2].pixelStride,
                        srcW = srcW, srcH = srcH,
                        dstYBuf = inBuf, dstYPos = basePos,
                        dstYRowStride = yRowStride, dstYPixStride = bps,
                        dstUBuf = inBuf, dstUPos = basePos + yBytes,
                        dstURowStride = uvRowStride, dstUPixStride = uPixStride,
                        dstVBuf = inBuf, dstVPos = basePos + yBytes + bps,
                        dstVRowStride = uvRowStride, dstVPixStride = uPixStride,
                        dstW = outW, dstH = outH,
                        orientationDeg = source.orientationDeg,
                        srcTenBit = srcTenBit,
                        dstTenBit = tenBit,
                    )
                    queueSize = yBytes + uvRowStride * ((outH + 1) / 2)
                }
                if (!ok) {
                    throw IllegalStateException("native YUV downscale rejected frame buffers")
                }
                enc.queueInputBuffer(encIdx, 0, queueSize, ptsUs, 0)
            }

            reader.seekTo(0L)
            var inputEos = false
            var outputEos = false
            var decoderDry = 0
            while (!outputEos) {
                if (isCancelled()) return ProxyEncodeResult.Cancelled
                if (!inputEos) {
                    val inIdx = dec.dequeueInputBuffer(DRAIN_TIMEOUT_US)
                    if (inIdx >= 0) {
                        val sample = reader.readSample()
                        if (sample == null) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            val inBuf = dec.getInputBuffer(inIdx)
                                ?: throw IllegalStateException("decoder gave no input buffer")
                            inBuf.clear()
                            inBuf.put(sample.bytes)
                            val flags = if (sample.sync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            dec.queueInputBuffer(inIdx, 0, sample.bytes.size, sample.ptsUs, flags)
                        }
                    }
                }

                var sawOutput = false
                while (true) {
                    val outIdx = dec.dequeueOutputBuffer(decInfo, if (inputEos) POLL_US else DRAIN_TIMEOUT_US)
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                    if (outIdx < 0) continue

                    sawOutput = true
                    var eos = decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    try {
                        if (!eos) {
                            val outImg = dec.getOutputImage(outIdx)
                            if (outImg != null) {
                                feedEncoder(outImg, decInfo.presentationTimeUs)
                                if (isCancelled()) return ProxyEncodeResult.Cancelled
                                written++
                                onProgress(written, frames)
                                pacer()
                                drainEncoder(expectEos = false)
                            }
                        }
                    } finally {
                        dec.releaseOutputBuffer(outIdx, false)
                    }
                    if (eos) {
                        outputEos = true
                        break
                    }
                }
                if (sawOutput) {
                    decoderDry = 0
                } else if (inputEos) {
                    if (++decoderDry > STUCK_POLLS) {
                        return ProxyEncodeResult.Failed("the proxy decode made no progress at end of stream")
                    }
                }
            }

            if (isCancelled()) return ProxyEncodeResult.Cancelled
            var eosIdx = -1
            var eosPolls = 0
            while (eosIdx < 0) {
                if (isCancelled()) return ProxyEncodeResult.Cancelled
                drainEncoder(expectEos = false)
                eosIdx = enc.dequeueInputBuffer(POLL_US)
                if (eosIdx < 0 && ++eosPolls > STUCK_POLLS) {
                    return ProxyEncodeResult.Failed("the proxy encoder gave no input buffer for end of stream")
                }
            }
            enc.queueInputBuffer(eosIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drainEncoder(expectEos = true)

            if (written != frames) {
                return ProxyEncodeResult.Failed(
                    markFallbackIfTenBit("the encode ended after $written of $frames frames (short build)", tenBit, mime),
                )
            }
            if (muxerStarted) {
                muxer.stop()
                muxerStarted = false
            }
            return ProxyEncodeResult.Ok
        } catch (e: IllegalStateException) {
            return ProxyEncodeResult.Failed(e.message ?: "the proxy encode failed")
        } catch (e: Exception) {
            return ProxyEncodeResult.Failed("the proxy encode failed: ${e.message}")
        } finally {
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { if (muxerStarted) muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { reader.release() }
        }
    }

    private fun configureDecoder(source: EncodedVideoFormat): MediaCodec {
        val f = MediaFormat.createVideoFormat(source.mime, source.width, source.height)
        for ((i, buf) in source.codecConfig.withIndex()) {
            f.setByteBuffer("csd-$i", ByteBuffer.wrap(buf))
        }
        val dec = try {
            MediaCodec.createDecoderByType(source.mime)
        } catch (e: Exception) {
            throw IllegalStateException("no ${source.mime} decoder is available: ${e.message}")
        }
        if (source.color.declaredBitDepth > 8) {
            val offersP010 = runCatching {
                dec.codecInfo.getCapabilitiesForType(source.mime).colorFormats
                    .contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010)
            }.getOrDefault(false)
            if (offersP010) {
                f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010)
            }
        }
        try {
            dec.configure(f, null, null, 0)
            dec.start()
        } catch (e: Exception) {
            runCatching { dec.release() }
            throw IllegalStateException("the decoder could not be configured: ${e.message}")
        }
        return dec
    }

    private fun configureEncoder(
        info: EncoderCandidate,
        mime: String,
        tenBit: Boolean,
        w: Int,
        h: Int,
        fps: Double,
        bitrate: Int,
        settings: ProxySettings,
        source: EncodedVideoFormat,
    ): MediaCodec {
        val f = MediaFormat.createVideoFormat(mime, w, h)
        f.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            if (tenBit) MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010
            else MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
        )
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        f.setInteger(MediaFormat.KEY_FRAME_RATE, ProxyGpuSpec.frameRateHint(fps))
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, settings.keyFrameIntervalSec)
        if (tenBit && mime == "video/hevc") {
            f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
            info.main10Level?.let { f.setInteger(MediaFormat.KEY_LEVEL, it) }
        }
        // Source's own container color tags unchanged (truth rule — plan §2.1):
        // untagged Mi-Log stays untagged while BT.2020 + Full travel intact.
        source.rawColor?.let { raw ->
            raw.standard?.let { f.setInteger(MediaFormat.KEY_COLOR_STANDARD, it) }
            raw.range?.let { f.setInteger(MediaFormat.KEY_COLOR_RANGE, it) }
            raw.transfer?.let { f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, it) }
        }
        val enc = try {
            MediaCodec.createByCodecName(info.name)
        } catch (e: Exception) {
            throw IllegalStateException(
                markFallbackIfTenBit("no $mime encoder is available: ${e.message}", tenBit, mime),
            )
        }
        try {
            enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
        } catch (e: Exception) {
            runCatching { enc.release() }
            throw IllegalStateException(
                markFallbackIfTenBit("$mime rejected the ${w}x$h proxy format: ${e.message}", tenBit, mime),
            )
        }
        return enc
    }

    private fun markFallbackIfTenBit(msg: String, tenBit: Boolean, mime: String): String =
        if (tenBit && mime == "video/hevc") "$msg (h264-fallback candidate: re-queue with 8-bit H.264 settings)"
        else msg

    private data class EncoderCandidate(val name: String, val main10Level: Int?)

    companion object {
        private const val DRAIN_TIMEOUT_US = 0L
        private const val POLL_US = 10_000L
        private const val EOS_POLL_US = 50_000L
        private const val EOS_GUARD_POLLS = 400
        private const val STUCK_POLLS = 600

        /** True when this device exposes a YUV buffer encoder matching [mime] + [tenBit]. */
        fun supports(mime: String, tenBit: Boolean): Boolean = findEncoder(mime, tenBit) != null

        private fun findEncoder(mime: String, tenBit: Boolean): EncoderCandidate? {
            val wantColor =
                if (tenBit) MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010
                else MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            val ordered = list.sortedBy { if (it.isHardwareAccelerated) 0 else 1 }
            for (info in ordered) {
                if (!info.isEncoder) continue
                if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
                val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull() ?: continue
                if (!caps.colorFormats.contains(wantColor)) continue
                if (tenBit && mime == "video/hevc") {
                    val highestLevel = caps.profileLevels
                        .filter { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 }
                        .maxOfOrNull { it.level } ?: continue
                    return EncoderCandidate(info.name, highestLevel)
                }
                return EncoderCandidate(info.name, null)
            }
            return null
        }

        internal fun yuvInputSize(
            width: Int,
            height: Int,
            yRowStride: Int,
            uRowStride: Int,
            uPixelStride: Int,
            vRowStride: Int,
            vPixelStride: Int,
            bps: Int,
        ): Int {
            val cw = (width + 1) / 2
            val ch = (height + 1) / 2
            fun extent(rowStride: Int, pixelStride: Int) = bps + (ch - 1) * rowStride + (cw - 1) * pixelStride
            val chromaBase = height * yRowStride
            val vStart = if (uPixelStride == bps) chromaBase + ch * uRowStride else chromaBase + bps
            return maxOf(
                width * bps + (height - 1) * yRowStride,
                chromaBase + extent(uRowStride, uPixelStride),
                vStart + extent(vRowStride, vPixelStride),
            )
        }
    }
}
