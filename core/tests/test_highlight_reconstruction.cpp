// test_highlight_reconstruction — highlights round 4 (2026-11-30): Recovery ON = highlight reconstruction on the CFA,
// before the demosaic (rawedit::reconstructHighlightsCfa, Develop.h), synthetic Bayer ground truth.
//
// Owner, wedding clip 261118_201435 at Highlights -100: the clipped LED string and lamp rim go pale cream / white while
// Lightroom keeps them saturated yellow; Recovery has a history of pink / salmon in clipped areas.
//
// The scene (resolution independent: every position is a fraction of the width) on an RGGB sensor whose as-shot
// neutral makes GREEN clip first (realistic):
//   - a warm lamp disc with 1-2 clipped channels (R+G clip, B never), a warm glow around it,
//   - 24 warm LED dots on the lamp rim (R+G clipped, B unclipped) with their own halo,
//   - a COOL clipped source (G+B clipped, R unclipped) in the same frame, far from the lamp,
//   - a fully clipped patch (all three channels),
//   - a neutral white curtain near the clip whose brightest folds clip GREEN ONLY (the classic magenta trap).
// Ground truth = the same scene rendered with a 4x higher white level (nothing clips), same pipeline.
// Assertions: warm-LED hue error (OKLCH) <= 5 deg, the cool source keeps its hue, no visible magenta/pink/salmon
// (OKLCH C > 0.05 in the 290..45 deg band where the truth is not; faint C 0.03..0.05 fringes <= 0.5%) anywhere in
// the clipped areas, the curtain folds stay neutral, fully clipped -> neutral or the neighbour's hue (never magenta),
// unclipped pixels outside a 1 px band bit-identical to Recovery OFF, the same numbers at two resolutions.
// The CPU/GPU parity of the GLSL twin is the host-GPU harness core/tests/hlr_gpu_parity.cpp
// (HlrHostGpuParityTest drives it with the shipped shader texts).

#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include <doctest.h>

#include <rawedit/Develop.h>
#include <rawedit/Source.h>

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <string>
#include <vector>

using namespace rawedit;

namespace {

constexpr float kBlack = 64.0f, kWhite = 16383.0f;
constexpr float kNeutral[3] = {0.55f, 1.0f, 0.70f};  // as-shot neutral: G clips first in WB space (R at 1.82, B at 1.43)
constexpr double kPi = 3.14159265358979323846;

enum Region : uint8_t { kWall = 0, kCurtain, kFold, kLamp, kLed, kCool, kFull };

// 0 inside, 1 outside, smooth across |d| < half (d = signed distance from the edge, in width units).
float edgeBlend(float d, float half) {
    const float t = std::min(std::max((d + half) / (2.0f * half), 0.0f), 1.0f);
    return t * t * (3.0f - 2.0f * t);
}

// Scene radiance after WB (equal channels = neutral). u = x / W, v = y / W.
struct Px { float c[3]; Region reg; };
Px sceneAt(float u, float v) {
    Px p;
    p.reg = kWall;
    float c[3] = {0.06f + 0.10f * u, 0.06f + 0.10f * u, 0.07f + 0.10f * u};
    // Curtain: right part, neutral, near the clip; the brightest fold crests clip green only (1.0 .. 1.06).
    if (u > 0.62f) {
        const float fold = 0.5f + 0.5f * std::sin(2.0f * float(kPi) * 9.0f * u + 2.0f * v);
        const float e = 0.80f + 0.26f * fold * fold * fold * fold;
        c[0] = c[1] = c[2] = e;
        p.reg = e >= 1.0f ? kFold : kCurtain;
    }
    // Warm lamp disc + glow.
    const float lx = 0.32f, ly = 0.27f, lr = 0.12f;
    const float rr = std::hypot(u - lx, v - ly) / lr;
    if (rr < 1.0f) {
        const float e = 2.2f * (1.0f - 0.55f * rr * rr) * (1.0f + 0.04f * std::sin(310.0f * u) * std::sin(270.0f * v));
        c[0] = e; c[1] = 0.80f * e; c[2] = 0.36f * e;
        p.reg = kLamp;
    } else {
        const float gl = std::exp(-((rr - 1.0f) / 0.25f) * ((rr - 1.0f) / 0.25f));
        c[0] += 0.9f * gl; c[1] += 0.72f * gl; c[2] += 0.32f * gl;
    }
    // LED dots on the rim (R+G clip, B unclipped: 0.5 * 0.7 = 0.35 in sensor units) with their halo.
    for (int i = 0; i < 24; ++i) {
        const float a = -2.8f + 3.4f * float(i) / 23.0f;
        const float d = std::hypot(u - (lx + lr * std::cos(a)), v - (ly + lr * std::sin(a)));
        if (d < 0.0035f) {
            c[0] = 5.2f; c[1] = 3.9f; c[2] = 0.50f;
            p.reg = kLed;
        } else {
            const float k = 0.25f * std::exp(-(d - 0.0035f) * (d - 0.0035f) / (2.0f * 0.003f * 0.003f));
            c[0] += k * 5.2f; c[1] += k * 3.9f; c[2] += k * 0.50f;
        }
    }
    // Cool source over the dark wall (G+B clip, R unclipped).
    const float cx = 0.50f, cy = 0.42f, cr = 0.045f;
    const float cd = std::hypot(u - cx, v - cy) / cr;
    {
        // Optics: the source edge is soft over ~0.3% of the width (a hard edge sampled by the Bayer grid fringes red /
        // blue even in the ground truth).
        const float gl = std::exp(-((std::max(cd, 1.0f) - 1.0f) / 0.35f) * ((std::max(cd, 1.0f) - 1.0f) / 0.35f));
        const float out[3] = {c[0] + 0.25f * gl, c[1] + 0.48f * gl, c[2] + 0.60f * gl};
        const float e = 2.6f * (1.0f - 0.4f * std::min(cd, 1.0f) * std::min(cd, 1.0f));
        const float in[3] = {0.42f * e, 0.80f * e, 1.0f * e};
        const float t = edgeBlend((cd - 1.0f) * cr, 0.0015f);
        for (int k = 0; k < 3; ++k) c[k] = in[k] + (out[k] - in[k]) * t;
        if (cd < 1.0f) p.reg = kCool;
    }
    // Fully clipped patch (all three channels), slightly warm white light, small warm halo.
    const float fx = 0.12f, fy = 0.48f, fr = 0.035f;
    const float fd = std::hypot(u - fx, v - fy) / fr;
    {
        const float gl = std::exp(-((std::max(fd, 1.0f) - 1.0f) / 0.4f) * ((std::max(fd, 1.0f) - 1.0f) / 0.4f));
        const float out[3] = {c[0] + 0.70f * gl, c[1] + 0.62f * gl, c[2] + 0.50f * gl};
        const float in[3] = {3.4f, 3.1f, 2.8f};
        const float t = edgeBlend((fd - 1.0f) * fr, 0.0015f);
        for (int k = 0; k < 3; ++k) c[k] = in[k] + (out[k] - in[k]) * t;
        if (fd < 1.0f) p.reg = kFull;
    }
    for (int k = 0; k < 3; ++k) p.c[k] = c[k];
    return p;
}

int siteColor(uint32_t x, uint32_t y) { return ((y & 1) == 0) ? ((x & 1) == 0 ? 0 : 1) : ((x & 1) == 0 ? 1 : 2); }

struct Frame {
    uint32_t w = 0, h = 0;
    std::vector<uint16_t> cfa;
    FrameInfo info;
    RawMeta meta;
    std::vector<uint8_t> clipped;  // per site, the scene really clips there
    std::vector<uint8_t> region;   // per pixel
};

// levelScale 1 = the sensor (clips at 1.0 in sensor units); K = white K x higher (nothing clips: the ground truth / K).
Frame makeFrame(uint32_t w, uint32_t h, float levelScale) {
    Frame f;
    f.w = w; f.h = h;
    f.info.width = w; f.info.height = h; f.info.bitDepth = 16; f.info.cfa = CfaPattern::RGGB;
    f.info.activeArea = Rect{0, 0, int(w), int(h)};
    for (int i = 0; i < 4; ++i) f.meta.black[i] = uint16_t(kBlack);
    f.meta.white = uint16_t(kWhite);
    for (int c = 0; c < 3; ++c) { f.meta.asShotNeutral[c] = kNeutral[c]; f.meta.wbGains[c] = 1.0f / kNeutral[c]; }
    f.meta.colorMatrix[0] = f.meta.colorMatrix[4] = f.meta.colorMatrix[8] = 1;
    f.meta.forwardMatrix[0] = f.meta.forwardMatrix[4] = f.meta.forwardMatrix[8] = 1;
    f.cfa.resize(size_t(w) * h);
    f.clipped.resize(size_t(w) * h);
    f.region.resize(size_t(w) * h);
    for (uint32_t y = 0; y < h; ++y)
        for (uint32_t x = 0; x < w; ++x) {
            const Px p = sceneAt((float(x) + 0.5f) / float(w), (float(y) + 0.5f) / float(w));
            const int c = siteColor(x, y);
            float norm = p.c[c] * kNeutral[c] / levelScale;
            norm = std::min(norm, 1.0f);
            f.cfa[size_t(y) * w + x] = uint16_t(kBlack + norm * (kWhite - kBlack) + 0.5f);
            f.region[size_t(y) * w + x] = p.reg;
        }
    // The pipeline's own clip flags (recoveryClipLevels: the measured plateau, a hair under the white level).
    const RecoveryClipLevels lv = recoveryClipLevels(f.cfa.data(), f.info, f.meta);
    for (uint32_t y = 0; y < h; ++y)
        for (uint32_t x = 0; x < w; ++x) {
            const size_t i = size_t(y) * w + x;
            const float norm = std::min(std::max((float(f.cfa[i]) - kBlack) / (kWhite - kBlack), 0.0f), 1.0f);
            f.clipped[i] = norm >= lv.threshold[siteColor(x, y)];
        }
    return f;
}

ImageF develop(const Frame& f, bool recovery, bool neutral, float highlights = 0.0f) {
    Grade g;
    g.highlightRecovery = recovery;
    g.highlightReconstruction = neutral;
    g.highlights = highlights;
    return developCpu(f.cfa.data(), f.info, f.meta, g);
}

struct Lch { double L, C, h; };
Lch oklch(double r, double g, double b) {
    const double l = std::cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b);
    const double m = std::cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b);
    const double s = std::cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b);
    const double a = 1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s;
    const double bb = 0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s;
    const double L = 0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s;
    double h = std::atan2(bb, a) * 180.0 / kPi;
    if (h < 0) h += 360.0;
    return {L, std::hypot(a, bb), h};
}
double hueDiff(double a, double b) {
    double d = std::fmod(std::fabs(a - b), 360.0);
    return d > 180.0 ? 360.0 - d : d;
}
// Magenta / pink / salmon band of OKLCH hue: 290 .. 360 .. 45 deg (red-orange starts ~45, yellow ~90-110).
bool magentaBand(double h) { return h >= 290.0 || h < 45.0; }

// Pixels whose 3x3 holds a clipped site of the given region (the reconstructed area) and whose truth is chromatic.
bool siteClippedNear(const Frame& f, uint32_t x, uint32_t y, int r) {
    for (int dy = -r; dy <= r; ++dy)
        for (int dx = -r; dx <= r; ++dx) {
            const int xx = int(x) + dx, yy = int(y) + dy;
            if (xx < 0 || yy < 0 || xx >= int(f.w) || yy >= int(f.h)) continue;
            if (f.clipped[size_t(yy) * f.w + xx]) return true;
        }
    return false;
}

struct RegionStats {
    long n = 0;
    double hueErrMean = 0.0;   // hue error of the region's mean colour vs the truth's mean colour
    double hueErrP90 = 0.0;    // per pixel (chromatic truth only)
    double chromaRatio = 0.0;  // mean C out / mean C truth
    double outHue = 0.0, truthHue = 0.0, outC = 0.0;
    long magenta = 0;          // pixels with C > 0.05 (a visible tint) in the magenta band whose truth is NOT there
    long faint = 0;            // the same with C > 0.03 (a faint peach/pink fringe; reported, bounded)
};

// Region stats over the CLIPPED pixels (a clipped site within 1 px) of `reg` (or every clipped pixel when reg < 0).
RegionStats regionStats(const Frame& f, const ImageF& out, const ImageF& truth, float truthScale, int reg) {
    RegionStats st;
    double so[3] = {0, 0, 0}, stt[3] = {0, 0, 0};
    std::vector<double> errs;
    for (uint32_t y = 2; y + 2 < f.h; ++y)
        for (uint32_t x = 2; x + 2 < f.w; ++x) {
            const size_t i = size_t(y) * f.w + x;
            if (reg >= 0 && f.region[i] != reg) continue;
            if (!siteClippedNear(f, x, y, 1)) continue;
            const float* o = &out.rgb[i * 3];
            const float* t = &truth.rgb[i * 3];
            for (int c = 0; c < 3; ++c) { so[c] += o[c]; stt[c] += double(t[c]) * truthScale; }
            const Lch lo = oklch(o[0], o[1], o[2]), lt = oklch(t[0] * truthScale, t[1] * truthScale, t[2] * truthScale);
            if (lo.C > 0.03 && magentaBand(lo.h) && !(lt.C > 0.03 && magentaBand(lt.h))) {
                ++st.faint;
                if (lo.C > 0.05) ++st.magenta;
            }
            if (lt.C > 0.03) errs.push_back(hueDiff(lo.h, lt.h));
            ++st.n;
        }
    if (st.n == 0) return st;
    const Lch mo = oklch(so[0] / st.n, so[1] / st.n, so[2] / st.n), mt = oklch(stt[0] / st.n, stt[1] / st.n, stt[2] / st.n);
    st.hueErrMean = hueDiff(mo.h, mt.h);
    st.outHue = mo.h; st.truthHue = mt.h; st.outC = mo.C;
    st.chromaRatio = mt.C > 0 ? mo.C / mt.C : 0.0;
    if (!errs.empty()) {
        std::sort(errs.begin(), errs.end());
        st.hueErrP90 = errs[size_t(0.9 * double(errs.size() - 1))];
    }
    return st;
}

const char* kRegName[] = {"wall", "curtain", "fold", "lamp", "led", "cool", "full"};

struct Renders {
    Frame sensor, truthF;
    ImageF truth, neutral, off, recov;
};
constexpr float kTruthK = 4.0f;
Renders renders(uint32_t w, uint32_t h, float highlights = 0.0f) {
    Renders r;
    r.sensor = makeFrame(w, h, 1.0f);
    r.truthF = makeFrame(w, h, kTruthK);
    r.truth = develop(r.truthF, false, false, highlights);
    r.neutral = develop(r.sensor, false, true, highlights);
    r.off = develop(r.sensor, false, false, highlights);
    r.recov = develop(r.sensor, true, true, highlights);
    return r;
}

void printTable(const Renders& r, uint32_t w, uint32_t h, const char* tag) {
    for (int reg : {kLed, kLamp, kCool, kFold, kFull}) {
        const RegionStats n = regionStats(r.sensor, r.neutral, r.truth, kTruthK, reg);
        const RegionStats v = regionStats(r.sensor, r.recov, r.truth, kTruthK, reg);
        std::printf("HLR %s %ux%u %-5s n=%6ld | truth hue %6.1f | Neutral: hue %6.1f err %5.1f p90 %5.1f C/Ctruth %.2f magenta %ld/%ld"
                    " | Recovery: hue %6.1f err %5.1f p90 %5.1f C/Ctruth %.2f magenta %ld/%ld\n",
                    tag, w, h, kRegName[reg], v.n, v.truthHue, n.outHue, n.hueErrMean, n.hueErrP90, n.chromaRatio, n.magenta,
                    n.faint, v.outHue, v.hueErrMean, v.hueErrP90, v.chromaRatio, v.magenta, v.faint);
    }
}

}  // namespace

TEST_CASE("hlr_scene_hue_magenta_neutral_full_and_untouched_band") {
    const uint32_t W = 960, H = 540;
    const Renders r = renders(W, H);
    printTable(r, W, H, "hl0");

    // Warm LEDs: the reconstructed hue within 5 deg of the truth, and saturated (not cream).
    const RegionStats led = regionStats(r.sensor, r.recov, r.truth, kTruthK, kLed);
    REQUIRE(led.n > 50);
    CHECK(led.hueErrMean <= 5.0);
    // Saturation: the LED core is far more saturated than anything unclipped around it (its ring is mostly the lamp
    // body), so no neighbour estimate reaches the truth; it must beat the cream Neutral (stage 3) clearly.
    const RegionStats ledN = regionStats(r.sensor, r.neutral, r.truth, kTruthK, kLed);
    CHECK(led.chromaRatio >= 1.4 * ledN.chromaRatio);
    // Lamp body (1-2 channels clipped): hue within 5 deg.
    const RegionStats lamp = regionStats(r.sensor, r.recov, r.truth, kTruthK, kLamp);
    REQUIRE(lamp.n > 500);
    CHECK(lamp.hueErrMean <= 5.0);
    // The cool source in the same frame keeps ITS hue (a local, not a global, chroma).
    const RegionStats cool = regionStats(r.sensor, r.recov, r.truth, kTruthK, kCool);
    REQUIRE(cool.n > 100);
    CHECK(cool.hueErrMean <= 10.0);
    // No magenta / pink / salmon anywhere in the reconstructed (clipped) area.
    for (int reg : {kLed, kLamp, kCool, kFold, kFull, kCurtain, kWall}) {
        const RegionStats s = regionStats(r.sensor, r.recov, r.truth, kTruthK, reg);
        INFO("region " << std::string(kRegName[reg]));
        CHECK(s.magenta == 0);
        CHECK(s.faint * 200 <= s.n + 200);  // faint fringes (C 0.03..0.05): at most ~0.5% of the region
    }
    // Curtain folds that clip GREEN only: neutral (no magenta, chroma tiny).
    const RegionStats fold = regionStats(r.sensor, r.recov, r.truth, kTruthK, kFold);
    REQUIRE(fold.n > 100);
    CHECK(fold.outC < 0.02);
    const RegionStats foldOff = regionStats(r.sensor, r.off, r.truth, kTruthK, kFold);
    MESSAGE("fold chroma: Recovery " << fold.outC << ", reconstruction off " << foldOff.outC << " (hue " << foldOff.outHue << ")");
    // Fully clipped: neutral or the neighbour's hue, never magenta.
    const RegionStats full = regionStats(r.sensor, r.recov, r.truth, kTruthK, kFull);
    REQUIRE(full.n > 100);
    CHECK((full.outC < 0.03 || hueDiff(full.outHue, full.truthHue) <= 25.0));
    CHECK(!(full.outC > 0.03 && magentaBand(full.outHue)));

    // Unclipped pixels outside a 1 px band around clipped sites: bit-identical to Recovery OFF (stage 3 off too).
    long moved = 0, checked = 0;
    for (uint32_t y = 0; y < H; ++y)
        for (uint32_t x = 0; x < W; ++x) {
            if (siteClippedNear(r.sensor, x, y, 1)) continue;
            ++checked;
            const size_t i = (size_t(y) * W + x) * 3;
            for (int c = 0; c < 3; ++c) moved += r.recov.rgb[i + c] != r.off.rgb[i + c];
        }
    MESSAGE("unclipped pixels checked " << checked << ", moved channels " << moved);
    CHECK(checked > long(W) * H / 2);
    CHECK(moved == 0);
}

TEST_CASE("hlr_highlights_minus_100_keeps_the_led_hue") {
    // The owner's setting: Highlights -100 on top (stage 15 then compresses the reconstructed values).
    const uint32_t W = 960, H = 540;
    const Renders r = renders(W, H, -100.0f);
    printTable(r, W, H, "hl-100");
    const RegionStats led = regionStats(r.sensor, r.recov, r.truth, kTruthK, kLed);
    const RegionStats ledN = regionStats(r.sensor, r.neutral, r.truth, kTruthK, kLed);
    REQUIRE(led.n > 50);
    CHECK(led.hueErrMean <= 5.0);
    CHECK(led.chromaRatio > ledN.chromaRatio);
    for (int reg : {kLed, kLamp, kCool, kFold, kFull}) {
        const RegionStats s = regionStats(r.sensor, r.recov, r.truth, kTruthK, reg);
        INFO("region " << std::string(kRegName[reg]));
        CHECK(s.magenta == 0);
    }
}

TEST_CASE("hlr_resolution_independent") {
    // A preview tier and a larger export of the same scene: the grid / ring geometry scales with the width, so the
    // reconstructed hue and saturation agree.
    const Renders a = renders(640, 360), b = renders(1920, 1080);
    printTable(a, 640, 360, "res");
    printTable(b, 1920, 1080, "res");
    const HlrGeometry ga = hlrGeometry(640, 360), gb = hlrGeometry(1920, 1080);
    MESSAGE("geometry 640: grid " << ga.gw << "x" << ga.gh << " ring " << ga.ring << " | 1920: grid " << gb.gw << "x" << gb.gh
                                  << " ring " << gb.ring);
    CHECK(double(ga.gw) / double(gb.gw) <= 1.5);
    CHECK(double(ga.gw) / double(gb.gw) >= 0.66);
    for (int reg : {kLed, kLamp, kCool}) {
        const RegionStats sa = regionStats(a.sensor, a.recov, a.truth, kTruthK, reg);
        const RegionStats sb = regionStats(b.sensor, b.recov, b.truth, kTruthK, reg);
        INFO("region " << std::string(kRegName[reg]));
        CHECK(sa.hueErrMean <= 10.0);
        CHECK(sb.hueErrMean <= 10.0);
        CHECK(hueDiff(sa.outHue, sb.outHue) <= 3.0);
        CHECK(std::fabs(sa.chromaRatio - sb.chromaRatio) <= 0.1);
    }
}

TEST_CASE("hlr_geometry_scales_with_width") {
    const HlrGeometry g4k = hlrGeometry(3840, 2160), g1080 = hlrGeometry(1920, 1080), g720 = hlrGeometry(1280, 720);
    CHECK(g4k.cellQ % 4 == 0);
    CHECK(g1080.cellQ % 4 == 0);
    CHECK(g720.cellQ % 4 == 0);
    // ~64 cells across at every size (the cell is a fraction of the width, not a pixel count).
    for (const HlrGeometry& g : {g4k, g1080, g720}) {
        CHECK(g.gw >= 48);
        CHECK(g.gw <= 96);
    }
    CHECK(g4k.ring >= g720.ring);
}

TEST_CASE("hlr_exact_no_op_without_clipped_sites") {
    // Dim the scene so nothing clips: the reconstruction touches no site.
    const Frame f = makeFrame(320, 180, 8.0f);
    const ImageF a = develop(f, false, true), b = develop(f, true, true);
    long diff = 0;
    for (size_t i = 0; i < a.rgb.size(); ++i) diff += a.rgb[i] != b.rgb[i];
    CHECK(diff == 0);
}

TEST_CASE("hlr_no_candidates_falls_back_neutral_not_magenta") {
    // A frame whose only clipped area is a green-only clipped neutral flat field touching the frame edges on every side
    // except a dark border with no bright ring: every kappa is the whole-frame (or zero) estimate, never a magenta.
    const uint32_t w = 128, h = 96;
    std::vector<uint8_t> clip(size_t(w) * h, 0);
    std::vector<float> norm(size_t(w) * h, 0.0f);
    const float wb[3] = {1.0f / kNeutral[0], 1.0f, 1.0f / kNeutral[2]};
    for (uint32_t y = 0; y < h; ++y)
        for (uint32_t x = 0; x < w; ++x) {
            const int c = siteColor(x, y);
            const float rad = 1.05f;  // neutral, G clips (1.05 > 1), R 0.58, B 0.74 in sensor units
            float v = rad * kNeutral[c];
            const size_t i = size_t(y) * w + x;
            if (v >= 1.0f) { v = 1.0f; clip[i] = 1; }
            norm[i] = v;
        }
    std::vector<float> kappa;
    reconstructHighlightsCfa(norm, clip, w, h, CfaPattern::RGGB, wb, &kappa);
    for (float k : kappa) CHECK(k == 0.0f);  // no candidate anywhere -> neutral
    // Every green site now carries the geometric mean of R and B in WB units = 1.05 (neutral).
    for (uint32_t y = 0; y < h; ++y)
        for (uint32_t x = 0; x < w; ++x)
            if (siteColor(x, y) == 1) CHECK(norm[size_t(y) * w + x] == doctest::Approx(1.05f).epsilon(1e-4));
}

