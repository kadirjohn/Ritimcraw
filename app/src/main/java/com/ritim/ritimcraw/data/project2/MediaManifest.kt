package com.ritim.ritimcraw.data.project2

/**
 * One source's manifest row: the fingerprint the project last trusted, and
 * whether the project still uses it. [unusedSince] is set (epoch ms) when the
 * source stops being referenced; the row is NEVER deleted by that, so a source
 * that comes back (undo, re-add) keeps its identity evidence.
 */
internal data class MediaEntry(
    val fingerprint: MediaFingerprint,
    val unusedSince: Long? = null,
    val extras: Map<String, JsonValue> = emptyMap(),
) {
    val inUse: Boolean get() = unusedSince == null
}

/**
 * The project's media manifest (WP 1.4): source id → [MediaEntry]. It lives in
 * the project file as the opaque section [SECTION] (`ProjectRepository` merges
 * sections by name and keeps unknown ones, so no repository change is needed).
 *
 * Wire shape (version 1):
 * ```
 * { "version": 1,
 *   "assets": { "<sourceId>": { "fingerprint": { ...MediaFingerprint... },
 *                               "unusedSince": 1700000000000? , "<unknown>": ... } },
 *   "<unknown top-level>": ... }
 * ```
 * Reads are lenient per row (one damaged row is dropped into [rejected], the
 * rest load; D17), unknown fields at every level are preserved. All updates
 * are pure: they return a new manifest, the caller schedules the save.
 */
internal data class MediaManifest(
    val entries: Map<SourceId, MediaEntry> = emptyMap(),
    val version: Int = VERSION,
    val extras: Map<String, JsonValue> = emptyMap(),
    /**
     * Rows that could not be read (not an object / no usable fingerprint), kept
     * verbatim and written back so a lenient read never destroys data.
     */
    val rejected: Map<String, JsonValue> = emptyMap(),
) {
    operator fun get(id: SourceId): MediaEntry? = entries[id]

    fun fingerprint(id: SourceId): MediaFingerprint? = entries[id]?.fingerprint

    /** A check request for [id] at [uri] (defaults to the location remembered in the fingerprint). */
    fun requestFor(id: SourceId, uri: String? = null): MediaCheckRequest? {
        val fp = fingerprint(id)
        val where = uri ?: fp?.uri.orEmpty()
        if (where.isEmpty()) return null
        return MediaCheckRequest(id, where, fp)
    }

    /**
     * Save-time reconcile: [used] (the sources the project references now, with
     * their current fingerprints) are added or refreshed and marked in use;
     * every other row is kept but marked unused (first time only, so
     * [MediaEntry.unusedSince] stays the moment it was dropped).
     *
     * A refreshed fingerprint replaces the old one wholesale but keeps the old
     * one's unknown extras (unless the new one sets the same key).
     */
    fun reconcile(used: Map<SourceId, MediaFingerprint>, now: Long): MediaManifest {
        val out = LinkedHashMap<SourceId, MediaEntry>()
        for ((id, e) in entries) {
            val fresh = used[id]
            out[id] = if (fresh != null) {
                e.copy(fingerprint = fresh.copy(extras = e.fingerprint.extras + fresh.extras), unusedSince = null)
            } else {
                if (e.unusedSince == null) e.copy(unusedSince = now) else e
            }
        }
        for ((id, fp) in used) if (id !in out) out[id] = MediaEntry(fp)
        return copy(entries = out)
    }

    /** Marks [ids] unused (kept). Unknown ids are ignored. */
    fun markUnused(ids: Set<SourceId>, now: Long): MediaManifest =
        copy(entries = entries.mapValues { (id, e) -> if (id in ids && e.unusedSince == null) e.copy(unusedSince = now) else e })

    /**
     * Explicit trim of rows unused since at or before [olderThan]. The only
     * way a row ever disappears; never called by [reconcile].
     */
    fun pruneUnused(olderThan: Long): MediaManifest =
        copy(entries = entries.filterValues { it.unusedSince == null || it.unusedSince > olderThan })

    /**
     * Fills what the baseline did not know from READY observations (first-time
     * hash for a source that had none, missing size/duration…). It NEVER
     * overwrites known values and ignores every non-READY status, so a changed
     * file cannot silently become the new baseline. Sources not in the
     * manifest are added (no baseline → the observation is the baseline).
     */
    fun adoptObserved(statuses: Map<SourceId, MediaStatus>): MediaManifest {
        var out = entries
        for ((id, s) in statuses) {
            val seen = s.observed ?: continue
            if (s.state != MediaState.READY) continue
            val e = out[id]
            val next = if (e == null) MediaEntry(seen) else e.copy(fingerprint = e.fingerprint.fillMissingFrom(seen))
            if (next != e) out = LinkedHashMap(out).also { it[id] = next }
        }
        return if (out === entries) this else copy(entries = out)
    }

    /**
     * The user decided [fingerprint] IS this source now (relink to a new file,
     * "use this file anyway"): replaces the baseline outright, source id and
     * everything else about the row stays.
     */
    fun accepting(id: SourceId, fingerprint: MediaFingerprint): MediaManifest {
        val old = entries[id]
        val merged = fingerprint.copy(extras = (old?.fingerprint?.extras ?: emptyMap()) + fingerprint.extras)
        val e = old?.copy(fingerprint = merged, unusedSince = null) ?: MediaEntry(merged)
        return copy(entries = LinkedHashMap(entries).also { it[id] = e })
    }

    fun toSection(includeLocation: Boolean = true): JsonValue.Obj {
        val top = LinkedHashMap<String, JsonValue>()
        top[K_VERSION] = JsonValue.Num.of(version)
        val assets = LinkedHashMap<String, JsonValue>()
        for ((id, e) in entries) {
            val row = LinkedHashMap<String, JsonValue>()
            row[K_FINGERPRINT] = e.fingerprint.toJson(includeLocation)
            e.unusedSince?.let { row[K_UNUSED] = JsonValue.Num.of(it) }
            for ((k, v) in e.extras) if (k !in row) row[k] = v
            assets[id] = JsonValue.Obj(row)
        }
        for ((id, raw) in rejected) if (id !in assets) assets[id] = raw
        top[K_ASSETS] = JsonValue.Obj(assets)
        for ((k, v) in extras) if (k !in top) top[k] = v
        return JsonValue.Obj(top)
    }

    /** Strict-JSON text of [toSection] (via `JsonValues.render` → `JsonWire`). */
    fun toJsonText(includeLocation: Boolean = true): String = JsonValues.render(toSection(includeLocation))

    companion object {
        const val SECTION = "manifest"
        const val VERSION = 1

        private const val K_VERSION = "version"
        private const val K_ASSETS = "assets"
        private const val K_FINGERPRINT = "fingerprint"
        private const val K_UNUSED = "unusedSince"

        val Empty = MediaManifest()

        /** The `manifest` section of a loaded project (null / not an object → empty). */
        fun fromSection(section: JsonValue?): MediaManifest {
            val o = section as? JsonValue.Obj ?: return Empty
            val extras = LinkedHashMap(o.fields)
            val version = (extras.remove(K_VERSION) as? JsonValue.Num)?.asLong()?.toInt() ?: VERSION
            val assetsRaw = extras.remove(K_ASSETS)
            val entries = LinkedHashMap<SourceId, MediaEntry>()
            val rejected = LinkedHashMap<String, JsonValue>()
            if (assetsRaw is JsonValue.Obj) {
                for ((id, raw) in assetsRaw.fields) {
                    val row = raw as? JsonValue.Obj
                    val fp = MediaFingerprint.fromJson(row?.get(K_FINGERPRINT))
                    if (row == null || fp == null) {
                        rejected[id] = raw
                        continue
                    }
                    val rowExtras = LinkedHashMap(row.fields)
                    rowExtras.remove(K_FINGERPRINT)
                    val unused = (rowExtras[K_UNUSED] as? JsonValue.Num)?.asLong()
                    if (unused != null) rowExtras.remove(K_UNUSED)
                    entries[id] = MediaEntry(fp, unused, rowExtras)
                }
            } // a non-object "assets" is dropped: there are no rows to invent from it
            return MediaManifest(entries, version, extras, rejected)
        }
    }
}
