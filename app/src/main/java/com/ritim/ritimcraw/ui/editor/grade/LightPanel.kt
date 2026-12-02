package com.ritim.ritimcraw.ui.editor.grade

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.ui.editor.GradeSlider
import com.ritim.ritimcraw.ui.editor.SliderSteps
import com.ritim.ritimcraw.util.Format

/**
 * Light tab: Exposure / Highlights / tone controls (DESIGN.md Editor).
 *
 * Stateless (WP 5.4): everything it reads and writes goes through
 * [state]. The double-tap resets ride [GradeEditorState.resetGrade]
 * SEPARATELY from the slider path [GradeEditorState.previewGrade]
 * (feature N7): a reset is a discrete grade edit — its own undo step,
 * never coalesced into the surrounding slider gestures — while the
 * slider path carries drag frames and tap-to-position jumps (one
 * gesture = one undo step, closed by [GradeEditorState.setDragActive]).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LightPanel(
    state: GradeEditorState,
    modifier: Modifier = Modifier,
) {
    // The panel's routes, bound once to the state (the body below reads
    // them exactly as it read its old parameters).
    val grade: GradeK = state.grade
    val onChange: (GradeK) -> Unit = state::previewGrade
    val onDragActiveChange: (Boolean) -> Unit = state::setDragActive
    val onReset: (GradeK) -> Unit = state::resetGrade
    // The Recovery button (MCRAW sources only: EditorPreviewLogic.showRawStageToggles).
    val showRecovery: Boolean = state.capabilities.rawStageToggles
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        GradeSlider(
            label = stringResource(R.string.editor_slider_exposure),
            value = grade.exposureEv,
            valueRange = -5f..5f,
            step = SliderSteps.EXPOSURE_STEP,
            valueLabel = Format.formatEv(grade.exposureEv),
            onChange = { v -> onChange(grade.copy(exposureEv = SliderSteps.snapExposure(v))) },
            onDoubleTapReset = {
                onReset(SliderSteps.resetToDefault(SliderSteps.Axis.EXPOSURE, grade))
            },
            onDragActiveChange = onDragActiveChange,
        )
        // The Highlights control. On MCRAW sources the Recovery toggle sits at the end of THIS row (a
        // 48dp icon toggle beside the slider's value readout), so it belongs to the Highlights control
        // and adds no height between sliders. Elsewhere the slider is exactly what it was.
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                GradeSlider(
                    label = stringResource(R.string.editor_slider_highlights),
                    value = grade.highlights,
                    valueRange = -100f..100f,
                    step = SliderSteps.UNIT_STEP,
                    valueLabel = Format.formatSigned(grade.highlights.toInt()),
                    onChange = { v -> onChange(grade.copy(highlights = SliderSteps.snapHighlights(v))) },
                    onDoubleTapReset = {
                        onReset(SliderSteps.resetToDefault(SliderSteps.Axis.HIGHLIGHTS, grade))
                    },
                    onDragActiveChange = onDragActiveChange,
                )
            }
            if (showRecovery) {
                // Highlight Recovery: toggles ONLY GradeK.highlightRecovery, as one discrete undo step (the
                // onReset route); it never touches the Highlights slider, and the second press only switches
                // it off.
                val on = grade.highlightRecovery
                val label = stringResource(R.string.editor_highlight_recovery)
                val desc = stringResource(R.string.editor_highlight_recovery_desc)
                TooltipBox(
                    positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
                    tooltip = { PlainTooltip { Text(label) } },
                    state = rememberTooltipState(),
                ) {
                    IconToggleButton(
                        checked = on,
                        onCheckedChange = { onReset(grade.copy(highlightRecovery = it)) },
                        modifier = Modifier
                            .size(48.dp)
                            .semantics { contentDescription = desc },
                        colors = IconButtonDefaults.iconToggleButtonColors(
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            checkedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                            checkedContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_highlight_recovery),
                            contentDescription = null,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
        }
        GradeSlider(
            label = stringResource(R.string.editor_slider_black_point),
            value = grade.blackPoint,
            valueRange = -100f..100f,
            step = SliderSteps.UNIT_STEP,
            valueLabel = Format.formatSigned(grade.blackPoint.toInt()),
            onChange = { v -> onChange(grade.copy(blackPoint = SliderSteps.snapBlackPoint(v))) },
            onDoubleTapReset = {
                onReset(SliderSteps.resetToDefault(SliderSteps.Axis.BLACK_POINT, grade))
            },
            onDragActiveChange = onDragActiveChange,
        )
        GradeSlider(
            label = stringResource(R.string.editor_slider_white_point),
            value = grade.whitePoint,
            valueRange = -100f..100f,
            step = SliderSteps.UNIT_STEP,
            valueLabel = Format.formatSigned(grade.whitePoint.toInt()),
            onChange = { v -> onChange(grade.copy(whitePoint = SliderSteps.snapWhitePoint(v))) },
            onDoubleTapReset = {
                onReset(SliderSteps.resetToDefault(SliderSteps.Axis.WHITE_POINT, grade))
            },
            onDragActiveChange = onDragActiveChange,
        )
        GradeSlider(
            label = stringResource(R.string.editor_slider_shadows),
            value = grade.shadows,
            valueRange = -100f..100f,
            step = SliderSteps.UNIT_STEP,
            valueLabel = Format.formatSigned(grade.shadows.toInt()),
            onChange = { v -> onChange(grade.copy(shadows = SliderSteps.snapShadows(v))) },
            onDoubleTapReset = {
                onReset(SliderSteps.resetToDefault(SliderSteps.Axis.SHADOWS, grade))
            },
            onDragActiveChange = onDragActiveChange,
        )
        GradeSlider(
            label = stringResource(R.string.editor_slider_midtones),
            value = grade.midtones,
            valueRange = -100f..100f,
            step = SliderSteps.UNIT_STEP,
            valueLabel = Format.formatSigned(grade.midtones.toInt()),
            onChange = { v -> onChange(grade.copy(midtones = SliderSteps.snapMidtones(v))) },
            onDoubleTapReset = {
                onReset(SliderSteps.resetToDefault(SliderSteps.Axis.MIDTONES, grade))
            },
            onDragActiveChange = onDragActiveChange,
        )
        GradeSlider(
            label = stringResource(R.string.editor_slider_contrast),
            value = grade.contrast,
            valueRange = -100f..100f,
            step = SliderSteps.UNIT_STEP,
            valueLabel = Format.formatSigned(grade.contrast.toInt()),
            onChange = { v -> onChange(grade.copy(contrast = SliderSteps.snapContrast(v))) },
            onDoubleTapReset = {
                onReset(SliderSteps.resetToDefault(SliderSteps.Axis.CONTRAST, grade))
            },
            onDragActiveChange = onDragActiveChange,
        )
    }
}
