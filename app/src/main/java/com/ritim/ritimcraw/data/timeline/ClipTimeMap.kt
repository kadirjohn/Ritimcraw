package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.project2.JsonValue

/**
 * One piece of a clip's speed curve (plan WP 4.1, D5). [durationFrames] is
 * TIMELINE time on the project grid (how long the piece plays), never
 * source time; the source it consumes follows from the speed.
 */
sealed interface SpeedSegment {
    val durationFrames: Double

    /** Speed at the piece's first instant (the edge-extension speed at t < 0). */
    val startSpeed: Double

    /** Speed at the piece's last instant (the edge-extension speed at t > D). */
    val endSpeed: Double

    /** Constant playback speed [speed] (> 0; 2 = twice as fast). */
    data class Constant(override val durationFrames: Double, val speed: Double) : SpeedSegment {
        override val startSpeed: Double get() = speed
        override val endSpeed: Double get() = speed
    }

    /**
     * Speed moving from [from] to [to] over the piece, shaped by [curve].
     *
     * WP 4.2: [phaseStart]..[phaseEnd] is the WINDOW of that full ramp this
     * piece plays (0..1 = the whole ramp, the default). A split or trim inside
     * a SMOOTH ramp keeps the parent curve exactly through a window (a piece
     * of a smoothstep is not itself a smoothstep), so the pieces consume
     * exactly what the unsplit ramp did. [durationFrames] is the window's own
     * length; the parent ramp would last durationFrames / (phaseEnd - phaseStart).
     */
    data class Ramp(
        override val durationFrames: Double,
        val from: Double,
        val to: Double,
        val curve: RampCurve,
        val phaseStart: Double = 0.0,
        val phaseEnd: Double = 1.0,
    ) : SpeedSegment {
        val isWindowed: Boolean get() = phaseStart != 0.0 || phaseEnd != 1.0
        override val startSpeed: Double get() = if (phaseStart == 0.0) from else speedAtPhase(phaseStart)
        override val endSpeed: Double get() = if (phaseEnd == 1.0) to else speedAtPhase(phaseEnd)

        /** The parent ramp's speed at phase [x] (0..1). */
        fun speedAtPhase(x: Double): Double {
            val shape = when (curve) {
                RampCurve.LINEAR -> x
                RampCurve.SMOOTH -> x * x * (3.0 - 2.0 * x)
            }
            return from + (to - from) * shape
        }
    }

    /** Holds one source instant for the whole piece (speed 0). */
    data class Freeze(override val durationFrames: Double) : SpeedSegment {
        override val startSpeed: Double get() = 0.0
        override val endSpeed: Double get() = 0.0
    }
}

/** How a [SpeedSegment.Ramp] eases between its speeds. */
enum class RampCurve(val wire: String) {
    LINEAR("linear"),

    /** Smoothstep speed (3x² - 2x³): zero acceleration at both ends. */
    SMOOTH("smooth");

    companion object {
        fun fromWire(s: String?): RampCurve? = entries.firstOrNull { it.wire == s }
    }
}

/** How a retimed clip picks pixels between source frames (D5). */
enum class FrameInterp(val wire: String) {
    /** The nearest source frame (the default; runs on both render paths). */
    NEAREST("nearest"),

    /** A weighted mix of the two neighbouring source frames (LAYERED only, WP 4.5). */
    BLEND("blend");

    companion object {
        fun fromWire(s: String?): FrameInterp? = entries.firstOrNull { it.wire == s }
    }
}

/** What a retimed clip's audio does (D6; rendered by WP 4.3). */
enum class AudioRetime(val wire: String) {
    PRESERVE_PITCH("pitch"),
    VARISPEED("varispeed"),
    MUTE("mute");

    companion object {
        fun fromWire(s: String?): AudioRetime? = entries.firstOrNull { it.wire == s }
    }
}

/**
 * A clip's TIME MAP (plan WP 4.1, D5): the speed curve on the clip's
 * timeline axis. Clip-local timeline time t (project frames, 0 = the clip's
 * first frame) consumes source s(t) ([TimeMapMath]); the clip's
 * `sourceRange` is [start, start + s(D)) with D its timeline duration, so a
 * retimed clip is the one place where the two range durations differ
 * (D16). [reverse] plays that consumed range backwards.
 */
data class ClipTimeMap(
    val segments: List<SpeedSegment>,
    val reverse: Boolean = false,
    val frameInterp: FrameInterp = FrameInterp.NEAREST,
    val audio: AudioRetime = AudioRetime.PRESERVE_PITCH,
    val version: Int = ClipTimeMapWire.VERSION,
) {
    init {
        require(segments.isNotEmpty()) { "a time map needs at least one segment" }
        for (s in segments) {
            require(s.durationFrames.isFinite() && s.durationFrames > 0.0) { "segment duration ${s.durationFrames} must be > 0" }
            when (s) {
                is SpeedSegment.Constant -> require(s.speed.isFinite() && s.speed > 0.0) { "speed ${s.speed} must be > 0" }
                is SpeedSegment.Ramp -> {
                    require(
                        s.from.isFinite() && s.to.isFinite() && s.from >= 0.0 && s.to >= 0.0 && s.from + s.to > 0.0,
                    ) { "ramp ${s.from}..${s.to} must be non-negative and not all zero" }
                    require(
                        s.phaseStart.isFinite() && s.phaseEnd.isFinite() && s.phaseStart >= 0.0 &&
                            s.phaseEnd <= 1.0 && s.phaseStart < s.phaseEnd,
                    ) { "ramp window ${s.phaseStart}..${s.phaseEnd} must lie in 0..1" }
                }
                is SpeedSegment.Freeze -> Unit
            }
        }
    }

    /** Total timeline duration of the segments (project frames). */
    val durationFrames: Double get() = segments.sumOf { it.durationFrames }

    companion object {
        /** A single constant-speed map ([speed] = 2 plays twice as fast). */
        fun constant(durationFrames: Double, speed: Double, reverse: Boolean = false): ClipTimeMap =
            ClipTimeMap(listOf(SpeedSegment.Constant(durationFrames, speed)), reverse = reverse)
    }
}

/**
 * The typed reader / writer of a clip's opaque `timeMap` value (the
 * [ClipTransformWire] pattern, plan §0 forward compatibility):
 *
 * ```
 * {"v":1,
 *  "segments":[{"type":"constant","d":60,"speed":2},
 *              {"type":"ramp","d":30,"from":2,"to":0.5,"curve":"smooth"},
 *              {"type":"freeze","d":48}],
 *  (a ramp piece cut by a split/trim adds its window: "p0":0.25,"p1":1)
 *  "reverse":false,"interp":"nearest","audio":"pitch"}
 * ```
 *
 * The clip keeps the value as a [JsonValue] tree, so keys this build does not
 * know round-trip untouched ([encode] carries them over). A value this build
 * cannot interpret ([decode] == null: a newer `v`, an unknown segment type,
 * a bad number) is never guessed at: the wire reader quarantines such a clip
 * when its range durations differ (D16 `DURATION_MISMATCH`, no data loss), and
 * the plans render a non-retimed clip with an unreadable map as plain 1x.
 *
 * OLDER BUILDS (D16): a build before WP 4.1 sees `timeMap` as an unknown
 * clip key (kept in extras) and quarantines any clip whose ranges differ in
 * length with `DURATION_MISMATCH` — the row is written back verbatim.
 */
object ClipTimeMapWire {

    const val VERSION = 1

    private val KNOWN = setOf("v", "segments", "reverse", "interp", "audio")

    /** [value] (a clip's opaque `timeMap`, or null) as a time map; null when absent or unreadable. Never throws. */
    fun decode(value: JsonValue?): ClipTimeMap? {
        val o = value as? JsonValue.Obj ?: return null
        val v = when (val vv = o["v"]) {
            null, JsonValue.Null -> VERSION
            is JsonValue.Num -> vv.asDouble().takeIf { it.isFinite() && it == Math.rint(it) }?.toInt() ?: return null
            else -> return null
        }
        if (v < 1 || v > VERSION) return null
        val rows = (o["segments"] as? JsonValue.Arr)?.items ?: return null
        val segments = ArrayList<SpeedSegment>(rows.size)
        for (row in rows) segments += segment(row) ?: return null
        val reverse = when (val r = o["reverse"]) {
            null, JsonValue.Null -> false
            is JsonValue.Bool -> r.value
            else -> return null
        }
        // An unknown interp / audio spelling (a newer build's) falls back to the safe default.
        val interp = FrameInterp.fromWire((o["interp"] as? JsonValue.Str)?.value) ?: FrameInterp.NEAREST
        val audio = AudioRetime.fromWire((o["audio"] as? JsonValue.Str)?.value) ?: AudioRetime.PRESERVE_PITCH
        return runCatching { ClipTimeMap(segments, reverse, interp, audio, v) }.getOrNull()
    }

    /**
     * [map] as the clip's `timeMap` value, keeping every key of [previous]
     * this build does not know. Null [map] = no time map (the field is absent).
     */
    fun encode(map: ClipTimeMap?, previous: JsonValue? = null): JsonValue? {
        map ?: return null
        val unknown = (previous as? JsonValue.Obj)?.fields?.filterKeys { it !in KNOWN }.orEmpty()
        val f = LinkedHashMap<String, JsonValue>()
        f["v"] = JsonValue.Num.of(VERSION)
        f["segments"] = JsonValue.Arr(map.segments.map { encodeSegment(it) })
        f["reverse"] = JsonValue.Bool(map.reverse)
        f["interp"] = JsonValue.Str(map.frameInterp.wire)
        f["audio"] = JsonValue.Str(map.audio.wire)
        f.putAll(unknown)
        return JsonValue.Obj(f)
    }

    private fun segment(row: JsonValue): SpeedSegment? {
        val o = row as? JsonValue.Obj ?: return null
        val d = number(o["d"]) ?: return null
        return when ((o["type"] as? JsonValue.Str)?.value) {
            "constant" -> SpeedSegment.Constant(d, number(o["speed"]) ?: return null)
            "ramp" -> SpeedSegment.Ramp(
                d,
                number(o["from"]) ?: return null,
                number(o["to"]) ?: return null,
                RampCurve.fromWire((o["curve"] as? JsonValue.Str)?.value) ?: return null,
                // WP 4.2: the optional window (absent = the whole ramp).
                if (o["p0"] == null) 0.0 else number(o["p0"]) ?: return null,
                if (o["p1"] == null) 1.0 else number(o["p1"]) ?: return null,
            )
            "freeze" -> SpeedSegment.Freeze(d)
            else -> null
        }
    }

    private fun encodeSegment(s: SpeedSegment): JsonValue {
        val f = LinkedHashMap<String, JsonValue>()
        when (s) {
            is SpeedSegment.Constant -> {
                f["type"] = JsonValue.Str("constant")
                f["d"] = JsonValue.Num.of(s.durationFrames)
                f["speed"] = JsonValue.Num.of(s.speed)
            }
            is SpeedSegment.Ramp -> {
                f["type"] = JsonValue.Str("ramp")
                f["d"] = JsonValue.Num.of(s.durationFrames)
                f["from"] = JsonValue.Num.of(s.from)
                f["to"] = JsonValue.Num.of(s.to)
                f["curve"] = JsonValue.Str(s.curve.wire)
                if (s.isWindowed) {
                    f["p0"] = JsonValue.Num.of(s.phaseStart)
                    f["p1"] = JsonValue.Num.of(s.phaseEnd)
                }
            }
            is SpeedSegment.Freeze -> {
                f["type"] = JsonValue.Str("freeze")
                f["d"] = JsonValue.Num.of(s.durationFrames)
            }
        }
        return JsonValue.Obj(f)
    }

    private fun number(v: JsonValue?): Double? =
        (v as? JsonValue.Num)?.asDouble()?.takeIf { it.isFinite() }
}
