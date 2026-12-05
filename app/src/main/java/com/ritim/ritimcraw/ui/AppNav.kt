package com.ritim.ritimcraw.ui

import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.ritim.ritimcraw.BuildConfig
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.AndroidSourceFileRenamer
import com.ritim.ritimcraw.data.AndroidUriResolver
import com.ritim.ritimcraw.data.DuplicatePolicy
import com.ritim.ritimcraw.data.ImportDuplicateRule
import com.ritim.ritimcraw.data.RenameStatus
import com.ritim.ritimcraw.data.AutoHidePlayerBarStore
import com.ritim.ritimcraw.data.CollectionRefresh
import com.ritim.ritimcraw.data.GcsvOrientation
import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.GradeStore
import com.ritim.ritimcraw.data.GyroFolderStore
import com.ritim.ritimcraw.data.GyroMatcher
import com.ritim.ritimcraw.data.GyroStore
import com.ritim.ritimcraw.data.GyroTree
import com.ritim.ritimcraw.data.ImportFolderStore
import com.ritim.ritimcraw.data.SourceHealth
import com.ritim.ritimcraw.data.SourceHealthProbe
import com.ritim.ritimcraw.data.SourceKind2
import com.ritim.ritimcraw.data.SourceRecord
import com.ritim.ritimcraw.data.SourceStatus
import com.ritim.ritimcraw.data.SourceStore
import com.ritim.ritimcraw.data.LibraryPrefsStore
import com.ritim.ritimcraw.data.ExportsDeletePrefsStore
import com.ritim.ritimcraw.data.LutStore
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.PresetStore
import com.ritim.ritimcraw.data.PreviewQualityStore
import com.ritim.ritimcraw.data.PreviewStatsStore
import com.ritim.ritimcraw.data.PreviewStatsToggle
import com.ritim.ritimcraw.data.RenderBackendStore
import com.ritim.ritimcraw.data.ScrubFramesStore
import com.ritim.ritimcraw.data.ShareIntents
import com.ritim.ritimcraw.data.ShareLog
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.SourceRepository
import com.ritim.ritimcraw.data.SystemMonitorStore
import com.ritim.ritimcraw.data.ThemeMode
import com.ritim.ritimcraw.data.ThumbnailRules
import com.ritim.ritimcraw.data.ThumbnailStore
import com.ritim.ritimcraw.data.VideoTree
import com.ritim.ritimcraw.data.metadata.Field
import com.ritim.ritimcraw.data.metadata.FieldStatus
import com.ritim.ritimcraw.data.metadata.MetadataExtractor
import com.ritim.ritimcraw.data.metadata.MetadataStore
import com.ritim.ritimcraw.data.audio.AudioStore
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineIds
import com.ritim.ritimcraw.data.timeline.TrackKind
import com.ritim.ritimcraw.engine.ClipThumbnails
import com.ritim.ritimcraw.engine.CodecMeasurer
import com.ritim.ritimcraw.engine.CodecProbe
import com.ritim.ritimcraw.engine.DeviceCapabilityProfile
import com.ritim.ritimcraw.engine.DeviceCapabilityProfiles
import com.ritim.ritimcraw.engine.GpuParitySuite
import com.ritim.ritimcraw.engine.ParitySuiteReport
import com.ritim.ritimcraw.engine.ExportAbSweep
import com.ritim.ritimcraw.engine.FolderThumbnails
import com.ritim.ritimcraw.engine.GradeParitySweep
import com.ritim.ritimcraw.engine.NativeSource
import com.ritim.ritimcraw.engine.NodeLutHandles
import com.ritim.ritimcraw.engine.PreviewMetrics
import com.ritim.ritimcraw.engine.RecoveryBench
import com.ritim.ritimcraw.engine.RenderBackend
import com.ritim.ritimcraw.engine.SourcePath
import com.ritim.ritimcraw.engine.SourcePathDecision
import com.ritim.ritimcraw.engine.StabilizationGate
import com.ritim.ritimcraw.export.BitmapPngWriter
import com.ritim.ritimcraw.export.CodecMeasureStore
import com.ritim.ritimcraw.export.DngExporter
import com.ritim.ritimcraw.export.ExportDelete
import com.ritim.ritimcraw.export.ExportIo
import com.ritim.ritimcraw.export.ExportJob
import com.ritim.ritimcraw.export.ExportOpen
import com.ritim.ritimcraw.export.ExportQueue
import com.ritim.ritimcraw.export.ExportSettingsPrefs
import com.ritim.ritimcraw.export.ExportSheetModel
import com.ritim.ritimcraw.export.ExportStageTiming
import com.ritim.ritimcraw.export.ExportStorageCleanup
import com.ritim.ritimcraw.export.ExportStore
import com.ritim.ritimcraw.export.MediaPublish
import com.ritim.ritimcraw.export.MediaStorePublisher
import com.ritim.ritimcraw.export.Mp4Exporter
import com.ritim.ritimcraw.export.PhotoDevelop
import com.ritim.ritimcraw.export.PhotoExporter
import com.ritim.ritimcraw.export.State
import com.ritim.ritimcraw.export.Target
import com.ritim.ritimcraw.export.TimelineMp4Exporter
import com.ritim.ritimcraw.export.TimelineRef
import com.ritim.ritimcraw.util.AppCacheCleaner
import com.ritim.ritimcraw.ui.components.NavExports
import com.ritim.ritimcraw.ui.components.NavLibrary
import com.ritim.ritimcraw.ui.components.NavProjects
import com.ritim.ritimcraw.ui.components.NavSettings
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.components.SystemMonitorBar
import com.ritim.ritimcraw.ui.editor.ClipEditorScreen
import com.ritim.ritimcraw.ui.exports.ExportsScreen
import com.ritim.ritimcraw.ui.library.BulkImportOutcome
import com.ritim.ritimcraw.ui.library.FolderFlow
import com.ritim.ritimcraw.ui.library.LibraryScreen
import com.ritim.ritimcraw.ui.library.SharePreviewStrip
import com.ritim.ritimcraw.ui.library.SharePreviewStripRow
import com.ritim.ritimcraw.ui.library.SharedClipPreview
import com.ritim.ritimcraw.ui.projects.ProjectsScreen
import com.ritim.ritimcraw.ui.settings.DeviceReportScreen
import com.ritim.ritimcraw.ui.settings.LicensesScreen
import com.ritim.ritimcraw.ui.settings.SettingsScreen
import com.ritim.ritimcraw.update.releaseOrNull
import com.ritim.ritimcraw.ui.theme.SystemBarIconsEffect
import com.ritim.ritimcraw.ui.theme.SystemBars
import com.ritim.ritimcraw.ui.theme.ThemePalettes
import com.ritim.ritimcraw.ui.theme.ThemeSelection
import com.ritim.ritimcraw.ui.timeline.MediaOffline
import com.ritim.ritimcraw.ui.timeline.MediaPanelFolderHost
import com.ritim.ritimcraw.ui.timeline.TimelineGeometry
import com.ritim.ritimcraw.ui.timeline.TimelineScreen
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext

/**
 * Four browse destinations (sprint plan Task 3 routes: library, projects,
 * exports, settings) plus editor/{sourceId}.
 *
 * Deviation from the plan's "navigation-compose" wording: the offline Gradle
 * cache has no navigation-compose artifact wired into this module, so
 * navigation is plain Kotlin state — a selected-destination enum + an editor
 * back stack entry — with Crossfade transitions. Recorded in the task report.
 */
enum class Destination(
    val labelRes: Int,
    // Settings redesign (owner spec 2026-11-14, icons section): the
    // spec's own stroke-based glyphs replace the core Material pairs —
    // the same vector serves both states (the glyphs are stroke-based,
    // not filled/outlined variants), and NavigationBar's own
    // selected/unselected Monet tints do the differentiation, exactly
    // as the tint did for the gear pair before. Labels and routes stay.
    val outlined: ImageVector,
    val filled: ImageVector,
) {
    LIBRARY(R.string.nav_library, NavLibrary, NavLibrary),
    PROJECTS(R.string.nav_projects, NavProjects, NavProjects),
    EXPORTS(R.string.nav_exports, NavExports, NavExports),
    SETTINGS(R.string.nav_settings, NavSettings, NavSettings),
}

/** editor/{sourceId} back stack entry. */
data class EditorRoute(val sourceId: String)

/** The FileProvider authority for opening finished exports (manifest). */
// Matches the manifest's ${applicationId}.fileprovider (staging has a suffix).
private val EXPORT_FILE_PROVIDER_AUTHORITY = BuildConfig.APPLICATION_ID + ".fileprovider"

/**
 * App shell wiring: owns the stores (files/project.json), the source list,
 * and the current destination. Import is a placeholder action in this build —
 * the SAF picker lands with the device pass (sprint plan Task 4).
 *
 * Theme pass-through (owner request 2026-11-14): the light/dark choice
 * lives in MainActivity (the theme construction site — RitimTheme wraps
 * this composable, so the state must hoist ABOVE it). This composable
 * only forwards the pair to SettingsScreen; it persists through
 * MainActivity's own ThemeStore instance (the companion lock makes the
 * two instances over one file safe). Defaults keep every other caller
 * (previews, tests) working unchanged.
 */
@Composable
fun AppNav(
    themeMode: ThemeMode = ThemeMode.DEFAULT,
    onThemeModeChange: (ThemeMode) -> Unit = {},
    customThemeId: String = ThemePalettes.DEFAULT_ID,
    onCustomThemePick: (String) -> Unit = {},
    // F-01 · the share/open intake (MainActivity hands the LATEST parsed
    // request down): null = no share landed (every other caller —
    // previews, tests — keeps the default and composes exactly today's
    // screen). The kick forces the import effect to re-run on a WARM
    // delivery even when the request object is byte-identical.
    pendingShare: ShareIntents.Request? = null,
    pendingShareKick: Int = 0,
) {
    val context = LocalContext.current
    // The system-monitor strip's visibility (Settings > Appearance),
    // persisted in the shared project.json like the theme.
    val systemMonitorStore = remember {
        SystemMonitorStore(File(context.filesDir, "project.json"))
    }
    var systemMonitorVisible by remember { mutableStateOf(systemMonitorStore.get()) }
    // Compact editor mode: the media player bar auto-hides while playing.
    val autoHidePlayerBarStore = remember {
        AutoHidePlayerBarStore(File(context.filesDir, "project.json"))
    }
    var autoHidePlayerBar by remember { mutableStateOf(autoHidePlayerBarStore.get()) }
    // WP 1.3: the timeline is bound to a project identity. One process-wide
    // binding (MainActivity already started its legacy migration; start() is
    // idempotent). See docs/PROJECT_BINDING.md.
    val timelineBinding = remember {
        com.ritim.ritimcraw.data.project2.TimelineProjectsHost.get(context).also { it.start() }
    }
    val stores = remember {
        val project = File(context.filesDir, "project.json")
        Stores(
            sources = SourceRepository(AndroidUriResolver(context), project),
            grades = GradeStore(project),
            exports = ExportStore(project),
            // The cube copies live app-private (files/luts): the import copies
            // the SAF bytes in, so no persistable URI grant is needed and the
            // library survives restarts (COL-07).
            luts = LutStore(
                AndroidUriResolver(context),
                project,
                File(context.filesDir, "luts").apply { mkdirs() },
            ),
            presets = PresetStore(project),
            // App-level preview quality (owner request 2026-11-11b
            // section 3): same shared project.json, own top-level
            // "previewQuality" scalar, omit-when-default.
            previewQuality = PreviewQualityStore(project),
            // App-level render-backend choice (owner request 2026-11-12,
            // deliverable B): same shared project.json, own top-level
            // "renderBackend" scalar, omit-when-default — the
            // PreviewQualityStore pattern.
            renderBackend = RenderBackendStore(project),
            // The gyro log copies live app-private (files/gyros): the
            // attach flow copies the SAF bytes in (gyro Phase 5), so no
            // persistable URI grant is needed and the logs survive
            // restarts — the same shape as the cube copies above.
            gyros = GyroStore(
                AndroidUriResolver(context),
                project,
                File(context.filesDir, "gyros").apply { mkdirs() },
            ),
            // The granted gyro-folder tree URI (owner request 2026-11-12,
            // G1): the auto-match queries this tree's .gcsv children on
            // every video import. Same shared project.json, own
            // top-level "gyroFolder" scalar, omit-when-absent — the
            // PreviewQualityStore pattern.
            gyroFolder = GyroFolderStore(project),
            // The debug stats-readback A/B toggle (2026-11-14): same
            // shared project.json, own top-level "previewStats" boolean
            // scalar, omit-when-default(true). The toggle object pairs
            // the store with the native apply (jniSetPreviewStatsEnabled)
            // — the constructor-injected seam PreviewStatsStoreTest
            // locks with a recording fake. Release never invokes the
            // applier (the row is debug-only and the apply-on-start is
            // BuildConfig.DEBUG-gated), so the native default (on) is
            // exactly the pre-toggle behavior there.
            previewStats = PreviewStatsToggle(
                PreviewStatsStore(project),
            ) { enabled ->
                if (NativeSource.nativeAvailable) {
                    NativeSource.jniSetPreviewStatsEnabled(enabled)
                }
            },
            // Per-source metadata records (spec IN-13, Stage A): same
            // shared project.json, own "metadata" section keyed by
            // sourceId — the join with the sources section. Filled by
            // the probe launched alongside generateThumbnail on import
            // and relink; the UI surface is a later stage's.
            metadata = MetadataStore(project),
            // The timeline (spec TL-01) is no longer a global store
            // (WP 1.3): it lives in the open project, reached through a
            // TimelineLease from timelineBinding.open().
            // The audio track state (spec AUD-02/AUD-03) is PER PROJECT
            // since WP 1.3 (owner decision R1.7). The timeline screen
            // writes it through its lease; THIS store is the project-less
            // READERS' view (the per-clip export's audioLinkFor, the
            // editor's link state): the last bound project's audio, the
            // global "audio" section until a project is known.
            audio = timelineBinding.readerAudioStore,
            // The Library toolbar's sort + view choices (library toolbar
            // redesign, 2026-11-16): same shared project.json, own THREE
            // top-level scalars (library_sort_key, library_sort_ascending,
            // library_view_mode), each omit-when-default — the
            // PreviewQualityStore pattern over the LibraryPrefsStore.
            libraryPrefs = LibraryPrefsStore(project),
            // The remembered import folder (owner request 2026-11-16):
            // the granted tree URI the library's folder button reopens
            // DIRECTLY — no picker, no re-asking. A SEPARATE store from
            // gyroFolder on purpose: the gyro folder is the BACKGROUND
            // auto-match's source, this one is the INTERACTIVE browsing
            // destination; swapping or clearing either must never touch
            // the other (they are often the SAME tree on this device).
            importFolder = ImportFolderStore(project),
            // The saved import SOURCES (brief 04 storage, A1/A2): the
            // named list of import folders — device folders AND external
            // SSDs — with the old importFolder scalar loading as its
            // first entry (the store's lazy migration; the legacy scalar
            // itself stays untouched for its own readers).
            importSources = SourceStore(project),
            // Scrub frames (F2-C3 wiring): whether the editor's seek drag
            // serves the small cached frames — same shared project.json,
            // own top-level "scrubFrames" boolean scalar,
            // omit-when-default(false), the SystemMonitorStore pattern.
            scrubFrames = ScrubFramesStore(project),
            exportsDeletePrefs = ExportsDeletePrefsStore(project),
            // Proxy mode (Settings): top-level "proxyMode" string scalar, omitted at the default (Off).
            proxyMode = com.ritim.ritimcraw.data.ProxyModeStore(project),
            // A2 (12-parity): the ENCODED clip's input transform choice
            // (Auto / Raw Log Bypass) — own "inputProfiles" section keyed
            // by sourceId, AUTO absent (old files round-trip untouched).
            inputProfiles = com.ritim.ritimcraw.data.ClipInputProfileStore(project),
            // WP 6.5: app-private DCP camera profile store (files/profiles/dcp/<sha256>.dcp + index.json).
            cameraProfiles = com.ritim.ritimcraw.data.CameraProfileStore(
                File(context.filesDir, "profiles/dcp").apply { mkdirs() },
            ),
        )
    }
    // WP 1.3: the binding's library view (where each source lives now) —
    // the manifest's first location and the open-time media check's target.
    remember(stores) {
        timelineBinding.catalog = object : com.ritim.ritimcraw.data.project2.SourceCatalog {
            override fun uriOf(sourceId: String): String? = stores.sources.get(sourceId)?.uri
        }
        Unit
    }
    // Image-based stabilization analysis service (S4, ships dark behind
    // FeatureFlags.IMAGE_STABILIZATION_ENABLED; the S5 Stabilize tab is its
    // consumer). App-lifetime coroutines, no foreground service: it stands
    // down while an export runs / the editor plays / the device is hot and
    // resumes from its checkpoint. Clip deletion drops its files. The MP4
    // arm's pre-stage (imageAnalysisFor below) is its "urgent" consumer, so
    // it is constructed BEFORE the queue.
    val imageStabService = remember {
        com.ritim.ritimcraw.engine.ImageStabAnalysisService(
            cache = com.ritim.ritimcraw.engine.ImageStabCache(
                com.ritim.ritimcraw.engine.ImageStabAndroid.cacheDir(context.filesDir),
            ),
            backend = com.ritim.ritimcraw.engine.NativeImageStabBackend,
            signals = com.ritim.ritimcraw.engine.AndroidImageStabSignals(context) {
                stores.exports.all().any { it.state == com.ritim.ritimcraw.export.State.RUNNING }
            },
            scope = kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
            ),
        )
    }
    // The serial queue runner: one job at a time, DNG via DngExporter, MP4
    // via Mp4Exporter. The output lands in the app's export directory.
    val exportDir = remember { File(context.filesDir, "exports").apply { mkdirs() } }
    // (F4-1) The caption burn-in drawer the timeline export draws with:
    // one instance for the app's lifetime (the per-size font cache rides
    // it), Inter resolved at first draw with the platform's honest
    // fallback (the stage log names whichever landed).
    val timelineCaptionBurnIn = remember {
        com.ritim.ritimcraw.export.SubtitleBurnIn(
            stageLog = if (BuildConfig.DEBUG) {
                { line -> Log.i(ExportStageTiming.TAG, line) }
            } else {
                null
            },
        )
    }
    val queue = remember {
        ExportQueue(
            store = stores.exports,
            dng = DngExporter(),
            // COL-07: the exporter resolves the job snapshot's lutId to the
            // copied cube's path ONCE per export (null = no LUT — the old
            // look), so every frame runs the same stage-20 apply as the
            // preview the owner compares it against. Gyro Phase 5: the same
            // one-shot resolution for the attached gyro log (the job's
            // sourceId -> the source's gyroId -> the copied .gcsv's path,
            // null = no warp) — the export warps every frame at full
            // resolution when the snapshot has stabilization on and a log
            // is attached, matching the paused preview.
            mp4 = Mp4Exporter(
                lutPathFor = { id -> stores.luts.pathFor(id) },
                gyroPathFor = { sourceId -> stores.gyros.pathFor(stores.sources.get(sourceId)?.gyroId) },
                // E0: an encoded (Mi-Log / MP4) source decodes through
                // MediaCodec and shares the rest of the export pipeline.
                // The editor's own decision: the stored kind is authoritative for ENCODED, the container mime is
                // the rescue for clips imported as MCRAW before detection existed (a library MP4 recorded as
                // kind=MCRAW opened fine in the editor but its export failed at "open: badHeader" because the
                // queue only looked at the kind; found with the first encoded export on the device, 2026-11-25).
                isEncoded = { sourceId ->
                    val rec = stores.sources.get(sourceId)
                    rec != null && SourcePathDecision.decide(
                        rec.kind,
                        rec.uri.let { u ->
                            try { context.contentResolver.getType(Uri.parse(u)) } catch (e: Exception) { null }
                        },
                    ) == SourcePath.ENCODED
                },
                // AUD-02: the job's sourceId -> the source's CURRENT link
                // state, resolved once per export (AudioProject.link's
                // absent-record default is ATTACHED, so a source without
                // a record — an unmanaged project, an old import — keeps
                // the byte-identical audio-carrying export). The exporter
                // muxes the clip's audio only for ATTACHED; DETACHED,
                // REMOVED and LINKED_EDITED export video-only.
                audioLinkFor = { sourceId ->
                    stores.audio.load().link(sourceId).state
                },
                // S4 image-engine pre-stage (plan section 3.6): a snapshot
                // that selects the image engine waits for the clip's
                // COMPLETE analysis here before the encode starts (the
                // service's urgent ensure — the run ignores the pause
                // policy and resumes from its checkpoint). Never called
                // while the image flag is off, so the shipped export runs
                // exactly as before.
                imageAnalysisFor = { sourceId ->
                    val source = stores.sources.get(sourceId) ?: return@Mp4Exporter null
                    val encoded = SourcePathDecision.decide(
                        source.kind,
                        try {
                            context.contentResolver.getType(Uri.parse(source.uri))
                        } catch (e: Exception) { null },
                    ) == com.ritim.ritimcraw.engine.SourcePath.ENCODED
                    val ok = if (encoded) {
                        imageStabService.ensureEncoded(
                            source.fingerprint,
                            com.ritim.ritimcraw.engine.ImageStabEncodedSource(
                                fdOpener = {
                                    try {
                                        context.contentResolver.openFileDescriptor(
                                            Uri.parse(source.uri), "r",
                                        )?.detachFd() ?: -1
                                    } catch (e: Exception) { -1 }
                                },
                            ),
                        )
                    } else {
                        imageStabService.ensure(
                            source.fingerprint,
                            com.ritim.ritimcraw.engine.ImageStabAndroid.fdSource(context, source.uri),
                        )
                    }
                    if (ok) imageStabService.analysisPath(source.fingerprint) else null
                },
                // S7 (brif 2026-11-27): the encoded session's warp seams —
                // the stateless file-backed resolver + the ARGB warp door
                // (the parameters travel per-open through loadImageStab;
                // these seams are the pure native dispatches). The MCRAW
                // leg warps inside its own develop and needs none of this.
                encodedSessionFactory = { inputTransfer ->
                    com.ritim.ritimcraw.export.EncodedMp4Session(
                        newSource = {
                            if (inputTransfer == null) com.ritim.ritimcraw.engine.EncodedSource()
                            else com.ritim.ritimcraw.engine.EncodedSource(transferOverride = inputTransfer)
                        },
                        stabWarpFor = { analysisPath, mode, strength, zoomLimit, frameIndex, w, h ->
                            if (!com.ritim.ritimcraw.engine.NativeSource.nativeAvailable) null
                            else com.ritim.ritimcraw.engine.NativeSource.jniImageStabWarpResolveFile(
                                analysisPath, mode, strength, zoomLimit, 0, -1, frameIndex, w, h,
                            )
                        },
                        stabWarpArgb = { argb, w, h, verdict ->
                            com.ritim.ritimcraw.engine.NativeSource.jniImageStabWarpArgb(argb, w, h, verdict)
                                ?: argb
                        },
                    )
                },
                // A2 (12-parity): the encoded job's input-profile override —
                // LOG_BYPASS resolves MiLogBypass (the export develops the
                // same flat log picture the preview showed), AUTO stays null.
                // F-03 Group 1: the named log profiles resolve the same way
                // (SAMSUNG_LOG/AppleLog2, APPLE_LOG_2/AppleLog2) so the export
                // develops the picture the preview showed for them too.
                encodedInputTransfer = { sourceId ->
                    stores.inputProfiles.get(sourceId).transferOverride
                },

                // Export stage timing (owner request 2026-11-13): one
                // sample/average/summary line set per export under the
                // app's export-diagnostics tag, DEBUG builds only — the
                // release build never constructs the sink, so timing is
                // fully off there (byte-identical output, zero cost).
                stageLog = if (BuildConfig.DEBUG) {
                    { line -> Log.i(ExportStageTiming.TAG, line) }
                } else {
                    null
                },
                // F-16 (AE-09, the parity rule): the job's sourceId -> the
                // clip's CURRENT exposure keyframe lane, resolved once per
                // export (the lane is per-clip LIVE state, the lutPathFor
                // precedent — the queue's snapshot froze the grade's
                // sliders, and the lane folds on TOP of that snapshot per
                // frame through the SAME pure function the preview pump
                // uses; an edit after enqueue is picked up the way a LUT
                // re-import is, one honest live read).
                exposureLaneFor = { sourceId ->
                    stores.grades.getV2(sourceId)?.develop?.exposureKeys
                        ?: com.ritim.ritimcraw.data.ExposureKeyframes()
                },
            ),
            // RAW-11 Frame Picker: the photo arm — a picked frame developed
            // at full resolution into a PNG. Same LUT resolution as the MP4
            // arm (the snapshot's lutId -> the copied cube's path, once per
            // job), the same shared export engine thread, and the thin
            // Android PNG adapter (Bitmap.compress, lossless — see
            // PhotoExporter).
            photo = PhotoExporter(
                pngWriter = BitmapPngWriter(),
                lutPathFor = { id -> stores.luts.pathFor(id) },
            ),
            // WP 9.4: the still arm — JPEG / Ultra HDR JPEG through the
            // still rendition service (same LUT resolution as the photo arm).
            still = com.ritim.ritimcraw.export.StillExporter(
                lutPathFor = { id -> stores.luts.pathFor(id) },
                // WP 11.3: ML noise reduction on the still's working frame (the installed model).
                mlDenoiser = com.ritim.ritimcraw.engine.MlDenoiseNative.opener(
                    com.ritim.ritimcraw.ml.MlModelStore(java.io.File(context.filesDir, "ml")),
                ),
                // WP 9.3: 10-bit AVIF; a job resumed in a new process runs the (cached) AV1 trial first.
                avif = com.ritim.ritimcraw.export.AvifStillWriter(),
                avifChoice = { com.ritim.ritimcraw.export.AvifTrialRunner.ensure(context) },
            ),
            // Timeline export (TL-EX): the timeline arm — walks the
            // queued project snapshot clip by clip (trims/splits/order,
            // black for gaps and skipped clips, frame-nearest fps
            // mapping) and encodes one MP4 at the output grid. The seams
            // resolve the LIVE world at run time (the snapshot froze
            // user intent, not the world — the same live-grade semantics
            // as the MP4 arm): sources from the Library, the MEASURED
            // fps and real frame count from MetadataStore (the only
            // honest source rate — UNKNOWN skips the clip honestly,
            // never a guess), the CURRENT per-source grade, and each
            // grade's LUT path resolved once per source. The fd seam
            // mirrors io.sourceFd (the queue owns the fd's lifetime).
            // Stage lines under the same DEBUG-only export-diagnostics
            // tag as the MP4 arm.
            timeline = TimelineMp4Exporter(
                sourceFdFor = { sourceId ->
                    val source = stores.sources.get(sourceId) ?: return@TimelineMp4Exporter -1
                    try {
                        context.contentResolver
                            .openFileDescriptor(Uri.parse(source.uri), "r")
                            ?.detachFd() ?: -1
                    } catch (e: Exception) {
                        -1
                    }
                },
                sources = {
                    // Read the STORE live at run time (not the UI's
                    // state snapshot): the plan must see the world as it
                    // is when the job runs.
                    stores.sources.all().associateBy { it.id }
                },
                fpsMeasured = { sourceId ->
                    stores.metadata.get(sourceId)?.fpsMeasured?.value
                },
                frameCount = { sourceId ->
                    stores.metadata.get(sourceId)?.frameCount?.value
                },
                gradeFor = { sourceId -> stores.grades.get(sourceId) },
                lutPathFor = { id -> stores.luts.pathFor(id) },
                // WP 5.1 (D14): every clip renders its OWN grade snapshot
                // (the full v2 chain, the library export's parameters); a
                // clip without one renders this — the source's FULL library
                // grade, live (docs/CLIP_GRADE_SNAPSHOT.md §Export).
                libraryGradeFor = { sourceId -> stores.grades.libraryGrade(sourceId) },
                // S7 (brif 2026-11-27): the image engine's analysis
                // pre-stage for the TIMELINE arm — the same urgent ensure
                // the per-clip MP4 arm uses: a placed source whose grade
                // selects the image engine waits for its COMPLETE
                // analysis before the timeline encode starts.
                imageAnalysisFor = { sourceId ->
                    val source = stores.sources.get(sourceId) ?: return@TimelineMp4Exporter null
                    val encoded = com.ritim.ritimcraw.engine.SourcePathDecision.decide(
                        source.kind,
                        try {
                            context.contentResolver.getType(Uri.parse(source.uri))
                        } catch (e: Exception) { null },
                    ) == com.ritim.ritimcraw.engine.SourcePath.ENCODED
                    val ok = if (encoded) {
                        imageStabService.ensureEncoded(
                            source.fingerprint,
                            com.ritim.ritimcraw.engine.ImageStabEncodedSource(
                                fdOpener = {
                                    try {
                                        context.contentResolver.openFileDescriptor(
                                            Uri.parse(source.uri), "r",
                                        )?.detachFd() ?: -1
                                    } catch (e: Exception) { -1 }
                                },
                            ),
                        )
                    } else {
                        imageStabService.ensure(
                            source.fingerprint,
                            com.ritim.ritimcraw.engine.ImageStabAndroid.fdSource(context, source.uri),
                        )
                    }
                    if (ok) imageStabService.analysisPath(source.fingerprint) else null
                },
                stageLog = if (BuildConfig.DEBUG) {
                    { line -> Log.i(ExportStageTiming.TAG, line) }
                } else {
                    null
                },
                // (F4-1) The caption burn-in: the real draw (Android
                // Canvas + the resolved typeface) painting the movie's
                // styled cues onto each composed output frame before
                // the I420 conversion — the CPU packed-write path's own
                // seat, the preview/export chain untouched.
                captionBurnIn = { rgb, w, h, frame, fps, cues ->
                    timelineCaptionBurnIn.drawFrame(rgb, w, h, frame, fps, cues)
                },
                // (WP 4.2) The AUDIBLE export: the project's audio clips are mixed
                // offline (48 kHz stereo, -1 dBFS limiter), AAC-LC encoded and muxed
                // beside the video. The source audio is read through MediaExtractor +
                // MediaCodec straight from the Library's uri (the persisted audio
                // project — links, per-clip settings, master — is read LIVE at run time,
                // the same world the preview mixes). Track mute/solo/gain arrive with
                // WP 4.3 through the exporter's audioTracks seam.
                audioSources = {
                    com.ritim.ritimcraw.export.MediaCodecExportAudioSources(context) { sourceId ->
                        stores.sources.get(sourceId)?.uri
                    }
                },
                audioProject = { stores.audio.load() },
                // (WP 4.3) The job's project retime cache (shared with the preview).
                retimeCacheFor = { pid ->
                    com.ritim.ritimcraw.data.timeline.FileRetimeAudioCache.forDir(retimeCacheDirFor(context, pid))
                },
                // (WP 3.2) Still clips: the IMAGE source decoded once per export
                // run, upright (EXIF applied in the decode), covering the canvas.
                stillFor = { sourceId, w, h ->
                    val source = stores.sources.get(sourceId)
                    if (source == null) {
                        null
                    } else {
                        com.ritim.ritimcraw.engine.StillImageDecoder.decodeRgb888({
                            try {
                                context.contentResolver
                                    .openFileDescriptor(Uri.parse(source.uri), "r")
                                    ?.detachFd() ?: -1
                            } catch (e: Exception) {
                                -1
                            }
                        }, w, h)
                    }
                },
                // (WP 6.3) Films read the user's imported packs (D13: never bundled); a fresh store per
                // lookup — the run itself caches one table upload per pair.
                filmLuts = com.ritim.ritimcraw.export.FilmLutSource { packId, pairCode ->
                    com.ritim.ritimcraw.export.FilmLutSource.of(
                        com.ritim.ritimcraw.film.FilmPackStore.inFilesDir(context.filesDir, AndroidUriResolver(context)),
                    ).lookup(packId, pairCode)
                },
                // (WP 11.3) The ML quality mode's denoiser (a job with mlDenoise only).
                mlDenoiser = com.ritim.ritimcraw.engine.MlDenoiseNative.opener(
                    com.ritim.ritimcraw.ml.MlModelStore(java.io.File(context.filesDir, "ml")),
                ),
                // (WP 5.3) Title clips: laid out and rasterized on the platform text stack (bundled
                // Inter), composited over the delivery signal at graphics white. Used only by a
                // project with titles; every other export never touches it.
                titleRasterizer = com.ritim.ritimcraw.export.TitleRasterizer(
                    com.ritim.ritimcraw.export.TitleLayoutEngine(context.applicationContext),
                ),
                // (WP 3.3) The layered walk's encoded sources: decoded through the encoded session
                // (the per-clip MP4 arm's input profile + warp seams) on the decoder budget's codec
                // choice. A LEGACY project never reads these.
                isEncoded = { sourceId ->
                    val source = stores.sources.get(sourceId)
                    source != null && com.ritim.ritimcraw.engine.SourcePathDecision.decide(
                        source.kind,
                        try {
                            context.contentResolver.getType(Uri.parse(source.uri))
                        } catch (e: Exception) { null },
                    ) == com.ritim.ritimcraw.engine.SourcePath.ENCODED
                },
                encodedSessionFor = { sourceId, codec ->
                    val inputTransfer = stores.inputProfiles.get(sourceId).transferOverride
                    com.ritim.ritimcraw.export.EncodedMp4Session(
                        newSource = {
                            com.ritim.ritimcraw.engine.EncodedSource(
                                transferOverride = inputTransfer,
                                preferredCodecName = codec,
                            )
                        },
                        stabWarpFor = { analysisPath, mode, strength, zoomLimit, frameIndex, w, h ->
                            if (!com.ritim.ritimcraw.engine.NativeSource.nativeAvailable) null
                            else com.ritim.ritimcraw.engine.NativeSource.jniImageStabWarpResolveFile(
                                analysisPath, mode, strength, zoomLimit, 0, -1, frameIndex, w, h,
                            )
                        },
                        stabWarpArgb = { argb, w, h, verdict ->
                            com.ritim.ritimcraw.engine.NativeSource.jniImageStabWarpArgb(argb, w, h, verdict)
                                ?: argb
                        },
                    )
                },
            ),
            io = object : ExportIo {
                override fun sourceFd(job: ExportJob): Int {
                    // The editor's open read-only fd is per-screen; the queue
                    // opens its own through the resolver (same pattern as the
                    // preview path).
                    val source = stores.sources.get(job.sourceId) ?: return -1
                    return try {
                        val p = context.contentResolver
                            .openFileDescriptor(Uri.parse(source.uri), "r")
                        p?.detachFd() ?: -1 // the runner owns the fd's lifetime
                    } catch (e: Exception) {
                        -1
                    }
                }

                override fun closeFd(fd: Int) {
                    // The runner hands the fd back after the job; the native
                    // side dup'ed it on open, so closing the original here
                    // cannot cut the export short — it only stops the leak.
                    // adoptFd takes ownership of the raw int fd (no dup) and
                    // close() closes it.
                    if (fd >= 0) {
                        runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
                    }
                }

                override fun outputFile(job: ExportJob, target: Target): File {
                    // Per-job output directory (owner request 2026-11-11 §1:
                    // match the output to the job id): an older DONE row can
                    // never open a later job's file, because a later job of
                    // the same clip writes its own directory. Retry keeps
                    // the same id and overwrites only its own output. The
                    // file name is the job's own (§2b: display-derived when
                    // captured at enqueue, legacy otherwise) — job.fileName
                    // is the single source for every path that touches it.
                    val dir = File(exportDir, job.id)
                    dir.mkdirs()
                    return File(dir, job.fileName)
                }
            },
            // Finished exports are also published to the system media store
            // (Movies/ritiMCRAW for MP4, Pictures/ritiMCRAW for DNG): the
            // internal copy stays the source of truth, the publish is
            // best-effort, and a publish failure never fails the job.
            publisher = MediaStorePublisher(context),
            // CinemaDNG sequence export (night E-F): the sequence arm —
            // writes into the user's SAF folder (the job's cinemaDng
            // snapshot carries the tree URI). The FOLDER is per-job, so
            // this is a FACTORY: the queue resolves the exporter from the
            // job's settings at dispatch, never at construction. A
            // revoked/unwritable grant fails the job honestly at the
            // first frame, never a guessed fallback.
            cinemaDng = { settings ->
                val folder = com.ritim.ritimcraw.export.CinemaDngFolder(
                    context = context,
                    treeUri = settings.folderUri,
                )
                // One export, one subfolder inside the picked tree (two
                // sequences never mix their frame numbers): the folder name
                // carries the job's prefix and a timestamp fragment — the
                // display name's resolver is not reachable here, and a
                // guessed "pretty" name is worse than an honest unique one.
                val subName = "${settings.prefix}_${
                    java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.ROOT)
                        .format(java.util.Date())
                }"
                val subId = folder.ensureSubfolder(subName)
                if (subId != null) {
                    folder.subfolderDocId = subId
                }
                // A failed subfolder creation is NOT a dispatch failure:
                // the frames then write into the tree root (the honest
                // fallback — the first frame's own failure will fail the
                // job if the folder itself is unusable).
                com.ritim.ritimcraw.export.CinemaDngExporter(
                    io = com.ritim.ritimcraw.export.NativeCinemaDngIo(folder),
                )
            },
        )
    }
    // ---- Proxy runtime (G3, docs/PROXY_PLAN.md P2-P4) ----
    // The app-lifetime owner of the proxy queue: the P1 cache at
    // filesDir/cache/proxies, the E2 state map, the build engine (the real
    // MediaCodec encoder adapter) and the foreground seam. Ships DARK
    // until start() is called below (FeatureFlags keeps the first
    // device leg off until the owner's morning run): CONSTRUCTING it
    // changes nothing — the sweep only deletes crash leftovers, and the
    // AUTO pass only enqueues through the pure decision table.
    // Per-fingerprint "a proxy build just landed" counter: the editor screen
    // reads its clip's value and reopens on the proxy at the NEXT seek/play
    // (never mid-playback). Written from the build thread -> main.
    val proxyLandedTicks = remember { androidx.compose.runtime.mutableStateMapOf<String, Int>() }
    // The user's proxy mode is the source of truth for the proxy flag (FeatureFlags reads the
    // stored value; the debug property is OR'd in there). Pushed BEFORE the runtime exists.
    var proxyMode by remember {
        mutableStateOf(stores.proxyMode.get().also { com.ritim.ritimcraw.util.FeatureFlags.storedProxyMode = it })
    }
    val proxyEffectiveMode = remember(proxyMode) { com.ritim.ritimcraw.util.FeatureFlags.effectiveProxyMode }
    // Per-fingerprint proxy status for the library rows and the editor (written on the main thread).
    val proxyStatuses = remember { androidx.compose.runtime.mutableStateMapOf<String, com.ritim.ritimcraw.proxy.ProxyStatus>() }
    // Clips the "Create proxy?" prompt will name (Ask mode), and those already named this session.
    val proxyAskPending = remember { androidx.compose.runtime.mutableStateListOf<String>() }
    val proxyAsked = remember { HashSet<String>() }
    val proxyRuntimeHolder = remember { arrayOfNulls<com.ritim.ritimcraw.proxy.ProxyRuntime>(1) }
    val proxyRuntime = remember {
        // The clip's record + its measured metadata, resolved live per call
        // (the TimelineExporter's rule: the queue must see the world as it
        // is when the job runs, never a UI snapshot).
        fun recordFor(fingerprint: String) =
            stores.sources.all().firstOrNull { it.fingerprint == fingerprint }
        fun metaFor(id: String) = stores.metadata.get(id)
        // Per-build fd: a FRESH read-only descriptor of the clip the
        // build's spec names (the per-open fd discipline; the encoder
        // adopts/closes it per its own contract). Resolved LIVE so the
        // build sees the clip as it is when the job runs.
        fun openSourceFd(fingerprint: String): Int {
            val rec = recordFor(fingerprint) ?: return -1
            return try {
                context.contentResolver
                    .openFileDescriptor(Uri.parse(rec.uri), "r")
                    ?.detachFd() ?: -1
            } catch (e: Exception) {
                -1
            }
        }
        com.ritim.ritimcraw.proxy.ProxyRuntime(
            context = context,
            exportingProbe = {
                stores.exports.all().any { it.state == com.ritim.ritimcraw.export.State.RUNNING }
            },
            // The encoder ROUTES BY KIND (the 2026-11-28 MCRAW brief): an
            // ENCODED build runs the GPU Transformer path (Media3 decode ->
            // GLES downscale -> hardware HEVC, the 2026-11-27 brief's
            // Method A); an MCRAW build runs the NEUTRAL DEVELOP proxy
            // (ProxyMcrawEncoder — the GPU develop session + the proxy
            // transfer + the encoder Surface, Media3 cannot carry an
            // .mcraw). The kind comes from the BUILD'S OWN signature, so
            // the routing can never disagree with the queue's identity.
            encoder = com.ritim.ritimcraw.proxy.ProxyEncoderRouter(
                encoderFor = { kind ->
                    when (kind) {
                        com.ritim.ritimcraw.proxy.ProxySourceKind.ENCODED ->
                            com.ritim.ritimcraw.proxy.ProxyTransformerEncoder(
                                context = context,
                                openFd = { spec -> openSourceFd(spec.signature.sourceFingerprint) },
                            )
                        com.ritim.ritimcraw.proxy.ProxySourceKind.MCRAW ->
                            com.ritim.ritimcraw.proxy.ProxyMcrawEncoder(
                                openFd = { spec -> openSourceFd(spec.signature.sourceFingerprint) },
                            )
                    }
                },
            ),
            clipInfoFor = { fingerprint ->
                val rec = recordFor(fingerprint) ?: return@ProxyRuntime null
                val meta = metaFor(rec.id)
                // WP 2.2: audio / image / unknown kinds have no proxy.
                val kind = com.ritim.ritimcraw.proxy.ProxySourceKind.of(rec.kind) ?: return@ProxyRuntime null
                com.ritim.ritimcraw.proxy.ProxyClipInfo(
                    kind = kind,
                    width = meta?.resolution?.value?.substringBefore('x')?.toIntOrNull() ?: rec.width,
                    height = meta?.resolution?.value?.substringAfter('x')?.toIntOrNull() ?: rec.height,
                    fps = meta?.fpsMeasured?.value ?: 0.0,
                )
            },
            jobFor = { fingerprint ->
                val rec = recordFor(fingerprint) ?: return@ProxyRuntime null
                val meta = metaFor(rec.id)
                val frames = meta?.frameCount?.value?.toLong() ?: -1L
                // A clip without an honest frame count cannot be VALIDATED
                // against its source — no signature, no build (never a guess).
                if (frames <= 0L) return@ProxyRuntime null
                // WP 2.2: audio / image / unknown kinds have no proxy.
                val kind = com.ritim.ritimcraw.proxy.ProxySourceKind.of(rec.kind) ?: return@ProxyRuntime null
                // The MCRAW kind's own signature (the 2026-11-28 brief): the
                // proxy's transfer is ITS OWN (the neutral develop coded
                // through the log-like proxy curve), so the color key names
                // it and the transfer VERSION rides the signature's xfer=
                // field — every proxy written by an older curve is stale.
                // The ENCODED kind keeps the SOURCE's own color key exactly
                // as before (byte-identical for every existing build).
                val signature = com.ritim.ritimcraw.proxy.ProxySignature(
                    sourceFingerprint = rec.fingerprint,
                    sourceSize = meta?.fileSize?.value ?: 0L,
                    sourceModifiedMs = 0L,
                    colorSpecKey = if (kind == com.ritim.ritimcraw.proxy.ProxySourceKind.MCRAW) {
                        com.ritim.ritimcraw.proxy.ProxyMcrawSpec.colorSpecKey()
                    } else {
                        meta?.transfer?.value ?: "untagged"
                    },
                    kind = kind,
                    mcrawTransferVersion = if (kind == com.ritim.ritimcraw.proxy.ProxySourceKind.MCRAW) {
                        com.ritim.ritimcraw.proxy.ProxyMcrawSpec.MCRAW_TRANSFER_VERSION
                    } else {
                        0
                    },
                )
                signature to com.ritim.ritimcraw.proxy.ProxyBuildSpec(
                    signature = signature,
                    frameCount = frames,
                    durationUs = meta?.durationUs?.value ?: -1L,
                )
            },
            playbackEnabled = { com.ritim.ritimcraw.util.FeatureFlags.proxyEnabled },
            onStatusChanged = { fp ->
                val st = proxyRuntimeHolder[0]?.statusOf(fp) ?: com.ritim.ritimcraw.proxy.ProxyStatus.None
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    if (st == com.ritim.ritimcraw.proxy.ProxyStatus.None) proxyStatuses.remove(fp) else proxyStatuses[fp] = st
                }
            },
            onProxyReady = { fp ->
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    proxyLandedTicks[fp] = (proxyLandedTicks[fp] ?: 0) + 1
                }
            },
        ).also { proxyRuntimeHolder[0] = it }
    }
    // The mode decision for one clip (import, editor open, app start): enqueue, offer, or nothing.
    fun proxyConsider(fingerprint: String, trigger: com.ritim.ritimcraw.proxy.ProxyTrigger) {
        val action = com.ritim.ritimcraw.proxy.ProxyImportDecision.decide(
            mode = com.ritim.ritimcraw.util.FeatureFlags.effectiveProxyMode,
            trigger = trigger,
            clip = proxyRuntime.clipInfoOf(fingerprint),
            busy = proxyRuntime.isBuiltOrQueued(fingerprint),
            alreadyAsked = fingerprint in proxyAsked,
        )
        when (action) {
            com.ritim.ritimcraw.proxy.ProxyAction.ENQUEUE -> {
                proxyRuntime.start()
                proxyRuntime.maybeQueue(fingerprint, front = trigger == com.ritim.ritimcraw.proxy.ProxyTrigger.EDITOR_OPEN)
            }
            com.ritim.ritimcraw.proxy.ProxyAction.ASK ->
                if (fingerprint !in proxyAskPending) proxyAskPending.add(fingerprint)
            com.ritim.ritimcraw.proxy.ProxyAction.NONE -> {}
        }
    }
    fun proxyCreate(fingerprints: List<String>) {
        proxyRuntime.start()
        fingerprints.forEach { proxyRuntime.createManual(it) }
    }
    fun proxyDelete(fingerprints: List<String>) {
        fingerprints.forEach { proxyRuntime.deleteProxy(it) }
    }
    // Queue bookkeeping: a monotonically increasing kick counter — every
    // enqueue/retry bumps it and the runner effect drains the queue.
    var queueKick by remember { mutableStateOf(0) }
    var sources by remember { mutableStateOf(stores.sources.all()) }
    var exportJobs by remember { mutableStateOf(stores.exports.all()) }
    // The cube library list (COL-07): plain state refreshed after every
    // import/remove so the editor's LUT rows stay current.
    // F1-8d: node LUTs ride the chain wire as native handles; the wire encoder resolves a node's lutId through the
    // same library the Look tab uses (an unresolvable id is refused honestly, never dropped).
    NodeLutHandles.pathFor = { id -> stores.luts.pathFor(id) }
    var lutEntries by remember { mutableStateOf(stores.luts.all()) }
    // WP 6.5: DCP camera profiles ride the grade parcel / preview / DNG doors as native handles.
    com.ritim.ritimcraw.engine.DcpProfileHandles.pathFor = { id -> stores.cameraProfiles.pathFor(id) }
    var cameraProfileEntries by remember { mutableStateOf(stores.cameraProfiles.all()) }
    // The saved presets (owner request 2026-11-11 §4): plain state
    // refreshed after every save/delete so the clip-info sheet's rows
    // stay current — the same pattern as the LUT list.
    var presetEntries by remember { mutableStateOf(stores.presets.all()) }
    // The app-level preview-quality choice (owner request 2026-11-11b §3):
    // plain state read once at composition and refreshed on every change,
    // the same pattern as the preset list. The editor reads the CURRENT
    // value on each render request, so a change in Settings applies to the
    // next clip opened — and to the current one after recomposition.
    var previewQuality by remember { mutableStateOf(stores.previewQuality.get()) }
    // The app-level render-backend choice (owner request 2026-11-12 §B):
    // the REQUESTED backend, persisted + refreshed exactly like the
    // preview-quality scalar above. The EFFECTIVE backend is computed per
    // render/export from the runtime gates (BackendRules) — this state is
    // only what the user asked for. Export jobs snapshot it at job start
    // (§14: an ongoing export never changes backend mid-run).
    var renderBackend by remember { mutableStateOf(stores.renderBackend.get()) }
    // The debug stats-readback toggle's UI state (2026-11-14): the row's
    // checked value, read once at composition and refreshed on every
    // change — the previewQuality/renderBackend pattern. The PERSISTED
    // value is applied to the engine at start below (the native toggle
    // is process state: a restarted process must re-apply it or the row
    // would show the stored state while the bridge still ran the
    // default); every change applies immediately through the toggle's
    // own seam (persist + apply, one call per flip).
    var previewStats by remember { mutableStateOf(stores.previewStats.current()) }
    // The Library toolbar's sort + view state (library toolbar redesign,
    // 2026-11-16): read once at composition and refreshed on every
    // change — the previewQuality/renderBackend pattern. Defaults are
    // today's behavior (null key = import order, ascending, list), so an
    // untouched project.json renders exactly the pre-toolbar screen.
    var librarySortKey by remember { mutableStateOf(stores.libraryPrefs.sortKey()) }
    var librarySortAscending by remember { mutableStateOf(stores.libraryPrefs.ascending()) }
    var libraryViewMode by remember { mutableStateOf(stores.libraryPrefs.viewMode()) }
    // The remembered import folder's tree URI (owner request 2026-11-16):
    // read once at composition and refreshed on every pick — the
    // previewQuality/gyroFolder pattern. The LibraryScreen's folder
    // button routes on this value: non-null opens the browser DIRECTLY
    // on the remembered tree (no picker), null routes a first-time user
    // to the tree picker.
    var importFolder by remember { mutableStateOf(stores.importFolder.get()) }
    // The saved import sources (brief 04 storage, A1/B1): read once at
    // composition and refreshed after every add/rename/remove/re-pick.
    // The LIVE statuses are re-derived on every Sources open and on
    // every storage-change broadcast (the B1 contract: never persisted,
    // never stale); [sourcesHealthKick] re-runs the pass on demand
    // (the re-scan button, the receiver below, a landed pick).
    var savedSources by remember { mutableStateOf(stores.importSources.all()) }
    var sourceStatuses by remember { mutableStateOf<Map<String, SourceStatus>>(emptyMap()) }
    var sourcesHealthKick by remember { mutableStateOf(0) }
    // The LAST-USED source (A3: "son kullanılan üstte"): the tree the
    // folder browser last opened, remembered across restarts through
    // the legacy importFolder scalar (the store the library folder
    // button already reads — one remembered-folder truth, no new key).
    var lastUsedSource by remember { mutableStateOf(stores.importFolder.get()) }
    // The folder the Sources screen asked to OPEN (A3: tek dokunuşla
    // girer): non-null routes the Library composition straight into
    // the FolderImportBrowser on that tree, bypassing the toolbar
    // button. Consumed by LibraryScreen's open effect; back from the
    // browser clears it (rememberSaveable keeps the browser open
    // across rotation like the library folder button's own flow).
    var folderUriSource by rememberSaveable { mutableStateOf<String?>(null) }
    // The multi-source scan request (A3): the CONNECTED sources' trees
    // for one browser pass over all of them — the first entry is the
    // primary tree (the browser's own treeUri), the rest are the
    // extras. Set by the Sources screen's scan-all action; consumed
    // the same open-once way through LibraryScreen.
    var folderScanExtras by rememberSaveable {
        mutableStateOf<List<String>>(emptyList())
    }
    // The health pass (B1): every saved source, one probe each, off the
    // main dispatcher (the probe is a binder call + a provider query).
    // NEVER crashes (SourceHealthProbe's own contract) and never blocks
    // composition — the screen renders the previous statuses until the
    // pass lands.
    LaunchedEffect(savedSources, sourcesHealthKick) {
        val fresh = withContext(Dispatchers.IO) {
            SourceHealth.refreshAll(savedSources) { record ->
                SourceHealthProbe.probe(context, record.uri)
            }
        }
        sourceStatuses = fresh.associate { (record, status) -> record.uri to status }
    }

    // Storage attach/detach listening (B3): the system's MEDIA broadcast
    // pair re-runs the health pass the moment a volume mounts or
    // unmounts — an SSD re-plug flips its source's row to Bağlı without
    // ANY user action (the self-healing story). API 34+ RESTRICTION
    // (documented in docs/STORAGE_SOURCES.md): MEDIA_MOUNTED /
    // MEDIA_EJECT broadcasts are NOT deliverable to apps through the
    // MANIFEST on API 26+; a RUNTIME-registered receiver still receives
    // them (they remain explicitly-sent protected broadcasts to
    // registered receivers), so this effect registers on composition
    // and unregisters on dispose. The ExternalStorageProvider itself
    // re-scans on MEDIA_MOUNTED — the "SSD tanınmadı" case (the owner's
    // 2026-11-27 provider break) needs no app-side volume enumeration:
    // the re-probe lands after the provider's own refresh either way,
    // and the Sources row's re-scan button covers the rest.
    DisposableEffect(Unit) {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addDataScheme("file")
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                // The storage changed: re-probe every saved source. The
                // sources' rows flip (Bağlı <-> Bağlı değil) with no
                // crash on either direction — the pass is the B1
                // crash-free one.
                sourcesHealthKick += 1
            }
        }
        runCatching {
            context.registerReceiver(receiver, filter)
        } // A refused registration (an exotic device policy) is non-fatal:
        // the per-open pass and the manual re-scan carry the health then.
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }
    // Scrub frames (F2-C3 wiring): the persisted toggle, read once at
    // composition and refreshed on every change — the previewQuality/
    // systemMonitor pattern. DEFAULT FALSE (ScrubFramesStore.DEFAULT): an
    // untouched project.json keeps the editor's seek drag byte-identical
    // to the pre-wiring behavior.
    var scrubFramesEnabled by remember { mutableStateOf(stores.scrubFrames.get()) }
    // App start: apply the persisted choice to the engine (the restart
    // lock, run once per composition entry — the previewQuality pattern
    // has no equivalent because the editor re-reads the store; THIS
    // value lives in a bridge static). Debug builds only — release
    // never calls the setter and the native default (on) is exactly the
    // pre-toggle behavior. The nativeAvailable guard keeps the JVM and
    // any lib-load failure safe (silently no-op, the wrapper's own
    // guard never fires from here).
    if (BuildConfig.DEBUG) {
        LaunchedEffect(Unit) {
            stores.previewStats.applyPersisted()
        }
    }
    // ---- Proxy runtime start (G3) ----
    // The flag keeps the first device leg dark (FeatureFlags' own contract:
    // the owner's morning run confirms the encode before the queue ever runs
    // by itself). While false the runtime exists (its constructor only swept
    // crash leftovers) but never starts: no build, no notification, and the
    // auto pass below never enqueues.
    // Follows the user's mode: Off stops/unqueues, Ask/Automatic start the runtime. The
    // app-start AUTO pass enqueues for Automatic only (Ask offers on import/open, never at launch).
    LaunchedEffect(proxyEffectiveMode) {
        if (proxyEffectiveMode == com.ritim.ritimcraw.proxy.ProxyMode.OFF) {
            proxyRuntime.stopAll()
        } else {
            proxyRuntime.start()
            stores.sources.all().forEach { rec ->
                proxyConsider(rec.fingerprint, com.ritim.ritimcraw.proxy.ProxyTrigger.START_SCAN)
            }
        }
    }
    // Status snapshot for every clip at start and when the library changes (the
    // per-event updates arrive through onStatusChanged).
    LaunchedEffect(sources.size, proxyEffectiveMode) {
        val fps = sources.map { it.fingerprint }
        val snap = withContext(Dispatchers.IO) { fps.associateWith { proxyRuntime.statusOf(it) } }
        snap.forEach { (fp, st) ->
            if (st == com.ritim.ritimcraw.proxy.ProxyStatus.None) proxyStatuses.remove(fp) else proxyStatuses[fp] = st
        }
    }
    // ---- Proxy storage page state (G3) ----
    // The pure feed over the runtime's cache + queue, recomputed on every
    // kick (a queue state change, a delete/clear). The state itself is a
    // plain snapshot — the storage page is not a live stream (the export
    // rows' own refresh cadence).
    var proxyStorageKick by remember { mutableStateOf(0) }
    val proxyStorageState by remember(proxyStorageKick) {
        mutableStateOf(
            com.ritim.ritimcraw.proxy.ProxyStorageFeed.state(
                cache = proxyRuntime.cache,
                queue = proxyRuntime.queue,
                capBytes = com.ritim.ritimcraw.proxy.PROXY_CAP_DEFAULT_BYTES,
                inUse = proxyRuntime.inUse,
                building = proxyRuntime.queue.buildingSource(),
            ),
        )
    }
    var destination by rememberSaveable { mutableStateOf(Destination.LIBRARY) }
    // EditorRoute is a data class — rememberSaveable cannot put it in a
    // Bundle (owner finding 2026-11-10: backgrounding the app with the
    // editor open crashed saving state). Only the sourceId string is saved;
    // the route object is derived from it.
    var editorSourceId by rememberSaveable { mutableStateOf<String?>(null) }
    val editorRoute: EditorRoute? = editorSourceId?.let { EditorRoute(it) }
    // The timeline route (spec TL-01): the same derived-route pattern —
    // a Boolean flag is rememberSaveable (rotation keeps the timeline
    // open), and the full-screen branch below composes TimelineScreen
    // exactly like the editor branch above.
    var timelineOpen by rememberSaveable { mutableStateOf(false) }
    // WP 1.5: the project the timeline opens on (the Projects screen always
    // sets it); null = the id-less path (share flow / legacy timeline row).
    var timelineProjectId by rememberSaveable { mutableStateOf<String?>(null) }
    // WP 5.9 (docs/HDR_DELIVERY.md): an HLG/PQ project on a device that cannot encode 10-bit HEVC HDR asks
    // BEFORE anything is queued: continue as 709 SDR (the queued snapshot says SDR) or cancel. Never a
    // silent SDR file. (delivery name, the SDR enqueue)
    var hdrFallbackAsk by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    hdrFallbackAsk?.let { (deliveryName, proceedSdr) ->
        AlertDialog(
            onDismissRequest = { hdrFallbackAsk = null },
            title = { Text(stringResource(R.string.timeline_hdr_unsupported_title)) },
            text = { Text(stringResource(R.string.timeline_hdr_unsupported_body, deliveryName)) },
            confirmButton = {
                TextButton(onClick = { hdrFallbackAsk = null; proceedSdr() }) {
                    Text(stringResource(R.string.timeline_hdr_unsupported_sdr))
                }
            },
            dismissButton = {
                TextButton(onClick = { hdrFallbackAsk = null }) {
                    Text(stringResource(R.string.timeline_hdr_unsupported_cancel))
                }
            },
        )
    }
    // The Device report route (owner spec 2026-11-14,
    // device_report_screen): the SAME full-screen pattern — a
    // rememberSaveable Boolean flag (rotation keeps the report open),
    // the branch below sits first in the chain (the most-pushed screen
    // wins), DeviceReportScreen owns its own back handling, and the
    // bottom-bar gate below hides the NavigationBar while it is open.
    var deviceReportOpen by rememberSaveable { mutableStateOf(false) }
    var licensesOpen by rememberSaveable { mutableStateOf(false) }
    // Settings → Updates (WP 12.2): the same full-screen route pattern.
    // The controller is process-wide (the app-level sheet and the screen
    // share it); the opt-in weekly check runs once per launch, off the main
    // thread, and only when the toggle is on (D14).
    var updatesOpen by rememberSaveable { mutableStateOf(false) }
    val updateController = remember { com.ritim.ritimcraw.update.UpdateController.get(context) }
    LaunchedEffect(Unit) { updateController.maybeWeeklyCheck() }
    // (WP 8.4) A saved APV codec (the timeline export reads the last sheet settings) needs this process's
    // APV verdict before a job plans: run the trial once now, off the main thread (cached after the first).
    LaunchedEffect(Unit) {
        if (android.os.Build.VERSION.SDK_INT >= com.ritim.ritimcraw.export.Apv.MIN_SDK &&
            ExportSettingsPrefs.load(context).codec == com.ritim.ritimcraw.export.ExportCodec.APV
        ) {
            com.ritim.ritimcraw.export.ApvTrialRunner.ensure(context)
        }
    }
    // Settings → AI models (WP 11.2): the same full-screen route pattern.
    var aiModelsOpen by rememberSaveable { mutableStateOf(false) }
    // The Sources route (brief 04 storage, A1): the SAME full-screen
    // pattern as the Device report — rememberSaveable Boolean (rotation
    // keeps the screen open), the branch below sits FIRST in the chain,
    // the screen owns its back handling, the nav gate below hides the
    // bar while it is open.
    var sourcesOpen by rememberSaveable { mutableStateOf(false) }
    // Settings' scroll position, hoisted HERE above the browse
    // Crossfade (spec device_report_screen: back from the report
    // RESTORES the Settings scroll). A rememberSaveable ScrollState
    // outlives the Crossfade's disposal of the SettingsScreen instance,
    // so returning re-composes the screen with its old position. The
    // saver keeps it across config changes too; a fresh process starts
    // at the top, as before.
    val settingsScroll = rememberSaveable(saver = ScrollState.Saver) { ScrollState(0) }
    // The device codec probe (the report's data source): hoisted HERE so
    // the Settings row's "{n} codecs" count and the report screen's list
    // are the SAME list, always in sync. The probe ran lazily inside
    // SettingsScreen's default before; hoisting moves the one
    // MediaCodecList walk to this composable's first composition (still
    // once per process, runCatching-guarded exactly as before — the JVM
    // and any probe failure degrade to an empty report).
    val codecReports = remember { runCatching { CodecProbe.probe() }.getOrDefault(emptyList()) }
    // Debug-only measurement harness state (PreviewMetrics): one run at a
    // time, kicked from Settings' Measure action.
    var measuring by remember { mutableStateOf(false) }
    var measureKick by remember { mutableStateOf(0) }
    // Debug-only GPU-vs-CPU per-control sweep (GradeParitySweep), same
    // one-at-a-time rule: it shares the `measuring` flag with Measure.
    var sweepKick by remember { mutableStateOf(0) }
    // Debug-only export A/B harness (ExportAbSweep, guide §A7, owner
    // request 2026-11-23): the same one-at-a-time rule and the same
    // `measuring` flag — the two harnesses never run concurrently.
    var exportAbKick by remember { mutableStateOf(0) }
    // Debug-only codec measurement (E1e, docs/E1E_CODEC_MEASURE_PLAN):
    // the uncapped-ceiling + VBR-drift run. The store's home is
    // files/codec-measure (debug data, never project.json); the report
    // state re-reads after each run so the Device report section and the
    // Settings row stay in sync. Progress rides `codecMeasureProgress`
    // (runs done of total) for the row's live label.
    val codecMeasureStore = remember {
        CodecMeasureStore(File(context.filesDir, "codec-measure").apply { mkdirs() })
    }
    // The runner's live flows, collected as Compose state: progress for the
    // Settings row's live label, the last persisted report for the Device
    // report section. The disk copy backfills the session start (a report
    // from a PREVIOUS run of this build shows before any new run starts).
    val codecMeasureProgress by CodecMeasurer.progress.collectAsState()
    // The runner's own busy flag, not the UI-local `measuring`: it survives an
    // Activity recreate (see CodecMeasurer.runningFlow).
    val codecMeasureRunning by CodecMeasurer.runningFlow.collectAsState()
    // WP 0.3: the device capability profile (files/device/capability.json).
    // Loaded / measured off the main thread only when the Device report
    // opens (one throwaway GL context the first time on a build); never on
    // a render or decode path.
    var capabilityProfile by remember {
        mutableStateOf<DeviceCapabilityProfile?>(DeviceCapabilityProfiles.cached())
    }
    LaunchedEffect(deviceReportOpen) {
        if (deviceReportOpen) {
            capabilityProfile = withContext(Dispatchers.IO) {
                runCatching { DeviceCapabilityProfiles.ensure(context) }.getOrNull()
            } ?: capabilityProfile
        }
    }
    // WP 13.1: the GPU parity suite's last report (process-wide cache, so a
    // reopened Device report shows it) and its one-at-a-time run flag. The
    // run is user-triggered from the Device report and stays off the main
    // thread (each case opens its own throwaway EGL context).
    var parityReport by remember { mutableStateOf<ParitySuiteReport?>(GpuParitySuite.latest()) }
    var parityRunning by remember { mutableStateOf(false) }
    var codecMeasureReport by remember {
        mutableStateOf(codecMeasureStore.latest(Build.FINGERPRINT ?: ""))
    }
    // A finished session swaps the persisted report in (the flow write
    // happens on the runner thread; the COLLECT here is the main-thread
    // seam) and releases the shared measuring flag.
    LaunchedEffect(Unit) {
        CodecMeasurer.lastReport.collect { report ->
            if (report != null) {
                codecMeasureReport = report
                measuring = false
                Toast.makeText(
                    context,
                    context.getString(R.string.settings_codec_measure_done),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }
    // Collection refresh (spec IN-12): the rotating cursor for the bounded
    // per-open pass — every Library open probes ALL degraded rows plus
    // CollectionRefresh.OK_BATCH healthy ones starting at this position,
    // so repeated opens sweep the whole catalog without a per-open spike
    // (ceil(n/5) opens cover it; the cursor wraps). rememberSaveable keeps
    // the position across config changes; a fresh process starts at 0.
    // The pull-to-refresh full sweep does NOT advance it (it probes
    // everything anyway).
    var refreshCursor by rememberSaveable { mutableStateOf(0) }
    // The pull-to-refresh indicator: true while the manual full sweep
    // runs (the pass is synchronous on the main dispatcher like every
    // other store call, so the flag brackets it for the indicator).
    var libraryRefreshing by remember { mutableStateOf(false) }

    // Library thumbnails + recorded stats (owner request 2026-11-11 §1):
    // one small PNG per clip id under files/thumbnails/, developed ONCE
    // from frame 0 with the neutral grade (the owner accepts the dark
    // look), plus the recorded dims/duration backfilled into the record.
    // The PNG writer is the same thin Android adapter the photo export
    // uses (Bitmap.compress); the generation pass runs entirely on the
    // shared preview engine thread through the editor's session seam.
    val thumbnailDir = remember { File(context.filesDir, "thumbnails").apply { mkdirs() } }
    val appCacheTargets = remember {
        AppCacheCleaner.Targets(
            cacheDirs = listOfNotNull(context.cacheDir, context.externalCacheDir).distinct(),
            imageStabDir = com.ritim.ritimcraw.engine.ImageStabAndroid.cacheDir(context.filesDir),
            thumbnailDir = thumbnailDir,
            exportDir = exportDir,
        )
    }
    var appCacheBytes by remember { mutableStateOf(0L) }
    var clearingAppCache by remember { mutableStateOf(false) }
    var appCacheKick by remember { mutableStateOf(0) }
    val thumbnailStore = remember { ThumbnailStore(thumbnailDir) }
    val thumbnails = remember {
        ClipThumbnails(
            store = thumbnailStore,
            pngWriter = BitmapPngWriter(),
        )
    }
    // Folder-browser pre-import previews (owner request 2026-11-15): the
    // document-keyed pass over the SAME store's separate folder namespace.
    // The one whole-browser bound: a SUSPENDING gate (the cell's
    // produceState producer runs on the MAIN dispatcher — a blocking
    // java.util.concurrent acquire would jank the UI thread while queued
    // cells wait), sized 2 so a 100+ video folder develops at most two
    // previews at once while the lazy grid feeds it only the composed
    // window. The retention cap keeps un-imported browsing from
    // accumulating forever: previews of files the owner never imports
    // are swept OLDEST-first past 300 (the import cleanup deletes the
    // imported one's file outright).
    val folderThumbnails = remember {
        FolderThumbnails(store = thumbnailStore, pngWriter = BitmapPngWriter())
    }
    val folderPreviewGate = remember { Semaphore(2) }
    val folderPreviewRetention = 300
    // How many missing thumbnails one Library open generates (bounded, so
    // a huge library opens instantly and fills in while the user looks).
    val thumbnailBatchLimit = 3
    // The thumbnail generation revision (owner finding 2026-11-14: after
    // rotating a clip, the Library icon stayed blank until the user
    // re-entered the editor — the async generation lands with NO record
    // change for an already-probed clip, so nothing recomposed the visible
    // row; the icon WAS regenerated on the current visit, the row just
    // never re-read the store): bumped after every generation pass; the
    // Library rows pin their thumbnailAt read to it (LibraryScreen's
    // thumbnailRevision param), so the freshly written PNG swaps in
    // placeholder -> icon on the CURRENT visit, in place.
    var thumbnailRevision by remember { mutableStateOf(0) }

    // Generates ONE clip's thumbnail + stats off the UI path and refreshes
    // the list when the record changed (the stats backfill rewrites the
    // persisted record, so the row's resolution/duration survive restarts).
    suspend fun generateThumbnail(source: MediaSource) {
        val uri = source.uri
        val kind = source.kind
        val mime = try {
            context.contentResolver.getType(Uri.parse(uri))
        } catch (e: Exception) {
            null
        }
        var probedOrientation = -1
        thumbnails.generate(
            ClipThumbnails.PendingClip(
                media = source,
                path = SourcePathDecision.decide(kind, mime),
                fdProvider = {
                    try {
                        context.contentResolver
                            .openFileDescriptor(Uri.parse(uri), "r")
                            ?.detachFd() ?: -1
                    } catch (e: Exception) {
                        -1
                    }
                },
                onOrientation = { probedOrientation = it },
                onStats = { w, h, frames, durationUs ->
                    val updated = stores.sources.backfillStats(
                        source.id, w, h, frames, "", durationUs,
                        containerOrientationDeg = probedOrientation,
                    )
                    if (updated != null && updated != source) {
                        sources = stores.sources.all()
                    }
                },
            )
        )
        // The pass may just have written the icon file (rotation change,
        // backfill, import, relink): bump the revision so the Library's
        // visible rows re-read the store and the icon swaps in place —
        // the stats refresh above only fires when the RECORD changed,
        // which an already-probed rotated clip's does not (owner finding
        // 2026-11-14). Harmless when nothing landed: the rows re-read the
        // same path and produceState keeps its key.
        thumbnailRevision++
    }

    // IN-13 Stage A: extracts the source's honest metadata record and
    // persists it into project.json's "metadata" section (keyed by
    // sourceId — the join with the sources section). WIRING ONLY: the
    // probe reads through the same seams the thumbnail path uses; a
    // failed read persists the honest all-UNKNOWN record, never blocks
    // the import, and the UI surface is a later stage's (the mission's
    // file boundary kept ui/library untouched).
    suspend fun probeMetadata(source: MediaSource) {
        // WP 2.2: audio / image facts live on the source record (their own probes).
        if (!com.ritim.ritimcraw.data.SourceKindRules.hasVideoMetadata(source.kind)) {
            if (com.ritim.ritimcraw.ui.library.SourceImportRunner.probeAndPersist(context, stores.sources, source) != null) {
                sources = stores.sources.all()
            }
            return
        }
        val uri = source.uri
        val record = MetadataExtractor().probe(
            source.id,
            source.kind,
            fdProvider = {
                try {
                    context.contentResolver
                        .openFileDescriptor(Uri.parse(uri), "r")
                        ?.detachFd() ?: -1
                } catch (e: Exception) {
                    -1
                }
            },
        )
        // The two file-level facts come from the repository seams, not
        // the container: the resolver's OpenableColumns.SIZE (-1 stays
        // UNKNOWN — never a zero) and the repository's own fingerprint.
        val recordWithFile = record.copy(
            fileSize = AndroidUriResolver(context).size(uri).takeIf { it >= 0 }
                ?.let { Field.known(it) }
                ?: record.fileSize,
            fileIdentity = source.fingerprint.ifBlank { null }
                ?.let { Field.known(it) }
                ?: record.fileIdentity,
        )
        stores.metadata.put(recordWithFile)
        // (2026-12-05 fix) Wire ClipLogProbe on encoded import/relink:
        // reads moov + head/tail via FileChannel, maps any decodable curve
        // (Apple Log 2 / Insta360 I-Log / GoPro GP-Log2) onto ClipInputProfile
        // ONLY when the clip is still at default AUTO (explicit user choices
        // in ClipInputProfileStore always win). Persisting here keeps Preview,
        // Proxy and Export in parity.
        if (source.kind == SourceKind.ENCODED) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openFileDescriptor(Uri.parse(uri), "r")?.use { pfd ->
                        java.io.FileInputStream(pfd.fileDescriptor).use { fis ->
                            val found = com.ritim.ritimcraw.engine.ClipLogProbe.readFromChannel(fis.channel)
                            val suggested = com.ritim.ritimcraw.data.ClipInputProfile.forNamedCurve(found.curve)
                            if (suggested != null &&
                                stores.inputProfiles.get(source.id) == com.ritim.ritimcraw.data.ClipInputProfile.AUTO
                            ) {
                                stores.inputProfiles.put(source.id, suggested)
                            }
                        }
                    }
                }
            }
        }
        // The clip's facts are known now: the proxy mode decides (enqueue / offer / nothing).
        proxyConsider(source.fingerprint, com.ritim.ritimcraw.proxy.ProxyTrigger.IMPORT)
    }

    // Enqueue feedback (owner finding 2026-11-10: Export MP4 gave NO
    // visible response — the job silently appeared only in the Exports
    // tab). The snackbar host lives on THIS Scaffold; the shell shows it
    // over whatever screen is composed, editor included.
    val exportSnackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    // WP 2.6: the relink sheet's device side; a rebound source refreshes like a Library relink (IN-16).
    val relinkIo = remember {
        com.ritim.ritimcraw.data.project2.RelinkIo(context, stores.sources) { rebound ->
            scope.launch {
                sources = stores.sources.all()
                generateThumbnail(rebound)
            }
            scope.launch { probeMetadata(rebound) }
        }
    }
    // WP 7.1: `.ritimproj` export/import on the Projects screen (docs/PROJECT_ARCHIVE.md).
    val projectArchiveHost = remember {
        com.ritim.ritimcraw.ui.projects.AndroidProjectArchiveHost(
            context = context,
            library = com.ritim.ritimcraw.data.project2.StoreArchiveLibrary(
                sources = stores.sources,
                luts = stores.luts,
                filmPacks = com.ritim.ritimcraw.film.FilmPackStore.inFilesDir(context.filesDir, AndroidUriResolver(context)),
                onChanged = { scope.launch { sources = stores.sources.all() } },
            ),
            appVersion = BuildConfig.VERSION_NAME,
            posterFile = { id -> thumbnailStore.fileFor(id) },
        )
    }
    val exportQueuedText = stringResource(R.string.export_queued_snackbar)
    // Ask mode: ONE small non-blocking prompt after an import settles (a short quiet
    // period lets a whole batch land first). Only still-eligible, not-yet-built clips
    // are counted; dismissing leaves them alone (not asked again this session).
    val proxyAskAction = stringResource(R.string.proxy_ask_action)
    LaunchedEffect(proxyAskPending.size) {
        if (proxyAskPending.isEmpty()) return@LaunchedEffect
        kotlinx.coroutines.delay(1500)
        val fps = proxyAskPending.toList().filter { fp ->
            com.ritim.ritimcraw.proxy.ProxyImportDecision.decide(
                mode = com.ritim.ritimcraw.util.FeatureFlags.effectiveProxyMode,
                trigger = com.ritim.ritimcraw.proxy.ProxyTrigger.IMPORT,
                clip = proxyRuntime.clipInfoOf(fp),
                busy = proxyRuntime.isBuiltOrQueued(fp),
            ) == com.ritim.ritimcraw.proxy.ProxyAction.ASK
        }
        if (fps.isEmpty()) {
            proxyAskPending.clear()
            return@LaunchedEffect
        }
        val text = context.resources.getQuantityString(R.plurals.proxy_ask_prompt, fps.size, fps.size)
        // A new clip landing while the prompt shows restarts this effect (the prompt
        // re-shows with the larger count); the pending list is only emptied once the
        // prompt was really shown and answered or dismissed.
        val result = exportSnackbar.showSnackbar(text, actionLabel = proxyAskAction, duration = SnackbarDuration.Long)
        proxyAsked.addAll(fps)
        proxyAskPending.removeAll(fps)
        if (result == SnackbarResult.ActionPerformed) {
            proxyRuntime.start()
            fps.forEach { proxyRuntime.maybeQueue(it) }
        }
    }
    // The Device report copy confirmation (spec device_report_screen):
    // the same shell snackbar, the same SHORT duration — the clipboard
    // write itself happens in the report screen's callback below.
    val reportCopiedText = stringResource(R.string.settings_device_report_copied)
    // The measurement JSON copy confirmation (E1e): the same seam.
    val measureJsonCopiedText = stringResource(R.string.settings_codec_measure_copied)
    // The system clipboard (the report's Copy button): LocalClipboardManager
    // is the plain Compose way — the app had no prior system-clipboard use
    // (GradeClipboard is an in-memory grade slot, not the system clipboard).
    val clipboardManager = LocalClipboardManager.current
    // The timeline's display name (TL-EX): v1 has one unnamed shared
    // timeline, so the honest name is the localized screen title. Used
    // for the export's output file name, the Exports row label, and the
    // job's snapshot name.
    val timelineTitleText = stringResource(R.string.timeline_export_name)
    // WP 1.3: the open timeline's lease (project session or the legacy
    // fallback). Opened when the route opens — the open waits for the
    // app-start migration — and released (flush + close, on the binding's
    // own scope so it outlives this composition) when it closes.
    val projectOpenFailedText = stringResource(R.string.project_open_failed)
    var timelineLease by remember {
        mutableStateOf<com.ritim.ritimcraw.data.project2.TimelineLease?>(null)
    }
    // WP 5.1 (D14, docs/CLIP_GRADE_SNAPSHOT.md): the library a timeline clip's
    // grade snapshot is copied from — the source's FULL v2 library grade, and
    // the LUT files that exist (a missing one is reported and bypassed).
    val libraryFilms = remember { com.ritim.ritimcraw.data.LibraryFilmStore.inFilesDir(context.filesDir) }
    val gradeLibrary = remember(stores) {
        com.ritim.ritimcraw.data.timeline.GradeLibrary.of(
            // WP 6.6: + the source's library film (a new clip snapshot starts with it).
            gradeFor = { id -> stores.grades.libraryGrade(id).copy(film = libraryFilms.get(id)) },
            lutExists = { id -> stores.luts.pathFor(id) != null },
        )
    }
    LaunchedEffect(timelineOpen) {
        if (timelineOpen) {
            if (timelineLease == null) {
                timelineLease = try {
                    timelineBinding.open(
                        timelineProjectId?.let { com.ritim.ritimcraw.data.project2.ProjectId.parse(it) },
                    )
                } catch (e: com.ritim.ritimcraw.data.project2.ProjectError) {
                    Log.w("RitimcrawProjects", "timeline project could not be opened", e)
                    timelineOpen = false
                    exportSnackbar.showSnackbar(projectOpenFailedText, duration = SnackbarDuration.Long)
                    null
                }
            }
        } else {
            timelineProjectId = null
            timelineLease?.let { lease ->
                timelineLease = null
                timelineBinding.releaseLater(lease, com.ritim.ritimcraw.data.project2.FlushPoint.SCREEN_EXIT)
            }
        }
    }
    // WP 1.3 flush policy: the app going to the background writes every open
    // project's pending edits NOW (the 500 ms debounce is not waited for).
    val lifecycleActivity = context as? androidx.activity.ComponentActivity
    DisposableEffect(lifecycleActivity) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) timelineBinding.flushAllLater()
        }
        lifecycleActivity?.lifecycle?.addObserver(observer)
        onDispose { lifecycleActivity?.lifecycle?.removeObserver(observer) }
    }
    fun enqueueFeedback() {
        // SHORT (not LONG): confirmation, not an error the user must read.
        scope.launch { exportSnackbar.showSnackbar(exportQueuedText, duration = SnackbarDuration.Short) }
    }

    // ---- Gyro .gcsv auto-match on import (owner request 2026-11-12, G1) ----
    // The granted gyro folder (Documents/MotionCam on the owner's
    // device) is queried for .gcsv logs after every video import; a
    // same-named log attaches through the SAME path as the editor's
    // manual attach (GyroStore.import -> jniGyroSyncProbe -> setGyro),
    // with the same probe-failure cleanup. The pure matching rule is
    // GyroMatcher (JVM-tested); the tree query is GyroTree
    // (device-gated, exercised by the owner on device).
    var gyroFolder by remember { mutableStateOf(stores.gyroFolder.get()) }
    var gyroAmbiguous by remember { mutableStateOf<Pair<MediaSource, List<GyroTree.GcsvDocument>>?>(null) }
    // ---- F-01 · Share / "Birlikte aç" import (report F-01, [R-T8]) ----
    // The share-driven import rides the SAME per-file pipeline the SAF
    // picker and the folder browser use (persistable-grant attempt +
    // repository import with the kind from the FILE's own bytes +
    // async thumbnail + metadata probe + gyro auto-match), with two
    // share-specific additions: (1) the persistable grant is BEST-EFFORT
    // (a share grant is transient by design — the SecurityException is
    // caught, and a clip whose grant really died surfaces as the
    // existing Access.LOST row with its re-link recovery, nothing new
    // invented); (2) a single VIDEO clip asks the editor-or-timeline
    // question the brief's UX names ("tek klip editörü / timeline'a
    // ekle") — multiple clips import straight to the library (the
    // timeline answer is per-clip from its own UI).
    // The PENDING request + the DIALOG state: pendingShare arrives from
    // MainActivity (cold start AND warm onNewIntent — the singleTop
    // contract); the import effect below consumes it off the main
    // thread (the sniff opens the shared stream); shareDialog holds the
    // successfully imported clip awaiting the editor/timeline choice.
    // S-CONF (owner request 2026-11-29): a TWO-OR-MORE share first asks
    // "add to library?" — pendingMultiShare holds that request (the
    // plain remember shape of shareDialog: forgettable across process
    // death, the same rule the single-clip dialog already runs under).
    var shareDialog by remember { mutableStateOf<MediaSource?>(null) }
    var pendingMultiShare by remember { mutableStateOf<ShareIntents.Request?>(null) }
    val shareOpenActionText = stringResource(R.string.share_snackbar_open)
    val shareMultiCancelledText = stringResource(R.string.share_multi_cancelled)
    // ---- DUP · the duplicate-ask dialog (owner request 2026-11-29) ----
    // The same file imported twice must ASK, never silently refresh: the
    // record's row stays as the user left it (skip) or refreshes from
    // the freshly picked document (overwrite). ONE dialog state serves
    // every import surface (SAF picker, share intake, folder single,
    // folder bulk): the pending import is parked as a LAMBDA, so each
    // surface writes its own continuation (thumbnail/probe/gyro/toast)
    // and the dialog just decides WHICH policy runs it. A degraded
    // (LOST/GONE) record never reaches this state — the caller imports
    // silently, the pick IS the re-link (spec IN-16, the fingerprint
    // match is that flow's own identity check). The plain remember
    // shape of shareDialog: forgettable across process death (the pick
    // itself would have to be re-made anyway).
    var pendingDuplicate by remember {
        mutableStateOf<Pair<MediaSource, (DuplicatePolicy) -> Unit>?>(null)
    }
    val duplicateKeptText = stringResource(R.string.import_duplicate_kept)
    val duplicateRefreshedText = stringResource(R.string.import_duplicate_refreshed)
    // The one-time folder offer: shown at most once per session, only
    // after an import that found no granted folder. rememberSaveable
    // keeps the dismissal across config changes; a fresh app start may
    // ask again (deliberate — the feature is invisible until granted).
    var gyroFolderHintShown by rememberSaveable { mutableStateOf(false) }
    val gyroAttachedText = stringResource(R.string.gyro_auto_attached)
    val importDoneText = stringResource(R.string.library_import_done)
    val gyroImportedWithText = stringResource(R.string.library_import_done_with_gyro)
    // The ONE rename entry (owner request 2026-11-26): renames the app name
    // AND the real .mcraw + .gcsv files; one short toast says what happened
    // when the file part did not go through. True when the app name changed.
    val renameClipWithFile: (String, String) -> Boolean = { id, name ->
        val result = stores.sources.renameWithFile(id, name, AndroidSourceFileRenamer(context))
        val messageRes = when (result.status) {
            RenameStatus.APP_ONLY -> R.string.rename_file_note_app_only
            RenameStatus.PARTIAL -> R.string.rename_file_partial
            RenameStatus.REFUSED_EXISTS -> R.string.rename_file_exists
            RenameStatus.REFUSED_SIDECAR_AMBIGUOUS -> R.string.rename_file_sidecar_ambiguous
            RenameStatus.REFUSED_SIDECAR_FAILED -> R.string.rename_file_sidecar_failed
            RenameStatus.REFUSED_INVALID -> R.string.rename_file_invalid
            else -> null
        }
        if (messageRes != null) {
            Toast.makeText(context, context.getString(messageRes), Toast.LENGTH_LONG).show()
        }
        result.accepted
    }
    val gyroFolderHintText = stringResource(R.string.gyro_folder_hint_snackbar)
    val gyroFolderPickText = stringResource(R.string.gyro_folder_hint_action)

    // The SAF tree picker (ACTION_OPEN_DOCUMENT_TREE): persists the
    // grant like the app's other SAF picks, then remembers the tree in
    // GyroFolderStore. Used by the Settings row and the import-time
    // hint's action.
    val gyroFolderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult // user backed out
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        } catch (e: SecurityException) {
            // Non-fatal: the query will fail and the import flow degrades
            // to silent no-attach, the same contract as a lost clip grant.
        }
        stores.gyroFolder.put(uri.toString())
        gyroFolder = uri.toString()
    }

    // The SOURCES tree picker (brief 04 storage, A2/B2): ONE launcher
    // serves both the add-source flow and the re-select recovery — a
    // landed pick is the same event either way. The grant is taken
    // READ+WRITE first (A2: the write half keeps clip renames working
    // through this folder; the folder-import picker's exact fallback to
    // read-only when the provider refuses), then the pick routes
    // through [SourceHealth.rebindTarget]: a re-select of a SAVED
    // folder re-binds THAT record (B2: no copy, the name and type stay)
    // while a NEW folder adds a record named by its folder segment.
    // The kind question (Cihaz/Harici) rides the pick's own volume
    // story: a tree on the primary volume is DEVICE, anything else
    // (a USB SSD, an SD card) is EXTERNAL — [SourcePickRules.kindOf].
    var sourcePickPendingKind by remember { mutableStateOf(SourceKind2.DEVICE) }
    val sourceAddedText = stringResource(R.string.sources_added)
    val sourceDuplicateText = stringResource(R.string.sources_duplicate)
    val sourcePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult // user backed out
        val picked = uri.toString()
        // READ+WRITE with the read-only fallback (the folder-import
        // picker's exact shape — A2 asks for both).
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (e: SecurityException) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            } catch (e2: SecurityException) {
                // Non-fatal: the health pass will surface the honest
                // NO_PERMISSION row (the re-select recovery exists).
            }
        }
        val before = stores.importSources.all()
        val rebind = SourceHealth.rebindTarget(picked, before) { it.uri }
        if (rebind != null) {
            // B2: the same folder re-granted — the record (name, kind)
            // survives; the refresh below flips its status back.
            Toast.makeText(context, sourceAddedText, Toast.LENGTH_SHORT).show()
        } else {
            val kind = com.ritim.ritimcraw.ui.settings.SourcePickRules.kindOf(picked)
            val name = SourceStore.legacyName(picked)
                .takeIf { it.isNotBlank() } ?: picked
            stores.importSources.add(SourceRecord(uri = picked, name = name, kind = kind))
            Toast.makeText(context, sourceAddedText, Toast.LENGTH_SHORT).show()
        }
        savedSources = stores.importSources.all()
        sourcesHealthKick += 1 // re-probe the refreshed list now
    }

    /**
     * Attaches [gcsvUri] to [source] through the exact editor attach
     * path (gyro Phase 5): GyroStore.import (fingerprint dedupe + app-
     * private copy) -> jniGyroSyncProbe on the clip's fd -> setGyro. A
     * probe failure removes the imported entry again (the library never
     * holds an unusable log) and reports nothing — the auto-match must
     * never fail an import that succeeded. Returns true when attached.
     */

    suspend fun resolveGcsvOrientation(
        source: MediaSource,
        matchName: String,
        prelistedLogs: List<GyroTree.GcsvDocument>? = null,
    ): MediaSource {
        if (source.kind != SourceKind.MCRAW) return source
        if (source.manualRotationDeg != 0) return source
        if (matchName.isBlank()) return source
        val folders = GcsvOrientation.candidateFolders(importFolder, gyroFolder)
        val delta = withContext(Dispatchers.IO) {
            val matchedDoc = if (prelistedLogs != null) {
                when (val m = GyroMatcher.match(matchName, prelistedLogs.map { it.displayName })) {
                    is GyroMatcher.Match.One -> prelistedLogs.firstOrNull { it.displayName == m.name }
                    else -> null
                }
            } else {
                var found: GyroTree.GcsvDocument? = null
                for (folder in folders) {
                    val logs = try {
                        GyroTree.listGcsv(context, folder)
                    } catch (_: Exception) {
                        continue
                    }
                    when (val m = GyroMatcher.match(matchName, logs.map { it.displayName })) {
                        is GyroMatcher.Match.One -> {
                            found = logs.firstOrNull { it.displayName == m.name }
                            if (found != null) break
                        }
                        else -> Unit
                    }
                }
                found
            } ?: return@withContext -1
            val gcsvPrefix = try {
                context.contentResolver.openInputStream(Uri.parse(matchedDoc.uri))?.use { input ->
                    GcsvOrientation.readPrefix(input)
                }
            } catch (_: Exception) {
                null
            }
            if (gcsvPrefix.isNullOrBlank()) return@withContext -1
            val fd = try {
                context.contentResolver
                    .openFileDescriptor(Uri.parse(source.uri), "r")
                    ?.detachFd() ?: -1
            } catch (_: Exception) {
                -1
            }
            if (fd < 0) return@withContext -1
            try {
                NativeSource.jniGcsvGravityDelta(fd, gcsvPrefix)
            } catch (_: Throwable) {
                -1
            } finally {
                runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
            }
        }
        val newRotation = GcsvOrientation.decideManualRotation(source.manualRotationDeg, delta)
            ?: return stores.sources.get(source.id) ?: source
        val updated = stores.sources.setManualRotation(source.id, newRotation)
        if (updated != null) {
            thumbnailStore.remove(source.id)
            sources = stores.sources.all()
            return updated
        }
        return source
    }
    fun autoAttachGyro(source: MediaSource, gcsvUri: String, fallbackName: String): Boolean {
        return try {
            val imported = stores.gyros.import(gcsvUri, fallbackName)
            val path = stores.gyros.pathFor(imported.id)
            if (path == null) {
                stores.gyros.remove(imported.id)
                false
            } else {
                val fd = try {
                    context.contentResolver
                        .openFileDescriptor(Uri.parse(source.uri), "r")
                        ?.detachFd() ?: -1
                } catch (e: Exception) {
                    -1
                }
                if (fd < 0) {
                    stores.gyros.remove(imported.id)
                    false
                } else {
                    try {
                        val probe = NativeSource.jniGyroSyncProbe(fd, path)
                        runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
                        if (probe == null || probe.size < 5) {
                            stores.gyros.remove(imported.id)
                            false
                        } else {
                            val updated = stores.sources.setGyro(source.id, imported.id)
                            updated != null
                        }
                    } catch (e: Exception) {
                        runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
                        stores.gyros.remove(imported.id)
                        false
                    }
                }
            }
        } catch (e: Exception) {
            // A failed tree read, a vanished document, an import error:
            // the auto-match is best-effort and never blocks the import.
            false
        }
    }

    /**
     * Runs after EVERY successful video import: no granted folder and
     * the hint not yet shown -> offer the folder pick once (a
     * dismissible snackbar action, never a blocking dialog); folder
     * granted -> query its .gcsv children and match. One match
     * auto-attaches (the caller folds the outcome into the import
     * toast); two or more open the ambiguity dialog; zero stays
     * silent (the rule is exact-or-nothing — a wrong .gcsv silently
     * stabilizes with wrong data, so attaching nothing is the right
     * outcome).
     *
     * Returns whether a gyro log ended up attached — the import
     * announcement (owner request 2026-11-12: system toasts, ONE
     * combined message) reads it to pick "Video imported · with gyro
     * data" over the plain "Video imported". An ALREADY-attached clip
     * (a re-import of a clip the editor attached one to) reports
     * true: the auto-match never overwrites an existing attachment
     * and the hint never fires for it, but the data IS on the clip.
     */
    fun autoMatchGyro(source: MediaSource): Boolean {
        // Gyro stabilization is paused (owner decision 2026-11-23,
        // FeatureFlags.GYRO_STABILIZATION_ENABLED): no folder hint, no
        // GyroTree query, no GyroMatcher, no jniGyroSyncProbe at import.
        if (!StabilizationGate.gyroWorkAllowed()) return false
        if (!com.ritim.ritimcraw.data.SourceKindRules.canAttachGyro(source.kind)) return false // WP 2.2
        if (source.gyroId.isNotBlank()) return true
        val folder = gyroFolder
        if (folder == null) {
            if (!gyroFolderHintShown) {
                gyroFolderHintShown = true
                scope.launch {
                    if (
                        exportSnackbar.showSnackbar(
                            gyroFolderHintText,
                            actionLabel = gyroFolderPickText,
                            duration = SnackbarDuration.Long,
                        ) == SnackbarResult.ActionPerformed
                    ) {
                        gyroFolderPicker.launch(null)
                    }
                }
            }
            return false
        }
        val logs = try {
            GyroTree.listGcsv(context, folder)
        } catch (e: Exception) {
            // Dropped grant or unreachable provider: degrade to silent
            // no-attach (the same contract as a lost clip grant).
            return false
        }
        when (val m = GyroMatcher.match(source.displayName, logs.map { it.displayName })) {
            is GyroMatcher.Match.One -> {
                val doc = logs.first { it.displayName == m.name }
                if (autoAttachGyro(source, doc.uri, doc.displayName)) {
                    sources = stores.sources.all()
                    return true
                }
            }
            is GyroMatcher.Match.Ambiguous ->
                gyroAmbiguous = source to logs.filter { it.displayName in m.names }
            GyroMatcher.Match.None -> Unit // silent: no log matches this clip
        }
        return false
    }

    // DONE rows open on tap (owner request 2026-11-11 §1). The DECISION is
    // ExportOpen (JVM-tested): the job's own media-store row first, the
    // app's own copy through FileProvider when the publish failed, nothing
    // when neither exists. This adapter only dispatches intents — the
    // device-gated half, like MediaStorePublisher.
    val openMissingText = stringResource(R.string.exports_open_missing_body)

    // ---- DUP · the duplicate gate (owner request 2026-11-29) ----
    // Every import surface runs the SAME rule before its repository
    // import: fingerprint the picked document (IO — the repository's own
    // identity, SHA-256 of the first 1 MiB + size) and look for an
    // existing record.
    //  - No match, or the document cannot be read: null — the caller
    //    imports plainly (the import itself reports a failure honestly).
    //  - A DEGRADED match (LOST/GONE): non-null, and the caller imports
    //    SILENTLY with today's refresh behavior; the pick IS the re-link
    //    (spec IN-16: the fingerprint match is that flow's own identity
    //    check, so asking "keep or overwrite" for a row the user is
    //    actively repairing would be noise, and the answer would always
    //    be "re-link me").
    //  - An OK match: non-null — the caller parks the RECORD in
    //    [pendingDuplicate] and the dialog asks. The fingerprint pass is
    //    charged on the IO dispatcher (a 1 MiB provider read — the same
    //    cost the import itself pays seconds later, never on the main
    //    thread).
    suspend fun findDuplicateOnIo(uri: String): MediaSource? =
        withContext(Dispatchers.IO) { stores.sources.findDuplicate(uri) }

    // ---- DUP · the SAF picker's import runner (the duplicate-ask
    // continuation, owner request 2026-11-29) ----
    // The single-file picker's whole import pipeline, factored so the
    // duplicate dialog's answer runs the EXACT code the pick always ran:
    // repository import, then the async thumbnail + metadata probe +
    // the combined import toast. [policy] null = the non-ask case (the
    // default REFRESH, today's behavior); REFRESH = the user's
    // "Update" answer; KEEP = the user's "keep the library copy" — a
    // pure no-op on the record (no import call at all, so no thumbnail
    // regeneration, no probe, no "imported" toast: the dialog's own
    // "Already in the library" snackbar is the whole answer). The
    // result is the callback's own contract (the screen shows only the
    // FAILURE — the success toast is this path's own, the 2026-11-12
    // rule that rides the gyro answer).
    fun importPickedClip(uri: String, policy: DuplicatePolicy?): Result<MediaSource> {
        return try {
            if (policy == DuplicatePolicy.KEEP) {
                // The record as it stands: the skip answer changed nothing.
                val kept = stores.sources.findDuplicate(uri)
                return if (kept != null) Result.success(kept) else Result.failure(
                    IllegalStateException("duplicate vanished"),
                )
            }
            val imported = if (policy == null) {
                stores.sources.import(uri)
            } else {
                stores.sources.import(uri, SourceKind.MCRAW, policy)
            }
            sources = stores.sources.all()
            scope.launch {
                val resolved = resolveGcsvOrientation(imported, imported.displayName)
                generateThumbnail(resolved)
            }
            // IN-13: the metadata probe runs after the import, alongside
            // the thumbnail — it never blocks the import announcement
            // and persists its own section.
            scope.launch { probeMetadata(imported) }
            // Import success is a system TOAST, not a snackbar (owner
            // request 2026-11-12): a plain confirmation needs no tap and
            // no layout space, and firing it HERE — after the auto-match
            // resolves — lets ONE combined message name the gyro data
            // when it attached.
            scope.launch {
                val withGyro = autoMatchGyro(imported)
                Toast.makeText(
                    context,
                    when (imported.kind) { // WP 2.2: the honest kind word
                        SourceKind.AUDIO -> context.getString(R.string.library_import_done_audio)
                        SourceKind.IMAGE -> context.getString(R.string.library_import_done_image)
                        else -> if (withGyro) gyroImportedWithText else importDoneText
                    },
                    Toast.LENGTH_SHORT,
                ).show()
            }
            Result.success(imported)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ---- DUP · the folder single-file import runner (the duplicate-ask
    // continuation, owner request 2026-11-29) ----
    // The folder browser's single-file pipeline, factored the same way
    // [importPickedClip] factors the picker's: the repository import,
    // the pre-import preview cleanup, the edited-name rename LAST (the
    // surviving-name contract), then the async thumbnail + probe + the
    // combined import toast. [policy] KEEP is the user's "keep the
    // library copy" — a pure no-op (no import, no rename, no preview
    // cleanup, no async work: the record keeps the user's edits).
    fun importFolderClip(
        uri: String,
        kind: SourceKind,
        editedName: String?,
        policy: DuplicatePolicy?,
    ): Result<MediaSource> {
        return try {
            if (policy == DuplicatePolicy.KEEP) {
                // The record as it stands: the skip answer changed nothing
                // (not even the user's rename — the library copy IS the
                // answer).
                val kept = stores.sources.findDuplicate(uri)
                return if (kept != null) Result.success(kept) else Result.failure(
                    IllegalStateException("duplicate vanished"),
                )
            }
            val imported = if (policy == null) {
                stores.sources.import(uri, kind)
            } else {
                stores.sources.import(uri, kind, policy)
            }
            val matchName = imported.displayName
            thumbnailStore.removeFolder(uri)
            if (editedName != null) {
                // App name ONLY, deliberately not the file rename: the
                // gcsv orientation and gyro matches below look the .gcsv
                // up by the file name AS IMPORTED, and renaming the file
                // (and its sidecar) here would race those lookups and
                // the probes that still hold the old uri.
                stores.sources.rename(imported.id, editedName)
            }
            sources = stores.sources.all()
            val current = stores.sources.get(imported.id) ?: imported
            scope.launch {
                val resolved = resolveGcsvOrientation(current, matchName)
                generateThumbnail(resolved)
            }
            scope.launch { probeMetadata(imported) }
            scope.launch {
                val withGyro = autoMatchGyro(imported)
                Toast.makeText(
                    context,
                    if (withGyro) gyroImportedWithText else importDoneText,
                    Toast.LENGTH_SHORT,
                ).show()
            }
            Result.success(imported)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ---- DUP · the folder BULK import runner (the duplicate-ask
    // continuation, owner request 2026-11-29) ----
    // The folder browser's batch pipeline, factored so a duplicate ASK
    // can park the REST of the batch behind the dialog: the first
    // OK-record fingerprint match stops the loop, and the answer's
    // continuation re-runs this runner on the REMAINING docs with the
    // chosen policy folded into the batch's own counters (the outcome
    // the browser summarizes is always the WHOLE batch's). A degraded
    // match (the re-link case) and no match import straight away — the
    // per-file honest-failure contract is untouched. [policy] is the
    // answer for the PARKED document only; null = this invocation is
    // not a parked continuation (every doc decides for itself).
    fun runBulkFolderImport(
        docs: List<VideoTree.VideoDocument>,
        policy: DuplicatePolicy?,
    ): BulkImportOutcome {
        var importedCount = 0
        var failedCount = 0
        var firstError: Throwable? = null
        val batchGcsvLogs: List<GyroTree.GcsvDocument>? =
            GcsvOrientation.candidateFolders(importFolder, gyroFolder)
                .flatMap { folder ->
                    try {
                        GyroTree.listGcsv(context, folder)
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
                .distinctBy { it.displayName }
                .takeIf { it.isNotEmpty() }
        for (doc in docs) {
            try {
                // The per-file persistable grant: the clip survives
                // reboots even if the tree grant is later revoked. A
                // SecurityException is non-fatal (the collection refresh
                // surfaces a lost row if the grant really is needed) —
                // the import attempt still runs.
                try {
                    context.contentResolver.takePersistableUriPermission(
                        Uri.parse(doc.uri),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                } catch (e: SecurityException) {
                    // Non-fatal: same contract as the single-file picker.
                }
                // DUP: the parked document's answer rides [policy]; the
                // docs AFTER it ask again only when they are their own
                // duplicates (one question at a time, the batch waits).
                val duplicate =
                    if (policy == null) stores.sources.findDuplicate(doc.uri) else null
                if (ImportDuplicateRule.shouldAsk(duplicate) && duplicate != null) {
                    val index = docs.indexOf(doc)
                    pendingDuplicate = duplicate to
                        { answer ->
                            val outcome =
                                runBulkFolderImport(listOf(doc), answer)
                            importedCount += outcome.imported
                            failedCount += outcome.failed
                            if (firstError == null) firstError = outcome.firstError
                            // The batch continues after the answer —
                            // the browser's ONE summary shows once.
                            val rest = runBulkFolderImport(
                                docs.drop(index + 1),
                                null,
                            )
                            importedCount += rest.imported
                            failedCount += rest.failed
                            if (firstError == null) firstError = rest.firstError
                        }
                    // The parked batch returns its progress so far — the
                    // browser's summary lands once the whole batch
                    // (including the parked remainder) is done; the
                    // returned outcome is provisional until then, which is
                    // fine: the browser shows the summary snackbar, the
                    // counts only grow.
                    return BulkImportOutcome(importedCount, failedCount, firstError)
                }
                if (policy == DuplicatePolicy.KEEP) {
                    // The skip answer: the record stays as it stands —
                    // no import call (so nothing moves), no async work,
                    // no preview cleanup, and the file does not count as
                    // imported (the batch's summary stays honest).
                    continue
                }
                val imported = stores.sources.import(
                    doc.uri,
                    VideoTree.kindFor(doc.displayName),
                    policy ?: DuplicatePolicy.REFRESH,
                )
                // The success cleanup: the id-keyed icon supersedes the
                // pre-import preview (no-op when none existed).
                thumbnailStore.removeFolder(doc.uri)
                sources = stores.sources.all()
                val docName = doc.displayName
                scope.launch {
                    val resolved = resolveGcsvOrientation(
                        imported,
                        docName,
                        prelistedLogs = batchGcsvLogs,
                    )
                    generateThumbnail(resolved)
                }
                scope.launch { probeMetadata(imported) }
                // Quiet per-file: the gyro match still runs (it attaches
                // whatever it finds without a toast); the browser's ONE
                // summary names the batch's verdict.
                scope.launch { autoMatchGyro(imported) }
                importedCount++
            } catch (e: Exception) {
                failedCount++
                if (firstError == null) firstError = e
            }
        }
        return BulkImportOutcome(importedCount, failedCount, firstError)
    }

    // ---- WP 2.3 · the folder flow's seams, ONE pipeline for the Library's
    // folder browser and the timeline media panel's Folder tab ----
    // Single file: the duplicate ask (an OK-record fingerprint match parks the
    // import behind the dialog; the parked continuation re-runs the exact
    // folder pipeline with the chosen policy, rename LAST), else the import.
    fun importOneFromFolder(uri: String, kind: SourceKind, editedName: String?): Result<MediaSource> {
        val duplicate = stores.sources.findDuplicate(uri)
        return if (ImportDuplicateRule.shouldAsk(duplicate) && duplicate != null) {
            pendingDuplicate = duplicate to
                { policy ->
                    importFolderClip(uri, kind, editedName, policy)
                }
            Result.success(duplicate)
        } else {
            importFolderClip(uri, kind, editedName, null)
        }
    }

    // The folder browser's delete-from-disk (owner request 2026-11-28), shared
    // by the Library's browser and the media panel's Folder tab.
    fun deleteFromFolder(
        targets: List<com.ritim.ritimcraw.ui.library.FolderDeleteTarget>,
    ): com.ritim.ritimcraw.ui.library.FolderDeleteOutcome {
        return com.ritim.ritimcraw.ui.library.FolderDelete.apply(
            targets = targets,
            remover = { uri ->
                // SAF's own delete (the CinemaDngFolder.deleteChild call
                // shape): throws SecurityException on a read-only grant (the
                // browser's re-pick recovery message keys on it). A false
                // return (a provider that refused without throwing) maps to an
                // IOException so every failure is an exception for the batch
                // counter.
                val deleted = android.provider.DocumentsContract.deleteDocument(
                    context.contentResolver,
                    Uri.parse(uri),
                )
                if (!deleted) {
                    throw java.io.IOException("provider refused $uri")
                }
            },
            removeRecords = { ids ->
                com.ritim.ritimcraw.data.ClipDeletion.delete(
                    ids = ids,
                    sources = stores.sources,
                    grades = stores.grades,
                    thumbnails = thumbnailStore,
                    imageStab = imageStabService,
                )
                sources = stores.sources.all()
            },
            // The document-keyed pre-import preview dies with the file (a
            // no-op when none was persisted).
            cleanupPreview = { uri ->
                thumbnailStore.removeFolder(uri)
            },
        )
    }

    // A landed folder pick: release the OLD grant under FolderFlow's guard
    // (the import and gyro folders are often the SAME tree), persist the new
    // tree, and keep the last-used bookkeeping.
    fun onImportFolderPicked(oldUri: String?, newUri: String) {
        FolderFlow.grantToRelease(oldUri, newUri, gyroFolder)
            ?.let { uri ->
                runCatching {
                    context.contentResolver
                        .releasePersistableUriPermission(
                            Uri.parse(uri),
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                        )
                }
            }
        stores.importFolder.put(newUri)
        importFolder = newUri
        lastUsedSource = newUri
    }

    // The folder browser's pre-import preview: the bounded generation pass
    // and the retention sweep riding it (the only moment the namespace grows).
    suspend fun generateFolderPreview(uri: String, displayName: String) {
        folderThumbnails.preview(
            uri = uri,
            displayName = displayName,
            fdProvider = {
                try {
                    context.contentResolver
                        .openFileDescriptor(Uri.parse(uri), "r")
                        ?.detachFd() ?: -1
                } catch (e: Exception) {
                    -1
                }
            },
            gate = folderPreviewGate,
        )
        withContext(Dispatchers.IO) {
            thumbnailStore.trimFolder(folderPreviewRetention)
        }
    }

    // ---- F-01 · the share import runner (the SAF picker's exact
    // per-file pipeline, driven by the intent instead of the picker) ----
    // Runs once per pendingShareKick (MainActivity bumps it on every
    // cold-start AND warm delivery), off the main dispatcher (the sniff
    // opens the shared stream — a binder + provider read), then lands
    // back on the main scope for the store writes and the UI state.
    // Per file: the persistable-grant attempt (best-effort — a share
    // grant is transient by design; the catch is the picker paths' own
    // contract), the byte sniff, the repository import with the sniff's
    // own kind (never the mime hint), and the async thumbnail + probe +
    // gyro auto-match the picker path launches. A file the sniff
    // rejects (a photo, a text file through the octet-stream back
    // door) is honestly counted as rejected — never imported to fail
    // at open. V-3 evidence: every share logs its action, type,
    // provider authority, display name, size, sniff verdict and
    // accept decision under ritim-share (debug builds; technical
    // fields only).
    // S-CONF (owner request 2026-11-29): a request with TWO OR MORE
    // uris no longer imports straight away — the pure rule
    // (ShareIntents.multiShareConfirmation, JVM-tested) hands the
    // count to the confirmation dialog below, the loop itself only
    // runs after the answer (or immediately for a single-file share,
    // which keeps today's behavior untouched). Cancel imports NOTHING
    // — not even a sniff: the confirm gate sits BEFORE the loop.
    suspend fun runShareImport(request: ShareIntents.Request) {
        val resolver = AndroidUriResolver(context)
        var importedCount = 0
        var rejectedCount = 0
        var firstImported: MediaSource? = null
        for (uri in request.uris) {
            // The persistable grant attempt: share grants are transient,
            // so the SecurityException is EXPECTED and caught (the
            // LibraryScreen picker's exact contract). A grant that
            // really is needed later surfaces as the existing
            // Access.LOST row with its re-link recovery.
            try {
                context.contentResolver.takePersistableUriPermission(
                    Uri.parse(uri),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            } catch (e: SecurityException) {
                // Non-fatal by design — see above.
            }
            // The byte gate: the file's own head decides, never the
            // intent's mime hint. Provider failures read as UNKNOWN
            // (a share the provider already refused to open is
            // honestly rejected, never a crash).
            val sniffed = withContext(Dispatchers.IO) {
                try {
                    val head = ByteArray(ShareIntents.SNIFF_HEAD_BYTES)
                    var read = 0
                    resolver.open(uri).use { input ->
                        while (read < head.size) {
                            val n = input.read(head, read, head.size - read)
                            if (n < 0) break
                            read += n
                        }
                    }
                    ShareIntents.sniff(head.copyOf(read), resolver.size(uri))
                } catch (e: Throwable) {
                    ShareIntents.Sniff.UNKNOWN
                }
            }
            val name = try {
                resolver.displayName(uri)
            } catch (e: Throwable) {
                null
            }
            val sniffedKind = ShareIntents.kindFor(sniffed, name)
            // WP 2.2: an audio file must pass the WP 4.7 probe (AudioImportAdvice).
            val kind = if (sniffedKind == SourceKind.AUDIO &&
                com.ritim.ritimcraw.ui.library.SourceImportRunner.gate(context, uri) !is com.ritim.ritimcraw.data.ImportGateVerdict.Accept
            ) null else sniffedKind
            val size = try {
                resolver.size(uri)
            } catch (e: Throwable) {
                -1L
            }
            ShareLog.i(
                "share action=${request.action} type=${request.mime ?: "-"} " +
                    "uri=$uri name=${name ?: "-"} size=$size " +
                    "sniff=${sniffed.name} accepted=${kind != null}",
            )
            if (kind == null) {
                rejectedCount++
                continue
            }
            // DUP (owner request 2026-11-29): an OK-record fingerprint
            // match parks THIS file's import behind the duplicate dialog
            // (the user answers keep-or-overwrite); a degraded match
            // (the re-link case) and no match import straight away. The
            // parked continuation runs this file's whole per-file
            // pipeline and then the REMAINING files as a fresh share
            // request (which brings its own announcement) — the parked
            // file's count lives inside the continuation's own scope,
            // so the outer loop's announcement is skipped entirely (the
            // return below): one question at a time, one honest
            // announcement per request, the S-CONF confirmation's own
            // one-dialog-at-a-time state.
            val duplicate = findDuplicateOnIo(uri)
            if (ImportDuplicateRule.shouldAsk(duplicate) && duplicate != null) {
                val remaining = request.uris.drop(request.uris.indexOf(uri) + 1)
                pendingDuplicate = duplicate to
                    { policy ->
                        scope.launch {
                            // The skip answer is a pure no-op on the record
                            // (no import call — nothing moves, no async
                            // work); the refresh answer runs this file's
                            // whole per-file pipeline. BOTH answers let the
                            // remaining files continue as a fresh request
                            // (which brings its own announcement).
                            if (policy != DuplicatePolicy.KEEP) {
                                try {
                                    val imported = stores.sources.import(uri, kind, policy)
                                    sources = stores.sources.all()
                                    scope.launch {
                                        val resolved =
                                            resolveGcsvOrientation(
                                                imported,
                                                imported.displayName,
                                            )
                                        generateThumbnail(resolved)
                                    }
                                    scope.launch { probeMetadata(imported) }
                                    scope.launch { autoMatchGyro(imported) }
                                    // The parked file's OWN announcement:
                                    // the last file of the share gets the
                                    // editor-or-timeline question on
                                    // overwrite (the single-import shape).
                                    if (remaining.isEmpty() &&
                                        policy == DuplicatePolicy.REFRESH &&
                                        com.ritim.ritimcraw.data.SourceKindRules.opensEditor(imported.kind)
                                    ) {
                                        shareDialog = imported
                                    }
                                } catch (e: Exception) {
                                    // The provider refused the open
                                    // mid-import (a revoked grant, a gone
                                    // document): honestly rejected — the
                                    // honest row exists only for files
                                    // that imported.
                                    if (remaining.isEmpty()) {
                                        exportSnackbar.showSnackbar(
                                            context.getString(
                                                R.string.share_imported_none, 1,
                                            ),
                                            duration = SnackbarDuration.Short,
                                        )
                                    }
                                }
                            }
                            // The remaining files continue after EITHER
                            // answer (and after a refresh failure) — a
                            // skipped duplicate never strands the batch.
                            if (remaining.isNotEmpty()) {
                                runShareImport(
                                    ShareIntents.Request(
                                        action = request.action,
                                        mime = request.mime,
                                        uris = remaining,
                                    )
                                )
                            }
                        }
                    }
                return@runShareImport
            }
            try {
                val imported = stores.sources.import(uri, kind)
                sources = stores.sources.all()
                if (firstImported == null) firstImported = imported
                importedCount++
                // The async pass the picker path launches (the import
                // never blocks on the develop — owner request
                // 2026-11-11 §1); the gyro auto-match rides the same
                // best-effort contract.
                scope.launch {
                    val resolved = resolveGcsvOrientation(imported, imported.displayName)
                    generateThumbnail(resolved)
                }
                scope.launch { probeMetadata(imported) }
                scope.launch { autoMatchGyro(imported) }
            } catch (e: Exception) {
                // The provider refused the open mid-import (a revoked
                // grant, a gone document): honestly rejected — the
                // honest row exists only for files that imported.
                rejectedCount++
            }
        }
        // The announcement: ONE combined message for the whole share
        // (the folder import's summary shape). A single successful
        // import opens the editor-or-timeline dialog (any kind — an
        // MCRAW burst still gets the honest question); anything else
        // announces through the shell snackbar (the enqueue feedback's
        // surface — it shows over whatever screen is composed).
        // WP 2.2: the editor-or-timeline question is for video only.
        val single = if (importedCount == 1 && rejectedCount == 0) {
            firstImported?.takeIf { com.ritim.ritimcraw.data.SourceKindRules.opensEditor(it.kind) }
        } else {
            null
        }
        if (single != null) {
            shareDialog = single
        } else {
            val total = importedCount + rejectedCount
            val text = when {
                importedCount == 0 ->
                    context.getString(R.string.share_imported_none, rejectedCount)
                importedCount == 1 && total == 1 ->
                    context.getString(R.string.share_imported_one)
                rejectedCount == 0 ->
                    context.getString(R.string.share_imported_many, importedCount)
                else ->
                    context.getString(R.string.share_imported_partial, importedCount, rejectedCount)
            }
            exportSnackbar.showSnackbar(text, duration = SnackbarDuration.Short)
        }
    }

    // S-CONF · the intake gate: single-file shares (and any request the
    // pure rule does not flag) run the import loop immediately — the
    // exact pre-S-CONF behavior; a multi-file share parks itself in
    // pendingMultiShare and waits for the dialog's answer. The gate
    // sits BEFORE the loop, so a cancelled share never reads a byte
    // through the import path (no sniff, no grant attempt, no import).
    // A share arriving while a confirmation is pending REPLACES it —
    // the pendingMultiShare = null in the single-file branch closes the
    // stale dialog (the newest request wins; one pending question at a
    // time is the honest state), so the single import runs visibly
    // instead of behind a stale dialog.
    // WP 7.6: "DNG sequence (folder)" — the Library toolbar and the media
    // panel's Folder tab share ONE flow; a landed sequence refreshes the
    // list and runs the usual thumbnail + metadata passes.
    val launchDngSequenceImport = com.ritim.ritimcraw.ui.library.rememberDngSequenceImport(stores.sources) { src ->
        sources = stores.sources.all()
        scope.launch { generateThumbnail(src) }
        scope.launch { probeMetadata(src) }
    }

    LaunchedEffect(pendingShareKick) {
        val request = pendingShare ?: return@LaunchedEffect
        if (ShareIntents.multiShareConfirmation(request.uris) != null) {
            pendingMultiShare = request
        } else {
            pendingMultiShare = null
            runShareImport(request)
        }
    }

    // F-01 · the timeline answer (the TimelineScreen.addClip rule, run
    // from the share dialog): append the clip to the video track's end,
    // with the audio pair gate the screen's own add path applies (the
    // metadata record's KNOWN-present audio field with a real sample
    // rate mints the pair — never a guess; the video half carries the
    // linkedAudioId, the AddClipPair apply rule). Saved directly through
    // the store (one write, no undo history: the share-added clip is a
    // committed state the timeline's own BackHandler does not own), and
    // the snackbar announces with the Open action routing to the
    // timeline.
    // WP 1.3: written into the default timeline project through a lease
    // (opened after the migration, flushed and released right away).
    fun addToTimeline(source: MediaSource) = scope.launch {
        val lease = try {
            timelineBinding.open()
        } catch (e: com.ritim.ritimcraw.data.project2.ProjectError) {
            Log.w("RitimcrawProjects", "timeline project could not be opened", e)
            exportSnackbar.showSnackbar(projectOpenFailedText, duration = SnackbarDuration.Long)
            return@launch
        }
        val project = lease.timeline.load()
        val trackId = com.ritim.ritimcraw.data.timeline.TimelineTracks.primaryVideo(project)?.id
        if (trackId == null) {
            timelineBinding.releaseLater(lease)
            return@launch
        }
        val start = TimelineGeometry.appendStart(project, trackId)
        val duration = TimelineGeometry.addDuration(
            source.frameCount,
            stores.metadata.get(source.id)?.fpsMeasured?.value,
            source.durationUs,
            project.output.rate,
        )
        val clip = TimelineClip(
            id = TimelineIds.newId(),
            trackId = trackId,
            sourceId = source.id,
            sourceRange = FrameRange(0.0, duration),
            timelineRange = FrameRange(start, start + duration),
            // WP 5.1: the clip copies its source's library grade NOW.
            grade = com.ritim.ritimcraw.data.timeline.ClipGradeSnapshots.snapshotValue(
                source.id, gradeLibrary, System.currentTimeMillis(),
            ),
        )
        val audioTrackId = project.tracks
            .firstOrNull { it.kind == TrackKind.AUDIO }?.id
        val audioField = stores.metadata.get(source.id)?.audio
        val audioSummary = audioField?.value
        val hasAudio = audioTrackId != null &&
            audioField?.status == FieldStatus.KNOWN &&
            audioSummary != null &&
            audioSummary.present &&
            audioSummary.sampleRateHz > 0
        val next = if (hasAudio) {
            val audioClip = clip.copy(
                id = TimelineIds.newId(),
                trackId = audioTrackId,
                grade = null, // the audio half carries no grade
            )
            // The AddClipPair apply rule: the video half carries the link.
            project.copy(clips = project.clips + clip.copy(linkedAudioId = audioClip.id) + audioClip)
        } else {
            project.copy(clips = project.clips + clip)
        }
        lease.timeline.save(next)
        timelineBinding.releaseLater(lease)
        sources = stores.sources.all()
        destination = Destination.LIBRARY
        val text = context.getString(R.string.share_timeline_added)
        if (exportSnackbar.showSnackbar(
                text,
                actionLabel = shareOpenActionText,
                duration = SnackbarDuration.Long,
            ) == SnackbarResult.ActionPerformed
        ) {
            timelineOpen = true
        }
    }

    // The share dialog (the brief's UX): a single video asks the
    // editor-or-timeline question. AlertDialog over M3 (the rename
    // dialog's shape), 48dp rows (the old timeline add picker's row rule),
    // dismiss = library. An MCRAW burst (≤ 30 frames, the D-F photo
    // rule) still asks honestly — the timeline answer adds the clip,
    // the editor answer opens whatever the record holds.
    // WP 2.1: a bottom sheet now (the shared RitimSheet shell — pickers
    // open from the bottom, only short confirms stay dialogs); the same
    // preview, body copy, two rows and "Later" action as the old dialog.
    // The found-update sheet (WP 12.2): drawn once here so the Updates
    // screen and the weekly launch check share it.
    com.ritim.ritimcraw.ui.settings.UpdateSheetHost(updateController)
    shareDialog?.let { shared ->
        RitimSheet(
            title = stringResource(R.string.share_dialog_title),
            onDismiss = { shareDialog = null },
            footer = {
                TextButton(onClick = { shareDialog = null }) {
                    Text(stringResource(R.string.share_dialog_cancel))
                }
            },
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                // TL-I1: the imported clip's first frame leads the sheet.
                SharedClipPreview(
                    sourceId = shared.id,
                    displayName = shared.displayOrId,
                    revision = thumbnailRevision,
                    thumbnailPathFor = { id -> thumbnailStore.fileFor(id)?.absolutePath },
                    modifier = Modifier.padding(bottom = 12.dp),
                )
                Text(stringResource(R.string.share_dialog_body))
            }
            ListItem(
                headlineContent = { Text(stringResource(R.string.share_open_editor)) },
                supportingContent = { Text(shared.displayOrId) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable {
                        shareDialog = null
                        destination = Destination.LIBRARY
                        editorSourceId = shared.id
                    },
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.share_add_to_timeline)) },
                supportingContent = { Text(shared.displayOrId) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable {
                        shareDialog = null
                        addToTimeline(shared)
                    },
            )
        }
    }

    // S-CONF · the multi-share confirmation (owner request 2026-11-29):
    // "N klip paylaşıldı / Kitaplığa eklensin mi?" BEFORE any import.
    // The single-clip dialog's exact M3 shape (AlertDialog + the 48dp
    // row rule in the dialog body's min-height contract), the count
    // from the pure rule's own answer. Confirm runs the SAME import
    // loop the single-file path runs (sniff, reject, partial —
    // unchanged); cancel and dismiss both import nothing — M3 routes
    // the back press and the outside tap to onDismissRequest, so one
    // handler covers every escape, and the minimal cancellation
    // snackbar (Short) says the owner's act landed. A NEW share while
    // the dialog is open simply replaces the pending request (the
    // intake gate re-runs; the newest request wins — one dialog at a
    // time is the honest state).
    // TL-I1 (owner request: the import dialogs show the videos'
    // thumbnails) REDEFINES the cancel guarantee: cancel still imports
    // NOTHING — no sniff, no grant attempt, no library record, the gate
    // above is untouched — but the dialog's preview strip now READS the
    // first frame of VIDEO-SHAPED shares (mp4/mov/mcraw by name or a
    // video MIME; never a photo/pdf/log — SharePreviewStrip.previewName,
    // metadata-only) into the folder-preview cache so the owner can SEE
    // what they are confirming. "Zero bytes" now means "nothing enters
    // the library path", not "the files are never opened".
    // Audit #2: the dialog's preview frames are transient — drop the
    // request's cached PNGs on EVERY exit (cancel, dismiss, confirm), so
    // a refused or cancelled share leaves no frame of the file behind
    // (the retention sweep stays the backstop, not the policy).
    fun dropSharePreviews(uris: List<String>) {
        scope.launch(Dispatchers.IO) {
            uris.forEach { thumbnailStore.removeFolder(it) }
        }
    }
    pendingMultiShare?.let { request ->
        val count = ShareIntents.multiShareConfirmation(request.uris) ?: request.uris.size
        val sharePreviewFresh = remember(request) { java.util.concurrent.ConcurrentHashMap.newKeySet<String>() }
        // WP 2.1: a bottom sheet (the shared RitimSheet shell). Every escape
        // (X, back, scrim, swipe) is the old dialog's dismiss: nothing is
        // imported and the cancellation snackbar says so.
        RitimSheet(
            title = stringResource(R.string.share_multi_dialog_title, count),
            onDismiss = {
                pendingMultiShare = null
                dropSharePreviews(request.uris)
                ShareLog.i("share multi dismissed count=${request.uris.size}")
                scope.launch {
                    exportSnackbar.showSnackbar(
                        shareMultiCancelledText,
                        duration = SnackbarDuration.Short,
                    )
                }
            },
            footer = {
                TextButton(onClick = {
                    pendingMultiShare = null
                    dropSharePreviews(request.uris)
                    ShareLog.i("share multi cancelled count=${request.uris.size}")
                    scope.launch {
                        exportSnackbar.showSnackbar(
                            shareMultiCancelledText,
                            duration = SnackbarDuration.Short,
                        )
                    }
                }) {
                    Text(stringResource(R.string.share_multi_dialog_cancel))
                }
                TextButton(onClick = {
                    pendingMultiShare = null
                    dropSharePreviews(request.uris)
                    scope.launch { runShareImport(request) }
                }) {
                    Text(stringResource(R.string.share_multi_dialog_confirm))
                }
            },
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                SharePreviewStripRow(
                    uris = request.uris,
                    resolveTarget = { uri ->
                        withContext(Dispatchers.IO) {
                            val mime = try {
                                context.contentResolver.getType(Uri.parse(uri))
                            } catch (e: Exception) {
                                null
                            }
                            val name = try {
                                AndroidUriResolver(context).displayName(uri)
                            } catch (e: Throwable) {
                                null
                            }
                            val verdict = SharePreviewStrip.target(mime, request.mime, name)
                            // Audit #1: the name/MIME verdict is a hint; the
                            // file's own head bytes (the import's byte gate,
                            // 4 KB) decide before the decoder ever sees it.
                            if (verdict.previewName == null) {
                                verdict
                            } else {
                                val sniffed = try {
                                    val resolver = AndroidUriResolver(context)
                                    val head = ByteArray(ShareIntents.SNIFF_HEAD_BYTES)
                                    var read = 0
                                    resolver.open(uri).use { input ->
                                        while (read < head.size) {
                                            val n = input.read(head, read, head.size - read)
                                            if (n < 0) break
                                            read += n
                                        }
                                    }
                                    ShareIntents.sniff(head.copyOf(read), resolver.size(uri))
                                } catch (e: Throwable) {
                                    ShareIntents.Sniff.UNKNOWN
                                }
                                SharePreviewStrip.gateBySniff(verdict, sniffed)
                            }
                        }
                    },
                    previewAt = { uri ->
                        // First look per request drops a stale cached frame
                        // (a provider may reuse one uri for new content).
                        if (sharePreviewFresh.add(uri)) thumbnailStore.removeFolder(uri)
                        thumbnailStore.folderFileFor(uri)?.absolutePath
                    },
                    generate = { uri, previewName ->
                        folderThumbnails.preview(
                            uri = uri,
                            displayName = previewName,
                            fdProvider = {
                                try {
                                    context.contentResolver
                                        .openFileDescriptor(Uri.parse(uri), "r")
                                        ?.detachFd() ?: -1
                                } catch (e: Exception) {
                                    -1
                                }
                            },
                            gate = folderPreviewGate,
                        )
                        withContext(Dispatchers.IO) {
                            thumbnailStore.trimFolder(folderPreviewRetention)
                        }
                    },
                    modifier = Modifier.padding(bottom = 12.dp),
                )
                Text(stringResource(R.string.share_multi_dialog_body))
            }
        }
    }

    // DUP · the duplicate-ask dialog (owner request 2026-11-29): "This
    // clip is already in the library: <name>. How to continue?" — the
    // multi-share confirmation's exact M3 shape (AlertDialog, the
    // 48dp-body-row rule), the record's own display name in the body.
    // BOTH answers run the parked continuation — the continuation IS the
    // import surface's own code, and it must run for the batch paths to
    // continue with their remaining files: KEEP is answered with
    // [DuplicatePolicy.KEEP] (each surface's continuation treats KEEP as
    // a no-op on the record: no import, no thumbnail/probe/toast), and
    // REFRESH with [DuplicatePolicy.REFRESH] (the record updates). The
    // snackbars answer the surface-independent half: "Already in the
    // library — kept as is" / "Clip updated". Dismiss (back press /
    // outside tap) is the SAME answer as Keep: one dialog, two escapes,
    // one honest outcome each — the conservative choice is always
    // reachable without reading.
    pendingDuplicate?.let { (record, runImport) ->
        fun answer(policy: DuplicatePolicy, kept: Boolean) {
            pendingDuplicate = null
            ShareLog.i(
                "duplicate ${if (kept) "kept" else "refreshed"} id=${record.id}",
            )
            runImport(policy)
            scope.launch {
                exportSnackbar.showSnackbar(
                    if (kept) duplicateKeptText else duplicateRefreshedText,
                    duration = SnackbarDuration.Short,
                )
            }
        }
        AlertDialog(
            onDismissRequest = { answer(DuplicatePolicy.KEEP, kept = true) },
            title = { Text(stringResource(R.string.import_duplicate_title)) },
            text = {
                Text(stringResource(R.string.import_duplicate_body, record.displayOrId))
            },
            confirmButton = {
                TextButton(onClick = {
                    answer(DuplicatePolicy.REFRESH, kept = false)
                }) {
                    Text(stringResource(R.string.import_duplicate_refresh))
                }
            },
            dismissButton = {
                TextButton(onClick = { answer(DuplicatePolicy.KEEP, kept = true) }) {
                    Text(stringResource(R.string.import_duplicate_keep))
                }
            },
        )
    }

    val openDngNoViewerText = stringResource(R.string.exports_open_dng_body)
    val openShareText = stringResource(R.string.exports_open_share)

    fun shareExport(uri: Uri, mime: String) {
        val send = Intent(Intent.ACTION_SEND)
            .setType(mime)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            context.startActivity(Intent.createChooser(send, openShareText))
        } catch (e: Exception) {
            scope.launch {
                exportSnackbar.showSnackbar(openMissingText, duration = SnackbarDuration.Long)
            }
        }
    }

    fun viewExport(uri: Uri, mime: String, job: ExportJob) {
        // MP4 -> the system default player; DNG -> whatever reads raw DNGs.
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            context.startActivity(view)
        } catch (e: ActivityNotFoundException) {
            // RAW-13: a Linear DNG is a DNG file for the viewer question too
            // — no raw-DNG reader on the device gets the same Share option.
            if (job.target == Target.DNG || job.target == Target.LINEAR) {
                // No DNG viewer on the device (owner request §1): an
                // understandable message plus a Share option.
                scope.launch {
                    if (exportSnackbar.showSnackbar(
                            openDngNoViewerText,
                            actionLabel = openShareText,
                            duration = SnackbarDuration.Long,
                        ) == SnackbarResult.ActionPerformed
                    ) {
                        shareExport(uri, mime)
                    }
                }
            } else {
                scope.launch {
                    exportSnackbar.showSnackbar(openMissingText, duration = SnackbarDuration.Long)
                }
            }
        } catch (e: Exception) {
            scope.launch {
                exportSnackbar.showSnackbar(openMissingText, duration = SnackbarDuration.Long)
            }
        }
    }

    fun openExport(job: ExportJob) {
        val name = job.fileName
        val open = ExportOpen.open(
            job,
            listOf(
                // The per-job directory (current layout), then the legacy
                // flat layout for rows written before it. Both candidates
                // use the job's own name (§2b: display-derived when the job
                // captured one, the legacy <sourceId>-<target> otherwise).
                File(File(exportDir, job.id), name),
                File(exportDir, name),
            ),
        )
        val mime = MediaPublish.placement(job.sourceId, job.target, job.fileName).mime
        when (open) {
            is ExportOpen.Open.Store -> viewExport(Uri.parse(open.uri), mime, job)
            is ExportOpen.Open.Internal -> {
                // Temporary content:// window on the app's own copy
                // (FLAG_GRANT_READ_URI_PERMISSION on the intent): the file
                // never leaves files/exports.
                val shared = try {
                    FileProvider.getUriForFile(context, EXPORT_FILE_PROVIDER_AUTHORITY, open.file)
                } catch (e: IllegalArgumentException) {
                    null // outside the declared roots: treat as unopenable
                }
                if (shared != null) {
                    viewExport(shared, mime, job)
                } else {
                    scope.launch {
                        exportSnackbar.showSnackbar(openMissingText, duration = SnackbarDuration.Long)
                    }
                }
            }
            ExportOpen.Open.None ->
                scope.launch {
                    exportSnackbar.showSnackbar(openMissingText, duration = SnackbarDuration.Long)
                }
        }
    }

    fun deleteExportsFromDisk(ids: Set<String>) {
        if (ids.isEmpty()) return
        // Read the rows NOW: the caller runs this BEFORE the record delete
        // (see the onDelete wiring below) because after delete() the rows
        // are gone and the URIs with them. The pure rule filters the same
        // still-live list the dialog saw.
        val targets = ExportDelete.diskTargets(stores.exports.all(), ids)
        if (targets.isEmpty()) return
        scope.launch {
            withContext(Dispatchers.IO) {
                for (job in targets) {
                    // (a) The published media-store row — THE file the owner
                    // means: the gallery's copy. runCatching + one log line
                    // (the MediaStorePublisher lines 72/87 pattern).
                    val uri = job.publishedUri
                    if (uri != null) {
                        val deleted = runCatching {
                            context.contentResolver.delete(Uri.parse(uri), null, null)
                        }
                        Log.i(
                            "ritim-trace",
                            "export delete-from-disk ${job.id}: media-store " +
                                (deleted.getOrNull()?.let { "removed $it row(s)" } ?: "kept (${deleted.exceptionOrNull()?.message ?: "no row"})"),
                        )
                    }
                    // (b) The internal copy (files/exports/<jobId>/ and the
                    // legacy flat name): the retry-dedupe source and the
                    // open-path fallback — left behind it would keep opening
                    // and re-publishing the file the dialog said left. The
                    // SAME candidates the open path offers, one delete() each
                    // (a missing file is a no-op, not an error).
                    for (file in ExportDelete.internalTargets(job, exportDir)) {
                        val removed = file.delete()
                        if (removed) {
                            Log.i("ritim-trace", "export delete-from-disk ${job.id}: internal copy ${file.name} removed")
                        }
                    }
                    // Also remove the per-job directory (e.g. .srt sidecar or empty dir).
                    val jobDir = File(exportDir, job.id)
                    if (jobDir.isDirectory) {
                        jobDir.deleteRecursively()
                    }
                }
            }
            appCacheKick += 1
        }
    }


    // Process-start recovery (owner finding 2026-11-10): a crash can leave
    // jobs persisted as RUNNING — a dead process's export. Mark them FAILED
    // with the interrupted cause BEFORE the UI shows "Exporting…" forever;
    // runAll() also recovers, but it only runs after an enqueue kick.
    LaunchedEffect(Unit) {
        if (queue.recoverInterrupted() > 0) {
            exportJobs = stores.exports.all()
        }
        // Orphan sweep + Effective Move backfill: remove stale/already-published
        // internal export copies while leaving live and unpublished fallback jobs intact.
        withContext(Dispatchers.IO) {
            ExportStorageCleanup.cleanup(exportDir, stores.exports.all())
        }
        appCacheKick += 1
    }

    LaunchedEffect(destination, exportJobs, appCacheKick) {
        if (destination == Destination.SETTINGS) {
            val jobs = exportJobs
            appCacheBytes = withContext(Dispatchers.IO) {
                AppCacheCleaner.totalBytes(appCacheTargets, jobs)
            }
        }
    }

    // LIVE STATUS (owner request 2026-11-11 §1): the queue bumps a revision
    // counter on EVERY store write it makes (RUNNING start, each throttled
    // progress write, the terminal write). Collecting it and re-reading the
    // store refreshes the Exports list WHILE a job runs — "Queued" alone no
    // longer has to mean "it started". The flow is a change signal only:
    // the persisted store stays the single source of truth, so a conflated
    // bump just means "re-read now" and the data itself is never stale.
    LaunchedEffect(queue) {
        queue.revisionFlow().collect {
            exportJobs = stores.exports.all()
            // G3: every export-state change re-kicks the proxy queue — an
            // export that just went RUNNING must hold it (the monitor sees
            // it within its poll), one that just went terminal releases it.
            if (com.ritim.ritimcraw.util.FeatureFlags.proxyEnabled) {
                proxyRuntime.kick()
            }
        }
    }

    // The runner: drains every QUEUED job serially, one at a time. Kicks
    // (enqueue/retry) arrive through snapshotFlow, so THIS EFFECT NEVER
    // RESTARTS — a LaunchedEffect(queueKick) restart would cancel the
    // in-flight drain mid-job (the exporter's engine work would be stranded
    // between the RUNNING and terminal writes). Kicks are collected
    // SEQUENTIALLY: a kick that arrives while a drain runs waits until the
    // drain returns, and the drain's own loop (it runs until no job is
    // QUEUED) has usually consumed the new job already; runAll's kick guard
    // makes a concurrent call a no-op anyway. The initial value (0) is
    // skipped.
    LaunchedEffect(Unit) {
        snapshotFlow { queueKick }.collect {
            if (it > 0) {
                queue.runAll()
            }
        }
    }

    // The measurement harness run: opens the FIRST imported clip read-only
    // and hands the fd to PreviewMetrics (which closes it). The summary
    // block lands in logcat under "ritim-pm"; the run is serial (the
    // button disables itself while measuring). After the preview legs, the
    // GLES leg (deliverable C) opens its OWN fd: capability probe +
    // single-frame demosaic parity, the owner's one-tap device entry
    // point for the GPU groundwork (device-test-pending).
    LaunchedEffect(measureKick) {
        if (measureKick == 0) return@LaunchedEffect
        val first = sources.firstOrNull { it.access == Access.OK }
        if (first == null) {
            measuring = false
            return@LaunchedEffect
        }
        try {
            val fd = context.contentResolver
                .openFileDescriptor(Uri.parse(first.uri), "r")
                ?.detachFd() ?: -1
            if (fd >= 0) PreviewMetrics.measure(fd)
            val glesFd = context.contentResolver
                .openFileDescriptor(Uri.parse(first.uri), "r")
                ?.detachFd() ?: -1
            if (glesFd >= 0) PreviewMetrics.measureGles(glesFd)
        } catch (e: Exception) {
            // The harness logs its own failures; a lost grant degrades to
            // "no run", never a crash.
        } finally {
            measuring = false
        }
    }

    // GPU-vs-CPU per-control sweep + the A2 crop sweep (debug,
    // 2026-11-23): frame 0 of the first imported clip, one line per
    // control under "ritim-parity". The crop leg takes a SECOND fresh fd
    // (each run takes ownership of its descriptor).
    LaunchedEffect(sweepKick) {
        if (sweepKick == 0) return@LaunchedEffect
        val first = sources.firstOrNull { it.access == Access.OK }
        if (first == null) {
            measuring = false
            return@LaunchedEffect
        }
        try {
            val fd = context.contentResolver
                .openFileDescriptor(Uri.parse(first.uri), "r")
                ?.detachFd() ?: -1
            if (fd >= 0) GradeParitySweep.run(fd)
            // Clipped-highlight parity (Formula X, 2026-11-26): the same sweep on a frame that HAS clipped
            // cells, so stage 3 / Recovery GPU = CPU is checked on real clipped pixels. Debug-only; runs when
            // the library holds the owner's highlight_pembe clip (frame 100, the frame its magenta was measured on).
            val clipped = sources.firstOrNull {
                it.access == Access.OK && it.displayName.contains("pembe", ignoreCase = true)
            }
            if (clipped != null) {
                val clippedFd = context.contentResolver
                    .openFileDescriptor(Uri.parse(clipped.uri), "r")
                    ?.detachFd() ?: -1
                if (clippedFd >= 0) GradeParitySweep.run(clippedFd, frameIndex = 100)
                // A frame of the same clip with NO clipped raw site (found by the recovery bench's scan: frame
                // 1555): stage 3 and Recovery take the GPU's no-clipped-site early exit here, and the sweep
                // checks that exit against the CPU, which never skips.
                val unclippedFd = context.contentResolver
                    .openFileDescriptor(Uri.parse(clipped.uri), "r")
                    ?.detachFd() ?: -1
                if (unclippedFd >= 0) GradeParitySweep.run(unclippedFd, frameIndex = 1555)
            }
            // DEBUG recovery/neutral-stage-3 cost bench (owner request 2026-11-27), only when the marker file
            // `files/recbench` exists: clipped frame, unclipped frame of the pembe clip, and the first clip's frame 0.
            if (java.io.File(context.filesDir, "recbench").exists()) {
                val benchTargets = buildList {
                    add(first to 0)
                    if (clipped != null) {
                        add(clipped to 100)   // clipped (lamps, neon)
                        add(clipped to -1)    // a frame with NO clipped raw site (found by scanning)
                    }
                }
                for ((src, frame) in benchTargets) {
                    val bfd = context.contentResolver
                        .openFileDescriptor(Uri.parse(src.uri), "r")
                        ?.detachFd() ?: -1
                    if (bfd >= 0) RecoveryBench.run(bfd, frame, src.displayName.take(18))
                }
            }
            // The A2 crop sweep (guide A2): the window pass's crop leg —
            // same DEBUG-only, failure-soft shape as the grade sweep,
            // its own fd (the grade sweep closed its descriptor).
            val cropFd = context.contentResolver
                .openFileDescriptor(Uri.parse(first.uri), "r")
                ?.detachFd() ?: -1
            if (cropFd >= 0) GradeParitySweep.runCrop(cropFd)
            // The v2 node-chain sweep (F1-7's harness, never wired to this button until 2026-11-25: the NODES
            // programs did not even compile on the device before that day's fixes): GPU preview chain vs the
            // CPU preview door's chain leg, its own fd.
            val v2Fd = context.contentResolver
                .openFileDescriptor(Uri.parse(first.uri), "r")
                ?.detachFd() ?: -1
            if (v2Fd >= 0) GradeParitySweep.runV2(v2Fd)
        } catch (e: Exception) {
            // The sweep logs its own failures; a lost grant is "no run".
        } finally {
            measuring = false
        }
    }

    // Export A/B regression harness (debug, guide §A7, owner request
    // 2026-11-23): the FIRST imported clip that HAS a gyro log attached
    // (stabilization needs one — a gyro-less run would silently test the
    // no-warp path), whole-pipeline CPU export door vs the GPU develop
    // session over the 4 composite cases x 3 frames, one line per
    // comparison plus a summary under "ritim-parity". No qualifying clip:
    // a toast + one log line, never a silent no-op.
    LaunchedEffect(exportAbKick) {
        if (exportAbKick == 0) return@LaunchedEffect
        // Resolve the (source, gyro path) pair ONCE: the first healthy clip
        // whose attached log's copied file still exists. The pair lookup
        // (not a clip lookup then a re-resolve) keeps the non-null path
        // provable and the selection identical to the run's input.
        val pick = sources
            .filter { it.access == Access.OK }
            .asSequence()
            .map { src -> src to stores.gyros.pathFor(stores.sources.get(src.id)?.gyroId) }
            .firstOrNull { it.second != null }
        if (pick == null) {
            Log.i(
                GradeParitySweep.TAG,
                "export-ab skipped: no imported clip has a gyro log attached",
            )
            Toast.makeText(
                context,
                context.getString(R.string.settings_export_ab_no_gyro),
                Toast.LENGTH_SHORT,
            ).show()
            measuring = false
            return@LaunchedEffect
        }
        try {
            val fd = context.contentResolver
                .openFileDescriptor(Uri.parse(pick.first.uri), "r")
                ?.detachFd() ?: -1
            val gyroPath = pick.second
            if (fd >= 0 && gyroPath != null) ExportAbSweep.run(fd, gyroPath)
        } catch (e: Exception) {
            // The harness logs its own failures; a lost grant is "no run".
        } finally {
            measuring = false
        }
    }

    // The codec measurement session (E1e, debug): started directly from
    // the Settings row (CodecMeasurer owns its single background thread
    // and its own one-at-a-time flag; a rejected start = the toast).
    // Progress and the report land through the runner's own flows (the
    // collection above); the shared `measuring` flag holds the other
    // debug harnesses off for the whole session — the matrix is minutes
    // of real encodes, not a tap.
    val measureRunningText = stringResource(R.string.settings_codec_measure_already_running)
    val onCodecMeasureRun = remember(measureRunningText) {
        {
            val started = CodecMeasurer.start(
                identity = CodecMeasurer.BuildIdentity.read(),
                store = codecMeasureStore,
            )
            if (!started) {
                measuring = false
                Toast.makeText(context, measureRunningText, Toast.LENGTH_SHORT).show()
            }
        }
    }

    // Editors — the timeline — the Device report — and Sources — are full
    // screen without nav; the browse destinations show it (bottom bar on
    // phones, rail on wide windows).
    val showNav = editorRoute == null && !timelineOpen && !deviceReportOpen &&
        !licensesOpen && !sourcesOpen && !updatesOpen && !aiModelsOpen
    val wideNav = LocalConfiguration.current.screenWidthDp >= WIDE_NAV_MIN_WIDTH_DP
    // Status/navigation bar icon colors follow the APP's resolved theme, not
    // the system's (owner report 2026-11-23); the editor and timeline are
    // dark in both modes, so they keep light icons.
    SystemBarIconsEffect(
        lightIcons = SystemBars.lightIcons(
            darkTheme = ThemeSelection.isDark(themeMode, customThemeId, isSystemInDarkTheme()),
            darkChrome = editorRoute != null || timelineOpen,
        ),
    )
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        // The editor has no snackbar host of its own (its chrome is another
        // worker's file), so the app shell hoists one: the enqueue feedback
        // ("Export queued — see Exports") shows over the editor too. The
        // editor's own Scaffold sits inside; only one host is visible at a
        // time (the inner host renders when its screen is composed).
        snackbarHost = { SnackbarHost(exportSnackbar) },
        bottomBar = {
            // Editors — the timeline — and the Device report — are full
            // screen without nav (DESIGN.md Layout; spec
            // device_report_screen: the bottom bar hides on the report).
            if (showNav && !wideNav) {
                NavigationBar {
                    Destination.entries.forEach { d ->
                        val selected = destination == d
                        NavigationBarItem(
                            selected = selected,
                            onClick = { destination = d },
                            icon = {
                                Icon(
                                    // Filled variant for the selected item (DESIGN.md Icons):
                                    // the owner-chosen core Material glyph pair,
                                    // tinted by NavigationBar's own Monet
                                    // selected/unselected colors.
                                    if (selected) d.filled else d.outlined,
                                    contentDescription = stringResource(d.labelRes),
                                )
                            },
                            label = { Text(stringResource(d.labelRes)) },
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        // The system-monitor strip (owner request 2026-11-23): one thin
        // GPU/CPU/RAM/storage row above every screen, hideable from
        // Settings > Appearance. It sits INSIDE the scaffold padding, so
        // it lands right under the status bar on every route (editor too).
        Column(
            Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
        if (systemMonitorVisible) SystemMonitorBar()
        // Wide windows (tablets, unfolded foldables, >= 600dp): the
        // destinations move from the bottom bar to a NavigationRail.
        // The rail docks on the END edge (owner request 2026-11-27: the
        // app is right-handed focused — the editor's own category rail
        // already docks on the right, so the browse rail joins it there
        // and the nav stays in the right thumb's reach). Row order does
        // the docking: the weighted content Box composes FIRST, the rail
        // AFTER it, so the rail lands at the Row's end edge (right in
        // LTR); the Spacers' weight(1f) centering, the items and the
        // insets are unchanged.
        Row(
            Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
        Box(
            Modifier
                .fillMaxHeight()
                .weight(1f)
        ) {
            val route = editorRoute
            // The Device report (owner spec 2026-11-14): the most-pushed
            // screen first in the chain — entered from Settings, it sits
            // above the timeline/editor branches like the timeline sits
            // above the editor. The branch swap (no Crossfade: one
            // route, nothing to crossfade between), the screen owns its
            // back handling, and the copy callback writes the clipboard
            // here and confirms through the shell's snackbar (the
            // screen stays presentation-only, no Android clipboard type
            // in its API).
            if (aiModelsOpen) {
                com.ritim.ritimcraw.ui.settings.AiModelsScreen(
                    controller = remember { com.ritim.ritimcraw.ml.MlModelController.get(context) },
                    onBack = { aiModelsOpen = false },
                )
            } else if (updatesOpen) {
                com.ritim.ritimcraw.ui.settings.UpdatesScreen(
                    controller = updateController,
                    onBack = { updatesOpen = false },
                )
            } else if (licensesOpen) {
                LicensesScreen(onBack = { licensesOpen = false })
            } else if (sourcesOpen) {
                // The Sources screen (brief 04 storage, A1-A4): the saved
                // import folders with their LIVE statuses. AppNav owns the
                // wiring — the tree picker (add + re-select ride one
                // launcher), the health pass, the stores — and the screen
                // stays presentation-only (the Device report pattern).
                // A source row's OPEN routes straight into the folder
                // browser (A3: tek dokunuşla girer): the browse Crossfade
                // below composes LibraryScreen with the folder pre-opened
                // (folderUriSource), so closing the browser lands back on
                // the Library (the natural next step after browsing a
                // source's clips), and back-out of Sources returns here.
                com.ritim.ritimcraw.ui.settings.SourcesScreen(
                    sources = savedSources,
                    statuses = sourceStatuses,
                    lastUsedUri = lastUsedSource,
                    onOpen = { uri ->
                        sourcesOpen = false
                        destination = Destination.LIBRARY
                        folderUriSource = uri
                    },
                    onAdd = {
                        // The kind hint rides the pick (the picker itself
                        // re-derives the honest kind from the volume).
                        sourcePickPendingKind = SourceKind2.DEVICE
                        sourcePicker.launch(null)
                    },
                    onRename = { uri, name ->
                        stores.importSources.rename(uri, name)
                        savedSources = stores.importSources.all()
                    },
                    onRemove = { uri ->
                        // The grant release rides the FolderFlow guard: the
                        // removed tree may ALSO be the gyro folder (one
                        // MotionCam folder holds videos AND .gcsv logs), so
                        // releasing it blindly would kill the gyro
                        // auto-match — the same load-bearing guard the
                        // import-folder change uses.
                        com.ritim.ritimcraw.ui.library.FolderFlow.grantToRelease(
                            uri,
                            uri,
                            gyroFolder,
                        )?.let { release ->
                            runCatching {
                                context.contentResolver
                                    .releasePersistableUriPermission(
                                        Uri.parse(release),
                                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                                    )
                            }
                        }
                        stores.importSources.remove(uri)
                        savedSources = stores.importSources.all()
                        sourcesHealthKick += 1
                    },
                    onReselect = { uri ->
                        // B2: the re-select recovery — the SAME picker, the
                        // landed re-pick re-binds the record (the picker's
                        // rebindTarget branch). No new record, no copy.
                        sourcePicker.launch(null)
                    },
                    onRescan = {
                        sourcesHealthKick += 1
                    },
                    onScanAll = {
                        // A3: every CONNECTED source's tree in one browser
                        // pass — the last-used source leads (its tree is
                        // the browser's primary), the rest ride as extras.
                        val connected = savedSources
                            .filter { sourceStatuses[it.uri] == SourceStatus.CONNECTED }
                            .map { it.uri }
                        val lastUsed = lastUsedSource
                        if (connected.isNotEmpty()) {
                            val ordered = if (lastUsed != null && lastUsed in connected) {
                                listOf(lastUsed) + connected.filterNot { it == lastUsed }
                            } else {
                                connected
                            }
                            sourcesOpen = false
                            destination = Destination.LIBRARY
                            folderUriSource = ordered.first()
                            folderScanExtras = ordered.drop(1)
                        }
                    },
                    onBack = { sourcesOpen = false },
                )
            } else if (deviceReportOpen) {
                DeviceReportScreen(
                    reports = codecReports,
                    onBack = { deviceReportOpen = false },
                    onCopyReport = { text ->
                        clipboardManager.setText(AnnotatedString(text))
                        scope.launch {
                            exportSnackbar.showSnackbar(
                                reportCopiedText,
                                duration = SnackbarDuration.Short,
                            )
                        }
                    },
                    // Codec measurement (E1e): the last persisted report on
                    // THIS build (null before the first run — the section
                    // then never renders). The JSON copy rides the SAME
                    // clipboard + snackbar seam as the codec report copy.
                    measureReport = codecMeasureReport,
                    capabilityProfile = capabilityProfile,
                    parityReport = parityReport,
                    parityRunning = parityRunning,
                    onRunParity = {
                        if (!parityRunning) {
                            parityRunning = true
                            scope.launch {
                                try {
                                    parityReport = withContext(Dispatchers.IO) {
                                        runCatching { GpuParitySuite.run() }.getOrNull()
                                    } ?: parityReport
                                } finally {
                                    parityRunning = false
                                }
                            }
                        }
                    },
                    onCopyParity = { text ->
                        clipboardManager.setText(AnnotatedString(text))
                        scope.launch {
                            exportSnackbar.showSnackbar(
                                reportCopiedText,
                                duration = SnackbarDuration.Short,
                            )
                        }
                    },
                    onCopyMeasureJson = { text ->
                        clipboardManager.setText(AnnotatedString(text))
                        scope.launch {
                            exportSnackbar.showSnackbar(
                                measureJsonCopiedText,
                                duration = SnackbarDuration.Short,
                            )
                        }
                    },
                )
            } else if (timelineOpen && timelineLease == null) {
                // WP 1.3: the project is being opened (waits for the
                // app-start migration — local file work): a plain dark
                // stand-in, never the old global timeline.
                Box(modifier = Modifier.fillMaxSize())
            } else if (timelineOpen) {
                val lease = timelineLease!!
                val leaseNotice by lease.notice.collectAsState()
                val leaseMedia by lease.mediaStatus.collectAsState()
                Box(modifier = Modifier.fillMaxSize()) {
                // The timeline (spec TL-01): a full-screen sibling of the
                // editor branch above — entered instantly like the editor
                // (the branch swap, not a Crossfade: there is one timeline
                // route, nothing to crossfade between), TimelineScreen
                // owns its own back handling (save + close), and the
                // sources list feeds the add-clip picker.
                // WP 5.1: the snapshot rules at the store boundary — the
                // D14 migration on load, the freeze of newly added clips
                // on save (remembered per lease: the screen's history is
                // keyed on the store instance).
                val snapshotStore = remember(lease) {
                    com.ritim.ritimcraw.data.timeline.ClipGradeSnapshots.store(lease.timeline, { gradeLibrary })
                }
                // WP 11.3 (c): Light mode's one-shot ML preview through the timeline exporter's still path.
                val mlPreviewRunner = remember(queue) {
                    queue.timeline?.let { exporter ->
                        com.ritim.ritimcraw.ml.MlPreviewRunner(
                            exporter,
                            com.ritim.ritimcraw.engine.MlDenoiseNative.opener(
                                com.ritim.ritimcraw.ml.MlModelStore(java.io.File(context.filesDir, "ml")),
                            ),
                        )
                    }
                }
                TimelineScreen(
                    mlPreview = mlPreviewRunner?.let { runner ->
                        { p, frame, strength, modelId -> runner.run(p, frame, strength, modelId) }
                    },
                    store = snapshotStore,
                    sources = sources,
                    metadata = stores.metadata,
                    audio = lease.audio,
                    // WP 4.3: retimed audio renders into projects/<pid>/cache/retime.
                    retimeCacheDir = retimeCacheDirFor(context, lease.projectId),
                    // WP 4.4: the reverse-preview proxy hint (the Library's proxy state + its create action).
                    proxyStatusFor = { id ->
                        if (proxyEffectiveMode == com.ritim.ritimcraw.proxy.ProxyMode.OFF) {
                            com.ritim.ritimcraw.proxy.ProxyStatus.None
                        } else {
                            stores.sources.get(id)?.let { proxyStatuses[it.fingerprint] }
                                ?: com.ritim.ritimcraw.proxy.ProxyStatus.None
                        }
                    },
                    onCreateProxy = if (com.ritim.ritimcraw.proxy.ProxyImportDecision.manualActionsVisible(proxyEffectiveMode)) {
                        { id -> stores.sources.get(id)?.let { proxyCreate(listOf(it.fingerprint)) } }
                    } else {
                        null
                    },
                    // WP 5.3: the preview renders each clip with the export's colour (same seams).
                    gradeLibrary = gradeLibrary,
                    lutPathFor = { id -> stores.luts.pathFor(id) },
                    // WP 5.5: the Light mode's LUT lists (the library's imported LUTs).
                    lutEntries = lutEntries,
                    cameraProfileEntries = cameraProfileEntries,
                    // The preview's seams (the editor's sourceFdProvider /
                    // sourceMime pattern): a FRESH read-only fd per open
                    // and the content type for the MCRAW/ENCODED decision.
                    // The session/factory owns every fd-ownership rule
                    // from here (MCRAW dup's, encoded adopts).
                    sourceFdFor = { sourceId ->
                        val source = stores.sources.get(sourceId)
                            ?: return@TimelineScreen -1
                        try {
                            context.contentResolver
                                .openFileDescriptor(Uri.parse(source.uri), "r")
                                ?.detachFd() ?: -1
                        } catch (e: Exception) {
                            -1
                        }
                    },
                    sourceMimeFor = { sourceId ->
                        val uri = stores.sources.get(sourceId)?.uri
                            ?: return@TimelineScreen null
                        try {
                            context.contentResolver.getType(Uri.parse(uri))
                        } catch (e: Exception) {
                            null
                        }
                    },
                    // The clip blocks' filmstrip (TL-M1): the SAME
                    // persisted-thumbnail seam the Library rows read
                    // (thumbnailAt) — the block decodes the PNG once per
                    // source through its own cache; a missing PNG
                    // renders the plain block, honestly.
                    sourceThumbnailAt = { sourceId ->
                        thumbnailStore.fileFor(sourceId)?.absolutePath
                    },
                    // TL-S2: the add-clip picker re-reads on the revision and
                    // asks for each missing thumbnail, one at a time.
                    thumbnailRevision = thumbnailRevision,
                    requestThumbnail = { src -> generateThumbnail(src) },
                    // WP 2.3: the media panel's offline badges (this project's
                    // MediaCheck verdicts) and its Folder tab (the Library's
                    // own folder pipeline: everything lands in the Library first).
                    mediaOffline = leaseMedia.mapNotNull { (id, status) ->
                        MediaOffline.of(status.state)?.let { id to it }
                    }.toMap(),
                    // WP 1.6: "şu an ulaşılamıyor" — a soft look, never called missing.
                    mediaUnreachable = leaseMedia.filterValues {
                        it.state == com.ritim.ritimcraw.data.project2.MediaState.TEMPORARILY_UNAVAILABLE
                    }.keys,
                    folderHost = MediaPanelFolderHost(
                        rememberedFolder = importFolder,
                        onFolderPicked = ::onImportFolderPicked,
                        importOne = ::importOneFromFolder,
                        importMany = { docs -> runBulkFolderImport(docs, null) },
                        folderPreviewAt = { uri -> thumbnailStore.folderFileFor(uri)?.absolutePath },
                        generateFolderPreview = { uri, name -> generateFolderPreview(uri, name) },
                        relink = com.ritim.ritimcraw.ui.relink.RelinkPanelHost(
                            io = relinkIo,
                            baselineOf = lease::baselineOf,
                            onApplied = { out -> lease.acceptRelinked(out.linked) },
                        ),
                        importDngSequence = launchDngSequenceImport,
                        deleteFromDisk = ::deleteFromFolder,
                    ),
                    onBack = { timelineOpen = false },
                    // Timeline export (TL-EX): the screen hands up the
                    // COMMITTED project (its own state var — never a
                    // drag preview); this shell callback owns the
                    // enqueue, exactly like the editor's onExport.
                    // sourceId is the synthetic "timeline" (the row's
                    // name comes from sourceNames below, not the id);
                    // the marker is the timeline FIELD, so the queue
                    // dispatches this to the timeline exporter before
                    // the target when (ExportQueue). The snapshot rule:
                    // capture NOW, at queue time — a later edit, split
                    // or delete must not change the in-flight export.
                    // v1's timeline is unnamed (one shared timeline —
                    // the projects model lands later), so the honest
                    // name is the localized screen title, used for the
                    // output file name and the row label.
                    onExportTimeline = { unfrozen, selectedClipId ->
                        val title = timelineTitleText
                        // WP 5.1: clips added in this session take their
                        // grade snapshot now, so the queued job renders
                        // exactly what is saved (never a later library edit).
                        val project = com.ritim.ritimcraw.data.timeline.ClipGradeSnapshots.attachMissing(
                            unfrozen, gradeLibrary, System.currentTimeMillis(),
                        )
                        // WP 1.3 flush policy: the exported state is also
                        // the project's saved state, written NOW.
                        snapshotStore.save(project)
                        timelineBinding.flushLater(lease, com.ritim.ritimcraw.data.project2.FlushPoint.EXPORT_START)
                        val exportSettings = ExportSettingsPrefs.load(context)
                        // WP 11.3: the sheet's ML quality mode, snapshotted now (null = off / no model).
                        val mlDenoise = com.ritim.ritimcraw.ml.MlDenoisePrefs.load(context).videoSettings(
                            com.ritim.ritimcraw.ml.MlDenoisePrefs.installedModelId(context), selectedClipId,
                        )
                        val enqueue: (com.ritim.ritimcraw.data.timeline.TimelineProject) -> Unit = { queued ->
                        stores.exports.add(
                            ExportJob(
                                id = "job-" + System.nanoTime(),
                                sourceId = "timeline",
                                // The per-clip grade field is unused by
                                // the timeline walk (WP 5.1: every clip
                                // renders its own snapshot from the
                                // queued project); neutral default.
                                snapshot = GradeK(),
                                target = Target.MP4,
                                state = State.QUEUED,
                                outputName = ExportQueue.displayOutputName(title, Target.MP4, exportSettings),
                                // R1.8: the row records its project (null on the legacy path).
                                timeline = TimelineRef.capture(title, queued, lease.projectId),
                                // (E1) the timeline has no export sheet yet: it
                                // exports with the MP4 settings the user last
                                // chose in the clip export sheet (the default
                                // preset when none), snapshotted now like the
                                // grade. The DONE row reports what was made.
                                settings = exportSettings,
                                mlDenoise = mlDenoise,
                            )
                        )
                        exportJobs = stores.exports.all()
                        queueKick += 1
                        enqueueFeedback()
                        }
                        // WP 5.9: an HDR delivery this device cannot encode asks first (SDR or cancel).
                        val delivery = com.ritim.ritimcraw.export.HdrDelivery.of(project.output)
                        val canDeliver = com.ritim.ritimcraw.export.HdrDelivery.deviceCanDeliver(
                            delivery, exportSettings,
                            (project.output.width / 2) * 2, (project.output.height / 2) * 2, project.output.rate.value,
                            com.ritim.ritimcraw.export.DeviceEncoderFacts.all(), android.os.Build.VERSION.SDK_INT,
                        )
                        if (canDeliver) {
                            enqueue(project)
                        } else {
                            hdrFallbackAsk = delivery.name to {
                                enqueue(
                                    project.copy(
                                        output = project.output.copy(hdr = false, transfer = "sdr-video", colorSpace = "rec709"),
                                    )
                                )
                            }
                        }
                    },
                )
                // R1.10: a refused / failed save is visible (read-only banner).
                ProjectNoticeBanner(
                    notice = leaseNotice,
                    onDismiss = { lease.dismissNotice() },
                    modifier = Modifier.align(Alignment.TopCenter),
                )
                }
            } else if (route != null) {
                // Fade between browse and editor (DESIGN.md Motion).
                Crossfade(targetState = route, animationSpec = tween(220), label = "editor") { r ->
                    // Open the clip read-only for the preview pipeline:
                    // ContentResolver.openFileDescriptor(uri, "r"). The
                    // source file is NEVER written (non-negotiable). The
                    // long-lived pfd is only the editor's availability
                    // signal (canRender); every RENDER opens its own fresh
                    // descriptor via sourceFdProvider, because dup() shares
                    // the file offset — reusing one fd across renders
                    // leaves it mid-file and the next open reads a header
                    // from the middle of the clip ("Invalid container
                    // version"). A revoked grant or a moved file yields
                    // accessLost — the editor degrades to its access-lost
                    // state (existing pattern), never a crash.
                    var pfd by remember(r.sourceId) {
                        mutableStateOf<ParcelFileDescriptor?>(null)
                    }
                    var sourceFd by remember(r.sourceId) { mutableStateOf(-1) }
                    var accessLost by remember(r.sourceId) { mutableStateOf(false) }
                    // The clip's display name for the top bar (owner request
                    // §2b): the real file name when known, the id otherwise.
                    // Keyed to the clip and refreshed by the backfill below.
                    var sourceOriginalName by remember(r.sourceId) {
                        mutableStateOf(stores.sources.get(r.sourceId)?.originalName ?: "")
                    }
                    var sourceName by remember(r.sourceId) {
                        mutableStateOf(stores.sources.get(r.sourceId)?.displayOrId ?: r.sourceId)
                    }
                    // Persisted import stats shape the preview placeholder
                    // before the first rendered frame (PreviewSurface's ratio
                    // fallback chain); 0/0 when the engine pass never probed.
                    var sourceDims by remember(r.sourceId) {
                        mutableStateOf(stores.sources.get(r.sourceId)?.let { it.width to it.height } ?: (0 to 0))
                    }
                    // Manual rotation delta (owner request 2026-11-11 §5):
                    // clip-keyed read of the persisted record; each rotate
                    // tap (the clip-info sheet's rows) accumulates the delta
                    // through RotationState.applyManual, persists via
                    // setManualRotation (normalized absolute, omit-when-
                    // default in project.json) and refreshes this state so
                    // the preview, the sheet's rotation row and both export
                    // enqueues all see the same value.
                    var manualRotation by remember(r.sourceId) {
                        mutableStateOf(stores.sources.get(r.sourceId)?.manualRotationDeg ?: 0)
                    }
                    // Gyro log attachment (gyro Phase 5): clip-keyed read of
                    // the persisted MediaSource.gyroId, refreshed after each
                    // attach/remove — the same shape as manualRotation. The
                    // probe result is keyed to the SAME id (a re-attach
                    // resets it); null = no log / failed probe, which the
                    // group maps to the honest no-data status.
                    var gyroId by remember(r.sourceId) {
                        mutableStateOf(stores.sources.get(r.sourceId)?.gyroId ?: "")
                    }
                    var gyroSync by remember(r.sourceId, gyroId) {
                        mutableStateOf<DoubleArray?>(null)
                    }
                    // AUD-02: the source's CURRENT audio link state, read
                    // per clip from the AudioStore (the same shape as the
                    // gyroId read above). The editor's audio transport and
                    // its honesty row render from this; an absent record is
                    // ATTACHED (AudioProject.link's default), so a source
                    // the audio model never touched previews exactly as
                    // before.
                    val audioLinkState by remember(r.sourceId) {
                        mutableStateOf(stores.audio.load().link(r.sourceId).state)
                    }
                    var sourceUri by remember(r.sourceId) {
                        mutableStateOf(stores.sources.get(r.sourceId)?.uri)
                    }
                    // Which engine opens the clip: the stored kind is
                    // authoritative; the container mime (ContentResolver) is
                    // the rescue for clips imported before detection landed.
                    // A null mime (resolver failed / non-content URI) falls
                    // back to the stored kind — SourcePathDecision handles it.
                    val sourceKind by remember(r.sourceId) {
                        mutableStateOf(stores.sources.get(r.sourceId)?.kind ?: SourceKind.MCRAW)
                    }
                    val sourceMime: String? by remember(r.sourceId) {
                        mutableStateOf(
                            sourceUri?.let { uri ->
                                try {
                                    context.contentResolver.getType(Uri.parse(uri))
                                } catch (e: Exception) {
                                    null
                                }
                            }
                        )
                    }
                    // Fresh read-only descriptor per render; PreviewRenderer
                    // closes it in a finally. -1 (open failed) degrades to
                    // the placeholder error, never a crash.
                    val sourceFdProvider: () -> Int = remember(r.sourceId) {
                        {
                            if (sourceUri == null) {
                                -1
                            } else {
                                try {
                                    context.contentResolver
                                        .openFileDescriptor(Uri.parse(sourceUri), "r")
                                        ?.detachFd() ?: -1
                                } catch (e: Exception) {
                                    -1
                                }
                            }
                        }
                    }
                    // Gyro sync probe (gyro Phase 5): runs once per (clip,
                    // log) pair, off the composition — it opens a throwaway
                    // Source on the clip's fd (the same sourceFdProvider the
                    // preview uses) and reads the copied .gcsv's path. A
                    // failure (bad .gcsv, no native lib) leaves gyroSync
                    // null — the NO_DATA verdict, never a fabricated one.
                    // The attach/remove flows below also write gyroSync
                    // directly (they probe synchronously), so this effect
                    // only needs to cover the clip-open re-probe.
                    LaunchedEffect(r.sourceId, gyroId) {
                        // Paused (2026-11-23): never probe, which also
                        // keeps the native sync/optical work from running.
                        if (gyroId.isBlank() || !StabilizationGate.gyroWorkAllowed()) {
                            gyroSync = null
                        } else {
                            val path = stores.gyros.pathFor(gyroId)
                            if (path == null) {
                                gyroSync = null
                            } else {
                                val fd = sourceFdProvider()
                                gyroSync = if (fd < 0) {
                                    null
                                } else {
                                    try {
                                        val probe = NativeSource.jniGyroSyncProbe(fd, path)
                                        // The runner owns the fd's lifetime:
                                        // close it here (the native side
                                        // dup'ed it on open).
                                        runCatching {
                                            ParcelFileDescriptor.adoptFd(fd).close()
                                        }
                                        probe
                                    } catch (e: Exception) {
                                        runCatching {
                                            ParcelFileDescriptor.adoptFd(fd).close()
                                        }
                                        null
                                    }
                                }
                            }
                        }
                    }
                    var clipInputProfile by remember(r.sourceId) {
                        mutableStateOf(stores.inputProfiles.get(r.sourceId))
                    }
                    var detectedLogProbe by remember(r.sourceId) {
                        mutableStateOf<com.ritim.ritimcraw.engine.ClipLogProbe.Found?>(null)
                    }
                    LaunchedEffect(r.sourceId) {
                        clipInputProfile = stores.inputProfiles.get(r.sourceId)
                        val source = stores.sources.get(r.sourceId)
                        if (source == null) {
                            sourceFd = -1
                            accessLost = false
                            sourceDims = 0 to 0
                        } else {
                            if (source.kind == SourceKind.ENCODED) {
                                // (2026-12-05 fix) Probe container log tags off the main thread for ClipInfo.
                                val found = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    runCatching {
                                        context.contentResolver.openFileDescriptor(Uri.parse(source.uri), "r")?.use { p ->
                                            java.io.FileInputStream(p.fileDescriptor).use { fis ->
                                                com.ritim.ritimcraw.engine.ClipLogProbe.readFromChannel(fis.channel)
                                            }
                                        }
                                    }.getOrNull()
                                }
                                detectedLogProbe = found
                                // If import probing just finished before editor open, refresh profile.
                                clipInputProfile = stores.inputProfiles.get(r.sourceId)
                            }
                            sourceDims = source.width to source.height
                            // First-open backfill (owner request §2b): a
                            // record imported before display names existed
                            // shows the id until the resolver can name it —
                            // fill it in now and refresh the top bar.
                            val filled = stores.sources.backfillDisplayName(r.sourceId)
                            // Original file name: frozen now for old records
                            // (only when provably the original).
                            stores.sources.backfillOriginalName(r.sourceId)
                            sourceOriginalName =
                                stores.sources.get(r.sourceId)?.originalName ?: ""
                            if (filled != null && filled.displayName.isNotBlank()) {
                                sourceName = filled.displayOrId
                                sources = stores.sources.all()
                            }
                            try {
                                val p = context.contentResolver
                                    .openFileDescriptor(Uri.parse(source.uri), "r")
                                if (p == null) {
                                    accessLost = true
                                } else {
                                    pfd = p
                                    sourceFd = p.fd
                                    accessLost = false
                                }
                            } catch (e: Exception) {
                                accessLost = true
                            }
                        }
                    }
                    DisposableEffect(r.sourceId) {
                        onDispose { runCatching { pfd?.close() } }
                    }
                    // Opening a clip re-checks its proxy (per mode); the user is waiting, so it jumps the queue.
                    LaunchedEffect(r.sourceId, proxyEffectiveMode) {
                        stores.sources.get(r.sourceId)?.let {
                            proxyConsider(it.fingerprint, com.ritim.ritimcraw.proxy.ProxyTrigger.EDITOR_OPEN)
                        }
                    }
                    ClipEditorScreen(
                        sourceId = r.sourceId,
                        onBack = { editorSourceId = null },
                        // B4 (brief 04 storage): the access-lost notice's
                        // source story — true while any saved source is
                        // NOT_CONNECTED (the unplugged SSD case), with the
                        // shortcut routing to the Sources screen (the
                        // re-plug story + the re-link path live there and
                        // on the library's degraded rows).
                        storageOffline = SourceHealth.anyStorageOffline(
                            savedSources.map { sourceStatuses[it.uri] ?: SourceStatus.CONNECTED },
                        ),
                        onOpenSources = { sourcesOpen = true },
                        initialGrade = stores.grades.get(r.sourceId),
                        // F1-6: the clip's schema-2 record reader — the
                        // render sites read it per request so a NODES/DRT
                        // grade's chain rides the wire (a v1-grade record
                        // parses to its v2 twin; a null chain stays the
                        // legacy fast path, bit-identical — K2).
                        gradeV2For = { stores.grades.getV2(r.sourceId) },
                        // putPreservingChain: a slider edit must not delete the clip's own node chain (the plain put
                        // replaces the whole record with the GradeK's chainless twin).
                        onGradeChange = { g -> stores.grades.putPreservingChain(r.sourceId, g) },
                        nodesFor = { stores.grades.getV2(r.sourceId)?.nodes ?: emptyList() },
                        onNodesChange = { list -> stores.grades.putNodes(r.sourceId, list) },
                        // F1-8d: the Output card's read/write seams (putOutput replaces only the output
                        // group; the record's chain and GradeK fields stay).
                        outputFor = {
                            stores.grades.getV2(r.sourceId)?.output
                                ?: com.ritim.ritimcraw.data.grade2.OutputTransformV2()
                        },
                        onOutputChange = { o -> stores.grades.putOutput(r.sourceId, o) },
                        // (E1c) the export sheet's time estimate: this device's
                        // last measured MP4 export speed (null until one ran).
                        exportRate = ExportSheetModel.latestRate(exportJobs),
                        onExport = { target, resolutionW, resolutionH, exportSettings ->
                            // Snapshot the CURRENT grade at queue time (the
                            // spec: a later edit must not change an in-flight
                            // export) and enqueue; the runner picks it up.
                            // The output name is captured from the clip's
                            // display name (owner request §2b: real file
                            // name, cleaned; null when the resolver could
                            // not name it — the job then uses the legacy
                            // <sourceId>-<target> name).
                            val display = stores.sources.get(r.sourceId)?.displayName
                            val v2Snapshot = stores.grades.getV2(r.sourceId)
                                ?.takeIf { com.ritim.ritimcraw.export.ExportStore.chainWireFor(it) != null }
                            stores.exports.add(
                                ExportJob(
                                    id = "job-" + System.nanoTime(),
                                    sourceId = r.sourceId,
                                    snapshot = stores.grades.get(r.sourceId),
                                    target = target,
                                    state = State.QUEUED,
                                    snapshotChainWire = com.ritim.ritimcraw.export.ExportStore.chainWireFor(v2Snapshot),
                                    snapshotV2 = v2Snapshot,
                                    // The RAW display name, not displayOrId: an
                                    // unnamed clip must fall to the legacy
                                    // <sourceId>-<target> name, not capture
                                    // "<id>.dng".
                                    outputName = display?.takeIf { it.isNotBlank() }
                                        ?.let { ExportQueue.displayOutputName(it, target, exportSettings.takeIf { target == Target.MP4 }) },
                                    // Manual rotation snapshot at queue time
                                    // (§5, the grade-snapshot rule): a later
                                    // rotate tap must not change an in-flight
                                    // export.
                                    manualRotationDeg = manualRotation,
                                    // Render backend snapshot at queue time
                                    // (GPU deliverable F, §10): the job
                                    // carries what the settings picker held
                                    // when the user tapped export — a later
                                    // settings change must not flip an
                                    // in-flight export. Only MP4 jobs reach
                                    // the GPU seam (the writer's Surface
                                    // mode); DNG/PHOTO/LINEAR ignore it.
                                    // (E1d) a 10-bit export exists only on the GPU
                                    // encoder-surface path, so such a job asks for it
                                    // whatever the settings picker holds; the exporter
                                    // re-plans 8-bit (reason on the report) when the
                                    // grade, size or device cannot use it.
                                    renderBackend = if (target == Target.MP4 && exportSettings?.bitDepth == 10) {
                                        RenderBackend.GPU_EXPERIMENTAL
                                    } else {
                                        renderBackend
                                    },
                                    // Resolution bound snapshot at queue time
                                    // (owner request 2026-11-13, the same
                                    // grade-snapshot rule): the pair the
                                    // export sheet's chip showed — a later
                                    // chip tap must not change an in-flight
                                    // export. Null pair = Original (the
                                    // source's effective size), exactly what
                                    // every pre-picker export produced; only
                                    // MP4 jobs carry a pair (DNG/LINEAR have
                                    // no resolution seam).
                                    resolutionW = resolutionW,
                                    resolutionH = resolutionH,
                                    // Audio choice snapshot at queue time
                                    // (QA-15 / EX-11): a retry after a kill
                                    // starts with the SAME audio choice even
                                    // if the user detached/reattached since.
                                    // Only MP4 carries audio; null elsewhere.
                                    audioLink = if (target == Target.MP4) {
                                        stores.audio.load().link(r.sourceId).state
                                    } else {
                                        null
                                    },
                                    // (E1) the MP4 choices the sheet showed,
                                    // snapshotted at queue time like the grade:
                                    // a later sheet change must not alter an
                                    // in-flight export, and Retry keeps them.
                                    // Only MP4 jobs carry settings.
                                    settings = if (target == Target.MP4) exportSettings else null,
                                )
                            )
                            exportJobs = stores.exports.all()
                            queueKick += 1
                            enqueueFeedback()
                        },
                        // ---- CinemaDNG sequence (night E-F) ----
                        // The sheet's CINEMA_DNG tap queues a MARKER job
                        // (cinemaDng != null routes to the sequence
                        // exporter; Target stays the persisted format's
                        // DNG). The snapshot is the sheet's own settings
                        // (folder + range + timecode + the clip facts) —
                        // the same grade-snapshot rule: a later sheet
                        // change must not alter an in-flight export.
                        onExportCinemaDng = { cinemaSettings ->
                            val v2Snapshot = stores.grades.getV2(r.sourceId)
                                ?.takeIf { com.ritim.ritimcraw.export.ExportStore.chainWireFor(it) != null }
                            stores.exports.add(
                                ExportJob(
                                    id = "job-" + System.nanoTime(),
                                    sourceId = r.sourceId,
                                    snapshot = stores.grades.get(r.sourceId),
                                    // The persisted-format convention (the
                                    // timeline precedent): the marker owns
                                    // the routing, the target names the
                                    // family the row shows.
                                    target = Target.DNG,
                                    state = State.QUEUED,
                                    cinemaDng = cinemaSettings,
                                    snapshotChainWire = com.ritim.ritimcraw.export.ExportStore.chainWireFor(v2Snapshot),
                                    snapshotV2 = v2Snapshot,
                                )
                            )
                            exportJobs = stores.exports.all()
                            queueKick += 1
                            enqueueFeedback()
                        },
                        // ---- Photo export sheet (RAW-11 Frame Picker -> WP 9.4) ----
                        // Exports the transport's CURRENT frame through the
                        // SAME serial queue in the sheet's format. The grade
                        // snapshot is taken at queue time: separate = false
                        // carries the clip's CURRENT grade (the photo matches
                        // the preview), separate = true a FRESH neutral grade.
                        // PNG = the RAW-11 photo job; JPEG / Ultra HDR = a
                        // PHOTO job with the still marker (StillExporter);
                        // DNG = the single-frame DNG job at this frame.
                        onExportPhoto = { frameIndex, request ->
                            val display = stores.sources.get(r.sourceId)?.displayName
                            val dng = request.format == com.ritim.ritimcraw.export.PhotoExportFormat.DNG
                            val separate = request.separate && !dng
                            val still = request.stillSettings()
                            val target = if (dng) Target.DNG else Target.PHOTO
                            val v2Snapshot = if (separate) null else stores.grades.getV2(r.sourceId)
                                ?.takeIf { com.ritim.ritimcraw.export.ExportStore.chainWireFor(it) != null }
                            stores.exports.add(
                                ExportJob(
                                    id = "job-" + System.nanoTime(),
                                    sourceId = r.sourceId,
                                    snapshot = PhotoDevelop.snapshotFor(
                                        stores.grades.get(r.sourceId),
                                        separate,
                                    ),
                                    target = target,
                                    state = State.QUEUED,
                                    frameIndex = frameIndex,
                                    outputName = display?.takeIf { it.isNotBlank() }
                                        ?.let { ExportQueue.displayOutputName(it, target, still = still) },
                                    // Manual rotation snapshot at queue time
                                    // (§5, the grade-snapshot rule).
                                    manualRotationDeg = manualRotation,
                                    // Render backend snapshot at queue time
                                    // (GPU deliverable F, §10) — the photo
                                    // paths render on the CPU reference
                                    // regardless; the snapshot keeps the
                                    // job's record honest.
                                    renderBackend = renderBackend,
                                    snapshotChainWire = com.ritim.ritimcraw.export.ExportStore.chainWireFor(v2Snapshot),
                                    snapshotV2 = v2Snapshot,
                                    still = still,
                                    // WP 11.3: ML noise reduction rides only on a still job.
                                    mlDenoise = request.mlDenoise?.takeIf { still != null },
                                )
                            )
                            exportJobs = stores.exports.all()
                            queueKick += 1
                            enqueueFeedback()
                        },
                        // ---- Clean frame (stack, WP 10.3) ----
                        // Queues the stacked DNG through the SAME serial
                        // queue (background engine thread, staging,
                        // Exports + media publish). Target DNG names the
                        // file family; the stack marker owns the routing.
                        // The grade snapshot carries the crop and the DCP
                        // handle exactly like a single-frame DNG job.
                        onStackFrame = { frameIndex, frameCount, robustness ->
                            val display = stores.sources.get(r.sourceId)?.displayName
                            val id = "job-" + System.nanoTime()
                            stores.exports.add(
                                ExportJob(
                                    id = id,
                                    sourceId = r.sourceId,
                                    snapshot = stores.grades.get(r.sourceId),
                                    target = Target.DNG,
                                    state = State.QUEUED,
                                    frameIndex = frameIndex,
                                    outputName = display?.takeIf { it.isNotBlank() }
                                        ?.let { ExportQueue.displayOutputName(it.substringBeforeLast('.', it) + "-stack", Target.DNG) },
                                    manualRotationDeg = manualRotation,
                                    stack = com.ritim.ritimcraw.export.StackDngSettings(
                                        frameCount = frameCount,
                                        robustness = robustness,
                                    ),
                                )
                            )
                            exportJobs = stores.exports.all()
                            queueKick += 1
                            enqueueFeedback()
                            id
                        },
                        stackJobFor = { id -> exportJobs.firstOrNull { it.id == id } },
                        onCancelExport = { id ->
                            queue.cancel(id)
                            exportJobs = stores.exports.all()
                        },
                        sourceFd = sourceFd,
                        sourceFdProvider = sourceFdProvider,
                        // ---- Proxy playback (G3, additive) ----
                        // The clip's playable proxy, resolved through the
                        // runtime's own gate at session open ([ProxyPlaybackGate]
                        // applies the E2 switch rule; the cache's playable is
                        // the never-half gate). -1 = NO PLAYABLE PROXY (the
                        // cache holds none for this clip's signature — or the
                        // runtime has no job for it); the ORIGINAL fd opens.
                        // NOTE (the auditor's finding 3): this seam is NOT
                        // flag-conditional — while proxyEnabled
                        // is false the runtime is never started and no build
                        // ever runs, so nothing resolves and the answer is -1
                        // BECAUSE THE CACHE IS EMPTY; if the flag is turned
                        // off again AFTER proxies were built, the built
                        // proxies KEEP PLAYING (reading the cache is safe —
                        // the never-half gate is the cache's own contract).
                        // The fingerprint is resolved LIVE (the queue's own
                        // rule: the session must see the clip as it is when
                        // it opens).
                        proxyStatus = if (proxyEffectiveMode == com.ritim.ritimcraw.proxy.ProxyMode.OFF) {
                            com.ritim.ritimcraw.proxy.ProxyStatus.None
                        } else {
                            stores.sources.get(r.sourceId)?.let { proxyStatuses[it.fingerprint] }
                                ?: com.ritim.ritimcraw.proxy.ProxyStatus.None
                        },
                        proxyMenuVisible = com.ritim.ritimcraw.proxy.ProxyImportDecision.manualActionsVisible(proxyEffectiveMode),
                        onCreateProxy = {
                            stores.sources.get(r.sourceId)?.let { proxyCreate(listOf(it.fingerprint)) }
                        },
                        onDeleteProxy = {
                            stores.sources.get(r.sourceId)?.let { proxyDelete(listOf(it.fingerprint)) }
                        },
                        proxyOpenFd = {
                            val rec = stores.sources.get(r.sourceId)
                            rec?.let { proxyRuntime.openPlaybackProxy(it.fingerprint) } ?: -1
                        },
                        // G3/MCRAW + the play/pause color fix (2026-11-28):
                        // an MCRAW clip's proxy carries the neutral-develop
                        // proxy transfer (the signature's own
                        // mcrawTransferVersion=1 — the container cannot
                        // declare it); an ENCODED clip's proxy carries the
                        // SOURCE's own transfer (the proxy's pixels ARE the
                        // source's — Transformer's KEEP_HDR never tone-maps —
                        // but the encoder writes its OWN container tags, and
                        // a hardware HEVC encoder that got no color keys tags
                        // its output SDR-video, which the playback would then
                        // decode with the Rec.709 inverse: PLAY showed the
                        // flat log look while PAUSE showed the graded frame,
                        // the owner's 02:3x finding). The pin resolves the
                        // SOURCE's measured transfer (null = the record
                        // carries none — the container's tags then stand,
                        // the honest fallback).
                        proxyMcrawTransfer =
                            if (sourceKind == com.ritim.ritimcraw.data.SourceKind.MCRAW ||
                                sourceKind == com.ritim.ritimcraw.data.SourceKind.DNG_SEQUENCE
                            ) {
                                com.ritim.ritimcraw.data.color.SourceTransfer.McrawProxy
                            } else {
                                com.ritim.ritimcraw.proxy.sourceTransferOf(
                                    stores.metadata.get(r.sourceId)?.transfer?.value,
                                )
                            },
                        // A2 (12-parity): the clip's INPUT TRANSFORM choice
                        // (Auto / Raw Log Bypass) from the shared store — one
                        // value, read by the preview session open, the proxy
                        // switch and the exports below (the parity rule).
                        // (2026-12-05 fix) Backed by Compose state so tapping the
                        // row recomposes and reopens the session immediately, plus
                        // surfaces ClipLogProbe's container tag in ClipInfo.
                        inputProfile = clipInputProfile,
                        detectedLogTag = detectedLogProbe?.let { found ->
                            found.curve?.displayLabel
                                ?: when {
                                    found.xiaomiLogSwitch -> stringResource(R.string.editor_input_transform_detected_xiaomi)
                                    found.instaApp -> stringResource(R.string.editor_input_transform_detected_insta_app)
                                    found.dolbyVision -> "Dolby Vision"
                                    else -> null
                                }
                        },
                        onInputProfileChange = { p ->
                            stores.inputProfiles.put(r.sourceId, p)
                            clipInputProfile = p
                        },
                        // In-session switch: the tick bumps when a build for
                        // this clip lands; the screen reopens at the next
                        // seek/play through the runtime's gate (maybeSwitch).
                        proxyLandedTick = stores.sources.get(r.sourceId)?.let {
                            proxyLandedTicks[it.fingerprint]
                        } ?: 0,
                        proxySwitchFd = {
                            val rec = stores.sources.get(r.sourceId)
                            rec?.let { proxyRuntime.switchPlaybackProxy(it.fingerprint) } ?: -1
                        },
                        // The ORIGINAL clip's audio facts for a proxy-opened
                        // session (the plan's "ses orijinalden çalar, proxy'de
                        // ses yok" — the proxy is video-only): resolved from
                        // the ORIGINAL's measured metadata record. The audio
                        // DESCRIPTOR stays sourceFdProvider (the original's
                        // fd) — only the FACTS ride the session's open, and
                        // only when a proxy opened (the screen's own
                        // openedFromProxy flag decides that).
                        proxyAudioFacts = stores.sources.get(r.sourceId)?.let { rec ->
                            stores.metadata.get(rec.id)?.audio?.value?.let { a ->
                                a.sampleRateHz to a.channels
                            }
                        },
                        // The session-close seam: the runtime's gate releases
                        // the proxy's in-use protection with the session.
                        onProxySessionClose = {
                            stores.sources.get(r.sourceId)?.let {
                                proxyRuntime.closePlaybackProxy(it.fingerprint)
                            }
                        },
                        onPlaybackStateChanged = { playing ->
                            if (!playing && com.ritim.ritimcraw.util.FeatureFlags.proxyEnabled) {
                                proxyRuntime.kick()
                            }
                        },
                        accessLost = accessLost,
                        sourceWidth = sourceDims.first,
                        sourceHeight = sourceDims.second,
                        sourceKind = sourceKind,
                        sourceMime = sourceMime,
                        // (E5-B, night G1) The clip's own audio description
                        // from the import metadata — the export sheet's
                        // Source row display fact (the exporter reads the
                        // real description from the native session).
                        sourceAudioFacts = {
                            val audio = stores.metadata.get(r.sourceId)?.audio?.value
                            intArrayOf(audio?.sampleRateHz ?: 0, audio?.channels ?: 0)
                        },
                        // The top bar's clip name (§2b): display name with
                        // the id as fallback — displayOrId never blank.
                        sourceName = sourceName,
                        sourceOriginalName = sourceOriginalName,
                        onDngSequenceStats = { frames, durationUs ->
                            stores.sources.setFrameStats(r.sourceId, frames, durationUs)
                            sources = stores.sources.all()
                        },
                        onRenameClip = { name ->
                            val accepted = renameClipWithFile(r.sourceId, name)
                            if (accepted) {
                                stores.sources.get(r.sourceId)?.let {
                                    sourceName = it.displayOrId
                                    // The file moved: later per-frame opens
                                    // must follow the new document uri.
                                    sourceUri = it.uri
                                }
                                sources = stores.sources.all()
                            }
                            accepted
                        },
                        // ---- LUT wiring (COL-07, managed interpretations
                        // 2026-11-13) ----
                        lutEntries = lutEntries,
                        // ---- WP 6.5: DCP camera profile store + camera model match ----
                        cameraProfileEntries = cameraProfileEntries,
                        clipCameraModel = stores.metadata.get(r.sourceId)?.camera?.value,
                        onImportCameraProfile = { uri, fallbackName ->
                            stores.cameraProfiles.import(uri, AndroidUriResolver(context), fallbackName).also {
                                if (it.isSuccess) cameraProfileEntries = stores.cameraProfiles.all()
                            }
                        },
                        onDeleteCameraProfile = { profile ->
                            stores.cameraProfiles.delete(profile.id)
                            com.ritim.ritimcraw.engine.DcpProfileHandles.evict(profile.id)
                            cameraProfileEntries = stores.cameraProfiles.all()
                        },
                        // Import = copy under the user-confirmed name +
                        // interpretation, then the native probe as
                        // VALIDATION only. A probe failure (bad .cube, or
                        // no native lib) removes the JUST-CONFIRMED
                        // binding — removeBinding, never remove: two
                        // interpretations of one blob share the record
                        // list, and a failed second import must not
                        // delete the first interpretation's record.
                        onImportLut = { uri, name, interp ->
                            try {
                                val imported = stores.luts.import(uri, name, interp)
                                val path = stores.luts.pathFor(imported.id)
                                if (path == null) {
                                    stores.luts.removeBinding(imported.id, interp)
                                    lutEntries = stores.luts.all()
                                    Result.failure(
                                        IllegalStateException(
                                            context.getString(R.string.editor_lut_import_failed)
                                        )
                                    )
                                } else {
                                    try {
                                        // The probe VALIDATES the cube. The
                                        // sheet's confirmed Name stands as
                                        // the display name (the user's
                                        // explicit choice supersedes the
                                        // pre-dialog TITLE rename); a
                                        // blank confirm keeps import's own
                                        // fallback (the id).
                                        NativeSource.jniLutProbe(path)
                                        if (name.isNotBlank()) {
                                            stores.luts.setTitle(imported.id, name)
                                        }
                                        lutEntries = stores.luts.all()
                                        Result.success(imported)
                                    } catch (e: Exception) {
                                        // The cube does not parse: drop the
                                        // confirmed binding — an unapplicable
                                        // LUT must not stay selectable.
                                        stores.luts.removeBinding(imported.id, interp)
                                        lutEntries = stores.luts.all()
                                        Result.failure(e)
                                    }
                                }
                            } catch (e: Exception) {
                                Result.failure(e)
                            }
                        },
                        onEditLutInterp = { lut, name, interp ->
                            // "Edit interpretation" (owner request
                            // 2026-11-13): a NEW binding revision on the
                            // same blob — bindInterp never mutates and
                            // never re-imports (the copied cube is
                            // reused). The confirmed name renames every
                            // record sharing the blob (setTitle's
                            // rule: the name belongs to the cube).
                            if (name.isNotBlank() && name != lut.name) {
                                stores.luts.setTitle(lut.id, name)
                            }
                            stores.luts.bindInterp(lut.id, interp, fallbackName = name)
                            lutEntries = stores.luts.all()
                        },
                        onRemoveLut = { lut ->
                            // Per-record removal: only THIS (id, interp)
                            // binding goes; the copied cube file goes only
                            // when it was the blob's last record, so a
                            // sibling interpretation stays usable.
                            stores.luts.removeBinding(lut.id, lut.interp)
                            lutEntries = stores.luts.all()
                        },
                        lutPathFor = { id -> stores.luts.pathFor(id) },
                        // ---- Exposure keyframes (F-16, AE-01) ----
                        // The clip's manual exposure lane: read per clip
                        // (the same getV2 read the output card's reader
                        // seam uses — the lane rides the develop group),
                        // each strip edit persisted through putExposureKeys
                        // (only the lane is rewritten; the chain, output
                        // and sliders stay). The exporter resolves the
                        // same lane through its own exposureLaneFor seam.
                        exposureKeysFor = {
                            stores.grades.getV2(r.sourceId)?.develop?.exposureKeys
                                ?: com.ritim.ritimcraw.data.ExposureKeyframes()
                        },
                        onExposureKeysChange = { lane ->
                            stores.grades.putExposureKeys(r.sourceId, lane)
                        },
                        // ---- Presets (owner request 2026-11-11 §4) ----
                        // The rows live in the clip-info sheet; AppNav owns
                        // the store. Save snapshots the clip's CURRENT grade
                        // (the same store-backed read the export snapshot
                        // uses), delete removes by id; both refresh the
                        // list state so the sheet stays current.
                        presets = presetEntries,
                        onSavePreset = { name ->
                            stores.presets.put(name, stores.grades.get(r.sourceId))
                            presetEntries = stores.presets.all()
                        },
                        onRemovePreset = { id ->
                            stores.presets.remove(id)
                            presetEntries = stores.presets.all()
                        },
                        // ---- Preview quality (owner request
                        // 2026-11-11b §3) ----
                        // The CURRENT app-level choice: playback + scrub
                        // renders read it per request; pause/clip-end
                        // settle semantics are unchanged inside the editor.
                        previewQuality = previewQuality,
                        autoHidePlayerBar = autoHidePlayerBar,
                        // ---- Manual rotation (owner request 2026-11-11 §5) ----
                        // The editor displays the persisted delta; a rotate
                        // tap accumulates ±90 through the pure
                        // RotationState.applyManual, persists the normalized
                        // absolute value (per clip, omit-when-default), and
                        // refreshes the clip-keyed state. Exports snapshot it
                        // at enqueue above.
                        // Owner request 2026-11-14 ("user footage'ı sağa sola
                        // döndürdüyse thumbnail'in ikonu da sağa sola
                        // dönmeli"): a persisted rotation change also
                        // INVALIDATES the Library icon — the file is
                        // re-developed (Option A over a display-time
                        // graphicsLayer: rotation is per-clip, persisted and
                        // a discrete ±90 tap, not an interactive-frequent
                        // gesture, so a one-off re-develop is cheap and the
                        // icon is then physically correct everywhere). The
                        // remove deletes both the icon and any stale master,
                        // and the CURRENT Library visit's bounded backfill
                        // (every return is a fresh composition) regenerates
                        // with the fresh rotation — the generation revision
                        // then swaps the icon in place, no re-entering the
                        // editor (owner finding 2026-11-14).
                        manualRotationDeg = manualRotation,
                        onRotate = { byDeg ->
                            val next = com.ritim.ritimcraw.data.RotationState.applyManual(
                                manualRotation, byDeg,
                            )
                            val updated = stores.sources.setManualRotation(r.sourceId, next)
                            if (updated != null) {
                                manualRotation = updated.manualRotationDeg
                                thumbnailStore.remove(r.sourceId)
                                // The Library row reads the record (and the
                                // icon path) from this list state, so it
                                // must see the fresh value when the user
                                // returns (the same refresh the delete and
                                // relink paths do after their store writes).
                                sources = stores.sources.all()
                            }
                        },
                        // ---- Stabilization wiring (gyro Phase 5) ----
                        // The persisted attachment drives the group's
                        // status; the probe's numbers arrive through
                        // gyroSync above. Attach = copy + probe + persist:
                        // a probe failure removes the entry again so the
                        // library never holds an unusable log (the same
                        // rule as a bad .cube), and the message reaches
                        // the group's local error line.
                        gyroId = gyroId,
                        gyroNameFor = { id ->
                            if (id.isBlank()) null else stores.gyros.get(id)?.name
                        },
                        // Gyro Phase 5: the pump resolves the attached log's
                        // path per render request through this (null = no
                        // warp) — the same keying as the export arm above.
                        gyroPathFor = { id ->
                            if (id.isBlank()) null else stores.gyros.pathFor(id)
                        },
                        // ---- Image-based stabilization (S5, brif 2026-11-27) ----
                        // The clip's fingerprint keys the analysis cache;
                        // the analyze/cancel/reanalyze seams route the
                        // editor's card to the app-lifetime service; the
                        // probe seam reads the CURRENT plan's numbers for
                        // the confidence card. MCRAW clips analyze through
                        // the fd leg, ENCODED through the decoder-fed push
                        // leg (the service picks by the stored kind).
                        stabFingerprint = stores.sources.get(r.sourceId)?.fingerprint ?: "",
                        onStabAnalyze = {
                            val rec = stores.sources.get(r.sourceId)
                            if (rec != null) {
                                val recMime = try {
                                    context.contentResolver.getType(android.net.Uri.parse(rec.uri))
                                } catch (e: Exception) { null }
                                if (com.ritim.ritimcraw.engine.SourcePathDecision.decide(
                                        rec.kind, recMime,
                                    ) == com.ritim.ritimcraw.engine.SourcePath.ENCODED
                                ) {
                                    imageStabService.requestEncoded(
                                        rec.fingerprint,
                                        com.ritim.ritimcraw.engine.ImageStabEncodedSource(
                                            fdOpener = {
                                                context.contentResolver.openFileDescriptor(
                                                    android.net.Uri.parse(rec.uri), "r",
                                                )?.detachFd() ?: -1
                                            },
                                        ),
                                    )
                                } else {
                                    imageStabService.request(
                                        rec.fingerprint,
                                        com.ritim.ritimcraw.engine.ImageStabAndroid.fdSource(context, rec.uri),
                                    )
                                }
                            }
                        },
                        onStabCancel = {
                            stores.sources.get(r.sourceId)?.let {
                                imageStabService.cancel(it.fingerprint)
                            }
                        },
                        onStabReanalyze = {
                            val rec = stores.sources.get(r.sourceId)
                            if (rec != null) {
                                imageStabService.forget(rec.fingerprint)
                                val recMime = try {
                                    context.contentResolver.getType(android.net.Uri.parse(rec.uri))
                                } catch (e: Exception) { null }
                                if (com.ritim.ritimcraw.engine.SourcePathDecision.decide(
                                        rec.kind, recMime,
                                    ) == com.ritim.ritimcraw.engine.SourcePath.ENCODED
                                ) {
                                    imageStabService.requestEncoded(
                                        rec.fingerprint,
                                        com.ritim.ritimcraw.engine.ImageStabEncodedSource(
                                            fdOpener = {
                                                context.contentResolver.openFileDescriptor(
                                                    android.net.Uri.parse(rec.uri), "r",
                                                )?.detachFd() ?: -1
                                            },
                                        ),
                                    )
                                } else {
                                    imageStabService.request(
                                        rec.fingerprint,
                                        com.ritim.ritimcraw.engine.ImageStabAndroid.fdSource(context, rec.uri),
                                    )
                                }
                            }
                        },
                        // S5 preview-leg wiring (audit finding 2,
                        // 2026-11-28): the COMPLETE analysis file's path
                        // for a fingerprint — the cache's own answer. The
                        // editor's attach effect loads it into the clip's
                        // session handle when the analysis turns Done,
                        // which is what makes the preview warp and the
                        // confidence card appear.
                        stabAnalysisPathFor = { fingerprint ->
                            imageStabService.analysisPath(fingerprint)
                        },
                        stabProbe = {
                            // The probe runs through the editor's own
                            // session (imageStabProbe on the engine
                            // thread, the stabZoomProbe precedent) — the
                            // effect above re-probes after the attach.
                            // This seam stays as the sessionless fallback.
                            null
                        },
                        stabStatusFlow = { fingerprint ->
                            imageStabService.statusFlow(fingerprint)
                        },
                        gyroSync = gyroSync,
                        containerFocalMm = (gyroSync?.get(3) ?: 0.0).toFloat(),
                        onAttachGyro = { uri, fallbackName ->
                            try {
                                val imported = stores.gyros.import(uri, fallbackName)
                                val path = stores.gyros.pathFor(imported.id)
                                if (path == null) {
                                    stores.gyros.remove(imported.id)
                                    Result.failure(
                                        IllegalStateException(
                                            context.getString(
                                                R.string.editor_stabilization_gyro_import_failed
                                            )
                                        )
                                    )
                                } else {
                                    val fd = sourceFdProvider()
                                    if (fd < 0) {
                                        stores.gyros.remove(imported.id)
                                        Result.failure(
                                            IllegalStateException(
                                                context.getString(
                                                    R.string.editor_stabilization_gyro_import_failed
                                                )
                                            )
                                        )
                                    } else {
                                        try {
                                            val probe = NativeSource.jniGyroSyncProbe(fd, path)
                                            runCatching {
                                                ParcelFileDescriptor.adoptFd(fd).close()
                                            }
                                            if (probe == null || probe.size < 5) {
                                                // The log does not parse or
                                                // the anchors are absent:
                                                // drop it — an unusable log
                                                // must not stay attached.
                                                stores.gyros.remove(imported.id)
                                                Result.failure(
                                                    IllegalStateException(
                                                        context.getString(
                                                            R.string.editor_stabilization_gyro_import_failed
                                                        )
                                                    )
                                                )
                                            } else {
                                                val updated =
                                                    stores.sources.setGyro(r.sourceId, imported.id)
                                                if (updated != null) {
                                                    gyroId = updated.gyroId
                                                    gyroSync = probe
                                                }
                                                Result.success(probe)
                                            }
                                        } catch (e: Exception) {
                                            runCatching {
                                                ParcelFileDescriptor.adoptFd(fd).close()
                                            }
                                            stores.gyros.remove(imported.id)
                                            Result.failure(e)
                                        }
                                    }
                                }
                            } catch (e: Exception) {
                                Result.failure(e)
                            }
                        },
                        onRemoveGyro = {
                            val updated = stores.sources.setGyro(r.sourceId, "")
                            if (updated != null) {
                                gyroId = updated.gyroId
                                gyroSync = null
                            }
                        },
                        // AUD-02: the per-clip link state read above — the
                        // editor's audio transport gate + honesty row.
                        audioLinkState = audioLinkState,
                        // Render backend (M4 commit b): the settings
                        // picker's CURRENT choice rides the editor's
                        // preview dispatch — GPU_EXPERIMENTAL routes
                        // eligible preview requests through the GPU preview
                        // session (the SurfaceView window path); every
                        // other value keeps the CPU preview path
                        // byte-identical.
                        renderBackend = renderBackend,
                        // A1 async stats (owner request 2026-11-23): the
                        // debug Settings row's persisted state, read fresh
                        // at editor composition (the row lives on a
                        // different screen). The native atomic remains the
                        // authoritative kill-switch fold; this keeps the
                        // Kotlin-side per-request mode decision honest.
                        previewStatsEnabled = stores.previewStats.current(),
                        // Scrub frames (F2-C3 wiring): the persisted toggle,
                        // snapshotted at editor composition like every other
                        // scalar — the screen owns no store (the renderBackend
                        // pattern), so a Settings flip applies to the NEXT
                        // editor open.
                        scrubFramesEnabled = scrubFramesEnabled,
                    )
                }
            } else {
                // Real HorizontalPager for the four browse tabs (Library,
                // Projects, Exports, Settings):
                //  - beyondViewportPageCount = 1 keeps adjacent pages
                //    already composed and laid out so dragging never
                //    hitches on frame 0;
                //  - 1:1 finger tracking with both pages moving together
                //    and zero cross-fade ghosting;
                //  - critically damped spring fling settle + smooth
                //    FastOutSlowInEasing scroll on bottom-bar/rail taps;
                //  - child horizontal gestures (Exports' SwipeToDismissBox,
                //    Settings' ThemeSlider) win bottom-up in Compose's
                //    Main pass before the pager claims horizontal drags.
                val pagerState = rememberPagerState(
                    initialPage = Destination.entries.indexOf(destination).coerceAtLeast(0),
                ) { Destination.entries.size }
                var programmaticTargetPage by remember { mutableStateOf<Int?>(null) }

                LaunchedEffect(pagerState) {
                    snapshotFlow { pagerState.currentPage }
                        .collect { page ->
                            if (programmaticTargetPage == null) {
                                val pageDest = Destination.entries.getOrNull(page)
                                if (pageDest != null && pageDest != destination) {
                                    destination = pageDest
                                }
                            }
                        }
                }

                LaunchedEffect(destination) {
                    val targetPage = Destination.entries.indexOf(destination)
                    if (targetPage >= 0 &&
                        pagerState.targetPage != targetPage &&
                        pagerState.currentPage != targetPage
                    ) {
                        programmaticTargetPage = targetPage
                        try {
                            pagerState.animateScrollToPage(
                                page = targetPage,
                                animationSpec = tabPagerScrollSpec(),
                            )
                        } finally {
                            if (programmaticTargetPage == targetPage) {
                                programmaticTargetPage = null
                            }
                        }
                    }
                }

                HorizontalPager(
                    state = pagerState,
                    beyondViewportPageCount = 1,
                    flingBehavior = PagerDefaults.flingBehavior(
                        state = pagerState,
                        snapPositionalThreshold = 0.35f,
                        snapAnimationSpec = tabPagerFlingSpec(),
                    ),
                    key = { Destination.entries[it].name },
                    modifier = Modifier.fillMaxSize(),
                ) { page ->
                    val d = Destination.entries[page]
                    val isActivePage = d == destination
                    when (d) {
                            Destination.LIBRARY -> LibraryScreen(
                                isActivePage = isActivePage,
                                onImportDngSequence = launchDngSequenceImport,
                                sources = sources,
                                // The toolbar's persisted sort + view state
                                // (library toolbar redesign, 2026-11-16):
                                // AppNav owns the store writes so the choices
                                // survive restarts; the screen renders from
                                // the passed values only — the
                                // previewQuality/renderBackend wiring shape.
                                sortKey = librarySortKey,
                                sortAscending = librarySortAscending,
                                viewMode = libraryViewMode,
                                onSortKeyChange = { key ->
                                    stores.libraryPrefs.putSortKey(key)
                                    librarySortKey = key
                                },
                                onSortAscendingChange = { ascending ->
                                    stores.libraryPrefs.putAscending(ascending)
                                    librarySortAscending = ascending
                                },
                                onViewModeChange = { mode ->
                                    stores.libraryPrefs.putViewMode(mode)
                                    libraryViewMode = mode
                                },
                                onOpenClip = { sourceId -> editorSourceId = sourceId },
                                proxyStatusFor = { id ->
                                    if (proxyEffectiveMode == com.ritim.ritimcraw.proxy.ProxyMode.OFF) {
                                        com.ritim.ritimcraw.proxy.ProxyStatus.None
                                    } else {
                                        sources.firstOrNull { it.id == id }?.let { proxyStatuses[it.fingerprint] }
                                            ?: com.ritim.ritimcraw.proxy.ProxyStatus.None
                                    }
                                },
                                proxyMenuVisible = com.ritim.ritimcraw.proxy.ProxyImportDecision.manualActionsVisible(proxyEffectiveMode),
                                onCreateProxy = { ids ->
                                    proxyCreate(sources.filter { it.id in ids }.map { it.fingerprint })
                                },
                                onDeleteProxy = { ids ->
                                    proxyDelete(sources.filter { it.id in ids }.map { it.fingerprint })
                                },
                                onImport = { uri ->
                                    // SAF pick landed: import through the repository
                                    // (fingerprint dedupe keeps ids and grades stable),
                                    // then generate the thumbnail + recorded stats
                                    // asynchronously — the import never blocks on the
                                    // develop (owner request 2026-11-11 §1). The gyro
                                    // auto-match (G1) runs after the import succeeds;
                                    // it is best-effort and never fails the import.
                                    // DUP (owner request 2026-11-29): an OK-record
                                    // fingerprint match parks the whole import
                                    // behind the duplicate dialog — the picker
                                    // surface asks too (the user may be picking
                                    // the same file on purpose, and that intent
                                    // is exactly what the answer settles). A
                                    // degraded match is the IN-16 re-link case:
                                    // silent refresh, no dialog (the pick IS the
                                    // re-link). The parked continuation runs the
                                    // picked clip's own runner with the chosen
                                    // policy, so the answer runs the same code
                                    // path this pick always ran.
                                    val duplicate = stores.sources.findDuplicate(uri)
                                    if (ImportDuplicateRule.shouldAsk(duplicate) && duplicate != null) {
                                        pendingDuplicate = duplicate to
                                            { policy ->
                                                importPickedClip(uri, policy)
                                            }
                                        Result.success(duplicate)
                                    } else {
                                        importPickedClip(uri, null)
                                    }
                                },
                                // Re-link (spec IN-16): the degraded row's SAF pick
                                // lands here — the fingerprint-checked relink
                                // rebinds the SAME id (grade, gyro, stats and
                                // export history all survive), and a mismatch is
                                // the honest error (the record changes nothing).
                                // The refreshed list state updates the row in
                                // place; the thumbnail the row never could
                                // generate while missing retries through the
                                // backfill on this same composition.
                                onRelink = { sourceId, uri ->
                                    try {
                                        val relinked = stores.sources.relink(sourceId, uri)
                                        sources = stores.sources.all()
                                        scope.launch { generateThumbnail(relinked) }
                                        // IN-13: a relink re-probes the metadata —
                                        // the file may differ from what the old
                                        // record described (the fingerprint check
                                        // already guarantees it is the same clip).
                                        scope.launch { probeMetadata(relinked) }
                                        Result.success(relinked)
                                    } catch (e: Exception) {
                                        Result.failure(e)
                                    }
                                },
                                // Manual full sweep (spec IN-12): pull-to-refresh
                                // re-probes the WHOLE catalog — one cheap metadata
                                // query per record, never an open. The cursor
                                // stays put (the sweep covers everything). The
                                // sweep also runs the M9 kind heal over every
                                // record: one pull-to-refresh corrects the whole
                                // library's badges at once.
                                onRefresh = {
                                    libraryRefreshing = true
                                    sources = stores.sources.refreshStatus()
                                    stores.sources.backfillRecords()
                                    sources = stores.sources.all()
                                    libraryRefreshing = false
                                },
                                refreshing = libraryRefreshing,
                                // Bounded per-open pass (spec IN-12): all degraded
                                // rows (few, cheap, recoverable — a re-granted or
                                // re-linked clip returns to OK on the next open)
                                // plus the rotating healthy slice. The cursor
                                // advances by the slice actually taken. The same
                                // slice carries the M9 kind heal (records
                                // imported before the M1 import fix carry the
                                // MCRAW default in project.json: the badge
                                // corrects as the rotation covers the library,
                                // one cheap metadata query per record — the
                                // same class as the access probe, never an
                                // open).
                                onOpenRefresh = {
                                    val batch = CollectionRefresh.batch(sources, refreshCursor)
                                    if (batch.isNotEmpty()) {
                                        stores.sources.refreshStatus(batch)
                                        stores.sources.backfillRecords(batch)
                                        sources = stores.sources.all()
                                        refreshCursor = CollectionRefresh.nextCursor(
                                            sources, refreshCursor,
                                        )
                                    }
                                },
                                thumbnailAt = { id ->
                                    // The persisted PNG's path, or null: the row
                                    // shows the placeholder while missing.
                                    thumbnailStore.fileFor(id)?.absolutePath
                                },
                                // The generation revision above: the rows pin
                                // their thumbnailAt read to it, so an icon the
                                // pass just wrote swaps in on the CURRENT
                                // visit (owner finding 2026-11-14).
                                thumbnailRevision = thumbnailRevision,
                                thumbnailBatchLimit = thumbnailBatchLimit,
                                onGenerateThumbnails = { pending ->
                                    // Bounded, cancellable backfill for records
                                    // imported before this pass existed: the Library
                                    // screen hands over the pending ids in list
                                    // order, this runner generates them one by one
                                    // (each on the preview engine thread) and stops
                                    // when the composable leaves composition —
                                    // cancelling the coroutine cancels the pass.
                                    scope.launch {
                                        for (id in pending) {
                                            val source = stores.sources.get(id) ?: continue
                                            generateThumbnail(source)
                                        }
                                    }
                                },
                                // E2 delete: the ONE composition of the store
                                // removes (ClipDeletion documents the scope) —
                                // record + grade + thumbnail PNG, never the
                                // user's original SAF file, never export
                                // history. Refresh through the same state the
                                // import path uses, so the list (and the
                                // empty-library state after deleting
                                // everything) updates in place.
                                onRenameClip = { id, name ->
                                    // App name + the real file(s); falls
                                    // back to the app name alone (toast).
                                    val accepted = renameClipWithFile(id, name)
                                    sources = stores.sources.all()
                                    accepted
                                },
                                onDeleteClips = { ids ->
                                    com.ritim.ritimcraw.data.ClipDeletion.delete(
                                        ids = ids,
                                        sources = stores.sources,
                                        grades = stores.grades,
                                        thumbnails = thumbnailStore,
                                        imageStab = imageStabService,
                                    )
                                    sources = stores.sources.all()
                                },
                                // Folder-browser previews (owner request
                                // 2026-11-15): the cells read the document-keyed
                                // folder namespace, and a missing one generates
                                // through the bounded pass — the fdProvider is
                                // the same detachFd seam every import path uses.
                                // The retention sweep rides the generation (the
                                // only moment the namespace grows), so un-imported
                                // browsing never accumulates past the cap without
                                // a second scheduled pass.
                                folderPreviewAt = { uri ->
                                    thumbnailStore.folderFileFor(uri)?.absolutePath
                                },
                                onGenerateFolderPreview = { uri, displayName ->
                                    generateFolderPreview(uri, displayName)
                                },
                                // Folder import (owner request 2026-11-15), single
                                // file: the SAME per-file pipeline the SAF picker
                                // rides, plus two folder-flow additions. (1) The
                                // KIND routes on the FILE's extension (mp4/mov are
                                // ENCODED, everything else MCRAW) — the picker path
                                // always defaulted to MCRAW because its picker
                                // filtered to pick-worthy types; a folder holds
                                // both, so the kind must come from the name.
                                // (2) The dialog's edited name lands as a rename
                                // AFTER the import: the import's dedupe branch
                                // refreshes displayName from the resolver, so the
                                // user's name must land LAST to survive (pinned by
                                // rename_survives_a_reimport_of_the_same_file).
                                // The rename never changes the id, so the
                                // in-flight thumbnail/probe/gyro work below is
                                // unaffected. A null editedName (the bulk path)
                                // keeps the file's own name. (3) The SUCCESS
                                // cleanup: the per-import pipeline generates the
                                // id-keyed icon, so the document-keyed pre-import
                                // preview is redundant — deleted (a no-op when
                                // none existed).
                                // DUP (owner request 2026-11-29): the single-file
                                // folder flow asks too (a degraded match is the
                                // silent re-link) — importOneFromFolder above,
                                // shared with the timeline media panel (WP 2.3).
                                onImportFromFolder = { uri, kind, editedName ->
                                    importOneFromFolder(uri, kind, editedName)
                                },
                                // Folder import, bulk: each document rides the
                                // SAME per-file pipeline in sequence — its own
                                // takePersistableUriPermission (the tree grant
                                // alone would not survive its revocation), the
                                // kind its FILE's extension routes to, the async
                                // thumbnail + metadata probe + gyro auto-match,
                                // and its OWN display name (no rename dialog per
                                // file in bulk mode — the owner's request names
                                // the dialog for the single-file flow). Failures
                                // are per-file honest: one bad file never stops
                                // the batch, and the browser's ONE summary
                                // (N imported, M failed) carries the batch's
                                // verdict. The imports run on the caller's thread
                                // (the browser's confirm click); each file's
                                // async work is already on the main scope.
                                onImportManyFromFolder = { docs ->
                                    runBulkFolderImport(docs, null)
                                },
                                // The remembered folder (owner request 2026-11-16):
                                // the toolbar's folder button routes on this value —
                                // non-null opens the browser on the remembered tree
                                // DIRECTLY (no picker, no re-asking), null routes a
                                // first-time user to the tree picker.
                                rememberedFolder = importFolder,
                                // Every landed folder pick (first-time OR change —
                                // the SAME launcher serves both): persist the new
                                // tree, refresh the state, and release the OLD
                                // grant under FolderFlow's guard. The guard is
                                // load-bearing: a persistable grant is ONE entry per
                                // URI per app, and the import and gyro folders are
                                // often the SAME tree on this device (one MotionCam
                                // folder holds the videos AND their .gcsv logs) —
                                // releasing the old import tree when the gyro folder
                                // still points at it would silently kill the gyro
                                // auto-match's access. A re-pick of the SAME tree
                                // also releases nothing (the pick just refreshed
                                // the grant; a release-then-retake gap could drop
                                // it). The release itself is best-effort: a dead
                                // grant (already revoked) throws, and runCatching
                                // swallows exactly that.
                                // (WP 2.3: onImportFolderPicked above, shared with
                                // the timeline media panel's Folder tab.)
                                onFolderPicked = { oldUri, newUri ->
                                    onImportFolderPicked(oldUri, newUri)
                                },
                                // The Sources screen's open (A3): the saved
                                // source's tree routes the browser straight
                                // in; the open report keeps the last-used
                                // bookkeeping (no store write — the legacy
                                // scalar is the last-used truth; a
                                // source-open only touches the order).
                                openFolderUri = folderUriSource,
                                openFolderExtras = folderScanExtras,
                                onFolderOpened = { uri ->
                                    lastUsedSource = uri
                                },
                                // The browser's delete-from-disk (owner
                                // request 2026-11-28: "çöp kutusu doğrudan
                                // diskten .mcraw videoyu silebilmeli"): the
                                // pure FolderDelete plan drives the run —
                                // SAF deleteDocument per document, and for
                                // a document the library holds, the SAME
                                // ClipDeletion composition the Library's
                                // own trash runs below (record + grade +
                                // thumbnail + image-stab analysis, never
                                // export history). The tree grant needs no
                                // release here (other files remain; the
                                // ClipDeletion no-release rule), and the
                                // per-document persistable grants self-prune
                                // when the system drops dead entries.
                                onDeleteFromDisk = ::deleteFromFolder,
                            )
                            Destination.PROJECTS -> ProjectsScreen(
                                binding = timelineBinding,
                                thumbnailPathFor = { id -> thumbnailStore.fileFor(id)?.absolutePath },
                                snackbar = exportSnackbar,
                                // WP 2.4 create sheet: the media panel's seams + metadata + encoder list.
                                createHost = com.ritim.ritimcraw.ui.projects.CreateProjectHost(
                                    sources = sources,
                                    metadataFor = { id -> stores.metadata.get(id) },
                                    thumbnailAt = { id -> thumbnailStore.fileFor(id)?.absolutePath },
                                    thumbnailRevision = thumbnailRevision,
                                    requestThumbnail = { src -> generateThumbnail(src) },
                                    folderHost = MediaPanelFolderHost(
                                        rememberedFolder = importFolder,
                                        onFolderPicked = ::onImportFolderPicked,
                                        importOne = ::importOneFromFolder,
                                        importMany = { docs -> runBulkFolderImport(docs, null) },
                                        folderPreviewAt = { uri -> thumbnailStore.folderFileFor(uri)?.absolutePath },
                                        generateFolderPreview = { uri, name -> generateFolderPreview(uri, name) },
                                        importDngSequence = launchDngSequenceImport,
                                        deleteFromDisk = ::deleteFromFolder,
                                    ),
                                    encoders = com.ritim.ritimcraw.data.project2.AndroidEncoderCaps,
                                ),
                                onOpenProject = { id ->
                                    timelineProjectId = id
                                    timelineOpen = true
                                },
                                relinkIo = relinkIo,
                                sourceName = { id -> stores.sources.get(id)?.displayOrId },
                                archiveHost = projectArchiveHost,
                            )
                            Destination.EXPORTS -> ExportsScreen(
                                isActivePage = isActivePage,
                                jobs = exportJobs,
                                // M10 (owner request 2026-11-27): the
                                // delete-from-disk checkbox's memory — the
                                // screen reads the remembered choice for
                                // every delete dialog it arms and writes
                                // each toggle back (the previewQuality/
                                // scrubFrames store-passing pattern).
                                deletePrefs = stores.exportsDeletePrefs,
                                // Rows show the clip's display name (§2b); the
                                // id is the fallback for sources whose name the
                                // resolver could not read. A timeline job's
                                // synthetic "timeline" id maps to the localized
                                // timeline title (TL-EX) so its row reads the
                                // timeline's name, not the marker id.
                                sourceNames = sources.associate { it.id to it.displayOrId } +
                                    ("timeline" to timelineTitleText),
                                exportDir = exportDir,
                                thumbnailStore = thumbnailStore,
                                onRetry = { job ->
                                    // Retry re-queues with the same snapshot.
                                    stores.exports.retry(job.id)
                                    exportJobs = stores.exports.all()
                                    queueKick += 1
                                    enqueueFeedback()
                                },
                                onClear = {
                                    stores.exports.clear()
                                    val jobsAfter = stores.exports.all()
                                    exportJobs = jobsAfter
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            ExportStorageCleanup.cleanup(exportDir, jobsAfter)
                                        }
                                        appCacheKick += 1
                                    }
                                },
                                onOpen = ::openExport,
                                // Cancel (owner request 2026-11-13): the queue
                                // flips the row and stops the job itself — a
                                // QUEUED job never starts, a RUNNING one stops
                                // at the next frame boundary. No kick needed:
                                // an active drain re-reads the store itself, and
                                // the revision flow refreshes the rows.
                                onCancel = { job ->
                                    queue.cancel(job.id)
                                    exportJobs = stores.exports.all()
                                },
                                // Delete (owner request 2026-11-26): the store
                                // removes the job records only — same meaning as
                                // Clear, per-id — and repeats the live-guard
                                // under its own lock. No kick needed: nothing
                                // runnable changed. The SECOND parameter (M8,
                                // owner request 2026-11-27: "diskten de silsin")
                                // is the dialog's delete-from-disk checkbox:
                                // checked -> the published rows and internal
                                // copies leave too. The disk pass resolves its
                                // targets BEFORE the record delete (the rows'
                                // URIs die with the records), then deletes
                                // best-effort — the record leaves regardless,
                                // the checkbox only widens it.
                                onDelete = { ids, fromDisk ->
                                    if (fromDisk) deleteExportsFromDisk(ids)
                                    stores.exports.delete(ids)
                                    exportJobs = stores.exports.all()
                                },
                            )
                            Destination.SETTINGS -> SettingsScreen(
                                // The report's data source, hoisted above: the
                                // row count and the report screen's list are
                                // the SAME probe (spec: keep the existing data
                                // source — only the container changed).
                                reports = codecReports,
                                // The hoisted scroll position: survives the
                                // Device report navigation (the Crossfade
                                // disposes this screen; the state lives here).
                                scrollState = settingsScroll,
                                // The Device report full screen (spec
                                // device_report_screen): the row navigates,
                                // AppNav owns the route flag.
                                onOpenDeviceReport = { deviceReportOpen = true },
                                onOpenSources = { sourcesOpen = true },
                                onOpenLicenses = { licensesOpen = true },
                                onOpenUpdates = { updatesOpen = true },
                                updatesHint = updatesHint(updateController),
                                onOpenAiModels = { aiModelsOpen = true },
                                onMeasure = if (BuildConfig.DEBUG) {
                                    {
                                        if (!measuring) {
                                            measuring = true
                                            measureKick += 1
                                        }
                                    }
                                } else {
                                    null
                                },
                                onGradeSweep = if (BuildConfig.DEBUG) {
                                    {
                                        if (!measuring) {
                                            measuring = true
                                            sweepKick += 1
                                        }
                                    }
                                } else {
                                    null
                                },
                                // Export A/B (guide §A7, 2026-11-23): the same
                                // debug gate + one-at-a-time flag as the sweep
                                // callback above — release passes null, the
                                // button never composes there.
                                onExportAb = if (BuildConfig.DEBUG) {
                                    {
                                        if (!measuring) {
                                            measuring = true
                                            exportAbKick += 1
                                        }
                                    }
                                } else {
                                    null
                                },
                                // Codec measurement (E1e): the same debug gate;
                                // the runner checks its own one-at-a-time flag
                                // too, so a double tap degrades to the toast,
                                // never a second concurrent session.
                                onCodecMeasure = if (BuildConfig.DEBUG) {
                                    {
                                        if (!measuring) {
                                            measuring = true
                                            onCodecMeasureRun()
                                        }
                                    }
                                } else {
                                    null
                                },
                                codecMeasureProgress = codecMeasureProgress,
                                codecMeasuring = codecMeasureRunning,
                                measuring = measuring,
                                // The quality row persists immediately; the
                                // editor picks the new level up on its next
                                // render request (owner request 2026-11-11b §3).
                                previewQuality = previewQuality,
                                onPreviewQualityChange = { level ->
                                    stores.previewQuality.put(level)
                                    previewQuality = level
                                },
                                // The backend row persists immediately (owner
                                // request 2026-11-12 §B): the REQUESTED axis.
                                // The next render/export job reads the current
                                // value and computes the effective backend from
                                // the runtime gates — a change applies to the
                                // next job, never to one already running (§14).
                                renderBackend = renderBackend,
                                onRenderBackendChange = { backend ->
                                    stores.renderBackend.put(backend)
                                    renderBackend = backend
                                },
                                // ---- Gyro folder grant (G1) ----
                                // The durable entry point for the grant: the
                                // row shows the current folder (or the not-set
                                // wording) and re-picks on tap. This row is
                                // what the import-time hint's action opens
                                // too — one grant, one place to change it.
                                gyroFolderLabel = gyroFolder?.let { GyroTree.folderLabel(it) },
                                onPickGyroFolder = { gyroFolderPicker.launch(null) },
                                // ---- Preview stats readback (debug A/B) ----
                                // The row renders only inside the screen's
                                // BuildConfig.DEBUG block (beside Measure);
                                // the change callback persists + applies in
                                // one step through the toggle's seam, then
                                // refreshes the checked state.
                                previewStats = previewStats,
                                onPreviewStatsChange = { enabled ->
                                    stores.previewStats.change(enabled)
                                    previewStats = enabled
                                },
                                // ---- Theme (owner request 2026-11-14) ----
                                // Pure pass-through: MainActivity owns the
                                // store + the state (the theme wraps this
                                // composable); the row's callback persists and
                                // updates that state, and the recomposition
                                // re-tints the whole app.
                                themeMode = themeMode,
                                autoHidePlayerBar = autoHidePlayerBar,
                                onAutoHidePlayerBarChange = { on ->
                                    autoHidePlayerBarStore.put(on)
                                    autoHidePlayerBar = on
                                },
                                systemMonitorVisible = systemMonitorVisible,
                                onSystemMonitorVisibleChange = { visible ->
                                    systemMonitorStore.put(visible)
                                    systemMonitorVisible = visible
                                },
                                // ---- Scrub frames (F2-C3 wiring) ----
                                // Pure pass-through like the systemMonitor
                                // row: the state above feeds the row, the
                                // callback persists + refreshes it; the
                                // editor reads the state at its own
                                // composition.
                                proxyMode = proxyMode,
                                onProxyModeChange = { mode ->
                                    stores.proxyMode.put(mode)
                                    com.ritim.ritimcraw.util.FeatureFlags.storedProxyMode = mode
                                    proxyMode = mode
                                },
                                scrubFrames = scrubFramesEnabled,
                                onScrubFramesChange = { enabled ->
                                    stores.scrubFrames.put(enabled)
                                    scrubFramesEnabled = enabled
                                },
                                // ---- Proxy storage section (G3) ----
                                // The pure feed over the runtime's own cache and
                                // queue; refreshed by the proxyStorageKick effect
                                // (every state change of the queue bumps it).
                                // While the feature flag is off the actions stay
                                // null: the page is read-only by construction.
                                proxyStorage = proxyStorageState,
                                proxyNameFor = { fp ->
                                    sources.firstOrNull { it.fingerprint == fp }?.displayOrId
                                },
                                onDeleteProxyClip =
                                    if (com.ritim.ritimcraw.util.FeatureFlags.proxyEnabled) {
                                        { fp ->
                                            proxyRuntime.deleteProxy(fp)
                                            proxyStorageKick += 1
                                        }
                                    } else {
                                        null
                                    },
                                onClearProxyAll =
                                    if (com.ritim.ritimcraw.util.FeatureFlags.proxyEnabled) {
                                        {
                                            proxyRuntime.cache.clearAll()
                                            proxyStorageKick += 1
                                        }
                                    } else {
                                        null
                                    },
                                onThemeModeChange = onThemeModeChange,
                                customThemeId = customThemeId,
                                onCustomThemePick = onCustomThemePick,
                                cacheBytes = appCacheBytes,
                                clearingCache = clearingAppCache,
                                onClearCache = {
                                    if (!clearingAppCache) {
                                        clearingAppCache = true
                                        scope.launch {
                                            val (result, remainingBytes) = try {
                                                withContext(Dispatchers.IO) {
                                                    val jobs = stores.exports.all()
                                                    val res = AppCacheCleaner.clear(appCacheTargets, jobs)
                                                    val rem = AppCacheCleaner.totalBytes(appCacheTargets, jobs)
                                                    res to rem
                                                }
                                            } finally {
                                                clearingAppCache = false
                                            }
                                            appCacheBytes = remainingBytes
                                            val msg = if (result.bytesFreed > 0L || result.filesRemoved > 0) {
                                                context.getString(
                                                    R.string.settings_clear_cache_done,
                                                    AppCacheCleaner.formatSize(result.bytesFreed),
                                                )
                                            } else {
                                                context.getString(R.string.settings_clear_cache_already_empty)
                                            }
                                            exportSnackbar.showSnackbar(msg, duration = SnackbarDuration.Short)
                                        }
                                    }
                                },
                            )
                    }
                }
            }
            // The ambiguity picker (G1): two or more .gcsv logs in the
            // granted folder carry the imported clip's base name — the
            // matcher never guesses, the user picks. Each candidate row
            // attaches through the same auto-attach path (probe cleanup
            // included); Cancel attaches nothing.
            gyroAmbiguous?.let { (source, candidates) ->
                AlertDialog(
                    onDismissRequest = { gyroAmbiguous = null },
                    title = { Text(stringResource(R.string.gyro_ambiguous_title)) },
                    text = {
                        Column {
                            Text(stringResource(R.string.gyro_ambiguous_body))
                            candidates.forEach { doc ->
                                ListItem(
                                    headlineContent = { Text(doc.displayName) },
                                    modifier = Modifier.clickable {
                                        gyroAmbiguous = null
                                        if (autoAttachGyro(source, doc.uri, doc.displayName)) {
                                            sources = stores.sources.all()
                                            // A plain confirmation toast, not a
                                            // snackbar (owner request 2026-11-12):
                                            // the dialog already carried the
                                            // decision; this only announces the
                                            // outcome — no tap needed, no layout
                                            // space taken.
                                            Toast.makeText(
                                                context,
                                                gyroAttachedText,
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                        }
                                    },
                                )
                            }
                        }
                    },
                    confirmButton = {},
                    dismissButton = {
                        TextButton(
                            onClick = { gyroAmbiguous = null },
                        ) {
                            Text(stringResource(R.string.gyro_ambiguous_cancel))
                        }
                    },
                )
            }
            }
        // The rail AFTER the content Box: the Row's children in order
        // are content-then-rail, so the weighted Box takes the start
        // share and the rail lands on the END edge (right in LTR) —
        // the same docking the editor's own category rail uses. The
        // rail's internals are unchanged from the start-edge layout:
        // the Spacers' weight(1f) center the items, the insets stay
        // the stock NavigationRail's own.
        if (wideNav && showNav) {
            NavigationRail {
                Spacer(Modifier.weight(1f))
                Destination.entries.forEach { d ->
                    val selected = destination == d
                    NavigationRailItem(
                        selected = selected,
                        onClick = { destination = d },
                        icon = {
                            Icon(
                                if (selected) d.filled else d.outlined,
                                contentDescription = stringResource(d.labelRes),
                            )
                        },
                        label = { Text(stringResource(d.labelRes)) },
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
                Spacer(Modifier.weight(1f))
            }
        }
        }
        }
    }
}

/** Window width from which the browse nav becomes an end-edge rail. */
private const val WIDE_NAV_MIN_WIDTH_DP = 600

/**
 * Critically damped spring for HorizontalPager swipe snap/fling: zero overshoot
 * and natural release-velocity carry-over without a hard stop.
 */
private fun tabPagerFlingSpec(): FiniteAnimationSpec<Float> =
    spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)

/** Smooth deterministic glide when switching tabs via NavigationBar / NavigationRail. */
private fun tabPagerScrollSpec(): FiniteAnimationSpec<Float> =
    tween(durationMillis = 280, easing = FastOutSlowInEasing)

private class Stores(
    val sources: SourceRepository,
    val grades: GradeStore,
    val exports: ExportStore,
    val luts: LutStore,
    // Named grade presets (owner request 2026-11-11 §4): same shared
    // project.json, own "presets" section (PresetStore).
    val presets: PresetStore,
    // App-level preview quality (owner request 2026-11-11b §3): same
    // shared project.json, own top-level "previewQuality" scalar.
    val previewQuality: PreviewQualityStore,
    // App-level render-backend choice (owner request 2026-11-12 §B):
    // same shared project.json, own top-level "renderBackend" scalar.
    val renderBackend: RenderBackendStore,
    // Gyro log copies (gyro Phase 5): same shared project.json, own
    // "gyros" section (GyroStore) — the attach flow copies the picked
    // .gcsv's bytes app-private, so no persistable URI grant is needed
    // and the log survives restarts, exactly like the cube copies.
    val gyros: GyroStore,
    // The granted gyro-folder tree URI (owner request 2026-11-12, G1):
    // same shared project.json, own top-level "gyroFolder" scalar.
    val gyroFolder: GyroFolderStore,
    // The remembered import folder's tree URI (owner request 2026-11-16):
    // same shared project.json, own top-level "importFolder" scalar.
    // SEPARATE from [gyroFolder] by design — different lifecycles: the
    // gyro folder is the auto-match's background source, the import
    // folder is the interactive browsing destination. Swapping or
    // clearing one must never touch the other, even though both are
    // often the SAME tree on this device.
    val importFolder: ImportFolderStore,
    // The saved import sources (brief 04 storage): the named list of
    // import folders — device folders AND external SSDs. A SEPARATE
    // store from importFolder (the scalar) on purpose: the scalar keeps
    // the LEGACY single-folder flow alive (the library folder button and
    // the gyro auto-match paths read it), while the list is the Sources
    // UI's own truth; the two stores' writes preserve each other's keys.
    val importSources: SourceStore,
    // The debug stats-readback A/B toggle (2026-11-14): the store +
    // native-apply seam (PreviewStatsToggle) over the same shared
    // project.json's "previewStats" boolean scalar.
    val previewStats: PreviewStatsToggle,
    // The Library toolbar's sort + view choices (library toolbar
    // redesign, 2026-11-16): same shared project.json, own THREE
    // top-level scalars (library_sort_key, library_sort_ascending,
    // library_view_mode), each omit-when-default.
    val libraryPrefs: LibraryPrefsStore,
    // Per-source metadata records (spec IN-13, Stage A): same shared
    // project.json, own "metadata" section keyed by sourceId.
    val metadata: MetadataStore,
    // The audio track state (spec AUD-02/AUD-03): since WP 1.3 the
    // READERS' view of the bound project's "audio" section — link states
    // and per-clip audio settings. The timeline's add path reads it
    // through the metadata gate; the audio settings sheet (AUD-03)
    // is the same store's UI.
    val audio: AudioStore,
    // Scrub frames (F2-C3 wiring): the seek drag's cached-frame toggle —
    // same shared project.json, own top-level "scrubFrames" boolean
    // scalar, omit-when-default(false). The SystemMonitorStore pattern.
    val scrubFrames: ScrubFramesStore,
    // The delete-from-disk checkbox's remembered choice (owner request
    // 2026-11-27, M10: "user'ın tıkladığı en son seçenek saklanmalı"):
    // same shared project.json, own top-level "exportsDeleteFromDisk"
    // boolean scalar, omit-when-default(false) — the ScrubFramesStore
    // pattern. The Exports screen reads the first dialog's value from it
    // and writes every toggle back.
    val exportsDeletePrefs: ExportsDeletePrefsStore,
    // The proxy mode choice (Off / Ask after import / Automatic), default Off.
    val proxyMode: com.ritim.ritimcraw.data.ProxyModeStore,
    // A2 (12-parity): the ENCODED clip's input transform choice, per sourceId.
    val inputProfiles: com.ritim.ritimcraw.data.ClipInputProfileStore,
    // WP 6.5: app-private DCP camera profile store (files/profiles/dcp).
    val cameraProfiles: com.ritim.ritimcraw.data.CameraProfileStore,
)

/** The Settings → Updates row hint (WP 12.2). */
@Composable
private fun updatesHint(controller: com.ritim.ritimcraw.update.UpdateController): String {
    val state by controller.state.collectAsState()
    val lastCheck by controller.lastCheckMs.collectAsState()
    if (!controller.enabled) return stringResource(R.string.settings_updates_hint_off)
    state.releaseOrNull()?.let {
        return stringResource(R.string.settings_updates_hint_available, it.manifest.versionName)
    }
    return com.ritim.ritimcraw.ui.settings.formatUpdateTime(lastCheck)
        ?.let { stringResource(R.string.settings_updates_hint_last, it) }
        ?: stringResource(R.string.settings_updates_hint_never)
}

/**
 * WP 4.3: the retimed-audio cache folder of [projectId] (`projects/<pid>/cache/retime`);
 * a project-less (legacy) timeline uses the app cache instead.
 */
internal fun retimeCacheDirFor(context: android.content.Context, projectId: String?): java.io.File =
    if (projectId != null) com.ritim.ritimcraw.data.timeline.FileRetimeAudioCache.dirFor(context.filesDir, projectId)
    else java.io.File(context.cacheDir, "retime-audio")
