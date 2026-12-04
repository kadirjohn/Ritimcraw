package com.ritim.ritimcraw.data.project2

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectRepositoryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val clock = TestClock()
    private val writer = TestWriter()
    private val root: File by lazy { File(tmp.root, "projects") }

    private fun repo(
        ids: ProjectIdGenerator = SeqIds(),
        w: TextFileWriter = writer,
        supported: Int = ProjectSchema.CURRENT,
    ) = ProjectRepository(root, clock, ids, w, Dispatchers.IO, appVersion = "test-1", supportedSchemaVersion = supported)

    private val timeline = obj("tracks" to JsonValue.Arr(listOf(obj("id" to str("v1")))), "fps" to num(30))

    private fun pid(s: String) = ProjectId.of(s)
    private fun file(id: String, name: String = "project.json") = File(File(root, id), name)

    private inline fun <reified E : ProjectError> expectError(block: () -> Unit): E {
        try {
            block()
        } catch (e: ProjectError) {
            if (e is E) return e
            throw AssertionError("expected ${E::class.simpleName}, got $e")
        }
        throw AssertionError("expected ${E::class.simpleName}, nothing thrown")
    }

    // ------------------------------------------------------------ basics

    @Test
    fun createListOpenRoundTrip() = runBlocking {
        val r = repo()
        val meta = r.create("Yaz tatili", mapOf("timeline" to timeline))
        assertEquals(pid("p1"), meta.id)
        assertEquals(1L, meta.revision)
        assertEquals("test-1", meta.appVersion)
        assertTrue(file("p1").isFile)

        val list = r.list()
        assertEquals(1, list.size)
        val row = list[0] as ProjectListing.Available
        assertEquals(meta, row.meta)
        assertFalse(row.readOnly)

        val opened = r.open(meta.id)
        assertEquals(meta, opened.meta)
        assertEquals(mapOf("timeline" to timeline), opened.document.sections)
        assertFalse(opened.readOnly)
        assertFalse(opened.recoveredFromBackup)
        assertAllJsonStrict(root)
    }

    @Test
    fun listIsNewestFirstAndHidesSoftDeleted() = runBlocking {
        val r = repo()
        val a = r.create("A")
        val b = r.create("B")
        val c = r.create("C")
        assertEquals(listOf(c.id, b.id, a.id), r.list().map { it.id })
        r.rename(a.id, "A2") // newest write
        assertEquals(listOf(a.id, c.id, b.id), r.list().map { it.id })
        r.softDelete(c.id)
        assertEquals(listOf(a.id, b.id), r.list().map { it.id })
        assertEquals(listOf(c.id), r.listDeleted().map { it.id })
    }

    @Test
    fun saveBumpsRevisionMergesSectionsAndStampsModified() = runBlocking {
        val r = repo()
        val m1 = r.create("P", mapOf("timeline" to timeline, "audio" to obj("g" to num(1))))
        val m2 = r.save(m1.id, mapOf("timeline" to obj("fps" to num(24))), expectedRevision = 1)
        assertEquals(2L, m2.revision)
        assertTrue(m2.modifiedAt > m1.modifiedAt)
        assertEquals(m1.createdAt, m2.createdAt)
        val doc = r.open(m1.id).document
        assertEquals(obj("fps" to num(24)), doc.sections["timeline"])
        assertEquals(obj("g" to num(1)), doc.sections["audio"]) // untouched section kept
        val m3 = r.save(m1.id, emptyMap(), 2, removeSections = setOf("audio"))
        assertEquals(3L, m3.revision)
        assertNull(r.open(m1.id).document.sections["audio"])
        assertAllJsonStrict(root)
    }

    @Test
    fun existsAndNotFound() = runBlocking {
        val r = repo()
        assertFalse(r.exists(pid("nope")))
        expectError<ProjectError.NotFound> { runBlocking { r.open(pid("nope")) } }
        val m = r.create("X")
        assertTrue(r.exists(m.id))
        r.softDelete(m.id)
        assertTrue(r.exists(m.id)) // soft-deleted still exists until purge
    }

    // ------------------------------------------------- revision conflict

    @Test
    fun staleRevisionIsATypedConflictAndNothingIsWritten() = runBlocking {
        val r = repo()
        val m = r.create("P", mapOf("timeline" to timeline))
        r.save(m.id, mapOf("timeline" to obj("fps" to num(24))), 1) // now rev 2
        val before = file("p1").readText()
        val e = expectError<ProjectError.RevisionConflict> {
            runBlocking { r.save(m.id, mapOf("timeline" to obj("fps" to num(60))), expectedRevision = 1) }
        }
        assertEquals(1L, e.expected)
        assertEquals(2L, e.actual)
        assertEquals(before, file("p1").readText())
    }

    @Test
    fun concurrentSavesAtTheSameRevisionExactlyOneWins() = runBlocking {
        val r = repo()
        val m = r.create("P")
        val results = (1..24).map { n ->
            async(Dispatchers.Default) {
                try {
                    r.save(m.id, mapOf("n" to num(n.toLong())), expectedRevision = 1)
                    true
                } catch (e: ProjectError.RevisionConflict) {
                    false
                }
            }
        }.awaitAll()
        assertEquals(1, results.count { it })
        assertEquals(2L, r.open(m.id).meta.revision)
        assertAllJsonStrict(root)
    }

    // ------------------------------------------------ atomic write safety

    @Test
    fun failureWhileWritingTheProjectFileLeavesTheOldFileIntact() = runBlocking {
        val r = repo()
        val m = r.create("P", mapOf("timeline" to timeline))
        r.save(m.id, mapOf("timeline" to obj("fps" to num(24))), 1)
        val goodBytes = file("p1").readBytes()

        writer.failWhen = { it.name == "project.json" }
        expectError<ProjectError.Storage> {
            runBlocking { r.save(m.id, mapOf("timeline" to obj("fps" to num(99))), 2) }
        }
        writer.failWhen = null

        assertEquals(goodBytes.toList(), file("p1").readBytes().toList())
        val opened = r.open(m.id)
        assertEquals(2L, opened.meta.revision)
        assertEquals(obj("fps" to num(24)), opened.document.sections["timeline"])
        // torn temp is ignored, and the next save works and replaces it
        assertTrue(file("p1", "project.json.tmp").exists())
        r.save(m.id, mapOf("timeline" to obj("fps" to num(25))), 2)
        assertEquals(obj("fps" to num(25)), r.open(m.id).document.sections["timeline"])
        assertAllJsonStrict(root)
    }

    @Test
    fun failureWhileWritingTheBackupAbortsBeforeTouchingTheProjectFile() = runBlocking {
        val r = repo()
        val m = r.create("P")
        val before = file("p1").readBytes().toList()
        writer.failWhen = { it.name == "project.json.bak" }
        expectError<ProjectError.Storage> { runBlocking { r.save(m.id, mapOf("a" to num(1)), 1) } }
        writer.failWhen = null
        assertEquals(before, file("p1").readBytes().toList())
        assertEquals(1L, r.open(m.id).meta.revision)
    }

    @Test
    fun failedCreateLeavesNoFolderBehind() = runBlocking {
        val r = repo()
        writer.failWhen = { it.name == "project.json" }
        expectError<ProjectError.Storage> { runBlocking { r.create("P") } }
        writer.failWhen = null
        assertFalse(File(root, "p1").exists())
        assertTrue(r.list().isEmpty())
    }

    @Test
    fun everyWriteKeepsOneGenerationAsBackup() = runBlocking {
        val r = repo()
        val m = r.create("P", mapOf("v" to num(1)))
        assertFalse(file("p1", "project.json.bak").exists()) // nothing to back up yet
        r.save(m.id, mapOf("v" to num(2)), 1)
        val bak = ProjectDocumentCodec.decode(file("p1", "project.json.bak").readText(), m.id, 1)
        assertEquals(1L, bak.meta.revision)
        assertEquals(num(1), bak.sections["v"])
        r.save(m.id, mapOf("v" to num(3)), 2)
        val bak2 = ProjectDocumentCodec.decode(file("p1", "project.json.bak").readText(), m.id, 1)
        assertEquals(2L, bak2.meta.revision) // exactly ONE generation
        assertAllJsonStrict(root)
    }

    // --------------------------------------------------- corruption

    @Test
    fun unreadablePrimaryFallsBackToTheBackup() = runBlocking {
        val r = repo()
        val m = r.create("P", mapOf("v" to num(1)))
        r.save(m.id, mapOf("v" to num(2)), 1)
        file("p1").writeText("{\"schemaVersion\":1,\"meta\":{\"id\":\"p1") // torn

        val opened = r.open(m.id)
        assertTrue(opened.recoveredFromBackup)
        assertEquals(1L, opened.meta.revision)
        assertEquals(num(1), opened.document.sections["v"])
        val row = r.list().single() as ProjectListing.Available
        assertTrue(row.recoveredFromBackup)
    }

    @Test
    fun emptyPrimaryIsTreatedAsUnreadable() = runBlocking {
        val r = repo()
        val m = r.create("P", mapOf("v" to num(1)))
        r.save(m.id, mapOf("v" to num(2)), 1)
        file("p1").writeBytes(ByteArray(0))
        assertTrue(r.open(m.id).recoveredFromBackup)
    }

    @Test
    fun invalidUtf8PrimaryFallsBack() = runBlocking {
        val r = repo()
        val m = r.create("P")
        r.save(m.id, mapOf("v" to num(2)), 1)
        file("p1").writeBytes(byteArrayOf('{'.code.toByte(), 0xC3.toByte(), 0x28, '}'.code.toByte()))
        assertTrue(r.open(m.id).recoveredFromBackup)
    }

    @Test
    fun savingFromARecoveredProjectParksTheBadFileAndKeepsTheGoodBackup() = runBlocking {
        val r = repo()
        val m = r.create("P", mapOf("v" to num(1)))
        r.save(m.id, mapOf("v" to num(2)), 1)
        val goodBak = file("p1", "project.json.bak").readText()
        file("p1").writeText("garbage")

        val opened = r.open(m.id)
        r.save(m.id, mapOf("v" to num(3)), opened.meta.revision)

        assertFalse(r.open(m.id).recoveredFromBackup)
        assertEquals("garbage", file("p1", "project.json.corrupt").readText())
        assertEquals(goodBak, file("p1", "project.json.bak").readText()) // NOT overwritten by garbage
        assertEquals(2L, r.open(m.id).meta.revision)
        assertAllJsonStrict(root)
    }

    @Test
    fun bothFilesBadMeansCorruptListedNotDeletedNotOpenableNeverOverwritten() = runBlocking {
        val r = repo()
        val m = r.create("P")
        r.save(m.id, mapOf("v" to num(2)), 1)
        file("p1").writeText("junk-primary")
        file("p1", "project.json.bak").writeText("junk-backup")

        val e = expectError<ProjectError.Corrupt> { runBlocking { r.open(m.id) } }
        assertEquals(file("p1").absolutePath, e.projectFile.absolutePath)
        assertEquals(file("p1", "project.json.bak").absolutePath, e.backupFile.absolutePath)

        val row = r.list().single()
        assertTrue(row is ProjectListing.Corrupt)
        assertEquals(m.id, row.id)

        // every write path refuses and leaves the files alone
        expectError<ProjectError.Corrupt> { runBlocking { r.save(m.id, mapOf("v" to num(9)), 2) } }
        expectError<ProjectError.Corrupt> { runBlocking { r.rename(m.id, "X") } }
        expectError<ProjectError.Corrupt> { runBlocking { r.softDelete(m.id) } }
        expectError<ProjectError.Corrupt> { runBlocking { r.duplicate(m.id, "Copy") } }
        assertEquals("junk-primary", file("p1").readText())
        assertEquals("junk-backup", file("p1", "project.json.bak").readText())
        // purge never removes a corrupt project
        assertTrue(r.purgeDeleted().isEmpty())
        assertTrue(file("p1").exists())
    }

    @Test
    fun idMismatchBetweenFolderAndFileIsCorrupt() = runBlocking {
        val r = repo()
        r.create("P")
        File(root, "p2").mkdirs()
        file("p1").copyTo(file("p2"))
        val row = r.list().first { it.id == pid("p2") }
        assertTrue(row is ProjectListing.Corrupt)
    }

    // ---------------------------------------------- duplicate / rename

    @Test
    fun duplicateMakesAnIndependentProjectAndLeavesTheSourceAlone() = runBlocking {
        val r = repo()
        val src = r.create("Orijinal", mapOf("timeline" to timeline), thumbnail = "thumb.jpg")
        r.save(src.id, mapOf("extra" to num(7)), 1)
        val srcBytes = file("p1").readBytes().toList()

        val copy = r.duplicate(src.id, "Kopya")
        assertNotEquals(src.id, copy.id)
        assertEquals(1L, copy.revision)
        assertEquals("Kopya", copy.name)
        assertNull(copy.thumbnail)
        assertNull(copy.deletedAt)
        assertTrue(copy.createdAt >= src.createdAt)
        assertEquals(r.open(src.id).document.sections, r.open(copy.id).document.sections)
        assertEquals(srcBytes, file("p1").readBytes().toList()) // source untouched
        assertEquals(2L, r.open(src.id).meta.revision)
        assertEquals(2, r.list().size)
        assertAllJsonStrict(root)
    }

    @Test
    fun saveAsOverlaysTheEditorsUnsavedState() = runBlocking {
        val r = repo()
        val src = r.create("A", mapOf("timeline" to timeline, "audio" to obj("g" to num(1))))
        val copy = r.duplicate(src.id, "B", sectionOverrides = mapOf("timeline" to obj("fps" to num(50))))
        val d = r.open(copy.id).document
        assertEquals(obj("fps" to num(50)), d.sections["timeline"])
        assertEquals(obj("g" to num(1)), d.sections["audio"])
        assertEquals(timeline, r.open(src.id).document.sections["timeline"])
    }

    @Test
    fun duplicateOfSoftDeletedSourceIsALiveProject() = runBlocking {
        val r = repo()
        val src = r.create("A")
        r.softDelete(src.id)
        val copy = r.duplicate(src.id, "B")
        assertEquals(listOf(copy.id), r.list().map { it.id })
    }

    @Test
    fun renameBumpsRevisionAndValidates() = runBlocking {
        val r = repo()
        val m = r.create("Eski")
        val m2 = r.rename(m.id, "  Yeni ad  ")
        assertEquals("Yeni ad", m2.name)
        assertEquals(2L, m2.revision)
        expectError<ProjectError.RevisionConflict> { runBlocking { r.rename(m.id, "Z", expectedRevision = 1) } }
        assertEquals("Yeni ad", r.open(m.id).meta.name)
    }

    // ------------------------------------------------------ names

    @Test
    fun nameRules() = runBlocking {
        val r = repo()
        assertEquals(ProjectError.InvalidName.Reason.BLANK, expectError<ProjectError.InvalidName> { runBlocking { r.create("   \n ") } }.reason)
        assertEquals(ProjectError.InvalidName.Reason.BLANK, expectError<ProjectError.InvalidName> { runBlocking { r.create("") } }.reason)
        assertEquals(ProjectError.InvalidName.Reason.TOO_LONG, expectError<ProjectError.InvalidName> { runBlocking { r.create("x".repeat(101)) } }.reason)
        assertEquals(ProjectError.InvalidName.Reason.INVALID_CHARACTERS, expectError<ProjectError.InvalidName> { runBlocking { r.create("bad\uD800name") } }.reason)
        // 100 code points of emoji (200 UTF-16 units) are fine
        val longEmoji = "😀".repeat(100)
        assertEquals(longEmoji, r.create(longEmoji).name)
        assertTrue(r.list().size == 1) // failed creates left nothing behind
        assertEquals(listOf(pid("p1")), r.list().map { it.id }) // rejected names consumed no folder/id
    }

    @Test
    fun hostileNamesSurviveARoundTripAndProduceStrictJson() = runBlocking {
        val r = repo()
        val names = listOf(
            "satır1\nsatır2\r\nsatır3",
            "tab\there",
            "\"quoted\" \\ back\\slash",
            "emoji 😀🎬 çğıöşü İ",
            "ctrl\u0001\u001f end",
            "{\"json\":\"inside\"}",
        )
        val ids = names.map { r.create(it).id }
        for ((n, id) in names.zip(ids)) assertEquals(n.trim(), r.open(id).meta.name)
        // and again after the index has been rebuilt from disk
        r.rebuildIndex()
        assertEquals(names.map { it.trim() }.toSet(), r.list().map { (it as ProjectListing.Available).meta.name }.toSet())
        assertAllJsonStrict(root)
    }

    @Test
    fun duplicateNamesAreAllowedBecauseIdentityIsTheId() = runBlocking {
        val r = repo()
        val a = r.create("Aynı")
        val b = r.create("Aynı")
        assertNotEquals(a.id, b.id)
        assertEquals(2, r.list().size)
    }

    // --------------------------------------- soft delete / restore / purge

    @Test
    fun softDeleteRestorePurge() = runBlocking {
        val r = repo()
        val keep = r.create("keep")
        val gone = r.create("gone")
        val d = r.softDelete(gone.id)
        assertEquals(2L, d.revision)
        assertNotNull(d.deletedAt)
        assertEquals(d, r.softDelete(gone.id)) // idempotent, no revision bump
        assertEquals(listOf(keep.id), r.list().map { it.id })
        assertTrue(file("p2").exists()) // files stay

        val back = r.restore(gone.id)
        assertEquals(3L, back.revision)
        assertNull(back.deletedAt)
        assertEquals(back, r.restore(gone.id))
        assertEquals(2, r.list().size)

        val deletedAt = r.softDelete(gone.id).deletedAt!!
        assertTrue(r.purgeDeleted(olderThan = deletedAt - 1).isEmpty()) // not old enough
        assertTrue(file("p2").exists())
        assertEquals(listOf(gone.id), r.purgeDeleted(olderThan = deletedAt))
        assertFalse(File(root, "p2").exists())
        assertEquals(listOf(keep.id), r.list().map { it.id })
        assertTrue(r.listDeleted().isEmpty())
        assertTrue(file("p1").exists()) // live project never purged
        assertAllJsonStrict(root)
    }

    @Test
    fun purgeDefaultRemovesAllDeletedButNoLive() = runBlocking {
        val r = repo()
        val a = r.create("a")
        val b = r.create("b")
        r.softDelete(a.id)
        assertEquals(listOf(a.id), r.purgeDeleted())
        assertTrue(r.exists(b.id))
        assertFalse(r.exists(a.id))
    }

    // ------------------------------------------------------- the index

    @Test
    fun deletedIndexIsRebuiltFromTheFolders() = runBlocking {
        val r = repo()
        r.create("A"); r.create("B")
        r.list() // first list builds the index
        val index = File(root, "index.json")
        assertTrue(index.isFile)
        r.create("C") // later writes keep it current
        assertEquals(3, r.list().size)
        index.delete()
        val rows = r.list()
        assertEquals(3, rows.size)
        assertTrue(index.isFile) // rebuilt and persisted
        assertAllJsonStrict(root)
    }

    @Test
    fun corruptIndexIsSilentlyRebuilt() = runBlocking {
        val r = repo()
        r.create("A")
        File(root, "index.json").writeText("{ not json at all")
        assertEquals(1, r.list().size)
        File(root, "index.json").writeText("{\"indexVersion\":99,\"projects\":[]}")
        assertEquals(1, r.list().size)
        File(root, "index.json").writeText("{\"indexVersion\":1,\"projects\":[{\"id\":\"p1\"}]}")
        assertEquals(1, r.list().size)
        assertAllJsonStrict(root)
    }

    @Test
    fun indexIsOnlyACacheTheFoldersAreTheTruth() = runBlocking {
        val r = repo()
        val a = r.create("A")
        r.create("B")
        r.list() // index is warm

        // 1. a project edited behind the index's back (crash between project write and index write)
        val doc = r.open(a.id).document
        val edited = ProjectDocumentCodec.encode(doc.copy(meta = doc.meta.copy(name = "A-edited", revision = 5)))
        file("p1").writeText(edited)
        assertEquals("A-edited", (r.list().first { it.id == a.id } as ProjectListing.Available).meta.name)

        // 2. a folder that appeared (restore from backup) and one that vanished
        File(root, "p3").mkdirs()
        file("p1").copyTo(file("p3")).let {
            val d3 = ProjectDocumentCodec.decode(file("p3").readText(), pid("p1"), 1)
            file("p3").writeText(ProjectDocumentCodec.encode(d3.copy(meta = d3.meta.copy(id = pid("p3"), name = "C"))))
        }
        File(root, "p2").deleteRecursively()
        val names = r.list().map { (it as ProjectListing.Available).meta.name }.toSet()
        assertEquals(setOf("A-edited", "C"), names)
    }

    @Test
    fun rebuildIndexReturnsTheRowCountAndIgnoresStrayEntries() = runBlocking {
        val r = repo()
        r.create("A"); r.create("B")
        File(root, "not a valid id!").mkdirs()
        File(root, "UPPER").mkdirs()
        File(root, "p9").mkdirs() // empty folder: a half-made project, not listed
        File(root, "stray.txt").writeText("x")
        assertEquals(2, r.rebuildIndex())
        assertEquals(2, r.list().size)
    }

    @Test
    fun indexWriteFailureDoesNotFailTheSaveAndListStillWorks() = runBlocking {
        val r = repo()
        val m = r.create("A")
        writer.failWhen = { it.name == "index.json" }
        val m2 = r.save(m.id, mapOf("v" to num(1)), 1)
        writer.failWhen = null
        assertEquals(2L, m2.revision)
        assertEquals(2L, (r.list().single() as ProjectListing.Available).meta.revision)
    }

    // --------------------------------------- unknown data / future schema

    private fun handWritten(id: String, schema: Int = 1, revision: Long = 4): String = """
        {
          "schemaVersion": $schema,
          "meta": {"id": "$id", "name": "Eski", "createdAt": 10, "modifiedAt": 20, "revision": $revision,
                   "futureMeta": {"deep": [1, 2.50, 9007199254740993]}},
          "sections": {
            "timeline": {"clips": [{"speed": 1.0, "n": 3, "kind": "HOLOGRAM"}]},
            "holo": {"big": 12345678901234567890, "list": [true, null, "x"]}
          },
          "topLevelFuture": {"a": 1}
        }
    """.trimIndent()

    @Test
    fun unknownFieldsAndSectionsRoundTripUntouched() = runBlocking {
        file("p1").parentFile.mkdirs()
        file("p1").writeText(handWritten("p1"))
        val r = repo()

        val before = r.open(pid("p1")).document
        r.save(pid("p1"), mapOf("timeline" to obj("clips" to JsonValue.Arr(emptyList()))), expectedRevision = 4)
        val after = r.open(pid("p1")).document

        assertEquals(5L, after.meta.revision)
        assertEquals(before.sections["holo"], after.sections["holo"]) // unknown section kept
        assertEquals(before.meta.extras, after.meta.extras) // unknown meta field kept
        assertEquals(before.rootExtras, after.rootExtras) // unknown top-level field kept
        assertEquals(obj("clips" to JsonValue.Arr(emptyList())), after.sections["timeline"])
        val text = file("p1").readText()
        assertTrue(text.contains("12345678901234567890")) // lossless number
        assertTrue(text.contains("9007199254740993"))
        assertTrue(text.contains("2.50"))
        // rename / softDelete / duplicate keep them too
        r.rename(pid("p1"), "Yeni")
        r.softDelete(pid("p1"))
        val dup = r.duplicate(pid("p1"), "Kopya")
        val d = r.open(dup.id).document
        assertEquals(before.sections["holo"], d.sections["holo"])
        assertEquals(before.rootExtras, d.rootExtras)
        assertEquals(before.meta.extras, d.meta.extras)
        assertAllJsonStrict(root)
    }

    @Test
    fun futureSchemaIsReadOnlyEverywhere() = runBlocking {
        file("p1").parentFile.mkdirs()
        // a newer build may even have reshaped meta
        val future = """{"schemaVersion": 7, "meta": {"identity": "p1", "title": "Gelecek"}, "sections": {"x": {"y": 1}}, "z": 1}"""
        file("p1").writeText(future)
        val r = repo()

        val row = r.list().single() as ProjectListing.Available
        assertTrue(row.readOnly)
        val opened = r.open(pid("p1"))
        assertTrue(opened.readOnly)
        assertEquals(obj("y" to num(1)), opened.document.sections["x"])

        expectError<ProjectError.ReadOnlyFutureSchema> { runBlocking { r.save(pid("p1"), mapOf("x" to num(2)), opened.meta.revision) } }
        expectError<ProjectError.ReadOnlyFutureSchema> { runBlocking { r.rename(pid("p1"), "N") } }
        expectError<ProjectError.ReadOnlyFutureSchema> { runBlocking { r.softDelete(pid("p1")) } }
        expectError<ProjectError.ReadOnlyFutureSchema> { runBlocking { r.duplicate(pid("p1"), "N") } }
        assertEquals(future, file("p1").readText()) // byte-identical
        assertFalse(file("p1", "project.json.bak").exists())
    }

    @Test
    fun schemaVersionCanOnlyBeRaisedUpToSupported() = runBlocking {
        val r = repo(supported = 3)
        val m = r.create("P")
        assertEquals(3, m.schemaVersion)
        val old = repo(supported = 3)
        val low = old.create("L").id
        // Pretend an old file: lower its stamp by hand, then let the migration raise it.
        file(low.value).writeText(file(low.value).readText().replace("\"schemaVersion\": 3", "\"schemaVersion\": 1"))
        assertEquals(1, old.open(low).meta.schemaVersion)
        val up = old.save(low, emptyMap(), 1, schemaVersion = 2)
        assertEquals(2, up.schemaVersion)
        try {
            old.save(low, emptyMap(), 2, schemaVersion = 1)
            fail()
        } catch (e: IllegalArgumentException) { /* cannot go down */ }
        try {
            old.save(low, emptyMap(), 2, schemaVersion = 4)
            fail()
        } catch (e: IllegalArgumentException) { /* cannot exceed supported */ }
    }

    // ------------------------------------------------- environment faults

    @Test
    fun missingRootListsEmptyAndOpenIsNotFound() = runBlocking {
        val r = repo()
        assertTrue(r.list().isEmpty())
        assertFalse(root.exists()) // listing never creates anything
        expectError<ProjectError.NotFound> { runBlocking { r.open(pid("p1")) } }
        r.create("A")
        assertTrue(root.isDirectory) // created lazily
    }

    @Test
    fun rootThatIsAFileIsATypedStorageError() = runBlocking {
        root.writeText("i am a file")
        val r = repo()
        expectError<ProjectError.Storage> { runBlocking { r.create("A") } }
        expectError<ProjectError.Storage> { runBlocking { r.list() } }
        assertEquals("i am a file", root.readText())
    }

    @Test
    fun readOnlyDirectoryIsATypedStorageErrorAndKeepsTheOldFile() = runBlocking {
        val r = repo()
        val m = r.create("A")
        val dir = File(root, "p1")
        dir.setWritable(false)
        try {
            val ignoresPermissions = try {
                File(dir, "probe").createNewFile().also { File(dir, "probe").delete() }
            } catch (e: java.io.IOException) {
                false
            }
            assumeTrue("running as a user that ignores permissions", !ignoresPermissions)
            expectError<ProjectError.Storage> { runBlocking { r.save(m.id, mapOf("v" to num(1)), 1) } }
            assertEquals(1L, r.open(m.id).meta.revision)
        } finally {
            dir.setWritable(true)
        }
    }

    @Test
    fun idCollisionRetriesAndNeverOverwritesAnExistingProject() = runBlocking {
        val r = repo(ids = SeqIds(listOf("same", "same", "same", "other")))
        val a = r.create("first", mapOf("v" to num(1)))
        val b = r.create("second", mapOf("v" to num(2)))
        assertEquals(pid("same"), a.id)
        assertEquals(pid("other"), b.id)
        assertEquals(num(1), r.open(a.id).document.sections["v"])
        assertEquals("first", r.open(a.id).meta.name)
    }

    @Test
    fun idsAreFilesystemSafe() {
        for (bad in listOf("", ".", "..", "../x", "a/b", "a\\b", "UPPER", "-lead", "sp ace", "x".repeat(65), "a.b", "ü")) {
            assertNull("accepted <$bad>", ProjectId.parse(bad))
        }
        assertNotNull(ProjectId.parse("p0123456789abcdef"))
        val g = ProjectIdGenerator.Random
        val seen = HashSet<String>()
        repeat(200) { assertTrue(seen.add(g.next().value)) }
        assertTrue(seen.all { ProjectId.parse(it) != null })
    }
}
