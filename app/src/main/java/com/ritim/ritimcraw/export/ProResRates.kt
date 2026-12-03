package com.ritim.ritimcraw.export

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * The ProRes profiles (WP 8.2, plan D10). [id] is FFmpeg's AV_PROFILE_PRORES_* value, the int the
 * export settings' `profile` field carries for [ExportCodec.PRORES]; [label] is the proper name.
 */
enum class ProResProfile(val id: Int, val label: String) {
    PROXY(0, "ProRes 422 Proxy"),
    LT(1, "ProRes 422 LT"),
    STANDARD(2, "ProRes 422"),
    HQ(3, "ProRes 422 HQ"),
    P4444(4, "ProRes 4444"),
    XQ(5, "ProRes 4444 XQ");

    /** 4:4:4 sampling (the 4444 family); the 422 family halves chroma horizontally. */
    val is444: Boolean get() = id >= 4

    companion object {
        /** The export default: 422 HQ, the common finishing delivery. */
        val DEFAULT = HQ

        fun of(id: Int?): ProResProfile? = entries.firstOrNull { it.id == id }
    }
}

/**
 * ProRes size estimate (WP 8.2): the target data rates of Apple's ProRes white paper (Mb/s, the
 * 1920x1080 and 3840x2160 tables at 24/25/30/50/60 fps; the 29.97/59.94 rows are within 0.3 % of
 * 30/60 and use them). Any other size scales the nearest table by pixel count, any other rate the
 * nearest column by fps — ProRes is constant-quality intra coding whose rate tracks pixels/second.
 * An estimate, never a promise: real files vary with the picture.
 */
object ProResRates {
    private val FPS = intArrayOf(24, 25, 30, 50, 60)

    // [fps column][profile id 0..5] — Proxy, LT, 422, HQ, 4444, 4444 XQ.
    private val HD = arrayOf(
        intArrayOf(36, 82, 118, 176, 264, 396),
        intArrayOf(38, 85, 122, 184, 275, 413),
        intArrayOf(45, 102, 147, 221, 330, 496),
        intArrayOf(76, 170, 245, 367, 551, 826),
        intArrayOf(91, 204, 294, 441, 660, 991),
    )
    private val UHD = arrayOf(
        intArrayOf(145, 328, 471, 707, 1061, 1591),
        intArrayOf(151, 342, 492, 737, 1106, 1659),
        intArrayOf(182, 410, 589, 884, 1326, 1990),
        intArrayOf(303, 684, 983, 1475, 2212, 3318),
        intArrayOf(363, 821, 1178, 1768, 2652, 3977),
    )
    private const val HD_PIXELS = 1920.0 * 1080.0
    private const val UHD_PIXELS = 3840.0 * 2160.0

    /** The free-space margin: warn when free space is below estimate x this. */
    const val LOW_SPACE_FACTOR = 1.1

    /** The video data rate in Mb/s for [profile] at [width]x[height] and [fps]. */
    fun videoMbps(profile: ProResProfile, width: Int, height: Int, fps: Double): Double {
        if (width <= 0 || height <= 0 || fps <= 0.0) return 0.0
        val pixels = width.toDouble() * height
        // The nearer table by pixel-count ratio (geometric midpoint between HD and UHD).
        val useUhd = pixels > kotlin.math.sqrt(HD_PIXELS * UHD_PIXELS)
        val table = if (useUhd) UHD else HD
        val refPixels = if (useUhd) UHD_PIXELS else HD_PIXELS
        val col = FPS.indices.minByOrNull { abs(FPS[it] - fps) } ?: 0
        val base = table[col][profile.id].toDouble()
        return base * (pixels / refPixels) * (fps / FPS[col])
    }

    /** PCM audio bits per second (24-bit by default, the ProRes writer's track). */
    fun pcmBitsPerSecond(sampleRate: Int, channels: Int, bits: Int = 24): Long =
        if (sampleRate <= 0 || channels <= 0) 0L else sampleRate.toLong() * channels * bits

    /** Estimated file size in bytes over [durationSec] (video + PCM audio). */
    fun estimateBytes(
        profile: ProResProfile, width: Int, height: Int, fps: Double, durationSec: Double,
        sampleRate: Int = 48_000, channels: Int = 2,
    ): Long {
        if (durationSec <= 0.0) return 0L
        val bps = videoMbps(profile, width, height, fps) * 1_000_000.0 + pcmBitsPerSecond(sampleRate, channels)
        return (bps * durationSec / 8.0).roundToLong()
    }

    /** Gigabytes per minute (decimal GB), for the sheet's "GB/min" line. */
    fun gbPerMinute(profile: ProResProfile, width: Int, height: Int, fps: Double): Double =
        estimateBytes(profile, width, height, fps, 60.0) / 1e9

    /** True when [freeBytes] is below [estimateBytes] x [LOW_SPACE_FACTOR]: the sheet warns before queuing. */
    fun lowSpace(freeBytes: Long, estimateBytes: Long): Boolean =
        freeBytes < estimateBytes * LOW_SPACE_FACTOR

    /**
     * The stream rate as an exact rational (num, den): whole rates are n/1, NTSC rates
     * (23.976 / 29.97 / 59.94 ...) n*1000/1001, anything else millisecond-exact (round(fps*1000)/1000).
     */
    fun rational(fps: Double): Pair<Int, Int> {
        if (fps <= 0.0) return 30 to 1
        val whole = Math.round(fps)
        if (abs(fps - whole) < 1e-3) return whole.toInt() to 1
        val ntsc = Math.round(fps * 1.001)
        if (abs(fps - ntsc * 1000.0 / 1001.0) < 1e-3) return (ntsc * 1000).toInt() to 1001
        return Math.round(fps * 1000.0).toInt() to 1000
    }
}
