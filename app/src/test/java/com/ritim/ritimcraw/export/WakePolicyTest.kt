package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.engine.StrictWakeLock
import com.ritim.ritimcraw.engine.StrictWakeLockHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Wake lock + onTimeout tests (brief 09, 2026-11-28: the export's
 * background robustness — WAKE_LOCK was missing and onTimeout(Int, Int)
 * did not exist). Three layers, all JVM-pure:
 *
 *  - THE POLICY TABLES (WakePolicy / WakeTimeoutPolicy /
 *    ServiceTimeoutPolicy): the state -> action decision rows and the
 *    timeout math (headroom, cap, floor) — the brief's "saf mantık JVM'de
 *    durum→karar tablosuyla" requirement, pinned row by row.
 *
 *  - THE STRICT FAKE (StrictWakeLock, in engine/StrictFakes.kt): the real
 *    PowerManager rules — release-without-acquire is a warning (NEVER an
 *    error, the brief's explicit rule), a non-positive timeout is the
 *    forever-hold bug (rejected), a double-acquire is the ref-count trap
 *    (rejected), and a LEAK (acquire never released) is caught here
 *    instead of hours later in dumpsys power.
 *
 *  - THE QUEUE INTEGRATION: the real ExportQueue + the real
 *    ServiceWakeLock + the strict handle — the terminal write releases on
 *    EVERY path (DONE, FAILED, CANCELLED, and the service-timeout stop),
 *    the drain stops under a set timeout signal, and the timed-out row
 *    lands FAILED with the honest stopped+retry wording.
 */
class WakePolicyTest {

    // ---- The pure state -> action table --------------------------------

    @Test
    fun policy_table_pins_every_row() {
        // IDLE -> NONE: an idle service never burns battery.
        assertEquals(WakeLockAction.NONE, WakePolicy.actionFor(BackgroundWorkState.IDLE))
        // WORKING -> ACQUIRE: the screen-off CPU-sleep risk is exactly here.
        assertEquals(WakeLockAction.ACQUIRE, WakePolicy.actionFor(BackgroundWorkState.WORKING))
        // TERMINAL -> RELEASE: brief 09's "her yolda release".
        assertEquals(WakeLockAction.RELEASE, WakePolicy.actionFor(BackgroundWorkState.TERMINAL))
    }

    @Test
    fun service_timeout_table_marks_a_running_job_and_stops_otherwise() {
        // The onTimeout decision: work running -> mark the job + stop;
        // no work -> the service just goes away.
        assertEquals(
            ServiceTimeoutAction.MARK_AND_STOP,
            ServiceTimeoutPolicy.actionFor(BackgroundWorkState.WORKING),
        )
        assertEquals(
            ServiceTimeoutAction.STOP_IDLE,
            ServiceTimeoutPolicy.actionFor(BackgroundWorkState.IDLE),
        )
        assertEquals(
            ServiceTimeoutAction.STOP_IDLE,
            ServiceTimeoutPolicy.actionFor(BackgroundWorkState.TERMINAL),
        )
    }

    // ---- The timeout math ----------------------------------------------

    @Test
    fun timeout_policy_applies_headroom_then_caps_and_floors() {
        // A real 1749-frame export: 1749 * 400ms * 2.0 = 1,399,200 ms
        // (~23 min) — the headroom applied, above the floor.
        assertEquals(
            1_399_200L,
            WakeTimeoutPolicy.timeoutMs(estimatedFrames = 1749, worstCaseMsPerFrame = 400),
        )
        // The headroom is the caller's knob: 4.0x on the same job.
        assertEquals(
            2_798_400L,
            WakeTimeoutPolicy.timeoutMs(1749, 400, headroomFactor = 4.0f),
        )
        // A SHORT job's raw estimate sits under the 10min floor: the
        // floor wins (a lock must never be held without a real safety
        // timeout — 80s would expire under a mere thermal hiccup).
        assertEquals(
            10L * 60 * 1000,
            WakeTimeoutPolicy.timeoutMs(estimatedFrames = 100, worstCaseMsPerFrame = 400),
        )
        // The 3h ceiling (brief: "en fazla birkaç saat"): a 100k-frame
        // 8K job's raw estimate is 22h — capped.
        assertEquals(
            3L * 60 * 60 * 1000,
            WakeTimeoutPolicy.timeoutMs(estimatedFrames = 100_000, worstCaseMsPerFrame = 400),
        )
        // A zero/unknown estimate: the floor again.
        assertEquals(
            10L * 60 * 1000,
            WakeTimeoutPolicy.timeoutMs(estimatedFrames = 0, worstCaseMsPerFrame = 400),
        )
        assertEquals(
            10L * 60 * 1000,
            WakeTimeoutPolicy.timeoutMs(estimatedFrames = 100, worstCaseMsPerFrame = 0),
        )
    }

    // ---- The strict fake's platform rules ------------------------------

    @Test
    fun release_without_acquire_is_never_an_error() {
        // The brief's explicit rule ("alınmadan release → hata değil"):
        // the real PowerManager logs a warning and returns; so does the
        // strict fake. The event IS recorded (heldAtRelease=false) so the
        // idempotence is pinned, not silently swallowed.
        val strict = StrictWakeLock()
        strict.release()
        assertEquals(0, strict.leakedAcquires()) // 0 acquires: no leak
        val release = strict.calls().single() as StrictWakeLock.Event.Release
        assertFalse(release.heldAtRelease)
    }

    @Test
    fun a_non_positive_timeout_is_the_forever_hold_bug() {
        // acquire(0) / acquire(-1) on the real platform is the
        // no-timeout hold; the strict fake rejects it so production code
        // can never regress into it.
        val strict = StrictWakeLock()
        try {
            strict.acquire(0)
            throw AssertionError("acquire(0) must be rejected")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("positive timeout"))
        }
        try {
            strict.acquire(-5)
            throw AssertionError("acquire(-5) must be rejected")
        } catch (expected: IllegalStateException) {
        }
        assertEquals(0, strict.calls().size)
    }

    @Test
    fun a_double_acquire_is_the_reference_count_trap() {
        // Real PowerManager wake locks are reference-counted by default:
        // acquire-acquire-release leaves the lock HELD. The app's contract
        // is one acquire per service; the fake rejects the second.
        val strict = StrictWakeLock()
        strict.acquire(1000)
        try {
            strict.acquire(1000)
            throw AssertionError("a second acquire must be rejected")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("twice"))
        }
        strict.release()
        strict.assertNoLeaks()
    }

    @Test
    fun a_leaked_acquire_is_counted_and_reported() {
        // The leak the real platform only surfaces in dumpsys power hours
        // later: acquire, never release. assertNoLeaks fails with the
        // call trail.
        val strict = StrictWakeLock()
        strict.acquire(60_000)
        assertEquals(1, strict.leakedAcquires())
        try {
            strict.assertNoLeaks()
            throw AssertionError("the leak must be caught")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("leaked"))
        }
    }

    // ---- ServiceWakeLock: the real controller over the strict fake ------

    @Test
    fun service_wake_lock_acquires_with_the_policy_timeout_and_releases_once() {
        // begin -> acquire(frames * worst-case * headroom through the
        // DEFAULT policy); end -> release; end again -> the controller's
        // own idempotence (the SECOND end never reaches the handle —
        // exactly one release lands on the platform, which is the
        // double-release-prevention the brief asks for).
        val handle = StrictWakeLockHandle()
        val lock = ServiceWakeLock(handle)
        lock.begin(framesEstimate = 1749)
        assertTrue(lock.held)
        val acquire = handle.strict.calls().single() as StrictWakeLock.Event.Acquire
        // 1749 frames * 400ms * 2.0 = 1,399,200 ms (the ServiceWakeLock
        // default worst-case) — the policy math made it into the acquire.
        assertEquals(1_399_200L, acquire.timeoutMs)
        lock.end()
        assertFalse(lock.held)
        lock.end() // late/duplicate end: never a second platform release
        handle.strict.assertNoLeaks()
        assertEquals(1, handle.strict.calls().count { it is StrictWakeLock.Event.Release })
    }

    @Test
    fun service_wake_lock_begin_is_idempotent_while_held() {
        // One lock per service: a second begin (a lost terminal hook's
        // defensive re-start) must NOT acquire twice — the ref-count trap.
        val handle = StrictWakeLockHandle()
        val lock = ServiceWakeLock(handle)
        lock.begin(10)
        lock.begin(10) // no-op: still exactly one acquire
        assertEquals(1, handle.strict.calls().count { it is StrictWakeLock.Event.Acquire })
        lock.end()
        handle.strict.assertNoLeaks()
    }

    @Test
    fun service_wake_lock_end_without_begin_is_the_benign_platform_path() {
        // The service's stop action can arrive before any progress report
        // (a job that failed at its first native call, before frames were
        // known): end-without-begin rides the platform's un-held release
        // rule — a warning, never an error, never a leak.
        val handle = StrictWakeLockHandle()
        val lock = ServiceWakeLock(handle)
        lock.end()
        handle.strict.assertNoLeaks()
    }

    @Test
    fun service_wake_lock_timeout_path_releases_and_a_later_end_is_a_noop() {
        // onServiceTimeout releases FIRST (a dying service must not pin
        // the CPU); the terminal stop that lands later is the duplicate
        // end — benign by the same rule.
        val handle = StrictWakeLockHandle()
        val lock = ServiceWakeLock(handle)
        lock.begin(100)
        lock.onServiceTimeout()
        assertFalse(lock.held)
        lock.end() // the late terminal stop
        handle.strict.assertNoLeaks()
    }

    // ---- The timeout policy detail wording ------------------------------

    @Test
    fun timeout_details_carry_stage_cause_and_recovery() {
        // The store's own error-wording rule (DESIGN.md: name the stage
        // and the cause, never a bare "failed"): both details carry the
        // cause (Android's background time limit) and a recovery.
        assertTrue(ExportTimeoutDetail.EXPORT.contains("time limit"))
        assertTrue(ExportTimeoutDetail.EXPORT.contains("recovery: Retry"))
        assertTrue(ExportTimeoutDetail.PROXY.contains("time limit"))
    }

    // ---- The queue integration: timeout + leak-free exits --------------

    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    fun resetSignals() {
        ExportTimeoutSignal.clear()
    }

    @After
    fun clearSignals() {
        ExportTimeoutSignal.clear()
    }

    private fun store(): ExportStore = ExportStore(File(tmp.root, "project.json"))

    private fun job(
        id: String,
        sourceId: String = "clip1",
        target: Target = Target.DNG,
    ): ExportJob = ExportJob(id, sourceId, GradeK(), target, State.QUEUED)

    private fun freshEngine(): ExecutorService =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "test-wakelock").apply { isDaemon = true }
        }

    private class FakeDngRender : DngRender {
        override fun render(
            fd: Int,
            frameIndex: Int,
            manualRotationDeg: Int,
            cropX: Float,
            cropY: Float,
            cropW: Float,
            cropH: Float,
            outPath: String,
        ): Boolean {
            File(outPath).writeBytes(ByteArray(16))
            return true
        }

        override fun renderLinear(
            fd: Int,
            frameIndex: Int,
            manualRotationDeg: Int,
            cropX: Float,
            cropY: Float,
            cropW: Float,
            cropH: Float,
            outPath: String,
        ): Boolean {
            File(outPath).writeBytes(ByteArray(16))
            return true
        }

        override fun code(): Int = DngExportErrors.CODE_IO
        override fun stage(): Int = DngExportErrors.STAGE_DNG_WRITE
        override fun detail(): String? = "fake io failure"
    }

    private class FakeMp4Session : Mp4Session {
        override fun open(fd: Int): Mp4SessionInfo? =
            Mp4SessionInfo(handle = 1L, frameCount = 3, width = 4, height = 4, cfa = 0, orientationDeg = 0)

        override fun renderFrame(handle: Long, frameIndex: Int, grade: GradeK, lutPath: String?, gyroPath: String?, chainWire: FloatArray?): ByteArray? =
            ByteArray(4 * 4 * 3)

        override fun framePts(handle: Long, frameIndex: Int): Long = frameIndex * 33_336L
        override fun audioInfo(handle: Long): IntArray? = null
        override fun readAudio(handle: Long): ShortArray? = null
        override fun close(handle: Long) {}
        override fun code(): Int = 0
        override fun stage(): Int = 0
        override fun detail(): String? = null
    }

    private class FakeWriter : Mp4MediaWriter {
        override fun start(outPath: String, width: Int, height: Int, orientationDeg: Int, sampleRate: Int, channels: Int) {
            File(outPath).writeBytes(ByteArray(16))
        }

        override fun writeVideoFrame(ptsUs: Long, i420: ByteArray) {}
        override fun writeAudioBlock(ptsUs: Long, pcm: ShortArray) {}
        override fun finish(): Boolean = true
        override fun release() {}
    }

    private class FakePngWriter : PngWriter {
        override fun write(argb: IntArray, width: Int, height: Int, outPath: String): Boolean {
            File(outPath).writeBytes(ByteArray(16))
            return true
        }
    }

    private class RecordingIo(private val tmp: TemporaryFolder) : ExportIo {
        override fun sourceFd(job: ExportJob): Int = 7
        override fun closeFd(fd: Int) {}
        override fun outputFile(job: ExportJob, target: Target): File = File(tmp.root, job.fileName)
    }

    private class FakePngWriterHolder

    /**
     * The wake-lock-aware foreground: the real ServiceWakeLock over the
     * STRICT handle, driven by the queue's own start/stop — the piece the
     * device actually runs, proven leak-free here.
     */
    private class WakeLockForeground : ExportForeground {
        val handle = StrictWakeLockHandle()
        val lock = ServiceWakeLock(handle)
        val events = mutableListOf<String>()

        override fun start(jobId: String, title: String) {
            events.add("start:$jobId")
        }

        override fun progress(jobId: String, framesDone: Int, framesTotal: Int) {
            events.add("progress:$framesDone/$framesTotal")
            // The sink's own rule: the first real frame-count report
            // acquires (the production sink does exactly this).
            if (framesTotal > 0) lock.begin(framesTotal.toLong())
        }

        override fun stop(jobId: String) {
            events.add("stop:$jobId")
            lock.end()
        }
    }

    private fun queue(
        store: ExportStore,
        foreground: ExportForeground,
    ): ExportQueue = ExportQueue(
        store,
        DngExporter(FakeDngRender(), freshEngine()),
        Mp4Exporter(FakeMp4Session(), { FakeWriter() }, freshEngine()),
        PhotoExporter(FakeMp4Session(), FakePngWriter(), freshEngine()),
        RecordingIo(tmp),
        foreground = foreground,
    )

    @Test
    fun queue_terminal_paths_all_release_the_lock() = runBlocking {
        // DONE, FAILED and the normal drain: every terminal path runs the
        // stop hook, the stop hook ends the lock — zero leaks at the end
        // of the drain (the strict fake's assertion is the proof).
        val store = store()
        store.add(job("j1"))
        store.add(job("j2", sourceId = "clip2").copy(state = State.QUEUED))
        val foreground = WakeLockForeground()
        queue(store, foreground).runAll()
        assertEquals(State.DONE, store.all()[0].state)
        assertEquals(State.DONE, store.all()[1].state)
        foreground.handle.strict.assertNoLeaks()
        // Two jobs, two acquires, two real releases.
        assertEquals(2, foreground.handle.strict.calls().count { it is StrictWakeLock.Event.Acquire })
    }

    @Test
    fun queue_a_cancelled_job_releases_too() = runBlocking {
        // The cooperative cancel unwinds at the frame boundary; the
        // terminal CANCELLED write rides the same stop hook — the brief's
        // "her yolda release" includes the cancel path.
        val store = store()
        store.add(job("j1", target = Target.MP4))
        val foreground = WakeLockForeground()
        val inFirst = CountDownLatch(1)
        val release = CountDownLatch(1)
        val session = object : Mp4Session {
            override fun open(fd: Int): Mp4SessionInfo? =
                Mp4SessionInfo(handle = 1L, frameCount = 3, width = 4, height = 4, cfa = 0, orientationDeg = 0)

            override fun renderFrame(handle: Long, frameIndex: Int, grade: GradeK, lutPath: String?, gyroPath: String?, chainWire: FloatArray?): ByteArray? {
                if (frameIndex == 0) {
                    inFirst.countDown()
                    release.await()
                }
                return ByteArray(4 * 4 * 3)
            }

            override fun framePts(handle: Long, frameIndex: Int): Long = frameIndex * 33_336L
            override fun audioInfo(handle: Long): IntArray? = null
            override fun readAudio(handle: Long): ShortArray? = null
            override fun close(handle: Long) {}
            override fun code(): Int = 0
            override fun stage(): Int = 0
            override fun detail(): String? = null
        }
        val q = ExportQueue(
            store,
            DngExporter(FakeDngRender(), freshEngine()),
            Mp4Exporter(session, { FakeWriter() }, freshEngine()),
            PhotoExporter(FakeMp4Session(), FakePngWriter(), freshEngine()),
            RecordingIo(tmp),
            foreground = foreground,
        )
        val drain = async(Dispatchers.Default) { q.runAll() }
        assertTrue(inFirst.await(5, TimeUnit.SECONDS))
        assertTrue(q.cancel("j1"))
        release.countDown()
        assertEquals(1, drain.await())
        assertEquals(State.CANCELLED, store.all().single().state)
        foreground.handle.strict.assertNoLeaks()
    }

    @Test
    fun queue_service_timeout_lands_the_failed_row_with_the_honest_detail() = runBlocking {
        // The service's onTimeout set the signal mid-job: the frame
        // boundary throws the cooperative stop, the job lands FAILED with
        // the timeout wording (never an eternal "Exporting…"), the drain
        // STOPS (a second queued job stays QUEUED — no work under a
        // revoked priority), and the lock is released (the stop hook rode
        // the terminal write).
        val store = store()
        store.add(job("j1", target = Target.MP4))
        store.add(job("j2", sourceId = "clip2", target = Target.MP4))
        val foreground = WakeLockForeground()
        val inFirst = CountDownLatch(1)
        val release = CountDownLatch(1)
        val session = object : Mp4Session {
            override fun open(fd: Int): Mp4SessionInfo? =
                Mp4SessionInfo(handle = 1L, frameCount = 3, width = 4, height = 4, cfa = 0, orientationDeg = 0)

            override fun renderFrame(handle: Long, frameIndex: Int, grade: GradeK, lutPath: String?, gyroPath: String?, chainWire: FloatArray?): ByteArray? {
                if (frameIndex == 0) {
                    inFirst.countDown()
                    release.await()
                }
                return ByteArray(4 * 4 * 3)
            }

            override fun framePts(handle: Long, frameIndex: Int): Long = frameIndex * 33_336L
            override fun audioInfo(handle: Long): IntArray? = null
            override fun readAudio(handle: Long): ShortArray? = null
            override fun close(handle: Long) {}
            override fun code(): Int = 0
            override fun stage(): Int = 0
            override fun detail(): String? = null
        }
        val q = ExportQueue(
            store,
            DngExporter(FakeDngRender(), freshEngine()),
            Mp4Exporter(session, { FakeWriter() }, freshEngine()),
            PhotoExporter(FakeMp4Session(), FakePngWriter(), freshEngine()),
            RecordingIo(tmp),
            foreground = foreground,
        )
        val drain = async(Dispatchers.Default) { q.runAll() }
        assertTrue(inFirst.await(5, TimeUnit.SECONDS))
        // The service's onTimeout arrives while frame 0 renders.
        ExportTimeoutSignal.set()
        release.countDown()
        assertEquals(1, drain.await()) // j1 ran; the drain stopped before j2
        val j1 = store.all().first { it.id == "j1" }
        assertEquals(State.FAILED, j1.state)
        assertEquals(ExportTimeoutDetail.EXPORT, j1.detail)
        val j2 = store.all().first { it.id == "j2" }
        assertEquals(State.QUEUED, j2.state) // parked: the service is gone
        foreground.handle.strict.assertNoLeaks()
        // The drain cleared the signal for the next session.
        assertFalse(ExportTimeoutSignal.isSet)
    }

    @Test
    fun queue_timeout_signal_before_the_drain_parks_every_queued_job() = runBlocking {
        // The signal set with NO job running (the service died between
        // drains): the drain's pick checks it first — nothing starts, the
        // jobs stay QUEUED, the signal clears for the next kick.
        val store = store()
        store.add(job("j1"))
        val foreground = WakeLockForeground()
        ExportTimeoutSignal.set()
        val ran = queue(store, foreground).runAll()
        assertEquals(0, ran)
        assertEquals(State.QUEUED, store.all().single().state)
        assertFalse(ExportTimeoutSignal.isSet)
        // And the next drain (the app runs again) is a normal one.
        assertEquals(1, queue(store, foreground).runAll())
        assertEquals(State.DONE, store.all().single().state)
        foreground.handle.strict.assertNoLeaks()
    }

    // ---- The PRODUCTION sink over the strict fake (audit finding 2) ------

    /**
     * The 09-audit gap: the production [ExportNotificationSink]'s terminal
     * wake-lock release (its own end() in onStopped, and the begin() in
     * onProgress) never ran under ANY JVM test — the queue tests drive
     * their own twin, so removing the sink's end() broke nothing (the
     * sabotage finding). This case runs the REAL sink class end to end
     * through the REAL controller: start -> progress (acquire) ->
     * stop (release), with the strict fake as the lock edge and a
     * recording edge as the framework side. The context argument is
     * unused on the edge path (no framework touch happens) — a null
     * Context is passed and the sink never dereferences it.
     */
    @Test
    fun production_sink_releases_the_wake_lock_on_progress_then_stop() {
        val handle = StrictWakeLockHandle()
        val lock = ServiceWakeLock(handle)
        val frameworkCalls = mutableListOf<String>()
        val edge = object : ExportNotificationSink.FrameworkEdge {
            override fun areNotificationsEnabled(): Boolean = true
            override fun notify(id: Int) {
                frameworkCalls.add("notify:$id")
            }

            override fun startForegroundService() {
                frameworkCalls.add("startFgs")
            }

            override fun startService() {
                frameworkCalls.add("startService")
            }
        }
        val sink = ExportNotificationSink(
            null, // the edge path never dereferences a context
            edge = edge,
            lockEdge = { lock },
        )
        // The controller drives the REAL sink through the same chain the
        // queue rides: start -> progress (acquire) -> stop (release).
        val controller = ExportForegroundController(sink)
        controller.start("j1", "Export.mp4")
        assertTrue(lock.held.not()) // start alone acquires nothing: no
        // frame count yet (the policy: acquire rides the first report).
        controller.progress("j1", 100, 1749)
        assertTrue(lock.held) // the production sink's begin() fired
        controller.stop("j1")
        assertFalse(lock.held) // the production sink's terminal end()
        // THE audit assertion: the production sink's own path released
        // the lock — zero leaks, one acquire, one real release.
        handle.strict.assertNoLeaks()
        assertEquals(1, handle.strict.calls().count { it is StrictWakeLock.Event.Acquire })
        assertEquals(1, handle.strict.calls().count { it is StrictWakeLock.Event.Release })
        // The late duplicate stop never reaches the platform lock.
        controller.stop("j1")
        assertEquals(1, handle.strict.calls().count { it is StrictWakeLock.Event.Release })
        handle.strict.assertNoLeaks()
        // And the framework side heard the whole chain, in order.
        assertEquals(
            listOf("startFgs", "notify:1", "startService"),
            frameworkCalls,
        )
    }

}
