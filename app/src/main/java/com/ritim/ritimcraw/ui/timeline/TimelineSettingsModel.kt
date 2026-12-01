package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.timeline.TimelineEdit
import com.ritim.ritimcraw.data.timeline.TimelineOutput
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
    }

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
        }
    }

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
