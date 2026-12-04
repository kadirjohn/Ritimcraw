package com.ritim.ritimcraw.film

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * One decoded film table of a pack (WP 6.2): an N^3 RGB float16 3D LUT.
 *
 * Layout: entry (r, g, b) at `((b * N) + g) * N + r` (red fastest, the .cube
 * order), node i at shaper code i / (N - 1). The STORED values are in
 * [FilmTableDescriptor.valueEncoding]; LOG2 tables must be interpolated in
 * the stored domain and decoded (exp2) afterwards — that is what [sample]
 * does and what the 6.3 GPU stage must do.
 *
 * GPU handoff (6.3): [halfBuffer] is a direct native-order buffer of the raw
 * half bits, uploadable as a GL_RGB16F 3D texture without conversion;
 * sample it with [FilmTableDescriptor.interpolation] (tetrahedral via
 * texelFetch — hardware LINEAR filtering is trilinear and was measured to
 * need a larger table, docs/FILM_PACK_FORMAT.md).
 */
class FilmLut3D internal constructor(
    val descriptor: FilmTableDescriptor,
    private val half: ShortArray,
) {
    val size: Int get() = descriptor.size

    init {
        require(half.size.toLong() * 2 == descriptor.rawLength) { "table ${descriptor.id}: ${half.size} halves" }
    }

    /** A copy of the raw float16 bits, table order, RGB interleaved. */
    fun halfBits(): ShortArray = half.copyOf()

    /** Stored (still encoded) values as floats, table order, RGB interleaved: N^3 * 3. */
    fun toFloatArray(): FloatArray = FloatArray(half.size) { Half16.toFloat(half[it].toInt()) }

    /** The raw half bits in a direct, native-order buffer (GPU upload, RGB16F). */
    fun halfBuffer(): ByteBuffer {
        val bb = ByteBuffer.allocateDirect(half.size * 2).order(ByteOrder.nativeOrder())
        bb.asShortBuffer().put(half)
        return bb
    }

    /** The stored value of channel [c] at node (r, g, b). */
    fun node(r: Int, g: Int, b: Int, c: Int): Float = Half16.toFloat(half[((b * size + g) * size + r) * 3 + c].toInt())

    /**
     * CPU reference lookup: DWG scene-linear [r] [g] [b] → shaper → interpolation →
     * value decode → DWG linear output. Codes outside [0, 1] (negative or
     * very bright input) clamp to the table edge.
     */
    fun sample(r: Double, g: Double, b: Double): DoubleArray {
        val sh = descriptor.shaper
        val out = when (descriptor.interpolation) {
            FilmTableDescriptor.Interpolation.TETRAHEDRAL ->
                tetrahedral(FilmShaper.encode(sh, r), FilmShaper.encode(sh, g), FilmShaper.encode(sh, b))
            FilmTableDescriptor.Interpolation.TRILINEAR ->
                trilinear(FilmShaper.encode(sh, r), FilmShaper.encode(sh, g), FilmShaper.encode(sh, b))
        }
        if (descriptor.valueEncoding == FilmTableDescriptor.ValueEncoding.LOG2) {
            for (i in 0..2) out[i] = Math.pow(2.0, out[i])
        }
        return out
    }

    private fun axisIndex(c: Double): Int = when {
        !(c > 0.0) -> 0
        c >= 1.0 -> size - 2
        else -> minOf((c * (size - 1)).toInt(), size - 2)
    }

    private fun axisFrac(c: Double, i: Int): Double = when {
        !(c > 0.0) -> 0.0
        c >= 1.0 -> 1.0
        else -> c * (size - 1) - i
    }

    private fun v(r: Int, g: Int, b: Int, c: Int): Double = node(r, g, b, c).toDouble()

    internal fun trilinear(cr: Double, cg: Double, cb: Double): DoubleArray {
        val ri = axisIndex(cr); val gi = axisIndex(cg); val bi = axisIndex(cb)
        val rf = axisFrac(cr, ri); val gf = axisFrac(cg, gi); val bf = axisFrac(cb, bi)
        val out = DoubleArray(3)
        for (db in 0..1) for (dg in 0..1) for (dr in 0..1) {
            val w = (if (dr == 0) 1 - rf else rf) * (if (dg == 0) 1 - gf else gf) * (if (db == 0) 1 - bf else bf)
            if (w == 0.0) continue
            for (c in 0..2) out[c] += w * v(ri + dr, gi + dg, bi + db, c)
        }
        return out
    }

    internal fun tetrahedral(cr: Double, cg: Double, cb: Double): DoubleArray {
        val ri = axisIndex(cr); val gi = axisIndex(cg); val bi = axisIndex(cb)
        val fr = axisFrac(cr, ri); val fg = axisFrac(cg, gi); val fb = axisFrac(cb, bi)
        // The two middle vertices (as offsets) and the four weights, by the order of the fractions.
        val a: IntArray; val m: IntArray; val w0: Double; val w1: Double; val w2: Double; val w3: Double
        when {
            fr >= fg && fg >= fb -> { a = intArrayOf(1, 0, 0); m = intArrayOf(1, 1, 0); w0 = 1 - fr; w1 = fr - fg; w2 = fg - fb; w3 = fb }
            fr >= fb && fb >= fg -> { a = intArrayOf(1, 0, 0); m = intArrayOf(1, 0, 1); w0 = 1 - fr; w1 = fr - fb; w2 = fb - fg; w3 = fg }
            fb >= fr && fr >= fg -> { a = intArrayOf(0, 0, 1); m = intArrayOf(1, 0, 1); w0 = 1 - fb; w1 = fb - fr; w2 = fr - fg; w3 = fg }
            fg >= fr && fr >= fb -> { a = intArrayOf(0, 1, 0); m = intArrayOf(1, 1, 0); w0 = 1 - fg; w1 = fg - fr; w2 = fr - fb; w3 = fb }
            fg >= fb && fb >= fr -> { a = intArrayOf(0, 1, 0); m = intArrayOf(0, 1, 1); w0 = 1 - fg; w1 = fg - fb; w2 = fb - fr; w3 = fr }
            else -> { a = intArrayOf(0, 0, 1); m = intArrayOf(0, 1, 1); w0 = 1 - fb; w1 = fb - fg; w2 = fg - fr; w3 = fr }
        }
        val out = DoubleArray(3)
        for (c in 0..2) {
            out[c] = w0 * v(ri, gi, bi, c) +
                w1 * v(ri + a[0], gi + a[1], bi + a[2], c) +
                w2 * v(ri + m[0], gi + m[1], bi + m[2], c) +
                w3 * v(ri + 1, gi + 1, bi + 1, c)
        }
        return out
    }
}

/**
 * The table input shaper (format v1: DaVinci Intermediate only).
 * DWG scene-linear → lookup code; constants from the published curve
 * (identical to tools/film-ref/filmref/shaper.py).
 */
object FilmShaper {
    private const val A = 0.0075
    private const val B = 7.0
    private const val C = 0.07329248
    private const val M = 10.44426855
    private const val LIN_CUT = 0.00262409
    private const val LOG_CUT = 0.02740668
    private val LN2 = Math.log(2.0)

    fun encode(kind: FilmTableDescriptor.Shaper, x: Double): Double = when (kind) {
        FilmTableDescriptor.Shaper.DAVINCI_INTERMEDIATE ->
            if (x <= LIN_CUT) x * M else (Math.log(x + A) / LN2 + B) * C
    }

    fun decode(kind: FilmTableDescriptor.Shaper, c: Double): Double = when (kind) {
        FilmTableDescriptor.Shaper.DAVINCI_INTERMEDIATE ->
            if (c <= LOG_CUT) c / M else Math.pow(2.0, c / C - B) - A
    }
}

/** IEEE 754 binary16 ⇄ float (JVM-testable; android.util.Half is not available in unit tests). */
object Half16 {
    fun toFloat(bits: Int): Float {
        val h = bits and 0xFFFF
        val sign = (h ushr 15) and 1
        val exp = (h ushr 10) and 0x1F
        val mant = h and 0x3FF
        val out = when (exp) {
            0 -> if (mant == 0) 0f else Math.scalb(mant.toFloat(), -24) // subnormal: mant * 2^-24
            0x1F -> if (mant == 0) Float.POSITIVE_INFINITY else Float.NaN
            else -> Float.fromBits(((exp - 15 + 127) shl 23) or (mant shl 13))
        }
        return if (sign == 1) -out else out
    }

    /** Round-to-nearest-even float → half bits (overflow → ±Inf, NaN kept). */
    fun fromFloat(f: Float): Short {
        val x = f.toRawBits()
        val sign = (x ushr 16) and 0x8000
        val absBits = x and 0x7FFFFFFF
        if (absBits >= 0x7F800000) { // Inf / NaN
            return (sign or 0x7C00 or (if (absBits > 0x7F800000) 0x200 else 0)).toShort()
        }
        if (absBits >= 0x477FF000) return (sign or 0x7C00).toShort() // rounds to >= 65520 → Inf
        if (absBits < 0x38800000) { // below the smallest normal half: subnormal or zero
            val v = Float.fromBits(absBits) * (1 shl 24).toFloat() // in units of 2^-24
            val r = Math.rint(v.toDouble()).toInt() // ties to even
            return (sign or r).toShort()
        }
        val exp = (absBits ushr 23) - 127 + 15
        val mant = absBits and 0x7FFFFF
        var h = (exp shl 10) or (mant ushr 13)
        val rest = mant and 0x1FFF
        if (rest > 0x1000 || (rest == 0x1000 && (h and 1) == 1)) h += 1 // carry may roll into the exponent: correct
        return (sign or h).toShort()
    }
}
