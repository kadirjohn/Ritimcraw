package com.ritim.ritimcraw.ui.timeline

import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.horizontalScrollAxisRange
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.scrollBy
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.audio.AudioProject
import com.ritim.ritimcraw.data.audio.WaveformMapping
import com.ritim.ritimcraw.data.timeline.ClipAudioState
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineOps
import com.ritim.ritimcraw.data.timeline.TimelineTracks
import com.ritim.ritimcraw.data.timeline.TimelineOps.TrimEdge
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.StillClips
import com.ritim.ritimcraw.data.timeline.TrackKind
import com.ritim.ritimcraw.ui.theme.Tnum
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/*
 * TL-M4a: the timeline's SURFACE — the ruler + track lanes + the playhead
 * line as ONE composable with ONE pointer detector, laid out around the
 * CENTRE-FIXED playhead (TimelineViewport).
 *
 * WHY IT LIVES HERE, not in TimelineScreen: the screen is the state holder
 * (history, playback, zoom, selection); this file is the rendering and the
 * touch plumbing. The two meet through [TimelineSurface]'s parameters and
 * ONE [SurfaceActions] object behind a State.
 *
 * NO WIDE LAYOUT, ANYWHERE. Nothing here is laid out wider than the lane
 * viewport: a clip block is laid out as the viewport-CLIPPED SLICE of its
 * rectangle (TimelineViewport.clipRectOnScreen) and draws its filmstrip /
 * caption strips / border relative to the slice. A 64dp/frame × 1h clip is
 * tens of millions of px of block; the widest Modifier.width / layout size
 * produced is the viewport, far below Compose's ~262143px ceiling.
 *
 * RECOMPOSITION DISCIPLINE (the playhead moves EVERY frame during playback):
 * the playhead frame is only ever read through the stable `playhead`
 * provider, and only in the layout / placement / draw phases —
 *  - a block's slice is computed in its Layout measure block and its
 *    graphicsLayer/draw lambdas (state reads there re-run THAT phase for
 *    that node, never composition);
 *  - which clips are COMPOSED is a function of a coarse BUCKET
 *    (TimelineViewport.windowBucket, half a viewport wide) held in a
 *    derivedStateOf: the composed set — and every lane/block recomposition —
 *    changes once per half-screen of travel, not once per frame, and the
 *    window always covers the visible range plus a margin (so a block
 *    composes, and decodes its filmstrip, before it scrolls in).
 * Block recompositions therefore do NOT scale with the playback frame
 * count; only draw/layout of the few visible blocks does. (Device-
 * measured 60fps with 30+ clips is a TODO for the owner's device pass.)
 */

/**
 * The ruler band's MINIMUM height: tall enough for the playhead's 22sp bold
 * timecode (titleLarge, TL-S1) at the default font scale. The real height is
 * [rememberRulerHeight] — it GROWS with the measured timecode line at a big
 * font scale (TL-M4a follow-up F8: a fixed 36dp clipped it at fontScale 2.0).
 */
internal val RulerMinHeight = 36.dp

/** Air kept above + below the measured timecode line inside the ruler band. */
private val RulerTextPadding = 8.dp

/** Vertical gap between the ruler and the lanes (and between lanes). */
internal val LaneSpacing = 4.dp

/**
 * The trim handle's grab zone, TOTAL width (TL-M4a, the owner's 48dp):
 * half outside the SELECTED clip's edge, half inside (inward reach capped
 * for narrow clips — TimelineGestures.edgeHit).
 */
internal val TrimHitZone = 48.dp

/** One waveform column's width (WP 4.5): ~2 px on a phone, crisp and cheap. */
private val WaveformColumn = 1.dp

/** A clip block's corner radius. */
private val BlockCorner = 8.dp

/**
 * The window used before the lane's real viewport width is measured (first
 * composition). No phone/tablet viewport is wider than this; the measured
 * width replaces it from the next frame.
 */
private const val FALLBACK_VIEWPORT_PX = 4096f

/**
 * The gap kept between two adjacent major labels, in dp (the spacing budget
 * is the MEASURED label width of each regime plus this gutter — a plain
 * `0:05` needs a fraction of what `0:00.33` does). 16dp reads as clear air
 * at labelSmall.
 */
private val MajorLabelGutter = 16.dp

/**
 * The smallest on-screen distance between two minor DOTS, in dp. Dots need
 * more air than the old tick lines did (6dp): at the usual label spacing
 * this leaves one dot between labels (the Premiere look), and more only
 * when there is genuinely room.
 */
private val MinorTickSpacing = 24.dp

/** A minor dot's radius (a 2.5dp circle). */
private val MinorDotRadius = 1.25.dp

/**
 * TL-S1: how far a ruler label / dot travels, from the point it would have
 * been cut, while it fades 1 -> 0 on approach to the playhead timecode (or the
 * pinned total). A smoothstep of the distance — see [TimelineViewport.bandFade].
 */
private val RulerFadeWidth = 40.dp

/** The playhead line's thickness and the round head's diameter. */
private val PlayheadLineWidth = 2.dp
private val PlayheadHeadSize = 6.dp

/** Horizontal air around the pinned total-duration read-out. */
private val TotalTimecodePadding = 8.dp

/** Gap between the playhead timecode's `M:SS` and its small frame field. */
private val TimecodeFieldGap = 4.dp

/**
 * The VIDEO and AUDIO tracks in stacking order — v1's rendered rows
 * (TEXT is the documented carve-out, see TimelineScreen KDoc).
 */
internal fun timelineTracks(project: TimelineProject) =
    project.tracks
        .filter { it.kind == TrackKind.VIDEO || it.kind == TrackKind.AUDIO }
        .sortedBy { it.index }

/**
 * A set of keys whose membership is OBSERVABLE snapshot state (TL-M4a
 * follow-up F2): the filmstrip decode lock. Compose runtime 1.7 (this BOM)
 * has no mutableStateSetOf, so the set is a MutableSet view over a
 * snapshot-state map — `contains` reads the map, so a `snapshotFlow` over it
 * re-evaluates when the key is added or removed. Mutated on the main thread
 * only (the effects run there), so add-if-absent needs no further locking.
 */
internal class SnapshotKeySet : AbstractMutableSet<String>() {
    private val map = mutableStateMapOf<String, Boolean>()
    override val size: Int get() = map.size
    override fun add(element: String): Boolean = map.put(element, true) == null
    override fun remove(element: String): Boolean = map.remove(element) != null
    override fun contains(element: String): Boolean = map.containsKey(element)
    override fun clear() = map.clear()
    override fun iterator(): MutableIterator<String> = map.keys.iterator()
}

/**
 * The ruler band's real height (TL-M4a follow-up F8): at least [RulerMinHeight],
 * more when the playhead timecode's measured line (a big font scale) needs it
 * — [TimelineGeometry.rulerHeightPx]. Re-measured when the style, density or
 * font scale changes; the screen and the surface share this ONE value (the
 * pinned header spacer, the hit test and the surface layout must agree).
 */
@Composable
internal fun rememberRulerHeight(): Dp {
    val measurer = rememberTextMeasurer(cacheSize = 4)
    val density = LocalDensity.current
    val style = playheadMainStyle()
    return remember(style, density.density, density.fontScale) {
        val textPx = measurer.measure("0", style).size.height.toFloat()
        val px = TimelineGeometry.rulerHeightPx(
            textHeightPx = textPx,
            minPx = with(density) { RulerMinHeight.toPx() },
            paddingPx = with(density) { RulerTextPadding.toPx() },
        )
        with(density) { px.toDp() }
    }
}

// ---------------------------------------------------------------------------
// The surface
// ---------------------------------------------------------------------------

/**
 * Everything the ONE gesture detector calls back into the screen for. A
 * single object behind a State ([TimelineSurface]'s `actions`): the screen
 * rebuilds it on every recomposition (so the closures see fresh values) and
 * updates the State; the surface holds the one stable State, so its
 * parameters never change just because the screen recomposed.
 */
@Stable
internal class SurfaceActions(
    val hitTest: (x: Float, y: Float) -> TimelineGestures.Target,
    val isSelected: (clipId: String?) -> Boolean,
    /**
     * Returns true when this touch STOPPED a running fling/seek: that
     * touch is a "catch" (audit F4), never a tap — the surface must not
     * also select a clip or seek where the finger landed.
     */
    val onTouchDown: () -> Boolean,
    val onTap: (action: TimelineGestures.Action, target: TimelineGestures.Target, x: Float) -> Unit,
    val onLongPress: (target: TimelineGestures.Target, x: Float) -> Unit,
    val onScrubStart: () -> Unit,
    val onScrub: (dxPx: Float) -> Unit,
    val onScrubEnd: (velocityPxPerSec: Float) -> Unit,
    val onMoveDrag: (clipId: String, fingerX: Float, fingerY: Float) -> Unit,
    val onTrimStart: (clipId: String, edge: TrimEdge) -> Unit,
    val onTrimDrag: (clipId: String, edge: TrimEdge, dxPx: Float) -> Unit,
    val onGestureEnd: (token: String) -> Unit,
    val onGestureCancel: (token: String) -> Unit,
    val onPinchStart: () -> Unit,
    val onPinch: (factor: Float) -> Unit,
    /**
     * TL-M4a follow-up F6: an accessibility (TalkBack) scroll of [dxPx] px
     * (positive = forward in time). True when the playhead moved.
     */
    val onScrollBy: (dxPx: Float) -> Boolean,
    /**
     * TL-M4a follow-up F6: the trim handles' accessibility action — bring
     * [edge] of clip [clipId] to the playhead (the toolbar's trim tools, so a
     * TalkBack user trims without dragging). True when an edit was applied.
     */
    val onTrimToPlayhead: (clipId: String, edge: TrimEdge) -> Boolean,
    /**
     * WP 7.2: a clip block's accessibility action (select, split, delete,
     * one-frame trim/move) — gesture-free editing for TalkBack. True when the
     * action did something.
     */
    val onClipAction: (clipId: String, action: ClipA11yAction) -> Boolean = { _, _ -> false },
    /** WP 2.3: a drag from the selected transition chip's edge handle starts / moves (finger x). */
    val onTransitionResizeStart: (transitionId: String, atStart: Boolean) -> Unit = { _, _ -> },
    val onTransitionResize: (transitionId: String, atStart: Boolean, fingerX: Float) -> Unit = { _, _, _ -> },
    /** WP 2.3: a long press released on a clip's open edge (a selected clip's trim zone): the fade menu. */
    val onEdgeLongPress: (slot: TransitionSlot) -> Unit = {},
    /** WP 2.3: a transition chip's TalkBack action. True when it did something. */
    val onTransitionA11y: (transitionId: String, action: TransitionA11yAction) -> Boolean = { _, _ -> false },
)

/** WP 7.2: the clip block's TalkBack actions (docs/TRACKS.md §Erişilebilirlik). */
internal enum class ClipA11yAction {
    SELECT, SPLIT, DELETE,
    TRIM_START_BACK, TRIM_START_FORWARD, TRIM_END_BACK, TRIM_END_FORWARD,
    MOVE_BACK, MOVE_FORWARD,
    // WP 2.3: transitions from the clip's node (gesture-free).
    TRANSITION_AFTER, FADE_IN, FADE_OUT,
}

/**
 * The ruler + lanes + playhead line around the centre-fixed playhead.
 * [playhead] is the stable frame provider (read only in layout/draw);
 * [project] is the project to RENDER (the drag preview during a gesture).
 * The playhead line is drawn over the rows with NO gesture handlers of its
 * own — every touch is the one detector on this Box's modifier chain.
 */
@Composable
internal fun TimelineSurface(
    project: TimelineProject,
    selectedClipId: String?,
    pxPerFrame: Float,
    viewportPx: Int,
    rulerHeight: Dp,
    laneHeight: Dp,
    playhead: () -> Double,
    sourceNames: Map<String, String>,
    filmstripCache: SnapshotStateMap<String, ImageBitmap>,
    filmstripInFlight: SnapshotKeySet,
    sourceThumbnailAt: (String) -> String?,
    actions: State<SurfaceActions>,
    onViewportChanged: (Int) -> Unit,
    modifier: Modifier = Modifier,
    // WP 4.5: the audio blocks' waveforms (none by default) and the clip
    // audio rows whose gain scales them / whose mute dims them.
    waveforms: TimelineWaveforms = TimelineWaveforms.None,
    audioProject: AudioProject = AudioProject(),
    // WP 3.1: the audio section's vertical scroll, SHARED with the header column
    // (the header column takes the swipe; the lanes only follow).
    audioScroll: ScrollState = rememberScrollState(),
    // WP 1.6: per-source offline look (docs/OFFLINE_MEDIA.md); the clip's length/place never change.
    offline: Map<String, ClipOffline> = emptyMap(),
    // WP 2.3: the selected transition chip (its edge handles show).
    selectedTransitionId: String? = null,
    // WP 3.2: the video track a running move drag drops onto (outlined), or null.
    dropTrackId: String? = null,
) {
    val length = TimelineOps.resolveLength(project)
    val fps = project.output.fps
    // WP 5.4: the title rows sit on top of the fixed video rows.
    val videoRows = remember(project) { TimelineTracks.topRows(project) }
    val audioRows = remember(project) { TimelineTracks.audioRows(project) }
    val scrollLabel = stringResource(R.string.timeline_scroll)
    // The total readout yields to the playhead timecode when a big font makes
    // the two collide (F8). Measured widths of the real strings; tnum digits
    // make the playhead's widest form the timeline's own end timecode.
    val readouts = rememberReadoutBands(length, fps)
    val gutterPx = with(LocalDensity.current) { MajorLabelGutter.toPx() }
    val showTotal = TimelineViewport.totalTimecodeFits(
        viewportPx.toFloat(), readouts.playheadHalfPx, readouts.totalBandPx, gutterPx,
    )
    Box(
        modifier = modifier
            .clipToBounds()
            .onSizeChanged { onViewportChanged(it.width) }
            // F6: TalkBack scrolls the timeline by moving the playhead (the
            // scroll position IS the playhead). Values are read lazily in the
            // semantics phase — never a recomposition per frame.
            .semantics {
                horizontalScrollAxisRange = ScrollAxisRange(
                    value = { playhead().toFloat() },
                    maxValue = { length.toFloat() },
                )
                scrollBy(label = scrollLabel) { dx, _ -> actions.value.onScrollBy(dx) }
            }
            .pointerInput(Unit) { detectTimelineGestures(actions) },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(LaneSpacing)) {
            TimelineRuler(
                lengthFrames = length,
                fps = fps,
                pxPerFrame = pxPerFrame,
                playhead = playhead,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(rulerHeight),
            )
            @Composable
            fun lane(row: TimelineTracks.Row) {
                val track = (row as? TimelineTracks.Row.Real)?.track
                val dimmed = track != null &&
                    ((row.kind != TrackKind.AUDIO && track.hidden) || (row.kind == TrackKind.AUDIO && track.muted))
                key(track?.id ?: "virtual-${row.ordinal}") {
                    TimelineTrackLane(
                        clips = remember(project, track?.id) {
                            track?.let { TimelineGeometry.trackClips(project, it.id) } ?: emptyList()
                        },
                        trackKind = row.kind,
                        pxPerFrame = pxPerFrame,
                        viewportPx = viewportPx,
                        laneHeight = laneHeight,
                        playhead = playhead,
                        fps = project.output.rate,
                        selectedClipId = selectedClipId,
                        sourceNames = sourceNames,
                        filmstripCache = filmstripCache,
                        filmstripInFlight = filmstripInFlight,
                        sourceThumbnailAt = sourceThumbnailAt,
                        actions = actions,
                        waveforms = waveforms,
                        audioProject = audioProject,
                        dimmed = dimmed,
                        offline = offline,
                        transitions = if (track != null && row.kind == TrackKind.VIDEO) {
                            remember(project, track.id) {
                                LaneTransitions(
                                    project,
                                    TransitionUi.chips(project, track.id),
                                    TransitionUi.bareCuts(project, track.id),
                                )
                            }
                        } else {
                            null
                        },
                        selectedTransitionId = selectedTransitionId,
                        dropTarget = track != null && track.id == dropTrackId,
                    )
                }
            }
            // WP 3.1: video rows fixed at the top; the audio rows scroll vertically with
            // the header column (same ScrollState, input taken only by the header column).
            videoRows.forEach { lane(it) }
            Box(Modifier.weight(1f, fill = false).audioSection(laneHeight)) {
                Column(
                    Modifier.verticalScroll(audioScroll, enabled = false),
                    verticalArrangement = Arrangement.spacedBy(LaneSpacing),
                ) {
                    audioRows.forEach { lane(it) }
                }
            }
            Spacer(Modifier.height(AddTrackRowHeight))
        }
        // The playhead read-out + the pinned total duration, in the ruler
        // band: real Text (readable by screen readers), centred on / pinned
        // to the viewport — never positioned from state.
        PlayheadTimecode(
            playhead = playhead,
            fps = fps,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .height(rulerHeight),
        )
        if (showTotal) {
            TotalTimecode(
                lengthFrames = length,
                fps = fps,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .height(rulerHeight),
            )
        }
        // The playhead line: always at the viewport's centre, so it needs no
        // state at all (and is never recomposed by playback). Drawn OVER the
        // rows with NO gesture handlers — touches fall through to the one
        // detector. Thin, full lane height, with a small round head where it
        // leaves the ruler band.
        val playheadColor = MaterialTheme.colorScheme.onSurface
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = rulerHeight - PlayheadHeadSize / 2)
                .width(PlayheadLineWidth)
                .fillMaxHeight()
                .background(playheadColor),
        )
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = rulerHeight - PlayheadHeadSize)
                .size(PlayheadHeadSize)
                .background(playheadColor, CircleShape),
        )
    }
}

/**
 * The measured widths of the two ruler-band readouts, in px (F8): half of the
 * playhead timecode (its widest plausible form: the timeline's own END
 * timecode — tnum digits are all one width — plus the frame field) and the
 * whole pinned total (text + its horizontal padding). Re-measured per
 * length/fps/style/font scale, never per frame.
 */
private class ReadoutBands(val playheadHalfPx: Float, val totalBandPx: Float)

@Composable
private fun rememberReadoutBands(lengthFrames: Double, fps: Int): ReadoutBands {
    val measurer = rememberTextMeasurer(cacheSize = 8)
    val density = LocalDensity.current
    val mainStyle = playheadMainStyle()
    val frameStyle = playheadFrameStyle()
    val totalStyle = totalTimecodeStyle()
    return remember(lengthFrames, fps, mainStyle, frameStyle, totalStyle, density.density, density.fontScale) {
        val end = TimelineGeometry.timecodeParts(lengthFrames, fps)
        val playheadWidth = measurer.measure(end.main, mainStyle).size.width +
            with(density) { TimecodeFieldGap.toPx() } +
            measurer.measure(end.frames, frameStyle).size.width
        val totalWidth = measurer.measure(end.main + " " + end.frames, totalStyle).size.width +
            with(density) { (TotalTimecodePadding * 2).toPx() }
        ReadoutBands(playheadHalfPx = playheadWidth / 2f, totalBandPx = totalWidth.toFloat())
    }
}

/** The playhead timecode's bold `M:SS` (tnum: the digits never jump). */
@Composable
private fun playheadMainStyle(): TextStyle =
    MaterialTheme.typography.titleLarge.merge(Tnum).copy(fontWeight = FontWeight.Bold)

/** The playhead timecode's small, quiet frame field. */
@Composable
private fun playheadFrameStyle(): TextStyle = MaterialTheme.typography.labelLarge.merge(Tnum)

/** The pinned total duration: not bold, faded. */
@Composable
private fun totalTimecodeStyle(): TextStyle = MaterialTheme.typography.labelMedium.merge(Tnum)

/** The ruler's own labels (soft: the playhead timecode is the loud one). */
@Composable
private fun rulerLabelStyle(): TextStyle = MaterialTheme.typography.labelSmall.merge(Tnum)

/**
 * The playhead's frame-accurate timecode above the line: a bold `M:SS`
 * with a small `ff` frame field beside it — shown at EVERY zoom (the
 * playhead read-out is the frame-accurate tool; the sub-second rule is the
 * ruler labels'). Real, readable text with a spoken description. It reads
 * the playhead through a derivedStateOf of the WHOLE frame, so this one
 * leaf recomposes when the frame changes (per frame while playing) and
 * nothing else does.
 */
@Composable
private fun PlayheadTimecode(
    playhead: () -> Double,
    fps: Int,
    modifier: Modifier = Modifier,
) {
    val wholeFrame by remember(playhead) { derivedStateOf { Math.round(playhead()) } }
    val parts = remember(wholeFrame, fps) {
        TimelineGeometry.timecodeParts(wholeFrame.toDouble(), fps)
    }
    val description = stringResource(R.string.timeline_playhead_timecode, parts.main, parts.frames)
    Row(
        modifier = modifier.semantics(mergeDescendants = true) { contentDescription = description },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = parts.main,
            style = playheadMainStyle(),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
        )
        Spacer(Modifier.width(TimecodeFieldGap))
        Text(
            text = parts.frames,
            style = playheadFrameStyle(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

/** The timeline's total duration, pinned to the ruler band's right end. */
@Composable
private fun TotalTimecode(
    lengthFrames: Double,
    fps: Int,
    modifier: Modifier = Modifier,
) {
    val parts = remember(lengthFrames, fps) { TimelineGeometry.timecodeParts(lengthFrames, fps) }
    val description = stringResource(R.string.timeline_total_timecode, parts.main, parts.frames)
    Row(
        modifier = modifier
            .semantics(mergeDescendants = true) { contentDescription = description }
            .padding(horizontal = TotalTimecodePadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = parts.main + " " + parts.frames,
            style = totalTimecodeStyle(),
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            maxLines = 1,
        )
    }
}

// ---------------------------------------------------------------------------
// The ONE gesture detector (decision table: TimelineGestures)
// ---------------------------------------------------------------------------

/**
 * The long-press timer (the owner's "≥ ~350 ms"): a press on a clip BODY
 * that stays within the touch slop this long becomes a clip MOVE (with the
 * LongPress haptic); a drag that starts earlier is a scrub.
 */
private const val LongPressMs = 350L

/**
 * The single pointer detector: ONE hit test at pointer-down, then it feeds
 * facts (fingers down, past the touch slop, long-press timer fired) into
 * [TimelineGestures.classify] and drives the matching [SurfaceActions].
 * It replaces the nested pointerInputs (a body drag, two trim drags, a ruler
 * scrub, a scroll and a pinch detector racing for the same finger).
 *
 *  - a second finger at any time → the running move/trim is CANCELLED
 *    (no undo step) / the scrub settles, and the gesture becomes a pinch
 *    until every finger is up (the leftover finger cannot start anything);
 *  - the detector keys on Unit and reads `actions.value` per call, so a
 *    zoom step or an edit never tears an in-flight gesture down;
 *  - every handled change is CONSUMED.
 */
private suspend fun PointerInputScope.detectTimelineGestures(actions: State<SurfaceActions>) {
    val slop = viewConfiguration.touchSlop
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val caughtMotion = actions.value.onTouchDown()
        val target = actions.value.hitTest(down.position.x, down.position.y)
        val selected = actions.value.isSelected(target.clipId)
        val tracker = VelocityTracker()
        tracker.addPosition(down.uptimeMillis, down.position)
        val deadline = down.uptimeMillis + LongPressMs
        var lastT = down.uptimeMillis
        var lastX = down.position.x
        var action: TimelineGestures.Action? = null
        var token: String? = null
        // WP 2.3: the long-press timer fired on a selected clip's open edge (trim zone):
        // a release without moving opens the fade menu; a drag still trims.
        var edgeHeld = false
        while (true) {
            // Only a clip BODY waits for the long-press timer — and (WP 2.3) an open clip edge.
            val waiting = action == null && !edgeHeld &&
                (target.hit == TimelineGestures.Hit.BODY || target.edgeSlot != null)
            val event: PointerEvent? = if (waiting) {
                withTimeoutOrNull((deadline - lastT).coerceAtLeast(1L)) { awaitPointerEvent() }
            } else {
                awaitPointerEvent()
            }
            if (event == null) {
                // The timer fired with the finger still down and within slop.
                if (target.hit != TimelineGestures.Hit.BODY) {
                    edgeHeld = true
                    continue
                }
                val clipId = target.clipId ?: return@awaitEachGesture
                action = TimelineGestures.classify(target.hit, selected, true, 1, false)
                token = "m:$clipId"
                actions.value.onLongPress(target, lastX)
                continue
            }
            if (event.changes.count { it.pressed } >= 2) {
                cancelActive(actions.value, action, token)
                pinchLoop(actions.value, event)
                return@awaitEachGesture
            }
            val change = event.changes.firstOrNull { it.id == down.id }
            if (change == null) {
                cancelActive(actions.value, action, token)
                return@awaitEachGesture
            }
            lastT = change.uptimeMillis
            lastX = change.position.x
            tracker.addPosition(change.uptimeMillis, change.position)
            if (!change.pressed) {
                val a = actions.value
                when (action) {
                    TimelineGestures.Action.Scrub -> a.onScrubEnd(tracker.calculateVelocity().x)
                    TimelineGestures.Action.MoveClip, is TimelineGestures.Action.Trim,
                    is TimelineGestures.Action.TransitionResize,
                    -> a.onGestureEnd(token ?: "")
                    // WP 2.3: a held open edge released in place: the fade menu.
                    null -> if (edgeHeld && target.edgeSlot != null) {
                        a.onEdgeLongPress(target.edgeSlot)
                    } else if (!caughtMotion) a.onTap(
                        TimelineGestures.classify(target.hit, selected, false, 1, false),
                        target,
                        down.position.x,
                    )
                    else -> Unit
                }
                return@awaitEachGesture
            }
            when (val act = action) {
                null -> {
                    val total = change.position - down.position
                    if (total.getDistance() > slop) {
                        val decided = TimelineGestures.classify(target.hit, selected, false, 1, true)
                        action = decided
                        val a = actions.value
                        when (decided) {
                            TimelineGestures.Action.Scrub -> {
                                a.onScrubStart()
                                a.onScrub(total.x)
                            }
                            is TimelineGestures.Action.Trim -> {
                                val id = target.clipId ?: ""
                                token = "t:$id:${decided.edge.name}"
                                a.onTrimStart(id, decided.edge)
                                a.onTrimDrag(id, decided.edge, total.x)
                            }
                            is TimelineGestures.Action.TransitionResize -> {
                                val id = target.transitionId ?: ""
                                token = "x:$id"
                                a.onTransitionResizeStart(id, decided.atStart)
                                a.onTransitionResize(id, decided.atStart, change.position.x)
                            }
                            else -> Unit
                        }
                        change.consume()
                    }
                }
                TimelineGestures.Action.Scrub -> {
                    actions.value.onScrub(change.positionChange().x)
                    change.consume()
                }
                TimelineGestures.Action.MoveClip -> {
                    actions.value.onMoveDrag(target.clipId ?: "", change.position.x, change.position.y)
                    change.consume()
                }
                is TimelineGestures.Action.Trim -> {
                    actions.value.onTrimDrag(target.clipId ?: "", act.edge, change.positionChange().x)
                    change.consume()
                }
                is TimelineGestures.Action.TransitionResize -> {
                    actions.value.onTransitionResize(target.transitionId ?: "", act.atStart, change.position.x)
                    change.consume()
                }
                else -> Unit
            }
        }
    }
}

/** A running move/trim is discarded (no undo step), a running scrub settles. */
private fun cancelActive(a: SurfaceActions, action: TimelineGestures.Action?, token: String?) {
    when (action) {
        TimelineGestures.Action.Scrub -> a.onScrubEnd(0f)
        TimelineGestures.Action.MoveClip, is TimelineGestures.Action.Trim,
        is TimelineGestures.Action.TransitionResize,
        -> token?.let { a.onGestureCancel(it) }
        else -> Unit
    }
}

/**
 * Two or more fingers: zoom by the pointer spread (the playhead is the
 * anchor — the centroid is deliberately ignored) and CONSUME everything
 * until every finger is up, so the finger left over after a pinch cannot
 * start a scrub or a drag.
 */
private suspend fun androidx.compose.ui.input.pointer.AwaitPointerEventScope.pinchLoop(
    a: SurfaceActions,
    first: PointerEvent,
) {
    a.onPinchStart()
    var event = first
    while (true) {
        val zoom = event.calculateZoom()
        if (zoom != 1f && zoom.isFinite()) a.onPinch(zoom)
        event.changes.forEach { it.consume() }
        if (event.changes.none { it.pressed }) break
        event = awaitPointerEvent()
    }
}

// ---------------------------------------------------------------------------
// Ruler (TL-17) around the centre-fixed playhead
// ---------------------------------------------------------------------------

/**
 * The ruler's label/step plan: a function of the SCALE (not the playhead),
 * so it is computed once per zoom/length in composition and the per-frame
 * draw below only walks ticks. [playheadHalfPx] / [totalBandPx] are the
 * measured widths of the two read-outs the ruler's own labels must not
 * collide with.
 */
private class RulerPlan(
    val step: Int,
    val style: TimelineGeometry.RulerLabelStyle,
    val divisions: Int,
    val marginPx: Float,
    val playheadHalfPx: Float,
    val totalBandPx: Float,
)

/**
 * The time ruler, Premiere-style (TL-M4a): NO tick lines — a soft
 * (onSurfaceVariant @ 0.6) time LABEL at each major and a small round DOT at
 * each minor. The label rules are the TL-M3 ones untouched (TIME-ALIGNED
 * majors on round second/minute boundaries; far/mid zoom `M:SS` /
 * `H:MM:SS` with NO fractional field; the centisecond field ONLY when the
 * step is below one second — TimelineGeometry.labelStyleFor), with the
 * spacing budget the MEASURED widest label + a gutter. A label (or dot)
 * approaching the playhead's own timecode, or the pinned total duration at
 * the right end, FADES out smoothly with its distance to that readout (TL-S1: TimelineViewport.bandFade, smoothstep; fully faded =
 * not measured, not drawn). One Canvas paints only the
 * VISIBLE window around the centre-fixed playhead
 * (TimelineViewport.visibleFrameRange), walking the ticks with the
 * allocation-free TimelineGeometry.forEachRulerTick. No gesture handlers: a
 * tap/drag on the ruler is the surface's one detector (Hit.RULER).
 */
@Composable
private fun TimelineRuler(
    lengthFrames: Double,
    fps: Int,
    pxPerFrame: Float,
    playhead: () -> Double,
    modifier: Modifier = Modifier,
) {
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
    val dotColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    val labelStyle = rulerLabelStyle()
    val mainStyle = playheadMainStyle()
    val frameStyle = playheadFrameStyle()
    val totalStyle = totalTimecodeStyle()
    val textMeasurer = rememberTextMeasurer(cacheSize = 64)
    val density = LocalDensity.current
    val gutterPx = with(density) { MajorLabelGutter.toPx() }
    val minMinorPx = with(density) { MinorTickSpacing.toPx() }
    val dotRadiusPx = with(density) { MinorDotRadius.toPx() }
    val fadePx = with(density) { RulerFadeWidth.toPx() }
    val fieldGapPx = with(density) { TimecodeFieldGap.toPx() }
    val totalPaddingPx = with(density) { (TotalTimecodePadding * 2).toPx() }
    val plan = remember(
        pxPerFrame, fps, lengthFrames, labelStyle, mainStyle, frameStyle, totalStyle,
        gutterPx, minMinorPx, fieldGapPx, totalPaddingPx,
    ) {
        // Per-style spacing budget = measured widest label + gutter,
        // memoised for this plan (a handful of styles, ~16 candidates).
        val widths = HashMap<TimelineGeometry.RulerLabelStyle, Float>()
        val minMajorPxFor: (TimelineGeometry.RulerLabelStyle) -> Float = { style ->
            widths.getOrPut(style) {
                val sample = TimelineGeometry.timeLabelText(
                    (3600.0 + 11 * 60 + 11) * fps.coerceAtLeast(1) + 0.0,
                    fps,
                    style,
                )
                textMeasurer.measure(sample, labelStyle).size.width + gutterPx
            }
        }
        val step = TimelineGeometry.majorStepFramesFor(pxPerFrame, fps, lengthFrames, minMajorPxFor)
        val style = TimelineGeometry.labelStyleFor(step, fps, lengthFrames)
        // The playhead timecode's widest plausible shape: its hour form on
        // an hour-long timeline, else M:SS — main + gap + frame field.
        val frameSample = "0".repeat(TimelineGeometry.frameDigits(fps))
        val mainSample = if (style.showHours) "00:00:00" else "00:00"
        val playheadWidth = textMeasurer.measure(mainSample, mainStyle).size.width +
            fieldGapPx + textMeasurer.measure(frameSample, frameStyle).size.width
        val totalText = TimelineGeometry.timecodeText(lengthFrames, fps)
        RulerPlan(
            step = step,
            style = style,
            divisions = TimelineGeometry.minorDivisionsFor(step, pxPerFrame, minMinorPx),
            marginPx = minMajorPxFor(style),
            playheadHalfPx = playheadWidth / 2f,
            totalBandPx = textMeasurer.measure(totalText, totalStyle).size.width + totalPaddingPx,
        )
    }
    Canvas(modifier) {
        val centerX = size.width / 2f
        val ph = playhead() // draw-scope read: re-draws on every playhead change only
        val window = TimelineViewport.visibleFrameRange(ph, size.width, pxPerFrame, plan.marginPx)
        val midY = size.height / 2f
        val playheadLeft = centerX - plan.playheadHalfPx
        val playheadRight = centerX + plan.playheadHalfPx
        val totalLeft = size.width - plan.totalBandPx
        TimelineGeometry.forEachRulerTick(
            lengthFrames, plan.step, plan.divisions, window.start, window.end,
        ) { frame, major ->
            val x = TimelineViewport.frameToScreenX(frame, ph, centerX, pxPerFrame)
            if (major) {
                // TL-S1: the label's opacity is a smooth function of its distance
                // to the playhead timecode / total band. PRE-check with a
                // zero-width label (the most visible shape: a wider label only
                // fades sooner): faded out even then -> neither measured nor drawn.
                if (rulerFade(x, 0f, playheadLeft, playheadRight, totalLeft, size.width, gutterPx, fadePx) <= 0f) {
                    return@forEachRulerTick
                }
                // tnum labels (DESIGN.md Typography): digits never reflow.
                val label = textMeasurer.measure(
                    TimelineGeometry.timeLabelText(frame, fps, plan.style),
                    labelStyle,
                )
                val half = label.size.width / 2f
                val fade = rulerFade(x, half, playheadLeft, playheadRight, totalLeft, size.width, gutterPx, fadePx)
                if (fade > 0f) {
                    drawText(
                        label,
                        color = labelColor.copy(alpha = labelColor.alpha * fade),
                        topLeft = Offset(x - half, midY - label.size.height / 2f),
                    )
                }
            } else {
                val fade = rulerFade(
                    x, dotRadiusPx, playheadLeft, playheadRight, totalLeft, size.width, dotRadiusPx * 2, fadePx,
                )
                if (fade > 0f) {
                    drawCircle(dotColor.copy(alpha = dotColor.alpha * fade), dotRadiusPx, Offset(x, midY))
                }
            }
        }
    }
}

/** The lesser of the two readout bands' fades (TL-S1): 0 blocked, 1 clear. */
private fun rulerFade(
    center: Float,
    half: Float,
    playheadLeft: Float,
    playheadRight: Float,
    totalLeft: Float,
    totalRight: Float,
    gutterPx: Float,
    fadePx: Float,
): Float = minOf(
    TimelineViewport.bandFade(center, half, playheadLeft, playheadRight, gutterPx, fadePx),
    TimelineViewport.bandFade(center, half, totalLeft, totalRight, gutterPx, fadePx),
)

// ---------------------------------------------------------------------------
// Lane + clip block (TL-03), virtualised
// ---------------------------------------------------------------------------

/**
 * One track's lane: ONLY the clips whose time range intersects the
 * composed window are composed (see the file comment, RECOMPOSITION
 * DISCIPLINE). The window is a function of the playhead's coarse BUCKET
 * (half a viewport) read through derivedStateOf, so playback — which moves
 * the playhead every frame — recomposes this lane once per half-screen of
 * travel, never per frame. The lane has no gesture handlers: the surface's
 * one detector owns every touch.
 */
@Composable
private fun TimelineTrackLane(
    clips: List<TimelineClip>,
    trackKind: TrackKind,
    pxPerFrame: Float,
    viewportPx: Int,
    laneHeight: Dp,
    playhead: () -> Double,
    fps: com.ritim.ritimcraw.data.timeline.FrameRate,
    selectedClipId: String?,
    sourceNames: Map<String, String>,
    filmstripCache: SnapshotStateMap<String, ImageBitmap>,
    filmstripInFlight: SnapshotKeySet,
    sourceThumbnailAt: (String) -> String?,
    actions: State<SurfaceActions>,
    waveforms: TimelineWaveforms,
    audioProject: AudioProject,
    dimmed: Boolean = false,
    offline: Map<String, ClipOffline> = emptyMap(),
    transitions: LaneTransitions? = null,
    selectedTransitionId: String? = null,
    dropTarget: Boolean = false,
) {
    val vp = if (viewportPx > 0) viewportPx.toFloat() else FALLBACK_VIEWPORT_PX
    val dropColor = MaterialTheme.colorScheme.primary
    val stepFrames = (vp / 2f / pxPerFrame).toDouble()
    val bucket by remember(stepFrames) {
        derivedStateOf { TimelineViewport.windowBucket(playhead(), stepFrames) }
    }
    val composed = remember(clips, bucket, stepFrames, vp, pxPerFrame) {
        // A quarter viewport of margin each side on top of the bucket's own
        // half-step slack: a block is composed (and its filmstrip decoded)
        // BEFORE it scrolls into view.
        val window = TimelineViewport.composeWindow(bucket, stepFrames, vp, pxPerFrame, vp / 4f)
        clips.filter { TimelineViewport.intersects(it, window) }
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(laneHeight)
            .clipToBounds()
            // WP 3.1: a hidden video / muted audio track reads dimmed.
            .graphicsLayer { alpha = if (dimmed) 0.4f else 1f }
            // WP 3.2: the drop target row of a move drag is outlined.
            .then(if (dropTarget) Modifier.border(2.dp, dropColor, RoundedCornerShape(4.dp)) else Modifier),
    ) {
        composed.forEach { clip ->
            key(clip.id) {
                ClipBlock(
                    clip = clip,
                    pxPerFrame = pxPerFrame,
                    viewportPx = viewportPx,
                    clipHeight = TimelineGeometry.clipHeightDp(laneHeight.value).dp,
                    playhead = playhead,
                    fps = fps,
                    // The filmstrip's track gate (see ClipFilmstrip's KDoc,
                    // TL-M1): only a VIDEO block paints the source's frames.
                    // A linked pair's AUDIO half shares the video's sourceId
                    // but is not video — painting its video frames under the
                    // audio row would duplicate the video lane's look a lane
                    // below (visual noise, no information).
                    showFilmstrip = trackKind == TrackKind.VIDEO,
                    // WP 4.5: an AUDIO block (an independent audio clip, or a
                    // linked video's audio half — both live on the audio
                    // track) draws its source's waveform.
                    showWaveform = trackKind == TrackKind.AUDIO,
                    trackKind = trackKind,
                    selected = clip.id == selectedClipId,
                    // Known source → its display name; a source since
                    // removed from the Library → its raw id (honest);
                    // no source (a text clip one day) → the clip's id.
                    label = clip.sourceId
                        ?.let { sourceNames[it] ?: it }
                        ?: clip.text.lineSequence().firstOrNull()?.takeIf { it.isNotBlank() }
                        ?: clip.id,
                    filmstripCache = filmstripCache,
                    filmstripInFlight = filmstripInFlight,
                    sourceThumbnailAt = sourceThumbnailAt,
                    actions = actions,
                    waveforms = waveforms,
                    audioState = if (trackKind == TrackKind.AUDIO) {
                        ClipAudioState.of(audioProject.clip(clip.id))
                    } else {
                        ClipAudioState.UNITY
                    },
                    offline = clip.sourceId?.let { offline[it] },
                )
            }
        }
        // WP 2.3: the lane's transition chips + bare-cut markers, over the blocks.
        if (transitions != null && (transitions.chips.isNotEmpty() || transitions.bareCuts.isNotEmpty())) {
            TransitionChipsLayer(
                project = transitions.project,
                chips = transitions.chips,
                bareCuts = transitions.bareCuts,
                selectedTransitionId = selectedTransitionId,
                pxPerFrame = pxPerFrame,
                viewportPx = viewportPx,
                clipHeight = TimelineGeometry.clipHeightDp(laneHeight.value).dp,
                playhead = playhead,
                actions = actions,
            )
        }
    }
}

/** WP 2.3: one video lane's transitions, derived once per rendered project. */
internal class LaneTransitions(
    val project: TimelineProject,
    val chips: List<TransitionUi.Chip>,
    val bareCuts: List<TransitionUi.BareCut>,
)

/**
 * One clip block, laid out as the viewport-CLIPPED SLICE of its rectangle
 * (see the file comment): positioned and sized in a custom Layout whose
 * measure block reads the playhead (so scrolling re-measures this node
 * only, never recomposes it), and drawn relative to the slice. Corners are
 * rounded — and the selected border drawn — only on the clip's TRUE ends: a
 * side cut by the viewport is square and its border stroke is pushed out of
 * the node's clip, so the screen edge never reads as a clip edge.
 *
 * Gestures live in the surface's one detector (TimelineGestures): the block
 * itself has no pointer handlers. A SELECTED block carries two named
 * zero-cost semantics zones for the trim handles (the hit areas are the
 * detector's — TimelineGestures.edgeHit — the semantics name them for
 * screen readers).
 *
 * TL-M1 FILMSTRIP: a VIDEO track's clip whose source has a persisted
 * library thumbnail (ThumbnailStore PNG) paints it as a TILED FILMSTRIP
 * under the label (ClipFilmstrip's rules) under a surface-color scrim so
 * the label stays readable. No thumbnail / TEXT clip / null sourceId →
 * the plain Text-only look, never a crash, never a fabricated frame.
 */
@Composable
private fun ClipBlock(
    clip: TimelineClip,
    pxPerFrame: Float,
    viewportPx: Int,
    clipHeight: Dp,
    playhead: () -> Double,
    fps: com.ritim.ritimcraw.data.timeline.FrameRate,
    showFilmstrip: Boolean,
    selected: Boolean,
    label: String,
    filmstripCache: SnapshotStateMap<String, ImageBitmap>,
    filmstripInFlight: SnapshotKeySet,
    sourceThumbnailAt: (String) -> String?,
    actions: State<SurfaceActions>,
    showWaveform: Boolean = false,
    waveforms: TimelineWaveforms = TimelineWaveforms.None,
    audioState: ClipAudioState = ClipAudioState.UNITY,
    offline: ClipOffline? = null,
    trackKind: TrackKind = TrackKind.VIDEO,
) {
    val density = LocalDensity.current
    // WP 7.2: the block's TalkBack node — kind, name, start, length, state — and
    // gesture-free edit actions (the toolbar's edits, one frame at a time).
    val a11y = clipBlockA11y(clip, label, trackKind, fps.nominal, offline)
    val badges = remember(clip.timeMap) { SpeedBadges.of(com.ritim.ritimcraw.data.timeline.RetimeOps.mapOf(clip)) }
    val a11yActions = clipBlockActions(video = trackKind == TrackKind.VIDEO) { action ->
        actions.value.onClipAction(clip.id, action)
    }
    val vp = if (viewportPx > 0) viewportPx.toFloat() else FALLBACK_VIEWPORT_PX
    val rectNow: () -> TimelineViewport.ClipScreenRect? = remember(clip, pxPerFrame, vp, playhead) {
        { TimelineViewport.clipRectOnScreen(clip, playhead(), vp / 2f, pxPerFrame, vp) }
    }
    // Where the slice starts INSIDE the clip, in px (Double: the offset into
    // a long clip at high zoom is millions of px — Float would lose pixels).
    val sliceOffset: () -> Double = remember(rectNow) {
        {
            val r = rectNow()
            if (r == null) 0.0 else r.left - r.fullLeft
        }
    }
    val shapes = remember {
        arrayOf(
            RoundedCornerShape(BlockCorner),
            RoundedCornerShape(topStart = 0.dp, bottomStart = 0.dp, topEnd = BlockCorner, bottomEnd = BlockCorner),
            RoundedCornerShape(topStart = BlockCorner, bottomStart = BlockCorner, topEnd = 0.dp, bottomEnd = 0.dp),
            RectangleShape,
        )
    }
    val fill = if (selected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val borderColor = MaterialTheme.colorScheme.primary
    val hatchColor = MaterialTheme.colorScheme.error.copy(alpha = 0.35f)
    val hatchStepPx = with(density) { 10.dp.toPx() }
    val hatchStrokePx = with(density) { 2.dp.toPx() }
    val cornerPx = with(density) { BlockCorner.toPx() }
    val strokePx = with(density) { 2.dp.toPx() }
    val fullWidthPx = TimelineGeometry.frameToPx(clip.timelineRange.duration, pxPerFrame)
    Layout(
        modifier = Modifier.fillMaxSize(),
        content = {
            Box(
                modifier = Modifier
                    .semantics(mergeDescendants = true) {
                        contentDescription = a11y.description
                        a11y.state?.let { stateDescription = it }
                        this.selected = selected
                        onClick(label = a11y.selectLabel) {
                            actions.value.onClipAction(clip.id, ClipA11yAction.SELECT)
                        }
                        customActions = a11yActions
                    }
                    .graphicsLayer {
                        val r = rectNow()
                        val index = if (r == null) 0 else {
                            (if (r.clippedStart) 1 else 0) + (if (r.clippedEnd) 2 else 0)
                        }
                        this.shape = shapes[index]
                        this.clip = true
                    }
                    .drawWithContent {
                        drawRect(fill)
                        drawContent()
                        if (selected) {
                            val r = rectNow()
                            // A cut side's stroke is pushed past the node's
                            // clip so only the true ends carry the border.
                            val extStart = if (r != null && r.clippedStart) cornerPx * 2 else 0f
                            val extEnd = if (r != null && r.clippedEnd) cornerPx * 2 else 0f
                            drawRoundRect(
                                color = borderColor,
                                topLeft = Offset(-extStart + strokePx / 2f, strokePx / 2f),
                                size = Size(
                                    size.width + extStart + extEnd - strokePx,
                                    size.height - strokePx,
                                ),
                                cornerRadius = CornerRadius(cornerPx),
                                style = Stroke(width = strokePx),
                            )
                        }
                    },
            ) {
                // (TL-M1) The filmstrip, under everything else: the source's
                // decoded library thumbnail tiled across the block. Composed
                // BEFORE the cue strips and the label so they draw OVER it
                // (z-order = composition order). The track gate first — only
                // a video lane's blocks consult the bitmap at all.
                val filmstrip = if (showFilmstrip) {
                    filmstripBitmapFor(
                        sourceId = clip.sourceId,
                        cache = filmstripCache,
                        inFlight = filmstripInFlight,
                        sourceThumbnailAt = sourceThumbnailAt,
                    )
                } else {
                    null
                }
                if (filmstrip != null) {
                    val filmstripDescription = stringResource(R.string.timeline_filmstrip)
                    ClipFilmstripCanvas(
                        bitmap = filmstrip,
                        heightDp = clipHeight,
                        widthPx = fullWidthPx,
                        sliceOffsetPx = sliceOffset,
                        selected = selected,
                        modifier = Modifier
                            .matchParentSize()
                            .testTag(TimelineFilmstripTags.filmstrip(clip.id))
                            .semantics {
                                contentDescription = filmstripDescription
                            },
                    )
                }
                // (WP 4.5) The waveform: an audio block's source envelope,
                // over the fill and under the cue strips / label. Only the
                // VISIBLE slice is read (the slice offset maps through the
                // clip's trim into source samples); the provider's revision
                // is read in DRAW, so a waveform arriving or growing
                // (partial generation) redraws this block only. No waveform
                // (none yet / no audio track / failed) draws nothing: the
                // plain block stays.
                val waveSource = clip.sourceId
                if (showWaveform && waveSource != null) {
                    DisposableEffect(waveforms, waveSource) {
                        waveforms.acquire(waveSource)
                        onDispose { waveforms.release(waveSource) }
                    }
                    val scratch = remember { WaveformDrawScratch() }
                    val waveColor = (
                        if (selected) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        ).copy(alpha = if (audioState.muted) 0.2f else 0.45f)
                    val gain = WaveformMapping.visualGain(audioState)
                    val columnPx = with(density) { WaveformColumn.toPx() }.coerceAtLeast(1f)
                    val sourceStart = clip.sourceRange.start
                    Canvas(modifier = Modifier.matchParentSize()) {
                        @Suppress("UNUSED_VARIABLE")
                        val rev = waveforms.revision // redraw when a waveform changes
                        val wf = waveforms.waveform(waveSource) ?: return@Canvas
                        drawWaveformSlice(
                            waveform = wf,
                            scratch = scratch,
                            sourceStartFrame = sourceStart,
                            sliceOffsetPx = sliceOffset(),
                            pxPerFrame = pxPerFrame,
                            fps = fps,
                            gain = gain,
                            color = waveColor,
                            columnPx = columnPx,
                        )
                    }
                }
                // (F4-1) The cue mini-strips: every cue the clip carries
                // shows as a thin block at the top edge, positioned by the
                // cue's OWN movie time (the µs -> frame -> px chain, the same
                // axis the ruler draws), clipped to the slice — the caption
                // track's at-a-glance view. ONE Canvas, never a sized Box per
                // cue: a cue at high zoom is millions of px wide.
                val cues = clip.subtitleCues
                if (cues != null && cues.isNotEmpty()) {
                    val cueColor = MaterialTheme.colorScheme.tertiary
                    val stripPx = with(density) { 4.dp.toPx() }
                    Canvas(modifier = Modifier.matchParentSize()) {
                        val off = sliceOffset()
                        for (i in cues.indices) {
                            val cue = cues[i].cue
                            val x0 = (fps.usToFrame(cue.startUs.toDouble()) - clip.timelineRange.start) *
                                pxPerFrame - off
                            val x1 = (fps.usToFrame(cue.endUs.toDouble()) - clip.timelineRange.start) *
                                pxPerFrame - off
                            val left = max(x0, 0.0)
                            val right = min(x1, size.width.toDouble())
                            if (right - left > 1.0) {
                                drawRect(
                                    color = cueColor,
                                    topLeft = Offset(left.toFloat(), 0f),
                                    size = Size((right - left).toFloat(), stripPx),
                                )
                            }
                        }
                    }
                }
                // The label sits at the SLICE's start: on a clip wider than
                // the screen that is the viewport's left edge, so the name
                // stays readable (the old "sticky label" is inherent now).
                // WP 1.6: an offline clip reads faded + hatched (over the filmstrip /
                // waveform, under the label); it stays selectable and editable.
                if (offline == ClipOffline.OFFLINE) {
                    Canvas(modifier = Modifier.matchParentSize()) {
                        drawRect(fill.copy(alpha = 0.6f))
                        drawOfflineHatch(hatchColor, hatchStepPx, hatchStrokePx, sliceOffset().toFloat())
                    }
                }
                val labelColor = if (selected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .padding(horizontal = 6.dp),
                ) {
                    // WP 1.6: the offline / unreachable marker before the name.
                    if (offline != null) {
                        ClipOfflineIcon(
                            look = offline,
                            tint = if (offline == ClipOffline.OFFLINE) MaterialTheme.colorScheme.error else labelColor,
                            modifier = Modifier.padding(end = 4.dp),
                        )
                    }
                    // WP 4.6: the retime badges (speed, ramp, reverse, freeze) before the name.
                    if (badges.any) SpeedBadgeRow(badges, labelColor)
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        color = labelColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (selected) {
                    TrimHandleZone(
                        description = stringResource(R.string.timeline_trim_start),
                        trimToPlayheadLabel = stringResource(R.string.timeline_trim_start_to_playhead),
                        onTrimToPlayhead = { actions.value.onTrimToPlayhead(clip.id, TrimEdge.START) },
                        atStart = true,
                        clipHeight = clipHeight,
                        rectNow = rectNow,
                        modifier = Modifier.align(Alignment.CenterStart),
                    )
                    TrimHandleZone(
                        description = stringResource(R.string.timeline_trim_end),
                        trimToPlayheadLabel = stringResource(R.string.timeline_trim_end_to_playhead),
                        onTrimToPlayhead = { actions.value.onTrimToPlayhead(clip.id, TrimEdge.END) },
                        atStart = false,
                        clipHeight = clipHeight,
                        rectNow = rectNow,
                        modifier = Modifier.align(Alignment.CenterEnd),
                    )
                }
            }
        },
    ) { measurables, constraints ->
        val r = rectNow()
        if (r == null || measurables.isEmpty()) {
            // Composed (inside the bucket window) but not on screen yet.
            layout(constraints.maxWidth, constraints.maxHeight) {}
        } else {
            val w = r.width.roundToInt().coerceAtLeast(1)
            val h = clipHeight.roundToPx()
            val placeable = measurables[0].measure(Constraints.fixed(w, h))
            layout(constraints.maxWidth, constraints.maxHeight) {
                placeable.place(r.left.roundToInt(), (constraints.maxHeight - h) / 2)
            }
        }
    }
}

/** WP 4.6: a retimed clip's badges: "2×", then the ramp / reverse / freeze marks. */
@Composable
private fun SpeedBadgeRow(badges: SpeedBadges, tint: Color) {
    badges.speed?.let {
        Text(
            text = stringResource(R.string.speed_value, SpeedSheetModel.formatSpeed(it)),
            style = MaterialTheme.typography.labelSmall.merge(Tnum),
            color = tint,
            maxLines = 1,
            modifier = Modifier.padding(end = 4.dp),
        )
    }
    if (badges.ramp) SpeedBadgeIcon(RetimeGlyphs.ramp, stringResource(R.string.speed_badge_ramp), tint)
    if (badges.reverse) SpeedBadgeIcon(RetimeGlyphs.reverse, stringResource(R.string.speed_badge_reverse), tint)
    if (badges.freeze) SpeedBadgeIcon(RetimeGlyphs.freeze, stringResource(R.string.speed_badge_freeze), tint)
}

@Composable
private fun SpeedBadgeIcon(glyph: androidx.compose.ui.graphics.vector.ImageVector, description: String, tint: Color) {
    Icon(
        imageVector = glyph,
        contentDescription = description,
        tint = tint,
        modifier = Modifier
            .padding(end = 4.dp)
            .size(12.dp),
    )
}

/** WP 7.2: the clip block's spoken name/state and its select label. */
private class ClipBlockA11y(val description: String, val state: String?, val selectLabel: String)

@Composable
private fun clipBlockA11y(
    clip: TimelineClip,
    label: String,
    trackKind: TrackKind,
    fps: Int,
    offline: ClipOffline?,
): ClipBlockA11y {
    val kind = stringResource(
        when {
            StillClips.isStill(clip) -> R.string.timeline_a11y_clip_image
            trackKind == TrackKind.AUDIO -> R.string.timeline_a11y_clip_audio
            // WP 13.5: a Titles-lane clip is a title, not a video clip.
            trackKind == TrackKind.TEXT -> R.string.timeline_a11y_clip_title
            else -> R.string.timeline_a11y_clip_video
        },
    )
    val start = TimelineGeometry.timecodeParts(clip.timelineRange.start, fps)
    val length = TimelineGeometry.timecodeParts(clip.timelineRange.duration, fps)
    val description = stringResource(
        R.string.timeline_a11y_clip,
        kind, label, start.main, start.frames, length.main, length.frames,
    )
    val state = when (offline) {
        ClipOffline.OFFLINE -> stringResource(R.string.timeline_clip_offline)
        null -> null
        else -> stringResource(R.string.timeline_clip_unreachable)
    }
    return ClipBlockA11y(description, state, stringResource(R.string.timeline_a11y_clip_select))
}

/** WP 7.2: the custom actions (split, delete, ±1 frame trim/move); every one acts on THIS clip. */
@Composable
private fun clipBlockActions(
    video: Boolean,
    run: (ClipA11yAction) -> Boolean,
): List<CustomAccessibilityAction> {
    // WP 2.3: a video clip also offers its transitions (the cut after it, the fades).
    val transitionLabels = if (video) {
        listOf(
            ClipA11yAction.TRANSITION_AFTER to stringResource(R.string.timeline_a11y_transition_after),
            ClipA11yAction.FADE_IN to stringResource(R.string.transition_fade_in),
            ClipA11yAction.FADE_OUT to stringResource(R.string.transition_fade_out),
        )
    } else {
        emptyList()
    }
    val labels = transitionLabels + listOf(
        ClipA11yAction.SPLIT to stringResource(R.string.timeline_a11y_split),
        ClipA11yAction.DELETE to stringResource(R.string.timeline_a11y_delete),
        ClipA11yAction.TRIM_START_FORWARD to stringResource(R.string.timeline_a11y_trim_start_forward),
        ClipA11yAction.TRIM_START_BACK to stringResource(R.string.timeline_a11y_trim_start_back),
        ClipA11yAction.TRIM_END_BACK to stringResource(R.string.timeline_a11y_trim_end_back),
        ClipA11yAction.TRIM_END_FORWARD to stringResource(R.string.timeline_a11y_trim_end_forward),
        ClipA11yAction.MOVE_BACK to stringResource(R.string.timeline_a11y_move_back),
        ClipA11yAction.MOVE_FORWARD to stringResource(R.string.timeline_a11y_move_forward),
    )
    val runNow by rememberUpdatedState(run)
    return remember(labels) {
        labels.map { (action, text) -> CustomAccessibilityAction(text) { runNow(action) } }
    }
}

/**
 * A trim handle's named zone (the a11y name of the detector's edge hit
 * area): present only while that END of the clip is really on screen (a
 * handle at a viewport cut would be a lie), sized like the touch target.
 */
@Composable
private fun TrimHandleZone(
    description: String,
    trimToPlayheadLabel: String,
    onTrimToPlayhead: () -> Boolean,
    atStart: Boolean,
    clipHeight: Dp,
    rectNow: () -> TimelineViewport.ClipScreenRect?,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .layout { measurable, constraints ->
                val r = rectNow()
                val hidden = r == null || (if (atStart) r.clippedStart else r.clippedEnd)
                if (hidden) {
                    layout(0, 0) {}
                } else {
                    val p = measurable.measure(constraints)
                    layout(p.width, p.height) { p.place(0, 0) }
                }
            }
            .size(width = TrimHitZone, height = clipHeight)
            // WP 7.2: its own focus stop (not merged into the clip block's node).
            .semantics(mergeDescendants = true) {
                contentDescription = description
                // F6: a screen-reader user trims without dragging — scroll the
                // playhead to the cut point, then run this action.
                customActions = listOf(
                    CustomAccessibilityAction(trimToPlayheadLabel) { onTrimToPlayhead() },
                )
            },
    )
}

// ---------------------------------------------------------------------------
// Clip filmstrip (TL-M1)
// ---------------------------------------------------------------------------

/**
 * The filmstrip's test tags (TL-M1): one per clip block that paints a
 * filmstrip, addressed by clip id (the ExportsScreen export_info_
 * pattern). The Canvas node carries the tag; the a11y description rides
 * the SAME node's semantics (a decorative-at-a-glance strip, but named
 * for screen readers — StaticA11yAuditTest's labelled-node rule).
 */
internal object TimelineFilmstripTags {
    fun filmstrip(clipId: String): String = "timeline-clip-filmstrip:$clipId"
}

/**
 * The source's decoded thumbnail for a clip block (TL-M1): the
 * screen-level cache FIRST (one decode per source, shared by every
 * clip of that source), then the decode-and-cache miss path. A source
 * with no persisted PNG, a failed decode, or a null sourceId (a text
 * clip) answers null — the caller renders the plain block.
 *
 * The decode keys on the source id (the Library row's
 * produceState/BitmapFactory discipline, keyed the same way): a
 * RECOMPOSITION of the same clip never re-decodes (the cache answers),
 * and the decode itself runs OFF the UI thread (Dispatchers.IO, the
 * same pattern as LibraryRow) and lands in the cache when it lands.
 */
@Composable
private fun filmstripBitmapFor(
    sourceId: String?,
    cache: SnapshotStateMap<String, ImageBitmap>,
    inFlight: SnapshotKeySet,
    sourceThumbnailAt: (String) -> String?,
): ImageBitmap? {
    if (sourceId == null) return null
    val cached = cache[sourceId]
    if (cached != null) return cached
    // Miss: resolve the persisted PNG's path and decode once. The path
    // read is remembered per source (a recomposition of the same source
    // does not re-read the store), and the decode is launched only
    // when a path exists — a missing thumbnail composes NOTHING extra.
    val path = remember(sourceId) { sourceThumbnailAt(sourceId) }
    if (path == null) return null
    // One decode per source ACROSS THE SCREEN (audit F1), with the lock
    // claimed INSIDE the effect (TL-M4a follow-up F2): the claim used to be
    // taken during composition, so an effect cancelled before its body ran
    // (the clip scrolled out of the compose window, the project changed)
    // stranded the key forever and every sibling clip of that source stayed
    // filmstrip-less. [ClipFilmstrip.decodeExclusive] claims in the body,
    // releases in a finally, and makes a sibling that lost the race WAIT for
    // the release (snapshotFlow over the snapshot-state set) and then re-check
    // the cache / try itself once. The decoded bitmap is cached BEFORE the
    // lock is released, so a waiter always finds it.
    LaunchedEffect(sourceId, path) {
        ClipFilmstrip.decodeExclusive(
            inFlight = inFlight,
            key = sourceId,
            cached = { cache[sourceId] },
            awaitRelease = { snapshotFlow { sourceId in inFlight }.first { !it } },
            decode = {
                withContext(Dispatchers.IO) {
                    try {
                        BitmapFactory.decodeFile(path)
                    } catch (e: Exception) {
                        null
                    }
                }?.asImageBitmap()?.also { cache[sourceId] = it }
            },
        )
    }
    return null
}

/**
 * The filmstrip paint (TL-M1): the source's thumbnail CENTER-CROPPED
 * into tiles that divide the block's FULL width, then a ONE-COLOR scrim
 * of the block's surface color over them (the label-legibility rule: the
 * frames show through faded, the label stays readable). One Canvas paints
 * all VISIBLE tiles + the scrim, the tile grid from [ClipFilmstrip.tileCount]
 * / [ClipFilmstrip.tileSpan], the crop from [ClipFilmstrip.centerCropSrcRect]
 * — every rule the pure object owns, the paint itself owner-verified on
 * device.
 *
 * TL-M4a: the canvas is only the visible SLICE wide; [widthPx] is the
 * block's FULL width (a pure number — never laid out) and [sliceOffsetPx]
 * where the slice starts inside it, so the tile window is the slice (plus a
 * tile of slack) and tile x is `span.left - offset` computed in Double.
 */
@Composable
private fun ClipFilmstripCanvas(
    bitmap: ImageBitmap,
    heightDp: Dp,
    widthPx: Float,
    sliceOffsetPx: () -> Double,
    selected: Boolean,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val tileWidthPx = ClipFilmstrip.dpToPx(ClipFilmstrip.TILE_WIDTH_DP, density.density)
    val heightPx = with(density) { heightDp.toPx() }
    val count = ClipFilmstrip.tileCount(widthPx, tileWidthPx)
    // The scrim rides the state the block already chose: the selected
    // block scrims with its primaryContainer, the unselected with its
    // surfaceContainerHigh — the filmstrip never fights the selection.
    val scrimColor = if (selected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    Canvas(modifier = modifier) {
        // Only the tiles inside the visible slice paint. Reading the
        // offset here re-draws the canvas when the playhead moves.
        val off = sliceOffsetPx()
        val windowStart = (off - tileWidthPx).toFloat()
        val windowEnd = (off + size.width + tileWidthPx).toFloat()
        for (i in ClipFilmstrip.visibleTileRange(widthPx, count, windowStart, windowEnd)) {
            // Block-RELATIVE span: the offset subtraction runs in Double (audit F1).
            val span = ClipFilmstrip.tileSpan(widthPx, count, i, off)
            val src = ClipFilmstrip.centerCropSrcRect(
                srcW = bitmap.width,
                srcH = bitmap.height,
                dstW = span.right - span.left,
                dstH = heightPx,
            ) ?: continue // degenerate bitmap: no tile for it
            // (audit F2) +1 on the tile's dst width: the float→int
            // truncation of adjacent spans can leave a 1px seam gap at
            // fractional densities (Klipp pads the same way); the +1
            // overlaps neighbors by at most a rounding pixel instead
            // of ever leaving a hole, and the block is clipped to its
            // own bounds so the last tile cannot bleed past the edge.
            drawImage(
                image = bitmap,
                srcOffset = IntOffset(src.x, src.y),
                srcSize = IntSize(src.width, src.height),
                dstOffset = IntOffset(span.left.toInt(), 0),
                dstSize = IntSize(
                    (span.right - span.left).toInt() + 1,
                    heightPx.toInt(),
                ),
            )
        }
        // The scrim over the tiles (see KDoc): one flat color at the
        // documented alpha, over EVERY tile — the frames fade to the
        // block's own surface, the label rides on top.
        drawRect(
            color = scrimColor.copy(alpha = 1f - ClipFilmstrip.FILMSTRIP_ALPHA),
        )
    }
}
