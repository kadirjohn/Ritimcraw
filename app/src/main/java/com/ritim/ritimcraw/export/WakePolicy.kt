package com.ritim.ritimcraw.export

/**
 * The pure "should a wake lock be held RIGHT NOW" decision table for the
 * export and proxy background services (brief 09, 2026-11-28: WAKE_LOCK was
 * missing — with the screen off the CPU may sleep and a long 4K/8K export
 * can slow down or stall; the foreground service keeps the PROCESS alive
 * but does NOT keep the CPU awake by itself).
 *
 * PURE by design (the NativeSource unavailable-guard pattern): every rule
 * here is JVM-testable with no Android class in sight — the device side is
 * a thin adapter that merely calls PowerManager with whatever this table
 * decided. The states are the services' own lifecycle states, not Android
 * service callbacks, so the same table answers for both the export queue
 * and the proxy runner.
 */
enum class BackgroundWorkState {
    /** Nothing runs: no work, no wake lock. */
    IDLE,
    /** A job is actively running (an export render or a proxy build). */
    WORKING,
    /** The job landed a terminal state (DONE/CANCELLED/FAILED/Ready): the
     * lock must be released on this transition, every path. */
    TERMINAL,
}

/**
 * What the service should do with its PARTIAL wake lock at this instant.
 */
enum class WakeLockAction {
    /** No work is running: never acquire. */
    NONE,
    /** Work is running: hold the lock (a time-limited acquire). */
    ACQUIRE,
    /** Work ended (any path): release. Idempotent — releasing an
     * un-acquired lock is the harmless path, never an error. */
    RELEASE,
}

/**
 * The state -> action table (brief 09 item 1: "kilit tutulmalı mı" kararı
 * JVM'de durum→karar tablosuyla). One row per [BackgroundWorkState]:
 *  - IDLE -> NONE (an idle service never burns battery),
 *  - WORKING -> ACQUIRE (the screen-off CPU-sleep risk is exactly here),
 *  - TERMINAL -> RELEASE (brief: "her yolda release" — DONE, CANCELLED,
 *    FAILED, error, timeout: every exit path releases).
 */
object WakePolicy {

    fun actionFor(state: BackgroundWorkState): WakeLockAction = when (state) {
        BackgroundWorkState.IDLE -> WakeLockAction.NONE
        BackgroundWorkState.WORKING -> WakeLockAction.ACQUIRE
        BackgroundWorkState.TERMINAL -> WakeLockAction.RELEASE
    }
}

/**
 * The pure acquire-timeout decision (brief 09: ZAMAN SINIRLI acquire(timeout)
 * — "işin tahmini süresi + pay, en fazla birkaç saat"). A PARTIAL wake lock
 * held forever is a battery leak; Android's own wake lock accounting flags
 * apps that hold partial locks for hours, and a bug that never releases
 * would drain the owner's phone overnight. The timeout is a SAFETY NET, not
 * the stop mechanism: the normal path releases on the job's terminal state;
 * the timeout only ends a lock whose release path was lost (a killed
 * process releases it anyway — the kernel drops wake locks with the fd).
 *
 * The estimate input is the job's own frame-count math (frames * per-frame
 * wall time, which the exporter reports), plus a generous headroom factor —
 * a slow thermal-throttled pass must not be cut short; the cap is the
 * "en fazla birkaç saat" ceiling from the brief.
 */
object WakeTimeoutPolicy {

    /**
     * The timeout for a lock whose work runs [estimatedFrames] frames at a
     * worst-case [worstCaseMsPerFrame] (the exporter's own stage timing
     * feed, deliberately generous: 4K HDR pipeline p50 * the margin below),
     * with [headroomFactor] extra for thermal slowdowns and queue hiccups,
     * capped at [maxTimeoutMs] (the brief's "a few hours" ceiling).
     *
     * Pure integer math, JVM-testable: never a clock read, never a
     * PowerManager call.
     */
    fun timeoutMs(
        estimatedFrames: Long,
        worstCaseMsPerFrame: Long,
        headroomFactor: Float = DEFAULT_HEADROOM_FACTOR,
        maxTimeoutMs: Long = MAX_TIMEOUT_MS,
        minTimeoutMs: Long = MIN_TIMEOUT_MS,
    ): Long {
        if (estimatedFrames <= 0 || worstCaseMsPerFrame <= 0) {
            return minTimeoutMs
        }
        val raw = estimatedFrames.toDouble() * worstCaseMsPerFrame.toDouble() * headroomFactor
        val capped = raw.coerceAtMost(maxTimeoutMs.toDouble())
        return capped.toLong().coerceAtLeast(minTimeoutMs)
    }

    /** 2.0x: thermal throttling can halve throughput; the timeout must not. */
    const val DEFAULT_HEADROOM_FACTOR = 2.0f

    /** The brief's "en fazla birkaç saat": a 3-hour ceiling. */
    const val MAX_TIMEOUT_MS = 3L * 60 * 60 * 1000

    /**
     * The floor: even a zero-frame or unknown-estimate job still gets a
     * real safety timeout (a lock must never be held without one).
     */
    const val MIN_TIMEOUT_MS = 10L * 60 * 1000
}

/**
 * The pure onTimeout decision table (brief 09 item 2: Android 15+ caps
 * dataSync foreground services at ~6 hours per 24; when the cap hits the
 * system calls `Service.onTimeout(startId, fgsType)` and the app must
 * stop itself cleanly or the system kills it with an error).
 *
 * WHAT THE TIMEOUT MEANS HERE: the SERVICE's time budget ran out — not the
 * job's. The decision is what happens to the in-flight job row and the
 * notification:
 *  - a RUNNING job is marked with a TIMEOUT cause (the FAILED-with-recovery
 *    wording the store already speaks, so the UI shows an honest "stopped,
 *    restart it" row instead of an eternal "Exporting…"),
 *  - the wake lock is RELEASED (every path rule),
 *  - the service stopSelf()s (the system's requirement).
 *
 * The decision table itself is pure so the JVM test can pin every row.
 */
enum class ServiceTimeoutAction {
    /** No work was running when the service budget expired: just stop. */
    STOP_IDLE,
    /** Work was running: mark the job with the timeout cause, release the
     * lock, update the notification, then stop. */
    MARK_AND_STOP,
}

object ServiceTimeoutPolicy {

    fun actionFor(state: BackgroundWorkState): ServiceTimeoutAction = when (state) {
        BackgroundWorkState.IDLE, BackgroundWorkState.TERMINAL -> ServiceTimeoutAction.STOP_IDLE
        BackgroundWorkState.WORKING -> ServiceTimeoutAction.MARK_AND_STOP
    }
}

/**
 * The failure detail a timed-out RUNNING row lands (the store's own
 * stage+cause+recovery wording shape — see ExportQueue.INTERRUPTED_DETAIL,
 * never a bare "failed"). Used by the timeout path in BOTH the export queue
 * and (mirrored) the proxy side.
 */
object ExportTimeoutDetail {

    /** The export queue's RUNNING-row detail when the FGS budget expired. */
    const val EXPORT =
        "stopped — Android's background time limit for exports was reached — " +
            "recovery: Retry re-queues the same grade snapshot"

    /** The proxy queue's failure reason when the FGS budget expired. */
    const val PROXY =
        "stopped — Android's background time limit for proxy builds was reached; " +
            "it re-queues itself when the app runs again"
}
