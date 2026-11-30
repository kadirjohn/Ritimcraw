package com.ritim.ritimcraw.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * GPU preview blit fix (2026-11-30): the GPU preview renders at the SAME size as the CPU preview for the same
 * request, on both clip kinds.
 *
 * - MCRAW: the native rule (app/src/main/cpp/gles/PreviewDims.h) is pinned against real developThumbnail runs by
 *   core/tests/test_preview_dims.cpp (desktop build); here the JNI seam is pinned to call it, so the GPU upload
 *   cannot drift from it again.
 * - Encoded: both the CPU-backend render and the GPU window arm read [EncodedSource.previewReduceFor]; its values
 *   for the editor's tiers are pinned here, and the CPU-backend bitmap is further box-fit to maxDim
 *   ([ArgbScale.fit]), so the window frame is never SMALLER than the CPU frame.
 * - Both backends receive the same request maxDim: the editor's single RenderRequest feeds the GPU arm and the CPU
 *   arm alike (ClipEditorScreen), pinned below by source text.
 */
class PreviewRenderSizeTest {
    private val tiers = intArrayOf(
        SliderTiers.DRAG_MAX_DIM, PreviewTiers.PLAYBACK_MAX_DIM, PreviewTiers.PAUSED_MAX_DIM,
        PreviewTiers.SOURCE_MAX_DIM,
    )

    @Test
    fun encoded_reduce_values_for_the_editor_tiers() {
        // 1080p: paused 1280 -> /2 (960x540, the same as the MCRAW binning), SOURCE -> full size.
        assertEquals(2, EncodedSource.previewReduceFor(1920, 1080, PreviewTiers.PAUSED_MAX_DIM))
        assertEquals(1, EncodedSource.previewReduceFor(1920, 1080, PreviewTiers.SOURCE_MAX_DIM))
        assertEquals(3, EncodedSource.previewReduceFor(1920, 1080, PreviewTiers.PLAYBACK_MAX_DIM))
        // 4K: SOURCE stays 3840 (the GPU_MAX_EDGE cap), 8K halves to it.
        assertEquals(1, EncodedSource.previewReduceFor(3840, 2160, PreviewTiers.SOURCE_MAX_DIM))
        assertEquals(2, EncodedSource.previewReduceFor(7680, 4320, PreviewTiers.SOURCE_MAX_DIM))
        // Every tier fits its cap (ceil division), never over-reduces past the cap.
        for (w in intArrayOf(1280, 1920, 2560, 3840)) {
            val h = w * 9 / 16
            for (t in tiers) {
                val r = EncodedSource.previewReduceFor(w, h, t)
                val cap = if (t == 0) 3840 else minOf(t, 3840)
                assertTrue("$w x $h at $t", (w + r - 1) / r <= cap)
                if (r > 1) assertTrue("$w x $h at $t over-reduced", (w + r - 2) / (r - 1) > cap)
            }
        }
    }

    private fun src(path: String): String =
        listOf(File(path), File("app/$path")).first { it.exists() }.readText()

    @Test
    fun both_encoded_legs_read_the_one_reduce_rule() {
        val s = src("src/main/java/com/ritim/ritimcraw/engine/EncodedSource.kt")
        assertEquals(
            "renderFrame and gpuInput must both call previewReduceFor",
            2, Regex("""val reduce = previewReduceFor\(planes\.width, planes\.height, maxDim\)""").findAll(s).count(),
        )
        assertEquals(
            "the budget math lives once (in previewReduceFor)",
            1, Regex("""val budget = if \(maxDim == 0\) GPU_MAX_EDGE""").findAll(s).count(),
        )
    }

    @Test
    fun the_gpu_seam_develops_at_the_shared_preview_dims() {
        val s = src("src/main/cpp/jni_bridge.cpp")
        assertTrue(s.contains("#include \"gles/PreviewDims.h\""))
        assertTrue(
            "the GPU preview render door must take its dims from gles::gpuPreviewDevelopDims",
            s.contains("gles::gpuPreviewDevelopDims(info.width, info.height, maxDim);"),
        )
        assertTrue(
            "the CPU preview's stride rule must be the shared one",
            s.contains("return gles::previewStrideFor(info.width, info.height, maxDim);"),
        )
    }

    @Test
    fun the_gpu_arm_and_the_cpu_arm_render_the_same_request_maxDim() {
        val s = src("src/main/java/com/ritim/ritimcraw/ui/editor/ClipEditorScreen.kt")
        // GPU window arms (MCRAW render + encoded gpuInput) take req.maxDim, never a GPU-specific tier.
        assertTrue(s.contains("gpu.render(\n                                clipHandle = s.nativeClipHandle,\n                                frameIndex = req.frameIndex,\n                                maxDim = req.maxDim,"))
        assertTrue(s.contains("req.frameIndex, req.grade, req.chainWire, req.maxDim,"))
    }
}
