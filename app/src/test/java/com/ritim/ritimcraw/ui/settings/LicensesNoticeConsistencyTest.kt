package com.ritim.ritimcraw.ui.settings

import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.film.FilmPackManifest
import com.ritim.ritimcraw.film.FilmPackStore
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 7.4 — the in-app Licenses page and the repository NOTICE declare the
 * same APK components: NOTICE part A headings ("A<n>. <name> (<license>)")
 * equal [LicenseEntries] (name + license, same order), and every entry's
 * license text file exists. Installed film packs are listed from their
 * manifests only.
 */
class LicensesNoticeConsistencyTest {

    private fun repoRoot(): File {
        var dir: File? = File(".").absoluteFile.canonicalFile
        repeat(8) {
            val d = dir ?: return@repeat
            if (File(d, "NOTICE").isFile && File(d, "settings.gradle.kts").isFile) return d
            dir = d.parentFile
        }
        throw AssertionError("cannot locate the repository root from " + File(".").absolutePath)
    }

    @Test
    fun screenListsExactlyNoticePartA() {
        val root = repoRoot()
        val notice = File(root, "NOTICE").readText()
        val partA = notice.substringAfter("A. Compiled into the app (APK)").substringBefore("B. In the repository only")
        val heading = Regex("""^A(\d+)\. (.+) \(([^()]+)\)$""", RegexOption.MULTILINE)
        val fromNotice = heading.findAll(partA).map { it.groupValues[2] to it.groupValues[3] }.toList()
        assertTrue("NOTICE part A has no entries", fromNotice.isNotEmpty())
        assertEquals(fromNotice, LicenseEntries.map { it.name to it.license })
        for (e in LicenseEntries) {
            assertTrue("${e.name}: missing license text ${e.textFile}", File(root, e.textFile).isFile)
        }
    }

    @Test
    fun filmPackRowsComeFromTheManifest() {
        val m = FilmPackManifest(
            schema = FilmPackManifest.SCHEMA, packId = "demo-pack", packVersion = "1.2",
            created = null, generator = null,
            source = FilmPackManifest.Source("https://example.org/film", "0123456789abcdef0123", "v3"),
            licenses = listOf(
                FilmPackManifest.License("GPL-3.0-or-later", "a".repeat(64), "code", null),
                FilmPackManifest.License("CC-BY-SA-4.0", "b".repeat(64), null, null),
            ),
            pairs = emptyList(), tables = emptyList(), raw = JsonValue.Obj(emptyMap()),
        )
        val rows = filmPackLicenseRows(listOf(FilmPackStore.Entry("demo-pack", File("demo-pack.rfp"), 1L, 0, m)))
        assertEquals(
            listOf(
                FilmPackLicenseRow(
                    "demo-pack 1.2",
                    "https://example.org/film @ 0123456789ab (v3)",
                    listOf("GPL-3.0-or-later — code", "CC-BY-SA-4.0"),
                ),
            ),
            rows,
        )
        assertTrue(filmPackLicenseRows(emptyList()).isEmpty())
    }
}
