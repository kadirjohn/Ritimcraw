package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.fixtures.ProjectFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 2.1 acceptance: intervals + handles (still / normal / retimed), and reconcile after move / delete / split. */
class TransitionIntegrityTest {

    private fun facts(frames: Int) = TimelineSourceFacts(
        listOf("src-a", "src-b").associateWith {
            MediaSource(id = it, uri = "content://x/$it", fingerprint = "fp-$it", kind = SourceKind.MCRAW, access = Access.OK)
        },
        { 30.0 },
        { frames },
    )

    @Test
    fun intervalsAndHandlesForStillNormalAndRetimed() {
        val base = ProjectFixtures.transitionPairBase() // a [0,90) src [30,120), b [90,180) src [30,120)
        val t = base.transitions.single()
        fun iv(al: TransitionAlignment, d: Int) = TransitionGeometry.interval(base, t.copy(alignment = al, durationFrames = d))
        assertEquals(TransitionInterval(75, 105, 90), iv(TransitionAlignment.CENTER, 30))
        assertEquals(TransitionInterval(85, 96, 90), iv(TransitionAlignment.CENTER, 11))
        assertEquals(TransitionInterval(60, 90, 90), iv(TransitionAlignment.END_AT_CUT, 30))
        assertEquals(TransitionInterval(90, 120, 90), iv(TransitionAlignment.START_AT_CUT, 30))
        assertEquals(TransitionInterval(60, 90, 90), TransitionGeometry.interval(base, t.copy(rightClipId = null)))
        assertEquals(HandleNeed(15, 15), TransitionHandles.need(t))

        // Normal: 150-frame sources leave 30 frames after a's out and 30 before b's in.
        val f = facts(150)
        assertEquals(HandleNeed(30, 30), TransitionHandles.available(base, f, t))
        assertEquals(60, TransitionHandles.maxDuration(base, f, t))
        assertEquals(30, TransitionHandles.maxDuration(base, f, t.copy(alignment = TransitionAlignment.END_AT_CUT)))

        // Still: unlimited handles on its side.
        val still = base.copy(clips = base.clips.map { if (it.id == "a") StillClips.normalized(it.copy(kind = ClipKind.IMAGE)) else it })
        assertEquals(TransitionHandles.UNLIMITED, TransitionHandles.available(still, f, t).leftAfterOut)

        // Retimed 2x: a consumes [30, 210); 300 frames leave 90 source frames = 45 timeline frames at 2x.
        val map = ClipTimeMap.constant(90.0, 2.0)
        val retimed = base.copy(clips = base.clips.map {
            if (it.id == "a") it.copy(sourceRange = FrameRange(30.0, 210.0), timeMap = ClipTimeMapWire.encode(map)) else it
        })
        assertEquals(HandleNeed(45, 30), TransitionHandles.available(retimed, facts(300), t))

        // Render plan: LAYERED, one transition run over [75, 105) with handle samples on both sides.
        assertEquals(RenderPath.LAYERED, RenderPathSelector.select(base))
        val plan = TimelineRenderPlan.build(base, f)
        val run = plan.runAt(80)!!
        assertEquals(75, run.outputStart)
        assertEquals(30, run.frameCount)
        val tr = run.layers.single() as LayerTrack.Transition
        val a = (tr.a as LayerTrack.Clip).samples as FrameSamples.Nearest
        val b = (tr.b as LayerTrack.Clip).samples as FrameSamples.Nearest
        assertEquals(30 + 75, a.frames[0])
        assertEquals(30 + 104, a.frames[29]) // past a's out point (source 120) into its handle
        assertEquals(30 - 15, b.frames[0]) // before b's in point
        assertEquals(1.0 / 30, tr.progressStep, 1e-12)
        assertEquals(0.5 / 30, EasingMath.apply(tr.easing, tr.progressStart + 0.5 * tr.progressStep), 1e-12)
        // A project without transitions keeps its exact wire bytes (no "transitions" member).
        assertTrue("transitions" !in TimelineWire.encodeSection(base.copy(transitions = emptyList())).fields)
    }

    @Test
    fun reconcileAfterMoveDeleteAndSplit() {
        val base = ProjectFixtures.transitionPairBase()

        // Move b away: the clips no longer meet -> removed in the same undo step.
        val h = TimelineHistory(base) { facts(150) }
        h.apply(TimelineEdit.MoveClip("b", 100.0))
        assertTrue(h.project.transitions.isEmpty())
        assertEquals(TransitionNotice.Code.REMOVED_NOT_ADJACENT, h.lastTransitionNotices.single().code)
        h.undo()
        assertEquals(base, h.project)

        // Delete a: removed with it.
        val (deleted, _) = TimelineEdit.applyWithIntegrity(TimelineEdit.RemoveClip("a"), base, facts(150))
        assertTrue(deleted.transitions.isEmpty())

        // Split a at 45: the transition follows the right piece; short sources clamp the duration.
        val (split, notices) = TimelineEdit.applyWithIntegrity(TimelineEdit.SplitClip("a", 45.0, "a2"), base, facts(130))
        val moved = split.transitions.single()
        assertEquals("a2", moved.leftClipId)
        assertEquals(20, moved.durationFrames) // 10 handle frames after the out point: CENTER max = 2 * 10
        assertEquals(TransitionNotice.Code.DURATION_CLAMPED, notices.single().code)
        assertNull(TimelineEdit.AddTransition(moved.copy(id = "x", leftClipId = "a")).apply(split).transition("x"))
    }
}
