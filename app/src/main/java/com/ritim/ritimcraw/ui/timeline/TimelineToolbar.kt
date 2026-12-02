package com.ritim.ritimcraw.ui.timeline

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.ui.timeline.TimelineToolbarModel.Action

/**
 * TL-M4b: the contextual bottom toolbar — ONE row, 64dp tall, horizontally
 * scrollable (it never overflows a narrow phone), each tool a 24dp icon over
 * a labelMedium word with the ambient Material ripple. WHAT it shows is the
 * pure [TimelineToolbarModel.items]; this file only draws it.
 *
 * Labels are SHORT (a word that fits ~72dp); the full meaning is the button's
 * accessible name ("Trim in" is announced "Trim start to playhead"). A tool
 * the model lists as disabled is drawn dim and ignores taps.
 *
 * RECOMPOSITION: the enabled flags depend on the playhead (split / trim need
 * it inside the clip). The playhead is read through the stable [playhead]
 * provider inside a derivedStateOf, so while playing the toolbar recomposes
 * only when an ENABLED STATE actually flips (the items list compares
 * structurally), never once per frame.
 */
@Composable
internal fun TimelineToolbar(
    selected: TimelineClip?,
    hasAudioHalf: Boolean,
    hasClips: Boolean,
    playhead: () -> Double,
    actions: State<ChromeActions>,
    modifier: Modifier = Modifier,
) {
    val items by remember(selected, hasAudioHalf, hasClips, playhead) {
        derivedStateOf {
            TimelineToolbarModel.items(
                TimelineToolbarModel.State(
                    selected = selected,
                    playheadFrame = playhead(),
                    hasAudioHalf = hasAudioHalf,
                    hasClips = hasClips,
                    canFrame = selected != null && FrameModeMath.canFrame(selected),
                ),
            )
        }
    }
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(ToolbarHeight),
    ) {
        // A short list spreads over the width (the reference's five equal
        // columns); a long one keeps the minimum width and scrolls.
        val itemWidth = (maxWidth / items.size.coerceAtLeast(1)).coerceAtLeast(ToolbarItemMinWidth)
        Row(
            modifier = Modifier
                .fillMaxHeight()
                .horizontalScroll(rememberScrollState()),
        ) {
            items.forEach { item ->
                key(item.action) {
                    ToolbarButton(
                        action = item.action,
                        enabled = item.enabled,
                        width = itemWidth,
                        onClick = { actions.value.onTool(item.action) },
                        // WP 2.3: Add's long press = the last used media type's panel.
                        onLongClick = if (item.action == Action.ADD) {
                            { actions.value.onAddQuick() }
                        } else {
                            null
                        },
                    )
                }
            }
        }
    }
}

/** The toolbar's height (the reference's big icon + label row). */
private val ToolbarHeight = 64.dp

/** The narrowest a tool column gets before the row scrolls. */
private val ToolbarItemMinWidth = 72.dp

/** One tool: icon over a short label; the full name rides the semantics. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ToolbarButton(
    action: Action,
    enabled: Boolean,
    width: Dp,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    val label = stringResource(toolLabelRes(action))
    val longClickLabel = if (onLongClick != null) stringResource(R.string.timeline_add_quick) else null
    val fullName = stringResource(toolDescriptionRes(action))
    val color = if (enabled) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    }
    Column(
        modifier = Modifier
            .width(width)
            .fillMaxHeight()
            .semantics { contentDescription = fullName }
            .combinedClickable(
                enabled = enabled,
                role = Role.Button,
                onLongClickLabel = longClickLabel,
                onLongClick = onLongClick,
                onClick = onClick,
            )
            .padding(horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            painter = toolIcon(action),
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(24.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** The tool's short visible label. */
private fun toolLabelRes(action: Action): Int = when (action) {
    Action.ADD -> R.string.timeline_tool_add
    Action.FIT -> R.string.timeline_tool_fit
    Action.SPLIT -> R.string.timeline_split
    Action.TRIM_START -> R.string.timeline_tool_trim_start
    Action.TRIM_END -> R.string.timeline_tool_trim_end
    Action.DUPLICATE -> R.string.timeline_duplicate
    Action.REMOVE -> R.string.timeline_remove
    Action.AUDIO -> R.string.timeline_audio
    Action.CAPTIONS -> R.string.timeline_captions
    Action.SETTINGS -> R.string.timeline_tool_settings
    Action.FRAME -> R.string.timeline_tool_frame
}

/** The tool's FULL accessible name (what the short label alone does not say). */
private fun toolDescriptionRes(action: Action): Int = when (action) {
    Action.ADD -> R.string.timeline_add
    Action.FIT -> R.string.timeline_zoom_fit
    Action.SPLIT -> R.string.timeline_split_at
    Action.TRIM_START -> R.string.timeline_trim_start_to_playhead
    Action.TRIM_END -> R.string.timeline_trim_end_to_playhead
    Action.DUPLICATE -> R.string.timeline_duplicate
    Action.REMOVE -> R.string.timeline_remove
    Action.AUDIO -> R.string.timeline_audio_settings
    Action.CAPTIONS -> R.string.timeline_captions_edit
    Action.SETTINGS -> R.string.timeline_settings_title
    Action.FRAME -> R.string.timeline_frame_desc
}

@Composable
private fun toolIcon(action: Action): Painter = when (action) {
    Action.ADD -> rememberVectorPainter(Icons.Filled.Add)
    Action.REMOVE -> rememberVectorPainter(Icons.Filled.Delete)
    Action.FIT -> painterResource(R.drawable.ic_timeline_fit)
    Action.SPLIT -> painterResource(R.drawable.ic_split)
    Action.TRIM_START -> painterResource(R.drawable.ic_trim_start)
    Action.TRIM_END -> painterResource(R.drawable.ic_trim_end)
    Action.DUPLICATE -> painterResource(R.drawable.ic_duplicate)
    Action.AUDIO -> painterResource(R.drawable.ic_track_audio)
    Action.CAPTIONS -> painterResource(R.drawable.ic_captions)
    Action.SETTINGS -> rememberVectorPainter(Icons.Filled.Settings)
    Action.FRAME -> painterResource(R.drawable.ic_frame_crop)
}
