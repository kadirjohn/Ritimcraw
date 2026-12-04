package com.ritim.ritimcraw.ml

import com.ritim.ritimcraw.data.timeline.RenderGraph
import com.ritim.ritimcraw.data.timeline.StageFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 11.3 acceptance: a non-identity ML stage runs only on the selected clips. */
class MlDenoiseStageTest {

    private class FakeEngine : MlDenoiseEngine {
        val calls = mutableListOf<Int>()
        override val backend = "cpu"
        override val delegatedOps = 3
        override val totalOps = 4
        override fun denoiseWorking16(codes: ShortArray, width: Int, height: Int, strength: Float): Boolean {
            calls += codes.size
            return true
        }
        override fun denoiseRgb888(rgb: ByteArray, width: Int, height: Int, strength: Float): Boolean {
            calls += rgb.size
            return true
        }
        override fun lastError(): String? = null
        override fun close() {}
    }

    @Test
    fun the_stage_runs_only_on_selected_clips_and_never_when_identity() {
        val engine = FakeEngine()
        var opens = 0
        val opener = MlDenoiseOpener { opens++; engine }

        val settings = MlDenoiseSettings(0.7f, "m", clipIds = listOf("a"))
        val stage = MlDenoiseStage(opener, settings)
        val graph = MlDenoiseStage.graph(RenderGraph.IDENTITY, settings, stage)
        assertTrue(graph.isIdentityFor("b"))
        graph.runPostClip("a", StageFrame.Working16(ShortArray(2 * 2 * 3), 2, 2))
        graph.runPostClip("b", StageFrame.Working16(ShortArray(2 * 2 * 3), 2, 2))
        graph.runPostClip("a", StageFrame.Rgb888(ByteArray(1 * 2 * 3), 1, 2))
        assertEquals(listOf(12, 6), engine.calls)
        assertEquals(1, opens)
        assertEquals(MlDenoiseRun("cpu", 3, 4, null), stage.run())

        // Strength 0: the graph is the base itself, nothing opens or runs.
        val off = MlDenoiseSettings(0f, "m")
        val idle = MlDenoiseStage(opener, off)
        val same = MlDenoiseStage.graph(RenderGraph.IDENTITY, off, idle)
        assertSame(RenderGraph.IDENTITY, same)
        same.runPostClip("a", StageFrame.Working16(ShortArray(12), 2, 2))
        assertEquals(1, opens)
    }
}
