package com.ritim.ritimcraw.filmref

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * WP 6.1 · plan D13 guard: no film data in the repository tree.
 *
 * Film profile/table data, the reference's sources and every reference output
 * (golden float dumps, local manifest) must stay in the local development
 * directory (~/.ritimcraw-dev/film-ref/). The repository carries only the
 * tools/film-ref scripts, definitions and docs. This test walks the working
 * tree (build outputs and VCS metadata skipped) and fails on:
 *
 *  1. film-data / float-dump file types anywhere (.npz .npy .f32 .f16 .exr .pfm .lut)
 *     and Ritimcraw film packs (.rfp, WP 6.2 — a pack built from the reference
 *     carries film data; the loader reads them only from the user's pick);
 *  2. local-directory paths copied in (`.ritimcraw-dev`,
 *     `film-ref/golden|src|venv|tables|packs`);
 *  3. anything in tools/film-ref that is not a tool/definition file;
 *  4. JSON that looks like a stock profile (spectral sensitivity + density curves);
 *  5. any file whose SHA-256 equals a stock profile hash listed in
 *     tools/film-ref/pairs.json (the pinned reference's own profile files);
 *  6. a local manifest (schema id) outside the two repo templates.
 *
 * The detector is tested on synthetic paths first, so the guard can't pass
 * vacuously.
 */
class FilmReferenceDataGuardTest {

    private val skipDirs = setOf(
        ".git", ".gradle", "build", ".cxx", ".kotlin", ".idea", "node_modules",
        ".externalNativeBuild", "captures", "STEPS", ".planning", ".impeccable", ".gsd", "__pycache__",
    )
    private val forbiddenExt = setOf("npz", "npy", "f32", "f16", "exr", "pfm", "lut")
    private val toolExt = setOf("py", "sh", "json", "txt", "md")
    /**
     * (2026-12-05) The BUILT-IN pack: one .rfp may ship as an app asset
     * (assets/film/<id>.rfp, the app's own distribution of a verified
     * pack — same reader as the user's import). Everything else stays
     * forbidden: golden dumps, raw tables, the reference's own data.
     */
    private val builtinPackDir = "app/src/main/assets/film/"
    private val toolJson = setOf(
        "patches.json", "pairs.json", "contract.json", "manifest.schema.json", "manifest.example.json",
    )
    private val manifestSchemaId = "ritimcraw.filmref.manifest/1"

    private fun repoRoot(): File {
        var dir: File? = File(".").absoluteFile.canonicalFile
        repeat(8) {
            val d = dir ?: return@repeat
            if (File(d, "tools/film-ref").isDirectory && File(d, "settings.gradle.kts").isFile) return d
            dir = d.parentFile
        }
        throw AssertionError("cannot locate the repository root from " + File(".").absolutePath)
    }

    /** Path-only verdict (rules 1–3); null = fine. [rel] uses '/' separators. */
    internal fun pathViolation(rel: String): String? {
        val parts = rel.split('/')
        val name = parts.last()
        val ext = name.substringAfterLast('.', "").lowercase()
        // (2026-12-05) the built-in pack: exactly one .rfp directly under the
        // app's film assets dir (no nesting), nothing else.
        if (ext == "rfp") {
            val inDir = parts.dropLast(1).joinToString("/") + "/"
            return if (inDir == builtinPackDir) null else "film pack outside the built-in asset dir"
        }
        if (ext in forbiddenExt) return "film data / float dump type .$ext"
        if (".ritimcraw-dev" in parts) return "local film reference directory copied into the repo"
        val i = parts.indexOf("film-ref")
        if (i >= 0 && i + 1 < parts.size && parts[i + 1] in setOf("golden", "src", "venv", "tables", "packs")) {
            return "local film-ref/${parts[i + 1]} directory inside the repo"
        }
        if (rel.startsWith("tools/film-ref/")) {
            if (ext !in toolExt) return "non-tool file type in tools/film-ref"
            if (ext == "json" && parts.size == 3 && name !in toolJson) return "unexpected JSON in tools/film-ref"
            if (name == "manifest.json") return "local manifest inside tools/film-ref"
        }
        return null
    }

    /** Content verdict for JSON (rules 4 and 6). */
    internal fun jsonViolation(rel: String, text: String): String? {
        if ("\"log_sensitivity\"" in text && "\"density_curves\"" in text) return "looks like a film stock profile"
        if (manifestSchemaId in text && !rel.startsWith("tools/film-ref/manifest.")) return "local film manifest copied in"
        return null
    }

    private fun walk(root: File): List<File> {
        val out = ArrayList<File>()
        fun rec(dir: File) {
            val kids = dir.listFiles() ?: return
            for (f in kids.sortedBy { it.name }) {
                if (f.isDirectory) {
                    if (f.name !in skipDirs) rec(f)
                } else {
                    out.add(f)
                }
            }
        }
        rec(root)
        return out
    }

    private fun sha256(f: File): String =
        MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

    private fun profileHashes(root: File): Set<String> {
        val text = File(root, "tools/film-ref/pairs.json").readText()
        return Regex("\"(?:negative|print)_sha256\"\\s*:\\s*\"([0-9a-f]{64})\"").findAll(text)
            .map { it.groupValues[1] }.toSet()
    }

    @Test
    fun detector_flags_synthetic_violations() {
        val bad = listOf(
            "golden/FR-A/output.f32",
            "app/src/main/assets/film/spectra.npy",
            "core/tests/data/tables.npz",
            "docs/out.exr",
            "x/.ritimcraw-dev/film-ref/manifest.json",
            "tools/film-ref/golden/FR-A/meta.json",
            "tools/film-ref/src/README.md",
            "tools/film-ref/venv/bin/activate",
            "tools/film-ref/stock_profile.json",
            "tools/film-ref/table.bin",
            "tools/film-ref/manifest.json",
            "third_party/x/coeffs.lut",
            // (2026-12-05) a pack OUTSIDE the built-in asset dir is still
            // film data: res/raw, test resources, any other assets path.
            "app/src/main/res/raw/core.rfp",
            "app/src/test/resources/film/sample.rfp",
            "app/src/main/assets/film/extra/other.rfp",
            "app/src/main/assets/film/extra/other.rfp",
            "tools/film-ref/tables/FR-A.lut3d.f16",
            "tools/film-ref/packs/index.md",
        )
        for (p in bad) assertNotNull("should flag $p", pathViolation(p))
        val good = listOf(
            "tools/film-ref/patches.json", "tools/film-ref/generate.py", "tools/film-ref/filmref/patches.py",
            "tools/film-ref/tests/test_compare.py", "tools/film-ref/requirements.lock.txt",
            "docs/FILM_REFERENCE.md", "core/tests/golden/data/drt_sdr.golden",
            "third_party/samsung-log/SamsungLog_to_Rec709_3DLUT_v1.0.cube",
            "tools/film-ref/testvectors/filmpack_v1.txt", "tools/film-ref/build_tables.py",
            "app/src/main/java/com/ritim/ritimcraw/film/FilmPackReader.kt",
            // (2026-12-05) THE built-in pack: exactly this dir, one file.
            "app/src/main/assets/film/ritimcraw.film.core-2.rfp",
        )
        for (p in good) assertEquals("should accept $p", null, pathViolation(p))
        assertNotNull(jsonViolation("a/b.json", """{"data":{"log_sensitivity":[1],"density_curves":[2]}}"""))
        assertNotNull(jsonViolation("a/manifest.json", """{"schema":"$manifestSchemaId"}"""))
        assertEquals(null, jsonViolation("tools/film-ref/manifest.example.json", """{"schema":"$manifestSchemaId"}"""))
        assertEquals(null, jsonViolation("app/x.json", """{"density":1}"""))
    }

    @Test
    fun repository_tree_contains_no_film_data() {
        val root = repoRoot()
        val hashes = profileHashes(root)
        assertTrue("pairs.json must list profile hashes", hashes.size >= 2)
        val violations = ArrayList<String>()
        val files = walk(root)
        for (f in files) {
            val rel = f.relativeTo(root).invariantSeparatorsPath
            pathViolation(rel)?.let { violations.add("$rel: $it") }
            if (f.extension.equals("json", ignoreCase = true) && f.length() < 16L * 1024 * 1024) {
                jsonViolation(rel, f.readText())?.let { violations.add("$rel: $it") }
                if (sha256(f) in hashes) violations.add("$rel: byte-identical to a reference stock profile")
            }
        }
        assertTrue("walked suspiciously few files (${files.size})", files.size > 100)
        assertTrue("film data in the repository (plan D13):\n" + violations.joinToString("\n"), violations.isEmpty())
    }

    @Test
    fun gitignore_keeps_local_reference_out() {
        val ignore = File(repoRoot(), ".gitignore").readLines().map { it.trim() }
        for (p in listOf(".ritimcraw-dev/", "tools/film-ref/golden/", "*.npz", "*.npy", "*.f32", "*.rfp", "*.f16")) {
            assertTrue(".gitignore must contain $p", p in ignore)
        }
        // (2026-12-05) the built-in pack asset is the one .rfp the repo keeps.
        assertTrue(".gitignore must re-include the built-in pack asset", "!app/src/main/assets/film/*.rfp" in ignore)
    }
}
