package com.ritim.ritimcraw.ui.library

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.DngFps
import com.ritim.ritimcraw.data.DngGapPolicy
import com.ritim.ritimcraw.data.DngSequenceIndex
import com.ritim.ritimcraw.data.DngSequenceMeta
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.SourceRepository
import com.ritim.ritimcraw.engine.BwfInfo
import com.ritim.ritimcraw.engine.BwfReader
import com.ritim.ritimcraw.engine.CinemaDngTimecode
import com.ritim.ritimcraw.engine.DngSequenceCandidate
import com.ritim.ritimcraw.engine.DngSequenceIndexer
import com.ritim.ritimcraw.engine.DngWavSync
import com.ritim.ritimcraw.engine.WavBinding
import com.ritim.ritimcraw.ui.components.AppSegmentedControl
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.components.RitimSheetSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileInputStream
import java.nio.ByteBuffer
import kotlin.coroutines.coroutineContext

/*
 * WP 7.5 + 7.6 · the "DNG sequence (folder)" import, shared by the Library
 * toolbar and the media panel's Folder tab:
 *
 *   folder pick (persistable tree grant) → one listing query + grouping →
 *   each sequence probed (first / middle / last frame; progress shown) →
 *   the list (name, frames, missing frames, resolution, compression, fps;
 *   an unsupported compression is stated, the row is not importable) →
 *   fps (asked only without a FrameRate tag) + missing-frame policy →
 *   index written to sources/<id>/dngseq.idx, the source record points at
 *   it, the paired WAV becomes an AUDIO source with its BWF / timecode
 *   offset (WP 7.5) → the full frame check runs with progress (cancellable;
 *   the clip is already usable).
 *
 * Device-gated (SAF + native probe): not JVM-tested; the pure halves
 * (CinemaDngTimecode, BwfReader, DngWavSync, LibraryRowModel) are.
 */

/** One sequence of the picked folder as the list shows it. */
internal data class DngSequenceChoice(
    val candidate: DngSequenceCandidate,
    val probe: DngSequenceIndexer.ProbeResult,
) {
    val name: String get() = candidate.prefix.trimEnd('_', '-', '.', ' ').ifBlank { candidate.prefix }
    val frames: Int get() = candidate.frames?.frameCount ?: candidate.fileCount
    val missing: Long get() = candidate.frames?.missingFrameCount ?: 0L
    val ok: DngSequenceIndexer.ProbeResult.Ok? get() = probe as? DngSequenceIndexer.ProbeResult.Ok
    val wavName: String? get() = (candidate.wav as? WavBinding.One)?.name
}

/** The result of one import. */
internal data class DngImportResult(
    val source: MediaSource,
    val index: DngSequenceIndex,
    val wav: MediaSource?,
    val sync: DngWavSync?,
)

/** The device half: listing, probing, index + record writing, WAV pairing, the full check. */
internal class DngSequenceImporter(private val context: Context, private val repo: SourceRepository) {
    private val resolver = context.contentResolver
    private val indexer = DngSequenceIndexer(resolver)

    suspend fun scan(
        treeUri: Uri,
        onProgress: (Int, Int) -> Unit,
    ): Pair<DngSequenceIndexer.FolderListing, List<DngSequenceChoice>> = withContext(Dispatchers.IO) {
        runCatching { indexer.persist(treeUri) }
        val listing = indexer.list(treeUri)
        val candidates = listing.scan.candidates
        val out = ArrayList<DngSequenceChoice>()
        candidates.forEachIndexed { i, c ->
            coroutineContext.ensureActive()
            withContext(Dispatchers.Main) { onProgress(i, candidates.size) }
            out += DngSequenceChoice(c, indexer.probe(listing, c))
        }
        listing to out
    }

    suspend fun import(
        listing: DngSequenceIndexer.FolderListing,
        choice: DngSequenceChoice,
        fps: DngFps,
        gapPolicy: DngGapPolicy,
    ): DngImportResult = withContext(Dispatchers.IO) {
        val ok = requireNotNull(choice.ok) { "sequence not importable" }
        val index = indexer.buildIndex(listing, choice.candidate, ok, fps, gapPolicy)
        val fingerprint = index.identityFingerprint()
        val id = repo.idFrom(fingerprint)
        val indexFile = DngSequenceIndex.fileFor(context.filesDir, id)
        DngSequenceIndex.write(indexFile, index)
        val frames = index.timelineFrames
        val source = repo.importDngSequence(
            fingerprint = fingerprint,
            uri = Uri.fromFile(indexFile).toString(),
            displayName = choice.name,
            width = index.width,
            height = index.height,
            frameCount = frames,
            durationUs = (frames * 1_000_000.0 * index.fpsDen / index.fpsNum).toLong(),
            cfa = index.cfaName,
        )
        // WP 7.5: the paired WAV → an AUDIO source + its sync offset.
        var wav: MediaSource? = null
        var sync: DngWavSync? = null
        if (index.wavDocId.isNotBlank()) {
            val wavUri = DocumentsContract.buildDocumentUriUsingTree(listing.treeUri, index.wavDocId).toString()
            wav = runCatching { repo.import(wavUri, SourceKind.AUDIO) }.getOrNull()
            if (wav != null) {
                wav = SourceImportRunner.probeAndPersist(context, repo, wav) ?: wav
                val tc = CinemaDngTimecode.decode(index.timecode, ok.reelName)
                sync = DngWavSync.resolve(readBwf(wavUri), tc, index.fps)
            }
        }
        val metaFile = DngSequenceMeta.fileFor(context.filesDir, id)
        val meta = DngSequenceMeta.read(metaFile).copy(
            wavSourceId = wav?.id.orEmpty(),
            wavOffsetSeconds = sync?.offsetSeconds ?: 0.0,
            wavFromBwf = sync?.fromBwf ?: false,
            reelName = ok.reelName,
        )
        DngSequenceMeta.write(metaFile, meta)
        DngImportResult(source, index, wav, sync)
    }

    /** The full per-frame consistency check (cancellable); the count is stored in the meta file. */
    suspend fun check(result: DngImportResult, onProgress: (Int, Int) -> Unit): Int = withContext(Dispatchers.IO) {
        val ctx = coroutineContext
        val bad = indexer.fullScan(result.index, isCancelled = { !ctx.isActive }) { done, total ->
            if (done % 16 == 0 || done == total) onProgress(done, total)
        }
        if (ctx.isActive) {
            val f = DngSequenceMeta.fileFor(context.filesDir, result.source.id)
            DngSequenceMeta.write(f, DngSequenceMeta.read(f).copy(badFrames = bad.size))
        }
        bad.size
    }

    private fun readBwf(uri: String): BwfInfo? = try {
        resolver.openFileDescriptor(Uri.parse(uri), "r")?.use { pfd ->
            FileInputStream(pfd.fileDescriptor).use { input ->
                val ch = input.channel
                BwfReader.read { off, len ->
                    val buf = ByteBuffer.allocate(len)
                    var pos = off
                    while (buf.hasRemaining()) {
                        val n = ch.read(buf, pos)
                        if (n <= 0) break
                        pos += n
                    }
                    buf.array().copyOf(buf.position())
                }
            }
        }
    } catch (_: Exception) {
        null
    }
}

private sealed interface DngImportStage {
    data class Scanning(val done: Int, val total: Int) : DngImportStage
    data class Choose(
        val listing: DngSequenceIndexer.FolderListing,
        val choices: List<DngSequenceChoice>,
    ) : DngImportStage
    data object Importing : DngImportStage
    data class Checking(val result: DngImportResult, val done: Int, val total: Int, val bad: Int?) : DngImportStage
    data class Failed(val message: String) : DngImportStage
}

/**
 * The flow's entry point: returns the launcher (opens the folder picker);
 * the sheet composes here while a pick is being handled. [onImported] gets
 * the new DNG sequence source (and the caller refreshes its lists and runs
 * its thumbnail / metadata passes).
 */
@Composable
internal fun rememberDngSequenceImport(
    repo: SourceRepository,
    onImported: (MediaSource) -> Unit,
): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val importer = remember(repo) { DngSequenceImporter(context.applicationContext, repo) }
    val latestOnImported by rememberUpdatedState(onImported)
    var stage by remember { mutableStateOf<DngImportStage?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    val failedText = stringResource(R.string.dng_import_failed)

    fun close() {
        job?.cancel()
        job = null
        stage = null
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        stage = DngImportStage.Scanning(0, 0)
        job = scope.launch {
            stage = try {
                val (listing, choices) = importer.scan(uri) { d, t -> stage = DngImportStage.Scanning(d, t) }
                DngImportStage.Choose(listing, choices)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                DngImportStage.Failed(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    when (val s = stage) {
        null -> Unit
        else -> DngSequenceImportSheet(
            stage = s,
            failedText = failedText,
            onImport = { listing, choice, fps, gap ->
                stage = DngImportStage.Importing
                job = scope.launch {
                    val result = try {
                        importer.import(listing, choice, fps, gap)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        stage = DngImportStage.Failed(e.message ?: e.javaClass.simpleName)
                        return@launch
                    }
                    latestOnImported(result.source)
                    stage = DngImportStage.Checking(result, 0, result.index.frameCount, null)
                    val bad = importer.check(result) { d, t ->
                        scope.launch { (stage as? DngImportStage.Checking)?.let { stage = it.copy(done = d, total = t) } }
                    }
                    (stage as? DngImportStage.Checking)?.let { stage = it.copy(done = it.total, bad = bad) }
                }
            },
            onDismiss = ::close,
        )
    }
    return { picker.launch(null) }
}

@Composable
private fun DngSequenceImportSheet(
    stage: DngImportStage,
    failedText: String,
    onImport: (DngSequenceIndexer.FolderListing, DngSequenceChoice, DngFps, DngGapPolicy) -> Unit,
    onDismiss: () -> Unit,
) {
    var selected by remember(stage is DngImportStage.Choose) { mutableStateOf(-1) }
    var fpsIndex by remember(selected) { mutableStateOf(DngFps.CHOICES.indexOf(DngFps.DEFAULT)) }
    var gapIndex by remember(selected) { mutableStateOf(0) }
    val choose = stage as? DngImportStage.Choose
    if (choose != null && selected < 0) {
        selected = choose.choices.indexOfFirst { it.ok != null }
    }
    RitimSheet(
        title = stringResource(R.string.dng_import_title),
        onDismiss = onDismiss,
        size = RitimSheetSize.Tall,
        footer = {
            Spacer(Modifier.weight(1f))
            when (stage) {
                is DngImportStage.Choose -> {
                    val pick = stage.choices.getOrNull(selected)
                    Button(
                        onClick = {
                            val ok = pick?.ok ?: return@Button
                            val fps = if (ok.needsFpsChoice) DngFps.CHOICES[fpsIndex] else ok.fpsOrDefault
                            onImport(stage.listing, pick, fps, GAP_CHOICES[gapIndex])
                        },
                        enabled = pick?.ok != null,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text(stringResource(R.string.dng_import_action)) }
                }
                is DngImportStage.Checking, is DngImportStage.Failed -> Button(
                    onClick = onDismiss,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(stringResource(R.string.dng_import_done)) }
                else -> OutlinedButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (stage) {
                is DngImportStage.Scanning -> {
                    Text(stringResource(R.string.dng_import_indexing, stage.done, stage.total))
                    LinearProgressIndicator(
                        progress = { if (stage.total > 0) stage.done.toFloat() / stage.total else 0f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                is DngImportStage.Importing -> {
                    Text(stringResource(R.string.dng_import_writing))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                is DngImportStage.Failed -> Text(String.format(failedText, stage.message))
                is DngImportStage.Choose -> if (stage.choices.isEmpty()) {
                    Text(stringResource(R.string.dng_import_none))
                } else {
                    stage.choices.forEachIndexed { i, c ->
                        DngChoiceRow(c, selected = i == selected, onSelect = { if (c.ok != null) selected = i })
                    }
                    val pick = stage.choices.getOrNull(selected)?.ok
                    if (pick != null && pick.needsFpsChoice) {
                        Text(stringResource(R.string.dng_import_fps_ask), style = MaterialTheme.typography.titleSmall)
                        AppSegmentedControl(
                            options = DngFps.CHOICES.map { it.label },
                            selectedIndex = fpsIndex,
                            onSelect = { fpsIndex = it },
                            minHeight = 48.dp,
                        )
                    }
                    if (pick != null && (stage.choices.getOrNull(selected)?.missing ?: 0L) > 0L) {
                        Text(stringResource(R.string.dng_gap_policy_title), style = MaterialTheme.typography.titleSmall)
                        AppSegmentedControl(
                            options = GAP_CHOICES.map { stringResource(gapLabelRes(it)) },
                            selectedIndex = gapIndex,
                            onSelect = { gapIndex = it },
                            minHeight = 48.dp,
                        )
                    }
                }
                is DngImportStage.Checking -> {
                    Text(stringResource(R.string.dng_import_imported, stage.result.source.displayOrId))
                    DngSyncLine(stage.result.wav, stage.result.sync)
                    if (stage.bad == null) {
                        Text(stringResource(R.string.dng_import_checking, stage.done, stage.total))
                        LinearProgressIndicator(
                            progress = { if (stage.total > 0) stage.done.toFloat() / stage.total else 0f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else if (stage.bad > 0) {
                        Text(
                            stringResource(R.string.dng_import_bad_frames, stage.bad),
                            color = MaterialTheme.colorScheme.error,
                        )
                    } else {
                        Text(stringResource(R.string.dng_import_check_ok))
                    }
                }
            }
        }
    }
}

@Composable
private fun DngChoiceRow(c: DngSequenceChoice, selected: Boolean, onSelect: () -> Unit) {
    val ok = c.ok
    Row(
        Modifier
            .fillMaxWidth()
            .selectable(selected = selected, enabled = ok != null, role = Role.RadioButton, onClick = onSelect)
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = ok != null)
        Column(Modifier.padding(start = 8.dp).weight(1f)) {
            Text(c.name, fontWeight = FontWeight.SemiBold)
            val parts = ArrayList<String>()
            parts += stringResource(R.string.dng_import_frames, c.frames)
            if (ok != null) {
                parts += "${ok.first.width}×${ok.first.height}"
                parts += stringResource(compressionRes(ok.first.compression))
                parts += ok.fps?.let { "${it.label} fps" } ?: stringResource(R.string.dng_import_fps_unknown)
            }
            Text(
                parts.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (c.missing > 0L) {
                Text(
                    stringResource(R.string.dng_import_missing, c.missing),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            c.wavName?.let {
                Text(
                    stringResource(R.string.dng_import_wav, it),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            when (val p = c.probe) {
                is DngSequenceIndexer.ProbeResult.Failed -> Text(
                    stringResource(R.string.dng_import_unsupported, p.fileName, p.detail),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                is DngSequenceIndexer.ProbeResult.Inconsistent -> Text(
                    stringResource(R.string.dng_import_inconsistent, p.fileName),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                is DngSequenceIndexer.ProbeResult.Ok -> Unit
            }
        }
    }
}

/** The paired WAV's sync line (WP 7.5): the timecode offset, or the "verify sync" hint. */
@Composable
internal fun DngSyncLine(wav: MediaSource?, sync: DngWavSync?) {
    if (wav == null) return
    val text = if (sync != null && sync.fromBwf) {
        stringResource(R.string.dng_wav_synced, wav.displayOrId, String.format(java.util.Locale.US, "%+.3f", sync.offsetSeconds))
    } else {
        stringResource(R.string.dng_wav_verify_sync, wav.displayOrId)
    }
    Text(text, style = MaterialTheme.typography.bodyMedium)
}

internal val GAP_CHOICES = listOf(DngGapPolicy.HOLD, DngGapPolicy.BLACK, DngGapPolicy.SKIP)

internal fun gapLabelRes(p: DngGapPolicy): Int = when (p) {
    DngGapPolicy.HOLD -> R.string.dng_gap_hold
    DngGapPolicy.BLACK -> R.string.dng_gap_black
    DngGapPolicy.SKIP -> R.string.dng_gap_skip
}

internal fun compressionRes(compression: Int): Int = when (compression) {
    1 -> R.string.dng_compression_none
    7 -> R.string.dng_compression_lj92
    else -> R.string.dng_compression_other
}
