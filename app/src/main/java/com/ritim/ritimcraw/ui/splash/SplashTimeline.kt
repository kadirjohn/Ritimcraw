package com.ritim.ritimcraw.ui.splash

import kotlin.math.max
import kotlin.math.min

/**
 * Pure JVM-testable splash timeline and DPI-independent handoff math.
 *
 * Phases:
 *  1. [PRE_ROLL_SEC] (0.16s): holds the exact `t = 0` system splash pose so
 *     the Android launcher-to-splash zoom settles before motion begins, while
 *     smoothly blending the backdrop into any custom/Monet theme color.
 *  2. [IN_DURATION_SEC] (1.58s): plays the Keynote ballistic "In" sequence
 *     (6-blade aperture rolls left, R transitions/stays per theme, "ıtımcraw"
 *     springs in, red REC dot splits with liquid bridge onto the two 'ı' stems).
 *  3. [LOCKUP_HOLD_SEC] (0.14s): brief beat on the finished "Ritimcraw" mark.
 *  4. [OUT_DURATION_SEC] (0.42s): subtle approach (`1.0 -> 1.15`) + dissolve
 *     (`alpha 1 -> 0`) while the real Library video list scales (`0.965 -> 1.0`)
 *     and fades in (`0 -> 1`) right behind it.
 */
object SplashTimeline {

    const val STAGE_W: Float = 360f
    const val STAGE_H: Float = 640f
    const val SPLASH_VECTOR_VIEWPORT: Float = 288f
    const val IRIS_DIAMETER_STAGE: Float = 80f

    const val PRE_ROLL_SEC: Float = 0.16f
    const val IN_DURATION_SEC: Float = 1.58f
    const val LOCKUP_HOLD_SEC: Float = 0.14f
    const val OUT_DURATION_SEC: Float = 0.42f

    const val OUT_START_SEC: Float = PRE_ROLL_SEC + IN_DURATION_SEC + LOCKUP_HOLD_SEC
    const val TOTAL_DURATION_SEC: Float = OUT_START_SEC + OUT_DURATION_SEC

    const val OUT_MAX_OVERLAY_SCALE: Float = 1.15f
    const val OUT_START_CONTENT_SCALE: Float = 0.965f

    data class Handoff(
        val iconCenterXInWindow: Float,
        val iconCenterYInWindow: Float,
        val iconBoxSizePx: Float,
        /** Actual rendered diameter (px) measured from the system SplashScreen icon bitmap, when available. */
        val renderedIrisDiameterPx: Float = 0f,
    )

    data class StartPose(
        val x: Float = 180f,
        val y: Float = 320f,
        val s: Float = 1f,
    )

    data class Frame(
        val inTime: Float,
        val themeBlend: Float,
        val overlayScale: Float,
        val overlayAlpha: Float,
        val backdropAlpha: Float,
        val contentAlpha: Float,
        val contentScale: Float,
        val isFinished: Boolean,
    )

    /**
     * Converts the system SplashScreen `iconView` window coordinates into the
     * 360x640 stage space so `t = 0` matches the rendered system splash icon
     * at 0 px drift regardless of device DPI, aspect ratio, or OEM cropping.
     */
    fun computeStartPose(
        handoff: Handoff?,
        canvasOriginX: Float,
        canvasOriginY: Float,
        canvasWidthPx: Int,
        canvasHeightPx: Int,
    ): StartPose {
        if (handoff == null || canvasWidthPx <= 0 || canvasHeightPx <= 0 || handoff.iconBoxSizePx <= 0f) {
            return StartPose()
        }
        val stageScale = min(canvasWidthPx / STAGE_W, canvasHeightPx / STAGE_H)
        if (stageScale <= 0f) return StartPose()
        val offsetX = (canvasWidthPx - STAGE_W * stageScale) * 0.5f
        val offsetY = (canvasHeightPx - STAGE_H * stageScale) * 0.5f
        val relX = handoff.iconCenterXInWindow - canvasOriginX
        val relY = handoff.iconCenterYInWindow - canvasOriginY
        val s = if (handoff.renderedIrisDiameterPx > 0f) {
            (handoff.renderedIrisDiameterPx / IRIS_DIAMETER_STAGE) / stageScale
        } else {
            (handoff.iconBoxSizePx / SPLASH_VECTOR_VIEWPORT) / stageScale
        }
        return StartPose(
            x = (relX - offsetX) / stageScale,
            y = (relY - offsetY) / stageScale,
            s = s,
        )
    }

    fun evaluate(elapsedSec: Float): Frame {
        val t = max(0f, elapsedSec)
        val themeBlend = smootherstep((t / PRE_ROLL_SEC).coerceIn(0f, 1f))
        if (t < PRE_ROLL_SEC) {
            return Frame(
                inTime = 0f,
                themeBlend = themeBlend,
                overlayScale = 1f,
                overlayAlpha = 1f,
                backdropAlpha = 1f,
                contentAlpha = 0f,
                contentScale = OUT_START_CONTENT_SCALE,
                isFinished = false,
            )
        }
        val afterPre = t - PRE_ROLL_SEC
        if (afterPre < IN_DURATION_SEC) {
            return Frame(
                inTime = afterPre,
                themeBlend = 1f,
                overlayScale = 1f,
                overlayAlpha = 1f,
                backdropAlpha = 1f,
                contentAlpha = 0f,
                contentScale = OUT_START_CONTENT_SCALE,
                isFinished = false,
            )
        }
        if (t < OUT_START_SEC) {
            return Frame(
                inTime = IN_DURATION_SEC,
                themeBlend = 1f,
                overlayScale = 1f,
                overlayAlpha = 1f,
                backdropAlpha = 1f,
                contentAlpha = 0f,
                contentScale = OUT_START_CONTENT_SCALE,
                isFinished = false,
            )
        }
        if (t >= TOTAL_DURATION_SEC) {
            return Frame(
                inTime = IN_DURATION_SEC,
                themeBlend = 1f,
                overlayScale = OUT_MAX_OVERLAY_SCALE,
                overlayAlpha = 0f,
                backdropAlpha = 0f,
                contentAlpha = 1f,
                contentScale = 1f,
                isFinished = true,
            )
        }
        val u = ((t - OUT_START_SEC) / OUT_DURATION_SEC).coerceIn(0f, 1f)
        val inv = 1f - u
        val easeOut = 1f - inv * inv * inv
        val overlayAlpha = 1f - smootherstep((u / 0.72f).coerceIn(0f, 1f))
        val backdropAlpha = 1f - smootherstep(((u - 0.06f) / 0.86f).coerceIn(0f, 1f))
        val contentAlpha = smootherstep(((u - 0.08f) / 0.92f).coerceIn(0f, 1f))
        return Frame(
            inTime = IN_DURATION_SEC,
            themeBlend = 1f,
            overlayScale = 1f + (OUT_MAX_OVERLAY_SCALE - 1f) * easeOut,
            overlayAlpha = overlayAlpha,
            backdropAlpha = backdropAlpha,
            contentAlpha = contentAlpha,
            contentScale = OUT_START_CONTENT_SCALE + (1f - OUT_START_CONTENT_SCALE) * easeOut,
            isFinished = false,
        )
    }

    private fun smootherstep(u: Float): Float {
        val c = u.coerceIn(0f, 1f)
        return c * c * c * (c * (6f * c - 15f) + 10f)
    }
}
