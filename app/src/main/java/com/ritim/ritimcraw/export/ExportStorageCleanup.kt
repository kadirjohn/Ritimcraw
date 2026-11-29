package com.ritim.ritimcraw.export

import java.io.File

/**
 * Pure JVM-testable storage hygiene for `files/exports/` (Effective Move +
 * Orphan Sweep + Fallback Budget).
 *
 * Why this exists:
 *  - Every finished export is written to `files/exports/<jobId>/<fileName>`
 *    and then copied to MediaStore ([MediaStorePublisher]). Once
 *    [ExportJob.publishedUri] is persisted on the job, [ExportOpen] and
 *    [ExportThumbnails] read from MediaStore directly, and Retry always
 *    re-encodes from the source MCRAW. Keeping the internal copy forever
 *    doubles disk usage (2x footprint).
 *  - [prunePublishedOutput] deletes the internal output file right after
 *    `publishedUri` is confirmed in [ExportStore], preserving `.srt`
 *    sidecars (if any) and never deleting a non-job parent directory.
 *  - [cleanup] removes orphan directories (left behind by `Clear` or
 *    older versions), stale files of FAILED/CANCELLED jobs, redundant
 *    internal copies of already-published DONE jobs, and over-budget
 *    unpublished fallback copies (oldest first). Live jobs (QUEUED /
 *    RUNNING) are NEVER touched.
 */
object ExportStorageCleanup {

    /** Default cap for unpublished fallback copies (publish failed): 2 GiB. */
    const val DEFAULT_MAX_FALLBACK_BYTES: Long = 2L * 1024L * 1024L * 1024L

    data class CleanupResult(
        val filesRemoved: Int,
        val bytesFreed: Long,
    )

    /**
     * Deletes [output] after [job]'s `publishedUri` has been durably stored,
     * and removes its parent directory ONLY when that directory is the
     * job's own per-job folder (`dir.name == job.id`) and is now empty.
     *
     * Leaving a non-empty per-job folder protects timeline `.srt` sidecars;
     * checking `dir.name == job.id` ensures flat test roots (like JUnit's
     * TemporaryFolder) are never deleted.
     */
    fun prunePublishedOutput(job: ExportJob, output: File): Boolean {
        if (!output.exists()) return false
        val deleted = output.delete()
        if (deleted) {
            val parent = output.parentFile
            if (parent != null && parent.name == job.id && parent.isDirectory) {
                val remaining = parent.list()
                if (remaining != null && remaining.isEmpty()) {
                    parent.delete()
                }
            }
        }
        return deleted
    }

    /**
     * Returns the internal export bytes under [exportDir] that can be
     * safely reclaimed right now WITHOUT touching live jobs (QUEUED/RUNNING)
     * or unpublished fallback exports (DONE with blank `publishedUri`).
     */
    fun reclaimableBytes(exportDir: File, jobs: List<ExportJob>): Long =
        planTargets(exportDir, jobs, maxFallbackBytes = Long.MAX_VALUE)
            .sumOf { fileSizeRecursive(it) }

    /**
     * Cleans up [exportDir] against [jobs]:
     *  - Live jobs (QUEUED, RUNNING): untouched.
     *  - Orphan subdirectories (not matching any job id): deleted recursively.
     *  - Legacy flat files in [exportDir]: deleted unless needed by a live
     *    job or an unpublished DONE job.
     *  - FAILED / CANCELLED job dirs: redundant files/partials deleted.
     *  - DONE jobs with non-blank `publishedUri`: redundant [ExportJob.fileName]
     *    and `.partial` files deleted (keeps `.srt` sidecar if present);
     *    empty job dir deleted.
     *  - DONE jobs with blank `publishedUri` (publish failed): kept up to
     *    [maxFallbackBytes] (oldest modified first pruned when over budget).
     */
    fun cleanup(
        exportDir: File,
        jobs: List<ExportJob>,
        maxFallbackBytes: Long = DEFAULT_MAX_FALLBACK_BYTES,
    ): CleanupResult {
        if (!exportDir.exists() || !exportDir.isDirectory) {
            return CleanupResult(filesRemoved = 0, bytesFreed = 0L)
        }
        val targets = planTargets(exportDir, jobs, maxFallbackBytes)
        var removed = 0
        var freed = 0L
        for (target in targets) {
            val res = deleteRecursive(target)
            removed += res.filesRemoved
            freed += res.bytesFreed
        }
        // Remove any job directories that became empty after removing their files.
        val liveIds = jobs.filter { it.state == State.QUEUED || it.state == State.RUNNING }
            .mapTo(HashSet()) { it.id }
        exportDir.listFiles()?.forEach { entry ->
            if (entry.isDirectory && entry.name !in liveIds) {
                val children = entry.list()
                if (children != null && children.isEmpty()) {
                    entry.delete()
                }
            }
        }
        return CleanupResult(filesRemoved = removed, bytesFreed = freed)
    }

    private fun planTargets(
        exportDir: File,
        jobs: List<ExportJob>,
        maxFallbackBytes: Long,
    ): List<File> {
        if (!exportDir.exists() || !exportDir.isDirectory) return emptyList()
        val entries = exportDir.listFiles() ?: return emptyList()
        val byId = jobs.associateBy { it.id }
        val activeOrFallbackFlatNames = jobs.filter { job ->
            job.state == State.QUEUED ||
                job.state == State.RUNNING ||
                (job.state == State.DONE && job.publishedUri.isNullOrBlank())
        }.mapTo(HashSet()) { it.fileName }

        val targets = mutableListOf<File>()
        val fallbackCandidates = mutableListOf<Pair<ExportJob, File>>()

        for (entry in entries) {
            if (entry.isDirectory) {
                val job = byId[entry.name]
                when {
                    job == null -> {
                        // Orphan directory (e.g. after Clear or prior crash/uninstall leftovers).
                        targets.add(entry)
                    }
                    job.state == State.QUEUED || job.state == State.RUNNING -> {
                        // Live job: never touch anything inside.
                    }
                    job.state == State.FAILED || job.state == State.CANCELLED -> {
                        // Failed/cancelled job dir: Retry re-encodes from sourceFd.
                        targets.add(entry)
                    }
                    job.state == State.DONE && !job.publishedUri.isNullOrBlank() -> {
                        // Already published: main output and any partial are redundant.
                        // Preserve .srt sidecar if present.
                        val mainFile = File(entry, job.fileName)
                        if (mainFile.exists()) targets.add(mainFile)
                        val partial = File(entry, job.fileName + ".partial")
                        if (partial.exists()) targets.add(partial)
                    }
                    job.state == State.DONE && job.publishedUri.isNullOrBlank() -> {
                        // Fallback copy: keep newest up to maxFallbackBytes, drop any stale .partial.
                        val partial = File(entry, job.fileName + ".partial")
                        if (partial.exists()) targets.add(partial)
                        val mainFile = File(entry, job.fileName)
                        if (mainFile.exists()) fallbackCandidates.add(job to mainFile)
                    }
                }
            } else if (entry.isFile) {
                if (entry.name !in activeOrFallbackFlatNames) {
                    targets.add(entry)
                }
            }
        }

        if (maxFallbackBytes < Long.MAX_VALUE && fallbackCandidates.isNotEmpty()) {
            // Preserve list order tie-breaker: sort oldest-modified first, newest kept.
            val sortedNewestFirst = fallbackCandidates.sortedWith(
                compareByDescending<Pair<ExportJob, File>> { (_, f) -> f.lastModified() }
            )
            var keptBytes = 0L
            for ((_, file) in sortedNewestFirst) {
                val size = file.length()
                if (keptBytes + size <= maxFallbackBytes) {
                    keptBytes += size
                } else {
                    targets.add(file)
                }
            }
        }
        return targets
    }

    private fun fileSizeRecursive(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        val children = file.listFiles() ?: return 0L
        var sum = 0L
        for (c in children) sum += fileSizeRecursive(c)
        return sum
    }

    private fun deleteRecursive(file: File): CleanupResult {
        if (!file.exists()) return CleanupResult(0, 0L)
        if (file.isFile) {
            val len = file.length()
            return if (file.delete()) CleanupResult(1, len) else CleanupResult(0, 0L)
        }
        var removed = 0
        var freed = 0L
        file.listFiles()?.forEach { child ->
            val res = deleteRecursive(child)
            removed += res.filesRemoved
            freed += res.bytesFreed
        }
        file.delete()
        return CleanupResult(removed, freed)
    }
}
