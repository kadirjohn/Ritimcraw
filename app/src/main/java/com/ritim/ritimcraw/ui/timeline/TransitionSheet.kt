package com.ritim.ritimcraw.ui.timeline

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.timeline.Easing
import com.ritim.ritimcraw.data.timeline.MixSpace
import com.ritim.ritimcraw.data.timeline.TimelineTransition
import com.ritim.ritimcraw.data.timeline.TransitionAlignment
import com.ritim.ritimcraw.data.timeline.TransitionType
import com.ritim.ritimcraw.ui.components.Add
import com.ritim.ritimcraw.ui.components.Remove
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.components.RitimSheetSize
import com.ritim.ritimcraw.ui.theme.Tnum
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * WP 2.3 (plan F1): the transition sheet on the shared [RitimSheet] — opened
 * by a tap on a cut or a chip, or from a clip edge's fade menu. Every control
 * commits at once (one history step each, sliders on release); the screen
 * clamps durations to the handles ([TransitionUi.withDuration]).
 *
 * [transition] null = the slot has no transition yet: only the type grid
 * shows, and picking a type creates it ([onPickType]).
 * [maxFrames] = the longest duration with the transition's current freeze
 * flag; [freezeNeeded] = without freezing, not even one frame fits (the
 * freeze switch then stays on).
 */
@Composable
internal fun TransitionSheet(
    slot: TransitionSlot,
    transition: TimelineTransition?,
    fps: Double,
    maxFrames: Int,
    freezeNeeded: Boolean,
    onPickType: (TransitionType) -> Unit,
    onUpdate: (TimelineTransition) -> Unit,
    onApplyAll: () -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
) {
    val title = stringResource(
        when {
            slot.isCut -> R.string.transition_sheet_title
            slot.leftId == null -> R.string.transition_fade_in
            else -> R.string.transition_fade_out
        },
    )
    RitimSheet(title = title, onDismiss = onDismiss, size = RitimSheetSize.Tall) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            if (transition == null) {
                Text(
                    stringResource(R.string.transition_pick_type),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
            TypeGrid(selected = transition?.type, onPick = onPickType)
            if (transition != null) {
                DurationRow(transition, fps, maxFrames) { d -> onUpdate(transition.copy(durationFrames = d)) }
                if (slot.isCut) {
                    SectionLabel(stringResource(R.string.transition_alignment))
                    ChoiceRow(
                        options = listOf(
                            TransitionAlignment.CENTER to R.string.transition_align_center,
                            TransitionAlignment.END_AT_CUT to R.string.transition_align_end,
                            TransitionAlignment.START_AT_CUT to R.string.transition_align_start,
                        ),
                        selected = transition.alignment,
                    ) { onUpdate(transition.copy(alignment = it)) }
                }
                SectionLabel(stringResource(R.string.transition_easing))
                ChoiceRow(
                    options = listOf(
                        Easing.LINEAR to R.string.transition_easing_linear,
                        Easing.EASE_IN to R.string.transition_easing_in,
                        Easing.EASE_OUT to R.string.transition_easing_out,
                    ),
                    selected = transition.easing,
                ) { onUpdate(transition.copy(easing = it)) }
                ChoiceRow(
                    options = listOf(
                        Easing.EASE_IN_OUT to R.string.transition_easing_in_out,
                        Easing.SMOOTH to R.string.transition_easing_smooth,
                    ),
                    selected = transition.easing,
                ) { onUpdate(transition.copy(easing = it)) }
                FamilyParams(transition, onUpdate)
                SwitchRow(stringResource(R.string.transition_audio_crossfade), transition.audioCrossfade, enabled = true) {
                    onUpdate(transition.copy(audioCrossfade = it))
                }
                SwitchRow(
                    stringResource(R.string.transition_freeze),
                    transition.freezeHandles,
                    enabled = !(freezeNeeded && transition.freezeHandles),
                    // WP 13.5: a locked switch says why (the note under it).
                    disabledReason = stringResource(R.string.transition_freeze_needed),
                ) { onUpdate(transition.copy(freezeHandles = it)) }
                if (freezeNeeded) {
                    Text(
                        stringResource(R.string.transition_freeze_needed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                }
                if (slot.isCut) {
                    ActionButton(stringResource(R.string.transition_apply_all), onApplyAll)
                }
                ActionButton(stringResource(R.string.transition_remove), onRemove)
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

/**
 * WP 2.3: the long press on a clip's open edge — "Fade in from black" at a
 * start edge, "Fade out to black" at an end edge; an edge that already has
 * its fade offers edit / remove instead.
 */
@Composable
internal fun TransitionEdgeMenu(
    slot: TransitionSlot,
    exists: Boolean,
    onFade: () -> Unit,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
) {
    RitimSheet(title = stringResource(R.string.transition_edge_menu_title), onDismiss = onDismiss) {
        Column(Modifier.padding(horizontal = 8.dp)) {
            if (exists) {
                ActionButton(stringResource(R.string.transition_edit), onEdit)
                ActionButton(stringResource(R.string.transition_remove), onRemove)
            } else {
                ActionButton(
                    stringResource(if (slot.leftId == null) R.string.transition_fade_in else R.string.transition_fade_out),
                    onFade,
                )
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

/** The 19 types under their family headers, four per row. */
@Composable
private fun TypeGrid(selected: TransitionType?, onPick: (TransitionType) -> Unit) {
    TransitionUi.families.forEach { (family, types) ->
        SectionLabel(stringResource(familyLabel(family)))
        types.chunked(TYPES_PER_ROW).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
                row.forEach { type ->
                    TypeTile(type, selected == type, Modifier.weight(1f)) { onPick(type) }
                }
                repeat(TYPES_PER_ROW - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

private const val TYPES_PER_ROW = 4

@Composable
private fun TypeTile(type: TransitionType, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val name = stringResource(typeLabel(type))
    val bg = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .heightIn(min = 72.dp)
            .clip(RoundedCornerShape(8.dp))
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = name }
            .padding(vertical = 6.dp),
    ) {
        TransitionGlyph(
            type = type,
            a = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
            b = MaterialTheme.colorScheme.primary,
            line = MaterialTheme.colorScheme.onSurface,
            background = bg,
        )
        Text(
            name,
            style = MaterialTheme.typography.labelSmall,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

/** The duration: −/+ one frame, the frames + seconds read-out, a slider up to the handle limit. */
@Composable
private fun DurationRow(t: TimelineTransition, fps: Double, maxFrames: Int, onCommit: (Int) -> Unit) {
    SectionLabel(stringResource(R.string.transition_duration))
    val max = max(1, maxFrames)
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        IconButton(onClick = { onCommit(t.durationFrames - 1) }, enabled = t.durationFrames > 1) {
            Icon(Remove, contentDescription = stringResource(R.string.transition_duration_shorter))
        }
        Text(
            stringResource(R.string.transition_duration_value, t.durationFrames, TransitionUi.secondsText(t.durationFrames, fps)),
            style = MaterialTheme.typography.bodyLarge.merge(Tnum),
            textAlign = TextAlign.Center,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = { onCommit(t.durationFrames + 1) }, enabled = t.durationFrames < max) {
            Icon(Add, contentDescription = stringResource(R.string.transition_duration_longer))
        }
    }
    // The slider spans 1..min(limit, 5 s): a still or an offline source is "unlimited".
    val sliderMax = min(max, max(2, (5 * fps).roundToInt()))
    if (sliderMax > 1) {
        val label = stringResource(R.string.transition_duration)
        var v by remember(t.durationFrames, sliderMax) { mutableFloatStateOf(min(t.durationFrames, sliderMax).toFloat()) }
        // WP 13.5: TalkBack reads the frames + seconds the drag would commit.
        val valueText = stringResource(
            R.string.transition_duration_value,
            v.roundToInt(),
            TransitionUi.secondsText(v.roundToInt(), fps),
        )
        Slider(
            value = v,
            onValueChange = { v = it },
            valueRange = 1f..sliderMax.toFloat(),
            onValueChangeFinished = { onCommit(v.roundToInt()) },
            modifier = Modifier.fillMaxWidth().semantics {
                contentDescription = label
                stateDescription = valueText
            },
        )
    }
    if (maxFrames < TransitionHandlesUnlimited) {
        Text(
            stringResource(R.string.transition_duration_max, max),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private val TransitionHandlesUnlimited = com.ritim.ritimcraw.data.timeline.TransitionHandles.UNLIMITED

/** The family's own parameters (plan WP 2.3). */
@Composable
private fun FamilyParams(t: TimelineTransition, onUpdate: (TimelineTransition) -> Unit) {
    val p = t.params
    // WP 13.5: the sliders' spoken values (fractions of the frame as a percent, intensity as a factor).
    val percentRes = R.string.a11y_value_percent
    val timesRes = R.string.a11y_value_times
    val resources = LocalContext.current.resources
    val percentText: (Float) -> String = { resources.getString(percentRes, (it * 100f).roundToInt()) }
    val timesText: (Float) -> String = {
        resources.getString(timesRes, String.format(java.util.Locale.getDefault(), "%.2f", it))
    }
    when (t.type.family) {
        TransitionType.Family.MASK -> {
            ParamSlider(stringResource(R.string.transition_softness), p.softness, 0f..0.2f, percentText) {
                onUpdate(t.copy(params = p.copy(softness = it)))
            }
            if (t.type == TransitionType.LUMA_WIPE) {
                SwitchRow(stringResource(R.string.transition_luma_incoming), p.lumaFromIncoming, enabled = true) {
                    onUpdate(t.copy(params = p.copy(lumaFromIncoming = it)))
                }
                SwitchRow(stringResource(R.string.transition_luma_invert), p.invert, enabled = true) {
                    onUpdate(t.copy(params = p.copy(invert = it)))
                }
            }
        }
        TransitionType.Family.MIX -> {
            if (t.type == TransitionType.DIP_WHITE || t.type == TransitionType.FLASH) {
                ParamSlider(stringResource(R.string.transition_intensity), p.intensity, 0.25f..4f, timesText) {
                    onUpdate(t.copy(params = p.copy(intensity = it)))
                }
            }
            SwitchRow(stringResource(R.string.transition_mix_log), p.mixSpace == MixSpace.LOG, enabled = true) {
                onUpdate(t.copy(params = p.copy(mixSpace = if (it) MixSpace.LOG else MixSpace.LINEAR)))
            }
        }
        TransitionType.Family.MOTION -> Unit
        TransitionType.Family.HEAVY -> {
            if (t.type == TransitionType.BLUR_DISSOLVE) {
                ParamSlider(stringResource(R.string.transition_radius), p.radiusFraction, 0.005f..0.1f, percentText) {
                    onUpdate(t.copy(params = p.copy(radiusFraction = it)))
                }
            } else {
                ParamSlider(stringResource(R.string.transition_blur_length), p.blurLengthFraction, 0.05f..1f, percentText) {
                    onUpdate(t.copy(params = p.copy(blurLengthFraction = it)))
                }
            }
        }
    }
}

@Composable
private fun ParamSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    valueText: (Float) -> String,
    onCommit: (Float) -> Unit,
) {
    SectionLabel(label)
    var v by remember(value) { mutableFloatStateOf(value.coerceIn(range.start, range.endInclusive)) }
    val spoken = valueText(v)
    Slider(
        value = v,
        onValueChange = { v = it },
        valueRange = range,
        onValueChangeFinished = { onCommit(v) },
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = label
            stateDescription = spoken
        },
    )
}

@Composable
private fun <T> ChoiceRow(options: List<Pair<T, Int>>, selected: T, onPick: (T) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        options.forEach { (value, res) ->
            FilterChip(
                selected = value == selected,
                onClick = { onPick(value) },
                label = { Text(stringResource(res), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            )
        }
    }
}

@Composable
private fun SwitchRow(
    text: String,
    checked: Boolean,
    enabled: Boolean,
    disabledReason: String? = null,
    onChange: (Boolean) -> Unit,
) {
    val description = if (!enabled && disabledReason != null) {
        stringResource(R.string.a11y_disabled_reason, text, disabledReason)
    } else {
        text
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            enabled = enabled,
            modifier = Modifier.semantics { contentDescription = description },
        )
    }
}

@Composable
private fun ActionButton(text: String, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
        Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
    )
}

internal fun familyLabel(f: TransitionType.Family): Int = when (f) {
    TransitionType.Family.MIX -> R.string.transition_family_mix
    TransitionType.Family.MASK -> R.string.transition_family_mask
    TransitionType.Family.MOTION -> R.string.transition_family_motion
    TransitionType.Family.HEAVY -> R.string.transition_family_heavy
}

internal fun typeLabel(t: TransitionType): Int = when (t) {
    TransitionType.CROSSFADE -> R.string.transition_type_crossfade
    TransitionType.DIP_BLACK -> R.string.transition_type_dip_black
    TransitionType.DIP_WHITE -> R.string.transition_type_dip_white
    TransitionType.ADDITIVE_DISSOLVE -> R.string.transition_type_additive
    TransitionType.FLASH -> R.string.transition_type_flash
    TransitionType.WIPE_LEFT -> R.string.transition_type_wipe_left
    TransitionType.WIPE_RIGHT -> R.string.transition_type_wipe_right
    TransitionType.WIPE_UP -> R.string.transition_type_wipe_up
    TransitionType.WIPE_DOWN -> R.string.transition_type_wipe_down
    TransitionType.PUSH_LEFT -> R.string.transition_type_push_left
    TransitionType.PUSH_RIGHT -> R.string.transition_type_push_right
    TransitionType.PUSH_UP -> R.string.transition_type_push_up
    TransitionType.PUSH_DOWN -> R.string.transition_type_push_down
    TransitionType.IRIS_OPEN -> R.string.transition_type_iris_open
    TransitionType.IRIS_CLOSE -> R.string.transition_type_iris_close
    TransitionType.LUMA_WIPE -> R.string.transition_type_luma_wipe
    TransitionType.BLUR_DISSOLVE -> R.string.transition_type_blur
    TransitionType.WHIP_PAN_LEFT -> R.string.transition_type_whip_left
    TransitionType.WHIP_PAN_RIGHT -> R.string.transition_type_whip_right
}

// ---------------------------------------------------------------------------
// The type glyphs: a small drawn diagram per type (outgoing A grey, incoming
// B accent). Decorative — the tile's own semantics name the type.
// ---------------------------------------------------------------------------

@Composable
private fun TransitionGlyph(type: TransitionType, a: Color, b: Color, line: Color, background: Color) {
    Canvas(Modifier.size(width = 44.dp, height = 30.dp)) {
        if (background != Color.Transparent) drawRect(background)
        val inset = 2.dp.toPx()
        val w = size.width - 2 * inset
        val h = size.height - 2 * inset
        val o = Offset(inset, inset)
        val sz = Size(w, h)
        val stroke = 1.5.dp.toPx()
        when (type) {
            TransitionType.CROSSFADE ->
                drawRect(Brush.horizontalGradient(listOf(a, b), o.x, o.x + w), o, sz)
            TransitionType.DIP_BLACK ->
                drawRect(Brush.horizontalGradient(listOf(a, Color.Black, b), o.x, o.x + w), o, sz)
            TransitionType.DIP_WHITE ->
                drawRect(Brush.horizontalGradient(listOf(a, Color.White, b), o.x, o.x + w), o, sz)
            TransitionType.ADDITIVE_DISSOLVE ->
                drawRect(Brush.horizontalGradient(listOf(a, b.copy(alpha = 0.5f), Color.White, b), o.x, o.x + w), o, sz)
            TransitionType.FLASH -> {
                drawRect(a, o, Size(w / 2, h))
                drawRect(b, Offset(o.x + w / 2, o.y), Size(w / 2, h))
                drawRect(Color.White, Offset(o.x + w * 0.42f, o.y), Size(w * 0.16f, h))
            }
            TransitionType.WIPE_LEFT, TransitionType.WIPE_RIGHT, TransitionType.WIPE_UP, TransitionType.WIPE_DOWN,
            TransitionType.PUSH_LEFT, TransitionType.PUSH_RIGHT, TransitionType.PUSH_UP, TransitionType.PUSH_DOWN,
            -> {
                val (dx, dy) = direction(type)
                val push = type.family == TransitionType.Family.MOTION
                drawRect(a, o, sz)
                // B covers the half the motion came from.
                if (dx != 0f) {
                    val left = if (dx > 0f) o.x else o.x + w / 2
                    drawRect(b, Offset(left, o.y), Size(w / 2, h))
                } else {
                    val top = if (dy > 0f) o.y else o.y + h / 2
                    drawRect(b, Offset(o.x, top), Size(w, h / 2))
                }
                if (push) drawRect(line, o, sz, style = Stroke(stroke))
                arrow(line, center, dx, dy, minOf(w, h) * 0.35f, stroke)
            }
            TransitionType.IRIS_OPEN -> {
                drawRect(a, o, sz)
                drawCircle(b, h * 0.38f, center)
            }
            TransitionType.IRIS_CLOSE -> {
                drawRect(b, o, sz)
                drawCircle(a.copy(alpha = 0.6f), h * 0.38f, center)
            }
            TransitionType.LUMA_WIPE -> {
                val n = 6
                for (i in 0 until n) {
                    val t = i / (n - 1f)
                    drawRect(
                        lerpColor(a, b, t),
                        Offset(o.x + w * i / n, o.y),
                        Size(w / n + 0.5f, h),
                    )
                }
            }
            TransitionType.BLUR_DISSOLVE -> {
                drawRect(Brush.horizontalGradient(listOf(a, b), o.x, o.x + w), o, sz)
                for (i in 1..3) drawCircle(line.copy(alpha = 0.12f * i), h * (0.5f - 0.1f * i), center)
            }
            TransitionType.WHIP_PAN_LEFT, TransitionType.WHIP_PAN_RIGHT -> {
                drawRect(Brush.horizontalGradient(listOf(a, b), o.x, o.x + w), o, sz)
                for (i in 0..3) {
                    val y = o.y + h * (0.2f + 0.2f * i)
                    drawLine(line.copy(alpha = 0.7f), Offset(o.x + w * 0.15f, y), Offset(o.x + w * 0.85f, y), stroke)
                }
                arrow(line, center, if (type == TransitionType.WHIP_PAN_RIGHT) 1f else -1f, 0f, w * 0.3f, stroke)
            }
        }
    }
}

private fun direction(t: TransitionType): Pair<Float, Float> = when (t) {
    TransitionType.WIPE_LEFT, TransitionType.PUSH_LEFT -> -1f to 0f
    TransitionType.WIPE_RIGHT, TransitionType.PUSH_RIGHT -> 1f to 0f
    TransitionType.WIPE_UP, TransitionType.PUSH_UP -> 0f to -1f
    else -> 0f to 1f
}

private fun DrawScope.arrow(color: Color, c: Offset, dx: Float, dy: Float, len: Float, stroke: Float) {
    val tail = Offset(c.x - dx * len, c.y - dy * len)
    val tip = Offset(c.x + dx * len, c.y + dy * len)
    drawLine(color, tail, tip, stroke)
    val head = len * 0.5f
    // Two head strokes at ±45° back from the tip.
    val bx = -dx * head
    val by = -dy * head
    drawLine(color, tip, Offset(tip.x + (bx - by) * 0.707f, tip.y + (by + bx) * 0.707f), stroke)
    drawLine(color, tip, Offset(tip.x + (bx + by) * 0.707f, tip.y + (by - bx) * 0.707f), stroke)
}

private fun lerpColor(x: Color, y: Color, t: Float): Color = Color(
    red = x.red + (y.red - x.red) * t,
    green = x.green + (y.green - x.green) * t,
    blue = x.blue + (y.blue - x.blue) * t,
    alpha = x.alpha + (y.alpha - x.alpha) * t,
)
