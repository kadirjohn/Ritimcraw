package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.engine.PreviewFrame
import com.ritim.ritimcraw.ui.timeline.PreviewRequestPolicy.Target
import com.ritim.ritimcraw.ui.timeline.PreviewRequestPolicy.Tier
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BUG-TL1 evidence + regression: a fake session that behaves like the real
 * one (single FIFO engine thread, NON-cancellable suspendCoroutine, slow
 * render), driven (a) the OLD way — one render coroutine per playhead frame —
 * and (b) through [TimelinePreviewPump].
 */
class TimelinePreviewPumpTest {

    private val renderMs = 15L
    private fun frame(n: Int) = PreviewFrame(1, 1, intArrayOf(n))
    private fun PreviewFrame?.id() = this?.argb?.get(0)

    /** Fake of EditorPreviewSession.renderCached's threading contract. */
    private class FakeEngine(val workMs: Long) : AutoCloseable {
        val thread = Executors.newSingleThreadExecutor()
        val renders = AtomicInteger()
        val log = java.util.Collections.synchronizedList(mutableListOf<Pair<Int, Int>>())
        suspend fun render(frameIdx: Int, maxDim: Int): PreviewFrame = suspendCoroutine { c ->
            thread.execute {
                Thread.sleep(workMs)
                renders.incrementAndGet(); log.add(frameIdx to maxDim)
                c.resume(PreviewFrame(1, 1, intArrayOf(frameIdx)))
            }
        }
        override fun close() { thread.shutdownNow() }
    }

    @Test
    fun evidence_old_effect_pattern_renders_and_paints_every_scrubbed_frame() = runBlocking {
        FakeEngine(renderMs).use { eng ->
            val painted = mutableListOf<Int>()
            // The OLD LaunchedEffect: per-frame coroutine, cancelled by the next frame —
            // but the render cannot be cancelled, so it still lands and paints.
            var job: kotlinx.coroutines.Job? = null
            for (f in 0 until 30) {
                job?.cancel()
                job = launch(start = CoroutineStart.UNDISPATCHED) {
                    val fr = eng.render(f, 1280)
                    painted.add(fr.id()!!)
                }
            }
            job!!.join()
            while (eng.renders.get() < 30) delay(5)
            delay(50)
            assertEquals("every scrubbed frame was rendered", 30, eng.renders.get())
            assertEquals("and painted, in order, long after the finger stopped", (0 until 30).toList(), painted)
        }
    }

    @Test
    fun pump_fifty_rapid_requests_render_a_handful_and_end_on_the_last_frame() = runBlocking {
        FakeEngine(renderMs).use { eng ->
            val painted = java.util.Collections.synchronizedList(mutableListOf<Int?>())
            val pump = TimelinePreviewPump(
                clockMs = { System.nanoTime() / 1_000_000 },
                render = { t, tier -> eng.render(t.sourceFrame, tier.maxDim) },
                publish = { painted.add(it.id()) },
                policy = PreviewRequestPolicy(quietMs = 40),
            )
            val j = launch { pump.run() }
            for (f in 0 until 50) { pump.request(Target("a", f)); delay(3) }
            delay(400) // quiet + settle
            j.cancel()
            assertTrue("renders=${eng.renders.get()} log=${eng.log}", eng.renders.get() <= 20)
            assertTrue(eng.renders.get() < 50)
            assertEquals("ends on the newest frame", 49, painted.last())
            assertEquals("the last render is the full-tier settle of frame 49", 49 to Tier.SETTLE.maxDim, eng.log.last())
            assertEquals("settle happens exactly once", 1, eng.log.count { it.second == Tier.SETTLE.maxDim && it.first == 49 })
            // Painted frames never go backwards (no late stream of old frames).
            val nums = painted.filterNotNull()
            assertEquals(nums.sorted(), nums)
        }
    }

    @Test
    fun pump_does_not_render_an_unchanged_settled_frame_again() = runBlocking {
        FakeEngine(5).use { eng ->
            val pump = TimelinePreviewPump({ System.nanoTime() / 1_000_000 },
                { t, tier -> eng.render(t.sourceFrame, tier.maxDim) }, {}, PreviewRequestPolicy(quietMs = 20))
            val j = launch { pump.run() }
            pump.request(Target("a", 4)); delay(80)
            pump.request(Target("a", 4)); delay(80)
            j.cancel()
            assertEquals(1, eng.renders.get())
        }
    }

    @Test
    fun cancelled_pump_never_paints_an_inflight_render() = runBlocking {
        FakeEngine(60).use { eng ->
            val painted = AtomicInteger()
            val pump = TimelinePreviewPump({ System.nanoTime() / 1_000_000 },
                { t, tier -> eng.render(t.sourceFrame, tier.maxDim) }, { painted.incrementAndGet() })
            val j = launch { pump.run() }
            pump.request(Target("a", 1)); delay(10)
            j.cancel(); j.join()
            delay(120) // the native render lands after the cancel
            assertEquals(1, eng.renders.get())
            assertEquals(0, painted.get())
        }
    }

    @Test
    fun hold_during_inflight_render_drops_the_result_playback_owns_the_screen() = runBlocking {
        FakeEngine(60).use { eng ->
            val painted = AtomicInteger()
            val pump = TimelinePreviewPump({ System.nanoTime() / 1_000_000 },
                { t, tier -> eng.render(t.sourceFrame, tier.maxDim) }, { painted.incrementAndGet() })
            val j = launch { pump.run() }
            pump.request(Target("a", 1)); delay(10)
            pump.hold(); delay(150)
            j.cancel()
            assertEquals(0, painted.get())
        }
    }

    @Test
    fun gap_paints_black_at_once() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var painted: Any? = "unset"
        val pump = TimelinePreviewPump({ 0L }, { _, _ -> gate.await(); null }, { painted = it })
        pump.request(null)
        assertEquals(null, painted)
    }
}
