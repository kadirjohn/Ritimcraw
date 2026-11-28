package com.ritim.ritimcraw.engine

import com.ritim.ritimcraw.data.ClipDeletion
import com.ritim.ritimcraw.data.FakeResolver
import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.GradeStore
import com.ritim.ritimcraw.data.SourceRepository
import com.ritim.ritimcraw.data.ThumbnailStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** The analysis cache, the run policy, the service state machine and the delete hook (S4). */
class ImageStabAnalysisServiceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() {
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    private fun cache() = ImageStabCache(File(tmp.root, "cache/imagestab"))

    // ---- cache ----

    @Test
    fun cacheKeyIsFingerprintPlusAnalysisVersionOnly() {
        val c = cache()
        assertEquals("abc-v${ImageStabCache.ANALYSIS_VERSION}.ristab", c.fileFor("abc").name)
        assertFalse(c.isComplete("abc"))
        File(c.targetPath("abc")).writeText("x")
        assertTrue(c.isComplete("abc"))
        // a different version is not this analysis
        File(c.fileFor("abc").parentFile, "def-v999.ristab").writeText("x")
        assertFalse(c.isComplete("def"))
    }

    @Test
    fun cacheDeleteRemovesEveryVersionAndCheckpointOfOneFingerprint() {
        val c = cache()
        val dir = File(c.targetPath("abc")).parentFile
        File(dir, "abc-v1.ristab").writeText("x")
        File(dir, "abc-v1.ristab.part").writeText("x")
        File(dir, "abc-v0.ristab").writeText("x")
        File(dir, "abcd-v1.ristab").writeText("x") // another fingerprint sharing a prefix
        File(dir, "zzz-v1.ristab").writeText("x")
        assertEquals(3, c.delete("abc"))
        assertEquals(listOf("abcd-v1.ristab", "zzz-v1.ristab"), dir.list()!!.sorted())
        assertEquals(0, c.delete("")) // never a wildcard
        assertEquals(0, c.delete("nope"))
    }

    // ---- policy ----

    @Test
    fun policyTable() {
        val d = ImageStabRunPolicy::decide
        assertNull(d(false, false, null, false))
        assertNull(d(false, false, 0.5f, false))
        assertEquals(ImageStabPause.EXPORT, d(true, true, 0.99f, false)) // export wins
        assertEquals(ImageStabPause.PLAYBACK, d(false, true, 0.99f, false))
        assertEquals(ImageStabPause.THERMAL, d(false, false, 0.85f, false))
        assertNull(d(false, false, Float.NaN, false))
        // hysteresis: once thermally paused it stays paused until clearly cool
        assertEquals(ImageStabPause.THERMAL, d(false, false, 0.75f, true))
        assertNull(d(false, false, 0.75f, false))
        assertNull(d(false, false, 0.69f, true))
    }

    // ---- service ----

    private class FakeSignals : ImageStabSignals {
        @Volatile var exporting = false
        @Volatile var playing = false
        @Volatile var headroom: Float? = null
        override fun exporting() = exporting
        override fun playing() = playing
        override fun thermalHeadroom() = headroom
    }

    /**
     * Writes the final file after [framesNeeded] "frames" of work in total
     * across calls, honoring cancel with a kept checkpoint counter (the
     * native resume contract: progress survives a cancelled run).
     *
     * Slot contract (mirrors the native bridge exactly — the fake-object
     * rule: a fake that skips a real hardware rule hides the bug the JVM
     * could have caught; this one hid the encoded leg's jobNew-inUse
     * rejection until 2026-11-28): [jobNew] owns the slot (inUse=true),
     * [jobFree] releases it, and a push session opens ONLY on an OWNED
     * slot with NO session already on it — an unallocated slot or a
     * double begin is refused with -1, exactly like
     * nativeImageStabPushAnalyzeBegin.
     */
    private class FakeBackend(val framesNeeded: Int = 40, val frameMs: Long = 5) : ImageStabBackend {
        val cancelFlags = HashMap<Int, AtomicBoolean>()
        val doneFrames = AtomicInteger(0) // the "checkpoint"
        val analyzeCalls = AtomicInteger(0)
        val beginCalls = AtomicInteger(0)
        val running = AtomicBoolean(false)
        var nextJob = 0
        var failWith: Int? = null
        private val ownedJobs = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
        private val openPushSessions = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
        override fun jobNew(): Int = synchronized(this) { nextJob++.also { cancelFlags[it] = AtomicBoolean(false); ownedJobs.add(it) } }
        override fun jobFree(job: Int) { ownedJobs.remove(job) }
        override fun jobCancel(job: Int) { cancelFlags[job]?.set(true) }
        override fun jobProgress(job: Int): LongArray = longArrayOf(doneFrames.get().toLong(), framesNeeded.toLong())
        override fun analyze(fd: Int, finalFile: String, job: Int, threads: Int): Int {
            analyzeCalls.incrementAndGet()
            running.set(true)
            try {
                failWith?.let { return it }
                while (doneFrames.get() < framesNeeded) {
                    if (cancelFlags[job]!!.get()) return 1
                    Thread.sleep(frameMs)
                    doneFrames.incrementAndGet()
                }
                File(finalFile).also { it.parentFile.mkdirs() }.writeText("done")
                return 0
            } finally {
                running.set(false)
            }
        }

        // Push-mode (encoded leg): the raw analyze contract in miniature —
        // pushBegin opens (ONLY on an owned, session-free slot), each
        // pushFrame counts one frame, pushEnd writes the final file when
        // all frames arrived and closes the session.
        override fun pushBegin(finalFile: String, expectedFrames: Int, job: Int): Int {
            beginCalls.incrementAndGet()
            if (job !in ownedJobs || !openPushSessions.add(job)) return -1
            lastFile = finalFile
            return job
        }
        override fun pushFrame(slot: Int, luma: ByteArray, w: Int, h: Int, ptsUs: Long): Int {
            running.set(true)
            try {
                if (cancelFlags[slot]!!.get()) return 1
                Thread.sleep(frameMs)
                doneFrames.incrementAndGet()
                return 0
            } finally {
                running.set(false)
            }
        }
        override fun pushSeed(slot: Int, luma: ByteArray, w: Int, h: Int): Int = 0
        override fun pushEnd(slot: Int): Int {
            if (!openPushSessions.remove(slot)) return 2
            if (cancelFlags[slot]!!.get()) return 1
            return if (doneFrames.get() >= framesNeeded) {
                File(lastFile).also { it.parentFile.mkdirs() }.writeText("done")
                0
            } else {
                2
            }
        }
        var lastFile: String = ""
    }

    private val fds = ImageStabFdSource(open = { 7 }, close = {})

    private fun service(b: ImageStabBackend, s: ImageStabSignals, c: ImageStabCache = cache()) =
        ImageStabAnalysisService(c, b, s, scope, ioDispatcher = Dispatchers.IO, pollMs = 10L)

    @Test
    fun runsToDoneAndWritesTheKeyedFile() = runBlocking {
        val c = cache()
        val svc = service(FakeBackend(), FakeSignals(), c)
        assertEquals(ImageStabStatus.Idle(false), svc.status("fp"))
        svc.request("fp", fds)
        withTimeout(10_000) { svc.awaitTerminal("fp") }
        assertEquals(ImageStabStatus.Done, svc.status("fp"))
        assertTrue(c.isComplete("fp"))
        // a second request is a no-op Done (no re-analysis)
        assertNull(svc.request("fp", fds))
    }

    @Test
    fun standsDownDuringExportThenResumesFromItsCheckpoint() = runBlocking {
        val b = FakeBackend(framesNeeded = 200, frameMs = 5)
        val sig = FakeSignals()
        val svc = service(b, sig)
        svc.request("fp", fds)
        // let it run a little, then an export starts
        withTimeout(10_000) { while (b.doneFrames.get() < 10) delay(5) }
        sig.exporting = true
        withTimeout(10_000) { while (svc.status("fp") !is ImageStabStatus.Paused) delay(5) }
        assertEquals(ImageStabPause.EXPORT, (svc.status("fp") as ImageStabStatus.Paused).reason)
        val frozenAt = b.doneFrames.get()
        delay(150)
        assertEquals("no progress while an export runs", frozenAt, b.doneFrames.get())
        assertFalse(b.running.get())
        // export ends: the SECOND analyze call resumes and finishes
        sig.exporting = false
        withTimeout(15_000) { svc.awaitTerminal("fp") }
        assertEquals(ImageStabStatus.Done, svc.status("fp"))
        assertTrue("resumed in a new native call", b.analyzeCalls.get() >= 2)
        assertEquals(200, b.doneFrames.get()) // no frame was redone
    }

    @Test
    fun standsDownWhileHotAndWhilePlaying() = runBlocking {
        val b = FakeBackend(framesNeeded = 400, frameMs = 5)
        val sig = FakeSignals()
        sig.playing = true
        val svc = service(b, sig)
        svc.request("fp", fds)
        withTimeout(5_000) { while (svc.status("fp") !is ImageStabStatus.Paused) delay(5) }
        assertEquals(ImageStabPause.PLAYBACK, (svc.status("fp") as ImageStabStatus.Paused).reason)
        assertEquals(0, b.analyzeCalls.get())
        sig.playing = false
        sig.headroom = 0.95f
        withTimeout(5_000) {
            while ((svc.status("fp") as? ImageStabStatus.Paused)?.reason != ImageStabPause.THERMAL) delay(5)
        }
        assertEquals(0, b.analyzeCalls.get())
        sig.headroom = 0.2f
        withTimeout(10_000) { while (b.doneFrames.get() < 400) delay(10) }
        withTimeout(10_000) { svc.awaitTerminal("fp") }
        assertEquals(ImageStabStatus.Done, svc.status("fp"))
    }

    @Test
    fun userCancelKeepsTheCheckpointAndDoesNotResumeByItself() = runBlocking {
        val b = FakeBackend(framesNeeded = 2000, frameMs = 5)
        val svc = service(b, FakeSignals())
        svc.request("fp", fds)
        withTimeout(10_000) { while (b.doneFrames.get() < 5) delay(5) }
        svc.cancel("fp")
        withTimeout(10_000) { svc.awaitTerminal("fp") }
        assertTrue(svc.status("fp") is ImageStabStatus.Idle)
        val kept = b.doneFrames.get()
        assertTrue(kept in 5 until 2000)
        delay(100)
        assertEquals("a cancelled run stays stopped", kept, b.doneFrames.get())
    }

    @Test
    fun ensureIsUrgentAndIgnoresThePausePolicy() = runBlocking {
        val sig = FakeSignals()
        sig.exporting = true // the export itself is what waits for the analysis
        val b = FakeBackend(framesNeeded = 20, frameMs = 2)
        val svc = service(b, sig)
        assertTrue(withTimeout(10_000) { svc.ensure("fp", fds) })
        assertEquals(1, b.analyzeCalls.get())
    }

    @Test
    fun failureIsReportedNotSwallowed() = runBlocking {
        val b = FakeBackend()
        b.failWith = 2
        val svc = service(b, FakeSignals())
        assertFalse(withTimeout(10_000) { svc.ensure("fp", fds) })
        assertEquals(ImageStabStatus.Failed(2), svc.status("fp"))
        val noFd = ImageStabFdSource(open = { -1 }, close = {})
        assertFalse(withTimeout(10_000) { svc.ensure("fp2", noFd) })
        assertEquals(ImageStabStatus.Failed(ImageStabAnalysisService.CODE_OPEN), svc.status("fp2"))
    }

    // ---- delete hook ----

    @Test
    fun deletingAClipDeletesItsAnalysisAndOnlyItsAnalysis() {
        val project = File(tmp.root, "project.json")
        val sources = SourceRepository(FakeResolver("clip-a".toByteArray()), project)
        val grades = GradeStore(project)
        val thumbs = ThumbnailStore(File(tmp.root, "thumbs"))
        val a = sources.import("content://clip/a")
        val c = cache()
        File(c.targetPath(a.fingerprint)).writeText("x")
        File(c.targetPath(a.fingerprint) + ".part").writeText("x")
        File(c.targetPath("someone-else")).writeText("x")
        grades.put(a.id, GradeK(stabilization = true, stabilizationEngine = 1))

        val svc = service(FakeBackend(), FakeSignals(), c)
        ClipDeletion.delete(listOf(a.id), sources, grades, thumbs, imageStab = svc)

        assertFalse(c.isComplete(a.fingerprint))
        assertFalse(c.hasPartial(a.fingerprint))
        assertTrue(c.isComplete("someone-else"))
        assertTrue(sources.all().isEmpty())
        // ids that are not records are no-ops
        ClipDeletion.delete(listOf("nope"), sources, grades, thumbs, imageStab = svc)
        assertTrue(c.isComplete("someone-else"))
    }

    @Test
    fun deletingWhileAnalyzingStopsTheRunAndLeavesNoFiles() = runBlocking {
        val c = cache()
        val b = FakeBackend(framesNeeded = 4000, frameMs = 5)
        val svc = service(b, FakeSignals(), c)
        svc.request("fp", fds)
        withTimeout(10_000) { while (b.doneFrames.get() < 5) delay(5) }
        File(c.targetPath("fp") + ".part").writeText("checkpoint") // what native keeps
        svc.forget("fp")
        withTimeout(10_000) { while (b.running.get()) delay(5) }
        delay(100)
        assertFalse(c.hasPartial("fp"))
        assertFalse(c.isComplete("fp"))
    }

    // ---- push-mode slot contract (the encoded leg, finding 1 of the
    // 2026-11-28 audit): jobNew OWNS the slot, pushBegin opens ONLY on an
    // owned session-free slot — the native bridge rejects the opposite
    // shape, and the fake must model that or the JVM hides the bug
    // (the old fake returned `job` unconditionally, so the service's
    // jobNew-then-pushBegin order was never exercised against a refusal).

    @Test
    fun pushBegin_refusesAnUnallocatedSlot_andADoubleBegin() {
        val b = FakeBackend()
        // An allocated slot opens (the service's own order).
        val job = b.jobNew()
        assertEquals(job, b.pushBegin("/tmp/x.ristab", 10, job))
        // A second begin on the same slot is refused (one session per slot).
        assertEquals(-1, b.pushBegin("/tmp/y.ristab", 10, job))
        // End closes the session; a begin may then open again.
        assertEquals(2, b.pushEnd(job)) // incomplete: no frames pushed
        assertEquals(job, b.pushBegin("/tmp/x.ristab", 10, job))
        // A slot that was never allocated (no jobNew) is refused.
        assertEquals(-1, b.pushBegin("/tmp/z.ristab", 10, 99))
        // jobFree releases the ownership: a begin on a freed slot is refused.
        b.pushEnd(job)
        b.jobFree(job)
        assertEquals(-1, b.pushBegin("/tmp/x.ristab", 10, job))
    }

    @Test
    fun pushEnd_onASlotWithNoSessionIsBad() {
        val b = FakeBackend()
        assertEquals(-1, b.pushBegin("x", 1, 7)) // 7 was never allocated
        assertEquals(2, b.pushEnd(7)) // no session to close
    }

    /**
     * The encoded leg end to end through the REAL feeder
     * ([ImageStabEncodedSource]): the fake decoder hands out Y planes, the
     * feeder downscales them, the service opens the session on the jobNew'd
     * slot, pushes every frame and writes the keyed file. This is the JVM
     * regression lock for the 2026-11-28 finding 1: with the old
     * accept-anything fake the run reached Done, while the REAL native
     * pushBegin rejected the slot the service itself owned (jobNew set
     * inUse, the bridge required !inUse) — the device leg died with
     * Failed(100) before its first frame.
     */
    @Test
    fun encodedRunFeedsEveryFrameAndReachesDone() = runBlocking {
        val c = cache()
        val b = FakeBackend(framesNeeded = 6, frameMs = 1)
        val feeder = encodedFeeder(frames = 6)
        val svc = service(b, FakeSignals(), c)
        svc.requestEncoded("fp", feeder.src)
        withTimeout(10_000) { svc.awaitTerminal("fp") }
        assertEquals(ImageStabStatus.Done, svc.status("fp"))
        assertTrue(c.isComplete("fp"))
        // The whole clip was fed (the begin/frame/end order the native
        // contract pins): 6 frames reached the analyzer through the
        // feeder's own downscale path.
        assertEquals(6, feeder.decodes)
        assertEquals("the session opened on the jobNew'd slot", 1, b.beginCalls.get())
        assertEquals("a Done request is a no-op afterwards", null, svc.requestEncoded("fp", feeder.src))
        feeder.src.close()
    }

    @Test
    fun encodedRunFailsHonestlyWhenTheSlotIsRefused() = runBlocking {
        // A backend whose pushBegin always refuses (all slots busy): the
        // service must report Failed(NO_JOB_SLOT), never hang and never
        // write the file — the exact code the device showed before the
        // bridge fix.
        val c = cache()
        val b = object : ImageStabBackend by FakeBackend(framesNeeded = 6) {
            override fun pushBegin(finalFile: String, expectedFrames: Int, job: Int): Int = -1
        }
        val feeder = encodedFeeder(frames = 6)
        val svc = service(b, FakeSignals(), c)
        svc.requestEncoded("fp", feeder.src)
        withTimeout(10_000) { svc.awaitTerminal("fp") }
        assertEquals(ImageStabStatus.Failed(ImageStabAnalysisService.CODE_NO_JOB_SLOT), svc.status("fp"))
        assertFalse(c.isComplete("fp"))
        feeder.src.close()
    }

    @Test
    fun encodedRunFailsHonestOnADecodeFailure() = runBlocking {
        // The feeder cannot decode the last frame: the run reports
        // Failed(CODE_DECODE) and no file is written.
        val c = cache()
        val b = FakeBackend(framesNeeded = 6, frameMs = 1)
        val feeder = encodedFeeder(frames = 6, failAt = 4)
        val svc = service(b, FakeSignals(), c)
        svc.requestEncoded("fp", feeder.src)
        withTimeout(10_000) { svc.awaitTerminal("fp") }
        assertEquals(ImageStabStatus.Failed(ImageStabAnalysisService.CODE_DECODE), svc.status("fp"))
        assertFalse(c.isComplete("fp"))
        feeder.src.close()
    }

    @Test
    fun encodedEnsureIsUrgentAndIgnoresThePausePolicy() = runBlocking {
        val sig = FakeSignals()
        sig.exporting = true
        val b = FakeBackend(framesNeeded = 4, frameMs = 1)
        val feeder = encodedFeeder(frames = 4)
        val svc = service(b, sig)
        assertTrue(withTimeout(10_000) { svc.ensureEncoded("fp", feeder.src) })
        assertTrue(svc.status("fp") is ImageStabStatus.Done)
        feeder.src.close()
    }

    /** A JVM-safe [ImageStabEncodedSource] over a fake [EncodedSource]. */
    private class FeederHarness(val frames: Int, val failAt: Int = -1) {
        private val decoder = FakeFrameDecoder(frames) { index -> failAt >= 0 && index >= failAt }
        val src = ImageStabEncodedSource(
            fdOpener = { 42 },
            sourceFactory = {
                EncodedSource(
                    reader = FakeTrackReader(frames),
                    decoder = decoder,
                    developer = object : EncodedDeveloper {
                        override fun develop(
                            frame: YuvFrameK,
                            color: EncodedColorSpec,
                            orientationDeg: Int,
                            grade: GradeK,
                            lutPath: String?,
                            chainWire: FloatArray?,
                        ): IntArray? = null // never reached: the feeder reads planes, it never develops
                        override fun code(): Int = 0
                        override fun stage(): Int = 0
                        override fun detail(): String? = null
                    },
                    gpuDeveloper = null, // no GPU door on the JVM
                    readAhead = false,
                )
            },
        )
        /** The decodes that actually produced planes (the feeder's view). */
        val decodes: Int get() = decoder.readCount.get()
    }

    private fun encodedFeeder(frames: Int, failAt: Int = -1): FeederHarness =
        FeederHarness(frames, failAt)

    /**
     * The MediaExtractor boundary on the JVM: a track of [count] sync
     * samples whose ptsUs are i * 33_366 (a 29.97 fps grid).
     * 08-STRICT: a released reader refuses reads (the closed-fd rule).
     */
    private class FakeTrackReader(private val count: Int) : EncodedTrackReader {
        private var cursor = -1
        private var released = false
        override fun open(fd: Int): EncodedOpenOutcome {
            check(!released && cursor == -1) { "open can be called once; use a new reader" }
            return EncodedOpenOutcome.Opened(
                format = EncodedVideoFormat(
                    mime = "video/avc",
                    width = 64,
                    height = 48,
                    orientationDeg = 0,
                    color = EncodedColorSpec.legacy8bit(),
                    codecConfig = listOf(byteArrayOf(1, 2)),
                ),
                index = EncodedSampleIndex(
                    ptsUs = LongArray(count) { it * 33_366L },
                    sync = BooleanArray(count) { true },
                ),
                sampleRate = 0,
                channels = 0,
            ).also { cursor = count } // end of stream after indexing (the contract)
        }

        override fun seekTo(ptsUs: Long) {
            check(!released) { "the reader was released (fd closed)" }
            check(cursor >= 0) { "open the clip first" }
            cursor = 0
        }

        override fun readSample(): EncodedSample? {
            check(!released) { "the reader was released (fd closed)" }
            if (cursor < 0) return null
            if (cursor >= count) return null
            val s = EncodedSample(ByteArray(4), cursor * 33_366L, true)
            cursor++
            return s
        }

        override fun release() { released = true }
    }

    /**
     * The MediaCodec boundary on the JVM: every queued sample decodes to a
     * 64x48 luma plane whose bytes encode the frame index; [refuseAt] lets
     * a test make one decode fail (the honest stop path).
     * 08-STRICT: the real MediaCodec usage-order rules via
     * [StrictCodecLifecycle] — pre-configure use, a second configure and
     * post-release use throw the way the real codec does.
     */
    private class FakeFrameDecoder(
        private val count: Int,
        private val refuseAt: (Int) -> Boolean = { false },
    ) : EncodedFrameDecoder {
        private val lifecycle = StrictCodecLifecycle()
        private val pending = ArrayList<EncodedSample>()
        private val decoded = HashMap<Int, Int>() // pts -> index
        var readCount = AtomicInteger()

        override fun configure(format: EncodedVideoFormat): String? {
            lifecycle.enterConfigure()
            lifecycle.configureDone()
            return null
        }

        override fun flush() {
            lifecycle.requireAlive("flush")
            pending.clear()
        }

        override fun queueSample(sample: EncodedSample) {
            lifecycle.requireConfigured("queueSample")
            pending.add(sample)
        }

        override fun queueEos() {
            lifecycle.requireConfigured("queueEos")
        }

        override fun dequeueFrame(timeoutUs: Long): YuvPlanes? =
            dequeueFrame(timeoutUs, copyPixels = true)

        override fun dequeueFrame(timeoutUs: Long, copyPixels: Boolean): YuvPlanes? {
            lifecycle.requireConfigured("dequeueFrame")
            if (pending.isEmpty()) return null
            val s = pending.removeAt(0)
            val index = (s.ptsUs / 33_366L).toInt()
            if (refuseAt(index)) return null // this decode fails honestly
            readCount.incrementAndGet()
            val y = ByteArray(64 * 48) { ((index * 7 + it) and 0xFF).toByte() }
            val c = ByteArray(32 * 24)
            return YuvPlanes(
                ptsUs = s.ptsUs,
                width = 64,
                height = 48,
                y = YuvPlane(y, 0, 64, 1),
                u = YuvPlane(c, 0, 32, 1),
                v = YuvPlane(c, 0, 32, 1),
            )
        }

        override fun release() { lifecycle.release() }
    }
}
