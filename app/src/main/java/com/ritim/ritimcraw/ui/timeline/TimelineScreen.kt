package com.ritim.ritimcraw.ui.timeline

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.audio.AudioLinkState
import com.ritim.ritimcraw.data.audio.AudioProject
import com.ritim.ritimcraw.data.audio.AudioStore
import com.ritim.ritimcraw.data.audio.AudioTrackOps
import com.ritim.ritimcraw.data.metadata.FieldStatus
import com.ritim.ritimcraw.data.metadata.MetadataStore
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineEdit
import com.ritim.ritimcraw.data.timeline.TimelineHistory
import com.ritim.ritimcraw.data.timeline.TimelineIds
import com.ritim.ritimcraw.data.timeline.TimelineOps
import com.ritim.ritimcraw.data.timeline.TimelineOps.TrimEdge
import com.ritim.ritimcraw.data.timeline.TimelinePreviewPlan
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineStore
import com.ritim.ritimcraw.data.timeline.TrackKind
import com.ritim.ritimcraw.engine.EditorAudioPlayback
import com.ritim.ritimcraw.engine.EditorPreviewSession
import com.ritim.ritimcraw.engine.PreviewFrame
import com.ritim.ritimcraw.engine.PreviewRenderer
import com.ritim.ritimcraw.engine.PreviewSessions
import com.ritim.ritimcraw.engine.PreviewTiers
import com.ritim.ritimcraw.engine.PtsTimeline
import com.ritim.ritimcraw.engine.SourcePathDecision
import com.ritim.ritimcraw.ui.theme.RitimTheme
import com.ritim.ritimcraw.ui.theme.Tnum
import com.ritim.ritimcraw.util.Format
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The timeline editing screen (Stage C UI, spec TL-03/04/05/07/16/17) —
 * the FIRST consumer of the timeline core model (data/timeline). Full
 * screen, the fixed neutral editor scheme (DESIGN.md: editors never
 * bias color judgment); the app shell hides the bottom nav while this
 * route is open.
 *
 * STATE HOLDER (documented honestly). The screen holds:
 *   - the committed [TimelineProject] in ONE mutableStateOf, replaced
 *     wholesale by every history apply/undo/redo — the model is
 *     immutable data classes, so a swap IS the update. This state is
 *     the single recomposition trigger for the rendered timeline.
 *   - the [TimelineHistory] in a plain remember { } — NOT
 *     rememberSaveable: the history is a session-scoped object whose
 *     own KDoc already fixes the honest post-restart state as "nothing
 *     to undo" (history is session memory; the PROJECT survives
 *     through [TimelineStore]). Rotation never recreates it anyway —
 *     the manifest carries configChanges, so the activity survives
 *     in-place.
 *   - canUndo/canRedo as two mutableStateOf booleans refreshed after
 *     every history mutation: they are plain properties on the history
 *     object, invisible to Compose — the refresh makes the top bar's
 *     undo/redo enabled state reactive with one honest write per edit
 *     (a revision counter would work; two booleans say what they are).
 *   - selection + playhead in rememberSaveable (a String id and a
 *     Double frame — both Bundle-safe) so process death restores them.
 *
 * PERSISTENCE (the honest choice): edits save ON BACK — the system
 * back gesture and the top bar's back button both persist through
 * [TimelineStore.save] before navigating. The store's save is atomic
 * and section-scoped (never clobbers the other project.json sections),
 * and every edit already went through the history, so the project the
 * store receives is the fully-applied one. The trade, documented: a
 * save-on-every-gesture would write project.json on every drop;
 * on-back trades a crash-window (edits since the last back) for zero
 * I/O on the gesture path.
 *
 * ZOOM (TL-M3, replaces v1's fixed scale): the px-per-frame scale
 * derives from a SAVEABLE dp-per-frame zoom ([TimelineZoom]; first open
 * is the old 4dp/frame). Two fingers on the track area pinch-zoom around
 * the finger centroid ([TimelineZoom.anchoredScroll] keeps the frame
 * under the fingers fixed), the fit button animates to "everything on
 * screen" (and back to the default scale). All mapping still goes
 * through [TimelineGeometry]; the content scrolls horizontally when
 * longer than the screen, ruler and lanes sharing one ScrollState so
 * the playhead lines up across rows. Only the VISIBLE window of the
 * ruler and the filmstrips is drawn, and the zoom's content-width cap
 * keeps the lane under Compose's ~262143px layout ceiling.
 *
 * PREVIEW (the owner's timeline layout, 2026-11-13): the screen is
 * PREVIEW ON TOP, TRACKS AT THE BOTTOM — the top region renders what
 * the playhead sits on through the [TimelinePreviewPlan] (the export
 * walk reused verbatim: what you preview is what you export), the
 * video+audio lanes with their ruler sit at the screen's bottom, and
 * the playhead scrub drives the preview. The current clip's source
 * renders through ONE [EditorPreviewSession] at a time (the editor's
 * PreviewSessions.open seam — the AppNav wiring hands in the fd +
 * mime providers); a gap renders black; a clip change closes the old
 * session and opens the new one. Playback is paced by
 * [PtsTimeline] on the plan's uniform output grid (the project fps;
 * frame-nearest, v1 has no resampling), the playhead moving with
 * playback; scrubbing is a seek (it pauses). Edits (split/trim/move)
 * re-derive the plan on the next committed project, so the preview
 * picks them up on the next walk.
 *
 * AUDIO (commit c, the editor's transport verbatim): the CURRENT
 * clip's original audio plays through [EditorAudioPlayback] when the
 * source's AUD-02 link state is ATTACHED (AudioStore lookup — the
 * same honesty gate the editor applies; DETACHED/REMOVED/
 * LINKED_EDITED stay silent, and LINKED_EDITED's edited recording is
 * not played here). One controller per SOURCE (the controller caches
 * the source's whole-clip PCM, so a source switch needs a fresh one
 * — the editor's remember(sourceId) rule). The start hands the
 * controller the plan's CURRENT source frame in the source's own
 * microseconds — the plan's answer already carries sourceRange.start,
 * so a trimmed head skips its audio exactly as its video skips
 * frames, and the source's own fps maps the frame to us (AUD-06's
 * no-assumed-rate rule). Playback pauses it; a gap or a clip switch
 * pauses and the next start re-primes at the new position (the
 * editor's pause + re-prime rule); the plan's end stops it with the
 * loop.
 *
 * PREVIEW V1 LIMITS (documented honestly): the preview renders the
 * NEUTRAL grade (the timeline applies per-source grades at export;
 * grading preview in the timeline waits for a later milestone);
 * audio-less sources play video-only.
 *
 * ADD PATH (v1's honest insert): nothing else in the app seeds the
 * timeline section yet, so this screen owns the minimal insert — the
 * top bar's add action opens a picker of the app's imported sources
 * and appends the picked one to the video track at
 * [TimelineGeometry.appendStart], with a [TimelineIds.newId]-minted
 * id, through a recorded edit. The clip's duration is the source's
 * probed frameCount, or the documented placeholder when the stats
 * pass has not probed it yet.
 *
 * LINKED-AUDIO PAIR (AUD-02's add path): when the source's metadata
 * record says audio is KNOWN-present with a real sample rate, the
 * add creates a LINKED PAIR in ONE transaction ([TimelineEdit.AddClipPair])
 * — the video clip on the video track plus an audio clip (same
 * source, same ranges) on the audio track, the video's
 * linkedAudioId pointing at the audio clip's id. One undo step
 * unwinds the whole pair. The gate is HONEST by construction
 * (AUD-06): anything short of KNOWN-present with a positive rate —
 * no metadata record, UNKNOWN audio, KNOWN-absent, or a zero rate —
 * adds the video clip alone (the current behavior, never a guessed
 * audio clip).
 *
 * TEXT TRACKS: deliberately not rendered in v1 (the mission's carve-
 * out) — no text clip can exist through any current UI, so a TEXT
 * track row would always be an empty lane. The model renders it the
 * day text clips can be created.
 *
 * GESTURE RULE (the mission's "every gesture = ONE TimelineEdit
 * apply"): a drag never touches the history while the finger is down.
 * Each drag frame computes the edit the drop would commit and applies
 * it OUTSIDE the history (TimelineEdit.apply directly — pure, records
 * nothing) as the visual PREVIEW; on drag END the one edit goes
 * through TimelineHistory.apply — one gesture, one recorded
 * transaction, one undo step. A drag cancelled (finger lost, gesture
 * stolen) discards the preview and commits nothing. The preview is
 * exactly what the drop does, by construction: both run the same pure
 * functions on the same inputs, and the drag's base is the COMMITTED
 * project (previews never feed previews), so the commit lands where
 * the preview showed.
 *
 * POINTER DISPATCH (the two-gesture problem): a clip block carries
 * both a body-move drag and two edge-trim drags. The edge zones are
 * composed AFTER the body's pointerInput so they win the dispatch
 * (children before parents in Compose), and every handler takes the
 * clip ID, resolving the CURRENT committed clip per call — a
 * pointerInput(clip.id) closure survives clip moves (same id), and a
 * stale clip instance would drag from the wrong base.
 *
 * @param store the app's TimelineStore (the shared project.json's
 *   "timeline" section — the same file the shell's other stores use).
 * @param sources the app's imported sources (Library), for the add
 *   picker and the clip block labels.
 * @param metadata the app's MetadataStore — the ONLY honest source
 *   of audio presence/rate facts (AUD-06); the add path's pair gate
 *   reads it per source.
 * @param audio the app's AudioStore (the shared project.json's
 *   "audio" section) — the audio model's store; this screen's add
 *   path mints the linked pair, the AUD-03 settings sheet edits the
 *   rows, and the AUDIO transport reads the link state (ATTACHED
 *   plays; anything else stays silent).
 * @param sourceFdFor hands a FRESH read-only file descriptor for a
 *   source id (the editor's sourceFdProvider pattern) or -1 when the
 *   source cannot be opened — the preview session's only fd seam;
 *   the session/factory owns every ownership rule from there.
 * @param sourceMimeFor the source's content type (or null) — with
 *   the source's own kind it decides the session path
 *   (SourcePathDecision), MCRAW vs ENCODED.
 * @param onBack closes the screen (the screen persists first).
 * @param onExportTimeline queues the timeline's video track as an MP4
 *   (TL-EX): called with the COMMITTED project — the same [TimelineProject]
 *   save would persist, never a drag preview — because the export
 *   snapshots user intent at queue time (ExportJob.timeline): a later
 *   edit, split or delete must not change an in-flight export. The
 *   shell owns the enqueue (the same serial ExportQueue every other
 *   export uses); the screen does not export itself.
 */
@Composable
fun TimelineScreen(
    store: TimelineStore,
    sources: List<MediaSource>,
    metadata: MetadataStore,
    audio: AudioStore,
    sourceFdFor: (String) -> Int = { -1 },
    sourceMimeFor: (String) -> String? = { null },
    sourceThumbnailAt: (String) -> String? = { null },
    onBack: () -> Unit,
    onExportTimeline: (TimelineProject) -> Unit = {},
) {
    RitimTheme(editor = true) {
        // ---- state holder (see KDoc) ----
        val history = remember(store) { TimelineHistory(store.load()) }
        var project by remember(store) { mutableStateOf(history.project) }
        var canUndo by remember { mutableStateOf(history.canUndo) }
        var canRedo by remember { mutableStateOf(history.canRedo) }
        var selectedClipId by rememberSaveable { mutableStateOf<String?>(null) }
        var playheadFrame by rememberSaveable { mutableStateOf(0.0) }
        var showAddDialog by rememberSaveable { mutableStateOf(false) }
        // The transport state (see KDoc, PREVIEW): saveable so process
        // death mid-play restores PAUSED, never a loop that thinks it
        // is running against a dead wall clock.
        var isPlaying by rememberSaveable { mutableStateOf(false) }
        // The audio settings sheet (AUD-02/AUD-03): true while open.
        // NOT saveable — a process death mid-sheet reopens honestly
        // with no sheet (every action already saved; nothing is lost;
        // the saveable selection makes one tap reopen it).
        var showAudioSheet by remember { mutableStateOf(false) }
        // (F4-1) The caption edit sheet: same session rule as the audio
        // sheet — NOT saveable; the saveable selection reopens it.
        var showCaptionSheet by remember { mutableStateOf(false) }
        // The CURRENT audio state, reloaded from the store after every
        // audio write so the sheet always renders the record on disk
        // (the sheet's honesty rule). One state write per action.
        var audioProject by remember { mutableStateOf(audio.load()) }

        fun applyEdit(edit: TimelineEdit) {
            project = history.apply(edit)
            canUndo = history.canUndo
            canRedo = history.canRedo
        }

        fun undo() {
            project = history.undo()
            canUndo = history.canUndo
            canRedo = history.canRedo
        }

        fun redo() {
            project = history.redo()
            canUndo = history.canUndo
            canRedo = history.canRedo
        }

        val saveAndClose = {
            store.save(project)
            onBack()
        }
        BackHandler { saveAndClose() }

        fun addClip(source: MediaSource) {
            val trackId = project.tracks
                .firstOrNull { it.kind == TrackKind.VIDEO }?.id ?: return
            val start = TimelineGeometry.appendStart(project, trackId)
            val duration = TimelineGeometry.addDuration(source.frameCount)
            val clip = TimelineClip(
                id = TimelineIds.newId(),
                trackId = trackId,
                sourceId = source.id,
                sourceRange = FrameRange(0.0, duration),
                timelineRange = FrameRange(start, start + duration),
            )
            // The honest audio gate (AUD-06): ONLY a KNOWN-present
            // audio field with a real sample rate mints the pair —
            // never a guess. Everything else adds the video clip
            // alone, exactly as before.
            val audioTrackId = project.tracks
                .firstOrNull { it.kind == TrackKind.AUDIO }?.id
            val audioField = metadata.get(source.id)?.audio
            val audioSummary = audioField?.value
            val hasAudio = audioTrackId != null &&
                audioField?.status == FieldStatus.KNOWN &&
                audioSummary != null &&
                audioSummary.present &&
                audioSummary.sampleRateHz > 0
            if (hasAudio) {
                // The pair (AUD-02's add path): same source, same
                // ranges, fresh id — the video's link is set BY the
                // transaction, one undo step.
                val audioClip = TimelineClip(
                    id = TimelineIds.newId(),
                    trackId = audioTrackId,
                    sourceId = source.id,
                    sourceRange = clip.sourceRange,
                    timelineRange = clip.timelineRange,
                )
                applyEdit(TimelineEdit.AddClipPair(video = clip, audio = audioClip))
            } else {
                applyEdit(TimelineEdit.AddClip(clip))
            }
            selectedClipId = clip.id
        }

        // ---- audio actions (AUD-02/AUD-03, the sheet's appliers) ----
        // Every action is the same honest shape: load the CURRENT
        // record, apply the pure op, save, reload into state — so the
        // sheet always renders what is on disk. These writes are NOT
        // recorded as timeline undo steps (the v1 rule the sheet's
        // KDoc documents): they are explicit state-machine transitions
        // and settings writes into the AudioStore, not timeline edits.
        fun applyAudio(action: (AudioProject) -> AudioProject) {
            val next = action(audio.load())
            audio.save(next)
            audioProject = next
        }

        val density = LocalDensity.current

        // ---- TL-M2: haptics (Klipp's discipline, Ritimcraw's chain) ----
        // The tick's haptic TYPE follows ThemeSlider's fallback chain:
        // Compose ui 1.7.3 has no HapticFeedbackType.SegmentTick, so
        // TextHandleMove is the segment tick (the same call ThemeSlider
        // makes per slot crossing). The TRIGGERS are the pure rules in
        // TimelineHaptics — this layer only hands the call in.
        val haptics = LocalHapticFeedback.current
        fun tick() {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }

        // ---- the drag gesture layer (see KDoc, GESTURE RULE) ----
        // The in-flight gesture's bookkeeping: a plain remembered
        // object mutated in place — it never recomposes anything
        // itself; the PREVIEW state below drives recomposition. The
        // token pins one gesture to one target (clip, or clip+edge):
        // a stray event from a cancelled gesture cannot pollute the
        // active one, and gestureEnd/Cancel check the token before
        // committing.
        val drag = remember { DragGestureState() }
        // The preview: the project as the in-flight gesture would
        // leave it, or null when no gesture is running. Everything
        // renders from displayProject.
        var dragPreview by remember { mutableStateOf<TimelineProject?>(null) }
        // The one edit the drop will commit (computed on the last
        // drag frame; the drop commits it).
        var pendingEdit by remember { mutableStateOf<TimelineEdit?>(null) }

        // ---- TL-M3: zoom state (see KDoc, ZOOM) ----
        // dp per frame, saveable (rotation + process death keep the
        // zoom); first open = the old fixed 4dp scale. EVERY reader goes
        // through [currentPxPerFrame]: the gesture closures live inside
        // long-lived pointerInput blocks, so they must read the state
        // at CALL time, never a px value captured at composition.
        var dpPerFrame by rememberSaveable {
            mutableStateOf(TimelineZoom.DEFAULT_DP_PER_FRAME)
        }
        // The lane viewport's width in px (0 until first measured).
        var viewportWidthPx by remember { mutableStateOf(0) }
        val tailPx = with(density) { ContentTailPx.toPx() }
        val snapThresholdPx = with(density) { SnapThreshold.toPx() }
        fun currentPxPerFrame(): Float {
            val len = TimelineOps.resolveLength(dragPreview ?: project)
            return density.density *
                TimelineZoom.effectiveDpPerFrame(dpPerFrame, len, density.density)
        }
        val pxPerFrame = currentPxPerFrame()
        /** The snap pull, converted from screen distance at the CURRENT scale. */
        fun snapThresholdNow(): Double =
            TimelineGeometry.snapThresholdFrames(currentPxPerFrame(), snapThresholdPx)

        fun gestureStart(token: String, candidates: List<Double>) {
            if (drag.token != null) return // one gesture at a time
            drag.begin(token, candidates)
        }

        fun moveDrag(clipId: String, dxPx: Float) {
            if (drag.token != "m:$clipId") return
            drag.accumulatedPx += dxPx
            val clip = project.clip(clipId) ?: return
            val delta = TimelineGeometry.dragDeltaFrames(drag.accumulatedPx, currentPxPerFrame())
            val start = TimelineGeometry.moveDragStart(clip, delta, drag.candidates, snapThresholdNow())
            // TL-M2 snap tick: the drag's RAW position (pre-clamp, the
            // same input snapAppliedTo reads) landing on a NEW magnet
            // ticks — the finger feels the stick the eye sees. The
            // previous landing rides the gesture state, so a drag that
            // stays inside one snap zone is silent.
            val landed = TimelineGeometry.snapAppliedTo(
                clip.timelineRange.start + delta,
                drag.candidates,
                snapThresholdNow(),
            )
            if (TimelineHaptics.shouldTick(drag.lastSnap, landed)) tick()
            drag.lastSnap = landed
            val edit = TimelineGeometry.moveEdit(clip, start)
            pendingEdit = edit
            dragPreview = edit?.apply(project) ?: project
        }

        fun trimDrag(clipId: String, edge: TrimEdge, dxPx: Float) {
            if (drag.token != "t:$clipId:${edge.name}") return
            drag.accumulatedPx += dxPx
            val clip = project.clip(clipId) ?: return
            val delta = TimelineGeometry.dragDeltaFrames(drag.accumulatedPx, currentPxPerFrame())
            // TL-M2 (audit N1): a trim edge has no snap candidates of
            // its own (the model's trim is shrink-only against
            // sourceRange, no magnet rule) and a trim gesture does not
            // run the scrub path either — this function stays
            // haptic-free, honestly: there is no snap landing to feel.
            val position = TimelineGeometry.trimDragPosition(clip, edge, delta)
            val edit = TimelineGeometry.trimEdit(clip, edge, position)
            pendingEdit = edit
            dragPreview = edit?.apply(project) ?: project
        }

        /** Drag end: the ONE history apply the gesture costs. */
        fun gestureEnd(token: String) {
            if (drag.token != token) return
            pendingEdit?.let { applyEdit(it) }
            pendingEdit = null
            dragPreview = null
            drag.reset()
        }

        /** Drag cancel: discard the preview, commit nothing. */
        fun gestureCancel(token: String) {
            if (drag.token != token) return
            pendingEdit = null
            dragPreview = null
            drag.reset()
        }

        // Everything renders the DISPLAY project — the preview during a
        // gesture, the committed project otherwise (see GESTURE RULE).
        val displayProject = dragPreview ?: project
        val length = TimelineOps.resolveLength(displayProject)
        val selected = displayProject.clip(selectedClipId ?: "")

        // The audio sheet's join keys, derived from the SELECTION: an
        // audio clip addresses its own settings row; a video clip with a
        // linked audio addresses the pair's audio clip (the same id the
        // video's linkedAudioId points at). Both halves share the
        // sourceId (the pair-add's construction), so the AUD-02 link
        // record's key is the same either way. A video clip with NO
        // linked audio — or a DANGLING link (the audio half was
        // removed individually) — offers nothing audio-shaped: null,
        // no button, honestly.
        val selectedAudioClipId: String? = when {
            selected == null -> null
            selected.trackId == audioTrackIdOf(displayProject) -> selected.id
            else -> selected.linkedAudioId?.let { linkedId ->
                if (displayProject.clip(linkedId) != null) linkedId else null
            }
        }
        val selectedSourceId = selected?.sourceId
        val sourceNames = remember(sources) {
            sources.associate { it.id to it.displayOrId }
        }
        val scroll = rememberScrollState()

        // ---- TL-M3: zoom control (pinch + fit), see KDoc, ZOOM ----
        val zoomScope = rememberCoroutineScope()
        // The scroll the next layout must land on after a zoom step. The
        // ScrollState's maxValue only updates AFTER the layout that
        // measures the new content width, so a scrollTo issued in the
        // same breath as the zoom write would clamp against the OLD
        // width (zoom-in would lose the anchor). The pending value is
        // applied from onGloballyPositioned (post-layout), with a
        // two-frame fallback effect so it can never linger.
        var pendingScroll by remember { mutableStateOf<Int?>(null) }
        var zoomJob by remember { mutableStateOf<Job?>(null) }
        // The previous limit state of the running pinch (plain holder —
        // read/written in the pointer handler only; see TimelineHaptics).
        var lastZoomLimit by remember { mutableStateOf(TimelineZoom.Limit.NONE) }

        fun applyPendingScroll() {
            val target = pendingScroll ?: return
            pendingScroll = null
            zoomScope.launch(start = CoroutineStart.UNDISPATCHED) { scroll.scrollTo(target) }
        }
        LaunchedEffect(pendingScroll) {
            if (pendingScroll != null) {
                androidx.compose.runtime.withFrameNanos { }
                androidx.compose.runtime.withFrameNanos { }
                applyPendingScroll()
            }
        }

        /**
         * Applies [newDp] (clamped) and anchors the scroll so the frame
         * under [focalX] (viewport coordinates) stays put. Returns the
         * zoom's limit state after the step.
         */
        fun zoomTo(newDp: Float, focalX: Float): TimelineZoom.Limit {
            val d = density.density
            val vp = viewportWidthPx.toFloat()
            val clamped = TimelineZoom.clamp(newDp, length, vp, d, tailPx)
            val limit = TimelineZoom.limitOf(clamped, length, vp, d, tailPx)
            if (clamped == dpPerFrame) return limit
            val oldPx = currentPxPerFrame()
            val newPx = d * TimelineZoom.effectiveDpPerFrame(clamped, length, d)
            val oldScroll = (pendingScroll ?: scroll.value).toFloat()
            pendingScroll = TimelineZoom
                .anchoredScroll(oldScroll, oldPx, newPx, focalX)
                .roundToInt()
            dpPerFrame = clamped
            return limit
        }

        // Fit toggle: everything on screen — or, when already fit, back
        // to the default scale. Animated in LOG space (a constant
        // perceived zoom speed), anchored on the viewport centre.
        fun toggleFit() {
            val d = density.density
            val vp = viewportWidthPx.toFloat()
            val target = if (TimelineZoom.isFit(dpPerFrame, length, vp, d, tailPx)) {
                TimelineZoom.DEFAULT_DP_PER_FRAME
            } else {
                TimelineZoom.fitDpPerFrame(length, vp, d, tailPx)
            }
            val from = dpPerFrame
            zoomJob?.cancel()
            if (from <= 0f || target <= 0f || from == target) return
            zoomJob = zoomScope.launch {
                animate(
                    initialValue = ln(from),
                    targetValue = ln(target),
                    animationSpec = tween(durationMillis = FitAnimationMs),
                ) { value, _ -> zoomTo(exp(value), vp / 2f) }
                zoomTo(target, vp / 2f)
            }
        }

        // The pinch callbacks ride rememberUpdatedState: the gesture
        // detector below keys on Unit (so a zoom step never tears the
        // gesture down), and must still see the latest closures.
        val onPinchStart by rememberUpdatedState {
            zoomJob?.cancel()
            // Two fingers are a zoom, not a drag: a running clip
            // move/trim is discarded, nothing committed.
            drag.token?.let { gestureCancel(it) }
            lastZoomLimit = TimelineZoom.Limit.NONE
        }
        val onPinch by rememberUpdatedState { factor: Float, focalX: Float ->
            // (audit M3) pinch from the zoom the user actually SEES: the saved
            // value can sit above the content-width cap on a long timeline,
            // and the first pinch-out would otherwise only land on the cap.
            val seenDp = TimelineZoom.effectiveDpPerFrame(dpPerFrame, length, density.density)
            val next = TimelineZoom.applyPinch(
                seenDp, factor, length, viewportWidthPx.toFloat(), density.density, tailPx,
            )
            val limit = zoomTo(next, focalX)
            if (TimelineHaptics.shouldLimitTick(lastZoomLimit, limit)) tick()
            lastZoomLimit = limit
        }

        // ---- TL-M1: the filmstrip bitmap cache ----
        // ONE decoded thumbnail per SOURCE, decoded once and kept for
        // the screen's life (the clips of one source share its bitmap —
        // a repeated clip block draws the same decoded frame, never a
        // second decode). The bound + eviction are the pure rules
        // (ClipFilmstrip): the cache holds at most MAX entries and
        // drops the bitmaps NO rendered clip uses anymore as soon as it
        // is over — an in-use bitmap is never evicted.
        // The effect keys on the ACTIVE SOURCE SET (not the project): a
        // drag preview recomposes every drag frame, but the source set
        // changes only when clips are actually added/removed — the set's
        // equality absorbs the per-frame churn.
        val filmstripCache = remember { mutableStateMapOf<String, ImageBitmap>() }
        // (audit F1) The screen-level in-flight decode lock: clips of the
        // SAME source composing in the same frame share one decode.
        val filmstripInFlight = remember { mutableSetOf<String>() }
        val filmstripActiveSources = remember(displayProject) {
            displayProject.clips.mapNotNull { it.sourceId }.toSet()
        }
        // Cache writes subscribe too (the map keys read HERE, so a decode
        // landing re-runs the effect): the 25th bitmap's arrival evicts
        // the stale entries immediately, never at the next clip change.
        val filmstripCacheSize = filmstripCache.keys.size
        LaunchedEffect(filmstripActiveSources, filmstripCacheSize) {
            val evict = ClipFilmstrip.cacheEvictions(
                cached = filmstripCache.keys.toSet(),
                active = filmstripActiveSources,
                max = ClipFilmstrip.MAX_CACHED_SOURCE_BITMAPS,
            )
            evict.forEach { filmstripCache.remove(it) }
        }

        // Scrub (TL-07): the tapped/dragged ruler position becomes the
        // playhead frame, snapped to the project's edit points (clip
        // edges + the axis ends) within the threshold, clamped to the
        // resolved length. A scrub is a SEEK (see KDoc, PREVIEW): it
        // pauses playback first — the playhead lands where the finger
        // put it, never snapped forward by a running loop.
        // TL-M2 scrub edge tick (Klipp's `it > lo && it <= hi` rule):
        // the playhead crossing a clip EDGE (the project's snap
        // candidates: clip starts/ends + the axis ends 0 and length)
        // ticks — the ruler's edge events, both directions. The edge
        // list is frozen from the COMMITTED project at each scrub
        // frame (a drag preview never mutates the edges: clips are
        // only added/removed on COMMIT, so the list the finger felt a
        // frame ago is still the true one). The previous playhead
        // rides a plain remembered var — mutated in the pointer
        // handler, never recomposing on its own (the DragGestureState
        // pattern; not saveable: a fresh screen honestly starts with
        // no previous scrub position, so the FIRST scrub cannot tick
        // — there is no crossing to announce yet).
        var lastScrubFrame by remember { mutableStateOf<Double?>(null) }
        val scrub: (Float) -> Unit = { xPx ->
            isPlaying = false
            val raw = TimelineGeometry.pxToFrame(xPx, currentPxPerFrame())
            val edges = TimelineOps.snapCandidates(project, listOf(0.0, length))
            val snapped = TimelineOps.snap(
                raw,
                edges,
                snapThresholdNow(),
            )
            val target = snapped.coerceIn(0.0, length)
            val prev = lastScrubFrame
            if (prev != null && TimelineHaptics.crossedEdge(prev, target, edges)) tick()
            lastScrubFrame = target
            playheadFrame = target
        }

        // ---- preview: plan, session, playback (see KDoc, PREVIEW) ----

        // The plan is RE-DERIVED per COMMITTED project (never a drag
        // preview — the same snapshot rule the export applies): an
        // applied split/trim/move replaces the project wholesale, the
        // plan follows, and the preview walks the new plan on its next
        // lookup. runCatching because the export plan's build requires
        // a usable timebase: a hand-edited project.json with a broken
        // output must not take the screen down — a null plan renders
        // the preview region black and leaves the tracks editable.
        val plan = remember(project, sources) {
            runCatching {
                TimelinePreviewPlan.build(
                    project = project,
                    sources = sources.associateBy { it.id },
                    fpsMeasured = { id -> metadata.get(id)?.fpsMeasured?.value },
                    frameCount = { id -> metadata.get(id)?.frameCount?.value },
                )
            }.getOrNull()
        }
        val pts = remember(plan) { plan?.ptsUs() }

        // What the playhead sits on RIGHT NOW (the plan's own answer —
        // the preview renders, never recomputes). clipAt == null means
        // the plan says BLACK here (a gap, a gated-out span, or no
        // plan): the preview region shows black, honestly.
        val frameAt = plan?.atPlayhead(playheadFrame)
        val clipAt = frameAt?.frame as? TimelinePreviewPlan.Frame.Clip

        // ONE session at a time (the brief's rule): the session for the
        // CURRENT clip's source, plus the source id it was opened for —
        // a frame renders only when its sourceId matches, so a session
        // still draining from the previous clip can never paint a
        // foreign frame.
        var session by remember { mutableStateOf<EditorPreviewSession?>(null) }
        var sessionSourceId by remember { mutableStateOf<String?>(null) }
        // The last rendered frame (null = black). NOT saveable — the
        // frame re-renders from the plan on restore, and a Bitmap does
        // not belong in a Bundle anyway.
        var previewFrame by remember { mutableStateOf<PreviewFrame?>(null) }

        /** Renders one plan position at [maxDim] (the loop's tick). */
        suspend fun renderPlanFrame(outputFrame: Int, maxDim: Int) {
            val at = plan?.atOutputFrame(outputFrame) ?: return
            when (val f = at.frame) {
                is TimelinePreviewPlan.Frame.Black -> previewFrame = null
                is TimelinePreviewPlan.Frame.Clip -> {
                    val s = session
                    if (s == null || sessionSourceId != f.sourceId) {
                        // No session for THIS frame yet (still opening,
                        // or the plan moved to another clip): black —
                        // never a stale frame from the previous clip.
                        previewFrame = null
                    } else {
                        s.render(f.sourceFrame, NeutralGrade, maxDim)
                            .getOrNull()?.let { previewFrame = it }
                    }
                }
            }
        }

        // The open gate (the editor's renderSeq pattern): a monotonic
        // token per launch. The suspend open is NOT cancellable (the
        // engine's plain suspendCoroutine — its result lands even after
        // this launch was cancelled by a scrub or the screen leaving),
        // so a stale landing must not assign: it CLOSES the session it
        // opened instead (an assigned-but-orphaned native session would
        // hold its fd forever — the editor never re-keys its open, the
        // timeline scrubs, so the gate is this screen's own).
        val openSeq = remember { intArrayOf(0) }

        // Session open/close, keyed on the current clip's source: close
        // the outgoing session IMMEDIATELY (one open at a time), then
        // open the new one after a short settle so a fast scrub across
        // a boundary re-keys this effect before the open spends
        // anything. A gap (null id) keeps no session — the plan's black
        // answer covers it.
        LaunchedEffect(clipAt?.sourceId) {
            val id = clipAt?.sourceId
            val mySeq = ++openSeq[0]
            if (sessionSourceId != null && sessionSourceId != id) {
                session?.close()
                session = null
                sessionSourceId = null
            }
            if (id == null) return@LaunchedEffect
            delay(SessionOpenSettleMs)
            // Still the current source after the settle? The plan +
            // playhead are read FRESH here — a scrub that moved on
            // makes this launch obsolete; the newer launch owns the
            // open (this one spends nothing).
            val stillCurrent =
                (plan?.atPlayhead(playheadFrame)?.frame as? TimelinePreviewPlan.Frame.Clip)
                    ?.sourceId == id
            if (!stillCurrent) return@LaunchedEffect
            val source = sources.firstOrNull { it.id == id }
            if (source != null) {
                PreviewSessions.open(
                    path = SourcePathDecision.decide(source.kind, sourceMimeFor(id)),
                    fdProvider = { sourceFdFor(id) },
                    engine = PreviewRenderer.previewEngine,
                ).getOrNull()?.let { opened ->
                    if (isActive && openSeq[0] == mySeq) {
                        session = opened
                        sessionSourceId = id
                    } else {
                        // Obsolete landing (a newer launch owns the
                        // open, or the screen left): close what this
                        // launch spent — never assign it.
                        opened.close()
                    }
                }
            }
        }

        // Session close on screen exit — exactly once, after the
        // change-effect above has been cancelled (a cancelled launch
        // never ran its close). close() is idempotent (the sessions'
        // compareAndSet), so an edge overlap is harmless.
        DisposableEffect(Unit) {
            onDispose {
                session?.close()
                session = null
                sessionSourceId = null
            }
        }

        // Paused render (scrub + the frame after open + the pause-tier
        // settle): the plan's frame at the playhead through the cached
        // path at the paused tier. Black answers black; a frame whose
        // session is not open stays black until the open lands (then
        // this effect re-fires on the session change).
        LaunchedEffect(session, clipAt, isPlaying) {
            if (isPlaying) return@LaunchedEffect
            if (clipAt == null) {
                previewFrame = null
                return@LaunchedEffect
            }
            val s = session
            if (s == null || sessionSourceId != clipAt.sourceId) return@LaunchedEffect
            s.renderCached(clipAt.sourceFrame, NeutralGrade, PreviewTiers.PAUSED_MAX_DIM)
                .getOrNull()?.let { previewFrame = it }
        }

        // ---- AUDIO TRANSPORT (commit c; see KDoc, AUDIO) ----
        // ONE controller per SOURCE (the editor's remember(sourceId)
        // rule): the controller caches the source's whole-clip PCM in
        // its openAudio, so a source switch needs a FRESH controller —
        // the old one is released exactly once on the key change (the
        // controller's release is exactly-once by contract, and it
        // subsumes a pause). A gap (null key) holds an unused
        // controller — never started, released on the next change.
        // Declared BEFORE the playback loop so the loop's end branch
        // can stop it.
        val audioController = remember(clipAt?.sourceId) { EditorAudioPlayback() }
        DisposableEffect(clipAt?.sourceId) {
            onDispose { audioController.release() }
        }

        // PLAYBACK LOOP: the editor's PtsTimeline pacing verbatim, on
        // the plan's UNIFORM output grid (output frame i at i * 1e6 /
        // project fps — the exporter's own pts rule). Each tick picks
        // the frame whose pts is closest to the wall-clock elapsed
        // (drop-late: never a backlog), moves the playhead with it, and
        // renders at the playback tier; gaps answer black through the
        // plan; a clip change swaps the session under the loop (the
        // session effect above) — the frame renders once the new open
        // lands. At the last frame: stop, hold the playhead there, and
        // settle the final frame at the paused tier (a fresh Play then
        // restarts from 0, the editor's rule).
        LaunchedEffect(isPlaying, pts) {
            val p = pts ?: return@LaunchedEffect
            val pl = plan ?: return@LaunchedEffect
            if (!isPlaying || p.isEmpty()) return@LaunchedEffect
            val startFrame = pl.outputFrameOf(playheadFrame)
            val startUs = System.nanoTime() / 1000
            var lastRendered = -1
            while (isPlaying) {
                val elapsed = PtsTimeline.elapsedAt(p, startFrame, System.nanoTime() / 1000 - startUs)
                val idx = PtsTimeline.frameAt(p, elapsed)
                if (idx >= 0 && idx != lastRendered) {
                    playheadFrame = pl.playheadOf(idx)
                    renderPlanFrame(idx, PreviewTiers.PLAYBACK_MAX_DIM)
                    lastRendered = idx
                }
                if (idx >= p.size - 1) {
                    // The plan's end: the audio ends with the movie
                    // (the editor's clip-end rule — stop drops the
                    // still-queued tail after the last frame).
                    audioController.stop()
                    isPlaying = false
                    playheadFrame = pl.playheadOf(p.size - 1)
                    renderPlanFrame(p.size - 1, PreviewTiers.PAUSED_MAX_DIM)
                    break
                }
                val nextDelay = PtsTimeline.delayUntilNextUs(p, idx, elapsed)
                if (nextDelay > 0) delay(nextDelay / 1000) else delay(1)
            }
        }

        // Audio follows the play state (the editor's transport
        // verbatim): started while the current clip is playing and its
        // source's AUD-02 link state is ATTACHED (the same honesty gate
        // the editor applies — DETACHED/REMOVED/LINKED_EDITED stay
        // silent); paused otherwise (a gap, a clip switch, a pause, a
        // non-ATTACHED link). Every start re-primes at the CURRENT
        // position (AUD-08's first form: old queued samples dropped), so
        // a clip switch or a gap crossing lands the audio at the new
        // clip's own position on its next start.
        //
        // The POSITION the start resumes from is a provider, evaluated
        // on the audio thread when the start is handled — the plan and
        // playhead are read FRESH there, so a slow PCM open still
        // begins in sync wherever the wall clock is at that moment.
        // The provider answers through the plan: the CURRENT clip's
        // SOURCE-ABSOLUTE frame (the plan's own answer — it already
        // carries sourceRange.start, so a trimmed head skips its audio
        // exactly as its video skips frames) mapped to the source's
        // own microseconds by the source's own fps (AUD-06: never an
        // assumed rate; the project's fps would drift the audio against
        // the video the moment the two disagree). The rate is read once
        // here on the main thread — the plan guarantees a Clip frame
        // has one (UNKNOWN gates the span to black), so a null/zero
        // read pauses: silence, never a guess.
        //
        // KEYED ON THE PLAN TOO: a committed edit re-derives the plan,
        // and the re-fire re-primes the audio at the NEW plan's answer
        // for the current playhead — what you hear always matches what
        // you see (the same snapshot rule the video loop gets by
        // keying on pts). The re-prime is the same operation a seek
        // does; edits land while paused in practice.
        LaunchedEffect(isPlaying, plan, clipAt?.clipId, clipAt?.sourceId, sessionSourceId, audioProject) {
            val c = clipAt
            val attached =
                c != null && audioProject.link(c.sourceId).state == AudioLinkState.ATTACHED
            val sourceFps = if (c == null) null else metadata.get(c.sourceId)?.fpsMeasured?.value
            if (isPlaying && c != null && attached && sessionSourceId == c.sourceId &&
                sourceFps != null && sourceFps > 0
            ) {
                audioController.start(session, { sourceFdFor(c.sourceId) }) {
                    val pl = plan ?: return@start 0L
                    val at = pl.atPlayhead(playheadFrame)
                    val f = at.frame as? TimelinePreviewPlan.Frame.Clip ?: return@start 0L
                    if (f.sourceId != c.sourceId) return@start 0L
                    (f.sourceFrame * 1_000_000.0 / sourceFps).roundToLong()
                }
            } else {
                audioController.pause()
            }
        }

        val canPlay = (plan?.totalFrames ?: 0) > 0

        // ---- (F4-1) The caption track over the preview ----
        // The movie's flattened cue list (every clip's cues, in timeline
        // order — the same flatten the export's burn-in walks) and the
        // output frame the playhead sits on: the overlay draws the SAME
        // track the export burns in, through the SAME layout rules.
        val movieCues = remember(project) {
            project.clips
                .sortedBy { it.timelineRange.start }
                .flatMap { it.subtitleCues ?: emptyList() }
        }
        val captionFrame = plan?.outputFrameOf(playheadFrame) ?: 0

        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                        .padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = saveAndClose) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.timeline_back),
                        )
                    }
                    Text(
                        text = stringResource(R.string.timeline_title),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    // The playhead readout: tnum so the digits never
                    // reflow while scrubbing (DESIGN.md Typography).
                    Text(
                        text = stringResource(
                            R.string.timeline_playhead_frame,
                            playheadFrame.toInt(),
                        ),
                        style = MaterialTheme.typography.labelMedium.merge(Tnum),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                    IconButton(onClick = { showAddDialog = true }) {
                        Icon(
                            Icons.Filled.Add,
                            contentDescription = stringResource(R.string.timeline_add),
                        )
                    }
                    // The transport (see KDoc, PREVIEW): pause when
                    // playing (pause keeps the position); a fresh play
                    // at the very end restarts from frame 0 (the
                    // editor's rule). The paused-tier settle lands in
                    // the paused render effect (session/frame keys).
                    // (audit M1) playback walks the playhead without
                    // touching lastScrubFrame — reset it on PLAY so the
                    // first scrub after a play/pause starts silent (no
                    // stale-prev phantom tick), like a fresh screen.
                    IconButton(
                        onClick = {
                            if (isPlaying) {
                                isPlaying = false
                            } else {
                                val p = plan
                                if (p != null &&
                                    p.outputFrameOf(playheadFrame) >= p.totalFrames - 1
                                ) {
                                    playheadFrame = 0.0
                                }
                                lastScrubFrame = null
                                isPlaying = true
                            }
                        },
                        enabled = canPlay,
                    ) {
                        if (isPlaying) {
                            Icon(
                                painterResource(R.drawable.ic_pause),
                                contentDescription = stringResource(R.string.timeline_pause),
                            )
                        } else {
                            Icon(
                                Icons.Filled.PlayArrow,
                                contentDescription = stringResource(R.string.timeline_play),
                            )
                        }
                    }
                    // Timeline export (TL-EX): queue the COMMITTED project
                    // (the same project save would persist — the export
                    // snapshot must freeze intent, never a drag preview)
                    // through the shell's serial export queue. Same glyph
                    // as the editor's Export (the house icon language).
                    IconButton(onClick = { onExportTimeline(project) }) {
                        Icon(
                            Icons.AutoMirrored.Filled.ExitToApp,
                            contentDescription = stringResource(R.string.timeline_export),
                        )
                    }
                    IconButton(onClick = ::undo, enabled = canUndo) {
                        Icon(
                            painterResource(R.drawable.ic_undo),
                            contentDescription = stringResource(R.string.timeline_undo),
                        )
                    }
                    IconButton(onClick = ::redo, enabled = canRedo) {
                        Icon(
                            painterResource(R.drawable.ic_redo),
                            contentDescription = stringResource(R.string.timeline_redo),
                        )
                    }
                }
                // ---- the preview region (see KDoc, PREVIEW): ON TOP ----
                // The owner's timeline layout: preview at the top, the
                // video+audio track rows at the bottom. This region
                // shows what the playhead sits on — the plan's frame
                // through the session, or black (a gap, an unopened
                // clip, an empty timeline renders its honest empty
                // text over the black). Fit inside a black letterboxed
                // box (the editor's PreviewSurface display pattern):
                // never stretch, never crop.
                Box(
                    modifier = Modifier
                        .weight(PreviewWeight)
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .clipToBounds()
                        .background(Color.Black),
                    contentAlignment = Alignment.Center,
                ) {
                    val f = previewFrame
                    if (f != null) {
                        Image(
                            bitmap = remember(f) { f.toImageBitmap() },
                            contentDescription = stringResource(R.string.timeline_preview),
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else if (displayProject.clips.isEmpty()) {
                        Text(
                            stringResource(R.string.timeline_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    // (F4-1) The caption overlay: the movie's cue track
                    // at the playhead's frame, drawn OVER the preview in
                    // the UI layer (the GPU preview chain untouched).
                    // The fitted rect follows the preview frame's own
                    // aspect — captions sit on the picture, never in a
                    // letterbox bar. A frame with no visible cues
                    // composes nothing.
                    if (movieCues.isNotEmpty()) {
                        CaptionPreviewOverlay(
                            cues = movieCues,
                            frame = captionFrame,
                            fps = displayProject.output.fps,
                            frameWidthPx = f?.width ?: 0,
                            frameHeightPx = f?.height ?: 0,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    // TL-M3: zoom-to-fit toggle, pinned to the preview's
                    // top-end corner right above the ruler (the top bar
                    // is already full on a 360dp phone).
                    if (displayProject.clips.isNotEmpty()) {
                        IconButton(
                            onClick = ::toggleFit,
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(4.dp)
                                .background(Color.Black.copy(alpha = 0.45f), CircleShape),
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_timeline_fit),
                                contentDescription = stringResource(R.string.timeline_zoom_fit),
                                tint = Color.White,
                            )
                        }
                    }
                }
                if (displayProject.clips.isEmpty()) {
                    Spacer(Modifier.height(16.dp))
                } else {
                    // ---- the tracks (see KDoc, PREVIEW): AT THE BOTTOM ----
                    Row(
                        modifier = Modifier
                            .weight(TracksWeight)
                            .fillMaxWidth(),
                    ) {
                        // The pinned track headers, outside the scroll —
                        // the standard editing-timeline layout: headers
                        // stay put while the lanes scroll under them.
                        Column(
                            modifier = Modifier
                                .width(TrackHeaderWidth)
                                .fillMaxHeight(),
                            verticalArrangement = Arrangement.spacedBy(LaneSpacing),
                        ) {
                            Spacer(Modifier.height(RulerHeight))
                            timelineTracks(displayProject).forEach { track ->
                                TrackHeader(kind = track.kind)
                            }
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .onSizeChanged { viewportWidthPx = it.width }
                                // Pinch zoom sits OUTSIDE the scroll (so
                                // positions are viewport-relative) and
                                // watches the Initial pass: one finger is
                                // never touched; two fingers zoom and
                                // consume, which cancels any clip drag /
                                // scroll already under way.
                                .pointerInput(Unit) {
                                    detectPinchZoom(
                                        onPinchStart = { onPinchStart() },
                                        onPinch = { factor, focalX -> onPinch(factor, focalX) },
                                    )
                                }
                                .horizontalScroll(scroll),
                        ) {
                            val contentWidthDp = with(density) {
                                (TimelineGeometry.frameToPx(length, pxPerFrame) +
                                    ContentTailPx.toPx()).toDp()
                            }
                            Box(
                                modifier = Modifier
                                    .width(contentWidthDp)
                                    .height(IntrinsicSize.Min)
                                    .onGloballyPositioned { applyPendingScroll() },
                            ) {
                                Column(
                                    verticalArrangement = Arrangement.spacedBy(LaneSpacing),
                                ) {
                                    TimelineRuler(
                                        lengthFrames = length,
                                        fps = displayProject.output.fps,
                                        pxPerFrame = pxPerFrame,
                                        scrollPx = { scroll.value },
                                        viewportPx = viewportWidthPx,
                                        onScrub = scrub,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(RulerHeight),
                                    )
                                    timelineTracks(displayProject).forEach { track ->
                                        TimelineTrackLane(
                                            clips = TimelineGeometry.trackClips(
                                                displayProject,
                                                track.id,
                                            ),
                                            trackKind = track.kind,
                                            pxPerFrame = pxPerFrame,
                                            scrollPx = { scroll.value },
                                            viewportPx = viewportWidthPx,
                                            fps = displayProject.output.fps,
                                            selectedClipId = selectedClipId,
                                            sourceNames = sourceNames,
                                            filmstripCache = filmstripCache,
                                            filmstripInFlight = filmstripInFlight,
                                            sourceThumbnailAt = sourceThumbnailAt,
                                            onSelect = { id ->
                                                selectedClipId =
                                                    if (selectedClipId == id) null else id
                                            },
                                            onMoveStart = { clipId ->
                                                gestureStart(
                                                    "m:$clipId",
                                                    TimelineOps.snapCandidates(project),
                                                )
                                            },
                                            onMoveDrag = ::moveDrag,
                                            onTrimStart = { clipId, edge ->
                                                gestureStart("t:$clipId:${edge.name}", emptyList())
                                            },
                                            onTrimDrag = ::trimDrag,
                                            onGestureEnd = ::gestureEnd,
                                            onGestureCancel = ::gestureCancel,
                                        )
                                    }
                                }
                                // The playhead line, drawn over the rows
                                // with NO gesture handlers of its own —
                                // scrubbing lives on the ruler, so taps
                                // and drags on clips pass straight through
                                // this overlay to the blocks below it.
                                Box(
                                    modifier = Modifier
                                        .offset(
                                            x = with(density) {
                                                TimelineGeometry
                                                    .frameToPx(playheadFrame, pxPerFrame)
                                                    .toDp()
                                            },
                                        )
                                        .width(2.dp)
                                        .fillMaxHeight()
                                        .background(MaterialTheme.colorScheme.primary),
                                )
                            }
                        }
                    }
                }
                // The selected-clip action row (TL-03/04/05) — the
                // mission's "select clip → operation row": Split cuts
                // at the playhead, Duplicate and Remove act on the
                // selection. Trim and Move are direct gestures on the
                // block. An audio clip (or a video clip with a linked
                // audio) ALSO offers Audio — the settings sheet's
                // entry (AUD-02/AUD-03).
                if (selected != null) {
                    // TL-M2: 4dp gaps (was 8) — five weight(1f) buttons on
                    // a ~360dp phone need every dp of label width they can
                    // get; short labels + tight gaps is the fix, FlowRow
                    // rejected (a behavior change: row wrap would hide the
                    // fifth button on the same screens this fixes).
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // The audio settings entry: present ONLY for a
                        // selection with an audio half (an audio clip,
                        // or a video clip whose pair carries audio) —
                        // a video-only clip honestly offers nothing
                        // audio-shaped.
                        if (selectedAudioClipId != null && selectedSourceId != null) {
                            OperationButton(
                                label = stringResource(R.string.timeline_audio),
                                icon = {
                                    Icon(
                                        painterResource(R.drawable.ic_track_audio),
                                        contentDescription = null,
                                    )
                                },
                                enabled = true,
                                modifier = Modifier.weight(1f),
                                onClick = { showAudioSheet = true },
                            )
                        }
                        // (F4-1) The caption edit entry: every selection
                        // offers it (a caption track belongs to any
                        // clip's span on the movie axis; the cue times
                        // are movie-relative by the model's contract).
                        OperationButton(
                            label = stringResource(R.string.timeline_captions),
                            icon = {
                                Icon(
                                    Icons.AutoMirrored.Filled.ExitToApp,
                                    contentDescription = null,
                                )
                            },
                            enabled = true,
                            modifier = Modifier.weight(1f),
                            onClick = { showCaptionSheet = true },
                        )
                        OperationButton(
                            label = stringResource(R.string.timeline_split),
                            // TL-M2: "Böl"/"Split" alone does not say WHERE
                            // the cut lands — the full sentence rides the
                            // button's a11y name.
                            contentDescription = stringResource(R.string.timeline_split_at),
                            icon = {
                                Icon(
                                    painterResource(R.drawable.ic_split),
                                    contentDescription = null,
                                )
                            },
                            enabled = TimelineGeometry.canSplit(selected, playheadFrame),
                            modifier = Modifier.weight(1f),
                            onClick = {
                                // Mint BOTH ids up front (the mission
                                // rule: the transaction layer needs them
                                // before apply; the linked audio's right
                                // piece is addressed by id in the undo).
                                val rightId = TimelineIds.newId()
                                val audioRightId =
                                    selected.linkedAudioId?.let { TimelineIds.newId() }
                                applyEdit(
                                    TimelineEdit.SplitClip(
                                        clipId = selected.id,
                                        frame = playheadFrame,
                                        rightId = rightId,
                                        audioRightId = audioRightId,
                                    ),
                                )
                                // SPLIT SETTINGS INHERITANCE (AUD-03):
                                // the audio right piece inherits the
                                // left piece's settings row — the same
                                // "mevcut ayarlar korunur" rule at split
                                // time. A missing left row means unity
                                // — afterSplit is a no-op, honestly.
                                // NOT an undo step (the audio write
                                // rule); undoing the split removes the
                                // right piece, and its row rides the
                                // removed id harmlessly.
                                //
                                // WHICH pieces exist is the SPLIT's
                                // decision, checked against the
                                // COMMITTED project after the apply —
                                // never assumed from the minted ids: a
                                // VIDEO split maps the edit point onto
                                // the linked audio and may leave it
                                // UNSPLIT (TimelineOps.split's honest
                                // rule), in which case NO audio right
                                // piece exists and minting its row
                                // would be dishonest state; a directly
                                // split AUDIO clip is its own left
                                // piece (the right piece's id is
                                // [rightId]).
                                val splitAudioLeft = selected.linkedAudioId
                                if (splitAudioLeft != null && audioRightId != null) {
                                    // The linked pair split: only if the
                                    // audio right piece REALLY exists.
                                    if (project.clip(audioRightId) != null) {
                                        applyAudio { current ->
                                            AudioTrackOps.afterSplit(current, splitAudioLeft, audioRightId)
                                        }
                                    }
                                } else if (splitAudioLeft == null && audioRightId == null &&
                                    selected.trackId == audioTrackIdOf(project)
                                ) {
                                    // A directly-split AUDIO clip (a
                                    // video-only clip split mints no
                                    // row — its id is not an audio
                                    // clip's): the selected clip IS
                                    // the audio, its left piece keeps
                                    // the id.
                                    applyAudio { current ->
                                        AudioTrackOps.afterSplit(current, selected.id, rightId)
                                    }
                                }
                            },
                        )
                        OperationButton(
                            label = stringResource(R.string.timeline_duplicate),
                            icon = {
                                Icon(
                                    painterResource(R.drawable.ic_duplicate),
                                    contentDescription = null,
                                )
                            },
                            enabled = true,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                applyEdit(
                                    TimelineEdit.DuplicateClip(
                                        selected.id,
                                        TimelineIds.newId(),
                                    ),
                                )
                            },
                        )
                        OperationButton(
                            label = stringResource(R.string.timeline_remove),
                            icon = {
                                Icon(Icons.Filled.Delete, contentDescription = null)
                            },
                            enabled = true,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                applyEdit(TimelineEdit.RemoveClip(selected.id))
                                selectedClipId = null
                            },
                        )
                    }
                }
            }
        }
        if (showAddDialog) {
            TimelineAddDialog(
                sources = sources,
                onDismiss = { showAddDialog = false },
                onAdd = { source ->
                    showAddDialog = false
                    addClip(source)
                },
            )
        }
        // The audio settings sheet (AUD-02/AUD-03): opens only for a
        // selection with an audio half. The metadata record's KNOWN
        // sample rate is the sheet's rate gate (AUD-06) — the honest
        // source of the rate fact, the same gate the pair-add reads.
        if (showAudioSheet && selectedAudioClipId != null && selectedSourceId != null) {
            val audioField = metadata.get(selectedSourceId)?.audio
            val audioSummary = audioField?.value
            val knownRate = if (
                audioField?.status == FieldStatus.KNOWN &&
                audioSummary != null &&
                audioSummary.present &&
                audioSummary.sampleRateHz > 0
            ) {
                audioSummary.sampleRateHz
            } else {
                0 // UNKNOWN — the sheet disables its controls honestly.
            }
            AudioSettingsSheet(
                clipId = selectedAudioClipId,
                sourceId = selectedSourceId,
                sampleRateHz = knownRate,
                audioProject = audioProject,
                onSettings = { gainDb, fadeInMs, fadeOutMs ->
                    // The row's rate: an existing row keeps its own
                    // (pass 0 = "keep", the setSettings contract); a
                    // NEW row needs the KNOWN rate — the sheet's
                    // enabled gate already guarantees it is > 0 here.
                    val existingRate = audioProject.clip(selectedAudioClipId)?.sampleRateHz ?: 0
                    applyAudio { current ->
                        AudioTrackOps.setSettings(
                            project = current,
                            clipId = selectedAudioClipId,
                            sourceId = selectedSourceId,
                            sampleRateHz = if (existingRate > 0) 0 else knownRate,
                            gainDb = gainDb,
                            fadeInMs = fadeInMs,
                            fadeOutMs = fadeOutMs,
                        )
                    }
                },
                onDetach = {
                    applyAudio { current ->
                        AudioTrackOps.detach(current, selectedSourceId)
                    }
                },
                onRestore = {
                    applyAudio { current ->
                        AudioTrackOps.restore(current, selectedSourceId)
                    }
                },
                onRemove = {
                    applyAudio { current ->
                        AudioTrackOps.remove(current, selectedSourceId)
                    }
                },
                onDismiss = { showAudioSheet = false },
            )
        }
        // (F4-1) The caption edit sheet: opens for any selection (the
        // button's rule above); Save commits ONE SetClipCues transaction
        // (one undo step per session), the SRT/VTT import runs the SAF
        // picker and merges the parsed cues into the SAME working state.
        if (showCaptionSheet && selected != null) {
            val selectedClip = selected
            // The SAF picker (the LibraryScreen import pattern):
            // ACTION_OPEN_DOCUMENT with the text MIME types, the picked
            // file read ONCE here, the import's pure rules applied, the
            // merged cues committed through the SAME transaction the
            // sheet's Save uses (one undo step either way).
            val context = androidx.compose.ui.platform.LocalContext.current
            val srtPicker = androidx.activity.compose.rememberLauncherForActivityResult(
                androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
            ) { uri ->
                if (uri == null) return@rememberLauncherForActivityResult
                val text = try {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        input.readBytes().toString(Charsets.UTF_8)
                    } ?: return@rememberLauncherForActivityResult
                } catch (e: Exception) {
                    return@rememberLauncherForActivityResult
                }
                val outcome = com.ritim.ritimcraw.data.text.CaptionImport.import(text)
                if (outcome.cues.isEmpty()) return@rememberLauncherForActivityResult
                // The merge: the imported cues APPEND to whatever the
                // clip already carries (the author's own cues are never
                // replaced by an import — the merge is additive, stated).
                val merged = (selectedClip.subtitleCues ?: emptyList()) + outcome.cues
                applyEdit(TimelineEdit.SetClipCues(selectedClip.id, merged))
            }
            CaptionSheet(
                initialCues = selectedClip.subtitleCues,
                addAtSec = CaptionSheetState.playheadSec(
                    playheadFrame,
                    displayProject.output.fps,
                ),
                onImportSrt = {
                    srtPicker.launch(
                        arrayOf(
                            "application/x-subrip", "text/vtt",
                            "application/octet-stream", "text/plain",
                        ),
                    )
                },
                onSave = { cues ->
                    applyEdit(TimelineEdit.SetClipCues(selectedClip.id, cues))
                    showCaptionSheet = false
                },
                onDismiss = { showCaptionSheet = false },
            )
        }
    }
}

/**
 * The layout split (the owner's timeline layout, 2026-11-13): preview
 * on top takes ~40% of the body, the tracks at the bottom take the
 * rest. The editor's own preview demands more room; the timeline's
 * lanes stay finger-grabbable at the bottom.
 */
private const val PreviewWeight = 0.4f
private const val TracksWeight = 0.6f

/**
 * The preview renders the NEUTRAL grade (see KDoc, PREVIEW V1 LIMITS):
 * the timeline applies per-source grades at export; grading preview in
 * the timeline waits for a later milestone. One instance, shared by
 * every preview render.
 */
private val NeutralGrade = GradeK()

/**
 * How long the session-open effect waits before spending an open
 * (see TimelineScreen KDoc, PREVIEW): a scrub raking across a clip
 * boundary re-keys the effect within this window, and only the launch
 * whose source is STILL current opens — one open per stop, not one
 * per frame flicked through.
 */
private const val SessionOpenSettleMs = 120L

/**
 * Snap pull distance on SCREEN (TL-07, TL-M3): a constant ~14dp at any
 * zoom, converted to frames per scale by
 * [TimelineGeometry.snapThresholdFrames] (the old fixed 2 frames was 8dp
 * at the default zoom, 128dp at max zoom and a sliver zoomed out).
 */
private val SnapThreshold = 14.dp

/** The fit toggle's animation length (TL-M3), in ms. */
private const val FitAnimationMs = 280

/**
 * The pinch detector (TL-M3). Watches the INITIAL pass — before any
 * child — and acts only while two or more pointers are down: it then
 * reports the zoom ratio since the previous event and the centroid's
 * x (viewport coordinates), and CONSUMES every change, so the clip
 * drag / trim / scroll / ruler scrub that the first finger started is
 * cancelled by the framework (their loops end on a consumed change) and
 * the leftover finger cannot start a new one mid-pinch. With one pointer
 * nothing is consumed: taps, drags, scrolling and scrubbing behave
 * exactly as before.
 */
private suspend fun PointerInputScope.detectPinchZoom(
    onPinchStart: () -> Unit,
    onPinch: (factor: Float, focalX: Float) -> Unit,
) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        var pinching = false
        do {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val pressed = event.changes.count { it.pressed }
            if (pressed >= 2) {
                if (!pinching) {
                    pinching = true
                    onPinchStart()
                }
                val zoom = event.calculateZoom()
                val centroid = event.calculateCentroid(useCurrent = true)
                if (zoom != 1f && centroid.isSpecified) onPinch(zoom, centroid.x)
            }
            if (pinching) event.changes.forEach { it.consume() }
        } while (event.changes.any { it.pressed })
    }
}

/** The ruler band's height. */
private val RulerHeight = 32.dp

/** One track lane's height. */
private val LaneHeight = 56.dp

/** One clip block's height. */
private val ClipHeight = 48.dp

/**
 * The trim edge strips' width (TL-04): the invisible grab area at a
 * block's left/right edge. Wide enough to grab with a finger, narrow
 * enough that the block's body (the move drag) stays the easy default.
 */
private val TrimZoneWidth = 16.dp

/**
 * (audit M2) The window used before the lane's real viewport width is
 * measured (first composition): the draw scopes' own width is the WHOLE
 * content (up to ~200k px), so an unmeasured first frame would lay out
 * every ruler label and filmstrip tile once. No phone/tablet viewport is
 * wider than this; the measured width replaces it from the next frame.
 */
private const val FALLBACK_VIEWPORT_PX = 4096f

/** The pinned track header column's width. */
private val TrackHeaderWidth = 88.dp

/** Vertical gap between the ruler and the lanes (and between lanes). */
private val LaneSpacing = 4.dp

/** Empty scroll tail past the timeline end, so the last clip breathes. */
private val ContentTailPx = 64.dp

/**
 * The gap kept between two adjacent major labels, in dp (TL-M3: the
 * spacing budget is now the MEASURED label width of each regime plus
 * this gutter, replacing the old flat 96dp — a plain `0:05` needs a
 * fraction of what `0:00.33` does). 16dp reads as clear air at labelSmall.
 */
private val MajorLabelGutter = 16.dp

/** The smallest on-screen distance between two minor ticks, in dp. */
private val MinorTickSpacing = 6.dp

/**
 * The VIDEO and AUDIO tracks in stacking order — v1's rendered rows
 * (TEXT is the documented carve-out, see TimelineScreen KDoc).
 */
private fun timelineTracks(project: TimelineProject) =
    project.tracks
        .filter { it.kind == TrackKind.VIDEO || it.kind == TrackKind.AUDIO }
        .sortedBy { it.index }

/** The audio track's id, or null when the project has no audio track. */
private fun audioTrackIdOf(project: TimelineProject): String? =
    project.tracks.firstOrNull { it.kind == TrackKind.AUDIO }?.id

// ---------------------------------------------------------------------------
// Ruler (TL-17 + TL-07 scrub)
// ---------------------------------------------------------------------------

/**
 * The time ruler (TL-17, TL-M3): TIME-ALIGNED major ticks (round
 * second/minute boundaries; see TimelineGeometry.rulerStepCandidatesFrames)
 * with a zoom-aware label regime — far/mid zoom labels are `M:SS`
 * (`H:MM:SS` on an hour-long timeline), and the centisecond field
 * appears ONLY when the step is below one second (the owner's rule;
 * TimelineGeometry.labelStyleFor). The label spacing budget is the
 * MEASURED width of each style's widest label plus a gutter, so a wider
 * label never crowds its neighbour. One Canvas paints only the VISIBLE
 * window's ticks and labels (the canvas is as wide as the zoomed
 * content — up to 200000px — but a screen shows ~1000px of it).
 * Tapping or dragging the ruler scrubs the playhead; the scrub consumes
 * the gesture, so dragging the ruler never scrolls the timeline. The
 * gesture handlers key on Unit and read the latest onScrub, so a zoom
 * step never tears an in-flight scrub down.
 */
@Composable
private fun TimelineRuler(
    lengthFrames: Double,
    fps: Int,
    pxPerFrame: Float,
    scrollPx: () -> Int,
    viewportPx: Int,
    onScrub: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val majorColor = MaterialTheme.colorScheme.onSurfaceVariant
    val minorColor = MaterialTheme.colorScheme.outlineVariant
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val labelStyle = MaterialTheme.typography.labelSmall.merge(Tnum)
    val textMeasurer = rememberTextMeasurer(cacheSize = 64)
    val density = LocalDensity.current
    val gutterPx = with(density) { MajorLabelGutter.toPx() }
    val minMinorPx = with(density) { MinorTickSpacing.toPx() }
    val currentOnScrub by rememberUpdatedState(onScrub)
    Canvas(
        modifier
            .pointerInput(Unit) {
                detectTapGestures { offset -> currentOnScrub(offset.x) }
            }
            .pointerInput(Unit) {
                detectDragGestures { change, _ ->
                    change.consume()
                    currentOnScrub(change.position.x)
                }
            },
    ) {
        // Per-style spacing budget = measured widest label + gutter,
        // memoised for this draw (a handful of styles, ~16 candidates).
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
        val divisions = TimelineGeometry.minorDivisionsFor(step, pxPerFrame, minMinorPx)
        // Reading the scroll HERE (draw scope) re-draws on scroll only.
        val window = TimelineGeometry.visibleFrameWindow(
            scrollPx = scrollPx().toFloat(),
            viewportPx = (if (viewportPx > 0) viewportPx.toFloat() else size.width.coerceAtMost(FALLBACK_VIEWPORT_PX)),
            pxPerFrame = pxPerFrame,
            marginPx = minMajorPxFor(style),
        )
        val ticks = TimelineGeometry.rulerTicksIn(
            lengthFrames, step, divisions, window.start, window.end,
        )
        val tickBottom = size.height * 0.55f
        ticks.forEach { tick ->
            val x = TimelineGeometry.frameToPx(tick.frame, pxPerFrame)
            drawLine(
                color = if (tick.major) majorColor else minorColor,
                start = Offset(x, if (tick.major) 0f else size.height * 0.25f),
                end = Offset(x, tickBottom),
                strokeWidth = if (tick.major) 2f else 1f,
                cap = StrokeCap.Round,
            )
        }
        ticks.filter { it.major }.forEach { tick ->
            // tnum labels (DESIGN.md Typography): digits never reflow.
            val text = TimelineGeometry.timeLabelText(tick.frame, fps, style)
            val label = textMeasurer.measure(text, labelStyle)
            val x = TimelineGeometry.frameToPx(tick.frame, pxPerFrame)
            drawText(
                label,
                color = labelColor,
                topLeft = Offset(x - label.size.width / 2f, tickBottom),
            )
        }
    }
}

/** Frame number → microseconds on the project grid (the ruler's labels). */
private fun frameToUs(frame: Double, fps: Int): Long {
    val safeFps = if (fps <= 0) Format.DEFAULT_FPS else fps
    return (frame * 1_000_000.0 / safeFps).toLong()
}

/**
 * One rendered frame → a Compose bitmap (the editor PreviewSurface's
 * private helper, mirrored here — the timeline's preview display is
 * the same Image/ContentScale.Fit pattern over the same PreviewFrame
 * shape, and ui/editor is not this screen's to import from).
 */
private fun PreviewFrame.toImageBitmap(): androidx.compose.ui.graphics.ImageBitmap =
    Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888).asImageBitmap()

// ---------------------------------------------------------------------------
// Track header + lane + clip blocks (TL-03)
// ---------------------------------------------------------------------------

/** The pinned track header: kind icon + label, fixed size. */
@Composable
private fun TrackHeader(kind: TrackKind) {
    val (iconRes, labelRes) = when (kind) {
        TrackKind.VIDEO -> R.drawable.ic_track_video to R.string.timeline_track_video
        TrackKind.AUDIO -> R.drawable.ic_track_audio to R.string.timeline_track_audio
        TrackKind.TEXT -> R.drawable.ic_track_video to R.string.timeline_track_video
    }
    Row(
        modifier = Modifier
            .width(TrackHeaderWidth)
            .height(LaneHeight)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = stringResource(labelRes),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = stringResource(labelRes),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

/**
 * One track's scrolling lane: the clip blocks positioned by
 * timelineRange.start, sized by the range duration, at the fixed
 * scale. The lane itself has no gesture handlers — drags on empty lane
 * space fall through to the horizontal scroll.
 */
@Composable
private fun TimelineTrackLane(
    clips: List<TimelineClip>,
    trackKind: TrackKind,
    pxPerFrame: Float,
    scrollPx: () -> Int,
    viewportPx: Int,
    fps: Int,
    selectedClipId: String?,
    sourceNames: Map<String, String>,
    filmstripCache: SnapshotStateMap<String, ImageBitmap>,
    filmstripInFlight: MutableSet<String>,
    sourceThumbnailAt: (String) -> String?,
    onSelect: (String) -> Unit,
    onMoveStart: (String) -> Unit,
    onMoveDrag: (String, Float) -> Unit,
    onTrimStart: (String, TrimEdge) -> Unit,
    onTrimDrag: (String, TrimEdge, Float) -> Unit,
    onGestureEnd: (String) -> Unit,
    onGestureCancel: (String) -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(LaneHeight),
    ) {
        clips.forEach { clip ->
            ClipBlock(
                clip = clip,
                pxPerFrame = pxPerFrame,
                scrollPx = scrollPx,
                viewportPx = viewportPx,
                fps = fps,
                // The filmstrip's track gate (see ClipFilmstrip's KDoc,
                // TL-M1): only a VIDEO block paints the source's frames.
                // A linked pair's AUDIO half shares the video's sourceId
                // but is not video — Klipp's Waveform lane there, the
                // plain block here — so painting its video frames under
                // the audio row would duplicate the video lane's look a
                // lane below (visual noise, no information).
                showFilmstrip = trackKind == TrackKind.VIDEO,
                selected = clip.id == selectedClipId,
                // Known source → its display name; a source since
                // removed from the Library → its raw id (honest);
                // no source (a text clip one day) → the clip's id.
                label = clip.sourceId
                    ?.let { sourceNames[it] ?: it }
                    ?: clip.id,
                filmstripCache = filmstripCache,
                filmstripInFlight = filmstripInFlight,
                sourceThumbnailAt = sourceThumbnailAt,
                onSelect = onSelect,
                onMoveStart = onMoveStart,
                onMoveDrag = onMoveDrag,
                onTrimStart = onTrimStart,
                onTrimDrag = onTrimDrag,
                onGestureEnd = onGestureEnd,
                onGestureCancel = onGestureCancel,
            )
        }
    }
}

/**
 * One clip block: positioned by timelineRange.start, sized by the
 * range duration, the source's display name truncating inside. Tap
 * toggles selection; the selected block gets the visible selected
 * state (primaryContainer fill + primary border). Gestures (see
 * TimelineScreen KDoc, GESTURE RULE + POINTER DISPATCH): dragging the
 * body moves the clip (TL-03); the 16dp edge strips trim that edge
 * (TL-04) — they are composed AFTER the body's handlers so they win
 * the pointer dispatch, and every handler passes the clip ID, which
 * the screen resolves against the committed project per call.
 *
 * TL-M1 FILMSTRIP: a VIDEO track's clip whose source has a persisted
 * library thumbnail (ThumbnailStore PNG) paints it as a TILED
 * FILMSTRIP under the label — one decoded frame per source,
 * center-cropped into tiles that divide the block's width
 * (ClipFilmstrip's rules), under a surface-color scrim so the label
 * stays readable. A source with NO thumbnail (not generated, failed
 * decode), a TEXT track's clip, or a null sourceId renders the block
 * exactly as before — the plain Text-only look, never a crash, never
 * a fabricated frame. Audio clips render no filmstrip (the track gate —
 * see TimelineTrackLane): a linked pair's audio half shares the video's
 * sourceId, but painting the video's frames in the audio lane would
 * duplicate the video lane one lane below; the plain look is the audio
 * row's honest state.
 *
 * @param showFilmstrip the track gate: only a VIDEO lane's blocks
 *   consult the filmstrip (see the KDoc above).
 * @param filmstripCache the screen-level decoded-thumbnail cache (see
 *   TimelineScreen KDoc, FILMSTRIP): ONE ImageBitmap per source id,
 *   decoded once, shared by every clip of the source.
 * @param filmstripInFlight the screen-level decode lock (audit F1):
 *   the set of source ids whose decode is RUNNING right now — clips of
 *   the same source composing in one frame share the single decode.
 * @param sourceThumbnailAt the source's persisted thumbnail path (the
 *   Library's thumbnailAt seam), or null when none exists.
 */
@Composable
private fun ClipBlock(
    clip: TimelineClip,
    pxPerFrame: Float,
    scrollPx: () -> Int,
    viewportPx: Int,
    fps: Int,
    showFilmstrip: Boolean,
    selected: Boolean,
    label: String,
    filmstripCache: SnapshotStateMap<String, ImageBitmap>,
    filmstripInFlight: MutableSet<String>,
    sourceThumbnailAt: (String) -> String?,
    onSelect: (String) -> Unit,
    onMoveStart: (String) -> Unit,
    onMoveDrag: (String, Float) -> Unit,
    onTrimStart: (String, TrimEdge) -> Unit,
    onTrimDrag: (String, TrimEdge, Float) -> Unit,
    onGestureEnd: (String) -> Unit,
    onGestureCancel: (String) -> Unit,
) {
    val density = LocalDensity.current
    val startDp = with(density) {
        TimelineGeometry.frameToPx(clip.timelineRange.start, pxPerFrame).toDp()
    }
    val widthDp = with(density) {
        TimelineGeometry.frameToPx(clip.timelineRange.duration, pxPerFrame).toDp()
    }
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier = Modifier
            .offset(x = startDp, y = (LaneHeight - ClipHeight) / 2)
            .size(width = widthDp, height = ClipHeight)
            .clip(shape)
            .background(
                if (selected) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                },
            )
            .then(
                if (selected) {
                    Modifier.border(2.dp, MaterialTheme.colorScheme.primary, shape)
                } else {
                    Modifier
                },
            )
            .pointerInput(clip.id) {
                detectTapGestures { onSelect(clip.id) }
            }
            .pointerInput(clip.id) {
                detectDragGestures(
                    onDragStart = { onMoveStart(clip.id) },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        onMoveDrag(clip.id, dragAmount.x)
                    },
                    onDragEnd = { onGestureEnd("m:${clip.id}") },
                    onDragCancel = { onGestureCancel("m:${clip.id}") },
                )
            },
    ) {
        // (TL-M1) The filmstrip, under everything else: the source's
        // decoded library thumbnail tiled across the block. Composed
        // BEFORE the cue strips and the label so they draw OVER it
        // (z-order = composition order). The track gate first — only a
        // video lane's blocks consult the bitmap at all.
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
                widthPx = with(density) { widthDp.toPx() },
                blockStartPx = with(density) { startDp.toPx() },
                scrollPx = scrollPx,
                viewportPx = viewportPx,
                selected = selected,
                modifier = Modifier
                    .matchParentSize()
                    .testTag(TimelineFilmstripTags.filmstrip(clip.id))
                    .semantics {
                        contentDescription = filmstripDescription
                    },
            )
        }
        // (F4-1) The cue mini-strips: every cue the clip carries shows
        // as a thin block at the top edge, positioned by the cue's OWN
        // movie time (the µs -> frame -> px chain, the same axis the
        // ruler draws), clipped to the clip block's span — the caption
        // track's at-a-glance view (the plan §3.4 mini-block shape,
        // drawn inside the clip the cues ride, the payload's own seat).
        val cues = clip.subtitleCues
        if (cues != null && cues.isNotEmpty()) {
            cues.forEach { styled ->
                val cueStartFrame =
                    styled.cue.startUs * fps / 1_000_000.0
                val cueEndFrame =
                    styled.cue.endUs * fps / 1_000_000.0
                // The strip's x range, in the BLOCK's own coordinates:
                // movie-frame minus the clip's timeline start, in px.
                val x0 = TimelineGeometry.frameToPx(
                    cueStartFrame - clip.timelineRange.start, pxPerFrame,
                )
                val x1 = TimelineGeometry.frameToPx(
                    cueEndFrame - clip.timelineRange.start, pxPerFrame,
                )
                val leftPx = x0.coerceAtLeast(0f)
                val rightPx = x1.coerceAtMost(with(density) { widthDp.toPx() })
                if (rightPx - leftPx > 1f) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .offset(x = with(density) { leftPx.toDp() })
                            .size(
                                width = with(density) { (rightPx - leftPx).toDp() },
                                height = 4.dp,
                            )
                            .background(MaterialTheme.colorScheme.tertiary),
                    )
                }
            }
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(Alignment.CenterStart)
                // TL-M3 sticky label: on a zoomed-in clip wider than the
                // screen the name follows the viewport's left edge (clamped
                // inside the block) instead of scrolling away with the
                // block's start. The scroll is read in the PLACEMENT block,
                // so scrolling only re-places the label, never recomposes.
                .layout { measurable, constraints ->
                    val placeable = measurable.measure(constraints)
                    layout(placeable.width, placeable.height) {
                        val offset = TimelineGeometry.stickyLabelOffsetPx(
                            scrollPx = scrollPx(),
                            clipStartPx = with(density) { startDp.roundToPx() },
                            clipWidthPx = with(density) { widthDp.roundToPx() },
                            labelWidthPx = placeable.width,
                        )
                        placeable.placeRelative(offset, 0)
                    }
                }
                .padding(horizontal = 6.dp),
        )
        // The trim edge strips (TL-04): transparent grab areas at the
        // block's left and right, composed AFTER the body's handlers so
        // they win the pointer dispatch — an edge drag never becomes a
        // move.
        TrimZone(
            edge = TrimEdge.START,
            modifier = Modifier.align(Alignment.CenterStart),
            onTrimStart = { onTrimStart(clip.id, TrimEdge.START) },
            onTrimDrag = { dxPx -> onTrimDrag(clip.id, TrimEdge.START, dxPx) },
            onGestureEnd = { onGestureEnd("t:${clip.id}:${TrimEdge.START.name}") },
            onGestureCancel = { onGestureCancel("t:${clip.id}:${TrimEdge.START.name}") },
        )
        TrimZone(
            edge = TrimEdge.END,
            modifier = Modifier.align(Alignment.CenterEnd),
            onTrimStart = { onTrimStart(clip.id, TrimEdge.END) },
            onTrimDrag = { dxPx -> onTrimDrag(clip.id, TrimEdge.END, dxPx) },
            onGestureEnd = { onGestureEnd("t:${clip.id}:${TrimEdge.END.name}") },
            onGestureCancel = { onGestureCancel("t:${clip.id}:${TrimEdge.END.name}") },
        )
    }
}

/**
 * One trim edge strip (see ClipBlock): a transparent drag area pinned
 * to the block's start/end edge. [TrimZoneWidth] wide — a touch
 * target within the 48dp block height.
 */
@Composable
private fun TrimZone(
    edge: TrimEdge,
    modifier: Modifier = Modifier,
    onTrimStart: () -> Unit,
    onTrimDrag: (Float) -> Unit,
    onGestureEnd: () -> Unit,
    onGestureCancel: () -> Unit,
) {
    Box(
        modifier = modifier
            .size(width = TrimZoneWidth, height = ClipHeight)
            .pointerInput(edge) {
                detectDragGestures(
                    onDragStart = { onTrimStart() },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        onTrimDrag(dragAmount.x)
                    },
                    onDragEnd = { onGestureEnd() },
                    onDragCancel = { onGestureCancel() },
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
private object TimelineFilmstripTags {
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
    inFlight: MutableSet<String>,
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
    // One in-flight decode per source ACROSS THE SCREEN: several clips
    // of the same source compose in the same frame (a split clip, a
    // duplicated clip) and each clip's LaunchedEffect would otherwise
    // launch its own decode of the SAME PNG (audit F1 — the outcome is
    // identical but the work is duplicated). The screen-level in-flight
    // set is the single lock: the first clip in claims the decode, the
    // rest see the claim and compose no second one; the claim is
    // released on every exit path (decoded, failed, cancelled) so a
    // later recomposition retries honestly.
    if (!inFlight.add(sourceId)) return null
    LaunchedEffect(path) {
        try {
            val decoded = withContext(Dispatchers.IO) {
                try {
                    BitmapFactory.decodeFile(path)
                } catch (e: Exception) {
                    null
                }
            }?.asImageBitmap()
            if (decoded != null) {
                cache[sourceId] = decoded
            }
        } finally {
            inFlight.remove(sourceId)
        }
    }
    return null
}

/**
 * The filmstrip paint (TL-M1): the source's thumbnail CENTER-CROPPED
 * into tiles that divide the block's width, then a ONE-COLOR scrim of
 * the block's surface color over them (the brief's label-legibility
 * rule: the frames show through faded, the label stays readable — the
 * M3 answer to Klipp's fixed 0.55 alpha, reusing the block's own
 * surfaceContainerHigh / primaryContainer so selected and unselected
 * blocks read as their own states). One Canvas paints all tiles + the
 * scrim (the Ruler's one-pass discipline), the tile grid from
 * [ClipFilmstrip.tileCount] / [ClipFilmstrip.tileSpan], the crop from
 * [ClipFilmstrip.centerCropSrcRect] — every rule the pure object owns,
 * the paint itself owner-verified on device.
 */
@Composable
private fun ClipFilmstripCanvas(
    bitmap: ImageBitmap,
    widthPx: Float,
    blockStartPx: Float,
    scrollPx: () -> Int,
    viewportPx: Int,
    selected: Boolean,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val tileWidthPx = ClipFilmstrip.dpToPx(ClipFilmstrip.TILE_WIDTH_DP, density.density)
    val heightPx = with(density) { ClipHeight.toPx() }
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
        // TL-M3: only the tiles inside the visible scroll window paint
        // (a zoomed-in block can be 200000px wide). The window is the
        // viewport in BLOCK coordinates, one tile of slack each side.
        // Reading the scroll here re-draws the canvas on scroll only.
        val windowStart = scrollPx() - blockStartPx - tileWidthPx
        val viewW = if (viewportPx > 0) viewportPx.toFloat() else size.width.coerceAtMost(FALLBACK_VIEWPORT_PX)
        val windowEnd = windowStart + viewW + 2 * tileWidthPx
        for (i in ClipFilmstrip.visibleTileRange(widthPx, count, windowStart, windowEnd)) {
            val span = ClipFilmstrip.tileSpan(widthPx, count, i)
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

// ---------------------------------------------------------------------------
// Operation row (TL-03/04/05)
// ---------------------------------------------------------------------------

/**
 * One operation button: a 48dp IconButton with the action's icon and
 * label stacked — the row's enabled state comes from the pure rules
 * (TimelineGeometry), so a refused action (playhead outside the clip)
 * never looks tappable.
 *
 * TL-M2: the visible label is the SHORT form (five weight(1f) buttons
 * on a ~360dp screen give each ~68dp — a long label clips, the owner
 * saw it), so a button whose short form loses meaning passes the FULL
 * text as [contentDescription] for screen readers (null = the label
 * itself already carries the whole meaning — the pre-TL-M2 behavior).
 * The description rides the IconButton's own modifier: the button is
 * the ACTION node, so its semantics — not the label Text's — are what
 * TalkBack reads for the tap target; the decorative glyph's null stays
 * inside the Icon call.
 */
@Composable
private fun OperationButton(
    label: String,
    icon: @Composable () -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    onClick: () -> Unit,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.semantics { this.contentDescription = contentDescription ?: label },
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            icon()
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Add dialog (v1's honest insert, see TimelineScreen KDoc)
// ---------------------------------------------------------------------------

/**
 * The add picker: the app's readable imported sources, one row each;
 * picking one appends it to the video track. Empty list = the honest
 * empty text pointing at the Library.
 */
@Composable
private fun TimelineAddDialog(
    sources: List<MediaSource>,
    onDismiss: () -> Unit,
    onAdd: (MediaSource) -> Unit,
) {
    val addable = sources.filter { it.access == Access.OK }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.timeline_add_title)) },
        text = {
            if (addable.isEmpty()) {
                Text(
                    stringResource(R.string.timeline_add_empty),
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                ) {
                    addable.forEach { source ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable { onAdd(source) }
                                .padding(horizontal = 8.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = source.displayOrId,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.timeline_add_cancel))
            }
        },
    )
}

/**
 * The in-flight gesture's bookkeeping (see TimelineScreen KDoc,
 * GESTURE RULE): which gesture owns the pointer (the token — one
 * gesture at a time), the accumulated drag px so far, and the snap
 * candidates frozen at gesture start (the PRE-DRAG committed
 * project's edit points, so the snap targets stay stable through the
 * gesture). A plain class, NOT Compose state: it is mutated inside
 * pointer handlers where recomposition must not read it mid-gesture —
 * the preview [TimelineProject] state drives all recomposition.
 */
private class DragGestureState {
    /** "m:<clipId>" or "t:<clipId>:<EDGE>" — null when no gesture runs. */
    var token: String? = null

    /** Total drag px accumulated since gesture start. */
    var accumulatedPx: Float = 0f

    /** Snap candidates frozen at gesture start (TL-07). */
    var candidates: List<Double> = emptyList()

    /**
     * TL-M2: the snap point the MOVE drag last landed on (Klipp's
     * lastSnap) — null before the first landing and after reset. Read
     * and written inside the pointer handler only; never recomposes.
     */
    var lastSnap: Double? = null

    fun begin(token: String, candidates: List<Double>) {
        this.token = token
        this.candidates = candidates
        accumulatedPx = 0f
        lastSnap = null
    }

    fun reset() {
        token = null
        accumulatedPx = 0f
        candidates = emptyList()
        lastSnap = null
    }
}
