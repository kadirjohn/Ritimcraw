package com.ritim.ritimcraw.engine

import com.ritim.ritimcraw.data.timeline.LayerCompositorRef
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 1.2: the native compositor's shader text (app/src/main/cpp/gles/CompositorShaders.h, the single
 * source) passes the host validator, its vertex stage is the shared fullscreen stage verbatim, and the
 * DI-log / Working16 / DWG-Y constants are ONE set across Color.cpp, ProjectStage.h, the shaders and
 * the CPU twin. Not a compile (no GLSL compiler on the host; the device compile is pending).
 */
class CompositorShadersTest {

    private fun locate(suffix: String): File {
        var dir: File? = File(".").absoluteFile.canonicalFile
        var depth = 0
        while (dir != null && depth < 8) {
            for (prefix in listOf("", "app/")) {
                val f = File(dir, prefix + suffix)
                if (f.exists()) return f
            }
            dir = dir.parentFile
            depth++
        }
        throw AssertionError("not found: $suffix")
    }

    /** Resolves the header's `static const char* const kX = RC_GLSL_A RC_GLSL_B ...;` programs. */
    private fun programs(): Map<String, String> {
        val text = locate("src/main/cpp/gles/CompositorShaders.h").readText()
        val pieces = Regex("""#define RC_GLSL_(\w+) R"GLSL\((.*?)\)GLSL"""", RegexOption.DOT_MATCHES_ALL)
            .findAll(text).associate { it.groupValues[1] to it.groupValues[2] }
        return Regex("""static const char\* const (k\w+) = ([^;]+);""").findAll(text).associate { m ->
            m.groupValues[1] to m.groupValues[2].trim().split(Regex("""\s+""")).joinToString("") { token ->
                pieces[token.removePrefix("RC_GLSL_")] ?: throw AssertionError("unknown piece $token")
            }
        }
    }

    @Test
    fun every_program_passes_its_contract() {
        val p = programs()
        val kinds = mapOf(
            "kLayerSampleFs" to GlesShaderValidator.Kind.COMPOSITOR_LAYER,
            "kTransitionFs" to GlesShaderValidator.Kind.COMPOSITOR_TRANSITION,
            "kBlendFs" to GlesShaderValidator.Kind.COMPOSITOR_BLEND,
            "kStoreFs" to GlesShaderValidator.Kind.COMPOSITOR_STORE,
            "kCompositorVertex300" to GlesShaderValidator.Kind.FULLSCREEN_VERTEX,
            "kCompositorVertex310" to GlesShaderValidator.Kind.FULLSCREEN_VERTEX_310,
        )
        assertEquals(kinds.keys, p.keys)
        for ((name, kind) in kinds) {
            assertEquals(name, emptyList<String>(), GlesShaderValidator.problems(p.getValue(name), kind))
        }
        // The vertex stage is the shared fullscreen stage, verbatim.
        assertEquals(GlesShaderSources.FULLSCREEN_VERTEX, p.getValue("kCompositorVertex300"))
        assertEquals(GlesShaderSources.FULLSCREEN_VERTEX_310, p.getValue("kCompositorVertex310"))
        // A contract edit is caught (the validator is not vacuous for these kinds).
        val broken = p.getValue("kBlendFs").replace("mixed = bc + sc;", "mixed = bc * sc;")
        assertTrue(GlesShaderValidator.problems(broken, GlesShaderValidator.Kind.COMPOSITOR_BLEND).isNotEmpty())
    }

    @Test
    fun di_and_dwg_constants_are_one_set() {
        val color = locate("../core/src/Color.cpp").readText()
        val stage = locate("../core/include/rawedit/ProjectStage.h").readText()
        fun cpp(src: String, name: String): Double =
            Regex("""constexpr float $name = (-?[0-9.]+)f;""").find(src)?.groupValues?.get(1)?.toDouble()
                ?: throw AssertionError("$name not found")
        val d = LayerCompositorRef.DiLog
        assertEquals(cpp(color, "kDiA"), d.A, 0.0)
        assertEquals(cpp(color, "kDiB"), d.B, 0.0)
        assertEquals(cpp(color, "kDiC"), d.C, 0.0)
        assertEquals(cpp(color, "kDiM"), d.M, 0.0)
        assertEquals(cpp(color, "kDiLinCut"), d.LIN_CUT, 0.0)
        assertEquals(cpp(color, "kDiLogCut"), d.LOG_CUT, 0.0)
        assertEquals(cpp(stage, "kWorkingDiMin"), d.WORKING_DI_MIN, 0.0)
        assertEquals(cpp(stage, "kWorkingDiMax"), d.WORKING_DI_MAX, 0.0)
        val dwg = Regex("""kMDwgToXyz\[9] = \{\s*[^\n]*\n\s*([^\n]*)""").find(color)!!.groupValues[1]
            .split(',').map { it.trim().removeSuffix("f") }.filter { it.isNotEmpty() }.map { it.toDouble() }
        assertEquals(LayerCompositorRef.DWG_Y.toList(), dwg)
        // The shaders carry the same literals (the twin's values, printed).
        val shaders = programs().getValue("kBlendFs")
        for ((name, v) in listOf("kDiA" to d.A, "kDiC" to d.C, "kDiM" to d.M, "kDiLinCut" to d.LIN_CUT, "kDiLogCut" to d.LOG_CUT)) {
            assertTrue(name, shaders.contains("const float $name = $v;"))
        }
    }
}
