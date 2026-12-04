package com.ritim.ritimcraw.ui.timeline

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.timeline.TimelineProject
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** WP 2.3: a transition chip's TalkBack actions. */
internal enum class TransitionA11yAction { OPEN, LONGER, SHORTER, REMOVE }

/** The chip's drawn minimum width (a 1-frame chip zoomed out stays visible). */
private val ChipMinDrawWidth = 12.dp

/** The selected chip's edge handle bar width. */
private val ChipHandleWidth = 4.dp

/** A bare cut's marker: a small outlined bow-tie (the "tap here" affordance). */
private val CutMarkerWidth = 10.dp

/**
 * WP 2.3: one VIDEO lane's transitions over its clip blocks — the bow-tie
 * chips (as wide as the duration, the selected one with its two edge
 * handles) and a faint marker on every bare cut. ONE Canvas draws them,
 * reading the playhead in DRAW only (no recomposition per frame, the
 * surface's discipline); one positioned zero-cost node per chip carries its
 * TalkBack name and actions. No pointer handlers: the surface's one
 * detector hit-tests chips and cuts ([TransitionUi.chipAt] / [TransitionUi.cutAt]).
 */
@Composable
internal fun TransitionChipsLayer(
    project: TimelineProject,
    chips: List<TransitionUi.Chip>,
    bareCuts: List<TransitionUi.BareCut>,
    selectedTransitionId: String?,
    pxPerFrame: Float,
    viewportPx: Int,
    clipHeight: Dp,
    playhead: () -> Double,
    actions: State<SurfaceActions>,
) {
    val density = LocalDensity.current
    val chipFill = MaterialTheme.colorScheme.tertiary
    val chipSelected = MaterialTheme.colorScheme.primary
    val outline = MaterialTheme.colorScheme.surface
    val marker = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
    val minDrawPx = with(density) { ChipMinDrawWidth.toPx() }
    val handlePx = with(density) { ChipHandleWidth.toPx() }
    val markerPx = with(density) { CutMarkerWidth.toPx() }
    val strokePx = with(density) { 1.5.dp.toPx() }
    val clipHeightPx = with(density) { clipHeight.toPx() }
    Box(Modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            val ph = playhead()
            val cx = size.width / 2f
            val midY = size.height / 2f
            val chipH = clipHeightPx * 0.55f
            // Bare cuts: a small outlined bow-tie, only where the neighbours leave room.
            for (bc in bareCuts) {
                // The cut's tap zone shrinks with the neighbours (TransitionUi.cutAt): no room, no marker.
                if (bc.minNeighbourFrames * pxPerFrame < markerPx * 4f) continue
                val x = TimelineViewport.frameToScreenX(bc.frame, ph, cx, pxPerFrame)
                if (x < -markerPx || x > size.width + markerPx) continue
                drawPath(bowTie(x - markerPx / 2f, x + markerPx / 2f, midY, chipH * 0.6f), marker, style = Stroke(strokePx))
            }
            for (c in chips) {
                val sel = c.id == selectedTransitionId
                var l = TimelineViewport.frameToScreenXDouble(c.start.toDouble(), ph, cx, pxPerFrame)
                var r = TimelineViewport.frameToScreenXDouble(c.end.toDouble(), ph, cx, pxPerFrame)
                if (r - l < minDrawPx) {
                    val m = (l + r) / 2.0
                    l = m - minDrawPx / 2.0
                    r = m + minDrawPx / 2.0
                }
                if (r < -minDrawPx || l > size.width + minDrawPx) continue
                // Clamp far off-screen ends (a long chip at high zoom), keeping the apex honest enough.
                val lf = max(l, -size.width.toDouble()).toFloat()
                val rf = min(r, 2.0 * size.width).toFloat()
                val path = bowTie(lf, rf, midY, chipH)
                drawPath(path, if (sel) chipSelected else chipFill.copy(alpha = 0.9f))
                drawPath(path, outline, style = Stroke(strokePx))
                if (sel) {
                    for (hx in floatArrayOf(lf, rf)) {
                        drawRoundRect(
                            color = chipSelected,
                            topLeft = Offset(hx - handlePx / 2f, midY - clipHeightPx / 2f),
                            size = Size(handlePx, clipHeightPx),
                            cornerRadius = CornerRadius(handlePx / 2f),
                        )
                    }
                }
            }
        }
        chips.forEach { c ->
            key(c.id) {
                ChipA11yNode(project, c, c.id == selectedTransitionId, pxPerFrame, viewportPx, clipHeight, playhead, actions)
            }
        }
    }
}

/** Two triangles meeting at the middle: the bow-tie. */
private fun bowTie(left: Float, right: Float, midY: Float, height: Float): Path {
    val m = (left + right) / 2f
    val top = midY - height / 2f
    val bottom = midY + height / 2f
    return Path().apply {
        moveTo(left, top)
        lineTo(m, midY)
        lineTo(left, bottom)
        close()
        moveTo(right, top)
        lineTo(m, midY)
        lineTo(right, bottom)
        close()
    }
}

/**
 * The chip's TalkBack node: positioned over the chip (layout reads the
 * playhead, never composition), named "Transition: <type>, <n> frames",
 * with open / ±1 frame / remove actions.
 */
@Composable
private fun ChipA11yNode(
    project: TimelineProject,
    chip: TransitionUi.Chip,
    selected: Boolean,
    pxPerFrame: Float,
    viewportPx: Int,
    clipHeight: Dp,
    playhead: () -> Double,
    actions: State<SurfaceActions>,
) {
    val t = project.transition(chip.id) ?: return
    val description = stringResource(R.string.timeline_a11y_transition, stringResource(typeLabel(t.type)), t.durationFrames)
    val open = stringResource(R.string.transition_edit)
    val longer = stringResource(R.string.timeline_a11y_transition_longer)
    val shorter = stringResource(R.string.timeline_a11y_transition_shorter)
    val remove = stringResource(R.string.timeline_a11y_transition_remove)
    val minPx = with(LocalDensity.current) { TransitionUi.CHIP_MIN_TOUCH_DP.dp.toPx() }
    Layout(
        content = {
            Box(
                Modifier.semantics(mergeDescendants = true) {
                    contentDescription = description
                    this.selected = selected
                    onClick(label = open) { actions.value.onTransitionA11y(chip.id, TransitionA11yAction.OPEN) }
                    customActions = listOf(
                        CustomAccessibilityAction(longer) { actions.value.onTransitionA11y(chip.id, TransitionA11yAction.LONGER) },
                        CustomAccessibilityAction(shorter) { actions.value.onTransitionA11y(chip.id, TransitionA11yAction.SHORTER) },
                        CustomAccessibilityAction(remove) { actions.value.onTransitionA11y(chip.id, TransitionA11yAction.REMOVE) },
                    )
                },
            )
        },
        modifier = Modifier.fillMaxSize(),
    ) { measurables, constraints ->
        val vp = if (viewportPx > 0) viewportPx.toFloat() else constraints.maxWidth.toFloat()
        val ph = playhead()
        var l = TimelineViewport.frameToScreenXDouble(chip.start.toDouble(), ph, vp / 2f, pxPerFrame)
        var r = TimelineViewport.frameToScreenXDouble(chip.end.toDouble(), ph, vp / 2f, pxPerFrame)
        if (r - l < minPx) {
            val m = (l + r) / 2.0
            l = m - minPx / 2.0
            r = m + minPx / 2.0
        }
        val left = max(l, 0.0)
        val right = min(r, vp.toDouble())
        val h = clipHeight.roundToPx()
        if (right - left < 1.0 || measurables.isEmpty()) {
            layout(constraints.maxWidth, constraints.maxHeight) {}
        } else {
            val p = measurables[0].measure(Constraints.fixed((right - left).roundToInt().coerceAtLeast(1), h))
            layout(constraints.maxWidth, constraints.maxHeight) {
                p.place(left.roundToInt(), (constraints.maxHeight - h) / 2)
            }
        }
    }
}
