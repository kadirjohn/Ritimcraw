package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.timeline.ClipCompositing
import com.ritim.ritimcraw.data.timeline.ClipTransform
import com.ritim.ritimcraw.data.timeline.FrameRate
import com.ritim.ritimcraw.data.timeline.FrameSamples
import com.ritim.ritimcraw.data.timeline.LayerTrack
import com.ritim.ritimcraw.data.timeline.RenderRun
import com.ritim.ritimcraw.data.timeline.TimelineRenderPlan
import com.ritim.ritimcraw.engine.DecoderConcurrency
import com.ritim.ritimcraw.engine.DeviceCapabilityProfile
import com.ritim.ritimcraw.engine.GlInfo
import com.ritim.ritimcraw.engine.GpuOpsVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DecoderAllocatorTest {

    private fun clip(track: String, source: String) = LayerTrack.Clip(
        track, "clip-$source", source, FrameSamples.Nearest(intArrayOf(0, 1)), ClipTransform.DEFAULT, ClipCompositing.DEFAULT,
    )

    @Test
    fun peakBudgetSoftwarePinAndFallbackAfter1100() {
        // Run 0: A + B + M(cfa, not counted); run 1: A + B + C (peak 3); run 2: D alone.
        val plan = TimelineRenderPlan(
            FrameRate(30), 4, 4, 6, 0,
            listOf(
                RenderRun(0, 2, listOf(clip("v1", "A"), clip("v2", "B"), clip("v3", "M"))),
                RenderRun(2, 2, listOf(clip("v1", "A"), clip("v2", "B"), clip("v3", "C"))),
                RenderRun(4, 2, listOf(clip("v1", "D"))),
            ),
            emptyList(),
        )
        val encoded = setOf("A", "B", "C", "D")
        val profile = DeviceCapabilityProfile(
            "fp", 0, GlInfo.NONE, GpuOpsVerdict.NONE,
            listOf(DecoderConcurrency("video/hevc", 1, 3840, 2160, 30, false, maxConcurrent = 2, codecName = "hw.hevc")),
            1, 0L,
        )
        val alloc = DecoderAllocator(profile = { profile }, softwareDecoderFor = { "c2.android.hevc.decoder" })
        val stream = DecoderStream("video/hevc", 1920, 1080)

        assertEquals(3, DecoderAllocator.peakActive(plan) { it in encoded })
        val a = alloc.allocate(plan, { it in encoded }) { stream }
        assertEquals(2, a.budget)
        // The first two in plan order keep the platform pick; later ones are pinned to software.
        assertNull(a.codecFor("A"))
        assertNull(a.codecFor("B"))
        assertEquals("c2.android.hevc.decoder", a.codecFor("C"))
        assertEquals("c2.android.hevc.decoder", a.codecFor("D"))

        // A fake factory refusing the platform decoder with 1100: the source reopens on software, logged.
        val tried = ArrayList<String?>()
        val log = ArrayList<String>()
        val opened = alloc.openWithFallback("A", null, stream, { codec ->
            tried += codec
            if (codec == null) DecoderAllocator.Attempt<String>(null, 1100) else DecoderAllocator.Attempt("open:$codec")
        }, { log += it })
        assertEquals("open:c2.android.hevc.decoder", opened)
        assertEquals(listOf(null, "c2.android.hevc.decoder"), tried)
        assertTrue(log.single().contains("falling back to software"))

        // Any other refusal is not retried.
        tried.clear()
        assertNull(alloc.openWithFallback("B", null, stream, { codec -> tried += codec; DecoderAllocator.Attempt<String>(null, 0) }, null))
        assertEquals(listOf<String?>(null), tried)
    }
}
