package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.MediaSource
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Which executor renders a timeline (plan D2). */
enum class RenderPath {
    /** Today's single-layer path ([TimelineExportPlan] + the CPU compositor), byte-identical. */
    LEGACY,

    /** The layered path ([TimelineRenderPlan] + the GL compositor, WP 1.2+). */
    LAYERED,
}

/**
 * Picks the render path for a project (plan D2) — a pure function of the
 * project. LAYERED only when the project uses something the single-layer
 * path cannot draw; otherwise LEGACY, so a project that uses no new feature
 * keeps its exact bytes.
 *
 * TODAY: the only such things in the model are (a) a second VIDEO layer:
 * more than one non-hidden video track that holds at least one clip (an
 * empty extra track draws nothing, so it does not leave the legacy path),
 * and (b) a video solo that hides the one visible layer — the legacy walk
 * ignores solo, the layered plan honours it
 * ([TimelineRenderPlan.renderedVideoTracks]), and (c) a rendered clip whose
 * time map asks for frame BLEND (WP 4.1; nearest retime stays LEGACY). So for
 * every LEGACY project both plans walk the very same clips.
 */
object RenderPathSelector {

    fun select(project: TimelineProject): RenderPath {
        val withClips = project.clips.filter { it.timelineRange.duration > 0.0 }.map { it.trackId }.toSet()
        val visible = project.tracks
            .filter { it.kind == TrackKind.VIDEO && !it.hidden && it.id in withClips }
            .map { it.id }
            .toSet()
        if (visible.size > 1) return RenderPath.LAYERED
        // LEGACY ignores solo on video tracks; when solo would hide the one
        // visible layer, only the layered path can honour it.
        val rendered = TimelineRenderPlan.renderedVideoTracks(project).map { it.id }.filter { it in withClips }.toSet()
        if (rendered != visible) return RenderPath.LAYERED
        // (c) WP 4.1: frame blend is drawn only by the layered compositor.
        if (project.clips.any {
                it.trackId in rendered && it.timeMap != null &&
                    ClipTimeMapWire.decode(it.timeMap)?.frameInterp == FrameInterp.BLEND
            }
        ) return RenderPath.LAYERED
        // (d) WP 2.1: transitions are drawn only by the layered compositor.
        if (project.transitions.isNotEmpty()) return RenderPath.LAYERED
        // (e) WP 5.1: a visible TEXT track holding a drawable title clip uses the
        // layered graphics branch. Captions live in subtitleCues on VIDEO clips,
        // so caption-only projects stay LEGACY and byte-identical.
        val renderedText = TimelineRenderPlan.renderedTextTracks(project).map { it.id }.toSet()
        if (renderedText.isNotEmpty() &&
            project.clips.any { it.trackId in renderedText && TimelineRenderPlan.isRenderedTitleClip(it) }
        ) return RenderPath.LAYERED
        // (f) WP 3.1: opacity / blend modes are drawn only by the layered compositor.
        if (project.clips.any {
                it.trackId in rendered && it.compositing != null &&
                    !ClipCompositingWire.decode(it.compositing).isDefault
            }
        ) return RenderPath.LAYERED
        return RenderPath.LEGACY
    }
}

/**
 * The source facts the render plan gates on — the same world the exporter
 * already asks ([TimelineExportPlan.build]'s parameters): the Library
 * ([sources], whose [MediaSource.kind] tells a still from a video), the
 * measured fps (null = UNKNOWN, never guessed) and the real frame count.
 */
class TimelineSourceFacts(
    val sources: Map<String, MediaSource>,
    val fpsMeasured: (String) -> Double?,
    val frameCount: (String) -> Int?,
)

/**
 * TIMELINE RENDER PLAN v2 (plan WP 1.1, §3.2): the layered frame recipe.
 * Where [TimelineExportPlan] walks ONE cursor over all video clips (earlier
 * clip wins an overlap), this plan keeps every rendered video track as its
 * own layer and splits the movie into [runs]: maximal stretches of output
 * frames over which the layer STRUCTURE is fixed (same clips on the same
 * tracks) and only the source frame indices advance.
 *
 * Nothing executes it yet — LEGACY stays the active path everywhere. The
 * layered executors (WP 1.3 export, WP 1.4 preview) consume it.
 *
 * BYTE-IDENTITY CONTRACT (locked by test): for every project the selector
 * sends to LEGACY, the per-frame source answer of this plan (clip + source
 * frame, still, or background) equals [TimelineExportPlan]'s. Each track is
 * walked with the export plan's own rules — the same honest gates and skip
 * reasons, the same round() snapping, the same frame-nearest mapping, the
 * same in-track "earlier clip wins" cursor, the same clamp to totalFrames.
 */
data class TimelineRenderPlan(
    val rate: FrameRate,
    /** Even-snapped output size (the export plan's rule). */
    val width: Int,
    val height: Int,
    /** ceil(TimelineOps.resolveLength) — the length authority. */
    val totalFrames: Int,
    /** The canvas' empty-area colour, 0xRRGGBB. */
    val backgroundRgb: Int,
    /** Contiguous from 0, covering [0, totalFrames) exactly once, in output order. */
    val runs: List<RenderRun>,
    /** Clips rendered as nothing, with the honest reason (the export plan's reasons). */
    val skips: List<TimelineExportPlan.ClipSkip>,
    /** WP 5.1 (F2): scheduled title clips on the graphics branch (bottom to top, then output order). */
    val titles: List<TitleSpan> = emptyList(),
) {
    /** The nominal integer grid rate (the export plan's `fps`). */
    val fps: Int get() = rate.nominal

    /** Active title spans at [outputFrame], in bottom-to-top stacking order. */
    fun titlesAt(outputFrame: Int): List<TitleSpan> =
        if (titles.isEmpty()) emptyList() else titles.filter { it.isActiveAt(outputFrame) }

    /**
     * Index into [runs] of the run covering [outputFrame] (clamped to the
     * movie's bounds), or -1 for an empty plan. Binary search over the
     * contiguous run starts — cheap enough per playback tick.
     */
    fun runIndexAt(outputFrame: Int): Int {
        if (runs.isEmpty() || totalFrames <= 0) return -1
        val f = outputFrame.coerceIn(0, totalFrames - 1)
        var lo = 0
        var hi = runs.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (runs[mid].outputStart <= f) lo = mid else hi = mid - 1
        }
        return lo
    }

    /** The run covering [outputFrame], or null for an empty plan. */
    fun runAt(outputFrame: Int): RenderRun? = runIndexAt(outputFrame).let { if (it < 0) null else runs[it] }

    companion object {

        /**
         * The video tracks that render, in stacking order (index ascending =
         * bottom to top): VIDEO, not hidden, and — when any visible video
         * track is soloed — soloed. The selector and [build] share this rule.
         */
        fun renderedVideoTracks(project: TimelineProject): List<TimelineTrack> {
            val visible = project.tracks.filter { it.kind == TrackKind.VIDEO && !it.hidden }
            val anySolo = visible.any { it.solo }
            return visible.filter { !anySolo || it.solo }.sortedBy { it.index }
        }

        /**
         * The text tracks that render, in stacking order (index ascending =
         * bottom to top): TEXT, not hidden, and — when any visible text track
         * is soloed — soloed. The selector and [build] share this rule.
         */
        fun renderedTextTracks(project: TimelineProject): List<TimelineTrack> {
            val visible = project.tracks.filter { it.kind == TrackKind.TEXT && !it.hidden }
            val anySolo = visible.any { it.solo }
            return visible.filter { !anySolo || it.solo }.sortedBy { it.index }
        }

        /** True when [clip] is a drawable title clip (positive duration and non-blank text). */
        internal fun isRenderedTitleClip(clip: TimelineClip): Boolean =
            clip.timelineRange.duration > 0.0 && clip.text.isNotBlank()

        fun build(project: TimelineProject, facts: TimelineSourceFacts): TimelineRenderPlan {
            val projectFps = project.output.fps
            require(projectFps > 0) { "project fps $projectFps is not a usable timebase" }
            val rate = project.output.rate
            val width = (project.output.width / 2) * 2
            val height = (project.output.height / 2) * 2
            require(width >= 2 && height >= 2) {
                "output ${project.output.width}x${project.output.height} is not a usable video size"
            }
            val totalFrames = ceil(TimelineOps.resolveLength(project)).toInt().coerceAtLeast(0)

            // 1. Each rendered track walked on its own (the export walk, per track).
            val skips = ArrayList<TimelineExportPlan.ClipSkip>()
            // WP 2.1: each transition's interval replaces the clip spans under it with a span of its own.
            val tracks = renderedVideoTracks(project).map { t ->
                val spans = walkTrack(project, t.id, facts, rate.value, totalFrames, skips)
                t.id to withTransitions(project, t.id, spans, facts, rate.value, totalFrames)
            }

            // 2. Every span edge is a run boundary; each interval is one run.
            val edges = java.util.TreeSet<Int>()
            edges.add(0)
            edges.add(totalFrames)
            for ((_, spans) in tracks) for (s in spans) {
                edges.add(s.start)
                edges.add(s.end)
            }
            val points = edges.filter { it in 0..totalFrames }
            val cursors = IntArray(tracks.size)
            val runs = ArrayList<RenderRun>(points.size)
            for (i in 0 until points.size - 1) {
                val a = points[i]
                val b = points[i + 1]
                val layers = ArrayList<LayerTrack>(tracks.size)
                for ((ti, entry) in tracks.withIndex()) {
                    val (trackId, spans) = entry
                    var c = cursors[ti]
                    while (c < spans.size && spans[c].end <= a) c++
                    cursors[ti] = c
                    val s = spans.getOrNull(c) ?: continue
                    if (s.start > a) continue // the track is empty over [a, b)
                    layers.add(s.layer(trackId, a, b))
                }
                // 3. An empty interval keeps layers = [] (the background).
                runs.add(RenderRun(a, b - a, layers))
            }

            return TimelineRenderPlan(
                rate = rate,
                width = width,
                height = height,
                totalFrames = totalFrames,
                backgroundRgb = TimelineOutputFields.backgroundRgb(project.output),
                runs = runs,
                skips = skips,
                titles = buildTitles(project, totalFrames),
            )
        }

        private fun buildTitles(project: TimelineProject, totalFrames: Int): List<TitleSpan> {
            if (totalFrames <= 0) return emptyList()
            val textTracks = renderedTextTracks(project)
            if (textTracks.isEmpty()) return emptyList()
            val out = ArrayList<TitleSpan>()
            for (track in textTracks) {
                val clips = project.clips
                    .filter { it.trackId == track.id && isRenderedTitleClip(it) }
                    .sortedBy { it.timelineRange.start }
                for (clip in clips) {
                    val clipOutStart = clip.timelineRange.start.roundToInt()
                    val clipOutEnd = clip.timelineRange.end.roundToInt()
                    if (clipOutEnd <= clipOutStart) continue
                    val sOut = maxOf(0, clipOutStart)
                    val eOut = minOf(totalFrames, clipOutEnd)
                    if (eOut <= sOut) continue
                    out.add(
                        TitleSpan(
                            trackId = track.id,
                            clipId = clip.id,
                            outputStart = sOut,
                            outputEnd = eOut,
                            text = clip.text,
                            style = TitleStyleWire.decode(clip.titleStyle),
                            animation = TitleAnimationWire.decode(clip.titleAnimation),
                        ),
                    )
                }
            }
            return out
        }

        /** A track's covered stretch [start, end) of output frames: a clip, or a transition. */
        private sealed class Span(val start: Int, val end: Int) {
            abstract fun layer(trackId: String, a: Int, b: Int): LayerTrack
        }

        /**
         * One clip's covered span on its track: [start, end) output frames;
         * [samples] = source frame per output frame (null for a still).
         */
        private class TrackSpan(
            start: Int,
            end: Int,
            val clip: TimelineClip,
            val sourceId: String,
            /** The whole span's samples (null for a still); a run takes its slice. */
            val samples: FrameSamples?,
        ) : Span(start, end) {
            /** The piece [from, to) of this span (a transition cut the rest away). */
            fun sub(from: Int, to: Int): TrackSpan =
                TrackSpan(from, to, clip, sourceId, samples?.slice(from - start, to - start))

            override fun layer(trackId: String, a: Int, b: Int): LayerTrack {
                val transform = ClipTransformWire.decode(clip.transform)
                val compositing = ClipCompositingWire.decode(clip.compositing)
                return if (samples == null) {
                    LayerTrack.Still(trackId, clip.id, sourceId, transform, compositing)
                } else {
                    LayerTrack.Clip(trackId, clip.id, sourceId, samples.slice(a - start, b - start), transform, compositing)
                }
            }
        }

        /**
         * A transition's span (WP 2.1): output frames [start, end) of the
         * interval that begins at [intervalStart] and lasts [n] frames (the
         * span is the part inside the movie). Sides are the clips sampled over
         * the span with handles; null = black (an edge transition, or a side
         * whose clip renders as nothing).
         */
        private class TransitionSpan(
            start: Int,
            end: Int,
            val transition: TimelineTransition,
            val intervalStart: Int,
            val n: Int,
            val a: TrackSpan?,
            val b: TrackSpan?,
        ) : Span(start, end) {
            override fun layer(trackId: String, a: Int, b: Int): LayerTrack = LayerTrack.Transition(
                trackId = trackId,
                transitionId = transition.id,
                type = transition.type,
                params = transition.params,
                easing = transition.easing,
                a = this.a?.layer(trackId, a, b),
                b = this.b?.layer(trackId, a, b),
                progressStart = (a - intervalStart).toDouble() / n,
                progressStep = 1.0 / n,
                compositing = ClipCompositing.DEFAULT,
            )
        }

        /**
         * [spans] with every transition on [trackId] cut in (WP 2.1). A track
         * without transitions returns [spans] itself (no change at all). An
         * interval that overlaps an earlier one is skipped (the integrity pass
         * never leaves one; this is only a guard).
         */
        private fun withTransitions(
            project: TimelineProject,
            trackId: String,
            spans: List<TrackSpan>,
            facts: TimelineSourceFacts,
            projectRateValue: Double,
            totalFrames: Int,
        ): List<Span> {
            val onTrack = project.transitions.filter { it.trackId == trackId }
            if (onTrack.isEmpty()) return spans
            val resolved = onTrack
                .mapNotNull { t -> TransitionGeometry.interval(project, t)?.let { t to it } }
                .filter { (_, iv) -> iv.length >= 1 }
                .sortedBy { it.second.start }
            val tSpans = ArrayList<TransitionSpan>()
            var lastEnd = Int.MIN_VALUE
            for ((t, iv) in resolved) {
                val from = maxOf(iv.start, 0)
                val to = minOf(iv.end, totalFrames)
                if (iv.start < lastEnd || to <= from) continue
                lastEnd = iv.end
                fun side(id: String?) = id?.let { project.clip(it) }
                    ?.let { sideSpan(it, from, to, facts, projectRateValue) }
                tSpans += TransitionSpan(from, to, t, iv.start, iv.length, side(t.leftClipId), side(t.rightClipId))
            }
            if (tSpans.isEmpty()) return spans
            val out = ArrayList<Span>(spans.size + tSpans.size * 2)
            for (s in spans) {
                var cur = s.start
                for (ts in tSpans) {
                    if (ts.end <= cur || ts.start >= s.end) continue
                    if (ts.start > cur) out += s.sub(cur, ts.start)
                    cur = maxOf(cur, ts.end)
                }
                if (cur < s.end) out += if (cur == s.start) s else s.sub(cur, s.end)
            }
            out += tSpans
            out.sortBy { it.start }
            return out
        }

        /**
         * One transition side: [clip] sampled over output frames [from, to),
         * reaching past its edges into the handle media (the time map's edge
         * extension for a retimed clip; source frames clamp to the real ones,
         * which holds the edge frame when handles run out). Null when the clip
         * renders as nothing (the walk's own gates, silently: the walk already
         * reported the skip).
         */
        private fun sideSpan(
            clip: TimelineClip,
            from: Int,
            to: Int,
            facts: TimelineSourceFacts,
            projectRateValue: Double,
        ): TrackSpan? {
            val sid = clip.sourceId ?: return null
            val src = facts.sources[sid] ?: return null
            if (StillClips.isStill(clip)) {
                return if (StillClips.canPlaceAsStill(src.kind)) TrackSpan(from, to, clip, sid, null) else null
            }
            val fps = facts.fpsMeasured(sid)?.takeIf { it > 0.0 } ?: return null
            val frames = facts.frameCount(sid)?.takeIf { it > 0 } ?: return null
            val grid = SourceGridMap(fps, projectRateValue, frames)
            val j0 = from - clip.timelineRange.start.roundToInt()
            val count = to - from
            val samples = ClipTimeSampler.forClip(clip, grid)?.handleSamples(j0, count)
                ?: FrameSamples.Nearest(IntArray(count) { i -> grid.sourceFrameAt(clip.sourceRange.start + (j0 + i)) })
            return TrackSpan(from, to, clip, sid, samples)
        }

        /**
         * [TimelineExportPlan.build]'s walk restricted to one track: the same
         * gates, snapping, cursor and mapping, so a single-layer project
         * yields the exact same per-frame answers. Returns non-overlapping
         * spans in output order; skipped clips go to [skips].
         */
        private fun walkTrack(
            project: TimelineProject,
            trackId: String,
            facts: TimelineSourceFacts,
            projectRateValue: Double,
            totalFrames: Int,
            skips: MutableList<TimelineExportPlan.ClipSkip>,
        ): List<TrackSpan> {
            val spans = ArrayList<TrackSpan>()
            var cursor = 0
            for (clip in project.clips.filter { it.trackId == trackId }.sortedBy { it.timelineRange.start }) {
                val clipOutStart = clip.timelineRange.start.roundToInt()
                val clipOutEnd = clip.timelineRange.end.roundToInt()
                if (clipOutEnd <= clipOutStart) continue

                if (StillClips.isStill(clip)) {
                    val sid = clip.sourceId
                    val src = sid?.let { facts.sources[it] }
                    val reason = when {
                        src == null -> TimelineExportPlan.ClipSkip.Reason.SOURCE_MISSING
                        !StillClips.canPlaceAsStill(src.kind) -> TimelineExportPlan.ClipSkip.Reason.NOT_AN_IMAGE
                        else -> null
                    }
                    if (reason != null) {
                        skips.add(TimelineExportPlan.ClipSkip(clip.id, sid, reason))
                        continue
                    }
                    val sOut = maxOf(cursor, clipOutStart)
                    val eOut = minOf(clipOutEnd, totalFrames)
                    if (eOut <= sOut) continue
                    spans.add(TrackSpan(sOut, eOut, clip, sid!!, null))
                    cursor = eOut
                    continue
                }

                // The export plan's honest gates, in its order (each asked only when the previous passed).
                val sid = clip.sourceId
                if (sid == null || sid !in facts.sources) {
                    skips.add(TimelineExportPlan.ClipSkip(clip.id, sid, TimelineExportPlan.ClipSkip.Reason.SOURCE_MISSING))
                    continue
                }
                val fps = facts.fpsMeasured(sid)
                if (fps == null || fps <= 0.0) {
                    skips.add(TimelineExportPlan.ClipSkip(clip.id, sid, TimelineExportPlan.ClipSkip.Reason.FPS_UNKNOWN))
                    continue
                }
                val frames = facts.frameCount(sid)
                if (frames == null || frames <= 0) {
                    skips.add(TimelineExportPlan.ClipSkip(clip.id, sid, TimelineExportPlan.ClipSkip.Reason.FRAME_COUNT_UNKNOWN))
                    continue
                }
                val outStart = maxOf(cursor, clipOutStart)
                val outEnd = minOf(clipOutEnd, totalFrames)
                if (outEnd <= outStart) continue
                // The export plan's frame-nearest mapping through the one shared
                // SourceGridMap; a time-mapped clip samples through its map
                // (Nearest, or Blend when frameInterp == BLEND).
                val grid = SourceGridMap(fps, projectRateValue, frames)
                val sampler = ClipTimeSampler.forClip(clip, grid)
                val j0 = outStart - clipOutStart
                val samples = sampler?.samples(j0, outEnd - outStart)
                    ?: FrameSamples.Nearest(
                        IntArray(outEnd - outStart) { i -> grid.sourceFrameAt(clip.sourceRange.start + (j0 + i)) },
                    )
                spans.add(TrackSpan(outStart, outEnd, clip, sid, samples))
                cursor = outEnd
            }
            return spans
        }
    }
}

/** Consecutive output frames with a fixed layer structure; only source indices / progress change. */
data class RenderRun(val outputStart: Int, val frameCount: Int, val layers: List<LayerTrack>) {
    val outputEnd: Int get() = outputStart + frameCount
}

/** One layer of a run, bottom to top (track index ascending). */
sealed interface LayerTrack {
    val trackId: String
    val compositing: ClipCompositing

    data class Clip(
        override val trackId: String,
        val clipId: String,
        val sourceId: String,
        val samples: FrameSamples,
        val transform: ClipTransform,
        override val compositing: ClipCompositing,
    ) : LayerTrack

    data class Still(
        override val trackId: String,
        val clipId: String,
        val sourceId: String,
        val transform: ClipTransform,
        override val compositing: ClipCompositing,
    ) : LayerTrack

    /**
     * A transition between two layers (WP 2.1 populates it; never built in WP 1.1).
     * [a]/[b] null = black (an edge transition). Frame k's progress is
     * p_k = progressStart + (k + 0.5) * progressStep, eased by [easing].
     */
    data class Transition(
        override val trackId: String,
        val transitionId: String,
        val type: TransitionType,
        val params: TransitionParams,
        val easing: Easing,
        val a: LayerTrack?,
        val b: LayerTrack?,
        val progressStart: Double,
        val progressStep: Double,
        override val compositing: ClipCompositing,
    ) : LayerTrack
}

/** The source sample for each output frame k of a run. */
sealed interface FrameSamples {
    val size: Int

    /** Samples [from, to) of this one (a run's slice of a clip span). */
    fun slice(from: Int, to: Int): FrameSamples = when (this) {
        is Nearest -> Nearest(frames.copyOfRange(from, to))
        is Blend -> Blend(a.copyOfRange(from, to), b.copyOfRange(from, to), w.copyOfRange(from, to))
    }

    /** k -> source frame [frames][k]. */
    class Nearest(val frames: IntArray) : FrameSamples {
        override val size: Int get() = frames.size
        override fun equals(other: Any?) = other is Nearest && frames.contentEquals(other.frames)
        override fun hashCode() = frames.contentHashCode()
        override fun toString() = "Nearest(${frames.contentToString()})"
    }

    /** k -> (1 - [w][k]) * source[a[k]] + w[k] * source[b[k]] (WP 4.1 builds it, WP 4.5 draws it). */
    class Blend(val a: IntArray, val b: IntArray, val w: FloatArray) : FrameSamples {
        init {
            require(a.size == b.size && a.size == w.size) { "blend arrays differ in size" }
        }
        override val size: Int get() = a.size
        override fun equals(other: Any?) =
            other is Blend && a.contentEquals(other.a) && b.contentEquals(other.b) && w.contentEquals(other.w)
        override fun hashCode() = (a.contentHashCode() * 31 + b.contentHashCode()) * 31 + w.contentHashCode()
        override fun toString() = "Blend(${a.contentToString()}, ${b.contentToString()}, ${w.contentToString()})"
    }
}

/**
 * One title clip scheduled on the graphics branch of a [TimelineRenderPlan]
 * (plan F2, WP 5.1 / WP 5.3, D4). Output frames `[outputStart, outputEnd)` are
 * half-open on the project frame grid, clamped to `[0, totalFrames)`.
 */
data class TitleSpan(
    val trackId: String,
    val clipId: String,
    val outputStart: Int,
    val outputEnd: Int,
    val text: String,
    val style: TitleStyle,
    val animation: TitleAnimation,
) {
    val frameCount: Int get() = outputEnd - outputStart

    /** True when this title is visible on [outputFrame]. */
    fun isActiveAt(outputFrame: Int): Boolean = outputFrame in outputStart until outputEnd

    /** Clip-local frame index `k` (`0..frameCount-1`) for [outputFrame]. */
    fun localFrame(outputFrame: Int): Int = outputFrame - outputStart
}
