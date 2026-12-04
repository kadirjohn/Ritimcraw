package com.ritim.ritimcraw.engine

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * WP 1.4 (feature-expansion plan): the LAYERED preview's open sessions, `sourceId -> session`.
 *
 * - CAPACITY: [capacity] sessions at most ([LayerBudget.previewSessions]: the measured decoder
 *   concurrency + one pre-roll slot; 3 without a profile).
 * - LRU: opening past the capacity closes the least-recently-used session that is not PINNED
 *   ([pin]: the sources the frame being rendered needs). When every open session is pinned the
 *   open is refused (null — the layer is transparent this frame) rather than closing a session
 *   a render is using.
 * - OPENS ARE QUEUED: one open at a time, in call order ([openLock]); the [opener] itself is the
 *   `PreviewSessions.open` seam, which runs the open on the preview engine thread.
 * - A source whose open failed is remembered (no retry storm per frame) until [forgetFailures].
 * - DRAIN HOOK: [onDrained] runs once at [close] with every source the pool ever opened, after
 *   the last session closed — the "no preview decoders active" moment the decoder-concurrency
 *   probe ([DeviceCapabilityProfiles.requestDecoderProbe]) waits for.
 *
 * Thread-safe: [acquire] may be called from the layered preview thread and the pre-roll
 * coroutine at once. Android-free (JVM-tested with fake sessions).
 */
class PreviewSessionPool(
    val capacity: Int,
    private val opener: suspend (sourceId: String) -> EditorPreviewSession?,
    private val onDrained: ((opened: Set<String>) -> Unit)? = null,
) : AutoCloseable {

    init {
        require(capacity >= 1) { "capacity must be >= 1" }
    }

    private val lock = Any()
    private val openLock = Mutex()

    /** Access-ordered: the first entry is the least recently used. */
    private val sessions = LinkedHashMap<String, EditorPreviewSession>(8, 0.75f, true)
    private val failed = HashSet<String>()
    private val everOpened = LinkedHashSet<String>()
    private var pinned: Set<String> = emptySet()
    private var closed = false

    /** Sessions currently open. */
    val openCount: Int get() = synchronized(lock) { sessions.size }

    /** True when [sourceId] has an open session (no open, no LRU touch). */
    fun isOpen(sourceId: String): Boolean = synchronized(lock) { sourceId in sessions.keys }

    /** The open sessions' source ids, least recently used first (diagnostics / tests). */
    fun openIds(): List<String> = synchronized(lock) { sessions.keys.toList() }

    /** The sources eviction must not close (the frame being rendered); replaces the previous set. */
    fun pin(sourceIds: Set<String>) {
        synchronized(lock) { pinned = sourceIds }
    }

    /**
     * The open session for [sourceId], opening it when missing (queued behind any open in
     * flight). Null = the open failed (now or earlier), the pool is full of pinned sessions,
     * or the pool is closed.
     */
    suspend fun acquire(sourceId: String): EditorPreviewSession? {
        synchronized(lock) {
            if (closed || sourceId in failed) return null
            sessions[sourceId]?.let { return it }
        }
        return openLock.withLock {
            synchronized(lock) {
                if (closed || sourceId in failed) return@withLock null
                // Opened by the call queued ahead of this one.
                sessions[sourceId]?.let { return@withLock it }
                if (!makeRoomLocked()) return@withLock null
            }
            val opened = try {
                opener(sourceId)
            } catch (e: Exception) {
                null
            }
            var orphan: EditorPreviewSession? = null
            val result = synchronized(lock) {
                when {
                    opened == null -> {
                        failed.add(sourceId)
                        null
                    }
                    closed -> {
                        orphan = opened
                        null
                    }
                    else -> {
                        sessions[sourceId] = opened
                        everOpened.add(sourceId)
                        opened
                    }
                }
            }
            orphan?.close()
            result
        }
    }

    /** Closes LRU unpinned sessions until one more fits; false when every session is pinned. */
    private fun makeRoomLocked(): Boolean {
        while (sessions.size >= capacity) {
            val victim = sessions.keys.firstOrNull { it !in pinned } ?: return false
            sessions.remove(victim)?.close()
        }
        return true
    }

    /** Lets sources that failed to open be tried again (a project / source-list change). */
    fun forgetFailures() {
        synchronized(lock) { failed.clear() }
    }

    /** Closes every session; later [acquire] calls answer null. Idempotent. */
    override fun close() {
        val toClose: List<EditorPreviewSession>
        val opened: Set<String>
        synchronized(lock) {
            if (closed) return
            closed = true
            toClose = sessions.values.toList()
            sessions.clear()
            opened = LinkedHashSet(everOpened)
        }
        toClose.forEach { runCatching { it.close() } }
        if (opened.isNotEmpty()) runCatching { onDrained?.invoke(opened) }
    }
}
