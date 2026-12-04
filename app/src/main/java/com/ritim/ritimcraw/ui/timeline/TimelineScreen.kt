package com.ritim.ritimcraw.ui.timeline

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.audio.AudioProject
import com.ritim.ritimcraw.data.audio.AudioStore
import com.ritim.ritimcraw.data.audio.AudioTrackOps
import com.ritim.ritimcraw.data.metadata.FieldStatus
import com.ritim.ritimcraw.data.metadata.MetadataStore
import com.ritim.ritimcraw.data.timeline.CanvasSize
import com.ritim.ritimcraw.data.timeline.ClipTransform
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.RenderGraph
import com.ritim.ritimcraw.data.timeline.StageFrame
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineEdit
import com.ritim.ritimcraw.data.timeline.TimelineHistory
import com.ritim.ritimcraw.data.timeline.TimelineTrack
import com.ritim.ritimcraw.data.timeline.TimelineTracks
import com.ritim.ritimcraw.data.timeline.TimelineIds
import com.ritim.ritimcraw.data.timeline.TimelineOps
import com.ritim.ritimcraw.data.timeline.TimelineOps.TrimEdge
import com.ritim.ritimcraw.data.timeline.TimelinePreviewPlan
import com.ritim.ritimcraw.data.timeline.RenderPath
import com.ritim.ritimcraw.data.timeline.RenderPathSelector
import com.ritim.ritimcraw.data.timeline.TimelineRenderPlan
import com.ritim.ritimcraw.data.timeline.TimelineSourceFacts
import com.ritim.ritimcraw.data.timeline.TimelineTransition
import com.ritim.ritimcraw.data.timeline.TransitionGeometry
import com.ritim.ritimcraw.data.timeline.TransitionType
import com.ritim.ritimcraw.engine.DeviceCapabilityProfiles
import com.ritim.ritimcraw.engine.LayerBudget
import com.ritim.ritimcraw.engine.LayeredPreviewExecutor
import com.ritim.ritimcraw.engine.LayeredTierPolicy
import com.ritim.ritimcraw.engine.PreviewPreRoll
import com.ritim.ritimcraw.engine.PreviewSessionPool
import com.ritim.ritimcraw.export.LayeredOutput
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineStore
import com.ritim.ritimcraw.data.timeline.TrackKind
import com.ritim.ritimcraw.engine.EditorPreviewSession
import com.ritim.ritimcraw.engine.PreviewFrame
import com.ritim.ritimcraw.engine.PreviewRenderer
import com.ritim.ritimcraw.engine.PreviewSessions
import com.ritim.ritimcraw.engine.PreviewTiers
import com.ritim.ritimcraw.export.NativeProjectStage
import com.ritim.ritimcraw.engine.PtsTimeline
import com.ritim.ritimcraw.engine.SourcePathDecision
import com.ritim.ritimcraw.engine.SourcePath
import com.ritim.ritimcraw.engine.DecodedStill
import com.ritim.ritimcraw.engine.StillImageDecoder
import com.ritim.ritimcraw.data.timeline.StillCacheKey
import com.ritim.ritimcraw.data.timeline.StillClips
import com.ritim.ritimcraw.data.timeline.StillDecode
import com.ritim.ritimcraw.ui.theme.RitimTheme
import com.ritim.ritimcraw.ui.timeline.playback.AndroidAudioSystem
import com.ritim.ritimcraw.ui.timeline.playback.AudioFocusCoordinator
import com.ritim.ritimcraw.ui.timeline.playback.AudioTrackPreviewSink
import com.ritim.ritimcraw.ui.timeline.playback.PreviewAudioEngine
import com.ritim.ritimcraw.ui.timeline.playback.PreviewMixInput
import com.ritim.ritimcraw.ui.timeline.playback.TimelinePlayback
import com.ritim.ritimcraw.ui.timeline.playback.TransportAction
import com.ritim.ritimcraw.export.MediaCodecExportAudioSources
import com.ritim.ritimcraw.export.TimelineAudioMix
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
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
 * CENTRE-FIXED PLAYHEAD + VIRTUAL SCROLL (TL-M4a, replaces the TL-M3
 * horizontalScroll): the playhead sits at the lane area's horizontal centre
 * and the playhead FRAME is the scroll position — scrolling IS changing
 * [playheadFrame] (saveable, like the zoom and the selection). Every
 * on-screen x is `centerX + (frame - playhead) * pxPerFrame`
 * ([TimelineViewport], computed relative to the playhead in Double so a
 * 6e7-frame position keeps single-frame precision), and NOTHING is laid out
 * wider than the viewport: clip blocks are laid out as their viewport-
 * clipped slice, so Compose's ~262143px layout ceiling no longer bounds the
 * zoom (TimelineZoom's content-width cap is gone — a 2-hour project reaches
 * frame level). The ScrollState, the pending-scroll anchor machine and the
 * focal-point scroll anchoring are deleted: the playhead IS the anchor.
 * [TimelineSurface] (TimelineSurface.kt) renders the ruler/lanes/blocks and
 * owns the ONE pointer detector; only the clips near the playhead are
 * composed, selected by a coarse bucket so playback (the playhead moves
 * every frame) never recomposes the blocks.
 *
 * TOUCH RULES (TimelineGestures, ONE hit test + ONE detector — the nested
 * pointerInput race is gone): one finger dragging an empty lane, the ruler
 * or an unselected clip SCRUBS the playhead (content follows the finger; a
 * flick FLINGS with a decay, clamped to 0..length; the rest position is
 * always a whole frame; clip edges, 0 and length attract it within the 14dp
 * snap pull with the TL-M2 edge tick; any scrub pauses playback). A tap on a
 * clip selects/deselects it, a tap on the ruler JUMPS to that frame. MOVING
 * a clip takes a ~350ms LONG PRESS on its body (LongPress haptic) and then a
 * drag — with the finger near a lane edge the CONTENT auto-scrolls. TRIM:
 * the SELECTED clip's 48dp edge zones; the playhead is a snap candidate for
 * the trimmed edge. Two fingers PINCH-ZOOM anchored on the playhead (the
 * running move/trim/scrub is cancelled with no undo step). The fit button
 * animates to "the whole timeline spans the viewport" (and back to the
 * default scale), also anchored on the playhead.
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
 * AUDIO (WP 4.4, docs/PREVIEW_AUDIO.md): ONE real-time mix of EVERY
 * audio-track clip (a video's linked sound and independent audio clips
 * alike; stills are silent) through the SAME recipe the export uses
 * (TimelineAudioMix: AudioPlan.mixPlan + the AUD-02 link gate + the
 * WP 1.2 track mute/solo flags + master + limiter) into ONE AudioTrack
 * ([PreviewAudioEngine]). The playback loop's clock IS that sink's
 * clock ([TransportClock]: getTimestamp, head-position fallback, wall
 * clock when there is no audio to follow): video frames are picked from
 * it and the playhead follows it. Pause pauses the sink; every play
 * re-primes at the playhead (flush + limiter reset); a scrub / frame
 * step pauses (no scrub or jog audio); the plan's end stops it. Audio
 * focus / noisy / route events go through [AudioFocusCoordinator].
 * The library's single-clip editor keeps its own EditorAudioPlayback.
 *
 * PREVIEW V1 LIMITS (documented honestly): the preview renders the
 * NEUTRAL grade (the timeline applies per-source grades at export;
 * grading preview in the timeline waits for a later milestone);
 * audio-less sources play video-only; MCRAW sources' embedded audio is
 * not readable by the shared decoder (MediaExtractor) — silent in the
 * preview exactly as in the export (docs/PREVIEW_AUDIO.md §8).
 *
 * CHROME (TL-M4b): the screen is TOP BAR (back + white Export pill) /
 * PREVIEW / TRANSPORT ROW (track-density toggle, frame-back, play, frame-
 * forward, undo, redo) / the ruler + lanes (with a round "+" at the last
 * clip's end) / a contextual TOOLBAR (TimelineToolbar — its content is the
 * pure TimelineToolbarModel). The pieces live in TimelineChrome.kt and
 * TimelineToolbar.kt and call back through ONE State<ChromeActions>, so a
 * playback-frame recomposition of this screen does not recompose them.
 *
 * ADD PATH (WP 2.3, docs/MEDIA_PANEL.md): the toolbar's Add and the
 * round "+" open the MEDIA PANEL ([MediaPanelHost]) — a type picker (Video /
 * Audio / Image; a LONG PRESS jumps straight to the last used type) and a
 * Tall sheet listing the Library's sources of that type (search, multi-
 * select, "In project" / offline badges, a Folder tab that imports into the
 * Library first). The placement is the pure [MediaPanelPlanner]: video is
 * APPENDED to the video track at [TimelineGeometry.appendStart] (the v1
 * rule), audio lands at the playhead on the first audio track with room;
 * the picked sources go in as ONE recorded edit (one undo step), with
 * [TimelineIds.newId]-minted ids. A video clip's duration is the source's
 * probed frameCount, or the documented placeholder when the stats pass has
 * not probed it yet.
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
 * transaction, one undo step. A drag cancelled (finger lost, a second
 * finger, gesture stolen) discards the preview and commits nothing. The
 * preview is exactly what the drop does, by construction: both run the
 * same pure functions on the same inputs, and the drag's base is the
 * COMMITTED project (previews never feed previews), so the commit lands
 * where the preview showed. A MOVE drag tracks the finger's TIME
 * coordinate (not accumulated px), so the edge auto-scroll — which moves
 * the playhead with no finger event — keeps the clip under the finger.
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
    // WP 4.3: the open project's retimed-audio cache folder (null = retimed clips stay silent).
    retimeCacheDir: java.io.File? = null,
    sourceMimeFor: (String) -> String? = { null },
    sourceThumbnailAt: (String) -> String? = { null },
    // TL-S2: the shell's thumbnail generation revision (bumped after every
    // pass) and its one-source generator. The add-clip picker re-reads its
    // rows on the revision and asks the generator, one source at a time,
    // for every thumbnail that is still missing while it is open.
    thumbnailRevision: Int = 0,
    requestThumbnail: suspend (MediaSource) -> Unit = {},
    // WP 2.3: the media panel's offline badges (the open project's MediaCheck
    // verdicts by source id) and the Folder tab's seams (null = no Folder tab).
    mediaOffline: Map<String, MediaOffline> = emptyMap(),
    // WP 1.6: sources the check could not reach right now (TEMPORARILY_UNAVAILABLE) — soft look only.
    mediaUnreachable: Set<String> = emptySet(),
    folderHost: MediaPanelFolderHost? = null,
    // WP 5.3 (docs/PREVIEW_COLOR.md): the library seam the clip snapshots fall back to and the LUT
    // files — the SAME seams the timeline export reads, so the preview renders the export's colour.
    gradeLibrary: com.ritim.ritimcraw.data.timeline.GradeLibrary =
        com.ritim.ritimcraw.data.timeline.GradeLibrary.NEUTRAL,
    lutPathFor: (String?) -> String? = { null },
    // WP 5.5: the library's imported LUTs for the Light mode's Look / node LUT lists (read-only here;
    // import and management stay in the Library clip editor).
    lutEntries: List<com.ritim.ritimcraw.data.LutInfo> = emptyList(),
    cameraProfileEntries: List<com.ritim.ritimcraw.data.CameraProfileInfo> = emptyList(),
    // WP 4.4: the source's proxy state and the shortcut into the existing proxy build (the reverse-preview hint).
    proxyStatusFor: (String) -> com.ritim.ritimcraw.proxy.ProxyStatus = { com.ritim.ritimcraw.proxy.ProxyStatus.None },
    onCreateProxy: ((sourceId: String) -> Unit)? = null,
    onBack: () -> Unit,
    onExportTimeline: (TimelineProject, selectedClipId: String?) -> Unit = { _, _ -> },
    /**
     * WP 11.3 (c): Light mode's one-shot ML preview — (project, output frame, strength, model id) -> the
     * centred full-resolution crop before / after. Null = no "ML preview" chip.
     */
    mlPreview: (suspend (TimelineProject, Int, Float, String) -> Result<com.ritim.ritimcraw.ml.MlPreviewResult>)? = null,
) {
    RitimTheme(editor = true) {
        // ---- state holder (see KDoc) ----
        // WP 2.3 (closes the WP 2.1 gap): the transition integrity pass clamps to REAL handles —
        // the Library's sources and the measured fps / frame counts, read at edit time.
        val sourcesNow by rememberUpdatedState(sources)
        val metadataNow by rememberUpdatedState(metadata)
        // WP 7.5: where a DNG sequence keeps its paired-WAV sync (sources/<id>/dngseq.meta).
        val appFilesDir = androidx.compose.ui.platform.LocalContext.current.filesDir
        val sourceFacts: () -> TimelineSourceFacts = remember {
            {
                TimelineSourceFacts(
                    sourcesNow.associateBy { it.id },
                    fpsMeasured = { id -> metadataNow.get(id)?.fpsMeasured?.value },
                    frameCount = { id -> metadataNow.get(id)?.frameCount?.value },
                )
            }
        }
        val history = remember(store) { TimelineHistory(store.load(), sourceFacts) }
        var project by remember(store) { mutableStateOf(history.project) }
        var canUndo by remember { mutableStateOf(history.canUndo) }
        var canRedo by remember { mutableStateOf(history.canRedo) }
        var selectedClipId by rememberSaveable { mutableStateOf<String?>(null) }
        // WP 2.3: the selected transition chip (exclusive with the clip selection), the open
        // transition sheet's slot and the clip-edge fade menu (session state, every action committed).
        var selectedTransitionId by rememberSaveable { mutableStateOf<String?>(null) }
        var transitionSheetSlot by remember { mutableStateOf<TransitionSlot?>(null) }
        var edgeMenuSlot by remember { mutableStateOf<TransitionSlot?>(null) }
        val edgeArm = remember { EdgeLongPressArm() }
        // The playhead frame IS the horizontal scroll position (TL-M4a): the
        // MutableState itself is kept so draw/layout/placement code can read
        // it through a stable provider (no recomposition per playback frame).
        val playheadState = rememberSaveable { mutableStateOf(0.0) }
        var playheadFrame by playheadState
        // WP 2.3: the media panel's open sheet (null / the type picker / a
        // type's panel — MediaPanelStage), saveable like the old dialog flag.
        var mediaStage by rememberSaveable { mutableStateOf<String?>(null) }
        // TL-M4b: lane density (the transport row's left toggle): compact vs
        // the normal TL-M2 lanes. Saveable (a view preference like the zoom);
        // the lane height animates between the two.
        var compactTracks by rememberSaveable { mutableStateOf(false) }
        // The transport state (see KDoc, PREVIEW): saveable so process
        // death mid-play restores PAUSED, never a loop that thinks it
        // is running against a dead wall clock.
        var isPlaying by rememberSaveable { mutableStateOf(false) }
        // (WP 4.6) The audio clip bar's open sheet: one parameter slider, or the
        // track picker. NOT saveable (every commit is already saved).
        var audioParam by remember { mutableStateOf<AudioClipOptions.Param?>(null) }
        var showMoveTrack by remember { mutableStateOf(false) }
        // (WP 4.6) What the media panel's pick is FOR: null = a normal add,
        // "replace:<clipId>" = Kaynağı değiştir, "track:<id>" / "vtrack:<n>" = Ses ekle.
        var mediaTarget by remember { mutableStateOf<String?>(null) }
        // WP 3.2: the media panel's video-track placement (null = appended to V1).
        var mediaPlacement by remember { mutableStateOf<MediaTrackPlacement?>(null) }
        // (WP 4.6) ONE undo order over timeline edits AND audio-row writes.
        val journal = remember(store) { EditJournal() }
        // (WP 5.5 x 4.3) history.recordedSteps already put on the journal.
        val journalSeenSteps = remember(store) { LongArray(1) }
        // (F4-1) The caption edit sheet: same session rule as the audio
        // sheet — NOT saveable; the saveable selection reopens it.
        var showCaptionSheet by remember { mutableStateOf(false) }
        // (TL-P1) The project settings sheet (resolution / fps / orientation):
        // same session rule — NOT saveable; every choice is already one
        // committed history edit.
        var showSettingsSheet by remember { mutableStateOf(false) }
        // (WP 3.1) The track menu (RitimSheet): the row's key (track id or "virtual:N"),
        // same session rule — NOT saveable; every action is already one history edit.
        var trackMenuKey by remember { mutableStateOf<String?>(null) }
        // (WP 3.1) The audio section's vertical scroll: ONE state shared by the header
        // column and the lanes (docs/TRACKS.md §4).
        val audioScroll = rememberScrollState()
        var audioViewportPx by remember { mutableStateOf(0) }
        val lockToastContext = androidx.compose.ui.platform.LocalContext.current
        val lockedMessage = stringResource(R.string.timeline_track_locked_refused, "%s")
        // The CURRENT audio state, reloaded from the store after every
        // audio write so the sheet always renders the record on disk
        // (the sheet's honesty rule). One state write per action.
        var audioProject by remember { mutableStateOf(audio.load()) }

        // (TL-P1) A project fps change (or its undo/redo) re-interprets every
        // frame number — the playhead too: keep its TIME, and stop playback
        // (a running loop was paced on the old grid).
        fun followFpsChange(beforeFps: com.ritim.ritimcraw.data.timeline.FrameRate) {
            val afterFps = history.project.output.rate
            if (beforeFps != afterFps) {
                isPlaying = false
                playheadFrame = TimelineSettingsModel.rescalePlayhead(playheadFrame, beforeFps, afterFps)
            }
        }

        /** (WP 3.1) The lock rule's UI feedback: a short toast naming the track. */
        fun tellLocked(track: TimelineTrack) {
            val name = track.name ?: TimelineTracks.rows(history.project)
                .firstOrNull { (it as? TimelineTracks.Row.Real)?.track?.id == track.id }
                ?.let { TimelineTracks.shortLabel(it) } ?: track.id
            android.widget.Toast.makeText(lockToastContext, lockedMessage.replace("%s", name), android.widget.Toast.LENGTH_SHORT).show()
        }

        fun applyEdit(edit: TimelineEdit) {
            // WP 3.1: an edit touching a clip on a LOCKED track is refused (pure rule).
            TimelineTracks.lockedTrackFor(history.project, edit)?.let {
                tellLocked(it)
                return
            }
            val beforeFps = history.project.output.rate
            val before = history.project
            project = history.apply(edit)
            if (project !== before) {
                journal.recordTimeline()
                journalSeenSteps[0] = history.recordedSteps
            }
            followFpsChange(beforeFps)
            canUndo = journal.canUndo
            canRedo = journal.canRedo
        }

        fun undo() {
            // WP 5.5: a Light-mode drag's merged step closes before undo (docs/LIGHT_MODE.md).
            history.closeMerge()
            val beforeFps = history.project.output.rate
            when (val e = journal.undo()) {
                EditJournal.Entry.Timeline -> project = history.undo()
                is EditJournal.Entry.Audio -> {
                    audio.save(e.before)
                    audioProject = e.before
                }
                // WP 5.7: one step over both stores (colour paste + sound, source replace, split rows).
                is EditJournal.Entry.TimelineAndAudio -> {
                    project = history.undo()
                    audio.save(e.before)
                    audioProject = e.before
                }
                null -> Unit
            }
            followFpsChange(beforeFps)
            canUndo = journal.canUndo
            canRedo = journal.canRedo
        }

        fun redo() {
            history.closeMerge()
            val beforeFps = history.project.output.rate
            when (val e = journal.redo()) {
                EditJournal.Entry.Timeline -> project = history.redo()
                is EditJournal.Entry.Audio -> {
                    audio.save(e.after)
                    audioProject = e.after
                }
                is EditJournal.Entry.TimelineAndAudio -> {
                    project = history.redo()
                    audio.save(e.after)
                    audioProject = e.after
                }
                null -> Unit
            }
            followFpsChange(beforeFps)
            canUndo = journal.canUndo
            canRedo = journal.canRedo
        }

        val saveAndClose = {
            store.save(project)
            onBack()
        }
        BackHandler { saveAndClose() }

        // WP 2.3: the media panel's add — the pure planner decides track and
        // frame (docs/MEDIA_PANEL.md §4); ONE recorded edit for the whole
        // pick. The honest audio-pair gate (AUD-06) is unchanged: ONLY a
        // KNOWN-present audio field with a real sample rate mints the linked
        // pair — never a guess; everything else adds the video clip alone.
        fun hasAudioPair(source: MediaSource): Boolean {
            val audioField = metadata.get(source.id)?.audio
            val audioSummary = audioField?.value
            return audioField?.status == FieldStatus.KNOWN &&
                audioSummary != null &&
                audioSummary.present &&
                audioSummary.sampleRateHz > 0
        }

        /**
         * The source's KNOWN sample rate (AUD-06 gate), 0 = unknown. A video source reads
         * its metadata record; (WP 4.6) an AUDIO source — whose metadata record is the
         * all-UNKNOWN `notVideo` one — reads its Library record's probed audio facts.
         */
        fun knownRateOf(sourceId: String?): Int {
            if (sourceId == null) return 0
            val field = metadata.get(sourceId)?.audio
            val a = field?.value
            if (field?.status == FieldStatus.KNOWN && a != null && a.present && a.sampleRateHz > 0) return a.sampleRateHz
            return sources.firstOrNull { it.id == sourceId }?.audio?.sampleRateHz?.takeIf { it > 0 } ?: 0
        }

        fun addMedia(type: MediaPanelType, picked: List<MediaSource>): Boolean {
            val target = mediaTarget
            // (WP 4.6) Kaynağı değiştir: one audio source into the clip's slot.
            if (target != null && target.startsWith("replace:")) {
                val clipId = target.removePrefix("replace:")
                val s = picked.firstOrNull { MediaPanelType.AUDIO.matches(it.kind) } ?: return false
                val frames = if (s.durationUs > 0L) {
                    MediaPanelPlanner.audioDurationFrames(s.durationUs, project.output.rate)
                } else {
                    Double.MAX_VALUE // unknown length: keep the slot
                }
                val before = project
                applyEdit(TimelineEdit.ReplaceAudioSource(clipId, s.id, frames))
                if (project === before) return false
                // The clip's settings row follows its new source (level/pan/fades kept).
                // WP 5.7: the row write rides the replace's undo step.
                audioProject.clip(clipId)?.let { row ->
                    val rate = knownRateOf(s.id).takeIf { it > 0 } ?: row.sampleRateHz
                    val next = audioProject.copy(
                        clips = audioProject.clips.map {
                            if (it.id == clipId) it.copy(sourceId = s.id, sampleRateHz = rate) else it
                        },
                    )
                    journal.amendLastWithAudio(audioProject, next)
                    audio.save(next)
                    audioProject = next
                    canUndo = journal.canUndo
                    canRedo = journal.canRedo
                }
                mediaTarget = null
                return true
            }
            // (WP 4.6) Ses ekle on one audio track (a virtual row is made real in the same step).
            var adds: List<TimelineEdit> = emptyList()
            var trackId: String? = null
            if (target != null && target.startsWith("track:")) {
                trackId = target.removePrefix("track:")
            } else if (target != null && target.startsWith("vtrack:")) {
                val (a, id) = TimelineTracks.materialize(project, target.removePrefix("vtrack:").toInt()) {
                    TimelineIds.newId("a")
                }
                adds = a
                trackId = id ?: return false
            }
            // (WP 3.2) Seçili şeride / üst şeride ekle: VIDEO / IMAGE on the selected clip's
            // video track or the one above it (a new top track rides the same undo step).
            var videoTrackId: String? = null
            val placement = mediaPlacement
            val selectedVideoTrack = project.clip(selectedClipId ?: "")?.trackId
                ?.takeIf { project.track(it)?.kind == TrackKind.VIDEO }
            if (placement != null && selectedVideoTrack != null && type != MediaPanelType.AUDIO) {
                val (a, id) = MediaPanelPlanner.placementTrack(project, selectedVideoTrack, placement) {
                    TimelineIds.newId("v")
                }
                adds = adds + a
                videoTrackId = id ?: return false
            }
            val base = adds.fold(project) { p, e -> e.apply(p) }
            val plan = MediaPanelPlanner.plan(
                project = base,
                type = type,
                picked = picked,
                playhead = playheadFrame,
                hasAudioPair = ::hasAudioPair,
                newId = { TimelineIds.newId() },
                // WP 5.5 (docs/CLIP_GRADE_SNAPSHOT.md §4): a video clip copies its source's
                // library grade AT ADD TIME.
                gradeSnapshotFor = { sourceId ->
                    com.ritim.ritimcraw.data.timeline.ClipGradeSnapshots.snapshotValue(
                        sourceId, gradeLibrary, System.currentTimeMillis(),
                    )
                },
                sourceFps = { source -> metadata.get(source.id)?.fpsMeasured?.value },
                targetTrackId = trackId,
                videoTrackId = videoTrackId,
                // WP 7.5: a DNG sequence's paired WAV lands as its linked audio.
                pairedAudio = { source -> DngAudioPairs.of(appFilesDir, source, sourcesNow) },
            ) ?: return false
            applyEdit(if (adds.isEmpty()) plan.edit else TimelineEdit.Batch(adds + plan.edit))
            selectedClipId = plan.selectClipId
            MediaPanelMemory.session.added(type)
            mediaTarget = null
            return true
        }

        // ---- audio actions (AUD-02/AUD-03, the sheet's appliers) ----
        // Every action is the same honest shape: load the CURRENT
        // record, apply the pure op, save, reload into state — so the
        // sheet always renders what is on disk. These writes are NOT
        // recorded as timeline undo steps (the v1 rule the sheet's
        // KDoc documents): they are explicit state-machine transitions
        // and settings writes into the AudioStore, not timeline edits.
        fun applyAudio(record: Boolean = false, attach: Boolean = false, action: (AudioProject) -> AudioProject) {
            val current = audio.load()
            val next = action(current)
            audio.save(next)
            audioProject = next
            // (WP 4.6) a user's level/pan/fade commit is ONE undo step.
            if (record) {
                journal.recordAudio(current, next)
            } else if (attach) {
                // (WP 5.7) the row write belongs to the timeline step just applied (a split's
                // right-piece row): folded into it, so one undo reverts both.
                journal.amendLastWithAudio(current, next)
            }
            canUndo = journal.canUndo
            canRedo = journal.canRedo
        }

        val density = LocalDensity.current
        // TL-M4a F8 + TL-M4b: the ruler band grows with the font scale; the lane
        // height follows the density toggle (animated). ONE source of truth for
        // the header spacer, the hit test and the surface layout.
        val rulerHeight = rememberRulerHeight()
        val laneHeight by animateDpAsState(
            targetValue = TimelineGeometry.laneHeightDp(compactTracks).dp,
            label = "timeline-lane-height",
        )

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
        // WP 3.2: the video track a running move drag would drop the clip on (another
        // video row under the finger), highlighted on the surface; null = its own track.
        var dropTrackId by remember { mutableStateOf<String?>(null) }
        // WP 3.2: the real track row under a surface y (bound below, next to the hit test).
        var trackAtY: (Float) -> com.ritim.ritimcraw.data.timeline.TimelineTrack? = { null }

        // ---- TL-M3/M4a: zoom + the centre-fixed playhead (see KDoc) ----
        // dp per frame, saveable (rotation + process death keep the
        // zoom); first open = the old fixed 4dp scale. EVERY reader goes
        // through [currentPxPerFrame]: the gesture closures live inside
        // long-lived pointerInput blocks and coroutines, so they must
        // read the state at CALL time, never a px value captured at
        // composition.
        var dpPerFrame by rememberSaveable {
            mutableStateOf(TimelineZoom.DEFAULT_DP_PER_FRAME)
        }
        // The lane viewport's width in px (0 until first measured).
        var viewportWidthPx by remember { mutableStateOf(0) }
        val snapThresholdPx = with(density) { SnapThreshold.toPx() }
        fun currentPxPerFrame(): Float =
            density.density * TimelineZoom.effectiveDpPerFrame(dpPerFrame)
        val pxPerFrame = currentPxPerFrame()
        /** The snap pull, converted from screen distance at the CURRENT scale. */
        fun snapThresholdNow(): Double =
            TimelineGeometry.snapThresholdFrames(currentPxPerFrame(), snapThresholdPx)
        /** The playhead's screen x: the lane viewport's centre. */
        fun centerXNow(): Float = viewportWidthPx / 2f
        // Live reads (state at call time) for the long-running gesture code.
        fun liveProject(): TimelineProject = dragPreview ?: project
        fun liveLength(): Double = TimelineOps.resolveLength(liveProject())
        // The running animations (fling / ruler jump / fit zoom / the move
        // drag's edge auto-scroll) and the scrub's frozen bookkeeping: plain
        // holders mutated in place — they never recompose anything.
        val motion = remember { MotionJobs() }
        val scrubState = remember { ScrubGestureState() }
        val motionScope = rememberCoroutineScope()

        /** Stops a fling / ruler-jump animation (a finger, play or pinch took over). */
        fun cancelMotion() {
            motion.fling?.cancel()
            motion.fling = null
            motion.seek?.cancel()
            motion.seek = null
        }

        /** The playhead rests on a WHOLE frame (the model's timebase). */
        fun settleToWholeFrame() {
            playheadFrame = TimelineViewport.clampPlayhead(
                Math.round(playheadFrame).toDouble(),
                liveLength(),
            )
        }

        fun gestureStart(token: String, candidates: List<Double>) {
            if (drag.token != null) return // one gesture at a time
            drag.begin(token, candidates)
        }

        /**
         * MOVE drag (TL-03, TL-M4a): the clip follows the FINGER'S TIME
         * coordinate — the frame under the finger now minus the frame under
         * it at the long press — so it stays under the finger while the
         * auto-scroll below slides the content (the playhead frame changes
         * with no finger event). Snap, haptic tick and the one-edit preview
         * are the TL-M2 logic unchanged.
         */
        fun updateMove(clipId: String) {
            if (drag.token != "m:$clipId") return
            val clip = project.clip(clipId) ?: return
            val fingerFrame = TimelineViewport.screenXToFrame(
                drag.fingerX, playheadFrame, centerXNow(), currentPxPerFrame(),
            )
            val delta = Math.round(fingerFrame - drag.downFrame).toDouble()
            // F5: the target start is bounded too (committed length + one
            // viewport, frozen at gesture start): dragging into open space past
            // the end is fine, a runaway is not.
            val start = TimelineGeometry.clampMoveStart(
                TimelineGeometry.moveDragStart(clip, delta, drag.candidates, snapThresholdNow()),
                drag.committedLength,
                drag.viewportFrames,
            )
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
            // WP 3.2: a video clip dragged over another video row drops onto that track.
            val rowTrack = if (drag.fingerY.isNaN()) null else trackAtY(drag.fingerY)
            val newTrack = TimelineTracks.dropTrack(project, clipId, rowTrack)?.takeIf { it != clip.trackId }
            if (newTrack != dropTrackId) {
                if (newTrack != null) tick()
                dropTrackId = newTrack
            }
            val edit = TimelineGeometry.moveEdit(clip, start, newTrack)
            pendingEdit = edit
            dragPreview = edit?.apply(project) ?: project
        }

        /**
         * The move drag's EDGE AUTO-SCROLL: while the finger sits in a lane
         * edge zone the CONTENT slides (the playhead frame moves — it IS the
         * scroll position) at a speed proportional to the finger's depth in
         * the zone, bounded (AutoScrollMaxDpPerSec), and the clip's
         * time coordinate follows. Runs one frame at a time until the
         * gesture ends (the token changes).
         */
        suspend fun autoScrollWhileMoving(clipId: String) {
            var last = androidx.compose.runtime.withFrameNanos { it }
            while (drag.token == "m:$clipId") {
                val now = androidx.compose.runtime.withFrameNanos { it }
                val dt = (now - last) / 1_000_000_000.0
                last = now
                val px = currentPxPerFrame()
                val maxFramesPerSec = with(density) { AutoScrollMaxDpPerSec.toPx() }.toDouble() / px
                val v = TimelineViewport.autoScrollVelocity(
                    fingerX = drag.fingerX,
                    viewportPx = viewportWidthPx.toFloat(),
                    edgeZonePx = with(density) { AutoScrollEdgeZone.toPx() },
                    maxFramesPerSec = maxFramesPerSec,
                )
                if (v != 0.0) {
                    // F5: bounded by the limit FROZEN at gesture start — the
                    // live length grows with the dragged clip and used to be
                    // the only bound, so the scroll chased the clip forever.
                    val next = TimelineViewport.autoScrollPlayhead(
                        current = playheadFrame,
                        velocityFramesPerSec = v,
                        dtSec = dt,
                        liveLength = liveLength(),
                        moveLimit = TimelineGeometry.moveStartLimit(drag.committedLength, drag.viewportFrames),
                    )
                    if (next != playheadFrame) {
                        playheadFrame = next
                        updateMove(clipId)
                    }
                }
            }
        }

        /** True (and the toast shown) when [clipId] sits on a locked track. */
        fun refuseLocked(clipId: String): Boolean {
            val t = project.clip(clipId)?.let { project.track(it.trackId) }?.takeIf { it.locked } ?: return false
            tellLocked(t)
            return true
        }

        fun moveStart(clipId: String, fingerX: Float) {
            if (refuseLocked(clipId)) return
            isPlaying = false
            cancelMotion()
            gestureStart("m:$clipId", TimelineOps.snapCandidates(project))
            if (drag.token != "m:$clipId") return
            drag.fingerX = fingerX
            drag.committedLength = TimelineOps.resolveLength(project)
            drag.viewportFrames = viewportWidthPx / currentPxPerFrame().toDouble()
            drag.downFrame = TimelineViewport.screenXToFrame(
                fingerX, playheadFrame, centerXNow(), currentPxPerFrame(),
            )
            motion.autoScroll?.cancel()
            motion.autoScroll = motionScope.launch { autoScrollWhileMoving(clipId) }
        }

        fun moveDragTo(clipId: String, fingerX: Float, fingerY: Float) {
            if (drag.token != "m:$clipId") return
            drag.fingerX = fingerX
            drag.fingerY = fingerY
            updateMove(clipId)
        }

        fun trimStart(clipId: String, edge: TrimEdge) {
            if (refuseLocked(clipId)) return
            isPlaying = false
            cancelMotion()
            gestureStart("t:$clipId:${edge.name}", emptyList())
        }

        fun trimDrag(clipId: String, edge: TrimEdge, dxPx: Float) {
            if (drag.token != "t:$clipId:${edge.name}") return
            drag.accumulatedPx += dxPx
            val clip = project.clip(clipId) ?: return
            val rawDelta = TimelineGeometry.dragDeltaFrames(drag.accumulatedPx, currentPxPerFrame())
            // TL-M4a: the PLAYHEAD is a snap candidate for the dragged edge
            // (TL-M2's trim had none) — "bring the edge to the playhead" is
            // the centre-fixed playhead's natural precision tool. The tick
            // fires on a NEW landing, like the move drag's.
            val threshold = snapThresholdNow()
            val landed = TimelineGeometry.trimSnapLanding(clip, edge, rawDelta, playheadFrame, threshold)
            if (TimelineHaptics.shouldTick(drag.lastSnap, landed)) tick()
            drag.lastSnap = landed
            val delta = TimelineGeometry.trimDeltaSnappedToPlayhead(clip, edge, rawDelta, playheadFrame, threshold)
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
            dropTrackId = null
            drag.reset()
        }

        /** Drag cancel: discard the preview, commit nothing. */
        fun gestureCancel(token: String) {
            if (drag.token != token) return
            pendingEdit = null
            dragPreview = null
            dropTrackId = null
            drag.reset()
        }

        /** WP 2.3: a selected chip's edge handle drag starts (token "x:<id>"). */
        fun transitionResizeStart(id: String, @Suppress("UNUSED_PARAMETER") atStart: Boolean) {
            val t = project.transition(id) ?: return
            project.track(t.trackId)?.takeIf { it.locked }?.let {
                tellLocked(it)
                return
            }
            isPlaying = false
            cancelMotion()
            gestureStart("x:$id", emptyList())
            drag.lastSnap = t.durationFrames.toDouble()
        }

        /**
         * WP 2.3: the handle follows the finger; the duration is clamped to the
         * handles ([TransitionUi.withDuration]) and every new frame ticks. The
         * preview is the one-edit drag preview; the release commits it once.
         */
        fun transitionResize(id: String, atStart: Boolean, fingerX: Float) {
            if (drag.token != "x:$id") return
            val t = project.transition(id) ?: return
            val iv = TransitionGeometry.interval(project, t) ?: return
            val finger = TimelineViewport.screenXToFrame(fingerX, playheadFrame, centerXNow(), currentPxPerFrame())
            val want = TransitionUi.durationFromHandle(t, iv.cut, atStart, finger)
            val next = TransitionUi.withDuration(project, sourceFacts(), t, want) ?: return
            val frames = next.durationFrames.toDouble()
            if (drag.lastSnap != frames) tick()
            drag.lastSnap = frames
            val edit = TimelineEdit.UpdateTransition(next)
            pendingEdit = edit
            dragPreview = edit.apply(project)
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
            displayProject.track(selected.trackId)?.kind == TrackKind.AUDIO -> selected.id
            else -> selected.linkedAudioId?.let { linkedId ->
                if (displayProject.clip(linkedId) != null) linkedId else null
            }
        }
        val selectedSourceId = selected?.sourceId
        // (WP 4.3/4.6) The audio clip bar's facts.
        val selectedIsAudio = selected != null && displayProject.track(selected.trackId)?.kind == TrackKind.AUDIO
        val selectedLinked = selected != null && TimelineOps.linkedPartner(displayProject, selected.id) != null
        val selectedAudioEditable = selectedIsAudio && selected != null &&
            (audioProject.clip(selected.id) != null || knownRateOf(selected.sourceId) > 0)
        val moveTargets = if (selectedIsAudio && selected != null) {
            AudioClipOptions.moveTargets(displayProject, selected.id)
        } else {
            emptyList()
        }
        // (TL-P1) The selected VIDEO clip's source facts as one dim line: only
        // the KNOWN metadata fields (an unknown one is dropped, never guessed).
        val clipInfoSourceId = selected
            ?.takeIf { displayProject.track(it.trackId)?.kind == TrackKind.VIDEO }
            ?.sourceId
        val clipInfoText: String? = remember(clipInfoSourceId, metadata) {
            clipInfoSourceId?.let { id ->
                metadata.get(id)?.let { rec ->
                    val size = ClipInfoChip.parseResolution(rec.resolution.value)
                    ClipInfoChip.text(size?.first, size?.second, rec.fpsMeasured.value, rec.durationUs.value)
                }
            }
        }
        // (WP 4.4) A reversed compressed clip whose reverse preview cannot keep real time: recommend a proxy.
        val reverseHintSourceId: String? = selected
            ?.takeIf { displayProject.track(it.trackId)?.kind == TrackKind.VIDEO }
            ?.takeIf { c -> c.timeMap?.let { com.ritim.ritimcraw.data.timeline.ClipTimeMapWire.decode(it) }?.reverse == true }
            ?.sourceId
            ?.takeIf { id ->
                val rec = metadata.get(id)
                val size = ClipInfoChip.parseResolution(rec?.resolution?.value)
                ReverseProxyHint.show(
                    sources.firstOrNull { it.id == id }?.kind, true,
                    size?.first, size?.second, rec?.fpsMeasured?.value, proxyStatusFor(id),
                )
            }
        val sourceNames = remember(sources) {
            sources.associate { it.id to it.displayOrId }
        }

        // ---- TL-M3/M4a: zoom control (pinch + fit), see KDoc, ZOOM ----
        // The playhead is the zoom's ANCHOR: it stays at the centre, so a
        // zoom step is just the scale change — no scroll to re-anchor.
        // The previous limit state of the running pinch (plain holder —
        // read/written in the pointer handler only; see TimelineHaptics).
        var lastZoomLimit by remember { mutableStateOf(TimelineZoom.Limit.NONE) }

        /** Applies [newDp] (clamped). Returns the zoom's limit state after the step. */
        fun zoomTo(newDp: Float): TimelineZoom.Limit {
            val d = density.density
            val vp = viewportWidthPx.toFloat()
            val len = liveLength()
            val clamped = TimelineZoom.clamp(newDp, len, vp, d)
            dpPerFrame = clamped
            return TimelineZoom.limitOf(clamped, len, vp, d)
        }

        // Fit toggle: everything on screen at ANY playhead position (TL-Z1:
        // the zoom whose whole timeline fits in HALF the viewport, see
        // TimelineZoom.fitDpPerFrame) — or, when already fit, back to the default
        // scale. Animated in LOG space (a constant perceived zoom speed),
        // anchored on the playhead like every zoom.
        fun toggleFit() {
            val d = density.density
            val vp = viewportWidthPx.toFloat()
            val len = liveLength()
            val target = if (TimelineZoom.isFit(dpPerFrame, len, vp, d)) {
                TimelineZoom.DEFAULT_DP_PER_FRAME
            } else {
                TimelineZoom.fitDpPerFrame(len, vp, d)
            }
            val from = dpPerFrame
            motion.zoom?.cancel()
            if (from <= 0f || target <= 0f || from == target) return
            motion.zoom = motionScope.launch {
                animate(
                    initialValue = ln(from),
                    targetValue = ln(target),
                    animationSpec = tween(durationMillis = FitAnimationMs),
                ) { value, _ -> zoomTo(exp(value)) }
                zoomTo(target)
            }
        }

        // ---- scrub / fling / ruler jump (TL-07, TL-M4a) ----
        // A scrub is a SEEK (see KDoc, PREVIEW): it pauses playback first —
        // the playhead lands where the finger put it, never snapped forward
        // by a running loop. The finger drags the CONTENT, so the playhead
        // moves against it (TimelineViewport.scrubDelta). Two frames of
        // state ride the gesture holder: [ScrubGestureState.raw] (the
        // unsnapped position the finger asked for — the magnet never eats
        // the drag) and [ScrubGestureState.last] (the previous DISPLAYED
        // playhead, the edge tick's "from").
        // TL-M2 scrub edge tick (Klipp's `it > lo && it <= hi` rule): the
        // playhead crossing a clip EDGE (the project's snap candidates:
        // clip starts/ends + the axis ends 0 and length) ticks, both
        // directions. The edge list is frozen at scrub start from the
        // COMMITTED project (clips only change on COMMIT). The first scrub
        // frame has a real "from" now (the playhead at scrub start), so no
        // stale-previous phantom tick is possible either.
        fun scrubStart() {
            isPlaying = false
            cancelMotion()
            scrubState.raw = playheadFrame
            scrubState.last = playheadFrame
            scrubState.edges = TimelineOps.snapCandidates(project, listOf(0.0, liveLength()))
        }

        fun scrubBy(dxPx: Float) {
            val len = liveLength()
            val raw = TimelineViewport.clampPlayhead(
                scrubState.raw + TimelineViewport.scrubDelta(dxPx, currentPxPerFrame()),
                len,
            )
            scrubState.raw = raw
            val snapped = TimelineViewport
                .snapPlayhead(raw, scrubState.edges, snapThresholdNow())
                .coerceIn(0.0, len)
            val prev = scrubState.last
            if (prev != null && TimelineHaptics.crossedEdge(prev, snapped, scrubState.edges)) tick()
            scrubState.last = snapped
            playheadFrame = snapped
        }

        // Release: a fast flick FLINGS (exponential decay in PX space, so the
        // feel is the same at every zoom; clamped to 0..length, it stops at
        // the ends), a slow lift just settles on the nearest whole frame.
        // Frame-accuracy rule: the drag runs on Double frames, the REST
        // position is always a whole frame.
        val flingSpec = remember {
            exponentialDecay<Float>(
                frictionMultiplier = FlingFriction,
                absVelocityThreshold = FlingStopPxPerSec,
            )
        }
        fun scrubEnd(velocityPxPerSec: Float) {
            val minV = with(density) { MinFlingVelocity.toPx() }
            val maxV = with(density) { MaxFlingVelocity.toPx() }
            val v = if (velocityPxPerSec.isFinite()) velocityPxPerSec.coerceIn(-maxV, maxV) else 0f
            if (kotlin.math.abs(v) < minV) {
                settleToWholeFrame()
                return
            }
            motion.fling?.cancel()
            motion.fling = motionScope.launch {
                val startFrame = playheadFrame
                val px = currentPxPerFrame()
                val len = liveLength()
                // value = px the CONTENT has travelled (finger's sign); the
                // playhead moves against it. The bounds are the 0 / length
                // walls expressed in that travel.
                val anim = Animatable(0f)
                anim.updateBounds(
                    lowerBound = (-(len - startFrame) * px).toFloat().coerceAtMost(0f),
                    upperBound = (startFrame * px).toFloat().coerceAtLeast(0f),
                )
                anim.animateDecay(v, flingSpec) {
                    playheadFrame = TimelineViewport.clampPlayhead(startFrame - value / px, len)
                }
                settleToWholeFrame()
            }
        }

        // Ruler tap: JUMP to that frame — snapped to the edit points like a
        // scrub, landing on a whole frame, with a short ease so the preview
        // does not teleport. Pauses playback (a seek).
        fun seekTo(x: Float) {
            isPlaying = false
            cancelMotion()
            val len = liveLength()
            val raw = TimelineViewport.screenXToFrame(x, playheadFrame, centerXNow(), currentPxPerFrame())
            val edges = TimelineOps.snapCandidates(project, listOf(0.0, len))
            val target = TimelineViewport.clampPlayhead(
                Math.round(TimelineViewport.snapPlayhead(raw, edges, snapThresholdNow())).toDouble(),
                len,
            )
            val from = playheadFrame
            motion.seek = motionScope.launch {
                animate(
                    initialValue = 0f,
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = SeekAnimationMs),
                ) { t, _ -> playheadFrame = from + (target - from) * t }
                playheadFrame = target
            }
        }

        // ---- TL-M4b: trim to the playhead + the one-frame step ----
        // Trim-to-playhead (the toolbar's Trim in / Trim out and the trim
        // handles' accessibility actions): the pure rule decides legality and
        // the edit; ONE history step, linked audio trimmed with the video by
        // the model. True when an edit was applied.
        fun trimToPlayhead(clipId: String, edge: TrimEdge): Boolean {
            val edit = TimelineGeometry.trimToPlayheadEdit(project.clip(clipId), edge, playheadFrame)
                ?: return false
            applyEdit(edit)
            return true
        }

        // One frame step (the transport's frame-back / frame-forward, also each
        // repeat of a hold): playback is PAUSED first, then the playhead steps
        // by exactly one whole frame (TimelineFrameStep) with no snapping and
        // no ease — the frame-accurate tool. Returns whether the playhead now
        // rests on the end it walked into (the single boundary tick's input).
        fun stepFrame(direction: TimelineFrameStep.Direction): Boolean {
            if (isPlaying) isPlaying = false
            cancelMotion()
            val len = liveLength()
            val target = TimelineFrameStep.next(playheadFrame, direction, len)
            playheadFrame = target
            return TimelineFrameStep.atBoundary(target, direction, len)
        }

        // ---- the single hit test (TimelineGestures.targetAt per lane) ----
        val trimZonePx = with(density) { TrimHitZone.toPx() }
        // WP 2.3: the bare cut's tap zone and a transition chip's minimum touch width.
        val cutZonePx = with(density) { TransitionUi.CUT_ZONE_DP.dp.toPx() }
        val chipTouchPx = with(density) { TransitionUi.CHIP_MIN_TOUCH_DP.dp.toPx() }
        // TL-S2: a clip's touch target is at least this wide (hit-test only).
        val minTouchWidthPx = with(density) { TimelineGestures.MIN_TOUCH_WIDTH_DP.dp.toPx() }
        val rulerHeightPx = with(density) { rulerHeight.toPx() }
        val laneStridePx = with(density) { (laneHeight + LaneSpacing).toPx() }
        val laneSpacingPx = with(density) { LaneSpacing.toPx() }
        /** The real track row under surface [y] of [shown] (null: ruler, virtual or no row). */
        fun rowTrackAt(shown: TimelineProject, y: Float): com.ritim.ritimcraw.data.timeline.TimelineTrack? {
            if (y < rulerHeightPx) return null
            // WP 3.1: fixed video rows, then the audio rows under the shared vertical scroll.
            val videoRows = TimelineTracks.topRows(shown) // WP 5.4: title rows on top
            val audioRows = TimelineTracks.audioRows(shown)
            val index = TimelineTracks.rowIndexAt(
                y = y - rulerHeightPx - laneSpacingPx,
                videoCount = videoRows.size,
                audioCount = audioRows.size,
                stridePx = laneStridePx,
                audioScrollPx = audioScroll.value.toFloat(),
                audioViewportPx = audioViewportPx.toFloat(),
            )
            return ((videoRows + audioRows).getOrNull(index) as? TimelineTracks.Row.Real)?.track
        }
        // WP 3.2: rows come from the COMMITTED project (the preview moves the clip itself).
        trackAtY = { y -> rowTrackAt(project, y) }
        fun hitTest(x: Float, y: Float): TimelineGestures.Target {
            if (y < rulerHeightPx) return TimelineGestures.Target(TimelineGestures.Hit.RULER)
            val shown = liveProject()
            val track = rowTrackAt(shown, y)
                ?: return TimelineGestures.Target(TimelineGestures.Hit.EMPTY)
            val clips = TimelineGeometry.trackClips(shown, track.id)
            val px = currentPxPerFrame()
            val cx = centerXNow()
            // WP 2.3: a video lane's transition chips (the selected one's handles first) win.
            if (track.kind == TrackKind.VIDEO) {
                TransitionUi.chipAt(
                    TransitionUi.chips(shown, track.id), selectedTransitionId, x, playheadFrame, cx, px,
                    trimZonePx, chipTouchPx,
                )?.let { h ->
                    val hit = when (h.handle) {
                        TransitionUi.Handle.START -> TimelineGestures.Hit.TRANSITION_START
                        TransitionUi.Handle.END -> TimelineGestures.Hit.TRANSITION_END
                        null -> TimelineGestures.Hit.TRANSITION
                    }
                    return TimelineGestures.Target(hit, transitionId = h.transitionId)
                }
            }
            val base = TimelineGestures.targetAt(
                clips = clips,
                selectedId = selectedClipId,
                x = x,
                playhead = playheadFrame,
                centerX = cx,
                pxPerFrame = px,
                zonePx = trimZonePx,
                minWidthPx = minTouchWidthPx,
            )
            if (track.kind != TrackKind.VIDEO) return base
            // WP 2.3: a bare cut (a selected clip's trim zone over it keeps the drag = trim).
            val cut = TransitionUi.cutAt(
                clips, x, playheadFrame, cx, px, cutZonePx, TransitionUi.occupiedCuts(shown, track.id),
            )
            if (cut != null) {
                val trim = base.hit == TimelineGestures.Hit.TRIM_START || base.hit == TimelineGestures.Hit.TRIM_END
                return if (trim) base.copy(cut = cut) else TimelineGestures.Target(TimelineGestures.Hit.CUT, cut = cut)
            }
            val clip = base.clipId?.let { shown.clip(it) } ?: return base
            return base.copy(edgeSlot = TransitionUi.openEdgeAt(clips, clip, x, playheadFrame, cx, px, trimZonePx))
        }

        // The pinch callbacks (see TimelineGestures: two fingers = pinch).
        fun pinchStart() {
            cancelMotion()
            motion.zoom?.cancel()
            motion.autoScroll?.cancel()
            // Two fingers are a zoom, not a drag: a running clip
            // move/trim is discarded, nothing committed.
            drag.token?.let { gestureCancel(it) }
            settleToWholeFrame()
            lastZoomLimit = TimelineZoom.Limit.NONE
        }
        fun pinchBy(factor: Float) {
            // Pinch from the zoom the user actually SEES (the saved value is
            // only range-limited, never re-fitted).
            val seenDp = TimelineZoom.effectiveDpPerFrame(dpPerFrame)
            val next = TimelineZoom.applyPinch(
                seenDp, factor, liveLength(), viewportWidthPx.toFloat(), density.density,
            )
            val limit = zoomTo(next)
            if (TimelineHaptics.shouldLimitTick(lastZoomLimit, limit)) tick()
            lastZoomLimit = limit
        }

        // WP 2.3: the transition chips' TalkBack actions; bound below with the transition edits.
        var runTransitionA11y: (String, TransitionA11yAction) -> Boolean = { _, _ -> false }
        var openCutSheet: (CutTarget) -> Unit = {}
        var openTransitionById: (String) -> Unit = {}
        val touchSlopPx = androidx.compose.ui.platform.LocalViewConfiguration.current.touchSlop
        // WP 7.2: the clip blocks' TalkBack actions; bound below, once the edit
        // functions (split, remove) exist. Read at event time, never stale.
        var runClipA11y: (String, ClipA11yAction) -> Boolean = { _, _ -> false }
        // WP 7.2: the settings sheet hands focus back to the toolbar's Settings tool.
        val settingsTrigger = com.ritim.ritimcraw.ui.components.rememberRitimSheetTrigger()

        // Everything the ONE gesture detector (TimelineSurface) calls, as a
        // single object behind a State: the surface keeps one stable State,
        // so a recomposition of this screen (every frame during playback —
        // the playhead is read above) never changes a surface parameter.
        val surfaceActions = rememberUpdatedState(
            SurfaceActions(
                hitTest = ::hitTest,
                isSelected = { id -> id != null && id == selectedClipId },
                onTouchDown = {
                    val running = motion.fling?.isActive == true || motion.seek?.isActive == true
                    cancelMotion()
                    if (running) settleToWholeFrame()
                    running
                },
                onTap = { action, target, x ->
                    when (action) {
                        TimelineGestures.Action.SelectTap ->
                            target.clipId?.let { id ->
                                selectedClipId = if (selectedClipId == id) null else id
                                selectedTransitionId = null
                            }
                        TimelineGestures.Action.Seek -> seekTo(x)
                        // WP 2.3: a cut opens its sheet; a chip selects (and opens) / deselects.
                        TimelineGestures.Action.CutTap -> target.cut?.let { openCutSheet(it) }
                        TimelineGestures.Action.TransitionTap -> target.transitionId?.let { id ->
                            if (selectedTransitionId == id) selectedTransitionId = null else openTransitionById(id)
                        }
                        // A tap on a selected clip's trim zone covering a cut.
                        TimelineGestures.Action.None -> target.cut?.let { openCutSheet(it) }
                        else -> Unit
                    }
                },
                onLongPress = { target, x ->
                    val id = target.clipId
                    if (id != null) {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        selectedClipId = id
                        selectedTransitionId = null
                        // WP 2.3: released in place on an open edge = the fade menu.
                        edgeArm.slot = target.edgeSlot
                        edgeArm.downX = x
                        moveStart(id, x)
                    }
                },
                onScrubStart = ::scrubStart,
                onScrub = ::scrubBy,
                onScrubEnd = ::scrubEnd,
                onMoveDrag = { id, x, y ->
                    if (edgeArm.slot != null && kotlin.math.abs(x - edgeArm.downX) > touchSlopPx) edgeArm.slot = null
                    moveDragTo(id, x, y)
                },
                onTrimStart = ::trimStart,
                onTrimDrag = ::trimDrag,
                onGestureEnd = { token ->
                    val slot = edgeArm.slot?.takeIf { token.startsWith("m:") }
                    edgeArm.slot = null
                    if (slot != null) {
                        // The long press never moved: no move, the fade menu instead.
                        gestureCancel(token)
                        edgeMenuSlot = slot
                    } else {
                        gestureEnd(token)
                    }
                },
                onGestureCancel = { token ->
                    edgeArm.slot = null
                    gestureCancel(token)
                },
                onTransitionResizeStart = ::transitionResizeStart,
                onTransitionResize = ::transitionResize,
                onEdgeLongPress = { slot ->
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    edgeMenuSlot = slot
                },
                onTransitionA11y = { id, action -> runTransitionA11y(id, action) },
                onPinchStart = ::pinchStart,
                onPinch = ::pinchBy,
                // F6: TalkBack scroll = move the playhead (the scroll position).
                onScrollBy = { dxPx ->
                    val target = TimelineViewport.scrollByPixels(
                        playheadFrame, dxPx, currentPxPerFrame(), liveLength(),
                    )
                    if (target == null) {
                        false
                    } else {
                        isPlaying = false
                        cancelMotion()
                        playheadFrame = target
                        true
                    }
                },
                // F6: the trim handles' "trim to playhead" accessibility action
                // (the toolbar's tool, same edit).
                onTrimToPlayhead = { clipId, edge -> trimToPlayhead(clipId, edge) },
                onClipAction = { clipId, action -> runClipA11y(clipId, action) },
            ),
        )
        val onViewportChanged = remember { { width: Int -> viewportWidthPx = width } }
        val playheadProvider: () -> Double = remember { { playheadState.value } }

        // The playhead can never rest past a (shorter) committed timeline —
        // an undo/remove that shrinks it pulls the playhead back to the end.
        val committedLength = remember(project) { TimelineOps.resolveLength(project) }
        LaunchedEffect(committedLength) {
            if (playheadState.value > committedLength) playheadState.value = committedLength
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
        // WP 4.5: the audio blocks' waveforms (closed with the screen).
        val waveforms = rememberTimelineWaveforms(sources)
        // (audit F1 + TL-M4a follow-up F2) The screen-level in-flight decode
        // lock: clips of the SAME source composing in the same frame share one
        // decode. A snapshot-state set: a waiting sibling observes its release
        // (ClipFilmstrip.decodeExclusive).
        val filmstripInFlight = remember { SnapshotKeySet() }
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
                // (WP 1.4, plan D2) A LAYERED project previews through its render plan (the export's own
                // layered recipe); every other project keeps the legacy plan, untouched.
                if (RenderPathSelector.select(project) == RenderPath.LAYERED) {
                    TimelinePreviewPlan.fromRenderPlan(
                        TimelineRenderPlan.build(
                            project,
                            TimelineSourceFacts(
                                sources.associateBy { it.id },
                                fpsMeasured = { id -> metadata.get(id)?.fpsMeasured?.value },
                                frameCount = { id -> metadata.get(id)?.frameCount?.value },
                            ),
                        ),
                    )
                } else {
                    TimelinePreviewPlan.build(
                        project = project,
                        sources = sources.associateBy { it.id },
                        fpsMeasured = { id -> metadata.get(id)?.fpsMeasured?.value },
                        frameCount = { id -> metadata.get(id)?.frameCount?.value },
                    )
                }
            }.getOrNull()
        }
        // (WP 1.4) Non-null only for a LAYERED project: the preview's LAYERED render target.
        val layeredPlan = plan?.renderPlan
        val pts = remember(plan) { plan?.ptsUs() }

        // (WP 5.3) The preview's COLOUR, per committed project (the plan's rule): each clip's render
        // parameters come from the export's own helper (TimelineColorParams — snapshot, LUT, chain wire,
        // exposure lane), the project stage from the export's own plan; the bypass switches (preview
        // only) are folded in here. A failure falls back to the neutral develop (clip colours off).
        // (WP 6.6) The film tables the preview (and the Film tab's cards) render with: the export's
        // FilmRunTables over the user's imported packs, rebuilt after an import (docs/FILM_PICKER.md).
        val filmShelf = com.ritim.ritimcraw.ui.editor.grade.rememberFilmPackShelf()
        val previewFilms = remember(filmShelf.revision) {
            runCatching { filmShelf.tables { note -> android.util.Log.i(PreviewColorLogTag, note) } }.getOrNull()
        }
        val previewColor = remember(plan, project, previewFilms) {
            plan?.let { pl ->
                runCatching {
                    val rp = pl.renderPlan
                    if (rp != null) TimelinePreviewColor.ofLayered(project, rp, gradeLibrary, lutPathFor, previewFilms)
                    else TimelinePreviewColor.of(project, pl.entries, gradeLibrary, lutPathFor, previewFilms)
                }
                    .onFailure { android.util.Log.w(PreviewColorLogTag, "preview colour unavailable", it) }
                    .getOrNull()
            } ?: TimelinePreviewColor.NEUTRAL
        }
        val currentColor by rememberUpdatedState(previewColor)
        // Per-source pts for clips whose exposure lane moves (the lane's time axis — the export's rule).
        val lanePts = remember { HashMap<String, LongArray>() }

        // What the playhead sits on RIGHT NOW (the plan's own answer —
        // the preview renders, never recomputes). clipAt == null means
        // the plan says BLACK here (a gap, a gated-out span, or no
        // plan): the preview region shows black, honestly.
        val frameAt = plan?.atPlayhead(playheadFrame)
        val clipAt = frameAt?.frame as? TimelinePreviewPlan.Frame.Clip

        // ---- (WP 3.2) STILL clips: a fixed texture, no video session ----
        // A still's frame is its source's decoded image (EXIF applied once in
        // the decode). It is decoded ONCE per source at the preview canvas
        // size (StillImageDecoder's LRU) and drawn by ProjectCanvasPreview
        // with the same TransformMath placement as the export; scrubbing or
        // playing across it never re-decodes, and no video decoder opens
        // (clipAt is null over a still, so the session effect closes/keeps none).
        // A still is silent: it has no audio half; audio-track clips under it
        // still sound through the WP 4.4 mix, exactly as in the export.
        val stillAt = frameAt?.frame as? TimelinePreviewPlan.Frame.Still
        val stillDecoder = remember { StillImageDecoder() }
        DisposableEffect(stillDecoder) { onDispose { stillDecoder.clear() } }
        var shownStill by remember { mutableStateOf<Pair<String, DecodedStill>?>(null) }
        val stillCanvas = CanvasSize.of(project.output) ?: FallbackCanvas
        LaunchedEffect(stillAt?.sourceId, stillCanvas) {
            val id = stillAt?.sourceId ?: return@LaunchedEffect
            if (shownStill?.first == id) return@LaunchedEffect
            val source = sources.firstOrNull { it.id == id } ?: return@LaunchedEffect
            val (tw, th) = StillDecode.previewTarget(stillCanvas.width, stillCanvas.height, PreviewTiers.PAUSED_MAX_DIM)
            val decoded = withContext(Dispatchers.IO) {
                stillDecoder.decodeCached(StillCacheKey(id, source.fingerprint, tw, th)) { sourceFdFor(id) }
            }
            if (decoded != null) shownStill = id to decoded
        }
        // (WP 5.3) A still takes the project stage (the export's rule: display-referred -> working ->
        // project nodes + the ONE output); a still carries no clip grade in the export either. Graded once
        // per (still, stage) off the main thread; until it lands the ungraded still shows.
        var gradedStill by remember { mutableStateOf<Triple<String, Int, android.graphics.Bitmap>?>(null) }
        LaunchedEffect(shownStill, previewColor.stillKey) {
            val (id, d) = shownStill ?: return@LaunchedEffect
            val wire = previewColor.stageWire
            val stillFilm = previewColor.projectFilm
            if (!previewColor.stillRunsPass) {
                gradedStill = null
                return@LaunchedEffect
            }
            val key = previewColor.stillKey
            val bmp = withContext(Dispatchers.Default) {
                runCatching {
                    val b = d.bitmap
                    val px = IntArray(b.width * b.height)
                    b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
                    TimelinePreviewColor.applyStage(px, b.width, b.height, wire, NativeProjectStage, projectFilm = stillFilm)?.let { out ->
                        android.graphics.Bitmap.createBitmap(out, b.width, b.height, android.graphics.Bitmap.Config.ARGB_8888)
                    }
                }.getOrNull()
            }
            gradedStill = bmp?.let { Triple(id, key, it) }
        }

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
        // (WP 6.6) The Film tab's card base: (frame + grade key, the clip render before stage / films).
        var filmCardBase by remember { mutableStateOf<Pair<String, PreviewFrame>?>(null) }

        // (WP 3.5) The render graph the preview walks — the SAME graph the
        // export walks (RenderGraph.IDENTITY in this WP: no stage runs, the
        // frames are unchanged). POST_CLIP runs on each freshly rendered
        // frame; the POST_COMPOSITE slot is the canvas draw's (see
        // ProjectCanvasPreview / docs/CLIP_TRANSFORM.md — a non-identity
        // composite stage needs the GL composite WP 5.2 brings).
        val renderGraph = PreviewRenderGraph
        val currentClipId by rememberUpdatedState(clipAt?.clipId)
        fun postClip(clipId: String?, pf: PreviewFrame): PreviewFrame {
            if (clipId != null && !renderGraph.isIdentityFor(clipId)) {
                renderGraph.runPostClip(clipId, StageFrame.Argb(pf.argb, pf.width, pf.height))
            }
            return pf
        }

        /**
         * (WP 5.3) One clip frame in the export's colour: the clip's render parameters (lane folded at
         * [frame]), POST_CLIP, then the project stage when it runs (docs/PREVIEW_COLOR.md).
         */
        suspend fun renderColored(
            s: EditorPreviewSession, clipId: String?, sourceId: String, frame: Int, maxDim: Int,
            renderClass: PreviewTiers.RenderClass?,
            /** (WP 6.6) The project output frame (the film grain's frame — the export's `done`). */
            outputFrame: Int,
        ): PreviewFrame? {
            val color = currentColor
            val cc = color.clip(clipId ?: return null, sourceId)
            val ptsArr = if (!cc.needsPts) null else lanePts[sourceId] ?: run {
                val arr = LongArray(s.frames) { s.framePtsUs(it) }
                if (arr.none { it < 0 }) lanePts[sourceId] = arr
                arr
            }
            val grade = cc.gradeAt(frame, ptsArr)
            val rendered = if (renderClass == null) {
                s.render(frame, grade, maxDim, lutPath = cc.lutPath, chainWire = cc.chainWire)
            } else {
                s.renderCached(frame, grade, maxDim, lutPath = cc.lutPath, renderClass = renderClass, chainWire = cc.chainWire)
            }
            val pf = rendered.getOrNull()?.let { postClip(clipId, it) } ?: return null
            // (WP 6.6) The Film tab's card frame: this clip render BEFORE the stage / films (paused renders
            // only — playback never re-keys the cards).
            if (renderClass != null) filmCardBase = "$sourceId:$frame:${cc.baseKey}" to pf
            val wire = color.stageWire
            if (!cc.runsPass(wire)) return pf
            val graded = withContext(Dispatchers.Default) {
                runCatching {
                    // (WP 6.6) The export's walk at preview size: clip film on the working frame, then the
                    // project nodes + project film (D5 already applied) + the ONE output.
                    TimelinePreviewColor.applyStage(
                        pf.argb, pf.width, pf.height, wire, NativeProjectStage,
                        clipFilm = cc.film, projectFilm = cc.projectFilm, frameIndex = outputFrame,
                    )
                }.getOrNull()
            }
            return if (graded != null) pf.copy(argb = graded) else pf
        }

        // ---- (WP 1.4) the LAYERED render target ----
        // A LAYERED project (RenderPathSelector, re-evaluated with every committed project) composes
        // each preview frame like the layered export: a session POOL (one session per source, LRU,
        // capacity from the device's decoder budget), the export's LayeredFrameExecutor on the
        // compositor's own thread, the project stage on the composite. The frame arrives placed:
        // the canvas preview draws it with the identity placement. LEGACY projects never build any
        // of this (every object below is null), so they preview exactly as before.
        val layeredContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
        val currentLayeredSources by rememberUpdatedState(sources)
        val isLayered = layeredPlan != null
        val layeredPool = remember(isLayered) {
            if (!isLayered) null else PreviewSessionPool(
                capacity = LayerBudget.previewSessions,
                opener = { id ->
                    val source = currentLayeredSources.firstOrNull { it.id == id }
                    if (source == null) null else PreviewSessions.open(
                        path = SourcePathDecision.decide(source.kind, sourceMimeFor(id)),
                        fdProvider = { sourceFdFor(id) },
                        engine = PreviewRenderer.previewEngine,
                    ).getOrNull()
                },
                // WP 0.3's decoder-concurrency probe, at the moment no layered decoder is open: one
                // encoded source the pool used (a no-op when that stream shape is already measured).
                onDrained = { ids ->
                    val encoded = ids.firstOrNull { id ->
                        val src = currentLayeredSources.firstOrNull { it.id == id }
                        src != null && SourcePathDecision.decide(src.kind, sourceMimeFor(id)) == SourcePath.ENCODED
                    }
                    if (encoded != null) {
                        DeviceCapabilityProfiles.requestDecoderProbe(layeredContext, openFd = {
                            sourceFdFor(encoded).takeIf { it >= 0 }?.let { android.os.ParcelFileDescriptor.adoptFd(it) }
                        })
                    }
                },
            )
        }
        DisposableEffect(layeredPool) { onDispose { layeredPool?.close() } }
        LaunchedEffect(layeredPool, sources) { layeredPool?.forgetFailures() }
        val layeredExec = remember(isLayered) {
            if (!isLayered) null else LayeredPreviewExecutor(
                stage = NativeProjectStage,
                log = { line -> android.util.Log.w(PreviewColorLogTag, line) },
            )
        }
        DisposableEffect(layeredExec) { onDispose { layeredExec?.close() } }
        val layeredScene = remember(layeredExec, layeredPool, layeredPlan, previewColor) {
            val ex = layeredExec
            val pool = layeredPool
            val rp = layeredPlan
            val scene = if (ex == null || pool == null || rp == null) null else LayeredPreviewExecutor.Scene(
                plan = rp,
                output = LayeredOutput(previewColor.stageWire, previewColor.projectFilm),
                sources = LayeredPreviewSources(
                    pool = pool,
                    color = previewColor,
                    stage = NativeProjectStage,
                    postClip = { id, pf -> postClip(id, pf) },
                    stillFor = { id ->
                        val source = currentLayeredSources.firstOrNull { it.id == id }
                        if (source == null) null else {
                            val (tw, th) = StillDecode.previewTarget(stillCanvas.width, stillCanvas.height, PreviewTiers.PAUSED_MAX_DIM)
                            stillDecoder.decodeCached(StillCacheKey(id, source.fingerprint, tw, th)) { sourceFdFor(id) }
                        }
                    },
                ),
                colorKey = layeredColorKey(rp, previewColor),
            )
            // Set at once (not in an effect): the pump's first render already sees this scene.
            ex?.setScene(scene)
            scene
        }
        // Per-source decode cost (LayeredTierPolicy) and pre-roll lead (PreviewPreRoll).
        fun layeredSourcePath(id: String): SourcePath? =
            currentLayeredSources.firstOrNull { it.id == id }?.let { SourcePathDecision.decideOrNull(it.kind, sourceMimeFor(id)) }
        val layeredCost: (String) -> LayeredTierPolicy.SourceCost = { id ->
            when (layeredSourcePath(id)) {
                SourcePath.MCRAW -> LayeredTierPolicy.SourceCost.MCRAW
                SourcePath.ENCODED -> LayeredTierPolicy.SourceCost.ENCODED
                null -> LayeredTierPolicy.SourceCost.STILL
            }
        }

        val currentOutputFrame by rememberUpdatedState(plan?.outputFrameOf(playheadFrame) ?: 0)

        /** Renders one plan position at [maxDim] (the loop's tick). */
        suspend fun renderPlanFrame(
            outputFrame: Int,
            maxDim: Int,
            layeredClass: PreviewTiers.RenderClass = PreviewTiers.RenderClass.PLAYBACK,
        ) {
            // (WP 1.4) LAYERED: the composed frame (a failed frame keeps the last one on screen).
            layeredExec?.let { ex ->
                ex.render(outputFrame, maxDim, layeredClass)?.let { previewFrame = it }
                return
            }
            val at = plan?.atOutputFrame(outputFrame) ?: return
            when (val f = at.frame) {
                is TimelinePreviewPlan.Frame.Black -> previewFrame = null
                // (WP 3.2) The still draws its cached bitmap; no render.
                is TimelinePreviewPlan.Frame.Still -> previewFrame = null
                is TimelinePreviewPlan.Frame.Clip -> {
                    val s = session
                    if (s == null || sessionSourceId != f.sourceId) {
                        // No session for THIS frame yet (still opening,
                        // or the plan moved to another clip): black —
                        // never a stale frame from the previous clip.
                        previewFrame = null
                    } else {
                        renderColored(s, f.clipId, f.sourceId, f.sourceFrame, maxDim, renderClass = null, outputFrame = outputFrame)
                            ?.let { previewFrame = it }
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
        // (WP 1.4) A LAYERED project opens its sessions through the layered pool instead: the
        // single legacy session stays closed there (no decoder spent twice on one source).
        val legacySourceId = if (layeredPlan == null) clipAt?.sourceId else null
        LaunchedEffect(legacySourceId) {
            val id = legacySourceId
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

        // Paused render (scrub + the frame after open + the settle) —
        // BUG-TL1: through ONE latest-wins pump per session, never one
        // render per playhead frame. renderCached is a non-cancellable
        // suspendCoroutine onto the single FIFO engine thread, so the old
        // per-frame effect queued a full-res render for EVERY scrubbed
        // frame and they all painted in order after the finger stopped
        // ("plays back late"). The pump keeps one render in flight, always
        // renders the NEWEST playhead frame (drag tier while moving, one
        // full-tier settle at rest) and never paints a cancelled/foreign
        // result — see PreviewRequestPolicy. Black answers black at once; a
        // frame whose session is not open yet waits (the pump is re-keyed
        // by the session, the request effect re-fires on the open).
        val previewPump = remember(session, layeredExec) {
            // (WP 1.4) The pump's render target: LAYERED (the composed output frame) or LEGACY (today's).
            if (layeredExec != null) TimelinePreviewPump(
                clockMs = { System.nanoTime() / 1_000_000L },
                render = { t, tier -> layeredExec.render(t.sourceFrame, tier.maxDim, tier.renderClass) },
                publish = { previewFrame = it },
            ) else session?.let { s ->
                TimelinePreviewPump(
                    clockMs = { System.nanoTime() / 1_000_000L },
                    render = { t, tier ->
                        renderColored(s, currentClipId, t.sourceId, t.sourceFrame, tier.maxDim, tier.renderClass, currentOutputFrame)
                    },
                    publish = { previewFrame = it },
                )
            }
        }
        LaunchedEffect(previewPump) { previewPump?.run() }
        // (WP 1.4) The LAYERED target: the output frame under the playhead, keyed by the scene's colour.
        val layeredTarget = layeredScene?.let {
            PreviewRequestPolicy.Target(TimelinePreviewPump.LAYERED_TARGET_ID, currentOutputFrame, it.colorKey)
        }
        LaunchedEffect(previewPump, sessionSourceId, clipAt, isPlaying, previewColor, layeredTarget) {
            val pump = previewPump
            when {
                // Playback owns the screen: drop the target and any in-flight scrub result.
                isPlaying -> pump?.hold()
                layeredTarget != null -> pump?.request(layeredTarget)
                clipAt == null -> {
                    if (pump != null) pump.request(null) else previewFrame = null
                }
                pump == null -> Unit
                sessionSourceId != clipAt.sourceId -> pump.hold()
                else -> pump.request(
                    PreviewRequestPolicy.Target(
                        clipAt.sourceId, clipAt.sourceFrame,
                        colorKey = previewColor.clip(clipAt.clipId, clipAt.sourceId).key,
                    ),
                )
            }
        }

        // ---- AUDIO TRANSPORT (WP 4.4; see KDoc, AUDIO) ----
        // ONE engine for the screen's life: the feeder thread, the decoder
        // pool (at most 3, the export's), ONE AudioTrack sink and the
        // transport clock the playback loop follows. The mix input is the
        // COMMITTED project + the persisted audio project (never a drag
        // preview); it is prepared ahead of the first play so source probing
        // happens off the main thread. Declared BEFORE the playback loop.
        val audioContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
        val currentSources by rememberUpdatedState(sources)
        val currentRetimeDir by rememberUpdatedState(retimeCacheDir)
        val audioEngine = remember {
            PreviewAudioEngine(
                sources = {
                    MediaCodecExportAudioSources(audioContext) { sid ->
                        currentSources.firstOrNull { it.id == sid }?.uri
                    }
                },
                newSink = { AudioTrackPreviewSink.open(TimelineAudioMix.MIX_RATE_HZ) },
                log = { line -> android.util.Log.w(PreviewAudioLogTag, line) },
                onFeederThread = {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
                },
                // WP 4.3: retimed clips play their rendered cache (projects/<pid>/cache/retime).
                retimeCache = {
                    currentRetimeDir?.let { com.ritim.ritimcraw.data.timeline.FileRetimeAudioCache.forDir(it) }
                },
            )
        }
        val audioPreparing by audioEngine.preparingAudio.collectAsState()
        val mixInput = remember(project, audioProject) { PreviewMixInput(project, audioProject) }
        val currentMixInput by rememberUpdatedState(mixInput)
        LaunchedEffect(mixInput) { audioEngine.prepare(mixInput) }
        // Audio focus / headphones / route: the event -> action table lives in
        // AudioFocusCoordinator; AndroidAudioSystem only translates callbacks
        // (delivered on the main thread).
        val playingNow by rememberUpdatedState(isPlaying)
        val focusHolder = remember { arrayOfNulls<AudioFocusCoordinator>(1) }
        val audioSystem = remember {
            AndroidAudioSystem(audioContext) { event ->
                val coordinator = focusHolder[0] ?: return@AndroidAudioSystem
                when (coordinator.onEvent(event, playingNow)) {
                    TransportAction.PAUSE, TransportAction.STOP -> isPlaying = false
                    TransportAction.RESUME -> isPlaying = true
                    TransportAction.REBUILD_SINK -> audioEngine.onRouteChanged()
                    TransportAction.NONE -> Unit
                }
            }
        }
        val focus = remember { AudioFocusCoordinator(audioSystem).also { focusHolder[0] = it } }
        DisposableEffect(Unit) {
            onDispose {
                focus.release()
                audioSystem.release()
                audioEngine.release()
            }
        }

        // PLAYBACK LOOP (WP 4.4): the plan's UNIFORM output grid (output
        // frame i at i * 1e6 / project fps — the exporter's pts rule), paced
        // by the AUDIO CLOCK: every tick picks the frame nearest the clock's
        // position (drop-late: never a backlog; the pump's latest-wins tiers
        // are unchanged), moves the playhead with it and renders at the
        // playback tier. The clock holds the start position until the primed
        // sink plays, so picture and sound start together; with no audio to
        // follow it is the wall clock. Gaps answer black through the plan; a
        // clip change swaps the session under the loop. At the last frame:
        // stop (the sink drops its tail), hold the playhead there and settle
        // the final frame at the paused tier (a fresh Play restarts from 0).
        // Leaving the loop any other way (pause, scrub, frame step, a plan
        // change, the screen going) pauses the audio; a plan change re-keys
        // the loop and its next start re-primes at the playhead with the new
        // mix (flush + limiter reset).
        LaunchedEffect(isPlaying, pts) {
            val p = pts ?: return@LaunchedEffect
            val pl = plan ?: return@LaunchedEffect
            if (!isPlaying || p.isEmpty()) return@LaunchedEffect
            val startFrame = pl.outputFrameOf(playheadFrame)
            val audible = focus.onPlayRequested()
            audioEngine.play(p[startFrame], currentMixInput, audible)
            val clock = audioEngine.clock
            var lastRendered = -1
            var ended = false
            // (WP 1.4) LAYERED only: the tier ladder + the next run's pre-roll (null for LEGACY).
            val rp = pl.renderPlan
            val pool = layeredPool
            val preRoll = if (rp == null || pool == null) null else PreviewPreRoll(
                plan = rp,
                leadMsFor = { id ->
                    PreviewPreRoll.preRollMs(
                        mcraw = layeredSourcePath(id) == SourcePath.MCRAW,
                        gopFrames = null, // not known before the open: one-second GOP assumed
                        fps = metadata.get(id)?.fpsMeasured?.value ?: rp.rate.value,
                    )
                },
                isOpen = pool::isOpen,
            )
            val decoderBudget = LayerBudget.previewConcurrentDecoders
            try {
                while (isPlaying) {
                    val positionUs = clock.positionUs()
                    val idx = TimelinePlayback.frameAt(p, positionUs)
                    val lt = rp?.let {
                        LayeredTierPolicy.tier(
                            playing = true,
                            cost = LayeredTierPolicy.cost(it.runAt(idx), layeredCost),
                            budget = decoderBudget,
                            pausedMaxDim = PreviewTiers.PAUSED_MAX_DIM,
                        )
                    }
                    val stride = lt?.frameStride ?: 1
                    if (idx >= 0 && idx != lastRendered &&
                        (stride <= 1 || lastRendered < 0 || kotlin.math.abs(idx - lastRendered) >= stride)
                    ) {
                        playheadFrame = pl.playheadOf(idx)
                        renderPlanFrame(idx, lt?.maxDim ?: PreviewTiers.PLAYBACK_MAX_DIM)
                        lastRendered = idx
                    }
                    if (preRoll != null && pool != null) {
                        for (w in preRoll.poll(clock.positionUs())) {
                            // Open + one discarded render: the decoder is warm at the boundary.
                            launch {
                                val s = pool.acquire(w.sourceId) ?: return@launch
                                val cc = currentColor.clip(w.clipId, w.sourceId)
                                s.renderCached(
                                    w.sourceFrame, cc.grade, lt?.maxDim ?: LayeredTierPolicy.PLAYBACK_MAX_DIM,
                                    lutPath = cc.lutPath, renderClass = PreviewTiers.RenderClass.PLAYBACK,
                                    chainWire = cc.chainWire,
                                )
                            }
                        }
                    }
                    if (TimelinePlayback.reachedEnd(p, idx)) {
                        ended = true
                        audioEngine.stop()
                        isPlaying = false
                        playheadFrame = pl.playheadOf(p.size - 1)
                        renderPlanFrame(p.size - 1, PreviewTiers.PAUSED_MAX_DIM, PreviewTiers.RenderClass.SETTLE)
                        break
                    }
                    delay(TimelinePlayback.delayMs(p, idx, positionUs))
                }
            } finally {
                if (!ended) audioEngine.pause()
                // A plan re-key while still playing keeps the focus (the next launch plays on).
                if (!isPlaying) focus.onPlaybackStopped()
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

        // ---- TL-M4b: the chrome's actions (play, split, toolbar, the chrome bundle) ----
        // The transport (see KDoc, PREVIEW): pause when playing (pause keeps
        // the position); a fresh play at the very end restarts from frame 0
        // (the editor's rule). The paused-tier settle lands in the paused
        // render effect (session/frame keys).
        fun togglePlay() {
            if (isPlaying) {
                isPlaying = false
            } else {
                val p = plan
                if (p != null && p.outputFrameOf(playheadFrame) >= p.totalFrames - 1) {
                    playheadFrame = 0.0
                }
                cancelMotion()
                isPlaying = true
            }
        }

        // Split at the playhead (TL-05) — the toolbar's Split tool. The body is
        // the pre-M4b operation row's, verbatim, moved into a function.
        fun splitClip(picked: TimelineClip?) {
            if (picked == null) return
            if (!TimelineGeometry.canSplit(picked, playheadFrame)) return
            // (WP 4.3) The AUDIO half of a pair splits the PAIR: the video drives, at
            // the mapped frame (same offset inside each half).
            val bound = TimelineOps.boundVideo(project, picked.id)
            val sel = bound ?: picked
            val splitFrame = if (bound != null) {
                playheadFrame - picked.timelineRange.start + bound.timelineRange.start
            } else {
                playheadFrame
            }
            if (!TimelineGeometry.canSplit(sel, splitFrame)) return
            // Mint BOTH ids up front (the mission
            // rule: the transaction layer needs them
            // before apply; the linked audio's right
            // piece is addressed by id in the undo).
            val rightId = TimelineIds.newId()
            val audioRightId =
                sel.linkedAudioId?.let { TimelineIds.newId() }
            val beforeSplit = project
            applyEdit(
                TimelineEdit.SplitClip(
                    clipId = sel.id,
                    frame = splitFrame,
                    rightId = rightId,
                    audioRightId = audioRightId,
                ),
            )
            // (WP 5.7) a refused split (locked track) writes no row: the row write below
            // folds into the split's undo step, never into an older one.
            if (project === beforeSplit) return
            // SPLIT SETTINGS INHERITANCE (AUD-03):
            // the audio right piece inherits the
            // left piece's settings row — the same
            // "mevcut ayarlar korunur" rule at split
            // time. A missing left row means unity
            // — afterSplit is a no-op, honestly.
            // (WP 5.7) Folded into the split's undo
            // step: undo removes the right piece AND
            // its row, redo puts both back.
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
            val splitAudioLeft = sel.linkedAudioId
            if (splitAudioLeft != null && audioRightId != null) {
                // The linked pair split: only if the
                // audio right piece REALLY exists.
                if (project.clip(audioRightId) != null) {
                    applyAudio(attach = true) { current ->
                        AudioTrackOps.afterSplit(current, splitAudioLeft, audioRightId)
                    }
                }
            } else if (splitAudioLeft == null && audioRightId == null &&
                project.track(sel.trackId)?.kind == TrackKind.AUDIO
            ) {
                // A directly-split AUDIO clip (a
                // video-only clip split mints no
                // row — its id is not an audio
                // clip's): the selected clip IS
                // the audio, its left piece keeps
                // the id.
                applyAudio(attach = true) { current ->
                    AudioTrackOps.afterSplit(current, sel.id, rightId)
                }
            }
        }

        fun splitSelected() = splitClip(selected)

        // (WP 4.3) a linked half deletes the pair; "Ayır" first to keep one.
        fun removeClip(clipId: String) {
            val before = project
            applyEdit(TimelineEdit.removeLinked(project, clipId))
            if (project !== before && selectedClipId == clipId) selectedClipId = null
        }

        // ---- WP 2.3: transitions (D7) ----

        /** Opens the sheet for [slot]; its transition (if any) becomes the selection. */
        fun openTransitionSheet(slot: TransitionSlot) {
            isPlaying = false
            selectedClipId = null
            selectedTransitionId = slot.find(project)?.id
            transitionSheetSlot = slot
        }
        openCutSheet = { cut ->
            project.clip(cut.leftId)?.let { openTransitionSheet(TransitionSlot(it.trackId, cut.leftId, cut.rightId)) }
        }
        openTransitionById = { id -> project.transition(id)?.let { openTransitionSheet(TransitionSlot.of(it)) } }

        /** Commits [t] (add or update), its duration clamped to the handles; no room = no-op. */
        fun commitTransition(t: TimelineTransition) {
            val clamped = TransitionUi.withDuration(project, sourceFacts(), t, t.durationFrames) ?: return
            applyEdit(
                if (project.transition(t.id) == null) TimelineEdit.AddTransition(clamped)
                else TimelineEdit.UpdateTransition(clamped),
            )
        }

        /** The slot's transition takes [type]; a bare slot gets a new one (§10 Q1 defaults). */
        fun pickTransitionType(slot: TransitionSlot, type: TransitionType) {
            val existing = slot.find(project)
            if (existing != null) {
                commitTransition(existing.copy(type = type))
            } else {
                val t = TransitionUi.create(project, sourceFacts(), slot, type, TimelineIds.newId("tr"))
                applyEdit(TimelineEdit.AddTransition(t))
            }
            selectedTransitionId = slot.find(project)?.id
        }

        fun removeTransition(id: String) {
            applyEdit(TimelineEdit.RemoveTransition(id))
            if (project.transition(id) == null && selectedTransitionId == id) selectedTransitionId = null
        }

        /** An open edge's fade (CROSSFADE against black), selected once added. */
        fun addFade(slot: TransitionSlot) {
            if (slot.find(project) == null) {
                applyEdit(TimelineEdit.AddTransition(TransitionUi.create(project, sourceFacts(), slot, TransitionType.CROSSFADE, TimelineIds.newId("tr"))))
            }
            selectedClipId = null
            selectedTransitionId = slot.find(project)?.id
        }

        runTransitionA11y = { id, action ->
            val t = project.transition(id)
            if (t == null) {
                false
            } else {
                val before = project
                when (action) {
                    TransitionA11yAction.OPEN -> openTransitionSheet(TransitionSlot.of(t))
                    TransitionA11yAction.LONGER -> commitTransition(t.copy(durationFrames = t.durationFrames + 1))
                    TransitionA11yAction.SHORTER -> if (t.durationFrames > 1) {
                        commitTransition(t.copy(durationFrames = t.durationFrames - 1))
                    }
                    TransitionA11yAction.REMOVE -> removeTransition(id)
                }
                action == TransitionA11yAction.OPEN || project !== before
            }
        }

        /** A video clip's TalkBack transition actions: the cut after it, or its open-edge fades. */
        fun clipTransitionA11y(clip: TimelineClip, action: ClipA11yAction): Boolean {
            if (project.track(clip.trackId)?.kind != TrackKind.VIDEO) return false
            val others = project.clips.filter { it.trackId == clip.trackId && it.id != clip.id }
            return when (action) {
                ClipA11yAction.TRANSITION_AFTER -> {
                    val next = others.firstOrNull { TransitionGeometry.adjacent(clip, it) } ?: return false
                    openTransitionSheet(TransitionSlot(clip.trackId, clip.id, next.id))
                    true
                }
                ClipA11yAction.FADE_IN -> {
                    if (others.any { TransitionGeometry.adjacent(it, clip) }) return false
                    addFade(TransitionSlot(clip.trackId, null, clip.id))
                    true
                }
                ClipA11yAction.FADE_OUT -> {
                    if (others.any { TransitionGeometry.adjacent(clip, it) }) return false
                    addFade(TransitionSlot(clip.trackId, clip.id, null))
                    true
                }
                else -> false
            }
        }

        // WP 7.2: the clip block's TalkBack actions — the toolbar's edits on THAT
        // clip (it becomes the selection), trim/move by exactly one frame.
        runClipA11y = { clipId, action ->
            val clip = project.clip(clipId)
            if (clip == null) {
                false
            } else {
                val before = project
                fun trimBy(edge: TrimEdge, frames: Double) {
                    TimelineGeometry.trimEdit(clip, edge, TimelineGeometry.trimDragPosition(clip, edge, frames))
                        ?.let(::applyEdit)
                }
                fun moveBy(frames: Double) {
                    val to = (clip.timelineRange.start + frames).coerceAtLeast(0.0)
                    TimelineGeometry.moveEdit(clip, to)?.let(::applyEdit)
                }
                // SELECT toggles like a tap; an edit makes the clip the selection.
                selectedClipId = when (action) {
                    ClipA11yAction.SELECT -> if (selectedClipId == clipId) null else clipId
                    ClipA11yAction.DELETE -> selectedClipId
                    else -> clipId
                }
                when (action) {
                    ClipA11yAction.SELECT -> Unit
                    ClipA11yAction.SPLIT -> splitClip(clip)
                    ClipA11yAction.DELETE -> removeClip(clipId)
                    ClipA11yAction.TRIM_START_BACK -> trimBy(TrimEdge.START, -1.0)
                    ClipA11yAction.TRIM_START_FORWARD -> trimBy(TrimEdge.START, 1.0)
                    ClipA11yAction.TRIM_END_BACK -> trimBy(TrimEdge.END, -1.0)
                    ClipA11yAction.TRIM_END_FORWARD -> trimBy(TrimEdge.END, 1.0)
                    ClipA11yAction.MOVE_BACK -> moveBy(-1.0)
                    ClipA11yAction.MOVE_FORWARD -> moveBy(1.0)
                    ClipA11yAction.TRANSITION_AFTER, ClipA11yAction.FADE_IN, ClipA11yAction.FADE_OUT -> Unit
                }
                when (action) {
                    ClipA11yAction.TRANSITION_AFTER, ClipA11yAction.FADE_IN, ClipA11yAction.FADE_OUT ->
                        clipTransitionA11y(clip, action)
                    else -> action == ClipA11yAction.SELECT || project !== before
                }
            }
        }

        // The toolbar's tools, each the pre-M4b action it replaces (or the new
        // trim-to-playhead). The enabled state is the model's; this just runs.
        // ---- (WP 3.1) track header actions (docs/TRACKS.md) ----
        fun rowKey(row: TimelineTracks.Row): String = when (row) {
            is TimelineTracks.Row.Real -> row.track.id
            is TimelineTracks.Row.Virtual -> "virtual:${row.ordinal}"
        }

        /**
         * Applies [build] to [row]'s track as ONE history step. A virtual audio row is
         * made real first (its AddTrack edits ride in the same Batch — undo removes both).
         */
        fun onRow(row: TimelineTracks.Row, build: (trackId: String) -> TimelineEdit) {
            when (row) {
                is TimelineTracks.Row.Real -> applyEdit(build(row.track.id))
                is TimelineTracks.Row.Virtual -> {
                    val (adds, id) = TimelineTracks.materialize(project, row.ordinal) { TimelineIds.newId("a") }
                    if (id == null) return
                    applyEdit(TimelineEdit.Batch(adds + build(id)))
                    if (trackMenuKey == rowKey(row)) trackMenuKey = id
                }
            }
        }

        /** The header's eye (video: hidden) / speaker (audio: muted) toggle. */
        fun toggleTrack(row: TimelineTracks.Row) {
            val t = (row as? TimelineTracks.Row.Real)?.track
            if (row.kind != TrackKind.AUDIO) { // video and title rows: the eye
                onRow(row) { id -> TimelineEdit.SetTrackFlags(id, hidden = !(t?.hidden ?: false)) }
            } else {
                onRow(row) { id -> TimelineEdit.SetTrackFlags(id, muted = !(t?.muted ?: false)) }
            }
        }

        /** "+ audio track": the next row (virtual or new) becomes real; the section scrolls to it. */
        fun addAudioTrack() {
            if (!TimelineTracks.canAdd(project, TrackKind.AUDIO)) return
            applyEdit(TimelineEdit.AddTrack(TimelineTracks.newTrack(project, TrackKind.AUDIO, TimelineIds.newId("a"))))
            motionScope.launch {
                androidx.compose.runtime.withFrameNanos { }
                audioScroll.animateScrollTo(audioScroll.maxValue)
            }
        }

        /** WP 3.2: "+ video track": a new empty video track stacked above every other one. */
        fun addVideoTrack() {
            if (!TimelineTracks.canAdd(project, TrackKind.VIDEO)) return
            applyEdit(TimelineEdit.AddTrack(TimelineTracks.newTrack(project, TrackKind.VIDEO, TimelineIds.newId("v"))))
        }

        // ---- (WP 3.4) Frame mode: pan / pinch / rotate the selected picture clip ----
        // FrameModeMath holds the rules, FrameModeOverlay.kt the gesture layer,
        // overlay, toolbar and values sheet. A drag shows a LIVE transform
        // (frameLive) and commits ONE SetClipTransform on release (one undo
        // step); each toolbar command is one edit. Frame mode follows the
        // selection: deselecting / selecting a non-picture clip leaves it.
        var frameMode by rememberSaveable { mutableStateOf(false) }
        var showFrameValues by rememberSaveable { mutableStateOf(false) }
        var frameLive by remember { mutableStateOf<ClipTransform?>(null) }
        var frameGuides by remember { mutableStateOf(emptySet<FrameModeMath.Guide>()) }
        val frameRaw = remember { arrayOfNulls<ClipTransform>(1) }
        val frameClip = selected?.takeIf { frameMode && FrameModeMath.canFrame(it) }
        LaunchedEffect(frameMode, frameClip == null) {
            if (frameMode && frameClip == null) {
                frameMode = false
                frameLive = null
            }
        }
        BackHandler(enabled = frameMode) { frameMode = false }
        // The clip the preview shows must BE the framed clip (else the gestures are off).
        val shownClipId = clipAt?.clipId ?: stillAt?.clipId
        val framedSource: com.ritim.ritimcraw.data.timeline.SourceFrame? = when {
            frameClip == null || shownClipId != frameClip.id -> null
            stillAt != null -> shownStill?.takeIf { it.first == stillAt.sourceId }?.second?.let {
                StillClips.sourceFrame(it.bitmap.width, it.bitmap.height, it.exifOrientation)
            }
            else -> previewFrame?.takeIf { it.width > 0 && it.height > 0 }?.let {
                val o = com.ritim.ritimcraw.data.timeline.SourceOrientation.fromDegrees(session?.orientationDeg ?: 0)
                com.ritim.ritimcraw.data.timeline.SourceFrame(it.width, it.height, applied = o, metadata = o)
            }
        }
        val frameCanvas = CanvasSize.of(project.output) ?: FallbackCanvas
        fun committedTransform(id: String): ClipTransform = plan?.transformOf(id) ?: ClipTransform.DEFAULT
        fun commitFrame(t: ClipTransform) {
            val clip = frameClip ?: return
            val current = project.clip(clip.id) ?: return
            applyEdit(
                TimelineEdit.SetClipTransform(
                    clip.id,
                    com.ritim.ritimcraw.data.timeline.ClipTransformWire.encode(t, current.transform),
                ),
            )
        }
        fun runFrameTool(tool: FrameTool) {
            val clip = frameClip ?: return
            val t = committedTransform(clip.id)
            when (tool) {
                FrameTool.DONE -> frameMode = false
                FrameTool.FIT -> commitFrame(FrameModeMath.fit(t))
                FrameTool.FILL -> commitFrame(FrameModeMath.fill(t))
                FrameTool.PIP_TOP_LEFT -> commitFrame(FrameModeMath.pip(t, FrameModeMath.PipCorner.TOP_LEFT))
                FrameTool.PIP_TOP_RIGHT -> commitFrame(FrameModeMath.pip(t, FrameModeMath.PipCorner.TOP_RIGHT))
                FrameTool.PIP_BOTTOM_LEFT -> commitFrame(FrameModeMath.pip(t, FrameModeMath.PipCorner.BOTTOM_LEFT))
                FrameTool.PIP_BOTTOM_RIGHT -> commitFrame(FrameModeMath.pip(t, FrameModeMath.PipCorner.BOTTOM_RIGHT))
                FrameTool.FULL_SCREEN -> commitFrame(FrameModeMath.fullScreen(t))
                FrameTool.ROTATE_90 -> commitFrame(FrameModeMath.rotate90(t))
                FrameTool.FLIP_H -> commitFrame(FrameModeMath.flipHorizontal(t))
                FrameTool.FLIP_V -> commitFrame(FrameModeMath.flipVertical(t))
                FrameTool.RESET -> commitFrame(FrameModeMath.resetFraming(t))
                FrameTool.ORIGINAL -> commitFrame(FrameModeMath.original())
                FrameTool.VALUES -> if (framedSource != null) showFrameValues = true
            }
        }

        // ---- (WP 5.6) colour copy / paste (docs/COLOR_COPY_PASTE.md) ----
        // The slot is GradeClipboard (app-wide: a Library copy pastes here and back).
        // Every paste is ONE journal step: a Batch on the history, plus the sound rows
        // folded into it when the Sound scope is on.
        var showColorSheet by remember { mutableStateOf(false) }
        // (WP 3.2) The "Opacity and blend" sheet's clip (null = closed).
        var compositeClipId by remember { mutableStateOf<String?>(null) }
        // (WP 4.6) The Speed sheet's clip (the pair's VIDEO half); null = closed.
        var speedClipId by remember { mutableStateOf<String?>(null) }
        // (WP 5.4) The Title sheet's clip (null = closed) and a running preview drag / pinch.
        var titleClipId by remember { mutableStateOf<String?>(null) }
        var titleLive by remember { mutableStateOf<TitleLive?>(null) }
        val titleRaw = remember { arrayOfNulls<com.ritim.ritimcraw.data.timeline.TitleStyle>(1) }
        val defaultTitleText = stringResource(R.string.title_default_text)
        /** The preview must show the title (live preview): park the playhead inside it. */
        fun showTitle(clip: com.ritim.ritimcraw.data.timeline.TimelineClip) {
            isPlaying = false
            if (playheadFrame < clip.timelineRange.start || playheadFrame >= clip.timelineRange.end) {
                playheadFrame = clip.timelineRange.start
            }
        }
        /** (WP 5.4) Add > Title: a 3 s title at the playhead on the TEXT track, then its sheet. */
        fun addTitle() {
            val id = TimelineIds.newId()
            val edit = TitleSheetModel.addTitleEdit(
                project, playheadFrame, defaultTitleText, id, TimelineIds.newId("t"),
            ) ?: return
            applyEdit(edit)
            val clip = project.clip(id) ?: return
            selectedClipId = id
            showTitle(clip)
            titleClipId = id
        }
        var pasteScopes by remember { mutableStateOf(com.ritim.ritimcraw.data.timeline.GradePasteScope.DEFAULT) }
        var clipboardRevision by remember { mutableStateOf(0) }
        val copiedMessage = stringResource(R.string.color_copied)
        fun copyColor(clipId: String) {
            val c = com.ritim.ritimcraw.data.timeline.ClipGradePaste.copyOf(history.project, clipId, gradeLibrary, audio.load())
                ?: return
            com.ritim.ritimcraw.ui.editor.GradeClipboard.copy(c)
            clipboardRevision++
            android.widget.Toast.makeText(lockToastContext, copiedMessage, android.widget.Toast.LENGTH_SHORT).show()
        }
        fun pasteColor(targets: List<String>, nodes: List<Int>? = null) {
            val copy = com.ritim.ritimcraw.ui.editor.GradeClipboard.content() ?: return
            history.closeMerge()
            val before = history.project
            val edit = com.ritim.ritimcraw.data.timeline.ClipGradePaste.edit(
                project = before,
                targets = targets,
                copy = copy,
                scopes = pasteScopes,
                library = gradeLibrary,
                nowMs = System.currentTimeMillis(),
                nodes = nodes,
                locked = { c -> before.track(c.trackId)?.locked == true },
            )
            if (edit != null) {
                project = history.apply(edit)
                if (project !== before) {
                    journal.recordTimeline()
                    journalSeenSteps[0] = history.recordedSteps
                }
            }
            if (nodes == null && com.ritim.ritimcraw.data.timeline.GradePasteScope.AUDIO in pasteScopes) {
                val current = audio.load()
                val next = com.ritim.ritimcraw.data.timeline.ClipGradePaste.pasteAudio(
                    before, current, targets, copy, ::knownRateOf,
                ) { c -> before.track(c.trackId)?.locked == true }
                if (next !== current) {
                    audio.save(next)
                    audioProject = next
                    if (project !== before) journal.amendLastWithAudio(current, next) else journal.recordAudio(current, next)
                }
            }
            canUndo = journal.canUndo
            canRedo = journal.canRedo
        }

        fun runTool(action: TimelineToolbarModel.Action) {
            val sel = project.clip(selectedClipId ?: "")
            when (action) {
                TimelineToolbarModel.Action.ADD -> mediaStage = MediaPanelStage.PICKER
                TimelineToolbarModel.Action.FIT -> toggleFit()
                TimelineToolbarModel.Action.SPLIT -> splitSelected()
                TimelineToolbarModel.Action.TRIM_START ->
                    sel?.let { trimToPlayhead(it.id, TrimEdge.START) }
                TimelineToolbarModel.Action.TRIM_END ->
                    sel?.let { trimToPlayhead(it.id, TrimEdge.END) }
                TimelineToolbarModel.Action.DUPLICATE ->
                    sel?.let {
                        // (WP 4.3) a linked half duplicates the pair (new pair link).
                        val partnerNew = TimelineOps.linkedPartner(project, it.id)?.let { TimelineIds.newId() }
                        applyEdit(TimelineEdit.DuplicateClip(it.id, TimelineIds.newId(), partnerNew))
                    }
                TimelineToolbarModel.Action.REMOVE -> sel?.let { removeClip(it.id) }
                // (WP 4.6) a video's "Audio" selects its sound half: the audio clip bar.
                TimelineToolbarModel.Action.AUDIO -> selectedAudioClipId?.let { selectedClipId = it }
                TimelineToolbarModel.Action.LEVEL -> audioParam = AudioClipOptions.Param.LEVEL
                TimelineToolbarModel.Action.PAN -> audioParam = AudioClipOptions.Param.PAN
                TimelineToolbarModel.Action.FADE_IN -> audioParam = AudioClipOptions.Param.FADE_IN
                TimelineToolbarModel.Action.FADE_OUT -> audioParam = AudioClipOptions.Param.FADE_OUT
                TimelineToolbarModel.Action.DETACH -> sel?.let { applyEdit(TimelineEdit.DetachAudio(it.id)) }
                TimelineToolbarModel.Action.REPLACE_SOURCE -> sel?.let {
                    mediaTarget = "replace:${it.id}"
                    mediaStage = MediaPanelStage.panel(MediaPanelType.AUDIO)
                }
                TimelineToolbarModel.Action.MOVE_TRACK -> showMoveTrack = true
                TimelineToolbarModel.Action.COLOR -> showColorSheet = true
                TimelineToolbarModel.Action.COMPOSITE -> sel?.let {
                    // The preview must show the clip (live preview): park the playhead inside it.
                    isPlaying = false
                    if (playheadFrame < it.timelineRange.start || playheadFrame >= it.timelineRange.end) {
                        playheadFrame = it.timelineRange.start
                    }
                    compositeClipId = it.id
                }
                TimelineToolbarModel.Action.SPEED -> sel?.let {
                    isPlaying = false
                    speedClipId = (TimelineOps.boundVideo(project, it.id) ?: it).id
                }
                // (WP 4.6) Freeze frame at the playhead: 2 s (plan Q4), one undo step.
                TimelineToolbarModel.Action.FREEZE -> sel?.let {
                    val clip = TimelineOps.boundVideo(project, it.id) ?: it
                    isPlaying = false
                    val local = playheadFrame - clip.timelineRange.start
                    if (local >= 0.0 && local < clip.timelineRange.duration) {
                        applyEdit(TimelineEdit.FreezeFrameAt.withDefaultHold(project, clip.id, local))
                    }
                }
                TimelineToolbarModel.Action.CAPTIONS -> showCaptionSheet = true
                TimelineToolbarModel.Action.TITLE -> sel?.let {
                    showTitle(it)
                    titleClipId = it.id
                }
                TimelineToolbarModel.Action.SETTINGS -> showSettingsSheet = true
                TimelineToolbarModel.Action.FRAME -> sel?.let {
                    // The preview must show the clip: park the playhead inside it.
                    isPlaying = false
                    if (playheadFrame < it.timelineRange.start || playheadFrame >= it.timelineRange.end) {
                        playheadFrame = it.timelineRange.start
                    }
                    frameMode = true
                }
            }
        }

        // ---- (WP 5.5) Edit | Light modes (docs/LIGHT_MODE.md) ----
        // Light = the library clip editor's grade panels (WP 5.4 components, as they
        // are) under / beside the preview. Clip scope edits the selected clip's
        // snapshot (TimelineClipGradeEditorState), project scope the project grade
        // (ProjectGradeEditorState); both on THIS history (one undo stack). The mode,
        // scope, tab and node selections are saveable; Edit keeps selection/playback.
        var timelineModeName by rememberSaveable { mutableStateOf(TimelineMode.EDIT.name) }
        val isLight = timelineModeName == TimelineMode.LIGHT.name
        var lightScopeName by rememberSaveable { mutableStateOf(LightModeModel.Scope.CLIP.name) }
        var lightTab by rememberSaveable { mutableStateOf(com.ritim.ritimcraw.ui.editor.EditorCategories.LIGHT) }
        var lightColorSubTab by rememberSaveable { mutableStateOf(com.ritim.ritimcraw.ui.editor.EditorCategories.COLOR_BALANCE) }
        var lightClipNode by rememberSaveable { mutableStateOf(0) }
        var lightProjectNode by rememberSaveable { mutableStateOf(-1) }
        val lightDragging = remember { BooleanArray(1) }
        val lightClip = project.clip(selectedClipId ?: "")
            ?.takeIf { com.ritim.ritimcraw.data.timeline.ClipGradeSnapshots.wantsSnapshot(project, it) }
        val lightScope = LightModeModel.effectiveScope(LightModeModel.Scope.valueOf(lightScopeName), lightClip != null)
        fun onHistoryProject(p: TimelineProject) {
            project = p
            // A Light edit recorded a NEW history step (not a merge into the open one):
            // put it on the screen's journal so undo/redo interleave with audio writes.
            if (history.recordedSteps != journalSeenSteps[0]) {
                journalSeenSteps[0] = history.recordedSteps
                journal.recordTimeline()
            }
            canUndo = journal.canUndo
            canRedo = journal.canRedo
        }
        // ---- WP 1.6 in-screen autosave (docs/OFFLINE_MEDIA.md) ----
        // Every committed step (edit, undo/redo, paste, frame commit, a Light step once the
        // finger is up) is handed to the store: the session coalesces 500 ms, latest wins.
        // Drag frames never reach `project` (dragPreview), a Light drag waits for the lift.
        // Audio rows already save on every write (AudioStore -> the same session).
        val autosave = remember(store) { TimelineAutosave(history.project) { store.save(it) } }
        LaunchedEffect(project) { autosave.commit(project, dragging = lightDragging[0]) }
        val lightSourcePath = remember(lightClip?.sourceId, isLight) {
            if (!isLight) return@remember com.ritim.ritimcraw.engine.SourcePath.ENCODED
            lightClip?.sourceId?.let { id -> sources.firstOrNull { it.id == id } }
                ?.let { SourcePathDecision.decideOrNull(it.kind, sourceMimeFor(it.id)) }
                ?: com.ritim.ritimcraw.engine.SourcePath.ENCODED
        }
        val projectGradeState = remember(project) {
            com.ritim.ritimcraw.ui.editor.grade.ProjectGradeEditorState(
                projectId = TimelineProjectScopeId,
                history = history,
                onProject = ::onHistoryProject,
                inheritedOutput = { p ->
                    com.ritim.ritimcraw.data.timeline.ProjectGrades.inheritedOutput(
                        p.clips.filter { com.ritim.ritimcraw.data.timeline.ClipGradeSnapshots.wantsSnapshot(p, it) }
                            .sortedBy { it.timelineRange.start }
                            .map {
                                com.ritim.ritimcraw.data.timeline.ClipGradeSnapshots.renderGrade(it, gradeLibrary).grade.output to
                                    (it.timelineRange.end - it.timelineRange.start).toInt()
                            },
                    ).first
                },
            )
        }
        // ONE instance per (project, scope, clip, node): unchanged instances let the panels
        // skip a playback-frame recomposition (strong skipping).
        val lightState: com.ritim.ritimcraw.ui.editor.grade.GradeEditorState =
            remember(project, lightScope, lightClip?.id, lightSourcePath, lightClipNode, lightProjectNode) {
                val base: com.ritim.ritimcraw.ui.editor.grade.GradeEditorState =
                    if (lightScope == LightModeModel.Scope.CLIP && lightClip != null) {
                        com.ritim.ritimcraw.ui.editor.grade.TimelineClipGradeEditorState(
                            projectId = TimelineProjectScopeId,
                            clipId = lightClip.id,
                            history = history,
                            library = gradeLibrary,
                            capabilities = com.ritim.ritimcraw.ui.editor.grade.GradeEditorCapabilities.forClip(lightSourcePath),
                            selectedNode = lightClipNode,
                            onSelectNode = { lightClipNode = it },
                            onProject = ::onHistoryProject,
                        )
                    } else {
                        projectGradeState
                    }
                object : com.ritim.ritimcraw.ui.editor.grade.GradeEditorState by base {
                    override val selectedNode: Int
                        get() = if (base === projectGradeState) lightProjectNode else base.selectedNode
                    override fun selectNode(index: Int) {
                        if (base === projectGradeState) lightProjectNode = index else base.selectNode(index)
                    }
                    override fun setDragActive(active: Boolean) {
                        lightDragging[0] = active
                        base.setDragActive(active)
                        // WP 1.6: the finger lifted — the drag's last state is the committed one.
                        if (!active) autosave.commit(history.project)
                    }
                }
            }
        val lightClipRead = lightClip?.let { com.ritim.ritimcraw.data.timeline.ClipGradeSnapshots.read(it) }
        val lightReadOnly = if (lightScope == LightModeModel.Scope.PROJECT) {
            projectGradeState.readOnly
        } else {
            lightClipRead is com.ritim.ritimcraw.data.timeline.ClipGradeRead.Unreadable
        }
        val lightLibraryMatch = remember(lightClip?.grade, lightClip?.sourceId, isLight) {
            if (!isLight || lightClip == null) null
            else com.ritim.ritimcraw.data.timeline.ClipGradeSnapshots.libraryMatch(lightClip, gradeLibrary)
        }
        val lightNewer = (lightClipRead as? com.ritim.ritimcraw.data.timeline.ClipGradeRead.Unreadable)?.newer == true
        // The 5.2 pause rule: a value-edit merge closes after 600 ms without a new
        // frame (never while a finger is still down).
        LaunchedEffect(project, isLight) {
            if (!isLight) return@LaunchedEffect
            kotlinx.coroutines.delay(LightSettleMs)
            if (!lightDragging[0]) history.closeMerge()
        }
        // The Frame tab (clip scope) IS WP 3.4's Frame mode: gestures on the preview,
        // its tools in the panel.
        val lightFrame = isLight && lightScope == LightModeModel.Scope.CLIP &&
            LightModeModel.sanitize(lightTab, LightModeModel.tabs(lightState.capabilities)) ==
            com.ritim.ritimcraw.ui.editor.EditorCategories.FRAME
        LaunchedEffect(lightFrame, lightClip?.id) {
            if (lightFrame) {
                lightClip?.let {
                    isPlaying = false
                    if (playheadFrame < it.timelineRange.start || playheadFrame >= it.timelineRange.end) {
                        playheadFrame = it.timelineRange.start
                    }
                    frameMode = true
                }
            } else if (isLight) {
                frameMode = false
            }
        }
        fun setTimelineMode(mode: TimelineMode) {
            if (mode == TimelineMode.EDIT) {
                frameMode = false
                history.closeMerge()
            } else {
                frameLive = null
            }
            timelineModeName = mode.name
        }
        // Back in Light returns to Edit (registered after Frame mode's: it wins).
        BackHandler(enabled = isLight) { setTimelineMode(TimelineMode.EDIT) }
        val libraryOnlyMessage = stringResource(R.string.light_library_only)
        val clipTargetLabel = lightClip?.sourceId?.let { sourceNames[it] }
        val projectTargetLabel = stringResource(R.string.light_target_project)
        var mlPreviewOpen by remember { mutableStateOf(false) }
        if (mlPreviewOpen && mlPreview != null) {
            MlPreviewSheet(
                run = { strength, modelId -> mlPreview(project, playheadFrame.toInt(), strength, modelId) },
                onDismiss = { mlPreviewOpen = false },
            )
        }
        val lightPanel: @Composable (Modifier) -> Unit = { panelModifier ->
            LightModePanel(
                onMlPreview = if (mlPreview != null) ({ mlPreviewOpen = true }) else null,
                filmShelf = filmShelf,
                filmCards = filmCardBase?.let { (key, base) ->
                    remember(key, previewColor, lightScope) {
                        com.ritim.ritimcraw.ui.editor.grade.FilmCardSource(
                            baseKey = key,
                            base = base,
                            stageWire = previewColor.stageWire,
                            projectScope = lightScope == LightModeModel.Scope.PROJECT,
                        )
                    }
                },
                filmHint = stringResource(
                    if (lightScope == LightModeModel.Scope.PROJECT) R.string.film_hint_project else R.string.film_hint_clip,
                ),
                state = lightState,
                scope = lightScope,
                clipScopeAvailable = lightClip != null,
                onScope = { lightScopeName = it.name },
                targetLabel = if (lightScope == LightModeModel.Scope.CLIP) clipTargetLabel ?: "" else projectTargetLabel,
                tab = lightTab,
                onTab = { lightTab = it },
                colorSubTab = lightColorSubTab,
                onColorSubTab = { lightColorSubTab = it },
                bypass = projectGradeState.bypass,
                bypassEnabled = !projectGradeState.readOnly,
                onBypass = projectGradeState::setBypass,
                readOnly = lightReadOnly,
                libraryDiffers = lightLibraryMatch != null && lightLibraryMatch != com.ritim.ritimcraw.data.grade2.LibraryMatch.SAME,
                onRefreshFromLibrary = lightClip?.takeIf { !lightNewer && (lightLibraryMatch != null && lightLibraryMatch != com.ritim.ritimcraw.data.grade2.LibraryMatch.SAME || lightReadOnly) }?.let { clip ->
                    {
                        applyEdit(
                            com.ritim.ritimcraw.data.timeline.ClipGradeSnapshots.refreshEdit(
                                project, listOf(clip.id), gradeLibrary, System.currentTimeMillis(),
                            ),
                        )
                    }
                },
                lutEntries = lutEntries,
                cameraProfileEntries = cameraProfileEntries,
                clipCameraModel = lightClip?.sourceId?.let { metadata?.get(it)?.camera?.value },
                onLibraryOnly = {
                    android.widget.Toast.makeText(lockToastContext, libraryOnlyMessage, android.widget.Toast.LENGTH_SHORT).show()
                },
                sliderResetActions = remember(lightState) {
                    com.ritim.ritimcraw.ui.editor.SliderResetActions(
                        resetAll = {
                            lightState.resetGrade(com.ritim.ritimcraw.ui.editor.SliderSteps.resetAll(lightState.grade))
                        },
                    )
                },
                frameBody = {
                    val fc = frameClip
                    if (fc != null) {
                        FrameModeToolbar(
                            mode = (frameLive ?: committedTransform(fc.id)).mode,
                            onTool = { tool ->
                                if (tool == FrameTool.DONE) {
                                    lightTab = com.ritim.ritimcraw.ui.editor.EditorCategories.LIGHT
                                } else {
                                    runFrameTool(tool)
                                }
                            },
                        )
                    }
                    Text(
                        stringResource(R.string.light_frame_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                },
                modifier = panelModifier,
                onColorMenu = if (lightScope == LightModeModel.Scope.CLIP && lightClip != null) {
                    { showColorSheet = true }
                } else {
                    null
                },
            )
        }

        // ---- WP 1.6: offline media (docs/OFFLINE_MEDIA.md) ----
        val clipLooks = remember(mediaOffline, mediaUnreachable) { OfflineMedia.looks(mediaOffline, mediaUnreachable) }
        val missingNow = remember(project, mediaOffline) { OfflineMedia.missingSources(project, mediaOffline) }
        val readIssues = remember(store) { history.project.quarantined.map { it.reason } }
        var missingBannerHidden by rememberSaveable { mutableStateOf(false) }
        var readBannerHidden by rememberSaveable { mutableStateOf(false) }
        var showReadIssues by remember { mutableStateOf(false) }
        var exportMissing by remember { mutableStateOf<List<String>?>(null) }
        var relinkIds by remember { mutableStateOf<List<String>?>(null) }
        val relinkHost = folderHost?.relink
        fun requestExport() {
            val missing = OfflineMedia.missingSources(project, mediaOffline)
            if (missing.isEmpty()) onExportTimeline(project, selectedClipId) else exportMissing = missing
        }

        // ONE bundle behind a State for the chrome (see TimelineChrome): rebuilt
        // every recomposition so the closures see fresh values; the chrome reads
        // .value only inside event handlers, so a playback-frame recomposition
        // of this screen never recomposes it.
        val chromeActions = rememberUpdatedState(
            ChromeActions(
                onBack = saveAndClose,
                // The COMMITTED project (never a drag preview): the export
                // snapshots user intent at queue time. Always enabled, as before.
                // WP 1.6: missing sources are listed first (export anyway / find / cancel).
                onExport = ::requestExport,
                onTogglePlay = ::togglePlay,
                onFrameStep = ::stepFrame,
                onBoundaryTick = ::tick,
                onUndo = ::undo,
                onRedo = ::redo,
                onToggleTracks = { compactTracks = !compactTracks },
                onAdd = { mediaStage = MediaPanelStage.PICKER },
                onAddQuick = {
                    mediaStage = MediaPanelStage.panel(MediaPanelMemory.session.quickType())
                },
                onTool = ::runTool,
            ),
        )

        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                TimelineTopBar(
                    actions = chromeActions,
                    center = {
                        TimelineModeSwitch(
                            mode = if (isLight) TimelineMode.LIGHT else TimelineMode.EDIT,
                            onMode = ::setTimelineMode,
                        )
                    },
                )
                // WP 1.6: "N medya eksik — Bul" + the read report's quarantine note.
                TimelineMediaBanners(
                    missingCount = if (missingBannerHidden) 0 else missingNow.size,
                    onFind = relinkHost?.let { { relinkIds = missingNow } },
                    onDismissMissing = { missingBannerHidden = true },
                    readIssues = if (readBannerHidden) emptyList() else readIssues,
                    onReadDetails = { showReadIssues = true },
                    onDismissRead = { readBannerHidden = true },
                )
                // ---- the preview region (see KDoc, PREVIEW): ON TOP ----
                // The owner's timeline layout: preview at the top, the
                // video+audio track rows at the bottom. This region
                // shows what the playhead sits on — the plan's frame
                // through the session, or black (a gap, an unopened
                // clip, an empty timeline renders its honest empty
                // text over the black). (WP 3.3) The region draws the
                // PROJECT CANVAS (ProjectCanvasPreview): a box of the
                // export's own output aspect, the clip placed in it by
                // its ClipTransform through the same TransformMath the
                // export samples — letterbox, pillarbox and the output
                // crop now show here exactly as they encode (TL-P1).
                val previewRegion: @Composable (Modifier) -> Unit = { regionModifier ->
                    Box(
                        modifier = regionModifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                            .clipToBounds()
                            .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                        contentAlignment = Alignment.Center,
                    ) {
                        val f = previewFrame
                        val canvas = CanvasSize.of(displayProject.output) ?: FallbackCanvas
                        val still = shownStill?.takeIf { stillAt != null && it.first == stillAt.sourceId }?.second
                        val stillBitmap = still?.let { st ->
                            gradedStill?.takeIf {
                                it.first == stillAt?.sourceId && it.second == previewColor.stillKey && previewColor.stillRunsPass
                            }?.third ?: st.bitmap
                        }
                        // (WP 1.4) A LAYERED frame is the composed canvas: placement, orientation and
                        // stills are already in it, so it draws with the identity placement (the
                        // canvas-sized frame under FILL), no still, no overflow ghost.
                        val layeredFrame = layeredExec != null
                        ProjectCanvasPreview(
                            frame = f,
                            canvas = canvas,
                            transform = if (layeredFrame) ClipTransform.DEFAULT else frameLive?.takeIf { framedSource != null }
                                ?: (clipAt?.clipId ?: stillAt?.clipId)
                                    ?.let { plan?.transformOf(it) } ?: ClipTransform.DEFAULT,
                            metadataOrientationDeg = if (layeredFrame) 0 else session?.orientationDeg ?: 0,
                            contentDescription = stringResource(R.string.timeline_preview),
                            modifier = Modifier.fillMaxSize(),
                            still = if (layeredFrame) null else stillBitmap,
                            stillFrame = if (layeredFrame) null else still?.let {
                                StillClips.sourceFrame(it.bitmap.width, it.bitmap.height, it.exifOrientation)
                            },
                            frameMode = framedSource != null && !layeredFrame,
                            backgroundRgb = com.ritim.ritimcraw.data.timeline.TimelineOutputFields.backgroundRgb(displayProject.output),
                        ) {
                            // (WP 5.3) Title clips: the export's sprite + frame state (TitleFrameSchedule),
                            // under the captions as in the export. A plan without titles composes nothing.
                            TitleOverlay(
                                plan = plan,
                                playheadFrame = playheadFrame,
                                modifier = Modifier.fillMaxSize(),
                                live = titleLive,
                            )
                            // (WP 3.4) Frame mode's outline / uncovered warning / snap guides.
                            if (framedSource != null && frameClip != null) {
                                FrameModeCanvasOverlay(
                                    transform = frameLive ?: committedTransform(frameClip.id),
                                    source = framedSource,
                                    guides = frameGuides,
                                )
                            }
                            // (F4-1) The caption overlay: the movie's cue track
                            // at the playhead's frame, drawn OVER the canvas in
                            // the UI layer (the GPU preview chain untouched).
                            // It sits on the CANVAS — the frame the export
                            // burns captions into — never on a letterbox bar
                            // outside it. A frame with no visible cues
                            // composes nothing.
                            if (movieCues.isNotEmpty()) {
                                CaptionPreviewOverlay(
                                    cues = movieCues,
                                    frame = captionFrame,
                                    fps = displayProject.output.rate,
                                    frameWidthPx = canvas.width,
                                    frameHeightPx = canvas.height,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                        // WP 1.6: an offline clip's span shows the "Medya çevrimdışı" card (black, as
                        // the export renders it); an unreachable one only a soft chip.
                        (clipAt?.sourceId ?: stillAt?.sourceId)?.let { clipLooks[it] }?.let { look ->
                            OfflinePreviewCard(look)
                        }
                        // WP 4.3: a retimed clip's audio is still rendering (silent until it lands).
                        if (audioPreparing) {
                            Text(
                                text = stringResource(R.string.timeline_audio_preparing),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White,
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(8.dp)
                                    .background(Color(0x99000000), androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                        // (WP 3.4) The Frame mode gesture layer over the whole preview region.
                        if (framedSource != null && frameClip != null) {
                            FrameModeGestureLayer(
                                canvasAspect = canvas.aspect,
                                onStart = {
                                    // FIT/FILL -> the identical CUSTOM placement: no jump.
                                    val base = com.ritim.ritimcraw.data.timeline.TransformMath.toCustom(
                                        committedTransform(frameClip.id), framedSource,
                                        frameCanvas.width.toDouble(), frameCanvas.height.toDouble(),
                                    )
                                    frameRaw[0] = base
                                    frameGuides = FrameModeMath.snap(
                                        base, framedSource, frameCanvas.width.toDouble(), frameCanvas.height.toDouble(),
                                    ).guides
                                    frameLive = base
                                },
                                onGesture = { g ->
                                    val raw = frameRaw[0] ?: return@FrameModeGestureLayer
                                    val next = FrameModeMath.applyGesture(
                                        raw, g.boxW, g.boxH, g.panX, g.panY, g.zoom, g.rotDeg, g.cx, g.cy,
                                    )
                                    frameRaw[0] = next
                                    val snapped = FrameModeMath.snap(
                                        next, framedSource, frameCanvas.width.toDouble(), frameCanvas.height.toDouble(),
                                    )
                                    if (FrameModeMath.shouldTick(frameGuides, snapped.guides)) tick()
                                    frameGuides = snapped.guides
                                    frameLive = snapped.transform
                                },
                                onEnd = {
                                    frameLive?.let(::commitFrame)
                                    frameRaw[0] = null
                                    frameLive = null
                                    frameGuides = emptySet()
                                },
                            )
                        }
                        // (WP 5.4) A selected title under the playhead: drag moves it, pinch sizes it
                        // (the Frame mode gesture layer); the release commits ONE style edit.
                        val dragTitle = selected?.takeIf {
                            TitleSheetModel.isTitle(it) && framedSource == null && it.text.isNotBlank() &&
                                playheadFrame >= it.timelineRange.start && playheadFrame < it.timelineRange.end
                        }
                        if (dragTitle != null) {
                            // WP 13.5: the drag / pinch's TalkBack alternative — step the title
                            // (5 % of the canvas, or ×1.1 size) through the same applyGesture,
                            // each action ONE style edit (one undo step).
                            val titleA11y = stringResource(R.string.title_a11y_preview)
                            val titleSteps = listOf(
                                R.string.title_a11y_move_left to doubleArrayOf(-TITLE_A11Y_STEP, 0.0, 1.0),
                                R.string.title_a11y_move_right to doubleArrayOf(TITLE_A11Y_STEP, 0.0, 1.0),
                                R.string.title_a11y_move_up to doubleArrayOf(0.0, -TITLE_A11Y_STEP, 1.0),
                                R.string.title_a11y_move_down to doubleArrayOf(0.0, TITLE_A11Y_STEP, 1.0),
                                R.string.title_a11y_larger to doubleArrayOf(0.0, 0.0, TITLE_A11Y_ZOOM),
                                R.string.title_a11y_smaller to doubleArrayOf(0.0, 0.0, 1.0 / TITLE_A11Y_ZOOM),
                            ).map { (res, step) -> stringResource(res) to step }
                            val titleActions = titleSteps.map { (label, step) ->
                                CustomAccessibilityAction(label) {
                                    val current = project.clip(dragTitle.id) ?: return@CustomAccessibilityAction false
                                    val s0 = com.ritim.ritimcraw.data.timeline.TitleStyleWire.decode(current.titleStyle)
                                    val s1 = TitleSheetModel.applyGesture(s0, 1.0, 1.0, step[0], step[1], step[2])
                                    if (s1 == s0) return@CustomAccessibilityAction false
                                    applyEdit(
                                        TimelineEdit.SetClipTitleStyle(
                                            current.id,
                                            com.ritim.ritimcraw.data.timeline.TitleStyleWire.encode(s1, current.titleStyle),
                                        ),
                                    )
                                    true
                                }
                            }
                            FrameModeGestureLayer(
                                canvasAspect = canvas.aspect,
                                modifier = Modifier.semantics {
                                    contentDescription = titleA11y
                                    customActions = titleActions
                                },
                                onStart = {
                                    val s = com.ritim.ritimcraw.data.timeline.TitleStyleWire.decode(dragTitle.titleStyle)
                                    titleRaw[0] = s
                                    titleLive = TitleLive(dragTitle.id, s)
                                },
                                onGesture = { g ->
                                    val raw = titleRaw[0] ?: return@FrameModeGestureLayer
                                    val next = TitleSheetModel.applyGesture(raw, g.boxW, g.boxH, g.panX, g.panY, g.zoom)
                                    titleRaw[0] = next
                                    titleLive = TitleLive(dragTitle.id, next)
                                },
                                onEnd = {
                                    val s = titleRaw[0]
                                    val current = project.clip(dragTitle.id)
                                    if (s != null && current != null) {
                                        applyEdit(
                                            TimelineEdit.SetClipTitleStyle(
                                                current.id,
                                                com.ritim.ritimcraw.data.timeline.TitleStyleWire.encode(s, current.titleStyle),
                                            ),
                                        )
                                    }
                                    titleRaw[0] = null
                                    titleLive = null
                                },
                            )
                        }
                        // (WP 5.8) Light mode's corner scope (waveform / parade / vectorscope over the
                        // published preview frame); off in Edit and while Frame mode owns the preview.
                        if (isLight && framedSource == null) {
                            TimelineScopeOverlay(frame = f, modifier = Modifier.align(Alignment.TopStart))
                        }
                        // (WP 3.2) Layer budget: more active video layers at the playhead than the
                        // measured decoder budget -> the layered preview drops its tier (LayeredTierPolicy);
                        // say so. The export is unaffected (its own allocator, WP 3.3).
                        val activeLayers = remember(displayProject, playheadFrame.toLong()) {
                            TimelineTracks.activeVideoLayers(displayProject, playheadFrame)
                        }
                        if (activeLayers > LayerBudget.previewConcurrentDecoders && !(isLight && framedSource == null)) {
                            LayerBudgetChip(
                                layers = activeLayers,
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(8.dp),
                            )
                        }
                        if (f == null && displayProject.clips.isEmpty()) {
                            Text(
                                stringResource(R.string.timeline_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                }
                // The transport row (TL-M4b): between the preview and the tracks.
                val transportRow: @Composable () -> Unit = {
                    TimelineTransportRow(
                        isPlaying = isPlaying,
                        canPlay = canPlay,
                        hasClips = displayProject.clips.isNotEmpty(),
                        canUndo = canUndo,
                        canRedo = canRedo,
                        compactTracks = compactTracks,
                        actions = chromeActions,
                    )
                }
                if (isLight) {
                    // (WP 5.5) Light: the preview stays, the panel goes below / beside it
                    // (short landscape: the whole screen, unless the Frame tab needs the preview).
                    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
                    when (LightModeModel.layout(configuration.screenWidthDp.toFloat(), configuration.screenHeightDp.toFloat(), lightFrame)) {
                        LightModeModel.Layout.STACKED -> {
                            previewRegion(Modifier.weight(LightPreviewWeight))
                            transportRow()
                            lightPanel(Modifier.weight(LightPanelWeight).fillMaxWidth())
                        }
                        LightModeModel.Layout.SIDE -> Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                            Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                                previewRegion(Modifier.weight(1f))
                                transportRow()
                            }
                            lightPanel(Modifier.width(LightSidePanelWidth).fillMaxHeight())
                        }
                        LightModeModel.Layout.FULL -> lightPanel(Modifier.weight(1f).fillMaxWidth())
                    }
                } else {
                    previewRegion(Modifier.weight(PreviewWeight))
                    transportRow()
                    if (displayProject.clips.isEmpty()) {
                        Spacer(Modifier.height(16.dp))
                    } else {
                        // ---- the tracks (see KDoc, PREVIEW): AT THE BOTTOM ----
                        Row(
                            modifier = Modifier
                                .weight(TracksWeight)
                                .fillMaxWidth(),
                        ) {
                            // The pinned track headers (WP 3.1, TrackHeader.kt): outside the
                            // horizontal scroll; their audio section drives the shared vertical one.
                            val headerVideoRows = TimelineTracks.topRows(displayProject)
                            val headerAudioRows = TimelineTracks.audioRows(displayProject)
                            TrackHeaderColumn(
                                videoRows = headerVideoRows,
                                audioRows = headerAudioRows,
                                rulerHeight = rulerHeight,
                                laneHeight = laneHeight,
                                audioScroll = audioScroll,
                                audioWindow = TimelineTracks.visibleWindow(
                                    total = headerAudioRows.size,
                                    scrollPx = audioScroll.value.toFloat(),
                                    stridePx = laneStridePx,
                                    viewportPx = audioViewportPx.toFloat(),
                                ),
                                canAddAudio = TimelineTracks.canAdd(displayProject, TrackKind.AUDIO),
                                onAudioViewport = { audioViewportPx = it },
                                onToggle = ::toggleTrack,
                                onOpenMenu = { row -> trackMenuKey = rowKey(row) },
                                onAddAudio = ::addAudioTrack,
                                modifier = Modifier
                                    .width(TrackHeaderWidth)
                                    .fillMaxHeight(),
                            )
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                            ) {
                                TimelineSurface(
                                    project = displayProject,
                                    selectedClipId = selectedClipId,
                                    pxPerFrame = pxPerFrame,
                                    viewportPx = viewportWidthPx,
                                    rulerHeight = rulerHeight,
                                    laneHeight = laneHeight,
                                    playhead = playheadProvider,
                                    sourceNames = sourceNames,
                                    filmstripCache = filmstripCache,
                                    filmstripInFlight = filmstripInFlight,
                                    sourceThumbnailAt = sourceThumbnailAt,
                                    actions = surfaceActions,
                                    onViewportChanged = onViewportChanged,
                                    modifier = Modifier.fillMaxSize(),
                                    waveforms = waveforms,
                                    audioProject = audioProject,
                                    audioScroll = audioScroll,
                                    offline = clipLooks,
                                    selectedTransitionId = selectedTransitionId,
                                    dropTrackId = dropTrackId,
                                )
                                // The round "+" at the last video clip's end: a
                                // SIBLING overlay of the surface (never under its
                                // gesture detector), same action as the toolbar's Add.
                                val videoTrackId = TimelineTracks.primaryVideo(displayProject)?.id
                                if (videoTrackId != null) {
                                    TimelineAddButton(
                                        endFrame = TimelineGeometry.appendStart(displayProject, videoTrackId),
                                        // WP 3.2: V1 is the LAST video row (higher layers stack above it).
                                        videoLaneIndex = headerVideoRows.size - 1,
                                        rulerHeight = rulerHeight,
                                        laneHeight = laneHeight,
                                        pxPerFrame = pxPerFrame,
                                        playhead = playheadProvider,
                                        actions = chromeActions,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                }
                            }
                        }
                    }
                    // The contextual toolbar (TL-M4b) — replaces the selected-clip
                    // operation row. Content = TimelineToolbarModel (nothing selected:
                    // Add / Fit; a clip: Split, Trim in/out, Duplicate, Remove,
                    // [Audio], Captions). The audio entry needs a selection with an
                    // audio half (an audio clip, or a video clip whose pair carries
                    // audio) — a video-only clip honestly offers nothing audio-shaped.
                    // The info line keeps its height (audit): select/deselect used to
                    // add/remove ~24dp and bounce the whole surface (lane hit-test
                    // included); with clips present the row is always reserved.
                    if (displayProject.clips.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = ClipInfoRowMinHeight),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                if (clipInfoText != null) ClipInfoChipRow(clipInfoText)
                                if (reverseHintSourceId != null) {
                                    ReverseProxyHintRow(onCreateProxy?.let { create -> { create(reverseHintSourceId) } })
                                }
                            }
                        }
                    }
                    if (frameClip != null) {
                        // (WP 3.4) Frame mode's tools replace the clip toolbar.
                        FrameModeToolbar(
                            mode = (frameLive ?: committedTransform(frameClip.id)).mode,
                            onTool = ::runFrameTool,
                        )
                    } else {
                        TimelineToolbar(
                            selected = selected,
                            hasAudioHalf = selectedAudioClipId != null && selectedSourceId != null,
                            hasClips = displayProject.clips.isNotEmpty(),
                            playhead = playheadProvider,
                            actions = chromeActions,
                            audioClip = selectedIsAudio,
                            linked = selectedLinked,
                            audioEditable = selectedAudioEditable,
                            canMoveTrack = moveTargets.isNotEmpty(),
                            canColor = selected != null &&
                                com.ritim.ritimcraw.data.timeline.ClipGradeSnapshots.wantsSnapshot(displayProject, selected),
                            canComposite = selected != null && FrameModeMath.canFrame(selected) &&
                                displayProject.track(selected.trackId)?.kind == TrackKind.VIDEO,
                            canRetime = selected != null && SpeedSheetModel.canRetime(displayProject, selected),
                            settingsTrigger = settingsTrigger,
                        )
                    }
                }
            }
        }
        // (TL-P1) The project settings sheet: each choice is ONE history edit
        // (SetOutput, or Retime for the fps — duration-preserving), so a
        // single undo reverts it; null = nothing would change.
        // (WP 3.1) The track menu: rename / solo / lock / move / delete.
        val menuRow = trackMenuKey?.let { k -> TimelineTracks.rows(project).firstOrNull { rowKey(it) == k } }
        if (menuRow != null) {
            val menuTrack = (menuRow as? TimelineTracks.Row.Real)?.track
            val sameKind = TimelineTracks.ofKind(project, menuRow.kind)
            val pos = sameKind.indexOfFirst { it.id == menuTrack?.id }
            // WP 3.2: video rows show the highest layer on top, so "up" = a higher index.
            val upStep = if (menuRow.kind == TrackKind.VIDEO) 1 else -1
            TrackMenuSheet(
                label = trackLabel(menuRow),
                currentName = menuTrack?.name ?: "",
                solo = menuTrack?.solo == true,
                locked = menuTrack?.locked == true,
                showSolo = menuRow.kind == TrackKind.AUDIO,
                canMoveUp = pos >= 0 && pos + upStep in sameKind.indices,
                canMoveDown = pos >= 0 && pos - upStep in sameKind.indices,
                canDelete = menuTrack != null && !menuTrack.locked &&
                    !(menuRow.kind == TrackKind.VIDEO && sameKind.size <= 1),
                onRename = { n -> onRow(menuRow) { id -> TimelineEdit.RenameTrack(id, n) } },
                onSolo = { on -> onRow(menuRow) { id -> TimelineEdit.SetTrackFlags(id, solo = on) } },
                onLock = { on -> onRow(menuRow) { id -> TimelineEdit.SetTrackFlags(id, locked = on) } },
                onMove = { up -> menuTrack?.let { applyEdit(TimelineEdit.ReorderTrack(it.id, pos + if (up) upStep else -upStep)) } },
                onDelete = { menuTrack?.let { applyEdit(TimelineEdit.DeleteTrack(it.id)) } },
                onDismiss = { trackMenuKey = null },
                // (WP 4.6) Ses ekle: the Audio panel, placed on THIS track at the playhead.
                onAddAudio = if (menuRow.kind == TrackKind.AUDIO) {
                    {
                        mediaTarget = when (menuRow) {
                            is TimelineTracks.Row.Real -> "track:${menuRow.track.id}"
                            is TimelineTracks.Row.Virtual -> "vtrack:${menuRow.ordinal}"
                        }
                        mediaStage = MediaPanelStage.panel(MediaPanelType.AUDIO)
                    }
                } else {
                    null
                },
                // (WP 3.2) Video rows: add a video track (stacked on top), like "+ audio track".
                onAddVideoTrack = if (menuRow.kind == TrackKind.VIDEO) ::addVideoTrack else null,
                canAddVideoTrack = TimelineTracks.canAdd(project, TrackKind.VIDEO),
            )
        }
        // (WP 3.4) Frame mode's numeric entry: one undo step on Apply.
        if (showFrameValues && frameClip != null && framedSource != null) {
            val custom = com.ritim.ritimcraw.data.timeline.TransformMath.toCustom(
                committedTransform(frameClip.id), framedSource,
                frameCanvas.width.toDouble(), frameCanvas.height.toDouble(),
            )
            FrameValuesSheet(
                initial = FrameModeMath.numericOf(custom),
                onApply = { n ->
                    commitFrame(FrameModeMath.withNumeric(custom, n))
                    showFrameValues = false
                },
                onDismiss = { showFrameValues = false },
            )
        }
        if (showSettingsSheet) {
            TimelineSettingsSheet(
                output = project.output,
                onChange = { change ->
                    TimelineSettingsModel.editFor(project, change)?.let(::applyEdit)
                },
                onDismiss = { showSettingsSheet = false },
                trigger = settingsTrigger,
            )
        }
        // WP 2.3: the media panel (type picker -> Tall panel -> folder
        // takeover). "In project" = the COMMITTED project's sources.
        val mediaSelectedVideoTrack = project.clip(selectedClipId ?: "")?.trackId
            ?.takeIf { project.track(it)?.kind == TrackKind.VIDEO }
        MediaPanelHost(
            stage = mediaStage,
            onStage = { mediaStage = it },
            sources = sources,
            usedSourceIds = remember(project) { MediaPanelModel.usedSourceIds(project) },
            projectOffline = mediaOffline,
            thumbnailAt = sourceThumbnailAt,
            thumbnailRevision = thumbnailRevision,
            requestThumbnail = requestThumbnail,
            folderHost = folderHost,
            onAdd = ::addMedia,
            single = mediaTarget?.startsWith("replace:") == true,
            placementOffered = mediaSelectedVideoTrack != null && mediaTarget == null,
            canPlaceAbove = mediaSelectedVideoTrack != null &&
                MediaPanelPlanner.canPlaceAbove(project, mediaSelectedVideoTrack),
            placement = mediaPlacement,
            onPlacement = { mediaPlacement = it },
            onAddTitle = if (mediaTarget == null) ::addTitle else null,
        )
        LaunchedEffect(mediaStage) {
            if (mediaStage == null) {
                mediaTarget = null
                mediaPlacement = null
            }
        }
        // ---- WP 1.6 sheets: export's missing list, the read report, the banner's relink ----
        exportMissing?.let { ids ->
            ExportMissingSheet(
                names = ids.map { sourceNames[it] ?: it },
                onExportAnyway = {
                    exportMissing = null
                    onExportTimeline(project, selectedClipId)
                },
                onFind = relinkHost?.let { { exportMissing = null; relinkIds = ids } },
                onDismiss = { exportMissing = null },
            )
        }
        if (showReadIssues) ReadIssuesSheet(reasons = readIssues, onDismiss = { showReadIssues = false })
        val relinkNow = relinkIds
        if (relinkNow != null && relinkHost != null) {
            val targets = remember(relinkNow) {
                relinkNow.mapNotNull { id ->
                    val s = sources.firstOrNull { it.id == id } ?: return@mapNotNull null
                    com.ritim.ritimcraw.data.project2.RelinkTarget(
                        sourceId = s.id,
                        name = s.displayOrId,
                        baseline = relinkHost.baselineOf(s.id)
                            ?: com.ritim.ritimcraw.data.project2.MediaFingerprint(
                                displayName = s.originalName.ifBlank { s.displayName },
                                uri = s.uri,
                            ),
                    )
                }
            }
            if (targets.isEmpty()) {
                LaunchedEffect(Unit) { relinkIds = null }
            } else {
                com.ritim.ritimcraw.ui.relink.RelinkSheet(
                    targets = targets,
                    io = relinkHost.io,
                    onApplied = relinkHost.onApplied,
                    onDismiss = { relinkIds = null },
                )
            }
        }
        // (WP 4.6) The audio clip bar's sheets. A parameter commit writes the clip's
        // AudioClip row (the ONE store of level/pan/fades — mix, export and waveform
        // read it) and records ONE undo step. The rate gate (AUD-06) reads
        // knownRateOf (video metadata, or an AUDIO source's own probed rate).
        val paramNow = audioParam
        if (paramNow != null && selectedIsAudio && selected != null && selected.sourceId != null) {
            val clipId = selected.id
            val sourceId = selected.sourceId
            AudioParamSheet(
                param = paramNow,
                initial = AudioClipOptions.valueOf(audioProject.clip(clipId), paramNow),
                enabled = selectedAudioEditable,
                onCommit = { v ->
                    val rate = knownRateOf(sourceId)
                    if (audioProject.clip(clipId) != null || rate > 0) {
                        applyAudio(record = true) { current ->
                            AudioClipOptions.write(current, clipId, sourceId, rate, paramNow, v)
                        }
                    }
                },
                onDismiss = { audioParam = null },
            )
        } else if (paramNow != null) {
            audioParam = null
        }
        // WP 2.3: the transition sheet (a cut, a chip, or an edge fade) — closes itself when its clips go.
        val sheetSlot = transitionSheetSlot
        if (sheetSlot != null) {
            val clipsThere = (sheetSlot.leftId == null || project.clip(sheetSlot.leftId) != null) &&
                (sheetSlot.rightId == null || project.clip(sheetSlot.rightId) != null)
            if (!clipsThere) {
                transitionSheetSlot = null
            } else {
                val current = sheetSlot.find(project)
                val facts = remember(project, sources) { sourceFacts() }
                TransitionSheet(
                    slot = sheetSlot,
                    transition = current,
                    fps = project.output.rate.value,
                    maxFrames = current?.let { TransitionUi.maxDuration(project, facts, it) } ?: 0,
                    freezeNeeded = current != null &&
                        TransitionUi.maxDuration(project, facts, current.copy(freezeHandles = false)) < 1,
                    onPickType = { pickTransitionType(sheetSlot, it) },
                    onUpdate = ::commitTransition,
                    onApplyAll = {
                        current?.let { applyEdit(TimelineEdit.ApplyTransitionToAllCuts(it.trackId, it)) }
                        selectedTransitionId = sheetSlot.find(project)?.id
                    },
                    onRemove = {
                        current?.let { removeTransition(it.id) }
                        transitionSheetSlot = null
                    },
                    onDismiss = { transitionSheetSlot = null },
                )
            }
        }
        val edgeSlot = edgeMenuSlot
        if (edgeSlot != null) {
            val existing = edgeSlot.find(project)
            TransitionEdgeMenu(
                slot = edgeSlot,
                exists = existing != null,
                onFade = {
                    addFade(edgeSlot)
                    edgeMenuSlot = null
                },
                onEdit = {
                    edgeMenuSlot = null
                    openTransitionSheet(edgeSlot)
                },
                onRemove = {
                    existing?.let { removeTransition(it.id) }
                    edgeMenuSlot = null
                },
                onDismiss = { edgeMenuSlot = null },
            )
        }
        // (WP 5.6) The colour copy / paste sheet: the selected graded video clip.
        val colorClip = project.clip(selectedClipId ?: "")
            ?.takeIf { com.ritim.ritimcraw.data.timeline.ClipGradeSnapshots.wantsSnapshot(project, it) }
        if (showColorSheet && colorClip != null) {
            val held = remember(clipboardRevision) { com.ritim.ritimcraw.ui.editor.GradeClipboard.content() }
            val allTargets = remember(project) { com.ritim.ritimcraw.data.timeline.ClipGradePaste.allTargets(project) }
            val nodeNames = held?.takeIf { !it.flatOnly }?.grade?.nodes.orEmpty().map { it.name }
            val nodeLabels = nodeNames.mapIndexed { i, n -> n ?: lockToastContext.getString(R.string.color_node_label, i + 1) }
            ColorCopySheet(
                canCopy = true,
                canPaste = held != null,
                allCount = allTargets.size,
                nodeLabels = nodeLabels,
                scopes = pasteScopes,
                onScopes = { pasteScopes = it },
                onCopy = {
                    copyColor(colorClip.id)
                    showColorSheet = false
                },
                onPaste = {
                    pasteColor(listOf(colorClip.id))
                    showColorSheet = false
                },
                onPasteAll = {
                    pasteColor(allTargets)
                    showColorSheet = false
                },
                onPasteNodes = { picked ->
                    pasteColor(listOf(colorClip.id), picked)
                    showColorSheet = false
                },
                onDismiss = { showColorSheet = false },
            )
        } else if (showColorSheet) {
            showColorSheet = false
        }
        // (WP 3.2) Opacity and blend: every change is applied at once (the preview renders
        // the committed project = live) and MERGED into one history step per visit.
        val compositeClip = compositeClipId?.let { project.clip(it) }
        if (compositeClip != null) {
            androidx.compose.runtime.key(compositeClip.id) {
                CompositingSheet(
                    value = com.ritim.ritimcraw.data.timeline.ClipCompositingWire.decode(compositeClip.compositing),
                    onChange = { c ->
                        val edit = TimelineEdit.SetClipCompositing(
                            compositeClip.id,
                            com.ritim.ritimcraw.data.timeline.ClipCompositingWire.encode(c, compositeClip.compositing),
                        )
                        // A clip property: editable on a locked track too (docs/TRACKS.md).
                        onHistoryProject(history.applyMerging(edit, "composite:${compositeClip.id}"))
                    },
                    onDismiss = {
                        history.closeMerge()
                        compositeClipId = null
                    },
                )
            }
        } else if (compositeClipId != null) {
            history.closeMerge()
            compositeClipId = null
        }
        // (WP 5.4) The Title sheet: every change applied at once (the preview renders the
        // committed project = live) and MERGED into one history step per visit.
        val titleClip = titleClipId?.let { project.clip(it) }?.takeIf { TitleSheetModel.isTitle(it) }
        if (titleClip != null) {
            androidx.compose.runtime.key(titleClip.id) {
                val fps = project.output.rate.value
                TitleSheet(
                    initial = remember { TitleSheetModel.fromClip(titleClip, fps) },
                    clipFrames = titleClip.timelineRange.duration.toInt().coerceAtLeast(1),
                    fps = fps,
                    onChange = { d ->
                        val current = project.clip(titleClip.id) ?: return@TitleSheet
                        // A clip property: editable on a locked track too (docs/TRACKS.md).
                        onHistoryProject(history.applyMerging(TitleSheetModel.edit(current, d), "title:${titleClip.id}"))
                    },
                    onDismiss = {
                        history.closeMerge()
                        titleClipId = null
                    },
                )
            }
        } else if (titleClipId != null) {
            history.closeMerge()
            titleClipId = null
        }
        // (WP 4.6) The Speed sheet: a local draft, applied once (ONE undo step).
        val speedClip = speedClipId?.let { project.clip(it) }
        if (speedClip != null) {
            androidx.compose.runtime.key(speedClip.id) {
                val ripple = com.ritim.ritimcraw.data.timeline.RetimeOps.defaultRipple(project, speedClip.id)
                SpeedSheet(
                    initial = SpeedSheetModel.fromMap(
                        com.ritim.ritimcraw.data.timeline.RetimeOps.mapOf(speedClip),
                        ripple,
                    ),
                    consumedFrames = speedClip.sourceRange.duration,
                    fps = project.output.rate.value,
                    onApply = { d ->
                        val map = SpeedSheetModel.toTimeMap(d, speedClip.sourceRange.duration)
                        applyEdit(TimelineEdit.SetClipTimeMap(speedClip.id, map, d.ripple))
                        speedClipId = null
                    },
                    onDismiss = { speedClipId = null },
                )
            }
        } else if (speedClipId != null) {
            speedClipId = null
        }
        if (showMoveTrack && selectedIsAudio && selected != null) {
            val clip = selected
            val rows = TimelineTracks.rows(project)
            AudioTrackPickSheet(
                targets = moveTargets,
                label = { t ->
                    t.name ?: rows.firstOrNull { (it as? TimelineTracks.Row.Real)?.track?.id == t.id }
                        ?.let { TimelineTracks.shortLabel(it) } ?: t.id
                },
                onPick = { t ->
                    applyEdit(TimelineEdit.MoveClip(clip.id, clip.timelineRange.start, t.id))
                    showMoveTrack = false
                },
                onDismiss = { showMoveTrack = false },
            )
        } else if (showMoveTrack) {
            showMoveTrack = false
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
                    displayProject.output.rate,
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

/** (WP 3.5) The timeline preview's render graph: the export's default, the empty graph. */
private val PreviewRenderGraph: RenderGraph = RenderGraph.IDENTITY

/** (WP 3.3) The canvas shown when the project's output size is unusable (the export refuses it too). */
private val FallbackCanvas = CanvasSize(1920, 1080)
private const val TracksWeight = 0.6f

/**
 * The preview renders the NEUTRAL grade (see KDoc, PREVIEW V1 LIMITS):
 * the timeline applies per-source grades at export; grading preview in
 * the timeline waits for a later milestone. One instance, shared by
 * every preview render.
 */
private const val PreviewColorLogTag = "RitimcrawPreviewColor"

/**
 * How long the session-open effect waits before spending an open
 * (see TimelineScreen KDoc, PREVIEW): a scrub raking across a clip
 * boundary re-keys the effect within this window, and only the launch
 * whose source is STILL current opens — one open per stop, not one
 * per frame flicked through.
 */
private const val SessionOpenSettleMs = 120L

/** (WP 4.4) Logcat tag of the preview audio (underruns, open failures, silent clips). */
private const val PreviewAudioLogTag = "ritim-preview-audio"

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
 * Gesture + motion tuning (TL-M4a). Every value is a DEVICE-feel guess the
 * owner tunes on the phone — the rules around them are tested, the feel
 * is not (no agent can feel a fling):
 *  - [AutoScrollEdgeZone] / [AutoScrollMaxDpPerSec]: a move drag's finger
 *    this close to the lane edge slides the content, up to this speed.
 *  - [FlingFriction] / [FlingStopPxPerSec] / [MinFlingVelocity] /
 *    [MaxFlingVelocity]: the scrub release's exponential decay (px space).
 *  - [SeekAnimationMs]: the ruler-tap jump's ease.
 */
private val AutoScrollEdgeZone = 56.dp
private val AutoScrollMaxDpPerSec = 520.dp
private const val FlingFriction = 0.8f
private const val FlingStopPxPerSec = 24f
private val MinFlingVelocity = 100.dp
private val MaxFlingVelocity = 6000.dp
private const val SeekAnimationMs = 180

/**
 * The selected-clip info line's reserved height (audit): the row is always
 * there while the timeline has clips, so selecting a clip never resizes the
 * surface above it. One labelMedium line + its 4dp padding fits in 28dp at
 * the default font scale.
 */
private val ClipInfoRowMinHeight = 28.dp

/** (WP 5.5) Light mode: the stacked split (preview : panel) and the side panel's width. */
private const val LightPreviewWeight = 1f
private const val LightPanelWeight = 1.35f
private val LightSidePanelWidth = 380.dp

/** (WP 5.5) The 5.2 pause rule: a merged value-edit step closes after this long without a frame. */
private const val LightSettleMs = 600L

/** (WP 5.5) The grade scopes' project id (one shared timeline in v1). */
private const val TimelineProjectScopeId = "timeline"


// ---------------------------------------------------------------------------
// Track header + lane + clip blocks (TL-03)
// ---------------------------------------------------------------------------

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

    /** Total drag px accumulated since gesture start (TRIM drags). */
    var accumulatedPx: Float = 0f

    /**
     * MOVE drags (TL-M4a): the finger's x now, and the FRAME under the
     * finger when the long press fired. The clip's delta is the finger's
     * current time coordinate minus this — so the edge auto-scroll, which
     * moves the playhead (the scroll) without a finger event, keeps the
     * clip under the finger.
     */
    var fingerX: Float = 0f
    var downFrame: Double = 0.0

    /** WP 3.2: the finger's y in surface px (NaN until the first drag event = own track). */
    var fingerY: Float = Float.NaN

    /**
     * MOVE drags (TL-M4a follow-up F5): the COMMITTED project's length and the
     * viewport's width in frames, frozen at the long press — the bound of the
     * dragged start and of the edge auto-scroll (the preview's own length
     * grows with the clip and must not be the bound).
     */
    var committedLength: Double = 0.0
    var viewportFrames: Double = 0.0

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
        fingerX = 0f
        fingerY = Float.NaN
        downFrame = 0.0
        committedLength = 0.0
        viewportFrames = 0.0
        lastSnap = null
    }

    fun reset() {
        token = null
        accumulatedPx = 0f
        fingerX = 0f
        fingerY = Float.NaN
        downFrame = 0.0
        committedLength = 0.0
        viewportFrames = 0.0
        candidates = emptyList()
        lastSnap = null
    }
}

/**
 * The screen's running animations (TL-M4a), one slot each, cancelled when a
 * finger / play / pinch takes over: the scrub's FLING, the ruler-tap JUMP,
 * the fit ZOOM animation and the move drag's edge AUTO-SCROLL loop. A plain
 * holder — assigning a job must never recompose anything.
 */
private class MotionJobs {
    var fling: Job? = null
    var seek: Job? = null
    var zoom: Job? = null
    var autoScroll: Job? = null
}

/**
 * A scrub's frozen bookkeeping (TL-M4a): [raw] is the UNSNAPPED playhead
 * the finger asked for (the magnet never eats the drag), [last] the
 * previous DISPLAYED playhead (the edge tick's "from"), [edges] the snap
 * candidates frozen at scrub start (clips only change on COMMIT). Mutated
 * in the pointer handler only; never recomposes.
 */
private class ScrubGestureState {
    var raw: Double = 0.0
    var last: Double? = null
    var edges: List<Double> = emptyList()
}

/** WP 13.5: a title's TalkBack move step (fraction of the canvas) and size step (factor). */
private const val TITLE_A11Y_STEP = 0.05
private const val TITLE_A11Y_ZOOM = 1.1

/** WP 3.2: the preview's small "Preview at lower resolution (3 layers)" chip (read by TalkBack). */
@Composable
private fun LayerBudgetChip(layers: Int, modifier: Modifier = Modifier) {
    androidx.compose.material3.Surface(
        modifier = modifier,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.9f),
    ) {
        Text(
            text = androidx.compose.ui.res.pluralStringResource(R.plurals.timeline_layer_budget, layers, layers),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}
