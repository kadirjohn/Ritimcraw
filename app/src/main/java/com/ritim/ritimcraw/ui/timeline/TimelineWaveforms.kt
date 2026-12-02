package com.ritim.ritimcraw.ui.timeline

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalContext
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.audio.AndroidWaveformBackend
import com.ritim.ritimcraw.data.audio.Waveform
import com.ritim.ritimcraw.data.audio.WaveformDiskCache
import com.ritim.ritimcraw.data.audio.WaveformMapping
import com.ritim.ritimcraw.data.audio.WaveformRepository
import java.io.File

/**
 * The timeline's waveform provider (WP 4.5, docs/WAVEFORM.md): the
 * [WaveformRepository] behind a Compose-readable [revision]. Workers bump the
 * revision after every state change (partial progress included); the clip
 * blocks read it ONLY inside their draw lambdas, so a waveform arriving
 * re-DRAWS the audio blocks — it never recomposes the timeline.
 *
 * A null repository (previews, tests) is a provider with no waveforms.
 */
@Stable
internal class TimelineWaveforms(private val repo: WaveformRepository?) {

    private val revisionState = mutableLongStateOf(0L)

    /** Read in draw: changes whenever any waveform state changed. */
    val revision: Long get() = revisionState.longValue

    internal fun bump() {
        revisionState.longValue = revisionState.longValue + 1
    }

    fun acquire(sourceId: String) {
        repo?.acquire(sourceId)
    }

    fun release(sourceId: String) {
        repo?.release(sourceId)
    }

    fun waveform(sourceId: String): Waveform? = repo?.waveform(sourceId)

    fun close() {
        repo?.close()
    }

    companion object {
        val None = TimelineWaveforms(null)

        /** `cacheDir/waveforms`: regenerable data, so the platform may clear it. */
        fun cacheDir(context: Context): File = File(context.cacheDir, "waveforms")
    }
}

/**
 * One provider per timeline screen session: ONE decoder thread (the preview's
 * own decoding keeps priority), disk cache under `cacheDir/waveforms`, closed
 * (every generation cancelled) when the screen leaves composition. Still images
 * carry no sound and are skipped up front; `.mcraw` sources read their embedded
 * audio through the native path (WP 4.8, the provider's container routing).
 */
@Composable
internal fun rememberTimelineWaveforms(sources: List<MediaSource>): TimelineWaveforms {
    val context = LocalContext.current
    val latest by rememberUpdatedState(sources)
    val waveforms = remember {
        val app = context.applicationContext
        var holder: TimelineWaveforms? = null
        val repo = WaveformRepository.withWorkers(
            backend = AndroidWaveformBackend(
                app,
                uriFor = { id -> latest.firstOrNull { it.id == id }?.uri },
                // WP 4.8: .mcraw has a waveform now (native embedded audio); stills never have sound.
                audioCapable = { id -> latest.firstOrNull { it.id == id }?.kind != SourceKind.IMAGE },
            ),
            disk = WaveformDiskCache(TimelineWaveforms.cacheDir(app)),
            threads = 1,
            onWarning = { android.util.Log.w("ritim-waveform", it) },
            onChanged = { holder?.bump() },
        )
        TimelineWaveforms(repo).also { holder = it }
    }
    DisposableEffect(waveforms) {
        onDispose { waveforms.close() }
    }
    return waveforms
}

/**
 * Pre-allocated scratch for one block's waveform draw: the min/max columns
 * and the [Path] are reused every frame (they grow only when a wider slice
 * appears), so drawing allocates nothing per frame.
 */
internal class WaveformDrawScratch {
    var mins = FloatArray(0)
        private set
    var maxs = FloatArray(0)
        private set
    val span = LongArray(2)
    val path = Path()

    fun ensure(columns: Int) {
        if (mins.size < columns) {
            mins = FloatArray(columns + 64)
            maxs = FloatArray(columns + 64)
        }
    }
}

/**
 * Draws the visible part of [waveform] across this DrawScope (the block's
 * on-screen slice): one filled envelope path, top edge = max, bottom edge =
 * min, centred, scaled by [gain] and clamped to the lane. Columns are
 * [columnPx] wide; the pyramid level follows from samples-per-column.
 *
 * [sliceOffsetPx] is where the slice starts inside the clip (px), so a long
 * clip at high zoom reads only the samples on screen.
 */
internal fun DrawScope.drawWaveformSlice(
    waveform: Waveform,
    scratch: WaveformDrawScratch,
    sourceStartFrame: Double,
    sliceOffsetPx: Double,
    pxPerFrame: Float,
    fps: com.ritim.ritimcraw.data.timeline.FrameRate,
    gain: Float,
    color: Color,
    columnPx: Float,
) {
    val w = size.width
    if (w <= 0f || pxPerFrame <= 0f) return
    val columns = kotlin.math.ceil(w / columnPx).toInt().coerceAtLeast(1)
    scratch.ensure(columns)
    WaveformMapping.sourceSpan(
        sourceStartFrame, sliceOffsetPx, sliceOffsetPx + columns * columnPx,
        pxPerFrame.toDouble(), fps, waveform.sampleRateHz, scratch.span,
    )
    val level = waveform.binsFor(scratch.span[0], scratch.span[1], columns, scratch.mins, scratch.maxs)
    if (level < 0) return
    val mid = size.height / 2f
    val half = size.height / 2f * WAVEFORM_HEIGHT_FRACTION
    val path = scratch.path
    path.rewind()
    var any = false
    // Top edge, left -> right (max); NaN (no data) draws as the centre line.
    for (i in 0 until columns) {
        val v = scratch.maxs[i]
        if (!v.isNaN()) any = true
        val y = mid - half * (if (v.isNaN()) 0f else (v * gain).coerceIn(-1f, 1f))
        val x0 = (i * columnPx).coerceAtMost(w)
        val x1 = ((i + 1) * columnPx).coerceAtMost(w)
        if (i == 0) path.moveTo(x0, y) else path.lineTo(x0, y)
        path.lineTo(x1, y)
    }
    if (!any) return
    // Bottom edge, right -> left (min).
    for (i in columns - 1 downTo 0) {
        val v = scratch.mins[i]
        val y = mid - half * (if (v.isNaN()) 0f else (v * gain).coerceIn(-1f, 1f))
        val x0 = (i * columnPx).coerceAtMost(w)
        val x1 = ((i + 1) * columnPx).coerceAtMost(w)
        path.lineTo(x1, y)
        path.lineTo(x0, y)
    }
    path.close()
    drawPath(path, color)
}

/** The envelope's share of the block height (the rest is air for the label/border). */
private const val WAVEFORM_HEIGHT_FRACTION = 0.8f
