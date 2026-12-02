package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.project2.JsonValue.Arr
import com.ritim.ritimcraw.data.project2.JsonValue.Bool
import com.ritim.ritimcraw.data.project2.JsonValue.Num
import com.ritim.ritimcraw.data.project2.JsonValue.Obj
import com.ritim.ritimcraw.data.project2.JsonValue.Str
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets

/** Whole-file text writer. The default is [com.ritim.ritimcraw.data.AtomicFiles]; tests inject faults. */
internal fun interface TextFileWriter {
    @Throws(IOException::class)
    fun write(file: File, text: String)

    companion object {
        val Atomic = TextFileWriter { f, t -> com.ritim.ritimcraw.data.AtomicFiles.writeText(f, t) }
    }
}

/** One row of the project list. */
internal sealed interface ProjectListing {
    val id: ProjectId
    val modifiedAt: Long

    data class Available(
        val meta: ProjectMeta,
        /** Newer schema: shown, never written. */
        val readOnly: Boolean,
        /** `project.json` was unreadable; this row came from `project.json.bak`. */
        val recoveredFromBackup: Boolean,
    ) : ProjectListing {
        override val id: ProjectId get() = meta.id
        override val modifiedAt: Long get() = meta.modifiedAt
    }

    /** Listed, never deleted; open is refused, the files stay for rescue/export. */
    data class Corrupt(
        override val id: ProjectId,
        val reason: String,
        val projectFile: File,
        val backupFile: File,
        override val modifiedAt: Long,
    ) : ProjectListing
}

/**
 * `files/projects/index.json`: a DERIVED CACHE of the project folders (the
 * folders are the truth). Missing, unreadable or wrong-version => the caller
 * rebuilds it from a directory scan. Each row carries a cheap file stamp
 * (size + mtime of `project.json` and `.bak`), so a list can detect rows that
 * went stale (crash between a project write and its index update, files
 * edited by hand) without parsing every project.
 */
internal class ProjectIndex(private val file: File, private val writer: TextFileWriter) {

    data class Entry(val stamp: String, val listing: ProjectListing)

    /** The cached rows, or null when the index is missing/damaged. */
    fun read(layout: ProjectLayout): Map<String, Entry>? {
        if (!file.isFile) return null
        return try {
            val text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(file.readBytes())).toString()
            val root = JsonValues.parse(text) as? Obj ?: return null
            if ((root["indexVersion"] as? Num)?.asLong() != VERSION) return null
            val rows = (root["projects"] as? Arr)?.items ?: return null
            val out = LinkedHashMap<String, Entry>()
            for (r in rows) {
                val e = decodeEntry(r as? Obj ?: return null, layout) ?: return null
                out[e.listing.id.value] = e
            }
            out
        } catch (e: Exception) {
            null
        }
    }

    @Throws(IOException::class)
    fun write(entries: Collection<Entry>) {
        val root = LinkedHashMap<String, JsonValue>()
        root["indexVersion"] = Num.of(VERSION)
        root["projects"] = Arr(entries.sortedBy { it.listing.id.value }.map(::encodeEntry))
        writer.write(file, JsonValues.render(Obj(root)))
    }

    /** Best effort: forces the next list to rebuild. */
    fun invalidate() {
        try { file.delete() } catch (_: Exception) { }
    }

    private fun encodeEntry(e: Entry): JsonValue {
        val f = LinkedHashMap<String, JsonValue>()
        f["id"] = Str(e.listing.id.value)
        f["stamp"] = Str(e.stamp)
        when (val l = e.listing) {
            is ProjectListing.Available -> {
                f["state"] = Str(if (l.readOnly) "future" else "ok")
                f["fromBackup"] = Bool(l.recoveredFromBackup)
                f["schemaVersion"] = Num.of(l.meta.schemaVersion)
                f["meta"] = ProjectDocumentCodec.encodeMeta(l.meta)
            }
            is ProjectListing.Corrupt -> {
                f["state"] = Str("corrupt")
                f["reason"] = Str(l.reason)
                f["modifiedAt"] = Num.of(l.modifiedAt)
            }
        }
        return Obj(f)
    }

    private fun decodeEntry(o: Obj, layout: ProjectLayout): Entry? {
        val id = ProjectId.parse((o["id"] as? Str)?.value ?: return null) ?: return null
        val stamp = (o["stamp"] as? Str)?.value ?: return null
        return when ((o["state"] as? Str)?.value) {
            "ok", "future" -> {
                val m = o["meta"] as? Obj ?: return null
                val schema = (o["schemaVersion"] as? Num)?.asLong()?.toInt()
                val meta = ProjectDocumentCodec.decodeMeta(m, id, schema ?: ProjectSchema.CURRENT, strict = false)
                val future = (o["state"] as? Str)?.value == "future"
                Entry(stamp, ProjectListing.Available(meta, future, (o["fromBackup"] as? Bool)?.value ?: false))
            }
            "corrupt" -> Entry(
                stamp,
                ProjectListing.Corrupt(
                    id,
                    (o["reason"] as? Str)?.value ?: "unknown",
                    layout.projectFile(id),
                    layout.backupFile(id),
                    (o["modifiedAt"] as? Num)?.asLong() ?: 0L,
                ),
            )
            else -> null
        }
    }

    companion object {
        const val VERSION = 1L
    }
}

/** Where things live under the projects root. */
internal class ProjectLayout(val root: File) {
    val indexFile: File get() = File(root, "index.json")
    fun dir(id: ProjectId): File = File(root, id.value)
    fun projectFile(id: ProjectId): File = File(dir(id), "project.json")
    fun backupFile(id: ProjectId): File = File(dir(id), "project.json.bak")
    fun corruptFile(id: ProjectId): File = File(dir(id), "project.json.corrupt")
}
