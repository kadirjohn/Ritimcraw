package com.ritim.ritimcraw.ui.projects

import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarDuration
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.project2.ArchiveFormat
import com.ritim.ritimcraw.data.project2.ArchiveImportReport
import com.ritim.ritimcraw.data.project2.ArchiveProblem
import com.ritim.ritimcraw.data.project2.MediaLine
import com.ritim.ritimcraw.data.project2.ProjectError
import com.ritim.ritimcraw.data.project2.ProjectPill
import com.ritim.ritimcraw.data.project2.ProjectSummary
import com.ritim.ritimcraw.data.project2.ProjectsRules
import com.ritim.ritimcraw.data.project2.TimelineProjectBinding
import com.ritim.ritimcraw.ui.components.FileListRow
import com.ritim.ritimcraw.ui.components.FormatBadge
import com.ritim.ritimcraw.ui.components.FormatBadgeStyle
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.components.RitimSheetSize
import com.ritim.ritimcraw.ui.components.ScreenHeader
import com.ritim.ritimcraw.util.Format
import kotlinx.coroutines.launch

/**
 * Projects screen (WP 1.5, docs/PROJECTS_SCREEN.md): the real project list
 * — poster, name, last change, length, media/read-only status — with "New
 * project" (the WP 2.4 create sheet, docs/CREATE_PROJECT.md; opens the
 * timeline on the new id), a per-row menu
 * (rename / duplicate / delete with Undo) and the designed empty state.
 *
 * Thin on purpose: every decision (rows, badges, numbering, actions, undo)
 * lives in [ProjectsPresenter] / `ProjectsRules` and is host-tested. Visual
 * layout is NOT verified on a device yet (no device in the night pass).
 *
 * [onOpenProject]: open the timeline on that project id; null = the id-less
 * path (only the not-yet-migrated legacy timeline row uses it).
 */
@Composable
internal fun ProjectsScreen(
    binding: TimelineProjectBinding,
    thumbnailPathFor: (String) -> String?,
    snackbar: SnackbarHostState,
    createHost: CreateProjectHost,
    onOpenProject: (String?) -> Unit,
    modifier: Modifier = Modifier,
    // WP 2.6: the relink sheet's device side + Library names; null = no "Eksik medyayı bul".
    relinkIo: com.ritim.ritimcraw.data.project2.RelinkIo? = null,
    sourceName: (String) -> String? = { null },
    // WP 7.1: `.ritimproj` export/import; null = no archive actions.
    archiveHost: ProjectArchiveHost? = null,
) {
    val presenter = remember(binding) { ProjectsPresenter(binding, binding.scope, archiveHost) }
    DisposableEffect(presenter) {
        presenter.refresh()
        onDispose { presenter.close() }
    }
    val state by presenter.state.collectAsState()
    val uiScope = rememberCoroutineScope()
    val context = LocalContext.current
    val copyTemplate: (String) -> String = { name -> context.getString(R.string.projects_copy_name, name) }
    val defaultName = stringResource(R.string.projects_default_name)

    // Menu / rename targets by id (saveable: rotation keeps the sheet open).
    var menuFor by rememberSaveable { mutableStateOf<String?>(null) }
    var renameFor by rememberSaveable { mutableStateOf<String?>(null) }
    // WP 2.6: the project whose missing media the relink sheet is finding.
    var relinkFor by rememberSaveable { mutableStateOf<String?>(null) }
    // WP 2.4: the create sheet is open while this holds its proposed name.
    var createProposed by rememberSaveable { mutableStateOf<String?>(null) }
    val openCreate = { createProposed = presenter.proposedName(defaultName) }
    // WP 7.1: the row whose archive the CreateDocument picker is saving.
    var exportFor by rememberSaveable { mutableStateOf<String?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(ArchiveFormat.MIME),
    ) { uri ->
        val row = exportFor?.let { k -> state.rows.firstOrNull { it.key == k } as? ProjectRow.Project }
        exportFor = null
        if (uri != null && row != null) presenter.exportArchive(row, uri.toString())
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) presenter.importArchive(uri.toString())
    }
    // .ritimproj has no registered MIME type: providers report zip or octet-stream; the reader validates.
    val openImport = { importLauncher.launch(arrayOf("*/*")) }

    LaunchedEffect(presenter) {
        presenter.events.collect { e ->
            when (e) {
                is ProjectsEvent.Open -> {
                    createProposed = null
                    onOpenProject(e.projectId)
                }
                is ProjectsEvent.Deleted -> uiScope.launch {
                    val r = snackbar.showSnackbar(
                        context.getString(R.string.projects_deleted, e.name),
                        actionLabel = context.getString(R.string.projects_undo),
                        duration = SnackbarDuration.Long,
                    )
                    if (r == SnackbarResult.ActionPerformed) presenter.undoDelete(e.id)
                }
                is ProjectsEvent.Failed -> uiScope.launch {
                    snackbar.showSnackbar(context.getString(failedText(e.action)))
                }
                is ProjectsEvent.ArchiveExported -> uiScope.launch {
                    snackbar.showSnackbar(context.getString(R.string.projects_archive_exported, e.name))
                }
                is ProjectsEvent.ArchiveImported -> uiScope.launch {
                    snackbar.showSnackbar(archiveImportedText(context, e.report), duration = SnackbarDuration.Long)
                }
                is ProjectsEvent.ArchiveRefused -> uiScope.launch {
                    snackbar.showSnackbar(context.getString(archiveRefusedText(e.problem)), duration = SnackbarDuration.Long)
                }
            }
        }
    }

    // Canonical header call site (ScreenHeader's contract): the root Column
    // pads nothing; the body owns the 16dp gutter.
    Column(modifier.fillMaxSize()) {
        ScreenHeader(
            title = stringResource(R.string.projects_title),
            actions = if (state.rows.isNotEmpty() || presenter.archiveEnabled) {
                {
                    if (presenter.archiveEnabled) {
                        TextButton(
                            onClick = openImport,
                            enabled = !state.working,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text(stringResource(R.string.projects_archive_import)) }
                    }
                    if (state.rows.isNotEmpty()) {
                    // The screen's primary action (DESIGN.md: one filled-ish
                    // primary): tonal here, filled in the empty state.
                    FilledTonalButton(
                        onClick = openCreate,
                        enabled = !state.working,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Icon(com.ritim.ritimcraw.ui.components.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.projects_new))
                    }
                    }
                }
            } else {
                null
            },
        )
        when {
            state.phase == ListPhase.LOADING && state.rows.isEmpty() -> CenteredStatus {
                CircularProgressIndicator()
                Text(
                    stringResource(R.string.projects_loading),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 16.dp),
                )
            }
            state.phase == ListPhase.ERROR && state.rows.isEmpty() -> CenteredStatus {
                Text(stringResource(R.string.projects_error), style = MaterialTheme.typography.titleMedium)
                TextButton(
                    onClick = { presenter.refresh() },
                    modifier = Modifier.padding(top = 16.dp).heightIn(min = 48.dp),
                ) { Text(stringResource(R.string.projects_retry)) }
            }
            state.isEmpty -> CenteredStatus {
                Text(
                    stringResource(R.string.projects_empty_title),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    stringResource(R.string.projects_empty_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                Button(
                    onClick = openCreate,
                    enabled = !state.working,
                    modifier = Modifier.padding(top = 24.dp).heightIn(min = 48.dp),
                ) { Text(stringResource(R.string.projects_new)) }
            }
            else -> LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                items(state.rows, key = { it.key }) { row ->
                    ProjectListRow(
                        row = row,
                        thumbnailPathFor = thumbnailPathFor,
                        onOpen = { presenter.open(row) },
                        onMenu = { menuFor = row.key },
                    )
                }
            }
        }
    }

    val menuRow = menuFor?.let { k -> state.rows.firstOrNull { it.key == k } }
    if (menuFor != null && menuRow == null && state.phase == ListPhase.READY) menuFor = null
    if (menuRow != null) {
        ProjectMenuSheet(
            row = menuRow,
            archiveEnabled = presenter.archiveEnabled,
            onDismiss = { menuFor = null },
            onAction = { action, project ->
                menuFor = null
                when (action) {
                    RowAction.FIND_MEDIA -> relinkFor = project.id.value
                    RowAction.RENAME -> renameFor = project.id.value
                    RowAction.DUPLICATE -> presenter.duplicate(project.id, copyTemplate)
                    RowAction.EXPORT_ARCHIVE -> {
                        exportFor = project.id.value
                        exportLauncher.launch(presenter.archiveFileName(project.name))
                    }
                    RowAction.DELETE -> presenter.delete(project.id)
                }
            },
            onPathCopied = { uiScope.launch { snackbar.showSnackbar(context.getString(R.string.projects_path_copied)) } },
        )
    }
    createProposed?.let { proposed ->
        CreateProjectFlow(
            host = createHost,
            proposedName = proposed,
            working = state.working,
            // The sheet closes on the Open event (the project exists); a failed
            // write keeps it open with the input (snackbar: create failed).
            onCreate = { request -> presenter.create(request, defaultName) },
            onDismiss = { createProposed = null },
        )
    }
    val relinkRow = relinkFor?.let { k -> state.rows.firstOrNull { it.key == k } as? ProjectRow.Project }
    if (relinkRow != null && relinkIo != null) {
        val targets = remember(relinkRow.key) { presenter.relinkTargets(relinkRow, sourceName) }
        com.ritim.ritimcraw.ui.relink.RelinkSheet(
            targets = targets,
            io = relinkIo,
            onApplied = { out -> presenter.relinkApplied(relinkRow.summary.id, out) },
            onDismiss = { relinkFor = null },
        )
    } else if (relinkFor != null && state.phase == ListPhase.READY) {
        relinkFor = null
    }
    val renameRow = renameFor?.let { k -> state.rows.firstOrNull { it.key == k } as? ProjectRow.Project }
    if (renameFor != null && renameRow == null && state.phase == ListPhase.READY) renameFor = null
    if (renameRow != null) {
        RenameProjectSheet(
            initial = renameRow.summary.name,
            onDismiss = { renameFor = null },
            onSave = { name -> presenter.rename(renameRow.summary.id, name) },
            onSaved = { renameFor = null },
            onFailed = { uiScope.launch { snackbar.showSnackbar(context.getString(R.string.projects_rename_failed)) } },
        )
    }
}

private fun failedText(action: ProjectsAction): Int = when (action) {
    ProjectsAction.CREATE -> R.string.projects_create_failed
    ProjectsAction.DUPLICATE -> R.string.projects_duplicate_failed
    ProjectsAction.DELETE -> R.string.projects_delete_failed
    ProjectsAction.RESTORE -> R.string.projects_restore_failed
    ProjectsAction.EXPORT_ARCHIVE -> R.string.projects_archive_export_failed
    ProjectsAction.IMPORT_ARCHIVE -> R.string.projects_archive_import_failed
}

private fun archiveRefusedText(p: ArchiveProblem): Int = when (p) {
    ArchiveProblem.FUTURE_FORMAT, ArchiveProblem.FUTURE_SCHEMA -> R.string.projects_archive_refused_newer
    ArchiveProblem.UNSAFE_PATH, ArchiveProblem.DUPLICATE_ENTRY -> R.string.projects_archive_refused_unsafe
    ArchiveProblem.TOO_MANY_ENTRIES, ArchiveProblem.TOO_LARGE -> R.string.projects_archive_refused_large
    else -> R.string.projects_archive_refused_invalid
}

private fun archiveImportedText(context: android.content.Context, r: ArchiveImportReport): String {
    val parts = ArrayList<String>()
    parts += context.getString(R.string.projects_archive_imported, r.name)
    if (r.missingSources > 0) parts += context.resources.getQuantityString(R.plurals.projects_archive_missing_media, r.missingSources, r.missingSources)
    if (r.lutsMissing.isNotEmpty()) parts += context.resources.getQuantityString(R.plurals.projects_archive_missing_luts, r.lutsMissing.size, r.lutsMissing.size)
    if (r.filmPacksMissing.isNotEmpty()) {
        parts += context.getString(R.string.projects_archive_missing_film, r.filmPacksMissing.joinToString { it.packId })
    }
    return parts.joinToString(" · ")
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.CenteredStatus(
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .weight(1f)
            .padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        content = content,
    )
}

/**
 * One row: the shared thumbnail-first [FileListRow] (one focus unit — the
 * row's own click merges its texts for screen readers) plus a labelled ⋮
 * button (48dp, M3 IconButton). Long-press opens the same menu.
 */
@Composable
private fun ProjectListRow(
    row: ProjectRow,
    thumbnailPathFor: (String) -> String?,
    onOpen: () -> Unit,
    onMenu: () -> Unit,
) {
    val name = rowName(row)
    val menuLabel = stringResource(R.string.projects_more, name)
    val trailing: @Composable () -> Unit = {
        IconButton(onClick = onMenu) {
            Icon(Icons.Filled.MoreVert, contentDescription = menuLabel)
        }
    }
    when (row) {
        is ProjectRow.Project -> {
            val s = row.summary
            val pill = if (s.timelineUnreadable) ProjectPill.READ_ONLY else row.pill
            FileListRow(
                fileName = name,
                supportingLine = supportingLine(s),
                thumbnailPath = s.posterSourceId?.let(thumbnailPathFor),
                badge = pill?.let { FormatBadge(FormatBadgeStyle.NEUTRAL, pillText(it)) },
                statusContent = statusContent(row),
                onOpen = onOpen,
                onLongClick = onMenu,
                trailingContent = trailing,
            )
        }
        is ProjectRow.Broken -> FileListRow(
            fileName = name,
            supportingLine = relativeTime(row.modifiedAt),
            thumbnailPath = null,
            badge = FormatBadge(FormatBadgeStyle.NEUTRAL, pillText(row.pill)),
            // A broken project never opens: a tap shows the rescue info.
            onOpen = onMenu,
            onLongClick = onMenu,
            trailingContent = trailing,
        )
        ProjectRow.LegacyTimeline -> FileListRow(
            fileName = name,
            supportingLine = stringResource(R.string.projects_legacy_body),
            thumbnailPath = null,
            onOpen = onOpen,
        )
    }
}

@Composable
private fun rowName(row: ProjectRow): String = when (row) {
    is ProjectRow.Project -> row.summary.name
    is ProjectRow.Broken -> stringResource(R.string.projects_broken_name)
    ProjectRow.LegacyTimeline -> stringResource(R.string.projects_legacy_name)
}

@Composable
private fun pillText(p: ProjectPill): String = when (p) {
    ProjectPill.READ_ONLY -> stringResource(R.string.projects_pill_read_only)
    ProjectPill.CANNOT_OPEN -> stringResource(R.string.projects_pill_cannot_open)
}

@Composable
private fun statusContent(row: ProjectRow.Project): (@Composable () -> Unit)? {
    if (row.summary.timelineUnreadable) {
        val t = stringResource(R.string.projects_timeline_damaged)
        return { StatusText(t, error = true) }
    }
    return when (val m = row.mediaLine) {
        null -> null
        is MediaLine.Missing -> {
            val t = pluralStringResource(R.plurals.projects_row_media_missing, m.count, m.count)
            ({ StatusText(t, error = true) })
        }
        is MediaLine.Unavailable -> {
            val t = pluralStringResource(R.plurals.projects_row_media_unavailable, m.count, m.count)
            ({ StatusText(t, error = false) })
        }
    }
}

@Composable
private fun StatusText(text: String, error: Boolean) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** "5 min. ago · 1:23 · 30 fps" (length at the project's own rate; "Empty" for a blank timeline). */
@Composable
private fun supportingLine(s: ProjectSummary): String {
    val parts = ArrayList<String>(3)
    parts += relativeTime(s.modifiedAt)
    if (!s.timelineUnreadable) {
        parts += if (s.lengthMs <= 0L) stringResource(R.string.projects_row_empty) else Format.formatDuration(s.lengthMs * 1000L)
        parts += stringResource(R.string.projects_row_fps, ProjectsRules.fpsText(s.rate))
    }
    return parts.filter { it.isNotEmpty() }.joinToString(" · ")
}

@Composable
private fun relativeTime(at: Long): String {
    val now = System.currentTimeMillis()
    if (at <= 0L) return ""
    if (now - at in 0 until DateUtils.MINUTE_IN_MILLIS) return stringResource(R.string.projects_modified_just_now)
    return DateUtils.getRelativeTimeSpanString(
        at, now, DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE,
    ).toString()
}

/** The row menu: RitimSheet Compact action list (rename / duplicate / delete), or the read-only / rescue note. */
@Composable
private fun ProjectMenuSheet(
    row: ProjectRow,
    archiveEnabled: Boolean,
    onDismiss: () -> Unit,
    onAction: (RowAction, ProjectSummary) -> Unit,
    onPathCopied: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    RitimSheet(title = rowName(row), onDismiss = onDismiss, size = RitimSheetSize.Compact) {
        when (row) {
            is ProjectRow.Project -> {
                if (row.summary.readOnly) {
                    NoteText(stringResource(R.string.projects_read_only_note))
                }
                for (a in row.actions.filter { it != RowAction.EXPORT_ARCHIVE || archiveEnabled }) {
                    when (a) {
                        RowAction.FIND_MEDIA -> ActionRow(Icons.Filled.Search, stringResource(R.string.projects_action_find_media)) {
                            onAction(a, row.summary)
                        }
                        RowAction.RENAME -> ActionRow(Icons.Filled.Edit, stringResource(R.string.projects_action_rename)) {
                            onAction(a, row.summary)
                        }
                        RowAction.DUPLICATE -> ActionRow(com.ritim.ritimcraw.ui.components.Copy, stringResource(R.string.projects_action_duplicate)) {
                            onAction(a, row.summary)
                        }
                        RowAction.EXPORT_ARCHIVE -> ActionRow(Icons.Filled.Share, stringResource(R.string.projects_action_export_archive)) {
                            onAction(a, row.summary)
                        }
                        RowAction.DELETE -> ActionRow(com.ritim.ritimcraw.ui.components.Trash, stringResource(R.string.projects_action_delete)) {
                            onAction(a, row.summary)
                        }
                    }
                }
            }
            is ProjectRow.Broken -> {
                NoteText(stringResource(R.string.projects_broken_note))
                SelectionContainer {
                    Text(
                        row.projectFile,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
                ActionRow(com.ritim.ritimcraw.ui.components.Copy, stringResource(R.string.projects_copy_path)) {
                    clipboard.setText(AnnotatedString(row.projectFile))
                    onDismiss()
                    onPathCopied()
                }
            }
            ProjectRow.LegacyTimeline -> NoteText(stringResource(R.string.projects_legacy_body))
        }
    }
}

@Composable
private fun NoteText(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

/** A 56dp action row (icon + label); the label is the row's accessible name. */
@Composable
private fun ActionRow(icon: ImageVector, label: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

/** Rename inside a RitimSheet: dirty guard, inline [ProjectError.InvalidName] errors, Save / Cancel footer. */
@Composable
private fun RenameProjectSheet(
    initial: String,
    onDismiss: () -> Unit,
    onSave: suspend (String) -> RenameResult,
    onSaved: () -> Unit,
    onFailed: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(initial) }
    var error by remember { mutableStateOf<ProjectError.InvalidName.Reason?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val save: () -> Unit = {
        if (!saving) {
            saving = true
            scope.launch {
                when (val r = onSave(name)) {
                    RenameResult.Saved, RenameResult.Unchanged -> onSaved()
                    is RenameResult.Invalid -> error = r.reason
                    RenameResult.Failed -> {
                        onSaved()
                        onFailed()
                    }
                }
                saving = false
            }
        }
    }
    RitimSheet(
        title = stringResource(R.string.projects_rename_title),
        onDismiss = onDismiss,
        size = RitimSheetSize.Compact,
        dirty = name != initial,
        dismissEnabled = !saving,
        footer = {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onDismiss, enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.projects_rename_cancel))
            }
            TextButton(onClick = save, enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.projects_rename_save))
            }
        },
    ) {
        val errorText = when (error) {
            ProjectError.InvalidName.Reason.BLANK -> stringResource(R.string.projects_name_blank)
            ProjectError.InvalidName.Reason.TOO_LONG -> stringResource(R.string.projects_name_too_long)
            ProjectError.InvalidName.Reason.INVALID_CHARACTERS -> stringResource(R.string.projects_name_invalid)
            null -> null
        }
        Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            OutlinedTextField(
                value = name,
                onValueChange = {
                    name = it
                    error = null
                },
                label = { Text(stringResource(R.string.projects_rename_label)) },
                singleLine = true,
                isError = errorText != null,
                supportingText = errorText?.let { t -> { Text(t) } },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
