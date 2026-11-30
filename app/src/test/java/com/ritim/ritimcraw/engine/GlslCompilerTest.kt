package com.ritim.ritimcraw.engine

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * A REAL GLSL front-end pass over the shipped shader texts (the Android NDK's `glslc`, shaderc/glslang, run on the
 * host). GlesShaderValidator is a text-contract check, not a compiler; this closes the gap that lets a GLSL ES
 * error (a const initialised from a uniform, an undeclared identifier, a bad swizzle) reach the device. It is not a
 * device driver compile (Adreno/Mali can still be stricter) and is skipped, loudly, when no NDK shader-tools exist.
 */
class GlslCompilerTest {
    private fun glslc(): File? {
        val roots = listOfNotNull(System.getenv("ANDROID_HOME"), System.getenv("ANDROID_SDK_ROOT"), "/Users/kc4ca/Library/Android/sdk")
        for (r in roots) {
            val ndk = File(r, "ndk")
            val found = ndk.listFiles()?.sortedDescending()?.flatMap { v ->
                File(v, "shader-tools").listFiles()?.map { File(it, "glslc") } ?: emptyList()
            }?.firstOrNull { it.canExecute() }
            if (found != null) return found
        }
        return null
    }

    /**
     * glslc emits SPIR-V, which wants explicit uniform/output locations and ES >= 3.10; the shipped texts are GLES 3.00
     * (locations come from glGetUniformLocation at runtime). The mechanical rewrite below only adds those, so every
     * type, scope, built-in and swizzle error is still caught by the real front end.
     */
    private fun forSpirv(src: String): String {
        var n = 0
        return src.replace("#version 300 es", "#version 310 es")
            .replace(Regex("(?m)^uniform ")) { "layout(location=${n++}) uniform " }
            .replace("out vec4 oCol;", "layout(location=0) out vec4 oCol;")
    }

    private fun compile(name: String, srcEs: String, stage: String): String {
        val src = forSpirv(srcEs)
        val tool = glslc()!!
        val dir = File(System.getProperty("java.io.tmpdir"), "glslc-" + System.nanoTime()).also { it.mkdirs() }
        val f = File(dir, "$name.$stage.glsl").also { it.writeText(src) }
        val p = ProcessBuilder(tool.path, "-fshader-stage=$stage", "--target-env=opengl", "-o", File(dir, "$name.spv").path, f.path)
            .redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        val code = p.waitFor()
        dir.deleteRecursively()
        return if (code == 0) "" else "$name: $out"
    }

    @Test
    fun the_highlights_passes_compile_with_a_real_glsl_front_end() {
        assumeTrue("no NDK glslc on this host", glslc() != null)
        val problems = listOf(
            "highlights_base" to GlesShaderSources.HIGHLIGHTS_BASE,
            "develop_post" to GlesShaderSources.DEVELOP_FRAGMENT_POST,
            "develop_fused" to GlesShaderSources.DEVELOP_FRAGMENT,
            "glitter_encode" to GlesShaderSources.GLITTER_ENCODE,
            "develop_tail" to GlesShaderSources.DEVELOP_FRAGMENT_TAIL,
        ).map { (n, s) -> compile(n, s, "frag") }.filter { it.isNotEmpty() }
        assertEquals(emptyList<String>(), problems)
    }

    @Test
    fun the_glsl_front_end_really_rejects_a_broken_pass() {
        assumeTrue("no NDK glslc on this host", glslc() != null)
        val broken = GlesShaderSources.HIGHLIGHTS_BASE.replace("float mean = sum /", "float mean = sumX /")
        assert(compile("broken", broken, "frag").isNotEmpty()) { "glslc accepted an undeclared identifier: the check is not live" }
    }
}
