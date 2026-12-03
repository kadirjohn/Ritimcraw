package com.ritim.ritimcraw.ui.timeline

import androidx.compose.ui.semantics.heading
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.timeline.TimelineTracks
import com.ritim.ritimcraw.data.timeline.TrackKind
import com.ritim.ritimcraw.ui.components.Eye
import com.ritim.ritimcraw.ui.components.RitimSheet
import com.ritim.ritimcraw.ui.components.RitimSheetSize
import com.ritim.ritimcraw.ui.components.rememberRitimSheetNav

/**
 * WP 3.1 track header column (docs/TRACKS.md): pinned left of the lanes, laid out
 * EXACTLY like the surface's lane column (ruler spacer, fixed video rows, the audio
 * section sharing [audioScroll] with the lanes, the bottom "+ audio track" row), so the
 * two stay aligned. Swiping this column scrolls the audio section; the lanes follow
 * through the same [ScrollState] (the lane surface keeps its horizontal gestures).
 */
@Composable
internal fun TrackHeaderColumn(
    videoRows: List<TimelineTracks.Row>,
    audioRows: List<TimelineTracks.Row>,
    rulerHeight: Dp,
    laneHeight: Dp,
    audioScroll: ScrollState,
    audioWindow: TimelineTracks.Window,
    canAddAudio: Boolean,
    onAudioViewport: (Int) -> Unit,
    onToggle: (TimelineTracks.Row) -> Unit,
    onOpenMenu: (TimelineTracks.Row) -> Unit,
    onAddAudio: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val listLabel = stringResource(R.string.timeline_audio_tracks_list, audioRows.size)
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(LaneSpacing)) {
        Spacer(Modifier.height(rulerHeight))
        videoRows.forEach { TrackHeaderRow(it, laneHeight, onToggle, onOpenMenu) }
        Box(
            Modifier
                .weight(1f, fill = false)
                .audioSection(laneHeight)
                .onSizeChanged { onAudioViewport(it.height) },
        ) {
            // The accessible "Audio tracks" list: one collection, each row reads its state.
            Column(
                Modifier
                    .verticalScroll(audioScroll)
                    .semantics {
                        contentDescription = listLabel
                        collectionInfo = CollectionInfo(rowCount = audioRows.size, columnCount = 1)
                    },
                verticalArrangement = Arrangement.spacedBy(LaneSpacing),
            ) {
                audioRows.forEach { TrackHeaderRow(it, laneHeight, onToggle, onOpenMenu) }
            }
        }
        Row(
            Modifier.height(AddTrackRowHeight).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onAddAudio, enabled = canAddAudio) {
                Icon(
                    imageVector = com.ritim.ritimcraw.ui.components.Add,
                    contentDescription = stringResource(R.string.timeline_track_add_audio),
                    modifier = Modifier.size(18.dp),
                )
            }
            if (audioWindow.total > TimelineTracks.DEFAULT_AUDIO_TRACKS || audioWindow.scrollable) {
                Text(
                    stringResource(R.string.timeline_track_audio_window, audioWindow.first, audioWindow.last, audioWindow.total),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

/** A row's shown name: the user's name, else "Video 2" for video rows (WP 3.2), else "A2". */
@Composable
internal fun trackLabel(row: TimelineTracks.Row): String {
    val name = (row as? TimelineTracks.Row.Real)?.track?.name
    return when {
        name != null -> name
        row.kind == TrackKind.VIDEO -> stringResource(R.string.timeline_track_video_n, row.ordinal)
        row.kind == TrackKind.TEXT -> stringResource(R.string.timeline_track_titles)
        else -> TimelineTracks.shortLabel(row)
    }
}

/** The audio section's size rule, shared by the header column and the lane column. */
internal fun Modifier.audioSection(laneHeight: Dp): Modifier = this
    .heightIn(max = laneHeight * TimelineTracks.DEFAULT_AUDIO_TRACKS + LaneSpacing * (TimelineTracks.DEFAULT_AUDIO_TRACKS - 1))
    .clipToBounds()

/** The bottom "+ audio track" row's height (also reserved under the lanes). */
internal val AddTrackRowHeight = 48.dp

/** The pinned header column's width. */
internal val TrackHeaderWidth = 104.dp

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TrackHeaderRow(
    row: TimelineTracks.Row,
    laneHeight: Dp,
    onToggle: (TimelineTracks.Row) -> Unit,
    onOpenMenu: (TimelineTracks.Row) -> Unit,
) {
    val track = (row as? TimelineTracks.Row.Real)?.track
    val label = trackLabel(row)
    val isVideo = row.kind != TrackKind.AUDIO // video and title rows: the eye
    val off = if (isVideo) track?.hidden == true else track?.muted == true
    val locked = track?.locked == true
    val solo = track?.solo == true
    val states = buildList {
        add(
            when {
                off && isVideo -> stringResource(R.string.timeline_track_state_hidden)
                off -> stringResource(R.string.timeline_track_state_muted)
                else -> stringResource(R.string.timeline_track_state_on)
            },
        )
        if (solo) add(stringResource(R.string.timeline_track_state_solo))
        if (locked) add(stringResource(R.string.timeline_track_state_locked))
    }.joinToString(", ")
    Row(
        modifier = Modifier
            .width(TrackHeaderWidth)
            .height(laneHeight)
            .alpha(if (row is TimelineTracks.Row.Virtual) 0.6f else 1f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .combinedClickable(
                    role = Role.Button,
                    onClickLabel = stringResource(R.string.timeline_track_options),
                    onLongClickLabel = stringResource(R.string.timeline_track_options),
                    onClick = { onOpenMenu(row) },
                    onLongClick = { onOpenMenu(row) },
                )
                // WP 7.2: a heading, so TalkBack's heading navigation walks the tracks.
                .semantics {
                    stateDescription = states
                    heading()
                }
                .padding(start = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (solo) {
                Text(
                    stringResource(R.string.timeline_track_solo_badge),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (locked) {
                Icon(
                    imageVector = LockGlyph,
                    contentDescription = stringResource(R.string.timeline_track_locked),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(12.dp),
                )
            }
        }
        IconToggleButton(checked = !off, onCheckedChange = { onToggle(row) }) {
            Icon(
                imageVector = when {
                    isVideo && off -> EyeOffGlyph
                    isVideo -> Eye
                    off -> SpeakerOffGlyph
                    else -> SpeakerGlyph
                },
                contentDescription = stringResource(
                    if (isVideo) R.string.timeline_track_visible_cd else R.string.timeline_track_audible_cd,
                    label,
                ),
                tint = if (off) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * The header's long-press menu (RitimSheet Compact): Rename (sub-page), Solo, Lock,
 * Move up/down, Delete. Every action is one recorded timeline edit; the sheet never
 * holds unsaved state except the rename field (dirty-guarded).
 */
@Composable
internal fun TrackMenuSheet(
    label: String,
    currentName: String,
    solo: Boolean,
    locked: Boolean,
    showSolo: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    canDelete: Boolean,
    onRename: (String) -> Unit,
    onSolo: (Boolean) -> Unit,
    onLock: (Boolean) -> Unit,
    onMove: (up: Boolean) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
    /** WP 4.6: audio rows — "Add audio" opens the media panel's Audio filter for this track. */
    onAddAudio: (() -> Unit)? = null,
    /** WP 3.2: video rows — "Add video track" (null = hidden; disabled at the cap). */
    onAddVideoTrack: (() -> Unit)? = null,
    canAddVideoTrack: Boolean = false,
) {
    val nav = rememberRitimSheetNav()
    var name by rememberSaveable { mutableStateOf(currentName) }
    RitimSheet(
        title = stringResource(R.string.timeline_track_menu_title, label),
        onDismiss = onDismiss,
        size = RitimSheetSize.Compact,
        nav = nav,
        dirty = nav.pages.depth > 0 && name != currentName,
        pageTitle = { stringResource(R.string.timeline_track_rename) },
        footerOn = { it == RenamePage },
        footer = {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { name = currentName; nav.reset() }) {
                Text(stringResource(R.string.timeline_track_name_cancel))
            }
            TextButton(onClick = { onRename(name); nav.reset() }) {
                Text(stringResource(R.string.timeline_track_name_save))
            }
        },
    ) { page ->
        when (page) {
            RenamePage -> OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(TimelineTracks.MAX_NAME_LENGTH) },
                label = { Text(stringResource(R.string.timeline_track_name_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(16.dp),
            )
            else -> MenuBody(
                solo, locked, showSolo, canMoveUp, canMoveDown, canDelete,
                onRenamePage = { name = currentName; nav.push(RenamePage) },
                onSolo = onSolo, onLock = onLock, onMove = onMove,
                onDelete = { onDelete(); onDismiss() },
                onAddAudio = onAddAudio?.let { add -> { add(); onDismiss() } },
                onAddVideoTrack = onAddVideoTrack?.let { add -> { add(); onDismiss() } },
                canAddVideoTrack = canAddVideoTrack,
            )
        }
    }
}

private const val RenamePage = "rename"

@Composable
private fun ColumnScope.MenuBody(
    solo: Boolean,
    locked: Boolean,
    showSolo: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    canDelete: Boolean,
    onRenamePage: () -> Unit,
    onSolo: (Boolean) -> Unit,
    onLock: (Boolean) -> Unit,
    onMove: (up: Boolean) -> Unit,
    onDelete: () -> Unit,
    onAddAudio: (() -> Unit)? = null,
    onAddVideoTrack: (() -> Unit)? = null,
    canAddVideoTrack: Boolean = false,
) {
    if (onAddAudio != null) {
        MenuRow(stringResource(R.string.timeline_track_add_audio_clip), enabled = true, onClick = onAddAudio)
    }
    if (onAddVideoTrack != null) {
        MenuRow(stringResource(R.string.timeline_track_add_video), enabled = canAddVideoTrack, onClick = onAddVideoTrack)
    }
    MenuRow(stringResource(R.string.timeline_track_rename), enabled = true, onClick = onRenamePage)
    if (showSolo) SwitchRow(stringResource(R.string.timeline_track_solo), solo, onSolo)
    SwitchRow(stringResource(R.string.timeline_track_lock), locked, onLock)
    if (canMoveUp) MenuRow(stringResource(R.string.timeline_track_move_up), enabled = true) { onMove(true) }
    if (canMoveDown) MenuRow(stringResource(R.string.timeline_track_move_down), enabled = true) { onMove(false) }
    MenuRow(stringResource(R.string.timeline_track_delete), enabled = canDelete, onClick = onDelete)
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun MenuRow(text: String, enabled: Boolean, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 8.dp),
    ) {
        Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun SwitchRow(text: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 24.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            modifier = Modifier.semantics { contentDescription = text },
        )
    }
}

// ---- header glyphs (24-unit stroke vectors, tinted at the call site) ----

private fun glyph(name: String, vararg paths: String): ImageVector = ImageVector.Builder(
    name = name,
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).apply {
    paths.forEach {
        addPath(
            pathData = addPathNodes(it),
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.75f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        )
    }
}.build()

private val EyeOffGlyph = glyph(
    "TrackEyeOff",
    "M2 12s3.5-7 10-7 10 7 10 7-3.5 7-10 7S2 12 2 12z",
    "M3 3l18 18",
)
private val SpeakerGlyph = glyph(
    "TrackSpeaker",
    "M11 5L6 9H2v6h4l5 4V5z",
    "M15.5 8.5a5 5 0 0 1 0 7",
    "M19 5a10 10 0 0 1 0 14",
)
private val SpeakerOffGlyph = glyph(
    "TrackSpeakerOff",
    "M11 5L6 9H2v6h4l5 4V5z",
    "M22 9l-6 6",
    "M16 9l6 6",
)
private val LockGlyph = glyph(
    "TrackLock",
    "M5 11h14v10H5z",
    "M8 11V7a4 4 0 0 1 8 0v4",
)
