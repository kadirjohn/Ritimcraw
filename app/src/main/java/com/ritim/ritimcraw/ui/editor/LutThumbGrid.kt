package com.ritim.ritimcraw.ui.editor

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R

/**
 * F-05 (the feature report's "LUT tarayıcısında canlı küçük resim ızgarası"): the live thumbnail grid
 * for the LUT picker — the KLIPP LAYOUT SHAPE (the sibling app's own LookPanel, verified read-only:
 * Panels.kt's PresetTile is an 84dp picture box, a 2dp selection ring, the preset name centered under
 * it, in a LazyVerticalGrid of adaptive cells), rebuilt on THIS app's own rules: stock Material 3
 * color roles (the primary ring, never Klipp's hardcoded white — the DESIGN.md neutral-editor rule),
 * [LutThumbPlanner]'s pure decisions (tile order, columns, the cache key), and the same
 * stateless-callback contract as the radio rows it sits beside.
 *
 * WHAT THE USER SEES: None first (the LUT-less frame — the stage-24 bypass picture), then one tile
 * per library cube in library order. Each picture is the CURRENT frame developed through THAT cube by
 * the engine ([LutThumbPlanner.tileGrade] is exactly what tapping the row would apply); the screen
 * renders them off the UI thread and feeds the pixels through [thumbs]. A tile with no pixels yet
 * shows the still CircularProgressIndicator over the placeholder chrome (the cube export section's
 * own busy shape) — never a fabricated image, never a black hole.
 *
 * SELECTION: the whole tile is one selectable control (48dp+ — the 84dp box is its own target), the
 * ring marks the chosen cube, and the caption carries the name; the picture itself is decorative
 * (contentDescription = null — the tile's `selectable` semantics carry the name, the library row's
 * own a11y convention).
 *
 * THE CAPTION COLUMN carries the cube's name and its input->output summary
 * ([LutInterpPresets.summaryOf] — the technical color-science names, never localized); the name is
 * the user's own data (the RenameClipDialog rule) and stays verbatim.
 */
@Composable
internal fun LutThumbGrid(
    tiles: List<LutThumbPlanner.Tile>,
    thumbs: Map<String?, LutThumbPixels>,
    selectedLutId: String?,
    enabledFor: (lutId: String?) -> Boolean,
    onSelect: (lutId: String?) -> Unit,
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(LutThumbPlanner.columns(landscape = false)),
        modifier = Modifier
            .fillMaxWidth()
            // The grid replaces the radio rows' scroll debt with a fixed
        // viewport: 3 rows of 84dp + gaps cover a 6-cube library without
        // scrolling; taller libraries scroll INSIDE the grid (the sheet's
        // own body scrolls under it either way).
        .heightIn(max = 320.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(tiles.size) { i ->
            val tile = tiles[i]
            LutThumbTile(
                name = tile.name,
                summary = null,
                picture = thumbs[tile.lutId],
                selected = tile.lutId == selectedLutId,
                enabled = enabledFor(tile.lutId),
                onClick = { onSelect(tile.lutId) },
            )
        }
    }
}

/** One rendered tile's pixels (the screen's publish type): packed ARGB, ready for the Image. */
class LutThumbPixels(val argb: IntArray, val width: Int, val height: Int) {
    /** The Compose bitmap, built once per pixels instance (the remember key). */
    fun asBitmap() = Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888).asImageBitmap()
}

@Composable
private fun LutThumbTile(
    name: String,
    summary: String?,
    picture: LutThumbPixels?,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val label = name.ifEmpty { stringResource(R.string.node_lut_none) }
    Column(
        Modifier
            .fillMaxWidth()
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(84.dp)
                .then(
                    if (selected) {
                        Modifier.border(
                            2.dp,
                            MaterialTheme.colorScheme.primary,
                            RoundedCornerShape(12.dp),
                        )
                    } else {
                        Modifier
                    },
                )
                .padding(4.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
            if (picture != null) {
                Image(
                    bitmap = remember(picture) { picture.asBitmap() },
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                CircularProgressIndicator(
                    Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                )
            }
        }
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = if (enabled) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp),
        )
        if (summary != null) {
            Text(
                summary,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
