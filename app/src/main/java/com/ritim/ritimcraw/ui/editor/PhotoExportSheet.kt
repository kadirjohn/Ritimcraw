package com.ritim.ritimcraw.ui.editor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.export.HdrDelivery
import com.ritim.ritimcraw.export.PhotoExportFormat
import com.ritim.ritimcraw.export.PhotoExportModel
import com.ritim.ritimcraw.export.PhotoExportOption
import com.ritim.ritimcraw.export.PhotoExportRequest
import com.ritim.ritimcraw.export.PhotoExportUnavailable
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.theme.Tnum
import com.ritim.ritimcraw.util.Format
import kotlin.math.roundToInt

/**
 * The photo export sheet (feature-expansion WP 9.4), opened from the clip-info sheet's "Develop frame"
 * row over the transport's current frame. One format list ([PhotoExportModel.formats]: JPEG · Ultra HDR
 * JPEG · AVIF per the WP 9.3 trial · PNG · DNG · Stacked DNG) and the options of the picked format
 * ([PhotoExportModel.options]). Ultra HDR below Android 15 is listed disabled with its reason. Stacked DNG
 * hands over to the Clean frame sheet (its own frame count / ghost controls and progress).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PhotoExportSheet(
    frameIndex: Int,
    elapsedUs: Long,
    fps: Float,
    totalUs: Long,
    apiLevel: Int,
    onExport: (frameIndex: Int, request: PhotoExportRequest) -> Unit,
    onCleanFrame: (frameIndex: Int) -> Unit,
    onDismiss: () -> Unit,
) {
    // (WP 9.3) AVIF follows the AV1 trial (once per process, cached by build fingerprint, off the main
    // thread): listed "checking" while it runs, enabled after a pass, hidden when it fails.
    val context = androidx.compose.ui.platform.LocalContext.current
    val avif by androidx.compose.runtime.produceState<com.ritim.ritimcraw.export.AvifChoice>(
        com.ritim.ritimcraw.export.AvifRegistry.choice ?: com.ritim.ritimcraw.export.AvifChoice.Checking,
    ) {
        value = com.ritim.ritimcraw.export.AvifTrialRunner.ensure(context)
    }
    val entries = remember(apiLevel, avif) { PhotoExportModel.formats(apiLevel, avif) }
    var picked by rememberSaveable { mutableStateOf(PhotoExportFormat.JPEG) }
    val format = PhotoExportModel.resolve(picked, entries)
    var separate by rememberSaveable { mutableStateOf(false) }
    var hdr by rememberSaveable { mutableStateOf(HdrDelivery.HLG) }
    var quality by rememberSaveable { mutableFloatStateOf(PhotoExportModel.DEFAULT_QUALITY.toFloat()) }
    val options = PhotoExportModel.options(format)
    val mlModelId = rememberMlModelId()
    var mlOn by rememberSaveable { mutableStateOf(false) }
    var mlStrength by rememberSaveable { mutableFloatStateOf(com.ritim.ritimcraw.ml.MlDenoisePrefs.load(context).strength) }

    RitimSheet(
        title = stringResource(R.string.editor_frame_picker_title),
        onDismiss = onDismiss,
    ) { _ ->
        Column(Modifier.padding(horizontal = 16.dp)) {
            // The display number is 1-BASED; the job carries the 0-based index.
            Text(
                text = stringResource(
                    R.string.editor_frame_picker_frame,
                    frameIndex + 1,
                    Format.adaptiveTimecode(elapsedUs, Format.nominalFps(fps), Format.fieldsFor(totalUs)),
                ),
                style = MaterialTheme.typography.labelMedium.merge(Tnum),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.photo_export_format), style = MaterialTheme.typography.bodyMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (entry in entries) {
                    // WP 13.5: a disabled format chip says why (the note under the row).
                    val name = stringResource(formatLabel(entry.format))
                    val reason = if (entry.enabled) null else stringResource(unavailableReason(entry.unavailable))
                    val chipA11y = if (reason != null) stringResource(R.string.a11y_disabled_reason, name, reason) else name
                    FilterChip(
                        selected = format == entry.format,
                        enabled = entry.enabled,
                        onClick = { picked = entry.format },
                        label = { Text(name) },
                        modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = chipA11y },
                    )
                }
            }
            Text(
                stringResource(formatDetail(format)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            entries.filter { !it.enabled }.forEach { entry ->
                Text(
                    stringResource(
                        R.string.photo_export_unavailable,
                        stringResource(formatLabel(entry.format)),
                        stringResource(unavailableReason(entry.unavailable)),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            if (PhotoExportOption.GRADE_MODE in options) {
                Spacer(Modifier.height(12.dp))
                Text(stringResource(R.string.photo_export_develop), style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = !separate,
                        onClick = { separate = false },
                        label = { Text(stringResource(R.string.photo_export_grade_clip)) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    )
                    FilterChip(
                        selected = separate,
                        onClick = { separate = true },
                        label = { Text(stringResource(R.string.photo_export_grade_separate)) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    )
                }
                Text(
                    stringResource(
                        if (separate) R.string.editor_frame_picker_photo_separate_detail
                        else R.string.editor_frame_picker_photo_clip_detail,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (PhotoExportOption.HDR_TRANSFER in options) {
                Spacer(Modifier.height(12.dp))
                Text(stringResource(R.string.photo_export_hdr), style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((value, label) in listOf(
                        HdrDelivery.HLG to R.string.photo_export_hdr_hlg,
                        HdrDelivery.PQ to R.string.photo_export_hdr_pq,
                    )) {
                        FilterChip(
                            selected = hdr == value,
                            onClick = { hdr = value },
                            label = { Text(stringResource(label)) },
                            modifier = Modifier.heightIn(min = 48.dp),
                        )
                    }
                }
            }
            if (PhotoExportOption.QUALITY in options) {
                Spacer(Modifier.height(12.dp))
                val qualityLabel = stringResource(R.string.photo_export_quality, quality.roundToInt())
                Text(qualityLabel, style = MaterialTheme.typography.bodyMedium)
                // WP 13.5: the slider speaks the quality number (not a percent of its 50-100 track).
                val qualityName = stringResource(R.string.photo_export_quality_label)
                val qualityValue = quality.roundToInt().toString()
                Slider(
                    value = quality,
                    onValueChange = { quality = it },
                    valueRange = PhotoExportModel.MIN_QUALITY.toFloat()..PhotoExportModel.MAX_QUALITY.toFloat(),
                    modifier = Modifier.fillMaxWidth().semantics {
                        contentDescription = qualityName
                        stateDescription = qualityValue
                    },
                )
            }
            if (PhotoExportModel.mlDenoise(format)) {
                Spacer(Modifier.height(12.dp))
                MlDenoiseControls(
                    title = stringResource(R.string.ml_nr_title),
                    hint = stringResource(R.string.ml_nr_still_hint),
                    on = mlOn,
                    onOn = { mlOn = it },
                    strength = mlStrength,
                    onStrength = { mlStrength = it },
                    modelReady = mlModelId != null,
                )
            } else if (format == PhotoExportFormat.STACKED_DNG) {
                Text(
                    stringResource(R.string.ml_nr_stack_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = {
                    if (PhotoExportOption.STACK in options) {
                        onCleanFrame(frameIndex)
                    } else {
                        val ml = mlModelId?.takeIf { mlOn && PhotoExportModel.mlDenoise(format) }?.let { id ->
                            com.ritim.ritimcraw.ml.MlDenoisePrefs.save(
                                context, com.ritim.ritimcraw.ml.MlDenoisePrefs.load(context).copy(strength = mlStrength),
                            )
                            com.ritim.ritimcraw.ml.MlDenoiseSettings(mlStrength, id)
                        }
                        onExport(frameIndex, PhotoExportRequest(format, separate, hdr, quality.roundToInt(), ml))
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(
                    stringResource(
                        if (PhotoExportOption.STACK in options) R.string.photo_export_continue else R.string.photo_export_start,
                    ),
                )
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

private fun formatLabel(format: PhotoExportFormat): Int = when (format) {
    PhotoExportFormat.JPEG -> R.string.photo_export_jpeg
    PhotoExportFormat.ULTRA_HDR -> R.string.photo_export_ultra_hdr
    PhotoExportFormat.AVIF_HDR -> R.string.photo_export_avif
    PhotoExportFormat.PNG -> R.string.photo_export_png
    PhotoExportFormat.DNG -> R.string.photo_export_dng
    PhotoExportFormat.STACKED_DNG -> R.string.photo_export_stacked_dng
}

private fun formatDetail(format: PhotoExportFormat): Int = when (format) {
    PhotoExportFormat.JPEG -> R.string.photo_export_jpeg_detail
    PhotoExportFormat.ULTRA_HDR -> R.string.photo_export_ultra_hdr_detail
    PhotoExportFormat.AVIF_HDR -> R.string.photo_export_avif_detail
    PhotoExportFormat.PNG -> R.string.photo_export_png_detail
    PhotoExportFormat.DNG -> R.string.photo_export_dng_detail
    PhotoExportFormat.STACKED_DNG -> R.string.editor_frame_picker_stack_detail
}

private fun unavailableReason(reason: PhotoExportUnavailable?): Int = when (reason) {
    PhotoExportUnavailable.NEEDS_ANDROID_15, null -> R.string.photo_export_needs_android_15
    PhotoExportUnavailable.CHECKING -> R.string.photo_export_checking
}
