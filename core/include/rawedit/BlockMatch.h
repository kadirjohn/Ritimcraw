// rawedit::bm — block-matching primitives shared by the temporal NR stage
// (Temporal.cpp) and the RAW frame stack (Stack.cpp), feature-expansion
// WP 10.1.
//
// What lives here:
//   - PlaneView: a read-only row-major float plane (stride = width).
//   - blockSad: the edge-replicated, step-sampled SAD kernel with an
//     optional mean offset. This is the EXACT scalar kernel Temporal used
//     inline before the split (same expression, same loop order); Temporal
//     pins it bit for bit through its golden checksums and A/B tests. Do not
//     vectorize or reorder it.
//   - scanWindow / searchArgmin: the exhaustive integer search in the
//     Temporal convention (centre first, raster order, a candidate displaces
//     the incumbent only when STRICTLY better).
//   - fbConsistent: the forward/backward consistency criterion
//     (|fwd + bwd| <= tol per axis).
//   - tileCost / searchBiased / parabolaOffset: the stack's fine/coarse
//     tile search — SAD or SSD (NEON on interior tiles), a noise-band tie
//     rule that keeps the candidate closest to the prediction, and the
//     per-axis parabola sub-pixel fit.
//   - GaussPyramid: the 5-tap [1 4 6 4 1]/16 separable Gaussian pyramid,
//     2x decimation per level, edge-clamped, row-parallel.
//
// Temporal's 1/8 CFA luma proxy (buildLumaProxy) stays in Temporal: it is
// CFA-specific and part of Temporal's own frozen contract; the stack builds
// its own half-res green proxy and feeds it to GaussPyramid.

#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <vector>

namespace rawedit {
namespace bm {

struct PlaneView {
    const float* v = nullptr;
    uint32_t w = 0;
    uint32_t h = 0;
};

// SAD of the size x size block of `a` at origin (ax, ay) against `b`
// shifted by (dx, dy), sampled every `step` pixels on both axes. The block
// of `a` must lie inside `a` (no clamping on `a`); `b` samples are
// edge-replicated. meanOffset is subtracted from every difference before
// the absolute value (0 = plain SAD; x - 0.0f is exact, so a zero offset
// is bit-identical to the plain form).
inline float blockSad(const PlaneView& a, const PlaneView& b,
                      uint32_t ax, uint32_t ay, int size, int step,
                      int dx, int dy, float meanOffset = 0.0f) {
    float sad = 0.0f;
    for (int y = 0; y < size; y += step) {
        int sy = static_cast<int>(ay) + y + dy;
        sy = std::min(std::max(sy, 0), static_cast<int>(b.h) - 1);
        const float* aRow = &a.v[static_cast<size_t>(ay + y) * a.w + ax];
        const float* bRow = &b.v[static_cast<size_t>(sy) * b.w];
        for (int x = 0; x < size; x += step) {
            int sx = static_cast<int>(ax) + x + dx;
            sx = std::min(std::max(sx, 0), static_cast<int>(b.w) - 1);
            sad += std::fabs((aRow[x] - bRow[sx]) - meanOffset);
        }
    }
    return sad;
}

struct IntMatch {
    int dx = 0;
    int dy = 0;
    float cost = 0.0f;
};

// Scans the (2r+1)^2 window around (cx, cy) in raster order, skipping the
// centre itself, and replaces `best` only on a STRICTLY lower cost. The
// caller seeds `best` (normally with the centre's cost) — the Temporal
// convention: ties keep the earlier candidate, the centre first.
template <class Cost>
inline void scanWindow(Cost&& cost, int cx, int cy, int radius, IntMatch& best) {
    for (int dy = -radius; dy <= radius; ++dy) {
        for (int dx = -radius; dx <= radius; ++dx) {
            if (dx == 0 && dy == 0)
                continue;
            const float c = cost(cx + dx, cy + dy);
            if (c < best.cost) {
                best.cost = c;
                best.dx = cx + dx;
                best.dy = cy + dy;
            }
        }
    }
}

// Exhaustive argmin: the centre first, then scanWindow.
template <class Cost>
inline IntMatch searchArgmin(Cost&& cost, int cx, int cy, int radius) {
    IntMatch best;
    best.dx = cx;
    best.dy = cy;
    best.cost = cost(cx, cy);
    scanWindow(cost, cx, cy, radius, best);
    return best;
}

// Forward/backward consistency: a forward vector and the backward vector
// found from its target agree when they cancel to within tol per axis.
inline bool fbConsistent(int fwdDx, int fwdDy, int bwdDx, int bwdDy, int tol) {
    return std::abs(fwdDx + bwdDx) <= tol && std::abs(fwdDy + bwdDy) <= tol;
}

// ---- stack tile search ----

enum class Metric { Sad, Ssd };

// Full-sampling tile cost (sum over size x size) of `a` at (ax, ay) vs `b`
// shifted by (dx, dy). Interior tiles (the shifted block fully inside `b`)
// run a vectorized path (NEON when available); edge tiles fall back to the
// edge-replicated scalar loop. Not bit-pinned (reduction order differs from
// blockSad); used by the stack only.
float tileCost(const PlaneView& a, const PlaneView& b, uint32_t ax, uint32_t ay,
               int size, int dx, int dy, Metric metric);

// Noise-band biased search over the (2r+1)^2 window around (cx, cy):
// every cost is evaluated (written to costsOut[(dy+r)*(2r+1) + (dx+r)] when
// non-null), the minimum found, and among the candidates within `tol` of the
// minimum the one CLOSEST to the centre wins (squared distance, raster order
// on ties). Inside the band the candidates are statistically equivalent
// under the noise model; the prediction-closest one cannot invent motion in
// flat or noisy content.
template <class Cost>
inline IntMatch searchBiased(Cost&& cost, int cx, int cy, int radius, float tol,
                             float* costsOut) {
    const int side = 2 * radius + 1;
    float local[17 * 17];
    float* costs = costsOut;
    std::vector<float> heap;
    if (!costs) {
        if (side <= 17) {
            costs = local;
        } else {
            heap.resize(static_cast<size_t>(side) * side);
            costs = heap.data();
        }
    }
    float minCost = 0.0f;
    bool first = true;
    for (int dy = -radius; dy <= radius; ++dy) {
        for (int dx = -radius; dx <= radius; ++dx) {
            const float c = cost(cx + dx, cy + dy);
            costs[(dy + radius) * side + (dx + radius)] = c;
            if (first || c < minCost) {
                minCost = c;
                first = false;
            }
        }
    }
    IntMatch best;
    best.dx = cx;
    best.dy = cy;
    best.cost = costs[radius * side + radius];
    int bestN2 = -1;
    const float limit = minCost + (tol > 0.0f ? tol : 0.0f);
    for (int dy = -radius; dy <= radius; ++dy) {
        for (int dx = -radius; dx <= radius; ++dx) {
            const float c = costs[(dy + radius) * side + (dx + radius)];
            if (c > limit)
                continue;
            const int n2 = dx * dx + dy * dy;
            if (bestN2 < 0 || n2 < bestN2) {
                bestN2 = n2;
                best.dx = cx + dx;
                best.dy = cy + dy;
                best.cost = c;
            }
        }
    }
    return best;
}

// Parabola through (-1, cm), (0, c0), (+1, cp): the vertex offset, clamped
// to [-0.5, 0.5]; 0 when the curvature is not positive (no minimum).
inline float parabolaOffset(float cm, float c0, float cp) {
    const float den = cm - 2.0f * c0 + cp;
    if (!(den > 0.0f))
        return 0.0f;
    float off = 0.5f * (cm - cp) / den;
    if (off > 0.5f)
        off = 0.5f;
    if (off < -0.5f)
        off = -0.5f;
    return off;
}

// ---- Gaussian pyramid ----

struct GaussPyramid {
    std::vector<std::vector<float>> data; // level 0 = the base
    std::vector<uint32_t> w, h;

    size_t levels() const { return data.size(); }
    PlaneView level(size_t i) const {
        return PlaneView{data[i].data(), w[i], h[i]};
    }
};

// Builds up to maxLevels levels (level 0 = a copy of base). A further level
// is added only while its dims stay >= minDim on both axes. Each level is
// the previous one blurred by the separable 5-tap [1 4 6 4 1]/16 kernel
// (edge clamp) and decimated by 2 (dims (n+1)/2).
void buildGaussPyramid(const float* base, uint32_t w, uint32_t h, int maxLevels,
                       uint32_t minDim, GaussPyramid& out);

} // namespace bm
} // namespace rawedit
