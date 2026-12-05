package com.ritim.ritimcraw.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * GPU preview blit fix (2026-11-30, owner: "GPU preview pixelated / stair-stepped, CPU smooth"): the WINDOW present
 * of the GPU preview run on a REAL GPU.
 *
 * Writes the SHIPPED FULLSCREEN_VERTEX + WINDOW_FRAGMENT texts to a temp dir and runs the desktop harness
 * build/desktop/window_filter_gpu (core/tests/window_filter_gpu.cpp, built by tools/build-desktop.sh on macOS). The
 * harness draws exactly like GlesPreviewSession's window draw (RGBA32F NEAREST source, aspect-fit rect, uFilter = 1,
 * RGBA8 target) and checks the result against the documented filter at <= 1 LSB (magnified paused tier, minified
 * full-res and 4K frames, 90/270 folds), that a 1-px grating minified 2.7x is really averaged, and that the legacy
 * NEAREST read is visibly different (liveness).
 *
 * Skipped (loudly) when the harness binary is missing (run tools/build-desktop.sh first) or the host is not macOS.
 * Not an Adreno/Mali run: the on-device look is the coordinator's adb check.
 */
class WindowFilterHostGpuTest {
    private fun harness(): File? =
        listOf("../build/desktop/window_filter_gpu", "build/desktop/window_filter_gpu").map { File(it) }
            .firstOrNull { it.canExecute() }

    private fun run(window: String): Pair<Int, String> {
        assumeTrue("not macOS (the harness uses CGL)", System.getProperty("os.name").lowercase().contains("mac"))
        val bin = harness()
        assumeTrue("build/desktop/window_filter_gpu missing: run tools/build-desktop.sh first", bin != null)
        val dir = File(System.getProperty("java.io.tmpdir"), "window-gpu-" + System.nanoTime()).also { it.mkdirs() }
        try {
            File(dir, "vertex.glsl").writeText(GlesShaderSources.FULLSCREEN_VERTEX)
            File(dir, "window.glsl").writeText(window)
            val p = ProcessBuilder(bin!!.absolutePath, dir.absolutePath).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            assertTrue("window_filter_gpu timed out", p.waitFor(300, TimeUnit.SECONDS))
            println(out)
            assumeTrue("no usable GL context on this host:\n$out", !(p.exitValue() == 2 && out.contains("no GL")))
            return p.exitValue() to out
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun the_shipped_window_present_filters_like_its_reference_on_a_real_gpu() {
        val (code, out) = run(GlesShaderSources.WINDOW_FRAGMENT)
        assertEquals("window_filter_gpu failed:\n$out", 0, code)
        assertTrue(out.contains("PASS"))
    }

    @Test
    fun the_harness_catches_a_revert_to_the_nearest_read() {
        // Liveness: the window branch reverted to the pre-fix NEAREST texture() read must fail.
        val src = GlesShaderSources.WINDOW_FRAGMENT
        val mutated = src.replace("c = filteredSample(st);", "c = texture(uSrc, st).rgb;")
        assertTrue("mutation must apply", mutated != src)
        val (code, out) = run(mutated)
        assertEquals("the harness passed a NEAREST window:\n$out", 1, code)
    }

    @Test
    fun the_harness_catches_unclamped_taps() {
        // Liveness: a clipped highlight (> 1.0 in the float texture) must not bleed into its neighbours the way the
        // CPU Image's 8-bit bitmap cannot; dropping one tap's clamp must fail.
        val src = GlesShaderSources.WINDOW_FRAGMENT
        val mutated = src.replace(
            "vec3 c00 = clamp(texelFetch(uSrc, p0, 0).rgb, 0.0, 1.0);",
            "vec3 c00 = texelFetch(uSrc, p0, 0).rgb;",
        )
        assertTrue("mutation must apply", mutated != src)
        val (code, out) = run(mutated)
        assertEquals("the harness passed unclamped taps:\n$out", 1, code)
    }
}
