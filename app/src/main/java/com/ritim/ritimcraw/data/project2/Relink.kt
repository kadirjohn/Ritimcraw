package com.ritim.ritimcraw.data.project2

/**
 * WP 2.6 — the relink flow's pure half (docs/RELINK.md). The matching rules
 * themselves are [RelinkMatcher] (WP 1.4); this file only arranges them for the
 * sheet: one folder index, the suggestions, the user's picks and the apply.
 */

/** One source the user wants to find again: its stable id, a label and what it looked like. */
internal data class RelinkTarget(
    val sourceId: SourceId,
    val name: String,
    /** The project manifest's fingerprint, else the thinnest known facts (name, old uri). */
    val baseline: MediaFingerprint,
)

/** How a target row reads in the sheet. */
internal enum class RelinkRowState {
    /** Unique confirmed match: pre-picked. */
    AUTO,

    /** Its best candidate is also another source's best: shown, never guessed. */
    CONFLICT,

    /** Candidates exist but none is safe to pick for the user. */
    CHOOSE,

    /** Nothing in the folder fits. */
    NONE,
}

/**
 * The sheet's state: the suggestions for every target and the current picks
 * (source → file). One file links to at most one source: picking a file for
 * one row takes it away from any other row.
 */
internal data class RelinkModel(
    val targets: List<RelinkTarget>,
    val plan: RelinkPlan,
    val picks: Map<SourceId, MediaFingerprint>,
) {
    fun candidates(id: SourceId): List<RelinkMatch> = plan.matches[id].orEmpty()

    fun state(id: SourceId): RelinkRowState = when {
        id in plan.unique -> RelinkRowState.AUTO
        plan.conflicts.values.any { id in it } -> RelinkRowState.CONFLICT
        candidates(id).isNotEmpty() -> RelinkRowState.CHOOSE
        else -> RelinkRowState.NONE
    }

    /** Picks [file] for [id] (null = un-pick); the same file loses any other row it was picked for. */
    fun pick(id: SourceId, file: MediaFingerprint?): RelinkModel {
        val out = LinkedHashMap<SourceId, MediaFingerprint>()
        for ((k, v) in picks) if (k != id && (file == null || v.uri != file.uri)) out[k] = v
        if (file != null) out[id] = file
        return copy(picks = out)
    }

    val applyCount: Int get() = picks.size

    companion object {
        val Empty = RelinkModel(emptyList(), RelinkPlan(emptyMap(), emptyMap(), emptyMap()), emptyMap())

        /** Ranks [candidates] (the folder index) for every target; unique confirmed matches come pre-picked. */
        fun suggest(targets: List<RelinkTarget>, candidates: List<MediaFingerprint>): RelinkModel {
            val plan = RelinkMatcher.plan(targets.associate { it.sourceId to it.baseline }, candidates)
            return RelinkModel(targets, plan, plan.unique.mapValuesTo(LinkedHashMap()) { it.value.candidate })
        }

        /** "Dosya seç": the user named the file outright; content is judged at apply ([RelinkApply.differing]). */
        fun manual(targets: List<RelinkTarget>, id: SourceId, file: MediaFingerprint): RelinkModel =
            RelinkModel(targets, RelinkPlan(emptyMap(), emptyMap(), emptyMap()), emptyMap()).pick(id, file)
    }
}

/** The folder index: one cheap listing, sampled hashes only where they decide something. */
internal object RelinkIndex {

    /**
     * [listing] is the folder's one child query (name/size/mtime, no content
     * read — the `capture(withHash = false)` tier). Only candidates some target
     * needs hashed ([RelinkMatcher.needsHash]) are read, once each, through
     * [hash]; a read that fails keeps the cheap fingerprint (stays LIKELY).
     */
    fun build(
        listing: List<MediaFingerprint>,
        targets: List<RelinkTarget>,
        hash: (MediaFingerprint) -> MediaFingerprint?,
    ): List<MediaFingerprint> {
        val want = HashSet<String>()
        for (t in targets) for (c in RelinkMatcher.needsHash(t.baseline, listing)) want += c.uri
        return listing.map { c -> if (c.uri in want) (hash(c) ?: c) else c }
    }
}

/** The library side of an apply (the Android one is `SourceRepository`). */
internal interface RelinkLibrary {
    /** Are [uri]'s bytes the content the source was imported with (library identity)? May throw (IO). */
    fun sameContent(sourceId: SourceId, uri: String): Boolean

    /** Points the source at [uri] (same id); [adoptContent] = the user accepted different content. May throw. */
    fun rebind(sourceId: SourceId, uri: String, adoptContent: Boolean)
}

/** What an apply did: [linked] (source → new fingerprint, for the manifest), [skipped] different-content picks the user declined, [failed]. */
internal data class RelinkOutcome(
    val linked: Map<SourceId, MediaFingerprint>,
    val skipped: List<SourceId> = emptyList(),
    val failed: List<SourceId> = emptyList(),
)

internal object RelinkApply {

    /** Picks whose file is NOT the recorded content: the "different file" confirmation lists these. A read failure is not "different". */
    fun differing(picks: Map<SourceId, MediaFingerprint>, library: RelinkLibrary): Set<SourceId> =
        picks.filter { (id, fp) -> runCatching { !library.sameContent(id, fp.uri) }.getOrDefault(false) }.keys

    /**
     * Rebinds every pick (the source id never changes, so every clip's
     * `sourceId` stays valid). A [different] pick is applied only when
     * [allowDifferent]; then the library adopts its content.
     */
    fun apply(
        picks: Map<SourceId, MediaFingerprint>,
        different: Set<SourceId>,
        allowDifferent: Boolean,
        library: RelinkLibrary,
    ): RelinkOutcome {
        val linked = LinkedHashMap<SourceId, MediaFingerprint>()
        val skipped = ArrayList<SourceId>()
        val failed = ArrayList<SourceId>()
        for ((id, fp) in picks) {
            val diff = id in different
            if (diff && !allowDifferent) {
                skipped += id
                continue
            }
            try {
                library.rebind(id, fp.uri, adoptContent = diff)
                linked[id] = fp
            } catch (e: Exception) {
                failed += id
            }
        }
        return RelinkOutcome(linked, skipped, failed)
    }
}
