package com.ritim.ritimcraw.util

import com.ritim.ritimcraw.engine.ImageStabCache
import com.ritim.ritimcraw.export.ExportJob
import com.ritim.ritimcraw.export.ExportStorageCleanup
import java.io.File
import java.util.Locale

/**
 * Pure JVM-testable app cache inventory & cleaner used by Settings ->
 * Storage & device ("Clear cache").
 *
 * Scope (regenerable or safely duplicated data ONLY — never user projects,
 * grades, sources, LUTs, gyros, gallery exports, or live export jobs):
 *  - OS cache dirs (`context.cacheDir`, optional `externalCacheDir`);
 *  - Image stabilization analysis cache (`files/cache/imagestab`);
 *  - Clip thumbnail cache (`files/thumbnails`);
 *  - Reclaimable internal export leftovers in `files/exports` (orphans,
 *    failed/cancelled leftovers, and already-published internal copies —
 *    never active QUEUED/RUNNING jobs or unpublished fallback exports).
 */
object AppCacheCleaner {

    data class Targets(
        val cacheDirs: List<File>,
        val imageStabDir: File,
        val thumbnailDir: File,
        val exportDir: File,
    )

    data class ClearResult(
        val bytesFreed: Long,
        val filesRemoved: Int,
    )

    fun totalBytes(targets: Targets, exportJobs: List<ExportJob>): Long {
        var total = 0L
        for (dir in targets.cacheDirs) {
            total += dirSizeBytes(dir)
        }
        total += ImageStabCache(targets.imageStabDir).sizeBytes()
        total += dirSizeBytes(targets.thumbnailDir)
        total += ExportStorageCleanup.reclaimableBytes(targets.exportDir, exportJobs)
        return total
    }

    fun clear(targets: Targets, exportJobs: List<ExportJob>): ClearResult {
        var bytesFreed = 0L
        var filesRemoved = 0

        for (dir in targets.cacheDirs) {
            val (r, b) = clearDirContents(dir)
            filesRemoved += r
            bytesFreed += b
        }

        val stabBytes = ImageStabCache(targets.imageStabDir).sizeBytes()
        val stabRemoved = ImageStabCache(targets.imageStabDir).clear()
        if (stabRemoved > 0) {
            filesRemoved += stabRemoved
            bytesFreed += stabBytes
        }

        val (thumbRemoved, thumbBytes) = clearDirContents(targets.thumbnailDir)
        filesRemoved += thumbRemoved
        bytesFreed += thumbBytes

        val exportRes = ExportStorageCleanup.cleanup(
            exportDir = targets.exportDir,
            jobs = exportJobs,
            maxFallbackBytes = Long.MAX_VALUE,
        )
        filesRemoved += exportRes.filesRemoved
        bytesFreed += exportRes.bytesFreed

        return ClearResult(bytesFreed = bytesFreed, filesRemoved = filesRemoved)
    }

    /** Human-readable size for Settings UI hints & snackbars. */
    fun formatSize(bytes: Long): String {
        if (bytes <= 0L) return "0 MB"
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) {
            String.format(Locale.US, "%.2f GB", mb / 1024.0)
        } else if (mb >= 10.0) {
            String.format(Locale.US, "%.0f MB", mb)
        } else {
            String.format(Locale.US, "%.1f MB", mb.coerceAtLeast(0.1))
        }
    }

    private fun dirSizeBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        var sum = 0L
        dir.listFiles()?.forEach { child ->
            sum += dirSizeBytes(child)
        }
        return sum
    }

    private fun clearDirContents(dir: File): Pair<Int, Long> {
        if (!dir.exists() || !dir.isDirectory) return 0 to 0L
        var removed = 0
        var freed = 0L
        dir.listFiles()?.forEach { child ->
            val (r, b) = deleteEntry(child)
            removed += r
            freed += b
        }
        return removed to freed
    }

    private fun deleteEntry(entry: File): Pair<Int, Long> {
        if (!entry.exists()) return 0 to 0L
        if (entry.isFile) {
            val len = entry.length()
            return if (entry.delete()) 1 to len else 0 to 0L
        }
        var removed = 0
        var freed = 0L
        entry.listFiles()?.forEach { child ->
            val (r, b) = deleteEntry(child)
            removed += r
            freed += b
        }
        entry.delete()
        return removed to freed
    }
}
