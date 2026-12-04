package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.ui.components.RitimSheetTrigger
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.project2.AspectChoice
import com.ritim.ritimcraw.data.project2.AspectShape
import com.ritim.ritimcraw.data.project2.DeliveryProfile
import com.ritim.ritimcraw.data.project2.FrameOrientation
import com.ritim.ritimcraw.data.project2.ProjectFormats
import com.ritim.ritimcraw.data.timeline.TimelineOutput
import com.ritim.ritimcraw.data.timeline.TimelineOutputFields
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.projects.AspectPicker
import com.ritim.ritimcraw.ui.projects.BackgroundPicker
import com.ritim.ritimcraw.ui.projects.CreateProjectRules
import com.ritim.ritimcraw.ui.projects.DeliveryPicker
import com.ritim.ritimcraw.ui.projects.FormNote
import com.ritim.ritimcraw.ui.projects.FrameRatePicker
import com.ritim.ritimcraw.ui.projects.OrientationPicker
import com.ritim.ritimcraw.ui.projects.ResolutionPicker
import com.ritim.ritimcraw.ui.projects.StillDurationPicker
import com.ritim.ritimcraw.ui.projects.backgroundNameRes
import com.ritim.ritimcraw.ui.projects.deliveryLabelRes
import com.ritim.ritimcraw.ui.components.RitimSheetSize
import com.ritim.ritimcraw.ui.components.rememberRitimSheetNav
import com.ritim.ritimcraw.ui.theme.Tnum
import com.ritim.ritimcraw.ui.timeline.TimelineSettingsModel.Change
import com.ritim.ritimcraw.ui.timeline.TimelineSettingsModel.Orientation

/**
 * TL-P1: the timeline's project settings sheet — the EXPORT menu's design
 * language (ExportSettingsPanel): a bottom sheet (no half-way stop), a
 * list of 56dp setting rows (label left, current value right, thin chevron)
 * and, on a tap, a sub-page that slides in INSIDE the same sheet with the
 * choices as one-line option rows (the chosen one told by colour and a thin
 * check) under a back-arrow title. WP 2.1: the sheet frame (title row, close
 * and back buttons, page stack, system back, insets) is the shared
 * [RitimSheet] shell; this file keeps only the rows/pages, whose composables
 * mirror the export panel's private ones (same metrics) because those are
 * private to ExportSettingsPanel.
 *
 * WHAT IS OFFERED = WHAT REACHES THE OUTPUT (see [TimelineSettingsModel]):
 * aspect, resolution, orientation (through the dimensions), the exact frame
 * rate, delivery (saved; HLG/PQ reach the colour stage in WP 5.3 — the sheet
 * says so), background (the empty canvas, preview + export) and image
 * duration (WP 2.5, drawn with the WP 2.4 pickers). WHAT EACH CHOICE DOES is decided by the model; this file only
 * draws the options and reports a [Change]. The screen turns the change into
 * one history edit, so every choice is a single undo step.
 *
 * The sheet renders the CURRENT [output]: after a choice the screen's project
 * changes and the list shows the new value; there is no local copy to drift.
 */
@Composable
internal fun TimelineSettingsSheet(
    output: TimelineOutput,
    onChange: (Change) -> Unit,
    onDismiss: () -> Unit,
    trigger: RitimSheetTrigger? = null,
) {
    // The sub-page lives in the shell's saved page stack (the shared
    // RitimSheet owns back handling, the header and the slide).
    val nav = rememberRitimSheetNav()
    RitimSheet(
        title = stringResource(R.string.timeline_settings_title),
        onDismiss = onDismiss,
        size = RitimSheetSize.Tall,
        nav = nav,
        trigger = trigger,
        pageTitle = { key ->
            when (SettingsPage.fromKey(key)) {
                SettingsPage.ASPECT -> stringResource(R.string.create_project_aspect)
                SettingsPage.RESOLUTION -> stringResource(R.string.export_resolution_field)
                SettingsPage.FRAME_RATE -> stringResource(R.string.export_frame_rate)
                SettingsPage.ORIENTATION -> stringResource(R.string.timeline_settings_orientation)
                SettingsPage.DELIVERY -> stringResource(R.string.create_project_delivery)
                SettingsPage.BACKGROUND -> stringResource(R.string.create_project_background)
                SettingsPage.STILL -> stringResource(R.string.create_project_still)
                null -> stringResource(R.string.timeline_settings_title)
            }
        },
    ) { key ->
        val page = key?.let(SettingsPage::fromKey)
        if (page == null) {
            SettingsList(output = output, onOpen = { nav.push(it.key) })
        } else {
            // WP 2.5: the chips stay on their page (the new choice shows
            // selected); the header's back arrow returns to the list.
            SettingsPageBody(page = page, output = output, onChange = onChange)
        }
    }
}

/** The sub-pages of the settings sheet; [key] is the id the shell's page stack stores. */
internal enum class SettingsPage(val key: String) {
    ASPECT("aspect"),
    RESOLUTION("resolution"),
    FRAME_RATE("frame_rate"),
    ORIENTATION("orientation"),
    DELIVERY("delivery"),
    BACKGROUND("background"),
    STILL("still");

    companion object {
        /** The page for a stored [key], or null for the root page / an unknown (stale) key. */
        fun fromKey(key: String?): SettingsPage? = values().firstOrNull { it.key == key }
    }
}

@Composable
private fun SettingsList(output: TimelineOutput, onOpen: (SettingsPage) -> Unit) {
    val format = TimelineSettingsModel.formatOf(output)
    val bg = TimelineOutputFields.backgroundRgb(output)
    Column(Modifier.fillMaxWidth()) {
        SettingRow(
            label = stringResource(R.string.create_project_aspect),
            value = format.shape?.label(format.orientation) ?: stringResource(R.string.create_project_custom),
            onClick = { onOpen(SettingsPage.ASPECT) },
        )
        SettingRow(
            label = stringResource(R.string.export_resolution_field),
            value = resolutionValue(output),
            onClick = { onOpen(SettingsPage.RESOLUTION) },
        )
        SettingRow(
            label = stringResource(R.string.timeline_settings_orientation),
            value = orientationName(TimelineSettingsModel.orientationOf(output)),
            onClick = { onOpen(SettingsPage.ORIENTATION) },
        )
        SettingRow(
            label = stringResource(R.string.export_frame_rate),
            value = stringResource(R.string.create_project_fps_value, ProjectFormats.rateLabel(output.rate)),
            onClick = { onOpen(SettingsPage.FRAME_RATE) },
        )
        SettingRow(
            label = stringResource(R.string.create_project_delivery),
            value = stringResource(deliveryLabelRes(format.delivery)),
            onClick = { onOpen(SettingsPage.DELIVERY) },
        )
        SettingRow(
            label = stringResource(R.string.create_project_background),
            value = if (bg in CreateProjectRules.BACKGROUND_PRESETS) stringResource(backgroundNameRes(bg)) else TimelineOutputFields.hex(bg),
            onClick = { onOpen(SettingsPage.BACKGROUND) },
        )
        SettingRow(
            label = stringResource(R.string.create_project_still),
            value = stringResource(R.string.create_project_still_value, stillSeconds(output)),
            onClick = { onOpen(SettingsPage.STILL) },
        )
    }
}

/** The image duration in whole seconds (rounded; the chips are whole seconds). */
private fun stillSeconds(output: TimelineOutput): Int =
    ((TimelineOutputFields.stillDurationUs(output) + 500_000L) / 1_000_000L).toInt()

/** "1080p · 1920×1080" for a preset, the bare size for a custom project. */
@Composable
private fun resolutionValue(output: TimelineOutput): String {
    val size = TimelineSettingsModel.sizeText(output.width, output.height)
    val format = TimelineSettingsModel.formatOf(output)
    return if (!format.isCustom) "${format.tier.label} · $size" else size
}

@Composable
private fun orientationName(o: Orientation): String = stringResource(
    if (o == Orientation.PORTRAIT) R.string.timeline_settings_portrait else R.string.timeline_settings_landscape,
)

/**
 * The sub-pages draw the WP 2.4 pickers (ProjectFormatPickers.kt) as they
 * are — no copies; this file only maps a pick to a [Change].
 */
@Composable
private fun SettingsPageBody(
    page: SettingsPage,
    output: TimelineOutput,
    onChange: (Change) -> Unit,
) {
    val format = TimelineSettingsModel.formatOf(output)
    when (page) {
        SettingsPage.ASPECT -> PageFrame(help = stringResource(R.string.timeline_settings_help_resolution)) {
            val selected = format.shape?.let {
                AspectChoice(it, if (it == AspectShape.SQUARE_1_1) FrameOrientation.LANDSCAPE else format.orientation)
            }
            val choices = if (selected == null || selected in ProjectFormats.ASPECT_CHOICES) {
                ProjectFormats.ASPECT_CHOICES
            } else {
                ProjectFormats.ASPECT_CHOICES + selected
            }
            AspectPicker(choices = choices, selected = selected, onPick = { onChange(Change.Aspect(it)) })
        }
        SettingsPage.RESOLUTION -> PageFrame(help = stringResource(R.string.timeline_settings_help_resolution)) {
            if (format.isCustom) {
                FormNote(stringResource(R.string.create_project_output_size, format.width, format.height))
                FormNote(stringResource(R.string.timeline_settings_custom_hint))
            } else {
                ResolutionPicker(
                    format = format,
                    customWidthText = format.width.toString(),
                    customHeightText = format.height.toString(),
                    widthError = false,
                    heightError = false,
                    onTier = { onChange(Change.Tier(it)) },
                    onWidth = {},
                    onHeight = {},
                )
            }
        }
        SettingsPage.FRAME_RATE -> PageFrame(help = stringResource(R.string.timeline_settings_help_fps)) {
            val r = output.rate
            val choices = if (r in ProjectFormats.FPS_PRESETS) {
                ProjectFormats.FPS_PRESETS
            } else {
                (ProjectFormats.FPS_PRESETS + r).sortedBy { it.value }
            }
            FrameRatePicker(choices = choices, selected = r, onPick = { onChange(Change.Rate(it)) })
        }
        SettingsPage.ORIENTATION -> PageFrame(help = stringResource(R.string.timeline_settings_help_orientation)) {
            val current = TimelineSettingsModel.orientationOf(output)
            OrientationPicker(
                orientation = if (current == Orientation.PORTRAIT) FrameOrientation.PORTRAIT else FrameOrientation.LANDSCAPE,
                enabled = output.width != output.height,
                onPick = {
                    onChange(Change.Orient(if (it == FrameOrientation.PORTRAIT) Orientation.PORTRAIT else Orientation.LANDSCAPE))
                },
            )
        }
        SettingsPage.DELIVERY -> PageFrame(help = null) {
            DeliveryPicker(selected = format.delivery, onPick = { onChange(Change.Delivery(it)) })
            // HLG/PQ reach the colour stage in WP 5.3: the honest note stays.
            if (format.delivery != DeliveryProfile.SDR_709) FormNote(stringResource(R.string.create_project_delivery_hdr_note))
        }
        SettingsPage.BACKGROUND -> PageFrame(help = stringResource(R.string.timeline_settings_help_background)) {
            val rgb = TimelineOutputFields.backgroundRgb(output)
            var custom by rememberSaveable { mutableStateOf(rgb !in CreateProjectRules.BACKGROUND_PRESETS) }
            var text by rememberSaveable { mutableStateOf(TimelineOutputFields.hex(rgb)) }
            BackgroundPicker(
                presets = CreateProjectRules.BACKGROUND_PRESETS,
                rgb = rgb,
                custom = custom,
                text = text,
                error = custom && TimelineOutputFields.parseHex(text) == null,
                onPreset = {
                    custom = false
                    text = TimelineOutputFields.hex(it)
                    onChange(Change.Background(it))
                },
                onCustom = { custom = true },
                onText = { v ->
                    text = v
                    // One history step per COMPLETE colour, never per keystroke.
                    TimelineOutputFields.parseHex(v)?.let { onChange(Change.Background(it)) }
                },
            )
        }
        SettingsPage.STILL -> PageFrame(help = stringResource(R.string.create_project_still_body)) {
            StillDurationPicker(
                seconds = CreateProjectRules.STILL_SECONDS,
                selectedUs = TimelineOutputFields.stillDurationUs(output),
                onPick = { onChange(Change.StillSeconds(it)) },
            )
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

/**
 * A sub-page body: a short help paragraph, then the options. The back arrow
 * and the page title are the shell's header (RitimSheet) now.
 */
@Composable
private fun PageFrame(help: String?, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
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
