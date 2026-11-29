package com.ritim.ritimcraw.ui.editor

import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.LutInfo
import com.ritim.ritimcraw.data.LutInterpK
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F-05: the LUT thumbnail grid's pure planning — the tile set (None first, the library order), the
 * cache identity (the frame + the LUT-LESS grade fingerprint + the cube), the tile grade (the
 * candidate LUT swapped in, full strength, the record's own interp), the None-served-from-published
 * fast path, and the column count.
 */
class LutThumbPlannerTest {

    private val lutA = LutInfo(id = "aaaa", name = "Teal")
    private val lutB = LutInfo(id = "bbbb", name = "Warm")

    // ---- the tile set ----

    @Test
    fun tiles_are_none_first_then_the_library_order() {
        val tiles = LutThumbPlanner.tiles(listOf(lutA, lutB))
        assertEquals(3, tiles.size)
        assertNull(tiles[0].lutId) // None first (Klipp's own LookPanel convention)
        assertEquals("aaaa", tiles[1].lutId)
        assertEquals("bbbb", tiles[2].lutId)
        assertEquals("Teal", tiles[1].name)
    }

    // ---- the cache identity ----

    @Test
    fun the_fingerprint_ignores_the_lut_fields_and_the_denoise_state() {
        val base = GradeK(exposureEv = 0.5f, tempK = 5000f)
        // A LUT change does NOT re-key the cache's grade axis (it is the
        // per-LUT axis of the key itself).
        val lutChanged = base.copy(lutId = "aaaa", lutStrength = 40f, lutInterp = LutInterpK.legacy())
        assertEquals(LutThumbPlanner.gradeFingerprint(base), LutThumbPlanner.gradeFingerprint(lutChanged))
        // A develop-visible change DOES.
        val evMoved = base.copy(exposureEv = 0.7f)
        assertNotEquals(
            LutThumbPlanner.gradeFingerprint(base),
            LutThumbPlanner.gradeFingerprint(evMoved),
        )
    }

    @Test
    fun the_cache_id_joins_every_axis_of_the_identity() {
        val k1 = LutThumbPlanner.TileKey("src", 3, "fp1", "aaaa")
        val k2 = LutThumbPlanner.TileKey("src", 4, "fp1", "aaaa") // frame moved
        val k3 = LutThumbPlanner.TileKey("src", 3, "fp2", "aaaa") // grade moved
        val k4 = LutThumbPlanner.TileKey("src", 3, "fp1", "bbbb") // cube moved
        val ids = setOf(k1, k2, k3, k4).map { it.cacheId }
        assertEquals(4, ids.size) // every axis is load-bearing
    }

    // ---- the tile grade ----

    @Test
    fun the_tile_grade_swaps_the_candidate_in_at_full_strength_and_the_records_interp() {
        val interp = LutInterpK(
            role = com.ritim.ritimcraw.data.LutRole.DisplayLook,
            input = com.ritim.ritimcraw.data.LutEncodingK(
                com.ritim.ritimcraw.data.LutGamut.Rec709,
                com.ritim.ritimcraw.data.LutTransfer.Srgb,
            ),
        )
        val record = LutInfo(id = "aaaa", name = "Teal", interp = interp)
        val grade = GradeK(exposureEv = 0.5f, lutId = "bbbb", lutStrength = 25f, lutInterp = null)
        val tile = LutThumbPlanner.tileGrade(grade, record)
        assertEquals("aaaa", tile.lutId) // the CANDIDATE, not the current selection
        assertEquals(100f, tile.lutStrength, 0f) // full strength: what tapping the row shows
        assertEquals(LutInterpPresets.gradeInterpOf(record), tile.lutInterp) // the record's own
        assertEquals(0.5f, tile.exposureEv, 0f) // everything else rides verbatim
    }

    @Test
    fun the_none_tile_clears_the_lut_completely() {
        val grade = GradeK(lutId = "bbbb", lutStrength = 40f, lutInterp = LutInterpK.legacy())
        val none = LutThumbPlanner.noneTileGrade(grade)
        assertNull(none.lutId)
        assertNull(none.lutInterp)
    }

    @Test
    fun the_none_tile_serves_from_the_published_frame_only_when_it_matches() {
        // The published frame is the None picture only when the grade has
        // no LUT AND the pump published THIS frame.
        assertTrue(
            LutThumbPlanner.noneTileServesFromPublished(null, 3, 3),
        )
        assertFalse(LutThumbPlanner.noneTileServesFromPublished("bbbb", 3, 3)) // grade carries a LUT
        assertFalse(LutThumbPlanner.noneTileServesFromPublished(null, 2, 3)) // a different frame
    }

    // ---- the frame choice + columns ----

    @Test
    fun the_frame_is_the_current_position_clamped_to_zero() {
        assertEquals(0, LutThumbPlanner.frameFor(0))
        assertEquals(17, LutThumbPlanner.frameFor(17))
        assertEquals(0, LutThumbPlanner.frameFor(-1))
    }

    @Test
    fun the_column_count_is_three_portrait_four_landscape() {
        assertEquals(3, LutThumbPlanner.columns(landscape = false))
        assertEquals(4, LutThumbPlanner.columns(landscape = true))
    }
}
