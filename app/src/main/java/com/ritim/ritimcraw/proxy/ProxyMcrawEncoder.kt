package com.ritim.ritimcraw.proxy

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.ritim.ritimcraw.export.GpuDevelop
import com.ritim.ritimcraw.export.NativeGpuDevelop
import com.ritim.ritimcraw.engine.NativeSource

/**
 * The MCRAW "neutral develop proxy" ENCODER (docs/PROXY_PLAN.md section 2.2,
 * the 2026-11-28 MCRAW brief): a NEUTRAL GPU develop (demosaic + as-shot WB +
 * the LinearRec709 working space, NO grade — poz/ton/node/LUT/stabilization
 * all off) of every frame of an .mcraw clip, coded through the FIXED
 * log-like proxy transfer ([McrawProxyTransfer], version 2 — the curve v1
 * unchanged; the version bump is the GEOMETRY fix) and blitted
 * straight onto a hardware HEVC Main10 encoder's input Surface — the SAME
 * GPU develop session architecture the MP4 export rides
 * ([NativeGpuDevelop.openSessionTenBit] /
 * [NativeGpuDevelop.setEncoderSurface] /
 * [NativeGpuDevelop.renderFrameToEncoderParcel] /
 * [NativeGpuDevelop.closeSession], the brief's own method list), so the
 * develop + transfer + encode never leave the GPU and no RGB bytes exist.
 *
 * WHY THIS EXISTS: the [ProxyTransformerEncoder] is MediaExtractor-based —
 * an .mcraw file never reaches a MediaCodec decoder (MediaExtractor's
 * OPEN_IO error, the owner's device finding "mcraw videoda proxy fail
 * yedim"). The MCRAW clip's frames come from the NATIVE engine
 * ([NativeSource.jniPreviewOpen]'s handle), and the develop is the app's
 * own GPU chain — neither of which Media3 can carry.
 *
 * The encode contract, from the JVM-tested [ProxyMcrawSpec] / [ProxyGpuSpec]
 * (this class only EXECUTES it — the thin-adapter contract):
 *  - 10-bit HEVC Main10 FIRST ([ProxyGpuSpec.encodeTenBit]: the MCRAW
 *    source is always > 8-bit — 16-bit RAW samples; COLOR_FormatSurface);
 *    the 8-bit H.264 fallback is a SEPARATE build's settings
 *    ([ProxyGpuSpec.h264FallbackSettings], never a silent swap);
 *  - bitrate: [ProxyGpuSpec.hevcBitrateBps] at the clip's measured fps;
 *  - KEY_I_FRAME_INTERVAL = the settings' own interval (B2: 0.5 s); B-frames off (MediaFormat
 *    has no key for them — the C2 HEVC encoders default to none);
 *  - PTS: every frame's own presentation timestamp from the native index
 *    ([NativeSource.jniFramePtsUs]), birebir (the proxy's frame N is the
 *    source's frame N);
 *  - audio: never (the plan's "ses yok" — the proxy is video-only);
 *  - output: the proxy MP4 at the REDUCED size ([ProxyMcrawSpec.reductionPlan]
 *    — the auditor's 2026-11-28 geometry finding: the develop session's blit
 *    is 1:1-PIXELS ONLY ("never resampled"), so a full CFA blitted onto a
 *    smaller encoder surface would be CLIPPED by the GL viewport, not scaled.
 *    The build therefore REDUCES the CFA first (the preview's own
 *    cell-aligned binning, rawedit::reduceCfaBinned via the JNI seam's
 *    maxDim door) and configures the encoder at the SAME reduced dims — the
 *    blit stays a plain 1:1 copy. The short side lands at-or-below the
 *    target, the aspect is the sensor's own), written to the handle's
 *    `.tmp` path;
 *  - THE NEUTRAL DEVELOP + TRANSFER: every frame renders through the GPU
 *    develop session with [ProxyMcrawSpec.neutralGrade] and the
 *    mcrawProxy flag TRUE (the TAIL applies linearToMcrawProxy instead of
 *    the Rec.709 OETF — the >1.0 highlight range survives the encode).
 *
 * Contract with the engine ([ProxyBuildEngine]), identical to the GPU
 * Transformer path's:
 *  - progress: [onProgress] after EVERY frame (exact counts, no clamping —
 *    the frame loop is the single writer and the final frame reports the
 *    full count);
 *  - cancel: [isCancelled] polled between frames — a true aborts the
 *    write and returns [ProxyEncodeResult.Cancelled] (the partial `.tmp`
 *    is the engine's to drop);
 *  - the commit gate is the engine's frame-count check
 *    ([ProxyBuildSpec.frameCount]): framesWritten == spec.frameCount.
 *
 * Threading (the Transformer path's rule, mirrored): the whole run blocks
 * the engine's build thread; the GPU develop session owns its own GL thread
 * and the JNI calls block until the GL work finishes (the one-job handoff).
 * No shared state between builds — a fresh session per run, closed in the
 * finally.
 *
 * DEVICE-DEPENDENT (all "doğrulanmadı" in the report): the real speed, the
 * Main10 encoder's presence, the actual GOP the device emits, and the
 * visual fidelity of the neutral develop + proxy transfer round trip (the
 * owner's morning device run is the only eye that may judge pixels; the
 * JVM tests pin only the pure decisions above).
 */
@OptIn(UnstableApi::class)
internal class ProxyMcrawEncoder(
    /**
     * A FRESH read-only descriptor of the source clip [spec] names, opened
     * per build (the per-open fd discipline; the native open dups it and the
     * encoder closes its copy here).
     */
    private val openFd: (spec: ProxyBuildSpec) -> Int,
    /** The GPU develop seam (the Mp4Exporter's own [NativeGpuDevelop] default; JVM tests inject a fake). */
    private val gpuDevelop: GpuDevelop = NativeGpuDevelop,
) : ProxyEncoder {

    override fun run(
        spec: ProxyBuildSpec,
        handle: ProxyWriteHandle,
        onProgress: (framesDone: Long, framesTotal: Long) -> Unit,
        isCancelled: () -> Boolean,
        pacer: () -> Unit,
    ): ProxyEncodeResult {
        // 1. The native open (the MCRAW engine's own door — the fd is dup'd
        // by the bridge; this copy closes below either way).
        val fd = openFd(spec)
        if (fd < 0) return ProxyEncodeResult.Failed("the clip could not be opened (descriptor refused)")
        val opened = try {
            NativeSource.jniPreviewOpen(fd)
        } catch (e: IllegalStateException) {
            return ProxyEncodeResult.Failed(e.message ?: "the native engine is unavailable")
        } finally {
            com.ritim.ritimcraw.engine.PreviewRenderer.closeFdQuietly(fd)
        }
        if (opened == null || opened.size < 7 || opened[0] == 0) {
            val detail = try {
                NativeSource.previewLastError()
            } catch (e: IllegalStateException) {
                null
            }
            return ProxyEncodeResult.Failed(
                "the clip could not be opened as MCRAW (${detail ?: "the native engine refused"})",
            )
        }
        val clipHandle = opened[0].toLong()
        val frames = opened[1].toLong()
        if (frames <= 0L) return ProxyEncodeResult.Failed("the clip holds no video frames")
        // The engine's own commit gate is the SPEC's count; a disagreement
        // with the container's is an honest failure, never a guess.
        if (frames != spec.frameCount) {
            return ProxyEncodeResult.Failed(
                "the clip holds $frames frames but the build spec says ${spec.frameCount} " +
                    "(the proxy would not validate against its source)",
            )
        }
        val srcW = opened[2]
        val srcH = opened[3]
        val orientationDeg = opened[5]
        if (srcW <= 0 || srcH <= 0) return ProxyEncodeResult.Failed("the clip reports no frame geometry")

        // 2. The pure decisions: the REDUCTION PLAN + the bitrate. The plan
        // is the single geometry identity: the CFA is reduced to exactly
        // these dims (the bridge's strideFor-on-maxDim door, the preview's
        // own cell-aligned binning) and the encoder surface is configured at
        // the SAME dims — the session's 1:1-pixels blit stays a plain copy
        // (the auditor's finding 1: a full CFA onto a smaller surface is
        // CLIPPED by the GL viewport, never scaled).
        val settings = spec.settings
        val plan = ProxyMcrawSpec.reductionPlan(srcW, srcH, orientationDeg, settings.shortSide)
        val (outW, outH) = if (orientationDeg % 180 != 0) plan.height to plan.width else plan.width to plan.height
        val fps = measuredClipFps(clipHandle, frames)
        val tenBit = ProxyGpuSpec.encodeTenBit(settings.bitDepth, MCRAW_SOURCE_BIT_DEPTH)
        if (!tenBit) {
            // The MCRAW source is 16-bit RAW; an 8-bit H.264 fallback build
            // re-queued by the caller is honored here (its own settings say
            // 8-bit) — but a 10-bit-settings build that arrives with tenBit
            // false is a wiring bug, never a silent 8-bit proxy.
            return ProxyEncodeResult.Failed(
                "the MCRAW proxy needs the 10-bit HEVC encode (settings say ${settings.bitDepth} bits)",
            )
        }
        val mime = if (tenBit) "video/hevc" else settings.codec
        val bitrate = if (tenBit) ProxyGpuSpec.hevcBitrateBps(fps) else ProxyGpuSpec.h264BitrateBps(fps)

        // 3. The codec: configured WITHOUT start, its input Surface created,
        // started LAST (the writer's own §10 order, executed inline — the
        // proxy has no audio and no writer of its own, just the muxer).
        // (perf-encoder-prewarm) The build's OWN exact shape, recorded for
        // the after-job refill — the next job of this shape takes it warm.
        // The COLOR TAGS ride in the spec (the 9f95 lesson): the build's
        // format below writes BT709/limited/SDR for the Main10 encode, so
        // the warm spec says the same — an HLG/PQ-shaped ask elsewhere
        // honestly mismatches this entry and it is released, never handed
        // over with the wrong tags.
        warmSpecForNext = com.ritim.ritimcraw.export.EncoderWarmupSpec(
            mime = mime,
            width = outW,
            height = outH,
            bitrateBps = bitrate,
            frameRateHint = ProxyGpuSpec.frameRateHint(fps),
            keyframeIntervalSec = settings.keyFrameIntervalSec,
            tenBitMain10 = tenBitMain10(mime, tenBit),
        )
        val codec: MediaCodec
        val inputSurface: Surface
        val muxer: MediaMuxer
        try {
            val c = createEncoder(mime, outW, outH, bitrate, fps, settings)
            codec = c
            inputSurface = c.createInputSurface()
            c.start()
            muxer = MediaMuxer(handle.videoFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } catch (e: IllegalStateException) {
            return ProxyEncodeResult.Failed(e.message ?: "the proxy encoder could not be created")
        } catch (e: Exception) {
            return ProxyEncodeResult.Failed("the proxy encoder could not be created: ${e.message}")
        }

        // 4. The GPU develop session + the encoder surface attach. The
        // session opens ONCE per build (compile/allocate happen there);
        // the surface's ANativeWindow reference transfers to the session
        // at attach (the caller never releases it — the codec owns the
        // Surface and the session owns the window).
        var sessionHandle = 0L
        var attached = false
        try {
            sessionHandle = try {
                gpuDevelop.openSessionTenBit()
            } catch (e: IllegalStateException) {
                0L
            }
            if (sessionHandle == 0L) {
                return ProxyEncodeResult.Failed(
                    "the GPU develop session could not open (${gpuDevelop.lastDetail() ?: "no detail"})",
                )
            }
            attached = try {
                gpuDevelop.setEncoderSurface(sessionHandle, inputSurface)
            } catch (e: IllegalStateException) {
                false
            }
            if (!attached) {
                return ProxyEncodeResult.Failed(
                    "the GPU develop session refused the encoder surface " +
                        "(${gpuDevelop.lastDetail() ?: "no detail"})",
                )
            }

            // 5. The frame loop: neutral develop + proxy transfer + blit,
            // PTS birebir. The codec drain follows per the Surface-input
            // contract (the producer must dequeue the codec's output
            // buffers or the pipeline stalls).
            val grade = ProxyMcrawSpec.neutralGrade()
            var track = -1
            var muxerStarted = false
            var written = 0L
            val drainInfo = MediaCodec.BufferInfo()
            var sawEos = false
            var drainTries = 0
            val pts = LongArray(frames.toInt()) { NativeSource.jniFramePtsUs(clipHandle, it) }
            onProgress(0, frames)
            for (i in 0 until frames.toInt()) {
                if (isCancelled()) return cancelResult(codec, muxer, written, frames)
                val drew = try {
                    gpuDevelop.renderFrameToEncoderParcel(
                        sessionHandle, clipHandle, i, pts[i],
                        com.ritim.ritimcraw.engine.GradeParcel.encode(grade),
                        // No LUT on a neutral develop (the plan's rule).
                        null, 0f, -1, -1, -1, -1, -1,
                        // No warp: the neutral develop never stabilizes, but the JNI seam always reads a 9-element matrix.
                        false, IDENTITY_WARP_M,
                        // The blit's rotation fold: the container's own
                        // orientation (no manual rotation on a proxy build).
                        orientationDeg,
                        // THE PROXY TRANSFER: the TAIL applies
                        // linearToMcrawProxy instead of the Rec.709 OETF.
                        true,
                        // THE GEOMETRY (the auditor's finding 1): the CFA
                        // reduces to the plan's dims INSIDE the bridge —
                        // the preview seam's own strideFor-on-maxDim door —
                        // so the develop renders the reduced mosaic and the
                        // blit is a plain 1:1 copy onto the surface this
                        // build configured at the SAME dims.
                        plan.strideN,
                    )
                } catch (e: IllegalStateException) {
                    false // no .so mid-build: fail the frame honestly below
                }
                if (!drew) {
                    return ProxyEncodeResult.Failed(
                        "the neutral develop refused frame $i " +
                            "(${gpuDevelop.lastDetail() ?: "no detail"})",
                    )
                }
                // Drain the codec (Surface-input contract).
                var sawOutput = false
                while (true) {
                    val index = codec.dequeueOutputBuffer(drainInfo, DRAIN_TIMEOUT_US)
                    if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                        continue
                    }
                    if (index >= 0) {
                        val buf = codec.getOutputBuffer(index)
                        if (buf != null && drainInfo.size > 0 &&
                            drainInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && muxerStarted
                        ) {
                            buf.position(drainInfo.offset)
                            buf.limit(drainInfo.offset + drainInfo.size)
                            muxer.writeSampleData(track, buf, drainInfo)
                        }
                        codec.releaseOutputBuffer(index, false)
                        sawOutput = true
                    }
                }
                if (!sawOutput) drainTries++ else drainTries = 0
                if (drainTries > STUCK_POLLS) {
                    return ProxyEncodeResult.Failed("the proxy encoder stopped draining")
                }
                written++
                onProgress(written, frames)
                pacer()
            }
            // 6. EOS: signalEndOfInputStream is the Surface contract, then
            // drain until the codec's EOS buffer.
            codec.signalEndOfInputStream()
            while (!sawEos) {
                val index = codec.dequeueOutputBuffer(drainInfo, EOS_POLL_US)
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (++drainTries > EOS_GUARD_POLLS) {
                        return ProxyEncodeResult.Failed("the proxy encoder did not finish within the deadline")
                    }
                    continue
                }
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    muxerStarted = true
                    continue
                }
                if (index >= 0) {
                    val buf = codec.getOutputBuffer(index)
                    if (buf != null && drainInfo.size > 0 &&
                        drainInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && muxerStarted
                    ) {
                        buf.position(drainInfo.offset)
                        buf.limit(drainInfo.offset + drainInfo.size)
                        muxer.writeSampleData(track, buf, drainInfo)
                    }
                    sawEos = drainInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    codec.releaseOutputBuffer(index, false)
                }
            }
            if (written != frames) {
                return ProxyEncodeResult.Failed("the encode ended after $written of $frames frames")
            }
            if (!muxerStarted || !tryMuxerStop(muxer)) {
                return ProxyEncodeResult.Failed("the muxer could not finish")
            }
            onProgress(written, frames)
            return ProxyEncodeResult.Ok
        } finally {
            // Teardown, every path: the surface detach first (the session
            // owns the window reference — a null detach destroys it), then
            // the session close, then the codec + muxer (the Surface is
            // released by the codec that created it — release() owns it).
            if (attached && sessionHandle != 0L) {
                runCatching { gpuDevelop.setEncoderSurface(sessionHandle, null) }
            }
            if (sessionHandle != 0L) {
                runCatching { gpuDevelop.closeSession(sessionHandle) }
            }
            runCatching { inputSurface.release() }
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { muxer.release() }
            runCatching { NativeSource.jniCloseSource(clipHandle) }
            // (perf-encoder-prewarm) The Rawr "refill after a stop" rule:
            // the job's codec is RELEASED now, so warming the next job's
            // identical shape holds one codec, never two competing for
            // the platform's encoder resources (the 2026-11-27 MCRAW
            // resource-death lesson). Background thread, best-effort:
            // a refused warm is one trace line, nothing else.
            if (warmSpecForNext != null) {
                val warmSpec = warmSpecForNext!!
                Thread({
                    runCatching { com.ritim.ritimcraw.export.EncoderWarmupPool.refill(warmSpec) }
                }, "proxy-prewarm-refill").apply { isDaemon = true }.start()
            }
        }
    }

    /**
     * (perf-encoder-prewarm) This build's exact encode shape, set right
     * before the codec bring-up and consumed by the finally's refill —
     * null only when the build never reached the codec step (an honest
     * early failure: nothing to warm).
     */
    private var warmSpecForNext: com.ritim.ritimcraw.export.EncoderWarmupSpec? = null

    /**
     * True when this build's encode asks for the HEVC Main10 profile —
     * the createEncoder format's own branch (the encode-depth decision
     * [ProxyGpuSpec.encodeTenBit] says 10-bit AND the mime is HEVC).
     */
    private fun tenBitMain10(mime: String, tenBit: Boolean): Boolean = mime == "video/hevc" && tenBit

    /** A cancel mid-loop: the honest Cancelled (the engine drops the .tmp). */
    private fun cancelResult(
        codec: MediaCodec,
        muxer: MediaMuxer,
        written: Long,
        frames: Long,
    ): ProxyEncodeResult {
        runCatching { codec.signalEndOfInputStream() }
        runCatching { muxer.release() }
        ProxyLog.d("mcraw cancel after $written/$frames frames")
        return ProxyEncodeResult.Cancelled
    }

    /** The muxer's stop, honestly: false when it could not finish the file. */
    private fun tryMuxerStop(muxer: MediaMuxer): Boolean = try {
        muxer.stop()
        true
    } catch (e: Exception) {
        false
    }

    /**
     * The codec bring-up: Main10 profile when the encode is 10-bit (the
     * encoder's own KEY_PROFILE + KEY_LEVEL pair, [EncoderUtil]'s probed
     * level — the Transformer path's own probe shape), COLOR_FormatSurface,
     * the bitrate/fps/keyframe from the pure spec. Throws IllegalStateException
     * with the honest reason when the device has no encoder for the mime or
     * the format is rejected.
     *
     * (perf-encoder-prewarm) The prewarm pool is consulted FIRST: a warm
     * entry configured for EXACTLY this shape (mime, dims, bitrate, fps
     * hint, GOP, Main10 — [EncoderWarmupPolicy]'s full-field identity) is
     * handed over and this build skips its own create+configure; anything
     * else is an honest miss and the bring-up below runs unchanged
     * (byte-identical). The returned codec is configured, NOT started —
     * the caller's createInputSurface + start sequence is the same either
     * way (start stays OUT of the warm, the Rawr rule).
     */
    private fun createEncoder(
        mime: String,
        w: Int,
        h: Int,
        bitrate: Int,
        fps: Double,
        settings: ProxySettings,
    ): MediaCodec {
        // The prewarm take: only this build's OWN exact shape matches.
        // (The run() gate guarantees a 10-bit HEVC build here — an 8-bit
        // settings build never reaches the MCRAW encoder — so the Main10
        // flag is exactly the format's own HEVC branch below.)
        com.ritim.ritimcraw.export.EncoderWarmupPool.take(
            com.ritim.ritimcraw.export.EncoderWarmupSpec(
                mime = mime,
                width = w,
                height = h,
                bitrateBps = bitrate,
                frameRateHint = ProxyGpuSpec.frameRateHint(fps),
                keyframeIntervalSec = settings.keyFrameIntervalSec,
                tenBitMain10 = mime == "video/hevc",
            ),
        )?.let { return it }
        val f = MediaFormat.createVideoFormat(mime, w, h)
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        val rate = ProxyGpuSpec.frameRateHint(fps)
        f.setInteger(MediaFormat.KEY_FRAME_RATE, rate)
        f.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, settings.keyFrameIntervalSec)
        if (mime == "video/hevc") {
            f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
            // The pool's own rule (field-for-field identity with the warm
            // format): the level is set only when the probe answered one —
            // 0 (no Main10 encoder answered) means the key is OMITTED, the
            // encoder picks its own; never a guessed or zero level.
            val level = main10Level()
            if (level != 0) f.setInteger(MediaFormat.KEY_LEVEL, level)
        }
        // LinearRec709 pixels coded through linearToMcrawProxy are written onto an
        // SDR Rec.709 Surface; without explicit BT.709 tags, Main10 encoders such as
        // c2.qti.hevc.encoder tag the container as bt2020/smpte2084, triggering a
        // spurious BT.2020 -> Rec.709 matrix and gamut shift on playback.
        f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
        f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        val codec = try {
            MediaCodec.createEncoderByType(mime)
        } catch (e: Exception) {
            throw IllegalStateException("no $mime encoder is available on this device")
        }
        try {
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            runCatching { codec.release() }
            throw IllegalStateException("$mime rejected the ${w}x$h proxy format: ${e.message}")
        }
        return codec
    }

    /**
     * The HEVC Main10 level some encoder on this device lists (the
     * highest, via media3's [androidx.media3.transformer.EncoderUtil] —
     * cached per process; the device answer, never a guess). SHARED
     * with the prewarm pool ([EncoderWarmupPool.main10Level]) so the
     * pool's configure and this encoder's own configure set the SAME
     * level — a warm codec must be configured with the format this
     * path would have built, field for field. 0 when no encoder
     * supports Main10 (the caller then fails the build honestly — the
     * MCRAW path has NO h264-fallback marker, unlike the Transformer
     * path: a re-queue decides a fallback, and nothing re-queues from a
     * failed MCRAW build in this version).
     */
    private fun main10Level(): Int =
        com.ritim.ritimcraw.export.EncoderWarmupPool.main10Level()

    private companion object {
        /** MCRAW stores 16-bit RAW samples — always a >8-bit source for the encode-depth decision. */
        const val MCRAW_SOURCE_BIT_DEPTH = 16

        const val DRAIN_TIMEOUT_US = 0L
        const val EOS_POLL_US = 50_000L
        const val EOS_GUARD_POLLS = 400
        const val STUCK_POLLS = 128

        val IDENTITY_WARP_M = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    }
}

/** The clip's measured fps from its own frame timestamps (the metadata pass's own rule). */
internal fun measuredClipFps(clipHandle: Long, frames: Long): Double {
    if (frames < 2) return 30.0
    val first = NativeSource.jniFramePtsUs(clipHandle, 0)
    val last = NativeSource.jniFramePtsUs(clipHandle, (frames - 1).toInt())
    if (first < 0 || last <= first) return 30.0
    return (frames - 1) * 1_000_000.0 / (last - first)
}
