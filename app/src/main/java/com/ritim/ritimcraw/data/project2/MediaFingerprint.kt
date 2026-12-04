package com.ritim.ritimcraw.data.project2

import java.io.EOFException
import java.io.IOException
import java.security.MessageDigest

/** A source's stable identity inside one project (the `MediaSource.id`). */
internal typealias SourceId = String

/**
 * What Ritimcraw remembers about one media file so it can later tell "same
 * file", "same file touched" and "a different file at the same place" apart
 * (WP 1.4). Cheap to take and cheap to compare: no field needs a full read.
 *
 * Unknown values are explicit: `-1` for the numbers, `""` for the strings.
 * Unknown fields found in a saved fingerprint are kept in [extras] and written
 * back (plan D17), so a newer build's additions survive an older build's save.
 *
 *  - [displayName]: the user-visible name (OpenableColumns.DISPLAY_NAME).
 *  - [sizeBytes]: byte length.
 *  - [durationMs]: media duration when known (filled by the deep check).
 *  - [modifiedAtMs]: last-modified time reported by the provider.
 *  - [sampleHash] / [hashAlgorithm]: sampled hash (see [MediaSampling]).
 *    Comparable only when both sides carry the same algorithm tag.
 *  - [uri]: the file path or content:// URI it was seen at. Portable archives
 *    drop it ([toJson] `includeLocation = false`): a location is device-local.
 */
internal data class MediaFingerprint(
    val displayName: String = "",
    val sizeBytes: Long = UNKNOWN,
    val durationMs: Long = UNKNOWN,
    val modifiedAtMs: Long = UNKNOWN,
    val sampleHash: String = "",
    val hashAlgorithm: String = "",
    val uri: String = "",
    val extras: Map<String, JsonValue> = emptyMap(),
) {
    val hasHash: Boolean get() = sampleHash.isNotEmpty() && hashAlgorithm.isNotEmpty()

    /** True when both carry a hash from the same algorithm (so equality is meaningful). */
    fun hashComparableWith(other: MediaFingerprint): Boolean =
        hasHash && other.hasHash && hashAlgorithm == other.hashAlgorithm

    /**
     * Fills only what THIS fingerprint does not know from [observed]; known
     * values are never overwritten (used to adopt a baseline for a source that
     * had none, without silently re-baselining a changed file).
     */
    fun fillMissingFrom(observed: MediaFingerprint): MediaFingerprint = copy(
        displayName = displayName.ifEmpty { observed.displayName },
        sizeBytes = if (sizeBytes >= 0) sizeBytes else observed.sizeBytes,
        durationMs = if (durationMs >= 0) durationMs else observed.durationMs,
        modifiedAtMs = if (modifiedAtMs >= 0) modifiedAtMs else observed.modifiedAtMs,
        sampleHash = if (hasHash) sampleHash else observed.sampleHash,
        hashAlgorithm = if (hasHash) hashAlgorithm else observed.hashAlgorithm,
        uri = uri.ifEmpty { observed.uri },
    )

    fun toJson(includeLocation: Boolean = true): JsonValue.Obj {
        val f = LinkedHashMap<String, JsonValue>()
        if (displayName.isNotEmpty()) f[K_NAME] = JsonValue.Str(displayName)
        if (sizeBytes >= 0) f[K_SIZE] = JsonValue.Num.of(sizeBytes)
        if (durationMs >= 0) f[K_DURATION] = JsonValue.Num.of(durationMs)
        if (modifiedAtMs >= 0) f[K_MODIFIED] = JsonValue.Num.of(modifiedAtMs)
        if (hasHash) {
            f[K_HASH] = JsonValue.Str(sampleHash)
            f[K_HASH_ALGO] = JsonValue.Str(hashAlgorithm)
        }
        if (includeLocation && uri.isNotEmpty()) f[K_URI] = JsonValue.Str(uri)
        for ((k, v) in extras) if (k !in f) f[k] = v
        return JsonValue.Obj(f)
    }

    companion object {
        const val UNKNOWN = -1L

        private const val K_NAME = "name"
        private const val K_SIZE = "size"
        private const val K_DURATION = "durationMs"
        private const val K_MODIFIED = "modifiedAt"
        private const val K_HASH = "hash"
        private const val K_HASH_ALGO = "hashAlgo"
        private const val K_URI = "uri"

        /**
         * Lenient per-field read (D17): a field of the wrong type is treated as
         * unknown AND kept verbatim in [extras] so a rewrite does not destroy it.
         * A hash without an algorithm tag is unusable and kept as unknown.
         */
        fun fromJson(v: JsonValue?): MediaFingerprint? {
            val o = v as? JsonValue.Obj ?: return null
            val extras = LinkedHashMap<String, JsonValue>()
            for ((k, x) in o.fields) extras[k] = x

            fun str(key: String): String {
                val s = (o[key] as? JsonValue.Str)?.value
                if (s != null) extras.remove(key)
                return s ?: ""
            }

            fun long(key: String): Long {
                val n = (o[key] as? JsonValue.Num)?.asLong()
                if (n != null && n >= 0) {
                    extras.remove(key)
                    return n
                }
                return UNKNOWN
            }

            val hash = str(K_HASH)
            val algo = str(K_HASH_ALGO)
            if (hash.isEmpty() || algo.isEmpty()) {
                // Unusable half-pair: keep whatever was there verbatim.
                o[K_HASH]?.let { extras[K_HASH] = it }
                o[K_HASH_ALGO]?.let { extras[K_HASH_ALGO] = it }
            }
            return MediaFingerprint(
                displayName = str(K_NAME),
                sizeBytes = long(K_SIZE),
                durationMs = long(K_DURATION),
                modifiedAtMs = long(K_MODIFIED),
                sampleHash = if (algo.isEmpty()) "" else hash,
                hashAlgorithm = if (hash.isEmpty()) "" else algo,
                uri = str(K_URI),
                extras = extras,
            )
        }
    }
}

/**
 * The sampled hash: SHA-256 over the file size (8 bytes, big-endian) followed
 * by up to three [SAMPLE_BYTES] windows. A big `.mcraw`/`.mp4` is never read
 * whole: at most `3 × 64 KiB` is read, however large the file is.
 *
 *  - size ≤ 3 × [SAMPLE_BYTES]: the whole file is the one window (exact).
 *  - larger: head `[0, S)`, middle `[size/2 − S/2, +S)`, tail `[size − S, +S)`;
 *    the windows never overlap (size > 3S ⇒ middle starts after S and ends
 *    before size − S).
 *
 * Bytes outside the windows are not covered; that is the speed/strength trade
 * this tier makes. The size is part of the digest, so any length change is
 * caught even when the windows happen to be identical. Callers that need a
 * byte-exact guarantee run a full SHA-256 themselves (relink's "single user
 * confirmation" path), never this.
 */
internal object MediaSampling {

    const val SAMPLE_BYTES = 64 * 1024

    /** Bumped if the window layout or digest recipe ever changes. */
    const val ALGORITHM = "sha256-3x64k-v1"

    /** Most bytes [hash] will ever ask for. */
    const val MAX_BYTES_READ = 3 * SAMPLE_BYTES

    /** The `(offset, length)` windows read for a file of [size] bytes. */
    fun windows(size: Long): List<Pair<Long, Int>> {
        require(size >= 0) { "size must be known" }
        if (size == 0L) return emptyList()
        if (size <= MAX_BYTES_READ) return listOf(0L to size.toInt())
        val s = SAMPLE_BYTES.toLong()
        return listOf(0L to SAMPLE_BYTES, (size / 2 - s / 2) to SAMPLE_BYTES, (size - s) to SAMPLE_BYTES)
    }

    /**
     * Lower-case hex digest. [read] must return exactly `length` bytes
     * (blocking IO; the caller runs this off the main thread). A short or
     * oversized answer is an [IOException]: the file is mid-write/mid-sync or
     * the provider lied, which callers treat as "temporarily unreachable",
     * never as "different file".
     */
    fun hash(size: Long, read: (offset: Long, length: Int) -> ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        var n = size
        val lenBytes = ByteArray(8)
        for (i in 7 downTo 0) { lenBytes[i] = (n and 0xFF).toByte(); n = n ushr 8 }
        md.update(lenBytes)
        for ((offset, length) in windows(size)) {
            val bytes = read(offset, length)
            if (bytes.size < length) throw EOFException("short read at $offset: ${bytes.size} of $length bytes")
            if (bytes.size > length) throw IOException("provider returned ${bytes.size} bytes for a $length byte window")
            md.update(bytes)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

/** Takes a fresh [MediaFingerprint] of a file (import, relink candidates, baseline refresh). */
internal object MediaFingerprinter {

    /**
     * Blocking: run off the main thread. [withHash] = false is the cheap tier
     * (name/size/mtime only, no content read), the right one for listing a
     * whole folder of relink candidates before narrowing them by size.
     * Exceptions are the probe's own (SecurityException, IOException, ...).
     */
    fun capture(probe: MediaProbe, uri: String, withHash: Boolean = true, withDuration: Boolean = true): MediaFingerprint {
        val size = probe.size(uri)
        val base = MediaFingerprint(
            displayName = probe.displayName(uri).orEmpty(),
            sizeBytes = size,
            modifiedAtMs = probe.lastModified(uri),
            uri = uri,
        )
        val hashed = if (withHash && size >= 0) {
            base.copy(
                sampleHash = MediaSampling.hash(size) { o, l -> probe.openSample(uri, o, l) },
                hashAlgorithm = MediaSampling.ALGORITHM,
            )
        } else {
            base
        }
        return if (withDuration) hashed.copy(durationMs = probe.durationMs(uri)) else hashed
    }
}
