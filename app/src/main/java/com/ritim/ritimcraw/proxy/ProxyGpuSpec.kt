package com.ritim.ritimcraw.proxy

/**
 * The GPU (Transformer) proxy path's own pure decisions (docs/PROXY_PLAN.md
 * section 2.1, the 2026-11-27 GPU brief): what the hardware encode asks for,
 * derived from the source's own facts. Every value here is JVM-tested; the
 * [ProxyTransformerEncoder] adapter only EXECUTES it (the thin-adapter
 * contract: Media3 cannot run on the JVM, so no decision may live there).
 *
 * The brief's numbers, verbatim:
 *  - codec: HEVC ("video/hevc", [ProxySettings.codec]) with Main10 for a
 *    10-bit source; an 8-bit fallback to H.264 ONLY when the 10-bit HEVC
 *    attempt fails on the device (the honest fallback the plan's section 2.1
 *    names — which codec actually ran is a SIGNATURE question, never a
 *    silent swap inside one build);
 *  - bitrate: ~12 Mbit/s H.264-equivalent at 1080p, HEVC ≈ 70 % of that
 *    (Klipp's own reference numbers, `Proxies.bitrate`), scaling with the
 *    frame rate (a 1080p60 proxy carries twice the frames of a 1080p30 one);
 *  - keyframe interval: 0.5 s ([ProxySettings.keyFrameIntervalSec], B2 12-parity — Klipp's
 *    "dense keyframes" seek rule);
 *  - B-frames: off (the plan's section 2.1 "B-kare | kapalı"; Transformer's
 *    DefaultEncoderFactory does not request them either);
 *  - audio: never (the proxy is video-only, [EditedMediaItem.setRemoveAudio]);
 *  - PTS: the source's own frame timestamps, birebir — the proxy's frame N
 *    is the source's frame N (Transformer preserves input PTS unchanged
 *    when no speed/trim effect is applied; the engine's frame-count gate
 *    [ProxyBuildEngine] catches any deviation at commit time).
 *
 * The OLD CPU path's bitrate table ([ProxyBitrate], ~20 Mbit/s at 1080p30)
 * stays as it is — it belongs to the legacy [ProxyMediaCodecEncoder] and its
 * signature class; the GPU path is a NEW encode identity
 * [PROXY_ENCODER_VERSION] 2, so every older (broken, 10-bit-garbled) proxy
 * is stale by signature and never played again.
 */
object ProxyGpuSpec {

    /** The brief's reference: 12 Mbit/s H.264 at 1080p (the "Normal" of Klipp's quality ladder). */
    const val REFERENCE_MBPS_1080P_H264 = 12.0

    /** HEVC asks ≈ 70 % of the H.264 number for the same quality (Klipp's own factor). */
    const val HEVC_BITRATE_FACTOR = 0.7

    /** The reference frame rate the 12 Mbit/s number assumes. */
    const val REFERENCE_FPS = 30.0

    /** The clamp: the ask stays inside 1..100 Mbit/s, never a 0 or a runaway value. */
    const val MAX_MBPS = 100.0

    /**
     * VBR target in bits per second for a HEVC proxy at [fps]. The proxy is
     * always ~1080p (the downscale contract), so the reference IS the proxy's
     * own size and only the frame rate scales the ask. An unknown fps
     * (<= 0) falls back to the reference 30 honestly, exactly like
     * [ProxyBitrate.bps] does for the CPU path.
     */
    fun hevcBitrateBps(fps: Double): Int {
        val f = if (fps > 0.0) fps else REFERENCE_FPS
        val h264Mbps = REFERENCE_MBPS_1080P_H264 * f / REFERENCE_FPS
        val hevcMbps = (h264Mbps * HEVC_BITRATE_FACTOR).coerceIn(HEVC_BITRATE_FACTOR, MAX_MBPS)
        return Math.round(hevcMbps * 1_000_000.0).toInt()
    }

    /**
     * The 8-bit H.264 fallback's bitrate: the same frame-rate scaling WITHOUT
     * the HEVC factor (the plan's "12 Mbit/s H.264 eşdeğeri" row).
     */
    fun h264BitrateBps(fps: Double): Int {
        val f = if (fps > 0.0) fps else REFERENCE_FPS
        val mbps = (REFERENCE_MBPS_1080P_H264 * f / REFERENCE_FPS).coerceIn(1.0, MAX_MBPS)
        return Math.round(mbps * 1_000_000.0).toInt()
    }

    /**
     * The frame rate the encoder is configured with, as Transformer's
     * EditedMediaItem wants it (an Int frame rate hint): the source's own
     * measured rate, rounded to the nearest whole frame. A degenerate or
     * unknown rate falls back to 30 honestly (the same rule as
     * [ProxyBitrate.bps]); the value is a HINT for the encoder's
     * frame-rate key, never a resampler (PTS stay the source's own).
     */
    fun frameRateHint(fps: Double): Int {
        if (fps <= 0.0) return REFERENCE_FPS.toInt()
        return Math.round(fps).toInt().coerceAtLeast(1)
    }

    /**
     * The encode's bit depth for one build (pure): 10 when the SOURCE is
     * 10-bit (never an upconvert for 8-bit sources — the plan's
     * "8->10 yükseltme yapılmaz"), 8 for an 8-bit source.
     */
    fun encodeBitDepth(sourceBitDepth: Int): Int = if (sourceBitDepth > 8) 10 else 8

    /**
     * True when the encode should ask for the HEVC Main10 profile (a 10-bit
     * source). The Main10-profile CONSTANT (0x2) is applied by the adapter
     * through [androidx.media3.transformer.VideoEncoderSettings.Builder.
     * setEncodingProfileLevel] after [androidx.media3.transformer.EncoderUtil]
     * confirms some encoder supports it; this function only carries the
     * pure decision.
     */
    fun main10(sourceBitDepth: Int): Boolean = encodeBitDepth(sourceBitDepth) == 10

    /**
     * The honest FALLBACK decision when a 10-bit HEVC build fails on the
     * device (the plan section 4: "HEVC yoksa H.264 geri dönüşü imzaya
     * yazılır"): the NEXT build runs 8-bit H.264 — a DIFFERENT signature
     * ([ProxySettings.bitDepth] 8 + codec "video/avc"), never a silent swap
     * inside the failed one. This function answers "should the next attempt
     * fall back": yes exactly once, from a 10-bit HEVC settings set; an
     * 8-bit H.264 failure has nothing to fall back to (the answer is no).
     */
    fun shouldFallBackToH264(settings: ProxySettings): Boolean =
        settings.bitDepth > 8 && settings.codec == "video/hevc"

    /**
     * The fallback settings themselves: 8-bit H.264, same short side, same
     * keyframe interval, the bitrate class re-labeled so the signature
     * honestly differs from the failed 10-bit attempt.
     */
    fun h264FallbackSettings(settings: ProxySettings): ProxySettings = settings.copy(
        codec = "video/avc",
        bitDepth = 8,
        bitrateClass = settings.bitrateClass + "-fallback-h264",
    )

    /**
     * The encode's keyframe interval in SECONDS as Transformer wants it
     * (a Float): the settings' own interval (B2: 0.5 s — Klipp's dense-keyframe
     * seek rule), kept as pure data here so the adapter applies no rounding
     * of its own.
     */
    fun iFrameIntervalSeconds(settings: ProxySettings): Float =
        settings.keyFrameIntervalSec

    /**
     * True when the source is portrait (width < height). The adapter then
     * needs the width scale ([portraitScale]) — the axis a height-pinning
     * Presentation cannot reach for a portrait clip.
     */
    fun isPortrait(sourceWidth: Int, sourceHeight: Int): Boolean = sourceWidth < sourceHeight

    /**
     * The portrait path's width scale: the source's WIDTH becomes the short
     * side, the height follows. The adapter applies this as a
     * ScaleAndRotateTransformation BEFORE the Presentation effect, and the
     * Presentation must then be [gpuOutputSize]-driven (NOT
     * createForHeight(shortSide) — for a portrait clip that pins the LONG
     * axis to the short-side value and collapses the width to a fraction of
     * it, 2160x3840 -> 304x1080 instead of 1080x1920).
     */
    fun portraitScale(sourceWidth: Int, sourceHeight: Int, shortSide: Int): Float {
        require(sourceWidth > 0 && sourceHeight > 0) { "empty frame (${sourceWidth}x$sourceHeight)" }
        require(shortSide > 0) { "shortSide must be positive" }
        return shortSide.toFloat() / sourceWidth
    }

    /**
     * The exact (width, height) the GPU path's Presentation asks Media3 for
     * — the CPU path's own [ProxyDownscale.outputSize] answer, verbatim:
     * short side pinned to [shortSide] (both orientations), aspect kept,
     * even dimensions (the encoder contract), never an upscale. The adapter
     * turns this into `Presentation.createForWidthAndHeight(w, h,
     * LAYOUT_SCALE_TO_FIT)`; for a portrait source the ScaleAndRotate scale
     * is recomputed against THIS width (see [portraitScale] — the pair must
     * be applied together, never scale-for-createForHeight).
     *
     * ROTATION (the 2026-11-28 device finding, the majority of phone
     * clips): Media3 feeds the GL pipeline the DECODED frame with the
     * rotation already applied (getDecodedSize swaps the axes for a 90/270
     * track), so the geometry the encode must ask for is the UPRIGHT
     * frame's, not the container's raw track axes — a portrait-held shot
     * stored as 3840x2160 + rotation 90 decodes to 2160x3840 in the
     * pipeline. [orientationDeg] % 180 != 0 swaps the axes before the
     * downscale math; the CPU path's own numbers stay the answer for an
     * unrotated clip.
     */
    fun gpuOutputSize(
        sourceWidth: Int,
        sourceHeight: Int,
        orientationDeg: Int,
        shortSide: Int,
    ): Pair<Int, Int> {
        val swapped = orientationDeg % 180 != 0
        val w = if (swapped) sourceHeight else sourceWidth
        val h = if (swapped) sourceWidth else sourceHeight
        return ProxyDownscale.outputSize(w, h, shortSide)
    }

    /**
     * True when the encode should ask for 10-bit (HEVC Main10): BOTH the
     * build's own settings (the fallback re-queue carries bitDepth 8 — it
     * must be honored, not overridden by the source) AND the source's own
     * depth (never an 8->10 upconvert; a 10-bit source never silently drops
     * to 8 either).
     */
    fun encodeTenBit(settingsBitDepth: Int, sourceBitDepth: Int): Boolean =
        settingsBitDepth > 8 && encodeBitDepth(sourceBitDepth) > 8

    /**
     * The poll round-trip's wait (the 2026-11-28 deadlock fix): a posted
     * lambda signals [released] when it ran; a post that returns false (a
     * DEAD looper) never throws — so the waiter must hear "false" as an
     * immediate release, and the await itself must carry a deadline. This
     * pure helper is the whole shape: it answers whether the posted body
     * RAN inside [timeoutMs] — a refused post (false) is NOT a run, so the
     * answer is false the moment the queue refuses it, and the latch is
     * still released so a naive await cannot hang; a post that never runs
     * degrades to "no" at the deadline instead of hanging the caller.
     */
    fun awaitPosted(
        post: () -> Boolean,
        released: java.util.concurrent.CountDownLatch,
        timeoutMs: Long,
    ): Boolean {
        val queued = post()
        if (!queued) {
            released.countDown() // a dead looper: fall through, never hang
            return false // refused is not a run
        }
        return released.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    }
}
