package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.timeline.TimelineOutput
import com.ritim.ritimcraw.export.hevc.Bt2100Hlg
import com.ritim.ritimcraw.export.hevc.Bt2100Pq

/**
 * WP 5.9 (docs/HDR_DELIVERY.md): the project's HDR delivery, read from its delivery profile
 * ([TimelineOutput.hdr] + [TimelineOutput.transfer], docs/CREATE_PROJECT.md: HLG = rec2020/hlg/true,
 * PQ = rec2020/pq/true). NONE = 709 SDR — the timeline export's pre-5.9 path, byte-identical.
 */
enum class HdrDelivery(
    /** The JNI door's mode (nativeProjectStageHdr): 1 = HLG, 2 = PQ. */
    val nativeMode: Int,
    /** The export range the plan resolves (HDR10 = the PQ plan in this codebase). */
    val range: ExportDynamicRange,
) {
    NONE(0, ExportDynamicRange.SDR),
    HLG(1, ExportDynamicRange.HLG),
    PQ(2, ExportDynamicRange.HDR10);

    companion object {
        fun of(output: TimelineOutput): HdrDelivery = when {
            !output.hdr -> NONE
            output.transfer == "hlg" -> HLG
            output.transfer == "pq" -> PQ
            else -> NONE
        }

        /**
         * The export settings an HDR delivery encodes with: the user's MP4 settings with the range, HEVC
         * and 10 bits forced (the delivery profile owns them; Main10 is the HLG/PQ contract). NONE = the
         * settings unchanged.
         */
        fun settingsFor(settings: ExportSettings, delivery: HdrDelivery): ExportSettings =
            if (delivery == NONE) settings
            // (WP 8.2) ProRes keeps its codec and profile: it is always 10-bit and carries HLG/PQ itself.
            else if (settings.codec == ExportCodec.PRORES) settings.copy(dynamicRange = delivery.range, bitDepth = 10)
            // (WP 8.3) APV is always 10-bit too and carries HLG/PQ itself (its own trial verifies the range).
            else if (settings.codec == ExportCodec.APV) settings.copy(dynamicRange = delivery.range, bitDepth = 10, profile = null)
            else settings.copy(dynamicRange = delivery.range, codec = ExportCodec.HEVC, bitDepth = 10, profile = null)

        /** The verified plan really is this delivery: the range survived AND the encode is 10-bit. */
        fun planDelivers(plan: ExportPlan, delivery: HdrDelivery): Boolean =
            plan.ok && plan.effective.dynamicRange == delivery.range && plan.bitDepth == 10

        /** The HLG / HDR10 gate context for [delivery] (the library export's same probe fold). */
        fun context(delivery: HdrDelivery, facts: List<EncoderFacts>, width: Int, height: Int, fps: Double, apiLevel: Int): ExportContext {
            if (delivery == NONE) return ExportContext(tenBitPathAvailable = false)
            val gate = if (facts.isEmpty()) null else HevcProbeSource.fromFacts(facts, width, height, fps, apiLevel)
            return ExportContext(
                tenBitPathAvailable = true,
                hlgGate = gate.takeIf { delivery == HLG },
                hdr10Gate = gate.takeIf { delivery == PQ },
            )
        }

        /**
         * Asked BEFORE the export is queued (the SDR-fallback confirmation): would this device's encoders
         * resolve [delivery] at this size/rate as 10-bit HEVC? No facts = false (never an assumed yes).
         */
        fun deviceCanDeliver(
            delivery: HdrDelivery, settings: ExportSettings, width: Int, height: Int, fps: Double,
            facts: List<EncoderFacts>, apiLevel: Int,
        ): Boolean {
            if (delivery == NONE) return true
            // (WP 8.2) ProRes is the software writer on the timeline's 16-bit path: no device encoder decides it.
            if (settings.codec == ExportCodec.PRORES) return true
            // (WP 8.3) APV's device verdict is its encoder trial ([ApvEncoderRegistry]), not the HEVC facts.
            if (settings.codec == ExportCodec.APV) return ApvEncoderRegistry.choice.let { it != null && it !is ApvEncoderChoice.Unavailable }
            if (facts.isEmpty()) return false
            val plan = ExportPlanner.resolve(
                settingsFor(settings, delivery), ExportInput(width, height, fps), facts,
                context(delivery, facts, width, height, fps, apiLevel),
            )
            return planDelivers(plan, delivery)
        }
    }
}

/**
 * WP 5.9: the 10-bit tail of an HDR timeline export. Input: BT.2100 signal RGB as 16-bit full-scale codes
 * (the native project stage's output, BT.2020 primaries). Output: planar 4:2:0 10-bit Y'CbCr, BT.2020
 * non-constant-luminance matrix, LIMITED range (Y 64..940, C 64..960) — Y (w*h), Cb (cw*ch), Cr (cw*ch),
 * cw = (w+1)/2, ch = (h+1)/2. Chroma = the 2x2 average (edge-clamped), the 8-bit converter's siting.
 */
object Yuv10 {
    private const val KR = 0.2627f
    private const val KG = 0.6780f
    private const val KB = 0.0593f

    fun size(w: Int, h: Int): Int = w * h + 2 * ((w + 1) / 2) * ((h + 1) / 2)

    /** A solid black frame (Y 64, C 512). */
    fun black(w: Int, h: Int): ShortArray {
        val out = ShortArray(size(w, h))
        java.util.Arrays.fill(out, 0, w * h, 64.toShort())
        java.util.Arrays.fill(out, w * h, out.size, 512.toShort())
        return out
    }

    fun fromRgb16(rgb: ShortArray, w: Int, h: Int): ShortArray {
        require(rgb.size == w * h * 3) { "rgb16 frame must hold ${w * h * 3} values, got ${rgb.size}" }
        val out = ShortArray(size(w, h))
        val inv = 1f / 65535f
        for (p in 0 until w * h) {
            val r = (rgb[p * 3].toInt() and 0xFFFF) * inv
            val g = (rgb[p * 3 + 1].toInt() and 0xFFFF) * inv
            val b = (rgb[p * 3 + 2].toInt() and 0xFFFF) * inv
            out[p] = q(64f + 876f * (KR * r + KG * g + KB * b), 64, 940)
        }
        val cw = (w + 1) / 2
        val ch = (h + 1) / 2
        val uBase = w * h
        val vBase = uBase + cw * ch
        for (cy in 0 until ch) {
            val y0 = cy * 2
            val y1 = minOf(y0 + 1, h - 1)
            for (cx in 0 until cw) {
                val x0 = cx * 2
                val x1 = minOf(x0 + 1, w - 1)
                var r = 0f; var g = 0f; var b = 0f
                for (i in intArrayOf(y0 * w + x0, y0 * w + x1, y1 * w + x0, y1 * w + x1)) {
                    r += (rgb[i * 3].toInt() and 0xFFFF).toFloat()
                    g += (rgb[i * 3 + 1].toInt() and 0xFFFF).toFloat()
                    b += (rgb[i * 3 + 2].toInt() and 0xFFFF).toFloat()
                }
                r *= inv / 4f; g *= inv / 4f; b *= inv / 4f
                val y = KR * r + KG * g + KB * b
                out[uBase + cy * cw + cx] = q(512f + 896f * (b - y) / 1.8814f, 64, 960)
                out[vBase + cy * cw + cx] = q(512f + 896f * (r - y) / 1.4746f, 64, 960)
            }
        }
        return out
    }

    private fun q(v: Float, lo: Int, hi: Int): Short {
        val i = Math.round(v)
        return (if (i < lo) lo else if (i > hi) hi else i).toShort()
    }
}

/**
 * WP 5.9: caption burn-in on an HDR frame. The burn-in draw paints RGB888 (display-referred SDR); it is run
 * on a BLACK and a WHITE canvas, which gives each channel's coverage (alpha = 1 − (white − black)) and the
 * premultiplied colour (the black run). The colour is placed as BT.2408 graphics white (100 % SDR = 203 nits)
 * per channel and blended over the HDR signal — the same cue geometry and timing as the SDR export.
 * Limit (documented): the caption colour is mapped per channel (no 709 → 2020 primaries step), so an
 * achromatic caption is exact and a saturated one is slightly more saturated than in SDR.
 */
class HdrCaptionOverlay(private val delivery: HdrDelivery) {
    /** 709 display code (0..255) -> HDR signal 16-bit, achromatic placement at 203 nits. */
    private val lut = IntArray(256) { code ->
        val display = Math.pow(code / 255.0, 2.4) // BT.1886
        val signal = when (delivery) {
            HdrDelivery.PQ -> Bt2100Pq.inverseEotf(display * Bt2100Pq.REFERENCE_WHITE_NITS)
            else -> {
                // Inverse 1000-nit reference OOTF on a grey: Es = Fd^(1/1.2), then the HLG OETF.
                val fd = display * Bt2100Hlg.SDR_WHITE_NITS / Bt2100Hlg.HLG_PEAK_NITS
                val e = Math.pow(fd, 1.0 / Bt2100Hlg.OOTF_GAMMA_1000)
                if (e <= 1.0 / 12.0) Math.sqrt(3.0 * e) else Bt2100Hlg.A * Math.log(12.0 * e - Bt2100Hlg.B) + Bt2100Hlg.C
            }
        }
        (signal.coerceIn(0.0, 1.0) * 65535.0 + 0.5).toInt()
    }

    /** Burns the cues of [frame] into [rgb16] (in place) through [burnIn]; no cue = untouched. */
    fun apply(
        rgb16: ShortArray, w: Int, h: Int,
        paint: (ByteArray) -> Unit,
    ) {
        val black = ByteArray(w * h * 3)
        val white = ByteArray(w * h * 3).also { java.util.Arrays.fill(it, 0xFF.toByte()) }
        paint(black)
        paint(white)
        for (i in 0 until w * h * 3) {
            val b = black[i].toInt() and 0xFF
            val wv = white[i].toInt() and 0xFF
            val alpha = 255 - (wv - b) // coverage 0..255
            if (alpha <= 0) continue
            val color = if (alpha >= 255) b else minOf(255, (b * 255 + alpha / 2) / alpha)
            val base = rgb16[i].toInt() and 0xFFFF
            val v = (base * (255 - alpha) + lut[color] * alpha + 127) / 255
            rgb16[i] = v.toShort()
        }
    }
}
