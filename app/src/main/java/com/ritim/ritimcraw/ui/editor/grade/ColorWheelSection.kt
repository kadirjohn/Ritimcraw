package com.ritim.ritimcraw.ui.editor.grade

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.text.style.TextAlign
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.ui.components.CompactSegmentedRow
import com.ritim.ritimcraw.ui.editor.ColorWheelMath
import com.ritim.ritimcraw.ui.editor.ColorWheelPad
import com.ritim.ritimcraw.ui.editor.GradeSlider
import com.ritim.ritimcraw.ui.editor.SliderSteps
import com.ritim.ritimcraw.ui.theme.Tnum
import com.ritim.ritimcraw.util.Format

/**
 * The color wheel + split tone section (COL-13): the three-band wheel pad
 * (Shadows / Midtones / Highlights tabs — stage 18's tonal bands, the same
 * band anchors the Light tab's sliders use) with the offset readout, then
 * the split tone group (stage 19: the switch, shadow/highlight hue
 * sliders, the Balance slider).
 *
 * Band tabs: one segmented row above the pad; the pad edits the ACTIVE
 * band's (x, y) offset. The band choice is UI-only state (which wheel is
 * "open", like a tool selection) — it never touches the grade, so it is
 * rememberSaveable, not a GradeK field: reopening the editor restores the
 * last-open band but the grade is untouched.
 *
 * The wheel drag is a slider-path drag ([onChange] + [onDragActiveChange]
 * — low tier while the finger is down, settle on lift); the double-tap
 * center reset is a DISCRETE edit ([onReset], its own undo step, feature
 * N7). The split tone sliders are GradeSlider rows like every other
 * slider; their track gradient is the engine's own hue-window sweep
 * ([ColorWheelMath.hueTrackGradient] — the same raised-cosine windows the
 * stage applies, sampled across the 0..359 track), so the slider's color
 * story is the math's story, the TEMPERATURE_GRADIENT precedent.
 *
 * Split tone on/off is DERIVED from the hue values (hue -1 = off, the
 * GradeK neutral): one switch for the whole split group mirrors "either
 * hue >= 0" — the native splitActive is exactly that OR — and the first
 * enable seeds both hues to 0 (red, the temporal-NR seeding precedent: a
 * toggle that visibly changed nothing would read as broken). Turning the
 * switch off writes -1 to BOTH hues (the stored neutral), so the switch
 * can never disagree with the stored state; the switch settles at the
 * full tier immediately through [onToggleChange] like every other toggle.
 * The hue sliders show only while the group is active — the -1 neutral
 * never reaches a 0..359 track (the M3 Slider cannot render outside its
 * range, and a thumb parked at 0 would read as a red grade it does not
 * have). The Balance slider stays visible either way: balance has no off
 * state in the engine (it only shapes the crossover when a hue is
 * active), and hiding it would hide where its reset lives.
 */
@Composable
internal fun ColorWheelSection(
    grade: GradeK,
    onChange: (GradeK) -> Unit,
    onDragActiveChange: (Boolean) -> Unit = {},
    onToggleChange: (GradeK) -> Unit = {},
    onReset: (GradeK) -> Unit = {},
) {
    // The active band: UI-only state (see KDoc), saved across
    // configuration changes but never persisted into the grade.
    var band by rememberSaveable { mutableStateOf(WheelBand.MIDTONES) }
    val (bandX, bandY) = when (band) {
        WheelBand.SHADOWS -> grade.wheelShadowX to grade.wheelShadowY
        WheelBand.MIDTONES -> grade.wheelMidX to grade.wheelMidY
        WheelBand.HIGHLIGHTS -> grade.wheelHighX to grade.wheelHighY
    }
    Text(
        stringResource(R.string.editor_color_wheel),
        style = MaterialTheme.typography.labelLarge,
    )
    CompactSegmentedRow(Modifier.fillMaxWidth()) {
        val bands = listOf(
            WheelBandOption(R.string.editor_wheel_band_shadows, WheelBand.SHADOWS),
            WheelBandOption(R.string.editor_wheel_band_midtones, WheelBand.MIDTONES),
            WheelBandOption(R.string.editor_wheel_band_highlights, WheelBand.HIGHLIGHTS),
        )
        bands.forEachIndexed { index, option ->
            Segment(
                selected = band == option.value,
                onClick = { band = option.value },
                label = stringResource(option.labelRes),
            )
        }
    }
    ColorWheelPad(
        x = bandX,
        y = bandY,
        onDragChange = { nx, ny ->
            onChange(
                when (band) {
                    WheelBand.SHADOWS -> grade.copy(wheelShadowX = nx, wheelShadowY = ny)
                    WheelBand.MIDTONES -> grade.copy(wheelMidX = nx, wheelMidY = ny)
                    WheelBand.HIGHLIGHTS -> grade.copy(wheelHighX = nx, wheelHighY = ny)
                }
            )
        },
        onDragActiveChange = onDragActiveChange,
        onDoubleTapReset = {
            // Center reset: the ACTIVE band's offset to (0, 0) — the
            // spec's "merkez nötrdür" made actionable. One discrete edit,
            // its own undo step.
            onReset(
                when (band) {
                    WheelBand.SHADOWS ->
                        grade.copy(wheelShadowX = 0f, wheelShadowY = 0f)
                    WheelBand.MIDTONES ->
                        grade.copy(wheelMidX = 0f, wheelMidY = 0f)
                    WheelBand.HIGHLIGHTS ->
                        grade.copy(wheelHighX = 0f, wheelHighY = 0f)
                }
            )
        },
        contentDescription = stringResource(R.string.editor_color_wheel),
    )
    // Offset readout: the active band's (x, y) with the neutral word when
    // centered — "Nötr" reads the spec contract, "+0.35 / -0.10" reads the
    // engine's actual exponents' inputs. tnum via Format (two decimals,
    // explicit sign — the formatEv precedent).
    Text(
        if (bandX == 0f && bandY == 0f) {
            stringResource(R.string.editor_wheel_neutral)
        } else {
            stringResource(
                R.string.editor_wheel_offset_readout,
                Format.formatWheelOffset(bandX),
                Format.formatWheelOffset(bandY),
            )
        },
        style = MaterialTheme.typography.labelLarge.merge(Tnum),
        modifier = Modifier.fillMaxWidth(),
        textAlign = TextAlign.Center,
    )
    // ---- Split tone (stage 19) ----
    // The switch row carries the group label (the Temporal NR precedent:
    // no separate header above a switch group).
    val splitActive = grade.splitShadowHue >= 0f || grade.splitHighlightHue >= 0f
    RawToggleRow(
        label = stringResource(R.string.editor_split_tone),
        checked = splitActive,
        onCheckedChange = { checked ->
            if (checked) {
                // First enable seeds BOTH hues to 0 (red) — the temporal-NR
                // seeding precedent: a toggle that visibly changed nothing
                // would read as broken, and 0/0 is the minimal active pair.
                onToggleChange(grade.copy(splitShadowHue = 0f, splitHighlightHue = 0f))
            } else {
                // Off writes the GradeK neutral to both hues — the switch
                // can never disagree with the stored state.
                onToggleChange(
                    grade.copy(
                        splitShadowHue = GradeK().splitShadowHue,
                        splitHighlightHue = GradeK().splitHighlightHue,
                    )
                )
            }
        },
    )
    if (splitActive) {
        // The hue track: the engine's own hue-window sweep, so each track
        // position reads as the hue it selects (the TEMPERATURE_GRADIENT
        // precedent; muted pastels by the unit-average windows themselves).
        val hueTrack = remember { ColorWheelMath.hueTrackGradient() }
        GradeSlider(
            label = stringResource(R.string.editor_slider_split_shadow_hue),
            value = grade.splitShadowHue,
            valueRange = 0f..359f,
            step = SliderSteps.SPLIT_HUE_STEP_DEG,
            valueLabel = Format.formatHueDeg(grade.splitShadowHue.toInt()),
            onChange = { v ->
                onChange(grade.copy(splitShadowHue = SliderSteps.snapSplitHue(v)))
            },
            onDoubleTapReset = {
                onReset(SliderSteps.resetToDefault(SliderSteps.Axis.SPLIT_SHADOW_HUE, grade))
            },
            onDragActiveChange = onDragActiveChange,
            trackGradient = hueTrack,
        )
        GradeSlider(
            label = stringResource(R.string.editor_slider_split_highlight_hue),
            value = grade.splitHighlightHue,
            valueRange = 0f..359f,
            step = SliderSteps.SPLIT_HUE_STEP_DEG,
            valueLabel = Format.formatHueDeg(grade.splitHighlightHue.toInt()),
            onChange = { v ->
                onChange(grade.copy(splitHighlightHue = SliderSteps.snapSplitHue(v)))
            },
            onDoubleTapReset = {
                onReset(SliderSteps.resetToDefault(SliderSteps.Axis.SPLIT_HIGHLIGHT_HUE, grade))
            },
            onDragActiveChange = onDragActiveChange,
            trackGradient = hueTrack,
        )
    }
    // Balance: -100..100, positive widens the SHADOW side (the native
    // crossover m = 0.18 * 2^(balance/100) grows with balance — the
    // Lightroom convention; the slider label direction matches). Visible
    // even when the group is off: balance has no off state in the engine
    // (it only shapes the crossover when a hue is active) and hiding it
    // would hide where its reset lives.
    GradeSlider(
        label = stringResource(R.string.editor_slider_split_balance),
        value = grade.splitBalance,
        valueRange = -100f..100f,
        step = SliderSteps.SPLIT_BALANCE_STEP,
        valueLabel = Format.formatSigned(grade.splitBalance.toInt()),
        onChange = { v ->
            onChange(grade.copy(splitBalance = SliderSteps.snapSplitBalance(v)))
        },
        onDoubleTapReset = {
            onReset(SliderSteps.resetToDefault(SliderSteps.Axis.SPLIT_BALANCE, grade))
        },
        onDragActiveChange = onDragActiveChange,
    )
}

/** The wheel's three tonal bands (COL-13, stage 18): the pad's tabs. */
private enum class WheelBand { SHADOWS, MIDTONES, HIGHLIGHTS }

/**
 * One wheel band segmented-button entry (COL-13): label + the band the
 * pad edits when selected.
 */
private data class WheelBandOption(
    val labelRes: Int,
    val value: WheelBand,
)
