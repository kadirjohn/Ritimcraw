package com.ritim.ritimcraw.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PreviewTiers tests: the tier policies. The constants themselves are
 * exercised by every render-path test; this suite locks the policy
 * decisions — temporal NR (DN-08 graceful degradation) applies ONLY to
 * SETTLE-class renders at the settle/paused tier and above, plus the
 * SOURCE_MAX_DIM (0) full-res settle follow-up: the render CLASS, not
 * the tier size, decides (choppy-preview fix 2026-11-13 — the old
 * tier-only gate silently turned the merge on for PLAYBACK renders
 * whenever the preview-quality setting made the playback tier 1280, and
 * the owner's device measured ~3.65 renders/sec at HIGH; audit fix later
 * that day — the pure tier floor also skipped the 0-dim SOURCE
 * follow-up, whose maxDim sits below every floor by construction). The
 * gyro
 * stabilization warp (gyro Phase 5, audit fix 2026-11-12) applies at
 * EVERY tier: its cost scales with the developed buffer (measured ~1-5
 * ms at the preview tiers), and skipping it at any tier made
 * playback/drag/full-res-follow-up disagree with the paused frame — and
 * made the full-res follow-up visibly REPLACE the stabilized paused
 * frame with an unstabilized one.
 */
class PreviewTiersTest {

    // ---- temporalNrAppliesAt (DN-08 render-class policy, fix 2026-11-13) ----

    @Test
    fun temporal_applies_at_paused_settle_tier() {
        // The settle/paused render (1280) is the one that can afford the
        // full-res merge (~85-107 ms measured on the 4K fixture). Today's
        // settle behavior, unchanged by the fix.
        assertTrue(
            PreviewTiers.temporalNrAppliesAt(
                PreviewTiers.PAUSED_MAX_DIM, PreviewTiers.RenderClass.SETTLE,
            )
        )
    }

    @Test
    fun temporal_never_applies_to_playback_at_any_tier() {
        // THE FIX (owner device 2026-11-13, HIGH preview quality): the old
        // tier-only gate (maxDim >= PAUSED) turned the merge ON for
        // playback renders whenever the playback tier reached 1280 —
        // PreviewQuality.HIGH's playbackMaxDim — at ~3.65 renders/sec
        // (~274 ms/frame, position advancing +8 frames/render). The class,
        // not the tier size, decides now: playback NEVER runs the merge;
        // a skipped render shows the pristine center, and the effect
        // lands on the settle render when the user pauses. Pinned at the
        // SOURCE tier too: the 0-dim follow-up is a SETTLE-only render,
        // and playback must never inherit the source-tier fix.
        assertFalse(
            PreviewTiers.temporalNrAppliesAt(
                PreviewTiers.PAUSED_MAX_DIM, PreviewTiers.RenderClass.PLAYBACK,
            )
        )
        assertFalse(
            PreviewTiers.temporalNrAppliesAt(
                PreviewTiers.PLAYBACK_MAX_DIM, PreviewTiers.RenderClass.PLAYBACK,
            )
        )
        assertFalse(
            PreviewTiers.temporalNrAppliesAt(
                SliderTiers.DRAG_MAX_DIM, PreviewTiers.RenderClass.PLAYBACK,
            )
        )
        assertFalse(
            PreviewTiers.temporalNrAppliesAt(
                PreviewTiers.SOURCE_MAX_DIM, PreviewTiers.RenderClass.PLAYBACK,
            )
        )
    }

    @Test
    fun temporal_skipped_at_drag_tier() {
        // The slider-drag tier (480) renders per drag step: a full-res
        // merge per step would stall the finger. The settle render applies
        // the effect. A ZOOMED drag is priced at the 1280 settle tier but
        // keeps the DRAG class — the class decides, so interactive renders
        // never pay the merge even at settle-tier resolution.
        assertFalse(
            PreviewTiers.temporalNrAppliesAt(
                SliderTiers.DRAG_MAX_DIM, PreviewTiers.RenderClass.DRAG,
            )
        )
        assertFalse(
            PreviewTiers.temporalNrAppliesAt(
                PreviewTiers.PAUSED_MAX_DIM, PreviewTiers.RenderClass.DRAG,
            )
        )
    }

    @Test
    fun temporal_applies_to_settle_above_the_paused_tier() {
        // A full-res settle render (e.g. 3840) keeps temporal NR — the
        // gate floors on the tier, it does not cap, and the class is right.
        assertTrue(
            PreviewTiers.temporalNrAppliesAt(
                PreviewTiers.PAUSED_MAX_DIM + 1, PreviewTiers.RenderClass.SETTLE,
            )
        )
        assertTrue(
            PreviewTiers.temporalNrAppliesAt(3840, PreviewTiers.RenderClass.SETTLE)
        )
    }

    @Test
    fun temporal_skipped_at_settle_below_the_paused_tier() {
        // A settle-class render at a nonzero tier below 1280 skips the
        // merge — the tier floor survives inside the settle class (the
        // 720 playback-tier size used by precision scrubbing etc.).
        assertFalse(
            PreviewTiers.temporalNrAppliesAt(
                PreviewTiers.PLAYBACK_MAX_DIM, PreviewTiers.RenderClass.SETTLE,
            )
        )
    }

    @Test
    fun temporal_applies_to_settle_at_source_resolution_follow_up() {
        // THE AUDIT FIX (2026-11-13): the SOURCE_MAX_DIM (0) full-res
        // settle follow-up previously skipped the merge — its maxDim sits
        // below every >= floor by construction, so the pure tier gate
        // could never reach it. The follow-up is a one-off parked render,
        // exactly what the merge is for; the old skip made the full-res
        // frame visibly REPLACE the denoised 1280 pause frame with a
        // noisier one at the settle. It applies now.
        assertTrue(
            PreviewTiers.temporalNrAppliesAt(
                PreviewTiers.SOURCE_MAX_DIM, PreviewTiers.RenderClass.SETTLE,
            )
        )
    }

    // ---- dragFrameTarget (B1/BULGU 3, 12-parity: the shared DRAG-snap rule) ----

    /**
     * BULGU 3's lock: the pure rule BOTH render arms feed. A DRAG render
     * snaps to the keyframe at-or-before it (the caller resolves one); the
     * SETTLE and PLAYBACK classes keep the exact frame; a null keyframe
     * (the honest degradation — a source that reports none) keeps the exact
     * frame; an out-of-range DRAG ask keeps the exact frame too (the caller
     * keeps its own error surface).
     */
    @Test
    fun drag_snaps_to_the_keyframe_only_for_the_drag_class() {
        // 0.5 s GOP at 30 fps: keyframes 0, 15, 30; a drag asking for 20
        // develops 15.
        val keyframes = intArrayOf(0, 15, 30)
        fun kf(i: Int): Int? = keyframes.lastOrNull { it <= i }
        assertEquals(
            15,
            PreviewTiers.dragFrameTarget(20, 31, PreviewTiers.RenderClass.DRAG, ::kf),
        )
        // SETTLE and PLAYBACK develop the EXACT frame.
        assertEquals(
            20,
            PreviewTiers.dragFrameTarget(20, 31, PreviewTiers.RenderClass.SETTLE, ::kf),
        )
        assertEquals(
            20,
            PreviewTiers.dragFrameTarget(20, 31, PreviewTiers.RenderClass.PLAYBACK, ::kf),
        )
        // A keyframe ask stays itself (15 -> 15, the identity at the grid).
        assertEquals(
            15,
            PreviewTiers.dragFrameTarget(15, 31, PreviewTiers.RenderClass.DRAG, ::kf),
        )
        // Frame 0 snaps to 0 (the grid's floor; a clip starting mid-GOP
        // cannot snap below zero).
        assertEquals(
            0,
            PreviewTiers.dragFrameTarget(7, 31, PreviewTiers.RenderClass.DRAG, ::kf),
        )
    }

    @Test
    fun drag_without_a_keyframe_keeps_the_exact_frame() {
        // The honest degradation: a source that reports no keyframe (null)
        // develops the exact frame, like today — the rule never invents a
        // target.
        assertEquals(
            20,
            PreviewTiers.dragFrameTarget(20, 31, PreviewTiers.RenderClass.DRAG, { null }),
        )
    }

    @Test
    fun drag_out_of_range_keeps_the_exact_frame() {
        // The rule never asks the keyframe resolver for an index outside
        // the clip: an out-of-range ask falls to the exact frame and the
        // CALLER's own error surface handles it (the renderOnEngine range
        // check, gpuInput's require).
        var asked = 0
        assertEquals(
            40,
            PreviewTiers.dragFrameTarget(40, 31, PreviewTiers.RenderClass.DRAG, { i -> asked++; 0 }),
        )
        assertEquals(0, asked) // the resolver was never called
        assertEquals(
            -1,
            PreviewTiers.dragFrameTarget(-1, 31, PreviewTiers.RenderClass.DRAG, { 0 }),
        )
    }

    // ---- stabilizationAppliesAt (gyro Phase 5 warp tier policy) ----
    //
    // Audit fix 2026-11-12: the warp applies at EVERY tier. The old gate
    // (maxDim >= PAUSED) skipped playback/drag AND the SOURCE_MAX_DIM
    // follow-up, so the paused clip's stabilized 1280 frame was visibly
    // replaced by an unstabilized full-res frame at the settle, and
    // playback disagreed with the paused frame. The warp's cost scales
    // with the developed buffer (measured ~1-5 ms at the preview tiers,
    // test_warp's tier harness), so every tier can afford it — unlike
    // temporal NR whose cost is tier-independent at ~85-107 ms.

    @Test
    fun stab_applies_at_paused_tier() {
        // The warp runs on the DEVELOPED thumbnail, so its cost scales with
        // maxDim: measured plan+warp ≈ 5.3 ms/frame at 1280x720 (test_warp's
        // tier harness, 2026-11-12) — inside the paused tier's budget.
        assertTrue(PreviewTiers.stabilizationAppliesAt(PreviewTiers.PAUSED_MAX_DIM))
    }

    @Test
    fun stab_applies_at_playback_tier() {
        // Playback (720) warps too: plan+warp ≈ 1.9 ms/frame measured —
        // far inside the ~66 ms/frame playback budget, and the only honest
        // preview (what playback shows matches the paused frame and the
        // export up to resolution).
        assertTrue(PreviewTiers.stabilizationAppliesAt(PreviewTiers.PLAYBACK_MAX_DIM))
    }

    @Test
    fun stab_applies_at_drag_tier() {
        // Slider drags (480) warp per drag step: plan+warp ≈ 1.0 ms
        // measured — the drag tier stays interactive and the slider no
        // longer flips the stabilization on/off between drag and settle.
        assertTrue(PreviewTiers.stabilizationAppliesAt(SliderTiers.DRAG_MAX_DIM))
    }

    @Test
    fun stab_applies_at_source_resolution_follow_up() {
        // SOURCE_MAX_DIM (0) is the single paused follow-up at the recorded
        // resolution — it warps like every tier now (measured plan+warp
        // ≈ 45.6 ms at 3840x2160, a one-off settle render that can afford
        // it). The old skip made the follow-up REPLACE the stabilized
        // paused frame with an unstabilized one — the visible jump the
        // audit found.
        assertTrue(PreviewTiers.stabilizationAppliesAt(PreviewTiers.SOURCE_MAX_DIM))
    }

    @Test
    fun stab_applies_above_the_paused_tier() {
        // The gate applies everywhere (no floor, no cap).
        assertTrue(PreviewTiers.stabilizationAppliesAt(PreviewTiers.PAUSED_MAX_DIM + 1))
        assertTrue(PreviewTiers.stabilizationAppliesAt(3840))
    }
}
