package com.ritim.ritimcraw.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Highlights round 4 (2026-11-30): Recovery = highlight reconstruction on the CFA, run on a REAL GPU.
 *
 * Writes the SHIPPED shader texts (GlesShaderSources.HLR_*, the exact strings the device compiles) to a temp dir and
 * runs the desktop harness build/desktop/hlr_gpu_parity (core/tests/hlr_gpu_parity.cpp, built by
 * tools/build-desktop.sh on macOS). The harness compiles them with the host's OpenGL 4.1 driver (only the version
 * line changes), drives them with the device's own pass loop (app/src/main/cpp/gles/HlrPasses.h, shared with
 * GpuDevelopPipeline) and checks the result against rawedit::reconstructHighlightsCfa + demosaicBilinear at <= 1 LSB,
 * 203x157 (odd, partial cells) up to 3840x2160, with and without a lens-shading map.
 *
 * Skipped (loudly) when the harness binary is missing (run tools/build-desktop.sh first) or the host is not macOS.
 * Not an Adreno/Mali run.
 */
class HlrHostGpuParityTest {
    private fun harness(): File? =
        listOf("../build/desktop/hlr_gpu_parity", "build/desktop/hlr_gpu_parity").map { File(it) }.firstOrNull { it.canExecute() }

    private fun run(fill: String): Pair<Int, String> {
        assumeTrue("not macOS (the harness uses CGL)", System.getProperty("os.name").lowercase().contains("mac"))
        val bin = harness()
        assumeTrue("build/desktop/hlr_gpu_parity missing: run tools/build-desktop.sh first", bin != null)
        val dir = File(System.getProperty("java.io.tmpdir"), "hlr-gpu-" + System.nanoTime()).also { it.mkdirs() }
        try {
            File(dir, "vertex.glsl").writeText(GlesShaderSources.FULLSCREEN_VERTEX)
            File(dir, "quad.glsl").writeText(GlesShaderSources.HLR_QUAD)
            File(dir, "block.glsl").writeText(GlesShaderSources.HLR_BLOCK)
            File(dir, "grid.glsl").writeText(GlesShaderSources.HLR_GRID)
            File(dir, "chroma.glsl").writeText(GlesShaderSources.HLR_CHROMA)
            File(dir, "fill.glsl").writeText(fill)
            File(dir, "demosaic.glsl").writeText(GlesShaderSources.HLR_DEMOSAIC)
            File(dir, "pre.glsl").writeText(GlesShaderSources.DEVELOP_FRAGMENT_PRE)
            val p = ProcessBuilder(bin!!.absolutePath, dir.absolutePath).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            assertTrue("hlr_gpu_parity timed out", p.waitFor(300, TimeUnit.SECONDS))
            println(out)
            assumeTrue("no usable GL context on this host:\n$out", !(p.exitValue() == 2 && out.contains("no GL")))
            return p.exitValue() to out
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun the_shipped_hlr_shaders_match_the_cpu_on_a_real_gpu() {
        val (code, out) = run(GlesShaderSources.HLR_FILL)
        assertEquals("hlr_gpu_parity failed:\n$out", 0, code)
        assertTrue(out.contains("PASS"))
    }

    @Test
    fun the_gpu_harness_really_catches_a_one_line_shader_drift() {
        // Liveness: the fully clipped damping dropped from the shipped FILL text must fail the comparison.
        val src = GlesShaderSources.HLR_FILL
        val mutated = src.replace("if (bits == 7) k *= kHlrFullChroma;", "")
        assertTrue("mutation must apply", mutated != src)
        val (code, out) = run(mutated)
        assertEquals("the harness passed a drifted shader:\n$out", 1, code)
    }
}
