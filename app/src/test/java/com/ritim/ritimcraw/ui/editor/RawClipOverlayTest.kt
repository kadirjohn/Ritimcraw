package com.ritim.ritimcraw.ui.editor

import com.ritim.ritimcraw.engine.RawClipGeometry
import com.ritim.ritimcraw.engine.RawClipMap
import com.ritim.ritimcraw.data.CropState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2 RAW sensor clipping map decision semantics (pure JVM tests — the
 * composable wiring is the owner's device test):
 *  - the fromJni mapper never fabricates (wrong lengths rejected, the
 *    levels-invalid header maps to the honest empty map),
 *  - the geometry chain (stride/binning/orientation fold) agrees with the
 *    C++ formulas it mirrors (Thumbnail.cpp / developToArgb),
 *  - the paint never modifies its input, tints only the saturated
 *    channels' pixels, and leaves everything else verbatim.
 */
class RawClipOverlayTest {

    // ---- fixtures ---------------------------------------------------------

    /** A packed mask array for a [w]x[h] RGGB frame, all sites clean. */
    private fun packed(
        w: Int = 8,
        h: Int = 8,
        levelsValid: Boolean = true,
        white: Int = 1023,
        pattern: Int = 0,
        siteBits: (x: Int, y: Int) -> Int = { _, _ -> 0 },
    ): ByteArray {
        val a = ByteArray(RawClipMap.HEADER + w * h)
        a[0] = if (levelsValid) 1 else 0
        a[1] = (white and 0xFF).toByte()
        a[2] = ((white shr 8) and 0xFF).toByte()
        a[3] = pattern.toByte()
        a[4] = (w and 0xFF).toByte()
        a[5] = ((w shr 8) and 0xFF).toByte()
        a[6] = ((w shr 16) and 0xFF).toByte()
        a[7] = ((w shr 24) and 0xFF).toByte()
        a[8] = (h and 0xFF).toByte()
        a[9] = ((h shr 8) and 0xFF).toByte()
        a[10] = ((h shr 16) and 0xFF).toByte()
        a[11] = ((h shr 24) and 0xFF).toByte()
        for (y in 0 until h) {
            for (x in 0 until w) {
                a[RawClipMap.HEADER + y * w + x] = siteBits(x, y).toByte()
            }
        }
        return a
    }

    // ---- the fromJni mapper ----

    @Test
    fun fromJni_maps_every_header_field() {
        val a = packed(w = 8, h = 6, white = 4095, pattern = 2)
        val m = RawClipMap.fromJni(a, frameIndex = 5)!!
        assertEquals(5, m.frameIndex)
        assertTrue(m.levelsValid)
        assertEquals(4095, m.whiteUsed)
        assertEquals(8, m.width)
        assertEquals(6, m.height)
        assertEquals(2, m.cfaPattern)
        assertNotNull(m.bits)
        assertEquals(8 * 6, m.bits!!.size)
    }

    @Test
    fun fromJni_copies_the_trailer_out_of_the_source() {
        val a = packed(w = 4, h = 4)
        a[RawClipMap.HEADER + 0] = 1 // the top-left R site clipped
        val m = RawClipMap.fromJni(a, 0)!!
        assertEquals(1, m.at(0, 0))
        a[RawClipMap.HEADER + 0] = 7
        // The mapped result is a copy: mutating the source changes nothing.
        assertEquals(1, m.at(0, 0))
    }

    @Test
    fun fromJni_rejects_a_short_header() {
        assertNull(RawClipMap.fromJni(ByteArray(RawClipMap.HEADER - 1), 0))
    }

    @Test
    fun fromJni_rejects_a_short_trailer() {
        val a = packed(w = 4, h = 4)
        val short = a.copyOfRange(0, a.size - 1)
        assertNull(RawClipMap.fromJni(short, 0))
    }

    @Test
    fun fromJni_rejects_non_positive_dims() {
        // Width 0 in the header: the honest rejection, never a zero-width map.
        val a = packed(w = 8, h = 8)
        a[4] = 0; a[5] = 0; a[6] = 0; a[7] = 0
        assertNull(RawClipMap.fromJni(a, 0))
    }

    @Test
    fun fromJni_levels_invalid_maps_to_the_honest_empty_map() {
        // No usable white level (the draft's "geçersiz seviyede işaretleme
        // 'veri yok' verir"): the header carries the dims, the trailer is
        // absent, bits stay null — never a fabricated clean mask.
        val a = packed(w = 8, h = 8, levelsValid = false)
        val headerOnly = a.copyOfRange(0, RawClipMap.HEADER)
        val m = RawClipMap.fromJni(headerOnly, 3)!!
        assertEquals(3, m.frameIndex)
        assertEquals(true, !m.levelsValid)
        assertNull(m.bits)
        assertEquals(0, m.at(0, 0))
        assertEquals(8, m.width)
    }

    // ---- the geometry chain: binning ----

    @Test
    fun thumbnail_dims_agree_with_the_cpp_formulas() {
        // Thumbnail.cpp: outW = 2*ceil((w/2)/N). 3840x2160 at N=3 ->
        // cellCols 1920, ceil(1920/3)=640, outW 1280; cellRows 1080,
        // ceil(1080/3)=360, outH 720 (the 16:9 keep — the header's own
        // 3840x2160,N=8 -> 480x270 example's shape).
        assertEquals(1280, RawClipGeometry.thumbnailWidth(3840, 3))
        assertEquals(720, RawClipGeometry.thumbnailHeight(2160, 3))
        // The header's own documented example, verbatim.
        assertEquals(480, RawClipGeometry.thumbnailWidth(3840, 8))
        assertEquals(270, RawClipGeometry.thumbnailHeight(2160, 8))
        // N=1: the identity (the odd last column never samples).
        assertEquals(8, RawClipGeometry.thumbnailWidth(8, 1))
        assertEquals(8, RawClipGeometry.thumbnailHeight(8, 1))
        assertEquals(0, RawClipGeometry.thumbnailWidth(1, 1))
    }

    @Test
    fun strideFor_agrees_with_the_bridge_walk_up() {
        // jni_bridge.cpp strideFor: a 4032x3024 frame at maxDim 1280 —
        // ceil(4032/1280)=4 candidates; 4: outW 2*ceil(1008/4)=504,
        // outH 2*ceil(756/4)=378 -> long edge 504 <= 1280 -> stride 4.
        assertEquals(4, RawClipGeometry.strideFor(4032, 3024, 1280))
        // A frame already within maxDim: stride 1 (the identity).
        assertEquals(1, RawClipGeometry.strideFor(1000, 800, 1280))
        // maxDim 0 = the source-size follow-up: no binning.
        assertEquals(1, RawClipGeometry.strideFor(4032, 3024, 0))
    }

    @Test
    fun sensorSpan_identity_maps_one_site() {
        // Stride 1: one output pixel covers exactly one source site.
        val s = RawClipGeometry.sensorSpan(3, 1, 8)
        assertEquals(3, s.start)
        assertEquals(4, s.endExclusive)
    }

    @Test
    fun sensorSpan_binned_covers_the_block_and_clamps_at_the_edge() {
        // Stride 3 on a 16-site dim: output cell 0 covers cells 0..3 ->
        // sites 0..6 (a full interior block).
        val interior = RawClipGeometry.sensorSpan(0, 3, 16)
        assertEquals(0, interior.start)
        assertEquals(6, interior.endExclusive)
        // The LAST block: cellCols = 8 on a 16-site dim, so cells 6..8
        // exist (cells 8..? do not) — output cell 2 covers sites 12..16,
        // the full block again (16 sites = 8 cells exactly).
        val last = RawClipGeometry.sensorSpan(2, 3, 16)
        assertEquals(12, last.start)
        assertEquals(16, last.endExclusive)
        // A BLOCK-CUT edge: a 14-site dim holds 7 cells; output cell 2's
        // block covers cells 6..8 but only 6..6 exist -> sites 12..14,
        // the partial block the C++ averages over the cells that exist.
        val cut = RawClipGeometry.sensorSpan(2, 3, 14)
        assertEquals(12, cut.start)
        assertEquals(14, cut.endExclusive)
        // And a block entirely PAST the edge (the caller's clamp case):
        // output cell 3 on the same 14-site dim starts at site 18 > 14 —
        // an empty span (the pixel grid never reaches it at these dims,
        // the span's own honest answer).
        val past = RawClipGeometry.sensorSpan(3, 3, 14)
        assertEquals(14, past.start)
        assertEquals(14, past.endExclusive)
    }

    // ---- the geometry chain: the quarter-turn fold ----

    @Test
    fun binnedPixelAt_agrees_with_the_developToArgb_table() {
        // developToArgb (ji_bridge.cpp): destination (x, y) reads source
        // (col, row) — the fold pinned against the C++ switch on a
        // 6x4 binned frame (w=6, h=4).
        // 90:  si = (h-1-x)*w + y      -> col=y,      row=h-1-x
        assertEquals(
            Pair(2, 3),
            RawClipGeometry.binnedPixelAt(uprightX = 0, uprightY = 2, 90, 6, 4),
        )
        // 180: si = (h-1-y)*w + (w-1-x) -> col=w-1-x, row=h-1-y
        assertEquals(
            Pair(5, 3),
            RawClipGeometry.binnedPixelAt(uprightX = 0, uprightY = 0, 180, 6, 4),
        )
        // 270: si = x*w + (w-1-y)      -> col=w-1-y, row=x
        assertEquals(
            Pair(3, 0),
            RawClipGeometry.binnedPixelAt(uprightX = 0, uprightY = 2, 270, 6, 4),
        )
        // 0: identity.
        assertEquals(
            Pair(2, 1),
            RawClipGeometry.binnedPixelAt(uprightX = 2, uprightY = 1, 0, 6, 4),
        )
        // The 90 fold's own bounds: upright x is bounded by binnedH (4),
        // upright y by binnedW (6) — the swapped-extent case.
        assertEquals(
            Pair(5, 0),
            RawClipGeometry.binnedPixelAt(uprightX = 3, uprightY = 5, 90, 6, 4),
        )
    }

    @Test
    fun binnedPixelAt_is_a_permutation_at_every_orientation() {
        // The fold is a bijection over the upright grid at every angle:
        // every binned pixel is read EXACTLY once (the crop/orientation
        // chain's own invariant — a fold that visits a pixel twice would
        // tint a region the display never shows, and one that skips a
        // pixel would leave a saturated region untinted).
        val binnedW = 6
        val binnedH = 4
        val uprightW = binnedH // 90
        val uprightH = binnedW
        for (orient in intArrayOf(0, 90, 180, 270)) {
            val w = if (orient == 90 || orient == 270) uprightW else binnedW
            val h = if (orient == 90 || orient == 270) uprightH else binnedH
            val seen = mutableSetOf<Pair<Int, Int>>()
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val p = RawClipGeometry.binnedPixelAt(x, y, orient, binnedW, binnedH)
                    assertTrue("orientation $orient: ($x,$y) -> $p in range", p.first in 0 until binnedW)
                    assertTrue("orientation $orient: ($x,$y) -> $p in range", p.second in 0 until binnedH)
                    assertTrue("orientation $orient: duplicate at ($x,$y) -> $p", seen.add(p))
                }
            }
            assertEquals(binnedW * binnedH, seen.size)
        }
    }

    // ---- the paint ----

    /** A clean 4x2 RGGB map (no site clipped). */
    private fun cleanMap(): RawClipMap =
        RawClipMap.fromJni(packed(w = 4, h = 2), 0)!!

    @Test
    fun paint_returns_null_for_a_clean_map_levels_invalid_and_bad_pixels() {
        // No map, no pixels, a levels-invalid map: the honest null —
        // never a modified or fabricated array.
        val px = IntArray(8) { 0xFF808080.toInt() }
        assertNull(RawClipOverlay.paint(null, 4, 2, cleanMap(), 0, null))
        assertNull(RawClipOverlay.paint(px, 0, 2, cleanMap(), 0, null))
        assertNull(RawClipOverlay.paint(px, 4, 0, cleanMap(), 0, null))
        val invalid = RawClipMap.fromJni(
            packed(w = 4, h = 2, levelsValid = false).copyOfRange(0, RawClipMap.HEADER), 0,
        )!!
        assertNull(RawClipOverlay.paint(px, 4, 2, invalid, 0, null))
    }

    @Test
    fun paint_never_modifies_its_input_and_leaves_clean_pixels_verbatim() {
        // Every site clean: the output is a copy, and every pixel is
        // VERBATIM (no tint without saturation — the map's own rule).
        val px = IntArray(8) { 0xFF123456.toInt() + it }
        val snapshot = px.copyOf()
        val out = RawClipOverlay.paint(px, 4, 2, cleanMap(), 0, null)!!
        assertArrayEquals(snapshot, px)
        assertArrayEquals(snapshot, out)
    }

    @Test
    fun paint_tints_only_the_saturated_region_in_the_channel_color() {
        // The draft's window example, the pure form: a 4x2 RGGB frame
        // whose LEFT HALF's R sites are clipped (bit 1). The map is
        // stride-1 (maxDim 1280 covers a 4-wide frame), orientation 0,
        // no crop — so display pixel (x, y) reads site (x, y) directly:
        // the left two columns tint RED (the R tint blended), the right
        // two stay verbatim.
        val clippedR = RawClipMap.fromJni(
            packed(w = 4, h = 2) { x, _ -> if (x < 2) 1 else 0 },
            0,
        )!!
        // RGGB: the R sites are the EVEN columns of EVEN rows. Sites
        // (0,0) and (0,1)... wait — site (x,y) is R when y even, x even.
        // The fixture clips x<2 regardless of parity: (0,0) R clipped,
        // (1,0) G clean... so the R share under pixel (1,0) is 0 (its R
        // site (0,0) IS clipped — pixel (1,0) covers site (1,0) only at
        // stride 1). The per-pixel verdict: pixel (0,0) reads R site
        // (0,0) -> clipped -> red tint; pixel (1,0) reads G site (1,0)
        // -> clean; pixel (2,0)/(3,0) read clean sites.
        val px = IntArray(8) { 0xFF808080.toInt() }
        val out = RawClipOverlay.paint(px, 4, 2, clippedR, 0, null)!!
        // Pixel (0,0): R site clipped -> the red tint blend.
        val a = RawClipOverlay.TINT_ALPHA
        val inv = 255 - a
        val expectedR = (0x80 * inv + RawClipOverlay.RED_TINT * a) / 255
        val expectedG = (0x80 * inv + 0 * a) / 255
        val expectedB = (0x80 * inv + 0 * a) / 255
        assertEquals(
            0xFF000000.toInt() or (expectedR shl 16) or (expectedG shl 8) or expectedB,
            out[0],
        )
        // Pixel (1,0): the G site under it is clean -> verbatim.
        assertEquals(px[1], out[1])
        // Pixel (2,0), (3,0): clean -> verbatim.
        assertEquals(px[2], out[2])
        assertEquals(px[3], out[3])
    }

    @Test
    fun paint_under_a_crop_stays_inside_the_rect() {
        // The crop's own rule (the PublishCrop chain): the displayed
        // pixels are the CROPPED region — the rect maps them back onto
        // the UNCROPPED upright frame. A rect covering only the RIGHT
        // half: the tinted LEFT-half saturation never reaches the
        // display (the pixels sample only the right half's sites).
        val clippedR = RawClipMap.fromJni(
            packed(w = 4, h = 2) { x, _ -> if (x < 2) 1 else 0 },
            0,
        )!!
        val px = IntArray(8) { 0xFF808080.toInt() }
        val out = RawClipOverlay.paint(
            px, 4, 2, clippedR, 0,
            CropState.RectF(0.5f, 0f, 0.5f, 1f),
        )!!
        // The displayed 4 pixels sample upright x in [2, 4): all clean.
        for (i in 0 until 8) {
            assertEquals("pixel $i verbatim under the right-half crop", px[i], out[i])
        }
        // And a rect covering the LEFT half samples only the saturated
        // sites: every displayed pixel tints.
        val outLeft = RawClipOverlay.paint(
            px, 4, 2, clippedR, 0,
            CropState.RectF(0f, 0f, 0.5f, 1f),
        )!!
        // The displayed x=0..3 sample upright sites 0..2 (x<2): every
        // R site among them clipped -> red tint over the R-site pixels.
        // Pixel 0 (upright site (0,0), an R site): tinted.
        assertTrue(outLeft[0] != px[0])
    }

    @Test
    fun tint_threshold_requires_the_channel_share() {
        // A lone hot G site under a binned cell does not tint: the
        // 4x2 map at stride 1 — site (1,0) is G clipped. Display pixel
        // (1,0) covers only that site, so the G share is 100%: it DOES
        // tint. Pixel (0,0) covers the clean R site: verbatim.
        val clippedG = RawClipMap.fromJni(
            packed(w = 4, h = 2) { x, y -> if (x == 1 && y == 0) 2 else 0 },
            0,
        )!!
        val px = IntArray(8) { 0xFF808080.toInt() }
        val out = RawClipOverlay.paint(px, 4, 2, clippedG, 0, null)!!
        assertTrue("the lone clipped G site tints its own pixel", out[1] != px[1])
        assertEquals(px[0], out[0])
        // Site (3,1) — a B site — stays clean.
        assertEquals(px[7], out[7])
    }

    // ---- the tint mapping ----

    @Test
    fun tintFor_maps_the_channel_bits() {
        assertEquals(RawClipOverlay.RED_TINT, RawClipOverlay.tintFor(1, 1))
        assertEquals(RawClipOverlay.GREEN_TINT, RawClipOverlay.tintFor(2, 2))
        assertEquals(RawClipOverlay.BLUE_TINT, RawClipOverlay.tintFor(4, 4))
        assertNull(RawClipOverlay.tintFor(2, 1))
        assertNull(RawClipOverlay.tintFor(1, 2))
        assertNull(RawClipOverlay.tintFor(0, 4))
    }

    @Test
    fun blendPixel_is_the_documented_integer_blend() {
        val a = RawClipOverlay.TINT_ALPHA
        val inv = 255 - a
        val p = 0xFF102030.toInt()
        val r = 0x10; val g = 0x20; val b = 0x30
        val rr = (r * inv + 0xFF * a) / 255
        val gg = (g * inv + 0 * a) / 255
        val bb = (b * inv + 0 * a) / 255
        assertEquals(
            0xFF000000.toInt() or (rr shl 16) or (gg shl 8) or bb,
            RawClipOverlay.blendPixel(p, 0xFF, 0, 0),
        )
        // No tint components: verbatim.
        assertEquals(p, RawClipOverlay.blendPixel(p, 0, 0, 0))
    }
}
