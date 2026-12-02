package com.ritim.ritimcraw.data.project2

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Injectable timer so debounce tests need no wall clock. */
internal fun interface Delayer {
    suspend fun delay(millis: Long)

    companion object {
        val Real = Delayer { kotlinx.coroutines.delay(it) }
    }
}

/**
 * One editor's view of one project: coalesces rapid edits into one disk
 * write (debounce, default 500 ms; the latest state wins) and tracks the
 * revision, so the editor never has to.
 *
 *  - [schedule]: queue edits; written [debounceMillis] after the LAST call.
 *  - [saveNow] / [flush]: the explicit Kaydet contract: write the pending
 *    state immediately and return only when it is on disk (or throw).
 *  - [close]: flush and stop.
 *
 * A failed write (conflict, disk) keeps the pending edits queued, reports via
 * `onError`/[lastError], and is re-thrown by the next [flush]/[saveNow];
 * edits are never silently dropped and never silently overwrite.
 */
internal class ProjectSession internal constructor(
    private val repo: ProjectRepository,
    val id: ProjectId,
    initial: ProjectMeta,
    /** True for a newer-schema file: every write is rejected. */
    val readOnly: Boolean,
    private val scope: CoroutineScope,
    private val debounceMillis: Long,
    private val delayer: Delayer,
    private val onError: (ProjectError) -> Unit,
) {
    private val state = Any()
    private val gate = Mutex()
    private var pending = LinkedHashMap<String, JsonValue>()
    private var pendingRemove = LinkedHashSet<String>()
    private var timer: Job? = null
    private var closed = false

    /** Meta of the last successful write (or of the open). */
    @Volatile
    var meta: ProjectMeta = initial
        private set

    @Volatile
    var lastError: ProjectError? = null
        private set

    val hasPending: Boolean
        get() = synchronized(state) { pending.isNotEmpty() || pendingRemove.isNotEmpty() }

    /** Queue [sections] (replace-by-name) and drop [remove]; (re)starts the debounce. */
    fun schedule(sections: Map<String, JsonValue>, remove: Set<String> = emptySet()) {
        merge(sections, remove)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            delayer.delay(debounceMillis)
            // Past the delay the write is committed to: a later reschedule
            // cancels only a timer still waiting, never a half-done write.
            withContext(NonCancellable) {
                try { drain() } catch (_: ProjectError) { /* recorded in lastError / onError */ }
            }
        }
        val old = synchronized(state) {
            check(!closed) { "session closed" }
            timer.also { timer = job }
        }
        old?.cancel()
        job.start()
    }

    /** Queue [sections] and write everything pending NOW. */
    suspend fun saveNow(sections: Map<String, JsonValue> = emptyMap(), remove: Set<String> = emptySet()): ProjectMeta {
        merge(sections, remove)
        return flush()
    }

    /** Writes whatever is pending immediately (no-op when nothing is). @throws ProjectError */
    suspend fun flush(): ProjectMeta {
        synchronized(state) { timer.also { timer = null } }?.cancel()
        return drain() ?: meta
    }

    /** Flushes, then refuses further [schedule] calls. @throws ProjectError if the flush fails */
    suspend fun close() {
        try {
            flush()
        } finally {
            synchronized(state) { closed = true; timer.also { timer = null } }?.cancel()
        }
    }

    /**
     * Takes everything pending OUT of the session (sections and removals) and
     * cancels the armed timer: the conflict path (WP 1.3) hands those edits
     * to a conflict copy instead of overwriting what moved on in the file.
     * If the hand-off fails the caller puts them back with [restorePending].
     */
    internal fun takePending(): Pair<Map<String, JsonValue>, Set<String>> {
        val taken = synchronized(state) {
            val s = pending
            val r = pendingRemove
            pending = LinkedHashMap()
            pendingRemove = LinkedHashSet()
            timer.also { timer = null } to (s to r)
        }
        taken.first?.cancel()
        return taken.second
    }

    /** Puts [sections]/[remove] back UNDER anything newer (the [drain] failure rule). */
    internal fun restorePending(sections: Map<String, JsonValue>, remove: Set<String> = emptySet()) {
        synchronized(state) {
            for ((k, v) in sections) if (k !in pending && k !in pendingRemove) pending[k] = v
            for (k in remove) if (k !in pending) pendingRemove.add(k)
        }
    }

    /** Waits for an armed timer and any running write (tests, shutdown). */
    internal suspend fun awaitIdle() {
        synchronized(state) { timer }?.join()
        gate.withLock { }
    }

    private fun merge(sections: Map<String, JsonValue>, remove: Set<String>) {
        synchronized(state) {
            check(!closed) { "session closed" }
            for (k in remove) {
                if (k !in sections) {
                    pending.remove(k)
                    pendingRemove.add(k)
                }
            }
            for ((k, v) in sections) {
                pendingRemove.remove(k)
                pending[k] = v
            }
        }
    }

    private suspend fun drain(): ProjectMeta? = gate.withLock {
        val (secs, rem) = synchronized(state) {
            if (pending.isEmpty() && pendingRemove.isEmpty()) return@withLock null
            val s = pending
            val r = pendingRemove
            pending = LinkedHashMap()
            pendingRemove = LinkedHashSet()
            s to r
        }
        try {
            if (readOnly) {
                throw ProjectError.ReadOnlyFutureSchema(id, meta.schemaVersion, ProjectSchema.CURRENT)
            }
            val m = repo.save(id, secs, meta.revision, rem)
            meta = m
            lastError = null
            m
        } catch (e: ProjectError) {
            // Put the edits back UNDER anything newer so nothing is lost.
            synchronized(state) {
                for ((k, v) in secs) if (k !in pending && k !in pendingRemove) pending[k] = v
                for (k in rem) if (k !in pending) pendingRemove.add(k)
            }
            lastError = e
            onError(e)
            throw e
        }
    }

    companion object {
        const val DEFAULT_DEBOUNCE_MS = 500L
    }
}
