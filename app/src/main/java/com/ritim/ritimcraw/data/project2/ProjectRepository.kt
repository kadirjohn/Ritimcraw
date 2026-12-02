package com.ritim.ritimcraw.data.project2

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Multi-project persistence core (WP 1.1). See `docs/PROJECT_REPOSITORY.md`.
 *
 * Layout under [root] (`files/projects/`): `<id>/project.json` (+ `.bak`,
 * `.corrupt`) per project and a derived `index.json`. The repository never
 * interprets sections; it owns identity, revisions, durability and listing.
 *
 * Guarantees: every write is tmp+fsync+rename with the previous good file
 * kept as `.bak`; one writer per project at a time; a stale revision is an
 * error, never an overwrite; an unreadable file is never replaced by an empty
 * one. All disk access runs on [io]; the API is suspend and cancellation-safe
 * (a write that has begun is not interrupted halfway: the file layer is
 * atomic).
 */
internal class ProjectRepository(
    root: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ids: ProjectIdGenerator = ProjectIdGenerator.Random,
    private val writer: TextFileWriter = TextFileWriter.Atomic,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val appVersion: String? = null,
    /** Highest schema this build writes; newer files are read-only. */
    private val supportedSchemaVersion: Int = ProjectSchema.CURRENT,
) {
    private val layout = ProjectLayout(root)
    private val index = ProjectIndex(layout.indexFile, writer)
    private val projectLocks = ConcurrentHashMap<String, Mutex>()
    private val indexLock = Mutex()

    private fun lockFor(id: ProjectId): Mutex = projectLocks.getOrPut(id.value) { Mutex() }

    // ---------------------------------------------------------------- reads

    /** Live (not soft-deleted) projects, newest [ProjectListing.modifiedAt] first. Corrupt ones included. */
    suspend fun list(): List<ProjectListing> = listings().filter { !it.isDeleted() }

    /** Soft-deleted projects (the "recently deleted" view), newest first. */
    suspend fun listDeleted(): List<ProjectListing> = listings().filter { it.isDeleted() }

    /** Rebuilds `index.json` from the project folders; returns the row count. */
    suspend fun rebuildIndex(): Int = withContext(io) {
        indexLock.withLock { rebuildLocked(projectIds()).size }
    }

    /** True when a project folder with project files exists (soft-deleted and corrupt ones included). */
    suspend fun exists(id: ProjectId): Boolean = withContext(io) {
        layout.projectFile(id).isFile || layout.backupFile(id).isFile
    }

    /**
     * @throws ProjectError.NotFound / [ProjectError.Corrupt]. A newer-schema
     * file opens with `readOnly = true`.
     */
    suspend fun open(id: ProjectId): OpenedProject = withContext(io) {
        val ok = loadOrThrow(id)
        OpenedProject(ok.doc, ok.doc.meta.schemaVersion > supportedSchemaVersion, ok.fromBackup)
    }

    // --------------------------------------------------------------- writes

    /** New project at revision 1. Duplicate names are allowed; identity is the id. */
    suspend fun create(
        name: String,
        initialSections: Map<String, JsonValue> = emptyMap(),
        thumbnail: String? = null,
    ): ProjectMeta {
        val clean = ProjectNames.normalize(name)
        val meta = withContext(io) {
            val now = clock()
            val (id, dir) = allocateFolder()
            val m = ProjectMeta(
                id = id, name = clean, createdAt = now, modifiedAt = now, revision = 1,
                thumbnail = thumbnail, appVersion = appVersion, schemaVersion = supportedSchemaVersion,
            )
            writeFirstFile(id, dir, ProjectDocument(m, LinkedHashMap(initialSections)))
            m
        }
        touchIndex(meta.id)
        return meta
    }

    /**
     * [create] under a CALLER-CHOSEN id — for work that must be idempotent
     * (the legacy-timeline migration uses a fixed id so a second run finds
     * its own project instead of making another). Never touches an existing
     * project: a project file (live, soft-deleted or corrupt) under [id] is
     * [ProjectError.AlreadyExists]. A leftover folder with no project file
     * (a crash before the first write finished) is reused.
     *
     * @throws ProjectError.AlreadyExists
     */
    suspend fun createWithId(
        id: ProjectId,
        name: String,
        initialSections: Map<String, JsonValue> = emptyMap(),
        thumbnail: String? = null,
    ): ProjectMeta {
        val clean = ProjectNames.normalize(name)
        val meta = lockFor(id).withLock {
            withContext(io) {
                ensureRoot()
                val dir = layout.dir(id)
                if (layout.projectFile(id).exists() || layout.backupFile(id).exists()) {
                    throw ProjectError.AlreadyExists(id)
                }
                val made = dir.mkdir()
                if (!made && !dir.isDirectory) throw ProjectError.Storage("create", "cannot create $dir")
                val now = clock()
                val m = ProjectMeta(
                    id = id, name = clean, createdAt = now, modifiedAt = now, revision = 1,
                    thumbnail = thumbnail, appVersion = appVersion, schemaVersion = supportedSchemaVersion,
                )
                try {
                    persist(id, ProjectDocument(m, LinkedHashMap(initialSections)), previous = null)
                } catch (e: Throwable) {
                    // Remove only what this call made; a reused folder keeps whatever it held.
                    if (made) dir.deleteRecursively() else File(dir, "project.json.tmp").delete()
                    throw e
                }
                m
            }
        }
        touchIndex(meta.id)
        return meta
    }

    /**
     * Applies [sections] (replace-by-name; other sections, unknown ones
     * included, are KEPT) and drops [removeSections], at revision
     * [expectedRevision] -> +1. [schemaVersion] may raise (never lower) the
     * file's stamp; only the migration work package passes it.
     *
     * @throws ProjectError.RevisionConflict when the file is no longer at [expectedRevision]
     * @throws ProjectError.ReadOnlyFutureSchema for a newer-schema file
     */
    suspend fun save(
        id: ProjectId,
        sections: Map<String, JsonValue>,
        expectedRevision: Long,
        removeSections: Set<String> = emptySet(),
        schemaVersion: Int? = null,
    ): ProjectMeta = mutate(id, expectedRevision) { doc ->
        var stamp = doc.meta.schemaVersion
        if (schemaVersion != null) {
            require(schemaVersion >= stamp) { "schemaVersion cannot go down ($stamp -> $schemaVersion)" }
            require(schemaVersion <= supportedSchemaVersion) { "schemaVersion $schemaVersion is newer than supported" }
            stamp = schemaVersion
        }
        val merged = LinkedHashMap(doc.sections)
        for (k in removeSections) merged.remove(k)
        merged.putAll(sections)
        doc.copy(meta = doc.meta.copy(schemaVersion = stamp), sections = merged)
    }

    /** Renames (revision +1). [expectedRevision] null = do not check. */
    suspend fun rename(id: ProjectId, newName: String, expectedRevision: Long? = null): ProjectMeta {
        val clean = ProjectNames.normalize(newName)
        return mutate(id, expectedRevision) { doc -> doc.copy(meta = doc.meta.copy(name = clean)) }
    }

    /** Soft delete (revision +1; no-op if already deleted). Files stay until [purgeDeleted]. */
    suspend fun softDelete(id: ProjectId, expectedRevision: Long? = null): ProjectMeta =
        mutate(id, expectedRevision) { doc ->
            if (doc.meta.isDeleted) null else doc.copy(meta = doc.meta.copy(deletedAt = clock()))
        }

    /** Undo of [softDelete] (revision +1; no-op if not deleted). */
    suspend fun restore(id: ProjectId, expectedRevision: Long? = null): ProjectMeta =
        mutate(id, expectedRevision) { doc ->
            if (!doc.meta.isDeleted) null else doc.copy(meta = doc.meta.copy(deletedAt = null))
        }

    /**
     * Undo of a [create]/[createWithId] that nothing has touched since:
     * deletes the project folder only while the file is still at revision 1
     * (never saved, renamed or deleted). Returns false (and deletes nothing)
     * for any other state, a missing project included. Used to roll back a
     * migration whose verification failed; it can never remove user edits.
     */
    suspend fun discardUnedited(id: ProjectId): Boolean {
        val done = lockFor(id).withLock {
            withContext(io) {
                val doc = (readProject(id) as? Loaded.Ok)?.doc ?: return@withContext false
                if (doc.meta.revision != 1L || doc.meta.isDeleted) return@withContext false
                if (!layout.dir(id).deleteRecursively()) {
                    throw ProjectError.Storage("discard", "could not delete ${layout.dir(id)}")
                }
                true
            }
        }
        if (done) touchIndex(id)
        return done
    }

    /**
     * Hard-deletes soft-deleted projects whose `deletedAt <= olderThan`
     * (default: all of them). Corrupt and live projects are never touched.
     * Returns the purged ids.
     */
    suspend fun purgeDeleted(olderThan: Long = Long.MAX_VALUE): List<ProjectId> {
        val purged = ArrayList<ProjectId>()
        for (id in withContext(io) { projectIds() }) {
            val done = lockFor(id).withLock {
                withContext(io) {
                    val loaded = readProject(id)
                    val deletedAt = (loaded as? Loaded.Ok)?.doc?.meta?.deletedAt
                    if (deletedAt != null && deletedAt <= olderThan) {
                        if (!layout.dir(id).deleteRecursively()) {
                            throw ProjectError.Storage("purge", "could not delete ${layout.dir(id)}")
                        }
                        true
                    } else false
                }
            }
            if (done) purged += id
        }
        if (purged.isNotEmpty()) for (id in purged) touchIndex(id)
        return purged
    }

    /**
     * "Save as a copy": a NEW project (new id, revision 1, fresh timestamps)
     * with [id]'s sections, optionally overlaid by [sectionOverrides] (the
     * editor's unsaved state). Media files are not copied, only referenced
     * from the sections. The source is not modified.
     */
    suspend fun duplicate(
        id: ProjectId,
        newName: String,
        sectionOverrides: Map<String, JsonValue> = emptyMap(),
    ): ProjectMeta {
        val clean = ProjectNames.normalize(newName)
        val meta = withContext(io) {
            val src = loadOrThrow(id).doc
            if (src.meta.schemaVersion > supportedSchemaVersion) {
                throw ProjectError.ReadOnlyFutureSchema(id, src.meta.schemaVersion, supportedSchemaVersion)
            }
            val now = clock()
            val (newId, dir) = allocateFolder()
            val m = src.meta.copy(
                id = newId, name = clean, createdAt = now, modifiedAt = now, revision = 1,
                thumbnail = null, deletedAt = null, appVersion = appVersion,
            )
            val sections = LinkedHashMap(src.sections).also { it.putAll(sectionOverrides) }
            writeFirstFile(newId, dir, ProjectDocument(m, sections, src.rootExtras))
            m
        }
        touchIndex(meta.id)
        return meta
    }

    /**
     * WP 7.1 archive import: a NEW project (fresh id, revision 1, fresh
     * timestamps) holding [doc]'s sections, unknown meta fields and unknown
     * root fields (D17). [files] (e.g. the archive poster) are written into
     * the new folder first; [thumbnail] names one of them. The caller has
     * checked `doc.meta.schemaVersion <= supported`.
     */
    suspend fun createImported(
        name: String,
        doc: ProjectDocument,
        files: Map<String, ByteArray> = emptyMap(),
        thumbnail: String? = null,
    ): ProjectMeta {
        val clean = ProjectNames.normalize(name)
        require(doc.meta.schemaVersion <= supportedSchemaVersion) { "schema ${doc.meta.schemaVersion} is newer than supported" }
        val meta = withContext(io) {
            val now = clock()
            val (id, dir) = allocateFolder()
            val m = doc.meta.copy(
                id = id, name = clean, createdAt = now, modifiedAt = now, revision = 1,
                thumbnail = thumbnail, deletedAt = null, appVersion = appVersion,
            )
            try {
                for ((fileName, bytes) in files) {
                    require(SIDE_FILE.matches(fileName) && !fileName.startsWith("project.json")) { "bad file name $fileName" }
                    File(dir, fileName).writeBytes(bytes)
                }
            } catch (e: IOException) {
                dir.deleteRecursively()
                throw ProjectError.Storage("import", e)
            }
            writeFirstFile(id, dir, ProjectDocument(m, LinkedHashMap(doc.sections), doc.rootExtras))
            m
        }
        touchIndex(meta.id)
        return meta
    }

    // ------------------------------------------------------------- internals

    private fun ProjectListing.isDeleted(): Boolean = this is ProjectListing.Available && meta.isDeleted

    /** Load -> check -> transform -> persist, under the project's writer lock. */
    private suspend fun mutate(
        id: ProjectId,
        expectedRevision: Long?,
        transform: (ProjectDocument) -> ProjectDocument?,
    ): ProjectMeta {
        val result = lockFor(id).withLock {
            withContext(io) {
                val loaded = loadOrThrow(id)
                val doc = loaded.doc
                if (doc.meta.schemaVersion > supportedSchemaVersion) {
                    throw ProjectError.ReadOnlyFutureSchema(id, doc.meta.schemaVersion, supportedSchemaVersion)
                }
                if (expectedRevision != null && expectedRevision != doc.meta.revision) {
                    throw ProjectError.RevisionConflict(id, expectedRevision, doc.meta.revision)
                }
                val next = transform(doc)
                if (next == null) {
                    doc.meta to false
                } else {
                    val meta = next.meta.copy(
                        revision = doc.meta.revision + 1,
                        modifiedAt = clock(),
                        appVersion = appVersion ?: next.meta.appVersion,
                    )
                    persist(id, next.copy(meta = meta), loaded)
                    meta to true
                }
            }
        }
        if (result.second) touchIndex(id)
        return result.first
    }

    private class Ok(val doc: ProjectDocument, val fromBackup: Boolean, val primaryText: String?)

    private sealed interface Loaded {
        class Ok(val ok: ProjectRepository.Ok) : Loaded {
            val doc get() = ok.doc
        }
        class Bad(val reason: String) : Loaded
        data object Missing : Loaded
    }

    private fun loadOrThrow(id: ProjectId): Ok = when (val l = readProject(id)) {
        is Loaded.Ok -> l.ok
        is Loaded.Bad -> throw ProjectError.Corrupt(id, l.reason, layout.projectFile(id), layout.backupFile(id))
        Loaded.Missing -> throw ProjectError.NotFound(id)
    }

    /** `project.json`, else `project.json.bak`, else Bad; Missing when neither file exists. */
    private fun readProject(id: ProjectId): Loaded {
        val primary = layout.projectFile(id)
        val backup = layout.backupFile(id)
        if (!primary.exists() && !backup.exists()) return Loaded.Missing
        var primaryReason = "project.json missing"
        if (primary.exists()) {
            val r = readDecode(primary, id)
            if (r.first != null) return Loaded.Ok(Ok(r.first!!, false, r.second))
            primaryReason = r.third!!
        }
        var backupReason = "no backup"
        if (backup.exists()) {
            val r = readDecode(backup, id)
            if (r.first != null) return Loaded.Ok(Ok(r.first!!, true, null))
            backupReason = r.third!!
        }
        return Loaded.Bad("project.json: $primaryReason; project.json.bak: $backupReason")
    }

    /** (doc, text, null) or (null, null, reason). */
    private fun readDecode(file: File, id: ProjectId): Triple<ProjectDocument?, String?, String?> {
        val text = try {
            StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(file.readBytes())).toString()
        } catch (e: CharacterCodingException) {
            return Triple(null, null, "invalid UTF-8")
        } catch (e: IOException) {
            return Triple(null, null, "unreadable: ${e.message}")
        } catch (e: SecurityException) {
            return Triple(null, null, "unreadable: ${e.message}")
        }
        if (text.isBlank()) return Triple(null, null, "empty file")
        return try {
            Triple(ProjectDocumentCodec.decode(text, id, supportedSchemaVersion), text, null)
        } catch (e: DecodeException) {
            Triple(null, null, e.message ?: "invalid")
        }
    }

    /**
     * Writes [doc] as the project's `project.json`. Order: verify the new
     * text decodes, copy the previous GOOD primary to `.bak`, then atomically
     * replace the primary. A corrupt primary is parked as `.corrupt` (never
     * promoted to `.bak`, which would destroy the last good generation).
     */
    private fun persist(id: ProjectId, doc: ProjectDocument, previous: Ok?) {
        val text = encodeVerified(id, doc)
        val primary = layout.projectFile(id)
        try {
            if (previous != null) {
                if (previous.primaryText != null) {
                    writer.write(layout.backupFile(id), previous.primaryText)
                } else if (primary.exists()) {
                    try {
                        Files.move(primary.toPath(), layout.corruptFile(id).toPath(), StandardCopyOption.REPLACE_EXISTING)
                    } catch (_: IOException) { /* best effort; the atomic replace below still wins */ }
                }
            }
            writer.write(primary, text)
        } catch (e: IOException) {
            throw ProjectError.Storage("write", e)
        } catch (e: SecurityException) {
            throw ProjectError.Storage("write", e)
        }
    }

    /** Refuses to produce a file this build could not read back or that UTF-8 would alter. */
    private fun encodeVerified(id: ProjectId, doc: ProjectDocument): String {
        val text = ProjectDocumentCodec.encode(doc)
        if (String(text.toByteArray(StandardCharsets.UTF_8), StandardCharsets.UTF_8) != text) {
            throw ProjectError.Storage("encode", "document holds characters that cannot be stored as UTF-8")
        }
        val back = try {
            ProjectDocumentCodec.decode(text, id, maxOf(supportedSchemaVersion, doc.meta.schemaVersion))
        } catch (e: DecodeException) {
            throw ProjectError.Storage("encode", "refusing to write an unreadable document: ${e.message}")
        }
        if (back.meta.revision != doc.meta.revision) {
            throw ProjectError.Storage("encode", "revision did not survive encoding")
        }
        return text
    }

    private fun ensureRoot() {
        val root = layout.root
        if (root.exists() && !root.isDirectory) throw ProjectError.Storage("root", "$root is not a directory")
        if (!root.isDirectory && !root.mkdirs() && !root.isDirectory) {
            throw ProjectError.Storage("root", "cannot create $root")
        }
    }

    /** Creates a fresh, empty `<id>/` folder; retries on id collision. */
    private fun allocateFolder(): Pair<ProjectId, File> {
        ensureRoot()
        repeat(MAX_ID_ATTEMPTS) {
            val id = ids.next()
            val dir = layout.dir(id)
            if (dir.mkdir()) return id to dir
            if (!dir.exists()) throw ProjectError.Storage("create", "cannot create $dir")
        }
        throw ProjectError.Storage("create", "no free project id after $MAX_ID_ATTEMPTS attempts")
    }

    /** First write of a brand-new folder; cleans the folder up if it fails. */
    private fun writeFirstFile(id: ProjectId, dir: File, doc: ProjectDocument) {
        try {
            persist(id, doc, previous = null)
        } catch (e: Throwable) {
            dir.deleteRecursively()
            throw e
        }
    }

    private fun projectIds(): List<ProjectId> {
        val root = layout.root
        if (!root.exists()) return emptyList()
        if (!root.isDirectory) throw ProjectError.Storage("list", "$root is not a directory")
        val names = root.list() ?: throw ProjectError.Storage("list", "cannot read $root")
        return names.mapNotNull { n -> ProjectId.parse(n)?.takeIf { layout.dir(it).isDirectory } }.sortedBy { it.value }
    }

    private fun stampOf(id: ProjectId): String? {
        val p = layout.projectFile(id)
        val b = layout.backupFile(id)
        if (!p.exists() && !b.exists()) return null
        fun part(f: File) = if (f.exists()) "${f.length()}:${f.lastModified()}" else "-"
        return "${part(p)}|${part(b)}"
    }

    private fun scan(id: ProjectId): ProjectIndex.Entry? {
        val stamp = stampOf(id) ?: return null
        val listing = when (val l = readProject(id)) {
            is Loaded.Ok -> ProjectListing.Available(
                l.doc.meta, l.doc.meta.schemaVersion > supportedSchemaVersion, l.ok.fromBackup,
            )
            is Loaded.Bad -> ProjectListing.Corrupt(
                id, l.reason, layout.projectFile(id), layout.backupFile(id),
                maxOf(layout.projectFile(id).lastModified(), layout.backupFile(id).lastModified()),
            )
            Loaded.Missing -> return null
        }
        return ProjectIndex.Entry(stamp, listing)
    }

    private fun rebuildLocked(ids: List<ProjectId>): List<ProjectIndex.Entry> {
        val rows = ids.mapNotNull(::scan)
        if (!layout.root.isDirectory) return rows // nothing exists yet: listing never creates the root
        try { index.write(rows) } catch (_: IOException) { /* derived cache; next list retries */ }
        return rows
    }

    private suspend fun listings(): List<ProjectListing> = withContext(io) {
        indexLock.withLock {
            val ids = projectIds()
            val cached = index.read(layout)
            val rows: List<ProjectIndex.Entry> = if (cached == null) {
                rebuildLocked(ids)
            } else {
                var changed = false
                val out = ArrayList<ProjectIndex.Entry>(ids.size)
                for (id in ids) {
                    val stamp = stampOf(id) ?: continue
                    val c = cached[id.value]
                    if (c != null && c.stamp == stamp) {
                        out += c
                    } else {
                        scan(id)?.let { out += it }
                        changed = true
                    }
                }
                if (changed || out.size != cached.size) {
                    try { index.write(out) } catch (_: IOException) { index.invalidate() }
                }
                out
            }
            rows.map { it.listing }.sortedWith(compareByDescending<ProjectListing> { it.modifiedAt }.thenBy { it.id.value })
        }
    }

    /** Refreshes one index row after a write. A missing index stays missing (list rebuilds it). */
    private suspend fun touchIndex(id: ProjectId) {
        withContext(io) {
            indexLock.withLock {
                val cached = index.read(layout) ?: return@withLock
                val rows = LinkedHashMap(cached)
                val fresh = scan(id)
                if (fresh == null) rows.remove(id.value) else rows[id.value] = fresh
                try { index.write(rows.values) } catch (_: IOException) { index.invalidate() }
            }
        }
    }

    /**
     * A debounced, revision-tracking editing session over [id]. The caller
     * owns [scope] (e.g. a view model scope) and must `close()` the session.
     */
    suspend fun openSession(
        id: ProjectId,
        scope: CoroutineScope,
        debounceMillis: Long = ProjectSession.DEFAULT_DEBOUNCE_MS,
        delayer: Delayer = Delayer.Real,
        onError: (ProjectError) -> Unit = {},
    ): ProjectSession {
        val opened = open(id)
        return ProjectSession(this, id, opened.meta, opened.readOnly, scope, debounceMillis, delayer, onError)
    }

    private companion object {
        const val MAX_ID_ATTEMPTS = 16
        val SIDE_FILE = Regex("[a-z0-9_-]{1,32}\\.[a-z0-9]{1,8}")
    }
}
