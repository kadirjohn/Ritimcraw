package com.ritim.ritimcraw.ui.timeline

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import kotlin.math.roundToInt
import kotlinx.coroutines.withTimeoutOrNull

/*
 * TL-M4b: the timeline screen's CHROME — top bar, transport row, the "+" add
 * button. The layout follows the owner's reference (a sparse black editor:
 * home/back + a white Export pill on top; frame-back / play / frame-forward in
 * the middle of the transport row with undo/redo on the right and the
 * track-density toggle on the left; a round blue "+" at the clip end; the
 * contextual toolbar — TimelineToolbar — at the bottom). Concepts only: the
 * look is Ritimcraw's own Material 3 editor scheme.
 *
 * RECOMPOSITION DISCIPLINE (the playhead moves every frame while playing).
 * These composables take PRIMITIVES plus ONE stable State<[ChromeActions]>;
 * they never read the playhead during composition — the frame-step buttons
 * call back into the screen, which reads the playhead only inside the click /
 * hold handler, and the "+" button places itself in its LAYOUT phase from the
 * playhead provider. The play button depends on `isPlaying`, nothing else.
 */

/**
 * Everything the chrome calls back into the screen for, as ONE object behind
 * a State (the SurfaceActions pattern): the screen rebuilds it every
 * recomposition so the closures see fresh values, the chrome holds the one
 * stable State, and reads `.value` only INSIDE event handlers — never in
 * composition — so a playback-frame recomposition of the screen never changes
 * a chrome parameter.
 */
@Stable
internal class ChromeActions(
    val onBack: () -> Unit,
    val onExport: () -> Unit,
    val onTogglePlay: () -> Unit,
    /** One frame step; true when the playhead now rests on the end it walked into. */
    val onFrameStep: (TimelineFrameStep.Direction) -> Boolean,
    /** The single haptic tick for arriving at an end of the timeline. */
    val onBoundaryTick: () -> Unit,
    val onUndo: () -> Unit,
    val onRedo: () -> Unit,
    val onToggleTracks: () -> Unit,
    val onAdd: () -> Unit,
    /** WP 2.3: a LONG press on "+" — straight to the last used media type's panel. */
    val onAddQuick: () -> Unit,
    val onTool: (TimelineToolbarModel.Action) -> Unit,
)

/** The top bar's height. */
private val TopBarHeight = 56.dp

/** The Export pill's height (the reference's pill, a 40dp Material 3 button). */
private val ExportPillHeight = 40.dp

/** The transport row's height. */
private val TransportHeight = 56.dp

/** The big play/pause button. */
private val PlayButtonSize = 56.dp

/** The frame-step / undo / redo / density touch targets. */
private val TransportTarget = 48.dp

/** The round "+" at the clip end (the reference's blue add). */
private val AddButtonSize = 48.dp

/** Air between the last clip's end and the "+". */
private val AddButtonGap = 12.dp

/**
 * The top bar: back (the screen's save-and-close — the same behaviour as the
 * system back gesture) on the left, the white Export pill on the right.
 * Nothing else (the old frame counter lives in the playhead timecode; every
 * other old control moved to the transport row / toolbar).
 */
@Composable
internal fun TimelineTopBar(
    actions: State<ChromeActions>,
    modifier: Modifier = Modifier,
    // WP 5.5: the `Edit | Light` selector, centred between back and Export.
    center: @Composable () -> Unit = {},
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            // WP 7.2: a floor, not a cap — a large font grows the bar, never clips it.
            .heightIn(min = TopBarHeight)
            .padding(start = 4.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = { actions.value.onBack() }) {
            Icon(
                Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.timeline_back),
            )
        }
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) { center() }
        val exportName = stringResource(R.string.timeline_export)
        // The pill: onSurface fill with the surface colour as its text — white
        // on black in the fixed dark editor scheme. The visible word is the
        // short "Export"; the full "Export timeline" is the a11y name.
        Button(
            onClick = { actions.value.onExport() },
            modifier = Modifier
                .heightIn(min = ExportPillHeight)
                .semantics { contentDescription = exportName },
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.onSurface,
                contentColor = MaterialTheme.colorScheme.surface,
            ),
            contentPadding = PaddingValues(horizontal = 20.dp),
        ) {
            Text(
                text = stringResource(R.string.timeline_export_short),
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
            )
        }
    }
}

/**
 * The transport row, one 56dp line under the preview: the track-density
 * toggle on the left; frame-back, play/pause (56dp tonal) and frame-forward
 * centred; undo + redo on the right (dim when there is nothing to do — the
 * disabled IconButton look).
 */
@Composable
internal fun TimelineTransportRow(
    isPlaying: Boolean,
    canPlay: Boolean,
    hasClips: Boolean,
    canUndo: Boolean,
    canRedo: Boolean,
    compactTracks: Boolean,
    actions: State<ChromeActions>,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(TransportHeight)
            .padding(horizontal = 4.dp),
    ) {
        // Track density: the glyph shows the action the tap performs.
        IconButton(
            onClick = { actions.value.onToggleTracks() },
            enabled = hasClips,
            modifier = Modifier.align(Alignment.CenterStart),
        ) {
            Icon(
                painterResource(
                    if (compactTracks) R.drawable.ic_tracks_expand else R.drawable.ic_tracks_collapse,
                ),
                contentDescription = stringResource(
                    if (compactTracks) R.string.timeline_tracks_expand else R.string.timeline_tracks_compact,
                ),
            )
        }
        Row(
            modifier = Modifier.align(Alignment.Center),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FrameStepButton(
                direction = TimelineFrameStep.Direction.BACK,
                enabled = hasClips,
                iconRes = R.drawable.ic_frame_prev,
                description = stringResource(R.string.timeline_frame_prev),
                actions = actions,
            )
            // The transport (pause keeps the position; a fresh play at the very
            // end restarts from frame 0 — the screen's togglePlay).
            FilledTonalIconButton(
                onClick = { actions.value.onTogglePlay() },
                enabled = canPlay,
                modifier = Modifier
                    .padding(horizontal = 8.dp)
                    .size(PlayButtonSize),
            ) {
                if (isPlaying) {
                    Icon(
                        painterResource(R.drawable.ic_pause),
                        contentDescription = stringResource(R.string.timeline_pause),
                        modifier = Modifier.size(28.dp),
                    )
                } else {
                    Icon(
                        Icons.Filled.PlayArrow,
                        contentDescription = stringResource(R.string.timeline_play),
                        modifier = Modifier.size(28.dp),
                    )
                }
            }
            FrameStepButton(
                direction = TimelineFrameStep.Direction.FORWARD,
                enabled = hasClips,
                iconRes = R.drawable.ic_frame_next,
                description = stringResource(R.string.timeline_frame_next),
                actions = actions,
            )
        }
        Row(
            modifier = Modifier.align(Alignment.CenterEnd),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { actions.value.onUndo() }, enabled = canUndo) {
                Icon(
                    painterResource(R.drawable.ic_undo),
                    contentDescription = stringResource(R.string.timeline_undo),
                )
            }
            IconButton(onClick = { actions.value.onRedo() }, enabled = canRedo) {
                Icon(
                    painterResource(R.drawable.ic_redo),
                    contentDescription = stringResource(R.string.timeline_redo),
                )
            }
        }
    }
}

/**
 * A frame-step button: a tap steps ONE frame, holding repeats (the cadence is
 * [TimelineFrameStep.repeatIntervalMs]). Drawn as a 48dp round target with the
 * ambient ripple; the steps themselves run in [detectFrameStepHold]. Screen
 * readers get a plain button with the step as its click action (one frame per
 * activation — they cannot "hold").
 */
@Composable
private fun FrameStepButton(
    direction: TimelineFrameStep.Direction,
    enabled: Boolean,
    iconRes: Int,
    description: String,
    actions: State<ChromeActions>,
) {
    val interaction = remember { MutableInteractionSource() }
    val tint = if (enabled) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    }
    Box(
        modifier = Modifier
            .size(TransportTarget)
            .clip(CircleShape)
            .indication(interaction, LocalIndication.current)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                if (enabled) {
                    onClick(label = description) {
                        actions.value.onFrameStep(direction)
                        true
                    }
                } else {
                    disabled()
                }
            }
            .pointerInput(enabled, direction) {
                if (enabled) detectFrameStepHold(interaction, direction, actions)
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(iconRes),
            contentDescription = description,
            tint = tint,
        )
    }
}

/**
 * The hold gesture: the press steps once at once, then — only if the finger
 * stays down — waits [TimelineFrameStep.INITIAL_DELAY_MS], repeats at ~10/s,
 * and at 1.5 s held at ~20/s until the finger lifts or the gesture is
 * cancelled. The haptic rule is one tick on ARRIVING at an end
 * ([TimelineHaptics.shouldBoundaryTick]); the at-boundary state is local to
 * this press, so the repeat against the wall is silent.
 */
private suspend fun PointerInputScope.detectFrameStepHold(
    interaction: MutableInteractionSource,
    direction: TimelineFrameStep.Direction,
    actions: State<ChromeActions>,
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        down.consume()
        val press = PressInteraction.Press(down.position)
        interaction.tryEmit(press)
        var wasAtBoundary = false
        fun step() {
            val atBoundary = actions.value.onFrameStep(direction)
            if (TimelineHaptics.shouldBoundaryTick(wasAtBoundary, atBoundary)) {
                actions.value.onBoundaryTick()
            }
            wasAtBoundary = atBoundary
        }
        step()
        var heldMs = 0L
        var released = false
        while (!released) {
            val wait = TimelineFrameStep.repeatIntervalMs(heldMs)
            val lifted = withTimeoutOrNull(wait) {
                var event = awaitPointerEvent()
                event.changes.forEach { it.consume() }
                while (event.changes.any { it.pressed }) {
                    event = awaitPointerEvent()
                    event.changes.forEach { it.consume() }
                }
                true
            }
            if (lifted == true) {
                released = true
            } else {
                heldMs += wait
                step()
            }
        }
        interaction.tryEmit(PressInteraction.Release(press))
    }
}

/**
 * The round "+" at the END of the last video clip (the reference's blue
 * add): 48dp, [MaterialTheme.colorScheme.primary], [AddButtonGap] right of
 * the clip end, vertically centred on the video lane. It is a SIBLING of
 * the track surface (an overlay in the same box), not a child — so a touch on
 * it never reaches the surface's one gesture detector. Placed in its LAYOUT
 * phase from the playhead provider (scrolling re-places this node only, never
 * recomposes); when the clip end is not inside the viewport it lays out at
 * zero size — nothing drawn, nothing hit.
 *
 * Same action as the toolbar's Add: [ChromeActions.onAdd] (the media panel's
 * type picker); a LONG press is [ChromeActions.onAddQuick] (WP 2.3: the last
 * used type's panel directly), announced to TalkBack as the long-click action.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TimelineAddButton(
    endFrame: Double,
    videoLaneIndex: Int,
    rulerHeight: Dp,
    laneHeight: Dp,
    pxPerFrame: Float,
    playhead: () -> Double,
    actions: State<ChromeActions>,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val gapPx = with(density) { AddButtonGap.toPx() }
    val sizePx = with(density) { AddButtonSize.roundToPx() }
    val laneTopPx = with(density) {
        // + one LaneSpacing: the surface leaves that gap above the FIRST lane too (audit).
        rulerHeight.toPx() + LaneSpacing.toPx() +
            videoLaneIndex.coerceAtLeast(0) * (laneHeight + LaneSpacing).toPx()
    }
    val laneHeightPx = with(density) { laneHeight.toPx() }
    Layout(
        modifier = modifier,
        content = {
            // A round primary button with a long-press (WP 2.3): the stock
            // FilledIconButton has no long click, so the same shape/colors
            // ride a combinedClickable box.
            val quickLabel = stringResource(R.string.timeline_add_quick)
            Box(
                modifier = Modifier
                    .size(AddButtonSize)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
                    .combinedClickable(
                        role = Role.Button,
                        onLongClickLabel = quickLabel,
                        onLongClick = { actions.value.onAddQuick() },
                        onClick = { actions.value.onAdd() },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.Add,
                    contentDescription = stringResource(R.string.timeline_add),
                    tint = MaterialTheme.colorScheme.onPrimary,
                )
            }
        },
    ) { measurables, constraints ->
        val left = TimelineViewport.addButtonLeft(
            endFrame = endFrame,
            playhead = playhead(),
            centerX = constraints.maxWidth / 2f,
            pxPerFrame = pxPerFrame,
            viewportPx = constraints.maxWidth.toFloat(),
            gapPx = gapPx,
            sizePx = sizePx.toFloat(),
        )
        if (left == null || measurables.isEmpty()) {
            layout(constraints.maxWidth, constraints.maxHeight) {}
        } else {
            val placeable = measurables[0].measure(Constraints.fixed(sizePx, sizePx))
            val top = laneTopPx + (laneHeightPx - sizePx) / 2f
            layout(constraints.maxWidth, constraints.maxHeight) {
                placeable.place(left.roundToInt(), top.roundToInt())
            }
        }
    }
}
