package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.timeline.FrameRate
import kotlin.math.roundToInt

/*
 * WP 2.4 · "can this device's encoder make that?" for the create sheet
 * (docs/CREATE_PROJECT.md §5). The device query sits behind
 * [VideoEncoderCaps] (Android: AndroidEncoderCaps over MediaCodecList); the
 * decision — supported / unsupported + the nearest supported proposals — is
 * pure and host-tested with fakes (EncoderCapabilityCheckTest).
 */

/** One device video encoder's answers (H.264 or HEVC). Implementations accept either orientation. */
interface VideoEncoderCaps {
    /** "video/avc" or "video/hevc". */
    val mime: String

    /** The encoder's width / height alignment (VideoCapabilities.get*Alignment; usually 2). */
    val widthAlignment: Int
    val heightAlignment: Int

    /** May the encoder make [width] × [height] at all? */
    fun supportsSize(width: Int, height: Int): Boolean

    /** May the encoder make [width] × [height] at [fps]? */
    fun supports(width: Int, height: Int, fps: Double): Boolean
}

/** The device's encoder list (loaded once; empty when the query failed). */
fun interface EncoderCapsSource {
    fun videoEncoders(): List<VideoEncoderCaps>
}

/** The check's answer for one size + rate. */
sealed interface EncoderVerdict {
    /** No encoder information (query failed / still loading): only the static limits were checked. */
    data class Unknown(val beyondCommonLimits: Boolean) : EncoderVerdict

    /** At least one encoder makes it; [mimes] lists which (HEVC-only is shown as a hint). */
    data class Supported(val mimes: List<String>) : EncoderVerdict {
        val hevcOnly: Boolean get() = mimes.isNotEmpty() && mimes.all { it == EncoderCapabilityCheck.HEVC }
    }

    /**
     * No encoder makes it. [reason] says what failed; [sameRate] is the
     * largest supported size at the chosen rate (lower tier / scaled custom /
     * aligned custom), [sameSize] the highest supported preset rate at the
     * chosen size. Either may be null (nothing smaller works).
     */
    data class Unsupported(
        val reason: Reason,
        val sameRate: ProjectFormat?,
        val sameSize: ProjectFormat?,
    ) : EncoderVerdict {
        enum class Reason { ALIGNMENT, SIZE, RATE }
    }
}

object EncoderCapabilityCheck {
    const val AVC = "video/avc"
    const val HEVC = "video/hevc"
    val MIMES = setOf(AVC, HEVC)

    /**
     * Static ceiling used when the device list is unknown: above 8192 px on
     * a side, or more pixels per second than 2160p120, most phone encoders
     * refuse (4320p60, 4320p120, 21:9 4320p …).
     */
    const val COMMON_MAX_SIDE = 8192
    const val COMMON_MAX_PIXEL_RATE = 3840.0 * 2160.0 * 120.0

    /** The verdict for [format] on [encoders] (null = not loaded yet → [EncoderVerdict.Unknown]). */
    fun check(format: ProjectFormat, encoders: List<VideoEncoderCaps>?): EncoderVerdict {
        val w = format.width
        val h = format.height
        val fps = format.rate.value
        val usable = encoders?.filter { it.mime in MIMES }.orEmpty()
        if (usable.isEmpty()) return EncoderVerdict.Unknown(beyondCommonLimits(w, h, fps))
        val makers = usable.filter { makes(it, w, h, fps) }.map { it.mime }.distinct()
        if (makers.isNotEmpty()) return EncoderVerdict.Supported(makers)

        val reason = when {
            usable.none { aligned(it, w, h) } -> EncoderVerdict.Unsupported.Reason.ALIGNMENT
            usable.none { aligned(it, w, h) && it.supportsSize(w, h) } -> EncoderVerdict.Unsupported.Reason.SIZE
            else -> EncoderVerdict.Unsupported.Reason.RATE
        }
        return EncoderVerdict.Unsupported(
            reason = reason,
            sameRate = smallerSizes(format, usable).firstOrNull { c -> usable.any { makes(it, c.width, c.height, fps) } },
            sameSize = ProjectFormats.FPS_PRESETS
                .filter { it.value < fps }
                .sortedByDescending { it.value }
                .firstOrNull { r -> usable.any { makes(it, w, h, r.value) } }
                ?.let { format.copy(rate = it) },
        )
    }

    fun beyondCommonLimits(w: Int, h: Int, fps: Double): Boolean =
        maxOf(w, h) > COMMON_MAX_SIDE || w.toDouble() * h * fps > COMMON_MAX_PIXEL_RATE

    private fun aligned(e: VideoEncoderCaps, w: Int, h: Int): Boolean {
        val wa = e.widthAlignment.coerceAtLeast(1)
        val ha = e.heightAlignment.coerceAtLeast(1)
        return w % wa == 0 && h % ha == 0
    }

    private fun makes(e: VideoEncoderCaps, w: Int, h: Int, fps: Double): Boolean =
        aligned(e, w, h) && e.supports(w, h, fps)

    /**
     * The fallback sizes, best first. Preset shape: the lower tiers of the
     * same shape and orientation. Custom: first the same size rounded to
     * each encoder's alignment, then the size scaled to each tier's short
     * side below its own (ratio kept, even, aligned).
     */
    internal fun smallerSizes(format: ProjectFormat, encoders: List<VideoEncoderCaps>): List<ProjectFormat> {
        val shape = format.shape
        if (shape != null) {
            return ResolutionTier.entries.filter { it.short < format.tier.short }.sortedByDescending { it.short }
                .map { format.copy(tier = it) }
        }
        val out = ArrayList<ProjectFormat>()
        val w = format.customWidth
        val h = format.customHeight
        for (e in encoders) {
            val aw = alignNearest(w, e.widthAlignment)
            val ah = alignNearest(h, e.heightAlignment)
            if (aw != w || ah != h) out += format.copy(customWidth = aw, customHeight = ah)
        }
        val short = minOf(w, h)
        val align = encoders.maxOf { maxOf(it.widthAlignment, it.heightAlignment, 2) }
        for (tier in ResolutionTier.entries.filter { it.short < short }.sortedByDescending { it.short }) {
            val scale = tier.short.toDouble() / short
            val sw = alignNearest((w * scale).roundToInt(), align)
            val sh = alignNearest((h * scale).roundToInt(), align)
            out += format.copy(customWidth = sw, customHeight = sh)
        }
        return out.distinct()
    }

    /** The multiple of [alignment] nearest to [v] (ties up), at least [alignment]. */
    internal fun alignNearest(v: Int, alignment: Int): Int {
        val a = alignment.coerceAtLeast(1)
        val down = v / a * a
        val up = down + a
        val pick = if (v - down < up - v) down else up
        return pick.coerceAtLeast(a)
    }

    /** "1920×1080 · 60" — the proposal's chip text. */
    fun proposalText(format: ProjectFormat, rate: FrameRate = format.rate): String =
        "${format.width}×${format.height} · ${ProjectFormats.rateLabel(rate)}"
}
