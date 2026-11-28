package com.ritim.ritimcraw.engine

/**
 * The encoded (MP4) leg of the image-stabilization analysis (audit item
 * 3-1, docs/IMAGE_STAB_AUDIT.md): the decoder's Y plane, area-averaged to
 * the ~640-long-side working resolution — the brief's "MP4: MediaCodec Y
 * düzlemi; ~640 px uzun kenar, tam kare okuma YOK". NO full-frame RGB
 * readback, no chroma: the tracker needs luma only.
 *
 * Pure functions (JVM-testable): [yPlaneToLuma] takes the Y plane exactly
 * as MediaCodec hands it out (ByteArray + rowStride + pixelStride + bit
 * depth 8/10) and produces the tight 8-bit luma the JNI push analysis
 * consumes. The 10-bit P010 case (16-bit MSB-aligned words) shifts down
 * by 6 first — the tracker's thresholds are RELATIVE to the frame's own
 * scale anyway (ImageStab.h), so the absolute level is irrelevant.
 *
 * The area average is an integer-factor box filter (the cfaToLuma
 * contract's twin): f = ceil(longSide / target), each output pixel the
 * mean of an f×f block. Deterministic, no allocation per row.
 */
object ImageStabYuvLuma {

    /**
     * Downsamples the Y plane to a tight 8-bit luma near [targetLongSide]
     * on the long edge. Returns (luma, w, h); null when the plane is
     * degenerate (w/h < 16 after the reduction, or a stride that does not
     * address the plane's last sample).
     *
     * @param y the luma plane bytes (the decoder's Image plane copy)
     * @param w plane width in SAMPLES
     * @param h plane height in samples
     * @param rowStride bytes per row
     * @param pixelStride bytes between horizontal neighbours (1 for 8-bit
     *   luma, 2 for P010)
     * @param bitDepth 8 or 10 (10 = 16-bit little-endian MSB-aligned words)
     */
    fun yPlaneToLuma(
        y: ByteArray,
        w: Int,
        h: Int,
        rowStride: Int,
        pixelStride: Int,
        bitDepth: Int,
        targetLongSide: Int = 640,
    ): Triple<ByteArray, Int, Int>? {
        if (w < 16 || h < 16 || targetLongSide < 16) return null
        if (pixelStride < 1 || rowStride < w * pixelStride) return null
        // The last row's last sample must be addressable.
        if (y.size < (h - 1) * rowStride + (w - 1) * pixelStride + 1) return null
        val f = maxOf(1, (maxOf(w, h) + targetLongSide - 1) / targetLongSide)
        val ow = w / f
        val oh = h / f
        if (ow < 16 || oh < 16) return null
        val out = ByteArray(ow * oh)
        // P010: the 10-bit value sits MSB-aligned in a 16-bit word, so the
        // word is read (>>6 alignment) and the 0..1023 range is then brought
        // to 8 bits (>>2) — 8 in total. The tracker's thresholds are
        // RELATIVE, so only the level's consistency matters.
        val shift = if (bitDepth > 8) 8 else 0
        val inv = 1.0f / (f * f)
        for (oy in 0 until oh) {
            val base = (oy * f) * rowStride
            for (ox in 0 until ow) {
                var acc = 0
                for (dy in 0 until f) {
                    val row = base + dy * rowStride + (ox * f) * pixelStride
                    for (dx in 0 until f) {
                        val s = y[row + dx * pixelStride].toInt() and 0xFF
                        acc += if (shift > 0) {
                            // 16-bit little-endian word, value in the HIGH bits.
                            val lo = s
                            val hi = y[row + dx * pixelStride + 1].toInt() and 0xFF
                            ((hi shl 8) or lo) shr shift
                        } else {
                            s
                        }
                    }
                }
                out[oy * ow + ox] = ((acc * inv) + 0.5f).toInt().coerceIn(0, 255).toByte()
            }
        }
        return Triple(out, ow, oh)
    }
}
