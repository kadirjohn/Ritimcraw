package com.ritim.ritimcraw.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.project2.ProjectNotice

/**
 * WP 1.3 (R1.10): the short, visible notice over the timeline when a save
 * was refused (read-only project), failed, or went to a conflict copy. The
 * read-only one comes back on the next refused save after a dismiss.
 */
@Composable
internal fun ProjectNoticeBanner(notice: ProjectNotice?, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    if (notice == null) return
    val text = when (notice) {
        ProjectNotice.ReadOnlyNewer -> stringResource(R.string.project_notice_read_only_newer)
        ProjectNotice.ReadOnlyUnreadable -> stringResource(R.string.project_notice_read_only_unreadable)
        ProjectNotice.SaveFailed -> stringResource(R.string.project_notice_save_failed)
        is ProjectNotice.ConflictCopy -> stringResource(R.string.project_notice_conflict_copy, notice.copyName)
    }
    Surface(
        modifier = modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 4.dp,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 16.dp, end = 4.dp)) {
            Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f).padding(vertical = 12.dp))
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.project_notice_dismiss)) }
        }
    }
}
