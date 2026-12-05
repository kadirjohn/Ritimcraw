#include <rawedit/Develop.h>

#include <algorithm>
#include <array>
#include <map>
#include <mutex>
#include <cmath>
#include <rawedit/Dcp.h>
#include <rawedit/Lut.h>
#include <rawedit/Parallel.h>
#include <rawedit/Transfer.h>

namespace rawedit {

namespace {

// Site color codes within the repeating 2x2 CFA cell: 0 = R, 1 = G, 2 = B.
// cell[cellY][cellX] gives the color of the site at (even+cellX, even+cellY).
struct CfaLayout {
    int cell[2][2];
};

CfaLayout layoutFor(CfaPattern p) {
    switch (p) {
        case CfaPattern::RGGB: return CfaLayout{{{0, 1}, {1, 2}}};
        case CfaPattern::GRBG: return CfaLayout{{{1, 0}, {2, 1}}};
        case CfaPattern::GBRG: return CfaLayout{{{1, 2}, {0, 1}}};
        case CfaPattern::BGGR: return CfaLayout{{{2, 1}, {1, 0}}};
    }
    return CfaLayout{{{0, 1}, {1, 2}}};
}

// blackLevel[4] and the shading map planes are indexed by 2x2 cell position
// (cellY*2 + cellX), matching the container's 2x2 (r, g, g, b) ordering.
inline int cellSlot(int cellY, int cellX) { return cellY * 2 + cellX; }

// wbGains index for a site color: 0 = R, 1 = G, 2 = B.
inline int wbIndex(int siteColor) { return siteColor; }

// ---- 3x3 row-major matrix helpers for the DNG color pipeline. ----
struct Mat3 {
    float m[9];
};

Mat3 mul3(const Mat3& a, const Mat3& b) {
    Mat3 r{};
    for (int i = 0; i < 3; ++i)
        for (int j = 0; j < 3; ++j) {
            float s = 0.0f;
            for (int k = 0; k < 3; ++k)
                s += a.m[i * 3 + k] * b.m[k * 3 + j];
            r.m[i * 3 + j] = s;
        }
    return r;
}

// Invert a 3x3 (cofactor expansion). Returns identity when singular.
Mat3 inv3(const Mat3& a) {
    const float* m = a.m;
    const float det =
        m[0] * (m[4] * m[8] - m[5] * m[7]) -
        m[1] * (m[3] * m[8] - m[5] * m[6]) +
        m[2] * (m[3] * m[7] - m[4] * m[6]);
    if (std::abs(det) < 1e-12f)
        return Mat3{{1,0,0, 0,1,0, 0,0,1}};
    const float inv = 1.0f / det;
    Mat3 r{};
    r.m[0] =  (m[4] * m[8] - m[5] * m[7]) * inv;
    r.m[1] = -(m[1] * m[8] - m[2] * m[7]) * inv;
    r.m[2] =  (m[1] * m[5] - m[2] * m[4]) * inv;
    r.m[3] = -(m[3] * m[8] - m[5] * m[6]) * inv;
    r.m[4] =  (m[0] * m[8] - m[2] * m[6]) * inv;
    r.m[5] = -(m[0] * m[5] - m[2] * m[3]) * inv;
    r.m[6] =  (m[3] * m[7] - m[4] * m[6]) * inv;
    r.m[7] = -(m[0] * m[7] - m[1] * m[6]) * inv;
    r.m[8] =  (m[0] * m[4] - m[1] * m[3]) * inv;
    return r;
}

// XYZ (D50) -> linear Rec.709 (D65) via Bradford chromatic adaptation.
// Fixed matrices: Bradford cone response, D50/D65 white points, and the
// sRGB/Rec.709 XYZ(D65)->RGB matrix (IEC 61966-2-1).
Mat3 xyzD50ToRec709() {
    static const float bradford[9] = {
        0.8951f,  0.2664f, -0.1614f,
       -0.7502f,  1.7135f,  0.0367f,
        0.0389f, -0.0685f,  1.0296f,
    };
    const float wpD50[3] = {0.9642f, 1.0f, 0.8249f};
    const float wpD65[3] = {0.9505f, 1.0f, 1.0890f};

    float srcCone[3], dstCone[3], adapt[9] = {1,0,0, 0,1,0, 0,0,1};
    for (int i = 0; i < 3; ++i) {
        srcCone[i] = bradford[i*3+0]*wpD50[0] + bradford[i*3+1]*wpD50[1] + bradford[i*3+2]*wpD50[2];
        dstCone[i] = bradford[i*3+0]*wpD65[0] + bradford[i*3+1]*wpD65[1] + bradford[i*3+2]*wpD65[2];
    }
    // D = diag(dstCone/srcCone) folded into Bradford: M = B^-1 * D * B
    Mat3 B{}; for (int i = 0; i < 9; ++i) B.m[i] = bradford[i];
    Mat3 D{}; D.m[0]=dstCone[0]/srcCone[0]; D.m[4]=dstCone[1]/srcCone[1]; D.m[8]=dstCone[2]/srcCone[2];
    const Mat3 adaptM = mul3(inv3(B), mul3(D, B));

    static const float xyz2rgb[9] = {
        3.2406f, -1.5372f, -0.4986f,
       -0.9689f,  1.8758f,  0.0415f,
        0.0557f, -0.2040f,  1.0570f,
    };
    Mat3 RGB{}; for (int i = 0; i < 9; ++i) RGB.m[i] = xyz2rgb[i];
    return mul3(RGB, adaptM);
}

bool isIdentity3(const float* m) {
    return m[0] == 1 && m[4] == 1 && m[8] == 1
        && m[1] == 0 && m[2] == 0 && m[3] == 0
        && m[5] == 0 && m[6] == 0 && m[7] == 0;
}

// Hermite smoothstep with clamped edges: 0 for x <= e0, 1 for x >= e1.
// The tone stages blend their endpoint remaps in with this so each control
// stays inside its tonal region.
inline float smoothstepf(float e0, float e1, float x) {
    const float t = std::min(std::max((x - e0) / (e1 - e0), 0.0f), 1.0f);
    return t * t * (3.0f - 2.0f * t);
}

// ---- Detail controls (COL-15): luminance-only unsharp mask. ----
// Both Sharpness (stage 21) and Detail (stage 22) run the same operator at
// different scales: compute the Rec.709 luma plane, blur it with a separable
// Gaussian of the given radius (px), then add `amount * (luma - blur)` to
// EVERY channel equally — chroma and hue are preserved (no chroma halos).
// Sharpness uses radius 1.5 px (edge scale), Detail radius 0.75 px (fine
// texture), per COL-15's "edge sharpness and fine-texture contrast on
// separate scales". Amount = 0.5 * (v/100) from the [-100,100] slider,
// clamped to [-0.5, 0.5]: +100 adds half the local high-pass delta (crisp),
// -100 subtracts half of it (soft). The kernel is a 4-tap discrete Gaussian
// (sigma = radius) with clamped edges; taps sum to 1 so a flat region is
// bit-identical (its blur equals its value, the delta is exactly 0).
void unsharpLumaImpl(ImageF& img, float radius, float amount) {
    const uint32_t w = img.w, h = img.h;
    if (w < 2 || h < 2)
        return; // a 1-px image has no local contrast to sharpen

    // Luma plane (Rec.709 weights, same as stage 18).
    const size_t n = static_cast<size_t>(w) * h;
    std::vector<float> luma(n);
    for (size_t i = 0; i < n; ++i) {
        const float r = img.rgb[i * 3 + 0];
        const float g = img.rgb[i * 3 + 1];
        const float b = img.rgb[i * 3 + 2];
        luma[i] = 0.2126f * r + 0.7152f * g + 0.0722f * b;
    }

    // Separable blur: horizontal then vertical, clamped edges. 4 taps at
    // floor(radius) spacing approximate a Gaussian of sigma = radius.
    const int step = static_cast<int>(radius < 1.0f ? 1.0f : std::floor(radius));
    const float c0 = std::exp(-0.5f * (1.0f * 1.0f) / (radius * radius));
    const float c1 = std::exp(-0.5f * (2.0f * 2.0f) / (radius * radius));
    const float norm = 1.0f + 2.0f * (c0 + c1);

    std::vector<float> tmp(n);
    for (uint32_t y = 0; y < h; ++y) {
        const float* row = &luma[static_cast<size_t>(y) * w];
        for (uint32_t x = 0; x < w; ++x) {
            const int xm = std::max<int>(static_cast<int>(x) - step, 0);
            const int xp = std::min(static_cast<int>(x) + step, static_cast<int>(w) - 1);
            const int xm2 = std::max<int>(static_cast<int>(x) - 2 * step, 0);
            const int xp2 = std::min(static_cast<int>(x) + 2 * step, static_cast<int>(w) - 1);
            const float s = row[x] + (row[xm] + row[xp]) * c0 + (row[xm2] + row[xp2]) * c1;
            tmp[static_cast<size_t>(y) * w + x] = s / norm;
        }
    }
    std::vector<float> blur(n);
    for (uint32_t y = 0; y < h; ++y) {
        const int ym = std::max<int>(static_cast<int>(y) - step, 0);
        const int yp = std::min(static_cast<int>(y) + step, static_cast<int>(h) - 1);
        const int ym2 = std::max<int>(static_cast<int>(y) - 2 * step, 0);
        const int yp2 = std::min(static_cast<int>(y) + 2 * step, static_cast<int>(h) - 1);
        for (uint32_t x = 0; x < w; ++x) {
            const float v = tmp[static_cast<size_t>(y) * w + x];
            const float s = v + (tmp[static_cast<size_t>(ym) * w + x]
                              + tmp[static_cast<size_t>(yp) * w + x]) * c0
                       + (tmp[static_cast<size_t>(ym2) * w + x]
                              + tmp[static_cast<size_t>(yp2) * w + x]) * c1;
            blur[static_cast<size_t>(y) * w + x] = s / norm;
        }
    }

    // Add the scaled high-pass delta to every channel equally.
    for (size_t i = 0; i < n; ++i) {
        const float d = amount * (luma[i] - blur[i]);
        img.rgb[i * 3 + 0] += d;
        img.rgb[i * 3 + 1] += d;
        img.rgb[i * 3 + 2] += d;
    }
}

// ---- Noise reduction (DN-01..DN-08, spatial half). ----
// Two independent stages, both on the demosaiced, color-transformed RGB
// BEFORE any tone control (see the stage-order comment in Develop.h for the
// full reasoning: noise is a property of the sensor signal, and the later
// sharpening/detail unsharp masks amplify what survives). Both take
// strength in [0,1] (Grade stores [0,100]; the caller divides). Both are
// edge-aware: a small bilateral range weight exp(-dl^2 / (2*sr^2)) on
// luminance differences suppresses taps across an edge, so noise flattens
// in flat regions while real edges survive. The spatial kernel is the SAME
// 4-tap separable Gaussian as the detail stages (step = floor(radius),
// clamped edges, taps sum to 1), so a flat region's blur equals its value
// exactly — the stages are bit-identical on flat input at any strength.
//
// Radius / sigma_r mapping (documented per the request):
//   chroma stage: radius 2 px (color blotches are low-frequency; a wider
//     kernel smooths them without touching luma detail), sigma_r = 0.10
//     of the local luma scale — chroma offsets ride on luma structure, so
//     the range gate is generous.
//   luma stage: radius 1 px (luma noise is high-frequency; one-pixel taps
//     are enough and keep the operator cheap), sigma_r = 0.05 — tighter
//     than chroma so real luminance texture is not mistaken for noise.
// sigma_r values are absolute (linear working space, midgray 0.18): luma
// differences beyond ~2*sigma_r (0.10 resp. 0.20) are treated as structure.
void denoiseChromaImpl(ImageF& img, float strength) {
    const uint32_t w = img.w, h = img.h;
    if (w < 2 || h < 2 || strength <= 0.0f)
        return;

    const size_t n = static_cast<size_t>(w) * h;
    // Luma plane and the two chroma offsets c = channel - luma.
    std::vector<float> luma(n);
    std::vector<float> cr(n), cb(n);
    for (size_t i = 0; i < n; ++i) {
        const float r = img.rgb[i * 3 + 0];
        const float g = img.rgb[i * 3 + 1];
        const float b = img.rgb[i * 3 + 2];
        const float y = 0.2126f * r + 0.7152f * g + 0.0722f * b;
        luma[i] = y;
        cr[i] = r - y;
        cb[i] = b - y;
    }

    // 4-tap separable Gaussian, radius 2 px (same shape as unsharpLuma's).
    const int step = 2;
    const float radius = 2.0f;
    const float c0 = std::exp(-0.5f / (radius * radius));
    const float c1 = std::exp(-2.0f / (radius * radius));
    // Bilateral range gate on luma differences (edge-aware chroma).
    const float sr = 0.10f;
    const float inv2sr2 = 1.0f / (2.0f * sr * sr);

    // Edge-aware separable blur of one chroma plane: horizontal then
    // vertical pass, each tap weighted by the Gaussian spatial weight AND
    // the range weight against the center pixel's luma. The center tap has
    // range weight 1 and spatial weight 1, so a flat plane (blur == value)
    // reproduces itself exactly.
    const auto blurPlane = [&](const std::vector<float>& plane, std::vector<float>& out) {
        std::vector<float> tmp(n);
        for (uint32_t y = 0; y < h; ++y) {
            const float* row = &plane[static_cast<size_t>(y) * w];
            const float* yrow = &luma[static_cast<size_t>(y) * w];
            for (uint32_t x = 0; x < w; ++x) {
                const int xm = std::max<int>(static_cast<int>(x) - step, 0);
                const int xp = std::min<int>(static_cast<int>(x) + step, static_cast<int>(w) - 1);
                const int xm2 = std::max<int>(static_cast<int>(x) - 2 * step, 0);
                const int xp2 = std::min<int>(static_cast<int>(x) + 2 * step, static_cast<int>(w) - 1);
                float sw = 1.0f, s = 0.0f;
                const auto tap = [&](int xx, float c) {
                    const float dl = yrow[xx] - yrow[x];
                    const float rw = std::exp(-dl * dl * inv2sr2);
                    s += (row[xx] - row[x]) * c * rw;
                    sw += c * rw;
                };
                tap(xm, c0); tap(xp, c0); tap(xm2, c1); tap(xp2, c1);
                tmp[static_cast<size_t>(y) * w + x] = row[x] + s / sw;
            }
        }
        out.assign(n, 0.0f);
        for (uint32_t y = 0; y < h; ++y) {
            const int ym = std::max<int>(static_cast<int>(y) - step, 0);
            const int yp = std::min<int>(static_cast<int>(y) + step, static_cast<int>(h) - 1);
            const int ym2 = std::max<int>(static_cast<int>(y) - 2 * step, 0);
            const int yp2 = std::min<int>(static_cast<int>(y) + 2 * step, static_cast<int>(h) - 1);
            for (uint32_t x = 0; x < w; ++x) {
                const float v = tmp[static_cast<size_t>(y) * w + x];
                const float yc = luma[static_cast<size_t>(y) * w + x];
                float sw = 1.0f, s = 0.0f;
                const auto tap = [&](int yy, float c) {
                    const float dl = luma[static_cast<size_t>(yy) * w + x] - yc;
                    const float rw = std::exp(-dl * dl * inv2sr2);
                    s += (tmp[static_cast<size_t>(yy) * w + x] - v) * c * rw;
                    sw += c * rw;
                };
                tap(ym, c0); tap(yp, c0); tap(ym2, c1); tap(yp2, c1);
                out[static_cast<size_t>(y) * w + x] = v + s / sw;
            }
        }
    };
    std::vector<float> bcr(n), bcb(n);
    blurPlane(cr, bcr);
    blurPlane(cb, bcb);

    // Blend: out = (1-s)*c + s*blur(c), accumulated center-relative as
    // c + s*(blur(c) - c) so a flat chroma region is bit-identical at any
    // strength (the delta is exactly 0 there — no float-rounding drift).
    // Luma is untouched. Green's chroma offset is reconstructed so the
    // luma-weighted chroma sum stays zero (0.2126*cr + 0.7152*cg +
    // 0.0722*cb = 0) on the blended offsets too — the reconstructed
    // pixel's Rec.709 luma is exactly y. When both blended chroma offsets
    // equal the originals the pixel keeps its exact original bytes (the
    // reconstruction would otherwise round y + 0 + 0 differently).
    for (size_t i = 0; i < n; ++i) {
        const float y = luma[i];
        const float dr = strength * (bcr[i] - cr[i]);
        const float db = strength * (bcb[i] - cb[i]);
        if (dr == 0.0f && db == 0.0f)
            continue; // flat chroma: keep the original pixel exactly
        const float newCr = cr[i] + dr;
        const float newCb = cb[i] + db;
        const float newCg = -(0.2126f * newCr + 0.0722f * newCb) / 0.7152f;
        img.rgb[i * 3 + 0] = y + newCr;
        img.rgb[i * 3 + 1] = y + newCg;
        img.rgb[i * 3 + 2] = y + newCb;
    }
}

// Spatial (luma) denoise — stage 8. Edge-preserving smoothing of the luma
// plane: per pixel, a weighted average of the 3x3 neighborhood whose weight
// is the Gaussian spatial weight (radius 1 px, so the 8 neighbors at
// distance 1 and sqrt(2)) times the bilateral range weight
// exp(-dl^2 / (2*sr^2)) on the LUMA difference to the center. Noise —
// small, sign-random deviations — averages toward the neighborhood mean,
// while a tap across a real edge (|dl| >> sr) collapses to ~0 weight and
// the edge survives. The smoothed luma is blended by strength and the
// DELTA (out - in) is added to r, g, b equally — the unsharpLuma idiom —
// so chroma and hue are preserved. A flat region is bit-identical at any
// strength (all taps equal the center, the weighted average is the center).
// sigma_r = 0.05 in the linear working space (midgray 0.18): luma
// differences above ~0.1 read as structure, below it as noise.
void denoiseLumaImpl(ImageF& img, float strength) {
    const uint32_t w = img.w, h = img.h;
    if (w < 3 || h < 3 || strength <= 0.0f)
        return; // a 1-2 px image has no neighborhood to average

    const size_t n = static_cast<size_t>(w) * h;
    std::vector<float> luma(n);
    for (size_t i = 0; i < n; ++i)
        luma[i] = 0.2126f * img.rgb[i * 3 + 0]
                + 0.7152f * img.rgb[i * 3 + 1]
                + 0.0722f * img.rgb[i * 3 + 2];

    const float sr = 0.05f;
    const float inv2sr2 = 1.0f / (2.0f * sr * sr);
    // Gaussian spatial weights for the 3x3 neighborhood (sigma = 1 px):
    // center 1, edge neighbors exp(-1/2), diagonal neighbors exp(-1).
    const float we = std::exp(-0.5f), wd = std::exp(-1.0f);

    std::vector<float> smooth(n);
    for (uint32_t y = 0; y < h; ++y) {
        const int ym = std::max<int>(static_cast<int>(y) - 1, 0);
        const int yp = std::min<int>(static_cast<int>(y) + 1, static_cast<int>(h) - 1);
        for (uint32_t x = 0; x < w; ++x) {
            const int xm = std::max<int>(static_cast<int>(x) - 1, 0);
            const int xp = std::min<int>(static_cast<int>(x) + 1, static_cast<int>(w) - 1);
            const float c = luma[static_cast<size_t>(y) * w + x];
            // Center-relative accumulation (sum of weighted DIFFERENCES):
            // a flat neighborhood sums to exactly 0, so a flat region
            // reproduces itself bit-exactly at any strength.
            float sw = 1.0f, s = 0.0f;
            const auto tap = [&](int yy, int xx, float ws) {
                const float dl = luma[static_cast<size_t>(yy) * w + xx] - c;
                const float rw = std::exp(-dl * dl * inv2sr2);
                s += (luma[static_cast<size_t>(yy) * w + xx] - c) * ws * rw;
                sw += ws * rw;
            };
            tap(ym, xm, wd); tap(ym, x, we); tap(ym, xp, wd);
            tap(y, xm, we);                 tap(y, xp, we);
            tap(yp, xm, wd); tap(yp, x, we); tap(yp, xp, wd);
            // The bilateral sum sw is at least 1 (the center tap's weight),
            // so the quotient is a bounded local mean — noise averages
            // toward the neighborhood, never amplified.
            smooth[static_cast<size_t>(y) * w + x] = c + s / sw;
        }
    }

    // Blend by strength as a center-relative delta, d = s*(smooth - in): a
    // flat region (smooth == in) is bit-identical at any strength — the
    // delta is exactly 0, no float-rounding drift. The delta is added to
    // every channel equally (chroma/hue preserved).
    for (size_t i = 0; i < n; ++i) {
        const float d = strength * (smooth[i] - luma[i]);
        img.rgb[i * 3 + 0] += d;
        img.rgb[i * 3 + 1] += d;
        img.rgb[i * 3 + 2] += d;
    }
}

// ---- Tonemapping (COL-16). ----
// ACES: the Narkowicz 2015 fit (see Develop.h for the version/working-space/
// target-display record). Monotone, clamped to [0,1].
inline float acesFit(float x) {
    const float a = 2.51f, b = 0.03f, c = 2.43f, d = 0.59f, e = 0.14f;
    const float num = x * (a * x + b);
    const float den = x * (c * x + d) + e;
    const float y = den > 0.0f ? num / den : 0.0f;
    return std::min(std::max(y, 0.0f), 1.0f);
}

// AgX: 2022 Filmic AgX essential fit (Troy Sobotka), minimal implementation
// after Benjamin Wrensch (iolite) — constants verbatim from that MIT-licensed
// minimal fit; see Develop.h for the full COL-16 record. The 6th-order
// contrast polynomial is used (it is monotone on [0,1]; the 7th-order variant
// is not). Punchy look: power 1.35, sat 1.4. Output is Rec.709-gamma-2.2
// encoded, which the bridge's Rec.709 OETF then treats as display linear.
inline float agxContrastApprox(float x) {
    const float x2 = x * x;
    const float x4 = x2 * x2;
    return 15.5f * x4 * x2 - 40.14f * x4 * x + 31.96f * x4
         - 6.868f * x2 * x + 0.4298f * x2 + 0.1191f * x - 0.00232f;
}

// One AgX channel: inset (done by the caller), log2 encode, contrast.
// The contrast fit is clamped to [0,1] — the sigmoid's intended range: the
// 6th-order polynomial dips to -0.00232 at t=0 (an artifact of the fit, not
// a designed toe), and the Punchy look's pow() must never see a negative
// base (NaN guard; GLSL pow of a negative base is undefined for the same
// reason).
inline float agxEncode(float v, float minEv, float maxEv) {
    if (v <= 0.0f)
        return 0.0f;
    float t = std::log2(v / 0.18f);
    t = std::min(std::max(t, minEv), maxEv);
    t = (t - minEv) / (maxEv - minEv);
    return std::min(std::max(agxContrastApprox(t), 0.0f), 1.0f);
}

void tonemapFrameImpl(ImageF& img, int mode) {
    // Row-parallel path only for a full frame (rgb.size() == w*h*3): this
    // impl is shared with developEncoded (Transfer.cpp) and
    // applyManagedLutStage (Color.cpp), which may pass other layouts.
    // Contract: each row writes only its own rgb elements.
    const bool rowParallel = img.rgb.size()
        == static_cast<size_t>(img.w) * img.h * 3;
    if (mode == 1) {
        // ACES: per-channel fit on the linear working values.
        // Parallel: per-output-row; reads only that row, writes only it.
        if (rowParallel) {
            const size_t rowElems = static_cast<size_t>(img.w) * 3;
            parallelForRows(img.h, [&](size_t y0, size_t y1) {
                for (size_t i = y0 * rowElems; i < y1 * rowElems; ++i)
                    img.rgb[i] = acesFit(img.rgb[i]);
            });
        } else {
            for (auto& v : img.rgb)
                v = acesFit(v);
        }
        return;
    }
    if (mode < 2 || mode > 5)
        return;

    // AgX: inset -> log2 encode clamped to [-12.47393, 4.026069] EV around
    // 0.18 -> 6th-order contrast approx -> LOOK variant (below) -> outset ->
    // gamma 2.2. tonemap 2..5 select the look that Sobotka's AgX calls an
    // "appearance"/look: a per-channel ASC-CDL-style op between the sigmoid
    // and the outset. Provenance of each look's constants (see Develop.h for
    // the full COL-16 record):
    //   2 Punchy   — config.ocio look "Punchy": power 1.35, sat 1.4. This is
    //                the look the minimal fit shipped with; kept bit-exactly
    //                as it was (byte-identical rendering for old grades is a
    //                hard requirement, pinned by tests). NOTE the minimal
    //                fit's evaluation order (luma taken BEFORE the power, the
    //                pre-2025.04.20 iolite form) is part of value 2.
    //   3 Golden   — config.ocio look "Golden": slope (1, 0.9, 0.5),
    //                power 0.8, sat 1.3, ASC-CDL order per the upstream
    //                look: slope, then power, then sat about Rec.709 luma
    //                (luma computed from the POST-power values, the current
    //                iolite form).
    //   4 Greyscale— Blender's AgX config (EaryChow/AgX, the config Blender
    //                ships) look "AgX - Greyscale": BT.2020 luma weights
    //                (0.2589235355689848, 0.6104985346066525,
    //                0.13057792982436284 — their MatrixTransform rows
    //                verbatim; the post-inset AgX space is 2020-primaries),
    //                expressed here as sat = 0 about that luma. Blender
    //                applies the matrix in the linear domain, we apply it in
    //                the post-sigmoid look slot (where iolite's looks also
    //                live) — same look, essential-fit evaluation point.
    //   5 Base     — Sobotka's plain "AgX Base": identity look. The sigmoid
    //                alone; what iolite's minimal fit calls AGX_LOOK 0
    //                ("Default").
    struct AgxLook {
        float slope[3]; // ASC CDL slope (per-channel gain, pre-power)
        float power[3]; // ASC CDL power (per-channel gamma post-slope)
        float sat;      // saturation about lumaW, post-power
        float lumaW[3]; // luma weights for the sat op (see per-look notes)
        bool punchyLegacyOrder; // value 2 only: luma from PRE-power values
    };
    static const AgxLook looks[4] = {
        // 2 Punchy (legacy minimal-fit evaluation order, see above)
        {{1.0f, 1.0f, 1.0f}, {1.35f, 1.35f, 1.35f}, 1.4f,
         {0.2126f, 0.7152f, 0.0722f}, true},
        // 3 Golden (ASC CDL: Rec.709 luma for the sat op)
        {{1.0f, 0.9f, 0.5f}, {0.8f, 0.8f, 0.8f}, 1.3f,
         {0.2126f, 0.7152f, 0.0722f}, false},
        // 4 Greyscale (slope 1, power 1, sat 0: pure luma)
        {{1.0f, 1.0f, 1.0f}, {1.0f, 1.0f, 1.0f}, 0.0f,
         {0.2589235355689848f, 0.6104985346066525f, 0.13057792982436284f}, false},
        // 5 Base (identity: slope 1, power 1, sat 1)
        {{1.0f, 1.0f, 1.0f}, {1.0f, 1.0f, 1.0f}, 1.0f,
         {0.2126f, 0.7152f, 0.0722f}, false},
    };
    const AgxLook& look = looks[mode - 2];

    static const float inset[9] = {
        0.856627153315983f, 0.0951212405381588f, 0.0482516061458583f,
        0.137318972929847f, 0.761241990602591f, 0.101439036467562f,
        0.11189821299995f,  0.0767994186031903f, 0.811302368396859f,
    };
    static const float outset[9] = {
        1.1271005818144366432f, -0.1106066430966032116f, -0.016493938717834568157f,
        -0.14132976349843826565f, 1.1578237022162717623f, -0.01649393871783425265f,
        -0.14132976349843824772f, -0.11060664309660291788f, 1.2519364065950402828f,
    };
    static const float minEv = -12.47393f, maxEv = 4.026069f;

    // Parallel: per-output-row over 3-float pixels; each row reads and
    // writes only its own pixels (inset/outset/looks are const tables).
    const auto agxRows = [&](size_t iBegin, size_t iEnd) {
        for (size_t i = iBegin; i < iEnd; i += 3) {
            float v[3];
            for (int c = 0; c < 3; ++c) {
                const float r = img.rgb[i + 0], g = img.rgb[i + 1], b = img.rgb[i + 2];
                v[c] = inset[c * 3 + 0] * r + inset[c * 3 + 1] * g + inset[c * 3 + 2] * b;
                v[c] = agxEncode(v[c], minEv, maxEv);
            }
            if (look.punchyLegacyOrder) {
                // Punchy exactly as the minimal fit shipped it (pre-2025.04.20
                // iolite order): luma from the sigmoid output, then power, then
                // sat around that luma. Bit-for-bit the old code path.
                const float luma = look.lumaW[0] * v[0] + look.lumaW[1] * v[1]
                                 + look.lumaW[2] * v[2];
                for (int c = 0; c < 3; ++c)
                    v[c] = luma + look.sat * (std::pow(v[c], look.power[c]) - luma);
            } else {
                // ASC CDL order (current iolite / OCIO CDLTransform): slope,
                // power, THEN luma of the powered values, then sat.
                for (int c = 0; c < 3; ++c)
                    v[c] = std::pow(v[c] * look.slope[c], look.power[c]);
                const float luma = look.lumaW[0] * v[0] + look.lumaW[1] * v[1]
                                 + look.lumaW[2] * v[2];
                for (int c = 0; c < 3; ++c)
                    v[c] = luma + look.sat * (v[c] - luma);
            }
            // Outset, clamp to the display box, Rec.709 gamma 2.2.
            for (int c = 0; c < 3; ++c) {
                float o = outset[c * 3 + 0] * v[0] + outset[c * 3 + 1] * v[1] + outset[c * 3 + 2] * v[2];
                o = std::min(std::max(o, 0.0f), 1.0f);
                img.rgb[i + c] = std::pow(o, 2.2f);
            }
        }
    };
    if (rowParallel) {
        const size_t rowElems = static_cast<size_t>(img.w) * 3;
        parallelForRows(img.h, [&](size_t y0, size_t y1) {
            agxRows(y0 * rowElems, y1 * rowElems);
        });
    } else {
        agxRows(0, img.rgb.size());
    }
}

// Camera-normalized RGB (already divided by asShotNeutral) -> linear Rec.709.
// DNG 1.6 §6 ForwardMatrix path: XYZ_D50 = FM * CAL * cameraNorm.
// Documented ColorMatrix fallback: XYZ = (CAL * CM)^-1 * cameraNorm (CM is
// XYZ -> camera, so its inverse maps camera -> XYZ; CAL * CM is the full
// camera -> XYZ per the spec's cameraRGB equation read backwards).
// When BOTH matrices are identity (synthetic fixtures / metadata-less
// sources), the stage is a passthrough — an identity camera profile needs
// no colorimetric interpretation, and applying the D50->D65 Rec.709 matrix
// alone would tint neutrals.
bool buildCameraToRec709(const RawMeta& meta, float out[9]) {
    const bool hasForward = !isIdentity3(meta.forwardMatrix);
    const bool hasColor = !isIdentity3(meta.colorMatrix);
    if (!hasForward && !hasColor) {
        for (int i = 0; i < 9; ++i)
            out[i] = (i == 0 || i == 4 || i == 8) ? 1.0f : 0.0f;
        return false; // passthrough: identity profile
    }
    Mat3 cam2xyz{};
    Mat3 FM{}, CAL{}, CM{};
    for (int i = 0; i < 9; ++i) {
        FM.m[i] = meta.forwardMatrix[i];
        CAL.m[i] = meta.calibration[i];
        CM.m[i] = meta.colorMatrix[i];
    }
    if (hasForward) {
        cam2xyz = mul3(FM, CAL);
    } else {
        cam2xyz = inv3(mul3(CAL, CM));
    }
    const Mat3 total = mul3(xyzD50ToRec709(), cam2xyz);
    for (int i = 0; i < 9; ++i)
        out[i] = total.m[i];
    return true;
}

} // namespace

void xyzD50ToRec709Matrix(float out[9]) {
    const Mat3 m = xyzD50ToRec709();
    for (int i = 0; i < 9; ++i)
        out[i] = m.m[i];
}

// The develop grade stages 9-20, extracted VERBATIM from developCpu
// (E7, .cube bake): one shared definition so the grade -> .cube bake
// evaluates the SAME arithmetic, in the same order, as the render
// pipeline. A pure move: the body below is developCpu's old inline
// block with the indentation removed, nothing else. The call in
// developCpu replaces the inline block, so the rendered pixels are
// bit-identical (locked by test_develop's golden hashes).
//
// Reuse contract for the E7 bake (docs: the .cube bake must match what
// the app renders): a caller that needs "the grade's COLOR part" on an
// arbitrary set of RGB samples (a LUT lattice) calls this on a synthetic
// image; stage ORDER and float op order are this function's, never a
// re-implementation. The spatial stages (7-8 denoise, 21-22 sharpen,
// geometry) stay OUTSIDE it on purpose: they are not per-pixel pure and
// a 3D LUT cannot carry them.
static void toneStages9to14Cpu(ImageF& img, const Grade& grade) {
// ---- Stages 9-13: tone controls (owner request 2026-11-10 section 2). ----
// These run after camera->Rec.709 and before exposure, on scene-referred
// linear values (midgray = 0.18): the shadows/midtones/contrast anchors
// classify the scene, so an exposure change after them shifts the whole
// graded range uniformly instead of re-bucketing tones. Each stage is a
// per-channel scalar remap (neutrals stay neutral); only the shape of the
// curve differs. All are guarded by `!= neutral` so a neutral grade
// executes none of them (bit-identical to the pre-tone pipeline).

// Stage 9: black point (grade.blackPoint in [-100, 100], 0 = neutral).
// Endpoint remap of the toe, pinned at white: x' = lift + (1 - lift) * x
// with lift = -0.12 * bp/100 (A6 black point range shrink, owner
// request 2026-11-23: k was 0.25, which crushed 44.7% of night-frame
// pixels fully black at bp = +100; bp_measure on the night fixtures
// picked k = 0.12, which crushes 10.8% — inside the 10-15% target).
// Positive bp (lift < 0) crushes: the toe crossing zero clamps to
// black at display, and everything below white darkens toward it.
// Negative bp (lift > 0) lifts the floor — at bp = -100 the input
// floor 0 maps to 0.12 (faded/filmic blacks). The
// map is monotone increasing in x, x = 1 stays 1, and the scalar remap
// applies per channel, so neutrals stay neutral and hue order above the
// clamp is preserved.
if (grade.blackPoint != 0.0f) {
    const float lift = -0.12f * (grade.blackPoint / 100.0f);
    // Parallel: per-output-row; each row writes only its own elements.
    parallelForRows(img.h, [&](size_t y0, size_t y1) {
        const size_t rowElems = static_cast<size_t>(img.w) * 3;
        for (size_t i = y0 * rowElems; i < y1 * rowElems; ++i)
            img.rgb[i] = lift + (1.0f - lift) * img.rgb[i];
    });
}

// Stage 10: white point (grade.whitePoint in [-100, 100], 0 = neutral).
// Endpoint remap of the shoulder, mirror image of stage 9 and pinned at
// black (0 stays 0, the toe is untouched): a uniform scale. Positive
// brightens the shoulder — x' = x / (1 - 0.25*wp/100), at wp = +100 a
// scale of 4/3, so brights rise and clip at display sooner. Negative
// pulls the ceiling down — x' = x * (1 + 0.25*wp/100), at wp = -100 a
// scale of 3/4, compressing highlights into range. Monotone in x; a
// scalar per channel, so neutrals stay neutral.
if (grade.whitePoint != 0.0f) {
    const float scale = grade.whitePoint > 0.0f
        ? 1.0f / (1.0f - 0.25f * (grade.whitePoint / 100.0f))
        : 1.0f + 0.25f * (grade.whitePoint / 100.0f);
    // Parallel: per-output-row; each row writes only its own elements.
    parallelForRows(img.h, [&](size_t y0, size_t y1) {
        const size_t rowElems = static_cast<size_t>(img.w) * 3;
        for (size_t i = y0 * rowElems; i < y1 * rowElems; ++i)
            img.rgb[i] *= scale;
    });
}

// Stage 11: shadows (grade.shadows in [-100, 100], 0 = neutral).
// Gain weighted toward black, applied uniformly per pixel (diagonal
// gain — neutrals stay neutral). weight = smoothstepf(0.18, 0, mx): 1 at
// black, 0 at midgray and above; gain = 2^(strength * weight), the same
// exponential-gain idiom as temp/tint. Positive lifts shadows (2x at
// the floor when +100), negative deepens them (0.5x at -100) —
// symmetric, never zero, no inversion.
if (grade.shadows != 0.0f) {
    const float strength = grade.shadows / 100.0f;
    // Parallel: per-output-row over 3-float pixels; each row writes
    // only its own pixels.
    parallelForRows(img.h, [&](size_t y0, size_t y1) {
        const size_t rowElems = static_cast<size_t>(img.w) * 3;
        for (size_t i = y0 * rowElems; i < y1 * rowElems; i += 3) {
            const float mx = std::max(img.rgb[i], std::max(img.rgb[i + 1], img.rgb[i + 2]));
            const float wDark = smoothstepf(0.18f, 0.0f, mx); // 1 at black
            const float gain = std::pow(2.0f, strength * wDark);
            img.rgb[i + 0] *= gain;
            img.rgb[i + 1] *= gain;
            img.rgb[i + 2] *= gain;
        }
    });
}

// Stage 12: midtones (grade.midtones in [-100, 100], 0 = neutral).
// Gain weighted around midgray, the same diagonal-gain shape as
// shadows. weight = smoothstepf(0, 0.18, mx) * (1 - smoothstepf(0.18,
// 0.72, mx)): a tent that is 0 at black, 1 at midgray (0.18) and 0 again
// by 0.72, so shadows and highlights keep their own controls; gain =
// 2^(strength * weight). Positive brightens mids, negative darkens them.
if (grade.midtones != 0.0f) {
    const float strength = grade.midtones / 100.0f;
    // Parallel: per-output-row over 3-float pixels; each row writes
    // only its own pixels.
    parallelForRows(img.h, [&](size_t y0, size_t y1) {
        const size_t rowElems = static_cast<size_t>(img.w) * 3;
        for (size_t i = y0 * rowElems; i < y1 * rowElems; i += 3) {
            const float mx = std::max(img.rgb[i], std::max(img.rgb[i + 1], img.rgb[i + 2]));
            const float wMid = smoothstepf(0.0f, 0.18f, mx)
                            * (1.0f - smoothstepf(0.18f, 0.72f, mx));
            const float gain = std::pow(2.0f, strength * wMid);
            img.rgb[i + 0] *= gain;
            img.rgb[i + 1] *= gain;
            img.rgb[i + 2] *= gain;
        }
    });
}

// Stage 13: contrast (grade.contrast in [-100, 100], 0 = neutral).
// Linear slope around the midgray pivot in scene-referred space:
// x' = pivot + (x - pivot) * slope, pivot = 0.18, slope = 1 + c with
// c = contrast/100. +100 doubles the distance from midgray (slope 2),
// -100 flattens it to zero slope (all tones collapse to the pivot, no
// inversion). Monotone for every setting; every channel of a neutral
// pixel moves identically, so neutrals stay neutral.
if (grade.contrast != 0.0f) {
    const float c = grade.contrast / 100.0f;
    const float slope = 1.0f + c;
    const float pivot = 0.18f;
    // Parallel: per-output-row; each row writes only its own elements.
    parallelForRows(img.h, [&](size_t y0, size_t y1) {
        const size_t rowElems = static_cast<size_t>(img.w) * 3;
        for (size_t i = y0 * rowElems; i < y1 * rowElems; ++i)
            img.rgb[i] = pivot + (img.rgb[i] - pivot) * slope;
    });
}

// ---- Stage 14: exposure as 2^ev. ----
if (grade.exposureEv != 0.0f) {
    const float scale = std::pow(2.0f, grade.exposureEv);
    // Parallel: per-output-row; each row writes only its own elements.
    parallelForRows(img.h, [&](size_t y0, size_t y1) {
        const size_t rowElems = static_cast<size_t>(img.w) * 3;
        for (size_t i = y0 * rowElems; i < y1 * rowElems; ++i)
            img.rgb[i] *= scale;
    });
}

}

void applyToneColorStagesCpu(ImageF& img, const Grade& grade, const ImageF* stage15Source) {
toneStages9to14Cpu(img, grade);

// ---- Stage 15: highlights, LOCAL tone mapping (grade.highlights in [-100, 100]). ----
// Replaces the old global shoulder (2026-11-30, owner priority): see applyHighlightsLocal.
// 0 = exact bypass (this branch is not entered).
if (grade.highlights != 0.0f) {
    if (stage15Source != nullptr) {
        ImageF src14 = *stage15Source;
        toneStages9to14Cpu(src14, grade);
        applyHighlightsLocal(img, grade, &src14);
    } else {
        applyHighlightsLocal(img, grade, nullptr);
    }
}

// ---- Stage 16: temperature (grade.tempK, 2000..50000, neutral 5600). ----
// Warm/cool adjustment in linear space around the as-shot state: a
// smooth red/blue push proportional to log2(tempK/5600), applied as a
// diagonal gain so neutrals stay neutral (no cast on gray).
// Skipped when the grade requests the camera's as-shot WB
// (grade.asShot true): asShotNeutral (stage 5) already carries the
// recorded WB, and an as-shot grade is equivalent to tempK 5600 /
// tint 0 — both stages would be no-ops anyway. Manual values stay
// stored in tempK/tint and come back the moment asShot is false.
// Also skipped while a DCP profile is active (grade.dcp, WP 6.3): the
// user's temperature/tint went into the profile's white solve instead.
if (!grade.asShot && grade.dcp == nullptr) {
    const float tempShift =
        grade.tempK > 0.0f ? std::log2(grade.tempK / 5600.0f) : 0.0f;
    if (std::abs(tempShift) > 1e-4f) {
        const float warmGain = std::pow(2.0f, 0.35f * tempShift);   // red up when warm
        const float coolGain = std::pow(2.0f, -0.35f * tempShift);  // blue up when cool
        for (size_t i = 0; i < img.rgb.size(); i += 3) {
            img.rgb[i + 0] *= warmGain;
            // Green rides the geometric mean so luminance is preserved.
            img.rgb[i + 1] *= std::sqrt(warmGain * coolGain);
            img.rgb[i + 2] *= coolGain;
        }
    }
}

// ---- Stage 17: tint (grade.tint in [-100, 100], 0 = neutral). ----
// Green/magenta push on the green channel only: negative -> magenta
// (green down), positive -> green up. Smooth, bounded, neutral-safe.
// Skipped together with stage 16 when the WB source is as-shot.
if (!grade.asShot && grade.dcp == nullptr && grade.tint != 0.0f) {
    const float greenGain = std::pow(2.0f, 0.4f * (grade.tint / 100.0f));
    for (size_t i = 0; i < img.rgb.size(); i += 3)
        img.rgb[i + 1] *= greenGain;
}

// ---- Stage 18: color wheel (COL-13). ----
// Three tonal-band color offsets, one (x, y) unit-disc pair per band,
// (0, 0) = neutral. The band weights REUSE the tone-slider bands —
// shadows smoothstepf(0.18, 0, mx), midtones the 0.18-peaked tent,
// highlights smoothstepf(0.18, 0.72, mx) — which form an exact partition
// of unity, so the three wheels tile the tonal range with no
// double-counting and their anchors match the sliders. Because the
// weights sum to 1, the per-pixel offset is the WEIGHTED AVERAGE of the
// three band offsets; each axis then becomes one exponent, i.e. one
// diagonal gain per channel — the temp idiom for x (red up / blue down,
// green untouched, riding the geometric mean) and the tint idiom for y
// (green up/down, red/blue untouched). Full deflection (|x| or |y| = 1
// in the dominant band) is half a stop on its axis: smooth, bounded,
// never a cross-channel mix, so hue never twists; saturation (20) still
// runs after to scale the final chroma. The wheel center being the only
// neutral point is the spec contract ("merkez nötrdür"): an offset from
// center is a color cast by design, on grays too.
const bool wheelActive = grade.wheelShadowX != 0.0f || grade.wheelShadowY != 0.0f
                      || grade.wheelMidX != 0.0f    || grade.wheelMidY != 0.0f
                      || grade.wheelHighX != 0.0f   || grade.wheelHighY != 0.0f;
if (wheelActive) {
    for (size_t i = 0; i < img.rgb.size(); i += 3) {
        const float mx = std::max(img.rgb[i + 0],
                      std::max(img.rgb[i + 1], img.rgb[i + 2]));
        const float wDark = smoothstepf(0.18f, 0.0f, mx);
        const float wMid = smoothstepf(0.0f, 0.18f, mx)
                         * (1.0f - smoothstepf(0.18f, 0.72f, mx));
        const float wHigh = smoothstepf(0.18f, 0.72f, mx);
        const float xBlend = wDark * grade.wheelShadowX
                          + wMid  * grade.wheelMidX
                          + wHigh * grade.wheelHighX;
        const float yBlend = wDark * grade.wheelShadowY
                          + wMid  * grade.wheelMidY
                          + wHigh * grade.wheelHighY;
        img.rgb[i + 0] *= std::pow(2.0f,  0.5f * xBlend); // red: warm axis
        img.rgb[i + 1] *= std::pow(2.0f,  0.5f * yBlend); // green: tint axis
        img.rgb[i + 2] *= std::pow(2.0f, -0.5f * xBlend); // blue: cool axis
    }
}

// ---- Stage 19: split tone (COL-13). ----
// Independent hue tints for the shadow and highlight bands with a
// balance-controlled crossover: the midpoint m = 0.18 * 2^(balance/100)
// is midgray at balance 0 (the wheel-band anchor); the shadow tint
// ramps in over [0, m] (smoothstepf(m, 0, mx): 1 at black, 0 at m), the
// highlight tint over [m, 1] (smoothstepf(m, 1, mx)). Hue angle ->
// per-channel gains via raised-cosine windows 120 degrees apart (red
// peaks at 0, green 120, blue 240, half-width 120), normalized so the
// window average is 1: the tint is then a bounded push around unity
// scaled by tintAmount stops at full weight — a tint, not a recolor.
// The gain is DIAGONAL per channel (weight-scaled), so the stage never
// mixes channels; saturation (20) still runs after. -1 = off is the
// neutral default for each hue.
const bool splitActive = grade.splitShadowHue >= 0.0f
                      || grade.splitHighlightHue >= 0.0f;
if (splitActive) {
    const float m = 0.18f * std::pow(2.0f, grade.splitBalance / 100.0f);
    // Hue (degrees) -> per-channel unit-average raised-cosine windows,
    // channels 120 degrees apart: red peaks at 0, green 120, blue 240.
    // Each window is 0.5 + 0.5*cos(d) rescaled by 2 so its average over
    // the circle is 1 (mean of 0.5 + 0.5cos is 0.5): the tint pushes
    // around unity instead of lifting the whole band.
    auto hueGains = [](float hueDeg) {
        std::array<float, 3> gains{};
        for (int c = 0; c < 3; ++c) {
            const float center = 120.0f * c; // r, g, b peaks
            float d = std::abs(hueDeg - center);
            if (d > 180.0f)
                d = 360.0f - d; // circular distance
            gains[c] = 2.0f * (0.5f + 0.5f * std::cos(d * 3.14159265f / 180.0f));
        }
        return gains;
    };
    const std::array<float, 3> sh =
        grade.splitShadowHue >= 0.0f ? hueGains(grade.splitShadowHue)
                                     : std::array<float, 3>{1.0f, 1.0f, 1.0f};
    const std::array<float, 3> hl =
        grade.splitHighlightHue >= 0.0f ? hueGains(grade.splitHighlightHue)
                                        : std::array<float, 3>{1.0f, 1.0f, 1.0f};
    const float tintAmount = 0.35f; // stops at full weight
    for (size_t i = 0; i < img.rgb.size(); i += 3) {
        const float r = img.rgb[i + 0], g = img.rgb[i + 1], b = img.rgb[i + 2];
        const float mx = std::max(r, std::max(g, b));
        const float wShadow = smoothstepf(m, 0.0f, mx); // 1 at black, 0 at m
        const float wHighlight = smoothstepf(m, 1.0f, mx); // 0 at m, 1 at white
        for (int c = 0; c < 3; ++c) {
            const float gain = std::pow(
                2.0f, tintAmount * (wShadow * (sh[c] - 1.0f)
                                  + wHighlight * (hl[c] - 1.0f)));
            img.rgb[i + c] *= gain;
        }
    }
}

// ---- Stage 20: saturation (grade.saturation in [-100, 100], 0 = neutral). ----
// Chroma scaling around luma, LAST of the color stages so it scales the
// final chroma after every per-channel gain (wheel 18, split tone 19
// included): r' = luma + (r - luma) * f, same for g/b, with
// luma = 0.2126r + 0.7152g + 0.0722b (Rec.709). f = 2^(0.75 * sat/100):
// +100 scales chroma by 2^0.75 ~= 1.68, -100 by 2^-0.75 ~= 0.59 —
// symmetric in stops, never clamped to 0 chroma, so hue is preserved
// for every setting and a neutral pixel (r = g = b) is untouched (its
// chroma is 0). Monotone, no hue twists.
if (grade.saturation != 0.0f) {
    const float f = std::pow(2.0f, 0.75f * (grade.saturation / 100.0f));
    for (size_t i = 0; i < img.rgb.size(); i += 3) {
        const float luma = 0.2126f * img.rgb[i + 0]
                        + 0.7152f * img.rgb[i + 1]
                        + 0.0722f * img.rgb[i + 2];
        img.rgb[i + 0] = luma + (img.rgb[i + 0] - luma) * f;
        img.rgb[i + 1] = luma + (img.rgb[i + 1] - luma) * f;
        img.rgb[i + 2] = luma + (img.rgb[i + 2] - luma) * f;
    }
}

}

// External stage entry points (declared in Develop.h). Thin wrappers over
// the internal implementations above so developCpu and developEncoded
// (Transfer.cpp) run the SAME denoise, detail and tonemapping stages while
// the math helpers stay internal to this TU.
// ---- Stage 15: highlights as LOCAL tone mapping (contract: Develop.h, kHl*). ----
// The old stage 15 was a global shoulder on the max channel: at -100 a clipped white fell only ~0.76 EV and
// everything above P85 was squeezed together, so a lamp, a curtain and a ceiling all went the same flat grey
// (owner, wedding clip 261118_201435 at 1.0 s; Lightroom -98 keeps the lamp texture). Now only a smooth BASE
// layer of log-luminance is compressed and the detail (L - base) rides along untouched.
namespace {
inline float hlNorm(float r, float g, float b) {
    const float y = 0.2126f * r + 0.7152f * g + 0.0722f * b;
    const float m = std::max(r, std::max(g, b));
    return 0.5f * (y + m);
}
// OKLab (Ottosson 2020) of a linear Rec.709 colour, and back. Cube root as pow(|x|, 1/3) with the sign put back: the
// GLSL twin has no cbrt, and the same pow keeps CPU and GPU within float noise. Out-of-gamut (negative) input is legal.
inline float hlCbrt(float x) { return x < 0.0f ? -std::pow(-x, 1.0f / 3.0f) : std::pow(x, 1.0f / 3.0f); }
inline void hlToOklab(const float* c, float* o) {
    const float l = hlCbrt(0.4122214708f * c[0] + 0.5363325363f * c[1] + 0.0514459929f * c[2]);
    const float m = hlCbrt(0.2119034982f * c[0] + 0.6806995451f * c[1] + 0.1073969566f * c[2]);
    const float s = hlCbrt(0.0883024619f * c[0] + 0.2817188376f * c[1] + 0.6299787005f * c[2]);
    o[0] = 0.2104542553f * l + 0.7936177850f * m - 0.0040720468f * s;
    o[1] = 1.9779984951f * l - 2.4285922050f * m + 0.4505937099f * s;
    o[2] = 0.0259040371f * l + 0.7827717662f * m - 0.8086757660f * s;
}
inline void hlFromOklab(float L, float a, float b, float* c) {
    const float l0 = L + 0.3963377774f * a + 0.2158037573f * b;
    const float m0 = L - 0.1055613458f * a - 0.0638541728f * b;
    const float s0 = L - 0.0894841775f * a - 1.2914855480f * b;
    const float l = l0 * l0 * l0, m = m0 * m0 * m0, s = s0 * s0 * s0;
    c[0] = 4.0767416621f * l - 3.3077115913f * m + 0.2309699292f * s;
    c[1] = -1.2684380046f * l + 2.6097574011f * m - 0.3413193965f * s;
    c[2] = -0.0041960863f * l - 0.7034186147f * m + 1.7076147010f * s;
}
// Clamped box mean along one axis of an interleaved 2-channel low-res plane; window [i-R, i+R] clipped to the
// grid, divided by the window's own count (the GLSL passes sum in the same ascending order).
void hlBoxPass(const std::vector<float>& in, std::vector<float>& out, uint32_t lw, uint32_t lh, int radius,
               bool horizontal, bool squareFirst) {
    const int W = static_cast<int>(lw), H = static_cast<int>(lh);
    parallelForRows(lh, [&](size_t y0, size_t y1) {
        for (size_t yy = y0; yy < y1; ++yy) {
            const int y = static_cast<int>(yy);
            for (int x = 0; x < W; ++x) {
                float s0 = 0.0f, s1 = 0.0f;
                int lo, hi;
                if (horizontal) { lo = std::max(x - radius, 0); hi = std::min(x + radius, W - 1); }
                else { lo = std::max(y - radius, 0); hi = std::min(y + radius, H - 1); }
                for (int i = lo; i <= hi; ++i) {
                    const size_t idx = horizontal ? static_cast<size_t>(y) * W + i : static_cast<size_t>(i) * W + x;
                    if (squareFirst) {
                        const float v = in[idx];
                        s0 += v;
                        s1 += v * v;
                    } else {
                        s0 += in[idx * 2];
                        s1 += in[idx * 2 + 1];
                    }
                }
                const float inv = static_cast<float>(hi - lo + 1);
                const size_t o = (static_cast<size_t>(y) * W + x) * 2;
                out[o] = s0 / inv;
                out[o + 1] = s1 / inv;
            }
        }
    });
}
} // namespace

HighlightsGeometry highlightsGeometry(uint32_t w, uint32_t h) {
    HighlightsGeometry g;
    // ~kHlGridCells cells across whatever the width is: a 640 preview and a 2560 export share one grid (block 4
    // vs 16 px) and therefore one radius and one chroma reach.
    const uint32_t blk = std::max(kHlBlockMin, static_cast<uint32_t>(std::lround(static_cast<float>(w) / static_cast<float>(kHlGridCells))));
    g.block = static_cast<int>(blk);
    g.lw = (w + blk - 1) / blk;
    g.lh = (h + blk - 1) / blk;
    g.radius = std::max(1, static_cast<int>(std::lround(kHlRadiusFrac * static_cast<float>(g.lw))));
    return g;
}

float highlightsPivotLog2(float kneeRef, float gainScale) {
    return std::log2(highlightKnee(kneeRef, gainScale));
}

float highlightsShoulderEv(float d, float s) {
    if (!(d > 0.0f)) return d;
    if (s >= 0.0f) {
        // Slope r above the knee, rolled in over kHlRecoverSoft EV: drop = (1-r) * (sqrt(d^2 + w^2) - w).
        // Derivative of d' is 1 - s(1-r) d / sqrt(d^2+w^2) >= r > 0: strictly monotone, C1 at d = 0.
        const float drop = (1.0f - kHlRecoverSlope) * (std::sqrt(d * d + kHlRecoverSoft * kHlRecoverSoft) - kHlRecoverSoft);
        return d - s * drop;
    }
    const float t = -s;
    return d + t * (d * kHlLiftEv / (d + kHlLiftEv));
}

void highlightsBaseLayer(const ImageF& im, std::vector<float>& base, std::vector<float>& guide, HighlightsGeometry* geoOut,
                         std::vector<float>* chroma, float gainScale) {
    const HighlightsGeometry geo = highlightsGeometry(im.w, im.h);
    if (geoOut) *geoOut = geo;
    const size_t lpx = static_cast<size_t>(geo.lw) * geo.lh;
    base.assign(lpx * 2, 0.0f);
    guide.assign(lpx, 0.0f);
    if (chroma) chroma->assign(lpx * 3, 0.0f);
    if (im.w == 0 || im.h == 0) return;
    // I = log2(block mean of norm). Block sums run row-major inside the block (the GLSL pass's order). The optional
    // chroma plane: per cell (sum w*a/L, sum w*b/L, sum w) / pixel count over the RELIABLE pixels (unclipped, bright
    // enough for a clean chroma), w = (1 - P) * smoothstep(kHlChromaLo, kHlChromaHi, max channel / gain).
    const float cLo = kHlClipLo * gainScale, cHi = kHlClipHi * gainScale;
    const float rLo = kHlChromaLo * gainScale, rHi = kHlChromaHi * gainScale;
    std::vector<float> I(lpx);
    parallelForRows(geo.lh, [&](size_t y0, size_t y1) {
        for (size_t ly = y0; ly < y1; ++ly) {
            for (uint32_t lx = 0; lx < geo.lw; ++lx) {
                const uint32_t bs = static_cast<uint32_t>(geo.block);
                const uint32_t x0 = lx * bs, y0p = static_cast<uint32_t>(ly) * bs;
                const uint32_t x1 = std::min(x0 + bs, im.w), y1p = std::min(y0p + bs, im.h);
                float sum = 0.0f, sa = 0.0f, sb = 0.0f, sw = 0.0f;
                for (uint32_t y = y0p; y < y1p; ++y)
                    for (uint32_t x = x0; x < x1; ++x) {
                        const float* p = &im.rgb[(static_cast<size_t>(y) * im.w + x) * 3];
                        sum += hlNorm(p[0], p[1], p[2]);
                        if (chroma) {
                            const float mx = std::max(p[0], std::max(p[1], p[2]));
                            const float w = (1.0f - smoothstepf(cLo, cHi, mx)) * smoothstepf(rLo, rHi, mx);
                            if (w > 0.0f) {
                                float lab[3];
                                hlToOklab(p, lab);
                                const float il = 1.0f / std::max(lab[0], 1e-6f);
                                sa += w * lab[1] * il;
                                sb += w * lab[2] * il;
                                sw += w;
                            }
                        }
                    }
                const float cnt = static_cast<float>((x1 - x0) * (y1p - y0p));
                const float mean = sum / cnt;
                I[ly * geo.lw + lx] = std::log2(std::max(mean, 1e-6f));
                if (chroma) {
                    float* o = &(*chroma)[(ly * geo.lw + lx) * 3];
                    o[0] = sa / cnt; o[1] = sb / cnt; o[2] = sw / cnt;
                }
            }
        }
    });
    // Self-guided guided filter on I (He et al.): a = var/(var+eps), b = mean - a*mean, q = mean(a)*I + mean(b).
    std::vector<float> t1(lpx * 2), t2(lpx * 2);
    hlBoxPass(I, t1, geo.lw, geo.lh, geo.radius, true, true);   // H: (mean I, mean I^2)
    hlBoxPass(t1, t2, geo.lw, geo.lh, geo.radius, false, false); // V
    for (size_t i = 0; i < lpx; ++i) {                                  // (a, b)
        const float m = t2[i * 2], mm = t2[i * 2 + 1];
        const float var = std::max(mm - m * m, 0.0f);
        const float a = var / (var + kHlGuideEps);
        t2[i * 2] = a;
        t2[i * 2 + 1] = m - a * m;
    }
    hlBoxPass(t2, t1, geo.lw, geo.lh, geo.radius, true, false);  // H of (a, b)
    hlBoxPass(t1, t2, geo.lw, geo.lh, geo.radius, false, false); // V of (a, b)
    guide = I;
    base = std::move(t2);  // (mean a, mean b) per low-res cell; the full-res stage evaluates q = ma * L + mb
}

void applyHighlightsLocal(ImageF& img, const Grade& grade, const ImageF* src14) {
    if (grade.highlights == 0.0f || img.w == 0 || img.h == 0) return;
    const float gainScale = std::pow(2.0f, grade.exposureEv);
    const float pivot = highlightsPivotLog2(grade.highlightKneeRef, gainScale);
    const float s = -grade.highlights / 100.0f;  // recovery -> +1, lift -> -1
    const ImageF* src = src14 != nullptr ? src14 : &img;
    const int W = static_cast<int>(img.w);

    std::vector<float> base, guide, chroma;
    HighlightsGeometry geo;
    highlightsBaseLayer(*src, base, guide, &geo, s > 0.0f ? &chroma : nullptr, gainScale);

    // Per pixel: L = log2(norm) of the (unmodified) pixel. The BASE q is the guided-filter output of the 4
    // neighbouring low-res cells (q_i = a_i * I_i + b_i, smooth, texture-free), blended with bilinear weights times
    // a range weight on |L - I_i| (joint bilateral upsampling: the pixel's own L only decides which cells may
    // vote, so a dark cell never votes for a bright pixel and the base stays smooth). The pixel is multiplied by
    // ONE scalar 2^((q' - q) - (1 - wD) * detail'): wD = 1 is the plain "only the base moves"; wD < 1 near clipping.
    // Recovery direction only: the pixel's own clip proximity P drives the detail damping and the clipped-colour
    // move (OKLab chroma toward the reliable chroma of the 4 base cells). Everything reads the pixel itself and the
    // low-res planes, never a full-res neighbour, so nothing leaks past the pixels that are themselves near the clip.
    const float inv = 1.0f / static_cast<float>(geo.block);
    const float lwm1 = static_cast<float>(geo.lw - 1), lhm1 = static_cast<float>(geo.lh - 1);
    const int lw = static_cast<int>(geo.lw), lh = static_cast<int>(geo.lh);
    const float cLo = kHlClipLo * gainScale, cHi = kHlClipHi * gainScale;
    parallelForRows(img.h, [&](size_t y0, size_t y1) {
        for (size_t yy = y0; yy < y1; ++yy) {
            const int y = static_cast<int>(yy);
            const float fy = std::min(std::max((static_cast<float>(yy) + 0.5f) * inv - 0.5f, 0.0f), lhm1);
            const int iy0 = static_cast<int>(std::floor(fy));
            const float ty = fy - static_cast<float>(iy0);
            const int iy1 = std::min(iy0 + 1, lh - 1);
            for (int x = 0; x < W; ++x) {
                float* c = &img.rgb[(static_cast<size_t>(y) * W + x) * 3];
                const float L = std::log2(std::max(hlNorm(c[0], c[1], c[2]), 1e-6f));
                const float fx = std::min(std::max((static_cast<float>(x) + 0.5f) * inv - 0.5f, 0.0f), lwm1);
                const int ix0 = static_cast<int>(std::floor(fx));
                const float tx = fx - static_cast<float>(ix0);
                const int ix1 = std::min(ix0 + 1, lw - 1);
                const int cx[4] = {ix0, ix1, ix0, ix1}, cy[4] = {iy0, iy0, iy1, iy1};
                const float bw[4] = {(1.0f - tx) * (1.0f - ty), tx * (1.0f - ty), (1.0f - tx) * ty, tx * ty};
                float prox = 0.0f;
                if (s > 0.0f) {
                    prox = smoothstepf(cLo, cHi, std::max(c[0], std::max(c[1], c[2])));
                    if (prox > 0.0f) {
                        // Reliable chroma of the neighbourhood: the SAME 4 cells and bilinear weights as the base
                        // (continuous across cells: no block steps; reach ~1 cell, so a lamp's colour cannot flow
                        // onto a clipped curtain a few cells away).
                        float na = 0.0f, nb = 0.0f, nw = 0.0f;
                        for (int k2 = 0; k2 < 4; ++k2) {
                            const float* cp = &chroma[(static_cast<size_t>(cy[k2]) * lw + cx[k2]) * 3];
                            na += bw[k2] * cp[0]; nb += bw[k2] * cp[1]; nw += bw[k2] * cp[2];
                        }
                        const float alpha = s * prox * smoothstepf(0.0f, kHlChromaConf, nw);
                        if (alpha > 0.0f && nw > 1e-6f) {
                            float lab[3];
                            hlToOklab(c, lab);
                            const float Lk = std::max(lab[0], 1e-6f);
                            const float ta = na / nw * Lk, tb = nb / nw * Lk;  // the neighbourhood chroma at this lightness
                            const float a1 = lab[1] + alpha * (ta - lab[1]);
                            const float b1 = lab[2] + alpha * (tb - lab[2]);
                            float o[3];
                            hlFromOklab(lab[0], a1, b1, o);
                            if (std::min(o[0], std::min(o[1], o[2])) < 0.0f) {
                                // Out of gamut: pull the chroma toward grey along the same hue (bisection, fixed 8 steps).
                                float lo = 0.0f, hi = 1.0f;
                                for (int it = 0; it < 8; ++it) {
                                    const float mid = 0.5f * (lo + hi);
                                    hlFromOklab(lab[0], a1 * mid, b1 * mid, o);
                                    if (std::min(o[0], std::min(o[1], o[2])) < 0.0f) hi = mid; else lo = mid;
                                }
                                hlFromOklab(lab[0], a1 * lo, b1 * lo, o);
                            }
                            c[0] = o[0]; c[1] = o[1]; c[2] = o[2];
                        }
                    }
                }
                // Joint-bilateral bilinear upsample of the cells' filtered values.
                float num = 0.0f, den = 0.0f;
                for (int k2 = 0; k2 < 4; ++k2) {
                    const size_t ci = static_cast<size_t>(cy[k2]) * lw + cx[k2];
                    const float dl = L - guide[ci];
                    const float wgt = bw[k2] * (std::exp(-(dl * dl) / (2.0f * kHlUpSigmaEv * kHlUpSigmaEv)) + 1e-4f);
                    num += wgt * (base[ci * 2] * guide[ci] + base[ci * 2 + 1]);
                    den += wgt;
                }
                const float q = num / den;
                const float d = q - pivot;
                if (!(d > 0.0f)) continue;
                const float dNew = highlightsShoulderEv(d, s);
                const float wD = 1.0f - s * prox * (1.0f - kHlDetailMin);  // s <= 0: prox is 0 -> 1
                const float det = L - q;
                const float detD = det > 0.0f ? det : det * prox;  // darker-than-base detail: damped by P^2 only
                const float gain = std::exp2((dNew - d) + (wD - 1.0f) * detD);
                c[0] *= gain; c[1] *= gain; c[2] *= gain;
            }
        }
    });
}

void denoiseChroma(ImageF& img, float strength) {
    denoiseChromaImpl(img, strength);
}

void denoiseLuma(ImageF& img, float strength) {
    denoiseLumaImpl(img, strength);
}

// Glitter suppression (opt-in, Grade.glitterSuppress). A CONDITIONAL 3x3
// per-channel chroma median taken in Rec.709-encoded ("display-referred")
// values: c1 = eR - eG, c2 = eB - eG over the 3x3 neighbourhood (clamped
// edges), e = Rec.709 OETF of the scene-linear value (negatives clamp to 0).
// A channel is replaced ONLY when it is an outlier: |c - median(c)| >
// kGlitterThreshold. Then eR' = eG + median(c1) (eB' likewise), decoded with
// the exact inverse; G is never written, and a pixel that is not an outlier
// keeps its linear value bit for bit. The upper clamp is NOT applied (values
// above 1.0 occur after highlight recovery / before the tail's own clamp):
// clamping eR' to 1 while G stays above 1 would tint clipped whites, so only
// the lower clamp at 0 is kept.
//
// Cost: the OETF is evaluated ONCE per pixel (pass 1 fills eG/c1/c2); the
// neighbourhood reads are plain loads. The median network only runs for
// pixels failing a cheap pre-test that is EXACT (not an approximation):
// if >= 5 of the 9 values (the centre counts itself) lie within +-T of the
// centre, then at most 4 values lie below and at most 4 above that
// interval's extremes, so the median (the 5th smallest) lies between two
// values that are each within T of the centre; float subtraction is monotone,
// so |fl(median - centre)| <= T and the full rule says "not an outlier".
// glitterOutlier9 == glitterOutlier9Reference is brute-force tested.
// The GLSL twin is the POST pass's uGlitter block + the encode pass
// (GlesShaderSources.kt).
namespace {
float glitterOetf(float lin) {
    lin = std::max(lin, 0.0f);
    if (lin < 0.018f) return 4.5f * lin;
    return 1.099f * std::pow(lin, 0.45f) - 0.099f;
}
float glitterInvOetf(float v) {
    if (v < 0.081f) return v / 4.5f;
    return std::pow((v + 0.099f) / 1.099f, 1.0f / 0.45f);
}
inline void glitterSort(float& a, float& b) {
    const float lo = std::min(a, b);
    b = std::max(a, b);
    a = lo;
}
// The same 19-exchange selection network as the GLSL twin (an exact median).
float median9(float (&v)[9]) {
    glitterSort(v[1], v[2]); glitterSort(v[4], v[5]); glitterSort(v[7], v[8]);
    glitterSort(v[0], v[1]); glitterSort(v[3], v[4]); glitterSort(v[6], v[7]);
    glitterSort(v[1], v[2]); glitterSort(v[4], v[5]); glitterSort(v[7], v[8]);
    glitterSort(v[0], v[3]); glitterSort(v[5], v[8]); glitterSort(v[4], v[7]);
    glitterSort(v[3], v[6]); glitterSort(v[1], v[4]); glitterSort(v[2], v[5]);
    glitterSort(v[4], v[7]); glitterSort(v[4], v[2]); glitterSort(v[6], v[4]);
    glitterSort(v[4], v[2]);
    return v[4];
}
} // namespace

bool glitterOutlier9Reference(const float v[9], float thr, float* median) {
    float t[9];
    for (int i = 0; i < 9; ++i) t[i] = v[i];
    const float m = median9(t);
    *median = m;
    return std::fabs(v[4] - m) > thr;
}

bool glitterOutlier9(const float v[9], float thr, float* median) {
    const float c = v[4];
    int nearCount = 0;
    for (int i = 0; i < 9; ++i)
        nearCount += std::fabs(v[i] - c) <= thr ? 1 : 0;
    if (nearCount >= 5)
        return false; // exact pre-test: the median is within thr of the centre
    float t[9];
    for (int i = 0; i < 9; ++i) t[i] = v[i];
    const float m = median9(t);
    *median = m;
    return std::fabs(c - m) > thr;
}

void suppressGlitter(ImageF& img) {
    const uint32_t w = img.w, h = img.h;
    if (w < 1 || h < 1)
        return;
    const size_t n = static_cast<size_t>(w) * h;
    std::vector<float> eg(n), c1(n), c2(n);
    parallelForRows(h, [&](size_t y0, size_t y1) {
        for (size_t i = y0 * w; i < y1 * w; ++i) {
            const float er = glitterOetf(img.rgb[i * 3 + 0]);
            const float eG = glitterOetf(img.rgb[i * 3 + 1]);
            const float eb = glitterOetf(img.rgb[i * 3 + 2]);
            eg[i] = eG;
            c1[i] = er - eG;
            c2[i] = eb - eG;
        }
    });
    // Rows are read from c1/c2 (never written), results go to img: no row
    // dependency, so the stripes can run in parallel.
    parallelForRows(h, [&](size_t y0, size_t y1) {
        for (size_t y = y0; y < y1; ++y) {
            for (size_t x = 0; x < w; ++x) {
                float v1[9], v2[9];
                int k = 0;
                for (int dy = -1; dy <= 1; ++dy) {
                    const size_t yy = static_cast<size_t>(std::min<long>(std::max<long>(static_cast<long>(y) + dy, 0), static_cast<long>(h) - 1));
                    for (int dx = -1; dx <= 1; ++dx) {
                        const size_t xx = static_cast<size_t>(std::min<long>(std::max<long>(static_cast<long>(x) + dx, 0), static_cast<long>(w) - 1));
                        v1[k] = c1[yy * w + xx];
                        v2[k] = c2[yy * w + xx];
                        ++k;
                    }
                }
                const size_t i = y * w + x;
                float m1 = 0.0f, m2 = 0.0f;
                if (glitterOutlier9(v1, kGlitterThreshold, &m1))
                    img.rgb[i * 3 + 0] = glitterInvOetf(std::max(eg[i] + m1, 0.0f));
                if (glitterOutlier9(v2, kGlitterThreshold, &m2))
                    img.rgb[i * 3 + 2] = glitterInvOetf(std::max(eg[i] + m2, 0.0f));
            }
        }
    });
}

void unsharpLuma(ImageF& img, float radius, float amount) {
    unsharpLumaImpl(img, radius, amount);
}

void tonemapFrame(ImageF& img, int mode) {
    tonemapFrameImpl(img, mode);
}

float sampleShading(const RawMeta& meta, float u, float v, int plane) {
    if (meta.lensShading.empty() || meta.shadingW == 0 || meta.shadingH == 0)
        return 1.0f; // identity when the map is empty

    const size_t planeSize = static_cast<size_t>(meta.shadingW) * meta.shadingH;
    if (plane < 0 || static_cast<size_t>(plane) >= meta.lensShading.size() / planeSize)
        return 1.0f;

    const float* p = meta.lensShading.data() + static_cast<size_t>(plane) * planeSize;

    // Bilinear sample at normalized sensor coordinates, clamped to the edges.
    const float w = static_cast<float>(meta.shadingW);
    const float h = static_cast<float>(meta.shadingH);
    const float fx = std::min(std::max(u, 0.0f), 1.0f) * (w - 1.0f);
    const float fy = std::min(std::max(v, 0.0f), 1.0f) * (h - 1.0f);
    const int x0 = static_cast<int>(fx);
    const int y0 = static_cast<int>(fy);
    const int x1 = std::min(x0 + 1, static_cast<int>(meta.shadingW) - 1);
    const int y1 = std::min(y0 + 1, static_cast<int>(meta.shadingH) - 1);
    const float tx = fx - static_cast<float>(x0);
    const float ty = fy - static_cast<float>(y0);

    const auto row = [&](int y, int x) {
        return p[static_cast<size_t>(y) * meta.shadingW + x];
    };
    const float a = row(y0, x0) + (row(y0, x1) - row(y0, x0)) * tx;
    const float b = row(y1, x0) + (row(y1, x1) - row(y1, x0)) * tx;
    return a + (b - a) * ty;
}

// Bilinear demosaic of a float CFA into linear RGB. For every pixel and every
// output channel: the pixel's own color is taken as-is; other channels are the
// average of the nearest sites of that color in the 8-neighborhood (with edge
// clamping). For a Bayer pattern every 8-neighborhood of a site contains sites
// of both other colors, so this is a single uniform rule for all four patterns.
ImageF demosaicBilinear(const std::vector<float>& cfa, uint32_t w, uint32_t h, CfaPattern pattern) {
    ImageF img;
    img.w = w;
    img.h = h;
    img.rgb.assign(static_cast<size_t>(w) * h * 3, 0.0f);

    const CfaLayout layout = layoutFor(pattern);
    const int maxI = static_cast<int>(w) - 1;
    const int maxJ = static_cast<int>(h) - 1;

    const auto siteAt = [&](int x, int y) {
        return layout.cell[y & 1][x & 1];
    };
    const auto at = [&](int x, int y) {
        return cfa[static_cast<size_t>(y) * w + x];
    };

    static const int kDx[8] = {-1, 1, 0, 0, -1, -1, 1, 1};
    static const int kDy[8] = {0, 0, -1, 1, -1, 1, -1, 1};

    // Parallel: per-output-row. Reads: cfa rows y-1..y+1 (immutable input,
    // edge-clamped). Writes: only this row's img.rgb pixels.
    const auto demosaicRows = [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            for (int x = 0; x <= maxI; ++x) {
                const int ownSite = siteAt(x, y);
                float* px = &img.rgb[(static_cast<size_t>(y) * w + x) * 3];

                for (int t = 0; t < 3; ++t) {
                    if (t == ownSite) {
                        px[t] = at(x, y);
                        continue;
                    }
                    float sum = 0.0f;
                    int n = 0;
                    for (int k = 0; k < 8; ++k) {
                        const int nx = std::min(std::max(x + kDx[k], 0), maxI);
                        const int ny = std::min(std::max(y + kDy[k], 0), maxJ);
                        if (siteAt(nx, ny) == t) {
                            sum += at(nx, ny);
                            ++n;
                        }
                    }
                    px[t] = n > 0 ? sum / static_cast<float>(n) : at(x, y);
                }
            }
        }
    };
    parallelForRows(static_cast<size_t>(maxJ) + 1, [&](size_t y0, size_t y1) {
        demosaicRows(static_cast<int>(y0), static_cast<int>(y1));
    });

    return img;
}

// ---- Highlight recovery (docs/HIGHLIGHT_RECOVERY_PLAN.md) ----
namespace {

// Night A6 rework (2026-11-26): the reference used to materialize, per needed (c, r) pair,
// three full-frame double fields plus 15 full-frame scale outputs (a (w+1)x(h+1) integral
// image per field for the 9x9 scale, dense block sums scattered to every pixel for the four
// block scales) before a dense select pass — ~4 GB of double traffic per pair at 4K, all
// sequential. The rework keeps every double operation and its order EXACTLY (the equality
// oracle core/tests/hr_equivalence.cpp pins the output bit-for-bit; 42/42 fixtures byte-equal),
// and changes only what is computed WHERE:
//   1. the three field integrals of the 9x9 scale are built in ONE streaming pass per pair —
//      the fields themselves never touch memory (ok[c][r] is recomputed per pixel from the
//      immutable img/clipped), and the integral rows live in a 12-row ring so the pass is
//      cache-resident instead of a 100 MB image;
//   2. the 4-corner gather runs only at CONSUMER pixels (the ones whose clip pattern actually
//      reads ratio[c][r]), during the same pass: a consumer row is visited exactly when its
//      bottom integral row completes. Non-consumer pixels got a ratio in the old code too,
//      but nothing ever read it (the apply pass reads only its own pattern's pair);
//   3. the four block scales are computed LAZILY and per BLOCK: only the blocks containing
//      consumers that failed the finer scales, plus their 3x3 neighbourhood, are summed —
//      in the same y-major pixel order the dense build used (identical rounding chain). On a
//      frame whose consumers resolve at the fine scales the block scales never run;
//   4. the select and the apply pass walk a compact per-pair consumer list instead of n.
// Every value the apply pass reads (W/A/B at a consumer, rho = float(A/B), the neutral cap,
// the headroom/reference gates, the stats tuples and their order) is produced by the same
// float/double expressions in the same order as before; rework candidates that change any
// rounding (float integral, sub-rect prefix sums, separable box filters) were discarded.

}  // namespace

// The shipped headroom rule (set from the hr_headroom measurement, see docs/HIGHLIGHT_RECOVERY_PLAN.md).
// K = 4 (two stops): a re-estimated channel is at most 4x its own clipped value. Measured on night.mcraw frames
// 0 and 900 (hr_headroom): camera-space est/clipped p99 = 3.4 / 4.1, max = 7.0 / 6.0; K=4 clamps 0.42% / 1.1% of the
// recovered channel-pixels. The reference-fraction rule measured n=0 below 0.10, so it ships off (0).
[[maybe_unused]] constexpr float kRecoveryHeadroom = 4.0f;  // = kHlrHeadroom (the round-4 Recovery's cap)
[[maybe_unused]] constexpr float kRecoveryMinRefFrac = 0.0f;

namespace {
const RecoveryParams* gDiagParams = nullptr;
RecoveryStats* gDiagStats = nullptr;
}  // namespace

void setRecoveryDiagnostics(const RecoveryParams* params, RecoveryStats* stats) {
    gDiagParams = params;
    gDiagStats = stats;
}

namespace {

// The 5-scale table of the reference — unchanged (values feed the support tests bit-exactly).
struct RecoveryScale { int kind; int param; double minSupport; };
constexpr int kRecoveryScales = 5;
constexpr double kRecoveryFsup = 0.05;
const RecoveryScale kRecoveryScaleTable[kRecoveryScales] = {
    {0, 4, kRecoveryFsup * 81.0},
    {1, 8, kRecoveryFsup * 9.0 * 64.0},
    {1, 32, kRecoveryFsup * 9.0 * 1024.0},
    {1, 128, kRecoveryFsup * 9.0 * 16384.0},
    {1, 512, kRecoveryFsup * 9.0 * 262144.0},
};
constexpr float kRecoveryEps = 1e-4f;

// One (clipped c, reference r) pair's compact result: the consumer pixels (ascending) and
// their ratio values (>= 0 when a scale had support, else -1 — the old dense array's default).
struct PairRatios {
    std::vector<uint32_t> idx;
    std::vector<float> rho;
};

// The streaming pass for one pair: builds the three 9x9 integral images in one walk (the
// support mask/numerator/denominator fields are recomputed per pixel, never materialized),
// gathers the 4-corner box sums at each consumer row as soon as its bottom integral row is
// chained, and collects the consumers that need the block scales. Every accumulating
// expression is the reference's, in the reference's order (see the block comment above).
void pairRatiosWalk(const ImageF& img, const uint8_t* clipped, uint32_t w, uint32_t h,
                    int c, int r, const std::vector<uint32_t>& consumers, std::vector<float>& rho,
                    std::vector<uint32_t>& needBlocks) {
    const size_t W1 = static_cast<size_t>(w) + 1;
    // Integral rows y-4..y+5 are live for a consumer row y (r = 4 for the 9x9 scale) — a
    // 12-slot ring holds them; row 0 is the all-zero border row of the reference integral.
    constexpr int kRing = 12;
    std::vector<double> ring[3];
    for (int f = 0; f < 3; ++f) ring[f].assign(static_cast<size_t>(kRing) * W1, 0.0);
    const auto rowOf = [&](int f, uint32_t integRow) {
        return &ring[f][static_cast<size_t>(integRow % kRing) * W1];
    };

    rho.assign(consumers.size(), -1.0f);
    size_t ci = 0;
    const auto gatherRow = [&](int32_t yc) {
        const uint32_t rowBegin = static_cast<uint32_t>(yc) * w, rowEnd = rowBegin + w;
        while (ci < consumers.size() && consumers[ci] >= rowBegin && consumers[ci] < rowEnd) {
            const uint32_t i = consumers[ci];
            const uint32_t x = i - rowBegin;
            const int y0 = std::max(0, yc - 4), y1 = std::min(int32_t(h) - 1, yc + 4);
            const int x0 = std::max(0, int32_t(x) - 4), x1 = std::min(int32_t(w) - 1, int32_t(x) + 4);
            const double* iw0 = rowOf(0, uint32_t(y0)); const double* iw1 = rowOf(0, uint32_t(y1 + 1));
            const double* ia0 = rowOf(1, uint32_t(y0)); const double* ia1 = rowOf(1, uint32_t(y1 + 1));
            const double* ib0 = rowOf(2, uint32_t(y0)); const double* ib1 = rowOf(2, uint32_t(y1 + 1));
            const double W = iw1[x1 + 1] - iw0[x1 + 1] - iw1[x0] + iw0[x0];
            const double A = ia1[x1 + 1] - ia0[x1 + 1] - ia1[x0] + ia0[x0];
            const double B = ib1[x1 + 1] - ib0[x1 + 1] - ib1[x0] + ib0[x0];
            if (W >= kRecoveryScaleTable[0].minSupport && B > 0.0) {
                rho[ci] = static_cast<float>(A / B);
            } else {
                needBlocks.push_back(i);
            }
            ++ci;
        }
    };

    for (uint32_t y = 0; y < h; ++y) {
        const float* px = &img.rgb[static_cast<size_t>(y) * w * 3];
        const uint8_t* cf = &clipped[static_cast<size_t>(y) * w * 3];
        const double* prevW = rowOf(0, y); const double* prevA = rowOf(1, y); const double* prevB = rowOf(2, y);
        double* curW = rowOf(0, y + 1); double* curA = rowOf(1, y + 1); double* curB = rowOf(2, y + 1);
        double rw = 0.0, ra = 0.0, rb = 0.0;
        for (uint32_t x = 0; x < w; ++x) {
            const float vc = px[x * 3 + c], vr = px[x * 3 + r];
            const bool ok = !cf[x * 3 + c] && !cf[x * 3 + r] && vr > kRecoveryEps && vc >= 0.0f;
            rw += ok ? 1.0 : 0.0;
            ra += ok ? static_cast<double>(vc) : 0.0;
            rb += ok ? static_cast<double>(vr) : 0.0;
            curW[x + 1] = prevW[x + 1] + rw;
            curA[x + 1] = prevA[x + 1] + ra;
            curB[x + 1] = prevB[x + 1] + rb;
        }
        curW[0] = 0.0; curA[0] = 0.0; curB[0] = 0.0;  // left border column of every integral row
        // consumer row yc needs integ rows up to yc+5; walk the chain five rows ahead of it.
        const int32_t ycReady = int32_t(y) - 4;
        if (ycReady >= 0) gatherRow(ycReady);
    }
    // The walk gathered rows 0..h-6 (yc = y-4 with y <= h-1 +1... yc+5 <= h means yc <= h-5).
    // Every consumer row yc in [max(0, h-5), h-1] still needs its gather (bottom clamp y1+1 = h).
    for (int32_t yc = h - 5; yc < int32_t(h); ++yc)
        if (yc >= 0) gatherRow(yc);
}

}  // namespace

// Block-scale resolution for one pair: consumers that failed the 9x9 scale try the block
// scales in order. Sums are computed per needed block, in the reference's y-major order.
namespace {

void pairRatiosBlocks(const ImageF& img, const uint8_t* clipped, uint32_t w, uint32_t h,
                      int c, int r, const std::vector<uint32_t>& consumers, std::vector<float>& rho,
                      std::vector<uint32_t>& pending) {
    std::vector<uint32_t> pendIn = pending, pendOut;
    for (int s = 1; s < kRecoveryScales && !pendIn.empty(); ++s) {
        const int b = kRecoveryScaleTable[s].param;
        const int bw = (int(w) + b - 1) / b, bh = (int(h) + b - 1) / b;
        std::vector<double> bs[3];
        std::vector<uint8_t> bsDone;
        for (int f = 0; f < 3; ++f) bs[f].assign(size_t(bw) * size_t(bh), 0.0);
        bsDone.assign(3 * size_t(bw) * size_t(bh), 0);  // per (field, block): one field's done bit must not short-circuit another's
        // lazily sum one block (y-major pixel order, the reference's accumulation chain)
        const auto blockSum = [&](int f, int by, int bx) -> double {
            const size_t id = size_t(by) * bw + bx;
            if (bsDone[size_t(f) * size_t(bw) * size_t(bh) + id]) return bs[f][id];
            double acc = 0.0;
            const uint32_t yEnd = std::min(uint32_t((by + 1) * b), h);
            const uint32_t xEnd = std::min(uint32_t((bx + 1) * b), w);
            for (uint32_t y = uint32_t(by * b); y < yEnd; ++y) {
                const float* px = &img.rgb[size_t(y) * w * 3];
                const uint8_t* cf = &clipped[size_t(y) * w * 3];
                for (uint32_t x = uint32_t(bx * b); x < xEnd; ++x) {
                    const float vc = px[x * 3 + c], vr = px[x * 3 + r];
                    const bool ok = !cf[x * 3 + c] && !cf[x * 3 + r] && vr > kRecoveryEps && vc >= 0.0f;
                    const double v = f == 0 ? 1.0 : (f == 1 ? static_cast<double>(vc) : static_cast<double>(vr));
                    acc += ok ? v : 0.0;
                }
            }
            bs[f][id] = acc;
            bsDone[size_t(f) * size_t(bw) * size_t(bh) + id] = 1;
            return acc;
        };
        // consumers are ascending, so their blocks are visited in row-major order; memoize
        // the last (by, bx) so a run of consumers costs one neighbourhood per block.
        int lastBy = -1, lastBx = -1;
        double nW = 0.0, nA = 0.0, nB = 0.0;
        for (uint32_t j = 0; j < pendIn.size(); ++j) {
            const uint32_t i = pendIn[j];
            const uint32_t y = i / w, x = i % w;
            const int by = int(y / uint32_t(b)), bx = int(x / uint32_t(b));
            if (by != lastBy || bx != lastBx) {  // 3x3 neighbourhood in dy-then-dx order
                nW = 0.0; nA = 0.0; nB = 0.0;
                for (int dy = -1; dy <= 1; ++dy)
                    for (int dx = -1; dx <= 1; ++dx) {
                        const int yy = by + dy, xx = bx + dx;
                        if (yy >= 0 && yy < bh && xx >= 0 && xx < bw) {
                            nW += blockSum(0, yy, xx);
                            nA += blockSum(1, yy, xx);
                            nB += blockSum(2, yy, xx);
                        }
                    }
                lastBy = by; lastBx = bx;
            }
            // position in the consumer list: pendIn entries carry pixel ids; find rho's slot
            const size_t slot = std::lower_bound(consumers.begin(), consumers.end(), i) - consumers.begin();
            if (nW >= kRecoveryScaleTable[s].minSupport && nB > 0.0) rho[slot] = static_cast<float>(nA / nB);
            else pendOut.push_back(i);
        }
        pendIn.swap(pendOut);
        pendOut.clear();
    }
}

}  // namespace

void recoverClippedHighlights(ImageF& img, const ImageF& clipMask, const RecoveryParams& params, RecoveryStats* stats) {
    const uint32_t w = img.w, h = img.h;
    if (w == 0 || h == 0 || clipMask.w != w || clipMask.h != h) return;
    const size_t n = static_cast<size_t>(w) * h;

    // Consumers of pair (c, r): pixels whose clip pattern READS ratio[c][r] in the apply pass
    // (1-2 clipped channels, the pattern's deterministic reference choice r). The pre-rework
    // code computed the pair's ratio at every pixel; only these were ever read.
    // Pass 0 (row-parallel, pure per-row writes): the clipped bytes and the six consumer
    // lists. Chunks collect into rowBegin-keyed buffers; merged in ascending chunk order the
    // lists come out in the same ascending-pixel order the serial scan produced.
    PairRatios pair[3][3];
    std::vector<uint8_t> clipped(n * 3, 0);
    {
        std::mutex mergeMu;
        std::map<size_t, std::array<std::vector<uint32_t>, 9>> chunks;  // rowBegin -> 6 packable lists
        parallelForRows(h, [&](size_t y0, size_t y1) {
            std::array<std::vector<uint32_t>, 9> mine;
            for (size_t y = y0; y < y1; ++y)
                for (uint32_t x = 0; x < w; ++x) {
                    const size_t i = y * w + x;
                    uint8_t* cf = &clipped[i * 3];
                    const int nc = (cf[0] = clipMask.rgb[i * 3] >= 0.5f ? 1 : 0)
                                 + (cf[1] = clipMask.rgb[i * 3 + 1] >= 0.5f ? 1 : 0)
                                 + (cf[2] = clipMask.rgb[i * 3 + 2] >= 0.5f ? 1 : 0);
                    if (nc == 0 || nc == 3) continue;
                    int r;
                    if (!cf[1]) r = 1;
                    else r = (img.rgb[i * 3 + 0] >= img.rgb[i * 3 + 2]) ? (cf[0] ? 2 : 0) : (cf[2] ? 0 : 2);
                    for (int c = 0; c < 3; ++c)
                        if (cf[c]) mine[c * 3 + r].push_back(static_cast<uint32_t>(i));
                }
            std::lock_guard<std::mutex> lk(mergeMu);
            chunks.emplace(y0, std::move(mine));
        });
        for (auto& kv : chunks)  // std::map iterates in ascending rowBegin = ascending pixels
            for (int p = 0; p < 9; ++p) {
                auto& dst = pair[p / 3][p % 3].idx;
                const auto& src = kv.second[p];
                dst.insert(dst.end(), src.begin(), src.end());
            }
    }

    // Pass 1: the six pair jobs are independent (each walks img/clipped read-only and owns
    // its ring buffers); chunked over the fixed pool. A nested pool call (or the serial
    // fallback) runs the remaining pairs on the caller — same bytes.
    {
        std::vector<std::pair<int, int>> jobs;
        for (int c = 0; c < 3; ++c)
            for (int r = 0; r < 3; ++r)
                if (!pair[c][r].idx.empty()) jobs.push_back({c, r});
        parallelForRows(jobs.size(), [&](size_t b, size_t e) {
            const uint8_t* cl = clipped.data();
            for (size_t j = b; j < e; ++j) {
                const int c = jobs[j].first, r = jobs[j].second;
                std::vector<uint32_t> pending;
                pairRatiosWalk(img, cl, w, h, c, r, pair[c][r].idx, pair[c][r].rho, pending);
                if (!pending.empty())
                    pairRatiosBlocks(img, cl, w, h, c, r, pair[c][r].idx, pair[c][r].rho, pending);
            }
        });
    }

    // Pass 2 (row-parallel): per-pixel math unchanged; rho looked up through a per-chunk
    // cursor into the ascending consumer list (exactly the pixels this pattern reads). Stats
    // order: chunks push into local buffers, merged in ascending rowBegin afterwards — the
    // identical element sequence the serial pass produced.
    {
        std::mutex mergeMu;
        std::map<size_t, RecoveryStats> statsChunks;
        parallelForRows(h, [&](size_t y0, size_t y1) {
            RecoveryStats local;
            RecoveryStats* sink = stats != nullptr ? &local : nullptr;
            size_t cursor[3][3] = {};
            for (int c = 0; c < 3; ++c)
                for (int r = 0; r < 3; ++r) {
                    const std::vector<uint32_t>& idxv = pair[c][r].idx;
                    cursor[c][r] = idxv.empty() ? 0
                        : static_cast<size_t>(std::lower_bound(idxv.begin(), idxv.end(),
                                             static_cast<uint32_t>(y0 * w)) - idxv.begin());
                }
            for (size_t y = y0; y < y1; ++y) {
                for (size_t x = 0; x < w; ++x) {
                    const size_t i = y * w + x;
                    const uint8_t* cf = &clipped[i * 3];
                    const int nc = cf[0] + cf[1] + cf[2];
                    float* px = &img.rgb[i * 3];
                    if (nc == 0) continue;
                    if (nc == 3) {
                        const float m = std::min(px[0], std::min(px[1], px[2]));
                        px[0] = px[1] = px[2] = m;  // no information: neutral at the lowest level
                        continue;
                    }
                    int r;
                    if (!cf[1]) r = 1;
                    else r = (px[0] >= px[2]) ? (cf[0] ? 2 : 0) : (cf[2] ? 0 : 2);
                    const float vr = px[r];
                    float out[3] = {px[0], px[1], px[2]};
                    for (int c = 0; c < 3; ++c) {
                        if (!cf[c]) continue;
                        const PairRatios& pr = pair[c][r];
                        float rho = -1.0f;
                        if (!pr.idx.empty()) {
                            size_t& cur = cursor[c][r];
                            while (cur < pr.idx.size() && pr.idx[cur] < i) ++cur;
                            if (cur < pr.idx.size() && pr.idx[cur] == i) rho = pr.rho[cur];
                        }
                        if (rho <= 0.0f) continue;
                        const float est = vr * rho;
                        if (sink != nullptr && px[c] > 0.0f && est > px[c]) {
                            sink->ratio.push_back(est / px[c]);
                            sink->refFrac.push_back(vr / params.refLevel[r]);
                            sink->chan.push_back(static_cast<uint8_t>(c));
                            sink->pix.push_back(static_cast<uint32_t>(i));
                        }
                        // A tiny reference cannot be amplified into a bright estimate.
                        if (params.minRefFrac > 0.0f && vr < params.minRefFrac * params.refLevel[r]) continue;
                        float e = std::max(px[c], est);  // the clipped value is a lower bound
                        if (params.headroom > 0.0f && px[c] > 0.0f) e = std::min(e, params.headroom * px[c]);
                        out[c] = e;
                    }
                    px[0] = out[0]; px[1] = out[1]; px[2] = out[2];
                }
            }
            if (stats != nullptr) {
                std::lock_guard<std::mutex> lk(mergeMu);
                statsChunks.emplace(y0, std::move(local));
            }
        });
        if (stats != nullptr)
            for (auto& kv : statsChunks) {
                stats->ratio.insert(stats->ratio.end(), kv.second.ratio.begin(), kv.second.ratio.end());
                stats->refFrac.insert(stats->refFrac.end(), kv.second.refFrac.begin(), kv.second.refFrac.end());
                stats->chan.insert(stats->chan.end(), kv.second.chan.begin(), kv.second.chan.end());
                stats->pix.insert(stats->pix.end(), kv.second.pix.begin(), kv.second.pix.end());
            }
    }
}

// ---- Highlight reconstruction on the CFA (round 4; see Develop.h). Every loop below is the GLSL twin's
// (GlesShaderSources.HLR_QUAD / HLR_BLOCK / HLR_GRID / HLR_CHROMA / HLR_FILL) in the same order, so the host GPU
// harness (core/tests/hlr_gpu_parity.cpp) can hold the two to <= 1 LSB.
namespace {
// kappa from the pair sums (num_p = sum a w d, den_p = sum a w; p = RG, GB, BR): D_p = num_p / den_p, om_p = den_p,
// solve (L + lambda I) kappa = b, L = [[oRG+oBR, -oRG, -oBR], [-oRG, oRG+oGB, -oGB], [-oBR, -oGB, oGB+oBR]],
// b = (oRG D_RG - oBR D_BR, oGB D_GB - oRG D_RG, oBR D_BR - oGB D_GB) = (nRG - nBR, nGB - nRG, nBR - nGB).
// Cofactor inverse, the GLSL twin's exact expression order (HLR_CHROMA hlrSolveKappa).
void hlrSolveKappa(const float num[3], const float den[3], float out[3]) {
    const float oRG = den[0], oGB = den[1], oBR = den[2];
    const float tot = oRG + oGB + oBR;
    if (!(tot > 0.0f)) { out[0] = out[1] = out[2] = 0.0f; return; }
    const float lam = 1.0e-3f * tot;
    const float a00 = oRG + oBR + lam, a11 = oRG + oGB + lam, a22 = oGB + oBR + lam;
    const float a01 = -oRG, a02 = -oBR, a12 = -oGB;
    const float b0 = num[0] - num[2], b1 = num[1] - num[0], b2 = num[2] - num[1];
    const float c00 = a11 * a22 - a12 * a12, c01 = a02 * a12 - a01 * a22, c02 = a01 * a12 - a02 * a11;
    const float c11 = a00 * a22 - a02 * a02, c12 = a01 * a02 - a00 * a12, c22 = a00 * a11 - a01 * a01;
    const float det = a00 * c00 + a01 * c01 + a02 * c02;
    out[0] = (c00 * b0 + c01 * b1 + c02 * b2) / det;
    out[1] = (c01 * b0 + c11 * b1 + c12 * b2) / det;
    out[2] = (c02 * b0 + c12 * b1 + c22 * b2) / det;
}
}  // namespace

HlrGeometry hlrGeometry(uint32_t w, uint32_t h) {
    HlrGeometry g;
    g.qw = (w + 1) / 2;
    g.qh = (h + 1) / 2;
    // >= 2: a candidate's own 3x3 quads must be unclipped, so the nearest usable quad is 2 away from a clipped one.
    g.ring = std::min(kHlrRingMax, std::max(2, static_cast<int>((g.qw + 80) / 160)));
    g.cellQ = 4 * std::max(1, static_cast<int>((g.qw + 128) / 256));
    g.bw = (g.qw + 3) / 4;
    g.bh = (g.qh + 3) / 4;
    g.gw = (g.qw + static_cast<uint32_t>(g.cellQ) - 1) / static_cast<uint32_t>(g.cellQ);
    g.gh = (g.qh + static_cast<uint32_t>(g.cellQ) - 1) / static_cast<uint32_t>(g.cellQ);
    return g;
}

void reconstructHighlightsCfa(std::vector<float>& norm, const std::vector<uint8_t>& clip, uint32_t w, uint32_t h,
                              CfaPattern cfa, const float wb[3], std::vector<float>* cellChroma) {
    if (w == 0 || h == 0 || norm.size() < size_t(w) * h || clip.size() < size_t(w) * h) return;
    const CfaLayout layout = layoutFor(cfa);
    const HlrGeometry g = hlrGeometry(w, h);
    const int qw = static_cast<int>(g.qw), qh = static_cast<int>(g.qh);
    // Pass 1 (HLR_QUAD): quad rgb (white-balanced) + bits: 1/2/4 clipped R/G/B, 8 a colour missing (edge quad).
    std::vector<float> quad(size_t(qw) * qh * 4, 0.0f);
    std::vector<uint8_t> qclip(size_t(qw) * qh, 0);
    parallelForRows(static_cast<size_t>(qh), [&](size_t r0, size_t r1) {
        for (int qy = static_cast<int>(r0); qy < static_cast<int>(r1); ++qy)
            for (int qx = 0; qx < qw; ++qx) {
                const int x0 = qx * 2, y0 = qy * 2;
                const int x1 = std::min(x0 + 1, static_cast<int>(w) - 1), y1 = std::min(y0 + 1, static_cast<int>(h) - 1);
                float sum[3] = {0.0f, 0.0f, 0.0f};
                int cnt[3] = {0, 0, 0};
                int bits = 0;
                for (int yy = y0; yy <= y1; ++yy)
                    for (int xx = x0; xx <= x1; ++xx) {
                        const int c = layout.cell[yy & 1][xx & 1];
                        const size_t i = size_t(yy) * w + size_t(xx);
                        sum[c] += norm[i] * wb[c];
                        cnt[c] += 1;
                        if (clip[i]) bits |= 1 << c;
                    }
                float* q = &quad[(size_t(qy) * qw + qx) * 4];
                for (int c = 0; c < 3; ++c) {
                    q[c] = cnt[c] > 0 ? sum[c] / static_cast<float>(cnt[c]) : 0.0f;
                    if (cnt[c] == 0) bits |= 8;
                }
                q[3] = static_cast<float>(bits);
                qclip[size_t(qy) * qw + qx] = static_cast<uint8_t>(bits & 7);
            }
    });
    // Pass 2 (HLR_BLOCK): per 4x4-quad block, the PAIR statistics of the candidates: for each colour pair
    // p = (R,G), (G,B), (B,R) whose two colours are unclipped, w * log2(v_i / v_j) and w (w = (max of the two)^2).
    // A fully unclipped candidate feeds all three pairs; one with a single clipped colour still feeds the pair of its
    // two unclipped colours (inside a clipped glow that is the nearest, most local evidence). Layout: 8 floats
    // (s_RG, s_GB, s_BR, -, w_RG, w_GB, w_BR, -), the GPU's two MRT targets.
    const int bw = static_cast<int>(g.bw), bh = static_cast<int>(g.bh);
    std::vector<float> block(size_t(bw) * bh * 8, 0.0f);
    parallelForRows(static_cast<size_t>(bh), [&](size_t r0, size_t r1) {
        for (int by = static_cast<int>(r0); by < static_cast<int>(r1); ++by)
            for (int bx = 0; bx < bw; ++bx) {
                float acc[8] = {0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f};
                for (int j = 0; j < 4; ++j)
                    for (int i = 0; i < 4; ++i) {
                        const int qx = bx * 4 + i, qy = by * 4 + j;
                        // The candidate's colour is interpolated to the quad CENTRE from the 3x3 quads around it (R from
                        // q, q+x, q+y, q+xy; B from q, q-x, q-y, q-xy, bilinear 9/16, 3/16, 3/16, 1/16; G = the quad's two
                        // greens): every colour then sits at the same point, so a steep edge next to a clipped source
                        // gives no false chroma (a single quad samples R and B a diagonal pixel apart). All 3x3 quads
                        // must be in the frame and complete; a colour counts as unclipped when none of them clips it.
                        if (qx < 1 || qy < 1 || qx + 1 >= qw || qy + 1 >= qh) continue;
                        int any = 0;
                        for (int dy = -1; dy <= 1; ++dy)
                            for (int dx = -1; dx <= 1; ++dx)
                                any |= static_cast<int>(quad[(size_t(qy + dy) * qw + qx + dx) * 4 + 3] + 0.5f) & 15;
                        if ((any & 8) != 0 || (any & 7) == 7) continue;
                        // Ring: some quad within `ring` (Chebyshev) holds a clipped site.
                        bool near = false;
                        for (int yy = std::max(qy - g.ring, 0); yy <= std::min(qy + g.ring, qh - 1) && !near; ++yy)
                            for (int xx = std::max(qx - g.ring, 0); xx <= std::min(qx + g.ring, qw - 1); ++xx)
                                if (qclip[size_t(yy) * qw + xx] != 0) { near = true; break; }
                        if (!near) continue;
                        const auto Q = [&](int dx, int dy, int ch) { return quad[(size_t(qy + dy) * qw + qx + dx) * 4 + ch]; };
                        const float cr = 0.5625f * Q(0, 0, 0) + 0.1875f * Q(1, 0, 0) + 0.1875f * Q(0, 1, 0) + 0.0625f * Q(1, 1, 0);
                        const float cb = 0.5625f * Q(0, 0, 2) + 0.1875f * Q(-1, 0, 2) + 0.1875f * Q(0, -1, 2) + 0.0625f * Q(-1, -1, 2);
                        const float v[3] = {cr, Q(0, 0, 1), cb};
                        const float l[3] = {std::log2(std::max(v[0], kHlrEps)), std::log2(std::max(v[1], kHlrEps)),
                                            std::log2(std::max(v[2], kHlrEps))};
                        for (int pp = 0; pp < 3; ++pp) {
                            const int ci = pp, cj = pp == 2 ? 0 : pp + 1;  // (R,G), (G,B), (B,R)
                            if ((any & ((1 << ci) | (1 << cj))) != 0) continue;
                            const float m = std::max(v[ci], v[cj]);
                            if (!(m > kHlrEps)) continue;
                            const float wgt = (any & 7) != 0 ? kHlrPartialWeight * m * m : m * m;
                            acc[pp] += wgt * std::min(std::max(l[ci] - l[cj], -kHlrChromaMax), kHlrChromaMax);
                            acc[4 + pp] += wgt;
                        }
                    }
                std::copy(acc, acc + 8, &block[(size_t(by) * bw + bx) * 8]);
            }
    });
    // Pass 3 (HLR_GRID): per cell, the sum of its (cellQ/4)^2 blocks.
    const int gw = static_cast<int>(g.gw), gh = static_cast<int>(g.gh), bpc = g.cellQ / 4;
    std::vector<float> grid(size_t(gw) * gh * 8, 0.0f);
    for (int gy = 0; gy < gh; ++gy)
        for (int gx = 0; gx < gw; ++gx) {
            float acc[8] = {0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f};
            for (int j = 0; j < bpc; ++j)
                for (int i = 0; i < bpc; ++i) {
                    const int bx = gx * bpc + i, by = gy * bpc + j;
                    if (bx >= bw || by >= bh) continue;
                    const float* b = &block[(size_t(by) * bw + bx) * 8];
                    for (int k = 0; k < 8; ++k) acc[k] += b[k];
                }
            std::copy(acc, acc + 8, &grid[(size_t(gy) * gw + gx) * 8]);
        }
    // Pass 4 (HLR_CHROMA): multi-scale normalized convolution per pair -> D_p (log2 ratio) with confidence om_p, then
    // kappa = the zero-sum least-squares fit of kappa_i - kappa_j = D_p: (L + lambda I) kappa = b, L the weighted
    // Laplacian of the colour triangle; lambda (1e-3 of the total confidence) pulls an unconstrained part to neutral.
    std::vector<float> chroma(size_t(gw) * gh * 3, 0.0f);
    float all[8] = {0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f};
    for (int gy = 0; gy < gh; ++gy)
        for (int gx = 0; gx < gw; ++gx)
            for (int k = 0; k < 8; ++k) all[k] += grid[(size_t(gy) * gw + gx) * 8 + k];
    for (int gy = 0; gy < gh; ++gy)
        for (int gx = 0; gx < gw; ++gx) {
            float num[3] = {0.0f, 0.0f, 0.0f}, den[3] = {0.0f, 0.0f, 0.0f};
            for (int lv = 0; lv < 3; ++lv) {
                const int r = kHlrLevelRadius[lv];
                float sm[8] = {0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f};
                for (int dy = -r; dy <= r; ++dy)
                    for (int dx = -r; dx <= r; ++dx) {
                        const int xx = gx + dx, yy = gy + dy;
                        if (xx < 0 || yy < 0 || xx >= gw || yy >= gh) continue;
                        for (int k = 0; k < 8; ++k) sm[k] += grid[(size_t(yy) * gw + xx) * 8 + k];
                    }
                for (int k = 0; k < 3; ++k) { num[k] += kHlrLevelWeight[lv] * sm[k]; den[k] += kHlrLevelWeight[lv] * sm[4 + k]; }
            }
            for (int k = 0; k < 3; ++k) { num[k] += kHlrLevelWeight[3] * all[k]; den[k] += kHlrLevelWeight[3] * all[4 + k]; }
            float* o = &chroma[(size_t(gy) * gw + gx) * 3];
            hlrSolveKappa(num, den, o);
        }
    if (cellChroma) *cellChroma = chroma;
    // Pass 5 (HLR_FILL): only clipped sites, only upward. The other colours at the site come from its 8 neighbours
    // exactly as the bilinear demosaic would interpolate them (same offsets, same edge clamp), so the structure is
    // the one at THIS site, not a quad mean across a steep edge. A colour with any clipped neighbour is a lower bound.
    static const int kNx[8] = {-1, 1, 0, 0, -1, -1, 1, 1};
    static const int kNy[8] = {0, 0, -1, 1, -1, 1, -1, 1};
    const float cellPx = static_cast<float>(2 * g.cellQ);
    const int maxI = static_cast<int>(w) - 1, maxJ = static_cast<int>(h) - 1;
    std::vector<float> out = norm;
    parallelForRows(h, [&](size_t r0, size_t r1) {
        for (int y = static_cast<int>(r0); y < static_cast<int>(r1); ++y)
            for (int x = 0; x <= maxI; ++x) {
                const size_t i = size_t(y) * w + size_t(x);
                if (!clip[i]) continue;
                const int c = layout.cell[y & 1][x & 1];
                // kappa at the site: bilinear between cell centres, clamped at the frame edge.
                const float u = (static_cast<float>(x) + 0.5f) / cellPx - 0.5f;
                const float v = (static_cast<float>(y) + 0.5f) / cellPx - 0.5f;
                const float fu = std::floor(u), fv = std::floor(v);
                const float tu = u - fu, tv = v - fv;
                const int ix0 = std::min(std::max(static_cast<int>(fu), 0), gw - 1);
                const int ix1 = std::min(std::max(static_cast<int>(fu) + 1, 0), gw - 1);
                const int iy0 = std::min(std::max(static_cast<int>(fv), 0), gh - 1);
                const int iy1 = std::min(std::max(static_cast<int>(fv) + 1, 0), gh - 1);
                float k[3];
                for (int ch = 0; ch < 3; ++ch) {
                    const float a0 = chroma[(size_t(iy0) * gw + ix0) * 3 + ch], b0 = chroma[(size_t(iy0) * gw + ix1) * 3 + ch];
                    const float c0 = chroma[(size_t(iy1) * gw + ix0) * 3 + ch], d0 = chroma[(size_t(iy1) * gw + ix1) * 3 + ch];
                    const float top = a0 + (b0 - a0) * tu, bot = c0 + (d0 - c0) * tu;
                    k[ch] = top + (bot - top) * tv;
                }
                // The other colours at the site (demosaic neighbourhood), white-balanced.
                float sum[3] = {0.0f, 0.0f, 0.0f};
                float cnt[3] = {0.0f, 0.0f, 0.0f};
                int clipBits = 1 << c;
                for (int n = 0; n < 8; ++n) {
                    const int nx = std::min(std::max(x + kNx[n], 0), maxI);
                    const int ny = std::min(std::max(y + kNy[n], 0), maxJ);
                    const int t = layout.cell[ny & 1][nx & 1];
                    if (t == c) continue;
                    const size_t j = size_t(ny) * w + size_t(nx);
                    sum[t] += norm[j] * wb[t];
                    cnt[t] += 1.0f;
                    if (clip[j]) clipBits |= 1 << t;
                }
                const float s = norm[i] * wb[c];
                sum[c] = s;
                cnt[c] = 1.0f;
                if (clipBits == 7)  // fully clipped: a damped near-neighbour tint
                    for (int ch = 0; ch < 3; ++ch) k[ch] *= kHlrFullChroma;
                // ref = max(the unclipped colours' level, the lowest level every clipped lower bound allows): a clipped
                // channel whose estimate would stay under its own clipped value lifts the others with it, so the
                // clipped channels keep the neighbour RATIO (hue) instead of the clip level's.
                float refU = -1.0e30f, refC = -1.0e30f, su = 0.0f, nu = 0.0f;
                for (int ch = 0; ch < 3; ++ch) {
                    if (!(cnt[ch] > 0.0f)) continue;
                    const float l = std::log2(std::max(sum[ch] / cnt[ch], kHlrEps)) - k[ch];
                    if ((clipBits & (1 << ch)) == 0) { su += l; nu += 1.0f; }
                    else refC = std::max(refC, l);
                }
                if (nu > 0.0f) refU = su / nu;
                const float est = std::exp2(std::max(refU, refC) + k[c]);
                if (!(est > s)) continue;
                out[i] = std::min(est, kHlrHeadroom * s) / wb[c];
            }
    });
    norm.swap(out);
}

RecoveryClipLevels recoveryClipLevels(const uint16_t* cfa, const FrameInfo& info, const RawMeta& meta) {
    RecoveryClipLevels out;  // every threshold defaults to 1.0: only a site at the very white level is clipped
    const uint32_t w = info.width, h = info.height;
    if (w == 0 || h == 0 || cfa == nullptr) return out;
    // Stage-1 level resolution, identical to developCpu.
    const bool useFrameBlack = info.dynamicBlack[0] >= 0;
    const float white = info.dynamicWhite > 0 ? static_cast<float>(info.dynamicWhite) : static_cast<float>(meta.white);
    float black[4], range[4];
    for (int slot = 0; slot < 4; ++slot) {
        black[slot] = useFrameBlack ? static_cast<float>(info.dynamicBlack[slot]) : static_cast<float>(meta.black[slot]);
        range[slot] = white > black[slot] ? white - black[slot] : 1.0f;
    }
    const CfaLayout layout = layoutFor(info.cfa);
    // The per-site normalization is monotone in the raw value, so the per-channel maximum and the plateau count
    // are computed on raw integers (a vectorizable max, then a count against an exact per-slot raw threshold)
    // and give the identical numbers a per-site float scan would (the threshold search re-evaluates the very
    // same float expression). The scan is the per-frame CPU cost of the GPU path, hence the care.
    const auto normOf = [&](int slot, uint32_t raw) {
        return std::min(std::max((static_cast<float>(raw) - black[slot]) / range[slot], 0.0f), 1.0f);
    };
    std::vector<uint16_t> rowMax(static_cast<size_t>(h) * 2, 0);
    parallelForRows(h, [&](size_t y0, size_t y1) {
        for (size_t y = y0; y < y1; ++y) {
            const uint16_t* row = cfa + y * w;
            uint16_t m0 = 0, m1 = 0;
            uint32_t x = 0;
            for (; x + 1 < w; x += 2) {
                m0 = std::max(m0, row[x]);
                m1 = std::max(m1, row[x + 1]);
            }
            if (x < w) m0 = std::max(m0, row[x]);
            rowMax[y * 2] = m0;
            rowMax[y * 2 + 1] = m1;
        }
    });
    uint16_t maxRaw[4] = {0, 0, 0, 0};
    for (uint32_t y = 0; y < h; ++y)
        for (int px = 0; px < 2; ++px) {
            const int slot = cellSlot(y & 1, px);
            maxRaw[slot] = std::max(maxRaw[slot], rowMax[static_cast<size_t>(y) * 2 + px]);
        }
    float maxNorm[3] = {0.0f, 0.0f, 0.0f};
    for (int slot = 0; slot < 4; ++slot) {
        const int color = layout.cell[slot / 2][slot % 2];
        maxNorm[color] = std::max(maxNorm[color], normOf(slot, maxRaw[slot]));
    }
    // Plateau count: sites within kBand of the channel maximum.
    constexpr float kBand = 0.004f;
    // Smallest raw value of each slot whose normalized level reaches the plateau floor (monotone: binary search).
    uint32_t rawFloor[4], rawTop[4];
    for (int slot = 0; slot < 4; ++slot) {
        const float topN = maxNorm[layout.cell[slot / 2][slot % 2]];
        const float floorN = topN - kBand;
        uint32_t lo = 0, hi = 65536;  // 65536 = unreachable
        while (lo < hi) {
            const uint32_t mid = (lo + hi) / 2;
            if (normOf(slot, mid) >= floorN) hi = mid; else lo = mid + 1;
        }
        rawFloor[slot] = lo;
        lo = 0; hi = 65536;
        while (lo < hi) {
            const uint32_t mid = (lo + hi) / 2;
            if (normOf(slot, mid) >= topN) hi = mid; else lo = mid + 1;
        }
        rawTop[slot] = lo;
    }
    std::vector<uint32_t> rowCount(static_cast<size_t>(h) * 2, 0), rowTop(static_cast<size_t>(h) * 2, 0);
    parallelForRows(h, [&](size_t y0, size_t y1) {
        for (size_t y = y0; y < y1; ++y) {
            const uint16_t* row = cfa + y * w;
            const uint32_t f0 = rawFloor[cellSlot(static_cast<int>(y & 1), 0)];
            const uint32_t f1 = rawFloor[cellSlot(static_cast<int>(y & 1), 1)];
            const uint32_t t0 = rawTop[cellSlot(static_cast<int>(y & 1), 0)];
            const uint32_t t1 = rawTop[cellSlot(static_cast<int>(y & 1), 1)];
            uint32_t c0 = 0, c1 = 0, k0 = 0, k1 = 0;
            uint32_t x = 0;
            for (; x + 1 < w; x += 2) {
                c0 += row[x] >= f0;
                c1 += row[x + 1] >= f1;
                k0 += row[x] >= t0;
                k1 += row[x + 1] >= t1;
            }
            if (x < w) { c0 += row[x] >= f0; k0 += row[x] >= t0; }
            rowCount[y * 2] = c0;
            rowCount[y * 2 + 1] = c1;
            rowTop[y * 2] = k0;
            rowTop[y * 2 + 1] = k1;
        }
    });
    uint64_t band[3] = {0, 0, 0}, top[3] = {0, 0, 0};
    for (uint32_t y = 0; y < h; ++y)
        for (int px = 0; px < 2; ++px) {
            band[layout.cell[y & 1][px]] += rowCount[static_cast<size_t>(y) * 2 + px];
            top[layout.cell[y & 1][px]] += rowTop[static_cast<size_t>(y) * 2 + px];
        }
    for (int c = 0; c < 3; ++c) { out.maxNorm[c] = maxNorm[c]; out.plateau[c] = band[c]; out.topCount[c] = top[c]; }
    constexpr uint64_t kMinPlateau = 16;
    // A SHARP peak: enough sites, and the maximum code itself holds a real share of the band (noise or a smooth
    // highlight spreads over many codes and never does).
    const auto sharp = [&](int c) { return band[c] >= kMinPlateau && top[c] >= kMinPlateau && top[c] * 4 >= band[c]; };
    // Own saturation: only a sharp peak in the top 0.5% of the raw range counts. Green saturates first on real sensors.
    bool saturated[3];
    for (int c = 0; c < 3; ++c) saturated[c] = maxNorm[c] >= 0.995f && sharp(c);
    for (int c = 0; c < 3; ++c)
        if (saturated[c]) out.threshold[c] = maxNorm[c] - kBand;
    // Red/blue below the top of the range: the capture pipeline caps them at the green clip level times the frame's own
    // neutral ratio (measured: R/B pile up sharply at e.g. 0.46-0.72 of white while green sits at 0.9984, and the
    // ratio drifts per frame with the camera's AWB, so it cannot be tied to the container's neutral). A sharp peak on
    // R/B counts only while green itself is saturated; noise never makes a peak that sharp.
    if (saturated[1])
        for (int c = 0; c < 3; c += 2)
            if (!saturated[c] && sharp(c)) out.threshold[c] = maxNorm[c] - kBand;
    return out;
}

// ---- D1 "Measure" (docs/DCG_PLAN.md, report P1) --------------------------
// The candidate generator over one frame's measured numbers. The gates are
// recoveryClipLevels' own (the ground truth the A2 test pins): a candidate
// white exists only where green itself saturates with a sharp peak
// (maxNorm >= 0.995, >= 16 sites at the peak, >= 25% band share). An
// unreliable plateau yields NO_CANDIDATE — the report's "never fabricate
// numbers" — and the blacks stay what the frame already resolves to (the
// measurement certifies the existing calibration; a black candidate would
// need masked optical black or a dark-frame recording, which the frame
// itself cannot supply).

// Inverse of the stage-1 per-site normalization for one slot: the RAW code
// that normalizes to `normV`. Monotone (recoveryClipLevels binary-searches
// this same expression), so a linear scan from the rounded guess is exact.
namespace {
float rawCodeOfNorm(float blackSlot, float rangeSlot, float normV) {
    // (code - black) / range = normV  =>  code = black + normV * range.
    const float code = blackSlot + normV * rangeSlot;
    if (!(code >= 0.0f)) return 0.0f;
    if (code > 65535.0f) return 65535.0f;
    return code;
}
}  // namespace

RawLevelsCandidate measureRawLevelsCandidate(const uint16_t* cfa,
                                              const FrameInfo& info,
                                              const RawMeta& meta) {
    RawLevelsCandidate out;
    // The measurement's level resolution: the same stage-1 chain (frame
    // dynamic > container metadata) recoveryClipLevels resolves internally,
    // resolved here through the shared D1 rule with an empty override —
    // identical numbers, one source of truth.
    float white;
    float black[4];
    resolveRawLevels(RawLevelsOverride(), info, meta, white, black);
    float range[4];
    for (int slot = 0; slot < 4; ++slot)
        range[slot] = white > black[slot] ? white - black[slot] : 1.0f;

    const RecoveryClipLevels lv = recoveryClipLevels(cfa, info, meta);
    for (int c = 0; c < 3; ++c) {
        out.maxNorm[c] = lv.maxNorm[c];
        out.plateau[c] = lv.plateau[c];
        out.topCount[c] = lv.topCount[c];
    }
    // The blacks the frame already resolves to (certified, not invented):
    // a candidate always carries them so the UI can show "what you have
    // vs what was measured" without a second resolution call.
    for (int slot = 0; slot < 4; ++slot)
        out.black[slot] = black[slot];

    // The gates, recomputed from the measured numbers (recoveryClipLevels'
    // own thresholds; the A2 unit contracts pin them on synthetic frames):
    // green must saturate at the top of the range with a SHARP peak — a
    // pile below the 0.995 gate or a smooth bright patch never certifies a
    // white candidate. R/B piggy-back thresholds (their own sharp peaks
    // while green saturates) ride along as thresholds; they never supply
    // the white.
    constexpr uint64_t kMinPlateau = 16;
    constexpr float kNormGate = 0.995f;
    const auto sharp = [&](int c) {
        return lv.plateau[c] >= kMinPlateau && lv.topCount[c] >= kMinPlateau
            && lv.topCount[c] * 4 >= lv.plateau[c];
    };
    const bool gSaturated = lv.maxNorm[1] >= kNormGate && sharp(1);
    if (!gSaturated)
        return out;  // NoCandidate: no fabricated numbers, measured stats only

    // The candidate white: green's measured plateau mapped back to a RAW
    // code through the G slot's own normalization (both green slots share
    // one G channel; the plateau is the channel maximum's code, monotone).
    // Slots 1 and 3 are the two green positions in the 2x2 (r, g, g, b)
    // order; the G channel's maxNorm is the max over both, so the inverse
    // through either slot's range reproduces the same code when the
    // greens share a black (the near-universal case; a split pair takes
    // the first green's slot, the honest convention).
    const float gNorm = lv.maxNorm[1];
    out.white = rawCodeOfNorm(black[1], range[1], gNorm);
    // The thresholds the recovery stages would use, measured (R/B only
    // where their own peaks were sharp under green's saturation).
    for (int c = 0; c < 3; ++c)
        out.threshold[c] = lv.threshold[c];
    out.verdict = RawLevelsCandidate::Verdict::Candidate;
    return out;
}

float highlightKnee(float ref, float gainScale) {
    if (!(ref > 0.0f) || !std::isfinite(ref) || !(gainScale > 0.0f) || !std::isfinite(gainScale))
        return kHighlightKneeMax;
    const float k = ref * gainScale;
    return std::min(std::max(k, kHighlightKneeMin), kHighlightKneeMax);
}

void appendLumaSamples(const ImageF& img, size_t stride, std::vector<float>& out) {
    if (stride == 0) stride = 1;
    const size_t px = static_cast<size_t>(img.w) * img.h;
    for (size_t p = 0; p < px; p += stride) {
        const float r = img.rgb[p * 3], g = img.rgb[p * 3 + 1], b = img.rgb[p * 3 + 2];
        const float y = 0.2126f * r + 0.7152f * g + 0.0722f * b;
        if (std::isfinite(y) && y >= 0.0f) out.push_back(y);
    }
}

float lumaQuantile(std::vector<float>& samples, float p) {
    if (samples.empty()) return 0.0f;
    const float q = std::min(std::max(p, 0.0f), 1.0f);
    const size_t k = std::min(samples.size() - 1,
                              static_cast<size_t>(q * static_cast<float>(samples.size() - 1) + 0.5f));
    std::nth_element(samples.begin(), samples.begin() + static_cast<std::ptrdiff_t>(k), samples.end());
    return samples[k];
}

ImageF developCpu(const uint16_t* cfa, const FrameInfo& info, const RawMeta& meta, const Grade& grade, const Lut* lut, const CompiledLutBinding* binding, const RawLevelsOverride& rawLevels) {
    const uint32_t w = info.width;
    const uint32_t h = info.height;
    ImageF img;

    if (w == 0 || h == 0 || cfa == nullptr)
        return img;

    const CfaLayout layout = layoutFor(info.cfa);
    const size_t n = static_cast<size_t>(w) * h;

    // ---- Stages 1-3 operate on the CFA, per site. ----
    std::vector<float> norm(n);

    // Stage 1: black/white normalization per CFA channel. The frame's
    // dynamic RAW levels win when it carried them (owner request
    // 2026-11-11 section 3: Android Camera2 defines dynamic black/white
    // levels as per-frame RAW calibration); the FrameInfo sentinel -1
    // means "this frame did not report a level", and the container
    // RawMeta values are the fallback. The D1 RAW Levels override grafts
    // onto that chain PER SLOT (resolveRawLevels — the one shared rule;
    // an all-sentinel override keeps this bit-identical to the pre-D1
    // expression). Hoisted out of the loop: the chosen levels are
    // constant for the whole frame.
    float white;
    float black[4];
    resolveRawLevels(rawLevels, info, meta, white, black);
    float range[4];
    for (int slot = 0; slot < 4; ++slot)
        range[slot] = white > black[slot] ? white - black[slot] : 1.0f;
    // Parallel: per-output-row. Reads: cfa (immutable input), the hoisted
    // black[4]/range[4]. Writes: only this row's norm[] elements.
    parallelForRows(h, [&](size_t y0, size_t y1) {
        for (uint32_t y = static_cast<uint32_t>(y0); y < y1; ++y) {
            for (uint32_t x = 0; x < w; ++x) {
                const int slot = cellSlot(y & 1, x & 1);
                float v = (static_cast<float>(cfa[y * static_cast<size_t>(w) + x]) - black[slot]) / range[slot];
                norm[y * static_cast<size_t>(w) + x] = std::min(std::max(v, 0.0f), 1.0f);
            }
        }
    });

    // Highlight recovery needs the raw clip mask measured BEFORE lens shading (the sensor saturates at
    // the raw level, not at the shaded one); built here, consumed by the CFA reconstruction after stage 2.
    // Stage 3 (Neutral) and Recovery share the per-frame, per-channel clip flags (measured plateau, or the white
    // level itself when the frame has no sharp saturation peak), taken here on the pre-shading raw values.
    std::vector<uint8_t> preClip;
    if (grade.highlightRecovery || grade.highlightReconstruction) {
        RecoveryClipLevels levels = recoveryClipLevels(cfa, info, meta);
        // D1: the RAW Levels override's clip-mask thresholds replace the
        // measured ones per channel (an explicit user calibration wins over
        // the per-frame plateau detection; a sentinel threshold keeps the
        // measured value — the whole point of omit-when-default).
        for (int c = 0; c < 3; ++c)
            if (rawLevels.overridesThreshold(c))
                levels.threshold[c] = rawLevels.threshold[c];
        preClip.resize(n);
        for (uint32_t y = 0; y < h; ++y)
            for (uint32_t x = 0; x < w; ++x) {
                const size_t i = static_cast<size_t>(y) * w + x;
                preClip[i] = norm[i] >= levels.threshold[layout.cell[y & 1][x & 1]] ? 1 : 0;
            }
    }

    // Stage 2: lens shading gain (bilinear on the shading map in sensor
    // coordinates; identity when the map is empty). Skipped when the grade
    // asks to KEEP the optical vignette (grade.keepVignetting false) — the
    // frame then keeps the vignette the sensor actually recorded.
    if (grade.keepVignetting && !meta.lensShading.empty() && meta.shadingW > 0 && meta.shadingH > 0) {
        const float du = w > 1 ? 1.0f / static_cast<float>(w - 1) : 0.0f;
        const float dv = h > 1 ? 1.0f / static_cast<float>(h - 1) : 0.0f;
        // Parallel: per-output-row. Reads: meta (immutable), this row's
        // norm[] values. Writes: only this row's norm[] elements.
        parallelForRows(h, [&](size_t y0, size_t y1) {
            for (uint32_t y = static_cast<uint32_t>(y0); y < y1; ++y) {
                for (uint32_t x = 0; x < w; ++x) {
                    const int slot = cellSlot(y & 1, x & 1);
                    const float gain = sampleShading(meta,
                        static_cast<float>(x) * du, static_cast<float>(y) * dv, slot);
                    norm[y * static_cast<size_t>(w) + x] *= gain;
                }
            }
        });
    }

    // Recovery (highlights round 4): the clipped sites are reconstructed ON THE CFA, before the demosaic, from the
    // local opposed chroma of their unclipped neighbours (reconstructHighlightsCfa, Develop.h). It replaces stage 3
    // (no cap) and the old post-demosaic ratio estimate (recoverClippedHighlights, kept for the hr_* tools); the WB
    // and camera matrix below run unchanged, so unclipped sites are bit-identical to the Neutral path.
    if (grade.highlightRecovery) {
        const float wbInv[3] = {
            meta.asShotNeutral[0] > 0.0f ? 1.0f / meta.asShotNeutral[0] : 1.0f,
            meta.asShotNeutral[1] > 0.0f ? 1.0f / meta.asShotNeutral[1] : 1.0f,
            meta.asShotNeutral[2] > 0.0f ? 1.0f / meta.asShotNeutral[2] : 1.0f,
        };
        reconstructHighlightsCfa(norm, preClip, w, h, info.cfa, wbInv);
    }

    // Stage 3: highlight reconstruction — a channel clipped at white carries
    // no level information, so it is capped at the level the still-unclipped
    // channels in its 2x2 cell carry; that keeps clipped areas neutral instead
    // of magenta. Per cell, per color: track the minimum normalized level and
    // whether every site of that color is clipped. The ceiling L is the
    // lowest post-WB level among colors that still have an unclipped site
    // (when every color is clipped, among all colors — a uniform fully
    // clipped patch then stays at 1.0). Every site at or above white is then
    // clipped to the pre-WB value that maps to L (L / gain).
    // Toggleable (RAW-04): grade.highlightReconstruction false skips this
    // stage entirely, so clipped sites keep their raw clipped level and can
    // read magenta — the sensor-channel artifact the owner wants optional.
    if (grade.highlightReconstruction && !grade.highlightRecovery) {
        const float gain[3] = {
            meta.wbGains[0] > 0.0f ? meta.wbGains[0] : 1.0f,
            meta.wbGains[1] > 0.0f ? meta.wbGains[1] : 1.0f,
            meta.wbGains[2] > 0.0f ? meta.wbGains[2] : 1.0f,
        };
        const uint32_t cellCols = (w + 1) / 2;
        const uint32_t cellRows = (h + 1) / 2;
        for (uint32_t cy = 0; cy < cellRows; ++cy) {
            for (uint32_t cx = 0; cx < cellCols; ++cx) {
                const int x0 = static_cast<int>(cx * 2);
                const int y0 = static_cast<int>(cy * 2);
                const int x1 = std::min(x0 + 1, static_cast<int>(w) - 1);
                const int y1 = std::min(y0 + 1, static_cast<int>(h) - 1);

                // Formula X (owner decision 2026-11-26): the ceiling comes from the CLIPPED channels only.
                float minClipV[3] = {-1.0f, -1.0f, -1.0f};  // lowest level among a colour's CLIPPED sites
                bool clipped[3] = {false, false, false};
                for (int yy = y0; yy <= y1; ++yy) {
                    for (int xx = x0; xx <= x1; ++xx) {
                        const int color = layout.cell[yy & 1][xx & 1];
                        const size_t site = static_cast<size_t>(yy) * w + xx;
                        if (preClip[site]) {
                            const float v = norm[site];
                            clipped[color] = true;
                            if (minClipV[color] < 0.0f || v < minClipV[color])
                                minClipV[color] = v;
                        }
                    }
                }

                // Only cells with at least one clipped site are capped; unclipped cells stay bit-identical.
                // The ceiling is the lowest post-WB level among the CLIPPED colours (a clipped channel
                // carries no information above its own clip level), and EVERY site of the cell is capped
                // to it: when green clips first (smallest WB gain), the unclipped red/blue that sit above
                // green's clip level are brought down to it (neutral highlight, no magenta), while a
                // channel already below the ceiling is never touched (a saturated yellow lamp keeps its
                // low blue; a light whose only clipped channel is red stays red).
                if (!(clipped[0] || clipped[1] || clipped[2]))
                    continue;
                float ceiling = -1.0f;
                for (int c = 0; c < 3; ++c) {
                    if (!clipped[c])
                        continue;
                    const float level = minClipV[c] * gain[c];
                    if (ceiling < 0.0f || level < ceiling)
                        ceiling = level;
                }
                if (ceiling < 0.0f)
                    continue;

                for (int yy = y0; yy <= y1; ++yy) {
                    for (int xx = x0; xx <= x1; ++xx) {
                        const size_t idx = static_cast<size_t>(yy) * w + xx;
                        const float cap = ceiling / gain[wbIndex(layout.cell[yy & 1][xx & 1])];
                        if (norm[idx] > cap)
                            norm[idx] = cap;
                    }
                }
            }
        }
    }

    // ---- Stage 4: bilinear demosaic. ----
    img = demosaicBilinear(norm, w, h, info.cfa);


    // ---- Stage 5+6: white balance + camera color transform (DNG 1.6 §6). ----
    // The container's ColorMatrix1 maps XYZ -> native camera RGB: multiplying
    // it onto camera RGB (the old code) inverts the wrong direction and puts
    // a green cast on neutrals. The correct path, when ForwardMatrix1 is
    // present (it is in MCRAW containers), is:
    //   1. normalize camera RGB by asShotNeutral (the WB itself — applying
    //      wbGains first and then dividing by asShotNeutral would double it),
    //   2. XYZ_D50 = ForwardMatrix * Calibration * cameraNorm,
    //   3. adapt D50 -> D65 (Bradford) and map XYZ -> linear Rec.709.
    // With no ForwardMatrix, fall back to the documented ColorMatrix path:
    // XYZ = (CAL * CM)^-1 * cameraNorm (then the same D50/D65 handling; CM is
    // calibrated for the D65-ish illuminant here, which is the best
    // documented approximation).
    // WP 6.3: with a DCP profile (grade.dcp) both stages are replaced by the
    // profile chain — its cameraToXyzD50 already carries the white balance,
    // so there is no separate asShotNeutral divide. (Highlights round 4 CFA
    // reconstruction already restored un-WB camera CFA levels, so no WB
    // undo is needed here.)
    if (grade.dcp != nullptr) {
        const DcpRenderParams& d = *grade.dcp;
        float m[9];
        for (int i = 0; i < 9; ++i) m[i] = d.cameraToProPhoto[i];
        // Parallel: per-output-row; every step of the chain is per pixel.
        parallelForRows(h, [&](size_t y0, size_t y1) {
            applyDcpCameraToWorking(d, img.rgb.data() + y0 * w * 3,
                                    (y1 - y0) * static_cast<size_t>(w), m);
        });
    } else {
        // Combined camera-normalized -> linear Rec.709 (D65) matrix.
        float cam2rgb[9];
        const bool hasProfile = buildCameraToRec709(meta, cam2rgb);

        const float invNeutral[3] = {
            meta.asShotNeutral[0] > 0.0f ? 1.0f / meta.asShotNeutral[0] : 1.0f,
            meta.asShotNeutral[1] > 0.0f ? 1.0f / meta.asShotNeutral[1] : 1.0f,
            meta.asShotNeutral[2] > 0.0f ? 1.0f / meta.asShotNeutral[2] : 1.0f,
        };

        for (size_t i = 0; i < img.rgb.size(); i += 3) {
            // WB == division by asShotNeutral (reciprocal of wbGains).
            float r = img.rgb[i + 0] * invNeutral[0];
            float g = img.rgb[i + 1] * invNeutral[1];
            float b = img.rgb[i + 2] * invNeutral[2];
            if (hasProfile) {
                const float rr = cam2rgb[0] * r + cam2rgb[1] * g + cam2rgb[2] * b;
                const float gg = cam2rgb[3] * r + cam2rgb[4] * g + cam2rgb[5] * b;
                const float bb = cam2rgb[6] * r + cam2rgb[7] * g + cam2rgb[8] * b;
                r = rr; g = gg; b = bb;
            }
            img.rgb[i + 0] = r;
            img.rgb[i + 1] = g;
            img.rgb[i + 2] = b;
        }
    }

    // ---- Stages 7-8: noise reduction (owner request DN-01..DN-08). ----
    // Chroma first, then luma: the chroma stage's edge gate uses the luma
    // structure of the still-noisy image either way, but running chroma
    // first gives the luma stage a cleaner image to smooth. Both run on the
    // demosaiced, color-transformed RGB before every tone control — noise
    // is a property of the sensor signal, and the sharpening/detail stages
    // (19-20) amplify what survives. Guarded by `!= 0`, so a neutral grade
    // allocates nothing and stays bit-identical to the old pipeline.
    if (grade.chromaDenoise != 0.0f)
        denoiseChroma(img, std::min(std::max(grade.chromaDenoise, 0.0f), 100.0f) / 100.0f);
    if (grade.noiseReduction != 0.0f)
        denoiseLuma(img, std::min(std::max(grade.noiseReduction, 0.0f), 100.0f) / 100.0f);
    // Stage 8b: glitter suppression (opt-in; off = no call, bit-identical). The local Highlights stage
    // reads its neighbourhood from the PRE-glitter image (the GPU's base pass reads the chain texture
    // POST also fetches from, before the in-shader glitter block), so snapshot it when both are on.
    ImageF preGlitter;
    const bool snapPreGlitter = grade.glitterSuppress && grade.highlights != 0.0f;
    if (snapPreGlitter)
        preGlitter = img;
    if (grade.glitterSuppress)
        suppressGlitter(img);

    // ---- Stages 9-20: the grade's tone/color controls. ----
    // Extracted verbatim into applyToneColorStagesCpu (E7) so the .cube
    // bake reuses the SAME code path; the call is the old inline block,
    // so the pipeline's pixels are bit-identical.
    applyToneColorStagesCpu(img, grade, snapPreGlitter ? &preGlitter : nullptr);

    // ---- Stage 21: sharpness (grade.sharpness in [-100, 100], 0 = neutral). ----
    // ---- Stage 22: detail    (grade.detail    in [-100, 100], 0 = neutral). ----
    // COL-15: edge sharpness and fine-texture contrast on separate scales.
    // Both are luminance-only unsharp masks (see unsharpLuma): Sharpness at
    // radius 1.5 px (edge scale), Detail at radius 0.75 px (fine texture).
    // Amount = 0.5 * (v/100), clamped to [-0.5, 0.5]. When BOTH are neutral
    // the fast path below allocates no blur and touches nothing — bit
    // identical to the pre-detail pipeline (locked by the golden tests).
    if (grade.sharpness != 0.0f || grade.detail != 0.0f) {
        if (grade.sharpness != 0.0f) {
            const float amount =
                std::min(std::max(0.5f * (grade.sharpness / 100.0f), -0.5f), 0.5f);
            unsharpLuma(img, 1.5f, amount);
        }
        if (grade.detail != 0.0f) {
            const float amount =
                std::min(std::max(0.5f * (grade.detail / 100.0f), -0.5f), 0.5f);
            unsharpLuma(img, 0.75f, amount);
        }
    }

    // ---- Stage 23: tonemapping (grade.tonemap, 0 = off, 1 = ACES, 2 = AgX). ----
    // ---- Stage 24: LUT (lut + grade.lutStrength in [0, 1], 0 = bypass). ----
    // COL-16/COL-07: both stages now route through applyManagedLutStage
    // (rawedit/Color.h), which owns the role ordering for managed LUT
    // interpretations. With binding == nullptr (every existing call site
    // and every pre-management record) the router runs the legacy pair
    // verbatim — tonemapFrame then applyLut, byte-identical to the old
    // stage 23/24 sequence, locked by the golden hashes. Input/output of
    // both stages is the linear working space (linear Rec.709 primaries);
    // the Rec.709 OETF stays in the JNI bridge tail. The ACES and AgX
    // fits are recorded in the Grade comment block in Develop.h; the
    // strength blend and the color-space contract in rawedit/Lut.h; the
    // managed roles in rawedit/Color.h. No LUT or strength 0 = exact
    // passthrough (the old look); the router keeps the neutral fast path
    // allocation-free.
    applyManagedLutStage(img, lut, binding, grade.tonemap, grade.lutStrength);

    return img;
}

// The RAW-13 linear develop: the minimal, fully-documented stage list that
// turns CFA samples into the LINEAR DNG's pixel data. Exactly three stages
// of the full developCpu pipeline run (the ones a scene-referred linear
// deliverable needs and nothing the display path owns):
//   stage 1  — black/white normalization per CFA channel, frame-preferred
//              levels (the same rule developCpu stage 1 uses)
//   stage 4  — bilinear demosaic (demosaicBilinear, the shared code)
//   stage 5  — as-shot white balance: multiply by 1/asShotNeutral
// Deliberately NOT run: lens shading (2), highlight reconstruction (3),
// camera->Rec.709 (6), denoise (7-8), the tone controls (9-20, color wheel
// and split tone included), the detail stages (21-22), tonemapping (23) and
// the LUT (24). The output stays in
// the camera-native RGB primaries, scene-referred, linear — "Görüntüleme
// ton eşlemesi ile lineer veri çıkışı ayrı yollar" (the display tone map
// and the linear data output are separate paths; owner spec RAW-13). The
// stage list is recorded verbatim in the DNG's ImageDescription tag (see
// DngWriter.cpp kLinearDngStages, which names this function — the two must
// not drift apart).
//
// Output: width*height*3 uint16 samples, row-major, r-g-b order, the float
// 0..1 values scaled by 65535 (rounded, clamped) — the exact bit layout
// writeLinearDng serializes into the strip.
std::vector<uint16_t> developLinear(const uint16_t* cfa, const FrameInfo& info,
                                    const RawMeta& meta) {
    const uint32_t w = info.width;
    const uint32_t h = info.height;
    std::vector<uint16_t> out;
    if (w == 0 || h == 0 || cfa == nullptr)
        return out;

    const size_t n = static_cast<size_t>(w) * h;

    // Stage 1: black/white normalization per CFA channel — copied from
    // developCpu stage 1 (same frame-preferred rule, same slot mapping;
    // D1 note: the linear DNG export keeps the RESOLVED levels — it takes
    // no RawLevelsOverride, the export path resolves once at the seam).
    std::vector<float> norm(n);
    const bool useFrameBlack = info.dynamicBlack[0] >= 0;
    const float white = info.dynamicWhite > 0
        ? static_cast<float>(info.dynamicWhite)
        : static_cast<float>(meta.white);
    float black[4];
    for (int slot = 0; slot < 4; ++slot)
        black[slot] = useFrameBlack
            ? static_cast<float>(info.dynamicBlack[slot])
            : static_cast<float>(meta.black[slot]);
    float range[4];
    for (int slot = 0; slot < 4; ++slot)
        range[slot] = white > black[slot] ? white - black[slot] : 1.0f;
    for (uint32_t y = 0; y < h; ++y) {
        for (uint32_t x = 0; x < w; ++x) {
            const int slot = cellSlot(y & 1, x & 1);
            const float v =
                (static_cast<float>(cfa[y * static_cast<size_t>(w) + x]) -
                 black[slot]) / range[slot];
            norm[y * static_cast<size_t>(w) + x] =
                std::min(std::max(v, 0.0f), 1.0f);
        }
    }

    // Stage 4: bilinear demosaic (the shared code path with developCpu).
    const ImageF img = demosaicBilinear(norm, w, h, info.cfa);

    // Stage 5: as-shot white balance — multiply by 1/asShotNeutral, the
    // same per-channel reciprocals developCpu stage 5 computes. No camera
    // ->Rec.709 after it: the pixels stay in the camera-native primaries
    // (ColorMatrix1 in the DNG describes them; AsShotNeutral is written as
    // (1,1,1) because this multiply already applied the WB).
    const float invNeutral[3] = {
        meta.asShotNeutral[0] > 0.0f ? 1.0f / meta.asShotNeutral[0] : 1.0f,
        meta.asShotNeutral[1] > 0.0f ? 1.0f / meta.asShotNeutral[1] : 1.0f,
        meta.asShotNeutral[2] > 0.0f ? 1.0f / meta.asShotNeutral[2] : 1.0f,
    };

    // Float 0..1 -> uint16 (x 65535, rounded, clamped).
    out.resize(img.rgb.size());
    for (size_t i = 0; i < img.rgb.size(); ++i) {
        float v = img.rgb[i] * invNeutral[i % 3];
        v = std::min(std::max(v, 0.0f), 1.0f);
        out[i] = static_cast<uint16_t>(std::lround(v * 65535.0f));
    }
    return out;
}

} // namespace rawedit
