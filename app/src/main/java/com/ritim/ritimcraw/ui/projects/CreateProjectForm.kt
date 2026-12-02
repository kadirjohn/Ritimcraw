package com.ritim.ritimcraw.ui.projects

import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.metadata.FieldStatus
import com.ritim.ritimcraw.data.metadata.MetadataRecord
import com.ritim.ritimcraw.data.project2.AspectChoice
import com.ritim.ritimcraw.data.project2.AspectShape
import com.ritim.ritimcraw.data.project2.DeliveryProfile
import com.ritim.ritimcraw.data.project2.FrameOrientation
import com.ritim.ritimcraw.data.project2.ProjectError
import com.ritim.ritimcraw.data.project2.ProjectFormat
import com.ritim.ritimcraw.data.project2.ProjectFormats
import com.ritim.ritimcraw.data.project2.ProjectNames
import com.ritim.ritimcraw.data.project2.ResolutionTier
import com.ritim.ritimcraw.data.project2.Suggestion
import com.ritim.ritimcraw.data.timeline.FrameRate
import com.ritim.ritimcraw.data.timeline.TimelineOutputFields
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineTracks
import com.ritim.ritimcraw.data.timeline.TimelineWire
import com.ritim.ritimcraw.ui.timeline.MediaPanelPlanner
import com.ritim.ritimcraw.ui.timeline.MediaPanelType

/*
 * WP 2.4 · the create-project sheet's PURE half (docs/CREATE_PROJECT.md).
 * The form state, every edit rule, validation, dirtiness and the creation
 * plan live here, host-tested in CreateProjectFormTest; CreateProjectSheet.kt
 * only draws [CreateProjectForm] and forwards taps to [CreateProjectRules].
 */

/** The sheet's two starts: an empty project, or one built around a first video. */
enum class CreateMode { BLANK, FROM_VIDEO }

/** A field the sheet marks invalid (each maps to one inline message). */
enum class CreateFieldError {
    NAME_BLANK,
    NAME_TOO_LONG,
    NAME_INVALID,
    WIDTH_INVALID,
    HEIGHT_INVALID,
    BACKGROUND_INVALID,

    /** "Start from video" without a picked video. */
    SOURCE_MISSING,
}

/**
 * The whole form. [format] is always a complete, valid-looking choice; the
 * Custom size is typed into [customWidthText] / [customHeightText] and only
 * copied into [format] while it parses (the texts carry the errors). The
 * background is a preset (rgb) or, with [backgroundCustom], the typed hex.
 */
data class CreateProjectForm(
    val mode: CreateMode = CreateMode.BLANK,
    val name: String = "",
    val sourceId: String? = null,
    val format: ProjectFormat = ProjectFormats.BLANK,
    val customWidthText: String = ProjectFormats.BLANK.width.toString(),
    val customHeightText: String = ProjectFormats.BLANK.height.toString(),
    val stillDurationUs: Long = TimelineOutputFields.DEFAULT_STILL_DURATION_US,
    val backgroundRgb: Int = TimelineOutputFields.DEFAULT_BACKGROUND_RGB,
    val backgroundCustom: Boolean = false,
    val backgroundText: String = TimelineOutputFields.hex(TimelineOutputFields.DEFAULT_BACKGROUND_RGB),
)

/** What the presenter writes: the project name (numbered at write time when [autoNumber]) and the timeline. */
data class CreateProjectRequest(
    val name: String,
    /** The user kept the proposed "Untitled project N": re-number against the live names when writing. */
    val autoNumber: Boolean,
    val project: TimelineProject,
)

sealed interface CreatePlan {
    data class Ready(val request: CreateProjectRequest) : CreatePlan

    data class Invalid(val errors: Set<CreateFieldError>) : CreatePlan

    /** The picked video is gone / offline / not a video any more: nothing to place. */
    data object SourceUnavailable : CreatePlan
}

object CreateProjectRules {

    /** Still-duration chips, seconds. 3 s is the default (plan §8). */
    val STILL_SECONDS: List<Int> = listOf(1, 2, 3, 5, 10)

    /** Background presets (0xRRGGBB): black (default), dark grey, mid grey, white, chroma green. */
    val BACKGROUND_PRESETS: List<Int> = listOf(0x000000, 0x333333, 0x808080, 0xFFFFFF, 0x00B140)

    /** A fresh form named [proposedName] (the 1.5 rule: "Untitled project", numbered by the caller). */
    fun initial(proposedName: String): CreateProjectForm = CreateProjectForm(name = proposedName)

    // ------------------------------------------------------------ edits

    fun withName(form: CreateProjectForm, name: String) = form.copy(name = name)

    /**
     * Switches the start. To BLANK: the picked video is dropped; when the
     * format is still exactly that video's suggestion (untouched), it goes
     * back to the blank defaults — a format the user edited is kept. To
     * FROM_VIDEO: only the mode (the sheet then opens the video picker).
     */
    fun withMode(form: CreateProjectForm, mode: CreateMode, suggestionFor: (String) -> Suggestion?): CreateProjectForm {
        if (mode == form.mode) return form
        if (mode == CreateMode.FROM_VIDEO) return form.copy(mode = mode)
        val id = form.sourceId
        val untouched = id != null && suggestionFor(id)?.format == form.format
        val next = form.copy(mode = mode, sourceId = null)
        return if (untouched) withFormat(next, ProjectFormats.BLANK) else next
    }

    /** A video was picked: the form becomes "from video" and takes the WHOLE suggested format (name, still, background kept). */
    fun withSource(form: CreateProjectForm, sourceId: String, suggestion: Suggestion): CreateProjectForm =
        withFormat(form.copy(mode = CreateMode.FROM_VIDEO, sourceId = sourceId), suggestion.format)

    /** Replaces the format (a suggestion, a capability proposal) and syncs the Custom texts. */
    fun withFormat(form: CreateProjectForm, format: ProjectFormat): CreateProjectForm = form.copy(
        format = format,
        customWidthText = format.width.toString(),
        customHeightText = format.height.toString(),
    )

    /** An aspect chip; null = Custom (starts at the current size). The tier is kept. */
    fun withAspect(form: CreateProjectForm, choice: AspectChoice?): CreateProjectForm {
        val f = form.format
        if (choice == null) {
            if (f.isCustom) return form
            val o = if (f.height > f.width) FrameOrientation.PORTRAIT else FrameOrientation.LANDSCAPE
            return withFormat(form, f.copy(shape = null, orientation = o, customWidth = f.width, customHeight = f.height))
        }
        return withFormat(form, f.copy(shape = choice.shape, orientation = orientationFor(choice.shape, choice.orientation)))
    }

    /** Landscape / portrait: flips the aspect (16:9 ↔ 9:16; a Custom size swaps; a square stays). */
    fun withOrientation(form: CreateProjectForm, orientation: FrameOrientation): CreateProjectForm {
        val f = form.format
        val shape = f.shape
        if (shape == AspectShape.SQUARE_1_1) return form
        if (shape != null) return withFormat(form, f.copy(orientation = orientation))
        if (orientationOf(form) == orientation || f.customWidth == f.customHeight) return form
        return form.copy(
            format = f.copy(orientation = orientation, customWidth = f.customHeight, customHeight = f.customWidth),
            customWidthText = form.customHeightText,
            customHeightText = form.customWidthText,
        )
    }

    /** The orientation the form shows (a Custom size: portrait when taller than wide). */
    fun orientationOf(form: CreateProjectForm): FrameOrientation {
        val f = form.format
        return if (f.isCustom) {
            if (f.customHeight > f.customWidth) FrameOrientation.PORTRAIT else FrameOrientation.LANDSCAPE
        } else {
            f.orientation
        }
    }

    fun withTier(form: CreateProjectForm, tier: ResolutionTier) = withFormat(form, form.format.copy(tier = tier))

    fun withRate(form: CreateProjectForm, rate: FrameRate) = form.copy(format = form.format.copy(rate = rate))

    fun withDelivery(form: CreateProjectForm, delivery: DeliveryProfile) = form.copy(format = form.format.copy(delivery = delivery))

    fun withStillSeconds(form: CreateProjectForm, seconds: Int) = form.copy(stillDurationUs = seconds * 1_000_000L)

    fun withBackground(form: CreateProjectForm, rgb: Int) = form.copy(
        backgroundRgb = rgb and 0xFFFFFF,
        backgroundCustom = false,
        backgroundText = TimelineOutputFields.hex(rgb),
    )

    /** The "Custom" background chip: the hex field opens with the current colour. */
    fun withCustomBackground(form: CreateProjectForm) = form.copy(backgroundCustom = true)

    fun withBackgroundText(form: CreateProjectForm, text: String): CreateProjectForm {
        val rgb = TimelineOutputFields.parseHex(text)
        return form.copy(backgroundCustom = true, backgroundText = text, backgroundRgb = rgb ?: form.backgroundRgb)
    }

    /** Typed Custom width / height: the text always updates, the format only while the value is valid. */
    fun withCustomWidthText(form: CreateProjectForm, text: String): CreateProjectForm {
        val v = sideOf(text)
        val f = if (v != null) form.format.copy(customWidth = v) else form.format
        return form.copy(customWidthText = text, format = f.withCustomOrientation())
    }

    fun withCustomHeightText(form: CreateProjectForm, text: String): CreateProjectForm {
        val v = sideOf(text)
        val f = if (v != null) form.format.copy(customHeight = v) else form.format
        return form.copy(customHeightText = text, format = f.withCustomOrientation())
    }

    private fun ProjectFormat.withCustomOrientation(): ProjectFormat =
        if (!isCustom) this else copy(orientation = if (customHeight > customWidth) FrameOrientation.PORTRAIT else FrameOrientation.LANDSCAPE)

    private fun orientationFor(shape: AspectShape, o: FrameOrientation) =
        if (shape == AspectShape.SQUARE_1_1) FrameOrientation.LANDSCAPE else o

    /** A valid Custom side: an EVEN whole number within [ProjectFormats.MIN_SIDE]..[ProjectFormats.MAX_SIDE]. */
    fun sideOf(text: String): Int? {
        val v = text.trim().toIntOrNull() ?: return null
        return v.takeIf { it % 2 == 0 && it in ProjectFormats.MIN_SIDE..ProjectFormats.MAX_SIDE }
    }

    // ------------------------------------------------------------ state

    /** The aspect chip the form shows selected; null = Custom. */
    fun aspectOf(form: CreateProjectForm): AspectChoice? =
        form.format.shape?.let { AspectChoice(it, orientationFor(it, form.format.orientation)) }

    /**
     * The aspect chips: the owner's six, plus the current flipped one when it
     * is not among them (5:4, 3:4, 9:21 after "flip"), selected.
     */
    fun aspectChoices(form: CreateProjectForm): List<AspectChoice> {
        val current = aspectOf(form)
        return if (current == null || current in ProjectFormats.ASPECT_CHOICES) {
            ProjectFormats.ASPECT_CHOICES
        } else {
            ProjectFormats.ASPECT_CHOICES + current
        }
    }

    /** The fps chips: the presets, plus a non-preset current rate (never from this sheet, but from 2.5's old projects). */
    fun rateChoices(form: CreateProjectForm): List<FrameRate> {
        val r = form.format.rate
        return if (r in ProjectFormats.FPS_PRESETS) ProjectFormats.FPS_PRESETS else (ProjectFormats.FPS_PRESETS + r).sortedBy { it.value }
    }

    /** Unsaved input? (the sheet's dirty guard) — anything differing from the form the sheet opened with. */
    fun isDirty(form: CreateProjectForm, pristine: CreateProjectForm): Boolean = form != pristine

    /** Every field error, in field order. */
    fun errors(form: CreateProjectForm): Set<CreateFieldError> {
        val out = LinkedHashSet<CreateFieldError>()
        try {
            ProjectNames.normalize(form.name)
        } catch (e: ProjectError.InvalidName) {
            out += when (e.reason) {
                ProjectError.InvalidName.Reason.BLANK -> CreateFieldError.NAME_BLANK
                ProjectError.InvalidName.Reason.TOO_LONG -> CreateFieldError.NAME_TOO_LONG
                ProjectError.InvalidName.Reason.INVALID_CHARACTERS -> CreateFieldError.NAME_INVALID
            }
        }
        if (form.mode == CreateMode.FROM_VIDEO && form.sourceId == null) out += CreateFieldError.SOURCE_MISSING
        if (form.format.isCustom) {
            if (sideOf(form.customWidthText) == null) out += CreateFieldError.WIDTH_INVALID
            if (sideOf(form.customHeightText) == null) out += CreateFieldError.HEIGHT_INVALID
        }
        if (form.backgroundCustom && TimelineOutputFields.parseHex(form.backgroundText) == null) {
            out += CreateFieldError.BACKGROUND_INVALID
        }
        return out
    }

    fun canCreate(form: CreateProjectForm): Boolean = errors(form).isEmpty()

    /** The note under the fps chips: a fractional rate runs on the nominal integer grid until rational timing lands (D7). */
    fun fractionalGrid(form: CreateProjectForm): Int? =
        form.format.rate.takeIf { it.den != 1 }?.nominal

    // ------------------------------------------------------------ plan

    /**
     * The timeline's honest audio-pair gate (AUD-06, TimelineScreen.addMedia
     * verbatim): ONLY a KNOWN-present audio field with a real sample rate
     * mints the linked pair — never a guess.
     */
    fun hasAudioPair(record: MetadataRecord?): Boolean {
        val field = record?.audio ?: return false
        val summary = field.value
        return field.status == FieldStatus.KNOWN && summary != null && summary.present && summary.sampleRateHz > 0
    }

    /**
     * The creation plan. [proposedName] is the name the sheet opened with (a
     * kept proposal is re-numbered when written); [source] the picked
     * Library record (FROM_VIDEO); [hasAudioPair] the timeline's honest
     * AUD-06 gate; [newId] the clip id minter.
     *
     * The project = the default tracks (one video, one audio) + the output
     * carrying the format, the background and the still duration; FROM_VIDEO
     * places the clip with the media panel's own VIDEO rule (WP 2.3: at the
     * end of the first video track = frame 0, linked audio pair when the
     * metadata proves audio) — in the SAME write as the project (no extra
     * revision; PROJECTS_SCREEN.md §8).
     */
    fun plan(
        form: CreateProjectForm,
        proposedName: String,
        source: MediaSource?,
        hasAudioPair: (MediaSource) -> Boolean,
        newId: () -> String,
    ): CreatePlan {
        val errors = errors(form)
        if (errors.isNotEmpty()) return CreatePlan.Invalid(errors)
        val name = ProjectNames.normalize(form.name)
        var output = form.format.applyTo(TimelineWire.defaultProject().output)
        output = TimelineOutputFields.withBackground(output, form.backgroundRgb)
        output = TimelineOutputFields.withStillDuration(
            output,
            form.stillDurationUs.coerceIn(TimelineOutputFields.MIN_STILL_DURATION_US, TimelineOutputFields.MAX_STILL_DURATION_US),
        )
        // WP 3.1: a new project starts with the default 3 real audio tracks (docs/TRACKS.md).
        var project = TimelineTracks.withDefaultAudioTracks(TimelineWire.defaultProject().copy(output = output)) { newId() }
        if (form.mode == CreateMode.FROM_VIDEO) {
            if (source == null || source.id != form.sourceId) return CreatePlan.SourceUnavailable
            val add = MediaPanelPlanner.plan(
                project = project,
                type = MediaPanelType.VIDEO,
                picked = listOf(source),
                playhead = 0.0,
                hasAudioPair = hasAudioPair,
                newId = newId,
            ) ?: return CreatePlan.SourceUnavailable
            project = add.edit.apply(project)
        }
        return CreatePlan.Ready(
            CreateProjectRequest(
                name = name,
                autoNumber = name == proposedName.trim(),
                project = project,
            ),
        )
    }
}

/**
 * The form as one saveable string (rotation / process death keep the sheet's
 * input). Line-based `key=value`; unknown keys and bad values fall back to
 * the defaults (an old saved state never crashes the sheet).
 */
object CreateProjectFormCodec {

    fun encode(f: CreateProjectForm): String = buildString {
        fun put(k: String, v: Any?) = append(k).append('=').append(escape(v?.toString() ?: "")).append('\n')
        put("mode", f.mode.name)
        put("name", f.name)
        put("source", f.sourceId)
        put("shape", f.format.shape?.name)
        put("orientation", f.format.orientation.name)
        put("tier", f.format.tier.name)
        put("cw", f.format.customWidth)
        put("ch", f.format.customHeight)
        put("rateNum", f.format.rate.num)
        put("rateDen", f.format.rate.den)
        put("delivery", f.format.delivery.name)
        put("cwText", f.customWidthText)
        put("chText", f.customHeightText)
        put("still", f.stillDurationUs)
        put("bg", f.backgroundRgb)
        put("bgCustom", f.backgroundCustom)
        put("bgText", f.backgroundText)
    }

    fun decode(s: String): CreateProjectForm {
        val m = HashMap<String, String>()
        for (line in s.split('\n')) {
            val at = line.indexOf('=')
            if (at > 0) m[line.substring(0, at)] = unescape(line.substring(at + 1))
        }
        val d = CreateProjectForm()
        val df = d.format
        val num = m["rateNum"]?.toIntOrNull()
        val den = m["rateDen"]?.toIntOrNull()
        val rate = if (num != null && den != null && num > 0 && den > 0) FrameRate(num, den) else df.rate
        val format = ProjectFormat(
            shape = m["shape"]?.let { v -> AspectShape.entries.firstOrNull { it.name == v } },
            orientation = m["orientation"]?.let { v -> FrameOrientation.entries.firstOrNull { it.name == v } } ?: df.orientation,
            tier = m["tier"]?.let { v -> ResolutionTier.entries.firstOrNull { it.name == v } } ?: df.tier,
            customWidth = m["cw"]?.toIntOrNull()?.takeIf { it > 0 } ?: df.customWidth,
            customHeight = m["ch"]?.toIntOrNull()?.takeIf { it > 0 } ?: df.customHeight,
            rate = rate,
            delivery = m["delivery"]?.let { v -> DeliveryProfile.entries.firstOrNull { it.name == v } } ?: df.delivery,
        ).let { if (m.containsKey("shape")) it else it.copy(shape = df.shape) }
        return CreateProjectForm(
            mode = m["mode"]?.let { v -> CreateMode.entries.firstOrNull { it.name == v } } ?: d.mode,
            name = m["name"] ?: d.name,
            sourceId = m["source"]?.takeIf { it.isNotEmpty() },
            format = format,
            customWidthText = m["cwText"] ?: format.width.toString(),
            customHeightText = m["chText"] ?: format.height.toString(),
            stillDurationUs = m["still"]?.toLongOrNull() ?: d.stillDurationUs,
            backgroundRgb = m["bg"]?.toIntOrNull() ?: d.backgroundRgb,
            backgroundCustom = m["bgCustom"]?.toBooleanStrictOrNull() ?: d.backgroundCustom,
            backgroundText = m["bgText"] ?: d.backgroundText,
        )
    }

    private fun escape(v: String) = v.replace("\\", "\\\\").replace("\n", "\\n")

    private fun unescape(v: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < v.length) {
            val c = v[i]
            if (c == '\\' && i + 1 < v.length) {
                sb.append(if (v[i + 1] == 'n') '\n' else v[i + 1])
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }
}
