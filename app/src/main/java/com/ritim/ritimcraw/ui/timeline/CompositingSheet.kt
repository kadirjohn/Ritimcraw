package com.ritim.ritimcraw.ui.timeline

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.timeline.BlendMode
import com.ritim.ritimcraw.data.timeline.ClipCompositing
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.components.RitimSheetSize
import com.ritim.ritimcraw.ui.theme.Tnum
import kotlin.math.roundToInt

/**
 * WP 3.2 "Opacity and blend" (Edit mode clip tool): an opacity slider 0–100 %
 * and the eight blend chips. Every change goes out at once through [onChange]
 * (the screen applies it as a MERGED history step, so the preview shows it
 * live and the whole visit is one undo step). TalkBack reads the slider as a
 * percent ([stateDescription]).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CompositingSheet(
    value: ClipCompositing,
    onChange: (ClipCompositing) -> Unit,
    onDismiss: () -> Unit,
) {
    val opacityLabel = stringResource(R.string.timeline_composite_opacity)
    var opacity by remember { mutableFloatStateOf(value.opacity * 100f) }
    val pct = opacity.roundToInt()
    val pctText = stringResource(R.string.timeline_composite_percent, pct)
    RitimSheet(
        title = stringResource(R.string.timeline_composite_title),
        onDismiss = onDismiss,
        size = RitimSheetSize.Compact,
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .heightIn(min = 24.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(opacityLabel, style = MaterialTheme.typography.labelLarge)
            Text(pctText, style = MaterialTheme.typography.labelLarge.merge(Tnum))
        }
        Slider(
            value = opacity,
            onValueChange = {
                opacity = it.roundToInt().toFloat()
                onChange(value.copy(opacity = opacity / 100f))
            },
            valueRange = 0f..100f,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .semantics {
                    contentDescription = opacityLabel
                    stateDescription = pctText
                },
        )
        Text(
            stringResource(R.string.timeline_composite_blend),
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BlendMode.entries.forEach { mode ->
                FilterChip(
                    selected = value.blend == mode,
                    onClick = { onChange(value.copy(blend = mode, opacity = opacity / 100f)) },
                    label = { Text(stringResource(blendLabel(mode)), maxLines = 1) },
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }
        TextButton(
            onClick = {
                opacity = 100f
                onChange(ClipCompositing.DEFAULT.copy(extras = value.extras))
            },
            enabled = !value.isDefault,
            modifier = Modifier.padding(horizontal = 8.dp),
        ) {
            Text(stringResource(R.string.timeline_composite_reset))
        }
        Spacer(Modifier.height(8.dp))
    }
}

private fun blendLabel(mode: BlendMode): Int = when (mode) {
    BlendMode.NORMAL -> R.string.blend_normal
    BlendMode.ADD -> R.string.blend_add
    BlendMode.MULTIPLY -> R.string.blend_multiply
    BlendMode.SCREEN -> R.string.blend_screen
    BlendMode.OVERLAY -> R.string.blend_overlay
    BlendMode.SOFT_LIGHT -> R.string.blend_soft_light
    BlendMode.DIFFERENCE -> R.string.blend_difference
    BlendMode.LUMINOSITY -> R.string.blend_luminosity
}
