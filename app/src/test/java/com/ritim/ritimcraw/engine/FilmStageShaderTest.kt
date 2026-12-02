package com.ritim.ritimcraw.engine

import com.ritim.ritimcraw.film.FilmLut3D
import com.ritim.ritimcraw.film.FilmTableDescriptor
import com.ritim.ritimcraw.film.Half16
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

private fun exp2(x: Double): Double = 2.0.pow(x)
private fun exp2(x: Float): Float = 2f.pow(x)

/**
 * WP 6.3: the GLES film pass (GlesShaderSources.FILM_STAGE) passes its contract, and its math — transcribed
 * here verbatim in FLOAT (the shader's highp) — agrees with the CPU reference FilmLut3D.sample (double) on a
 * synthetic log2 table (D13: no film data). The C++ twin is held to the same reference by test_film_stage
 * (shared vector) and to the local goldens at the `gpu` tier by tools/film-ref/gate.sh.
 */
class FilmStageShaderTest {

    @Test
    fun the_shipped_source_passes_and_contract_edits_are_caught() {
        val kind = GlesShaderValidator.Kind.FILM_STAGE
        val src = GlesShaderSources.FILM_STAGE
        assertEquals(emptyList<String>(), GlesShaderValidator.problems(src, kind))
        val mutations = listOf(
            "return texelFetch(uFilmLut, p, 0).rgb;" to "return texture(uFilmLut, vec3(p) / float(uFilmSize), 0.0).rgb;",
            "return uFilmLog2 ? exp2(v) : v;" to "return v;",
            "vec3 print = filmLookup(dwg * uFilmGain);" to "vec3 print = filmLookup(dwg) * uFilmGain;",
        )
        for ((from, to) in mutations) {
            assertTrue(from, src.contains(from))
            assertTrue("mutation $from not caught", GlesShaderValidator.problems(src.replace(from, to), kind).isNotEmpty())
        }
    }

    @Test
    fun the_gl_transcription_agrees_with_the_cpu_reference() {
        val n = 9
        val lut = log2Table(n)
        val gl = GlFilm(lut)
        var worst = 0.0
        val probes = ArrayList<FloatArray>()
        for (i in 0 until 400) {
            // Deterministic spread over -10..+9 EV around grey, coloured, plus edge cases.
            val ev = -10.0 + 19.0 * ((i * 37) % 400) / 400.0
            val y = 0.18 * exp2(ev)
            probes += floatArrayOf((y * (0.6 + 0.4 * sin(i * 1.3))).toFloat(), y.toFloat(), (y * (0.7 + 0.3 * sin(i * 0.7))).toFloat())
        }
        probes += floatArrayOf(0f, 0f, 0f)
        probes += floatArrayOf(-0.01f, 0.5f, 300f) // negative + above the table: edge clamp
        for (p in probes) {
            val want = lut.sample(p[0].toDouble(), p[1].toDouble(), p[2].toDouble())
            val got = gl.stage(p, gain = 1f, strength = 1f)
            for (c in 0..2) worst = maxOf(worst, Math.abs(got[c] - want[c]) / maxOf(Math.abs(want[c]), 1e-4))
        }
        assertTrue("worst relative error $worst", worst < 2e-4)

        // Exposure is a pre-shaper gain; strength 0 is the identity; 0.5 is the DI midpoint.
        val p = floatArrayOf(0.1f, 0.2f, 0.05f)
        val up = gl.stage(p, gain = 2f, strength = 1f)
        val ref = lut.sample(0.2, 0.4, 0.1)
        for (c in 0..2) assertEquals(ref[c], up[c].toDouble(), ref[c] * 2e-4)
        val off = gl.stage(p, gain = 2f, strength = 0f)
        for (c in 0..2) assertEquals(p[c].toDouble(), off[c].toDouble(), p[c] * 1e-5)
    }

    /** A smooth log2-encoded table built from a closed form of the node code (r, g, b in 0..1). */
    private fun log2Table(n: Int): FilmLut3D {
        val half = ShortArray(n * n * n * 3)
        var i = 0
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            val cr = r / (n - 1.0); val cg = g / (n - 1.0); val cb = b / (n - 1.0)
            val out = doubleArrayOf(
                0.8 * cr + 0.15 * cg + 0.05 * cb,
                0.1 * cr + 0.8 * cg + 0.1 * cb + 0.05 * sin(3 * cr),
                0.05 * cr + 0.2 * cg + 0.75 * cb,
            )
            // A print-like curve: log2 of a soft-clipped linear value.
            for (c in 0..2) half[i++] = Half16.fromFloat(log2(0.002 + 0.95 * (1 - Math.exp(-2.5 * out[c] * out[c]))).toFloat())
        }
        val bytes = half.size * 2L
        val d = FilmTableDescriptor(
            id = "t", size = n, channels = 3, interpolation = FilmTableDescriptor.Interpolation.TETRAHEDRAL,
            valueEncoding = FilmTableDescriptor.ValueEncoding.LOG2, shaper = FilmTableDescriptor.Shaper.DAVINCI_INTERMEDIATE,
            offset = 0, storedLength = bytes, rawLength = bytes,
            compression = FilmTableDescriptor.Compression.NONE, sha256 = "0".repeat(64),
        )
        return FilmLut3D(d, half)
    }

    /** GlesShaderSources.FILM_STAGE's filmStage(), line for line, in float. */
    private class GlFilm(lut: FilmLut3D) {
        private val size = lut.size
        private val tex = lut.toFloatArray() // what the RGB16F texture holds
        private val log2 = lut.descriptor.valueEncoding == FilmTableDescriptor.ValueEncoding.LOG2

        fun shaper(x: Float): Float = if (x <= 0.00262409f) x * 10.44426855f else (log2f(x + 0.0075f) + 7.0f) * 0.07329248f
        fun unshaper(c: Float): Float = if (c <= 0.02740668f) c / 10.44426855f else exp2(c / 0.07329248f - 7.0f) - 0.0075f
        fun axis(c: Float): Int = when {
            !(c > 0f) -> 0
            c >= 1f -> size - 2
            else -> min((c * (size - 1).toFloat()).toInt(), size - 2)
        }
        fun frac(c: Float, i: Int): Float = when {
            !(c > 0f) -> 0f
            c >= 1f -> 1f
            else -> c * (size - 1).toFloat() - i.toFloat()
        }
        fun node(r: Int, g: Int, b: Int, ch: Int): Float = tex[((b * size + g) * size + r) * 3 + ch]

        fun lookup(dwg: FloatArray): FloatArray {
            val c = FloatArray(3) { shaper(dwg[it]) }
            val i = IntArray(3) { axis(c[it]) }
            val f = FloatArray(3) { frac(c[it], i[it]) }
            val (fr, fg, fb) = Triple(f[0], f[1], f[2])
            val a: IntArray; val m: IntArray; val w: FloatArray
            if (fr >= fg && fg >= fb) { a = intArrayOf(1, 0, 0); m = intArrayOf(1, 1, 0); w = floatArrayOf(1f - fr, fr - fg, fg - fb, fb) }
            else if (fr >= fb && fb >= fg) { a = intArrayOf(1, 0, 0); m = intArrayOf(1, 0, 1); w = floatArrayOf(1f - fr, fr - fb, fb - fg, fg) }
            else if (fb >= fr && fr >= fg) { a = intArrayOf(0, 0, 1); m = intArrayOf(1, 0, 1); w = floatArrayOf(1f - fb, fb - fr, fr - fg, fg) }
            else if (fg >= fr && fr >= fb) { a = intArrayOf(0, 1, 0); m = intArrayOf(1, 1, 0); w = floatArrayOf(1f - fg, fg - fr, fr - fb, fb) }
            else if (fg >= fb && fb >= fr) { a = intArrayOf(0, 1, 0); m = intArrayOf(0, 1, 1); w = floatArrayOf(1f - fg, fg - fb, fb - fr, fr) }
            else { a = intArrayOf(0, 0, 1); m = intArrayOf(0, 1, 1); w = floatArrayOf(1f - fb, fb - fg, fg - fr, fr) }
            return FloatArray(3) { ch ->
                val v = w[0] * node(i[0], i[1], i[2], ch) +
                    w[1] * node(i[0] + a[0], i[1] + a[1], i[2] + a[2], ch) +
                    w[2] * node(i[0] + m[0], i[1] + m[1], i[2] + m[2], ch) +
                    w[3] * node(i[0] + 1, i[1] + 1, i[2] + 1, ch)
                if (log2) exp2(v) else v
            }
        }

        fun stage(dwg: FloatArray, gain: Float, strength: Float): FloatArray {
            val print = lookup(FloatArray(3) { dwg[it] * gain })
            if (strength >= 0.9999f) return print
            return FloatArray(3) {
                val a = shaper(dwg[it]); val b = shaper(print[it])
                unshaper(a + (b - a) * strength)
            }
        }

        private fun log2f(x: Float): Float = (ln(x.toDouble()) / ln(2.0)).toFloat()
    }
}
