package com.ritim.ritimcraw.ui.timeline

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.timeline.TimelineOutput
import com.ritim.ritimcraw.ui.theme.Tnum
import com.ritim.ritimcraw.ui.timeline.TimelineSettingsModel.Change
import com.ritim.ritimcraw.ui.timeline.TimelineSettingsModel.Orientation
import kotlinx.coroutines.launch

/**
 * TL-P1: the timeline's project settings sheet — the EXPORT menu's design
 * language (ExportSettingsPanel): a bottom sheet that opens full height, a
 * list of 56dp setting rows (label left, current value right, thin chevron)
 * and, on a tap, a sub-page that slides in INSIDE the same sheet with the
 * choices as one-line option rows (the chosen one told by colour and a thin
 * check) under a back-arrow title. The row/page composables below mirror the
 * export panel's private ones (same metrics) because those are private to
 * ExportSettingsPanel, which this change does not touch.
 *
 * WHAT IS OFFERED = WHAT REACHES THE OUTPUT (see [TimelineSettingsModel]):
 * resolution, frame rate and orientation (the last one through the
 * dimensions). WHAT EACH CHOICE DOES is decided by the model; this file only
 * draws the options and reports a [Change]. The screen turns the change into
 * one history edit, so every choice is a single undo step.
 *
 * The sheet renders the CURRENT [output]: after a choice the screen's project
 * changes and the list shows the new value; there is no local copy to drift.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TimelineSettingsSheet(
    output: TimelineOutput,
    onChange: (Change) -> Unit,
    onDismiss: () -> Unit,
) {
    var page by remember { mutableStateOf<SettingsPage?>(null) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        // Back closes a sub-page first, and only from the list hides the sheet
        // (the export sheet's rule).
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = false),
    ) {
        BackHandler {
            if (page != null) {
                page = null
            } else {
                scope.launch { sheetState.hide() }.invokeOnCompletion { onDismiss() }
            }
        }
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
        ) {
            AnimatedContent(
                targetState = page,
                transitionSpec = {
                    if (targetState != null) {
                        (slideInHorizontally(tween(220)) { it / 3 } + fadeIn(tween(220))) togetherWith
                            (slideOutHorizontally(tween(220)) { -it / 3 } + fadeOut(tween(220)))
                    } else {
                        (slideInHorizontally(tween(220)) { -it / 3 } + fadeIn(tween(220))) togetherWith
                            (slideOutHorizontally(tween(220)) { it / 3 } + fadeOut(tween(220)))
                    }
                },
                label = "timeline-settings-page",
            ) { p ->
                if (p == null) {
                    SettingsList(output = output, onOpen = { page = it })
                } else {
                    SettingsPageBody(
                        page = p,
                        output = output,
                        onBack = { page = null },
                        onChange = { change ->
                            onChange(change)
                            page = null
                        },
                    )
                }
            }
        }
    }
}

private enum class SettingsPage { RESOLUTION, FRAME_RATE, ORIENTATION }

@Composable
private fun SettingsList(output: TimelineOutput, onOpen: (SettingsPage) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            stringResource(R.string.timeline_settings_title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        HorizontalDivider(Modifier.padding(top = 4.dp))
        SettingRow(
            label = stringResource(R.string.export_resolution_field),
            value = resolutionValue(output),
            onClick = { onOpen(SettingsPage.RESOLUTION) },
        )
        SettingRow(
            label = stringResource(R.string.export_frame_rate),
            value = stringResource(R.string.timeline_settings_fps_value, output.fps),
            onClick = { onOpen(SettingsPage.FRAME_RATE) },
        )
        SettingRow(
            label = stringResource(R.string.timeline_settings_orientation),
            value = orientationName(TimelineSettingsModel.orientationOf(output)),
            onClick = { onOpen(SettingsPage.ORIENTATION) },
        )
    }
}

/** "1080p · 1920×1080" for a preset, the bare size for a custom project. */
@Composable
private fun resolutionValue(output: TimelineOutput): String {
    val size = TimelineSettingsModel.sizeText(output.width, output.height)
    val preset = TimelineSettingsModel.resolutionOptions(output).firstOrNull { it.selected }?.preset
    return if (preset != null) "${preset.shortName} · $size" else size
}

@Composable
private fun orientationName(o: Orientation): String = stringResource(
    if (o == Orientation.PORTRAIT) R.string.timeline_settings_portrait else R.string.timeline_settings_landscape,
)

@Composable
private fun SettingsPageBody(
    page: SettingsPage,
    output: TimelineOutput,
    onBack: () -> Unit,
    onChange: (Change) -> Unit,
) {
    when (page) {
        SettingsPage.RESOLUTION -> PageFrame(
            title = stringResource(R.string.export_resolution_field),
            help = stringResource(R.string.timeline_settings_help_resolution),
            onBack = onBack,
        ) {
            for (opt in TimelineSettingsModel.resolutionOptions(output)) {
                val preset = opt.preset
                OptionRow(
                    title = preset?.shortName ?: stringResource(R.string.timeline_settings_custom_size),
                    hint = TimelineSettingsModel.sizeText(opt.width, opt.height) +
                        (if (preset == null) " · " + stringResource(R.string.timeline_settings_custom_hint) else ""),
                    selected = opt.selected,
                    // The project's own custom size is shown, never offered.
                    enabled = preset != null,
                ) { if (preset != null) onChange(Change.Resolution(preset)) }
            }
        }
        SettingsPage.FRAME_RATE -> PageFrame(
            title = stringResource(R.string.export_frame_rate),
            help = stringResource(R.string.timeline_settings_help_fps),
            onBack = onBack,
        ) {
            for (opt in TimelineSettingsModel.fpsOptions(output)) {
                OptionRow(
                    title = stringResource(R.string.timeline_settings_fps_value, opt.fps),
                    hint = stringResource(R.string.timeline_settings_fps_hint),
                    selected = opt.selected,
                    enabled = true,
                ) { onChange(Change.Fps(opt.fps)) }
            }
        }
        SettingsPage.ORIENTATION -> PageFrame(
            title = stringResource(R.string.timeline_settings_orientation),
            help = stringResource(R.string.timeline_settings_help_orientation),
            onBack = onBack,
        ) {
            val current = TimelineSettingsModel.orientationOf(output)
            OptionRow(
                title = orientationName(Orientation.LANDSCAPE),
                hint = stringResource(R.string.timeline_settings_landscape_hint),
                selected = current == Orientation.LANDSCAPE,
                enabled = true,
            ) { onChange(Change.Orient(Orientation.LANDSCAPE)) }
            OptionRow(
                title = orientationName(Orientation.PORTRAIT),
                hint = stringResource(R.string.timeline_settings_portrait_hint),
                selected = current == Orientation.PORTRAIT,
                enabled = true,
            ) { onChange(Change.Orient(Orientation.PORTRAIT)) }
        }
    }
}

// ---- the export panel's row language (same metrics) ----

/** One 56dp setting line: label, current value, thin chevron. */
@Composable
private fun SettingRow(label: String, value: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium.merge(Tnum),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 200.dp).padding(start = 12.dp),
        )
        Icon(
            painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            modifier = Modifier.padding(start = 4.dp).size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** A sub-page: back arrow + title, a short help paragraph, then the options. */
@Composable
private fun PageFrame(title: String, help: String?, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(
                    painterResource(R.drawable.ic_arrow_back),
                    contentDescription = stringResource(R.string.export_back),
                    modifier = Modifier.size(20.dp),
                )
            }
            Text(title, style = MaterialTheme.typography.titleMedium)
        }
        if (help != null) {
            Text(
                help,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp),
            )
        }
        content()
        Spacer(Modifier.size(16.dp))
    }
}

/**
 * One choice: title + a one-line hint. The chosen one is told by colour and a
 * thin check, never by bold (the export panel's rule).
 */
@Composable
private fun OptionRow(title: String, hint: String?, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .alpha(if (enabled || selected) 1f else 0.5f)
            .semantics { this.selected = selected }
            .then(if (enabled) Modifier.clickable(role = Role.RadioButton, onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
            if (hint != null) {
                Text(
                    hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            if (selected) {
                Icon(
                    painterResource(R.drawable.ic_check),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}
