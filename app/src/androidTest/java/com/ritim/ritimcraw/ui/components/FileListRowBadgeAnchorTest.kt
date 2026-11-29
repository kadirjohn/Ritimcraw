package com.ritim.ritimcraw.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * FileListRow badge-anchor regression test (owner bug report 2026-11-29:
 * "silinmis video satirinda alttaki MCRAW rozeti sola kayiyor"): the
 * format badge sits at the text block's bottom-END corner, and its x
 * position must NOT depend on the row's degraded state — a healthy row
 * and a GONE (file-missing / Re-link) row render their badges at the
 * SAME right edge, so a mixed list shows one aligned badge column.
 *
 * INSTRUMENTED — position semantics need a real layout pass, so this
 * runs on a device/emulator (connectedDebugAndroidTest), the
 * ThemeSliderTest precedent. The pure decisions stay host-side
 * (LibraryRowModelTest pins the status/badge text rules); this pins the
 * LAYOUT contract on top:
 *
 * - the degraded row's action ([FileListRow.accessActionText]) renders
 *   in the last line's bottom-START corner ("the badge never moves" —
 *   the 2026-11-28 proxy-status rule, now the component's own contract
 *   for the degraded action too),
 * - the trailing slot does NOT carry the degraded action anymore: even
 *   a caller that still passes [FileListRow.trailingContent] on a
 *   degraded row gets it ignored (the corner owns the action), so the
 *   weighted text column never shrinks by an action label and the badge
 *   cannot shift — the original bug (the "Re-link" label rode the
 *   trailing slot, dragging the badge left on GONE rows).
 */
@RunWith(AndroidJUnit4::class)
class FileListRowBadgeAnchorTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun degradedRowAnchorsItsBadgeAtTheSameRightEdgeAsAHealthyRow() {
        composeRule.setContent {
            Column(Modifier.fillMaxWidth()) {
                FileListRow(
                    fileName = "healthy_clip",
                    supportingLine = "3840×2160 · 0:12",
                    thumbnailPath = null,
                    badge = FormatBadge(FormatBadgeStyle.MOTIONCAM, "MCRAW"),
                    frameWidth = 1920,
                    frameHeight = 1080,
                )
                FileListRow(
                    fileName = "deleted_clip",
                    supportingLine = "3840×2160 · 0:12",
                    thumbnailPath = null,
                    badge = FormatBadge(FormatBadgeStyle.MOTIONCAM, "MCRAW"),
                    accessLost = true,
                    accessLostLine = "File missing",
                    // The FIXED wiring: the action rides the status corner.
                    accessActionText = "Re-link",
                    // A legacy-style stray trailing label on a degraded row
                    // must be IGNORED (the corner owns the action) — this is
                    // the reintroduction guard for the original bug.
                    trailingContent = trailingLabel(),
                    frameWidth = 1920,
                    frameHeight = 1080,
                )
            }
        }
        composeRule.waitForIdle()

        val badges = composeRule.onAllNodesWithText("MCRAW").fetchSemanticsNodes()
        assertEquals("both rows render their badge", 2, badges.size)

        // Composition order: row 0 healthy, row 1 degraded.
        fun rightEdge(node: androidx.compose.ui.semantics.SemanticsNode): Float =
            node.positionInRoot.x + node.size.width
        val healthyRight = rightEdge(badges[0])
        val degradedRight = rightEdge(badges[1])
        assertEquals(
            "the badge must not move when a row degrades (the action must not ride the trailing slot)",
            healthyRight,
            degradedRight,
            1f,
        )

        // The action renders exactly once — from the corner, never from the
        // ignored trailing slot (and never duplicated).
        assertEquals(
            "the degraded action renders once, from the status corner",
            1,
            composeRule.onAllNodesWithText("Re-link").fetchSemanticsNodes().size,
        )
        assertTrue(
            "a degraded row ignores stray trailing content",
            composeRule.onAllNodesWithText("TRAILING").fetchSemanticsNodes().isEmpty(),
        )
    }
}

/** A legacy-style trailing label the old wiring passed on degraded rows. */
private fun trailingLabel(): (@Composable () -> Unit) = {
    Text("TRAILING")
}
