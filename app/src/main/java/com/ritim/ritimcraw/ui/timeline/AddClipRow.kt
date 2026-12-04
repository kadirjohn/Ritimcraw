package com.ritim.ritimcraw.ui.timeline

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKindRules
import com.ritim.ritimcraw.ui.library.SourceKindGlyph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * TL-S1 · the media panel row's pure line facts (WP 2.3; the old "Add a clip" picker): the source's
 * thumbnail (the ThumbnailStore PNG, decoded off the UI thread; the quiet
 * placeholder glyph while it is missing — the same tile the Library and the
 * share dialogs use), the name, and a second line with the facts the probe
 * pass already knows. Pure line-building lives in [AddClipRow]; nothing
 * unknown is ever written.
 */
object AddClipRow {

    private const val US_PER_SECOND = 1_000_000L

    /**
     * The row's second line: `1920×1080 · 0:12`. Each part is skipped when
     * its fact is unknown (width/height not both > 0; duration <= 0); null
     * when neither is known, so the row draws no empty line.
     */
    fun subtitle(widthPx: Int, heightPx: Int, durationUs: Long): String? {
        val parts = ArrayList<String>(2)
        if (widthPx > 0 && heightPx > 0) parts.add("${widthPx}×$heightPx")
        if (durationUs > 0L) parts.add(formatDuration(durationUs))
        return if (parts.isEmpty()) null else parts.joinToString(" · ")
    }

    /**
     * `M:SS`, or `H:MM:SS` from one hour. Rounded to the nearest second but
     * never below one (a real clip is not "0:00"). Callers pass > 0.
     */
    fun formatDuration(durationUs: Long): String {
        val total = ((durationUs + US_PER_SECOND / 2) / US_PER_SECOND).coerceAtLeast(1L)
        val hours = total / 3600
        val minutes = (total % 3600) / 60
        val seconds = total % 60
        return if (hours > 0) {
            // Locale.ROOT: digits never localise (the house Format rule, audit nit).
            String.format(java.util.Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(java.util.Locale.ROOT, "%d:%02d", minutes, seconds)
        }
    }
}

/**
 * TL-S2 · which sources of the add-clip picker still lack a thumbnail, in
 * list order and without repeats — the order the dialog asks for them in
 * (one at a time, so they appear one by one). Pure: [pathOf] is the store
 * lookup (null / blank = no PNG yet).
 */
object AddClipThumbnailQueue {
    fun missing(sources: List<MediaSource>, pathOf: (String) -> String?): List<MediaSource> {
        val seen = HashSet<String>()
        val out = ArrayList<MediaSource>()
        for (s in sources) {
            if (!seen.add(s.id)) continue
            if (pathOf(s.id).isNullOrBlank()) out.add(s)
        }
        return out
    }
}

/**
 * TL-S2 · the picker's decode cache policy: id -> (stamp, value), bounded
 * to [maxEntries] (oldest stored drops first; refreshing an entry makes it
 * the newest). The STAMP says which file state the value was decoded from
 * (path + mtime + size): [get] only returns a value for the stamp it was
 * stored under, so a regenerated PNG (rotation, relink) is decoded again,
 * while a LazyColumn row scrolling out and back in is not. [peek] returns
 * whatever was last stored — the row's no-flash first frame, validated by
 * the producer right after. Plain class (no Compose state): the row's
 * produceState value drives recomposition, the cache only avoids decodes.
 * Main-thread use only.
 */
class AddClipThumbCache<V : Any>(maxEntries: Int = DEFAULT_MAX_ENTRIES) {
    private val limit = maxEntries.coerceAtLeast(1)
    private val entries = LinkedHashMap<String, Pair<String, V>>()

    val size: Int get() = entries.size

    fun peek(id: String): V? = entries[id]?.second

    fun get(id: String, stamp: String): V? =
        entries[id]?.takeIf { it.first == stamp }?.second

    fun put(id: String, stamp: String, value: V) {
        entries.remove(id)
        entries[id] = stamp to value
        while (entries.size > limit) {
            val oldest = entries.keys.iterator().next()
            entries.remove(oldest)
        }
    }

    fun invalidate(id: String) {
        entries.remove(id)
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 48
    }
}

/** The dialog-lifetime decode cache (see [AddClipThumbCache]). */
@Composable
fun rememberAddClipThumbCache(): AddClipThumbCache<Bitmap> = remember { AddClipThumbCache<Bitmap>() }

/** Which state of the PNG a decode came from: path + mtime + size (IO). */
private fun thumbStamp(path: String): String {
    val f = File(path)
    return "$path|${f.lastModified()}|${f.length()}"
}

/** The thumbnail tile edge. */
private val ThumbSize = 56.dp

/** The placeholder -> thumbnail crossfade. */
private const val CROSSFADE_MS = 150

/** A thumbnail PNG decoded off the UI thread; null on any failure. */
private suspend fun decodeThumb(path: String?): Bitmap? {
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
 * The media panel's thumbnail tile (TL-S1, reused by WP 2.3): the source's
 * ThumbnailStore PNG decoded off the UI thread, the kind's placeholder plate
 * while it is missing ([SourceKindGlyph] — the video glyph for video, the
 * audio / image glyphs for the WP 2.2 kinds). An AUDIO source has no bitmap
 * icon at all ([SourceKindRules.hasBitmapThumbnail]) and shows its glyph.
 * [thumbnailRevision] (TL-S2) re-reads the path whenever the shell finished
 * a generation pass, so a PNG that lands while the panel is open swaps in by
 * itself; [cache] keeps decoded frames across the lazy list's row recycling.
 */
@Composable
internal fun AddClipThumb(
    source: MediaSource,
    thumbnailAt: (String) -> String?,
    modifier: Modifier = Modifier,
    thumbnailRevision: Int = 0,
    cache: AddClipThumbCache<Bitmap>? = null,
) {
    val hasBitmap = SourceKindRules.hasBitmapThumbnail(source.kind)
    val bitmap by produceState<Bitmap?>(
        initialValue = if (hasBitmap) cache?.peek(source.id) else null,
        source.id,
        thumbnailRevision,
        hasBitmap,
    ) {
        if (!hasBitmap) {
            value = null
            return@produceState
        }
        val path = withContext(Dispatchers.IO) { thumbnailAt(source.id) }
        if (path == null) {
            cache?.invalidate(source.id)
            value = null
            return@produceState
        }
        val stamp = withContext(Dispatchers.IO) { thumbStamp(path) }
        val cached = cache?.get(source.id, stamp)
        if (cached != null) {
            value = cached
            return@produceState
        }
        val decoded = decodeThumb(path)
        if (decoded != null) cache?.put(source.id, stamp, decoded) else cache?.invalidate(source.id)
        value = decoded
    }
    Box(modifier = modifier.size(ThumbSize).clip(MaterialTheme.shapes.small)) {
        // Placeholder -> frame fades in (a late thumbnail never pops).
        Crossfade(targetState = bitmap, animationSpec = tween(CROSSFADE_MS), label = "addClipThumb") { frame ->
            if (frame != null) {
                val image = remember(frame) { frame.asImageBitmap() }
                Image(
                    bitmap = image,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                SourceKindGlyph(source.kind)
            }
        }
    }
}
