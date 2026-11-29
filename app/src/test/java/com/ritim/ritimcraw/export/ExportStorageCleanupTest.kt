package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.GradeK
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ExportStorageCleanupTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun job(
        id: String,
        state: State,
        publishedUri: String? = null,
        outputName: String? = null,
    ) = ExportJob(
        id = id,
        sourceId = "clip-$id",
        snapshot = GradeK(),
        target = Target.MP4,
        state = state,
        publishedUri = publishedUri,
        outputName = outputName,
    )

    @Test
    fun prune_published_output_deletes_file_and_empty_job_dir() {
        val exportDir = tmp.newFolder("exports")
        val j = job("j1", State.DONE, publishedUri = "content://media/external/video/1", outputName = "out.mp4")
        val jobDir = File(exportDir, j.id).apply { mkdirs() }
        val file = File(jobDir, j.fileName).apply { writeBytes(ByteArray(128)) }

        assertTrue(ExportStorageCleanup.prunePublishedOutput(j, file))
        assertFalse(file.exists())
        assertFalse(jobDir.exists())
    }

    @Test
    fun prune_published_output_keeps_non_empty_job_dir_with_srt_and_never_deletes_flat_root() {
        val exportDir = tmp.newFolder("exports")
        val j = job("j1", State.DONE, publishedUri = "content://media/external/video/1", outputName = "Trip.mp4")
        val jobDir = File(exportDir, j.id).apply { mkdirs() }
        val file = File(jobDir, "Trip.mp4").apply { writeBytes(ByteArray(64)) }
        val srt = File(jobDir, "Trip.srt").apply { writeText("1\n00:00:00,000 --> 00:00:01,000\nHi") }

        assertTrue(ExportStorageCleanup.prunePublishedOutput(j, file))
        assertFalse(file.exists())
        assertTrue(srt.exists())
        assertTrue(jobDir.exists())

        // Flat layout root must never be deleted even when empty of this file.
        val flat = File(exportDir, "flat.mp4").apply { writeBytes(ByteArray(16)) }
        assertTrue(ExportStorageCleanup.prunePublishedOutput(job("j2", State.DONE), flat))
        assertFalse(flat.exists())
        assertTrue(exportDir.exists())
    }

    @Test
    fun cleanup_protects_live_and_unpublished_fallback_but_removes_orphans_failed_and_published() {
        val exportDir = tmp.newFolder("exports")

        val queued = job("q1", State.QUEUED, outputName = "q.mp4")
        val running = job("r1", State.RUNNING, outputName = "r.mp4")
        val donePublished = job("d1", State.DONE, publishedUri = "content://video/10", outputName = "pub.mp4")
        val doneFallback = job("d2", State.DONE, publishedUri = null, outputName = "fb.mp4")
        val failed = job("f1", State.FAILED, outputName = "fail.mp4")
        val cancelled = job("c1", State.CANCELLED, outputName = "can.mp4")

        val qFile = File(File(exportDir, queued.id).apply { mkdirs() }, queued.fileName).apply { writeBytes(ByteArray(100)) }
        val rFile = File(File(exportDir, running.id).apply { mkdirs() }, running.fileName).apply { writeBytes(ByteArray(100)) }
        val pubDir = File(exportDir, donePublished.id).apply { mkdirs() }
        val pubFile = File(pubDir, donePublished.fileName).apply { writeBytes(ByteArray(500)) }
        val fbDir = File(exportDir, doneFallback.id).apply { mkdirs() }
        val fbFile = File(fbDir, doneFallback.fileName).apply { writeBytes(ByteArray(300)) }
        val fbPartial = File(fbDir, doneFallback.fileName + ".partial").apply { writeBytes(ByteArray(50)) }
        val failFile = File(File(exportDir, failed.id).apply { mkdirs() }, failed.fileName + ".partial").apply { writeBytes(ByteArray(200)) }
        val canFile = File(File(exportDir, cancelled.id).apply { mkdirs() }, cancelled.fileName).apply { writeBytes(ByteArray(150)) }
        val orphanFile = File(File(exportDir, "orphan-job").apply { mkdirs() }, "old.mp4").apply { writeBytes(ByteArray(400)) }
        val flatOrphan = File(exportDir, "old-flat.mp4").apply { writeBytes(ByteArray(70)) }

        val jobs = listOf(queued, running, donePublished, doneFallback, failed, cancelled)
        assertEquals(500L + 50L + 200L + 150L + 400L + 70L, ExportStorageCleanup.reclaimableBytes(exportDir, jobs))

        val res = ExportStorageCleanup.cleanup(exportDir, jobs)
        assertEquals(6, res.filesRemoved)
        assertEquals(1370L, res.bytesFreed)

        assertTrue(qFile.exists())
        assertTrue(rFile.exists())
        assertTrue(fbFile.exists())
        assertFalse(fbPartial.exists())
        assertFalse(pubFile.exists())
        assertFalse(pubDir.exists())
        assertFalse(failFile.exists())
        assertFalse(canFile.exists())
        assertFalse(orphanFile.exists())
        assertFalse(flatOrphan.exists())
    }

    @Test
    fun cleanup_enforces_fallback_budget_oldest_first() {
        val exportDir = tmp.newFolder("exports")
        val oldJob = job("old", State.DONE, publishedUri = null, outputName = "old.mp4")
        val midJob = job("mid", State.DONE, publishedUri = null, outputName = "mid.mp4")
        val newJob = job("new", State.DONE, publishedUri = null, outputName = "new.mp4")

        val fOld = File(File(exportDir, oldJob.id).apply { mkdirs() }, oldJob.fileName).apply {
            writeBytes(ByteArray(100))
            setLastModified(1_000L)
        }
        val fMid = File(File(exportDir, midJob.id).apply { mkdirs() }, midJob.fileName).apply {
            writeBytes(ByteArray(100))
            setLastModified(2_000L)
        }
        val fNew = File(File(exportDir, newJob.id).apply { mkdirs() }, newJob.fileName).apply {
            writeBytes(ByteArray(100))
            setLastModified(3_000L)
        }

        val res = ExportStorageCleanup.cleanup(
            exportDir,
            listOf(oldJob, midJob, newJob),
            maxFallbackBytes = 200L,
        )
        assertEquals(1, res.filesRemoved)
        assertEquals(100L, res.bytesFreed)
        assertFalse(fOld.exists())
        assertTrue(fMid.exists())
        assertTrue(fNew.exists())
    }
}
