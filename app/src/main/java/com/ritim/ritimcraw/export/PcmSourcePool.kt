package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.timeline.PcmBlockSource

/** What a probe of a source's audio track knows (cheap: container header only). */
data class AudioTrackInfo(
    val sampleRateHz: Int,
    val channels: Int,
    val frameCount: Long,
) {
    init {
        require(sampleRateHz > 0) { "rate must be > 0 (AUD-06)" }
        require(channels > 0) { "channels must be > 0" }
        require(frameCount >= 0) { "frameCount must be >= 0" }
    }
}

/**
 * Bounded decoder pool (WP 4.2): at most [maxOpen] decoders alive at once, however
 * many sources the timeline places. The mixer holds LAZY HANDLES ([handle]) whose
 * metadata comes from the cheap probe; a decoder is opened on a handle's first
 * read, kept in LRU order, and the least-recently-used one is CLOSED when a new one
 * is needed beyond the limit. A later read on an evicted source reopens it (the
 * [DecodedPcmSource] then seeks to where it is asked). The export mixes in time
 * order, so a source is normally used in one contiguous stretch and eviction costs
 * one reopen per source, not per block.
 *
 * FAILURE MODEL (never fails the export): a source whose decoder cannot be opened,
 * or that throws while reading, is marked FAILED — its handle reads SILENCE from then
 * on, ONE warning goes to [onWarning], and it is never retried. Sources without an
 * audio track have no handle (null from [handle]) — the plan skips them honestly.
 *
 * Single-threaded (the export's mixing thread).
 */
class PcmSourcePool(
    private val maxOpen: Int = 3,
    private val probe: (String) -> AudioTrackInfo?,
    private val factory: (String) -> ClosablePcmBlockSource,
    private val onWarning: (String) -> Unit = {},
) : AutoCloseable {

    init {
        require(maxOpen >= 1) { "maxOpen must be >= 1" }
    }

    private val open = LinkedHashMap<String, ClosablePcmBlockSource>(8, 0.75f, true)
    private val failed = LinkedHashSet<String>()
    private var closed = false

    /** Decoders closed to make room (diagnostics / tests). */
    var evictions = 0
        private set

    /** Sources that failed to open or died mid-read. */
    val failedSources: Set<String> get() = failed

    /** The lazy handle for [sourceId], or null when the source has no readable audio track. */
    fun handle(sourceId: String): PcmBlockSource? {
        val info = probe(sourceId) ?: return null
        return Handle(sourceId, info)
    }

    /**
     * Opens [sourceId]'s decoder once and releases it again: true when it opened.
     * A failure records the warning and marks the source failed (silent from then on).
     */
    fun preflight(sourceId: String): Boolean {
        if (sourceId in failed) return false
        if (probe(sourceId) == null) return false
        val src = acquire(sourceId) ?: return false
        open.remove(sourceId)
        src.closeQuietly()
        return true
    }

    private fun acquire(sourceId: String): ClosablePcmBlockSource? {
        if (closed || sourceId in failed) return null
        open[sourceId]?.let { return it } // access-ordered: a hit refreshes recency
        while (open.size >= maxOpen) {
            val eldest = open.entries.first()
            open.remove(eldest.key)
            eldest.value.closeQuietly()
            evictions++
        }
        return try {
            factory(sourceId).also { open[sourceId] = it }
        } catch (e: Throwable) {
            fail(sourceId, "the audio decoder could not be opened", e)
            null
        }
    }

    private fun fail(sourceId: String, what: String, e: Throwable) {
        failed.add(sourceId)
        onWarning("audio source $sourceId: $what (${e.message ?: e.javaClass.simpleName}) — rendered as silence")
    }

    private inner class Handle(
        private val sourceId: String,
        info: AudioTrackInfo,
    ) : PcmBlockSource {
        override val sampleRateHz = info.sampleRateHz
        override val channels = info.channels
        override val frameCount = info.frameCount

        override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
            val src = acquire(sourceId)
            if (src == null) {
                java.util.Arrays.fill(out, outOffset, outOffset + frames * channels, 0f)
                return
            }
            try {
                src.read(sourceSampleStart, frames, out, outOffset)
            } catch (e: Throwable) {
                open.remove(sourceId)
                src.closeQuietly()
                fail(sourceId, "the audio decoder failed while reading", e)
                java.util.Arrays.fill(out, outOffset, outOffset + frames * channels, 0f)
            }
        }
    }

    /** Closes every open decoder; later reads are silent. Idempotent. */
    override fun close() {
        closed = true
        val all = open.values.toList()
        open.clear()
        for (s in all) s.closeQuietly()
    }

    private fun AutoCloseable.closeQuietly() {
        try {
            close()
        } catch (_: Throwable) {
        }
    }
}
