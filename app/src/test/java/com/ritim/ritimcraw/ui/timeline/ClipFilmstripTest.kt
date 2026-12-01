package com.ritim.ritimcraw.ui.timeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * TL-M1 FILMSTRIP tile rules (pure JVM tests — the composable wiring is
 * the owner's device test): how many tiles a clip block paints from its
 * on-timeline width (at least 1, capped per clip), the even tile spans
 * across the block, the center-crop source rect for one tile, the
 * screen-level cache bound and its eviction rule, and the documented
 * scrim alpha. V1's rule set: ONE frame per source (the library
 * thumbnail repeated), so the bounds guard DRAW cost and CACHE memory —
 * never per-frame decodes (see ClipFilmstrip's KDoc).
 */
class ClipFilmstripTest {

    // ---- tile count ----

    @Test
    fun tile_count_is_one_for_zero_or_negative_width() {
        // A zero/negative width cannot happen through FrameRange (durations
        // are strictly positive), but the RULE still answers honestly:
        // never zero tiles (the caller would divide by zero), never negative.
        assertEquals(1, ClipFilmstrip.tileCount(widthPx = 0f, tileWidthPx = 64f))
        assertEquals(1, ClipFilmstrip.tileCount(widthPx = -100f, tileWidthPx = 64f))
    }

    @Test
    fun tile_count_is_one_below_one_tile_width() {
        // A 40px block with 64px tiles: one tile, stretched to fit (a clip
        // shorter than the tile width still shows its source).
        assertEquals(1, ClipFilmstrip.tileCount(widthPx = 40f, tileWidthPx = 64f))
    }

    @Test
    fun tile_count_scales_with_width() {
        assertEquals(1, ClipFilmstrip.tileCount(widthPx = 64f, tileWidthPx = 64f))
        assertEquals(2, ClipFilmstrip.tileCount(widthPx = 65f, tileWidthPx = 64f))
        assertEquals(2, ClipFilmstrip.tileCount(widthPx = 128f, tileWidthPx = 64f))
        assertEquals(3, ClipFilmstrip.tileCount(widthPx = 129f, tileWidthPx = 64f))
        // TL-M3: there is no longer a stretch-cap at 8 — zoom-in means a
        // 512px block is still 8 tiles, and one more px is 9.
        assertEquals(8, ClipFilmstrip.tileCount(widthPx = 512f, tileWidthPx = 64f))
        assertEquals(9, ClipFilmstrip.tileCount(widthPx = 513f, tileWidthPx = 64f))
    }

    @Test
    fun tile_count_keeps_tiles_near_nominal_width_at_any_zoom() {
        // TL-M3 (replaces the TL-M1 at-most-8 stretch rule): a zoomed-in
        // clip keeps ~64px tiles instead of stretching 8 giant ones.
        assertEquals(157, ClipFilmstrip.tileCount(widthPx = 10_000f, tileWidthPx = 64f))
        val n = ClipFilmstrip.tileCount(widthPx = 150_000f, tileWidthPx = 192f)
        assertEquals(782, n)
        val span = ClipFilmstrip.tileSpan(150_000f, n, 5)
        assertTrue(span.right - span.left in 150f..192f)
    }

    @Test
    fun tile_count_has_a_safety_bound_for_absurd_widths() {
        // The bound is a guard against Int overflow / a degenerate tiny
        // tile width, NOT a visual cap.
        assertEquals(
            ClipFilmstrip.MAX_TILES_PER_CLIP,
            ClipFilmstrip.tileCount(widthPx = Float.MAX_VALUE, tileWidthPx = 64f),
        )
        assertEquals(
            ClipFilmstrip.MAX_TILES_PER_CLIP,
            ClipFilmstrip.tileCount(widthPx = 1_000_000_000f, tileWidthPx = 1f),
        )
        // (audit F1) the bound sits ABOVE every legal block: a 2-hour
        // 240fps clip at 64dp/frame x 3.5 density is ~3.9e8 px = ~2M tiles.
        assertTrue(ClipFilmstrip.MAX_TILES_PER_CLIP > 10_000_000)
    }

    @Test
    fun a_very_long_clip_keeps_nominal_tiles_instead_of_stretching() {
        // (audit F1) the old 4096-tile cap stretched tiles on any block
        // wider than 4096 tiles (64dp/frame: a clip over 4097 frames ~ 137s
        // at 30fps) — the owner's "long clip, frame-level zoom" case.
        val tileW = 192f // 64dp x 3 density
        val widthPx = tileW * 100_000f // 100k tiles
        val n = ClipFilmstrip.tileCount(widthPx, tileW)
        assertEquals(100_000, n)
        val span = ClipFilmstrip.tileSpan(widthPx, n, 50_000)
        assertEquals(tileW, span.right - span.left, 0.5f)
    }

    @Test
    fun tile_span_relative_to_an_offset_keeps_precision_far_from_the_origin() {
        // (audit F1) positions are computed in Double and only the
        // block-RELATIVE result becomes Float: 4e7 px from the block start
        // a Float absolute coordinate has ~4px of quantisation, the
        // relative one must not.
        val tileW = 192.0
        val count = 200_000
        val widthPx = (tileW * count).toFloat() // 3.84e7 px
        val index = 150_000
        val offset = tileW * index - 100.0 // the visible slice starts 100px before tile 150000
        val span = ClipFilmstrip.tileSpan(widthPx, count, index, offset)
        assertEquals(100f, span.left, 0.01f)
        assertEquals(292f, span.right, 0.01f)
    }

    // ---- TL-M3: only the visible window paints ----

    @Test
    fun visible_tiles_cover_exactly_the_window() {
        // 100 tiles of 64px = 6400px. Window 640..1000 -> tiles 10..15.
        assertEquals(10..15, ClipFilmstrip.visibleTileRange(6400f, 100, 640f, 1000f))
    }

    @Test
    fun visible_tiles_clamp_to_the_block() {
        assertEquals(0..2, ClipFilmstrip.visibleTileRange(6400f, 100, -500f, 150f))
        assertEquals(98..99, ClipFilmstrip.visibleTileRange(6400f, 100, 6300f, 9000f))
    }

    @Test
    fun visible_tiles_are_empty_when_the_window_misses_the_block() {
        assertTrue(ClipFilmstrip.visibleTileRange(6400f, 100, 7000f, 8000f).isEmpty())
        assertTrue(ClipFilmstrip.visibleTileRange(6400f, 100, -900f, -10f).isEmpty())
    }

    @Test
    fun visible_tiles_degenerate_inputs_are_empty_or_whole() {
        assertTrue(ClipFilmstrip.visibleTileRange(0f, 1, 0f, 100f).isEmpty())
        assertTrue(ClipFilmstrip.visibleTileRange(6400f, 0, 0f, 100f).isEmpty())
        assertTrue(ClipFilmstrip.visibleTileRange(6400f, 100, Float.NaN, 100f).isEmpty())
        // a window touching a tile boundary exactly does not drag in the neighbor
        assertEquals(1..1, ClipFilmstrip.visibleTileRange(6400f, 100, 64f, 128f))
    }

    @Test
    fun visible_tile_count_is_bounded_by_the_window_not_the_clip() {
        val r = ClipFilmstrip.visibleTileRange(190_000f, 2969, 50_000f, 52_000f)
        assertTrue("was ${r.count()}", r.count() <= 34)
    }

    @Test
    fun tile_count_is_never_zero_or_negative_for_degenerate_inputs() {
        // A zero/negative tile width (a degenerate density read) must not
        // produce a divide-by-zero, 0, or a negative count.
        assertEquals(1, ClipFilmstrip.tileCount(widthPx = 100f, tileWidthPx = 0f))
        assertEquals(1, ClipFilmstrip.tileCount(widthPx = 100f, tileWidthPx = -8f))
        // NaN density read: the honest single tile.
        assertEquals(1, ClipFilmstrip.tileCount(widthPx = 100f, tileWidthPx = Float.NaN))
        assertEquals(1, ClipFilmstrip.tileCount(widthPx = Float.NaN, tileWidthPx = 64f))
    }

    // ---- dp → px (the density conversion, pure arithmetic) ----

    @Test
    fun dp_to_px_scales_by_density() {
        // The tile width's dp→px conversion as pure arithmetic (the
        // composable hands in its LocalDensity as a Float — the same
        // parameter discipline TimelineGeometry uses for pxPerFrame).
        assertEquals(64f, ClipFilmstrip.dpToPx(64f, 1f), 0f)
        assertEquals(168f, ClipFilmstrip.dpToPx(64f, 2.625f), 0.001f)
        // A degenerate density (0 or negative — cannot happen through
        // LocalDensity, but the rule answers honestly): the dp value,
        // never 0 (a 0px tile width would poison tileCount's divide).
        assertEquals(64f, ClipFilmstrip.dpToPx(64f, 0f), 0f)
        assertEquals(64f, ClipFilmstrip.dpToPx(64f, -1f), 0f)
        assertEquals(64f, ClipFilmstrip.dpToPx(64f, Float.NaN), 0f)
    }

    // ---- the tile spans (even spread across the block) ----

    @Test
    fun tile_spans_are_evenly_spaced_across_the_width() {
        // The N tiles divide the block's width evenly (the filmstrip look:
        // frames at equal intervals, the last tile flush with the right
        // edge). Width 128, 64px tiles -> 2 tiles at x=0 and x=64, each
        // 64 wide.
        val first = ClipFilmstrip.tileSpan(widthPx = 128f, count = 2, index = 0)
        assertEquals(0f, first.left, 0f)
        assertEquals(64f, first.right, 0f)
        val second = ClipFilmstrip.tileSpan(widthPx = 128f, count = 2, index = 1)
        assertEquals(64f, second.left, 0f)
        assertEquals(128f, second.right, 0f)
    }

    @Test
    fun tile_spans_cover_uneven_remainders_without_gaps() {
        // 100px width, 2 tiles: each 50 wide — adjacent spans share their
        // boundary value exactly, so rounding at the paint site can never
        // leave a gap at a tile seam.
        val first = ClipFilmstrip.tileSpan(widthPx = 100f, count = 2, index = 0)
        val last = ClipFilmstrip.tileSpan(widthPx = 100f, count = 2, index = 1)
        assertEquals(0f, first.left, 0f)
        assertEquals(50f, first.right, 0.001f)
        assertEquals(first.right, last.left, 0f)
        assertEquals(50f, last.left, 0.001f)
        assertEquals(100f, last.right, 0.001f)
    }

    @Test
    fun tile_span_of_a_single_tile_covers_the_whole_width() {
        val span = ClipFilmstrip.tileSpan(widthPx = 40f, count = 1, index = 0)
        assertEquals(0f, span.left, 0f)
        assertEquals(40f, span.right, 0f)
    }

    @Test
    fun tile_span_coerces_a_degenerate_index() {
        // An out-of-range index (a caller bug) answers the CLAMPED span,
        // never an out-of-bounds rectangle.
        val clampedLow = ClipFilmstrip.tileSpan(widthPx = 100f, count = 2, index = -5)
        assertEquals(0f, clampedLow.left, 0f)
        val clampedHigh = ClipFilmstrip.tileSpan(widthPx = 100f, count = 2, index = 99)
        assertEquals(100f, clampedHigh.right, 0f)
        // A non-positive count answers ONE full-width span.
        val whole = ClipFilmstrip.tileSpan(widthPx = 100f, count = 0, index = 0)
        assertEquals(0f, whole.left, 0f)
        assertEquals(100f, whole.right, 0f)
    }

    // ---- the center-crop source rect ----

    @Test
    fun source_rect_center_crops_a_landscape_thumbnail_to_a_tall_tile() {
        // The source PNG is landscape (256x144, the icon extractor's
        // long-edge shape); the tile is taller than wide. The crop keeps
        // the CENTER of the source, takes the full height, and the width
        // the tile's aspect demands — the same math Klipp's Filmstrip
        // does, stated on the source instead of the destination.
        val rect = ClipFilmstrip.centerCropSrcRect(
            srcW = 256, srcH = 144,
            dstW = 64f, dstH = 48f,
        )
        // scale = max(64/256, 48/144) = 0.3333:
        // sw = 64/0.3333 = 192, sh = 48/0.3333 = 144 (clamped to source
        // height). x offset = (256-192)/2 = 32.
        assertNotNull(rect)
        assertEquals(32, rect!!.x)
        assertEquals(0, rect!!.y)
        assertEquals(192, rect!!.width)
        assertEquals(144, rect!!.height)
    }

    @Test
    fun source_rect_center_crops_a_portrait_thumbnail_to_a_wide_tile() {
        // A portrait source (144x256) in a wide tile (64x48): the crop
        // takes the full width, and the height the tile's aspect demands,
        // centered vertically.
        val rect = ClipFilmstrip.centerCropSrcRect(
            srcW = 144, srcH = 256,
            dstW = 64f, dstH = 48f,
        )
        // scale = max(64/144, 48/256) = 0.4444:
        // sw = 64/0.4444 = 144 (full), sh = 48/0.4444 = 108. y = (256-108)/2 = 74.
        assertNotNull(rect)
        assertEquals(0, rect!!.x)
        assertEquals(74, rect!!.y)
        assertEquals(144, rect!!.width)
        assertEquals(108, rect!!.height)
    }

    @Test
    fun source_rect_is_null_for_a_degenerate_source() {
        // A 0x0 or negative bitmap (a corrupt decode) answers null: the
        // caller paints NO tile for it (the plain block), never a divide-
        // by-zero or a fabricated rect.
        assertNull(ClipFilmstrip.centerCropSrcRect(srcW = 0, srcH = 0, dstW = 64f, dstH = 48f))
        assertNull(ClipFilmstrip.centerCropSrcRect(srcW = -4, srcH = 100, dstW = 64f, dstH = 48f))
        assertNull(ClipFilmstrip.centerCropSrcRect(srcW = 100, srcH = -4, dstW = 64f, dstH = 48f))
    }

    @Test
    fun source_rect_of_a_matching_aspect_is_the_full_source() {
        // Source exactly the tile's aspect: no crop, the whole frame.
        val rect = ClipFilmstrip.centerCropSrcRect(
            srcW = 192, srcH = 144,
            dstW = 64f, dstH = 48f,
        )
        assertNotNull(rect)
        assertEquals(0, rect!!.x)
        assertEquals(0, rect!!.y)
        assertEquals(192, rect!!.width)
        assertEquals(144, rect!!.height)
    }

    // ---- the screen-level cache bound + eviction ----

    @Test
    fun cache_evicts_nothing_at_or_under_the_bound() {
        val cached = setOf("a", "b", "c")
        assertTrue(
            ClipFilmstrip.cacheEvictions(
                cached = cached,
                active = setOf("a"),
                max = 24,
            ).isEmpty(),
        )
        // Exactly at the bound: still nothing.
        assertTrue(
            ClipFilmstrip.cacheEvictions(
                cached = cached,
                active = emptySet(),
                max = 3,
            ).isEmpty(),
        )
    }

    @Test
    fun cache_past_the_bound_evicts_the_inactive_sources() {
        // Over the bound, the bitmaps NO clip uses anymore are dropped
        // (Klipp's retainAll(times) rule, on source ids): stale memory
        // leaves the cache as soon as the bound is exceeded.
        val evict = ClipFilmstrip.cacheEvictions(
            cached = setOf("a", "b", "c", "d"),
            active = setOf("a", "b"),
            max = 3,
        )
        assertEquals(setOf("c", "d"), evict)
    }

    @Test
    fun cache_past_the_bound_keeps_in_use_bitmaps() {
        // Every cached bitmap still in use: evict NOTHING, even over the
        // bound — an in-use bitmap must not disappear under a rendered
        // block (the bound guards STALE memory; a huge active timeline
        // honestly exceeds it).
        val evict = ClipFilmstrip.cacheEvictions(
            cached = setOf("a", "b", "c", "d"),
            active = setOf("a", "b", "c", "d"),
            max = 3,
        )
        assertTrue(evict.isEmpty())
    }

    // ---- the scrim (label legibility) ----

    @Test
    fun scrim_alpha_is_the_documented_half() {
        // The filmstrip renders under a scrim at the documented alpha
        // (the brief's ~0.5: the source shows through, the label stays
        // readable); the value is a named constant so the device pass
        // can tune ONE place.
        assertEquals(0.5f, ClipFilmstrip.FILMSTRIP_ALPHA, 0f)
    }

    // ---- TL-M4a follow-up F2: the decode lock ----

    private class Lab {
        val inFlight = mutableSetOf<String>()
        val cache = HashMap<String, String>()
        var decodes = 0
        val awaitRelease: suspend () -> Unit = { while ("s" in inFlight) yield() }
    }

    @Test
    fun a_lone_caller_decodes_and_releases_the_lock() = runBlocking {
        val lab = Lab()
        val out = ClipFilmstrip.decodeExclusive(
            lab.inFlight, "s", { lab.cache["s"] }, lab.awaitRelease,
        ) { lab.decodes++; "bmp" }
        assertEquals("bmp", out)
        assertEquals(1, lab.decodes)
        assertTrue(lab.inFlight.isEmpty())
    }

    @Test
    fun a_cached_value_short_circuits_without_a_decode() = runBlocking {
        val lab = Lab()
        lab.cache["s"] = "ready"
        val out = ClipFilmstrip.decodeExclusive(
            lab.inFlight, "s", { lab.cache["s"] }, lab.awaitRelease,
        ) { lab.decodes++; "bmp" }
        assertEquals("ready", out)
        assertEquals(0, lab.decodes)
    }

    @Test
    fun a_sibling_waits_for_the_holder_and_reuses_its_result() = runBlocking {
        val lab = Lab()
        val gate = CompletableDeferred<Unit>()
        val first = async {
            ClipFilmstrip.decodeExclusive(
                lab.inFlight, "s", { lab.cache["s"] }, lab.awaitRelease,
            ) {
                lab.decodes++
                gate.await()
                "bmp".also { lab.cache["s"] = it }
            }
        }
        yield() // the holder claims the lock and parks in its decode
        assertTrue("s" in lab.inFlight)
        val second = async {
            ClipFilmstrip.decodeExclusive(
                lab.inFlight, "s", { lab.cache["s"] }, lab.awaitRelease,
            ) { lab.decodes++; "second" }
        }
        yield()
        gate.complete(Unit)
        assertEquals("bmp", first.await())
        assertEquals("bmp", second.await())
        assertEquals(1, lab.decodes)
        assertTrue(lab.inFlight.isEmpty())
    }

    @Test
    fun a_cancelled_holder_releases_the_lock_and_the_waiting_sibling_retries() = runBlocking {
        val lab = Lab()
        val parked = CompletableDeferred<Unit>()
        val holder: Job = launch {
            ClipFilmstrip.decodeExclusive<String>(
                lab.inFlight, "s", { lab.cache["s"] }, lab.awaitRelease,
            ) {
                lab.decodes++
                parked.complete(Unit)
                CompletableDeferred<Unit>().await() // never finishes: cancelled below
                "never"
            }
        }
        parked.await()
        val sibling = async {
            ClipFilmstrip.decodeExclusive(
                lab.inFlight, "s", { lab.cache["s"] }, lab.awaitRelease,
            ) { lab.decodes++; "retried".also { lab.cache["s"] = it } }
        }
        yield()
        assertFalse("sibling must still be waiting", sibling.isCompleted)
        holder.cancelAndJoin()
        assertEquals("retried", sibling.await())
        assertEquals(2, lab.decodes)
        assertTrue(lab.inFlight.isEmpty())
    }

    @Test
    fun a_failed_decode_releases_the_lock_and_the_sibling_tries_for_itself_once() = runBlocking {
        val lab = Lab()
        val gate = CompletableDeferred<Unit>()
        val first = async {
            ClipFilmstrip.decodeExclusive<String>(
                lab.inFlight, "s", { lab.cache["s"] }, lab.awaitRelease,
            ) { lab.decodes++; gate.await(); null }
        }
        yield()
        val second = async {
            ClipFilmstrip.decodeExclusive<String>(
                lab.inFlight, "s", { lab.cache["s"] }, lab.awaitRelease,
            ) { lab.decodes++; null }
        }
        yield()
        gate.complete(Unit)
        assertEquals(null, first.await())
        assertEquals(null, second.await())
        assertEquals(2, lab.decodes) // each tried once, no unbounded retry loop
        assertTrue(lab.inFlight.isEmpty())
    }

    @Test
    fun a_throwing_decode_still_releases_the_lock() = runBlocking {
        val lab = Lab()
        val thrown = try {
            ClipFilmstrip.decodeExclusive<String>(
                lab.inFlight, "s", { lab.cache["s"] }, lab.awaitRelease,
            ) { throw IllegalStateException("boom") }
            false
        } catch (e: IllegalStateException) {
            true
        }
        assertTrue(thrown)
        assertTrue(lab.inFlight.isEmpty())
    }

    @Test
    fun different_sources_do_not_block_each_other() = runBlocking {
        val inFlight = mutableSetOf<String>()
        val gate = CompletableDeferred<Unit>()
        val a = async {
            ClipFilmstrip.decodeExclusive(inFlight, "a", { null }, { while ("a" in inFlight) yield() }) {
                gate.await(); "A"
            }
        }
        yield()
        val b = ClipFilmstrip.decodeExclusive(inFlight, "b", { null }, { while ("b" in inFlight) yield() }) { "B" }
        assertEquals("B", b)
        gate.complete(Unit)
        assertEquals("A", a.await())
    }
}
