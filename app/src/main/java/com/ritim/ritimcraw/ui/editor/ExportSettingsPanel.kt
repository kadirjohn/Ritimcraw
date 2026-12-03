package com.ritim.ritimcraw.ui.editor

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.export.BitrateLevel
import com.ritim.ritimcraw.export.EncoderFacts
import com.ritim.ritimcraw.export.ExportCodec
import com.ritim.ritimcraw.export.ExportDynamicRange
import com.ritim.ritimcraw.export.ExportContext
import com.ritim.ritimcraw.export.ExportIssue
import com.ritim.ritimcraw.export.ExportPlan
import com.ritim.ritimcraw.export.ExportPreset
import com.ritim.ritimcraw.export.ExportRateMode
import com.ritim.ritimcraw.export.ExportResolution
import com.ritim.ritimcraw.export.ExportSettings
import com.ritim.ritimcraw.export.ExportSheetModel
import com.ritim.ritimcraw.export.ExportText
import com.ritim.ritimcraw.export.KeyframeInterval
import com.ritim.ritimcraw.export.ProResProfile
import com.ritim.ritimcraw.export.ProResRates
import com.ritim.ritimcraw.export.TargetFps
import com.ritim.ritimcraw.ui.theme.Tnum
import java.util.Locale

/**
 * The export sheet's body (P2, 2026-11-25): a Lightroom / Rush style settings
 * list instead of seven stacked chip groups. Every setting is ONE 56dp row
 * (label left, current value right, a thin chevron); a tap slides a sub-page
 * in inside the same sheet (a dropdown inside a bottom sheet is unusable)
 * where the choices are listed with a one-line hint each. Nothing was
 * removed: every option, every issue and every explanation the old sheet had
 * is here, the explanations as the text under a sub-page's title.
 *
 * Pure UI. [ExportSettings], [ExportSheetModel] and [ExportPlan] are
 * untouched: the summary and every hint number come from the plan, never
 * from the request, so they cannot disagree with what Export queues.
 *
 * Frame rate, sample rate and channel count are read-only on purpose (owner
 * decision 2026-11-23): the clip's own rate and the source audio format are
 * carried through.
 */
internal enum class ExportPage { FORMAT, PRESET, RESOLUTION, FRAME_RATE, CODEC, BIT_DEPTH, DYNAMIC_RANGE, BITRATE, RATE_MODE, KEYFRAME, PROFILE, AUDIO, LOUDNESS, AUDIO_FORMAT }

/** One resolution choice as the sub-page lists it (built by [rememberResolutionUi]). */
internal class ResolutionChoiceUi(
    val kind: ExportResolution.Kind,
    val title: String,
    val hint: String?,
    val supported: Boolean,
)

/** The resolution row's value and the sub-page's choices; Custom is appended by the page. */
internal class ResolutionUi(
    val valueText: String,
    val selectedKind: ExportResolution.Kind,
    val choices: List<ResolutionChoiceUi>,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ExportBody(
    tab: ExportSheetState.Tab,
    tabs: List<ExportSheetState.Tab>,
    onTab: (ExportSheetState.Tab) -> Unit,
    encodedSource: Boolean,
    settings: ExportSettings,
    onSettings: (ExportSettings) -> Unit,
    plan: ExportPlan?,
    subject: ExportSheetModel.Subject?,
    facts: List<EncoderFacts>,
    rate: ExportSheetModel.Rate?,
    tenBitAvailable: Boolean,
    hlgGateOpen: Boolean = false,
    hdr10GateOpen: Boolean = false,
    resolution: ResolutionUi?,
    onPickResolution: (ExportResolution.Kind) -> Unit,
    onCustomResolution: () -> Unit,
    onUseResolution: (Int, Int) -> Unit,
    targetDetail: @Composable () -> Unit,
    page: ExportPage?,
    onPage: (ExportPage?) -> Unit,
    // (E5-B, night G1) The clip's own audio description (the metadata's
    // import facts; 0/0 = unknown): the audio-format row's Source value.
    clipAudioRate: Int = 0,
    clipAudioChannels: Int = 0,
    /**
     * (E1f-2) The clip's own MEASURED fps as the FRAME_RATE row's honest
     * context ("Source (29.83 fps)"): the subject may carry the converted
     * OUTPUT rate for the summary, but the row's value text is the clip's
     * real rate — never a snapped standard, per the owner's rule. Null =
     * unknown: the row then says just "Source", never a guess.
     */
    sourceFps: Double? = null,
    /** (WP 8.4) The codecs this device/build lists ([ExportSheetModel.codecChoices]). */
    codecs: List<ExportCodec> = listOf(ExportCodec.AVC, ExportCodec.HEVC),
    /** (WP 8.4) The APV option's badge (the encoder trial's verdict). */
    apvBadge: ExportSheetModel.ApvBadge = ExportSheetModel.ApvBadge.UNAVAILABLE,
    /** (WP 8.4) Free space on the output volume (bytes); -1 = unknown. ProRes / APV warn below estimate x 1.1. */
    freeBytes: Long = -1L,
) {
    var advanced by remember { mutableStateOf(false) }

    AnimatedContent(
        targetState = page,
        transitionSpec = {
            if (targetState != null) {
                (slideInHorizontally { it / 3 } + fadeIn()) togetherWith (slideOutHorizontally { -it / 3 } + fadeOut())
            } else {
                (slideInHorizontally { -it / 3 } + fadeIn()) togetherWith (slideOutHorizontally { it / 3 } + fadeOut())
            }
        },
        label = "export-page",
    ) { p ->
        if (p == null) {
            MainList(
                tab = tab,
                tabs = tabs,
                encodedSource = encodedSource,
                settings = settings,
                onSettings = onSettings,
                plan = plan,
                subject = subject,
                facts = facts,
                rate = rate,
                tenBitAvailable = tenBitAvailable,
                resolution = resolution,
                onUseResolution = onUseResolution,
                advanced = advanced,
                onAdvanced = { advanced = it },
                onOpen = { onPage(it) },
                sourceFps = sourceFps,
                targetDetail = targetDetail,
                clipAudioRate = clipAudioRate,
                clipAudioChannels = clipAudioChannels,
                freeBytes = freeBytes,
            )
        } else {
            SubPage(
                page = p,
                tab = tab,
                tabs = tabs,
                onTab = { onTab(it); onPage(null) },
                settings = settings,
                onSettings = onSettings,
                plan = plan,
                subject = subject,
                facts = facts,
                tenBitAvailable = tenBitAvailable,
                hlgGateOpen = hlgGateOpen,
                hdr10GateOpen = hdr10GateOpen,
                resolution = resolution,
                onPickResolution = { onPickResolution(it); onPage(null) },
                onCustomResolution = onCustomResolution,
                sourceFps = sourceFps,
                onBack = { onPage(null) },
                onDone = { onPage(null) },
                clipAudioRate = clipAudioRate,
                clipAudioChannels = clipAudioChannels,
                codecs = codecs,
                apvBadge = apvBadge,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// The list
// ---------------------------------------------------------------------------

@Composable
private fun MainList(
    tab: ExportSheetState.Tab,
    tabs: List<ExportSheetState.Tab>,
    encodedSource: Boolean,
    settings: ExportSettings,
    onSettings: (ExportSettings) -> Unit,
    plan: ExportPlan?,
    subject: ExportSheetModel.Subject?,
    facts: List<EncoderFacts>,
    rate: ExportSheetModel.Rate?,
    tenBitAvailable: Boolean,
    resolution: ResolutionUi?,
    onUseResolution: (Int, Int) -> Unit,
    advanced: Boolean,
    onAdvanced: (Boolean) -> Unit,
    onOpen: (ExportPage) -> Unit,
    sourceFps: Double?,
    targetDetail: @Composable () -> Unit,
    clipAudioRate: Int,
    clipAudioChannels: Int,
    freeBytes: Long,
) {
    val hevcOk = ExportSheetModel.hevcAvailable(facts)
    val preset = ExportPreset.of(settings, hevcOk)
    val intra = ExportSheetModel.intraCodec(settings.codec)
    Column(Modifier.fillMaxWidth()) {
        if (tab == ExportSheetState.Tab.MP4 && plan != null && subject != null) {
            Summary(plan, subject, rate, freeBytes)
            for (issue in plan.issues) IssueBand(issue, settings, onSettings, onUseResolution)
            HorizontalDivider(Modifier.padding(top = 4.dp))
        }
        val rows = ExportSheetState.mainRows(encodedSource, settings.codec)
        for (row in rows) {
            // The MP4 settings need a usable plan; the Format row is always there (unless encoded).
            val mp4 = tab == ExportSheetState.Tab.MP4
            if (row != ExportSheetState.Row.FORMAT && !mp4) continue
            when (row) {
                ExportSheetState.Row.FORMAT -> SettingRow(
                    label = stringResource(R.string.export_row_format),
                    value = stringResource(tabName(tab)),
                    onClick = { onOpen(ExportPage.FORMAT) },
                )
                ExportSheetState.Row.PRESET -> SettingRow(
                    label = stringResource(R.string.export_row_preset),
                    value = stringResource(presetName(preset)),
                    onClick = { onOpen(ExportPage.PRESET) },
                )
                ExportSheetState.Row.RESOLUTION -> if (resolution != null) SettingRow(
                    label = stringResource(R.string.export_resolution_field),
                    value = resolution.valueText,
                    onClick = { onOpen(ExportPage.RESOLUTION) },
                )
                ExportSheetState.Row.FRAME_RATE -> if (subject != null) SettingRow(
                    label = stringResource(R.string.export_frame_rate),
                    // The honest value (the pure choice, localized here): the
                    // ladder target when one is chosen; the clip's own
                    // MEASURED rate as the Source context — never a snapped
                    // standard, the owner's rule; unknown fps says just
                    // "Source", never a guess.
                    value = when (
                        ExportSheetState.frameRateValue(settings.targetFps, sourceFps)
                    ) {
                        ExportSheetState.FrameRateValue.TARGET -> settings.targetFps.label
                        ExportSheetState.FrameRateValue.SOURCE_WITH_FPS -> stringResource(
                            R.string.export_frame_rate_value,
                            ExportSheetState.fpsText(sourceFps!!),
                        )
                        ExportSheetState.FrameRateValue.SOURCE_UNKNOWN ->
                            stringResource(R.string.export_frame_rate_source)
                    },
                    onClick = { onOpen(ExportPage.FRAME_RATE) },
                )
                ExportSheetState.Row.CODEC -> SettingRow(
                    label = stringResource(R.string.export_codec),
                    value = ExportText.codec(settings.codec.mime),
                    onClick = { onOpen(ExportPage.CODEC) },
                )
                // (WP 8.4) The ProRes profile is its quality: a main row, right under the codec.
                ExportSheetState.Row.PROFILE -> SettingRow(
                    label = stringResource(R.string.export_profile),
                    value = profileText(settings),
                    onClick = { onOpen(ExportPage.PROFILE) },
                )
                ExportSheetState.Row.BIT_DEPTH -> SettingRow(
                    label = stringResource(R.string.export_bit_depth),
                    // (WP 8.4) ProRes / APV files are always 10-bit; the row says so (no choice).
                    value = if (intra) "10-bit" else "${settings.bitDepth}-bit",
                    // An encoded clip develops on the CPU: 10-bit cannot happen, and the row says why.
                    supporting = when {
                        intra -> stringResource(R.string.export_bit_depth_intra_reason)
                        encodedSource -> stringResource(R.string.export_bit_depth_encoded_reason)
                        else -> null
                    },
                    enabled = !encodedSource && !intra,
                    onClick = { onOpen(ExportPage.BIT_DEPTH) },
                )
                ExportSheetState.Row.DYNAMIC_RANGE -> if (subject != null) SettingRow(
                    label = stringResource(R.string.export_dynamic_range),
                    value = ExportText.dynamicRange(settings.dynamicRange),
                    onClick = { onOpen(ExportPage.DYNAMIC_RANGE) },
                )
                else -> Unit
            }
        }
        if (tab == ExportSheetState.Tab.MP4 && plan != null) {
            if (preset == ExportPreset.QUALITY && !tenBitAvailable) {
                Text(
                    stringResource(R.string.export_preset_quality_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            // The one-line collapsible Advanced section (starts closed).
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clickable { onAdvanced(!advanced) }
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.export_advanced),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    painterResource(R.drawable.ic_expand_more),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp).rotate(if (advanced) 180f else 0f),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (advanced && subject != null) {
                for (row in ExportSheetState.advancedRows(settings.codec)) {
                    when (row) {
                        ExportSheetState.Row.BITRATE -> SettingRow(
                            stringResource(R.string.export_bitrate),
                            "${stringResource(levelName(settings.bitrateLevel))} · ${ExportSheetState.bitrateValue(plan)}",
                            onClick = { onOpen(ExportPage.BITRATE) },
                        )
                        ExportSheetState.Row.RATE_MODE -> SettingRow(
                            stringResource(R.string.export_rate_mode),
                            settings.rateMode.name,
                            onClick = { onOpen(ExportPage.RATE_MODE) },
                        )
                        ExportSheetState.Row.KEYFRAME -> SettingRow(
                            stringResource(R.string.export_keyframes),
                            keyframeName(settings.keyframe),
                            onClick = { onOpen(ExportPage.KEYFRAME) },
                        )
                        ExportSheetState.Row.PROFILE -> SettingRow(
                            stringResource(R.string.export_profile),
                            profileText(settings),
                            onClick = { onOpen(ExportPage.PROFILE) },
                        )
                        ExportSheetState.Row.AUDIO -> SettingRow(
                            stringResource(R.string.export_audio),
                            "${settings.audioKbps} kbps",
                            onClick = { onOpen(ExportPage.AUDIO) },
                        )
                        // (E5, night D2) The loudness target row, the AUDIO
                        // row's pattern: the value is "Off" or the target
                        // number; the sub-page offers the plan's ladder
                        // (§6.4). Görsel doğrulanmadı (night D2).
                        ExportSheetState.Row.LOUDNESS -> SettingRow(
                            stringResource(R.string.export_loudness),
                            valLoudness(settings),
                            onClick = { onOpen(ExportPage.LOUDNESS) },
                        )
                        // (E5-B, night G1) The audio-format row is the
                        // sample-rate + channel choice now: the value is
                        // the clip's own pair (Source) or the honest
                        // "source -> pick" mix; the sub-page offers the
                        // ladder. Görsel doğrulanmadı (night G1).
                        ExportSheetState.Row.AUDIO_FORMAT -> SettingRow(
                            stringResource(R.string.export_audio_format),
                            ExportSheetState.audioFormatValue(
                                clipAudioRate,
                                clipAudioChannels,
                                settings.audioSampleRateHz,
                                settings.audioChannels,
                            ),
                            onClick = { onOpen(ExportPage.AUDIO_FORMAT) },
                        )
                        else -> Unit
                    }
                }
            }
        }
        if (tab == ExportSheetState.Tab.MP4 && plan != null) {
            HorizontalDivider(Modifier.padding(top = 4.dp))
            MlQualityModeSection()
        }
        if (tab != ExportSheetState.Tab.MP4) targetDetail()
    }
}

/**
 * WP 11.3 (b): "Quality mode: ML noise reduction (slow)" — default off, labelled experimental. Remembered in
 * [com.ritim.ritimcraw.ml.MlDenoisePrefs]; the timeline export snapshots it at enqueue (the timeline reuses
 * this sheet's settings). Görsel doğrulanmadı.
 */
@Composable
private fun MlQualityModeSection() {
    val context = androidx.compose.ui.platform.LocalContext.current
    var prefs by remember { mutableStateOf(com.ritim.ritimcraw.ml.MlDenoisePrefs.load(context)) }
    fun set(p: com.ritim.ritimcraw.ml.MlDenoisePrefs) {
        prefs = p
        com.ritim.ritimcraw.ml.MlDenoisePrefs.save(context, p)
    }
    val ready = rememberMlModelId() != null
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        MlDenoiseControls(
            title = stringResource(R.string.ml_nr_quality_mode),
            hint = stringResource(R.string.ml_nr_quality_hint),
            on = prefs.videoEnabled,
            onOn = { set(prefs.copy(videoEnabled = it)) },
            strength = prefs.strength,
            onStrength = { set(prefs.copy(strength = it)) },
            modelReady = ready,
        )
        if (ready && prefs.videoEnabled) {
            OptionRow(
                stringResource(R.string.ml_nr_scope_all), null,
                selected = !prefs.selectedClipOnly, enabled = true,
            ) { set(prefs.copy(selectedClipOnly = false)) }
            OptionRow(
                stringResource(R.string.ml_nr_scope_selected), stringResource(R.string.ml_nr_scope_selected_hint),
                selected = prefs.selectedClipOnly, enabled = true,
            ) { set(prefs.copy(selectedClipOnly = true)) }
        }
    }
}

/** The summary: two lines, from the plan (the card's compressed form). */
@Composable
private fun Summary(plan: ExportPlan, subject: ExportSheetModel.Subject, rate: ExportSheetModel.Rate?, freeBytes: Long) {
    val bytes = if (subject.durationSec > 0.0) plan.estimatedBytes(subject.durationSec) else null
    val size = bytes?.let { ExportText.megabytes(it) }
    // (WP 8.4) ProRes / APV: the size per minute of footage, and the free-space warning (estimate x 1.1).
    val intra = ExportSheetModel.intraCodec(plan.effective.codec)
    val perMinute = if (intra) {
        stringResource(R.string.export_gb_per_minute, String.format(Locale.ROOT, "%.2f", ExportSheetModel.gbPerMinute(plan)))
    } else {
        null
    }
    val lowSpace = intra && bytes != null && freeBytes >= 0L && ProResRates.lowSpace(freeBytes, bytes)
    val secs = ExportSheetModel.estimatedSeconds(subject, rate)
    val time = when {
        size == null -> stringResource(R.string.export_estimate_unknown)
        secs != null -> stringResource(R.string.export_time_estimate, formatEstimate(secs))
        else -> stringResource(R.string.export_time_unknown)
    }
    val encoder = plan.encoderName?.let { name ->
        stringResource(
            if (plan.encoderHardware == false) R.string.exports_report_encoder_sw else R.string.exports_report_encoder_hw,
            name,
        )
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(
            ExportSheetState.compactSummaryLine(plan, size),
            style = MaterialTheme.typography.titleSmall.merge(Tnum),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            if (encoder != null) "$time · $encoder" else time,
            style = MaterialTheme.typography.bodySmall.merge(Tnum),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp),
        )
        if (perMinute != null) {
            Text(
                perMinute,
                style = MaterialTheme.typography.bodySmall.merge(Tnum),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        if (lowSpace && size != null) {
            Text(
                stringResource(R.string.export_low_space, size),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

/** "about 2 min" figures; the string carries the unit. */
@Composable
private fun formatEstimate(seconds: Double): String {
    val s = seconds.toLong().coerceAtLeast(1L)
    return if (s < 90L) stringResource(R.string.export_estimate_seconds, s.toInt())
    else stringResource(R.string.export_estimate_minutes, ((s + 30L) / 60L).toInt())
}

/** One 56dp setting line: label, current value, thin chevron (none when read-only). */
@Composable
private fun SettingRow(
    label: String,
    value: String,
    onClick: (() -> Unit)?,
    supporting: String? = null,
    enabled: Boolean = true,
) {
    val tap = onClick != null && enabled
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .alpha(if (enabled) 1f else 0.5f)
            .then(if (tap) Modifier.clickable { onClick?.invoke() } else Modifier)
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (supporting != null) {
                Text(supporting, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium.merge(Tnum),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 200.dp).padding(start = 12.dp),
        )
        if (onClick != null) {
            Icon(
                painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                modifier = Modifier.padding(start = 4.dp).size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Spacer(Modifier.size(24.dp))
        }
    }
}

// ---------------------------------------------------------------------------
// Issues: compact bands with the fix button; ERROR still locks Export (the sheet's button).
// ---------------------------------------------------------------------------

@Composable
private fun IssueBand(
    issue: ExportIssue,
    settings: ExportSettings,
    onSettings: (ExportSettings) -> Unit,
    onUseResolution: (Int, Int) -> Unit,
) {
    val error = issue.severity == ExportIssue.Severity.ERROR
    val tint = when (issue.severity) {
        ExportIssue.Severity.ERROR -> MaterialTheme.colorScheme.error
        ExportIssue.Severity.WARNING -> MaterialTheme.colorScheme.tertiary
        ExportIssue.Severity.INFO -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(if (issue.severity == ExportIssue.Severity.INFO) R.drawable.ic_info else R.drawable.ic_warning),
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(20.dp),
        )
        Text(
            issueText(issue),
            style = MaterialTheme.typography.bodySmall,
            color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 4.dp),
        )
        Column(horizontalAlignment = Alignment.End) {
            issue.fix?.takeIf { it != settings }?.let { fix ->
                TextButton(onClick = { onSettings(fix) }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.export_issue_fix))
                }
            }
            issue.fixResolution?.let { (w, h) ->
                TextButton(onClick = { onUseResolution(w, h) }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.export_issue_fix_resolution, w.toString(), h.toString()))
                }
            }
        }
    }
}

@Composable
private fun issueText(i: ExportIssue): String {
    val a = i.args
    fun arg(n: Int) = a.getOrNull(n) ?: ""
    return when (i.kind) {
        ExportIssue.Kind.NO_ENCODER -> stringResource(R.string.export_issue_no_encoder, arg(0))
        ExportIssue.Kind.CODEC_FALLBACK -> stringResource(R.string.export_issue_codec_fallback, arg(0), arg(1))
        ExportIssue.Kind.CODEC_SWITCHED -> stringResource(R.string.export_issue_codec_switched, arg(0), arg(1))
        ExportIssue.Kind.SIZE_UNSUPPORTED -> stringResource(R.string.export_issue_size_unsupported, arg(0), arg(1))
        ExportIssue.Kind.SIZE_UNKNOWN -> stringResource(R.string.export_issue_size_unknown, arg(0))
        ExportIssue.Kind.RATE_UNLISTED -> stringResource(R.string.export_issue_rate_unlisted, arg(0))
        ExportIssue.Kind.TEN_BIT_UNSUPPORTED -> stringResource(R.string.export_issue_ten_bit_unsupported)
        ExportIssue.Kind.TEN_BIT_UNAVAILABLE -> stringResource(R.string.export_issue_ten_bit_unavailable)
        ExportIssue.Kind.DYNAMIC_RANGE_UNAVAILABLE -> stringResource(R.string.export_issue_range_unavailable, arg(0))
        ExportIssue.Kind.HLG_TRIAL_REQUIRED -> stringResource(R.string.export_issue_hlg_trial, arg(0))
        ExportIssue.Kind.HDR10_UNVERIFIED -> stringResource(R.string.export_issue_hdr10_unverified, arg(0))
        ExportIssue.Kind.RATE_MODE_UNSUPPORTED -> stringResource(R.string.export_issue_rate_mode, arg(0), arg(1))
        ExportIssue.Kind.BITRATE_ABOVE_CEILING -> stringResource(R.string.export_issue_above_ceiling, arg(0), arg(1))
        ExportIssue.Kind.BITRATE_UNCAPPED_RISK -> stringResource(R.string.export_issue_uncapped, arg(0), arg(1))
        ExportIssue.Kind.BITRATE_BELOW_FLOOR -> stringResource(R.string.export_issue_below_floor, arg(0), arg(1))
        ExportIssue.Kind.PROFILE_UNSUPPORTED -> stringResource(R.string.export_issue_profile)
        ExportIssue.Kind.ENCODER_SOFTWARE -> stringResource(R.string.export_issue_software, arg(0))
    }
}

// ---------------------------------------------------------------------------
// Sub-pages
// ---------------------------------------------------------------------------

@Composable
private fun SubPage(
    page: ExportPage,
    tab: ExportSheetState.Tab,
    tabs: List<ExportSheetState.Tab>,
    onTab: (ExportSheetState.Tab) -> Unit,
    settings: ExportSettings,
    onSettings: (ExportSettings) -> Unit,
    plan: ExportPlan?,
    subject: ExportSheetModel.Subject?,
    facts: List<EncoderFacts>,
    hlgGateOpen: Boolean = false,
    hdr10GateOpen: Boolean = false,
    tenBitAvailable: Boolean,
    resolution: ResolutionUi?,
    onPickResolution: (ExportResolution.Kind) -> Unit,
    onCustomResolution: () -> Unit,
    sourceFps: Double?,
    onBack: () -> Unit,
    onDone: () -> Unit,
    clipAudioRate: Int,
    clipAudioChannels: Int,
    codecs: List<ExportCodec>,
    apvBadge: ExportSheetModel.ApvBadge,
) {
    val hevcOk = ExportSheetModel.hevcAvailable(facts)
    val preset = ExportPreset.of(settings, hevcOk)
    val tenBitOk = tenBitAvailable && ExportSheetModel.tenBitEncoderAvailable(facts)
    val unavailable = stringResource(R.string.export_option_unavailable)
    // What an alternative WOULD produce, from the real plan (never an estimate of our own).
    fun planFor(s: ExportSettings): ExportPlan? =
        subject?.let { ExportSheetModel.plan(s, it, facts, ExportContext(tenBitPathAvailable = tenBitAvailable)) }
    fun sizeOf(p: ExportPlan?): String? =
        if (p != null && subject != null && subject.durationSec > 0.0) "≈ " + ExportText.megabytes(p.estimatedBytes(subject.durationSec)) else null
    fun apply(s: ExportSettings) { onSettings(s); onDone() }

    when (page) {
        ExportPage.FORMAT -> PageFrame(stringResource(R.string.export_row_format), null, onBack) {
            for (t in tabs) {
                val (title, hint) = when (t) {
                    ExportSheetState.Tab.MP4 -> stringResource(R.string.export_tab_mp4) to stringResource(R.string.export_format_mp4_hint)
                    // The old per-target description texts live here now.
                    ExportSheetState.Tab.DNG -> stringResource(R.string.editor_export_choice_dng) to
                        (stringResource(R.string.exports_format_dng) + " · " + stringResource(R.string.exports_format_dng_detail))
                    ExportSheetState.Tab.LINEAR -> stringResource(R.string.editor_export_choice_dng_linear) to
                        (stringResource(R.string.exports_format_dng_linear) + " · " + stringResource(R.string.exports_format_dng_linear_detail))
                    ExportSheetState.Tab.PHOTO -> stringResource(R.string.exports_format_photo) to stringResource(R.string.export_photo_detail)
                    // (Night E-F) the sequence's tab: the raw-data note is
                    // the one-line hint (the same wording the section shows).
                    ExportSheetState.Tab.CINEMA_DNG -> stringResource(R.string.export_tab_cinema_dng) to
                        stringResource(R.string.cinema_dng_raw_note)
                }
                OptionRow(title, hint, selected = t == tab, enabled = true) { onTab(t) }
            }
        }
        ExportPage.PRESET -> PageFrame(stringResource(R.string.export_row_preset), stringResource(R.string.export_help_presets), onBack) {
            val presets = listOf(ExportPreset.COMPATIBLE, ExportPreset.SMALLER, ExportPreset.QUALITY, ExportPreset.SOCIAL)
            for (p in presets) {
                val next = ExportSheetModel.applyPreset(settings, p, facts, tenBitAvailable)
                val what = stringResource(presetHint(p))
                val size = sizeOf(planFor(next))
                OptionRow(
                    stringResource(presetName(p)),
                    if (size != null) "$what · $size" else what,
                    selected = preset == p,
                    enabled = true,
                ) { apply(next) }
            }
            // Custom is never a choice: it only shows, selected, when nothing matches a preset.
            if (preset == ExportPreset.CUSTOM) {
                OptionRow(
                    stringResource(R.string.export_preset_custom),
                    stringResource(R.string.export_preset_custom_hint),
                    selected = true,
                    enabled = false,
                ) {}
            }
            if (!tenBitAvailable) {
                Text(
                    stringResource(R.string.export_preset_quality_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
        ExportPage.RESOLUTION -> PageFrame(stringResource(R.string.export_resolution_field), stringResource(R.string.export_help_resolution), onBack) {
            if (resolution != null) {
                for (c in resolution.choices) {
                    OptionRow(
                        c.title,
                        if (c.supported) c.hint else listOfNotNull(c.hint, stringResource(R.string.editor_export_unsupported)).joinToString(" · "),
                        selected = resolution.selectedKind == c.kind,
                        enabled = c.supported,
                    ) { onPickResolution(c.kind) }
                }
                // Custom: always last; it opens the two-field dialog.
                OptionRow(
                    stringResource(R.string.editor_export_resolution_custom),
                    stringResource(R.string.export_custom_hint),
                    selected = resolution.selectedKind == ExportResolution.Kind.CUSTOM,
                    enabled = true,
                ) { onCustomResolution() }
            }
        }
        ExportPage.FRAME_RATE -> PageFrame(stringResource(R.string.export_frame_rate), stringResource(R.string.export_help_frame_rate), onBack) {
            // Source first, with the clip's own MEASURED rate as its hint
            // (never a snapped standard; unknown fps says so, never a
            // guess), then the ladder — the E1f-1 TargetFps enum order.
            val sourceHint = if (sourceFps != null && sourceFps > 0.0) {
                stringResource(R.string.export_frame_rate_source_hint, ExportSheetState.fpsText(sourceFps))
            } else {
                stringResource(R.string.export_frame_rate_source_unknown_hint)
            }
            OptionRow(
                stringResource(R.string.export_frame_rate_source),
                sourceHint,
                selected = settings.targetFps == TargetFps.SOURCE,
                enabled = true,
            ) { apply(settings.copy(targetFps = TargetFps.SOURCE)) }
            for (t in ExportSheetState.fpsLadder()) {
                val next = settings.copy(targetFps = t)
                // What a target REALLY makes, from the plan (never our own
                // estimate): the honest size at the converted duration.
                val size = sizeOf(planFor(next))
                OptionRow(
                    t.label,
                    if (size != null) {
                        stringResource(R.string.export_frame_rate_target_hint, t.label) + " · " + size
                    } else {
                        stringResource(R.string.export_frame_rate_target_hint, t.label)
                    },
                    selected = settings.targetFps == t,
                    enabled = true,
                ) { apply(next) }
            }
            // The honest lossy warning, visible whenever a conversion is
            // the choice (never a promise of quality — the mechanism is
            // drop/duplicate and the text says so).
            if (settings.targetFps != TargetFps.SOURCE) {
                Text(
                    stringResource(R.string.export_frame_rate_lossy_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
        ExportPage.CODEC -> PageFrame(stringResource(R.string.export_codec), stringResource(R.string.export_help_codec), onBack) {
            // (WP 8.4) H.264 · HEVC · ProRes (.mov, when this build has the encoder) · APV (.mp4, API 36+,
            // badged with the encoder trial's verdict).
            for (c in codecs) {
                val ok = when (c) {
                    ExportCodec.AVC, ExportCodec.PRORES -> true
                    ExportCodec.HEVC -> hevcOk
                    ExportCodec.APV -> ExportSheetModel.apvSelectable(apvBadge)
                }
                val hint = when {
                    c == ExportCodec.APV -> stringResource(R.string.export_codec_apv_hint) + " · " + stringResource(apvBadgeName(apvBadge))
                    !ok -> unavailable
                    c == ExportCodec.AVC -> stringResource(R.string.export_codec_avc_hint)
                    c == ExportCodec.PRORES -> stringResource(R.string.export_codec_prores_hint)
                    else -> stringResource(R.string.export_codec_hevc_hint)
                }
                val title = when (c) {
                    ExportCodec.PRORES -> ExportText.codec(c.mime) + " (.mov)"
                    ExportCodec.APV -> ExportText.codec(c.mime) + " (.mp4)"
                    else -> ExportText.codec(c.mime)
                }
                OptionRow(title, hint, selected = settings.codec == c, enabled = ok) {
                    apply(settings.copy(codec = c, profile = null))
                }
            }
        }
        ExportPage.BIT_DEPTH -> PageFrame(stringResource(R.string.export_bit_depth), stringResource(R.string.export_help_bit_depth), onBack) {
            for (d in listOf(8, 10)) {
                val ok = d == 8 || tenBitOk || settings.bitDepth == 10
                val hint = when {
                    d == 8 -> stringResource(R.string.export_bit_depth_8_hint)
                    !ok -> stringResource(R.string.export_ten_bit_needs)
                    else -> stringResource(R.string.export_bit_depth_10_hint)
                }
                OptionRow("$d-bit", hint, selected = settings.bitDepth == d, enabled = ok) {
                    apply(settings.copy(bitDepth = d, profile = null))
                }
            }
        }
        ExportPage.DYNAMIC_RANGE -> PageFrame(
            stringResource(R.string.export_dynamic_range),
            stringResource(R.string.export_help_dynamic_range),
            onBack,
        ) {
            // The gate's honest state arrives resolved from the sheet (EditorTopBar), computed
            // from the HLG REQUEST plan with the probed gate in its context — planFor()
            // here has no hlgGate and the current settings are SDR, so neither can say.
            for (range in listOf(ExportDynamicRange.SDR, ExportDynamicRange.HLG, ExportDynamicRange.HDR10)) {
                val gateOpen = when (range) {
                    ExportDynamicRange.HLG -> hlgGateOpen
                    ExportDynamicRange.HDR10 -> hdr10GateOpen
                    else -> true
                }
                val hint = when {
                    range == ExportDynamicRange.SDR -> stringResource(R.string.export_dynamic_range_sdr_hint)
                    range == ExportDynamicRange.HLG && gateOpen -> stringResource(R.string.export_dynamic_range_hlg_hint)
                    range == ExportDynamicRange.HDR10 && gateOpen -> stringResource(R.string.export_dynamic_range_hdr10_hint)
                    // (WP 8.4) ProRes / APV HDR rides the timeline's 16-bit delivery frame (the project's
                    // HLG / PQ delivery); a clip export of them is SDR, and the row says where HDR comes from.
                    ExportSheetModel.intraCodec(settings.codec) -> stringResource(R.string.export_dynamic_range_intra_hint)
                    // The honest "not available" state: the wall text (the
                    // row shows WHY the choice is off, exactly as bit depth's).
                    else -> stringResource(R.string.export_dynamic_range_unavailable)
                }
                val enabled = range == ExportDynamicRange.SDR || gateOpen || settings.dynamicRange == range
                OptionRow(
                    ExportText.dynamicRange(range),
                    hint,
                    selected = settings.dynamicRange == range,
                    enabled = enabled,
                ) {
                    // HLG and HDR10 on H.264 / HEVC ARE HEVC Main10 10-bit jobs: the pick moves the
                    // codec and depth with it and resets the profile. (WP 8.4) ProRes / APV keep their
                    // codec (always 10-bit, they carry HLG / PQ themselves). One fold for both, the
                    // timeline delivery's own (HdrDelivery.settingsFor), so the CODEC / BIT_DEPTH rows
                    // never disagree with what the plan will resolve.
                    apply(ExportSheetModel.withRange(settings, range))
                }
            }
            // (feat-hdr10-export) The HDR10 warning the brief's §7 text
            // mandates: shown when the CURRENT selection is HDR10 — the
            // user sees the compatibility trade-off before the export,
            // never after.
            if (settings.dynamicRange == ExportDynamicRange.HDR10) {
                Text(
                    stringResource(R.string.export_dynamic_range_hdr10_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
        }
        ExportPage.BITRATE -> PageFrame(stringResource(R.string.export_bitrate), stringResource(R.string.export_help_bitrate), onBack) {
            for (l in plan?.let { ExportSheetModel.offeredBitrateLevels(it, facts, settings.bitrateLevel) } ?: BitrateLevel.entries) {
                val hint = if (l == BitrateLevel.CUSTOM) null else {
                    planFor(settings.copy(bitrateLevel = l, customMbps = null, uncapped = false))?.let {
                        listOfNotNull(ExportSheetState.bitrateValue(it), sizeOf(it)).joinToString(" · ")
                    }
                }
                OptionRow(stringResource(levelName(l)), hint, selected = settings.bitrateLevel == l, enabled = true) {
                    if (l == BitrateLevel.CUSTOM) {
                        // Start the custom value at what the plan resolved, so nothing jumps; stay for the field.
                        onSettings(settings.copy(bitrateLevel = l, customMbps = (plan?.bitrateBps ?: 0) / 1_000_000.0))
                    } else {
                        apply(settings.copy(bitrateLevel = l, customMbps = null, uncapped = false))
                    }
                }
            }
            if (settings.bitrateLevel == BitrateLevel.CUSTOM) CustomBitrate(settings, onSettings)
        }
        ExportPage.RATE_MODE -> PageFrame(stringResource(R.string.export_rate_mode), stringResource(R.string.export_help_rate_mode), onBack) {
            for (m in listOf(ExportRateMode.VBR, ExportRateMode.CBR)) {
                OptionRow(
                    m.name,
                    stringResource(if (m == ExportRateMode.VBR) R.string.export_rate_vbr_hint else R.string.export_rate_cbr_hint),
                    selected = settings.rateMode == m,
                    enabled = true,
                ) { apply(settings.copy(rateMode = m)) }
            }
        }
        ExportPage.KEYFRAME -> PageFrame(stringResource(R.string.export_keyframes), stringResource(R.string.export_help_keyframes), onBack) {
            for (k in KeyframeInterval.entries) {
                OptionRow(
                    keyframeName(k),
                    if (k == KeyframeInterval.ALL_INTRA) stringResource(R.string.export_keyframe_all_intra_hint) else null,
                    selected = settings.keyframe == k,
                    enabled = true,
                ) { apply(settings.copy(keyframe = k)) }
            }
        }
        ExportPage.PROFILE -> PageFrame(stringResource(R.string.export_profile), stringResource(R.string.export_help_profile), onBack) {
            for (p in ExportSheetModel.profileChoices(settings.codec)) {
                OptionRow(
                    if (p == null) stringResource(R.string.export_auto) else ExportSheetModel.profileName(settings.codec, p),
                    null,
                    selected = ExportSheetModel.profileSelected(settings, p),
                    enabled = true,
                ) { apply(settings.copy(profile = p)) }
            }
        }
        ExportPage.AUDIO -> PageFrame(stringResource(R.string.export_audio), stringResource(R.string.export_help_audio), onBack) {
            for (k in ExportSettings.AUDIO_KBPS) {
                OptionRow("$k kbps", null, selected = settings.audioKbps == k, enabled = true) { apply(settings.copy(audioKbps = k)) }
            }
        }
        // (E5, night D2) The loudness target page — the plan §6.4 ladder:
        // Off / Social −14 / Podcast −16 / Broadcast −23. A target sets
        // ONLY the loudness pair (the Social number matches the SOCIAL
        // preset's audio side; picking it here does not claim the preset
        // — the codec/bitrate rows are untouched, so the preset row may
        // honestly read Custom). Selecting a target never claims
        // platform compliance (the plan §5 naming rule); Off restores the
        // bit-identical default export. Görsel doğrulanmadı (night D2):
        // the owner checks the row on the device.
        ExportPage.LOUDNESS -> PageFrame(stringResource(R.string.export_loudness), stringResource(R.string.export_help_loudness), onBack) {
            OptionRow(
                stringResource(R.string.export_loudness_off),
                stringResource(R.string.export_loudness_off_hint),
                selected = settings.loudnessTargetLufs == null,
                enabled = true,
            ) { apply(settings.copy(loudnessTargetLufs = null)) }
            for (target in listOf(-14f, -16f, -23f)) {
                val name = when (target) {
                    -14f -> stringResource(R.string.export_loudness_social)
                    -16f -> stringResource(R.string.export_loudness_podcast)
                    else -> stringResource(R.string.export_loudness_broadcast)
                }
                OptionRow(
                    name,
                    stringResource(R.string.export_loudness_target_hint),
                    selected = settings.loudnessTargetLufs == target,
                    enabled = true,
                ) { apply(settings.copy(loudnessTargetLufs = target, truePeakDbtp = -1f)) }
            }
        }
        // (E5-B, night G1) The audio-format page — the sample rate and
        // channel choices (plan §6.2/§6.3): Source (the default, the
        // bit-identical export) / 44.1 / 48 kHz and Source / Mono / Stereo.
        // Each side is its own choice (the resolution pair's half-choice
        // rule); a pick that lands on the clip's own shape is SOURCE in
        // effect. Selecting a platform claim is never implied (the plan §5
        // naming rule). Görsel doğrulanmadı (night G1): the owner checks
        // the row on the device.
        ExportPage.AUDIO_FORMAT -> PageFrame(stringResource(R.string.export_audio_format), stringResource(R.string.export_help_audio_format), onBack) {
            // ---- sample rate ----
            Text(
                stringResource(R.string.export_audio_rate_section),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            OptionRow(
                stringResource(R.string.export_audio_source),
                sourceRateHint(clipAudioRate, clipAudioChannels),
                selected = settings.audioSampleRateHz == null,
                enabled = true,
            ) { apply(settings.copy(audioSampleRateHz = null)) }
            for (hz in ExportSettings.AUDIO_SAMPLE_RATES) {
                val isSource = clipAudioRate == hz
                OptionRow(
                    ExportSheetState.rateText(hz),
                    if (isSource) stringResource(R.string.export_audio_rate_source_hint)
                    else stringResource(R.string.export_audio_rate_pick_hint),
                    selected = settings.audioSampleRateHz == hz,
                    enabled = true,
                ) { apply(settings.copy(audioSampleRateHz = hz)) }
            }
            // ---- channels ----
            Text(
                stringResource(R.string.export_audio_channels_section),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            OptionRow(
                stringResource(R.string.export_audio_source),
                sourceChannelHint(clipAudioChannels),
                selected = settings.audioChannels == null,
                enabled = true,
            ) { apply(settings.copy(audioChannels = null)) }
            for (ch in ExportSettings.AUDIO_CHANNEL_COUNTS) {
                val isSource = clipAudioChannels == ch
                OptionRow(
                    ExportSheetState.channelText(ch),
                    if (isSource) stringResource(R.string.export_audio_rate_source_hint)
                    else stringResource(R.string.export_audio_channels_pick_hint, ExportSheetState.channelText(ch).lowercase()),
                    selected = settings.audioChannels == ch,
                    enabled = true,
                ) { apply(settings.copy(audioChannels = ch)) }
            }
        }
    }
}

/** The Source rate option's hint: the clip's own rate when known. */
@Composable
private fun sourceRateHint(clipAudioRate: Int, clipAudioChannels: Int): String =
    if (clipAudioRate > 0 && clipAudioChannels > 0) {
        stringResource(
            R.string.export_audio_source_known_hint,
            ExportSheetState.sourceText(clipAudioRate, clipAudioChannels),
        )
    } else {
        stringResource(R.string.export_audio_source_unknown_hint)
    }

/** The Source channels option's hint: the clip's own pair when known. */
@Composable
private fun sourceChannelHint(clipAudioChannels: Int): String =
    if (clipAudioChannels > 0) {
        stringResource(R.string.export_audio_source_known_hint, ExportSheetState.channelText(clipAudioChannels))
    } else {
        stringResource(R.string.export_audio_source_unknown_hint)
    }

/** Custom bitrate: the Mbps field, the uncapped switch and its warning (all from the old Advanced block). */
@Composable
private fun CustomBitrate(s: ExportSettings, set: (ExportSettings) -> Unit) {
    var text by remember { mutableStateOf(s.customMbps?.let { fmt1(it) } ?: "") }
    OutlinedTextField(
        value = text,
        onValueChange = { raw ->
            val t = raw.filter { it.isDigit() || it == '.' }.take(6)
            text = t
            t.toDoubleOrNull()?.takeIf { it > 0.0 }?.let { set(s.copy(customMbps = it)) }
        },
        label = { Text(stringResource(R.string.export_custom_mbps)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    )
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.export_uncapped), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = s.uncapped, onCheckedChange = { set(s.copy(uncapped = it)) })
    }
    if (s.uncapped) {
        Text(
            stringResource(R.string.export_uncapped_warning),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
    }
}

/** A sub-page: back arrow + title, the old help text as a short paragraph, then the options. */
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
    }
}

/**
 * One choice: title + a one-line hint. The chosen one is told by colour and a
 * thin check, never by bold (the owner finds heavy marks "fat"). A choice the
 * phone cannot make is greyed and the hint says why.
 */
@Composable
private fun OptionRow(title: String, hint: String?, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .alpha(if (enabled || selected) 1f else 0.5f)
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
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

// ---------------------------------------------------------------------------
// Names
// ---------------------------------------------------------------------------

private fun tabName(t: ExportSheetState.Tab): Int = when (t) {
    ExportSheetState.Tab.MP4 -> R.string.export_tab_mp4
    ExportSheetState.Tab.DNG -> R.string.export_tab_dng
    ExportSheetState.Tab.LINEAR -> R.string.export_tab_linear
    ExportSheetState.Tab.PHOTO -> R.string.export_tab_photo
    // (Night E-F) the CinemaDNG sequence's own tab name.
    ExportSheetState.Tab.CINEMA_DNG -> R.string.export_tab_cinema_dng
}

private fun presetName(p: ExportPreset): Int = when (p) {
    ExportPreset.COMPATIBLE -> R.string.export_preset_compatible
    ExportPreset.SMALLER -> R.string.export_preset_smaller
    ExportPreset.QUALITY -> R.string.export_preset_quality
    ExportPreset.SOCIAL -> R.string.export_preset_social
    ExportPreset.CUSTOM -> R.string.export_preset_custom
}

private fun presetHint(p: ExportPreset): Int = when (p) {
    ExportPreset.COMPATIBLE -> R.string.export_preset_compatible_hint
    ExportPreset.SMALLER -> R.string.export_preset_smaller_hint
    ExportPreset.QUALITY -> R.string.export_preset_quality_hint
    ExportPreset.SOCIAL -> R.string.export_preset_social_hint
    ExportPreset.CUSTOM -> R.string.export_preset_custom_hint
}

private fun levelName(l: BitrateLevel): Int = when (l) {
    BitrateLevel.LOW -> R.string.export_level_low
    BitrateLevel.STANDARD -> R.string.export_level_standard
    BitrateLevel.HIGH -> R.string.export_level_high
    BitrateLevel.MAX -> R.string.export_level_max
    BitrateLevel.QUALITY -> R.string.export_preset_quality
    BitrateLevel.HIGHER -> R.string.export_level_higher
    BitrateLevel.CEILING -> R.string.export_level_ceiling
    BitrateLevel.CUSTOM -> R.string.export_level_custom
}

@Composable
private fun keyframeName(k: KeyframeInterval): String = when (k) {
    KeyframeInterval.AUTO -> stringResource(R.string.export_auto)
    KeyframeInterval.ALL_INTRA -> stringResource(R.string.export_keyframe_all_intra)
    else -> stringResource(R.string.export_keyframe_seconds, fmt1(k.seconds!!.toDouble()))
}

@Composable
private fun profileText(s: ExportSettings): String = when {
    s.profile != null -> ExportSheetModel.profileName(s.codec, s.profile)
    // (WP 8.4) A ProRes job without a pick IS 422 HQ (the planner's default): say so, not "Auto".
    s.codec == ExportCodec.PRORES -> ProResProfile.DEFAULT.label
    else -> stringResource(R.string.export_auto)
}

/** (WP 8.4) The APV option's badge text. */
private fun apvBadgeName(b: ExportSheetModel.ApvBadge): Int = when (b) {
    ExportSheetModel.ApvBadge.CHECKING -> R.string.export_codec_apv_checking
    ExportSheetModel.ApvBadge.HARDWARE -> R.string.export_codec_apv_hardware
    ExportSheetModel.ApvBadge.SOFTWARE -> R.string.export_codec_apv_software
    ExportSheetModel.ApvBadge.UNAVAILABLE -> R.string.export_codec_apv_unavailable
}

/** The loudness row's value: "Off" or "−14 LUFS" (the number is Locale.ROOT). */
@Composable
private fun valLoudness(s: ExportSettings): String {
    val n = ExportSheetState.loudnessValue(s.loudnessTargetLufs)
    return if (n == null) stringResource(R.string.export_loudness_off)
    else stringResource(R.string.export_loudness_value, n)
}

private fun fmt1(v: Double): String = String.format(Locale.ROOT, "%.1f", v).removeSuffix(".0")
