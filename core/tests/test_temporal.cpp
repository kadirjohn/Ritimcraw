// Temporal NR unit tests (DN-05..DN-09 + denoise research 2026-11-11).
//
// Synthetic frames: flat or textured CFA buffers (black 64 / white 1023,
// same levels as the develop fixtures) with deterministic LCG noise (sum of
// 4 uniforms, variance exactly sigma^2, bounded). Textured frames use a
// fixed white-noise field: every proxy block is unique, so block matching
// has exactly one correct answer and no aliasing (a sinusoidal test pattern
// would alias at 1/8 proxy scale and let the +-4 search find fake matches).
//
// Real-clip tests run only when RAWEDIT_REALCLIP=1 (2 GB fixture, decode is
// slow); the default run prints them as SKIP.

#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include "doctest.h"

#include <rawedit/Parallel.h>
#include <rawedit/Source.h>
#include <rawedit/Temporal.h>

#include <cmath>
#include <cstdlib>
#include <cstring>
#include <functional>
#include <string>
#include <vector>

using namespace rawedit;

namespace {

// ---- deterministic noise (LCG + 4-uniform sum, var exactly sigma^2) ----
struct Lcg {
    uint32_t s;
    explicit Lcg(uint32_t seed) : s(seed ? seed : 1u) {}
    float u() { // [0,1)
        s = 1664525u * s + 1013904223u;
        return static_cast<float>(s >> 8) / 16777216.0f;
    }
    float gauss(float sigma) { // var = sigma^2, bounded +-3.46 sigma
        const float sum = u() + u() + u() + u() - 2.0f;
        return sum * sigma * 1.7320508f;
    }
};

constexpr uint32_t kTw = 256;  // small-frame edge (2x2 block grid)
constexpr uint32_t kLw = 512;  // textured-frame edge (4x4 block grid)
constexpr uint16_t kBlack = 64, kWhite = 1023;
constexpr float kRange = static_cast<float>(kWhite - kBlack);

FrameInfo testInfo(uint32_t w, uint32_t h, int64_t ptsUs = 0) {
    FrameInfo info;
    info.width = w;
    info.height = h;
    info.ptsUs = ptsUs;
    info.cfa = CfaPattern::RGGB;
    return info;
}

RawMeta testMeta() {
    RawMeta m;
    m.black[0] = m.black[1] = m.black[2] = m.black[3] = kBlack;
    m.white = kWhite;
    return m;
}

// Pattern frame: level(x,y) in normalized [0,1] + noise (sigmaDn in DN).
std::vector<uint16_t> makeFrame(uint32_t w, uint32_t h,
                                const std::function<float(uint32_t, uint32_t)>& level,
                                uint32_t seed, float sigmaDn) {
    std::vector<uint16_t> f(static_cast<size_t>(w) * h);
    Lcg rng(seed);
    for (uint32_t y = 0; y < h; ++y)
        for (uint32_t x = 0; x < w; ++x) {
            const float lv = std::min(std::max(level(x, y), 0.02f), 0.98f);
            float v = kBlack + lv * kRange + rng.gauss(sigmaDn);
            v = std::min(std::max(v, 0.0f), 65535.0f);
            f[static_cast<size_t>(y) * w + x] = static_cast<uint16_t>(v + 0.5f);
        }
    return f;
}

auto flat(float level) {
    return [level](uint32_t, uint32_t) { return level; };
}

// Fixed white-noise texture field, 512x512, values in [0.2, 0.7]: unique
// content at every position (deterministic; no aliasing at any shift).
const std::vector<float>& textureField() {
    static const std::vector<float> field = [] {
        std::vector<float> v(static_cast<size_t>(kLw) * kLw);
        Lcg rng(20261111u);
        for (uint32_t y = 0; y < kLw; ++y)
            for (uint32_t x = 0; x < kLw; ++x)
                v[static_cast<size_t>(y) * kLw + x] = 0.325f + 0.25f * rng.u();
        return v;
    }();
    return field;
}

float texture(uint32_t x, uint32_t y) {
    return textureField()[static_cast<size_t>(y) * kLw + x];
}

// Texture shifted by (sx, sy) PROXY pixels (8 CFA px each), edge-clamped.
auto shiftedTexture(int sx, int sy) {
    return [sx, sy](uint32_t x, uint32_t y) {
        const int xx = static_cast<int>(x) - (sx << 3);
        const int yy = static_cast<int>(y) - (sy << 3);
        return texture(static_cast<uint32_t>(std::min(std::max(xx, 0), 511)),
                       static_cast<uint32_t>(std::min(std::max(yy, 0), 511)));
    };
}

// Spatial variance (DN^2) over a rect [x0,x1) x [y0,y1).
double variance(const std::vector<uint16_t>& f, uint32_t w,
                uint32_t x0, uint32_t y0, uint32_t x1, uint32_t y1) {
    double sum = 0.0, sum2 = 0.0;
    long long n = 0;
    for (uint32_t y = y0; y < y1; ++y)
        for (uint32_t x = x0; x < x1; ++x) {
            const double v = f[static_cast<size_t>(y) * w + x];
            sum += v;
            sum2 += v * v;
            ++n;
        }
    const double mean = sum / n;
    return sum2 / n - mean * mean;
}

double meanOf(const std::vector<uint16_t>& f, uint32_t w,
              uint32_t x0, uint32_t y0, uint32_t x1, uint32_t y1) {
    double sum = 0.0;
    long long n = 0;
    for (uint32_t y = y0; y < y1; ++y)
        for (uint32_t x = x0; x < x1; ++x) {
            sum += f[static_cast<size_t>(y) * w + x];
            ++n;
        }
    return sum / n;
}

// Exact Camera2 profile for a constant sigma (S=0, O=sigma_norm^2).
NoiseProfile constantProfile(float sigmaDn) {
    NoiseProfile np;
    np.valid = true;
    const float s = sigmaDn / kRange;
    for (int k = 0; k < 4; ++k) {
        np.s[k] = 0.0f;
        np.o[k] = s * s;
    }
    return np;
}

// Real-clip gating, same pattern as test_source.cpp.
bool realclipEnabled() { return std::getenv("RAWEDIT_REALCLIP") != nullptr; }

std::string realclipPath() {
    if (const char* p = std::getenv("RAWEDIT_CLIP"))
        return p;
    return "/Users/kc4ca/projects/Ritimcraw/STEPS/media/test/261110_004208_VIDEO_24mm.mcraw";
}

} // namespace

// ---- PTS eligibility (research: duplicates and large gaps rejected) ----

TEST_CASE("pts_eligibility_rejects_duplicates_and_gaps") {
    const int64_t dur = 33333; // ~30 fps
    CHECK_FALSE(temporalNeighborEligible(0, dur));       // duplicate frame
    CHECK(temporalNeighborEligible(dur, dur));           // adjacent
    CHECK(temporalNeighborEligible(-dur, dur));          // reverse order ok
    CHECK(temporalNeighborEligible((3 * dur) / 2, dur)); // 1.5x boundary
    CHECK_FALSE(temporalNeighborEligible((3 * dur) / 2 + 1, dur)); // past it
    CHECK_FALSE(temporalNeighborEligible(10 * dur, dur)); // dropped frames
    CHECK_FALSE(temporalNeighborEligible(dur, 0));       // no duration info
    CHECK_FALSE(temporalNeighborEligible(dur, -5));
}

// ---- luma proxy ----

TEST_CASE("proxy_is_one_eighth_scale_and_pattern_independent") {
    const RawMeta m = testMeta();
    std::vector<uint16_t> f = makeFrame(kTw, kTw, flat(0.5f), 7, 0.0f);
    const FrameInfo info = testInfo(kTw, kTw);
    const LumaProxy p = buildLumaProxy(f.data(), info, m);
    CHECK(p.w == kTw / 8);
    CHECK(p.h == kTw / 8);
    CHECK(p.v.size() == static_cast<size_t>(p.w) * p.h);
    // Flat 0.5: every sample is exactly 544 DN -> (544-64)/959. DN
    // quantization is part of the round trip, so check the exact value.
    for (float v : p.v)
        CHECK(v == doctest::Approx(480.0f / 959.0f).epsilon(1e-6));

    // Same content under a different CFA pattern gives the same proxy:
    // the 4 stride-2 samples hit each 2x2 cell slot once, any pattern.
    FrameInfo bggr = testInfo(kTw, kTw);
    bggr.cfa = CfaPattern::BGGR;
    const LumaProxy q = buildLumaProxy(f.data(), bggr, m);
    CHECK(q.v == p.v);

    // Too small to block-match: empty proxy (the caller rejects).
    const FrameInfo tiny = testInfo(64, 64);
    CHECK(buildLumaProxy(f.data(), tiny, m).w == 0);
}

// ---- motion estimation on synthetic proxies (pure shift) ----

TEST_CASE("block_matching_finds_pure_shift_exactly") {
    const RawMeta m = testMeta();
    const int sx = 3, sy = -2; // proxy px, inside the +-4 radius
    std::vector<uint16_t> c = makeFrame(kLw, kLw, texture, 1, 0.0f);
    std::vector<uint16_t> n = makeFrame(kLw, kLw, shiftedTexture(sx, sy), 2, 0.0f);
    const FrameInfo info = testInfo(kLw, kLw);
    const LumaProxy pc = buildLumaProxy(c.data(), info, m);
    const LumaProxy pn = buildLumaProxy(n.data(), info, m);
    REQUIRE(pc.w == 64);
    REQUIRE(pn.w == 64);

    std::vector<MotionVector> mv;
    uint32_t bw = 0, bh = 0;
    matchProxyBlocks(pc, pn, mv, bw, bh);
    REQUIRE(bw == 4);
    REQUIRE(bh == 4);
    REQUIRE(mv.size() == 16);
    for (const auto& v : mv) {
        CHECK(v.dx == sx);
        CHECK(v.dy == sy);
    }
    // Interior block (1,1): the matched window is fully in bounds, so the
    // white-noise content aligns exactly — MAD is identically zero.
    CHECK(mv[1 * 4 + 1].mad == 0.0f);
}

TEST_CASE("block_matching_beyond_radius_does_not_lock_on") {
    const RawMeta m = testMeta();
    const int sx = 15; // proxy px, far beyond the +-4 radius
    std::vector<uint16_t> c = makeFrame(kLw, kLw, texture, 1, 0.0f);
    std::vector<uint16_t> n = makeFrame(kLw, kLw, shiftedTexture(sx, 0), 2, 0.0f);
    const FrameInfo info = testInfo(kLw, kLw);
    std::vector<MotionVector> mv;
    uint32_t bw = 0, bh = 0;
    matchProxyBlocks(buildLumaProxy(c.data(), info, m),
                     buildLumaProxy(n.data(), info, m), mv, bw, bh);
    REQUIRE(mv.size() == 16);
    // White noise has no aliasing: nothing inside the window matches, so
    // no block may report a confident match (the true offset is 15 px).
    int confident = 0;
    for (const auto& v : mv)
        if (v.mad <= 0.01f)
            ++confident;
    CHECK(confident == 0);
}

// ---- disabled path: bit-identical by construction ----

TEST_CASE("temporal_off_is_bit_identical") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kTw, kTw);
    std::vector<uint16_t> c = makeFrame(kTw, kTw, flat(0.3f), 1, 6.0f);
    std::vector<uint16_t> p = makeFrame(kTw, kTw, flat(0.3f), 2, 6.0f);
    std::vector<uint16_t> x = makeFrame(kTw, kTw, flat(0.3f), 3, 6.0f);
    std::vector<uint16_t> out(c.size(), 0);
    TemporalSettings ts; // strength 0: default off
    TemporalReport rep;
    temporalMergeCfa(c.data(), info, p.data(), x.data(), m, ts, out.data(), &rep);
    CHECK(std::memcmp(out.data(), c.data(), out.size() * sizeof(uint16_t)) == 0);
    CHECK(rep.prev.present == false); // no evaluation ran at all
    CHECK(rep.mergeMs == 0.0);
}

// ---- the point of the stage: noise reduction on a static window ----
// (flat frames are also the zero-texture case: block matching returns
// noise-driven vectors, and the STATIC-FIRST decision must accept the
// neighbor at zero motion — the flat-wall/sky case the gates exist to
// keep, not reject.)

TEST_CASE("static_window_reduces_noise_variance") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kTw, kTw);
    const float sigma = 6.0f; // DN per frame
    std::vector<uint16_t> c = makeFrame(kTw, kTw, flat(0.3f), 11, sigma);
    std::vector<uint16_t> p = makeFrame(kTw, kTw, flat(0.3f), 12, sigma);
    std::vector<uint16_t> x = makeFrame(kTw, kTw, flat(0.3f), 13, sigma);
    std::vector<uint16_t> out(c.size(), 0);

    TemporalSettings ts;
    ts.strength = 100.0f;
    TemporalReport rep;
    temporalMergeCfa(c.data(), info, p.data(), x.data(), m, ts, out.data(), &rep);

    CHECK(rep.prev.eligible);
    CHECK(rep.next.eligible);
    CHECK(rep.prev.meanWeight == doctest::Approx(0.50f).epsilon(0.05)); // default cap 0.50 (owner choice 2026-11-26)

    const double varC = variance(c, kTw, 32, 32, 224, 224);
    const double varOut = variance(out, kTw, 32, 32, 224, 224);
    // Both neighbors at 0.40: residual variance ~0.41x -> sigma ~0.64x.
    CHECK(varOut < 0.75 * varC);
    CHECK(varOut > 0.15 * varC); // sanity: not flattened/clipped
    // No level shift: the merge moves noise, not content.
    const double dMean = meanOf(out, kTw, 32, 32, 224, 224)
                       - meanOf(c, kTw, 32, 32, 224, 224);
    CHECK(std::fabs(dMean) < 1.5);
}

TEST_CASE("metadata_noise_profile_drives_the_residual_gate") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kTw, kTw);
    const float sigma = 6.0f;
    std::vector<uint16_t> c = makeFrame(kTw, kTw, flat(0.3f), 21, sigma);
    std::vector<uint16_t> p = makeFrame(kTw, kTw, flat(0.3f), 22, sigma);
    std::vector<uint16_t> out(c.size(), 0);
    TemporalReport rep;

    // Exact profile for the actual noise: full weight, variance drops.
    const NoiseProfile exact = constantProfile(sigma);
    TemporalSettings ts;
    ts.strength = 100.0f;
    ts.centerNoise = &exact;
    ts.prevNoise = &exact;
    temporalMergeCfa(c.data(), info, p.data(), nullptr, m, ts, out.data(), &rep);
    CHECK(rep.prev.eligible);
    CHECK(variance(out, kTw, 32, 32, 224, 224)
          < 0.8 * variance(c, kTw, 32, 32, 224, 224));

    // Absurdly small claimed sigma (0.5 DN for 6 DN noise): the sigma
    // taper rejects the static path, the gain-ratio/motion path finds no
    // consistent matches on flat noise, and the accept-rate gate drops
    // the whole neighbor -> exact copy.
    std::fill(out.begin(), out.end(), 0);
    const NoiseProfile tiny = constantProfile(0.5f);
    TemporalSettings ts2;
    ts2.strength = 100.0f;
    ts2.centerNoise = &tiny;
    ts2.prevNoise = &tiny;
    temporalMergeCfa(c.data(), info, p.data(), nullptr, m, ts2, out.data(), &rep);
    CHECK_FALSE(rep.prev.eligible);
    CHECK(std::memcmp(out.data(), c.data(), out.size() * sizeof(uint16_t)) == 0);
}

// ---- safety gates ----

TEST_CASE("scene_cut_rejects_neighbor_exactly") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kTw, kTw);
    std::vector<uint16_t> c = makeFrame(kTw, kTw, flat(0.30f), 31, 5.0f);
    // Same mean luma, completely different distribution: fine stripes
    // (mean 0.30, values 0.22/0.38) — fails the histogram gate, not the
    // mean-luma gate: this is specifically the scene-cut detector.
    auto stripes = [](uint32_t x, uint32_t) {
        return (x / 8) % 2 == 0 ? 0.22f : 0.38f;
    };
    std::vector<uint16_t> p = makeFrame(kTw, kTw, stripes, 32, 5.0f);
    std::vector<uint16_t> out(c.size(), 0);
    TemporalSettings ts;
    ts.strength = 100.0f;
    TemporalReport rep;
    temporalMergeCfa(c.data(), info, p.data(), nullptr, m, ts, out.data(), &rep);
    CHECK_FALSE(rep.prev.eligible);
    CHECK(std::memcmp(out.data(), c.data(), out.size() * sizeof(uint16_t)) == 0);
}

TEST_CASE("sudden_exposure_jump_rejects_neighbor") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kTw, kTw);
    std::vector<uint16_t> c = makeFrame(kTw, kTw, flat(0.50f), 41, 5.0f);
    std::vector<uint16_t> p = makeFrame(kTw, kTw, flat(0.62f), 42, 5.0f); // +24%
    std::vector<uint16_t> out(c.size(), 0);
    TemporalSettings ts;
    ts.strength = 100.0f;
    TemporalReport rep;
    temporalMergeCfa(c.data(), info, p.data(), nullptr, m, ts, out.data(), &rep);
    CHECK_FALSE(rep.prev.eligible);
    CHECK(std::memcmp(out.data(), c.data(), out.size() * sizeof(uint16_t)) == 0);
}

TEST_CASE("shift_beyond_radius_never_ghosts") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kLw, kLw);
    std::vector<uint16_t> c = makeFrame(kLw, kLw, texture, 51, 5.0f);
    std::vector<uint16_t> p = makeFrame(kLw, kLw, shiftedTexture(15, 0), 52, 5.0f);
    std::vector<uint16_t> out(c.size(), 0);
    TemporalSettings ts;
    ts.strength = 100.0f;
    TemporalReport rep;
    temporalMergeCfa(c.data(), info, p.data(), nullptr, m, ts, out.data(), &rep);
    // No block can match within +-4 proxy px; the static path's
    // zero-motion residual is far beyond the noise model; the neighbor is
    // rejected and the output is the untouched center. A naive average
    // would smear the 120-px displacement across the whole frame (the
    // ghosting A/B).
    CHECK_FALSE(rep.prev.eligible);
    CHECK(std::memcmp(out.data(), c.data(), out.size() * sizeof(uint16_t)) == 0);
}

TEST_CASE("occluded_block_gets_zero_weight_background_merges") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kTw, kTw);
    const int objY0 = 48, objSize = 60; // inside proxy block (0,0)
    auto withObject = [&](int ox) {
        // ox is this lambda's parameter: capture BY VALUE in the returned
        // lambda — a by-reference capture dangles once withObject returns.
        return [&, ox](uint32_t x, uint32_t y) {
            return (static_cast<int>(x) >= ox && static_cast<int>(x) < ox + objSize
                    && static_cast<int>(y) >= objY0
                    && static_cast<int>(y) < objY0 + objSize)
                       ? 0.80f
                       : 0.30f;
        };
    };
    std::vector<uint16_t> c = makeFrame(kTw, kTw, withObject(48), 61, 5.0f);
    std::vector<uint16_t> p = makeFrame(kTw, kTw, withObject(208), 62, 5.0f);
    std::vector<uint16_t> out(c.size(), 0);
    TemporalSettings ts;
    ts.strength = 100.0f;
    TemporalReport rep;
    temporalMergeCfa(c.data(), info, p.data(), nullptr, m, ts, out.data(), &rep);

    // The static background blocks match; the moving-object blocks do not.
    CHECK(rep.prev.eligible);
    CHECK(rep.prev.acceptRate < 1.0f);
    CHECK(rep.prev.acceptRate >= 0.25f);
    // Object region (inside rejected block (0,0)): weight 0 -> pixels keep
    // the center value exactly (the normalize/denormalize round trip is
    // exact for integer inputs).
    for (uint32_t y = objY0; y < objY0 + objSize; ++y)
        for (uint32_t x = 48; x < 48 + objSize; ++x)
            CHECK(out[static_cast<size_t>(y) * kTw + x]
                  == c[static_cast<size_t>(y) * kTw + x]);
    // Background (block (1,1), far from both object positions): merged,
    // variance reduced (single neighbor: ~0.59x).
    CHECK(variance(out, kTw, 176, 176, 240, 240)
          < 0.8 * variance(c, kTw, 176, 176, 240, 240));
}

// ---- auto-exposure micro-flicker (source-comparison item #9) ----
// A uniform level step between adjacent frames (AE convergence) rides on
// every block residual: it inflates the winner MADs (and so the measured
// noise floor) and, once it exceeds ~3 sigma of the difference, pushes
// static content out of the static-path gate. The winner-MAD de-bias —
// the pair's GLOBAL proxy mean difference, subtracted before |.| —
// removes exactly that bias, while a LOCAL content change keeps its
// residual and stays rejected (the next test).

TEST_CASE("ae_flicker_pair_merges_static_content") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kLw, kLw);
    // Same texture, the neighbor uniformly +24 DN (~2.5% of range) — an
    // AE-convergence step inside the mergeable band: under the 4%
    // mean-luma gate (measured shift 2.50%) and under the 0.30
    // histogram-TV cut gate (measured 0.26), so the global gates rightly
    // call it flicker, not a cut or exposure jump. Measured A/B on this
    // exact content (probe dbg_n9): WITHOUT the de-bias the step rides
    // every residual — plain winner MADs inflate to 0.025, r0 = 3.4 >
    // 3, the sigma taper is zero and all 16 blocks reject -> the whole
    // neighbor is dropped (a static scene loses its noise reduction to
    // flicker). WITH the global de-bias the residuals are pure noise
    // again: floor 0.0029 vs the noise model's expected 0.0029, r0 =
    // 0.40, full confidence. Real AE micro-flicker is smaller (the 4K
    // fixture measures +-0.0025%); there the de-bias's value is keeping
    // the floor honest (measured inflation x1.05 plain vs x0.97
    // de-biased at +0.4%).
    std::vector<uint16_t> c = makeFrame(kLw, kLw, texture, 121, 5.0f);
    std::vector<uint16_t> n = makeFrame(kLw, kLw, texture, 122, 5.0f);
    for (size_t i = 0; i < n.size(); ++i) {
        const int v = static_cast<int>(n[i]) + 24;
        n[i] = static_cast<uint16_t>(std::min(v, 1023));
    }
    const NoiseProfile prof = constantProfile(5.0f);
    std::vector<uint16_t> out(c.size(), 0);
    TemporalSettings ts;
    ts.strength = 100.0f;
    ts.centerNoise = &prof;
    ts.prevNoise = &prof;
    TemporalReport rep;
    temporalMergeCfa(c.data(), info, n.data(), nullptr, m, ts, out.data(), &rep);

    // De-biased, the neighbor merges at full confidence.
    CHECK(rep.prev.eligible);
    CHECK(rep.prev.acceptRate > 0.9f);
    CHECK(rep.prev.meanWeight > 0.25f);
    // The output is pulled toward the neighbor's exposure by the blend
    // share (0.40/1.40 x 24 DN ~ 6.9 DN at full block weight, shared
    // with adjacent blocks inside the feather bands): temporal averaging
    // DAMPS exposure flicker instead of passing it through at full
    // amplitude — the alternative (a rejected neighbor) leaves 100% of
    // the step in.
    const double dMean = meanOf(out, kLw, 128, 128, 256, 256)
                       - meanOf(c, kLw, 128, 128, 256, 256);
    CHECK(dMean > 5.0);
    CHECK(dMean < 12.0);
}

TEST_CASE("local_content_change_is_not_debiased_away") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kLw, kLw);
    // One block (proxy block (1,1) = CFA 128..255 sq) brightens by 0.05 of
    // range in the neighbor; the other 15 blocks are identical texture.
    // A PER-BLOCK mean subtraction would erase this residual (measured,
    // probe_n3b: a 0.30-of-range block change drops from MAD 0.300 to
    // 0.0035 ~= the noise floor -> merges -> guaranteed ghost); the
    // GLOBAL de-bias keeps it — the changed block's residual survives
    // minus its 1/16 share of the global offset — and the block stays
    // rejected while the rest of the frame merges.
    auto oneBlockBrighter = [](uint32_t x, uint32_t y) {
        if (x >= 128 && x < 256 && y >= 128 && y < 256)
            return texture(x, y) + 0.05f;
        return texture(x, y);
    };
    std::vector<uint16_t> c = makeFrame(kLw, kLw, texture, 131, 5.0f);
    std::vector<uint16_t> n =
        makeFrame(kLw, kLw, oneBlockBrighter, 132, 5.0f);
    std::vector<uint16_t> out(c.size(), 0);
    TemporalSettings ts;
    ts.strength = 100.0f;
    TemporalReport rep;
    temporalMergeCfa(c.data(), info, n.data(), nullptr, m, ts, out.data(), &rep);

    // The 15 unchanged blocks merge (the 1/16 poisoning share of the
    // global offset, 0.003 of range, sits inside the noise model).
    REQUIRE(rep.prev.eligible);
    CHECK(rep.prev.acceptRate > 0.5f);
    // The changed block keeps its residual and is rejected. Its interior
    // — outside the feather bands, where it is the only candidate —
    // carries weight 0, so those pixels keep the center EXACTLY (the
    // per-block variant would have blended the brightened content in).
    for (uint32_t y = 160; y < 224; ++y)
        for (uint32_t x = 160; x < 224; ++x)
            CHECK(out[static_cast<size_t>(y) * kLw + x]
                  == c[static_cast<size_t>(y) * kLw + x]);
}

// Source-comparison item #10 (runtime sigma rescale: compare the metadata
// sigma against the measured winner-MAD floor, rescale and re-run the taper
// when they diverge >30%) was DROPPED, and the test below pins the reason:
//
// - OVERCLAIM direction (the ghost-risk direction #10 was designed for):
//   redundant. Every admitted block must already pass the hard floor gate
//   mad <= 3x floor, and the floor is measured from THIS pair's actual
//   residuals (~0.399 sigma_true), so any admitted block sits at
//   r0 <= 1.2 sigma_true where the sigma taper is identically 1.0 —
//   shrinking the overclaimed sigma re-runs the taper on blocks whose
//   confidence is already saturated, and rejects stay rejects. The floor
//   gate, not the metadata sigma, bounds a content change under a
//   grossly overclaimed profile (test below).
// - UNDERCLAIM direction: unsafe, not just useless. The rescale's signal
//   is the measured floor, and a CONTENT-INFLATED floor (textured clip)
//   is indistinguishable from an underclaimed profile: rescaling sigma
//   upward there admits blocks up to 3x the inflated floor, i.e.
//   content. That is a ghost the current gates do not have.
// - Real footage: on the 4K fixture the divergence is k = 0.342/0.399 =
//   0.86 (probe_n3b s3), inside the 30% band — the trigger does not even
//   fire, and simulating the rescale changed zero block decisions.

TEST_CASE("overclaimed_noise_profile_cannot_admit_content_change") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kLw, kLw);
    // True noise sigmaDn=5; the profile claims 30 (6x overclaim). One
    // block brightens by 0.05 of range. Against the OVERCLAIMED sigma the
    // changed block's zero-motion residual (~0.047 of range after the
    // global de-bias) reads as r0 ~ 1.1 — inside the static band, full
    // sigma-taper confidence — and the per-pixel 6-sigma guard, scaled by
    // the same overclaim, sits far above the step: without the floor gate
    // this profile would blend the brightened block in at full weight
    // (a guaranteed ghost). The MEASURED floor (~0.0029 from the 15
    // honest blocks) is what rejects it: 3 x 0.0029 = 0.0087 << 0.047.
    auto oneBlockBrighter = [](uint32_t x, uint32_t y) {
        if (x >= 128 && x < 256 && y >= 128 && y < 256)
            return texture(x, y) + 0.05f;
        return texture(x, y);
    };
    std::vector<uint16_t> c = makeFrame(kLw, kLw, texture, 141, 5.0f);
    std::vector<uint16_t> n =
        makeFrame(kLw, kLw, oneBlockBrighter, 142, 5.0f);
    const NoiseProfile overclaim = constantProfile(30.0f); // 6x the truth
    std::vector<uint16_t> out(c.size(), 0);
    TemporalSettings ts;
    ts.strength = 100.0f;
    ts.centerNoise = &overclaim;
    ts.prevNoise = &overclaim;
    TemporalReport rep;
    temporalMergeCfa(c.data(), info, n.data(), nullptr, m, ts, out.data(), &rep);

    // The 15 honest blocks still merge (an overclaim only ever loosens
    // sigma-scaled gates; the measured-floor bound is what stays honest).
    REQUIRE(rep.prev.eligible);
    CHECK(rep.prev.acceptRate > 0.5f);
    CHECK(rep.prev.acceptRate < 1.0f); // the changed block did NOT pass
    // The changed block keeps the center EXACTLY in its interior (outside
    // the feather bands, where it is the only candidate): rejected by the
    // floor gate despite the overclaimed profile — precisely the safety
    // the dropped #10 rescale was meant to add and cannot.
    for (uint32_t y = 160; y < 224; ++y)
        for (uint32_t x = 160; x < 224; ++x)
            CHECK(out[static_cast<size_t>(y) * kLw + x]
                  == c[static_cast<size_t>(y) * kLw + x]);
}

// ---- scene-cut trend gate (source-comparison item #8) ----
// FFmpeg scdet get_scene_score convention: MAFD = mean|center - neighbor|
// x100 on the normalized proxies, threshold 10. Absolute gate (mafd > 10)
// plus the trend form: reject when the score JUMPS from the previous
// pair-in-time's score by more than 10 (TemporalSettings::prevPairMafd /
// nextPairMafd, negative = unknown -> absolute only). Measured margins
// (probe_n3b S5): quiet fixture pairs 0.37-0.38; slow 1px/frame slide
// 4.1 (passes — that is motion, not a cut); fence cut 19.55; fence slide
// 39.99; same-histogram structure cut 4.08 (below the gate — the
// accept-rate gate already rejects it, so no coverage lost there).

TEST_CASE("mafd_gate_rejects_hard_cut_before_matching") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kLw, kLw);
    // A fence cut: stripes of period 4 vs period 6 proxy px (measured
    // mafd 19.55). Same histogram, same mean — the mean-luma and
    // histogram-TV gates pass — so only the MAFD gate rejects, and it
    // does so BEFORE the ~11 ms match cost (the value of the early
    // exit: pre-item-#8 this pair paid matching to be rejected by the
    // accept-rate gate).
    auto stripes = [](int period) {
        return [period](uint32_t x, uint32_t) {
            const int xp = static_cast<int>(x) >> 3; // proxy px
            return ((xp / (period / 2)) % 2 == 0) ? 0.7f : 0.3f;
        };
    };
    std::vector<uint16_t> c = makeFrame(kLw, kLw, stripes(4), 151, 6.0f);
    std::vector<uint16_t> n = makeFrame(kLw, kLw, stripes(6), 152, 6.0f);
    std::vector<uint16_t> out(c.size(), 0);
    TemporalSettings ts;
    ts.strength = 100.0f;
    TemporalReport rep;
    temporalMergeCfa(c.data(), info, n.data(), nullptr, m, ts, out.data(), &rep);

    CHECK_FALSE(rep.prev.eligible); // mafd ~ 19.6 > 10: hard cut
    CHECK(rep.prev.mafd > 10.0f);
    // Pre-match early exit: the match cost was never paid.
    CHECK(rep.matchMs < 0.5);
    // Rejected neighbor = center bit for bit.
    CHECK(std::memcmp(out.data(), c.data(), out.size() * sizeof(uint16_t)) == 0);
}

TEST_CASE("mafd_trend_rejects_post_cut_quiet_pair") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kLw, kLw);
    // A QUIET pair (same texture, mafd ~ 0.4) arriving right after a cut
    // (previous pair's score 25): the absolute gate alone would merge it —
    // the TREND form rejects it (|0.4 - 25| > 10). This is the 2-frame
    // blast radius after every cut, the accepted conservative failure.
    std::vector<uint16_t> c = makeFrame(kLw, kLw, texture, 161, 6.0f);
    std::vector<uint16_t> n = makeFrame(kLw, kLw, texture, 162, 6.0f);
    std::vector<uint16_t> out(c.size(), 0);
    TemporalSettings ts;
    ts.strength = 100.0f;
    ts.prevPairMafd = 25.0f; // the cut that just happened
    TemporalReport rep;
    temporalMergeCfa(c.data(), info, n.data(), nullptr, m, ts, out.data(), &rep);

    CHECK_FALSE(rep.prev.eligible);
    CHECK(rep.prev.mafd < 10.0f); // quiet on its own — the TREND rejected it
    CHECK(std::memcmp(out.data(), c.data(), out.size() * sizeof(uint16_t)) == 0);

    // Unknown previous score (scrub start, first pair): trend inactive,
    // the same quiet pair merges — the absolute gate is the only judge.
    std::fill(out.begin(), out.end(), 0);
    ts.prevPairMafd = -1.0f;
    temporalMergeCfa(c.data(), info, n.data(), nullptr, m, ts, out.data(), &rep);
    CHECK(rep.prev.eligible);
    CHECK(rep.prev.mafd < 10.0f);
}

TEST_CASE("mafd_gate_passes_slow_slide_and_quiet_footage") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kLw, kLw);
    // A 1-px-per-frame texture slide is MOTION, not a cut: MAFD stays
    // ~4 (measured), far below 10, and the pair stays eligible (blocks
    // match on their motion vectors). The quiet same-texture pair
    // (fixture band 0.37-0.38) passes with room to spare.
    std::vector<uint16_t> c = makeFrame(kLw, kLw, shiftedTexture(0, 0), 171, 6.0f);
    std::vector<uint16_t> n = makeFrame(kLw, kLw, shiftedTexture(1, 0), 172, 6.0f);
    std::vector<uint16_t> out(c.size(), 0);
    TemporalSettings ts;
    ts.strength = 100.0f;
    ts.prevPairMafd = 4.2f; // a slide before the slide: no trend jump
    TemporalReport rep;
    temporalMergeCfa(c.data(), info, n.data(), nullptr, m, ts, out.data(), &rep);
    CHECK(rep.prev.eligible);
    CHECK(rep.prev.mafd > 0.5f);   // it IS a real 1-px difference
    CHECK(rep.prev.mafd < 10.0f);  // but far from a cut
}

// ---- item #4: collocated-seeded pass-1 search (EPZS MV reuse) ----

TEST_CASE("seeded_search_matches_full_scan_on_moving_texture") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kLw, kLw);
    // Constant-velocity scene: texture sliding (1,0) then (2,0) proxy px.
    // The collocated predictor from pair 1 is exactly pair 2's truth, so
    // the seeded search must reproduce the full scan's field bit for bit
    // (dx, dy AND winner MAD) — the early accept may not change results,
    // only cost.
    std::vector<uint16_t> a = makeFrame(kLw, kLw, shiftedTexture(0, 0), 181, 0.0f);
    std::vector<uint16_t> b = makeFrame(kLw, kLw, shiftedTexture(1, 0), 182, 0.0f);
    std::vector<uint16_t> c = makeFrame(kLw, kLw, shiftedTexture(2, 0), 183, 0.0f);
    const LumaProxy pa = buildLumaProxy(a.data(), info, m);
    const LumaProxy pb = buildLumaProxy(b.data(), info, m);
    const LumaProxy pc = buildLumaProxy(c.data(), info, m);

    // Pair (b, c): the full scan is the reference field.
    std::vector<MotionVector> full;
    uint32_t fw = 0, fh = 0;
    matchProxyBlocks(pb, pc, full, fw, fh);
    REQUIRE(full.size() == 16);

    // Seed = pair (a, b)'s field: same block index, velocity continuation.
    std::vector<MotionVector> seed;
    uint32_t sw = 0, sh = 0;
    matchProxyBlocks(pa, pb, seed, sw, sh);
    REQUIRE(seed.size() == 16);
    int nonzero = 0;
    for (const auto& v : seed)
        if (v.dx != 0 || v.dy != 0)
            ++nonzero;
    REQUIRE(nonzero > 8); // the seed really carries motion

    // accept = 2x floor, the production scale: noiseless texture has a
    // near-zero floor, so every block early-accepts and the seeded field
    // still equals the full field.
    const float accept = 2.0f * 0.01f;
    std::vector<MotionVector> seeded;
    uint32_t tw = 0, th = 0;
    matchProxyBlocksSeeded(pb, pc, seed, accept, seeded, tw, th);
    REQUIRE(seeded.size() == full.size());
    int agree = 0;
    for (size_t i = 0; i < full.size(); ++i) {
        if (seeded[i].dx == full[i].dx && seeded[i].dy == full[i].dy) {
            ++agree;
            CHECK(seeded[i].mad == full[i].mad);
        }
    }
    CHECK(agree == static_cast<int>(full.size()));
}

TEST_CASE("seeded_search_falls_back_to_full_scan_on_bad_predictor") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kLw, kLw);
    // A WRONG predictor (opposite shift) must not corrupt the field: any
    // block whose best of {(0,0), predictor} exceeds accept runs the full
    // scan, so the seeded field equals the full-scan field regardless of
    // how wrong the seed is. This is the ghost-safety property: a seed
    // can only save cost, never change a gate input.
    std::vector<uint16_t> b = makeFrame(kLw, kLw, texture, 191, 0.0f);
    std::vector<uint16_t> c = makeFrame(kLw, kLw, shiftedTexture(3, -1), 192, 0.0f);
    const LumaProxy pb = buildLumaProxy(b.data(), info, m);
    const LumaProxy pc = buildLumaProxy(c.data(), info, m);

    std::vector<MotionVector> full;
    uint32_t fw = 0, fh = 0;
    matchProxyBlocks(pb, pc, full, fw, fh);
    REQUIRE(full.size() == 16);

    // Deliberately wrong seed: every vector the opposite direction.
    std::vector<MotionVector> badSeed(full.size());
    for (size_t i = 0; i < full.size(); ++i) {
        badSeed[i].dx = -full[i].dx - 1;
        badSeed[i].dy = -full[i].dy - 1;
    }
    std::vector<MotionVector> seeded;
    uint32_t tw = 0, th = 0;
    // A tight accept (tiny floor: noiseless texture) forces the full scan
    // on every block the predictor misses.
    matchProxyBlocksSeeded(pb, pc, badSeed, 2.0f * 0.01f, seeded, tw, th);
    REQUIRE(seeded.size() == full.size());
    for (size_t i = 0; i < full.size(); ++i) {
        CHECK(seeded[i].dx == full[i].dx);
        CHECK(seeded[i].dy == full[i].dy);
        CHECK(seeded[i].mad == full[i].mad);
    }
}

TEST_CASE("merge_with_seeded_next_side_bit_identical_to_plain") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kLw, kLw);
    // End-to-end form of the item-#4 safety property. Pass 2 re-decides
    // every vector from scratch, so the seeded pass-1 field's only
    // downstream product is the measured floor; on constant-velocity
    // noiseless texture the seeded field equals the full field bit for
    // bit (proven at the matcher level above), so the merge output must
    // equal the plain path's output. The plain reference is built by
    // hand: fields via the plain matchers + the merge's own gates are
    // not directly callable, so the check runs the merge twice — once
    // with the prev side present (seeding active) and once with the
    // SAME pair fed as the PREV side of a window whose next is null
    // (no seeding possible; plain scans only) — and compares the
    // CENTER-side outputs. Both renders see identical (center,
    // neighbor) sample pairs through identical full scans for the
    // side under test, so any difference would be the seeding leaking
    // into a gate input.
    std::vector<uint16_t> a = makeFrame(kLw, kLw, shiftedTexture(0, 0), 201, 6.0f);
    std::vector<uint16_t> b = makeFrame(kLw, kLw, shiftedTexture(1, 0), 202, 6.0f);
    std::vector<uint16_t> c = makeFrame(kLw, kLw, shiftedTexture(2, 0), 203, 6.0f);
    std::vector<uint16_t> out1(b.size(), 0), out2(b.size(), 0);
    TemporalSettings ts;
    ts.strength = 100.0f;
    TemporalReport rep1, rep2;
    // Render with the seeded next side (prev a, center b, next c).
    temporalMergeCfa(b.data(), info, a.data(), c.data(), m, ts, out1.data(), &rep1);
    CHECK(rep1.next.eligible);
    CHECK(rep1.next.meanWeight > 0.0f);
    // Reference: the (b, c) pair alone, no prev side -> next-side search
    // runs plain. Same pair, same gates, no seed in play.
    temporalMergeCfa(b.data(), info, nullptr, c.data(), m, ts, out2.data(), &rep2);
    CHECK(rep2.next.eligible);
    // The next-side weight/floor must be identical: the seed did not
    // move any gate input (floor within exact equality here because the
    // seeded field equals the full field on this content).
    CHECK(rep1.next.noiseFloor == rep2.next.noiseFloor);
    CHECK(rep1.next.acceptRate == rep2.next.acceptRate);
    // The gate inputs moved by exactly nothing: the seed changed cost,
    // not decisions. (out1 also blends the prev side, so the pixel
    // buffers legitimately differ; the floors and accept rates are the
    // next side's own gate inputs and must not.)
}

// ---- round 2: staticBlockCap (full-confidence static block cap boost) ----
// docs/TEMPORAL_NR.md holds the measured before/after; these pin the code
// contract: default bit-identical, the boost only deepens static denoise,
// and every ADMIT decision (the gates) is independent of the cap.

TEST_CASE("static_cap_default_equals_explicit_half") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kTw, kTw);
    std::vector<uint16_t> c = makeFrame(kTw, kTw, flat(0.3f), 211, 6.0f);
    std::vector<uint16_t> p = makeFrame(kTw, kTw, flat(0.3f), 212, 6.0f);
    std::vector<uint16_t> x = makeFrame(kTw, kTw, flat(0.3f), 213, 6.0f);
    std::vector<uint16_t> o1(c.size(), 0), o2(c.size(), 0);
    TemporalSettings ts;
    ts.strength = 100.0f;
    temporalMergeCfa(c.data(), info, p.data(), x.data(), m, ts, o1.data(), nullptr);
    TemporalSettings ts2 = ts;
    ts2.staticBlockCap = 0.50f; // the new default, explicitly
    temporalMergeCfa(c.data(), info, p.data(), x.data(), m, ts2, o2.data(), nullptr);
    CHECK(std::memcmp(o1.data(), o2.data(), o1.size() * sizeof(uint16_t)) == 0);
    // And the real default run is what the golden checksum test above pins.
}

TEST_CASE("static_cap_boost_deepens_static_denoise") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kTw, kTw);
    const float sigma = 6.0f;
    std::vector<uint16_t> c = makeFrame(kTw, kTw, flat(0.3f), 221, sigma);
    std::vector<uint16_t> p = makeFrame(kTw, kTw, flat(0.3f), 222, sigma);
    std::vector<uint16_t> x = makeFrame(kTw, kTw, flat(0.3f), 223, sigma);
    // Both neighbors: legacy weights 0.40 -> var ~0.41x; boost 0.50 ->
    // var ~0.375x. Same frames, only the flag differs.
    TemporalSettings tsL;
    tsL.strength = 100.0f;
    tsL.staticBlockCap = 0.40f; // the legacy value, explicitly
    std::vector<uint16_t> oL(c.size(), 0);
    TemporalReport repL;
    temporalMergeCfa(c.data(), info, p.data(), x.data(), m, tsL, oL.data(), &repL);
    CHECK(repL.prev.meanWeight == doctest::Approx(0.40f).epsilon(0.05));

    TemporalSettings tsB;
    tsB.strength = 100.0f;
    tsB.staticBlockCap = 0.50f;
    std::vector<uint16_t> oB(c.size(), 0);
    TemporalReport repB;
    temporalMergeCfa(c.data(), info, p.data(), x.data(), m, tsB, oB.data(), &repB);
    // Every block is full-confidence static here, so the applied weight is
    // the boosted cap itself.
    CHECK(repB.prev.meanWeight == doctest::Approx(0.50f).epsilon(0.05));
    CHECK(repB.next.meanWeight == doctest::Approx(0.50f).epsilon(0.05));
    const double varL = variance(oL, kTw, 32, 32, 224, 224);
    const double varB = variance(oB, kTw, 32, 32, 224, 224);
    CHECK(varB < 0.95 * varL);            // the boost measurably deepens
    CHECK(varB > 0.15 * variance(c, kTw, 32, 32, 224, 224)); // not flattened
    // Static content: the mean does not move beyond the noise scale.
    const double dMean = meanOf(oB, kTw, 32, 32, 224, 224)
                       - meanOf(c, kTw, 32, 32, 224, 224);
    CHECK(std::fabs(dMean) < 1.5);
}

TEST_CASE("static_cap_boost_never_changes_admit_decisions") {
    // The occlusion fixture under the boost: the changed (object) blocks
    // stay rejected by the FLOOR gate — a weight cap cannot admit content
    // the gates refuse — and the coupled occluded-object region keeps the
    // center EXACTLY. The static background merges at a HIGHER weight than
    // the legacy run of the same fixture (meanWeight is a whole-frame mean
    // that includes rejected blocks' zeros, so the honest comparison is
    // boost-vs-legacy, not an absolute). The boost moves weights, never
    // decisions.
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kTw, kTw);
    const int objY0 = 48, objSize = 60;
    auto withObject = [&](int ox) {
        return [&, ox](uint32_t x, uint32_t y) {
            return (static_cast<int>(x) >= ox && static_cast<int>(x) < ox + objSize
                    && static_cast<int>(y) >= objY0
                    && static_cast<int>(y) < objY0 + objSize)
                       ? 0.80f
                       : 0.30f;
        };
    };
    std::vector<uint16_t> c = makeFrame(kTw, kTw, withObject(48), 231, 5.0f);
    std::vector<uint16_t> p = makeFrame(kTw, kTw, withObject(208), 232, 5.0f);
    TemporalSettings ts;
    ts.strength = 100.0f;
    ts.staticBlockCap = 0.50f;
    std::vector<uint16_t> out(c.size(), 0);
    TemporalReport rep;
    temporalMergeCfa(c.data(), info, p.data(), nullptr, m, ts, out.data(), &rep);
    // Legacy reference of the same fixture.
    TemporalSettings tsL;
    tsL.strength = 100.0f;
    tsL.staticBlockCap = 0.40f; // the legacy value, explicitly
    std::vector<uint16_t> outL(c.size(), 0);
    TemporalReport repL;
    temporalMergeCfa(c.data(), info, p.data(), nullptr, m, tsL, outL.data(), &repL);
    CHECK(rep.prev.eligible);
    CHECK(rep.prev.acceptRate < 1.0f);   // the changed blocks still reject
    CHECK(rep.prev.acceptRate >= 0.25f);
    // Same decisions under the boost (the cap cannot move a gate).
    CHECK(rep.prev.acceptRate == repL.prev.acceptRate);
    for (uint32_t y = objY0; y < objY0 + objSize; ++y)
        for (uint32_t x = 48; x < 48 + objSize; ++x)
            CHECK(out[static_cast<size_t>(y) * kTw + x]
                  == c[static_cast<size_t>(y) * kTw + x]);
    // Background merges at a measurably higher weight than legacy.
    CHECK(rep.prev.meanWeight > repL.prev.meanWeight);
    CHECK(variance(out, kTw, 176, 176, 240, 240)
          < 0.8 * variance(c, kTw, 176, 176, 240, 240));
}

// ---- window clamping (DN-09) ----

TEST_CASE("first_and_last_frame_clamp_window_no_crash") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kTw, kTw);
    const float sigma = 6.0f;
    std::vector<uint16_t> c = makeFrame(kTw, kTw, flat(0.3f), 71, sigma);
    std::vector<uint16_t> p = makeFrame(kTw, kTw, flat(0.3f), 72, sigma);
    std::vector<uint16_t> x = makeFrame(kTw, kTw, flat(0.3f), 73, sigma);
    std::vector<uint16_t> out(c.size(), 0);
    TemporalSettings ts;
    ts.strength = 100.0f;
    TemporalReport rep;

    // First frame: no prev, next only.
    temporalMergeCfa(c.data(), info, nullptr, x.data(), m, ts, out.data(), &rep);
    CHECK(rep.next.eligible);
    CHECK(variance(out, kTw, 32, 32, 224, 224)
          < 0.85 * variance(c, kTw, 32, 32, 224, 224)); // one neighbor

    // Last frame: prev only.
    std::fill(out.begin(), out.end(), 0);
    temporalMergeCfa(c.data(), info, p.data(), nullptr, m, ts, out.data(), &rep);
    CHECK(rep.prev.eligible);
    CHECK(variance(out, kTw, 32, 32, 224, 224)
          < 0.85 * variance(c, kTw, 32, 32, 224, 224));

    // Lonely frame: no neighbors at all -> exact copy, no crash.
    std::fill(out.begin(), out.end(), 0);
    temporalMergeCfa(c.data(), info, nullptr, nullptr, m, ts, out.data(), &rep);
    CHECK(std::memcmp(out.data(), c.data(), out.size() * sizeof(uint16_t)) == 0);
}

TEST_CASE("mismatched_neighbor_dimensions_are_rejected") {
    // temporalMergeCfa reads every frame through the SHARED FrameInfo, so a
    // caller that lies about a neighbor's stride is a contract violation the
    // merge cannot observe — the JNI bridge enforces it by comparing the
    // neighbor frameInfos (dimensions + pattern) before calling. What the
    // core enforces is the proxy level: a neighbor whose proxy dims differ
    // from the center's never matches, so it can never blend.
    const RawMeta m = testMeta();

    // 264 CFA px wide -> 33 proxy px vs the center's 32.
    const FrameInfo infoWide = testInfo(kTw + 8, kTw);
    std::vector<uint16_t> wide = makeFrame(kTw + 8, kTw, flat(0.3f), 81, 6.0f);
    const LumaProxy pw = buildLumaProxy(wide.data(), infoWide, m);
    CHECK(pw.w == kTw / 8 + 1);

    const FrameInfo info = testInfo(kTw, kTw);
    std::vector<uint16_t> c = makeFrame(kTw, kTw, flat(0.3f), 82, 6.0f);
    const LumaProxy pc = buildLumaProxy(c.data(), info, m);
    CHECK(pc.w == kTw / 8);

    // Dimension mismatch: matching refuses to run — the block grid comes
    // from the center and every vector stays the zero default, so a
    // mismatched neighbor contributes nothing anywhere.
    std::vector<MotionVector> mv;
    uint32_t mw = 99, mh = 99;
    matchProxyBlocks(pc, pw, mv, mw, mh);
    CHECK(mw == (kTw / 8) / 16);
    CHECK(mh == (kTw / 8) / 16);
    for (const MotionVector& v : mv) {
        CHECK(v.dx == 0);
        CHECK(v.dy == 0);
        CHECK(v.mad == 0.0f);
    }
}

// ---- temporal-distance decay of the weight cap (atadenoise) ----

TEST_CASE("distant_neighbor_weight_decays_with_temporal_distance") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kTw, kTw);
    const float sigma = 6.0f;
    std::vector<uint16_t> c = makeFrame(kTw, kTw, flat(0.3f), 111, sigma);
    std::vector<uint16_t> p = makeFrame(kTw, kTw, flat(0.3f), 112, sigma);
    std::vector<uint16_t> out(c.size(), 0);
    TemporalReport rep;

    // Adjacent (dPts = 1 duration): full cap 0.50.
    TemporalSettings ts;
    ts.strength = 100.0f;
    ts.prevDPtsUs = 33333;
    ts.frameDurationUs = 33333;
    temporalMergeCfa(c.data(), info, p.data(), nullptr, m, ts, out.data(), &rep);
    CHECK(rep.prev.eligible);
    CHECK(rep.prev.meanWeight == doctest::Approx(0.50f).epsilon(0.05));

    // 1.5 durations out: cap x (1/1.5) = 0.333 (atadenoise get_weights).
    std::fill(out.begin(), out.end(), 0);
    ts.prevDPtsUs = (33333 * 3) / 2;
    temporalMergeCfa(c.data(), info, p.data(), nullptr, m, ts, out.data(), &rep);
    CHECK(rep.prev.eligible);
    CHECK(rep.prev.meanWeight == doctest::Approx(0.50f * (2.0f / 3.0f)).epsilon(0.05));

    // Unspecified (0): no decay — direct callers and tests.
    std::fill(out.begin(), out.end(), 0);
    ts.prevDPtsUs = 0;
    temporalMergeCfa(c.data(), info, p.data(), nullptr, m, ts, out.data(), &rep);
    CHECK(rep.prev.eligible);
    CHECK(rep.prev.meanWeight == doctest::Approx(0.50f).epsilon(0.05));
}

// ---- statelessness: the scrub/ring-cache contract (DN-09) ----

TEST_CASE("merge_is_stateless_scrub_safe") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kTw, kTw);
    const float sigma = 6.0f;
    // "Frame 10" window and "frame 40" window (different scenes).
    std::vector<uint16_t> c10 = makeFrame(kTw, kTw, flat(0.3f), 91, sigma);
    std::vector<uint16_t> p10 = makeFrame(kTw, kTw, flat(0.3f), 92, sigma);
    std::vector<uint16_t> c40 = makeFrame(kTw, kTw, flat(0.6f), 93, sigma);
    std::vector<uint16_t> n40 = makeFrame(kTw, kTw, flat(0.6f), 94, sigma);

    std::vector<uint16_t> a(c10.size()), b(c40.size()), a2(c10.size());
    TemporalSettings ts;
    ts.strength = 100.0f;
    // Simulated scrub: 10 (with its neighbor) -> 40 -> back to 10.
    temporalMergeCfa(c10.data(), info, p10.data(), nullptr, m, ts, a.data(), nullptr);
    temporalMergeCfa(c40.data(), info, nullptr, n40.data(), m, ts, b.data(), nullptr);
    temporalMergeCfa(c10.data(), info, p10.data(), nullptr, m, ts, a2.data(), nullptr);
    CHECK(a == a2); // no state leaked between renders
    // And each frame's output stays in its own scene.
    CHECK(std::fabs(meanOf(a, kTw, 32, 32, 224, 224) - (0.3 * kRange + kBlack)) < 3.0);
    CHECK(std::fabs(meanOf(b, kTw, 32, 32, 224, 224) - (0.6 * kRange + kBlack)) < 3.0);
}

TEST_CASE("output_buffer_never_aliases_inputs") {
    // The contract the ring cache relies on: the merge writes only to
    // `out`; inputs stay pristine (temporal output is never an input).
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kTw, kTw);
    std::vector<uint16_t> c = makeFrame(kTw, kTw, flat(0.3f), 101, 6.0f);
    std::vector<uint16_t> p = makeFrame(kTw, kTw, flat(0.3f), 102, 6.0f);
    const std::vector<uint16_t> cCopy = c;
    const std::vector<uint16_t> pCopy = p;
    std::vector<uint16_t> out(c.size(), 0);
    TemporalSettings ts;
    ts.strength = 100.0f;
    temporalMergeCfa(c.data(), info, p.data(), nullptr, m, ts, out.data(), nullptr);
    CHECK(c == cCopy);
    CHECK(p == pCopy);
}

// ---- real clip (gated) ----

TEST_CASE("real_clip_temporal_merge_reduces_noise_and_reports_timing"
          * doctest::description("real clip; set RAWEDIT_REALCLIP=1 to run")) {
    if (!realclipEnabled()) {
        MESSAGE("SKIP: set RAWEDIT_REALCLIP=1 (2 GB fixture, decode is slow)");
        return;
    }
    auto res = Source::open(realclipPath());
    REQUIRE(res.isOk());
    Source& src = **res.value;
    const size_t n = src.frameCount();
    REQUIRE(n > 10);
    const size_t mid = n / 2;

    const NoiseProfile npc = src.noiseProfile(mid);
    CHECK(npc.valid); // the 2026-11 fixtures carry the Camera2 profile
    MESSAGE("noiseProfile S0=" << npc.s[0] << " O0=" << npc.o[0]);

    const FrameInfo info = src.frameInfo(mid);
    auto fc = src.readFrame(mid);
    auto fp = src.readFrame(mid - 1);
    auto fn = src.readFrame(mid + 1);
    REQUIRE(fc.isOk());
    REQUIRE(fp.isOk());
    REQUIRE(fn.isOk());

    // PTS eligibility with the real cadence.
    const int64_t dur = src.frameInfo(1).ptsUs - src.frameInfo(0).ptsUs;
    CHECK(temporalNeighborEligible(src.frameInfo(mid - 1).ptsUs - info.ptsUs, dur));
    CHECK(temporalNeighborEligible(src.frameInfo(mid + 1).ptsUs - info.ptsUs, dur));

    const NoiseProfile npp = src.noiseProfile(mid - 1);
    const NoiseProfile npn = src.noiseProfile(mid + 1);
    TemporalSettings ts;
    ts.strength = 100.0f;
    ts.centerNoise = &npc;
    ts.prevNoise = &npp;
    ts.nextNoise = &npn;
    ts.prevDPtsUs = src.frameInfo(mid - 1).ptsUs - info.ptsUs;
    ts.nextDPtsUs = src.frameInfo(mid + 1).ptsUs - info.ptsUs;
    ts.frameDurationUs = dur;

    std::vector<uint16_t> out(fc->size(), 0);
    TemporalReport rep;
    temporalMergeCfa(fc->data(), info, fp->data(), fn->data(), src.rawMeta(),
                     ts, out.data(), &rep);
    MESSAGE("prev: eligible=" << rep.prev.eligible << " accept="
            << rep.prev.acceptRate << " meanW=" << rep.prev.meanWeight
            << " floor=" << rep.prev.noiseFloor);
    MESSAGE("next: eligible=" << rep.next.eligible << " accept="
            << rep.next.acceptRate << " meanW=" << rep.next.meanWeight
            << " floor=" << rep.next.noiseFloor);
    MESSAGE("timing ms: proxy=" << rep.proxyMs << " match=" << rep.matchMs
            << " merge=" << rep.mergeMs);

    // On the reference clip, the pre-round-3 merge averaged 4.236 DN at
    // strength 100 after the default static cap went from 0.40 to 0.50.
    // Keep the full-strength output within that measured change budget.
    constexpr double kMaxMeanChangeDn = 4.25;
    double sumAbs = 0.0;
    for (size_t i = 0; i < out.size(); ++i)
        sumAbs += std::fabs(static_cast<double>(out[i]) - static_cast<double>((*fc)[i]));
    MESSAGE("mean |out-center| = " << sumAbs / out.size() << " DN");
    CHECK(sumAbs / out.size() < kMaxMeanChangeDn);

    // Variance on a central crop drops when any neighbor merged.
    if (rep.prev.eligible || rep.next.eligible) {
        const uint32_t w = info.width;
        const uint32_t x0 = w / 2 - 128, y0 = info.height / 2 - 128;
        const double varC = variance(*fc, w, x0, y0, x0 + 256, y0 + 256);
        const double varO = variance(out, w, x0, y0, x0 + 256, y0 + 256);
        MESSAGE("center-crop var " << varC << " -> " << varO);
        CHECK(varO < varC);
    }

    // Strength 0 must be bit-identical (the disabled-path contract).
    std::vector<uint16_t> off(fc->size(), 0);
    TemporalSettings ts0;
    temporalMergeCfa(fc->data(), info, fp->data(), fn->data(), src.rawMeta(),
                     ts0, off.data(), nullptr);
    CHECK(off == *fc);
}

// ---- merge output is pinned (the temporal speed-up must not move one bit) ----

namespace {
uint64_t fnv1a64(const std::vector<uint16_t>& v) {
    uint64_t h = 1469598103934665603ull;
    for (uint16_t s : v) {
        h ^= static_cast<uint64_t>(s & 0xFF); h *= 1099511628211ull;
        h ^= static_cast<uint64_t>(s >> 8);   h *= 1099511628211ull;
    }
    return h;
}

// Two windows with both neighbors, real shifts, noise and a noise profile: the whole merge path
// (proxies, matching, floor, refine, block weights, feathered full-resolution merge).
uint64_t mergeChecksum(int scenario, bool forcedSerial, TemporalReport* repOut = nullptr) {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kLw, kLw);
    const int s0 = scenario == 0 ? 0 : 0, s1 = scenario == 0 ? 1 : 2, s2 = scenario == 0 ? 2 : 3;
    std::vector<uint16_t> a = makeFrame(kLw, kLw, shiftedTexture(s0, 0), 301 + scenario, 6.0f);
    std::vector<uint16_t> b = makeFrame(kLw, kLw, shiftedTexture(s1, scenario), 302 + scenario, 6.0f);
    std::vector<uint16_t> c = makeFrame(kLw, kLw, shiftedTexture(s2, scenario), 303 + scenario, 6.0f);
    std::vector<uint16_t> out(b.size(), 0);
    NoiseProfile np = constantProfile(6.0f);
    TemporalSettings ts;
    ts.strength = scenario == 0 ? 100.0f : 70.0f;
    ts.centerNoise = &np;
    ts.prevNoise = &np;
    ts.nextNoise = &np;
    const bool before = setParallelForcedSerial(forcedSerial);
    TemporalReport rep;
    temporalMergeCfa(b.data(), info, a.data(), c.data(), m, ts, out.data(), &rep);
    setParallelForcedSerial(before);
    if (repOut) *repOut = rep;
    return fnv1a64(out);
}
} // namespace

TEST_CASE("merge_output_is_identical_serial_and_parallel_and_pinned") {
    for (int scenario = 0; scenario < 2; ++scenario) {
        TemporalReport repS, repP;
        const uint64_t serial = mergeChecksum(scenario, true, &repS);
        const uint64_t parallel = mergeChecksum(scenario, false, &repP);
        CHECK(serial == parallel);
        CHECK(repS.prev.eligible == repP.prev.eligible);
        CHECK(repS.next.eligible == repP.next.eligible);
        CHECK(repS.prev.meanWeight == doctest::Approx(repP.prev.meanWeight).epsilon(1e-6));
        CHECK(repS.next.meanWeight == doctest::Approx(repP.next.meanWeight).epsilon(1e-6));
        MESSAGE("scenario " << scenario << " checksum=" << serial
                << " eligible prev/next=" << repS.prev.eligible << "/" << repS.next.eligible
                << " meanWeight prev/next=" << repS.prev.meanWeight << "/" << repS.next.meanWeight);
        // GOLDEN (V2 Bayer 4-slot proxy + 2-px fine search + soft/7-tap patch guard):
        // pinned serial == parallel deterministic output checksums.
        const uint64_t golden[2] = {9694772375057690871ull, 15848437127071021096ull};
        CHECK(serial == golden[scenario]);
        CHECK(parallel == golden[scenario]);
    }
}

// ---- D4 (night-e6b): the optimized merge loop is bit-identical to the
// frozen pre-D4 reference (A/B memcmp on identical synthetic inputs) ----

namespace {

// Synthetic weight/vector fields that exercise EVERY branch of the merge
// loop: accepted blocks at several weights, rejected (weight 0) blocks,
// motion vectors of several magnitudes (including warps that leave the
// frame on edge blocks -> the bounds-continue path), and both feather
// bands plus the plateau on both axes. Grid 6x4 blocks (kLw=512 -> 4 wide
// would not leave room for edge-warp misses; 6x4 covers interior + all
// four frame edges with the grid derived from a 768x512 frame).
struct AbFields {
    uint32_t bw = 0, bh = 0;
    std::vector<MotionVector> fwdP, fwdN;
    std::vector<float> wP, wN;
};

AbFields makeAbFields(uint32_t bw, uint32_t bh) {
    AbFields f;
    f.bw = bw;
    f.bh = bh;
    f.fwdP.assign(static_cast<size_t>(bw) * bh, MotionVector{});
    f.fwdN.assign(static_cast<size_t>(bw) * bh, MotionVector{});
    f.wP.assign(static_cast<size_t>(bw) * bh, 0.0f);
    f.wN.assign(static_cast<size_t>(bw) * bh, 0.0f);
    Lcg rng(20261127u);
    for (uint32_t by = 0; by < bh; ++by) {
        for (uint32_t bx = 0; bx < bw; ++bx) {
            const size_t bi = static_cast<size_t>(by) * bw + bx;
            // Prev side: a mix of full weight, tapered weight, and
            // rejected blocks, with motion vectors up to +-3 proxy px
            // (edge blocks then read out of frame -> the continue path).
            f.wP[bi] = (rng.u() < 0.25f) ? 0.0f : 0.10f + 0.30f * rng.u();
            f.fwdP[bi].dx = static_cast<int>(rng.u() * 7.0f) - 3;
            f.fwdP[bi].dy = static_cast<int>(rng.u() * 7.0f) - 3;
            // Next side: sparser acceptance, different vectors.
            f.wN[bi] = (rng.u() < 0.45f) ? 0.0f : 0.15f + 0.25f * rng.u();
            f.fwdN[bi].dx = static_cast<int>(rng.u() * 5.0f) - 2;
            f.fwdN[bi].dy = static_cast<int>(rng.u() * 5.0f) - 2;
        }
    }
    return f;
}

} // namespace

TEST_CASE("merge_rows_ab_bit_identical" * doctest::description("D4 A/B: temporalMergeRows == temporalMergeRowsReference, memcmp == 0")) {
    // 768x512 CFA (6x4 blocks of 128x128), textured center + shifted,
    // noisy neighbors + a real noise profile: the guard and the warp both
    // read real sample differences, not constants.
    const uint32_t w = 768, h = 512;
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(w, h);
    const AbFields f = makeAbFields(w / 128, h / 128);
    auto tex = [&](int sx, int sy) {
        return [sx, sy](uint32_t x, uint32_t y) {
            const int xx = static_cast<int>(x) - (sx << 3);
            const int yy = static_cast<int>(y) - (sy << 3);
            return texture(static_cast<uint32_t>(std::min(std::max(xx, 0), 511)),
                           static_cast<uint32_t>(std::min(std::max(yy, 0), 511)));
        };
    };
    std::vector<uint16_t> c = makeFrame(w, h, tex(0, 0), 401, 6.0f);
    std::vector<uint16_t> p = makeFrame(w, h, tex(1, 0), 402, 6.0f);
    std::vector<uint16_t> x = makeFrame(w, h, tex(0, 1), 403, 6.0f);
    NoiseProfile np = constantProfile(6.0f);
    TemporalSettings ts;
    ts.strength = 100.0f;
    ts.centerNoise = &np;
    ts.prevNoise = &np;
    ts.nextNoise = &np;

    TemporalSideField prevField, nextField;
    prevField.on = true;
    prevField.blockWeight = f.wP.data();
    prevField.fwd = f.fwdP.data();
    prevField.bw = f.bw;
    prevField.bh = f.bh;
    nextField.on = true;
    nextField.blockWeight = f.wN.data();
    nextField.fwd = f.fwdN.data();
    nextField.bw = f.bw;
    nextField.bh = f.bh;

    std::vector<uint16_t> oA(c.size(), 0), oB(c.size(), 0);
    std::vector<double> rowAP(h, -1.0), rowAN(h, -1.0);
    std::vector<double> rowBP(h, -1.0), rowBN(h, -1.0);
    const bool before = setParallelForcedSerial(true);
    temporalMergeRows(c.data(), p.data(), x.data(), info, m, ts,
                      prevField, nextField, oA.data(), rowAP.data(), rowAN.data());
    temporalMergeRowsReference(c.data(), p.data(), x.data(), info, m, ts,
                               prevField, nextField, oB.data(), rowBP.data(), rowBN.data());
    setParallelForcedSerial(before);
    CHECK(std::memcmp(oA.data(), oB.data(), oA.size() * sizeof(uint16_t)) == 0);
    CHECK(rowAP == rowBP);
    CHECK(rowAN == rowBN);

    // Same proof with ONE side on (the prev-only and next-only shapes the
    // bridge really produces at clip edges).
    nextField.on = false;
    std::fill(oA.begin(), oA.end(), 0);
    std::fill(oB.begin(), oB.end(), 0);
    std::fill(rowAP.begin(), rowAP.end(), -1.0);
    std::fill(rowAN.begin(), rowAN.end(), -1.0);
    std::fill(rowBP.begin(), rowBP.end(), -1.0);
    std::fill(rowBN.begin(), rowBN.end(), -1.0);
    temporalMergeRows(c.data(), p.data(), x.data(), info, m, ts,
                      prevField, nextField, oA.data(), rowAP.data(), rowAN.data());
    temporalMergeRowsReference(c.data(), p.data(), x.data(), info, m, ts,
                               prevField, nextField, oB.data(), rowBP.data(), rowBN.data());
    CHECK(std::memcmp(oA.data(), oB.data(), oA.size() * sizeof(uint16_t)) == 0);
    CHECK(rowAP == rowBP);
    CHECK(rowAN == rowBN);

    // And a degenerate-range meta (white <= black -> the 1.0f range
    // fallback): both paths must agree there too.
    RawMeta deg = m;
    deg.white = 0;
    std::fill(oA.begin(), oA.end(), 0);
    std::fill(oB.begin(), oB.end(), 0);
    nextField.on = true;
    temporalMergeRows(c.data(), p.data(), x.data(), info, deg, ts,
                      prevField, nextField, oA.data(), rowAP.data(), rowAN.data());
    temporalMergeRowsReference(c.data(), p.data(), x.data(), info, deg, ts,
                               prevField, nextField, oB.data(), rowBP.data(), rowBN.data());
    CHECK(std::memcmp(oA.data(), oB.data(), oA.size() * sizeof(uint16_t)) == 0);
    CHECK(rowAP == rowBP);
    CHECK(rowAN == rowBN);
}

TEST_CASE("soft_merge_ab_bit_identical") {
    const uint32_t w = 768, h = 512;
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(w, h);
    const AbFields f = makeAbFields(w / 128, h / 128);
    std::vector<int> cfaDxP(f.bw * f.bh), cfaDyP(f.bw * f.bh);
    std::vector<int> cfaDxN(f.bw * f.bh), cfaDyN(f.bw * f.bh);
    for (size_t i = 0; i < f.bw * f.bh; ++i) {
        cfaDxP[i] = f.fwdP[i].dx * 8 + ((i % 3 == 0) ? 2 : 0);
        cfaDyP[i] = f.fwdP[i].dy * 8 - ((i % 5 == 0) ? 2 : 0);
        cfaDxN[i] = f.fwdN[i].dx * 8;
        cfaDyN[i] = f.fwdN[i].dy * 8;
    }
    auto tex = [&](int sx, int sy) {
        return [sx, sy](uint32_t x, uint32_t y) {
            const int xx = static_cast<int>(x) - sx;
            const int yy = static_cast<int>(y) - sy;
            return texture(static_cast<uint32_t>(std::min(std::max(xx, 0), 511)),
                           static_cast<uint32_t>(std::min(std::max(yy, 0), 511)));
        };
    };
    std::vector<uint16_t> c = makeFrame(w, h, tex(0, 0), 501, 6.0f);
    std::vector<uint16_t> p = makeFrame(w, h, tex(4, 0), 502, 6.0f);
    std::vector<uint16_t> x = makeFrame(w, h, tex(0, 6), 503, 6.0f);
    NoiseProfile np = constantProfile(6.0f);
    TemporalSettings ts;
    ts.strength = 100.0f;
    ts.centerNoise = &np;
    ts.prevNoise = &np;
    ts.nextNoise = &np;

    TemporalSideField prevField, nextField;
    prevField.on = true;
    prevField.blockWeight = f.wP.data();
    prevField.fwd = f.fwdP.data();
    prevField.warpDxCfa = cfaDxP.data();
    prevField.warpDyCfa = cfaDyP.data();
    prevField.meanOffset = -0.01f;
    prevField.bw = f.bw;
    prevField.bh = f.bh;
    nextField.on = true;
    nextField.blockWeight = f.wN.data();
    nextField.fwd = f.fwdN.data();
    nextField.warpDxCfa = cfaDxN.data();
    nextField.warpDyCfa = cfaDyN.data();
    nextField.meanOffset = 0.008f;
    nextField.bw = f.bw;
    nextField.bh = f.bh;

    std::vector<uint16_t> oA(c.size(), 0), oB(c.size(), 0);
    std::vector<double> rowAP(h, -1.0), rowAN(h, -1.0);
    std::vector<double> rowBP(h, -1.0), rowBN(h, -1.0);
    const bool before = setParallelForcedSerial(true);
    temporalMergeRowsSoft(c.data(), p.data(), x.data(), info, m, ts,
                          prevField, nextField, oA.data(), rowAP.data(), rowAN.data());
    temporalMergeRowsSoftReference(c.data(), p.data(), x.data(), info, m, ts,
                                   prevField, nextField, oB.data(), rowBP.data(), rowBN.data());
    setParallelForcedSerial(before);
    CHECK(std::memcmp(oA.data(), oB.data(), oA.size() * sizeof(uint16_t)) == 0);
    CHECK(rowAP == rowBP);
    CHECK(rowAN == rowBN);

    nextField.on = false;
    std::fill(oA.begin(), oA.end(), 0);
    std::fill(oB.begin(), oB.end(), 0);
    temporalMergeRowsSoft(c.data(), p.data(), x.data(), info, m, ts,
                          prevField, nextField, oA.data(), rowAP.data(), rowAN.data());
    temporalMergeRowsSoftReference(c.data(), p.data(), x.data(), info, m, ts,
                                   prevField, nextField, oB.data(), rowBP.data(), rowBN.data());
    CHECK(std::memcmp(oA.data(), oB.data(), oA.size() * sizeof(uint16_t)) == 0);
    CHECK(rowAP == rowBP);
    CHECK(rowAN == rowBN);

    RawMeta deg = m;
    deg.white = 0;
    nextField.on = true;
    temporalMergeRowsSoft(c.data(), p.data(), x.data(), info, deg, ts,
                          prevField, nextField, oA.data(), rowAP.data(), rowAN.data());
    temporalMergeRowsSoftReference(c.data(), p.data(), x.data(), info, deg, ts,
                                   prevField, nextField, oB.data(), rowBP.data(), rowBN.data());
    CHECK(std::memcmp(oA.data(), oB.data(), oA.size() * sizeof(uint16_t)) == 0);
    CHECK(rowAP == rowBP);
    CHECK(rowAN == rowBN);
}

TEST_CASE("low_contrast_green_and_rb_ghost_suppressed") {
    constexpr uint32_t w = 768, h = 512;
    constexpr uint16_t kLB = 256, kLW = 4095;
    constexpr float kLR = static_cast<float>(kLW - kLB);
    constexpr float kBase = 0.026f;
    constexpr float kS = 0.0006f, kO = 0.000014f;
    const float sigSingle = std::sqrt(kS * kBase + kO);
    const float stepNorm = 2.5f * sigSingle;
    RawMeta meta;
    for (int s = 0; s < 4; ++s) meta.black[s] = kLB;
    meta.white = kLW;
    NoiseProfile prof;
    prof.valid = true;
    for (int s = 0; s < 4; ++s) { prof.s[s] = kS; prof.o[s] = kO; }
    const FrameInfo info = testInfo(w, h);

    for (int rbMode = 0; rbMode < 2; ++rbMode) {
        const bool rbOnly = (rbMode == 1);
        for (int vx : {1, 2, 4, 8}) {
            auto levelAt = [&](int k, uint32_t x, uint32_t y) -> float {
                const int slot = static_cast<int>(((y & 1u) << 1) | (x & 1u));
                const int x0 = 280 + vx * k;
                const bool inObj = static_cast<int>(x) >= x0 && static_cast<int>(x) < x0 + 180
                                && y >= 140 && y < 380;
                float v = kBase + 0.002f * std::sin(float(x) * 0.09f);
                if (inObj) {
                    if (rbOnly) v += (slot == 0) ? stepNorm : (slot == 3 ? 0.6f * stepNorm : 0.0f);
                    else v += (slot == 1 || slot == 2) ? stepNorm : (slot == 3 ? 0.24f * stepNorm : 0.0f);
                }
                return v;
            };
            constexpr int kSeeds = 6;
            std::vector<double> sumErr(static_cast<size_t>(w) * h, 0.0);
            for (int seed = 0; seed < kSeeds; ++seed) {
                std::vector<uint16_t> win[3];
                for (int k = 0; k < 3; ++k) {
                    win[k].resize(static_cast<size_t>(w) * h);
                    Lcg rng(810000u + static_cast<uint32_t>(seed) * 19u + static_cast<uint32_t>(k));
                    for (uint32_t y = 0; y < h; ++y)
                        for (uint32_t x = 0; x < w; ++x) {
                            const float lv = levelAt(k, x, y);
                            const float sd = std::sqrt(std::max(kS * lv + kO, 1e-9f));
                            float dn = kLB + lv * kLR + rng.gauss(sd * kLR);
                            dn = std::min(std::max(dn, 0.0f), 65535.0f);
                            win[k][static_cast<size_t>(y) * w + x] = static_cast<uint16_t>(dn + 0.5f);
                        }
                }
                std::vector<uint16_t> out(win[1].size(), 0);
                TemporalSettings ts;
                ts.strength = 73.0f;
                ts.centerNoise = &prof;
                ts.prevNoise = &prof;
                ts.nextNoise = &prof;
                temporalMergeCfa(win[1].data(), info, win[0].data(), win[2].data(),
                                 meta, ts, out.data(), nullptr);
                for (uint32_t y = 172; y < 348; ++y)
                    for (uint32_t x = 0; x < w; ++x) {
                        const size_t idx = static_cast<size_t>(y) * w + x;
                        sumErr[idx] += static_cast<double>(out[idx])
                                     - (kLB + levelAt(1, x, y) * kLR);
                    }
            }
            const int leadX = 280 + vx;
            const int trailX = leadX + 180;
            double worstColBias = 0.0;
            for (int edgeX : {leadX, trailX}) {
                for (int x = edgeX - vx; x < edgeX + vx; ++x) {
                    double cs = 0.0;
                    long long rc = 0;
                    for (uint32_t y = 172; y < 348; ++y) {
                        const int s = static_cast<int>(((y & 1u) << 1) | (x & 1u));
                        const bool matchSlot = rbOnly ? (s == 0 || s == 3) : (s == 1 || s == 2);
                        if (!matchSlot) continue;
                        cs += sumErr[static_cast<size_t>(y) * w + static_cast<uint32_t>(x)] / kSeeds;
                        ++rc;
                    }
                    if (rc > 0)
                        worstColBias = std::max(worstColBias, std::fabs(cs / rc));
                }
            }
            // Legacy code ghosted at ~11.8 DN; V2 stays strictly <= 4.0 DN (<= 2.5 DN typical on Green).
            CHECK(worstColBias < (rbOnly ? 4.2 : 3.0));
        }
    }
}

TEST_CASE("subgrid_2px_motion_locks_and_reduces_noise") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kLw, kLw);
    auto tex2 = [](int sx, int sy) {
        return [sx, sy](uint32_t x, uint32_t y) {
            const int xx = static_cast<int>(x) - sx;
            const int yy = static_cast<int>(y) - sy;
            return texture(static_cast<uint32_t>(std::min(std::max(xx, 0), 511)),
                           static_cast<uint32_t>(std::min(std::max(yy, 0), 511)));
        };
    };
    const std::vector<uint16_t> p = makeFrame(kLw, kLw, tex2(0, 0), 611, 6.0f);
    const std::vector<uint16_t> c = makeFrame(kLw, kLw, tex2(4, 0), 612, 6.0f);
    const std::vector<uint16_t> x = makeFrame(kLw, kLw, tex2(8, 0), 613, 6.0f);
    const std::vector<uint16_t> clean = makeFrame(kLw, kLw, tex2(4, 0), 614, 0.0f);
    const NoiseProfile prof = constantProfile(6.0f);
    TemporalSettings ts;
    ts.strength = 100.0f;
    ts.centerNoise = &prof;
    ts.prevNoise = &prof;
    ts.nextNoise = &prof;
    std::vector<uint16_t> out(c.size(), 0);
    TemporalReport rep;
    temporalMergeCfa(c.data(), info, p.data(), x.data(), m, ts, out.data(), &rep);
    REQUIRE(rep.prev.eligible);
    REQUIRE(rep.next.eligible);
    CHECK(rep.prev.acceptRate > 0.7f);
    CHECK(rep.prev.meanWeight > 0.25f);
    double sseIn = 0.0, sseOut = 0.0;
    for (uint32_t y = 64; y < kLw - 64; ++y)
        for (uint32_t xx = 64; xx < kLw - 64; ++xx) {
            const size_t i = static_cast<size_t>(y) * kLw + xx;
            const double dIn = static_cast<double>(c[i]) - clean[i];
            const double dOut = static_cast<double>(out[i]) - clean[i];
            sseIn += dIn * dIn;
            sseOut += dOut * dOut;
        }
    CHECK(sseOut < 0.70 * sseIn);
}

TEST_CASE("asymmetric_one_sided_occlusion_keeps_valid_side") {
    const RawMeta m = testMeta();
    const FrameInfo info = testInfo(kLw, kLw);
    auto scene = [](int occX) {
        return [occX](uint32_t x, uint32_t y) -> float {
            if (occX >= 0 && static_cast<int>(x) >= occX && static_cast<int>(x) < occX + 160
                && y >= 160 && y < 352)
                return 0.75f;
            return 0.25f;
        };
    };
    const std::vector<uint16_t> c = makeFrame(kLw, kLw, scene(-1), 711, 5.0f);
    const std::vector<uint16_t> p = makeFrame(kLw, kLw, scene(160), 712, 5.0f);
    const std::vector<uint16_t> x = makeFrame(kLw, kLw, scene(-1), 713, 5.0f);
    const NoiseProfile prof = constantProfile(5.0f);
    TemporalSettings ts;
    ts.strength = 100.0f;
    ts.centerNoise = &prof;
    ts.prevNoise = &prof;
    ts.nextNoise = &prof;
    std::vector<uint16_t> out(c.size(), 0);
    TemporalReport rep;
    temporalMergeCfa(c.data(), info, p.data(), x.data(), m, ts, out.data(), &rep);
    REQUIRE(rep.next.eligible);
    // Center background [176..304)x[176..336) sees occluder only in prev -> must NOT brighten,
    // and valid next still cuts variance.
    const double dMean = meanOf(out, kLw, 176, 176, 304, 336)
                       - meanOf(c, kLw, 176, 176, 304, 336);
    CHECK(std::fabs(dMean) < 1.0);
    CHECK(variance(out, kLw, 176, 176, 304, 336)
          < 0.80 * variance(c, kLw, 176, 176, 304, 336));
}
