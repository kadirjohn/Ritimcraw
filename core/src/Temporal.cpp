// rawedit::Temporal — implementation. See Temporal.h for the design.
//
// Cost shape (single-thread, desktop -O2): the proxy is built from a
// stride-2 subsample of each 8x8 CFA block (4 samples, one per slot —
// pattern independent, ~4x cheaper than averaging all 64 samples); block
// matching runs on 1/8-scale proxies; the merge walks the full CFA once
// with a per-block weight lookup. Everything is single-threaded by
// contract (one Source per thread; the JNI bridge is single-thread).

#include <rawedit/Temporal.h>
#include <rawedit/Parallel.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <limits>

namespace rawedit {

namespace {

// ---- constants (documented in Temporal.h; collected here) ----
constexpr int kProxyShift = 3;           // 1/8 scale: 8x8 CFA px per proxy px
constexpr int kBlockSize = 16;           // proxy-px block edge (128 CFA px)
constexpr int kBlockShift = 4;
constexpr int kSearchRadius = 4;         // proxy px = 32 CFA px
constexpr float kMaxNeighborWeight = 0.40f; // researched 0.35-0.5 band
constexpr float kMeanLumaReject = 0.04f;    // 4% of normalized range
constexpr float kHistTvReject = 0.30f;      // TV distance of 32-bin histograms
constexpr float kMinBlockAcceptRate = 0.25f;
constexpr float kPixelGuardSigma = 6.0f;    // legacy per-pixel occlusion guard (temporalMergeRows)
constexpr int kHistBins = 32;
// Source-comparison research 2026-11-11 (FFmpeg/OpenCV/ginzburg study):
constexpr float kZeroBias = 0.5f;        // tie-break band around min cost, x floor
constexpr float kRegScale = 0.5f;        // MV regularization per proxy px, x floor
constexpr float kFloorQuantile = 0.25f;  // noise-floor quantile over winner MADs
constexpr float kFloorGate = 3.0f;       // hard gate: used MAD <= 3x measured floor
constexpr float kSeedAccept = 2.0f;      // item #4 early-accept: mean sub-SAD at
                                         // or below 2x the PREVIOUS pair-in-time's
                                         // floor skips the exhaustive scan
constexpr float kMinConfidence = 0.1f;   // ginzburg threshold: below this a
                                         // "gain" is matching noise, reject
// Source-comparison item #8 (FFmpeg scdet get_scene_score convention):
// MAFD = mean absolute frame difference x100 on the normalized proxies,
// reject > 10. The trend (memory) form uses the PREVIOUS pair's MAFD,
// supplied by the caller (bridge-owned cache, negative = unknown).
constexpr float kSceneCutMafd = 10.0f;

// V2 Bayer proxy / soft-taper / 2-px refinement constants:
constexpr float kSqrt2OverPi = 0.7978845608f; // E|N(0,1)|
constexpr float kProxyTaperFull = 1.25f;      // proxy MAD / expected static MAD
constexpr float kProxyTaperZero = 2.25f;
constexpr float kSubWindowZThresh = 3.10f;    // max signed-Z in any 4x4 proxy sub-window
constexpr float kSubWindowAdjZThresh = 2.25f; // adjacent 4x4 sub-windows same-sign Z
constexpr float kLineProjZThresh = 2.65f;     // max signed-Z across a 16-px row/col strip
constexpr float kPixelTaperFull = 1.55f;      // per-pixel residual plateau sigma
constexpr float kPixelTaperZero = 3.85f;      // per-pixel residual smooth cutoff sigma
constexpr float kPatchZTaperFull = 1.95f;     // 3x3 / 1x7 / 7x1 signed-Z plateau
constexpr float kPatchZTaperZero = 3.45f;
constexpr float kPatchQTaperFull = 1.45f;     // noise-subtracted Q excess RMS plateau
constexpr float kPatchQTaperZero = 2.65f;
constexpr float kPatchCellVarCap = 0.05f;     // max neighbor delta added to var estimate
constexpr int kFineRadiusCfa = 4;             // +-4 CFA px around seed
constexpr int kFineStepCfa = 2;               // even Bayer-preserving step
constexpr int kMaxShiftCfa = kSearchRadius << kProxyShift; // 32 CFA px
constexpr int kFbTolCfa = 2;                  // symmetric F/B check tolerance (CFA px)

double nowMs() {
    return std::chrono::duration<double, std::milli>(
               std::chrono::steady_clock::now().time_since_epoch())
        .count();
}

// 2x2 cell-position slot (0..3, the container's r/g/g/b order of
// RawMeta::black and NoiseProfile). Same indexing as Develop.cpp's
// cellSlot(y & 1, x & 1): black levels and noise profiles are indexed by
// CELL POSITION, not by color, and a 2x2 cell holds one site of each slot.
inline int cellSlot(uint32_t x, uint32_t y) {
    return static_cast<int>(((y & 1u) << 1) | (x & 1u));
}

// Normalized signal of one raw sample: per-slot black/white normalization
// (develop stage 1 math, mirrored exactly). Safe against a degenerate
// range (white <= black -> 1.0 denominator, as in Develop.cpp).
inline float normSignal(uint16_t v, const RawMeta& meta, int slot) {
    const float black = static_cast<float>(meta.black[slot]);
    const float white = static_cast<float>(meta.white);
    const float range = white > black ? white - black : 1.0f;
    return (static_cast<float>(v) - black) / range;
}

// Variance of one sample from the Camera2 model (normalized units), or the
// fallback sigma squared when the clip carries no profile.
inline float varOf(const NoiseProfile* np, float signal, int slot) {
    if (np && np->valid) {
        const float v = np->s[slot] * signal + np->o[slot];
        if (v > 1e-9f)
            return v;
    }
    const float f = temporalFallbackSigma();
    return f * f;
}

// Sigma of the DIFFERENCE of two independent samples (center and one
// neighbor, each with its own profile): sqrt(va + vn).
inline float sigmaDiff(const NoiseProfile* a, const NoiseProfile* b,
                       float signal, int slot) {
    return std::sqrt(varOf(a, signal, slot) + varOf(b, signal, slot));
}

// Diff std of the 8-tap LumaProxy (two 2x2 Bayer cells = 2 samples per slot).
// Averaging 8 samples scales variance by 2 / 64 = 1 / 32 across the 4 slots.
inline float proxySigmaDiff(const NoiseProfile* a, const NoiseProfile* b,
                            float signal) {
    float sum = 0.0f;
    for (int slot = 0; slot < 4; ++slot)
        sum += varOf(a, signal, slot) + varOf(b, signal, slot);
    return std::sqrt(sum * (1.0f / 32.0f));
}

// Mean single-sample diff sigma across the 4 Bayer slots.
inline float meanSlotSigmaDiff(const NoiseProfile* a, const NoiseProfile* b,
                               float signal) {
    float sum = 0.0f;
    for (int slot = 0; slot < 4; ++slot)
        sum += varOf(a, signal, slot) + varOf(b, signal, slot);
    return std::sqrt(sum * 0.25f);
}

// Smooth C1 Hermite plateau taper: 1 at/below a, 0 at/above b.
inline float smoothPlateauTaper(float z, float a, float b) {
    if (z <= a)
        return 1.0f;
    if (z >= b)
        return 0.0f;
    const float u = (z - a) / (b - a);
    return 1.0f - u * u * (3.0f - 2.0f * u);
}

// D4 (night-e6b) merge-loop speed path: the same variance arithmetic
// with the profile's POINTER LOADS and the valid-FLAG loads folded out
// of the per-pixel loop. A NoiseProfile is immutable for the duration of
// the merge (the caller owns it; the merge never writes), so reading
// s[slot]/o[slot]/valid once per merge and keeping them in a small
// per-slot table changes WHERE the loads happen, never the values:
// varOfPrepared performs exactly varOf's expression order —
//   valid slot:  v = s*signal + o; v > 1e-9 ? v : fallback^2
//   invalid:     fallback^2 (varOf's fall-through, constant)
// — the same fmadd, the same compare, the same result bits. Bit-identity
// is pinned by merge_rows_ab_bit_identical against the frozen reference
// (which keeps the per-pixel varOf over the raw pointers).
struct PreparedVarProfile {
    float s[4];
    float o[4];
    bool valid[4];
};

inline PreparedVarProfile prepareVarProfile(const NoiseProfile* np) {
    PreparedVarProfile p{};
    for (int slot = 0; slot < 4; ++slot) {
        p.valid[slot] = np && np->valid;
        if (p.valid[slot]) {
            p.s[slot] = np->s[slot];
            p.o[slot] = np->o[slot];
        }
    }
    return p;
}

inline float varOfPrepared(const PreparedVarProfile& p, float signal,
                           int slot) {
    if (p.valid[slot]) {
        const float v = p.s[slot] * signal + p.o[slot];
        if (v > 1e-9f)
            return v;
    }
    const float f = temporalFallbackSigma();
    return f * f;
}

// sqrt(va + vn) on the prepared tables — sigmaDiff's exact op order.
inline float sigmaDiffPrepared(const PreparedVarProfile& a,
                               const PreparedVarProfile& b,
                               float signal, int slot) {
    return std::sqrt(varOfPrepared(a, signal, slot)
                     + varOfPrepared(b, signal, slot));
}

// Temporal-distance decay of the weight cap (atadenoise get_weights): a
// neighbor k frame-durations out shares less temporal correlation, so
// its cap scales as 1/k, clamped to 1 at and below one duration. dPts
// of 0 (unspecified — direct callers, tests) decays nothing; the bridge
// owns PTS eligibility and passes the real deltas.
inline float distanceDecay(int64_t dPts, int64_t frameDurationUs) {
    if (dPts == 0 || frameDurationUs <= 0)
        return 1.0f;
    const int64_t d = dPts < 0 ? -dPts : dPts;
    const float k = static_cast<float>(d) / static_cast<float>(frameDurationUs);
    return std::min(1.0f, 1.0f / std::max(k, 1.0f));
}

// Even-CFA scaling of a proxy vector: proxy px = 8 CFA px, always even,
// so a warp offset never crosses CFA slots (no chroma bleed by
// construction). (Function so the invariant is stated once.)
inline int proxyToCfa(int d) { return d << kProxyShift; }

// Full-res block geometry: one proxy block is 128x128 CFA px, and the
// merge feathers block fields over the outer quarter of each block edge.
constexpr int kBlockCfaShift = kProxyShift + kBlockShift; // 7
constexpr int kBlockCfa = 1 << kBlockCfaShift;           // 128
constexpr int kFeatherCfa = kBlockCfa / 4;               // 32 (25% a side)

// OBMC feather candidates along one axis. `u` is the pixel's position
// within its 128-px block; inside the outer 32-px bands the adjacent
// block shares the pixel with complementary linear ramps (50/50 at the
// boundary itself, continuous into the plateau outside the bands).
// hasLeft/hasRight say whether the adjacent block exists on this
// neighbor's grid; a missing adjacent block leaves the containing block
// alone. Weights renormalize at the pixel level over ACCEPTED blocks
// only, so a rejected block never contributes a sample or a weight.
// Returns the candidate count (1 or 2); offs are block-index offsets
// from the containing block.
inline int axisCandidates(uint32_t u, bool hasLeft, bool hasRight,
                          int offs[2], float wts[2]) {
    if (u < static_cast<uint32_t>(kFeatherCfa) && hasLeft) {
        offs[0] = -1;
        wts[0] = static_cast<float>(kFeatherCfa - u) / (2.0f * kFeatherCfa);
        offs[1] = 0;
        wts[1] = static_cast<float>(kFeatherCfa + u) / (2.0f * kFeatherCfa);
        return 2;
    }
    if (u >= static_cast<uint32_t>(kBlockCfa - kFeatherCfa) && hasRight) {
        offs[0] = 0;
        wts[0] = static_cast<float>(kBlockCfa + kFeatherCfa - u)
            / (2.0f * kFeatherCfa);
        offs[1] = 1;
        wts[1] = static_cast<float>(u - (kBlockCfa - kFeatherCfa))
            / (2.0f * kFeatherCfa);
        return 2;
    }
    offs[0] = 0;
    wts[0] = 1.0f;
    return 1;
}

// Per-column feather/ramp cache for the merge loop (D4 night-e6b, idea 2
// "blok esleme/kuvvet tablolarinin onhesabi" applied to the OBMC axis):
// axisCandidates(uX, hasLeft, hasRight) is a pure function of the
// pixel's position within its 128-px block column, and the whole 128-px
// run of a block computes the SAME candidate pair (offs fixed, weights a
// linear ramp of uX). The old loop recomputed both float divisions for
// every pixel of every row; the merge loop now fills this cache once per
// row (w entries: the frame edge blocks clamp, so the last block's ramp
// covers the tail) and reads plain floats inside the x loop. The values
// are EXACTLY the values axisCandidates returned before — the same
// expressions, evaluated once per column instead of once per pixel-row —
// so the merge output is bit-identical (pinned by
// merge_rows_ab_bit_identical against temporalMergeRowsReference, which
// keeps the per-pixel recompute).
struct ColumnCandidates {
    int offs[2];
    float wts[2];
    int count = 1;
};

inline void fillColumnCandidates(std::vector<ColumnCandidates>& cols,
                                 uint32_t w, uint32_t maxBx) {
    cols.resize(w);
    for (uint32_t x = 0; x < w; ++x) {
        const uint32_t bx = std::min(x >> kBlockCfaShift, maxBx);
        const uint32_t uX = x & (kBlockCfa - 1);
        ColumnCandidates& c = cols[x];
        c.count = axisCandidates(uX, bx > 0, bx + 1 < maxBx + 1,
                                 c.offs, c.wts);
    }
}

// One neighbor's full evaluation, shared by prev/next.
struct NeighborEval {
    bool present = false;
    bool eligible = false;    // passed the global gates
    float acceptRate = 0.0f;  // fraction of blocks passing local gates
    float meanWeight = 0.0f;  // mean weight actually applied (post-merge)
    float noiseFloor = 0.0f;  // measured 25th-pct winner MAD (diagnostic)
    float mafd = 0.0f;        // this pair's scene-score (item #8, diagnostic)
    float meanOffset = 0.0f;  // global proxy mean(center) - mean(neighbor)
    LumaProxy proxy;          // kept alive for the merge (warp reuse)
    std::vector<MotionVector> fwd;  // center -> neighbor, per block (proxy px)
    // neighbor -> center: the F/B consistency anchor. NEVER seeded (item
    // #4) — inflating F/B agreement is the ghost direction. The PREV
    // side's copy is the collocated predictor for the next side's seeded
    // forward search (it is a full-search field by construction).
    std::vector<MotionVector> bwd;
    std::vector<int> warpDxCfa;     // final per-block CFA-px x warp (always even)
    std::vector<int> warpDyCfa;     // final per-block CFA-px y warp (always even)
    std::vector<float> blockWeight; // final per-block weight (0 = rejected)
    uint32_t bw = 0, bh = 0;        // block grid dims
};

} // namespace

bool temporalNeighborEligible(int64_t dPts, int64_t frameDurationUs) {
    if (frameDurationUs <= 0)
        return false;
    const int64_t d = dPts < 0 ? -dPts : dPts;
    return d > 0 && d <= (3 * frameDurationUs) / 2;
}

LumaProxy buildLumaProxy(const uint16_t* cfa, const FrameInfo& info,
                         const RawMeta& meta) {
    LumaProxy p;
    if (!cfa || info.width < 32u || info.height < 32u)
        return p;
    const uint32_t w = info.width, h = info.height;
    p.w = w >> kProxyShift;
    p.h = h >> kProxyShift;
    // Block matching needs at least a 2x2 block grid (a 16x16-px block
    // grid); smaller frames keep an empty proxy and are rejected.
    if (p.w < 2u * kBlockSize || p.h < 2u * kBlockSize) {
        p.w = p.h = 0;
        p.v.clear();
        return p;
    }
    p.v.assign(static_cast<size_t>(p.w) * p.h, 0.0f);

    // Proxy pixel (px, py) = mean of two disjoint 2x2 Bayer cells inside the
    // 8x8 tile: (0..1, 0..1) and (4..5, 4..5). Every 2x2 CFA slot contributes
    // 2 samples (1/4 weight each), keeping RGGB/BGGR/GRBG/GBRG symmetric
    // while capturing G, R and B motion proportionally without aliasing.
    for (uint32_t py = 0; py < p.h; ++py) {
        const uint32_t y0 = py << kProxyShift;
        for (uint32_t px = 0; px < p.w; ++px) {
            const uint32_t x0 = px << kProxyShift;
            const int s00 = cellSlot(x0, y0);
            const int s10 = cellSlot(x0 + 1, y0);
            const int s01 = cellSlot(x0, y0 + 1);
            const int s11 = cellSlot(x0 + 1, y0 + 1);
            const size_t r0 = static_cast<size_t>(y0) * w + x0;
            const size_t r1 = static_cast<size_t>(y0 + 1) * w + x0;
            const size_t r4 = static_cast<size_t>(y0 + 4) * w + (x0 + 4);
            const size_t r5 = static_cast<size_t>(y0 + 5) * w + (x0 + 4);
            const float sum =
                normSignal(cfa[r0], meta, s00)
                + normSignal(cfa[r0 + 1], meta, s10)
                + normSignal(cfa[r1], meta, s01)
                + normSignal(cfa[r1 + 1], meta, s11)
                + normSignal(cfa[r4], meta, s00)
                + normSignal(cfa[r4 + 1], meta, s10)
                + normSignal(cfa[r5], meta, s01)
                + normSignal(cfa[r5 + 1], meta, s11);
            p.v[static_cast<size_t>(py) * p.w + px] = sum * 0.125f;
        }
    }
    return p;
}

namespace {

// SAD of the 16x16 block at proxy origin (bx, by) of `a` against `b`
// shifted by (dx, dy), on the 2x2-subsampled lattice (64 samples).
// Out-of-bounds b samples edge-replicate (only edge blocks ever hit it).
float blockSadSub(const LumaProxy& a, const LumaProxy& b,
                  uint32_t bx, uint32_t by, int dx, int dy) {
    float sad = 0.0f;
    for (int y = 0; y < kBlockSize; y += 2) {
        int sy = static_cast<int>(by) + y + dy;
        sy = std::min(std::max(sy, 0), static_cast<int>(b.h) - 1);
        const float* aRow = &a.v[static_cast<size_t>(by + y) * a.w + bx];
        const float* bRow = &b.v[static_cast<size_t>(sy) * b.w];
        for (int x = 0; x < kBlockSize; x += 2) {
            int sx = static_cast<int>(bx) + x + dx;
            sx = std::min(std::max(sx, 0), static_cast<int>(b.w) - 1);
            sad += std::fabs(aRow[x] - bRow[sx]);
        }
    }
    return sad;
}

// Full-sampling mean absolute difference for the winner (256 samples).
// meanOffset (source-comparison item #9, mean-normalized SAD): subtracted
// from every sample difference before the absolute value. The merge passes
// the pair's GLOBAL proxy mean difference (what the mean-luma gate already
// computes), so auto-exposure micro-flicker — a uniform level step between
// adjacent frames — no longer inflates winner MADs, the measured noise
// floor, and the static-path residual. Deliberately GLOBAL, not per-block:
// a per-block mean subtraction zeroes the residual of a local content
// change (measured: a block brightening by 0.30 of range drops from MAD
// 0.300 to 0.0035 ~= the noise floor, i.e. a guaranteed ghost), while the
// global offset keeps it (measured 0.225 >> noise -> rejected). Uniform
// steps are bounded by the 4% mean-luma gate; the search cost
// (blockSadSub) stays plain — the measured argmin shift under flicker is
// +0.15-0.35% p50, noise level.
float blockMadFull(const LumaProxy& a, const LumaProxy& b,
                   uint32_t bx, uint32_t by, int dx, int dy,
                   float meanOffset) {
    float sad = 0.0f;
    for (int y = 0; y < kBlockSize; ++y) {
        int sy = static_cast<int>(by) + y + dy;
        sy = std::min(std::max(sy, 0), static_cast<int>(b.h) - 1);
        const float* aRow = &a.v[static_cast<size_t>(by + y) * a.w + bx];
        const float* bRow = &b.v[static_cast<size_t>(sy) * b.w];
        for (int x = 0; x < kBlockSize; ++x) {
            int sx = static_cast<int>(bx) + x + dx;
            sx = std::min(std::max(sx, 0), static_cast<int>(b.w) - 1);
            sad += std::fabs((aRow[x] - bRow[sx]) - meanOffset);
        }
    }
    return sad / float(kBlockSize * kBlockSize);
}

// Global gates on the proxies: mean luma shift + histogram TV distance.
// Both computed once per neighbor; either failing rejects it.
// meanDiffOut (optional) receives the pair's proxy mean difference
// mean(c) - mean(n) — the #9 de-bias offset, already computed for the
// mean-luma gate, handed to the caller at zero extra cost.
bool globalGatesPass(const LumaProxy& c, const LumaProxy& n,
                     float* meanDiffOut = nullptr,
                     float* mafdOut = nullptr,
                     float prevPairMafd = -1.0f) {
    // Mean luma shift (sudden exposure jump: not a cut, still unsafe).
    float mc = 0.0f, mn = 0.0f;
    for (size_t i = 0; i < c.v.size(); ++i)
        mc += c.v[i];
    for (size_t i = 0; i < n.v.size(); ++i)
        mn += n.v[i];
    mc /= static_cast<float>(c.v.size());
    mn /= static_cast<float>(n.v.size());
    if (meanDiffOut)
        *meanDiffOut = mc - mn;

    // MAFD scene-cut gate (source-comparison item #8, FFmpeg scdet
    // get_scene_score convention): mean |center - neighbor| x100 on the
    // normalized proxies, reject > 10. Memoryless on its own; the TREND
    // form compares against the caller-supplied MAFD of the PREVIOUS pair
    // in time (bridge-owned cache; negative = unknown, delta inactive) —
    // reject when the pair-to-pair MAFD JUMPS by more than the threshold
    // (a cut inside an otherwise continuous sequence shows up as the
    // jump). Measured margin on the 4K fixture: quiet pairs 0.37-0.38 vs
    // the 10 gate; a same-histogram structure cut reads 4.08 (below the
    // MAFD gate — the accept-rate gate already rejects it), a fence cut
    // 19.55, a fence slide 39.99 (both already rejected by the histogram
    // gates today). The value is the pre-match early exit: cuts with
    // near-equal histograms and means pay the ~11 ms match cost before
    // the local gates drop them. The score is computed (and reported)
    // BEFORE the mean-luma gate's early return on purpose: a cut that
    // also shifts exposure must still leave its true MAFD in the
    // bridge's trend cache, or the pair after it would compare against a
    // fake quiet 0 and the trend blast radius would silently vanish.
    float mad = 0.0f;
    for (size_t i = 0; i < c.v.size(); ++i)
        mad += std::fabs(c.v[i] - n.v[i]);
    mad *= 100.0f / static_cast<float>(c.v.size());
    if (mafdOut)
        *mafdOut = mad;
    if (std::fabs(mc - mn) > kMeanLumaReject)
        return false;
    if (mad > kSceneCutMafd)
        return false;
    if (prevPairMafd >= 0.0f && std::fabs(mad - prevPairMafd) > kSceneCutMafd)
        return false;

    // Align by global mean delta inside histogram comparison when the pair
    // already passed the 4% mean-luma & MAFD gates, so uniform AE micro-flicker
    // never trips histogram-TV scene cut even with tightly concentrated proxies.
    const float aeShift = mc - mn;
    int hc[kHistBins] = {0};
    int hn[kHistBins] = {0};
    for (size_t i = 0; i < c.v.size(); ++i) {
        const int b = std::min(std::max(static_cast<int>(c.v[i] * kHistBins), 0),
                               kHistBins - 1);
        ++hc[b];
    }
    for (size_t i = 0; i < n.v.size(); ++i) {
        const int b = std::min(std::max(static_cast<int>((n.v[i] + aeShift) * kHistBins), 0),
                               kHistBins - 1);
        ++hn[b];
    }
    const float inv = 1.0f / static_cast<float>(c.v.size());
    float tv = 0.0f;
    for (int i = 0; i < kHistBins; ++i)
        tv += std::fabs(static_cast<float>(hc[i] - hn[i])) * inv;
    return tv * 0.5f <= kHistTvReject;
}

} // namespace

void matchProxyBlocks(const LumaProxy& center, const LumaProxy& neighbor,
                      std::vector<MotionVector>& out, uint32_t& outW,
                      uint32_t& outH, float meanOffset) {
    outW = center.w / kBlockSize;
    outH = center.h / kBlockSize;
    out.assign(static_cast<size_t>(outW) * outH, MotionVector{});
    if (neighbor.w != center.w || neighbor.h != center.h || outW == 0 || outH == 0)
        return;

    // D4 idea 1 (row parallelism): each output block is an INDEPENDENT
    // argmin over its own 81 candidates (no cross-block state), so the
    // block rows go through parallelForRows. Bit-exactness: the merge
    // output is a pure function of the field, and the field is a pure
    // function of the inputs — the row split only changes WHICH thread
    // computes which block, never the arithmetic (same expressions, same
    // order per block). Pinned by the golden checksums and the A/B test
    // (the serial fallback path is the same code).
    parallelForRows(outH, [&](size_t rowBegin, size_t rowEnd) {
    for (uint32_t by = static_cast<uint32_t>(rowBegin); by < static_cast<uint32_t>(rowEnd); ++by) {
        for (uint32_t bx = 0; bx < outW; ++bx) {
            const uint32_t ox = bx * kBlockSize;
            const uint32_t oy = by * kBlockSize;
            int bestDx = 0, bestDy = 0;
            float bestSad = blockSadSub(center, neighbor, ox, oy, 0, 0);
            for (int dy = -kSearchRadius; dy <= kSearchRadius; ++dy) {
                for (int dx = -kSearchRadius; dx <= kSearchRadius; ++dx) {
                    if (dx == 0 && dy == 0)
                        continue;
                    const float sad = blockSadSub(center, neighbor, ox, oy, dx, dy);
                    if (sad < bestSad) {
                        bestSad = sad;
                        bestDx = dx;
                        bestDy = dy;
                    }
                }
            }
            MotionVector mv;
            mv.dx = bestDx;
            mv.dy = bestDy;
            mv.mad = blockMadFull(center, neighbor, ox, oy, bestDx, bestDy,
                                  meanOffset);
            out[static_cast<size_t>(by) * outW + bx] = mv;
        }
    }
    });
}

void matchProxyBlocksSeeded(const LumaProxy& center, const LumaProxy& neighbor,
                           const std::vector<MotionVector>& seed, float accept,
                           std::vector<MotionVector>& out, uint32_t& outW,
                           uint32_t& outH, float meanOffset) {
    outW = center.w / kBlockSize;
    outH = center.h / kBlockSize;
    out.assign(static_cast<size_t>(outW) * outH, MotionVector{});
    if (neighbor.w != center.w || neighbor.h != center.h || outW == 0 || outH == 0)
        return;
    // Empty / wrong-size seed: plain full scan (the conservative default —
    // every gate input then comes from the exhaustive search).
    const bool seeded = seed.size() == static_cast<size_t>(outW) * outH;
    // Early-accept threshold, EPZS-style (item #4): accept the better of
    // {(0,0), collocated} without the 81-scan when its MEAN subsampled
    // SAD (sum / 64 samples — the same scale as the winner MAD and the
    // floor) is already <= accept. accept = 2x the PREVIOUS pair-in-time's
    // floor is the production value (the current pair's floor does not
    // exist before its search); a non-positive accept disables the early
    // accept and every block runs the full scan, keeping the field a
    // true argmin wherever the predictor is untrusted.
    const float invSub =
        1.0f / static_cast<float>((kBlockSize / 2) * (kBlockSize / 2));
    const float thresh = accept > 0.0f ? accept : std::numeric_limits<float>::max();

    // D4 idea 1 (row parallelism): same independence argument as
    // matchProxyBlocks — the seed is READ-ONLY and each block's
    // early-accept/scan decision touches only its own inputs. Row split
    // changes the executing thread, never the arithmetic.
    parallelForRows(outH, [&](size_t rowBegin, size_t rowEnd) {
    for (uint32_t by = static_cast<uint32_t>(rowBegin); by < static_cast<uint32_t>(rowEnd); ++by) {
        for (uint32_t bx = 0; bx < outW; ++bx) {
            const uint32_t ox = bx * kBlockSize;
            const uint32_t oy = by * kBlockSize;
            const size_t bi = static_cast<size_t>(by) * outW + bx;
            int bestDx = 0, bestDy = 0;
            float bestSad = blockSadSub(center, neighbor, ox, oy, 0, 0);
            bool early = false;
            if (seeded) {
                // Collocated predictor FIRST (velocity continuation): the
                // same block's vector on the previous pair-in-time. Only a
                // STRICT improvement displaces zero — the tie goes to
                // (0,0), the zero-bias direction.
                const MotionVector& s = seed[bi];
                if (s.dx != 0 || s.dy != 0) {
                    const float sad = blockSadSub(center, neighbor, ox, oy,
                                                  s.dx, s.dy);
                    if (sad < bestSad) {
                        bestSad = sad;
                        bestDx = s.dx;
                        bestDy = s.dy;
                    }
                }
                // Early accept (EPZS-style, item #4): the predictor held —
                // no 81-candidate scan for this block.
                early = bestSad * invSub <= thresh;
            }
            if (!early) {
                for (int dy = -kSearchRadius; dy <= kSearchRadius; ++dy) {
                    for (int dx = -kSearchRadius; dx <= kSearchRadius; ++dx) {
                        if (dx == 0 && dy == 0)
                            continue;
                        const float sad = blockSadSub(center, neighbor,
                                                       ox, oy, dx, dy);
                        if (sad < bestSad) {
                            bestSad = sad;
                            bestDx = dx;
                            bestDy = dy;
                        }
                    }
                }
            }
            MotionVector mv;
            mv.dx = bestDx;
            mv.dy = bestDy;
            mv.mad = blockMadFull(center, neighbor, ox, oy, bestDx, bestDy,
                                  meanOffset);
            out[bi] = mv;
        }
    }
    });
}

namespace {

// Pass 2 of forward matching: re-decide each vector with the measured
// noise floor known (source-comparison 2026-11-11 items: zero-bias
// tie-break + MV regularization). cost = mean subsampled SAD +
// kRegScale*floor per proxy px of |mv - pred| (FFmpeg minterpolate
// get_sbad); the predictor is the per-axis median of the already-decided
// left / top / top-right vectors (EPZS-style spatial predictor — needs
// no cross-frame state, so the merge stays stateless/scrub-safe).
// Candidates within kZeroBias*floor of the best cost are ties, and ties
// go to the SHORTEST vector (ginzburg _argmin_zero_biased): inside the
// tie band every offset is statistically equivalent, and the shortest
// one cannot invent motion that is not there. Raster order guarantees
// the predictors are already decided when read.
void refineForward(const LumaProxy& c, const LumaProxy& n, float floor,
                   std::vector<MotionVector>& fwd,
                   uint32_t bw, uint32_t bh, float meanOffset) {
    const float tol = kZeroBias * floor;
    const float reg = kRegScale * floor;
    const float invSub =
        1.0f / static_cast<float>((kBlockSize / 2) * (kBlockSize / 2));
    const auto median3 = [](int a, int b, int m) {
        return std::max(std::min(a, b), std::min(std::max(a, b), m));
    };
    for (uint32_t by = 0; by < bh; ++by) {
        for (uint32_t bx = 0; bx < bw; ++bx) {
            const uint32_t ox = bx * kBlockSize;
            const uint32_t oy = by * kBlockSize;

            // Spatial predictor from decided neighbors (mean of two —
            // FFmpeg's P_MEDIAN -> P_AVERAGE fallback).
            int pvx = 0, pvy = 0;
            {
                const MotionVector* cands[3];
                int nc = 0;
                if (bx > 0)
                    cands[nc++] = &fwd[static_cast<size_t>(by) * bw + (bx - 1)];
                if (by > 0)
                    cands[nc++] = &fwd[static_cast<size_t>(by - 1) * bw + bx];
                if (by > 0 && bx + 1 < bw)
                    cands[nc++] = &fwd[static_cast<size_t>(by - 1) * bw + (bx + 1)];
                if (nc == 1) {
                    pvx = cands[0]->dx;
                    pvy = cands[0]->dy;
                } else if (nc == 2) {
                    pvx = (cands[0]->dx + cands[1]->dx) / 2;
                    pvy = (cands[0]->dy + cands[1]->dy) / 2;
                } else if (nc == 3) {
                    pvx = median3(cands[0]->dx, cands[1]->dx, cands[2]->dx);
                    pvy = median3(cands[0]->dy, cands[1]->dy, cands[2]->dy);
                }
            }

            // (0,0) first: bestNorm2 = 0 means zero is only displaced by
            // a candidate strictly better than tol beyond it — the bias
            // is structural, not a tie-break afterthought.
            int bestDx = 0, bestDy = 0;
            float bestNorm2 = 0.0f;
            float bestCost =
                blockSadSub(c, n, ox, oy, 0, 0) * invSub
                + reg * static_cast<float>(std::abs(pvx) + std::abs(pvy));
            for (int dy = -kSearchRadius; dy <= kSearchRadius; ++dy) {
                for (int dx = -kSearchRadius; dx <= kSearchRadius; ++dx) {
                    if (dx == 0 && dy == 0)
                        continue;
                    const float cost =
                        blockSadSub(c, n, ox, oy, dx, dy) * invSub
                        + reg * static_cast<float>(std::abs(dx - pvx)
                                                 + std::abs(dy - pvy));
                    const int n2 = dx * dx + dy * dy;
                    if (cost < bestCost - tol
                        || (cost <= bestCost + tol && n2 < bestNorm2)) {
                        bestCost = cost;
                        bestDx = dx;
                        bestDy = dy;
                        bestNorm2 = n2;
                    }
                }
            }
            MotionVector mv;
            mv.dx = bestDx;
            mv.dy = bestDy;
            mv.mad = blockMadFull(c, n, ox, oy, bestDx, bestDy, meanOffset);
            fwd[static_cast<size_t>(by) * bw + bx] = mv;
        }
    }
}

// 4x4 proxy sub-window + 16-tap row/column projection check inside a 16x16
// proxy block. Detects narrow low-contrast moving edges whose whole-block MAD0
// is diluted below the noise-floor / block-taper gate.
bool blockSubWindowAnomaly(const LumaProxy& c, const LumaProxy& n,
                           uint32_t ox, uint32_t oy, float meanOffset,
                           float sigProxy) {
    if (sigProxy <= 1e-9f)
        return false;
    // Both 4x4 sub-windows (16 samples) and 16-px row/col strips (16 samples)
    // have signed-sum std = 4 * sigProxy.
    const float invSubStd = 1.0f / (4.0f * sigProxy);
    float colSum[16] = {};
    float rowSum[16] = {};
    float zGrid[4][4] = {};
    for (int y = 0; y < 16; ++y) {
        const size_t crow = static_cast<size_t>(oy + y) * c.w + ox;
        const size_t nrow = static_cast<size_t>(oy + y) * n.w + ox;
        const int wy = y >> 2;
        float rSum = 0.0f;
        for (int x = 0; x < 16; ++x) {
            const float d = (c.v[crow + x] - n.v[nrow + x]) - meanOffset;
            rSum += d;
            colSum[x] += d;
            zGrid[wy][x >> 2] += d;
        }
        rowSum[y] = rSum;
        if (std::fabs(rSum * invSubStd) >= kLineProjZThresh)
            return true;
    }
    for (int i = 0; i < 16; ++i) {
        if (std::fabs(colSum[i] * invSubStd) >= kLineProjZThresh)
            return true;
    }
    for (int wy = 0; wy < 4; ++wy) {
        for (int wx = 0; wx < 4; ++wx) {
            zGrid[wy][wx] *= invSubStd;
            if (std::fabs(zGrid[wy][wx]) >= kSubWindowZThresh)
                return true;
        }
    }
    for (int wy = 0; wy < 4; ++wy) {
        for (int wx = 0; wx < 4; ++wx) {
            const float z = zGrid[wy][wx];
            if (std::fabs(z) < kSubWindowAdjZThresh)
                continue;
            if (wx + 1 < 4 && std::fabs(zGrid[wy][wx + 1]) >= kSubWindowAdjZThresh
                && (z * zGrid[wy][wx + 1] > 0.0f))
                return true;
            if (wy + 1 < 4 && std::fabs(zGrid[wy + 1][wx]) >= kSubWindowAdjZThresh
                && (z * zGrid[wy + 1][wx] > 0.0f))
                return true;
        }
    }
    return false;
}

// 4-channel normalized Bayer cell SAD over a lattice of 2x2 cells inside a
// 128x128 CFA block (step >= 4, origin aligned to even CFA coordinates).
// Evaluates all 4 Bayer slots independently so pure-G or isoluminant chroma
// edges cannot cancel out. Pre-caching source cells keeps neighbor search cheap.
struct BlockCellLattice {
    static constexpr int kStrideFine = 8; // 16x16 = 256 cells -> 1024 CFA samples
    static constexpr int kDimFine = kBlockCfa / kStrideFine; // 16
    static constexpr int kCountFine = kDimFine * kDimFine;   // 256
    float src[kCountFine][4];
    int sx[kCountFine];
    int sy[kCountFine];
};

void buildBlockCellLattice(const uint16_t* img, uint32_t w, uint32_t h,
                           const RawMeta& meta, int oxCfa, int oyCfa,
                           BlockCellLattice& out) {
    int idx = 0;
    for (int j = 0; j < BlockCellLattice::kDimFine; ++j) {
        const int y = std::min(std::max(oyCfa + 4 + j * BlockCellLattice::kStrideFine, 0),
                               static_cast<int>(h) - 2) & ~1;
        for (int i = 0; i < BlockCellLattice::kDimFine; ++i) {
            const int x = std::min(std::max(oxCfa + 4 + i * BlockCellLattice::kStrideFine, 0),
                                   static_cast<int>(w) - 2) & ~1;
            out.sx[idx] = x;
            out.sy[idx] = y;
            const size_t r0 = static_cast<size_t>(y) * w + x;
            const size_t r1 = static_cast<size_t>(y + 1) * w + x;
            out.src[idx][0] = normSignal(img[r0], meta, 0);
            out.src[idx][1] = normSignal(img[r0 + 1], meta, 1);
            out.src[idx][2] = normSignal(img[r1], meta, 2);
            out.src[idx][3] = normSignal(img[r1 + 1], meta, 3);
            ++idx;
        }
    }
}

float scoreCellLattice(const BlockCellLattice& cLat, const uint16_t* dst,
                       uint32_t w, uint32_t h, const RawMeta& meta,
                       int dxCfa, int dyCfa, float meanOffset) {
    float sad = 0.0f;
    const int maxX = static_cast<int>(w) - 2;
    const int maxY = static_cast<int>(h) - 2;
    for (int i = 0; i < BlockCellLattice::kCountFine; ++i) {
        const int nx = std::min(std::max(cLat.sx[i] + dxCfa, 0), maxX) & ~1;
        const int ny = std::min(std::max(cLat.sy[i] + dyCfa, 0), maxY) & ~1;
        const size_t r0 = static_cast<size_t>(ny) * w + nx;
        const size_t r1 = static_cast<size_t>(ny + 1) * w + nx;
        sad += std::fabs((cLat.src[i][0] - normSignal(dst[r0], meta, 0)) - meanOffset);
        sad += std::fabs((cLat.src[i][1] - normSignal(dst[r0 + 1], meta, 1)) - meanOffset);
        sad += std::fabs((cLat.src[i][2] - normSignal(dst[r1], meta, 2)) - meanOffset);
        sad += std::fabs((cLat.src[i][3] - normSignal(dst[r1 + 1], meta, 3)) - meanOffset);
    }
    return sad / static_cast<float>(BlockCellLattice::kCountFine * 4);
}

// Dense (stride-4 -> 32x32 = 1024 cells -> 4096 CFA samples) verification
// comparing candidate against zero motion, also returning sub-block peak gain
// on 4x4=16 localized windows so narrow moving edges are never drowned out.
void denseCellVerify(const uint16_t* center, const uint16_t* neighbor,
                     uint32_t w, uint32_t h, const RawMeta& meta,
                     int oxCfa, int oyCfa, int dxCfa, int dyCfa,
                     float meanOffset, float sigSample,
                     float& outMad0, float& outMadBest, float& outSubGain) {
    constexpr int kStep = 4;
    constexpr int kDim = kBlockCfa / kStep; // 32 cells per edge
    constexpr int kWin = kDim / 4;          // 8 cells per sub-window (4x4 grid)
    const int maxX = static_cast<int>(w) - 2;
    const int maxY = static_cast<int>(h) - 2;
    double sum0 = 0.0, sumBest = 0.0;
    double sumWin0[16] = {}, sumWinBest[16] = {};
    double signedWin0[16] = {};
    for (int j = 0; j < kDim; ++j) {
        const int y = std::min(std::max(oyCfa + 2 + j * kStep, 0), maxY) & ~1;
        const int ny = std::min(std::max(y + dyCfa, 0), maxY) & ~1;
        const int wy = j / kWin;
        for (int i = 0; i < kDim; ++i) {
            const int x = std::min(std::max(oxCfa + 2 + i * kStep, 0), maxX) & ~1;
            const int nx = std::min(std::max(x + dxCfa, 0), maxX) & ~1;
            const int wi = wy * 4 + (i / kWin);
            const size_t cr0 = static_cast<size_t>(y) * w + x;
            const size_t cr1 = static_cast<size_t>(y + 1) * w + x;
            const size_t br0 = static_cast<size_t>(ny) * w + nx;
            const size_t br1 = static_cast<size_t>(ny + 1) * w + nx;
            const size_t cr[4] = {cr0, cr0 + 1, cr1, cr1 + 1};
            const size_t br[4] = {br0, br0 + 1, br1, br1 + 1};
            for (int s = 0; s < 4; ++s) {
                const float cV = normSignal(center[cr[s]], meta, s);
                const float zV = normSignal(neighbor[cr[s]], meta, s);
                const float bV = normSignal(neighbor[br[s]], meta, s);
                const float r0 = (cV - zV) - meanOffset;
                const float rb = (cV - bV) - meanOffset;
                const float a0 = std::fabs(r0);
                const float ab = std::fabs(rb);
                sum0 += a0;
                sumBest += ab;
                sumWin0[wi] += a0;
                sumWinBest[wi] += ab;
                signedWin0[wi] += r0;
            }
        }
    }
    constexpr double kInvN = 1.0 / (kDim * kDim * 4);
    outMad0 = static_cast<float>(sum0 * kInvN);
    outMadBest = static_cast<float>(sumBest * kInvN);

    // Localized gain over sub-windows that actually changed at zero motion.
    // 64 cells * 4 = 256 samples per sub-window -> std of signed sum = 16 * sigSample.
    const float subStd = 16.0f * std::max(sigSample, 1e-6f);
    double active0 = 0.0, activeBest = 0.0;
    int activeCnt = 0;
    for (int wi = 0; wi < 16; ++wi) {
        if (std::fabs(static_cast<float>(signedWin0[wi])) / subStd >= 2.5f) {
            active0 += sumWin0[wi];
            activeBest += sumWinBest[wi];
            ++activeCnt;
        }
    }
    if (activeCnt > 0 && active0 > 1e-9) {
        outSubGain = static_cast<float>((active0 - activeBest) / active0);
    } else {
        outSubGain = outMad0 > 1e-9f ? (outMad0 - outMadBest) / outMad0 : 0.0f;
    }
}

struct FineMotionResult {
    int dxCfa = 0;
    int dyCfa = 0;
    float mad0 = 0.0f;
    float madBest = 0.0f;
    float subGain = 0.0f;
    bool fbConsistent = false;
};

FineMotionResult refineBlockMotionCfa(const uint16_t* center,
                                      const uint16_t* neighbor,
                                      uint32_t w, uint32_t h,
                                      const RawMeta& meta,
                                      int oxCfa, int oyCfa,
                                      int coarseDxCfa, int coarseDyCfa,
                                      int predDxCfa, int predDyCfa,
                                      float meanOffset, float sigSample) {
    FineMotionResult res;
    BlockCellLattice cLat;
    buildBlockCellLattice(center, w, h, meta, oxCfa, oyCfa, cLat);

    // Deduplicate evaluated (dx, dy) pairs on [-32..+32] step 2 -> [-16..+16] index (33x33).
    uint64_t visited[33] = {};
    auto markAndCheck = [&](int dxCfa, int dyCfa) -> bool {
        if (dxCfa < -kMaxShiftCfa || dxCfa > kMaxShiftCfa
            || dyCfa < -kMaxShiftCfa || dyCfa > kMaxShiftCfa)
            return false;
        const int ix = (dxCfa >> 1) + 16;
        const int iy = (dyCfa >> 1) + 16;
        const uint64_t bit = 1ull << ix;
        if (visited[iy] & bit)
            return false;
        visited[iy] |= bit;
        return true;
    };

    const int seedX[3] = {0, coarseDxCfa, predDxCfa};
    const int seedY[3] = {0, coarseDyCfa, predDyCfa};

    int bestDx = 0, bestDy = 0;
    float bestSad = scoreCellLattice(cLat, neighbor, w, h, meta, 0, 0, meanOffset);
    markAndCheck(0, 0);

    for (int s = 0; s < 3; ++s) {
        const int sx = (seedX[s] & ~1);
        const int sy = (seedY[s] & ~1);
        for (int dy = -kFineRadiusCfa; dy <= kFineRadiusCfa; dy += kFineStepCfa) {
            for (int dx = -kFineRadiusCfa; dx <= kFineRadiusCfa; dx += kFineStepCfa) {
                const int cx = sx + dx;
                const int cy = sy + dy;
                if (!markAndCheck(cx, cy))
                    continue;
                const float sad = scoreCellLattice(cLat, neighbor, w, h, meta,
                                                   cx, cy, meanOffset);
                if (sad < bestSad) {
                    bestSad = sad;
                    bestDx = cx;
                    bestDy = cy;
                }
            }
        }
    }

    res.dxCfa = bestDx;
    res.dyCfa = bestDy;
    denseCellVerify(center, neighbor, w, h, meta, oxCfa, oyCfa, bestDx, bestDy,
                    meanOffset, sigSample, res.mad0, res.madBest, res.subGain);
    if (bestDx == 0 && bestDy == 0) {
        res.fbConsistent = true;
        return res;
    }

    // Target-location F/B check: anchor in neighbor at displaced origin,
    // search +-4 CFA px around -best in 2-CFA-px steps back to center.
    const int tx0 = std::min(std::max((oxCfa + bestDx) & ~1, 0),
                             std::max(0, static_cast<int>(w) - kBlockCfa));
    const int ty0 = std::min(std::max((oyCfa + bestDy) & ~1, 0),
                             std::max(0, static_cast<int>(h) - kBlockCfa));
    BlockCellLattice nLat;
    buildBlockCellLattice(neighbor, w, h, meta, tx0, ty0, nLat);
    int bBestDx = -bestDx;
    int bBestDy = -bestDy;
    float bBestSad = 1e9f;
    for (int dy = -kFineRadiusCfa; dy <= kFineRadiusCfa; dy += kFineStepCfa) {
        for (int dx = -kFineRadiusCfa; dx <= kFineRadiusCfa; dx += kFineStepCfa) {
            const int cx = -bestDx + dx;
            const int cy = -bestDy + dy;
            if (cx < -kMaxShiftCfa || cx > kMaxShiftCfa
                || cy < -kMaxShiftCfa || cy > kMaxShiftCfa)
                continue;
            const float sad = scoreCellLattice(nLat, center, w, h, meta,
                                               cx, cy, -meanOffset);
            if (sad < bBestSad) {
                bBestSad = sad;
                bBestDx = cx;
                bBestDy = cy;
            }
        }
    }
    res.fbConsistent = std::abs(bestDx + bBestDx) <= kFbTolCfa
                    && std::abs(bestDy + bBestDy) <= kFbTolCfa;
    return res;
}

} // namespace

void temporalMergeRows(const uint16_t* center, const uint16_t* prev,
                       const uint16_t* next, const FrameInfo& info,
                       const RawMeta& meta, const TemporalSettings& settings,
                       const TemporalSideField& prevField,
                       const TemporalSideField& nextField,
                       uint16_t* out, double* rowWPrev, double* rowWNext) {
    const uint32_t w = info.width;
    const uint32_t h = info.height;
    const bool anyPrev = prevField.on;
    const bool anyNext = nextField.on;
    if (!center || !out)
        return;
    if (anyPrev && (!prev || !prevField.blockWeight || !prevField.fwd))
        return; // inconsistent inputs: nothing safe to write
    if (anyNext && (!next || !nextField.blockWeight || !nextField.fwd))
        return;
    if (!anyPrev && !anyNext) {
        const size_t n = static_cast<size_t>(w) * h;
        std::memcpy(out, center, n * sizeof(uint16_t));
        return;
    }
    // Full-res merge with overlap feathering (source-comparison item:
    // non-overlapping blocks leave visible weight steps at boundaries —
    // FFmpeg obmc_tab / ginzburg cosine feather). The per-block weight
    // field is spread over the outer quarter of each block edge with
    // linear ramps (50/50 at a boundary, continuous into the plateau),
    // applied as an outer product of per-axis ramps: a pixel blends its
    // containing block's warped sample with its band neighbors' samples.
    // CONSERVATIVE VARIANT, deliberately different from both references:
    // candidate weights renormalize at the pixel over ACCEPTED blocks
    // only — a rejected (occluded / moved) block contributes neither a
    // sample nor a weight, so its side of a boundary keeps the center
    // pixel intact instead of being dragged by a neighbor's vector. The
    // block grid is floor(proxy/16), so tail pixels clamp to the edge
    // block (both neighbors share the center-derived grid).
    const uint32_t maxBy = std::max(prevField.on ? prevField.bh - 1 : 0,
                                    nextField.on ? nextField.bh - 1 : 0);
    const uint32_t maxBx = std::max(prevField.on ? prevField.bw - 1 : 0,
                                    nextField.on ? nextField.bw - 1 : 0);
    // The rows are independent (each writes only its own output row and reads the immutable inputs),
    // so they run through parallelForRows (the merge loop was ~90% of the stage, one thread). The only
    // cross-row state were the two diagnostic weight sums and the pixel count: each row now keeps its
    // own partial sums, combined in ROW ORDER below, so serial and parallel runs report identical
    // numbers and the output pixels are bit-identical to the old single-loop code (pinned by
    // merge_output_is_identical_serial_and_parallel_and_pinned).
    // D4 idea 2: the per-column OBMC candidates are position-pure, so one
    // cache is built once per call and SHARED read-only by every row (the
    // row loop only reads it). This removes the per-pixel
    // axisCandidates recompute (2 float divisions + branches per pixel)
    // from the innermost loop without touching any arithmetic order.
    std::vector<ColumnCandidates> cols;
    fillColumnCandidates(cols, w, maxBx);
    // D4 idea 2 (precompute) on the noise profiles: fold the per-pixel
    // pointer loads + valid-flag loads of sigmaDiff's varOf into per-slot
    // tables filled once per merge (see PreparedVarProfile). Same values,
    // same expression order — bit-identity pinned by the A/B test.
    const PreparedVarProfile varCenter =
        prepareVarProfile(settings.centerNoise);
    const PreparedVarProfile varPrev = prepareVarProfile(settings.prevNoise);
    const PreparedVarProfile varNext = prepareVarProfile(settings.nextNoise);
    parallelForRows(h, [&](size_t rowBegin, size_t rowEnd) {
    for (uint32_t y = static_cast<uint32_t>(rowBegin); y < static_cast<uint32_t>(rowEnd); ++y) {
        double wSumPrev = 0.0;
        double wSumNext = 0.0;
        const size_t row = static_cast<size_t>(y) * w;
        const uint32_t by = std::min(y >> kBlockCfaShift, maxBy);
        const uint32_t uY = y & (kBlockCfa - 1);
        int offY[2];
        float wY[2];
        const int ncy = axisCandidates(uY, by > 0, by + 1 < maxBy + 1, offY, wY);
        for (uint32_t x = 0; x < w; ++x) {
            const uint32_t bx = std::min(x >> kBlockCfaShift, maxBx);
            const ColumnCandidates& cc = cols[x];
            const int ncx = cc.count;
            const int* offX = cc.offs;
            const float* wX = cc.wts;
            const int slot = cellSlot(x, y);
            const float cSignal = normSignal(center[row + x], meta, slot);
            // Per-pixel guard sigma (same for every candidate block of
            // this pixel: it depends only on the center sample).
            const float sigP = sigmaDiffPrepared(varCenter, varPrev,
                                                 cSignal, slot);
            const float sigN = sigmaDiffPrepared(varCenter, varNext,
                                                 cSignal, slot);
            float acc = cSignal; // weight 1.0 center, always
            float wsum = 1.0f;
            if (anyPrev) {
                for (int iy = 0; iy < ncy; ++iy) {
                    const uint32_t byi =
                        static_cast<uint32_t>(static_cast<int>(by) + offY[iy]);
                    for (int ix = 0; ix < ncx; ++ix) {
                        const uint32_t bxi =
                            static_cast<uint32_t>(static_cast<int>(bx) + offX[ix]);
                        const size_t bi = static_cast<size_t>(byi) * prevField.bw + bxi;
                        const float bw_ = prevField.blockWeight[bi];
                        if (bw_ <= 0.0f)
                            continue; // rejected block: no sample, no weight
                        const float wgt = wX[ix] * wY[iy];
                        const MotionVector& mv = prevField.fwd[bi];
                        const int nx = static_cast<int>(x) + proxyToCfa(mv.dx);
                        const int ny = static_cast<int>(y) + proxyToCfa(mv.dy);
                        if (nx < 0 || nx >= static_cast<int>(w)
                            || ny < 0 || ny >= static_cast<int>(h))
                            continue;
                        const float nSignal =
                            normSignal(prev[static_cast<size_t>(ny) * w + nx],
                                       meta, slot);
                        // Per-pixel occlusion guard: a residual beyond
                        // 6 sigma zeroes THIS pixel's weight only.
                        const float d = std::fabs(nSignal - cSignal);
                        if (sigP > 1e-9f && d <= kPixelGuardSigma * sigP) {
                            acc += bw_ * wgt * nSignal;
                            wsum += bw_ * wgt;
                            wSumPrev += bw_ * wgt;
                        }
                    }
                }
            }
            if (anyNext) {
                for (int iy = 0; iy < ncy; ++iy) {
                    const uint32_t byi =
                        static_cast<uint32_t>(static_cast<int>(by) + offY[iy]);
                    for (int ix = 0; ix < ncx; ++ix) {
                        const uint32_t bxi =
                            static_cast<uint32_t>(static_cast<int>(bx) + offX[ix]);
                        const size_t bi = static_cast<size_t>(byi) * nextField.bw + bxi;
                        const float bw_ = nextField.blockWeight[bi];
                        if (bw_ <= 0.0f)
                            continue;
                        const float wgt = wX[ix] * wY[iy];
                        const MotionVector& mv = nextField.fwd[bi];
                        const int nx = static_cast<int>(x) + proxyToCfa(mv.dx);
                        const int ny = static_cast<int>(y) + proxyToCfa(mv.dy);
                        if (nx < 0 || nx >= static_cast<int>(w)
                            || ny < 0 || ny >= static_cast<int>(h))
                            continue;
                        const float nSignal =
                            normSignal(next[static_cast<size_t>(ny) * w + nx],
                                       meta, slot);
                        const float d = std::fabs(nSignal - cSignal);
                        if (sigN > 1e-9f && d <= kPixelGuardSigma * sigN) {
                            acc += bw_ * wgt * nSignal;
                            wsum += bw_ * wgt;
                            wSumNext += bw_ * wgt;
                        }
                    }
                }
            }

            // Back to raw DN with this frame's normalization (the inverse
            // of stage 1; the develop pipeline re-normalizes identically).
            const float black = static_cast<float>(meta.black[slot]);
            const float white = static_cast<float>(meta.white);
            const float range = white > black ? white - black : 1.0f;
            const float dn = acc / wsum * range + black;
            const long v = std::lround(dn);
            out[row + x] = static_cast<uint16_t>(
                std::min(std::max(v, 0L), static_cast<long>(65535)));
        }
        rowWPrev[y] = wSumPrev;
        rowWNext[y] = wSumNext;
    }
    });
}

// FROZEN REFERENCE twin (D4 night-e6b): the verbatim pre-D4 merge loop.
// Production NEVER calls this (only the A/B test does). Its value is
// being old: every optimization inside temporalMergeRows is pinned
// bit-identical against THIS copy by merge_rows_ab_bit_identical. The
// two loops must stay textually equivalent math (same expressions, same
// evaluation order) — do not modernize, do not share helpers beyond the
// frozen axisCandidates/cellSlot/normSignal trio the old code used.
void temporalMergeRowsReference(const uint16_t* center, const uint16_t* prev,
                                const uint16_t* next, const FrameInfo& info,
                                const RawMeta& meta,
                                const TemporalSettings& settings,
                                const TemporalSideField& prevField,
                                const TemporalSideField& nextField,
                                uint16_t* out, double* rowWPrev,
                                double* rowWNext) {
    const uint32_t w = info.width;
    const uint32_t h = info.height;
    const bool anyPrev = prevField.on;
    const bool anyNext = nextField.on;
    if (!center || !out)
        return;
    if (anyPrev && (!prev || !prevField.blockWeight || !prevField.fwd))
        return;
    if (anyNext && (!next || !nextField.blockWeight || !nextField.fwd))
        return;
    if (!anyPrev && !anyNext) {
        const size_t n = static_cast<size_t>(w) * h;
        std::memcpy(out, center, n * sizeof(uint16_t));
        return;
    }
    const uint32_t maxBy = std::max(prevField.on ? prevField.bh - 1 : 0,
                                    nextField.on ? nextField.bh - 1 : 0);
    const uint32_t maxBx = std::max(prevField.on ? prevField.bw - 1 : 0,
                                    nextField.on ? nextField.bw - 1 : 0);
    parallelForRows(h, [&](size_t rowBegin, size_t rowEnd) {
    for (uint32_t y = static_cast<uint32_t>(rowBegin); y < static_cast<uint32_t>(rowEnd); ++y) {
        double wSumPrev = 0.0;
        double wSumNext = 0.0;
        const size_t row = static_cast<size_t>(y) * w;
        const uint32_t by = std::min(y >> kBlockCfaShift, maxBy);
        const uint32_t uY = y & (kBlockCfa - 1);
        int offY[2];
        float wY[2];
        const int ncy = axisCandidates(uY, by > 0, by + 1 < maxBy + 1, offY, wY);
        for (uint32_t x = 0; x < w; ++x) {
            const uint32_t bx = std::min(x >> kBlockCfaShift, maxBx);
            const uint32_t uX = x & (kBlockCfa - 1);
            int offX[2];
            float wX[2];
            const int ncx = axisCandidates(uX, bx > 0, bx + 1 < maxBx + 1, offX, wX);
            const int slot = cellSlot(x, y);
            const float cSignal = normSignal(center[row + x], meta, slot);
            const float sigP = sigmaDiff(settings.centerNoise, settings.prevNoise,
                                         cSignal, slot);
            const float sigN = sigmaDiff(settings.centerNoise, settings.nextNoise,
                                         cSignal, slot);
            float acc = cSignal;
            float wsum = 1.0f;
            if (anyPrev) {
                for (int iy = 0; iy < ncy; ++iy) {
                    const uint32_t byi =
                        static_cast<uint32_t>(static_cast<int>(by) + offY[iy]);
                    for (int ix = 0; ix < ncx; ++ix) {
                        const uint32_t bxi =
                            static_cast<uint32_t>(static_cast<int>(bx) + offX[ix]);
                        const size_t bi = static_cast<size_t>(byi) * prevField.bw + bxi;
                        const float bw_ = prevField.blockWeight[bi];
                        if (bw_ <= 0.0f)
                            continue;
                        const float wgt = wX[ix] * wY[iy];
                        const MotionVector& mv = prevField.fwd[bi];
                        const int nx = static_cast<int>(x) + proxyToCfa(mv.dx);
                        const int ny = static_cast<int>(y) + proxyToCfa(mv.dy);
                        if (nx < 0 || nx >= static_cast<int>(w)
                            || ny < 0 || ny >= static_cast<int>(h))
                            continue;
                        const float nSignal =
                            normSignal(prev[static_cast<size_t>(ny) * w + nx],
                                       meta, slot);
                        const float d = std::fabs(nSignal - cSignal);
                        if (sigP > 1e-9f && d <= kPixelGuardSigma * sigP) {
                            acc += bw_ * wgt * nSignal;
                            wsum += bw_ * wgt;
                            wSumPrev += bw_ * wgt;
                        }
                    }
                }
            }
            if (anyNext) {
                for (int iy = 0; iy < ncy; ++iy) {
                    const uint32_t byi =
                        static_cast<uint32_t>(static_cast<int>(by) + offY[iy]);
                    for (int ix = 0; ix < ncx; ++ix) {
                        const uint32_t bxi =
                            static_cast<uint32_t>(static_cast<int>(bx) + offX[ix]);
                        const size_t bi = static_cast<size_t>(byi) * nextField.bw + bxi;
                        const float bw_ = nextField.blockWeight[bi];
                        if (bw_ <= 0.0f)
                            continue;
                        const float wgt = wX[ix] * wY[iy];
                        const MotionVector& mv = nextField.fwd[bi];
                        const int nx = static_cast<int>(x) + proxyToCfa(mv.dx);
                        const int ny = static_cast<int>(y) + proxyToCfa(mv.dy);
                        if (nx < 0 || nx >= static_cast<int>(w)
                            || ny < 0 || ny >= static_cast<int>(h))
                            continue;
                        const float nSignal =
                            normSignal(next[static_cast<size_t>(ny) * w + nx],
                                       meta, slot);
                        const float d = std::fabs(nSignal - cSignal);
                        if (sigN > 1e-9f && d <= kPixelGuardSigma * sigN) {
                            acc += bw_ * wgt * nSignal;
                            wsum += bw_ * wgt;
                            wSumNext += bw_ * wgt;
                        }
                    }
                }
            }
            const float black = static_cast<float>(meta.black[slot]);
            const float white = static_cast<float>(meta.white);
            const float range = white > black ? white - black : 1.0f;
            const float dn = acc / wsum * range + black;
            const long v = std::lround(dn);
            out[row + x] = static_cast<uint16_t>(
                std::min(std::max(v, 0L), static_cast<long>(65535)));
        }
        rowWPrev[y] = wSumPrev;
        rowWNext[y] = wSumNext;
    }
    });
}

namespace {

struct SideWarpCand {
    int dx = 0;
    int dy = 0;
    float w = 0.0f;
};

// Gather active OBMC candidates at (x, y) for one side, deduplicating candidates
// that share the identical CFA warp offset (collapsing 2-4 OBMC lookups to 1
// on static / uniformly panning frames). Order is deterministic row-major so
// scalar oracle and fast path execute identical sums.
inline int collectSideWarps(const TemporalSideField& field,
                            uint32_t bx, uint32_t by,
                            int ncx, const int offX[2], const float wX[2],
                            int ncy, const int offY[2], const float wY[2],
                            SideWarpCand cands[4]) {
    int count = 0;
    for (int iy = 0; iy < ncy; ++iy) {
        const uint32_t byi = static_cast<uint32_t>(static_cast<int>(by) + offY[iy]);
        for (int ix = 0; ix < ncx; ++ix) {
            const uint32_t bxi = static_cast<uint32_t>(static_cast<int>(bx) + offX[ix]);
            const size_t bi = static_cast<size_t>(byi) * field.bw + bxi;
            const float bw_ = field.blockWeight[bi];
            if (bw_ <= 0.0f)
                continue;
            const float wBase = bw_ * (wX[ix] * wY[iy]);
            const int dx = field.warpDxCfa ? field.warpDxCfa[bi]
                                           : proxyToCfa(field.fwd[bi].dx);
            const int dy = field.warpDyCfa ? field.warpDyCfa[bi]
                                           : proxyToCfa(field.fwd[bi].dy);
            bool merged = false;
            for (int c = 0; c < count; ++c) {
                if (cands[c].dx == dx && cands[c].dy == dy) {
                    cands[c].w += wBase;
                    merged = true;
                    break;
                }
            }
            if (!merged)
                cands[count++] = SideWarpCand{dx, dy, wBase};
        }
    }
    return count;
}

// Compute smooth per-pixel + same-CFA-slot 3x3 & 5-tap H/V patch multiplier.
// Avoids divisions and sqrt on plateau/rejected pixels by checking squared
// thresholds first while keeping identical results across fast & scalar paths.
inline float softPatchWeight(const uint16_t* center, const uint16_t* neighbor,
                             uint32_t w, uint32_t h, float invRange,
                             uint32_t x, uint32_t y, int nx, int ny,
                             float cSignal, float nSignal,
                             float meanOffset, float varC, float varN) {
    const float v = varC + varN;
    if (v <= 1e-18f)
        return 0.0f;
    const float r0 = (nSignal - cSignal) + meanOffset;
    const float r0Sq = r0 * r0;
    constexpr float kPixFullSq = kPixelTaperFull * kPixelTaperFull;
    constexpr float kPixZeroSq = kPixelTaperZero * kPixelTaperZero;
    if (r0Sq >= kPixZeroSq * v)
        return 0.0f;
    float wPix = 1.0f;
    if (r0Sq > kPixFullSq * v)
        wPix = smoothPlateauTaper(std::sqrt(r0Sq / v), kPixelTaperFull, kPixelTaperZero);

    float sumBox = 0.0f, sumSqBox = 0.0f;
    float sumH5 = 0.0f, sumV5 = 0.0f;
    int nBox = 0, nH = 0, nV = 0;

    auto tapDiff = [&](int cx, int cy, int qx, int qy) -> float {
        const int cv = static_cast<int>(center[static_cast<size_t>(cy) * w + cx]);
        const int nv = static_cast<int>(neighbor[static_cast<size_t>(qy) * w + qx]);
        return static_cast<float>(nv - cv) * invRange + meanOffset;
    };

    if (x >= 6u && x + 6u < w && y >= 6u && y + 6u < h
        && nx >= 6 && nx + 6 < static_cast<int>(w)
        && ny >= 6 && ny + 6 < static_cast<int>(h)) {
        const size_t cm2 = static_cast<size_t>(y - 2u) * w + x;
        const size_t c0  = static_cast<size_t>(y) * w + x;
        const size_t cp2 = static_cast<size_t>(y + 2u) * w + x;
        const size_t nm2 = static_cast<size_t>(ny - 2) * w + nx;
        const size_t n0  = static_cast<size_t>(ny) * w + nx;
        const size_t np2 = static_cast<size_t>(ny + 2) * w + nx;
        auto diffAt = [&](size_t ci, size_t ni) -> float {
            return static_cast<float>(static_cast<int>(neighbor[ni])
                                      - static_cast<int>(center[ci])) * invRange
                 + meanOffset;
        };
        const float r_m2_m2 = diffAt(cm2 - 2, nm2 - 2);
        const float r_0_m2  = diffAt(cm2,     nm2);
        const float r_p2_m2 = diffAt(cm2 + 2, nm2 + 2);
        const float r_m2_0  = diffAt(c0 - 2,  n0 - 2);
        const float r_0_0   = r0;
        const float r_p2_0  = diffAt(c0 + 2,  n0 + 2);
        const float r_m2_p2 = diffAt(cp2 - 2, np2 - 2);
        const float r_0_p2  = diffAt(cp2,     np2);
        const float r_p2_p2 = diffAt(cp2 + 2, np2 + 2);
        sumBox = (r_m2_m2 + r_0_m2 + r_p2_m2)
               + (r_m2_0  + r_0_0  + r_p2_0)
               + (r_m2_p2 + r_0_p2 + r_p2_p2);
        sumSqBox = (r_m2_m2 * r_m2_m2 + r_0_m2 * r_0_m2 + r_p2_m2 * r_p2_m2)
                 + (r_m2_0  * r_m2_0  + r_0_0  * r_0_0  + r_p2_0  * r_p2_0)
                 + (r_m2_p2 * r_m2_p2 + r_0_p2 * r_0_p2 + r_p2_p2 * r_p2_p2);
        // Extend H and V to 7 same-slot taps (+-6 CFA px) to boost edge SNR
        // without changing flat-noise Z calibration (Z remains unit normal).
        sumH5 = diffAt(c0 - 6, n0 - 6) + diffAt(c0 - 4, n0 - 4)
              + (r_m2_0 + r_0_0 + r_p2_0)
              + diffAt(c0 + 4, n0 + 4) + diffAt(c0 + 6, n0 + 6);
        sumV5 = diffAt(static_cast<size_t>(y - 6u) * w + x,
                       static_cast<size_t>(ny - 6) * w + nx)
              + diffAt(static_cast<size_t>(y - 4u) * w + x,
                       static_cast<size_t>(ny - 4) * w + nx)
              + (r_0_m2 + r_0_0 + r_0_p2)
              + diffAt(static_cast<size_t>(y + 4u) * w + x,
                       static_cast<size_t>(ny + 4) * w + nx)
              + diffAt(static_cast<size_t>(y + 6u) * w + x,
                       static_cast<size_t>(ny + 6) * w + nx);
        nBox = 9;
        nH = 7;
        nV = 7;
    } else {
        const int iw = static_cast<int>(w);
        const int ih = static_cast<int>(h);
        for (int dy = -2; dy <= 2; dy += 2) {
            const int cyi = static_cast<int>(y) + dy;
            const int nyi = ny + dy;
            if (cyi < 0 || cyi >= ih || nyi < 0 || nyi >= ih)
                continue;
            for (int dx = -2; dx <= 2; dx += 2) {
                const int cxi = static_cast<int>(x) + dx;
                const int nxi = nx + dx;
                if (cxi < 0 || cxi >= iw || nxi < 0 || nxi >= iw)
                    continue;
                const float r = tapDiff(cxi, cyi, nxi, nyi);
                sumBox += r;
                sumSqBox += r * r;
                ++nBox;
                if (dy == 0) { sumH5 += r; ++nH; }
                if (dx == 0) { sumV5 += r; ++nV; }
            }
        }
        for (int d : {-6, -4, 4, 6}) {
            const int cxi = static_cast<int>(x) + d;
            const int nxi = nx + d;
            if (cxi >= 0 && cxi < iw && nxi >= 0 && nxi < iw) {
                sumH5 += tapDiff(cxi, static_cast<int>(y), nxi, ny);
                ++nH;
            }
            const int cyi = static_cast<int>(y) + d;
            const int nyi = ny + d;
            if (cyi >= 0 && cyi < ih && nyi >= 0 && nyi < ih) {
                sumV5 += tapDiff(static_cast<int>(x), cyi, nx, nyi);
                ++nV;
            }
        }
    }

    constexpr float kZFullSq = kPatchZTaperFull * kPatchZTaperFull;
    constexpr float kQFullThresh = 1.0f + kPatchQTaperFull * kPatchQTaperFull;
    const float sBox2 = sumBox * sumBox;
    const float sH2 = sumH5 * sumH5;
    const float sV2 = sumV5 * sumV5;

    // Fast path: 98%+ of flat/aligned pixels satisfy every threshold -> no sqrt/div!
    const bool zExceeds =
        (nBox > 0 && sBox2 > kZFullSq * static_cast<float>(nBox) * v)
        || (nH > 0 && sH2 > kZFullSq * static_cast<float>(nH) * v)
        || (nV > 0 && sV2 > kZFullSq * static_cast<float>(nV) * v);
    const bool qExceeds =
        nBox > 0 && sumSqBox > kQFullThresh * static_cast<float>(nBox) * v;
    if (!zExceeds && !qExceeds)
        return wPix;

    float wPatch = 1.0f;
    if (zExceeds) {
        float zPatch = 0.0f;
        if (nBox > 0 && sBox2 > kZFullSq * static_cast<float>(nBox) * v)
            zPatch = std::max(zPatch, std::sqrt(sBox2 / (static_cast<float>(nBox) * v)));
        if (nH > 0 && sH2 > kZFullSq * static_cast<float>(nH) * v)
            zPatch = std::max(zPatch, std::sqrt(sH2 / (static_cast<float>(nH) * v)));
        if (nV > 0 && sV2 > kZFullSq * static_cast<float>(nV) * v)
            zPatch = std::max(zPatch, std::sqrt(sV2 / (static_cast<float>(nV) * v)));
        wPatch = smoothPlateauTaper(zPatch, kPatchZTaperFull, kPatchZTaperZero);
        if (wPatch <= 0.0f)
            return 0.0f;
    }
    if (qExceeds) {
        const float qNorm = sumSqBox / v;
        const float ex = std::sqrt(std::max(0.0f, (qNorm - static_cast<float>(nBox))
                                                / static_cast<float>(nBox)));
        wPatch = std::min(wPatch, smoothPlateauTaper(ex, kPatchQTaperFull, kPatchQTaperZero));
    }
    return wPix * wPatch;
}

} // namespace

void temporalMergeRowsSoft(const uint16_t* center, const uint16_t* prev,
                           const uint16_t* next, const FrameInfo& info,
                           const RawMeta& meta, const TemporalSettings& settings,
                           const TemporalSideField& prevField,
                           const TemporalSideField& nextField,
                           uint16_t* out, double* rowWPrev, double* rowWNext) {
    const uint32_t w = info.width;
    const uint32_t h = info.height;
    const bool anyPrev = prevField.on;
    const bool anyNext = nextField.on;
    if (!center || !out)
        return;
    if (anyPrev && (!prev || !prevField.blockWeight || (!prevField.fwd && !prevField.warpDxCfa)))
        return;
    if (anyNext && (!next || !nextField.blockWeight || (!nextField.fwd && !nextField.warpDxCfa)))
        return;
    if (!anyPrev && !anyNext) {
        const size_t n = static_cast<size_t>(w) * h;
        std::memcpy(out, center, n * sizeof(uint16_t));
        return;
    }

    const uint32_t maxBy = std::max(prevField.on ? prevField.bh - 1 : 0,
                                    nextField.on ? nextField.bh - 1 : 0);
    const uint32_t maxBx = std::max(prevField.on ? prevField.bw - 1 : 0,
                                    nextField.on ? nextField.bw - 1 : 0);
    std::vector<ColumnCandidates> cols;
    fillColumnCandidates(cols, w, maxBx);
    const PreparedVarProfile varCenter = prepareVarProfile(settings.centerNoise);
    const PreparedVarProfile varPrev = prepareVarProfile(settings.prevNoise);
    const PreparedVarProfile varNext = prepareVarProfile(settings.nextNoise);
    float invRangeSlot[4];
    for (int s = 0; s < 4; ++s) {
        const float black = static_cast<float>(meta.black[s]);
        const float white = static_cast<float>(meta.white);
        const float range = white > black ? white - black : 1.0f;
        invRangeSlot[s] = 1.0f / range;
    }

    parallelForRows(h, [&](size_t rowBegin, size_t rowEnd) {
    for (uint32_t y = static_cast<uint32_t>(rowBegin); y < static_cast<uint32_t>(rowEnd); ++y) {
        double wSumPrev = 0.0;
        double wSumNext = 0.0;
        const size_t row = static_cast<size_t>(y) * w;
        const uint32_t by = std::min(y >> kBlockCfaShift, maxBy);
        const uint32_t uY = y & (kBlockCfa - 1);
        int offY[2];
        float wY[2];
        const int ncy = axisCandidates(uY, by > 0, by + 1 < maxBy + 1, offY, wY);
        for (uint32_t x = 0; x < w; ++x) {
            const uint32_t bx = std::min(x >> kBlockCfaShift, maxBx);
            const ColumnCandidates& cc = cols[x];
            const int slot = cellSlot(x, y);
            const float invR = invRangeSlot[slot];
            const float cSignal = normSignal(center[row + x], meta, slot);
            const float varC = varOfPrepared(varCenter, cSignal, slot);
            float acc = cSignal;
            float wsum = 1.0f;

            if (anyPrev) {
                SideWarpCand cands[4];
                const int nCands = collectSideWarps(prevField, bx, by,
                                                    cc.count, cc.offs, cc.wts,
                                                    ncy, offY, wY, cands);
                for (int c = 0; c < nCands; ++c) {
                    const int nx = static_cast<int>(x) + cands[c].dx;
                    const int ny = static_cast<int>(y) + cands[c].dy;
                    if (nx < 0 || nx >= static_cast<int>(w)
                        || ny < 0 || ny >= static_cast<int>(h))
                        continue;
                    const float nSignal =
                        normSignal(prev[static_cast<size_t>(ny) * w + nx], meta, slot);
                    const float nVarArg = std::min(std::max(nSignal, 0.0f),
                                                   cSignal + kPatchCellVarCap);
                    const float varN = varOfPrepared(varPrev, nVarArg, slot);
                    const float taper = softPatchWeight(center, prev, w, h, invR,
                                                        x, y, nx, ny,
                                                        cSignal, nSignal,
                                                        prevField.meanOffset,
                                                        varC, varN);
                    const float wEff = cands[c].w * taper;
                    if (wEff > 0.0f) {
                        acc += wEff * nSignal;
                        wsum += wEff;
                        wSumPrev += wEff;
                    }
                }
            }
            if (anyNext) {
                SideWarpCand cands[4];
                const int nCands = collectSideWarps(nextField, bx, by,
                                                    cc.count, cc.offs, cc.wts,
                                                    ncy, offY, wY, cands);
                for (int c = 0; c < nCands; ++c) {
                    const int nx = static_cast<int>(x) + cands[c].dx;
                    const int ny = static_cast<int>(y) + cands[c].dy;
                    if (nx < 0 || nx >= static_cast<int>(w)
                        || ny < 0 || ny >= static_cast<int>(h))
                        continue;
                    const float nSignal =
                        normSignal(next[static_cast<size_t>(ny) * w + nx], meta, slot);
                    const float nVarArg = std::min(std::max(nSignal, 0.0f),
                                                   cSignal + kPatchCellVarCap);
                    const float varN = varOfPrepared(varNext, nVarArg, slot);
                    const float taper = softPatchWeight(center, next, w, h, invR,
                                                        x, y, nx, ny,
                                                        cSignal, nSignal,
                                                        nextField.meanOffset,
                                                        varC, varN);
                    const float wEff = cands[c].w * taper;
                    if (wEff > 0.0f) {
                        acc += wEff * nSignal;
                        wsum += wEff;
                        wSumNext += wEff;
                    }
                }
            }

            const float black = static_cast<float>(meta.black[slot]);
            const float white = static_cast<float>(meta.white);
            const float range = white > black ? white - black : 1.0f;
            const float dn = acc / wsum * range + black;
            const long v = std::lround(dn);
            out[row + x] = static_cast<uint16_t>(
                std::min(std::max(v, 0L), static_cast<long>(65535)));
        }
        rowWPrev[y] = wSumPrev;
        rowWNext[y] = wSumNext;
    }
    });
}

void temporalMergeRowsSoftReference(const uint16_t* center, const uint16_t* prev,
                                    const uint16_t* next, const FrameInfo& info,
                                    const RawMeta& meta,
                                    const TemporalSettings& settings,
                                    const TemporalSideField& prevField,
                                    const TemporalSideField& nextField,
                                    uint16_t* out, double* rowWPrev,
                                    double* rowWNext) {
    const uint32_t w = info.width;
    const uint32_t h = info.height;
    const bool anyPrev = prevField.on;
    const bool anyNext = nextField.on;
    if (!center || !out)
        return;
    if (anyPrev && (!prev || !prevField.blockWeight || (!prevField.fwd && !prevField.warpDxCfa)))
        return;
    if (anyNext && (!next || !nextField.blockWeight || (!nextField.fwd && !nextField.warpDxCfa)))
        return;
    if (!anyPrev && !anyNext) {
        const size_t n = static_cast<size_t>(w) * h;
        std::memcpy(out, center, n * sizeof(uint16_t));
        return;
    }
    const uint32_t maxBy = std::max(prevField.on ? prevField.bh - 1 : 0,
                                    nextField.on ? nextField.bh - 1 : 0);
    const uint32_t maxBx = std::max(prevField.on ? prevField.bw - 1 : 0,
                                    nextField.on ? nextField.bw - 1 : 0);
    float invRangeSlot[4];
    for (int s = 0; s < 4; ++s) {
        const float black = static_cast<float>(meta.black[s]);
        const float white = static_cast<float>(meta.white);
        const float range = white > black ? white - black : 1.0f;
        invRangeSlot[s] = 1.0f / range;
    }
    parallelForRows(h, [&](size_t rowBegin, size_t rowEnd) {
    for (uint32_t y = static_cast<uint32_t>(rowBegin); y < static_cast<uint32_t>(rowEnd); ++y) {
        double wSumPrev = 0.0;
        double wSumNext = 0.0;
        const size_t row = static_cast<size_t>(y) * w;
        const uint32_t by = std::min(y >> kBlockCfaShift, maxBy);
        const uint32_t uY = y & (kBlockCfa - 1);
        int offY[2];
        float wY[2];
        const int ncy = axisCandidates(uY, by > 0, by + 1 < maxBy + 1, offY, wY);
        for (uint32_t x = 0; x < w; ++x) {
            const uint32_t bx = std::min(x >> kBlockCfaShift, maxBx);
            const uint32_t uX = x & (kBlockCfa - 1);
            int offX[2];
            float wX[2];
            const int ncx = axisCandidates(uX, bx > 0, bx + 1 < maxBx + 1, offX, wX);
            const int slot = cellSlot(x, y);
            const float invR = invRangeSlot[slot];
            const float cSignal = normSignal(center[row + x], meta, slot);
            const float varC = varOf(settings.centerNoise, cSignal, slot);
            float acc = cSignal;
            float wsum = 1.0f;

            if (anyPrev) {
                SideWarpCand cands[4];
                const int nCands = collectSideWarps(prevField, bx, by,
                                                    ncx, offX, wX,
                                                    ncy, offY, wY, cands);
                for (int c = 0; c < nCands; ++c) {
                    const int nx = static_cast<int>(x) + cands[c].dx;
                    const int ny = static_cast<int>(y) + cands[c].dy;
                    if (nx < 0 || nx >= static_cast<int>(w)
                        || ny < 0 || ny >= static_cast<int>(h))
                        continue;
                    const float nSignal =
                        normSignal(prev[static_cast<size_t>(ny) * w + nx], meta, slot);
                    const float nVarArg = std::min(std::max(nSignal, 0.0f),
                                                   cSignal + kPatchCellVarCap);
                    const float varN = varOf(settings.prevNoise, nVarArg, slot);
                    const float taper = softPatchWeight(center, prev, w, h, invR,
                                                        x, y, nx, ny,
                                                        cSignal, nSignal,
                                                        prevField.meanOffset,
                                                        varC, varN);
                    const float wEff = cands[c].w * taper;
                    if (wEff > 0.0f) {
                        acc += wEff * nSignal;
                        wsum += wEff;
                        wSumPrev += wEff;
                    }
                }
            }
            if (anyNext) {
                SideWarpCand cands[4];
                const int nCands = collectSideWarps(nextField, bx, by,
                                                    ncx, offX, wX,
                                                    ncy, offY, wY, cands);
                for (int c = 0; c < nCands; ++c) {
                    const int nx = static_cast<int>(x) + cands[c].dx;
                    const int ny = static_cast<int>(y) + cands[c].dy;
                    if (nx < 0 || nx >= static_cast<int>(w)
                        || ny < 0 || ny >= static_cast<int>(h))
                        continue;
                    const float nSignal =
                        normSignal(next[static_cast<size_t>(ny) * w + nx], meta, slot);
                    const float nVarArg = std::min(std::max(nSignal, 0.0f),
                                                   cSignal + kPatchCellVarCap);
                    const float varN = varOf(settings.nextNoise, nVarArg, slot);
                    const float taper = softPatchWeight(center, next, w, h, invR,
                                                        x, y, nx, ny,
                                                        cSignal, nSignal,
                                                        nextField.meanOffset,
                                                        varC, varN);
                    const float wEff = cands[c].w * taper;
                    if (wEff > 0.0f) {
                        acc += wEff * nSignal;
                        wsum += wEff;
                        wSumNext += wEff;
                    }
                }
            }
            const float black = static_cast<float>(meta.black[slot]);
            const float white = static_cast<float>(meta.white);
            const float range = white > black ? white - black : 1.0f;
            const float dn = acc / wsum * range + black;
            const long v = std::lround(dn);
            out[row + x] = static_cast<uint16_t>(
                std::min(std::max(v, 0L), static_cast<long>(65535)));
        }
        rowWPrev[y] = wSumPrev;
        rowWNext[y] = wSumNext;
    }
    });
}

void temporalMergeCfa(const uint16_t* center, const FrameInfo& info,
                      const uint16_t* prev, const uint16_t* next,
                      const RawMeta& meta, const TemporalSettings& settings,
                      uint16_t* out, TemporalReport* report) {
    if (report)
        *report = TemporalReport{};

    const size_t n = static_cast<size_t>(info.width) * info.height;
    if (!center || !out || n == 0)
        return;

    // Disabled / degenerate path: byte-exact copy (bit-identical to the
    // no-temporal pipeline by construction).
    if (settings.strength <= 0.0f) {
        std::memcpy(out, center, n * sizeof(uint16_t));
        return;
    }

    const double t0 = nowMs();

    // ---- proxies (center once, neighbors per-side) ----
    const LumaProxy cp = buildLumaProxy(center, info, meta);
    NeighborEval ev, en;
    if (prev) {
        ev.present = true;
        ev.proxy = buildLumaProxy(prev, info, meta);
    }
    if (next) {
        en.present = true;
        en.proxy = buildLumaProxy(next, info, meta);
    }
    const double t1 = nowMs();

    // Center proxy unusable (tiny frame): no matching possible; both
    // neighbors ineligible -> exact copy below.
    const bool centerOk = cp.w >= 2u * kBlockSize && cp.h >= 2u * kBlockSize;

    const double t2 = nowMs(); // matchMs measured across both sides below

    // ---- per-neighbor evaluation ----
    const float cap = kMaxNeighborWeight * std::min(std::max(settings.strength, 0.0f), 100.0f) / 100.0f;
    // Temporal-distance decay (atadenoise get_weights): a neighbor 1.5
    // frame-durations out carries 2/3 of the cap. dPts = 0 means
    // "adjacent / unspecified" (the bridge owns eligibility; direct
    // callers and tests) and decays nothing.
    const float capPrev = cap * distanceDecay(settings.prevDPtsUs, settings.frameDurationUs);
    const float capNext = cap * distanceDecay(settings.nextDPtsUs, settings.frameDurationUs);
    // Round-2 flag (staticBlockCap): the FULL-CONFIDENCE STATIC block cap,
    // scaled and decayed through the SAME expression shape as capPrev/
    // capNext, so the default 0.40 reproduces the legacy weights bit for
    // bit and the boost only ever raises a static block's weight.
    const float capStatic = settings.staticBlockCap
        * std::min(std::max(settings.strength, 0.0f), 100.0f) / 100.0f;
    const float capStaticPrev = capStatic
        * distanceDecay(settings.prevDPtsUs, settings.frameDurationUs);
    const float capStaticNext = capStatic
        * distanceDecay(settings.nextDPtsUs, settings.frameDurationUs);
    auto evaluate = [&](NeighborEval& e, const uint16_t* neighborCfa,
                        const NoiseProfile* np, float capN,
                        float staticCapN, float prevPairMafd,
                        const std::vector<MotionVector>* seed,
                        float seedAccept) {
        if (!e.present || !centerOk || capN <= 0.0f)
            return;
        if (e.proxy.w != cp.w || e.proxy.h != cp.h)
            return; // dimension mismatch: reject, never blend
        float globalMeanDiff = 0.0f;
        if (!globalGatesPass(cp, e.proxy, &globalMeanDiff, &e.mafd, prevPairMafd))
            return; // exposure jump / scene cut (absolute or MAFD trend)
        // Compute robust median of per-block mean(center) - mean(neighbor) so
        // uniform AE micro-flicker cancels completely while localized moving
        // objects (even if clipped at a frame edge) cannot poison static blocks.
        float meanOffset = globalMeanDiff;
        {
            const uint32_t nbw = cp.w / kBlockSize;
            const uint32_t nbh = cp.h / kBlockSize;
            if (nbw > 0 && nbh > 0) {
                std::vector<float> blkDiffs;
                blkDiffs.reserve(static_cast<size_t>(nbw) * nbh);
                for (uint32_t by = 0; by < nbh; ++by) {
                    for (uint32_t bx = 0; bx < nbw; ++bx) {
                        double s = 0.0;
                        for (int y = 0; y < kBlockSize; ++y) {
                            const size_t row = static_cast<size_t>(by * kBlockSize + y) * cp.w
                                             + bx * kBlockSize;
                            for (int x = 0; x < kBlockSize; ++x)
                                s += cp.v[row + x] - e.proxy.v[row + x];
                        }
                        blkDiffs.push_back(static_cast<float>(s / (kBlockSize * kBlockSize)));
                    }
                }
                const size_t mid = blkDiffs.size() / 2;
                std::nth_element(blkDiffs.begin(),
                                 blkDiffs.begin() + static_cast<long>(mid),
                                 blkDiffs.end());
                meanOffset = blkDiffs[mid];
                if (blkDiffs.size() % 2 == 0 && mid > 0) {
                    const float low = *std::max_element(blkDiffs.begin(),
                                                        blkDiffs.begin() + static_cast<long>(mid));
                    meanOffset = 0.5f * (meanOffset + low);
                }
            }
        }
        e.meanOffset = meanOffset;

        // Forward (center -> neighbor) and backward block matching. Winner
        // MADs are de-biased by the pair's global mean difference (#9):
        // the floor and every residual gate read the motion content, not
        // the auto-exposure level step riding on top of it.
        // Item #4 (EPZS MV reuse, in-window only): the NEXT side's forward
        // search is SEEDED with the prev side's backward field — the
        // collocated predictor, velocity continuation one pair earlier —
        // and early-accepts a block whose best of {(0,0), predictor} is
        // already within kSeedAccept x the PREV pair's floor (the only
        // floor in hand before this pair's search; fixture: 98.1% of
        // blocks early-accept, 0.05 ms vs 1.04 ms, seeded floor -1.6% vs
        // full — not inflated). A miss runs the same exhaustive scan, so
        // the field stays a true argmin exactly where the predictor
        // failed. The seed is only ever a FULL-SEARCH field (the prev
        // side's bwd is exhaustive by construction), never a seeded one;
        // the BACKWARD field — the F/B consistency anchor — is never
        // seeded (inflating F/B agreement is the ghost direction); and
        // the PREV side has no earlier field in this window, so it stays
        // plain. Pass 2 re-decides every vector from scratch, so the
        // seeded pass-1 field's only surviving product is the floor.
        uint32_t fwdW = 0, fwdH = 0, bwdW = 0, bwdH = 0;
        if (seed && seedAccept > 0.0f)
            matchProxyBlocksSeeded(cp, e.proxy, *seed,
                                   kSeedAccept * seedAccept, e.fwd, fwdW,
                                   fwdH, meanOffset);
        else
            matchProxyBlocks(cp, e.proxy, e.fwd, fwdW, fwdH, meanOffset);
        matchProxyBlocks(e.proxy, cp, e.bwd, bwdW, bwdH, -meanOffset);
        e.bw = fwdW;
        e.bh = fwdH;
        if (fwdW == 0 || bwdW != fwdW || bwdH != fwdH)
            return;

        // MEASURED NOISE FLOOR (source-comparison item: ginzburg
        // _noise_floor, adapted from MSE to MAD): 25th percentile of the
        // pass-1 winner MAD field. This is the self-calibration the
        // metadata profile cannot provide — it measures what matching
        // actually achieves on THIS frame pair, so a metadata profile
        // claiming far more noise than the frames contain can no longer
        // admit changed content through the sigma taper: every block is
        // additionally bounded by kFloorGate x the measured floor.
        std::vector<float> mads(e.fwd.size());
        for (size_t i = 0; i < e.fwd.size(); ++i)
            mads[i] = e.fwd[i].mad;
        const size_t k = static_cast<size_t>(
            static_cast<float>(mads.size()) * kFloorQuantile);
        std::nth_element(mads.begin(), mads.begin() + static_cast<long>(k),
                         mads.end());
        e.noiseFloor = mads[k];

        // Pass 2: re-decide the forward vectors with the floor known
        // (zero-bias tie-break + spatial-predictor regularization).
        refineForward(cp, e.proxy, e.noiseFloor, e.fwd, fwdW, fwdH, meanOffset);

        e.blockWeight.assign(static_cast<size_t>(fwdW) * fwdH, 0.0f);
        e.warpDxCfa.assign(static_cast<size_t>(fwdW) * fwdH, 0);
        e.warpDyCfa.assign(static_cast<size_t>(fwdW) * fwdH, 0);
        int accepted = 0;
        const auto median3 = [](int a, int b, int m) {
            return std::max(std::min(a, b), std::min(std::max(a, b), m));
        };
        for (uint32_t by = 0; by < fwdH; ++by) {
            for (uint32_t bx = 0; bx < fwdW; ++bx) {
                const size_t bi = static_cast<size_t>(by) * fwdW + bx;
                const uint32_t ox = bx * kBlockSize;
                const uint32_t oy = by * kBlockSize;

                float mean = 0.0f;
                for (int y = 0; y < kBlockSize; ++y)
                    for (int x = 0; x < kBlockSize; ++x)
                        mean += cp.v[static_cast<size_t>(oy + y) * cp.w + (ox + x)];
                mean /= float(kBlockSize * kBlockSize);

                // Calibrated 8-tap proxy diff sigma and single-sample diff sigma.
                const float sigProxy = proxySigmaDiff(settings.centerNoise, np, mean);
                const float expProxyMad = std::max(kSqrt2OverPi * sigProxy, 1e-9f);
                const float sigSample = meanSlotSigmaDiff(settings.centerNoise, np, mean);
                const float expSampleMad = std::max(kSqrt2OverPi * sigSample, 1e-9f);

                const float mad0 = blockMadFull(cp, e.proxy, ox, oy, 0, 0, meanOffset);
                const float gate = kFloorGate * e.noiseFloor;
                MotionVector use{0, 0, mad0};
                int useDxCfa = 0, useDyCfa = 0;
                float conf = 0.0f;
                bool staticFull = false;

                const float r0 = mad0 / expProxyMad;
                const bool subAnomaly = blockSubWindowAnomaly(cp, e.proxy, ox, oy,
                                                              meanOffset, sigProxy);
                if (!subAnomaly && r0 <= kProxyTaperZero && mad0 <= gate) {
                    conf = smoothPlateauTaper(r0, kProxyTaperFull, kProxyTaperZero);
                    staticFull = r0 <= kProxyTaperFull;
                } else {
                    // Fine 2-CFA-px search + target-location F/B check.
                    int pvxCfa = 0, pvyCfa = 0;
                    {
                        int nc = 0;
                        int pxC[3] = {}, pyC[3] = {};
                        if (bx > 0) {
                            const size_t li = static_cast<size_t>(by) * fwdW + (bx - 1);
                            pxC[nc] = e.warpDxCfa[li];
                            pyC[nc++] = e.warpDyCfa[li];
                        }
                        if (by > 0) {
                            const size_t ti = static_cast<size_t>(by - 1) * fwdW + bx;
                            pxC[nc] = e.warpDxCfa[ti];
                            pyC[nc++] = e.warpDyCfa[ti];
                        }
                        if (by > 0 && bx + 1 < fwdW) {
                            const size_t tri = static_cast<size_t>(by - 1) * fwdW + (bx + 1);
                            pxC[nc] = e.warpDxCfa[tri];
                            pyC[nc++] = e.warpDyCfa[tri];
                        }
                        if (nc == 1) {
                            pvxCfa = pxC[0];
                            pvyCfa = pyC[0];
                        } else if (nc == 2) {
                            pvxCfa = ((pxC[0] + pxC[1]) / 2) & ~1;
                            pvyCfa = ((pyC[0] + pyC[1]) / 2) & ~1;
                        } else if (nc == 3) {
                            pvxCfa = median3(pxC[0], pxC[1], pxC[2]);
                            pvyCfa = median3(pyC[0], pyC[1], pyC[2]);
                        }
                    }

                    const MotionVector& f = e.fwd[bi];
                    const int oxCfa = static_cast<int>(bx * kBlockCfa);
                    const int oyCfa = static_cast<int>(by * kBlockCfa);
                    const FineMotionResult fm = refineBlockMotionCfa(
                        center, neighborCfa, info.width, info.height, meta,
                        oxCfa, oyCfa, proxyToCfa(f.dx), proxyToCfa(f.dy),
                        pvxCfa, pvyCfa, meanOffset, sigSample);

                    const float sampleFloorScale = expSampleMad / expProxyMad;
                    const float cellGate = kFloorGate * (e.noiseFloor * sampleFloorScale);
                    bool tookMotion = false;
                    if (fm.dxCfa != 0 || fm.dyCfa != 0) {
                        const float gainC = std::min(std::max(fm.subGain, 0.0f), 1.0f);
                        const float rw = fm.madBest / expSampleMad;
                        if (fm.fbConsistent && fm.madBest <= cellGate
                            && gainC >= kMinConfidence) {
                            conf = smoothPlateauTaper(rw, kProxyTaperFull, kProxyTaperZero) * gainC;
                            if (conf >= kMinConfidence) {
                                useDxCfa = fm.dxCfa;
                                useDyCfa = fm.dyCfa;
                                use = f;
                                tookMotion = true;
                            }
                        }
                    }
                    if (!tookMotion) {
                        // Either zero-motion won or fine motion lacked F/B agreement:
                        // verify dense zero-motion against the noise model + floor.
                        // Edge pixels remain guarded individually by softPatchWeight.
                        const float rc0 = fm.mad0 / expSampleMad;
                        if (rc0 <= kProxyTaperZero && fm.mad0 <= cellGate) {
                            conf = smoothPlateauTaper(rc0, kProxyTaperFull, kProxyTaperZero);
                            staticFull = rc0 <= kProxyTaperFull;
                        }
                    }
                }
                if (conf >= kMinConfidence) {
                    e.fwd[bi] = use;
                    e.warpDxCfa[bi] = useDxCfa;
                    e.warpDyCfa[bi] = useDyCfa;
                    float w = capN * conf;
                    if (staticFull && staticCapN > w)
                        w = staticCapN;
                    e.blockWeight[bi] = w;
                    ++accepted;
                }
            }
        }
        e.acceptRate = static_cast<float>(accepted) / static_cast<float>(fwdW * fwdH);
        // Motion storm / cut: too few confident blocks -> whole neighbor
        // rejected (weights stay 0).
        e.eligible = e.acceptRate >= kMinBlockAcceptRate;
        if (!e.eligible)
            std::fill(e.blockWeight.begin(), e.blockWeight.end(), 0.0f);
    };
    evaluate(ev, prev, settings.prevNoise, capPrev, capStaticPrev,
             settings.prevPairMafd, nullptr, 0.0f);
    const std::vector<MotionVector>* nextSeed =
        (ev.eligible
         && ev.bwd.size() == static_cast<size_t>(ev.bw) * ev.bh
         && ev.bw != 0 && ev.noiseFloor > 0.0f)
            ? &ev.bwd
            : nullptr;
    evaluate(en, next, settings.nextNoise, capNext, capStaticNext,
             settings.nextPairMafd, nextSeed,
             ev.eligible ? ev.noiseFloor : 0.0f);
    const double t3 = nowMs();

    // ---- merge (or exact copy when no neighbor survived) ----
    const bool anyPrev = ev.eligible;
    const bool anyNext = en.eligible;
    if (!anyPrev && !anyNext) {
        std::memcpy(out, center, n * sizeof(uint16_t));
        if (report) {
            report->proxyMs = t1 - t0;
            report->matchMs = t3 - t2;
            report->mergeMs = 0.0;
            // Neighbor stats still matter in the all-rejected case — the
            // MAFD diagnostic (item #8) is exactly what explains a global
            // rejection; the merge-loop copy below is unreachable here.
            report->prev.present = ev.present;
            report->prev.eligible = ev.eligible;
            report->prev.acceptRate = ev.acceptRate;
            report->prev.noiseFloor = ev.noiseFloor;
            report->prev.mafd = ev.mafd;
            report->next.present = en.present;
            report->next.eligible = en.eligible;
            report->next.acceptRate = en.acceptRate;
            report->next.noiseFloor = en.noiseFloor;
            report->next.mafd = en.mafd;
        }
        return;
    }

    const uint32_t w = info.width;
    const uint32_t h = info.height;
    // Full-res merge loop (D4 night-e6b): split out verbatim into
    // temporalMergeRows (Temporal.h) so the A/B bit-identity test can
    // drive the loop and its frozen pre-D4 reference twin
    // (temporalMergeRowsReference) on identical inputs. Fields describe
    // the eligible sides; rejected sides are simply off.
    std::vector<double> rowWPrev(h, 0.0);
    std::vector<double> rowWNext(h, 0.0);
    TemporalSideField prevField, nextField;
    prevField.on = anyPrev;
    prevField.blockWeight = anyPrev ? ev.blockWeight.data() : nullptr;
    prevField.fwd = anyPrev ? ev.fwd.data() : nullptr;
    prevField.warpDxCfa = anyPrev ? ev.warpDxCfa.data() : nullptr;
    prevField.warpDyCfa = anyPrev ? ev.warpDyCfa.data() : nullptr;
    prevField.meanOffset = anyPrev ? ev.meanOffset : 0.0f;
    prevField.bw = ev.bw;
    prevField.bh = ev.bh;
    nextField.on = anyNext;
    nextField.blockWeight = anyNext ? en.blockWeight.data() : nullptr;
    nextField.fwd = anyNext ? en.fwd.data() : nullptr;
    nextField.warpDxCfa = anyNext ? en.warpDxCfa.data() : nullptr;
    nextField.warpDyCfa = anyNext ? en.warpDyCfa.data() : nullptr;
    nextField.meanOffset = anyNext ? en.meanOffset : 0.0f;
    nextField.bw = en.bw;
    nextField.bh = en.bh;
    temporalMergeRowsSoft(center, prev, next, info, meta, settings,
                          prevField, nextField, out,
                          rowWPrev.data(), rowWNext.data());
    double wSumPrev = 0.0;
    double wSumNext = 0.0;
    for (uint32_t y = 0; y < h; ++y) {
        wSumPrev += rowWPrev[y];
        wSumNext += rowWNext[y];
    }
    const long long counted = static_cast<long long>(w) * h; // every pixel is merged
    const double t4 = nowMs();

    if (report) {
        report->proxyMs = t1 - t0;
        report->matchMs = t3 - t2;
        report->mergeMs = t4 - t3;
        report->prev.present = ev.present;
        report->prev.eligible = ev.eligible;
        report->prev.acceptRate = ev.acceptRate;
        report->prev.meanWeight = counted > 0
            ? static_cast<float>(wSumPrev / static_cast<double>(counted))
            : 0.0f;
        report->prev.noiseFloor = ev.noiseFloor;
        report->prev.mafd = ev.mafd;
        report->next.present = en.present;
        report->next.eligible = en.eligible;
        report->next.acceptRate = en.acceptRate;
        report->next.meanWeight = counted > 0
            ? static_cast<float>(wSumNext / static_cast<double>(counted))
            : 0.0f;
        report->next.noiseFloor = en.noiseFloor;
        report->next.mafd = en.mafd;
    }
}

} // namespace rawedit
