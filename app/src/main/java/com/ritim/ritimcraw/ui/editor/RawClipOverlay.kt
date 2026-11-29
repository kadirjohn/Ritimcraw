package com.ritim.ritimcraw.ui.editor

import com.ritim.ritimcraw.engine.RawClipGeometry
import com.ritim.ritimcraw.engine.RawClipMap
import com.ritim.ritimcraw.data.CropState

/**
 * THE RAW SENSOR CLIPPING OVERLAY (P2, owner feature draft §3): the
 * sensor-domain clip map painted INTO a derived copy of the displayed
 * frame's pixels — the zebra's SIBLING in the same architecture (the
 * stripes/tints ride the preview's exact transform because they are
 * baked into the pixels themselves; the scope compute keeps analyzing
 * the CLEAN frame; the GPU window path stays GPU — see the screen's
 * zebra paint effect, whose gating this feature mirrors). Where the
 * zebra flags what the DEVELOPED display clips, this map flags what
 * the SENSOR captured: a window that reads RED here means the region's
 * R photosites saturated at the RAW white level; after highlight
 * recovery the developed window may look toned-down while the sensor
 * map keeps its saturation — the diagnostic the feature exists for
 * (DCG, high-contrast shots). The two domains never mix: the zebra's
 * threshold lives on the display luma, this map's on the RAW white
 * level, and neither ever lights the other's badges.
 *
 * PAINT LANGUAGE: per display pixel, the channel TINTS of the channels
 * whose clipped-site share under the pixel reaches
 * [RawClipGeometry.TINT_FRACTION] — red/green/blue translucency that
 * converges toward the channel mix (R+G reads yellow-ish, R+G+B reads
 * the blown highlight's warm white). NOT the zebra's diagonal stripes:
 * the stripes say "clipping warning"; this map's job is WHICH CHANNEL
 * saturated, so the color IS the information (the draft's red-window
 * example). The tint strength is [TINT_ALPHA]/255 blended toward the
 * pixel's own color — the footage stays readable under the map (the
 * zebra's own semi-transparency rule).
 *
 * PURE DECISIONS ONLY (JVM-testable, no Compose): [tintFor] (the
 * channel-bit -> tint mapping) and [paint] (pixels in, pixels out —
 * the whole per-frame cost is ONE pass, int arithmetic, no allocation
 * beyond the output array). The device test (the owner's) only
 * verifies the composable wiring: the toggle, the tints over a blown
 * window, the same-region stability under exposure moves.
 */
object RawClipOverlay {

    /** The tint strength: 0..255, the fraction blended into a tinted pixel. */
    const val TINT_ALPHA = 110

    /**
     * The channel tints (the photosite channels the bits name):
     * R = the scope trace's red, G = its green, B = its blue — the
     * scope's own channel vocabulary so the map and the RAW histogram's
     * channel pills read as one instrument (ScopeLook's channel colors,
     * single-sourced by value here because ui.editor may not import
     * Compose color types in this pure object's API — the values are
     * pinned equal by test).
     */
    const val RED_TINT = 0x5A
    const val GREEN_TINT = 0x7A
    const val BLUE_TINT = 0xFF

    /**
     * The 8-bit tint components of [channelBit] (1=R, 2=G, 4=B) as ARGB
     * tint weights, or null when the channel did not saturate. Pure.
     */
    fun tintFor(bits: Int, channelBit: Int): Int? =
        if (bits and channelBit != 0) when (channelBit) {
            1 -> RED_TINT
            2 -> GREEN_TINT
            else -> BLUE_TINT
        } else null

    /**
     * Blends [tintR]/[tintG]/[tintB] (0..255 each, 0 = no tint) into the
     * packed pixel [p] and returns the result. The tint ADDS toward the
     * channel's color at [TINT_ALPHA] strength: each tinted channel
     * moves (tint - v) * alpha/255 toward the tint — a single
     * application per pixel (the caller passes the SUM of the channel
     * tints already resolved, see [paint]), so the math is one integer
     * blend per channel, the zebra paint's own shape.
     */
    fun blendPixel(p: Int, tintR: Int, tintG: Int, tintB: Int): Int {
        // No tint at all: VERBATIM (the zebra paint's clean-pixel rule —
        // integer blend coefficients move even a zero-tint channel).
        if (tintR == 0 && tintG == 0 && tintB == 0) return p
        val a = TINT_ALPHA
        val inv = 255 - a
        val r = (p shr 16) and 0xFF
        val g = (p shr 8) and 0xFF
        val b = p and 0xFF
        val rr = (r * inv + tintR * a) / 255
        val gg = (g * inv + tintG * a) / 255
        val bb = (b * inv + tintB * a) / 255
        return (p and 0xFF000000.toInt()) or (rr shl 16) or (gg shl 8) or bb
    }

    /**
     * Paints the sensor clip map over [argb] (packed 0xAARRGGBB,
     * row-major, [width] x [height] — the DISPLAYED frame's own pixels,
     * already developed + upright + cropped the way the published frame
     * is) and returns a NEW array (the input is never modified — the
     * scope compute keeps analyzing the CLEAN frame, only the display
     * swaps to the mapped copy — the ZebraOverlay.paint contract).
     *
     * The geometry chain (the preview's own, resolved per pixel):
     *   displayed (x, y) --quarter-turn inverse--> binned (bx, by)
     *   --sensor span--> the sites under that binned cell
     *   --channel share--> the tint bits
     * [orientationDeg] is the CONTAINER orientation the develop rotated
     * by (the published pixels are upright); [cropRect] is the grade's
     * EFFECTIVE-upright crop fraction rect (the paint's input pixels are
     * already cropped, so the rect maps the pixel grid onto the
     * UNCROPPED upright frame the binned pixels span).
     *
     * THE BINNING STRIDE is derived from the pixels THEMSELVES (never a
     * tier guess): the develop renders the binned mosaic 1:1, so the
     * frame's own dims ARE the binned dims — [strideForFrame] recovers
     * the one stride whose Thumbnail dims match the pixels. A paint over
     * the 1280 settle frame and the same paint over the source-size
     * follow-up each resolve their OWN stride (the progressive pause
     * chain's two tiers), so the map tracks whichever frame serves.
     *
     * Null (the honest skip, never a modified array) when the map is
     * absent, level-invalid, or the dims cannot resolve to a stride.
     */
    fun paint(
        argb: IntArray?,
        width: Int,
        height: Int,
        map: RawClipMap?,
        orientationDeg: Int,
        cropRect: CropState.RectF?,
    ): IntArray? {
        if (argb == null || width <= 0 || height <= 0 ||
            argb.size < width * height
        ) {
            return null
        }
        if (map == null || !map.levelsValid || map.bits == null) return null
        // The preview's own geometry chain, mirrored from the pixels.
        val orient = ((orientationDeg % 360) + 360) % 360
        val binnedW = if (orient == 90 || orient == 270) height else width
        val binnedH = if (orient == 90 || orient == 270) width else height
        val stride = RawClipGeometry.strideForFrame(map.width, map.height, binnedW, binnedH)
        if (stride <= 0) return null
        val uprightW = if (orient == 90 || orient == 270) binnedH else binnedW
        val uprightH = if (orient == 90 || orient == 270) binnedW else binnedH
        if (uprightW <= 0 || uprightH <= 0) return null
        // The crop rect: the displayed pixels are the CROPPED region; the
        // binned pixels span the UNCROPPED upright frame. A null rect =
        // the full frame (the crop-neutral fast path).
        val cx = cropRect?.x ?: 0f
        val cy = cropRect?.y ?: 0f
        val cw = (cropRect?.w ?: 1f).coerceIn(0f, 1f)
        val chh = (cropRect?.h ?: 1f).coerceIn(0f, 1f)
        if (cw <= 0f || chh <= 0f) return null
        val out = argb.copyOf()
        for (y in 0 until height) {
            val row = y * width
            // The displayed pixel's uncropped-upright position (fractions
            // of the cropped rect, then of the full upright frame).
            val vFrac = cy + chh * (y + 0.5f) / height
            val uy = (vFrac * uprightH).toInt().coerceIn(0, uprightH - 1)
            for (x in 0 until width) {
                val uFrac = cx + cw * (x + 0.5f) / width
                val ux = (uFrac * uprightW).toInt().coerceIn(0, uprightW - 1)
                val (bx, by) = RawClipGeometry.binnedPixelAt(
                    ux, uy, orient, binnedW, binnedH,
                )
                val bits = RawClipGeometry.cellBits(map, bx, by, stride)
                if (bits == 0) continue
                val tr = tintFor(bits, 1) ?: 0
                val tg = tintFor(bits, 2) ?: 0
                val tb = tintFor(bits, 4) ?: 0
                out[row + x] = blendPixel(argb[row + x], tr, tg, tb)
            }
        }
        return out
    }
}
