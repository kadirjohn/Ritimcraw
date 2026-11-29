package com.ritim.ritimcraw.ui.splash

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.core.content.res.ResourcesCompat
import com.ritim.ritimcraw.R
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

private val WORD_CHARS = listOf("ı", "t", "ı", "m", "c", "r", "a", "w")
private const val FULL_WORD = "ıtımcraw"

private const val FONT_SIZE_STAGE = 39.2f
private const val LETTER_SPACING_PX = -0.45f
private const val SKEW_X_DEG = -2.0f
private const val BASELINE_Y = 338.8f
private const val START_X = 117.6f
private const val DOT_GAP = 6.4f

// Rich yellow-gold used for "ıtımcraw" on light/white themes (matches original yellow R).
private val LIGHT_WORDMARK_GOLD = Color(0xFFE0A200)

private data class AperturePose(
    val x: Float,
    val y: Float,
    val s: Float,
    val irisRot: Float,
    val rTilt: Float,
)

private data class DotAnchor(
    val x: Float,
    val y: Float,
    val s: Float,
)

private data class TargetPoint(
    val x: Float,
    val y: Float,
)

private data class BallisticSpec(
    val launch: Float,
    val land: Float,
    val flight: Float,
    val ox: Float,
    val oy: Float,
    val os: Float,
    val vx: Float,
    val vy0: Float,
    val g: Float,
    val target: TargetPoint,
)

private data class MultiBounceState(
    val yOffset: Float,
    val sx: Float,
    val sy: Float,
)

private data class DotFrameState(
    val x: Float,
    val y: Float,
    val s: Float,
)

private data class TypographyMetrics(
    val typeface: Typeface,
    val charX: FloatArray,
    val glyphPivots: FloatArray,
    val targets: List<TargetPoint>,
)

/**
 * Full-screen splash overlay drawn directly above the live [AppNav] tree.
 *
 * Frame 0 locks pixel-for-pixel to [ic_splash_logo] via [handoff], settles
 * briefly ([SplashTimeline.PRE_ROLL_SEC]) while smoothly adapting the backdrop
 * from [systemSplashBaseColor] to [targetBackdropColor] (supporting Light, Dark,
 * System, Monet, and all custom themes like AMOLED Black / Mocha), plays the
 * Keynote ballistic "In" animation (white wordmark on dark themes, original
 * yellow-gold on light themes), then subtly drifts forward (`1.0 -> 1.15`) and
 * dissolves while revealing the real Library video list underneath.
 */
@Composable
fun RitimcrawSplashOverlay(
    handoff: SplashTimeline.Handoff?,
    shouldStartAnimation: Boolean,
    isDarkTheme: Boolean,
    systemSplashBaseColor: Color,
    targetBackdropColor: Color,
    onRevealProgress: (alpha: Float, scale: Float) -> Unit,
    onSplashFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val geometry = remember { SplashGeometryCache() }
    val typography = remember { measureTypographyMetrics(loadJakartaTypeface(context)) }
    val skewTan = remember { tan(SKEW_X_DEG * PI / 180.0).toFloat() }

    var canvasOriginInWindow by remember { mutableStateOf(Offset.Zero) }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    val startPose = remember(handoff, canvasOriginInWindow, canvasSize) {
        SplashTimeline.computeStartPose(
            handoff = handoff,
            canvasOriginX = canvasOriginInWindow.x,
            canvasOriginY = canvasOriginInWindow.y,
            canvasWidthPx = canvasSize.width,
            canvasHeightPx = canvasSize.height,
        )
    }

    val ballisticSpecs = remember(typography, startPose) {
        computeBallisticSpecs(typography.targets, startPose)
    }

    val wordmarkBaseColor = if (isDarkTheme) Color.White else LIGHT_WORDMARK_GOLD
    val letterPaint = remember(typography, wordmarkBaseColor) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = typography.typeface
            textSize = FONT_SIZE_STAGE
            color = wordmarkBaseColor.toArgb()
            isSubpixelText = true
        }
    }

    // Fallback in case the OS skips onExitAnimationListener (e.g. warm activity restart).
    var readyToPlay by remember { mutableStateOf(shouldStartAnimation) }
    LaunchedEffect(shouldStartAnimation) {
        if (shouldStartAnimation) {
            readyToPlay = true
        } else {
            delay(180L)
            readyToPlay = true
        }
    }

    var elapsedSeconds by remember { mutableFloatStateOf(0f) }
    var skipToOut by remember { mutableStateOf(false) }

    LaunchedEffect(readyToPlay) {
        if (!readyToPlay) return@LaunchedEffect
        var startNanos = -1L
        var lastNanos = -1L
        var simSec = 0f

        while (true) {
            val frame = withFrameNanos { frameNanos ->
                if (startNanos < 0L) {
                    startNanos = frameNanos
                    lastNanos = frameNanos
                }
                val dt = ((frameNanos - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                lastNanos = frameNanos
                simSec = if (skipToOut && simSec < SplashTimeline.OUT_START_SEC) {
                    SplashTimeline.OUT_START_SEC
                } else {
                    simSec + dt
                }
                elapsedSeconds = simSec
                SplashTimeline.evaluate(simSec)
            }
            onRevealProgress(frame.contentAlpha, frame.contentScale)
            if (frame.isFinished) {
                onSplashFinished()
                break
            }
        }
    }

    val frame = SplashTimeline.evaluate(elapsedSeconds)
    val skipLabel = stringResource(R.string.splash_skip)
    val backdropColor = lerp(systemSplashBaseColor, targetBackdropColor, frame.themeBlend)

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClickLabel = skipLabel,
            ) {
                if (readyToPlay && elapsedSeconds < SplashTimeline.OUT_START_SEC) {
                    skipToOut = true
                }
            }
            .onGloballyPositioned { coords ->
                canvasOriginInWindow = coords.positionInWindow()
                canvasSize = coords.size
            },
    ) {
        if (frame.backdropAlpha > 0.002f) {
            drawRect(color = backdropColor, alpha = frame.backdropAlpha)
        }
        if (frame.overlayAlpha <= 0.002f) return@Canvas

        val stageScale = min(size.width / SplashTimeline.STAGE_W, size.height / SplashTimeline.STAGE_H)
        val offsetX = (size.width - SplashTimeline.STAGE_W * stageScale) * 0.5f
        val offsetY = (size.height - SplashTimeline.STAGE_H * stageScale) * 0.5f

        withTransform({
            if (frame.overlayScale != 1f) {
                scale(
                    scaleX = frame.overlayScale,
                    scaleY = frame.overlayScale,
                    pivot = Offset(size.width * 0.5f, size.height * 0.5f),
                )
            }
            translate(left = offsetX, top = offsetY)
            scale(scaleX = stageScale, scaleY = stageScale, pivot = Offset.Zero)
        }) {
            drawRitimcrawFrame(
                t = frame.inTime,
                globalAlpha = frame.overlayAlpha,
                isDarkTheme = isDarkTheme,
                backdropColor = backdropColor,
                startPose = startPose,
                geometry = geometry,
                typography = typography,
                ballisticSpecs = ballisticSpecs,
                letterPaint = letterPaint,
                skewTan = skewTan,
            )
        }
    }
}

private fun clampf(x: Float, lo: Float = 0f, hi: Float = 1f): Float = max(lo, min(hi, x))
private fun mixf(a: Float, b: Float, u: Float): Float = a + (b - a) * u
private fun segf(t: Float, a: Float, b: Float): Float = clampf((t - a) / (b - a))

private fun smootherstep(u: Float): Float {
    val c = clampf(u)
    return c * c * c * (c * (6f * c - 15f) + 10f)
}

private fun smooth(t: Float, a: Float, b: Float): Float = smootherstep(segf(t, a, b))

private fun spring(t: Float, omega: Float, zeta: Float): Float {
    if (t <= 0f) return 0f
    val wd = omega * sqrt(1f - zeta * zeta)
    val decay = exp(-zeta * omega * t)
    return 1f - decay * (cos(wd * t) + (zeta * omega / wd) * sin(wd * t))
}

private fun springVel(t: Float, omega: Float, zeta: Float): Float {
    if (t <= 0f) return 0f
    val wd = omega * sqrt(1f - zeta * zeta)
    return (omega * omega / wd) * exp(-zeta * omega * t) * sin(wd * t)
}

private fun mixRgbToWhite(r: Int, g: Int, b: Int, u: Float): Color {
    val k = clampf(u)
    return Color(
        red = mixf(r.toFloat(), 255f, k).roundToInt(),
        green = mixf(g.toFloat(), 255f, k).roundToInt(),
        blue = mixf(b.toFloat(), 255f, k).roundToInt(),
        alpha = 255,
    )
}

private fun evaluateMultiBounce(b: Float, vImpact: Float, g: Float): MultiBounceState {
    val e = 0.36f
    val v1 = vImpact * e
    val t1 = (2f * v1) / g
    val v2 = v1 * e
    val t2 = (2f * v2) / g

    var yOffset = 0f
    val q: Float

    when {
        b < t1 -> {
            yOffset = -v1 * b + 0.5f * g * b * b
            q = 0.22f * exp(-b * 34f) * sin(PI.toFloat() * min(1f, b / 0.048f))
        }
        b < t1 + t2 -> {
            val b2 = b - t1
            yOffset = -v2 * b2 + 0.5f * g * b2 * b2
            q = 0.095f * exp(-b2 * 40f) * sin(PI.toFloat() * min(1f, b2 / 0.04f))
        }
        else -> {
            val b3 = b - t1 - t2
            q = 0.03f * exp(-b3 * 45f) * sin(PI.toFloat() * min(1f, b3 / 0.035f))
        }
    }

    val sx = 1f + q
    return MultiBounceState(yOffset = yOffset, sx = sx, sy = 1f / sx)
}

private fun buildLiquidBridgePath(
    d0: DotFrameState,
    d1: DotFrameState,
    bp: Float,
    outPath: Path,
): Float {
    outPath.reset()
    if (bp <= 0f || bp >= 1f) return 0f

    val dx = d1.x - d0.x
    val dy = d1.y - d0.y
    val dist = hypot(dx, dy)
    if (dist <= 0.8f || dist >= 26f) return 0f

    val nx = -dy / dist
    val ny = dx / dist
    val r0 = 5.4f * d0.s
    val r1 = 5.4f * d1.s
    val mx = (d0.x + d1.x) * 0.5f
    val my = (d0.y + d1.y) * 0.5f
    val pinch = max(0.15f, 1f - smootherstep(bp)) * min(r0, r1) * 0.72f

    outPath.moveTo(d0.x + nx * r0 * 0.78f, d0.y + ny * r0 * 0.78f)
    outPath.quadraticTo(
        mx + nx * pinch,
        my + ny * pinch,
        d1.x + nx * r1 * 0.78f,
        d1.y + ny * r1 * 0.78f,
    )
    outPath.lineTo(d1.x - nx * r1 * 0.78f, d1.y - ny * r1 * 0.78f)
    outPath.quadraticTo(
        mx - nx * pinch,
        my - ny * pinch,
        d0.x - nx * r0 * 0.78f,
        d0.y - ny * r0 * 0.78f,
    )
    outPath.close()

    return clampf(1f - smootherstep((bp - 0.55f) / 0.45f))
}

private fun loadJakartaTypeface(context: Context): Typeface {
    return try {
        val fontResId = context.resources.getIdentifier(
            "plus_jakarta_sans_semibold_italic",
            "font",
            context.packageName,
        )
        if (fontResId != 0) {
            ResourcesCompat.getFont(context, fontResId)
                ?: Typeface.create("sans-serif", Typeface.BOLD_ITALIC)
        } else {
            Typeface.create("sans-serif", Typeface.BOLD_ITALIC)
        }
    } catch (_: Exception) {
        Typeface.create("sans-serif", Typeface.BOLD_ITALIC)
    }
}

private fun measureTypographyMetrics(typeface: Typeface): TypographyMetrics {
    val measurePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.typeface = typeface
        textSize = FONT_SIZE_STAGE
        letterSpacing = LETTER_SPACING_PX / FONT_SIZE_STAGE
        color = android.graphics.Color.WHITE
    }

    val charX = FloatArray(WORD_CHARS.size) { i ->
        val rel = if (i == 0) 0f else measurePaint.measureText(FULL_WORD, 0, i)
        START_X + rel
    }

    val glyphPivots = FloatArray(WORD_CHARS.size) { i ->
        val nextX = if (i < WORD_CHARS.lastIndex) charX[i + 1] else charX[i] + FONT_SIZE_STAGE * 0.72f
        charX[i] + max(4f, (nextX - charX[i]) * 0.45f)
    }

    var topCenterDx = FONT_SIZE_STAGE * 0.16f
    var inkAscent = FONT_SIZE_STAGE * 0.53f

    val size = 160
    val scale = 2f
    val ox = 48f
    val oy = 112f
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    try {
        val canvas = android.graphics.Canvas(bitmap)
        val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = typeface
            textSize = FONT_SIZE_STAGE
            color = android.graphics.Color.WHITE
        }
        val skewTan = tan(SKEW_X_DEG * PI / 180.0).toFloat()

        canvas.save()
        canvas.translate(ox, oy)
        canvas.scale(scale, scale)
        canvas.skew(skewTan, 0f)
        canvas.drawText("ı", 0f, 0f, inkPaint)
        canvas.restore()

        val pixels = IntArray(size * size)
        bitmap.getPixels(pixels, 0, size, 0, 0, size, size)

        var minY = size
        var maxY = -1
        var minX = size
        var maxX = -1

        for (y in 0 until size) {
            val rowOffset = y * size
            for (x in 0 until size) {
                val alpha = (pixels[rowOffset + x] ushr 24) and 0xFF
                if (alpha > 45) {
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                }
            }
        }

        if (maxY >= 0) {
            val bandBottom = min(maxY, minY + 5)
            var sumX = 0f
            var weightSum = 0f
            for (y in minY..bandBottom) {
                val rowOffset = y * size
                for (x in minX..maxX) {
                    val alpha = (pixels[rowOffset + x] ushr 24) and 0xFF
                    if (alpha > 45) {
                        sumX += x * alpha
                        weightSum += alpha
                    }
                }
            }
            val topCenterPx = if (weightSum > 0f) sumX / weightSum else (minX + maxX) * 0.5f
            topCenterDx = (topCenterPx - ox) / scale
            inkAscent = (oy - minY) / scale
        }
    } catch (_: Exception) {
        // Fallback ratios above remain valid.
    } finally {
        bitmap.recycle()
    }

    val dotTargetY = BASELINE_Y - inkAscent - DOT_GAP
    val targets = listOf(
        TargetPoint(x = charX[0] + topCenterDx, y = dotTargetY),
        TargetPoint(x = charX[2] + topCenterDx, y = dotTargetY),
    )

    return TypographyMetrics(
        typeface = typeface,
        charX = charX,
        glyphPivots = glyphPivots,
        targets = targets,
    )
}

private fun aperturePose(t: Float, start: SplashTimeline.StartPose): AperturePose {
    val ant = if (t < 0.18f) {
        sin(0.5 * PI * smootherstep(segf(t, 0.08f, 0.18f))).toFloat()
    } else {
        exp(-(t - 0.18f) * 28f)
    }

    val ds = t - 0.18f
    val mp = spring(ds, 12.6f, 0.77f)
    val ms = spring(ds - 0.025f, 10.6f, 0.82f)
    val vs = springVel(ds, 12.6f, 0.77f)

    return AperturePose(
        x = mixf(start.x, 99f, mp) + 5.5f * ant,
        y = mixf(start.y, 324.355f, ms),
        s = mixf(start.s, 0.75f, ms),
        irisRot = 7f * ant - 60f * mp,
        rTilt = -min(4.8f, vs * 0.92f) + 1.1f * ant,
    )
}

private fun dotAnchor(t: Float, start: SplashTimeline.StartPose): DotAnchor {
    val a = aperturePose(t, start)
    return DotAnchor(
        x = a.x - 25f * a.s,
        y = a.y - 27.2f * a.s,
        s = a.s,
    )
}

private fun computeBallisticSpecs(
    targets: List<TargetPoint>,
    start: SplashTimeline.StartPose,
): List<BallisticSpec> {
    val launch = 0.32f
    val o = dotAnchor(launch, start)
    val g = 350f
    val lands = listOf(0.70f, 0.81f)

    return (0..1).map { i ->
        val land = lands[i]
        val flight = land - launch
        val dy = targets[i].y - o.y
        BallisticSpec(
            launch = launch,
            land = land,
            flight = flight,
            ox = o.x,
            oy = o.y,
            os = o.s,
            vx = (targets[i].x - o.x) / flight,
            vy0 = (dy - 0.5f * g * flight * flight) / flight,
            g = g,
            target = targets[i],
        )
    }
}

private class SplashGeometryCache {
    val irisRingClip = Path().apply {
        addOval(Rect(14f, 14f, 94f, 94f))
    }

    private val outerRect = Rect(14f, 14f, 94f, 94f)

    val blades: List<Pair<Path, Boolean>> = listOf(
        Path().apply {
            moveTo(54.00f, 14.00f)
            arcTo(outerRect, -90f, 60f, false)
            lineTo(76.76f, 55.43f)
            quadraticTo(76.06f, 43.05f, 66.62f, 35.01f)
            close()
        } to true,
        Path().apply {
            moveTo(88.64f, 34.00f)
            arcTo(outerRect, -30f, 60f, false)
            lineTo(64.14f, 74.42f)
            quadraticTo(74.51f, 67.63f, 76.76f, 55.43f)
            close()
        } to false,
        Path().apply {
            moveTo(88.64f, 74.00f)
            arcTo(outerRect, 30f, 60f, false)
            lineTo(41.38f, 72.99f)
            quadraticTo(52.45f, 78.58f, 64.14f, 74.42f)
            close()
        } to true,
        Path().apply {
            moveTo(54.00f, 94.00f)
            arcTo(outerRect, 90f, 60f, false)
            lineTo(31.24f, 52.57f)
            quadraticTo(31.94f, 64.95f, 41.38f, 72.99f)
            close()
        } to false,
        Path().apply {
            moveTo(19.36f, 74.00f)
            arcTo(outerRect, 150f, 60f, false)
            lineTo(43.86f, 33.58f)
            quadraticTo(33.49f, 40.37f, 31.24f, 52.57f)
            close()
        } to true,
        Path().apply {
            moveTo(19.36f, 34.00f)
            arcTo(outerRect, 210f, 60f, false)
            lineTo(66.62f, 35.01f)
            quadraticTo(55.55f, 29.42f, 43.86f, 33.58f)
            close()
        } to false,
    )

    val bladeGaps: List<Pair<Offset, Offset>> = listOf(
        Offset(53.49f, 13.14f) to Offset(67.13f, 35.87f),
        Offset(89.13f, 33.13f) to Offset(76.27f, 56.31f),
        Offset(89.64f, 73.98f) to Offset(63.14f, 74.44f),
        Offset(54.51f, 94.86f) to Offset(40.87f, 72.13f),
        Offset(18.87f, 74.87f) to Offset(31.73f, 51.69f),
        Offset(18.36f, 34.02f) to Offset(44.86f, 33.56f),
    )

    val rStem = Path().apply {
        moveTo(48.05f, 33.66f)
        cubicTo(44.82f, 46.06f, 41.35f, 58.46f, 37.63f, 70.86f)
    }
    val rBowl = Path().apply {
        moveTo(47.30f, 35.65f)
        cubicTo(55.49f, 34.41f, 67.14f, 34.90f, 68.38f, 41.35f)
        cubicTo(69.62f, 47.80f, 62.93f, 52.76f, 44.58f, 53.50f)
    }
    val rLeg = Path().apply {
        moveTo(53.01f, 53.26f)
        cubicTo(58.46f, 58.71f, 64.17f, 64.66f, 70.62f, 70.86f)
    }

    val bladeBrushA = Brush.linearGradient(
        colors = listOf(Color(0xFF868694), Color(0xFF535360)),
        start = Offset(14f, 14f),
        end = Offset(94f, 94f),
    )
    val bladeBrushB = Brush.linearGradient(
        colors = listOf(Color(0xFF6E6E7C), Color(0xFF42424C)),
        start = Offset(14f, 14f),
        end = Offset(94f, 94f),
    )

    val redDotBrush = Brush.linearGradient(
        colorStops = arrayOf(
            0.00f to Color(0xFFFF5950),
            0.52f to Color(0xFFFF3B30),
            1.00f to Color(0xFFDC2318),
        ),
        start = Offset(-3.6f, -6f),
        end = Offset(3.6f, 6f),
    )

    val redBridgeBrush = Brush.linearGradient(
        colorStops = arrayOf(
            0.00f to Color(0xFFFF5950),
            0.52f to Color(0xFFFF3B30),
            1.00f to Color(0xFFDC2318),
        ),
        start = Offset(60f, 270f),
        end = Offset(160f, 330f),
    )

    val bridgePath = Path()
}

private fun DrawScope.drawRitimcrawFrame(
    t: Float,
    globalAlpha: Float,
    isDarkTheme: Boolean,
    backdropColor: Color,
    startPose: SplashTimeline.StartPose,
    geometry: SplashGeometryCache,
    typography: TypographyMetrics,
    ballisticSpecs: List<BallisticSpec>,
    letterPaint: Paint,
    skewTan: Float,
) {
    val a = aperturePose(t, startPose)

    // Layer 1: 6-blade aperture
    withTransform({
        translate(left = a.x, top = a.y)
        scale(scaleX = a.s, scaleY = a.s, pivot = Offset.Zero)
        translate(left = -54f, top = -54f)
    }) {
        clipPath(geometry.irisRingClip) {
            withTransform({
                rotate(degrees = a.irisRot, pivot = Offset(54f, 54f))
            }) {
                geometry.blades.forEach { (bladePath, isA) ->
                    drawPath(
                        path = bladePath,
                        brush = if (isA) geometry.bladeBrushA else geometry.bladeBrushB,
                        alpha = globalAlpha,
                    )
                }
                geometry.bladeGaps.forEach { (p1, p2) ->
                    drawLine(
                        color = backdropColor,
                        start = p1,
                        end = p2,
                        strokeWidth = 2.3f,
                        cap = StrokeCap.Butt,
                        alpha = globalAlpha,
                    )
                }
            }
        }

        drawCircle(
            color = Color(0xFF050507),
            radius = 22.8f,
            center = Offset(54f, 54f),
            alpha = globalAlpha,
        )
        drawCircle(
            color = Color.White.copy(alpha = 0.10f),
            radius = 22.45f,
            center = Offset(54f, 54f),
            style = Stroke(width = 0.9f),
            alpha = globalAlpha,
        )
    }

    // Layer 2: Italic R (transitions to white on dark themes; stays yellow-gold on light themes)
    val whiteU = if (isDarkTheme) smooth(t, 0.16f, 0.66f) else 0f
    val rBrush = Brush.linearGradient(
        colorStops = arrayOf(
            0.00f to mixRgbToWhite(255, 232, 102, whiteU),
            0.48f to mixRgbToWhite(255, 204, 10, whiteU),
            1.00f to mixRgbToWhite(242, 170, 0, whiteU),
        ),
        start = Offset(54f, 34f),
        end = Offset(54f, 73f),
    )

    withTransform({
        translate(left = a.x, top = a.y)
        scale(scaleX = a.s, scaleY = a.s, pivot = Offset.Zero)
        translate(left = -54f, top = -54f)
        rotate(degrees = a.rTilt, pivot = Offset(54f, 54f))
    }) {
        drawPath(
            path = geometry.rStem,
            brush = rBrush,
            alpha = globalAlpha,
            style = Stroke(width = 6.2f, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
        drawPath(
            path = geometry.rBowl,
            brush = rBrush,
            alpha = globalAlpha,
            style = Stroke(width = 5.77f, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
        drawPath(
            path = geometry.rLeg,
            brush = rBrush,
            alpha = globalAlpha,
            style = Stroke(width = 6.2f, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }

    // Layer 3: Wordmark ("ıtımcraw")
    val clipLeft = a.x + 14f * a.s + 1f
    if (clipLeft < SplashTimeline.STAGE_W && t >= 0.28f) {
        fun stemSquash(landTime: Float): Float {
            val b = t - landTime
            return if (b < 0f || b > 0.45f) 1f else 1f - 0.105f * exp(-b * 18f) * sin(b * 28f)
        }

        val sq0 = stemSquash(ballisticSpecs[0].land)
        val sq2 = stemSquash(ballisticSpecs[1].land)

        clipRect(left = clipLeft, top = 268f, right = SplashTimeline.STAGE_W, bottom = 358f) {
            drawIntoCanvas { composeCanvas ->
                val nc = composeCanvas.nativeCanvas
                for (i in WORD_CHARS.indices) {
                    val start = 0.28f + i * 0.028f
                    val dt = t - start
                    val alpha = smooth(dt, 0f, 0.075f) * globalAlpha
                    if (alpha <= 0.001f) continue

                    val q = when {
                        dt <= 0f -> 0f
                        dt >= 0.46f -> 1f
                        else -> spring(dt, 27.5f, 0.86f)
                    }
                    val rest = 1f - q
                    val dy = 14.5f * rest
                    val dx = -0.24f * dy - (7.5f + i * 0.85f) * rest
                    val impactY = when (i) {
                        0 -> sq0
                        2 -> sq2
                        else -> 1f
                    }
                    val impactX = 1f / sqrt(impactY)
                    val entryS = 1f - 0.055f * rest
                    val px = typography.glyphPivots[i]

                    letterPaint.alpha = (alpha * 255f).roundToInt().coerceIn(0, 255)

                    nc.save()
                    nc.translate(dx, dy)
                    nc.translate(px, BASELINE_Y)
                    nc.scale(entryS * impactX, entryS * impactY)
                    nc.translate(-px, -BASELINE_Y)
                    nc.translate(typography.charX[i], BASELINE_Y)
                    nc.skew(skewTan, 0f)
                    nc.drawText(WORD_CHARS[i], 0f, 0f, letterPaint)
                    nc.restore()
                }
            }
        }
    }

    // Layer 4: Red REC dots + liquid bridge
    val anchorNow = dotAnchor(t, startPose)
    val dotStates = ArrayList<DotFrameState>(2)

    val dotDrawParams = (0..1).map { i ->
        val sp = ballisticSpecs[i]
        val x: Float
        val y: Float
        val s: Float
        var angle = 0f
        var sx = 1f
        var sy = 1f
        var opacity = 1f
        val rimOpacity: Float

        when {
            t < sp.launch -> {
                x = anchorNow.x
                y = anchorNow.y
                s = anchorNow.s
                opacity = if (i == 1) 0f else 1f
                rimOpacity = 1f
            }
            t < sp.land -> {
                val dt = t - sp.launch
                val u = dt / sp.flight
                val vy = sp.vy0 + sp.g * dt

                x = sp.ox + sp.vx * dt
                y = sp.oy + sp.vy0 * dt + 0.5f * sp.g * dt * dt

                val splitU = smooth(dt, 0f, 0.08f)
                val baseSplitScale = mixf(sp.os, sp.os / sqrt(2f), splitU)
                s = mixf(baseSplitScale, 0.47f, smootherstep(u))

                val speed = hypot(sp.vx, vy)
                angle = (atan2(vy.toDouble(), sp.vx.toDouble()) * (180.0 / PI)).toFloat()
                val stretch = min(0.24f, (speed / 920f) * sin(PI.toFloat() * u))
                sx = 1f + stretch
                sy = 1f / sx
                rimOpacity = 1f - smooth(dt, 0f, 0.11f)
            }
            else -> {
                val b = t - sp.land
                val vImpact = abs(sp.vy0 + sp.g * sp.flight)
                val mb = evaluateMultiBounce(b, vImpact, sp.g)
                x = sp.target.x
                y = sp.target.y + mb.yOffset
                s = 0.47f
                sx = mb.sx
                sy = mb.sy
                rimOpacity = 0f
            }
        }

        dotStates.add(DotFrameState(x, y, s))
        Triple(
            floatArrayOf(x, y, angle, s * sx, s * sy, opacity),
            rimOpacity,
            opacity * globalAlpha,
        )
    }

    val bridgeStart = ballisticSpecs[0].launch
    if (t >= bridgeStart && t <= bridgeStart + 0.095f) {
        val bp = (t - bridgeStart) / 0.088f
        val bridgeAlpha = buildLiquidBridgePath(dotStates[0], dotStates[1], bp, geometry.bridgePath) * globalAlpha
        if (bridgeAlpha > 0.005f) {
            drawPath(
                path = geometry.bridgePath,
                brush = geometry.redBridgeBrush,
                alpha = bridgeAlpha,
            )
        }
    }

    dotDrawParams.forEach { (vals, rimOpacity, dotAlpha) ->
        if (dotAlpha > 0.005f) {
            withTransform({
                translate(left = vals[0], top = vals[1])
                rotate(degrees = vals[2], pivot = Offset.Zero)
                scale(scaleX = vals[3], scaleY = vals[4], pivot = Offset.Zero)
            }) {
                if (rimOpacity > 0.005f) {
                    drawCircle(
                        color = backdropColor,
                        radius = 8f,
                        center = Offset.Zero,
                        alpha = rimOpacity * dotAlpha,
                    )
                }
                drawCircle(
                    brush = geometry.redDotBrush,
                    radius = 6f,
                    center = Offset.Zero,
                    alpha = dotAlpha,
                )
            }
        }
    }
}
