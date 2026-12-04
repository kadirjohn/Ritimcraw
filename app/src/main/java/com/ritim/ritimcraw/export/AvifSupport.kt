package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.timeline.FrameRate
import kotlin.math.roundToInt

/**
 * WP 9.3 (docs/FEATURE_EXPANSION_PLAN.md F9): 10-bit HDR AVIF stills. Pure Kotlin: the constants, the
 * device trial intent, the availability rule and the full-range P010 packing. The Android edge is
 * [AvifTrialRunner] (the AV1 encoder trial) and [AvifStillWriter] (the AVIF container write).
 *
 * The AVIF writer's 10-bit mode states its colour fixed: BT.2020 primaries, PQ (ST 2084) transfer,
 * FULL range — it has no setter for them. So an AVIF still is PQ only (an HLG pixel buffer would be
 * mis-tagged), and its P010 input is full-range BT.2020 Y'CbCr ([p010Full]).
 */
object Avif {
    /** The container MIME and extension of the finished file. */
    const val MIME = "image/avif"
    const val EXTENSION = "avif"

    /** The AV1 encoder type the writer drives. */
    const val CODEC_MIME = "video/av01"

    /**
     * The trial shape: one AV1 tile of the writer's grid (512x512), 10-bit P010 buffer input, BT.2020 PQ,
     * the encoder's default profile (the writer sets none either). One device verdict, not one per size.
     */
    const val TRIAL_SIZE = 512

    fun trialIntent(): TrialIntent = TrialIntent(
        mime = CODEC_MIME, width = TRIAL_SIZE, height = TRIAL_SIZE, rate = FrameRate(30),
        profile = 0, bitDepth = 10, chroma = Chroma.C420, transfer = TrialTransfer.PQ, input = TrialInput.P010,
    )

    /** The one transfer an AVIF still carries (see the file comment). */
    val HDR: HdrDelivery = HdrDelivery.PQ

    /** P010 byte size of a [width] x [height] frame (even sizes): Y w*h words + interleaved CbCr (h/2)*w words. */
    fun p010Size(width: Int, height: Int): Int = width * height * 2 + (height / 2) * width * 2

    /**
     * HDR signal RGB (16-bit full scale, BT.2020 PQ) -> P010 bytes, FULL-range BT.2020 Y'CbCr (Y 0..1023,
     * C 512 ± 511), 2x2-averaged chroma, 16-bit little-endian words with the 10-bit sample in the high bits.
     * Even sizes only ([UltraHdrLayout.evenSize] crops first).
     */
    fun p010Full(rgb16: ShortArray, width: Int, height: Int): ByteArray {
        require(width % 2 == 0 && height % 2 == 0) { "even size required, got ${width}x$height" }
        require(rgb16.size == width * height * 3) { "rgb16 frame must hold ${width * height * 3} values" }
        val out = ByteArray(p010Size(width, height))
        val inv = 1f / 65535f
        for (p in 0 until width * height) {
            val r = (rgb16[p * 3].toInt() and 0xFFFF) * inv
            val g = (rgb16[p * 3 + 1].toInt() and 0xFFFF) * inv
            val b = (rgb16[p * 3 + 2].toInt() and 0xFFFF) * inv
            put16(out, p * 2, q10(1023f * (KR * r + KG * g + KB * b)))
        }
        val cw = width / 2
        val uvOut = width * height * 2
        for (cy in 0 until height / 2) {
            for (cx in 0 until cw) {
                var r = 0f; var g = 0f; var b = 0f
                for (dy in 0..1) for (dx in 0..1) {
                    val i = ((cy * 2 + dy) * width + cx * 2 + dx) * 3
                    r += (rgb16[i].toInt() and 0xFFFF).toFloat()
                    g += (rgb16[i + 1].toInt() and 0xFFFF).toFloat()
                    b += (rgb16[i + 2].toInt() and 0xFFFF).toFloat()
                }
                r *= inv / 4f; g *= inv / 4f; b *= inv / 4f
                val y = KR * r + KG * g + KB * b
                val at = uvOut + (cy * cw + cx) * 4
                put16(out, at, q10(512f + 1023f * (b - y) / 1.8814f))
                put16(out, at + 2, q10(512f + 1023f * (r - y) / 1.4746f))
            }
        }
        return out
    }

    private const val KR = 0.2627f
    private const val KG = 0.6780f
    private const val KB = 0.0593f

    private fun q10(v: Float): Int = v.roundToInt().coerceIn(0, 1023)

    private fun put16(out: ByteArray, at: Int, sample10: Int) {
        val v = sample10 shl 6
        out[at] = (v and 0xFF).toByte()
        out[at + 1] = ((v ushr 8) and 0xFF).toByte()
    }
}

/** Whether this device can write a 10-bit AVIF still (the AV1 trial's verdict). */
sealed interface AvifChoice {
    /** The trial has not answered yet (the sheet lists the format disabled: "checking"). */
    data object Checking : AvifChoice

    /** An AV1 encoder passed the trial; the writer is held to the same hardware / software side. */
    data class Encoder(val codecName: String, val hardware: Boolean) : AvifChoice

    /** No AV1 encoder, or every one failed: the format is hidden. */
    data class Unavailable(val reason: Reason) : AvifChoice

    enum class Reason { NO_ENCODER, FAILED }

    companion object {
        /**
         * The selection rule: [finished] false = still checking; no candidates = no encoder; a pass (the
         * probe's best over the candidates) = that encoder; otherwise every candidate failed.
         */
        fun of(candidates: List<String>, best: TrialResult.Pass?, finished: Boolean, isHardware: (String) -> Boolean): AvifChoice =
            when {
                !finished -> Checking
                best != null -> Encoder(best.codecName, isHardware(best.codecName))
                candidates.isEmpty() -> Unavailable(Reason.NO_ENCODER)
                else -> Unavailable(Reason.FAILED)
            }
    }
}

/** The process's AVIF verdict, set by [AvifTrialRunner]; null = not run yet. */
object AvifRegistry {
    @Volatile
    var choice: AvifChoice? = null
}
