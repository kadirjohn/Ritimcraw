@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.ritim.ritimcraw.ui.timeline

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.LutInfo
import com.ritim.ritimcraw.data.timeline.ProjectGradeBypass
import com.ritim.ritimcraw.ui.editor.EditorCategories
import com.ritim.ritimcraw.ui.editor.LocalSliderResetActions
import com.ritim.ritimcraw.ui.editor.SliderResetActions
import com.ritim.ritimcraw.ui.editor.grade.ColorPanel
import com.ritim.ritimcraw.ui.editor.grade.ColorSubTabRow
import com.ritim.ritimcraw.ui.editor.grade.DetailPanel
import com.ritim.ritimcraw.ui.editor.grade.GradeEditorCapabilities
import com.ritim.ritimcraw.ui.editor.grade.GradeEditorState
import com.ritim.ritimcraw.ui.editor.grade.LightPanel

/**
 * WP 5.5 — the timeline's `Edit | Light` modes (docs/LIGHT_MODE.md). Edit is
 * the timeline as it was; Light keeps the preview and puts the library clip
 * editor's grade panels (WP 5.4 components, unchanged) under or beside it.
 */
internal enum class TimelineMode { EDIT, LIGHT }

/** The pure Light-mode rules (JVM-tested in LightModeModelTest). */
internal object LightModeModel {

    /** Where the Light panel goes. */
    enum class Layout {
        /** Phone portrait: preview on top, the fixed panel below. */
        STACKED,

        /** Tablet / wide or a tall-enough landscape: the panel beside the preview. */
        SIDE,

        /** Short landscape: the panel takes the whole screen. */
        FULL,
    }

    /** [needsPreview]: the Frame tab works ON the preview, so a short landscape keeps it (side panel). */
    fun layout(widthDp: Float, heightDp: Float, needsPreview: Boolean = false): Layout = when {
        widthDp >= WIDE_DP -> Layout.SIDE
        widthDp > heightDp && heightDp < SHORT_LANDSCAPE_DP -> if (needsPreview) Layout.SIDE else Layout.FULL
        widthDp > heightDp -> Layout.SIDE
        else -> Layout.STACKED
    }

    /** Whose colour the panel edits. */
    enum class Scope { CLIP, PROJECT }

    /** The scope actually edited: CLIP only while a clip that carries a grade snapshot is selected. */
    fun effectiveScope(requested: Scope, clipGradeable: Boolean): Scope =
        if (requested == Scope.CLIP && clipGradeable) Scope.CLIP else Scope.PROJECT

    /**
     * The main tabs. Clip scope: Light / Color / Detail / Frame (Frame = the clip transform, WP 3.4).
     * Project scope ([GradeEditorCapabilities.forProject]): no Frame tab, and no flat develop
     * sliders (`flatGrade = false`) — so only Color, on its Nodes body.
     */
    fun tabs(caps: GradeEditorCapabilities): List<Int> =
        if (caps.flatGrade) caps.visibleTabs else caps.visibleTabs.filter { it == EditorCategories.COLOR }

    /** The Color sub-tabs: the library's list, or Nodes + Film (WP 6.6) when flat sliders do not apply. */
    fun colorSubTabs(caps: GradeEditorCapabilities): List<Int> =
        if (caps.flatGrade) caps.visibleColorSubTabs else listOf(EditorCategories.COLOR_NODES, EditorCategories.COLOR_FILM)

    fun sanitize(value: Int, allowed: List<Int>): Int = if (value in allowed) value else allowed.first()

    private const val WIDE_DP = 840f
    private const val SHORT_LANDSCAPE_DP = 480f
}

/** The top bar's `Edit | Light` selector. */
@Composable
internal fun TimelineModeSwitch(
    mode: TimelineMode,
    onMode: (TimelineMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val a11y = stringResource(R.string.timeline_mode_switch)
    SingleChoiceSegmentedButtonRow(modifier = modifier.semantics { contentDescription = a11y }) {
        TimelineMode.entries.forEachIndexed { index, m ->
            SegmentedButton(
                shape = SegmentedButtonDefaults.itemShape(index = index, count = TimelineMode.entries.size),
                selected = m == mode,
                onClick = { onMode(m) },
                modifier = Modifier.heightIn(min = 40.dp),
                icon = {},
                label = {
                    Text(
                        stringResource(if (m == TimelineMode.EDIT) R.string.timeline_mode_edit else R.string.timeline_mode_light),
                        maxLines = 1,
                    )
                },
            )
        }
    }
}

/**
 * The Light panel: scope selector + target / node indicator, the bypass switches
 * (preview only), the Library badge and refresh, then ONE tab row and the
 * selected tab's body (the 5.4 components as they are). Only the body scrolls.
 */
@Composable
internal fun LightModePanel(
    state: GradeEditorState,
    scope: LightModeModel.Scope,
    clipScopeAvailable: Boolean,
    onScope: (LightModeModel.Scope) -> Unit,
    targetLabel: String,
    tab: Int,
    onTab: (Int) -> Unit,
    colorSubTab: Int,
    onColorSubTab: (Int) -> Unit,
    bypass: ProjectGradeBypass,
    bypassEnabled: Boolean,
    onBypass: (ProjectGradeBypass) -> Unit,
    readOnly: Boolean,
    libraryDiffers: Boolean,
    onRefreshFromLibrary: (() -> Unit)?,
    lutEntries: List<LutInfo>,
    onLibraryOnly: () -> Unit,
    sliderResetActions: SliderResetActions,
    frameBody: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    /** WP 5.6: opens the colour copy / paste sheet (null = hidden). */
    onColorMenu: (() -> Unit)? = null,
    /** WP 6.6: the Film sub-tab's packs, card frame source and D5 hint. */
    filmShelf: com.ritim.ritimcraw.ui.editor.grade.FilmPackShelf? = null,
    filmCards: com.ritim.ritimcraw.ui.editor.grade.FilmCardSource? = null,
    filmHint: String? = null,
    /** WP 6.5: imported DCP camera profiles + clip camera model for per-clip selection. */
    cameraProfileEntries: List<com.ritim.ritimcraw.data.CameraProfileInfo> = emptyList(),
    clipCameraModel: String? = null,
    /** WP 11.3 (c): opens the one-shot ML preview sheet (null = no chip). */
    onMlPreview: (() -> Unit)? = null,
) {
    val caps = state.capabilities
    val tabs = LightModeModel.tabs(caps)
    val shownTab = LightModeModel.sanitize(tab, tabs)
    val subTabs = LightModeModel.colorSubTabs(caps)
    val shownSubTab = LightModeModel.sanitize(colorSubTab, subTabs)
    var cameraProfileSheetOpen by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val cameraProfileTrigger = com.ritim.ritimcraw.ui.components.rememberRitimSheetTrigger()
    Column(modifier = modifier) {
        // ---- header: scope + target + node indicator ----
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val scopes = LightModeModel.Scope.entries
            // WP 7.2: grows with a large font instead of clipping "Project".
            SingleChoiceSegmentedButtonRow(modifier = Modifier.widthIn(min = 180.dp)) {
                scopes.forEachIndexed { index, s ->
                    SegmentedButton(
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = scopes.size),
                        selected = s == scope,
                        enabled = s == LightModeModel.Scope.PROJECT || clipScopeAvailable,
                        onClick = { onScope(s) },
                        modifier = Modifier.heightIn(min = 40.dp),
                        icon = {},
                        label = {
                            Text(
                                stringResource(
                                    if (s == LightModeModel.Scope.CLIP) R.string.light_scope_clip else R.string.light_scope_project,
                                ),
                                maxLines = 1,
                            )
                        },
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    targetLabel,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val nodeText = if (state.selectedNode in state.nodes.indices) {
                    stringResource(R.string.light_node_indicator, state.selectedNode + 1, state.nodes.size)
                } else {
                    stringResource(R.string.light_node_output)
                }
                Text(
                    nodeText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            if (onColorMenu != null) {
                androidx.compose.material3.IconButton(onClick = onColorMenu) {
                    androidx.compose.material3.Icon(
                        androidx.compose.ui.res.painterResource(R.drawable.ic_editor_nav_color),
                        contentDescription = stringResource(R.string.color_copy_title),
                    )
                }
            }
        }
        // ---- bypass (preview only) + Library badge / refresh ----
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = !bypass.clips,
                enabled = bypassEnabled,
                onClick = { onBypass(bypass.copy(clips = !bypass.clips)) },
                label = { Text(stringResource(R.string.light_bypass_clips), maxLines = 1) },
            )
            FilterChip(
                selected = !bypass.project,
                enabled = bypassEnabled,
                onClick = { onBypass(bypass.copy(project = !bypass.project)) },
                label = { Text(stringResource(R.string.light_bypass_project), maxLines = 1) },
            )
            if (onMlPreview != null) {
                FilterChip(
                    selected = false,
                    onClick = onMlPreview,
                    label = { Text(stringResource(R.string.ml_preview), maxLines = 1) },
                )
            }
        }
        if (scope == LightModeModel.Scope.CLIP && (libraryDiffers || readOnly)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(if (readOnly) R.string.light_read_only else R.string.light_library_differs),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                )
                if (onRefreshFromLibrary != null) {
                    TextButton(onClick = onRefreshFromLibrary) {
                        Text(stringResource(R.string.light_library_refresh), maxLines = 1)
                    }
                }
            }
        }
        // ---- ONE tab row (+ the Color sub-tab row when it has a choice) ----
        if (tabs.size > 1) {
            PrimaryTabRow(selectedTabIndex = tabs.indexOf(shownTab)) {
                tabs.forEach { t ->
                    Tab(
                        selected = t == shownTab,
                        onClick = { onTab(t) },
                        text = { Text(stringResource(tabLabel(t)), maxLines = 1) },
                    )
                }
            }
        }
        if (shownTab == EditorCategories.COLOR && subTabs.size > 1) {
            ColorSubTabRow(subTab = shownSubTab, showColorTools = caps.colorTools, onSubTabChange = onColorSubTab, visible = subTabs)
        }
        CompositionLocalProvider(LocalSliderResetActions provides sliderResetActions) {
            // Keyed per scope + tab: each body keeps its own scroll position.
            key(scope, shownTab, shownSubTab) {
                val bodyModifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                when (shownTab) {
                    EditorCategories.FRAME -> Column(bodyModifier) { frameBody() }
                    else -> Column(bodyModifier) {
                        when (shownTab) {
                            EditorCategories.LIGHT -> {
                                if (scope == LightModeModel.Scope.CLIP && caps.rawStageToggles) {
                                    com.ritim.ritimcraw.ui.editor.CameraProfileRow(
                                        selected = state.grade.inputProfile,
                                        profiles = cameraProfileEntries,
                                        onClick = { cameraProfileSheetOpen = true },
                                        trigger = cameraProfileTrigger,
                                    )
                                }
                                LightPanel(state = state)
                            }
                            EditorCategories.DETAIL -> DetailPanel(state = state)
                            else -> ColorPanel(
                                state = state,
                                subTab = shownSubTab,
                                lutEntries = lutEntries,
                                // LUT import / management and the .cube export stay in the
                                // Library clip editor (docs/LIGHT_MODE.md): say so instead of
                                // a dead button.
                                onImportLut = onLibraryOnly,
                                onRemoveLut = { onLibraryOnly() },
                                onEditLut = { onLibraryOnly() },
                                onCubeExport = onLibraryOnly,
                                filmShelf = filmShelf,
                                filmCards = filmCards,
                                filmHint = filmHint,
                            )
                        }
                    }
                }
            }
        }
        if (cameraProfileSheetOpen && scope == LightModeModel.Scope.CLIP && caps.rawStageToggles) {
            com.ritim.ritimcraw.ui.editor.CameraProfileSheet(
                profiles = cameraProfileEntries,
                selected = state.grade.inputProfile,
                clipCameraModel = clipCameraModel,
                importError = null,
                onSelect = { spec -> state.commitGrade(state.grade.copy(inputProfile = spec)) },
                onImport = onLibraryOnly,
                onDelete = { onLibraryOnly() },
                onDismiss = { cameraProfileSheetOpen = false },
                trigger = cameraProfileTrigger,
            )
        }
    }
}

private fun tabLabel(tab: Int): Int = when (tab) {
    EditorCategories.LIGHT -> R.string.editor_tab_light
    EditorCategories.COLOR -> R.string.editor_tab_color
    EditorCategories.DETAIL -> R.string.editor_tab_detail
    else -> R.string.editor_tab_frame
}
