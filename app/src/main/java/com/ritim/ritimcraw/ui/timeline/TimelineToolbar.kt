package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.ui.components.ritimSheetTrigger
import com.ritim.ritimcraw.ui.components.RitimSheetTrigger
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalDensity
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
    // WP 4.3/4.6: the audio clip bar's facts (TimelineToolbarModel.State).
    audioClip: Boolean = false,
    linked: Boolean = false,
    audioEditable: Boolean = true,
    canMoveTrack: Boolean = false,
    // WP 5.6: the colour copy / paste tool.
    canColor: Boolean = false,
    // WP 3.2: the opacity / blend tool.
    canComposite: Boolean = false,
    // WP 4.6: the speed / freeze tools.
    canRetime: Boolean = false,
    // WP 7.2: the Settings tool is the settings sheet's opener (focus returns to it).
    settingsTrigger: RitimSheetTrigger? = null,
) {
    val items by remember(selected, hasAudioHalf, hasClips, playhead, audioClip, linked, audioEditable, canMoveTrack, canColor, canComposite, canRetime) {
        derivedStateOf {
            TimelineToolbarModel.items(
                TimelineToolbarModel.State(
                    selected = selected,
                    playheadFrame = playhead(),
                    hasAudioHalf = hasAudioHalf,
                    hasClips = hasClips,
                    canFrame = selected != null && FrameModeMath.canFrame(selected),
                    audioClip = audioClip,
                    linked = linked,
                    audioEditable = audioEditable,
                    canMoveTrack = canMoveTrack,
                    canColor = canColor,
                    canComposite = canComposite,
                    canRetime = canRetime,
                ),
            )
        }
    }
    // WP 7.2: the bar grows by the label line's large-font extra (fontScale > 1)
    // so the icon + label column never clips; at 1.0 it is exactly ToolbarHeight.
    val labelLine = MaterialTheme.typography.labelMedium.lineHeight
    val barHeight = with(LocalDensity.current) {
        ToolbarHeight + (labelLine.toDp() - labelLine.value.dp).coerceAtLeast(0.dp)
    }
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(barHeight),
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
                        trigger = if (item.action == Action.SETTINGS) settingsTrigger else null,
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
    trigger: RitimSheetTrigger? = null,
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
        modifier = (if (trigger != null) Modifier.ritimSheetTrigger(trigger) else Modifier)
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
    Action.LEVEL -> R.string.timeline_audio_level
    Action.PAN -> R.string.timeline_audio_pan
    Action.FADE_IN -> R.string.timeline_audio_fade_in
    Action.FADE_OUT -> R.string.timeline_audio_fade_out
    Action.DETACH -> R.string.timeline_tool_detach
    Action.REPLACE_SOURCE -> R.string.timeline_tool_replace
    Action.MOVE_TRACK -> R.string.timeline_tool_move_track
    Action.COLOR -> R.string.timeline_tool_color
    Action.COMPOSITE -> R.string.timeline_tool_composite
    Action.SPEED -> R.string.timeline_tool_speed
    Action.FREEZE -> R.string.timeline_tool_freeze
    Action.TITLE -> R.string.timeline_tool_title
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
    Action.LEVEL -> R.string.timeline_audio_level
    Action.PAN -> R.string.timeline_audio_pan
    Action.FADE_IN -> R.string.timeline_audio_fade_in
    Action.FADE_OUT -> R.string.timeline_audio_fade_out
    Action.DETACH -> R.string.timeline_audio_detach_desc
    Action.REPLACE_SOURCE -> R.string.timeline_audio_replace_desc
    Action.MOVE_TRACK -> R.string.timeline_audio_move_desc
    Action.COLOR -> R.string.color_copy_title
    Action.COMPOSITE -> R.string.timeline_composite_title
    Action.SPEED -> R.string.timeline_speed_desc
    Action.FREEZE -> R.string.timeline_freeze_desc
    Action.TITLE -> R.string.timeline_title_desc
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
    Action.LEVEL -> rememberVectorPainter(AudioGlyphs.level)
    Action.PAN -> rememberVectorPainter(AudioGlyphs.pan)
    Action.FADE_IN -> rememberVectorPainter(AudioGlyphs.fadeIn)
    Action.FADE_OUT -> rememberVectorPainter(AudioGlyphs.fadeOut)
    Action.DETACH -> rememberVectorPainter(AudioGlyphs.detach)
    Action.REPLACE_SOURCE -> rememberVectorPainter(AudioGlyphs.replace)
    Action.MOVE_TRACK -> rememberVectorPainter(AudioGlyphs.moveTrack)
    Action.COLOR -> painterResource(R.drawable.ic_editor_nav_color)
    Action.COMPOSITE -> painterResource(R.drawable.ic_composite)
    Action.SPEED -> rememberVectorPainter(RetimeGlyphs.speed)
    Action.FREEZE -> rememberVectorPainter(RetimeGlyphs.freeze)
    Action.TITLE -> painterResource(R.drawable.ic_title)
}

/** WP 4.6: the audio clip tools' 24-unit stroke glyphs (icons-core has no audio set). */
private object AudioGlyphs {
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

    /** Speaker + level arc. */
    val level = glyph("level", "M4 9.5h3.5L12 6v12l-4.5-3.5H4z", "M15.5 9a4 4 0 0 1 0 6", "M18 6.5a7.5 7.5 0 0 1 0 11")
    /** Left/right arrows around a centre mark. */
    val pan = glyph("pan", "M3 12h18", "M6 9l-3 3 3 3", "M18 9l3 3-3 3", "M12 8v8")
    /** Rising ramp. */
    val fadeIn = glyph("fadeIn", "M3 19L13 6h8", "M3 19h18")
    /** Falling ramp. */
    val fadeOut = glyph("fadeOut", "M3 6h8l10 13", "M3 19h18")
    /** A link broken in two. */
    val detach = glyph(
        "detach",
        "M10 7l1.5-1.5a3.5 3.5 0 0 1 5 5L15 12",
        "M14 17l-1.5 1.5a3.5 3.5 0 0 1-5-5L9 12",
        "M4 4l3 3", "M17 17l3 3",
    )
    /** Two opposed arrows (swap). */
    val replace = glyph("replace", "M4 8h14", "M15 5l3 3-3 3", "M20 16H6", "M9 13l-3 3 3 3")
    /** Up/down arrows (another track). */
    val moveTrack = glyph("moveTrack", "M8 4v16", "M5 7l3-3 3 3", "M16 20V4", "M13 17l3 3 3-3")
}
