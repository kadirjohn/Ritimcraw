package com.ritim.ritimcraw.film

import org.junit.Assert.assertEquals
import org.junit.Test

/** WP 6.2: the CPU lookup of a film table (shaper, interpolation, value decode) on synthetic tables. */
class FilmLut3DTest {

    private val di = FilmTableDescriptor.Shaper.DAVINCI_INTERMEDIATE

    /** A linear-encoded table from a function of the node CODE (r, g, b in 0..1). */
    private fun lut(n: Int, interp: FilmTableDescriptor.Interpolation, fn: (Double, Double, Double) -> DoubleArray): FilmLut3D {
        val vals = FloatArray(n * n * n * 3)
        var i = 0
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            val y = fn(r / (n - 1.0), g / (n - 1.0), b / (n - 1.0))
            for (c in 0..2) vals[i++] = y[c].toFloat()
        }
        val raw = FilmPackWriter.halfBytes(vals)
        val half = ShortArray(raw.size / 2) { ((raw[2 * it].toInt() and 0xFF) or (raw[2 * it + 1].toInt() shl 8)).toShort() }
        val d = FilmTableDescriptor(
            id = "t", size = n, channels = 3, interpolation = interp,
            valueEncoding = FilmTableDescriptor.ValueEncoding.LINEAR, shaper = di, offset = 0,
            storedLength = raw.size.toLong(), rawLength = raw.size.toLong(),
            compression = FilmTableDescriptor.Compression.NONE, sha256 = "0".repeat(64),
        )
        return FilmLut3D(d, half)
    }

    // Affine in the code, exactly representable in half at the nodes (multiples of 1/8 with n = 5).
    private val affine = { r: Double, g: Double, b: Double -> doubleArrayOf(0.5 * r + 0.25 * g, 0.75 * g - 0.125 * b, b + 0.5 * r) }

    @Test
    fun shaper_constants_and_round_trip() {
        assertEquals(0.0, FilmShaper.encode(di, 0.0), 0.0)
        assertEquals(0.336, FilmShaper.encode(di, 0.18), 1e-3)
        assertEquals(0.0073, FilmShaper.encode(di, 0.18 / 256), 1e-4)
        assertEquals(0.918, FilmShaper.encode(di, 0.18 * 256), 1e-3)
        assertEquals(100.0, FilmShaper.decode(di, 1.0), 0.01)
        for (i in -160..160) {
            val x = 0.18 * Math.pow(2.0, i / 20.0)
            assertEquals(1.0, FilmShaper.decode(di, FilmShaper.encode(di, x)) / x, 1e-12)
        }
    }

    @Test
    fun both_interpolations_reproduce_affine_functions() {
        for (interp in FilmTableDescriptor.Interpolation.values()) {
            val t = lut(5, interp, affine)
            for (code in listOf(doubleArrayOf(0.1, 0.2, 0.3), doubleArrayOf(0.9, 0.05, 0.6), doubleArrayOf(0.33, 0.77, 0.01), doubleArrayOf(1.0, 0.0, 1.0))) {
                val got = if (interp == FilmTableDescriptor.Interpolation.TETRAHEDRAL) t.tetrahedral(code[0], code[1], code[2])
                else t.trilinear(code[0], code[1], code[2])
                val want = affine(code[0], code[1], code[2])
                for (c in 0..2) assertEquals("$interp ${code.toList()} ch$c", want[c], got[c], 1e-12)
            }
        }
    }

    @Test
    fun tetrahedral_is_one_dimensional_on_the_neutral_axis() {
        val t = lut(5, FilmTableDescriptor.Interpolation.TETRAHEDRAL) { r, g, b -> doubleArrayOf(r * r + 2 * g * (1 - b), g, b) }
        val code = 0.3
        val i = (code * 4).toInt()
        val f = code * 4 - i
        val got = t.tetrahedral(code, code, code)
        for (c in 0..2) {
            val want = (1 - f) * t.node(i, i, i, c) + f * t.node(i + 1, i + 1, i + 1, c)
            assertEquals(want, got[c], 1e-12)
        }
    }

    @Test
    fun sample_applies_the_shaper_and_clamps_out_of_domain_input() {
        val t = lut(5, FilmTableDescriptor.Interpolation.TETRAHEDRAL, affine)
        val x = 0.18
        val c = FilmShaper.encode(di, x)
        val want = affine(c, c, c)
        val got = t.sample(x, x, x)
        for (k in 0..2) assertEquals(want[k], got[k], 1e-6)
        val low = t.sample(-1.0, -0.5, Double.NaN)
        for (k in 0..2) assertEquals(t.node(0, 0, 0, k).toDouble(), low[k], 0.0)
        val high = t.sample(500.0, 1e6, 101.0)
        for (k in 0..2) assertEquals(t.node(4, 4, 4, k).toDouble(), high[k], 1e-12)
    }

    @Test
    fun float_views_match_the_nodes() {
        val t = lut(3, FilmTableDescriptor.Interpolation.TRILINEAR, affine)
        val f = t.toFloatArray()
        assertEquals(27 * 3, f.size)
        // entry (r=2, g=1, b=0) at ((0*3)+1)*3+2 = 5 → floats 15..17
        assertEquals(t.node(2, 1, 0, 0), f[15])
        assertEquals(t.node(2, 1, 0, 2), f[17])
        assertEquals(0.625f, f[15]) // 0.5 * r(1.0) + 0.25 * g(0.5)
    }
}
