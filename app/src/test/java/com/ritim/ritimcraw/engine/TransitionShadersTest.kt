package com.ritim.ritimcraw.engine

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 2.2: the transition catalog's shader text (app/src/main/cpp/gles/TransitionShaders.h, which
 * reuses CompositorShaders.h's shared pieces) passes the host validator per program kind. Not a
 * compile (no GLSL compiler on the host; the device compile is pending).
 */
class TransitionShadersTest {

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

    private val pieceRe = Regex("""#define RC_GLSL_(\w+) R"GLSL\((.*?)\)GLSL"""", RegexOption.DOT_MATCHES_ALL)

    /** TransitionShaders.h's programs, resolved against both headers' pieces. */
    private fun programs(): Map<String, String> {
        val shared = locate("src/main/cpp/gles/CompositorShaders.h").readText()
        val text = locate("src/main/cpp/gles/TransitionShaders.h").readText()
        val pieces = (pieceRe.findAll(shared) + pieceRe.findAll(text)).associate { it.groupValues[1] to it.groupValues[2] }
        return Regex("""static const char\* const (k\w+) =\s*([^;]+);""").findAll(text).associate { m ->
            m.groupValues[1] to m.groupValues[2].trim().split(Regex("""\s+""")).joinToString("") { token ->
                pieces[token.removePrefix("RC_GLSL_")] ?: throw AssertionError("unknown piece $token")
            }
        }
    }

    @Test
    fun every_catalog_program_passes_its_contract() {
        val p = programs()
        val kinds = mapOf(
            "kTransitionMixFs" to GlesShaderValidator.Kind.TRANSITION_MIX,
            "kTransitionMaskFs" to GlesShaderValidator.Kind.TRANSITION_MASK,
            "kTransitionPushFs" to GlesShaderValidator.Kind.TRANSITION_PUSH,
            "kTransitionWhipFs" to GlesShaderValidator.Kind.TRANSITION_WHIP,
            "kTransitionBlurDownFs" to GlesShaderValidator.Kind.TRANSITION_BLUR_DOWN,
            "kTransitionBlurResolveFs" to GlesShaderValidator.Kind.TRANSITION_BLUR_RESOLVE,
        )
        assertEquals(kinds.keys, p.keys)
        for ((name, kind) in kinds) {
            assertEquals(name, emptyList<String>(), GlesShaderValidator.problems(p.getValue(name), kind))
        }
        // The validator is not vacuous for the catalog.
        val broken = p.getValue("kTransitionMaskFs").replace("float e = uP * (1.0 + 2.0 * s) - s;", "float e = uP;")
        assertTrue(GlesShaderValidator.problems(broken, GlesShaderValidator.Kind.TRANSITION_MASK).isNotEmpty())
    }
}
