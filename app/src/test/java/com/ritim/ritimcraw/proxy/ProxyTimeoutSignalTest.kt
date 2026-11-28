package com.ritim.ritimcraw.proxy

import com.ritim.ritimcraw.export.ExportTimeoutDetail
import com.ritim.ritimcraw.export.ServiceWakeLock
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The proxy side of brief 09's background robustness: the
 * [ProxyTimeoutSignal] rules (set by ProxyForegroundService.onTimeout,
 * mapped by the runtime to the PRIORITY cancel route — the build re-queues
 * and restarts from scratch, never half-played) and the proxy service's
 * wake lock discipline (the same ServiceWakeLock over the strict fake —
 * acquire on the first frame-count report, release on every exit path).
 *
 * JVM-pure: the signal is a bare object and the lock rule engine is the
 * production class; only the PowerManager edge is faked (strictly).
 */
class ProxyTimeoutSignalTest {

    @Before
    fun reset() {
        ProxyTimeoutSignal.clear()
    }

    @After
    fun clear() {
        ProxyTimeoutSignal.clear()
    }

    @Test
    fun set_and_clear_round_trip() {
        // The service's onTimeout sets it; the parked work loop clears it
        // (the death was delivered, the next kick starts fresh).
        assertFalse(ProxyTimeoutSignal.isSet)
        ProxyTimeoutSignal.set()
        assertTrue(ProxyTimeoutSignal.isSet)
        ProxyTimeoutSignal.clear()
        assertFalse(ProxyTimeoutSignal.isSet)
    }

    @Test
    fun the_proxy_timeout_detail_names_the_cause_and_the_resume() {
        // The store's error-wording rule: cause (Android's background time
        // limit) + the proxy's own recovery (it re-queues itself, the user
        // does not need to retry anything).
        assertTrue(ExportTimeoutDetail.PROXY.contains("time limit"))
        assertTrue(ExportTimeoutDetail.PROXY.contains("re-queues"))
    }

    @Test
    fun the_proxy_wake_lock_releases_on_the_timeout_path() {
        // The proxy sink's discipline over the strict fake: the build's
        // first frame-count report acquires (the production sink's own
        // rule), the terminal stop AND the service's onTimeout both route
        // to end — the strict fake's assertNoLeaks is the proof, the
        // timeout path first and the late terminal stop after it.
        val handle = com.ritim.ritimcraw.engine.StrictWakeLockHandle()
        val lock = ServiceWakeLock(handle)
        lock.begin(framesEstimate = 3000) // a real proxy build's frame count
        assertTrue(lock.held)
        // ProxyForegroundService.onTimeout: the lock goes FIRST.
        lock.onServiceTimeout()
        assertFalse(lock.held)
        // The runtime's terminal stop lands later (the PRIORITY cancel
        // unwound the build): the duplicate end never reaches the
        // platform.
        lock.end()
        handle.strict.assertNoLeaks()
        assertEquals(1, handle.strict.calls().count { it is com.ritim.ritimcraw.engine.StrictWakeLock.Event.Acquire })
        assertEquals(1, handle.strict.calls().count { it is com.ritim.ritimcraw.engine.StrictWakeLock.Event.Release })
    }
}
