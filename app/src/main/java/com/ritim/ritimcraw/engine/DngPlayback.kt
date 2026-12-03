package com.ritim.ritimcraw.engine

/**
 * Kotlin view of rawedit::DngIoStats (feature-expansion WP 7.4): the
 * cumulative counters of one DNG sequence clip read through the native
 * prefetch ring. Times in µs. A playback run reports the DIFFERENCE of two
 * snapshots ([minus]) so the numbers are per run.
 */
data class DngIoStats(
    val opens: Long = 0,
    val openUs: Long = 0,
    val bytesRead: Long = 0,
    val readUs: Long = 0,
    val decodes: Long = 0,
    val decodeUs: Long = 0,
    val hits: Long = 0,
    val misses: Long = 0,
    val wasted: Long = 0,
) {
    operator fun minus(o: DngIoStats) = DngIoStats(
        opens - o.opens, openUs - o.openUs, bytesRead - o.bytesRead, readUs - o.readUs,
        decodes - o.decodes, decodeUs - o.decodeUs, hits - o.hits, misses - o.misses, wasted - o.wasted,
    )

    /** Mean time to open one frame file (the document provider round trip). */
    val openMs: Double get() = if (opens > 0) openUs / 1000.0 / opens else 0.0

    /** Per-stream read speed: bytes per µs is MB/s. */
    val readMBps: Double get() = if (readUs > 0) bytesRead.toDouble() / readUs else 0.0

    /** Mean probe + CFA decode time per frame (engine thread). */
    val decodeMs: Double get() = if (decodes > 0) decodeUs / 1000.0 / decodes else 0.0

    /** Mean frame file size in bytes (0 before the first read). */
    val avgFileBytes: Double get() = if (opens > 0) bytesRead.toDouble() / opens else 0.0

    companion object {
        /** The JNI long[9] order of nativeIoStats. */
        fun fromWire(a: LongArray): DngIoStats? = if (a.size < 9) null else
            DngIoStats(a[0], a[1], a[2], a[3], a[4], a[5], a[6], a[7], a[8])
    }
}

/**
 * The outcome of one DNG playback run: the playback tier for the next run
 * and whether the editor should show the proxy suggestion
 * (R.string.dng_playback_proxy_suggestion). A state model the editor reads;
 * WP 7.6 routes DNG playback through it.
 */
data class DngPlaybackAdvice(
    val playbackMaxDim: Int,
    val suggestProxy: Boolean,
    /** What the IO sustained, all IO threads together (MB/s). */
    val sustainedMBps: Double,
    /** What real-time playback needs: mean file size x fps (MB/s). */
    val requiredMBps: Double,
)

object DngPlaybackAdvisor {
    /** Native read-ahead threads (rawedit::DngPrefetcher, 2 per plan). */
    const val IO_THREADS = 2

    /** Files a run must have read before its speed is trusted. */
    const val MIN_SAMPLE_FILES = 8

    private const val BUDGET_CAP_BYTES = 256L * 1024 * 1024

    /** The ring budget: min(256 MB, maxMemory / 4). */
    fun prefetchBudgetBytes(maxMemory: Long): Long =
        minOf(BUDGET_CAP_BYTES, (maxMemory / 4).coerceAtLeast(0))

    /**
     * The playback tier one step down the preview ladder (source -> 1280 ->
     * 720 -> 480); the lowest tier stays.
     */
    fun lowerTier(maxDim: Int): Int = when {
        maxDim <= 0 -> PreviewTiers.PAUSED_MAX_DIM
        maxDim > PreviewTiers.PLAYBACK_MAX_DIM -> PreviewTiers.PLAYBACK_MAX_DIM
        else -> PreviewQuality.LOW.playbackMaxDim
    }

    /**
     * Compares the run's sustained IO throughput with what [fps] needs. Each
     * read's time already includes the contention of the parallel reads, so
     * IO_THREADS x bytes / (open + read time) is the aggregate the ring
     * delivered. Below the requirement: one tier down and the proxy
     * suggestion. Too few files read: no verdict (the tier stays).
     */
    fun advise(run: DngIoStats, fps: Double, playbackMaxDim: Int): DngPlaybackAdvice {
        val ioUs = run.openUs + run.readUs
        val sustained = if (ioUs > 0) IO_THREADS * run.bytesRead.toDouble() / ioUs else 0.0
        val required = run.avgFileBytes * fps / 1_000_000.0
        val judged = run.opens >= MIN_SAMPLE_FILES && fps > 0 && ioUs > 0
        val tooSlow = judged && sustained < required
        return DngPlaybackAdvice(
            playbackMaxDim = if (tooSlow) lowerTier(playbackMaxDim) else playbackMaxDim,
            suggestProxy = tooSlow,
            sustainedMBps = sustained,
            requiredMBps = required,
        )
    }
}
