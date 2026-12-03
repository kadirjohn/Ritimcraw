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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.ui.components.AppSegmentedControl
import com.ritim.ritimcraw.ui.components.ArrowBack
import com.ritim.ritimcraw.ui.components.Download
import com.ritim.ritimcraw.ui.components.Info
import com.ritim.ritimcraw.ui.components.Report
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.components.SettingRowBase
import com.ritim.ritimcraw.ui.components.SettingsGroup
import com.ritim.ritimcraw.ui.components.SettingsGroupItem
import com.ritim.ritimcraw.ui.components.readableWidth
import com.ritim.ritimcraw.update.Channel
import com.ritim.ritimcraw.update.InstallEvent
import com.ritim.ritimcraw.update.UpdateController
import com.ritim.ritimcraw.update.UpdateFlow
import com.ritim.ritimcraw.update.releaseOrNull
import com.ritim.ritimcraw.util.AppCacheCleaner
import java.text.DateFormat
import java.util.Date

/** Epoch millis as the locale's medium date + short time; null for "never". */
internal fun formatUpdateTime(ms: Long): String? =
    if (ms <= 0L) null else DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(ms))

/**
 * Settings → Updates (WP 12.2): Check now, the last check time, the
 * channel, and the opt-in weekly launch check (default OFF, D14). The
 * found-update sheet is drawn once at the app level ([UpdateSheetHost]),
 * so this screen and the launch check share it. In the debug build the
 * whole page renders disabled with the reason on top.
 */
@Composable
fun UpdatesScreen(controller: UpdateController, onBack: () -> Unit) {
    BackHandler { onBack() }
    val enabled = controller.enabled
    val state by controller.state.collectAsState()
    val lastCheck by controller.lastCheckMs.collectAsState()
    val channel by controller.channel.collectAsState()
    val weekly by controller.weeklyCheck.collectAsState()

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
                text = stringResource(R.string.settings_updates),
                style = MaterialTheme.typography.headlineSmall,
            )
        }
        if (!enabled) {
            Text(
                text = stringResource(R.string.updates_disabled_reason),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        val rowsAlpha = if (enabled) 1f else 0.38f
        val statusText = updateStatusText(state)
        SettingsGroup(Modifier.alpha(rowsAlpha).padding(top = 8.dp)) {
            val count = if (statusText != null) 3 else 2
            SettingsGroupItem(
                index = 0,
                count = count,
                onClick = if (enabled && !state.busy) controller::checkNow else null,
            ) {
                SettingRowBase(
                    icon = Download,
                    title = if (state is UpdateFlow.Checking) {
                        stringResource(R.string.updates_checking)
                    } else {
                        stringResource(R.string.updates_check_now)
                    },
                    hint = null,
                    verticalPadding = 16.dp,
                )
            }
            SettingsGroupItem(index = 1, count = count) {
                SettingRowBase(
                    icon = Report,
                    title = stringResource(R.string.updates_last_check),
                    hint = formatUpdateTime(lastCheck) ?: stringResource(R.string.updates_never),
                )
            }
            if (statusText != null) {
                val found = state.releaseOrNull() != null
                SettingsGroupItem(
                    index = 2,
                    count = count,
                    onClick = if (enabled && found) controller::openSheet else null,
                ) {
                    SettingRowBase(
                        icon = Info,
                        title = statusText,
                        titleMaxLines = 3,
                        hint = if (found) stringResource(R.string.updates_show) else null,
                    )
                }
            }
        }
        SettingsGroup(Modifier.alpha(rowsAlpha).padding(top = 16.dp)) {
            SettingsGroupItem(index = 0, count = 2) {
                Column(Modifier.padding(bottom = 12.dp)) {
                    SettingRowBase(
                        icon = Download,
                        title = stringResource(R.string.updates_channel),
                        hint = when (channel) {
                            Channel.STABLE -> stringResource(R.string.updates_channel_hint_stable)
                            Channel.PRERELEASE -> stringResource(R.string.updates_channel_hint_prerelease)
                        },
                    )
                    AppSegmentedControl(
                        options = listOf(
                            stringResource(R.string.updates_channel_stable),
                            stringResource(R.string.updates_channel_prerelease),
                        ),
                        selectedIndex = channel.ordinal,
                        onSelect = { i -> if (enabled) controller.setChannel(Channel.entries[i]) },
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            }
            SettingsGroupItem(
                index = 1,
                count = 2,
                onClick = if (enabled) ({ controller.setWeeklyCheck(!weekly) }) else null,
            ) {
                SettingRowBase(
                    icon = Report,
                    title = stringResource(R.string.updates_weekly),
                    titleMaxLines = 2,
                    hint = if (weekly) {
                        stringResource(R.string.updates_weekly_hint_on)
                    } else {
                        stringResource(R.string.updates_weekly_hint_off)
                    },
                    trailing = {
                        Switch(
                            checked = weekly,
                            onCheckedChange = if (enabled) controller::setWeeklyCheck else null,
                            enabled = enabled,
                        )
                    },
                )
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

/** The screen's one-line result of the last check (null = nothing to say). */
@Composable
private fun updateStatusText(state: UpdateFlow): String? = when (state) {
    UpdateFlow.Idle, UpdateFlow.Checking -> null
    UpdateFlow.UpToDate -> stringResource(R.string.updates_status_up_to_date)
    is UpdateFlow.RateLimited -> stringResource(
        R.string.updates_status_rate_limited,
        formatUpdateTime(state.resetAtMs) ?: "",
    )
    is UpdateFlow.CheckFailed -> stringResource(R.string.updates_status_failed, state.detail)
    else -> state.releaseOrNull()?.let {
        stringResource(R.string.updates_status_available, it.manifest.versionName)
    }
}

/**
 * The found-update bottom sheet (WP 12.2), drawn once by AppNav: version +
 * release notes → Download and install (progress) → verify → the system
 * installer prompt; install events and errors show in place. Closing the
 * sheet cancels a running download.
 */
@Composable
fun UpdateSheetHost(controller: UpdateController) {
    val open by controller.sheetOpen.collectAsState()
    val state by controller.state.collectAsState()
    val installEvent by controller.installEvents.collectAsState()
    val release = state.releaseOrNull()
    if (!open || release == null) return
    val context = LocalContext.current
    val m = release.manifest

    RitimSheet(
        title = stringResource(R.string.updates_sheet_title),
        onDismiss = controller::dismissSheet,
        footer = {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = controller::dismissSheet) {
                Text(stringResource(R.string.updates_close))
            }
            when (state) {
                is UpdateFlow.Available -> Button(onClick = controller::download) {
                    Text(stringResource(R.string.updates_download))
                }
                is UpdateFlow.NeedsPermission -> {
                    OutlinedButton(
                        onClick = {
                            runCatching { context.startActivity(controller.installPermissionIntent()) }
                        },
                    ) { Text(stringResource(R.string.updates_permission_open)) }
                    Button(onClick = controller::retryInstall) {
                        Text(stringResource(R.string.updates_install))
                    }
                }
                is UpdateFlow.DownloadFailed, is UpdateFlow.VerifyFailed, is UpdateFlow.InstallFailed ->
                    Button(onClick = controller::download) { Text(stringResource(R.string.updates_retry)) }
                is UpdateFlow.Installing -> {
                    val failed = (installEvent as? InstallEvent.Failed)?.sessionId ==
                        (state as UpdateFlow.Installing).sessionId
                    if (failed) {
                        Button(onClick = controller::download) { Text(stringResource(R.string.updates_retry)) }
                    }
                }
                else -> Unit
            }
        },
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.updates_sheet_version, m.versionName, m.versionCode),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.updates_sheet_size, AppCacheCleaner.formatSize(m.apkSize)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            UpdateProgress(state, installEvent, m.apkSize)
            Text(
                text = stringResource(R.string.updates_sheet_notes),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(top = 8.dp),
            )
            Text(
                text = m.notes.ifBlank { stringResource(R.string.updates_sheet_notes_empty) },
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = stringResource(R.string.updates_sheet_confirm_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}

/** The sheet's live line: progress, verify, permission, install events, errors. */
@Composable
private fun UpdateProgress(state: UpdateFlow, event: InstallEvent, size: Long) {
    val error = MaterialTheme.colorScheme.error
    when (state) {
        is UpdateFlow.Downloading -> {
            Text(
                stringResource(
                    R.string.updates_downloading,
                    AppCacheCleaner.formatSize(state.bytes),
                    AppCacheCleaner.formatSize(size),
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
            LinearProgressIndicator(
                progress = { if (size > 0) (state.bytes.toFloat() / size).coerceIn(0f, 1f) else 0f },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        is UpdateFlow.Verifying -> {
            Text(stringResource(R.string.updates_verifying), style = MaterialTheme.typography.bodyMedium)
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        is UpdateFlow.NeedsPermission ->
            Text(stringResource(R.string.updates_permission_body), style = MaterialTheme.typography.bodyMedium)
        is UpdateFlow.Installing -> {
            val mine = when (event) {
                is InstallEvent.Committed -> event.sessionId
                is InstallEvent.AwaitingUser -> event.sessionId
                is InstallEvent.Success -> event.sessionId
                is InstallEvent.Failed -> event.sessionId
                InstallEvent.Idle -> -1
            } == state.sessionId
            when {
                !mine || event is InstallEvent.Committed ->
                    Text(stringResource(R.string.updates_install_waiting), style = MaterialTheme.typography.bodyMedium)
                event is InstallEvent.AwaitingUser ->
                    Text(stringResource(R.string.updates_install_awaiting), style = MaterialTheme.typography.bodyMedium)
                event is InstallEvent.Success ->
                    Text(stringResource(R.string.updates_install_success), style = MaterialTheme.typography.bodyMedium)
                event is InstallEvent.Failed -> Text(
                    stringResource(R.string.updates_install_failed, event.message ?: "status ${event.status}"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = error,
                )
            }
        }
        is UpdateFlow.DownloadFailed -> Text(
            stringResource(R.string.updates_download_failed, state.detail),
            style = MaterialTheme.typography.bodyMedium,
            color = error,
        )
        is UpdateFlow.VerifyFailed -> Text(
            stringResource(R.string.updates_verify_failed, state.reason.name),
            style = MaterialTheme.typography.bodyMedium,
            color = error,
        )
        is UpdateFlow.InstallFailed -> Text(
            stringResource(R.string.updates_install_failed, state.detail),
            style = MaterialTheme.typography.bodyMedium,
            color = error,
        )
        else -> Unit
    }
}
