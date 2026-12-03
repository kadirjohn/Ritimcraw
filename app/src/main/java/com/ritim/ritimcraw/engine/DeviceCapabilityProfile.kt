package com.ritim.ritimcraw.engine

import android.content.Context
import android.os.Build
import android.util.Log
import com.ritim.ritimcraw.data.AtomicFiles
import com.ritim.ritimcraw.data.JsonParser
import com.ritim.ritimcraw.data.ProjectJson
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

/**
 * WP 0.3 — what this device measured about itself, so device-dependent
 * decisions (preview decoder budget, pre-warm, preview tier drop) are
 * probed at run time instead of guessed (plan §0 "Cihaz").
 *
 * Persisted at `files/device/capability.json`, keyed by
 * [buildFingerprint] + [probeVersion]: a ROM update (new fingerprint) or
 * a probe change (new [DeviceCapabilityProfiles.PROBE_VERSION]) makes the
 * stored file stale and it is re-measured. Nothing here feeds a render or
 * an export byte yet — the profile is read-only data for later WPs.
 */
data class DeviceCapabilityProfile(
    val buildFingerprint: String,
    val mediaPerformanceClass: Int,
    val gl: GlInfo,
    val gpuOps: GpuOpsVerdict,
    val decoders: List<DecoderConcurrency>,
    val probeVersion: Int,
    val measuredAtMs: Long,
) {
    /** Replaces the entry with the same stream key (mime+profile+size+fps+depth) or appends. */
    fun withDecoder(d: DecoderConcurrency): DeviceCapabilityProfile =
        copy(decoders = decoders.filterNot { it.sameStream(d) } + d)
}

/**
 * The GL strings of the one throwaway probe context. [contextOk] false =
 * no context could be made (all other fields stay at their defaults).
 */
data class GlInfo(
    val contextOk: Boolean,
    val vendor: String,
    val renderer: String,
    val version: String,
    val glesMajor: Int,
    val glesMinor: Int,
    val maxTextureSize: Int,
    val extensions: String,
    val eglExtensions: String,
) {
    /** The GLES driver is a translation layer when the renderer says so. */
    val isAngle: Boolean get() = renderer.contains("ANGLE")

    companion object {
        val NONE = GlInfo(false, "", "", "", 0, 0, 0, "", "")

        /**
         * Maps the 14-entry `nativeGlesInfo` array (layout in jni_bridge.cpp)
         * to the GL info + the advertised-ops verdict. null for a short /
         * missing array (a JNI-level failure).
         */
        fun fromNative(v: Array<String>?): Pair<GlInfo, GpuOpsVerdict>? {
            if (v == null || v.size < 14) return null
            fun flag(i: Int) = v[i] == "1"
            val gl = GlInfo(
                contextOk = flag(0),
                vendor = v[6],
                renderer = v[7],
                version = v[8],
                glesMajor = v[1].toIntOrNull() ?: 0,
                glesMinor = v[2].toIntOrNull() ?: 0,
                maxTextureSize = v[5].toIntOrNull() ?: 0,
                extensions = v[9],
                eglExtensions = v[10],
            )
            val computeOk = flag(3)
            val ops = GpuOpsVerdict(
                // RGBA16F as a colour attachment: either extension makes it renderable on ES 3.x.
                rgba16fFbo = flag(4) || flag(11),
                computeOk = computeOk,
                // SSBOs + glMemoryBarrier are core in the ES 3.1 compute context computeOk proves.
                ssboBarrierOk = computeOk,
                // Not probed in v1 (needs a real 10-bit external-image sample): honest false.
                oes10bitOk = false,
                ahbImportOk = flag(12),
                recordableOk = flag(13),
            )
            return gl to ops
        }
    }
}

/**
 * GPU operations the later WPs gate on. All "advertised" (the driver's
 * extension strings / context version), not completeness-tested: a WP
 * that relies on one still keeps its own CPU fallback.
 */
data class GpuOpsVerdict(
    val rgba16fFbo: Boolean,
    val computeOk: Boolean,
    val ssboBarrierOk: Boolean,
    val oes10bitOk: Boolean,
    val ahbImportOk: Boolean,
    val recordableOk: Boolean,
) {
    companion object {
        val NONE = GpuOpsVerdict(false, false, false, false, false, false)
    }
}

/**
 * One measured decoder-concurrency row: how many decoders of [codecName]
 * ran at once for a real clip of this stream shape. [stoppedBy] says why
 * the count ended ([DecoderConcurrencyProbe] STOP_* values).
 */
data class DecoderConcurrency(
    val mime: String,
    val profile: Int,
    val width: Int,
    val height: Int,
    val fps: Int,
    val tenBit: Boolean,
    val maxConcurrent: Int,
    val codecName: String,
    val stoppedBy: String = "",
) {
    fun sameStream(o: DecoderConcurrency): Boolean =
        mime == o.mime && profile == o.profile && width == o.width && height == o.height &&
            fps == o.fps && tenBit == o.tenBit
}

/**
 * The profile's JSON (v: 1). Pure render/parse; anything this build cannot
 * read verbatim parses to null (re-measured, never guessed).
 */
object DeviceCapabilityWire {
    const val VERSION = 1

    fun render(p: DeviceCapabilityProfile): String {
        val sb = StringBuilder("{\"v\":").append(VERSION)
        sb.append(",\"buildFingerprint\":").append(ProjectJson.quote(p.buildFingerprint))
        sb.append(",\"mediaPerformanceClass\":").append(p.mediaPerformanceClass)
        sb.append(",\"probeVersion\":").append(p.probeVersion)
        sb.append(",\"measuredAtMs\":").append(p.measuredAtMs)
        val g = p.gl
        sb.append(",\"gl\":{\"contextOk\":").append(g.contextOk)
        sb.append(",\"vendor\":").append(ProjectJson.quote(g.vendor))
        sb.append(",\"renderer\":").append(ProjectJson.quote(g.renderer))
        sb.append(",\"version\":").append(ProjectJson.quote(g.version))
        sb.append(",\"glesMajor\":").append(g.glesMajor)
        sb.append(",\"glesMinor\":").append(g.glesMinor)
        sb.append(",\"maxTextureSize\":").append(g.maxTextureSize)
        sb.append(",\"isAngle\":").append(g.isAngle)
        sb.append(",\"extensions\":").append(ProjectJson.quote(g.extensions))
        sb.append(",\"eglExtensions\":").append(ProjectJson.quote(g.eglExtensions))
        sb.append('}')
        val o = p.gpuOps
        sb.append(",\"gpuOps\":{\"rgba16fFbo\":").append(o.rgba16fFbo)
        sb.append(",\"computeOk\":").append(o.computeOk)
        sb.append(",\"ssboBarrierOk\":").append(o.ssboBarrierOk)
        sb.append(",\"oes10bitOk\":").append(o.oes10bitOk)
        sb.append(",\"ahbImportOk\":").append(o.ahbImportOk)
        sb.append(",\"recordableOk\":").append(o.recordableOk)
        sb.append('}')
        sb.append(",\"decoders\":[")
        p.decoders.forEachIndexed { i, d ->
            if (i > 0) sb.append(',')
            sb.append("{\"mime\":").append(ProjectJson.quote(d.mime))
            sb.append(",\"profile\":").append(d.profile)
            sb.append(",\"width\":").append(d.width)
            sb.append(",\"height\":").append(d.height)
            sb.append(",\"fps\":").append(d.fps)
            sb.append(",\"tenBit\":").append(d.tenBit)
            sb.append(",\"maxConcurrent\":").append(d.maxConcurrent)
            sb.append(",\"codecName\":").append(ProjectJson.quote(d.codecName))
            sb.append(",\"stoppedBy\":").append(ProjectJson.quote(d.stoppedBy))
            sb.append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    fun parse(text: String): DeviceCapabilityProfile? = try {
        val p = JsonParser(text)
        val root = p.parseValue()
        p.skipWs()
        if (!p.atEnd()) throw IllegalArgumentException("trailing content")
        parseValue(root)
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun parseValue(raw: Any?): DeviceCapabilityProfile? {
        val m = raw as? Map<*, *> ?: return null
        if ((m["v"] as? Double)?.toInt() != VERSION) return null
        fun Map<*, *>.int(k: String): Int? = (this[k] as? Double)?.toInt()
        fun Map<*, *>.bool(k: String): Boolean? = this[k] as? Boolean
        fun Map<*, *>.str(k: String): String? = this[k] as? String
        val g = m["gl"] as? Map<*, *> ?: return null
        val gl = GlInfo(
            contextOk = g.bool("contextOk") ?: return null,
            vendor = g.str("vendor") ?: return null,
            renderer = g.str("renderer") ?: return null,
            version = g.str("version") ?: return null,
            glesMajor = g.int("glesMajor") ?: return null,
            glesMinor = g.int("glesMinor") ?: return null,
            maxTextureSize = g.int("maxTextureSize") ?: return null,
            extensions = g.str("extensions") ?: return null,
            eglExtensions = g.str("eglExtensions") ?: return null,
        )
        val o = m["gpuOps"] as? Map<*, *> ?: return null
        val ops = GpuOpsVerdict(
            rgba16fFbo = o.bool("rgba16fFbo") ?: return null,
            computeOk = o.bool("computeOk") ?: return null,
            ssboBarrierOk = o.bool("ssboBarrierOk") ?: return null,
            oes10bitOk = o.bool("oes10bitOk") ?: return null,
            ahbImportOk = o.bool("ahbImportOk") ?: return null,
            recordableOk = o.bool("recordableOk") ?: return null,
        )
        val decodersRaw = m["decoders"] as? List<*> ?: return null
        val decoders = decodersRaw.map { item ->
            val d = item as? Map<*, *> ?: return null
            DecoderConcurrency(
                mime = d.str("mime") ?: return null,
                profile = d.int("profile") ?: return null,
                width = d.int("width") ?: return null,
                height = d.int("height") ?: return null,
                fps = d.int("fps") ?: return null,
                tenBit = d.bool("tenBit") ?: return null,
                maxConcurrent = d.int("maxConcurrent") ?: return null,
                codecName = d.str("codecName") ?: return null,
                stoppedBy = d.str("stoppedBy") ?: "",
            )
        }
        return DeviceCapabilityProfile(
            buildFingerprint = m.str("buildFingerprint") ?: return null,
            mediaPerformanceClass = m.int("mediaPerformanceClass") ?: return null,
            gl = gl,
            gpuOps = ops,
            decoders = decoders,
            probeVersion = m.int("probeVersion") ?: return null,
            measuredAtMs = (m["measuredAtMs"] as? Double)?.toLong() ?: return null,
        )
    }
}

/**
 * `files/device/capability.json` — one file, replaced atomically (tmp +
 * fsync + rename). [load] returns the stored profile only when it belongs
 * to THIS build and THIS probe version; anything else means "re-measure".
 */
class DeviceCapabilityStore(private val dir: File) {
    val file: File get() = File(dir, FILE_NAME)

    fun load(fingerprint: String, probeVersion: Int): DeviceCapabilityProfile? {
        val f = file
        if (!f.exists()) return null
        val p = runCatching { DeviceCapabilityWire.parse(f.readText(StandardCharsets.UTF_8)) }
            .getOrNull() ?: return null
        return if (p.buildFingerprint == fingerprint && p.probeVersion == probeVersion) p else null
    }

    fun save(p: DeviceCapabilityProfile) {
        dir.mkdirs()
        AtomicFiles.writeText(file, DeviceCapabilityWire.render(p))
    }

    companion object {
        const val FILE_NAME = "capability.json"
    }
}

/**
 * Preview layer budget read from the profile. Without a decoder
 * measurement the preview assumes [DEFAULT_PREVIEW_CONCURRENT_DECODERS].
 */
object LayerBudget {
    const val DEFAULT_PREVIEW_CONCURRENT_DECODERS = 2

    /**
     * The smallest measured concurrency over the stored rows (the safe
     * bound for a mixed timeline), or the default when nothing was
     * measured. A row that measured 0 (not even one decoder ran) is not a
     * budget — it is ignored rather than turning the preview off.
     */
    fun previewConcurrentDecoders(profile: DeviceCapabilityProfile?): Int =
        profile?.decoders?.map { it.maxConcurrent }?.filter { it > 0 }?.minOrNull()
            ?: DEFAULT_PREVIEW_CONCURRENT_DECODERS

    /** The same, from the process-wide cached profile. */
    val previewConcurrentDecoders: Int
        get() = previewConcurrentDecoders(DeviceCapabilityProfiles.cached())

    /**
     * WP 1.4: the layered preview's session-pool capacity — the decoder budget plus one slot
     * for the pre-rolled next run (3 without a measurement, the plan's default).
     */
    fun previewSessions(profile: DeviceCapabilityProfile?): Int = previewConcurrentDecoders(profile) + 1

    /** The same, from the process-wide cached profile. */
    val previewSessions: Int
        get() = previewSessions(DeviceCapabilityProfiles.cached())
}

/**
 * Android glue: measures, caches and persists the profile. Every probe runs
 * on [executor] (one background thread) — never on a render, decode or UI
 * hot path. GL measurement is a single throwaway EGL context; the decoder
 * measurement runs only when a caller hands in a real user clip.
 */
object DeviceCapabilityProfiles {
    /** Bump when a probe changes meaning: every stored profile is then re-measured. */
    const val PROBE_VERSION = 1
    private const val TAG = "DeviceCapability"

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ritimcraw-capability").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    @Volatile private var current: DeviceCapabilityProfile? = null

    fun cached(): DeviceCapabilityProfile? = current

    fun store(context: Context): DeviceCapabilityStore =
        DeviceCapabilityStore(File(context.applicationContext.filesDir, "device"))

    private fun fingerprint(): String = Build.FINGERPRINT ?: ""

    /**
     * Loads the stored profile for this build, or measures GL + media class
     * and stores a fresh one (decoder rows start empty). Blocking: call it
     * from a background thread ([ensureAsync] does).
     */
    @Synchronized
    fun ensure(context: Context): DeviceCapabilityProfile {
        current?.let { if (it.buildFingerprint == fingerprint()) return it }
        val store = store(context)
        store.load(fingerprint(), PROBE_VERSION)?.let {
            current = it
            return it
        }
        val (gl, ops) = runCatching { GlInfo.fromNative(NativeSource.jniGlesInfo()) }
            .onFailure { Log.w(TAG, "gl probe failed: ${it.message}") }
            .getOrNull() ?: (GlInfo.NONE to GpuOpsVerdict.NONE)
        val profile = DeviceCapabilityProfile(
            buildFingerprint = fingerprint(),
            mediaPerformanceClass = Build.VERSION.MEDIA_PERFORMANCE_CLASS,
            gl = gl,
            gpuOps = ops,
            decoders = emptyList(),
            probeVersion = PROBE_VERSION,
            measuredAtMs = System.currentTimeMillis(),
        )
        runCatching { store.save(profile) }.onFailure { Log.w(TAG, "save failed: ${it.message}") }
        current = profile
        return profile
    }

    /** [ensure] on the background thread; [onReady] runs on that thread. */
    fun ensureAsync(context: Context, onReady: (DeviceCapabilityProfile) -> Unit = {}) {
        val app = context.applicationContext
        executor.execute {
            runCatching { onReady(ensure(app)) }
                .onFailure { Log.w(TAG, "ensure failed: ${it.message}") }
        }
    }

    /**
     * The decoder-concurrency trigger hook: call it when the user picks a
     * real encoded clip (never synthetic content). Runs in the background;
     * no-op when this stream shape is already measured on this build.
     * [openFd] must return a fresh readable descriptor the probe owns and
     * closes (the clip is read once, up to its first few samples).
     *
     * The caller must not trigger it while the preview is opening decoders
     * of its own: the probe briefly holds up to 4 decoders.
     */
    fun requestDecoderProbe(
        context: Context,
        openFd: () -> android.os.ParcelFileDescriptor?,
        onDone: (DeviceCapabilityProfile) -> Unit = {},
    ) {
        val app = context.applicationContext
        executor.execute {
            runCatching {
                val base = ensure(app)
                val pfd = openFd() ?: return@runCatching
                val clip = pfd.use { MediaCodecProbeClip.read(it.fileDescriptor) } ?: return@runCatching
                val key = clip.stream
                if (base.decoders.any { it.sameStream(key) }) return@runCatching
                val result = DecoderConcurrencyProbe(MediaCodecProbeFactory(clip)).run()
                val updated = synchronized(this) {
                    val p = (current ?: base).withDecoder(
                        key.copy(
                            maxConcurrent = result.maxConcurrent,
                            codecName = clip.codecName,
                            stoppedBy = result.stoppedBy,
                        ),
                    )
                    store(app).save(p)
                    current = p
                    p
                }
                onDone(updated)
            }.onFailure { Log.w(TAG, "decoder probe failed: ${it.message}") }
        }
    }
}
