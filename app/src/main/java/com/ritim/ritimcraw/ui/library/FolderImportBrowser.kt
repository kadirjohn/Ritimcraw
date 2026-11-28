package com.ritim.ritimcraw.ui.library

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import com.ritim.ritimcraw.ui.components.AdaptiveMinGridCells
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.VideoTree
import com.ritim.ritimcraw.ui.components.Check
import com.ritim.ritimcraw.ui.components.GridView
import com.ritim.ritimcraw.ui.components.Sort
import com.ritim.ritimcraw.ui.components.ViewList
import com.ritim.ritimcraw.ui.theme.Tnum
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The end-of-batch bulk summary the caller (AppNav) returns: how many
 * files imported, how many failed, and the FIRST failure — its cause
 * rides the all-failed message (the [ImportErrors] shape: stage, cause,
 * recovery).
 */
data class BulkImportOutcome(
    val imported: Int,
    val failed: Int,
    val firstError: Throwable?,
)

/** The enumeration state: loading (null), read, or failed. */
private sealed interface FolderListing {
    data class Ready(val docs: List<VideoTree.VideoDocument>) : FolderListing
    data class Failed(val error: Exception) : FolderListing
}

/**
 * The full-screen folder import browser (owner request 2026-11-15): the
 * granted folder tree's supported video children as a 3-column grid, IN
 * PLACE of the library list — a full-screen takeover, never a sheet.
 *
 * ALREADY-IMPORTED files stay VISIBLE but DIMMED (40% alpha + an
 * "Imported" tag) and take no gestures: the grid's action set is the
 * not-yet-imported files, and a dimmed cell answers "where are my
 * other clips?" without offering a redundant re-import. The
 * classification is [VideoTree.isImported] — the CHEAP same-uri /
 * same-document-id check (fingerprinting every folder file would read
 * each one); a same-bytes-different-file that slips past still lands on
 * [com.ritim.ritimcraw.data.SourceRepository.import]'s existing-record
 * branch and just refreshes.
 *
 * Naming: a TAP opens the import dialog with the file's display name
 * pre-filled in an editable field — confirm imports and the edited name
 * lands on the record through [onImport]'s editedName (the rename seam,
 * applied AFTER the import so the in-flight gyro auto-match pairs the
 * file's REAL name with its sibling .gcsv). A LONG-PRESS enters
 * multi-select (the pure [LibrarySelection] rules, on document URIs);
 * bulk import takes each file's OWN display name — no rename dialog per
 * file in bulk mode.
 *
 * PERMISSIONS: the tree grant (taken by the caller's tree picker) IS the
 * permission; each import ALSO takes its own persistable document grant
 * inside the caller's [onImport] — the clip survives reboots even if
 * the tree grant is later revoked. A failed grant is non-fatal there,
 * the same contract as the single-file picker.
 *
 * Failures stay honest: a single-file failure maps through
 * [ImportErrors.fromException] (stage + cause + recovery snackbar); a
 * bulk run ends with ONE summary — "N imported, M failed", or the
 * all-failed message naming the first cause when nothing landed. A file
 * that failed stays undimmed in the grid: retrying it through the
 * dialog shows its full per-file error.
 *
 * Device-gated (the GyroTree contract): the SAF query needs a real
 * ContentResolver, so this composable carries NO JVM tests — the owner
 * exercises it on device. Every pure rule it rides
 * ([VideoTree.isImported], [VideoTree.kindFor], [LibrarySelection],
 * [ImportErrors]) is JVM-tested.
 *
 * VIEW + SORT (owner request 2026-11-28: "seçilen klasörü list veya
 * grid ile gösterme, ve sort by.. seçenekleri olmalı, size, ad vs."):
 * a thin control row under the header carries the sort dropdown (Name/
 * Size/Date — the document columns the SAF query reports; the pure
 * [FolderSort] rule, nulls last in both directions) and the view toggle
 * (the pre-existing GRID tile rendering — the takeover's own identity,
 * the default — or the compact LIST row with the size · date line).
 * The pair is rememberSaveable (session-scoped: the owner asked for the
 * controls, not cross-session persistence — the LibraryPrefsStore seam
 * is where persistence would land if ever wanted).
 */
@Composable
fun FolderImportBrowser(
    treeUri: String,
    // Multi-source scan (brief 04 storage, A3: "Birden fazla kaynak
    // seçip tek seferde taratabilsin"): additional tree URIs whose
    // children join the SAME grid — the "scan all sources" entry hands
    // every CONNECTED saved source's tree here. A tree whose query
    // fails (a source that dropped between the open and the scan) is
    // SKIPPED, never a failed browser: the multi scan is a best-effort
    // union, and the FIRST tree (treeUri) keeps its honest Failed
    // state when IT alone fails (the single-source contract).
    extraTreeUris: List<String> = emptyList(),
    // Re-enumeration nonce (owner request 2026-11-16): a same-tree
    // re-pick — the dead-grant recovery, the user re-granting the SAME
    // folder through the change-folder button — leaves [treeUri]
    // unchanged, and produceState restarts only when a KEY changes; the
    // browser would keep showing the stale Failed listing even though
    // the grant now exists. The caller bumps this on EVERY pick, so the
    // enumeration reruns in place.
    listingGeneration: Int = 0,
    sources: List<MediaSource>,
    // One document import: the caller runs the SAME per-file path the
    // single-file picker uses (persistable grant, import with the kind
    // the FILE's extension routes to, thumbnail + metadata probe + gyro
    // auto-match, the combined success toast) and applies editedName as
    // a rename AFTER the import. Null editedName = keep the file's own
    // name (the bulk path).
    onImport: (uri: String, kind: SourceKind, editedName: String?) -> Result<MediaSource>,
    // The bulk path: the caller imports each document in sequence
    // through the same per-file path (quiet — no per-file toast) and
    // returns the summary.
    onImportMany: (docs: List<VideoTree.VideoDocument>) -> BulkImportOutcome,
    // Pre-import first-frame previews (owner request 2026-11-15): the
    // document-keyed generation pass + the store's folder namespace.
    // The pass is the caller's because it owns the engine seams AND the
    // whole-browser bound (the LibraryThumbnailBackfill precedent: the
    // caller's shared suspending gate caps how many previews develop at
    // once); the cell rides it through [folderPreviewAt] (persisted
    // file or null) and [onGenerateFolderPreview] (ONE bounded
    // generation when the file is missing). The LAZY grid bounds the
    // queue to COMPOSED cells only — a cell that never composes never
    // generates, so a 100+ video folder fills progressively, never
    // all at once.
    folderPreviewAt: (uri: String) -> String?,
    onGenerateFolderPreview: suspend (uri: String, displayName: String) -> Unit,
    // Change folder (owner request 2026-11-16): "sonrasında folder
    // menüsünde de değiştirmek isterse folder değiştir butonu olmalı" —
    // the top bar's folder button opens the SAF tree picker again. The
    // browser does NOT own the launcher: the caller (LibraryScreen)
    // routes the re-pick through the SAME launcher as a first-time pick,
    // so one callback handles grant-take, persist, and the old grant's
    // guarded release; the browser just re-keys on the new [treeUri] —
    // produceState re-enumerates in place, selection prunes itself.
    onChangeFolder: () -> Unit = {},
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    // The enumeration (device-gated): one child query per tree, off the
    // UI thread (the FileListRow thumbnail-decode precedent).
    // produceState cancels when the tree set changes or the browser
    // leaves composition. The multi-source union dedupes by document
    // uri (the same file through two grants lists once) and skips a
    // failing EXTRA tree (the KDoc contract): only the FIRST tree's
    // failure fails the browser.
    val listing by produceState<FolderListing?>(
        initialValue = null,
        treeUri,
        extraTreeUris,
        listingGeneration,
    ) {
        value = withContext(Dispatchers.IO) {
            try {
                val primary = VideoTree.listVideos(context, treeUri)
                val union = if (extraTreeUris.isEmpty()) primary else {
                    val seen = primary.map { it.uri }.toHashSet()
                    val out = primary.toMutableList()
                    for (tree in extraTreeUris) {
                        if (tree == treeUri) continue // a duplicate hand-off
                        val docs = try {
                            VideoTree.listVideos(context, tree)
                        } catch (e: Exception) {
                            continue // a dropped source never fails the scan
                        }
                        for (doc in docs) {
                            if (doc.uri in seen) continue
                            seen.add(doc.uri)
                            out.add(doc)
                        }
                    }
                    out
                }
                FolderListing.Ready(union)
            } catch (e: Exception) {
                FolderListing.Failed(e)
            }
        }
    }
    val docs = (listing as? FolderListing.Ready)?.docs.orEmpty()

    // The sort + view choices (owner request 2026-11-28: "seçilen klasörü
    // list veya grid ile gösterme, ve sort by.. seçenekleri olmalı, size,
    // ad vs."): rememberSaveable, not a persisted store — the owner did
    // not ask for cross-session persistence (the Library's own
    // LibraryPrefsStore pattern would be the seam if it is ever wanted);
    // saveable keeps the pair + mode across process death within the
    // session, which is the honest scope of the request.
    var sortKey by rememberSaveable { mutableStateOf(FolderSort.DEFAULT_KEY) }
    var sortAscending by rememberSaveable { mutableStateOf(FolderSort.DEFAULT_ASCENDING) }
    var viewMode by rememberSaveable { mutableStateOf(FolderViewMode.GRID) }

    // The ORDERED listing: the pure FolderSort rule on every
    // composition, so a menu pick re-renders in place and the
    // enumeration's own arrival re-applies the same order (the
    // LibrarySort.apply call shape). remember would skip when the
    // enumeration lands after the first composition; the docs list is
    // small (one folder), so the re-sort per key change is not a
    // measurable cost.
    val sortedDocs = remember(docs, sortKey, sortAscending) {
        FolderSort.apply(docs, sortKey, sortAscending)
    }

    // Selection on document URIs — the SAME pure LibrarySelection rules
    // the library list rides. Stale ids (files the folder no longer
    // lists) are pruned on every enumeration change.
    var selectedUris by remember { mutableStateOf(setOf<String>()) }
    val selection = LibrarySelection.prune(selectedUris, docs.map { it.uri }.toSet())
    if (selection != selectedUris) selectedUris = selection
    val selecting = selection.isNotEmpty()

    // The import dialog's target + the editable name draft. The target
    // is the document (not just a uri): the confirm needs the FILE's
    // name for the kind routing while the draft carries the user's edit.
    var nameTarget by remember { mutableStateOf<VideoTree.VideoDocument?>(null) }
    var nameDraft by remember { mutableStateOf("") }

    // Back (the E6 rule shape): rows selected -> back exits SELECTION;
    // no selection -> back closes the browser to the library. The
    // selection handler registers LAST, so it wins while active.
    BackHandler { onClose() }
    BackHandler(enabled = selecting) {
        selectedUris = LibrarySelection.onBack(selectedUris)
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        // The app shell's Scaffold already applies the status-bar inset
        // (the LibraryScreen E4 chain); a nested Scaffold would stack a
        // second one. This Scaffold serves only the grid + snackbar.
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbarHostState) { data -> Snackbar(data) } },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            // The takeover header: back to the library + the title, at
            // the Library title's own scale (the takeover swaps the
            // screen's content, not its voice). The change-folder button
            // (owner request 2026-11-16) sits at the row's end — the
            // SAME ic_folder glyph the toolbar's folder button wears,
            // so the affordance reads as "the folder, again" in both
            // places.
            //
            // Title y-alignment (owner request 2026-11-17: "import from
            // folder'da title biraz yukarıda görünüyor" — the title must
            // sit at the SAME y as the Library title): the old row had
            // NO vertical rhythm, so CenterVertically in the 48dp back
            // button's row centered the 32dp title line at (48-32)/2 =
            // 8dp — 4dp ABOVE the Library title's 12dp. The row now
            // applies ScreenHeader's own vertical rhythm (top 12 /
            // bottom 8) and Top-aligns its children — the exact shape
            // ScreenHeader's KDoc prescribes for a row with a 48dp
            // child: the back IconButton's 48dp target grows the row,
            // and Top pins the title's line box at the row's top in
            // both cases, so it lands at the same y as the Library
            // title (which sits 12dp below the same Scaffold inset
            // chain). The title carries the row's weight + single-line
            // ellipsis like ScreenHeader's title; the back button keeps
            // its 48dp minimum touch target (no negative padding —
            // Compose asserts).
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp, bottom = 8.dp),
                verticalAlignment = Alignment.Top,
            ) {
                IconButton(onClick = onClose) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.library_folder_browser_back),
                    )
                }
                Text(
                    text = stringResource(R.string.library_folder_browser_title),
                    style = MaterialTheme.typography.headlineSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onChangeFolder) {
                    Icon(
                        painter = painterResource(R.drawable.ic_folder),
                        contentDescription = stringResource(R.string.library_folder_browser_change),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (selecting) {
                // The selection bar mirrors the library's (E2): close
                // exits the mode, the count carries the state, and the
                // action imports everything checked — no confirm dialog
                // (import is not destructive; the original files never
                // leave the folder).
                val closeDescription = stringResource(R.string.library_folder_selection_close)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { selectedUris = emptySet() }) {
                        Icon(
                            Icons.Filled.Close,
                            contentDescription = closeDescription,
                        )
                    }
                    Text(
                        text = stringResource(
                            R.string.library_folder_selection_count,
                            selection.size,
                        ),
                        style = MaterialTheme.typography.titleMedium.merge(Tnum),
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 8.dp),
                    )
                    TextButton(
                        onClick = {
                            val batch = docs.filter { it.uri in selection }
                            if (batch.isEmpty()) return@TextButton
                            val outcome = onImportMany(batch)
                            selectedUris = emptySet() // exit selection mode first
                            val text = if (
                                outcome.failed > 0 && outcome.imported == 0
                            ) {
                                // Nothing landed: name the first cause and
                                // the recovery (the ImportErrors shape).
                                val cause = outcome.firstError
                                    ?.let { it.message ?: it.javaClass.simpleName }
                                    .orEmpty()
                                context.getString(
                                    R.string.library_folder_import_summary_all_failed,
                                    outcome.failed,
                                    batch.size,
                                    cause,
                                )
                            } else {
                                context.getString(
                                    R.string.library_folder_import_summary,
                                    outcome.imported,
                                    outcome.failed,
                                )
                            }
                            scope.launch { snackbarHostState.showSnackbar(text) }
                        },
                    ) {
                        Text(stringResource(R.string.library_folder_selection_import))
                    }
                }
            }
            // The view + sort control row (owner request 2026-11-28): ONE
            // thin row under the header — the sort button + its dropdown
            // (the LibrarySortMenuButton structure: "Sort by" section
            // with Name/Size/Date, "Order" section with
            // Ascending/Descending) and the view-mode toggle at the end.
            // The owner does not want clutter: no labels, icon-only
            // 48dp targets, and the row sits OUTSIDE the selection bar
            // so the choices stay reachable while selecting too.
            FolderBrowserControlRow(
                sortKey = sortKey,
                sortAscending = sortAscending,
                viewMode = viewMode,
                onSortKeySelect = { sortKey = it },
                onSortAscendingSelect = { sortAscending = it },
                onViewModeToggle = { viewMode = it },
            )
            when (val state = listing) {
                // The query is still running: a blank grid (the query
                // completes in milliseconds; a spinner would flash).
                null -> Unit
                is FolderListing.Failed -> FailedFolder(
                    error = state.error,
                    modifier = Modifier.weight(1f),
                )
                is FolderListing.Ready -> {
                    if (state.docs.isEmpty()) {
                        EmptyFolder(Modifier.weight(1f))
                    } else if (viewMode == FolderViewMode.GRID) {
                        // The GRID rendering: the pre-existing takeover
                        // grid, UNCHANGED cell design (the 1:1 preview
                        // tile), now over the ORDERED docs.
                        LazyVerticalGrid(
                            columns = AdaptiveMinGridCells(),
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            // 16dp screen gutters (DESIGN.md Layout), 8dp
                            // between cells (8dp groups); no FAB, so no
                            // bottom clearance beyond the gutter.
                            contentPadding = PaddingValues(
                                start = 16.dp,
                                end = 16.dp,
                                top = 8.dp,
                                bottom = 16.dp,
                            ),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            gridItems(sortedDocs, key = { it.uri }) { doc ->
                                FolderVideoCell(
                                    doc = doc,
                                    imported = VideoTree.isImported(doc.uri, sources),
                                    selecting = selecting,
                                    selected = doc.uri in selection,
                                    previewAt = folderPreviewAt,
                                    onGeneratePreview = onGenerateFolderPreview,
                                    onOpen = {
                                        nameTarget = doc
                                        nameDraft = doc.displayName
                                    },
                                    onToggleSelected = {
                                        selectedUris =
                                            LibrarySelection.toggle(selectedUris, doc.uri)
                                    },
                                )
                            }
                        }
                    } else {
                        // The LIST rendering (owner request 2026-11-28):
                        // a compact row per document — the SAME preview
                        // the tile develops (the document-keyed folder
                        // namespace, produceState'd ONCE per row), the
                        // name, and the "size · date" supporting line the
                        // SAF columns fill (either part hides when the
                        // provider did not report it — null is not a fake
                        // number). Selection is the SAME gesture pair
                        // (tap toggles while selecting, long-press
                        // enters) with the CheckCircle pair at the row's
                        // end, the FileListRow affordance shape.
                        LazyColumn(
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            // The list rides the same 16dp screen gutters
                            // and the same clearance rhythm the grid does.
                            contentPadding = PaddingValues(
                                start = 16.dp,
                                end = 16.dp,
                                top = 8.dp,
                                bottom = 16.dp,
                            ),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(sortedDocs, key = { it.uri }) { doc ->
                                FolderVideoRow(
                                    doc = doc,
                                    imported = VideoTree.isImported(doc.uri, sources),
                                    selecting = selecting,
                                    selected = doc.uri in selection,
                                    previewAt = folderPreviewAt,
                                    onGeneratePreview = onGenerateFolderPreview,
                                    onOpen = {
                                        nameTarget = doc
                                        nameDraft = doc.displayName
                                    },
                                    onToggleSelected = {
                                        selectedUris =
                                            LibrarySelection.toggle(selectedUris, doc.uri)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // The import-with-name dialog (owner request 2026-11-15): the file's
    // display name pre-filled, editable; confirm imports. A blank draft
    // imports with the file's own name (the rename seam rejects blank —
    // the record never loses its name to whitespace).
    val target = nameTarget
    if (target != null) {
        AlertDialog(
            onDismissRequest = { nameTarget = null },
            title = { Text(stringResource(R.string.library_folder_import_dialog_title)) },
            text = {
                OutlinedTextField(
                    value = nameDraft,
                    onValueChange = { nameDraft = it },
                    label = {
                        Text(stringResource(R.string.library_folder_import_dialog_name_label))
                    },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        nameTarget = null // close first: the import runs on the caller
                        val edited = nameDraft.trim().takeIf { it.isNotBlank() }
                        val result = onImport(
                            target.uri,
                            // The KIND routes on the FILE's extension —
                            // never the user's edit (a renamed "Sunset"
                            // stays an MCRAW clip).
                            VideoTree.kindFor(target.displayName),
                            edited,
                        )
                        result.onFailure { e ->
                            val msg = ImportErrors.fromException("import", e)
                            val text = context.getString(
                                msg.messageRes,
                                msg.causeArg ?: e.javaClass.simpleName,
                            )
                            scope.launch { snackbarHostState.showSnackbar(text) }
                        }
                    },
                ) {
                    Text(stringResource(R.string.library_folder_import_dialog_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { nameTarget = null }) {
                    Text(stringResource(R.string.library_folder_import_dialog_cancel))
                }
            },
        )
    }
}

/**
 * One grid cell: a 1:1 tile with the file's REAL first-frame preview
 * when one is persisted (owner request 2026-11-15: "import edilmemiş
 * videoların bile thumbnailini göstermeli" — even NOT-yet-imported
 * videos show their thumbnail), the video glyph as the placeholder
 * while missing or loading (the Library row's placeholder-while-loading
 * shape), the file name beneath, and the stock CheckCircle pair while
 * selecting (the FileListRow affordance, moved to the tile's corner).
 *
 * The preview rides produceState keyed on the document's uri (the
 * FileListRow thumbnail-decode precedent): the persisted folder-namespace
 * PNG decodes off the UI thread when present; when missing, ONE bounded
 * generation runs through [onGeneratePreview] (the caller's shared
 * suspending gate — the LibraryThumbnailBackfill precedent) and the
 * fresh file decodes the same way. produceState cancels when the cell
 * leaves composition, so a fast scroll through a 100+ video folder
 * never queues the whole folder — only the composed window generates,
 * at most the gate's permits at a time. A failed generation keeps the
 * glyph (honest placeholder, retried on the next browser open).
 *
 * An already-imported cell renders DIMMED (40% alpha) with an
 * "Imported" tag and takes NO gestures — visible for context, outside
 * the action set. Its preview comes from the SAME document-keyed
 * namespace (the cell knows the document, not any library id): a
 * re-import of the same file lands on the existing record either way,
 * and the import cleanup deletes the folder-cache file.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FolderVideoCell(
    doc: VideoTree.VideoDocument,
    imported: Boolean,
    selecting: Boolean,
    selected: Boolean,
    previewAt: (uri: String) -> String?,
    onGeneratePreview: suspend (uri: String, displayName: String) -> Unit,
    onOpen: () -> Unit,
    onToggleSelected: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .then(
                if (imported) {
                    // Dimmed, non-interactive: the cell is context
                    // ("already in the library"), not an action.
                    Modifier.alpha(0.4f)
                } else {
                    Modifier.combinedClickable(
                        onClick = { if (selecting) onToggleSelected() else onOpen() },
                        onLongClick = onToggleSelected,
                    )
                },
            ),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            // The preview slot: the persisted folder-namespace PNG when
            // one exists, else ONE bounded generation then the fresh
            // file — the glyph stays underneath as the placeholder
            // (decode ONCE, persisted, never re-developed per
            // composition).
            val bitmap by produceState<Bitmap?>(initialValue = null, doc.uri) {
                var path = previewAt(doc.uri)
                if (path == null) {
                    onGeneratePreview(doc.uri, doc.displayName)
                    path = previewAt(doc.uri)
                }
                if (path != null) {
                    value = withContext(Dispatchers.IO) {
                        try {
                            BitmapFactory.decodeFile(path)
                        } catch (e: Exception) {
                            null
                        }
                    }
                }
            }
            if (bitmap != null) {
                Image(
                    bitmap = bitmap!!.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                Icon(
                    imageVector = Icons.Filled.PlayArrow,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (imported) {
                Text(
                    text = stringResource(R.string.library_folder_imported),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 6.dp),
                )
            }
            if (selecting && !imported) {
                Icon(
                    imageVector = if (selected) {
                        Icons.Filled.CheckCircle
                    } else {
                        Icons.Outlined.CheckCircle
                    },
                    contentDescription = null,
                    tint = if (selected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp),
                )
            }
        }
        Text(
            text = doc.displayName,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

/**
 * The browser's two renderings (owner request 2026-11-28): the GRID (the
 * pre-existing takeover tile grid — the default, the takeover's own
 * visual identity) and the LIST (the compact row). The toggle's target
 * is the other rendering (the [com.ritim.ritimcraw.data.LibraryViewMode]
 * shape, minus the wire persistence the owner did not ask for).
 */
private enum class FolderViewMode { GRID, LIST }

/**
 * The thin control row (owner request 2026-11-28): the sort button with
 * its dropdown and the view-mode toggle — the LibrarySortMenuButton
 * structure with the FOLDER's own field set (Name/Size/Date — the SAF
 * document columns the [FolderSort] rule orders by; Duration and
 * Resolution are Library-record fields a folder file does not carry).
 * Icon-only 48dp targets: the owner does not want clutter, so the row
 * carries no labels — the a11y descriptions spell both actions.
 */
@Composable
private fun FolderBrowserControlRow(
    sortKey: FolderSort.Key,
    sortAscending: Boolean,
    viewMode: FolderViewMode,
    onSortKeySelect: (FolderSort.Key) -> Unit,
    onSortAscendingSelect: (Boolean) -> Unit,
    onViewModeToggle: (FolderViewMode) -> Unit,
) {
    var sortMenuOpen by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            // The LibraryToolbar rhythm: 16dp gutters, a 48dp minimum so
            // the row is never shorter than its touch targets, and a
            // thin 4/8 vertical beat around the content.
            .padding(start = 12.dp, top = 0.dp, end = 12.dp, bottom = 4.dp)
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            IconButton(onClick = { sortMenuOpen = true }) {
                Icon(
                    imageVector = Sort,
                    contentDescription = stringResource(R.string.library_sort),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            DropdownMenu(
                expanded = sortMenuOpen,
                onDismissRequest = { sortMenuOpen = false },
            ) {
                // Section: Sort by. The check rides the chosen field;
                // the unselected rows keep the check's 24dp slot so every
                // label aligns in one column (the Library menu's shape).
                DropdownMenuItem(
                    text = {
                        Text(
                            text = stringResource(R.string.sort_by),
                            style = TextStyle(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    enabled = false,
                    onClick = {},
                )
                listOf(
                    FolderSort.Key.NAME to R.string.sort_name,
                    FolderSort.Key.SIZE to R.string.sort_size,
                    FolderSort.Key.DATE to R.string.sort_date,
                ).forEach { (key, labelRes) ->
                    val selected = key == sortKey
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = stringResource(labelRes),
                                style = TextStyle(
                                    fontWeight = if (selected) FontWeight.SemiBold else null,
                                ),
                            )
                        },
                        leadingIcon = if (selected) {
                            {
                                Icon(
                                    imageVector = Check,
                                    contentDescription = null,
                                    modifier = Modifier.size(24.dp),
                                )
                            }
                        } else {
                            { Spacer(Modifier.size(24.dp)) }
                        },
                        onClick = {
                            sortMenuOpen = false
                            onSortKeySelect(key)
                        },
                        // Radio semantics: exactly one field is always
                        // chosen (the folder sort has no null "today's
                        // order" state — the default IS Name).
                        modifier = Modifier.semantics { role = Role.RadioButton },
                    )
                }
                // Section: Order.
                DropdownMenuItem(
                    text = {
                        Text(
                            text = stringResource(R.string.sort_order),
                            style = TextStyle(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    enabled = false,
                    onClick = {},
                )
                listOf(
                    true to R.string.order_ascending,
                    false to R.string.order_descending,
                ).forEach { (ascending, labelRes) ->
                    val selected = ascending == sortAscending
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = stringResource(labelRes),
                                style = TextStyle(
                                    fontWeight = if (selected) FontWeight.SemiBold else null,
                                ),
                            )
                        },
                        leadingIcon = if (selected) {
                            {
                                Icon(
                                    imageVector = Check,
                                    contentDescription = null,
                                    modifier = Modifier.size(24.dp),
                                )
                            }
                        } else {
                            { Spacer(Modifier.size(24.dp)) }
                        },
                        onClick = {
                            sortMenuOpen = false
                            onSortAscendingSelect(ascending)
                        },
                        modifier = Modifier.semantics { role = Role.RadioButton },
                    )
                }
            }
        }
        // The view-mode toggle: the spec's icon pair (the Library
        // toolbar's own) — the grid shows the list icon, the list shows
        // the grid icon.
        IconButton(onClick = {
            onViewModeToggle(if (viewMode == FolderViewMode.GRID) {
                FolderViewMode.LIST
            } else {
                FolderViewMode.GRID
            })
        }) {
            if (viewMode == FolderViewMode.GRID) {
                Icon(
                    imageVector = ViewList,
                    contentDescription = stringResource(R.string.view_switch_to_list),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Icon(
                    imageVector = GridView,
                    contentDescription = stringResource(R.string.view_switch_to_grid),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * One LIST row (owner request 2026-11-28): a compact document row — the
 * same preview the tile develops (the document-keyed folder namespace,
 * ONE produceState per row, the cell's own decode-then-show shape), the
 * file's display name, and the "size · date" supporting line the SAF
 * columns fill. Selection keeps the tile's exact gesture contract (tap
 * toggles while selecting, long-press enters) with the CheckCircle
 * pair at the row's end — the FileListRow affordance. An
 * already-imported row renders DIMMED and takes NO gestures, the same
 * "visible context, outside the action set" contract as the tile.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FolderVideoRow(
    doc: VideoTree.VideoDocument,
    imported: Boolean,
    selecting: Boolean,
    selected: Boolean,
    previewAt: (uri: String) -> String?,
    onGeneratePreview: suspend (uri: String, displayName: String) -> Unit,
    onOpen: () -> Unit,
    onToggleSelected: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .then(
                if (imported) {
                    // Dimmed, non-interactive — the tile contract.
                    Modifier.alpha(0.4f)
                } else {
                    Modifier.combinedClickable(
                        onClick = { if (selecting) onToggleSelected() else onOpen() },
                        onLongClick = onToggleSelected,
                    )
                },
            )
            .heightIn(min = 56.dp)
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The preview: the SAME produceState the cell runs (persisted
        // file or ONE bounded generation, decode off the UI thread) at a
        // fixed compact slot — a list row shows a small square, not the
        // tile's 1:1.
        val bitmap by produceState<Bitmap?>(initialValue = null, doc.uri) {
            var path = previewAt(doc.uri)
            if (path == null) {
                onGeneratePreview(doc.uri, doc.displayName)
                path = previewAt(doc.uri)
            }
            if (path != null) {
                value = withContext(Dispatchers.IO) {
                    try {
                        BitmapFactory.decodeFile(path)
                    } catch (e: Exception) {
                        null
                    }
                }
            }
        }
        Box(
            Modifier
                .size(48.dp)
                .clip(MaterialTheme.shapes.extraSmall),
            contentAlignment = Alignment.Center,
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap!!.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                // The honest placeholder (the cell's shape): the glyph
                // while missing or loading.
                Icon(
                    imageVector = Icons.Filled.PlayArrow,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Column(
            Modifier
                .weight(1f)
                .padding(start = 12.dp, end = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = doc.displayName,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            // The supporting line: "size · date" (the LibraryRowModel
            // supportingLine join), either part HIDING when the provider
            // did not report it (null is not a fake number); the whole
            // line drops when neither is known.
            val sizeText = FolderSort.sizeText(doc.sizeBytes)
            val dateText = FolderSort.dateText(doc.lastModifiedMs)
            val supporting = listOf(sizeText, dateText)
                .filter { it.isNotBlank() }
                .joinToString(" · ")
            if (supporting.isNotBlank()) {
                Text(
                    text = supporting,
                    style = MaterialTheme.typography.bodySmall.merge(Tnum),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (imported) {
                Text(
                    text = stringResource(R.string.library_folder_imported),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (selecting && !imported) {
            Icon(
                imageVector = if (selected) {
                    Icons.Filled.CheckCircle
                } else {
                    Icons.Outlined.CheckCircle
                },
                contentDescription = null,
                tint = if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

@Composable
private fun EmptyFolder(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = stringResource(R.string.library_folder_browser_empty),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun FailedFolder(error: Exception, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            // The honest cause + recovery (DESIGN.md Error states), never
            // a bare "failed": a dropped grant or unreachable provider.
            text = stringResource(
                R.string.library_folder_browser_failed,
                error.message ?: error.javaClass.simpleName,
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 32.dp, end = 32.dp),
        )
    }
}
