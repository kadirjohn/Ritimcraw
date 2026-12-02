package com.ritim.ritimcraw.data.project2

import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaCheckTest {

    private val probe = FakeMediaProbe()
    private val ioPair = testIoDispatcher()
    private val io: CoroutineDispatcher = ioPair.first

    @After
    fun tearDown() {
        ioPair.second()
    }

    private fun checker(
        parallel: Int = 3,
        quickMs: Long = 5_000,
        deepMs: Long = 30_000,
    ) = MediaCheck(probe, io, parallel, quickMs, deepMs)

    private fun add(uri: String, size: Long = 500_000, name: String = "clip.mp4", mtime: Long = 1_000, dur: Long = 4_000): FakeFile =
        FakeFile(size, name, mtime, dur).also { probe.files[uri] = it }

    private fun baselineOf(uri: String): MediaFingerprint = MediaFingerprinter.capture(probe, uri)

    private fun req(id: String, uri: String, baseline: MediaFingerprint? = baselineOf(uri)) = MediaCheckRequest(id, uri, baseline)

    private fun final(vararg r: MediaCheckRequest, deep: Boolean = true) =
        runBlocking { withTimeout(20_000) { checker().checkAll(r.toList(), deep) } }

    // ---------------------------------------------------------------- one state per scenario

    @Test
    fun unchangedFileIsReadyAndDeepVerified() {
        add("u1")
        val s = final(req("a", "u1"))["a"]!!
        assertEquals(MediaState.READY, s.state)
        assertTrue(s.deepVerified)
        assertTrue(s.warnings.isEmpty())
        assertTrue(s.differences.isEmpty())
        assertNotNull(s.observed)
        assertTrue(s.observed!!.hasHash)
    }

    @Test
    fun missingFileIsNotFound() {
        val b = MediaFingerprint("x.mp4", 10, uri = "gone")
        val s = final(MediaCheckRequest("a", "gone", b))["a"]!!
        assertEquals(MediaState.NOT_FOUND, s.state)
    }

    @Test
    fun missingFileOnAwayStorageIsTemporarilyUnavailableNotNotFound() {
        probe.unreachable += "ssd"
        val s = final(MediaCheckRequest("a", "ssd", MediaFingerprint("x.mp4", 10, uri = "ssd")))["a"]!!
        assertEquals(MediaState.TEMPORARILY_UNAVAILABLE, s.state)
    }

    @Test
    fun droppedPermissionNeedsAccess() {
        add("u1")
        val r = req("a", "u1")
        probe.noPermission += "u1"
        assertEquals(MediaState.ACCESS_REQUIRED, final(r)["a"]!!.state)
    }

    @Test
    fun securityExceptionFromTheProviderNeedsAccess() {
        add("u1")
        val r = req("a", "u1")
        probe.failExists["u1"] = SecurityException("revoked")
        assertEquals(MediaState.ACCESS_REQUIRED, final(r)["a"]!!.state)
    }

    @Test
    fun grantLostBetweenQuickAndDeepIsAccessRequired() {
        add("u1")
        val r = req("a", "u1")
        probe.failSample["u1"] = SecurityException("revoked mid-check")
        val s = final(r)["a"]!!
        assertEquals(MediaState.ACCESS_REQUIRED, s.state)
    }

    @Test
    fun sizeChangeIsDifferentFileFromTheQuickPassAndReadsNoContent() {
        val f = add("u1")
        val r = req("a", "u1")
        f.size += 1
        val readBefore = probe.totalBytesRead() // the baseline capture above read its samples
        val s = final(r)["a"]!!
        assertEquals(MediaState.DIFFERENT_FILE, s.state)
        assertEquals(setOf(MediaDifference.SIZE), s.differences)
        assertEquals("a size mismatch must not trigger the content read", readBefore, probe.totalBytesRead())
    }

    @Test
    fun sameSizeButChangedContentBecomesDifferentFileAfterTheDeepPass() = runBlocking {
        val f = add("u1", size = 10L * MediaSampling.SAMPLE_BYTES)
        val r = req("a", "u1")
        val mid = MediaSampling.windows(f.size)[1].first + 5
        f.edits[mid] = (f.byteAt(mid) + 1).toByte()

        val snaps = checker().check(listOf(r)).toList()
        val quick = snaps.first { it["a"]!!.state == MediaState.READY }["a"]!!
        assertFalse("the quick answer cannot know yet", quick.deepVerified)
        val last = snaps.last()["a"]!!
        assertEquals(MediaState.DIFFERENT_FILE, last.state)
        assertEquals(setOf(MediaDifference.HASH), last.differences)
        assertTrue(last.deepVerified)
    }

    @Test
    fun onlyModifiedTimeChangedStaysReadyWithAWarning() {
        val f = add("u1")
        val r = req("a", "u1")
        f.mtime = 9_999
        val s = final(r)["a"]!!
        assertEquals(MediaState.READY, s.state)
        assertEquals(setOf(MediaWarning.MODIFIED_TIME_CHANGED), s.warnings)
        assertTrue(s.deepVerified)
    }

    @Test
    fun renamedInPlaceStaysReadyWithAWarning() {
        val f = add("u1")
        val r = req("a", "u1")
        f.name = "renamed.mp4"
        assertEquals(setOf(MediaWarning.NAME_CHANGED), final(r)["a"]!!.warnings)
    }

    @Test
    fun noBaselineIsReadyAndReturnsTheObservationToAdopt() {
        add("u1")
        val s = final(req("a", "u1", baseline = null))["a"]!!
        assertEquals(MediaState.READY, s.state)
        assertTrue(MediaWarning.NO_BASELINE in s.warnings)
        assertTrue(s.observed!!.hasHash)
        assertEquals(500_000L, s.observed!!.sizeBytes)
    }

    @Test
    fun flakyProviderIsTemporarilyUnavailableNeverNotFound() {
        add("u1")
        val r = req("a", "u1")
        probe.failExists["u1"] = IOException("provider died")
        assertEquals(MediaState.TEMPORARILY_UNAVAILABLE, final(r)["a"]!!.state)
    }

    @Test
    fun shortReadDuringTheHashIsTemporarilyUnavailable() {
        val f = add("u1")
        val r = req("a", "u1")
        f.size = 500_000 // same size, but the provider now returns fewer bytes:
        probe.failSample["u1"] = java.io.EOFException("file still syncing")
        assertEquals(MediaState.TEMPORARILY_UNAVAILABLE, final(r)["a"]!!.state)
    }

    @Test
    fun fileVanishingDuringTheDeepPassIsNotFound() {
        add("u1")
        val r = req("a", "u1")
        probe.failSample["u1"] = FileNotFoundException("deleted meanwhile")
        assertEquals(MediaState.NOT_FOUND, final(r)["a"]!!.state)
    }

    @Test
    fun aSlowProviderTimesOutAsTemporarilyUnavailable() {
        add("slow")
        val r = req("a", "slow")
        probe.existsLatencyMs = 5_000
        val t0 = System.nanoTime()
        val s = runBlocking { checker(quickMs = 150).checkAll(listOf(r)) }["a"]!!
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000
        assertEquals(MediaState.TEMPORARILY_UNAVAILABLE, s.state)
        assertTrue("timed out in ${elapsedMs}ms", elapsedMs < 3_000)
        assertTrue("the stuck call was interrupted", probe.interrupted.get() >= 1)
    }

    @Test
    fun aSlowContentReadKeepsTheQuickReadyAndFlagsTheSkippedCheck() {
        add("u1")
        val r = req("a", "u1")
        probe.sampleLatencyMs = 5_000
        val s = runBlocking { checker(deepMs = 150).checkAll(listOf(r)) }["a"]!!
        assertEquals(MediaState.READY, s.state)
        assertFalse(s.deepVerified)
        assertTrue(MediaWarning.DEEP_CHECK_SKIPPED in s.warnings)
    }

    @Test
    fun unknownSizeSkipsTheContentCheckHonestly() {
        add("u1")
        val r = MediaCheckRequest("a", "u1", MediaFingerprint("clip.mp4", uri = "u1"))
        // a provider that does not report a size
        val noSize = object : MediaProbe by probe {
            override fun size(uri: String) = -1L
        }
        val s = runBlocking { MediaCheck(noSize, io).checkAll(listOf(r)) }["a"]!!
        assertEquals(MediaState.READY, s.state)
        assertFalse(s.deepVerified)
        assertTrue(MediaWarning.DEEP_CHECK_SKIPPED in s.warnings)
    }

    @Test
    fun deepFalseNeverReadsContent() {
        add("u1")
        val r = req("a", "u1")
        val callsBefore = probe.sampleCalls.get() // the baseline capture above read its samples
        val s = final(r, deep = false)["a"]!!
        assertEquals(MediaState.READY, s.state)
        assertFalse(s.deepVerified)
        assertEquals(callsBefore, probe.sampleCalls.get())
    }

    // ---------------------------------------------------------------- bounds

    @Test
    fun hugeFilesAreNeverReadWhole() {
        val huge = 8_000_000_000_000L
        for (i in 1..4) add("big$i", size = huge)
        val reqs = (1..4).map { req("s$it", "big$it") }
        val all = final(*reqs.toTypedArray())
        assertTrue(all.values.all { it.state == MediaState.READY && it.deepVerified })
        for (i in 1..4) {
            val read = probe.bytesRead["big$i"]!!.get()
            // baseline capture + the check = two hashes per file; each at most 3 windows
            assertTrue("read $read bytes of an 8 TB file", read <= 2L * MediaSampling.MAX_BYTES_READ)
        }
    }

    @Test
    fun concurrencyNeverExceedsTheLimitButReachesIt() {
        for (i in 1..12) add("u$i")
        val reqs = (1..12).map { req("s$it", "u$it") }
        probe.existsLatencyMs = 40
        probe.sampleLatencyMs = 40
        probe.peakParallel.set(0)
        val all = runBlocking { checker(parallel = 3).checkAll(reqs) }
        assertEquals(12, all.size)
        assertTrue(all.values.all { it.state == MediaState.READY })
        assertEquals(3, probe.peakParallel.get())
    }

    @Test
    fun aLimitOfOneRunsStrictlyOneAtATime() {
        for (i in 1..5) add("u$i")
        val reqs = (1..5).map { req("s$it", "u$it") }
        probe.existsLatencyMs = 20
        probe.peakParallel.set(0)
        runBlocking { checker(parallel = 1).checkAll(reqs) }
        assertEquals(1, probe.peakParallel.get())
    }

    @Test
    fun noProbeCallRunsOnTheCallersThread() {
        for (i in 1..4) add("u$i")
        val reqs = (1..4).map { req("s$it", "u$it") }
        probe.threads.clear()
        val caller = Thread.currentThread().name
        runBlocking { checker().checkAll(reqs) }
        assertTrue(probe.threads.isNotEmpty())
        assertFalse(caller in probe.threads)
        assertTrue(probe.threads.all { it.startsWith("media-io-") })
    }

    // ---------------------------------------------------------------- flow shape

    @Test
    fun theFlowStartsAllCheckingThenAnswersQuickBeforeAnyDeepAnswer() = runBlocking {
        for (i in 1..5) add("u$i")
        val reqs = (1..5).map { req("s$it", "u$it") }
        val snaps = checker().check(reqs).toList()

        assertTrue(snaps.first().values.all { it.state == MediaState.CHECKING })
        assertEquals(reqs.map { it.sourceId }, snaps.first().keys.toList())
        assertTrue(snaps.last().values.all { it.state == MediaState.READY && it.deepVerified })

        // never a deep-verified answer while another source is still unanswered
        val firstDeep = snaps.indexOfFirst { s -> s.values.any { it.deepVerified } }
        assertTrue(firstDeep > 0)
        assertTrue(snaps[firstDeep].values.none { it.state == MediaState.CHECKING })
        // quick answers all precede it
        for (k in 0 until firstDeep) assertTrue(snaps[k].values.none { it.deepVerified })

        // 1 initial + 5 quick + 5 deep
        assertEquals(11, snaps.size)
        // per source: CHECKING -> READY(quick) -> READY(deep), monotone
        for (r in reqs) {
            val seq = snaps.map { it[r.sourceId]!! }
            val rank = seq.map { if (it.state == MediaState.CHECKING) 0 else if (!it.deepVerified) 1 else 2 }
            assertEquals(rank.sorted(), rank)
        }
    }

    @Test
    fun anEmptyRequestListEmitsOneEmptySnapshot() = runBlocking {
        val snaps = checker().check(emptyList()).toList()
        assertEquals(listOf(emptyMap<SourceId, MediaStatus>()), snaps)
    }

    @Test(expected = IllegalArgumentException::class)
    fun duplicateSourceIdsAreRejected() {
        add("u1")
        checker().check(listOf(req("a", "u1"), req("a", "u1")))
    }

    @Test
    fun mixedFleetEachGetsItsOwnState() {
        add("ok"); val ch = add("changed"); add("perm"); add("flaky")
        val rOk = req("ok", "ok"); val rCh = req("changed", "changed"); val rPerm = req("perm", "perm"); val rFl = req("flaky", "flaky")
        val rGone = MediaCheckRequest("gone", "gone", MediaFingerprint("g.mp4", 1))
        ch.size += 10
        probe.noPermission += "perm"
        probe.failExists["flaky"] = IOException("net")
        val all = final(rOk, rCh, rPerm, rFl, rGone)
        assertEquals(MediaState.READY, all["ok"]!!.state)
        assertEquals(MediaState.DIFFERENT_FILE, all["changed"]!!.state)
        assertEquals(MediaState.ACCESS_REQUIRED, all["perm"]!!.state)
        assertEquals(MediaState.TEMPORARILY_UNAVAILABLE, all["flaky"]!!.state)
        assertEquals(MediaState.NOT_FOUND, all["gone"]!!.state)
    }

    // ---------------------------------------------------------------- cancellation

    @Test
    fun cancellingTheCollectorInterruptsStuckProbesAndStartsNoMore() {
        for (i in 1..9) add("u$i")
        val reqs = (1..9).map { req("s$it", "u$it") }
        probe.existsLatencyMs = 10_000 // every exists() hangs
        val started = CountDownLatch(3)
        val watcher = object : MediaProbe by probe {
            override fun exists(uri: String): Boolean {
                started.countDown()
                return probe.exists(uri)
            }
        }
        runBlocking {
            // off the runBlocking thread: this thread blocks on the latch below
            val job = launch(Dispatchers.Default) {
                // timeouts far above the hang: only cancellation may end these calls
                MediaCheck(watcher, io, 3, quickTimeoutMs = 120_000, deepTimeoutMs = 120_000).check(reqs).toList()
            }
            assertTrue("3 probes in flight", started.await(5, TimeUnit.SECONDS))
            val t0 = System.nanoTime()
            job.cancel()
            job.join()
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue("cancel returned in ${ms}ms", ms < 3_000)
        }
        // Cancellation propagates through the job tree while the first
        // interrupted calls already release their permits, so on a loaded
        // machine a queued source can be handed a permit and enter the probe
        // just before its own job is reached — it is then interrupted too.
        // The contract that matters: every call that started was
        // interrupted (none ran to completion), no call starts once the
        // cancel has finished, and the bound of 3 in flight held.
        val deadline = System.nanoTime() + 15_000_000_000L
        while (probe.interrupted.get() < probe.existsCalls.get() && System.nanoTime() < deadline) Thread.sleep(10)
        val startedAtCancel = probe.existsCalls.get()
        assertTrue("at least the three in-flight calls ran", startedAtCancel >= 3)
        assertEquals("every started probe call was interrupted", startedAtCancel, probe.interrupted.get())
        Thread.sleep(300)
        assertEquals("no source was started after the cancel finished", startedAtCancel, probe.existsCalls.get())
        assertTrue("never more than 3 in flight (max ${probe.peakParallel.get()})", probe.peakParallel.get() <= 3)
    }

    @Test
    fun aCancelledCheckDoesNotLeakIntoALaterOne() = runBlocking {
        add("u1")
        val r = req("a", "u1")
        val c = checker()
        val job = async { c.check(listOf(r)).toList() }
        job.cancel()
        val second = c.checkAll(listOf(r))
        assertEquals(MediaState.READY, second["a"]!!.state)
    }
}
