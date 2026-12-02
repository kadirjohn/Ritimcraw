package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.ProjectFile
import com.ritim.ritimcraw.data.timeline.TimelineWire
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** WP 2.6 (minimal, owner rule): suggestions + batch apply, and the project keeps its source ids. */
class RelinkTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Before
    fun gateOpen() = ProjectFile.resetForTest()

    @After
    fun tearDown() {
        scope.cancel()
        ProjectFile.resetForTest()
    }

    private val algo = MediaSampling.ALGORITHM

    private fun fp(name: String, size: Long, hash: String = "", uri: String = "") =
        MediaFingerprint(name, size, -1, -1, hash, if (hash.isEmpty()) "" else algo, uri)

    @Test
    fun unique_matches_are_prepicked_conflicts_are_not_and_different_content_waits_for_consent() {
        val targets = listOf(
            RelinkTarget("a", "A", fp("a.mp4", 100, "h1")),
            RelinkTarget("b", "B", fp("b.mp4", 200, "h2")),
            RelinkTarget("c", "C", fp("c.mp4", 300, "h3")),
        )
        // The folder: a's file renamed (same content), a file both b and c claim by
        // size+name would be ambiguous — here two sources share one confirmed copy.
        val folder = listOf(
            fp("renamed.mp4", 100, "h1", "doc://1"),
            fp("b.mp4", 200, "h2", "doc://2"),
            fp("dup.mp4", 300, "h3", "doc://3"),
        )
        val shared = RelinkTarget("d", "D", fp("dup.mp4", 300, "h3"))
        val m = RelinkModel.suggest(targets + shared, folder)
        assertEquals(RelinkRowState.AUTO, m.state("a"))
        assertEquals("doc://1", m.picks["a"]!!.uri)
        assertEquals(RelinkRowState.CONFLICT, m.state("c"))
        assertNull("a conflict is never guessed", m.picks["c"])
        // One file → one source: picking doc://2 for "d" takes it from "b".
        val moved = m.pick("d", folder[1])
        assertNull(moved.picks["b"])
        assertEquals(2, moved.applyCount)

        val rebinds = ArrayList<Triple<String, String, Boolean>>()
        val lib = object : RelinkLibrary {
            override fun sameContent(sourceId: SourceId, uri: String) = sourceId != "d"
            override fun rebind(sourceId: SourceId, uri: String, adoptContent: Boolean) {
                rebinds += Triple(sourceId, uri, adoptContent)
            }
        }
        val different = RelinkApply.differing(moved.picks, lib)
        assertEquals(setOf("d"), different)
        val declined = RelinkApply.apply(moved.picks, different, allowDifferent = false, library = lib)
        assertEquals(listOf("a"), declined.linked.keys.toList())
        assertEquals(listOf("d"), declined.skipped)
        rebinds.clear()
        val accepted = RelinkApply.apply(moved.picks, different, allowDifferent = true, library = lib)
        assertEquals(listOf(Triple("a", "doc://1", false), Triple("d", "doc://2", true)), rebinds)
        assertEquals(setOf("a", "d"), accepted.linked.keys)
    }

    @Test
    fun batch_relink_updates_the_manifest_and_keeps_every_clip_on_its_source_id() = runBlocking {
        val clock = TestClock(now = 5_000L)
        val repo = ProjectRepository(File(tmp.root, "projects"), clock, SeqIds(), TestWriter(), Dispatchers.IO, appVersion = "test-1")
        val global = File(tmp.newFolder(), "project.json").also {
            it.writeText(
                """{"version":2,"sources":[{"id":"src1"}],"timeline":{"version":1,"tracks":[{"id":"v","kind":"VIDEO","index":0}],""" +
                    """"clips":[{"id":"c1","trackId":"v","sourceId":"src1","sourceStart":0,"sourceEnd":10,"timelineStart":0,"timelineEnd":10}],""" +
                    """"output":{"width":1920,"height":1080,"fps":30}}}""",
                Charsets.UTF_8,
            )
        }
        val b = TimelineProjectBinding(
            repo = repo, globalFile = global, mediaCheck = null, scope = scope, io = Dispatchers.IO, clock = clock,
            debounceMillis = 500, delayer = ManualDelayer(),
            migrate = { LegacyTimelineMigration.runIfNeeded(global, repo, clock) },
        )
        b.catalog = object : SourceCatalog {
            override fun uriOf(sourceId: SourceId): String? = "content://lib/$sourceId"
        }
        val id = ProjectId.of(LegacyTimelineMigration.PROJECT_ID)
        b.awaitMigration()
        val moved = fp("clip.mp4", 4_096, "abc", "content://new/clip.mp4")
        assertTrue(b.acceptRelinked(id, mapOf("src1" to moved, "not-used" to moved)))

        val sections = repo.open(id).document.sections
        val manifest = MediaManifest.fromSection(sections[MediaManifest.SECTION])
        assertEquals("content://new/clip.mp4", manifest.fingerprint("src1")!!.uri)
        assertEquals("abc", manifest.fingerprint("src1")!!.sampleHash)
        assertNull("a source the project does not use is not adopted", manifest["not-used"])
        val clips = TimelineWire.decodeSection(sections["timeline"]!!).project.clips
        assertEquals(listOf("src1"), clips.map { it.sourceId })
    }
}
