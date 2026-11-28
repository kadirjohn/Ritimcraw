package com.ritim.ritimcraw.proxy

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.DefaultVideoFrameProcessor
import androidx.media3.effect.Presentation
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.EncoderUtil
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.ritim.ritimcraw.engine.EncodedOpenOutcome
import com.ritim.ritimcraw.engine.EncodedVideoFormat
import com.ritim.ritimcraw.engine.MediaExtractorTrackReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The GPU/hardware [ProxyEncoder] (G3, the 2026-11-27 GPU brief, Method A):
 * a Media3 `Transformer` transcode — hardware decode -> GLES downscale
 * ([Presentation], the box-free GPU path the old
 * [ProxyMediaCodecEncoder]'s Kotlin CPU loop replaced) -> hardware HEVC
 * encode, all inside Media3's own pipeline, several times faster than
 * realtime (the same shape Klipp's Proxies.kt uses, the owner's other app).
 *
 * WHY this exists: the CPU path is both WRONG and SLOW on the 4K60 10-bit
 * Log clips the proxies are FOR — `copyScaled` reads every sample as one
 * byte (`and 0xFF`) while a 10-bit decoder hands P010 16-bit words, so the
 * old proxy was colored noise; and a per-frame Kotlin box-average over 4K
 * pixels cost ~4 minutes for a 14 s clip. Transformer does the whole
 * decode-scale-encode on the GPU/hardware codecs with no JVM pixel copy at
 * all — the broken per-byte read cannot happen by construction.
 *
 * Contract with the engine ([ProxyBuildEngine]), identical to the CPU path:
 *  - the whole proxy video lands in [ProxyWriteHandle.videoFile] (the
 *    cache's `.tmp` path — Transformer writes the MP4 there directly, the
 *    muxer output format is Media3's own DefaultMuxer);
 *  - progress: [onProgress] frames are APPROXIMATED from Transformer's own
 *    percent (done = percent * frameCount / 100) — and Media3's percent is
 *    CLAMPED at 99 while running (1.5.1's ExoPlayerAssetLoader), so the
 *    loop can never walk the build to its full count: the FINAL step
 *    (done = frameCount) is forwarded after the latch, on the engine's own
 *    thread, only for the Ok outcome; the commit gate is the engine's
 *    frame-count check against [Transformer listener]'s
 *    [ExportResult.videoFrameCount], reported exactly;
 *  - cancel: [Transformer.cancel] on the first [isCancelled] poll, then the
 *    listener returns [ProxyEncodeResult.Cancelled] (the partial `.tmp` is
 *    the engine's to drop);
 *  - the honest fallback: a 10-bit HEVC failure (no Main10 encoder, encoder
 *    rejected the format) reports [ProxyEncodeResult.Failed] carrying the
 *    `h264-fallback` marker — the engine's caller (AppNav) is the one that
 *    may re-queue with [ProxyGpuSpec.h264FallbackSettings] (a NEW signature,
 *    never a silent swap inside the failed build — the plan's section 4).
 *
 * The encode parameters themselves live in the JVM-tested [ProxyGpuSpec]
 * (bitrate, keyframe interval, frame-rate hint, profile decision); this
 * class only assembles Media3's objects around them.
 *
 * Threading (the 2026-11-28 device fix, from the owner's 23:52 finding):
 * Media3 1.5.1's [Transformer] verifies on every public entry point that
 * the CALLING thread's `Looper.myLooper()` is the looper given to its
 * Builder — the 1.5.1 bytecode gates `start`, `getProgress`, `cancel` and
 * `removeAllListeners` (and the listener add/remove methods; the Builder's
 * own `addListener` is NOT gated). The device run hit exactly that gate
 * (`ritim-proxy: failed reason=Transformer is accessed on the wrong
 * thread.`) because `start` was called from the engine's build thread
 * (the [com.ritim.ritimcraw.proxy.ProxyRuntime] work coroutine,
 * Dispatchers.Default — a thread with no looper); the swallowed
 * `getProgress`/`cancel` verifications were the same defect, silently (no
 * progress frames, a cancel that only ever timed out). The contract now:
 * every gated call is POSTED to the per-build HandlerThread's looper
 * (queue order puts a cancel after the start; the listeners fire there
 * too), while the await/poll loop — `done.await`, `isCancelled`,
 * `onProgress`, `pacer` — stays on the engine's thread: the latch and the
 * atomics make the handoff safe, and that loop must never move onto the
 * looper itself (the listener that releases the latch is dispatched BY
 * that same looper — a loop there would deadlock it). A `start` that
 * throws inside its post is translated into the honest
 * [ProxyEncodeResult.Failed] and releases the latch: an uncaught throw on
 * a HandlerThread kills the whole process, and a swallowed one would hang
 * the poll loop forever. A dedicated HandlerThread is still created per
 * build and shut down after — no shared state between builds.
 *
 * DEVICE-DEPENDENT (all "doğrulanmadı" in the report): the real speed, the
 * Main10 encoder's presence, the actual GOP the device emits, and the
 * visual fidelity of the GPU round trip (the owner's morning device run is
 * the only eye that may judge pixels).
 */
@OptIn(UnstableApi::class)
internal class ProxyTransformerEncoder(
    /** The app context Media3 needs (encoder lookup, GL context, content resolver). */
    private val context: Context,
    /**
     * A FRESH read-only descriptor of the source clip [spec] names, opened
     * per build (the per-open fd discipline of every other path). A negative
     * return is an honest open failure.
     */
    private val openFd: (spec: ProxyBuildSpec) -> Int,
) : ProxyEncoder {

    override fun run(
        spec: ProxyBuildSpec,
        handle: ProxyWriteHandle,
        onProgress: (framesDone: Long, framesTotal: Long) -> Unit,
        isCancelled: () -> Boolean,
        pacer: () -> Unit,
    ): ProxyEncodeResult {
        // The probe fd: walked once by the extractor for the source's own
        // facts (bit depth, measured fps, size), then adopted and closed by
        // the reader — the per-open fd discipline (a descriptor's offset
        // moves during extraction, so it is never shared).
        val probeFd = openFd(spec)
        if (probeFd < 0) return ProxyEncodeResult.Failed("the clip could not be opened (descriptor refused)")

        val reader = MediaExtractorTrackReader()
        val source: EncodedVideoFormat
        val frames: Long
        val fps: Double
        try {
            val opened = reader.open(probeFd)
            if (opened is EncodedOpenOutcome.Failed) {
                return ProxyEncodeResult.Failed(com.ritim.ritimcraw.engine.EncodedErrors.openFailure(opened.kind, opened.detail))
            }
            val info = opened as EncodedOpenOutcome.Opened
            source = info.format
            frames = info.index.frameCount.toLong()
            if (frames <= 0L) return ProxyEncodeResult.Failed("the clip holds no video frames")
            fps = measuredFps(info.index.ptsUs)
        } finally {
            runCatching { reader.release() }
        }

        // The pure decisions (JVM-tested): bitrate, keyframe, profile. The
        // Main10 probe runs BEFORE the transcode fd is opened — an early
        // return must never leak a descriptor (the 2026-11-28 device-set
        // fix: the old order opened the fd and then returned past it).
        val settings = spec.settings
        val tenBit = ProxyGpuSpec.encodeTenBit(settings.bitDepth, source.color.declaredBitDepth)
        val mime = if (tenBit) MimeTypes.VIDEO_H265 else settings.codec
        // Prefer the direct YUV-to-YUV C++/MediaCodec path whenever the device supports
        // YUV buffer input (COLOR_FormatYUVP010 for 10-bit; YUV420Flexible for 8-bit) so
        // untagged Mi-Log BT.2020 Full clips avoid Media3's 8-bit SDR BT.709 conversion.
        if (ProxyYuvEncoder.supports(mime, tenBit)) {
            return ProxyYuvEncoder(openFd).run(spec, handle, onProgress, isCancelled, pacer)
        }
        // No 10-bit encoder on this device: the honest 8-bit H.264 fallback
        // is this build's OWN decision to make here (the plan's fallback is
        // a NEXT-build settings change when the ENCODE fails mid-run; a
        // missing encoder is knowable before the build starts, and falling
        // before starting wastes no battery on a doomed attempt).
        if (tenBit && !hasMain10Encoder()) {
            return ProxyEncodeResult.Failed(
                "no HEVC Main10 encoder on this device (h264-fallback candidate: " +
                    "re-queue with 8-bit H.264 settings)",
            )
        }

        // The transcode fd: a SECOND fresh descriptor for Media3 itself (the
        // probe's fd died with the reader). The raw int is adopted below
        // into the FileDescriptorDataSource this build reads through —
        // detached by the opener, kept for the whole transcode, closed in
        // the finally (the per-open fd discipline of every other path).
        val fd = openFd(spec)
        if (fd < 0) return ProxyEncodeResult.Failed("the clip could not be opened (descriptor refused)")

        val bitrate =
            if (mime == MimeTypes.VIDEO_H265) ProxyGpuSpec.hevcBitrateBps(fps)
            else ProxyGpuSpec.h264BitrateBps(fps)
        val main10Level = if (tenBit) main10ProfileLevel() else null
        val encoderSettingsBuilder = VideoEncoderSettings.Builder()
            .setBitrate(bitrate)
            .setiFrameIntervalSeconds(ProxyGpuSpec.iFrameIntervalSeconds(settings))
        if (main10Level != null) {
            encoderSettingsBuilder.setEncodingProfileLevel(main10Level.first, main10Level.second)
        }
        val encoderSettings = encoderSettingsBuilder.build()
        val encoderFactory = DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(encoderSettings)
            .setEnableFallback(true)
            .build()

        // The downscale effects: the Presentation must ask for the CPU
        // path's own output size ([ProxyGpuSpec.gpuOutputSize] ->
        // createForWidthAndHeight, SCALE_TO_FIT) — NOT createForHeight
        // (shortSide): a portrait clip's LONG axis is its height, so a
        // height pin collapses the width to a fraction of the short side
        // (2160x3840 -> 304x1080 instead of 1080x1920; Presentation's own
        // configure() runs the aspect fix AFTER the requested size, and the
        // scale it applies can only shrink further). The portrait
        // ScaleAndRotate scale is recomputed against THAT width: the width
        // scale walks the source's width to the target's width, the
        // Presentation then pins both axes exactly.
        // ROTATION: Media3 feeds the GL pipeline the DECODED, upright frame
        // (getDecodedSize swaps the axes for a 90/270 track), so the
        // geometry — and the portrait decision — is made on the UPRIGHT
        // axes, never the container's raw track axes (a portrait-held shot
        // stored as 3840x2160 + rotation 90 decodes to 2160x3840; the
        // majority of phone clips).
        val target = ProxyGpuSpec.gpuOutputSize(
            source.width, source.height, source.orientationDeg, settings.shortSide,
        )
        val uprightW = if (source.orientationDeg % 180 != 0) source.height else source.width
        val uprightH = if (source.orientationDeg % 180 != 0) source.width else source.height
        val videoEffects = ArrayList<androidx.media3.common.Effect>()
        if (ProxyGpuSpec.isPortrait(uprightW, uprightH)) {
            videoEffects.add(
                ScaleAndRotateTransformation.Builder()
                    .setScale(
                        // against the UPRIGHT (decoded) axes — the frame the
                        // GL pipeline actually scales (a 90/270 track's
                        // decoded frame already carries the swap)
                        target.first.toFloat() / uprightW,
                        target.second.toFloat() / uprightH,
                    )
                    .build(),
            )
        }
        videoEffects.add(
            Presentation.createForWidthAndHeight(
                target.first,
                target.second,
                Presentation.LAYOUT_SCALE_TO_FIT,
            ),
        )
        val effects = androidx.media3.transformer.Effects(emptyList(), videoEffects)
        // EACCES fix (the 2026-11-28 device evidence: FileDataSource re-opens
        // the /proc/self/fd/<n> URI as a RandomAccessFile PATH, and scoped
        // storage refuses the re-open — ERROR_CODE_IO_NO_PERMISSION /
        // EACCES /proc/self/fd/149). The fd contract is KEPT instead: the
        // adopted descriptor is read DIRECTLY, through Media3's own
        // [FileDescriptorDataSource] (FileInputStream + lseek over the
        // descriptor — no path, no re-open, seeking intact for the
        // extractor-backed asset loader), wired in with a custom
        // DataSource.Factory -> DefaultMediaSourceFactory ->
        // ExoPlayerAssetLoader.Factory -> setAssetLoaderFactory. The
        // MediaItem URI is an inert label: the data source never looks at
        // it (the extractor sniffs the real format from the bytes).
        val sourcePfd = android.os.ParcelFileDescriptor.adoptFd(fd)
        val dataSourceFactory = androidx.media3.datasource.DataSource.Factory {
            androidx.media3.datasource.FileDescriptorDataSource(
                sourcePfd.fileDescriptor,
                /* offset = */ 0L,
                /* length = */ -1L, // self-measured from the channel's size()
            )
        }
        val mediaSourceFactory = androidx.media3.exoplayer.source.DefaultMediaSourceFactory(dataSourceFactory)
        val assetLoaderFactory = androidx.media3.transformer.ExoPlayerAssetLoader.Factory(
            context,
            androidx.media3.transformer.DefaultDecoderFactory.Builder(context).build(),
            androidx.media3.common.util.Clock.DEFAULT,
            mediaSourceFactory,
        )
        val item = EditedMediaItem.Builder(MediaItem.fromUri(SOURCE_LABEL_URI))
            .setRemoveAudio(true) // the proxy plays no sound of its own (plan section 1)
            .setFrameRate(ProxyGpuSpec.frameRateHint(fps))
            .setEffects(effects)
            .build()
        val composition = Composition.Builder(
            EditedMediaItemSequence.Builder(item).build(),
        )
            .setHdrMode(Composition.HDR_MODE_KEEP_HDR) // SDR input (untagged Mi-Log): no tone mapping, codes travel
            .build()

        // Transformer wants a Looper it does not share with the build thread —
        // and 1.5.1's thread gate makes every public call arrive ON it (see
        // the KDoc above): the gated calls are posted through this Handler.
        val thread = android.os.HandlerThread("proxy-transformer").apply { start() }
        val handler = android.os.Handler(thread.looper)
        val done = CountDownLatch(1)
        val outcome = AtomicReference<ProxyEncodeResult?>(null)
        val transformerRef = AtomicReference<Transformer?>(null)
        val started = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            val transformer = Transformer.Builder(context)
                .setVideoMimeType(mime)
                .setVideoFrameProcessorFactory(
                    DefaultVideoFrameProcessor.Factory.Builder().build(),
                )
                .setAssetLoaderFactory(assetLoaderFactory) // the fd-direct read (EACCES fix)
                .setEncoderFactory(encoderFactory)
                .setLooper(thread.looper)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        // The engine's commit gate is frames WRITTEN vs the
                        // spec's frame count; the honest number here is
                        // Media3's own videoFrameCount (0 = nothing came out).
                        val wrote = exportResult.videoFrameCount.toLong()
                        outcome.set(
                            if (wrote == frames) ProxyEncodeResult.Ok
                            else ProxyEncodeResult.Failed(
                                "the encode ended after $wrote of $frames frames (short build)",
                            ),
                        )
                        // NOTE: the LAST progress step is NOT forwarded from
                        // here — it happens on the engine's own thread after
                        // the latch (see the loop below): this listener must
                        // never touch onProgress, or a stale 99 % step from
                        // the polling loop could overwrite the final count.
                        done.countDown()
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException,
                    ) {
                        // The signature line the device log is searched for:
                        // the EACCES /proc/self/fd failure carried Media3's
                        // own ERROR_CODE_IO_NO_PERMISSION (the owner's
                        // 2026-11-28 debug log) — errorCodeName keeps that
                        // recognizable if it ever comes back.
                        val reason = "the transformer failed: ${exportException.errorCodeName} ${exportException.message}"
                        val marked =
                            if (tenBit && mime == MimeTypes.VIDEO_H265) "$reason (h264-fallback candidate: re-queue with 8-bit H.264 settings)"
                            else reason
                        outcome.set(ProxyEncodeResult.Failed(marked))
                        done.countDown()
                    }
                })
                .build()
            transformerRef.set(transformer)

            // The gate (KDoc above): `start` is a guarded call, so it is
            // POSTED to the looper thread instead of run here. An exception
            // inside the post cannot propagate to this thread, so it is
            // translated into the honest Failed outcome AND releases the
            // latch — otherwise the poll loop below would wait forever (or,
            // uncaught, a HandlerThread throw would kill the process). A
            // post that returns false (a dead looper) is the same story: the
            // listener would never fire, so the failure is reported here.
            if (!handler.post {
                    try {
                        transformer.start(composition, handle.videoFile.absolutePath)
                        started.set(true)
                    } catch (e: Exception) {
                        outcome.compareAndSet(
                            null,
                            ProxyEncodeResult.Failed("the transformer refused to start: ${e.message}"),
                        )
                        done.countDown()
                    }
                }
            ) {
                outcome.compareAndSet(
                    null,
                    ProxyEncodeResult.Failed("the transformer's looper refused the start (dead thread)"),
                )
                done.countDown()
            }

            // Cancel must arrive AFTER the start on the looper's own queue: a
            // cancel that ran first would hit 1.5.1's null
            // `transformerInternal` and return without stopping anything,
            // then the start would run anyway. One flag, set-and-never-cleared,
            // keeps every later cancel behind the queued start (the looper
            // runs its posts FIFO); Transformer itself is thread-safe for a
            // cancel that arrives after a running start.
            val cancelPosted = java.util.concurrent.atomic.AtomicBoolean(false)
            fun postCancel() {
                if (cancelPosted.compareAndSet(false, true)) {
                    handler.post { runCatching { transformer.cancel() } }
                }
            }

            // getProgress is a guarded call too, so each poll round-trips the
            // looper: the posted lambda writes the holder and the state, the
            // latch's release is the happens-before edge THIS thread reads
            // through. A DEAD looper fails the post and returns false — it
            // does NOT throw, so an onFailure branch alone would leave the
            // latch un-counted and this await hung FOREVER (the 2026-11-28
            // deadlock finding): the post's return value is checked
            // directly, and the await itself carries a deadline so a lost
            // round-trip degrades to "no progress this tick" instead of a
            // hang (the shape is [ProxyGpuSpec.awaitPosted], JVM-tested).
            val holder = ProgressHolder()
            fun pollProgress(): Int {
                val released = java.util.concurrent.CountDownLatch(1)
                val state = AtomicReference(Transformer.PROGRESS_STATE_UNAVAILABLE)
                ProxyGpuSpec.awaitPosted(
                    post = { handler.post { runCatching { state.set(transformer.getProgress(holder)) }; released.countDown() } },
                    released = released,
                    timeoutMs = 500L,
                )
                return state.get()
            }

            // Progress + cancel loop: poll Transformer's own percent, forward
            // it as (approximate) frames, and honor the engine's cancel flag
            // by Transformer.cancel() — both of those guarded calls are POSTED
            // to the looper thread (the listener then fires there and
            // releases the latch; a stuck cancel falls through the deadline
            // below). The loop itself stays on this thread: the latch and the
            // atomics make that safe, and moving it onto the looper would
            // deadlock it (the listener that releases the latch is dispatched
            // by that same looper).
            // Media3's percent never reaches 100 while running (1.5.1's
            // ExoPlayerAssetLoader clamps at Math.min(percent, 99) and goes
            // UNAVAILABLE at the end), so the poll loop only ever walks
            // 0..99 here — the FINAL full-count step is forwarded after the
            // latch, below, on this same thread.
            // No deadline on the success path: a build runs as long as the
            // device needs (the power policy interrupts through isCancelled).
            var lastPercent = -1
            while (!done.await(200L, TimeUnit.MILLISECONDS)) {
                if (isCancelled()) {
                    postCancel()
                    if (!done.await(3_000L, TimeUnit.MILLISECONDS)) {
                        outcome.compareAndSet(null, ProxyEncodeResult.Cancelled)
                        done.countDown()
                    }
                    break
                }
                val state = pollProgress()
                if (state == Transformer.PROGRESS_STATE_AVAILABLE && holder.progress != lastPercent) {
                    lastPercent = holder.progress
                    val doneFrames = (lastPercent.toLong() * frames) / 100L
                    onProgress(doneFrames, frames)
                    pacer()
                }
            }
            done.await()
            val result = outcome.get()
                ?: ProxyEncodeResult.Failed("the transformer ended without a result")
            // The FINAL progress step (99 -> 100): Media3's running percent is
            // clamped at Math.min(percent, 99) and goes UNAVAILABLE at the end
            // (1.5.1's ExoPlayerAssetLoader.getProgress), so the poll loop
            // above can never walk the build to its full count. Without this
            // step the engine's exact-equality commit gate drops every
            // COMPLETED build as "short". It is forwarded HERE — on this
            // thread, after the latch — so onProgress keeps ONE writer (this
            // loop) and the engine reads the final count before its commit.
            if (result == ProxyEncodeResult.Ok) {
                onProgress(frames, frames)
                pacer()
            }
            // a cancel that raced a completion: the cancel wins (the .tmp is
            // dropped by the engine either way, never committed half)
            return if (isCancelled() && result == ProxyEncodeResult.Ok) ProxyEncodeResult.Cancelled else result
        } catch (e: IllegalStateException) {
            return ProxyEncodeResult.Failed(e.message ?: "the proxy encode failed")
        } catch (e: Exception) {
            return ProxyEncodeResult.Failed("the proxy encode failed: ${e.message}")
        } finally {
            // removeAllListeners is a guarded call too (same 1.5.1 gate), so
            // the cleanup is posted behind whatever is still queued (the
            // looper runs it before quitSafely's own termination message).
            if (started.get() || transformerRef.get() != null) {
                runCatching { handler.post { runCatching { transformerRef.get()?.removeAllListeners() } } }
            }
            thread.quitSafely()
            // the transcode fd: adopted from its int by us, closed by us
            // (the FileDescriptorDataSource's own close() may already have
            // shut the descriptor — a ParcelFileDescriptor's second close
            // is the no-op this runCatching tolerates)
            runCatching { sourcePfd.close() }
        }
    }

    // ---- the encoder probes (device questions, cached per process by Media3) ----

    /** Some hardware HEVC encoder takes the Main10 profile at any level. */
    private fun hasMain10Encoder(): Boolean = main10ProfileLevel() != null

    /**
     * (profile, level) for HEVC Main10 on this device, or null when no
     * encoder supports it (Klipp's `tenBitProfile` probe, on Media3's own
     * [EncoderUtil] — the cached per-process answer).
     */
    private fun main10ProfileLevel(): Pair<Int, Int>? = runCatching {
        val profile = android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
        EncoderUtil.getSupportedEncoders(MimeTypes.VIDEO_H265).firstNotNullOfOrNull { info ->
            val level = EncoderUtil.findHighestSupportedEncodingLevel(info, MimeTypes.VIDEO_H265, profile)
            if (level != EncoderUtil.LEVEL_UNSET) profile to level else null
        }
    }.getOrNull()

    /**
     * The MediaItem's inert URI label (EACCES fix, 2026-11-28): the old
     * `file:///proc/self/fd/<n>` URI let Media3's FileDataSource re-open the
     * descriptor's PATH as a RandomAccessFile — and scoped storage refuses
     * that re-open (`EACCES /proc/self/fd/149`,
     * ERROR_CODE_IO_NO_PERMISSION). The bytes now flow straight from the
     * adopted descriptor through [FileDescriptorDataSource] (see
     * [dataSourceFactory] in [run]); this label is never resolved to
     * anything — the data source reads it as a keyless DataSpec and the
     * extractor sniffs the real format from the bytes themselves.
     */
    private companion object {
        val SOURCE_LABEL_URI: Uri = Uri.parse("file:///ritim-proxy-source")
    }
}
