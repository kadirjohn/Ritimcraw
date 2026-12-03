package com.ritim.ritimcraw.ui.timeline

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.timeline.Easing
import com.ritim.ritimcraw.data.timeline.TitleAlign
import com.ritim.ritimcraw.data.timeline.TitleAnimType
import com.ritim.ritimcraw.data.timeline.TitleStyle
import com.ritim.ritimcraw.ui.components.CompactSegmented
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.components.RitimSheetSize
import com.ritim.ritimcraw.ui.theme.Tnum
import java.util.Locale
import kotlin.math.roundToInt

/**
 * WP 5.4 (plan F2): the Title sheet — Text · Style (font, weight, size, colour,
 * outline, shadow, box, alignment, max width) · Animation (in / out type chips,
 * duration, easing, letter delay, caret).
 *
 * Every change goes out at once through [onChange] (the screen applies
 * [TitleSheetModel.edit] as a MERGED history step, the CompositingSheet
 * pattern): the preview shows it live and the whole visit is one undo step.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TitleSheet(
    initial: TitleSheetModel.Draft,
    clipFrames: Int,
    fps: Double,
    onChange: (TitleSheetModel.Draft) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember { mutableStateOf(initial) }
    var tab by rememberSaveable { mutableStateOf(TitleSheetModel.Tab.TEXT) }
    fun update(d: TitleSheetModel.Draft) {
        draft = d
        onChange(d)
    }
    RitimSheet(
        title = stringResource(R.string.title_sheet_title),
        onDismiss = onDismiss,
        size = RitimSheetSize.Tall,
    ) {
        CompactSegmented(
            options = listOf(
                stringResource(R.string.title_tab_text),
                stringResource(R.string.title_tab_style),
                stringResource(R.string.title_tab_animation),
            ),
            selectedIndex = tab.ordinal,
            onSelect = { tab = TitleSheetModel.Tab.entries[it] },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
        )
        when (tab) {
            TitleSheetModel.Tab.TEXT -> OutlinedTextField(
                value = draft.text,
                onValueChange = { update(draft.copy(text = it)) },
                label = { Text(stringResource(R.string.title_text_label)) },
                minLines = 2,
                maxLines = 6,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )
            TitleSheetModel.Tab.STYLE -> StyleTab(draft.style) { update(draft.copy(style = it)) }
            TitleSheetModel.Tab.ANIMATION -> AnimationTab(draft, clipFrames, fps, ::update)
        }
        Spacer(Modifier.height(8.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StyleTab(style: TitleStyle, onStyle: (TitleStyle) -> Unit) {
    SectionLabel(stringResource(R.string.title_font))
    ChipRow {
        TitleSheetModel.FONTS.forEach { f ->
            FilterChip(
                selected = style.fontFamily == f,
                onClick = { onStyle(style.copy(fontFamily = f)) },
                label = { Text(stringResource(fontLabel(f)), maxLines = 1) },
                modifier = Modifier.heightIn(min = 48.dp),
            )
        }
        FilterChip(
            selected = style.italic,
            onClick = { onStyle(style.copy(italic = !style.italic)) },
            label = { Text(stringResource(R.string.title_italic), maxLines = 1) },
            modifier = Modifier.heightIn(min = 48.dp),
        )
    }
    LabeledSlider(
        label = stringResource(R.string.title_weight),
        valueText = style.weight.toString(),
        value = style.weight.toFloat(),
        range = TitleStyle.MIN_WEIGHT.toFloat()..TitleStyle.MAX_WEIGHT.toFloat(),
        steps = 7,
    ) { onStyle(style.copy(weight = (it / 100f).roundToInt() * 100)) }
    LabeledSlider(
        label = stringResource(R.string.title_size),
        valueText = stringResource(R.string.title_percent, (style.sizeFraction * 100f).roundToInt()),
        value = style.sizeFraction.coerceIn(0.02f, 0.3f),
        range = 0.02f..0.3f,
    ) { onStyle(style.copy(sizeFraction = it)) }
    SectionLabel(stringResource(R.string.title_color))
    Swatches(style.colorSrgb) { onStyle(style.copy(colorSrgb = it)) }

    SwitchRow(stringResource(R.string.title_stroke), style.stroke != null) {
        onStyle(TitleSheetModel.withStroke(style, it))
    }
    style.stroke?.let { s ->
        LabeledSlider(
            label = stringResource(R.string.title_stroke_width),
            valueText = stringResource(R.string.title_percent, (s.widthEm * 100f).roundToInt()),
            value = s.widthEm.coerceIn(0.01f, 0.25f),
            range = 0.01f..0.25f,
        ) { onStyle(style.copy(stroke = s.copy(widthEm = it))) }
        SectionLabel(stringResource(R.string.title_stroke_color))
        Swatches(s.colorSrgb) { onStyle(style.copy(stroke = s.copy(colorSrgb = it))) }
    }

    SwitchRow(stringResource(R.string.title_shadow), style.shadow != null) {
        onStyle(TitleSheetModel.withShadow(style, it))
    }
    style.shadow?.let { s ->
        LabeledSlider(
            label = stringResource(R.string.title_shadow_blur),
            valueText = stringResource(R.string.title_percent, (s.blurEm * 100f).roundToInt()),
            value = s.blurEm.coerceIn(0f, 0.5f),
            range = 0f..0.5f,
        ) { onStyle(style.copy(shadow = s.copy(blurEm = it))) }
    }

    SwitchRow(stringResource(R.string.title_box), style.box != null) {
        onStyle(TitleSheetModel.withBox(style, it))
    }
    style.box?.let { b ->
        SectionLabel(stringResource(R.string.title_box_color))
        Swatches(b.colorSrgb, ignoreAlpha = true) {
            onStyle(style.copy(box = b.copy(colorSrgb = TitleSheetModel.keepAlpha(b.colorSrgb, it))))
        }
    }

    SectionLabel(stringResource(R.string.title_align))
    ChipRow {
        TitleAlign.entries.forEach { a ->
            FilterChip(
                selected = style.align == a,
                onClick = { onStyle(style.copy(align = a)) },
                label = { Text(stringResource(alignLabel(a)), maxLines = 1) },
                modifier = Modifier.heightIn(min = 48.dp),
            )
        }
    }
    LabeledSlider(
        label = stringResource(R.string.title_max_width),
        valueText = stringResource(R.string.title_percent, (style.maxWidthFraction * 100f).roundToInt()),
        value = style.maxWidthFraction.coerceIn(0.2f, 1f),
        range = 0.2f..1f,
    ) { onStyle(style.copy(maxWidthFraction = it)) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AnimationTab(
    draft: TitleSheetModel.Draft,
    clipFrames: Int,
    fps: Double,
    onDraft: (TitleSheetModel.Draft) -> Unit,
) {
    var exitSide by rememberSaveable { mutableStateOf(false) }
    CompactSegmented(
        options = listOf(stringResource(R.string.title_anim_in), stringResource(R.string.title_anim_out)),
        selectedIndex = if (exitSide) 1 else 0,
        onSelect = { exitSide = it == 1 },
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    )
    val side = if (exitSide) draft.exit else draft.enter
    fun set(s: TitleSheetModel.Side) = onDraft(if (exitSide) draft.copy(exit = s) else draft.copy(enter = s))
    ChipRow {
        TitleAnimType.entries.forEach { t ->
            FilterChip(
                selected = side.type == t,
                onClick = { set(side.copy(type = t)) },
                label = { Text(stringResource(animLabel(t)), maxLines = 1) },
                modifier = Modifier.heightIn(min = 48.dp),
            )
        }
    }
    if (side.type == TitleAnimType.NONE) return
    val maxFrames = minOf(TitleSheetModel.framesOf(TitleSheetModel.MAX_ANIM_SECONDS, fps), clipFrames).coerceAtLeast(2)
    LabeledSlider(
        label = stringResource(R.string.title_anim_duration),
        valueText = stringResource(R.string.title_seconds, seconds(side.durationFrames.toFloat(), fps)),
        value = side.durationFrames.coerceIn(1, maxFrames).toFloat(),
        range = 1f..maxFrames.toFloat(),
    ) { set(side.copy(durationFrames = it.roundToInt().coerceAtLeast(1))) }
    SectionLabel(stringResource(R.string.transition_easing))
    ChipRow {
        Easing.entries.forEach { e ->
            FilterChip(
                selected = side.easing == e,
                onClick = { set(side.copy(easing = e)) },
                label = { Text(stringResource(easingLabel(e)), maxLines = 1) },
                modifier = Modifier.heightIn(min = 48.dp),
            )
        }
    }
    if (side.type == TitleAnimType.LETTER_BY_LETTER) {
        LabeledSlider(
            label = stringResource(R.string.title_anim_delay),
            valueText = stringResource(R.string.title_seconds, seconds(side.staggerFrames, fps)),
            value = side.staggerFrames.coerceIn(0f, TitleSheetModel.MAX_STAGGER_FRAMES),
            range = 0f..TitleSheetModel.MAX_STAGGER_FRAMES,
            steps = (TitleSheetModel.MAX_STAGGER_FRAMES * 2).toInt() - 1,
        ) { set(side.copy(staggerFrames = (it * 2f).roundToInt() / 2f)) }
    }
    if (side.type == TitleAnimType.TYPEWRITER) {
        SwitchRow(stringResource(R.string.title_anim_caret), side.cursor) { set(side.copy(cursor = it)) }
    }
}

private fun seconds(frames: Float, fps: Double): String =
    String.format(Locale.getDefault(), "%.2f", frames / fps.coerceAtLeast(1.0))

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChipRow(content: @Composable () -> Unit) {
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}

@Composable
private fun LabeledSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    onValue: (Float) -> Unit,
) {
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
        value = value,
        onValueChange = onValue,
        valueRange = range,
        steps = steps,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .semantics {
                contentDescription = label
                stateDescription = valueText
            },
    )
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

/** The colour picker: the swatch palette, 48dp targets, each named for TalkBack. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Swatches(current: Long, ignoreAlpha: Boolean = false, onPick: (Long) -> Unit) {
    val outline = MaterialTheme.colorScheme.outline
    val selectedRing = MaterialTheme.colorScheme.primary
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp),
    ) {
        TitleSheetModel.SWATCHES.forEachIndexed { i, c ->
            val selected = if (ignoreAlpha) (current and 0xFFFFFFL) == (c and 0xFFFFFFL) else current == c
            val name = stringResource(colorName(i))
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .selectable(selected = selected, role = Role.RadioButton, onClick = { onPick(c) })
                    .semantics { contentDescription = name },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(32.dp)
                        .border(if (selected) 3.dp else 1.dp, if (selected) selectedRing else outline, CircleShape)
                        .padding(if (selected) 4.dp else 1.dp)
                        .background(Color(c.toInt()), CircleShape),
                )
            }
        }
    }
}

private fun fontLabel(f: String): Int = when (f) {
    "serif" -> R.string.title_font_serif
    "mono" -> R.string.title_font_mono
    else -> R.string.title_font_inter
}

private fun alignLabel(a: TitleAlign): Int = when (a) {
    TitleAlign.LEFT -> R.string.title_align_left
    TitleAlign.CENTER -> R.string.title_align_center
    TitleAlign.RIGHT -> R.string.title_align_right
}

private fun easingLabel(e: Easing): Int = when (e) {
    Easing.LINEAR -> R.string.transition_easing_linear
    Easing.EASE_IN -> R.string.transition_easing_in
    Easing.EASE_OUT -> R.string.transition_easing_out
    Easing.EASE_IN_OUT -> R.string.transition_easing_in_out
    Easing.SMOOTH -> R.string.transition_easing_smooth
}

private fun animLabel(t: TitleAnimType): Int = when (t) {
    TitleAnimType.NONE -> R.string.title_anim_none
    TitleAnimType.FADE -> R.string.title_anim_fade
    TitleAnimType.BLUR -> R.string.title_anim_blur
    TitleAnimType.LETTER_BY_LETTER -> R.string.title_anim_letters
    TitleAnimType.TYPEWRITER -> R.string.title_anim_typewriter
    TitleAnimType.SLIDE_UP -> R.string.title_anim_slide_up
    TitleAnimType.SLIDE_DOWN -> R.string.title_anim_slide_down
    TitleAnimType.SLIDE_LEFT -> R.string.title_anim_slide_left
    TitleAnimType.SLIDE_RIGHT -> R.string.title_anim_slide_right
    TitleAnimType.SCALE_UP -> R.string.title_anim_scale_up
    TitleAnimType.SCALE_DOWN -> R.string.title_anim_scale_down
}

private fun colorName(i: Int): Int = when (i) {
    0 -> R.string.title_color_white
    1 -> R.string.title_color_black
    2 -> R.string.title_color_yellow
    3 -> R.string.title_color_orange
    4 -> R.string.title_color_red
    5 -> R.string.title_color_pink
    6 -> R.string.title_color_purple
    7 -> R.string.title_color_blue
    8 -> R.string.title_color_cyan
    else -> R.string.title_color_green
}
