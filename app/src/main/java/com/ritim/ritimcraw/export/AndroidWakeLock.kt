package com.ritim.ritimcraw.export

import android.content.Context
import android.os.PowerManager

/**
 * The device edge of the wake lock policy (brief 09): ONE thin adapter both
 * services share, every decision already made by [WakePolicy] /
 * [WakeTimeoutPolicy] above it. An interface so the JVM tests run the REAL
 * rule engine against a strict fake (see StrictFakes' StrictWakeLock —
 * the 08 brief's hardware-like-fakes discipline applied to PowerManager:
 * the fake must reject release-without-acquire ONLY where the real
 * PowerManager does, and must LEAK-DETECT a path that never releases).
 *
 * REAL POWERMANAGER RULES this contract mirrors:
 *  - `newWakeLock(PARTIAL_WAKE_LOCK, tag)` never throws for a valid tag;
 *    `acquire(timeoutMs)` with a POSITIVE timeout is the app-recommended
 *    form (the system releases the lock automatically after it — the
 *    safety net; `acquire()` without a timeout is held until release and is
 *    what `dumpsys power` flags as "held too long");
 *  - `release()` on an un-held lock logs a warning ("already released") but
 *    does NOT throw — so our release paths are idempotent by platform
 *    design and never guarded with a catch that would hide a real bug;
 *  - a reference-counted lock (acquire twice, release once) stays held —
 *    our adapters acquire exactly once per job, so the count is always 0/1;
 *  - process death releases the lock automatically (the kernel drops it
 *    with the fd) — the timeout is only the in-process safety net.
 */
interface WakeLockHandle {

    /** Acquires the PARTIAL lock for [timeoutMs] (a positive, time-limited
     * acquire; a second call while held is a no-op — one lock per service). */
    fun acquire(timeoutMs: Long)

    /**
     * Releases the lock. Idempotent BY PLATFORM RULE: releasing an
     * un-acquired lock is the real PowerManager's warning-log path, never
     * an error — but a LEAK (acquire without a matching release before the
     * object dies) is a bug the strict fake flags.
     */
    fun release()

    /** True while this handle holds the lock (log legibility + tests). */
    val isHeld: Boolean
}

/**
 * The real PowerManager adapter: tag `ritim:export` / `ritim:proxy` (the
 * brief's naming; `dumpsys power | grep ritim` shows exactly these). Every
 * framework refusal is swallowed (the MediaStorePublisher contract: the
 * wake lock is an optimization for screen-off throughput, never a
 * correctness dependency — the export itself runs with or without it).
 */
internal class AndroidWakeLock(
    context: Context,
    tag: String,
) : WakeLockHandle {

    private val lock: PowerManager.WakeLock? = try {
        val power = context.applicationContext
            .getSystemService(Context.POWER_SERVICE) as? PowerManager
        power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag)
    } catch (e: Exception) {
        null // no PowerManager (never on a real device): degrade to no lock
    }

    @Volatile
    private var held = false

    override fun acquire(timeoutMs: Long) {
        if (held) return // one acquire per service lifetime (never ref-counted)
        val l = lock ?: return
        try {
            // Time-limited on purpose (brief 09): the timeout is the safety
            // net for a lost release path; the normal path releases on the
            // job's terminal state, long before this fires.
            l.acquire(timeoutMs)
            held = true
        } catch (e: Exception) {
            // A security/system refusal must never fail the export: the job
            // runs without the lock, exactly as it did before this change.
        }
    }

    override fun release() {
        if (!held) return // the platform's own un-held release path: no-op
        held = false
        try {
            lock?.release()
        } catch (e: Exception) {
            // Never propagate (the export's terminal path must not crash).
        }
    }

    override val isHeld: Boolean get() = held

    companion object {
        /** The export service's lock tag (the brief's naming). */
        const val EXPORT_TAG = "ritim:export"

        /** The proxy service's lock tag (the brief's naming). */
        const val PROXY_TAG = "ritim:proxy"
    }
}

/**
 * The pure acquire/release state machine both services ride (the
 * ExportForegroundController shape: every decision here, every framework
 * call behind the injected [handle]). This is the piece the JVM tests
 * hammer — the strict fake records every acquire/release and flags a leak.
 *
 * GUARANTEES (the brief's "her yolda release"):
 *  - [begin] acquires exactly once per job (a second begin while held is a
 *    no-op — the serial queue runs one job at a time);
 *  - [end] releases exactly once (idempotent: a late second end is a no-op,
 *    the platform's own rule);
 *  - [end] after [onServiceTimeout] is a no-op (the timeout path already
 *    released);
 *  - the lock is NEVER acquired without a timeout (the safety net rule) —
 *    [WakeTimeoutPolicy] decides the number.
 *
 * NOT a try/finally in the service: the queue's terminal write and the
 * service's stop action both funnel through [end] here, and the CONTROLLER
 * is the single place that can be proven leak-free in a JVM table test
 * (state -> expected handle calls). The service's own onStartCommand is
 * kept too thin to hold state.
 */
internal class ServiceWakeLock(
    private val handle: WakeLockHandle,
    private val timeoutPolicy: (framesEstimate: Long) -> Long = { WakeTimeoutPolicy.timeoutMs(it, WORST_CASE_MS_PER_FRAME) },
) {

    private val lock = Any()

    /** True while a job holds the lock (tests assert the leak-free exit). */
    var held: Boolean = false
        private set

    /**
     * Work began (the job went RUNNING): acquire with the timeout the
     * policy computed for [framesEstimate] (the job's frame count; the
     * policy's headroom + cap apply inside).
     */
    fun begin(framesEstimate: Long) {
        synchronized(lock) {
            if (held) return
            held = true
            handle.acquire(timeoutPolicy(framesEstimate))
        }
    }

    /** Work ended on ANY path (terminal state, cancel, error): release. */
    fun end() {
        synchronized(lock) {
            if (!held) return
            held = false
            handle.release()
        }
    }

    /**
     * The service's dataSync budget expired (Android 15+ onTimeout): the
     * lock is released FIRST (the system wants the service gone; the CPU
     * must not be pinned by a dying service), the job's fate is decided by
     * [ServiceTimeoutPolicy] at the caller.
     */
    fun onServiceTimeout() {
        end()
    }

    private companion object {
        /**
         * The worst-case per-frame wall time the timeout estimate uses: a
         * generous 4K-HDR-heavy number (the export stage timing's observed
         * worst band, deliberately above the p95 — the timeout must never
         * cut a merely-slow job short).
         */
        const val WORST_CASE_MS_PER_FRAME = 400L
    }
}
