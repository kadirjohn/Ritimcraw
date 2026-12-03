package com.ritim.ritimcraw.data

import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.project2.JsonValues
import com.ritim.ritimcraw.engine.NativeSource
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Result of native `parseDcp` validation on a `.dcp` file (WP 6.5).
 */
data class DcpProbeInfo(
    val name: String,
    val uniqueCameraModel: String,
    val illuminants: Int,
    val hasLook: Boolean,
    val hasTone: Boolean,
    val embedPolicy: Int = 0,
    val unsupported: Int = 0,
    val baselineExposureOffset: Float = 0f,
)

/**
 * One imported DCP camera profile in [CameraProfileStore] (`index.json` entry).
 */
data class CameraProfileInfo(
    val id: String,
    val name: String,
    val uniqueCameraModel: String,
    val illuminants: Int,
    val hasLook: Boolean,
    val hasTone: Boolean,
    val unsupported: Int,
    val importedAt: Long,
    val embedPolicy: Int = 0,
    val baselineExposureOffset: Float = 0f,
) {
    /**
     * True when this profile's `UniqueCameraModel` matches the clip's
     * `ContainerIdentity` camera model string (case-insensitive, trimmed).
     */
    fun matchesCamera(clipCameraModel: String?): Boolean {
        val p = uniqueCameraModel.trim().lowercase()
        val c = clipCameraModel?.trim()?.lowercase().orEmpty()
        if (p.isEmpty() || c.isEmpty()) return false
        if (p == c) return true
        val shorter = minOf(p.length, c.length)
        return shorter >= 3 && (p.contains(c) || c.contains(p))
    }

    val hasUnsupportedFeatures: Boolean get() = unsupported != 0
    val hasRgbTables: Boolean get() = (unsupported and UNSUPPORTED_RGB_TABLES) != 0
    val hasPgtm: Boolean get() = (unsupported and UNSUPPORTED_PGTM) != 0
    val hasPgtm2: Boolean get() = (unsupported and UNSUPPORTED_PGTM2) != 0
    val hasHdrOverrange: Boolean get() = (unsupported and UNSUPPORTED_HDR_OVERRANGE) != 0

    companion object {
        // Matches core/include/rawedit/Dcp.h kDcpUnsupported* bits.
        const val UNSUPPORTED_RGB_TABLES = 1 shl 0
        const val UNSUPPORTED_PGTM = 1 shl 1
        const val UNSUPPORTED_PGTM2 = 1 shl 2
        const val UNSUPPORTED_HDR_OVERRANGE = 1 shl 3
    }
}

/**
 * App-private store for imported DCP camera profiles (WP 6.5):
 *   `files/profiles/dcp/<sha256>.dcp` + `files/profiles/dcp/index.json`
 *
 * Imports are validated through [probe] (native `parseDcp` in production,
 * injectable in JVM unit tests) before anything is written to disk. Files are
 * content-addressed by full lowercase SHA-256 hex so re-importing the same
 * profile deduplicates cleanly. Writes are atomic (tmp + rename).
 */
class CameraProfileStore(
    private val dir: File,
    private val probe: (ByteArray) -> Result<DcpProbeInfo> = ::nativeProbe,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val indexFile: File get() = File(dir, INDEX_NAME)

    fun all(): List<CameraProfileInfo> = synchronized(lock) { load() }

    fun get(id: String): CameraProfileInfo? = synchronized(lock) { load().find { it.id == id } }

    fun fileFor(id: String): File? {
        if (!isSafeId(id)) return null
        return File(dir, "$id.dcp").takeIf { it.isFile }
    }

    fun pathFor(id: String?): String? = id?.let { fileFor(it)?.path }

    /**
     * Imports a `.dcp` from SAF [uri] via [resolver], validates via [probe],
     * writes `<sha256>.dcp` and updates `index.json`.
     */
    fun import(uri: String, resolver: UriResolver, fallbackName: String): Result<CameraProfileInfo> {
        val bytes = try {
            resolver.open(uri).use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_DCP_BYTES) {
                        return Result.failure(IllegalArgumentException("DCP profile exceeds 64 MiB limit"))
                    }
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } catch (t: Throwable) {
            return Result.failure(t)
        }
        return importBytes(bytes, fallbackName)
    }

    /**
     * Validates [bytes] via [probe], writes `<sha256>.dcp`, and records the
     * metadata entry in `index.json`. Returns the existing entry when already
     * imported (SHA-256 dedupe).
     */
    fun importBytes(bytes: ByteArray, fallbackName: String): Result<CameraProfileInfo> {
        if (bytes.isEmpty()) {
            return Result.failure(IllegalArgumentException("empty DCP file"))
        }
        if (bytes.size > MAX_DCP_BYTES) {
            return Result.failure(IllegalArgumentException("DCP profile exceeds 64 MiB limit"))
        }
        val probed = probe(bytes).getOrElse { return Result.failure(it) }
        val id = sha256Hex(bytes)
        synchronized(lock) {
            val current = load().toMutableList()
            val target = File(dir, "$id.dcp")
            val existing = current.find { it.id == id }
            if (existing != null && target.isFile) {
                return Result.success(existing)
            }
            dir.mkdirs()
            if (!target.isFile) {
                writeBytesAtomic(target, bytes)
            }
            val displayName = probed.name.trim().ifEmpty {
                fallbackName.trim().substringBeforeLast('.').ifEmpty { id.take(12) }
            }
            val entry = CameraProfileInfo(
                id = id,
                name = displayName,
                uniqueCameraModel = probed.uniqueCameraModel.trim(),
                illuminants = probed.illuminants.coerceIn(1, 3),
                hasLook = probed.hasLook,
                hasTone = probed.hasTone,
                unsupported = probed.unsupported,
                importedAt = clock(),
                embedPolicy = probed.embedPolicy,
                baselineExposureOffset = probed.baselineExposureOffset,
            )
            current.removeAll { it.id == id }
            current.add(entry)
            save(current)
            return Result.success(entry)
        }
    }

    /** Deletes the profile [id] from `index.json` and removes `<id>.dcp` from disk. */
    fun delete(id: String): Boolean = synchronized(lock) {
        val current = load()
        val remaining = current.filterNot { it.id == id }
        val removedFromIndex = remaining.size != current.size
        if (removedFromIndex) {
            save(remaining)
        }
        val deletedFile = if (isSafeId(id)) File(dir, "$id.dcp").delete() else false
        removedFromIndex || deletedFile
    }

    private fun load(): List<CameraProfileInfo> {
        if (!indexFile.isFile) return emptyList()
        return try {
            parseIndex(indexFile.readText(StandardCharsets.UTF_8))
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun save(entries: List<CameraProfileInfo>) {
        dir.mkdirs()
        writeBytesAtomic(indexFile, renderIndex(entries).toByteArray(StandardCharsets.UTF_8))
    }

    private fun writeBytesAtomic(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw IOException("cannot place $target")
        }
    }

    companion object {
        const val INDEX_NAME = "index.json"
        const val MAX_DCP_BYTES = 64 * 1024 * 1024

        private fun isSafeId(id: String): Boolean =
            id.isNotEmpty() && id.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }

        fun nativeProbe(bytes: ByteArray): Result<DcpProbeInfo> {
            val fields = NativeSource.jniDcpProbeBytes(bytes)
                ?: return Result.failure(
                    IllegalArgumentException(NativeSource.jniDcpLastError() ?: "invalid DCP profile"),
                )
            if (fields.size < 8) {
                return Result.failure(IllegalArgumentException("malformed DCP probe response"))
            }
            return Result.success(
                DcpProbeInfo(
                    name = fields[0],
                    uniqueCameraModel = fields[1],
                    illuminants = fields[2].toIntOrNull() ?: 1,
                    hasLook = fields[3] == "1",
                    hasTone = fields[4] == "1",
                    embedPolicy = fields[5].toIntOrNull() ?: 0,
                    unsupported = fields[6].toLongOrNull()?.toInt() ?: 0,
                    baselineExposureOffset = fields[7].toFloatOrNull() ?: 0f,
                ),
            )
        }

        internal fun renderIndex(entries: List<CameraProfileInfo>): String {
            val arr = JsonValue.Arr(
                entries.map { e ->
                    val fields = LinkedHashMap<String, JsonValue>()
                    fields["id"] = JsonValue.Str(e.id)
                    fields["name"] = JsonValue.Str(e.name)
                    fields["uniqueCameraModel"] = JsonValue.Str(e.uniqueCameraModel)
                    fields["illuminants"] = JsonValue.Num.of(e.illuminants)
                    fields["hasLook"] = JsonValue.Bool(e.hasLook)
                    fields["hasTone"] = JsonValue.Bool(e.hasTone)
                    fields["unsupported"] = JsonValue.Num.of(e.unsupported)
                    fields["importedAt"] = JsonValue.Num.of(e.importedAt)
                    if (e.embedPolicy != 0) fields["embedPolicy"] = JsonValue.Num.of(e.embedPolicy)
                    if (e.baselineExposureOffset != 0f && e.baselineExposureOffset.isFinite()) {
                        fields["baselineExposureOffset"] = JsonValue.Num.of(e.baselineExposureOffset.toDouble())
                    }
                    JsonValue.Obj(fields)
                },
            )
            return JsonValues.render(arr)
        }

        internal fun parseIndex(text: String): List<CameraProfileInfo> {
            val arr = JsonValues.parse(text) as? JsonValue.Arr ?: return emptyList()
            return arr.items.mapNotNull { item ->
                val o = item as? JsonValue.Obj ?: return@mapNotNull null
                val id = (o["id"] as? JsonValue.Str)?.value?.takeIf { isSafeId(it) } ?: return@mapNotNull null
                CameraProfileInfo(
                    id = id,
                    name = (o["name"] as? JsonValue.Str)?.value ?: id.take(12),
                    uniqueCameraModel = (o["uniqueCameraModel"] as? JsonValue.Str)?.value ?: "",
                    illuminants = (o["illuminants"] as? JsonValue.Num)?.asLong()?.toInt()?.coerceIn(1, 3) ?: 1,
                    hasLook = (o["hasLook"] as? JsonValue.Bool)?.value ?: false,
                    hasTone = (o["hasTone"] as? JsonValue.Bool)?.value ?: false,
                    unsupported = (o["unsupported"] as? JsonValue.Num)?.asLong()?.toInt() ?: 0,
                    importedAt = (o["importedAt"] as? JsonValue.Num)?.asLong() ?: 0L,
                    embedPolicy = (o["embedPolicy"] as? JsonValue.Num)?.asLong()?.toInt() ?: 0,
                    baselineExposureOffset = (o["baselineExposureOffset"] as? JsonValue.Num)?.asDouble()?.toFloat() ?: 0f,
                )
            }
        }
    }
}
