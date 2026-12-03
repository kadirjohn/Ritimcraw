package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.timeline.FrameRate
import java.io.File
import java.security.MessageDigest

/**
 * WP 0.4 — the encoder TRIAL probe (research I3): a codec list entry is
 * only a candidate; an export option is offered on this device only after a
 * real configure → 16 frames → drain → mux → decode-back → verify round
 * trip passed. Feeds the later ProRes / APV / AVIF work; it does not touch
 * [EncoderWarmup], [EncoderFacts] or [DeviceEncoderFacts] and no current
 * export preset reads it (their behaviour and bytes are unchanged).
 *
 * Layer split (the repo's thin-adapter contract): everything in this file
 * is pure Kotlin — the stage order, the failure classification, the
 * verification and the cache are JVM-tested through a fake
 * [CodecFactory]. The MediaCodec / MediaMuxer / MediaExtractor edge is
 * [AndroidTrialCodecs].
 */

/** Chroma subsampling of the trial input. */
enum class Chroma { C420, C422 }

/** The delivery transfer the trial tags and verifies. */
enum class TrialTransfer { SDR709, HLG, PQ }

/**
 * How frames reach the encoder. SURFACE (GL input) is not wired in v1:
 * the probe answers it with an honest non-transient CONFIGURE fail.
 */
enum class TrialInput { SURFACE, P010, P210, YUV420 }

/** Coded colour description (MediaFormat KEY_COLOR_STANDARD / TRANSFER / RANGE); 0 = not stated. */
data class Cicp(val standard: Int, val transfer: Int, val range: Int) {
    companion object {
        // MediaFormat constant values (kept literal so the pure layer never loads android.*).
        const val STANDARD_BT709 = 1
        const val STANDARD_BT2020 = 6
        const val TRANSFER_SDR = 3
        const val TRANSFER_ST2084 = 6
        const val TRANSFER_HLG = 7
        const val RANGE_LIMITED = 2

        /** What a trial of [transfer] must carry back (limited range everywhere in Ritimcraw). */
        fun expected(transfer: TrialTransfer): Cicp = when (transfer) {
            TrialTransfer.SDR709 -> Cicp(STANDARD_BT709, TRANSFER_SDR, RANGE_LIMITED)
            TrialTransfer.HLG -> Cicp(STANDARD_BT2020, TRANSFER_HLG, RANGE_LIMITED)
            TrialTransfer.PQ -> Cicp(STANDARD_BT2020, TRANSFER_ST2084, RANGE_LIMITED)
        }
    }
}

/** One export shape the device must prove it can produce. */
data class TrialIntent(
    val mime: String,
    val width: Int,
    val height: Int,
    val rate: FrameRate,
    /** MediaCodecInfo.CodecProfileLevel profile; 0 = encoder default. */
    val profile: Int,
    val bitDepth: Int,
    val chroma: Chroma,
    val transfer: TrialTransfer,
    val input: TrialInput,
) {
    init {
        require(width > 0 && height > 0) { "empty trial frame (${width}x$height)" }
        require(bitDepth == 8 || bitDepth == 10) { "trial bit depth must be 8 or 10: $bitDepth" }
        require(input != TrialInput.YUV420 || (bitDepth == 8 && chroma == Chroma.C420)) { "YUV420 input is 8-bit 4:2:0" }
        require(input != TrialInput.P010 || (bitDepth == 10 && chroma == Chroma.C420)) { "P010 input is 10-bit 4:2:0" }
        require(input != TrialInput.P210 || (bitDepth == 10 && chroma == Chroma.C422)) { "P210 input is 10-bit 4:2:2" }
    }

    /** The canonical line the hash is taken over (stable field order). */
    fun canonical(): String =
        "$mime|${width}x$height|${rate.num}/${rate.den}|p$profile|b$bitDepth|$chroma|$transfer|$input"

    /** First 16 hex chars of SHA-256 over [canonical]: the intent part of the cache key. */
    fun hash(): String {
        val d = MessageDigest.getInstance("SHA-256").digest(canonical().toByteArray(Charsets.UTF_8))
        return d.take(8).joinToString("") { "%02x".format(it) }
    }
}

sealed interface TrialResult {
    val codecName: String

    data class Pass(
        override val codecName: String,
        val outFormat: Map<String, String>,
        val decodedBitDepth: Int,
        val cicp: Cicp,
        val rampMonotonic: Boolean,
        val ms: Long,
    ) : TrialResult

    data class Fail(
        override val codecName: String,
        val stage: Stage,
        val diagnostic: String?,
        /** Resource shortage / codec reclaim: never cached, the next ask tries again. */
        val transient: Boolean,
    ) : TrialResult

    enum class Stage { CONFIGURE, START, FEED, DRAIN, MUX, DECODE_BACK, VERIFY }
}

/** One frame of the trial pattern: planar 10-bit Y, Cb, Cr ([TrialPattern] layout). */
class TrialFrame(val width: Int, val height: Int, val chroma: Chroma, val planes: ShortArray) {
    val chromaWidth: Int get() = (width + 1) / 2
    val chromaHeight: Int get() = if (chroma == Chroma.C422) height else (height + 1) / 2
}

/** A muxable description of the encoder's output (Android: the MediaFormat). */
interface TrialFormat {
    fun describe(): Map<String, String>
}

/** One coded access unit (codec-config buffers are not samples: their bytes ride in [TrialFormat]). */
class EncodedSample(val bytes: ByteArray, val ptsUs: Long, val keyFrame: Boolean)

/** What the drain produced: the output format plus every coded sample, in output order. */
class EncodedStream(val format: TrialFormat, val samples: List<EncodedSample>)

/** What the decode-back read from the muxed file. */
class DecodedTrial(
    /** 10 when the decoder's luma plane carries 16-bit words, else 8. */
    val bitDepth: Int,
    /** Decoder output format's tags, falling back to the extractor track's (0 = stated nowhere). */
    val cicp: Cicp,
    /** Presentation times of the decoded frames, in decoder output order. */
    val ptsUs: List<Long>,
    /** Luma of the centre row of the grey-ramp band (decoded depth), from one decoded frame. */
    val rampRow: IntArray,
    /** Luma of the centre row of the dark-ramp band (decoded depth), same frame. */
    val darkRow: IntArray,
)

/** Error description for the stage classifier: a readable diagnostic plus the transient verdict. */
class TrialError(val diagnostic: String?, val transient: Boolean)

/** One encoder session (Android: a MediaCodec in buffer-input mode). */
interface TrialEncoder : AutoCloseable {
    fun configure(intent: TrialIntent)
    fun start()
    fun feed(frame: TrialFrame, ptsUs: Long)
    /** Signals end of stream and returns everything the encoder produced. */
    fun finish(): EncodedStream
}

/** The Android media edge, behind one interface so the stage logic is JVM-testable. */
interface CodecFactory {
    /** Encoder names to try for [intent], in preference order (hardware first). */
    fun candidates(intent: TrialIntent): List<String>
    fun encoder(codecName: String): TrialEncoder
    fun mux(file: File, stream: EncodedStream)
    fun decodeBack(file: File, intent: TrialIntent): DecodedTrial
    fun tempFile(): File

    /**
     * Classifies a thrown error; the Android edge reads CodecException codes (1100/1101) and isTransient.
     * An I/O error (temp file, storage full) is transient: it says nothing about the codec.
     */
    fun classify(t: Throwable): TrialError =
        TrialError(t.message ?: t.javaClass.simpleName, transient = t is java.io.IOException)
}

/** Where the trial frames come from: buffer frames (pure pattern) now, GL Surface later. */
interface TrialFrameSource {
    /** Frame [index] for a buffer-input [intent]; the returned frame may be reused by the next call. */
    fun frame(intent: TrialIntent, index: Int): TrialFrame

    /** True once a GL Surface source is wired (v1: never). */
    val surfaceAvailable: Boolean get() = false
}

/**
 * The trial runner. [trial] runs every candidate (no cache read) and
 * stores each non-transient result; [bestFor] answers from the cache
 * first and runs only the candidates it has no stored verdict for,
 * stopping at the first Pass. Both are plain blocking work behind
 * `suspend`: the caller picks the dispatcher (never the main thread).
 */
class EncoderTrialProbe(
    private val codecs: CodecFactory,
    private val frames: TrialFrameSource,
    private val store: EncoderTrialStore,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {

    suspend fun trial(intent: TrialIntent): List<TrialResult> =
        codecs.candidates(intent).map { name -> runAndStore(name, intent) }

    suspend fun bestFor(intent: TrialIntent): TrialResult.Pass? {
        for (name in codecs.candidates(intent)) {
            when (val cached = store.get(name, intent)) {
                is TrialResult.Pass -> return cached
                is TrialResult.Fail -> continue
                null -> Unit
            }
            val r = runAndStore(name, intent)
            if (r is TrialResult.Pass) return r
        }
        return null
    }

    private fun runAndStore(name: String, intent: TrialIntent): TrialResult {
        if (intent.input == TrialInput.SURFACE && !frames.surfaceAvailable) {
            // Framework limitation, not a device verdict: never stored.
            return TrialResult.Fail(name, TrialResult.Stage.CONFIGURE, SURFACE_NOT_WIRED, transient = false)
        }
        val r = runOne(name, intent)
        store.put(intent, r)
        return r
    }

    /** One candidate through every stage; the first throwing stage names the Fail. */
    internal fun runOne(name: String, intent: TrialIntent): TrialResult {
        val t0 = clockMs()
        var stage = TrialResult.Stage.CONFIGURE
        // No temp file is a storage problem, not a codec verdict: transient, never cached.
        val file = runCatching { codecs.tempFile() }
            .getOrElse { return TrialResult.Fail(name, stage, it.message, transient = true) }
        var encoder: TrialEncoder? = null
        try {
            val enc = codecs.encoder(name).also { encoder = it }
            enc.configure(intent)
            stage = TrialResult.Stage.START
            enc.start()
            stage = TrialResult.Stage.FEED
            for (i in 0 until FRAMES) enc.feed(frames.frame(intent, i), intent.rate.frameToUs(i.toLong()))
            stage = TrialResult.Stage.DRAIN
            val stream = enc.finish()
            if (stream.samples.isEmpty()) {
                return TrialResult.Fail(name, stage, "no coded samples", transient = false)
            }
            runCatching { enc.close() }
            encoder = null
            stage = TrialResult.Stage.MUX
            codecs.mux(file, stream)
            stage = TrialResult.Stage.DECODE_BACK
            val decoded = codecs.decodeBack(file, intent)
            stage = TrialResult.Stage.VERIFY
            val v = TrialVerifier.verify(intent, decoded)
            if (v.reason != null) return TrialResult.Fail(name, stage, v.reason, transient = false)
            return TrialResult.Pass(
                codecName = name,
                outFormat = stream.format.describe(),
                decodedBitDepth = decoded.bitDepth,
                cicp = decoded.cicp,
                rampMonotonic = v.rampMonotonic,
                ms = clockMs() - t0,
            )
        } catch (t: Throwable) {
            if (t is InterruptedException) throw t
            return fail(name, stage, t)
        } finally {
            encoder?.let { runCatching { it.close() } }
            runCatching { file.delete() }
        }
    }

    private fun fail(name: String, stage: TrialResult.Stage, t: Throwable): TrialResult.Fail {
        val e = codecs.classify(t)
        return TrialResult.Fail(name, stage, e.diagnostic, e.transient)
    }

    companion object {
        /** Bump when the pattern, the stages or the verification change: every stored verdict is re-earned. */
        const val PROBE_VERSION = 1
        const val FRAMES = 16
        const val SURFACE_NOT_WIRED = "surface input not wired"
    }
}

/** The decode-back checks (pure). */
object TrialVerifier {

    /** [reason] null = verified. */
    class Outcome(val reason: String?, val rampMonotonic: Boolean)

    /** Monotonic tolerance, in decoded LSB. */
    const val TOLERANCE_LSB = 2

    fun verify(intent: TrialIntent, d: DecodedTrial): Outcome {
        if (d.bitDepth != intent.bitDepth) return Outcome("decoded ${d.bitDepth}-bit, asked ${intent.bitDepth}-bit", false)
        cicpMismatch(intent.transfer, d.cicp)?.let { return Outcome(it, false) }
        if (d.ptsUs.size != EncoderTrialProbe.FRAMES) {
            return Outcome("decoded ${d.ptsUs.size} of ${EncoderTrialProbe.FRAMES} frames", false)
        }
        for (i in 1 until d.ptsUs.size) {
            if (d.ptsUs[i] <= d.ptsUs[i - 1]) return Outcome("pts out of order at frame $i", false)
        }
        val ramp = blocks(d.rampRow)
        val dark = blocks(d.darkRow)
        val minSpan = (if (d.bitDepth == 10) 876 else 219) / 2
        val rampOk = monotonic(ramp) && ramp.isNotEmpty() && ramp.last() - ramp.first() >= minSpan
        val darkOk = monotonic(dark)
        if (!rampOk || !darkOk) {
            return Outcome(if (!rampOk) "grey ramp not monotonic" else "dark ramp not monotonic", false)
        }
        return Outcome(null, true)
    }

    /**
     * Tags must match the ask. A stated-nowhere tag (0) is accepted only for
     * SDR Rec.709 (unspecified = 709 in every player); an HDR trial must
     * carry its BT.2020 + HLG/PQ tags back (the 9f95 wrong-tag lesson).
     */
    fun cicpMismatch(transfer: TrialTransfer, got: Cicp): String? {
        val want = Cicp.expected(transfer)
        val lenient = transfer == TrialTransfer.SDR709
        fun bad(w: Int, g: Int) = g != w && !(lenient && g == 0)
        return if (bad(want.standard, got.standard) || bad(want.transfer, got.transfer) || bad(want.range, got.range)) {
            "colour tags ${got.standard}/${got.transfer}/${got.range}, asked ${want.standard}/${want.transfer}/${want.range}"
        } else {
            null
        }
    }

    /** Row averaged in 64 blocks (compression noise inside a block does not count). */
    internal fun blocks(row: IntArray): IntArray {
        if (row.isEmpty()) return row
        val n = minOf(64, row.size)
        return IntArray(n) { b ->
            val from = b * row.size / n
            val to = maxOf(from + 1, (b + 1) * row.size / n)
            var s = 0L
            for (i in from until to) s += row[i]
            Math.round(s.toDouble() / (to - from)).toInt()
        }
    }

    internal fun monotonic(v: IntArray): Boolean {
        for (i in 1 until v.size) if (v[i] < v[i - 1] - TOLERANCE_LSB) return false
        return true
    }
}

/**
 * The trial pattern (pure), four horizontal bands of planar 10-bit
 * limited-range BT.2020 Y'CbCr:
 *  0. grey ramp Y 64→940, neutral chroma;
 *  1. four saturated BT.2020 patches (red, green, blue, yellow);
 *  2. single-sample chroma lines (Cb max / Cr min every 4th chroma
 *     column) plus a 16-pixel white marker that moves per frame (so the
 *     stream has real temporal change);
 *  3. dark ramp Y 64→128.
 * 8-bit inputs take the same values >> 2. The decode-back reads the
 * centre rows of bands 0 and 3 ([rampRow] / [darkRow]).
 */
class TrialPattern : TrialFrameSource {

    private var cached: TrialFrame? = null
    private var markerX = -1

    override fun frame(intent: TrialIntent, index: Int): TrialFrame {
        val f = cached?.takeIf { it.width == intent.width && it.height == intent.height && it.chroma == intent.chroma }
            ?: base(intent.width, intent.height, intent.chroma).also { cached = it; markerX = -1 }
        moveMarker(f, index)
        return f
    }

    private fun moveMarker(f: TrialFrame, index: Int) {
        val (y0, y1) = band(f.height, 2)
        val size = minOf(16, f.width, y1 - y0)
        if (size <= 0) return
        val span = maxOf(1, f.width - size + 1)
        if (markerX >= 0) fillLuma(f, markerX, y0, size, MID_Y.toShort())
        markerX = (index * size) % span
        fillLuma(f, markerX, y0, size, 940)
    }

    private fun fillLuma(f: TrialFrame, x0: Int, y0: Int, size: Int, v: Short) {
        for (y in y0 until minOf(f.height, y0 + size)) {
            java.util.Arrays.fill(f.planes, y * f.width + x0, y * f.width + minOf(f.width, x0 + size), v)
        }
    }

    companion object {
        private const val MID_Y = 502

        /** Rows [from, to) of band [i] (of 4). */
        fun band(height: Int, i: Int): Pair<Int, Int> = (height * i / 4) to (height * (i + 1) / 4)

        fun rampRow(height: Int): Int = band(height, 0).let { (a, b) -> (a + b) / 2 }
        fun darkRow(height: Int): Int = band(height, 3).let { (a, b) -> (a + b) / 2 }

        private const val KR = 0.2627
        private const val KB = 0.0593

        /** 10-bit limited Y'CbCr of a BT.2020 R'G'B' triple (0..1). */
        fun ycc(r: Double, g: Double, b: Double): IntArray {
            val y = KR * r + (1 - KR - KB) * g + KB * b
            val cb = (b - y) / (2 * (1 - KB))
            val cr = (r - y) / (2 * (1 - KR))
            return intArrayOf(
                Math.round(64 + 876 * y).toInt().coerceIn(64, 940),
                Math.round(512 + 896 * cb).toInt().coerceIn(64, 960),
                Math.round(512 + 896 * cr).toInt().coerceIn(64, 960),
            )
        }

        fun base(w: Int, h: Int, chroma: Chroma): TrialFrame {
            val cw = (w + 1) / 2
            val ch = if (chroma == Chroma.C422) h else (h + 1) / 2
            val p = ShortArray(w * h + 2 * cw * ch)
            val cbBase = w * h
            val crBase = cbBase + cw * ch
            val patches = arrayOf(ycc(1.0, 0.0, 0.0), ycc(0.0, 1.0, 0.0), ycc(0.0, 0.0, 1.0), ycc(1.0, 1.0, 0.0))
            fun bandOf(y: Int): Int = minOf(3, y * 4 / h)
            for (y in 0 until h) {
                val band = bandOf(y)
                for (x in 0 until w) {
                    val t = if (w > 1) x.toDouble() / (w - 1) else 0.0
                    p[y * w + x] = when (band) {
                        0 -> Math.round(64 + 876 * t).toInt()
                        1 -> patches[minOf(3, x * 4 / w)][0]
                        2 -> MID_Y
                        else -> Math.round(64 + 64 * t).toInt()
                    }.toShort()
                }
            }
            for (cy in 0 until ch) {
                val lumaY = if (chroma == Chroma.C422) cy else minOf(h - 1, cy * 2)
                val band = bandOf(lumaY)
                for (cx in 0 until cw) {
                    var cb = 512
                    var cr = 512
                    when (band) {
                        1 -> patches[minOf(3, cx * 2 * 4 / w)].let { cb = it[1]; cr = it[2] }
                        2 -> if (cx % 4 == 0) { cb = 960; cr = 64 }
                        else -> Unit
                    }
                    p[cbBase + cy * cw + cx] = cb.toShort()
                    p[crBase + cy * cw + cx] = cr.toShort()
                }
            }
            return TrialFrame(w, h, chroma, p)
        }
    }
}
