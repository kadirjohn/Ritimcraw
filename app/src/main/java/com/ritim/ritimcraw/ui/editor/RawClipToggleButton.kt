package com.ritim.ritimcraw.ui.editor

import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.ritim.ritimcraw.R

/**
 * THE RAW SENSOR CLIPPING TOGGLE (P2, owner feature draft §3): the
 * sensor-domain clip map's corner switch — a peer of the zebra toggle
 * (its display-domain sibling) in the preview's scrimmed corner group.
 * Same control language as every preview corner control (DESIGN.md): a
 * stock M3 IconButton (the 48dp touch target) with the vendored
 * Bayer-cell glyph, wrapped in the translucent surfaceContainerLowest
 * scrim at the theme's small shape so the glyph reads over any footage
 * — including the BLOWN footage the map exists to diagnose (the
 * zebra toggle's own owner finding 2026-11-11).
 *
 * [on] is the screen's saveable flag (off by default — a
 * preview-affecting analysis tool is opt-in, the zebra/scope rule);
 * the description names show/hide like the zebra's.
 */
@Composable
fun RawClipToggleButton(
    on: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val description = stringResource(
        if (on) R.string.editor_raw_clip_hide else R.string.editor_raw_clip_show
    )
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.6f),
        shape = MaterialTheme.shapes.small,
        modifier = modifier,
    ) {
        IconButton(
            onClick = onToggle,
            modifier = Modifier.semantics { contentDescription = description },
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_raw_clip),
                contentDescription = null,
            )
        }
    }
}
