package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.grade2.ClipGradeLibraryCompare
import com.ritim.ritimcraw.data.grade2.ClipGradeSnapshot
import com.ritim.ritimcraw.data.grade2.ClipGradeV2
import com.ritim.ritimcraw.data.grade2.FilmSpecRead
import com.ritim.ritimcraw.data.grade2.FilmSpecWire
import com.ritim.ritimcraw.data.grade2.GradeNodeV2
import com.ritim.ritimcraw.data.grade2.GradeV2Fiber
import com.ritim.ritimcraw.data.grade2.LibraryGrade
import com.ritim.ritimcraw.data.grade2.LibraryMatch
import com.ritim.ritimcraw.data.grade2.toGradeKLenient
import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.project2.JsonValue.Arr
import com.ritim.ritimcraw.data.project2.JsonValue.Num
import com.ritim.ritimcraw.data.project2.JsonValue.Obj
import com.ritim.ritimcraw.data.project2.JsonValue.Str
import com.ritim.ritimcraw.data.project2.JsonValues

/**
 * The library a clip snapshot is copied from: GradeStore + LutStore in the app
 * (AppNav), a map in tests. Pure seam — no Android.
 */
interface GradeLibrary {
    /** The source's CURRENT library grade (the neutral grade when it has none). */
    fun gradeFor(sourceId: String): LibraryGrade

    /** False = the LUT's file is gone (reported at open, bypassed at render). */
    fun lutExists(lutId: String): Boolean = true

    companion object {
        /** Every source neutral, every LUT present. */
        val NEUTRAL: GradeLibrary = of({ LibraryGrade(ClipGradeSnapshot.NEUTRAL_GRADE) })

        fun of(gradeFor: (String) -> LibraryGrade, lutExists: (String) -> Boolean = { true }): GradeLibrary =
            object : GradeLibrary {
                override fun gradeFor(sourceId: String): LibraryGrade = gradeFor(sourceId)
                override fun lutExists(lutId: String): Boolean = lutExists(lutId)
            }
    }
}

/** What a clip's `grade` field holds, read through [ClipGradeSnapshotWire.read]. */
sealed interface ClipGradeRead {
    /** No grade (a pre-5.1 clip, a clip added since the last save, a still/audio/text clip). */
    data object Absent : ClipGradeRead

    /**
     * A snapshot this build reads. [unsupported] lists the parts it keeps but does
     * not render (unknown record fields, node entries it cannot read, unknown node
     * fields) — empty for every grade this build wrote itself.
     */
    data class Typed(val snapshot: ClipGradeSnapshot, val unsupported: List<String> = emptyList()) : ClipGradeRead

    /**
     * A value this build cannot interpret ([newer] = written by a newer schema).
     * It is never rewritten by a read or a save (the raw tree stays on the clip);
     * the export renders the source's library grade instead and says so.
     */
    data class Unreadable(val raw: JsonValue, val reason: String, val newer: Boolean) : ClipGradeRead
}

/**
 * The wire of a clip snapshot (docs/CLIP_GRADE_SNAPSHOT.md §Wire). The value is
 * the v2 grade record itself ([GradeV2Fiber.render], `v2` marker first) plus ONE
 * extra member, `snapshot`, holding the snapshot's own facts:
 *
 *   { "v2": 2, "develop": {...}, "legacy": {...}, "nodes": [...], "output": {...},
 *     "transform": {...},
 *     "snapshot": { "v": 1, "rev": "v2:<16 hex>", "takenAt": <ms>, "legacyRenderer"?: 1 } }
 *
 * So the value stays a valid grade record for every reader of the v2 schema, the
 * clip keeps its numbers' source text (the timeline section stores the tree
 * verbatim) and a build that knows nothing of snapshots still round-trips it.
 * Unknown members (top level and inside `snapshot`) are carried over on every
 * rewrite of the value (plan D17).
 */
object ClipGradeSnapshotWire {

    const val META = "snapshot"

    /** WP 6.5: the clip film member (data/grade2/FilmSpec.kt). */
    const val FILM = "film"

    private val META_KEYS = setOf("v", "rev", "takenAt", "legacyRenderer")
    private val RECORD_KEYS = setOf("v2", "develop", "legacy", "nodes", "output", "transform", "inputProfile")
    private val OBJECT_GROUPS = listOf("develop", "legacy", "output", "transform")

    /** Every member a node record of this build can carry (derived from the renderer itself). */
    private val KNOWN_NODE_KEYS: Set<String> by lazy {
        val full = ClipGradeV2(nodes = listOf(GradeNodeV2(lutId = "l", name = "n")))
        val rec = JsonValues.parse(GradeV2Fiber.render(full)) as Obj
        ((rec["nodes"] as Arr).items[0] as Obj).fields.keys
    }

    /** Reads a clip's `grade` value. Never throws. */
    fun read(v: JsonValue?): ClipGradeRead {
        if (v == null || v == JsonValue.Null) return ClipGradeRead.Absent
        val o = v as? Obj ?: return ClipGradeRead.Unreadable(v, "the grade is not an object", newer = false)
        val marker = (o["v2"] as? Num)?.asLong()
            ?: return ClipGradeRead.Unreadable(v, "the grade has no numeric v2 marker", newer = false)
        if (marker > ClipGradeV2.SCHEMA_VERSION) {
            return ClipGradeRead.Unreadable(v, "grade schema $marker is newer than ${ClipGradeV2.SCHEMA_VERSION}", newer = true)
        }
        if (marker < ClipGradeV2.SCHEMA_VERSION) {
            return ClipGradeRead.Unreadable(v, "grade schema $marker is not a v2 record", newer = false)
        }
        for (g in OBJECT_GROUPS) {
            val x = o[g] ?: continue
            if (x !is Obj) return ClipGradeRead.Unreadable(v, "the grade's '$g' group is not an object", newer = false)
        }
        val nodesV = o["nodes"]
        if (nodesV != null && nodesV !is Arr) {
            return ClipGradeRead.Unreadable(v, "the grade's 'nodes' is not an array", newer = false)
        }

        var schema = ClipGradeSnapshot.SCHEMA_VERSION
        var rev: String? = null
        var takenAt: Long? = null
        var legacy: Int? = null
        when (val meta = o[META]) {
            null, JsonValue.Null -> {
                // A bare record (no wrapper): readable, revision unknown.
            }
            is Obj -> {
                val sv = (meta["v"] as? Num)?.asLong()
                if (sv != null && sv > ClipGradeSnapshot.SCHEMA_VERSION) {
                    return ClipGradeRead.Unreadable(v, "snapshot schema $sv is newer than ${ClipGradeSnapshot.SCHEMA_VERSION}", newer = true)
                }
                if (sv != null) schema = sv.toInt()
                rev = (meta["rev"] as? Str)?.value
                takenAt = (meta["takenAt"] as? Num)?.asLong()
                val lr = (meta["legacyRenderer"] as? Num)?.asLong()
                if (lr != null) {
                    if (lr != ClipGradeSnapshot.LEGACY_RENDERER_FLAT_GRADEK.toLong()) {
                        return ClipGradeRead.Unreadable(v, "legacy renderer $lr is unknown to this build", newer = lr > 1)
                    }
                    legacy = lr.toInt()
                }
            }
            else -> return ClipGradeRead.Unreadable(v, "the grade's 'snapshot' member is not an object", newer = false)
        }

        @Suppress("UNCHECKED_CAST")
        val parsedGrade = ClipGradeV2.parse(TimelineWire.toLegacy(o) as Map<String, Any?>)
        val grade = if (o["inputProfile"] != null) parsedGrade.copy(inputProfile = o["inputProfile"]) else parsedGrade

        val unsupported = ArrayList<String>()
        for (k in o.fields.keys) if (k !in RECORD_KEYS && k != META && k != FILM) unsupported += "'$k'"
        val film = when (val fr = FilmSpecWire.read(o[FILM])) {
            is FilmSpecRead.Typed -> fr.spec
            is FilmSpecRead.Unreadable -> { unsupported += "'film' (${fr.reason})"; null }
            FilmSpecRead.Absent -> null
        }
        (nodesV as? Arr)?.items?.forEachIndexed { i, n ->
            val no = n as? Obj
            if (no == null) {
                unsupported += "node ${i + 1} (not a node record)"
            } else {
                val extra = no.fields.keys.filter { it !in KNOWN_NODE_KEYS }
                if (extra.isNotEmpty()) unsupported += "node ${i + 1} fields ${extra.joinToString()}"
            }
        }
        return ClipGradeRead.Typed(
            ClipGradeSnapshot(
                grade = grade,
                schemaVersion = schema,
                sourceGradeRevision = rev,
                takenAtMs = takenAt,
                legacyRenderer = legacy,
                film = film,
            ),
            unsupported,
        )
    }

    /**
     * [s] as a clip `grade` value. Unknown members of [previous] (top level and
     * inside `snapshot`) are carried over; the members this build writes always
     * come from [s].
     */
    fun encode(s: ClipGradeSnapshot, previous: JsonValue? = null): JsonValue {
        val rec = JsonValues.parse(GradeV2Fiber.render(s.grade)) as Obj
        val f = LinkedHashMap(rec.fields)
        val prev = previous as? Obj
        val meta = LinkedHashMap<String, JsonValue>()
        meta["v"] = Num.of(s.schemaVersion)
        s.sourceGradeRevision?.let { meta["rev"] = Str(it) }
        s.takenAtMs?.let { meta["takenAt"] = Num.of(it) }
        s.legacyRenderer?.let { meta["legacyRenderer"] = Num.of(it) }
        (prev?.get(META) as? Obj)?.fields?.forEach { (k, x) -> if (k !in META_KEYS) meta.putIfAbsent(k, x) }
        f[META] = Obj(meta)
        FilmSpecWire.member(s.film, prev?.get(FILM))?.let { f[FILM] = it }
        prev?.fields?.forEach { (k, x) -> if (k !in RECORD_KEYS && k != META && k != FILM) f.putIfAbsent(k, x) }
        return Obj(f)
    }
}

/**
 * What the export renders for one clip (WP 5.1, D14): the full v2 grade, its
 * GradeK view (the develop parcel), and whether the pre-5.1 flat path applies.
 */
data class ClipRenderGrade(
    val grade: ClipGradeV2,
    val gradeK: GradeK,
    /** True = render the flat [gradeK] only (no node chain wire): a legacy-renderer snapshot. */
    val legacyRenderer: Boolean,
    val origin: Origin,
    /** Why the export did not use the clip's own snapshot (null for [Origin.SNAPSHOT]). */
    val note: String? = null,
    /** WP 6.5: the clip film of the snapshot (null = none; never taken from the library). */
    val film: com.ritim.ritimcraw.data.grade2.FilmSpec? = null,
) {
    enum class Origin {
        /** The clip's own snapshot. */
        SNAPSHOT,

        /** No snapshot yet (a clip added since the last save, an export queued before 5.1): the library grade, live. */
        LIBRARY_NO_SNAPSHOT,

        /** The clip's grade is unreadable (damaged / newer): the library grade, live; the value stays untouched. */
        LIBRARY_UNREADABLE_SNAPSHOT,

        /** A still without a grade: neutral (stills are not graded yet; 5.3). */
        NEUTRAL,
    }
}

/**
 * WP 5.1 — per-clip grade snapshots (docs/CLIP_GRADE_SNAPSHOT.md). Pure
 * functions over the timeline model; the app wires a [GradeLibrary].
 */
object ClipGradeSnapshots {

    /**
     * True for the clips that carry a grade snapshot: a VIDEO clip with a source,
     * on a video track. Audio halves of an A/V pair (same kind, audio track),
     * audio clips, text clips and stills (neutral by default) do not.
     */
    fun wantsSnapshot(project: TimelineProject, clip: TimelineClip): Boolean =
        clip.sourceId != null &&
            clip.kind == ClipKind.VIDEO &&
            project.track(clip.trackId)?.kind == TrackKind.VIDEO

    /** [ClipGradeSnapshotWire.read] of [clip]'s grade. */
    fun read(clip: TimelineClip): ClipGradeRead = ClipGradeSnapshotWire.read(clip.grade)

    /** The snapshot value of [sourceId]'s current library grade (the add-time copy). */
    fun snapshotValue(sourceId: String, library: GradeLibrary, nowMs: Long): JsonValue =
        ClipGradeSnapshotWire.encode(ClipGradeSnapshot.of(library.gradeFor(sourceId), nowMs))

    /**
     * [project] with every clip that [wantsSnapshot] and has NO grade given its
     * source's library grade. The same instance when nothing changes (so a
     * second pass is a no-op: idempotent). Clips with any grade value —
     * readable or not — are never touched.
     */
    fun attachMissing(project: TimelineProject, library: GradeLibrary, nowMs: Long): TimelineProject {
        var changed = false
        val clips = project.clips.map { c ->
            if (c.grade == null && wantsSnapshot(project, c)) {
                changed = true
                c.copy(grade = snapshotValue(c.sourceId!!, library, nowMs))
            } else {
                c
            }
        }
        return if (changed) project.copy(clips = clips) else project
    }

    /**
     * The D14 open-time migration, run on a decoded section (after
     * [TimelineWire.decodeSection], before anything edits it): clips without a
     * grade take their source's FULL library grade ([attachMissing]), and the
     * report gains the snapshot findings ([inspect]) plus one summary line.
     * One-shot and idempotent by construction (only absent grades are filled;
     * the next save makes it permanent). A protected section (read-only) is
     * never changed — only reported.
     */
    fun migrate(decoded: TimelineDecoded, library: GradeLibrary, nowMs: Long): TimelineDecoded {
        val before = decoded.project
        val after = if (decoded.readOnly != null) before else attachMissing(before, library, nowMs)
        val issues = ArrayList(decoded.issues)
        if (after !== before) {
            val migrated = after.clips.zip(before.clips).filter { (a, b) -> a.grade != null && b.grade == null }
            val legacy = migrated.count { (a, _) -> (read(a) as? ClipGradeRead.Typed)?.snapshot?.legacyRenderer != null }
            issues += TimelineIssue(
                TimelineIssueCode.GRADE_SNAPSHOT_MIGRATED, null,
                "${migrated.size} clip(s) took their source's full library grade as their own snapshot (D14)" +
                    if (legacy > 0) "; $legacy use the legacy renderer" else "",
            )
        }
        issues += inspect(after, library)
        return decoded.copy(project = after, issues = issues)
    }

    /** The snapshot findings of [project]: unreadable grades, missing LUTs, parts this build does not render. */
    fun inspect(project: TimelineProject, library: GradeLibrary): List<TimelineIssue> {
        val out = ArrayList<TimelineIssue>()
        for (c in project.clips) {
            when (val r = read(c)) {
                ClipGradeRead.Absent -> Unit
                is ClipGradeRead.Unreadable -> out += TimelineIssue(
                    TimelineIssueCode.GRADE_UNREADABLE, c.id,
                    "clip '${c.id}': ${r.reason}; kept untouched, the export uses the source's library grade",
                )
                is ClipGradeRead.Typed -> {
                    if (r.unsupported.isNotEmpty()) {
                        out += TimelineIssue(
                            TimelineIssueCode.GRADE_PART_UNSUPPORTED, c.id,
                            "clip '${c.id}': ${r.unsupported.joinToString()} kept but not rendered by this build",
                        )
                    }
                    for (id in missingLuts(r.snapshot.grade, library)) {
                        out += TimelineIssue(
                            TimelineIssueCode.GRADE_LUT_MISSING, c.id,
                            "clip '${c.id}': LUT '$id' is missing; it is bypassed at render",
                        )
                    }
                }
            }
        }
        return out
    }

    /** The LUT ids [grade] references whose file is missing (output LUT first, then node LUTs in chain order). */
    fun missingLuts(grade: ClipGradeV2, library: GradeLibrary): List<String> {
        val out = LinkedHashSet<String>()
        grade.output.legacy.lutId?.takeIf { it.isNotBlank() && !library.lutExists(it) }?.let { out += it }
        for (n in grade.nodes) {
            val id = n.lutId ?: continue
            if (n.lutMix > NODE_LUT_MIX_GATE && id.isNotBlank() && !library.lutExists(id)) out += id
        }
        return out.toList()
    }

    /** [grade] with every node LUT whose file is missing removed (that node's LUT leg is bypassed; its other knobs stay). */
    fun withoutMissingNodeLuts(grade: ClipGradeV2, library: GradeLibrary): ClipGradeV2 {
        if (grade.nodes.none { it.lutId != null && !library.lutExists(it.lutId) }) return grade
        return grade.copy(nodes = grade.nodes.map { n -> if (n.lutId != null && !library.lutExists(n.lutId)) n.copy(lutId = null) else n })
    }

    /** How [clip]'s snapshot stands against its source's current library grade; null when it has no readable snapshot. */
    fun libraryMatch(clip: TimelineClip, library: GradeLibrary): LibraryMatch? {
        val s = (read(clip) as? ClipGradeRead.Typed)?.snapshot ?: return null
        val sourceId = clip.sourceId ?: return null
        return ClipGradeLibraryCompare.match(s, library.gradeFor(sourceId))
    }

    /** "library'den farklı" for [clip] (false when it has no readable snapshot). */
    fun differsFromLibrary(clip: TimelineClip, library: GradeLibrary): Boolean =
        libraryMatch(clip, library).let { it != null && it != LibraryMatch.SAME }

    /**
     * The "Library rengini yeniden al" transaction for [clipIds]: the library
     * grades are resolved NOW (so redo re-applies exactly the same values) and
     * stamped [nowMs]. Clips that do not carry snapshots are ignored.
     */
    fun refreshEdit(
        project: TimelineProject,
        clipIds: Collection<String>,
        library: GradeLibrary,
        nowMs: Long,
    ): TimelineEdit {
        val grades = LinkedHashMap<String, LibraryGrade>()
        for (id in clipIds) {
            val c = project.clip(id) ?: continue
            if (!wantsSnapshot(project, c)) continue
            val s = c.sourceId!!
            if (s !in grades) grades[s] = library.gradeFor(s)
        }
        return TimelineEdit.RefreshGradeFromLibrary(clipIds.toList(), grades, nowMs)
    }

    /**
     * What the export renders for [clip] (D14): its snapshot; with no snapshot
     * (a clip added since the last save, a job queued before 5.1) or an
     * unreadable one, the source's library grade, live. Node LUTs whose files
     * are missing are bypassed ([withoutMissingNodeLuts]).
     */
    fun renderGrade(clip: TimelineClip, library: GradeLibrary): ClipRenderGrade {
        val sourceId = clip.sourceId
        val r = read(clip)
        val base: ClipRenderGrade = when {
            r is ClipGradeRead.Typed -> ClipRenderGrade(
                r.snapshot.grade, GRADE_K_PLACEHOLDER, r.snapshot.legacyRenderer != null, ClipRenderGrade.Origin.SNAPSHOT,
                film = r.snapshot.film,
            )
            clip.kind == ClipKind.IMAGE || sourceId == null -> ClipRenderGrade(
                ClipGradeSnapshot.NEUTRAL_GRADE, GRADE_K_PLACEHOLDER, false, ClipRenderGrade.Origin.NEUTRAL,
            )
            else -> {
                val lib = library.gradeFor(sourceId)
                if (r is ClipGradeRead.Unreadable) {
                    ClipRenderGrade(
                        lib.grade, GRADE_K_PLACEHOLDER, lib.legacyRenderer != null,
                        ClipRenderGrade.Origin.LIBRARY_UNREADABLE_SNAPSHOT, r.reason,
                    )
                } else {
                    ClipRenderGrade(
                        lib.grade, GRADE_K_PLACEHOLDER, lib.legacyRenderer != null,
                        ClipRenderGrade.Origin.LIBRARY_NO_SNAPSHOT, "the clip has no snapshot yet",
                    )
                }
            }
        }
        val g = withoutMissingNodeLuts(base.grade, library)
        return base.copy(grade = g, gradeK = g.toGradeKLenient())
    }

    /**
     * [inner] with the snapshot rules at its boundary: [TimelineStore.load]
     * runs the D14 [migrate] (the report included), [TimelineStore.save]
     * freezes the clips added since the last save ([attachMissing]) — the
     * latest moment a clip added through a path without a library seam takes
     * its copy. [library] and [clock] are read per call (the library is live).
     */
    fun store(inner: TimelineStore, library: () -> GradeLibrary, clock: () -> Long = System::currentTimeMillis): TimelineStore =
        TimelineStore(
            object : TimelineStore.Backend {
                override fun loadResult(): TimelineDecoded = migrate(inner.loadResult(), library(), clock())
                override fun save(project: TimelineProject): Boolean =
                    inner.save(attachMissing(project, library(), clock()))
            },
        )

    /** rawedit's node LUT gate (NodeChainWire: lutId != null AND lutMix > 0.0001). */
    private const val NODE_LUT_MIX_GATE = 0.0001f

    private val GRADE_K_PLACEHOLDER = GradeK()
}
