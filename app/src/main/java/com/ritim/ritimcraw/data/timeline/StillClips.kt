package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.ImageOrientation
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * WP 3.2 — STILL (image) clips: the pure model rules. A still clip is a
 * [TimelineClip] with [ClipKind.IMAGE] (the schema's existing wire name;
 * the plan calls it "STILL") on a VIDEO track whose source is an IMAGE
 * [MediaSource]. docs/STILL_CLIPS.md is the narrative; this file is the law.
 *
 * MODEL RULES (locked by StillClipsTest):
 *  - NO SOURCE-DURATION LIMIT: a still shows the same picture for any
 *    length. Both edges trim AND extend freely ([trim]); the only bounds
 *    are >= 1 frame, timeline start >= 0, and the neighbours on the same
 *    track (an extend stops at the previous clip's end / the next clip's
 *    start — never an overlap the export would silently resolve).
 *  - SOURCE OFFSET IS MEANINGLESS: a still's sourceRange is ALWAYS
 *    [0, duration) ([normalized]); trim, split, retime and add keep it so.
 *    The model invariant (sourceRange.duration == timelineRange.duration)
 *    holds unchanged.
 *  - split → two stills (both normalized), duplicate → a still twin.
 *  - "retime": the model has no clip SPEED; the project-fps retime
 *    ([TimelineOps.retime]) keeps a still's real-time length like any clip
 *    and re-normalizes its source range. A future clip-speed control must
 *    treat a still as speed-less ([hasSpeed] = false: hidden / no-op).
 *  - NO AUDIO: a still never mints a linked audio clip ([newStill] has no
 *    link; [AddStill] adds one clip) and is silent in preview and export.
 *  - DEFAULT LENGTH: [DEFAULT_SECONDS] (plan §8 Q1 / D8) on the project
 *    grid ([defaultDurationFrames]).
 */
object StillClips {

    /** Plan §8 Q1: a new still lasts 3 s. */
    const val DEFAULT_SECONDS = 3.0

    /** True when [clip] is a still (its kind, never its track or source guess). */
    fun isStill(clip: TimelineClip): Boolean = clip.kind == ClipKind.IMAGE

    /**
     * WP 5.4: a clip whose length is free (no source timeline to run out of): a still,
     * or a title (a TEXT clip with no media source). Its edges trim AND extend ([trim]).
     */
    fun isFreeLength(clip: TimelineClip): Boolean =
        isStill(clip) || (clip.kind == ClipKind.TEXT && clip.sourceId == null)

    /** May [kind] be placed as a still clip. */
    fun canPlaceAsStill(kind: SourceKind): Boolean = kind == SourceKind.IMAGE

    /** A still has no playback speed: a speed control is hidden / a no-op for it. */
    fun hasSpeed(clip: TimelineClip): Boolean = !isStill(clip)

    /**
     * [seconds] on [output]'s frame grid: rounded to whole frames at the
     * EXACT rate (29.97 → 90 frames for 3 s), never less than 1 frame.
     */
    fun defaultDurationFrames(
        output: TimelineOutput,
        // WP 2.4: the project's "image duration" setting (output.stillDurationUs, 3 s default)
        seconds: Double = TimelineOutputFields.stillDurationUs(output) / 1_000_000.0,
    ): Double {
        val rate = output.rate.value
        val s = if (seconds.isFinite() && seconds > 0.0) seconds else DEFAULT_SECONDS
        return max(1L, (s * rate).roundToLong()).toDouble()
    }

    /** [clip] with its source range reset to [0, duration) (stills only; others unchanged). */
    fun normalized(clip: TimelineClip): TimelineClip {
        if (!isStill(clip)) return clip
        val d = clip.timelineRange.duration
        if (clip.sourceRange.start == 0.0 && clip.sourceRange.end == d) return clip
        return clip.copy(sourceRange = FrameRange(0.0, d))
    }

    /** A new still clip (no link, no audio) at [start] for [duration] frames. */
    fun newStill(
        id: String,
        trackId: String,
        sourceId: String,
        start: Double,
        duration: Double,
    ): TimelineClip {
        require(duration >= 1.0) { "a still lasts at least one frame (got $duration)" }
        return TimelineClip(
            id = id,
            trackId = trackId,
            sourceId = sourceId,
            sourceRange = FrameRange(0.0, duration),
            timelineRange = FrameRange(start, start + duration),
            kind = ClipKind.IMAGE,
        )
    }

    /**
     * Where a new still of [duration] frames lands on [trackId]: AT THE
     * PLAYHEAD (rounded to its whole frame, >= 0) when that span is free on
     * the track; otherwise the video add's own rule — appended after the
     * track's last clip ([appendStart]), which never overlaps. A new clip
     * therefore never overlaps an existing one (the same guarantee the
     * video add gives).
     */
    fun placementStart(project: TimelineProject, trackId: String, playheadFrame: Double, duration: Double): Double {
        val at = if (playheadFrame.isFinite()) Math.round(playheadFrame).toDouble().coerceAtLeast(0.0) else 0.0
        val end = at + duration
        val free = project.clips.none { c ->
            c.trackId == trackId && c.timelineRange.duration > 0.0 &&
                c.timelineRange.start < end && c.timelineRange.end > at
        }
        return if (free) at else appendStart(project, trackId)
    }

    /** After the last clip on [trackId] (0 on an empty track) — TimelineGeometry.appendStart's rule. */
    fun appendStart(project: TimelineProject, trackId: String): Double =
        project.clips.filter { it.trackId == trackId }.maxOfOrNull { it.timelineRange.end } ?: 0.0

    /**
     * The add transaction for an IMAGE [source] at [playheadFrame] on the
     * project's first VIDEO track, [durationFrames] long (default 3 s) —
     * or null when the source is not an image or the project has no video
     * track. ONE clip, ONE undo step, no linked audio.
     */
    fun addStillEdit(
        project: TimelineProject,
        source: MediaSource,
        playheadFrame: Double,
        newId: String = TimelineIds.newId(),
        durationFrames: Double = defaultDurationFrames(project.output),
        /** WP 3.2: the video track to place on (null = V1). */
        targetTrackId: String? = null,
    ): TimelineEdit.AddStill? {
        if (!canPlaceAsStill(source.kind)) return null
        val trackId = targetTrackId?.takeIf { project.track(it)?.kind == TrackKind.VIDEO }
            ?: TimelineTracks.primaryVideo(project)?.id ?: return null
        val duration = max(1.0, Math.round(durationFrames).toDouble())
        val start = placementStart(project, trackId, playheadFrame, duration)
        return TimelineEdit.AddStill(newStill(newId, trackId, source.id, start, duration))
    }

    /**
     * TRIM / EXTEND a still edge (the still branch of [TimelineOps.trim]).
     * [newPosition] uses trim's SOURCE coordinates (the edge's current
     * source position + the drag delta — sourceRange.start is 0 for a
     * still, so a START position < 0 means "extend left"). The result is
     * clamped, not refused: START to [max(0, previous clip end), end - 1],
     * END to [start + 1, next clip start] (no next clip = unbounded).
     * Returns null when the clamped edge does not move (a no-op the history
     * does not record) or the clip is missing / not a still.
     */
    fun trim(
        project: TimelineProject,
        clipId: String,
        edge: TimelineOps.TrimEdge,
        newPosition: Double,
    ): TimelineProject? {
        val clip = project.clip(clipId) ?: return null
        if (!isFreeLength(clip) || !newPosition.isFinite()) return null
        val s = clip.sourceRange
        val t = clip.timelineRange
        val (prevEnd, nextStart) = neighbours(project, clip)
        val newRange = when (edge) {
            TimelineOps.TrimEdge.START -> {
                val target = t.start + (newPosition - s.start)
                val lo = max(0.0, prevEnd)
                val hi = t.end - 1.0
                if (hi < lo) return null
                FrameRange(target.coerceIn(lo, hi), t.end)
            }
            TimelineOps.TrimEdge.END -> {
                val target = t.end + (newPosition - s.end)
                val lo = t.start + 1.0
                val hi = nextStart ?: Double.MAX_VALUE
                if (hi < lo) return null
                FrameRange(t.start, target.coerceIn(lo, hi))
            }
        }
        if (newRange == t) return null
        val edited = clip.copy(timelineRange = newRange, sourceRange = FrameRange(0.0, newRange.duration))
        return project.copy(clips = project.clips.map { if (it.id == clipId) edited else it })
    }

    /**
     * The previous clip's end (0 when none) and the next clip's start (null
     * when none) on [clip]'s track — clips that already overlap [clip] are
     * not neighbours (they neither block nor widen the extend).
     */
    internal fun neighbours(project: TimelineProject, clip: TimelineClip): Pair<Double, Double?> {
        val t = clip.timelineRange
        var prevEnd = 0.0
        var nextStart: Double? = null
        for (c in project.clips) {
            if (c.id == clip.id || c.trackId != clip.trackId) continue
            val r = c.timelineRange
            if (r.end <= t.start) prevEnd = max(prevEnd, r.end)
            else if (r.start >= t.end) nextStart = nextStart?.let { min(it, r.start) } ?: r.start
        }
        return prevEnd to nextStart
    }

    /**
     * The trim-drag position for a still (TimelineGeometry's still branch):
     * the edge's current source position + [deltaFrames], kept >= 1 frame
     * long. Extending is legal; the model's [trim] applies the 0 / neighbour
     * clamps, so the drag preview and the commit agree by construction.
     */
    fun trimDragPosition(clip: TimelineClip, edge: TimelineOps.TrimEdge, deltaFrames: Double): Double {
        val s = clip.sourceRange
        return when (edge) {
            TimelineOps.TrimEdge.START -> (s.start + deltaFrames).coerceAtMost(s.end - 1.0)
            TimelineOps.TrimEdge.END -> (s.end + deltaFrames).coerceAtLeast(s.start + 1.0)
        }
    }

    /**
     * The EXIF orientation (1..8, 0/garbage = upright) as the [SourceOrientation]
     * that brings the STORED pixels upright — the same table the thumbnail
     * uses ([ImageOrientation.plan]: rotate, then mirror) expressed in D4
     * form (mirror first, then quarter turns). 6 → (1, false), 8 → (3, false),
     * 5 → (3, true), 7 → (1, true), 2 → (0, true), 4 → (2, true).
     */
    fun orientationOf(exif: Int): SourceOrientation {
        val plan = ImageOrientation.plan(exif)
        val rotate = SourceOrientation.fromDegrees(((plan.rotateDeg % 360) + 360) % 360)
        return if (plan.mirrorAfter) rotate.then(SourceOrientation(0, true)) else rotate
    }

    /**
     * The [SourceFrame] of a decoded still buffer. THE ORIENTATION LAYER
     * (docs/STILL_CLIPS.md): the decoder applies the EXIF orientation to the
     * pixels ONCE, so the buffer is upright and [applied] == [metadata] ==
     * the EXIF orientation — [TransformMath.place]'s remaining turn is the
     * identity unless the clip's transform overrides the source orientation
     * (then only the difference turns). Never the EXIF twice.
     */
    fun sourceFrame(bufferWidth: Int, bufferHeight: Int, exif: Int): SourceFrame {
        val o = orientationOf(exif)
        return SourceFrame(bufferWidth, bufferHeight, applied = o, metadata = o)
    }
}

/**
 * A still decoded for the export: upright RGB888 pixels (EXIF already
 * applied — see [StillClips.sourceFrame]) plus the EXIF it carried.
 */
class StillRaster(
    val rgb: ByteArray,
    val width: Int,
    val height: Int,
    /** The raw EXIF orientation the decoder applied (1..8, 0 = none). */
    val exifOrientation: Int,
) {
    init {
        require(width > 0 && height > 0 && rgb.size >= width * height * 3) {
            "still raster ${width}x$height does not fit ${rgb.size} bytes"
        }
    }

    val sourceFrame: SourceFrame get() = StillClips.sourceFrame(width, height, exifOrientation)
}

/**
 * The memory-bounded decode recipe for one still at one target canvas
 * (pure; the Android decoder executes it). [sampleSize] is BitmapFactory's
 * inSampleSize (power of two), [outWidth] x [outHeight] the UPRIGHT size of
 * the final bitmap, [orientation] the EXIF turn applied while scaling.
 */
data class StillDecodeSpec(
    val sampleSize: Int,
    val outWidth: Int,
    val outHeight: Int,
    val orientation: SourceOrientation,
)

object StillDecode {

    /**
     * The PREVIEW target for a still: the project canvas scaled so its long
     * edge is at most [maxDim] (the preview's paused tier), never upscaled.
     * ONE tier only — a still is decoded once for the preview and reused
     * while scrubbing and playing (no drag/playback re-decode).
     */
    fun previewTarget(canvasWidth: Int, canvasHeight: Int, maxDim: Int): Pair<Int, Int> {
        if (canvasWidth <= 0 || canvasHeight <= 0 || maxDim <= 0) return 0 to 0
        val long = max(canvasWidth, canvasHeight)
        if (long <= maxDim) return canvasWidth to canvasHeight
        val k = maxDim.toDouble() / long
        return max(1, (canvasWidth * k).roundToInt()) to max(1, (canvasHeight * k).roundToInt())
    }

    /**
     * The pixel budget of BOTH the sampled intermediate and the final
     * bitmap: 16 MP (64 MB ARGB). A 48 MP+ photo never decodes at full size.
     */
    const val MAX_PIXELS = 16L * 1024 * 1024

    /**
     * The decode recipe for a [storedWidth] x [storedHeight] image with EXIF
     * [exif] onto a [targetWidth] x [targetHeight] canvas (the project canvas
     * for export, the preview canvas for preview):
     *  1. the final upright size COVERS the target (the FILL scale — every
     *     default-transform pixel has a real image pixel), never upscaled
     *     past the stored size, and kept within [MAX_PIXELS];
     *  2. inSampleSize = the largest power of two whose sampled image is
     *     still >= the final size on both axes (the last scale is always
     *     DOWN), then doubled while the sampled image exceeds [MAX_PIXELS]
     *     (the final size then shrinks to what was sampled).
     * Null for unusable sizes.
     */
    fun plan(storedWidth: Int, storedHeight: Int, exif: Int, targetWidth: Int, targetHeight: Int): StillDecodeSpec? {
        if (storedWidth <= 0 || storedHeight <= 0 || targetWidth <= 0 || targetHeight <= 0) return null
        val orientation = StillClips.orientationOf(exif)
        val swap = orientation.swapsAxes
        val uw = if (swap) storedHeight else storedWidth
        val uh = if (swap) storedWidth else storedHeight
        var scale = min(1.0, max(targetWidth.toDouble() / uw, targetHeight.toDouble() / uh))
        val pixels = uw.toDouble() * uh * scale * scale
        val overBudget = pixels > MAX_PIXELS
        if (overBudget) scale *= Math.sqrt(MAX_PIXELS / pixels)
        // Over budget: floor, so rounding can never push past MAX_PIXELS.
        var outW = max(1, if (overBudget) (uw * scale).toInt() else (uw * scale).roundToInt())
        var outH = max(1, if (overBudget) (uh * scale).toInt() else (uh * scale).roundToInt())
        // The needed size in STORED axes.
        val needW = if (swap) outH else outW
        val needH = if (swap) outW else outH
        var s = 1
        while (s < (1 shl 14) && storedWidth / (s * 2) >= needW && storedHeight / (s * 2) >= needH) s *= 2
        while (s < (1 shl 14) && (storedWidth.toLong() / s) * (storedHeight.toLong() / s) > MAX_PIXELS) s *= 2
        val sampledW = max(1, storedWidth / s)
        val sampledH = max(1, storedHeight / s)
        val sampledUw = if (swap) sampledH else sampledW
        val sampledUh = if (swap) sampledW else sampledH
        if (outW > sampledUw || outH > sampledUh) {
            val k = min(sampledUw.toDouble() / outW, sampledUh.toDouble() / outH)
            outW = max(1, (outW * k).roundToInt().coerceAtMost(sampledUw))
            outH = max(1, (outH * k).roundToInt().coerceAtMost(sampledUh))
        }
        return StillDecodeSpec(s, outW, outH, orientation)
    }
}

/**
 * The decode cache key: one decode per (source, fingerprint, target
 * canvas). Clips of the same source share it; preview and export target
 * different canvases, so they never share (or evict for) each other's size.
 */
data class StillCacheKey(
    val sourceId: String,
    val fingerprint: String,
    val targetWidth: Int,
    val targetHeight: Int,
)

/**
 * A byte-budgeted LRU (pure, thread-safe): [get] refreshes recency, [put]
 * evicts the least recently used entries until the total [sizeOf] fits
 * [maxBytes]. An entry larger than the whole budget is not kept (the caller
 * still has its value). [onEvict] lets the owner release evicted values.
 */
class StillLru<K : Any, V : Any>(
    private val maxBytes: Long,
    private val sizeOf: (V) -> Long,
    private val onEvict: (V) -> Unit = {},
) {
    private val map = LinkedHashMap<K, V>(16, 0.75f, true)
    private var bytes = 0L

    @Synchronized
    fun get(key: K): V? = map[key]

    @Synchronized
    fun put(key: K, value: V) {
        map.remove(key)?.let { old ->
            bytes -= sizeOf(old)
            if (old !== value) onEvict(old)
        }
        val size = sizeOf(value)
        if (size > maxBytes) return
        map[key] = value
        bytes += size
        val it = map.entries.iterator()
        while (bytes > maxBytes && it.hasNext()) {
            val e = it.next()
            if (e.key == key) continue
            it.remove()
            bytes -= sizeOf(e.value)
            onEvict(e.value)
        }
    }

    @Synchronized
    fun clear() {
        val values = map.values.toList()
        map.clear()
        bytes = 0L
        values.forEach(onEvict)
    }

    @get:Synchronized
    val size: Int get() = map.size

    @get:Synchronized
    val totalBytes: Long get() = bytes

    @Synchronized
    fun keys(): List<K> = map.keys.toList()
}
