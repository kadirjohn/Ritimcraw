package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.timeline.AudioRetime
import com.ritim.ritimcraw.data.timeline.ClipKind
import com.ritim.ritimcraw.data.timeline.ClipTimeMap
import com.ritim.ritimcraw.data.timeline.StillClips
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TrackKind
import com.ritim.ritimcraw.data.timeline.FrameInterp
import com.ritim.ritimcraw.data.timeline.RampCurve
import com.ritim.ritimcraw.data.timeline.RetimeAudio
import com.ritim.ritimcraw.data.timeline.RetimeOps
import com.ritim.ritimcraw.data.timeline.SpeedSegment
import com.ritim.ritimcraw.data.timeline.TimeMapMath
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/**
 * WP 4.6: the speed sheet's DRAFT and its conversion to a [ClipTimeMap]
 * (pure, JVM-testable; the composable is SpeedSheet).
 *
 * The draft describes the SHAPE of the speed curve, not its length: moving
 * pieces carry a [Seg.Move.weight] (their share of the clip's MOVING
 * timeline time) and freezes a fixed length in frames. [toTimeMap] solves
 * the moving length so the map consumes exactly the clip's source
 * (L = rate x Dm, rate = the weighted mean speed), and
 * [RetimeOps.setTimeMap] then fits it to whole frames. A draft that plays
 * 1x forward with the default options is NO map (null): an untouched clip
 * stays bit-identical.
 *
 * The Constant tab reuses the same segment list with every moving piece at
 * one speed (freezes are kept where they are), so both tabs share one
 * conversion.
 */
object SpeedSheetModel {

    const val MIN_SPEED = 0.1
    const val MAX_SPEED = 8.0

    /** The Constant tab's preset chips. */
    val PRESETS = listOf(0.25, 0.5, 1.0, 1.5, 2.0, 4.0)

    /** A segment never gets thinner than this share of the moving time when a boundary is dragged. */
    const val MIN_WEIGHT = 0.05

    private const val TINY = 1e-9

    /** True when [clip] can carry a time map from this UI: a non-still video clip with a source on a video track. */
    fun canRetime(project: TimelineProject, clip: TimelineClip): Boolean =
        clip.kind == ClipKind.VIDEO && clip.sourceId != null && !StillClips.isStill(clip) &&
            project.track(clip.trackId)?.kind == TrackKind.VIDEO

    enum class Tab { CONSTANT, RAMP }

    enum class RampPreset { SPEED_UP, SLOW_DOWN, BULLET }

    /** One piece of the drafted curve. */
    sealed interface Seg {
        /**
         * A moving piece: [weight] = its share of the moving time, speed
         * [from] -> [to] eased by [curve]. [p0]/[p1] keep a windowed ramp
         * (a split piece of a SMOOTH ramp) exactly as the clip had it.
         */
        data class Move(
            val weight: Double,
            val from: Double,
            val to: Double,
            val curve: RampCurve = RampCurve.SMOOTH,
            val p0: Double = 0.0,
            val p1: Double = 1.0,
        ) : Seg {
            val constant: Boolean get() = from == to

            /** Speed at [x] (0..1) of this piece. */
            fun speedAt(x: Double): Double {
                if (constant) return from
                val r = SpeedSegment.Ramp(1.0, from, to, curve, p0, p1)
                return r.speedAtPhase(p0 + (p1 - p0) * x)
            }
        }

        /** A freeze of [frames] timeline frames (speed 0). */
        data class Hold(val frames: Double) : Seg
    }

    data class Draft(
        val tab: Tab = Tab.CONSTANT,
        /** The Constant tab's speed. */
        val speed: Double = 1.0,
        /** The Ramp tab's segments (always at least one [Seg.Move]). */
        val segments: List<Seg> = listOf(Seg.Move(1.0, 1.0, 1.0, RampCurve.LINEAR)),
        val reverse: Boolean = false,
        val blend: Boolean = false,
        val audio: AudioRetime = AudioRetime.PRESERVE_PITCH,
        val ripple: Boolean = true,
    )

    // ------------------------------------------------------------------ map <-> draft

    /** The draft a clip carrying [map] (null = plays 1x) opens with. */
    fun fromMap(map: ClipTimeMap?, ripple: Boolean): Draft {
        if (map == null) return Draft(ripple = ripple)
        val moving = map.segments.filter { it !is SpeedSegment.Freeze }.sumOf { it.durationFrames }
        val segs = map.segments.map { s ->
            when (s) {
                is SpeedSegment.Freeze -> Seg.Hold(s.durationFrames)
                is SpeedSegment.Constant -> Seg.Move(s.durationFrames / moving, s.speed, s.speed, RampCurve.LINEAR)
                is SpeedSegment.Ramp -> Seg.Move(s.durationFrames / moving, s.from, s.to, s.curve, s.phaseStart, s.phaseEnd)
            }
        }.let { if (it.none { s -> s is Seg.Move }) it + Seg.Move(1.0, 1.0, 1.0, RampCurve.LINEAR) else it }
        val moves = segs.filterIsInstance<Seg.Move>()
        val oneSpeed = moves.all { it.constant && it.from == moves.first().from }
        return Draft(
            tab = if (oneSpeed) Tab.CONSTANT else Tab.RAMP,
            speed = clampSpeed(moves.first().from),
            segments = segs,
            reverse = map.reverse,
            blend = map.frameInterp == FrameInterp.BLEND,
            audio = map.audio,
            ripple = ripple,
        )
    }

    /** The segment list the draft's ACTIVE tab plays. */
    fun activeSegments(d: Draft): List<Seg> {
        if (d.tab == Tab.RAMP) return d.segments
        // Constant: every moving piece at one speed; adjacent moving pieces merge.
        val out = ArrayList<Seg>()
        for (s in d.segments) {
            val last = out.lastOrNull()
            out += when {
                s is Seg.Hold -> s
                last is Seg.Move -> {
                    out.removeAt(out.lastIndex)
                    Seg.Move(last.weight + (s as Seg.Move).weight, d.speed, d.speed, RampCurve.LINEAR)
                }
                else -> Seg.Move((s as Seg.Move).weight, d.speed, d.speed, RampCurve.LINEAR)
            }
        }
        if (out.none { it is Seg.Move }) out += Seg.Move(1.0, d.speed, d.speed, RampCurve.LINEAR)
        return normalized(out)
    }

    /**
     * The draft as the clip's time map for a clip consuming [consumed] source
     * frames; null = no map (1x forward, default options) or nothing to play.
     */
    fun toTimeMap(d: Draft, consumed: Double): ClipTimeMap? {
        val segs = activeSegments(d)
        val identity = segs.all { it is Seg.Move && it.constant && it.from == 1.0 } &&
            !d.reverse && !d.blend && d.audio == AudioRetime.PRESERVE_PITCH
        if (identity || !(consumed > 0.0)) return null
        val rate = segs.sumOf { if (it is Seg.Move) it.weight * unitConsumption(it) else 0.0 }
        if (!(rate > 0.0)) return null
        val dm = consumed / rate
        val out = segs.mapNotNull { s ->
            when (s) {
                is Seg.Hold -> SpeedSegment.Freeze(s.frames)
                is Seg.Move -> {
                    val len = s.weight * dm
                    when {
                        len <= TINY -> null
                        s.constant -> SpeedSegment.Constant(len, s.from)
                        else -> SpeedSegment.Ramp(len, s.from, s.to, s.curve, s.p0, s.p1)
                    }
                }
            }
        }
        return ClipTimeMap(
            segments = out,
            reverse = d.reverse,
            frameInterp = if (d.blend) FrameInterp.BLEND else FrameInterp.NEAREST,
            audio = d.audio,
        )
    }

    /** Source a moving piece consumes per frame of its own (its mean speed). */
    private fun unitConsumption(s: Seg.Move): Double {
        if (s.constant) return s.from
        val seg = SpeedSegment.Ramp(1.0, s.from, s.to, s.curve, s.p0, s.p1)
        return TimeMapMath.Table(ClipTimeMap(listOf(seg))).totalConsumed
    }

    /** The timeline length (frames) of each active segment for a clip consuming [consumed]; empty = none. */
    fun segmentFrames(d: Draft, consumed: Double): List<Double> {
        val segs = activeSegments(d)
        val rate = segs.sumOf { if (it is Seg.Move) it.weight * unitConsumption(it) else 0.0 }
        if (!(consumed > 0.0) || !(rate > 0.0)) return emptyList()
        val dm = consumed / rate
        return segs.map { if (it is Seg.Hold) it.frames else (it as Seg.Move).weight * dm }
    }

    /** The whole-frame timeline length the clip would get (what [RetimeOps.setTimeMap] fits to). */
    fun resultFrames(d: Draft, consumed: Double): Double {
        val map = toTimeMap(d, consumed) ?: return maxOf(1.0, kotlin.math.floor(consumed + 1e-6))
        return RetimeOps.fitToConsumption(map, consumed).second
    }

    /** True when Preserve pitch cannot run for this draft (outside 0.25x-4x: the audio is muted, WP 4.3). */
    fun pitchWarning(d: Draft, consumed: Double): Boolean {
        val map = toTimeMap(d, consumed) ?: return false
        return map.audio == AudioRetime.PRESERVE_PITCH && RetimeAudio.pitchOutOfRange(map)
    }

    // ------------------------------------------------------------------ editing

    /** The Ramp tab's presets (Speed up 1->3, Slow down 3->1, Bullet 1->0.2 hold->1). */
    fun preset(p: RampPreset): List<Seg> = when (p) {
        RampPreset.SPEED_UP -> listOf(Seg.Move(1.0, 1.0, 3.0))
        RampPreset.SLOW_DOWN -> listOf(Seg.Move(1.0, 3.0, 1.0))
        RampPreset.BULLET -> listOf(
            Seg.Move(0.3, 1.0, 0.2),
            Seg.Move(0.4, 0.2, 0.2, RampCurve.LINEAR),
            Seg.Move(0.3, 0.2, 1.0),
        )
    }

    /** True when the boundary after segment [i] can be dragged (both sides move). */
    fun draggable(segs: List<Seg>, i: Int): Boolean =
        i in 0 until segs.lastIndex && segs[i] is Seg.Move && segs[i + 1] is Seg.Move

    /** Moves the boundary after segment [i] by [deltaWeight] of the moving time (clamped). */
    fun moveBoundary(segs: List<Seg>, i: Int, deltaWeight: Double): List<Seg> {
        if (!draggable(segs, i)) return segs
        val a = segs[i] as Seg.Move
        val b = segs[i + 1] as Seg.Move
        val dw = deltaWeight.coerceIn(MIN_WEIGHT - a.weight, b.weight - MIN_WEIGHT)
        if (abs(dw) < TINY) return segs
        return segs.toMutableList().also {
            it[i] = a.copy(weight = a.weight + dw)
            it[i + 1] = b.copy(weight = b.weight - dw)
        }
    }

    /**
     * Sets segment [i]'s start ([end] = false) or end speed to [v]; the
     * neighbouring moving piece's touching speed follows so the curve stays
     * continuous. A window is dropped (the piece becomes a plain ramp).
     */
    fun setSpeed(segs: List<Seg>, i: Int, end: Boolean, v: Double): List<Seg> {
        val s = segs.getOrNull(i) as? Seg.Move ?: return segs
        val c = clampSpeed(v)
        val out = segs.toMutableList()
        out[i] = plain(if (end) s.copy(to = c) else s.copy(from = c))
        val n = if (end) i + 1 else i - 1
        (out.getOrNull(n) as? Seg.Move)?.let { out[n] = plain(if (end) it.copy(from = c) else it.copy(to = c)) }
        return out
    }

    /** Splits moving segment [i] in two halves (the curve's midpoint speed between them). */
    fun splitSegment(segs: List<Seg>, i: Int): List<Seg> {
        val s = segs.getOrNull(i) as? Seg.Move ?: return segs
        if (s.weight < 2 * MIN_WEIGHT) return segs
        val mid = s.speedAt(0.5)
        val w = s.weight / 2
        val left = if (s.constant) s.copy(weight = w) else Seg.Move(w, s.from, mid, s.curve)
        val right = if (s.constant) s.copy(weight = w) else Seg.Move(w, mid, s.to, s.curve)
        return segs.toMutableList().also {
            it[i] = left
            it.add(i + 1, right)
        }
    }

    /** Removes segment [i] (a hold, or a moving piece when another remains); its time goes to the neighbour. */
    fun removeSegment(segs: List<Seg>, i: Int): List<Seg> {
        val s = segs.getOrNull(i) ?: return segs
        if (s is Seg.Move && segs.count { it is Seg.Move } <= 1) return segs
        val out = segs.toMutableList()
        out.removeAt(i)
        return normalized(out)
    }

    /** Moving weights rescaled to sum 1. */
    private fun normalized(segs: List<Seg>): List<Seg> {
        val sum = segs.sumOf { (it as? Seg.Move)?.weight ?: 0.0 }
        if (!(sum > 0.0) || abs(sum - 1.0) < TINY) return segs
        return segs.map { if (it is Seg.Move) it.copy(weight = it.weight / sum) else it }
    }

    private fun plain(s: Seg.Move): Seg.Move = if (s.p0 == 0.0 && s.p1 == 1.0) s else s.copy(p0 = 0.0, p1 = 1.0)

    fun clampSpeed(v: Double): Double = if (v.isFinite()) v.coerceIn(MIN_SPEED, MAX_SPEED) else 1.0

    // ------------------------------------------------------------------ log slider

    /** Slider position 0..1 -> speed on a log scale 0.1x..8x (snapped to 2 decimals). */
    fun sliderToSpeed(u: Float): Double {
        val v = exp(ln(MIN_SPEED) + (ln(MAX_SPEED) - ln(MIN_SPEED)) * u.toDouble().coerceIn(0.0, 1.0))
        return clampSpeed(Math.round(v * 100.0) / 100.0)
    }

    fun speedToSlider(v: Double): Float =
        ((ln(clampSpeed(v)) - ln(MIN_SPEED)) / (ln(MAX_SPEED) - ln(MIN_SPEED))).toFloat()

    /** [v] for display: up to two decimals, no trailing zeros ("2", "1.5", "0.25"). */
    fun formatSpeed(v: Double, locale: Locale = Locale.getDefault()): String =
        DecimalFormat("0.##", DecimalFormatSymbols.getInstance(locale)).format(v)
}

/**
 * WP 4.6: the clip-body badges of a retimed clip: [speed] (a single
 * non-1x speed, drawn as "2×"), a ramp mark, a reverse arrow and a freeze
 * mark. [NONE] for a clip without a readable map.
 */
data class SpeedBadges(val speed: Double?, val ramp: Boolean, val reverse: Boolean, val freeze: Boolean) {
    val any: Boolean get() = speed != null || ramp || reverse || freeze

    companion object {
        val NONE = SpeedBadges(null, ramp = false, reverse = false, freeze = false)

        fun of(map: ClipTimeMap?): SpeedBadges {
            map ?: return NONE
            val moving = map.segments.filter { it !is SpeedSegment.Freeze }
            val speeds = moving.map { (it as? SpeedSegment.Constant)?.speed }
            val ramp = moving.any { it is SpeedSegment.Ramp } || speeds.distinct().size > 1
            val one = if (!ramp) speeds.firstOrNull()?.takeIf { it != 1.0 } else null
            return SpeedBadges(
                speed = one,
                ramp = ramp,
                reverse = map.reverse,
                freeze = map.segments.any { it is SpeedSegment.Freeze },
            )
        }
    }
}
