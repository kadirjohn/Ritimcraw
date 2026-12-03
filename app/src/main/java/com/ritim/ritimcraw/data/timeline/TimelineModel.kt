package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.text.StyledCue

/**
 * The timeline EDITING model (Stage C, spec TL-01..TL-17) — the pure data
 * a timeline project is cut from. NOT the export PTS mapping: export/
 * PtsTimeline.kt turns one clip's real frame timestamps into encoder
 * presentation timestamps for the MP4 muxer; THIS model is the editing
 * surface (tracks, clips, ranges, edit points) the timeline UI edits and
 * TimelineStore persists into project.json's "timeline" section. The two
 * never share a name: PtsTimeline is per-clip export math, this is the
 * project editing model (TimelineProject / TimelineClip / TimelineTrack).
 *
 * Everything here is pure Kotlin — immutable data classes and pure
 * functions, no Android imports — so the whole model is JVM-testable
 * headless (the store and the edit transactions build on it).
 *
 * TIMEBASE CONTRACT (TL-04, the load-bearing rule). Every time value in
 * this model is a FRAME NUMBER in the PROJECT's frame grid, as a Double:
 *   - projectTimelineRange uses the grid directly;
 *   - sourceRange uses the SAME grid, expressed at the SOURCE's frame
 *     rate converted into project frames — the source's own frame k is
 *     at source-frame k * (sourceFps / projectFps) on the project grid.
 * The contract's point: trim from EITHER edge is the same operation on
 * the same numbers. The source range and the timeline placement share
 * one timebase, so "trim the start" moves both sourceRange.start and
 * timelineRange.start by the same delta, and "trim the end" moves both
 * ends. Nothing converts between units on the trim path — the UI hands
 * frame-grid values in, the model moves both edges by them. (The
 * decode-window optimization — resolving audio and video only in the
 * needed range — happens later, on top of this range model.)
 *
 * Frame precision: values are Doubles but EDITS land on whole frames —
 * splitAt is frame-precise (TL-05, "kare hassasiyetinde"), and the split
 * rejoin test locks that left.range + right.range == the old range
 * EXACTLY, at frame precision, with no sub-frame remainder.
 *
 * ID STABILITY (TL-03). Track and clip ids are opaque Strings, minted
 * once and PERSISTED — never derived from position, order or content.
 * A clip keeps its id through every edit (move, trim, split keeps the
 * left piece's id — documented on split) and through close + reopen
 * (the store round-trips ids verbatim). Position-derived ids would
 * break "kimlikler edit ve yeniden açılışta korunur" the first time a
 * clip is moved; opaque minted ids keep it true by construction.
 * Minting is TimelineIds.newId() — a monotonic counter + time seed,
 * documented there; the model itself never mints.
 */

/** Timeline track kinds: video, audio, and independent text (TL-03). */
enum class TrackKind { VIDEO, AUDIO, TEXT }

/**
 * One track. Ids are stable strings (see the file KDoc, ID STABILITY).
 *
 * Schema v2 (WP 1.2) adds the per-track editing flags and a display [name];
 * all default to "off" and are omitted from the file while at their default.
 * [extras] holds fields of the track row this build does not understand
 * (written by a newer build) and writes them back unchanged (plan D17).
 */
data class TimelineTrack(
    val id: String,
    val kind: TrackKind,
    /** 0-based stacking order; the timeline UI lays tracks out by this. */
    val index: Int = 0,
    /** Optional user-facing name; null = the UI's generated label. */
    val name: String? = null,
    val muted: Boolean = false,
    val hidden: Boolean = false,
    val solo: Boolean = false,
    val locked: Boolean = false,
    val extras: Map<String, JsonValue> = emptyMap(),
)

/**
 * A track row whose `kind` this build does not know (a newer build's "STILL",
 * ...). It is NOT dropped: the row is kept verbatim in
 * [TimelineProject.unknownTracks] and written back as it was (plan D17).
 * Clips that sit on it are quarantined for the same reason.
 */
data class UnknownTrack(
    /** The track's id when the row has a string one (clips refer to it). */
    val id: String?,
    /** The kind string exactly as read. */
    val kind: String,
    val rawJson: JsonValue,
)

/** Where a quarantined row came from. */
enum class QuarantineSlot { TRACK, CLIP, TRANSITION }

/** Why a row was quarantined (stable codes; [Quarantined.reason] is the human sentence). */
enum class QuarantineCode {
    NOT_AN_OBJECT,
    MISSING_ID,
    MISSING_TRACK_ID,
    WRONG_FIELD_TYPE,
    REVERSED_RANGE,
    DURATION_MISMATCH,
    UNKNOWN_CLIP_KIND,
    ON_UNKNOWN_TRACK,
    NON_FINITE_NUMBER,

    /** WP 2.1: a transition row this build cannot fully interpret (unknown type / easing / param, missing id). */
    UNREADABLE_TRANSITION,
}

/**
 * A row this build could not interpret safely. It is neither repaired nor
 * dropped: it stays in the project, is written back byte-equivalent, and is
 * listed in the read report (plan D17: "okuma hiçbir zaman veri kaybettirmez").
 */
data class Quarantined(
    val slot: QuarantineSlot,
    val code: QuarantineCode,
    val reason: String,
    val rawJson: JsonValue,
)

/**
 * A project frame rate as an exact fraction (plan D7: the frame GRID model is
 * unchanged, the rate becomes rational so 23.976 / 29.97 / 59.94 are exact).
 * [value] is num/den.
 *
 * WP 3.0 (docs/RATIONAL_FPS.md): every frame <-> time conversion goes through
 * the helpers below, so grid frame i is at EXACTLY i * den / num seconds. For a
 * whole rate (den == 1) each helper performs the very same arithmetic the old
 * Int-fps code did (`i * 1_000_000 / fps`, `f * 1e6 / fps`, `us * fps / 1e6`),
 * so integer projects stay byte-identical. The frame COUNTER (timecode labels,
 * ruler steps) still runs on [nominal]: 29.97 shows non-drop-frame timecode.
 */
data class FrameRate(val num: Int, val den: Int = 1) {
    init {
        require(num > 0 && den > 0) { "frame rate $num/$den must be positive" }
    }

    val value: Double get() = num.toDouble() / den

    /** The integer frame-grid rate: [value] rounded half up (30000/1001 -> 30). */
    val nominal: Int get() = Math.floor(value + 0.5).toInt()

    /** Grid frame [frame] -> µs, floored, exact Long math (no drift: frame * den * 1e6 / num). */
    fun frameToUs(frame: Long): Long =
        if (den == 1) frame * 1_000_000L / num else Math.multiplyExact(frame, den.toLong() * 1_000_000L) / num

    /** Grid position [frame] (fractional) -> µs as a Double. */
    fun frameToUs(frame: Double): Double = frame * 1_000_000.0 * den / num

    /** Grid position [frame] -> seconds. */
    fun frameToSeconds(frame: Double): Double = frame * den / num

    /** µs -> fractional grid position (the inverse of [frameToUs]). */
    fun usToFrame(us: Double): Double = if (den == 1) us * num / 1_000_000.0 else us * num / (den * 1_000_000.0)

    /** Seconds -> fractional grid position. */
    fun secondsToFrame(seconds: Double): Double = if (den == 1) seconds * num else seconds * num / den

    companion object {
        val NTSC_23_976 = FrameRate(24000, 1001)
        val NTSC_29_97 = FrameRate(30000, 1001)
        val NTSC_47_952 = FrameRate(48000, 1001)
        val NTSC_59_94 = FrameRate(60000, 1001)
        val NTSC_119_88 = FrameRate(120000, 1001)

        /**
         * The exact rate behind a decimal fps (`29.97` -> 30000/1001,
         * `25.0` -> 25/1). Values within 0.01 of an NTSC rate map to it;
         * other fractions become the reduced thousandths (`12.5` -> 25/2).
         * Null for non-finite / non-positive input.
         */
        fun fromDecimal(fps: Double): FrameRate? {
            if (!fps.isFinite() || fps <= 0.0 || fps > 100_000.0) return null
            val whole = Math.rint(fps)
            if (Math.abs(fps - whole) < 1e-9) return FrameRate(whole.toInt(), 1)
            // NTSC family: n * 1000/1001 for integer n (24, 30, 48, 60, 120, ...).
            val n = Math.rint(fps * 1.001)
            if (n >= 1.0 && Math.abs(fps - n * 1000.0 / 1001.0) < 0.01) return FrameRate(n.toInt() * 1000, 1001)
            // Anything else: the value as reduced thousandths.
            val milli = Math.rint(fps * 1000.0).toLong()
            if (milli <= 0L) return null
            val g = gcd(milli, 1000L)
            return FrameRate((milli / g).toInt(), (1000L / g).toInt())
        }

        private tailrec fun gcd(a: Long, b: Long): Long = if (b == 0L) a else gcd(b, a % b)
    }
}

/**
 * Project output settings (TL-01): resolution, aspect, orientation, fps,
 * color output and HDR. The source's SUGGESTED values seed these at
 * creation; every field is user-editable and persisted by TimelineStore.
 * Defaults here are neutral (1080p SDR Rec.709 30fps) so an empty model
 * is a valid project; "kaynağın önerdiği değerler" arrive from the caller
 * (the UI) at creation, not baked into the model.
 */
data class TimelineOutput(
    val width: Int = 1920,
    val height: Int = 1080,
    /**
     * Frames per second of the PROJECT frame grid — the integer NOMINAL
     * rate (29.97 -> 30): the frame COUNTER of timecode labels and ruler
     * steps (non-drop-frame). Since WP 3.0 every frame <-> time conversion
     * (export pts, audio samples, captions, playback, retime) uses the
     * exact [rate]; for a whole rate the two are the same number.
     */
    val fps: Int = 30,
    /** 0 = landscape, 90 = portrait, 180/270 = the flips. */
    val orientationDeg: Int = 0,
    /** Output color space: "rec709", "display-p3", "rec2020". */
    val colorSpace: String = "rec709",
    /** Output transfer: "srgb", "hlg", "pq", "sdr-video". */
    val transfer: String = "sdr-video",
    /** HDR output toggle (HLG/PQ); false = SDR. */
    val hdr: Boolean = false,
    /**
     * The exact rate as a fraction (schema v2, plan D7). 0/0 means "the
     * integer [fps] over 1". The pair is only honoured while it agrees with
     * [fps] (see [rate]); a stale pair left behind by `copy(fps = ...)` is
     * ignored, never trusted. Use [withRate] to change it consistently.
     */
    val fpsNum: Int = 0,
    val fpsDen: Int = 0,
    /** Output fields this build does not know (a newer build's), kept verbatim. */
    val extras: Map<String, JsonValue> = emptyMap(),
) {
    /** The exact frame rate: the fraction when it agrees with [fps], else [fps]/1. */
    val rate: FrameRate
        get() {
            if (fpsNum > 0 && fpsDen > 0) {
                val r = FrameRate(fpsNum, fpsDen)
                if (r.nominal == fps) return r
            }
            return FrameRate(maxOf(fps, 1), 1)
        }

    /** This output at [r]: [fps] becomes its nominal integer, the fraction is stored only when it is not whole. */
    fun withRate(r: FrameRate): TimelineOutput =
        if (r.den == 1) copy(fps = r.num, fpsNum = 0, fpsDen = 0)
        else copy(fps = r.nominal, fpsNum = r.num, fpsDen = r.den)

    companion object {
        val SUPPORTED_COLOR_SPACES = listOf("rec709", "display-p3", "rec2020")
        val SUPPORTED_TRANSFERS = listOf("srgb", "hlg", "pq", "sdr-video")
    }
}

/**
 * Per-clip source color definition (TL-02, mixed projects). A project can
 * mix MCRAW, Mi-Log and APV sources; each clip carries its own source
 * color definition and the project carries ONE common output target
 * (TimelineOutput). RAW and encoded sources get the same edit operations
 * (the model is source-kind-agnostic — sourceId is opaque; only this
 * definition tells the render path how to interpret the source).
 * null fields mean "use the project defaults" — an all-RAW project never
 * sets these, keeping its persisted shape minimal.
 */
data class ClipColorDefinition(
    /** Source log encoding: "mcraw-raw", "mi-log", "apv", "sdr". */
    val encoding: String? = null,
    /** Source color space, e.g. "bt2020" for Mi-Log; null = project default. */
    val colorSpace: String? = null,
    /** Source transfer expected in the file, e.g. "hlg" for APV; null = project default. */
    val transfer: String? = null,
)

/**
 * What a clip is (schema v2 placeholder, WP 1.2). Nothing interprets it yet —
 * the timeline still derives a clip's role from its track; 3.x/2.x fill it in.
 * [wire] is the persisted spelling (never the Kotlin name, so renaming a
 * constant cannot change the file).
 */
enum class ClipKind(val wire: String) {
    VIDEO("VIDEO"),
    AUDIO("AUDIO"),
    IMAGE("IMAGE"),
    TEXT("TEXT");

    companion object {
        fun fromWire(s: String): ClipKind? = entries.firstOrNull { it.wire == s }
    }
}

/**
 * A frame-grid range [start, end) — HALF-OPEN: end is exclusive, so a
 * clip's duration is end - start and adjacent clips share an edge value
 * without overlap. Both edges live on the SAME timebase (the contract in
 * the file KDoc), which is what makes trim-from-either-edge one rule.
 */
data class FrameRange(val start: Double, val end: Double) {
    val duration: Double get() = end - start

    init {
        require(end >= start) { "range end $end before start $start" }
    }
}

/**
 * One clip: a media source (or a text block) placed on a track. For
 * media clips sourceRange is the range used INSIDE the source (project-
 * grid units — the timebase contract), timelineRange is where it plays
 * on the timeline; the two always have the SAME duration (trim moves both
 * edges by the same delta, split splits both at the same frame). For text
 * clips sourceRange is the full text duration domain (0..duration) and
 * timelineRange places it; text has no source media to interpret.
 *
 * CAPTIONS (F4-1): [subtitleCues] carries the clip's styled caption
 * timeline — cues in µs (the data layer's timebase, TextCue's contract)
 * rendered over whatever the video frames show. NULL = the clip has no
 * captions and the pre-F4 behavior is BIT-IDENTICAL (project.json omits
 * the field, every pre-captions file parses as null). The cues' µs are
 * PROJECT-RELATIVE (frame 0 = the movie's frame 0): a clip MOVE does not
 * shift them (the caption track is the movie's, not the clip's — moving
 * a clip moves its video, the captions stay where the author put them
 * on the movie's axis; trimming a clip's span never deletes a cue, the
 * span only bounds WHERE the clip's video is). This one-way rule is
 * stated because the alternative (clip-relative cues) would make a
 * trim silently eat captions — never guessed, never hidden.
 */
data class TimelineClip(
    val id: String,
    val trackId: String,
    /** MediaSource id, or null for an independent text placement (TL-03). */
    val sourceId: String? = null,
    /** The range used inside the source (project frame grid; timebase contract). */
    val sourceRange: FrameRange,
    /** Where the clip plays on the timeline (project frame grid). */
    val timelineRange: FrameRange,
    /** Per-clip source color definition for mixed projects (TL-02). */
    val colorDefinition: ClipColorDefinition = ClipColorDefinition(),
    /** Text content for TEXT clips (sourceId null); blank for media clips. */
    val text: String = "",
    /**
     * The clip's styled caption cues (F4-1), or null when it has none.
     * µs times, PROJECT-RELATIVE (see the class KDoc, CAPTIONS).
     */
    val subtitleCues: List<StyledCue>? = null,
    /** Linked audio clip id when this video clip has attached audio (TL-05). */
    val linkedAudioId: String? = null,
    /** Schema v2 placeholder (WP 1.2): what the clip is; not interpreted yet. */
    val kind: ClipKind = ClipKind.VIDEO,
    /** Schema v2 placeholder: shared id of an A/V pair; not interpreted yet. */
    val linkId: String? = null,
    /** Schema v2 placeholder: the clip's grade snapshot (WP 5.x). Opaque; round-trips untouched. */
    val grade: JsonValue? = null,
    /** Schema v2 placeholder: the clip's transform (WP 3.x). Opaque; round-trips untouched. */
    val transform: JsonValue? = null,
    /**
     * WP 4.1: the clip's time map (speed / ramp / freeze / reverse, D5). Opaque
     * like [transform]; typed through [ClipTimeMapWire]. Null = plays at 1x and
     * the two ranges have the same duration. Non-null is the ONE case where
     * [sourceRange] (the consumed source, L = s(D)) and [timelineRange] (D)
     * may differ in length (D16; older builds quarantine such a row).
     */
    val timeMap: JsonValue? = null,
    /**
     * WP 5.1: typography & placement style for a title clip (TEXT tracks).
     * Opaque like [transform] / [timeMap]; typed through [TitleStyleWire].
     * Null = default style (omitted on write so existing projects stay byte-identical).
     */
    val titleStyle: JsonValue? = null,
    /**
     * WP 5.1: enter/exit animation for a title clip (TEXT tracks). Opaque;
     * typed through [TitleAnimationWire]. Null = no animation (omitted on write).
     */
    val titleAnimation: JsonValue? = null,
    /**
     * WP 3.1: how the clip's layer combines with the layers below (opacity,
     * blend mode, D3). Opaque; typed through [ClipCompositingWire]. Null =
     * opaque normal (omitted on write so existing projects stay byte-identical).
     */
    val compositing: JsonValue? = null,
    /** Clip fields this build does not know (a newer build's), kept verbatim (plan D17). */
    val extras: Map<String, JsonValue> = emptyMap(),
) {
    init {
        require(timeMap != null || sourceRange.duration == timelineRange.duration) {
            "source range duration ${sourceRange.duration} != timeline duration ${timelineRange.duration}"
        }
    }
}

/**
 * The timeline project: settings (TL-01/TL-02), tracks, clips. Immutable —
 * every edit returns a new TimelineProject (TimelineOps / TimelineEdit).
 * clips is the ordered clip list; the UI groups by trackId and sorts by
 * timelineRange.start for display.
 */
data class TimelineProject(
    val output: TimelineOutput = TimelineOutput(),
    val tracks: List<TimelineTrack> = List(3) { i ->
        TimelineTrack(id = "t$i", kind = TrackKind.entries[i % 3], index = i)
    },
    val clips: List<TimelineClip> = emptyList(),
    /**
     * The open project's explicit end (TL-17): the user's declared project
     * end, if any. The length resolver takes max(lastAudioEnd, lastVideoEnd,
     * lastTitleEnd, projectEnd) — an explicitly-set end can extend the
     * timeline beyond the content (the "açık proje bitişi" term).
     */
    val projectEnd: Double? = null,
    /**
     * Background definition for the video-early-end rule (TL-17): when the
     * last video ends before the resolved audio/title length, the background
     * runs to that length; this is its definition (color/title card). null
     * duration = no background definition = the audio (or title) rule wins.
     */
    val backgroundDuration: Double? = null,
    /**
     * Rows kept verbatim although this build cannot edit them (plan D17):
     * track rows of an unknown kind, and rows quarantined for being damaged.
     * They are written back unchanged and never take part in editing.
     */
    val unknownTracks: List<UnknownTrack> = emptyList(),
    val quarantined: List<Quarantined> = emptyList(),
    /** Section fields this build does not know (a newer build's), kept verbatim. */
    val extras: Map<String, JsonValue> = emptyMap(),
    /**
     * WP 5.2: the optional project grade (section member `projectGrade`), kept as the lossless tree (the
     * clip `grade` pattern); typed through [ProjectGrades] / [ProjectGradeWire]. Null = none (pre-5.2).
     */
    val projectGrade: JsonValue? = null,
    /**
     * WP 2.1 (D7): transitions between neighbouring clips (section member `transitions`). Empty = none: the
     * member is omitted and the project serializes and renders exactly as before.
     */
    val transitions: List<TimelineTransition> = emptyList(),
) {
    /** Clip lookup by stable id — edits address clips by id, never position. */
    fun clip(id: String): TimelineClip? = clips.firstOrNull { it.id == id }

    fun track(id: String): TimelineTrack? = tracks.firstOrNull { it.id == id }

    fun transition(id: String): TimelineTransition? = transitions.firstOrNull { it.id == id }
}

/**
 * Mints stable opaque ids for tracks and clips. Monotonic counter + time
 * seed: unique within a session, unique across sessions (the time seed),
 * short and human-scannable in project.json, and NEVER position-derived
 * (the ID STABILITY rule). The STORE persists ids verbatim, so reopen
 * finds the same ids; the counter is not global state — it is a helper
 * for callers that mint ids (the UI at insert time), and the model treats
 * ids as opaque.
 */
object TimelineIds {
    private val counter = java.util.concurrent.atomic.AtomicLong(System.nanoTime())

    /** A fresh clip/track id, e.g. "c-4711e6" (counter + time seed). */
    fun newId(prefix: String = "c"): String {
        val n = counter.incrementAndGet()
        val seed = System.nanoTime()
        return "$prefix-${n.toString(36)}${seed.toString(36).take(4)}"
    }
}
