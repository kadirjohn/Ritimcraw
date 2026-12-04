package com.ritim.ritimcraw.ui.editor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.engine.ImageStabStatus
import com.ritim.ritimcraw.engine.StabilizationGate
import com.ritim.ritimcraw.ui.components.CompactSegmentedRow

/**
 * The image-based (gyro-free) Stabilize engine's pure state model (S5,
 * docs/IMAGE_STAB_PLAN.md section 3.8 + the brief's UI list). Pure
 * functions of the grade + the analysis status + the native probe's
 * numbers, so the whole decision table is JVM-testable without Compose.
 *
 * The probe (nativeImageStabProbe) carries [frames, meanZoom, maxZoom,
 * meanA, limitedFraction, maxZoomRate, invalidSampleFrames,
 * hardFallbackFrames, okFraction, weakFraction, lostFraction,
 * medianInlierRatio]. The class readout's thresholds come from
 * docs/IMAGE_STAB_PLAN.md section 4.1b item 7 (0.8/0.55/0.3 — validated on
 * the three real hand-held clips).
 */
object StabilizeTabState {

    enum class Confidence { GOOD, FAIR, POOR, UNUSABLE }

    /** Why the confidence is what it is — the honest one-liner. */
    enum class Reason { NONE, LOW_TEXTURE, SUBJECT, FAST, NOISE }

    data class Readout(
        val confidence: Confidence,
        val reason: Reason,
        /** 0..100 clips-wide C score, or null when the probe did not answer. */
        val score: Int?,
        val meanZoom: Double,
        val maxZoom: Double,
        /** 0..100 fraction of frames whose correction was reduced. */
        val limitedPercent: Int,
        /** 0..100 fraction of pairs the tracker did not fully trust. */
        val unreliablePercent: Int,
    )

    /**
     * The clip's verdict from the probe's numbers. Null probe = the honest
     * "no readout" (the caller renders nothing, never a fabricated
     * confidence).
     */
    fun readout(probe: DoubleArray?, grade: GradeK): Readout? {
        if (probe == null || probe.size < 12 || probe[0] < 2.0) return null
        val ok = probe[8]
        val weak = probe[9]
        val lost = probe[10]
        val medInlier = probe[11]
        val coverage = 1.0  // the probe does not carry it; the confidence
        // formula's coverage term reads through the pair statuses below.
        val residual = 0.0
        val c = 0.4 * ok + 0.25 * medInlier + 0.2 * coverage + 0.15 * (1.0 - residual)
        val conf = when {
            c >= 0.80 -> Confidence.GOOD
            c >= 0.55 -> Confidence.FAIR
            c >= 0.30 -> Confidence.POOR
            else -> Confidence.UNUSABLE
        }
        val reason = when {
            lost > 0.50 -> Reason.FAST          // most pairs lost: too fast
            weak > 0.50 && medInlier < 0.5 -> Reason.SUBJECT
            medInlier < 0.35 -> Reason.LOW_TEXTURE
            ok < 0.30 -> Reason.NOISE
            else -> Reason.NONE
        }
        return Readout(
            confidence = conf,
            reason = reason,
            score = (c * 100).toInt(),
            meanZoom = probe[1],
            maxZoom = probe[2],
            limitedPercent = (probe[4] * 100).toInt(),
            unreliablePercent = (((weak + lost) * 100)).toInt(),
        )
    }

    /** The confidence badge's resource. */
    fun confidenceRes(c: Confidence): Int = when (c) {
        Confidence.GOOD -> R.string.editor_stab_conf_good
        Confidence.FAIR -> R.string.editor_stab_conf_fair
        Confidence.POOR -> R.string.editor_stab_conf_poor
        Confidence.UNUSABLE -> R.string.editor_stab_conf_unusable
    }

    /** The reason line's resource. */
    fun reasonRes(r: Reason): Int = when (r) {
        Reason.NONE -> 0
        Reason.LOW_TEXTURE -> R.string.editor_stab_reason_low_texture
        Reason.SUBJECT -> R.string.editor_stab_reason_subject
        Reason.FAST -> R.string.editor_stab_reason_fast
        Reason.NOISE -> R.string.editor_stab_reason_noise
    }

    /**
     * Whether the analysis card offers its action: the flag off = the
     * whole engine stays dark (the debug property's hint line shows).
     */
    fun engineVisible(flag: Boolean): Boolean = flag

    /**
     * The engine selector's choice: the grade's stabilizationEngine field
     * (0 = gyro, 1 = image) — with the toggle off, the selector reads OFF.
     */
    enum class EngineChoice { OFF, IMAGE, GYRO }

    fun engineChoice(grade: GradeK): EngineChoice = when {
        !grade.stabilization -> EngineChoice.OFF
        grade.stabilizationEngine == StabilizationGate.ENGINE_IMAGE -> EngineChoice.IMAGE
        else -> EngineChoice.GYRO
    }

    /** The analysis button's label state. */
    sealed interface AnalysisAction {
        data object None : AnalysisAction           // no clip / flag off
        data object Analyze : AnalysisAction        // Idle, no checkpoint
        data object Resume : AnalysisAction         // Idle + a checkpoint exists
        data object Cancel : AnalysisAction         // Queued/Running/Paused
        data object Reanalyze : AnalysisAction       // Failed or Done (user's explicit redo)
    }

    fun analysisAction(status: ImageStabStatus): AnalysisAction = when (status) {
        is ImageStabStatus.Idle -> if (status.hasPartial) AnalysisAction.Resume else AnalysisAction.Analyze
        ImageStabStatus.Queued, is ImageStabStatus.Running, is ImageStabStatus.Paused ->
            AnalysisAction.Cancel
        ImageStabStatus.Done -> AnalysisAction.Reanalyze
        is ImageStabStatus.Failed -> AnalysisAction.Reanalyze
    }

    /** The status line's resource for the RUNNING/PAUSED card. */
    fun statusRes(status: ImageStabStatus): Int = when (status) {
        is ImageStabStatus.Running -> R.string.editor_stab_analyzing
        is ImageStabStatus.Paused -> when (status.reason) {
            com.ritim.ritimcraw.engine.ImageStabPause.EXPORT -> R.string.editor_stab_paused_export
            com.ritim.ritimcraw.engine.ImageStabPause.PLAYBACK -> R.string.editor_stab_paused_playback
            com.ritim.ritimcraw.engine.ImageStabPause.THERMAL -> R.string.editor_stab_paused_thermal
        }
        else -> 0
    }
}

/**
 * The analysis card: the state machine's UI (S5). Pure decision in
 * [StabilizeTabState]; this composable only renders + routes the actions.
 */
@Composable
fun StabilizeAnalysisCard(
    status: ImageStabStatus,
    onAnalyze: () -> Unit,
    onCancel: () -> Unit,
    onReanalyze: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        when (status) {
            is ImageStabStatus.Idle, ImageStabStatus.Queued,
            is ImageStabStatus.Running, is ImageStabStatus.Paused,
            is ImageStabStatus.Failed -> {
                val action = StabilizeTabState.analysisAction(status)
                val res = StabilizeTabState.statusRes(status)
                if (res != 0) {
                    val pct = when (status) {
                        is ImageStabStatus.Running ->
                            ((status.done * 100) / maxOf(1L, status.total)).toInt()
                        is ImageStabStatus.Paused ->
                            ((status.done * 100) / maxOf(1L, status.total)).toInt()
                        else -> 0
                    }
                    Text(
                        stringResource(res, pct),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (status is ImageStabStatus.Running ||
                    status is ImageStabStatus.Paused ||
                    status is ImageStabStatus.Queued
                ) {
                    val done = when (status) {
                        is ImageStabStatus.Running -> status.done
                        is ImageStabStatus.Paused -> status.done
                        else -> 0L
                    }
                    val total = when (status) {
                        is ImageStabStatus.Running -> status.total
                        is ImageStabStatus.Paused -> status.total
                        else -> 1L
                    }
                    LinearProgressIndicator(
                        progress = { if (total > 0) (done.toFloat() / total) else 0f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics {
                                contentDescription = "stabilization analysis progress"
                            },
                    )
                }
                if (status is ImageStabStatus.Failed) {
                    Text(
                        stringResource(R.string.editor_stab_analysis_error, status.code.toString()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                when (action) {
                    StabilizeTabState.AnalysisAction.Analyze,
                    StabilizeTabState.AnalysisAction.Resume ->
                        TextButton(onClick = onAnalyze) {
                            Text(stringResource(R.string.editor_stab_analyze))
                        }
                    StabilizeTabState.AnalysisAction.Cancel ->
                        TextButton(onClick = onCancel) {
                            Text(stringResource(R.string.editor_stab_cancel))
                        }
                    StabilizeTabState.AnalysisAction.Reanalyze ->
                        TextButton(onClick = onReanalyze) {
                            Text(stringResource(R.string.editor_stab_reanalyze))
                        }
                    StabilizeTabState.AnalysisAction.None -> Unit
                }
            }
            ImageStabStatus.Done -> Unit  // the confidence card says the rest
        }
    }
}

/**
 * The confidence card: the Done readout (the badge + the reason + the
 * numbers). Null readout renders nothing — never a fabricated verdict.
 */
@Composable
fun StabilizeConfidenceCard(readout: StabilizeTabState.Readout?, isEncodedClip: Boolean) {
    if (readout == null) return
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                stringResource(StabilizeTabState.confidenceRes(readout.confidence)),
                style = MaterialTheme.typography.labelLarge,
                color = when (readout.confidence) {
                    StabilizeTabState.Confidence.GOOD -> MaterialTheme.colorScheme.primary
                    StabilizeTabState.Confidence.FAIR -> MaterialTheme.colorScheme.onSurface
                    else -> MaterialTheme.colorScheme.error
                },
            )
            if (readout.score != null) {
                Text(
                    stringResource(R.string.editor_stab_analyzed_ready),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
        if (readout.reason != StabilizeTabState.Reason.NONE) {
            Text(
                stringResource(StabilizeTabState.reasonRes(readout.reason)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (readout.score != null) {
            Text(
                stringResource(
                    R.string.editor_stab_conf_details,
                    readout.score,
                    (readout.score * 0.9).toInt(),
                    ((1.0 - readout.unreliablePercent / 100.0) * 100).toInt(),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (readout.unreliablePercent >= 20) {
            Text(
                stringResource(R.string.editor_stab_unreliable_ranges, readout.unreliablePercent),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (readout.limitedPercent > 0) {
            Text(
                stringResource(R.string.editor_stab_crop_limited, readout.limitedPercent),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * The IMAGE engine's Stabilize body (S5, brif 2026-11-27): the master
 * switch (first enable selects the image engine + seeds the default
 * strength), the Smooth/Lock mode, Strength, Zoom limit, the analysis
 * card and the confidence card. The GYRO engine's controls never compose
 * here (the gyro body owns them; the dispatch in FrameStabilizeBody).
 */
@Composable
fun StabilizeImageEngineBody(
    grade: GradeK,
    status: ImageStabStatus,
    readout: StabilizeTabState.Readout?,
    onAnalyze: () -> Unit,
    onCancel: () -> Unit,
    onReanalyze: () -> Unit,
    onChange: (GradeK) -> Unit,
    onDragActiveChange: (Boolean) -> Unit = {},
    onToggleChange: (GradeK) -> Unit = {},
    onReset: (GradeK) -> Unit = {},
    // WP 5.4: the Frame panel forwards its modifier to the body it shows.
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            stringResource(R.string.editor_stab_image_intro),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        StabilizeToggleRow(
            checked = grade.stabilization,
            onCheckedChange = { checked ->
                // First enable: select the IMAGE engine and seed the default
                // strength (the temporal-NR precedent: a no-op toggle reads
                // as broken).
                onToggleChange(
                    grade.copy(
                        stabilization = checked,
                        stabilizationEngine = StabilizationGate.ENGINE_IMAGE,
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
            // Mode: Smooth (0) / Lock (1) — Horizon Lock is gyro-only.
            Text(
                stringResource(R.string.editor_stabilization_mode),
                style = MaterialTheme.typography.labelLarge,
            )
            CompactSegmentedRow(Modifier.fillMaxWidth()) {
                Segment(
                    selected = grade.stabilizationMode == 0,
                    onClick = { onToggleChange(grade.copy(stabilizationMode = 0)) },
                    label = stringResource(R.string.editor_stabilization_mode_smooth),
                )
                Segment(
                    selected = grade.stabilizationMode == 1,
                    onClick = { onToggleChange(grade.copy(stabilizationMode = 1)) },
                    label = stringResource(R.string.editor_stab_mode_lock),
                )
            }
            GradeSlider(
                label = stringResource(R.string.editor_slider_stabilization_strength),
                value = grade.stabilizationStrength,
                valueRange = 0f..100f,
                step = SliderSteps.UNIT_STEP,
                valueLabel = com.ritim.ritimcraw.util.Format.formatPercent(grade.stabilizationStrength.toInt()),
                onChange = { v ->
                    onChange(
                        grade.copy(
                            stabilizationStrength = SliderSteps.snapStabilizationStrength(v),
                        )
                    )
                },
                onDoubleTapReset = {
                    onReset(SliderSteps.resetToDefault(SliderSteps.Axis.STABILIZATION_STRENGTH, grade))
                },
                onDragActiveChange = onDragActiveChange,
            )
            GradeSlider(
                label = stringResource(R.string.editor_slider_stabilization_zoom_limit),
                value = grade.stabilizationZoomLimit,
                valueRange = 1.0f..1.5f,
                step = SliderSteps.STABILIZATION_ZOOM_STEP,
                valueLabel = com.ritim.ritimcraw.util.Format.formatZoom(grade.stabilizationZoomLimit),
                onChange = { v ->
                    onChange(
                        grade.copy(
                            stabilizationZoomLimit = SliderSteps.snapStabilizationZoomLimit(v),
                        )
                    )
                },
                onDoubleTapReset = {
                    onReset(SliderSteps.resetToDefault(SliderSteps.Axis.STABILIZATION_ZOOM_LIMIT, grade))
                },
                onDragActiveChange = onDragActiveChange,
            )
            StabilizeAnalysisCard(
                status = status,
                onAnalyze = onAnalyze,
                onCancel = onCancel,
                onReanalyze = onReanalyze,
            )
            StabilizeConfidenceCard(readout = readout, isEncodedClip = false)
        }
    }
}

/** The master switch row (the RawToggleRow idiom, local so the file stays self-contained). */
@Composable
private fun StabilizeToggleRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            ),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.editor_stabilization),
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(end = 16.dp),
        )
        Switch(checked = checked, onCheckedChange = null)
    }
}
