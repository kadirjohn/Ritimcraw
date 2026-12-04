package com.ritim.ritimcraw.ui.editor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import kotlin.math.roundToInt
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.export.ExportJob
import com.ritim.ritimcraw.export.StackDngSettings
import com.ritim.ritimcraw.export.State
import kotlin.math.pow

/**
 * "Clean frame (stack)" sheet (feature-expansion WP 10.3), opened from the
 * Develop-frame (frame tools) sheet. Two phases:
 *  - SETUP: frame count 4/8/16, ghost-protection slider, the output
 *    (DNG only — the optional Ultra HDR JPEG belongs to F9), Merge.
 *  - JOB: [job] is the queued export row (the export queue runs it on the
 *    background engine thread and publishes it to Exports); the sheet
 *    shows queued/progress with Cancel, then the report (used/rejected
 *    frames) or the failure.
 *
 * Ghost protection p in [0, 1] maps to stackCfa robustness
 * 4^(1 - 2p): p = 0.5 is the core default 1.0, full protection 0.25,
 * none 4.0 ([robustnessFor]).
 */
@Composable
internal fun CleanFrameSheet(
    frameIndex: Int,
    job: ExportJob?,
    onStart: (frameCount: Int, robustness: Float) -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    var frameCount by rememberSaveable { mutableIntStateOf(8) }
    var protection by rememberSaveable { mutableFloatStateOf(0.5f) }
    RitimSheet(
        title = stringResource(R.string.stack_sheet_title),
        onDismiss = onDismiss,
    ) { _ ->
        Column(Modifier.padding(horizontal = 16.dp)) {
            Text(
                stringResource(R.string.stack_sheet_reference, frameIndex + 1),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            if (job == null) {
                Text(stringResource(R.string.stack_sheet_frames), style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (n in StackDngSettings.FRAME_COUNTS) {
                        val framesA11y = stringResource(R.string.stack_sheet_frames_a11y, n)
                        FilterChip(
                            selected = frameCount == n,
                            onClick = { frameCount = n },
                            label = { Text(n.toString()) },
                            // WP 13.5: "8 frames", not a bare "8".
                            modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = framesA11y },
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text(stringResource(R.string.stack_sheet_ghost), style = MaterialTheme.typography.bodyMedium)
                val ghostLabel = stringResource(R.string.stack_sheet_ghost)
                val ghostValue = stringResource(R.string.a11y_value_percent, (protection * 100f).roundToInt())
                Slider(
                    value = protection,
                    onValueChange = { protection = it },
                    valueRange = 0f..1f,
                    modifier = Modifier.fillMaxWidth().semantics {
                        contentDescription = ghostLabel
                        stateDescription = ghostValue
                    },
                )
                Text(
                    stringResource(R.string.stack_sheet_ghost_detail),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Text(stringResource(R.string.stack_sheet_output), style = MaterialTheme.typography.bodyMedium)
                // WP 11.3: no ML control here on purpose — the stacked DNG is CFA RAW (no developed pixels to
                // denoise, and the merge is the noise reduction); the note says where ML NR applies.
                Text(
                    stringResource(R.string.ml_nr_stack_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = { onStart(frameCount, robustnessFor(protection)) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.stack_sheet_start))
                }
            } else {
                JobStatus(job, onCancel, onDismiss)
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun JobStatus(job: ExportJob, onCancel: () -> Unit, onDismiss: () -> Unit) {
    when (job.state) {
        State.QUEUED, State.RUNNING -> {
            val total = job.framesTotal ?: job.stack?.frameCount ?: 1
            val done = job.framesDone ?: 0
            if (job.state == State.QUEUED) {
                Text(stringResource(R.string.stack_sheet_queued), style = MaterialTheme.typography.bodyMedium)
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
            } else {
                Text(
                    stringResource(R.string.stack_sheet_progress, done, total),
                    style = MaterialTheme.typography.bodyMedium,
                )
                LinearProgressIndicator(
                    progress = { if (total > 0) done.toFloat() / total else 0f },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                )
            }
            OutlinedButton(
                onClick = onCancel,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.stack_sheet_cancel))
            }
        }
        State.DONE -> {
            val s = job.stack
            Text(stringResource(R.string.stack_sheet_done), style = MaterialTheme.typography.bodyMedium)
            if (s?.used != null && s.rejected != null) {
                Text(
                    stringResource(R.string.stack_sheet_report, s.used, s.used + s.rejected),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 4.dp),
                )
                if (s.rejectedFrames.isNotEmpty()) {
                    Text(
                        stringResource(
                            R.string.stack_sheet_rejected,
                            s.rejectedFrames.joinToString(", ") { (it + 1).toString() },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
            CloseButton(onDismiss)
        }
        State.FAILED -> {
            Text(
                stringResource(R.string.stack_sheet_failed, job.detail ?: ""),
                style = MaterialTheme.typography.bodyMedium,
            )
            CloseButton(onDismiss)
        }
        State.CANCELLED -> {
            Text(stringResource(R.string.stack_sheet_cancelled), style = MaterialTheme.typography.bodyMedium)
            CloseButton(onDismiss)
        }
    }
}

@Composable
private fun CloseButton(onDismiss: () -> Unit) {
    Button(
        onClick = onDismiss,
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp).heightIn(min = 48.dp),
    ) {
        Text(stringResource(R.string.stack_sheet_close))
    }
}

/** Ghost protection [0, 1] -> stackCfa robustness (0.5 -> 1.0). */
internal fun robustnessFor(protection: Float): Float =
    StackDngSettings.ROBUSTNESS_MAX.pow(1f - 2f * protection.coerceIn(0f, 1f))
