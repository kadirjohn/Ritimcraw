package com.ritim.ritimcraw.export

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import com.ritim.ritimcraw.util.FeatureFlags

/**
 * (perf-encoder-prewarm) The ENCODER PREWARM layer — the Rawr 17U
 * `video-encoder-prewarm.md` idea adapted to Ritimcraw's two
 * "the user waits while a codec opens" moments: the FIRST proxy build
 * and the FIRST export's "preparing" phase. On the Xiaomi 15 Ultra the
 * platform HEVC encoder's create + configure + input Surface costs
 * ~70 ms of a ~480 ms start (Rawr's own 4K24 Open Gate trace); here the
 * same bring-up runs INSIDE the job the user is watching, so hiding it
 * in idle time shortens the phase the progress UI shows.
 *
 * THE SAFETY RULES (the brief's own, from the 2026-11-27 MCRAW proxy
 * encoder death — "Failed to query component interface for required
 * system resources: 6" when two codec instances competed):
 *  - ONE slot, ONE hardware session: the pool never holds a second
 *    entry, so a running job plus a warm entry is at most two codecs,
 *    and after a job ends only the warm one exists (the Rawr
 *    "never during a recording" rule — [refill] is called by the job's
 *    OWN runner only after its codec is released);
 *  - EXACT spec match: a pooled codec is handed over ONLY for the same
 *    MIME, dimensions, bitrate, frame-rate hint, keyframe interval and
 *    10-bit-ness it was configured with — any difference is an honest
 *    [EncoderWarmupPolicy.Miss] and the caller opens its own codec (the
 *    normal path, byte-identical). No reconfigure-reuse in this version:
 *    a started-once codec's reconfigure behavior is device-dependent,
 *    and the wrong-config risk is not worth ~30 ms;
 *  - NEVER a crash, never a block: every pool operation is a
 *    best-effort try — a refused create, a rejected configure, a
 *    resource death simply empties the slot and the next job takes the
 *    normal path (the honest fallback, reported in the log);
 *  - a never-started codec is freed without a surface drain (Rawr's
 *    release note: an un-started MediaCodec.release is cheap).
 *
 * `AMediaCodec_start` is NOT part of the warm (the Rawr decision, kept):
 * it runs in the job's own `take` sequence — the existing bring-up
 * order in [MediaCodecMp4Writer] / [ProxyMcrawEncoder] is unchanged, the
 * create step just answers from the pool first.
 *
 * Layer split (the repo's thin-adapter contract):
 *  - [EncoderWarmupSpec] + [EncoderWarmupPolicy] are PURE — JVM table
 *    tests pin every hit/miss/discard decision;
 *  - [EncoderWarmupTrace] is pure line formatting (the stable
 *    "ritim-prewarm" tag, the owner's grep handle);
 *  - [EncoderWarmupPool] is the Android edge — MediaCodec's real
 *    lifecycle, guarded so no JVM test ever loads it.
 */
object EncoderWarmup {

    /** The one tag the owner greps (`adb logcat -s ritim-prewarm`). */
    const val TAG = "ritim-prewarm"

    /**
     * How long a warm entry is trusted, milliseconds (the Rawr 90 s
     * rule, lengthened for this app's pace: a library import, a first
     * look at clips and the first proxy/export tap land well past 90 s
     * after launch — the entry would expire before its first user).
     */
    const val TTL_MS = 120_000L

    /**
     * The app-open warm's frame-rate guess: the reference fps both
     * bitrate tables already use ([ProxyGpuSpec.REFERENCE_FPS] /
     * [BitrateTable]'s own 30-based formula) — the common first clip
     * shape on this device.
     */
    const val DEFAULT_FPS_HINT = 30
}

/**
 * The exact identity of one warmable codec configuration — every field
 * the encoder's MediaFormat carries BEFORE start (the ones a mismatch
 * would bake into the job's stream). Two specs equal ⟺ a codec
 * configured for one may serve the other with byte-identical behavior.
 */
data class EncoderWarmupSpec(
    val mime: String,
    val width: Int,
    val height: Int,
    val bitrateBps: Int,
    /** KEY_FRAME_RATE as the integer hint the encoders are configured with. */
    val frameRateHint: Int,
    /** KEY_I_FRAME_INTERVAL, seconds. */
    val keyframeIntervalSec: Float,
    /** True = the HEVC Main10 profile + 10-bit (COLOR_FormatSurface path). */
    val tenBitMain10: Boolean,
) {
    init {
        require(width > 0 && height > 0) { "empty frame (${width}x$height)" }
        require(bitrateBps > 0) { "bitrate must be positive: $bitrateBps" }
        require(frameRateHint > 0) { "frameRateHint must be positive: $frameRateHint" }
        require(keyframeIntervalSec > 0f) { "keyframeIntervalSec must be positive: $keyframeIntervalSec" }
    }

    /**
     * The one-line trace form: every field, stable order, the owner's
     * A/B reads `spec=hevc 1080x1920 br=8400000 fps=30 kfi=0.5 m10`.
     */
    fun specLine(): String =
        "${mime.substringAfter('/')}-${width}x${height} br=$bitrateBps fps=$frameRateHint " +
            "kfi=$keyframeIntervalSec${if (tenBitMain10) " m10" else ""}"
}

/**
 * The SINGLE-slot decision table — pure, clock-injected, no state of
 * its own (the pool holds the slot; this object answers what to do with
 * it). Every branch is a JVM table test:
 *  - empty slot -> [Miss] reason=empty;
 *  - held spec EQUALS the request and the entry is young -> [Take];
 *  - held spec differs -> the held entry is DISCARDED (reason=mismatch)
 *    and the request is an honest [Miss] (reason=mismatch — the caller
 *    opens its own codec);
 *  - the entry's age is past [EncoderWarmup.TTL_MS] -> discarded
 *    (reason=expired), honest [Miss] (reason=expired).
 */
object EncoderWarmupPolicy {

    /** The take decision for one requested spec against the slot's state. */
    sealed interface Verdict {
        /** The held entry matched: hand the codec over, empty the slot. */
        data class Hit(val spec: EncoderWarmupSpec, val ageMs: Long) : Verdict
        data class Miss(val reason: Reason, val held: EncoderWarmupSpec?) : Verdict {
            enum class Reason { EMPTY, MISMATCH, EXPIRED }
        }
    }

    /**
     * The take decision for one requested spec against the slot's state.
     * [held] null = the slot is empty; [ageMs] is the held entry's age.
     * An entry past the TTL is EXPIRED whatever else is true of it (the
     * pool would have had to rebuild it anyway) — expiry is checked
     * BEFORE the spec comparison.
     */
    fun take(
        held: EncoderWarmupSpec?,
        ageMs: Long,
        requested: EncoderWarmupSpec,
    ): Verdict = when {
        held == null -> Verdict.Miss(Verdict.Miss.Reason.EMPTY, null)
        ageMs > EncoderWarmup.TTL_MS -> Verdict.Miss(Verdict.Miss.Reason.EXPIRED, held)
        held != requested -> Verdict.Miss(Verdict.Miss.Reason.MISMATCH, held)
        else -> Verdict.Hit(held, ageMs)
    }

    /** True when the held entry is past the TTL and should be dropped. */
    fun expired(ageMs: Long): Boolean = ageMs > EncoderWarmup.TTL_MS
}

/** The trace lines, pure formatting (RenderTrace's contract, no Android types). */
object EncoderWarmupTrace {

    fun prewarm(spec: EncoderWarmupSpec): String =
        "warm spec=${spec.specLine()}"

    fun prewarmFailed(cause: String): String =
        "warm failed reason=$cause"

    fun taken(spec: EncoderWarmupSpec, ageMs: Long): String =
        "take hit spec=${spec.specLine()} ageMs=$ageMs"

    fun missed(requested: EncoderWarmupSpec, reason: String): String =
        "take miss reason=$reason spec=${requested.specLine()}"

    fun released(cause: String): String =
        "release reason=$cause"
}

/**
 * The Android edge of the prewarm — the ONE-slot pool holding a
 * CONFIGURED, NEVER-STARTED MediaCodec. Device-gated: no JVM test ever
 * touches this object (the thin-adapter contract; the pure twin above
 * carries every decision). Thread model: [prewarm] runs on its own
 * background thread (the app-open warm), [take] on the job's thread —
 * one lock covers the slot and the codec, and take is O(1) so it never
 * blocks the job's start measurably.
 *
 * THE HONEST FALLBACK, every method: any refusal (create, configure,
 * the platform reclaiming the session) empties the slot and answers the
 * neutral null — the caller's normal path runs unchanged, one trace
 * line says why. NEVER a crash, never a retry loop.
 */
object EncoderWarmupPool {

    private class Slot(
        val codec: MediaCodec,
        val spec: EncoderWarmupSpec,
        val bornAtMs: Long,
    )

    private val lock = Any()

    @Volatile
    private var slot: Slot? = null

    /** The debug property gate: read once per process, only DEBUG builds. */
    private val enabled: Boolean by lazy {
        FeatureFlags.resolvePrewarmEnabled(
            com.ritim.ritimcraw.BuildConfig.DEBUG,
        ) {
            readSystemProperty("debug.ritim.prewarm")
        }
    }

    /**
     * True when the pool may act at all (the gate the wired side checks
     * before offering a refill; a take on a disabled pool is always a
     * miss and drops any held entry — the Rawr gate-off rule).
     */
    fun isEnabled(): Boolean = enabled

    /**
     * Opens and configures ONE codec for [spec] in the background and
     * parks it in the slot. Any existing entry is released FIRST (one
     * slot, one hardware session). A failure is logged and leaves the
     * slot empty — the next job's normal path is the fallback.
     *
     * NOT called while any job holds an encoder (the callers' own
     * discipline: app open, or after a job's codec was released).
     */
    fun prewarm(spec: EncoderWarmupSpec) {
        if (!enabled) return
        synchronized(lock) {
            dropLocked("refill")
        }
        val codec = try {
            createConfigured(spec)
        } catch (e: Exception) {
            trace(EncoderWarmupTrace.prewarmFailed(e.message ?: e.javaClass.simpleName))
            return
        }
        synchronized(lock) {
            if (slot != null) {
                // Lost a race with another prewarm: keep ONE session, drop the new one.
                runCatching { codec.release() }
                return
            }
            slot = Slot(codec, spec, System.currentTimeMillis())
        }
        trace(EncoderWarmupTrace.prewarm(spec))
    }

    /**
     * The job's door: hands over the held codec when the slot holds an
     * EXACT match for [spec] that is still young; anything else empties
     * or ignores the slot and answers null — the caller opens its own
     * codec (the normal path, unchanged). The returned codec is
     * configured and ready for the caller's createInputSurface/start
     * sequence; its ownership transfers with the return.
     */
    fun take(spec: EncoderWarmupSpec): MediaCodec? {
        if (!enabled) {
            synchronized(lock) { dropLocked("gate-off") }
            return null
        }
        val held: Slot
        synchronized(lock) {
            held = slot ?: run {
                trace(EncoderWarmupTrace.missed(spec, "empty"))
                return null
            }
            slot = null
        }
        val ageMs = System.currentTimeMillis() - held.bornAtMs
        return when (val decision = EncoderWarmupPolicy.take(held.spec, ageMs, spec)) {
            is EncoderWarmupPolicy.Verdict.Hit -> {
                trace(EncoderWarmupTrace.taken(held.spec, decision.ageMs))
                held.codec
            }
            is EncoderWarmupPolicy.Verdict.Miss -> {
                // The entry is unusable for THIS job: free it (never hand
                // a wrong-configured codec to anyone) and report the miss.
                runCatching { held.codec.release() }
                trace(EncoderWarmupTrace.released(decision.reason.name.lowercase()))
                trace(EncoderWarmupTrace.missed(spec, decision.reason.name.lowercase()))
                null
            }
        }
    }

    /**
     * The after-job refill (the Rawr "refill after a stop" rule): the
     * job that JUST finished with [spec] posts a warm for the NEXT job
     * of the same shape. Runs on the caller's background executor —
     * never on the job's own thread, and only once the job's codec is
     * released (the callers' discipline).
     */
    fun refill(spec: EncoderWarmupSpec) {
        if (!enabled) return
        prewarm(spec)
    }

    /** Empties the slot (app teardown; the entry is freed without a drain — it was never started). */
    fun clear() {
        synchronized(lock) { dropLocked("clear") }
    }

    // ---- internals ----

    private fun dropLocked(cause: String) {
        val s = slot ?: return
        slot = null
        runCatching { s.codec.release() }
        trace(EncoderWarmupTrace.released(cause))
    }

    /**
     * The real bring-up: create + configure, the EXACT format the job
     * paths build (COLOR_FormatSurface — the prewarm serves the
     * Surface-input encoders, the only warmable shape in this app: both
     * the MCRAW proxy and the export's GPU paths are Surface-input;
     * buffer-input AVC jobs simply never match a warm entry).
     */
    private fun createConfigured(spec: EncoderWarmupSpec): MediaCodec {
        val f = MediaFormat.createVideoFormat(spec.mime, spec.width, spec.height)
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        f.setInteger(MediaFormat.KEY_BIT_RATE, spec.bitrateBps)
        f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        f.setInteger(MediaFormat.KEY_FRAME_RATE, spec.frameRateHint)
        f.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, spec.keyframeIntervalSec)
        if (spec.tenBitMain10 && spec.mime == "video/hevc") {
            f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
        }
        val codec = MediaCodec.createEncoderByType(spec.mime)
        try {
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            runCatching { codec.release() }
            throw e
        }
        return codec
    }

    private fun trace(line: String) {
        if (!com.ritim.ritimcraw.BuildConfig.DEBUG) return
        runCatching { android.util.Log.i(EncoderWarmup.TAG, line) }
    }

    /** The FeatureFlags readSystemProperty twin (debug-only reflection, no R8 keep rule). */
    private fun readSystemProperty(name: String): String? = runCatching {
        ClassLoader.getSystemClassLoader().loadClass("android.os.SystemProperties")
            .getMethod("get", String::class.java, String::class.java)
            .invoke(null, name, "") as? String
    }.getOrNull()
}

/**
 * The app-open warm shape (the first entry the pool ever holds): the
 * MCRAW proxy's own most-common ask — HEVC Main10 at the default
 * short-side 1080 portrait grid, the reference 30 fps bitrate, the
 * settings' own 0.5 s keyframe. An export-shaped first job or any other
 * shape honestly misses and refills after that job; the shape is chosen
 * because the PROXY queue is the app's own automatic first encoder
 * consumer (the export waits for the user's settings choices).
 */
object EncoderWarmupDefaults {

    fun mcrawProxyHevc(): EncoderWarmupSpec = EncoderWarmupSpec(
        mime = "video/hevc",
        width = 1080,
        height = 1920,
        bitrateBps = 8_400_000, // ProxyGpuSpec.hevcBitrateBps(30.0) — the reference rate
        frameRateHint = 30,
        keyframeIntervalSec = com.ritim.ritimcraw.proxy.ProxySettings().keyFrameIntervalSec,
        tenBitMain10 = true,
    )
}
