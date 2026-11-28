package com.ritim.ritimcraw.ui.library

import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.VideoTree

/**
 * The folder browser's delete-from-disk rules (owner request
 * 2026-11-28: "çöp kutusu doğrudan diskten .mcraw videoyu
 * silebilmeli" — the browser's trash removes the selected DOCUMENTS
 * from the disk, not just library bookkeeping): PURE planning plus a
 * one-method seam, so the batch's real rules run in JVM tests against
 * a strict fake while production rides SAF's
 * DocumentsContract.deleteDocument (the [com.ritim.ritimcraw.export
 * .CinemaDngFolder.deleteChild] precedent, minus the name lookup — the
 * browser's documents already carry their own document URIs).
 *
 * SCOPE — what one deleted document takes with it:
 *  - the FILE: the document itself leaves the disk (unlike the
 *    Library's trash, which never touches the file — this one is
 *    irreversible, which is why the browser's trash confirms first);
 *  - the RECORDS: every library record bound to that document (same
 *    uri or same document id — [VideoTree.sourcesFor]), removed
 *    through the caller's ClipDeletion composition (record + grade +
 *    thumbnail + image-stab analysis — the SAME seam the Library's
 *    trash runs in AppNav);
 *  - the pre-import folder preview PNG (the document-keyed namespace;
 *    a no-op when none was persisted).
 *
 * ORDER — the FILE goes first, the records only after the file really
 * left: a failed file delete (the read-only tree grant's
 * SecurityException) keeps every record alive, because the clip is
 * still on disk and still opens. A record removal that fails after
 * the file went is counted as a failure and leaves a degraded row the
 * refresh pass reports honestly — never a silent half-state.
 *
 * What a delete NEVER touches: the folder TREE grant (other files
 * remain — only the system's own grant release path may drop it),
 * per-document persistable grants (a dead entry self-prunes; the
 * ClipDeletion no-release rule), export history rows (self-contained
 * snapshots — the ClipDeletion contract), and every document that was
 * NOT selected.
 *
 * One bad document never stops the batch (the bulk import's
 * [BulkImportOutcome] contract): each target is tried, failures are
 * counted, and the FIRST error rides the all-failed message.
 */
data class FolderDeleteOutcome(
    val deleted: Int,
    val failed: Int,
    val firstError: Throwable?,
) {
    /**
     * True when the first failure was a write-permission denial — the
     * read-only-grant story (SAF's deleteDocument throws
     * SecurityException). The browser's honest recovery for it is the
     * change-folder button, so the message differs from the generic
     * failure.
     */
    val permissionDenied: Boolean get() = firstError is SecurityException
}

/** One planned deletion: the document plus the record ids bound to it. */
data class FolderDeleteTarget(
    val doc: VideoTree.VideoDocument,
    val sourceIds: List<String>,
)

/**
 * The file-removal seam. Production throws through SAF (a read-only
 * grant throws SecurityException, a refusing provider returns false —
 * the AppNav wiring turns that into an IOException so every failure is
 * an exception here); the JVM fake models the SAME rules (the 08
 * strict-fakes discipline: a fake that always succeeds would hide the
 * read-only-grant break from the tests that are supposed to catch it).
 */
fun interface DocumentRemover {
    /** Deletes the document [uri]; throws on any failure. */
    fun delete(uri: String)
}

object FolderDelete {

    /**
     * Pure: the plan for a batch — each document paired with every
     * library record bound to it ([VideoTree.sourcesFor]: the same uri
     * string, or the same document id through a different SAF entry
     * point — a tree-built URI the earlier OpenDocument pick never
     * spelled). A file the library never imported plans an EMPTY id
     * list: its delete is file-only, exactly the owner's "import
     * edilmemiş dosyaları siler" case.
     */
    fun targets(
        docs: List<VideoTree.VideoDocument>,
        sources: List<MediaSource>,
    ): List<FolderDeleteTarget> = docs.map { doc ->
        FolderDeleteTarget(
            doc = doc,
            sourceIds = VideoTree.sourcesFor(doc.uri, sources).map { it.id },
        )
    }

    /**
     * Runs the plan (scope and order in the file KDoc). [removeRecords]
     * and [cleanupPreview] run ONLY for a target whose file really
     * left — a surviving file keeps its records, its preview and its
     * count out of [FolderDeleteOutcome.deleted]. Returns the batch
     * verdict for the browser's ONE end-of-batch message.
     */
    fun apply(
        targets: List<FolderDeleteTarget>,
        remover: DocumentRemover,
        removeRecords: (ids: List<String>) -> Unit,
        cleanupPreview: (uri: String) -> Unit = {},
    ): FolderDeleteOutcome {
        var deleted = 0
        var failed = 0
        var firstError: Throwable? = null
        for (target in targets) {
            try {
                remover.delete(target.doc.uri)
                // The file is gone: the records and the cached preview
                // are now dead weight — the file-first order above.
                if (target.sourceIds.isNotEmpty()) removeRecords(target.sourceIds)
                cleanupPreview(target.doc.uri)
                deleted++
            } catch (e: Exception) {
                // Counted per target: a failed file OR a failed record
                // removal both leave something the user must see; the
                // batch continues (one bad file never stops it).
                failed++
                if (firstError == null) firstError = e
            }
        }
        return FolderDeleteOutcome(deleted, failed, firstError)
    }
}
