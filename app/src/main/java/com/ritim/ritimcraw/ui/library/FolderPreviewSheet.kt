package com.ritim.ritimcraw.ui.library

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.VideoTree
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.components.RitimSheetSize
import com.ritim.ritimcraw.ui.theme.Tnum
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** How the folder browser previews a not-yet-imported file (owner request 2026-12-04). */
enum class FolderPreviewMode {
    /** Encoded video (MP4/MOV/HEVC/H.264 …): the platform MediaPlayer on the SAF uri. */
    PLAYER,

    /** RAW (.mcraw / DNG): the developed first frame, large — RAW playback needs the import's engine setup. */
    FIRST_FRAME,

    /** A still image: decoded straight from the SAF uri. */
    IMAGE,

    /** An audio file: play / pause + seek through the same MediaPlayer, no picture. */
    AUDIO,
}

/**
 * Pure: which preview a document's import kind gets. Only the encoded
 * containers play: a RAW file has no cheap un-imported playback seam (the
 * engine opens it through the import's records), so it shows the SAME
 * developed first frame the grid tile uses, large.
 */
object FolderPreview {
    fun modeFor(kind: SourceKind): FolderPreviewMode = when (kind) {
        SourceKind.ENCODED -> FolderPreviewMode.PLAYER
        SourceKind.AUDIO -> FolderPreviewMode.AUDIO
        SourceKind.IMAGE -> FolderPreviewMode.IMAGE
        SourceKind.MCRAW, SourceKind.DNG_SEQUENCE, SourceKind.UNKNOWN -> FolderPreviewMode.FIRST_FRAME
    }
}

/**
 * The single-tap preview (owner request 2026-12-04: "import etmeden önce
 * user tek kere bir videoya tıklar ise preview edebilsin"): a Tall
 * [RitimSheet] that shows the file WITHOUT importing it, the file facts
 * under the picture, and the two actions pinned in the footer — Import
 * (the browser's import-with-name dialog) and Delete from disk (the
 * browser's FolderDelete confirm, count 1). Nothing touches the library
 * until Import is confirmed in the dialog.
 *
 * Device-gated (MediaPlayer + SAF): no JVM test beyond [FolderPreview].
 */
@Composable
internal fun FolderPreviewSheet(
    doc: VideoTree.VideoDocument,
    mode: FolderPreviewMode,
    previewAt: (uri: String) -> String?,
    onGeneratePreview: suspend (uri: String, displayName: String) -> Unit,
    onImport: () -> Unit,
    onDelete: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    RitimSheet(
        title = doc.displayName,
        onDismiss = onDismiss,
        size = RitimSheetSize.Tall,
        footer = {
            if (onDelete != null) {
                OutlinedButton(
                    onClick = onDelete,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.library_folder_item_delete))
                }
            }
            Spacer(Modifier.weight(1f))
            Button(
                onClick = onImport,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.library_folder_item_import))
            }
        },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (mode) {
                FolderPreviewMode.PLAYER -> FolderMediaPlayer(uri = doc.uri, showVideo = true)
                FolderPreviewMode.AUDIO -> FolderMediaPlayer(uri = doc.uri, showVideo = false)
                FolderPreviewMode.IMAGE -> FolderImagePreview(doc.uri)
                FolderPreviewMode.FIRST_FRAME -> {
                    FolderFirstFramePreview(doc, previewAt, onGeneratePreview)
                    Text(
                        text = stringResource(R.string.library_folder_preview_first_frame_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            FolderFileFacts(doc)
        }
    }
}

/** The file facts under the picture: date left, size right (the LIST row's own layout). */
@Composable
private fun FolderFileFacts(doc: VideoTree.VideoDocument) {
    val dateText = FolderSort.dateText(doc.lastModifiedMs)
    val sizeText = FolderSort.sizeText(doc.sizeBytes)
    if (dateText.isBlank() && sizeText.isBlank()) return
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = dateText,
            style = MaterialTheme.typography.bodyMedium.merge(Tnum),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = sizeText,
            style = MaterialTheme.typography.bodyMedium.merge(Tnum),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The picture frame every mode shares: a 16:9 (or the media's own aspect) dark box. */
@Composable
private fun PreviewFrame(
    aspect: Float,
    content: @Composable () -> Unit,
) {
    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(aspect.coerceIn(0.4f, 3f))
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
private fun FolderFirstFramePreview(
    doc: VideoTree.VideoDocument,
    previewAt: (uri: String) -> String?,
    onGeneratePreview: suspend (uri: String, displayName: String) -> Unit,
) {
    // The SAME document-keyed folder preview the tile develops (persisted
    // file, or ONE bounded generation through the caller's gate).
    val loaded by produceState<Bitmap?>(initialValue = null, doc.uri) {
        var path = previewAt(doc.uri)
        if (path == null) {
            onGeneratePreview(doc.uri, doc.displayName)
            path = previewAt(doc.uri)
        }
        if (path != null) {
            value = withContext(Dispatchers.IO) {
                runCatching { BitmapFactory.decodeFile(path) }.getOrNull()
            }
        }
    }
    val bitmap = loaded
    val aspect = if (bitmap != null && bitmap.height > 0) {
        bitmap.width.toFloat() / bitmap.height
    } else {
        16f / 9f
    }
    PreviewFrame(aspect) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = stringResource(R.string.library_folder_preview_picture),
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
        } else {
            CircularProgressIndicator()
        }
    }
}

@Composable
private fun FolderImagePreview(uri: String) {
    val context = LocalContext.current
    // Decoded straight from the SAF uri, downscaled to a preview size (a
    // 50 MP still never lands full-size in memory).
    val loaded by produceState<Result<Bitmap>?>(initialValue = null, uri) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val source = ImageDecoder.createSource(context.contentResolver, Uri.parse(uri))
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    val longest = maxOf(info.size.width, info.size.height)
                    if (longest > PREVIEW_MAX_EDGE) {
                        val scale = PREVIEW_MAX_EDGE.toFloat() / longest
                        decoder.setTargetSize(
                            (info.size.width * scale).toInt().coerceAtLeast(1),
                            (info.size.height * scale).toInt().coerceAtLeast(1),
                        )
                    }
                }
            }
        }
    }
    val result = loaded
    val bitmap = result?.getOrNull()
    val aspect = if (bitmap != null && bitmap.height > 0) {
        bitmap.width.toFloat() / bitmap.height
    } else {
        16f / 9f
    }
    PreviewFrame(aspect) {
        when {
            bitmap != null -> Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = stringResource(R.string.library_folder_preview_picture),
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
            result == null -> CircularProgressIndicator()
            else -> PreviewFailed(result.exceptionOrNull())
        }
    }
}

@Composable
private fun PreviewFailed(error: Throwable?) {
    Text(
        text = stringResource(
            R.string.library_folder_preview_failed,
            error?.message ?: error?.javaClass?.simpleName.orEmpty(),
        ),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(16.dp),
    )
}

/**
 * The encoded-video / audio player: the platform [MediaPlayer] straight on
 * the SAF uri (no new dependency — the app's Media3 modules are the
 * transformer pipeline, not a player), drawn into a TextureView so it
 * scales and animates with the sheet like any Compose content. Play/pause
 * + a seek slider; the player releases with the sheet and pauses when the
 * app leaves the foreground.
 */
@Composable
private fun FolderMediaPlayer(uri: String, showVideo: Boolean) {
    val context = LocalContext.current
    var prepared by remember(uri) { mutableStateOf(false) }
    var failure by remember(uri) { mutableStateOf<Throwable?>(null) }
    var playing by remember(uri) { mutableStateOf(false) }
    var durationMs by remember(uri) { mutableIntStateOf(0) }
    var positionMs by remember(uri) { mutableIntStateOf(0) }
    var videoSize by remember(uri) { mutableStateOf<Size?>(null) }
    var seeking by remember(uri) { mutableStateOf(false) }
    var seekDraft by remember(uri) { mutableFloatStateOf(0f) }

    val player = remember(uri) { MediaPlayer() }
    DisposableEffect(player) {
        player.setOnPreparedListener { mp ->
            prepared = true
            durationMs = mp.duration.coerceAtLeast(0)
            mp.start() // the user tapped to watch: start right away
            playing = true
        }
        player.setOnVideoSizeChangedListener { _, w, h ->
            if (w > 0 && h > 0) videoSize = Size(w, h)
        }
        player.setOnCompletionListener {
            playing = false
            positionMs = durationMs
        }
        player.setOnErrorListener { _, what, extra ->
            failure = IllegalStateException("MediaPlayer error $what/$extra")
            playing = false
            true
        }
        try {
            player.setDataSource(context, Uri.parse(uri))
            player.prepareAsync()
        } catch (e: Exception) {
            failure = e
        }
        onDispose {
            runCatching { player.setSurface(null) }
            player.release()
        }
    }

    // Pause when the app leaves the foreground (no audio from a hidden sheet).
    val activity = remember(context) { context.findComponentActivity() }
    DisposableEffect(activity, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE && playing) {
                runCatching { player.pause() }
                playing = false
            }
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }

    // Position polling while playing (MediaPlayer has no position callback).
    LaunchedEffect(player, playing) {
        while (playing) {
            if (!seeking) positionMs = runCatching { player.currentPosition }.getOrDefault(positionMs)
            delay(200)
        }
    }

    val togglePlay = {
        if (prepared) {
            if (playing) {
                player.pause()
                playing = false
            } else {
                if (durationMs > 0 && positionMs >= durationMs) player.seekTo(0)
                player.start()
                playing = true
            }
        }
    }

    val aspect = videoSize?.let { it.width.toFloat() / it.height } ?: (16f / 9f)
    if (showVideo) {
        PreviewFrame(aspect) {
            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).apply {
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            private var surface: Surface? = null
                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                surface = Surface(st).also { s -> runCatching { player.setSurface(s) } }
                            }
                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit
                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                runCatching { player.setSurface(null) }
                                surface?.release()
                                surface = null
                                return true
                            }
                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxSize()
                    .semantics {
                        contentDescription = context.getString(R.string.library_folder_preview_picture)
                    },
            )
            when {
                failure != null -> PreviewFailed(failure)
                !prepared -> CircularProgressIndicator()
            }
        }
    } else if (failure != null) {
        PreviewFailed(failure)
    }

    // Transport: play/pause, the seek slider, and the elapsed / total time.
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = togglePlay, enabled = prepared && failure == null) {
            if (playing) {
                Icon(
                    painter = painterResource(R.drawable.ic_pause),
                    contentDescription = stringResource(R.string.editor_pause),
                )
            } else {
                Icon(
                    Icons.Filled.PlayArrow,
                    contentDescription = stringResource(R.string.editor_play),
                )
            }
        }
        val seekLabel = stringResource(R.string.library_folder_preview_seek)
        Slider(
            value = if (seeking) seekDraft else positionMs.toFloat(),
            onValueChange = {
                seeking = true
                seekDraft = it
            },
            onValueChangeFinished = {
                runCatching { player.seekTo(seekDraft.toInt()) }
                positionMs = seekDraft.toInt()
                seeking = false
            },
            valueRange = 0f..durationMs.coerceAtLeast(1).toFloat(),
            enabled = prepared && durationMs > 0,
            modifier = Modifier
                .weight(1f)
                .semantics { contentDescription = seekLabel },
        )
        Text(
            text = clockText(positionMs) + " / " + clockText(durationMs),
            style = MaterialTheme.typography.labelMedium.merge(Tnum),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

/** m:ss (h:mm:ss past an hour). */
private fun clockText(ms: Int): String {
    val total = (ms.coerceAtLeast(0) / 1000)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) {
        String.format(java.util.Locale.ROOT, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(java.util.Locale.ROOT, "%d:%02d", m, s)
    }
}

private fun Context.findComponentActivity(): ComponentActivity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is ComponentActivity) return c
        c = c.baseContext
    }
    return null
}

/** The longest edge an image preview decodes to. */
private const val PREVIEW_MAX_EDGE = 2048
