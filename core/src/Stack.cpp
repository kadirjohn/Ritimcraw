// rawedit::Stack — implementation. See Stack.h for the design.

#include <rawedit/Stack.h>

#include <rawedit/BlockMatch.h>
#include <rawedit/Parallel.h>
#include <rawedit/Temporal.h> // temporalFallbackSigma

#include <algorithm>
#include <chrono>
#include <cmath>
#include <limits>
#include <string>

namespace rawedit {

namespace {

constexpr int kMaxLevels = 4;
constexpr float kTieSigmas = 2.0f;   // noise band of the biased search, in cost std
constexpr int kFbTolPx = 1;          // F/B tolerance, plane px
constexpr float kLevelVarScale = 0.25f; // proxy noise variance per pyramid level
constexpr float kExposureTolEv = 1.0f / 3.0f;
constexpr float kOneMinus2OverPi = 0.36338023f; // var(|N(0,1)|)

double nowMs() {
    return std::chrono::duration<double, std::milli>(
               std::chrono::steady_clock::now().time_since_epoch())
        .count();
}

// Green 2x2 cell slots for a pattern (slot = (y&1)<<1 | (x&1)).
void greenSlots(CfaPattern p, int& a, int& b) {
    if (p == CfaPattern::RGGB || p == CfaPattern::BGGR) {
        a = 1;
        b = 2;
    } else {
        a = 0;
        b = 3;
    }
}

struct Levels {
    float black[4] = {0, 0, 0, 0};
    float inv[4] = {1, 1, 1, 1};
    uint16_t white = 0;
    bool ok = false;
};

Levels frameLevels(const FrameInfo& info, const RawMeta& meta) {
    Levels l;
    const int white = info.dynamicWhite > 0 ? info.dynamicWhite : meta.white;
    l.white = static_cast<uint16_t>(std::min(std::max(white, 0), 65535));
    l.ok = white > 0;
    for (int s = 0; s < 4; ++s) {
        const int black = info.dynamicBlack[s] >= 0 ? info.dynamicBlack[s] : meta.black[s];
        l.black[s] = static_cast<float>(black);
        if (white <= black)
            l.ok = false;
        else
            l.inv[s] = 1.0f / static_cast<float>(white - black);
    }
    return l;
}

// Exposure x ISO of a frame; <= 0 = unknown.
double exposureOf(const FrameInfo& f, bool useIso) {
    if (f.exposureNs <= 0)
        return -1.0;
    return static_cast<double>(f.exposureNs) * (useIso ? static_cast<double>(f.iso) : 1.0);
}

// Half-res green proxy (G1 + G2)/2 of a CFA frame, normalized, times gain.
std::vector<float> buildGreenProxy(const uint16_t* cfa, uint32_t w, uint32_t pw,
                                   uint32_t ph, CfaPattern pattern,
                                   const Levels& lv, float gain) {
    int ga = 0, gb = 0;
    greenSlots(pattern, ga, gb);
    const uint32_t ax = static_cast<uint32_t>(ga & 1), ay = static_cast<uint32_t>(ga >> 1);
    const uint32_t bx = static_cast<uint32_t>(gb & 1), by = static_cast<uint32_t>(gb >> 1);
    std::vector<float> p(static_cast<size_t>(pw) * ph);
    parallelForRows(ph, [&](size_t r0, size_t r1) {
        for (size_t py = r0; py < r1; ++py) {
            const uint16_t* rowA = cfa + (2 * py + ay) * w;
            const uint16_t* rowB = cfa + (2 * py + by) * w;
            float* out = &p[py * pw];
            for (uint32_t px = 0; px < pw; ++px) {
                const float va = (static_cast<float>(rowA[2 * px + ax]) - lv.black[ga]) * lv.inv[ga];
                const float vb = (static_cast<float>(rowB[2 * px + bx]) - lv.black[gb]) * lv.inv[gb];
                out[px] = 0.5f * (va + vb) * gain;
            }
        }
    });
    return p;
}

// Pyramid alignment: see Stack.h step 3.
StackFlow alignPyramids(const bm::GaussPyramid& ref, const bm::GaussPyramid& frm,
                        int tile, int radius, float noiseS, float noiseO) {
    StackFlow flow;
    flow.tilePx = tile;
    if (ref.levels() == 0 || frm.levels() == 0 || ref.w[0] != frm.w[0]
        || ref.h[0] != frm.h[0] || tile < 2
        || ref.w[0] < static_cast<uint32_t>(tile) || ref.h[0] < static_cast<uint32_t>(tile)) {
        // No alignment possible: a single zero, consistent tile.
        flow.tilesX = flow.tilesY = 1;
        flow.tilePx = ref.levels()
            ? static_cast<int>(std::max<uint32_t>(1, std::max(ref.w[0], ref.h[0])))
            : 1;
        flow.dx.assign(1, 0.0f);
        flow.dy.assign(1, 0.0f);
        flow.consistent.assign(1, 1);
        return flow;
    }
    radius = std::max(0, std::min(radius, 8)); // searchBiased's stack buffer
    const int levels = static_cast<int>(std::min(ref.levels(), frm.levels()));
    std::vector<int> prevDx, prevDy;
    uint32_t prevTx = 0, prevTy = 0;
    const float n = static_cast<float>(tile * tile);
    for (int l = levels - 1; l >= 0; --l) {
        const bm::PlaneView rv = ref.level(static_cast<size_t>(l));
        const bm::PlaneView fv = frm.level(static_cast<size_t>(l));
        const uint32_t tx = std::max<uint32_t>(1, rv.w / static_cast<uint32_t>(tile));
        const uint32_t ty = std::max<uint32_t>(1, rv.h / static_cast<uint32_t>(tile));
        const float varScale = std::pow(kLevelVarScale, static_cast<float>(l));
        const bool finest = l == 0;
        const bm::Metric metric = finest ? bm::Metric::Ssd : bm::Metric::Sad;
        std::vector<int> curDx(static_cast<size_t>(tx) * ty, 0);
        std::vector<int> curDy(static_cast<size_t>(tx) * ty, 0);
        if (finest) {
            flow.tilesX = tx;
            flow.tilesY = ty;
            flow.dx.assign(curDx.size(), 0.0f);
            flow.dy.assign(curDx.size(), 0.0f);
            flow.consistent.assign(curDx.size(), 0);
        }
        parallelForRows(ty, [&](size_t r0, size_t r1) {
            const int side = 2 * radius + 1;
            std::vector<float> costs(static_cast<size_t>(side) * side);
            for (size_t ity = r0; ity < r1; ++ity) {
                for (uint32_t itx = 0; itx < tx; ++itx) {
                    const uint32_t ox = itx * static_cast<uint32_t>(tile);
                    const uint32_t oy = static_cast<uint32_t>(ity) * static_cast<uint32_t>(tile);
                    int px = 0, py = 0;
                    if (!prevDx.empty()) {
                        const uint32_t cx = (ox + static_cast<uint32_t>(tile) / 2) / 2;
                        const uint32_t cy = (oy + static_cast<uint32_t>(tile) / 2) / 2;
                        const uint32_t ptx = std::min(cx / static_cast<uint32_t>(tile), prevTx - 1);
                        const uint32_t pty = std::min(cy / static_cast<uint32_t>(tile), prevTy - 1);
                        px = 2 * prevDx[static_cast<size_t>(pty) * prevTx + ptx];
                        py = 2 * prevDy[static_cast<size_t>(pty) * prevTx + ptx];
                    }
                    // Noise band from the reference tile's mean signal.
                    double sum = 0.0;
                    for (int y = 0; y < tile; ++y) {
                        const float* row = &rv.v[static_cast<size_t>(oy + y) * rv.w + ox];
                        for (int x = 0; x < tile; ++x)
                            sum += row[x];
                    }
                    const float mean = static_cast<float>(sum / n);
                    const float var = std::max(noiseS * std::max(mean, 0.0f) + noiseO, 1e-12f) * varScale;
                    const float vd = 2.0f * var; // variance of a frame difference
                    const float tol = finest
                        ? kTieSigmas * std::sqrt(2.0f * n) * vd
                        : kTieSigmas * std::sqrt(n * vd * kOneMinus2OverPi);
                    auto fwdCost = [&](int dx, int dy) {
                        return bm::tileCost(rv, fv, ox, oy, tile, dx, dy, metric);
                    };
                    const bm::IntMatch best =
                        bm::searchBiased(fwdCost, px, py, radius, tol, costs.data());
                    const size_t ti = ity * tx + itx;
                    curDx[ti] = best.dx;
                    curDy[ti] = best.dy;
                    if (!finest)
                        continue;

                    // Sub-pixel: per-axis parabola through the SSD
                    // neighbours. A zero residual is an exact match and
                    // stays integer.
                    float subX = 0.0f, subY = 0.0f;
                    if (best.cost > 0.0f) {
                        auto costAt = [&](int dx, int dy) {
                            const int ix = dx - px + radius, iy = dy - py + radius;
                            if (ix >= 0 && ix < side && iy >= 0 && iy < side)
                                return costs[static_cast<size_t>(iy) * side + ix];
                            return fwdCost(dx, dy);
                        };
                        subX = bm::parabolaOffset(costAt(best.dx - 1, best.dy), best.cost,
                                                  costAt(best.dx + 1, best.dy));
                        subY = bm::parabolaOffset(costAt(best.dx, best.dy - 1), best.cost,
                                                  costAt(best.dx, best.dy + 1));
                    }
                    flow.dx[ti] = static_cast<float>(best.dx) + subX;
                    flow.dy[ti] = static_cast<float>(best.dy) + subY;

                    // Forward/backward: the frame tile at the matched spot
                    // searched back into the reference.
                    const int fox = std::min(std::max(static_cast<int>(ox) + best.dx, 0),
                                             static_cast<int>(fv.w) - tile);
                    const int foy = std::min(std::max(static_cast<int>(oy) + best.dy, 0),
                                             static_cast<int>(fv.h) - tile);
                    const int ex = static_cast<int>(ox) - fox;
                    const int ey = static_cast<int>(oy) - foy;
                    auto bwdCost = [&](int dx, int dy) {
                        return bm::tileCost(fv, rv, static_cast<uint32_t>(fox),
                                            static_cast<uint32_t>(foy), tile, dx, dy,
                                            bm::Metric::Ssd);
                    };
                    const bm::IntMatch back =
                        bm::searchBiased(bwdCost, ex, ey, radius, tol, nullptr);
                    flow.consistent[ti] =
                        bm::fbConsistent(fox - static_cast<int>(ox), foy - static_cast<int>(oy),
                                         back.dx, back.dy, kFbTolPx)
                            ? 1
                            : 0;
                }
            }
        });
        prevDx.swap(curDx);
        prevDy.swap(curDy);
        prevTx = tx;
        prevTy = ty;
    }
    return flow;
}

inline float lerp(float a, float b, float t) { return a + (b - a) * t; }

// Per-axis bilinear lookup between tile centres: for coordinate p the pair
// of tile indices and the fraction.
struct AxisInterp {
    std::vector<uint32_t> i0, i1;
    std::vector<float> t;
    std::vector<uint32_t> own; // the tile that contains p
};

AxisInterp axisInterp(uint32_t n, uint32_t tiles, int tile) {
    AxisInterp a;
    a.i0.resize(n);
    a.i1.resize(n);
    a.t.resize(n);
    a.own.resize(n);
    const float maxU = static_cast<float>(tiles - 1);
    for (uint32_t p = 0; p < n; ++p) {
        float u = (static_cast<float>(p) + 0.5f) / static_cast<float>(tile) - 0.5f;
        u = std::min(std::max(u, 0.0f), maxU);
        const uint32_t i0 = static_cast<uint32_t>(u);
        a.i0[p] = i0;
        a.i1[p] = std::min(i0 + 1, tiles - 1);
        a.t[p] = u - static_cast<float>(i0);
        a.own[p] = std::min(p / static_cast<uint32_t>(tile), tiles - 1);
    }
    return a;
}

Result<StackResult> cancelled() {
    return Result<StackResult>::fail(ErrorCode::Cancelled, "stackCfa: cancelled");
}

} // namespace

StackFlow stackAlignProxy(const float* refProxy, const float* frameProxy,
                          uint32_t w, uint32_t h, const StackParams& params,
                          float noiseS, float noiseO) {
    const uint32_t minDim = static_cast<uint32_t>(std::max(params.tilePx, 2));
    bm::GaussPyramid rp, fp;
    bm::buildGaussPyramid(refProxy, w, h, kMaxLevels, minDim, rp);
    bm::buildGaussPyramid(frameProxy, w, h, kMaxLevels, minDim, fp);
    return alignPyramids(rp, fp, params.tilePx, params.searchRadius, noiseS, noiseO);
}

Result<StackResult> stackCfa(Source& src, const StackParams& params,
                             const std::function<void(float)>& progress,
                             const CancelToken& cancel) {
    auto report = [&](float f) {
        if (progress)
            progress(std::min(std::max(f, 0.0f), 1.0f));
    };
    const size_t count = src.frameCount();
    if (count == 0 || params.refIndex >= count)
        return Result<StackResult>::fail(ErrorCode::Unsupported,
                                         "stackCfa: reference frame out of range");
    if (params.tilePx < 2 || params.robustness <= 0.0f)
        return Result<StackResult>::fail(ErrorCode::Unsupported, "stackCfa: bad parameters");
    report(0.0f);
    if (cancel.cancelled())
        return cancelled();

    // ---- window ----
    const size_t nWin = static_cast<size_t>(
        std::min<long long>(std::max(params.frameCount, 1), static_cast<long long>(count)));
    size_t start = params.refIndex >= nWin / 2 ? params.refIndex - nWin / 2 : 0;
    if (start + nWin > count)
        start = count - nWin;
    const size_t ref = params.refIndex;

    // ---- reference ----
    const RawMeta& meta = src.rawMeta();
    const FrameInfo refInfo = src.frameInfo(ref);
    auto refRead = src.readFrame(ref);
    if (!refRead)
        return Result<StackResult>::fail(refRead.code, "stackCfa: reference read failed: "
                                                           + refRead.detail);
    std::vector<uint16_t> refCfa = std::move(*refRead.value);
    const uint32_t w = refInfo.width, h = refInfo.height;
    if (w < 2 || h < 2 || refCfa.size() != static_cast<size_t>(w) * h)
        return Result<StackResult>::fail(ErrorCode::Unsupported, "stackCfa: bad reference frame");
    const Levels refLv = frameLevels(refInfo, meta);
    if (!refLv.ok)
        return Result<StackResult>::fail(ErrorCode::Unsupported,
                                         "stackCfa: reference black/white levels invalid");
    const uint32_t pw = w / 2, ph = h / 2;
    const size_t planeN = static_cast<size_t>(pw) * ph;

    NoiseProfile np = src.noiseProfile(ref);
    float nS[4], nO[4];
    for (int s = 0; s < 4; ++s) {
        if (np.valid) {
            nS[s] = std::max(np.s[s], 0.0f);
            nO[s] = std::max(np.o[s], 0.0f);
        } else {
            nS[s] = 0.0f;
            nO[s] = temporalFallbackSigma() * temporalFallbackSigma();
        }
    }
    int ga = 0, gb = 0;
    greenSlots(refInfo.cfa, ga, gb);
    const float proxyS = 0.25f * (nS[ga] + nS[gb]);
    const float proxyO = 0.25f * (nO[ga] + nO[gb]);

    const uint32_t minDim = static_cast<uint32_t>(params.tilePx);
    bm::GaussPyramid refPyr;
    {
        const std::vector<float> g =
            buildGreenProxy(refCfa.data(), w, pw, ph, refInfo.cfa, refLv, 1.0f);
        bm::buildGaussPyramid(g.data(), pw, ph, kMaxLevels, minDim, refPyr);
    }

    std::vector<float> accW[4], accWD[4];
    std::vector<float> dPlane(planeN); // per-slot scratch of the merge
    for (int s = 0; s < 4; ++s) {
        accW[s].assign(planeN, 0.0f);
        accWD[s].assign(planeN, 0.0f);
    }

    StackResult res;
    res.stats.used = 1;
    report(0.05f);

    const bool refIsoKnown = refInfo.iso > 0;
    const float invTwoRho = 1.0f / (2.0f * params.robustness);
    double alignMs = 0.0, mergeMs = 0.0;
    const size_t others = nWin - 1;
    size_t done = 0;

    for (size_t fi = start; fi < start + nWin; ++fi) {
        if (fi == ref)
            continue;
        if (cancel.cancelled())
            return cancelled();
        auto reject = [&]() {
            ++res.stats.rejected;
            res.stats.rejectedFrames.push_back(fi);
        };
        const FrameInfo info = src.frameInfo(fi);
        // Exposure match (exposureNs x ISO; unknown keeps the frame).
        float gain = 1.0f;
        {
            const bool useIso = refIsoKnown && info.iso > 0;
            const double er = exposureOf(refInfo, useIso);
            const double ef = exposureOf(info, useIso);
            if (er > 0.0 && ef > 0.0) {
                const double ev = std::fabs(std::log2(ef / er));
                if (params.rejectExposureMismatch && ev > kExposureTolEv + 1e-6) {
                    reject();
                    ++done;
                    report(0.05f + 0.9f * static_cast<float>(done) / static_cast<float>(others));
                    continue;
                }
                gain = static_cast<float>(er / ef);
            }
        }
        const Levels lv = frameLevels(info, meta);
        if (info.width != w || info.height != h || info.cfa != refInfo.cfa || !lv.ok) {
            reject();
            ++done;
            continue;
        }
        auto rd = src.readFrame(fi);
        if (!rd || rd.value->size() != refCfa.size()) {
            reject();
            ++done;
            continue;
        }
        const std::vector<uint16_t> frm = std::move(*rd.value);
        if (cancel.cancelled())
            return cancelled();

        // ---- align ----
        const double t0 = nowMs();
        StackFlow flow;
        {
            const std::vector<float> g =
                buildGreenProxy(frm.data(), w, pw, ph, info.cfa, lv, gain);
            bm::GaussPyramid fp;
            bm::buildGaussPyramid(g.data(), pw, ph, kMaxLevels, minDim, fp);
            flow = alignPyramids(refPyr, fp, params.tilePx, params.searchRadius, proxyS, proxyO);
        }
        const double t1 = nowMs();
        alignMs += t1 - t0;
        if (cancel.cancelled())
            return cancelled();

        // ---- merge (accumulate), one slot plane at a time ----
        // Pass A: D = x_i - r per plane pixel (NaN = this sample cannot
        // merge: F/B-inconsistent tile, warped outside the frame, or a
        // clipped reference/frame value). Pass B: the weight reads the 3x3
        // same-plane mean of D against its own model variance 2*sigma^2/m
        // (m valid taps) — a single-pixel d of two noisy samples would
        // reject plain noise and pull the merge towards the noisy reference
        // — and accumulates w and w*D with the pixel's own D.
        const AxisInterp ix = axisInterp(pw, flow.tilesX, flow.tilePx);
        const AxisInterp iy = axisInterp(ph, flow.tilesY, flow.tilePx);
        const float maxX = static_cast<float>(pw - 1), maxY = static_cast<float>(ph - 1);
        const float nan = std::numeric_limits<float>::quiet_NaN();
        for (int s = 0; s < 4; ++s) {
            const uint32_t sx = static_cast<uint32_t>(s & 1);
            const uint32_t sy = static_cast<uint32_t>(s >> 1);
            parallelForRows(ph, [&](size_t r0, size_t r1) {
                for (size_t py = r0; py < r1; ++py) {
                    const uint32_t ty0 = iy.i0[py], ty1 = iy.i1[py], tyo = iy.own[py];
                    const float tyT = iy.t[py];
                    float* drow = &dPlane[py * pw];
                    for (uint32_t px = 0; px < pw; ++px) {
                        drow[px] = nan;
                        if (!flow.consistent[static_cast<size_t>(tyo) * flow.tilesX + ix.own[px]])
                            continue;
                        const uint16_t rr = refCfa[(2 * py + sy) * w + 2 * px + sx];
                        if (rr >= refLv.white)
                            continue; // clipped reference: keeps the reference
                        const uint32_t tx0 = ix.i0[px], tx1 = ix.i1[px];
                        const float txT = ix.t[px];
                        const size_t a = static_cast<size_t>(ty0) * flow.tilesX;
                        const size_t b = static_cast<size_t>(ty1) * flow.tilesX;
                        const float fx = lerp(lerp(flow.dx[a + tx0], flow.dx[a + tx1], txT),
                                              lerp(flow.dx[b + tx0], flow.dx[b + tx1], txT), tyT);
                        const float fy = lerp(lerp(flow.dy[a + tx0], flow.dy[a + tx1], txT),
                                              lerp(flow.dy[b + tx0], flow.dy[b + tx1], txT), tyT);
                        const float sxf = static_cast<float>(px) + fx;
                        const float syf = static_cast<float>(py) + fy;
                        if (!(sxf >= 0.0f && syf >= 0.0f && sxf <= maxX && syf <= maxY))
                            continue;
                        const uint32_t x0 = static_cast<uint32_t>(sxf);
                        const uint32_t y0 = static_cast<uint32_t>(syf);
                        const float ax = sxf - static_cast<float>(x0);
                        const float ay = syf - static_cast<float>(y0);
                        const uint32_t x1 = std::min(x0 + 1, pw - 1);
                        const uint32_t y1 = std::min(y0 + 1, ph - 1);
                        const uint16_t* f0 = &frm[(2 * static_cast<size_t>(y0) + sy) * w + sx];
                        const uint16_t* f1 = &frm[(2 * static_cast<size_t>(y1) + sy) * w + sx];
                        const uint16_t v00 = f0[2 * x0], v10 = f0[2 * x1];
                        const uint16_t v01 = f1[2 * x0], v11 = f1[2 * x1];
                        if (v00 >= lv.white || v10 >= lv.white || v01 >= lv.white
                            || v11 >= lv.white)
                            continue; // a clipped sample never merges
                        const float r = (static_cast<float>(rr) - refLv.black[s]) * refLv.inv[s];
                        const float n00 = (static_cast<float>(v00) - lv.black[s]) * lv.inv[s];
                        const float n10 = (static_cast<float>(v10) - lv.black[s]) * lv.inv[s];
                        const float n01 = (static_cast<float>(v01) - lv.black[s]) * lv.inv[s];
                        const float n11 = (static_cast<float>(v11) - lv.black[s]) * lv.inv[s];
                        const float x = lerp(lerp(n00, n10, ax), lerp(n01, n11, ax), ay) * gain;
                        drow[px] = x - r;
                    }
                }
            });
            parallelForRows(ph, [&](size_t r0, size_t r1) {
                for (size_t py = r0; py < r1; ++py) {
                    const size_t yA = py > 0 ? py - 1 : py;
                    const size_t yB = py + 1 < ph ? py + 1 : py;
                    float* aw = &accW[s][py * pw];
                    float* awd = &accWD[s][py * pw];
                    for (uint32_t px = 0; px < pw; ++px) {
                        const float d = dPlane[py * pw + px];
                        if (std::isnan(d))
                            continue;
                        const uint32_t xA = px > 0 ? px - 1 : px;
                        const uint32_t xB = px + 1 < pw ? px + 1 : px;
                        float sum = 0.0f;
                        int m = 0;
                        for (size_t yy = yA; yy <= yB; ++yy) {
                            const float* row = &dPlane[yy * pw];
                            for (uint32_t xx = xA; xx <= xB; ++xx) {
                                const float v = row[xx];
                                if (!std::isnan(v)) {
                                    sum += v;
                                    ++m;
                                }
                            }
                        }
                        const float dm = sum / static_cast<float>(m);
                        const uint16_t rr = refCfa[(2 * py + sy) * w + 2 * px + sx];
                        const float r = (static_cast<float>(rr) - refLv.black[s]) * refLv.inv[s];
                        const float var = std::max(nS[s] * std::max(r, 0.0f) + nO[s], 1e-12f)
                            * (2.0f / static_cast<float>(m));
                        const float e = dm * dm - var;
                        const float wgt = e > 0.0f ? std::exp(-e * invTwoRho / var) : 1.0f;
                        aw[px] += wgt;
                        awd[px] += wgt * d;
                    }
                }
            });
        }
        mergeMs += nowMs() - t1;
        ++res.stats.used;
        ++done;
        report(0.05f + 0.9f * static_cast<float>(done) / static_cast<float>(others));
    }
    if (cancel.cancelled())
        return cancelled();

    // ---- output: normalize, merge, back to CFA in place ----
    const double t2 = nowMs();
    std::vector<double> rowEff(ph, 0.0);
    parallelForRows(ph, [&](size_t r0, size_t r1) {
        for (size_t py = r0; py < r1; ++py) {
            double eff = 0.0;
            for (uint32_t px = 0; px < pw; ++px) {
                const size_t pi = py * pw + px;
                for (int s = 0; s < 4; ++s) {
                    const size_t ci = (2 * py + static_cast<size_t>(s >> 1)) * w + 2 * px
                        + static_cast<size_t>(s & 1);
                    const float sw = accW[s][pi];
                    eff += 1.0 + static_cast<double>(sw);
                    const uint16_t rr = refCfa[ci];
                    float v;
                    if (rr >= refLv.white) {
                        v = 1.0f;
                    } else {
                        const float r = (static_cast<float>(rr) - refLv.black[s]) * refLv.inv[s];
                        v = r + accWD[s][pi] / (1.0f + sw);
                    }
                    v = std::min(std::max(v, 0.0f), 1.0f);
                    refCfa[ci] = static_cast<uint16_t>(std::lround(v * 65535.0f));
                }
            }
            rowEff[py] = eff;
        }
    });
    // Odd trailing column/row (outside the plane grid): the reference.
    auto plainPixel = [&](uint32_t x, uint32_t y) {
        const size_t ci = static_cast<size_t>(y) * w + x;
        const int s = static_cast<int>(((y & 1u) << 1) | (x & 1u));
        const uint16_t rr = refCfa[ci];
        float v = rr >= refLv.white ? 1.0f
                                    : (static_cast<float>(rr) - refLv.black[s]) * refLv.inv[s];
        v = std::min(std::max(v, 0.0f), 1.0f);
        refCfa[ci] = static_cast<uint16_t>(std::lround(v * 65535.0f));
    };
    if (w & 1u)
        for (uint32_t y = 0; y < 2 * ph; ++y)
            plainPixel(w - 1, y);
    if (h & 1u)
        for (uint32_t x = 0; x < w; ++x)
            plainPixel(x, h - 1);
    double effSum = 0.0;
    for (uint32_t py = 0; py < ph; ++py)
        effSum += rowEff[py];
    mergeMs += nowMs() - t2;

    const float nEff = planeN > 0
        ? static_cast<float>(effSum / (4.0 * static_cast<double>(planeN)))
        : 1.0f;
    res.stats.meanEffectiveFrames = nEff;
    res.stats.alignMs = static_cast<float>(alignMs);
    res.stats.mergeMs = static_cast<float>(mergeMs);
    res.noise = np;
    if (np.valid) {
        for (int s = 0; s < 4; ++s) {
            res.noise.s[s] = np.s[s] / nEff;
            res.noise.o[s] = np.o[s] / nEff;
        }
    }
    res.meta = meta;
    for (int s = 0; s < 4; ++s)
        res.meta.black[s] = 0;
    res.meta.white = 65535;
    res.info = refInfo;
    for (int s = 0; s < 4; ++s)
        res.info.dynamicBlack[s] = -1;
    res.info.dynamicWhite = -1;
    res.info.bitDepth = 16;
    res.w = static_cast<int>(w);
    res.h = static_cast<int>(h);
    res.cfa = std::move(refCfa);
    report(1.0f);
    return Result<StackResult>::ok(std::move(res));
}

Result<void> writeStackDng(const std::string& path, const StackResult& r,
                           DngExtraMeta extra) {
    if (r.w <= 0 || r.h <= 0 ||
        r.cfa.size() != static_cast<size_t>(r.w) * static_cast<size_t>(r.h))
        return Result<void>::fail(ErrorCode::Unsupported,
                                  "writeStackDng: empty or mis-sized stack");
    FrameInfo info = r.info;
    info.width = static_cast<uint32_t>(r.w);
    info.height = static_cast<uint32_t>(r.h);
    info.bitDepth = 16;
    for (int s = 0; s < 4; ++s) info.dynamicBlack[s] = -1;
    info.dynamicWhite = -1;
    RawMeta meta = r.meta;
    for (int s = 0; s < 4; ++s) meta.black[s] = 0;
    meta.white = 65535;
    extra.imageDescription =
        stackDngDescription(r.stats.used + r.stats.rejected, r.stats.used);
    extra.hasNoiseProfile =
        dngNoiseProfilePlanes(r.noise, info.cfa, extra.noiseProfile);
    return writeCfaDng(path, r.cfa.data(), info, meta, extra);
}

} // namespace rawedit
