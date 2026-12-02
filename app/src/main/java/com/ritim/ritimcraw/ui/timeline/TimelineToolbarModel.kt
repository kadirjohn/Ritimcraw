package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineOps.TrimEdge

/**
 * TL-M4b: the contextual bottom toolbar's CONTENT as a pure function of the
 * selection (JVM-testable headless; the composable is TimelineToolbar). No
 * Android imports.
 *
 * Nothing selected -> the project-level tools; a clip selected -> the clip
 * tools, each ENABLED only when the model would accept it at the playhead
 * (the same rules the old operation row used, plus trim-to-playhead).
 *
 * EXTENSION POINT: the speed / rotate / flip / reverse / hold tools of the
 * later milestones add an [Action] entry and a line in [items]; a tool that
 * does not exist yet is never listed — a dead or disabled placeholder button
 * is a lie.
 *
 * CAPTIONS: the caption sheet edits ONE clip's cue list (the sheet's own
 * contract), so — exactly as before this milestone — it is a CLIP tool and is
 * offered only with a selection.
 */
object TimelineToolbarModel {

    /** The tools the bar can show; the composable maps each to icon + labels. */
    enum class Action {
        ADD, FIT,
        SPLIT, TRIM_START, TRIM_END, DUPLICATE, REMOVE, AUDIO, CAPTIONS,
        /** TL-P1: the project settings sheet (resolution / fps / orientation). */
        SETTINGS,
        /** WP 3.4: Frame mode (pan / zoom / rotate the selected picture clip). */
        FRAME,
    }

    /** One toolbar slot: what it does and whether it can run right now. */
    data class Item(val action: Action, val enabled: Boolean)

    /**
     * The facts the content depends on.
     * [selected] the selected clip or null; [playheadFrame] the playhead;
     * [hasAudioHalf] the selection has an audio half (an audio clip or a
     * video clip whose pair carries audio — the audio sheet's own gate);
     * [hasClips] the timeline holds any clip at all.
     */
    data class State(
        val selected: TimelineClip?,
        val playheadFrame: Double,
        val hasAudioHalf: Boolean,
        val hasClips: Boolean,
        /** WP 3.4: the selection is a picture clip (video / still) Frame mode can edit. */
        val canFrame: Boolean = false,
    )

    /** The toolbar's items for [state], in display order. */
    fun items(state: State): List<Item> {
        val clip = state.selected
        if (clip == null) {
            return buildList {
                add(Item(Action.ADD, enabled = true))
                if (state.hasClips) add(Item(Action.FIT, enabled = true))
                add(Item(Action.SETTINGS, enabled = true))
            }
        }
        val ph = state.playheadFrame
        return buildList {
            add(Item(Action.SPLIT, enabled = TimelineGeometry.canSplit(clip, ph)))
            add(
                Item(
                    Action.TRIM_START,
                    enabled = TimelineGeometry.trimToPlayheadEdit(clip, TrimEdge.START, ph) != null,
                ),
            )
            add(
                Item(
                    Action.TRIM_END,
                    enabled = TimelineGeometry.trimToPlayheadEdit(clip, TrimEdge.END, ph) != null,
                ),
            )
            add(Item(Action.DUPLICATE, enabled = true))
            add(Item(Action.REMOVE, enabled = true))
            if (state.canFrame) add(Item(Action.FRAME, enabled = true))
            if (state.hasAudioHalf) add(Item(Action.AUDIO, enabled = true))
            add(Item(Action.CAPTIONS, enabled = true))
            // Audit: ADD stays one tap away with a clip selected (a new clip
            // is auto-selected; the "+" is only drawn while the clip end is
            // on screen). Last, so the editing tools keep the leading slots.
            add(Item(Action.ADD, enabled = true))
            // TL-P1: the project settings open without deselecting.
            add(Item(Action.SETTINGS, enabled = true))
        }
    }
}
