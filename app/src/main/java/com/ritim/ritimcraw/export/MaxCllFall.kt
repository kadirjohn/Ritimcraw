package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.export.hevc.Bt2100Pq
import com.ritim.ritimcraw.export.hevc.HdrStaticMetadata

/**
 * THE MaxCLL / MaxFALL fold (BOARD 02, step 7) — the measurement's
 * honest pipe, from the frames the export REALLY rendered to the CTA
 * content-light codes the finalize writes. PURE Kotlin, the JVM half
 * of the single-pass GPU reduction the brief's §5.3 mandates:
 *
 *   display-linear ABSOLUTE RGB (nits) per pixel
 *     -> MaxRGB(p) = max(R, G, B)                [the CTA metric]
 *     -> FramePeak = max(MaxRGB), FrameAvg = mean(MaxRGB)
 *     -> MaxCLL = max over frames of FramePeak
 *        MaxFALL = max over frames of FrameAvg   [CTA-861.3's "average
 *                                                  of the light levels"
 *                                                  — arithmetic, no
 *                                                  gamma weighting]
 *
 * THE BRIEF'S RULES, enforced here:
 *  - DISPLAY-LINEAR ABSOLUTE nits (the research §5.2: MaxRGB on the
 *    DECODED light; the PQ-code arithmetic mean and "scene-linear"
 *    values are BOTH banned — [fromPqCodes] decodes before averaging,
 *    and the input contract is nits, not signal).
 *  - The ACTIVE AREA only (letterbox/pillarbox masks excluded — the
 *    caller passes the active pixels; the fold never invents a mask).
 *  - UNKNOWN until measured: a fold that has not seen every frame
 *    answers null — the finalize then leaves the CTA codes at 0
 *    (unknown), never a guessed number.
 *  - The result feeds the SAME canonical model the encoder blob and
 *    the mdcv/clli carriers read (HdrStaticMetadata.ContentLightLevel):
 *    one measurement, three carriers, no re-derivation.
 *
 * THE GPU HALF (the device leg, [~] until the coordinator's run): the
 * reduction runs in the develop session's GLES pass — per-frame
 * MaxRGB max/sum read back as two scalars (no 4K texture copies), the
 * PQ decode applied per pixel IN the shader when only the encoded
 * signal exists. This object's [fromPqCodes] is the CPU twin of that
 * decode step, pinned by the same tests.
 */
object MaxCllFall {

    /** One frame's reduction: the pixels' MaxRGB values, nits. */
    data class FrameReduction(
        /** The frame's peak MaxRGB, nits (MaxCLL's candidate). */
        val peakNits: Double,
        /** The frame's ARITHMETIC mean MaxRGB, nits (MaxFALL's candidate). */
        val averageNits: Double,
        /** The pixel count the average divided by (the active area's). */
        val activePixels: Int,
    )

    /** The fold's running state (every frame folds in, nothing is stored). */
    class Fold {
        private var maxCllNits = 0.0
        private var maxFallNits = 0.0
        private var frames = 0L

        /** True once at least one frame folded in (a measured program). */
        val measured: Boolean get() = frames > 0

        /**
         * Folds one frame's [maxRgb] values (ABSOLUTE display-linear
         * nits, active area only) into the running maxima. The frame's
         * peak/mean are computed HERE — the GPU leg sends the raw
         * per-pixel MaxRGB (or its own pre-reduced pair through
         * [foldFrame]).
         */
        fun foldPixels(frameIndex: Int, maxRgb: DoubleArray) {
            require(maxRgb.isNotEmpty()) { "frame $frameIndex has no active pixels: a frame-average cannot be guessed" }
            var peak = 0.0
            var sum = 0.0
            for (i in maxRgb.indices) {
                val v = maxRgb[i]
                require(!v.isNaN() && !v.isInfinite()) { "frame $frameIndex pixel $i MaxRGB is not finite: $v" }
                require(v >= 0.0) { "frame $frameIndex pixel $i MaxRGB is negative: $v" }
                if (v > peak) peak = v
                sum += v
            }
            foldFrame(frameIndex, FrameReduction(peak, sum / maxRgb.size, maxRgb.size))
        }

        /**
         * Folds one frame's PRE-REDUCED pair (the GPU leg's readback:
         * two scalars, not the pixels). The same validation rules — a
         * reduction that arrives inconsistent (mean above peak, zero
         * pixels) is an error naming the frame, never a silent clamp.
         */
        fun foldFrame(frameIndex: Int, r: FrameReduction) {
            require(r.activePixels > 0) { "frame $frameIndex has no active pixels" }
            require(!r.peakNits.isNaN() && !r.peakNits.isInfinite()) { "frame $frameIndex peak is not finite" }
            require(!r.averageNits.isNaN() && !r.averageNits.isInfinite()) { "frame $frameIndex average is not finite" }
            require(r.peakNits >= 0.0 && r.averageNits >= 0.0) { "frame $frameIndex carries negative light" }
            require(r.averageNits <= r.peakNits + 1e-9) { "frame $frameIndex average above peak (a broken reduction)" }
            if (r.peakNits > maxCllNits) maxCllNits = r.peakNits
            if (r.averageNits > maxFallNits) maxFallNits = r.averageNits
            frames++
        }

        /**
         * The measured content light levels; NULL until at least one
         * frame folded in (the unknown-not-guessed rule: the finalize
         * then leaves the CTA codes at 0).
         */
        fun contentLightLevel(): HdrStaticMetadata.ContentLightLevel? {
            if (!measured) return null
            return HdrStaticMetadata.ContentLightLevel(
                maxCll = round(maxCllNits),
                maxFall = round(maxFallNits),
            )
        }

        private fun round(nits: Double): Int =
            Math.round(nits).toInt().coerceIn(0, HdrStaticMetadata.CLL_MAX_CODE)
    }

    /**
     * The CPU twin of the GPU leg's decode step: per-pixel PQ CODE
     * values (the encoded signal — the only thing a pre-encode pass
     * over the OUTPUT texture can read) -> ABSOLUTE nits, through
     * [Bt2100Pq.eotf] BEFORE any averaging. The brief's ban is exact:
     * the arithmetic mean of the CODES is NOT MaxFALL (the curve is
     * far from linear — a mean of codes reads a fraction of the true
     * mean light).
     */
    fun maxRgbNitsFromPqCodes(codes: DoubleArray): DoubleArray {
        val out = DoubleArray(codes.size)
        for (i in codes.indices) {
            val c = codes[i]
            require(!c.isNaN() && !c.isInfinite()) { "pixel $i PQ code is not finite: $c" }
            require(c in 0.0..1.0) { "pixel $i PQ code outside 0..1: $c" }
            out[i] = Bt2100Pq.eotf(c)
        }
        return out
    }
}
