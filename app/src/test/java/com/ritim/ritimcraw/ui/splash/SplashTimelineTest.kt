package com.ritim.ritimcraw.ui.splash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SplashTimelineTest {

    @Test
    fun computeStartPose_matches_288_viewport_1to1_across_dpis() {
        // 1080x2400 (3.0x density): 288dp box = 864px, stageScale = 1080/360 = 3.0.
        val posePhone = SplashTimeline.computeStartPose(
            handoff = SplashTimeline.Handoff(540f, 1200f, 864f),
            canvasOriginX = 0f,
            canvasOriginY = 0f,
            canvasWidthPx = 1080,
            canvasHeightPx = 2400,
        )
        assertEquals(180f, posePhone.x, 0.01f)
        assertEquals(320f, posePhone.y, 0.01f)
        assertEquals(1.0f, posePhone.s, 0.001f)

        // 1440x3200 (3.5x density): 288dp box = 1008px, stageScale = 1440/360 = 4.0.
        val poseQhd = SplashTimeline.computeStartPose(
            handoff = SplashTimeline.Handoff(720f, 1600f, 1008f),
            canvasOriginX = 0f,
            canvasOriginY = 0f,
            canvasWidthPx = 1440,
            canvasHeightPx = 3200,
        )
        assertEquals(180f, poseQhd.x, 0.01f)
        assertEquals(320f, poseQhd.y, 0.01f)
        // Drawn px = 80 * poseQhd.s * stageScale = 80 * (1008 / 288) = 280px (exact 1:1 with XML).
        assertEquals(1008f / 288f, poseQhd.s * 4.0f, 0.001f)
    }

    @Test
    fun preRoll_holds_t0_calmly_before_in_animation_starts() {
        val f0 = SplashTimeline.evaluate(0f)
        val fPre = SplashTimeline.evaluate(SplashTimeline.PRE_ROLL_SEC - 0.01f)
        assertEquals(0f, f0.inTime, 0f)
        assertEquals(0f, fPre.inTime, 0f)
        assertEquals(1f, fPre.overlayAlpha, 0f)
        assertEquals(0f, fPre.contentAlpha, 0f)
        assertFalse(fPre.isFinished)
    }

    @Test
    fun out_phase_approaches_gently_and_reveals_content_underneath() {
        val midOut = SplashTimeline.evaluate(
            SplashTimeline.OUT_START_SEC + SplashTimeline.OUT_DURATION_SEC * 0.5f,
        )
        assertFalse(midOut.isFinished)
        assertTrue(midOut.overlayScale in 1.01f..SplashTimeline.OUT_MAX_OVERLAY_SCALE)
        assertTrue(midOut.overlayAlpha in 0.01f..0.99f)
        assertTrue(midOut.contentAlpha in 0.01f..0.99f)
        assertTrue(midOut.contentScale in SplashTimeline.OUT_START_CONTENT_SCALE..1.0f)

        val end = SplashTimeline.evaluate(SplashTimeline.TOTAL_DURATION_SEC)
        assertTrue(end.isFinished)
        assertEquals(0f, end.overlayAlpha, 0f)
        assertEquals(0f, end.backdropAlpha, 0f)
        assertEquals(1f, end.contentAlpha, 0f)
        assertEquals(1f, end.contentScale, 0f)
        assertTrue(end.overlayScale <= 1.20f)
    }
}
