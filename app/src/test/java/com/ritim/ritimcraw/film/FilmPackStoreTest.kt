package com.ritim.ritimcraw.film

import com.ritim.ritimcraw.data.FakeResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** WP 6.2: [FilmPackStore] — import only from a picked uri, verify before storing, list, load, delete. */
class FilmPackStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun store(resolver: FakeResolver, cap: Long = FilmPackReader.MAX_FILE): Pair<FilmPackStore, File> {
        val dir = File(tmp.newFolder("files"), FilmPackStore.DIR_NAME)
        return FilmPackStore(dir, resolver, cap) to dir
    }

    private fun imported(r: FilmPackStore.ImportResult): FilmPackStore.ImportResult.Imported {
        assertTrue("expected Imported, got $r", r is FilmPackStore.ImportResult.Imported)
        return r as FilmPackStore.ImportResult.Imported
    }

    private fun failedKind(r: FilmPackStore.ImportResult): FilmPackError.Kind {
        assertTrue("expected Failed, got $r", r is FilmPackStore.ImportResult.Failed)
        return (r as FilmPackStore.ImportResult.Failed).error.kind
    }

    private fun leftovers(dir: File) = dir.listFiles()?.filter { it.name.endsWith(".part") } ?: emptyList()

    @Test
    fun import_copies_verifies_and_lists() {
        val resolver = FakeResolver(blobs = mapOf("content://picked/a" to FilmPackWriter.syntheticPack(zlib = true)))
        val (s, dir) = store(resolver)
        val r = imported(s.importFrom("content://picked/a"))
        assertNull(r.replacedVersion)
        assertEquals("ritimcraw.test.synthetic", r.entry.packId)
        assertEquals("3", r.entry.version)
        assertEquals(File(dir, "ritimcraw.test.synthetic.rfp"), r.entry.file)
        assertTrue(r.entry.file.isFile)
        assertEquals("synthetic", r.entry.licenses.single().name)
        val listing = s.list()
        assertEquals(listOf("ritimcraw.test.synthetic"), listing.packs.map { it.packId })
        assertTrue(listing.broken.isEmpty())
        val loaded = s.load("ritimcraw.test.synthetic")
        assertTrue(loaded is FilmPackResult.Ok)
        assertEquals(2, (loaded as FilmPackResult.Ok).pack.tables.size)
        assertTrue(leftovers(dir).isEmpty())
    }

    @Test
    fun refused_files_leave_nothing_behind_and_never_replace_a_good_pack() {
        val good = FilmPackWriter.syntheticPack()
        val corrupt = good.copyOf().also { it[it.size - 5] = (it[it.size - 5].toInt() xor 1).toByte() }
        val future = good.copyOf().also { it[8] = 2 }
        val resolver = FakeResolver(blobs = mapOf(
            "u:good" to good, "u:corrupt" to corrupt, "u:truncated" to good.copyOf(good.size / 2),
            "u:future" to future, "u:text" to "hello".toByteArray(),
        ))
        val (s, dir) = store(resolver)
        imported(s.importFrom("u:good"))
        val before = File(dir, "ritimcraw.test.synthetic.rfp").readBytes()
        assertEquals(FilmPackError.Kind.CORRUPT, failedKind(s.importFrom("u:corrupt")))
        assertEquals(FilmPackError.Kind.TRUNCATED, failedKind(s.importFrom("u:truncated")))
        assertEquals(FilmPackError.Kind.UNSUPPORTED_VERSION, failedKind(s.importFrom("u:future")))
        assertEquals(FilmPackError.Kind.NOT_A_PACK, failedKind(s.importFrom("u:text")))
        assertTrue(File(dir, "ritimcraw.test.synthetic.rfp").readBytes().contentEquals(before))
        assertTrue(leftovers(dir).isEmpty())
        assertEquals(1, dir.listFiles()!!.size)
    }

    @Test
    fun same_pack_id_replaces_and_reports_the_old_version() {
        val resolver = FakeResolver(blobs = mapOf(
            "u:v3" to FilmPackWriter.syntheticPack(version = "3"),
            "u:v4" to FilmPackWriter.syntheticPack(version = "4", pairs = 1),
            "u:other" to FilmPackWriter.syntheticPack(id = "ritimcraw.test.other", version = "1"),
        ))
        val (s, _) = store(resolver)
        imported(s.importFrom("u:v3"))
        val r = imported(s.importFrom("u:v4"))
        assertEquals("3", r.replacedVersion)
        imported(s.importFrom("u:other"))
        val listing = s.list()
        assertEquals(listOf("ritimcraw.test.other", "ritimcraw.test.synthetic"), listing.packs.map { it.packId })
        assertEquals("4", listing.packs[1].version)
        assertEquals(1, listing.packs[1].manifest.pairs.size)
    }

    @Test
    fun delete_and_invalid_ids() {
        val resolver = FakeResolver(blobs = mapOf("u:a" to FilmPackWriter.syntheticPack()))
        val (s, dir) = store(resolver)
        imported(s.importFrom("u:a"))
        assertFalse(s.delete("../files"))
        assertFalse(s.delete("nope"))
        assertTrue(s.delete("ritimcraw.test.synthetic"))
        assertTrue(s.list().packs.isEmpty())
        assertEquals(FilmPackError.Kind.IO, (s.load("ritimcraw.test.synthetic") as FilmPackResult.Err).error.kind)
        assertEquals(FilmPackError.Kind.IO, (s.load("../x") as FilmPackResult.Err).error.kind)
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test
    fun damaged_file_on_disk_is_listed_as_broken_and_fails_to_load() {
        val resolver = FakeResolver(blobs = mapOf("u:a" to FilmPackWriter.syntheticPack()))
        val (s, dir) = store(resolver)
        val f = imported(s.importFrom("u:a")).entry.file
        f.writeBytes(f.readBytes().copyOf(64))
        File(dir, "stray.rfp").writeBytes("not a pack".toByteArray())
        val listing = s.list()
        assertTrue(listing.packs.isEmpty())
        assertEquals(setOf(FilmPackError.Kind.TRUNCATED, FilmPackError.Kind.NOT_A_PACK), listing.broken.map { it.error.kind }.toSet())
        assertEquals(FilmPackError.Kind.TRUNCATED, (s.load("ritimcraw.test.synthetic") as FilmPackResult.Err).error.kind)
        listing.broken.forEach { assertTrue(s.deleteBroken(it)) }
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test
    fun renamed_file_is_broken_not_trusted() {
        val resolver = FakeResolver(blobs = mapOf("u:a" to FilmPackWriter.syntheticPack()))
        val (s, dir) = store(resolver)
        val f = imported(s.importFrom("u:a")).entry.file
        assertTrue(f.renameTo(File(dir, "other.rfp")))
        val listing = s.list()
        assertTrue(listing.packs.isEmpty())
        assertEquals(FilmPackError.Kind.CORRUPT, listing.broken.single().error.kind)
    }

    @Test
    fun revoked_permission_missing_document_and_size_cap_are_typed_failures() {
        val resolver = FakeResolver(data = FilmPackWriter.syntheticPack(), gone = setOf("u:gone"))
        val (s, dir) = store(resolver, cap = 1024)
        assertEquals(FilmPackError.Kind.TOO_LARGE, failedKind(s.importFrom("u:any")))
        assertEquals(FilmPackError.Kind.IO, failedKind(s.importFrom("u:gone")))
        resolver.revoked = true
        assertEquals(FilmPackError.Kind.IO, failedKind(s.importFrom("u:any")))
        assertTrue(leftovers(dir).isEmpty())
        assertTrue(s.list().packs.isEmpty())
    }

    @Test
    fun lives_in_files_film_packs() {
        val files = tmp.newFolder("app-files")
        val s = FilmPackStore.inFilesDir(files, FakeResolver(data = FilmPackWriter.syntheticPack()))
        imported(s.importFrom("u:a"))
        assertTrue(File(files, "film-packs/ritimcraw.test.synthetic.rfp").isFile)
    }

    @Test
    fun empty_store_lists_nothing() {
        val s = FilmPackStore(File(tmp.root, "absent"), FakeResolver())
        assertTrue(s.list().packs.isEmpty())
        assertFalse(s.delete("ritimcraw.test.synthetic"))
    }
}
