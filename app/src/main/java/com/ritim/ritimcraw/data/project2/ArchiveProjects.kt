package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.project2.JsonValue.Arr
import com.ritim.ritimcraw.data.project2.JsonValue.Obj
import com.ritim.ritimcraw.data.project2.JsonValue.Str
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** A custom LUT as the library holds it. [file] null = the copy is gone. */
internal data class LibraryLut(val name: String, val file: File?)

/**
 * The app libraries an archive talks to (sources, LUTs, film packs). The
 * production implementation wraps SourceRepository / LutStore /
 * FilmPackStore (`ArchiveLibraries.kt`); tests use a fake.
 */
internal interface ArchiveLibrary {
    /** The library's record for [id] (identity only; [ArchiveSource.media] null), or null. */
    fun source(id: SourceId): ArchiveSource?
    fun sourceIdByFingerprint(fingerprint: String): SourceId?
    /** Records a source this device lacks as a GONE placeholder (relink target). */
    fun addMissingSource(source: ArchiveSource)
    fun lut(id: String): LibraryLut?
    /** Adopts verified `.cube` bytes under [id]; false = it already existed. */
    fun adoptLut(id: String, name: String, bytes: ByteArray): Boolean
    /** The installed pack's identity, or null when it is not installed. */
    fun filmPack(packId: String): ArchiveFilmPack?
}

/** What the project file references, found by walking every section (the repository never interprets them). */
internal data class ArchiveRefs(val sources: Set<SourceId>, val luts: Set<String>, val filmPacks: Set<String>) {
    companion object {
        fun of(doc: ProjectDocument): ArchiveRefs {
            val sources = LinkedHashSet<SourceId>()
            val luts = LinkedHashSet<String>()
            val packs = LinkedHashSet<String>()
            fun walk(v: JsonValue) {
                when (v) {
                    is Obj -> for ((k, x) in v.fields) {
                        if (x is Str && x.value.isNotEmpty()) when (k) {
                            "sourceId" -> if (x.value != SYNTHETIC_TIMELINE) sources += x.value
                            "lutId" -> luts += x.value
                            "packId" -> packs += x.value
                        }
                        walk(x)
                    }
                    is Arr -> v.items.forEach(::walk)
                    else -> Unit
                }
            }
            for ((name, section) in doc.sections) if (name != MediaManifest.SECTION) walk(section)
            // Sources the project still uses per its manifest (rows not marked unused).
            val manifest = MediaManifest.fromSection(doc.sections[MediaManifest.SECTION])
            for ((id, e) in manifest.entries) if (e.inUse) sources += id
            return ArchiveRefs(sources, luts, packs)
        }

        /** The export queue's whole-timeline row id; not a source. */
        private const val SYNTHETIC_TIMELINE = "timeline"
    }
}

/** What an export wrote. */
internal data class ArchiveExportSummary(val sources: Int, val lutsIncluded: Int, val lutsReferenced: Int, val filmPacks: Int)

/** What an import did (shown to the user in one line + kept for the log). */
internal data class ArchiveImportReport(
    val projectId: ProjectId,
    val name: String,
    val linkedSources: Int,
    /** Sources this device does not have: the project opens with missing media (relink). */
    val missingSources: Int,
    val lutsAdded: Int,
    val lutsMatched: Int,
    /** LUT ids neither in the archive nor in the library (or whose bytes failed verification). */
    val lutsMissing: List<String>,
    /** Film packs not installed here (or installed at another version / hash). */
    val filmPacksMissing: List<ArchiveFilmPack>,
)

/** The pure import decision: who links where, what gets adopted. */
internal data class ArchiveImportPlan(
    /** Archive source id → library source id, only where they differ (rewritten in the project file). */
    val remap: Map<SourceId, SourceId>,
    val linked: Set<SourceId>,
    val missing: List<ArchiveSource>,
    /** (id, name, bytes) LUTs to adopt into the library. */
    val adoptLuts: List<Triple<String, String, ByteArray>>,
    val matchedLuts: Set<String>,
    val missingLuts: List<String>,
    val missingFilmPacks: List<ArchiveFilmPack>,
) {
    companion object {
        fun of(contents: ArchiveContents, library: ArchiveLibrary): ArchiveImportPlan {
            val m = contents.manifest
            val remap = LinkedHashMap<SourceId, SourceId>()
            val linked = LinkedHashSet<SourceId>()
            val missing = ArrayList<ArchiveSource>()
            for (s in m.sources) {
                val here = when {
                    library.source(s.id) != null -> s.id
                    s.fingerprint.isNotEmpty() -> library.sourceIdByFingerprint(s.fingerprint)
                    else -> null
                }
                if (here == null) {
                    missing += s
                } else {
                    linked += s.id
                    if (here != s.id) remap[s.id] = here
                }
            }
            val adopt = ArrayList<Triple<String, String, ByteArray>>()
            val matched = LinkedHashSet<String>()
            val lutMissing = ArrayList<String>()
            for (l in m.luts) {
                if (library.lut(l.id) != null) {
                    matched += l.id // content-derived id: same id = same cube, no copy
                    continue
                }
                val bytes = contents.lutFiles[l.id]
                if (bytes != null && LutIdentity.idOf(bytes) == l.id &&
                    (l.sha256.isEmpty() || ArchiveFormat.sha256(bytes) == l.sha256)
                ) {
                    adopt += Triple(l.id, l.name, bytes)
                } else {
                    lutMissing += l.id
                }
            }
            val packs = m.filmPacks.filter { p ->
                val here = library.filmPack(p.packId)
                here == null || here.version != p.version || (p.sha256.isNotEmpty() && here.sha256 != p.sha256)
            }
            return ArchiveImportPlan(remap, linked, missing, adopt, matched, lutMissing, packs)
        }
    }
}

/** LutStore's id rule: SHA-256 of the first 1 MiB + the decimal size, first 16 hex. */
internal object LutIdentity {
    fun idOf(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(bytes, 0, minOf(bytes.size, 1024 * 1024))
        md.update(bytes.size.toString().toByteArray(Charsets.UTF_8))
        return ArchiveFormat.hex(md.digest()).take(16)
    }
}

internal object ProjectArchive {

    /** A location that never exists: placeholder sources check as NOT_FOUND until relinked. */
    fun missingUri(id: SourceId) = "file:///ritimcraw-archive-missing/$id"

    /**
     * Writes [doc] as an archive to [out]. The project file goes in as-is
     * except that device-local locations are dropped from its media
     * manifest (`MediaFingerprint.toJson(includeLocation = false)`).
     */
    fun export(
        doc: ProjectDocument,
        library: ArchiveLibrary,
        appVersion: String,
        now: Long,
        poster: Pair<String, ByteArray>?,
        out: OutputStream,
    ): ArchiveExportSummary {
        val refs = ArchiveRefs.of(doc)
        val manifestSection = MediaManifest.fromSection(doc.sections[MediaManifest.SECTION])
        val sources = refs.sources.map { id ->
            val lib = library.source(id)
            val media = manifestSection.fingerprint(id)?.copy(uri = "")
            ArchiveSource(
                id = id,
                displayName = lib?.displayName?.ifEmpty { null } ?: media?.displayName?.ifEmpty { null } ?: id,
                kind = lib?.kind.orEmpty(),
                fingerprint = lib?.fingerprint.orEmpty(),
                media = media,
            )
        }
        val lutFiles = LinkedHashMap<String, ByteArray>()
        val luts = refs.luts.map { id ->
            val lib = library.lut(id)
            val f = lib?.file
            if (f == null) {
                ArchiveLut(id, lib?.name ?: id, "", -1L, included = false)
            } else {
                val size = f.length()
                val small = size <= ArchiveFormat.LUT_INCLUDE_MAX
                val sha = if (small) {
                    val bytes = f.readBytes()
                    lutFiles[id] = bytes
                    ArchiveFormat.sha256(bytes)
                } else {
                    sha256Of(f)
                }
                ArchiveLut(id, lib.name, sha, size, included = small)
            }
        }
        val packs = refs.filmPacks.map { id -> library.filmPack(id) ?: ArchiveFilmPack(id, "", "", emptyList()) }
        val portable = if (doc.sections.containsKey(MediaManifest.SECTION)) {
            doc.copy(sections = LinkedHashMap(doc.sections).also {
                it[MediaManifest.SECTION] = manifestSection.toSection(includeLocation = false)
            })
        } else doc
        val manifest = ArchiveManifest(
            formatVersion = ArchiveFormat.VERSION,
            appVersion = appVersion,
            createdAt = now,
            projectId = doc.meta.id.value,
            projectName = doc.meta.name,
            schemaVersion = doc.meta.schemaVersion,
            sources = sources,
            luts = luts,
            filmPacks = packs,
            poster = poster?.first,
        )
        ArchiveZip.write(out, manifest, ProjectDocumentCodec.encode(portable), poster, lutFiles)
        return ArchiveExportSummary(sources.size, lutFiles.size, luts.size - lutFiles.size, packs.size)
    }

    /**
     * Reads + validates [input] (nothing is written when it is refused),
     * then creates a NEW project through [create] (fresh id; [nameFor] numbers
     * a taken name), adopts the archive's LUTs and records the sources this
     * device lacks as relink placeholders.
     *
     * @throws ArchiveRejected
     */
    suspend fun import(
        input: InputStream,
        library: ArchiveLibrary,
        nameFor: suspend (String) -> String,
        create: suspend (name: String, doc: ProjectDocument, files: Map<String, ByteArray>, thumbnail: String?) -> ProjectMeta,
        limits: ArchiveLimits = ArchiveLimits(),
        supportedSchema: Int = ProjectSchema.CURRENT,
    ): ArchiveImportReport {
        val contents = ArchiveZip.read(input, limits, supportedSchema)
        val m = contents.manifest
        val doc = ArchiveZip.decodeProject(contents.projectText, ProjectId.of(m.projectId), supportedSchema)
        val plan = ArchiveImportPlan.of(contents, library)
        val rewritten = if (plan.remap.isEmpty()) doc else doc.copy(sections = remapSections(doc.sections, plan.remap))
        val files = contents.poster?.let { mapOf(it.first to it.second) }.orEmpty()
        val baseName = doc.meta.name.ifBlank { m.projectName }.ifBlank { ProjectDocumentCodec.DEFAULT_NAME }
        val meta = create(nameFor(baseName), rewritten, files, contents.poster?.first)
        var added = 0
        for ((id, name, bytes) in plan.adoptLuts) if (library.adoptLut(id, name, bytes)) added++
        for (s in plan.missing) if (s.fingerprint.isNotEmpty()) library.addMissingSource(s)
        return ArchiveImportReport(
            projectId = meta.id,
            name = meta.name,
            linkedSources = plan.linked.size,
            missingSources = plan.missing.size,
            lutsAdded = added,
            lutsMatched = plan.matchedLuts.size,
            lutsMissing = plan.missingLuts,
            filmPacksMissing = plan.missingFilmPacks,
        )
    }

    /** Rewrites every `"sourceId"` value and the media manifest's row keys through [remap]. */
    fun remapSections(sections: Map<String, JsonValue>, remap: Map<SourceId, SourceId>): Map<String, JsonValue> {
        fun walk(v: JsonValue): JsonValue = when (v) {
            is Obj -> Obj(LinkedHashMap<String, JsonValue>().also { out ->
                for ((k, x) in v.fields) {
                    out[k] = if (k == "sourceId" && x is Str && x.value in remap) Str(remap.getValue(x.value)) else walk(x)
                }
            })
            is Arr -> Arr(v.items.map(::walk))
            else -> v
        }
        val out = LinkedHashMap<String, JsonValue>()
        for ((name, section) in sections) {
            out[name] = if (name == MediaManifest.SECTION) {
                val mm = MediaManifest.fromSection(section)
                mm.copy(entries = LinkedHashMap<SourceId, MediaEntry>().also { e ->
                    for ((id, row) in mm.entries) e[remap[id] ?: id] = row
                }).toSection()
            } else walk(section)
        }
        return out
    }

    private fun sha256Of(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return ArchiveFormat.hex(md.digest())
    }
}
