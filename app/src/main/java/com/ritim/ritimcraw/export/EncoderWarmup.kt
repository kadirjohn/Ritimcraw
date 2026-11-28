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
 *    MIME, dimensions, bitrate, frame-rate hint, keyframe interval,
 *    10-bit-ness, COLOR TAGS (standard/range/transfer — the 9f95
 *    device-proven lesson: a wrong-tagged Main10 codec is never handed
 *    over) and bitrate mode it was configured with — any difference is
 *    an honest [EncoderWarmupPolicy.Miss] and the caller opens its own
 *    codec (the normal path, byte-identical). No reconfigure-reuse in
 *    this version: a started-once codec's reconfigure behavior is
 *    device-dependent, and the wrong-config risk is not worth ~30 ms;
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
 *
 * (The 9f95 color lesson, folded into the identity) The COLOR TAGS are
 * identity fields: a Main10 codec configured WITHOUT
 * KEY_COLOR_STANDARD/RANGE/TRANSFER lets c2.qti.hevc.encoder label the
 * container bt2020/smpte2084 — the spurious BT.2020 -> Rec.709 matrix
 * and gamut shift the owner proved on device. They default to the SDR
 * Rec.709/limited triple every SDR encode in this app writes; an
 * HLG/HDR10-shaped ask carries its own tags and honestly MISMATCHES an
 * SDR-tagged warm entry (a wrong-tagged codec is never handed over).
 * [rateMode] is the same rule for KEY_BITRATE_MODE: a CBR ask must not
 * take a VBR-configured codec.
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
    /** KEY_COLOR_STANDARD of the configured codec (BT709=1 / BT2020=6). */
    val colorStandard: Int = MediaFormat.COLOR_STANDARD_BT709,
    /** KEY_COLOR_RANGE of the configured codec (limited=2 everywhere here). */
    val colorRange: Int = MediaFormat.COLOR_RANGE_LIMITED,
    /** KEY_COLOR_TRANSFER of the configured codec (SDR=3 / ST2084=6 / HLG=7). */
    val colorTransfer: Int = MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
    /** KEY_BITRATE_MODE (VBR=1 / CBR=2; CQ needs KEY_QUALITY and is never warmed). */
    val rateMode: Int = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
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
     * The color tags print only when they are NOT the SDR default (the
     * honest-miss line stays the same length for every SDR shape the
     * app warms; an HLG/PQ shape answers why it never matched).
     */
    fun specLine(): String {
        val sdr = colorStandard == MediaFormat.COLOR_STANDARD_BT709 &&
            colorRange == MediaFormat.COLOR_RANGE_LIMITED &&
            colorTransfer == MediaFormat.COLOR_TRANSFER_SDR_VIDEO
        val tags = if (sdr) "" else " cstd=$colorStandard/rng=$colorRange/xfer=$colorTransfer"
        val mode = if (rateMode == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR) "" else " rm=$rateMode"
        return "${mime.substringAfter('/')}-${width}x${height} br=$bitrateBps fps=$frameRateHint " +
            "kfi=$keyframeIntervalSec${if (tenBitMain10) " m10" else ""}$tags$mode"
    }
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
     *
     * THE TAKE CONTRACT (the callers' rule, both [MediaCodecMp4Writer]
     * and [ProxyMcrawEncoder]): a returned codec arrives CONFIGURED with
     * the exact format the caller's own path would have built
     * (createConfigured mirrors it field for field) — the caller SKIPS
     * its own configure and goes straight to createInputSurface/start.
     * A second configure on a Configured-state codec is the
     * IllegalStateException MediaCodec forbids, so the caller MUST NOT
     * re-configure a returned codec (the pool-hit export path would die
     * at CODEC_CONFIG and dump the job into the CPU restart).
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
     *
     * (the 9f95 color lesson) The Main10 branch sets the SAME color tags
     * and the SAME KEY_LEVEL ProxyMcrawEncoder.createEncoder sets —
     * field-for-field, no re-derived constants: an untagged Main10
     * format makes c2.qti.hevc.encoder label the container
     * bt2020/smpte2084 and the playback folds a spurious BT.2020 ->
     * Rec.709 matrix (the owner's device-proven gamut shift). A codec
     * configured here is handed to a job whose spec equals the warm
     * spec, so the FORMAT the job would have built must be the one this
     * configure sent — the pool format and ProxyMcrawEncoder's own
     * format are the same object in different hands.
     */
    private fun createConfigured(spec: EncoderWarmupSpec): MediaCodec {
        val f = MediaFormat.createVideoFormat(spec.mime, spec.width, spec.height)
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        f.setInteger(MediaFormat.KEY_BIT_RATE, spec.bitrateBps)
        f.setInteger(MediaFormat.KEY_BITRATE_MODE, spec.rateMode)
        f.setInteger(MediaFormat.KEY_FRAME_RATE, spec.frameRateHint)
        f.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, spec.keyframeIntervalSec)
        if (spec.tenBitMain10 && spec.mime == "video/hevc") {
            f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
            val level = main10Level()
            if (level != 0) f.setInteger(MediaFormat.KEY_LEVEL, level)
        }
        f.setInteger(MediaFormat.KEY_COLOR_STANDARD, spec.colorStandard)
        f.setInteger(MediaFormat.KEY_COLOR_RANGE, spec.colorRange)
        f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, spec.colorTransfer)
        val codec = MediaCodec.createEncoderByType(spec.mime)
        try {
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            runCatching { codec.release() }
            throw e
        }
        return codec
    }

    /**
     * The HEVC Main10 level some encoder on this device lists — the
     * highest, via media3's [androidx.media3.transformer.EncoderUtil]
     * (cached per process; the device answer, never a guess), exactly
     * the probe [ProxyTransformerEncoder] runs. SHARED with
     * [ProxyMcrawEncoder.main10Level] so the pool's configure and the
     * job's own configure set the SAME level (a level mismatch is a
     * different stream shape). 0 when no encoder supports Main10 or
     * media3 refuses to answer — the caller then omits KEY_LEVEL (the
     * encoder picks its own, the honest fallback; never a guessed
     * number).
     *
     * Android edge only: MediaCodecInfo-backed, guarded by try so no JVM
     * test ever needs it. The PURE half of this decision (whether the
     * level BELONGS in the format) is the tenBitMain10 branch above.
     */
    fun main10Level(): Int = try {
        androidx.media3.transformer.EncoderUtil
            .getSupportedEncoders("video/hevc")
            .firstNotNullOfOrNull { info ->
                val level = androidx.media3.transformer.EncoderUtil.findHighestSupportedEncodingLevel(
                    info, "video/hevc", MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                )
                if (level != androidx.media3.transformer.EncoderUtil.LEVEL_UNSET) level else null
            } ?: 0
    } catch (e: Exception) {
        0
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
