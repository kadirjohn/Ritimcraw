package com.ritim.ritimcraw.engine

import android.util.Log
import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.color.SourceMatrix
import com.ritim.ritimcraw.data.color.SourcePrimaries
import com.ritim.ritimcraw.data.color.SourceProfile
import com.ritim.ritimcraw.data.color.SourceRange
import com.ritim.ritimcraw.data.color.SourceTransfer
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E0b-2 parity: the GPU YUV pass (gles/EncodedYuvPass) against the CPU oracle, rawedit::developEncoded
 * reached through NativeEncodedDeveloper, over synthetic 8-bit NV12 and P010 frames that cover the whole
 * code range (out-of-legal codes too) with padded row strides, every matrix / range / transfer /
 * primaries the EncodedColorSpec can express, and the WB/exposure gains. The bound is the grade sweep's:
 * at most 1 LSB and at most 0.01% of samples off by one. The frame is neutral past stage 1 (no denoise,
 * detail, tonemap or LUT), so the two arms run the identical stages.
 */
class EncodedYuvPassParityTest {

    private class Fixture(
        val w: Int, val h: Int, val bits: Int,
        val y: ByteArray, val c: ByteArray, val stride: Int, val uvStride: Int,
    )

    private fun fixture(w: Int, h: Int, bits: Int, seed: Int): Fixture {
        val wide = bits > 8
        val bps = if (wide) 2 else 1
        val cw = (w + 1) / 2
        val ch = (h + 1) / 2
        val stride = w * bps + 64          // padded rows: the stride handling is part of the test
        val uvStride = cw * 2 * bps + 64
        val y = ByteArray(stride * h)
        val c = ByteArray(uvStride * ch)
        var x = seed
        fun next(): Int { x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5); return x and 0x7FFFFFFF }
        val max = (1 shl bits) - 1
        fun put(buf: ByteArray, at: Int, code: Int) {
            if (wide) {
                val word = code shl (16 - bits)
                buf[at] = (word and 0xFF).toByte(); buf[at + 1] = ((word ushr 8) and 0xFF).toByte()
            } else buf[at] = code.toByte()
        }
        for (row in 0 until h) for (col in 0 until w) {
            // a diagonal ramp over the full code range plus noise, with occasional extreme codes
            val base = ((row + col) * max / (w + h)) + (next() % 17) - 8
            val code = when (next() % 61) { 0 -> 0; 1 -> max; else -> base.coerceIn(0, max) }
            put(y, row * stride + col * bps, code)
        }
        for (row in 0 until ch) for (col in 0 until cw) {
            val at = row * uvStride + col * 2 * bps
            put(c, at, (next() % (max + 1)))
            put(c, at + bps, (next() % (max + 1)))
        }
        return Fixture(w, h, bits, y, c, stride, uvStride)
    }

    private class Case(
        val name: String, val bits: Int, val full: Boolean,
        val matrix: SourceMatrix, val transfer: SourceTransfer, val primaries: SourcePrimaries,
        val ev: Float = 0f, val tempK: Float = 5600f, val tint: Float = 0f,
        /** The PQ input look carries its own AgX-class bound: see [PQ_MISMATCH_BOUND_PCT]. */
        val pq: Boolean = false,
    )

    private companion object {
        /**
         * The mismatch bound for the AgX chain cases ONLY (owner decision 2026-11-25), every other case
         * keeps 0.01% — the PQ input case alone carries its own AgX-class twin,
         * [PQ_MISMATCH_BOUND_PCT] below. All bounds are at most 1 LSB. Why it exists: the AgX GPU
         * shader is a verbatim transcription of the CPU stage, but each channel runs log2 and two
         * pow() calls, and the hardware and std:: implementations of those differ in the last bit,
         * so a rare sample lands on the other side of an 8-bit rounding boundary. Measured on the
         * noise fixture: AgX alone 0.0255%, AgX with exposure and tint 0.0301% (all exactly 1 LSB);
         * ACES, which has no transcendental, is 0. The owner accepted about 0.03%; 0.035% leaves
         * room for the 0.0301% observed here.
         */
        const val AGX_MISMATCH_BOUND_PCT = 0.035
        /**
         * The PQ input look (transfer 8, BUG-03) carries the AgX-class bound: the EOTF inverse runs
         * two pow() calls per channel (exponents 32/2523 ≈ 0.013 and 16384/2610 ≈ 6.28) whose
         * last-bit hardware-vs-std:: differences land a rare sample on the other side of an 8-bit
         * rounding boundary — the same transcendental class the owner accepted for AgX on
         * 2026-11-25 (0.035). Owner decision 2026-11-29 #1: the strict bound's AgX-class sibling
         * at 0.03. Device-measured 2026-11-29: every sample is EXACTLY 1 LSB (over1 = 0.0000%),
         * mismatch 0.0266% < 0.03.
         */
        const val PQ_MISMATCH_BOUND_PCT = 0.03
        const val STRICT_MISMATCH_BOUND_PCT = 0.01
    }

    private val cases = listOf(
        Case("8-bit limited 709 Rec709 709", 8, false, SourceMatrix.BT709, SourceTransfer.Rec709OETF, SourcePrimaries.BT709),
        Case("8-bit full 601 sRGB 709", 8, true, SourceMatrix.BT601, SourceTransfer.Srgb, SourcePrimaries.BT709),
        Case("8-bit limited 709 MiLog 709", 8, false, SourceMatrix.BT709, SourceTransfer.MiLog, SourcePrimaries.BT709),
        Case("8-bit limited 2020 Linear 2020", 8, false, SourceMatrix.BT2020, SourceTransfer.Linear, SourcePrimaries.BT2020),
        Case("10-bit full 2020 MiLog 2020 (the owner's Mi-Log clip)", 10, true, SourceMatrix.BT2020, SourceTransfer.MiLog, SourcePrimaries.BT2020),
        Case("10-bit limited 2020 Rec709 2020", 10, false, SourceMatrix.BT2020, SourceTransfer.Rec709OETF, SourcePrimaries.BT2020),
        Case("10-bit limited 709 Linear 709", 10, false, SourceMatrix.BT709, SourceTransfer.Linear, SourcePrimaries.BT709),
        Case("10-bit full 2020 MiLog 2020 +1EV warm tint", 10, true, SourceMatrix.BT2020, SourceTransfer.MiLog, SourcePrimaries.BT2020,
            ev = 1f, tempK = 6400f, tint = 12f),
        Case("8-bit limited 709 sRGB 709 -0.5EV cool", 8, false, SourceMatrix.BT709, SourceTransfer.Srgb, SourcePrimaries.BT709,
            ev = -0.5f, tempK = 4800f, tint = -9f),
        // F-03 Group 1 (night 2026-11-29): the two phone-log curves'
        // encoded entrances — the GLSL twins of samsungLogToLinear /
        // appleLog2ToLinear vs the CPU oracle. Both curves are pure
        // pow()/sqrt() piecewise math (the same transcendental class the
        // MiLog leg already carries), so the strict 0.01% bound holds.
        Case("10-bit full 2020 SamsungLog 2020 (Galaxy Log clip)", 10, true, SourceMatrix.BT2020, SourceTransfer.SamsungLog, SourcePrimaries.BT2020),
        Case("10-bit full 2020 AppleLog2 AppleWideGamut (Apple Log 2 ProRes clip)", 10, true, SourceMatrix.BT2020, SourceTransfer.AppleLog2, SourcePrimaries.AppleWideGamut),
        Case("8-bit limited 709 SamsungLog 709 +0.5EV warm", 8, false, SourceMatrix.BT709, SourceTransfer.SamsungLog, SourcePrimaries.BT709,
            ev = 0.5f, tempK = 6200f, tint = 8f),
        // S1.5 (night 2026-11-29): the BUG-03 BT.2100 HDR inputs — the GLSL
        // twins of pqDecodeNits (ST.2084 EOTF inverse, the 1.0 = 203 nit
        // reference-white scale) and hlgDecodeScene (the ARIB STD-B67 inverse
        // OETF, scene light, no OOTF on decode) vs the CPU oracle.
        // PQ/HLG clips carry BT.2020 primaries (the BUG-03 entrance's natural
        // pairing — see EncodedColorSpec.fromMediaFormat's ST2084/HLG arms).
        // The Pq case carries the PQ bound (PQ_MISMATCH_BOUND_PCT, the AgX
        // class's twin, owner decision 2026-11-29 #1): its EOTF inverse runs
        // two pow() calls per channel, so a rare sample rides an 8-bit
        // rounding boundary — the Hlg case (one exp, no far-range pow pair)
        // keeps the strict bound.
        Case("10-bit full 2020 Pq 2020 (HDR10 clip)", 10, true, SourceMatrix.BT2020, SourceTransfer.Pq, SourcePrimaries.BT2020, pq = true),
        Case("10-bit full 2020 Hlg 2020 (HLG clip)", 10, true, SourceMatrix.BT2020, SourceTransfer.Hlg, SourcePrimaries.BT2020),
        // (2026-12-05 fix) GLSL vs CPU oracle parity for Insta360 I-Log (10)
        // and GoPro GP-Log2 (11) — ensures EncodedYuvPass stays in lockstep
        // with core/src/Transfer.cpp and jni_bridge.cpp.
        Case("10-bit full 2020 InstaLog 2020 (Insta360 I-Log clip)", 10, true, SourceMatrix.BT2020, SourceTransfer.InstaLog, SourcePrimaries.BT2020),
        Case("10-bit full 2020 GpLog2 2020 (GoPro GP-Log2 clip)", 10, true, SourceMatrix.BT2020, SourceTransfer.GpLog2, SourcePrimaries.BT2020),
    )

    @Test
    fun the_gpu_pass_matches_the_cpu_oracle() {
        val lines = ArrayList<String>()
        val failures = ArrayList<String>()
        var worst = 0
        var worstPct = 0.0
        for ((i, k) in cases.withIndex()) {
            val f = fixture(320, 180, k.bits, 0x1234 + 77 * i)
            val spec = EncodedColorSpec(
                profile = SourceProfile(
                    primaries = k.primaries, transfer = k.transfer, matrix = k.matrix,
                    range = if (k.full) SourceRange.Full else SourceRange.Limited, bitDepth = k.bits,
                    primariesProvenance = null, transferProvenance = null, matrixProvenance = null,
                    rangeProvenance = null, bitDepthProvenance = null,
                ),
                declaredBitDepth = k.bits,
            )
            val grade = GradeK().copy(exposureEv = k.ev, tempK = k.tempK, tint = k.tint)
            val frame = YuvFrameK(f.w, f.h, true, f.y, f.c, ByteArray(0), f.stride, f.uvStride, k.bits)
            val cpu = NativeEncodedDeveloper.develop(frame, spec, 0, grade, null, null)
            assertNotNull("${k.name}: the CPU oracle returned null", cpu)
            val gpu = NativeSource.jniEncodedYuvPassHeadless(
                f.y, f.c, f.w, f.h, f.stride, f.uvStride, k.bits, k.full,
                spec.nativeMatrix, spec.nativeTransfer, spec.nativePrimaries, k.ev, k.tempK, k.tint, 1,
            )
            assertNotNull("${k.name}: the GPU pass returned null (${NativeSource.jniEncodedYuvPassLastDetail()})", gpu)
            val n = f.w * f.h
            val stats = GradeParitySweep.compare(
                GradeParitySweep.argbBytes(gpu!!.copyOfRange(2, 2 + n)),
                GradeParitySweep.argbBytes(cpu!!.copyOfRange(2, 2 + n)),
            )
            val line = String.format(
                java.util.Locale.ROOT, "%s: maxDiffLsb=%d mismatch=%.4f%% over1=%.4f%%",
                k.name, stats.maxDiffLsb, stats.mismatchPct, stats.over1Pct,
            )
            Log.i("ritim-parity", "e0b-yuv-pass $line")
            lines += line
            if (stats.maxDiffLsb > worst) worst = stats.maxDiffLsb
            if (stats.mismatchPct > worstPct) worstPct = stats.mismatchPct
            // The Pq case alone carries the AgX-class twin bound (owner decision
            // 2026-11-29 #1); every other case keeps the strict 0.01%.
            val bound = if (k.pq) PQ_MISMATCH_BOUND_PCT else STRICT_MISMATCH_BOUND_PCT
            if (stats.mismatchPct > bound) failures += "${k.name}: ${stats.mismatchPct}% > $bound%"
        }
        assertTrue(
            "GPU YUV pass vs CPU oracle: worst maxDiffLsb=$worst mismatch=$worstPct%, over-bound cases=$failures\n" + lines.joinToString("\n"),
            worst <= 1 && failures.isEmpty(),
        )
    }

    // ---- E0b-4a: reduce first, then process ----

    /** The code value (8-bit byte, or the top ten bits of a little-endian P010 word) at a byte offset. */
    private fun code(buf: ByteArray, at: Int, bits: Int): Int =
        if (bits > 8) (((buf[at].toInt() and 0xFF) or ((buf[at + 1].toInt() and 0xFF) shl 8)) ushr (16 - bits))
        else buf[at].toInt() and 0xFF

    private fun putCode(buf: ByteArray, at: Int, code: Int, bits: Int) {
        if (bits > 8) {
            val word = code shl (16 - bits)
            buf[at] = (word and 0xFF).toByte(); buf[at + 1] = ((word ushr 8) and 0xFF).toByte()
        } else buf[at] = code.toByte()
    }

    /**
     * The CPU reference of the reduce stage: Y = rounded mean (half up) of each N x N luma block, CbCr =
     * rounded mean of each N x N chroma block of the 2x2 pixel group, edge blocks over what exists. It
     * returns a legal 4:2:0 frame of ceil(w/N) x ceil(h/N), the CPU oracle's input shape, with natural strides.
     */
    private fun reduceFrame(f: Fixture, n: Int): Fixture {
        val bps = if (f.bits > 8) 2 else 1
        val cw = (f.w + 1) / 2
        val ch = (f.h + 1) / 2
        val ow = (f.w + n - 1) / n
        val oh = (f.h + n - 1) / n
        val ocw = (ow + 1) / 2
        val och = (oh + 1) / 2
        val y = ByteArray(ow * bps * oh)
        val c = ByteArray(ocw * 2 * bps * och)
        fun mean(sum: Long, cnt: Int) = ((2 * sum + cnt) / (2 * cnt)).toInt()
        for (oy in 0 until oh) for (ox in 0 until ow) {
            var sum = 0L; var cnt = 0
            for (j in 0 until n) for (i in 0 until n) {
                val sx = ox * n + i; val sy = oy * n + j
                if (sx < f.w && sy < f.h) { sum += code(f.y, sy * f.stride + sx * bps, f.bits); cnt++ }
            }
            putCode(y, (oy * ow + ox) * bps, mean(sum, cnt), f.bits)
        }
        for (cy in 0 until och) for (cx in 0 until ocw) {
            var su = 0L; var sv = 0L; var cnt = 0
            for (j in 0 until n) for (i in 0 until n) {
                val sx = cx * n + i; val sy = cy * n + j
                if (sx < cw && sy < ch) {
                    val at = sy * f.uvStride + sx * 2 * bps
                    su += code(f.c, at, f.bits); sv += code(f.c, at + bps, f.bits); cnt++
                }
            }
            val at = (cy * ocw + cx) * 2 * bps
            putCode(c, at, mean(su, cnt), f.bits); putCode(c, at + bps, mean(sv, cnt), f.bits)
        }
        return Fixture(ow, oh, f.bits, y, c, ow * bps, ocw * 2 * bps)
    }

    @Test
    fun the_reduce_first_pass_matches_the_cpu_oracle_on_the_reduced_frame() {
        val picks = listOf(
            cases[2] to 2, cases[2] to 3,   // 8-bit limited 709 MiLog
            cases[4] to 2, cases[4] to 3,   // the owner's Mi-Log profile, 10-bit P010
            cases[5] to 5,                  // 10-bit limited, a larger factor with partial edge blocks
        )
        val lines = ArrayList<String>()
        var worst = 0
        var worstPct = 0.0
        for ((k, n) in picks) {
            val f = fixture(321, 181, k.bits, 0x5151 + 31 * n)   // odd sizes: partial blocks and a half chroma column/row
            val small = reduceFrame(f, n)
            val spec = EncodedColorSpec(
                profile = SourceProfile(
                    primaries = k.primaries, transfer = k.transfer, matrix = k.matrix,
                    range = if (k.full) SourceRange.Full else SourceRange.Limited, bitDepth = k.bits,
                    primariesProvenance = null, transferProvenance = null, matrixProvenance = null,
                    rangeProvenance = null, bitDepthProvenance = null,
                ),
                declaredBitDepth = k.bits,
            )
            val frame = YuvFrameK(small.w, small.h, true, small.y, small.c, ByteArray(0), small.stride, small.uvStride, k.bits)
            val cpu = NativeEncodedDeveloper.develop(frame, spec, 0, GradeK(), null, null)
            assertNotNull("${k.name} N=$n: the CPU oracle returned null", cpu)
            val gpu = NativeSource.jniEncodedYuvPassHeadless(
                f.y, f.c, f.w, f.h, f.stride, f.uvStride, k.bits, k.full,
                spec.nativeMatrix, spec.nativeTransfer, spec.nativePrimaries, 0f, 5600f, 0f, n,
            )
            assertNotNull("${k.name} N=$n: the GPU pass returned null (${NativeSource.jniEncodedYuvPassLastDetail()})", gpu)
            assertTrue("${k.name} N=$n: dims ${gpu!![0]}x${gpu[1]} vs ${small.w}x${small.h}", gpu[0] == small.w && gpu[1] == small.h)
            val cnt = small.w * small.h
            val stats = GradeParitySweep.compare(
                GradeParitySweep.argbBytes(gpu.copyOfRange(2, 2 + cnt)),
                GradeParitySweep.argbBytes(cpu!!.copyOfRange(2, 2 + cnt)),
            )
            val line = String.format(java.util.Locale.ROOT, "%s reduce=%d -> %dx%d: maxDiffLsb=%d mismatch=%.4f%%",
                k.name, n, small.w, small.h, stats.maxDiffLsb, stats.mismatchPct)
            Log.i("ritim-parity", "e0b-yuv-reduce $line")
            lines += line
            if (stats.maxDiffLsb > worst) worst = stats.maxDiffLsb
            if (stats.mismatchPct > worstPct) worstPct = stats.mismatchPct
        }
        assertTrue(
            "reduce-first GPU pass vs CPU oracle: worst maxDiffLsb=$worst mismatch=$worstPct%\n" + lines.joinToString("\n"),
            worst <= 1 && worstPct <= 0.01,
        )
    }

    /** Per-frame GPU-side cost of the reduce-first pass on real-sized frames (diagnostic, logs only). */
    @Test
    fun bench_the_reduce_first_pass_at_4k_and_8k() {
        fun planes(w: Int, h: Int, bits: Int): Triple<ByteArray, ByteArray, IntArray> {
            val bps = if (bits > 8) 2 else 1
            val stride = w * bps
            val uvStride = ((w + 1) / 2) * 2 * bps
            val rnd = java.util.Random(7)
            val y = ByteArray(stride * h).also { rnd.nextBytes(it) }
            val c = ByteArray(uvStride * ((h + 1) / 2)).also { rnd.nextBytes(it) }
            return Triple(y, c, intArrayOf(stride, uvStride))
        }
        val runs = listOf(
            Triple("4K P010 10-bit (Mi-Log 60p clip)", Triple(3840, 2160, 10), 3),
            Triple("8K NV12 8-bit", Triple(7680, 4320, 8), 6),
        )
        for ((name, dims, n) in runs) {
            val (w, h, bits) = dims
            val (y, c, st) = planes(w, h, bits)
            val r = NativeSource.jniEncodedYuvPassBench(y, c, w, h, st[0], st[1], bits, bits == 10, if (bits == 10) 2 else 1, if (bits == 10) 0 else 1, if (bits == 10) 1 else 0, n, 60)
            assertNotNull("$name: bench returned null (${NativeSource.jniEncodedYuvPassLastDetail()})", r)
            Log.i("ritim-parity", String.format(java.util.Locale.ROOT,
                "e0b-yuv-bench %s %dx%d reduce=%d -> %dx%d: upload %.2f ms + draw %.2f ms per frame",
                name, w, h, n, (w + n - 1) / n, (h + n - 1) / n, r!![0], r[1]))
        }
    }

    // ---- E0b-4b: the whole develop chain on an encoded frame, through the develop session ----

    private class ChainCase(val name: String, val caseIndex: Int, val reduce: Int, val grade: GradeK) {
        /** The AgX looks (tonemap 2-5) carry their own, separate, owner-accepted bound: see [AGX_MISMATCH_BOUND_PCT]. */
        val isAgx: Boolean get() = grade.tonemap in 2..5
    }

    @Test
    fun the_whole_chain_on_an_encoded_frame_matches_the_cpu_oracle() {
        val chain = listOf(
            ChainCase("Mi-Log P010, neutral chain", 4, 2, GradeK()),
            ChainCase("Mi-Log P010, sharpness + detail", 4, 2, GradeK().copy(sharpness = 40f, detail = 30f)),
            ChainCase("Mi-Log P010, luma + chroma denoise", 4, 2, GradeK().copy(noiseReduction = 40f, chromaDenoise = 50f)),
            ChainCase("8-bit sRGB, AgX tonemap + exposure + warm tint", 8, 2,
                GradeK().copy(tonemap = 2, exposureEv = 0.5f, tempK = 6200f, tint = 8f)),
            // Single-variable splits of the case above (which sat at 0.030% against the 0.01% bound):
            ChainCase("8-bit sRGB, AgX tonemap only", 8, 2, GradeK().copy(tonemap = 2)),
            ChainCase("8-bit sRGB, ACES tonemap only", 8, 2, GradeK().copy(tonemap = 1)),
            ChainCase("8-bit sRGB, exposure + warm tint only", 8, 2, GradeK().copy(exposureEv = 0.5f, tempK = 6200f, tint = 8f)),
            ChainCase("Mi-Log P010, everything at once", 4, 3,
                GradeK().copy(noiseReduction = 30f, chromaDenoise = 40f, sharpness = 25f, detail = 20f,
                    tonemap = 1, exposureEv = -0.3f, tempK = 5200f, tint = -6f)),
            // The EXPORT shape (E0b-3): full size, no reduction. Appended LAST: the fixture seed follows the case
            // index, and inserting earlier would change every later case's noise (and its AgX number).
            ChainCase("Mi-Log P010, full size (export shape)", 4, 1, GradeK().copy(exposureEv = 0.4f, sharpness = 15f)),
            ChainCase("8-bit sRGB, full size (export shape)", 8, 1, GradeK().copy(exposureEv = -0.3f, noiseReduction = 20f)),
        )
        val session = com.ritim.ritimcraw.export.NativeGpuDevelop.openSession()
        assertTrue("the develop session did not open", session > 0)
        try {
            val lines = ArrayList<String>()
            var worst = 0
            val failures = ArrayList<String>()
            for ((i, k) in chain.withIndex()) {
                val base = cases[k.caseIndex]
                val f = fixture(320, 180, base.bits, 0x7A7A + 13 * i)
                val small = reduceFrame(f, k.reduce)
                val spec = EncodedColorSpec(
                    profile = SourceProfile(
                        primaries = base.primaries, transfer = base.transfer, matrix = base.matrix,
                        range = if (base.full) SourceRange.Full else SourceRange.Limited, bitDepth = base.bits,
                        primariesProvenance = null, transferProvenance = null, matrixProvenance = null,
                        rangeProvenance = null, bitDepthProvenance = null,
                    ),
                    declaredBitDepth = base.bits,
                )
                val frame = YuvFrameK(small.w, small.h, true, small.y, small.c, ByteArray(0), small.stride, small.uvStride, base.bits)
                val cpu = NativeEncodedDeveloper.develop(frame, spec, 0, k.grade, null, null)
                assertNotNull("${k.name}: the CPU oracle returned null", cpu)
                val gpu = NativeSource.jniDevelopSessionRenderYuvParcel(
                    session, f.y, f.c, f.w, f.h, f.stride, f.uvStride, base.bits, base.full,
                    spec.nativeMatrix, spec.nativeTransfer, spec.nativePrimaries, k.reduce,
                    GradeParcel.encode(k.grade),
                )
                assertNotNull("${k.name}: the chain returned null (${NativeSource.previewLastError()})", gpu)
                val n = small.w * small.h
                assertTrue("${k.name}: ${gpu!!.size} bytes for ${small.w}x${small.h}", gpu.size == n * 3)
                val stats = GradeParitySweep.compare(gpu, GradeParitySweep.argbBytes(cpu!!.copyOfRange(2, 2 + n)))
                val line = String.format(java.util.Locale.ROOT, "%s (%dx%d): maxDiffLsb=%d mismatch=%.4f%% over1=%.4f%%",
                    k.name, small.w, small.h, stats.maxDiffLsb, stats.mismatchPct, stats.over1Pct)
                Log.i("ritim-parity", "e0b-chain $line")
                lines += line
                if (stats.maxDiffLsb > worst) worst = stats.maxDiffLsb
                val bound = if (k.isAgx) AGX_MISMATCH_BOUND_PCT else STRICT_MISMATCH_BOUND_PCT
                if (stats.mismatchPct > bound) failures += "${k.name}: ${stats.mismatchPct}% > $bound%"
            }
            assertTrue(
                "encoded chain GPU vs CPU oracle: worst maxDiffLsb=$worst, over-bound cases=$failures\n" + lines.joinToString("\n"),
                worst <= 1 && failures.isEmpty(),
            )
        } finally {
            NativeSource.jniDevelopSessionClose(session)
        }
    }

    // ---- the LUT stage on an encoded frame (encoded GPU door, owner request 2026-11-24) ----

    /** A 17^3 .cube that is clearly not the identity: a gamma lift mixed with a channel rotation. */
    private fun writeTestCube(): java.io.File {
        val n = 17
        val sb = StringBuilder("TITLE \"encoded-parity\"\nLUT_3D_SIZE $n\n")
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            val rf = r / (n - 1f); val gf = g / (n - 1f); val bf = b / (n - 1f)
            val lift = { v: Float -> Math.pow(v.toDouble(), 0.85).toFloat() }
            val outR = 0.8f * lift(rf) + 0.2f * gf
            val outG = 0.8f * lift(gf) + 0.2f * bf
            val outB = 0.8f * lift(bf) + 0.2f * rf
            sb.append(String.format(java.util.Locale.ROOT, "%.6f %.6f %.6f\n", outR, outG, outB))
        }
        val f = java.io.File(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "encoded-parity.cube")
        f.writeText(sb.toString())
        return f
    }

    @Test
    fun a_lut_on_an_encoded_frame_matches_the_cpu_oracle() {
        val cube = writeTestCube()
        val session = com.ritim.ritimcraw.export.NativeGpuDevelop.openSession()
        assertTrue("the develop session did not open", session > 0)
        try {
            val lines = ArrayList<String>()
            var worst = 0
            val failures = ArrayList<String>()
            for ((i, caseIndex) in intArrayOf(4, 8).withIndex()) {
                val base = cases[caseIndex]
                val f = fixture(320, 180, base.bits, 0x5151 + 17 * i)
                val reduce = 2
                val small = reduceFrame(f, reduce)
                val spec = EncodedColorSpec(
                    profile = SourceProfile(
                        primaries = base.primaries, transfer = base.transfer, matrix = base.matrix,
                        range = if (base.full) SourceRange.Full else SourceRange.Limited, bitDepth = base.bits,
                        primariesProvenance = null, transferProvenance = null, matrixProvenance = null,
                        rangeProvenance = null, bitDepthProvenance = null,
                    ),
                    declaredBitDepth = base.bits,
                )
                val grade = GradeK().copy(lutStrength = 100f)
                val frame = YuvFrameK(small.w, small.h, true, small.y, small.c, ByteArray(0), small.stride, small.uvStride, base.bits)
                val cpu = NativeEncodedDeveloper.develop(frame, spec, 0, grade, cube.path, null)
                assertNotNull("case $caseIndex: the CPU oracle returned null", cpu)
                val gpu = NativeSource.jniDevelopSessionRenderYuvParcel(
                    session, f.y, f.c, f.w, f.h, f.stride, f.uvStride, base.bits, base.full,
                    spec.nativeMatrix, spec.nativeTransfer, spec.nativePrimaries, reduce,
                    GradeParcel.encode(grade), cube.path, 1.0f,
                )
                assertNotNull("case $caseIndex: the chain returned null (${NativeSource.previewLastError()})", gpu)
                val n = small.w * small.h
                val stats = GradeParitySweep.compare(gpu!!, GradeParitySweep.argbBytes(cpu!!.copyOfRange(2, 2 + n)))
                val line = String.format(java.util.Locale.ROOT, "lut case %d (%dx%d): maxDiffLsb=%d mismatch=%.4f%% over1=%.4f%%",
                    caseIndex, small.w, small.h, stats.maxDiffLsb, stats.mismatchPct, stats.over1Pct)
                Log.i("ritim-parity", "e0b-lut $line")
                lines += line
                if (stats.maxDiffLsb > worst) worst = stats.maxDiffLsb
                if (stats.mismatchPct > STRICT_MISMATCH_BOUND_PCT) failures += "case $caseIndex: ${stats.mismatchPct}%"
            }
            assertTrue(
                "encoded LUT GPU vs CPU oracle: worst maxDiffLsb=$worst, over-bound=$failures\n" + lines.joinToString("\n"),
                worst <= 1 && failures.isEmpty(),
            )
        } finally {
            NativeSource.jniDevelopSessionClose(session)
        }
    }

    // ---- the v2 node chain on an encoded frame (develop session nodes door, owner request 2026-11-24) ----

    @Test
    fun a_node_chain_on_an_encoded_frame_matches_the_cpu_oracle() {
        val session = com.ritim.ritimcraw.export.NativeGpuDevelop.openSession()
        assertTrue("the develop session did not open", session > 0)
        try {
            val init = NativeSource.jniDevelopSessionInitNodes(
                session, GlesShaderSources.NODES, GlesShaderSources.FULLSCREEN_VERTEX,
                GlesShaderSources.DEVELOP_FRAGMENT_TAIL_DRT,
            )
            assertTrue("the develop session's NODES programs did not compile (${NativeSource.previewLastError()})",
                init != null && init.isNotEmpty() && init[0] == 1)
            val chains = listOf(
                "primaries" to listOf(
                    com.ritim.ritimcraw.data.grade2.GradeNodeV2(
                        sat = 1.3f, contrast = 1.2f,
                        lift = com.ritim.ritimcraw.data.grade2.NodeWheelV2(0.05f, -0.02f, 0.03f),
                    ),
                ),
                "two nodes, temp/tint/hue + log highlight wheel" to listOf(
                    com.ritim.ritimcraw.data.grade2.GradeNodeV2(temp = 0.4f, tint = -0.2f, hue = 15f),
                    com.ritim.ritimcraw.data.grade2.GradeNodeV2(
                        logHi = com.ritim.ritimcraw.data.grade2.NodeWheelV2(0f, 0f, -0.1f), gain = com.ritim.ritimcraw.data.grade2.NodeWheelV2(0.02f, 0.03f, 0.05f),
                    ),
                ),
            )
            val lines = ArrayList<String>()
            var worst = 0
            val failures = ArrayList<String>()
            for ((i, caseIndex) in intArrayOf(4, 8).withIndex()) {
                val base = cases[caseIndex]
                val f = fixture(320, 180, base.bits, 0x6161 + 11 * i)
                val reduce = 2
                val small = reduceFrame(f, reduce)
                val spec = EncodedColorSpec(
                    profile = SourceProfile(
                        primaries = base.primaries, transfer = base.transfer, matrix = base.matrix,
                        range = if (base.full) SourceRange.Full else SourceRange.Limited, bitDepth = base.bits,
                        primariesProvenance = null, transferProvenance = null, matrixProvenance = null,
                        rangeProvenance = null, bitDepthProvenance = null,
                    ),
                    declaredBitDepth = base.bits,
                )
                val frame = YuvFrameK(small.w, small.h, true, small.y, small.c, ByteArray(0), small.stride, small.uvStride, base.bits)
                for ((name, nodes) in chains) {
                    val wire = NodeChainWire.encode(com.ritim.ritimcraw.data.grade2.ClipGradeV2(), nodes)
                    val cpu = NativeEncodedDeveloper.develop(frame, spec, 0, GradeK(), null, wire)
                    assertNotNull("$name: the CPU oracle returned null (${NativeSource.previewLastError()})", cpu)
                    assertTrue("$name: chain door refused (${NativeSource.previewLastError()})",
                        NativeSource.jniDevelopSessionSetColorModelChain(session, wire, null))
                    val gpu = NativeSource.jniDevelopSessionRenderYuvParcel(
                        session, f.y, f.c, f.w, f.h, f.stride, f.uvStride, base.bits, base.full,
                        spec.nativeMatrix, spec.nativeTransfer, spec.nativePrimaries, reduce,
                        GradeParcel.encode(GradeK()),
                    )
                    assertNotNull("$name: the chain returned null (${NativeSource.previewLastError()})", gpu)
                    val n = small.w * small.h
                    val stats = GradeParitySweep.compare(gpu!!, GradeParitySweep.argbBytes(cpu!!.copyOfRange(2, 2 + n)))
                    val line = String.format(java.util.Locale.ROOT, "nodes case %d [%s] (%dx%d): maxDiffLsb=%d mismatch=%.4f%% over1=%.4f%%",
                        caseIndex, name, small.w, small.h, stats.maxDiffLsb, stats.mismatchPct, stats.over1Pct)
                    Log.i("ritim-parity", "e0b-nodes $line")
                    lines += line
                    if (stats.maxDiffLsb > worst) worst = stats.maxDiffLsb
                    if (stats.mismatchPct > STRICT_MISMATCH_BOUND_PCT) failures += "case $caseIndex [$name]: ${stats.mismatchPct}%"
                }
            }
            assertTrue(
                "encoded nodes GPU vs CPU oracle: worst maxDiffLsb=$worst, over-bound=$failures\n" + lines.joinToString("\n"),
                worst <= 1 && failures.isEmpty(),
            )
        } finally {
            NativeSource.jniDevelopSessionClose(session)
        }
    }

    // ---- the Highlights/Shadows -> log wheel bridge (owner decision 2026-11-25) ----

    @Test
    fun the_tone_bridge_moves_the_image_and_gpu_matches_the_cpu_oracle() {
        val session = com.ritim.ritimcraw.export.NativeGpuDevelop.openSession()
        assertTrue("the develop session did not open", session > 0)
        try {
            val init = NativeSource.jniDevelopSessionInitNodes(
                session, GlesShaderSources.NODES, GlesShaderSources.FULLSCREEN_VERTEX,
                GlesShaderSources.DEVELOP_FRAGMENT_TAIL_DRT,
            )
            assertTrue("NODES programs did not compile", init != null && init.isNotEmpty() && init[0] == 1)
            val lines = ArrayList<String>()
            val failures = ArrayList<String>()
            for ((i, caseIndex) in intArrayOf(4, 8).withIndex()) {
                val base = cases[caseIndex]
                val f = fixture(320, 180, base.bits, 0x7171 + 5 * i)
                val reduce = 2
                val small = reduceFrame(f, reduce)
                val spec = EncodedColorSpec(
                    profile = SourceProfile(
                        primaries = base.primaries, transfer = base.transfer, matrix = base.matrix,
                        range = if (base.full) SourceRange.Full else SourceRange.Limited, bitDepth = base.bits,
                        primariesProvenance = null, transferProvenance = null, matrixProvenance = null,
                        rangeProvenance = null, bitDepthProvenance = null,
                    ),
                    declaredBitDepth = base.bits,
                )
                val frame = YuvFrameK(small.w, small.h, true, small.y, small.c, ByteArray(0), small.stride, small.uvStride, base.bits)
                val n = small.w * small.h
                val plain = NativeEncodedDeveloper.develop(frame, spec, 0, GradeK(), null, null)!!
                for ((name, hi, sh) in listOf(Triple("highlights -100", -100f, 0f), Triple("highlights +100", 100f, 0f), Triple("shadows +100", 0f, 100f), Triple("both", -60f, 60f))) {
                    val wire = EncodedToneBridge.apply(hi, sh, null)!!
                    val cpu = NativeEncodedDeveloper.develop(frame, spec, 0, GradeK(highlights = hi, shadows = sh), null, wire)
                    assertNotNull("$name: CPU null (${NativeSource.previewLastError()})", cpu)
                    val moved = GradeParitySweep.compare(GradeParitySweep.argbBytes(cpu!!.copyOfRange(2, 2 + n)), GradeParitySweep.argbBytes(plain.copyOfRange(2, 2 + n)))
                    assertTrue("set chain", NativeSource.jniDevelopSessionSetColorModelChain(session, wire, null))
                    val gpu = NativeSource.jniDevelopSessionRenderYuvParcel(
                        session, f.y, f.c, f.w, f.h, f.stride, f.uvStride, base.bits, base.full,
                        spec.nativeMatrix, spec.nativeTransfer, spec.nativePrimaries, reduce,
                        GradeParcel.encode(GradeK(highlights = hi, shadows = sh)),
                    )
                    assertNotNull("$name: GPU null (${NativeSource.previewLastError()})", gpu)
                    val par = GradeParitySweep.compare(gpu!!, GradeParitySweep.argbBytes(cpu.copyOfRange(2, 2 + n)))
                    val line = String.format(java.util.Locale.ROOT,
                        "tone case %d [%s]: moved maxDiffLsb=%d mismatch=%.2f%% | gpu-vs-cpu maxDiffLsb=%d mismatch=%.4f%%",
                        caseIndex, name, moved.maxDiffLsb, moved.mismatchPct, par.maxDiffLsb, par.mismatchPct)
                    Log.i("ritim-parity", "e0b-tone $line")
                    lines += line
                    if (moved.maxDiffLsb == 0) failures += "case $caseIndex [$name]: the bridge did not move the image"
                    if (par.maxDiffLsb > 1 || par.mismatchPct > STRICT_MISMATCH_BOUND_PCT) failures += "case $caseIndex [$name]: parity ${par.maxDiffLsb} LSB ${par.mismatchPct}%"
                }
            }
            assertTrue("tone bridge: $failures\n" + lines.joinToString("\n"), failures.isEmpty())
        } finally {
            NativeSource.jniDevelopSessionClose(session)
        }
    }

    @Test
    fun the_app_door_applies_the_tone_bridge_node() {
        val door = NativeEncodedGpuDeveloper()
        try {
            val base = cases[4]
            val spec = EncodedColorSpec(
                profile = SourceProfile(
                    primaries = base.primaries, transfer = base.transfer, matrix = base.matrix,
                    range = if (base.full) SourceRange.Full else SourceRange.Limited, bitDepth = base.bits,
                    primariesProvenance = null, transferProvenance = null, matrixProvenance = null,
                    rangeProvenance = null, bitDepthProvenance = null,
                ),
                declaredBitDepth = base.bits,
            )
            val failures = ArrayList<String>()
            // The app's real shapes: the preview reduces a 4K source by 3 (1280x720), a paused frame by 2.
            for ((w, h, reduce) in listOf(Triple(320, 180, 1), Triple(1280, 720, 1), Triple(3840, 2160, 3), Triple(3840, 2160, 2), Triple(320, 180, 1))) {
                val f = fixture(w, h, base.bits, 0x7272 + w)
                val frame = YuvFrameK(f.w, f.h, true, f.y, f.c, ByteArray(0), f.stride, f.uvStride, base.bits)
                val plain = door.develop(frame, spec, GradeK(), reduce, null, null)
                val wire = EncodedToneBridge.apply(-100f, 0f, null)
                val toned = door.develop(frame, spec, GradeK(highlights = -100f), reduce, null, wire)
                if (plain == null || toned == null) { failures += "${w}x$h/$reduce: null (plain=${plain != null} toned=${toned != null})"; continue }
                var diff = 0
                for (i in 2 until plain.size) {
                    val a = plain[i]; val b = toned[i]
                    diff = maxOf(diff, Math.abs(((a shr 16) and 255) - ((b shr 16) and 255)), Math.abs(((a shr 8) and 255) - ((b shr 8) and 255)), Math.abs((a and 255) - (b and 255)))
                }
                Log.i("ritim-parity", "e0b-door tone ${w}x$h/$reduce max channel diff = $diff")
                if (diff <= 8) failures += "${w}x$h/$reduce: diff=$diff"
            }
            assertTrue("the app door left the image unchanged with a highlights node: $failures", failures.isEmpty())
        } finally {
            door.close()
        }
    }

    // ---- the ENCODED frame through the PREVIEW session's window door (GPU window path) ----

    @Test
    fun an_encoded_frame_presents_through_the_preview_window_door() {
        val session = NativeSource.jniPreviewSessionOpen(
            GlesShaderSources.FULLSCREEN_VERTEX, GlesShaderSources.FULLSCREEN_VERTEX_310,
            GlesShaderSources.DEVELOP_FRAGMENT_PRE, GlesShaderSources.DEVELOP_FRAGMENT_POST,
            GlesShaderSources.DEVELOP_FRAGMENT_TAIL, GlesShaderSources.SHARPNESS_H, GlesShaderSources.SHARPNESS_V,
            GlesShaderSources.DETAIL_H, GlesShaderSources.DETAIL_V, GlesShaderSources.WARP,
            GlesShaderSources.NR_CHROMA_H, GlesShaderSources.NR_CHROMA_V, GlesShaderSources.NR_LUMA,
            GlesShaderSources.STORE_FRAGMENT, GlesShaderSources.WINDOW_FRAGMENT,
        )
        assertTrue("preview session did not open (${NativeSource.previewLastError()})", session != 0L)
        val readerThread = android.os.HandlerThread("window-door-reader").apply { start() }
        val reader = android.media.ImageReader.newInstance(640, 360, android.graphics.PixelFormat.RGBA_8888, 3)
        reader.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close() }, android.os.Handler(readerThread.looper))
        try {
            assertTrue("surface attach failed (${NativeSource.previewLastError()})",
                NativeSource.jniPreviewSessionSetSurface(session, reader.surface))
            val failures = ArrayList<String>()
            for ((i, caseIndex) in intArrayOf(4, 8).withIndex()) {
                val base = cases[caseIndex]
                val f = fixture(640, 360, base.bits, 0x8181 + i)
                val spec = EncodedColorSpec(
                    profile = SourceProfile(
                        primaries = base.primaries, transfer = base.transfer, matrix = base.matrix,
                        range = if (base.full) SourceRange.Full else SourceRange.Limited, bitDepth = base.bits,
                        primariesProvenance = null, transferProvenance = null, matrixProvenance = null,
                        rangeProvenance = null, bitDepthProvenance = null,
                    ),
                    declaredBitDepth = base.bits,
                )
                fun render(grade: GradeK): IntArray? = NativeSource.jniPreviewSessionRenderYuvParcel(
                    session, f.y, f.c, f.w, f.h, f.stride, f.uvStride, base.bits, base.full,
                    spec.nativeMatrix, spec.nativeTransfer, spec.nativePrimaries, 1,
                    GradeParcel.encode(grade), null, 0f, -1, -1, -1, -1, -1,
                    PreviewStatsMode.SYNC.native, false, floatArrayOf(0f, 0f, 1f, 1f, 0f), false, 253, 12, 200f / 255f,
                )
                fun meanLuma(pack: IntArray): Double {
                    val n = pack[0] * pack[1]
                    var sum = 0.0
                    for (k in 0 until n) { val a = pack[2 + k]; sum += 0.299 * ((a shr 16) and 255) + 0.587 * ((a shr 8) and 255) + 0.114 * (a and 255) }
                    return sum / n
                }
                val neutral = render(GradeK())
                val bright = render(GradeK(exposureEv = 1f))
                if (neutral == null || bright == null) { failures += "case $caseIndex: window door null (${NativeSource.previewLastError()})"; continue }
                val ln = meanLuma(neutral); val lb = meanLuma(bright)
                // The CPU oracle's frame for the same grade (full size, then its own mean).
                val frame = YuvFrameK(f.w, f.h, true, f.y, f.c, ByteArray(0), f.stride, f.uvStride, base.bits)
                val cpu = NativeEncodedDeveloper.develop(frame, spec, 0, GradeK(), null, null)!!
                var sum = 0.0
                for (k in 2 until cpu.size) { val a = cpu[k]; sum += 0.299 * ((a shr 16) and 255) + 0.587 * ((a shr 8) and 255) + 0.114 * (a and 255) }
                val lc = sum / (cpu.size - 2)
                Log.i("ritim-parity", String.format(java.util.Locale.ROOT,
                    "e0b-window case %d: pack %dx%d meanLuma neutral=%.2f +1EV=%.2f | CPU oracle neutral=%.2f", caseIndex, neutral[0], neutral[1], ln, lb, lc))
                if (!(lb > ln + 5)) failures += "case $caseIndex: +1 EV did not brighten the window door (neutral=$ln, +1EV=$lb)"
                if (Math.abs(ln - lc) > 3.0) failures += "case $caseIndex: window door luma $ln vs CPU oracle $lc"
            }
            assertTrue("window door: $failures", failures.isEmpty())
        } finally {
            NativeSource.jniPreviewSessionClose(session)
            reader.close()
            readerThread.quitSafely()
        }
    }

    @Test
    fun a_node_chain_changes_the_preview_window_door_output() {
        val session = NativeSource.jniPreviewSessionOpen(
            GlesShaderSources.FULLSCREEN_VERTEX, GlesShaderSources.FULLSCREEN_VERTEX_310,
            GlesShaderSources.DEVELOP_FRAGMENT_PRE, GlesShaderSources.DEVELOP_FRAGMENT_POST,
            GlesShaderSources.DEVELOP_FRAGMENT_TAIL, GlesShaderSources.SHARPNESS_H, GlesShaderSources.SHARPNESS_V,
            GlesShaderSources.DETAIL_H, GlesShaderSources.DETAIL_V, GlesShaderSources.WARP,
            GlesShaderSources.NR_CHROMA_H, GlesShaderSources.NR_CHROMA_V, GlesShaderSources.NR_LUMA,
            GlesShaderSources.STORE_FRAGMENT, GlesShaderSources.WINDOW_FRAGMENT,
        )
        assertTrue("preview session did not open", session != 0L)
        val readerThread = android.os.HandlerThread("window-node-reader").apply { start() }
        val reader = android.media.ImageReader.newInstance(640, 360, android.graphics.PixelFormat.RGBA_8888, 3)
        reader.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close() }, android.os.Handler(readerThread.looper))
        try {
            assertTrue("surface attach failed", NativeSource.jniPreviewSessionSetSurface(session, reader.surface))
            val init = NativeSource.jniPreviewSessionInitNodes(
                session, GlesShaderSources.NODES, GlesShaderSources.FULLSCREEN_VERTEX,
                GlesShaderSources.DEVELOP_FRAGMENT_TAIL_DRT,
            )
            assertTrue("preview session NODES programs did not compile (${NativeSource.previewLastError()})",
                init != null && init.isNotEmpty() && init[0] == 1)
            val base = cases[8]
            val f = fixture(640, 360, base.bits, 0x9191)
            val spec = EncodedColorSpec(
                profile = SourceProfile(
                    primaries = base.primaries, transfer = base.transfer, matrix = base.matrix,
                    range = if (base.full) SourceRange.Full else SourceRange.Limited, bitDepth = base.bits,
                    primariesProvenance = null, transferProvenance = null, matrixProvenance = null,
                    rangeProvenance = null, bitDepthProvenance = null,
                ),
                declaredBitDepth = base.bits,
            )
            fun render(): IntArray? = NativeSource.jniPreviewSessionRenderYuvParcel(
                session, f.y, f.c, f.w, f.h, f.stride, f.uvStride, base.bits, base.full,
                spec.nativeMatrix, spec.nativeTransfer, spec.nativePrimaries, 1,
                GradeParcel.encode(GradeK()), null, 0f, -1, -1, -1, -1, -1,
                PreviewStatsMode.SYNC.native, false, floatArrayOf(0f, 0f, 1f, 1f, 0f), false, 253, 12, 200f / 255f,
            )
            fun sum(p: IntArray): Long { var s = 0L; for (i in 2 until 2 + p[0] * p[1]) { val a = p[i]; s += ((a shr 16) and 255) + ((a shr 8) and 255) * 3 + (a and 255) }; return s }
            assertTrue("clear chain", NativeSource.jniPreviewSessionSetColorModelChain(session, NodeChainWire.encode(com.ritim.ritimcraw.data.grade2.ClipGradeV2(), emptyList()), null))
            val plain = render()
            val wire = NodeChainWire.encode(com.ritim.ritimcraw.data.grade2.ClipGradeV2(), listOf(com.ritim.ritimcraw.data.grade2.GradeNodeV2(sat = 0.0f, contrast = 1.6f)))
            assertTrue("set chain (${NativeSource.previewLastError()})", NativeSource.jniPreviewSessionSetColorModelChain(session, wire, null))
            val noded = render()
            assertNotNull("plain render", plain); assertNotNull("node render (${NativeSource.previewLastError()})", noded)
            var diff = 0
            for (i in 2 until 2 + plain!![0] * plain[1]) {
                val a = plain[i]; val b = noded!![i]
                diff = maxOf(diff, Math.abs(((a shr 16) and 255) - ((b shr 16) and 255)), Math.abs(((a shr 8) and 255) - ((b shr 8) and 255)), Math.abs((a and 255) - (b and 255)))
            }
            Log.i("ritim-parity", "e0b-wnode max channel diff = $diff (plain sum=${sum(plain)} noded sum=${sum(noded!!)})")
            assertTrue("the node chain did not change the preview window door output (diff=$diff)", diff > 8)
        } finally {
            NativeSource.jniPreviewSessionClose(session)
            reader.close()
            readerThread.quitSafely()
        }
    }

    // ---- OpenDRT (baked 3D table) on an encoded frame; appended LAST so earlier cases keep their fixtures ----

    @Test
    fun an_opendrt_output_on_an_encoded_frame_matches_the_cpu_oracle() {
        val session = com.ritim.ritimcraw.export.NativeGpuDevelop.openSession()
        assertTrue("the develop session did not open", session > 0)
        try {
            val init = NativeSource.jniDevelopSessionInitNodes(
                session, GlesShaderSources.NODES, GlesShaderSources.FULLSCREEN_VERTEX,
                GlesShaderSources.DEVELOP_FRAGMENT_TAIL_DRT,
            )
            assertTrue("the NODES/DRT programs did not compile (${NativeSource.previewLastError()})",
                init != null && init.isNotEmpty() && init[0] == 1)
            val lines = ArrayList<String>()
            var worst = 0
            val failures = ArrayList<String>()
            val outputs = listOf(
                "sdr standard" to com.ritim.ritimcraw.data.grade2.OpenDrtParamsV2(),
                "hlg" to com.ritim.ritimcraw.data.grade2.OpenDrtParamsV2(display = 2),
            )
            for ((i, caseIndex) in intArrayOf(4, 8).withIndex()) {
                val base = cases[caseIndex]
                val f = fixture(320, 180, base.bits, 0x7171 + 13 * i)
                val reduce = 2
                val small = reduceFrame(f, reduce)
                val spec = EncodedColorSpec(
                    profile = SourceProfile(
                        primaries = base.primaries, transfer = base.transfer, matrix = base.matrix,
                        range = if (base.full) SourceRange.Full else SourceRange.Limited, bitDepth = base.bits,
                        primariesProvenance = null, transferProvenance = null, matrixProvenance = null,
                        rangeProvenance = null, bitDepthProvenance = null,
                    ),
                    declaredBitDepth = base.bits,
                )
                val frame = YuvFrameK(small.w, small.h, true, small.y, small.c, ByteArray(0), small.stride, small.uvStride, base.bits)
                for ((name, drt) in outputs) {
                    val grade2 = com.ritim.ritimcraw.data.grade2.ClipGradeV2(
                        output = com.ritim.ritimcraw.data.grade2.OutputTransformV2(
                            mode = com.ritim.ritimcraw.data.grade2.OutputTransformV2.MODE_OPENDRT, opendrt = drt,
                        ),
                    )
                    val wire = NodeChainWire.encode(grade2, listOf(com.ritim.ritimcraw.data.grade2.GradeNodeV2(sat = 1.2f)))
                    val pack = OpenDrtPacks.resolve(
                        OpenDrtPacks.Spec(
                            look = drt.look, tonescale = drt.tonescale, cwp = drt.cwp, cwpLimit = drt.cwpLimit,
                            grey = drt.grey, display = drt.display,
                        ),
                    )
                    val cpu = NativeEncodedDeveloper.develop(frame, spec, 0, GradeK(), null, wire)
                    assertNotNull("$name: the CPU oracle returned null (${NativeSource.previewLastError()})", cpu)
                    assertTrue("$name: chain door refused (${NativeSource.previewLastError()})",
                        NativeSource.jniDevelopSessionSetColorModelChain(session, wire, pack))
                    val gpu = NativeSource.jniDevelopSessionRenderYuvParcel(
                        session, f.y, f.c, f.w, f.h, f.stride, f.uvStride, base.bits, base.full,
                        spec.nativeMatrix, spec.nativeTransfer, spec.nativePrimaries, reduce,
                        GradeParcel.encode(GradeK()),
                    )
                    assertNotNull("$name: the render returned null (${NativeSource.previewLastError()})", gpu)
                    val n = small.w * small.h
                    val stats = GradeParitySweep.compare(gpu!!, GradeParitySweep.argbBytes(cpu!!.copyOfRange(2, 2 + n)))
                    val line = String.format(java.util.Locale.ROOT, "opendrt case %d [%s] (%dx%d): maxDiffLsb=%d mismatch=%.4f%% over1=%.4f%%",
                        caseIndex, name, small.w, small.h, stats.maxDiffLsb, stats.mismatchPct, stats.over1Pct)
                    Log.i("ritim-parity", "e0b-drt $line")
                    lines += line
                    if (stats.maxDiffLsb > worst) worst = stats.maxDiffLsb
                    if (stats.mismatchPct > STRICT_MISMATCH_BOUND_PCT) failures += "case $caseIndex [$name]: ${stats.mismatchPct}%"
                }
            }
            assertTrue(
                "encoded OpenDRT GPU vs CPU oracle: worst maxDiffLsb=$worst, over-bound=$failures\n" + lines.joinToString("\n"),
                worst <= 1 && failures.isEmpty(),
            )
        } finally {
            NativeSource.jniDevelopSessionClose(session)
        }
    }

    @Test
    fun bench_the_opendrt_bake_on_the_gl_thread_cold_then_warm() {
        val session = com.ritim.ritimcraw.export.NativeGpuDevelop.openSession()
        assertTrue(session > 0)
        try {
            assertTrue(NativeSource.jniDevelopSessionInitNodes(
                session, GlesShaderSources.NODES, GlesShaderSources.FULLSCREEN_VERTEX,
                GlesShaderSources.DEVELOP_FRAGMENT_TAIL_DRT,
            )?.firstOrNull() == 1)
            val base = cases[4]
            val f = fixture(320, 180, base.bits, 0x1234)
            val small = reduceFrame(f, 2)
            val spec = EncodedColorSpec(
                profile = SourceProfile(
                    primaries = base.primaries, transfer = base.transfer, matrix = base.matrix,
                    range = if (base.full) SourceRange.Full else SourceRange.Limited, bitDepth = base.bits,
                    primariesProvenance = null, transferProvenance = null, matrixProvenance = null,
                    rangeProvenance = null, bitDepthProvenance = null,
                ),
                declaredBitDepth = base.bits,
            )
            // Distinct specs so every render is a cache miss (greys 4, 6, 8, 12, 14 nit: no repeats).
            for ((k, grey) in floatArrayOf(10f, 4f, 6f, 8f, 12f, 14f).withIndex()) {
                val drt = com.ritim.ritimcraw.data.grade2.OpenDrtParamsV2(grey = grey)
                val grade2 = com.ritim.ritimcraw.data.grade2.ClipGradeV2(
                    output = com.ritim.ritimcraw.data.grade2.OutputTransformV2(
                        mode = com.ritim.ritimcraw.data.grade2.OutputTransformV2.MODE_OPENDRT, opendrt = drt,
                    ),
                )
                val wire = NodeChainWire.encode(grade2, emptyList())
                val pack = OpenDrtPacks.resolve(OpenDrtPacks.Spec(drt.look, drt.tonescale, drt.cwp, drt.cwpLimit, drt.grey, drt.display))
                assertTrue(NativeSource.jniDevelopSessionSetColorModelChain(session, wire, pack))
                val t0 = System.nanoTime()
                val out = NativeSource.jniDevelopSessionRenderYuvParcel(
                    session, f.y, f.c, f.w, f.h, f.stride, f.uvStride, base.bits, base.full,
                    spec.nativeMatrix, spec.nativeTransfer, spec.nativePrimaries, 2, GradeParcel.encode(GradeK()),
                )
                assertNotNull(out)
                Log.i("ritim-parity", "drt-bake-bench render #$k grey=$grey total=${(System.nanoTime() - t0) / 1_000_000.0} ms")
            }
        } finally {
            NativeSource.jniDevelopSessionClose(session)
        }
    }    // ---- 12-parity (night 2026-11-28): McrawProxy Stage 9-20 on BOTH arms ----

    /**
     * The owner's parity finding, device-pinned: on a McrawProxy-tagged frame (an MCRAW clip's neutral
     * develop proxy) the Stage 9-20 controls must act on BOTH arms — the CPU oracle (core developEncoded
     * now runs applyToneColorStagesCpu for the tag) and the GPU chain (the jni door stops zeroing the
     * tone fields, so the POST pass binds them). The same grade through the SAME samples tagged MiLog
     * must NOT move the CPU oracle (the encoded band stays off there — the pre-parity behavior,
     * byte-identical; the bridge leg is covered by the tone-bridge test above).
     */
    @Test
    fun mcraw_proxy_stage920_band_matches_between_the_gpu_chain_and_the_cpu_oracle() {
        val session = com.ritim.ritimcraw.export.NativeGpuDevelop.openSession()
        assertTrue("the develop session did not open", session > 0)
        try {
            // The McrawProxy profile: BT.709 matrix/primaries (the proxy encode pins them), full range —
            // the production open's override shape (EncodedSource.open pins all three).
            val spec = EncodedColorSpec(
                profile = SourceProfile(
                    primaries = SourcePrimaries.BT709, transfer = SourceTransfer.McrawProxy,
                    matrix = SourceMatrix.BT709, range = SourceRange.Full, bitDepth = 10,
                    primariesProvenance = null, transferProvenance = null, matrixProvenance = null,
                    rangeProvenance = null, bitDepthProvenance = null,
                ),
                declaredBitDepth = 10,
            )
            val f = fixture(320, 180, 10, 0xA5A5)
            val reduce = 2
            val fullRange = true
            val small = reduceFrame(f, reduce)
            val frame = YuvFrameK(small.w, small.h, true, small.y, small.c, ByteArray(0), small.stride, small.uvStride, 10)
            val n = small.w * small.h
            val lines = ArrayList<String>()
            val failures = ArrayList<String>()
            val bandGrades = listOf(
                "shadows +60" to GradeK(shadows = 60f),
                "contrast +40" to GradeK(contrast = 40f),
                "saturation -50" to GradeK(saturation = -50f),
                "highlights -100 (band, not the bridge)" to GradeK(highlights = -100f),
                "black +20 / white -15" to GradeK(blackPoint = 20f, whitePoint = -15f),
                "midtones +35" to GradeK(midtones = 35f),
                "wheel shadows +X" to GradeK(wheelShadowX = 0.4f),
                "split tone on" to GradeK(splitShadowHue = 30f, splitHighlightHue = 200f, splitBalance = 10f),
                "all at once" to GradeK(
                    shadows = 40f, highlights = -60f, contrast = 25f, saturation = 30f,
                    blackPoint = 10f, whitePoint = -8f, midtones = -15f,
                    wheelShadowX = 0.2f, wheelHighY = -0.3f,
                ),
            )
            val neutralCpu = NativeEncodedDeveloper.develop(frame, spec, 0, GradeK(), null, null)!!
            for ((name, grade) in bandGrades) {
                // CPU arm: the oracle runs the band in core (the 12-parity change).
                val cpu = NativeEncodedDeveloper.develop(frame, spec, 0, grade, null, null)
                assertNotNull("$name: the CPU oracle returned null", cpu)
                val moved = GradeParitySweep.compare(
                    GradeParitySweep.argbBytes(cpu!!.copyOfRange(2, 2 + n)),
                    GradeParitySweep.argbBytes(neutralCpu.copyOfRange(2, 2 + n)),
                )
                // GPU arm: the jni YUV door keeps the tone fields for the tag; the POST pass binds them.
                val gpu = NativeSource.jniDevelopSessionRenderYuvParcel(
                    session, f.y, f.c, f.w, f.h, f.stride, f.uvStride, f.bits, fullRange,
                    spec.nativeMatrix, spec.nativeTransfer, spec.nativePrimaries, reduce,
                    GradeParcel.encode(grade),
                )
                assertNotNull("$name: the GPU chain returned null (${NativeSource.previewLastError()})", gpu)
                val par = GradeParitySweep.compare(gpu!!, GradeParitySweep.argbBytes(cpu.copyOfRange(2, 2 + n)))
                val line = String.format(java.util.Locale.ROOT,
                    "mcraw-band [%s]: moved maxDiffLsb=%d mismatch=%.2f%% | gpu-vs-cpu maxDiffLsb=%d mismatch=%.4f%%",
                    name, moved.maxDiffLsb, moved.mismatchPct, par.maxDiffLsb, par.mismatchPct)
                Log.i("ritim-parity", "e0b-mcraw-band $line")
                lines += line
                if (moved.maxDiffLsb == 0) failures += "[$name]: the band did not move the CPU oracle (core leg broken)"
                if (par.maxDiffLsb > 1 || par.mismatchPct > STRICT_MISMATCH_BOUND_PCT) {
                    failures += "[$name]: parity ${par.maxDiffLsb} LSB ${par.mismatchPct}%"
                }
            }
            // The encoded kinds keep the band OFF: the SAME samples tagged MiLog develop
            // bit-identically with and without a shadows grade (the CPU oracle's own lock,
            // core-side — the GPU leg's zeroing is the jni contract below).
            val miLogSpec = EncodedColorSpec(
                profile = SourceProfile(
                    primaries = SourcePrimaries.BT709, transfer = SourceTransfer.MiLog,
                    matrix = SourceMatrix.BT709, range = SourceRange.Full, bitDepth = 10,
                    primariesProvenance = null, transferProvenance = null, matrixProvenance = null,
                    rangeProvenance = null, bitDepthProvenance = null,
                ),
                declaredBitDepth = 10,
            )
            val miNeutral = NativeEncodedDeveloper.develop(frame, miLogSpec, 0, GradeK(), null, null)!!
            val miToned = NativeEncodedDeveloper.develop(frame, miLogSpec, 0, GradeK(shadows = 60f), null, null)!!
            val miMoved = GradeParitySweep.compare(
                GradeParitySweep.argbBytes(miToned.copyOfRange(2, 2 + n)),
                GradeParitySweep.argbBytes(miNeutral.copyOfRange(2, 2 + n)),
            )
            Log.i("ritim-parity", String.format(java.util.Locale.ROOT,
                "mcraw-band [milog contrast]: moved maxDiffLsb=%d (must be 0 — the encoded band stays off)",
                miMoved.maxDiffLsb))
            if (miMoved.maxDiffLsb != 0) failures += "[milog contrast]: the band leaked into an encoded kind (${miMoved.maxDiffLsb} LSB)"
            assertTrue("mcraw proxy band: $failures\n" + lines.joinToString("\n"), failures.isEmpty())
        } finally {
            NativeSource.jniDevelopSessionClose(session)
        }
    }    // ---- A2 (12-parity): the Raw Log / Bypass input choice, both arms ----

    /**
     * The A2 contract on the device: a LOG_BYPASS-tagged frame (the user's Raw Log
     * input choice) develops with the sample codes AS the working space — the CPU
     * oracle (core MiLogBypass = passthrough) and the GPU chain (the YUV pass's
     * uTransfer 5 = the same passthrough) must agree, and the SAME samples tagged
     * MiLog must differ (the two routes are never aliases — the AUTO leg's look).
     */
    @Test
    fun a2_log_bypass_matches_between_the_gpu_chain_and_the_cpu_oracle() {
        val session = com.ritim.ritimcraw.export.NativeGpuDevelop.openSession()
        assertTrue("the develop session did not open", session > 0)
        try {
            val bypassSpec = EncodedColorSpec(
                profile = SourceProfile(
                    primaries = SourcePrimaries.BT709, transfer = SourceTransfer.MiLogBypass,
                    matrix = SourceMatrix.BT2020, range = SourceRange.Full, bitDepth = 10,
                    primariesProvenance = null, transferProvenance = null, matrixProvenance = null,
                    rangeProvenance = null, bitDepthProvenance = null,
                ),
                declaredBitDepth = 10,
            )
            val f = fixture(320, 180, 10, 0xB2B2)
            val reduce = 2
            val fullRange = true
            val small = reduceFrame(f, reduce)
            val frame = YuvFrameK(small.w, small.h, true, small.y, small.c, ByteArray(0), small.stride, small.uvStride, 10)
            val n = small.w * small.h

            // CPU arm: the bypass is the passthrough.
            val cpu = NativeEncodedDeveloper.develop(frame, bypassSpec, 0, GradeK(), null, null)
            assertNotNull("the CPU oracle returned null", cpu)
            // GPU arm: the chain's YUV pass + the rest.
            val gpu = NativeSource.jniDevelopSessionRenderYuvParcel(
                session, f.y, f.c, f.w, f.h, f.stride, f.uvStride, f.bits, fullRange,
                bypassSpec.nativeMatrix, bypassSpec.nativeTransfer, bypassSpec.nativePrimaries, reduce,
                GradeParcel.encode(GradeK()),
            )
            assertNotNull("the GPU chain returned null (${NativeSource.previewLastError()})", gpu)
            val stats = GradeParitySweep.compare(gpu!!, GradeParitySweep.argbBytes(cpu!!.copyOfRange(2, 2 + n)))
            Log.i("ritim-parity", String.format(java.util.Locale.ROOT,
                "a2-bypass gpu-vs-cpu maxDiffLsb=%d mismatch=%.4f%%", stats.maxDiffLsb, stats.mismatchPct))
            assertTrue(
                "a2 bypass parity: maxDiffLsb=${stats.maxDiffLsb} mismatch=${stats.mismatchPct}%",
                stats.maxDiffLsb <= 1 && stats.mismatchPct <= STRICT_MISMATCH_BOUND_PCT,
            )

            // The AUTO leg's look differs: the SAME samples tagged MiLog (the
            // container's untagged default) decode through miLogToLinear —
            // the two input routes are never aliases.
            val miLogSpec = EncodedColorSpec(
                profile = SourceProfile(
                    primaries = SourcePrimaries.BT2020, transfer = SourceTransfer.MiLog,
                    matrix = SourceMatrix.BT2020, range = SourceRange.Full, bitDepth = 10,
                    primariesProvenance = null, transferProvenance = null, matrixProvenance = null,
                    rangeProvenance = null, bitDepthProvenance = null,
                ),
                declaredBitDepth = 10,
            )
            val auto = NativeEncodedDeveloper.develop(frame, miLogSpec, 0, GradeK(), null, null)!!
            val diff = GradeParitySweep.compare(
                GradeParitySweep.argbBytes(auto.copyOfRange(2, 2 + n)),
                GradeParitySweep.argbBytes(cpu.copyOfRange(2, 2 + n)),
            )
            Log.i("ritim-parity", String.format(java.util.Locale.ROOT,
                "a2-bypass vs auto maxDiffLsb=%d (must be > 0 — the routes differ)", diff.maxDiffLsb))
            assertTrue("the bypass and the auto routes are aliases (maxDiffLsb=${diff.maxDiffLsb})", diff.maxDiffLsb > 0)

            // BULGU 2 (12-parity review, night 2026-11-28): the bypass TAIL
            // skips the output OETF — a flat mid-grey code frame proves it
            // POSITIVELY (the parity checks above would also pass if BOTH
            // arms double-gamma'd, so this leg pins the actual value). A
            // 512/1023 luma frame (neutral chroma 512) develops through the
            // passthrough decode to ~0.5; the tail must hand the ~0.5 CODE
            // straight to the 8-bit quantize (~128) — NOT
            // linearToRec709(0.5) ≈ 0.73 (~187). A GPU arm that still
            // applies the OETF lands ~59 LSB away and this fails.
            // The write is the fixture's own put() contract, MSB-aligned: a
            // 10-bit code 512 is the 16-bit word 512 << 6 = 32768 (bytes
            // 0, 128) — sampleAt reads the word back >> 6. The first draft
            // of this leg wrote the RAW code as the word (bytes 0, 2), so
            // sampleAt decoded 512 >> 6 = 8: yc ~ 0.008 and chroma
            // (8 - 256)/1023 ~ -0.24 — a NEGATIVE R/B that the bypass
            // passthrough keeps and toByte clamps to black (the observed
            // "mid-grey 0"). The bypass tail was never broken; the fixture
            // write was (found night 2026-11-28, device-confirmed red).
            val grey = 512
            val greyWord = grey shl (16 - 10)
            val greyF = fixture(4, 2, 10, 0xB2B2)
            for (i in greyF.y.indices step 2) {
                greyF.y[i] = (greyWord and 0xFF).toByte(); greyF.y[i + 1] = ((greyWord ushr 8) and 0xFF).toByte()
            }
            for (i in greyF.c.indices step 2) {
                greyF.c[i] = (greyWord and 0xFF).toByte(); greyF.c[i + 1] = ((greyWord ushr 8) and 0xFF).toByte()
            }
            val greyFrame = YuvFrameK(greyF.w, greyF.h, true, greyF.y, greyF.c, ByteArray(0), greyF.stride, greyF.uvStride, 10)
            val greyCpu = NativeEncodedDeveloper.develop(greyFrame, bypassSpec, 0, GradeK(), null, null)!!
            val grey8 = (greyCpu[2] shr 16) and 0xFF  // the R byte of pixel 0
            Log.i("ritim-parity", "a2-bypass tail: mid-grey 512/1023 -> 8-bit $grey8 (bypass expects ~128, an OETF would read ~187)")
            assertTrue(
                "the bypass tail applied the OETF anyway (mid-grey $grey8, expected ~128)",
                grey8 in 126..130,
            )
            // The GPU window door's own tail (uOetf=0 through
            // logBypassTail): the same mid-grey frame through
            // jniPreviewSessionRenderYuvParcel must land the same ~128.
            // The window door REQUIRES an attached surface (renderFrame's
            // presented contract — jni returns null without one), so this
            // leg attaches an ImageReader's surface exactly like
            // an_encoded_frame_presents_through_the_preview_window_door
            // above: the 4x2 mid-grey frame letterboxes into the reader's
            // window and the pack's pixel 0 (inside the letterbox rect,
            // the crop-identity full frame) reads the bypass code.
            val previewSession = NativeSource.jniPreviewSessionOpen(
                com.ritim.ritimcraw.engine.GlesShaderSources.FULLSCREEN_VERTEX,
                com.ritim.ritimcraw.engine.GlesShaderSources.FULLSCREEN_VERTEX_310,
                com.ritim.ritimcraw.engine.GlesShaderSources.DEVELOP_FRAGMENT_PRE,
                com.ritim.ritimcraw.engine.GlesShaderSources.DEVELOP_FRAGMENT_POST,
                com.ritim.ritimcraw.engine.GlesShaderSources.DEVELOP_FRAGMENT_TAIL,
                com.ritim.ritimcraw.engine.GlesShaderSources.SHARPNESS_H,
                com.ritim.ritimcraw.engine.GlesShaderSources.SHARPNESS_V,
                com.ritim.ritimcraw.engine.GlesShaderSources.DETAIL_H,
                com.ritim.ritimcraw.engine.GlesShaderSources.DETAIL_V,
                com.ritim.ritimcraw.engine.GlesShaderSources.WARP,
                com.ritim.ritimcraw.engine.GlesShaderSources.NR_CHROMA_H,
                com.ritim.ritimcraw.engine.GlesShaderSources.NR_CHROMA_V,
                com.ritim.ritimcraw.engine.GlesShaderSources.NR_LUMA,
                com.ritim.ritimcraw.engine.GlesShaderSources.STORE_FRAGMENT,
                com.ritim.ritimcraw.engine.GlesShaderSources.WINDOW_FRAGMENT,
            )
            assertTrue("the preview session did not open", previewSession > 0)
            val readerThread = android.os.HandlerThread("a2-bypass-window-reader").apply { start() }
            val reader = android.media.ImageReader.newInstance(640, 360, android.graphics.PixelFormat.RGBA_8888, 3)
            reader.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close() }, android.os.Handler(readerThread.looper))
            try {
                assertTrue("the surface attach failed (${NativeSource.previewLastError()})",
                    NativeSource.jniPreviewSessionSetSurface(previewSession, reader.surface))
                val greyGpu = NativeSource.jniPreviewSessionRenderYuvParcel(
                    previewSession, greyF.y, greyF.c, greyF.w, greyF.h, greyF.stride, greyF.uvStride,
                    greyF.bits, true,
                    bypassSpec.nativeMatrix, bypassSpec.nativeTransfer, bypassSpec.nativePrimaries, 1,
                    GradeParcel.encode(GradeK()),
                    null, 0f, -1, -1, -1, -1, -1,
                    // Sync (1), not Off: the window door's published pack is
                    // the STATS pack — Off publishes the honest 1x1 black
                    // placeholder by contract (GlesPreviewSession.cpp), so
                    // an Off arm reads pixel 0 = 0 and says nothing about
                    // the tail. Sync draws + reads the real downscaled frame
                    // (the crop-identity full 4x2), whose pixel 0 IS the
                    // bypass code straight through uOetf=0.
                    1,
                    false, floatArrayOf(0f, 0f, 1f, 1f, 0f),
                    false, 253, 12, 0.78f,
                )
                assertNotNull("the GPU window arm returned null (${NativeSource.previewLastError()})", greyGpu)
                val g8 = (greyGpu!![2] shr 16) and 0xFF
                Log.i("ritim-parity", "a2-bypass tail (gpu window): mid-grey -> 8-bit $g8")
                assertTrue(
                    "the GPU window's bypass tail applied the OETF anyway (mid-grey $g8, expected ~128)",
                    g8 in 124..132,
                )
            } finally {
                NativeSource.jniPreviewSessionClose(previewSession)
                reader.close()
                readerThread.quitSafely()
            }
        } finally {
            NativeSource.jniDevelopSessionClose(session)
        }

}

    // ---- S1.5 (night 2026-11-29): the BUG-03 BT.2100 input curves' anchors ----

    /**
     * The PQ/HLG decode's ACTUAL VALUE on the device, pinned to each curve's
     * own anchor point — the reviewer's coverage finding: BUG-03 wired the
     * curves everywhere but androidTest never fed them a frame, so a silent
     * ordinal mixup (8/9 swapped) or a stand-in left in place would pass the
     * sweep's statistics unnoticed. A flat mid-grey frame pins the value
     * POSITIVELY through the CPU oracle; the 8-bit tail costs one quantum,
     * measured back through the exact linearToRec709/toByte pair the JNI
     * tail runs, so the tolerance is 1e-3 working-space — 3x tighter than
     * the adjacent 8-bit bytes, which fail the assert.
     */
    // The 10-bit write is the fixture's own contract, MSB-aligned: a code c
    // is the 16-bit word c << 6 — sampleAt reads the word back >> 6 (the a2
    // fixture lesson 29-11: a raw write reads back c >> 6 = black).
    private fun flatGreyFrame(w: Int, h: Int, yCode: Int, cCode: Int): Fixture {
        val f = fixture(w, h, 10, 0x5151)
        val yWord = yCode shl (16 - 10)
        val cWord = cCode shl (16 - 10)
        for (i in f.y.indices step 2) {
            f.y[i] = (yWord and 0xFF).toByte(); f.y[i + 1] = ((yWord ushr 8) and 0xFF).toByte()
        }
        for (i in f.c.indices step 2) {
            f.c[i] = (cWord and 0xFF).toByte(); f.c[i + 1] = ((cWord ushr 8) and 0xFF).toByte()
        }
        return f
    }

    private fun bt2100Spec(transfer: SourceTransfer): EncodedColorSpec = EncodedColorSpec(
        profile = SourceProfile(
            primaries = SourcePrimaries.BT2020, transfer = transfer,
            matrix = SourceMatrix.BT2020, range = SourceRange.Full, bitDepth = 10,
            primariesProvenance = null, transferProvenance = null, matrixProvenance = null,
            rangeProvenance = null, bitDepthProvenance = null,
        ),
        declaredBitDepth = 10,
    )

    // The measured working-space value behind an 8-bit develop byte: the JNI
    // tail is linearToRec709 -> clamp -> round-ties-up x255, so the byte
    // inverts through the exact Rec.709 inverse (the y <= 0.081 seam both
    // linearToRec709 and its inverse share).
    private fun workingSpaceOf(byte: Int): Double =
        if (byte / 255.0 <= 0.081) byte / 255.0 / 4.5
        else Math.pow((byte / 255.0 + 0.099) / 1.099, 1.0 / 0.45)

    /** The CPU oracle's 8-bit R byte of pixel 0 for a flat grey frame + transfer. */
    private fun greyDevelopByte(f: Fixture, transfer: SourceTransfer): Int {
        val frame = YuvFrameK(f.w, f.h, true, f.y, f.c, ByteArray(0), f.stride, f.uvStride, 10)
        val cpu = NativeEncodedDeveloper.develop(frame, bt2100Spec(transfer), 0, GradeK(), null, null)
        assertNotNull("the CPU oracle returned null", cpu)
        return (cpu!![2] shr 16) and 0xFF
    }

    /**
     * PQ: the 203-nit BT.2408 reference white — PQ code 0.580689, the 10-bit
     * full-range code 594 — MUST decode to working-space 1.0 (the 203-nit
     * scale's defining anchor, BUG-03's Transfer.cpp:244). A stand-in decode
     * (Rec.709 ~0.34, the HLG curve ~0.11 on this code) or a mis-scaled EOTF
     * lands far off the byte and fails.
     */
    @Test
    fun pq_reference_white_decodes_to_working_space_one() {
        val f = flatGreyFrame(8, 2, 594, 512)   // neutral chroma 512/1023: Cb=Cr=0, R=G=B
        val b = greyDevelopByte(f, SourceTransfer.Pq)
        val measured = workingSpaceOf(b)
        val diff = Math.abs(measured - 1.0)
        Log.i("ritim-parity",
            "s15-pq: 203-nit code 594 -> 8-bit $b -> working $measured (expected 1.0, diff $diff)")
        assertTrue(
            "PQ reference white decoded to $measured, expected 1.0 (diff $diff > 1e-3)",
            diff <= 1e-3,
        )
    }

    /**
     * HLG: BT.2408's SDR-in-HLG diffuse white — signal 0.75, the 10-bit
     * full-range code 767 — MUST decode to SCENE light 0.26496255978 (the
     * Bt2100Hlg pin; scene-referred, NO OOTF on the decode leg — an OOTF
     * smuggled in (0.265^1.2) lands 2+ bytes away and this fails).
     */
    @Test
    fun hlg_diffuse_white_decodes_to_the_scene_light_anchor() {
        val f = flatGreyFrame(8, 2, 767, 512)
        val b = greyDevelopByte(f, SourceTransfer.Hlg)
        val measured = workingSpaceOf(b)
        val diff = Math.abs(measured - 0.26496255978640015)
        Log.i("ritim-parity",
            "s15-hlg: 0.75 signal code 767 -> 8-bit $b -> working $measured (expected 0.26496255978, diff $diff)")
        assertTrue(
            "HLG diffuse white decoded to $measured, expected 0.26496255978 (diff $diff > 1e-3)",
            diff <= 1e-3,
        )
    }
}
