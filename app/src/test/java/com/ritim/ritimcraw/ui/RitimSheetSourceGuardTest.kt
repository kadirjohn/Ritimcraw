package com.ritim.ritimcraw.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * WP 2.1 · source guards for the shared sheet shell (the StaticA11yAuditTest
 * pattern: regex-level scans over the ui sources, each with a reasoned
 * allowlist so a NEW violation goes red).
 *
 * 1. No new raw `ModalBottomSheet(` outside the shell: pickers and forms
 *    use RitimSheet. The allowlist names the pre-existing library-editor
 *    sheets that were deliberately NOT migrated (WP 2.1 scope).
 * 2. The migrated timeline sheets and the share sheets really go through
 *    the shell.
 * 3. The shell's own file honours the a11y rules it exists to give: a
 *    labelled close/back button, no decorative-null glyphs, no hardcoded
 *    copy, no extra `imePadding` anywhere else inside the shell's users.
 */
class RitimSheetSourceGuardTest {

    private fun uiRoot(): File {
        var dir: File? = File(".").absoluteFile.canonicalFile
        var depth = 0
        while (dir != null && depth < 8) {
            for (suffix in listOf("src/main/java/com/ritim/ritimcraw/ui", "app/src/main/java/com/ritim/ritimcraw/ui")) {
                val candidate = File(dir, suffix)
                if (candidate.isDirectory) return candidate
            }
            dir = dir.parentFile
            depth++
        }
        throw AssertionError("cannot locate the ui source root from " + File(".").absolutePath)
    }

    private fun uiSources(): List<File> =
        uiRoot().walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }.toList()

    private fun text(relative: String): String = File(uiRoot(), relative).readText()

    /** Code lines only: comment lines (// and KDoc/block bodies) never count as usage. */
    private fun codeLines(file: File): List<String> =
        file.readLines().map { it.trim() }.filter {
            it.isNotEmpty() && !it.startsWith("//") && !it.startsWith("*") && !it.startsWith("/*")
        }

    @Test
    fun raw_modal_bottom_sheets_exist_only_where_wp_2_1_left_them() {
        val allowed = mapOf(
            // The shell itself.
            "RitimSheet.kt" to 1,
            // Library editor (clip editor) sheets: the export panel keeps its own
            // anchored/paged layout and the editor sheets sit on the colour tabs
            // owned by other work packages; not migrated in WP 2.1.
            "ClipEditorScreen.kt" to 2,
            "EditorTopBar.kt" to 3,
        )
        val found = mutableMapOf<String, Int>()
        for (file in uiSources()) {
            val n = codeLines(file).count { it.contains("ModalBottomSheet(") }
            if (n > 0) found[file.name] = n
        }
        assertEquals(
            "raw ModalBottomSheet( use drifted — new pickers/forms must use RitimSheet " +
                "(ui/components/RitimSheet.kt; docs/RITIMSHEET.md)",
            allowed,
            found,
        )
    }

    @Test
    fun migrated_timeline_sheets_use_the_shell() {
        for (name in listOf("timeline/TimelineSettingsSheet.kt", "timeline/CaptionSheet.kt", "timeline/AudioSettingsSheet.kt")) {
            val src = text(name)
            assertTrue("$name must call RitimSheet(", src.contains("RitimSheet("))
            assertFalse("$name must not open its own ModalBottomSheet", src.contains("ModalBottomSheet("))
        }
    }

    @Test
    fun the_media_panel_is_a_shell_sheet_and_the_old_add_dialog_is_gone() {
        // WP 2.3: the type picker and the panel both ride RitimSheet (Compact, Tall).
        val panel = text("timeline/MediaPanelSheet.kt")
        assertTrue(panel.contains("size = RitimSheetSize.Compact"))
        assertTrue(panel.contains("size = RitimSheetSize.Tall"))
        assertFalse(panel.contains("ModalBottomSheet("))
        assertFalse(panel.contains("AlertDialog("))
        val screen = text("timeline/TimelineScreen.kt")
        assertFalse("the old add dialog is removed", screen.contains("TimelineAddDialog"))
        assertTrue(screen.contains("MediaPanelHost("))
    }

    @Test
    fun the_create_project_sheet_is_a_tall_shell_sheet_and_reuses_the_media_panel() {
        // WP 2.4 (docs/CREATE_PROJECT.md): one Tall RitimSheet with the dirty guard;
        // "start from video" is the media panel in single-pick mode, not a new picker.
        val sheet = text("projects/CreateProjectSheet.kt")
        assertTrue(sheet.contains("RitimSheet("))
        assertTrue(sheet.contains("size = RitimSheetSize.Tall"))
        assertTrue(sheet.contains("dirty = CreateProjectRules.isDirty("))
        assertTrue(sheet.contains("MediaPanelHost("))
        assertTrue(sheet.contains("single = true"))
        for (name in listOf("projects/CreateProjectSheet.kt", "projects/ProjectFormatPickers.kt")) {
            val code = codeLines(File(uiRoot(), name)).joinToString("\n")
            assertFalse("$name: ModalBottomSheet", code.contains("ModalBottomSheet("))
            assertFalse("$name: AlertDialog", code.contains("AlertDialog("))
            assertFalse("$name: imePadding", code.contains("imePadding("))
            assertFalse("$name: navigationBarsPadding", code.contains("navigationBarsPadding("))
            assertFalse("$name: windowInsetsPadding", code.contains("windowInsetsPadding("))
        }
    }

    @Test
    fun the_share_sheets_use_the_shell_and_the_duplicate_confirm_stays_a_dialog() {
        val nav = text("AppNav.kt")
        assertTrue(nav.contains("title = stringResource(R.string.share_dialog_title)"))
        assertTrue(nav.contains("title = stringResource(R.string.share_multi_dialog_title, count)"))
        // Both share prompts are sheets: their titles sit on RitimSheet(, never on an AlertDialog(.
        val lines = nav.lines()
        fun callBefore(titleLine: String): String {
            val at = lines.indexOfFirst { it.contains(titleLine) }
            return lines.subList((at - 3).coerceAtLeast(0), at + 1).joinToString("\n")
        }
        assertTrue(callBefore("title = stringResource(R.string.share_dialog_title)").contains("RitimSheet("))
        assertTrue(callBefore("title = stringResource(R.string.share_multi_dialog_title, count)").contains("RitimSheet("))
        // The short duplicate confirm is a dialog on purpose (owner rule).
        val dupAt = lines.indexOfFirst { it.contains("title = { Text(stringResource(R.string.import_duplicate_title)) }") }
        assertTrue(lines.subList((dupAt - 3).coerceAtLeast(0), dupAt + 1).joinToString("\n").contains("AlertDialog("))
    }

    @Test
    fun the_shell_file_keeps_its_accessibility_floor() {
        val file = File(uiRoot(), "components/RitimSheet.kt")
        val code = codeLines(file)
        assertFalse(
            "the shell's glyphs must carry descriptions, never contentDescription = null",
            code.any { Regex("""contentDescription\s*=\s*null""").containsMatchIn(it) },
        )
        // Both header buttons are labelled by the dedicated strings.
        assertTrue(code.any { it.contains("contentDescription = stringResource(R.string.ritim_sheet_close)") })
        assertTrue(code.any { it.contains("contentDescription = stringResource(R.string.ritim_sheet_back)") })
        // No literal copy: every Text( takes a resource or a parameter.
        val literalText = Regex("\\bText\\(\\s*(text\\s*=\\s*)?\"")
        assertFalse(code.any { literalText.containsMatchIn(it) })
        // Single inset owner: the shell applies the IME padding once.
        assertEquals(1, code.count { it.contains(".imePadding()") })
    }

    @Test
    fun sheet_content_never_adds_its_own_ime_or_navigation_padding() {
        // The double inset the shell exists to prevent: callers inside a RitimSheet
        // must not add their own imePadding()/navigationBarsPadding().
        for (name in listOf(
            "timeline/TimelineSettingsSheet.kt",
            "timeline/CaptionSheet.kt",
            "timeline/AudioSettingsSheet.kt",
        )) {
            val code = codeLines(File(uiRoot(), name)).joinToString("\n")
            assertFalse("$name: imePadding", code.contains("imePadding("))
            assertFalse("$name: navigationBarsPadding", code.contains("navigationBarsPadding("))
            assertFalse("$name: windowInsetsPadding", code.contains("windowInsetsPadding("))
        }
    }
}
