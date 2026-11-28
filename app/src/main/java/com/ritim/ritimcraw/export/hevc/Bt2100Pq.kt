package com.ritim.ritimcraw.export.hevc

import kotlin.math.pow

/**
 * SMPTE ST 2084 (BT.2100 PQ) as PURE Kotlin — the HDR10 export's
 * transfer math, feat-hdr10-export (BOARD 02). The sibling of
 * [Bt2100Hlg]: same package, same purity rules, no android.media, no
 * GPU — tested against the research's §4.2 table before the OpenDRT
 * arm ever touches a shader.
 *
 * THE TWO FUNCTIONS (the standard's own shapes, BT.2100-3's PQ
 * constants verbatim):
 *  - [inverseEotf] — ABSOLUTE display light in cd/m² -> PQ code value
 *    in 0..1: N = ((c1 + c2·Y^m1)/(1 + c3·Y^m1))^m2 with Y = L/10000.
 *    THE HDR10 EXPORT'S ENCODE: the OpenDRT PQ arm's display-light
 *    output goes through this ONCE (the brief bans a second transfer
 *    and any leftover HLG OOTF).
 *  - [eotf] — the exact algebraic inverse (PQ code value -> nits): the
 *    verifier's decode, what MaxCLL/MaxFALL's reduction applies to the
 *    encoded signal.
 *
 * THE TEST VECTORS (research §4.2, computed by the research itself in
 * double precision — Bt2100PqTest pins them): 0.005 nits -> 0.015076,
 * 0.1 -> 0.062337, 1 -> 0.149946, 10 -> 0.299699, 100 -> 0.508078,
 * 203 (reference white, BT.2408) -> 0.580689, 400 -> 0.652579,
 * 1000 (this task's mastering peak) -> 0.751827, 4000 -> 0.902572,
 * 10000 (the domain's ceiling) -> 1.0.
 *
 * THE QUANTIZER: [limitedRange10BitCode] — PQ code value -> the 10-bit
 * LIMITED code (64 + N·876) the encoder's YUV sees; [fullRange10BitCode]
 * the full-range RGB form (round(1023·N)). 203-nit grey -> 573 limited
 * / 594 full; 1000-nit peak -> 723 / 769 (the §4.2 table's own rows).
 */
object Bt2100Pq {

    /** BT.2100-3 Table 5 PQ constants, verbatim. */
    const val M1 = 2610.0 / 16384.0
    const val M2 = 2523.0 / 32.0
    const val C1 = 3424.0 / 4096.0
    const val C2 = 2413.0 / 128.0
    const val C3 = 2392.0 / 128.0

    /** PQ's absolute domain ceiling: 10000 cd/m². */
    const val PQ_PEAK_NITS = 10000.0

    /** BT.2408's HDR reference white, the operational anchor. */
    const val REFERENCE_WHITE_NITS = 203.0

    /**
     * The PQ ENCODE (ST 2084 inverse EOTF): absolute display light in
     * cd/m² -> PQ code value in 0..1. Light above 10000 nits clamps to
     * the domain's ceiling (the PQ signal cannot carry more; the caller
     * — the DRT — already clamps its display light, this is defensive);
     * negative light clamps to 0 (never a NaN).
     */
    fun inverseEotf(nits: Double): Double {
        val l = nits.coerceIn(0.0, PQ_PEAK_NITS)
        val y = l / PQ_PEAK_NITS
        val ym = y.pow(M1)
        return ((C1 + C2 * ym) / (1.0 + C3 * ym)).pow(M2)
    }

    /**
     * The PQ DECODE (ST 2084 EOTF): PQ code value in 0..1 -> absolute
     * display light in cd/m². The MaxCLL/MaxFALL reduction's decode of
     * the encoded signal; the verifier's read-back. Code values outside
     * [0, 1] clamp first.
     */
    fun eotf(code: Double): Double {
        val n = code.coerceIn(0.0, 1.0)
        val nm = n.pow(1.0 / M2)
        val num = (nm - C1).coerceAtLeast(0.0)
        val den = (C2 - C3 * nm).coerceAtLeast(1e-12)
        return PQ_PEAK_NITS * (num / den).pow(1.0 / M1)
    }

    /**
     * The encoder-quantization side: PQ code value -> the 10-bit
     * LIMITED-range Y code (64 + N·876, the §4.2 table's own column).
     */
    fun limitedRange10BitCode(code: Double): Int {
        val n = code.coerceIn(0.0, 1.0)
        return Math.round(64.0 + n * 876.0).toInt()
    }

    /**
     * The full-range RGB 10-bit form: round(1023·N) (the §4.2 table's
     * own column).
     */
    fun fullRange10BitCode(code: Double): Int {
        val n = code.coerceIn(0.0, 1.0)
        return Math.round(1023.0 * n).toInt()
    }

    /**
     * The one-number anchor the composite and the tests share: nits ->
     * the 10-bit limited code (encode + quantize). 203-nit reference
     * white -> 573; the 1000-nit peak -> 723.
     */
    fun limitedCodeForNits(nits: Double): Int = limitedRange10BitCode(inverseEotf(nits))
}
