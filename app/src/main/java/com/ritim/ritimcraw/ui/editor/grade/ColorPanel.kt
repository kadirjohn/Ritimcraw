package com.ritim.ritimcraw.ui.editor.grade

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.LutInfo
import com.ritim.ritimcraw.export.CubeExportPlan
import com.ritim.ritimcraw.ui.components.CompactSegmentedRow
import com.ritim.ritimcraw.ui.editor.CompactSliderDefaults
import com.ritim.ritimcraw.ui.editor.CubeExportSection
import com.ritim.ritimcraw.ui.editor.EditorCategories
import com.ritim.ritimcraw.ui.editor.GradeSlider
import com.ritim.ritimcraw.ui.editor.LutInterpPresets
import com.ritim.ritimcraw.ui.editor.LutThumbPixels
import com.ritim.ritimcraw.ui.editor.NodesBody
import com.ritim.ritimcraw.ui.editor.SliderSteps
import com.ritim.ritimcraw.util.Format

/**
 * Color tab (2026-11-13 editor panel segmentation plan): three sub-tab
 * bodies — Balance (white balance: As Shot reset + Temperature / Tint +
 * Saturation, with the CFA-stage toggles in an advanced RAW / Source
 * section at the BOTTOM), Wheels (the color wheel + split tone section,
 * COL-13), Look (Tone Mapping + LUT, moved from the Detail tab). The
 * sub-tab ROW itself is NOT composed here: the screen supplies it through
 * EditorPanelSheet's pinnedContent slot (plan: "sub-tab row fixed at
 * panel top; only the selected body scrolls"), so this panel only renders
 * the SELECTED body. [subTab] is the screen's saved selection, already
 * sanitized through [EditorCategories.sanitizeColorSubTab] — the row and
 * the body can never disagree about which segment is open.
 *
 * Temperature and Tint landed here from the Light tab when Saturation
 * arrived (spec COL-12: white balance and saturation are the color
 * controls; the Light tab is tone).
 *
 * RAW-07/COL-09/RAW-04/RAW-06 semantics (unchanged by the regrouping):
 * - As Shot (reset action): tempK -> 5600, tint -> 0, asShot -> true. The
 *   manual values stay stored in tempK/tint whenever asShot is toggled off
 *   again, so nothing is ever lost.
 * - Temperature/Tint slider edits set asShot = false: touching a manual WB
 *   control means manual WB is what the user wants to see.
 * - Highlight Reconstruction and Keep Vignetting are M3 Switch rows (48dp
 *   touch targets, DESIGN.md Inputs): they toggle native develop stages, not
 *   tone — the Highlights TONE slider stays independent (stage 13 vs stage 3).
 *   The plan moves them OUT of the main flow into the RAW / Source section
 *   at the bottom of Balance: CFA is source-decode config, not a WB-family
 *   control. CFA-stage rows still show only when [showRawStageToggles] is
 *   true (MCRAW); encoded (Mi-Log MP4) clips decode YUV with no CFA stage,
 *   so they get the same Balance body without the section.
 * - The Wheels body shows only when [showColorTools] is true (MCRAW): the
 *   encoded path takes the same Grade but the bridge ignores the
 *   color-package fields there, so the wheel would be dead controls —
 *   the screen's visibleColorSubTabs keeps the Wheels tab itself out of
 *   the row on that path. The section's own contract (band tabs, disc
 *   colors = the stage-18 gain math, split hue on/off derived from
 *   hue -1) is documented on [ColorWheelSection].
 * - The Look body (Tone Mapping + LUT) is plain regrouping: the tonemap
 *   choice, AgX look, LUT selection and LUT Strength keep the exact
 *   semantics and settle paths they had in [DetailPanel] (COL-16/COL-07).
 *
 * Stateless (WP 5.4): the grade, the node chain, the output transform and
 * every edit route come from [state]; the tool gates are
 * [GradeEditorCapabilities.rawStageToggles] and
 * [GradeEditorCapabilities.colorTools]. The remaining parameters are the
 * owner's LUT library and .cube export services (not grade state).
 */
@Composable
fun ColorPanel(
    state: GradeEditorState,
    // The sanitized saved sub-tab: the pinned row ([ColorSubTabRow]) and
    // this body read the same value, so they can never disagree about
    // which segment is open.
    subTab: Int,
    modifier: Modifier = Modifier,
    // ---- Look body: LUT section (COL-07), moved from DetailPanel ----
    lutEntries: List<LutInfo> = emptyList(),
    lutImportError: String? = null,
    onImportLut: () -> Unit = {},
    onRemoveLut: (LutInfo) -> Unit = {},
    // "Edit interpretation" on a record row: arms the interpretation sheet
    // with that record (the screen owns the sheet; AppNav's bindInterp
    // runs on Confirm).
    onEditLut: (LutInfo) -> Unit = {},
    // ---- G5: the .cube export section's state + actions (ADDITIVE
    // parameters; the defaults keep the preview harness and any other
    // caller working) ----
    cubeExportGrid: com.ritim.ritimcraw.export.CubeExportPlan.Grid =
        com.ritim.ritimcraw.export.CubeExportPlan.Grid.entries[
            com.ritim.ritimcraw.export.CubeExportPlan.Grid.DEFAULT_ORDINAL
        ],
    cubeExportState: com.ritim.ritimcraw.export.CubeExportPlan.State =
        com.ritim.ritimcraw.export.CubeExportPlan.State.Idle,
    cubeClipName: String = "",
    onCubeGridSelect: (com.ritim.ritimcraw.export.CubeExportPlan.Grid) -> Unit = {},
    onCubeExport: () -> Unit = {},
    // ---- F-05: the live LUT thumbnail grid's pixels (the screen's render
    // cache keyed by cube id; null keeps the Node LUT page's radio rows) ----
    lutThumbState: Map<String?, LutThumbPixels>? = null,
    // ---- WP 6.6: the Film body (docs/FILM_PICKER.md): the screen's packs + the card frame source ----
    filmShelf: FilmPackShelf? = null,
    filmCards: FilmCardSource? = null,
    filmHint: String? = null,
) {
    // The panel's routes, bound once to the state (the body below reads
    // them exactly as it read its old parameters).
    val grade: GradeK = state.grade
    // The CFA-stage toggles (Highlight Reconstruction, Keep Vignetting)
    // exist only on the MCRAW path; encoded clips keep As Shot + every
    // slider.
    val showRawStageToggles: Boolean = state.capabilities.rawStageToggles
    // ---- Color wheel + split tone section (COL-13) ----
    // MCRAW only: the encoded path takes the same Grade but ignores the
    // color-package fields, so the section would be dead controls there.
    val showColorTools: Boolean = state.capabilities.colorTools
    // Slider frames: the gesture path (one drag = one undo step).
    val onChange: (GradeK) -> Unit = state::previewGrade
    val onDragActiveChange: (Boolean) -> Unit = state::setDragActive
    // RAW toggles (As Shot, the reconstruction/vignetting switches) are
    // not drags: discrete steps, settled immediately at the full tier.
    val onToggleChange: (GradeK) -> Unit = state::commitGrade
    // Double-tap resets ride their own route (feature N7): discrete undo
    // steps, never coalesced into the slider gestures (see LightPanel).
    val onReset: (GradeK) -> Unit = state::resetGrade
    // LUT selection and the tonemap/AgX choices are grade edits on the
    // DISCRETE settle path (immediate full tier, their own undo step) —
    // the exact routes they had in DetailPanel.
    val onLutSelect: (GradeK) -> Unit = state::commitGrade
    val onTonemapChange: (GradeK) -> Unit = state::commitGrade
    // ---- Nodes body (F1-8a) + Output card (F1-8d) ----
    val nodes: List<com.ritim.ritimcraw.data.grade2.GradeNodeV2> = state.nodes
    val selectedNode: Int = state.selectedNode
    val onSelectNode: (Int) -> Unit = state::selectNode
    val onNodesChange: (List<com.ritim.ritimcraw.data.grade2.GradeNodeV2>) -> Unit = state::editNodes
    val output: com.ritim.ritimcraw.data.grade2.OutputTransformV2 = state.output
    val onOutputChange: (com.ritim.ritimcraw.data.grade2.OutputTransformV2) -> Unit = state::editOutput
    when (subTab) {
        // Balance: the WB family (plan: "Balance: WB, temp, tint,
        // saturation") plus the advanced RAW / Source section at the
        // bottom (plan: CFA is source-decode config, not a WB-family
        // control — moved out of the main flow).
        EditorCategories.COLOR_BALANCE -> ColorBalanceBody(
            grade = grade,
            showRawStageToggles = showRawStageToggles,
            onChange = onChange,
            onDragActiveChange = onDragActiveChange,
            onToggleChange = onToggleChange,
            onReset = onReset,
            modifier = modifier,
        )
        // Wheels: the wheel + split tone section as its own body. The
        // gate is double-armed (the row hides the tab on the encoded
        // path AND the body guards) — the guard keeps the panel honest
        // even if a stale saved sub-tab ever reached it unsanitized.
        EditorCategories.COLOR_WHEELS -> if (showColorTools) {
            Column(
                modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ColorWheelSection(
                    grade = grade,
                    onChange = onChange,
                    onDragActiveChange = onDragActiveChange,
                    onToggleChange = onToggleChange,
                    onReset = onReset,
                )
            }
        }
        // Look: Tone Mapping (+ AgX Look) and the LUT section as two
        // SEPARATE sections (plan) — both moved from DetailPanel with
        // semantics untouched.
        EditorCategories.COLOR_NODES -> NodesBody(
            nodes = nodes,
            output = output,
            selected = selectedNode,
            onSelect = onSelectNode,
            onNodesChange = onNodesChange,
            onOutputChange = onOutputChange,
            onDragActiveChange = onDragActiveChange,
            lutEntries = lutEntries,
            lutImportError = lutImportError,
            onImportLut = onImportLut,
            lutThumbs = lutThumbState,
            modifier = modifier,
        )
        EditorCategories.COLOR_FILM -> FilmPanel(
            state = state,
            shelf = filmShelf,
            cards = filmCards,
            hint = filmHint,
            modifier = modifier,
        )
        EditorCategories.COLOR_LOOK -> ColorLookBody(
            grade = grade,
            onChange = onChange,
            onDragActiveChange = onDragActiveChange,
            onTonemapChange = onTonemapChange,
            onReset = onReset,
            lutEntries = lutEntries,
            lutImportError = lutImportError,
            onImportLut = onImportLut,
            onRemoveLut = onRemoveLut,
            onEditLut = onEditLut,
            onLutSelect = onLutSelect,
            // G5: the .cube export section's state + actions (ADDITIVE —
            // the section renders after the LUT section, the tab's own
            // bottom-append rhythm; no existing row moved).
            cubeExportGrid = cubeExportGrid,
            cubeExportState = cubeExportState,
            clipName = cubeClipName,
            onCubeGridSelect = onCubeGridSelect,
            onCubeExport = onCubeExport,
            modifier = modifier,
        )
    }
}

/**
 * The Balance sub-tab body (2026-11-13 segmentation plan): the WB family —
 * As Shot reset + Temperature / Tint + Saturation — with the CFA-stage
 * toggles demoted to an advanced RAW / Source section at the BOTTOM (plan:
 * CFA is source-decode config, not a WB-family control). The section header
 * separates them from the WB controls so the main flow reads as one family.
 */
@Composable
private fun ColorBalanceBody(
    grade: GradeK,
    showRawStageToggles: Boolean,
    onChange: (GradeK) -> Unit,
    onDragActiveChange: (Boolean) -> Unit = {},
    onToggleChange: (GradeK) -> Unit = {},
    onReset: (GradeK) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // No header text: the Temperature GradeSlider directly below
            // already carries the "Temperature" label.
            FilledTonalButton(
                onClick = {
                    // As Shot: back to the camera's recorded WB. The manual
                    // sliders go neutral and the WB source flips to as-shot;
                    // the recorded WB travels in the metadata (the native
                    // pipeline divides by asShotNeutral), so neutral manual
                    // values + asShot = true IS the camera's white balance.
                    onToggleChange(
                        grade.copy(tempK = GradeK().tempK, tint = GradeK().tint, asShot = true)
                    )
                },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                modifier = Modifier.heightIn(min = 36.dp),
            ) {
                Text(stringResource(R.string.editor_as_shot))
            }
        }
        GradeSlider(
            label = stringResource(R.string.editor_slider_temperature),
            value = grade.tempK,
            valueRange = 2000f..50000f,
            step = SliderSteps.TEMP_STEP_K,
            valueLabel = Format.formatKelvin(grade.tempK.toInt()),
            onChange = { v ->
                // Manual temperature edit: manual WB wins (RAW-07).
                onChange(
                    grade.copy(
                        tempK = SliderSteps.snapTemperature(v),
                        asShot = false,
                    )
                )
            },
            onDoubleTapReset = {
                onReset(SliderSteps.resetToDefault(SliderSteps.Axis.TEMPERATURE, grade))
            },
            onDragActiveChange = onDragActiveChange,
            trackGradient = CompactSliderDefaults.TEMPERATURE_GRADIENT,
        )
        GradeSlider(
            label = stringResource(R.string.editor_slider_tint),
            value = grade.tint,
            valueRange = -100f..100f,
            step = SliderSteps.UNIT_STEP,
            valueLabel = Format.formatSigned(grade.tint.toInt()),
            onChange = { v ->
                // Manual tint edit: manual WB wins (RAW-07).
                onChange(
                    grade.copy(
                        tint = SliderSteps.snapTint(v),
                        asShot = false,
                    )
                )
            },
            onDoubleTapReset = {
                onReset(SliderSteps.resetToDefault(SliderSteps.Axis.TINT, grade))
            },
            onDragActiveChange = onDragActiveChange,
            trackGradient = CompactSliderDefaults.TINT_GRADIENT,
        )
        GradeSlider(
            label = stringResource(R.string.editor_slider_saturation),
            value = grade.saturation,
            valueRange = -100f..100f,
            step = SliderSteps.UNIT_STEP,
            valueLabel = Format.formatSigned(grade.saturation.toInt()),
            onChange = { v -> onChange(grade.copy(saturation = SliderSteps.snapSaturation(v))) },
            onDoubleTapReset = {
                onReset(SliderSteps.resetToDefault(SliderSteps.Axis.SATURATION, grade))
            },
            onDragActiveChange = onDragActiveChange,
            trackGradient = CompactSliderDefaults.SATURATION_GRADIENT,
        )
        // ---- Advanced RAW / Source section (segmentation plan) ----
        // The CFA-stage toggles demoted out of the main flow (plan: CFA
        // is source-decode config, not a WB-family control), kept at the
        // BOTTOM of Balance under their own header so they stay findable
        // without leading the color work. MCRAW only (encoded clips
        // decode YUV — there is no CFA stage to reconstruct or vignette;
        // the decision is pure and JVM-tested).
        if (showRawStageToggles) {
            Text(
                stringResource(R.string.editor_color_raw_source),
                style = MaterialTheme.typography.labelLarge,
            )
            RawToggleRow(
                label = stringResource(R.string.editor_highlight_reconstruction),
                checked = grade.highlightReconstruction,
                onCheckedChange = { checked ->
                    onToggleChange(grade.copy(highlightReconstruction = checked))
                },
            )
            RawToggleRow(
                label = stringResource(R.string.editor_keep_vignetting),
                checked = grade.keepVignetting,
                onCheckedChange = { checked ->
                    onToggleChange(grade.copy(keepVignetting = checked))
                },
            )
        }
    }
}

/**
 * The Look sub-tab body (2026-11-13 segmentation plan): Tone Mapping and
 * the LUT as two SEPARATE sections, moved from [DetailPanel] with their
 * semantics and settle paths untouched (COL-16/COL-07). The tonemap
 * choice and the LUT selection are DISCRETE edits (immediate full-tier
 * settle, their own undo steps); LUT Strength is a drag like every other
 * slider.
 */
@Composable
private fun ColorLookBody(
    grade: GradeK,
    onChange: (GradeK) -> Unit,
    onDragActiveChange: (Boolean) -> Unit = {},
    onTonemapChange: (GradeK) -> Unit = {},
    onReset: (GradeK) -> Unit = {},
    lutEntries: List<LutInfo> = emptyList(),
    lutImportError: String? = null,
    onImportLut: () -> Unit = {},
    onRemoveLut: (LutInfo) -> Unit = {},
    onEditLut: (LutInfo) -> Unit = {},
    onLutSelect: (GradeK) -> Unit = {},
    // ---- G5: the .cube export section (ADDITIVE parameters; the defaults
    // keep any other caller — the preview test harness — working) ----
    cubeExportGrid: com.ritim.ritimcraw.export.CubeExportPlan.Grid =
        com.ritim.ritimcraw.export.CubeExportPlan.Grid.entries[
            com.ritim.ritimcraw.export.CubeExportPlan.Grid.DEFAULT_ORDINAL,
        ],
    cubeExportState: com.ritim.ritimcraw.export.CubeExportPlan.State =
        com.ritim.ritimcraw.export.CubeExportPlan.State.Idle,
    clipName: String = "",
    onCubeGridSelect: (com.ritim.ritimcraw.export.CubeExportPlan.Grid) -> Unit = {},
    onCubeExport: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // ---- Tone Mapping section (moved from DetailPanel) ----
        // Tonemapping: one row, one choice (Off / ACES / AgX). The label
        // row mirrors the slider rows so the sections read as one panel.
        Text(
            stringResource(R.string.editor_tonemapping),
            style = MaterialTheme.typography.labelLarge,
        )
        CompactSegmentedRow(Modifier.fillMaxWidth()) {
            val options = listOf(
                TonemapOption(R.string.editor_tonemap_off, 0),
                TonemapOption(R.string.editor_tonemap_aces, 1),
                TonemapOption(R.string.editor_tonemap_agx, 2),
            )
            options.forEachIndexed { index, option ->
                Segment(
                    // The AgX tab (2) is selected for ANY AgX look (2-5);
                    // re-tapping it keeps the chosen variant instead of
                    // snapping back to Punchy.
                    selected = if (option.value >= 2) grade.tonemap >= 2
                               else grade.tonemap == option.value,
                    onClick = {
                        val value = if (option.value >= 2 && grade.tonemap >= 2) grade.tonemap
                                    else option.value
                        if (value != grade.tonemap)
                            onTonemapChange(grade.copy(tonemap = value))
                    },
                    label = stringResource(option.labelRes),
                )
            }
        }
        // AgX look (COL-16 follow-up): a second row ONLY while AgX is
        // active — Punchy (2) / Golden (3) / Greyscale (4) / Base (5), the
        // rawedit::Grade Ints from the core look table. Same discrete
        // settle path as the row above (not a drag). Look names stay
        // untranslated everywhere: they are the upstream AgX look names,
        // like ACES/AgX themselves.
        if (grade.tonemap >= 2) {
            Text(
                stringResource(R.string.editor_tonemap_agx_look),
                style = MaterialTheme.typography.labelLarge,
            )
            CompactSegmentedRow(Modifier.fillMaxWidth()) {
                val looks = listOf(
                    TonemapOption(R.string.editor_tonemap_agx_punchy, 2),
                    TonemapOption(R.string.editor_tonemap_agx_golden, 3),
                    TonemapOption(R.string.editor_tonemap_agx_greyscale, 4),
                    TonemapOption(R.string.editor_tonemap_agx_base, 5),
                )
                looks.forEachIndexed { index, option ->
                    Segment(
                        selected = grade.tonemap == option.value,
                        onClick = {
                            onTonemapChange(grade.copy(tonemap = option.value))
                        },
                        label = stringResource(option.labelRes),
                    )
                }
            }
        }
        // ---- LUT section (COL-07, moved from DetailPanel) ----
        // One choice row per cube plus None: the grade stores the id, the
        // store resolves the path at render time, so a removed cube degrades
        // to no-LUT (pathFor returns null) instead of breaking the render.
        Text(
            stringResource(R.string.editor_lut),
            style = MaterialTheme.typography.labelLarge,
        )
        if (lutEntries.isEmpty()) {
            // No cubes yet: one hint line instead of a bare None row.
            Text(
                stringResource(R.string.editor_lut_none),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            // None row first: deselecting is the removal of the selection
            // (lutId AND lutInterp = null), not a grade reset — Strength
            // keeps its value so re-selecting a cube restores the blend
            // the user set. A null lutInterp is the legacy selection: the
            // grade takes the byte-identical stage-24 path and persists
            // WITHOUT the lutInterp key.
            LutRow(
                label = stringResource(R.string.editor_lut_none),
                selected = grade.lutId == null,
                onClick = {
                    onLutSelect(grade.copy(lutId = null, lutInterp = null))
                },
            )
            lutEntries.forEach { lut ->
                LutRow(
                    label = lut.name,
                    // The record row's input -> output summary (owner
                    // request 2026-11-13): technical color-science
                    // names, never localized — the same convention as
                    // the AgX look names.
                    summary = LutInterpPresets.summaryOf(lut.interp),
                    selected = grade.lutId == lut.id,
                    onClick = {
                        // The grade carries the interpretation BY VALUE
                        // (null for a legacy record = the stage-24 path).
                        onLutSelect(
                            grade.copy(
                                lutId = lut.id,
                                lutInterp = LutInterpPresets.gradeInterpOf(lut),
                            )
                        )
                    },
                    onRemove = { onRemoveLut(lut) },
                    onEdit = { onEditLut(lut) },
                )
            }
        }
        // Import: tonal button (secondary action, DESIGN.md), full-width so
        // the row reads as part of the section, not a floating chip.
        FilledTonalButton(
            onClick = onImportLut,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.editor_lut_import))
        }
        // Import failure lands here — local to the section, never in the
        // preview's error surface (lutImportError is its own state).
        if (lutImportError != null) {
            Text(
                lutImportError ?: "",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        // Strength only under a selected cube (COL-07: "Seçim ve Strength
        // ayrı kaydedilsin" — the two controls, one visible at a time the
        // selection makes it meaningful). Percent 0..100, whole steps, the
        // GradeK default 100 = full LUT.
        if (grade.lutId != null) {
            GradeSlider(
                label = stringResource(R.string.editor_lut_strength),
                value = grade.lutStrength,
                valueRange = 0f..100f,
                step = SliderSteps.UNIT_STEP,
                valueLabel = Format.formatPercent(grade.lutStrength.toInt()),
                onChange = { v ->
                    onChange(grade.copy(lutStrength = SliderSteps.snapLutStrength(v)))
                },
                onDoubleTapReset = {
                    onReset(SliderSteps.resetToDefault(SliderSteps.Axis.LUT_STRENGTH, grade))
                },
                onDragActiveChange = onDragActiveChange,
            )
        }
        // ---- G5: the .cube LUT export section (ADDITIVE; the tab's
        // bottom-append rhythm — after the LUT section, nothing above it
        // moved). The section carries the honest contract lines: the
        // input space (linear Rec.709), the size estimate, and what the
        // bake carries vs. what it cannot (denoise/sharpen/geometry).
        CubeExportSection(
            grid = cubeExportGrid,
            state = cubeExportState,
            clipName = clipName,
            onSave = onCubeExport,
            onGridSelect = onCubeGridSelect,
        )
    }
}

/**
 * The Color tab's pinned sub-tab row (2026-11-13 editor panel segmentation
 * plan): a text-first M3 [SecondaryTabRow] — Balance / Wheels / Look —
 * composed through EditorPanelSheet's pinnedContent slot, so it stays at
 * the panel top while the selected body scrolls under it (plan: "sub-tab
 * row fixed at panel top; only the selected body scrolls vertically").
 *
 * [subTab] is the screen's saved selection, SANITIZED against the gate
 * before the call: the row's selected index is a member of the composed
 * list by construction ([EditorCategories.visibleColorSubTabs] drops
 * Wheels on the encoded path), so the row, the body and the saved state
 * can never disagree. A tap writes the choice back through
 * [onSubTabChange] — UI-only state, never a grade edit.
 *
 * Text-only M3 [Tab]s (plan: "text-first labels") are 48dp tall — the
 * DESIGN.md touch-target floor holds without extra padding. The row keeps
 * SecondaryTabRow's stock colors: the secondary token container reads as
 * part of the sheet's surface, and the 3dp primary underline marks the
 * open segment.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ColorSubTabRow(
    subTab: Int,
    showColorTools: Boolean,
    onSubTabChange: (Int) -> Unit,
    /** WP 6.6: the owner's sub-tab list (the timeline project scope: Nodes + Film); default = the library's. */
    visible: List<Int> = EditorCategories.visibleColorSubTabs(showColorTools),
) {
    SecondaryTabRow(
        selectedTabIndex = visible.indexOf(subTab),
    ) {
        visible.forEach { candidate ->
            val labelRes = when (candidate) {
                EditorCategories.COLOR_BALANCE -> R.string.editor_color_subtab_balance
                EditorCategories.COLOR_WHEELS -> R.string.editor_color_subtab_wheels
                EditorCategories.COLOR_NODES -> R.string.editor_color_subtab_nodes
                EditorCategories.COLOR_FILM -> R.string.editor_color_subtab_film
                else -> R.string.editor_color_subtab_look
            }
            Tab(
                selected = candidate == subTab,
                onClick = { onSubTabChange(candidate) },
                text = { Text(stringResource(labelRes)) },
            )
        }
    }
}

/** One tonemapping segmented-button entry: label + rawedit::Grade value. */
private data class TonemapOption(
    val labelRes: Int,
    val value: Int,
)

/**
 * One LUT choice row (COL-07): radio semantics — the whole row is one
 * selectable control at the 48dp minimum (DESIGN.md Inputs), the radio
 * glyph mirrors selection, and a cube row additionally carries a Remove
 * text action (library operation, distinct from deselecting).
 */
@Composable
private fun LutRow(
    label: String,
    summary: String? = null,
    selected: Boolean,
    onClick: () -> Unit,
    onRemove: (() -> Unit)? = null,
    onEdit: (() -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onClick,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.weight(1f)) {
            Text(
                label,
                style = MaterialTheme.typography.labelLarge,
            )
            if (summary != null) {
                // The record's input -> output summary: bodySmall on the
                // variant color so it reads as the row's caption, not a
                // second choice.
                Text(
                    summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        if (onEdit != null) {
            TextButton(
                onClick = onEdit,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                modifier = Modifier.heightIn(min = 36.dp),
            ) {
                Text(stringResource(R.string.editor_lut_edit_interp))
            }
        }
        if (onRemove != null) {
            TextButton(
                onClick = onRemove,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                modifier = Modifier.heightIn(min = 36.dp),
            ) {
                Text(stringResource(R.string.editor_lut_remove))
            }
        }
        // Keep the row's text off the screen edge (the sheet's radio-row
        // convention).
        Spacer(Modifier.width(8.dp))
    }
}
