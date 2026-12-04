package com.ritim.ritimcraw.ui.timeline

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.timeline.ClipTransform
import com.ritim.ritimcraw.data.timeline.SourceFrame
import com.ritim.ritimcraw.data.timeline.TransformMath
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.components.RitimSheetSize
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min

/** One pointer event of a Frame mode gesture, in the on-screen canvas box's px. */
internal class FrameGestureStep(
    val boxW: Double,
    val boxH: Double,
    val panX: Double,
    val panY: Double,
    val zoom: Double,
    val rotDeg: Double,
    val cx: Double,
    val cy: Double,
)

/**
 * WP 3.4: the Frame mode gesture layer — covers the PREVIEW REGION (a sibling
 * of the canvas, same size), so a gesture that starts here belongs to Frame
 * mode for its whole life (Compose routes a pointer to where it went down:
 * the timeline below never sees it — the "lock to the start region" rule).
 * One finger pans; two fingers pinch-zoom and twist-rotate about their
 * centroid. Nothing moves before the touch slop (a tap is not an edit).
 * [onStart] / [onEnd] bracket one gesture = one undo step (the screen commits on end).
 */
@Composable
internal fun FrameModeGestureLayer(
    canvasAspect: Float,
    onStart: () -> Unit,
    onGesture: (FrameGestureStep) -> Unit,
    onEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val start by rememberUpdatedState(onStart)
    val step by rememberUpdatedState(onGesture)
    val end by rememberUpdatedState(onEnd)
    Box(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(canvasAspect) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    val slop = viewConfiguration.touchSlop
                    var started = false
                    var zoomAcc = 1f
                    var rotAcc = 0f
                    var panAcc = Offset.Zero
                    try {
                        do {
                            val event = awaitPointerEvent()
                            val zoom = event.calculateZoom()
                            val rot = event.calculateRotation()
                            val pan = event.calculatePan()
                            if (!started) {
                                zoomAcc *= zoom
                                rotAcc += rot
                                panAcc += pan
                                val span = event.calculateCentroidSize(useCurrent = false)
                                val moved = abs(1 - zoomAcc) * span > slop ||
                                    abs(rotAcc * PI.toFloat() * span / 180f) > slop ||
                                    panAcc.getDistance() > slop
                                if (moved) {
                                    started = true
                                    start()
                                }
                            }
                            if (started) {
                                val c = event.calculateCentroid(useCurrent = false)
                                if (c.isSpecified && (zoom != 1f || rot != 0f || pan != Offset.Zero)) {
                                    // The canvas box: ProjectCanvasPreview's aspectRatio box, centered.
                                    val bw = min(size.width.toFloat(), size.height * canvasAspect)
                                    val bh = bw / canvasAspect
                                    val left = (size.width - bw) / 2f
                                    val top = (size.height - bh) / 2f
                                    step(
                                        FrameGestureStep(
                                            bw.toDouble(), bh.toDouble(),
                                            pan.x.toDouble(), pan.y.toDouble(),
                                            zoom.toDouble(), rot.toDouble(),
                                            (c.x - left).toDouble(), (c.y - top).toDouble(),
                                        ),
                                    )
                                }
                            }
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        } while (event.changes.any { it.pressed })
                    } finally {
                        if (started) end()
                    }
                }
            },
    )
}

/**
 * WP 3.4: drawn INSIDE the canvas box (ProjectCanvasPreview's overlay slot,
 * unclipped in Frame mode): the content's outline (it may run past the
 * canvas — the translucent ghost underneath shows what the export crops),
 * a warning-color border when part of the canvas would be black, and the
 * engaged snap guides.
 */
@Composable
internal fun FrameModeCanvasOverlay(
    transform: ClipTransform,
    source: SourceFrame,
    guides: Set<FrameModeMath.Guide>,
    modifier: Modifier = Modifier,
) {
    val guideColor = MaterialTheme.colorScheme.primary
    Canvas(modifier = modifier.fillMaxSize()) {
        val p = TransformMath.place(transform, source, size.width.toDouble(), size.height.toDouble())
        val q = FrameModeMath.contentQuad(p)
        val outline = Path().apply {
            moveTo(q[0].toFloat(), q[1].toFloat())
            for (i in 1 until 4) lineTo(q[2 * i].toFloat(), q[2 * i + 1].toFloat())
            close()
        }
        drawPath(outline, Color.White.copy(alpha = 0.8f), style = Stroke(width = 1.dp.toPx()))
        if (FrameModeMath.leavesCanvasUncovered(p)) {
            drawRect(UncoveredWarning, style = Stroke(width = 2.dp.toPx()))
        }
        val w = size.width
        val h = size.height
        val sw = 1.5.dp.toPx()
        for (g in guides) {
            when (g) {
                FrameModeMath.Guide.CENTER_X -> drawLine(guideColor, Offset(w / 2, 0f), Offset(w / 2, h), sw)
                FrameModeMath.Guide.CENTER_Y -> drawLine(guideColor, Offset(0f, h / 2), Offset(w, h / 2), sw)
                FrameModeMath.Guide.EDGE_LEFT -> drawLine(guideColor, Offset(0f, 0f), Offset(0f, h), sw * 2)
                FrameModeMath.Guide.EDGE_RIGHT -> drawLine(guideColor, Offset(w, 0f), Offset(w, h), sw * 2)
                FrameModeMath.Guide.EDGE_TOP -> drawLine(guideColor, Offset(0f, 0f), Offset(w, 0f), sw * 2)
                FrameModeMath.Guide.EDGE_BOTTOM -> drawLine(guideColor, Offset(0f, h), Offset(w, h), sw * 2)
                FrameModeMath.Guide.ANGLE -> Unit
            }
        }
    }
}

/** The uncovered-canvas warning border (amber). */
private val UncoveredWarning = Color(0xFFFFB300)

/** Frame mode's bottom tools (replaces the clip toolbar while Frame mode is on). */
internal enum class FrameTool {
    DONE, FIT, FILL,
    /** WP 3.2: PiP corner shortcuts and the way back to full screen. */
    PIP_TOP_LEFT, PIP_TOP_RIGHT, PIP_BOTTOM_LEFT, PIP_BOTTOM_RIGHT, FULL_SCREEN,
    ROTATE_90, FLIP_H, FLIP_V, RESET, ORIGINAL, VALUES,
}

/**
 * WP 3.4: the Frame mode toolbar — the clip toolbar's shape (64dp row of
 * icon + short label, scrolls when narrow). FIT / FILL light up when the
 * clip is in that automatic mode.
 */
@Composable
internal fun FrameModeToolbar(
    mode: ClipTransform.Mode,
    onTool: (FrameTool) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tools = FrameTool.entries
    BoxWithConstraints(modifier = modifier.fillMaxWidth().height(64.dp)) {
        val itemWidth = (maxWidth / tools.size).coerceAtLeast(72.dp)
        Row(modifier = Modifier.fillMaxHeight().horizontalScroll(rememberScrollState())) {
            tools.forEach { tool ->
                val active = (tool == FrameTool.FIT && mode == ClipTransform.Mode.FIT) ||
                    (tool == FrameTool.FILL && mode == ClipTransform.Mode.FILL)
                val color = if (active || tool == FrameTool.DONE) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
                Column(
                    modifier = Modifier
                        .width(itemWidth)
                        .fillMaxHeight()
                        .clickable(role = Role.Button) { onTool(tool) }
                        .padding(horizontal = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    // The label is the accessible name ONCE (on the icon); the visible word is not re-read.
                    val label = stringResource(frameToolLabel(tool))
                    val description = frameToolDescription(tool)?.let { stringResource(it) } ?: label
                    Icon(frameToolIcon(tool), contentDescription = description, tint = color, modifier = Modifier.size(24.dp))
                    Text(
                        text = label,
                        modifier = Modifier.clearAndSetSemantics {},
                        style = MaterialTheme.typography.labelMedium,
                        color = color,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

private fun frameToolLabel(tool: FrameTool): Int = when (tool) {
    FrameTool.DONE -> R.string.timeline_frame_done
    FrameTool.FIT -> R.string.timeline_frame_fit
    FrameTool.FILL -> R.string.timeline_frame_fill
    FrameTool.PIP_TOP_LEFT -> R.string.timeline_frame_pip_tl
    FrameTool.PIP_TOP_RIGHT -> R.string.timeline_frame_pip_tr
    FrameTool.PIP_BOTTOM_LEFT -> R.string.timeline_frame_pip_bl
    FrameTool.PIP_BOTTOM_RIGHT -> R.string.timeline_frame_pip_br
    FrameTool.FULL_SCREEN -> R.string.timeline_frame_full_screen
    FrameTool.ROTATE_90 -> R.string.timeline_frame_rotate_90
    FrameTool.FLIP_H -> R.string.timeline_frame_flip_h
    FrameTool.FLIP_V -> R.string.timeline_frame_flip_v
    FrameTool.RESET -> R.string.timeline_frame_reset
    FrameTool.ORIGINAL -> R.string.timeline_frame_original
    FrameTool.VALUES -> R.string.timeline_frame_values
}

/** The accessible name when the short label alone is not enough (WP 3.2 PiP corners). */
private fun frameToolDescription(tool: FrameTool): Int? = when (tool) {
    FrameTool.PIP_TOP_LEFT -> R.string.timeline_frame_pip_tl_desc
    FrameTool.PIP_TOP_RIGHT -> R.string.timeline_frame_pip_tr_desc
    FrameTool.PIP_BOTTOM_LEFT -> R.string.timeline_frame_pip_bl_desc
    FrameTool.PIP_BOTTOM_RIGHT -> R.string.timeline_frame_pip_br_desc
    else -> null
}

@Composable
private fun frameToolIcon(tool: FrameTool): Painter = when (tool) {
    FrameTool.DONE -> rememberVectorPainter(Icons.Filled.Check)
    FrameTool.FIT -> painterResource(R.drawable.ic_frame_fit)
    FrameTool.FILL -> painterResource(R.drawable.ic_frame_fill)
    FrameTool.PIP_TOP_LEFT -> painterResource(R.drawable.ic_frame_pip_tl)
    FrameTool.PIP_TOP_RIGHT -> painterResource(R.drawable.ic_frame_pip_tr)
    FrameTool.PIP_BOTTOM_LEFT -> painterResource(R.drawable.ic_frame_pip_bl)
    FrameTool.PIP_BOTTOM_RIGHT -> painterResource(R.drawable.ic_frame_pip_br)
    FrameTool.FULL_SCREEN -> painterResource(R.drawable.ic_frame_full_screen)
    FrameTool.ROTATE_90 -> painterResource(R.drawable.ic_frame_rotate_90)
    FrameTool.FLIP_H -> painterResource(R.drawable.ic_frame_flip_h)
    FrameTool.FLIP_V -> painterResource(R.drawable.ic_frame_flip_v)
    FrameTool.RESET -> rememberVectorPainter(Icons.Filled.Refresh)
    FrameTool.ORIGINAL -> painterResource(R.drawable.ic_frame_original)
    FrameTool.VALUES -> rememberVectorPainter(Icons.Filled.Edit)
}

/**
 * WP 3.4: numeric entry (RitimSheet Compact): scale % of fit, X / Y offset in
 * % of the canvas, angle in degrees. Apply = one undo step; an unparsable
 * field keeps its current value.
 */
@Composable
internal fun FrameValuesSheet(
    initial: FrameModeMath.Numeric,
    onApply: (FrameModeMath.Numeric) -> Unit,
    onDismiss: () -> Unit,
) {
    fun fmt(v: Double) = String.format(Locale.ROOT, "%.1f", v)
    var scale by rememberSaveable { mutableStateOf(fmt(initial.scalePct)) }
    var x by rememberSaveable { mutableStateOf(fmt(initial.xPct)) }
    var y by rememberSaveable { mutableStateOf(fmt(initial.yPct)) }
    var angle by rememberSaveable { mutableStateOf(fmt(initial.angleDeg)) }
    val start = remember(initial) { listOf(fmt(initial.scalePct), fmt(initial.xPct), fmt(initial.yPct), fmt(initial.angleDeg)) }
    fun parse(s: String, fallback: Double) = s.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() } ?: fallback
    RitimSheet(
        title = stringResource(R.string.timeline_frame_values_title),
        onDismiss = onDismiss,
        size = RitimSheetSize.Compact,
        dirty = listOf(scale, x, y, angle) != start,
        footer = {
            androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.timeline_frame_cancel)) }
            TextButton(
                onClick = {
                    onApply(
                        FrameModeMath.Numeric(
                            scalePct = parse(scale, initial.scalePct),
                            xPct = parse(x, initial.xPct),
                            yPct = parse(y, initial.yPct),
                            angleDeg = parse(angle, initial.angleDeg),
                        ),
                    )
                },
            ) { Text(stringResource(R.string.timeline_frame_apply)) }
        },
    ) {
        val kb = KeyboardOptions(keyboardType = KeyboardType.Decimal)
        val fieldMod = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
        OutlinedTextField(scale, { scale = it }, fieldMod, label = { Text(stringResource(R.string.timeline_frame_scale)) }, singleLine = true, keyboardOptions = kb)
        OutlinedTextField(x, { x = it }, fieldMod, label = { Text(stringResource(R.string.timeline_frame_x)) }, singleLine = true, keyboardOptions = kb)
        OutlinedTextField(y, { y = it }, fieldMod, label = { Text(stringResource(R.string.timeline_frame_y)) }, singleLine = true, keyboardOptions = kb)
        OutlinedTextField(angle, { angle = it }, fieldMod, label = { Text(stringResource(R.string.timeline_frame_angle)) }, singleLine = true, keyboardOptions = kb)
    }
}
