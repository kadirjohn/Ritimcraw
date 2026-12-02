package com.ritim.ritimcraw.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.floor

/**
 * WP 6.4 (docs/FILM_STAGE.md §9): the GLES grain/blur passes pass their contracts, and FILM_GRAIN's noise —
 * transcribed here verbatim (uint wraps, float lerps) — reproduces the C++ twin's pinned vector
 * (core/tests/test_film_stage.cpp: filmGrainHash / filmGrainNoise). Same seed + frame + coordinate → the
 * same grain on CPU export and GPU preview.
 */
class FilmSpatialShaderTest {

    @Test
    fun grain_and_blur_sources_pass_and_the_grain_noise_matches_the_cpp_vector() {
        for ((src, kind) in listOf(
            GlesShaderSources.FILM_GRAIN to GlesShaderValidator.Kind.FILM_GRAIN,
            GlesShaderSources.FILM_BLUR to GlesShaderValidator.Kind.FILM_BLUR,
        )) {
            assertEquals(emptyList<String>(), GlesShaderValidator.problems(src, kind))
        }
        val mutated = GlesShaderSources.FILM_GRAIN.replace(
            "vec2 g = (vec2(px) + 0.5) / w * uCells;", "vec2 g = vec2(px) * uCells;",
        )
        assertTrue(GlesShaderValidator.problems(mutated, GlesShaderValidator.Kind.FILM_GRAIN).isNotEmpty())

        // The shared vector (pinned from the C++ twin).
        assertEquals(0x688990c0u, hash(1u))
        assertEquals(0xe628c683u, hash(0xdeadbeefu))
        assertEquals(-0.231340528f, noise(1234u, 7u, 0u, 3.25f, 9.5f), 1e-6f)
        assertEquals(0.408946037f, noise(99u, 42u, 2u, 0.125f, 17.75f), 1e-6f)
    }

    // ---- FILM_GRAIN, transcribed ------------------------------------------------------------

    private fun hash(x0: UInt): UInt {
        var x = x0
        x = x xor (x shr 16)
        x *= 0x7feb352du
        x = x xor (x shr 15)
        x *= 0x846ca68bu
        x = x xor (x shr 16)
        return x
    }

    private fun lattice(base: UInt, ix: Int, iy: Int): Float {
        val h = hash(base xor hash(ix.toUInt() * 0x8da6b343u + iy.toUInt() * 0xd8163841u))
        return (h shr 8).toFloat() * (2f / 16777216f) - 1f
    }

    private fun noise(seed: UInt, frame: UInt, channel: UInt, gx: Float, gy: Float): Float {
        val base = hash(seed xor hash(frame * 4u + channel))
        val x0 = floor(gx)
        val y0 = floor(gy)
        val ix = x0.toInt()
        val iy = y0.toInt()
        var tx = gx - x0
        var ty = gy - y0
        tx = tx * tx * (3f - 2f * tx)
        ty = ty * ty * (3f - 2f * ty)
        val v00 = lattice(base, ix, iy)
        val v10 = lattice(base, ix + 1, iy)
        val v01 = lattice(base, ix, iy + 1)
        val v11 = lattice(base, ix + 1, iy + 1)
        val a = v00 + (v10 - v00) * tx
        val b = v01 + (v11 - v01) * tx
        return a + (b - a) * ty
    }
}
