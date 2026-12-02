package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.engine.PreviewTiers
import kotlin.math.abs

/**
 * BUG-TL1 — the timeline's paused/scrub preview render policy (pure, JVM-testable).
 *
 * THE BUG THIS REPLACES: the screen's paused-render effect started ONE render
 * per playhead frame (keyed on the clip frame). The session's render is a plain
 * `suspendCoroutine` onto the single FIFO preview-engine thread — it cannot be
 * cancelled and nothing can dequeue it — so a scrub/fling of N frames queued N
 * full-res (1280) renders, and after the finger stopped they all finished IN
 * ORDER and each one painted: the preview "played" the scrub back, late.
 *
 * THE POLICY (the editor's RenderGate shape: one running + one pending, newest
 * wins; and its SliderTiers shape: cheap tier while moving, full tier on rest):
 *  - ONE render in flight at a time; while it runs, newer requests only
 *    overwrite the single "desired" target — intermediate frames are never
 *    rendered ([next] always answers the NEWEST desired frame).
 *  - A change that follows another within [quietMs] is a BURST. A scrub/fling
 *    jump renders at the DRAG tier (cheap, `DRAG` class — an ENCODED clip's
 *    DRAG snaps to the previous keyframe). A change of exactly ONE source
 *    frame (a held frame-step: repeats at 100/50 ms are inside the window)
 *    renders at the STEP tier: the exact-frame decode class at playback size,
 *    so holding a step button never freezes the picture on a keyframe (audit).
 *    A change after a quiet gap (a tap, one frame step, the open landing)
 *    renders straight at the SETTLE tier — one render, no follow-up.
 *  - When the burst goes quiet ([quietMs] with no change) the desired frame
 *    settles ONCE at the SETTLE tier (full paused quality).
 *  - A frame already shown at a tier >= the wanted one is never re-rendered.
 *  - A landed result is published only if it is not foreign (same source as the
 *    desired clip) and either still the desired frame or a DRAG frame (live
 *    scrub feedback: never starve the screen while the finger keeps moving).
 *    A stale SETTLE result is dropped — a newer target owns the screen (a
 *    stale STEP frame is painted like DRAG: live feedback while holding).
 *
 * Main-thread confined (the pump calls it from one coroutine + the effect).
 */
class PreviewRequestPolicy(private val quietMs: Long = SETTLE_QUIET_MS) {

    /**
     * What to render: the source's clip identity + the source frame + (WP 5.3) the colour key — the
     * clip/project grade's render-cache part (TimelinePreviewColor): a colour change is a new target, so
     * a frame rendered with the old grade is never shown as current.
     */
    data class Target(val sourceId: String, val sourceFrame: Int, val colorKey: Int = 0)

    /**
     * The render tiers, cheapest first (the order is the quality order the
     * "already shown at a tier >= the wanted one" rule compares): [DRAG]
     * while scrubbing, [STEP] for single-frame steps (exact frame, playback
     * size), [SETTLE] at rest (exact frame, full paused quality).
     */
    enum class Tier(val maxDim: Int, val renderClass: PreviewTiers.RenderClass) {
        DRAG(PreviewTiers.PLAYBACK_MAX_DIM, PreviewTiers.RenderClass.DRAG),
        STEP(PreviewTiers.PLAYBACK_MAX_DIM, PreviewTiers.RenderClass.SETTLE),
        SETTLE(PreviewTiers.PAUSED_MAX_DIM, PreviewTiers.RenderClass.SETTLE),
    }

    sealed interface Decision {
        /** Nothing to do until the next request. */
        data object Idle : Decision

        /** Nothing to render now; re-ask in [ms] (the settle debounce). */
        data class WaitMs(val ms: Long) : Decision

        /** Render [target] at [tier] now. */
        data class Render(val target: Target, val tier: Tier) : Decision
    }

    private var desired: Target? = null
    private var shown: Target? = null
    private var shownTier: Tier = Tier.DRAG
    private var failed: Pair<Target, Tier>? = null
    private var lastChangeMs = NEVER
    private var burst = false
    private var burstTier: Tier = Tier.DRAG

    /** The frame the screen should be showing (null = nothing / black / held). */
    val desiredTarget: Target? get() = desired

    /**
     * The newest wanted frame at [nowMs]; null = black (a gap) — the caller
     * paints black itself. Idempotent for an unchanged target (an effect
     * re-firing with the same frame renders nothing new).
     */
    fun request(target: Target?, nowMs: Long) {
        if (target == desired) return
        val previous = desired
        burst = target != null && lastChangeMs != NEVER && nowMs - lastChangeMs < quietMs
        burstTier = if (target != null && previous != null &&
            target.sourceId == previous.sourceId &&
            abs(target.sourceFrame - previous.sourceFrame) == 1
        ) {
            Tier.STEP
        } else {
            Tier.DRAG
        }
        lastChangeMs = nowMs
        desired = target
        failed = null
        if (target == null) {
            shown = null
        }
    }

    /**
     * Playback owns the screen (or the session is changing): forget the
     * target AND the shown frame (the playback loop paints over it, so the
     * old "shown" is no longer true) — any in-flight result is dropped by
     * [shouldPublish], and the next request renders fresh.
     */
    fun hold() {
        desired = null
        shown = null
        failed = null
        burst = false
        burstTier = Tier.DRAG
        lastChangeMs = NEVER
    }

    /** What the pump does next at [nowMs]. */
    fun next(nowMs: Long): Decision {
        val d = desired ?: return Decision.Idle
        val sinceChange = if (lastChangeMs == NEVER) quietMs else nowMs - lastChangeMs
        val quiet = sinceChange >= quietMs
        val want = if (burst && !quiet) burstTier else Tier.SETTLE
        val satisfied = (shown == d && shownTier.ordinal >= want.ordinal) ||
            failed == (d to want)
        if (satisfied) {
            // A burst-tier (DRAG/STEP) satisfied frame still owes its settle when it goes quiet.
            return if (want != Tier.SETTLE) Decision.WaitMs(quietMs - sinceChange) else Decision.Idle
        }
        return Decision.Render(d, want)
    }

    /** Whether a landed render of [rendered] at [tier] may be painted. */
    fun shouldPublish(rendered: Target, tier: Tier): Boolean {
        val d = desired ?: return false
        if (rendered.sourceId != d.sourceId) return false
        return rendered == d || tier != Tier.SETTLE
    }

    /** Bookkeeping after a render finished ([published] = it was painted). */
    fun onRendered(rendered: Target, tier: Tier, ok: Boolean, published: Boolean) {
        if (!ok) {
            // A failed render must not spin: skip this (frame, tier) until the target changes.
            if (rendered == desired) failed = rendered to tier
            return
        }
        if (published) {
            shown = rendered
            shownTier = tier
        }
    }

    companion object {
        /**
         * Silence that ends a burst and triggers the settle. 120 ms: shorter
         * than a deliberate pause (so the sharp frame lands by ~250 ms after
         * the finger stops, one in-flight render + the settle render
         * included), longer than a scrub's inter-frame gap (~16 ms) and a
         * held frame-step's repeat, so a moving playhead never settles
         * mid-motion.
         */
        const val SETTLE_QUIET_MS = 120L

        private const val NEVER = Long.MIN_VALUE
    }
}
