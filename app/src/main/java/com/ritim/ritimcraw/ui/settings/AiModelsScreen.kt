package com.ritim.ritimcraw.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.ml.MlCatalogEntry
import com.ritim.ritimcraw.ml.MlModelCatalog
import com.ritim.ritimcraw.ml.MlModelController
import com.ritim.ritimcraw.ml.MlModelState
import com.ritim.ritimcraw.ui.components.ArrowBack
import com.ritim.ritimcraw.ui.components.Cpu
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.components.SettingRowNavigation
import com.ritim.ritimcraw.ui.components.SettingsGroup
import com.ritim.ritimcraw.ui.components.readableWidth
import com.ritim.ritimcraw.util.AppCacheCleaner

/**
 * Settings → AI models (WP 11.2): the embedded catalogue, one row per model
 * with its state and size. A row opens the model's sheet: version, license,
 * source, size, download progress, and Download / Cancel / Delete.
 */
@Composable
fun AiModelsScreen(controller: MlModelController, onBack: () -> Unit) {
    BackHandler { onBack() }
    val states by controller.states.collectAsState()
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { controller.refresh() }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .verticalScroll(rememberScrollState())
            .readableWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = ArrowBack,
                    contentDescription = stringResource(R.string.settings_back),
                    modifier = Modifier.size(24.dp),
                )
            }
            Text(
                text = stringResource(R.string.settings_ai_models),
                style = MaterialTheme.typography.headlineSmall,
            )
        }
        Text(
            text = stringResource(R.string.ai_models_intro),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        val entries = MlModelCatalog.entries
        SettingsGroup(Modifier.padding(top = 8.dp)) {
            entries.forEachIndexed { i, entry ->
                SettingRowNavigation(
                    icon = Cpu,
                    title = entry.name,
                    hint = aiModelRowHint(entry, states[entry.id] ?: MlModelState.Unknown),
                    onClick = { openId = entry.id },
                    index = i,
                    count = entries.size,
                )
            }
        }
        Spacer(Modifier.height(24.dp))
    }

    val open = openId?.let(MlModelCatalog::byId)
    if (open != null) {
        AiModelSheet(
            entry = open,
            state = states[open.id] ?: MlModelState.Unknown,
            controller = controller,
            onDismiss = { openId = null },
        )
    }
}

/** The row's one-line state + size. */
@Composable
private fun aiModelRowHint(entry: MlCatalogEntry, state: MlModelState): String = when (state) {
    is MlModelState.Installed ->
        stringResource(R.string.ai_models_installed, AppCacheCleaner.formatSize(state.model.sizeBytes))
    is MlModelState.Downloading -> stringResource(R.string.ai_models_downloading_short)
    MlModelState.Installing -> stringResource(R.string.ai_models_installing)
    is MlModelState.Failed -> stringResource(R.string.ai_models_failed_short)
    MlModelState.NotInstalled, MlModelState.Unknown -> downloadSizeText(entry)
}

@Composable
private fun downloadSizeText(entry: MlCatalogEntry): String =
    if (entry.published) {
        stringResource(R.string.ai_models_not_installed, AppCacheCleaner.formatSize(entry.packageSize))
    } else {
        stringResource(R.string.ai_models_not_published)
    }

@Composable
private fun AiModelSheet(
    entry: MlCatalogEntry,
    state: MlModelState,
    controller: MlModelController,
    onDismiss: () -> Unit,
) {
    RitimSheet(
        title = entry.name,
        onDismiss = onDismiss,
        footer = {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.updates_close)) }
            when (state) {
                is MlModelState.Installed -> OutlinedButton(onClick = { controller.delete(entry.id) }) {
                    Text(stringResource(R.string.ai_models_delete))
                }
                is MlModelState.Downloading -> OutlinedButton(onClick = { controller.cancel(entry.id) }) {
                    Text(stringResource(R.string.ai_models_cancel))
                }
                is MlModelState.Failed -> Button(onClick = { controller.download(entry.id) }) {
                    Text(stringResource(R.string.updates_retry))
                }
                MlModelState.NotInstalled -> Button(onClick = { controller.download(entry.id) }) {
                    Text(stringResource(R.string.ai_models_download))
                }
                MlModelState.Installing, MlModelState.Unknown -> Unit
            }
        },
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val installed = (state as? MlModelState.Installed)?.model?.manifest
            Text(
                text = stringResource(R.string.ai_models_version, installed?.version ?: entry.version),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.ai_models_license, installed?.license ?: entry.license),
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = stringResource(R.string.ai_models_source, installed?.sourceUrl ?: entry.sourceUrl),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = aiModelRowHint(entry, state),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            when (state) {
                is MlModelState.Downloading -> {
                    val total = entry.packageSize
                    Text(
                        text = stringResource(
                            R.string.updates_downloading,
                            AppCacheCleaner.formatSize(state.bytes),
                            AppCacheCleaner.formatSize(total),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (total > 0) {
                        LinearProgressIndicator(
                            progress = { (state.bytes.toFloat() / total).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
                MlModelState.Installing -> LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                is MlModelState.Failed -> Text(
                    text = stringResource(R.string.ai_models_failed, state.detail),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                else -> Unit
            }
            Text(
                text = stringResource(R.string.ai_models_verify_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}
