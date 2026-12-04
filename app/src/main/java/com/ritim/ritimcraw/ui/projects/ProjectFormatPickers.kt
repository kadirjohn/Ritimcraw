package com.ritim.ritimcraw.ui.projects

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.project2.AspectChoice
import com.ritim.ritimcraw.data.project2.DeliveryProfile
import com.ritim.ritimcraw.data.project2.EncoderCapabilityCheck
import com.ritim.ritimcraw.data.project2.EncoderVerdict
import com.ritim.ritimcraw.data.project2.FrameOrientation
import com.ritim.ritimcraw.data.project2.ProjectFormat
import com.ritim.ritimcraw.data.project2.ProjectFormats
import com.ritim.ritimcraw.data.project2.ResolutionTier
import com.ritim.ritimcraw.data.timeline.FrameRate
import com.ritim.ritimcraw.ui.components.AppSegmentedControl

/*
 * WP 2.4 · the project-format pickers as STATELESS components: each takes the
 * current value and reports a choice, nothing else. The create sheet uses
 * them now; WP 2.5's settings sheet reuses them as is (docs/CREATE_PROJECT.md
 * §7). Thin Compose — every rule they display (chips, labels, validity,
 * proposals) is pure and host-tested elsewhere. Visual layout NOT verified
 * on a device ("görsel doğrulanmadı").
 */

/** A small section heading (screen readers: heading). */
@Composable
internal fun FormSectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier
            .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp)
            .semantics { heading() },
    )
}

/** A supporting / warning line under a field. */
@Composable
internal fun FormNote(text: String, error: Boolean = false, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(horizontal = 16.dp, vertical = 2.dp),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChipFlow(content: @Composable () -> Unit) {
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}

/** Aspect chips ([choices], from `CreateProjectRules.aspectChoices`) + Custom. [selected] null = Custom. */
@Composable
internal fun AspectPicker(
    choices: List<AspectChoice>,
    selected: AspectChoice?,
    onPick: (AspectChoice?) -> Unit,
) {
    ChipFlow {
        for (c in choices) {
            FilterChip(selected = c == selected, onClick = { onPick(c) }, label = { Text(c.label) })
        }
        FilterChip(
            selected = selected == null,
            onClick = { onPick(null) },
            label = { Text(stringResource(R.string.create_project_custom)) },
        )
    }
}

/** Landscape / portrait (a square disables it). */
@Composable
internal fun OrientationPicker(
    orientation: FrameOrientation,
    enabled: Boolean,
    onPick: (FrameOrientation) -> Unit,
) {
    val options = listOf(
        stringResource(R.string.create_project_landscape),
        stringResource(R.string.create_project_portrait),
    )
    AppSegmentedControl(
        options = options,
        selectedIndex = orientation.ordinal,
        onSelect = { if (enabled) onPick(FrameOrientation.entries[it]) },
        minHeight = 48.dp,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

/**
 * The resolution: tier chips for a preset shape, or the Custom width ×
 * height fields (even, 128..8192 — the error comes from the pure rules).
 * The derived output size is always printed under it.
 */
@Composable
internal fun ResolutionPicker(
    format: ProjectFormat,
    customWidthText: String,
    customHeightText: String,
    widthError: Boolean,
    heightError: Boolean,
    onTier: (ResolutionTier) -> Unit,
    onWidth: (String) -> Unit,
    onHeight: (String) -> Unit,
) {
    if (!format.isCustom) {
        ChipFlow {
            for (t in ResolutionTier.entries) {
                FilterChip(selected = t == format.tier, onClick = { onTier(t) }, label = { Text(t.label) })
            }
        }
    } else {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SideField(
                value = customWidthText,
                label = stringResource(R.string.create_project_width),
                error = widthError,
                onValue = onWidth,
                modifier = Modifier.weight(1f),
            )
            SideField(
                value = customHeightText,
                label = stringResource(R.string.create_project_height),
                error = heightError,
                onValue = onHeight,
                modifier = Modifier.weight(1f),
            )
        }
        if (widthError || heightError) FormNote(stringResource(R.string.create_project_size_error), error = true)
    }
    FormNote(stringResource(R.string.create_project_output_size, format.width, format.height))
}

@Composable
private fun SideField(value: String, label: String, error: Boolean, onValue: (String) -> Unit, modifier: Modifier) {
    OutlinedTextField(
        value = value,
        onValueChange = { v -> onValue(v.filter { it.isDigit() }.take(5)) },
        label = { Text(label) },
        singleLine = true,
        isError = error,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = modifier,
    )
}

/** The fps chips ("23.976" … "120"). */
@Composable
internal fun FrameRatePicker(
    choices: List<FrameRate>,
    selected: FrameRate,
    onPick: (FrameRate) -> Unit,
) {
    ChipFlow {
        for (r in choices) {
            FilterChip(
                selected = r == selected,
                onClick = { onPick(r) },
                label = { Text(ProjectFormats.rateLabel(r)) },
            )
        }
    }
}

/** 709 SDR / HLG / PQ. */
@Composable
internal fun DeliveryPicker(selected: DeliveryProfile, onPick: (DeliveryProfile) -> Unit) {
    AppSegmentedControl(
        options = DeliveryProfile.entries.map { stringResource(deliveryLabelRes(it)) },
        selectedIndex = selected.ordinal,
        onSelect = { onPick(DeliveryProfile.entries[it]) },
        minHeight = 48.dp,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

internal fun deliveryLabelRes(p: DeliveryProfile): Int = when (p) {
    DeliveryProfile.SDR_709 -> R.string.create_project_delivery_sdr
    DeliveryProfile.HLG -> R.string.create_project_delivery_hlg
    DeliveryProfile.PQ -> R.string.create_project_delivery_pq
}

/** Image duration chips (seconds). */
@Composable
internal fun StillDurationPicker(seconds: List<Int>, selectedUs: Long, onPick: (Int) -> Unit) {
    ChipFlow {
        for (s in seconds) {
            FilterChip(
                selected = s * 1_000_000L == selectedUs,
                onClick = { onPick(s) },
                label = { Text(stringResource(R.string.create_project_still_value, s)) },
            )
        }
    }
}

/**
 * Background: round swatches (48dp targets, each labelled with its colour
 * name, role RadioButton) + "Custom" with a #RRGGBB field.
 */
@Composable
internal fun BackgroundPicker(
    presets: List<Int>,
    rgb: Int,
    custom: Boolean,
    text: String,
    error: Boolean,
    onPreset: (Int) -> Unit,
    onCustom: () -> Unit,
    onText: (String) -> Unit,
) {
    ChipFlow {
        for (p in presets) {
            val name = stringResource(backgroundNameRes(p))
            val selected = !custom && p == rgb
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .selectable(selected = selected, role = Role.RadioButton, onClick = { onPreset(p) })
                    .semantics { contentDescription = name },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF000000L or p.toLong()))
                        .border(
                            BorderStroke(
                                if (selected) 3.dp else 1.dp,
                                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                            ),
                            CircleShape,
                        ),
                )
            }
        }
        FilterChip(
            selected = custom,
            onClick = onCustom,
            label = { Text(stringResource(R.string.create_project_bg_custom)) },
            modifier = Modifier.padding(top = 4.dp),
        )
    }
    if (custom) {
        OutlinedTextField(
            value = text,
            onValueChange = { v -> onText(v.take(7)) },
            label = { Text(stringResource(R.string.create_project_bg_hex)) },
            singleLine = true,
            isError = error,
            supportingText = if (error) {
                { Text(stringResource(R.string.create_project_bg_error)) }
            } else {
                null
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
        )
    }
}

internal fun backgroundNameRes(rgb: Int): Int = when (rgb) {
    0x000000 -> R.string.create_project_bg_black
    0x333333 -> R.string.create_project_bg_dark
    0x808080 -> R.string.create_project_bg_grey
    0xFFFFFF -> R.string.create_project_bg_white
    0x00B140 -> R.string.create_project_bg_green
    else -> R.string.create_project_bg_custom
}

/**
 * The encoder verdict: nothing when supported (an HEVC-only hint when only
 * HEVC makes it), otherwise the reason + up to two "Use …" proposals
 * (same rate smaller size / same size lower rate). Unknown → the static
 * ceiling warning only.
 */
@Composable
internal fun EncoderVerdictCard(verdict: EncoderVerdict, format: ProjectFormat, onApply: (ProjectFormat) -> Unit) {
    when (verdict) {
        is EncoderVerdict.Supported -> if (verdict.hevcOnly) FormNote(stringResource(R.string.create_project_encoder_hevc_only))
        is EncoderVerdict.Unknown -> if (verdict.beyondCommonLimits) {
            FormNote(stringResource(R.string.create_project_encoder_common_limit), error = true)
        }
        is EncoderVerdict.Unsupported -> Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val rate = ProjectFormats.rateLabel(format.rate)
                Text(
                    text = when (verdict.reason) {
                        EncoderVerdict.Unsupported.Reason.ALIGNMENT ->
                            stringResource(R.string.create_project_encoder_alignment, format.width, format.height)
                        EncoderVerdict.Unsupported.Reason.SIZE ->
                            stringResource(R.string.create_project_encoder_size, format.width, format.height)
                        EncoderVerdict.Unsupported.Reason.RATE ->
                            stringResource(R.string.create_project_encoder_rate, format.width, format.height, rate)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                val proposals = listOfNotNull(verdict.sameRate, verdict.sameSize)
                if (proposals.isNotEmpty()) {
                    Text(stringResource(R.string.create_project_encoder_nearest), style = MaterialTheme.typography.labelMedium)
                    for (p in proposals) {
                        OutlinedButton(
                            onClick = { onApply(p) },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(stringResource(R.string.create_project_encoder_use, EncoderCapabilityCheck.proposalText(p)))
                        }
                    }
                }
            }
        }
    }
}
