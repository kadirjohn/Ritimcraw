package com.ritim.ritimcraw.data.project2

/** How far a [RelinkMatch] can be trusted. */
internal enum class RelinkConfidence {
    /** Sampled hash AND size agree: same content. Safe to propose as the default. */
    CONFIRMED,

    /** Size agrees and the name is close, content not hashed yet: hash it ([RelinkMatch.needsHash]) to confirm. */
    LIKELY,

    /** Only weak evidence (name/duration, size unknown): offer, never auto-pick. */
    POSSIBLE,
}

/** One candidate file for one missing source, with a 0..1 [score] and why. */
internal data class RelinkMatch(
    val candidate: MediaFingerprint,
    val score: Double,
    val confidence: RelinkConfidence,
    val nameSimilarity: Double,
    /** True when the content could not be compared yet: hash this candidate and rank again. */
    val needsHash: Boolean,
)

/**
 * Batch result of [RelinkMatcher.plan] for a folder the user picked once.
 *
 *  - [matches]: every missing source's ranked candidates (best first).
 *  - [unique]: sources whose best match is CONFIRMED, beats the runner-up
 *    clearly and is wanted by no other source: safe to apply together.
 *  - [conflicts]: candidate uri → sources that all claim it as their best
 *    confirmed/likely match; the UI must show these, not guess.
 */
internal data class RelinkPlan(
    val matches: Map<SourceId, List<RelinkMatch>>,
    val unique: Map<SourceId, RelinkMatch>,
    val conflicts: Map<String, List<SourceId>>,
)

/**
 * Relink matching (WP 1.4), pure: given the fingerprint of a missing source
 * and fingerprints of files found in a folder the user chose, rank the
 * candidates. The caller (2.5) lists the folder cheaply (name/size/mtime via
 * `MediaFingerprinter.capture(withHash = false)`), calls [needsHash] to pick the
 * few worth reading, hashes only those, then ranks again.
 *
 * Rules (docs/MEDIA_CHECK.md):
 *  - Different size (both known) or different comparable hash → NOT a match, no
 *    matter how similar the name ("same name, different content" never matches).
 *  - Same hash → CONFIRMED regardless of name ("same content, different name").
 *  - Same size, no hash yet → LIKELY/POSSIBLE by name/duration/mtime evidence.
 *  - Size unknown → name/duration evidence only, capped at POSSIBLE.
 */
internal object RelinkMatcher {

    const val MIN_SCORE = 0.25
    private const val LIKELY_SCORE = 0.50

    /** A confirmed best match must lead the runner-up by this much to count as unique. */
    private const val UNIQUE_MARGIN = 0.05

    /** Ranked matches for [missing], best first; rejected candidates are not returned. Deterministic. */
    fun rank(
        missing: MediaFingerprint,
        candidates: List<MediaFingerprint>,
        minScore: Double = MIN_SCORE,
    ): List<RelinkMatch> =
        candidates.mapNotNull { score(missing, it) }
            .filter { it.score >= minScore }
            .sortedWith(
                compareByDescending<RelinkMatch> { it.score }
                    .thenByDescending { it.nameSimilarity }
                    .thenBy { it.candidate.uri }
                    .thenBy { it.candidate.displayName },
            )

    /**
     * Candidates whose content must still be hashed to be judged: size equal (or
     * unknown on either side) and no comparable hash yet. Reading these, not the
     * whole folder, is what keeps a big relink cheap.
     */
    fun needsHash(missing: MediaFingerprint, candidates: List<MediaFingerprint>): List<MediaFingerprint> =
        candidates.filter { c ->
            val sizeOk = missing.sizeBytes < 0 || c.sizeBytes < 0 || missing.sizeBytes == c.sizeBytes
            sizeOk && missing.hasHash && !missing.hashComparableWith(c)
        }

    fun plan(
        missing: Map<SourceId, MediaFingerprint>,
        candidates: List<MediaFingerprint>,
    ): RelinkPlan {
        val all = LinkedHashMap<SourceId, List<RelinkMatch>>()
        for ((id, fp) in missing) all[id] = rank(fp, candidates)

        val claims = LinkedHashMap<String, MutableList<SourceId>>()
        for ((id, ms) in all) {
            val best = ms.firstOrNull() ?: continue
            if (best.confidence != RelinkConfidence.POSSIBLE) claims.getOrPut(best.candidate.uri) { ArrayList() } += id
        }
        val conflicts = claims.filterValues { it.size > 1 }
        val unique = LinkedHashMap<SourceId, RelinkMatch>()
        for ((id, ms) in all) {
            val best = ms.firstOrNull() ?: continue
            if (best.confidence != RelinkConfidence.CONFIRMED) continue
            if (best.candidate.uri in conflicts) continue
            val runnerUp = ms.getOrNull(1)
            if (runnerUp != null && best.score - runnerUp.score < UNIQUE_MARGIN) continue
            unique[id] = best
        }
        return RelinkPlan(all, unique, conflicts)
    }

    // ---- scoring ----

    private fun score(missing: MediaFingerprint, c: MediaFingerprint): RelinkMatch? {
        val sizeKnown = missing.sizeBytes >= 0 && c.sizeBytes >= 0
        if (sizeKnown && missing.sizeBytes != c.sizeBytes) return null
        val hashComparable = missing.hashComparableWith(c)
        if (hashComparable && missing.sampleHash != c.sampleHash) return null

        val name = nameSimilarity(missing.displayName, c.displayName)
        val durationMatch = missing.durationMs >= 0 && c.durationMs >= 0 &&
            Math.abs(missing.durationMs - c.durationMs) <= MediaVerdict.durationToleranceMs(missing.durationMs)
        val mtimeMatch = missing.modifiedAtMs >= 0 && c.modifiedAtMs >= 0 && missing.modifiedAtMs == c.modifiedAtMs

        return when {
            hashComparable ->
                RelinkMatch(c, 0.90 + 0.10 * name, RelinkConfidence.CONFIRMED, name, needsHash = false)
            sizeKnown -> {
                val s = 0.30 + 0.30 * name + (if (durationMatch) 0.10 else 0.0) + (if (mtimeMatch) 0.05 else 0.0)
                RelinkMatch(c, s, if (s >= LIKELY_SCORE) RelinkConfidence.LIKELY else RelinkConfidence.POSSIBLE, name, needsHash = true)
            }
            else -> {
                val s = 0.40 * name + (if (durationMatch) 0.10 else 0.0)
                RelinkMatch(c, s, RelinkConfidence.POSSIBLE, name, needsHash = true)
            }
        }
    }

    /**
     * 0..1: case/punctuation-insensitive; extension ignored for the stem but a
     * differing extension costs 10 %; containment ("IMG_0001" in "IMG_0001
     * copy") counts at least 0.8; otherwise Levenshtein similarity of the stems.
     */
    fun nameSimilarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val (sa, ea) = split(a)
        val (sb, eb) = split(b)
        val na = normalize(sa)
        val nb = normalize(sb)
        if (na.isEmpty() || nb.isEmpty()) return 0.0
        var sim = if (na == nb) 1.0 else {
            val lev = 1.0 - levenshtein(na, nb).toDouble() / maxOf(na.length, nb.length)
            val contained = (na.contains(nb) || nb.contains(na)) && minOf(na.length, nb.length) >= 3
            if (contained) maxOf(lev, 0.8) else lev
        }
        if (ea.isNotEmpty() && eb.isNotEmpty() && ea != eb) sim *= 0.9
        return sim.coerceIn(0.0, 1.0)
    }

    private fun split(name: String): Pair<String, String> {
        val dot = name.lastIndexOf('.')
        return if (dot > 0 && dot < name.length - 1) name.substring(0, dot) to name.substring(dot + 1).lowercase() else name to ""
    }

    private fun normalize(s: String): String =
        buildString { for (ch in s.lowercase()) if (ch.isLetterOrDigit()) append(ch) }

    private fun levenshtein(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            val t = prev; prev = cur; cur = t
        }
        return prev[b.length]
    }
}
