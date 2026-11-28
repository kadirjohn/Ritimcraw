package com.ritim.ritimcraw.engine

/**
 * STRICT hardware-like fake rules shared by every JVM test double that
 * stands in for an Android media class (brief 08, 2026-11-28).
 *
 * WHY THIS FILE EXISTS: the 2026-11-27 device tour broke three times while
 * the unit tests stayed green, because the fakes skipped the very rules the
 * real hardware enforces:
 *  1. a decoder used before `configure` (real MediaCodec: "configure the
 *     decoder first" IllegalStateException; the fake just accepted it);
 *  2. a 10-bit source decoded as P010 16-bit words read as single bytes
 *     (the fake always emitted 8-bit planes);
 *  3. `signalEndOfInputStream` on a buffer-input encoder (real codec
 *     throws; the fake accepted it).
 *
 * The helpers below are the ONE place those rules live so every fake picks
 * them up identically. A fake that wants the rules composes
 * [StrictCodecLifecycle]; the P010 plane shape comes from [StrictP010].
 */

/**
 * The MediaCodec usage-order state machine: created -> configured (once) ->
 * started -> [running] -> released. Every transition guard mirrors what the
 * real codec throws (IllegalStateException with the same class of message),
 * so production code that skips a step fails in the JVM test the same way
 * it fails on the device.
 *
 * The states a test double actually needs:
 *  - `configure` twice -> IllegalStateException ("configure can be called
 *    once; use a new codec" — MediaCodecFrameDecoder's own check wording);
 *  - `queueSample`/`queueEos`/`dequeueFrame` before configure ->
 *    IllegalStateException("configure the decoder first" — the real
 *    adapter's own wording, so a regression reads identically);
 *  - anything after `release` -> IllegalStateException("codec released").
 */
class StrictCodecLifecycle {

    private enum class Phase { CREATED, CONFIGURED, RELEASED }

    private var phase = Phase.CREATED

    val configuredOnce: Boolean get() = phase != Phase.CREATED

    /** A double calls this INSIDE its configure() before doing anything. */
    fun enterConfigure() {
        checkNotReleased()
        check(phase != Phase.CONFIGURED) { "configure can be called once; use a new decoder" }
    }

    /** A double calls this at the END of a successful configure(). */
    fun configureDone() {
        phase = Phase.CONFIGURED
    }

    /** The guard for every queue/dequeue/flush call. */
    fun requireConfigured(where: String = "queue") {
        checkNotReleased()
        check(phase == Phase.CONFIGURED) { "configure the decoder first ($where)" }
    }

    /** The guard for a flush: real MediaCodec allows flush after start only,
     * but the app's adapter contract (EncodedFrameDecoder.flush) is callable
     * post-configure; the strict rule kept here is "not after release". */
    fun requireAlive(where: String = "flush") {
        checkNotReleased()
    }

    fun release() {
        phase = Phase.RELEASED
    }

    private fun checkNotReleased() {
        check(phase != Phase.RELEASED) { "the decoder was released" }
    }
}

/**
 * The P010 plane geometry a real 10-bit decoder delivers (the brief's
 * finding 2): every sample is a 16-bit LITTLE-ENDIAN word with 10
 * significant bits, luma pixelStride 2, chroma interleaved with pixelStride
 * 4 (2 words). A consumer that assumes one byte per sample reads noise —
 * exactly the device break this fake exists to reproduce in the JVM.
 */
object StrictP010 {

    /**
     * A P010-shaped frame of [width]x[height] whose samples all carry the
     * 10-bit value [value] (high bits; the low 6 bits are zero, like a real
     * decoder's output of a full-range signal). The layout is the pooled
     * adapter's shape the GPU door takes: one interleaved chroma array, V
     * the same buffer at +2.
     */
    fun planes(ptsUs: Long, width: Int, height: Int, value: Int): YuvPlanes {
        val bps = 2
        val cw = (width + 1) / 2
        val ch = (height + 1) / 2
        val word = ((value and 0x3FF) shl 6).toShort() // 10 significant bits, top of the 16
        val y = ByteArray(width * height * bps)
        val c = ByteArray(cw * ch * 2 * bps)
        var yi = 0
        for (i in 0 until width * height) {
            y[yi++] = (word.toInt() and 0xFF).toByte()
            y[yi++] = ((word.toInt() shr 8) and 0xFF).toByte()
        }
        var ci = 0
        for (i in 0 until cw * ch * 2) {
            c[ci++] = (word.toInt() and 0xFF).toByte()
            c[ci++] = ((word.toInt() shr 8) and 0xFF).toByte()
        }
        return YuvPlanes(
            ptsUs = ptsUs,
            width = width,
            height = height,
            y = YuvPlane(y, 0, width * bps, bps),
            u = YuvPlane(c, 0, cw * 2 * bps, 2 * bps),
            v = YuvPlane(c, bps, cw * 2 * bps, 2 * bps),
            bitDepth = 10,
        )
    }
}
