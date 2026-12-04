package com.ritim.ritimcraw.ui.editor.grade

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.ui.editor.GradeSlider
import com.ritim.ritimcraw.ui.editor.SliderSteps
import com.ritim.ritimcraw.util.Format

/**
 * Detail tab (COL-15/COL-16) under the plan's two section headers
 * (2026-11-13 editor panel segmentation plan: "NO sub-tabs yet — two
 * section headers"): Noise Reduction over the denoise family — Noise
 * Reduction and Chroma Denoise (DN-01..08 spatial denoise, percent
 * 0..100, 0 = the stage skipped — the old look) plus the Temporal NR
 * group (DN-05..DN-09, same header: temporal is the third denoise
 * control) — and Texture over Sharpness (edge sharpness, unsharp radius
 * 1.5) and Detail (fine-texture contrast, unsharp radius 0.75). The
 * denoise pair leads because native stages 7/8 run BEFORE
 * sharpness/detail (21/22): sliders read in pipeline order, and
 * denoising first is also what makes the sharpeners amplify signal,
 * not noise. All four spatial controls run on BOTH clip kinds: the
 * native develop pipeline and developEncoded share the same stages, so
 * encoded (Mi-Log MP4) clips get the same Detail tab with nothing
 * hidden.
 *
 * Temporal NR: an M3 Switch row plus a 0..100 Strength slider, shown
 * only when [showTemporalNr] is true (MCRAW). The temporal stage merges
 * the neighboring CFA frames into the center frame before develop,
 * motion-compensated and confidence-weighted; the toggle settles at
 * the full tier immediately (not a drag), the strength slider is a drag
 * like every other slider. Encoded (Mi-Log MP4) clips never see the
 * group — the bridge takes-and-ignores the temporal fields on that
 * path.
 *
 * The 2026-11-13 plan moved the Tonemapping choice, the AgX look row
 * and the LUT section to the Color tab's Look sub-tab
 * ([ColorLookBody]) and the stabilization + crop groups to the Frame
 * tab's sub-tabs ([FramePanel]) — semantics unchanged in both homes.
 * This tab grows sub-tabs only when temporal NR controls grow (plan).
 *
 * Stateless (WP 5.4): reads and writes through [state]; the temporal
 * group's gate is [GradeEditorCapabilities.temporalNr].
 */
@Composable
fun DetailPanel(
    state: GradeEditorState,
    modifier: Modifier = Modifier,
) {
    val grade: GradeK = state.grade
    // Temporal NR merges neighboring CFA frames, so the group shows only on
    // MCRAW clips (the encoded path takes-and-ignores the temporal fields).
    val showTemporalNr: Boolean = state.capabilities.temporalNr
    val onChange: (GradeK) -> Unit = state::previewGrade
    val onDragActiveChange: (Boolean) -> Unit = state::setDragActive
    // The Temporal NR switch is not a drag: a discrete step, settled
    // immediately at the full tier.
    val onToggleChange: (GradeK) -> Unit = state::commitGrade
    // Double-tap resets ride their own route (feature N7): discrete undo
    // steps, never coalesced into the slider gestures (see LightPanel).
    val onReset: (GradeK) -> Unit = state::resetGrade
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // The plan's first section header: the denoise family (spatial
        // pair + temporal group) under one label, so the tab reads as two
        // families instead of one flat slider list.
        Text(
            stringResource(R.string.editor_detail_section_noise_reduction),
            style = MaterialTheme.typography.labelLarge,
        )
        // DN-01..08: both denoise controls first, in native pipeline order
        // (stage 7 chroma, stage 8 luma — before sharpness/detail 21/22).
        // Percent 0..100 like LUT Strength, whole steps, default 0 = the
        // stage skipped (bit-identical to the pre-DN look).
        GradeSlider(
            label = stringResource(R.string.editor_slider_noise_reduction),
            value = grade.noiseReduction,
            valueRange = 0f..100f,
            step = SliderSteps.UNIT_STEP,
            valueLabel = Format.formatPercent(grade.noiseReduction.toInt()),
            onChange = { v ->
                onChange(grade.copy(noiseReduction = SliderSteps.snapNoiseReduction(v)))
            },
            onDoubleTapReset = {
                onReset(SliderSteps.resetToDefault(SliderSteps.Axis.NOISE_REDUCTION, grade))
            },
            onDragActiveChange = onDragActiveChange,
        )
        GradeSlider(
            label = stringResource(R.string.editor_slider_chroma_denoise),
            value = grade.chromaDenoise,
            valueRange = 0f..100f,
            step = SliderSteps.UNIT_STEP,
            valueLabel = Format.formatPercent(grade.chromaDenoise.toInt()),
            onChange = { v ->
                onChange(grade.copy(chromaDenoise = SliderSteps.snapChromaDenoise(v)))
            },
            onDoubleTapReset = {
                onReset(SliderSteps.resetToDefault(SliderSteps.Axis.CHROMA_DENOISE, grade))
            },
            onDragActiveChange = onDragActiveChange,
        )
        // Glitter suppression (opt-in, default off): ONE compact toggle next to chroma NR. Toggles ONLY
        // GradeK.glitterSuppress as one discrete undo step (the onReset route, like Highlight Recovery).
        run {
            val on = grade.glitterSuppress
            val desc = stringResource(R.string.editor_glitter_suppress_desc)
            val content: @Composable RowScope.() -> Unit = {
                Icon(
                    painter = painterResource(R.drawable.ic_glitter_suppress),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.editor_glitter_suppress))
            }
            val buttonModifier = Modifier
                .heightIn(min = 48.dp)
                .semantics {
                    contentDescription = desc
                    stateDescription = if (on) "on" else "off"
                }
            val toggle = { onReset(grade.copy(glitterSuppress = !grade.glitterSuppress)) }
            if (on) {
                FilledTonalButton(onClick = toggle, modifier = buttonModifier, content = content)
            } else {
                OutlinedButton(onClick = toggle, modifier = buttonModifier, content = content)
            }
        }
        // Temporal NR: MCRAW only, and part of the Noise Reduction family
        // (the plan's first header groups it with the spatial pair — it is
        // the third denoise control). The switch settles immediately at the
        // full tier ([onToggleChange]); the strength slider below it is a
        // drag like every other slider ([onChange] + [onDragActiveChange]).
        if (showTemporalNr) {
            RawToggleRow(
                label = stringResource(R.string.editor_temporal_nr),
                checked = grade.temporalNr,
                onCheckedChange = { checked ->
                    // First enable seeds the midpoint strength: the stage is
                    // a no-op at 0, so a toggle that visibly changes nothing
                    // would read as broken. A remembered strength (the user
                    // dialed one earlier, then switched off) survives the
                    // off/on cycle untouched.
                    onToggleChange(
                        grade.copy(
                            temporalNr = checked,
                            temporalStrength = if (checked && grade.temporalStrength <= 0f) {
                                SliderSteps.TEMPORAL_STRENGTH_DEFAULT
                            } else {
                                grade.temporalStrength
                            },
                        )
                    )
                },
            )
            // The strength slider only makes sense while the stage is on;
            // hiding it keeps the off state visually final (and the grade
            // keeps its strength value for when the user re-enables).
            if (grade.temporalNr) {
                GradeSlider(
                    label = stringResource(R.string.editor_slider_temporal_strength),
                    value = grade.temporalStrength,
                    valueRange = 0f..100f,
                    step = SliderSteps.UNIT_STEP,
                    valueLabel = Format.formatUnsigned(grade.temporalStrength.toInt()),
                    onChange = { v ->
                        onChange(grade.copy(temporalStrength = SliderSteps.snapTemporalStrength(v)))
                    },
                    onDoubleTapReset = {
                        onReset(SliderSteps.resetToDefault(SliderSteps.Axis.TEMPORAL_STRENGTH, grade))
                    },
                    onDragActiveChange = onDragActiveChange,
                )
            }
        }
        // The plan's second section header: the sharpeners. The temporal
        // group above stays under Noise Reduction — it is the third
        // denoise control, not a texture control.
        Text(
            stringResource(R.string.editor_detail_section_texture),
            style = MaterialTheme.typography.labelLarge,
        )
        GradeSlider(
            label = stringResource(R.string.editor_slider_sharpness),
            value = grade.sharpness,
            valueRange = -100f..100f,
            step = SliderSteps.UNIT_STEP,
            valueLabel = Format.formatSigned(grade.sharpness.toInt()),
            onChange = { v -> onChange(grade.copy(sharpness = SliderSteps.snapSharpness(v))) },
            onDoubleTapReset = {
                onReset(SliderSteps.resetToDefault(SliderSteps.Axis.SHARPNESS, grade))
            },
            onDragActiveChange = onDragActiveChange,
        )
        GradeSlider(
            label = stringResource(R.string.editor_slider_detail),
            value = grade.detail,
            valueRange = -100f..100f,
            step = SliderSteps.UNIT_STEP,
            valueLabel = Format.formatSigned(grade.detail.toInt()),
            onChange = { v -> onChange(grade.copy(detail = SliderSteps.snapDetail(v))) },
            onDoubleTapReset = {
                onReset(SliderSteps.resetToDefault(SliderSteps.Axis.DETAIL, grade))
            },
            onDragActiveChange = onDragActiveChange,
        )
    }
}
