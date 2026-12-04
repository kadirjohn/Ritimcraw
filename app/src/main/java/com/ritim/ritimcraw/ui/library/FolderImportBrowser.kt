package com.ritim.ritimcraw.ui.library

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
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
import androidx.compose.material.icons.filled.Delete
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
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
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
 * Naming: Import (the preview's footer or the item menu — see PREVIEW +
 * ITEM MENU below) opens the import dialog with the file's display name
 * pre-filled in an editable field — confirm imports and the edited name
 * lands on the record through [onImport]'s editedName (the rename seam,
 * applied AFTER the import so the in-flight gyro auto-match pairs the
 * file's REAL name with its sibling .gcsv). The menu's Select enters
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
 * the default — or the compact LIST row with the date + size line).
 * The pair is rememberSaveable (session-scoped: the owner asked for the
 * controls, not cross-session persistence — the LibraryPrefsStore seam
 * is where persistence would land if ever wanted).
 *
 * DELETE FROM DISK (owner request 2026-11-28: "çöp kutusu doğrudan
 * diskten .mcraw videoyu silebilmeli"): the selection bar's trash runs
 * [FolderDelete] through [onDeleteFromDisk] — the caller (AppNav)
 * drives SAF's DocumentsContract.deleteDocument and, for a document
 * the library holds, the SAME ClipDeletion composition the Library's
 * trash runs. The pure plan/order rules (file first, records only
 * after the file really left, per-target batch honesty) live in
 * [FolderDelete] (JVM-tested); the dialog confirms before anything
 * leaves the disk (irreversible, unlike the Library's record-only
 * trash). A read-only tree grant's SecurityException surfaces as the
 * honest "no write access — re-pick the folder" snackbar, never a
 * bare "failed".
 *
 * SELECTION ANIMATIONS (owner request 2026-11-28, the Library's new
 * pattern the owner liked — "yeni animasyonlara bayıldım"): the
 * header's title-under slot swaps between the change-folder header row
 * and the selection bar through AnimatedContent (220ms fade + a
 * quarter-slide, the Library's own transition), so the TITLE itself
 * never vanishes and the grid below never shifts; the CheckCircle pair
 * on every cell/row CROSSES smoothly — a spring scale (0.6 -> 1) plus
 * tint drift on the filled mark while the outlined pair fades — the
 * filled/outlined glyph swap reads as one continuous check, not a
 * blink.
 *
 * PREVIEW + ITEM MENU (owner request 2026-12-04: "import from folder
 * menüsünde, file delete özelliği de olsun (diskten) … user basılı
 * tutunca silebilsin, ve import etmeden önce user tek kere bir videoya
 * tıklar ise preview edebilsin"): a TAP (outside selection) opens the
 * [FolderPreviewSheet] — the file plays / shows WITHOUT importing, with
 * Import (the name dialog above) and Delete from disk in its footer. A
 * LONG-PRESS opens the item menu (Import / Select / Delete from disk);
 * Select enters the multi-select mode, inside which long-press keeps
 * toggling. Every delete — the menu's, the preview's and the selection
 * bar's — runs the SAME [FolderDelete] plan through the SAME confirm
 * dialog; a delete that removed anything re-enumerates the folder. The
 * menu is mirrored as TalkBack custom actions on the item.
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
    // Delete from disk (owner request 2026-11-28: "çöp kutusu doğrudan
    // diskten .mcraw videoyu silebilmeli"): the caller runs the pure
    // FolderDelete plan — SAF deleteDocument per document, and for a
    // document the library holds (same uri or same document id), the
    // SAME ClipDeletion composition the Library's trash runs in AppNav
    // (record + grade + thumbnail + image-stab analysis). The callback
    // is the caller's because it owns the resolver, the stores and the
    // list refresh; the browser feeds it the plan and renders the
    // verdict (the BulkImportOutcome message shape). Null = the caller
    // cannot delete: every delete affordance (trash, menu item, preview
    // button) is hidden rather than failing on tap.
    onDeleteFromDisk: ((targets: List<FolderDeleteTarget>) -> FolderDeleteOutcome)? = null,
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
    isActivePage: Boolean = true,
    modifier: Modifier = Modifier,
    // WP 2.3 (the media panel's Folder tab): which document names the grid
    // lists, and the import kind a name starts with. The defaults are the
    // Library's video-only behavior, unchanged; the panel passes its type's
    // rule (audio / image names — the import gate still decides on bytes).
    acceptName: (String) -> Boolean = VideoTree::isSupportedVideoName,
    kindOf: (String) -> SourceKind = VideoTree::kindFor,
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
    // A delete that removed files bumps [deleteGeneration] so the listing
    // re-reads the folder (the removed files leave the grid).
    var deleteGeneration by remember { mutableStateOf(0) }
    val listing by produceState<FolderListing?>(
        initialValue = null,
        treeUri,
        extraTreeUris,
        listingGeneration,
        deleteGeneration,
    ) {
        value = withContext(Dispatchers.IO) {
            try {
                val primary = VideoTree.listVideos(context, treeUri, acceptName)
                val union = if (extraTreeUris.isEmpty()) primary else {
                    val seen = primary.map { it.uri }.toHashSet()
                    val out = primary.toMutableList()
                    for (tree in extraTreeUris) {
                        if (tree == treeUri) continue // a duplicate hand-off
                        val docs = try {
                            VideoTree.listVideos(context, tree, acceptName)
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

    // The delete-from-disk confirm (owner request 2026-11-28): armed by
    // the selection bar's trash (the selection), the item menu or the
    // preview (one document), confirmed through the dialog stating what
    // leaves the disk — irreversible, unlike the Library's record-only
    // trash, so the confirm is mandatory. Holds the document uris.
    var pendingDelete by remember { mutableStateOf<List<String>?>(null) }

    // The single-tap preview's document (owner request 2026-12-04).
    var previewTarget by remember { mutableStateOf<VideoTree.VideoDocument?>(null) }

    // The import dialog's target + the editable name draft. The target
    // is the document (not just a uri): the confirm needs the FILE's
    // name for the kind routing while the draft carries the user's edit.
    var nameTarget by remember { mutableStateOf<VideoTree.VideoDocument?>(null) }
    var nameDraft by remember { mutableStateOf("") }

    // Back (the E6 rule shape): rows selected -> back exits SELECTION;
    // no selection -> back closes the browser to the library. The
    // selection handler registers LAST, so it wins while active.
    BackHandler(enabled = isActivePage) { onClose() }
    BackHandler(enabled = isActivePage && selecting) {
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
            }
            // The title-under slot (owner request 2026-11-28, the
            // Library's pattern the owner liked: "title kalıyor, folder
            // ikonu gidip yerine çöp kutusu geliyor"): the header's
            // change-folder button while idle, the selection bar while
            // rows are checked — swapped through AnimatedContent so the
            // TITLE itself never leaves and the grid below never shifts.
            // Both halves share the SAME geometry (one 48dp IconButton
            // tall + the same 8dp bottom padding), so the swap animates
            // content only, never the slot's height — the Library's own
            // no-shift rule.
            // Keyed on the pure topBarOf rule (LibrarySelection), the
            // same JVM-tested swap the Library rides.
            AnimatedContent(
                targetState = LibrarySelection.topBarOf(selection),
                transitionSpec = {
                    // The Library's own transition verbatim (220ms fade +
                    // a quarter-slide, togetherWith): the entering bar
                    // fades in rising, the leaving one fades out sinking
                    // — one continuous top area, never a jump.
                    (fadeIn(tween(220)) + slideInVertically(tween(220)) { it / 4 }) togetherWith
                        (fadeOut(tween(220)) + slideOutVertically(tween(220)) { it / 4 })
                },
                label = "folder-top-bar",
            ) { bar ->
                when (bar) {
                    LibraryTopBar.TOOLBAR -> Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 0.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.End,
                    ) {
                        // The idle half: the change-folder button in the
                        // title row's end slot (the SAME ic_folder glyph
                        // and 48dp target the old header row carried).
                        IconButton(onClick = onChangeFolder) {
                            Icon(
                                painter = painterResource(R.drawable.ic_folder),
                                contentDescription = stringResource(R.string.library_folder_browser_change),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    LibraryTopBar.SELECTION_BAR -> {
                        // The selection bar mirrors the library's (E2):
                        // close exits the mode, the count carries the
                        // state, IMPORT is the non-destructive action
                        // (no confirm — the original files never leave
                        // the folder), and the TRASH arms the
                        // delete-from-disk confirm (destructive — the
                        // dialog is the gate, the Library's own shape).
                        val closeDescription = stringResource(R.string.library_folder_selection_close)
                        val deleteDescription = stringResource(R.string.library_folder_selection_delete)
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
                            if (onDeleteFromDisk != null) {
                                IconButton(onClick = { pendingDelete = selection.toList() }) {
                                    Icon(
                                        Icons.Filled.Delete,
                                        contentDescription = deleteDescription,
                                    )
                                }
                            }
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
                                    actions = FolderItemActions(
                                        onPreview = { previewTarget = doc },
                                        onImport = {
                                            nameTarget = doc
                                            nameDraft = doc.displayName
                                        },
                                        onToggleSelected = {
                                            selectedUris =
                                                LibrarySelection.toggle(selectedUris, doc.uri)
                                        },
                                        onDelete = if (onDeleteFromDisk != null) {
                                            { pendingDelete = listOf(doc.uri) }
                                        } else {
                                            null
                                        },
                                    ),
                                )
                            }
                        }
                    } else {
                        // The LIST rendering (owner request 2026-11-28):
                        // a compact row per document — the SAME preview
                        // the tile develops (the document-keyed folder
                        // namespace, produceState'd ONCE per row), the
                        // name, and the date-left / size-right line the
                        // SAF columns fill (either part hides when the
                        // provider did not report it — null is not a fake
                        // number). Gestures are the tile's own
                        // (tap previews, long-press opens the item menu;
                        // both toggle while selecting) with the CheckCircle pair at the row's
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
                                    actions = FolderItemActions(
                                        onPreview = { previewTarget = doc },
                                        onImport = {
                                            nameTarget = doc
                                            nameDraft = doc.displayName
                                        },
                                        onToggleSelected = {
                                            selectedUris =
                                                LibrarySelection.toggle(selectedUris, doc.uri)
                                        },
                                        onDelete = if (onDeleteFromDisk != null) {
                                            { pendingDelete = listOf(doc.uri) }
                                        } else {
                                            null
                                        },
                                    ),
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
                            kindOf(target.displayName),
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

    // The delete-from-disk confirm (owner request 2026-11-28): states
    // HOW MANY videos leave the DISK and that it cannot be undone —
    // the Library's E2 dialog shape, sharpened for the one honest
    // difference: the Library's trash keeps the files, this one does
    // not. Confirm exits selection mode first (the dialog's rule) and
    // hands the PLAN to the caller; the verdict comes back as the
    // browser's ONE end-of-batch message (the import summary's shape).
    // A permission denial (the read-only tree grant's
    // SecurityException) gets its own recovery message: re-pick the
    // folder, not "try again".
    val deleting = pendingDelete
    val deleteRun = onDeleteFromDisk
    val deleteDocs = deleting?.let { uris -> docs.filter { it.uri in uris } }.orEmpty()
    if (deleting != null && deleteRun != null && deleteDocs.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.library_folder_delete_title)) },
            text = {
                // One document (the item menu / the preview) is named; a
                // selection states the count.
                Text(
                    if (deleteDocs.size == 1) {
                        stringResource(
                            R.string.library_folder_delete_message_one,
                            deleteDocs.single().displayName,
                        )
                    } else {
                        stringResource(R.string.library_folder_delete_message, deleteDocs.size)
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDelete = null
                        // The plan pairs every armed document with the
                        // records bound to it — the PURE rule, so the
                        // caller receives intent, not a re-derivation.
                        val targets = FolderDelete.targets(deleteDocs, sources)
                        // The deleted documents leave the selection (a bulk
                        // delete empties it: exit selection mode first).
                        selectedUris = selectedUris - deleting.toSet()
                        val outcome = deleteRun(targets)
                        if (outcome.deleted > 0) deleteGeneration++
                        val text = if (outcome.permissionDenied) {
                            val cause = outcome.firstError
                                ?.let { it.message ?: it.javaClass.simpleName }
                                .orEmpty()
                            context.getString(
                                R.string.library_folder_delete_no_permission,
                                cause,
                            )
                        } else if (outcome.failed > 0 && outcome.deleted == 0) {
                            val cause = outcome.firstError
                                ?.let { it.message ?: it.javaClass.simpleName }
                                .orEmpty()
                            context.getString(
                                R.string.library_folder_delete_summary_all_failed,
                                outcome.failed,
                                targets.size,
                                cause,
                            )
                        } else {
                            context.getString(
                                R.string.library_folder_delete_summary,
                                outcome.deleted,
                                outcome.failed,
                            )
                        }
                        scope.launch { snackbarHostState.showSnackbar(text) }
                    },
                ) {
                    Text(stringResource(R.string.library_folder_delete_confirm))
                }
            },
            dismissButton = {
                // Cancel keeps the selection (the browser's own rule:
                // only delete, or the bar's close, exits the mode — the
                // user may just have wanted to look).
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.library_folder_delete_cancel))
                }
            },
        )
    }

    // The single-tap preview (owner request 2026-12-04): plays / shows the
    // file WITHOUT importing it; Import hands over to the name dialog,
    // Delete arms the same confirm as every other delete.
    previewTarget?.let { doc ->
        FolderPreviewSheet(
            doc = doc,
            mode = FolderPreview.modeFor(kindOf(doc.displayName)),
            previewAt = folderPreviewAt,
            onGeneratePreview = onGenerateFolderPreview,
            onImport = {
                previewTarget = null
                nameTarget = doc
                nameDraft = doc.displayName
            },
            onDelete = if (onDeleteFromDisk != null) {
                {
                    previewTarget = null
                    pendingDelete = listOf(doc.uri)
                }
            } else {
                null
            },
            onDismiss = { previewTarget = null },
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
    actions: FolderItemActions,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        Column(
            Modifier
                .fillMaxWidth()
                .then(
                    if (imported) {
                        // Dimmed, non-interactive: the cell is context
                        // ("already in the library"), not an action.
                        Modifier.alpha(0.4f)
                    } else {
                        folderItemGestures(selecting, actions) { menuOpen = true }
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
                    FolderCheckMark(
                        selected = selected,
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
        FolderItemMenu(
            expanded = menuOpen,
            actions = actions,
            onDismiss = { menuOpen = false },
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
 * The animated selection mark (owner request 2026-11-28: the Library's
 * new animation style the owner liked, applied to the browser's OWN
 * cells/rows — "CheckCircle'lar animasyonlu olmalı, outlined→filled
 * yumuşak"): a Box with the OUTLINED glyph always underneath and the
 * FILLED glyph layered on top — the checked spring (a 0.6 -> 1 scale,
 * the stock `spring()` rhythm) drives the filled mark's pop while a
 * 180ms tween fades it, so a check reads as one continuous draw-in
 * and an uncheck as its reverse, never a glyph blink-swap.
 *
 * Stock Compose only (no new dependency): animateFloatAsState for the
 * scale and the alpha, Box layering for the pair, the tint pair the
 * old static mark carried (primary checked / onSurfaceVariant
 * unchecked). Decorative, as the old mark was: the row/tile's own
 * combinedClickable target carries the toggle semantics.
 */
@Composable
private fun FolderCheckMark(
    selected: Boolean,
    modifier: Modifier = Modifier,
) {
    // The scale: 1 at rest, 0.6 the instant the mark flips checked —
    // the spring then settles it back to 1, the "pop" of the check.
    val scale by animateFloatAsState(
        targetValue = if (selected) 1f else 0.6f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = 800f),
        label = "folder-check-scale",
    )
    // The filled mark's alpha: a short tween (faster than the spring's
    // settle, so the fade finishes inside the pop).
    val fillAlpha by animateFloatAsState(
        targetValue = if (selected) 1f else 0f,
        animationSpec = tween(180),
        label = "folder-check-alpha",
    )
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        // The outlined pair: always the bottom layer (unchecked state).
        Icon(
            imageVector = Icons.Outlined.CheckCircle,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // The filled pair: the top layer, faded + scaled by the check.
        // The conditional keeps the zero-alpha glyph off the tree while
        // unchecked (the pair re-subscribes on the flip, which is
        // exactly the moment the animation starts).
        if (fillAlpha > 0.01f) {
            Icon(
                imageVector = Icons.Filled.CheckCircle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .scale(scale)
                    .alpha(fillAlpha),
            )
        }
    }
}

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
 * file's display name, and the date-left / size-right line the SAF
 * columns fill (date left, size right). Gestures are the tile's
 * [folderItemGestures] (tap previews, long-press opens the item menu;
 * both toggle while selecting) with the CheckCircle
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
    actions: FolderItemActions,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier
                .fillMaxWidth()
                .then(
                    if (imported) {
                        // Dimmed, non-interactive — the tile contract.
                        Modifier.alpha(0.4f)
                    } else {
                        folderItemGestures(selecting, actions) { menuOpen = true }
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
                // The supporting line (owner request 2026-12-04: "tarih solda
                // liste modunda iken, boyut sağda olsun"): the DATE at the
                // start (it takes the spare width and ellipsizes first), the
                // SIZE at the end (short, never cut). Either part hides when
                // the provider did not report it (null is not a fake number);
                // the whole line drops when neither is known.
                val sizeText = FolderSort.sizeText(doc.sizeBytes)
                val dateText = FolderSort.dateText(doc.lastModifiedMs)
                if (sizeText.isNotBlank() || dateText.isNotBlank()) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = dateText,
                            style = MaterialTheme.typography.bodySmall.merge(Tnum),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (sizeText.isNotBlank()) {
                            Text(
                                text = sizeText,
                                style = MaterialTheme.typography.bodySmall.merge(Tnum),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                    }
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
                FolderCheckMark(selected = selected)
            }
        }
        FolderItemMenu(
            expanded = menuOpen,
            actions = actions,
            onDismiss = { menuOpen = false },
        )
    }
}

/**
 * What a not-yet-imported item can do (owner request 2026-12-04): the tap
 * preview, the import dialog, the selection toggle, and the single-file
 * delete from disk (null when the caller cannot delete).
 */
private class FolderItemActions(
    val onPreview: () -> Unit,
    val onImport: () -> Unit,
    val onToggleSelected: () -> Unit,
    val onDelete: (() -> Unit)?,
)

/**
 * The item gestures (owner request 2026-12-04): outside selection a TAP
 * previews and a LONG-PRESS opens the item menu; inside selection both
 * toggle (the pre-existing multi-select contract). TalkBack reaches the
 * menu's actions as custom actions on the item itself.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun folderItemGestures(
    selecting: Boolean,
    actions: FolderItemActions,
    onOpenMenu: () -> Unit,
): Modifier {
    val previewLabel = stringResource(R.string.library_folder_item_preview)
    val menuLabel = stringResource(R.string.library_folder_item_actions)
    val selectLabel = stringResource(R.string.library_folder_item_select)
    val importLabel = stringResource(R.string.library_folder_item_import)
    val deleteLabel = stringResource(R.string.library_folder_item_delete)
    return Modifier
        .combinedClickable(
            onClickLabel = if (selecting) null else previewLabel,
            onLongClickLabel = if (selecting) null else menuLabel,
            onClick = { if (selecting) actions.onToggleSelected() else actions.onPreview() },
            onLongClick = { if (selecting) actions.onToggleSelected() else onOpenMenu() },
        )
        .semantics {
            if (!selecting) {
                customActions = buildList {
                    add(CustomAccessibilityAction(importLabel) { actions.onImport(); true })
                    add(CustomAccessibilityAction(selectLabel) { actions.onToggleSelected(); true })
                    actions.onDelete?.let { delete ->
                        add(CustomAccessibilityAction(deleteLabel) { delete(); true })
                    }
                }
            }
        }
}

/** The long-press menu: Import, Select (enters multi-select), Delete from disk. */
@Composable
private fun FolderItemMenu(
    expanded: Boolean,
    actions: FolderItemActions,
    onDismiss: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(
            text = { Text(stringResource(R.string.library_folder_item_import)) },
            onClick = {
                onDismiss()
                actions.onImport()
            },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.library_folder_item_select)) },
            onClick = {
                onDismiss()
                actions.onToggleSelected()
            },
        )
        actions.onDelete?.let { delete ->
            DropdownMenuItem(
                text = {
                    Text(
                        text = stringResource(R.string.library_folder_item_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                },
                onClick = {
                    onDismiss()
                    delete()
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
