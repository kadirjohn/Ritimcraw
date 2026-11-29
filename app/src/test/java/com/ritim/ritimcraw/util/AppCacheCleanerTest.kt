package com.ritim.ritimcraw.util

import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.export.ExportJob
import com.ritim.ritimcraw.export.State
import com.ritim.ritimcraw.export.Target
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AppCacheCleanerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun totalBytes_and_clear_cover_caches_without_touching_live_or_fallback_exports() {
        val osCache = tmp.newFolder("cache")
        val stabDir = tmp.newFolder("imagestab")
        val thumbDir = tmp.newFolder("thumbnails")
        val exportDir = tmp.newFolder("exports")

        val tmpFile = File(osCache, "tmp.bin").apply { writeBytes(ByteArray(100)) }
        val stabFile = File(stabDir, "fp-v1.ristab").apply { writeBytes(ByteArray(250)) }
        val thumbFile = File(thumbDir, "clip1.png").apply { writeBytes(ByteArray(50)) }

        val liveJob = ExportJob("j-live", "c1", GradeK(), Target.MP4, State.RUNNING, outputName = "live.mp4")
        val fallbackJob = ExportJob("j-fb", "c2", GradeK(), Target.MP4, State.DONE, publishedUri = null, outputName = "fb.mp4")
        val publishedJob = ExportJob("j-pub", "c3", GradeK(), Target.MP4, State.DONE, publishedUri = "content://v/1", outputName = "pub.mp4")

        val liveOut = File(File(exportDir, liveJob.id).apply { mkdirs() }, liveJob.fileName).apply { writeBytes(ByteArray(400)) }
        val fbOut = File(File(exportDir, fallbackJob.id).apply { mkdirs() }, fallbackJob.fileName).apply { writeBytes(ByteArray(300)) }
        val pubOut = File(File(exportDir, publishedJob.id).apply { mkdirs() }, publishedJob.fileName).apply { writeBytes(ByteArray(600)) }

        val targets = AppCacheCleaner.Targets(
            cacheDirs = listOf(osCache),
            imageStabDir = stabDir,
            thumbnailDir = thumbDir,
            exportDir = exportDir,
        )
        val jobs = listOf(liveJob, fallbackJob, publishedJob)

        // Expected reclaimable: 100 (osCache) + 250 (stab) + 50 (thumb) + 600 (published redundant) = 1000
        assertEquals(1000L, AppCacheCleaner.totalBytes(targets, jobs))

        val res = AppCacheCleaner.clear(targets, jobs)
        assertEquals(1000L, res.bytesFreed)
        assertEquals(4, res.filesRemoved)
        assertEquals(0L, AppCacheCleaner.totalBytes(targets, jobs))

        assertFalse(tmpFile.exists())
        assertFalse(stabFile.exists())
        assertFalse(thumbFile.exists())
        assertFalse(pubOut.exists())
        assertTrue(liveOut.exists())
        assertTrue(fbOut.exists())
        assertTrue(osCache.exists())
    }

    @Test
    fun formatSize_formats_mb_and_gb() {
        assertEquals("0 MB", AppCacheCleaner.formatSize(0L))
        assertEquals("0.1 MB", AppCacheCleaner.formatSize(1024L))
        assertEquals("128 MB", AppCacheCleaner.formatSize(128L * 1024L * 1024L))
        assertEquals("1.50 GB", AppCacheCleaner.formatSize((1.5 * 1024 * 1024 * 1024).toLong()))
    }
}
