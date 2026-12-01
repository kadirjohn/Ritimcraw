package com.ritim.ritimcraw.ui.timeline

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * TL-M1 FILMSTRIP rules — the timeline clip block's thumbnail-tile
 * geometry, extracted from the composables so it is JVM-testable
 * headless (the mission's test rule — composables are owner-verified
 * visually, the RULES are tested; the same discipline as
 * [TimelineGeometry]). No Android imports.
 *
 * THE V1 RULE SET (documented honestly): a clip block tiles its
 * SOURCE'S LIBRARY THUMBNAIL along its width — ONE frame per source,
 * repeated. There is no per-frame decode pipeline here: the
 * ThumbnailStore PNG ([com.ritim.ritimcraw.data.ThumbnailStore]) is
 * decoded once per source and CENTER-CROPPED into each tile (the
 * concept Klipp's Filmstrip borrows, adapted to Ritimcraw's fixed
 * scale). Ritimcraw's zoom (TL-M3) changes the clip's on-timeline width,
 * so the tile count is a pure function of that width —
 * Klipp's whole-second quantize (a zoom-reuse trick) has no equivalent
 * to do here; the BOUNDS Klipp set on its decodes stay as bounds on
 * DRAW cost and CACHE memory instead:
 *   - TL-M3 (zoom): tiles stay near the nominal [TILE_WIDTH_DP] at ANY
 *     zoom (the old at-most-8 stretch cap would smear 8 giant tiles
 *     under zoom-in) and only the tiles inside the visible scroll
 *     window paint ([visibleTileRange]), so draw cost is bounded by
 *     the SCREEN, not the clip; [MAX_TILES_PER_CLIP] is just a safety
 *     bound;
 *   - the screen-level bitmap cache ([cacheEvictions]) holds at most
 *     [MAX_CACHED_SOURCE_BITMAPS] decoded thumbnails and drops the
 *     ones no clip uses anymore as soon as the bound is exceeded
 *     (Klipp's retainAll(times) rule, on source ids).
 *
 * MISSING THUMBNAIL: a source without a persisted PNG (or a failed
 * decode) answers null at the loader seam — the block renders the
 * plain Text-only look it had before TL-M1, never a crash, never a
 * fabricated frame.
 */
object ClipFilmstrip {

    /**
     * One tile's nominal width in dp (Klipp's 64dp, kept): wide enough
     * that a center-cropped frame reads, narrow enough that a
     * typical clip shows several tiles.
     */
    const val TILE_WIDTH_DP = 64f

    /**
     * The per-clip tile SAFETY bound: a guard against Int overflow and a
     * degenerate tiny tile width, NOT a visual cap. Tiles stay near
     * [TILE_WIDTH_DP] at any zoom and only the VISIBLE window paints
     * ([visibleTileRange]). Since TL-M4a (virtualized scroll) a block can
     * be far wider than the old 200000px content cap, so the bound must
     * sit above every legal block (audit F1: at 4096 it stretched tiles of
     * any clip over ~137s at 64dp/frame): a 2-hour 240fps clip at max zoom
     * on a 3.5-density phone is ~3.9e8 px = ~2M tiles; 2^26 (~67M) clears
     * that by 30x and still fits an Int with room.
     */
    const val MAX_TILES_PER_CLIP = 1 shl 26

    /**
     * The screen-level decoded-thumbnail cache bound (Klipp's 24 frames,
     * kept — one Bitmap per SOURCE here, so 24 sources' worth).
     */
    const val MAX_CACHED_SOURCE_BITMAPS = 24

    /**
     * The scrim's alpha over the filmstrip: the source's frames render
     * half-faded under the block's surface color so the clip's label
     * stays readable (the brief's ~0.5 look; a named constant so the
     * owner's device pass can tune ONE place).
     */
    const val FILMSTRIP_ALPHA = 0.5f

    /**
     * dp → px as pure arithmetic: the composable hands its
     * LocalDensity.current.density in (the same parameter discipline
     * [TimelineGeometry] uses for pxPerFrame — the rule never touches
     * the platform). A degenerate density (0, negative, NaN) answers
     * the dp value, never 0 — a 0px tile width would poison
     * [tileCount]'s divide.
     */
    fun dpToPx(dp: Float, density: Float): Float =
        if (density.isFinite() && density > 0f) dp * density else dp

    /**
     * How many tiles a clip block paints: the width divided by the
     * nominal tile width, ROUNDED UP (a partial tile still paints — the
     * last tile stretches to the block's edge, never a gap), AT LEAST 1
     * (every clip shows its source, however short), AT MOST
     * [MAX_TILES_PER_CLIP] (a safety bound — see its KDoc). Degenerate inputs (zero/negative/NaN width,
     * zero/negative/NaN tile width) all answer 1: never 0 (the caller
     * divides by the count), never a divide-by-zero. The ceil runs in
     * Float and coerces to the cap LAST, so an extreme width's
     * Int-overflow never wraps negative before the clamp.
     */
    fun tileCount(widthPx: Float, tileWidthPx: Float): Int {
        if (!widthPx.isFinite() || !tileWidthPx.isFinite()) return 1
        if (widthPx <= 0f || tileWidthPx <= 0f) return 1
        val n = kotlin.math.ceil(widthPx / tileWidthPx).toInt()
        return n.coerceIn(1, MAX_TILES_PER_CLIP)
    }

    /**
     * TL-M3: the tile indices intersecting the visible WINDOW
     * [windowStartPx, windowEndPx] (in the BLOCK's own coordinates —
     * the caller subtracts the block's start from scroll+viewport).
     * Empty when the window misses the block or any input is degenerate
     * (NaN, zero width, no tiles). A window edge sitting exactly on a
     * tile boundary does not pull in the neighbour. Equal-span tiles
     * (see [tileSpan]) make the index arithmetic a divide.
     */
    fun visibleTileRange(
        widthPx: Float,
        count: Int,
        windowStartPx: Float,
        windowEndPx: Float,
    ): IntRange {
        if (count <= 0 || !widthPx.isFinite() || widthPx <= 0f ||
            !windowStartPx.isFinite() || !windowEndPx.isFinite()
        ) {
            return IntRange.EMPTY
        }
        if (windowEndPx <= 0f || windowStartPx >= widthPx || windowEndPx <= windowStartPx) {
            return IntRange.EMPTY
        }
        val tileW = widthPx / count
        val first = kotlin.math.floor(max(windowStartPx, 0f) / tileW).toInt().coerceIn(0, count - 1)
        val last = (kotlin.math.ceil(min(windowEndPx, widthPx) / tileW).toInt() - 1)
            .coerceIn(0, count - 1)
        return if (last < first) IntRange.EMPTY else first..last
    }

    /**
     * One tile's horizontal span within the block: the width divided
     * into [count] equal spans, this tile's [index]'s span. Adjacent
     * spans share their boundary value exactly (index i's right edge
     * IS index i+1's left edge) and the last tile lands flush with the
     * block's right edge — but the PAINT site's independent float→int
     * truncation of each edge can still expose a 1px seam at fractional
     * densities (audit F2), so the paint pads the destination width by
     * +1 to overlap neighbors instead of leaving a hole. A degenerate
     * index clamps into range; a non-positive count answers one
     * full-width span. [offsetPx] shifts the result to the visible
     * slice's own coordinates (the subtraction runs in Double, see below).
     */
    fun tileSpan(widthPx: Float, count: Int, index: Int, offsetPx: Double = 0.0): TileSpan {
        // Double all the way: tile edges sit at index x tileW, up to ~4e8
        // px from the block start — a Float absolute coordinate there has
        // several px of quantisation. Only the RELATIVE result (minus the
        // visible slice's offset) is narrowed to Float, where it is small.
        val safeW = if (widthPx.isFinite() && widthPx > 0f) widthPx.toDouble() else 0.0
        if (count <= 0) return TileSpan((0.0 - offsetPx).toFloat(), (safeW - offsetPx).toFloat())
        val i = index.coerceIn(0, count - 1)
        val tileW = safeW / count
        val left = tileW * i
        val right = if (i == count - 1) safeW else tileW * (i + 1)
        return TileSpan((left - offsetPx).toFloat(), (right - offsetPx).toFloat())
    }

    /**
     * One tile's horizontal extent in the BLOCK's own coordinates:
     * [left]..[right], px (see [tileSpan]).
     */
    data class TileSpan(val left: Float, val right: Float)

    /**
     * The CENTER-CROP source rect for one tile: the source sub-rectangle
     * that, drawn into dstW x dstH, fills the tile with no distortion —
     * the same max-scale crop Klipp's Filmstrip computes, stated on the
     * source (scale = the larger of the two dst/src ratios, so the crop
     * covers the tile; the smaller axis center-offsets). A degenerate
     * source (non-positive width/height) answers null — the caller
     * paints no tile, honestly.
     */
    fun centerCropSrcRect(
        srcW: Int,
        srcH: Int,
        dstW: Float,
        dstH: Float,
    ): TileSrcRect? {
        if (srcW <= 0 || srcH <= 0 || !dstW.isFinite() || !dstH.isFinite() ||
            dstW <= 0f || dstH <= 0f
        ) {
            return null
        }
        val scale = max(dstW / srcW, dstH / srcH)
        val sw = (dstW / scale).toInt().coerceAtMost(srcW)
        val sh = (dstH / scale).toInt().coerceAtMost(srcH)
        return TileSrcRect(
            x = (srcW - sw) / 2,
            y = (srcH - sh) / 2,
            width = sw,
            height = sh,
        )
    }

    /**
     * The bitmaps to DROP from the screen-level cache this frame: a
     * source's decoded thumbnail leaves the cache only when the cache
     * is OVER [max] AND no rendered clip uses the source anymore
     * (Klipp's retainAll(times) rule, on source ids). An in-use bitmap
     * is never evicted, even over the bound — the bound guards STALE
     * memory; a huge active timeline honestly exceeds it.
     */
    fun cacheEvictions(
        cached: Set<String>,
        active: Set<String>,
        max: Int,
    ): Set<String> =
        if (cached.size <= max) emptySet()
        else cached - active

    /**
     * TL-M4a follow-up F2: the screen-level decode LOCK as a pure suspend
     * rule. Clips of ONE source compose in the same frame; the first to claim
     * [key] in [inFlight] decodes, the others WAIT for the release instead of
     * silently giving up (the old claim-in-composition lost a sibling forever
     * once the holder's effect was cancelled before its body ran).
     *
     * The claim happens HERE, inside the caller's coroutine (a LaunchedEffect
     * body): there is no suspension between the successful `add` and the `try`,
     * so a cancellation can never strand the key — either the body never ran
     * (nothing claimed) or the `finally` releases it. After a wait the loop
     * re-checks [cached] (the holder's success is reused, never re-decoded);
     * a holder that failed or was cancelled leaves the key free and the waiter
     * claims it and tries for itself — ONCE: a failing decode returns null, it
     * is not retried in a loop.
     *
     * [awaitRelease] suspends until [key] has left [inFlight] (the screen backs
     * it with `snapshotFlow` over a snapshot-state set; tests with a plain set
     * and `yield`). [decode] returns the value to cache (null = failed).
     */
    suspend fun <T : Any> decodeExclusive(
        inFlight: MutableSet<String>,
        key: String,
        cached: () -> T?,
        awaitRelease: suspend () -> Unit,
        decode: suspend () -> T?,
    ): T? {
        while (true) {
            cached()?.let { return it }
            if (inFlight.add(key)) {
                try {
                    return decode()
                } finally {
                    inFlight.remove(key)
                }
            }
            awaitRelease()
        }
    }

    /** The center-crop source rect (see [centerCropSrcRect]). */
    data class TileSrcRect(val x: Int, val y: Int, val width: Int, val height: Int)
}
