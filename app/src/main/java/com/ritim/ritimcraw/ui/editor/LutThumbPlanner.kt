package com.ritim.ritimcraw.ui.editor

import com.ritim.ritimcraw.data.ExposureKeyframe
import com.ritim.ritimcraw.data.ExposureKeyframes

/**
 * F-05 (the feature report's "LUT tarayıcısında canlı küçük resim ızgarası"): the PURE planning logic
 * behind the LUT thumbnail grid. Which frame feeds the grid, which grade bakes into each tile, what
 * caches where, and what the tile shows while nothing has rendered yet. No Compose, no session, no
 * store — the screen owns every render; this object only decides (the ExposureKeyframeUi /
 * SliderTiers pattern).
 *
 * THE KLIPP REFERENCE (the sibling app, verified read-only on its own source):
 * apps/filmcraft-android/.../ui/editor/Panels.kt's LookPanel renders every filter preset's tile from
 * the ENGINE'S live look_preview of the CURRENT clip at the CURRENT time (render.rs:202 — the engine
 * clones the project, swaps the candidate effect in, renders the frame, and the UI caches by
 * "renderer revision + preset id + time-bucket"). THIS app's equivalent seam is the preview session's
 * own render (PreviewSession.render) with the candidate LUT's lutId + the record's interp — the SAME
 * develop the user's own selection would run, so the tile is the truth, never a fabricated gradient.
 */
object LutThumbPlanner {

    /**
     * The grid tile's long-edge cap (the report's own number: "geçerli karenin 256 px'lik develop
     * çıktısı"). The SCRUB tier (320) would also do, but 256 is the report's stated budget and the
     * clip-thumbnail icon's own target — one number for every small picture the app makes.
     */
    const val TILE_MAX_DIM = 256

    /**
     * The cache's identity for one tile: the frame it was rendered from, the grade EXCEPT the LUT
     * (the report's own key: "(kare kimliği, grade hash'i (LUT hariç), LUT kimliği)"), and the LUT
     * itself. A grade change re-renders; a seek re-renders; re-entering the sheet at the same
     * frame + grade + LUT serves the cached pixels.
     */
    data class TileKey(
        val sourceId: String,
        val frameIndex: Int,
        /** The grade's identity WITHOUT the LUT fields (see [gradeFingerprint]). */
        val gradeFingerprint: String,
        val lutId: String,
    ) {
        val cacheId: String get() = "$sourceId|$frameIndex|$gradeFingerprint|$lutId"
    }

    /**
     * The grade's fingerprint for the cache key: the fields the develop consumes, EXCLUDING the LUT
     * selection + strength + interp (the per-LUT axis) and the fields no small tile can show
     * (denoise's per-frame temporal state). A flat "field=value" join over GradeK's visible scalars
     * — pure and stable; two grades that develop identically share a tile.
     */
    fun gradeFingerprint(grade: com.ritim.ritimcraw.data.GradeK): String = buildString {
        append(grade.exposureEv).append(',')
            .append(grade.highlights).append(',')
            .append(grade.tempK).append(',')
            .append(grade.tint).append(',')
            .append(grade.saturation).append(',')
            .append(grade.blackPoint).append(',')
            .append(grade.whitePoint).append(',')
            .append(grade.shadows).append(',')
            .append(grade.midtones).append(',')
            .append(grade.contrast).append(',')
            .append(grade.tonemap).append(',')
            .append(grade.wheelShadowX).append(',').append(grade.wheelShadowY).append(',')
            .append(grade.wheelMidX).append(',').append(grade.wheelMidY).append(',')
            .append(grade.wheelHighX).append(',').append(grade.wheelHighY).append(',')
            .append(grade.splitShadowHue).append(',').append(grade.splitHighlightHue).append(',')
            .append(grade.splitBalance).append(',')
            .append(grade.rawLevelsWhite).append(',').append(grade.rawLevelsBlackR)
    }

    /**
     * THE FRAME the grid renders (the report's "geçerli kare" — the frame the user is looking at):
     * the editor's CURRENT transport position, CLAMPED to a stable grid anchor when none exists.
     * Pure: the screen passes its own position; this only pins the fallback (frame 0 when the
     * transport has nothing — the same frame the clip thumbnail develops).
     */
    fun frameFor(currentFrameIndex: Int): Int = currentFrameIndex.coerceAtLeast(0)

    /**
     * The grade one tile renders with: the editor's CURRENT grade with the CANDIDATE LUT swapped in
     * (lutId + the record's own interpretation + full strength) — exactly what tapping the row would
     * show, the honest preview. Everything else of the grade rides verbatim (the user judges the LUT
     * against THEIR grade, not a neutral one — the same "which LUT + which frame" decision Klipp's
     * look_preview makes).
     */
    fun tileGrade(
        grade: com.ritim.ritimcraw.data.GradeK,
        lut: com.ritim.ritimcraw.data.LutInfo,
    ): com.ritim.ritimcraw.data.GradeK = grade.copy(
        lutId = lut.id,
        lutStrength = 100f,
        lutInterp = LutInterpPresets.gradeInterpOf(lut),
    )

    /**
     * The None tile (F-05's honest empty cell): the grade with NO LUT — lutId and interp nulled,
     * the stage-24 bypass. A grade that already has no LUT renders the None tile from the editor's
     * own last published frame without a second develop (the served-frame fast path below).
     */
    fun noneTileGrade(grade: com.ritim.ritimcraw.data.GradeK): com.ritim.ritimcraw.data.GradeK =
        grade.copy(lutId = null, lutInterp = null)

    /**
     * True when the None tile can reuse the editor's LAST PUBLISHED frame instead of rendering its
     * own: the published frame's grade carried no LUT and it IS the current frame (the pump's
     * renderedFrameIndex). One develop saved on every sheet open.
     */
    fun noneTileServesFromPublished(
        gradeLutId: String?,
        publishedFrameIndex: Int,
        currentFrameIndex: Int,
    ): Boolean = gradeLutId == null && publishedFrameIndex == currentFrameIndex

    /**
     * The tiles to render, in row order: None first (the report's own convention — Klipp's LookPanel
     * puts the "None" preset tile first, Panels.kt's PresetTile("None", ...)), then one per library
     * cube in library order. The screen walks this and renders each through the session seam.
     */
    data class Tile(val lutId: String?, val name: String)

    fun tiles(luts: List<com.ritim.ritimcraw.data.LutInfo>): List<Tile> =
        listOf(Tile(null, "")) + luts.map { Tile(it.id, it.name) }

    /**
     * The grid's column count (the report's "liste seçince kaydırmamalı" — the grid replaces the
     * list, so no scroll-position debt): fixed 3 columns at the panel's compact width (84dp tiles +
     * 8dp gaps fit the 308dp panel exactly, the Klipp tile width), 4 in the landscape column's
     * wider pane. Pure so the layout test can pin both.
     */
    fun columns(landscape: Boolean): Int = if (landscape) 4 else 3
}
