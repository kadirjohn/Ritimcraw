package com.ritim.ritimcraw.data.timeline

import kotlin.math.floor

/**
 * WP 3.3: the CPU sampler of a [CanvasPlacement] — draws one clip's packed
 * RGB888 frame onto the project canvas. It is the reference twin of the GL
 * pass GlesShaderSources.CANVAS_TRANSFORM (same map, same clip test, same
 * clamp + bilinear tap order; locked by test), and the export's path for
 * every NON-default transform (the default keeps the old byte-exact rotate
 * + aspect-fill seam — CanvasPlacement.legacyFill).
 *
 * Per canvas pixel (x, y), the sample point is
 *
 *   (sx, sy) = canvasToSource * (x + 0.5, y + 0.5)
 *
 * outside the placement's sourceClip (the crop, in buffer px) -> the
 * project BACKGROUND (black by default; WP 2.5)
 * (letterbox / pillarbox / the uncovered corners of a rotation); inside ->
 * bilinear over pixel centers (sx - 0.5, sy - 0.5), clamped to the clip's
 * own pixel span (a crop edge never bleeds the cropped-away pixels in —
 * the research's "clip UV" rule). Channel math is RgbScale's: unsigned
 * reads, top/bottom row lerp then the vertical lerp, truncation to a byte.
 *
 * NO ALLOCATION: the caller owns [out] (the exporter allocates it once per
 * export); the per-row work is a handful of doubles.
 */
object CanvasCompositor {

    /**
     * Composes [src] ([srcW] x [srcH] RGB888, row-major, top row first) into
     * [out] ([outW] x [outH] RGB888) by [placement]. The placement must have
     * been made for this buffer size; the canvas size of the placement may
     * differ from [outW] x [outH] only by scale (it is rescaled here), so a
     * placement computed for the export's pixel canvas is used as-is.
     */
    fun composeRgb888(
        src: ByteArray,
        srcW: Int,
        srcH: Int,
        placement: CanvasPlacement,
        out: ByteArray,
        outW: Int,
        outH: Int,
        /** (WP 2.5) The empty area's colour, 0xRRGGBB (output.background); 0 = black, the old bytes. */
        backgroundRgb: Int = 0x000000,
    ) {
        val bgR = ((backgroundRgb shr 16) and 0xFF).toByte()
        val bgG = ((backgroundRgb shr 8) and 0xFF).toByte()
        val bgB = (backgroundRgb and 0xFF).toByte()
        require(srcW > 0 && srcH > 0 && src.size >= srcW * srcH * 3) {
            "source $srcW x $srcH does not fit ${src.size} bytes"
        }
        require(outW > 0 && outH > 0 && out.size >= outW * outH * 3) {
            "output $outW x $outH does not fit ${out.size} bytes"
        }
        require(placement.bufferWidth == srcW && placement.bufferHeight == srcH) {
            "placement for ${placement.bufferWidth}x${placement.bufferHeight}, frame is ${srcW}x$srcH"
        }
        // Canvas px of the placement per output px (1.0 for the export).
        val kx = placement.canvasWidth / outW
        val ky = placement.canvasHeight / outH
        val m = placement.canvasToSource
        val clip = placement.sourceClip
        val xSpan = TransformMath.pixelSpan(clip.left, clip.right, srcW)
        val ySpan = TransformMath.pixelSpan(clip.top, clip.bottom, srcH)
        val minX = xSpan.first.toDouble()
        val maxX = xSpan.last.toDouble()
        val minY = ySpan.first.toDouble()
        val maxY = ySpan.last.toDouble()
        val lastX = xSpan.last
        val lastY = ySpan.last
        val stride = srcW * 3
        var oi = 0
        for (y in 0 until outH) {
            val cy = (y + 0.5) * ky
            for (x in 0 until outW) {
                val cx = (x + 0.5) * kx
                val sx = m.a * cx + m.b * cy + m.c
                val sy = m.d * cx + m.e * cy + m.f
                if (xSpan.isEmpty() || ySpan.isEmpty() ||
                    sx < clip.left || sx >= clip.right || sy < clip.top || sy >= clip.bottom
                ) {
                    out[oi++] = bgR
                    out[oi++] = bgG
                    out[oi++] = bgB
                    continue
                }
                val fx = (sx - 0.5).coerceIn(minX, maxX)
                val fy = (sy - 0.5).coerceIn(minY, maxY)
                val x0 = floor(fx).toInt()
                val y0 = floor(fy).toInt()
                val x1 = if (x0 + 1 <= lastX) x0 + 1 else x0
                val y1 = if (y0 + 1 <= lastY) y0 + 1 else y0
                val ax = fx - x0
                val ay = fy - y0
                val p00 = y0 * stride + x0 * 3
                val p01 = y0 * stride + x1 * 3
                val p10 = y1 * stride + x0 * 3
                val p11 = y1 * stride + x1 * 3
                for (ch in 0 until 3) {
                    val v00 = src[p00 + ch].toInt() and 0xFF
                    val v01 = src[p01 + ch].toInt() and 0xFF
                    val v10 = src[p10 + ch].toInt() and 0xFF
                    val v11 = src[p11 + ch].toInt() and 0xFF
                    val top = v00 + (v01 - v00) * ax
                    val bot = v10 + (v11 - v10) * ax
                    out[oi++] = (top + (bot - top) * ay).toInt().coerceIn(0, 255).toByte()
                }
            }
        }
    }

    /**
     * WP 5.2: [composeRgb888]'s twin for the project stage's 16-bit working frames (DWG/DI codes,
     * rawedit/ProjectStage.h): the same map, clip test, clamp and bilinear tap order; channels are
     * unsigned 16-bit; outside the clip -> [background] (the working code of black).
     */
    fun composeWorking16(
        src: ShortArray,
        srcW: Int,
        srcH: Int,
        placement: CanvasPlacement,
        out: ShortArray,
        outW: Int,
        outH: Int,
        background: Short,
    ) {
        require(srcW > 0 && srcH > 0 && src.size >= srcW * srcH * 3) {
            "source $srcW x $srcH does not fit ${src.size} values"
        }
        require(outW > 0 && outH > 0 && out.size >= outW * outH * 3) {
            "output $outW x $outH does not fit ${out.size} values"
        }
        require(placement.bufferWidth == srcW && placement.bufferHeight == srcH) {
            "placement for ${placement.bufferWidth}x${placement.bufferHeight}, frame is ${srcW}x$srcH"
        }
        val kx = placement.canvasWidth / outW
        val ky = placement.canvasHeight / outH
        val m = placement.canvasToSource
        val clip = placement.sourceClip
        val xSpan = TransformMath.pixelSpan(clip.left, clip.right, srcW)
        val ySpan = TransformMath.pixelSpan(clip.top, clip.bottom, srcH)
        val minX = xSpan.first.toDouble()
        val maxX = xSpan.last.toDouble()
        val minY = ySpan.first.toDouble()
        val maxY = ySpan.last.toDouble()
        val lastX = xSpan.last
        val lastY = ySpan.last
        val stride = srcW * 3
        var oi = 0
        for (y in 0 until outH) {
            val cy = (y + 0.5) * ky
            for (x in 0 until outW) {
                val cx = (x + 0.5) * kx
                val sx = m.a * cx + m.b * cy + m.c
                val sy = m.d * cx + m.e * cy + m.f
                if (xSpan.isEmpty() || ySpan.isEmpty() ||
                    sx < clip.left || sx >= clip.right || sy < clip.top || sy >= clip.bottom
                ) {
                    out[oi++] = background
                    out[oi++] = background
                    out[oi++] = background
                    continue
                }
                val fx = (sx - 0.5).coerceIn(minX, maxX)
                val fy = (sy - 0.5).coerceIn(minY, maxY)
                val x0 = floor(fx).toInt()
                val y0 = floor(fy).toInt()
                val x1 = if (x0 + 1 <= lastX) x0 + 1 else x0
                val y1 = if (y0 + 1 <= lastY) y0 + 1 else y0
                val ax = fx - x0
                val ay = fy - y0
                val p00 = y0 * stride + x0 * 3
                val p01 = y0 * stride + x1 * 3
                val p10 = y1 * stride + x0 * 3
                val p11 = y1 * stride + x1 * 3
                for (ch in 0 until 3) {
                    val v00 = src[p00 + ch].toInt() and 0xFFFF
                    val v01 = src[p01 + ch].toInt() and 0xFFFF
                    val v10 = src[p10 + ch].toInt() and 0xFFFF
                    val v11 = src[p11 + ch].toInt() and 0xFFFF
                    val top = v00 + (v01 - v00) * ax
                    val bot = v10 + (v11 - v10) * ax
                    out[oi++] = (top + (bot - top) * ay + 0.5).toInt().coerceIn(0, 65535).toShort()
                }
            }
        }
    }
}
