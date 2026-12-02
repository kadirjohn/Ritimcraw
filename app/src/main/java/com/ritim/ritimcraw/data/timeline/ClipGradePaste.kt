package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.audio.AudioProject
import com.ritim.ritimcraw.data.audio.AudioTrackOps
import com.ritim.ritimcraw.data.grade2.ClipGradeSnapshot
import com.ritim.ritimcraw.data.grade2.ClipGradeV2
import com.ritim.ritimcraw.data.grade2.DevelopV2
import com.ritim.ritimcraw.data.grade2.NodeListOps
import com.ritim.ritimcraw.data.grade2.toClipGradeV2
import com.ritim.ritimcraw.data.grade2.toGradeKLenient
import com.ritim.ritimcraw.data.project2.JsonValue

/**
 * WP 5.6 (docs/COLOR_COPY_PASTE.md): what one "Rengi kopyala" carries and the pure
 * paste planner. The clipboard slot itself is `ui.editor.GradeClipboard` (app-wide:
 * copied in the library, pasted on the timeline, and back).
 */
enum class GradePasteScope {
    /** Light/colour: exposure + WB, the flat sliders, the node chain, the output (LUT / OpenDRT / tonemap), film. ON by default. */
    COLOR,

    /** Detail: noise reduction, chroma denoise, temporal NR, sharpness, detail. */
    DETAIL,

    /** Library-side geometry carried in the grade: crop, straighten, stabilization. */
    STAB,

    /** The timeline clip's Frame (WP 3.4 pan / zoom / rotate). */
    FRAME,

    /** The clip's sound row: level, pan, fades. */
    AUDIO,
    ;

    companion object {
        val DEFAULT: Set<GradePasteScope> = setOf(COLOR)
    }
}

/** The audio row values a copy carries (AUDIO scope). */
data class AudioCopy(val gainDb: Float, val pan: Float, val fadeInMs: Int, val fadeOutMs: Int)

/**
 * One copied grade.
 * [grade] the full v2 grade. [flatOnly] = only the flat GradeK part is known (an old-style
 * copy): a paste then keeps the target's node chain / output mode (GradeStore.putPreservingChain's rule).
 * [extraMembers] the grade value's members this build does not model (e.g. `film`) — they travel with COLOR.
 * [clipTransform] / [audio]: timeline-only facts (null when copied in the library).
 */
data class GradeCopy(
    val grade: ClipGradeV2,
    val flatOnly: Boolean = false,
    val extraMembers: Map<String, JsonValue> = emptyMap(),
    val clipTransform: JsonValue? = null,
    val audio: AudioCopy? = null,
) {
    /** The flat view (what the library editor's paste applies). */
    val gradeK: GradeK get() = grade.toGradeKLenient()

    companion object {
        /** A copy of a flat library grade (no node chain known). */
        fun flat(g: GradeK): GradeCopy = GradeCopy(g.toClipGradeV2(), flatOnly = true)
    }
}

object ClipGradePaste {

    private val RECORD_KEYS = setOf("v2", "develop", "legacy", "nodes", "output", "transform", "snapshot")

    /**
     * [clipId]'s colour as a copy (null = the clip carries no readable grade: not a graded
     * video clip, or an unreadable value). A clip with no snapshot yet copies its library grade.
     */
    fun copyOf(
        project: TimelineProject,
        clipId: String,
        library: GradeLibrary,
        audio: AudioProject?,
    ): GradeCopy? {
        val clip = project.clip(clipId) ?: return null
        if (!ClipGradeSnapshots.wantsSnapshot(project, clip)) return null
        val grade = when (val r = ClipGradeSnapshots.read(clip)) {
            is ClipGradeRead.Typed -> r.snapshot.grade
            ClipGradeRead.Absent -> library.gradeFor(clip.sourceId!!).grade
            is ClipGradeRead.Unreadable -> return null
        }
        val extras = (clip.grade as? JsonValue.Obj)?.fields?.filterKeys { it !in RECORD_KEYS }.orEmpty()
        val audioId = TimelineOps.linkedPartner(project, clipId)?.id
        val row = audioId?.let { audio?.clip(it) }
        return GradeCopy(
            grade = grade,
            extraMembers = extras,
            clipTransform = clip.transform,
            audio = row?.let { AudioCopy(it.gainDb, it.pan, it.fadeInMs, it.fadeOutMs) },
        )
    }

    /** The clips a "Tüm video kliplere" paste reaches: every graded video clip, timeline order. */
    fun allTargets(project: TimelineProject): List<String> =
        project.clips.filter { ClipGradeSnapshots.wantsSnapshot(project, it) }
            .sortedBy { it.timelineRange.start }
            .map { it.id }

    /**
     * [old] with the flat slider values of [g] (GradeStore.putPreservingChain's rule): everything a
     * GradeK cannot express stays — nodes, output mode + OpenDRT, RAW Levels, the exposure lane —
     * and the transform group is never written from a flat grade.
     */
    fun mergeFlat(old: ClipGradeV2, g: GradeK): ClipGradeV2 {
        val fresh = g.toClipGradeV2()
        return old.copy(
            develop = fresh.develop.copy(
                rawLevels = old.develop.rawLevels,
                exposureKeys = old.develop.exposureKeys,
                highlightKneeRef = old.develop.highlightKneeRef,
            ),
            legacy = fresh.legacy,
            output = old.output.copy(legacy = fresh.output.legacy),
        )
    }

    /**
     * The grade [target] becomes. [nodes] non-null = "Belirli düğümleri yapıştır": ONLY those source
     * nodes are appended to the target's chain (source order, capped at [NodeListOps.MAX_NODES]);
     * everything else stays. Per-clip facts never travel: RAW Levels, the exposure lane, the knee reference.
     */
    fun pastedGrade(copy: GradeCopy, target: ClipGradeV2, scopes: Set<GradePasteScope>, nodes: List<Int>? = null): ClipGradeV2 {
        val src = if (copy.flatOnly) mergeFlat(target, copy.gradeK) else copy.grade
        if (nodes != null) {
            val picked = nodes.distinct().sorted().mapNotNull { src.nodes.getOrNull(it) }
            return target.copy(nodes = (target.nodes + picked).take(NodeListOps.MAX_NODES))
        }
        val color = GradePasteScope.COLOR in scopes
        val detail = GradePasteScope.DETAIL in scopes
        var d: DevelopV2 = if (color) src.develop else target.develop
        val detailFrom = if (detail) src.develop else target.develop
        d = d.copy(
            noiseReduction = detailFrom.noiseReduction,
            chromaDenoise = detailFrom.chromaDenoise,
            temporalNr = detailFrom.temporalNr,
            temporalStrength = detailFrom.temporalStrength,
            sharpness = detailFrom.sharpness,
            detail = detailFrom.detail,
            rawLevels = target.develop.rawLevels,
            exposureKeys = target.develop.exposureKeys,
            highlightKneeRef = target.develop.highlightKneeRef,
        )
        // COLOR starts from the source so grade groups this build adds later travel as colour.
        val base = if (color) src else target
        return base.copy(
            version = target.version,
            develop = d,
            legacy = if (color) src.legacy else target.legacy,
            nodes = if (color) src.nodes else target.nodes,
            output = if (color) src.output else target.output,
            transform = if (GradePasteScope.STAB in scopes) src.transform else target.transform,
        )
    }

    /**
     * ONE edit pasting [copy] onto [targets] ([TimelineEdit.Batch] of [SetClipGrade] +
     * [TimelineEdit.SetClipTransform]) = ONE undo step, or null when nothing would change.
     * Skipped: non-graded clips, unreadable grades; FRAME on a clip of a [locked] track
     * (colour stays free on locked tracks, the Light rule).
     */
    fun edit(
        project: TimelineProject,
        targets: List<String>,
        copy: GradeCopy,
        scopes: Set<GradePasteScope>,
        library: GradeLibrary,
        nowMs: Long,
        nodes: List<Int>? = null,
        locked: (TimelineClip) -> Boolean = { false },
    ): TimelineEdit? {
        val edits = ArrayList<TimelineEdit>()
        val gradeScopes = scopes.any { it == GradePasteScope.COLOR || it == GradePasteScope.DETAIL || it == GradePasteScope.STAB }
        for (id in targets.distinct()) {
            val clip = project.clip(id) ?: continue
            if (!ClipGradeSnapshots.wantsSnapshot(project, clip)) continue
            if (gradeScopes || nodes != null) {
                val base: ClipGradeSnapshot? = when (val r = ClipGradeSnapshots.read(clip)) {
                    is ClipGradeRead.Typed -> r.snapshot
                    ClipGradeRead.Absent -> ClipGradeSnapshot.of(library.gradeFor(clip.sourceId!!), nowMs)
                    is ClipGradeRead.Unreadable -> null
                }
                if (base != null) {
                    val next = pastedGrade(copy, base.grade, scopes, nodes)
                    val previous = if (GradePasteScope.COLOR in scopes && nodes == null) {
                        // the source's unmodelled members (film, …) replace the target's
                        val kept = (clip.grade as? JsonValue.Obj)?.fields?.filterKeys { it in RECORD_KEYS }.orEmpty()
                        JsonValue.Obj(kept + copy.extraMembers)
                    } else {
                        clip.grade
                    }
                    val value = ClipGradeSnapshotWire.encode(base.copy(grade = next), previous = previous)
                    if (value != clip.grade) edits += SetClipGrade(id, value)
                }
            }
            if (nodes == null && GradePasteScope.FRAME in scopes && copy.clipTransform != clip.transform && !locked(clip)) {
                edits += TimelineEdit.SetClipTransform(id, copy.clipTransform)
            }
        }
        return when (edits.size) {
            0 -> null
            1 -> edits[0]
            else -> TimelineEdit.Batch(edits)
        }
    }

    /**
     * The AUDIO scope: [copy]'s level / pan / fades onto each target's sound row (the linked
     * audio half). A missing row is created only when [rateOf] knows the source's sample rate
     * (AUD-06); a half on a [locked] track is skipped. The same instance when nothing changes.
     */
    fun pasteAudio(
        project: TimelineProject,
        audio: AudioProject,
        targets: List<String>,
        copy: GradeCopy,
        rateOf: (sourceId: String) -> Int,
        locked: (TimelineClip) -> Boolean = { false },
    ): AudioProject {
        val a = copy.audio ?: return audio
        var out = audio
        for (id in targets.distinct()) {
            val half = TimelineOps.linkedPartner(project, id) ?: continue
            if (locked(half)) continue
            val sourceId = half.sourceId ?: continue
            val row = out.clip(half.id)
            val rate = if (row != null) 0 else rateOf(sourceId)
            if (row == null && rate <= 0) continue
            if (row != null && row.gainDb == a.gainDb && row.pan == a.pan && row.fadeInMs == a.fadeInMs && row.fadeOutMs == a.fadeOutMs) continue
            out = AudioTrackOps.setSettings(out, half.id, row?.sourceId ?: sourceId, rate, a.gainDb, a.fadeInMs, a.fadeOutMs)
            out = AudioTrackOps.setPan(out, half.id, row?.sourceId ?: sourceId, 0, a.pan)
        }
        return if (out == audio) audio else out
    }
}
