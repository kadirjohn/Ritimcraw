package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.timeline.ClipTransform
import com.ritim.ritimcraw.data.timeline.ClipTransformWire
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.NormPoint
import com.ritim.ritimcraw.data.timeline.SourceFrame
import com.ritim.ritimcraw.data.timeline.SourceOrientation
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineEdit
import com.ritim.ritimcraw.data.timeline.TimelineHistory
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TransformMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 3.4: Frame mode's critical rules (owner rule: few tests). */
class FrameModeMathTest {

    private val frame = SourceFrame(4000, 3000, SourceOrientation.IDENTITY, SourceOrientation.IDENTITY)

    @Test
    fun pinch_and_twist_keep_the_content_point_under_the_centroid_and_pan_moves_it() {
        val w = 1920.0
        val h = 1080.0
        val t = ClipTransform(mode = ClipTransform.Mode.CUSTOM, scale = 1.3, rotationDeg = 10.0, position = NormPoint(0.05, -0.02))
        val cx = 700.0
        val cy = 400.0
        val (sx, sy) = TransformMath.place(t, frame, w, h).toSource(cx, cy)

        val next = FrameModeMath.applyGesture(t, w, h, panX = 30.0, panY = -10.0, zoom = 1.5, rotDeg = 20.0, cx = cx, cy = cy)

        assertEquals(1.95, next.scale, 1e-12)
        assertEquals(30.0, next.rotationDeg, 1e-12)
        val (ax, ay) = TransformMath.place(next, frame, w, h).toCanvas(sx, sy)
        assertEquals(cx + 30.0, ax, 1e-6)
        assertEquals(cy - 10.0, ay, 1e-6)
        // The first gesture event starts from toCustom: FIT/FILL -> CUSTOM does not jump.
        val fill = TransformMath.place(ClipTransform.DEFAULT, frame, w, h).toCanvas(0.0, 0.0)
        val custom = TransformMath.place(TransformMath.toCustom(ClipTransform.DEFAULT, frame, w, h), frame, w, h).toCanvas(0.0, 0.0)
        assertEquals(fill.first, custom.first, 1e-6)
        assertEquals(fill.second, custom.second, 1e-6)
    }

    @Test
    fun snaps_angle_center_and_edges_within_threshold_and_tick_once_on_engage() {
        val w = 1920.0
        val h = 1080.0
        val f = SourceFrame(1920, 1080, SourceOrientation.IDENTITY, SourceOrientation.IDENTITY)
        // Near 90 degrees and near center -> exact quarter turn and center.
        val a = FrameModeMath.snap(
            ClipTransform(mode = ClipTransform.Mode.CUSTOM, rotationDeg = 88.7, position = NormPoint(0.008, -0.005)),
            f, w, h,
        )
        assertEquals(90.0, a.transform.rotationDeg, 0.0)
        assertEquals(0.0, a.transform.position.x, 1e-9)
        assertEquals(0.0, a.transform.position.y, 1e-9)
        assertTrue(a.guides.containsAll(setOf(FrameModeMath.Guide.ANGLE, FrameModeMath.Guide.CENTER_X, FrameModeMath.Guide.CENTER_Y)))
        // Half-size content whose left edge sits at 1% -> the edge snaps to the canvas edge.
        val b = FrameModeMath.snap(
            ClipTransform(mode = ClipTransform.Mode.CUSTOM, scale = 0.5, position = NormPoint(-0.24, 0.0)),
            f, w, h,
        )
        assertEquals(-0.25, b.transform.position.x, 1e-9)
        assertTrue(FrameModeMath.Guide.EDGE_LEFT in b.guides)
        assertTrue(FrameModeMath.leavesCanvasUncovered(TransformMath.place(b.transform, f, w, h)))
        assertFalse(FrameModeMath.leavesCanvasUncovered(TransformMath.place(ClipTransform.DEFAULT, f, w, h)))
        // Far from every snap -> untouched.
        val raw = ClipTransform(mode = ClipTransform.Mode.CUSTOM, rotationDeg = 45.0, position = NormPoint(0.1, 0.2))
        assertEquals(raw, FrameModeMath.snap(raw, f, w, h).transform)
        // Haptics: a tick when a guide engages, not while it holds.
        assertTrue(FrameModeMath.shouldTick(emptySet(), setOf(FrameModeMath.Guide.CENTER_X)))
        assertFalse(FrameModeMath.shouldTick(setOf(FrameModeMath.Guide.CENTER_X), setOf(FrameModeMath.Guide.CENTER_X)))
    }

    @Test
    fun set_clip_transform_is_one_undo_step_and_original_clears_the_field() {
        val clip = TimelineClip(
            id = "c1", trackId = "t0", sourceId = "s1",
            sourceRange = FrameRange(0.0, 30.0), timelineRange = FrameRange(0.0, 30.0),
        )
        val history = TimelineHistory(TimelineProject(clips = listOf(clip)))
        val turned = FrameModeMath.flipHorizontal(FrameModeMath.rotate90(ClipTransform.DEFAULT))
        history.apply(TimelineEdit.SetClipTransform("c1", ClipTransformWire.encode(turned, null)))
        assertEquals(turned, ClipTransformWire.decode(history.project.clip("c1")!!.transform))

        history.apply(TimelineEdit.SetClipTransform("c1", ClipTransformWire.encode(FrameModeMath.original(), history.project.clip("c1")!!.transform)))
        assertNull(history.project.clip("c1")!!.transform)

        history.undo()
        assertEquals(turned, ClipTransformWire.decode(history.project.clip("c1")!!.transform))
        history.undo()
        assertNull(history.project.clip("c1")!!.transform)
        assertFalse(history.canUndo)
    }
}
