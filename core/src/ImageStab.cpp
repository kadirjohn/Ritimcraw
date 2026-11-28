// rawedit::ImageStab — see ImageStab.h and docs/IMAGE_STAB_PLAN.md.
#include <rawedit/ImageStab.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>

namespace rawedit {

namespace {

using Clock = std::chrono::steady_clock;
double msSince(Clock::time_point t0) {
    return std::chrono::duration<double, std::milli>(Clock::now() - t0).count();
}

struct Pt {
    double x = 0.0, y = 0.0;
};

// ---- sampling -------------------------------------------------------------

// Bilinear sample with edge replication (coarse pyramid levels near the
// border still give a gradient from their interior half).
inline float sampleClamped(const std::vector<float>& a, int w, int h, double x,
                           double y) {
    if (x < 0) x = 0;
    if (y < 0) y = 0;
    if (x > w - 1) x = w - 1;
    if (y > h - 1) y = h - 1;
    const int x0 = std::min(static_cast<int>(x), w - 2 < 0 ? 0 : w - 2);
    const int y0 = std::min(static_cast<int>(y), h - 2 < 0 ? 0 : h - 2);
    const int x1 = std::min(x0 + 1, w - 1);
    const int y1 = std::min(y0 + 1, h - 1);
    const float fx = static_cast<float>(x - x0);
    const float fy = static_cast<float>(y - y0);
    const float* r0 = &a[static_cast<size_t>(y0) * w];
    const float* r1 = &a[static_cast<size_t>(y1) * w];
    const float top = r0[x0] + (r0[x1] - r0[x0]) * fx;
    const float bot = r1[x0] + (r1[x1] - r1[x0]) * fx;
    return top + (bot - top) * fy;
}

// ---- Lucas-Kanade ---------------------------------------------------------

// One level of LK. A = template level (gradients used), B = target level.
// (px, py) is the template point at THIS level; (gx, gy) the running
// displacement guess (in/out). Returns false when the patch is textureless
// (min eigenvalue below minEig) or the solve degenerates.
bool lkLevel(const ImagePyramid::Level& A, const ImagePyramid::Level& B,
             double px, double py, double& gx, double& gy, int win,
             int maxIter, double eps, double minEig, bool strictBounds) {
    const int n = win * win;
    const double half = (win - 1) * 0.5;
    float tI[32 * 32], tX[32 * 32], tY[32 * 32];
    if (win > 32) return false;
    if (strictBounds) {
        if (px - half < 0 || py - half < 0 || px + half > A.w - 1 ||
            py + half > A.h - 1)
            return false;
    }
    double gxx = 0, gxy = 0, gyy = 0;
    int k = 0;
    for (int j = 0; j < win; ++j) {
        for (int i = 0; i < win; ++i, ++k) {
            const double sx = px - half + i, sy = py - half + j;
            const float I = sampleClamped(A.img, A.w, A.h, sx, sy);
            const float X = sampleClamped(A.gx, A.w, A.h, sx, sy);
            const float Y = sampleClamped(A.gy, A.w, A.h, sx, sy);
            tI[k] = I;
            tX[k] = X;
            tY[k] = Y;
            gxx += static_cast<double>(X) * X;
            gxy += static_cast<double>(X) * Y;
            gyy += static_cast<double>(Y) * Y;
        }
    }
    gxx /= n;
    gxy /= n;
    gyy /= n;
    const double tr = gxx + gyy;
    const double det = gxx * gyy - gxy * gxy;
    const double disc = std::sqrt(std::max(0.0, tr * tr * 0.25 - det));
    if (tr * 0.5 - disc < minEig || det <= 1e-12) return false;
    for (int it = 0; it < maxIter; ++it) {
        double bx = 0, by = 0;
        k = 0;
        for (int j = 0; j < win; ++j) {
            for (int i = 0; i < win; ++i, ++k) {
                const float J = sampleClamped(B.img, B.w, B.h,
                                              px + gx - half + i,
                                              py + gy - half + j);
                const double e = static_cast<double>(J) - tI[k];
                bx += e * tX[k];
                by += e * tY[k];
            }
        }
        // d = -G^-1 b  (n cancels against the 1/n in G: use summed G).
        const double Gxx = gxx * n, Gxy = gxy * n, Gyy = gyy * n;
        const double d = Gxx * Gyy - Gxy * Gxy;
        const double dx = -(Gyy * bx - Gxy * by) / d;
        const double dy = -(-Gxy * bx + Gxx * by) / d;
        gx += dx;
        gy += dy;
        if (std::fabs(dx) < eps && std::fabs(dy) < eps) break;
        // Runaway guard: more than a window away from the template point.
        if (std::fabs(gx) > 4.0 * win || std::fabs(gy) > 4.0 * win)
            return false;
    }
    return true;
}

// Pyramidal LK, point (x, y) at level 0 of A -> displacement (gx, gy) at
// level 0 of B. (gx, gy) carries the initial guess in and the result out.
bool lkPyramid(const ImagePyramid& A, const ImagePyramid& B, double x, double y,
               double& gx, double& gy, const ImageStabOptions& o) {
    const int L = static_cast<int>(A.levels.size());
    const double minEig =
        (o.floorGradRel * A.scale) * (o.floorGradRel * A.scale);
    gx /= static_cast<double>(1 << (L - 1));
    gy /= static_cast<double>(1 << (L - 1));
    for (int l = L - 1; l >= 0; --l) {
        const double s = 1.0 / static_cast<double>(1 << l);
        // Level 0 must keep the whole window inside the frame; coarse
        // levels replicate the border so border corners still get a
        // coarse estimate.
        if (!lkLevel(A.levels[l], B.levels[l], x * s, y * s, gx, gy, o.window,
                     o.maxIter, o.iterEps, l == 0 ? minEig : minEig * 0.25,
                     l == 0))
            return false;
        if (l > 0) {
            gx *= 2.0;
            gy *= 2.0;
        }
    }
    return true;
}

// ---- corners --------------------------------------------------------------

// Shi-Tomasi: min eigenvalue of the 5x5-box-averaged structure tensor at
// level 0, then a grid pick (<= maxPerCell per cell, >= minDist apart).
std::vector<Pt> pickCorners(const ImagePyramid& P, const ImageStabOptions& o) {
    const auto& L0 = P.levels[0];
    const int w = L0.w, h = L0.h;
    const int R = 2;  // 5x5
    std::vector<float> ixx(static_cast<size_t>(w) * h), ixy(ixx.size()),
        iyy(ixx.size());
    for (size_t i = 0; i < ixx.size(); ++i) {
        const float a = L0.gx[i], b = L0.gy[i];
        ixx[i] = a * a;
        ixy[i] = a * b;
        iyy[i] = b * b;
    }
    // Separable 5x5 box sums with sliding windows (zero outside).
    auto box = [&](std::vector<float>& v) {
        std::vector<float> tmp(v.size());
        for (int y = 0; y < h; ++y) {
            const float* r = &v[static_cast<size_t>(y) * w];
            float* t = &tmp[static_cast<size_t>(y) * w];
            float s = 0;
            for (int k = 0; k <= R && k < w; ++k) s += r[k];
            for (int x = 0; x < w; ++x) {
                t[x] = s;
                if (x + R + 1 < w) s += r[x + R + 1];
                if (x - R >= 0) s -= r[x - R];
            }
        }
        std::vector<float> col(static_cast<size_t>(w), 0.0f);
        for (int k = 0; k <= R && k < h; ++k)
            for (int x = 0; x < w; ++x) col[x] += tmp[static_cast<size_t>(k) * w + x];
        for (int y = 0; y < h; ++y) {
            float* r = &v[static_cast<size_t>(y) * w];
            for (int x = 0; x < w; ++x) r[x] = col[x];
            if (y + R + 1 < h)
                for (int x = 0; x < w; ++x) col[x] += tmp[static_cast<size_t>(y + R + 1) * w + x];
            if (y - R >= 0)
                for (int x = 0; x < w; ++x) col[x] -= tmp[static_cast<size_t>(y - R) * w + x];
        }
    };
    box(ixx);
    box(ixy);
    box(iyy);
    const float inv = 1.0f / 25.0f;
    std::vector<float> resp(ixx.size());
    for (size_t i = 0; i < resp.size(); ++i) {
        const float a = ixx[i] * inv, b = ixy[i] * inv, c = iyy[i] * inv;
        const float t = (a + c) * 0.5f;
        const float d = std::sqrt(std::max(0.0f, ((a - c) * 0.5f) * ((a - c) * 0.5f) + b * b));
        resp[i] = t - d;
    }
    const int margin = o.window / 2 + 2;
    const int cw = std::max(1, (w - 2 * margin) / o.gridCols);
    const int ch = std::max(1, (h - 2 * margin) / o.gridRows);
    struct Cand { float r; int x, y; };
    std::vector<std::vector<Cand>> cells(static_cast<size_t>(o.gridCols) * o.gridRows);
    float strongest = 0;
    for (int gy = 0; gy < o.gridRows; ++gy) {
        for (int gx = 0; gx < o.gridCols; ++gx) {
            std::vector<Cand> c;
            const int x0 = margin + gx * cw, y0 = margin + gy * ch;
            const int x1 = std::min(x0 + cw, w - margin);
            const int y1 = std::min(y0 + ch, h - margin);
            for (int y = y0; y < y1; ++y)
                for (int x = x0; x < x1; ++x) {
                    const float r = resp[static_cast<size_t>(y) * w + x];
                    // Local-maximum test (3x3) thins the candidates.
                    bool top = true;
                    for (int dy = -1; dy <= 1 && top; ++dy)
                        for (int dx = -1; dx <= 1; ++dx)
                            if ((dx || dy) &&
                                resp[static_cast<size_t>(y + dy) * w + x + dx] > r) {
                                top = false;
                                break;
                            }
                    if (top && r > 0) c.push_back({r, x, y});
                }
            std::stable_sort(c.begin(), c.end(), [](const Cand& a, const Cand& b) {
                if (a.r != b.r) return a.r > b.r;
                if (a.y != b.y) return a.y < b.y;
                return a.x < b.x;
            });
            std::vector<Cand> pick;
            for (const Cand& k : c) {
                bool ok = true;
                for (const Cand& p : pick)
                    if (std::abs(p.x - k.x) < o.cornerMinDist &&
                        std::abs(p.y - k.y) < o.cornerMinDist) {
                        ok = false;
                        break;
                    }
                if (ok) pick.push_back(k);
                if (static_cast<int>(pick.size()) >= o.maxPerCell) break;
            }
            if (!pick.empty()) strongest = std::max(strongest, pick[0].r);
            cells[static_cast<size_t>(gy) * o.gridCols + gx] = std::move(pick);
        }
    }
    const double floorGrad = o.floorGradRel * P.scale;
    const float thr = static_cast<float>(
        std::max(floorGrad * floorGrad, o.qualityRel * static_cast<double>(strongest)));
    std::vector<Pt> out;
    for (const auto& cell : cells)
        for (const Cand& k : cell)
            if (k.r >= thr) out.push_back({static_cast<double>(k.x), static_cast<double>(k.y)});
    if (static_cast<int>(out.size()) > o.maxPoints) {
        // Deterministic thinning: keep an evenly spread subset.
        std::vector<Pt> thin;
        const double step = static_cast<double>(out.size()) / o.maxPoints;
        for (int i = 0; i < o.maxPoints; ++i) thin.push_back(out[static_cast<size_t>(i * step)]);
        out.swap(thin);
    }
    return out;
}

// ---- similarity fit -------------------------------------------------------

struct Sim {
    // z' = a z + t on complex numbers, centered pixel coordinates.
    double ar = 1, ai = 0, tr = 0, ti = 0;
    Pt apply(const Pt& p) const {
        return {ar * p.x - ai * p.y + tr, ai * p.x + ar * p.y + ti};
    }
};

// Exact similarity through two correspondences.
bool simFrom2(const Pt& a1, const Pt& b1, const Pt& a2, const Pt& b2, Sim& s) {
    const double dx = a2.x - a1.x, dy = a2.y - a1.y;
    const double n2 = dx * dx + dy * dy;
    if (n2 < 1e-9) return false;
    const double ex = b2.x - b1.x, ey = b2.y - b1.y;
    // a = e / d (complex)
    s.ar = (ex * dx + ey * dy) / n2;
    s.ai = (ey * dx - ex * dy) / n2;
    s.tr = b1.x - (s.ar * a1.x - s.ai * a1.y);
    s.ti = b1.y - (s.ai * a1.x + s.ar * a1.y);
    return true;
}

// Least-squares similarity over the selected indices.
bool simLsq(const std::vector<Pt>& a, const std::vector<Pt>& b,
            const std::vector<int>& idx, Sim& s) {
    if (idx.size() < 2) return false;
    double cax = 0, cay = 0, cbx = 0, cby = 0;
    for (int i : idx) {
        cax += a[i].x; cay += a[i].y; cbx += b[i].x; cby += b[i].y;
    }
    const double inv = 1.0 / static_cast<double>(idx.size());
    cax *= inv; cay *= inv; cbx *= inv; cby *= inv;
    double num_r = 0, num_i = 0, den = 0;
    for (int i : idx) {
        const double zx = a[i].x - cax, zy = a[i].y - cay;
        const double wx = b[i].x - cbx, wy = b[i].y - cby;
        // conj(z) * w
        num_r += zx * wx + zy * wy;
        num_i += zx * wy - zy * wx;
        den += zx * zx + zy * zy;
    }
    if (den < 1e-9) return false;
    s.ar = num_r / den;
    s.ai = num_i / den;
    s.tr = cbx - (s.ar * cax - s.ai * cay);
    s.ti = cby - (s.ai * cax + s.ar * cay);
    return true;
}

inline double resid2(const Sim& s, const Pt& a, const Pt& b) {
    const Pt p = s.apply(a);
    const double dx = p.x - b.x, dy = p.y - b.y;
    return dx * dx + dy * dy;
}

// Fixed-seed xorshift64*; re-seeded per call -> deterministic.
struct Rng {
    uint64_t s = 0x9E3779B97F4A7C15ull;
    uint32_t next() {
        s ^= s >> 12;
        s ^= s << 25;
        s ^= s >> 27;
        return static_cast<uint32_t>((s * 0x2545F4914F6CDD1Dull) >> 32);
    }
};

}  // namespace

// ---- public ---------------------------------------------------------------

double lumaScale(const LumaFrame& f) {
    if (!f.data || f.w <= 0 || f.h <= 0) return 1.0;
    uint32_t hist[256] = {0};
    // Subsample every 2nd pixel: enough for a percentile.
    size_t n = 0;
    for (int y = 0; y < f.h; y += 2) {
        const uint8_t* r = f.data + static_cast<size_t>(y) * f.stride;
        for (int x = 0; x < f.w; x += 2, ++n) ++hist[r[x]];
    }
    const size_t lo = n / 100, hi = n - n / 100;
    size_t acc = 0;
    int p1 = 0, p99 = 255;
    bool gotLo = false;
    for (int v = 0; v < 256; ++v) {
        acc += hist[v];
        if (!gotLo && acc > lo) { p1 = v; gotLo = true; }
        if (acc >= hi) { p99 = v; break; }
    }
    return std::max(1.0, static_cast<double>(p99 - p1));
}

ImagePyramid buildPyramid(const LumaFrame& f, int levels) {
    ImagePyramid P;
    P.scale = lumaScale(f);
    levels = std::max(1, levels);
    P.levels.resize(static_cast<size_t>(levels));
    {
        auto& L = P.levels[0];
        L.w = f.w;
        L.h = f.h;
        L.img.resize(static_cast<size_t>(f.w) * f.h);
        for (int y = 0; y < f.h; ++y) {
            const uint8_t* r = f.data + static_cast<size_t>(y) * f.stride;
            float* d = &L.img[static_cast<size_t>(y) * f.w];
            for (int x = 0; x < f.w; ++x) d[x] = r[x];
        }
    }
    for (int l = 1; l < levels; ++l) {
        const auto& s = P.levels[l - 1];
        auto& d = P.levels[l];
        d.w = std::max(1, s.w / 2);
        d.h = std::max(1, s.h / 2);
        d.img.resize(static_cast<size_t>(d.w) * d.h);
        for (int y = 0; y < d.h; ++y)
            for (int x = 0; x < d.w; ++x) {
                const int sx = std::min(2 * x, s.w - 1), sy = std::min(2 * y, s.h - 1);
                const int sx1 = std::min(sx + 1, s.w - 1), sy1 = std::min(sy + 1, s.h - 1);
                d.img[static_cast<size_t>(y) * d.w + x] =
                    0.25f * (s.img[static_cast<size_t>(sy) * s.w + sx] +
                             s.img[static_cast<size_t>(sy) * s.w + sx1] +
                             s.img[static_cast<size_t>(sy1) * s.w + sx] +
                             s.img[static_cast<size_t>(sy1) * s.w + sx1]);
            }
    }
    for (auto& L : P.levels) {
        L.gx.assign(L.img.size(), 0.0f);
        L.gy.assign(L.img.size(), 0.0f);
        for (int y = 0; y < L.h; ++y) {
            const int ym = std::max(y - 1, 0), yp = std::min(y + 1, L.h - 1);
            for (int x = 0; x < L.w; ++x) {
                const int xm = std::max(x - 1, 0), xp = std::min(x + 1, L.w - 1);
                const size_t i = static_cast<size_t>(y) * L.w + x;
                L.gx[i] = (L.img[static_cast<size_t>(y) * L.w + xp] -
                           L.img[static_cast<size_t>(y) * L.w + xm]) * 0.5f;
                L.gy[i] = (L.img[static_cast<size_t>(yp) * L.w + x] -
                           L.img[static_cast<size_t>(ym) * L.w + x]) * 0.5f;
            }
        }
    }
    return P;
}

PairMotion estimatePair(const LumaFrame& prev, const LumaFrame& cur,
                        const ImageStabOptions& opts, const PairMotion* prior,
                        StageTimes* times) {
    PairMotion lost;
    if (!prev.data || !cur.data || prev.w != cur.w || prev.h != cur.h ||
        prev.w < 64 || prev.h < 64)
        return lost;
    const auto t0 = Clock::now();
    const ImagePyramid a = buildPyramid(prev, opts.levels);
    const ImagePyramid b = buildPyramid(cur, opts.levels);
    const double ms = msSince(t0);
    StageTimes st;
    PairMotion m = estimatePair(a, b, opts, prior, &st);
    st.pyramidMs += ms;
    if (times) times->add(st);
    return m;
}

PairMotion estimatePair(const ImagePyramid& A, const ImagePyramid& B,
                        const ImageStabOptions& o, const PairMotion* prior,
                        StageTimes* times) {
    PairMotion out;
    if (A.levels.empty() || B.levels.size() != A.levels.size() ||
        A.levels[0].w != B.levels[0].w || A.levels[0].h != B.levels[0].h)
        return out;
    const int w = A.levels[0].w, h = A.levels[0].h;
    const double cx = w * 0.5, cy = h * 0.5;

    auto t = Clock::now();
    const std::vector<Pt> corners = pickCorners(A, o);
    if (times) times->cornersMs += msSince(t);

    // Prior in working-res pixels: p_cur = a p_prev + t about the center.
    Sim prSim;
    if (prior && prior->status != PairStatus::Lost &&
        prior->status != PairStatus::Cut) {
        const double s = std::exp(prior->logS);
        prSim.ar = s * std::cos(prior->theta);
        prSim.ai = s * std::sin(prior->theta);
        prSim.tr = prior->tx * h;
        prSim.ti = prior->ty * h;
    }

    t = Clock::now();
    std::vector<Pt> pa, pb;  // centered pixel coordinates
    for (const Pt& c : corners) {
        const Pt centered{c.x - cx, c.y - cy};
        const Pt guess = prSim.apply(centered);
        double gx = guess.x - centered.x, gy = guess.y - centered.y;
        if (!lkPyramid(A, B, c.x, c.y, gx, gy, o)) continue;
        // Backward check: from the tracked position back into A.
        const double qx = c.x + gx, qy = c.y + gy;
        if (qx < 0 || qy < 0 || qx > w - 1 || qy > h - 1) continue;
        double bx = -gx, by = -gy;
        if (!lkPyramid(B, A, qx, qy, bx, by, o)) continue;
        const double fb = std::hypot(gx + bx, gy + by);
        if (fb > o.fbMax) continue;
        pa.push_back(centered);
        pb.push_back({centered.x + gx, centered.y + gy});
    }
    if (times) times->lkMs += msSince(t);

    t = Clock::now();
    const int n = static_cast<int>(pa.size());
    out.nTracked = static_cast<uint16_t>(std::min(n, 65535));
    if (n < 2) {
        if (times) times->fitMs += msSince(t);
        return out;
    }

    // RANSAC, 2-point similarity, MSAC cost.
    Rng rng;
    const double thr2 = o.inlierThresh * o.inlierThresh;
    const double sepMin = o.minSampleSepRel * h;
    Sim best;
    double bestCost = 1e300;
    bool have = false;
    for (int it = 0; it < o.ransacIters; ++it) {
        int i = static_cast<int>(rng.next() % static_cast<uint32_t>(n));
        int j = static_cast<int>(rng.next() % static_cast<uint32_t>(n));
        if (i == j) continue;
        if (std::hypot(pa[i].x - pa[j].x, pa[i].y - pa[j].y) < sepMin) continue;
        Sim s;
        if (!simFrom2(pa[i], pb[i], pa[j], pb[j], s)) continue;
        const double sc = std::hypot(s.ar, s.ai);
        if (sc < 0.7 || sc > 1.4) continue;
        double cost = 0;
        for (int k = 0; k < n; ++k) cost += std::min(resid2(s, pa[k], pb[k]), thr2);
        if (cost < bestCost) {
            bestCost = cost;
            best = s;
            have = true;
        }
    }
    if (!have) {
        // Every sample was rejected (tiny spread): degrade to all-point LSQ.
        std::vector<int> all(static_cast<size_t>(n));
        for (int k = 0; k < n; ++k) all[k] = k;
        have = simLsq(pa, pb, all, best);
        if (!have) {
            if (times) times->fitMs += msSince(t);
            return out;
        }
    }
    std::vector<int> inl;
    for (int pass = 0; pass < 3; ++pass) {
        inl.clear();
        for (int k = 0; k < n; ++k)
            if (resid2(best, pa[k], pb[k]) < thr2) inl.push_back(k);
        Sim r;
        if (!simLsq(pa, pb, inl, r)) break;
        best = r;
    }
    inl.clear();
    double sse = 0;
    for (int k = 0; k < n; ++k) {
        const double r2 = resid2(best, pa[k], pb[k]);
        if (r2 < thr2) {
            inl.push_back(k);
            sse += r2;
        }
    }
    out.nInliers = static_cast<uint16_t>(inl.size());
    out.inlierRatio = static_cast<float>(inl.size()) / static_cast<float>(n);
    out.residualRms = inl.empty() ? 0.0f
                                  : static_cast<float>(std::sqrt(sse / static_cast<double>(inl.size())));
    // 3x3 coverage of the inliers' source positions.
    bool occ[9] = {false};
    for (int k : inl) {
        const int gx = std::min(2, std::max(0, static_cast<int>((pa[k].x + cx) * 3.0 / w)));
        const int gy = std::min(2, std::max(0, static_cast<int>((pa[k].y + cy) * 3.0 / h)));
        occ[gy * 3 + gx] = true;
    }
    int cnt = 0;
    for (bool b : occ) cnt += b ? 1 : 0;
    out.coverage = static_cast<float>(cnt) / 9.0f;

    const bool ok = out.nInliers >= o.okMinInliers && out.inlierRatio >= o.okMinRatio &&
                    out.coverage >= o.okMinCoverage;
    const bool weak = out.nInliers >= o.weakMinInliers && out.inlierRatio >= o.weakMinRatio;
    out.status = ok ? PairStatus::Ok : (weak ? PairStatus::Weak : PairStatus::Lost);
    if (out.status != PairStatus::Lost) {
        out.tx = best.tr / h;
        out.ty = best.ti / h;
        out.logS = std::log(std::hypot(best.ar, best.ai));
        out.theta = std::atan2(best.ai, best.ar);
    } else {
        // Translation fallback (audit item 3-3): a translation-only
        // estimate from the SAME tracked points is the honest degraded
        // mode — wrong similarity is worse than pure translation (the
        // research's line; a rotation/scale fit on 5 inliers near one
        // object invents motion). Median displacement over the points
        // that passed forward-backward: robust to the outliers that
        // killed the similarity fit, no RANSAC needed. Two surviving
        // points already fix a translation (the minimum the fit needs);
        // the pair stays Weak so the plan's confidence cap fades its
        // correction.
        std::vector<double> dxs, dys;
        dxs.reserve(pa.size());
        dys.reserve(pa.size());
        for (size_t k = 0; k < pa.size(); ++k) {
            dxs.push_back(pb[k].x - pa[k].x);
            dys.push_back(pb[k].y - pa[k].y);
        }
        if (dxs.size() >= 2) {
            const auto medOf = [](std::vector<double> v) {
                std::nth_element(v.begin(), v.begin() + v.size() / 2, v.end());
                return v[v.size() / 2];
            };
            out.tx = medOf(dxs) / h;
            out.ty = medOf(dys) / h;
            out.logS = 0.0;
            out.theta = 0.0;
            // The fallback keeps the honest inlier bookkeeping: the points
            // that agree with the translation (1 px gate) are its support.
            int agree = 0;
            for (size_t k = 0; k < dxs.size(); ++k)
                if (std::hypot(dxs[k] - out.tx * h, dys[k] - out.ty * h) <= 1.0)
                    ++agree;
            out.nInliers = static_cast<uint16_t>(agree);
            out.inlierRatio =
                static_cast<float>(agree) / static_cast<float>(dxs.size());
            out.residualRms = 0.0f;  // translation support is not a fit residual
            out.status = PairStatus::Weak;
        }
    }
    if (times) times->fitMs += msSince(t);
    return out;
}

namespace {

// Scene-cut probe (audit item 3-2): the mean absolute luma difference of
// a sparse grid of samples, in units of the frames' own luma scale. A
// cut (or a flash-covered cut) makes the WHOLE frame disagree, while a
// tracking failure on a shake keeps most of the image aligned at some
// offset. Threshold relative (0.20 of the scale): calibrated so a real
// pan with changed content stays far below and a hard cut far above.
// Sparse: 64x36 samples, stride-adaptive; never a full-frame scan.
double frameMeanAbsDiffRel(const LumaFrame& a, const LumaFrame& b) {
    if (!a.data || !b.data || a.w != b.w || a.h != b.h || a.w < 16 || a.h < 16)
        return 1.0;  // incomparable: treat as a cut
    const int sx = std::max(1, a.w / 64);
    const int sy = std::max(1, a.h / 36);
    const double sa = lumaScale(a);
    if (!(sa >= 1.0)) return 1.0;
    double sum = 0;
    long cnt = 0;
    for (int y = sy / 2; y < a.h; y += sy) {
        const uint8_t* ra = a.data + static_cast<size_t>(y) * a.stride;
        const uint8_t* rb = b.data + static_cast<size_t>(y) * b.stride;
        for (int x = sx / 2; x < a.w; x += sx) {
            sum += std::fabs(static_cast<double>(ra[x]) - static_cast<double>(rb[x]));
            ++cnt;
        }
    }
    return cnt == 0 ? 1.0 : (sum / static_cast<double>(cnt)) / sa;
}

}  // namespace

// =========================================================================
// S2
// =========================================================================

bool cfaToLuma(const uint16_t* cfa, int cfaW, int cfaH, const int32_t black[4],
               int32_t white, int targetLongSide, std::vector<uint8_t>& out,
               int& outW, int& outH) {
    if (!cfa || cfaW < 4 || cfaH < 4 || targetLongSide < 16) return false;
    const int cw = cfaW / 2, ch = cfaH / 2;  // 2x2 cells
    const int f = std::max(1, static_cast<int>(std::lround(
                                  static_cast<double>(std::max(cw, ch)) / targetLongSide)));
    outW = cw / f;
    outH = ch / f;
    if (outW < 16 || outH < 16) return false;
    float inv[4];
    for (int k = 0; k < 4; ++k) {
        const int32_t r = white > black[k] ? white - black[k] : 1;
        inv[k] = 1.0f / static_cast<float>(r);
    }
    out.assign(static_cast<size_t>(outW) * outH, 0);
    std::vector<float> acc(static_cast<size_t>(outW));
    const float norm = 1.0f / static_cast<float>(4 * f * f);
    for (int oy = 0; oy < outH; ++oy) {
        std::fill(acc.begin(), acc.end(), 0.0f);
        for (int cy = oy * f; cy < oy * f + f; ++cy) {
            const uint16_t* r0 = cfa + static_cast<size_t>(2 * cy) * cfaW;
            const uint16_t* r1 = r0 + cfaW;
            for (int ox = 0; ox < outW; ++ox) {
                float sum = 0.0f;
                for (int cx = ox * f; cx < ox * f + f; ++cx) {
                    const int a = static_cast<int>(r0[2 * cx]) - black[0];
                    const int b = static_cast<int>(r0[2 * cx + 1]) - black[1];
                    const int c = static_cast<int>(r1[2 * cx]) - black[2];
                    const int d = static_cast<int>(r1[2 * cx + 1]) - black[3];
                    sum += (a > 0 ? a * inv[0] : 0.0f) + (b > 0 ? b * inv[1] : 0.0f) +
                           (c > 0 ? c * inv[2] : 0.0f) + (d > 0 ? d * inv[3] : 0.0f);
                }
                acc[ox] += sum;
            }
        }
        uint8_t* o = &out[static_cast<size_t>(oy) * outW];
        for (int ox = 0; ox < outW; ++ox) {
            const float v = std::min(1.0f, acc[ox] * norm);
            o[ox] = static_cast<uint8_t>(std::sqrt(v) * 255.0f + 0.5f);
        }
    }
    return true;
}

PairRecord toRecord(int64_t ptsUs, const PairMotion& m) {
    PairRecord r;
    r.ptsUs = ptsUs;
    r.tx = static_cast<float>(m.tx);
    r.ty = static_cast<float>(m.ty);
    r.logS = static_cast<float>(m.logS);
    r.theta = static_cast<float>(m.theta);
    r.inlierRatio8 = static_cast<uint8_t>(std::lround(std::min(1.0f, std::max(0.0f, m.inlierRatio)) * 255.0f));
    r.coverage8 = static_cast<uint8_t>(std::lround(std::min(1.0f, std::max(0.0f, m.coverage)) * 255.0f));
    r.nInliers = m.nInliers;
    r.residualMilliPx = static_cast<uint16_t>(std::min(65535.0f, std::max(0.0f, m.residualRms * 1000.0f + 0.5f)));
    r.status = static_cast<uint8_t>(m.status);
    return r;
}

PairMotion toMotion(const PairRecord& r) {
    PairMotion m;
    m.tx = r.tx;
    m.ty = r.ty;
    m.logS = r.logS;
    m.theta = r.theta;
    m.inlierRatio = r.inlierRatio8 / 255.0f;
    m.coverage = r.coverage8 / 255.0f;
    m.residualRms = r.residualMilliPx / 1000.0f;
    m.nInliers = r.nInliers;
    m.nTracked = r.nInliers;  // not stored; inliers is the honest lower bound
    m.status = r.status <= 3 ? static_cast<PairStatus>(r.status) : PairStatus::Lost;
    return m;
}

uint32_t crc32Ieee(const uint8_t* p, size_t n) {
    static uint32_t table[256];
    static bool init = false;
    if (!init) {  // benign race: identical values written
        for (uint32_t i = 0; i < 256; ++i) {
            uint32_t c = i;
            for (int k = 0; k < 8; ++k) c = (c & 1) ? 0xEDB88320u ^ (c >> 1) : c >> 1;
            table[i] = c;
        }
        init = true;
    }
    uint32_t c = 0xFFFFFFFFu;
    for (size_t i = 0; i < n; ++i) c = table[(c ^ p[i]) & 0xFF] ^ (c >> 8);
    return c ^ 0xFFFFFFFFu;
}

namespace {
constexpr uint32_t kMagic = 0x54534952u;  // "RIST" little-endian
constexpr uint32_t kFormatVersion = 1;
constexpr size_t kHeaderBytes = 56;
constexpr size_t kRecBytes = 32;

void put32(std::vector<uint8_t>& b, uint32_t v) {
    for (int i = 0; i < 4; ++i) b.push_back(static_cast<uint8_t>(v >> (8 * i)));
}
void put64(std::vector<uint8_t>& b, uint64_t v) {
    for (int i = 0; i < 8; ++i) b.push_back(static_cast<uint8_t>(v >> (8 * i)));
}
void put16(std::vector<uint8_t>& b, uint16_t v) {
    b.push_back(static_cast<uint8_t>(v));
    b.push_back(static_cast<uint8_t>(v >> 8));
}
void putF(std::vector<uint8_t>& b, float f) {
    uint32_t u;
    std::memcpy(&u, &f, 4);
    put32(b, u);
}
uint32_t get32(const uint8_t* p) {
    return p[0] | (p[1] << 8) | (p[2] << 16) | (static_cast<uint32_t>(p[3]) << 24);
}
uint64_t get64(const uint8_t* p) {
    return static_cast<uint64_t>(get32(p)) | (static_cast<uint64_t>(get32(p + 4)) << 32);
}
float getF(const uint8_t* p) {
    const uint32_t u = get32(p);
    float f;
    std::memcpy(&f, &u, 4);
    return f;
}
}  // namespace

std::vector<uint8_t> serializeImagePath(const ImagePath& p) {
    std::vector<uint8_t> b;
    b.reserve(kHeaderBytes + p.recs.size() * kRecBytes);
    put32(b, kMagic);
    put32(b, kFormatVersion);
    put32(b, p.analysisVersion);
    put32(b, p.workW);
    put32(b, p.workH);
    put32(b, p.frameCount);
    put32(b, p.complete ? 1u : 0u);                       // flags
    put32(b, static_cast<uint32_t>(p.recs.size()));        // analyzedUpTo
    put64(b, p.recs.empty() ? 0 : static_cast<uint64_t>(p.recs.front().ptsUs));
    put64(b, p.recs.empty() ? 0 : static_cast<uint64_t>(p.recs.back().ptsUs));
    put32(b, 0);  // crc placeholder (offset 48)
    put32(b, 0);  // reserved
    for (const PairRecord& r : p.recs) {
        put64(b, static_cast<uint64_t>(r.ptsUs));
        putF(b, r.tx);
        putF(b, r.ty);
        putF(b, r.logS);
        putF(b, r.theta);
        b.push_back(r.inlierRatio8);
        b.push_back(r.coverage8);
        put16(b, r.nInliers);
        put16(b, r.residualMilliPx);
        b.push_back(r.status);
        b.push_back(0);
    }
    const uint32_t crc = crc32Ieee(b.data(), b.size());  // crc field is zero here
    for (int i = 0; i < 4; ++i) b[48 + i] = static_cast<uint8_t>(crc >> (8 * i));
    return b;
}

PathParse parseImagePath(const uint8_t* p, size_t n, ImagePath& out) {
    if (n < kHeaderBytes) return PathParse::Truncated;
    if (get32(p) != kMagic) return PathParse::BadMagic;
    if (get32(p + 4) != kFormatVersion) return PathParse::BadVersion;
    if (get32(p + 8) != kImageStabAnalysisVersion) return PathParse::BadVersion;
    const uint32_t upTo = get32(p + 28);
    if (n < kHeaderBytes + static_cast<size_t>(upTo) * kRecBytes) return PathParse::Truncated;
    const size_t total = kHeaderBytes + static_cast<size_t>(upTo) * kRecBytes;
    std::vector<uint8_t> copy(p, p + total);
    const uint32_t stored = get32(copy.data() + 48);
    std::memset(copy.data() + 48, 0, 4);
    if (crc32Ieee(copy.data(), copy.size()) != stored) return PathParse::BadCrc;
    ImagePath r;
    r.analysisVersion = get32(p + 8);
    r.workW = get32(p + 12);
    r.workH = get32(p + 16);
    r.frameCount = get32(p + 20);
    r.complete = (get32(p + 24) & 1u) != 0;
    r.recs.resize(upTo);
    for (uint32_t i = 0; i < upTo; ++i) {
        const uint8_t* q = p + kHeaderBytes + static_cast<size_t>(i) * kRecBytes;
        PairRecord& rec = r.recs[i];
        rec.ptsUs = static_cast<int64_t>(get64(q));
        rec.tx = getF(q + 8);
        rec.ty = getF(q + 12);
        rec.logS = getF(q + 16);
        rec.theta = getF(q + 20);
        rec.inlierRatio8 = q[24];
        rec.coverage8 = q[25];
        rec.nInliers = static_cast<uint16_t>(q[26] | (q[27] << 8));
        rec.residualMilliPx = static_cast<uint16_t>(q[28] | (q[29] << 8));
        rec.status = q[30];
    }
    if (r.complete && r.recs.size() != r.frameCount) return PathParse::Mismatch;
    out = std::move(r);
    return PathParse::Ok;
}

bool writeImagePathFile(const std::string& file, const ImagePath& p) {
    const std::vector<uint8_t> b = serializeImagePath(p);
    const std::string tmp = file + ".tmp";
    FILE* f = std::fopen(tmp.c_str(), "wb");
    if (!f) return false;
    const bool ok = std::fwrite(b.data(), 1, b.size(), f) == b.size();
    const bool closed = std::fclose(f) == 0;
    if (!ok || !closed) {
        std::remove(tmp.c_str());
        return false;
    }
    if (std::rename(tmp.c_str(), file.c_str()) != 0) {
        std::remove(tmp.c_str());
        return false;
    }
    return true;
}

PathParse readImagePathFile(const std::string& file, ImagePath& out) {
    FILE* f = std::fopen(file.c_str(), "rb");
    if (!f) return PathParse::Truncated;
    std::vector<uint8_t> b;
    uint8_t buf[65536];
    size_t k;
    while ((k = std::fread(buf, 1, sizeof buf, f)) > 0) b.insert(b.end(), buf, buf + k);
    std::fclose(f);
    return parseImagePath(b.data(), b.size(), out);
}

bool priorFromRecords(const std::vector<PairRecord>& recs, size_t i, PairMotion& out) {
    for (size_t back = 1; back <= 2; ++back) {
        if (i < back) return false;
        if (i - back == 0) return false;  // record 0 is the identity placeholder
        const PairRecord& r = recs[i - back];
        if (r.status == static_cast<uint8_t>(PairStatus::Cut)) return false;  // old scene's velocity never seeds the new one
        if (r.status != static_cast<uint8_t>(PairStatus::Lost)) {
            out = toMotion(r);
            return true;
        }
    }
    return false;
}

ImageStabAnalyzer::ImageStabAnalyzer(const ImageStabOptions& opts, uint32_t expectedFrames)
    : opts_(opts) {
    path_.frameCount = expectedFrames;
}

bool ImageStabAnalyzer::resume(const ImagePath& partial) {
    if (partial.analysisVersion != kImageStabAnalysisVersion || partial.recs.empty() ||
        partial.complete || partial.frameCount != path_.frameCount)
        return false;
    path_ = partial;
    havePrev_ = false;
    return true;
}

void ImageStabAnalyzer::seed(const LumaFrame& f) {
    prev_ = buildPyramid(f, opts_.levels);
    havePrev_ = true;
    path_.workW = static_cast<uint32_t>(f.w);
    path_.workH = static_cast<uint32_t>(f.h);
    lastLuma_.assign(f.data, f.data + static_cast<size_t>(f.w) * f.h);
}

void ImageStabAnalyzer::push(const LumaFrame& f, int64_t ptsUs) {
    const auto t0 = Clock::now();
    ImagePyramid cur = buildPyramid(f, opts_.levels);
    times_.pyramidMs += msSince(t0);
    if (path_.workW == 0) {
        path_.workW = static_cast<uint32_t>(f.w);
        path_.workH = static_cast<uint32_t>(f.h);
    }
    if (!havePrev_ && path_.recs.empty()) {
        PairMotion id;
        id.status = PairStatus::Ok;
        id.inlierRatio = 1.0f;
        id.coverage = 1.0f;
        path_.recs.push_back(toRecord(ptsUs, id));
        lastLuma_.assign(f.data, f.data + static_cast<size_t>(f.w) * f.h);
    } else {
        PairMotion prior;
        const bool hasPrior = priorFromRecords(path_.recs, path_.recs.size(), prior);
        PairMotion m =
            estimatePair(prev_, cur, opts_, hasPrior ? &prior : nullptr, &times_);
        // Scene-cut classification (audit item 3-2): frames that differ
        // wholesale are different content — a boundary, not a tracking
        // failure. This overrides even a "successful" match: a spurious
        // alignment across a cut is exactly the wrong stabilization the
        // brief refuses. The plan restarts smoothing independently at a
        // Cut (ImageStabPlan) and the UI can say why.
        if (!lastLuma_.empty() &&
            lastLuma_.size() == static_cast<size_t>(f.w) * f.h) {
            LumaFrame prev8{f.w, f.h, f.w, lastLuma_.data()};
            if (frameMeanAbsDiffRel(prev8, f) >= 0.20) m.status = PairStatus::Cut;
        }
        path_.recs.push_back(toRecord(ptsUs, m));
        lastLuma_.assign(f.data, f.data + static_cast<size_t>(f.w) * f.h);
    }
    prev_ = std::move(cur);
    havePrev_ = true;
    if (path_.recs.size() == path_.frameCount) path_.complete = true;
}

}  // namespace rawedit
