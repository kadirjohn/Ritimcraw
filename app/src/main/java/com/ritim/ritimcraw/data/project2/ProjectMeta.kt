package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.project2.JsonValue.Num
import com.ritim.ritimcraw.data.project2.JsonValue.Obj
import com.ritim.ritimcraw.data.project2.JsonValue.Str

/**
 * Current on-disk schema of `project.json`; later work packages raise it.
 *
 *  - 1: WP 1.1 container (meta + opaque sections).
 *  - 2: WP 1.2 — the `timeline` section is timeline schema v2 (docs/TIMELINE_SCHEMA_V2.md).
 */
internal object ProjectSchema {
    const val CURRENT = 2
}

/**
 * Identity and bookkeeping of one project. [extras] holds meta fields this
 * build does not know (written by a newer build) and writes them back
 * unchanged (D17).
 */
internal data class ProjectMeta(
    val id: ProjectId,
    val name: String,
    val createdAt: Long,
    val modifiedAt: Long,
    /** Starts at 1, +1 on every write. Optimistic-concurrency token. */
    val revision: Long,
    /** Optional hint (path relative to the project folder) for a poster. */
    val thumbnail: String? = null,
    /** Non-null = soft-deleted at this epoch-millis. */
    val deletedAt: Long? = null,
    /** Build that wrote the file last. */
    val appVersion: String? = null,
    val schemaVersion: Int = ProjectSchema.CURRENT,
    val extras: Map<String, JsonValue> = emptyMap(),
) {
    val isDeleted: Boolean get() = deletedAt != null
}

/**
 * One project's whole file. [sections] is the opaque, ordered section
 * dictionary (`timeline`, ... ; the repository never interprets it);
 * [rootExtras] are unknown top-level fields, preserved verbatim.
 */
internal data class ProjectDocument(
    val meta: ProjectMeta,
    val sections: Map<String, JsonValue>,
    val rootExtras: Map<String, JsonValue> = emptyMap(),
)

/** What [ProjectRepository.open] hands back. */
internal data class OpenedProject(
    val document: ProjectDocument,
    /** True for a newer-schema file: reads work, every write is rejected. */
    val readOnly: Boolean,
    /** True when `project.json` was unreadable and `project.json.bak` was used. */
    val recoveredFromBackup: Boolean,
) {
    val meta: ProjectMeta get() = document.meta
}

internal class DecodeException(message: String) : Exception(message)

/** `project.json` <-> [ProjectDocument]. Shape:
 *
 * ```
 * { "schemaVersion": 1,
 *   "meta": { "id", "name", "createdAt", "modifiedAt", "revision",
 *             "thumbnail"?, "deletedAt"?, "appVersion"?, ...unknown },
 *   "sections": { "<name>": <opaque>, ... },
 *   ...unknown top-level fields }
 * ```
 */
internal object ProjectDocumentCodec {

    private val META_KNOWN = setOf(
        "id", "name", "createdAt", "modifiedAt", "revision", "thumbnail", "deletedAt", "appVersion",
    )
    private val ROOT_KNOWN = setOf("schemaVersion", "meta", "sections")

    const val DEFAULT_NAME = "İsimsiz proje"

    fun encode(doc: ProjectDocument): String {
        val root = LinkedHashMap<String, JsonValue>()
        root["schemaVersion"] = Num.of(doc.meta.schemaVersion)
        root["meta"] = encodeMeta(doc.meta)
        root["sections"] = Obj(LinkedHashMap(doc.sections))
        for ((k, v) in doc.rootExtras) if (k !in ROOT_KNOWN) root[k] = v
        return JsonValues.render(Obj(root))
    }

    fun encodeMeta(m: ProjectMeta): Obj {
        val f = LinkedHashMap<String, JsonValue>()
        f["id"] = Str(m.id.value)
        f["name"] = Str(m.name)
        f["createdAt"] = Num.of(m.createdAt)
        f["modifiedAt"] = Num.of(m.modifiedAt)
        f["revision"] = Num.of(m.revision)
        m.thumbnail?.let { f["thumbnail"] = Str(it) }
        m.deletedAt?.let { f["deletedAt"] = Num.of(it) }
        m.appVersion?.let { f["appVersion"] = Str(it) }
        for ((k, v) in m.extras) if (k !in META_KNOWN) f[k] = v
        return Obj(f)
    }

    /**
     * @param supported highest schema this build writes. A file above it
     *   decodes LENIENTLY (its meta shape may have changed) so it can still
     *   be listed and shown read-only.
     * @throws DecodeException when the text is not a usable project file.
     */
    fun decode(text: String, expectedId: ProjectId, supported: Int): ProjectDocument {
        val root = try {
            JsonValues.parse(text)
        } catch (e: JsonSyntaxException) {
            throw DecodeException("not valid JSON: ${e.message}")
        } as? Obj ?: throw DecodeException("root is not an object")

        val schema = (root["schemaVersion"] as? Num)?.asLong()
            ?: throw DecodeException("missing schemaVersion")
        if (schema < 1 || schema > Int.MAX_VALUE) throw DecodeException("bad schemaVersion $schema")
        val strict = schema <= supported

        val metaObj = root["meta"] as? Obj
        val meta = if (metaObj != null) decodeMeta(metaObj, expectedId, schema.toInt(), strict)
        else if (strict) throw DecodeException("missing meta")
        else ProjectMeta(expectedId, DEFAULT_NAME, 0, 0, 0, schemaVersion = schema.toInt())

        val sections: Map<String, JsonValue> = when (val s = root["sections"]) {
            null -> emptyMap()
            is Obj -> s.fields
            else -> if (strict) throw DecodeException("sections is not an object") else emptyMap()
        }
        val extras = LinkedHashMap<String, JsonValue>()
        for ((k, v) in root.fields) if (k !in ROOT_KNOWN) extras[k] = v
        return ProjectDocument(meta, LinkedHashMap(sections), extras)
    }

    fun decodeMeta(o: Obj, expectedId: ProjectId, schema: Int, strict: Boolean): ProjectMeta {
        val id = (o["id"] as? Str)?.value
        if (strict && id != expectedId.value) {
            throw DecodeException("meta.id '${id ?: "<missing>"}' does not match folder '${expectedId.value}'")
        }
        val revision = (o["revision"] as? Num)?.asLong()
        if (strict && (revision == null || revision < 0)) throw DecodeException("missing meta.revision")
        val created = (o["createdAt"] as? Num)?.asLong() ?: 0L
        val extras = LinkedHashMap<String, JsonValue>()
        for ((k, v) in o.fields) if (k !in META_KNOWN) extras[k] = v
        return ProjectMeta(
            id = expectedId,
            name = (o["name"] as? Str)?.value?.takeIf { it.isNotBlank() } ?: DEFAULT_NAME,
            createdAt = created,
            modifiedAt = (o["modifiedAt"] as? Num)?.asLong() ?: created,
            revision = revision ?: 0L,
            thumbnail = (o["thumbnail"] as? Str)?.value,
            deletedAt = (o["deletedAt"] as? Num)?.asLong(),
            appVersion = (o["appVersion"] as? Str)?.value,
            schemaVersion = schema,
            extras = extras,
        )
    }
}

/** Project-name rules. Names are display text only; identity is [ProjectId]. */
internal object ProjectNames {
    const val MAX_CODE_POINTS = 100

    /** Trimmed [raw]; multi-line text, emoji and punctuation are fine (JSON-escaped on write). */
    fun normalize(raw: String): String {
        val name = raw.trim()
        if (name.isEmpty()) throw ProjectError.InvalidName(ProjectError.InvalidName.Reason.BLANK)
        if (name.codePointCount(0, name.length) > MAX_CODE_POINTS) {
            throw ProjectError.InvalidName(ProjectError.InvalidName.Reason.TOO_LONG)
        }
        // A lone surrogate cannot be stored as UTF-8: it would silently
        // become '?', i.e. the file would not hold what the user typed.
        var i = 0
        while (i < name.length) {
            val c = name[i]
            if (Character.isHighSurrogate(c) && i + 1 < name.length && Character.isLowSurrogate(name[i + 1])) {
                i += 2
                continue
            }
            if (Character.isSurrogate(c)) {
                throw ProjectError.InvalidName(ProjectError.InvalidName.Reason.INVALID_CHARACTERS)
            }
            i++
        }
        return name
    }
}
