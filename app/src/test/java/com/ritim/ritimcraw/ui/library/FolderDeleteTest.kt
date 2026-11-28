package com.ritim.ritimcraw.ui.library

import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.VideoTree
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * [FolderDelete] tests (owner request 2026-11-28: "çöp kutusu doğrudan
 * diskten .mcraw videoyu silebilmeli"): the pure plan (records bound by
 * uri OR document id, none for an un-imported file), the run's
 * file-first order (a failed file delete keeps the records), the
 * per-target batch honesty (one bad file never stops the batch, the
 * first error rides the all-failed verdict), and the write-permission
 * denial flag (the read-only grant's SecurityException — the honest
 * "re-pick the folder" recovery).
 *
 * The [StrictRemover] fake models the REAL SAF rules (the 08
 * strict-fakes discipline): a read-only grant throws SecurityException,
 * a refusing provider surfaces as IOException, and an unknown uri
 * fails loudly — never a silent success a green test would hide
 * behind.
 */
class FolderDeleteTest {

    /**
     * Strict fake: uri-keyed documents with per-uri failure knobs. An
     * unknown uri is a failure (the provider did not answer), matching
     * production's non-exception delete() == false mapping.
     */
    private class StrictRemover(
        var documents: Set<String>,
        /** Uris whose provider call throws SecurityException (read-only grant). */
        var denyOn: Set<String> = emptySet(),
        /** Uris whose provider call throws IOException (refused/gone). */
        var failOn: Set<String> = emptySet(),
    ) : DocumentRemover {
        val deleted = mutableListOf<String>()
        override fun delete(uri: String) {
            if (uri in denyOn) throw SecurityException("no write grant for $uri")
            if (uri in failOn) throw IOException("provider refused $uri")
            if (uri !in documents) throw IOException("no document $uri")
            deleted += uri
            documents = documents - uri
        }
    }

    private val deletedRecords = mutableListOf<List<String>>()
    private val cleanedPreviews = mutableListOf<String>()

    private fun source(
        id: String,
        uri: String,
    ) = MediaSource(
        id = id,
        uri = uri,
        fingerprint = "fp-$id",
        kind = SourceKind.MCRAW,
        access = com.ritim.ritimcraw.data.Access.OK,
    )

    private fun doc(name: String) = VideoTree.VideoDocument(
        displayName = name,
        uri = "content://tree/t1/document/d-$name",
    )

    /** A tree-built uri AND a picker-spelled uri for the SAME document id. */
    private val treeUri = "content://x/tree/primary%3AFolder/document/primary%3AFolder%2Fclip.mcraw"
    private val pickerUri = "content://x/document/primary%3AFolder%2Fclip.mcraw"

    // ---- targets (the pure plan) ----

    @Test
    fun an_unimported_document_plans_a_file_only_delete() {
        // The owner's case: the browser lists not-yet-imported files —
        // deleting one takes ONLY the file, no records.
        val plan = FolderDelete.targets(
            listOf(doc("a.mcraw")),
            sources = emptyList(),
        )
        assertEquals(1, plan.size)
        assertEquals(0, plan[0].sourceIds.size)
    }

    @Test
    fun a_document_bound_by_uri_plans_its_record() {
        val a = doc("a.mcraw")
        val plan = FolderDelete.targets(
            listOf(a),
            listOf(source("id-a", a.uri)),
        )
        assertEquals(listOf("id-a"), plan[0].sourceIds)
    }

    @Test
    fun a_document_bound_by_id_only_still_plans_its_record() {
        // The same file picked through ACTION_OPEN_DOCUMENT (a picker
        // uri) and enumerated through the tree grant: different uri
        // STRINGS, the SAME document id — both bind.
        val plan = FolderDelete.targets(
            listOf(VideoTree.VideoDocument("clip.mcraw", treeUri)),
            listOf(source("id-1", pickerUri)),
        )
        assertEquals(listOf("id-1"), plan[0].sourceIds)
    }

    @Test
    fun other_documents_records_are_never_planned() {
        val plan = FolderDelete.targets(
            listOf(doc("a.mcraw")),
            listOf(source("id-b", doc("b.mcraw").uri)),
        )
        assertTrue(plan[0].sourceIds.isEmpty())
    }

    // ---- apply (the run) ----

    @Test
    fun a_successful_delete_removes_file_records_and_preview_in_order() {
        val a = doc("a.mcraw")
        val target = FolderDelete.targets(listOf(a), listOf(source("id-a", a.uri)))[0]
        val remover = StrictRemover(setOf(a.uri))

        val outcome = FolderDelete.apply(
            listOf(target),
            remover,
            removeRecords = { ids -> deletedRecords += ids },
            cleanupPreview = { uri -> cleanedPreviews += uri },
        )

        assertEquals(FolderDeleteOutcome(1, 0, null), outcome)
        assertEquals(listOf(a.uri), remover.deleted)
        assertEquals(listOf(listOf("id-a")), deletedRecords)
        assertEquals(listOf(a.uri), cleanedPreviews)
    }

    @Test
    fun a_failed_file_delete_keeps_the_records_and_the_preview() {
        // The read-only tree grant: SecurityException on the file
        // delete. The clip is STILL on disk and still opens — removing
        // its record would be a lie, so nothing downstream runs.
        val a = doc("a.mcraw")
        val target = FolderDelete.targets(listOf(a), listOf(source("id-a", a.uri)))[0]
        val remover = StrictRemover(setOf(a.uri), denyOn = setOf(a.uri))

        val outcome = FolderDelete.apply(
            listOf(target),
            remover,
            removeRecords = { ids -> deletedRecords += ids },
            cleanupPreview = { uri -> cleanedPreviews += uri },
        )

        assertEquals(0, outcome.deleted)
        assertEquals(1, outcome.failed)
        assertTrue(outcome.permissionDenied)
        assertTrue(deletedRecords.isEmpty())
        assertTrue(cleanedPreviews.isEmpty())
        // The file survived the attempt.
        assertTrue(a.uri in remover.documents)
    }

    @Test
    fun one_bad_document_never_stops_the_batch() {
        // The bulk import's contract: failures are per-target, the
        // batch continues, and the verdict counts both sides.
        val good = doc("good.mcraw")
        val bad = doc("bad.mcraw")
        val targets = FolderDelete.targets(
            listOf(good, bad),
            listOf(source("id-good", good.uri)),
        )
        val remover = StrictRemover(setOf(good.uri), failOn = setOf(bad.uri))

        val outcome = FolderDelete.apply(
            targets,
            remover,
            removeRecords = { ids -> deletedRecords += ids },
        )

        assertEquals(1, outcome.deleted)
        assertEquals(1, outcome.failed)
        assertEquals(listOf(good.uri), remover.deleted)
        assertEquals(listOf(listOf("id-good")), deletedRecords)
    }

    @Test
    fun an_all_failed_batch_carries_the_first_error() {
        val a = doc("a.mcraw")
        val b = doc("b.mcraw")
        val targets = FolderDelete.targets(listOf(a, b), emptyList())
        val remover = StrictRemover(emptySet())

        val outcome = FolderDelete.apply(
            targets,
            remover,
            removeRecords = { deletedRecords += it },
        )

        assertEquals(0, outcome.deleted)
        assertEquals(2, outcome.failed)
        // The FIRST failure is the message's cause (the import summary's
        // own shape).
        assertEquals("no document ${a.uri}", outcome.firstError?.message)
        assertFalse(outcome.permissionDenied)
    }

    @Test
    fun a_record_removal_failure_after_the_file_left_counts_as_failed() {
        // The file went, then ClipDeletion threw: the target is a
        // failure (something is still recorded for a file that no
        // longer exists) — never a silent half-state.
        val a = doc("a.mcraw")
        val target = FolderDelete.targets(listOf(a), listOf(source("id-a", a.uri)))[0]
        val remover = StrictRemover(setOf(a.uri))

        val outcome = FolderDelete.apply(
            listOf(target),
            remover,
            removeRecords = { throw IllegalStateException("store write failed") },
        )

        assertEquals(0, outcome.deleted)
        assertEquals(1, outcome.failed)
        assertFalse(outcome.permissionDenied)
        // The file IS gone though — the honest state is a degraded
        // record the refresh pass reports, which is the caller's story.
        assertTrue(a.uri !in remover.documents)
    }
}
