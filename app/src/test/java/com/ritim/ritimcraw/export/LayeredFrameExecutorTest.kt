package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.timeline.ClipCompositing
import com.ritim.ritimcraw.data.timeline.ClipTransform
import com.ritim.ritimcraw.data.timeline.CompositeMode
import com.ritim.ritimcraw.data.timeline.CompositorPlacement
import com.ritim.ritimcraw.data.timeline.Easing
import com.ritim.ritimcraw.data.timeline.FrameRate
import com.ritim.ritimcraw.data.timeline.FrameSamples
import com.ritim.ritimcraw.data.timeline.LayerTrack
import com.ritim.ritimcraw.data.timeline.RenderRun
import com.ritim.ritimcraw.data.timeline.SourceFrame
import com.ritim.ritimcraw.data.timeline.SourceOrientation
import com.ritim.ritimcraw.data.timeline.TimelineRenderPlan
import com.ritim.ritimcraw.data.timeline.TransitionParams
import com.ritim.ritimcraw.data.timeline.TransitionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LayeredFrameExecutorTest {

    private val w = 4
    private val h = 4

    /** Develops a frame whose first code tags (source, frame); [failing] sources throw. */
    private class FakeSessions(private val failing: Set<String> = emptySet()) : LayerSourceSessions {
        val developed = ArrayList<Pair<String, Int>>()
        override fun develop(clipId: String, sourceId: String, sourceFrame: Int, outputFrame: Int): LayerFrame? {
            if (sourceId in failing) throw IllegalStateException("cannot open $sourceId")
            developed += sourceId to sourceFrame
            val codes = ShortArray(4 * 4 * 3)
            codes[0] = tag(sourceId, sourceFrame)
            return LayerFrame(codes, 4, 4, SourceFrame(4, 4, SourceOrientation.IDENTITY, SourceOrientation.IDENTITY))
        }
        override fun still(clipId: String, sourceId: String): LayerFrame? = null
    }

    /** Records, per draw, which tagged frames sat in the slots it used. */
    private class FakeCompositor : LayerCompositor {
        val slotTag = HashMap<Int, Short>()
        var uploads = 0
        val layers = ArrayList<Short>()
        val transitions = ArrayList<Triple<Short, Short, Float>>()
        override fun upload(slot: Int, codes: ShortArray, width: Int, height: Int) {
            uploads++
            slotTag[slot] = codes[0]
        }
        override fun begin(bgLinear: FloatArray) {}
        override fun drawLayer(slot: Int, placement: CompositorPlacement, opacity: Float, mode: CompositeMode) {
            layers += slotTag.getValue(slot)
        }
        override fun drawTransition(
            type: TransitionType, progress: Float,
            aSlot: Int, aPlacement: CompositorPlacement?,
            bSlot: Int, bPlacement: CompositorPlacement?,
            opacity: Float, mode: CompositeMode,
            params: TransitionParams,
        ) {
            transitions += Triple(slotTag.getValue(aSlot), slotTag.getValue(bSlot), progress)
        }
        override fun drawBlendPair(aSlot: Int, bSlot: Int, w: Float, placement: CompositorPlacement, opacity: Float, mode: CompositeMode) {}
        override fun readWorking16(out: ShortArray) {}
        override fun close() {}
    }

    private class FakeStage : ProjectStageSession {
        override fun projectToDisplay(working: ShortArray, width: Int, height: Int, chainWire: FloatArray?) =
            ByteArray(width * height * 3)
        override fun displayToWorking(rgb: ByteArray): ShortArray? = null
    }

    private fun clip(track: String, source: String, vararg frames: Int) = LayerTrack.Clip(
        track, "clip-$source", source, FrameSamples.Nearest(frames), ClipTransform.DEFAULT, ClipCompositing.DEFAULT,
    )

    private fun plan(total: Int, runs: List<RenderRun>) =
        TimelineRenderPlan(FrameRate(30), w, h, total, 0, runs, emptyList())

    private fun executor(plan: TimelineRenderPlan, s: LayerSourceSessions, c: LayerCompositor, log: MutableList<String>) =
        LayeredFrameExecutor(plan, s, c, FakeStage(), LayeredOutput(null, null), null, LayerFrameCache(), { log += it })

    companion object {
        fun tag(source: String, frame: Int): Short = ((if (source == "A") 100 else 200) + frame).toShort()
    }

    @Test
    fun crossfadeRunDrawsTheRightPairsAndDevelopsEachFrameOnce() {
        // Frames 0-1: A alone (0, 1). Frames 2-3: crossfade A(1, 2) -> B(0, 0).
        val xfade = LayerTrack.Transition(
            "v1", "t1", TransitionType.CROSSFADE, TransitionParams(), Easing.LINEAR,
            clip("v1", "A", 1, 2), clip("v1", "B", 0, 0),
            progressStart = 0.0, progressStep = 0.5, compositing = ClipCompositing.DEFAULT,
        )
        val p = plan(4, listOf(RenderRun(0, 2, listOf(clip("v1", "A", 0, 1))), RenderRun(2, 2, listOf(xfade))))
        val s = FakeSessions()
        val c = FakeCompositor()
        val log = ArrayList<String>()
        val ex = executor(p, s, c, log)
        for (i in 0 until 4) assertTrue(ex.renderOutputFrame(i) is LayeredFrameOutcome.Sdr)

        assertEquals(listOf<Short>(100, 101), c.layers)
        assertEquals(
            listOf(Triple<Short, Short, Float>(101, 200, 0.25f), Triple<Short, Short, Float>(102, 200, 0.75f)),
            c.transitions,
        )
        // A1 (needed by frames 1 and 2) and B0 (frames 2 and 3) are developed once each.
        assertEquals(listOf("A" to 0, "A" to 1, "B" to 0, "A" to 2), s.developed)
        // A slot that already holds the frame is not re-uploaded: A0, A1, B0, A2 (A1 and B0 stay put).
        assertEquals(4, c.uploads)
        assertTrue(log.isEmpty())
    }

    @Test
    fun aFailingLayerIsTransparentAndTheExportGoesOn() {
        val p = plan(3, listOf(RenderRun(0, 3, listOf(clip("v1", "A", 0, 1, 2), clip("v2", "B", 0, 1, 2)))))
        val c = FakeCompositor()
        val log = ArrayList<String>()
        val ex = executor(p, FakeSessions(failing = setOf("B")), c, log)
        for (i in 0 until 3) assertTrue(ex.renderOutputFrame(i) is LayeredFrameOutcome.Sdr)

        assertEquals(listOf<Short>(100, 101, 102), c.layers)
        assertEquals(1, log.count { "transparent" in it && "clip-B" in it })
    }
}
