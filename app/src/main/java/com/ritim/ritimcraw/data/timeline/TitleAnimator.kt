package com.ritim.ritimcraw.data.timeline

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Evaluated animation state for a single frame of a title clip (plan F2, WP 5.1).
 *
 * Preview (`TitleOverlay`, WP 5.3) and export (`GraphicsOver`, WP 5.3) both consume
 * this state from [TitleAnimator.evaluate], keeping the two paths identical.
 *
 * Units:
 *  - [alpha]: whole-title opacity in `0..1`.
 *  - [tx], [ty]: whole-title translation offsets in normalized canvas fraction
 *    (from [AnimSpec.distanceFraction]; +x right, +y down).
 *  - [scale]: whole-title uniform scale around its anchor (`1f` = resting).
 *  - [blurPx]: whole-title blur radius in pixels (`(1 - v) * 0.4 * fontPx`).
 *  - [graphemeAlpha], [graphemeDy]: per-grapheme opacity (`0..1`) and vertical
 *    pixel offset (`(1 - v_g) * 0.3 * fontPx`) for [TitleAnimType.LETTER_BY_LETTER];
 *    null otherwise.
 *  - [revealCount]: number of leading graphemes visible for [TitleAnimType.TYPEWRITER];
 *    null otherwise.
 *  - [cursorOn]: blinking 2 Hz caret visibility for [TitleAnimType.TYPEWRITER] when
 *    [AnimSpec.cursor] is enabled; false otherwise.
 */
data class TitleFrameState(
    val alpha: Float,
    val tx: Float,
    val ty: Float,
    val scale: Float,
    val blurPx: Float,
    val graphemeAlpha: FloatArray?,
    val graphemeDy: FloatArray?,
    val revealCount: Int?,
    val cursorOn: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TitleFrameState) return false
        return alpha == other.alpha &&
            tx == other.tx &&
            ty == other.ty &&
            scale == other.scale &&
            blurPx == other.blurPx &&
            contentEqualsNullable(graphemeAlpha, other.graphemeAlpha) &&
            contentEqualsNullable(graphemeDy, other.graphemeDy) &&
            revealCount == other.revealCount &&
            cursorOn == other.cursorOn
    }

    override fun hashCode(): Int {
        var r = alpha.hashCode()
        r = 31 * r + tx.hashCode()
        r = 31 * r + ty.hashCode()
        r = 31 * r + scale.hashCode()
        r = 31 * r + blurPx.hashCode()
        r = 31 * r + (graphemeAlpha?.contentHashCode() ?: 0)
        r = 31 * r + (graphemeDy?.contentHashCode() ?: 0)
        r = 31 * r + (revealCount ?: 0)
        r = 31 * r + cursorOn.hashCode()
        return r
    }

    companion object {
        val REST = TitleFrameState(
            alpha = 1f,
            tx = 0f,
            ty = 0f,
            scale = 1f,
            blurPx = 0f,
            graphemeAlpha = null,
            graphemeDy = null,
            revealCount = null,
            cursorOn = false,
        )

        private fun contentEqualsNullable(a: FloatArray?, b: FloatArray?): Boolean =
            if (a == null || b == null) a == null && b == null else a.contentEquals(b)
    }
}

/**
 * Pure, deterministic title animator (plan F2, WP 5.1).
 *
 * For clip-local frame [k] (`0..n-1`) of an [n]-frame title clip:
 *  - enter progress `e = ease(clamp((k + 0.5) / enterDur, 0, 1))`
 *  - exit progress  `x = ease(clamp((n - (k + 0.5)) / exitDur, 0, 1))`
 *  - visibility     `v = min(e, x)`
 *
 * Both sides compose cleanly whether enter and exit share a type (yielding the exact
 * `v = min(e, x)` formula even when durations overlap) or use different types.
 */
object TitleAnimator {

    const val DEFAULT_FPS = 30.0
    const val BLUR_FONT_FACTOR = 0.4
    const val LETTER_DY_FONT_FACTOR = 0.3
    const val SCALE_DELTA = 0.4
    const val CURSOR_BLINK_HZ = 2.0

    fun evaluate(
        anim: TitleAnimation?,
        k: Int,
        n: Int,
        graphemeCount: Int,
        fontPx: Float,
        fps: Double = DEFAULT_FPS,
    ): TitleFrameState {
        val enter = anim?.enter?.takeIf { it.type != TitleAnimType.NONE }?.sanitized()
        val exit = anim?.exit?.takeIf { it.type != TitleAnimType.NONE }?.sanitized()
        if (enter == null && exit == null) return TitleFrameState.REST

        val safeFontPx = if (fontPx.isFinite() && fontPx > 0f) fontPx.toDouble() else 0.0
        val safeFps = if (fps.isFinite() && fps > 0.0) fps else DEFAULT_FPS
        val gCount = max(0, graphemeCount)
        val tCenter = k + 0.5
        val rem = n - tCenter

        val e = progress(enter, tCenter)
        val x = progress(exit, rem)

        var alpha = 1.0
        var blurPx = 0.0
        var txEnter = 0.0
        var tyEnter = 0.0
        var txExit = 0.0
        var tyExit = 0.0
        var scaleEnter = 1.0
        var scaleExit = 1.0

        if (enter != null) {
            when (enter.type) {
                TitleAnimType.NONE -> Unit
                TitleAnimType.FADE -> alpha = min(alpha, e)
                TitleAnimType.BLUR -> {
                    alpha = min(alpha, e)
                    blurPx = max(blurPx, (1.0 - e) * BLUR_FONT_FACTOR * safeFontPx)
                }
                TitleAnimType.SLIDE_UP -> tyEnter = +(1.0 - e) * enter.distanceFraction
                TitleAnimType.SLIDE_DOWN -> tyEnter = -(1.0 - e) * enter.distanceFraction
                TitleAnimType.SLIDE_LEFT -> txEnter = +(1.0 - e) * enter.distanceFraction
                TitleAnimType.SLIDE_RIGHT -> txEnter = -(1.0 - e) * enter.distanceFraction
                TitleAnimType.SCALE_UP -> scaleEnter = (1.0 - SCALE_DELTA) + SCALE_DELTA * e
                TitleAnimType.SCALE_DOWN -> scaleEnter = (1.0 + SCALE_DELTA) - SCALE_DELTA * e
                TitleAnimType.LETTER_BY_LETTER, TitleAnimType.TYPEWRITER -> Unit
            }
        }

        if (exit != null) {
            when (exit.type) {
                TitleAnimType.NONE -> Unit
                TitleAnimType.FADE -> alpha = min(alpha, x)
                TitleAnimType.BLUR -> {
                    alpha = min(alpha, x)
                    blurPx = max(blurPx, (1.0 - x) * BLUR_FONT_FACTOR * safeFontPx)
                }
                TitleAnimType.SLIDE_UP -> tyExit = +(1.0 - x) * exit.distanceFraction
                TitleAnimType.SLIDE_DOWN -> tyExit = -(1.0 - x) * exit.distanceFraction
                TitleAnimType.SLIDE_LEFT -> txExit = +(1.0 - x) * exit.distanceFraction
                TitleAnimType.SLIDE_RIGHT -> txExit = -(1.0 - x) * exit.distanceFraction
                TitleAnimType.SCALE_UP -> scaleExit = (1.0 - SCALE_DELTA) + SCALE_DELTA * x
                TitleAnimType.SCALE_DOWN -> scaleExit = (1.0 + SCALE_DELTA) - SCALE_DELTA * x
                TitleAnimType.LETTER_BY_LETTER, TitleAnimType.TYPEWRITER -> Unit
            }
        }

        val tx = combineOffset(txEnter, txExit)
        val ty = combineOffset(tyEnter, tyExit)
        val scale = combineScale(scaleEnter, scaleExit)

        // LETTER_BY_LETTER: per-grapheme enter + reverse-order exit.
        val enterLetters = enter?.takeIf { it.type == TitleAnimType.LETTER_BY_LETTER }
        val exitLetters = exit?.takeIf { it.type == TitleAnimType.LETTER_BY_LETTER }
        var graphemeAlpha: FloatArray? = null
        var graphemeDy: FloatArray? = null
        if (enterLetters != null || exitLetters != null) {
            val gAlpha = FloatArray(gCount)
            val gDy = FloatArray(gCount)
            val enterGlyphDur = enterLetters?.let { glyphDuration(it, gCount) } ?: 1.0
            val exitGlyphDur = exitLetters?.let { glyphDuration(it, gCount) } ?: 1.0
            for (g in 0 until gCount) {
                val eg = if (enterLetters == null || enterLetters.durationFrames <= 0) {
                    1.0
                } else {
                    val raw = ((tCenter - g * enterLetters.staggerFrames) / enterGlyphDur).coerceIn(0.0, 1.0)
                    EasingMath.apply(enterLetters.easing, raw)
                }
                // Reverse-order exit: g = G - 1 starts exiting first, g = 0 exits last.
                val xg = if (exitLetters == null || exitLetters.durationFrames <= 0) {
                    1.0
                } else {
                    val raw = ((rem - g * exitLetters.staggerFrames) / exitGlyphDur).coerceIn(0.0, 1.0)
                    EasingMath.apply(exitLetters.easing, raw)
                }
                val vg = min(eg, xg)
                gAlpha[g] = vg.toFloat()
                gDy[g] = ((1.0 - vg) * LETTER_DY_FONT_FACTOR * safeFontPx).toFloat()
            }
            graphemeAlpha = gAlpha
            graphemeDy = gDy
        }

        // TYPEWRITER: reveal floor(e * G), reverse erase floor(x * G), optional 2 Hz caret.
        val enterTw = enter?.takeIf { it.type == TitleAnimType.TYPEWRITER }
        val exitTw = exit?.takeIf { it.type == TitleAnimType.TYPEWRITER }
        var revealCount: Int? = null
        var cursorOn = false
        if (enterTw != null || exitTw != null) {
            val rEnter = if (enterTw != null) floor(e * gCount).toInt().coerceIn(0, gCount) else gCount
            val rExit = if (exitTw != null) floor(x * gCount).toInt().coerceIn(0, gCount) else gCount
            revealCount = min(rEnter, rExit)
            if (enterTw?.cursor == true || exitTw?.cursor == true) {
                val tSec = (tCenter / safeFps).coerceAtLeast(0.0)
                // 2 Hz full cycle (period 0.5 s): 0.25 s on, 0.25 s off.
                cursorOn = (floor(tSec * (CURSOR_BLINK_HZ * 2.0)).toLong() % 2L) == 0L
            }
        }

        return TitleFrameState(
            alpha = alpha.toFloat(),
            tx = tx.toFloat(),
            ty = ty.toFloat(),
            scale = scale.toFloat(),
            blurPx = blurPx.toFloat(),
            graphemeAlpha = graphemeAlpha,
            graphemeDy = graphemeDy,
            revealCount = revealCount,
            cursorOn = cursorOn,
        )
    }

    private fun progress(spec: AnimSpec?, elapsed: Double): Double {
        if (spec == null || spec.durationFrames <= 0) return 1.0
        val raw = (elapsed / spec.durationFrames.toDouble()).coerceIn(0.0, 1.0)
        return EasingMath.apply(spec.easing, raw)
    }

    private fun glyphDuration(spec: AnimSpec, graphemeCount: Int): Double =
        max(1.0, spec.durationFrames.toDouble() - max(0, graphemeCount - 1) * spec.staggerFrames.toDouble())

    /** Same-sign offsets take the larger magnitude (exact `min(e, x)` on overlap); opposite signs sum. */
    private fun combineOffset(a: Double, b: Double): Double = when {
        a == 0.0 -> b
        b == 0.0 -> a
        (a > 0.0 && b > 0.0) || (a < 0.0 && b < 0.0) -> if (abs(a) >= abs(b)) a else b
        else -> a + b
    }

    /** Same-side scales take the stronger excursion (exact `min(e, x)` on overlap); opposite sides multiply. */
    private fun combineScale(a: Double, b: Double): Double = when {
        a == 1.0 -> b
        b == 1.0 -> a
        a < 1.0 && b < 1.0 -> min(a, b)
        a > 1.0 && b > 1.0 -> max(a, b)
        else -> a * b
    }
}
