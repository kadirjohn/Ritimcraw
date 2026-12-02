package com.ritim.ritimcraw.data.project2

import java.io.FileNotFoundException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/** What a source's file is doing right now. Never persisted: every open re-derives it. */
internal enum class MediaState {
    /** Not answered yet. */
    CHECKING,

    /** The file is there and (as far as checked) is the file the project knows. */
    READY,

    /** Access was lost (SAF grant dropped): the user must pick the file/folder again. */
    ACCESS_REQUIRED,

    /** The file is gone from reachable storage: relink or remove. */
    NOT_FOUND,

    /** Something is at that place, but its size/content says it is not the same file. */
    DIFFERENT_FILE,

    /** Cannot be asked right now (card/SSD away, offline cloud, provider timeout). Retry later; do NOT treat as deleted. */
    TEMPORARILY_UNAVAILABLE,
}

/** Which identity evidence disagreed (set only with [MediaState.DIFFERENT_FILE]). */
internal enum class MediaDifference { SIZE, HASH, DURATION }

/** Things worth a note that do not make the file a different one (set with [MediaState.READY]). */
internal enum class MediaWarning {
    /** Same bytes (size/hash agree), different modification time: touched, copied or restored. */
    MODIFIED_TIME_CHANGED,

    /** Same bytes, different file name: renamed in place. */
    NAME_CHANGED,

    /** Same bytes, duration differs beyond tolerance (decoder/metadata variance). */
    DURATION_DRIFT,

    /** The project had no fingerprint for it: nothing to compare against yet. */
    NO_BASELINE,

    /** The content check did not finish (too slow / size unknown): identity not verified byte-wise. */
    DEEP_CHECK_SKIPPED,
}

/**
 * One source's current answer.
 *
 * [deepVerified]: the sampled hash was compared. A quick READY has it false
 * and can still turn into [MediaState.DIFFERENT_FILE] once the deep pass
 * lands; the UI shows READY immediately and may flip.
 * [observed]: what the file looks like now (feed [MediaManifest.adoptObserved]).
 * [detail]: a short technical cause for logs/tooltips, never user copy.
 */
internal data class MediaStatus(
    val state: MediaState,
    val deepVerified: Boolean = false,
    val differences: Set<MediaDifference> = emptySet(),
    val warnings: Set<MediaWarning> = emptySet(),
    val observed: MediaFingerprint? = null,
    val detail: String? = null,
) {
    companion object {
        val Checking = MediaStatus(MediaState.CHECKING)
    }
}

/** One source to check: where it is, and what the project remembers about it (if anything). */
internal data class MediaCheckRequest(
    val sourceId: SourceId,
    val uri: String,
    val baseline: MediaFingerprint? = null,
)

/**
 * The "is this the same file?" rules, pure. See docs/MEDIA_CHECK.md.
 *
 *  1. No baseline → READY + [MediaWarning.NO_BASELINE].
 *  2. Size known on both sides and different → DIFFERENT_FILE (SIZE).
 *  3. Sampled hash comparable (same algorithm) and different → DIFFERENT_FILE (HASH).
 *  4. Duration is evidence only when neither size nor hash could be compared:
 *     beyond tolerance → DIFFERENT_FILE (DURATION). Otherwise it is just a
 *     [MediaWarning.DURATION_DRIFT].
 *  5. Everything else is READY; name / mtime differences are warnings.
 */
internal object MediaVerdict {

    data class Result(
        val state: MediaState,
        val differences: Set<MediaDifference>,
        val warnings: Set<MediaWarning>,
    )

    /** Duration tolerance: max(100 ms, 1 % of the baseline). */
    fun durationToleranceMs(baselineMs: Long): Long = maxOf(100L, baselineMs / 100)

    fun compare(baseline: MediaFingerprint?, observed: MediaFingerprint): Result {
        if (baseline == null) return Result(MediaState.READY, emptySet(), setOf(MediaWarning.NO_BASELINE))

        val sizeComparable = baseline.sizeBytes >= 0 && observed.sizeBytes >= 0
        val hashComparable = baseline.hashComparableWith(observed)
        val diffs = LinkedHashSet<MediaDifference>()
        if (sizeComparable && baseline.sizeBytes != observed.sizeBytes) diffs += MediaDifference.SIZE
        if (hashComparable && baseline.sampleHash != observed.sampleHash) diffs += MediaDifference.HASH

        val durationComparable = baseline.durationMs >= 0 && observed.durationMs >= 0
        val durationOff = durationComparable &&
            Math.abs(baseline.durationMs - observed.durationMs) > durationToleranceMs(baseline.durationMs)
        val warnings = LinkedHashSet<MediaWarning>()
        if (durationOff) {
            if (!sizeComparable && !hashComparable) diffs += MediaDifference.DURATION
            else if (diffs.isEmpty()) warnings += MediaWarning.DURATION_DRIFT
        }

        if (diffs.isNotEmpty()) return Result(MediaState.DIFFERENT_FILE, diffs, emptySet())

        if (baseline.modifiedAtMs >= 0 && observed.modifiedAtMs >= 0 && baseline.modifiedAtMs != observed.modifiedAtMs) {
            warnings += MediaWarning.MODIFIED_TIME_CHANGED
        }
        if (baseline.displayName.isNotEmpty() && observed.displayName.isNotEmpty() &&
            baseline.displayName != observed.displayName
        ) {
            warnings += MediaWarning.NAME_CHANGED
        }
        return Result(MediaState.READY, emptySet(), warnings)
    }
}

/**
 * Opens-the-project media health pass (WP 1.4): decides each source's
 * [MediaState] with bounded concurrency, per-source timeouts and cancellation.
 *
 * Two phases, so the screen is useful at once and honest later:
 *  1. **Quick** (permission, exists, size, mtime, name): every source. Emits as
 *     each answers. A size mismatch already ends the check as DIFFERENT_FILE.
 *  2. **Deep** (sampled hash ≤ 192 KiB read per file, duration): only for
 *     sources the quick pass left READY, started after ALL quick answers are
 *     out. Emits as each finishes; may flip READY → DIFFERENT_FILE.
 *
 * Contract:
 *  - [check] returns a cold flow of immutable snapshots: the first is every
 *    source CHECKING, then one snapshot per status change. Collect with
 *    `.conflate()` if only the latest matters.
 *  - At most [maxParallel] probe jobs run at once (a [Semaphore] per run).
 *    The per-source timeout starts when the permit is taken, not while queued.
 *  - All probe calls run on [io] via `runInterruptible`: nothing on the
 *    caller's (main) thread, and cancelling the collector (project closed)
 *    interrupts the blocked probe calls and starts no new ones.
 *  - Never throws for a probe failure; each failure maps to a state.
 */
internal class MediaCheck(
    private val probe: MediaProbe,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    val maxParallel: Int = DEFAULT_PARALLEL,
    private val quickTimeoutMs: Long = DEFAULT_QUICK_TIMEOUT_MS,
    private val deepTimeoutMs: Long = DEFAULT_DEEP_TIMEOUT_MS,
) {
    init {
        require(maxParallel >= 1) { "maxParallel must be >= 1" }
        require(quickTimeoutMs > 0 && deepTimeoutMs > 0) { "timeouts must be positive" }
    }

    fun check(requests: List<MediaCheckRequest>, deep: Boolean = true): Flow<Map<SourceId, MediaStatus>> {
        require(requests.map { it.sourceId }.toSet().size == requests.size) { "duplicate sourceId in requests" }
        return channelFlow {
            val current = LinkedHashMap<SourceId, MediaStatus>()
            for (r in requests) current[r.sourceId] = MediaStatus.Checking
            val gate = Mutex()
            val permits = Semaphore(maxParallel)

            suspend fun publish(id: SourceId, s: MediaStatus) = gate.withLock {
                current[id] = s
                send(LinkedHashMap(current))
            }

            send(LinkedHashMap(current))
            if (requests.isEmpty()) return@channelFlow

            coroutineScope {
                val quick = requests.map { r ->
                    async {
                        val s = permits.withPermit { quickStatus(r) }
                        publish(r.sourceId, s)
                        r to s
                    }
                }.awaitAll()

                if (deep) {
                    quick.filter { (_, s) -> s.state == MediaState.READY }.map { (r, s) ->
                        async { publish(r.sourceId, permits.withPermit { deepStatus(r, s) }) }
                    }.awaitAll()
                }
            }
        }
    }

    /** The final snapshot of [check] (convenience for tests and one-shot callers). */
    suspend fun checkAll(requests: List<MediaCheckRequest>, deep: Boolean = true): Map<SourceId, MediaStatus> =
        check(requests, deep).last()

    // ---- quick ----

    private suspend fun quickStatus(r: MediaCheckRequest): MediaStatus {
        val s = withTimeoutOrNull(quickTimeoutMs) { runInterruptible(io) { quickBlocking(r) } }
        return s ?: MediaStatus(MediaState.TEMPORARILY_UNAVAILABLE, detail = "no answer within ${quickTimeoutMs}ms")
    }

    private fun quickBlocking(r: MediaCheckRequest): MediaStatus = try {
        if (!probe.hasPersistedPermission(r.uri)) {
            MediaStatus(MediaState.ACCESS_REQUIRED, detail = "no read grant")
        } else if (!probe.exists(r.uri)) {
            missing(r.uri, null)
        } else {
            val observed = MediaFingerprint(
                displayName = probe.displayName(r.uri).orEmpty(),
                sizeBytes = probe.size(r.uri),
                modifiedAtMs = probe.lastModified(r.uri),
                uri = r.uri,
            )
            fromVerdict(MediaVerdict.compare(r.baseline, observed), observed, deepVerified = false)
        }
    } catch (e: Exception) {
        failure(r.uri, e)
    }

    // ---- deep ----

    private suspend fun deepStatus(r: MediaCheckRequest, quick: MediaStatus): MediaStatus {
        val s = withTimeoutOrNull(deepTimeoutMs) { runInterruptible(io) { deepBlocking(r, quick) } }
        return s ?: quick.copy(warnings = quick.warnings + MediaWarning.DEEP_CHECK_SKIPPED, detail = "content check timed out")
    }

    private fun deepBlocking(r: MediaCheckRequest, quick: MediaStatus): MediaStatus = try {
        val seen = quick.observed ?: MediaFingerprint(uri = r.uri)
        if (seen.sizeBytes < 0) {
            quick.copy(warnings = quick.warnings + MediaWarning.DEEP_CHECK_SKIPPED, detail = "size unknown")
        } else {
            val hash = MediaSampling.hash(seen.sizeBytes) { o, l -> probe.openSample(r.uri, o, l) }
            // A duration failure must not fail the identity check.
            val duration = try { probe.durationMs(r.uri) } catch (e: SecurityException) { throw e } catch (e: Exception) { -1L }
            val observed = seen.copy(sampleHash = hash, hashAlgorithm = MediaSampling.ALGORITHM, durationMs = duration)
            fromVerdict(MediaVerdict.compare(r.baseline, observed), observed, deepVerified = true)
        }
    } catch (e: Exception) {
        failure(r.uri, e)
    }

    // ---- mapping ----

    private fun fromVerdict(v: MediaVerdict.Result, observed: MediaFingerprint, deepVerified: Boolean) =
        MediaStatus(v.state, deepVerified, v.differences, v.warnings, observed)

    private fun missing(uri: String, cause: String?): MediaStatus =
        if (safeReachable(uri)) {
            MediaStatus(MediaState.NOT_FOUND, detail = cause ?: "does not exist")
        } else {
            MediaStatus(MediaState.TEMPORARILY_UNAVAILABLE, detail = cause ?: "storage not reachable")
        }

    private fun failure(uri: String, e: Exception): MediaStatus = when (e) {
        is SecurityException -> MediaStatus(MediaState.ACCESS_REQUIRED, detail = e.message ?: "SecurityException")
        is FileNotFoundException -> missing(uri, e.message)
        else -> MediaStatus(MediaState.TEMPORARILY_UNAVAILABLE, detail = e.message ?: e.javaClass.simpleName)
    }

    private fun safeReachable(uri: String): Boolean = try {
        probe.isStorageReachable(uri)
    } catch (e: Exception) {
        false
    }

    companion object {
        const val DEFAULT_PARALLEL = 3
        const val DEFAULT_QUICK_TIMEOUT_MS = 5_000L
        const val DEFAULT_DEEP_TIMEOUT_MS = 30_000L
    }
}
