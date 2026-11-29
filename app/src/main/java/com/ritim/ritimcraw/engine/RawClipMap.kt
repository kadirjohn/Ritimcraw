package com.ritim.ritimcraw.engine

/**
 * P2 — THE RAW SENSOR CLIPPING MAP (owner feature draft §3, "RAW sensör
 * clipping haritası"): which SENSOR SITES of one frame saturated at the
 * RAW white level, as a region-paintable mask. The DISPLAY zebra
 * (ZebraOverlay) flags what the DEVELOPED image clips; this map flags
 * what the SENSOR captured — a highlight-recovered window (its developed
 * tone restored) keeps its sensor saturation HERE, the diagnostic the
 * feature exists for (DCG and high-contrast shots). The two domains
 * never mix: the zebra's threshold lives on the display luma, this
 * map's threshold on the RAW white level, and neither ever lights the
 * other's badges (the RawHistogram's own owner rule).
 *
 * MAPPED FROM THE BRIDGE's packed ByteArray (nativeRawClipMap, the
 * rawHistogram precedent): a fixed 12-byte header + one byte per CFA
 * site. PURE and JVM-testable without the native lib — [fromJni] is the
 * single construction path, and it never fabricates: a wrong length is
 * rejected with null (the caller reports a failure instead of guessing).
 *
 * HEADER (fixed 12 bytes; the bridge owns the writer, this owns the
 * reader — the offsets are one definition, mirrored by test):
 *   [0]      = levelsValid (1) / invalid (0)
 *   [1..2]   = the RAW white level actually used, int16 little-endian
 *   [3]      = the CfaPattern ordinal (0=RGGB, 1=GRBG, 2=GBRG, 3=BGGR)
 *   [4..7]   = the CFA width in sites, int32 little-endian
 *   [8..11]  = the CFA height in sites, int32 little-endian
 *   [12..]   = the per-site bits, row-major, w*h bytes:
 *              bit 0 (1) = the R site clipped, bit 1 (2) = a G site,
 *              bit 2 (4) = the B site. 0 = clean.
 *
 * The bits describe the SENSOR domain only — they do not move with
 * exposure/WB/LUT/grade sliders (those act after the sensor data); the
 * map changes only with the frame, exactly like the RAW histogram.
 */
class RawClipMap(
    /** The frame the map describes (the stale guard's key). */
    val frameIndex: Int,
    /** True when the level resolution produced a usable white level. */
    val levelsValid: Boolean,
    /**
     * The RAW white level actually used (the rawHistogramStats
     * resolution: the frame's dynamic white, the container fallback
     * otherwise). -1 when [levelsValid] is false.
     */
    val whiteUsed: Int,
    /** The CFA width in sites. */
    val width: Int,
    /** The CFA height in sites. */
    val height: Int,
    /** The CfaPattern ordinal of the frame (0..3, Source.h's order). */
    val cfaPattern: Int,
    /**
     * The per-site clip bits, row-major, [width]*[height] bytes. Null
     * when [levelsValid] is false — the honest empty map (the caller
     * shows "no data", never a fabricated clean mask).
     */
    val bits: ByteArray?,
) {
    /** The channel bits of the site at sensor (x, y); 0 = clean. */
    fun at(x: Int, y: Int): Int {
        val b = bits ?: return 0
        if (x < 0 || y < 0 || x >= width || y >= height) return 0
        return b[y * width + x].toInt() and 0xFF
    }

    override fun equals(other: Any?): Boolean =
        other is RawClipMap && other.frameIndex == frameIndex &&
            other.levelsValid == levelsValid && other.whiteUsed == whiteUsed &&
            other.width == width && other.height == height &&
            other.cfaPattern == cfaPattern &&
            (other.bits == null) == (bits == null) &&
            (bits == null || other.bits!!.contentEquals(bits))

    override fun hashCode(): Int {
        var hash = frameIndex
        hash = 31 * hash + if (levelsValid) 1 else 0
        hash = 31 * hash + whiteUsed
        hash = 31 * hash + width
        hash = 31 * hash + height
        hash = 31 * hash + cfaPattern
        hash = 31 * hash + (bits?.contentHashCode() ?: 0)
        return hash
    }

    companion object {

        /** The header size — the wire offsets below derive from it. */
        const val HEADER = 12

        /**
         * Maps the bridge's packed mask array to a [RawClipMap]. PURE:
         * copies every field out of [a], never fabricates — a too-short
         * array or a trailer/dims mismatch returns null and the caller
         * reports the failure (the rawHistogram precedent: a drifted
         * contract is surfaced, never papered over).
         */
        fun fromJni(a: ByteArray, frameIndex: Int): RawClipMap? {
            if (a.size < HEADER) return null
            val valid = a[0].toInt() != 0
            val white = (a[1].toInt() and 0xFF) or ((a[2].toInt() and 0xFF) shl 8)
            val pattern = a[3].toInt() and 0xFF
            val w = (a[4].toInt() and 0xFF) or
                ((a[5].toInt() and 0xFF) shl 8) or
                ((a[6].toInt() and 0xFF) shl 16) or
                ((a[7].toInt() and 0xFF) shl 24)
            val h = (a[8].toInt() and 0xFF) or
                ((a[9].toInt() and 0xFF) shl 8) or
                ((a[10].toInt() and 0xFF) shl 16) or
                ((a[11].toInt() and 0xFF) shl 24)
            if (w <= 0 || h <= 0) return null
            val expected = HEADER + w * h
            if (!valid) {
                // The honest no-data case: header only (the trailer is
                // absent by the bridge's own contract).
                return RawClipMap(
                    frameIndex = frameIndex,
                    levelsValid = false,
                    whiteUsed = -1,
                    width = w,
                    height = h,
                    cfaPattern = pattern,
                    bits = null,
                )
            }
            if (a.size < expected) return null
            return RawClipMap(
                frameIndex = frameIndex,
                levelsValid = true,
                whiteUsed = white,
                width = w,
                height = h,
                cfaPattern = pattern,
                bits = a.copyOfRange(HEADER, expected),
            )
        }
    }
}

/**
 * THE MAP'S GEOMETRY (pure, JVM-testable): the sensor-space clip mask
 * folded into the PREVIEW's display space, the exact chain the preview
 * renders through — CFA binning (the thumbnail stride), the container
 * orientation quarter-turn, and the crop rect clip. The zebra rides
 * inside the displayed pixels so its geometry is free; the sensor map
 * must be a sibling LAYER, so its geometry lives HERE as pure math the
 * tests pin against the same formulas Thumbnail.cpp/developToArgb carry
 * (the cell-aligned binning: outW = 2*ceil(cellCols/N), the quarter-turn
 * index fold developToArgb applies).
 *
 * THE PAINT DECISION: for each DISPLAY cell the map answers which
 * channels' SITES saturated inside it — a cell clips R when ANY R site
 * under it clips (the draft's "bölgede kanal başına doygun örnek oranı":
 * the overlay paints the channel's tint when the share reaches
 * [TINT_FRACTION] of the sites of that channel under the cell, so a
 * lone hot pixel never paints a whole preview cell).
 */
object RawClipGeometry {

    /** The tint gate: the channel's clipped-site share that paints. */
    const val TINT_FRACTION = 0.25f

    /**
     * The stride N the preview's develop ran at, derived EXACTLY the
     * bridge's strideFor way (the walk-up loop; Thumbnail.cpp's own
     * bounds): the long edge must fit maxDim. maxDim <= 0 means stride 1
     * (the source-size follow-up render). Pure mirror of jni_bridge.cpp
     * strideFor + Thumbnail.cpp thumbnailWidth/Height — pinned by test.
     */
    fun strideFor(width: Int, height: Int, maxDim: Int): Int {
        if (width < 2 || height < 2) return 1
        val longEdge = maxOf(width.toLong(), height.toLong())
        if (maxDim <= 0 || longEdge <= maxDim) return 1
        var n = ((longEdge + maxDim - 1) / maxDim).toInt()
        if (n < 1) n = 1
        while (n < 64) {
            val outW = thumbnailWidth(width, n)
            val outH = thumbnailHeight(height, n)
            if (outW == 0 || outH == 0) break
            if (maxOf(outW.toLong(), outH.toLong()) <= maxDim) return n
            ++n
        }
        return n
    }

    /** Thumbnail.cpp thumbnailWidth: 2*ceil((width/2)/N). */
    fun thumbnailWidth(width: Int, strideEvery: Int): Int {
        if (width < 2 || strideEvery < 1) return 0
        val cellCols = width / 2
        return 2 * ((cellCols + strideEvery - 1) / strideEvery)
    }

    /** Thumbnail.cpp thumbnailHeight: 2*ceil((height/2)/N). */
    fun thumbnailHeight(height: Int, strideEvery: Int): Int {
        if (height < 2 || strideEvery < 1) return 0
        val cellRows = height / 2
        return 2 * ((cellRows + strideEvery - 1) / strideEvery)
    }

    /**
     * The sensor row/column range a developed (binned) pixel covers:
     * output pixel px covers source cells [px*N, px*N+N), each cell
     * spanning 2 site rows/columns — clamped to the sensor's extent
     * (Thumbnail.cpp's own edge rule: a block cut by the edge averages
     * the cells that exist).
     */
    data class SiteSpan(val start: Int, val endExclusive: Int)

    fun sensorSpan(outPixel: Int, strideEvery: Int, sensorDim: Int): SiteSpan {
        if (strideEvery <= 1) {
            // Identity: one output pixel = one source site (the odd
            // last row/column of the frame never samples — Thumbnail's
            // own floor rule).
            val lo = outPixel
            val hi = minOf(outPixel + 1, sensorDim)
            return SiteSpan(lo, hi)
        }
        val cellStart = outPixel * strideEvery
        val lo = minOf(cellStart * 2, sensorDim)
        val hi = minOf((cellStart + strideEvery) * 2, sensorDim)
        return SiteSpan(lo, hi)
    }

    /**
     * The stride whose Thumbnail dims match a developed frame's own
     * pixels — the stride RECOVERY, not a guess: the develop renders the
     * binned mosaic 1:1, so a 4032-wide sensor at stride 4 publishes a
     * 1008-wide frame. [binnedW]/[binnedH] are the frame's own dims in
     * the PRE-rotation (binned) space (the caller already undid any
     * quarter turn). Returns 0 when no stride matches (a frame that is
     * not a binning of this sensor — the honest refusal, never a wrong
     * stride).
     */
    fun strideForFrame(
        sensorWidth: Int,
        sensorHeight: Int,
        binnedW: Int,
        binnedH: Int,
    ): Int {
        if (sensorWidth < 2 || sensorHeight < 2) return 0
        if (binnedW <= 0 || binnedH <= 0) return 0
        for (n in 1 until 64) {
            if (thumbnailWidth(sensorWidth, n) == binnedW &&
                thumbnailHeight(sensorHeight, n) == binnedH
            ) {
                return n
            }
        }
        return 0
    }

    /**
     * ONE DISPLAY cell's channel bits: the clip bits of every sensor site
     * under developed pixel (dx, dy) OR'd together when the channel's
     * clipped-site share reaches [TINT_FRACTION], else masked off. The
     * decision is PER CHANNEL over the cell's OWN sites of that channel
     * (a Bayer cell holds one R, two G, one B site; a binned cell holds
     * N*N of each) — so a half-saturated R under a clean G paints R, the
     * draft's red-window example.
     */
    fun cellBits(
        map: RawClipMap,
        dx: Int,
        dy: Int,
        strideEvery: Int,
    ): Int {
        if (!map.levelsValid || map.bits == null) return 0
        val sx = sensorSpan(dx, strideEvery, map.width)
        val sy = sensorSpan(dy, strideEvery, map.height)
        var rClip = 0; var rAll = 0
        var gClip = 0; var gAll = 0
        var bClip = 0; var bAll = 0
        for (y in sy.start until sy.endExclusive) {
            for (x in sx.start until sx.endExclusive) {
                val ch = siteChannel(map.cfaPattern, x, y)
                val bit = map.at(x, y)
                when (ch) {
                    0 -> { rAll++; if (bit and 1 != 0) rClip++ }
                    1 -> { gAll++; if (bit and 2 != 0) gClip++ }
                    else -> { bAll++; if (bit and 4 != 0) bClip++ }
                }
            }
        }
        var out = 0
        if (rAll > 0 && rClip.toFloat() / rAll >= TINT_FRACTION) out = out or 1
        if (gAll > 0 && gClip.toFloat() / gAll >= TINT_FRACTION) out = out or 2
        if (bAll > 0 && bClip.toFloat() / bAll >= TINT_FRACTION) out = out or 4
        return out
    }

    /** The photosite channel (0=R, 1=G, 2=B) of the site at (x, y). */
    fun siteChannel(cfaPattern: Int, x: Int, y: Int): Int = when (cfaPattern) {
        0 -> if (y % 2 == 0) (if (x % 2 == 0) 0 else 1) else (if (x % 2 == 0) 1 else 2) // RGGB
        1 -> if (y % 2 == 0) (if (x % 2 == 0) 1 else 0) else (if (x % 2 == 0) 2 else 1) // GRBG
        2 -> if (y % 2 == 0) (if (x % 2 == 0) 1 else 2) else (if (x % 2 == 0) 0 else 1) // GBRG
        else -> if (y % 2 == 0) (if (x % 2 == 0) 2 else 1) else (if (x % 2 == 0) 1 else 0) // BGGR
    }

    /**
     * The BINNED (sensor-layout, pre-rotation) pixel an UPRIGHT preview
     * pixel reads, through the quarter-turn's exact inverse — the same
     * index fold developToArgb's output loop applies (ji_bridge.cpp:
     * destination (x, y) reads source column/row):
     *   90:  col = y,               row = binnedH - 1 - x
     *   180: col = binnedW - 1 - x,  row = binnedH - 1 - y
     *   270: col = binnedW - 1 - y,  row = x
     *   0:   col = x,               row = y
     * with the UPRIGHT dims the quarter turn produces (90/270: upright x
     * is bounded by binnedH, upright y by binnedW — the swapped bounds
     * are exactly why the fold needs both dims). Pure; pinned by test
     * against the C++ table.
     */
    fun binnedPixelAt(
        uprightX: Int,
        uprightY: Int,
        orientationDeg: Int,
        binnedW: Int,
        binnedH: Int,
    ): Pair<Int, Int> = when (((orientationDeg % 360) + 360) % 360) {
        90 -> Pair(uprightY, binnedH - 1 - uprightX)
        180 -> Pair(binnedW - 1 - uprightX, binnedH - 1 - uprightY)
        270 -> Pair(binnedW - 1 - uprightY, uprightX)
        else -> Pair(uprightX, uprightY)
    }
}
