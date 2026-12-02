package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.RotationState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.floor

/**
 * WP 3.3: the pure geometry of the project-canvas render — corner mapping,
 * FIT/FILL/CUSTOM, the 8 source orientations, crop, canvas aspect changes,
 * the double-orientation guard, and the default transform reproducing the
 * pre-3.3 export geometry (RotationState + RgbScale.aspectFill) exactly.
 */
class TransformMathTest {

    private val eps = 1e-9

    private fun frame(w: Int, h: Int, deg: Int = 0, applied: SourceOrientation = SourceOrientation.IDENTITY) =
        SourceFrame(w, h, applied = applied, metadata = SourceOrientation.fromDegrees(deg))

    private fun assertPoint(ex: Double, ey: Double, p: Pair<Double, Double>, msg: String = "") {
        assertEquals("$msg x", ex, p.first, 1e-7)
        assertEquals("$msg y", ey, p.second, 1e-7)
    }

    // ---- FIT / FILL on a plain frame ----

    @Test
    fun fill_16x9_canvas_4x3_source_covers_and_crops_the_sides_of_nothing() {
        // 4:3 source into 16:9: FILL scales by max(1920/400, 1080/300) = 4.8,
        // so the width fits exactly and the height overflows (cropped).
        val p = TransformMath.place(ClipTransform(mode = ClipTransform.Mode.FILL), frame(400, 300), 1920.0, 1080.0)
        assertPoint(0.0, 540.0 - 150 * 4.8, p.toCanvas(0.0, 0.0), "top-left")
        assertPoint(1920.0, 540.0 + 150 * 4.8, p.toCanvas(400.0, 300.0), "bottom-right")
        assertPoint(960.0, 540.0, p.toCanvas(200.0, 150.0), "center")
    }

    @Test
    fun fit_16x9_canvas_4x3_source_pillarboxes() {
        val p = TransformMath.place(ClipTransform(mode = ClipTransform.Mode.FIT), frame(400, 300), 1920.0, 1080.0)
        // min(4.8, 3.6) = 3.6: 1440 wide, centered -> 240 px bars left/right.
        assertPoint(240.0, 0.0, p.toCanvas(0.0, 0.0))
        assertPoint(1680.0, 1080.0, p.toCanvas(400.0, 300.0))
    }

    @Test
    fun fit_portrait_source_in_landscape_canvas_and_back() {
        val tall = TransformMath.place(ClipTransform(mode = ClipTransform.Mode.FIT), frame(1080, 1920), 1920.0, 1080.0)
        // height-bound: scale 1080/1920 -> 607.5 wide, centered.
        assertPoint(960.0 - 303.75, 0.0, tall.toCanvas(0.0, 0.0))
        assertPoint(960.0 + 303.75, 1080.0, tall.toCanvas(1080.0, 1920.0))
    }

    @Test
    fun fit_and_fill_recompute_when_the_canvas_aspect_changes() {
        val t = ClipTransform(mode = ClipTransform.Mode.FIT)
        val wide = TransformMath.place(t, frame(1920, 1080), 1920.0, 1080.0)
        assertPoint(0.0, 0.0, wide.toCanvas(0.0, 0.0))
        // The same transform on a 9:16 canvas: re-fit by width, letterboxed.
        val tall = TransformMath.place(t, frame(1920, 1080), 1080.0, 1920.0)
        val s = 1080.0 / 1920.0
        assertPoint(0.0, 960.0 - 540 * s, tall.toCanvas(0.0, 0.0))
        assertPoint(1080.0, 960.0 + 540 * s, tall.toCanvas(1920.0, 1080.0))
        // FILL on the 9:16 canvas: re-cover by height.
        val fill = TransformMath.place(ClipTransform(), frame(1920, 1080), 1080.0, 1920.0)
        assertPoint(540.0 - 960 * (1920.0 / 1080.0), 0.0, fill.toCanvas(0.0, 0.0))
    }

    @Test
    fun placement_is_resolution_independent() {
        // The same transform frames the same picture at any canvas size.
        val t = ClipTransform(
            mode = ClipTransform.Mode.CUSTOM, anchor = NormPoint(0.3, 0.6),
            position = NormPoint(0.1, -0.2), scale = 1.7, rotationDeg = 23.0, flipX = true,
            crop = NormRect(0.1, 0.05, 0.7, 0.8),
        )
        val big = TransformMath.place(t, frame(640, 480), 1920.0, 1080.0)
        val small = TransformMath.place(t, frame(640, 480), 640.0, 360.0)
        for ((x, y) in listOf(0.0 to 0.0, 640.0 to 0.0, 320.0 to 240.0, 100.0 to 400.0)) {
            val a = big.toCanvas(x, y)
            val b = small.toCanvas(x, y)
            assertEquals(a.first / 1920.0, b.first / 640.0, eps)
            assertEquals(a.second / 1080.0, b.second / 360.0, eps)
        }
    }

    // ---- the default transform == the pre-3.3 export geometry ----

    @Test
    fun default_transform_maps_every_pixel_like_rgbscale_aspect_fill() {
        // RgbScale.aspectFill samples output pixel (x, y) at upright
        // (cropX + (x + .5) * scaledW / outW - .5, ...). The default
        // placement's canvasToSource must give the same sample points.
        for ((inW, inH, outW, outH) in listOf(
            listOf(400, 300, 192, 108), listOf(300, 400, 192, 108),
            listOf(1920, 1080, 1280, 720), listOf(17, 9, 8, 8), listOf(6, 4, 4, 4),
        )) {
            val p = TransformMath.place(ClipTransform.DEFAULT, frame(inW, inH), outW.toDouble(), outH.toDouble())
            assertTrue(p.legacyFill)
            val scale = maxOf(outW.toDouble() / inW, outH.toDouble() / inH)
            val scaledW = outW / scale
            val scaledH = outH / scale
            val cropX = (inW - scaledW) / 2.0
            val cropY = (inH - scaledH) / 2.0
            for (y in 0 until outH) for (x in 0 until outW) {
                val legacyX = cropX + (x + 0.5) * scaledW / outW - 0.5
                val legacyY = cropY + (y + 0.5) * scaledH / outH - 0.5
                val s = p.toSource(x + 0.5, y + 0.5)
                assertEquals(legacyX, s.first - 0.5, 1e-9)
                assertEquals(legacyY, s.second - 0.5, 1e-9)
            }
        }
    }

    @Test
    fun default_transform_with_a_rotated_container_matches_rotate_then_fill() {
        // Export path: the buffer is CODED (nothing applied); metadata 90.
        // Default placement == RotationState.rotateRgb888(90) then aspectFill.
        for (deg in listOf(0, 90, 180, 270)) {
            val p = TransformMath.place(ClipTransform.DEFAULT, frame(6, 4, deg), 4.0, 4.0)
            assertTrue(p.legacyFill)
            val up = RotationState.rotatedDims(6, 4, deg)
            val scale = maxOf(4.0 / up.width, 4.0 / up.height)
            val sw = 4 / scale
            val sh = 4 / scale
            // Nearest upright pixel of output pixel centers, via rotateRgb888's
            // own index permutation on an id image.
            val ids = ByteArray(6 * 4 * 3) { i -> (i / 3).toByte() }
            val rotated = RotationState.rotateRgb888(ids, 6, 4, deg)
            for (y in 0 until 4) for (x in 0 until 4) {
                val ux = (up.width - sw) / 2 + (x + 0.5) * sw / 4
                val uy = (up.height - sh) / 2 + (y + 0.5) * sh / 4
                val expectId = rotated.rgb[(floor(uy).toInt() * up.width + floor(ux).toInt()) * 3]
                val s = p.toSource(x + 0.5, y + 0.5)
                val bufId = (floor(s.second).toInt() * 6 + floor(s.first).toInt()).toByte()
                assertEquals("deg=$deg ($x,$y)", expectId, bufId)
            }
        }
    }

    // ---- orientation: the 8 D4 combinations + the double guard ----

    /** The upright image of [buf] (w x h ids) under [o], by definition: mirror x, then k CW turns. */
    private fun referenceUpright(w: Int, h: Int, o: SourceOrientation): Triple<Int, Int, IntArray> {
        var cw = w
        var ch = h
        var img = IntArray(w * h) { it }
        if (o.mirror) img = IntArray(w * h) { i -> img[(i / cw) * cw + (cw - 1 - i % cw)] }
        repeat(o.quarterTurns) {
            val out = IntArray(cw * ch)
            for (y in 0 until ch) for (x in 0 until cw) out[x * ch + (ch - 1 - y)] = img[y * cw + x]
            img = out
            val t = cw; cw = ch; ch = t
        }
        return Triple(cw, ch, img)
    }

    @Test
    fun all_eight_orientations_land_each_pixel_once_and_right() {
        val w = 5
        val h = 3
        for (o in SourceOrientation.ALL) {
            val (uw, uh, ref) = referenceUpright(w, h, o)
            // Canvas == upright size, FILL -> scale 1: a pure permutation.
            val p = TransformMath.place(
                ClipTransform(sourceOrientation = o),
                frame(w, h),
                uw.toDouble(), uh.toDouble(),
            )
            for (y in 0 until uh) for (x in 0 until uw) {
                val s = p.toSource(x + 0.5, y + 0.5)
                val id = floor(s.second).toInt() * w + floor(s.first).toInt()
                assertEquals("$o at ($x,$y)", ref[y * uw + x], id)
                // Pixel centers map to pixel centers exactly.
                assertEquals(0.5, s.first - floor(s.first), 1e-9)
            }
            // Corners of the buffer land on the canvas corners.
            val corners = listOf(0.0 to 0.0, w.toDouble() to 0.0, 0.0 to h.toDouble(), w.toDouble() to h.toDouble())
                .map { p.toCanvas(it.first, it.second) }
            for (c in corners) {
                assertTrue(abs(c.first) < eps || abs(c.first - uw) < eps)
                assertTrue(abs(c.second) < eps || abs(c.second - uh) < eps)
            }
        }
    }

    @Test
    fun rotation_tag_90_matches_rotation_state_for_all_quarter_turns() {
        val w = 4
        val h = 3
        val ids = ByteArray(w * h * 3) { i -> (i / 3).toByte() }
        for (deg in listOf(0, 90, 180, 270)) {
            val rotated = RotationState.rotateRgb888(ids, w, h, deg)
            val p = TransformMath.place(
                ClipTransform.DEFAULT, frame(w, h, deg),
                rotated.width.toDouble(), rotated.height.toDouble(),
            )
            for (y in 0 until rotated.height) for (x in 0 until rotated.width) {
                val s = p.toSource(x + 0.5, y + 0.5)
                val id = floor(s.second).toInt() * w + floor(s.first).toInt()
                assertEquals("deg=$deg", rotated.rgb[(y * rotated.width + x) * 3].toInt(), id)
            }
        }
    }

    @Test
    fun double_orientation_guard_applies_the_metadata_once() {
        // The same 90-tagged source decoded two ways: the export's coded
        // buffer (6x4, nothing applied) and the preview's upright buffer
        // (4x6, the decoder applied the 90). Both must show the SAME
        // picture: the upright pixel (ux, uy) from either buffer.
        val meta = SourceOrientation.fromDegrees(90)
        val coded = TransformMath.place(ClipTransform.DEFAULT, SourceFrame(6, 4, SourceOrientation.IDENTITY, meta), 4.0, 6.0)
        val upright = TransformMath.place(ClipTransform.DEFAULT, SourceFrame(4, 6, meta, meta), 4.0, 6.0)
        assertEquals(meta, coded.remaining)
        assertEquals(SourceOrientation.IDENTITY, upright.remaining)
        // The preview's buffer is drawn untouched (identity remaining) and
        // fills the 4x6 canvas 1:1 — NOT turned a second time.
        assertPoint(0.0, 0.0, upright.toCanvas(0.0, 0.0))
        assertPoint(4.0, 6.0, upright.toCanvas(4.0, 6.0))
        // Only the coded path is the byte-exact legacy seam.
        assertTrue(coded.legacyFill)
        assertFalse(upright.legacyFill)
    }

    @Test
    fun override_replaces_the_metadata_never_adds_to_it() {
        val meta = SourceOrientation.fromDegrees(90)
        val override = SourceOrientation(2, false)
        val coded = TransformMath.place(
            ClipTransform(sourceOrientation = override),
            SourceFrame(6, 4, SourceOrientation.IDENTITY, meta), 6.0, 4.0,
        )
        assertEquals(override, coded.effective)
        assertEquals(override, coded.remaining) // 180, not 90 + 180
        assertFalse(coded.legacyFill)
        // On a preview buffer already turned by the metadata 90: the remaining
        // turn is the difference (90 more), landing on the same 180 picture.
        val preview = TransformMath.place(
            ClipTransform(sourceOrientation = override),
            SourceFrame(4, 6, meta, meta), 6.0, 4.0,
        )
        assertEquals(SourceOrientation(1, false), preview.remaining)
        // Same upright picture: coded pixel (0,0) and its preview twin land
        // on the same canvas corner.
        val c1 = coded.toCanvas(0.5, 0.5)
        // The preview buffer holds coded(0,0) at upright-90 position (3, 0).
        val c2 = preview.toCanvas(3.5, 0.5)
        assertPoint(c1.first, c1.second, c2)
        // An override equal to the metadata is still the legacy look.
        assertTrue(
            TransformMath.place(
                ClipTransform(sourceOrientation = meta),
                SourceFrame(6, 4, SourceOrientation.IDENTITY, meta), 4.0, 6.0,
            ).legacyFill,
        )
    }

    // ---- crop ----

    @Test
    fun crop_selects_an_upright_region_and_clips_in_buffer_space() {
        // Crop the right half of an upright 90-turned 6x4 buffer (upright 4x6).
        val t = ClipTransform(mode = ClipTransform.Mode.FIT, crop = NormRect(0.5, 0.0, 0.5, 1.0))
        val p = TransformMath.place(t, frame(6, 4, 90), 2.0, 6.0)
        // The cropped content (2x6 upright) fits the 2x6 canvas exactly.
        // Upright right half == buffer rows 0..1 (90 CW: upright x = H-1-y).
        assertEquals(PixelRect(0.0, 0.0, 6.0, 2.0), p.sourceClip)
        // Canvas corners sample inside the clip.
        val s = p.toSource(0.5, 0.5)
        assertTrue(s.second in 0.0..2.0)
        assertFalse(p.legacyFill)
    }

    @Test
    fun crop_is_normalized_so_fill_covers_with_the_cropped_aspect() {
        val t = ClipTransform(crop = NormRect(0.25, 0.25, 0.5, 0.5))
        val p = TransformMath.place(t, frame(400, 400), 100.0, 100.0)
        // 200x200 content -> scale 0.5; content center (200,200) at canvas center.
        assertPoint(50.0, 50.0, p.toCanvas(200.0, 200.0))
        assertPoint(0.0, 0.0, p.toCanvas(100.0, 100.0))
        assertEquals(PixelRect(100.0, 100.0, 300.0, 300.0), p.sourceClip)
    }

    // ---- CUSTOM: anchor, position, scale; the aspect-change rule ----

    @Test
    fun custom_anchor_lands_at_its_normalized_canvas_position() {
        val t = ClipTransform(
            mode = ClipTransform.Mode.CUSTOM,
            anchor = NormPoint(0.25, 0.75), position = NormPoint(0.2, -0.1), scale = 2.0,
        )
        val p = TransformMath.place(t, frame(400, 200), 1000.0, 500.0)
        // The anchor (100, 150) lands at (0.7 * 1000, 0.4 * 500).
        assertPoint(700.0, 200.0, p.toCanvas(100.0, 150.0))
        // scale 2 x fit (min(1000/400, 500/200) = 2.5) = 5.
        val a = p.toCanvas(100.0, 150.0)
        val b = p.toCanvas(101.0, 150.0)
        assertEquals(5.0, b.first - a.first, eps)
    }

    @Test
    fun custom_keeps_relative_framing_when_the_canvas_aspect_changes() {
        val t = ClipTransform(
            mode = ClipTransform.Mode.CUSTOM,
            anchor = NormPoint(0.6, 0.4), position = NormPoint(-0.1, 0.05), scale = 1.5, rotationDeg = 10.0,
        )
        for ((cw, ch) in listOf(1920.0 to 1080.0, 1080.0 to 1920.0, 1000.0 to 1000.0)) {
            val p = TransformMath.place(t, frame(800, 600), cw, ch)
            // The anchor stays at the same RELATIVE canvas point.
            val a = p.toCanvas(0.6 * 800, 0.4 * 600)
            assertEquals(0.4, a.first / cw, eps)
            assertEquals(0.55, a.second / ch, eps)
            // The content keeps 1.5x its FIT size on every canvas.
            val fit = TransformMath.fitScale(800.0, 600.0, 0.0, cw, ch)
            assertEquals(1.5 * fit, kotlin.math.abs(p.sourceToCanvas.determinant).let { Math.sqrt(it) }, 1e-9)
        }
    }

    @Test
    fun fit_and_fill_ignore_custom_parameters() {
        val noisy = ClipTransform(anchor = NormPoint(0.1, 0.9), position = NormPoint(0.3, 0.3), scale = 4.0)
        val clean = ClipTransform()
        val a = TransformMath.place(noisy, frame(300, 200), 160.0, 90.0)
        val b = TransformMath.place(clean, frame(300, 200), 160.0, 90.0)
        assertEquals(b.sourceToCanvas, a.sourceToCanvas)
        assertTrue(a.legacyFill)
    }

    @Test
    fun to_custom_keeps_the_exact_placement() {
        for (mode in listOf(ClipTransform.Mode.FIT, ClipTransform.Mode.FILL)) {
            for (rot in listOf(0.0, 30.0, 90.0, -135.0)) {
                val t = ClipTransform(mode = mode, rotationDeg = rot, flipY = true, crop = NormRect(0.1, 0.0, 0.8, 0.9))
                val f = frame(640, 360, 90)
                val custom = TransformMath.toCustom(t, f, 1080.0, 1920.0)
                assertEquals(ClipTransform.Mode.CUSTOM, custom.mode)
                val a = TransformMath.place(t, f, 1080.0, 1920.0).sourceToCanvas
                val b = TransformMath.place(custom, f, 1080.0, 1920.0).sourceToCanvas
                for ((x, y) in listOf(0.0 to 0.0, 640.0 to 360.0, 100.0 to 300.0)) {
                    assertEquals(a.mapX(x, y), b.mapX(x, y), 1e-6)
                    assertEquals(a.mapY(x, y), b.mapY(x, y), 1e-6)
                }
            }
        }
    }

    // ---- rotation + flip ----

    @Test
    fun fit_with_free_rotation_keeps_every_corner_inside_the_canvas() {
        for (rot in listOf(15.0, 45.0, 90.0, 133.0, -60.0)) {
            val p = TransformMath.place(ClipTransform(mode = ClipTransform.Mode.FIT, rotationDeg = rot), frame(400, 300), 1920.0, 1080.0)
            var touches = false
            for ((x, y) in listOf(0.0 to 0.0, 400.0 to 0.0, 0.0 to 300.0, 400.0 to 300.0)) {
                val c = p.toCanvas(x, y)
                assertTrue("rot=$rot $c", c.first >= -1e-6 && c.first <= 1920 + 1e-6)
                assertTrue("rot=$rot $c", c.second >= -1e-6 && c.second <= 1080 + 1e-6)
                if (abs(c.first) < 1e-6 || abs(c.first - 1920) < 1e-6 || abs(c.second) < 1e-6 || abs(c.second - 1080) < 1e-6) {
                    touches = true
                }
            }
            assertTrue("rot=$rot touches the canvas", touches)
        }
    }

    @Test
    fun fill_with_free_rotation_covers_every_canvas_corner() {
        for (rot in listOf(15.0, 45.0, 90.0, 133.0, -60.0)) {
            val p = TransformMath.place(ClipTransform(rotationDeg = rot), frame(400, 300), 1920.0, 1080.0)
            for ((x, y) in listOf(0.0 to 0.0, 1920.0 to 0.0, 0.0 to 1080.0, 1920.0 to 1080.0)) {
                val s = p.toSource(x, y)
                assertTrue("rot=$rot $s", s.first >= -1e-6 && s.first <= 400 + 1e-6)
                assertTrue("rot=$rot $s", s.second >= -1e-6 && s.second <= 300 + 1e-6)
            }
        }
    }

    @Test
    fun rotation_is_clockwise_on_screen_and_flips_mirror_about_the_anchor() {
        // 90 CW: the content's top-left goes to the top-right.
        val rot = TransformMath.place(ClipTransform(mode = ClipTransform.Mode.FIT, rotationDeg = 90.0), frame(200, 100), 100.0, 200.0)
        assertPoint(100.0, 0.0, rot.toCanvas(0.0, 0.0))
        val fx = TransformMath.place(ClipTransform(flipX = true), frame(200, 100), 200.0, 100.0)
        assertPoint(200.0, 0.0, fx.toCanvas(0.0, 0.0))
        val fy = TransformMath.place(ClipTransform(flipY = true), frame(200, 100), 200.0, 100.0)
        assertPoint(0.0, 100.0, fy.toCanvas(0.0, 0.0))
        // flipX + flipY == a half turn.
        val both = TransformMath.place(ClipTransform(flipX = true, flipY = true), frame(200, 100), 200.0, 100.0)
        val half = TransformMath.place(ClipTransform(rotationDeg = 180.0), frame(200, 100), 200.0, 100.0)
        assertPoint(half.toCanvas(30.0, 20.0).first, half.toCanvas(30.0, 20.0).second, both.toCanvas(30.0, 20.0))
    }

    // ---- matrix plumbing ----

    @Test
    fun canvas_to_source_inverts_source_to_canvas() {
        val t = ClipTransform(mode = ClipTransform.Mode.CUSTOM, scale = 0.7, rotationDeg = 37.0, flipX = true, anchor = NormPoint(0.2, 0.3))
        val p = TransformMath.place(t, frame(300, 500, 270), 640.0, 480.0)
        for ((x, y) in listOf(0.0 to 0.0, 12.5 to 400.0, 300.0 to 500.0)) {
            val c = p.toCanvas(x, y)
            assertPoint(x, y, p.toSource(c.first, c.second))
        }
        val values = FloatArray(9)
        p.canvasToSource.toRowMajor3x3(values)
        assertEquals(p.canvasToSource.a.toFloat(), values[0])
        assertEquals(p.canvasToSource.c.toFloat(), values[2])
        assertEquals(p.canvasToSource.f.toFloat(), values[5])
        assertEquals(1f, values[8])
    }

    @Test
    fun corrupt_parameters_never_produce_a_singular_placement() {
        val t = ClipTransform(
            mode = ClipTransform.Mode.CUSTOM, scale = 0.0, rotationDeg = Double.NaN,
            crop = NormRect(0.9, 0.9, 0.0, -1.0), anchor = NormPoint(Double.NaN, 0.0),
            position = NormPoint(Double.POSITIVE_INFINITY, 0.0),
        )
        val p = TransformMath.place(t, frame(100, 100), 50.0, 50.0)
        assertTrue(p.sourceToCanvas.determinant != 0.0)
        assertTrue(p.sourceClip.width > 0 && p.sourceClip.height > 0)
    }

    @Test
    fun canvas_size_matches_the_export_plan_even_snap() {
        assertEquals(CanvasSize(1920, 1080), CanvasSize.of(TimelineOutput(width = 1921, height = 1081)))
        assertEquals(null, CanvasSize.of(TimelineOutput(width = 1, height = 1080)))
    }
}
