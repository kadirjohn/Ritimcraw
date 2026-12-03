package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.timeline.TimelineSourceFacts
import com.ritim.ritimcraw.data.timeline.TransitionAlignment
import com.ritim.ritimcraw.data.timeline.TransitionType
import com.ritim.ritimcraw.fixtures.ProjectFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 2.3 acceptance: the CutTarget / chip hit test, and the sheet model's handle clamp. */
class TransitionUiTest {

    private fun facts(frames: Int) = TimelineSourceFacts(
        listOf("src-a", "src-b").associateWith {
            MediaSource(id = it, uri = "content://x/$it", fingerprint = "fp-$it", kind = SourceKind.MCRAW, access = Access.OK)
        },
        { 30.0 },
        { frames },
    )

    @Test
    fun cutTargetAndChipHitTest() {
        // a [0,90) | b [90,180) on V1; the cut at frame 90 sits on the centre (x = 500) at 2 px/frame.
        val withChip = ProjectFixtures.transitionPairBase()
        val bare = withChip.copy(transitions = emptyList())
        val trackId = withChip.clips.first().trackId
        val clips = bare.clips.filter { it.trackId == trackId }
        fun cut(x: Float, px: Float = 2f, occupied: Set<CutTarget> = emptySet()) =
            TransitionUi.cutAt(clips, x, playhead = 90.0, centerX = 500f, pxPerFrame = px, zonePx = 24f, occupied = occupied)

        assertEquals(CutTarget("a", "b"), cut(505f))
        assertEquals(CutTarget("a", "b"), cut(489f))
        assertNull(cut(520f)) // outside the 24 px zone: the clip body keeps the tap
        assertNull(cut(505f, occupied = setOf(CutTarget("a", "b")))) // a chip covers that cut
        // Zoomed out: 90-frame clips are 9 px wide, the zone shrinks to a quarter of that.
        assertNull(cut(503f, px = 0.1f))
        assertEquals(CutTarget("a", "b"), cut(501f, px = 0.1f))
        assertEquals(listOf(CutTarget("a", "b")), TransitionUi.occupiedCuts(withChip, trackId).toList())

        // The chip (CENTER, 30 frames -> [75, 105)) spans x 470..530; selected, its edges are handles.
        val chips = TransitionUi.chips(withChip, trackId)
        fun chip(x: Float, selected: String? = null) =
            TransitionUi.chipAt(chips, selected, x, 90.0, 500f, 2f, zonePx = 48f, minWidthPx = 32f)
        assertEquals(TransitionUi.ChipHit("t-ab", null), chip(520f))
        assertNull(chip(540f))
        assertEquals(TransitionUi.ChipHit("t-ab", TransitionUi.Handle.START), chip(470f, selected = "t-ab"))
        assertEquals(TransitionUi.ChipHit("t-ab", TransitionUi.Handle.END), chip(535f, selected = "t-ab"))
        assertEquals(TransitionUi.ChipHit("t-ab", null), chip(500f, selected = "t-ab"))
    }

    @Test
    fun sheetModelClampsToHandles() {
        val base = ProjectFixtures.transitionPairBase()
        val t = base.transitions.single()
        // 150-frame sources: 30 handle frames each side -> CENTER max 60, END_AT_CUT max 30.
        val f = facts(150)
        assertEquals(60, TransitionUi.withDuration(base, f, t, 200)!!.durationFrames)
        assertEquals(1, TransitionUi.withDuration(base, f, t, 0)!!.durationFrames)
        assertEquals(30, TransitionUi.withDuration(base, f, t.copy(alignment = TransitionAlignment.END_AT_CUT), 45)!!.durationFrames)
        // The handle drag: CENTER doubles the finger's distance on its side, then clamps.
        assertEquals(20, TransitionUi.durationFromHandle(t, cutFrame = 90, atStart = true, fingerFrame = 80.0))
        assertEquals(1, TransitionUi.durationFromHandle(t, cutFrame = 90, atStart = true, fingerFrame = 95.0))

        // 120-frame sources: no handle media -> nothing fits unfrozen; a new transition freezes its edges.
        val none = facts(120)
        assertNull(TransitionUi.withDuration(base, none, t, 15))
        val bare = base.copy(transitions = emptyList())
        val slot = TransitionSlot(t.trackId, "a", "b")
        val frozen = TransitionUi.create(bare, none, slot, TransitionType.WIPE_LEFT, "tr-1")
        assertTrue(frozen.freezeHandles)
        assertEquals(15, frozen.durationFrames) // §10 Q1: round(0.5 · 30)
        val normal = TransitionUi.create(bare, f, slot, TransitionType.CROSSFADE, "tr-2")
        assertFalse(normal.freezeHandles)
        assertEquals(TransitionAlignment.CENTER, normal.alignment)
        assertEquals(12, TransitionUi.defaultDurationFrames(23.976))
    }
}
