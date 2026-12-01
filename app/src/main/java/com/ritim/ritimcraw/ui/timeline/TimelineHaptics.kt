package com.ritim.ritimcraw.ui.timeline

import kotlin.math.max
import kotlin.math.min

/**
 * TL-M2: the timeline's haptic TRIGGER rules (pure, JVM-testable — the
 * haptic calls themselves are owner device tests, this codebase's split:
 * the RULE is tested headless, the wiring is device-verified).
 *
 * Klipp's Haptics discipline (its Timeline's tick) taken as a CONCEPT and
 * ported onto Ritimcraw's own gesture layer: Klipp drives a View-level
 * HapticFeedbackConstants chain, Ritimcraw drives Compose's
 * LocalHapticFeedback with the same fallback chain ThemeSlider already
 * uses (ui 1.7.3 has no SegmentTick — TextHandleMove is the tick). The
 * TRIGGERS are what this object owns:
 *
 *  - SNAP TICK ([shouldTick]): while a move/trim drag runs, the moment
 *    the clip's snapped position changes TO a snap point (Klipp's
 *    `lastSnap != point && point != null` rule). A drag that stays inside
 *    the same snap zone is silent; leaving a zone is silent (a release,
 *    not a landing); null→null (no snap anywhere near) is silent.
 *
 *  - SCRUB EDGE TICK ([crossedEdge]): while scrubbing the ruler, the
 *    playhead crossing a clip edge (Klipp's `it > lo && it <= hi` rule,
 *    on the min/max interval so it fires in BOTH directions). An edge
 *    exactly at the PREVIOUS frame is excluded (it was announced when it
 *    was landed on); an edge exactly at the NEW frame is included (the
 *    crossing completes on arrival); many edges inside one big jump are
 *    one event — the caller ticks once, not per edge.
 *
 * No Android imports: the composables hand the haptic CALL in (they own
 * LocalHapticFeedback), this object only decides WHEN.
 */
object TimelineHaptics {

    /**
     * Does a snap-point change during a drag deserve a tick?
     * True only when a NEW non-null snap point was landed on (the first
     * landing null→point, or a jump point→different point). False for
     * null→null, point→same point (still inside the zone), and
     * point→null (left the zone — no landing happened).
     */
    fun shouldTick(previousSnap: Double?, newSnap: Double?): Boolean =
        newSnap != null && previousSnap != newSnap

    /**
     * Did the playhead cross an edge between [from] and [to]?
     * The interval is direction-free (min/max), matching Klipp's
     * `it > lo && it <= hi`: exclusive at the old position, inclusive at
     * the new one. An empty edge list is honestly false.
     */
    fun crossedEdge(from: Double, to: Double, edges: List<Double>): Boolean {
        val lo = min(from, to)
        val hi = max(from, to)
        return edges.any { it > lo && it <= hi }
    }

    /**
     * TL-M3 ZOOM LIMIT TICK: does a zoom step deserve a tick? Only on
     * ENTERING a limit ([TimelineZoom.Limit.MIN]/[TimelineZoom.Limit.MAX]
     * after a different state) — a pinch that keeps pushing against the
     * wall stays silent (no spam), leaving the wall is silent, and
     * re-entering after leaving ticks again. The caller keeps the
     * previous limit in a plain (non-recomposing) variable.
     */
    fun shouldLimitTick(previous: TimelineZoom.Limit, now: TimelineZoom.Limit): Boolean =
        now != TimelineZoom.Limit.NONE && now != previous

    /**
     * TL-M4b FRAME-STEP BOUNDARY TICK: does a frame step deserve a tick?
     * Only on ARRIVING at an end of the timeline (0 going back, the last frame
     * going forward — [TimelineFrameStep.atBoundary]): a hold that keeps
     * auto-repeating against the wall stays silent (no per-step spam), and
     * every ordinary mid-timeline step is silent too. The caller keeps the
     * previous at-boundary state in a plain (non-recomposing) variable per
     * press; a fresh press starts from "not at the boundary", so a tap on the
     * wall itself ticks once — the "that is the end" answer.
     */
    fun shouldBoundaryTick(wasAtBoundary: Boolean, nowAtBoundary: Boolean): Boolean =
        nowAtBoundary && !wasAtBoundary
}
