package com.ritim.ritimcraw.ui.timeline

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.timeline.TimelineTrack
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.components.RitimSheetSize
import com.ritim.ritimcraw.ui.theme.Tnum
import com.ritim.ritimcraw.ui.timeline.AudioClipOptions.Param

/**
 * WP 4.6: ONE audio clip parameter (level / pan / fade in / fade out) in a Compact
 * [RitimSheet] — the audio clip toolbar opens it per tool (docs/AUDIO_CLIP_OPTIONS.md).
 *
 * The value moves live under the finger; [onCommit] fires once when the drag settles
 * (and on a double-tap reset) — the screen writes the clip's `AudioClip` row and
 * records ONE undo step ([EditJournal]). The row is the only store of these values
 * (the mix, the export and the waveform all read it).
 *
 * THE RATE GATE (AUD-06): a NEW row needs the source's real sample rate; when it is
 * not known yet ([enabled] false) the slider is disabled with the honest hint.
 */
@Composable
internal fun AudioParamSheet(
    param: Param,
    initial: Float,
    enabled: Boolean,
    onCommit: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    var value by remember(param) { mutableStateOf(initial) }
    RitimSheet(
        title = stringResource(paramLabel(param)),
        onDismiss = onDismiss,
        size = RitimSheetSize.Compact,
    ) {
        if (!enabled) {
            Text(
                stringResource(R.string.timeline_audio_unknown_rate),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .pointerInput(param, enabled) {
                    detectTapGestures(
                        onDoubleTap = {
                            if (enabled) {
                                value = param.default
                                onCommit(param.default)
                            }
                        },
                    )
                },
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 24.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(paramLabel(param)), style = MaterialTheme.typography.labelLarge)
                Text(
                    AudioClipOptions.format(param, value),
                    style = MaterialTheme.typography.labelLarge.merge(Tnum),
                )
            }
            Slider(
                value = value,
                onValueChange = { value = param.snap(it) },
                valueRange = param.min..param.max,
                enabled = enabled,
                onValueChangeFinished = { onCommit(value) },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                stringResource(R.string.timeline_audio_param_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(16.dp))
    }
}

/** WP 4.6: the audio tracks a clip can move to (free over its span); a tap moves it. */
@Composable
internal fun AudioTrackPickSheet(
    targets: List<TimelineTrack>,
    label: (TimelineTrack) -> String,
    onPick: (TimelineTrack) -> Unit,
    onDismiss: () -> Unit,
) {
    RitimSheet(
        title = stringResource(R.string.timeline_audio_move_title),
        onDismiss = onDismiss,
        size = RitimSheetSize.Compact,
    ) {
        targets.forEach { t ->
            TextButton(
                onClick = { onPick(t) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .padding(horizontal = 8.dp),
            ) {
                Text(label(t), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

internal fun paramLabel(param: Param): Int = when (param) {
    Param.LEVEL -> R.string.timeline_audio_level
    Param.PAN -> R.string.timeline_audio_pan
    Param.FADE_IN -> R.string.timeline_audio_fade_in
    Param.FADE_OUT -> R.string.timeline_audio_fade_out
}
