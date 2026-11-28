package com.ritim.ritimcraw.util

/**
 * Compile-time feature switches. Flags gate behavior at the point of use;
 * they never rewrite stored data (GradeK, ExportStore keep whatever the
 * user saved, so flipping a flag back restores the old behavior as-is).
 */
object FeatureFlags {

    /**
     * Gyro stabilization (owner decision 2026-11-23): paused until the
     * MotionCam update that makes gyro-backed MCRAW stabilization easier.
     * The code stays (Stabilization.cpp, Sync.cpp, OpticalSync.cpp, the
     * Stabilize tab); with the flag false every preview and export path
     * renders unstabilized, no gyro log is matched or probed on import,
     * and the Stabilize tab shows the "Gyro mode will come with the
     * MotionCam update" notice instead of the controls. The image-based
     * mode (plan section 5b) is a separate, later package.
     */
    const val GYRO_STABILIZATION_ENABLED = false

    /**
     * Image-based (gyro-free) stabilization, docs/IMAGE_STAB_PLAN.md.
     * Ships ON by default (owner decision 2026-11-28, fix-stab-visibility):
     * the owner asked for the gyro stabilization control's place in the
     * editor to show the gyro-free image stabilization instead — so the
     * image engine's body IS the Stabilize tab's content on BOTH clip
     * kinds, visible with no debug property. The gyro engine stays paused
     * ([GYRO_STABILIZATION_ENABLED]); the flag never rewrites the stored
     * grade: a stored gyro-engine grade (stabilizationEngine 0/absent)
     * keeps rendering unstabilized through
     * [com.ritim.ritimcraw.engine.StabilizationGate.engineFor] until the
     * user flips the toggle, whose ON arm selects the image engine.
     *
     * Debug override (unchanged rule, brif 2026-11-27): the property can
     * only ever TURN ON, and only in a DEBUG build (read once per process;
     * staging/release never read it) — a no-op with the default on, kept
     * so the resolve rule and its JVM lock stay honest. NOT a const: the
     * read happens once per process, at first use.
     */
    val IMAGE_STABILIZATION_ENABLED: Boolean
        get() = imageStabEnabled

    /** The property can only ever TURN ON, and only in debug (resolveProxyEnabled's rule). */
    fun resolveImageStabEnabled(default: Boolean, isDebug: Boolean, prop: () -> String?): Boolean =
        default || (isDebug && prop() == "1")

    private val imageStabEnabled: Boolean by lazy {
        resolveImageStabEnabled(
            true,
            com.ritim.ritimcraw.BuildConfig.DEBUG,
        ) { readSystemProperty("debug.ritim.imagestab") }
    }

    /**
     * Background proxy generation (G3, docs/PROXY_PLAN.md): the P1 cache and
     * the E2 pure layers are always compiled in; this flag gates the WIRED
     * leg — the runtime's drive loop, the auto-enqueue pass and the storage
     * page's actions. Ships DARK for the first device leg (the owner's
     * morning run must confirm the real MediaCodec encode, the thermal
     * behaviour and the playback switch before the queue ever runs by
     * itself); the flag turns true after that acceptance, the owner's call.
     * While false: the runtime is constructed (its sweep only deletes crash
     * leftovers) but never started, no clip is ever auto-enqueued, and the
     * storage page renders read-only (no delete/cancel actions).
     */
    const val PROXY_PRODUCTION_DEFAULT = false

    /**
     * Debug-only force: `adb shell setprop debug.ritim.proxy 1` (read once per
     * process; staging/release never read the property, the same rule as the
     * native debug.ritim.* switches). It lifts a stored OFF to AUTOMATIC.
     */
    private val debugProxyForced: Boolean by lazy {
        resolveProxyEnabled(
            PROXY_PRODUCTION_DEFAULT,
            com.ritim.ritimcraw.BuildConfig.DEBUG,
        ) { readSystemProperty("debug.ritim.proxy") }
    }

    /**
     * The user's stored proxy mode (Settings), pushed here by AppNav at start and
     * on every change. This, not the compile-time default, is the source of truth.
     */
    @Volatile
    var storedProxyMode: com.ritim.ritimcraw.proxy.ProxyMode = com.ritim.ritimcraw.proxy.ProxyMode.DEFAULT

    /** The mode in force: the stored choice, with the debug property OR'd in. */
    val effectiveProxyMode: com.ritim.ritimcraw.proxy.ProxyMode
        get() = com.ritim.ritimcraw.proxy.ProxyMode.effective(storedProxyMode, debugProxyForced)

    /**
     * The proxy flag as the app reads it: one flag governs the runtime start, the
     * enqueue AND playback use of proxies; off means already-generated proxies are
     * ignored too.
     */
    val proxyEnabled: Boolean
        get() = effectiveProxyMode != com.ritim.ritimcraw.proxy.ProxyMode.OFF

    /** Pure resolution (JVM-testable): the property can only ever TURN ON, and only in debug. */
    fun resolveProxyEnabled(default: Boolean, isDebug: Boolean, prop: () -> String?): Boolean =
        default || (isDebug && prop() == "1")

    /**
     * (perf-encoder-prewarm) The encoder prewarm gate, the Rawr
     * kill-switch shape: `debug.ritim.prewarm` read once per process,
     * DEBUG builds only, and it can only ever TURN OFF — the default is
     * ON because the prewarm is a pure latency win with an honest
     * every-refusal fallback (a disabled pool is a set of null answers,
     * nothing else changes). `adb shell setprop debug.ritim.prewarm 0`
     * is the field kill switch; unsetting restores the default.
     */
    fun resolvePrewarmEnabled(isDebug: Boolean, prop: () -> String?): Boolean =
        !(isDebug && prop() == "0")

    private fun readSystemProperty(name: String): String? = runCatching {
        // Debug-only path (isDebug gate above); loadClass, not Class.forName, so no R8 keep rule is needed:
        // release/staging never reach this line.
        ClassLoader.getSystemClassLoader().loadClass("android.os.SystemProperties")
            .getMethod("get", String::class.java, String::class.java)
            .invoke(null, name, "") as? String
    }.getOrNull()
}
