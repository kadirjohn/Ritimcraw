package com.ritim.ritimcraw.ui.editor.grade

import android.graphics.Bitmap
import android.util.LruCache
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.paint
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.AndroidUriResolver
import com.ritim.ritimcraw.data.grade2.FilmDiffusion
import com.ritim.ritimcraw.data.grade2.FilmGrain
import com.ritim.ritimcraw.data.grade2.FilmHalation
import com.ritim.ritimcraw.data.grade2.FilmSpec
import com.ritim.ritimcraw.engine.PreviewFrame
import com.ritim.ritimcraw.export.FilmLutSource
import com.ritim.ritimcraw.export.FilmRunTables
import com.ritim.ritimcraw.export.NativeProjectStage
import com.ritim.ritimcraw.film.FilmPackStore
import com.ritim.ritimcraw.film.FilmStockPair
import com.ritim.ritimcraw.ui.editor.GradeSlider
import com.ritim.ritimcraw.ui.timeline.TimelinePreviewColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * WP 6.6 (docs/FILM_PICKER.md): the screen's film packs — the installed list (manifest only), the SAF
 * import ([FilmPackStore.importFrom], D13: the only way film data arrives), the film tables the screen's
 * renders share, and the card thumbnails' cache + work limit (at most [CARD_JOBS] card renders at a time).
 */
@Stable
class FilmPackShelf internal constructor(private val store: FilmPackStore) {
    var packs by mutableStateOf<List<FilmPackStore.Entry>>(emptyList())
        internal set

    /** Bumped after every import: renders rebuild their tables (a re-imported pack id may have new tables). */
    var revision by mutableIntStateOf(0)
        internal set

    var message by mutableStateOf<String?>(null)
        internal set

    internal var launchImport: () -> Unit = {}

    fun import() = launchImport()

    internal val cardCache = LruCache<String, ImageBitmap>(96)
    internal val cardJobs = Semaphore(CARD_JOBS)

    private val retired = ArrayList<FilmRunTables>()
    private var current: Pair<Int, FilmRunTables>? = null

    /**
     * The film tables of the current [revision] (native stage; loaded per pair on first use). Older
     * revisions' tables are released by [release] (the screen's end), never while a render may hold them.
     */
    @Synchronized
    internal fun tables(onNote: (String) -> Unit = {}): FilmRunTables {
        current?.let { (rev, t) -> if (rev == revision) return t else retired += t }
        val t = FilmRunTables(FilmLutSource.of(store), NativeProjectStage, onNote)
        current = revision to t
        return t
    }

    @Synchronized
    internal fun release() {
        current?.let { retired += it.second }
        current = null
        val all = retired.toList()
        retired.clear()
        // Renders off the main thread may still hold a handle for a moment: free after they drained.
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ all.forEach { it.close() } }, 2_000)
    }

    internal suspend fun refresh() {
        packs = withContext(Dispatchers.IO) { runCatching { store.list().packs }.getOrDefault(emptyList()) }
    }

    companion object {
        const val CARD_JOBS = 2
    }
}

/** The screen's [FilmPackShelf]: lists the packs once, owns the SAF picker, releases its tables on exit. */
@Composable
fun rememberFilmPackShelf(): FilmPackShelf {
    val context = LocalContext.current.applicationContext
    val shelf = remember { FilmPackShelf(FilmPackStore.inFilesDir(context.filesDir, AndroidUriResolver(context))) }
    val scope = rememberCoroutineScope()
    val imported = stringResource(R.string.film_imported)
    val refused = stringResource(R.string.film_import_failed)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val store = FilmPackStore.withAssets(context, AndroidUriResolver(context))
            val r = withContext(Dispatchers.IO) { store.importFrom(uri.toString()) }
            shelf.message = when (r) {
                is FilmPackStore.ImportResult.Imported -> imported.format(r.entry.packId)
                is FilmPackStore.ImportResult.Failed -> refused.format(r.error.detail)
            }
            shelf.refresh()
            shelf.revision++
            shelf.cardCache.evictAll()
        }
    }
    shelf.launchImport = { picker.launch(arrayOf("*/*")) }
    // (2026-12-05) the BUILT-IN pack: installed off the main thread before the
    // first listing — idempotent, and a user-imported newer pack of the same
    // id is never downgraded.
    LaunchedEffect(shelf) {
        val installed = withContext(Dispatchers.IO) {
            runCatching {
                FilmPackStore.withAssets(context, AndroidUriResolver(context)).installBuiltin()
            }.getOrNull()
        }
        if (installed is FilmPackStore.BuiltinResult.Installed) shelf.revision++
        shelf.refresh()
    }
    androidx.compose.runtime.DisposableEffect(shelf) { onDispose { shelf.release() } }
    return shelf
}

/**
 * What the film cards are rendered from (WP 6.6): a small copy of the CURRENT frame before any film —
 * the timeline's clip render (its working chain under a film / project stage), or the library's preview
 * frame — then each card's film through the preview's own CPU split ([TimelinePreviewColor.applyStage]):
 * clip scope = clip film then the project nodes ([stageWire]) with the display encode, project scope = the
 * project nodes + the film. [baseKey] = frame / asset + grade hash; a new key re-renders the cards.
 */
class FilmCardSource(
    val baseKey: String,
    private val base: PreviewFrame,
    private val stageWire: FloatArray?,
    private val projectScope: Boolean,
) {
    private var small: Triple<IntArray, Int, Int>? = null

    @Synchronized
    private fun smallBase(): Triple<IntArray, Int, Int> = small ?: run {
        val scale = minOf(1f, CARD_MAX_W.toFloat() / maxOf(1, base.width))
        val w = maxOf(1, (base.width * scale).toInt())
        val h = maxOf(1, (base.height * scale).toInt())
        val px = IntArray(w * h) { i ->
            val x = ((i % w) * base.width) / w
            val y = ((i / w) * base.height) / h
            base.argb[y * base.width + x]
        }
        Triple(px, w, h).also { small = it }
    }

    /** The cache key of one card (frame + grade + stage + pack version + pair + scope). */
    fun cardKey(entry: FilmPackStore.Entry, pairCode: String): String =
        "$baseKey|${stageWire?.contentHashCode() ?: 0}|$projectScope|${entry.packId}@${entry.version}|$pairCode"

    /** Renders [film] on the small base (blocking, native; call off the main thread). Null = it cannot run. */
    internal fun render(film: FilmSpec, tables: FilmRunTables): ImageBitmap? {
        if (base.argb.size < base.width * base.height) return null
        val args = tables.args(film, "card") ?: return null
        val (px, w, h) = smallBase()
        val out = TimelinePreviewColor.applyStage(
            px, w, h, stageWire, NativeProjectStage,
            clipFilm = if (projectScope) null else args,
            projectFilm = if (projectScope) args else null,
        ) ?: return null
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888).asImageBitmap()
    }

    companion object {
        const val CARD_MAX_W = 160
    }
}

/** A stock pair's shown name: the manifest's display name in the UI language, else English, else the code. */
fun filmPairName(pair: FilmStockPair, locale: Locale = Locale.getDefault()): String {
    val raw = pair.displayName[locale.toLanguageTag()] ?: pair.displayName[locale.language]
        ?: pair.displayName["en"] ?: pair.displayName.values.firstOrNull() ?: pair.code
    return formatRawProfileLabel(raw)
}

/**
 * (2026-12-05 fix) Turns raw snake_case profile stems emitted by pack.py
 * (e.g. `kodak_vision3_250d / kodak_2383`) into readable labels while leaving
 * already-formatted names from user packs untouched.
 */
private fun formatRawProfileLabel(raw: String): String {
    if ('_' !in raw) return raw
    return raw.split(" / ").joinToString(" / ") { part ->
        part.split('_').filter { it.isNotEmpty() }.joinToString(" ") { w ->
            when {
                w == "typeii" -> "Type II"
                w.length >= 2 && w[0].isDigit() && w.last() in listOf('d', 't', 'h', 'f') ->
                    w.dropLast(1) + w.last().uppercaseChar()
                else -> w.replaceFirstChar { it.titlecase(Locale.ROOT) }
            }
        }
    }
}

/**
 * The Film sub-tab body (WP 6.6): a card strip ("No film" + every stock pair of the installed packs, each
 * card a small filmed copy of the current frame), then the selected film's Strength / Exposure and an
 * "Advanced" fold (grain, halation, diffusion). No pack → the import call to action. Edits go through
 * [GradeEditorState.editFilm]: a card pick is one discrete step, a slider drag one merged step.
 */
@Composable
fun FilmPanel(
    state: GradeEditorState,
    shelf: FilmPackShelf?,
    cards: FilmCardSource?,
    hint: String?,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (!state.filmSupported) {
            Text(stringResource(R.string.film_unavailable), style = MaterialTheme.typography.bodyMedium)
            return@Column
        }
        val film = state.film
        if (hint != null) {
            Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val packs = shelf?.packs.orEmpty()
        if (packs.isEmpty()) {
            Text(stringResource(R.string.film_empty), style = MaterialTheme.typography.bodyMedium)
            if (shelf != null) {
                FilledTonalButton(onClick = shelf::import, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.film_import))
                }
            }
        } else {
            Row(Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.editor_color_subtab_film), style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f).padding(top = 12.dp))
                TextButton(onClick = shelf!!::import) { Text(stringResource(R.string.film_add_pack)) }
            }
            FilmCardStrip(state, film, packs, shelf!!, cards)
            if (film != null && packs.none { e -> e.packId == film.packId && e.manifest.pairs.any { it.code == film.pairCode } }) {
                Text(
                    stringResource(R.string.film_missing, film.packId, film.pairCode),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        shelf?.message?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.tertiary) }
        if (film != null) FilmControls(state, film)
    }
}

@Composable
private fun FilmCardStrip(
    state: GradeEditorState,
    film: FilmSpec?,
    packs: List<FilmPackStore.Entry>,
    shelf: FilmPackShelf,
    cards: FilmCardSource?,
) {
    val items = remember(packs) { packs.flatMap { e -> e.manifest.pairs.map { e to it } } }
    val showPack = packs.size > 1
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 4.dp)) {
        item(key = "none") {
            FilmCard(
                label = stringResource(R.string.film_none),
                sub = null,
                selected = film == null,
                image = null,
                onClick = { if (film != null) state.editFilm(null, merge = false) },
            )
        }
        items(items, key = { (e, p) -> "${e.packId}/${p.code}" }) { (entry, pair) ->
            val image = rememberCardImage(cards, shelf, entry, pair.code)
            val selected = film?.packId == entry.packId && film.pairCode == pair.code
            FilmCard(
                label = filmPairName(pair),
                sub = if (showPack) entry.packId else null,
                selected = selected,
                image = image,
                onClick = {
                    if (!selected) {
                        // A new pick keeps the user's knobs (strength, exposure, advanced) when a film was set.
                        val next = film?.copy(packId = entry.packId, pairCode = pair.code) ?: FilmSpec(entry.packId, pair.code)
                        state.editFilm(next, merge = false)
                    }
                },
            )
        }
    }
}

/**
 * One card's thumbnail: cached by [FilmCardSource.cardKey]; otherwise rendered once the card has stayed
 * composed (= visible in the lazy strip) for a short settle, under the shelf's job limit. A card that
 * scrolls away cancels its pending job.
 */
@Composable
private fun rememberCardImage(cards: FilmCardSource?, shelf: FilmPackShelf, entry: FilmPackStore.Entry, pairCode: String): ImageBitmap? {
    val key = cards?.cardKey(entry, pairCode)
    var image by remember(key) { mutableStateOf(key?.let { shelf.cardCache.get(it) }) }
    LaunchedEffect(key) {
        if (cards == null || key == null || image != null) return@LaunchedEffect
        delay(CARD_SETTLE_MS)
        shelf.cardJobs.withPermit {
            val tables = shelf.tables()
            val bmp = withContext(Dispatchers.Default) {
                runCatching { cards.render(FilmSpec(entry.packId, pairCode), tables) }.getOrNull()
            }
            if (bmp != null) {
                shelf.cardCache.put(key, bmp)
                image = bmp
            }
        }
    }
    return image
}

private const val CARD_SETTLE_MS = 150L

@Composable
private fun FilmCard(label: String, sub: String?, selected: Boolean, image: ImageBitmap?, onClick: () -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    Column(
        Modifier
            .width(104.dp)
            .clip(shape)
            .border(
                if (selected) 2.dp else 1.dp,
                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                shape,
            )
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(4.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                // The thumbnail is decorative (the card's label names the film): painted, not an Image node.
                .then(if (image != null) Modifier.paint(BitmapPainter(image), contentScale = ContentScale.Crop) else Modifier),
        )
        Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (sub != null) {
            Text(sub, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun FilmControls(state: GradeEditorState, film: FilmSpec) {
    val drag: (Boolean) -> Unit = state::setDragActive
    fun live(f: FilmSpec) = state.editFilm(f, merge = true)
    fun reset(f: FilmSpec) = state.editFilm(f, merge = false)
    GradeSlider(
        label = stringResource(R.string.film_strength),
        value = film.strength,
        valueRange = 0f..1f,
        step = 0.01f,
        valueLabel = "${(film.strength * 100).toInt()}%",
        onChange = { live(film.copy(strength = it.coerceIn(0f, 1f))) },
        onDoubleTapReset = { reset(film.copy(strength = 1f)) },
        onDragActiveChange = drag,
    )
    GradeSlider(
        label = stringResource(R.string.film_exposure),
        value = film.exposure,
        valueRange = -EXPOSURE_UI..EXPOSURE_UI,
        step = 0.05f,
        valueLabel = String.format(Locale.US, "%+.2f EV", film.exposure),
        onChange = { live(film.copy(exposure = it)) },
        onDoubleTapReset = { reset(film.copy(exposure = 0f)) },
        onDragActiveChange = drag,
    )
    var advanced by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { advanced = !advanced }, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(stringResource(R.string.film_advanced) + if (advanced) "  ▴" else "  ▾")
    }
    if (!advanced) return
    val pct: (Float) -> String = { "${(it * 100).toInt()}%" }
    GradeSlider(
        label = stringResource(R.string.film_grain),
        value = film.grain.amount, valueRange = 0f..1f, step = 0.01f, valueLabel = pct(film.grain.amount),
        onChange = { live(film.copy(grain = film.grain.copy(amount = it))) },
        onDoubleTapReset = { reset(film.copy(grain = film.grain.copy(amount = FilmGrain().amount))) },
        onDragActiveChange = drag,
    )
    GradeSlider(
        label = stringResource(R.string.film_grain_size),
        value = film.grain.sizeUm, valueRange = 4f..60f, step = 1f, valueLabel = "${film.grain.sizeUm.toInt()} µm",
        onChange = { live(film.copy(grain = film.grain.copy(sizeUm = it))) },
        onDoubleTapReset = { reset(film.copy(grain = film.grain.copy(sizeUm = FilmGrain().sizeUm))) },
        onDragActiveChange = drag,
    )
    GradeSlider(
        label = stringResource(R.string.film_halation),
        value = film.halation.amount, valueRange = 0f..1f, step = 0.01f, valueLabel = pct(film.halation.amount),
        onChange = { live(film.copy(halation = film.halation.copy(amount = it))) },
        onDoubleTapReset = { reset(film.copy(halation = film.halation.copy(amount = FilmHalation().amount))) },
        onDragActiveChange = drag,
    )
    GradeSlider(
        label = stringResource(R.string.film_halation_radius),
        value = film.halation.radiusMm, valueRange = 0.05f..2f, step = 0.01f,
        valueLabel = String.format(Locale.US, "%.2f mm", film.halation.radiusMm),
        onChange = { live(film.copy(halation = film.halation.copy(radiusMm = it))) },
        onDoubleTapReset = { reset(film.copy(halation = film.halation.copy(radiusMm = FilmHalation().radiusMm))) },
        onDragActiveChange = drag,
    )
    GradeSlider(
        label = stringResource(R.string.film_diffusion),
        value = film.diffusion.amount, valueRange = 0f..1f, step = 0.01f, valueLabel = pct(film.diffusion.amount),
        onChange = { live(film.copy(diffusion = film.diffusion.copy(amount = it))) },
        onDoubleTapReset = { reset(film.copy(diffusion = film.diffusion.copy(amount = FilmDiffusion().amount))) },
        onDragActiveChange = drag,
    )
    Spacer(Modifier.heightIn(min = 8.dp))
}

private const val EXPOSURE_UI = 4f
