package com.ritim.ritimcraw.engine

import android.graphics.Rect
import com.ritim.ritimcraw.BuildConfig
import com.ritim.ritimcraw.data.RawLevels
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Kotlin view of rawedit::FrameInfo (sprint plan Task 3).
 * cfa: 0=RGGB 1=GRBG 2=GBRG 3=BGGR (rawedit::CfaPattern order).
 */
data class FrameInfoK(
    val ptsUs: Long,
    val width: Int,
    val height: Int,
    val bitDepth: Int,
    val cfa: Int,
    val active: Rect,
    val orientationDeg: Int,
)

/**
 * Kotlin view of rawedit::ContainerIdentity (IN-13 metadata extraction):
 * the container's camera/lens identity keys, with the container's own
 * spellings. Empty string / 0 mean the key is absent — UNKNOWN, never a
 * guess; the extractor maps that onto Field.unknown(). focalLengthMm is
 * RawMeta's 35mm-EQUIVALENT focal (0 = absent), carried here so the
 * identity probe is one read.
 */
data class ContainerIdentityK(
    val uniqueCameraModel: String,
    val deviceModel: String,
    val manufacturer: String,
    val buildModel: String,
    val apertureMm: Double,
    val focalLengthMm: Double,
)

/**
 * One probed DNG frame (feature-expansion WP 7.3, rawedit::probeDng): the
 * decode shape the indexer checks for consistency across a sequence plus the
 * CinemaDNG time tags. cfa uses the [FrameInfoK.cfa] order; [timeCodes] is
 * the raw 8-byte SMPTE TimeCodes (51043) or null when absent.
 */
data class DngProbeK(
    val width: Int,
    val height: Int,
    val bitsPerSample: Int,
    val compression: Int,
    val cfa: Int,
    val tiled: Boolean,
    val orientationDeg: Int,
    val warnings: Int,
    val activeX: Int,
    val activeY: Int,
    val activeW: Int,
    val activeH: Int,
    val hasFrameRate: Boolean,
    val frameRateNum: Int,
    val frameRateDen: Int,
    val timeCodes: ByteArray?,
) {
    /** The fields every frame of one sequence must share (size, bit depth, CFA, compression). */
    fun sameShape(o: DngProbeK): Boolean =
        width == o.width && height == o.height && bitsPerSample == o.bitsPerSample &&
            cfa == o.cfa && compression == o.compression

    override fun equals(other: Any?): Boolean =
        other is DngProbeK && sameShape(other) && tiled == other.tiled &&
            orientationDeg == other.orientationDeg && warnings == other.warnings &&
            activeX == other.activeX && activeY == other.activeY && activeW == other.activeW &&
            activeH == other.activeH && hasFrameRate == other.hasFrameRate &&
            frameRateNum == other.frameRateNum && frameRateDen == other.frameRateDen &&
            timeCodes.contentEquals(other.timeCodes)

    override fun hashCode(): Int = (width * 31 + height) * 31 + compression

    companion object {
        /** Unpacks the bridge's int[24] (layout in jni_bridge.cpp nativeProbeDng). */
        fun fromWire(a: IntArray): DngProbeK = DngProbeK(
            width = a[0], height = a[1], bitsPerSample = a[2], compression = a[3], cfa = a[4],
            tiled = a[5] != 0, orientationDeg = a[6], warnings = a[7],
            activeX = a[8], activeY = a[9], activeW = a[10], activeH = a[11],
            hasFrameRate = a[12] != 0, frameRateNum = a[13], frameRateDen = a[14],
            timeCodes = if (a[15] != 0) ByteArray(8) { a[16 + it].toByte() } else null,
        )
    }
}

/**
 * Result of a native call. `ok` mirrors rawedit::Result: value is meaningful
 * only when code == 0 (ErrorCode::Ok).
 *
 * codes (rawedit::ErrorCode): 0 ok, 1 truncated, 2 badHeader, 3 ioError,
 * 4 unsupported.
 */
data class NativeResult<T>(
    val code: Int,
    val detail: String,
    val value: T?,
) {
    val ok: Boolean get() = code == 0
}

/**
 * Handle-based wrapper over the JNI bridge to librawedit_jni.so.
 *
 * One NativeSource owns one native rawedit::Source, and one motioncam
 * decoder instance is NOT safe for concurrent use (upstream README) — so
 * every native call is dispatched on a single dedicated engine thread
 * ([engine]), and each call runs to completion before the next starts.
 * Callers get results through the [ExecutorService] they pass in (or use
 * the convenience synchronous methods from that thread).
 *
 * The library may be absent (no NDK build yet); [nativeAvailable] reports
 * that and every method fails cleanly with code 3 (ioError) instead of
 * crashing, so the app shell runs without the .so.
 */
class NativeSource private constructor(
    private val handle: Long,
    private val engine: ExecutorService,
) : AutoCloseable {

    val frameCount: Int
        get() = requireOpen { nativeFrameCount(handle) }

    fun frameInfo(i: Int): FrameInfoK =
        requireOpen { nativeFrameInfo(handle, i) ?: error("frameInfo returned null") }

    fun readFrame(i: Int): ShortArray =
        requireOpen { nativeReadFrame(handle, i) ?: error("readFrame returned null") }

    fun readAudio(): ShortArray =
        requireOpen { nativeReadAudio(handle) ?: error("readAudio returned null") }

    /**
     * WP 7.4: cumulative prefetch / decode counters of a DNG sequence clip,
     * null for MCRAW (and when the ring is off). Safe on any thread.
     */
    fun ioStats(): DngIoStats? =
        if (closed || !nativeAvailable) null else ioStatsOf(handle)

    override fun close() {
        if (!closed) {
            closed = true
            engine.execute { nativeCloseSource(handle) }
            engine.shutdown()
        }
    }

    @Volatile
    private var closed = false

    private fun <T> requireOpen(block: () -> T): T {
        check(!closed) { "NativeSource is closed" }
        if (!nativeAvailable) {
            throw IllegalStateException(nativeUnavailableMessage)
        }
        return block()
    }

    companion object {
        /**
         * True when librawedit_jni.so loaded. While false (no NDK build in
         * this environment), every operation throws IllegalStateException
         * with a recovery message instead of UnsatisfiedLinkError.
         */
        @Volatile
        var nativeAvailable: Boolean = false
            private set

        val nativeUnavailableMessage: String =
            "The native engine is not available in this build (librawedit_jni.so " +
                "not loaded). Recovery: install a build produced with the NDK."

        init {
            try {
                System.loadLibrary("rawedit_jni")
                nativeAvailable = true
                // Debug measurement logging (audit fix 2026-11-12): debug
                // builds get the "ritim-stab" per-settle-render stabilization
                // line (mode, strength, angle, zooms, IMU overlap, or the
                // skip reason); release keeps the native default (off) and
                // never logs.
                if (BuildConfig.DEBUG) nativeSetStabDebugLog(true)
                // Highlight recovery's shader texts (single source of truth in Kotlin; the GPU pipelines
                // compile them lazily on the first recovery draw).
                nativeRegisterRecoveryShaders(
                    GlesShaderSources.HLR_QUAD, GlesShaderSources.HLR_BLOCK, GlesShaderSources.HLR_GRID,
                    GlesShaderSources.HLR_CHROMA, GlesShaderSources.HLR_FILL, GlesShaderSources.HLR_DEMOSAIC,
                )
                // Glitter suppression's encode pass (compiled lazily on the first glitter frame).
                nativeRegisterGlitterShader(GlesShaderSources.GLITTER_ENCODE)
                // Highlights local tone map's base-layer passes (compiled lazily on the first Highlights frame).
                nativeRegisterHighlightsShader(GlesShaderSources.HIGHLIGHTS_BASE)
                // Export sub-stage timing (commit (d)): same gate — debug
                // builds collect the six nativeExportFrameParcel sub-stage slots
                // (decode/temporal/develop/warp/oetf/copy) so the export
                // sample lines can split "native=..ms"; release reads one
                // relaxed atomic per boundary and collects nothing.
                if (BuildConfig.DEBUG) nativeSetExportTiming(true)
                // Window probe (white-window round 2): the same debug
                // gate — debug builds arm the one-shot window-surface
                // readback (the rgb line under "ritim-trace" that decides
                // the white-window class); release keeps the native
                // default (off) and never reads a pixel.
                if (BuildConfig.DEBUG) nativeSetPreviewWindowProbe(true)
            } catch (e: UnsatisfiedLinkError) {
                nativeAvailable = false
            } catch (e: SecurityException) {
                nativeAvailable = false
            }
        }

        /**
         * Opens a clip from a POSIX fd (from SAF). The bridge dups the fd.
         * Returns a failed NativeResult (not an exception) when the file is
         * not a valid MCRAW, with stage + cause + recovery in `detail`.
         */
        fun open(fd: Int): NativeResult<NativeSource> {
            if (!nativeAvailable) {
                return NativeResult(3, nativeUnavailableMessage, null)
            }
            val engine = Executors.newSingleThreadExecutor { r ->
                Thread(r, "rawedit-engine").apply { isDaemon = true }
            }
            // The JNI open itself is fast (reads headers/index); run it on
            // the engine thread too so the decoder is constructed where it
            // is used.
            val task = engine.submit<Pair<Int, String?>> {
                val h = nativeOpenSource(fd)
                if (h == 0L) {
                    Pair(0, null)
                } else {
                    Pair(h.toInt(), null)
                }
            }
            return try {
                val (h, _) = task.get()
                if (h == 0) {
                    engine.shutdown()
                    // Fetch the last error detail from the bridge.
                    NativeResult(2, nativeLastError() ?: "open failed", null)
                } else {
                    NativeResult(0, "", NativeSource(h.toLong(), engine))
                }
            } catch (e: RejectedExecutionException) {
                NativeResult(3, "engine shut down", null)
            } catch (e: java.util.concurrent.ExecutionException) {
                engine.shutdown()
                NativeResult(3, "open: ${e.cause?.message ?: e.message}", null)
            }
        }

        /**
         * Opens a DNG / CinemaDNG sequence (feature-expansion WP 7.3) as a
         * clip, through the same engine-thread + handle model as [open].
         * [provider] hands the native reader one fd per frame file;
         * [slotToFile] is DngSequenceIndex.slotToFile (empty = 1:1);
         * [gapPolicy] 0 = hold, 1 = black. [prefetchBudgetBytes] sizes the
         * WP 7.4 read-ahead ring (default min(256 MB, maxMemory / 4); 0 = off).
         */
        fun openDngSequence(
            provider: DngSequenceFdProvider,
            fps: Double,
            gapPolicy: Int,
            slotToFile: IntArray,
            prefetchBudgetBytes: Long = DngPlaybackAdvisor.prefetchBudgetBytes(Runtime.getRuntime().maxMemory()),
        ): NativeResult<NativeSource> {
            if (!nativeAvailable) return NativeResult(3, nativeUnavailableMessage, null)
            val engine = Executors.newSingleThreadExecutor { r ->
                Thread(r, "rawedit-engine").apply { isDaemon = true }
            }
            return try {
                val h = engine.submit<Long> {
                    nativeOpenDngSequence(
                        provider, provider.frameNumbers, fps, gapPolicy, slotToFile, prefetchBudgetBytes,
                    )
                }.get()
                if (h == 0L) {
                    engine.shutdown()
                    NativeResult(2, nativeLastError() ?: "openDngSequence failed", null)
                } else {
                    NativeResult(0, "", NativeSource(h, engine))
                }
            } catch (e: RejectedExecutionException) {
                NativeResult(3, "engine shut down", null)
            } catch (e: java.util.concurrent.ExecutionException) {
                engine.shutdown()
                NativeResult(3, "openDngSequence: ${e.cause?.message ?: e.message}", null)
            }
        }

        /**
         * Probes one DNG frame (WP 7.3: the indexer's first / middle / last
         * check). Stateless (no clip), safe on any thread; [fd] is not closed.
         */
        fun probeDng(fd: Int): NativeResult<DngProbeK> {
            if (!nativeAvailable) return NativeResult(3, nativeUnavailableMessage, null)
            val a = nativeProbeDng(fd) ?: return NativeResult(2, nativeLastError() ?: "probeDng failed", null)
            return NativeResult(0, "", DngProbeK.fromWire(a))
        }

        // ---- JNI (implemented in app/src/main/cpp/jni_bridge.cpp) ----
        // All external functions are `private`: Kotlin does not append the
        // $app_debug friend-module suffix to private declarations, so the
        // JVM-mangled names match the plain JNI symbols in jni_bridge.cpp
        // in every build type. (internal/ public would mangle to
        // nativeXxx$app_debug in debug builds and UnsatisfiedLinkError.)
        // Cross-module callers go through the wrappers below, not the
        // external declarations themselves.

        @JvmStatic private external fun nativeOpenSource(fd: Int): Long
        @JvmStatic private external fun nativeFrameCount(handle: Long): Int
        @JvmStatic private external fun nativeFrameInfo(handle: Long, i: Int): FrameInfoK?
        @JvmStatic private external fun nativeReadFrame(handle: Long, i: Int): ShortArray?
        @JvmStatic private external fun nativeReadAudio(handle: Long): ShortArray?
        @JvmStatic private external fun nativeCloseSource(handle: Long): Long
        @JvmStatic private external fun nativeLastError(): String?
        @JvmStatic private external fun nativeOpenDngSequence(
            provider: Any, frameNumbers: LongArray, fps: Double, gapPolicy: Int, slotToFile: IntArray,
            prefetchBudget: Long,
        ): Long
        @JvmStatic private external fun nativeIoStats(handle: Long): LongArray?
        @JvmStatic private external fun nativeInstallDngOpener(opener: Any, requestClass: Class<*>)

        /** WP 7.6: hands the bridge the DNG sequence index-fd opener (see [DngClipOpener]). */
        internal fun installDngOpener(opener: DngClipOpener) {
            if (nativeAvailable) runCatching { nativeInstallDngOpener(opener, DngOpenRequest::class.java) }
        }

        /** WP 7.4: [ioStats] by clip handle (a preview session's source); null when absent. */
        fun ioStatsOf(handle: Long): DngIoStats? {
            if (!nativeAvailable) return null
            val a = runCatching { nativeIoStats(handle) }.getOrNull() ?: return null
            return DngIoStats.fromWire(a)
        }
        @JvmStatic private external fun nativeProbeDng(fd: Int): IntArray?
        @JvmStatic private external fun nativeProbeDngReelName(fd: Int): String?

        /** WP 7.5: one DNG frame's ReelName (51081); null when absent. [fd] is not closed. */
        fun probeDngReelName(fd: Int): String? =
            if (!nativeAvailable) null else runCatching { nativeProbeDngReelName(fd) }.getOrNull()

        /**
         * Toggles the debug stabilization measurement line (audit fix
         * 2026-11-12): when on, every settle-class render logs one line
         * under the "ritim-stab" logcat tag — the applied mode/strength,
         * per-frame and max angles, requiredZoom vs appliedZoom, IMU
         * overlap, or the skip reason (off / no-imu / unsynced) when the
         * warp did not apply. Called once from the companion init with
         * BuildConfig.DEBUG, so release builds stay silent.
         */
        @JvmStatic private external fun nativeSetStabDebugLog(enabled: Boolean)
        /** F1-8d: parses/caches the .cube at [path] and returns its node-chain-wire handle (> 0), 0 on failure. */
        @JvmStatic private external fun nativeRegisterNodeLut(path: String): Int
        internal fun jniRegisterNodeLut(path: String): Int =
            if (!nativeAvailable) 0 else runCatching { nativeRegisterNodeLut(path) }.getOrDefault(0)

        @JvmStatic private external fun nativeRegisterRecoveryShaders(
            quad: String, block: String, grid: String, chroma: String, fill: String, demosaic: String,
        )
        @JvmStatic private external fun nativeRegisterGlitterShader(encode: String)
        @JvmStatic private external fun nativeRegisterHighlightsShader(base: String)

        /**
         * Toggles the export sub-stage timing collection (commit (d)):
         * when on, nativeExportFrameParcel records its six internals — decode,
         * temporal NR, develop, gyro warp, OETF+pack, JNI copy — into
         * thread-local slots read by [nativeExportFrameTimingMs]. Called
         * once from the companion init with BuildConfig.DEBUG (the
         * nativeSetStabDebugLog pattern), so release builds collect
         * nothing.
         */
        @JvmStatic private external fun nativeSetExportTiming(enabled: Boolean)

        /**
         * Toggles the optical sync refinement (M5 commit b): when on, a
         * stabilization plan whose anchor estimate is Anchored runs
         * rawedit::refineOffsetOptically ONCE per plan-cache key (~seconds
         * class, ~480px thumbnails) and the refined offset feeds the warp.
         * UNLIKE the two gates above this is a RUNTIME user toggle, not a
         * build gate: the companion init never calls it — the stab sheet's
         * sync-refine switch owns it through [jniSetSyncRefine]. Default
         * off until the owner's on-device A/B (sync=refined vs
         * sync=anchored in the ritim-stab-timing line) proves the refined
         * offset reduces the vibration.
         */
        @JvmStatic private external fun nativeSetSyncRefine(enabled: Boolean)

        /**
         * Toggles the preview stats readback (trace-dims fix 2026-11-14):
         * when on — the DEFAULT, and today's behavior — the GPU preview
         * session runs draw 3 + the mapped-SSBO readback and publishes the
         * real stats pack; when off it skips BOTH entirely (the trace line
         * reads stats=off, the published pack degrades to the honest 1x1
         * fallback for the measurement run). RUNTIME toggle, the
         * nativeSetSyncRefine pattern: the companion init never calls it —
         * native flips the bridge-level atomic per render through the
         * request. The owner's on-device A/B (the stats= ms span with the
         * readback on vs off) isolates the synchronous readback's cost.
         */
        @JvmStatic private external fun nativeSetPreviewStatsEnabled(enabled: Boolean)

        /**
         * Toggles the window probe (white-window round 2, 2026-11-15): the
         * DEBUG-ONLY one-shot readback of the GPU preview's window pass —
         * one glReadPixels 1x1 at the rect center, from the back buffer
         * before the swap, logged once per attach and once per develop
         * resolution under the "ritim-trace" tag. The pragmatic exception
         * to the preview path's no-readback rule: the white window is
         * aspect-dependent (the WIDE clips paint white, the 4:3 healthy),
         * zoom-proof and stats-healthy, and no host-side test can see the
         * window surface — the probe's rgb decides the class (white =
         * the DRAW produced it; black = the letterbox arm; real color =
         * the surface/composition loses it). Companion-init gate, the
         * nativeSetStabDebugLog pattern: called once with
         * BuildConfig.DEBUG, so release builds never read a pixel.
         */
        @JvmStatic private external fun nativeSetPreviewWindowProbe(enabled: Boolean)
        @JvmStatic private external fun nativePreviewGpuNanos(): Long

        /**
         * The app's cumulative preview GPU time in ns (GL timer queries), or
         * -1 when unavailable (no live GPU preview session, no
         * EXT_disjoint_timer_query, or the native library is absent). The
         * system monitor strip samples it once a second.
         */
        internal fun previewGpuNanos(): Long =
            if (!nativeAvailable) -1L else runCatching { nativePreviewGpuNanos() }.getOrDefault(-1L)

        /**
         * The six sub-stage slots of the frame nativeExportFrameParcel just
         * produced, in milliseconds, in the fixed order
         * [decode, temporal, develop, warp, oetf_pack, jni_copy] — or null
         * when the gate is off (release) or nothing was collected.
         * Thread-local like the error accessors: call on the export thread
         * right after a successful nativeExportFrameParcel.
         */
        @JvmStatic private external fun nativeExportFrameTimingMs(): DoubleArray?

        // ---- Preview JNI (decoder -> developThumbnail -> Rec709 -> ARGB) ----
        // Every call must run on the renderer's single engine thread
        // (thread-local error state + one motioncam decoder per Source).

        /**
         * Opens a preview source from fd. Returns
         * [handle, frameCount, firstWidth, firstHeight, firstCfa,
         * firstOrientation, containerWhiteLevel] or null (then
         * [previewLastError] / [previewErrorCode] / [previewErrorStage]
         * say why). containerWhiteLevel is the container RAW white level
         * (the clip info sheet's "RAW white level" row; 0 = unknown).
         */
        @JvmStatic private external fun nativePreviewOpen(fd: Int): IntArray?

        /**
         * Decodes frameIndex through the preview pipeline. Returns
         * [width, height, then w*h ARGB_8888 ints] or null on failure
         * (read the error accessors from the same thread).
         *
         * lutPath/lutStrength (COL-07): the selected .cube's path (null =
         * no LUT — stage 24 bypassed, the old look) and the strength blend
         * ALREADY mapped to rawedit's 0..1 scale (GradeK's percent / 100).
         * A parse failure fails the render with the lut error.
         *
         * noiseReduction/chromaDenoise (DN-01..08): the two denoise
         * strengths at GradeK's native 0..100 scale (the core clamps);
         * 0 = the stage is skipped entirely (the old look).
         *
         * wheel/split (COL-13): the three-band color wheel offsets
         * (unit-disc [-1,1], (0,0) = neutral — stage 18) and the split-tone
         * scalars (hue degrees, -1 = off; balance -100..100 — stage 19),
         * all at GradeK's native scale.
         *
         * lutRole..lutOutTransfer (owner request 2026-11-13, managed LUT
         * interpretations): the selected binding's interpretation as the
         * rawedit enum ordinals (LutInterpK's values, passed straight
         * through — the bridge constructs the rawedit::LutInterpretation
         * from them with no lookup table). ALL FIVE -1 = no binding: the
         * legacy COL-07 stage-24 path, byte-identical. lutRole alone -1
         * (a malformed call) also develops legacy.
         */
        @JvmStatic private external fun nativePreviewRender(
            handle: Long,
            frameIndex: Int,
            exposureEv: Float,
            highlights: Float,
            tempK: Float,
            tint: Float,
            saturation: Float,
            blackPoint: Float,
            whitePoint: Float,
            shadows: Float,
            midtones: Float,
            contrast: Float,
            asShot: Boolean,
            highlightReconstruction: Boolean,
            keepVignetting: Boolean,
            highlightRecovery: Boolean,
            glitterSuppress: Boolean,
            sharpness: Float,
            detail: Float,
            tonemap: Int,
            lutPath: String?,
            lutStrength: Float,
            noiseReduction: Float,
            chromaDenoise: Float,
            temporalNr: Boolean,
            temporalStrength: Float,
            wheelShadowX: Float,
            wheelShadowY: Float,
            wheelMidX: Float,
            wheelMidY: Float,
            wheelHighX: Float,
            wheelHighY: Float,
            splitShadowHue: Float,
            splitHighlightHue: Float,
            splitBalance: Float,
            gyroPath: String?,
            stabMode: Int,
            stabStrength: Float,
            stabZoomLimit: Float,
            stabFocalMm: Float,
            stabTrimMs: Float,
            maxDim: Int,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            chainWire: FloatArray?,
            rawLevelsWhite: Float,
            rawLevelsBlackR: Float,
            rawLevelsBlackGr: Float,
            rawLevelsBlackGb: Float,
            rawLevelsBlackB: Float,
            rawLevelsClipR: Float,
            rawLevelsClipG: Float,
            rawLevelsClipB: Float,
            highlightKneeRef: Float,
            dcpHandle: Int,
            dcpFlags: Int,
        ): IntArray?

        /**
         * Interactive slider render over the persistent session: same output
         * contract as nativePreviewRender, but the bridge caches the handle's
         * last decoded CFA — a render of the SAME frameIndex skips the decode
         * and only re-develops (grade-only change). A frameIndex change
         * decodes and replaces the cache; a reopened handle starts uncached.
         * lutPath/lutStrength as in nativePreviewRender (COL-07);
         * noiseReduction/chromaDenoise as in nativePreviewRender (DN-01..08);
         * the wheel/split-tone package as in nativePreviewRender (COL-13);
         * the stabilization package as in nativePreviewRender (gyro Phase 5);
         * the lutRole..lutOutTransfer binding package as in
         * nativePreviewRender (managed interpretations, 2026-11-13).
         */
        @JvmStatic private external fun nativePreviewSessionRenderCached(
            handle: Long,
            frameIndex: Int,
            exposureEv: Float,
            highlights: Float,
            tempK: Float,
            tint: Float,
            saturation: Float,
            blackPoint: Float,
            whitePoint: Float,
            shadows: Float,
            midtones: Float,
            contrast: Float,
            asShot: Boolean,
            highlightReconstruction: Boolean,
            keepVignetting: Boolean,
            highlightRecovery: Boolean,
            glitterSuppress: Boolean,
            sharpness: Float,
            detail: Float,
            tonemap: Int,
            lutPath: String?,
            lutStrength: Float,
            noiseReduction: Float,
            chromaDenoise: Float,
            temporalNr: Boolean,
            temporalStrength: Float,
            wheelShadowX: Float,
            wheelShadowY: Float,
            wheelMidX: Float,
            wheelMidY: Float,
            wheelHighX: Float,
            wheelHighY: Float,
            splitShadowHue: Float,
            splitHighlightHue: Float,
            splitBalance: Float,
            gyroPath: String?,
            stabMode: Int,
            stabStrength: Float,
            stabZoomLimit: Float,
            stabFocalMm: Float,
            stabTrimMs: Float,
            maxDim: Int,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            chainWire: FloatArray?,
            rawLevelsWhite: Float,
            rawLevelsBlackR: Float,
            rawLevelsBlackGr: Float,
            rawLevelsBlackGb: Float,
            rawLevelsBlackB: Float,
            rawLevelsClipR: Float,
            rawLevelsClipG: Float,
            rawLevelsClipB: Float,
            highlightKneeRef: Float,
            dcpHandle: Int,
            dcpFlags: Int,
        ): IntArray?

        /** rawedit::ErrorCode of the last failed preview call (0 ok, 1 truncated, 2 badHeader, 3 ioError, 4 unsupported). */
        @JvmStatic private external fun nativePreviewErrorCode(): Int

        /** Pipeline stage of the last failed preview call (0 open, 1 frame read, 2 develop). */
        @JvmStatic private external fun nativePreviewErrorStage(): Int

        /**
         * RAW histogram stats (feature N6): PRE-DEVELOP CFA statistics of
         * [frameIndex] — one compact jintArray (layout version, frame
         * index, dims, 3x256 bins, RAW clip counts, per-channel samples,
         * the black/white levels actually used; 787 ints — see the bridge
         * comment for the exact layout) or null on failure (read the
         * error accessors from the same thread). The stats describe the
         * sensor domain: they do NOT move with exposure/WB/LUT/grade
         * sliders; they change only with the frame. Reuses the handle's
         * interactive CFA cache (never a second decode); must run on the
         * session's engine thread like every preview call.
         */
        @JvmStatic private external fun nativeRawHistogram(handle: Long, frameIndex: Int): IntArray?

        /**
         * P2 RAW sensor clipping map: the per-site channel-bits mask of the
         * pristine CFA — the zebra's SENSOR-domain sibling. ONE byte per
         * site (R=1, G=2, B=4 bit-packed), behind a fixed 12-byte header
         * (levelsValid, whiteUsed int16-le, the CfaPattern ordinal, the
         * CFA width/height int32-le — see the bridge comment for the exact
         * layout). Null on failure (read the error accessors from the same
         * thread). Reuses the handle's interactive CFA cache like
         * [nativeRawHistogram]; engine thread only.
         */
        @JvmStatic private external fun nativeRawClipMap(handle: Long, frameIndex: Int): ByteArray?

        /** D3: the clip's luma P85 at unit gain (> 0), 0 = nothing measurable, -1 = error. Engine thread only. */
        @JvmStatic private external fun nativeMeasureHighlightKnee(handle: Long): Float

        // ---- DNG export JNI (decode frame -> writeCfaDng to a staging path) ----

        /**
         * Decodes frame [frameIndex] from the clip at [fd] and writes it as a
         * CFA DNG 1.4 file at [outPath] (the caller's out.partial staging
         * path in app cache). [manualRotationDeg] (owner request
         * 2026-11-11 section 5) is the job's manual rotation delta
         * snapshot: added to the frame's container orientation before the
         * write, so the DNG Orientation tag carries the effective rotation
         * while the CFA itself stays unrotated.
         *
         * cropX/cropY/cropW/cropH (RAW-09): the job snapshot's crop rect as
         * fractions of the EFFECTIVE-upright frame (the space the user
         * sees). The bridge maps the fractions through the effective
         * rotation into source-CFA space, aligns the cut to the 2x2 Bayer
         * grid and cuts the decoded CFA before the write — the DNG carries
         * the selected region at native resolution, never stretched.
         * Full-frame fractions (0,0,1,1) skip the cut entirely. The
         * straighten dial is NOT part of this path: the raw mosaic must
         * not be resampled (documented RAW-09 skip).
         * True on success; on false read [previewErrorCode] /
         * [previewErrorStage] / [previewLastError] from the same thread.
         * Stages: 0 open, 1 frame read, 3 dng write.
         */
        @JvmStatic private external fun nativeDngExport(
            fd: Int,
            frameIndex: Int,
            manualRotationDeg: Int,
            cropX: Float,
            cropY: Float,
            cropW: Float,
            cropH: Float,
            outPath: String,
            dcpHandle: Int,
        ): Boolean

        /**
         * Decodes frame [frameIndex] from the clip at [fd] and writes it as a
         * LINEAR DNG (RAW-13) at [outPath]: the demosaiced, scene-referred
         * 16-bit RGB in a PhotometricInterpretation 34892 (LinearRaw) DNG —
         * a separate file contract from the CFA DNG above. The exact develop
         * stages applied (black/white normalization, bilinear demosaic,
         * as-shot WB — nothing else; the display tone map is NOT part of
         * this path) are recorded in the file's ImageDescription tag.
         * [manualRotationDeg] carries the job's effective-rotation snapshot
         * exactly like nativeDngExport, and cropX/cropY/cropW/cropH carry
         * the effective-space crop fractions the same way: the bridge cuts
         * the CFA (Bayer-aligned, never stretched) BEFORE developLinear, so
         * the demosaic runs on the selected region only. Straighten is a
         * documented skip here too. True on success; on false read
         * [previewErrorCode] / [previewErrorStage] / [previewLastError] from
         * the same thread. Stages: 0 open, 1 frame read, 2 develop,
         * 3 dng write.
         */
        @JvmStatic private external fun nativeLinearDngExport(
            fd: Int,
            frameIndex: Int,
            manualRotationDeg: Int,
            cropX: Float,
            cropY: Float,
            cropW: Float,
            cropH: Float,
            outPath: String,
            dcpHandle: Int,
        ): Boolean

        // ---- MP4 export JNI (full-res developCpu -> Rec709 -> RGB888) ----

        /**
         * GRADE PARCEL (commit b): the CPU export's frame develop — the 29
         * scalar grade fields cross as ONE flat FloatArray
         * (engine/GradeParcel.kt's encode; the slot layout is GENERATED from
         * tools/gen-grade-parcel.py's schema, the single source of truth for
         * both sides of the seam). The bridge decodes ONCE per call into a
         * struct; a wrong-length or malformed parcel refuses the frame
         * honestly (setError + null, the lastError contract) — never a
         * silent misread. The LUT binding group (lutPath/lutStrength + the
         * five ordinals) and the stabilization plan stay flat parameters:
         * they are per-job, not per-grade-change, and are documented OUT of
         * the parcel in GradeParcel's KDoc.
         *
         * Develops frame [frameIndex] of the opened export session
         * ([handle] from nativePreviewOpen) at FULL resolution with the job's
         * grade snapshot: developCpu -> linearToRec709 -> clamp -> 8-bit
         * RGB888, row-major, 3 bytes per pixel, NOT rotated here: the
         * exporter rotates the pixels upright (RotationState.rotateRgb888)
         * before crop/YUV, so the muxer's orientation hint stays 0.
         * Returns w*h*3 bytes or
         * null on failure (read the error accessors from the same thread).
         *
         * lutPath/lutStrength (COL-07): the job snapshot's LUT path (null =
         * no LUT) and the strength blend already mapped to 0..1 (percent /
         * 100). The SAME stage-24 apply as the preview, so the owner's
         * preview-vs-export acceptance check compares like with like.
         * lutRole..lutOutTransfer (managed interpretations, 2026-11-13):
         * the snapshot's binding ordinals as in nativePreviewRender; all
         * five -1 = the legacy stage-24 path, byte-identical.
         */
        @JvmStatic private external fun nativeExportFrameParcel(
            handle: Long,
            frameIndex: Int,
            gradeParcel: FloatArray,
            lutPath: String?,
            lutStrength: Float,
            gyroPath: String?,
            stabMode: Int,
            stabStrength: Float,
            stabZoomLimit: Float,
            stabFocalMm: Float,
            stabTrimMs: Float,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            chainWire: FloatArray?,
        ): ByteArray?

        /**
         * WP 5.2 (docs/PROJECT_GRADE.md): [nativeExportFrameParcel]'s working-frame twin — same develop, warp
         * and clip chain, NO output transform; w*h*3 uint16 DWG/DI working codes (rawedit/ProjectStage.h).
         */
        @JvmStatic private external fun nativeExportFrameWorkingParcel(
            handle: Long,
            frameIndex: Int,
            gradeParcel: FloatArray,
            lutPath: String?,
            lutStrength: Float,
            gyroPath: String?,
            stabMode: Int,
            stabStrength: Float,
            stabZoomLimit: Float,
            stabFocalMm: Float,
            stabTrimMs: Float,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            chainWire: FloatArray?,
        ): ShortArray?

        /** WP 5.2: project node chain + the ONE output transform on a composed working frame -> RGB888. */
        @JvmStatic private external fun nativeProjectStage(
            workingFrame: ShortArray,
            width: Int,
            height: Int,
            projectChainWire: FloatArray?,
            filmLut: Long,
            filmExposureEv: Float,
            filmStrength: Float,
            displayEncode: Boolean,
            filmSpatial: FloatArray?,
            filmSeed: Int,
            frameIndex: Int,
        ): ByteArray?

        /** WP 5.9: [nativeProjectStage] with the HDR delivery's output (1 = HLG, 2 = PQ) -> 16-bit signal RGB. */
        @JvmStatic private external fun nativeProjectStageHdr(
            workingFrame: ShortArray,
            width: Int,
            height: Int,
            projectChainWire: FloatArray?,
            filmLut: Long,
            filmExposureEv: Float,
            filmStrength: Float,
            displayEncode: Boolean,
            filmSpatial: FloatArray?,
            filmSeed: Int,
            frameIndex: Int,
            hdrMode: Int,
        ): ShortArray?

        /** WP 6.3: a film table (direct buffer of size^3*3 float16 bits) -> native handle; 0 = refused. */
        @JvmStatic private external fun nativeFilmLutLoad(halfBuffer: java.nio.ByteBuffer, size: Int, log2Values: Boolean): Long

        /** WP 6.3: frees a [nativeFilmLutLoad] handle (unknown handles are ignored). */
        @JvmStatic private external fun nativeFilmLutFree(handle: Long)

        /** WP 6.3: the clip film on a working frame, in place. False = bad frame / handle. */
        @JvmStatic private external fun nativeFilmStageWorking(
            workingFrame: ShortArray,
            width: Int,
            height: Int,
            filmLut: Long,
            exposureEv: Float,
            strength: Float,
            spatial: FloatArray?,
            seed: Int,
            frameIndex: Int,
        ): Boolean

        /** WP 5.2: display-referred RGB888 (Rec.709 OETF codes) -> 16-bit working codes. */
        @JvmStatic private external fun nativeDisplayToWorking(rgb: ByteArray): ShortArray?

        /** ptsUs of frame [index] (frameInfo is throw-free; -1 on a bad handle). */
        @JvmStatic private external fun nativeFramePtsUs(handle: Long, index: Int): Long

        /**
         * G5 (.cube export): bakes the grade's COLOR chain into an
         * n x n x n .cube text and returns the file's BYTES (the whole
         * .cube as one UTF-8/ASCII byte array — the Kotlin adapter writes
         * them to the picked SAF document; the bake itself never touches
         * a file, so a write failure costs no partial file). The bake is
         * the E7 core (rawedit::exportGradeCube) — the SAME chain the
         * render runs: stages 9-20 via applyToneColorStagesCpu, the node
         * chain via applyNodes, the output as LegacyTonemapLut or OpenDRT.
         *
         * WHAT CROSSES (the nativeExportFrameParcel discipline, minus the
         * per-frame machinery — a cube bake needs no handle, no CFA, no
         * warp):
         *   gradeParcel  the GradeK scalar packet (GradeParcel.encode);
         *                the bake zeroes denoise/sharpen itself (they
         *                cannot ride a LUT — CubeExport.h's exclusion);
         *   n            the lattice size (33 or 65; 2..128 accepted);
         *   inputMode    0 = scene-referred LINEAR Rec.709 (the DEFAULT,
         *                the honest grid over the chain's real input
         *                space, E7's owner decision), 1 = display-encoded
         *                Rec.709 (the core's CubeExportInput::Rec709Code
         *                for consumers expecting the video convention);
         *   chainWire    the v2 node chain wire (null = a legacy grade's
         *                fast path; the wire's outputMode picks the bake's
         *                output flavor, its tail block carries the DRT);
         *   lutPath, lutStrength, lutRole..lutOutTransfer the legacy
         *                stage-24 LUT + its managed binding (the wire's
         *                outputMode = 0 legs read them, the DRT leg
         *                ignores them — the GPU tail-drt rule);
         *   title        the .cube TITLE line (null/empty = none).
         *
         * Returns null on any refusal (the error accessors name it from
         * the same thread): a bad grid, a refused chain wire, an
         * unparseable LUT. NEVER a silent empty bake.
         */
        @JvmStatic private external fun nativeExportGradeCube(
            gradeParcel: FloatArray,
            n: Int,
            inputMode: Int,
            chainWire: FloatArray?,
            lutPath: String?,
            lutStrength: Float,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            title: String?,
        ): ByteArray?

        /**
         * [sampleRate, channels] of the clip's audio, or null when the clip
         * has no audio / on failure (read the error accessors). 0/0 means no
         * audio track should be written.
         */
        @JvmStatic private external fun nativeAudioInfo(handle: Long): IntArray?

        /**
         * (E5, night D2) The two-pass loudness normalization of one
         * clip's whole PCM: measure (BS.1770-4) -> gain -> true-peak
         * ceiling -> verify, at most 2 iterations (the chain lives in
         * core/src/AudioNormalize.cpp). Returns the normalized
         * interleaved 16-bit PCM — the SAME layout and length as the
         * input — or null on a malformed request (read the error
         * accessors from the same thread). The measurement report is a
         * SEPARATE call ([nativeAudioNormalizeReport]): the honest
         * report of the last run on this thread, never guessed values.
         */
        @JvmStatic private external fun nativeAudioNormalize(
            pcm: ShortArray,
            sampleRate: Int,
            channels: Int,
            targetLufs: Float,
            tpDbtp: Float,
        ): ShortArray?

        /**
         * (E5, night D2) The last [nativeAudioNormalize] call's honest
         * report, from the same thread: [measuredLufs, measuredDbtp,
         * finalLufs, finalDbtp, appliedGainDb, iterations, skipped
         * (0 none, 1 too-short, 2 silent/gated)]. Unmeasurable values
         * travel as Double.NEGATIVE_INFINITY.
         */
        @JvmStatic private external fun nativeAudioNormalizeReport(): DoubleArray

        /**
         * (E5-B, night G1) The remix + resample of one clip's whole PCM
         * (core/src/AudioReshape.cpp; the BS.775 remix and the
         * StreamResampler cores behind it): 16-bit interleaved in, the
         * reshaped 16-bit interleaved PCM out — the frame count follows
         * the rate ratio, the sample count follows the channel count.
         * [toRate]/[toChannels] 0 = keep the source's own (the identity
         * the caller never asks for; the core copies untouched anyway).
         * Returns null on a malformed request (read the error accessors
         * from the same thread).
         */
        @JvmStatic private external fun nativeAudioReshape(
            pcm: ShortArray,
            sampleRate: Int,
            channels: Int,
            toRate: Int,
            toChannels: Int,
        ): ShortArray?

        /**
         * Stateless RGB888 -> I420 conversion (MP4 export YUV step): the
         * byte-exact native twin of export/YuvConverter.kt's toI420 (the
         * contract lives in core/include/rawedit/Yuv.h). [matrix] is the
         * YuvMatrix ordinal: 0 = BT.601, else BT.709. Returns the tightly
         * packed I420 frame (YuvConverter.toI420 layout), or null on a
         * malformed request (empty frame / short rgb buffer — read the
         * error accessors from the same thread); the Kotlin dispatcher
         * falls back to YuvConverter.toI420, whose require() fails the
         * export the same way it always did.
         */
        @JvmStatic private external fun nativeRgbToI420(
            rgb: ByteArray,
            width: Int,
            height: Int,
            matrix: Int,
        ): ByteArray?

        /**
         * Direct-to-plane RGB888 -> I420 (commit (c)): the same byte-exact
         * native twin as [nativeRgbToI420], writing straight into the
         * encoder Image's plane ByteBuffers at their strides (planar or
         * NV12, padded rows) — no packed intermediate, no second copy.
         * The buffers must be DIRECT (the writer hands over the MediaCodec
         * input Image's buffers). Returns true when the planes hold the
         * frame; false when the caller must take the packed fallback
         * (non-direct buffers, empty frame, short rgb — never an error
         * state; the fallback produces the same bytes).
         */
        @JvmStatic private external fun nativeRgbToI420Planes(
            rgb: ByteArray,
            width: Int,
            height: Int,
            matrix: Int,
            yBuf: ByteBuffer,
            yStride: Int,
            uBuf: ByteBuffer,
            uStride: Int,
            uPixelStride: Int,
            vBuf: ByteBuffer,
            vStride: Int,
            vPixelStride: Int,
        ): Boolean

        /**
         * Fused rotate + aspect-fill (the timeline export's frame loop):
         * rotates the sensor-oriented [rgb] (RGB888, inW*inH*3, row-major)
         * upright by [orientationDeg] (0/90/180/270 CW; any other value is
         * identity — RotationState's else branch) and aspect-fills it to
         * [outW]*[outH] (center-crop cover scale, bilinear, RgbScale's
         * clamp-to-edge) in ONE pass — no intermediate upright buffer.
         * mode 0 = aspect-fill (the only policy v1 ships). Byte-exact to
         * the Kotlin pair RotationState.rotateRgb888 + RgbScale.aspectFill
         * — the degenerate identity pass (no rotation, exact dims) returns
         * the INPUT array object, matching both Kotlin fast paths.
         * Returns null on a malformed request (empty frame, short rgb,
         * unknown mode) with the error state set; the Kotlin dispatcher
         * then falls back to the unchanged Kotlin pair.
         */
        @JvmStatic private external fun nativeRgbRotateScale(
            rgb: ByteArray,
            inW: Int,
            inH: Int,
            orientationDeg: Int,
            outW: Int,
            outH: Int,
            mode: Int,
        ): ByteArray?

        // ---- Encoded (Mi-Log MP4) develop JNI (developEncoded -> Rec709 -> ARGB) ----

        /**
         * Develops one decoded encoded-frame (NV12 when [semiPlanar] is
         * true: [yPlane] + interleaved UV in [uPlane]; I420 otherwise) with
         * the grade: developEncoded (range expansion -> YUV -> RGB -> transfer
         * decode (Mi-Log unless [transfer] says otherwise) -> primaries -> WB/temp/tint/exposure -> denoise stages 7/8 (DN-01..08,
         * the same kernels as the RAW path; 0 = skipped) ->
         * sharpness/detail/tonemap, the shared COL-15/COL-16 stages, then
         * the optional stage-24 LUT, COL-07) -> linearToRec709 -> clamp ->
         * 8-bit ARGB, rotated upright by [orientationDeg]. E0: [bitDepth]
         * 8 = byte samples, 10 = 16-bit little-endian MSB-aligned words
         * (P010; strides stay in BYTES); [fullRange]; [matrix] 0 BT601 / 1
         * BT709 / 2 BT2020; [transfer] 0 MiLog / 1 Rec709 / 2 sRGB / 3
         * Linear; [primaries] 0 BT709 (the working space) / 1 BT2020. Returns
         * [width, height, then w*h ARGB_8888 ints] (the preview contract) or
         * null on failure (read the error accessors from the same thread).
         * Uses tempK/tint/exposureEv plus the detail/tonemap fields of the
         * grade (developEncoded's contract). No handle: the frame is
         * stateless input. lutPath null = no LUT; lutStrength already
         * mapped to rawedit's 0..1 scale (GradeK percent / 100).
         * noiseReduction/chromaDenoise (DN-01..08): the denoise strengths at
         * the native 0..100 scale (0 = stage skipped, the old look).
         * wheel/split (COL-13): travel for signature parity (one flat
         * signature across every develop entry point) but are IGNORED here —
         * the tone-band color stages are MCRAW-only; the encoded path grades
         * via its WB/temp/tint/exposure loop.
         * lutRole..lutOutTransfer (managed interpretations, 2026-11-13):
         * the binding ordinals as in nativePreviewRender; all five -1 =
         * the legacy stage-24 path, byte-identical.
         */
        /**
         * E0b-2: the GPU twin of developEncoded's first stage (gles/EncodedYuvPass), headless. Returns
         * [w, h, ARGB...] like nativeEncodedDevelop, or null with [jniEncodedYuvPassLastDetail] naming why.
         * Semi-planar only (Y plane + interleaved CbCr plane), 8-bit or P010 words.
         */
        @JvmStatic private external fun nativeEncodedYuvPassHeadless(
            yPlane: ByteArray, cPlane: ByteArray,
            width: Int, height: Int, stride: Int, uvStride: Int, bitDepth: Int, fullRange: Boolean,
            matrix: Int, transfer: Int, primaries: Int,
            exposureEv: Float, tempK: Float, tint: Float, reduce: Int,
        ): IntArray?

        @JvmStatic private external fun nativeEncodedYuvPassBench(
            yPlane: ByteArray, cPlane: ByteArray,
            width: Int, height: Int, stride: Int, uvStride: Int, bitDepth: Int, fullRange: Boolean,
            matrix: Int, transfer: Int, primaries: Int, reduce: Int, frames: Int,
        ): DoubleArray?

        @JvmStatic private external fun nativeEncodedYuvPassLastDetail(): String

        /** [reduce] N > 1 reduces first (see gles/EncodedYuvPass.h); the result is [outW, outH, ARGB...]. */
        internal fun jniEncodedYuvPassHeadless(
            yPlane: ByteArray, cPlane: ByteArray,
            width: Int, height: Int, stride: Int, uvStride: Int, bitDepth: Int, fullRange: Boolean,
            matrix: Int, transfer: Int, primaries: Int,
            exposureEv: Float, tempK: Float, tint: Float, reduce: Int = 1,
        ): IntArray? {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativeEncodedYuvPassHeadless(
                yPlane, cPlane, width, height, stride, uvStride, bitDepth, fullRange,
                matrix, transfer, primaries, exposureEv, tempK, tint, reduce,
            )
        }

        /** Mean [upload ms, draw ms] per frame over [frames] frames (reduced target, no readback). */
        internal fun jniEncodedYuvPassBench(
            yPlane: ByteArray, cPlane: ByteArray,
            width: Int, height: Int, stride: Int, uvStride: Int, bitDepth: Int, fullRange: Boolean,
            matrix: Int, transfer: Int, primaries: Int, reduce: Int, frames: Int,
        ): DoubleArray? {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativeEncodedYuvPassBench(
                yPlane, cPlane, width, height, stride, uvStride, bitDepth, fullRange,
                matrix, transfer, primaries, reduce, frames,
            )
        }

        internal fun jniEncodedYuvPassLastDetail(): String {
            if (!nativeAvailable) return nativeUnavailableMessage
            return nativeEncodedYuvPassLastDetail()
        }

        @JvmStatic private external fun nativeDownscaleYuvDirect(
            srcYBuf: java.nio.ByteBuffer, srcYPos: Int, srcYRowStride: Int, srcYPixStride: Int,
            srcUBuf: java.nio.ByteBuffer, srcUPos: Int, srcURowStride: Int, srcUPixStride: Int,
            srcVBuf: java.nio.ByteBuffer, srcVPos: Int, srcVRowStride: Int, srcVPixStride: Int,
            srcW: Int, srcH: Int,
            dstYBuf: java.nio.ByteBuffer, dstYPos: Int, dstYRowStride: Int, dstYPixStride: Int,
            dstUBuf: java.nio.ByteBuffer, dstUPos: Int, dstURowStride: Int, dstUPixStride: Int,
            dstVBuf: java.nio.ByteBuffer, dstVPos: Int, dstVRowStride: Int, dstVPixStride: Int,
            dstW: Int, dstH: Int,
            orientationDeg: Int, srcTenBit: Boolean, dstTenBit: Boolean,
        ): Boolean

        internal fun jniDownscaleYuvDirect(
            srcYBuf: java.nio.ByteBuffer, srcYPos: Int, srcYRowStride: Int, srcYPixStride: Int,
            srcUBuf: java.nio.ByteBuffer, srcUPos: Int, srcURowStride: Int, srcUPixStride: Int,
            srcVBuf: java.nio.ByteBuffer, srcVPos: Int, srcVRowStride: Int, srcVPixStride: Int,
            srcW: Int, srcH: Int,
            dstYBuf: java.nio.ByteBuffer, dstYPos: Int, dstYRowStride: Int, dstYPixStride: Int,
            dstUBuf: java.nio.ByteBuffer, dstUPos: Int, dstURowStride: Int, dstUPixStride: Int,
            dstVBuf: java.nio.ByteBuffer, dstVPos: Int, dstVRowStride: Int, dstVPixStride: Int,
            dstW: Int, dstH: Int,
            orientationDeg: Int, srcTenBit: Boolean, dstTenBit: Boolean,
        ): Boolean {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativeDownscaleYuvDirect(
                srcYBuf, srcYPos, srcYRowStride, srcYPixStride,
                srcUBuf, srcUPos, srcURowStride, srcUPixStride,
                srcVBuf, srcVPos, srcVRowStride, srcVPixStride,
                srcW, srcH,
                dstYBuf, dstYPos, dstYRowStride, dstYPixStride,
                dstUBuf, dstUPos, dstURowStride, dstUPixStride,
                dstVBuf, dstVPos, dstVRowStride, dstVPixStride,
                dstW, dstH,
                orientationDeg, srcTenBit, dstTenBit,
            )
        }

        @JvmStatic private external fun nativeEncodedDevelop(
            yPlane: ByteArray,
            uPlane: ByteArray,
            vPlane: ByteArray,
            width: Int,
            height: Int,
            stride: Int,
            uvStride: Int,
            semiPlanar: Boolean,
            isBt709: Boolean,
            orientationDeg: Int,
            bitDepth: Int,
            fullRange: Boolean,
            matrix: Int,
            transfer: Int,
            primaries: Int,
            exposureEv: Float,
            highlights: Float,
            tempK: Float,
            tint: Float,
            saturation: Float,
            blackPoint: Float,
            whitePoint: Float,
            shadows: Float,
            midtones: Float,
            contrast: Float,
            asShot: Boolean,
            highlightReconstruction: Boolean,
            keepVignetting: Boolean,
            highlightRecovery: Boolean,
            glitterSuppress: Boolean,
            sharpness: Float,
            detail: Float,
            tonemap: Int,
            lutPath: String?,
            lutStrength: Float,
            noiseReduction: Float,
            chromaDenoise: Float,
            temporalNr: Boolean,
            temporalStrength: Float,
            wheelShadowX: Float,
            wheelShadowY: Float,
            wheelMidX: Float,
            wheelMidY: Float,
            wheelHighX: Float,
            wheelHighY: Float,
            splitShadowHue: Float,
            splitHighlightHue: Float,
            splitBalance: Float,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            chainWire: FloatArray?,
        ): IntArray?

        /**
         * A7 (night 2026-11-26): the striped CPU oracle — the encoded export's
         * bounded-memory develop, the fallback for frames the whole-frame
         * path cannot hold on the heap (8K). Same develop math as
         * [nativeEncodedDevelop] (the SAME grade mapping, developEncoded, v2
         * chain and Rec709 tail), but the frame is consumed in horizontal
         * stripes: per stripe the bridge copies ONLY its rows out of the JVM
         * plane arrays (bounded GetByteArrayRegion), develops the stripe view
         * with kEncodedStripeMargin rows of vertical context (the stacked
         * reach of the windowed stage chain — see core Transfer.h), and
         * writes the emitted rows into the one full-frame RGB888 output.
         * [stripeRows] is EncodedExportPlanner.stripeRowsFor(width).
         * Returns w*h*3 RGB888 row-major, NOT rotated (the export pipeline
         * rotates pixels itself; the whole-frame CPU caller passes
         * orientation 0 for the same reason) or null on failure (read the
         * error accessors from the same thread). The plane layouts and
         * strides arrive exactly like nativeEncodedDevelop's (vPlane null
         * for semi-planar). No orientationDeg parameter: this door is the
         * export fallback's, always orientation 0.
         */
        @JvmStatic private external fun nativeEncodedDevelopStriped(
            yPlane: ByteArray,
            uPlane: ByteArray,
            vPlane: ByteArray?,
            width: Int,
            height: Int,
            stride: Int,
            uvStride: Int,
            semiPlanar: Boolean,
            isBt709: Boolean,
            bitDepth: Int,
            fullRange: Boolean,
            matrix: Int,
            transfer: Int,
            primaries: Int,
            exposureEv: Float,
            highlights: Float,
            tempK: Float,
            tint: Float,
            saturation: Float,
            blackPoint: Float,
            whitePoint: Float,
            shadows: Float,
            midtones: Float,
            contrast: Float,
            asShot: Boolean,
            highlightReconstruction: Boolean,
            keepVignetting: Boolean,
            highlightRecovery: Boolean,
            glitterSuppress: Boolean,
            sharpness: Float,
            detail: Float,
            tonemap: Int,
            lutPath: String?,
            lutStrength: Float,
            noiseReduction: Float,
            chromaDenoise: Float,
            temporalNr: Boolean,
            temporalStrength: Float,
            wheelShadowX: Float,
            wheelShadowY: Float,
            wheelMidX: Float,
            wheelMidY: Float,
            wheelHighX: Float,
            wheelHighY: Float,
            splitShadowHue: Float,
            splitHighlightHue: Float,
            splitBalance: Float,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            chainWire: FloatArray?,
            stripeRows: Int,
        ): ByteArray?

        /**
         * LUT probe (COL-07): parses the .cube at [path] statelessly and
         * returns its TITLE ("" when the file has no TITLE line), or null on
         * a parse failure — then the error accessors say why. No handle, no
         * render-cache touch, safe on any thread. The import flow probes
         * after copying the file and removes the entry when this fails, so
         * only valid cubes reach the LUT list.
         */
        @JvmStatic private external fun nativeLutProbe(path: String): String?

        /**
         * Gyro sync probe (GYRO PHASE 5): statelessly validates the .gcsv
         * at [gyroPath] against the clip behind [fd] and returns the sync
         * estimate as [anchoredFlag, offsetMs, errorBoundMs,
         * focalLengthMm, sampleCount] (see the bridge comment), or null on
         * failure — then the error accessors say why. No handle, no
         * render-cache touch, safe on any thread; the fd is dup'd by
         * Source::open so the caller's handle is untouched. The attach
         * flow probes after copying the file and removes the entry when
         * this fails, so only logs that parse (and anchor, or honestly
         * report manual-required) reach the editor.
         */
        @JvmStatic private external fun nativeGyroSyncProbe(
            fd: Int,
            gyroPath: String,
        ): DoubleArray?

        /**
         * Sidecar .gcsv gravity orientation delta (0/90/180/270) relative to
         * the clip's metadata fallback rotation, or -1 when gravity is not
         * decidable (caller keeps the MotionCam screen-code fallback).
         */
        @JvmStatic private external fun nativeGcsvGravityDelta(
            fd: Int,
            gcsvText: String,
        ): Int

        /**
         * Container identity probe (IN-13 metadata extraction): statelessly
         * opens the clip behind [fd] and returns the container's
         * camera/lens identity keys as a [ContainerIdentityK] — the fields
         * no other seam exposes (see the bridge comment). Absent keys
         * arrive as ""/0 = UNKNOWN, never a guess. Null = the open failed
         * (the error accessors say why). No handle, no render-cache touch;
         * the fd is dup'd by Source::open so the caller's copy is
         * untouched, safe from any thread.
         */
        @JvmStatic private external fun nativeContainerIdentity(fd: Int): ContainerIdentityK?

        /**
         * Stabilization zoom probe (audit fix 2026-11-12, Fix 5): evaluates
         * the clip-wide stabilization plan for the six flat request params —
         * the identical plan the renders run — and returns
         * [requiredZoom, appliedZoom, statusInt] without warping anything
         * (see the bridge comment). statusInt is frame 0's status in the
         * core's StabilizationStatus order (Ok=0, Off=1, NoImu=2,
         * Unsynced=3, LowOverlap=4, IntrinsicsAssumed=5). Null = no verdict:
         * dead handle, no gyro log, or a .gcsv parse failure (the error
         * accessors say which). The zooms are buffer-independent, so one
         * probe per settle covers every tier. MUST run on the session's
         * engine thread (thread-local gyro cache + error state) — the seam
         * confines it like framePtsUs.
         *
         * M5 commit b extends the array to six elements: [3] syncKind —
         * 0 = manual trim/no anchor, 1 = anchored, 2 = refined (the optical
         * refinement applied; a rejected refine keeps 1); [4] syncOffsetMs
         * — the model offset the plan actually rode, milliseconds;
         * [5] syncBoundMs — the estimate's error bound. Readers keyed on
         * `size >= 3` keep working (the pre-M5 array ended at [2]); the
         * stab sheet reads [3..5] for the "Refined (optical ±X ms)" status
         * line. With the sync-refine toggle on, a probe MISS pays the
         * once-per-key refinement — deliberately (the probe is the
         * settle-time plan builder); renders after it serve the warmed
         * cache.
         */
        @JvmStatic private external fun nativeStabZoomProbe(
            handle: Long,
            gyroPath: String,
            stabMode: Int,
            stabStrength: Float,
            stabZoomLimit: Float,
            stabFocalMm: Float,
            stabTrimMs: Float,
        ): DoubleArray?

        /**
         * Gyro warp resolver (the GPU warp port's commit b): evaluates the
         * SAME stabilization plan the renders run — the six flat request
         * params are the identical ones jniStabZoomProbe threads — for ONE
         * frame at the render dims [maxDim] implies (0 = full resolution,
         * the applyStabilization convention; the bridge derives the actual
         * buffer dims internally because H's pixel focal derives from
         * buffer width) and returns the warp verdict the GPU session
         * consumes: a 10-element array, [0] = active (1 = warp, 0 = skip
         * draw 10 entirely — the identity no-draw rule) and [1..9] = the
         * composite inverse-sampling matrix M (row-major, the CPU
         * warpFrame tap narrowed to floats). Null = no verdict — dead
         * handle, no gyro log, or a .gcsv parse failure (the error
         * accessors say which; the caller folds every null to
         * warpActive=false + identity M, never a fabricated warp). The
         * bridge folds the CPU's own honest no-ops into inactive: plan
         * status that refuses to warp (Off/NoImu/Unsynced), the identity
         * H with zoom 1, non-finite zoom, and a singular H (matInv's
         * degenerate case). MUST run on the session's engine thread —
         * the plan cache and the thread-local gyro cache are not
         * GL-thread-safe (the dispatch sites resolve before handing the
         * pair to the render, which only reads it).
         */
        @JvmStatic private external fun nativeStabWarpResolve(
            handle: Long,
            gyroPath: String?,
            stabMode: Int,
            stabStrength: Float,
            stabZoomLimit: Float,
            stabFocalMm: Float,
            stabTrimMs: Float,
            frameIndex: Int,
            maxDim: Int,
            asyncRefine: Boolean,
        ): FloatArray?

        /**
         * GLES capability probe (owner request 2026-11-12, deliverable C):
         * statelessly creates a throwaway GLES context, reads what the
         * device reports, releases the context, and returns
         * [contextOk, glesMajor, glesMinor, computeOk, floatFboOk,
         * maxTextureSize] (see the bridge comment). A device with NO
         * context is an honest report, not an error: the array returns
         * with contextOk=0 and the failing EGL step in the error detail
         * (previewLastError from the same thread). Null only on a
         * JNI-level failure. No handle, no render-cache touch, safe on
         * any thread. Runtime behavior is device-test-pending.
         */
        @JvmStatic private external fun nativeGlesProbe(): DoubleArray?
        @JvmStatic private external fun nativeGlesInfo(): Array<String>?

        /**
         * Single-frame demosaic parity (deliverable C): statelessly opens
         * the clip behind [fd] (dup'd — the caller's fd is untouched),
         * decodes frame 0, compiles [computeSource] — the Kotlin single
         * source of truth (GlesShaderSources.DEMOSAIC_COMPUTE) — on a
         * throwaway GLES 3.1 context, and compares the GPU demosaic
         * against developLinear, the DNG path's own reference, on the
         * same frame. Returns [ran, maxDiffLsb, mismatchCount, samples]
         * (see the bridge comment); ran=0 means a GPU stage failed and
         * the error detail names it. The PASS VERDICT lives in
         * GpuParityRules — this reports raw numbers only, never a
         * claim. No handle, no render-cache touch, safe on any thread.
         * Device-test-pending.
         */
        @JvmStatic private external fun nativeGlesParity(
            fd: Int,
            computeSource: String,
        ): DoubleArray?

        /**
         * Single-frame FRAGMENT develop parity (deliverable D): the first
         * REAL GPU render path. Statelessly opens the clip behind [fd]
         * (dup'd — the caller's fd is untouched), decodes frame 0, and
         * runs the CALLER-PROVIDED four-shader fragment chain (the Kotlin
         * single source of truth: FULLSCREEN_VERTEX + DEVELOP_FRAGMENT as
         * the develop program, FULLSCREEN_VERTEX_310 + STORE_FRAGMENT as
         * the readback program). [caseIndex] selects the parity case
         * (gles/GlesPipeline.h documents all three): 0 — the developLinear
         * shape (uHasShading=0, uHr=0) against developLinear itself, the
         * DNG path's own reference, byte-honest regardless of the clip's
         * real metadata; 1 — the DEFAULT grade's real stage list
         * (uHasShading = the clip's map-present gate with the real
         * 4-plane map uploaded, uHr=1 with uHrGain = meta.wbGains with
         * the >0 guard) against a C++-side reference computed from the
         * exported rawedit primitives; 2 — the TONEMAP sweep (stage 23):
         * uTonemap runs modes 1 (ACES) through 5 (AgX Base), one
         * develop+store+readback pass per mode, each mode's reference
         * being developCpu itself with a default Grade (tonemap=mode
         * only) and an identity-matrices meta copy — the real exported
         * stage list (1+2+3+4+5+23). The report carries the WORST case
         * across the five modes and samples = 5 * w * h * 3. Returns
         * [ran, maxDiffLsb, mismatchCount, samples] (see the bridge
         * comment); ran=0 means a GPU stage failed and the error detail
         * names it (EGL step, extension gate, compile log, link log, FBO
         * completeness, draw, map). The PASS VERDICT lives in
         * GpuParityRules — raw numbers only, never a claim. The fragment
         * path needs NO compute (contextOk + floatFboOk gate it). No
         * handle, no render-cache touch, safe on any thread.
         * Device-test-pending.
         */
        @JvmStatic private external fun nativeGlesFragmentParity(
            fd: Int,
            vertexSource: String,
            vertex310Source: String,
            fragmentSource: String,
            storeFragmentSource: String,
            caseIndex: Int,
        ): DoubleArray?

        /**
         * The A5 parity-diagnosis door (owner request 2026-11-23, guide
         * A5 step 1): the SAME shared body as nativeGlesFragmentParity
         * (its own one-shot EGL context — a second full-frame parity
         * pass, which is why the diagnosis is a separate door and NOT a
         * widened 4-value array; GlesParityResult.fromArray's
         * require(size == 4) is a deliberately loud contract that stays
         * untouched), formatted as TEXT: the header line (the plain
         * door's four numbers) plus, when the run produced real numbers,
         * the mismatch-population histograms from gles/ParityDiag.h —
         * tonal value bucket (of the uint16 CPU reference), distance to
         * the x.5 rounding boundary (of the GPU pre-quantize float),
         * magnitude (1 vs 2+) and channel (R/G/B). Guide A5's question:
         * are the 4:3 clip's 1-LSB mismatches toByte-style rounding
         * noise or a real stage difference — the owner reads the
         * histograms and decides (step 2 is the owner's; NO verdict or
         * rule lives on this path). A ran=0 result carries the header
         * line only (the failing step is already in previewLastError);
         * null only on a clip-level/JNI failure, same error states and
         * strings as the plain door. No handle, no render-cache touch,
         * safe on any thread. Device-test-pending.
         */
        @JvmStatic private external fun nativeGlesFragmentParityDiag(
            fd: Int,
            vertexSource: String,
            vertex310Source: String,
            fragmentSource: String,
            storeFragmentSource: String,
            caseIndex: Int,
        ): String?

        /**
         * E1d: the same session opened on an RGBA1010102 + window +
         * recordable EGL config (found by query in native). 0 = this device
         * has no such config or the session failed (previewLastError names
         * the step).
         */
        @JvmStatic private external fun nativeDevelopSessionOpenTenBit(
            vertexSource: String,
            vertex310Source: String,
            preFragmentSource: String,
            postFragmentSource: String,
            tailFragmentSource: String,
            sharpnessHSource: String,
            sharpnessVSource: String,
            detailHSource: String,
            detailVSource: String,
            warpFragmentSource: String,
            nrChromaHSource: String,
            nrChromaVSource: String,
            nrLumaSource: String,
            storeFragmentSource: String,
            blitFragmentSource: String,
            /** BUG-07b: the CLL reduction fragment (APPEND-ONLY last). */
            cllReduceFragmentSource: String,
        ): Long

        /**
         * BUG-07b (night 2026-11-29): the develop session's CLL snapshot —
         * [measured, peakNits, averageNits] from the LAST encoder render
         * (the MaxCLL/MaxFALL measurement's readback). measured = 0.0
         * means the frame was not the HDR10 PQ arm (SDR/HLG never arm the
         * reduction; HLG is scene-referred — no static metadata): the
         * caller folds NOTHING. Null = a bad handle (the honest absence).
         * Read on the SAME thread as the render that produced it (the
         * bridge's thread-local rule).
         */
        @JvmStatic private external fun nativeDevelopSessionCllSnapshot(
            sessionHandle: Long,
        ): DoubleArray?

        internal fun jniDevelopSessionCllSnapshot(sessionHandle: Long): DoubleArray? {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativeDevelopSessionCllSnapshot(sessionHandle)
        }

        /** E1d: can this device make an RGBA1010102 + pbuffer + window + recordable ES3 EGL config? */
        @JvmStatic private external fun nativeDevelopTenBitProbe(): Boolean

        /**
         * M3 commit (a): the production GPU develop session's three entry
         * points (the persistent counterpart of the one-shot parity
         * harness). Open compiles the caller-provided shader texts and
         * returns a session handle (0 = failure; previewLastError names
         * the step). RenderFrame decodes the clip's frame on the CALLING
         * thread (the clip handle's own ring) and renders it through the
         * session's GL thread — full-res RGB888, row-major, NOT rotated,
         * the same byte shape nativeExportFrameParcel returns. The render
         * takes the fragment-covered grade controls as the GRADE PARCEL
         * (commit b: the 30 scalar fields as ONE flat FloatArray —
         * GradeParcel.encode; the layout is GENERATED from
         * tools/gen-grade-parcel.py's schema); an uncovered grade cannot
         * express itself through the parcel. Close is idempotent.
         * Device-test-pending (the owner's covered-grade GPU export is the
         * production proof).
         *
         * Sharpness/detail port: the develop fragment is now the SPLIT
         * three-way pair (pre / pointwise post / tail) plus the four
         * unsharp fragments, the three NR fragments and the gyro warp
         * fragment — sixteen sources total (vertex, 310 vertex, pre,
         * post, tail, sharpness-h, sharpness-v, detail-h, detail-v,
         * warp, nr-chroma-h, nr-chroma-v, nr-luma, store, blit, and —
         * since BUG-07b — the CLL reduction fragment the encoder leg's
         * MaxCLL/MaxFALL measurement draws). The fused text stays the
         * parity harness's own source.
         */
        @JvmStatic private external fun nativeDevelopSessionOpen(
            vertexSource: String,
            vertex310Source: String,
            preFragmentSource: String,
            postFragmentSource: String,
            tailFragmentSource: String,
            sharpnessHSource: String,
            sharpnessVSource: String,
            detailHSource: String,
            detailVSource: String,
            warpFragmentSource: String,
            nrChromaHSource: String,
            nrChromaVSource: String,
            nrLumaSource: String,
            storeFragmentSource: String,
            blitFragmentSource: String,
            /** BUG-07b: the CLL reduction fragment (APPEND-ONLY last). */
            cllReduceFragmentSource: String,
        ): Long

        /**
         * GRADE PARCEL (commit b): the develop session's render door — the
         * 30 scalar grade fields as ONE flat FloatArray
         * (GradeParcel.encode; the layout is GENERATED from
         * tools/gen-grade-parcel.py's schema, the single source of truth
         * for both sides of the seam). The bridge decodes ONCE per call;
         * the temporal pair rides the parcel and is consumed by the
         * temporal merge before the request exists. A malformed parcel
         * refuses the frame honestly (setError + null). The LUT binding
         * group and the caller-resolved warp pair stay flat parameters.
         */
        /**
         * E0b-4b: the develop session's encoded-frame door (see jni_bridge.cpp). Planes: Y + interleaved
         * CbCr, 8-bit or P010 words; [reduce] N > 1 reduces first. Returns the RGB888 of the reduced frame.
         */
        @JvmStatic private external fun nativeDevelopSessionRenderYuvParcel(
            sessionHandle: Long,
            yPlane: ByteArray, cPlane: ByteArray,
            width: Int, height: Int, stride: Int, uvStride: Int, bitDepth: Int, fullRange: Boolean,
            matrix: Int, transfer: Int, primaries: Int, reduce: Int,
            gradeParcel: FloatArray,
            lutPath: String?, lutStrength: Float,
            lutRole: Int, lutInGamut: Int, lutInTransfer: Int, lutOutGamut: Int, lutOutTransfer: Int,
        ): ByteArray?

        internal fun jniDevelopSessionRenderYuvParcel(
            sessionHandle: Long,
            yPlane: ByteArray, cPlane: ByteArray,
            width: Int, height: Int, stride: Int, uvStride: Int, bitDepth: Int, fullRange: Boolean,
            matrix: Int, transfer: Int, primaries: Int, reduce: Int,
            gradeParcel: FloatArray,
            lutPath: String? = null, lutStrength: Float = 0f,
            lutRole: Int = -1, lutInGamut: Int = -1, lutInTransfer: Int = -1,
            lutOutGamut: Int = -1, lutOutTransfer: Int = -1,
        ): ByteArray? {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativeDevelopSessionRenderYuvParcel(
                sessionHandle, yPlane, cPlane, width, height, stride, uvStride, bitDepth, fullRange,
                matrix, transfer, primaries, reduce, gradeParcel, lutPath, lutStrength,
                lutRole, lutInGamut, lutInTransfer, lutOutGamut, lutOutTransfer,
            )
        }

        /**
         * E0b-5: the encoded-frame door that ENDS AT THE ENCODER: the same YUV pass at full size, the developed
         * texture blitted onto the Surface handed to [jniDevelopSessionSetEncoderSurface]; no RGB bytes exist.
         * False = refused (lastError names the step). No default parameter values (the wrapper mirrors the seam).
         * [outputOetf] (BUG-08, APPEND-ONLY last): the export's HDR output OETF override — the same slot the RAW
         * encoder parcel door carries (-1 = the Rec.709 default, byte-identical; 3 = BT.2020 PQ, 4 = BT.2020 HLG).
         */
        @JvmStatic private external fun nativeDevelopSessionRenderYuvToEncoderParcel(
            sessionHandle: Long,
            yPlane: ByteArray, cPlane: ByteArray,
            width: Int, height: Int, stride: Int, uvStride: Int, bitDepth: Int, fullRange: Boolean,
            matrix: Int, transfer: Int, primaries: Int,
            gradeParcel: FloatArray,
            lutPath: String?, lutStrength: Float,
            lutRole: Int, lutInGamut: Int, lutInTransfer: Int, lutOutGamut: Int, lutOutTransfer: Int,
            ptsUs: Long, rotationDeg: Int, outputOetf: Int,
        ): Boolean

        internal fun jniDevelopSessionRenderYuvToEncoderParcel(
            sessionHandle: Long,
            yPlane: ByteArray, cPlane: ByteArray,
            width: Int, height: Int, stride: Int, uvStride: Int, bitDepth: Int, fullRange: Boolean,
            matrix: Int, transfer: Int, primaries: Int,
            gradeParcel: FloatArray,
            lutPath: String?, lutStrength: Float,
            lutRole: Int, lutInGamut: Int, lutInTransfer: Int, lutOutGamut: Int, lutOutTransfer: Int,
            ptsUs: Long, rotationDeg: Int, outputOetf: Int,
        ): Boolean {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativeDevelopSessionRenderYuvToEncoderParcel(
                sessionHandle, yPlane, cPlane, width, height, stride, uvStride, bitDepth, fullRange,
                matrix, transfer, primaries, gradeParcel, lutPath, lutStrength,
                lutRole, lutInGamut, lutInTransfer, lutOutGamut, lutOutTransfer, ptsUs, rotationDeg, outputOetf,
            )
        }

        @JvmStatic private external fun nativeDevelopSessionRenderFrameParcel(
            sessionHandle: Long,
            clipHandle: Long,
            frameIndex: Int,
            gradeParcel: FloatArray,
            lutPath: String?,
            lutStrength: Float,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            warpActive: Boolean,
            warpM: FloatArray,
        ): ByteArray?

        /**
         * M5 commit (a): the encoder-surface seam pair. SetEncoderSurface
         * hands the MediaCodec input Surface to the session (it wraps the
         * window in an EGL window surface ONCE per export on the session's
         * GL thread); null detaches. The surface is typed Any? for the
         * same JVM-loadability reason as nativePreviewSessionSetSurface
         * (the unit tests reflect over Companion's declared methods).
         * RenderFrameToEncoder develops the frame on the GPU and blits it
         * straight to the encoder surface — no readback bytes cross the
         * seam — stamping [ptsUs] (the SAME normalized encoder pts the
         * writer path uses) as media time via eglPresentationTimeANDROID,
         * and applying [rotationDeg] (the frame's effective orientation,
         * 0/90/180/270) through the blit's uRotation fold — the session
         * fast-refuses anything outside that set.
         * Both return false with the reason in lastError on refusal; the
         * Kotlin dispatcher answers with ONE honest fallback line, never
         * a crash. Device-test-pending (the owner's GPU export is the
         * production proof).
         */
        @JvmStatic private external fun nativeDevelopSessionSetEncoderSurface(
            sessionHandle: Long,
            surface: Any?,
        ): Boolean

        /**
         * GRADE PARCEL (commit b): the encoder-surface render door — the
         * 30 scalar grade fields as ONE flat FloatArray
         * (GradeParcel.encode; the layout is GENERATED from
         * tools/gen-grade-parcel.py's schema, the single source of truth
         * for both sides of the seam). Same contract as the M5 entry:
         * false + lastError on refusal, the encoder pts stamping and
         * rotation fold unchanged. A malformed parcel refuses the frame
         * honestly (setError + false). mcrawProxy (the MCRAW neutral
         * proxy build): true = the TAIL applies linearToMcrawProxy (the
         * proxy transfer) instead of the Rec.709 OETF. APPEND-ONLY, last.
         * strideN (the MCRAW proxy's geometry fix, 2026-11-28 audit
         * finding 1): 1 = the identity (the export's value, byte-identical);
         * > 1 = the bridge decimates the frame's CFA with the preview's
         * cell-aligned binning (reduceCfaBinned) BEFORE the develop — the
         * develop renders the reduced mosaic so the 1:1-pixels blit lands
         * it onto the surface the caller configured at the SAME dims.
         */
        @JvmStatic private external fun nativeDevelopSessionRenderFrameToEncoderParcel(
            sessionHandle: Long,
            clipHandle: Long,
            frameIndex: Int,
            ptsUs: Long,
            gradeParcel: FloatArray,
            lutPath: String?,
            lutStrength: Float,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            warpActive: Boolean,
            warpM: FloatArray,
            rotationDeg: Int,
            mcrawProxy: Boolean,
            strideN: Int,
            outputOetf: Int,
        ): Boolean

        @JvmStatic private external fun nativeDevelopSessionClose(sessionHandle: Long)

        /**
         * M4 commit (a): the GPU preview session's four entry points —
         * the SAME production session pattern M3 built for export, wired
         * into PREVIEW. Open compiles the nine shader texts (the two
         * vertices, the SPLIT develop pair pre/post, the three spatial-NR
         * fragments, the store pass, plus the window pass's
         * WINDOW_FRAGMENT) and returns a
         * session handle (0 = failure; previewLastError names the step).
         * SetSurface attaches ([surface] non-null) or detaches (null) the
         * SurfaceView's window on the session's GL thread; the surface is
         * typed Any? on purpose — the JVM unit tests reflect over
         * Companion's declared methods, and an android.view.Surface
         * parameter type would fail class resolution on the JVM
         * (NoClassDefFoundError); the UI layer passes the SurfaceView's
         * Surface as Any?, null = destroyed. RenderFrame decodes +
         * decimates the frame on the CALLING thread (Thumbnail.h's
         * cell-aligned math, so the 2x2 Bayer pattern survives the
         * reduction) and renders it through the session's GL thread —
         * develop -> the window present (best-effort) -> the small
         * published stats pack (~256 long edge, upright, the SAME
         * [w, h, pixels...] int-array shape the CPU preview publishes,
         * so the Compose overlays consume either path unchanged). NO
         * full-frame readback exists on this path (the audit's explicit
         * rule; glReadPixels is used nowhere). The render takes the
         * fragment-covered grade controls (the five base ones — exposure,
         * highlights, highlight reconstruction, vignetting, tonemap — the
         * two spatial-NR stages' raw values since the spatial-NR port
         * (chroma denoise, noise reduction — stages 7/8), the two unsharp
         * stages' raw values since the sharpness/detail port (sharpness,
         * detail — stages 21/22, threaded with NO clamp because the CPU's
         * amount mapping makes negative values valid), plus the ten
         * pointwise stages' raw values, highlights joined with the
         * stage-15 port). Close is idempotent.
         * Device-test-pending (the owner's morning playback run is the
         * production proof).
         */
        @JvmStatic private external fun nativePreviewSessionOpen(
            vertexSource: String,
            vertex310Source: String,
            preFragmentSource: String,
            postFragmentSource: String,
            tailFragmentSource: String,
            sharpnessHSource: String,
            sharpnessVSource: String,
            detailHSource: String,
            detailVSource: String,
            warpFragmentSource: String,
            nrChromaHSource: String,
            nrChromaVSource: String,
            nrLumaSource: String,
            storeFragmentSource: String,
            windowFragmentSource: String,
        ): Long

        @JvmStatic private external fun nativePreviewSessionSetSurface(
            sessionHandle: Long,
            surface: Any?,
        ): Boolean

        /**
         * GRADE PARCEL (commit b): the preview session's render door — the
         * 30 scalar grade fields as ONE flat FloatArray
         * (GradeParcel.encode; the layout is GENERATED from
         * tools/gen-grade-parcel.py's schema, the single source of truth
         * for both sides of the seam). The caller encodes per request,
         * AFTER the temporalNr tier fold (PreviewTiers) — the parcel
         * carries the EFFECTIVE value. A malformed parcel refuses the
         * render honestly (setError + null; the Kotlin gate falls the
         * preview back to CPU as always).
         *
         * A1 async stats (2026-11-23): statsMode is the per-request
         * readback mode's native int (PreviewStatsMode.native: 0=off
         * 1=sync 2=async). The bridge folds the master kill switch
         * (gPreviewStatsEnabled) natively; the toggle can only force OFF,
         * never upgrade.
         *
         * A2 GPU crop/straighten (2026-11-23, guide A2): the crop pair
         * rides after statsMode, append-only — cropActive (false = the
         * identity path) + cropParams (GpuCropMap.requestCrop's
         * five-float parcel: the mapRect'ed rect fractions + the raw
         * straighten angle; the dims-dependent folds live native-side).
         *
         * A3 GPU zebra (2026-11-23, guide A3): the zebra quad rides
         * LAST, APPEND-ONLY after the crop pair — zebraOn (false = the
         * gate folded, byte-identical pre-A3 frame) + the three
         * single-sourced knobs (threshold from
         * FrameHistogram.WHITE_CLIP_VALUE, period from
         * ZebraOverlay.STRIPE_PERIOD, alpha = ZebraOverlay.STRIPE_ALPHA
         * / 255f — the caller supplies them; no default hides the values
         * from the signature lock).
         */
        /** E0b-4b follow-up: the ENCODED twin of [nativePreviewSessionRenderFrameParcel] (see jni_bridge.cpp). */
        @JvmStatic private external fun nativePreviewSessionRenderYuvParcel(
            sessionHandle: Long,
            yPlane: ByteArray, cPlane: ByteArray,
            width: Int, height: Int, stride: Int, uvStride: Int, bitDepth: Int, fullRange: Boolean,
            matrix: Int, transfer: Int, primaries: Int, reduce: Int,
            gradeParcel: FloatArray,
            lutPath: String?,
            lutStrength: Float,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            warpActive: Boolean,
            warpM: FloatArray,
            statsMode: Int,
            cropActive: Boolean,
            cropParams: FloatArray,
            zebraOn: Boolean,
            zebraThreshold: Int,
            zebraPeriod: Int,
            zebraAlpha: Float,
        ): IntArray?

        @JvmStatic private external fun nativePreviewSessionRenderFrameParcel(
            sessionHandle: Long,
            clipHandle: Long,
            frameIndex: Int,
            maxDim: Int,
            gradeParcel: FloatArray,
            lutPath: String?,
            lutStrength: Float,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            warpActive: Boolean,
            warpM: FloatArray,
            statsMode: Int,
            cropActive: Boolean,
            cropParams: FloatArray,
            zebraOn: Boolean,
            zebraThreshold: Int,
            zebraPeriod: Int,
            zebraAlpha: Float,
        ): IntArray?

        /**
         * F1-6 (color model v2): the preview session's ADDITIVE nodes doors
         * around the F1-5 session seam (see jni_bridge.cpp's block). The
         * chain door clears with the empty wire — the K2 fast path.
         */
        @JvmStatic private external fun nativePreviewSessionInitNodes(
            sessionHandle: Long,
            nodesSource: String,
            vertexSource: String,
            tailDrtSource: String,
        ): IntArray?

        /** F1-8e: the Runnable the OpenDRT bake thread runs once per published table (null clears); see jni_bridge.cpp. */
        @JvmStatic private external fun nativePreviewSessionSetDrtReadyListener(sessionHandle: Long, listener: Runnable?)

        @JvmStatic private external fun nativePreviewSessionSetManualRotation(sessionHandle: Long, rotationDeg: Int)

        /** See [nativePreviewSessionInitNodes]. [drtUniforms] is required when the wire declares the OpenDRT output. */
        @JvmStatic private external fun nativePreviewSessionSetColorModelChain(
            sessionHandle: Long,
            chainWire: FloatArray,
            drtUniforms: FloatArray?,
        ): Boolean

        /** E0b-4b follow-up: the develop session's nodes doors (the preview pair, mirrored; see jni_bridge.cpp). */
        @JvmStatic private external fun nativeDevelopSessionInitNodes(
            sessionHandle: Long,
            nodesSource: String,
            vertexSource: String,
            tailDrtSource: String,
        ): IntArray?

        @JvmStatic private external fun nativeDevelopSessionSetColorModelChain(
            sessionHandle: Long,
            chainWire: FloatArray,
            drtUniforms: FloatArray?,
        ): Boolean

        @JvmStatic private external fun nativePreviewSessionClose(sessionHandle: Long)

        // ---- Cross-module wrappers (external decls stay private; see the
        // mangling note at the top of the JNI section) ----

        /** JNI bridge: see nativePreviewOpen. */
        internal fun jniPreviewOpen(fd: Int): IntArray? = nativePreviewOpen(fd)

        /** JNI bridge: see nativePreviewRender. */
        internal fun jniPreviewRender(
            handle: Long,
            frameIndex: Int,
            exposureEv: Float,
            highlights: Float,
            tempK: Float,
            tint: Float,
            saturation: Float,
            blackPoint: Float,
            whitePoint: Float,
            shadows: Float,
            midtones: Float,
            contrast: Float,
            asShot: Boolean,
            highlightReconstruction: Boolean,
            keepVignetting: Boolean,
            highlightRecovery: Boolean,
            glitterSuppress: Boolean,
            sharpness: Float,
            detail: Float,
            tonemap: Int,
            lutPath: String?,
            lutStrength: Float,
            noiseReduction: Float,
            chromaDenoise: Float,
            temporalNr: Boolean,
            temporalStrength: Float,
            wheelShadowX: Float,
            wheelShadowY: Float,
            wheelMidX: Float,
            wheelMidY: Float,
            wheelHighX: Float,
            wheelHighY: Float,
            splitShadowHue: Float,
            splitHighlightHue: Float,
            splitBalance: Float,
            gyroPath: String?,
            stabMode: Int,
            stabStrength: Float,
            stabZoomLimit: Float,
            stabFocalMm: Float,
            stabTrimMs: Float,
            maxDim: Int,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            /** F1-6: the v2 node chain's wire (null = the legacy fast path, byte-identical). */
            chainWire: FloatArray? = null,
            /**
             * D1 (docs/DCG_PLAN.md, report P1): the per-clip RAW Levels
             * override's eight slots, appended LAST with sentinel defaults
             * (null override = every slot -1 = metadata semantics, the
             * pre-D1 resolution bit-identical). The null-vs-slots fold is
             * [RawLevels.isDefault]; the
             * bridge packs them into the RawLevelsOverride developCpu
             * resolves by.
             */
            rawLevels: RawLevels? = null,
            /** D3: the clip's luma P85 at unit gain (0 = unmeasured = the legacy knee 0.18, bit-identical). */
            highlightKneeRef: Float = 0f,
            /** WP 6.5: selected DCP profile registry handle (0 = Embedded camera, byte-identical). */
            dcpHandle: Int = 0,
            /** WP 6.5: DCP option flags bitmask (bit 0 look, bit 1 tone, bit 2 exposureOffset). */
            dcpFlags: Int = 0,
        ): IntArray? = nativePreviewRender(
            handle, frameIndex,
            exposureEv, highlights, tempK, tint,
            saturation, blackPoint, whitePoint, shadows, midtones, contrast,
            asShot, highlightReconstruction, keepVignetting, highlightRecovery, glitterSuppress,
            sharpness, detail, tonemap,
            lutPath, lutStrength,
            noiseReduction, chromaDenoise,
            temporalNr, temporalStrength,
            wheelShadowX, wheelShadowY, wheelMidX, wheelMidY,
            wheelHighX, wheelHighY, splitShadowHue, splitHighlightHue, splitBalance,
            gyroPath, stabMode, stabStrength, stabZoomLimit, stabFocalMm, stabTrimMs,
            maxDim,
            lutRole, lutInGamut, lutInTransfer, lutOutGamut, lutOutTransfer,
            chainWire,
            rawLevels?.white ?: -1f, rawLevels?.blackR ?: -1f,
            rawLevels?.blackGr ?: -1f, rawLevels?.blackGb ?: -1f,
            rawLevels?.blackB ?: -1f,
            rawLevels?.clipR ?: -1f, rawLevels?.clipG ?: -1f,
            rawLevels?.clipB ?: -1f,
            highlightKneeRef,
            dcpHandle, dcpFlags,
        )

        /** JNI bridge: cached interactive render; see nativePreviewSessionRenderCached. */
        internal fun jniPreviewSessionRenderCached(
            handle: Long,
            frameIndex: Int,
            exposureEv: Float,
            highlights: Float,
            tempK: Float,
            tint: Float,
            saturation: Float,
            blackPoint: Float,
            whitePoint: Float,
            shadows: Float,
            midtones: Float,
            contrast: Float,
            asShot: Boolean,
            highlightReconstruction: Boolean,
            keepVignetting: Boolean,
            highlightRecovery: Boolean,
            glitterSuppress: Boolean,
            sharpness: Float,
            detail: Float,
            tonemap: Int,
            lutPath: String?,
            lutStrength: Float,
            noiseReduction: Float,
            chromaDenoise: Float,
            temporalNr: Boolean,
            temporalStrength: Float,
            wheelShadowX: Float,
            wheelShadowY: Float,
            wheelMidX: Float,
            wheelMidY: Float,
            wheelHighX: Float,
            wheelHighY: Float,
            splitShadowHue: Float,
            splitHighlightHue: Float,
            splitBalance: Float,
            gyroPath: String?,
            stabMode: Int,
            stabStrength: Float,
            stabZoomLimit: Float,
            stabFocalMm: Float,
            stabTrimMs: Float,
            maxDim: Int,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            /** F1-6: the v2 node chain's wire (null = the legacy fast path, byte-identical). */
            chainWire: FloatArray? = null,
            /**
             * D1 (docs/DCG_PLAN.md, report P1): the per-clip RAW Levels
             * override's eight slots, appended LAST with sentinel defaults
             * ([jniPreviewRender]'s own doc).
             */
            rawLevels: RawLevels? = null,
            /** D3: the clip's luma P85 at unit gain (0 = unmeasured = the legacy knee 0.18, bit-identical). */
            highlightKneeRef: Float = 0f,
            /** WP 6.5: selected DCP profile registry handle (0 = Embedded camera, byte-identical). */
            dcpHandle: Int = 0,
            /** WP 6.5: DCP option flags bitmask (bit 0 look, bit 1 tone, bit 2 exposureOffset). */
            dcpFlags: Int = 0,
        ): IntArray? = nativePreviewSessionRenderCached(
            handle, frameIndex,
            exposureEv, highlights, tempK, tint,
            saturation, blackPoint, whitePoint, shadows, midtones, contrast,
            asShot, highlightReconstruction, keepVignetting, highlightRecovery, glitterSuppress,
            sharpness, detail, tonemap,
            lutPath, lutStrength,
            noiseReduction, chromaDenoise,
            temporalNr, temporalStrength,
            wheelShadowX, wheelShadowY, wheelMidX, wheelMidY,
            wheelHighX, wheelHighY, splitShadowHue, splitHighlightHue, splitBalance,
            gyroPath, stabMode, stabStrength, stabZoomLimit, stabFocalMm, stabTrimMs,
            maxDim,
            lutRole, lutInGamut, lutInTransfer, lutOutGamut, lutOutTransfer,
            chainWire,
            rawLevels?.white ?: -1f, rawLevels?.blackR ?: -1f,
            rawLevels?.blackGr ?: -1f, rawLevels?.blackGb ?: -1f,
            rawLevels?.blackB ?: -1f,
            rawLevels?.clipR ?: -1f, rawLevels?.clipG ?: -1f,
            rawLevels?.clipB ?: -1f,
            highlightKneeRef,
            dcpHandle, dcpFlags,
        )

        /** JNI bridge: rawedit::ErrorCode of the last failed preview call. */
        internal fun jniPreviewErrorCode(): Int = nativePreviewErrorCode()

        /** JNI bridge: pipeline stage of the last failed preview call. */
        internal fun jniPreviewErrorStage(): Int = nativePreviewErrorStage()

        /** JNI bridge: see nativeMeasureHighlightKnee (engine thread only). */
        internal fun jniMeasureHighlightKnee(handle: Long): Float = nativeMeasureHighlightKnee(handle)

        /** JNI bridge: see nativeRawHistogram (engine thread only). */
        internal fun jniRawHistogram(handle: Long, frameIndex: Int): IntArray? =
            nativeRawHistogram(handle, frameIndex)

        /** JNI bridge: see nativeRawClipMap (engine thread only). */
        internal fun jniRawClipMap(handle: Long, frameIndex: Int): ByteArray? =
            nativeRawClipMap(handle, frameIndex)

        /** JNI bridge: see nativeDngExport (crop fractions = RAW-09). */
        internal fun jniDngExport(
            fd: Int,
            frameIndex: Int,
            manualRotationDeg: Int,
            cropX: Float,
            cropY: Float,
            cropW: Float,
            cropH: Float,
            outPath: String,
            dcpHandle: Int = 0,
        ): Boolean =
            nativeDngExport(fd, frameIndex, manualRotationDeg, cropX, cropY, cropW, cropH, outPath, dcpHandle)

        /** JNI bridge: see nativeLinearDngExport (RAW-13 Linear DNG, RAW-09 crop). */
        internal fun jniLinearDngExport(
            fd: Int,
            frameIndex: Int,
            manualRotationDeg: Int,
            cropX: Float,
            cropY: Float,
            cropW: Float,
            cropH: Float,
            outPath: String,
            dcpHandle: Int = 0,
        ): Boolean =
            nativeLinearDngExport(fd, frameIndex, manualRotationDeg, cropX, cropY, cropW, cropH, outPath, dcpHandle)

        // ---- Stacked "Clean frame" DNG export JNI (feature-expansion WP 10.3) ----

        /**
         * Merges [frameCount] frames around [frameIndex] (rawedit::stackCfa,
         * [robustness] = ghost protection) and writes the 16-bit CFA DNG at
         * [outPath] (rawedit::writeStackDng). The crop / manual rotation /
         * DCP follow the single-frame DNG export. [progress] hears [0, 1] on
         * the calling thread; returning false cancels (the call then fails
         * with code 5 = cancelled). Returns {used, rejected, meanEffective,
         * rejected frame indices...} or null on failure (error accessors say
         * why). Must run on the export engine thread.
         */
        @JvmStatic private external fun nativeStackDngExport(
            fd: Int,
            frameIndex: Int,
            frameCount: Int,
            robustness: Float,
            manualRotationDeg: Int,
            cropX: Float,
            cropY: Float,
            cropW: Float,
            cropH: Float,
            outPath: String,
            dcpHandle: Int,
            progress: java.util.function.DoublePredicate?,
        ): FloatArray?

        /** JNI bridge: see [nativeStackDngExport]. Throws IllegalStateException when the .so is absent. */
        internal fun jniStackDngExport(
            fd: Int,
            frameIndex: Int,
            frameCount: Int,
            robustness: Float,
            manualRotationDeg: Int,
            cropX: Float,
            cropY: Float,
            cropW: Float,
            cropH: Float,
            outPath: String,
            dcpHandle: Int,
            progress: java.util.function.DoublePredicate?,
        ): FloatArray? {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeStackDngExport(
                fd, frameIndex, frameCount, robustness, manualRotationDeg,
                cropX, cropY, cropW, cropH, outPath, dcpHandle, progress,
            )
        }

        // ---- CinemaDNG sequence export JNI (night E-F, docs/CINEMADNG_EXPORT_PLAN.md) ----

        /**
         * Writes ONE sequence frame's CFA DNG straight to the SAF child
         * document's WRITE fd [outFd] (no path, no byte[] across the seam —
         * a 4K frame is ~16-17 MB). The frame's TimeCodes (51043) derive
         * from the sequence's START timecode ([tcHour]/[tcMinute]/
         * [tcSecond]/[tcFrame], default 00:00:00:00) plus [frameOffset] at
         * the EXACT fps rational ([fpsNum]/[fpsDen] — 30000/1001 for
         * 29.97), and FrameRate (51044) carries the same rational. NO
         * grade: the CFA is the raw mosaic (the feature's own scope).
         * [outFd] is owned and closed by the CALLER; on false the
         * thread-local error accessors say why and whatever was written
         * stays (the caller deletes the document). Must run on the export
         * engine thread (thread-local error state + one decoder).
         */
        @JvmStatic private external fun nativeCinemaDngExportFrame(
            sourceFd: Int,
            frameIndex: Int,
            fpsNum: Int,
            fpsDen: Int,
            tcHour: Int,
            tcMinute: Int,
            tcSecond: Int,
            tcFrame: Int,
            frameOffset: Int,
            outFd: Int,
            dcpHandle: Int,
        ): Boolean

        /** JNI bridge: see [nativeCinemaDngExportFrame]. Throws IllegalStateException when the .so is absent. */
        internal fun jniCinemaDngExportFrame(
            sourceFd: Int,
            frameIndex: Int,
            fpsNum: Int,
            fpsDen: Int,
            tcHour: Int,
            tcMinute: Int,
            tcSecond: Int,
            tcFrame: Int,
            frameOffset: Int,
            outFd: Int,
            dcpHandle: Int = 0,
        ): Boolean {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeCinemaDngExportFrame(
                sourceFd, frameIndex, fpsNum, fpsDen,
                tcHour, tcMinute, tcSecond, tcFrame, frameOffset, outFd, dcpHandle,
            )
        }

        /**
         * CinemaDNG sequence audio (night E-F): [sampleRate, channels] of
         * the clip behind the ONE-SHOT fd (no session handle — the
         * sequence path is fd-based), or null when the clip has no audio /
         * the open failed. The MP4 exporter's handle-based seam stays
         * untouched.
         */
        @JvmStatic private external fun nativeAudioInfoForFd(fd: Int): IntArray?

        /** See [nativeAudioInfoForFd]. Throws IllegalStateException when the .so is absent. */
        internal fun jniAudioInfoFor(fd: Int): IntArray? {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeAudioInfoForFd(fd)
        }

        /**
         * CinemaDNG sequence audio: the whole clip's PCM (interleaved,
         * 16-bit) behind the ONE-SHOT fd, or null on failure / no audio
         * (the caller treats empty/null as the honest no-audio state).
         */
        @JvmStatic private external fun nativeReadAudioForFd(fd: Int): ShortArray?

        /** See [nativeReadAudioForFd]. Throws IllegalStateException when the .so is absent. */
        internal fun jniReadAudioFor(fd: Int): ShortArray? {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeReadAudioForFd(fd)
        }

        /**
         * JNI bridge: see nativeExportFrameParcel. Expression-bodied with
         * NO nativeAvailable guard — the caller (Mp4Exporter) goes through
         * requireNative() first. The parcel is the caller-built
         * GradeParcel.encode(grade) packet, built ONCE per grade change,
         * not re-encoded per frame.
         */
        internal fun jniExportFrameParcel(
            handle: Long,
            frameIndex: Int,
            gradeParcel: FloatArray,
            lutPath: String?,
            lutStrength: Float,
            gyroPath: String?,
            stabMode: Int,
            stabStrength: Float,
            stabZoomLimit: Float,
            stabFocalMm: Float,
            stabTrimMs: Float,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            /** F1-6: the v2 node chain's wire (null = the legacy fast path, byte-identical). */
            chainWire: FloatArray? = null,
        ): ByteArray? = nativeExportFrameParcel(
            handle, frameIndex, gradeParcel,
            lutPath, lutStrength,
            gyroPath, stabMode, stabStrength, stabZoomLimit, stabFocalMm, stabTrimMs,
            lutRole, lutInGamut, lutInTransfer, lutOutGamut, lutOutTransfer,
            chainWire,
        )

        /** JNI bridge (WP 5.2): see nativeExportFrameWorkingParcel; the caller's requireNative() first. */
        internal fun jniExportFrameWorkingParcel(
            handle: Long,
            frameIndex: Int,
            gradeParcel: FloatArray,
            lutPath: String?,
            lutStrength: Float,
            gyroPath: String?,
            stabMode: Int,
            stabStrength: Float,
            stabZoomLimit: Float,
            stabFocalMm: Float,
            stabTrimMs: Float,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            chainWire: FloatArray?,
        ): ShortArray? = nativeExportFrameWorkingParcel(
            handle, frameIndex, gradeParcel,
            lutPath, lutStrength,
            gyroPath, stabMode, stabStrength, stabZoomLimit, stabFocalMm, stabTrimMs,
            lutRole, lutInGamut, lutInTransfer, lutOutGamut, lutOutTransfer,
            chainWire,
        )

        /** JNI bridge (WP 5.2): see nativeProjectStage. */
        internal fun jniProjectStage(
            working: ShortArray, width: Int, height: Int, chainWire: FloatArray?,
            filmLut: Long = 0L, filmExposureEv: Float = 0f, filmStrength: Float = 0f, displayEncode: Boolean = false,
            filmSpatial: FloatArray? = null, filmSeed: Int = 0, frameIndex: Int = 0,
        ): ByteArray? = nativeProjectStage(
            working, width, height, chainWire, filmLut, filmExposureEv, filmStrength, displayEncode,
            filmSpatial, filmSeed, frameIndex,
        )

        /** JNI bridge (WP 5.9): see nativeProjectStageHdr. */
        internal fun jniProjectStageHdr(
            working: ShortArray, width: Int, height: Int, chainWire: FloatArray?,
            filmLut: Long, filmExposureEv: Float, filmStrength: Float, displayEncode: Boolean,
            filmSpatial: FloatArray?, filmSeed: Int, frameIndex: Int, hdrMode: Int,
        ): ShortArray? = nativeProjectStageHdr(
            working, width, height, chainWire, filmLut, filmExposureEv, filmStrength, displayEncode,
            filmSpatial, filmSeed, frameIndex, hdrMode,
        )

        /** JNI bridge (WP 6.3): see nativeFilmLutLoad / nativeFilmLutFree / nativeFilmStageWorking. */
        internal fun jniFilmLutLoad(halfBuffer: java.nio.ByteBuffer, size: Int, log2Values: Boolean): Long =
            nativeFilmLutLoad(halfBuffer, size, log2Values)

        internal fun jniFilmLutFree(handle: Long) = nativeFilmLutFree(handle)

        internal fun jniFilmStageWorking(
            working: ShortArray, width: Int, height: Int, filmLut: Long, exposureEv: Float, strength: Float,
            spatial: FloatArray? = null, seed: Int = 0, frameIndex: Int = 0,
        ): Boolean = nativeFilmStageWorking(working, width, height, filmLut, exposureEv, strength, spatial, seed, frameIndex)

        /** JNI bridge (WP 5.2): see nativeDisplayToWorking. */
        internal fun jniDisplayToWorking(rgb: ByteArray): ShortArray? = nativeDisplayToWorking(rgb)

        /** JNI bridge: ptsUs of frame [index] (-1 on a bad handle). */
        internal fun jniFramePtsUs(handle: Long, index: Int): Long = nativeFramePtsUs(handle, index)

        /**
         * JNI bridge: see nativeExportGradeCube. The G5 ".cube export"
         * adapter's door — the CALLER owns the nativeAvailable gate and
         * the SAF write; this wrapper never throws (the jniExportFrameParcel
         * convention: the caller's requireNative() first, the error
         * readback through [previewLastError] on a null).
         */
        internal fun jniExportGradeCube(
            gradeParcel: FloatArray,
            n: Int,
            inputMode: Int,
            chainWire: FloatArray?,
            lutPath: String?,
            lutStrength: Float,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            title: String?,
        ): ByteArray? = nativeExportGradeCube(
            gradeParcel, n, inputMode, chainWire,
            lutPath, lutStrength,
            lutRole, lutInGamut, lutInTransfer, lutOutGamut, lutOutTransfer,
            title,
        )

        /** JNI bridge: [sampleRate, channels] or null. */
        internal fun jniAudioInfo(handle: Long): IntArray? = nativeAudioInfo(handle)

        /**
         * JNI bridge: the E5 loudness normalization of [pcm] toward
         * [targetLufs] with a [tpDbtp] true-peak ceiling — the whole
         * clip's PCM in, the normalized PCM out, the honest report one
         * [jniAudioNormalizeReport] away. Throws IllegalStateException
         * when the .so is absent; null with the library loaded is a
         * malformed request and the error accessors say why.
         */
        internal fun jniAudioNormalize(
            pcm: ShortArray,
            sampleRate: Int,
            channels: Int,
            targetLufs: Float,
            tpDbtp: Float,
        ): ShortArray? {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeAudioNormalize(pcm, sampleRate, channels, targetLufs, tpDbtp)
        }

        /**
         * JNI bridge: the last jniAudioNormalize's report, as
         * [measuredLufs, measuredDbtp, finalLufs, finalDbtp,
         * appliedGainDb, iterations, skipped]. Unmeasurable values read
         * as Double.NEGATIVE_INFINITY.
         */
        internal fun jniAudioNormalizeReport(): DoubleArray? {
            if (!nativeAvailable) return null
            return nativeAudioNormalizeReport()
        }

        /**
         * JNI bridge: the E5-B remix + resample of [pcm] from
         * [sampleRate]/[channels] to [toRate]/[toChannels] (0 = keep the
         * source's own) — the whole clip's PCM in, the reshaped PCM out.
         * Throws IllegalStateException when the .so is absent; null with
         * the library loaded is a malformed request and the error
         * accessors say why.
         */
        internal fun jniAudioReshape(
            pcm: ShortArray,
            sampleRate: Int,
            channels: Int,
            toRate: Int,
            toChannels: Int,
        ): ShortArray? {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeAudioReshape(pcm, sampleRate, channels, toRate, toChannels)
        }

        /** JNI bridge: see nativeRgbToI420 (byte-exact toI420 twin). */
        internal fun jniRgbToI420(
            rgb: ByteArray,
            width: Int,
            height: Int,
            matrix: Int,
        ): ByteArray? = nativeRgbToI420(rgb, width, height, matrix)

        /** JNI bridge: see nativeRgbToI420Planes (direct-to-plane twin). */
        internal fun jniRgbToI420Planes(
            rgb: ByteArray,
            width: Int,
            height: Int,
            matrix: Int,
            yBuf: ByteBuffer,
            yStride: Int,
            uBuf: ByteBuffer,
            uStride: Int,
            uPixelStride: Int,
            vBuf: ByteBuffer,
            vStride: Int,
            vPixelStride: Int,
        ): Boolean = nativeRgbToI420Planes(
            rgb, width, height, matrix,
            yBuf, yStride, uBuf, uStride, uPixelStride, vBuf, vStride, vPixelStride,
        )

        /**
         * JNI bridge: see nativeRgbRotateScale (the fused rotate+scale
         * twin). Throws IllegalStateException when the .so is absent; null
         * with the library loaded is a malformed request — the dispatcher
         * falls back to the Kotlin pair, never a silent wrong frame.
         */
        internal fun jniRgbRotateScale(
            rgb: ByteArray,
            inW: Int,
            inH: Int,
            orientationDeg: Int,
            outW: Int,
            outH: Int,
            mode: Int,
        ): ByteArray? {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeRgbRotateScale(rgb, inW, inH, orientationDeg, outW, outH, mode)
        }

        /**
         * JNI bridge: see nativeExportFrameTimingMs — the six sub-stage
         * slots of the frame nativeExportFrameParcel just produced, read on the
         * export thread right after a successful call.
         */
        internal fun jniExportFrameTimingMs(): DoubleArray? =
            nativeExportFrameTimingMs()

        /** JNI bridge: see nativeEncodedDevelop. */
        internal fun jniEncodedDevelop(
            yPlane: ByteArray,
            uPlane: ByteArray,
            vPlane: ByteArray,
            width: Int,
            height: Int,
            stride: Int,
            uvStride: Int,
            semiPlanar: Boolean,
            isBt709: Boolean,
            orientationDeg: Int,
            bitDepth: Int,
            fullRange: Boolean,
            matrix: Int,
            transfer: Int,
            primaries: Int,
            exposureEv: Float,
            highlights: Float,
            tempK: Float,
            tint: Float,
            saturation: Float,
            blackPoint: Float,
            whitePoint: Float,
            shadows: Float,
            midtones: Float,
            contrast: Float,
            asShot: Boolean,
            highlightReconstruction: Boolean,
            keepVignetting: Boolean,
            highlightRecovery: Boolean,
            glitterSuppress: Boolean,
            sharpness: Float,
            detail: Float,
            tonemap: Int,
            lutPath: String?,
            lutStrength: Float,
            noiseReduction: Float,
            chromaDenoise: Float,
            temporalNr: Boolean,
            temporalStrength: Float,
            wheelShadowX: Float,
            wheelShadowY: Float,
            wheelMidX: Float,
            wheelMidY: Float,
            wheelHighX: Float,
            wheelHighY: Float,
            splitShadowHue: Float,
            splitHighlightHue: Float,
            splitBalance: Float,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            /** F1-6 (plan §8/K11): the v2 node chain's wire; null = the legacy fast path. */
            chainWire: FloatArray? = null,
        ): IntArray? = nativeEncodedDevelop(
            yPlane, uPlane, vPlane,
            width, height, stride, uvStride,
            semiPlanar, isBt709, orientationDeg,
            bitDepth, fullRange, matrix, transfer, primaries,
            exposureEv, highlights, tempK, tint,
            saturation, blackPoint, whitePoint, shadows, midtones, contrast,
            asShot, highlightReconstruction, keepVignetting, highlightRecovery, glitterSuppress,
            sharpness, detail, tonemap,
            lutPath, lutStrength,
            noiseReduction, chromaDenoise,
            temporalNr, temporalStrength,
            wheelShadowX, wheelShadowY, wheelMidX, wheelMidY,
            wheelHighX, wheelHighY, splitShadowHue, splitHighlightHue, splitBalance,
            lutRole, lutInGamut, lutInTransfer, lutOutGamut, lutOutTransfer,
            chainWire,
        )

        /** JNI bridge: readAudio for export sessions. */
        internal fun jniReadAudio(handle: Long): ShortArray? = nativeReadAudio(handle)

        /** JNI bridge: see nativeEncodedDevelopStriped. Same flat-register order as jniEncodedDevelop, plus stripeRows. */
        internal fun jniEncodedDevelopStriped(
            yPlane: ByteArray,
            uPlane: ByteArray,
            vPlane: ByteArray?,
            width: Int,
            height: Int,
            stride: Int,
            uvStride: Int,
            semiPlanar: Boolean,
            isBt709: Boolean,
            bitDepth: Int,
            fullRange: Boolean,
            matrix: Int,
            transfer: Int,
            primaries: Int,
            exposureEv: Float,
            highlights: Float,
            tempK: Float,
            tint: Float,
            saturation: Float,
            blackPoint: Float,
            whitePoint: Float,
            shadows: Float,
            midtones: Float,
            contrast: Float,
            asShot: Boolean,
            highlightReconstruction: Boolean,
            keepVignetting: Boolean,
            highlightRecovery: Boolean,
            glitterSuppress: Boolean,
            sharpness: Float,
            detail: Float,
            tonemap: Int,
            lutPath: String?,
            lutStrength: Float,
            noiseReduction: Float,
            chromaDenoise: Float,
            temporalNr: Boolean,
            temporalStrength: Float,
            wheelShadowX: Float,
            wheelShadowY: Float,
            wheelMidX: Float,
            wheelMidY: Float,
            wheelHighX: Float,
            wheelHighY: Float,
            splitShadowHue: Float,
            splitHighlightHue: Float,
            splitBalance: Float,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            chainWire: FloatArray? = null,
            stripeRows: Int = 0,
        ): ByteArray? = nativeEncodedDevelopStriped(
            yPlane, uPlane, vPlane,
            width, height, stride, uvStride,
            semiPlanar, isBt709,
            bitDepth, fullRange, matrix, transfer, primaries,
            exposureEv, highlights, tempK, tint,
            saturation, blackPoint, whitePoint, shadows, midtones, contrast,
            asShot, highlightReconstruction, keepVignetting, highlightRecovery, glitterSuppress,
            sharpness, detail, tonemap,
            lutPath, lutStrength,
            noiseReduction, chromaDenoise,
            temporalNr, temporalStrength,
            wheelShadowX, wheelShadowY, wheelMidX, wheelMidY,
            wheelHighX, wheelHighY, splitShadowHue, splitHighlightHue, splitBalance,
            lutRole, lutInGamut, lutInTransfer, lutOutGamut, lutOutTransfer,
            chainWire, stripeRows,
        )

        /**
         * JNI bridge: see nativeLutProbe. Throws IllegalStateException when
         * the .so is absent (the import flow maps that to a plain failure).
         */
        internal fun jniLutProbe(path: String): String? {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeLutProbe(path)
        }

        /**
         * JNI bridge: see nativeGyroSyncProbe. Throws IllegalStateException
         * when the .so is absent (the attach flow maps that to a plain
         * failure).
         */
        internal fun jniGyroSyncProbe(fd: Int, gyroPath: String): DoubleArray? {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeGyroSyncProbe(fd, gyroPath)
        }

        /**
         * JNI bridge: manual-rotation delta (0/90/180/270) from sidecar .gcsv
         * gravity over the clip's metadata fallback, or -1 when undecidable.
         */
        internal fun jniGcsvGravityDelta(fd: Int, gcsvText: String): Int {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeGcsvGravityDelta(fd, gcsvText)
        }

        /**
         * JNI bridge: see nativeContainerIdentity. Throws
         * IllegalStateException when the .so is absent; null otherwise
         * means the open failed (the extractor maps that to UNKNOWN
         * fields, never a fabricated identity).
         */
        internal fun jniContainerIdentity(fd: Int): ContainerIdentityK? {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeContainerIdentity(fd)
        }

        /**
         * JNI bridge: see nativeStabZoomProbe. Throws IllegalStateException
         * when the .so is absent; null otherwise means "no verdict" (the
         * caller shows no readout, never a fabricated zoom).
         */
        internal fun jniStabZoomProbe(
            handle: Long,
            gyroPath: String,
            stabMode: Int,
            stabStrength: Float,
            stabZoomLimit: Float,
            stabFocalMm: Float,
            stabTrimMs: Float,
        ): DoubleArray? {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeStabZoomProbe(
                handle, gyroPath, stabMode, stabStrength,
                stabZoomLimit, stabFocalMm, stabTrimMs,
            )
        }

        /**
         * JNI bridge: see nativeStabWarpResolve. Throws
         * IllegalStateException when the .so is absent; null otherwise
         * means "no verdict" — the caller folds it to warpActive=false +
         * identity M, never a fabricated warp.
         */
        internal fun jniStabWarpResolve(
            handle: Long,
            gyroPath: String?,
            stabMode: Int,
            stabStrength: Float,
            stabZoomLimit: Float,
            stabFocalMm: Float,
            stabTrimMs: Float,
            frameIndex: Int,
            maxDim: Int,
            // Round 3: preview passes true (the optical sync runs in the
            // background, the anchor carries the first frames); export
            // passes false and waits so every frame rides one offset.
            asyncRefine: Boolean = false,
        ): FloatArray? {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeStabWarpResolve(
                handle, gyroPath, stabMode, stabStrength,
                stabZoomLimit, stabFocalMm, stabTrimMs, frameIndex, maxDim, asyncRefine)
        }

        // ---- Image-based stabilization (package S4) ----
        // Every wrapper throws IllegalStateException when the .so is
        // absent (the gate every bridge wrapper uses). Load/resolve/probe
        // run on the clip handle's engine thread like every session call.

        /**
         * Loads the COMPLETE analysis file at [analysisPath] into [handle].
         * 0 = loaded; 1 bad handle; 2 missing/unreadable/stale/corrupt
         * file; 3 incomplete analysis; 4 not this clip (frame count).
         */
        internal fun jniImageStabLoad(handle: Long, analysisPath: String): Int {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativeImageStabLoad(handle, analysisPath)
        }

        /**
         * The image engine's per-frame verdict: the SAME 10-element layout as
         * [jniStabWarpResolve] ([0] active, [1..9] M) or null = no verdict
         * (no analysis loaded, dead handle, frame out of range). [strength]
         * is rawedit's 0..1; [rangeEnd] < 0 = through the last frame.
         */
        internal fun jniImageStabWarpResolve(
            handle: Long,
            mode: Int,
            strength: Float,
            zoomLimit: Float,
            rangeStart: Int,
            rangeEnd: Int,
            frameIndex: Int,
            maxDim: Int,
        ): FloatArray? {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativeImageStabWarpResolve(
                handle, mode, strength, zoomLimit, rangeStart, rangeEnd, frameIndex, maxDim)
        }

        /** See [ImageStabProbe]; null = no analysis loaded. */
        internal fun jniImageStabProbe(
            handle: Long,
            mode: Int,
            strength: Float,
            zoomLimit: Float,
            rangeStart: Int,
            rangeEnd: Int,
        ): DoubleArray? {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativeImageStabProbe(handle, mode, strength, zoomLimit, rangeStart, rangeEnd)
        }

        internal fun jniImageStabJobNew(): Int {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativeImageStabJobNew()
        }

        internal fun jniImageStabJobCancel(job: Int) {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            nativeImageStabJobCancel(job)
        }

        /** [done, total] frames of the slot's running analysis, or null. */
        internal fun jniImageStabJobProgress(job: Int): LongArray? {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativeImageStabJobProgress(job)
        }

        internal fun jniImageStabJobFree(job: Int) {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            nativeImageStabJobFree(job)
        }

        /**
         * Blocking whole-clip analysis of the clip behind [fd] into
         * [finalFile] (checkpointing to "<finalFile>.part", resuming from
         * it). 0 Done, 1 Cancelled (partial kept), 2 Failed, 3 I/O failure.
         * [threads] >= 2 adds a decode thread (bit-identical result).
         */
        internal fun jniImageStabAnalyze(fd: Int, finalFile: String, job: Int, threads: Int): Int {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativeImageStabAnalyze(fd, finalFile, job, threads)
        }

        // ---- Push-mode analysis (encoded/MP4 leg, audit item 3-1) ----
        // The Kotlin side owns the decoder and pushes each frame's
        // downscaled 8-bit luma; the native side owns the analyzer, the
        // checkpoint and the final atomic write. See the bridge comments.

        /**
         * Opens a push analysis session on slot [job], which the caller
         * MUST own first ([jniImageStabJobNew] set its inUse — the service's
         * jobNew -> pushBegin order). Returns the slot, or -1 when the slot
         * was never allocated or a push session is already open on it.
         * Resumes from the checkpoint: the first
         * [frame][jniImageStabPushAnalyzeSeed] re-seeds the analyzer, then
         * frames continue from the resumed count (read through
         * [jniImageStabJobProgress]).
         */
        internal fun jniImageStabPushAnalyzeBegin(finalFile: String, expectedFrames: Int, job: Int): Int {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativeImageStabPushAnalyzeBegin(finalFile, expectedFrames, job)
        }

        /**
         * Pushes one frame's 8-bit luma (tightly packed, w*h bytes).
         * 0 pushed, 1 cancelled (stop feeding), 2 bad args, 3 checkpoint
         * I/O failure (session aborted: call end).
         */
        internal fun jniImageStabPushAnalyzeFrame(slot: Int, luma: ByteArray, w: Int, h: Int, ptsUs: Long): Int {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativeImageStabPushAnalyzeFrame(slot, luma, w, h, ptsUs)
        }

        /** Re-seeds a resumed session with its last analyzed frame's luma. */
        internal fun jniImageStabPushAnalyzeSeed(slot: Int, luma: ByteArray, w: Int, h: Int): Int {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativeImageStabPushAnalyzeSeed(slot, luma, w, h)
        }

        /**
         * Closes the session: 0 Done (file written, partial removed),
         * 1 Cancelled (partial kept), 2 incomplete (nothing written),
         * 3 I/O failure. The slot is freed on every path.
         */
        internal fun jniImageStabPushAnalyzeEnd(slot: Int): Int {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativeImageStabPushAnalyzeEnd(slot)
        }

        // ---- The encoded leg's render side (audit item 3-1) ----

        /**
         * The stateless twin of [jniImageStabWarpResolve] for a clip with
         * NO handle: the verdict ([active, M x 9]) of the analysis FILE at
         * [analysisFile] for frame [frameIndex] of a [w]x[h] frame (the
         * coded-orientation dims the analysis luma was built from). Null =
         * no verdict (missing/stale file, out of range) — never a fabricated
         * warp. Plans are cached per (file, parameters); ONE file at a time
         * (the export engine serializes its callers).
         */
        internal fun jniImageStabWarpResolveFile(
            analysisFile: String,
            mode: Int,
            strength: Float,
            zoomLimit: Float,
            rangeStart: Int,
            rangeEnd: Int,
            frameIndex: Int,
            w: Int,
            h: Int,
        ): FloatArray? {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativeImageStabWarpResolveFile(
                analysisFile, mode, strength, zoomLimit, rangeStart, rangeEnd, frameIndex, w, h)
        }

        /**
         * Warps one packed ARGB frame (row-major, w*h ints) by the
         * [verdict] of [jniImageStabWarpResolveFile]. Inactive verdict =
         * the input returned untouched. Null on malformed input.
         */
        internal fun jniImageStabWarpArgb(argb: IntArray, w: Int, h: Int, verdict: FloatArray): IntArray? {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativeImageStabWarpArgb(argb, w, h, verdict)
        }

        @JvmStatic private external fun nativeImageStabLoad(handle: Long, analysisPath: String): Int

        @JvmStatic private external fun nativeImageStabWarpResolve(
            handle: Long,
            mode: Int,
            strength: Float,
            zoomLimit: Float,
            rangeStart: Int,
            rangeEnd: Int,
            frameIndex: Int,
            maxDim: Int,
        ): FloatArray?

        @JvmStatic private external fun nativeImageStabProbe(
            handle: Long,
            mode: Int,
            strength: Float,
            zoomLimit: Float,
            rangeStart: Int,
            rangeEnd: Int,
        ): DoubleArray?

        @JvmStatic private external fun nativeImageStabJobNew(): Int
        @JvmStatic private external fun nativeImageStabJobCancel(job: Int)
        @JvmStatic private external fun nativeImageStabJobProgress(job: Int): LongArray?
        @JvmStatic private external fun nativeImageStabJobFree(job: Int)
        @JvmStatic private external fun nativeImageStabAnalyze(
            fd: Int,
            finalFile: String,
            job: Int,
            threads: Int,
        ): Int

        @JvmStatic private external fun nativeImageStabPushAnalyzeBegin(
            finalFile: String,
            expectedFrames: Int,
            job: Int,
        ): Int

        @JvmStatic private external fun nativeImageStabPushAnalyzeFrame(
            slot: Int,
            luma: ByteArray,
            w: Int,
            h: Int,
            ptsUs: Long,
        ): Int

        @JvmStatic private external fun nativeImageStabPushAnalyzeSeed(
            slot: Int,
            luma: ByteArray,
            w: Int,
            h: Int,
        ): Int

        @JvmStatic private external fun nativeImageStabPushAnalyzeEnd(slot: Int): Int

        @JvmStatic private external fun nativeImageStabWarpResolveFile(
            analysisFile: String,
            mode: Int,
            strength: Float,
            zoomLimit: Float,
            rangeStart: Int,
            rangeEnd: Int,
            frameIndex: Int,
            w: Int,
            h: Int,
        ): FloatArray?

        @JvmStatic private external fun nativeImageStabWarpArgb(
            argb: IntArray,
            w: Int,
            h: Int,
            verdict: FloatArray,
        ): IntArray?

        /**
         * JNI bridge: see nativeSetSyncRefine. Throws IllegalStateException
         * when the .so is absent; otherwise the runtime toggle is set and
         * the NEXT stabilization plan (probe or render) is built under it —
         * flipping it invalidates the plan cache, so the once-per-key
         * refinement re-runs under the new flag. Unlike the two build
         * gates this wrapper has a UI caller (the stab sheet's sync-refine
         * switch), so it is internal, not init-private.
         */
        internal fun jniSetSyncRefine(enabled: Boolean) {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            nativeSetSyncRefine(enabled)
        }

        /**
         * JNI bridge: see nativeSetPreviewStatsEnabled. Throws
         * IllegalStateException when the .so is absent; otherwise the
         * bridge-level atomic flips and the NEXT GPU preview render skips
         * (or resumes) the stats draw + readback. The jniSetSyncRefine
         * runtime-toggle pattern: internal because a UI caller (the
         * measurement run's A/B switch) owns it, not the companion init.
         */
        internal fun jniSetPreviewStatsEnabled(enabled: Boolean) {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            nativeSetPreviewStatsEnabled(enabled)
        }

        /**
         * JNI bridge: see nativeGlesProbe. Throws IllegalStateException
         * when the .so is absent; contextOk=0 otherwise means "no GLES
         * context on this device" — an honest report, with the failing
         * EGL step in previewLastError.
         */
        internal fun jniGlesProbe(): DoubleArray? {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeGlesProbe()
        }

        /**
         * JNI bridge: see nativeGlesInfo (WP 0.3). The same throwaway probe
         * as [jniGlesProbe] plus the GL/EGL strings and the three
         * advertised-extension flags, as the 14-entry String array
         * [GlInfo.fromNative] maps. Throws IllegalStateException when the
         * .so is absent.
         */
        internal fun jniGlesInfo(): Array<String>? {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeGlesInfo()
        }

        /**
         * JNI bridge: see nativeGlesParity. Throws IllegalStateException
         * when the .so is absent; ran=0 otherwise means "the GPU pass
         * failed at a named stage" (previewLastError) — never a
         * fabricated verdict.
         */
        internal fun jniGlesParity(fd: Int, computeSource: String): DoubleArray? {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeGlesParity(fd, computeSource)
        }

        /**
         * JNI bridge: see nativeGlesFragmentParity ([caseIndex] selects the
         * parity case: 0 developLinear shape, 1 the default grade's real
         * stage list, 2 the tonemap sweep — stage 23 modes 1-5, worst case
         * across the five modes). Throws IllegalStateException when the
         * .so is absent; ran=0 otherwise means "the GPU fragment pass
         * failed at a named stage" (previewLastError) — never a fabricated
         * verdict.
         */
        internal fun jniGlesFragmentParity(
            fd: Int,
            vertexSource: String,
            vertex310Source: String,
            fragmentSource: String,
            storeFragmentSource: String,
            caseIndex: Int,
        ): DoubleArray? {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeGlesFragmentParity(
                fd, vertexSource, vertex310Source, fragmentSource, storeFragmentSource,
                caseIndex,
            )
        }

        /**
         * JNI bridge: see nativeGlesFragmentParityDiag (the A5 diagnosis
         * door: the same shared body as jniGlesFragmentParity behind a
         * string return — the mismatch histograms of the SAME run shape,
         * header line + three histogram lines, or the header line only
         * when the GPU stage failed). Throws IllegalStateException when
         * the .so is absent; null otherwise means a clip-level failure
         * (previewLastError) — never a fabricated verdict.
         */
        internal fun jniGlesFragmentParityDiag(
            fd: Int,
            vertexSource: String,
            vertex310Source: String,
            fragmentSource: String,
            storeFragmentSource: String,
            caseIndex: Int,
        ): String? {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeGlesFragmentParityDiag(
                fd, vertexSource, vertex310Source, fragmentSource, storeFragmentSource,
                caseIndex,
            )
        }

        /** JNI bridge: closeSource for export sessions. */
        internal fun jniCloseSource(handle: Long): Long {
            ImageStabLoads.forget(handle) // a reused slot must not inherit "loaded"
            return nativeCloseSource(handle)
        }

        /**
         * JNI bridge: the production GPU develop session (M3 commit a +
         * the M5 encoder-surface pair). All throw IllegalStateException
         * when the .so is absent. Open returns 0 on failure
         * (previewLastError names the EGL/compile/link step);
         * RenderFrame returns null on failure (the session latches
         * unhealthy with the same detail — the Kotlin dispatcher falls
         * the export back to CPU). The session handle is NOT a clip
         * handle: it addresses the session registry.
         */
        internal fun jniDevelopSessionOpen(
            vertexSource: String,
            vertex310Source: String,
            preFragmentSource: String,
            postFragmentSource: String,
            tailFragmentSource: String,
            sharpnessHSource: String,
            sharpnessVSource: String,
            detailHSource: String,
            detailVSource: String,
            warpFragmentSource: String,
            nrChromaHSource: String,
            nrChromaVSource: String,
            nrLumaSource: String,
            storeFragmentSource: String,
            blitFragmentSource: String,
            cllReduceFragmentSource: String,
        ): Long {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeDevelopSessionOpen(
                vertexSource, vertex310Source, preFragmentSource, postFragmentSource,
                tailFragmentSource, sharpnessHSource, sharpnessVSource,
                detailHSource, detailVSource, warpFragmentSource,
                nrChromaHSource, nrChromaVSource, nrLumaSource, storeFragmentSource,
                blitFragmentSource, cllReduceFragmentSource)
        }

        /** E1d: [jniDevelopSessionOpen] on an RGBA1010102 config (see [nativeDevelopSessionOpenTenBit]). */
        internal fun jniDevelopSessionOpenTenBit(
            vertexSource: String,
            vertex310Source: String,
            preFragmentSource: String,
            postFragmentSource: String,
            tailFragmentSource: String,
            sharpnessHSource: String,
            sharpnessVSource: String,
            detailHSource: String,
            detailVSource: String,
            warpFragmentSource: String,
            nrChromaHSource: String,
            nrChromaVSource: String,
            nrLumaSource: String,
            storeFragmentSource: String,
            blitFragmentSource: String,
            cllReduceFragmentSource: String,
        ): Long {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeDevelopSessionOpenTenBit(
                vertexSource, vertex310Source, preFragmentSource, postFragmentSource,
                tailFragmentSource, sharpnessHSource, sharpnessVSource,
                detailHSource, detailVSource, warpFragmentSource,
                nrChromaHSource, nrChromaVSource, nrLumaSource, storeFragmentSource,
                blitFragmentSource, cllReduceFragmentSource)
        }

        /** E1d: the 10-bit EGL config probe (a throwaway context on the calling thread). */
        internal fun jniDevelopTenBitProbe(): Boolean {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeDevelopTenBitProbe()
        }

        /**
         * JNI bridge: see nativeDevelopSessionRenderFrameParcel. GRADE
         * PARCEL (commit b): the develop session's ONLY render door — the
         * flat per-field wrapper died with the flat external decl. Same
         * no-default rule as every wrapper here (the signature-lock test
         * reflects over declared methods).
         */
        internal fun jniDevelopSessionRenderFrameParcel(
            sessionHandle: Long,
            clipHandle: Long,
            frameIndex: Int,
            gradeParcel: FloatArray,
            lutPath: String?,
            lutStrength: Float,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            warpActive: Boolean,
            warpM: FloatArray,
        ): ByteArray? {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeDevelopSessionRenderFrameParcel(
                sessionHandle, clipHandle, frameIndex, gradeParcel,
                lutPath, lutStrength, lutRole, lutInGamut, lutInTransfer,
                lutOutGamut, lutOutTransfer, warpActive, warpM)
        }

        /**
         * JNI bridge: the encoder-surface seam (M5 commit a). Both throw
         * IllegalStateException when the .so is absent. SetEncoderSurface
         * takes the MediaCodec input Surface as Any? (the JVM-loadability
         * rule); the ANativeWindow reference transfers to the session at
         * call entry, so the caller never releases it. RenderFrameToEncoder
         * returns false on refusal (lastError names the step; the
         * dispatcher answers with ONE honest fallback line).
         */
        internal fun jniDevelopSessionSetEncoderSurface(
            sessionHandle: Long,
            surface: Any?,
        ): Boolean {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeDevelopSessionSetEncoderSurface(sessionHandle, surface)
        }

        /**
         * rotationDeg has NO default value ON PURPOSE: the signature-lock
         * test reflects over declared methods matching this wrapper's
         * mangled name, and a Kotlin default parameter would emit a
         * `$default` synthetic that also matches — the "exactly one
         * wrapper" assertion would see two. Every caller passes it
         * explicitly (0 for the upright case). The same no-default rule
         * holds for every parameter of every wrapper here.
         * mcrawProxy (the MCRAW neutral proxy build): true = the TAIL
         * applies linearToMcrawProxy (the proxy transfer) instead of the
         * Rec.709 OETF. APPEND-ONLY. strideN (the MCRAW proxy's geometry
         * fix): 1 = the identity, > 1 = the bridge reduces the CFA before
         * the develop (the 1:1-pixels blit stays a plain copy). LAST.
         */
        internal fun jniDevelopSessionRenderFrameToEncoderParcel(
            sessionHandle: Long,
            clipHandle: Long,
            frameIndex: Int,
            ptsUs: Long,
            gradeParcel: FloatArray,
            lutPath: String?,
            lutStrength: Float,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            warpActive: Boolean,
            warpM: FloatArray,
            rotationDeg: Int,
            mcrawProxy: Boolean,
            strideN: Int,
            outputOetf: Int,
        ): Boolean {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativeDevelopSessionRenderFrameToEncoderParcel(
                sessionHandle, clipHandle, frameIndex, ptsUs, gradeParcel,
                lutPath, lutStrength, lutRole, lutInGamut, lutInTransfer,
                lutOutGamut, lutOutTransfer, warpActive, warpM, rotationDeg,
                mcrawProxy, strideN, outputOetf,
            )
        }

        internal fun jniDevelopSessionClose(sessionHandle: Long) {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            nativeDevelopSessionClose(sessionHandle)
        }

        /**
         * JNI bridge: the GPU preview session (M4 commit a). All four
         * throw IllegalStateException when the .so is absent. Open returns 0
         * on failure (previewLastError names the step; the CPU preview path
         * stays the default). SetSurface takes the SurfaceView's Surface as
         * Any? (the JVM-loadability rule — see the decl's KDoc) and returns
         * false on failure; the ANativeWindow reference transfers to the
         * session at call entry, so the caller never releases it.
         * RenderFrame returns the published stats pack ([w, h, pixels...],
         * the same shape the CPU preview publishes) or null on failure (the
         * session latches unhealthy with the same detail — the Kotlin gate
         * falls the preview back to CPU). The session handle is NOT a clip
         * handle: it addresses the preview session registry.
         */
        internal fun jniPreviewSessionOpen(
            vertexSource: String,
            vertex310Source: String,
            preFragmentSource: String,
            postFragmentSource: String,
            tailFragmentSource: String,
            sharpnessHSource: String,
            sharpnessVSource: String,
            detailHSource: String,
            detailVSource: String,
            warpFragmentSource: String,
            nrChromaHSource: String,
            nrChromaVSource: String,
            nrLumaSource: String,
            storeFragmentSource: String,
            windowFragmentSource: String,
        ): Long {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativePreviewSessionOpen(
                vertexSource, vertex310Source, preFragmentSource, postFragmentSource,
                tailFragmentSource, sharpnessHSource, sharpnessVSource,
                detailHSource, detailVSource, warpFragmentSource,
                nrChromaHSource, nrChromaVSource, nrLumaSource, storeFragmentSource,
                windowFragmentSource)
        }

        internal fun jniPreviewSessionSetSurface(
            sessionHandle: Long,
            surface: Any?,
        ): Boolean {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativePreviewSessionSetSurface(sessionHandle, surface)
        }

        /**
         * JNI bridge: see nativePreviewSessionRenderFrameParcel. GRADE
         * PARCEL (commit b): the preview session's ONLY render door — the
         * flat per-field wrapper died with the flat external decl. Same
         * no-default rule (the signature-lock test reflects over declared
         * methods). A1 async stats (2026-11-23): statsMode rides after
         * the warp pair — the per-request readback mode's native int
         * (PreviewStatsMode.native), folded with the master kill switch
         * on the native side. A2 GPU crop/straighten (2026-11-23, guide
         * A2): the crop pair rides after statsMode, append-only —
         * GpuCropMap.requestCrop's parcel, verbatim. A3 GPU zebra
         * (2026-11-23, guide A3): the zebra quad rides LAST, append-only
         * after the crop pair — the single-sourced knob values
         * (ZebraOverlay/FrameHistogram), verbatim.
         */
        /** The encoded frame's door into the PREVIEW session (window/stats/crop/zebra like the MCRAW door). */
        internal fun jniPreviewSessionRenderYuvParcel(
            sessionHandle: Long,
            yPlane: ByteArray, cPlane: ByteArray,
            width: Int, height: Int, stride: Int, uvStride: Int, bitDepth: Int, fullRange: Boolean,
            matrix: Int, transfer: Int, primaries: Int, reduce: Int,
            gradeParcel: FloatArray,
            lutPath: String?,
            lutStrength: Float,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            statsMode: Int,
            cropActive: Boolean,
            cropParams: FloatArray,
            zebraOn: Boolean,
            zebraThreshold: Int,
            zebraPeriod: Int,
            zebraAlpha: Float,
        ): IntArray? {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativePreviewSessionRenderYuvParcel(
                sessionHandle, yPlane, cPlane, width, height, stride, uvStride, bitDepth, fullRange,
                matrix, transfer, primaries, reduce, gradeParcel,
                lutPath, lutStrength, lutRole, lutInGamut, lutInTransfer, lutOutGamut, lutOutTransfer,
                false, floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), statsMode,
                cropActive, cropParams, zebraOn, zebraThreshold, zebraPeriod, zebraAlpha,
            )
        }

        internal fun jniPreviewSessionRenderFrameParcel(
            sessionHandle: Long,
            clipHandle: Long,
            frameIndex: Int,
            maxDim: Int,
            gradeParcel: FloatArray,
            lutPath: String?,
            lutStrength: Float,
            lutRole: Int,
            lutInGamut: Int,
            lutInTransfer: Int,
            lutOutGamut: Int,
            lutOutTransfer: Int,
            warpActive: Boolean,
            warpM: FloatArray,
            statsMode: Int,
            cropActive: Boolean,
            cropParams: FloatArray,
            zebraOn: Boolean,
            zebraThreshold: Int,
            zebraPeriod: Int,
            zebraAlpha: Float,
        ): IntArray? {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativePreviewSessionRenderFrameParcel(
                sessionHandle, clipHandle, frameIndex, maxDim, gradeParcel,
                lutPath, lutStrength, lutRole, lutInGamut, lutInTransfer,
                lutOutGamut, lutOutTransfer, warpActive, warpM, statsMode,
                cropActive, cropParams,
                zebraOn, zebraThreshold, zebraPeriod, zebraAlpha)
        }

        internal fun jniPreviewSessionClose(sessionHandle: Long) {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            nativePreviewSessionClose(sessionHandle)
        }

        /**
         * JNI bridge: the F1-6 nodes doors. See nativePreviewSessionInitNodes.
         * Returns [ok(0/1), fragmentUniformVectors, textureImageUnits] —
         * the two device limits the F1-5 init queried (the honest zeros
         * when the compile failed; the limits ride the answer either way).
         */
        internal fun jniPreviewSessionInitNodes(
            sessionHandle: Long,
            nodesSource: String,
            vertexSource: String,
            tailDrtSource: String,
        ): IntArray? {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativePreviewSessionInitNodes(
                sessionHandle, nodesSource, vertexSource, tailDrtSource,
            )
        }

        /**
         * JNI bridge: hands the session the grade's node chain (the wire)
         * and, for the OpenDRT output, the pre-resolved 77-float uniform
         * pack. False names the step in [previewLastError]. The EMPTY
         * wire clears the state — the plain v1 chain again (the K2 lock).
         */
        internal fun jniPreviewSessionSetColorModelChain(
            sessionHandle: Long,
            chainWire: FloatArray,
            drtUniforms: FloatArray?,
        ): Boolean {
            if (!nativeAvailable) {
                throw IllegalStateException(nativeUnavailableMessage)
            }
            return nativePreviewSessionSetColorModelChain(
                sessionHandle, chainWire, drtUniforms,
            )
        }

        /**
         * F1-8e: registers [listener] to run (on the native bake thread, once per published OpenDRT table) so
         * the editor can post ONE redraw; the old table keeps showing until then. Null clears it.
         */
        internal fun jniPreviewSessionSetDrtReadyListener(sessionHandle: Long, listener: Runnable?) {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            nativePreviewSessionSetDrtReadyListener(sessionHandle, listener)
        }

        /** Sets the GPU preview session's manual rotation delta (0/90/180/270 CW) folded into the window/stats passes. */
        internal fun jniPreviewSessionSetManualRotation(sessionHandle: Long, rotationDeg: Int) {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            nativePreviewSessionSetManualRotation(sessionHandle, rotationDeg)
        }

        /** The develop session's NODES programs (see [jniPreviewSessionInitNodes]); [ok, uniformVectors, textureUnits]. */
        internal fun jniDevelopSessionInitNodes(
            sessionHandle: Long,
            nodesSource: String,
            vertexSource: String,
            tailDrtSource: String,
        ): IntArray? {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativeDevelopSessionInitNodes(sessionHandle, nodesSource, vertexSource, tailDrtSource)
        }

        /** The develop session's node chain (the wire); the EMPTY wire clears it (see [jniPreviewSessionSetColorModelChain]). */
        internal fun jniDevelopSessionSetColorModelChain(
            sessionHandle: Long,
            chainWire: FloatArray,
            drtUniforms: FloatArray?,
        ): Boolean {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativeDevelopSessionSetColorModelChain(sessionHandle, chainWire, drtUniforms)
        }

        /** Last-error detail from the engine thread (thread-local in the bridge). */
        internal fun previewLastError(): String? = nativeLastError()

        // ---- WP 1.2: the layered compositor (jni_compositor.cpp; wrapper: NativeCompositor) ----
        // Single-thread contract: every call on a handle from the thread that created it.

        @JvmStatic private external fun nativeCompositorCreate(
            canvasW: Int, canvasH: Int, maxSlots: Int, preferFloat32: Boolean,
        ): Long
        @JvmStatic private external fun nativeCompositorIsFloat32(handle: Long): Boolean
        @JvmStatic private external fun nativeCompositorUpload(
            handle: Long, slot: Int, codes: ShortArray, w: Int, h: Int,
        ): Boolean
        @JvmStatic private external fun nativeCompositorBegin(handle: Long, r: Float, g: Float, b: Float): Boolean
        @JvmStatic private external fun nativeCompositorDrawLayer(
            handle: Long, slot: Int, placement: FloatArray, opacity: Float, mode: Int,
        ): Boolean
        @JvmStatic private external fun nativeCompositorDrawTransition(
            handle: Long, type: Int, p: Float, params: FloatArray?,
            aSlot: Int, aPlacement: FloatArray?, bSlot: Int, bPlacement: FloatArray?,
            opacity: Float, mode: Int,
        ): Boolean
        @JvmStatic private external fun nativeCompositorDrawBlendPair(
            handle: Long, aSlot: Int, bSlot: Int, w: Float, placement: FloatArray, opacity: Float, mode: Int,
        ): Boolean
        @JvmStatic private external fun nativeCompositorReadWorking16(handle: Long, out: ShortArray): Boolean
        @JvmStatic private external fun nativeCompositorReadArgb(handle: Long, out: IntArray, w: Int, h: Int): Boolean
        @JvmStatic private external fun nativeCompositorDestroy(handle: Long)
        @JvmStatic private external fun nativeCompositorLastError(): String?

        // ---- WP 6.4: the dcpParity case (jni_dcp.cpp; wrapper: DcpParity) ----
        @JvmStatic private external fun nativeGlesDcpParity(sources: Array<String>): DoubleArray?
        @JvmStatic private external fun nativeGlesDcpParityLastError(): String?

        /**
         * [ran, maxDiffLsb, mismatchCount, samples, sumAbsDiff]: the first four are GlesParityResult.fromArray's
         * contract (DcpParity slices them), the fifth is the suite's mean numerator (WP 13.1). null = JNI contract failure.
         */
        internal fun jniGlesDcpParity(sources: Array<String>): DoubleArray? {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
            return nativeGlesDcpParity(sources)
        }

        internal fun jniGlesDcpParityLastError(): String? = nativeGlesDcpParityLastError()

        // ---- WP 11.3: ML noise reduction (jni_ml.cpp; wrapper: MlDenoiseNative) ----
        @JvmStatic private external fun nativeMlCreate(path: String, preferGpu: Boolean, tileW: Int, tileH: Int, fp16: Boolean): Long
        @JvmStatic private external fun nativeMlLastError(): String?
        @JvmStatic private external fun nativeMlInfo(handle: Long): IntArray?
        @JvmStatic private external fun nativeMlDenoiseWorking16(handle: Long, codes: ShortArray, w: Int, h: Int, strength: Float): Boolean
        @JvmStatic private external fun nativeMlDenoiseRgb888(handle: Long, rgb: ByteArray, w: Int, h: Int, strength: Float): Boolean
        @JvmStatic private external fun nativeMlDenoiseFloat(
            handle: Long, input: FloatArray, w: Int, h: Int, strength: Float, out: FloatArray,
        ): Boolean
        @JvmStatic private external fun nativeMlRelease(handle: Long)

        internal fun jniMlCreate(path: String, preferGpu: Boolean, tileW: Int, tileH: Int, fp16: Boolean): Long =
            if (!nativeAvailable) 0L else nativeMlCreate(path, preferGpu, tileW, tileH, fp16)

        internal fun jniMlLastError(): String? =
            if (!nativeAvailable) nativeUnavailableMessage else nativeMlLastError()

        internal fun jniMlInfo(handle: Long): IntArray? = nativeMlInfo(handle)

        internal fun jniMlDenoiseWorking16(handle: Long, codes: ShortArray, w: Int, h: Int, strength: Float): Boolean =
            nativeMlDenoiseWorking16(handle, codes, w, h, strength)

        internal fun jniMlDenoiseRgb888(handle: Long, rgb: ByteArray, w: Int, h: Int, strength: Float): Boolean =
            nativeMlDenoiseRgb888(handle, rgb, w, h, strength)

        internal fun jniMlDenoiseFloat(handle: Long, input: FloatArray, w: Int, h: Int, strength: Float, out: FloatArray): Boolean =
            nativeMlDenoiseFloat(handle, input, w, h, strength, out)

        internal fun jniMlRelease(handle: Long) = nativeMlRelease(handle)

        // ---- WP 6.5: DCP camera profile probe + native handle registry (jni_dcp.cpp) ----
        @JvmStatic private external fun nativeDcpProbeBytes(bytes: ByteArray): Array<String>?
        @JvmStatic private external fun nativeDcpProbe(path: String): Array<String>?
        @JvmStatic private external fun nativeRegisterDcpProfile(path: String): Int
        @JvmStatic private external fun nativeDcpLastError(): String?

        internal fun jniDcpProbeBytes(bytes: ByteArray): Array<String>? =
            if (!nativeAvailable) null else runCatching { nativeDcpProbeBytes(bytes) }.getOrNull()

        internal fun jniDcpProbe(path: String): Array<String>? =
            if (!nativeAvailable) null else runCatching { nativeDcpProbe(path) }.getOrNull()

        internal fun jniRegisterDcpProfile(path: String): Int =
            if (!nativeAvailable) 0 else runCatching { nativeRegisterDcpProfile(path) }.getOrDefault(0)

        internal fun jniDcpLastError(): String? =
            if (!nativeAvailable) nativeUnavailableMessage else runCatching { nativeDcpLastError() }.getOrNull()

        private fun requireNative() {
            if (!nativeAvailable) throw IllegalStateException(nativeUnavailableMessage)
        }

        internal fun jniCompositorCreate(canvasW: Int, canvasH: Int, maxSlots: Int, preferFloat32: Boolean): Long {
            requireNative()
            return nativeCompositorCreate(canvasW, canvasH, maxSlots, preferFloat32)
        }

        internal fun jniCompositorIsFloat32(handle: Long): Boolean = nativeCompositorIsFloat32(handle)

        internal fun jniCompositorUpload(handle: Long, slot: Int, codes: ShortArray, w: Int, h: Int): Boolean =
            nativeCompositorUpload(handle, slot, codes, w, h)

        internal fun jniCompositorBegin(handle: Long, r: Float, g: Float, b: Float): Boolean =
            nativeCompositorBegin(handle, r, g, b)

        internal fun jniCompositorDrawLayer(handle: Long, slot: Int, placement: FloatArray, opacity: Float, mode: Int): Boolean =
            nativeCompositorDrawLayer(handle, slot, placement, opacity, mode)

        internal fun jniCompositorDrawTransition(
            handle: Long, type: Int, p: Float, params: FloatArray?,
            aSlot: Int, aPlacement: FloatArray?, bSlot: Int, bPlacement: FloatArray?,
            opacity: Float, mode: Int,
        ): Boolean = nativeCompositorDrawTransition(handle, type, p, params, aSlot, aPlacement, bSlot, bPlacement, opacity, mode)

        internal fun jniCompositorDrawBlendPair(
            handle: Long, aSlot: Int, bSlot: Int, w: Float, placement: FloatArray, opacity: Float, mode: Int,
        ): Boolean = nativeCompositorDrawBlendPair(handle, aSlot, bSlot, w, placement, opacity, mode)

        internal fun jniCompositorReadWorking16(handle: Long, out: ShortArray): Boolean =
            nativeCompositorReadWorking16(handle, out)

        internal fun jniCompositorReadArgb(handle: Long, out: IntArray, w: Int, h: Int): Boolean =
            nativeCompositorReadArgb(handle, out, w, h)

        internal fun jniCompositorDestroy(handle: Long) = nativeCompositorDestroy(handle)

        internal fun jniCompositorLastError(): String? = if (nativeAvailable) nativeCompositorLastError() else null

        // ---- WP 1.5: graphics over the delivery frame (jni_graphics.cpp, core GraphicsOver.h) ----
        @JvmStatic private external fun nativeGraphicsOver16(
            frame: ShortArray, w: Int, h: Int, transfer: Int, primaries: Int,
            pqWhite: Float, hlgWhite: Float,
            sprite: ByteArray, spriteW: Int, spriteH: Int,
            x: Float, y: Float, scale: Float, alpha: Float,
        ): Boolean
        @JvmStatic private external fun nativeGraphicsOver8(
            frame: ByteArray, w: Int, h: Int, transfer: Int,
            sprite: ByteArray, spriteW: Int, spriteH: Int,
            x: Float, y: Float, scale: Float, alpha: Float,
        ): Boolean

        internal fun jniGraphicsOver16(
            frame: ShortArray, w: Int, h: Int, transfer: Int, primaries: Int,
            pqWhite: Float, hlgWhite: Float,
            sprite: ByteArray, spriteW: Int, spriteH: Int,
            x: Float, y: Float, scale: Float, alpha: Float,
        ): Boolean {
            requireNative()
            return nativeGraphicsOver16(frame, w, h, transfer, primaries, pqWhite, hlgWhite, sprite, spriteW, spriteH, x, y, scale, alpha)
        }

        internal fun jniGraphicsOver8(
            frame: ByteArray, w: Int, h: Int, transfer: Int,
            sprite: ByteArray, spriteW: Int, spriteH: Int,
            x: Float, y: Float, scale: Float, alpha: Float,
        ): Boolean {
            requireNative()
            return nativeGraphicsOver8(frame, w, h, transfer, sprite, spriteW, spriteH, x, y, scale, alpha)
        }

        // ---- WP 5.2: per-frame title composition (jni_graphics.cpp, core GraphicsOver.h) ----
        @JvmStatic private external fun nativeComposeGlyphs(
            sprite: ByteArray, spriteW: Int, spriteH: Int, rects: IntArray,
            alpha: FloatArray?, dy: FloatArray?, reveal: Int, out: ByteArray,
        ): Boolean
        @JvmStatic private external fun nativeBoxBlur3(rgba: ByteArray, w: Int, h: Int, radius: Float): Boolean

        internal fun jniComposeGlyphs(
            sprite: ByteArray, spriteW: Int, spriteH: Int, rects: IntArray,
            alpha: FloatArray?, dy: FloatArray?, reveal: Int, out: ByteArray,
        ): Boolean {
            requireNative()
            return nativeComposeGlyphs(sprite, spriteW, spriteH, rects, alpha, dy, reveal, out)
        }

        internal fun jniBoxBlur3(rgba: ByteArray, w: Int, h: Int, radius: Float): Boolean {
            requireNative()
            return nativeBoxBlur3(rgba, w, h, radius)
        }

        // ---- WP 8.2: ProRes .mov writer (jni_prores.cpp, prores/ProResEncoder.h, core Yuv422.h) ----
        @JvmStatic private external fun nativeProResAvailable(): Boolean
        @JvmStatic private external fun nativeProResLastError(): String?
        @JvmStatic private external fun nativeProResOpen(fd: Int, wire: IntArray): Long
        @JvmStatic private external fun nativeProResConvertRgb8(handle: Long, slot: Int, rgb: ByteArray, w: Int, h: Int): Boolean
        @JvmStatic private external fun nativeProResConvertRgb16(handle: Long, slot: Int, rgb: ShortArray, w: Int, h: Int): Boolean
        @JvmStatic private external fun nativeProResConvertI420(handle: Long, slot: Int, i420: ByteArray, w: Int, h: Int): Boolean
        @JvmStatic private external fun nativeProResConvertYuv10(handle: Long, slot: Int, yuv: ShortArray, w: Int, h: Int): Boolean
        @JvmStatic private external fun nativeProResEncodeSlot(handle: Long, slot: Int, pts: Long): Boolean
        @JvmStatic private external fun nativeProResWriteAudio(handle: Long, pcm: ShortArray, frames: Int, ptsSamples: Long): Boolean
        @JvmStatic private external fun nativeProResFinish(handle: Long): Boolean
        @JvmStatic private external fun nativeProResRelease(handle: Long)

        /** True when the library is loaded AND was built with FFmpeg's prores_ks + mov (RITIM_HAVE_FFMPEG=1). */
        internal fun jniProResAvailable(): Boolean =
            nativeAvailable && runCatching { nativeProResAvailable() }.getOrDefault(false)

        internal fun jniProResLastError(): String? =
            if (!nativeAvailable) nativeUnavailableMessage else runCatching { nativeProResLastError() }.getOrNull()

        /** Opens the writer on [fd] (ownership passes to native, closed on every path). 0 = failure. */
        internal fun jniProResOpen(fd: Int, wire: IntArray): Long {
            requireNative()
            return nativeProResOpen(fd, wire)
        }

        internal fun jniProResConvertRgb8(handle: Long, slot: Int, rgb: ByteArray, w: Int, h: Int): Boolean =
            nativeProResConvertRgb8(handle, slot, rgb, w, h)

        internal fun jniProResConvertRgb16(handle: Long, slot: Int, rgb: ShortArray, w: Int, h: Int): Boolean =
            nativeProResConvertRgb16(handle, slot, rgb, w, h)

        internal fun jniProResConvertI420(handle: Long, slot: Int, i420: ByteArray, w: Int, h: Int): Boolean =
            nativeProResConvertI420(handle, slot, i420, w, h)

        internal fun jniProResConvertYuv10(handle: Long, slot: Int, yuv: ShortArray, w: Int, h: Int): Boolean =
            nativeProResConvertYuv10(handle, slot, yuv, w, h)

        internal fun jniProResEncodeSlot(handle: Long, slot: Int, pts: Long): Boolean =
            nativeProResEncodeSlot(handle, slot, pts)

        internal fun jniProResWriteAudio(handle: Long, pcm: ShortArray, frames: Int, ptsSamples: Long): Boolean =
            nativeProResWriteAudio(handle, pcm, frames, ptsSamples)

        internal fun jniProResFinish(handle: Long): Boolean = nativeProResFinish(handle)

        internal fun jniProResRelease(handle: Long) = nativeProResRelease(handle)

        // ---- WP 8.3: APV export (jni_apv.cpp: the P210 packer + the OpenAPV software encoder) ----
        @JvmStatic private external fun nativeApvLastError(): String?
        @JvmStatic private external fun nativeApvPackerCreate(w: Int, h: Int, cicpMatrix: Int): Long
        @JvmStatic private external fun nativeApvPackerConvertBytes(handle: Long, kind: Int, frame: ByteArray): Boolean
        @JvmStatic private external fun nativeApvPackerConvertShorts(handle: Long, kind: Int, frame: ShortArray): Boolean
        @JvmStatic private external fun nativeApvPackerWrite(
            handle: Long,
            y: java.nio.ByteBuffer, yRow: Int, yPix: Int,
            u: java.nio.ByteBuffer, uRow: Int, uPix: Int,
            v: java.nio.ByteBuffer, vRow: Int, vPix: Int,
        ): Boolean
        @JvmStatic private external fun nativeApvPackerRelease(handle: Long)
        @JvmStatic private external fun nativeApvSoftAvailable(): Boolean
        @JvmStatic private external fun nativeApvSoftOpen(wire: IntArray): Long
        @JvmStatic private external fun nativeApvSoftConvertBytes(handle: Long, slot: Int, kind: Int, frame: ByteArray): Boolean
        @JvmStatic private external fun nativeApvSoftConvertShorts(handle: Long, slot: Int, kind: Int, frame: ShortArray): Boolean
        @JvmStatic private external fun nativeApvSoftEncodeSlot(handle: Long, slot: Int): ByteArray?
        @JvmStatic private external fun nativeApvSoftConfigRecord(handle: Long): ByteArray?
        @JvmStatic private external fun nativeApvSoftRelease(handle: Long)

        internal fun jniApvLastError(): String? =
            if (!nativeAvailable) nativeUnavailableMessage else runCatching { nativeApvLastError() }.getOrNull()

        /** A P210 packer for [w]x[h] frames (core Yuv422 matrix from the CICP [cicpMatrix]). 0 = failure. */
        internal fun jniApvPackerCreate(w: Int, h: Int, cicpMatrix: Int): Long {
            requireNative()
            return nativeApvPackerCreate(w, h, cicpMatrix)
        }

        internal fun jniApvPackerConvertBytes(handle: Long, kind: Int, frame: ByteArray): Boolean =
            nativeApvPackerConvertBytes(handle, kind, frame)

        internal fun jniApvPackerConvertShorts(handle: Long, kind: Int, frame: ShortArray): Boolean =
            nativeApvPackerConvertShorts(handle, kind, frame)

        internal fun jniApvPackerWrite(
            handle: Long,
            y: java.nio.ByteBuffer, yRow: Int, yPix: Int,
            u: java.nio.ByteBuffer, uRow: Int, uPix: Int,
            v: java.nio.ByteBuffer, vRow: Int, vPix: Int,
        ): Boolean = nativeApvPackerWrite(handle, y, yRow, yPix, u, uRow, uPix, v, vRow, vPix)

        internal fun jniApvPackerRelease(handle: Long) = nativeApvPackerRelease(handle)

        /** True when the library is loaded AND was built with OpenAPV (RITIM_HAVE_OPENAPV=1). */
        internal fun jniApvSoftAvailable(): Boolean =
            nativeAvailable && runCatching { nativeApvSoftAvailable() }.getOrDefault(false)

        internal fun jniApvSoftOpen(wire: IntArray): Long {
            requireNative()
            return nativeApvSoftOpen(wire)
        }

        internal fun jniApvSoftConvertBytes(handle: Long, slot: Int, kind: Int, frame: ByteArray): Boolean =
            nativeApvSoftConvertBytes(handle, slot, kind, frame)

        internal fun jniApvSoftConvertShorts(handle: Long, slot: Int, kind: Int, frame: ShortArray): Boolean =
            nativeApvSoftConvertShorts(handle, slot, kind, frame)

        internal fun jniApvSoftEncodeSlot(handle: Long, slot: Int): ByteArray? = nativeApvSoftEncodeSlot(handle, slot)

        internal fun jniApvSoftConfigRecord(handle: Long): ByteArray? = nativeApvSoftConfigRecord(handle)

        internal fun jniApvSoftRelease(handle: Long) = nativeApvSoftRelease(handle)
    }
}
