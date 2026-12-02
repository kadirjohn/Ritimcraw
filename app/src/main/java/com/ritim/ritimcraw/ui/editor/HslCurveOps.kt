package com.ritim.ritimcraw.ui.editor

import com.ritim.ritimcraw.data.grade2.GradeNodeV2
import com.ritim.ritimcraw.data.grade2.HslCurveKind
import com.ritim.ritimcraw.data.grade2.HslCurveV2
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * WP 5.8 (docs/HSL_CURVES_SCOPES.md): pure edit logic for the four HSL curves (Hue vs Hue/Sat/Lum, Lum vs
 * Sat) — the Curves page's second family next to Y/R/G/B. Every function returns a new node.
 *
 * Stored shape: [HslCurveV2] points (x, y) in 0..1, x sorted, y = 0.5 neutral; EMPTY = neutral. Unlike the
 * RGB curves there are no fixed endpoints: any point can be added, dragged (between its neighbours) and
 * deleted; deleting the last point leaves the empty (neutral) curve.
 *
 * [table] mirrors core's hslCurveTable (core/src/ColorModel.cpp) step for step — Catmull-Rom tangents over
 * wrapped knots for the circular hue axis, clamped ends for Lum vs Sat — so the drawn line IS the curve the
 * engine samples.
 */
object HslCurveOps {

    const val MAX_POINTS = 16
    const val TABLE_N = 256
    private const val SNAP = 1f / 256f
    private const val HIT_RADIUS = 0.05f

    private fun snap01(v: Float): Float = ((if (v.isNaN()) 0f else v.coerceIn(0f, 1f)) / SNAP).roundToInt() * SNAP + 0f

    fun points(node: GradeNodeV2, kind: HslCurveKind): List<Pair<Float, Float>> = node.hsl(kind).points

    fun hitTest(node: GradeNodeV2, kind: HslCurveKind, x: Float, y: Float): Int {
        var best = -1
        var bestD = Float.MAX_VALUE
        points(node, kind).forEachIndexed { i, p ->
            val dx = p.first - x
            val dy = p.second - y
            val d = sqrt(dx * dx + dy * dy)
            if (d < bestD) { bestD = d; best = i }
        }
        return if (bestD <= HIT_RADIUS) best else -1
    }

    /** Adds a point (sorted in); a point on the same lattice x is moved instead; at the cap the node is unchanged. */
    fun addPoint(node: GradeNodeV2, kind: HslCurveKind, x: Float, y: Float): GradeNodeV2 {
        val pts = points(node, kind)
        val cx = snap01(x)
        val same = pts.indexOfFirst { kotlin.math.abs(it.first - cx) < SNAP / 2f }
        if (same >= 0) return setPointAt(node, kind, same, cx, y)
        if (pts.size >= MAX_POINTS) return node
        return node.withHsl(kind, HslCurveV2((pts + (cx to snap01(y))).sortedBy { it.first }))
    }

    /** Moves point [index]; x stays strictly between its neighbours so the order (and the index) never changes. */
    fun setPointAt(node: GradeNodeV2, kind: HslCurveKind, index: Int, x: Float, y: Float): GradeNodeV2 {
        val pts = points(node, kind).toMutableList()
        if (index !in pts.indices) return node
        val lo = if (index == 0) 0f else pts[index - 1].first + SNAP
        val hi = if (index == pts.size - 1) 1f else pts[index + 1].first - SNAP
        val cx = if (hi < lo) pts[index].first else snap01(x).coerceIn(lo, hi)
        pts[index] = cx + 0f to snap01(y)
        return node.withHsl(kind, HslCurveV2(pts.toList()))
    }

    fun deletePointAt(node: GradeNodeV2, kind: HslCurveKind, index: Int): GradeNodeV2 {
        val pts = points(node, kind)
        if (index !in pts.indices) return node
        return node.withHsl(kind, HslCurveV2(pts.filterIndexed { i, _ -> i != index }))
    }

    fun reset(node: GradeNodeV2, kind: HslCurveKind): GradeNodeV2 = node.withHsl(kind, HslCurveV2())

    /** One drag gesture's start snapshot (NodeCurveOps.CurveDragStart's rule: moves apply to this node). */
    data class DragStart(val node: GradeNodeV2, val index: Int, val addedPoint: Boolean)

    fun beginDrag(node: GradeNodeV2, kind: HslCurveKind, x: Float, y: Float): DragStart {
        val hit = hitTest(node, kind, x, y)
        if (hit >= 0) return DragStart(node, hit, addedPoint = false)
        val grown = addPoint(node, kind, x, y)
        val cx = snap01(x)
        val at = points(grown, kind).indexOfFirst { kotlin.math.abs(it.first - cx) < SNAP / 2f }
        return DragStart(grown, at, addedPoint = grown != node)
    }

    fun dragTo(start: DragStart, kind: HslCurveKind, x: Float, y: Float): GradeNodeV2 =
        if (start.index < 0) start.node else setPointAt(start.node, kind, start.index, x, y)

    /** core hslCurveTable, mirrored: [TABLE_N] y values; periodic x = i/N (wraps), clamped x = i/(N-1). */
    fun table(pts: List<Pair<Float, Float>>, periodic: Boolean): FloatArray {
        val out = FloatArray(TABLE_N) { HslCurveV2.NEUTRAL_Y }
        val p = pts.filter { it.first.isFinite() && it.second.isFinite() }
            .map { it.first.coerceIn(0f, 1f) to it.second.coerceIn(0f, 1f) }
            .sortedBy { it.first }
        val n = p.size
        if (n == 0) return out
        if (n == 1) return FloatArray(TABLE_N) { p[0].second }
        val xs = ArrayList<Float>(n + 4)
        val ys = ArrayList<Float>(n + 4)
        if (periodic) {
            for (k in -2 until n + 2) {
                val m = ((k % n) + n) % n
                val shift = if (k < 0) -1f else if (k >= n) 1f else 0f
                xs += p[m].first + shift
                ys += p[m].second
            }
        } else {
            for (q in p) { xs += q.first; ys += q.second }
        }
        val kn = xs.size
        val tan = FloatArray(kn) { i ->
            val a = if (i == 0) 0 else i - 1
            val b = if (i + 1 == kn) kn - 1 else i + 1
            val dx = xs[b] - xs[a]
            if (dx > 1e-6f) (ys[b] - ys[a]) / dx else 0f
        }
        for (k in 0 until TABLE_N) {
            val x = if (periodic) k.toFloat() / TABLE_N else k.toFloat() / (TABLE_N - 1)
            val v = if (!periodic && x <= xs[0]) {
                ys[0]
            } else if (!periodic && x >= xs[kn - 1]) {
                ys[kn - 1]
            } else {
                var i = 0
                while (i + 2 < kn && x >= xs[i + 1]) ++i
                val h = xs[i + 1] - xs[i]
                val t = if (h > 1e-6f) (x - xs[i]) / h else 0f
                val t2 = t * t
                val t3 = t2 * t
                (2 * t3 - 3 * t2 + 1) * ys[i] + (t3 - 2 * t2 + t) * h * tan[i] +
                    (-2 * t3 + 3 * t2) * ys[i + 1] + (t3 - t2) * h * tan[i + 1]
            }
            out[k] = if (v.isFinite()) v.coerceIn(0f, 1f) else HslCurveV2.NEUTRAL_Y
        }
        return out
    }

    /** The table at any x (for the polyline end on a periodic axis: x = 1 reads the x = 0 entry). */
    fun sample(table: FloatArray, x: Float, periodic: Boolean): Float = if (periodic) {
        val p = (x - floor(x)) * TABLE_N
        val i = p.toInt().coerceAtMost(TABLE_N - 1)
        val j = (i + 1) % TABLE_N
        table[i] + (table[j] - table[i]) * (p - i)
    } else {
        val p = x.coerceIn(0f, 1f) * (TABLE_N - 1)
        val i = p.toInt().coerceAtMost(TABLE_N - 2)
        table[i] + (table[i + 1] - table[i]) * (p - i)
    }
}
