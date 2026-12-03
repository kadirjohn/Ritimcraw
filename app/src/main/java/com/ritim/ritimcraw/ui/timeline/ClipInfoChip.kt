package com.ritim.ritimcraw.ui.timeline

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.ui.editor.ExportSheetState
import com.ritim.ritimcraw.ui.theme.Tnum
import java.util.Locale

/**
 * TL-P1: the selected clip's one-line info chip text — the SOURCE's
 * resolution, frame rate and length, "1920×1080 · 24 fps · 0:12". Only
 * KNOWN fields appear (an unknown one is dropped, never guessed or
 * spelled "unknown"); nothing known = null = no chip. Pure, JVM-tested.
 */
object ClipInfoChip {

    fun text(width: Int?, height: Int?, fps: Double?, durationUs: Long?): String? {
        val parts = buildList {
            if (width != null && height != null && width > 0 && height > 0) {
                add(TimelineSettingsModel.sizeText(width, height))
            }
            if (fps != null && fps > 0.0) add(ExportSheetState.fpsText(fps) + " fps")
            if (durationUs != null && durationUs > 0L) add(duration(durationUs))
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    /** m:ss (h:mm:ss from an hour); under a second shows tenths, never a false 0:00. */
    fun duration(us: Long): String {
        if (us < 1_000_000L) return String.format(Locale.ROOT, "%.1f s", us / 1_000_000.0)
        val total = (us + 500_000L) / 1_000_000L
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) {
            String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.ROOT, "%d:%02d", m, s)
        }
    }

    /** "1920x1080" (the metadata record's resolution field) -> width to height; null if unparseable. */
    fun parseResolution(value: String?): Pair<Int, Int>? {
        val parts = value?.split('x', 'X', '×') ?: return null
        if (parts.size != 2) return null
        val w = parts[0].trim().toIntOrNull() ?: return null
        val h = parts[1].trim().toIntOrNull() ?: return null
        return if (w > 0 && h > 0) w to h else null
    }
}

/**
 * The chip itself: one dim, centred line above the toolbar. Not interactive
 * (the rotate/flip tools of a later milestone will hang off it); the whole
 * text is one accessible name.
 */
@Composable
internal fun ClipInfoChipRow(text: String, modifier: Modifier = Modifier) {
    val description = stringResource(R.string.timeline_clip_info, text)
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium.merge(Tnum),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .semantics { contentDescription = description },
    )
}

/**
 * WP 4.4: whether the selected clip's chip recommends a proxy for reverse preview — a REVERSED
 * clip on a compressed (ENCODED) source whose reverse walk cannot keep real time with the preview
 * ring ([com.ritim.ritimcraw.export.ReverseStrategy.previewSmooth]), and no proxy is already
 * queued, building or ready. MCRAW / DNG sources are random access (never recommended). Pure.
 */
object ReverseProxyHint {
    fun show(
        kind: com.ritim.ritimcraw.data.SourceKind?,
        reversed: Boolean,
        width: Int?,
        height: Int?,
        fps: Double?,
        proxy: com.ritim.ritimcraw.proxy.ProxyStatus,
    ): Boolean {
        if (!reversed || kind != com.ritim.ritimcraw.data.SourceKind.ENCODED) return false
        if (proxy != com.ritim.ritimcraw.proxy.ProxyStatus.None && proxy != com.ritim.ritimcraw.proxy.ProxyStatus.Failed) return false
        if (width == null || height == null || fps == null) return false
        return !com.ritim.ritimcraw.export.ReverseStrategy.previewSmooth(width, height, fps)
    }
}

/** The hint line under the info chip, with the shortcut into the existing proxy build ([onCreate] null = text only). */
@Composable
internal fun ReverseProxyHintRow(onCreate: (() -> Unit)?, modifier: Modifier = Modifier) {
    androidx.compose.foundation.layout.Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
    ) {
        Text(
            text = stringResource(R.string.timeline_reverse_proxy_hint),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (onCreate != null) {
            androidx.compose.material3.TextButton(onClick = onCreate) {
                Text(stringResource(R.string.proxy_action_create))
            }
        }
    }
}
