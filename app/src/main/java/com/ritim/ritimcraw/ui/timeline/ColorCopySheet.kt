package com.ritim.ritimcraw.ui.timeline

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.timeline.GradePasteScope
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.components.RitimSheetSize

/**
 * WP 5.6 (docs/COLOR_COPY_PASTE.md): the timeline's colour copy / paste sheet — opened
 * from the Edit toolbar's "Renk" tool and the Light panel header. Copy / paste / apply
 * to all video clips / paste specific nodes, plus the paste scopes (colour on; detail,
 * crop+stab, Frame and sound off by default). Every paste is ONE undo step.
 *
 * [nodeLabels] the copied grade's nodes (empty = no node list to pick from).
 */
@Composable
internal fun ColorCopySheet(
    canCopy: Boolean,
    canPaste: Boolean,
    allCount: Int,
    nodeLabels: List<String>,
    scopes: Set<GradePasteScope>,
    onScopes: (Set<GradePasteScope>) -> Unit,
    onCopy: () -> Unit,
    onPaste: () -> Unit,
    onPasteAll: () -> Unit,
    onPasteNodes: (List<Int>) -> Unit,
    onDismiss: () -> Unit,
) {
    var pickNodes by rememberSaveable { mutableStateOf(false) }
    var picked by rememberSaveable { mutableStateOf(listOf<Int>()) }
    RitimSheet(
        title = stringResource(R.string.color_copy_title),
        onDismiss = onDismiss,
        size = RitimSheetSize.Compact,
    ) {
        if (pickNodes && nodeLabels.isNotEmpty()) {
            nodeLabels.forEachIndexed { i, label ->
                CheckRow(label, checked = i in picked) { on -> picked = if (on) picked + i else picked - i }
            }
            ActionRow(
                stringResource(R.string.color_paste_nodes_action, picked.size),
                enabled = picked.isNotEmpty(),
            ) { onPasteNodes(picked.sorted()) }
            Spacer(Modifier.height(8.dp))
        } else {
            MainPage(canCopy, canPaste, allCount, nodeLabels, scopes, onScopes, onCopy, onPaste, onPasteAll) {
                picked = nodeLabels.indices.toList()
                pickNodes = true
            }
        }
    }
}

@Composable
private fun MainPage(
    canCopy: Boolean,
    canPaste: Boolean,
    allCount: Int,
    nodeLabels: List<String>,
    scopes: Set<GradePasteScope>,
    onScopes: (Set<GradePasteScope>) -> Unit,
    onCopy: () -> Unit,
    onPaste: () -> Unit,
    onPasteAll: () -> Unit,
    onPickNodes: () -> Unit,
) {
    androidx.compose.foundation.layout.Column {
        ActionRow(stringResource(R.string.color_copy), enabled = canCopy, onClick = onCopy)
        ActionRow(stringResource(R.string.color_paste), enabled = canPaste && canCopy, onClick = onPaste)
        ActionRow(stringResource(R.string.color_paste_all, allCount), enabled = canPaste && allCount > 1, onClick = onPasteAll)
        ActionRow(
            stringResource(R.string.color_paste_nodes),
            enabled = canPaste && canCopy && nodeLabels.isNotEmpty(),
            onClick = onPickNodes,
        )
        if (!canPaste) {
            Text(
                stringResource(R.string.color_clipboard_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
            )
        }
        Text(
            stringResource(R.string.color_scope_title),
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 4.dp),
        )
        GradePasteScope.entries.forEach { s ->
            CheckRow(stringResource(scopeLabel(s)), checked = s in scopes) { on ->
                onScopes(if (on) scopes + s else scopes - s)
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun ActionRow(text: String, enabled: Boolean, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 8.dp),
    ) {
        Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun CheckRow(text: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable { onChange(!checked) }
            .padding(horizontal = 12.dp),
    ) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

private fun scopeLabel(s: GradePasteScope): Int = when (s) {
    GradePasteScope.COLOR -> R.string.color_scope_color
    GradePasteScope.DETAIL -> R.string.color_scope_detail
    GradePasteScope.STAB -> R.string.color_scope_stab
    GradePasteScope.FRAME -> R.string.color_scope_frame
    GradePasteScope.AUDIO -> R.string.color_scope_audio
}
