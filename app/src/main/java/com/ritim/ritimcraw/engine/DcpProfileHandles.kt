package com.ritim.ritimcraw.engine

/**
 * Turns a selected DCP profile's SHA-256 [id] into the process-wide native
 * `gles::DcpRegistry` handle carried by the grade parcel and flat preview/DNG
 * JNI doors (WP 6.5, modeled after [NodeLutHandles]).
 *
 * [pathFor] is installed by AppNav from [com.ritim.ritimcraw.data.CameraProfileStore];
 * [register] defaults to [NativeSource.jniRegisterDcpProfile] and is replaceable
 * in tests. An absent resolver, missing file, or failed parse answers 0
 * (Embedded camera fallback — never crashes).
 */
object DcpProfileHandles {
    @Volatile var pathFor: (String) -> String? = { null }
    @Volatile var register: (String) -> Int = { NativeSource.jniRegisterDcpProfile(it) }
    private val cache = HashMap<String, Int>()

    @Synchronized
    fun handleFor(profileId: String): Int {
        if (profileId.isBlank()) return 0
        cache[profileId]?.let { return it }
        val path = pathFor(profileId) ?: return 0
        val h = register(path)
        if (h > 0) cache[profileId] = h
        return h
    }

    @Synchronized
    fun evict(profileId: String) {
        cache.remove(profileId)
    }

    @Synchronized
    internal fun clearForTest() = cache.clear()
}
