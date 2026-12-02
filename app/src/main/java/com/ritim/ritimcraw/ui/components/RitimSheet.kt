package com.ritim.ritimcraw.ui.components

import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import kotlinx.coroutines.launch

/**
 * The page stack a [RitimSheet] shows, as a state holder callers can drive
 * ([push] a sub-page from a row tap, [reset] after a choice applied). The
 * stack itself is the pure [RitimSheetPages]; this class only makes it
 * Compose state and saves it as a plain `List<String>` (so the open
 * sub-page survives rotation).
 */
@Stable
class RitimSheetNav internal constructor(initial: RitimSheetPages) {

    /** The current stack (read it to observe changes). */
    var pages: RitimSheetPages by mutableStateOf(initial)
        private set

    /** The sub-page key on top, or null on the root page. */
    val current: String? get() = pages.current

    /** 0 on the root page. */
    val depth: Int get() = pages.depth

    /** Opens [key] as a sub-page (pushing the page already on top is a no-op). */
    fun push(key: String) {
        pages = pages.push(key)
    }

    /** One page up; returns false (and does nothing) on the root page. */
    fun pop(): Boolean {
        if (!pages.canPop) return false
        pages = pages.pop()
        return true
    }

    /** Back to the root page. */
    fun reset() {
        pages = pages.reset()
    }

    /** Pops until [key] is on top (an unknown key changes nothing). */
    fun popTo(key: String) {
        pages = pages.popTo(key)
    }

    companion object {
        val Saver: Saver<RitimSheetNav, Any> = listSaver<RitimSheetNav, String>(
            save = { it.pages.keys },
            restore = { RitimSheetNav(RitimSheetPages(it)) },
        )
    }
}

/** A saved [RitimSheetNav] starting on the root page. */
@Composable
fun rememberRitimSheetNav(): RitimSheetNav =
    rememberSaveable(saver = RitimSheetNav.Saver) { RitimSheetNav(RitimSheetPages()) }

/**
 * Focus-return handle: the element that OPENED a sheet gets input focus
 * back when the sheet leaves the screen. Create it where the sheet is
 * shown, tag the opener with [ritimSheetTrigger], hand the same object to
 * [RitimSheet]. Best effort by design: the request is dropped silently when
 * the opener is no longer composed.
 */
@Stable
class RitimSheetTrigger {
    internal val requester = FocusRequester()

    /** Moves focus to the tagged opener; a missing/detached opener is ignored. */
    fun returnFocus() {
        try {
            requester.requestFocus()
        } catch (e: IllegalStateException) {
            // The opener left the composition (a screen change closed it): nothing to focus.
        }
    }
}

@Composable
fun rememberRitimSheetTrigger(): RitimSheetTrigger = remember { RitimSheetTrigger() }

/** Tags the element that opens a sheet so [RitimSheet] can return focus to it. */
fun Modifier.ritimSheetTrigger(trigger: RitimSheetTrigger): Modifier =
    this.focusRequester(trigger.requester).focusable()

/**
 * The shared Ritimcraw sheet shell (WP 2.1): ONE bottom sheet for every
 * picker and form (owner rule: pickers/forms open from the bottom like the
 * export sheet; only short confirms stay `AlertDialog`s). It sits on the
 * Material 3 [ModalBottomSheet] with the stock surface, shape and scrim —
 * the same look as the library's export sheet — and adds:
 *
 *  - a title row with a VISIBLE close (X) button, and a back arrow while a
 *    sub-page is open (the drag handle alone is never the only way out);
 *  - a page stack ([nav]): sub-pages slide in inside the same sheet, system
 *    back / the arrow return to the page above, only the root page closes;
 *  - a pinned action bar ([footer]) under the scrolling body;
 *  - one owner for the window insets: the shell applies the keyboard (IME)
 *    padding and the side insets; the stock sheet applies the status/
 *    navigation bars. Content inside MUST NOT add its own `imePadding()` /
 *    `navigationBarsPadding()` (that is the double inset this shell exists
 *    to prevent);
 *  - the dirty-close guard: while [dirty] is true a swipe, scrim tap, back
 *    press or the X asks "Discard changes?" instead of closing (the table
 *    lives in [RitimSheetDismiss]); a clean sheet closes straight away;
 *  - focus return to [trigger] when the sheet is gone;
 *  - size modes ([RitimSheetSize]) and a 640dp width cap.
 *
 * The decisions (page stack, close table, sizes) are the pure classes in
 * RitimSheetState.kt; this composable only draws them.
 *
 * @param title the root page's title (also the screen-reader pane title).
 * @param onDismiss the sheet is closed (every path: X, back, scrim, swipe,
 *   a confirmed discard). Nothing is committed here — commit in your own
 *   footer button, THEN call whatever hides the sheet.
 * @param size height mode.
 * @param dirty true while the sheet holds unsaved edits.
 * @param dismissEnabled false blocks closing (a save/import is running).
 * @param nav the page stack; pass your own to push/pop from the content.
 * @param pageTitle title of a sub-page by its key (the root uses [title]).
 * @param trigger the opener to return focus to.
 * @param footer the pinned action bar for a page (null = no bar).
 * @param footerOn whether the bar shows on a given page (null = root).
 * @param content the page body; [page] is the sub-page key or null for the
 *   root. It scrolls inside the shell — do not add your own vertical scroll.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RitimSheet(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    size: RitimSheetSize = RitimSheetSize.Compact,
    dirty: Boolean = false,
    dismissEnabled: Boolean = true,
    nav: RitimSheetNav = rememberRitimSheetNav(),
    pageTitle: @Composable (String) -> String = { title },
    trigger: RitimSheetTrigger? = null,
    footer: (@Composable RowScope.(page: String?) -> Unit)? = null,
    footerOn: (page: String?) -> Boolean = { true },
    content: @Composable ColumnScope.(page: String?) -> Unit,
) {
    val dirtyNow by rememberUpdatedState(dirty)
    val enabledNow by rememberUpdatedState(dismissEnabled)
    val onDismissNow by rememberUpdatedState(onDismiss)
    val pages = nav.pages
    val depthNow by rememberUpdatedState(pages.depth)
    var confirmDiscard by rememberSaveable { mutableStateOf(false) }
    // True once a close is under way: the veto below lets that hide through.
    var closing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // M3 asks this before ANY move to Hidden — a swipe settling there and a
    // scrim tap both go through it — so one veto covers both. It must stay
    // ONE stable lambda: the sheet state is saved against it.
    val confirmValueChange: (SheetValue) -> Boolean = remember {
        { target ->
            if (target != SheetValue.Hidden || closing) {
                true
            } else {
                when (
                    RitimSheetDismiss.decide(
                        RitimSheetDismissSource.DRAG,
                        dirtyNow,
                        depthNow,
                        enabledNow,
                    )
                ) {
                    RitimSheetDismissDecision.DISMISS -> true
                    RitimSheetDismissDecision.CONFIRM_DISCARD -> {
                        confirmDiscard = true
                        false
                    }
                    else -> false
                }
            }
        }
    }
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = confirmValueChange,
    )

    val finish: () -> Unit = {
        if (!closing) {
            closing = true
            scope.launch { sheetState.hide() }.invokeOnCompletion { onDismissNow() }
        }
    }
    val handle: (RitimSheetDismissSource) -> Unit = { source ->
        when (RitimSheetDismiss.decide(source, dirtyNow, nav.depth, enabledNow)) {
            RitimSheetDismissDecision.DISMISS -> finish()
            RitimSheetDismissDecision.CONFIRM_DISCARD -> confirmDiscard = true
            RitimSheetDismissDecision.POP_PAGE -> nav.pop()
            RitimSheetDismissDecision.BLOCK -> Unit
        }
    }

    // Focus goes back to the opener however the sheet left (X, back,
    // swipe, a footer button that hid it, a confirmed discard).
    if (trigger != null) {
        DisposableEffect(trigger) {
            onDispose { trigger.returnFocus() }
        }
    }

    val windowHeightDp = LocalConfiguration.current.screenHeightDp.toFloat()
    val bounds = RitimSheetLayout.bounds(size, windowHeightDp)
    val fillsHeight = bounds.minHeightDp > 0f

    ModalBottomSheet(
        onDismissRequest = {
            // The sheet is already hidden when M3 reports this. A clean sheet
            // (or a finish() we started) is simply done; a dirty one that
            // slipped past the veto comes back and asks.
            if (closing) {
                onDismissNow()
            } else {
                when (
                    RitimSheetDismiss.decide(
                        RitimSheetDismissSource.SCRIM,
                        dirtyNow,
                        depthNow,
                        enabledNow,
                    )
                ) {
                    RitimSheetDismissDecision.DISMISS -> onDismissNow()
                    RitimSheetDismissDecision.CONFIRM_DISCARD -> {
                        confirmDiscard = true
                        scope.launch { sheetState.show() }
                    }
                    else -> scope.launch { sheetState.show() }
                }
            }
        },
        modifier = modifier,
        sheetState = sheetState,
        sheetMaxWidth = bounds.maxWidthDp.dp,
        // Back is owned by the handler below (page pop first, then the guarded close).
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = false),
    ) {
        BackHandler { handle(RitimSheetDismissSource.BACK) }
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(
                    min = bounds.minHeightDp.dp,
                    max = if (bounds.maxHeightDp.isFinite()) bounds.maxHeightDp.dp else Dp.Unspecified,
                )
                // The shell is the single owner of keyboard + side insets.
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .imePadding(),
        ) {
            val current = pages.current
            RitimSheetHeader(
                title = if (current == null) title else pageTitle(current),
                showBack = pages.canPop,
                onBack = { handle(RitimSheetDismissSource.BACK_BUTTON) },
                onClose = { handle(RitimSheetDismissSource.CLOSE_BUTTON) },
            )
            HorizontalDivider()
            Box(Modifier.weight(1f, fill = fillsHeight)) {
                AnimatedContent(
                    targetState = pages,
                    transitionSpec = {
                        if (targetState.depth >= initialState.depth) {
                            (slideInHorizontally(tween(PAGE_ANIM_MS)) { it / 3 } + fadeIn(tween(PAGE_ANIM_MS))) togetherWith
                                (slideOutHorizontally(tween(PAGE_ANIM_MS)) { -it / 3 } + fadeOut(tween(PAGE_ANIM_MS)))
                        } else {
                            (slideInHorizontally(tween(PAGE_ANIM_MS)) { -it / 3 } + fadeIn(tween(PAGE_ANIM_MS))) togetherWith
                                (slideOutHorizontally(tween(PAGE_ANIM_MS)) { it / 3 } + fadeOut(tween(PAGE_ANIM_MS)))
                        }
                    },
                    label = "ritim-sheet-page",
                ) { page ->
                    val key = page.current
                    val paneName = if (key == null) title else pageTitle(key)
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .semantics { paneTitle = paneName }
                            .verticalScroll(rememberScrollState()),
                    ) {
                        this.content(key)
                    }
                }
            }
            if (footer != null && footerOn(current)) {
                HorizontalDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    footer(current)
                }
            }
        }
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text(stringResource(R.string.ritim_sheet_discard_title)) },
            text = { Text(stringResource(R.string.ritim_sheet_discard_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDiscard = false
                        finish()
                    },
                ) {
                    Text(stringResource(R.string.ritim_sheet_discard_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = false }) {
                    Text(stringResource(R.string.ritim_sheet_discard_keep))
                }
            },
        )
    }
}

/** The title row: [back arrow on a sub-page] + title heading + the close (X) button. */
@Composable
private fun RitimSheetHeader(
    title: String,
    showBack: Boolean,
    onBack: () -> Unit,
    onClose: () -> Unit,
) {
    // WP 7.2: with TalkBack on, the sheet (and each sub-page) opens with focus
    // on its title heading, not wherever the reader last was behind the scrim.
    val headingFocus = remember { FocusRequester() }
    val context = LocalContext.current
    LaunchedEffect(title) {
        val am = context.getSystemService(AccessibilityManager::class.java)
        if (am?.isTouchExplorationEnabled == true) {
            try {
                headingFocus.requestFocus()
            } catch (e: IllegalStateException) {
                // Not attached yet (sheet still animating in): best effort.
            }
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(start = if (showBack) 4.dp else 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showBack) {
            IconButton(onClick = onBack) {
                Icon(
                    painterResource(R.drawable.ic_arrow_back),
                    contentDescription = stringResource(R.string.ritim_sheet_back),
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            // WP 7.2: room for a large font scale before the ellipsis.
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = if (showBack) 4.dp else 0.dp)
                .focusRequester(headingFocus)
                .focusable()
                .semantics { heading() },
        )
        IconButton(onClick = onClose) {
            Icon(
                painterResource(R.drawable.ic_close),
                contentDescription = stringResource(R.string.ritim_sheet_close),
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

private const val PAGE_ANIM_MS = 220
