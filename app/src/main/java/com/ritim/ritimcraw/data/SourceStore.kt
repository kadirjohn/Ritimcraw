package com.ritim.ritimcraw.data

import java.io.File
import java.nio.charset.StandardCharsets

/**
 * One saved import source (brief 04 storage, A1): a SAF tree grant the
 * folder-import browser can open DIRECTLY — a device folder or an
 * external SSD's folder, remembered across restarts so the owner never
 * walks the system picker for a folder they already chose.
 *
 * The URI is the raw tree string. The persistable grant itself lives
 * with the system (takePersistableUriPermission READ+WRITE at pick
 * time, [SourceStore] only remembers WHICH trees); a grant the system
 * later revoked surfaces as the source's "no permission" state through
 * the health pass, never a crash.
 *
 * The record is deliberately minimal (name / type / uri): live status
 * (connected / not connected / no permission) is NOT persisted — it is
 * re-derived at every open from the grant + provider (spec B1), so a
 * stale status can never mislabel a source after a reboot or an SSD
 * re-plug.
 */
data class SourceRecord(
    /** The tree URI (raw SAF string, the grant's own spelling). */
    val uri: String,
    /**
     * The owner's editable display name (A1: "ad (düzenlenebilir)").
     * Defaults to the pick-time folder label; the rename is a pure
     * display change (the uri and the grant are untouched).
     */
    val name: String,
    /**
     * The kind label the row shows (A1: Cihaz / Harici depolama).
     * [SourceKind2.DEVICE] is a folder on the phone's own storage;
     * [SourceKind2.EXTERNAL] is removable media (an SSD over OTG, an
     * SD card) — the type decides which health story the row tells (an
     * EXTERNAL source that stops resolving reads as "unplugged", a
     * DEVICE one as a folder that moved).
     */
    val kind: SourceKind2,
) {
    /** The row's fallback name when the record's is blank (a hand-edited file). */
    val displayOrUri: String get() = name.takeIf { it.isNotBlank() } ?: uri
}

/**
 * The saved source's type (A1). Wire values are the lowercase names
 * ("device"/"external" — the ThemeMode pattern); an unknown value
 * parses as [DEVICE], the safer default (a device folder's failure
 * message never blames a cable that does not exist).
 */
enum class SourceKind2(val wireName: String) {
    DEVICE("device"),
    EXTERNAL("external");

    companion object {
        fun fromWire(value: String?): SourceKind2 = fromWireOrNull(value) ?: DEVICE

        fun fromWireOrNull(value: String?): SourceKind2? =
            entries.firstOrNull { it.wireName == value }
    }
}

/**
 * The saved import-folder list (brief 04 storage, A1/A2): the named SAF
 * tree grants persisted in the shared `files/project.json` as a
 * TOP-LEVEL LIST next to the stores' sections — the list-twin of
 * [GyroFolderStore]'s scalar:
 *
 *   { "version": 1,
 *     "grades": { ... }, "sources": [ ... ], ...,
 *     "importFolder": "content://...",      <- the OLD single-folder scalar
 *     "importSources": [                    <- this store
 *       { "uri": "...", "name": "MotionCam", "kind": "external" },
 *       ...
 *     ] }
 *
 * OLD-FILE MIGRATION (the brief's "eski dosya yükle uyumu"): a file
 * that only has the legacy `importFolder` scalar (the pre-2026-11-28
 * remembered folder) READS that one folder as the list's first entry —
 * a DEVICE-typed record named by its folder segment. The read is lazy
 * on purpose: a pure READ writes nothing, so an old file stays
 * byte-identical until the first list WRITE (add/rename/remove)
 * MATERIALIZES the effective list into the `importSources` key — the
 * legacy scalar itself is PRESERVED untouched (the scalar store keeps
 * its own meaning; nothing here ever rewrites it). A file with BOTH
 * keys reads only the list. Once the list key exists (even as an
 * explicit `"[]"`), the legacy fallback never runs again — the
 * remove-the-last-source case writes that explicit empty marker when a
 * legacy scalar sits in the file, so a removed source cannot resurrect
 * through the fallback.
 *
 * Omit-when-default: a project that never saved a source and has no
 * legacy scalar keeps its file byte-identical, and emptying the list
 * REMOVES the key rather than writing "[]" (except the resurrection
 * guard above).
 *
 * Dedupe (A2: "aynı klasör iki kez eklenmez"): [add] rejects a uri the
 * list already holds — the same folder picked twice adds nothing. The
 * check is the RAW uri string (the SAF picker spells the same tree
 * identically on re-pick; the tree document id is stable per
 * volume+path, so the raw comparison holds for every re-pick of the
 * same folder).
 *
 * Sharing rules, same as the other project.json stores: every write
 * re-renders the whole file but touches ONLY this key — the other
 * stores' sections are preserved raw, and THEIR writes preserve this
 * key because [ProjectJson.withSection] keeps unknown top-level
 * entries it re-renders.
 */
class SourceStore(private val file: File) {

    /** The saved sources, in save order (oldest first); the legacy folder lands first. */
    fun all(): List<SourceRecord> = synchronized(lock) { readState().records }

    /** True when [uri] is already saved — the raw string dedupe check (A2). */
    fun contains(uri: String): Boolean = synchronized(lock) { readState().records.any { it.uri == uri } }

    /**
     * Appends [record] unless its uri is already saved (A2 dedupe).
     * A pick that lands while the list is still LEGACY-DERIVED (the
     * old-file migration has not materialized yet) always writes: the
     * effective list — the legacy entries plus [record] — lands in the
     * `importSources` key, so the very first add also commits the
     * migration. Returns the list AFTER the write (the caller
     * refreshes from the store's own truth, the ImportFolderStore put
     * pattern).
     */
    fun add(record: SourceRecord): List<SourceRecord> {
        synchronized(lock) {
            val state = readState()
            if (!state.fromLegacy && state.records.any { it.uri == record.uri }) {
                return state.records // a true duplicate: no write, no copy
            }
            val next = state.records.filterNot { it.uri == record.uri } + record
            write(next, explicitEmptyKey = false)
            return readState().records
        }
    }

    /** Renames the saved source [uri] to [name] (a pure display change, A1). */
    fun rename(uri: String, name: String): List<SourceRecord> {
        synchronized(lock) {
            val state = readState()
            val trimmed = name.trim()
            val index = state.records.indexOfFirst { it.uri == uri }
            if (index < 0 || trimmed.isBlank() || state.records[index].name == trimmed) {
                return state.records
            }
            write(
                state.records.toMutableList().also { it[index] = it[index].copy(name = trimmed) },
                explicitEmptyKey = false,
            )
            return readState().records
        }
    }

    /**
     * Removes the saved source [uri] (the list row's delete). The grant
     * release is the CALLER's (AppNav owns ContentResolver and the
     * gyro-folder guard — the [com.ritim.ritimcraw.ui.library.FolderFlow
     * .grantToRelease] shape); this store only forgets the record.
     * Removing the LAST entry while a legacy `importFolder` scalar sits
     * in the file writes the EXPLICIT empty list (`"importSources":[]`)
     * instead of omitting the key — the resurrection guard (the KDoc's
     * migration contract): an omitted key would fall back to the legacy
     * scalar and the just-removed source would reappear.
     */
    fun remove(uri: String): List<SourceRecord> {
        synchronized(lock) {
            val state = readState()
            if (state.records.none { it.uri == uri }) return state.records
            val next = state.records.filterNot { it.uri == uri }
            val legacyScalarPresent = file.exists() && run {
                val root = runCatching {
                    JsonParser(file.readText(StandardCharsets.UTF_8)).parseValue() as? Map<*, *>
                }.getOrNull()
                root?.containsKey(ImportFolderStore.WIRE_NAME) == true
            }
            write(next, explicitEmptyKey = next.isEmpty() && legacyScalarPresent)
            return readState().records
        }
    }

    // ---- read/write (project.json) ---------------------------------------

    /** The parsed state: the records plus whether they came from the legacy fallback. */
    private data class ReadState(val records: List<SourceRecord>, val fromLegacy: Boolean)

    private fun readState(): ReadState {
        if (!file.exists()) return ReadState(emptyList(), false)
        val root = try {
            JsonParser(file.readText(StandardCharsets.UTF_8)).parseValue() as? Map<*, *>
        } catch (e: IllegalArgumentException) {
            // Corrupt store: keep the app usable with NO saved sources (the
            // GradeStore corrupt-file contract) — the Sources list renders
            // empty and a fresh add overwrites the file.
            null
        } ?: return ReadState(emptyList(), false)
        if (root.containsKey(WIRE_NAME)) {
            // The materialized list is the truth — even an explicit empty
            // one (the resurrection guard); the legacy fallback never runs.
            val listed = (root[WIRE_NAME] as? List<*>)?.mapNotNull { item ->
                val m = item as? Map<*, *> ?: return@mapNotNull null
                val uri = m["uri"] as? String ?: return@mapNotNull null
                if (uri.isBlank()) return@mapNotNull null
                SourceRecord(
                    uri = uri,
                    name = m["name"] as? String ?: "",
                    kind = SourceKind2.fromWire(m["kind"] as? String),
                )
            }.orEmpty()
            return ReadState(listed, false)
        }
        // Old-file migration read: a legacy scalar with no list key becomes
        // the list's first, DEVICE-typed record (lazy — no write here).
        val legacy = (root[ImportFolderStore.WIRE_NAME] as? String)
            ?.takeIf { it.isNotBlank() } ?: return ReadState(emptyList(), false)
        return ReadState(listOf(legacyRecord(legacy)), true)
    }

    private fun write(sources: List<SourceRecord>, explicitEmptyKey: Boolean) {
        val text = file.takeIf { it.exists() }?.readText(StandardCharsets.UTF_8)
        val merged = mergeInto(text, sources, explicitEmptyKey)
        file.parentFile?.mkdirs()
        // The single write gate (plan §6.5/F1-2): atomic, and an observable
        // no-op when the process is read-only.
        ProjectFile.writeTextIfWritable(file, merged)
    }

    companion object {
        internal const val WIRE_NAME = "importSources"

        // One lock for every instance: AppNav and tests can each hold a
        // store over the same file without racing.
        private val lock = Any()

        /**
         * The legacy single-folder record (old-file migration): the folder
         * the pre-2026-11-28 app remembered becomes the list's first
         * DEVICE-typed entry. The name is the tree's folder segment — the
         * last path segment, percent-decoded, then the part after its final
         * separator ("primary:Documents/MotionCam" -> "MotionCam") — the
         * pick-time label's best static twin; the owner can rename it.
         */
        internal fun legacyRecord(uri: String): SourceRecord = SourceRecord(
            uri = uri,
            name = legacyName(uri),
            kind = SourceKind2.DEVICE,
        )

        /**
         * The tree URI's folder segment, percent-decoded (best-effort, the
         * [VideoTree.documentIdOf] decode shape): a malformed escape
         * passes through as-is rather than throwing — a hand-crafted uri
         * must never crash the read path.
         */
        internal fun legacyName(uri: String): String {
            val noQuery = uri.substringBefore('?')
            val last = noQuery.substringAfterLast('/')
            if (last.isBlank()) return uri
            val decoded = percentDecode(last)
            // The decoded segment is the volume-relative path
            // ("primary:Documents/MotionCam"): the FOLDER is its last
            // segment; a bare volume id ("primary:") has no folder part and
            // falls back to the whole decoded segment.
            val cut = decoded.lastIndexOf('/')
            val name = if (cut >= 0) decoded.substring(cut + 1) else decoded
            return name.takeIf { it.isNotBlank() } ?: decoded
        }

        /** Decodes %XX escapes; a malformed escape passes through as-is. */
        private fun percentDecode(s: String): String {
            if ('%' !in s) return s
            val sb = StringBuilder(s.length)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '%' && i + 2 < s.length) {
                    val code = s.substring(i + 1, i + 3).toIntOrNull(16)
                    if (code != null) {
                        sb.append(code.toChar())
                        i += 3
                        continue
                    }
                }
                sb.append(c)
                i++
            }
            return sb.toString()
        }

        /**
         * Renders project.json with the sources list set to [sources] —
         * ABSENT at empty unless [explicitEmptyKey] pins the resurrection
         * guard's `"[]"` — preserving every other top-level entry of
         * [existingText] raw (the [ImportFolderStore.mergeInto] shape,
         * over a LIST). The single wire-format definition; pure and
         * JVM-testable without touching the filesystem.
         */
        internal fun mergeInto(
            existingText: String?,
            sources: List<SourceRecord>,
            explicitEmptyKey: Boolean = false,
        ): String {
            val root = existingText?.let {
                runCatching { JsonParser(it).parseValue() as? Map<*, *> }.getOrNull()
            }
            val sb = StringBuilder()
            // The parser reads JSON numbers as Double; renderRaw emits
            // integral doubles without the ".0" so the version stays "1".
            sb.append("{\"version\":")
                .append(ProjectJson.renderRaw(root?.get("version") ?: 1))
            root?.forEach { (k, v) ->
                val name = k.toString()
                if (name != "version" && name != WIRE_NAME && v != null) {
                    sb.append(',')
                        .append(ProjectJson.quote(name))
                        .append(':')
                        .append(ProjectJson.renderRaw(v))
                }
            }
            if (sources.isNotEmpty() || explicitEmptyKey) {
                sb.append(',')
                    .append(ProjectJson.quote(WIRE_NAME))
                    .append(":[")
                sources.forEachIndexed { i, s ->
                    if (i > 0) sb.append(',')
                    sb.append("{\"uri\":").append(ProjectJson.quote(s.uri))
                    if (s.name.isNotBlank()) {
                        sb.append(",\"name\":").append(ProjectJson.quote(s.name))
                    }
                    if (s.kind != SourceKind2.DEVICE) {
                        // DEVICE is the default; omitted so a device-only
                        // file stays lean (the omit-when-default shape).
                        sb.append(",\"kind\":\"").append(s.kind.wireName).append('"')
                    }
                    sb.append('}')
                }
                sb.append(']')
            }
            sb.append('}')
            return sb.toString()
        }
    }
}
