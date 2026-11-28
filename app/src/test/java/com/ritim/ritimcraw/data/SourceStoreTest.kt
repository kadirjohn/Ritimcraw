package com.ritim.ritimcraw.data

import java.io.File
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The saved import-sources list (brief 04 storage, A1/A2): project.json
 * persistence with old-file compatibility (the legacy importFolder
 * scalar loads as the list's first record), omit-when-empty, dedupe on
 * add, rename/remove, section preservation — the ImportFolderStoreTest
 * shape over a LIST store.
 */
class SourceStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** A fresh store + its own project.json in a fresh subfolder. */
    private fun newStore(): Pair<SourceStore, File> {
        val dir = tmp.newFolder()
        val f = File(dir, "project.json")
        return SourceStore(f) to f
    }

    private val tree =
        "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FMotionCam"
    private val ssd =
        "content://com.android.externalstorage.documents/tree/1111-2222%3ASSD%2FMotionCam"

    private fun record(uri: String, name: String, kind: SourceKind2 = SourceKind2.DEVICE) =
        SourceRecord(uri = uri, name = name, kind = kind)

    // ---- fresh state / old files ----

    @Test
    fun missing_file_loads_as_no_sources() {
        assertTrue(newStore().first.all().isEmpty())
    }

    @Test
    fun old_file_without_any_key_loads_as_no_sources() {
        val f = tmp.newFile("project.json")
        f.writeText(
            """{"version":1,"grades":{"clip-a":{"version":1}},"sources":[]}""",
            StandardCharsets.UTF_8,
        )
        assertTrue(SourceStore(f).all().isEmpty())
    }

    @Test
    fun blank_legacy_scalar_loads_as_no_sources() {
        val f = tmp.newFile("project.json")
        f.writeText("""{"version":1,"importFolder":""}""", StandardCharsets.UTF_8)
        assertTrue(SourceStore(f).all().isEmpty())
    }

    // ---- old-file migration (the legacy scalar becomes the list) ----

    @Test
    fun legacy_scalar_loads_as_one_device_record() {
        val f = tmp.newFile("project.json")
        f.writeText(
            """{"version":1,"importFolder":"$tree"}""",
            StandardCharsets.UTF_8,
        )
        val sources = SourceStore(f).all()
        assertEquals(1, sources.size)
        assertEquals(tree, sources[0].uri)
        assertEquals(SourceKind2.DEVICE, sources[0].kind)
    }

    @Test
    fun legacy_scalar_name_is_the_decoded_last_segment() {
        val f = tmp.newFile("project.json")
        f.writeText(
            """{"version":1,"importFolder":"$tree"}""",
            StandardCharsets.UTF_8,
        )
        assertEquals("MotionCam", SourceStore(f).all()[0].name)
    }

    @Test
    fun a_list_entry_wins_over_the_legacy_scalar() {
        // Both keys present: the LIST is the truth; the legacy scalar is
        // ignored (the migration ran once — a round trip never duplicates).
        val f = tmp.newFile("project.json")
        f.writeText(
            """{"version":1,"importFolder":"$tree","importSources":[{""" +
                """"uri":"$ssd","name":"SSD","kind":"external"}]}""",
            StandardCharsets.UTF_8,
        )
        val sources = SourceStore(f).all()
        assertEquals(1, sources.size)
        assertEquals(ssd, sources[0].uri)
    }

    @Test
    fun reading_a_legacy_file_writes_nothing() {
        val old = """{"version":1,"importFolder":"$tree","grades":{"clip-a":{"version":1}}}"""
        val f = tmp.newFile("project.json")
        f.writeText(old, StandardCharsets.UTF_8)
        SourceStore(f).all() // the migration read only
        assertEquals(old, f.readText(StandardCharsets.UTF_8))
    }

    @Test
    fun first_add_after_migration_preserves_the_legacy_key() {
        // The migrated entry lands on the first WRITE, and the legacy
        // scalar stays for the scalar store's own readers.
        val f = tmp.newFile("project.json")
        f.writeText("""{"version":1,"importFolder":"$tree"}""", StandardCharsets.UTF_8)
        val s = SourceStore(f)
        val migrated = s.all()[0]
        s.add(migrated) // the caller persists what the migration read
        val text = f.readText(StandardCharsets.UTF_8)
        assertTrue("legacy key lost: $text", """"importFolder":"$tree"""" in text)
        assertTrue("list key missing: $text", "importSources" in text)
        assertEquals(listOf(migrated), s.all())
    }

    // ---- omit-when-empty ----

    @Test
    fun removing_the_last_source_removes_the_key() {
        val (s, f) = newStore()
        s.add(record(tree, "MotionCam"))
        s.remove(tree)
        assertTrue(s.all().isEmpty())
        assertFalse(SourceStore.WIRE_NAME in f.readText(StandardCharsets.UTF_8))
    }

    @Test
    fun removing_the_last_legacy_source_pins_an_empty_list() {
        // The resurrection guard: with a legacy importFolder scalar still
        // in the file, removing the last source must write the EXPLICIT
        // empty list — an omitted key would fall back to the legacy
        // scalar and the just-removed source would reappear.
        val f = tmp.newFile("project.json")
        f.writeText("""{"version":1,"importFolder":"$tree"}""", StandardCharsets.UTF_8)
        val s = SourceStore(f)
        s.remove(tree) // the migration-derived entry
        assertTrue(s.all().isEmpty())
        assertTrue("\"importSources\":[]" in f.readText(StandardCharsets.UTF_8))
        // And the legacy scalar itself stays (the scalar store's own key).
        assertTrue("importFolder" in f.readText(StandardCharsets.UTF_8))
    }

    @Test
    fun clearing_without_a_file_creates_nothing() {
        val (s, f) = newStore()
        s.remove(tree)
        assertFalse(f.exists())
    }

    // ---- add / dedupe (A2) ----

    @Test
    fun add_round_trips_name_and_kind() {
        val (s, _) = newStore()
        val out = s.add(record(ssd, "SSD MotionCam", SourceKind2.EXTERNAL))
        assertEquals(listOf(record(ssd, "SSD MotionCam", SourceKind2.EXTERNAL)), out)
        assertEquals(out, s.all())
    }

    @Test
    fun the_same_folder_cannot_be_added_twice() {
        val (s, _) = newStore()
        s.add(record(tree, "MotionCam"))
        val out = s.add(record(tree, "A second pick of the same tree"))
        assertEquals(1, out.size)
        assertEquals("MotionCam", out[0].name) // the original record is untouched
    }

    @Test
    fun different_folders_both_stay() {
        val (s, _) = newStore()
        s.add(record(tree, "MotionCam"))
        s.add(record(ssd, "SSD", SourceKind2.EXTERNAL))
        assertEquals(2, s.all().size)
    }

    // ---- rename / remove ----

    @Test
    fun rename_changes_the_name_only() {
        val (s, _) = newStore()
        s.add(record(tree, "MotionCam"))
        val out = s.rename(tree, "MotionCam 2")
        assertEquals("MotionCam 2", out[0].name)
        assertEquals(tree, out[0].uri)
        assertEquals(SourceKind2.DEVICE, out[0].kind)
    }

    @Test
    fun a_blank_rename_is_refused() {
        val (s, _) = newStore()
        s.add(record(tree, "MotionCam"))
        assertEquals("MotionCam", s.rename(tree, "   ")[0].name)
    }

    @Test
    fun renaming_an_unknown_uri_is_a_no_op() {
        val (s, _) = newStore()
        assertTrue(s.rename("content://nope", "X").isEmpty())
    }

    @Test
    fun remove_drops_only_the_named_uri() {
        val (s, _) = newStore()
        s.add(record(tree, "MotionCam"))
        s.add(record(ssd, "SSD", SourceKind2.EXTERNAL))
        val out = s.remove(tree)
        assertEquals(listOf(record(ssd, "SSD", SourceKind2.EXTERNAL)), out)
    }

    // ---- section preservation / store isolation ----

    @Test
    fun add_write_preserves_the_other_sections_and_scalars() {
        val f = tmp.newFile("project.json")
        f.writeText(
            """{"version":1,"grades":{"clip-a":{"version":1}},"sources":[],""" +
                """"luts":[],"presets":[],"gyroFolder":"$tree","importFolder":"$tree"}""",
            StandardCharsets.UTF_8,
        )
        SourceStore(f).add(record(ssd, "SSD", SourceKind2.EXTERNAL))
        val text = f.readText(StandardCharsets.UTF_8)
        for (key in listOf("grades", "sources", "luts", "presets", "gyroFolder", "importFolder")) {
            assertTrue("missing key $key in $text", key in text)
        }
    }

    @Test
    fun a_list_write_survives_another_store_write() {
        // The other stores rewrite through ProjectJson.withSection, which
        // re-renders unknown top-level entries raw — a grade save must not
        // drop the sources list.
        val f = tmp.newFile("project.json")
        SourceStore(f).add(record(tree, "MotionCam"))
        val afterAdd = f.readText(StandardCharsets.UTF_8)
        f.writeText(GradeStore.mergeInto(afterAdd, mapOf("clip-a" to GradeK())), StandardCharsets.UTF_8)
        assertEquals(listOf(record(tree, "MotionCam")), SourceStore(f).all())
    }

    @Test
    fun the_legacy_scalar_store_survives_list_writes() {
        val f = tmp.newFile("project.json")
        ImportFolderStore(f).put(tree)
        SourceStore(f).add(record(ssd, "SSD", SourceKind2.EXTERNAL))
        assertEquals(tree, ImportFolderStore(f).get())
    }

    // ---- wire format details ----

    @Test
    fun device_kind_is_omitted_and_external_rendered() {
        val text = SourceStore.mergeInto(
            null,
            listOf(record(tree, "A"), record(ssd, "B", SourceKind2.EXTERNAL)),
        )
        assertTrue(text.contains("\"kind\":\"external\""))
        assertFalse(text.contains("\"kind\":\"device\""))
    }

    @Test
    fun a_blank_name_is_omitted_from_the_wire() {
        val text = SourceStore.mergeInto(null, listOf(record(tree, "")))
        assertFalse("\"name\"" in text)
    }

    @Test
    fun empty_list_renders_no_key() {
        val text = SourceStore.mergeInto("""{"version":1,"grades":{}}""", emptyList())
        assertFalse(SourceStore.WIRE_NAME in text)
        assertTrue("grades" in text)
    }

    // ---- malformed -> empty (never a crash) ----

    @Test
    fun malformed_file_degrades_to_no_sources() {
        val f = tmp.newFile("project.json")
        f.writeText("""{"version":1,"importSources":[{"uri""", StandardCharsets.UTF_8)
        assertTrue(SourceStore(f).all().isEmpty())
    }

    @Test
    fun a_non_string_uri_entry_is_skipped() {
        val f = tmp.newFile("project.json")
        f.writeText("""{"version":1,"importSources":[{"uri":3,"name":"X"}]}""", StandardCharsets.UTF_8)
        assertTrue(SourceStore(f).all().isEmpty())
    }

    @Test
    fun an_unknown_kind_parses_as_device() {
        val f = tmp.newFile("project.json")
        f.writeText(
            """{"version":1,"importSources":[{"uri":"$ssd","name":"X","kind":"weird"}]}""",
            StandardCharsets.UTF_8,
        )
        assertEquals(SourceKind2.DEVICE, SourceStore(f).all()[0].kind)
    }
}
