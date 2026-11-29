package com.ritim.ritimcraw.ui.splash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SplashTimelineTest {

    @Test
    fun computeStartPose_locks_to_measured_iris_diameter_across_oems_and_dpis() {
        // Real HyperOS 1440x3200 device log: 672x672 iconView with 282px rendered iris.
        val poseHyperOs = SplashTimeline.computeStartPose(
            handoff = SplashTimeline.Handoff(
                iconCenterXInWindow = 720f,
                iconCenterYInWindow = 1600f,
                iconBoxSizePx = 672f,
                renderedIrisDiameterPx = 282f,
            ),
            canvasOriginX = 0f,
            canvasOriginY = 0f,
            canvasWidthPx = 1440,
            canvasHeightPx = 3200,
        )
        assertEquals(180f, poseHyperOs.x, 0.01f)
        assertEquals(320f, poseHyperOs.y, 0.01f)
        // Drawn px = 80 * pose.s * stageScale(4.0) == 282px (0px jump).
        assertEquals(282f, SplashTimeline.IRIS_DIAMETER_STAGE * poseHyperOs.s * 4.0f, 0.01f)

        // Fallback when no BitmapDrawable measurement is available.
        val poseFallback = SplashTimeline.computeStartPose(
            handoff = SplashTimeline.Handoff(540f, 1200f, 864f, renderedIrisDiameterPx = 0f),
            canvasOriginX = 0f,
            canvasOriginY = 0f,
            canvasWidthPx = 1080,
            canvasHeightPx = 2400,
        )
        assertEquals(1.0f, poseFallback.s, 0.001f)
    }

    @Test
    fun preRoll_holds_t0_and_smoothly_blends_theme_backdrop() {
        val f0 = SplashTimeline.evaluate(0f)
        val fMidPre = SplashTimeline.evaluate(SplashTimeline.PRE_ROLL_SEC * 0.5f)
        val fEndPre = SplashTimeline.evaluate(SplashTimeline.PRE_ROLL_SEC)
        assertEquals(0f, f0.inTime, 0f)
        assertEquals(0f, f0.themeBlend, 0f)
        assertTrue(fMidPre.themeBlend in 0.4f..0.6f)
        assertEquals(1f, fEndPre.themeBlend, 0.001f)
        assertEquals(0f, fEndPre.contentAlpha, 0f)
        assertFalse(fEndPre.isFinished)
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
