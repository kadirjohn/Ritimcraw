package com.ritim.ritimcraw.engine

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import com.ritim.ritimcraw.data.DngFps
import com.ritim.ritimcraw.data.DngGapPolicy
import com.ritim.ritimcraw.data.DngIndexEntry
import com.ritim.ritimcraw.data.DngSequenceIndex

/**
 * Indexes a DNG / CinemaDNG folder picked through SAF (feature-expansion
 * WP 7.3). The flow the import UI (WP 7.6) drives:
 *
 *  1. [openTreeIntent] → the user picks a folder → [persist] keeps the
 *     read grant across restarts;
 *  2. [list] runs ONE child-documents query (DOCUMENT_ID, DISPLAY_NAME,
 *     MIME_TYPE, SIZE, LAST_MODIFIED) and [scan] groups the names with the
 *     pure model ([DngSequence.groupFolder]: name rule, gaps, duplicates,
 *     WAV pairing) — several sequences → the user picks a candidate;
 *  3. [probe] reads the first, middle and last frame header ([NativeSource.probeDng])
 *     and checks they share one shape (size, bit depth, CFA, compression);
 *     the result carries the fps resolution ([DngFps.fromTag], else ask the
 *     user: 24 by default) and the first frame's timecode;
 *  4. [buildIndex] makes the [DngSequenceIndex] the caller writes to
 *     `sources/<sourceId>/dngseq.idx`;
 *  5. [fullScan] probes every frame in the background (cancellable) and
 *     reports the frames whose shape differs from the first.
 *
 * Blocking calls: run them off the main thread.
 */
class DngSequenceIndexer(private val resolver: ContentResolver) {

    /** One child document of the picked folder. */
    data class Doc(val docId: String, val name: String, val mime: String, val size: Long, val mtimeMs: Long)

    /** The folder listing plus its grouping. */
    data class FolderListing(val treeUri: Uri, val docs: List<Doc>, val scan: DngFolderScan) {
        private val byName: Map<String, Doc> = docs.associateBy { it.name }
        fun doc(name: String): Doc? = byName[name]
    }

    /** [probe]'s verdict on a candidate. */
    sealed interface ProbeResult {
        data class Ok(
            val first: DngProbeK,
            val fps: DngFps?,
            val timecode: ByteArray?,
            /** ReelName (51081) of the first frame; blank when absent (WP 7.5). */
            val reelName: String = "",
        ) : ProbeResult {
            /** fps to use when the tag is absent and the user has not chosen yet. */
            val fpsOrDefault: DngFps get() = fps ?: DngFps.DEFAULT
            val needsFpsChoice: Boolean get() = fps == null
        }

        /** The frame could not be probed (unsupported compression, LinearRaw, unreadable ...). */
        data class Failed(val fileName: String, val detail: String) : ProbeResult

        /** Sampled frames disagree on size / bit depth / CFA / compression. */
        data class Inconsistent(val fileName: String, val expected: DngProbeK, val found: DngProbeK) : ProbeResult
    }

    /** Persists the picked tree's read grant (takePersistableUriPermission). */
    fun persist(treeUri: Uri) {
        resolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** Lists the tree's direct children in ONE query and groups them. */
    fun list(treeUri: Uri): FolderListing {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri, DocumentsContract.getTreeDocumentId(treeUri),
        )
        val docs = ArrayList<Doc>()
        resolver.query(children, PROJECTION, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val mime = c.getString(2).orEmpty()
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                docs.add(
                    Doc(
                        docId = c.getString(0) ?: continue,
                        name = c.getString(1).orEmpty(),
                        mime = mime,
                        size = if (c.isNull(3)) -1L else c.getLong(3),
                        mtimeMs = if (c.isNull(4)) 0L else c.getLong(4),
                    ),
                )
            }
        }
        return FolderListing(treeUri, docs, scan(docs.map { it.name }))
    }

    /** Probes the candidate's first, middle and last frame. */
    fun probe(listing: FolderListing, candidate: DngSequenceCandidate): ProbeResult {
        val frames = candidate.frames?.frames
            ?: return ProbeResult.Failed(candidate.prefix, candidate.error?.message ?: "not a sequence")
        val picks = listOf(0, frames.size / 2, frames.size - 1).distinct()
        var first: DngProbeK? = null
        for (i in picks) {
            val name = frames[i].fileName
            val p = when (val r = probeName(listing, name)) {
                is ProbeOutcome.Fail -> return ProbeResult.Failed(name, r.detail)
                is ProbeOutcome.Ok -> r.probe
            }
            val f = first
            if (f == null) first = p else if (!f.sameShape(p)) return ProbeResult.Inconsistent(name, f, p)
        }
        val f = first!!
        val reel = listing.doc(frames[0].fileName)?.let { d ->
            runCatching {
                resolver.openFileDescriptor(DocumentsContract.buildDocumentUriUsingTree(listing.treeUri, d.docId), "r")
                    ?.use { NativeSource.probeDngReelName(it.fd) }
            }.getOrNull()
        }.orEmpty()
        return ProbeResult.Ok(f, DngFps.fromTag(f.hasFrameRate, f.frameRateNum, f.frameRateDen), f.timeCodes, reel)
    }

    /**
     * The index for [candidate]: entries in frame-number order with their
     * document ids, sizes and mtimes, the probed shape, [fps] and [gapPolicy].
     */
    fun buildIndex(
        listing: FolderListing,
        candidate: DngSequenceCandidate,
        probe: ProbeResult.Ok,
        fps: DngFps,
        gapPolicy: DngGapPolicy = DngGapPolicy.HOLD,
    ): DngSequenceIndex {
        val frames = requireNotNull(candidate.frames) { "candidate has no frames" }.frames
        val wavName = (candidate.wav as? WavBinding.One)?.name
        return DngSequenceIndex(
            treeUri = listing.treeUri.toString(),
            entries = frames.map { f ->
                val d = requireNotNull(listing.doc(f.fileName)) { "no document for ${f.fileName}" }
                DngIndexEntry(f.frameNumber, d.docId, d.size, d.mtimeMs)
            },
            fpsNum = fps.num,
            fpsDen = fps.den,
            width = probe.first.width,
            height = probe.first.height,
            cfa = probe.first.cfa,
            compression = probe.first.compression,
            bitsPerSample = probe.first.bitsPerSample,
            timecode = probe.timecode,
            gapPolicy = gapPolicy,
            wavDocId = wavName?.let { listing.doc(it)?.docId }.orEmpty(),
        )
    }

    /**
     * Probes every frame of [index] against its stored shape. Cancellable:
     * stops (returning what it found so far) when [isCancelled] answers true
     * or the thread is interrupted. Returns the indices of frames that are
     * unreadable or differ in shape; [onProgress] gets (done, total).
     */
    fun fullScan(
        index: DngSequenceIndex,
        isCancelled: () -> Boolean = { false },
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): List<Int> {
        val provider = DngSequenceFdProvider.forIndex(resolver, index)
        val bad = ArrayList<Int>()
        for (i in 0 until provider.count) {
            if (isCancelled() || Thread.currentThread().isInterrupted) break
            val fd = provider.openFrame(i)
            if (fd < 0) {
                bad.add(i)
            } else {
                val r = try { NativeSource.probeDng(fd) } finally { closeFd(fd) }
                val p = r.value
                if (p == null || p.width != index.width || p.height != index.height || p.cfa != index.cfa ||
                    p.compression != index.compression || p.bitsPerSample != index.bitsPerSample
                ) {
                    bad.add(i)
                }
            }
            onProgress(i + 1, provider.count)
        }
        return bad
    }

    private sealed interface ProbeOutcome {
        data class Ok(val probe: DngProbeK) : ProbeOutcome
        data class Fail(val detail: String) : ProbeOutcome
    }

    private fun probeName(listing: FolderListing, name: String): ProbeOutcome {
        val doc = listing.doc(name) ?: return ProbeOutcome.Fail("missing from the folder listing")
        val uri = DocumentsContract.buildDocumentUriUsingTree(listing.treeUri, doc.docId)
        return try {
            resolver.openFileDescriptor(uri, "r")?.use { pfd ->
                val r = NativeSource.probeDng(pfd.fd)
                r.value?.let { ProbeOutcome.Ok(it) } ?: ProbeOutcome.Fail(r.detail)
            } ?: ProbeOutcome.Fail("cannot open")
        } catch (e: Exception) {
            ProbeOutcome.Fail(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun closeFd(fd: Int) {
        try {
            android.os.ParcelFileDescriptor.adoptFd(fd).close()
        } catch (_: java.io.IOException) {
        }
    }

    companion object {
        val PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )

        /** The folder picker (ACTION_OPEN_DOCUMENT_TREE) with a persistable read grant. */
        fun openTreeIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
        )

        /** Pure grouping of a folder's names (the testable half of [list]). */
        fun scan(names: List<String>): DngFolderScan = DngSequence.groupFolder(names)
    }
}
