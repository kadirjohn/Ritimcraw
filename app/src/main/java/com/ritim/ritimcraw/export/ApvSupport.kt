package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.timeline.FrameRate

/**
 * WP 8.3 (plan D10) — APV export, API 36+ only. Pure Kotlin: the constants, the trial intent, the
 * bitrate target, the candidate order and the encoder choice. The Android edge is
 * [ApvTrialCodecs] / [ApvSoftMediaWriter]; the hardware writer is [MediaCodecMp4Writer] in its P210
 * buffer mode (the plan's MIME picks it).
 *
 * Shape: APV 422-10 (HDR10 profile for PQ), 10-bit 4:2:2, all-intra, buffer input
 * (COLOR_FormatYUVP210: each sample's 10 bits in the HIGH bits of a 16-bit word). No Surface input
 * in v1 (the timeline's 10-bit path is a buffer path already).
 */
object Apv {
    const val MIME = "video/apv"

    /** Below this API level APV is not offered at all (the option is hidden, never probed). */
    const val MIN_SDK = 36

    /** MediaCodecInfo.CodecProfileLevel.APVProfile422_10 / APVProfile422_10HDR10 (API 36; literal values). */
    const val PROFILE_422_10 = 1
    const val PROFILE_422_10_HDR10 = 0x1000

    /** MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP210 (API 36; literal value). */
    const val COLOR_FORMAT_P210 = 60

    /**
     * The trial / codec name of the Ritimcraw OpenAPV encoder (never a MediaCodec name: the
     * [ApvTrialCodecs] factory routes it to the native encoder, the exporters to [ApvSoftMediaWriter]).
     */
    const val SOFT_ENCODER_NAME = "ritimcraw.openapv.encoder"

    /**
     * Bits per pixel per frame of the APV target (quality set by the codec, not a user bitrate):
     * 2.0 bpp ≈ 124 Mb/s at 1080p30 and ≈ 500 Mb/s at UHD 30 — between the ProRes 422 and 422 HQ
     * rates, where APV's 422-10 profile is visually transparent.
     */
    const val BITS_PER_PIXEL = 2.0

    fun profileFor(tags: ExportColorTags): Int = if (tags is ExportColorTags.Pq) PROFILE_422_10_HDR10 else PROFILE_422_10

    fun bitrateBps(width: Int, height: Int, fps: Double): Int =
        (width.toDouble() * height * fps.coerceAtLeast(1.0) * BITS_PER_PIXEL).coerceAtMost(Int.MAX_VALUE.toDouble()).toInt()

    fun transferOf(tags: ExportColorTags): TrialTransfer = when (tags) {
        ExportColorTags.SDR -> TrialTransfer.SDR709
        ExportColorTags.Hlg -> TrialTransfer.HLG
        ExportColorTags.Pq -> TrialTransfer.PQ
    }

    /** The trial shape an APV export of this size/rate/range must pass (P210 buffer input). */
    fun intent(width: Int, height: Int, rate: FrameRate, tags: ExportColorTags): TrialIntent =
        TrialIntent(
            mime = MIME, width = width, height = height, rate = rate,
            profile = profileFor(tags), bitDepth = 10, chroma = Chroma.C422,
            transfer = transferOf(tags), input = TrialInput.P210,
        )

    /**
     * Trial order (plan: hardware first, then software): every hardware MediaCodec APV encoder in list
     * order, then the Ritimcraw OpenAPV encoder (when this build has it), then any platform software
     * MediaCodec APV encoder as the last resort.
     */
    fun candidates(mediaCodec: List<Pair<String, Boolean>>, softBuilt: Boolean): List<String> {
        val hw = mediaCodec.filter { it.second }.map { it.first }
        val sw = mediaCodec.filter { !it.second }.map { it.first }
        return hw + (if (softBuilt) listOf(SOFT_ENCODER_NAME) else emptyList()) + sw
    }
}

/** Which APV encoder an export uses on this device (or why none). */
sealed interface ApvEncoderChoice {
    /** A MediaCodec encoder passed the trial: [MediaCodecMp4Writer] in P210 buffer mode, by [codecName]. */
    data class MediaCodec(val codecName: String, val hardware: Boolean) : ApvEncoderChoice

    /** The Ritimcraw OpenAPV encoder passed the trial: [ApvSoftMediaWriter] (slow). */
    data object Software : ApvEncoderChoice

    data class Unavailable(val reason: Reason) : ApvEncoderChoice

    enum class Reason {
        /** API level below [Apv.MIN_SDK]: the option is hidden. */
        API_LEVEL,

        /** No MediaCodec APV encoder and no OpenAPV in this build. */
        NO_ENCODER,

        /** Every candidate failed its trial (or a transient failure left none verified). */
        FAILED,
    }

    companion object {
        /**
         * The choice from the trial's best pass ([EncoderTrialProbe.bestFor] over [Apv.candidates]).
         * Pure: [best] null with candidates = every candidate failed; the pass's codec name picks the
         * backend; [isHardware] answers the MediaCodec flag of a passing name.
         */
        fun of(sdkInt: Int, candidates: List<String>, best: TrialResult.Pass?, isHardware: (String) -> Boolean): ApvEncoderChoice =
            when {
                sdkInt < Apv.MIN_SDK -> Unavailable(Reason.API_LEVEL)
                candidates.isEmpty() -> Unavailable(Reason.NO_ENCODER)
                best == null -> Unavailable(Reason.FAILED)
                best.codecName == Apv.SOFT_ENCODER_NAME -> Software
                else -> MediaCodec(best.codecName, isHardware(best.codecName))
            }
    }
}

/**
 * The device's APV choice for the current process, set by whoever ran the trial (the export sheet,
 * WP 8.4) and read by the planner ([ExportPlanner]) and the exporters' writer pick. Null = not
 * verified yet: an APV job then fails its plan with NO_ENCODER (never an unverified encoder).
 */
object ApvEncoderRegistry {
    @Volatile
    var choice: ApvEncoderChoice? = null

    /** True when an APV export would use the OpenAPV writer. */
    fun software(): Boolean = choice is ApvEncoderChoice.Software
}

/**
 * Runs the APV selection: [Apv.candidates] through the trial probe (cached verdicts first), then
 * [ApvEncoderChoice.of]; remembers the result in [ApvEncoderRegistry]. Blocking work behind
 * `suspend`: the caller picks the dispatcher.
 */
class ApvEncoderSelector(
    private val sdkInt: Int,
    private val probe: EncoderTrialProbe,
    private val codecs: CodecFactory,
    private val isHardware: (String) -> Boolean,
) {
    suspend fun select(intent: TrialIntent): ApvEncoderChoice {
        val choice = if (sdkInt < Apv.MIN_SDK) {
            ApvEncoderChoice.Unavailable(ApvEncoderChoice.Reason.API_LEVEL)
        } else {
            ApvEncoderChoice.of(sdkInt, codecs.candidates(intent), probe.bestFor(intent), isHardware)
        }
        ApvEncoderRegistry.choice = choice
        return choice
    }
}

/** The frame kinds of the native APV convert doors (jni_apv.cpp). */
object ApvFrameKind {
    /** byte[] w*h*3, the SDR delivery frame. */
    const val RGB8 = 0

    /** short[] w*h*3, the HDR delivery frame (16-bit signal codes). */
    const val RGB16 = 1

    /** byte[] packed I420 (pre-converted gap/black frames). */
    const val I420 = 2

    /** short[] planar 4:2:0 10-bit ([Yuv10] layout). */
    const val YUV10 = 3

    /** short[] planar 4:2:2 10-bit: Y w*h, Cb cw*h, Cr cw*h (the trial pattern). */
    const val PLANAR422 = 4
}
