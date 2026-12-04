package com.ritim.ritimcraw.fixtures

import com.ritim.ritimcraw.data.timeline.AnimSpec
import com.ritim.ritimcraw.data.timeline.BlendMode
import com.ritim.ritimcraw.data.timeline.BoxSpec
import com.ritim.ritimcraw.data.timeline.ClipCompositing
import com.ritim.ritimcraw.data.timeline.ClipCompositingWire
import com.ritim.ritimcraw.data.timeline.ClipKind
import com.ritim.ritimcraw.data.timeline.ClipTimeMap
import com.ritim.ritimcraw.data.timeline.ClipTimeMapWire
import com.ritim.ritimcraw.data.timeline.ClipTransform
import com.ritim.ritimcraw.data.timeline.ClipTransformWire
import com.ritim.ritimcraw.data.timeline.Easing
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.NormPoint
import com.ritim.ritimcraw.data.timeline.RampCurve
import com.ritim.ritimcraw.data.timeline.ShadowSpec
import com.ritim.ritimcraw.data.timeline.SpeedSegment
import com.ritim.ritimcraw.data.timeline.StrokeSpec
import com.ritim.ritimcraw.data.timeline.TimeMapMath
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineOutput
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineTrack
import com.ritim.ritimcraw.data.timeline.TimelineTransition
import com.ritim.ritimcraw.data.timeline.TitleAnimType
import com.ritim.ritimcraw.data.timeline.TitleAnimation
import com.ritim.ritimcraw.data.timeline.TitleAnimationWire
import com.ritim.ritimcraw.data.timeline.TitleStyle
import com.ritim.ritimcraw.data.timeline.TitleStyleWire
import com.ritim.ritimcraw.data.timeline.TransitionType
import com.ritim.ritimcraw.data.timeline.TrackKind

/**
 * Sample [TimelineProject] values for tests (feature-expansion WP 0.1). Test code only.
 *
 * Every fixture uses only fields the model has TODAY. The feature-expansion
 * fields arrive per WP (time maps WP 4.1, transitions WP 2.1, compositing
 * WP 3.1 and titles WP 5.1 are in: [speedBase], [transitionPairBase],
 * [layersBase] and [titleBase] carry them): the `*Base` fixtures below build
 * the clip layout each of those WPs needs (adjacent clips with handle media,
 * overlapping clips on two video tracks, a long-source clip, a text clip),
 * and the WP that adds the field extends its fixture at the marked TODO.
 *
 * Ids are fixed strings (never TimelineIds.newId) so fixtures are stable.
 */
object ProjectFixtures {

    const val V1 = "v1"
    const val V2 = "v2"
    const val A1 = "a1"
    const val X1 = "x1"

    fun tracks(videoTracks: Int = 1): List<TimelineTrack> {
        val video = (0 until videoTracks).map { TimelineTrack("v${it + 1}", TrackKind.VIDEO, it) }
        return video + listOf(
            TimelineTrack(A1, TrackKind.AUDIO, videoTracks),
            TimelineTrack(X1, TrackKind.TEXT, videoTracks + 1),
        )
    }

    /** A media clip; [sourceStart] > 0 leaves head handle media before the used range. */
    fun clip(
        id: String,
        trackId: String = V1,
        sourceId: String = "src-$id",
        timelineStart: Double,
        duration: Double,
        sourceStart: Double = 0.0,
        kind: ClipKind = ClipKind.VIDEO,
        linkedAudioId: String? = null,
        transform: ClipTransform? = null,
    ): TimelineClip = TimelineClip(
        id = id,
        trackId = trackId,
        sourceId = sourceId,
        sourceRange = FrameRange(sourceStart, sourceStart + duration),
        timelineRange = FrameRange(timelineStart, timelineStart + duration),
        linkedAudioId = linkedAudioId,
        kind = kind,
        transform = transform?.let { ClipTransformWire.encode(it) },
    )

    /** A text clip (no source media) on the TEXT track. */
    fun textClip(
        id: String,
        text: String,
        timelineStart: Double,
        duration: Double,
        titleStyle: TitleStyle? = null,
        titleAnimation: TitleAnimation? = null,
    ): TimelineClip =
        TimelineClip(
            id = id,
            trackId = X1,
            sourceRange = FrameRange(0.0, duration),
            timelineRange = FrameRange(timelineStart, timelineStart + duration),
            text = text,
            kind = ClipKind.TEXT,
            titleStyle = titleStyle?.let { TitleStyleWire.encode(it) },
            titleAnimation = titleAnimation?.let { TitleAnimationWire.encode(it) },
        )

    /** One 5 s video clip at 30 fps, 1080p SDR. */
    fun singleClip(): TimelineProject = TimelineProject(
        tracks = tracks(),
        clips = listOf(clip("c1", timelineStart = 0.0, duration = 150.0)),
    )

    /** Video with linked audio, a second video clip, and a text clip; 23.976 fps HLG 4K. */
    fun mixedHdr(): TimelineProject = TimelineProject(
        output = TimelineOutput(
            width = 3840,
            height = 2160,
            fps = 24,
            fpsNum = 24000,
            fpsDen = 1001,
            colorSpace = "rec2020",
            transfer = "hlg",
            hdr = true,
        ),
        tracks = tracks(),
        clips = listOf(
            clip("c1", timelineStart = 0.0, duration = 96.0, linkedAudioId = "c1a"),
            clip("c1a", trackId = A1, sourceId = "src-c1", timelineStart = 0.0, duration = 96.0, kind = ClipKind.AUDIO),
            clip("c2", timelineStart = 96.0, duration = 48.0, sourceStart = 24.0),
            textClip("t1", "Ritimcraw", timelineStart = 12.0, duration = 48.0),
        ),
    )

    /** A picture-in-picture style clip (CUSTOM transform) over a full-frame clip on a second video track. */
    fun transformedPip(): TimelineProject = TimelineProject(
        tracks = tracks(videoTracks = 2),
        clips = listOf(
            clip("bg", timelineStart = 0.0, duration = 120.0),
            clip(
                "pip",
                trackId = V2,
                timelineStart = 30.0,
                duration = 60.0,
                transform = ClipTransform(
                    mode = ClipTransform.Mode.CUSTOM,
                    position = NormPoint(0.25, -0.25),
                    scale = 0.4,
                    rotationDeg = 10.0,
                ),
            ),
        ),
    )

    /**
     * Two adjacent clips on V1 with 30 frames of handle media on both sides of
     * the cut (A's source runs on past its out point, B starts 30 frames into
     * its source), joined by a 30-frame centred CROSSFADE "t-ab" (WP 2.1).
     */
    fun transitionPairBase(): TimelineProject = TimelineProject(
        tracks = tracks(),
        clips = listOf(
            clip("a", timelineStart = 0.0, duration = 90.0, sourceStart = 30.0),
            clip("b", timelineStart = 90.0, duration = 90.0, sourceStart = 30.0),
        ),
        transitions = listOf(
            TimelineTransition(
                id = "t-ab", trackId = V1, leftClipId = "a", rightClipId = "b",
                type = TransitionType.CROSSFADE, durationFrames = 30,
            ),
        ),
    )

    /**
     * One 120-frame clip whose source is used from frame 60, retimed by [map]
     * (default constant 2x). The source range is the map's consumption,
     * [60, 60 + s(120)) — so its duration differs from the timeline's (D16).
     */
    fun speedBase(map: ClipTimeMap = speedVariants().getValue("constant2x")): TimelineProject {
        val duration = 120.0
        val consumed = TimeMapMath.consumed(map, duration)
        return TimelineProject(
            tracks = tracks(),
            clips = listOf(
                clip("s", timelineStart = 0.0, duration = duration, sourceStart = 60.0).copy(
                    sourceRange = FrameRange(60.0, 60.0 + consumed),
                    timeMap = ClipTimeMapWire.encode(map),
                ),
            ),
        )
    }

    /** The WP 4.1 time-map variants for [speedBase] (every one spans 120 timeline frames). */
    fun speedVariants(): Map<String, ClipTimeMap> = linkedMapOf(
        "constant2x" to ClipTimeMap.constant(120.0, 2.0),
        "ramp" to ClipTimeMap(listOf(SpeedSegment.Ramp(120.0, 1.0, 3.0, RampCurve.SMOOTH))),
        "reverse" to ClipTimeMap.constant(120.0, 1.0, reverse = true),
        "freeze" to ClipTimeMap(listOf(SpeedSegment.Constant(60.0, 1.0), SpeedSegment.Freeze(60.0))),
    )

    /**
     * Overlapping clips on two video tracks (V2 over V1 for frames 30..90);
     * "top" is a half-opaque Screen layer (WP 3.1).
     */
    fun layersBase(): TimelineProject = TimelineProject(
        tracks = tracks(videoTracks = 2),
        clips = listOf(
            clip("bottom", timelineStart = 0.0, duration = 120.0),
            clip("top", trackId = V2, timelineStart = 30.0, duration = 60.0).copy(
                compositing = ClipCompositingWire.encode(ClipCompositing(opacity = 0.5f, blend = BlendMode.SCREEN)),
            ),
        ),
    )

    /**
     * A styled, animated title over a video clip (WP 5.1).
     */
    fun titleBase(): TimelineProject = TimelineProject(
        tracks = tracks(),
        clips = listOf(
            clip("v", timelineStart = 0.0, duration = 150.0),
            textClip(
                id = "title",
                text = "Ritimcraw",
                timelineStart = 15.0,
                duration = 90.0,
                titleStyle = TitleStyle(
                    sizeFraction = 0.1f,
                    position = NormPoint(0.5, 0.78),
                    stroke = StrokeSpec(),
                    shadow = ShadowSpec(),
                    box = BoxSpec(),
                ),
                titleAnimation = TitleAnimation(
                    enter = AnimSpec(TitleAnimType.SLIDE_UP, durationFrames = 15, easing = Easing.EASE_OUT),
                    exit = AnimSpec(TitleAnimType.FADE, durationFrames = 12, easing = Easing.EASE_IN),
                ),
            ),
        ),
    )

    /** Every fixture, by name (for table-driven tests). */
    fun all(): Map<String, TimelineProject> = linkedMapOf(
        "singleClip" to singleClip(),
        "mixedHdr" to mixedHdr(),
        "transformedPip" to transformedPip(),
        "transitionPairBase" to transitionPairBase(),
        "speedBase" to speedBase(),
        "layersBase" to layersBase(),
        "titleBase" to titleBase(),
    )
}
