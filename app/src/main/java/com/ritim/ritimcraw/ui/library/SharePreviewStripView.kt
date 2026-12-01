package com.ritim.ritimcraw.ui.library

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.ui.components.ClipPlaceholderGlyph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * TL-I1 · the share dialogs' preview tiles (owner request: "import
 * yaparken videoların thumbnail'i de görüntülenmeli"). Drawing only —
 * every decision (which URIs, how many, which files earn a preview)
 * lives in the pure [SharePreviewStrip]; the engine calls arrive as
 * lambdas from AppNav, so this file owns no IO policy.
 */

/** One tile: the decoded first frame (labelled) or the quiet placeholder glyph (decorative). */
@Composable
private fun PreviewSquare(
    size: Dp,
    shape: Shape,
    bitmap: Bitmap?,
    displayName: String?,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.size(size).clip(shape)) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = if (displayName != null) {
                    stringResource(R.string.share_preview_cd, displayName)
                } else {
                    stringResource(R.string.share_preview_cd_unnamed)
                },
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else {
            // Audit #4: the file is already NAMED (the metadata query
            // lands first) — a screen reader reads the name while the
            // frame is still loading, not nothing.
            val loadingLabel = if (displayName != null) {
                stringResource(R.string.share_preview_cd, displayName)
            } else {
                null
            }
            ClipPlaceholderGlyph(
                modifier = if (loadingLabel != null) {
                    Modifier.semantics { contentDescription = loadingLabel }
                } else {
                    Modifier
                },
            )
        }
    }
}

/** Decodes a persisted preview PNG off the UI thread; null on any failure. */
private suspend fun decodePreview(path: String?): Bitmap? {
    if (path == null) return null
    return withContext(Dispatchers.IO) {
        try {
            BitmapFactory.decodeFile(path)
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * The single-clip dialog's tile: the IMPORTED source's id-keyed
 * thumbnail PNG. The path is re-read whenever [revision] moves (the
 * AppNav thumbnail revision bumps after every generation pass), so a
 * dialog that opens a beat before the async thumbnail lands swaps from
 * the placeholder to the frame in place.
 */
@Composable
fun SharedClipPreview(
    sourceId: String,
    displayName: String,
    revision: Int,
    thumbnailPathFor: (id: String) -> String?,
    modifier: Modifier = Modifier,
) {
    val bitmap by produceState<Bitmap?>(initialValue = null, sourceId, revision) {
        value = decodePreview(withContext(Dispatchers.IO) { thumbnailPathFor(sourceId) })
    }
    PreviewSquare(
        size = 96.dp,
        shape = MaterialTheme.shapes.small,
        bitmap = bitmap,
        displayName = displayName,
        modifier = modifier,
    )
}

/**
 * The multi-share confirmation's strip: [SharePreviewStrip.plan]'s
 * visible URIs as 72dp rounded tiles in a horizontally scrolling lazy
 * row (only composed tiles ever develop a frame), then the "+N" chip
 * for the rest. Each tile resolves its [SharePreviewStrip.Target]
 * (metadata only), and only a target with a previewName reads the
 * file: the cached folder-namespace PNG when [previewAt] has one, else
 * ONE [generate] pass (the browser's shared bounded gate lives behind
 * it) and the fresh file.
 */
@Composable
fun SharePreviewStripRow(
    uris: List<String>,
    resolveTarget: suspend (uri: String) -> SharePreviewStrip.Target,
    previewAt: (uri: String) -> String?,
    generate: suspend (uri: String, previewName: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val plan = SharePreviewStrip.plan(uris, SharePreviewStrip.MAX_VISIBLE)
    LazyRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(plan.visible, key = { it }) { uri ->
            val state by produceState(initialValue = TileState(), uri) {
                val target = resolveTarget(uri)
                value = TileState(displayName = target.displayName)
                val previewName = target.previewName ?: return@produceState
                var path = withContext(Dispatchers.IO) { previewAt(uri) }
                if (path == null) {
                    generate(uri, previewName)
                    path = withContext(Dispatchers.IO) { previewAt(uri) }
                }
                value = TileState(target.displayName, decodePreview(path))
            }
            PreviewSquare(
                size = 72.dp,
                shape = MaterialTheme.shapes.medium,
                bitmap = state.bitmap,
                displayName = state.displayName,
            )
        }
        if (plan.overflow > 0) {
            item(key = "overflow") {
                val moreLabel = stringResource(R.string.share_preview_more_cd, plan.overflow)
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(MaterialTheme.shapes.medium)
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                        .semantics { contentDescription = moreLabel },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.share_preview_more, plan.overflow),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(4.dp),
                    )
                }
            }
        }
    }
}

private data class TileState(
    val displayName: String? = null,
    val bitmap: Bitmap? = null,
)
