package com.ritim.ritimcraw.ui.components

/**
 * The PURE half of the shared Ritimcraw sheet shell (WP 2.1, see
 * [RitimSheet]). Everything the shell DECIDES lives here as plain Kotlin so
 * the rules are JVM-tested without Compose:
 *
 *  - [RitimSheetPages]   — the multi-page stack (push / pop / system back);
 *  - [RitimSheetDismiss] — the dirty-close decision table (which close
 *    gesture dismisses, which asks "discard changes?", which pops a page);
 *  - [RitimSheetLayout]  — the size modes ([RitimSheetSize]) turned into
 *    height/width bounds for a given window.
 *
 * The Compose layer only reads these answers and draws them.
 */

/**
 * The sheet's height mode.
 *
 *  - [Compact] — as tall as the content needs (settings lists, pickers);
 *  - [Tall]    — about 85% of the window (forms with a scrolling body and
 *    a pinned action bar);
 *  - [Full]    — the whole window below the status bar.
 */
enum class RitimSheetSize { Compact, Tall, Full }

/**
 * The page stack of one sheet. The ROOT page is implicit and has no key:
 * an empty stack means "the root page". Sub-pages are identified by short
 * stable string keys (so the stack survives configuration change through
 * `rememberSaveable` as a plain `List<String>`).
 *
 * Immutable: every operation returns the next stack.
 */
data class RitimSheetPages(val keys: List<String> = emptyList()) {

    /** The page being shown: a sub-page key, or null for the root page. */
    val current: String? get() = keys.lastOrNull()

    /** 0 on the root page, 1 on a first sub-page, and so on. */
    val depth: Int get() = keys.size

    /** True when a back step has somewhere to go (a sub-page is showing). */
    val canPop: Boolean get() = keys.isNotEmpty()

    /**
     * Opens [key] on top of the current page. Pushing the page that is
     * ALREADY on top is a no-op (a double tap on a row must not stack the
     * same page twice); a blank key is refused (no-op) because blank is the
     * root's non-key.
     */
    fun push(key: String): RitimSheetPages =
        if (key.isBlank() || key == current) this else RitimSheetPages(keys + key)

    /** One step back; popping the root is a no-op (the caller closes the sheet instead). */
    fun pop(): RitimSheetPages =
        if (keys.isEmpty()) this else RitimSheetPages(keys.dropLast(1))

    /** Back to the root page (what a settings choice does after it applies). */
    fun reset(): RitimSheetPages = if (keys.isEmpty()) this else RitimSheetPages()

    /**
     * Pops until [key] is on top; a key that is not in the stack leaves the
     * stack untouched (never an accidental jump to the root).
     */
    fun popTo(key: String): RitimSheetPages {
        val at = keys.lastIndexOf(key)
        return if (at < 0) this else RitimSheetPages(keys.subList(0, at + 1).toList())
    }
}

/** Which close gesture reached the shell. */
enum class RitimSheetDismissSource {
    /** A tap on the dimmed area outside the sheet. */
    SCRIM,

    /** A swipe down on the sheet. */
    DRAG,

    /** The system back button / back gesture. */
    BACK,

    /** The visible close (X) button in the header. */
    CLOSE_BUTTON,

    /** The visible back arrow in the header (only shown on a sub-page). */
    BACK_BUTTON,
}

/** What the shell does about one close request. */
enum class RitimSheetDismissDecision {
    /** Close the sheet now. */
    DISMISS,

    /** Ask "discard changes?" first; the sheet stays open until the answer. */
    CONFIRM_DISCARD,

    /** Go one page up; the sheet stays open. */
    POP_PAGE,

    /** Ignore the request (a blocking operation is running). */
    BLOCK,
}

/**
 * The dirty-close decision table (owner rule: a form with unsaved
 * changes never closes on a stray scrim tap or swipe).
 *
 * | source        | sub-page open       | root page, clean | root page, dirty |
 * |---------------|---------------------|------------------|------------------|
 * | BACK          | POP_PAGE            | DISMISS          | CONFIRM_DISCARD  |
 * | BACK_BUTTON   | POP_PAGE            | (not shown)      | (not shown)      |
 * | CLOSE_BUTTON  | like root           | DISMISS          | CONFIRM_DISCARD  |
 * | SCRIM / DRAG  | like root           | DISMISS          | CONFIRM_DISCARD  |
 *
 * Reading the table:
 *  - back (system or header arrow) on a sub-page is ALWAYS a page pop —
 *    the dirty flag guards leaving the SHEET, not stepping between its
 *    pages (the sub-page's work belongs to the parent form);
 *  - every other close gesture asks the same question whether a sub-page
 *    is open or not: clean closes, dirty confirms;
 *  - while [dismissEnabled] is false (an import/save is running) every
 *    request is [RitimSheetDismissDecision.BLOCK]ed — except a back step on
 *    a sub-page, which only moves inside the sheet.
 *
 * [BACK_BUTTON] at the root page cannot happen (the arrow is only drawn
 * on a sub-page); if it is ever sent there it behaves as a close button.
 */
object RitimSheetDismiss {
    fun decide(
        source: RitimSheetDismissSource,
        dirty: Boolean,
        depth: Int,
        dismissEnabled: Boolean = true,
    ): RitimSheetDismissDecision {
        val onSubPage = depth > 0
        val stepsBack = source == RitimSheetDismissSource.BACK ||
            source == RitimSheetDismissSource.BACK_BUTTON
        if (stepsBack && onSubPage) return RitimSheetDismissDecision.POP_PAGE
        if (!dismissEnabled) return RitimSheetDismissDecision.BLOCK
        return if (dirty) RitimSheetDismissDecision.CONFIRM_DISCARD else RitimSheetDismissDecision.DISMISS
    }
}

/**
 * The size bounds the shell applies, in dp. [minHeightDp] is a FLOOR the
 * content is stretched to (0 = wrap the content); [maxHeightDp] is the
 * ceiling (the window itself bounds a Compact sheet); [maxWidthDp] caps
 * the sheet on tablets and in landscape (M3's own 640dp).
 */
data class RitimSheetBounds(
    val minHeightDp: Float,
    val maxHeightDp: Float,
    val maxWidthDp: Float,
)

object RitimSheetLayout {

    /** The Tall mode's share of the window height. */
    const val TALL_FRACTION = 0.85f

    /**
     * Windows shorter than this (dp) are "short" (a phone in landscape,
     * a split-screen pane): Tall has no room to be a partial sheet there
     * and becomes Full, so the form keeps every row it can.
     */
    const val SHORT_WINDOW_DP = 480f

    /** The sheet's width cap (dp): Material 3's own bottom-sheet max width. */
    const val MAX_WIDTH_DP = 640f

    /**
     * The size actually used: [RitimSheetSize.Tall] escalates to
     * [RitimSheetSize.Full] on a short window; Compact and Full never
     * change (a Compact list that is taller than the window scrolls
     * inside the shell like any other body).
     */
    fun effectiveSize(requested: RitimSheetSize, windowHeightDp: Float): RitimSheetSize =
        if (requested == RitimSheetSize.Tall && windowHeightDp in 0f..SHORT_WINDOW_DP) {
            RitimSheetSize.Full
        } else {
            requested
        }

    /**
     * Bounds for [requested] in a [windowHeightDp] tall window. Degenerate
     * (non-positive or NaN) heights yield a wrap-content sheet with no
     * floor: the shell never invents a size from nothing.
     */
    fun bounds(requested: RitimSheetSize, windowHeightDp: Float): RitimSheetBounds {
        if (!(windowHeightDp > 0f)) {
            return RitimSheetBounds(0f, Float.POSITIVE_INFINITY, MAX_WIDTH_DP)
        }
        return when (effectiveSize(requested, windowHeightDp)) {
            RitimSheetSize.Compact ->
                RitimSheetBounds(0f, windowHeightDp, MAX_WIDTH_DP)
            RitimSheetSize.Tall -> {
                val h = windowHeightDp * TALL_FRACTION
                RitimSheetBounds(h, h, MAX_WIDTH_DP)
            }
            RitimSheetSize.Full ->
                RitimSheetBounds(windowHeightDp, windowHeightDp, MAX_WIDTH_DP)
        }
    }
}
