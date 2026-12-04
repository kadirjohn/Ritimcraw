package com.ritim.ritimcraw.ui.timeline

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.components.RitimSheetSize

/** WP 1.6: diagonal stripes over an offline clip block (drawn in the block's slice). */
internal fun DrawScope.drawOfflineHatch(color: Color, stepPx: Float, strokePx: Float, phasePx: Float) {
    val h = size.height
    // Phase-locked to the clip (not the slice) so stripes do not crawl while scrolling.
    var x = -h - (phasePx % stepPx)
    while (x < size.width) {
        drawLine(color, Offset(x, h), Offset(x + h, 0f), strokeWidth = strokePx)
        x += stepPx
    }
}

/** The small marker at the start of an offline / unreachable clip's label. */
@Composable
internal fun ClipOfflineIcon(look: ClipOffline, tint: Color, modifier: Modifier = Modifier) {
    Icon(
        imageVector = if (look == ClipOffline.OFFLINE) Icons.Outlined.Warning else Icons.Outlined.Info,
        contentDescription = stringResource(
            if (look == ClipOffline.OFFLINE) R.string.timeline_clip_offline else R.string.timeline_clip_unreachable,
        ),
        tint = tint,
        modifier = modifier.size(14.dp),
    )
}

/** The preview over an offline clip: black + text (the export renders this span black too). */
@Composable
internal fun OfflinePreviewCard(look: ClipOffline, modifier: Modifier = Modifier) {
    if (look == ClipOffline.OFFLINE) {
        Box(modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Warning, contentDescription = null, tint = Color.White.copy(alpha = 0.85f))
                Spacer(Modifier.width(8.dp))
                Text(
                    stringResource(R.string.timeline_media_offline_card),
                    style = MaterialTheme.typography.titleSmall,
                    color = Color.White,
                )
            }
        }
    } else {
        // Soft: the frame (if any) stays; a small chip at the bottom.
        Box(modifier.fillMaxSize().padding(8.dp), contentAlignment = Alignment.BottomCenter) {
            Text(
                stringResource(R.string.timeline_media_unreachable),
                style = MaterialTheme.typography.labelMedium,
                color = Color.White,
                modifier = Modifier
                    .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }
}

/**
 * The strip under the top bar: "N medya eksik — Bul" (opens the relink sheet)
 * and, when the open's read report quarantined rows, "Bazı öğeler okunamadı —
 * korundu" with a details sheet. Each line can be dismissed for this screen.
 */
@Composable
internal fun TimelineMediaBanners(
    missingCount: Int,
    onFind: (() -> Unit)?,
    onDismissMissing: () -> Unit,
    readIssues: List<String>,
    onReadDetails: () -> Unit,
    onDismissRead: () -> Unit,
) {
    if (missingCount <= 0 && readIssues.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (missingCount > 0) {
            BannerRow(
                icon = { Icon(Icons.Outlined.Warning, contentDescription = null, modifier = Modifier.size(18.dp)) },
                text = stringResource(R.string.timeline_media_missing_banner, missingCount),
                container = MaterialTheme.colorScheme.errorContainer,
                content = MaterialTheme.colorScheme.onErrorContainer,
                action = onFind?.let { it to stringResource(R.string.timeline_media_find) },
                onDismiss = onDismissMissing,
            )
        }
        if (readIssues.isNotEmpty()) {
            BannerRow(
                icon = { Icon(Icons.Outlined.Info, contentDescription = null, modifier = Modifier.size(18.dp)) },
                text = stringResource(R.string.timeline_read_issues),
                container = MaterialTheme.colorScheme.secondaryContainer,
                content = MaterialTheme.colorScheme.onSecondaryContainer,
                action = onReadDetails to stringResource(R.string.timeline_read_issues_details),
                onDismiss = onDismissRead,
            )
        }
    }
}

@Composable
private fun BannerRow(
    icon: @Composable () -> Unit,
    text: String,
    container: Color,
    content: Color,
    action: Pair<() -> Unit, String>?,
    onDismiss: () -> Unit,
) {
    Surface(color = container, contentColor = content, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 12.dp, end = 4.dp)) {
            icon()
            Spacer(Modifier.width(8.dp))
            Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f).padding(vertical = 8.dp))
            action?.let { (onClick, label) -> TextButton(onClick = onClick) { Text(label) } }
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.project_notice_dismiss)) }
        }
    }
}

/** The read report's quarantined rows (human reasons), read-only. */
@Composable
internal fun ReadIssuesSheet(reasons: List<String>, onDismiss: () -> Unit) {
    RitimSheet(
        title = stringResource(R.string.timeline_read_issues_title),
        onDismiss = onDismiss,
        size = RitimSheetSize.Compact,
    ) {
        Text(
            stringResource(R.string.timeline_read_issues_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.size(8.dp))
        reasons.take(MaxListedRows).forEach { r ->
            Text(stringResource(R.string.timeline_list_item, r), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 2.dp))
        }
        if (reasons.size > MaxListedRows) Text(stringResource(R.string.timeline_list_more, reasons.size - MaxListedRows), style = MaterialTheme.typography.bodySmall)
    }
}

/** Before export: the missing sources, then Export anyway (black) / Find / Cancel. */
@Composable
internal fun ExportMissingSheet(
    names: List<String>,
    onExportAnyway: () -> Unit,
    onFind: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    RitimSheet(
        title = stringResource(R.string.timeline_export_missing_title),
        onDismiss = onDismiss,
        size = RitimSheetSize.Compact,
        footer = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.timeline_export_missing_cancel)) }
            Spacer(Modifier.weight(1f))
            onFind?.let { TextButton(onClick = it) { Text(stringResource(R.string.timeline_media_find)) } }
            TextButton(onClick = onExportAnyway) { Text(stringResource(R.string.timeline_export_missing_anyway)) }
        },
    ) {
        Text(stringResource(R.string.timeline_export_missing_body), style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.size(8.dp))
        names.take(MaxListedRows).forEach { n ->
            Text(
                stringResource(R.string.timeline_list_item, n),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Start,
                modifier = Modifier.padding(vertical = 2.dp),
            )
        }
        if (names.size > MaxListedRows) Text(stringResource(R.string.timeline_list_more, names.size - MaxListedRows), style = MaterialTheme.typography.bodySmall)
    }
}

private const val MaxListedRows = 12
