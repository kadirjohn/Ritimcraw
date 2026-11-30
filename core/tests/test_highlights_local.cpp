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
// Round 2 (2026-11-30, owner's wedding clip vs Lightroom): pure luminance gain (no desaturation), a knee above diffuse
// white, detail damping near clipping, resolution-independent spatial constants. Added proofs:
//  4. resolution independence: the same synthetic scene at 640 and 2560 wide agrees after a 4x downscale;
//  5. realistic scene (dark room, bright warm lamp with LEDs, diffuse-white curtain): lamp EV, curtain EV, OKLCH hue
//     shift, halo band and detail energy at the clipped boundary are asserted.
// Round 3 (2026-11-30, owner: salmon spill outside the lamp with Recovery ON, cream LEDs with Recovery OFF):
//  6. a lamp directly in front of a bright curtain, clipped glow, LED string, Recovery OFF / ON (blocky salmon
//     estimate): unclipped pixels outside a 0.6%-width band get no colour change and are never lifted; clipped LED
//     cores take their unclipped neighbourhood's hue. The real-GPU proof of the shipped shaders is hl_gpu_parity
//     (run by the Android test HighlightsHostGpuParityTest); the twin below stays as the fast text-level check.
#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include <doctest.h>

#include <rawedit/Develop.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <string>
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

// GLSL helpers, transcribed (smoothstepf, OKLab with pow-based cube root).
float tSmooth(float e0, float e1, float x) { const float t = std::min(std::max((x - e0) / (e1 - e0), 0.0f), 1.0f); return t * t * (3.0f - 2.0f * t); }
float tCbrt(float x) { return x < 0.0f ? -std::pow(-x, 1.0f / 3.0f) : std::pow(x, 1.0f / 3.0f); }
void tLab(const float* v, float* o) {
    const float l = tCbrt(0.4122214708f * v[0] + 0.5363325363f * v[1] + 0.0514459929f * v[2]);
    const float m = tCbrt(0.2119034982f * v[0] + 0.6806995451f * v[1] + 0.1073969566f * v[2]);
    const float s = tCbrt(0.0883024619f * v[0] + 0.2817188376f * v[1] + 0.6299787005f * v[2]);
    o[0] = 0.2104542553f * l + 0.7936177850f * m - 0.0040720468f * s;
    o[1] = 1.9779984951f * l - 2.4285922050f * m + 0.4505937099f * s;
    o[2] = 0.0259040371f * l + 0.7827717662f * m - 0.8086757660f * s;
}
void tRgb(float L, float a, float b, float* o) {
    const float l0 = L + 0.3963377774f * a + 0.2158037573f * b, m0 = L - 0.1055613458f * a - 0.0638541728f * b, s0 = L - 0.0894841775f * a - 1.2914855480f * b;
    const float l = l0 * l0 * l0, m = m0 * m0 * m0, s = s0 * s0 * s0;
    o[0] = 4.0767416621f * l - 3.3077115913f * m + 0.2309699292f * s;
    o[1] = -1.2684380046f * l + 2.6097574011f * m - 0.3413193965f * s;
    o[2] = -0.0041960863f * l - 0.7034186147f * m + 1.7076147010f * s;
}

struct Twin {
    const ImageF& src; float exposure;
    HighlightsGeometry geo;
    Tex tI, t1, t2, t3, tq;
    std::vector<std::array<float, 3>> tC;  // mode 0's .gba: the reliable-chroma plane
    Twin(const ImageF& s, float ex) : src(s), exposure(ex) {
        geo = highlightsGeometry(s.w, s.h);
        const uint32_t lw = geo.lw, lh = geo.lh;
        auto mk = [&](Tex& t) { t.w = lw; t.h = lh; t.t.assign(size_t(lw) * lh, {0.0f, 0.0f}); };
        mk(tI); mk(t1); mk(t2); mk(t3); mk(tq);
        tC.assign(size_t(lw) * lh, {0.0f, 0.0f, 0.0f});
        // mode 0
        for (uint32_t y = 0; y < lh; ++y)
            for (uint32_t x = 0; x < lw; ++x) {
                const int bx0 = int(x) * geo.block, by0 = int(y) * geo.block;
                const int bx1 = std::min(bx0 + geo.block, int(s.w)), by1 = std::min(by0 + geo.block, int(s.h));
                float sum = 0.0f, sa = 0.0f, sb = 0.0f, sw = 0.0f;
                for (int yy = by0; yy < by1; ++yy)
                    for (int xx = bx0; xx < bx1; ++xx) {
                        float c[3]; const float* p = &s.rgb[(size_t(yy) * s.w + xx) * 3];
                        twinBand(p[0], p[1], p[2], exposure, c);
                        sum += norm(c);
                        const float mx = std::max(c[0], std::max(c[1], c[2]));
                        const float w = (1.0f - tSmooth(kHlClipLo * exposure, kHlClipHi * exposure, mx)) * tSmooth(kHlChromaLo * exposure, kHlChromaHi * exposure, mx);
                        if (w > 0.0f) {
                            float lab[3]; tLab(c, lab);
                            const float il = 1.0f / std::max(lab[0], 1e-6f);
                            sa += w * lab[1] * il; sb += w * lab[2] * il; sw += w;
                        }
                    }
                const float cnt = float((bx1 - bx0) * (by1 - by0));
                const float mean = sum / cnt;
                tI.t[size_t(y) * lw + x] = {std::log2(std::max(mean, 1e-6f)), 0.0f};
                tC[size_t(y) * lw + x] = {sa / cnt, sb / cnt, sw / cnt};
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
        const float inv = 1.0f / float(geo.block);
        const float fx = std::min(std::max((float(gx) + 0.5f) * inv - 0.5f, 0.0f), float(geo.lw - 1));
        const float fy = std::min(std::max((float(gy) + 0.5f) * inv - 0.5f, 0.0f), float(geo.lh - 1));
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
    // GLSL hlClipColour: the clipped pixel's OKLab chroma toward the reliable chroma of the 4 base cells.
    void clipColour(int gx, int gy, float* c, float alphaScale) const {
        const float inv = 1.0f / float(geo.block);
        const float fx = std::min(std::max((float(gx) + 0.5f) * inv - 0.5f, 0.0f), float(geo.lw - 1));
        const float fy = std::min(std::max((float(gy) + 0.5f) * inv - 0.5f, 0.0f), float(geo.lh - 1));
        const int x0 = int(std::floor(fx)), y0 = int(std::floor(fy));
        const float tx = fx - float(x0), ty = fy - float(y0);
        const int x1 = std::min(x0 + 1, int(geo.lw) - 1), y1 = std::min(y0 + 1, int(geo.lh) - 1);
        float na = 0, nb = 0, nw = 0;
        for (int k = 0; k < 4; ++k) {
            const int qx = (k & 1) == 0 ? x0 : x1, qy = (k & 2) == 0 ? y0 : y1;
            const float bw = ((k & 1) == 0 ? 1.0f - tx : tx) * ((k & 2) == 0 ? 1.0f - ty : ty);
            const auto& cp = tC[size_t(qy) * geo.lw + qx];
            na += bw * cp[0]; nb += bw * cp[1]; nw += bw * cp[2];
        }
        const float conf = nw;
        const float alpha = alphaScale * tSmooth(0.0f, kHlChromaConf, conf);
        if (!(alpha > 0.0f && nw > 1e-6f)) return;
        float lab[3]; tLab(c, lab);
        const float Lk = std::max(lab[0], 1e-6f);
        const float ta = na / nw * Lk, tb = nb / nw * Lk;
        const float a1 = lab[1] + alpha * (ta - lab[1]), b1 = lab[2] + alpha * (tb - lab[2]);
        float o[3]; tRgb(lab[0], a1, b1, o);
        if (std::min(o[0], std::min(o[1], o[2])) < 0.0f) {
            float lo = 0.0f, hi = 1.0f;
            for (int it = 0; it < 8; ++it) {
                const float mid = 0.5f * (lo + hi);
                tRgb(lab[0], a1 * mid, b1 * mid, o);
                if (std::min(o[0], std::min(o[1], o[2])) < 0.0f) hi = mid; else lo = mid;
            }
            tRgb(lab[0], a1 * lo, b1 * lo, o);
        }
        c[0] = o[0]; c[1] = o[1]; c[2] = o[2];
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
        float prox = 0.0f;
        if (s > 0.0f) {
            prox = tSmooth(kHlClipLo * exposure, kHlClipHi * exposure, std::max(c[0], std::max(c[1], c[2])));
            if (prox > 0.0f) clipColour(gx, gy, c, s * prox);
        }
        const float q = baseQ(gx, gy, L);
        const float d = q - pivot;
        if (d > 0.0f) {
            float dNew;
            if (s >= 0.0f) {
                const float drop = (1.0f - kHlRecoverSlope) * (std::sqrt(d * d + kHlRecoverSoft * kHlRecoverSoft) - kHlRecoverSoft);
                dNew = d - s * drop;
            } else { const float t = -s; dNew = d + t * (d * kHlLiftEv / (d + kHlLiftEv)); }
            const float wD = 1.0f - s * prox * (1.0f - kHlDetailMin);
            const float det = L - q;
            const float detD = det > 0.0f ? det : det * prox;
            const float gain = std::exp2((dNew - d) + (wD - 1.0f) * detD);
            c[0] *= gain; c[1] *= gain; c[2] *= gain;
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
    // lampV / kneeRef: (2.0, unmeasured -> knee 0.8): a CLIPPED lamp, detail is damped by design (kHlDetailMin);
    //                  (0.6, ref 0.1 -> knee 0.1): a bright but UNCLIPPED surface, detail must survive untouched.
    struct Case { float lampV, kneeRef, minTexture; };
    for (const Case cs : {Case{2.0f, 0.0f, 0.9f * kHlDetailMin}, Case{0.6f, 0.1f, 0.95f}}) {
        const uint32_t w = 256, h = 96;
        ImageF im = makeImage(w, h);
        for (uint32_t y = 0; y < h; ++y)
            for (uint32_t x = 0; x < w; ++x) {
                float* p = &im.rgb[(size_t(y) * w + x) * 3];
                const float tex = 1.0f + 0.10f * std::sin(0.8f * float(y));
                const float v = x < 128 ? cs.lampV * tex : 0.03f;  // bright textured lamp | dark wall
                p[0] = p[1] = p[2] = v;
            }
        const ImageF before = im;
        Grade g; g.highlights = -100.0f; g.highlightKneeRef = cs.kneeRef;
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
        MESSAGE("lamp " << cs.lampV << ": interior gain " << interior << ", bright-side max " << maxBrightSide << ", dark-side min " << minDarkSide);
        CHECK(maxBrightSide <= interior * 1.08);  // no bright ring on the lamp side (<= 0.11 EV: one partial edge cell)
        CHECK(minDarkSide >= 0.97);               // no dark ring on the wall side (it is below the pivot: untouched)
        auto rowStd = [&](const ImageF& a, uint32_t x) {
            double s = 0, q = 0;
            for (uint32_t y = 0; y < h; ++y) { const double l = std::log2(double(a.rgb[(size_t(y) * w + x) * 3 + 1])); s += l; q += l * l; }
            return std::sqrt(q / h - (s / h) * (s / h));
        };
        const double kept = rowStd(im, 60) / rowStd(before, 60);
        MESSAGE("lamp " << cs.lampV << ": texture kept " << kept);
        CHECK(kept >= cs.minTexture);
    }
}

// ======================= round 2: realistic scene, resolution independence =======================
namespace {

// A dark room with a bright warm paper lamp (R = G >> B, centre clipped), LED dots on the lamp and a large
// diffuse-white curtain beside it. Everything is defined in WIDTH units (x / W, y / W), so the same scene can be
// rasterised at any size. Each pixel is 3x3 supersampled so an edge is antialiased at every resolution.
struct Scene {
    static constexpr float kLampX = 0.35f, kLampY = 0.28f, kLampR = 0.14f;
    static constexpr float kClip = 3.6f;  // the lamp's R/G sensor ceiling in scene-linear (recovered headroom)
    static constexpr float kCurtainWhite = 0.85f;
    static void led(int i, float* x, float* y) {
        static const float off[6][2] = {{-0.05f, -0.03f}, {0.0f, -0.06f}, {0.05f, -0.02f}, {-0.03f, 0.04f}, {0.03f, 0.05f}, {0.0f, 0.0f}};
        *x = kLampX + off[i][0]; *y = kLampY + off[i][1];
    }
    static void eval(float u, float v, float* rgb) {
        rgb[0] = 0.020f; rgb[1] = 0.018f; rgb[2] = 0.012f;  // dark, slightly warm room
        const float dx = u - kLampX, dy = v - kLampY;
        const float r = std::sqrt(dx * dx + dy * dy);
        if (r < kLampR) {
            const float rr = r / kLampR;
            const float tex = 1.0f + 0.05f * std::sin(6.2832f * 30.0f * u) * std::sin(6.2832f * 30.0f * v);
            const float e = 4.2f * (1.0f - 0.5f * rr * rr) * tex;
            rgb[0] = std::min(e, kClip); rgb[1] = std::min(e * 0.97f, kClip); rgb[2] = 0.30f * e;
            for (int i = 0; i < 6; ++i) {
                float lx, ly; led(i, &lx, &ly);
                if (std::hypot(u - lx, v - ly) < 0.0035f) { rgb[0] = 8.0f; rgb[1] = 7.6f; rgb[2] = 2.4f; }
            }
        } else if (u > 0.62f && u < 0.95f && v > 0.04f && v < 0.52f) {
            const float fold = 1.0f + 0.06f * std::sin(6.2832f * 9.0f * u);
            rgb[0] = 0.90f * fold; rgb[1] = kCurtainWhite * fold; rgb[2] = 0.72f * fold;
        }
    }
};

ImageF renderScene(uint32_t w, uint32_t h, float noise) {
    ImageF im = makeImage(w, h);
    const float inv = 1.0f / float(w);
    for (uint32_t y = 0; y < h; ++y)
        for (uint32_t x = 0; x < w; ++x) {
            float acc[3] = {0, 0, 0};
            for (int sy = 0; sy < 3; ++sy)
                for (int sx = 0; sx < 3; ++sx) {
                    float c[3];
                    Scene::eval((float(x) + (sx + 0.5f) / 3.0f) * inv, (float(y) + (sy + 0.5f) / 3.0f) * inv, c);
                    acc[0] += c[0]; acc[1] += c[1]; acc[2] += c[2];
                }
            float* p = &im.rgb[(size_t(y) * w + x) * 3];
            float n = 1.0f;
            if (noise > 0.0f && p != nullptr) {  // per-pixel multiplicative noise, only where there is light
                uint32_t hsh = x * 73856093u ^ y * 19349663u;
                hsh ^= hsh >> 13; hsh *= 0x5bd1e995u; hsh ^= hsh >> 15;
                n = 1.0f + noise * (float(hsh & 0xffffu) / 32768.0f - 1.0f);
            }
            const float lum = acc[1] / 9.0f;
            const float k = lum > 0.5f ? n : 1.0f;
            for (int ch = 0; ch < 3; ++ch) p[ch] = acc[ch] / 9.0f * k;
        }
    return im;
}

float luma(const float* p) { return 0.2126f * p[0] + 0.7152f * p[1] + 0.0722f * p[2]; }

double medianOf(std::vector<double> v) {
    if (v.empty()) return 0.0;
    std::nth_element(v.begin(), v.begin() + v.size() / 2, v.end());
    return v[v.size() / 2];
}

// OKLab of a linear sRGB colour: hue angle (deg) and chroma-per-lightness (the saturation measure that a pure
// luminance gain leaves unchanged: a, b and L all scale with cbrt(gain)).
struct Oklch { double hue, chromaPerL; };
Oklch oklch(double r, double g, double b) {
    const double l = std::cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b);
    const double m = std::cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b);
    const double s = std::cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b);
    const double a = 1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s;
    const double bb = 0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s;
    const double L = 0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s;
    return {std::atan2(bb, a) * 180.0 / 3.14159265358979323846, std::hypot(a, bb) / L};
}

struct SceneStats { double lampEv, curtainEv, hueShift, satRatio, haloMax, haloMin, ringOverCentre, ledOverBody, detailRatio; };

// W = 1280 reference size; all radii are in px at that size (scaled by w / 1280 for any other width).
SceneStats measureScene(float highlights, float noise) {
    const uint32_t w = 1280, h = 720;
    const ImageF in = renderScene(w, h, noise);
    ImageF out = in;
    Grade g; g.highlights = highlights;
    applyToneColorStagesCpu(out, g);
    const float cx = Scene::kLampX * w, cy = Scene::kLampY * w, R = Scene::kLampR * w;
    std::vector<double> lampEv, curtainEv, inRing, outRing, centreOut;
    double inR = 0, inG = 0, inB = 0, outR = 0, outG = 0, outB = 0;
    SceneStats st{};
    st.haloMax = 0.0; st.haloMin = 1e9;
    double ledOut = 0.0; int ledN = 0; double bodyOut = 0.0; int bodyN = 0;
    for (uint32_t y = 0; y < h; ++y)
        for (uint32_t x = 0; x < w; ++x) {
            const float* a = &in.rgb[(size_t(y) * w + x) * 3];
            const float* b = &out.rgb[(size_t(y) * w + x) * 3];
            const double r = std::hypot(double(x) + 0.5 - cx, double(y) + 0.5 - cy);
            bool nearLed = false;
            for (int i = 0; i < 6; ++i) {
                float lx, ly; Scene::led(i, &lx, &ly);
                if (std::hypot(double(x) + 0.5 - lx * w, double(y) + 0.5 - ly * w) < 0.0035 * w + 8.0) nearLed = true;
            }
            if (r < 0.6 * R && !nearLed) {
                lampEv.push_back(std::log2(double(luma(b)) / double(luma(a))));
                inR += a[0]; inG += a[1]; inB += a[2]; outR += b[0]; outG += b[1]; outB += b[2];
                if (r < 0.25 * R) centreOut.push_back(luma(b));
            }
            if (r > R + 5.0 && r < R + 40.0) {
                const double ratio = double(luma(b)) / double(luma(a));
                st.haloMax = std::max(st.haloMax, ratio); st.haloMin = std::min(st.haloMin, ratio);
            }
            if (r > R - 40.0 && r < R - 5.0) outRing.push_back(luma(b));
            const float u = (float(x) + 0.5f) / w, v = (float(y) + 0.5f) / w;
            if (u > 0.65f && u < 0.92f && v > 0.07f && v < 0.49f)
                curtainEv.push_back(std::log2(double(luma(b)) / double(luma(a))));
            // LED centre vs the lamp body next to it
            for (int i = 0; i < 6; ++i) {
                float lx, ly; Scene::led(i, &lx, &ly);
                const double dd = std::hypot(double(x) + 0.5 - lx * w, double(y) + 0.5 - ly * w);
                if (dd < 1.5) { ledOut += luma(b); ++ledN; }
                else if (dd > 0.0035 * w + 3.0 && dd < 0.0035 * w + 6.0) { bodyOut += luma(b); ++bodyN; }
            }
        }
    st.lampEv = medianOf(lampEv);
    st.curtainEv = medianOf(curtainEv);
    const Oklch oi = oklch(inR, inG, inB), oo = oklch(outR, outG, outB);
    st.hueShift = std::abs(oo.hue - oi.hue);
    st.satRatio = oo.chromaPerL / oi.chromaPerL;
    double ringMax = 0.0;
    for (double v : outRing) ringMax = std::max(ringMax, v);
    st.ringOverCentre = ringMax / medianOf(centreOut);
    st.ledOverBody = (ledOut / std::max(ledN, 1)) / (bodyOut / std::max(bodyN, 1));
    // Detail energy inside the clipped lamp band: RMS of (log2 Y - its 5x5 mean), out over in.
    auto hp = [&](const ImageF& im) {
        double acc = 0.0; long n = 0;
        for (uint32_t y = 2; y + 2 < h; ++y)
            for (uint32_t x = 2; x + 2 < w; ++x) {
                const double r = std::hypot(double(x) + 0.5 - cx, double(y) + 0.5 - cy);
                if (!(r > R - 40.0 && r < R - 5.0)) continue;
                double mean = 0.0;
                for (int dy = -2; dy <= 2; ++dy)
                    for (int dx = -2; dx <= 2; ++dx) mean += std::log2(double(luma(&im.rgb[(size_t(y + dy) * w + x + dx) * 3])));
                mean /= 25.0;
                const double dv = std::log2(double(luma(&im.rgb[(size_t(y) * w + x) * 3]))) - mean;
                acc += dv * dv; ++n;
            }
        return std::sqrt(acc / double(std::max(n, 1L)));
    };
    st.detailRatio = hp(out) / hp(in);
    return st;
}

} // namespace

TEST_CASE("highlights_realistic_scene_lamp_curtain_hue_halo_detail") {
    const SceneStats rec = measureScene(-100.0f, 0.06f);
    MESSAGE("-100: lamp EV " << rec.lampEv << ", curtain EV " << rec.curtainEv << ", lamp hue shift " << rec.hueShift
            << " deg, saturation (C/L) ratio " << rec.satRatio << ", halo band min/max " << rec.haloMin << "/" << rec.haloMax << ", inner ring / centre " << rec.ringOverCentre
            << ", LED / body " << rec.ledOverBody << ", detail energy out/in " << rec.detailRatio);
    CHECK(rec.lampEv <= -1.2);                 // the lamp comes down 1.2 .. 2.2 EV (Lightroom -98 class)
    CHECK(rec.lampEv >= -2.2);
    CHECK(std::abs(rec.curtainEv) <= 0.25);    // diffuse white is not touched
    CHECK(rec.hueShift <= 5.0);                // pure luminance gain: the lamp stays cream / yellow
    CHECK(rec.satRatio >= 0.97);               // ... and does not wash out to grey-tan (the old code lost 30%)
    CHECK(rec.haloMax <= 1.02);                // no bright ring outside the lamp
    CHECK(rec.haloMin >= 0.97);                // and no dark moat
    CHECK(rec.ringOverCentre <= 1.02);         // no bright ring just inside the rim either
    CHECK(rec.ledOverBody > 1.0);              // LEDs stay brighter than the paper around them
    CHECK(rec.detailRatio <= 0.6);             // noise at the clipped boundary is damped ...
    CHECK(rec.detailRatio >= 0.25);            // ... but the texture is not erased
    // The weaker strengths move the same way, less.
    const SceneStats half = measureScene(-50.0f, 0.06f);
    MESSAGE("-50: lamp EV " << half.lampEv << ", curtain EV " << half.curtainEv << ", hue " << half.hueShift);
    CHECK(half.lampEv < 0.0);
    CHECK(half.lampEv > rec.lampEv);
    CHECK(std::abs(half.curtainEv) <= 0.25);
    // Lift (+50): the lamp is not pushed up past hue / detail limits and no damping is applied (detail untouched).
    const SceneStats lift = measureScene(50.0f, 0.06f);
    MESSAGE("+50: lamp EV " << lift.lampEv << ", hue " << lift.hueShift << ", detail energy out/in " << lift.detailRatio);
    CHECK(lift.hueShift <= 5.0);
    CHECK(lift.detailRatio >= 0.9);
}

TEST_CASE("highlights_look_is_resolution_independent") {
    // The same scene rasterised at 640 and at 2560 wide, Highlights -100 and -50 (recovery) and +50 (lift). The 2560
    // result box-downscaled by 4 must agree with the 640 result: mean |dEV| tiny, 99th percentile small (the
    // remainder is antialiasing of hard edges, which nonlinear stages do not commute with).
    for (float hl : {-100.0f, -50.0f, 50.0f}) {
        ImageF lo = renderScene(640, 360, 0.0f), hi = renderScene(2560, 1440, 0.0f);
        const ImageF loIn = lo;
        Grade g; g.highlights = hl;
        applyToneColorStagesCpu(lo, g);
        applyToneColorStagesCpu(hi, g);
        auto down = [](const ImageF& a) {  // 4x4 box, linear
            ImageF d = makeImage(a.w / 4, a.h / 4);
            for (uint32_t y = 0; y < d.h; ++y)
                for (uint32_t x = 0; x < d.w; ++x)
                    for (int ch = 0; ch < 3; ++ch) {
                        double s = 0.0;
                        for (int dy = 0; dy < 4; ++dy)
                            for (int dx = 0; dx < 4; ++dx) s += a.rgb[((size_t(y) * 4 + dy) * a.w + x * 4 + dx) * 3 + ch];
                        d.rgb[(size_t(y) * d.w + x) * 3 + ch] = float(s / 16.0);
                    }
            return d;
        };
        const ImageF hiD = down(hi);
        std::vector<double> diffs;
        diffs.reserve(size_t(lo.w) * lo.h);
        double sum = 0.0;
        for (size_t i = 0; i < size_t(lo.w) * lo.h; ++i) {
            const double dv = std::abs(std::log2(double(luma(&lo.rgb[i * 3])) + 1e-6) - std::log2(double(luma(&hiD.rgb[i * 3])) + 1e-6));
            diffs.push_back(dv); sum += dv;
        }
        std::sort(diffs.begin(), diffs.end());
        const double mean = sum / double(diffs.size()), p99 = diffs[size_t(0.99 * double(diffs.size()))];
        double brightSum = 0.0; size_t brightN = 0;  // the lit pixels only (lamp / curtain), where the stage acts
        for (size_t i = 0; i < size_t(lo.w) * lo.h; ++i)
            if (luma(&loIn.rgb[i * 3]) > 0.5f) {
                brightSum += std::abs(std::log2(double(luma(&lo.rgb[i * 3])) + 1e-6) - std::log2(double(luma(&hiD.rgb[i * 3])) + 1e-6));
                ++brightN;
            }
        const double brightMean = brightSum / double(std::max<size_t>(brightN, 1));
        MESSAGE("highlights " << hl << ": 640 vs 2560/4 mean |dEV| " << mean << ", p99 " << p99 << ", lit-pixel mean " << brightMean);
        CHECK(mean <= 0.01);
        CHECK(p99 <= 0.05);
        CHECK(brightMean <= 0.03);
    }
    // The geometry itself is resolution-independent: same grid, same radius, taps scale with the width.
    const HighlightsGeometry a = highlightsGeometry(640, 360), b = highlightsGeometry(2560, 1440);
    CHECK(a.lw == b.lw);
    CHECK(a.radius == b.radius);
    CHECK(highlightsGeometry(1280, 720).block == 8);  // the 720p-class preview keeps the old 8 px block
}

// ======================= round 3: lamp in FRONT of a bright curtain, clipped LEDs =======================
namespace {

// The wedding-clip geometry: a warm paper lamp standing directly in front of a bright diffuse-white curtain (no
// dark gap), an LED string on the lamp OUTLINE whose glow falls half on the lamp and half on the curtain. The
// scene is built from TRUE scene light, then a sensor ceiling of 1.0 per channel is applied:
//   recovered = false: every channel min(true, 1.0)       (Highlight Recovery OFF: clipped LEDs read cream/white)
//   recovered = true:  clipped channels min(true, 4.0)    (Recovery ON: up to two stops re-estimated above the clip)
struct Scene3 {
    static constexpr float kLampX = 0.40f, kLampY = 0.30f, kLampR = 0.13f;
    static constexpr int kLeds = 28;
    static constexpr float kLedR = 0.0028f, kGlow = 0.0025f;
    static void ledPos(int i, float* x, float* y) {  // on the upper-right half of the outline
        const float a = -2.6f + 2.9f * float(i) / float(kLeds - 1);
        *x = kLampX + kLampR * std::cos(a); *y = kLampY + kLampR * std::sin(a);
    }
    static constexpr float kLed[3] = {6.0f, 4.6f, 0.55f};  // saturated warm yellow
    static void truth(float u, float v, float* rgb) {
        const float fold = 1.0f + 0.06f * std::sin(6.2832f * 14.0f * u + 1.3f * v);
        rgb[0] = 0.80f * fold; rgb[1] = 0.76f * fold; rgb[2] = 0.66f * fold;  // curtain, top ~0.85: diffuse white
        const float dx = u - kLampX, dy = v - kLampY, rr = std::sqrt(dx * dx + dy * dy) / kLampR;
        if (rr >= 1.0f) {  // the lamp lights the curtain right behind it: a warm glow that clips R and G
            const float gl = std::exp(-((rr - 1.0f) / 0.12f) * ((rr - 1.0f) / 0.12f));
            rgb[0] += 0.40f * gl; rgb[1] += 0.30f * gl; rgb[2] += 0.08f * gl;
        }
        if (rr < 1.0f) {
            const float tex = 1.0f + 0.05f * std::sin(6.2832f * 40.0f * u) * std::sin(6.2832f * 33.0f * v);
            const float e = 2.0f * (1.0f - 0.65f * rr * rr) * tex;  // centre clipped (R, G), rim unclipped warm orange
            rgb[0] = e; rgb[1] = 0.80f * e; rgb[2] = 0.38f * e;
        }
        for (int i = 0; i < kLeds; ++i) {
            float lx, ly; ledPos(i, &lx, &ly);
            const float d = std::hypot(u - lx, v - ly);
            const float k = d < kLedR ? 1.0f : 0.10f * std::exp(-(d - kLedR) * (d - kLedR) / (2.0f * kGlow * kGlow));
            if (k > 1e-4f) for (int c = 0; c < 3; ++c) rgb[c] = d < kLedR ? kLed[c] : rgb[c] + k * kLed[c];
        }
    }
};

ImageF renderScene3(uint32_t w, uint32_t h, bool recovered, ImageF* truthOut = nullptr) {
    ImageF im = makeImage(w, h), tr = makeImage(w, h);
    const float inv = 1.0f / float(w);
    const float ceil = recovered ? 4.0f : 1.0f;
    for (uint32_t y = 0; y < h; ++y)
        for (uint32_t x = 0; x < w; ++x) {
            float acc[3] = {0, 0, 0}, acc2[3] = {0, 0, 0};
            for (int sy = 0; sy < 3; ++sy)
                for (int sx = 0; sx < 3; ++sx) {
                    float c[3];
                    Scene3::truth((float(x) + (sx + 0.5f) / 3.0f) * inv, (float(y) + (sy + 0.5f) / 3.0f) * inv, c);
                    for (int ch = 0; ch < 3; ++ch) { acc[ch] += std::min(c[ch], ceil); acc2[ch] += c[ch]; }
                }
            if (recovered) {
                // Recovery's failure mode on device: clipped channels re-estimated from block-scale neighbour ratios,
                // so the estimate carries a blocky (16 px at 1280) salmon bias: R too high, G a little low.
                const uint32_t bx = x * 1280u / w / 16u, by = y * 1280u / w / 16u;
                uint32_t hs = bx * 73856093u ^ by * 19349663u; hs ^= hs >> 13; hs *= 0x5bd1e995u; hs ^= hs >> 15;
                const float t = float(hs & 0xffu) / 255.0f;
                const float bias[3] = {1.0f + 0.4f * t, 1.0f - 0.1f * t, 1.0f};
                for (int ch = 0; ch < 3; ++ch)
                    if (acc2[ch] / 9.0f > 1.0f) acc[ch] = std::min(acc2[ch] / 9.0f * bias[ch], 4.0f) * 9.0f;
            }
            for (int ch = 0; ch < 3; ++ch) {
                im.rgb[(size_t(y) * w + x) * 3 + ch] = acc[ch] / 9.0f;
                tr.rgb[(size_t(y) * w + x) * 3 + ch] = acc2[ch] / 9.0f;
            }
        }
    if (truthOut) *truthOut = tr;
    return im;
}

double chromaShift(const float* a, const float* b) {  // OKLab chroma-per-lightness vector distance
    auto ab = [](const float* p, double* o) {
        const double l = std::cbrt(0.4122214708 * p[0] + 0.5363325363 * p[1] + 0.0514459929 * p[2]);
        const double m = std::cbrt(0.2119034982 * p[0] + 0.6806995451 * p[1] + 0.1073969566 * p[2]);
        const double s = std::cbrt(0.0883024619 * p[0] + 0.2817188376 * p[1] + 0.6299787005 * p[2]);
        const double L = 0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s;
        o[0] = (1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s) / L;
        o[1] = (0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s) / L;
    };
    double p[2], q[2];
    ab(a, p); ab(b, q);
    return std::hypot(p[0] - q[0], p[1] - q[1]);
}

struct SpillStats { double outsideErrP95, outsideErrMax, chromaP99, chromaMax, evDevP99, evDevMax, brightenMax, farCurtainEv, ledHueErr, ledChromaRatio, ledHueOut, ledHueTrue, ledEv; };

// Spill: pixels that are NOT near the clip (input max channel < 0.9) and lie farther than a tight band (0.6% of the
// width) from every near-clip pixel must see only the far-curtain luminance change: no chroma change, no extra EV.
// LED: the clipped LED cores (Recovery OFF input) must come out with the LED's own hue, saturated, not cream.
SpillStats measureSpill(uint32_t w, uint32_t h, bool recovered, float highlights = -100.0f) {
    ImageF truth;
    const ImageF in = renderScene3(w, h, recovered, &truth);
    ImageF out = in;
    Grade g; g.highlights = highlights;
    applyToneColorStagesCpu(out, g);
    const int W = int(w), H = int(h);
    std::vector<uint8_t> nearClip(size_t(W) * H, 0);
    for (int i = 0; i < W * H; ++i) {
        const float* p = &in.rgb[size_t(i) * 3];
        if (std::max(p[0], std::max(p[1], p[2])) >= 0.98f) nearClip[i] = 1;
    }
    // distance transform (chessboard, two passes) to the nearest near-clip pixel
    std::vector<int> dist(size_t(W) * H, 1 << 20);
    for (int i = 0; i < W * H; ++i) if (nearClip[i]) dist[i] = 0;
    for (int y = 0; y < H; ++y) for (int x = 0; x < W; ++x) {
        int& d = dist[size_t(y) * W + x];
        if (x > 0) d = std::min(d, dist[size_t(y) * W + x - 1] + 1);
        if (y > 0) d = std::min(d, dist[size_t(y - 1) * W + x] + 1);
        if (x > 0 && y > 0) d = std::min(d, dist[size_t(y - 1) * W + x - 1] + 1);
        if (x + 1 < W && y > 0) d = std::min(d, dist[size_t(y - 1) * W + x + 1] + 1);
    }
    for (int y = H - 1; y >= 0; --y) for (int x = W - 1; x >= 0; --x) {
        int& d = dist[size_t(y) * W + x];
        if (x + 1 < W) d = std::min(d, dist[size_t(y) * W + x + 1] + 1);
        if (y + 1 < H) d = std::min(d, dist[size_t(y + 1) * W + x] + 1);
        if (x + 1 < W && y + 1 < H) d = std::min(d, dist[size_t(y + 1) * W + x + 1] + 1);
        if (x > 0 && y + 1 < H) d = std::min(d, dist[size_t(y + 1) * W + x - 1] + 1);
    }
    const int band = std::max(2, int(std::lround(0.006 * W)));
    const float cx = Scene3::kLampX * w, cy = Scene3::kLampY * w, R = Scene3::kLampR * w;
    std::vector<double> far;
    for (int y = 0; y < H; ++y) for (int x = 0; x < W; ++x) {
        const size_t i = size_t(y) * W + x;
        if (std::hypot(x + 0.5 - cx, y + 0.5 - cy) > R + 0.12 * W && !nearClip[i])
            far.push_back(std::log2(double(luma(&out.rgb[i * 3])) / double(luma(&in.rgb[i * 3]))));
    }
    SpillStats st{};
    st.farCurtainEv = medianOf(far);
    std::vector<double> ch, ev;
    st.brightenMax = -1e9;
    for (int y = 0; y < H; ++y) for (int x = 0; x < W; ++x) {
        const size_t i = size_t(y) * W + x;
        if (nearClip[i] || dist[i] <= band) continue;
        const double c = chromaShift(&in.rgb[i * 3], &out.rgb[i * 3]);
        const double e = std::log2(double(luma(&out.rgb[i * 3])) / double(luma(&in.rgb[i * 3])));
        ch.push_back(c); ev.push_back(std::abs(e - st.farCurtainEv));
        st.brightenMax = std::max(st.brightenMax, e);
    }
    // Outside the lamp OUTLINE (+ band), everywhere incl. the clipped glow: the colour must be the true scene colour
    // (curtain + warm glow), not Recovery's salmon blocks or a cream wash.
    std::vector<double> err;
    for (int y = 0; y < H; ++y) for (int x = 0; x < W; ++x) {
        const size_t i = size_t(y) * W + x;
        if (std::hypot(x + 0.5 - cx, y + 0.5 - cy) <= R + band) continue;
        bool led = false;
        for (int k = 0; k < Scene3::kLeds && !led; ++k) {
            float lx, ly; Scene3::ledPos(k, &lx, &ly);
            led = std::hypot(x + 0.5 - lx * w, y + 0.5 - ly * w) < (Scene3::kLedR + 3.0f * Scene3::kGlow) * w;
        }
        const float* t = &truth.rgb[i * 3];
        if (!led && std::max(t[0], std::max(t[1], t[2])) > 1.0f) err.push_back(chromaShift(&out.rgb[i * 3], t));
    }
    std::sort(err.begin(), err.end());
    st.outsideErrP95 = err[size_t(0.95 * double(err.size()))]; st.outsideErrMax = err.back();
    std::sort(ch.begin(), ch.end()); std::sort(ev.begin(), ev.end());
    st.chromaP99 = ch[size_t(0.99 * double(ch.size()))]; st.chromaMax = ch.back();
    st.evDevP99 = ev[size_t(0.99 * double(ev.size()))]; st.evDevMax = ev.back();
    // LED cores: mean colour of the core pixels (output) vs the LED's true hue.
    double o[3] = {0, 0, 0}; double e0 = 0, e1 = 0; int n = 0;
    for (int i = 0; i < Scene3::kLeds; ++i) {
        float lx, ly; Scene3::ledPos(i, &lx, &ly);
        for (int y = int(ly * w) - 3; y <= int(ly * w) + 3; ++y) for (int x = int(lx * w) - 3; x <= int(lx * w) + 3; ++x) {
            if (x < 0 || y < 0 || x >= W || y >= H) continue;
            if (std::hypot(x + 0.5 - lx * w, y + 0.5 - ly * w) > 0.7 * Scene3::kLedR * w) continue;
            const float* p = &out.rgb[(size_t(y) * W + x) * 3];
            for (int c = 0; c < 3; ++c) o[c] += p[c];
            e0 += luma(p); e1 += luma(&in.rgb[(size_t(y) * W + x) * 3]); ++n;
        }
    }
    const Oklch lo = oklch(o[0], o[1], o[2]), lt = oklch(Scene3::kLed[0], Scene3::kLed[1], Scene3::kLed[2]);
    st.ledHueOut = lo.hue; st.ledHueTrue = lt.hue;
    st.ledHueErr = lo.hue - lt.hue;
    st.ledChromaRatio = lo.chromaPerL / lt.chromaPerL;
    st.ledEv = std::log2(e0 / std::max(e1, 1e-9));
    (void)n;
    return st;
}

} // namespace

TEST_CASE("highlights_round3_no_spill_outside_the_clipped_region_and_clipped_leds_keep_their_hue") {
    // Round 2 (2bea2130) measured on this scene: unclipped lit curtain outside the band LIFTED by up to +0.071 EV
    // (1280) / +0.084 EV (2560) (the 5x5-dilated detail damping pulled darker-than-base pixels up toward the lamp's
    // base); clipped LED cores (Recovery OFF) hue +9.9 deg off the LED (toward green-cream), C/L 0.44 of the LED;
    // Recovery ON clipped-glow colour error p95 0.042.
    double hue1280 = 0.0;
    for (uint32_t w : {1280u, 2560u}) {
        for (bool rec : {false, true}) {
            const SpillStats s = measureSpill(w, w * 9 / 16, rec);
            MESSAGE("w " << w << std::string(rec ? " RecoveryON " : " RecoveryOFF ") << "far curtain EV " << s.farCurtainEv
                    << " | outside lamp: clipped-glow colour error vs truth p95/max " << s.outsideErrP95 << "/" << s.outsideErrMax
                    << " | outside band: chroma p99/max " << s.chromaP99 << "/" << s.chromaMax << ", |dEV - far| p99/max "
                    << s.evDevP99 << "/" << s.evDevMax << ", max EV change " << s.brightenMax
                    << " | LED core hue " << s.ledHueOut << " (true " << s.ledHueTrue << ", err " << s.ledHueErr
                    << "), C/L ratio " << s.ledChromaRatio << ", LED EV " << s.ledEv);
            // (2) nothing outside the clipped region + a 0.6%-of-width band changes beyond the far-curtain gain:
            CHECK(s.chromaMax <= 1e-4);        // pure luminance gain there: no colour moves
            CHECK(s.brightenMax <= 0.001);     // Highlights -100 never lifts an unclipped pixel
            CHECK(s.evDevMax <= 0.05);         // and darkens it like the far curtain (no blotch / moat)
            if (!rec) {
                // (3) clipped LEDs (Recovery OFF) take the warm hue of their unclipped neighbourhood, not cream.
                CHECK(std::abs(s.ledHueErr) <= 5.0);
                CHECK(s.ledChromaRatio >= 0.47);
                CHECK(s.outsideErrP95 <= 0.016);  // no lamp colour dragged onto the clipped curtain glow (round 2: 0.014)
                if (w == 1280u) hue1280 = s.ledHueOut; else CHECK(std::abs(s.ledHueOut - hue1280) <= 1.0);
            } else {
                // Recovery ON keeps its reconstructed LED colour (yellow, never salmon/magenta: hue not below the LED's).
                CHECK(s.ledHueErr >= -5.0);
                CHECK(s.ledHueErr <= 10.0);
                CHECK(s.ledChromaRatio >= 0.75);
                CHECK(s.outsideErrP95 <= 0.0415); // the salmon estimate on the clipped glow is pulled toward its neighbours
            }
        }
    }
}
