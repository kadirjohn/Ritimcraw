package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.grade2.ClipGradeV2
import com.ritim.ritimcraw.data.grade2.FilmSpec
import com.ritim.ritimcraw.data.grade2.FilmSpecRead
import com.ritim.ritimcraw.data.grade2.FilmSpecWire
import com.ritim.ritimcraw.data.grade2.GradeNodeV2
import com.ritim.ritimcraw.data.grade2.GradeV2Fiber
import com.ritim.ritimcraw.data.grade2.OutputTransformV2
import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.project2.JsonValue.Arr
import com.ritim.ritimcraw.data.project2.JsonValue.Bool
import com.ritim.ritimcraw.data.project2.JsonValue.Num
import com.ritim.ritimcraw.data.project2.JsonValue.Obj
import com.ritim.ritimcraw.data.project2.JsonValues
import com.ritim.ritimcraw.engine.GradeV2Usage
import com.ritim.ritimcraw.engine.NodeChainWire

/**
 * The compare switches (WP 5.2). PREVIEW ONLY: the export always renders clip AND project grades
 * (docs/PROJECT_GRADE.md §Bypass). Saved with the project; toggling them is not an undo step.
 */
data class ProjectGradeBypass(
    /** All clip grades off (the clips render with their neutral develop). */
    val clips: Boolean = false,
    /** The project grade off. */
    val project: Boolean = false,
)

/**
 * The optional project-wide grade (WP 5.2, plan D4): a node graph applied AFTER the composite, in the
 * working space (DWG/DI), followed by the timeline's ONE output transform.
 */
data class ProjectGrade(
    /** The node chain — the same node type as the clip editor's. */
    val nodes: List<GradeNodeV2> = emptyList(),
    /** The project's single output transform; null = inherit the clips' (docs/PROJECT_GRADE.md §Output). */
    val output: OutputTransformV2? = null,
    val bypass: ProjectGradeBypass = ProjectGradeBypass(),
    /**
     * WP 6.5: the PROJECT film (docs/FILM_STAGE.md) — after the project nodes, before the ONE output; null =
     * none. D5: skipped on every clip that has its own film (the project nodes still apply there).
     */
    val film: FilmSpec? = null,
) {
    /** The nodes that actually change pixels (GradeV2Usage's trimming: neutral / disabled nodes dropped). */
    val activeNodes: List<GradeNodeV2>
        get() = GradeV2Usage.activeNodes(ClipGradeV2(nodes = nodes))

    /**
     * True when the export runs the project stage: a live node or an explicit output. False = the timeline
     * exports exactly like before WP 5.2 (each clip's own output, byte-identical).
     */
    val engaged: Boolean get() = activeNodes.isNotEmpty() || output != null || film?.active == true

    /** The look part only (what [TimelineEdit.SetProjectGrade] replaces; the bypass is kept). */
    fun look(): ProjectGrade = copy(bypass = ProjectGradeBypass())

    companion object {
        const val SCHEMA_VERSION = 1
        val NONE = ProjectGrade()
    }
}

/** What a project's `projectGrade` value reads as. */
sealed interface ProjectGradeRead {
    data object Absent : ProjectGradeRead
    data class Typed(val grade: ProjectGrade, val unsupported: List<String> = emptyList()) : ProjectGradeRead

    /** Damaged or newer: kept verbatim, never rewritten, not rendered (reported). */
    data class Unreadable(val raw: JsonValue, val reason: String, val newer: Boolean) : ProjectGradeRead
}

/**
 * The wire of the timeline section's `projectGrade` member (D16 writer, D17 tolerance):
 *
 *   { "v": 1, "nodes": [ <v2 node records> ], "output"?: <v2 output record>,
 *     "bypass"?: { "clips": true, "project": false } }
 *
 * Node and output records are the v2 grade schema's own (GradeV2Fiber). `output` absent = inherit;
 * `bypass` absent = both off. Unknown members are carried over on every rewrite. An all-default value
 * encodes as NULL (no member) so a project that never had a project grade stays byte-identical.
 */
object ProjectGradeWire {

    private val KNOWN = setOf("v", "nodes", "output", "bypass", "film")

    fun read(v: JsonValue?): ProjectGradeRead {
        if (v == null || v == JsonValue.Null) return ProjectGradeRead.Absent
        val o = v as? Obj ?: return ProjectGradeRead.Unreadable(v, "the project grade is not an object", false)
        val ver = (o["v"] as? Num)?.asLong() ?: return ProjectGradeRead.Unreadable(v, "the project grade has no numeric v", false)
        if (ver > ProjectGrade.SCHEMA_VERSION) {
            return ProjectGradeRead.Unreadable(v, "project grade schema $ver is newer than ${ProjectGrade.SCHEMA_VERSION}", true)
        }
        val nodesV = o["nodes"]
        if (nodesV != null && nodesV != JsonValue.Null && nodesV !is Arr) {
            return ProjectGradeRead.Unreadable(v, "the project grade's 'nodes' is not an array", false)
        }
        val outV = o["output"]
        if (outV != null && outV != JsonValue.Null && outV !is Obj) {
            return ProjectGradeRead.Unreadable(v, "the project grade's 'output' is not an object", false)
        }
        val carrier = LinkedHashMap<String, JsonValue>()
        carrier["v2"] = Num.of(ClipGradeV2.SCHEMA_VERSION)
        if (nodesV is Arr) carrier["nodes"] = nodesV
        if (outV is Obj) carrier["output"] = outV
        @Suppress("UNCHECKED_CAST")
        val parsed = ClipGradeV2.parse(TimelineWire.toLegacy(Obj(carrier)) as Map<String, Any?>)
        val b = o["bypass"] as? Obj
        val unsupported = o.fields.keys.filter { it !in KNOWN }.map { "'$it'" }.toMutableList()
        val film = when (val fr = FilmSpecWire.read(o["film"])) {
            is FilmSpecRead.Typed -> fr.spec
            is FilmSpecRead.Unreadable -> { unsupported += "'film' (${fr.reason})"; null }
            FilmSpecRead.Absent -> null
        }
        return ProjectGradeRead.Typed(
            ProjectGrade(
                nodes = parsed.nodes,
                output = if (outV is Obj) parsed.output else null,
                bypass = ProjectGradeBypass(
                    clips = (b?.get("clips") as? Bool)?.value ?: false,
                    project = (b?.get("project") as? Bool)?.value ?: false,
                ),
                film = film,
            ),
            unsupported,
        )
    }

    /** [g] as the `projectGrade` value; unknown members of [previous] are kept. Null = nothing to write. */
    fun encode(g: ProjectGrade, previous: JsonValue? = null): JsonValue? {
        val prev = previous as? Obj
        val extras = prev?.fields?.filterKeys { it !in KNOWN }.orEmpty()
        val filmMember = FilmSpecWire.member(g.film, prev?.get("film"))
        if (g == ProjectGrade.NONE && extras.isEmpty() && filmMember == null) return null
        val rec = JsonValues.parse(
            GradeV2Fiber.render(ClipGradeV2(nodes = g.nodes, output = g.output ?: OutputTransformV2())),
        ) as Obj
        val f = LinkedHashMap<String, JsonValue>()
        f["v"] = Num.of(ProjectGrade.SCHEMA_VERSION)
        f["nodes"] = rec["nodes"] ?: Arr(emptyList())
        if (g.output != null) f["output"] = rec["output"]!!
        if (g.bypass != ProjectGradeBypass()) {
            f["bypass"] = Obj(linkedMapOf("clips" to Bool(g.bypass.clips), "project" to Bool(g.bypass.project)))
        }
        if (filmMember != null) f["film"] = filmMember
        for ((k, x) in extras) f.putIfAbsent(k, x)
        return Obj(f)
    }
}

/**
 * The project stage as the export runs it (WP 5.2). Built by [ProjectGrades.renderPlan]; null there = the
 * project stage does not run (no grade / not engaged / unreadable) and every clip keeps its own output.
 */
data class ProjectStagePlan(
    /** The project's live nodes (missing node LUTs already bypassed). */
    val nodes: List<GradeNodeV2>,
    /** The ONE output transform of the timeline. */
    val output: OutputTransformV2,
    val outputOrigin: OutputOrigin,
    /** NodeChainWire of [nodes] + [output]; null = no nodes and the legacy (Rec.709) output. */
    val chainWire: FloatArray?,
    /** Stage-log lines worth telling (mixed clip outputs, a chain that could not be encoded, ...). */
    val notes: List<String> = emptyList(),
    /**
     * WP 6.5: the project film (active only; null = none). Applied per clip unless the clip has its own
     * film ([skipsProjectFilm], D5); a frame a film ran on gets the display-encode output.
     */
    val film: FilmSpec? = null,
) {
    /** D5: the per-clip "skip the project film" flag (the clip's own film wins). */
    fun skipsProjectFilm(clipFilm: FilmSpec?): Boolean = film != null && clipFilm?.active == true

    enum class OutputOrigin { PROJECT, CLIPS, CLIPS_MAJORITY, DEFAULT }
}

/** WP 5.2 — pure rules over the project grade (docs/PROJECT_GRADE.md). */
object ProjectGrades {

    fun read(project: TimelineProject): ProjectGradeRead = ProjectGradeWire.read(project.projectGrade)

    /** The typed grade, or [ProjectGrade.NONE] for absent / unreadable values. */
    fun gradeOf(project: TimelineProject): ProjectGrade =
        (read(project) as? ProjectGradeRead.Typed)?.grade ?: ProjectGrade.NONE

    /** True when the value cannot be edited (unreadable / newer schema): edits are refused. */
    fun readOnly(project: TimelineProject): Boolean = read(project) is ProjectGradeRead.Unreadable

    /**
     * The output a project with no explicit output inherits: the output of the clips' grades. All equal →
     * that one; different → the one covering the most frames (ties: the earliest), reported; none → the
     * legacy default. [clipOutputs] = (output, frames) per video clip in timeline order.
     */
    fun inheritedOutput(clipOutputs: List<Pair<OutputTransformV2, Int>>): Pair<OutputTransformV2, ProjectStagePlan.OutputOrigin> {
        if (clipOutputs.isEmpty()) return OutputTransformV2() to ProjectStagePlan.OutputOrigin.DEFAULT
        val keys = clipOutputs.map { renderKey(it.first) }
        if (keys.distinct().size == 1) return clipOutputs.first().first to ProjectStagePlan.OutputOrigin.CLIPS
        val frames = LinkedHashMap<String, Int>()
        clipOutputs.forEachIndexed { i, (_, n) -> frames[keys[i]] = (frames[keys[i]] ?: 0) + n }
        val best = frames.entries.maxByOrNull { it.value }!!.key // LinkedHashMap + maxBy keeps the first on ties
        return clipOutputs[keys.indexOf(best)].first to ProjectStagePlan.OutputOrigin.CLIPS_MAJORITY
    }

    /** Two outputs render alike when their render-relevant fields agree (legacy = the Rec.709 tail only). */
    private fun renderKey(o: OutputTransformV2): String =
        if (o.mode == OutputTransformV2.MODE_OPENDRT) "drt:${o.opendrt}" else "legacy"

    /**
     * The export's project stage for [project], or null when it does not run. [clipOutputs]: see
     * [inheritedOutput]. [lutExists] bypasses project node LUTs whose files are missing (the clip rule).
     */
    fun renderPlan(
        project: TimelineProject,
        clipOutputs: () -> List<Pair<OutputTransformV2, Int>>,
        lutExists: (String) -> Boolean = { true },
        /**
         * WP 5.9 (docs/HDR_DELIVERY.md): an HDR delivery always runs the stage (its output must be the
         * delivery's) — a missing / not-engaged grade then gives an empty-node plan whose output is the
         * inherited one; an unreadable grade renders without its nodes.
         */
        force: Boolean = false,
    ): ProjectStagePlan? {
        val g = (read(project) as? ProjectGradeRead.Typed)?.grade
            ?: if (force) ProjectGrade.NONE else return null
        if (!g.engaged && !force) return null
        val notes = ArrayList<String>()
        val nodes = g.activeNodes.map { n ->
            val id = n.lutId
            if (id != null && !lutExists(id)) {
                notes += "project grade: LUT '$id' is missing — bypassed"
                n.copy(lutId = null)
            } else n
        }
        val (output, origin) = if (g.output != null) {
            g.output to ProjectStagePlan.OutputOrigin.PROJECT
        } else {
            inheritedOutput(clipOutputs())
        }
        if (origin == ProjectStagePlan.OutputOrigin.CLIPS_MAJORITY) {
            notes += "project grade: the clips use different output transforms — the project renders ONE: " +
                "${output.mode} (most frames); set the project output to choose"
        }
        if (g.output?.mode == OutputTransformV2.MODE_LEGACY &&
            (g.output.legacy.lutId != null || g.output.legacy.tonemap != 0)
        ) {
            notes += "project grade: the legacy output's tonemap/LUT are not rendered at project level " +
                "(Rec.709 display encode only) — put a look LUT on a project node"
        }
        val film = g.film?.takeIf { it.active }
        if (film != null && output.mode == OutputTransformV2.MODE_OPENDRT) {
            notes += "project film: the print is display-referred — the output is a display encode only " +
                "(the OpenDRT output is not applied, no second tonemap)"
        }
        val live = GradeV2Usage.activeNodes(ClipGradeV2(nodes = nodes))
        val wire: FloatArray? = if (live.isEmpty() && output.mode != OutputTransformV2.MODE_OPENDRT) {
            null
        } else {
            try {
                NodeChainWire.encode(ClipGradeV2(nodes = live, output = output), live)
            } catch (e: IllegalStateException) {
                notes += "project grade: the node chain could not be encoded (${e.message}) — rendered without it"
                if (output.mode == OutputTransformV2.MODE_OPENDRT) {
                    NodeChainWire.encode(ClipGradeV2(output = output), emptyList())
                } else null
            }
        }
        return ProjectStagePlan(live, output, origin, wire, notes, film)
    }

    /** A clip grade without its output transform (the working-frame render of the project stage). */
    fun withoutOutput(grade: ClipGradeV2): ClipGradeV2 =
        if (grade.output.mode == OutputTransformV2.MODE_LEGACY) grade
        else grade.copy(output = grade.output.copy(mode = OutputTransformV2.MODE_LEGACY))
}
