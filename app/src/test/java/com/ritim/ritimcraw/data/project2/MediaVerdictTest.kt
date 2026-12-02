package com.ritim.ritimcraw.data.project2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaVerdictTest {

    private val algo = MediaSampling.ALGORITHM

    private fun fp(
        name: String = "a.mp4",
        size: Long = 1000,
        mtime: Long = 5,
        dur: Long = -1,
        hash: String = "h1",
    ) = MediaFingerprint(name, size, dur, mtime, hash, if (hash.isEmpty()) "" else algo, "u")

    private fun verdict(b: MediaFingerprint?, o: MediaFingerprint) = MediaVerdict.compare(b, o)

    @Test
    fun noBaselineIsReadyWithAWarning() {
        val v = verdict(null, fp())
        assertEquals(MediaState.READY, v.state)
        assertEquals(setOf(MediaWarning.NO_BASELINE), v.warnings)
    }

    @Test
    fun identicalIsReadyAndSilent() {
        val v = verdict(fp(), fp())
        assertEquals(MediaState.READY, v.state)
        assertTrue(v.warnings.isEmpty() && v.differences.isEmpty())
    }

    @Test
    fun onlyModifiedTimeChangedIsReadyWithWarning() {
        val v = verdict(fp(mtime = 5), fp(mtime = 99))
        assertEquals(MediaState.READY, v.state)
        assertEquals(setOf(MediaWarning.MODIFIED_TIME_CHANGED), v.warnings)
    }

    @Test
    fun onlyNameChangedIsReadyWithWarning() {
        val v = verdict(fp(name = "a.mp4"), fp(name = "b.mp4"))
        assertEquals(MediaState.READY, v.state)
        assertEquals(setOf(MediaWarning.NAME_CHANGED), v.warnings)
    }

    @Test
    fun sizeChangeIsADifferentFile() {
        val v = verdict(fp(size = 1000), fp(size = 1001, hash = ""))
        assertEquals(MediaState.DIFFERENT_FILE, v.state)
        assertEquals(setOf(MediaDifference.SIZE), v.differences)
    }

    @Test
    fun hashChangeWithSameSizeIsADifferentFile() {
        val v = verdict(fp(hash = "h1"), fp(hash = "h2"))
        assertEquals(MediaState.DIFFERENT_FILE, v.state)
        assertEquals(setOf(MediaDifference.HASH), v.differences)
    }

    @Test
    fun sizeAndHashBothReported() {
        val v = verdict(fp(size = 1, hash = "h1"), fp(size = 2, hash = "h2"))
        assertEquals(setOf(MediaDifference.SIZE, MediaDifference.HASH), v.differences)
    }

    @Test
    fun hashesFromDifferentAlgorithmsAreNotComparable() {
        val old = fp(hash = "h1").copy(hashAlgorithm = "other-v0")
        val v = verdict(old, fp(hash = "h2"))
        assertEquals(MediaState.READY, v.state)
    }

    @Test
    fun unknownSizeOnEitherSideDoesNotCountAsDifference() {
        assertEquals(MediaState.READY, verdict(fp(size = -1, hash = ""), fp(size = 77, hash = "")).state)
    }

    @Test
    fun durationAloneDecidesOnlyWhenNothingElseIsComparable() {
        val b = fp(size = -1, hash = "", dur = 10_000)
        val o = fp(size = -1, hash = "", dur = 20_000)
        val v = verdict(b, o)
        assertEquals(MediaState.DIFFERENT_FILE, v.state)
        assertEquals(setOf(MediaDifference.DURATION), v.differences)
    }

    @Test
    fun durationDriftWithAgreeingContentIsOnlyAWarning() {
        val v = verdict(fp(dur = 10_000), fp(dur = 20_000))
        assertEquals(MediaState.READY, v.state)
        assertTrue(MediaWarning.DURATION_DRIFT in v.warnings)
    }

    @Test
    fun durationWithinToleranceIsIgnored() {
        assertEquals(100L, MediaVerdict.durationToleranceMs(5_000))
        assertEquals(1_000L, MediaVerdict.durationToleranceMs(100_000))
        val v = verdict(fp(size = -1, hash = "", dur = 10_000), fp(size = -1, hash = "", dur = 10_090))
        assertEquals(MediaState.READY, v.state)
        assertTrue(v.warnings.isEmpty())
    }
}
