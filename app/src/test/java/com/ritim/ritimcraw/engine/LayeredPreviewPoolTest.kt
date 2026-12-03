package com.ritim.ritimcraw.engine

import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.timeline.ClipCompositing
import com.ritim.ritimcraw.data.timeline.ClipTransform
import com.ritim.ritimcraw.data.timeline.FrameRate
import com.ritim.ritimcraw.data.timeline.FrameSamples
import com.ritim.ritimcraw.data.timeline.LayerTrack
import com.ritim.ritimcraw.data.timeline.RenderRun
import com.ritim.ritimcraw.data.timeline.TimelineRenderPlan
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 1.4: the layered preview's session pool (LRU / capacity / pin) and the pre-roll timing (fake clock). */
class LayeredPreviewPoolTest {

    private class FakeSession(val id: String) : EditorPreviewSession {
        var closed = false
        override val frames: Int = 100
        override suspend fun render(
            frameIndex: Int, grade: GradeK, maxDim: Int, lutPath: String?, gyroPath: String?,
            renderClass: PreviewTiers.RenderClass, chainWire: FloatArray?,
        ): Result<PreviewFrame> = Result.success(PreviewFrame(1, 1, IntArray(1)))
        override suspend fun renderCached(
            frameIndex: Int, grade: GradeK, maxDim: Int, lutPath: String?, gyroPath: String?,
            renderClass: PreviewTiers.RenderClass, chainWire: FloatArray?,
        ): Result<PreviewFrame> = render(frameIndex, grade, maxDim, lutPath, gyroPath, renderClass, chainWire)
        override suspend fun framePtsUs(index: Int): Long = index * 33_333L
        override suspend fun openAudio(fdProvider: () -> Int): ClipAudioSource? = null
        override fun close() {
            closed = true
        }
    }

    @Test
    fun poolClosesLeastRecentlyUsedAndNeverAPinnedSession() = runBlocking {
        val made = HashMap<String, FakeSession>()
        var opens = 0
        var drained: Set<String>? = null
        val pool = PreviewSessionPool(
            capacity = 2,
            opener = { id -> opens++; if (id == "bad") null else FakeSession(id).also { made[id] = it } },
            onDrained = { drained = it },
        )
        val a = pool.acquire("A")!!
        pool.acquire("B")!!
        assertSame(a, pool.acquire("A")) // already open: no second open, A becomes most recent
        assertEquals(2, opens)
        pool.acquire("C")!! // over capacity: B (least recently used) closes
        assertTrue(made.getValue("B").closed)
        assertEquals(listOf("A", "C"), pool.openIds())

        // Every open session pinned: the open is refused, nothing in use is closed.
        pool.pin(setOf("A", "C"))
        assertNull(pool.acquire("D"))
        assertEquals(listOf("A", "C"), pool.openIds())
        // Pin only C: A is the victim.
        pool.pin(setOf("C"))
        pool.acquire("D")!!
        assertTrue(made.getValue("A").closed)
        assertEquals(listOf("C", "D"), pool.openIds())

        // A failed open is remembered (no retry per frame) until forgotten.
        assertNull(pool.acquire("bad"))
        val before = opens
        assertNull(pool.acquire("bad"))
        assertEquals(before, opens)
        pool.forgetFailures()
        assertNull(pool.acquire("bad"))
        assertEquals(before + 1, opens)

        pool.close()
        assertTrue(made.getValue("C").closed && made.getValue("D").closed)
        assertEquals(setOf("A", "B", "C", "D"), drained)
        assertNull(pool.acquire("A"))
    }

    @Test
    fun preRollWarmsTheNextRunItsLeadBeforeTheBoundaryOnce() {
        // 30 fps; run 0 = encoded A for 60 frames (2 s), run 1 = MCRAW M + encoded B from frame 60.
        fun clip(source: String, start: Int) = LayerTrack.Clip(
            "v-$source", "clip-$source", source, FrameSamples.Nearest(IntArray(60) { start + it }),
            ClipTransform.DEFAULT, ClipCompositing.DEFAULT,
        )
        val plan = TimelineRenderPlan(
            FrameRate(30), 64, 36, 120, 0,
            listOf(RenderRun(0, 60, listOf(clip("A", 0))), RenderRun(60, 60, listOf(clip("M", 7), clip("B", 3)))),
            emptyList(),
        )
        assertEquals(300, PreviewPreRoll.preRollMs(mcraw = true, gopFrames = null, fps = 30.0))
        assertEquals(600, PreviewPreRoll.preRollMs(mcraw = false, gopFrames = 6, fps = 30.0)) // 200+250 < 600
        val lead = PreviewPreRoll.preRollMs(mcraw = false, gopFrames = 30, fps = 30.0)
        assertEquals(1250, lead) // 1000 + 250
        val open = mutableSetOf("A")
        val preRoll = PreviewPreRoll(
            plan,
            leadMsFor = { id -> PreviewPreRoll.preRollMs(mcraw = id == "M", gopFrames = 30, fps = 30.0) },
            isOpen = { it in open },
        )
        // Fake playback clock: the boundary is at 2 000 000 us; the largest lead (B) is 1250 ms.
        var clockUs = 0L
        assertTrue(preRoll.poll(clockUs).isEmpty())
        clockUs = 2_000_000L - 1_251_000L
        assertTrue(preRoll.poll(clockUs).isEmpty()) // 1251 ms out: not yet
        clockUs = 2_000_000L - 1_250_000L
        val due = preRoll.poll(clockUs)
        assertEquals(listOf("M" to 7, "B" to 3), due.map { it.sourceId to it.sourceFrame })
        assertTrue(due.all { it.runIndex == 1 })
        clockUs += 500_000L
        assertTrue(preRoll.poll(clockUs).isEmpty()) // once per run

        // Only MCRAW missing: its own 300 ms lead.
        open += "B"
        preRoll.reset()
        assertTrue(preRoll.poll(2_000_000L - 301_000L).isEmpty())
        assertEquals(listOf("M"), preRoll.poll(2_000_000L - 300_000L).map { it.sourceId })
    }
}
