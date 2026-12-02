package com.ritim.ritimcraw.ui.editor.grade

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.CropState
import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.engine.SourcePath
import com.ritim.ritimcraw.engine.StabilizationGate
import com.ritim.ritimcraw.ui.components.CompactSegmentedRow
import com.ritim.ritimcraw.ui.editor.EditorCategories
import com.ritim.ritimcraw.ui.editor.EditorPreviewLogic
import com.ritim.ritimcraw.ui.editor.GradeSlider
import com.ritim.ritimcraw.ui.editor.GyroSyncStatus
import com.ritim.ritimcraw.ui.editor.SliderSteps
import com.ritim.ritimcraw.ui.editor.StabZoomVerdict
import com.ritim.ritimcraw.ui.editor.StabilizeImageEngineBody
import com.ritim.ritimcraw.ui.editor.StabilizeTabState
import com.ritim.ritimcraw.util.Format

/**
 * The Frame tab's body (2026-11-13 editor panel segmentation plan): the
 * crop/straighten and stabilization groups moved here from
 * [DetailPanel] — frame controls, not detail controls — behind the
 * tab's Crop | Stabilize sub-tabs ([FrameSubTabRow], pinned by the
 * screen). Semantics are UNCHANGED from their DetailPanel home: the
 * same GradeK fields, the same pure SliderSteps/CropState math, the
 * same settle routes (sliders drag through [onChange] +
 * [onDragActiveChange]; the toggle, the mode choice, the aspect choice
 * and the group resets are discrete edits through [onToggleChange] /
 * [onCropEdit]; double-tap resets ride [onReset] — a no-op on this tab
 * in the library editor, see the binding below).
 *
 * The Stabilize gate is double-armed exactly like the Color row's
 * Wheels: the row drops the tab on the encoded path
 * ([EditorCategories.visibleFrameSubTabs]) AND this dispatch guards
 * with [showStabilization], so a stale unsanitized sub-tab can never
 * compose a dead body. Crop runs on BOTH clip kinds — the rect is
 * grade state the export path applies to any clip.
 *
 * Stateless (WP 5.4): the grade and every edit route come from [state]
 * ([GradeEditorState.commitGrade] carries the toggle / mode / aspect /
 * group-reset edits); the Stabilize gate is
 * [GradeEditorCapabilities.stabilization]. The remaining parameters are
 * the clip's framing facts and services (gyro log, crop dims, rotation,
 * the image stabilization engine) — not grade state. A scope without a
 * Frame tab ([GradeEditorCapabilities.frameTab] false: the project grade)
 * never composes this panel.
 */
@Composable
fun FramePanel(
    state: GradeEditorState,
    subTab: Int,
    // ---- Stabilization body (gyro Phase 5, moved from DetailPanel) ----
    gyroAttached: Boolean,
    // The attach-time probe's [anchored, offsetMs, boundMs, focalMm,
    // samples] — drives the sync status line (pure
    // EditorPreviewLogic.syncStatus).
    gyroSync: DoubleArray?,
    // The zoom-limit honesty readout (audit fix 2026-11-12, Fix 5): the
    // native probe's [requiredZoom, appliedZoom, statusInt] over the
    // CURRENT grade + attached log, or null = no verdict (the body
    // renders no readout rather than fabricating a zoom — the pure
    // EditorPreviewLogic.stabZoomVerdict decides what shows). M5 commit b
    // extends the array to [.., syncKind, syncOffsetMs, syncBoundMs] —
    // size >= 3 readers keep working.
    stabZoom: DoubleArray?,
    // Optical sync refinement (M5 commit b): the RUNTIME user toggle's
    // state + change handler, passed through to the stab body's switch
    // (UI-level rememberSaveable in ClipEditorScreen — deliberately NOT a
    // grade field; the bridge's default-off global keeps every path
    // honest until the owner's on-device A/B).
    syncRefine: Boolean,
    onSyncRefineChange: (Boolean) -> Unit,
    gyroName: String?,
    containerFocalMm: Float,
    gyroImportError: String?,
    onAttachGyro: () -> Unit,
    onRemoveGyro: () -> Unit,
    // ---- Crop body (RAW-09, moved from DetailPanel) ----
    // The UNCROPPED effective-upright dims (the publish fold's capture):
    // aspect presets and the honest W/H slider ranges math against this
    // pair. 0x0 before the first publish — CropState guards to the full
    // rect, the documented degradation.
    cropFrameW: Int,
    cropFrameH: Int,
    modifier: Modifier = Modifier,
    // Quarter-turn rotate (owner request 2026-11-13 §1): the Crop body's
    // button pair, driving the SAME AppNav route the clip-info sheet's
    // rows drive.
    onRotate: (byDeg: Int) -> Unit = {},
    // ---- Image engine (S5, brif 2026-11-27): the frame's own clip facts ----
    sourcePath: SourcePath = SourcePath.MCRAW,
    stabEngineEnabled: Boolean = com.ritim.ritimcraw.util.FeatureFlags.IMAGE_STABILIZATION_ENABLED,
    stabStatus: com.ritim.ritimcraw.engine.ImageStabStatus = com.ritim.ritimcraw.engine.ImageStabStatus.Idle(),
    stabReadout: StabilizeTabState.Readout? = null,
    onStabAnalyze: () -> Unit = {},
    onStabCancel: () -> Unit = {},
    onStabReanalyze: () -> Unit = {},
) {
    // The panel's routes, bound once to the state (the body below reads
    // them exactly as it read its old parameters).
    val grade: GradeK = state.grade
    val showStabilization: Boolean = state.capabilities.stabilization
    // Sliders (strength/zoom/trim/focal, the crop rect, straighten): the
    // gesture path, one drag = one undo step.
    val onChange: (GradeK) -> Unit = state::previewGrade
    val onDragActiveChange: (Boolean) -> Unit = state::setDragActive
    // The switch, the mode and the gyro choices are not drags: discrete
    // steps, settled immediately at the full tier.
    val onToggleChange: (GradeK) -> Unit = state::commitGrade
    // Per-control double-tap resets: a NO-OP on this tab, preserved
    // deliberately. Before WP 5.4 the library editor never passed an
    // onReset to the Frame panel, so the crop / straighten / stabilization
    // sliders' own double-tap reset did nothing (the thumb double-tap
    // "reset every slider" action — LocalSliderResetActions — and the
    // group Reset button are unaffected). WP 5.4 is a behavior-neutral
    // refactor, so the gap is kept as it was and reported
    // (docs/GRADE_EDITOR_COMPONENTS.md "Known gaps"); wiring it to
    // state::resetGrade is a one-line follow-up once the owner wants it.
    val onReset: (GradeK) -> Unit = {}
    // Aspect choice and the group reset are discrete edits (like the
    // RAW toggles): they settle IMMEDIATELY at the full tier and record
    // as their own undo step, never coalesced into a slider gesture.
    val onCropEdit: (GradeK) -> Unit = state::commitGrade
    when (subTab) {
        EditorCategories.FRAME_CROP -> FrameCropBody(
            grade = grade,
            cropFrameW = cropFrameW,
            cropFrameH = cropFrameH,
            onChange = onChange,
            onDragActiveChange = onDragActiveChange,
            onReset = onReset,
            onCropEdit = onCropEdit,
            onRotate = onRotate,
            modifier = modifier,
        )
        // The gate is double-armed (row + this guard — see KDoc): the
        // body keeps the panel honest even if a stale saved sub-tab
        // ever reached it unsanitized.
        EditorCategories.FRAME_STABILIZE -> if (showStabilization) {
            FrameStabilizeBody(
                grade = grade,
                gyroAttached = gyroAttached,
                gyroSync = gyroSync,
                stabZoom = stabZoom,
                syncRefine = syncRefine,
                onSyncRefineChange = onSyncRefineChange,
                gyroName = gyroName,
                containerFocalMm = containerFocalMm,
                gyroImportError = gyroImportError,
                onAttachGyro = onAttachGyro,
                onRemoveGyro = onRemoveGyro,
                onChange = onChange,
                onDragActiveChange = onDragActiveChange,
                onToggleChange = onToggleChange,
                onReset = onReset,
                sourcePath = sourcePath,
                stabEngineEnabled = stabEngineEnabled,
                stabStatus = stabStatus,
                stabReadout = stabReadout,
                onStabAnalyze = onStabAnalyze,
                onStabCancel = onStabCancel,
                onStabReanalyze = onStabReanalyze,
                modifier = modifier,
            )
        }
    }
}

/**
 * The Frame tab's pinned sub-tab row (2026-11-13 segmentation plan):
 * stock M3 [SecondaryTabRow] with text-only tabs (plan: "text-first
 * labels; icons optional support"), the same construction as
 * [ColorSubTabRow]. The row composes ONLY when the clip kind offers a
 * real choice: on the encoded path [showStabilization] is false, Crop
 * is the only segment, and a one-tab row is chrome with nothing to
 * choose — the row composes nothing and the Crop body stands alone
 * exactly like Detail's (the screen's pinned slot stays non-null; an
 * empty composable takes no height).
 */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun FrameSubTabRow(
    subTab: Int,
    showStabilization: Boolean,
    onSubTabChange: (Int) -> Unit,
) {
    val visible = EditorCategories.visibleFrameSubTabs(showStabilization)
    if (visible.size < 2) {
        return
    }
    SecondaryTabRow(
        selectedTabIndex = visible.indexOf(subTab),
    ) {
        visible.forEach { candidate ->
            val labelRes = when (candidate) {
                EditorCategories.FRAME_CROP -> R.string.editor_frame_subtab_crop
                else -> R.string.editor_frame_subtab_stabilize
            }
            Tab(
                selected = candidate == subTab,
                onClick = { onSubTabChange(candidate) },
                text = { Text(stringResource(labelRes)) },
            )
        }
    }
}

/**
 * The Crop sub-tab body (RAW-09, moved from DetailPanel verbatim): the
 * quarter-turn rotate pair (owner request 2026-11-13 §1 — the SAME
 * AppNav route the clip-info sheet's rows drive; MediaSource state, so
 * each tap is one discrete persisted edit, outside gradeHistory), the
 * Aspect choice (Free / 16:9 / 9:16 / 4:3 / 1:1 — a preset replaces the
 * rect with the largest centered on-ratio rect, FREE keeps it), the
 * Straighten dial (±15°, half-degree ticks, edge-preserving auto zoom),
 * the four rect sliders (Left/Top translate, Width/Height resize —
 * under a preset the perpendicular axis follows through the lock chain,
 * position giving way before the ratio), and the group reset. The old
 * group's "Crop" header is GONE here: the sub-tab labels the body (the
 * Balance/Wheels/Look bodies do not repeat their names either); the
 * Aspect label stays — it names the choice row inside the body. All
 * rect math runs through the pure SliderSteps.applyCropAxis against the
 * UNCROPPED effective dims, so the panel and the render pump can never
 * disagree about which region is selected.
 */
@Composable
private fun FrameCropBody(
    grade: GradeK,
    cropFrameW: Int,
    cropFrameH: Int,
    onChange: (GradeK) -> Unit,
    onDragActiveChange: (Boolean) -> Unit = {},
    onReset: (GradeK) -> Unit = {},
    onCropEdit: (GradeK) -> Unit = {},
    // Quarter-turn rotate (owner request 2026-11-13 §1): the SAME route
    // the clip-info sheet's rows drive — RotationState.applyManual in
    // AppNav. Manual rotation is MediaSource state, NOT grade state, so
    // it lives outside gradeHistory undo: each tap is one discrete
    // persisted edit (the quarter-turn accumulation itself is
    // JVM-tested in RotationStateTest).
    onRotate: (byDeg: Int) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // Quarter-turn pair: two 48dp IconButtons (stock M3 touch
        // target), the vendored official Material Symbols Rounded
        // glyphs (ic_undo precedent — material-icons-core 1.7.3 ships
        // no rotate pair). A compact row above the aspect choice; the
        // icons are self-describing, contentDescriptions reuse the
        // info sheet's rotate strings.
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            IconButton(onClick = { onRotate(-90) }) {
                Icon(
                    painter = painterResource(R.drawable.ic_rotate_left),
                    contentDescription = stringResource(R.string.editor_rotate_left),
                )
            }
            IconButton(onClick = { onRotate(90) }) {
                Icon(
                    painter = painterResource(R.drawable.ic_rotate_right),
                    contentDescription = stringResource(R.string.editor_rotate_right),
                )
            }
        }
        // Aspect: one choice row (Free / 16:9 / 9:16 / 4:3 / 1:1). A preset
        // REPLACES the rect with the largest centered on-ratio rect
        // (CropState.aspectRect); FREE keeps the rect as it is.
        Text(
            stringResource(R.string.editor_crop_aspect),
            style = MaterialTheme.typography.labelLarge,
        )
        CompactSegmentedRow(Modifier.fillMaxWidth()) {
            val aspects = listOf(
                CropAspectOption(R.string.editor_crop_aspect_free, CropState.ASPECT_FREE),
                CropAspectOption(R.string.editor_crop_aspect_16_9, CropState.ASPECT_16_9),
                CropAspectOption(R.string.editor_crop_aspect_9_16, CropState.ASPECT_9_16),
                CropAspectOption(R.string.editor_crop_aspect_4_3, CropState.ASPECT_4_3),
                CropAspectOption(R.string.editor_crop_aspect_1_1, CropState.ASPECT_1_1),
            )
            aspects.forEachIndexed { index, option ->
                Segment(
                    selected = grade.cropAspect == option.value,
                    onClick = {
                        if (option.value == CropState.ASPECT_FREE) {
                            onCropEdit(grade.copy(cropAspect = option.value))
                        } else {
                            val rect = CropState.aspectRect(
                                CropState.aspectRatio(option.value)!!,
                                cropFrameW,
                                cropFrameH,
                            )
                            onCropEdit(
                                grade.copy(
                                    cropAspect = option.value,
                                    cropX = rect.x,
                                    cropY = rect.y,
                                    cropW = rect.w,
                                    cropH = rect.h,
                                )
                            )
                        }
                    },
                    label = stringResource(option.labelRes),
                )
            }
        }
        // Straighten ±15° (half-degree ticks): the small-angle horizon
        // correction with the edge-preserving auto zoom (CropState's
        // sampler). A drag; the double-tap reset is a discrete step.
        GradeSlider(
            label = stringResource(R.string.editor_slider_straighten),
            value = grade.straightenDeg.coerceIn(
                -CropState.STRAIGHTEN_MAX_DEG, CropState.STRAIGHTEN_MAX_DEG,
            ),
            valueRange = SliderSteps.cropAxisRange(
                SliderSteps.Axis.STRAIGHTEN, grade, cropFrameW, cropFrameH,
            ),
            step = SliderSteps.STRAIGHTEN_STEP_DEG,
            valueLabel = Format.formatDeg(grade.straightenDeg),
            onChange = { v ->
                onChange(
                    SliderSteps.applyCropAxis(
                        SliderSteps.Axis.STRAIGHTEN, v, grade, cropFrameW, cropFrameH,
                    )
                )
            },
            onDoubleTapReset = {
                onReset(
                    SliderSteps.resetToDefault(SliderSteps.Axis.STRAIGHTEN, grade)
                )
            },
            onDragActiveChange = onDragActiveChange,
        )
        // The four rect sliders, each with its honest range (the thumb
        // never offers a position the applyCropAxis policy would clamp
        // away — X/Y translate up to the opposite edge, W/H grow up to
        // the preset's own extent). The displayed value is coerced into
        // that range: a stale stored grade (hand-edited JSON) or the
        // 0x0-dims degradation can hold an out-of-range value, and a
        // M3 Slider with value outside valueRange would throw.
        GradeSlider(
            label = stringResource(R.string.editor_slider_crop_left),
            value = grade.cropX.coerceIn(
                0f, (1f - grade.cropW).coerceAtLeast(0f),
            ),
            valueRange = SliderSteps.cropAxisRange(
                SliderSteps.Axis.CROP_X, grade, cropFrameW, cropFrameH,
            ),
            step = SliderSteps.CROP_FRACTION_STEP,
            valueLabel = Format.formatFractionPercent(grade.cropX),
            onChange = { v ->
                onChange(
                    SliderSteps.applyCropAxis(
                        SliderSteps.Axis.CROP_X, v, grade, cropFrameW, cropFrameH,
                    )
                )
            },
            onDoubleTapReset = {
                onReset(
                    SliderSteps.resetToDefault(SliderSteps.Axis.CROP_X, grade)
                )
            },
            onDragActiveChange = onDragActiveChange,
        )
        GradeSlider(
            label = stringResource(R.string.editor_slider_crop_top),
            value = grade.cropY.coerceIn(
                0f, (1f - grade.cropH).coerceAtLeast(0f),
            ),
            valueRange = SliderSteps.cropAxisRange(
                SliderSteps.Axis.CROP_Y, grade, cropFrameW, cropFrameH,
            ),
            step = SliderSteps.CROP_FRACTION_STEP,
            valueLabel = Format.formatFractionPercent(grade.cropY),
            onChange = { v ->
                onChange(
                    SliderSteps.applyCropAxis(
                        SliderSteps.Axis.CROP_Y, v, grade, cropFrameW, cropFrameH,
                    )
                )
            },
            onDoubleTapReset = {
                onReset(
                    SliderSteps.resetToDefault(SliderSteps.Axis.CROP_Y, grade)
                )
            },
            onDragActiveChange = onDragActiveChange,
        )
        GradeSlider(
            label = stringResource(R.string.editor_slider_crop_width),
            value = grade.cropW.coerceIn(CropState.MIN_FRACTION, 1f),
            valueRange = SliderSteps.cropAxisRange(
                SliderSteps.Axis.CROP_W, grade, cropFrameW, cropFrameH,
            ),
            step = SliderSteps.CROP_FRACTION_STEP,
            valueLabel = Format.formatFractionPercent(grade.cropW),
            onChange = { v ->
                onChange(
                    SliderSteps.applyCropAxis(
                        SliderSteps.Axis.CROP_W, v, grade, cropFrameW, cropFrameH,
                    )
                )
            },
            onDoubleTapReset = {
                onReset(
                    SliderSteps.resetToDefault(SliderSteps.Axis.CROP_W, grade)
                )
            },
            onDragActiveChange = onDragActiveChange,
        )
        GradeSlider(
            label = stringResource(R.string.editor_slider_crop_height),
            value = grade.cropH.coerceIn(CropState.MIN_FRACTION, 1f),
            valueRange = SliderSteps.cropAxisRange(
                SliderSteps.Axis.CROP_H, grade, cropFrameW, cropFrameH,
            ),
            step = SliderSteps.CROP_FRACTION_STEP,
            valueLabel = Format.formatFractionPercent(grade.cropH),
            onChange = { v ->
                onChange(
                    SliderSteps.applyCropAxis(
                        SliderSteps.Axis.CROP_H, v, grade, cropFrameW, cropFrameH,
                    )
                )
            },
            onDoubleTapReset = {
                onReset(
                    SliderSteps.resetToDefault(SliderSteps.Axis.CROP_H, grade)
                )
            },
            onDragActiveChange = onDragActiveChange,
        )
        // The group reset: the full rect, FREE aspect, zero straighten —
        // one discrete edit, its own undo step (GradeK's neutral crop
        // group; the DNG export dims return to the source orientation).
        FilledTonalButton(
            onClick = {
                onCropEdit(
                    grade.copy(
                        cropAspect = GradeK().cropAspect,
                        cropX = GradeK().cropX,
                        cropY = GradeK().cropY,
                        cropW = GradeK().cropW,
                        cropH = GradeK().cropH,
                        straightenDeg = GradeK().straightenDeg,
                    )
                )
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.editor_crop_reset))
        }
    }
}

/**
 * The Stabilize sub-tab body (gyro Phase 5, moved from DetailPanel):
 * the main flow carries the controls that shape the warp — the Off/On
 * switch (first enable seeds the default strength, the temporal-NR
 * precedent), the Mode choice (Smooth / Lock First Frame / Horizon
 * Lock), Strength and Zoom limit — plus the group's HONEST state per
 * its standing contract: the sync status line (the probe's verdict,
 * never fabricated — no log attached shows the no-data line and the
 * attach action) and the gyro attach/remove actions with the import
 * error line. The old group's standalone "Stabilization" header is GONE
 * here for the same reason as Crop's: the sub-tab labels the body, and
 * the toggle row already carries the name.
 *
 * The probe/gyro DETAILS collapse behind the plan's expandable advanced
 * section (plan: "gyro/sync/probe details as an expandable advanced
 * section"): the zoom-limit honesty readout (the probe's clip-wide
 * numbers — it moved out from under the slider it describes because the
 * plan classifies it a probe detail), the attached log's file name, the
 * ±500 ms sync trim (attached only) and the focal-length control with
 * the container reference line and the "intrinsics assumed" status. The
 * affordance is the scope/zebra "Show X / Hide X" text idiom; the open
 * state is UI-only rememberSaveable (which details are revealed, never
 * a grade value — the wheel band choice precedent) and starts collapsed
 * on every fresh visit of the body.
 */
@Composable
private fun FrameStabilizeBody(
    grade: GradeK,
    gyroAttached: Boolean,
    gyroSync: DoubleArray?,
    stabZoom: DoubleArray?,
    syncRefine: Boolean,
    onSyncRefineChange: (Boolean) -> Unit,
    gyroName: String?,
    containerFocalMm: Float,
    gyroImportError: String?,
    onAttachGyro: () -> Unit,
    onRemoveGyro: () -> Unit,
    onChange: (GradeK) -> Unit,
    onDragActiveChange: (Boolean) -> Unit = {},
    onToggleChange: (GradeK) -> Unit = {},
    onReset: (GradeK) -> Unit = {},
    // ---- Image engine (S5, brif 2026-11-27): the engine selection + the analysis card ----
    sourcePath: com.ritim.ritimcraw.engine.SourcePath = com.ritim.ritimcraw.engine.SourcePath.MCRAW,
    stabEngineEnabled: Boolean = com.ritim.ritimcraw.util.FeatureFlags.IMAGE_STABILIZATION_ENABLED,
    stabStatus: com.ritim.ritimcraw.engine.ImageStabStatus = com.ritim.ritimcraw.engine.ImageStabStatus.Idle(),
    stabReadout: com.ritim.ritimcraw.ui.editor.StabilizeTabState.Readout? = null,
    onStabAnalyze: () -> Unit = {},
    onStabCancel: () -> Unit = {},
    onStabReanalyze: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    // Gyro is paused (owner decision 2026-11-23,
    // FeatureFlags.GYRO_STABILIZATION_ENABLED) and the IMAGE engine is the
    // Stabilize tab's content (owner decision 2026-11-28,
    // fix-stab-visibility): the gyro-free body composes directly on BOTH
    // clip kinds — the disabled toggle + "gyro paused" notice block is
    // GONE from the UI (the owner asked for exactly that: no dead gyro
    // control, the gyro-free stabilization visible by default). Stored
    // grades are untouched: an old gyro-engine grade (stabilizationEngine
    // 0/absent) keeps rendering unstabilized through
    // StabilizationGate.engineFor until the user flips the master switch —
    // whose copy selects the image engine — so nothing stabilizes
    // silently. The full gyro body below stays composed-but-unreachable
    // for the day the MotionCam gyro update lands.
    if (!StabilizationGate.gyroWorkAllowed()) {
        StabilizeImageEngineBody(
            grade = grade,
            status = stabStatus,
            readout = stabReadout,
            onAnalyze = onStabAnalyze,
            onCancel = onStabCancel,
            onReanalyze = onStabReanalyze,
            onChange = onChange,
            onDragActiveChange = onDragActiveChange,
            onToggleChange = onToggleChange,
            onReset = onReset,
            modifier = modifier,
        )
        return
    }
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // The probe's numbers drive the status line (pure decision in
        // EditorPreviewLogic.syncStatus): Refined (optical ±bound) /
        // Approximate (anchored ±bound) / Manual offset / No gyro data.
        // "Approximate" because the anchor offset is a coarse wall-clock
        // estimate (Sync.h: the receive lag is unobservable); "Refined"
        // when the M5 optical refinement ran and SUCCEEDED — the probe's
        // extended [3] syncKind reads 2 (a rejected refine keeps 1 and the
        // anchored verdict, honestly). gyroSync holds [anchored, offsetMs,
        // boundMs, focalMm, samples] from the attach-time probe; stabZoom
        // now carries [requiredZoom, appliedZoom, statusInt, syncKind,
        // syncOffsetMs, syncBoundMs] from the settle-time plan probe.
        val sync = EditorPreviewLogic.syncStatus(
            gyroAttached = gyroAttached,
            probeFailed = gyroSync == null,
            anchored = gyroSync != null && gyroSync[0] > 0.0,
            refined = stabZoom != null && stabZoom.size >= 6 &&
                stabZoom[3].toInt() == EditorPreviewLogic.SYNC_KIND_REFINED,
        )
        // The verdict → resource pair lives in the pure syncStatusRes (the
        // JVM locks it); the bound is the only verdict-dependent arg — the
        // refined line reads the plan probe's extended [5] (the measured
        // optical curve's bound; the attach-time probe's [2] is the
        // fallback when the plan probe has not answered yet), the anchored
        // line the attach-time [2].
        val boundMs = when (sync) {
            GyroSyncStatus.REFINED ->
                stabZoom?.get(5)?.toInt() ?: gyroSync?.get(2)?.toInt() ?: 0
            GyroSyncStatus.ANCHORED -> gyroSync?.get(2)?.toInt() ?: 0
            else -> 0
        }
        val statusText =
            if (sync == GyroSyncStatus.REFINED || sync == GyroSyncStatus.ANCHORED) {
                stringResource(EditorPreviewLogic.syncStatusRes(sync), boundMs)
            } else {
                stringResource(EditorPreviewLogic.syncStatusRes(sync))
            }
        RawToggleRow(
            label = stringResource(R.string.editor_stabilization),
            checked = grade.stabilization,
            onCheckedChange = { checked ->
                // First enable seeds the default strength, same
                // reasoning as temporal NR: the stage is a no-op at 0,
                // so a toggle that visibly changes nothing would read
                // as broken. A remembered strength survives the
                // off/on cycle untouched.
                onToggleChange(
                    grade.copy(
                        stabilization = checked,
                        stabilizationStrength = if (checked && grade.stabilizationStrength <= 0f) {
                            SliderSteps.STABILIZATION_STRENGTH_DEFAULT
                        } else {
                            grade.stabilizationStrength
                        },
                    )
                )
            },
        )
        if (grade.stabilization) {
            // Mode: Smooth (0) / Lock First Frame (1) / Horizon Lock
            // (2) — the GradeK ints, segmented like the aspect choice.
            // Not a drag: settles immediately at the full tier.
            Text(
                stringResource(R.string.editor_stabilization_mode),
                style = MaterialTheme.typography.labelLarge,
            )
            CompactSegmentedRow(Modifier.fillMaxWidth()) {
                val modes = listOf(
                    StabModeOption(R.string.editor_stabilization_mode_smooth, 0),
                    StabModeOption(R.string.editor_stabilization_mode_lock_first_frame, 1),
                    StabModeOption(R.string.editor_stabilization_mode_horizon_lock, 2),
                )
                modes.forEachIndexed { index, option ->
                    Segment(
                        selected = grade.stabilizationMode == option.value,
                        onClick = {
                            onToggleChange(grade.copy(stabilizationMode = option.value))
                        },
                        label = stringResource(option.labelRes),
                    )
                }
            }
            // Strength 0..100 (default 50, audit fix 2026-11-12): the smoothing amount.
            GradeSlider(
                label = stringResource(R.string.editor_slider_stabilization_strength),
                value = grade.stabilizationStrength,
                valueRange = 0f..100f,
                step = SliderSteps.UNIT_STEP,
                valueLabel = Format.formatPercent(grade.stabilizationStrength.toInt()),
                onChange = { v ->
                    onChange(
                        grade.copy(
                            stabilizationStrength = SliderSteps.snapStabilizationStrength(v),
                        )
                    )
                },
                onDoubleTapReset = {
                    onReset(
                        SliderSteps.resetToDefault(SliderSteps.Axis.STABILIZATION_STRENGTH, grade)
                    )
                },
                onDragActiveChange = onDragActiveChange,
            )
            // Zoom limit 1.0..1.5 (default 1.1): the auto-crop ceiling
            // that hides the warped-in border.
            GradeSlider(
                label = stringResource(R.string.editor_slider_stabilization_zoom_limit),
                value = grade.stabilizationZoomLimit,
                valueRange = 1.0f..1.5f,
                step = SliderSteps.STABILIZATION_ZOOM_STEP,
                valueLabel = Format.formatZoom(grade.stabilizationZoomLimit),
                onChange = { v ->
                    onChange(
                        grade.copy(
                            stabilizationZoomLimit = SliderSteps.snapStabilizationZoomLimit(v),
                        )
                    )
                },
                onDoubleTapReset = {
                    onReset(
                        SliderSteps.resetToDefault(SliderSteps.Axis.STABILIZATION_ZOOM_LIMIT, grade)
                    )
                },
                onDragActiveChange = onDragActiveChange,
            )
            // Sync status line + the gyro log row: the honest verdict
            // (never fabricated) with the attach/remove actions.
            Text(
                stringResource(R.string.editor_stabilization_sync_status, statusText),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // Optical sync refinement switch (M5 commit b): shown only
            // with a gyro attached — the refine only ever runs on an
            // anchored estimate, so without a log the switch would be a
            // lie about what it controls. The status line above stays the
            // verdict source: flipping this ON shows "Refined (optical
            // ±X ms)" ONLY when the probe reports syncKind=2 (a rejected
            // refine keeps the honest "Approximate" line). The toggle
            // itself is the RawToggleRow idiom the stabilization master
            // switch rides above.
            if (gyroAttached) {
                RawToggleRow(
                    label = stringResource(R.string.editor_stabilization_sync_refine_toggle),
                    checked = syncRefine,
                    onCheckedChange = onSyncRefineChange,
                )
            }
            if (gyroAttached) {
                TextButton(onClick = onRemoveGyro) {
                    Text(stringResource(R.string.editor_stabilization_remove_gyro))
                }
            } else {
                FilledTonalButton(
                    onClick = onAttachGyro,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.editor_stabilization_attach_gyro))
                }
            }
            if (gyroImportError != null) {
                Text(
                    gyroImportError ?: "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            // ---- The expandable gyro/sync/probe section (plan) ----
            // UI-only state (the wheel band choice precedent): which
            // details are revealed, never a grade value. Collapsed by
            // default on every fresh visit of the body.
            var advancedOpen by rememberSaveable { mutableStateOf(false) }
            TextButton(
                onClick = { advancedOpen = !advancedOpen },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    stringResource(
                        if (advancedOpen) {
                            R.string.editor_stabilization_advanced_hide
                        } else {
                            R.string.editor_stabilization_advanced_show
                        }
                    )
                )
            }
            if (advancedOpen) {
                // The zoom-limit honesty readout (audit fix 2026-11-12,
                // Fix 5): the probe's clip-wide numbers — APPLIED shows
                // the effective crop the frames actually pay ("Crop
                // 1.05x"), LIMITED shows the limit-clamped crop ("Limited
                // to 1.10x") so the user SEES when the limit cuts the
                // warp's reach. Both show the APPLIED zoom (probe[1]):
                // that is the crop the frames pay. Null (refusal
                // statuses / no verdict / short probe) renders nothing —
                // never a fabricated zoom.
                val zoomReadout: Pair<StabZoomVerdict, Float>? =
                    stabZoom?.takeIf { it.size >= 3 }?.let { probe ->
                        EditorPreviewLogic.stabZoomVerdict(
                            statusInt = probe[2].toInt(),
                            requiredZoom = probe[0],
                            appliedZoom = probe[1],
                        )?.let { verdict -> verdict to probe[1].toFloat() }
                    }
                when (val readout = zoomReadout) {
                    null -> Unit
                    else -> Text(
                        stringResource(
                            if (readout.first == StabZoomVerdict.APPLIED) {
                                R.string.editor_stabilization_zoom_applied
                            } else {
                                R.string.editor_stabilization_zoom_limited
                            },
                            Format.formatZoom(readout.second),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (gyroAttached && gyroName != null) {
                    Text(
                        stringResource(R.string.editor_stabilization_gyro_name, gyroName),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // Sync offset trim ±500 ms (10 ms steps): the manual sync
                // control. The trim ADDS to the probe's offset (keeps the
                // Anchored verdict, widens the bound by |trim| — the core's
                // trimOffsetMs). Shown once a log is attached: without a
                // log there is no offset to trim.
                if (gyroAttached) {
                    GradeSlider(
                        label = stringResource(R.string.editor_slider_stabilization_trim),
                        value = grade.stabilizationTrimMs,
                        valueRange = -500f..500f,
                        step = SliderSteps.STABILIZATION_TRIM_STEP_MS,
                        valueLabel = Format.formatSignedMs(grade.stabilizationTrimMs.toInt()),
                        onChange = { v ->
                            onChange(
                                grade.copy(stabilizationTrimMs = SliderSteps.snapStabilizationTrimMs(v))
                            )
                        },
                        onDoubleTapReset = {
                            onReset(
                                SliderSteps.resetToDefault(SliderSteps.Axis.STABILIZATION_TRIM_MS, grade)
                            )
                        },
                        onDragActiveChange = onDragActiveChange,
                    )
                }
                // Focal length (35mm equiv): the container's readout as the
                // reference line, the editable override below it. The pixel
                // focal is NOT derivable from the container alone (no
                // sensor pitch), so the honest "intrinsics assumed" status
                // shows whenever the warp runs on this conversion.
                if (containerFocalMm > 0f) {
                    Text(
                        stringResource(
                            R.string.editor_stabilization_focal_from_container,
                            Format.formatMm(containerFocalMm),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                GradeSlider(
                    label = stringResource(R.string.editor_slider_stabilization_focal),
                    // 0 = use the container: the slider shows the effective
                    // value (container when unset), so the row never reads
                    // as a dead 0.
                    value = EditorPreviewLogic.effectiveFocalMm(
                        grade.stabilizationFocalMm, containerFocalMm,
                    ).coerceIn(10f, 200f),
                    valueRange = 10f..200f,
                    step = SliderSteps.STABILIZATION_FOCAL_STEP_MM,
                    valueLabel = Format.formatMm(
                        EditorPreviewLogic.effectiveFocalMm(
                            grade.stabilizationFocalMm, containerFocalMm,
                        ).coerceIn(10f, 200f),
                    ),
                    onChange = { v ->
                        onChange(
                            grade.copy(
                                stabilizationFocalMm = SliderSteps.snapStabilizationFocalMm(v),
                            )
                        )
                    },
                    onDoubleTapReset = {
                        onReset(
                            SliderSteps.resetToDefault(SliderSteps.Axis.STABILIZATION_FOCAL_MM, grade)
                        )
                    },
                    onDragActiveChange = onDragActiveChange,
                )
                Text(
                    stringResource(R.string.editor_stabilization_intrinsics_assumed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * One stabilization mode segmented-button entry (gyro Phase 5): label +
 * the GradeK mode int (0 Smooth, 1 Lock First Frame, 2 Horizon Lock).
 */
private data class StabModeOption(
    val labelRes: Int,
    val value: Int,
)

/**
 * One aspect preset segmented-button entry (RAW-09): label + the GradeK
 * aspect int (0 Free, 1 16:9, 2 9:16, 3 4:3, 4 1:1 — CropState.ASPECT_*).
 */
private data class CropAspectOption(
    val labelRes: Int,
    val value: Int,
)
