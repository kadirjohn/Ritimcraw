package com.ritim.ritimcraw.ui.timeline

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.ImportGateVerdict
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.SourceKindRules
import com.ritim.ritimcraw.data.VideoTree
import com.ritim.ritimcraw.ui.components.AppSegmentedControl
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.components.RitimSheetSize
import com.ritim.ritimcraw.ui.library.AudioImportText
import com.ritim.ritimcraw.ui.library.BulkImportOutcome
import com.ritim.ritimcraw.ui.library.FolderImportBrowser
import com.ritim.ritimcraw.ui.library.LibraryRowModel
import com.ritim.ritimcraw.ui.library.SourceImportRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/*
 * WP 2.3 · the media panel's Compose layer (docs/MEDIA_PANEL.md). THIN: every
 * decision — type filter, search, badges, selection, placement, quick path —
 * is the pure MediaPanelModel.kt; this file draws it on the shared RitimSheet
 * shell (the owner's "every picker/form opens from the bottom") and hosts the
 * existing folder-import takeover for the Folder tab.
 *
 * Device-gated: nothing here is JVM-tested (Compose + SAF); the visual pass
 * is in the doc's device checklist ("görsel doğrulanmadı").
 */

/**
 * The shell's folder-flow seams for the Folder tab — the SAME callbacks the
 * Library's folder browser runs (AppNav owns the stores, the duplicate ask,
 * the per-file grant, thumbnail + probe + facts pass, the remembered folder).
 */
class MediaPanelFolderHost(
    /** The remembered import folder (tree uri), or null before the first pick. */
    val rememberedFolder: String?,
    /** A landed tree pick: persist it and release the old grant (FolderFlow's guard). */
    val onFolderPicked: (oldUri: String?, newUri: String) -> Unit,
    /** One document into the Library (the folder flow's single-file path). */
    val importOne: (uri: String, kind: SourceKind, editedName: String?) -> Result<MediaSource>,
    /** Several documents into the Library (the folder flow's bulk path). */
    val importMany: (docs: List<VideoTree.VideoDocument>) -> BulkImportOutcome,
    val folderPreviewAt: (uri: String) -> String?,
    val generateFolderPreview: suspend (uri: String, displayName: String) -> Unit,
    /** WP 2.6: an offline row's "Yeniden bağla" opens the relink sheet through this; null = action hidden. */
    val relink: com.ritim.ritimcraw.ui.relink.RelinkPanelHost? = null,
    /** WP 7.6: the "DNG sequence (folder)" import (Video panel's Folder tab); null = hidden. */
    val importDngSequence: (() -> Unit)? = null,
    /** The folder browser's delete-from-disk (the Library's FolderDelete run); null = delete hidden. */
    val deleteFromDisk: ((List<com.ritim.ritimcraw.ui.library.FolderDeleteTarget>) -> com.ritim.ritimcraw.ui.library.FolderDeleteOutcome)? = null,
)

/** A file the WP 2.2 import gate refused; [message] is the localized reason. */
private class MediaImportRejected(message: String) : Exception(message)

/** Saves the selection's ordered ids across configuration change / process death. */
private val SelectionSaver = listSaver<MediaPanelSelection, String>(
    save = { ArrayList(it.ids) },
    restore = { MediaPanelSelection(it) },
)

/**
 * The whole "+" flow: the Compact type picker, the Tall panel, and the
 * full-screen folder browser behind the Folder tab. [stage] is the
 * screen's saveable [MediaPanelStage] value; [onAdd] places the picked
 * sources (the screen runs [MediaPanelPlanner] and records the edit) and
 * answers whether anything landed.
 */
@Composable
internal fun MediaPanelHost(
    stage: String?,
    onStage: (String?) -> Unit,
    sources: List<MediaSource>,
    usedSourceIds: Set<String>,
    projectOffline: Map<String, MediaOffline>,
    thumbnailAt: (String) -> String?,
    thumbnailRevision: Int,
    requestThumbnail: suspend (MediaSource) -> Unit,
    folderHost: MediaPanelFolderHost?,
    onAdd: (MediaPanelType, List<MediaSource>) -> Boolean,
    // WP 2.4: the create-project sheet's "start from video" — ONE pick
    // (a tap replaces the selection), titled and confirmed as a choice.
    single: Boolean = false,
    // WP 3.2: a video clip is selected — VIDEO / IMAGE may go to its track or the one
    // above ([MediaTrackPlacement]); null choice = the default (appended to V1).
    placementOffered: Boolean = false,
    canPlaceAbove: Boolean = false,
    placement: MediaTrackPlacement? = null,
    onPlacement: (MediaTrackPlacement?) -> Unit = {},
    // WP 5.4: the picker's "Title" row (null = not offered).
    onAddTitle: (() -> Unit)? = null,
) {
    val type = MediaPanelStage.typeOf(stage)
    val typeKey = type?.name
    // Per-type panel state: a new type starts clean (selection, tab, search).
    var selection by rememberSaveable(typeKey, stateSaver = SelectionSaver) {
        mutableStateOf(MediaPanelSelection())
    }
    var tab by rememberSaveable(typeKey) { mutableStateOf(MediaPanelTab.LIBRARY) }
    var query by rememberSaveable(typeKey) { mutableStateOf("") }
    // The folder takeover: the tree it shows (null = closed) + the re-enumeration nonce.
    var browserTree by rememberSaveable { mutableStateOf<String?>(null) }
    var browserGeneration by rememberSaveable { mutableStateOf(0) }
    // WP 2.6: the source whose relink sheet replaces the panel (null = panel shown).
    var relinkFor by rememberSaveable { mutableStateOf<String?>(null) }
    // Document uris the browser imported this visit — resolved to Library ids on close.
    var importedUris by rememberSaveable { mutableStateOf(listOf<String>()) }
    val latestSources by rememberUpdatedState(sources)

    fun close() {
        selection = MediaPanelSelection()
        query = ""
        tab = MediaPanelTab.LIBRARY
        onStage(null)
    }

    val context = LocalContext.current
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null || folderHost == null) return@rememberLauncherForActivityResult
        takeTreeGrant(context, uri)
        folderHost.onFolderPicked(folderHost.rememberedFolder, uri.toString())
        browserTree = uri.toString()
        browserGeneration++
    }

    // Every non-unknown source of the type, search ignored: the prune set (a
    // search never unchecks a row; a deleted / offline row does).
    val allItems = if (type == null) {
        emptyList()
    } else {
        MediaPanelModel.items(sources, type, "", usedSourceIds, projectOffline)
    }
    val selectableIds = allItems.filter { it.selectable }.mapTo(HashSet()) { it.id }
    LaunchedEffect(selectableIds) {
        selection = selection.prune(selectableIds)
    }

    if (type == null) {
        if (stage == MediaPanelStage.PICKER) {
            MediaTypePickerSheet(
                onPick = { onStage(MediaPanelStage.panel(it)) },
                onDismiss = { onStage(null) },
                onTitle = onAddTitle?.let { add -> { onStage(null); add() } },
            )
        }
        return
    }

    val relinkHost = folderHost?.relink
    val relinkSource = relinkFor?.let { id -> sources.firstOrNull { it.id == id } }
    if (relinkHost != null && relinkSource != null) {
        val target = com.ritim.ritimcraw.data.project2.RelinkTarget(
            sourceId = relinkSource.id,
            name = relinkSource.displayOrId,
            baseline = relinkHost.baselineOf(relinkSource.id)
                ?: com.ritim.ritimcraw.data.project2.MediaFingerprint(
                    displayName = relinkSource.originalName.ifBlank { relinkSource.displayName },
                    uri = relinkSource.uri,
                ),
        )
        com.ritim.ritimcraw.ui.relink.RelinkSheet(
            targets = remember(relinkSource.id) { listOf(target) },
            io = relinkHost.io,
            onApplied = relinkHost.onApplied,
            onDismiss = { relinkFor = null },
        )
        return
    }

    val tree = browserTree
    if (tree != null && folderHost != null) {
        MediaPanelFolderBrowser(
            type = type,
            treeUri = tree,
            generation = browserGeneration,
            sources = sources,
            host = folderHost,
            onImported = { uris -> importedUris = importedUris + uris },
            onChangeFolder = { folderPicker.launch(null) },
            onClose = {
                // Back in the panel: what landed in the Library is selected here.
                val ids = MediaPanelModel.importedSourceIds(importedUris, latestSources)
                val fresh = MediaPanelModel.items(latestSources, type, "", usedSourceIds, projectOffline)
                selection = selection.adopt(ids, fresh.filter { it.selectable }.mapTo(HashSet()) { it.id })
                // Single pick: the last imported file is the choice.
                if (single && selection.size > 1) selection = MediaPanelSelection(listOf(selection.ids.last()))
                importedUris = emptyList()
                tab = MediaPanelTab.LIBRARY
                browserTree = null
            },
        )
        return
    }

    val items = MediaPanelModel.items(sources, type, query, usedSourceIds, projectOffline)
    MediaPanelSheet(
        type = type,
        tab = tab,
        onTab = { tab = it },
        query = query,
        onQuery = { query = it },
        items = items,
        hasAnyOfType = allItems.isNotEmpty(),
        selection = selection,
        onToggle = { selection = if (single) selection.only(it) else selection.toggle(it) },
        onRelink = if (relinkHost != null) ({ relinkFor = it.id }) else null,
        single = single,
        placementOffered = placementOffered && !single && type != MediaPanelType.AUDIO,
        canPlaceAbove = canPlaceAbove,
        placement = placement,
        onPlacement = onPlacement,
        thumbnailAt = thumbnailAt,
        thumbnailRevision = thumbnailRevision,
        requestThumbnail = requestThumbnail,
        folderLabel = MediaPanelModel.folderLabel(folderHost?.rememberedFolder),
        folderAvailable = folderHost != null,
        onOpenFolder = {
            val remembered = folderHost?.rememberedFolder
            if (remembered != null) {
                browserTree = remembered
                browserGeneration++
            } else {
                folderPicker.launch(null)
            }
        },
        onChooseFolder = { folderPicker.launch(null) },
        onImportDngSequence = folderHost?.importDngSequence?.takeIf { type == MediaPanelType.VIDEO },
        onAdd = {
            val byId = sources.associateBy { it.id }
            val picked = selection.ids.mapNotNull { byId[it] }
            if (onAdd(type, picked)) close()
        },
        onDismiss = ::close,
    )
}

/** Takes the persistable tree grant (read + write, else read) — the Library's folder pick, verbatim. */
private fun takeTreeGrant(context: Context, uri: Uri) {
    try {
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (e: SecurityException) {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    } catch (e: SecurityException) {
        // Non-fatal (the Library's rule): the browser's listing reports the real state.
    }
}

/** Step 1: Video / Audio / Image (+ WP 5.4 Title) (Compact sheet). */
@Composable
private fun MediaTypePickerSheet(
    onPick: (MediaPanelType) -> Unit,
    onDismiss: () -> Unit,
    onTitle: (() -> Unit)? = null,
) {
    RitimSheet(
        title = stringResource(R.string.media_panel_picker_title),
        onDismiss = onDismiss,
        size = RitimSheetSize.Compact,
    ) {
        Column(Modifier.padding(vertical = 8.dp)) {
            for (t in MediaPanelType.entries) {
                PickerRow(
                    iconRes = typeIconRes(t),
                    label = stringResource(typeLabelRes(t)),
                    hint = stringResource(if (t.addable) typeHintRes(t) else R.string.media_panel_image_later),
                    onClick = { onPick(t) },
                )
            }
            if (onTitle != null) {
                PickerRow(
                    iconRes = R.drawable.ic_title,
                    label = stringResource(R.string.media_panel_type_title),
                    hint = stringResource(R.string.media_panel_type_title_hint),
                    onClick = onTitle,
                )
            }
        }
    }
}

/** One picker row: icon, label, hint — the whole row is the button. */
@Composable
private fun PickerRow(iconRes: Int, label: String, hint: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = hint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Step 2: the Tall panel — Library / Folder tabs, search, multi-select, "Add (N)". */
@Composable
private fun MediaPanelSheet(
    type: MediaPanelType,
    tab: MediaPanelTab,
    onTab: (MediaPanelTab) -> Unit,
    query: String,
    onQuery: (String) -> Unit,
    items: List<MediaPanelItem>,
    hasAnyOfType: Boolean,
    selection: MediaPanelSelection,
    onToggle: (MediaPanelItem) -> Unit,
    onRelink: ((MediaPanelItem) -> Unit)?,
    thumbnailAt: (String) -> String?,
    thumbnailRevision: Int,
    requestThumbnail: suspend (MediaSource) -> Unit,
    folderLabel: String?,
    folderAvailable: Boolean,
    onOpenFolder: () -> Unit,
    onChooseFolder: () -> Unit,
    onAdd: () -> Unit,
    onDismiss: () -> Unit,
    single: Boolean = false,
    placementOffered: Boolean = false,
    canPlaceAbove: Boolean = false,
    placement: MediaTrackPlacement? = null,
    onPlacement: (MediaTrackPlacement?) -> Unit = {},
    onImportDngSequence: (() -> Unit)? = null,
) {
    val thumbCache = rememberAddClipThumbCache()
    // TL-S2 (kept from the old picker): ask for each missing thumbnail ONE AT
    // A TIME in list order while the panel is open; keyed on the IDS so a
    // stats backfill rewriting records mid-run does not restart it. Audio
    // has no bitmap icon (WP 2.2) and is never asked for.
    val latestThumbnailAt by rememberUpdatedState(thumbnailAt)
    val latestRequest by rememberUpdatedState(requestThumbnail)
    val wanting = items.filter { it.offline == null && SourceKindRules.hasBitmapThumbnail(it.source.kind) }
    LaunchedEffect(wanting.map { it.id }) {
        val todo = withContext(Dispatchers.IO) {
            AddClipThumbnailQueue.missing(wanting.map { it.source }) { latestThumbnailAt(it) }
        }
        for (source in todo) {
            ensureActive()
            if (withContext(Dispatchers.IO) { latestThumbnailAt(source.id) } != null) continue
            try {
                withContext(NonCancellable) { latestRequest(source) }
            } catch (e: Exception) {
                // One bad source never stalls the rest; its row keeps the placeholder.
            }
        }
    }

    val windowHeight = LocalConfiguration.current.screenHeightDp.toFloat()
    val fontScale = LocalDensity.current.fontScale
    val listHeight = MediaPanelLayout.listHeightDp(windowHeight, fontScale).dp
    val addable = type.addable

    RitimSheet(
        title = stringResource(if (single) R.string.media_panel_title_pick_video else panelTitleRes(type)),
        onDismiss = onDismiss,
        size = RitimSheetSize.Tall,
        footer = {
            if (addable) {
                Spacer(Modifier.weight(1f))
            } else {
                // WP 3.2 note: the list is browsable, adding waits for image clips.
                Text(
                    text = stringResource(R.string.media_panel_image_later),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 8.dp),
                )
            }
            Button(
                onClick = onAdd,
                enabled = addable && selection.size > 0,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(
                    if (single) {
                        stringResource(R.string.media_panel_choose)
                    } else {
                        stringResource(R.string.media_panel_add_count, selection.size)
                    },
                )
            }
        },
    ) {
        if (placementOffered) {
            // WP 3.2: "Add to selected track" / "Add to track above" (tap again = default).
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            ) {
                FilterChip(
                    selected = placement == MediaTrackPlacement.SELECTED_TRACK,
                    onClick = {
                        onPlacement(MediaTrackPlacement.SELECTED_TRACK.takeIf { placement != it })
                    },
                    label = { Text(stringResource(R.string.media_panel_add_selected_track), maxLines = 1) },
                    modifier = Modifier.heightIn(min = 48.dp),
                )
                FilterChip(
                    selected = placement == MediaTrackPlacement.TRACK_ABOVE,
                    enabled = canPlaceAbove,
                    onClick = {
                        onPlacement(MediaTrackPlacement.TRACK_ABOVE.takeIf { placement != it })
                    },
                    label = { Text(stringResource(R.string.media_panel_add_track_above), maxLines = 1) },
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }
        if (folderAvailable) {
            AppSegmentedControl(
                options = listOf(
                    stringResource(R.string.media_panel_tab_library),
                    stringResource(R.string.media_panel_tab_folder),
                ),
                selectedIndex = tab.ordinal,
                onSelect = { onTab(MediaPanelTab.entries[it]) },
                minHeight = 48.dp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        when (tab) {
            MediaPanelTab.LIBRARY -> {
                OutlinedTextField(
                    value = query,
                    onValueChange = onQuery,
                    label = { Text(stringResource(R.string.media_panel_search)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                )
                when {
                    !hasAnyOfType -> EmptyLine(stringResource(R.string.media_panel_empty))
                    items.isEmpty() -> EmptyLine(stringResource(R.string.media_panel_no_match, query.trim()))
                    else -> LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(listHeight),
                    ) {
                        items(items, key = { it.id }) { item ->
                            MediaPanelRow(
                                item = item,
                                selected = item.id in selection,
                                thumbnailAt = thumbnailAt,
                                thumbnailRevision = thumbnailRevision,
                                cache = thumbCache,
                                onToggle = { onToggle(item) },
                                onRelink = onRelink?.let { r -> { r(item) } },
                            )
                        }
                    }
                }
            }
            MediaPanelTab.FOLDER -> FolderTab(
                folderLabel = folderLabel,
                onOpenFolder = onOpenFolder,
                onChooseFolder = onChooseFolder,
                onImportDngSequence = onImportDngSequence,
            )
        }
    }
}

@Composable
private fun EmptyLine(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp),
    )
}

/**
 * One row: thumbnail, name, facts line, badges, check. The WHOLE row is the
 * toggle (role Checkbox — TalkBack reads the merged name/facts/badges and the
 * checked state); an offline row is disabled and carries its reason plus the
 * "Yeniden bağla" (WP 2.6 relink sheet; hidden when the host has no relink seam).
 */
@Composable
private fun MediaPanelRow(
    item: MediaPanelItem,
    selected: Boolean,
    thumbnailAt: (String) -> String?,
    thumbnailRevision: Int,
    cache: AddClipThumbCache<Bitmap>,
    onToggle: () -> Unit,
    onRelink: (() -> Unit)?,
) {
    val source = item.source
    val facts = LibraryRowModel.supportingLine(source, LibraryRowModel.durationText(source))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .toggleable(
                value = selected,
                enabled = item.selectable,
                role = Role.Checkbox,
                onValueChange = { onToggle() },
            )
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AddClipThumb(
            source = source,
            thumbnailAt = thumbnailAt,
            thumbnailRevision = thumbnailRevision,
            cache = cache,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = source.displayOrId,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = if (item.offline == null) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                },
            )
            if (facts != null) {
                Text(
                    text = facts,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (item.inProject) {
                Text(
                    text = stringResource(R.string.media_panel_in_project),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier
                        .clip(MaterialTheme.shapes.extraSmall)
                        .background(MaterialTheme.colorScheme.secondaryContainer)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
            val offline = item.offline
            if (offline != null) {
                Text(
                    text = stringResource(offlineRes(offline)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                // WP 2.6: the relink sheet (the row itself stays disabled).
                if (onRelink != null) {
                    TextButton(
                        onClick = onRelink,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.media_panel_relink))
                    }
                }
            }
        }
        if (item.typeAddable) {
            // State mark only: the row's toggleable owns the click and the semantics.
            Checkbox(checked = selected, onCheckedChange = null, enabled = item.selectable)
        }
    }
}

/** The Folder tab: the existing folder-import flow, entered from here. */
@Composable
private fun FolderTab(
    folderLabel: String?,
    onOpenFolder: () -> Unit,
    onChooseFolder: () -> Unit,
    onImportDngSequence: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.media_panel_folder_body),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (folderLabel != null) {
            Text(
                text = stringResource(R.string.media_panel_folder_current, folderLabel),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = onOpenFolder, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.media_panel_folder_open))
            }
            OutlinedButton(onClick = onChooseFolder, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.media_panel_folder_change))
            }
        } else {
            Button(onClick = onOpenFolder, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.media_panel_folder_choose))
            }
        }
        // WP 7.6: a DNG / CinemaDNG folder imports as ONE sequence source
        // (it lands in the Library, then lists here).
        if (onImportDngSequence != null) {
            OutlinedButton(onClick = onImportDngSequence, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.library_import_dng_sequence))
            }
        }
    }
}

/**
 * The Folder tab's takeover: the Library's own [FolderImportBrowser] (grid /
 * list, sort, multi-select, preview generation, duplicate ask), listing the
 * panel type's documents. Every import goes INTO THE LIBRARY through the
 * shell's folder pipeline; for audio / image the WP 2.2 gate runs first
 * (byte sniff + the WP 4.7 audio probe) and a refused file is a counted
 * failure with its localized reason. The landed document uris are reported
 * through [onImported]; the panel selects them on close.
 */
@Composable
private fun MediaPanelFolderBrowser(
    type: MediaPanelType,
    treeUri: String,
    generation: Int,
    sources: List<MediaSource>,
    host: MediaPanelFolderHost,
    onImported: (List<String>) -> Unit,
    onChangeFolder: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val gated = type != MediaPanelType.VIDEO
    // The gate is a suspend IO call; the folder browser's import callbacks are
    // synchronous on the caller's thread (the existing bulk import already
    // runs its repository imports there), so the gate joins it there.
    fun gate(uri: String): Result<SourceKind?> {
        if (!gated) return Result.success(null)
        val verdict = runBlocking { SourceImportRunner.gate(context, uri) }
        val res = AudioImportText.rejectionRes(verdict)
        return if (res == null) {
            Result.success((verdict as? ImportGateVerdict.Accept)?.kind)
        } else {
            Result.failure(MediaImportRejected(context.getString(res)))
        }
    }
    FolderImportBrowser(
        treeUri = treeUri,
        listingGeneration = generation,
        sources = sources,
        onImport = { uri, kind, editedName ->
            gate(uri).fold(
                onSuccess = { gateKind ->
                    host.importOne(uri, gateKind ?: kind, editedName)
                        .onSuccess { onImported(listOf(uri)) }
                },
                onFailure = { Result.failure(it) },
            )
        },
        onImportMany = { docs ->
            var failed = 0
            var firstError: Throwable? = null
            val passed = docs.filter { doc ->
                gate(doc.uri).fold(
                    onSuccess = { true },
                    onFailure = { e ->
                        failed++
                        if (firstError == null) firstError = e
                        false
                    },
                )
            }
            val outcome = if (passed.isEmpty()) {
                BulkImportOutcome(0, 0, null)
            } else {
                host.importMany(passed)
            }
            onImported(passed.map { it.uri })
            BulkImportOutcome(
                imported = outcome.imported,
                failed = outcome.failed + failed,
                firstError = firstError ?: outcome.firstError,
            )
        },
        folderPreviewAt = host.folderPreviewAt,
        onGenerateFolderPreview = host.generateFolderPreview,
        onDeleteFromDisk = host.deleteFromDisk,
        onChangeFolder = onChangeFolder,
        onClose = onClose,
        acceptName = type::acceptsName,
        kindOf = type::importKind,
        modifier = Modifier.fillMaxSize(),
    )
}

private fun typeLabelRes(t: MediaPanelType): Int = when (t) {
    MediaPanelType.VIDEO -> R.string.media_panel_type_video
    MediaPanelType.AUDIO -> R.string.media_panel_type_audio
    MediaPanelType.IMAGE -> R.string.media_panel_type_image
}

private fun typeHintRes(t: MediaPanelType): Int = when (t) {
    MediaPanelType.VIDEO -> R.string.media_panel_type_video_hint
    MediaPanelType.AUDIO -> R.string.media_panel_type_audio_hint
    MediaPanelType.IMAGE -> R.string.media_panel_type_image_hint
}

private fun typeIconRes(t: MediaPanelType): Int = when (t) {
    MediaPanelType.VIDEO -> R.drawable.ic_track_video
    MediaPanelType.AUDIO -> R.drawable.ic_track_audio
    MediaPanelType.IMAGE -> R.drawable.ic_image
}

private fun panelTitleRes(t: MediaPanelType): Int = when (t) {
    MediaPanelType.VIDEO -> R.string.media_panel_title_video
    MediaPanelType.AUDIO -> R.string.media_panel_title_audio
    MediaPanelType.IMAGE -> R.string.media_panel_title_image
}

private fun offlineRes(o: MediaOffline): Int = when (o) {
    MediaOffline.NOT_FOUND -> R.string.media_panel_offline_not_found
    MediaOffline.ACCESS_REQUIRED -> R.string.media_panel_offline_access
    MediaOffline.DIFFERENT_FILE -> R.string.media_panel_offline_different
}
