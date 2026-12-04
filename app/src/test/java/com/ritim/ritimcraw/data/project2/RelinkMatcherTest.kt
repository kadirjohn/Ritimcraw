package com.ritim.ritimcraw.data.project2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RelinkMatcherTest {

    private val algo = MediaSampling.ALGORITHM

    private fun fp(
        name: String,
        size: Long = 1_000,
        hash: String = "",
        uri: String = "content://folder/$name",
        dur: Long = -1,
        mtime: Long = -1,
    ) = MediaFingerprint(name, size, dur, mtime, hash, if (hash.isEmpty()) "" else algo, uri)

    private val missing = fp("IMG_0001.mp4", hash = "H")

    @Test
    fun sameContentUnderADifferentNameIsConfirmedAndRanksFirst() {
        val ranked = RelinkMatcher.rank(
            missing,
            listOf(fp("holiday-final.mp4", hash = "H"), fp("IMG_0001.mp4", size = 1_000, hash = "")),
        )
        assertEquals("holiday-final.mp4", ranked[0].candidate.displayName)
        assertEquals(RelinkConfidence.CONFIRMED, ranked[0].confidence)
        assertFalse(ranked[0].needsHash)
        assertTrue(ranked[0].score >= 0.90)
    }

    @Test
    fun sameNameWithDifferentContentNeverMatches() {
        val ranked = RelinkMatcher.rank(missing, listOf(fp("IMG_0001.mp4", hash = "OTHER")))
        assertTrue(ranked.isEmpty())
    }

    @Test
    fun sameNameWithDifferentSizeNeverMatches() {
        assertTrue(RelinkMatcher.rank(missing, listOf(fp("IMG_0001.mp4", size = 1_001))).isEmpty())
    }

    @Test
    fun sameSizeAndSimilarNameWithoutAHashIsLikelyAndAsksForTheHash() {
        val r = RelinkMatcher.rank(missing, listOf(fp("IMG_0001.mp4")))
        assertEquals(1, r.size)
        assertEquals(RelinkConfidence.LIKELY, r[0].confidence)
        assertTrue(r[0].needsHash)
        assertTrue(r[0].score < 0.90) // never outranks a hash-confirmed match
    }

    @Test
    fun sameSizeButUnrelatedNameIsOnlyPossible() {
        val r = RelinkMatcher.rank(missing, listOf(fp("zzzz.mov")))
        assertEquals(RelinkConfidence.POSSIBLE, r.single().confidence)
    }

    @Test
    fun unknownSizesCapAtPossible() {
        val m = fp("IMG_0001.mp4", size = -1)
        val r = RelinkMatcher.rank(m, listOf(fp("IMG_0001.mp4", size = -1)))
        assertEquals(RelinkConfidence.POSSIBLE, r.single().confidence)
        assertTrue(r.single().score <= 0.5)
    }

    @Test
    fun multipleCandidatesAreOrderedConfirmedThenLikelyThenPossible() {
        val cands = listOf(
            fp("zzzz.mov"), // size ok, name unrelated
            fp("IMG_0001 copy.mp4"), // size ok, name close
            fp("other.mp4", hash = "H"), // hash confirmed
            fp("IMG_0001.mp4", hash = "X"), // wrong content: excluded
            fp("IMG_0001.mp4", size = 5), // wrong size: excluded
        )
        val r = RelinkMatcher.rank(missing, cands)
        assertEquals(listOf("other.mp4", "IMG_0001 copy.mp4", "zzzz.mov"), r.map { it.candidate.displayName })
        assertEquals(
            listOf(RelinkConfidence.CONFIRMED, RelinkConfidence.LIKELY, RelinkConfidence.POSSIBLE),
            r.map { it.confidence },
        )
        assertEquals(r.map { it.score }.sortedDescending(), r.map { it.score })
    }

    @Test
    fun durationAndModifiedTimeBreakTiesBetweenSameSizedCandidates() {
        val m = fp("take.mp4", hash = "", dur = 5_000, mtime = 42)
        val r = RelinkMatcher.rank(m, listOf(fp("take2.mp4", dur = 9_000), fp("take3.mp4", dur = 5_000, mtime = 42)))
        assertEquals("take3.mp4", r[0].candidate.displayName)
    }

    @Test
    fun tiesBreakDeterministicallyByUri() {
        val a = fp("same.mp4", uri = "content://b/same.mp4")
        val b = fp("same.mp4", uri = "content://a/same.mp4")
        val one = RelinkMatcher.rank(fp("same.mp4"), listOf(a, b)).map { it.candidate.uri }
        val two = RelinkMatcher.rank(fp("same.mp4"), listOf(b, a)).map { it.candidate.uri }
        assertEquals(listOf("content://a/same.mp4", "content://b/same.mp4"), one)
        assertEquals(one, two)
    }

    @Test
    fun needsHashListsOnlySizeCompatibleCandidatesWithoutAHash() {
        val c = listOf(fp("a", size = 1_000), fp("b", size = 7), fp("c", size = 1_000, hash = "H"), fp("d", size = -1))
        val names = RelinkMatcher.needsHash(missing, c).map { it.displayName }
        assertEquals(listOf("a", "d"), names)
    }

    @Test
    fun minScoreFiltersWeakNoise() {
        val m = fp("alpha.mp4", size = -1)
        assertTrue(RelinkMatcher.rank(m, listOf(fp("zzzzzz.mp4", size = -1))).isEmpty())
    }

    // ---------------------------------------------------------------- name similarity

    @Test
    fun nameSimilarityRules() {
        assertEquals(1.0, RelinkMatcher.nameSimilarity("Clip_01.MP4", "clip 01.mp4"), 1e-9)
        assertEquals(0.9, RelinkMatcher.nameSimilarity("clip.mp4", "clip.mov"), 1e-9) // extension differs: -10 %
        assertTrue(RelinkMatcher.nameSimilarity("IMG_0001.mp4", "IMG_0001 copy.mp4") >= 0.8)
        assertTrue(RelinkMatcher.nameSimilarity("alpha.mp4", "omega.mp4") < 0.5)
        assertEquals(0.0, RelinkMatcher.nameSimilarity("", "a.mp4"), 0.0)
        assertEquals(0.0, RelinkMatcher.nameSimilarity("___.mp4", "a.mp4"), 0.0)
    }

    // ---------------------------------------------------------------- folder plan

    @Test
    fun aPickedFolderResolvesUniqueMatchesAndSurfacesConflicts() {
        val m = mapOf(
            "s1" to fp("a.mp4", hash = "HA"),
            "s2" to fp("b.mp4", hash = "HB"),
            "s3" to fp("c.mp4", hash = "HC"),
            "s4" to fp("d.mp4", hash = "HC"), // two sources, same bytes: both claim c's file
            "s5" to fp("e.mp4", hash = "HE"), // nothing in the folder
        )
        val folder = listOf(
            fp("a-renamed.mp4", hash = "HA"),
            fp("b.mp4", hash = "HB"),
            fp("c.mp4", hash = "HC"),
            fp("noise.txt", size = 3),
        )
        val plan = RelinkMatcher.plan(m, folder)
        assertEquals(setOf("s1", "s2"), plan.unique.keys)
        assertEquals("a-renamed.mp4", plan.unique["s1"]!!.candidate.displayName)
        assertEquals(mapOf("content://folder/c.mp4" to listOf("s3", "s4")), plan.conflicts)
        assertTrue(plan.matches["s5"]!!.isEmpty())
        assertNull(plan.unique["s3"])
    }

    @Test
    fun aPossibleOnlyMatchIsNeverUnique() {
        val plan = RelinkMatcher.plan(mapOf("s" to fp("x.mp4")), listOf(fp("x.mp4")))
        assertTrue(plan.unique.isEmpty())
        assertEquals(RelinkConfidence.LIKELY, plan.matches["s"]!!.single().confidence)
    }
}
