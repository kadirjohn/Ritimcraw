package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.timeline.StillClips
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineEdit
import com.ritim.ritimcraw.data.timeline.TimelineOps
import com.ritim.ritimcraw.data.timeline.TimelineOps.TrimEdge
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.util.Format
import kotlin.math.roundToInt

/**
 * The timeline UI's pure geometry + gesture rules (Stage C UI, spec
 * TL-03/04/05/07): everything pixel↔frame that must be exact, extracted
 * from the composables so it is JVM-testable headless (the mission's
 * test rule — composables are owner-verified visually, the RULES are
 * tested). No Android imports.
 *
 * SCALE (TL-M3): pxPerFrame is a PARAMETER everywhere in this file —
 * the screen derives it from a saveable zoom ([TimelineZoom], pinch +
 * fit-to-screen; first open is the old 4dp/frame). v1's fixed scale made
 * every mapping a pure multiply/divide with no recompose feedback loop;
 * that stays true — zoom just changes the one multiplier, and the rules
 * here never needed to know. Gesture THRESHOLDS that used to be in
 * frames (the snap pull) are now defined on screen distance and
 * converted per scale ([snapThresholdFrames]).
 *
 * ROUNDING RULE: the model's timebase is whole FRAMES (Doubles that
 * land on the frame grid — see TimelineModel's TIMEBASE CONTRACT);
 * gestures land on whole PIXELS. [pxToFrame] and [dragDeltaFrames]
 * round through roundToInt, whose ties go toward the LATER frame
 * (+infinity), so a frame→px→frame round-trip returns the same frame
 * (locked by test) — a drag that ends where it started produces a
 * no-op edit, and the model's shrink-only trim guard sees positions it
 * can compare exactly.
 *
 * TWO GRIDS, ONE DELTA (the moved-clip rule): a clip's sourceRange and
 * timelineRange share one timebase but NOT one origin — after a move,
 * timelineRange.start != sourceRange.start. Gestures happen in
 * TIMELINE space (the screen), the model's trim positions are SOURCE
 * positions (TimelineOps.trim guards against sourceRange). The drag
 * functions here take a whole-frame DELTA and add it to the clip's own
 * current position, so the two grids never need a conversion — the
 * same delta is legal in both, exactly the model's trim contract
 * ("both edges move by the same delta").
 */
object TimelineGeometry {

    /** Frames → px. A frame maps to a continuous px offset. */
    fun frameToPx(frame: Double, pxPerFrame: Float): Float =
        (frame * pxPerFrame).toFloat()

    /**
     * Px → frames, rounded to the WHOLE frame the pixel sits in (the
     * nearest frame line, ties toward the later frame). The inverse of
     * [frameToPx] at frame lines: round-trips exactly.
     */
    fun pxToFrame(px: Float, pxPerFrame: Float): Double =
        (px / pxPerFrame).roundToInt().toDouble()

    /**
     * A drag's ACCUMULATED px → the whole-frame delta it means. Drags
     * accumulate deltas (not absolute positions), so this is the px→
     * frame rule applied to a delta: the same rounding, the same tie
     * behavior, and a zero-px drag is a 0-frame delta (a no-op).
     */
    fun dragDeltaFrames(deltaPx: Float, pxPerFrame: Float): Double =
        (deltaPx / pxPerFrame).roundToInt().toDouble()

    /**
     * A move drag's new timeline start (TL-03): the clip's current start
     * moved by the whole-frame delta, snapped to the project's edit
     * points (TL-07 — [candidates] is TimelineOps.snapCandidates of the
     * PRE-DRAG project, so the snap targets stay stable through the
     * gesture), kept >= 0 (the frame axis starts at frame 0). The same
     * function serves the mid-drag PREVIEW and the drop COMMIT — the
     * preview is exactly what the drop does, by construction.
     */
    fun moveDragStart(
        clip: TimelineClip,
        deltaFrames: Double,
        candidates: List<Double>,
        thresholdFrames: Double,
    ): Double =
        TimelineOps.snap(
            clip.timelineRange.start + deltaFrames,
            candidates,
            thresholdFrames,
        ).coerceAtLeast(0.0)

    /**
     * Which snap point a raw drag position LANDED on (TL-M2) — the
     * haptic snap-tick's data source, or null when the position floats
     * free (no candidate within [threshold]). This is [TimelineOps.snap]
     * asked as a question: the SAME loop, the SAME strict-inequality and
     * tie rules (a candidate at exactly [threshold] away only wins the
     * tie toward the earlier point), so the tick fires exactly when the
     * position the preview shows sticks to a magnet — never a second
     * opinion that could disagree with the rendered position.
     */
    fun snapAppliedTo(raw: Double, candidates: List<Double>, threshold: Double): Double? {
        var best = raw
        var bestDist = threshold
        var landed = false
        for (c in candidates) {
            val d = kotlin.math.abs(c - raw)
            if (d < bestDist || (d == bestDist && c < best)) {
                best = c
                bestDist = d
                landed = true
            }
        }
        return if (landed) best else null
    }

    /**
     * A trim drag's model position (TL-04): the edge's current SOURCE
     * position moved by the whole-frame delta, mapped to what the
     * model's shrink-only guard accepts. The rules, honestly:
     *   - a drag INTO the clip (a shrink) is the rounded position,
     *     clamped to the far edge's strictly-inside line (an over-drag
     *     past the far edge shrinks to the minimum 1-frame clip, the
     *     max legal shrink — the preview tracks the drag 1:1 until the
     *     boundary, no snap-back surprise);
     *   - a drag OUT of the clip (an EXTEND) has no legal meaning —
     *     the model refuses extending trims, so the honest preview is
     *     NO movement: the function returns the edge's CURRENT position,
     *     which the model also refuses (not strictly inside), so the
     *     commit is the history's recorded no-op;
     *   - null only when the clip has no legal trim at all (shorter
     *     than 2 frames — no strictly-inside frame line exists): the
     *     caller applies nothing.
     */
    fun trimDragPosition(
        clip: TimelineClip,
        edge: TrimEdge,
        deltaFrames: Double,
    ): Double? {
        // WP 3.2: a still has no source-duration limit — its edges EXTEND as
        // well as trim (the model clamps to 0 / the neighbours).
        if (StillClips.isFreeLength(clip)) return StillClips.trimDragPosition(clip, edge, deltaFrames)
        val range = clip.sourceRange
        // coerceIn throws when its window is empty (min > max) — the
        // sub-2-frame clip is checked BEFORE the call.
        if (range.end - range.start < 2.0) return null
        val current = when (edge) {
            TrimEdge.START -> range.start
            TrimEdge.END -> range.end
        }
        val target = current + deltaFrames
        val extending = when (edge) {
            TrimEdge.START -> target <= range.start
            TrimEdge.END -> target >= range.end
        }
        if (extending) return current
        return target.coerceIn(range.start + 1.0, range.end - 1.0)
    }

    /**
     * The edit a move drag commits (TL-03) — or null when the drag
     * moved nothing. The guard is load-bearing: TimelineOps.move
     * ALWAYS allocates a new project instance (even for a same-
     * position move), so the history's applied === before no-op rule
     * cannot catch a drop-at-origin — without this check a zero
     * drag would record a bogus undo step. Null here means the
     * gesture commits nothing, honestly.
     */
    fun moveEdit(
        clip: TimelineClip,
        newTimelineStart: Double,
        /** WP 3.2: the drop track (null or the clip's own = same track). */
        newTrackId: String? = null,
    ): TimelineEdit? {
        val track = newTrackId?.takeIf { it != clip.trackId }
        return if (newTimelineStart == clip.timelineRange.start && track == null) null
        else TimelineEdit.MoveClip(clip.id, newTimelineStart, track)
    }

    /**
     * The edit a trim drag commits (TL-04) — or null when there is
     * nothing to commit: null position (sub-2-frame clip) or the
     * EXTEND FREEZE (position equals the edge's current position).
     * The freeze is the model's refused trim; committing nothing is
     * the same end state as committing the refused edit (the history
     * records no either way) minus the pointless apply — and it keeps
     * the rule testable: a freeze NEVER creates an undo step.
     */
    fun trimEdit(
        clip: TimelineClip,
        edge: TrimEdge,
        position: Double?,
    ): TimelineEdit? {
        if (position == null) return null
        val current = when (edge) {
            TrimEdge.START -> clip.sourceRange.start
            TrimEdge.END -> clip.sourceRange.end
        }
        if (position == current) return null
        return TimelineEdit.TrimClip(clip.id, edge, position)
    }

    /**
     * TL-M4b TRIM TO PLAYHEAD: the edit that brings [clip]'s [edge] to the
     * playhead, or null when it is not legal / would change nothing. The
     * playhead is a TIMELINE frame, rounded to its whole frame (the rest
     * position is whole; a mid-scrub fraction never trims off-grid); the edge
     * moves by the delta between it and that frame — the SAME delta on both
     * grids (the "two grids, one delta" rule), so the source position is the
     * edge's current SOURCE position plus the delta. The rules, honestly:
     *   - the playhead must lie STRICTLY inside the clip's timeline range
     *     (outside = would extend, a model-refused trim; ON the edge = a
     *     no-op); both checks run on the rounded frame, so 100.4 on a clip
     *     starting at 100 is the edge, not an edit;
     *   - strictly inside both ends guarantees the clip keeps >= 1 frame
     *     (the model's own shrink-only guard agrees: TimelineOps.trim);
     *   - NaN/infinite playhead or a missing clip -> null.
     * The linked audio follows inside TimelineOps.trim (same edge, same delta);
     * the edit is ONE history step. Enable state of the toolbar tool = non-null.
     */
    fun trimToPlayheadEdit(
        clip: TimelineClip?,
        edge: TrimEdge,
        playheadFrame: Double,
    ): TimelineEdit? {
        if (clip == null || !playheadFrame.isFinite()) return null
        val target = Math.round(playheadFrame).toDouble()
        val t = clip.timelineRange
        if (target <= t.start || target >= t.end) return null
        val s = clip.sourceRange
        val position = when (edge) {
            TrimEdge.START -> s.start + (target - t.start)
            TrimEdge.END -> s.end - (t.end - target)
        }
        return TimelineEdit.TrimClip(clip.id, edge, position)
    }

    /**
     * TL-M4a follow-up F5: the furthest start a MOVE drag may put a clip at:
     * the COMMITTED project's length (frozen at gesture start — the preview's
     * own length grows with the dragged clip, which is exactly the runaway
     * being closed) plus one viewport of frames, so a clip can be dragged past
     * the end into open space but never chases itself forever. Degenerate
     * inputs read as 0.
     */
    fun moveStartLimit(committedLength: Double, viewportFrames: Double): Double {
        val len = if (committedLength.isFinite() && committedLength > 0.0) committedLength else 0.0
        val vp = if (viewportFrames.isFinite() && viewportFrames > 0.0) viewportFrames else 0.0
        return len + vp
    }

    /** A move drag's start held to 0..[moveStartLimit] (NaN -> 0). */
    fun clampMoveStart(start: Double, committedLength: Double, viewportFrames: Double): Double {
        if (start.isNaN()) return 0.0
        return start.coerceIn(0.0, moveStartLimit(committedLength, viewportFrames))
    }

    /**
     * TL-M4a follow-up F8: the ruler band's height in px — the minimum, or the
     * playhead timecode's measured line height plus [paddingPx] of air when
     * a big font scale makes that taller (fontScale 2.0 clipped the fixed
     * 36dp band). Garbage text heights fall back to the minimum.
     */
    fun rulerHeightPx(textHeightPx: Float, minPx: Float, paddingPx: Float): Float {
        val pad = if (paddingPx.isFinite() && paddingPx > 0f) paddingPx else 0f
        val text = if (textHeightPx.isFinite() && textHeightPx > 0f) textHeightPx else 0f
        return kotlin.math.max(minPx, text + pad)
    }

    /**
     * TL-M4b: the lane height (dp) of the two track-density states. NORMAL is
     * the TL-M2 look (56dp lane, 48dp clip); COMPACT is a lower, denser strip.
     */
    fun laneHeightDp(compact: Boolean): Float = if (compact) COMPACT_LANE_DP else NORMAL_LANE_DP

    /** A clip block's height (dp) inside a lane of [laneDp]: 4dp of air each side. */
    fun clipHeightDp(laneDp: Float): Float = laneDp - 2f * LANE_CLIP_INSET_DP

    private const val NORMAL_LANE_DP = 56f
    private const val COMPACT_LANE_DP = 40f
    private const val LANE_CLIP_INSET_DP = 4f

    /**
     * The operation row's enable rules (TL-03/04/05): which actions a
     * selection + playhead state makes legal. Pure booleans, tested:
     *   - Split needs a selected clip AND a playhead strictly inside
     *     its timelineRange (the model refuses an edge/outside split —
     *     TimelineOps.split returns null — so the button says so).
     *   - Duplicate/Remove need only a selection (the trim gesture
     *     itself re-validates every drag frame through
     *     [trimDragPosition]).
     */
    fun canSplit(clip: TimelineClip?, playheadFrame: Double): Boolean {
        val c = clip ?: return false
        return playheadFrame > c.timelineRange.start && playheadFrame < c.timelineRange.end
    }

    fun canEdit(clip: TimelineClip?): Boolean = clip != null

    /**
     * The append position for a NEW clip on a track: after the last
     * clip on that track (0 for an empty lane) — the standard editing-
     * timeline append, so Add never overlaps existing content.
     */
    fun appendStart(project: TimelineProject, trackId: String): Double =
        project.clips
            .filter { it.trackId == trackId }
            .maxOfOrNull { it.timelineRange.end }
            ?: 0.0

    /**
     * The duration a NEW clip gets: the source's real frame count when
     * the stats pass has probed it, else the placeholder below. The
     * placeholder is honest about being a placeholder: the owner can
     * trim/split it like any clip, and when the device probe lands the
     * real count replaces it at the source's next add.
     */
    const val UNKNOWN_DURATION_FRAMES = 90.0

    fun addDuration(sourceFrameCount: Int): Double =
        if (sourceFrameCount > 0) sourceFrameCount.toDouble() else UNKNOWN_DURATION_FRAMES

    /**
     * WP 3.0: a NEW video clip's length on the PROJECT grid, through SECONDS —
     * the source's frames last frameCount / sourceFps s, which is
     * round(seconds * projectRate) project frames (at least 1). This is what
     * the export's source mapping (pos * sourceFps / projectRate) needs to
     * reach the source's last frame: a 30 fps source in a 60 fps project gets
     * twice its frame count, not its frame count (the WP 2.4 bug). The rate is
     * the measured fps, else derived from [durationUs] (last - first pts:
     * (n - 1) intervals); neither known -> the old frame-count rule.
     */
    fun addDuration(
        sourceFrameCount: Int,
        sourceFps: Double?,
        durationUs: Long,
        projectRate: com.ritim.ritimcraw.data.timeline.FrameRate,
    ): Double {
        if (sourceFrameCount <= 0) return UNKNOWN_DURATION_FRAMES
        val fps = sourceFps?.takeIf { it.isFinite() && it > 0.0 }
            ?: if (sourceFrameCount > 1 && durationUs > 0L) (sourceFrameCount - 1) * 1_000_000.0 / durationUs else null
        if (fps == null) return sourceFrameCount.toDouble()
        val frames = Math.rint(projectRate.secondsToFrame(sourceFrameCount / fps))
        return maxOf(1.0, frames)
    }

    /**
     * The ruler's tick plan (TL-17): major ticks every [majorStepFrames]
     * with their labels, minor ticks every major/2. The ruler spans
     * 0..resolveLength(project) — the model's own length rule, never a
     * UI guess.
     */
    data class RulerTick(val frame: Double, val major: Boolean)

    fun rulerTicks(lengthFrames: Double, majorStepFrames: Int): List<RulerTick> {
        if (lengthFrames <= 0.0 || majorStepFrames <= 0) return emptyList()
        val ticks = ArrayList<RulerTick>()
        val half = majorStepFrames / 2.0
        var f = 0.0
        while (f <= lengthFrames) {
            ticks.add(RulerTick(f, major = true))
            if (f + half <= lengthFrames) {
                ticks.add(RulerTick(f + half, major = false))
            }
            f += majorStepFrames
        }
        return ticks
    }

    /**
     * LEGACY (TL-M3): the screen's ruler now uses the time-aligned
     * [majorStepFramesFor] ladder + [labelStyleFor]/[timeLabelText];
     * this frame-count ladder and [labelFieldsFor]/[majorLabelText]
     * stay as the earlier API (their tests still lock it).
     *
     * The major tick step for a ruler at [pxPerFrame]: the smallest
     * step from the 1-2-5 decade ladder whose major ticks are at least
     * [minMajorPx] apart on screen (the caller passes its measured
     * label width, so labels never collide). The ladder's steps stay
     * round numbers a user can read at a glance.
     */
    private val MAJOR_LADDER = intArrayOf(
        1, 2, 5, 10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10000,
    )

    fun majorStepFor(pxPerFrame: Float, minMajorPx: Float = 64f): Int {
        for (step in MAJOR_LADDER) {
            if (frameToPx(step.toDouble(), pxPerFrame) >= minMajorPx) return step
        }
        return MAJOR_LADDER.last()
    }

    /**
     * The label precision a major tick carries (owner device feedback
     * 2026-11-13: "saniye salieseler birbirine karışıyor, kötü görüntü"
     * — the full-timecode labels crowd into an unreadable mess at dense
     * scales). The 1-2-5 ladder already picks the step; the LABEL drops
     * the fields the step cannot resolve:
     *
     *  - [LabelFields.FULL] — HH:MM:SS:FF, the fixed 4-field timecode:
     *    only when the timeline itself runs an hour or longer (any
     *    shorter regime wraps at the hour — Format's 2-field MM is
     *    minutes-within-hour, so "01:00" would mark both the 1-minute
     *    and the 61-minute major — ambiguity, not clutter).
     *  - [LabelFields.MM_SS] — MM:SS: the default for sub-hour
     *    timelines at steps of a second and up — the salise (frame)
     *    field is pure noise at this density, and the wall-clock
     *    reading is what an editor scrubs by.
     *  - [LabelFields.FRAMES] — the bare FRAME NUMBER on the project
     *    grid, for sub-second steps (a high-fps clip at a dense step):
     *    the second is not the step, so the moving digits — frames —
     *    are the label. Frame numbers never wrap, so they stay
     *    unambiguous at any length; the colon-less shape is its own
     *    visual distinction from the timecode regimes.
     *
     * The regime is a function of the STEP and the ruler's SPAN, never
     * of the individual tick: one ruler never mixes label SHAPES (a
     * colon-less frame count never sits beside an MM:SS), and tnum
     * keeps the digits from reflowing within a shape (DESIGN.md
     * Typography). A FRAMES label still grows a digit at each decade
     * boundary (99 -> 100) — rare, gradual, and dwarfed by the
     * label-spacing gutter.
     */
    enum class LabelFields { FRAMES, MM_SS, FULL }

    /**
     * The label regime for a ruler: [majorStepFrames] is the ladder's
     * step at [fps] (typically from [majorStepFor]),
     * [timelineLengthFrames] the ruler's span. Pure — the composable
     * renders exactly this shape; see [LabelFields] for the rationale.
     */
    fun labelFieldsFor(
        majorStepFrames: Int,
        fps: Int,
        timelineLengthFrames: Double = 0.0,
    ): LabelFields {
        val safeFps = if (fps <= 0) Format.DEFAULT_FPS else fps
        val stepSeconds = majorStepFrames.toDouble() / safeFps
        val timelineHours = timelineLengthFrames / safeFps / 3600.0
        return when {
            timelineHours >= 1.0 -> LabelFields.FULL
            stepSeconds < 1.0 -> LabelFields.FRAMES
            else -> LabelFields.MM_SS
        }
    }

    /**
     * The text of one major tick's label at [ptsUs] in the regime
     * [fields] (typically from [labelFieldsFor]) at [fps]:
     * MM_SS renders Format's 2-field adaptive timecode (MM:SS), FULL
     * the fixed 4-field HH:MM:SS:FF, FRAMES the bare frame number
     * (the frame ON the tick — the project-grid integer the ruler
     * ticks are actually drawn on, not a re-derived one, so a frame
     * line and its label can never disagree). Locale.ROOT and tnum
     * come from the house Format / the caller's style.
     */
    fun majorLabelText(
        ptsUs: Long,
        fps: Int,
        fields: LabelFields,
        tickFrame: Double = 0.0,
    ): String = when (fields) {
        LabelFields.MM_SS -> Format.adaptiveTimecode(ptsUs, fps, 2)
        LabelFields.FULL -> Format.formatTimecode(ptsUs, fps)
        LabelFields.FRAMES -> tickFrame.toLong().toString()
    }

    // -----------------------------------------------------------------
    // TL-M3: the TIME-ALIGNED, zoom-aware ruler
    // -----------------------------------------------------------------

    /**
     * One ruler label's shape: [showHours] puts an `H:` field in front
     * (decided by the TIMELINE's span, so one ruler never mixes label
     * shapes), [fractionDigits] is the sub-second field's width — 0 for
     * none, 2 for centiseconds ("salise"), 3 for milliseconds (only when
     * one frame is shorter than a centisecond, fps > 100, so adjacent
     * labels stay distinct). THE OWNER'S RULE, enforced by
     * construction in [labelStyleFor]: fractionDigits > 0 ONLY while the
     * major step is below one second.
     */
    data class RulerLabelStyle(val showHours: Boolean, val fractionDigits: Int)

    private val SECOND_STEPS = intArrayOf(
        1, 2, 5, 10, 15, 30, 60, 120, 300, 600, 900, 1800, 3600, 7200, 18000, 36000,
    )

    /**
     * The ruler's major-step candidates in FRAMES at [fps], ascending:
     * the sub-second ones (1, 2, 5, 10 frames, plus quarter- and
     * half-second when they land on whole frames) then the wall-clock
     * ladder 1s 2s 5s 10s 15s 30s 1m 2m 5m 10m 15m 30m 1h 2h 5h 10h.
     * Every candidate >= 1 second is a whole number of seconds
     * (frames % fps == 0), so those majors ALWAYS sit on round
     * second/minute boundaries — the 1-2-5-in-frames ladder this
     * replaces drifted off them (50 frames at 30fps = 1.67s).
     */
    fun rulerStepCandidatesFrames(fps: Int): List<Int> {
        val safeFps = if (fps <= 0) Format.DEFAULT_FPS else fps
        val sub = sortedSetOf(1, 2, 5, 10)
        if (safeFps % 4 == 0) sub.add(safeFps / 4)
        if (safeFps % 2 == 0) sub.add(safeFps / 2)
        val out = ArrayList<Int>()
        sub.filter { it < safeFps }.forEach { out.add(it) }
        SECOND_STEPS.forEach { out.add(it * safeFps) }
        return out
    }

    /**
     * The label shape for a major step ([stepFrames] at [fps]) on a
     * timeline [lengthFrames] long — see [RulerLabelStyle]. Regimes:
     * FAR/MID (step >= 1s): `M:SS` (or `H:MM:SS` on an hour+ timeline),
     * NO sub-second field, ever; NEAR (step < 1s): the same plus `.cc`
     * (centiseconds; `.mmm` above 100fps).
     *
     * Sub-second display choice (documented): CENTISECONDS rather than
     * `+12f` frame offsets — the owner asked for "salise", a time unit
     * reads the same at 24/30/60fps (frame offsets would restart every
     * second and need the fps to interpret), and the label is a plain
     * sibling of the M:SS shape instead of a second notation.
     */
    fun labelStyleFor(stepFrames: Int, fps: Int, lengthFrames: Double): RulerLabelStyle {
        val safeFps = if (fps <= 0) Format.DEFAULT_FPS else fps
        val hours = lengthFrames.isFinite() && lengthFrames / safeFps >= 3600.0
        val digits = when {
            stepFrames >= safeFps -> 0
            stepFrames.toLong() * 100 >= safeFps -> 2
            else -> 3
        }
        return RulerLabelStyle(showHours = hours, fractionDigits = digits)
    }

    /**
     * The spacing a label of [style] needs between majors, as a
     * char-count scale of [basePx] (the measured width + gutter of the
     * plain `M:SS` label, 4 chars): `0:00.00` is 7 chars, `0:00:00` 7,
     * `0:00:00.00` 10. The composable passes a MEASURED width per style
     * through [majorStepFramesFor]'s lambda instead when it can; this is
     * the pure default (and what the tests use).
     */
    fun defaultMinMajorPx(style: RulerLabelStyle, basePx: Float): Float {
        var chars = 4 // M:SS
        if (style.showHours) chars += 3 // H: + one more digit field "0:00:00"
        if (style.fractionDigits > 0) chars += 1 + style.fractionDigits
        return basePx * chars / 4f
    }

    /**
     * The major step (in FRAMES) for a ruler at [pxPerFrame]: the
     * smallest [rulerStepCandidatesFrames] candidate whose majors are
     * at least [minMajorPxFor]`(style)` apart on screen — the spacing
     * budget depends on the label the candidate would carry (a
     * `0:00.33` needs more room than a `0:05`). The top candidate is the
     * fallback.
     */
    fun majorStepFramesFor(
        pxPerFrame: Float,
        fps: Int,
        lengthFrames: Double,
        minMajorPxFor: (RulerLabelStyle) -> Float,
    ): Int {
        val candidates = rulerStepCandidatesFrames(fps)
        if (!pxPerFrame.isFinite() || pxPerFrame <= 0f) return candidates.last()
        for (step in candidates) {
            val style = labelStyleFor(step, fps, lengthFrames)
            if (step * pxPerFrame >= minMajorPxFor(style)) return step
        }
        return candidates.last()
    }

    /**
     * The text of one major tick's label (see [labelStyleFor]): the
     * tick's frame on the project grid → `M:SS`, `H:MM:SS`, optionally
     * `.cc`/`.mmm`. The time is rounded to the label's own precision
     * IN WHOLE UNITS before splitting, so a rounding carry (0.996s →
     * "1.00") rolls into the seconds/minutes instead of printing ".100".
     * Locale-free by construction (plain digits).
     */
    fun timeLabelText(frame: Double, fps: Int, style: RulerLabelStyle): String {
        val safeFps = if (fps <= 0) Format.DEFAULT_FPS else fps
        val digits = style.fractionDigits.coerceIn(0, 3)
        val unitsPerSecond = when (digits) {
            0 -> 1L
            2 -> 100L
            3 -> 1000L
            else -> 10L
        }
        val safeFrame = if (frame.isFinite() && frame > 0.0) frame else 0.0
        val totalUnits = Math.round(safeFrame * unitsPerSecond / safeFps)
        val totalSeconds = totalUnits / unitsPerSecond
        val frac = totalUnits % unitsPerSecond
        val seconds = totalSeconds % 60
        val totalMinutes = totalSeconds / 60
        val sb = StringBuilder()
        if (style.showHours) {
            sb.append(totalMinutes / 60).append(':')
            sb.append((totalMinutes % 60).toString().padStart(2, '0'))
        } else {
            sb.append(totalMinutes)
        }
        sb.append(':').append(seconds.toString().padStart(2, '0'))
        if (digits > 0) sb.append('.').append(frac.toString().padStart(digits, '0'))
        return sb.toString()
    }

    // -----------------------------------------------------------------
    // TL-M4a: the playhead's frame-accurate timecode
    // -----------------------------------------------------------------

    /**
     * A frame-accurate timecode split for display: [main] is `M:SS` (or
     * `H:MM:SS` from an hour up), [frames] the frame within the second,
     * zero-padded to [frameDigits] — the Premiere-style `0:12` + small `03`.
     */
    data class TimecodeParts(val main: String, val frames: String)

    /**
     * The width of the frame field for [fps]: enough digits for the highest
     * frame index (fps - 1), at least two — so the field never changes width
     * while the playhead runs (120fps needs three, 24/30/60 two).
     */
    fun frameDigits(fps: Int): Int {
        val safeFps = if (fps <= 0) Format.DEFAULT_FPS else fps
        return maxOf(2, (safeFps - 1).toString().length)
    }

    /**
     * The playhead's timecode at [frame] on a [fps] grid. The playhead
     * read-out is the FRAME-ACCURATE tool, so the frame field shows at every
     * zoom (the "sub-second only when zoomed far in" rule belongs to the
     * ruler's own labels, [labelStyleFor]). A fractional mid-scrub frame
     * reads the nearest whole frame (the rest position is always whole);
     * rounding carries into the seconds, never printing a frame field equal
     * to fps. NaN / negative frames read zero, a non-positive fps the house
     * default. Locale-free (plain digits).
     */
    fun timecodeParts(frame: Double, fps: Int): TimecodeParts {
        val safeFps = if (fps <= 0) Format.DEFAULT_FPS else fps
        val whole = if (frame.isFinite() && frame > 0.0) Math.round(frame) else 0L
        val totalSeconds = whole / safeFps
        val frameInSecond = whole % safeFps
        val seconds = totalSeconds % 60
        val totalMinutes = totalSeconds / 60
        val main = StringBuilder()
        if (totalMinutes >= 60) {
            main.append(totalMinutes / 60).append(':')
            main.append((totalMinutes % 60).toString().padStart(2, '0'))
        } else {
            main.append(totalMinutes)
        }
        main.append(':').append(seconds.toString().padStart(2, '0'))
        return TimecodeParts(
            main = main.toString(),
            frames = frameInSecond.toString().padStart(frameDigits(safeFps), '0'),
        )
    }

    /** [timecodeParts] as one string: `M:SS ff` / `H:MM:SS ff`. */
    fun timecodeText(frame: Double, fps: Int): String {
        val p = timecodeParts(frame, fps)
        return p.main + " " + p.frames
    }

    /**
     * How many minor intervals one major step is split into: the first
     * of 4, 5, 2, 3 that divides [stepFrames] evenly (minors on whole
     * frames, aligned to the majors) AND keeps the minor spacing at or
     * above [minMinorPx]; 1 (no minors) otherwise.
     */
    fun minorDivisionsFor(stepFrames: Int, pxPerFrame: Float, minMinorPx: Float): Int {
        if (stepFrames <= 1 || !pxPerFrame.isFinite() || pxPerFrame <= 0f) return 1
        for (d in intArrayOf(4, 5, 2, 3)) {
            if (stepFrames % d == 0 && (stepFrames / d) * pxPerFrame >= minMinorPx) return d
        }
        return 1
    }

    /**
     * The ticks inside [fromFrame, toFrame] (clipped to 0..[lengthFrames]):
     * majors at multiples of [stepFrames], minors at multiples of
     * stepFrames/[divisions] — all on whole frames. Windowed so a long,
     * zoomed-in ruler plans only what the screen can see, not every
     * tick of a 200000px canvas. [divisions] must divide the step (as
     * [minorDivisionsFor] guarantees); otherwise it degrades to 1.
     */
    fun rulerTicksIn(
        lengthFrames: Double,
        stepFrames: Int,
        divisions: Int,
        fromFrame: Double,
        toFrame: Double,
    ): List<RulerTick> {
        val ticks = ArrayList<RulerTick>()
        forEachRulerTick(lengthFrames, stepFrames, divisions, fromFrame, toFrame) { frame, major ->
            ticks.add(RulerTick(frame, major))
        }
        return ticks
    }

    /**
     * [rulerTicksIn]'s walk WITHOUT the list: the center-fixed ruler
     * repaints on every playhead change (every frame during playback), and
     * a fresh list per paint is exactly the per-frame allocation the
     * playback path must not have. Inline, so [action] allocates nothing
     * either. Same window rule: clipped to 0..[lengthFrames], majors at
     * multiples of [stepFrames], minors at stepFrames/[divisions].
     */
    inline fun forEachRulerTick(
        lengthFrames: Double,
        stepFrames: Int,
        divisions: Int,
        fromFrame: Double,
        toFrame: Double,
        action: (frame: Double, major: Boolean) -> Unit,
    ) {
        if (!lengthFrames.isFinite() || lengthFrames <= 0.0 || stepFrames <= 0) return
        if (!fromFrame.isFinite() || !toFrame.isFinite()) return
        val d = if (divisions >= 1 && stepFrames % divisions == 0) divisions else 1
        val sub = stepFrames / d
        val lo = maxOf(fromFrame, 0.0)
        val hi = minOf(toFrame, lengthFrames)
        if (hi < lo) return
        val first = Math.ceil(lo / sub).toLong()
        val last = Math.floor(hi / sub).toLong()
        var i = first
        while (i <= last) {
            action((i * sub).toDouble(), (i * sub) % stepFrames == 0L)
            i++
        }
    }

    /** A half-open-free frame window (inclusive both ends). */
    data class FrameWindow(val start: Double, val end: Double)

    /**
     * The snap pull as a CONSTANT ON-SCREEN DISTANCE converted to frames
     * at the current scale (TL-M3: the old fixed 2-frame threshold is
     * 8dp at the default zoom but 128dp at max zoom and a sliver when
     * zoomed out). A non-positive/NaN scale or distance answers the old
     * 2-frame threshold.
     */
    fun snapThresholdFrames(pxPerFrame: Float, thresholdPx: Float): Double {
        if (!pxPerFrame.isFinite() || pxPerFrame <= 0f ||
            !thresholdPx.isFinite() || thresholdPx <= 0f
        ) {
            return 2.0
        }
        return thresholdPx.toDouble() / pxPerFrame
    }

    /**
     * TL-M4a: where a trim drag's dragged edge LANDS on the playhead, or
     * null when it floats free. The centre-fixed playhead makes "bring this
     * edge to the playhead" the natural precision tool, so the dragged edge
     * (its TIMELINE position after [deltaFrames] — the playhead lives in
     * timeline space; the delta is legal in the source grid too, see the
     * "two grids, one delta" rule above) sticks to the WHOLE frame the
     * playhead rests on when within [thresholdFrames]. Same loop and tie
     * rule as every other snap ([snapAppliedTo]); TL-M2's trim had no snap
     * candidate. A degenerate playhead/threshold never snaps.
     */
    fun trimSnapLanding(
        clip: TimelineClip,
        edge: TrimEdge,
        deltaFrames: Double,
        playheadFrame: Double,
        thresholdFrames: Double,
    ): Double? {
        if (!playheadFrame.isFinite() || !thresholdFrames.isFinite() || thresholdFrames <= 0.0) {
            return null
        }
        val edgePos = when (edge) {
            TrimEdge.START -> clip.timelineRange.start
            TrimEdge.END -> clip.timelineRange.end
        }
        val target = Math.round(playheadFrame).toDouble()
        return snapAppliedTo(edgePos + deltaFrames, listOf(target), thresholdFrames)
    }

    /**
     * The delta to feed [trimDragPosition] once the playhead snap
     * ([trimSnapLanding]) is applied: the raw [deltaFrames] when the edge
     * floats free, else the delta that puts the edge exactly on the
     * landing frame.
     */
    fun trimDeltaSnappedToPlayhead(
        clip: TimelineClip,
        edge: TrimEdge,
        deltaFrames: Double,
        playheadFrame: Double,
        thresholdFrames: Double,
    ): Double {
        val landed = trimSnapLanding(clip, edge, deltaFrames, playheadFrame, thresholdFrames)
            ?: return deltaFrames
        val edgePos = when (edge) {
            TrimEdge.START -> clip.timelineRange.start
            TrimEdge.END -> clip.timelineRange.end
        }
        return landed - edgePos
    }

    /**
     * The clips of one track, ordered left→right by timelineRange.start
     * (the model's clips list is encounter order; the TimelineProject
     * KDoc's own display rule).
     */
    fun trackClips(project: TimelineProject, trackId: String): List<TimelineClip> =
        project.clips
            .filter { it.trackId == trackId }
            .sortedBy { it.timelineRange.start }
}
