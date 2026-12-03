package com.ritim.ritimcraw.export

import android.media.MediaCodecInfo
import android.media.MediaFormat
import com.ritim.ritimcraw.export.hevc.HdrStaticInfoCta

/**
 * The encoder format of one export as plain data (plan 7.5, package E1b).
 * [values] maps a MediaFormat key to its Int or Float; the writer copies it
 * into a real MediaFormat ([MediaCodecMp4Writer]). Keeping the decision as
 * a Map built by [ExportFormats] makes "which key did the choice set" a
 * JVM test: MediaFormat itself cannot run off-device (framework stubs
 * throw), but the key names and MediaCodecInfo ints are compile-time
 * constants, so they inline and this file runs on the JVM.
 *
 * (feat-hdr10-export) [byteValues] is the BYTE channel the HDR10 contract
 * needs: MediaFormat's KEY_HDR_STATIC_INFO takes a ByteBuffer, not a
 * number, so the pure decision carries the 25-byte CTA-861.3 Type 1 blob
 * as raw bytes and the writer wraps it (setByteBuffer). Empty for every
 * SDR/HLG plan — those never set the key.
 */
data class FormatSpec(
    val mime: String,
    /** Video: the encode size. Audio: 0 (the rate/channels are in [values]). */
    val width: Int,
    val height: Int,
    val values: Map<String, Number>,
    /** BYTE-valued keys (HDR10's hdr-static-info); the writer setByteBuffers them. */
    val byteValues: Map<String, ByteArray> = emptyMap(),
) {
    fun int(key: String): Int? = values[key] as? Int
    fun float(key: String): Float? = values[key] as? Float
}

object ExportFormats {

    /**
     * The video MediaFormat for [plan]. [surface] true = COLOR_FormatSurface
     * (frames arrive through the encoder's input Surface), false = the
     * YUV420 flexible Image API.
     *
     * A legacy plan (a job queued before E1, [ExportPlan.isLegacy]) emits
     * exactly the keys the writer always set (no KEY_BITRATE_MODE), so old
     * jobs produce the same encoder configuration as before.
     *
     * Colors: SDR is BT.709 limited range with the SDR transfer (the
     * YuvConverter's matrix). HLG/HDR10/DV are not selectable yet; the
     * planner resolves them to SDR, so this builder only ever sees SDR.
     */
    fun video(plan: ExportPlan, surface: Boolean, p010: Boolean = false, p210: Boolean = false): FormatSpec {
        // 10-bit frames come from the GPU encoder-surface path, or (WP 5.9)
        // the timeline's 10-bit buffer path ([p010]: real 10-bit samples from
        // the project stage), or (WP 8.3) the APV P210 buffer path ([p210]: the
        // writer converts every frame to 10-bit 4:2:2 itself). An 8-bit CPU
        // frame in a 10-bit format would be a lie.
        require(!(plan.bitDepth == 10 && !surface && !p010 && !p210)) { "10-bit needs the encoder-Surface, P010 or P210 input" }
        val v = LinkedHashMap<String, Number>()
        v[MediaFormat.KEY_COLOR_FORMAT] = if (surface) {
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
        } else if (p210) {
            Apv.COLOR_FORMAT_P210
        } else if (p010 && plan.bitDepth == 10) {
            EncoderFacts.P010
        } else {
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        }
        v[MediaFormat.KEY_BIT_RATE] = plan.bitrateBps
        if (!plan.isLegacy) {
            v[MediaFormat.KEY_BITRATE_MODE] = plan.effective.rateMode.mediaCodecMode
            if (plan.effective.rateMode == ExportRateMode.CQ) v[MediaFormat.KEY_QUALITY] = CQ_QUALITY
        }
        v[MediaFormat.KEY_FRAME_RATE] = frameRateValue(plan.fps)
        v[MediaFormat.KEY_I_FRAME_INTERVAL] = keyframeValue(plan.keyframeIntervalSec)
        plan.profile?.let { v[MediaFormat.KEY_PROFILE] = it }
        // The color keys come from the PLAN's resolved tags (E2-a): SDR is
        // exactly today's constants (BT709 / limited / SDR video — the
        // YuvConverter's matrix, unchanged for every existing plan); the
        // HLG branch writes HevcProfile.HLG's contract (BT2020 / limited /
        // HLG) — never re-derived constants, so the tags cannot drift from
        // the preflight's model. KEY_HDR_STATIC_INFO is NEVER set for HLG
        // (scene-referred: no per-frame HDR metadata; the SDR branch has
        // never set it either).
        val tags = plan.colorTags
        v[MediaFormat.KEY_COLOR_STANDARD] = tags.colorStandard
        v[MediaFormat.KEY_COLOR_RANGE] = tags.colorRange
        v[MediaFormat.KEY_COLOR_TRANSFER] = tags.colorTransfer
        // (feat-hdr10-export) The HDR10 contract's byte channel: the
        // 25-byte CTA-861.3 Type 1 blob through KEY_HDR_STATIC_INFO. The
        // MASTERING half is the canonical 1000-nit/0.005-nit target; the
        // CONTENT half (MaxCLL/MaxFALL) stays UNKNOWN (0) until the
        // measurement pass fills it — never a guessed number (the brief's
        // decision 7 + the measurement's honesty rule). SDR/HLG plans
        // carry an EMPTY channel and never set the key.
        val bytes = if (tags is ExportColorTags.Pq) {
            mapOf(
                HdrStaticInfoCta.KEY_HDR_STATIC_INFO to HdrStaticInfoCta.P3_D65_1000NITS.blob(
                    HdrStaticInfoCta.P3_D65,
                ),
            )
        } else {
            emptyMap()
        }
        return FormatSpec(plan.mime, plan.width, plan.height, v, bytes)
    }

    /** The AAC-LC format: the clip's own rate/channels, the bitrate from the setting. */
    fun audio(sampleRate: Int, channels: Int, kbps: Int): FormatSpec =
        FormatSpec(
            MIME_AAC, 0, 0,
            linkedMapOf(
                MediaFormat.KEY_SAMPLE_RATE to sampleRate,
                MediaFormat.KEY_CHANNEL_COUNT to channels,
                MediaFormat.KEY_AAC_PROFILE to MediaCodecInfo.CodecProfileLevel.AACObjectLC,
                MediaFormat.KEY_BIT_RATE to kbps * 1000,
                MediaFormat.KEY_MAX_INPUT_SIZE to 64 * 1024,
            ),
        )

    /** A whole frame rate is an Int (what the app always set), a fractional one a Float. */
    fun frameRateValue(fps: Double): Number {
        val r = Math.round(fps)
        return if (kotlin.math.abs(fps - r) < 1e-6) r.toInt() else fps.toFloat()
    }

    /** KEY_I_FRAME_INTERVAL: 0 = all-intra, a whole second count is an Int, a fraction a Float. */
    fun keyframeValue(sec: Float): Number =
        if (sec == Math.floor(sec.toDouble()).toFloat()) sec.toInt() else sec

    const val MIME_AAC = "audio/mp4a-latm"

    /** Only a CQ encoder gets it; E1c does not offer CQ, so this is the documented default. */
    private const val CQ_QUALITY = 80
}
