package com.ritim.ritimcraw.ui.projects

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKindRules
import com.ritim.ritimcraw.data.metadata.MetadataRecord
import com.ritim.ritimcraw.data.project2.AspectShape
import com.ritim.ritimcraw.data.project2.DeliveryProfile
import com.ritim.ritimcraw.data.project2.EncoderCapabilityCheck
import com.ritim.ritimcraw.data.project2.EncoderCapsSource
import com.ritim.ritimcraw.data.project2.ProjectFormats
import com.ritim.ritimcraw.data.project2.ProjectSuggestion
import com.ritim.ritimcraw.data.project2.SourceFacts
import com.ritim.ritimcraw.data.project2.Suggestion
import com.ritim.ritimcraw.data.project2.SuggestionNote
import com.ritim.ritimcraw.data.project2.VideoEncoderCaps
import com.ritim.ritimcraw.data.timeline.TimelineIds
import com.ritim.ritimcraw.ui.components.AppSegmentedControl
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.components.RitimSheetSize
import com.ritim.ritimcraw.ui.timeline.AddClipThumb
import com.ritim.ritimcraw.ui.timeline.MediaPanelFolderHost
import com.ritim.ritimcraw.ui.timeline.MediaPanelHost
import com.ritim.ritimcraw.ui.timeline.MediaPanelStage
import com.ritim.ritimcraw.ui.timeline.MediaPanelType
import com.ritim.ritimcraw.ui.timeline.rememberAddClipThumbCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/*
 * WP 2.4 · the create-project sheet (docs/CREATE_PROJECT.md). THIN: the form
 * state, edits, validation, dirtiness and the creation plan are the pure
 * CreateProjectForm.kt; the suggestion and the encoder check are the pure
 * data/project2 halves. This file lays them out on the shared RitimSheet
 * (Tall, dirty guard, pinned "Create") and swaps to the WP 2.3 media panel
 * (single pick, Video) for "Start from video". Device-gated; the visual pass
 * is in the doc's checklist ("görsel doğrulanmadı").
 */

/**
 * What the sheet needs from the shell (AppNav): the Library, metadata,
 * thumbnails, the folder pipeline (the panel's Folder tab) and the encoder
 * list. Bundled so the Projects screen takes ONE parameter.
 */
internal class CreateProjectHost(
    val sources: List<MediaSource>,
    val metadataFor: (String) -> MetadataRecord?,
    val thumbnailAt: (String) -> String?,
    val thumbnailRevision: Int,
    val requestThumbnail: suspend (MediaSource) -> Unit,
    val folderHost: MediaPanelFolderHost?,
    val encoders: EncoderCapsSource,
)

private val FormSaver = Saver<CreateProjectForm, String>(
    save = { CreateProjectFormCodec.encode(it) },
    restore = { CreateProjectFormCodec.decode(it) },
)

private const val STAGE_FORM = "FORM"
private const val STAGE_PICK = "PICK"

/**
 * The create flow: the form sheet, or (while picking) the media panel in
 * single-pick Video mode. [proposedName] is the numbered "Untitled project"
 * the form opens with; [onCreate] hands the plan to the presenter (the
 * caller closes the flow when the write finished).
 */
@Composable
internal fun CreateProjectFlow(
    host: CreateProjectHost,
    proposedName: String,
    working: Boolean,
    onCreate: (CreateProjectRequest) -> Unit,
    onDismiss: () -> Unit,
) {
    val pristine = remember(proposedName) { CreateProjectRules.initial(proposedName) }
    var form by rememberSaveable(stateSaver = FormSaver) { mutableStateOf(pristine) }
    var stage by rememberSaveable { mutableStateOf(STAGE_FORM) }
    var encoders by remember { mutableStateOf<List<VideoEncoderCaps>?>(null) }
    LaunchedEffect(host.encoders) {
        encoders = withContext(Dispatchers.IO) { host.encoders.videoEncoders() }
    }

    val byId = remember(host.sources) { host.sources.associateBy { it.id } }
    // The metadata store reads its file: one read per source id, not per recomposition.
    val suggestions = remember(host.sources) { HashMap<String, Suggestion?>() }
    val suggestionFor: (String) -> Suggestion? = { id ->
        suggestions.getOrPut(id) {
            byId[id]?.let { ProjectSuggestion.suggest(SourceFacts.of(it, host.metadataFor(it.id))) }
        }
    }

    if (stage == STAGE_PICK) {
        MediaPanelHost(
            stage = MediaPanelStage.panel(MediaPanelType.VIDEO),
            onStage = { if (it == null) stage = STAGE_FORM },
            sources = host.sources,
            usedSourceIds = emptySet(),
            projectOffline = emptyMap(),
            thumbnailAt = host.thumbnailAt,
            thumbnailRevision = host.thumbnailRevision,
            requestThumbnail = host.requestThumbnail,
            folderHost = host.folderHost,
            onAdd = { _, picked ->
                val s = picked.firstOrNull()
                val suggestion = s?.let { suggestionFor(it.id) }
                if (s != null && suggestion != null) form = CreateProjectRules.withSource(form, s.id, suggestion)
                s != null
            },
            single = true,
        )
        return
    }

    val errors = CreateProjectRules.errors(form)
    val source = form.sourceId?.let { byId[it] }
    val create: () -> Unit = {
        val plan = CreateProjectRules.plan(
            form = form,
            proposedName = proposedName,
            source = source,
            hasAudioPair = { s -> CreateProjectRules.hasAudioPair(host.metadataFor(s.id)) },
            newId = { TimelineIds.newId() },
        )
        if (plan is CreatePlan.Ready) onCreate(plan.request)
    }

    RitimSheet(
        title = stringResource(R.string.create_project_title),
        onDismiss = onDismiss,
        size = RitimSheetSize.Tall,
        dirty = CreateProjectRules.isDirty(form, pristine),
        dismissEnabled = !working,
        footer = {
            Spacer(Modifier.weight(1f))
            Button(
                onClick = create,
                enabled = !working && errors.isEmpty() && (form.sourceId == null || source != null),
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text(stringResource(R.string.create_project_create)) }
        },
    ) {
        AppSegmentedControl(
            options = listOf(
                stringResource(R.string.create_project_mode_blank),
                stringResource(R.string.create_project_mode_video),
            ),
            selectedIndex = form.mode.ordinal,
            onSelect = { i ->
                val mode = CreateMode.entries[i]
                form = CreateProjectRules.withMode(form, mode, suggestionFor)
                if (mode == CreateMode.FROM_VIDEO && form.sourceId == null) stage = STAGE_PICK
            },
            minHeight = 48.dp,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )

        if (form.mode == CreateMode.FROM_VIDEO) {
            SourceCard(
                source = source,
                missing = form.sourceId != null && source == null,
                suggestion = form.sourceId?.let(suggestionFor),
                host = host,
                onPick = { stage = STAGE_PICK },
            )
        }

        // ---- name
        val nameError = when {
            CreateFieldError.NAME_BLANK in errors -> stringResource(R.string.projects_name_blank)
            CreateFieldError.NAME_TOO_LONG in errors -> stringResource(R.string.projects_name_too_long)
            CreateFieldError.NAME_INVALID in errors -> stringResource(R.string.projects_name_invalid)
            else -> null
        }
        OutlinedTextField(
            value = form.name,
            onValueChange = { form = CreateProjectRules.withName(form, it) },
            label = { Text(stringResource(R.string.create_project_name)) },
            singleLine = true,
            isError = nameError != null,
            supportingText = nameError?.let { t -> { Text(t) } },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
        )

        // ---- frame: aspect + orientation + resolution (+ the encoder check)
        FormSectionLabel(stringResource(R.string.create_project_aspect))
        AspectPicker(
            choices = CreateProjectRules.aspectChoices(form),
            selected = CreateProjectRules.aspectOf(form),
            onPick = { form = CreateProjectRules.withAspect(form, it) },
        )
        OrientationPicker(
            orientation = CreateProjectRules.orientationOf(form),
            enabled = form.format.shape != AspectShape.SQUARE_1_1,
            onPick = { form = CreateProjectRules.withOrientation(form, it) },
        )
        FormSectionLabel(stringResource(R.string.create_project_resolution))
        ResolutionPicker(
            format = form.format,
            customWidthText = form.customWidthText,
            customHeightText = form.customHeightText,
            widthError = CreateFieldError.WIDTH_INVALID in errors,
            heightError = CreateFieldError.HEIGHT_INVALID in errors,
            onTier = { form = CreateProjectRules.withTier(form, it) },
            onWidth = { form = CreateProjectRules.withCustomWidthText(form, it) },
            onHeight = { form = CreateProjectRules.withCustomHeightText(form, it) },
        )

        // ---- rate
        FormSectionLabel(stringResource(R.string.create_project_fps))
        FrameRatePicker(
            choices = CreateProjectRules.rateChoices(form),
            selected = form.format.rate,
            onPick = { form = CreateProjectRules.withRate(form, it) },
        )
        CreateProjectRules.fractionalGrid(form)?.let { grid ->
            FormNote(stringResource(R.string.create_project_fps_fraction_note, grid))
        }
        if (CreateFieldError.WIDTH_INVALID !in errors && CreateFieldError.HEIGHT_INVALID !in errors) {
            EncoderVerdictCard(
                verdict = EncoderCapabilityCheck.check(form.format, encoders),
                format = form.format,
                onApply = { form = CreateProjectRules.withFormat(form, it) },
            )
        }

        // ---- delivery + audio
        FormSectionLabel(stringResource(R.string.create_project_delivery))
        DeliveryPicker(
            selected = form.format.delivery,
            onPick = { form = CreateProjectRules.withDelivery(form, it) },
        )
        if (form.format.delivery != DeliveryProfile.SDR_709) {
            FormNote(stringResource(R.string.create_project_delivery_hdr_note))
        }
        FormSectionLabel(stringResource(R.string.create_project_audio))
        FormNote(stringResource(R.string.create_project_audio_value))

        // ---- image duration
        FormSectionLabel(stringResource(R.string.create_project_still))
        StillDurationPicker(
            seconds = CreateProjectRules.STILL_SECONDS,
            selectedUs = form.stillDurationUs,
            onPick = { form = CreateProjectRules.withStillSeconds(form, it) },
        )
        FormNote(stringResource(R.string.create_project_still_body))
        if (!SourceKindRules.IMAGE_CLIPS_ENABLED) FormNote(stringResource(R.string.media_panel_image_later))

        // ---- background
        FormSectionLabel(stringResource(R.string.create_project_background))
        BackgroundPicker(
            presets = CreateProjectRules.BACKGROUND_PRESETS,
            rgb = form.backgroundRgb,
            custom = form.backgroundCustom,
            text = form.backgroundText,
            error = CreateFieldError.BACKGROUND_INVALID in errors,
            onPreset = { form = CreateProjectRules.withBackground(form, it) },
            onCustom = { form = CreateProjectRules.withCustomBackground(form) },
            onText = { form = CreateProjectRules.withBackgroundText(form, it) },
        )
        if (form.backgroundRgb != CreateProjectRules.BACKGROUND_PRESETS.first()) {
            FormNote(stringResource(R.string.create_project_bg_note))
        }
        Spacer(Modifier.heightIn(min = 16.dp))
    }
}

/** The picked video (thumbnail, name, visible size · rate) + its suggestion notes; or the "choose" prompt. */
@Composable
private fun SourceCard(
    source: MediaSource?,
    missing: Boolean,
    suggestion: Suggestion?,
    host: CreateProjectHost,
    onPick: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (source == null) {
                Text(
                    text = stringResource(if (missing) R.string.create_project_video_gone else R.string.create_project_video_missing),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (missing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = onPick, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.create_project_pick_video))
                }
                return@Column
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AddClipThumb(
                    source = source,
                    thumbnailAt = host.thumbnailAt,
                    thumbnailRevision = host.thumbnailRevision,
                    cache = rememberAddClipThumbCache(),
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        text = source.displayOrId,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    sourceLine(suggestion)?.let { line ->
                        Text(
                            text = stringResource(R.string.create_project_source_line, line),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                OutlinedButton(onClick = onPick, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.create_project_change_video))
                }
            }
            if (suggestion != null) {
                Text(
                    text = stringResource(R.string.create_project_suggested),
                    style = MaterialTheme.typography.labelMedium,
                )
                for (n in suggestion.notes) {
                    Text(
                        text = noteText(n),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (n is SuggestionNote.VariableRate) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
        }
    }
}

/** "1920×1080 · 29.97 fps" from the suggestion's facts; null when nothing is known. */
@Composable
private fun sourceLine(s: Suggestion?): String? {
    if (s == null) return null
    val parts = ArrayList<String>(2)
    s.visibleSize?.let { (w, h) -> parts += "$w×$h" }
    s.sourceRate?.let { parts += stringResource(R.string.create_project_source_rate, fpsText(it)) }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

private fun fpsText(v: Double): String =
    String.format(java.util.Locale.ROOT, "%.3f", v).trimEnd('0').trimEnd('.')

@Composable
private fun noteText(n: SuggestionNote): String = when (n) {
    SuggestionNote.SizeUnknown -> stringResource(R.string.create_project_note_size_unknown)
    is SuggestionNote.CustomAspect -> stringResource(R.string.create_project_note_custom_aspect, n.width, n.height)
    is SuggestionNote.BelowSmallestTier -> stringResource(R.string.create_project_note_below_tier, n.width, n.height)
    SuggestionNote.RateUnknown -> stringResource(R.string.create_project_note_rate_unknown)
    is SuggestionNote.RateMeasured ->
        stringResource(R.string.create_project_note_rate_measured, fpsText(n.measured), ProjectFormats.rateLabel(n.chosen))
    is SuggestionNote.VariableRate -> stringResource(
        R.string.create_project_note_vfr,
        fpsText(n.declared),
        fpsText(n.measured),
        ProjectFormats.rateLabel(n.chosen),
    )
    is SuggestionNote.NonStandardRate ->
        stringResource(R.string.create_project_note_nonstandard_rate, fpsText(n.source), ProjectFormats.rateLabel(n.chosen))
    is SuggestionNote.HighRate ->
        stringResource(R.string.create_project_note_high_rate, fpsText(n.source), ProjectFormats.rateLabel(n.chosen))
    SuggestionNote.RawHdrOptional -> stringResource(R.string.create_project_note_raw_hdr)
    SuggestionNote.LogHdrOptional -> stringResource(R.string.create_project_note_log_hdr)
    is SuggestionNote.HdrTagged ->
        stringResource(R.string.create_project_note_hdr_tagged, stringResource(deliveryLabelRes(n.profile)))
}
