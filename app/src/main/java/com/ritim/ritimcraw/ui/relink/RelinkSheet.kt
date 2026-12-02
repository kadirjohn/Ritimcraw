package com.ritim.ritimcraw.ui.relink

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.project2.MediaFingerprint
import com.ritim.ritimcraw.data.project2.RelinkConfidence
import com.ritim.ritimcraw.data.project2.RelinkIo
import com.ritim.ritimcraw.data.project2.RelinkModel
import com.ritim.ritimcraw.data.project2.RelinkOutcome
import com.ritim.ritimcraw.data.project2.RelinkRowState
import com.ritim.ritimcraw.data.project2.RelinkTarget
import com.ritim.ritimcraw.data.project2.SourceId
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.components.RitimSheetSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** How many candidates a row lists (best first); the rest are noise for a human. */
private const val MAX_CANDIDATES = 5

/**
 * WP 2.6 — the relink sheet (RitimSheet Tall), docs/RELINK.md. Thin: the
 * matching is [RelinkModel] / `RelinkMatcher`, the IO is [RelinkIo]. [onApplied]
 * gets the sources that now point at new files (ids unchanged) so the caller
 * can make its project manifest accept them.
 */
@Composable
internal fun RelinkSheet(
    targets: List<RelinkTarget>,
    io: RelinkIo,
    onApplied: (RelinkOutcome) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var model by remember(targets) { mutableStateOf(RelinkModel.Empty.copy(targets = targets)) }
    var indexed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failedIndex by remember { mutableStateOf(false) }
    var confirmDifferent by remember { mutableStateOf<Set<SourceId>?>(null) }

    fun runApply(different: Set<SourceId>, allow: Boolean) {
        val picks = model.picks
        busy = true
        scope.launch {
            val out = try {
                io.apply(picks, different, allow)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                RelinkOutcome(emptyMap(), failed = picks.keys.toList())
            }
            busy = false
            onApplied(out)
            toastOutcome(context, out)
            if (out.failed.isEmpty()) onDismiss()
        }
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        keepGrant(context, uri)
        busy = true
        failedIndex = false
        scope.launch {
            val candidates = try {
                io.index(uri.toString(), targets)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failedIndex = true
                null
            }
            if (candidates != null) {
                model = RelinkModel.suggest(targets, candidates)
                indexed = true
            }
            busy = false
        }
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = targets.singleOrNull() ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        keepGrant(context, uri)
        busy = true
        scope.launch {
            val fp = io.fingerprint(uri.toString())
            if (fp != null) {
                model = RelinkModel.manual(targets, target.sourceId, fp)
                indexed = true
            } else {
                failedIndex = true
            }
            busy = false
        }
    }

    RitimSheet(
        title = stringResource(R.string.relink_title),
        onDismiss = onDismiss,
        size = RitimSheetSize.Tall,
        dismissEnabled = !busy,
        footer = {
            Button(
                onClick = {
                    busy = true
                    scope.launch {
                        val diff = try {
                            io.differing(model.picks)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            emptySet()
                        }
                        busy = false
                        if (diff.isEmpty()) runApply(diff, allow = false) else confirmDifferent = diff
                    }
                },
                enabled = !busy && model.applyCount > 0,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.relink_apply, model.applyCount))
            }
        },
    ) {
        Text(
            pluralStringResource(R.plurals.relink_intro, targets.size, targets.size),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = { folderPicker.launch(null) },
                enabled = !busy,
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text(stringResource(R.string.relink_pick_folder)) }
            if (targets.size == 1) {
                OutlinedButton(
                    onClick = { filePicker.launch(arrayOf("*/*")) },
                    enabled = !busy,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(stringResource(R.string.relink_pick_file)) }
            }
        }
        if (busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp))
        }
        if (failedIndex) {
            Text(
                stringResource(R.string.relink_index_failed),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        for (t in targets) {
            HorizontalDivider(Modifier.padding(top = 8.dp))
            TargetBlock(t, model, indexed, enabled = !busy) { fp -> model = model.pick(t.sourceId, fp) }
        }
    }

    confirmDifferent?.let { diff ->
        AlertDialog(
            onDismissRequest = { confirmDifferent = null },
            title = { Text(stringResource(R.string.relink_different_title)) },
            text = { Text(pluralStringResource(R.plurals.relink_different_body, diff.size, diff.size)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDifferent = null
                    runApply(diff, allow = true)
                }) { Text(stringResource(R.string.relink_different_link_anyway)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    confirmDifferent = null
                    runApply(diff, allow = false)
                }) { Text(stringResource(R.string.relink_different_skip)) }
            },
        )
    }
}

/** One missing source: its name, what the index found, and its candidates as a radio list. */
@Composable
private fun TargetBlock(
    t: RelinkTarget,
    model: RelinkModel,
    indexed: Boolean,
    enabled: Boolean,
    onPick: (MediaFingerprint?) -> Unit,
) {
    val picked = model.picks[t.sourceId]
    val candidates = model.candidates(t.sourceId).take(MAX_CANDIDATES)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(t.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (indexed) {
            val (res, error) = when {
                picked != null && candidates.none { it.candidate.uri == picked.uri } -> R.string.relink_state_manual to false
                else -> when (model.state(t.sourceId)) {
                    RelinkRowState.AUTO -> R.string.relink_state_auto to false
                    RelinkRowState.CONFLICT -> R.string.relink_state_conflict to true
                    RelinkRowState.CHOOSE -> R.string.relink_state_choose to false
                    RelinkRowState.NONE -> R.string.relink_state_none to true
                }
            }
            Text(
                stringResource(res, picked?.displayName.orEmpty()),
                style = MaterialTheme.typography.bodySmall,
                color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    for (m in candidates) {
        val selected = picked?.uri == m.candidate.uri
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .selectable(
                    selected = selected,
                    enabled = enabled,
                    role = Role.RadioButton,
                    onClick = { onPick(if (selected) null else m.candidate) },
                )
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            RadioButton(selected = selected, onClick = null, enabled = enabled)
            Column(Modifier.weight(1f)) {
                Text(m.candidate.displayName, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    candidateFacts(LocalContext.current, m.candidate, m.confidence),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** "1.2 GB · 0:42 · Same content" — the facts a human compares. */
@Composable
private fun candidateFacts(context: Context, fp: MediaFingerprint, confidence: RelinkConfidence): String {
    val parts = ArrayList<String>(3)
    if (fp.sizeBytes >= 0) parts += Formatter.formatShortFileSize(context, fp.sizeBytes)
    if (fp.durationMs >= 0) parts += com.ritim.ritimcraw.util.Format.formatDuration(fp.durationMs * 1000L)
    parts += stringResource(
        when (confidence) {
            RelinkConfidence.CONFIRMED -> R.string.relink_confidence_confirmed
            RelinkConfidence.LIKELY -> R.string.relink_confidence_likely
            RelinkConfidence.POSSIBLE -> R.string.relink_confidence_possible
        },
    )
    return parts.joinToString(" · ")
}

private fun toastOutcome(context: Context, out: RelinkOutcome) {
    val res = context.resources
    val text = buildString {
        append(res.getQuantityString(R.plurals.relink_done, out.linked.size, out.linked.size))
        if (out.failed.isNotEmpty()) {
            append(" · ")
            append(res.getQuantityString(R.plurals.relink_failed, out.failed.size, out.failed.size))
        }
    }
    Toast.makeText(context, text, Toast.LENGTH_LONG).show()
}

/** A persistable read grant on the pick (the Library's rule: failure is non-fatal, the next probe reports it). */
private fun keepGrant(context: Context, uri: Uri) {
    try {
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    } catch (e: SecurityException) {
        // non-fatal
    }
}

/**
 * The media panel's relink seam (WP 2.6): the device IO plus the open
 * project's side — its manifest baseline for a source and the acceptance of
 * relinked fingerprints (`TimelineLease.baselineOf` / `acceptRelinked`).
 */
class RelinkPanelHost internal constructor(
    internal val io: RelinkIo,
    internal val baselineOf: (SourceId) -> MediaFingerprint?,
    internal val onApplied: (RelinkOutcome) -> Unit,
)
