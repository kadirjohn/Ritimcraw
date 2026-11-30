// test_highlights_local — Highlights as LOCAL tone mapping (feat-highlights-local-tonemap, 2026-11-30).
// Three proofs, as the owner asked (few tests):
//  1. monotonicity: the shoulder / lift never reorder brightness, and a smooth ramp stays ordered after the stage;
//  2. CPU == GLSL twin: an independent per-fragment transcription of the shipped GLSL (GlesShaderSources
//     HIGHLIGHTS_BASE + the POST stage-15 block, texelFetch-style) agrees with applyHighlightsLocal to <= 1 LSB
//     (8-bit Rec.709 readback) on a frame with partial 8x8 blocks, for recovery and lift. Host-side: it proves the
//     two TEXTS compute the same function; the real GPU is covered by the device parity sweep;
//  3. halo: across a hard bright/dark edge the dark side is not darkened and the bright side near the edge is not
//     brighter than the bright interior (no bright/dark ring).
// Plus the contract that highlights == 0 is an exact bypass.
#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include <doctest.h>

#include <rawedit/Develop.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <vector>

using namespace rawedit;

namespace {

ImageF makeImage(uint32_t w, uint32_t h) {
    ImageF im;
    im.w = w; im.h = h;
    im.rgb.assign(size_t(w) * h * 3, 0.0f);
    return im;
}

float norm(const float* p) {
    const float y = 0.2126f * p[0] + 0.7152f * p[1] + 0.0722f * p[2];
    return 0.5f * (y + std::max(p[0], std::max(p[1], p[2])));
}

uint8_t toByte(float lin) {
    lin = std::min(std::max(lin, 0.0f), 1.0f);
    const float e = lin < 0.018f ? 4.5f * lin : 1.099f * std::pow(lin, 0.45f) - 0.099f;
    return static_cast<uint8_t>(e * 255.0f + 0.5f);
}

// ---- the GLSL twin: texelFetch-style, one "fragment" per call, the shipped shader's own structure ----
struct Tex { uint32_t w, h; std::vector<std::array<float, 2>> t; };
std::array<float, 2> fetch(const Tex& tx, int x, int y) { return tx.t[size_t(y) * tx.w + x]; }

float twinBand(float r, float g, float b, float scale, float* out3) {  // stages 9-14 with only exposure active
    out3[0] = r * scale; out3[1] = g * scale; out3[2] = b * scale;
    return 0.0f;
}

struct Twin {
    const ImageF& src; float exposure;
    HighlightsGeometry geo;
    Tex tI, t1, t2, t3, tq;
    Twin(const ImageF& s, float ex) : src(s), exposure(ex) {
        geo = highlightsGeometry(s.w, s.h);
        const uint32_t lw = geo.lw, lh = geo.lh;
        auto mk = [&](Tex& t) { t.w = lw; t.h = lh; t.t.assign(size_t(lw) * lh, {0.0f, 0.0f}); };
        mk(tI); mk(t1); mk(t2); mk(t3); mk(tq);
        // mode 0
        for (uint32_t y = 0; y < lh; ++y)
            for (uint32_t x = 0; x < lw; ++x) {
                const int bx0 = int(x) * 8, by0 = int(y) * 8;
                const int bx1 = std::min(bx0 + 8, int(s.w)), by1 = std::min(by0 + 8, int(s.h));
                float sum = 0.0f;
                for (int yy = by0; yy < by1; ++yy)
                    for (int xx = bx0; xx < bx1; ++xx) {
                        float c[3]; const float* p = &s.rgb[(size_t(yy) * s.w + xx) * 3];
                        twinBand(p[0], p[1], p[2], exposure, c);
                        sum += norm(c);
                    }
                const float mean = sum / float((bx1 - bx0) * (by1 - by0));
                tI.t[size_t(y) * lw + x] = {std::log2(std::max(mean, 1e-6f)), 0.0f};
            }
        auto box = [&](const Tex& in, Tex& out, int mode) {
            for (int y = 0; y < int(lh); ++y)
                for (int x = 0; x < int(lw); ++x) {
                    const bool horiz = (mode == 1 || mode == 3);
                    const int pos = horiz ? x : y, n = horiz ? int(lw) : int(lh);
                    const int lo = std::max(pos - geo.radius, 0), hi = std::min(pos + geo.radius, n - 1);
                    float s0 = 0.0f, s1 = 0.0f;
                    for (int i = lo; i <= hi; ++i) {
                        const auto v = horiz ? fetch(in, i, y) : fetch(in, x, i);
                        if (mode == 1) { s0 += v[0]; s1 += v[0] * v[0]; } else { s0 += v[0]; s1 += v[1]; }
                    }
                    const float cnt = float(hi - lo + 1);
                    s0 /= cnt; s1 /= cnt;
                    std::array<float, 2> o{};
                    if (mode == 2) { const float var = std::max(s1 - s0 * s0, 0.0f); const float a = var / (var + kHlGuideEps); o = {a, s0 - a * s0}; }
                    else o = {s0, s1};
                    out.t[size_t(y) * lw + x] = o;
                }
        };
        box(tI, t1, 1); box(t1, t2, 2); box(t2, t3, 3); box(t3, tq, 4);
    }
    float baseQ(int gx, int gy, float L) const {
        const float fx = std::min(std::max((float(gx) + 0.5f) * 0.125f - 0.5f, 0.0f), float(geo.lw - 1));
        const float fy = std::min(std::max((float(gy) + 0.5f) * 0.125f - 0.5f, 0.0f), float(geo.lh - 1));
        const int x0 = int(std::floor(fx)), y0 = int(std::floor(fy));
        const float tx = fx - float(x0), ty = fy - float(y0);
        const int x1 = std::min(x0 + 1, int(geo.lw) - 1), y1 = std::min(y0 + 1, int(geo.lh) - 1);
        float num = 0.0f, den = 0.0f;
        for (int k = 0; k < 4; ++k) {
            const int qx = (k & 1) == 0 ? x0 : x1, qy = (k & 2) == 0 ? y0 : y1;
            const float bw = ((k & 1) == 0 ? 1.0f - tx : tx) * ((k & 2) == 0 ? 1.0f - ty : ty);
            const float gi = fetch(tI, qx, qy)[0];
            const float dl = L - gi;
            const float wgt = bw * (std::exp(-(dl * dl) / (2.0f * kHlUpSigmaEv * kHlUpSigmaEv)) + 1e-4f);
            const auto ab = fetch(tq, qx, qy);
            num += wgt * (ab[0] * gi + ab[1]);
            den += wgt;
        }
        return num / den;
    }
    void band(int x, int y, float* c) const {
        x = std::min(std::max(x, 0), int(src.w) - 1); y = std::min(std::max(y, 0), int(src.h) - 1);
        const float* p = &src.rgb[(size_t(y) * src.w + x) * 3];
        twinBand(p[0], p[1], p[2], exposure, c);
    }
    // POST fragment: c in/out is the fetched, post-stage-14 pixel (the band applied to the centre texel).
    void post(int gx, int gy, float* c, float highlights, float pivot) const {
        band(gx, gy, c);
        const float s = -highlights / 100.0f;
        const float L = std::log2(std::max(norm(c), 1e-6f));
        if (s > 0.0f) {
            const float hotThr = kHlHotLevel * exposure;
            bool nearHot = false;
            for (int dy = -2; dy <= 2; ++dy)
                for (int dx = -2; dx <= 2; ++dx) {
                    float v[3]; band(gx + dx, gy + dy, v);
                    if (std::max(v[0], std::max(v[1], v[2])) >= hotThr) nearHot = true;
                }
            if (nearHot) {
                float m[3] = {0, 0, 0};
                for (int dy = -1; dy <= 1; ++dy)
                    for (int dx = -1; dx <= 1; ++dx) {
                        float v[3]; band(gx + dx, gy + dy, v);
                        const float n = std::max(norm(v), 1e-6f);
                        m[0] += v[0] / n; m[1] += v[1] / n; m[2] += v[2] / n;
                    }
                const float k = 1.0f / 9.0f;
                m[0] *= k; m[1] *= k; m[2] *= k;
                const float f = std::max(norm(c), 0.0f) / std::max(norm(m), 1e-6f);
                for (int ch = 0; ch < 3; ++ch) c[ch] = c[ch] + s * (m[ch] * f - c[ch]);
            }
        }
        const float d = baseQ(gx, gy, L) - pivot;
        if (d > 0.0f) {
            float dNew;
            if (s >= 0.0f) { const float sh = d * kHlShoulderEv / (kHlShoulderEv + d); dNew = d + s * (sh - d); }
            else { const float t = -s; dNew = d + t * (d * kHlLiftEv / (d + kHlLiftEv)); }
            const float gain = std::exp2(dNew - d);
            c[0] *= gain; c[1] *= gain; c[2] *= gain;
            if (s > 0.0f) {
                const float f = 1.0f - kHlDesatMax * std::min((d - dNew) / kHlDesatDropEv, 1.0f);
                const float y = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2];
                for (int ch = 0; ch < 3; ++ch) c[ch] = y + (c[ch] - y) * f;
            }
        }
    }
};

// A frame with partial 8x8 blocks, a clipped lamp with texture, a coloured speckled rim, a mid wall, a dark corner.
ImageF lampFrame(uint32_t w, uint32_t h) {
    ImageF im = makeImage(w, h);
    for (uint32_t y = 0; y < h; ++y)
        for (uint32_t x = 0; x < w; ++x) {
            float* p = &im.rgb[(size_t(y) * w + x) * 3];
            const float u = float(x) / float(w), v = float(y) / float(h);
            float base = 0.04f + 0.5f * u;                                  // wall gradient, dark -> mid
            if (u > 0.55f && u < 0.85f && v > 0.2f && v < 0.8f) base = 2.2f * (1.0f + 0.08f * std::sin(0.9f * float(x)) * std::cos(0.7f * float(y)));
            const float t = 0.5f + 0.5f * std::sin(0.37f * float(x) + 0.23f * float(y));
            p[0] = base * (1.0f + 0.10f * t); p[1] = base * 0.92f; p[2] = base * (0.80f + 0.10f * (1.0f - t));
            if (u > 0.55f && u < 0.85f && v > 0.2f && v < 0.8f && ((x * 7 + y * 13) % 11 == 0)) { p[0] *= 1.0f; p[2] *= 0.3f; } // rim speckle
        }
    return im;
}

} // namespace

TEST_CASE("highlights_zero_is_an_exact_bypass") {
    ImageF a = lampFrame(97, 61);
    ImageF b = a;
    Grade g; // neutral: highlights 0
    applyToneColorStagesCpu(b, g);
    CHECK(std::memcmp(a.rgb.data(), b.rgb.data(), a.rgb.size() * sizeof(float)) == 0);
}

TEST_CASE("highlights_local_is_monotone") {
    // The scalar curve: for every strength, d' is strictly increasing in d (never reorders brightness).
    for (float s = -1.0f; s <= 1.0001f; s += 0.125f) {
        float prev = highlightsShoulderEv(1e-4f, s);
        for (float d = 0.01f; d <= 8.0f; d += 0.01f) {
            const float cur = highlightsShoulderEv(d, s);
            CHECK(cur > prev);
            prev = cur;
        }
    }
    // Below / at the pivot nothing moves, and the curve is continuous there (C1: slope 1 at d -> 0+).
    CHECK(highlightsShoulderEv(0.0f, 1.0f) == 0.0f);
    CHECK(highlightsShoulderEv(-0.5f, 1.0f) == -0.5f);
    CHECK(std::abs(highlightsShoulderEv(0.001f, 1.0f) - 0.001f) < 2e-5f);
    // The image level: a smooth horizontal brightness ramp stays ordered after the stage (all strengths).
    for (float hl : {-100.0f, -50.0f, 50.0f, 100.0f}) {
        ImageF im = makeImage(256, 24);
        for (uint32_t y = 0; y < 24; ++y)
            for (uint32_t x = 0; x < 256; ++x) {
                const float v = 0.02f * std::pow(2.0f, 8.0f * float(x) / 255.0f);  // 0.02 .. 5.1, smooth in log
                float* p = &im.rgb[(size_t(y) * 256 + x) * 3];
                p[0] = p[1] = p[2] = v;
            }
        Grade g; g.highlights = hl;
        applyToneColorStagesCpu(im, g);
        // The base is a spatial filter, so the output can ripple by float-level amounts where the guided-filter
        // coefficients change cell to cell: measured worst reversal 0.06% (at -100), far below one display code
        // (0.4% near 0.2). Allowed: 0.2%, never a real reordering.
        float prev = -1.0f;
        double worst = 0.0;
        for (uint32_t x = 0; x < 256; ++x) {
            const float v = im.rgb[(size_t(12) * 256 + x) * 3 + 1];
            if (v < prev) worst = std::max(worst, double(prev - v) / double(prev));
            prev = v;
        }
        MESSAGE("highlights " << hl << ": worst ramp reversal " << worst);
        CHECK(worst <= 0.002);
    }
}

TEST_CASE("highlights_cpu_matches_the_glsl_twin_within_one_lsb") {
    for (float ev : {0.0f, 0.5f}) {
        for (float hl : {-100.0f, -50.0f, 50.0f, 100.0f}) {
            const ImageF src = lampFrame(203, 157);  // partial blocks both ways (203 = 25*8+3, 157 = 19*8+5)
            Grade g; g.highlights = hl; g.exposureEv = ev; g.highlightKneeRef = 0.25f;
            ImageF cpu = src;
            applyToneColorStagesCpu(cpu, g);
            const float scale = std::pow(2.0f, ev);
            const Twin twin(src, scale);
            const float pivot = highlightsPivotLog2(g.highlightKneeRef, scale);
            int maxLsb = 0; double maxRel = 0.0;
            for (uint32_t y = 0; y < src.h; ++y)
                for (uint32_t x = 0; x < src.w; ++x) {
                    float c[3];
                    twin.post(int(x), int(y), c, hl, pivot);
                    const float* q = &cpu.rgb[(size_t(y) * src.w + x) * 3];
                    for (int ch = 0; ch < 3; ++ch) {
                        maxLsb = std::max(maxLsb, std::abs(int(toByte(c[ch])) - int(toByte(q[ch]))));
                        maxRel = std::max(maxRel, double(std::abs(c[ch] - q[ch])) / std::max(1e-3, double(std::abs(q[ch]))));
                    }
                }
            MESSAGE("ev " << ev << " highlights " << hl << ": twin vs CPU max " << maxLsb << " LSB, max rel " << maxRel);
            CHECK(maxLsb <= 1);
        }
    }
}

TEST_CASE("highlights_local_has_no_halo_at_a_hard_edge") {
    const uint32_t w = 256, h = 96;
    ImageF im = makeImage(w, h);
    for (uint32_t y = 0; y < h; ++y)
        for (uint32_t x = 0; x < w; ++x) {
            float* p = &im.rgb[(size_t(y) * w + x) * 3];
            const float tex = 1.0f + 0.10f * std::sin(0.8f * float(y));
            const float v = x < 128 ? 2.0f * tex : 0.03f;  // bright textured lamp | dark wall
            p[0] = p[1] = p[2] = v;
        }
    const ImageF before = im;
    Grade g; g.highlights = -100.0f;
    applyToneColorStagesCpu(im, g);
    auto colGain = [&](uint32_t x) {
        double s = 0.0;
        for (uint32_t y = 0; y < h; ++y)
            s += double(im.rgb[(size_t(y) * w + x) * 3 + 1]) / double(before.rgb[(size_t(y) * w + x) * 3 + 1]);
        return s / h;
    };
    const double interior = colGain(40);
    double maxBrightSide = 0.0, minDarkSide = 1e9;
    for (uint32_t x = 100; x < 128; ++x) maxBrightSide = std::max(maxBrightSide, colGain(x));
    for (uint32_t x = 128; x < 160; ++x) minDarkSide = std::min(minDarkSide, colGain(x));
    MESSAGE("interior gain " << interior << ", bright-side max " << maxBrightSide << ", dark-side min " << minDarkSide);
    CHECK(maxBrightSide <= interior * 1.05);  // no bright ring on the lamp side
    CHECK(minDarkSide >= 0.97);               // no dark ring on the wall side (it is below the pivot: untouched)
    // The texture on the lamp survives: local contrast (std of log2 over rows) kept within 5%.
    auto rowStd = [&](const ImageF& a, uint32_t x) {
        double s = 0, q = 0;
        for (uint32_t y = 0; y < h; ++y) { const double l = std::log2(double(a.rgb[(size_t(y) * w + x) * 3 + 1])); s += l; q += l * l; }
        return std::sqrt(q / h - (s / h) * (s / h));
    };
    CHECK(rowStd(im, 60) >= 0.95 * rowStd(before, 60));
}
