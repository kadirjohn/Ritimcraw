package com.ritim.ritimcraw.data.timeline

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch

/** What [RetimeAudioCache.ensure] renders: the spec and how to open the clip's source. */
class RetimeJob(
    val spec: RetimeSpec,
    /** Opens the clip's source at its OWN rate (closed after the render when AutoCloseable); null = unavailable. */
    val openSource: () -> PcmBlockSource?,
    val progress: (Float) -> Unit = {},
)

/** The retimed-audio cache (plan WP 4.3, D6): timeline-axis PCM per [RetimeKey]. */
interface RetimeAudioCache {
    /** The rendered PCM when ready (rate/channels of the key, sample 0 = the spec's first output sample), else null. */
    fun lookup(key: RetimeKey): PcmBlockSource?

    /** Renders [job] in the background unless it is ready or already running (then that job). */
    fun ensure(key: RetimeKey, job: RetimeJob): Job
}

/**
 * The on-disk cache: `<dir>/<key.stem>.f32` (interleaved little-endian float32)
 * plus `<key.stem>.json` (format header), where `dir` is
 * `projects/<pid>/cache/retime`. Written to a temp file and renamed, so a
 * reader never sees a partial file. A lookup refreshes the file's mtime (the
 * 30-day cleanup's clock, [RetimeCacheCleanup]). One instance per directory
 * ([forDir]): preview and export share it, a key renders once.
 */
class FileRetimeAudioCache private constructor(val dir: File) : RetimeAudioCache {

    private val ready = ConcurrentHashMap<String, PcmBlockSource>()
    private val running = ConcurrentHashMap<String, Job>()
    private val scope = CoroutineScope(SupervisorJob() + renderDispatcher)

    override fun lookup(key: RetimeKey): PcmBlockSource? {
        val stem = key.stem
        ready[stem]?.let { return it }
        val pcm = File(dir, "$stem.f32")
        val head = File(dir, "$stem.json")
        if (!pcm.isFile || !head.isFile) return null
        val frames = readFrames(head) ?: return null
        val bytes = frames * key.channels * 4L
        if (pcm.length() != bytes || bytes > Int.MAX_VALUE) return null
        val buf = RandomAccessFile(pcm, "r").use { raf ->
            raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        }
        val now = System.currentTimeMillis()
        pcm.setLastModified(now)
        head.setLastModified(now)
        val src = MappedFloatSource(key.sampleRate, key.channels, frames, buf)
        return ready.putIfAbsent(stem, src) ?: src
    }

    override fun ensure(key: RetimeKey, job: RetimeJob): Job {
        val stem = key.stem
        running[stem]?.let { if (it.isActive) return it }
        if (lookup(key) != null) return Job().also { it.complete() }
        val launched = scope.launch {
            try {
                if (lookup(key) == null) render(key, job)
            } finally {
                running.remove(stem, coroutineContext[Job])
            }
        }
        return running.putIfAbsent(stem, launched)?.also { launched.cancel() } ?: launched
    }

    private fun render(key: RetimeKey, job: RetimeJob) {
        val raw = job.openSource() ?: return
        dir.mkdirs()
        val stem = key.stem
        val tmp = File(dir, "$stem.f32.tmp")
        try {
            val src = RetimeAudio.adapt(raw, key.sampleRate, key.channels)
            var frames = 0L
            BufferedOutputStream(FileOutputStream(tmp), 1 shl 16).use { os ->
                val bb = ByteBuffer.allocate(4096 * key.channels * 4).order(ByteOrder.LITTLE_ENDIAN)
                RetimeAudioRenderer(src, job.spec).render(
                    { buf, off, n ->
                        var i = off
                        var left = n * key.channels
                        while (left > 0) {
                            bb.clear()
                            val m = minOf(left, bb.capacity() / 4)
                            for (j in 0 until m) bb.putFloat(buf[i++])
                            os.write(bb.array(), 0, m * 4)
                            left -= m
                        }
                        frames += n
                    },
                    job.progress,
                )
            }
            val head = File(dir, "$stem.json.tmp")
            head.writeText(
                "{\"v\":1,\"rate\":${key.sampleRate},\"channels\":${key.channels},\"frames\":$frames," +
                    "\"algo\":\"${key.algo}\",\"source\":${quote(key.sourceId)}," +
                    "\"src\":[${key.srcStartSample},${key.srcEndSample}],\"map\":\"${key.timeMapHash}\"}",
            )
            val pcm = File(dir, "$stem.f32")
            if (!tmp.renameTo(pcm) || !head.renameTo(File(dir, "$stem.json"))) {
                pcm.delete()
                head.delete()
            }
        } finally {
            tmp.delete()
            (raw as? AutoCloseable)?.let { runCatching { it.close() } }
        }
    }

    private fun readFrames(head: File): Long? = runCatching {
        Regex("\"frames\":(\\d+)").find(head.readText())?.groupValues?.get(1)?.toLong()
    }.getOrNull()

    private fun quote(s: String): String =
        "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    companion object {
        private val instances = ConcurrentHashMap<String, FileRetimeAudioCache>()

        /** One render thread for all caches (an offline stretch is CPU work; preview keeps its cores). */
        private val renderDispatcher = Executors.newSingleThreadExecutor { r ->
            Thread(r, "ritimcraw-retime-audio").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        }.asCoroutineDispatcher()

        /** The shared cache of [dir] (`projects/<pid>/cache/retime`). */
        fun forDir(dir: File): FileRetimeAudioCache =
            instances.computeIfAbsent(dir.absoluteFile.path) {
                FileRetimeAudioCache(dir.absoluteFile).also { c ->
                    // The 30-day sweep, once per directory per process, off the caller's thread.
                    c.scope.launch { runCatching { RetimeCacheCleanup.cleanup(c.dir) } }
                }
            }

        /** `projects/<pid>/cache/retime` under the app's files dir. */
        fun dirFor(filesDir: File, projectId: String): File =
            File(File(File(File(filesDir, "projects"), projectId), "cache"), "retime")
    }
}

/** A read-only mapped cache file as a [PcmBlockSource] (absolute reads: safe from any thread). */
private class MappedFloatSource(
    override val sampleRateHz: Int,
    override val channels: Int,
    override val frameCount: Long,
    private val pcm: FloatBuffer,
) : PcmBlockSource {
    private val split = ThreadLocal.withInitial { IntArray(2) }

    override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
        val s = split.get()
        PcmBlockReads.split(sourceSampleStart, frames, frameCount, s)
        val lead = s[0]
        val copy = s[1]
        val ch = channels
        java.util.Arrays.fill(out, outOffset, outOffset + lead * ch, 0f)
        if (copy > 0) {
            var src = ((sourceSampleStart + lead) * ch).toInt()
            var dst = outOffset + lead * ch
            val end = dst + copy * ch
            while (dst < end) out[dst++] = pcm.get(src++)
        }
        java.util.Arrays.fill(out, outOffset + (lead + copy) * ch, outOffset + frames * ch, 0f)
    }
}

/**
 * The retime cache's hygiene (the [com.ritim.ritimcraw.export.ExportStorageCleanup]
 * pattern): a cache entry nobody has read for [maxAgeMs] (30 days) is deleted
 * (both files); stray temp files older than a day go too.
 */
object RetimeCacheCleanup {
    const val MAX_AGE_MS: Long = 30L * 24 * 60 * 60 * 1000

    /** Returns the number of files removed from [dir]. */
    fun cleanup(dir: File, nowMs: Long = System.currentTimeMillis(), maxAgeMs: Long = MAX_AGE_MS): Int {
        val files = dir.listFiles() ?: return 0
        var removed = 0
        for (f in files) {
            if (!f.isFile) continue
            val n = f.name
            val stale = when {
                n.endsWith(".tmp") -> nowMs - f.lastModified() > 24L * 60 * 60 * 1000
                n.endsWith(".f32") || n.endsWith(".json") -> {
                    val stem = n.substringBeforeLast('.')
                    val last = maxOf(File(dir, "$stem.f32").lastModified(), File(dir, "$stem.json").lastModified())
                    nowMs - last > maxAgeMs
                }
                else -> false
            }
            if (stale && f.delete()) removed++
        }
        return removed
    }
}
