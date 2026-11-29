package com.ritim.ritimcraw.ui.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.ExposureKeyframe
import com.ritim.ritimcraw.data.ExposureKeyframes
import kotlin.math.abs

/**
 * F-16 (AE-01, the report's "editör transportunun altına ince bir pozlama şeridi — elmas işaretleri,
 * sürüklenebilir"): the exposure keyframe lane under the transport. A thin CANVAS strip: the lane's
 * baseline, a diamond at each key (the EV value drawn as the lane's height — negative keys dip below
 * the line, positive rise above, the report's own "exposure keyframe before/after" vocabulary), the
 * drag segments between keys, and the playhead's marker. Pure decisions in [ExposureKeyframeUi]; the
 * gesture here only translates pointer events into those decisions' inputs.
 *
 * GESTURES (the strip's own contract):
 *  - TAP a diamond: selects that key (the Add/Smooth/Delete row acts on the SELECTION, never the
 *    nearest — a mis-tap never edits the wrong key).
 *  - DRAG a diamond: moves the key (time only — the value edits stay on the row's nudge path; a
 *    two-axis drag on a 24dp strip would be un-aimable). The drag snaps to the FRAME grid (a key
 *    never sits between frames) and the moved key absorbs into a key already at the target time
 *    ([ExposureKeyframeUi.moveKey]'s rule).
 *  - TAP empty lane: no-op (the Add button owns adding — an accidental tap never plants a key).
 *
 * SELECTION vs PLAYHEAD: the strip highlights the key at the CURRENT playhead (the Gain slider's
 * own "current key" — [ExposureKeyframeUi.keyAt]); a tapped key becomes the ROW's act target, so the
 * user can prepare an edit while parked elsewhere. Touch targets: the strip is 32dp tall (the whole
 * row taps/drag), the diamonds are 12dp glyphs inside it.
 */
@Composable
internal fun ExposureKeyStrip(
    lane: ExposureKeyframes,
    ptsUs: LongArray?,
    playheadFrame: Int,
    selectedKeyId: String?,
    onKeyTap: (ExposureKeyframe) -> Unit,
    onKeyDrag: (fromTimeUs: Long, toTimeUs: Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val totalUs = ptsUs?.let { com.ritim.ritimcraw.engine.PtsTimeline.totalDurationUs(it) } ?: 0L
    val laneDesc = stringResource(R.string.exposure_key_lane_desc)
    val activeColor = MaterialTheme.colorScheme.primary
    val inactiveColor = MaterialTheme.colorScheme.surfaceContainerHighest
    val baselineColor = MaterialTheme.colorScheme.onSurfaceVariant
    // The latest callbacks (the pointerInput block keys on the lane's size
    // identity, so its lambdas must always be the CURRENT composition's).
    val latestLane by rememberUpdatedState(lane)
    val latestPts by rememberUpdatedState(ptsUs)
    val latestOnKeyTap by rememberUpdatedState(onKeyTap)
    val latestOnKeyDrag by rememberUpdatedState(onKeyDrag)
    Column(modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(32.dp)
                .semantics { contentDescription = laneDesc }
                .pointerInput(lane, totalUs) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val tUs = latestPts?.let {
                            ExposureKeyframeUi.sourceTimeUs(it, playheadFrame)
                        } ?: 0L
                        // The touch's fraction -> the key under it (the
                        // pure hit test; a miss taps nothing).
                        val fraction = down.position.x / size.width
                        val hit = ExposureKeyframeUi.keyAtTouch(latestLane, fraction, totalUs)
                        if (hit != null) {
                            // DRAG: move the key while the finger moves
                            // (each step reports the TOTAL target so the
                            // mapping never drifts); a still finger is a
                            // TAP on release (the selection).
                            var moved = false
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull() ?: break
                                if (!change.pressed) {
                                    if (!moved) latestOnKeyTap(hit)
                                    break
                                }
                                val targetFraction =
                                    (change.position.x / size.width).coerceIn(0f, 1f)
                                val targetFrame = ExposureKeyframeUi.frameForFraction(
                                    latestPts ?: LongArray(0), targetFraction,
                                )
                                val targetTime = ExposureKeyframeUi.sourceTimeUs(
                                    latestPts ?: LongArray(0), targetFrame,
                                ) ?: hit.timeUs
                                if (targetTime != hit.timeUs) {
                                    moved = true
                                    latestOnKeyDrag(hit.timeUs, targetTime)
                                }
                                event.changes.forEach { it.consume() }
                            }
                        }
                    }
                },
        ) {
            val w = size.width
            val h = size.height
            val mid = h / 2f
            // The baseline: the zero-EV reference line.
            drawLine(
                color = baselineColor,
                start = androidx.compose.ui.geometry.Offset(0f, mid),
                end = androidx.compose.ui.geometry.Offset(w, mid),
                strokeWidth = 1.dp.toPx(),
            )
            if (latestLane.keys.isEmpty() || totalUs <= 0L) return@Canvas
            // One diamond per key. The y maps the key's EV: ±5 EV is the
            // lane's full half-height (the Gain slider's own range), so a
            // key's height is a honest 1:1 read of the value.
            val evSpan = 5f
            val half = h / 2f - 4.dp.toPx()
            for (key in latestLane.keys) {
                val fx = ExposureKeyframeUi.fractionFor(key, totalUs) * w
                val fy = mid - (key.ev / evSpan).coerceIn(-1f, 1f) * half
                val d = 6.dp.toPx()
                val selected = key.id == selectedKeyId
                val isCurrent = ExposureKeyframeUi.keyAt(
                    latestLane,
                    ExposureKeyframeUi.sourceTimeUs(latestPts ?: LongArray(0), playheadFrame) ?: 0L,
                )?.id == key.id
                val diamond = Path().apply {
                    moveTo(fx, fy - d)
                    lineTo(fx + d, fy)
                    lineTo(fx, fy + d)
                    lineTo(fx - d, fy)
                    close()
                }
                drawPath(
                    diamond,
                    color = when {
                        isCurrent -> activeColor
                        selected -> activeColor.copy(alpha = 0.55f)
                        else -> inactiveColor
                    },
                )
                // A smooth key carries a stroke ring (the instant keys are
                // solid — the visual vocabulary of the two transitions).
                if (key.transition is ExposureKeyframe.Transition.Smooth) {
                    drawPath(
                        diamond,
                        color = activeColor,
                        style = Stroke(width = 2.dp.toPx()),
                    )
                }
            }
        }
    }
}

/**
 * The strip's action row: the current-key readout, the Add / Smooth / Delete / Clear buttons. The
 * Add seeds from the CURRENT total (the base slider + the lane's term — the value the frame shows,
 * so the new key holds the picture still); Smooth toggles the key at the playhead between instant
 * and the default ramp ([ExposureKeyframeUi.defaultSmoothRampUs]); Delete removes it. The row is
 * text buttons (the strip's secondary actions, the DESIGN.md tertiary tier).
 */
@Composable
internal fun ExposureKeyActions(
    lane: ExposureKeyframes,
    playheadTimeUs: Long?,
    currentEv: Float,
    onAdd: () -> Unit,
    onDelete: () -> Unit,
    onSmoothToggle: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tUs = playheadTimeUs ?: 0L
    val current = ExposureKeyframeUi.keyAt(lane, tUs)
    val readout = if (current != null) {
        stringResource(R.string.exposure_key_current, ExposureKeyframeUi.evReadout(current.ev))
    } else {
        stringResource(R.string.exposure_key_none)
    }
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            readout,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (current == null) {
            TextButton(onClick = onAdd) { Text(stringResource(R.string.exposure_key_add)) }
        } else {
            TextButton(onClick = onSmoothToggle) {
                Text(
                    if (current.transition is ExposureKeyframe.Transition.Smooth) {
                        stringResource(R.string.exposure_key_instant)
                    } else {
                        stringResource(R.string.exposure_key_smooth)
                    },
                )
            }
            TextButton(onClick = onDelete) { Text(stringResource(R.string.exposure_key_delete)) }
            if (lane.keys.size > 1) {
                TextButton(onClick = onClear) { Text(stringResource(R.string.exposure_keys_clear)) }
            }
        }
    }
}

/** Material3's text button, kept small for the strip's dense row. */
@Composable
private fun TextButton(onClick: () -> Unit, content: @Composable () -> Unit) {
    androidx.compose.material3.TextButton(
        onClick = onClick,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp),
    ) { content() }
}
