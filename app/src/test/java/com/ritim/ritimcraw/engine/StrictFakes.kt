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

/**
 * STRICT PowerManager.WakeLock rules (brief 09, 2026-11-28 — the same
 * discipline StrictCodecLifecycle gives MediaCodec, applied to the wake
 * lock seam the export/proxy services hold).
 *
 * THE REAL RULES this models (PowerManager.WakeLock, AOSP):
 *  - `acquire(timeoutMs)` with a positive timeout is the app-recommended
 *    form; `acquire()` (no timeout) is the forever-hold the battery
 *    team flags. The strict fake REJECTS a non-positive timeout —
 *    production code must never hold a lock without the safety net;
 *  - `release()` on an un-held lock is a WARNING in logcat ("already
 *    released"), NOT an exception — so the fake records it as a
 *    benign event and NEVER throws (the brief's "alınmadan release →
 *    hata değil");
 *  - a LEAK — acquire without a matching release before the test
 *    finishes — is exactly the bug the real platform only surfaces in
 *    `dumpsys power` hours later. The fake surfaces it HERE:
 *    [assertNoLeaks] / [leakedAcquires] let a test fail the moment a
 *    code path forgets the release;
 *  - a reference-counted double-acquire keeps a real lock held after one
 *    release — the fake rejects the second acquire (the app's own
 *    contract: one acquire per service, never ref-counted).
 */
class StrictWakeLock {

    /** One recorded call, in order (the leak test's evidence trail). */
    sealed interface Event {
        val timeoutMs: Long?
        data class Acquire(override val timeoutMs: Long) : Event
        data class Release(val heldAtRelease: Boolean) : Event {
            override val timeoutMs: Long? = null
        }
    }

    private val events = mutableListOf<Event>()
    private var held = false

    /** The strict acquire: rejects a non-positive timeout and a double. */
    fun acquire(timeoutMs: Long) {
        check(timeoutMs > 0) {
            "wake lock acquire without a positive timeout — the forever-hold " +
                "the real PowerManager flags in dumpsys power"
        }
        check(!held) {
            "wake lock acquired twice — the app's contract is one acquire " +
                "per service (a ref-counted lock stays held after one release)"
        }
        held = true
        events.add(Event.Acquire(timeoutMs))
    }

    /**
     * The platform rule: releasing an un-held lock is logcat's
     * "already released" warning, never an exception. Recorded as a
     * benign event so tests can pin the idempotence honestly.
     */
    fun release() {
        val wasHeld = held
        held = false
        events.add(Event.Release(wasHeld))
    }

    val isHeld: Boolean get() = held

    /** Every call in order (tests assert exact sequences). */
    fun calls(): List<Event> = events.toList()

    /**
     * LEAK DETECTION: the count of acquires that were never followed by a
     * release that actually un-held them. The brief's core requirement —
     * "sızıntı testi: her yolda release" — asserts 0.
     */
    fun leakedAcquires(): Int = events.count { it is Event.Acquire } -
        events.count { it is Event.Release && it.heldAtRelease }

    /** The test-end assertion: fail with the call trail when a path leaked. */
    fun assertNoLeaks() {
        val leaked = leakedAcquires()
        check(leaked == 0) {
            "wake lock leaked ($leaked acquire(s) never released) — events: $events"
        }
    }
}

/**
 * The [com.ritim.ritimcraw.export.WakeLockHandle] adapter over
 * [StrictWakeLock]: the fake the ServiceWakeLock/Service tests inject, so
 * the REAL rule engine (the production ServiceWakeLock class) runs against
 * the strict platform rules instead of a permissive stub.
 */
class StrictWakeLockHandle(
    val strict: StrictWakeLock = StrictWakeLock(),
) : com.ritim.ritimcraw.export.WakeLockHandle {

    override fun acquire(timeoutMs: Long) = strict.acquire(timeoutMs)

    override fun release() = strict.release()

    override val isHeld: Boolean get() = strict.isHeld
}
