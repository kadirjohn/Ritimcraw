package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.timeline.AnimSpec
import com.ritim.ritimcraw.data.timeline.BoxSpec
import com.ritim.ritimcraw.data.timeline.ClipKind
import com.ritim.ritimcraw.data.timeline.Easing
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.NormPoint
import com.ritim.ritimcraw.data.timeline.ShadowSpec
import com.ritim.ritimcraw.data.timeline.StillClips
import com.ritim.ritimcraw.data.timeline.StrokeSpec
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineEdit
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineTracks
import com.ritim.ritimcraw.data.timeline.TitleAnimType
import com.ritim.ritimcraw.data.timeline.TitleAnimation
import com.ritim.ritimcraw.data.timeline.TitleAnimationWire
import com.ritim.ritimcraw.data.timeline.TitleStyle
import com.ritim.ritimcraw.data.timeline.TitleStyleWire
import com.ritim.ritimcraw.data.timeline.TrackKind
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * WP 5.4 (plan F2): the title sheet's content as a pure model (no Android) — the
 * draft the sheet edits, its conversion to the clip's wire values
 * ([TitleStyleWire] / [TitleAnimationWire], unknown keys of the clip preserved),
 * the "Add > Title" transaction and the preview drag/pinch rule.
 *
 * The sheet applies [edit] on every change as a MERGED history step (the
 * CompositingSheet pattern): the preview shows it live and the visit is one undo step.
 */
object TitleSheetModel {

    enum class Tab { TEXT, STYLE, ANIMATION }

    /** The font families the sheet offers (plan Q5): bundled Inter, system serif / mono. */
    val FONTS = listOf("inter", "serif", "mono")

    /** The colour picker's swatches (opaque sRGB 0xAARRGGBB). */
    val SWATCHES: List<Long> = listOf(
        0xFFFFFFFF, 0xFF000000, 0xFFFFD600, 0xFFFF8A00, 0xFFE53935,
        0xFFFF4F9A, 0xFF8E44EF, 0xFF2F6BFF, 0xFF00C8E0, 0xFF2EBD59,
    )

    /** Seconds a new title lasts (the still default). */
    const val NEW_TITLE_SECONDS = 3.0

    /** Seconds a freshly chosen in/out animation lasts. */
    const val DEFAULT_ANIM_SECONDS = 0.5

    /** The longest in/out animation the duration slider offers. */
    const val MAX_ANIM_SECONDS = 3.0

    /** The letter-delay slider's range, in frames. */
    const val MAX_STAGGER_FRAMES = 10f

    /**
     * One side (in or out) of the animation. Kept whole while the type is NONE, so
     * switching the type off and on again keeps the duration / easing chosen before.
     */
    data class Side(
        val type: TitleAnimType = TitleAnimType.NONE,
        val durationFrames: Int,
        val easing: Easing = Easing.EASE_OUT,
        /** LETTER_BY_LETTER: the delay between graphemes ("letter delay"), frames. */
        val staggerFrames: Float = AnimSpec.DEFAULT_STAGGER_FRAMES,
        /** SLIDE_*: not edited by the sheet, carried through. */
        val distanceFraction: Float = AnimSpec.DEFAULT_DISTANCE_FRACTION,
        /** TYPEWRITER: the blinking caret. */
        val cursor: Boolean = false,
    ) {
        /** The spec this side writes, or null for NONE (the side is static). */
        fun spec(): AnimSpec? = if (type == TitleAnimType.NONE) null else AnimSpec(
            type = type,
            durationFrames = durationFrames.coerceAtLeast(1),
            easing = easing,
            staggerFrames = staggerFrames,
            distanceFraction = distanceFraction,
            cursor = cursor,
        )
    }

    data class Draft(
        val text: String,
        val style: TitleStyle,
        val enter: Side,
        val exit: Side,
    ) {
        val animation: TitleAnimation get() = TitleAnimation(enter.spec(), exit.spec())
    }

    /** Whole frames of [seconds] at [fps] (at least one). */
    fun framesOf(seconds: Double, fps: Double): Int =
        max(1, (seconds * fps.coerceAtLeast(1.0)).roundToInt())

    /** The sheet's draft for [clip] (its decoded style and animation). */
    fun fromClip(clip: TimelineClip, fps: Double): Draft {
        val anim = TitleAnimationWire.decode(clip.titleAnimation)
        val dur = framesOf(DEFAULT_ANIM_SECONDS, fps)
        fun side(s: AnimSpec?) = s?.let {
            Side(it.type, it.durationFrames.coerceAtLeast(1), it.easing, it.staggerFrames, it.distanceFraction, it.cursor)
        } ?: Side(durationFrames = dur)
        return Draft(clip.text, TitleStyleWire.decode(clip.titleStyle), side(anim.enter), side(anim.exit))
    }

    /** The ONE edit that writes [draft] onto [clip] (text, style and animation wire values). */
    fun edit(clip: TimelineClip, draft: Draft): TimelineEdit.UpdateTitleClip =
        TimelineEdit.UpdateTitleClip(
            clipId = clip.id,
            text = draft.text,
            titleStyle = TitleStyleWire.encode(draft.style, clip.titleStyle),
            titleAnimation = TitleAnimationWire.encode(draft.animation, clip.titleAnimation),
        )

    // ---------------------------------------------------------------- style toggles

    fun withStroke(style: TitleStyle, on: Boolean): TitleStyle =
        style.copy(stroke = if (on) style.stroke ?: StrokeSpec.DEFAULT else null)

    fun withShadow(style: TitleStyle, on: Boolean): TitleStyle =
        style.copy(shadow = if (on) style.shadow ?: ShadowSpec.DEFAULT else null)

    fun withBox(style: TitleStyle, on: Boolean): TitleStyle =
        style.copy(box = if (on) style.box ?: BoxSpec.DEFAULT else null)

    /** [rgb]'s colour with [current]'s alpha kept (the box's see-through plate). */
    fun keepAlpha(current: Long, rgb: Long): Long = (current and 0xFF000000L) or (rgb and 0x00FFFFFFL)

    // ---------------------------------------------------------------- add

    /** True for a title clip: a TEXT clip with no media source. */
    fun isTitle(clip: TimelineClip?): Boolean = clip != null && clip.kind == ClipKind.TEXT && clip.sourceId == null

    /**
     * "Add > Title": a [NEW_TITLE_SECONDS] title clip with [text] on the project's TEXT
     * track at the playhead (the still placement rule: at the playhead when free, else
     * after the track's last clip). No TEXT track yet -> one is created in the SAME
     * transaction (one undo step removes both). Null when no TEXT track can be added.
     */
    fun addTitleEdit(
        project: TimelineProject,
        playheadFrame: Double,
        text: String,
        newClipId: String,
        newTrackId: String,
    ): TimelineEdit? {
        val existing = TimelineTracks.ofKind(project, TrackKind.TEXT).firstOrNull()
        val track = existing ?: run {
            if (!TimelineTracks.canAdd(project, TrackKind.TEXT)) return null
            TimelineTracks.newTrack(project, TrackKind.TEXT, newTrackId)
        }
        val withTrack = if (existing == null) project.copy(tracks = project.tracks + track) else project
        val duration = StillClips.defaultDurationFrames(project.output, NEW_TITLE_SECONDS)
        val start = StillClips.placementStart(withTrack, track.id, playheadFrame, duration)
        val clip = TimelineClip(
            id = newClipId,
            trackId = track.id,
            sourceId = null,
            sourceRange = FrameRange(0.0, duration),
            timelineRange = FrameRange(start, start + duration),
            text = text,
            kind = ClipKind.TEXT,
        )
        val add = TimelineEdit.AddClip(clip)
        return if (existing == null) TimelineEdit.Batch(listOf(TimelineEdit.AddTrack(track), add)) else add
    }

    // ---------------------------------------------------------------- preview drag / pinch

    /**
     * One preview gesture step on a title (the Frame mode pattern): [panX] / [panY] px
     * over a [boxW] x [boxH] canvas box move the block centre, [zoom] scales the font
     * size. Position stays on the canvas, size inside the style's limits.
     */
    fun applyGesture(style: TitleStyle, boxW: Double, boxH: Double, panX: Double, panY: Double, zoom: Double): TitleStyle {
        if (boxW <= 0.0 || boxH <= 0.0) return style
        val p = style.position
        val z = if (zoom.isFinite() && zoom > 0.0) zoom else 1.0
        return style.copy(
            position = NormPoint(
                (p.x + panX / boxW).coerceIn(0.0, 1.0),
                (p.y + panY / boxH).coerceIn(0.0, 1.0),
            ),
            sizeFraction = (style.sizeFraction * z).toFloat()
                .coerceIn(MIN_GESTURE_SIZE, TitleStyle.MAX_SIZE_FRACTION),
        )
    }

    /** The smallest font size a pinch reaches (1 % of the canvas height). */
    const val MIN_GESTURE_SIZE = 0.01f
}
