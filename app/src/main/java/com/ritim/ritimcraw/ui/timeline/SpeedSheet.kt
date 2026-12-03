package com.ritim.ritimcraw.ui.timeline

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.timeline.AudioRetime
import com.ritim.ritimcraw.ui.components.CompactSegmented
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.components.RitimSheetSize
import com.ritim.ritimcraw.ui.theme.Tnum
import com.ritim.ritimcraw.ui.timeline.SpeedSheetModel.Seg
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln

/**
 * WP 4.6: the clip's Speed sheet. Two tabs over one draft
 * ([SpeedSheetModel.Draft]): Constant (presets, a log slider 0.1x-8x) and
 * Ramp (presets, a curve view with draggable segment boundaries — a haptic
 * tick per timeline frame crossed — and the segment list with per-segment
 * start / end speed). Shared options: Reverse, Frame blend, audio mode and
 * "Ripple following clips" (plan Q3 default).
 *
 * The sheet edits a local draft; Apply sends the map once ([onApply], null
 * = back to plain 1x) so the whole visit is one undo step. A live merged
 * preview is deliberately not used: each retime fits the clip to whole
 * frames from its CURRENT consumption, so chained live edits would drift.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SpeedSheet(
    initial: SpeedSheetModel.Draft,
    consumedFrames: Double,
    fps: Double,
    onApply: (SpeedSheetModel.Draft) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember { mutableStateOf(initial) }
    var selectedSeg by remember { mutableIntStateOf(0) }
    val warning = SpeedSheetModel.pitchWarning(draft, consumedFrames)
    val seconds = SpeedSheetModel.resultFrames(draft, consumedFrames) / fps.coerceAtLeast(1.0)
    RitimSheet(
        title = stringResource(R.string.speed_title),
        onDismiss = onDismiss,
        size = RitimSheetSize.Tall,
        dirty = draft != initial,
        footer = {
            TextButton(onClick = {
                draft = SpeedSheetModel.Draft(ripple = draft.ripple)
                selectedSeg = 0
            }) { Text(stringResource(R.string.speed_reset)) }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.speed_cancel)) }
            TextButton(onClick = { onApply(draft) }) { Text(stringResource(R.string.speed_apply)) }
        },
    ) {
        CompactSegmented(
            options = listOf(stringResource(R.string.speed_tab_constant), stringResource(R.string.speed_tab_ramp)),
            selectedIndex = draft.tab.ordinal,
            onSelect = { draft = draft.copy(tab = SpeedSheetModel.Tab.entries[it]) },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
        )
        when (draft.tab) {
            SpeedSheetModel.Tab.CONSTANT -> ConstantTab(draft.speed) { draft = draft.copy(speed = it) }
            SpeedSheetModel.Tab.RAMP -> RampTab(
                draft = draft,
                consumedFrames = consumedFrames,
                fps = fps,
                selected = selectedSeg.coerceIn(0, draft.segments.lastIndex),
                onSelect = { selectedSeg = it },
                onSegments = { draft = draft.copy(segments = it) },
            )
        }
        Text(
            stringResource(R.string.speed_new_length, SpeedSheetModel.formatSpeed(Math.round(seconds * 10) / 10.0)),
            style = MaterialTheme.typography.labelLarge.merge(Tnum),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        SwitchRow(stringResource(R.string.speed_reverse), draft.reverse) { draft = draft.copy(reverse = it) }
        SwitchRow(stringResource(R.string.speed_frame_blend), draft.blend) { draft = draft.copy(blend = it) }
        Text(
            stringResource(R.string.speed_audio),
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AudioRetime.entries.forEach { mode ->
                FilterChip(
                    selected = draft.audio == mode,
                    onClick = { draft = draft.copy(audio = mode) },
                    label = { Text(stringResource(audioLabel(mode)), maxLines = 1) },
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }
        if (warning) {
            Text(
                stringResource(R.string.speed_pitch_warning),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        SwitchRow(stringResource(R.string.speed_ripple), draft.ripple) { draft = draft.copy(ripple = it) }
        Spacer(Modifier.height(8.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConstantTab(speed: Double, onSpeed: (Double) -> Unit) {
    val label = stringResource(R.string.speed_slider)
    val valueText = stringResource(R.string.speed_value, SpeedSheetModel.formatSpeed(speed))
    SpeedSliderRow(label, valueText, speed, onSpeed)
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SpeedSheetModel.PRESETS.forEach { v ->
            FilterChip(
                selected = abs(speed - v) < 1e-9,
                onClick = { onSpeed(v) },
                label = {
                    Text(stringResource(R.string.speed_value, SpeedSheetModel.formatSpeed(v)), maxLines = 1)
                },
                modifier = Modifier.heightIn(min = 48.dp),
            )
        }
    }
}

/** A label + value header over a log-scale speed slider (0.1x-8x). */
@Composable
private fun SpeedSliderRow(label: String, valueText: String, speed: Double, onSpeed: (Double) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .heightIn(min = 24.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge)
        Text(valueText, style = MaterialTheme.typography.labelLarge.merge(Tnum))
    }
    Slider(
        value = SpeedSheetModel.speedToSlider(speed),
        onValueChange = { onSpeed(SpeedSheetModel.sliderToSpeed(it)) },
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .semantics {
                contentDescription = label
                stateDescription = valueText
            },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RampTab(
    draft: SpeedSheetModel.Draft,
    consumedFrames: Double,
    fps: Double,
    selected: Int,
    onSelect: (Int) -> Unit,
    onSegments: (List<Seg>) -> Unit,
) {
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SpeedSheetModel.RampPreset.entries.forEach { p ->
            FilterChip(
                selected = draft.segments == SpeedSheetModel.preset(p),
                onClick = {
                    onSegments(SpeedSheetModel.preset(p))
                    onSelect(0)
                },
                label = { Text(stringResource(presetLabel(p)), maxLines = 1) },
                modifier = Modifier.heightIn(min = 48.dp),
            )
        }
    }
    SpeedCurve(draft.segments, SpeedSheetModel.segmentFrames(draft, consumedFrames), onSegments)
    draft.segments.forEachIndexed { i, s ->
        val text = when (s) {
            is Seg.Move -> stringResource(
                R.string.speed_segment,
                i + 1,
                SpeedSheetModel.formatSpeed(s.from),
                SpeedSheetModel.formatSpeed(s.to),
            )
            is Seg.Hold -> stringResource(
                R.string.speed_segment_hold,
                i + 1,
                SpeedSheetModel.formatSpeed(Math.round(s.frames / fps.coerceAtLeast(1.0) * 10) / 10.0),
            )
        }
        val on = i == selected
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium.merge(Tnum),
            color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .fillMaxWidth()
                .selectable(selected = on, role = Role.Tab, onClick = { onSelect(i) })
                .heightIn(min = 48.dp)
                .padding(horizontal = 16.dp, vertical = 14.dp),
        )
    }
    val seg = draft.segments.getOrNull(selected)
    if (seg is Seg.Move) {
        SpeedSliderRow(
            stringResource(R.string.speed_segment_start),
            stringResource(R.string.speed_value, SpeedSheetModel.formatSpeed(seg.from)),
            seg.from,
        ) { onSegments(SpeedSheetModel.setSpeed(draft.segments, selected, end = false, v = it)) }
        SpeedSliderRow(
            stringResource(R.string.speed_segment_end),
            stringResource(R.string.speed_value, SpeedSheetModel.formatSpeed(seg.to)),
            seg.to,
        ) { onSegments(SpeedSheetModel.setSpeed(draft.segments, selected, end = true, v = it)) }
    }
    Row(Modifier.padding(horizontal = 8.dp)) {
        TextButton(
            onClick = { onSegments(SpeedSheetModel.splitSegment(draft.segments, selected)) },
            enabled = seg is Seg.Move && seg.weight >= 2 * SpeedSheetModel.MIN_WEIGHT,
        ) { Text(stringResource(R.string.speed_segment_split)) }
        TextButton(
            onClick = {
                onSegments(SpeedSheetModel.removeSegment(draft.segments, selected))
                onSelect((selected - 1).coerceAtLeast(0))
            },
            enabled = seg is Seg.Hold || draft.segments.count { it is Seg.Move } > 1,
        ) { Text(stringResource(R.string.speed_segment_delete)) }
    }
}

/**
 * The ramp's curve: x = timeline (each segment's real length), y = speed on
 * a log axis 0.1x-8x (a freeze sits on the floor), the 1x line for
 * reference. A horizontal drag near a boundary between two moving segments
 * moves it; each timeline frame the boundary crosses ticks once.
 */
@Composable
private fun SpeedCurve(segs: List<Seg>, frames: List<Double>, onSegments: (List<Seg>) -> Unit) {
    val haptics = LocalHapticFeedback.current
    val segsNow by rememberUpdatedState(segs)
    val framesNow by rememberUpdatedState(frames)
    val onSegmentsNow by rememberUpdatedState(onSegments)
    val grabPx = with(LocalDensity.current) { 24.dp.toPx() }
    val curveColor = MaterialTheme.colorScheme.primary
    val guideColor = MaterialTheme.colorScheme.outlineVariant
    val handleColor = MaterialTheme.colorScheme.onSurface
    val description = stringResource(R.string.speed_ramp_curve)
    // WP 13.5: the drag's TalkBack alternative — each movable boundary steps one
    // MIN_WEIGHT share earlier / later (the same moveBoundary the drag uses).
    val resources = LocalContext.current.resources
    val boundaryActions = segs.indices
        .filter { it < segs.size - 1 && SpeedSheetModel.draggable(segs, it) }
        .flatMap { b ->
            listOf(
                CustomAccessibilityAction(resources.getString(R.string.speed_a11y_boundary_earlier, b + 1)) {
                    val next = SpeedSheetModel.moveBoundary(segsNow, b, -SpeedSheetModel.MIN_WEIGHT)
                    if (next != segsNow) onSegmentsNow(next)
                    next != segsNow
                },
                CustomAccessibilityAction(resources.getString(R.string.speed_a11y_boundary_later, b + 1)) {
                    val next = SpeedSheetModel.moveBoundary(segsNow, b, SpeedSheetModel.MIN_WEIGHT)
                    if (next != segsNow) onSegmentsNow(next)
                    next != segsNow
                },
            )
        }
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(120.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .semantics {
                contentDescription = description
                if (boundaryActions.isNotEmpty()) customActions = boundaryActions
            }
            .pointerInput(Unit) {
                var boundary = -1
                var lastFrame = 0.0
                detectHorizontalDragGestures(
                    onDragStart = { at ->
                        val xs = boundaryXs(framesNow, size.width.toFloat())
                        boundary = xs.indices
                            .filter { SpeedSheetModel.draggable(segsNow, it) }
                            .minByOrNull { abs(xs[it] - at.x) }
                            ?.takeIf { abs(xs[it] - at.x) <= grabPx } ?: -1
                        lastFrame = if (boundary >= 0) floor(framesNow.take(boundary + 1).sum()) else 0.0
                    },
                    onDragEnd = { boundary = -1 },
                    onDragCancel = { boundary = -1 },
                ) { change, dx ->
                    if (boundary < 0) return@detectHorizontalDragGestures
                    change.consume()
                    val f = framesNow
                    val total = f.sum()
                    val moving = f.indices.filter { segsNow[it] is Seg.Move }.sumOf { f[it] }
                    if (total <= 0.0 || moving <= 0.0 || size.width <= 0) return@detectHorizontalDragGestures
                    val dw = dx / size.width * total / moving
                    val next = SpeedSheetModel.moveBoundary(segsNow, boundary, dw)
                    if (next != segsNow) {
                        onSegmentsNow(next)
                        // Per-frame haptic: the boundary's whole timeline frame changed.
                        val frame = floor(f.take(boundary + 1).sum() + dw * moving)
                        if (frame != lastFrame) {
                            lastFrame = frame
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                    }
                }
            },
    ) {
        val w = size.width
        val h = size.height
        val total = frames.sum()
        fun y(v: Double): Float {
            if (v <= 0.0) return h
            val lo = ln(SpeedSheetModel.MIN_SPEED)
            val hi = ln(SpeedSheetModel.MAX_SPEED)
            return (h * (1.0 - (ln(v) - lo) / (hi - lo))).toFloat()
        }
        drawLine(guideColor, Offset(0f, y(1.0)), Offset(w, y(1.0)), strokeWidth = 1.dp.toPx())
        if (total <= 0.0 || frames.size != segs.size) return@Canvas
        val path = Path()
        var x0 = 0.0
        segs.forEachIndexed { i, s ->
            val segW = frames[i] / total * w
            val steps = if (s is Seg.Move && !s.constant) 24 else 1
            for (k in 0..steps) {
                val x = (x0 + segW * k / steps).toFloat()
                val v = when (s) {
                    is Seg.Move -> s.speedAt(k.toDouble() / steps)
                    is Seg.Hold -> 0.0
                }
                if (i == 0 && k == 0) path.moveTo(x, y(v)) else path.lineTo(x, y(v))
            }
            x0 += segW
        }
        drawPath(path, curveColor, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        boundaryXs(frames, w).forEachIndexed { i, bx ->
            if (!SpeedSheetModel.draggable(segs, i)) return@forEachIndexed
            drawLine(handleColor.copy(alpha = 0.5f), Offset(bx, 0f), Offset(bx, h), strokeWidth = 1.dp.toPx())
            drawCircle(handleColor, radius = 5.dp.toPx(), center = Offset(bx, h / 2f))
        }
    }
}

/** x of the boundary after each segment but the last. */
private fun boundaryXs(frames: List<Double>, width: Float): List<Float> {
    val total = frames.sum()
    if (total <= 0.0) return emptyList()
    var acc = 0.0
    return frames.dropLast(1).map {
        acc += it
        (acc / total * width).toFloat()
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null)
    }
}

private fun audioLabel(mode: AudioRetime): Int = when (mode) {
    AudioRetime.PRESERVE_PITCH -> R.string.speed_audio_pitch
    AudioRetime.VARISPEED -> R.string.speed_audio_varispeed
    AudioRetime.MUTE -> R.string.speed_audio_mute
}

private fun presetLabel(p: SpeedSheetModel.RampPreset): Int = when (p) {
    SpeedSheetModel.RampPreset.SPEED_UP -> R.string.speed_ramp_speed_up
    SpeedSheetModel.RampPreset.SLOW_DOWN -> R.string.speed_ramp_slow_down
    SpeedSheetModel.RampPreset.BULLET -> R.string.speed_ramp_bullet
}

/** WP 4.6: the retime glyphs (toolbar tools, clip-body badges); 24-unit strokes. */
internal object RetimeGlyphs {
    private fun glyph(name: String, vararg paths: String): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        paths.forEach {
            addPath(
                pathData = addPathNodes(it),
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
        }
    }.build()

    /** A gauge with its needle. */
    val speed = glyph("speed", "M4 17a8 8 0 1 1 16 0", "M12 17l4-5")

    /** A snowflake. */
    val freeze = glyph("freeze", "M12 3v18", "M4.2 7.5l15.6 9", "M4.2 16.5l15.6-9", "M9.5 4.5L12 7l2.5-2.5", "M9.5 19.5L12 17l2.5 2.5")

    /** A rising speed curve. */
    val ramp = glyph("ramp", "M3 19c7 0 9-14 18-14")

    /** A left arrow (plays backwards). */
    val reverse = glyph("reverse", "M20 12H5", "M10 7l-5 5 5 5")
}
