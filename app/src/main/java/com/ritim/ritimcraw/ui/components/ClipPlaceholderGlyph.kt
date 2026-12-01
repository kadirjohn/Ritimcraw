package com.ritim.ritimcraw.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

/**
 * TL-I1 · the ONE consistent "no preview yet" tile body: the
 * surfaceVariant plate with the video glyph centered (the folder
 * browser's own placeholder-while-loading shape). Static by design — no
 * shimmer, no animation: a thumbnail still being developed (a fresh
 * import) reads as the same quiet tile in the Library rows, the grid
 * cells and the share dialogs, and the finished PNG simply replaces it.
 * Decorative: the owning row/cell already carries the clip's label.
 */
@Composable
fun ClipPlaceholderGlyph(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Filled.PlayArrow,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
