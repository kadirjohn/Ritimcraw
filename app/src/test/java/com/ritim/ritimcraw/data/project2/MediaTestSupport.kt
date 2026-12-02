package com.ritim.ritimcraw.data.project2

import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher

/**
 * A virtual file: [size] bytes whose content is a pure function of position
 * (so an 8 TB "file" costs nothing), with point [edits] on top.
 */
internal class FakeFile(
    var size: Long,
    var name: String = "clip.mp4",
    var mtime: Long = 1_000L,
    var durationMs: Long = -1L,
    var seed: Int = 7,
) {
    val edits = ConcurrentHashMap<Long, Byte>()

    fun byteAt(p: Long): Byte = edits[p] ?: (((p * 31 + seed) xor (p ushr 7)).toInt() and 0xFF).toByte()

    fun read(offset: Long, length: Int): ByteArray {
        val n = minOf(length.toLong(), maxOf(0L, size - offset)).toInt()
        return ByteArray(n) { byteAt(offset + it) }
    }
}

/**
 * A MediaProbe that fails like a real one (SecurityException for a lost grant,
 * FileNotFoundException for a vanished file, IOException for a flaky provider)
 * and records what it was asked: bytes read, thread names, peak concurrency.
 */
internal class FakeMediaProbe : MediaProbe {
    val files = ConcurrentHashMap<String, FakeFile>()
    val noPermission: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val unreachable: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val failExists = ConcurrentHashMap<String, Throwable>()
    val failSample = ConcurrentHashMap<String, Throwable>()

    @Volatile var existsLatencyMs = 0L
    @Volatile var sampleLatencyMs = 0L

    val bytesRead = ConcurrentHashMap<String, AtomicLong>()
    val sampleCalls = AtomicInteger()
    val existsCalls = AtomicInteger()
    val threads: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val interrupted = AtomicInteger()
    val peakParallel = AtomicInteger()
    private val parallel = AtomicInteger()

    fun totalBytesRead(): Long = bytesRead.values.sumOf { it.get() }

    private fun enter() {
        threads += Thread.currentThread().name
        peakParallel.accumulateAndGet(parallel.incrementAndGet(), ::maxOf)
    }

    private fun leave() {
        parallel.decrementAndGet()
    }

    private fun sleep(ms: Long) {
        if (ms <= 0) return
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            interrupted.incrementAndGet()
            throw e
        }
    }

    private fun file(uri: String) = files[uri] ?: throw FileNotFoundException(uri)

    override fun hasPersistedPermission(uri: String) = uri !in noPermission

    override fun exists(uri: String): Boolean {
        enter()
        try {
            existsCalls.incrementAndGet()
            sleep(existsLatencyMs)
            failExists[uri]?.let { throw it }
            return files.containsKey(uri)
        } finally {
            leave()
        }
    }

    override fun isStorageReachable(uri: String) = uri !in unreachable
    override fun size(uri: String) = file(uri).size
    override fun lastModified(uri: String) = file(uri).mtime
    override fun displayName(uri: String) = file(uri).name
    override fun durationMs(uri: String) = file(uri).durationMs

    override fun openSample(uri: String, offset: Long, length: Int): ByteArray {
        enter()
        try {
            sleep(sampleLatencyMs)
            failSample[uri]?.let { throw it }
            val f = file(uri)
            val bytes = f.read(offset, length)
            bytesRead.getOrPut(uri) { AtomicLong() }.addAndGet(bytes.size.toLong())
            sampleCalls.incrementAndGet()
            return bytes
        } finally {
            leave()
        }
    }
}

/** A multi-threaded IO dispatcher with recognisable thread names (so "never on the caller's thread" is checkable). */
internal fun testIoDispatcher(threads: Int = 8): Pair<CoroutineDispatcher, () -> Unit> {
    val n = AtomicInteger()
    val ex = Executors.newFixedThreadPool(threads) { r -> Thread(r, "media-io-${n.incrementAndGet()}").apply { isDaemon = true } }
    return ex.asCoroutineDispatcher() to { ex.shutdownNow() }
}
