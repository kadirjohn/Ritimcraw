package com.ritim.ritimcraw.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.DngSequenceIndex
import com.ritim.ritimcraw.data.DngSequenceMeta
import com.ritim.ritimcraw.engine.CinemaDngTimecode
import com.ritim.ritimcraw.ui.components.AppSegmentedControl

/**
 * WP 7.6 · a DNG sequence's source settings, shown in the editor's clip info
 * sheet: frames + missing frames, frame rate, compression, start timecode and
 * reel (WP 7.5), the paired WAV's sync, the frame check's result, and the
 * missing-frame policy (Hold / Black / Skip). A policy change rewrites the
 * index (the source id stays: the identity ignores the policy) and reports
 * the new timeline length through [onStats]; it applies the next time the
 * clip opens.
 */
@Composable
fun DngSequenceSettingsSection(sourceId: String, onStats: (frames: Int, durationUs: Long) -> Unit) {
    val filesDir = LocalContext.current.filesDir
    val indexFile = remember(sourceId) { DngSequenceIndex.fileFor(filesDir, sourceId) }
    var index by remember(sourceId) { mutableStateOf(DngSequenceIndex.read(indexFile)) }
    val meta = remember(sourceId) { DngSequenceMeta.read(DngSequenceMeta.fileFor(filesDir, sourceId)) }
    var changed by remember(sourceId) { mutableStateOf(false) }
    val idx = index ?: run {
        Text(
            stringResource(R.string.dng_settings_index_missing),
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        return
    }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(R.string.library_row_kind_dng_sequence), style = MaterialTheme.typography.titleSmall)
        val missing = (idx.entries.lastOrNull()?.frameNumber ?: 0L) - (idx.entries.firstOrNull()?.frameNumber ?: 0L) + 1 -
            idx.entries.size
        SettingRow(
            stringResource(R.string.editor_clip_info_frames),
            if (missing > 0) {
                stringResource(R.string.dng_settings_frames_missing, idx.frameCount, missing)
            } else {
                idx.frameCount.toString()
            },
        )
        SettingRow(
            stringResource(R.string.editor_clip_info_fps),
            com.ritim.ritimcraw.data.DngFps(idx.fpsNum, idx.fpsDen, false).label,
        )
        SettingRow(
            stringResource(R.string.dng_settings_compression),
            stringResource(compressionRes(idx.compression)) + " · ${idx.bitsPerSample} bit",
        )
        CinemaDngTimecode.decode(idx.timecode, meta.reelName)?.let { tc ->
            SettingRow(stringResource(R.string.dng_settings_timecode), tc.text)
        }
        if (meta.reelName.isNotBlank()) SettingRow(stringResource(R.string.dng_settings_reel), meta.reelName)
        if (meta.hasWav) {
            Text(
                stringResource(
                    if (meta.wavFromBwf) R.string.dng_settings_wav_synced else R.string.dng_settings_wav_verify,
                    String.format(java.util.Locale.US, "%+.3f", meta.wavOffsetSeconds),
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (meta.badFrames > 0) {
            Text(
                stringResource(R.string.dng_import_bad_frames, meta.badFrames),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        Text(stringResource(R.string.dng_gap_policy_title), style = MaterialTheme.typography.titleSmall)
        AppSegmentedControl(
            options = GAP_CHOICES.map { stringResource(gapLabelRes(it)) },
            selectedIndex = GAP_CHOICES.indexOf(idx.gapPolicy).coerceAtLeast(0),
            onSelect = { i ->
                val policy = GAP_CHOICES[i]
                if (policy != idx.gapPolicy) {
                    val next = idx.copy(gapPolicy = policy)
                    runCatching { DngSequenceIndex.write(indexFile, next) }.onSuccess {
                        index = next
                        changed = true
                        val frames = next.timelineFrames
                        onStats(frames, (frames * 1_000_000.0 * next.fpsDen / next.fpsNum).toLong())
                    }
                }
            },
            minHeight = 48.dp,
        )
        Text(
            stringResource(if (changed) R.string.dng_settings_reopen else R.string.dng_gap_policy_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SettingRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.4f),
        )
        Text(value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(0.6f))
    }
}
