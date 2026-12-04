package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.project2.AspectChoice
import com.ritim.ritimcraw.data.project2.DeliveryProfile
import com.ritim.ritimcraw.data.project2.FrameOrientation
import com.ritim.ritimcraw.data.project2.ProjectFormat
import com.ritim.ritimcraw.data.project2.ProjectFormats
import com.ritim.ritimcraw.data.project2.ResolutionTier
import com.ritim.ritimcraw.data.timeline.FrameRate
import com.ritim.ritimcraw.data.timeline.TimelineEdit
import com.ritim.ritimcraw.data.timeline.TimelineOutput
import com.ritim.ritimcraw.data.timeline.TimelineOutputFields
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.export.TargetFps

/**
 * TL-P1: the timeline settings sheet's CONTENT as pure functions (JVM-
 * testable headless; the composable is TimelineSettingsSheet). No Android
 * imports.
 *
 * HONESTY RULE: the sheet offers only what REALLY reaches the output.
 * [TimelineOutput.width] / [TimelineOutput.height] / [TimelineOutput.fps]
 * are read by TimelineExportPlan (the exporter's frame grid and encoder
 * size) and by the preview plan / playback grid (fps); nothing reads
 * orientationDeg, colorSpace, transfer or hdr yet — so none of those is
 * offered and no edit here ever touches them (locked by test).
 *
 * ORIENTATION is therefore expressed through the dimensions themselves
 * (portrait = height > width): switching swaps width and height and leaves
 * the rest — the exporter already renders exactly that size.
 *
 * FPS is the one dangerous field (it re-interprets every frame number of
 * the project grid), so a change is a [TimelineEdit.Retime] — the
 * duration-preserving re-sampling — never a bare field copy.
 *
 * WP 2.5 (docs/CREATE_PROJECT.md §7): the sheet also edits aspect, tier,
 * the exact (rational) rate, delivery, background and image duration
 * through the WP 2.4 pickers. Every choice is still ONE history edit: a
 * rate is [TimelineEdit.RetimeTo] (seconds preserved), everything else a
 * [TimelineEdit.SetOutput]. A frame change needs no clip edit: FIT/FILL
 * placements are recomputed from the canvas at every render and CUSTOM is
 * canvas-normalised (docs/CLIP_TRANSFORM.md, WP 3.3 rule).
 */
object TimelineSettingsModel {

    enum class Orientation { LANDSCAPE, PORTRAIT }

    /**
     * The size ladder: landscape bounds (long x short edge), the export
     * menu's HD / FHD / UHD steps plus 1440p. All even (encoder rule).
     */
    enum class ResolutionPreset(val long: Int, val short: Int, val shortName: String) {
        HD_720(1280, 720, "720p"),
        FHD_1080(1920, 1080, "1080p"),
        QHD_1440(2560, 1440, "1440p"),
        UHD_2160(3840, 2160, "4K"),
    }

    /**
     * One row of the resolution page, already oriented to the project:
     * [preset] null = the project's own custom size (shown selected,
     * read-only — never offered as a choice).
     */
    data class ResolutionOption(
        val preset: ResolutionPreset?,
        val width: Int,
        val height: Int,
        val selected: Boolean,
    )

    data class FpsOption(val fps: Int, val selected: Boolean)

    /** What the sheet can change. */
    sealed interface Change {
        data class Resolution(val preset: ResolutionPreset) : Change
        data class Orient(val orientation: Orientation) : Change
        data class Fps(val fps: Int) : Change

        /** WP 2.5: an aspect chip (null = Custom: the current size is kept). */
        data class Aspect(val choice: AspectChoice?) : Change

        /** WP 2.5: a resolution tier (short side) of the current aspect. */
        data class Tier(val tier: ResolutionTier) : Change

        /** WP 2.5: an exact rate (23.976 / 29.97 / 59.94 included). */
        data class Rate(val rate: FrameRate) : Change
        data class Delivery(val profile: DeliveryProfile) : Change

        /** 0xRRGGBB. */
        data class Background(val rgb: Int) : Change
        data class StillSeconds(val seconds: Int) : Change
    }

    /** The WP 2.4 format the output describes (the pickers' current value). */
    fun formatOf(output: TimelineOutput): ProjectFormat = ProjectFormats.fromOutput(output)

    /** Only the SIZE of [f] lands on [out] (colour fields, rate, extras untouched). */
    private fun sized(out: TimelineOutput, f: ProjectFormat): TimelineOutput = out.copy(width = f.width, height = f.height)

    /**
     * The export menu's integer frame-rate ladder (its TargetFps enum,
     * the whole-number entries): 24, 25, 30, 50, 60. The NTSC fractional
     * rates are not offered — the project timebase is an integer.
     */
    val FPS_OPTIONS: List<Int> =
        TargetFps.entries.filter { it.num > 0 && it.den == 1 }.map { it.num }

    fun orientationOf(output: TimelineOutput): Orientation =
        if (output.height > output.width) Orientation.PORTRAIT else Orientation.LANDSCAPE

    fun withOrientation(output: TimelineOutput, orientation: Orientation): TimelineOutput =
        if (orientationOf(output) == orientation || output.width == output.height) {
            output
        } else {
            output.copy(width = output.height, height = output.width)
        }

    private fun sizeOf(preset: ResolutionPreset, orientation: Orientation): Pair<Int, Int> =
        if (orientation == Orientation.PORTRAIT) preset.short to preset.long else preset.long to preset.short

    fun withResolution(output: TimelineOutput, preset: ResolutionPreset): TimelineOutput {
        val (w, h) = sizeOf(preset, orientationOf(output))
        return output.copy(width = w, height = h)
    }

    /** The presets oriented like the project, then the custom size if none matches. */
    fun resolutionOptions(output: TimelineOutput): List<ResolutionOption> {
        val orientation = orientationOf(output)
        val long = maxOf(output.width, output.height)
        val short = minOf(output.width, output.height)
        val rows = ResolutionPreset.entries.map { p ->
            val (w, h) = sizeOf(p, orientation)
            ResolutionOption(p, w, h, selected = p.long == long && p.short == short)
        }
        return if (rows.any { it.selected }) {
            rows
        } else {
            rows + ResolutionOption(null, output.width, output.height, selected = true)
        }
    }

    /** The fps ladder; an unlisted current rate joins in order, selected. */
    fun fpsOptions(output: TimelineOutput): List<FpsOption> =
        (FPS_OPTIONS + output.fps).distinct().sorted().map { FpsOption(it, selected = it == output.fps) }

    /**
     * The history edit for [change], or null when it would change nothing
     * (or is invalid) — the caller never records a no-op step.
     */
    fun editFor(project: TimelineProject, change: Change): TimelineEdit? {
        val out = project.output
        return when (change) {
            is Change.Resolution -> withResolution(out, change.preset).takeIf { it != out }
                ?.let { TimelineEdit.SetOutput(it) }
            is Change.Orient -> withOrientation(out, change.orientation).takeIf { it != out }
                ?.let { TimelineEdit.SetOutput(it) }
            is Change.Fps -> if (change.fps > 0 && change.fps != out.fps) TimelineEdit.Retime(change.fps) else null
            is Change.Aspect -> {
                val choice = change.choice ?: return null // Custom keeps the current size
                val f = formatOf(out)
                val o = if (choice.shape == com.ritim.ritimcraw.data.project2.AspectShape.SQUARE_1_1) FrameOrientation.LANDSCAPE else choice.orientation
                sized(out, f.copy(shape = choice.shape, orientation = o)).takeIf { it != out }?.let { TimelineEdit.SetOutput(it) }
            }
            is Change.Tier -> {
                val f = formatOf(out)
                if (f.isCustom) null else sized(out, f.copy(tier = change.tier)).takeIf { it != out }?.let { TimelineEdit.SetOutput(it) }
            }
            is Change.Rate -> if (change.rate != out.rate) TimelineEdit.RetimeTo(change.rate) else null
            is Change.Delivery -> out.copy(
                colorSpace = change.profile.colorSpace,
                transfer = change.profile.transfer,
                hdr = change.profile.hdr,
            ).takeIf { DeliveryProfile.of(out) != change.profile }?.let { TimelineEdit.SetOutput(it) }
            is Change.Background -> TimelineOutputFields.withBackground(out, change.rgb and 0xFFFFFF)
                .takeIf { TimelineOutputFields.backgroundRgb(out) != (change.rgb and 0xFFFFFF) }
                ?.let { TimelineEdit.SetOutput(it) }
            is Change.StillSeconds -> {
                val us = (change.seconds * 1_000_000L)
                    .coerceIn(TimelineOutputFields.MIN_STILL_DURATION_US, TimelineOutputFields.MAX_STILL_DURATION_US)
                if (change.seconds <= 0 || TimelineOutputFields.stillDurationUs(out) == us) null
                else TimelineEdit.SetOutput(TimelineOutputFields.withStillDuration(out, us))
            }
        }
    }

    /** WP 3.0: [rescalePlayhead] across an exact-rate change (keeps the playhead's time in seconds). */
    fun rescalePlayhead(frame: Double, old: FrameRate, new: FrameRate): Double =
        if (old == new) frame else kotlin.math.floor(new.secondsToFrame(old.frameToSeconds(frame)) + 0.5)

    /**
     * The playhead is a frame number on the project grid, so a retime
     * re-interprets it too: keep its TIME (round to a whole new frame).
     * An unusable rate leaves it as is.
     */
    fun rescalePlayhead(frame: Double, oldFps: Int, newFps: Int): Double =
        if (oldFps <= 0 || newFps <= 0 || oldFps == newFps) {
            frame
        } else {
            kotlin.math.floor(frame * newFps / oldFps + 0.5)
        }

    /** "1920×1080". */
    fun sizeText(width: Int, height: Int): String = "$width×$height"
}
