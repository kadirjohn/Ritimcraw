package com.ritim.ritimcraw.data.timeline

import kotlin.math.ceil
import kotlin.math.floor

/**
 * The pure math of a [ClipTimeMap] (plan WP 4.1, D5). Units: clip-local
 * timeline time t in project frames (0 = the clip's first frame), consumed
 * source s in project-grid frames counted from `sourceRange.start`.
 *
 * Per segment (τ = time into the segment, d = its duration):
 *  - Constant v:          Δs(τ) = v·τ
 *  - Ramp a→b LINEAR:     Δs(τ) = a·τ + (b-a)·τ²/(2d)
 *  - Ramp a→b SMOOTH:     x = τ/d, Δs(τ) = a·τ + (b-a)·d·(x³ - x⁴/2)   (speed = smoothstep)
 *  - Freeze:              Δs = 0
 * The segment-start sums (T_k, S_k) are precomputed once ([Table]), so a
 * lookup is one binary search plus one closed form — no per-frame
 * accumulation, hence no drift over long clips.
 *
 * SAMPLING (D5): output frame k is sampled at its CENTRE, tc = k + 0.5.
 * Forward: pos = s(tc) - 0.5. Reverse: pos = (L - s(tc)) - 0.5, L = s(D).
 * v = 1 gives pos = k exactly (the identity mapping, bit for bit).
 *
 * EDGE EXTENSION (transition handles): for t < 0 or t > the segments' total,
 * s continues linearly at the first / last segment's edge speed (0 for a
 * freeze edge).
 */
object TimeMapMath {

    /** Tie-break for nearest rounding: a position a hair under .5 from float error still rounds up. */
    const val EPS = 1e-9

    /** The precomputed segment table of one map. */
    class Table(val map: ClipTimeMap) {
        private val segs = map.segments
        private val n = segs.size

        /** T_k: segment k's start time; [n] = the total duration. */
        private val starts = DoubleArray(n + 1)

        /** S_k: source consumed before segment k; [n] = the total consumption. */
        private val consumedAt = DoubleArray(n + 1)

        init {
            for (i in 0 until n) {
                val d = segs[i].durationFrames
                starts[i + 1] = starts[i] + d
                consumedAt[i + 1] = consumedAt[i] + delta(segs[i], d)
            }
        }

        /** The segments' total timeline duration. */
        val duration: Double get() = starts[n]

        /** Total source consumed over [duration]. */
        val totalConsumed: Double get() = consumedAt[n]

        /** s(t): source consumed by clip-local time [t] (edge-extended outside the segments). */
        fun s(t: Double): Double {
            if (t <= 0.0) return if (t == 0.0) 0.0 else segs[0].startSpeed * t
            if (t >= duration) return consumedAt[n] + segs[n - 1].endSpeed * (t - duration)
            val i = segmentAt(t)
            return consumedAt[i] + delta(segs[i], t - starts[i])
        }

        /** Playback speed at [t] (edge speeds outside the segments). */
        fun speedAt(t: Double): Double {
            if (t <= 0.0) return segs[0].startSpeed
            if (t >= duration) return segs[n - 1].endSpeed
            val i = segmentAt(t)
            return speed(segs[i], t - starts[i])
        }

        /**
         * The inverse, t(s): the FIRST clip-local time at which [consumed]
         * source has been used (a freeze answers its start). Bisection over the
         * one monotone segment that reaches [consumed] (60 steps), linear
         * edge extension outside.
         */
        fun timeAt(consumed: Double): Double {
            if (consumed <= 0.0) {
                val v0 = segs[0].startSpeed
                return if (consumed < 0.0 && v0 > 0.0) consumed / v0 else 0.0
            }
            if (consumed > consumedAt[n]) {
                val v1 = segs[n - 1].endSpeed
                return if (v1 > 0.0) duration + (consumed - consumedAt[n]) / v1 else duration
            }
            // First segment whose end reaches the target.
            var lo = 0
            var hi = n - 1
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (consumedAt[mid + 1] >= consumed) hi = mid else lo = mid + 1
            }
            var a = starts[lo]
            var b = starts[lo + 1]
            repeat(60) {
                val m = (a + b) * 0.5
                if (s(m) >= consumed) b = m else a = m
            }
            return b
        }

        /** Largest i with starts[i] <= t (t inside (0, duration)). */
        private fun segmentAt(t: Double): Int {
            var lo = 0
            var hi = n - 1
            while (lo < hi) {
                val mid = (lo + hi + 1) ushr 1
                if (starts[mid] <= t) lo = mid else hi = mid - 1
            }
            return lo
        }
    }

    /** Source consumed [tau] frames into [seg] (the closed forms in the object KDoc). */
    fun delta(seg: SpeedSegment, tau: Double): Double = when (seg) {
        is SpeedSegment.Constant -> seg.speed * tau
        is SpeedSegment.Freeze -> 0.0
        is SpeedSegment.Ramp ->
            if (!seg.isWindowed) {
                rampDelta(seg.from, seg.to, seg.durationFrames, seg.curve, tau)
            } else {
                // WP 4.2: a window of the parent ramp (parent length P = d / (p1 - p0)):
                // the consumption between the window's start and tau into it.
                val p = seg.durationFrames / (seg.phaseEnd - seg.phaseStart)
                val u0 = seg.phaseStart * p
                rampDelta(seg.from, seg.to, p, seg.curve, u0 + tau) - rampDelta(seg.from, seg.to, p, seg.curve, u0)
            }
    }

    /** The full ramp a→b over [d]: consumption [tau] into it (the closed forms above). */
    private fun rampDelta(a: Double, b: Double, d: Double, curve: RampCurve, tau: Double): Double = when (curve) {
        RampCurve.LINEAR -> a * tau + (b - a) * tau * tau / (2.0 * d)
        RampCurve.SMOOTH -> {
            val x = tau / d
            a * tau + (b - a) * d * (x * x * x - x * x * x * x / 2.0)
        }
    }

    /** Speed [tau] frames into [seg]. */
    fun speed(seg: SpeedSegment, tau: Double): Double = when (seg) {
        is SpeedSegment.Constant -> seg.speed
        is SpeedSegment.Freeze -> 0.0
        is SpeedSegment.Ramp -> {
            val f = (tau / seg.durationFrames).coerceIn(0.0, 1.0)
            val x = if (seg.isWindowed) seg.phaseStart + (seg.phaseEnd - seg.phaseStart) * f else f
            seg.speedAtPhase(x)
        }
    }

    /** L = s(D): the source a clip of timeline duration [clipDuration] consumes under [map]. */
    fun consumed(map: ClipTimeMap, clipDuration: Double): Double = Table(map).s(clipDuration)

    /**
     * The centre-sampled position (project grid, relative to
     * `sourceRange.start`) of clip-local output frame [k] — the D5 rule.
     */
    fun position(table: Table, total: Double, k: Int): Double {
        val c = table.s(k + 0.5)
        return if (table.map.reverse) (total - c) - 0.5 else c - 0.5
    }

    /**
     * The nearest project-grid frame (relative to `sourceRange.start`) for
     * each of the clip's [durationFrames] output frames:
     * floor(pos + 0.5 + [EPS]) clamped to [0, ⌈L⌉ - 1].
     */
    fun nearestFrames(map: ClipTimeMap, durationFrames: Int): IntArray {
        val table = Table(map)
        val total = table.s(durationFrames.toDouble())
        val last = maxOf(0, ceil(total - EPS).toInt() - 1)
        return IntArray(durationFrames) { k ->
            floor(position(table, total, k) + 0.5 + EPS).toInt().coerceIn(0, last)
        }
    }
}

/**
 * One time-mapped clip's per-frame source sampler: the clip's [map] over its
 * timeline duration, turned into SOURCE frame indices through the shared
 * [SourceGridMap] (the plans' one conversion). Indices stay inside the
 * source frames the clip's consumed range covers.
 */
class ClipTimeSampler(
    val map: ClipTimeMap,
    /** The clip's timeline duration D (project frames). */
    private val clipDuration: Double,
    /** The clip's `sourceRange.start` (project grid). */
    private val sourceStart: Double,
    private val grid: SourceGridMap,
) {
    private val table = TimeMapMath.Table(map)

    /** L = s(D): source consumed by the clip (project grid). */
    val consumed: Double = table.s(clipDuration)

    private val covered = grid.coveredFrames(sourceStart, consumed)

    /** Centre-sampled project-grid position of clip-local output frame [k] (relative to sourceRange.start). */
    fun position(k: Int): Double = TimeMapMath.position(table, consumed, k)

    /** The nearest source frame for clip-local output frame [k]. */
    fun nearest(k: Int): Int =
        grid.sourceFrameAt(sourceStart + position(k) + TimeMapMath.EPS).coerceIn(covered)

    /** Nearest source frames for clip-local frames [from, from + count). */
    fun nearestFrames(from: Int, count: Int): IntArray = IntArray(count) { nearest(from + it) }

    /**
     * Blend samples for clip-local frames [from, from + count), on the
     * source's own grid: a = floor(p), w = p - a, b = min(a + 1, last covered).
     * w snaps to 0 within [TimeMapMath.EPS]; at the covered edges the pair
     * collapses to one frame with w = 0 (never mixes outside the clip).
     */
    fun blend(from: Int, count: Int): FrameSamples.Blend {
        val a = IntArray(count)
        val b = IntArray(count)
        val w = FloatArray(count)
        for (i in 0 until count) {
            val p = grid.sourcePosAt(sourceStart + position(from + i))
            var fa = floor(p + TimeMapMath.EPS).toInt()
            var fw = p - fa
            if (fw < TimeMapMath.EPS) fw = 0.0
            if (fa < covered.first) { fa = covered.first; fw = 0.0 }
            if (fa >= covered.last) { fa = covered.last; fw = 0.0 }
            a[i] = fa
            b[i] = minOf(fa + 1, covered.last)
            w[i] = if (b[i] == fa) 0f else fw.toFloat()
        }
        return FrameSamples.Blend(a, b, w)
    }

    /**
     * WP 2.1 (transition handles): the nearest source frame for clip-local
     * frame [k] that may lie OUTSIDE the clip — [nearest] inside it, the
     * time map's edge extension outside, clamped only to the source's real
     * frames (so a source that runs out holds its edge frame).
     */
    fun handleNearest(k: Int): Int =
        if (k >= 0 && k < clipDuration) nearest(k)
        else grid.sourceFrameAt(sourceStart + position(k) + TimeMapMath.EPS)

    /**
     * [samples] for clip-local frames [from, from + count) that may reach past
     * the clip's edges (transition handles). Frames outside the clip are
     * single source frames (a blend side gets weight 0 there).
     */
    fun handleSamples(from: Int, count: Int): FrameSamples {
        val inside = { k: Int -> k >= 0 && k < clipDuration }
        return when (map.frameInterp) {
            FrameInterp.NEAREST -> FrameSamples.Nearest(IntArray(count) { handleNearest(from + it) })
            FrameInterp.BLEND -> {
                val a = IntArray(count)
                val b = IntArray(count)
                val w = FloatArray(count)
                for (i in 0 until count) {
                    val k = from + i
                    if (inside(k)) {
                        val one = blend(k, 1)
                        a[i] = one.a[0]; b[i] = one.b[0]; w[i] = one.w[0]
                    } else {
                        val f = handleNearest(k)
                        a[i] = f; b[i] = f; w[i] = 0f
                    }
                }
                FrameSamples.Blend(a, b, w)
            }
        }
    }

    /** The samples [map.frameInterp] asks for over clip-local frames [from, from + count). */
    fun samples(from: Int, count: Int): FrameSamples = when (map.frameInterp) {
        FrameInterp.NEAREST -> FrameSamples.Nearest(nearestFrames(from, count))
        FrameInterp.BLEND -> blend(from, count)
    }

    /**
     * The first clip-local time showing source offset [sourceOffset]
     * (project grid, from `sourceRange.start`), reverse-aware.
     */
    fun timeAt(sourceOffset: Double): Double =
        table.timeAt(if (map.reverse) consumed - sourceOffset else sourceOffset)

    companion object {
        /** A sampler for [clip] when it carries a readable time map, else null (plain identity mapping). */
        fun forClip(clip: TimelineClip, grid: SourceGridMap): ClipTimeSampler? {
            val map = ClipTimeMapWire.decode(clip.timeMap) ?: return null
            return ClipTimeSampler(map, clip.timelineRange.duration, clip.sourceRange.start, grid)
        }
    }
}
