package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineEdit
import com.ritim.ritimcraw.data.timeline.TimelineHistory
import com.ritim.ritimcraw.data.timeline.TimelineOps
import com.ritim.ritimcraw.data.timeline.TimelineOps.TrimEdge
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineTrack
import com.ritim.ritimcraw.data.timeline.TrackKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The timeline UI's pure gesture/geometry rules (TimelineGeometry):
 * frame↔px round-trips, drag-delta rounding, snap-drag rounding,
 * trim-drag clamping against the model's shrink-only guard (including
 * the extend freeze), operation-row enable rules, the append position,
 * and the ruler tick plan. JVM-headless — the composables that call
 * these are owner-verified visually.
 */
class TimelineGeometryTest {

    private val pxPerFrame = 4f

    private fun clip(
        id: String = "c1",
        start: Double = 0.0,
        end: Double = 90.0,
        trackId: String = "v",
        timelineStart: Double = start,
    ) = TimelineClip(
        id = id,
        trackId = trackId,
        sourceId = "src-1",
        sourceRange = FrameRange(start, end),
        timelineRange = FrameRange(timelineStart, timelineStart + (end - start)),
    )

    private fun project(vararg clips: TimelineClip): TimelineProject =
        TimelineProject(
            tracks = listOf(
                TimelineTrack("v", TrackKind.VIDEO, 0),
                TimelineTrack("a", TrackKind.AUDIO, 1),
            ),
            clips = clips.toList(),
        )

    // ---- frame ↔ px mapping ----

    @Test
    fun frame_to_px_is_linear() {
        assertEquals(0f, TimelineGeometry.frameToPx(0.0, pxPerFrame), 0f)
        assertEquals(40f, TimelineGeometry.frameToPx(10.0, pxPerFrame), 0f)
        assertEquals(360f, TimelineGeometry.frameToPx(90.0, pxPerFrame), 0f)
    }

    @Test
    fun px_to_frame_rounds_to_nearest_frame_line() {
        assertEquals(10.0, TimelineGeometry.pxToFrame(40f, pxPerFrame), 0.0)
        // 42px sits between frames 10 and 11 — 42/4 = 10.5 rounds to 11.
        assertEquals(11.0, TimelineGeometry.pxToFrame(42f, pxPerFrame), 0.0)
        // 37px = 9.25 frames — rounds to 9.
        assertEquals(9.0, TimelineGeometry.pxToFrame(37f, pxPerFrame), 0.0)
    }

    @Test
    fun frame_px_round_trip_returns_the_same_frame() {
        // The load-bearing round-trip: a whole frame maps to a px that
        // maps back to the SAME frame — a drag that ends where it
        // started produces a no-op edit, and the model compares
        // positions exactly.
        for (f in listOf(0.0, 1.0, 7.0, 90.0, 1234.0)) {
            val px = TimelineGeometry.frameToPx(f, pxPerFrame)
            assertEquals(f, TimelineGeometry.pxToFrame(px, pxPerFrame), 0.0)
        }
    }

    @Test
    fun drag_delta_rounds_to_whole_frames() {
        // 10px = 2.5 frames — roundToInt's tie rule is toward
        // +infinity (the LATER frame, the documented rule), so 2.5 -> 3
        // and -2.5 -> -2: one rule, applied to deltas.
        assertEquals(3.0, TimelineGeometry.dragDeltaFrames(10f, pxPerFrame), 0.0)
        assertEquals(-2.0, TimelineGeometry.dragDeltaFrames(-10f, pxPerFrame), 0.0)
        // A zero-px drag is a 0-frame delta — the no-op gesture.
        assertEquals(0.0, TimelineGeometry.dragDeltaFrames(0f, pxPerFrame), 0.0)
        // 6px = 1.5 -> 2 (tie, later); 5px = 1.25 -> 1.
        assertEquals(2.0, TimelineGeometry.dragDeltaFrames(6f, pxPerFrame), 0.0)
        assertEquals(1.0, TimelineGeometry.dragDeltaFrames(5f, pxPerFrame), 0.0)
    }

    // ---- move drag (TL-03 + TL-07 snap) ----

    @Test
    fun move_drag_snaps_to_nearby_clip_edge() {
        // Clip edge at 90; dragging to ~89 snaps to 90 within the
        // 2-frame threshold.
        val c = clip(start = 0.0, end = 90.0)
        val p = project(c)
        val candidates = TimelineOps.snapCandidates(p)
        val start = TimelineGeometry.moveDragStart(c, 89.0 - c.timelineRange.start, candidates, 2.0)
        assertEquals(90.0, start, 0.0)
    }

    @Test
    fun move_drag_outside_threshold_keeps_the_rounded_position() {
        val c = clip(start = 0.0, end = 90.0)
        val p = project(c)
        val candidates = TimelineOps.snapCandidates(p)
        val start = TimelineGeometry.moveDragStart(c, 200.0 - c.timelineRange.start, candidates, 2.0)
        assertEquals(200.0, start, 0.0)
    }

    @Test
    fun move_drag_clamps_to_frame_zero() {
        // A drag far left of the axis start: the move clamps at 0
        // (snapping can pull NEGATIVE otherwise).
        val c = clip(start = 0.0, end = 90.0)
        val p = project(c)
        val candidates = TimelineOps.snapCandidates(p)
        val start = TimelineGeometry.moveDragStart(c, -30.0, candidates, 2.0)
        assertEquals(0.0, start, 0.0)
    }

    @Test
    fun move_drag_of_a_moved_clip_stays_timeline_relative() {
        // TWO GRIDS, ONE DELTA: a clip moved so its timeline start (50)
        // no longer equals its source start (0). The drag delta applies
        // to the TIMELINE start; the source range is untouched.
        val c = clip(start = 0.0, end = 90.0, timelineStart = 50.0)
        val p = project(c)
        val candidates = TimelineOps.snapCandidates(p)
        val start = TimelineGeometry.moveDragStart(c, 10.0, candidates, 2.0)
        assertEquals(60.0, start, 0.0)
        // The candidates include the clip's OWN edges (50, 140) — a
        // 11-frame drag lands at 61, outside the threshold of both.
        val far = TimelineGeometry.moveDragStart(c, 11.0, candidates, 2.0)
        assertEquals(61.0, far, 0.0)
    }

    // ---- trim drag (TL-04, shrink-only + extend freeze) ----

    @Test
    fun trim_drag_into_the_clip_returns_the_moved_position() {
        val c = clip(start = 0.0, end = 90.0)
        // Dragging the START 25 frames right: new source start 25.
        assertEquals(25.0, TimelineGeometry.trimDragPosition(c, TrimEdge.START, 25.0)!!, 0.0)
        // Dragging the END 15 frames left: new source end 75.
        assertEquals(75.0, TimelineGeometry.trimDragPosition(c, TrimEdge.END, -15.0)!!, 0.0)
    }

    @Test
    fun trim_drag_over_shrink_clamps_to_the_minimum_clip() {
        val c = clip(start = 0.0, end = 90.0)
        // Dragging the START 200 frames right (way past the end 90):
        // clamped to end-1 = 89 — the max legal shrink (1-frame clip),
        // never a snap-back to the far edge.
        assertEquals(89.0, TimelineGeometry.trimDragPosition(c, TrimEdge.START, 200.0)!!, 0.0)
        // Dragging the END 200 frames left: clamped to start+1 = 1.
        assertEquals(1.0, TimelineGeometry.trimDragPosition(c, TrimEdge.END, -200.0)!!, 0.0)
    }

    @Test
    fun trim_drag_out_of_the_clip_freezes_at_the_current_position() {
        // The EXTEND freeze: the model refuses extending trims, so the
        // honest preview is no movement — the function returns the
        // edge's CURRENT position (which the model also refuses), and
        // the commit is the history's recorded no-op.
        val c = clip(start = 10.0, end = 100.0)
        assertEquals(10.0, TimelineGeometry.trimDragPosition(c, TrimEdge.START, -5.0)!!, 0.0)
        assertEquals(100.0, TimelineGeometry.trimDragPosition(c, TrimEdge.END, 5.0)!!, 0.0)
        // A zero delta is also "not strictly inside" — same freeze.
        assertEquals(10.0, TimelineGeometry.trimDragPosition(c, TrimEdge.START, 0.0)!!, 0.0)
    }

    @Test
    fun trim_drag_on_a_sub_two_frame_clip_is_null() {
        // A 2-frame clip still has its one legal line per edge; a
        // 1-frame clip has none — the drag returns null and the UI
        // applies nothing.
        val one = clip(start = 10.0, end = 11.0)
        assertNull(TimelineGeometry.trimDragPosition(one, TrimEdge.START, 5.0))
        assertNull(TimelineGeometry.trimDragPosition(one, TrimEdge.END, -5.0))
        val two = clip(start = 10.0, end = 12.0)
        assertEquals(11.0, TimelineGeometry.trimDragPosition(two, TrimEdge.START, 5.0)!!, 0.0)
    }

    @Test
    fun trim_drag_positions_are_always_accepted_by_the_model() {
        // The contract between this file and the model: every non-null
        // SHRINK position is one TimelineOps.trim ACCEPTS; every freeze
        // position is one trim REFUSES (the no-op commit) — the UI
        // never offers a position the model would silently reinterpret.
        val c = clip(start = 10.0, end = 100.0)
        val p = project(c)
        for (delta in listOf(-100.0, -5.0, 0.0, 5.0, 41.0, 200.0)) {
            val start = TimelineGeometry.trimDragPosition(c, TrimEdge.START, delta)!!
            val startAccepted = TimelineOps.trim(p, c.id, TrimEdge.START, start) != null
            // START moves right = shrink = accepted; the freeze (start
            // == range.start) is refused.
            assertEquals(delta > 0.0, startAccepted)
            val end = TimelineGeometry.trimDragPosition(c, TrimEdge.END, delta)!!
            val endAccepted = TimelineOps.trim(p, c.id, TrimEdge.END, end) != null
            // END moves left = shrink = accepted; the freeze refused.
            assertEquals(delta < 0.0, endAccepted)
        }
    }

    @Test
    fun a_refused_trim_is_a_no_op_in_the_history() {
        // The honest-refusal rule end to end: a trim the model refuses
        // (position ON the edge — not strictly inside) applies as the
        // SAME project, so TimelineHistory records nothing and the
        // redo stack survives.
        val c = clip(start = 10.0, end = 100.0)
        val p = project(c)
        val history = TimelineHistory(p)
        val applied = history.apply(TimelineEdit.TrimClip(c.id, TrimEdge.START, 10.0))
        assertTrue(applied === history.project)
        assertFalse(history.canUndo)
        assertFalse(history.canRedo)
    }

    // ---- TL-M2: which snap point a drag position landed on ----

    @Test
    fun snap_applied_to_returns_the_point_it_landed_on() {
        // The haptic tick's data source (TL-M2): the SAME snap rule the
        // drag preview uses (TimelineOps.snap), exposed as "WHICH point
        // did this raw position stick to" — 89 is within 2 of 90, so it
        // stuck to 90.
        assertEquals(90.0, TimelineGeometry.snapAppliedTo(89.0, listOf(0.0, 90.0), 2.0)!!, 0.0)
        // The exact hit: the raw position IS the point.
        assertEquals(90.0, TimelineGeometry.snapAppliedTo(90.0, listOf(0.0, 90.0), 2.0)!!, 0.0)
    }

    @Test
    fun snap_applied_to_returns_null_when_nothing_is_near() {
        // 50 is farther than 2 from every candidate: the drag position
        // floats free — no snap, no tick (null is "no landing").
        assertNull(TimelineGeometry.snapAppliedTo(50.0, listOf(0.0, 90.0), 2.0))
        // Empty candidates: nothing to land on, honestly.
        assertNull(TimelineGeometry.snapAppliedTo(50.0, emptyList(), 2.0))
    }

    @Test
    fun snap_applied_to_agrees_with_move_drag_start_snap() {
        // The load-bearing agreement (TL-M2): moveDragStart SNAPS through
        // TimelineOps.snap, so the tick's view of the landing and the
        // PREVIEW's view of the position can never disagree — the finger
        // ticks exactly when the block it watches sticks.
        val c = clip(start = 0.0, end = 90.0)
        val p = project(c)
        val candidates = TimelineOps.snapCandidates(p)
        for (delta in listOf(-30.0, -2.0, 0.0, 1.9, 2.0, 88.0, 89.0, 200.0)) {
            val raw = c.timelineRange.start + delta
            val start = TimelineGeometry.moveDragStart(c, delta, candidates, 2.0)
            val landed = TimelineGeometry.snapAppliedTo(raw, candidates, 2.0)
            // When the drag clamps at 0 or floats free (no snap), there
            // is no distinct landing to announce; when it stuck to a
            // candidate, the candidate IS the start the preview shows.
            if (landed != null && landed >= 0.0) {
                assertEquals(landed, start, 0.0)
            }
        }
    }

    // ---- the edits a drag commits (the no-op guards) ----

    @Test
    fun move_edit_is_null_when_the_drag_moved_nothing() {
        // The load-bearing guard: TimelineOps.move ALWAYS allocates a
        // new project (even for a same-position move), so the
        // history's applied === before no-op rule CANNOT catch a
        // drop-at-origin — moveEdit must. Without it a zero drag
        // would record a bogus undo step.
        val c = clip(start = 0.0, end = 90.0, timelineStart = 50.0)
        assertNull(TimelineGeometry.moveEdit(c, 50.0))
        // A real move is the MoveClip edit for the new timeline start.
        val edit = TimelineGeometry.moveEdit(c, 75.0)
        assertEquals(TimelineEdit.MoveClip(c.id, 75.0), edit)
    }

    @Test
    fun trim_edit_is_null_for_freezes_and_untrimmable_clips() {
        val c = clip(start = 10.0, end = 100.0)
        // The EXTEND freeze (position == the edge's current position):
        // the model refuses it, so committing nothing is the same end
        // state minus the pointless apply — a freeze NEVER creates an
        // undo step.
        assertNull(TimelineGeometry.trimEdit(c, TrimEdge.START, 10.0))
        assertNull(TimelineGeometry.trimEdit(c, TrimEdge.END, 100.0))
        // A sub-2-frame clip has no legal trim: null position in,
        // null edit out.
        val one = clip(start = 10.0, end = 11.0)
        assertNull(TimelineGeometry.trimEdit(one, TrimEdge.END, null))
        // A real shrink is the TrimClip edit for the new position.
        assertEquals(
            TimelineEdit.TrimClip(c.id, TrimEdge.END, 75.0),
            TimelineGeometry.trimEdit(c, TrimEdge.END, 75.0),
        )
        assertEquals(
            TimelineEdit.TrimClip(c.id, TrimEdge.START, 25.0),
            TimelineGeometry.trimEdit(c, TrimEdge.START, 25.0),
        )
    }

    // ---- operation-row enable rules ----

    @Test
    fun split_needs_a_clip_and_a_strictly_inside_playhead() {
        val c = clip(start = 10.0, end = 100.0)
        assertTrue(TimelineGeometry.canSplit(c, 50.0))
        // On the edges and outside: the model refuses (TimelineOps.split
        // returns null), so the button disables.
        assertFalse(TimelineGeometry.canSplit(c, 10.0))
        assertFalse(TimelineGeometry.canSplit(c, 100.0))
        assertFalse(TimelineGeometry.canSplit(c, 5.0))
        assertFalse(TimelineGeometry.canSplit(c, 105.0))
        assertFalse(TimelineGeometry.canSplit(null, 50.0))
    }

    @Test
    fun edit_actions_need_only_a_selection() {
        val c = clip()
        assertTrue(TimelineGeometry.canEdit(c))
        assertFalse(TimelineGeometry.canEdit(null))
    }

    // ---- append position + add duration (the insert rule) ----

    @Test
    fun append_start_is_after_the_last_clip_on_the_track() {
        val a = clip("a", start = 0.0, end = 90.0)
        val b = clip("b", start = 0.0, end = 50.0, timelineStart = 90.0)
        val p = project(a, b)
        assertEquals(140.0, TimelineGeometry.appendStart(p, "v"), 0.0)
        // An empty lane starts at 0; another track's clips never leak.
        assertEquals(0.0, TimelineGeometry.appendStart(p, "a"), 0.0)
    }

    @Test
    fun add_duration_uses_the_probed_frame_count() {
        assertEquals(300.0, TimelineGeometry.addDuration(300), 0.0)
        // Unprobed sources get the honest placeholder.
        assertEquals(
            TimelineGeometry.UNKNOWN_DURATION_FRAMES,
            TimelineGeometry.addDuration(0),
            0.0,
        )
    }

    // ---- ruler (TL-17) ----

    @Test
    fun ruler_spans_the_resolved_length_with_major_and_minor_ticks() {
        // resolveLength of a project whose last clip ends at 90 = 90;
        // at step 30: majors at 0/30/60/90, minors at 15/45/75.
        val length = TimelineOps.resolveLength(project(clip()))
        assertEquals(90.0, length, 0.0)
        val ticks = TimelineGeometry.rulerTicks(length, 30)
        val majors = ticks.filter { it.major }.map { it.frame }
        assertEquals(listOf(0.0, 30.0, 60.0, 90.0), majors)
        val minors = ticks.filter { !it.major }.map { it.frame }
        assertEquals(listOf(15.0, 45.0, 75.0), minors)
    }

    @Test
    fun empty_project_ruler_is_empty() {
        assertTrue(TimelineGeometry.rulerTicks(0.0, 30).isEmpty())
        assertTrue(TimelineGeometry.rulerTicks(-5.0, 30).isEmpty())
    }

    @Test
    fun major_step_ladder_is_monotone_and_readable() {
        // At 4px/frame the first step whose majors span >= 64px is 20
        // (16 frames * 4 = 64px); at 12px/frame it is 10 (5*12 = 60 <
        // 64, so the ladder continues to 10 -> 120px).
        assertEquals(20, TimelineGeometry.majorStepFor(4f))
        assertEquals(10, TimelineGeometry.majorStepFor(12f))
        assertEquals(1, TimelineGeometry.majorStepFor(64f))
    }

    // ---- ruler label regime (owner 2026-11-13 de-clutter) ----

    @Test
    fun dense_sub_second_steps_label_bare_frames() {
        // Sub-second steps (a major every few frames): the second is
        // not the step, so the label is the moving digits — frames.
        // 24fps: steps 1/2/5/10/20 frames are all < 1s.
        for (step in listOf(1, 2, 5, 10, 20)) {
            assertEquals(
                TimelineGeometry.LabelFields.FRAMES,
                TimelineGeometry.labelFieldsFor(step, 24, 90.0),
            )
        }
    }

    @Test
    fun second_and_minute_steps_label_mm_ss() {
        // Steps of a second up to a minute on a sub-hour timeline: the
        // salise field is noise — the label is the wall-clock MM:SS.
        // 24fps: 24 frames = 1s, 1440 = 1min (still MM_SS — sub-hour
        // timeline, minute steps do not need hours or frames).
        for (step in listOf(24, 48, 120, 240, 1440)) {
            assertEquals(
                TimelineGeometry.LabelFields.MM_SS,
                TimelineGeometry.labelFieldsFor(step, 24, 90.0),
            )
        }
    }

    @Test
    fun an_hour_long_timeline_labels_full_timecodes() {
        // FULL is reserved for rulers that actually run an hour: any
        // shorter regime wraps at the hour (Format's 2-field MM is
        // minutes-within-hour — "01:00" would mark both the 1-minute
        // and the 61-minute major).
        val hourFrames = 24.0 * 3600.0
        for (step in listOf(24, 240, 1440)) {
            assertEquals(
                TimelineGeometry.LabelFields.FULL,
                TimelineGeometry.labelFieldsFor(step, 24, hourFrames),
            )
        }
        // One frame short of the hour: still MM_SS.
        assertEquals(
            TimelineGeometry.LabelFields.MM_SS,
            TimelineGeometry.labelFieldsFor(24, 24, hourFrames - 1.0),
        )
    }

    @Test
    fun label_text_matches_the_regime() {
        // The three shapes at 24fps, tnum-stable per regime:
        // FRAMES — the bare project-grid frame number of the tick.
        assertEquals("120", TimelineGeometry.majorLabelText(0L, 24, TimelineGeometry.LabelFields.FRAMES, 120.0))
        // MM_SS — Format's 2-field adaptive timecode (MM:SS).
        assertEquals(
            "00:05",
            TimelineGeometry.majorLabelText(
                5_000_000L,
                24,
                TimelineGeometry.LabelFields.MM_SS,
            ),
        )
        // FULL — the fixed 4-field HH:MM:SS:FF.
        assertEquals(
            "00:00:05:00",
            TimelineGeometry.majorLabelText(
                5_000_000L,
                24,
                TimelineGeometry.LabelFields.FULL,
            ),
        )
    }

    @Test
    fun label_regime_degrades_to_default_fps() {
        // A metadata-less clip (fps <= 0) degrades to Format's 24 —
        // the same fallback frameToUs and the Format family apply, so
        // the regime never crashes or disagrees with the tick math.
        assertEquals(
            TimelineGeometry.LabelFields.MM_SS,
            TimelineGeometry.labelFieldsFor(24, 0, 90.0),
        )
        assertEquals(
            TimelineGeometry.LabelFields.FRAMES,
            TimelineGeometry.labelFieldsFor(10, -1, 90.0),
        )
    }

    // ---- track row ordering ----

    @Test
    fun track_clips_display_in_time_order() {
        // The model's clips list is encounter order (insert order);
        // rows display left→right by timelineRange.start.
        val a = clip("a", start = 0.0, end = 30.0, timelineStart = 50.0)
        val b = clip("b", start = 0.0, end = 30.0, timelineStart = 0.0)
        val p = project(a, b) // encounter order: a then b
        val ordered = TimelineGeometry.trackClips(p, "v")
        assertEquals(listOf("b", "a"), ordered.map { it.id })
        // Clips on a missing track never leak in.
        assertTrue(TimelineGeometry.trackClips(p, "a-track-missing").isEmpty())
    }

    // ---- TL-M4a: a trim edge snaps to the (centre-fixed) playhead ----

    @Test
    fun a_start_edge_near_the_playhead_snaps_onto_it() {
        val c = clip(start = 100.0, end = 200.0)
        // raw edge = 100 + 49 = 149, playhead 150, threshold 3 -> delta 50
        assertEquals(50.0, TimelineGeometry.trimDeltaSnappedToPlayhead(c, TrimEdge.START, 49.0, 150.0, 3.0), 0.0)
    }

    @Test
    fun an_end_edge_near_the_playhead_snaps_onto_it() {
        val c = clip(start = 100.0, end = 200.0)
        // raw edge = 200 - 48 = 152, playhead 150 -> delta -50
        assertEquals(-50.0, TimelineGeometry.trimDeltaSnappedToPlayhead(c, TrimEdge.END, -48.0, 150.0, 3.0), 0.0)
    }

    @Test
    fun an_edge_outside_the_threshold_is_not_pulled() {
        val c = clip(start = 100.0, end = 200.0)
        assertEquals(40.0, TimelineGeometry.trimDeltaSnappedToPlayhead(c, TrimEdge.START, 40.0, 150.0, 3.0), 0.0)
    }

    @Test
    fun the_trim_snap_uses_the_whole_frame_the_playhead_rests_on() {
        val c = clip(start = 100.0, end = 200.0)
        // a fractional playhead (mid-scrub) lands on the nearest whole frame
        assertEquals(50.0, TimelineGeometry.trimDeltaSnappedToPlayhead(c, TrimEdge.START, 49.0, 150.4, 3.0), 0.0)
    }

    @Test
    fun the_trim_snap_follows_the_timeline_grid_of_a_moved_clip() {
        // moved clip: source 0..100 plays at timeline 500..600. The snap is
        // in TIMELINE space (the playhead's space); the delta applies to both.
        val c = clip(start = 0.0, end = 100.0, timelineStart = 500.0)
        assertEquals(30.0, TimelineGeometry.trimDeltaSnappedToPlayhead(c, TrimEdge.START, 29.0, 530.0, 3.0), 0.0)
    }

    @Test
    fun the_trim_snap_ignores_a_degenerate_playhead_or_threshold() {
        val c = clip(start = 100.0, end = 200.0)
        assertEquals(49.0, TimelineGeometry.trimDeltaSnappedToPlayhead(c, TrimEdge.START, 49.0, Double.NaN, 3.0), 0.0)
        assertEquals(49.0, TimelineGeometry.trimDeltaSnappedToPlayhead(c, TrimEdge.START, 49.0, 150.0, 0.0), 0.0)
    }

    @Test
    fun the_trim_snap_reports_the_landing_frame_only_when_it_lands() {
        val c = clip(start = 100.0, end = 200.0)
        assertEquals(150.0, TimelineGeometry.trimSnapLanding(c, TrimEdge.START, 49.0, 150.0, 3.0)!!, 0.0)
        assertNull(TimelineGeometry.trimSnapLanding(c, TrimEdge.START, 10.0, 150.0, 3.0))
        assertNull(TimelineGeometry.trimSnapLanding(c, TrimEdge.START, 49.0, Double.NaN, 3.0))
    }

    @Test
    fun for_each_ruler_tick_walks_exactly_the_planned_ticks_without_a_list() {
        val planned = TimelineGeometry.rulerTicksIn(600.0, 30, 3, 40.0, 400.0)
        val walked = ArrayList<TimelineGeometry.RulerTick>()
        TimelineGeometry.forEachRulerTick(600.0, 30, 3, 40.0, 400.0) { f, m ->
            walked.add(TimelineGeometry.RulerTick(f, m))
        }
        assertEquals(planned, walked)
        assertTrue(planned.isNotEmpty())
    }

    // ---- TL-M4b: trim to the playhead ----

    @Test
    fun trim_start_to_the_playhead_moves_both_ranges_by_the_same_delta() {
        // Clip source 100..200 sits at timeline 500..600; playhead 530 -> the
        // start moves +30 on BOTH grids (source start 130).
        val c = clip(start = 100.0, end = 200.0, timelineStart = 500.0)
        val edit = TimelineGeometry.trimToPlayheadEdit(c, TrimEdge.START, 530.0)
        assertEquals(TimelineEdit.TrimClip("c1", TrimEdge.START, 130.0), edit)
    }

    @Test
    fun trim_end_to_the_playhead_maps_the_timeline_frame_to_the_source_end() {
        val c = clip(start = 100.0, end = 200.0, timelineStart = 500.0)
        val edit = TimelineGeometry.trimToPlayheadEdit(c, TrimEdge.END, 570.0)
        // timeline end 600 -> 570 = -30; source end 200 -> 170.
        assertEquals(TimelineEdit.TrimClip("c1", TrimEdge.END, 170.0), edit)
    }

    @Test
    fun trim_to_the_playhead_applies_through_the_model_and_lands_on_the_playhead() {
        val c = clip(start = 100.0, end = 200.0, timelineStart = 500.0)
        val p = project(c)
        val start = TimelineGeometry.trimToPlayheadEdit(c, TrimEdge.START, 530.0)!!.apply(p)
        assertEquals(530.0, start.clip("c1")!!.timelineRange.start, 0.0)
        assertEquals(600.0, start.clip("c1")!!.timelineRange.end, 0.0)
        val end = TimelineGeometry.trimToPlayheadEdit(c, TrimEdge.END, 570.0)!!.apply(p)
        assertEquals(500.0, end.clip("c1")!!.timelineRange.start, 0.0)
        assertEquals(570.0, end.clip("c1")!!.timelineRange.end, 0.0)
    }

    @Test
    fun trim_to_the_playhead_is_one_history_step_and_undoes_whole() {
        val c = clip(start = 100.0, end = 200.0, timelineStart = 500.0)
        val history = TimelineHistory(project(c))
        history.apply(TimelineGeometry.trimToPlayheadEdit(c, TrimEdge.START, 530.0)!!)
        assertTrue(history.canUndo)
        val undone = history.undo()
        assertEquals(500.0, undone.clip("c1")!!.timelineRange.start, 0.0)
        assertEquals(100.0, undone.clip("c1")!!.sourceRange.start, 0.0)
        assertFalse(history.canUndo)
    }

    @Test
    fun trim_to_the_playhead_keeps_the_linked_audio_in_sync() {
        val video = clip(id = "v1", start = 0.0, end = 100.0).copy(linkedAudioId = "a1")
        val audio = clip(id = "a1", start = 0.0, end = 100.0, trackId = "a")
        val p = TimelineProject(
            tracks = listOf(
                TimelineTrack("v", TrackKind.VIDEO, 0),
                TimelineTrack("a", TrackKind.AUDIO, 1),
            ),
            clips = listOf(video, audio),
        )
        val out = TimelineGeometry.trimToPlayheadEdit(video, TrimEdge.START, 40.0)!!.apply(p)
        assertEquals(40.0, out.clip("v1")!!.timelineRange.start, 0.0)
        assertEquals(40.0, out.clip("a1")!!.timelineRange.start, 0.0)
        assertEquals(40.0, out.clip("a1")!!.sourceRange.start, 0.0)
    }

    @Test
    fun trim_to_the_playhead_is_null_with_the_playhead_outside_the_clip() {
        val c = clip(start = 100.0, end = 200.0)
        assertNull(TimelineGeometry.trimToPlayheadEdit(c, TrimEdge.START, 50.0))
        assertNull(TimelineGeometry.trimToPlayheadEdit(c, TrimEdge.START, 250.0))
        assertNull(TimelineGeometry.trimToPlayheadEdit(c, TrimEdge.END, 50.0))
        assertNull(TimelineGeometry.trimToPlayheadEdit(c, TrimEdge.END, 250.0))
    }

    @Test
    fun trim_to_the_playhead_exactly_on_an_edge_is_a_no_op_not_an_edit() {
        val c = clip(start = 100.0, end = 200.0)
        assertNull(TimelineGeometry.trimToPlayheadEdit(c, TrimEdge.START, 100.0))
        assertNull(TimelineGeometry.trimToPlayheadEdit(c, TrimEdge.START, 200.0))
        assertNull(TimelineGeometry.trimToPlayheadEdit(c, TrimEdge.END, 100.0))
        assertNull(TimelineGeometry.trimToPlayheadEdit(c, TrimEdge.END, 200.0))
    }

    @Test
    fun trim_to_the_playhead_one_frame_inside_leaves_a_one_frame_clip() {
        val c = clip(start = 100.0, end = 200.0)
        val start = TimelineGeometry.trimToPlayheadEdit(c, TrimEdge.START, 199.0)
        assertEquals(TimelineEdit.TrimClip("c1", TrimEdge.START, 199.0), start)
        val end = TimelineGeometry.trimToPlayheadEdit(c, TrimEdge.END, 101.0)
        assertEquals(TimelineEdit.TrimClip("c1", TrimEdge.END, 101.0), end)
    }

    @Test
    fun trim_to_the_playhead_rounds_a_fractional_playhead_to_its_whole_frame() {
        val c = clip(start = 100.0, end = 200.0)
        assertEquals(
            TimelineEdit.TrimClip("c1", TrimEdge.START, 130.0),
            TimelineGeometry.trimToPlayheadEdit(c, TrimEdge.START, 130.4),
        )
        assertEquals(
            TimelineEdit.TrimClip("c1", TrimEdge.START, 131.0),
            TimelineGeometry.trimToPlayheadEdit(c, TrimEdge.START, 130.6),
        )
        // 100.4 rounds onto the edge -> no-op; 199.6 rounds onto the end -> no-op.
        assertNull(TimelineGeometry.trimToPlayheadEdit(c, TrimEdge.START, 100.4))
        assertNull(TimelineGeometry.trimToPlayheadEdit(c, TrimEdge.END, 199.6))
    }

    @Test
    fun trim_to_the_playhead_refuses_nan_infinity_and_a_missing_clip() {
        val c = clip(start = 100.0, end = 200.0)
        assertNull(TimelineGeometry.trimToPlayheadEdit(c, TrimEdge.START, Double.NaN))
        assertNull(TimelineGeometry.trimToPlayheadEdit(c, TrimEdge.END, Double.POSITIVE_INFINITY))
        assertNull(TimelineGeometry.trimToPlayheadEdit(null, TrimEdge.START, 150.0))
    }

    @Test
    fun trim_to_the_playhead_on_a_one_frame_clip_is_always_null() {
        val one = clip(start = 100.0, end = 101.0)
        for (ph in listOf(99.0, 100.0, 100.5, 101.0, 102.0)) {
            assertNull("ph=$ph", TimelineGeometry.trimToPlayheadEdit(one, TrimEdge.START, ph))
            assertNull("ph=$ph", TimelineGeometry.trimToPlayheadEdit(one, TrimEdge.END, ph))
        }
    }

    // ---- TL-M4a follow-up F5: the move drag's start is bounded ----

    @Test
    fun the_move_start_limit_is_the_committed_length_plus_one_viewport() {
        assertEquals(1300.0, TimelineGeometry.moveStartLimit(1000.0, 300.0), 0.0)
    }

    @Test
    fun the_move_start_limit_degrades_to_zero_for_garbage() {
        assertEquals(0.0, TimelineGeometry.moveStartLimit(Double.NaN, Double.NaN), 0.0)
        assertEquals(300.0, TimelineGeometry.moveStartLimit(-5.0, 300.0), 0.0)
        assertEquals(1000.0, TimelineGeometry.moveStartLimit(1000.0, -3.0), 0.0)
    }

    @Test
    fun a_move_start_is_held_between_zero_and_the_limit() {
        assertEquals(0.0, TimelineGeometry.clampMoveStart(-40.0, 1000.0, 300.0), 0.0)
        assertEquals(500.0, TimelineGeometry.clampMoveStart(500.0, 1000.0, 300.0), 0.0)
        assertEquals(1300.0, TimelineGeometry.clampMoveStart(1300.0, 1000.0, 300.0), 0.0)
        assertEquals(1300.0, TimelineGeometry.clampMoveStart(9_999_999.0, 1000.0, 300.0), 0.0)
        assertEquals(0.0, TimelineGeometry.clampMoveStart(Double.NaN, 1000.0, 300.0), 0.0)
    }

    // ---- TL-M4a follow-up F8: the ruler grows with the text ----

    @Test
    fun the_ruler_height_is_never_below_the_minimum() {
        assertEquals(36f, TimelineGeometry.rulerHeightPx(textHeightPx = 20f, minPx = 36f, paddingPx = 8f), 0f)
    }

    @Test
    fun the_ruler_height_grows_with_a_big_font_scale() {
        // fontScale 2.0: a 56px line + 8px air beats the 36px minimum.
        assertEquals(64f, TimelineGeometry.rulerHeightPx(textHeightPx = 56f, minPx = 36f, paddingPx = 8f), 0f)
    }

    @Test
    fun the_ruler_height_ignores_garbage_text_heights() {
        assertEquals(36f, TimelineGeometry.rulerHeightPx(Float.NaN, 36f, 8f), 0f)
        assertEquals(36f, TimelineGeometry.rulerHeightPx(-10f, 36f, 8f), 0f)
    }

    // ---- TL-M4b: the lane density toggle ----

    @Test
    fun the_compact_lane_is_lower_than_the_normal_lane() {
        assertTrue(TimelineGeometry.laneHeightDp(compact = true) < TimelineGeometry.laneHeightDp(compact = false))
    }

    @Test
    fun the_normal_lane_keeps_the_tl_m2_look() {
        assertEquals(56f, TimelineGeometry.laneHeightDp(compact = false), 0f)
        assertEquals(48f, TimelineGeometry.clipHeightDp(56f), 0f)
    }

    @Test
    fun the_clip_always_fits_inside_its_lane_with_air() {
        for (lane in listOf(TimelineGeometry.laneHeightDp(true), TimelineGeometry.laneHeightDp(false))) {
            val clipH = TimelineGeometry.clipHeightDp(lane)
            assertTrue(clipH < lane)
            assertTrue(clipH >= 28f)
        }
    }
}
