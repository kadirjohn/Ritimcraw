package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.project2.JsonValue.Arr
import com.ritim.ritimcraw.data.project2.JsonValue.Num
import com.ritim.ritimcraw.data.project2.JsonValue.Obj
import com.ritim.ritimcraw.data.project2.JsonValue.Str
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * `.ritimproj` project archive (WP 7.1, docs/PROJECT_ARCHIVE.md): a zip of
 * `manifest.json`, `project.json` (the project file, device locations
 * dropped), an optional `poster.(jpg|png)` and small custom LUTs under
 * `luts/<id>.cube`. Media files and film packs are NEVER inside: only their
 * identity (fingerprint / packId + version + hash + licence names).
 *
 * This file is the pure part: limits, the manifest codec, the zip writer and
 * the validating reader. No Android, no repository.
 */
internal object ArchiveFormat {
    const val FORMAT = "ritimproj"
    const val VERSION = 1
    const val EXTENSION = "ritimproj"
    const val MIME = "application/zip"

    const val MANIFEST = "manifest.json"
    const val PROJECT = "project.json"
    const val LUT_DIR = "luts/"
    val POSTERS = setOf("poster.jpg", "poster.png")

    /** A custom LUT travels inside the archive only up to this size; larger ones are referenced. */
    const val LUT_INCLUDE_MAX = 2L * 1024 * 1024

    private val LUT_ENTRY = Regex("luts/([0-9a-f]{16})\\.cube")

    fun lutEntry(id: String) = "$LUT_DIR$id.cube"
    fun lutIdOf(entry: String): String? = LUT_ENTRY.matchEntire(entry)?.groupValues?.get(1)

    fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
}

/** Import-side caps; counted on the bytes actually inflated, never on header sizes. */
internal data class ArchiveLimits(
    val maxEntries: Int = 512,
    val maxTotalBytes: Long = 64L * 1024 * 1024,
    val maxManifestBytes: Long = 1L * 1024 * 1024,
    val maxProjectBytes: Long = 32L * 1024 * 1024,
    val maxPosterBytes: Long = 4L * 1024 * 1024,
    val maxLutBytes: Long = ArchiveFormat.LUT_INCLUDE_MAX,
)

/** A source the archived project uses: identity only, never the file. */
internal data class ArchiveSource(
    val id: SourceId,
    val displayName: String,
    /** Library kind name (`MCRAW`, `ENCODED`, ...); blank = unknown. */
    val kind: String,
    /** Library identity (SHA-256 of the first 1 MiB + size, 64 hex); blank = unknown. */
    val fingerprint: String,
    /** The project manifest's fingerprint without its device location; null = none. */
    val media: MediaFingerprint?,
)

/** A custom LUT the project's grades reference. [included] = the bytes are in `luts/`. */
internal data class ArchiveLut(
    val id: String,
    val name: String,
    /** SHA-256 of the whole `.cube`; blank when the LUT was not in the library at export. */
    val sha256: String,
    val sizeBytes: Long,
    val included: Boolean,
)

/** A film pack reference (D13: the pack itself never travels). */
internal data class ArchiveFilmPack(
    val packId: String,
    val version: String,
    val sha256: String,
    val licenses: List<String>,
)

internal data class ArchiveManifest(
    val formatVersion: Int,
    val appVersion: String,
    val createdAt: Long,
    val projectId: String,
    val projectName: String,
    val schemaVersion: Int,
    val sources: List<ArchiveSource>,
    val luts: List<ArchiveLut>,
    val filmPacks: List<ArchiveFilmPack>,
    val poster: String?,
    val extras: Map<String, JsonValue> = emptyMap(),
) {
    fun toJson(): Obj {
        val f = LinkedHashMap<String, JsonValue>()
        f["format"] = Str(ArchiveFormat.FORMAT)
        f["formatVersion"] = Num.of(formatVersion)
        f["app"] = Str("Ritimcraw")
        f["appVersion"] = Str(appVersion)
        f["createdAt"] = Num.of(createdAt)
        f["project"] = Obj(linkedMapOf("id" to Str(projectId), "name" to Str(projectName), "schemaVersion" to Num.of(schemaVersion)))
        f["sources"] = Arr(sources.map { s ->
            val o = LinkedHashMap<String, JsonValue>()
            o["id"] = Str(s.id)
            o["name"] = Str(s.displayName)
            if (s.kind.isNotEmpty()) o["kind"] = Str(s.kind)
            if (s.fingerprint.isNotEmpty()) o["fingerprint"] = Str(s.fingerprint)
            s.media?.let { o["media"] = it.toJson(includeLocation = false) }
            Obj(o)
        })
        f["luts"] = Arr(luts.map { l ->
            val o = LinkedHashMap<String, JsonValue>()
            o["id"] = Str(l.id)
            o["name"] = Str(l.name)
            if (l.sha256.isNotEmpty()) o["sha256"] = Str(l.sha256)
            if (l.sizeBytes >= 0) o["size"] = Num.of(l.sizeBytes)
            if (l.included) o["file"] = Str(ArchiveFormat.lutEntry(l.id))
            Obj(o)
        })
        f["filmPacks"] = Arr(filmPacks.map { p ->
            Obj(linkedMapOf(
                "packId" to Str(p.packId), "version" to Str(p.version), "sha256" to Str(p.sha256),
                "licenses" to Arr(p.licenses.map { Str(it) }),
            ))
        })
        poster?.let { f["poster"] = Str(it) }
        for ((k, v) in extras) if (k !in f) f[k] = v
        return Obj(f)
    }

    companion object {
        private val KNOWN = setOf(
            "format", "formatVersion", "app", "appVersion", "createdAt", "project", "sources", "luts", "filmPacks", "poster",
        )

        /** @throws ArchiveRejected */
        fun fromJson(v: JsonValue): ArchiveManifest {
            val o = v as? Obj ?: reject(ArchiveProblem.BAD_MANIFEST, "root is not an object")
            if ((o["format"] as? Str)?.value != ArchiveFormat.FORMAT) reject(ArchiveProblem.BAD_MANIFEST, "not a Ritimcraw project archive")
            val version = (o["formatVersion"] as? Num)?.asLong() ?: reject(ArchiveProblem.BAD_MANIFEST, "missing formatVersion")
            if (version < 1) reject(ArchiveProblem.BAD_MANIFEST, "bad formatVersion $version")
            if (version > ArchiveFormat.VERSION) reject(ArchiveProblem.FUTURE_FORMAT, "archive format $version is newer than ${ArchiveFormat.VERSION}")
            val p = o["project"] as? Obj ?: reject(ArchiveProblem.BAD_MANIFEST, "missing project")
            fun Obj.s(k: String) = (this[k] as? Str)?.value.orEmpty()
            val sources = (o["sources"] as? Arr)?.items.orEmpty().mapNotNull { it as? Obj }.mapNotNull { s ->
                val id = s.s("id").ifEmpty { return@mapNotNull null }
                ArchiveSource(id, s.s("name"), s.s("kind"), s.s("fingerprint"), MediaFingerprint.fromJson(s["media"]))
            }
            val luts = (o["luts"] as? Arr)?.items.orEmpty().mapNotNull { it as? Obj }.mapNotNull { l ->
                val id = l.s("id").ifEmpty { return@mapNotNull null }
                ArchiveLut(id, l.s("name"), l.s("sha256"), (l["size"] as? Num)?.asLong() ?: -1L, l["file"] is Str)
            }
            val packs = (o["filmPacks"] as? Arr)?.items.orEmpty().mapNotNull { it as? Obj }.mapNotNull { f ->
                val id = f.s("packId").ifEmpty { return@mapNotNull null }
                ArchiveFilmPack(id, f.s("version"), f.s("sha256"), (f["licenses"] as? Arr)?.items.orEmpty().mapNotNull { (it as? Str)?.value })
            }
            return ArchiveManifest(
                formatVersion = version.toInt(),
                appVersion = o.s("appVersion"),
                createdAt = (o["createdAt"] as? Num)?.asLong() ?: 0L,
                projectId = p.s("id"),
                projectName = p.s("name"),
                schemaVersion = (p["schemaVersion"] as? Num)?.asLong()?.toInt() ?: 0,
                sources = sources, luts = luts, filmPacks = packs,
                poster = (o["poster"] as? Str)?.value,
                extras = o.fields.filterKeys { it !in KNOWN },
            )
        }
    }
}

internal enum class ArchiveProblem {
    NOT_AN_ARCHIVE, UNSAFE_PATH, DUPLICATE_ENTRY, TOO_MANY_ENTRIES, TOO_LARGE,
    MISSING_MANIFEST, BAD_MANIFEST, FUTURE_FORMAT, MISSING_PROJECT, BAD_PROJECT, FUTURE_SCHEMA,
}

/** The archive was refused; nothing was written anywhere. */
internal class ArchiveRejected(val problem: ArchiveProblem, detail: String) : Exception("$problem: $detail")

private fun reject(problem: ArchiveProblem, detail: String): Nothing = throw ArchiveRejected(problem, detail)

/** The validated, in-memory content of one archive. */
internal class ArchiveContents(
    val manifest: ArchiveManifest,
    val projectText: String,
    val poster: Pair<String, ByteArray>?,
    /** LUT id → `.cube` bytes (only entries whose name is a valid `luts/<id>.cube`). */
    val lutFiles: Map<String, ByteArray>,
)

internal object ArchiveZip {

    /** Writes the archive. Entries are deflated; names are the fixed ones above. */
    fun write(
        out: OutputStream,
        manifest: ArchiveManifest,
        projectText: String,
        poster: Pair<String, ByteArray>?,
        lutFiles: Map<String, ByteArray>,
    ) {
        ZipOutputStream(out).use { zip ->
            fun put(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            put(ArchiveFormat.MANIFEST, JsonValues.render(manifest.toJson()).toByteArray(StandardCharsets.UTF_8))
            put(ArchiveFormat.PROJECT, projectText.toByteArray(StandardCharsets.UTF_8))
            poster?.let { (name, bytes) -> put(name, bytes) }
            for ((id, bytes) in lutFiles) put(ArchiveFormat.lutEntry(id), bytes)
        }
    }

    /**
     * Reads and validates an archive from [input] (fully in memory; the caps
     * keep that bounded). Unknown entries are drained (and counted) but
     * ignored. Nothing is written to disk.
     *
     * @throws ArchiveRejected
     */
    fun read(input: InputStream, limits: ArchiveLimits = ArchiveLimits(), supportedSchema: Int = ProjectSchema.CURRENT): ArchiveContents {
        val seen = HashSet<String>()
        var count = 0
        var total = 0L
        var manifestBytes: ByteArray? = null
        var projectBytes: ByteArray? = null
        var poster: Pair<String, ByteArray>? = null
        val luts = LinkedHashMap<String, ByteArray>()
        try {
            ZipInputStream(input).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    if (++count > limits.maxEntries) reject(ArchiveProblem.TOO_MANY_ENTRIES, "more than ${limits.maxEntries} entries")
                    val name = e.name
                    checkSafe(name)
                    if (!seen.add(name)) reject(ArchiveProblem.DUPLICATE_ENTRY, name)
                    val cap = when {
                        name == ArchiveFormat.MANIFEST -> limits.maxManifestBytes
                        name == ArchiveFormat.PROJECT -> limits.maxProjectBytes
                        name in ArchiveFormat.POSTERS -> limits.maxPosterBytes
                        ArchiveFormat.lutIdOf(name) != null -> limits.maxLutBytes
                        else -> -1L // unknown: drained, counted, dropped
                    }
                    val bytes = readCapped(zip, if (cap < 0) Long.MAX_VALUE else cap, limits.maxTotalBytes - total, name)
                    total += bytes.second
                    val data = bytes.first ?: continue
                    when {
                        cap < 0 || e.isDirectory -> Unit
                        name == ArchiveFormat.MANIFEST -> manifestBytes = data
                        name == ArchiveFormat.PROJECT -> projectBytes = data
                        name in ArchiveFormat.POSTERS -> if (poster == null) poster = name to data
                        else -> luts[ArchiveFormat.lutIdOf(name)!!] = data
                    }
                    // Unknown entries are not kept; readCapped returned their bytes only to count them.
                }
            }
        } catch (e: ArchiveRejected) {
            throw e
        } catch (e: ZipException) {
            reject(ArchiveProblem.NOT_AN_ARCHIVE, e.message ?: "zip error")
        } catch (e: IOException) {
            reject(ArchiveProblem.NOT_AN_ARCHIVE, e.message ?: "read error")
        } catch (e: IllegalArgumentException) {
            reject(ArchiveProblem.NOT_AN_ARCHIVE, e.message ?: "bad zip entry") // e.g. malformed entry name encoding
        }
        if (count == 0) reject(ArchiveProblem.NOT_AN_ARCHIVE, "empty or not a zip")
        val mText = utf8(manifestBytes ?: reject(ArchiveProblem.MISSING_MANIFEST, "no manifest.json"), ArchiveProblem.BAD_MANIFEST)
        val manifest = try {
            ArchiveManifest.fromJson(JsonValues.parse(mText))
        } catch (e: JsonSyntaxException) {
            reject(ArchiveProblem.BAD_MANIFEST, e.message ?: "invalid JSON")
        }
        val pText = utf8(projectBytes ?: reject(ArchiveProblem.MISSING_PROJECT, "no project.json"), ArchiveProblem.BAD_PROJECT)
        // project.json must be a file ProjectRepository can read (same codec, same id rule).
        val id = ProjectId.parse(manifest.projectId) ?: reject(ArchiveProblem.BAD_PROJECT, "bad project id")
        val doc = decodeProject(pText, id, supportedSchema)
        if (doc.meta.schemaVersion > supportedSchema) {
            reject(ArchiveProblem.FUTURE_SCHEMA, "project schema ${doc.meta.schemaVersion} is newer than $supportedSchema")
        }
        return ArchiveContents(manifest, pText, poster, luts)
    }

    fun decodeProject(text: String, id: ProjectId, supportedSchema: Int): ProjectDocument = try {
        ProjectDocumentCodec.decode(text, id, supportedSchema)
    } catch (e: DecodeException) {
        reject(ArchiveProblem.BAD_PROJECT, e.message ?: "unreadable project.json")
    }

    /** Zip-slip guard: a relative, forward-slash path with no `..`, no drive, no control characters. */
    private fun checkSafe(name: String) {
        val bad = name.isEmpty() || name.length > 255 ||
            name.startsWith("/") || name.contains('\\') || name.contains(':') ||
            name.any { it.code < 0x20 } ||
            name.split('/').any { it == ".." || it == "." }
        if (bad) reject(ArchiveProblem.UNSAFE_PATH, name.take(80))
    }

    /** (bytes or null when over a cap, bytes counted). Rejects over [cap] / [budget]. */
    private fun readCapped(input: InputStream, cap: Long, budget: Long, name: String): Pair<ByteArray?, Long> {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var n = 0L
        while (true) {
            val r = input.read(buf)
            if (r < 0) break
            n += r
            if (n > budget) reject(ArchiveProblem.TOO_LARGE, "archive inflates to more than the limit")
            if (n > cap) reject(ArchiveProblem.TOO_LARGE, "$name is larger than $cap bytes")
            if (cap != Long.MAX_VALUE) out.write(buf, 0, r)
        }
        return (if (cap != Long.MAX_VALUE) out.toByteArray() else null) to n
    }

    private fun utf8(b: ByteArray, problem: ArchiveProblem): String = try {
        StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(b)).toString()
    } catch (e: java.nio.charset.CharacterCodingException) {
        reject(problem, "invalid UTF-8")
    }
}
