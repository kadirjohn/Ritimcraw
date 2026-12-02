package com.ritim.ritimcraw.data.timeline

/**
 * WP 3.5: the RENDER GRAPH contract — the named points where later phases
 * plug pixel work into the timeline render, in the order preview and export
 * BOTH walk (plan §3, docs/CLIP_TRANSFORM.md "Render aşamaları"):
 *
 *   SOURCE (decode + the session's develop)
 *     -> POST_CLIP stages (per clip: clip grade 5.1, clip film 6.x)
 *     -> TRANSFORM + COMPOSITE (WP 3.3: [TransformMath] on the project canvas)
 *     -> POST_COMPOSITE stages (project grade 5.2, project film 6.x)
 *     -> OUTPUT (captions, the encoder / the screen)
 *
 * In THIS WP every stage list is EMPTY ([IDENTITY]) — the render's colors
 * do not change (the preview's NeutralGrade develop and the export's flat
 * GradeK develop stay exactly as they were; WP 5.3 moves them behind this
 * contract). Both executors call [runPostClip] after their develop and
 * [runPostComposite] after their composite, so a stage added later runs in
 * preview and export alike.
 *
 * STAGE RULES (the contract later stages must keep):
 *  - a stage mutates the frame IN PLACE, never resizes it;
 *  - POST_CLIP runs ONCE per DECODED frame (the exporter's repeated-frame
 *    reuse never re-applies it — the cached buffer already carries it);
 *  - an identity stage ([RenderStage.isIdentity]) is skipped entirely, so
 *    the empty graph costs nothing per frame;
 *  - output transforms (OpenDRT / legacy tonemap) are NOT stages here — the
 *    single output transform stays the develop's/OUTPUT's (plan 5.2: never
 *    applied twice).
 */
class RenderGraph(
    private val clipStages: (clipId: String) -> List<RenderStage> = { emptyList() },
    val compositeStages: List<RenderStage> = emptyList(),
) {

    /** The fixed slot order (documentation + tests: preview and export share it). */
    enum class Slot { SOURCE, POST_CLIP, TRANSFORM_COMPOSITE, POST_COMPOSITE, OUTPUT }

    /** The POST_CLIP stages of [clipId]. */
    fun postClip(clipId: String): List<RenderStage> = clipStages(clipId)

    /** True when neither slot holds a non-identity stage for [clipId]. */
    fun isIdentityFor(clipId: String): Boolean =
        postClip(clipId).all { it.isIdentity } && compositeStages.all { it.isIdentity }

    /** Runs [clipId]'s POST_CLIP stages on a freshly decoded [frame]. */
    fun runPostClip(clipId: String, frame: StageFrame) {
        for (s in postClip(clipId)) if (!s.isIdentity) s.apply(frame)
    }

    /** Runs the POST_COMPOSITE stages on a composed canvas [frame]. */
    fun runPostComposite(frame: StageFrame) {
        for (s in compositeStages) if (!s.isIdentity) s.apply(frame)
    }

    companion object {
        /** The empty graph — this WP's graph in preview and export. */
        val IDENTITY = RenderGraph()

        /** The slot order both executors walk. */
        val ORDER: List<Slot> = Slot.entries
    }
}

/** One pixel stage in a [RenderGraph] slot. */
interface RenderStage {
    /** A stable id for logs ("clip-grade", "project-film", ...). */
    val id: String

    /** True when [apply] would leave every pixel unchanged (the stage is skipped). */
    val isIdentity: Boolean

    /** Transforms [frame] in place. */
    fun apply(frame: StageFrame)
}

/** The frame a stage receives: the export's packed RGB888, or the preview's ARGB. */
sealed interface StageFrame {
    val width: Int
    val height: Int

    class Rgb888(val rgb: ByteArray, override val width: Int, override val height: Int) : StageFrame

    class Argb(val argb: IntArray, override val width: Int, override val height: Int) : StageFrame

    /**
     * WP 5.2: a working-space frame (16-bit DWG/DI codes, rawedit/ProjectStage.h) — what the export's
     * stages see when the timeline runs the project stage (the output transform comes after them).
     */
    class Working16(val codes: ShortArray, override val width: Int, override val height: Int) : StageFrame
}
