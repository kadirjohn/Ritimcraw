package com.ritim.ritimcraw.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 3.3: the GL twin of the canvas compositor passes the host validator
 * (syntax + the CPU-twin contract), and a silent edit of the contract text
 * surfaces as a problem. The numeric agreement with the CPU twin is
 * CanvasCompositorTest.gl_pass_transcription_agrees_with_the_cpu_twin.
 * Not a compile — the device compile is pending (GlesShaderValidator KDoc).
 */
class CanvasTransformShaderTest {

    private val kind = GlesShaderValidator.Kind.CANVAS_TRANSFORM

    @Test
    fun the_shipped_source_passes() {
        assertEquals(emptyList<String>(), GlesShaderValidator.problems(GlesShaderSources.CANVAS_TRANSFORM, kind))
    }

    @Test
    fun contract_edits_are_caught() {
        val src = GlesShaderSources.CANVAS_TRANSFORM
        val mutations = listOf(
            "p.x >= uClip.z" to "p.x > uClip.z",               // half-open clip test
            "oCol = vec4(0.0, 0.0, 0.0, 1.0);" to "discard;",  // black outside
            "float(uSpan.z)" to "float(uSpan.z + 1)",          // span clamp
            "uniform mat3 uM;" to "uniform mat4 uM;",          // the uploaded map
        )
        for ((from, to) in mutations) {
            assertTrue(from, src.contains(from))
            val problems = GlesShaderValidator.problems(src.replace(from, to), kind)
            assertTrue("mutation $from -> $to not caught", problems.isNotEmpty())
        }
    }
}
