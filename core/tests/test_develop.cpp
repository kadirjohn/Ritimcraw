// CPU develop reference tests (Task 2). All fixtures are synthetic CFA
// buffers built here — no real clip needed.
//
// Pattern semantics: every 2x2 cell of the CFA holds (r, g, g, b) in
// cell-slot order regardless of arrangement; the arrangement decides where
// those values sit spatially.

#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include "doctest.h"

#include <rawedit/Develop.h>
#include <rawedit/Parallel.h>
#include <rawedit/Source.h>

#include <cmath>
#include <cstdio>
#include <cstring>
#include <vector>

using namespace rawedit;

namespace {

// Builds a w*h uint16 CFA encoding a flat linear patch of the given value
// per channel (r, g, b). Values are pre-level raw counts: v is mapped into
// [black, white] for each channel so that after normalization the channel
// reads `v`. black=64, white=1023 (the Xiaomi 15 Ultra container values).
struct Synthetic {
    std::vector<uint16_t> cfa;
    FrameInfo info;
    RawMeta meta;
};

Synthetic syntheticFlat(CfaPattern pattern, float lr, float lg, float lb,
                       uint32_t w = 8, uint32_t h = 8) {
    Synthetic s;
    s.info.width = w;
    s.info.height = h;
    s.info.bitDepth = 16;
    s.info.cfa = pattern;
    s.info.activeArea = Rect{0, 0, static_cast<int>(w), static_cast<int>(h)};

    s.meta.black[0] = 64; s.meta.black[1] = 64;
    s.meta.black[2] = 64; s.meta.black[3] = 64;
    s.meta.white = 1023;
    s.meta.wbGains[0] = 1.0f; s.meta.wbGains[1] = 1.0f; s.meta.wbGains[2] = 1.0f;
    s.meta.colorMatrix[0] = 1; s.meta.colorMatrix[4] = 1; s.meta.colorMatrix[8] = 1;

    const float lin[3] = {lr, lg, lb};
    const uint16_t vals[3] = {
        static_cast<uint16_t>(64 + lr * (1023 - 64)),
        static_cast<uint16_t>(64 + lg * (1023 - 64)),
        static_cast<uint16_t>(64 + lb * (1023 - 64)),
    };

    s.cfa.assign(static_cast<size_t>(w) * h, 0);
    for (uint32_t y = 0; y < h; ++y) {
        for (uint32_t x = 0; x < w; ++x) {
            // Site color at (x, y) for this arrangement.
            int site;
            switch (pattern) {
                case CfaPattern::RGGB: site = (y % 2 == 0) ? (x % 2 == 0 ? 0 : 1) : (x % 2 == 0 ? 1 : 2); break;
                case CfaPattern::GRBG: site = (y % 2 == 0) ? (x % 2 == 0 ? 1 : 0) : (x % 2 == 0 ? 2 : 1); break;
                case CfaPattern::GBRG: site = (y % 2 == 0) ? (x % 2 == 0 ? 1 : 2) : (x % 2 == 0 ? 0 : 1); break;
                case CfaPattern::BGGR: site = (y % 2 == 0) ? (x % 2 == 0 ? 2 : 1) : (x % 2 == 0 ? 1 : 0); break;
                default: site = 0; break;
            }
            s.cfa[static_cast<size_t>(y) * w + x] = vals[site];
        }
    }
    return s;
}

// Mean of channel c over the center 2x2 region (avoids edge clamping effects).
float centerMean(const ImageF& img, int c) {
    const uint32_t x0 = img.w / 2 - 1, x1 = img.w / 2;
    const uint32_t y0 = img.h / 2 - 1, y1 = img.h / 2;
    float sum = 0;
    int n = 0;
    for (uint32_t y = y0; y <= y1; ++y)
        for (uint32_t x = x0; x <= x1; ++x) {
            sum += img.rgb[(static_cast<size_t>(y) * img.w + x) * 3 + c];
            ++n;
        }
    return sum / n;
}

// FNV-1a over the raw bytes of the whole rgb buffer. Locks the FULL output,
// not just the sampled pixels. Same machine runs the test, so byte order is
// irrelevant.
uint64_t fnv1a(const ImageF& img) {
    uint64_t h = 1469598103934665603ULL;
    const unsigned char* p = reinterpret_cast<const unsigned char*>(img.rgb.data());
    const size_t n = img.rgb.size() * sizeof(float);
    for (size_t i = 0; i < n; ++i) {
        h ^= p[i];
        h *= 1099511628211ULL;
    }
    return h;
}

// A Grade with every new tone/color/detail field EXPLICITLY neutral and every
// RAW toggle EXPLICITLY on (the old shapes would leave them at these defaults
// anyway; writing them out proves the defaults are the old behavior).
Grade neutralToneGrade() {
    Grade g;
    g.saturation = 0.0f;
    g.blackPoint = 0.0f;
    g.whitePoint = 0.0f;
    g.shadows = 0.0f;
    g.midtones = 0.0f;
    g.contrast = 0.0f;
    g.asShot = true;
    g.highlightReconstruction = true;
    g.keepVignetting = true;
    g.sharpness = 0.0f;
    g.detail = 0.0f;
    g.tonemap = 0;
    g.noiseReduction = 0.0f;
    g.chromaDenoise = 0.0f;
    // COL-13: the color package — six wheel offsets (0 = the wheel's
    // neutral center) and three split-tone scalars (hue -1 = off, balance
    // 0). Explicitly neutral so the golden fixtures keep proving the
    // defaults are the old behavior.
    g.wheelShadowX = 0.0f;
    g.wheelShadowY = 0.0f;
    g.wheelMidX = 0.0f;
    g.wheelMidY = 0.0f;
    g.wheelHighX = 0.0f;
    g.wheelHighY = 0.0f;
    g.splitShadowHue = -1.0f;
    g.splitHighlightHue = -1.0f;
    g.splitBalance = 0.0f;
    return g;
}

} // namespace

TEST_CASE("neutral_patch_has_no_cast_for_every_cfa") {
    for (auto p : {CfaPattern::RGGB, CfaPattern::GRBG, CfaPattern::GBRG, CfaPattern::BGGR}) {
        auto s = syntheticFlat(p, 0.18f, 0.18f, 0.18f);
        auto img = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
        CAPTURE(static_cast<int>(p));
        auto r = centerMean(img, 0), g = centerMean(img, 1), b = centerMean(img, 2);
        CHECK(std::abs(r - g) < 0.005f);
        CHECK(std::abs(b - g) < 0.005f);
    }
}

TEST_CASE("black_and_white_levels_map_to_0_and_1") {
    auto s = syntheticFlat(CfaPattern::RGGB, 0.0f, 0.0f, 0.0f);
    auto img = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    auto r = centerMean(img, 0);
    CHECK(std::abs(r - 0.0f) < 1e-4f);

    auto sw = syntheticFlat(CfaPattern::RGGB, 1.0f, 1.0f, 1.0f);
    auto img2 = developCpu(sw.cfa.data(), sw.info, sw.meta, Grade{});
    auto r2 = centerMean(img2, 0);
    // Stage 3 (highlight reconstruction) clips to the lowest clipped channel,
    // which for a uniform fully-clipped patch is 1.0 * min gain = 1.0.
    CHECK(std::abs(r2 - 1.0f) < 1e-3f);
}

TEST_CASE("lens_shading_flattens_vignetted_flat_field") {
    // Build a flat field whose CFA values carry a radial vignette, and a
    // matching shading map (gain = 1 / vignette) that must flatten it.
    const uint32_t w = 16, h = 16;
    Synthetic s;
    s.info.width = w; s.info.height = h; s.info.bitDepth = 16;
    s.info.cfa = CfaPattern::RGGB;
    s.info.activeArea = Rect{0, 0, int(w), int(h)};
    s.meta.black[0] = s.meta.black[1] = s.meta.black[2] = s.meta.black[3] = 0;
    s.meta.white = 1000;
    s.meta.wbGains[0] = s.meta.wbGains[1] = s.meta.wbGains[2] = 1.0f;
    s.meta.colorMatrix[0] = 1; s.meta.colorMatrix[4] = 1; s.meta.colorMatrix[8] = 1;

    auto vignette = [&](float u, float v) {
        const float dx = u - 0.5f, dy = v - 0.5f;
        const float rr = dx * dx + dy * dy; // 0 center, 0.5 corner
        return 1.0f - 0.4f * rr / 0.5f;     // 1.0 center, 0.6 corner
    };

    // 17x13 shading map (the real clip's lensShadingMap dimensions), all four
    // planes identical: gain = 1 / vignette. A coarse 3x3 map cannot
    // bilinearly represent a quadratic vignette within 1%; 17x13 leaves the
    // corner/center ratio within ~0.05%.
    const uint32_t sw = 17, sh = 13;
    s.meta.shadingW = sw; s.meta.shadingH = sh;
    s.meta.lensShading.assign(4 * sw * sh, 0.0f);
    for (uint32_t y = 0; y < sh; ++y)
        for (uint32_t x = 0; x < sw; ++x) {
            const float u = sw > 1 ? float(x) / float(sw - 1) : 0.5f;
            const float v = sh > 1 ? float(y) / float(sh - 1) : 0.5f;
            const float g = 1.0f / vignette(u, v);
            for (int plane = 0; plane < 4; ++plane)
                s.meta.lensShading[plane * sw * sh + y * sw + x] = g;
        }

    // CFA: flat 0.5 field multiplied by the vignette.
    const float flat = 0.5f;
    s.cfa.assign(size_t(w) * h, 0);
    for (uint32_t y = 0; y < h; ++y)
        for (uint32_t x = 0; x < w; ++x) {
            const float u = float(x) / float(w - 1);
            const float v = float(y) / float(h - 1);
            const float val = flat * vignette(u, v) * s.meta.white;
            s.cfa[size_t(y) * w + x] = uint16_t(val + 0.5f);
        }

    auto img = developCpu(s.cfa.data(), s.info, s.meta, Grade{});

    // Green channel, corner vs center: within 1% after the gain map.
    const float center = img.rgb[(size_t(h / 2) * w + w / 2) * 3 + 1];
    const float corner = img.rgb[(size_t(1) * w + 1) * 3 + 1];
    CHECK(center > 0.4f);
    CHECK(corner > 0.4f);
    CHECK(std::abs(corner / center - 1.0f) < 0.01f);
}

namespace {
// An 8x8 RGGB patch with a realistic green-first clip (Formula X tests): wbGains 2.0 / 1.0 / 1.6, white 1000,
// the two green sites of every cell at white (clipped), red at `r` and blue at `bl` raw codes (unclipped, but
// above 1.0 after white balance: 1.4 / 1.28 for r = 700, bl = 800).
Synthetic greenClippedPatch(uint16_t r, uint16_t bl) {
    const uint32_t w = 8, h = 8;
    Synthetic s;
    s.info.width = w; s.info.height = h; s.info.bitDepth = 16;
    s.info.cfa = CfaPattern::RGGB;
    s.info.activeArea = Rect{0, 0, int(w), int(h)};
    s.meta.black[0] = s.meta.black[1] = s.meta.black[2] = s.meta.black[3] = 0;
    s.meta.white = 1000;
    s.meta.wbGains[0] = 2.0f; s.meta.wbGains[1] = 1.0f; s.meta.wbGains[2] = 1.6f;
    s.meta.asShotNeutral[0] = 0.5f; s.meta.asShotNeutral[1] = 1.0f; s.meta.asShotNeutral[2] = 0.625f;
    s.meta.colorMatrix[0] = 1; s.meta.colorMatrix[4] = 1; s.meta.colorMatrix[8] = 1;
    s.cfa.assign(size_t(w) * h, 0);
    for (uint32_t y = 0; y < h; ++y)
        for (uint32_t x = 0; x < w; ++x) {
            const bool rSite = (y % 2 == 0) && (x % 2 == 0);
            const bool bSite = (y % 2 == 1) && (x % 2 == 1);
            // A little texture on the unclipped channels (0..84 raw codes): a perfectly flat red/blue plane would
            // look like a saturation plateau to recoveryClipLevels' R/B detector, which real frames never do.
            const uint16_t jitter = static_cast<uint16_t>(((x / 2) + 3 * (y / 2)) % 8 * 12);
            s.cfa[size_t(y) * w + x] = rSite ? uint16_t(r + jitter) : (bSite ? uint16_t(bl + jitter) : 1000);
        }
    return s;
}
}  // namespace

TEST_CASE("clipped_highlights_stay_neutral") {
    // Green clips first (it has the smallest WB gain): G at white, red and blue still below white in raw
    // but ABOVE 1.0 after white balance (1.4 / 1.28). Without reconstruction that patch reads magenta (R and B
    // above G). Formula X (owner decision 2026-11-26): the ceiling is the lowest post-WB level among the
    // CLIPPED channels (green, 1.0), every site of the cell is capped to it, so r, g and b come out equal.
    // (Replaces the pre-X version of this test, which clipped RED with gains 1/1/1 and expected grey 0.6.)
    Synthetic s = greenClippedPatch(700, 800);
    auto img = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    auto r = centerMean(img, 0), g = centerMean(img, 1), b = centerMean(img, 2);
    CHECK(std::abs(r - g) < 0.01f);
    CHECK(std::abs(b - g) < 0.01f);
    CHECK(g > 0.9f);   // the patch stays bright (capped at the clipped level 1.0), not dark
}

TEST_CASE("clipped_red_only_light_stays_red") {
    // Formula X: a channel that is NOT clipped is never pulled below the clipped ceiling, and a light whose only
    // clipped channel is red keeps its colour (wbGains 1/1/1, red at white, green/blue 0.6): the ceiling is the
    // red clip level itself, nothing is capped.
    const uint32_t w = 8, h = 8;
    Synthetic s;
    s.info.width = w; s.info.height = h; s.info.bitDepth = 16;
    s.info.cfa = CfaPattern::RGGB;
    s.info.activeArea = Rect{0, 0, int(w), int(h)};
    s.meta.black[0] = s.meta.black[1] = s.meta.black[2] = s.meta.black[3] = 0;
    s.meta.white = 1000;
    s.meta.wbGains[0] = 1.0f; s.meta.wbGains[1] = 1.0f; s.meta.wbGains[2] = 1.0f;
    s.meta.colorMatrix[0] = 1; s.meta.colorMatrix[4] = 1; s.meta.colorMatrix[8] = 1;
    s.cfa.assign(size_t(w) * h, 0);
    for (uint32_t y = 0; y < h; ++y)
        for (uint32_t x = 0; x < w; ++x)
            s.cfa[size_t(y) * w + x] = ((y % 2 == 0) && (x % 2 == 0)) ? 1000 : 600;
    auto img = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    CHECK(centerMean(img, 0) > centerMean(img, 1) + 0.25f);
    CHECK(centerMean(img, 0) > 0.95f);
    // And identical to reconstruction off: nothing was capped.
    Grade off; off.highlightReconstruction = false;
    auto imgOff = developCpu(s.cfa.data(), s.info, s.meta, off);
    CHECK(centerMean(img, 0) == doctest::Approx(centerMean(imgOff, 0)).epsilon(1e-6));
}

TEST_CASE("saturated_yellow_core_keeps_its_low_blue") {
    // Formula X vs the min-over-all-channels rule: a very saturated yellow core (G clipped, R above 1.0 after
    // WB, B far below) must come out (1, 1, low), not a dark grey hole at the blue level.
    Synthetic s = greenClippedPatch(700, 150);   // blue 0.15 raw -> 0.24 post-WB
    auto img = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    const float r = centerMean(img, 0), g = centerMean(img, 1), b = centerMean(img, 2);
    CHECK(std::abs(r - g) < 0.01f);          // red brought down to the clipped green level
    CHECK(g > 0.9f);                         // still bright
    CHECK(b < 0.5f);                         // blue untouched (0.24 .. 0.34 here), so the core stays yellow
}

TEST_CASE("exposure_plus_one_ev_doubles_linear") {
    auto s = syntheticFlat(CfaPattern::RGGB, 0.18f, 0.18f, 0.18f);
    auto base = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    Grade ev1;
    ev1.exposureEv = 1.0f;
    auto up = developCpu(s.cfa.data(), s.info, s.meta, ev1);

    const float m0 = centerMean(base, 1);
    const float m1 = centerMean(up, 1);
    REQUIRE(m0 > 0.0f);
    CHECK(std::abs(m1 / m0 - 2.0f) < 0.01f);
}

TEST_CASE("wb_gains_and_color_matrix_apply_in_order") {
    // A flat patch with as-shot-neutral WB must come out neutral: WB is the
    // division by asShotNeutral (DNG semantics; wbGains is its derived
    // reciprocal), so feeding channels scaled by the neutral vector produces
    // equal output. Real clip values.
    auto s = syntheticFlat(CfaPattern::RGGB, 0.3427734375f, 1.0f, 0.552734375f);
    s.meta.asShotNeutral[0] = 0.3427734375f;
    s.meta.asShotNeutral[1] = 1.0f;
    s.meta.asShotNeutral[2] = 0.552734375f;
    // wbGains stays in sync (reciprocal) for consumers that read it.
    s.meta.wbGains[0] = 1.0f / 0.3427734375f;
    s.meta.wbGains[1] = 1.0f;
    s.meta.wbGains[2] = 1.0f / 0.552734375f;

    auto img = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    auto r = centerMean(img, 0), g = centerMean(img, 1), b = centerMean(img, 2);
    CHECK(std::abs(r - g) < 0.005f);
    CHECK(std::abs(b - g) < 0.005f);
}

TEST_CASE("dng_forward_matrix_maps_neutral_to_rec709") {
    // DNG 1.6 §6 ForwardMatrix path with the REAL 24mm clip metadata:
    // FM * CAL * [1,1,1] must land on the D50 white point (0.9642, 1.0,
    // 0.8249), and after the Bradford D50->D65 + XYZ->Rec.709 stage a
    // neutral camera patch must come out neutral in Rec.709.
    auto s = syntheticFlat(CfaPattern::RGGB, 0.336914f, 1.0f, 0.568359f);
    s.meta.asShotNeutral[0] = 0.336914f;
    s.meta.asShotNeutral[1] = 1.0f;
    s.meta.asShotNeutral[2] = 0.568359f;
    s.meta.wbGains[0] = 1.0f / 0.336914f;
    s.meta.wbGains[1] = 1.0f;
    s.meta.wbGains[2] = 1.0f / 0.568359f;
    // Real container values (261110_004208 clip).
    const float fm[9] = {0.6328125f, 0.109375f, 0.21875f,
                         0.21875f, 0.7578125f, 0.0234375f,
                         -0.0390625f, -0.453125f, 1.3203125f};
    const float cal[9] = {1.03125f, 0, 0,  0, 1, 0,  0, 0, 1};
    for (int i = 0; i < 9; ++i) {
        s.meta.forwardMatrix[i] = fm[i];
        s.meta.calibration[i] = cal[i];
    }

    auto img = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    auto r = centerMean(img, 0), g = centerMean(img, 1), b = centerMean(img, 2);
    // Neutral in, near-neutral out. The container's ForwardMatrix is
    // quantized to 1/128 steps, so FM * CAL * [1,1,1] lands ~1.7% off the
    // exact D50 white point on x, which the XYZ->Rec.709 matrix amplifies
    // to ~4% in R. A real DNG reader shows the same slight warm shift with
    // this metadata; 0.05 documents it instead of hiding it.
    CHECK(std::abs(r - g) < 0.05f);
    CHECK(std::abs(b - g) < 0.05f);
    // And it is far closer to neutral than the old inverted-matrix bug
    // (which put ~127% into G: neutral input came out (0.03, 1.27, 0.54)).
    CHECK(g > 0.9f);
    CHECK(r > 0.9f);
    CHECK(b > 0.9f);
}

TEST_CASE("highlights_slider_changes_bright_region_only") {
    // A bright (near-white, unclipped) patch must darken with highlights
    // recovery; a mid-gray patch must stay put.
    Synthetic bright = syntheticFlat(CfaPattern::RGGB, 0.95f, 0.95f, 0.95f);
    Synthetic mid = syntheticFlat(CfaPattern::RGGB, 0.1f, 0.1f, 0.1f);  // below the 0.18 knee
    Grade g; g.highlights = -100.0f;
    auto b0 = developCpu(bright.cfa.data(), bright.info, bright.meta, Grade{});
    auto b1 = developCpu(bright.cfa.data(), bright.info, bright.meta, g);
    auto m0 = developCpu(mid.cfa.data(), mid.info, mid.meta, Grade{});
    auto m1 = developCpu(mid.cfa.data(), mid.info, mid.meta, g);
    CHECK(centerMean(b1, 1) < centerMean(b0, 1) - 0.02f);   // bright got pulled
    CHECK(std::abs(centerMean(m1, 1) - centerMean(m0, 1)) < 0.001f); // mid untouched
}

TEST_CASE("highlights_slider_reaches_upper_midtones") {
    // Regression (owner 2026-11-25: "highlight slider has little effect"). Round 2 (2026-11-30) moved the knee
    // ABOVE diffuse white (cap 0.8) so white curtains stop turning grey-brown: a 0.7 patch is now below the knee and
    // untouched, but a patch at the top of the shelf (0.95) must still visibly darken at -100 and brighten at +100,
    // and the response must be monotone in the slider.
    Synthetic hi = syntheticFlat(CfaPattern::RGGB, 0.95f, 0.95f, 0.95f);
    Grade rec; rec.highlights = -100.0f;
    Grade half; half.highlights = -50.0f;
    Grade lift; lift.highlights = 100.0f;
    const float n = centerMean(developCpu(hi.cfa.data(), hi.info, hi.meta, Grade{}), 1);
    const float r = centerMean(developCpu(hi.cfa.data(), hi.info, hi.meta, rec), 1);
    const float h = centerMean(developCpu(hi.cfa.data(), hi.info, hi.meta, half), 1);
    const float l = centerMean(developCpu(hi.cfa.data(), hi.info, hi.meta, lift), 1);
    CHECK(r < h);
    CHECK(h < n);
    CHECK(n < l);
    CHECK(r < n - 0.02f);
}

TEST_CASE("highlights_recovery_never_turns_bright_sky_black") {
    // Owner finding 2026-11-10: Exposure +2.1 EV then Highlights -55 turned
    // a bright sky BLACK. Root cause: the old quadratic factor crossed zero
    // and went negative for large t, and the Rec.709 clamp turned negative
    // output into black. The monotone shoulder keeps every over-knee pixel
    // above the knee and preserves brightness order.
    Synthetic s = syntheticFlat(CfaPattern::RGGB, 0.95f, 0.95f, 0.95f);
    Grade g; g.exposureEv = 2.1f; g.highlights = -55.0f;
    auto img = developCpu(s.cfa.data(), s.info, s.meta, g);
    const float m = centerMean(img, 1);
    // The sky is still bright, never black: recovery pulls it toward the
    // knee region, not to zero.
    CHECK(m > 0.5f);
    // And at the extreme (-100) it still must not go black.
    Grade extreme; extreme.exposureEv = 2.1f; extreme.highlights = -100.0f;
    auto img2 = developCpu(s.cfa.data(), s.info, s.meta, extreme);
    const float m2 = centerMean(img2, 1);
    // 2026-11-30: Highlights is local tone mapping now; -100 on a FLAT bright field drives the base to the
    // pivot (0.18, ~-2.5 EV) by design, so "not black" is the contract (was > 0.4 with the old global shoulder).
    CHECK(m2 > 0.15f);
}

TEST_CASE("highlights_recovery_preserves_brightness_order") {
    // Two over-knee patches, one brighter than the other: after ANY recovery
    // strength the brighter one must stay at least as bright (the shoulder
    // is monotone in input). The old quadratic reversed order past the
    // zero-crossing.
    Synthetic dim = syntheticFlat(CfaPattern::RGGB, 0.80f, 0.80f, 0.80f);
    Synthetic bright = syntheticFlat(CfaPattern::RGGB, 0.98f, 0.98f, 0.98f);
    Grade g; g.highlights = -100.0f;
    auto d = developCpu(dim.cfa.data(), dim.info, dim.meta, g);
    auto b = developCpu(bright.cfa.data(), bright.info, bright.meta, g);
    // Both patches are above the knee after recovery; order preserved.
    CHECK(centerMean(b, 1) >= centerMean(d, 1) - 0.001f);
    CHECK(centerMean(b, 1) > 0.18f);   // still bright, not crushed
    CHECK(centerMean(d, 1) > 0.18f);
}

TEST_CASE("temperature_slider_moves_red_and_blue_opposite") {
    auto s = syntheticFlat(CfaPattern::RGGB, 0.4f, 0.4f, 0.4f);
    // Manual WB: the sliders only act when asShot is false (the as-shot
    // grade skips stages 16-17 entirely).
    Grade warm; warm.asShot = false; warm.tempK = 32000.0f;   // >> 5600: warm
    Grade cool; cool.asShot = false; cool.tempK = 3000.0f;   // << 5600: cool
    auto base = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    auto w = developCpu(s.cfa.data(), s.info, s.meta, warm);
    auto c = developCpu(s.cfa.data(), s.info, s.meta, cool);
    const float br = centerMean(base, 0), bb = centerMean(base, 2);
    CHECK(centerMean(w, 0) > br + 0.05f);   // red up when warm
    CHECK(centerMean(w, 2) < bb - 0.05f);   // blue down when warm
    CHECK(centerMean(c, 0) < br - 0.05f);   // red down when cool
    CHECK(centerMean(c, 2) > bb + 0.05f);   // blue up when cool
}

TEST_CASE("tint_slider_moves_green_only") {
    auto s = syntheticFlat(CfaPattern::RGGB, 0.4f, 0.4f, 0.4f);
    // Manual WB: the tint slider only acts when asShot is false.
    Grade magenta; magenta.asShot = false; magenta.tint = -100.0f;
    Grade green; green.asShot = false; green.tint = 100.0f;
    auto base = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    auto mg = developCpu(s.cfa.data(), s.info, s.meta, magenta);
    auto gr = developCpu(s.cfa.data(), s.info, s.meta, green);
    const float bg = centerMean(base, 1);
    CHECK(centerMean(mg, 1) < bg - 0.05f);  // magenta: green down
    CHECK(centerMean(gr, 1) > bg + 0.05f);  // green up
    // R and B stay put.
    CHECK(std::abs(centerMean(mg, 0) - centerMean(base, 0)) < 0.001f);
    CHECK(std::abs(centerMean(gr, 2) - centerMean(base, 2)) < 0.001f);
}

// ---- Tone/color controls (owner request 2026-11-10 section 2) ----

// Pixel value of channel c at the buffer center.
float centerPx(const ImageF& img, int c) {
    return img.rgb[(static_cast<size_t>(img.h / 2) * img.w + img.w / 2) * 3 + c];
}

TEST_CASE("neutral_tone_grade_is_bit_identical_to_old_pipeline") {
    // Hard requirement: a grade with all new fields neutral must produce
    // BIT-IDENTICAL output to the pre-tone-control pipeline. Locks three
    // things together: (a) FNV-1a hashes + hexfloat centers captured from
    // the pipeline BEFORE the tone stages existed (tree at 84b9df2), (b) a
    // Grade with the new fields explicitly neutral, (c) a default-
    // constructed Grade. All must agree exactly, byte for byte.
    {
        // Fixture A: default grade on a 0.18 flat patch.
        auto s = syntheticFlat(CfaPattern::RGGB, 0.18f, 0.18f, 0.18f);
        auto img = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
        auto imgExplicit = developCpu(s.cfa.data(), s.info, s.meta, neutralToneGrade());
        CHECK(fnv1a(img) == fnv1a(imgExplicit));
        CHECK(fnv1a(img) == 0x88593750a9564183ULL);
        CHECK(centerPx(img, 0) == 0x1.6f50e2p-3f);
        CHECK(centerMean(img, 1) == 0x1.6f50e2p-3f);
    }
    {
        // Fixture B: the four ORIGINAL controls all active on a colored
        // patch; the new fields stay at their neutral defaults. The manual
        // temp/tint values require asShot = false — under the new default
        // (asShot = true) stages 14-15 would be skipped; setting it false
        // runs them, which is what the captured hashes record. This locks
        // the manual-WB path to the old output byte for byte.
        auto s = syntheticFlat(CfaPattern::RGGB, 0.55f, 0.30f, 0.12f);
        Grade g;
        g.exposureEv = 0.7f;
        g.highlights = -35.0f;
        g.tempK = 7200.0f;
        g.tint = 12.0f;
        g.asShot = false;
        auto img = developCpu(s.cfa.data(), s.info, s.meta, g);
        // Re-baselined 2026-11-30 (round 2): Highlights != 0 fixtures. Knee 0.18 -> 0.8 cap, shoulder with slope 0.12
        // instead of an asymptote, and no desaturation (pure luminance gain). Not a drift: the algorithm changed.
        CHECK(fnv1a(img) == 0x8eba0c3dda26cd83ULL);
        CHECK(centerPx(img, 0) == 0x1.f31868p-1f);
        CHECK(centerPx(img, 1) == 0x1.01567ep-1f);
        CHECK(centerPx(img, 2) == 0x1.6d5e04p-3f);
    }
    {
        // Fixture C: exposure + heavy highlights recovery on a bright patch.
        auto s = syntheticFlat(CfaPattern::RGGB, 0.95f, 0.95f, 0.95f);
        Grade g;
        g.exposureEv = 2.1f;
        g.highlights = -55.0f;
        auto img = developCpu(s.cfa.data(), s.info, s.meta, g);
        // Re-baselined 2026-11-30 (round 2), same reason as fixture B (this one has Highlights -55).
        // Re-baselined again 2026-11-30 (round 3): clip proximity is the pixel's OWN (no 5x5 dilation), darker-than-base
        // detail is damped by P^2, the clipped-colour move replaced the hot-pixel chroma cleanup. Centre pixel unchanged.
        CHECK(fnv1a(img) == 0x9f2df16e2924cd83ULL);
        CHECK(centerPx(img, 0) == 0x1.0c213ap+1f);
    }
}

TEST_CASE("shadows_slider_lifts_only_dark_region") {
    // +100 shadows must lift a dark patch and leave mid/bright patches
    // untouched (the weight is 0 at and above midgray 0.18).
    Synthetic dark = syntheticFlat(CfaPattern::RGGB, 0.05f, 0.05f, 0.05f);
    Synthetic mid = syntheticFlat(CfaPattern::RGGB, 0.40f, 0.40f, 0.40f);
    Synthetic bright = syntheticFlat(CfaPattern::RGGB, 0.85f, 0.85f, 0.85f);
    Grade g; g.shadows = 100.0f;
    auto d0 = developCpu(dark.cfa.data(), dark.info, dark.meta, Grade{});
    auto d1 = developCpu(dark.cfa.data(), dark.info, dark.meta, g);
    auto m0 = developCpu(mid.cfa.data(), mid.info, mid.meta, Grade{});
    auto m1 = developCpu(mid.cfa.data(), mid.info, mid.meta, g);
    auto b0 = developCpu(bright.cfa.data(), bright.info, bright.meta, Grade{});
    auto b1 = developCpu(bright.cfa.data(), bright.info, bright.meta, g);
    CHECK(centerMean(d1, 1) > centerMean(d0, 1) + 0.02f);         // dark lifted
    CHECK(std::abs(centerMean(m1, 1) - centerMean(m0, 1)) < 0.001f); // mid untouched
    CHECK(std::abs(centerMean(b1, 1) - centerMean(b0, 1)) < 0.001f); // bright untouched
}

TEST_CASE("midtones_slider_moves_only_mids") {
    // +100 midtones must brighten a midgray patch (the tent weight peaks at
    // 0.18) and leave dark and bright patches untouched.
    Synthetic dark = syntheticFlat(CfaPattern::RGGB, 0.02f, 0.02f, 0.02f);
    Synthetic mid = syntheticFlat(CfaPattern::RGGB, 0.18f, 0.18f, 0.18f);
    Synthetic bright = syntheticFlat(CfaPattern::RGGB, 0.85f, 0.85f, 0.85f);
    Grade g; g.midtones = 100.0f;
    auto d0 = developCpu(dark.cfa.data(), dark.info, dark.meta, Grade{});
    auto d1 = developCpu(dark.cfa.data(), dark.info, dark.meta, g);
    auto m0 = developCpu(mid.cfa.data(), mid.info, mid.meta, Grade{});
    auto m1 = developCpu(mid.cfa.data(), mid.info, mid.meta, g);
    auto b0 = developCpu(bright.cfa.data(), bright.info, bright.meta, Grade{});
    auto b1 = developCpu(bright.cfa.data(), bright.info, bright.meta, g);
    CHECK(centerMean(m1, 1) > centerMean(m0, 1) + 0.02f);          // mid brightened
    CHECK(std::abs(centerMean(d1, 1) - centerMean(d0, 1)) < 0.001f); // dark untouched
    CHECK(std::abs(centerMean(b1, 1) - centerMean(b0, 1)) < 0.001f); // bright untouched
}

TEST_CASE("contrast_pivots_around_midgray_both_directions") {
    // A midgray patch sits exactly at the pivot (0.18): both +100 and -100
    // leave it put. A darker patch sinks with +100 (slope 2 doubles its
    // distance below the pivot); a brighter patch rises with +100 and sinks
    // toward the pivot with -100 (slope 0 collapses it onto the pivot).
    Synthetic mid = syntheticFlat(CfaPattern::RGGB, 0.18f, 0.18f, 0.18f);
    Synthetic darker = syntheticFlat(CfaPattern::RGGB, 0.09f, 0.09f, 0.09f);
    Synthetic brighter = syntheticFlat(CfaPattern::RGGB, 0.36f, 0.36f, 0.36f);
    Grade up; up.contrast = 100.0f;
    Grade down; down.contrast = -100.0f;
    auto base = developCpu(mid.cfa.data(), mid.info, mid.meta, Grade{});
    auto cUp = developCpu(mid.cfa.data(), mid.info, mid.meta, up);
    auto cDown = developCpu(mid.cfa.data(), mid.info, mid.meta, down);
    CHECK(std::abs(centerMean(cUp, 1) - centerMean(base, 1)) < 0.001f);
    CHECK(std::abs(centerMean(cDown, 1) - centerMean(base, 1)) < 0.001f);

    auto k0 = developCpu(darker.cfa.data(), darker.info, darker.meta, Grade{});
    auto kUp = developCpu(darker.cfa.data(), darker.info, darker.meta, up);
    auto kDown = developCpu(darker.cfa.data(), darker.info, darker.meta, down);
    CHECK(centerMean(kUp, 1) < centerMean(k0, 1) - 0.005f);  // sinks (further below pivot)
    CHECK(std::abs(centerMean(kDown, 1) - 0.18f) < 0.001f);  // collapses onto the pivot

    auto j0 = developCpu(brighter.cfa.data(), brighter.info, brighter.meta, Grade{});
    auto jUp = developCpu(brighter.cfa.data(), brighter.info, brighter.meta, up);
    auto jDown = developCpu(brighter.cfa.data(), brighter.info, brighter.meta, down);
    CHECK(centerMean(jUp, 1) > centerMean(j0, 1) + 0.005f);  // rises (further above pivot)
    CHECK(std::abs(centerMean(jDown, 1) - 0.18f) < 0.001f);  // collapses onto the pivot
}

TEST_CASE("black_point_crushes_the_toe") {
    // Positive black point darkens the toe; white stays pinned at 1
    // (x' = lift + (1 - lift) * x maps 1 to 1). Negative lifts the floor:
    // at -100 the input floor 0 maps to +0.12. The constant k = 0.12 is
    // the A6 black point range shrink (owner request 2026-11-23; was
    // 0.25, which crushed 44.7% of night-frame pixels at bp = +100;
    // bp_measure picked 0.12 — 10.8% crush, inside the 10-15% target).
    // Both slider ends are pinned exactly below: the fade pin proves the
    // pre-stage-9 floor is exactly 0, and the crush pin proves a 0 input
    // maps to -k (x' = -k + (1-k)*0), so the constant cannot drift on
    // either side without failing here.
    Synthetic nearBlack = syntheticFlat(CfaPattern::RGGB, 0.04f, 0.04f, 0.04f);
    Synthetic white = syntheticFlat(CfaPattern::RGGB, 1.0f, 1.0f, 1.0f);
    Synthetic black = syntheticFlat(CfaPattern::RGGB, 0.0f, 0.0f, 0.0f);
    Grade crush; crush.blackPoint = 100.0f;
    Grade fade; fade.blackPoint = -100.0f;
    auto n0 = developCpu(nearBlack.cfa.data(), nearBlack.info, nearBlack.meta, Grade{});
    auto n1 = developCpu(nearBlack.cfa.data(), nearBlack.info, nearBlack.meta, crush);
    auto w0 = developCpu(white.cfa.data(), white.info, white.meta, Grade{});
    auto w1 = developCpu(white.cfa.data(), white.info, white.meta, crush);
    auto bf = developCpu(black.cfa.data(), black.info, black.meta, fade);
    auto bc = developCpu(black.cfa.data(), black.info, black.meta, crush);
    CHECK(centerMean(n1, 1) < centerMean(n0, 1) - 0.02f);          // toe darkened
    CHECK(std::abs(centerMean(w1, 1) - centerMean(w0, 1)) < 0.001f); // white pinned
    CHECK(std::abs(centerMean(bf, 1) - 0.12f) < 0.01f);            // floor lifted
    CHECK(std::abs(centerMean(bc, 1) - (-0.12f)) < 0.01f);         // crush floor pinned at -k
}

TEST_CASE("white_point_remaps_the_shoulder") {
    // Positive white point raises the shoulder (scale 4/3 at +100),
    // negative pulls it down (scale 3/4 at -100); black stays pinned at 0.
    Synthetic bright = syntheticFlat(CfaPattern::RGGB, 0.85f, 0.85f, 0.85f);
    Synthetic black = syntheticFlat(CfaPattern::RGGB, 0.0f, 0.0f, 0.0f);
    Grade up; up.whitePoint = 100.0f;
    Grade down; down.whitePoint = -100.0f;
    auto b0 = developCpu(bright.cfa.data(), bright.info, bright.meta, Grade{});
    auto bUp = developCpu(bright.cfa.data(), bright.info, bright.meta, up);
    auto bDown = developCpu(bright.cfa.data(), bright.info, bright.meta, down);
    auto k0 = developCpu(black.cfa.data(), black.info, black.meta, Grade{});
    auto kUp = developCpu(black.cfa.data(), black.info, black.meta, up);
    CHECK(centerMean(bUp, 1) > centerMean(b0, 1) + 0.02f);         // shoulder raised
    CHECK(centerMean(bDown, 1) < centerMean(b0, 1) - 0.02f);       // shoulder pulled
    CHECK(std::abs(centerMean(kUp, 1) - centerMean(k0, 1)) < 0.001f); // black pinned
}

TEST_CASE("saturation_scales_chroma_neutrals_untouched") {
    // +100 saturation grows the channel spread of a colored patch; a
    // neutral patch is bit-identical (its chroma is 0); -100 shrinks the
    // spread but never to exactly 0 (hue preserved, no full desaturation).
    Synthetic color = syntheticFlat(CfaPattern::RGGB, 0.55f, 0.30f, 0.12f);
    Synthetic neutral = syntheticFlat(CfaPattern::RGGB, 0.18f, 0.18f, 0.18f);
    Grade sat; sat.saturation = 100.0f;
    Grade desat; desat.saturation = -100.0f;
    auto c0 = developCpu(color.cfa.data(), color.info, color.meta, Grade{});
    auto c1 = developCpu(color.cfa.data(), color.info, color.meta, sat);
    auto c2 = developCpu(color.cfa.data(), color.info, color.meta, desat);
    auto n0 = developCpu(neutral.cfa.data(), neutral.info, neutral.meta, Grade{});
    auto n1 = developCpu(neutral.cfa.data(), neutral.info, neutral.meta, sat);
    const float spread0 = centerMean(c0, 0) - centerMean(c0, 2);
    const float spread1 = centerMean(c1, 0) - centerMean(c1, 2);
    const float spread2 = centerMean(c2, 0) - centerMean(c2, 2);
    CHECK(spread1 > spread0 + 0.02f);  // chroma grew
    CHECK(spread2 < spread0 - 0.02f);  // chroma shrank
    CHECK(spread2 > 0.0f);             // but never fully desaturated
    CHECK(fnv1a(n0) == fnv1a(n1));     // neutral patch bit-identical
}

// ---- Color wheel + split tone (COL-13): stages 18/19 ----

TEST_CASE("wheel_neutral_center_is_bit_identical") {
    // A wheel grade with every offset 0 is the neutral center: stage 18
    // must be a complete no-op (bit-identical), whatever the other grade
    // fields hold — the guard is wheelActive, not a per-pixel epsilon.
    auto s = syntheticFlat(CfaPattern::RGGB, 0.4f, 0.4f, 0.4f);
    Grade neutral;
    auto a = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    auto b = developCpu(s.cfa.data(), s.info, s.meta, neutral);
    CHECK(fnv1a(a) == fnv1a(b));
}

TEST_CASE("wheel_shadow_band_isolates_the_dark_patch") {
    // A shadow-band wheel deflection must move the DARK patch and leave
    // the mid and bright patches untouched (their band weight is 0).
    Synthetic dark = syntheticFlat(CfaPattern::RGGB, 0.05f, 0.05f, 0.05f);
    Synthetic mid = syntheticFlat(CfaPattern::RGGB, 0.40f, 0.40f, 0.40f);
    Synthetic bright = syntheticFlat(CfaPattern::RGGB, 0.85f, 0.85f, 0.85f);

    Grade wheel; // shadows pushed toward +x (warm: red up, blue down)
    wheel.wheelShadowX = 1.0f;
    auto d0 = developCpu(dark.cfa.data(), dark.info, dark.meta, Grade{});
    auto d1 = developCpu(dark.cfa.data(), dark.info, dark.meta, wheel);
    auto m0 = developCpu(mid.cfa.data(), mid.info, mid.meta, Grade{});
    auto m1 = developCpu(mid.cfa.data(), mid.info, mid.meta, wheel);
    auto b0 = developCpu(bright.cfa.data(), bright.info, bright.meta, Grade{});
    auto b1 = developCpu(bright.cfa.data(), bright.info, bright.meta, wheel);

    // Dark patch: red up, blue down (warm), green untouched (x axis).
    CHECK(centerMean(d1, 0) > centerMean(d0, 0) + 0.01f);
    CHECK(centerMean(d1, 2) < centerMean(d0, 2) - 0.01f);
    CHECK(std::abs(centerMean(d1, 1) - centerMean(d0, 1)) < 0.001f);
    // Mid and bright patches: bit-identical (band weight 0).
    CHECK(fnv1a(m0) == fnv1a(m1));
    CHECK(fnv1a(b0) == fnv1a(b1));
}

TEST_CASE("wheel_mid_and_highlight_bands_isolate") {
    // Same isolation for the other two bands: a midtones deflection moves
    // only the mid patch, a highlights deflection only the bright patch.
    // The patch values are the tent's exact zeros (the midtones-slider
    // precedent): at 0.0 wMid = wHigh = 0, at quantized 0.18 (< the 0.18
    // edge) wDark and wHigh clamp to 0, at 0.85 wDark = wMid = 0 — so the
    // neighbor checks are BIT-identity, not tolerance.
    Synthetic dark = syntheticFlat(CfaPattern::RGGB, 0.0f, 0.0f, 0.0f);
    Synthetic mid = syntheticFlat(CfaPattern::RGGB, 0.18f, 0.18f, 0.18f);
    Synthetic bright = syntheticFlat(CfaPattern::RGGB, 0.85f, 0.85f, 0.85f);
    Grade midWheel;
    midWheel.wheelMidY = 1.0f; // green up (tint axis): green only
    Grade highWheel;
    highWheel.wheelHighX = -1.0f; // cool: red down, blue up

    auto d0 = developCpu(dark.cfa.data(), dark.info, dark.meta, Grade{});
    auto dM = developCpu(dark.cfa.data(), dark.info, dark.meta, midWheel);
    auto m0 = developCpu(mid.cfa.data(), mid.info, mid.meta, Grade{});
    auto mM = developCpu(mid.cfa.data(), mid.info, mid.meta, midWheel);
    auto b0 = developCpu(bright.cfa.data(), bright.info, bright.meta, Grade{});
    auto bM = developCpu(bright.cfa.data(), bright.info, bright.meta, midWheel);
    CHECK(centerMean(mM, 1) > centerMean(m0, 1) + 0.01f); // mid green moved
    CHECK(fnv1a(d0) == fnv1a(dM)); // dark untouched (wMid = 0 at black)
    CHECK(fnv1a(b0) == fnv1a(bM)); // bright untouched (wMid = 0 at 0.85)

    auto dH = developCpu(dark.cfa.data(), dark.info, dark.meta, highWheel);
    auto mH = developCpu(mid.cfa.data(), mid.info, mid.meta, highWheel);
    auto bH = developCpu(bright.cfa.data(), bright.info, bright.meta, highWheel);
    CHECK(centerMean(bH, 2) > centerMean(b0, 2) + 0.01f); // bright: blue up
    CHECK(centerMean(bH, 0) < centerMean(b0, 0) - 0.01f); // red down
    CHECK(fnv1a(d0) == fnv1a(dH)); // dark untouched (wHigh = 0 at black)
    CHECK(fnv1a(m0) == fnv1a(mH)); // mid untouched (wHigh = 0 below 0.18)
}

TEST_CASE("wheel_y_axis_moves_green_only") {
    // The y axis is the tint idiom: green up/down alone, red and blue
    // untouched — the temp idiom (x) moves red/blue and leaves green.
    auto s = syntheticFlat(CfaPattern::RGGB, 0.4f, 0.4f, 0.4f);
    Grade yUp;
    yUp.wheelMidY = 1.0f;
    auto n = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    auto y = developCpu(s.cfa.data(), s.info, s.meta, yUp);
    CHECK(centerMean(y, 1) > centerMean(n, 1) + 0.01f);  // green moved
    CHECK(std::abs(centerMean(y, 0) - centerMean(n, 0)) < 0.001f);
    CHECK(std::abs(centerMean(y, 2) - centerMean(n, 2)) < 0.001f);
}

TEST_CASE("wheel_partition_of_unity_blends_bands") {
    // The three band weights sum to exactly 1 at every luma, so a pixel
    // at midgray takes the MID offset alone (the tent peaks there and the
    // neighbors are 0), and equal deflections on all three bands move a
    // midgray pixel by the same amount as the mid deflection alone —
    // the weighted-average formulation's exactness check.
    auto s = syntheticFlat(CfaPattern::RGGB, 0.18f, 0.18f, 0.18f);
    Grade midOnly;
    midOnly.wheelMidX = 1.0f;
    Grade allBands;
    allBands.wheelShadowX = 1.0f;
    allBands.wheelMidX = 1.0f;
    allBands.wheelHighX = 1.0f;
    auto n = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    auto m = developCpu(s.cfa.data(), s.info, s.meta, midOnly);
    auto a = developCpu(s.cfa.data(), s.info, s.meta, allBands);
    // midgray: wMid = 1, wDark = wHigh = 0 -> midOnly IS the full
    // deflection; allBands gives the same blend (1*1 + 0 + 0).
    CHECK(std::abs(centerMean(m, 0) - centerMean(a, 0)) < 1e-4f);
    CHECK(centerMean(m, 0) > centerMean(n, 0) + 0.01f); // and it really ran
}

TEST_CASE("split_tone_off_is_bit_identical") {
    // Both hues -1 (off): stage 19 must be a complete no-op, whatever the
    // other grade fields hold — the guard is splitActive, not a per-pixel
    // epsilon. balance alone (both hues off) is also a no-op.
    auto s = syntheticFlat(CfaPattern::RGGB, 0.4f, 0.4f, 0.4f);
    Grade off;
    Grade balanceOnly;
    balanceOnly.splitBalance = 50.0f;
    auto a = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    auto b = developCpu(s.cfa.data(), s.info, s.meta, off);
    auto c = developCpu(s.cfa.data(), s.info, s.meta, balanceOnly);
    CHECK(fnv1a(a) == fnv1a(b));
    CHECK(fnv1a(a) == fnv1a(c));
}

TEST_CASE("split_tone_shadow_hue_tints_the_dark_patch") {
    // A shadow hue must tint the DARK patch and leave the bright patch
    // untouched (its wShadow is 0 there).
    Synthetic dark = syntheticFlat(CfaPattern::RGGB, 0.05f, 0.05f, 0.05f);
    Synthetic bright = syntheticFlat(CfaPattern::RGGB, 0.85f, 0.85f, 0.85f);
    Grade split;
    split.splitShadowHue = 0.0f; // red window

    auto d0 = developCpu(dark.cfa.data(), dark.info, dark.meta, Grade{});
    auto d1 = developCpu(dark.cfa.data(), dark.info, dark.meta, split);
    auto b0 = developCpu(bright.cfa.data(), bright.info, bright.meta, Grade{});
    auto b1 = developCpu(bright.cfa.data(), bright.info, bright.meta, split);

    // Dark patch: the red window's gain lifts red.
    CHECK(centerMean(d1, 0) > centerMean(d0, 0) + 0.001f);
    // Bright patch: bit-identical (wShadow 0 at 0.85).
    CHECK(fnv1a(b0) == fnv1a(b1));
}

TEST_CASE("split_tone_highlight_hue_tints_the_bright_patch") {
    // A highlight hue must tint the BRIGHT patch and leave the dark patch
    // untouched.
    Synthetic dark = syntheticFlat(CfaPattern::RGGB, 0.05f, 0.05f, 0.05f);
    Synthetic bright = syntheticFlat(CfaPattern::RGGB, 0.85f, 0.85f, 0.85f);
    Grade split;
    split.splitHighlightHue = 240.0f; // blue window

    auto d0 = developCpu(dark.cfa.data(), dark.info, dark.meta, Grade{});
    auto d1 = developCpu(dark.cfa.data(), dark.info, dark.meta, split);
    auto b0 = developCpu(bright.cfa.data(), bright.info, bright.meta, Grade{});
    auto b1 = developCpu(bright.cfa.data(), bright.info, bright.meta, split);

    CHECK(centerMean(b1, 2) > centerMean(b0, 2) + 0.001f); // blue lifted
    CHECK(fnv1a(d0) == fnv1a(d1)); // dark untouched
}

TEST_CASE("split_tone_balance_shifts_the_crossover") {
    // Balance moves the crossover m = 0.18 * 2^(balance/100): midgray at 0,
    // a full octave each way at +100/-100. A midgray patch SITS AT the
    // balance-0 seam — both smoothstep weights are ~0 there, so the tint
    // is nearly off (the crossover is a neutral seam). +100 lifts m to
    // 0.36, pulling the midgray patch INTO the shadow ramp at half weight:
    // the shadow hue's push (red) rises. -100 drops m to 0.09, pushing the
    // patch into the highlight ramp's toe: the highlight hue's push (blue)
    // rises, gently. Positive balance widens the shadow side — the
    // Lightroom convention.
    Synthetic mid = syntheticFlat(CfaPattern::RGGB, 0.18f, 0.18f, 0.18f);
    auto make = [&](float balance) {
        Grade g;
        g.splitShadowHue = 0.0f;       // red shadows
        g.splitHighlightHue = 240.0f;  // blue highlights
        g.splitBalance = balance;
        return developCpu(mid.cfa.data(), mid.info, mid.meta, g);
    };
    auto neutral = developCpu(mid.cfa.data(), mid.info, mid.meta, Grade{});
    auto seam = make(0.0f);
    auto plus = make(100.0f);
    auto minus = make(-100.0f);

    // At the balance-0 seam the tint is nearly off: the midgray patch
    // stays within 0.001 of the no-split render (not bit-identical — the
    // seam sits a hair below m on the quantized grid).
    CHECK(std::abs(centerMean(seam, 0) - centerMean(neutral, 0)) < 0.001f);
    CHECK(std::abs(centerMean(seam, 2) - centerMean(neutral, 2)) < 0.001f);
    // +100 pulled the patch into the shadow ramp: the red push rose.
    CHECK(centerMean(plus, 0) > centerMean(seam, 0) + 0.01f);
    CHECK(fnv1a(plus) != fnv1a(seam));
    // -100 pushed the patch into the highlight ramp's toe: the blue push
    // rose (gently — the patch sits low in that ramp).
    CHECK(centerMean(minus, 2) > centerMean(seam, 2) + 0.0005f);
    CHECK(fnv1a(minus) != fnv1a(seam));
}

TEST_CASE("split_tone_hue_windows_are_120_degrees_apart") {
    // The three windows peak 120 degrees apart: red at 0, green at 120,
    // blue at 240. The raised-cosine window pushes the peaked channel UP
    // and pulls the two off-window channels DOWN EQUALLY (they sit the
    // same 120 degrees from the hue) — the unit-average normalization
    // means a tint redistributes, it does not lift everything. So the
    // sharp check is the SYMMETRY of the two off channels, plus the peak
    // rising, not off-channel flatness.
    auto s = syntheticFlat(CfaPattern::RGGB, 0.05f, 0.05f, 0.05f);
    Grade greenHue;
    greenHue.splitShadowHue = 120.0f;
    Grade blueHue;
    blueHue.splitShadowHue = 240.0f;
    auto n = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    auto g = developCpu(s.cfa.data(), s.info, s.meta, greenHue);
    auto b = developCpu(s.cfa.data(), s.info, s.meta, blueHue);
    // Green window: green up, red and blue down equally.
    CHECK(centerMean(g, 1) > centerMean(n, 1) + 0.005f);
    CHECK(centerMean(g, 0) < centerMean(n, 0) - 0.001f);
    CHECK(centerMean(g, 2) < centerMean(n, 2) - 0.001f);
    CHECK(std::abs(centerMean(g, 0) - centerMean(g, 2)) < 0.001f);
    // Blue window: blue up, red and green down equally.
    CHECK(centerMean(b, 2) > centerMean(n, 2) + 0.005f);
    CHECK(centerMean(b, 0) < centerMean(n, 0) - 0.001f);
    CHECK(centerMean(b, 1) < centerMean(n, 1) - 0.001f);
    CHECK(std::abs(centerMean(b, 0) - centerMean(b, 1)) < 0.001f);
}

// ---- RAW metadata toggles (owner request 2026-11-10, spec RAW-07,
// COL-09, RAW-04, RAW-06) ----

TEST_CASE("as_shot_skips_temperature_and_tint_stages") {
    // asShot = true must skip stages 16-17 entirely, whatever tempK/tint
    // hold: the output is bit-identical to a neutral-WB grade. asShot =
    // false runs them (the manual path, locked by golden fixture B).
    auto s = syntheticFlat(CfaPattern::RGGB, 0.4f, 0.4f, 0.4f);
    Grade asShot;
    asShot.asShot = true;
    asShot.tempK = 32000.0f;   // would be strongly warm if it ran
    asShot.tint = 80.0f;       // would be strongly green if it ran
    auto neutral = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    auto skipped = developCpu(s.cfa.data(), s.info, s.meta, asShot);
    CHECK(fnv1a(skipped) == fnv1a(neutral));   // bit-identical to as-shot WB

    Grade manual;
    manual.asShot = false;
    manual.tempK = 32000.0f;
    manual.tint = 80.0f;
    auto applied = developCpu(s.cfa.data(), s.info, s.meta, manual);
    CHECK(fnv1a(applied) != fnv1a(neutral));  // manual WB really applies
    CHECK(centerMean(applied, 0) > centerMean(neutral, 0) + 0.05f);  // warm
    CHECK(centerMean(applied, 1) > centerMean(neutral, 1) + 0.05f);  // green
}

TEST_CASE("as_shot_with_neutral_manual_values_is_bit_identical") {
    // The load path for OLD persisted grades: a manual grade whose temp/tint
    // happen to be neutral, with asShot explicitly false, must still be
    // bit-identical to the as-shot default — the skipped stages were no-ops
    // anyway. This is what makes "missing field -> default true" safe.
    auto s = syntheticFlat(CfaPattern::RGGB, 0.3f, 0.3f, 0.3f);
    Grade manualNeutral;
    manualNeutral.asShot = false;   // tempK 5600 / tint 0: both stages no-op
    auto a = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    auto b = developCpu(s.cfa.data(), s.info, s.meta, manualNeutral);
    CHECK(fnv1a(a) == fnv1a(b));
}

TEST_CASE("reconstruction_off_keeps_the_magenta_clip") {
    // Inverse of clipped_highlights_stay_neutral: with highlightReconstruction = false the unclipped red and blue
    // above the clipped green keep their post-WB level and the patch reads magenta (R and B above G): the
    // sensor-channel artifact the owner wants to be able to keep.
    Synthetic s = greenClippedPatch(700, 800);
    Grade off;
    off.highlightReconstruction = false;
    auto img = developCpu(s.cfa.data(), s.info, s.meta, off);
    auto r = centerMean(img, 0), g = centerMean(img, 1), b = centerMean(img, 2);
    CHECK(r > g + 0.25f);
    CHECK(b > g + 0.20f);
    // And the default still reconstructs (the paired guarantee).
    auto on = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    CHECK(std::abs(centerMean(on, 0) - centerMean(on, 1)) < 0.01f);
    CHECK(std::abs(centerMean(on, 2) - centerMean(on, 1)) < 0.01f);
}

TEST_CASE("vignetting_off_darkens_the_corners") {
    // Inverse of lens_shading_flattens_vignetted_flat_field: with
    // keepVignetting = false the shading gain is skipped and the corner
    // keeps the recorded vignette (dark), while the center is unchanged.
    const uint32_t w = 16, h = 16;
    Synthetic s;
    s.info.width = w; s.info.height = h; s.info.bitDepth = 16;
    s.info.cfa = CfaPattern::RGGB;
    s.info.activeArea = Rect{0, 0, int(w), int(h)};
    s.meta.black[0] = s.meta.black[1] = s.meta.black[2] = s.meta.black[3] = 0;
    s.meta.white = 1000;
    s.meta.wbGains[0] = s.meta.wbGains[1] = s.meta.wbGains[2] = 1.0f;
    s.meta.colorMatrix[0] = 1; s.meta.colorMatrix[4] = 1; s.meta.colorMatrix[8] = 1;

    auto vignette = [&](float u, float v) {
        const float dx = u - 0.5f, dy = v - 0.5f;
        const float rr = dx * dx + dy * dy;
        return 1.0f - 0.4f * rr / 0.5f;     // 1.0 center, 0.6 corner
    };

    const uint32_t sw = 17, sh = 13;
    s.meta.shadingW = sw; s.meta.shadingH = sh;
    s.meta.lensShading.assign(4 * sw * sh, 0.0f);
    for (uint32_t y = 0; y < sh; ++y)
        for (uint32_t x = 0; x < sw; ++x) {
            const float u = sw > 1 ? float(x) / float(sw - 1) : 0.5f;
            const float v = sh > 1 ? float(y) / float(sh - 1) : 0.5f;
            const float g = 1.0f / vignette(u, v);
            for (int plane = 0; plane < 4; ++plane)
                s.meta.lensShading[plane * sw * sh + y * sw + x] = g;
        }

    const float flat = 0.5f;
    s.cfa.assign(size_t(w) * h, 0);
    for (uint32_t y = 0; y < h; ++y)
        for (uint32_t x = 0; x < w; ++x) {
            const float u = float(x) / float(w - 1);
            const float v = float(y) / float(h - 1);
            const float val = flat * vignette(u, v) * s.meta.white;
            s.cfa[size_t(y) * w + x] = uint16_t(val + 0.5f);
        }

    Grade off;
    off.keepVignetting = false;
    auto raw = developCpu(s.cfa.data(), s.info, s.meta, off);
    auto corrected = developCpu(s.cfa.data(), s.info, s.meta, Grade{});

    const float rawCenter = raw.rgb[(size_t(h / 2) * w + w / 2) * 3 + 1];
    const float rawCorner = raw.rgb[(size_t(1) * w + 1) * 3 + 1];
    const float fixedCorner = corrected.rgb[(size_t(1) * w + 1) * 3 + 1];
    // The toggle only removes the gain, so with a flat 0.5 center it must
    // sit near 0.5 (the recorded level), and the corner keeps the recorded
    // vignette: visibly darker than the corrected corner. The bilinear
    // demosaic mixes neighboring sites, so the corner pixel reads ~0.70
    // of center rather than the raw 0.60; the corrected corner reads ~1.0.
    CHECK(std::abs(rawCenter - 0.5f) < 0.01f);
    CHECK(rawCorner < rawCenter * 0.75f);
    CHECK(fixedCorner > rawCenter * 0.95f);
    CHECK(rawCorner < fixedCorner - 0.05f);
}

// ---- Detail controls + tonemapping (owner request 2026-11-10 section 3) ----

// A hand-built CFA whose developed image has a sharp vertical EDGE at the
// center column and flat regions on both sides: the left half is 0.30 gray,
// the right half 0.60. After bilinear demosaic the boundary between the
// halves is a one-pixel ramp — exactly the local contrast a sharpening
// stage should amplify, while the flat interiors have none.
Synthetic syntheticEdgeFixture() {
    const uint32_t w = 16, h = 16;
    Synthetic s;
    s.info.width = w; s.info.height = h; s.info.bitDepth = 16;
    s.info.cfa = CfaPattern::RGGB;
    s.info.activeArea = Rect{0, 0, int(w), int(h)};
    s.meta.black[0] = s.meta.black[1] = s.meta.black[2] = s.meta.black[3] = 0;
    s.meta.white = 1000;
    s.meta.wbGains[0] = s.meta.wbGains[1] = s.meta.wbGains[2] = 1.0f;
    s.meta.colorMatrix[0] = 1; s.meta.colorMatrix[4] = 1; s.meta.colorMatrix[8] = 1;

    const float left = 0.30f, right = 0.60f;
    s.cfa.assign(size_t(w) * h, 0);
    for (uint32_t y = 0; y < h; ++y)
        for (uint32_t x = 0; x < w; ++x) {
            // The edge sits between columns 7 and 8 (x < 8 left, else right).
            const float v = (x < 8) ? left : right;
            s.cfa[size_t(y) * w + x] = uint16_t(v * s.meta.white + 0.5f);
        }
    return s;
}

TEST_CASE("sharpness_increases_local_contrast_at_the_edge") {
    // COL-15: +100 sharpness must increase the local contrast across the
    // edge (bright side of the boundary brightens, dark side darkens) and
    // leave the FLAT interiors untouched (a flat region's blur equals its
    // value, so the high-pass delta is exactly 0).
    auto s = syntheticEdgeFixture();
    const uint32_t w = s.info.width, h = s.info.height;

    Grade g; g.sharpness = 100.0f;
    auto plain = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    auto sharp = developCpu(s.cfa.data(), s.info, s.meta, g);

    // Local contrast across the edge: max minus min of the center row.
    auto rowExtrema = [&](const ImageF& img, uint32_t y, float& lo, float& hi) {
        lo = hi = img.rgb[(size_t(y) * w) * 3 + 1];
        for (uint32_t x = 0; x < w; ++x) {
            const float v = img.rgb[(size_t(y) * w + x) * 3 + 1];
            lo = std::min(lo, v);
            hi = std::max(hi, v);
        }
    };
    float lo0, hi0, lo1, hi1;
    rowExtrema(plain, h / 2, lo0, hi0);
    rowExtrema(sharp, h / 2, lo1, hi1);
    CHECK(hi1 - lo1 > (hi0 - lo0) + 0.01f);   // edge contrast grew
    // The overshoot directions: bright side brighter, dark side darker.
    CHECK(hi1 > hi0 + 0.005f);
    CHECK(lo1 < lo0 - 0.005f);

    // Flat interiors untouched: columns 0-4 (left) and 11-15 (right) are far
    // from the edge; their pixels must be exactly equal.
    for (uint32_t y = 0; y < h; ++y) {
        for (uint32_t x = 0; x <= 4; ++x) {
            const size_t i = (size_t(y) * w + x) * 3;
            CHECK(sharp.rgb[i + 0] == plain.rgb[i + 0]);
            CHECK(sharp.rgb[i + 1] == plain.rgb[i + 1]);
            CHECK(sharp.rgb[i + 2] == plain.rgb[i + 2]);
        }
        for (uint32_t x = 11; x < w; ++x) {
            const size_t i = (size_t(y) * w + x) * 3;
            CHECK(sharp.rgb[i + 0] == plain.rgb[i + 0]);
            CHECK(sharp.rgb[i + 1] == plain.rgb[i + 1]);
            CHECK(sharp.rgb[i + 2] == plain.rgb[i + 2]);
        }
    }

    // Negative sharpness softens: the edge ramp flattens toward its local
    // mean. The row-extrema range cannot shrink (the flat interiors pin
    // it), so the right metric is the local delta ACROSS the ramp: the
    // bright-side ramp pixel minus the dark-side ramp pixel.
    Grade soft; soft.sharpness = -100.0f;
    auto softImg = developCpu(s.cfa.data(), s.info, s.meta, soft);
    const uint32_t row = h / 2;
    auto rampDelta = [&](const ImageF& img) {
        // The demosaic ramp: column 7 blends left/right (dark side of the
        // boundary), column 8 blends right/left (bright side).
        return img.rgb[(size_t(row) * w + 8) * 3 + 1]
             - img.rgb[(size_t(row) * w + 7) * 3 + 1];
    };
    CHECK(rampDelta(softImg) < rampDelta(plain) - 0.005f);
}

TEST_CASE("sharpness_shifts_luma_only_no_chroma_shift") {
    // The unsharp mask adds the SAME delta to r, g and b, so channel
    // DIFFERENCES are preserved exactly (no chroma halos, hue preserved).
    auto s = syntheticEdgeFixture();

    Grade g; g.sharpness = 80.0f;
    auto plain = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    auto sharp = developCpu(s.cfa.data(), s.info, s.meta, g);
    for (size_t i = 0; i < plain.rgb.size(); i += 3) {
        const float d0 = plain.rgb[i + 0] - plain.rgb[i + 1];
        const float d1 = sharp.rgb[i + 0] - sharp.rgb[i + 1];
        CHECK(std::abs(d0 - d1) < 1e-6f);
        const float e0 = plain.rgb[i + 2] - plain.rgb[i + 1];
        const float e1 = sharp.rgb[i + 2] - sharp.rgb[i + 1];
        CHECK(std::abs(e0 - e1) < 1e-6f);
    }
}

TEST_CASE("detail_moves_fine_texture_at_a_smaller_scale") {
    // COL-15: Detail is a SECOND unsharp pass at a smaller radius (0.75 px
    // vs sharpness's 1.5 px) — its own control, not a duplicate. The scale
    // separation shows up in the HALO EXTENT around an edge, not in the
    // total delta: for Gaussian high-pass kernels a wider radius always
    // responds at least as strongly at every frequency, so "detail moves
    // the texture more" is not the right signature. What separates the
    // scales is how FAR from the edge the effect reaches. The kernels'
    // second-neighbor taps expose it: at radius 1.5 the c1 tap weight is
    // exp(-2/1.5^2) = 0.411, at radius 0.75 it is exp(-2/0.75^2) = 0.029 —
    // so sharpness bleeds visibly into the 2-px neighborhood while detail
    // is confined to the immediate 1-px ramp.
    auto s = syntheticEdgeFixture();
    const uint32_t w = s.info.width, h = s.info.height;

    auto plain = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    Grade gd; gd.detail = 100.0f;
    auto detailed = developCpu(s.cfa.data(), s.info, s.meta, gd);
    Grade gs; gs.sharpness = 100.0f;
    auto sharpened = developCpu(s.cfa.data(), s.info, s.meta, gs);

    // Per-pixel absolute delta from the neutral render, green channel of
    // the center row.
    const uint32_t row = h / 2;
    auto rowDelta = [&](const ImageF& b) {
        double sum = 0;
        for (uint32_t x = 0; x < w; ++x) {
            const size_t i = (size_t(row) * w + x) * 3 + 1;
            sum += std::abs(double(plain.rgb[i]) - double(b.rgb[i]));
        }
        return sum;
    };
    const double dDetail = rowDelta(detailed);
    const double dSharp = rowDelta(sharpened);
    CHECK(dDetail > 0.0);                       // detail really applies
    CHECK(dSharp > 0.0);                       // sharpness really applies

    // The scale separation: the halo's REACH. The demosaic ramp is ~2 px
    // wide (green at column 8, red/blue ramping at column 7), so the
    // immediate neighborhood responds to both kernels. One step further
    // out — columns 5 and 10 — only the wide kernel's second-neighbor tap
    // (weight 0.411 at radius 1.5 vs 0.029 at radius 0.75) still reaches:
    // sharpness's halo there is ~8x detail's.
    const size_t i5 = (size_t(row) * w + 5) * 3 + 1;
    const size_t i10 = (size_t(row) * w + 10) * 3 + 1;
    const double haloSharp = std::abs(double(plain.rgb[i5]) - double(sharpened.rgb[i5]))
                           + std::abs(double(plain.rgb[i10]) - double(sharpened.rgb[i10]));
    const double haloDetail = std::abs(double(plain.rgb[i5]) - double(detailed.rgb[i5]))
                            + std::abs(double(plain.rgb[i10]) - double(detailed.rgb[i10]));
    CHECK(haloSharp > 0.003);                   // the wide kernel reaches out
    CHECK(haloDetail < haloSharp * 0.25);       // the fine kernel does not

    // And the two controls are INDEPENDENT: detail alone (sharpness 0)
    // moves the edge neighborhood, proving it is its own stage.
    CHECK(dDetail > 0.01);
}

TEST_CASE("tonemap_off_is_bit_identical_passthrough") {
    // tonemap = 0 (the default) must be an exact passthrough: same FNV-1a
    // hash as the pre-tonemapping pipeline on a graded fixture, and a
    // default Grade must equal an explicitly neutral one.
    auto s = syntheticFlat(CfaPattern::RGGB, 0.55f, 0.30f, 0.12f);
    Grade g;
    g.exposureEv = 0.7f;
    g.highlights = -35.0f;
    g.asShot = false;
    g.tempK = 7200.0f;
    g.tint = 12.0f;
    g.tonemap = 0;
    auto a = developCpu(s.cfa.data(), s.info, s.meta, g);
    auto b = developCpu(s.cfa.data(), s.info, s.meta, neutralToneGrade());
    // Same graded fixture as golden test B but tonemap explicitly 0: the
    // hash must equal the captured pre-tonemapping value.
    CHECK(fnv1a(a) == 0x8eba0c3dda26cd83ULL);
    // Default Grade vs explicitly-neutral Grade: bit identical.
    auto c = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    auto d = developCpu(s.cfa.data(), s.info, s.meta, neutralToneGrade());
    CHECK(fnv1a(c) == fnv1a(d));
}

TEST_CASE("aces_tonemap_maps_known_inputs_to_known_outputs") {
    // ACES (tonemap 1): the Narkowicz 2015 fit. Fixture values computed in
    // float32 from y = x(2.51x + 0.03) / (x(2.43x + 0.59) + 0.14), clamped
    // to [0,1]:
    //   0.18 -> 0.26689893   (midgray anchor)
    //   1.00 -> 0.80379748   (1.0 anchor)
    //   4.00 -> 0.97341710   (4.0 anchor, deep highlight compression)
    // A flat patch developed with tonemap = 1 lands on the anchor (the
    // develop pipeline is the identity for a linear flat patch: normalize
    // -> identity matrix -> no grade).
    auto s = syntheticFlat(CfaPattern::RGGB, 0.18f, 0.18f, 0.18f);
    Grade g; g.tonemap = 1;
    auto img = developCpu(s.cfa.data(), s.info, s.meta, g);
    // The fixture quantizes: 0.18 * 959 + 0.5 rounds to code 172, which
    // develops to 172/959 = 0.17935349 (not exactly 0.18), so the anchor is
    // the fit evaluated at the ACTUAL developed value.
    CHECK(std::abs(centerMean(img, 1) - 0.26581848f) < 1e-4f);

    Synthetic s1 = syntheticFlat(CfaPattern::RGGB, 1.0f, 1.0f, 1.0f);
    Grade g1; g1.tonemap = 1;
    auto img1 = developCpu(s1.cfa.data(), s1.info, s1.meta, g1);
    CHECK(std::abs(centerMean(img1, 1) - 0.80379747f) < 1e-4f);

    Synthetic s4 = syntheticFlat(CfaPattern::RGGB, 0.25f, 0.25f, 0.25f);
    Grade g4; g4.tonemap = 1; g4.exposureEv = 4.0f;  // 0.25 * 16 = 4.0
    auto img4 = developCpu(s4.cfa.data(), s4.info, s4.meta, g4);
    // Quantized fixture: 239/959 * 16 = 3.98748697 (not exactly 4.0).
    CHECK(std::abs(centerMean(img4, 1) - 0.97323133f) < 1e-4f);
}

TEST_CASE("agx_tonemap_maps_known_inputs_to_known_outputs") {
    // AgX (tonemap 2): 2022 Filmic AgX essential fit (Sobotka), minimal
    // implementation constants, Punchy look. This is the BYTE-IDENTICAL
    // pin for the pre-look-variants path: value 2 keeps meaning "AgX
    // Punchy" and renders exactly as before the tonemap 3/4/5 variants
    // existed (the look table's legacy Punchy entry reproduces the old
    // luma-before-power evaluation order bit-for-bit; also pinned by the
    // hash comparison run at implementation time — see the commit body).
    // Fixture values computed in float64 through the full minimal pipeline
    // (inset matrix, log2 encode clamped to [-12.47393, 4.026069] EV
    // around 0.18, 6th-order contrast polynomial clamped to [0,1], Punchy
    // power 1.35 / sat 1.4, outset matrix, gamma 2.2), evaluated at the
    // ACTUAL developed values (the fixtures quantize: 0.18 -> 172/959,
    // 0.25*16 -> 239/959*16):
    //   0.18 -> 0.45270696   (midgray anchor)
    //   1.00 -> 0.85659844   (1.0 anchor)
    //   4.00 -> 0.99535261   (4.0 anchor; AgX compresses highlights harder
    //                          than ACES at the top of the range)
    auto s = syntheticFlat(CfaPattern::RGGB, 0.18f, 0.18f, 0.18f);
    Grade g; g.tonemap = 2;
    auto img = developCpu(s.cfa.data(), s.info, s.meta, g);
    CHECK(std::abs(centerMean(img, 1) - 0.45270696f) < 1e-4f);

    Synthetic s1 = syntheticFlat(CfaPattern::RGGB, 1.0f, 1.0f, 1.0f);
    Grade g1; g1.tonemap = 2;
    auto img1 = developCpu(s1.cfa.data(), s1.info, s1.meta, g1);
    CHECK(std::abs(centerMean(img1, 1) - 0.85659844f) < 1e-4f);

    Synthetic s4 = syntheticFlat(CfaPattern::RGGB, 0.25f, 0.25f, 0.25f);
    Grade g4; g4.tonemap = 2; g4.exposureEv = 4.0f;  // 0.25 * 16 = 4.0
    auto img4 = developCpu(s4.cfa.data(), s4.info, s4.meta, g4);
    CHECK(std::abs(centerMean(img4, 1) - 0.99535261f) < 1e-4f);
}

TEST_CASE("agx_look_variants_map_known_inputs_to_known_outputs") {
    // AgX look variants (tonemap 3/4/5): the SAME essential fit (inset,
    // log2 encode, 6th-order contrast, outset, gamma 2.2) with the look
    // slot between sigmoid and outset switched:
    //   3 Golden    — Sobotka config.ocio "Golden": slope (1, 0.9, 0.5),
    //                 power 0.8, sat 1.3 (ASC-CDL order, luma post-power).
    //   4 Greyscale — Blender "AgX - Greyscale" BT.2020 luma weights
    //                 (0.2589235355689848, 0.6104985346066525,
    //                 0.13057792982436284), sat 0.
    //   5 Base      — identity look ("AgX Base" / iolite AGX_LOOK 0).
    // Fixture values computed in float64 through the full pipeline at the
    // ACTUAL developed values (the fixtures quantize: 0.18 -> 172/959,
    // 0.25*16 -> 239/959*16), same convention as the tonemap-2 anchors:
    //   Golden:    0.18 -> 0.53750004, 1.00 -> 0.75518051, 4.00 -> 0.81849836
    //   Greyscale: 0.18 -> 0.58930912, 1.00 -> 0.90143310, 4.00 -> 0.99687866
    //   Base:      0.18 -> 0.58930912, 1.00 -> 0.90143310, 4.00 -> 0.99687866
    // (Base and Greyscale agree on NEUTRAL patches — identity vs luma of a
    // neutral is the same value; they differ on saturated colors, pinned
    // below. Golden shifts neutrals warm BY DESIGN: its G/B slope 0.9/0.5
    // is Sobotka's own golden tint.)
    auto s = syntheticFlat(CfaPattern::RGGB, 0.18f, 0.18f, 0.18f);
    Grade gg; gg.tonemap = 3;
    auto imgG = developCpu(s.cfa.data(), s.info, s.meta, gg);
    CHECK(std::abs(centerMean(imgG, 1) - 0.53750004f) < 1e-4f);

    Grade gy; gy.tonemap = 4;
    auto imgY = developCpu(s.cfa.data(), s.info, s.meta, gy);
    CHECK(std::abs(centerMean(imgY, 1) - 0.58930912f) < 1e-4f);

    Grade gb; gb.tonemap = 5;
    auto imgB = developCpu(s.cfa.data(), s.info, s.meta, gb);
    CHECK(std::abs(centerMean(imgB, 1) - 0.58930912f) < 1e-4f);

    // 1.0 anchor (quantized fixture develops to 959/959 = 1.0 exactly).
    Synthetic s1 = syntheticFlat(CfaPattern::RGGB, 1.0f, 1.0f, 1.0f);
    Grade g1; g1.tonemap = 3;
    auto img1 = developCpu(s1.cfa.data(), s1.info, s1.meta, g1);
    CHECK(std::abs(centerMean(img1, 1) - 0.75518051f) < 1e-4f);

    // 4.0 anchor via exposure push (same trick as the tonemap-2 test).
    Synthetic s4 = syntheticFlat(CfaPattern::RGGB, 0.25f, 0.25f, 0.25f);
    Grade g4; g4.tonemap = 4; g4.exposureEv = 4.0f;
    auto img4 = developCpu(s4.cfa.data(), s4.info, s4.meta, g4);
    CHECK(std::abs(centerMean(img4, 1) - 0.99687866f) < 1e-4f);
}

TEST_CASE("agx_look_variants_are_distinct_on_saturated_input") {
    // The variants must be REAL: on the same above-1.0 saturated input every
    // look produces a DIFFERENT result. The fixture keeps every CFA code
    // BELOW white (1023) — codes above white are clipped back by stage-3
    // highlight reconstruction, which would destroy the R level — and lifts
    // +1 EV instead: codes (639, 447, 207) -> linear (575/959, 383/959,
    // 143/959), x2 = (1.1992, 0.7987, 0.2982) at the tonemap stage (R above
    // 1.0, saturated). Float64 reference values at that exact input:
    //   punchy    -> (0.89974911, 0.81303184, 0.61062592)
    //   golden    -> (1.00000000, 0.73270642, 0.06547146)
    //   greyscale -> (0.87232098, 0.87232098, 0.87232098)  (equal RGB)
    //   base      -> (0.91964460, 0.87176837, 0.75289837)
    // Golden hits the display-box clamp on R and crushes B (slope 0.5);
    // greyscale collapses to equal channels by construction.
    auto s = syntheticFlat(CfaPattern::RGGB, 0.6f, 0.4f, 0.15f, 16, 16);
    float out[4][3] = {};
    for (int mode = 2; mode <= 5; ++mode) {
        Grade g; g.tonemap = mode; g.exposureEv = 1.0f;
        auto img = developCpu(s.cfa.data(), s.info, s.meta, g);
        for (int c = 0; c < 3; ++c)
            out[mode - 2][c] = centerMean(img, c);
    }
    // Greyscale: all three channels equal (it IS the luma).
    CHECK(std::abs(out[2][0] - out[2][1]) < 1e-6f);
    CHECK(std::abs(out[2][1] - out[2][2]) < 1e-6f);
    CHECK(std::abs(out[2][0] - 0.87232098f) < 1e-4f);
    // Anchor checks for the chroma-bearing looks (green channel: the one
    // that separates all four).
    CHECK(std::abs(out[0][1] - 0.81303184f) < 1e-4f); // punchy G
    CHECK(std::abs(out[1][1] - 0.73270642f) < 1e-4f); // golden G
    CHECK(std::abs(out[3][1] - 0.87176837f) < 1e-4f); // base G
    // And all four G values pairwise distinct: the looks are real variants.
    // (Tightest pair is greyscale vs base at ~5.5e-4 apart.)
    for (int i = 0; i < 4; ++i)
        for (int j = i + 1; j < 4; ++j)
            CHECK(std::abs(out[i][1] - out[j][1]) > 1e-4f);
}

TEST_CASE("agx_look_variants_monotone_and_neutral_preserving") {
    // Every look must be monotone over the scene range (brighter in never
    // maps darker out) and the Greyscale/Base looks must map a neutral
    // pixel to a neutral pixel. Punchy's legacy order is pinned by the
    // byte-identical test; Golden deliberately tints neutrals (its slope
    // is not 1/1/1 — Sobotka's golden tint), so the neutral-preservation
    // check applies to the looks whose slope is identity: 2/4/5.
    Synthetic s = syntheticFlat(CfaPattern::RGGB, 0.05f, 0.05f, 0.05f);
    for (int mode = 2; mode <= 5; ++mode) {
        float prev = -1.0f;
        for (int k = 0; k <= 8; ++k) {
            Grade g; g.tonemap = mode; g.exposureEv = float(k);
            auto img = developCpu(s.cfa.data(), s.info, s.meta, g);
            const float v = centerMean(img, 1);
            if (k > 0)
                CHECK(v >= prev - 1e-6f);
            prev = v;
        }
        CHECK(prev <= 1.0f); // stays in the display box at 12.8 linear
    }
    // Neutral in, neutral out for the identity-slope looks (2/4/5): the
    // three channels of a developed gray patch stay equal.
    Synthetic sn = syntheticFlat(CfaPattern::RGGB, 0.18f, 0.18f, 0.18f);
    for (int mode : {2, 4, 5}) {
        Grade g; g.tonemap = mode;
        auto img = developCpu(sn.cfa.data(), sn.info, sn.meta, g);
        const float r = centerMean(img, 0), gg = centerMean(img, 1), b = centerMean(img, 2);
        CHECK(std::abs(r - gg) < 1e-6f);
        CHECK(std::abs(gg - b) < 1e-6f);
    }
    // Golden is the honest exception: its blue slope 0.5 must visibly tint
    // a neutral warm (pinned as a positive check, not an accident).
    Grade ggold; ggold.tonemap = 3;
    auto imgGold = developCpu(sn.cfa.data(), sn.info, sn.meta, ggold);
    CHECK(centerMean(imgGold, 0) > centerMean(imgGold, 2));
}

TEST_CASE("agx_look_selection_changes_only_the_look_slot") {
    // The encode/outset scaffolding is shared: for a NEUTRAL patch, Base
    // (5) output must equal what the encode+outset produce with NO look
    // at all. We can't call the internals directly, so pin the invariant
    // structurally: Base(5) and Greyscale(4) agree on neutrals (both are
    // the untouched encode value — Greyscale takes its luma, Base passes
    // channels through, and for a neutral those are the same number),
    // while Punchy(2)/Golden(3) differ. This proves 4/5 exercise the same
    // sigmoid/outset as 2 (same scaffolding, different look slot content).
    Synthetic sn = syntheticFlat(CfaPattern::RGGB, 0.18f, 0.18f, 0.18f);
    float vals[4] = {};
    for (int mode = 2; mode <= 5; ++mode) {
        Grade g; g.tonemap = mode;
        auto img = developCpu(sn.cfa.data(), sn.info, sn.meta, g);
        vals[mode - 2] = centerMean(img, 1);
    }
    CHECK(std::abs(vals[3] - vals[2]) < 1e-7f); // base == greyscale (neutral)
    CHECK(std::abs(vals[0] - vals[3]) > 1e-3f); // punchy differs
    CHECK(std::abs(vals[1] - vals[3]) > 1e-3f); // golden differs
}

TEST_CASE("tonemap_curves_are_monotone_over_scene_range") {
    // Both fits must be monotone over the useful scene range: a brighter
    // input never maps darker. Sampled through the develop path with
    // exposure pushes on a flat patch (0.05 * 2^k, k = 0..8 -> 0.05..12.8).
    Synthetic s = syntheticFlat(CfaPattern::RGGB, 0.05f, 0.05f, 0.05f);
    float prevA = -1.0f, prevX = -1.0f;
    for (int k = 0; k <= 8; ++k) {
        const float ev = float(k);
        Grade ga; ga.tonemap = 1; ga.exposureEv = ev;
        Grade gx; gx.tonemap = 2; gx.exposureEv = ev;
        auto a = developCpu(s.cfa.data(), s.info, s.meta, ga);
        auto x = developCpu(s.cfa.data(), s.info, s.meta, gx);
        const float va = centerMean(a, 1);
        const float vx = centerMean(x, 1);
        if (k > 0) {
            CHECK(va >= prevA - 1e-6f);      // ACES monotone
            CHECK(vx >= prevX - 1e-6f);      // AgX monotone
        }
        prevA = va;
        prevX = vx;
    }
    // Both compress: the top of the range (0.05 * 2^8 = 12.8 linear) maps
    // at or below 1.0 — ACES saturates to exactly 1.0 there (the fit clamps
    // to the display box; y(12.8) > 1), AgX stays below. Both must stay
    // within the box.
    CHECK(prevA <= 1.0f);
    CHECK(prevX < 1.0f);
    // And both brighten midtones relative to the off state (the point of a
    // display curve): 0.05*2^1 = 0.1 linear maps above 0.1.
    Grade g1; g1.tonemap = 1; g1.exposureEv = 1.0f;
    Grade g2; g2.tonemap = 2; g2.exposureEv = 1.0f;
    auto a1 = developCpu(s.cfa.data(), s.info, s.meta, g1);
    auto x1 = developCpu(s.cfa.data(), s.info, s.meta, g2);
    CHECK(centerMean(a1, 1) > 0.1f);
    CHECK(centerMean(x1, 1) > 0.1f);
}

TEST_CASE("frame_dynamic_levels_win_over_container") {
    // Owner request 2026-11-11 section 3: a frame that carries dynamic
    // black/white levels must be developed with THOSE levels, not the
    // container's. Build a flat patch encoded against the FRAME's levels
    // (black 100, white 2000) while the container meta stays at the
    // fixture defaults (64/1023): only the frame-preferred path can
    // decode it back to the intended linear value.
    Synthetic s = syntheticFlat(CfaPattern::RGGB, 0.25f, 0.25f, 0.25f);
    const int32_t frameBlack = 100;
    const int32_t frameWhite = 2000;
    for (size_t i = 0; i < s.cfa.size(); ++i)
        s.cfa[i] = static_cast<uint16_t>(
            frameBlack + 0.25f * (frameWhite - frameBlack) + 0.5f);
    s.info.dynamicBlack[0] = s.info.dynamicBlack[1] = frameBlack;
    s.info.dynamicBlack[2] = s.info.dynamicBlack[3] = frameBlack;
    s.info.dynamicWhite = frameWhite;

    auto img = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    auto r = centerMean(img, 0);
    CHECK(std::abs(r - 0.25f) < 1e-3f);
}

TEST_CASE("frame_levels_fall_back_to_container_when_missing") {
    // The FrameInfo sentinel (-1) means "this frame did not carry a
    // level": the container RawMeta values must be used. A synthetic
    // patch encoded against the container levels (64/1023) decodes
    // correctly with the sentinels in place.
    Synthetic s = syntheticFlat(CfaPattern::RGGB, 0.25f, 0.25f, 0.25f);
    // Sentinels are already the FrameInfo default; state them for the test.
    for (int i = 0; i < 4; ++i)
        REQUIRE(s.info.dynamicBlack[i] == -1);
    REQUIRE(s.info.dynamicWhite == -1);

    auto img = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    auto r = centerMean(img, 0);
    CHECK(std::abs(r - 0.25f) < 1e-3f);

    // And the same patch against the frame-preferred path with the
    // FRAME's levels would read the wrong value — proving the fallback
    // test above exercises the container path, not a coincidence.
    s.info.dynamicBlack[0] = s.info.dynamicBlack[1] = 100;
    s.info.dynamicBlack[2] = s.info.dynamicBlack[3] = 100;
    s.info.dynamicWhite = 2000;
    auto wrong = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    CHECK(std::abs(centerMean(wrong, 0) - 0.25f) > 1e-3f);
}

TEST_CASE("frame_levels_reject_white_at_or_below_black") {
    // Source::frameInfo drops a dynamic white at or below the frame's
    // black back to the sentinel; developCpu must therefore fall back to
    // the container white for such a frame. Simulate that guarded frame
    // directly: black valid, white sentinel.
    Synthetic s = syntheticFlat(CfaPattern::RGGB, 0.25f, 0.25f, 0.25f);
    s.info.dynamicBlack[0] = s.info.dynamicBlack[1] = 64;
    s.info.dynamicBlack[2] = s.info.dynamicBlack[3] = 64;
    s.info.dynamicWhite = -1; // dropped by the validity gate

    auto img = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
    auto r = centerMean(img, 0);
    // Container white 1023 with frame black 64 (equal here) still decodes
    // the patch correctly.
    CHECK(std::abs(r - 0.25f) < 1e-3f);
}

// ---- M1: row-parallel develop, serial-vs-parallel byte-exactness ----
// The parallelized stages (demosaic, stage 1, stage 2, stages 9-14,
// tonemap ACES/AgX) must produce output BIT-IDENTICAL to the serial
// loop: parallelism changes only WHICH thread computes each output
// element, never the math. These tests force the serial path with
// setParallelForcedSerial and compare whole buffers with memcmp.

namespace {

// Whole-buffer byte equality (size + every float byte).
bool byteEqual(const ImageF& a, const ImageF& b) {
    return a.w == b.w && a.h == b.h && a.rgb.size() == b.rgb.size()
        && std::memcmp(a.rgb.data(), b.rgb.data(),
                       a.rgb.size() * sizeof(float)) == 0;
}

// developCpu with the pool forced to the serial path (restores the
// toggle before returning so a CHECK failure cannot poison the next
// case).
ImageF developSerial(const uint16_t* cfa, const FrameInfo& info,
                     const RawMeta& meta, const Grade& grade,
                     const Lut* lut = nullptr,
                     const CompiledLutBinding* binding = nullptr) {
    const bool prev = setParallelForcedSerial(true);
    ImageF img = developCpu(cfa, info, meta, grade, lut, binding);
    setParallelForcedSerial(prev);
    return img;
}

} // namespace

TEST_CASE("parallel_stages_are_byte_identical_to_serial") {
    // Every parallelized stage in isolation. The edge fixture feeds the
    // demosaic real neighborhoods; the flat fixtures exercise stages 1/2
    // and the tone stages on distinct values.
    const bool prev = setParallelForcedSerial(false);

    // demosaicBilinear alone, every CFA pattern, with a non-trivial CFA
    // (the edge fixture's values, re-encoded as float CFA).
    for (auto p : {CfaPattern::RGGB, CfaPattern::GRBG, CfaPattern::GBRG, CfaPattern::BGGR}) {
        Synthetic s = syntheticEdgeFixture();
        s.info.cfa = p;
        auto img = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
        // demosaicBilinear is exposed for tests (Develop.h): run it
        // directly on the normalized CFA. Rebuild the float CFA the same
        // way stage 1 does (the fixture has black 0 / white 1000).
        std::vector<float> cfa(s.cfa.size());
        for (size_t i = 0; i < s.cfa.size(); ++i)
            cfa[i] = static_cast<float>(s.cfa[i]) / 1000.0f;
        const bool prevD = setParallelForcedSerial(true);
        ImageF dSer = demosaicBilinear(cfa, s.info.width, s.info.height, p);
        setParallelForcedSerial(prevD);
        ImageF dPar = demosaicBilinear(cfa, s.info.width, s.info.height, p);
        CHECK(byteEqual(dSer, dPar));
        // And the demosaic output must match developCpu's stage-5 input
        // shape: same dims.
        REQUIRE(dPar.w == img.w);
        REQUIRE(dPar.h == img.h);
    }

    // tonemapFrame alone: ACES and every AgX look, on a graded (non-flat
    // per-channel) image so the look slots see distinct channels.
    Synthetic s = syntheticFlat(CfaPattern::RGGB, 0.55f, 0.30f, 0.12f, 32, 32);
    for (int mode = 0; mode <= 5; ++mode) {
        ImageF a = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
        ImageF b = a;
        const bool prevT = setParallelForcedSerial(true);
        tonemapFrame(a, mode);
        setParallelForcedSerial(prevT);
        tonemapFrame(b, mode);
        CHECK(byteEqual(a, b));
    }

    setParallelForcedSerial(prev);
}

TEST_CASE("develop_cpu_serial_vs_parallel_all_grade_permutations") {
    // Full developCpu, serial vs parallel, over the grade permutations the
    // existing suite covers: every CFA pattern, the golden-hash grades,
    // lens shading on/off, highlight reconstruction on/off, every tone
    // slider active, the wheel/split/saturation stages, sharpness/detail,
    // and every tonemap mode. Reuses the suite's fixtures — no new ones.
    const bool prev = setParallelForcedSerial(false);

    // Helper: develop the same fixture serial and parallel, require byte
    // equality.
    const auto checkByteIdentical = [&](const Synthetic& s, const Grade& g,
                                        const Lut* lut = nullptr,
                                        const CompiledLutBinding* binding = nullptr) {
        ImageF par = developCpu(s.cfa.data(), s.info, s.meta, g, lut, binding);
        ImageF ser = developSerial(s.cfa.data(), s.info, s.meta, g, lut, binding);
        INFO("grade permutation mismatch");
        CHECK(byteEqual(ser, par));
    };

    // All four CFA patterns, default grade.
    for (auto p : {CfaPattern::RGGB, CfaPattern::GRBG, CfaPattern::GBRG, CfaPattern::BGGR}) {
        Synthetic s = syntheticFlat(p, 0.18f, 0.18f, 0.18f);
        checkByteIdentical(s, Grade{});
    }

    // Golden fixture A: default grade, 0.18 flat.
    {
        Synthetic s = syntheticFlat(CfaPattern::RGGB, 0.18f, 0.18f, 0.18f);
        ImageF par = developCpu(s.cfa.data(), s.info, s.meta, Grade{});
        ImageF ser = developSerial(s.cfa.data(), s.info, s.meta, Grade{});
        CHECK(fnv1a(par) == 0x88593750a9564183ULL);
        CHECK(byteEqual(ser, par));
    }

    // Golden fixture B: the four original controls active, manual WB.
    {
        Synthetic s = syntheticFlat(CfaPattern::RGGB, 0.55f, 0.30f, 0.12f);
        Grade g;
        g.exposureEv = 0.7f;
        g.highlights = -35.0f;
        g.tempK = 7200.0f;
        g.tint = 12.0f;
        g.asShot = false;
        ImageF par = developCpu(s.cfa.data(), s.info, s.meta, g);
        ImageF ser = developSerial(s.cfa.data(), s.info, s.meta, g);
        CHECK(fnv1a(par) == 0x8eba0c3dda26cd83ULL);
        CHECK(byteEqual(ser, par));
    }

    // Golden fixture C: exposure + heavy highlights recovery.
    {
        Synthetic s = syntheticFlat(CfaPattern::RGGB, 0.95f, 0.95f, 0.95f);
        Grade g;
        g.exposureEv = 2.1f;
        g.highlights = -55.0f;
        ImageF par = developCpu(s.cfa.data(), s.info, s.meta, g);
        ImageF ser = developSerial(s.cfa.data(), s.info, s.meta, g);
        CHECK(fnv1a(par) == 0x9f2df16e2924cd83ULL);  // round 3 re-baseline (see fixture C above)
        CHECK(byteEqual(ser, par));
    }

    // Lens shading ON (stage 2 active) vs OFF (keepVignetting false):
    // reuse the shading fixture's geometry inline.
    {
        Synthetic s = syntheticFlat(CfaPattern::RGGB, 0.5f, 0.5f, 0.5f, 16, 16);
        const uint32_t sw = 17, sh = 13;
        s.meta.shadingW = sw;
        s.meta.shadingH = sh;
        s.meta.lensShading.assign(4 * sw * sh, 0.0f);
        for (uint32_t y = 0; y < sh; ++y)
            for (uint32_t x = 0; x < sw; ++x) {
                const float u = sw > 1 ? float(x) / float(sw - 1) : 0.5f;
                const float v = sh > 1 ? float(y) / float(sh - 1) : 0.5f;
                const float dx = u - 0.5f, dy = v - 0.5f;
                const float g = 1.0f / (1.0f - 0.4f * (dx * dx + dy * dy) / 0.5f);
                for (int plane = 0; plane < 4; ++plane)
                    s.meta.lensShading[plane * sw * sh + y * sw + x] = g;
            }
        checkByteIdentical(s, Grade{}); // keepVignetting true (default)

        Grade off;
        off.keepVignetting = false;
        checkByteIdentical(s, off);
    }

    // Highlight reconstruction on (default) and off, on the clipped
    // fixture (stage 3 is serial either way, but the surrounding parallel
    // stages must not disturb it).
    {
        const uint32_t w = 8, h = 8;
        Synthetic s;
        s.info.width = w; s.info.height = h; s.info.bitDepth = 16;
        s.info.cfa = CfaPattern::RGGB;
        s.info.activeArea = Rect{0, 0, int(w), int(h)};
        s.meta.black[0] = s.meta.black[1] = s.meta.black[2] = s.meta.black[3] = 0;
        s.meta.white = 1000;
        s.meta.wbGains[0] = s.meta.wbGains[1] = s.meta.wbGains[2] = 1.0f;
        s.meta.colorMatrix[0] = 1; s.meta.colorMatrix[4] = 1; s.meta.colorMatrix[8] = 1;
        s.cfa.assign(size_t(w) * h, 0);
        for (uint32_t y = 0; y < h; ++y)
            for (uint32_t x = 0; x < w; ++x) {
                const bool rSite = (y % 2 == 0) && (x % 2 == 0);
                s.cfa[size_t(y) * w + x] = rSite ? 1000 : 600;
            }
        checkByteIdentical(s, Grade{});

        Grade off;
        off.highlightReconstruction = false;
        checkByteIdentical(s, off);
    }

    // Every tone slider active at once (stages 9-14 all parallelized).
    {
        Synthetic s = syntheticFlat(CfaPattern::RGGB, 0.55f, 0.30f, 0.12f, 32, 32);
        Grade g;
        g.blackPoint = -20.0f;
        g.whitePoint = 15.0f;
        g.shadows = 30.0f;
        g.midtones = -25.0f;
        g.contrast = 40.0f;
        g.exposureEv = 0.7f;
        g.asShot = false;
        g.tempK = 7200.0f;
        g.tint = 12.0f;
        g.highlights = -35.0f;
        checkByteIdentical(s, g);
    }

    // Wheel + split tone + saturation (stages 15-20, serial by design —
    // but the frame around them must stay byte-exact).
    {
        Synthetic s = syntheticFlat(CfaPattern::RGGB, 0.4f, 0.4f, 0.4f, 32, 32);
        Grade g;
        g.wheelShadowX = 1.0f;
        g.wheelMidY = -0.5f;
        g.wheelHighX = 0.5f;
        g.splitShadowHue = 0.0f;
        g.splitHighlightHue = 240.0f;
        g.splitBalance = 50.0f;
        g.saturation = 40.0f;
        checkByteIdentical(s, g);
    }

    // Sharpness + detail (stages 21-22, serial spatial filters) with the
    // edge fixture — the parallel stages around them must not disturb.
    {
        Synthetic s = syntheticEdgeFixture();
        Grade g;
        g.sharpness = 100.0f;
        g.detail = 60.0f;
        checkByteIdentical(s, g);
    }

    // Every tonemap mode (stage 23 parallelized; mode 0 exercises the
    // tonemap-off passthrough).
    for (int mode = 0; mode <= 5; ++mode) {
        Synthetic s = syntheticFlat(CfaPattern::RGGB, 0.55f, 0.30f, 0.12f, 32, 32);
        Grade g;
        g.tonemap = mode;
        g.exposureEv = 0.7f;
        checkByteIdentical(s, g);
    }

    // A LUT + binding through the full pipeline (stage 24 stays serial —
    // Lut.cpp/Color.cpp are outside this mission's file boundary — but
    // the parallel stages before it must stay byte-exact). Reuse the
    // test_lut.cpp managed-binding shape: a 2-point identity-ish cube is
    // not needed; a nullptr LUT is the common path, so cover the LUT path
    // with the simplest honest fixture: nullptr LUT and binding (the
    // suite's dominant case) is already covered above; here pass a LUT
    // with strength 0 (exact passthrough) to prove the router's fast path
    // is also byte-exact.
    {
        Synthetic s = syntheticFlat(CfaPattern::RGGB, 0.55f, 0.30f, 0.12f);
        Lut lut;
        lut.n = 2;
        for (int k = 0; k < 2; ++k)
            for (int j = 0; j < 2; ++j)
                for (int i = 0; i < 2; ++i) {
                    lut.rgb.push_back(i / 1.0f);
                    lut.rgb.push_back(j / 1.0f);
                    lut.rgb.push_back(k / 1.0f);
                }
        Grade g;
        g.tonemap = 2;
        g.lutStrength = 0.0f; // exact passthrough
        checkByteIdentical(s, g, &lut, nullptr);
    }

    setParallelForcedSerial(prev);
}

TEST_CASE("parallel_pool_dispatch_covers_all_rows") {
    // The pool itself: with the parallel path active, a job must cover
    // every row exactly once (no gaps, no overlaps) — the byte-exactness
    // tests prove value equality on real fixtures; this pins the
    // partition arithmetic on synthetic ranges, including sizes that do
    // not divide evenly.
    const bool prev = setParallelForcedSerial(false);
    for (size_t rows : {size_t(0), size_t(1), size_t(2), size_t(3), size_t(5),
                        size_t(8), size_t(13), size_t(64), size_t(127)}) {
        std::vector<int> seen(rows, 0);
        parallelForRows(rows, [&](size_t b, size_t e) {
            for (size_t i = b; i < e; ++i)
                ++seen[i];
        });
        for (size_t i = 0; i < rows; ++i)
            REQUIRE(seen[i] == 1);
    }
    // Forced serial: the whole range arrives as one chunk on the caller.
    {
        const bool prevF = setParallelForcedSerial(true);
        int calls = 0;
        size_t b0 = 0, e0 = 0;
        parallelForRows(31, [&](size_t b, size_t e) {
            ++calls;
            b0 = b;
            e0 = e;
        });
        setParallelForcedSerial(prevF);
        CHECK(calls == 1);
        CHECK(b0 == 0);
        CHECK(e0 == 31);
    }
    setParallelForcedSerial(prev);
}

// ---- 2026-11-23: developLinear pixel math (docs/LINEAR_DNG_GAPS.md §7:
// "developLinear's pixel math — NOT pinned by any core test"). ----

TEST_CASE("develop_linear_flat_field_levels_wb_and_scaling") {
    // A flat CFA at black + half range demosaics to a uniform 0.5 in every
    // channel; stage 5 multiplies by 1/asShotNeutral, the tail scales by
    // 65535 with rounding and clamping. Nothing else may touch the pixels
    // (no shading even though a map is present, no matrix).
    const uint32_t w = 8, h = 6;
    FrameInfo info;
    info.width = w;
    info.height = h;
    info.bitDepth = 16;
    info.cfa = CfaPattern::RGGB;
    RawMeta meta;
    for (int i = 0; i < 4; ++i) meta.black[i] = 64;
    meta.white = 1088;                 // range 1024
    meta.asShotNeutral[0] = 1.0f;
    meta.asShotNeutral[1] = 1.0f;
    meta.asShotNeutral[2] = 2.0f;      // blue halves
    meta.colorMatrix[0] = 3.0f;        // must NOT be applied
    meta.shadingW = 2;                 // must NOT be applied
    meta.shadingH = 2;
    meta.lensShading.assign(2 * 2 * 4, 4.0f);
    std::vector<uint16_t> cfa(w * h, 64 + 512);

    const std::vector<uint16_t> out = developLinear(cfa.data(), info, meta);
    REQUIRE(out.size() == static_cast<size_t>(w) * h * 3);
    for (size_t p = 0; p < static_cast<size_t>(w) * h; ++p) {
        CHECK(out[p * 3 + 0] == 32768); // lround(0.5 * 65535)
        CHECK(out[p * 3 + 1] == 32768);
        CHECK(out[p * 3 + 2] == 16384); // lround(0.25 * 65535)
    }
}

TEST_CASE("develop_linear_frame_levels_win_and_clamp") {
    // Frame-preferred levels: dynamicBlack/dynamicWhite override the
    // container's; values above white clamp to 65535, below black to 0.
    const uint32_t w = 4, h = 4;
    FrameInfo info;
    info.width = w;
    info.height = h;
    info.bitDepth = 16;
    info.cfa = CfaPattern::GRBG;
    for (int i = 0; i < 4; ++i) info.dynamicBlack[i] = 100;
    info.dynamicWhite = 200;
    RawMeta meta;
    for (int i = 0; i < 4; ++i) meta.black[i] = 0;
    meta.white = 60000; // would give ~0 for these values if used

    std::vector<uint16_t> hi(w * h, 250); // above the frame white
    const std::vector<uint16_t> a = developLinear(hi.data(), info, meta);
    REQUIRE(a.size() == w * h * 3);
    for (uint16_t v : a) CHECK(v == 65535);

    std::vector<uint16_t> lo(w * h, 50);  // below the frame black
    const std::vector<uint16_t> b = developLinear(lo.data(), info, meta);
    for (uint16_t v : b) CHECK(v == 0);

    std::vector<uint16_t> mid(w * h, 150); // exactly half the frame range
    const std::vector<uint16_t> c = developLinear(mid.data(), info, meta);
    for (uint16_t v : c) CHECK(v == 32768);
}

TEST_CASE("develop_linear_rejects_empty_input") {
    FrameInfo info;
    info.width = 4;
    info.height = 4;
    RawMeta meta;
    CHECK(developLinear(nullptr, info, meta).empty());
    std::vector<uint16_t> cfa(16, 0);
    info.width = 0;
    CHECK(developLinear(cfa.data(), info, meta).empty());
}

TEST_CASE("stage3_caps_unclipped_rb_when_green_clips_first") {
    // Regression for pembe leke (magenta highlights): on real sensors green has
    // the lowest WB gain (1.0 vs R ~2.56, B ~1.98), so neutral highlights
    // between 1.0 and 2.56 clip G at white while R and B are still unclipped
    // above 1.0 post-WB. Stage 3 must cap R and B down to G's level so the
    // highlight stays neutral under Highlights -100 instead of going magenta.
    const uint32_t w = 16, h = 16;
    Synthetic s;
    s.info.width = w; s.info.height = h; s.info.bitDepth = 16;
    s.info.cfa = CfaPattern::RGGB;
    s.info.activeArea = Rect{0, 0, int(w), int(h)};
    for (int i = 0; i < 4; ++i) s.meta.black[i] = 64;
    s.meta.white = 1023;
    s.meta.asShotNeutral[0] = 1.0f / 2.56f;
    s.meta.asShotNeutral[1] = 1.0f;
    s.meta.asShotNeutral[2] = 1.0f / 1.98f;
    s.meta.wbGains[0] = 2.56f; s.meta.wbGains[1] = 1.0f; s.meta.wbGains[2] = 1.98f;
    s.meta.colorMatrix[0] = 1; s.meta.colorMatrix[4] = 1; s.meta.colorMatrix[8] = 1;

    // Neutral highlight at post-WB ~1.7: G clipped at 1023, R/B unclipped below white.
    s.cfa.assign(size_t(w) * h, 0);
    for (uint32_t y = 0; y < h; ++y)
        for (uint32_t x = 0; x < w; ++x) {
            const int r = y & 1, c = x & 1;
            uint16_t v = 1023; // G clipped
            if (r == 0 && c == 0) v = static_cast<uint16_t>(64 + 0.70f * 959); // R post-WB ~1.79
            if (r == 1 && c == 1) v = static_cast<uint16_t>(64 + 0.85f * 959); // B post-WB ~1.68
            s.cfa[size_t(y) * w + x] = v;
        }

    Grade on;
    on.highlights = -100.0f;
    on.highlightReconstruction = true;
    const ImageF imgOn = developCpu(s.cfa.data(), s.info, s.meta, on);
    const float rOn = centerMean(imgOn, 0), gOn = centerMean(imgOn, 1), bOn = centerMean(imgOn, 2);
    CHECK(std::abs(rOn - gOn) < 0.01f);
    CHECK(std::abs(bOn - gOn) < 0.01f);

    // Turning reconstruction off still preserves the raw magenta sensor clip.
    Grade off = on;
    off.highlightReconstruction = false;
    const ImageF imgOff = developCpu(s.cfa.data(), s.info, s.meta, off);
    // Relative form (2026-11-30): the local stage multiplies the whole pixel, so absolute channel differences
    // shrink with the brightness; the colour RATIO of the preserved sensor clip is what must survive.
    CHECK(centerMean(imgOff, 0) > centerMean(imgOff, 1) * 1.25f);
    CHECK(centerMean(imgOff, 2) > centerMean(imgOff, 1) * 1.2f);
}
