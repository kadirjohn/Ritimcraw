package com.ritim.ritimcraw.ui.timeline

import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.engine.PreviewFrame
import com.ritim.ritimcraw.ui.components.CompactSegmented
import com.ritim.ritimcraw.ui.editor.Vectorscope
import com.ritim.ritimcraw.ui.editor.VectorscopeGraph
import com.ritim.ritimcraw.ui.editor.WaveformDisplay
import com.ritim.ritimcraw.ui.editor.WaveformGraph
import com.ritim.ritimcraw.ui.editor.WaveformMode
import com.ritim.ritimcraw.ui.editor.WaveformScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

/** WP 5.8: the corner scope's content (one selector inside the overlay). */
enum class TimelineScopeKind { LUMA, PARADE, VECTOR }

/**
 * WP 5.8: the timeline scope preference — open flag + content, remembered across sessions (SharedPreferences;
 * a missing or unreadable value = closed / LUMA, the default).
 */
internal object TimelineScopePrefs {
    private const val FILE = "ritimcraw_scopes"
    private const val KEY_OPEN = "timeline_open"
    private const val KEY_KIND = "timeline_kind"

    fun open(ctx: Context): Boolean = runCatching { prefs(ctx).getBoolean(KEY_OPEN, false) }.getOrDefault(false)
    fun kind(ctx: Context): TimelineScopeKind = runCatching {
        TimelineScopeKind.valueOf(prefs(ctx).getString(KEY_KIND, null) ?: TimelineScopeKind.LUMA.name)
    }.getOrDefault(TimelineScopeKind.LUMA)

    fun save(ctx: Context, open: Boolean, kind: TimelineScopeKind) {
        runCatching { prefs(ctx).edit().putBoolean(KEY_OPEN, open).putString(KEY_KIND, kind.name).apply() }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}

private const val SCOPE_PERIOD_MS = 100L

/**
 * WP 5.8 (docs/HSL_CURVES_SCOPES.md): the Light-mode preview's corner scope — a small toggle; open, a compact
 * panel with ONE selector (Luma / Parade / Vector) over the graph. Reads the published preview frame (the same
 * ARGB the preview shows), computed on [Dispatchers.Default] at most every [SCOPE_PERIOD_MS] with the low
 * sampling tier; closed = no work at all. The vectorscope reuses one [Vectorscope.Buffers] (no per-frame
 * allocation); the waveform reuses the library strip's [WaveformScope] / [WaveformGraph].
 */
@Composable
fun TimelineScopeOverlay(frame: PreviewFrame?, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    var open by remember { mutableStateOf(TimelineScopePrefs.open(ctx)) }
    var kind by remember { mutableStateOf(TimelineScopePrefs.kind(ctx)) }
    var waveform by remember { mutableStateOf<WaveformDisplay.Rendered?>(null) }
    var vector by remember { mutableStateOf<Vectorscope.Rendered?>(null) }
    val buffers = remember { Vectorscope.Buffers() }
    val latestFrame by androidx.compose.runtime.rememberUpdatedState(frame)

    LaunchedEffect(open, kind) {
        waveform = null
        vector = null
        if (!open) return@LaunchedEffect
        var last = 0L
        var seq = 0L
        snapshotFlow { latestFrame }.collectLatest { f ->
            val since = SystemClock.elapsedRealtime() - last
            if (since < SCOPE_PERIOD_MS) delay(SCOPE_PERIOD_MS - since)
            if (f == null || f.width <= 0 || f.height <= 0) {
                waveform = null
                vector = null
            } else if (kind == TimelineScopeKind.VECTOR) {
                vector = withContext(Dispatchers.Default) {
                    Vectorscope.accumulate(f.argb, f.width, f.height, buffers.bins)
                    Vectorscope.Rendered(Vectorscope.render(buffers.bins, buffers.nextPixels()), ++seq)
                }
            } else {
                val mode = if (kind == TimelineScopeKind.PARADE) WaveformMode.PARADE else WaveformMode.LUMA
                waveform = withContext(Dispatchers.Default) {
                    WaveformDisplay.render(
                        WaveformScope.of(f.argb, f.width, f.height, mode, WaveformScope.Sampling.LOW),
                        mode,
                    )
                }
            }
            last = SystemClock.elapsedRealtime()
        }
    }

    Column(modifier.padding(4.dp)) {
        IconButton(
            onClick = {
                open = !open
                TimelineScopePrefs.save(ctx, open, kind)
            },
            modifier = Modifier.background(Color.Black.copy(alpha = 0.45f), CircleShape),
        ) {
            Icon(
                painterResource(if (open) R.drawable.ic_scope_close else R.drawable.ic_scope),
                contentDescription = stringResource(if (open) R.string.editor_scope_hide else R.string.editor_scope_show),
                tint = Color.White,
            )
        }
        if (open) {
            Column(
                Modifier
                    .padding(top = 4.dp)
                    .width(168.dp)
                    .clip(com.ritim.ritimcraw.ui.editor.ScopeLook.MiniShape)
                    .background(Color.Black.copy(alpha = 0.55f))
                    .padding(4.dp),
            ) {
                CompactSegmented(
                    options = listOf(
                        stringResource(R.string.timeline_scope_luma),
                        stringResource(R.string.timeline_scope_parade),
                        stringResource(R.string.timeline_scope_vector),
                    ),
                    selectedIndex = kind.ordinal,
                    onSelect = {
                        kind = TimelineScopeKind.entries[it]
                        TimelineScopePrefs.save(ctx, open, kind)
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (kind == TimelineScopeKind.VECTOR) {
                    Box(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                        VectorscopeGraph(vector, Modifier.fillMaxWidth())
                    }
                } else {
                    WaveformGraph(
                        rendered = waveform,
                        midGrayLine = null,
                        onGraphTap = null,
                        modifier = Modifier.fillMaxWidth().height(96.dp).padding(top = 4.dp),
                        mini = true,
                        parade = kind == TimelineScopeKind.PARADE,
                    )
                }
            }
        }
    }
}
