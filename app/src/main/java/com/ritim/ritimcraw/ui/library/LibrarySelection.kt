package com.ritim.ritimcraw.ui.library

/**
 * The row the Library composes UNDER its title (owner request
 * 2026-11-28): the toolbar outside selection, the selection bar while
 * rows are checked. The title itself is never part of this decision —
 * it stays composed in both modes (the fix's own rule: the title never
 * disappears, the content never shifts up), so only this slot swaps,
 * and the screen renders it through AnimatedContent keyed on
 * [LibrarySelection.topBarOf] — a pure, JVM-testable swap.
 */
enum class LibraryTopBar { SELECTION_BAR, TOOLBAR }

/**
 * Pure multi-select rules for the Library list (owner finding
 * 2026-11-11 E2): long-press a row to enter selection mode with that row
 * checked, tap rows to toggle them, trash to delete. The composable keeps
 * only a Set&lt;String&gt;; every transition is one of these pure
 * functions, so the selection rules are JVM-testable without Compose.
 *
 * Selection mode is active exactly while the set is non-empty: a
 * long-press on a row toggles it in from an empty set (which starts the
 * mode with that row checked), and the mode exits when the set empties —
 * the last row unchecked, the close button, the dialog's Cancel, or
 * after a delete.
 */
object LibrarySelection {

    /**
     * A row tap while in selection mode (or the long-press that enters
     * it): the row joins the set when absent, leaves it when present.
     * Toggling into an empty set IS "long-press started selection".
     */
    fun toggle(selected: Set<String>, id: String): Set<String> =
        if (id in selected) selected - id else selected + id

    /**
     * Rows that vanished from the list (deleted, or any future removal
     * path) can never stay selected: the selection is intersected with
     * the live ids on every list change, and a fully stale selection
     * exits selection mode by becoming empty.
     */
    fun prune(selected: Set<String>, liveIds: Set<String>): Set<String> =
        selected intersect liveIds

    /**
     * The system back decision (owner finding 2026-11-11 E6): back while
     * rows are selected exits SELECTION mode (clears the set — the screen
     * stays), never the app. The BackHandler is enabled exactly while the
     * set is non-empty, so this rule only ever runs with an active
     * selection; an empty input is still mapped to empty for totality.
     */
    fun onBack(selected: Set<String>): Set<String> = emptySet()

    /**
     * The title-under slot's decision (owner request 2026-11-28: the
     * Library title must not vanish when selection mode enters — the
     * videos must not shift up): the toolbar while no row is checked,
     * the selection bar while the set is non-empty. Pure, so the
     * composition's top-bar swap is a JVM-testable table exactly like
     * the toggle/prune/onBack rules above; the screen keys AnimatedContent
     * on this value, and both rows render at the SAME geometry (the
     * toolbar's own 16/8 x 4/8 + 48dp minimum — see LibraryToolbar), so
     * the swap animates content, never the list's own position.
     */
    fun topBarOf(selected: Set<String>): LibraryTopBar =
        if (selected.isEmpty()) LibraryTopBar.TOOLBAR else LibraryTopBar.SELECTION_BAR
}
