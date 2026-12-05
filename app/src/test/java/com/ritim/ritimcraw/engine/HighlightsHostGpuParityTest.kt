package com.ritim.ritimcraw.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Round 3 (2026-11-30, owner: "GPU looks a bit more broken than CPU"): the local Highlights stage run on a REAL GPU.
 *
 * Writes the SHIPPED shader texts (the exact strings the device compiles) to a temp dir and runs the desktop harness
 * build/desktop/hl_gpu_parity (core/tests/hl_gpu_parity.cpp, built by tools/build-desktop.sh on macOS). The harness
 * compiles them with the host's OpenGL 4.1 driver (only the version line changes), drives them with the device's
 * own pass loop and uniforms (app/src/main/cpp/gles/HighlightsPasses.h, shared with GpuDevelopPipeline) and checks
 * the result against rawedit::applyToneColorStagesCpu at <= 1 LSB, at 203x157 (partial cells) up to 3840x2160.
 *
 * Skipped (loudly) when the harness binary is missing (run tools/build-desktop.sh first) or the host is not macOS.
 * Not an Adreno/Mali run: the device-side counterpart is the debug.ritim.hldump dump + core/tests/hl_dump_check.
 */
class HighlightsHostGpuParityTest {
    private fun harness(): File? =
        listOf("../build/desktop/hl_gpu_parity", "build/desktop/hl_gpu_parity").map { File(it) }.firstOrNull { it.canExecute() }

    private fun run(post: String): Pair<Int, String> {
        assumeTrue("not macOS (the harness uses CGL)", System.getProperty("os.name").lowercase().contains("mac"))
        val bin = harness()
        assumeTrue("build/desktop/hl_gpu_parity missing: run tools/build-desktop.sh first", bin != null)
        val dir = File(System.getProperty("java.io.tmpdir"), "hl-gpu-" + System.nanoTime()).also { it.mkdirs() }
        try {
            File(dir, "vertex.glsl").writeText(GlesShaderSources.FULLSCREEN_VERTEX)
            File(dir, "base.glsl").writeText(GlesShaderSources.HIGHLIGHTS_BASE)
            File(dir, "post.glsl").writeText(post)
            val p = ProcessBuilder(bin!!.absolutePath, dir.absolutePath).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            assertTrue("hl_gpu_parity timed out", p.waitFor(300, TimeUnit.SECONDS))
            println(out)
            assumeTrue("no usable GL context on this host:\n$out", !(p.exitValue() == 2 && out.contains("no GL")))
            return p.exitValue() to out
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun the_shipped_highlights_shaders_match_the_cpu_on_a_real_gpu() {
        val (code, out) = run(GlesShaderSources.DEVELOP_FRAGMENT_POST)
        assertEquals("hl_gpu_parity failed:\n$out", 0, code)
        assertTrue(out.contains("PASS"))
    }

    @Test
    fun the_gpu_harness_really_catches_a_one_line_shader_drift() {
        // Liveness: a single changed line in the shipped POST text (darker-than-base detail no longer damped by P^2)
        // must fail the GPU-vs-CPU comparison; otherwise the PASS above proves nothing.
        val src = GlesShaderSources.DEVELOP_FRAGMENT_POST
        val mutated = src.replace("float detD = det > 0.0 ? det : det * prox;", "float detD = det;")
        assertTrue("mutation must apply", mutated != src)
        val (code, out) = run(mutated)
        assertEquals("the harness passed a drifted shader:\n$out", 1, code)
    }
}
