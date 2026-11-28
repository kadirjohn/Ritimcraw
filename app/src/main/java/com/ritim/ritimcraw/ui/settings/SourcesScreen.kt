package com.ritim.ritimcraw.ui.settings

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.SourceKind2
import com.ritim.ritimcraw.data.SourceRecord
import com.ritim.ritimcraw.data.SourceStatus
import com.ritim.ritimcraw.ui.components.readableWidth
import kotlinx.coroutines.launch

/**
 * The saved sources screen (brief 04 storage, A1-A4): the list of
 * remembered import folders — a plain, calm screen in the app's browse
 * voice. One row per saved source: the editable name (a rename dialog,
 * the folder-browser's import-name dialog shape), the type chip
 * (Cihaz/Harici), the live status line (Bağlı / Bağlı değil / İzin
 * yok), and the row's own actions. The LAST-USED source floats to the
 * top (A3) — [SourceListOrder.reorder] keeps the move pure and
 * JVM-tested.
 *
 * The screen owns NO launchers and NO probes: AppNav owns the SAF
 * tree picker (add + re-select ride one launcher, the same grant
 * handling), the health pass, and the stores — this screen only
 * renders the records + statuses it is handed and forwards the taps.
 * That keeps every rule (dedupe, rebind, release-guard) at the caller,
 * where the ContentResolver lives, and this file device-gated (no JVM
 * tests; the pure rules it rides — [SourceListOrder], [SourceHealth] —
 * are JVM-tested).
 *
 * Rows are tappable (open the source's folder browser — A3's "tek
 * dokunuşla girer") with the status line doubling as the row's honest
 * support text; 48dp targets throughout (IconButtons and the row's own
 * minimum height); every icon button carries a contentDescription (the
 * StaticA11yAudit contract).
 */
@Composable
fun SourcesScreen(
    sources: List<SourceRecord>,
    statuses: Map<String, SourceStatus>,
    lastUsedUri: String?,
    onOpen: (uri: String) -> Unit,
    onAdd: () -> Unit,
    onRename: (uri: String, name: String) -> Unit,
    onRemove: (uri: String) -> Unit,
    onReselect: (uri: String) -> Unit,
    onRescan: () -> Unit,
    // Multi-source scan (A3): opens the folder browser over EVERY
    // connected source at once — the caller routes it (AppNav builds
    // the connected uri list and hands it to the Library route).
    onScanAll: () -> Unit = {},
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val rescannedText = stringResource(R.string.sources_rescanned)

    // The rename dialog's target + draft (the folder browser's
    // import-name dialog shape): the record, not just the uri, so the
    // field pre-fills with the row's own name.
    var renameTarget by remember { mutableStateOf<SourceRecord?>(null) }
    var renameDraft by remember { mutableStateOf("") }
    // The remove confirm's target (the library delete-dialog shape).
    var removeTarget by remember { mutableStateOf<SourceRecord?>(null) }

    val ordered = SourceListOrder.reorder(sources, lastUsedUri)

    Scaffold(
        modifier = modifier.fillMaxSize(),
        // The app shell's Scaffold already applies the status-bar inset
        // (the LibraryScreen E4 chain); this Scaffold serves only the
        // list + snackbar.
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbarHostState) { data -> Snackbar(data) } },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .readableWidth(),
        ) {
            // The takeover header (the FolderImportBrowser header shape):
            // back + the title, top-aligned at the ScreenHeader rhythm.
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp, bottom = 8.dp),
                verticalAlignment = Alignment.Top,
            ) {
                IconButton(onClick = onBack) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.library_folder_browser_back),
                    )
                }
                Text(
                    text = stringResource(R.string.sources_title),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier
                        .weight(1f)
                        .padding(top = 12.dp),
                )
                IconButton(onClick = onRescan) {
                    Icon(
                        painter = painterResource(R.drawable.ic_restart_alt),
                        contentDescription = stringResource(R.string.sources_rescan),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (ordered.isEmpty()) {
                Text(
                    text = stringResource(R.string.sources_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 32.dp, vertical = 24.dp),
                )
            } else {
                ordered.forEachIndexed { index, source ->
                    SourceRow(
                        source = source,
                        status = statuses[source.uri],
                        onOpen = { onOpen(source.uri) },
                        onRename = {
                            renameTarget = source
                            renameDraft = source.name
                        },
                        onRemove = { removeTarget = source },
                        onReselect = { onReselect(source.uri) },
                        modifier = Modifier.padding(
                            start = 16.dp,
                            end = 16.dp,
                            top = if (index == 0) 4.dp else 2.dp,
                            bottom = 2.dp,
                        ),
                    )
                }
                // Multi-source scan (A3): one action under the rows —
                // every connected source's folder in a single browser
                // pass. The hint carries what it does (the plain look
                // the owner prefers: a TextButton, no border, no icon).
                val hasConnected = ordered.any { statuses[it.uri] == SourceStatus.CONNECTED }
                if (hasConnected) {
                    TextButton(
                        onClick = onScanAll,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, top = 8.dp),
                    ) {
                        Text(stringResource(R.string.sources_scan_all))
                    }
                    Text(
                        text = stringResource(R.string.sources_multi_scan_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(
                            start = 16.dp, end = 16.dp, top = 2.dp,
                        ),
                    )
                }
            }
            // Add source (A2): the row-shaped action at the list's end —
            // the same visual weight as a source row, so the affordance
            // reads as "one more of these".
            TextButton(
                onClick = onAdd,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
            ) {
                Text(stringResource(R.string.sources_add))
            }
        }
    }

    // The rename dialog (A1: "ad (düzenlenebilir)").
    val target = renameTarget
    if (target != null) {
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text(stringResource(R.string.sources_rename)) },
            text = {
                OutlinedTextField(
                    value = renameDraft,
                    onValueChange = { renameDraft = it },
                    label = { Text(stringResource(R.string.sources_name_label)) },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        renameTarget = null
                        onRename(target.uri, renameDraft)
                    },
                ) {
                    Text(stringResource(R.string.sources_name_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) {
                    Text(stringResource(R.string.sources_name_cancel))
                }
            },
        )
    }

    // The remove confirm (the library delete-dialog shape).
    val removing = removeTarget
    if (removing != null) {
        AlertDialog(
            onDismissRequest = { removeTarget = null },
            title = { Text(stringResource(R.string.sources_remove_confirm_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.sources_remove_confirm_body,
                        removing.displayOrUri,
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        removeTarget = null
                        onRemove(removing.uri)
                        // The re-scan rides the removal: the list's
                        // statuses refresh with the row gone (the caller's
                        // own pass is the truth; this toast is the receipt).
                        scope.launch { snackbarHostState.showSnackbar(rescannedText) }
                    },
                ) {
                    Text(stringResource(R.string.sources_remove))
                }
            },
            dismissButton = {
                TextButton(onClick = { removeTarget = null }) {
                    Text(stringResource(R.string.sources_name_cancel))
                }
            },
        )
    }
}

/**
 * One saved source's row (A1/A4): the name + type chip line, the status
 * line with its state-dependent hint, and the row's actions. The whole
 * row OPENS the source (A3) when it is connected; a NO_PERMISSION row
 * offers the re-select action instead (B2) — both stay non-crashing,
 * the honest state carries the recovery.
 */
@Composable
private fun SourceRow(
    source: SourceRecord,
    status: SourceStatus?,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onRemove: () -> Unit,
    onReselect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val statusText = when (status) {
        SourceStatus.CONNECTED -> stringResource(R.string.sources_status_connected)
        SourceStatus.NOT_CONNECTED -> stringResource(R.string.sources_status_not_connected)
        SourceStatus.NO_PERMISSION -> stringResource(R.string.sources_status_no_permission)
        null -> stringResource(R.string.sources_status_connected)
    }
    val hintText = when (status) {
        SourceStatus.NOT_CONNECTED -> stringResource(R.string.sources_status_not_connected_hint)
        SourceStatus.NO_PERMISSION -> stringResource(R.string.sources_status_no_permission_hint)
        else -> null
    }
    val kindText = when (source.kind) {
        SourceKind2.DEVICE ->
            stringResource(R.string.sources_kind_device)
        SourceKind2.EXTERNAL ->
            stringResource(R.string.sources_kind_external)
    }
    val openDescription = stringResource(R.string.sources_open)
    Column(
        modifier
            .fillMaxWidth()
            .clickable(
                onClickLabel = openDescription,
                onClick = onOpen,
            ),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = source.displayOrUri,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = kindText,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = if (hintText != null) "$statusText · $hintText" else statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (status == SourceStatus.CONNECTED || status == null) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                )
            }
            // The row's trailing actions: re-select only where it is the
            // recovery (NO_PERMISSION), rename + remove always (48dp
            // IconButtons, each with its own contentDescription).
            if (status == SourceStatus.NO_PERMISSION) {
                IconButton(onClick = onReselect) {
                    Icon(
                        Icons.Filled.Refresh,
                        contentDescription = stringResource(R.string.sources_reselect),
                    )
                }
            }
            IconButton(onClick = onRename) {
                Icon(
                    androidx.compose.ui.res.painterResource(R.drawable.ic_edit),
                    contentDescription = stringResource(R.string.sources_rename),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onRemove) {
                Icon(
                    androidx.compose.ui.res.painterResource(R.drawable.ic_delete),
                    contentDescription = stringResource(R.string.sources_remove),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
