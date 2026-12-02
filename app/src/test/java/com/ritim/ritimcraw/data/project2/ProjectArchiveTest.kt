package com.ritim.ritimcraw.data.project2

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** WP 7.1 (owner rule: few tests): export → import round trip, and the refusals. */
class ProjectArchiveTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeLibrary(val lutDir: File) : ArchiveLibrary {
        val sources = LinkedHashMap<SourceId, ArchiveSource>()
        val luts = LinkedHashMap<String, String>()
        val placeholders = ArrayList<ArchiveSource>()
        override fun source(id: SourceId) = sources[id]
        override fun sourceIdByFingerprint(fingerprint: String) = sources.values.firstOrNull { it.fingerprint == fingerprint }?.id
        override fun addMissingSource(source: ArchiveSource) { placeholders += source }
        override fun lut(id: String) = luts[id]?.let { LibraryLut(it, File(lutDir, "$id.cube").takeIf { f -> f.isFile }) }
        override fun adoptLut(id: String, name: String, bytes: ByteArray): Boolean {
            if (id in luts) return false
            lutDir.mkdirs()
            File(lutDir, "$id.cube").writeBytes(bytes)
            luts[id] = name
            return true
        }
        override fun filmPack(packId: String): ArchiveFilmPack? = null
    }

    private fun repo(dir: String, ids: List<String>) =
        ProjectRepository(File(tmp.root, dir), TestClock(), SeqIds(ids), TestWriter(), Dispatchers.IO, appVersion = "t")

    private val cube = "TITLE \"Warm\"\nLUT_3D_SIZE 2\n0 0 0\n1 0 0\n0 1 0\n1 1 0\n0 0 1\n1 0 1\n0 1 1\n1 1 1\n".toByteArray()
    private val lutId = LutIdentity.idOf(cube)
    private val srcA = "aaaaaaaaaaaaaaaa"
    private val srcB = "bbbbbbbbbbbbbbbb"

    private fun sections(): Map<String, JsonValue> = linkedMapOf(
        "timeline" to obj(
            "version" to num(2),
            "clips" to JsonValue.Arr(listOf(
                obj("id" to str("c1"), "sourceId" to str(srcA), "grade" to obj("legacy" to obj("lutId" to str(lutId)), "film" to obj("packId" to str("ritimcraw.film.core")))),
                obj("id" to str("c2"), "sourceId" to str(srcB)),
            )),
            "future" to obj("kept" to JsonValue.Bool(true)),
        ),
        MediaManifest.SECTION to MediaManifest(
            mapOf(srcA to MediaEntry(MediaFingerprint(displayName = "a.mp4", sizeBytes = 10, uri = "content://dev/a"))),
        ).toSection(),
    )

    @Test
    fun exportThenImportRoundTripsTheProjectAsANewOneWithLutsAndMissingMedia() = runBlocking {
        val home = repo("home", listOf("porig"))
        val meta = home.create("Tatil", sections())
        val homeLib = FakeLibrary(File(tmp.root, "luts-home")).apply {
            sources[srcA] = ArchiveSource(srcA, "a.mp4", "ENCODED", "a".repeat(64), null)
            sources[srcB] = ArchiveSource(srcB, "b.mov", "ENCODED", "b".repeat(64), null)
            adoptLut(lutId, "Warm", cube)
        }
        val bytes = ByteArrayOutputStream().also { out ->
            ProjectArchive.export(home.open(meta.id).document, homeLib, "1.0", 42L, "poster.png" to byteArrayOf(1, 2, 3), out)
        }.toByteArray()

        // Another device: has source B (same content id), not A, no LUT; a project with the same name exists.
        val away = repo("away", listOf("pexisting", "pnew"))
        away.create("Tatil")
        val awayLib = FakeLibrary(File(tmp.root, "luts-away")).apply {
            sources[srcB] = ArchiveSource(srcB, "b.mov", "ENCODED", "b".repeat(64), null)
        }
        val report = ProjectArchive.import(
            ByteArrayInputStream(bytes), awayLib,
            nameFor = { base -> ProjectsRules.numbered(base, away.list().mapNotNull { (it as? ProjectListing.Available)?.meta?.name }) },
            create = { n, d, f, t -> away.createImported(n, d, f, t) },
        )

        assertEquals(ProjectId.of("pnew"), report.projectId)
        assertNotEquals("Tatil", report.name) // numbered, never overwrites
        assertEquals(1, report.linkedSources)
        assertEquals(1, report.missingSources)
        assertEquals(listOf(srcA), awayLib.placeholders.map { it.id })
        assertEquals("a".repeat(64), awayLib.placeholders.single().fingerprint)
        assertEquals(1, report.lutsAdded)
        assertArrayEquals(cube, File(tmp.root, "luts-away/$lutId.cube").readBytes())
        assertEquals(listOf("ritimcraw.film.core"), report.filmPacksMissing.map { it.packId })

        val imported = away.open(report.projectId).document
        val original = home.open(meta.id).document
        assertEquals(original.sections["timeline"], imported.sections["timeline"]) // byte-for-byte tree, unknowns kept
        val fp = MediaManifest.fromSection(imported.sections[MediaManifest.SECTION]).fingerprint(srcA)!!
        assertEquals("a.mp4", fp.displayName)
        assertEquals("", fp.uri) // device location never travels
        assertEquals("poster.png", imported.meta.thumbnail)
        assertArrayEquals(byteArrayOf(1, 2, 3), File(tmp.root, "away/pnew/poster.png").readBytes())

        // Importing again where the LUT already exists: hash match, no copy.
        val again = ProjectArchive.import(ByteArrayInputStream(bytes), awayLib, { "$it 2" }, { n, d, f, t -> repo("third", listOf("p3")).createImported(n, d, f, t) })
        assertEquals(0, again.lutsAdded)
        assertEquals(1, again.lutsMatched)
    }

    @Test
    fun refusesZipSlipOversizeAndNewerFormatsWithoutWritingAnything() {
        fun zip(vararg entries: Pair<String, ByteArray>) = ByteArrayOutputStream().also { o ->
            ZipOutputStream(o).use { z -> for ((n, b) in entries) { z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } }
        }.toByteArray()
        fun problem(bytes: ByteArray, limits: ArchiveLimits = ArchiveLimits()): ArchiveProblem = try {
            ArchiveZip.read(ByteArrayInputStream(bytes), limits)
            fail("accepted"); throw AssertionError()
        } catch (e: ArchiveRejected) {
            e.problem
        }
        val manifest = """{"format":"ritimproj","formatVersion":1,"project":{"id":"porig"}}""".toByteArray()
        val project = """{"schemaVersion":2,"meta":{"id":"porig","name":"x","revision":3},"sections":{}}""".toByteArray()

        assertEquals(ArchiveProblem.UNSAFE_PATH, problem(zip("manifest.json" to manifest, "../../evil.so" to byteArrayOf(1))))
        assertEquals(ArchiveProblem.UNSAFE_PATH, problem(zip("/abs/project.json" to project)))
        assertEquals(ArchiveProblem.TOO_MANY_ENTRIES, problem(zip(*Array(6) { "junk$it" to byteArrayOf() }), ArchiveLimits(maxEntries = 5)))
        // A zip bomb in an unknown entry still counts against the total.
        assertEquals(ArchiveProblem.TOO_LARGE, problem(zip("junk" to ByteArray(4096)), ArchiveLimits(maxTotalBytes = 1000)))
        assertEquals(
            ArchiveProblem.FUTURE_FORMAT,
            problem(zip("manifest.json" to manifest.toString(Charsets.UTF_8).replace("\"formatVersion\":1", "\"formatVersion\":9").toByteArray(), "project.json" to project)),
        )
        assertEquals(ArchiveProblem.FUTURE_SCHEMA, problem(zip("manifest.json" to manifest, "project.json" to project.toString(Charsets.UTF_8).replace("\"schemaVersion\":2", "\"schemaVersion\":99").toByteArray())))
        assertEquals(ArchiveProblem.NOT_AN_ARCHIVE, problem("not a zip".toByteArray()))
        // The well-formed minimum passes.
        val ok = ArchiveZip.read(ByteArrayInputStream(zip("manifest.json" to manifest, "project.json" to project)))
        assertEquals("porig", ok.manifest.projectId)
        assertFalse(ok.lutFiles.isNotEmpty())
        assertTrue(ok.poster == null)
    }
}
