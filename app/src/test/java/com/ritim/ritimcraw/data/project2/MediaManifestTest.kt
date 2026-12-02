package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.StrictJson
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MediaManifestTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val algo = MediaSampling.ALGORITHM

    private fun fp(name: String, size: Long = 100, hash: String = "aa", uri: String = "content://x/$name") =
        MediaFingerprint(name, size, 4_000, 1_700_000_000_000, hash, algo, uri)

    private fun roundTrip(m: MediaManifest, includeLocation: Boolean = true): MediaManifest {
        val text = m.toJsonText(includeLocation)
        assertTrue("manifest section must be strict RFC 8259 JSON:\n$text", StrictJson.isValid(text))
        return MediaManifest.fromSection(JsonValues.parse(text))
    }

    @Test
    fun roundTripKeepsEveryField() {
        val m = MediaManifest(
            mapOf(
                "s1" to MediaEntry(fp("a.mp4")),
                "s2" to MediaEntry(fp("b.mcraw", size = 9_007_199_254_740_993L), unusedSince = 123),
            ),
        )
        assertEquals(m, roundTrip(m))
    }

    @Test
    fun largeSizesAreNotRoundedThroughDouble() {
        val big = 9_007_199_254_740_993L // 2^53 + 1
        val back = roundTrip(MediaManifest(mapOf("s" to MediaEntry(fp("a", size = big)))))
        assertEquals(big, back["s"]!!.fingerprint.sizeBytes)
    }

    @Test
    fun namesWithControlCharactersAndQuotesStayValidStrictJson() {
        val nasty = "cl\"ip\\\n\t\u0001 ✂.mp4"
        val back = roundTrip(MediaManifest(mapOf("s" to MediaEntry(fp(nasty, uri = "content://x/\"y\"")))))
        assertEquals(nasty, back["s"]!!.fingerprint.displayName)
    }

    @Test
    fun unknownFieldsSurviveAtEveryLevel() {
        val text = """
            { "version": 1, "future": {"a": [1, 2, {"b": null}]},
              "assets": { "s1": { "fingerprint": { "name": "a.mp4", "size": 5, "codecHint": "hevc", "vendor": {"x": 1.50} },
                                  "rowFlag": true } } }
        """.trimIndent()
        val m = MediaManifest.fromSection(JsonValues.parse(text))
        assertEquals("a.mp4", m["s1"]!!.fingerprint.displayName)
        val again = JsonValues.parse(m.toJsonText()) as JsonValue.Obj
        // Obj equality is map equality: field order is not part of the contract.
        assertEquals(JsonValues.parse(text) as JsonValue.Obj, again)
    }

    @Test
    fun unknownFieldsAreWrittenBackVerbatimIncludingNumberText() {
        val text = """{"version":1,"assets":{"s":{"fingerprint":{"name":"a","size":5,"x":1.50,"y":12345678901234567890}}}}"""
        val out = MediaManifest.fromSection(JsonValues.parse(text)).toJsonText()
        assertTrue(out, out.contains("1.50"))
        assertTrue(out, out.contains("12345678901234567890"))
    }

    @Test
    fun wrongTypedKnownFieldsAreTreatedAsUnknownButKept() {
        val text = """{"version":1,"assets":{"s":{"fingerprint":{"name":"a","size":"huge","hash":"abc"}}}}"""
        val m = MediaManifest.fromSection(JsonValues.parse(text))
        val f = m["s"]!!.fingerprint
        assertEquals(-1L, f.sizeBytes)
        assertFalse("a hash without an algorithm tag is unusable", f.hasHash)
        val out = m.toJsonText()
        assertTrue(out, out.contains("\"huge\""))
        assertTrue(out, out.contains("\"abc\""))
    }

    @Test
    fun aDamagedRowDoesNotLoseTheOthersAndIsKept() {
        val text = """{"version":1,"assets":{"bad":5,"good":{"fingerprint":{"name":"g","size":1}},"nofp":{"x":1}}}"""
        val m = MediaManifest.fromSection(JsonValues.parse(text))
        assertEquals(setOf("good"), m.entries.keys)
        assertEquals(setOf("bad", "nofp"), m.rejected.keys)
        val back = MediaManifest.fromSection(JsonValues.parse(m.toJsonText()))
        assertEquals(setOf("bad", "nofp"), back.rejected.keys)
        assertEquals(m.entries, back.entries)
    }

    @Test
    fun missingOrJunkSectionIsAnEmptyManifest() {
        assertEquals(MediaManifest.Empty, MediaManifest.fromSection(null))
        assertEquals(MediaManifest.Empty, MediaManifest.fromSection(JsonValue.Str("x")))
        assertEquals(MediaManifest.Empty, MediaManifest.fromSection(JsonValue.Obj(emptyMap())))
    }

    @Test
    fun aNewerVersionNumberIsKeptNotDowngraded() {
        val m = MediaManifest.fromSection(JsonValues.parse("""{"version":7,"assets":{}}"""))
        assertEquals(7, m.version)
        assertTrue(m.toJsonText().contains("\"version\": 7"))
    }

    @Test
    fun portableExportDropsLocationsButKeepsEvidence() {
        val back = roundTrip(MediaManifest(mapOf("s" to MediaEntry(fp("a.mp4")))), includeLocation = false)
        val f = back["s"]!!.fingerprint
        assertEquals("", f.uri)
        assertEquals("a.mp4", f.displayName)
        assertTrue(f.hasHash)
    }

    // ---------------------------------------------------------------- updates

    @Test
    fun reconcileAddsRefreshesAndMarksUnusedWithoutDeleting() {
        val m0 = MediaManifest().reconcile(mapOf("a" to fp("a"), "b" to fp("b")), now = 10)
        assertEquals(setOf("a", "b"), m0.entries.keys)
        assertTrue(m0.entries.values.all { it.inUse })

        // b dropped from the project, c added, a refreshed
        val m1 = m0.reconcile(mapOf("a" to fp("a", hash = "new"), "c" to fp("c")), now = 20)
        assertEquals(setOf("a", "b", "c"), m1.entries.keys)
        assertEquals("new", m1["a"]!!.fingerprint.sampleHash)
        assertEquals(20L, m1["b"]!!.unusedSince)
        assertTrue(m1["c"]!!.inUse)

        // unusedSince keeps the FIRST moment
        val m2 = m1.reconcile(mapOf("a" to fp("a"), "c" to fp("c")), now = 99)
        assertEquals(20L, m2["b"]!!.unusedSince)

        // b comes back (undo): in use again, identity evidence intact
        val m3 = m2.reconcile(mapOf("a" to fp("a"), "b" to fp("b"), "c" to fp("c")), now = 100)
        assertTrue(m3["b"]!!.inUse)
    }

    @Test
    fun reconcileKeepsUnknownFieldsOfARefreshedRow() {
        val x = JsonValue.Str("keep me")
        val old = MediaManifest(mapOf("a" to MediaEntry(fp("a").copy(extras = mapOf("fx" to x)), extras = mapOf("rx" to x))))
        val new = old.reconcile(mapOf("a" to fp("a", hash = "zz")), now = 5)
        assertEquals(x, new["a"]!!.fingerprint.extras["fx"])
        assertEquals(x, new["a"]!!.extras["rx"])
        assertEquals("zz", new["a"]!!.fingerprint.sampleHash)
    }

    @Test
    fun onlyAnExplicitPruneRemovesRows() {
        val m = MediaManifest().reconcile(mapOf("a" to fp("a")), 1).reconcile(emptyMap(), 50)
        assertEquals(setOf("a"), m.entries.keys)
        assertEquals(setOf("a"), m.pruneUnused(olderThan = 49).entries.keys)
        assertTrue(m.pruneUnused(olderThan = 50).entries.isEmpty())
    }

    @Test
    fun markUnusedIgnoresUnknownIdsAndKeepsTheFirstStamp() {
        val m = MediaManifest().reconcile(mapOf("a" to fp("a")), 1).markUnused(setOf("a", "zzz"), 7).markUnused(setOf("a"), 9)
        assertEquals(7L, m["a"]!!.unusedSince)
        assertEquals(setOf("a"), m.entries.keys)
    }

    @Test
    fun adoptObservedFillsGapsButNeverOverwritesOrAcceptsAChangedFile() {
        val base = MediaFingerprint(displayName = "a.mp4", sizeBytes = 100, uri = "u") // no hash/mtime/duration yet
        val m = MediaManifest(mapOf("a" to MediaEntry(base), "b" to MediaEntry(fp("b"))))
        val seen = fp("a-renamed.mp4", size = 100, hash = "h")
        val changed = fp("b", size = 999, hash = "other")
        val out = m.adoptObserved(
            mapOf(
                "a" to MediaStatus(MediaState.READY, true, observed = seen),
                "b" to MediaStatus(MediaState.DIFFERENT_FILE, true, setOf(MediaDifference.SIZE), observed = changed),
                "c" to MediaStatus(MediaState.READY, true, observed = fp("c")),
                "d" to MediaStatus(MediaState.NOT_FOUND),
            ),
        )
        val a = out["a"]!!.fingerprint
        assertEquals("a.mp4", a.displayName) // known value kept
        assertEquals("h", a.sampleHash) // gap filled
        assertEquals(1_700_000_000_000, a.modifiedAtMs)
        assertEquals(m["b"], out["b"]) // a changed file never becomes the baseline
        assertEquals(fp("c"), out["c"]!!.fingerprint) // no baseline -> the observation is it
        assertNull(out["d"])
    }

    @Test
    fun adoptObservedWithNothingToDoReturnsTheSameInstance() {
        val m = MediaManifest(mapOf("a" to MediaEntry(fp("a"))))
        assertSame(m, m.adoptObserved(mapOf("a" to MediaStatus(MediaState.READY, true, observed = fp("a")))))
    }

    @Test
    fun acceptingReplacesTheBaselineAndKeepsTheRowIdentity() {
        val m = MediaManifest(mapOf("a" to MediaEntry(fp("a"), unusedSince = 5, extras = mapOf("rx" to JsonValue.Bool(true)))))
        val out = m.accepting("a", fp("moved.mp4", hash = "new", uri = "content://new/place"))
        assertEquals("new", out["a"]!!.fingerprint.sampleHash)
        assertEquals("content://new/place", out["a"]!!.fingerprint.uri)
        assertTrue(out["a"]!!.inUse)
        assertEquals(JsonValue.Bool(true), out["a"]!!.extras["rx"])
        assertEquals(setOf("a"), out.entries.keys)
    }

    @Test
    fun requestForUsesTheRememberedLocationUnlessOverridden() {
        val m = MediaManifest(mapOf("a" to MediaEntry(fp("a"))))
        assertEquals("content://x/a", m.requestFor("a")!!.uri)
        assertEquals("other", m.requestFor("a", "other")!!.uri)
        assertNull(m.requestFor("missing"))
        assertNull(MediaManifest(mapOf("a" to MediaEntry(fp("a", uri = "")))).requestFor("a"))
    }

    @Test
    fun noChangeMeansNotEqualToAnEditedCopy() {
        val m = MediaManifest(mapOf("a" to MediaEntry(fp("a"))))
        assertNotEquals(m, m.markUnused(setOf("a"), 1))
    }

    // ---------------------------------------------------------------- with the real repository

    @Test
    fun theManifestRidesInTheProjectFileAsASectionAndSurvivesSaves() = runBlocking {
        val root = File(tmp.root, "projects")
        val repo = ProjectRepository(root, TestClock(), SeqIds(), TestWriter(), Dispatchers.IO)
        val meta = repo.create("P", mapOf("timeline" to obj("n" to num(1))))

        val m = MediaManifest().reconcile(mapOf("s1" to fp("a.mp4"), "s2" to fp("b.mp4")), 10)
        val saved = repo.save(meta.id, mapOf(MediaManifest.SECTION to m.toSection()), meta.revision)

        val opened = repo.open(meta.id).document
        assertEquals(m, MediaManifest.fromSection(opened.sections[MediaManifest.SECTION]))
        assertEquals(obj("n" to num(1)), opened.sections["timeline"]) // sibling section untouched

        // a later save of ONLY the timeline keeps the manifest (repo merges by section name)
        repo.save(meta.id, mapOf("timeline" to obj("n" to num(2))), saved.revision)
        val after = repo.open(meta.id).document
        assertEquals(m, MediaManifest.fromSection(after.sections[MediaManifest.SECTION]))

        // and the whole file is strict JSON
        assertAllJsonStrict(root)
    }
}
