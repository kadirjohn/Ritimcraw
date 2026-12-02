package com.ritim.ritimcraw.ui.editor.grade

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * WP 5.4 characterization: the grade panels' CONTROL FINGERPRINT.
 *
 * The Light / Color / Detail / Frame panel bodies moved out of
 * ClipEditorScreen.kt into the ui/editor/grade package. The move must not
 * change the library editor's behavior, look or copy — and the panels'
 * logic lives in composable lambdas the JVM suite cannot run. So this test
 * pins what the panels SAY in source: every capitalized call (the
 * composable / constructor convention — GradeSlider, RawToggleRow, Text,
 * Column, Tab, SegmentedButton, ...) inside the panel-family functions,
 * with its whole argument list normalized. That captures, per control:
 * the label resource (copy), the value read, the valueRange bounds, the
 * step, the readout format, the onChange value mapping (the snap), the
 * double-tap reset mapping, which route the control reports on (onChange =
 * slider gesture, onToggleChange / onReset / onCropEdit = discrete undo
 * steps), modifier chains, typography and color tokens.
 *
 * The golden (src/test/resources/grade/grade_panel_fingerprint.txt) was
 * generated from the PRE-refactor tree (main d5593f37, panels still inside
 * ClipEditorScreen.kt) and passed there before any code moved; the same
 * golden passes after the move. A deliberate panel change regenerates it:
 * the failing run writes the actual fingerprint to
 * build/test-fingerprints/grade_panel_fingerprint.actual.txt for review.
 *
 * The helper bodies that moved WITHOUT any edit ([VERBATIM_BODIES]) are
 * pinned whole as well: a SHA-256 of the comment-stripped, whitespace-
 * collapsed body (everything after the parameter list — the declaration's
 * visibility may change, its code may not).
 *
 * Normalization (documented equivalences, nothing else):
 *  - comments are stripped and whitespace collapsed;
 *  - a chain starting at the component's `modifier` parameter reads as
 *    `Modifier` (each panel root gained a `modifier: Modifier = Modifier`
 *    parameter — identical at its default, which is what the library
 *    editor passes);
 *  - a `modifier = modifier` argument is dropped: the dispatcher panels
 *    (Color, Frame) forward their own modifier to the body they show,
 *    again the identity at the default.
 */
class GradePanelFingerprintTest {

    // ---- source location (StaticA11yAuditTest's walk-up pattern) ----------

    private fun editorRoot(): File {
        val suffixes = listOf(
            "src/main/java/com/ritim/ritimcraw/ui/editor",
            "app/src/main/java/com/ritim/ritimcraw/ui/editor",
        )
        var dir: File? = File(".").absoluteFile.canonicalFile
        var depth = 0
        while (dir != null && depth < 8) {
            for (suffix in suffixes) {
                val candidate = File(dir, suffix)
                if (candidate.isDirectory) return candidate
            }
            dir = dir.parentFile
            depth++
        }
        throw AssertionError("cannot locate the ui/editor source root from " + File(".").absolutePath)
    }

    private fun editorSources(): List<File> =
        editorRoot().walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }.toList()

    // ---- extraction ---------------------------------------------------------

    /** A top-level function declaration line (annotations sit on their own lines). */
    private val topLevelFun = Regex("""^(?:private |internal |public )?fun ([A-Za-z_][A-Za-z0-9_]*)\(""")

    /**
     * (file, function name, body text) for every TOP-LEVEL function named in
     * [PANEL_FAMILY]: from its `fun` line to the first column-0 `}` after it
     * (this codebase's block-function shape).
     */
    private fun familyFunctions(): List<Triple<File, String, String>> {
        val out = mutableListOf<Triple<File, String, String>>()
        for (file in editorSources()) {
            val lines = file.readLines()
            var i = 0
            while (i < lines.size) {
                val m = topLevelFun.find(lines[i])
                if (m != null && m.groupValues[1] in PANEL_FAMILY) {
                    var end = i + 1
                    while (end < lines.size && lines[end] != "}") end++
                    out.add(Triple(file, m.groupValues[1], lines.subList(i, minOf(end + 1, lines.size)).joinToString("\n")))
                    i = end + 1
                    continue
                }
                i++
            }
        }
        return out
    }

    /** Strips // and block comments, leaving string literals intact. */
    private fun stripComments(src: String): String {
        val sb = StringBuilder()
        var i = 0
        var inString = false
        while (i < src.length) {
            val c = src[i]
            if (inString) {
                sb.append(c)
                if (c == '\\' && i + 1 < src.length) {
                    sb.append(src[i + 1]); i += 2; continue
                }
                if (c == '"') inString = false
                i++
                continue
            }
            if (c == '"') { inString = true; sb.append(c); i++; continue }
            if (c == '/' && i + 1 < src.length && src[i + 1] == '/') {
                while (i < src.length && src[i] != '\n') i++
                continue
            }
            if (c == '/' && i + 1 < src.length && src[i + 1] == '*') {
                // Kotlin block comments nest.
                var depth = 1
                i += 2
                while (i < src.length && depth > 0) {
                    if (src.startsWith("/*", i)) { depth++; i += 2 } else if (src.startsWith("*/", i)) { depth--; i += 2 } else i++
                }
                continue
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    private val callStart = Regex("""(?<![A-Za-z0-9_.])([A-Z][A-Za-z0-9_]*)\(""")

    /** The balanced `( ... )` starting at [open] (string-literal aware). */
    private fun balancedArgs(src: String, open: Int): String {
        var depth = 0
        var i = open
        var inString = false
        while (i < src.length) {
            val c = src[i]
            if (inString) {
                if (c == '\\') { i += 2; continue }
                if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> inString = true
                    '(' -> depth++
                    ')' -> { depth--; if (depth == 0) return src.substring(open, i + 1) }
                }
            }
            i++
        }
        return src.substring(open)
    }

    private fun normalize(call: String): String =
        call.replace(Regex("""\s+"""), " ")
            .replace(" .", ".")
            .replace("( ", "(")
            .replace(" )", ")")
            .replace(Regex(""",\s*\)"""), ")")
            .replace(Regex("""(?<![A-Za-z0-9_.])modifier\."""), "Modifier.")
            .replace(Regex(""",?\s*\bmodifier = modifier\b(?=\s*[,)])"""), "")
            .replace("(, ", "(")
            .trim()

    /** The fingerprint lines: `Function | Call(normalized args)` in source order, functions by name. */
    private fun fingerprint(): List<String> {
        val lines = mutableListOf<String>()
        for ((_, name, body) in familyFunctions().sortedBy { it.second }) {
            val code = stripComments(body)
            // Skip the declaration's own signature: calls start after the
            // parameter list's closing paren.
            val sigOpen = code.indexOf('(')
            val bodyStart = sigOpen + balancedArgs(code, sigOpen).length
            val bodyCode = code.substring(bodyStart)
            for (m in callStart.findAll(bodyCode)) {
                val open = m.range.last
                lines.add(name + " | " + m.groupValues[1] + normalize(balancedArgs(bodyCode, open)))
            }
            if (name in VERBATIM_BODIES) {
                lines.add("#body " + name + " " + sha256(normalize(bodyCode)))
            }
        }
        return lines
    }

    private fun sha256(s: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
            .joinToString("") { "%02x".format(it) }

    // ---- tests ----------------------------------------------------------------

    @Test
    fun every_panel_family_function_exists_exactly_once() {
        val found = familyFunctions().groupBy { it.second }.mapValues { (_, v) -> v.map { it.first.name } }
        for (name in PANEL_FAMILY) {
            val files = found[name].orEmpty()
            assertEquals(
                "$name must be declared exactly once under ui/editor (no duplicate panel code); found in $files",
                1,
                files.size,
            )
        }
    }

    /**
     * Added AFTER the move (not a characterization pin): the panel family
     * lives in the ui/editor/grade package and nowhere else — the library
     * editor calls the shared components, no inline copy remains.
     */
    @Test
    fun the_panel_family_lives_in_the_grade_package() {
        for ((file, name, _) in familyFunctions()) {
            assertEquals("$name must live in ui/editor/grade", "grade", file.parentFile.name)
        }
        val screen = File(editorRoot(), "ClipEditorScreen.kt").readText()
        for (name in PANEL_FAMILY) {
            assertTrue("ClipEditorScreen.kt must not declare $name", !Regex("""fun $name\(""").containsMatchIn(screen))
        }
    }

    @Test
    fun panel_control_fingerprint_matches_the_pre_refactor_golden() {
        val actual = fingerprint()
        assertTrue("fingerprint unexpectedly empty", actual.size > 100)
        val goldenStream = javaClass.classLoader?.getResourceAsStream(GOLDEN)
        val expected = goldenStream?.bufferedReader()?.readLines()?.filter { it.isNotBlank() }
        if (expected == null || expected != actual) {
            val outDir = File(editorRoot().path.substringBefore("src/main/java") + "build/test-fingerprints")
            outDir.mkdirs()
            val outFile = File(outDir, "grade_panel_fingerprint.actual.txt")
            outFile.writeText(actual.joinToString("\n") + "\n")
            if (expected == null) fail("golden $GOLDEN missing; actual written to ${outFile.path}")
            val firstDiff = expected!!.indices.firstOrNull { it >= actual.size || expected[it] != actual[it] }
                ?: actual.size.coerceAtMost(expected.size)
            fail(
                "grade panel control fingerprint drifted (expected ${expected.size} lines, actual ${actual.size}); " +
                    "first difference at line ${firstDiff + 1}:\n  expected: ${expected.getOrNull(firstDiff)}\n" +
                    "  actual:   ${actual.getOrNull(firstDiff)}\nfull actual: ${outFile.path}",
            )
        }
    }

    companion object {
        const val GOLDEN = "grade/grade_panel_fingerprint.txt"

        /** The panel bodies (and their row helpers) WP 5.4 extracted. */
        val PANEL_FAMILY = setOf(
            "LightPanel",
            "ColorPanel",
            "ColorBalanceBody",
            "ColorLookBody",
            "ColorSubTabRow",
            "ColorWheelSection",
            "DetailPanel",
            "FramePanel",
            "FrameSubTabRow",
            "FrameCropBody",
            "FrameStabilizeBody",
            "LutRow",
            "RawToggleRow",
        )

        /** Family members whose whole body moved unedited (hash-pinned). */
        val VERBATIM_BODIES = setOf(
            "ColorBalanceBody",
            "ColorLookBody",
            "ColorSubTabRow",
            "ColorWheelSection",
            "FrameSubTabRow",
            "FrameCropBody",
            "FrameStabilizeBody",
            "LutRow",
            "RawToggleRow",
        )
    }
}
