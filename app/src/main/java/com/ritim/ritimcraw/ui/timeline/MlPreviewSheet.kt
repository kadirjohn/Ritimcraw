package com.ritim.ritimcraw.ui.timeline

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.export.PhotoPixels
import com.ritim.ritimcraw.ml.MlDenoisePrefs
import com.ritim.ritimcraw.ml.MlPreviewResult
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.editor.MlDenoiseControls
import com.ritim.ritimcraw.ui.editor.rememberMlModelId
import kotlinx.coroutines.launch

/** Runs one ML preview: (strength, modelId) -> the before/after crops. */
internal typealias MlPreviewRun = suspend (strength: Float, modelId: String) -> Result<MlPreviewResult>

/**
 * WP 11.3 (c): Light mode's "ML preview" sheet — the centred 512×512 area of the playhead frame at full
 * resolution, processed ONCE and shown side by side (before | after). Not live: Run again after a change.
 * Görsel doğrulanmadı.
 */
@Composable
internal fun MlPreviewSheet(run: MlPreviewRun, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val modelId = rememberMlModelId()
    val scope = rememberCoroutineScope()
    var strength by remember { mutableFloatStateOf(MlDenoisePrefs.load(context).strength) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Pair<Bitmap, Bitmap>?>(null) }
    var backend by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    RitimSheet(title = stringResource(R.string.ml_preview_title), onDismiss = onDismiss) { _ ->
        Column(Modifier.padding(horizontal = 16.dp)) {
            Text(
                stringResource(R.string.ml_preview_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            MlDenoiseControls(
                title = stringResource(R.string.ml_nr_title),
                hint = null,
                on = true,
                onOn = {},
                strength = strength,
                onStrength = { strength = it },
                modelReady = modelId != null,
            )
            Spacer(Modifier.height(8.dp))
            Button(
                enabled = modelId != null && !busy,
                onClick = {
                    val id = modelId ?: return@Button
                    busy = true
                    error = null
                    MlDenoisePrefs.save(context, MlDenoisePrefs.load(context).copy(strength = strength))
                    scope.launch {
                        run(strength, id).fold(
                            onSuccess = { r ->
                                result = bitmap(r.before, r.width, r.height) to bitmap(r.after, r.width, r.height)
                                backend = r.backend.uppercase()
                            },
                            onFailure = { e -> error = e.message ?: e.javaClass.simpleName },
                        )
                        busy = false
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(stringResource(if (busy) R.string.ml_preview_running else R.string.ml_preview_run))
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
            error?.let {
                Text(
                    stringResource(R.string.ml_preview_failed, it),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            result?.let { (before, after) ->
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((bmp, label) in listOf(before to R.string.ml_preview_before, after to R.string.ml_preview_after)) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(label), style = MaterialTheme.typography.labelMedium)
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = stringResource(label),
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxWidth().aspectRatio(bmp.width.toFloat() / bmp.height),
                            )
                        }
                    }
                }
                backend?.let {
                    Text(
                        stringResource(R.string.ml_preview_backend, it),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

private fun bitmap(rgb: ByteArray, w: Int, h: Int): Bitmap =
    Bitmap.createBitmap(PhotoPixels.toArgbInts(rgb, w, h), w, h, Bitmap.Config.ARGB_8888)
