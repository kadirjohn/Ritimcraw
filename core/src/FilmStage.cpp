// rawedit film per-pixel stage — WP 6.3. See rawedit/FilmStage.h.

#include <rawedit/FilmStage.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <vector>

#include <rawedit/ColorModel.h>
#include <rawedit/Develop.h>
#include <rawedit/Parallel.h>

namespace rawedit {

namespace {

// FilmShaper (app/.../film/FilmLut3D.kt) / tools/film-ref/filmref/shaper.py.
constexpr float kA = 0.0075f;
constexpr float kB = 7.0f;
constexpr float kC = 0.07329248f;
constexpr float kM = 10.44426855f;
constexpr float kLinCut = 0.00262409f;
constexpr float kLogCut = 0.02740668f;

int axisIndex(float c, int n) {
    if (!(c > 0.0f)) return 0;
    if (c >= 1.0f) return n - 2;
    const int i = static_cast<int>(c * static_cast<float>(n - 1));
    return i < n - 2 ? i : n - 2;
}

float axisFrac(float c, int i, int n) {
    if (!(c > 0.0f)) return 0.0f;
    if (c >= 1.0f) return 1.0f;
    return c * static_cast<float>(n - 1) - static_cast<float>(i);
}

inline const float* node(const FilmLut& l, int r, int g, int b) {
    return &l.values[(static_cast<size_t>(b * l.size + g) * l.size + r) * 3];
}

} // namespace

float filmHalfToFloat(uint16_t h) {
    const uint32_t sign = (h >> 15) & 1u;
    const uint32_t exp = (h >> 10) & 0x1Fu;
    const uint32_t mant = h & 0x3FFu;
    float v;
    if (exp == 0) {
        v = std::ldexp(static_cast<float>(mant), -24);
    } else if (exp == 0x1F) {
        v = mant == 0 ? INFINITY : NAN;
    } else {
        const uint32_t bits = ((exp - 15 + 127) << 23) | (mant << 13);
        std::memcpy(&v, &bits, sizeof(v));
    }
    return sign ? -v : v;
}

bool filmLutFromHalf(const uint16_t* half, size_t count, int size, bool log2Values,
                     FilmLut* out) {
    if (half == nullptr || out == nullptr || size < 2 || size > 129) return false;
    const size_t want = static_cast<size_t>(size) * size * size * 3;
    if (count != want) return false;
    out->size = size;
    out->log2Values = log2Values;
    out->values.resize(want);
    for (size_t i = 0; i < want; ++i) out->values[i] = filmHalfToFloat(half[i]);
    return true;
}

float filmShaperEncode(float x) {
    return x <= kLinCut ? x * kM : (std::log2(x + kA) + kB) * kC;
}

float filmShaperDecode(float c) {
    return c <= kLogCut ? c / kM : std::exp2(c / kC - kB) - kA;
}

void filmLutSample(const FilmLut& lut, const float dwgIn[3], float dwgOut[3]) {
    const int n = lut.size;
    const float cr = filmShaperEncode(dwgIn[0]);
    const float cg = filmShaperEncode(dwgIn[1]);
    const float cb = filmShaperEncode(dwgIn[2]);
    const int ri = axisIndex(cr, n), gi = axisIndex(cg, n), bi = axisIndex(cb, n);
    const float fr = axisFrac(cr, ri, n), fg = axisFrac(cg, gi, n), fb = axisFrac(cb, bi, n);
    // The two middle vertices (offsets) and the four weights, by the order
    // of the fractions — FilmLut3D.tetrahedral, case for case.
    int a[3], m[3];
    float w0, w1, w2, w3;
    auto set = [&](int a0, int a1, int a2, int m0, int m1, int m2) {
        a[0] = a0; a[1] = a1; a[2] = a2; m[0] = m0; m[1] = m1; m[2] = m2;
    };
    if (fr >= fg && fg >= fb) { set(1, 0, 0, 1, 1, 0); w0 = 1 - fr; w1 = fr - fg; w2 = fg - fb; w3 = fb; }
    else if (fr >= fb && fb >= fg) { set(1, 0, 0, 1, 0, 1); w0 = 1 - fr; w1 = fr - fb; w2 = fb - fg; w3 = fg; }
    else if (fb >= fr && fr >= fg) { set(0, 0, 1, 1, 0, 1); w0 = 1 - fb; w1 = fb - fr; w2 = fr - fg; w3 = fg; }
    else if (fg >= fr && fr >= fb) { set(0, 1, 0, 1, 1, 0); w0 = 1 - fg; w1 = fg - fr; w2 = fr - fb; w3 = fb; }
    else if (fg >= fb && fb >= fr) { set(0, 1, 0, 0, 1, 1); w0 = 1 - fg; w1 = fg - fb; w2 = fb - fr; w3 = fr; }
    else { set(0, 0, 1, 0, 1, 1); w0 = 1 - fb; w1 = fb - fg; w2 = fg - fr; w3 = fr; }
    const float* v0 = node(lut, ri, gi, bi);
    const float* v1 = node(lut, ri + a[0], gi + a[1], bi + a[2]);
    const float* v2 = node(lut, ri + m[0], gi + m[1], bi + m[2]);
    const float* v3 = node(lut, ri + 1, gi + 1, bi + 1);
    for (int c = 0; c < 3; ++c) {
        const float v = w0 * v0[c] + w1 * v1[c] + w2 * v2[c] + w3 * v3[c];
        dwgOut[c] = lut.log2Values ? std::exp2(v) : v;
    }
}

void filmPixelDwg(const FilmParams& p, const float in[3], float out[3]) {
    if (!p.active()) {
        out[0] = in[0]; out[1] = in[1]; out[2] = in[2];
        return;
    }
    const float gain = std::exp2(p.exposureEv);
    const float exposed[3] = {in[0] * gain, in[1] * gain, in[2] * gain};
    float print[3];
    filmLutSample(*p.lut, exposed, print);
    if (p.strength >= 0.9999f) {
        out[0] = print[0]; out[1] = print[1]; out[2] = print[2];
        return;
    }
    // The strength mix in the working space (DI codes), with the input
    // BEFORE the film's exposure: strength 0 = the untouched input.
    const float s = p.strength;
    for (int c = 0; c < 3; ++c) {
        const float a = filmShaperEncode(in[c]);
        const float b = filmShaperEncode(print[c]);
        out[c] = filmShaperDecode(a + (b - a) * s);
    }
}

// ---- WP 6.4 spatial passes ---------------------------------------------

uint32_t filmGrainHash(uint32_t x) {
    x ^= x >> 16;
    x *= 0x7feb352dU;
    x ^= x >> 15;
    x *= 0x846ca68bU;
    x ^= x >> 16;
    return x;
}

namespace {

inline float grainLattice(uint32_t base, int32_t ix, int32_t iy) {
    const uint32_t h = filmGrainHash(
        base ^ filmGrainHash(static_cast<uint32_t>(ix) * 0x8da6b343U + static_cast<uint32_t>(iy) * 0xd8163841U));
    return static_cast<float>(h >> 8) * (2.0f / 16777216.0f) - 1.0f;
}

// The Gaussian at a pyramid level: half resolution, quarter once the
// sigma is wide enough that the box reduce is far below it.
int pyramidFactor(float sigmaPx) { return sigmaPx >= 6.0f ? 4 : 2; }

struct Level {
    int w = 0, h = 0, f = 1, ch = 1;
    std::vector<float> v;
};

// Box reduce by [f]: each level pixel = the mean of its f x f block (edge
// blocks average the pixels that exist). [value](pixelIndex, out[ch]).
template <class F>
Level reduce(const ImageF& img, int f, int ch, F value) {
    Level l;
    l.f = f;
    l.ch = ch;
    l.w = static_cast<int>((img.w + f - 1) / f);
    l.h = static_cast<int>((img.h + f - 1) / f);
    l.v.assign(static_cast<size_t>(l.w) * l.h * ch, 0.0f);
    const int W = static_cast<int>(img.w), H = static_cast<int>(img.h);
    parallelForRows(static_cast<size_t>(l.h), [&](size_t y0, size_t y1) {
        float tmp[3];
        for (int ly = static_cast<int>(y0); ly < static_cast<int>(y1); ++ly)
            for (int lx = 0; lx < l.w; ++lx) {
                float* o = &l.v[(static_cast<size_t>(ly) * l.w + lx) * ch];
                int n = 0;
                for (int y = ly * f; y < std::min(H, ly * f + f); ++y)
                    for (int x = lx * f; x < std::min(W, lx * f + f); ++x) {
                        value(static_cast<size_t>(y) * W + x, tmp);
                        for (int c = 0; c < ch; ++c) o[c] += tmp[c];
                        ++n;
                    }
                for (int c = 0; c < ch; ++c) o[c] /= static_cast<float>(n);
            }
    });
    return l;
}

// Separable Gaussian (normalized taps, clamp to edge) — FILM_BLUR's twin.
void gaussian(Level& l, float sigma) {
    if (!(sigma > 0.0f)) return;
    const int r = std::max(1, static_cast<int>(std::ceil(3.0f * sigma)));
    std::vector<float> k(static_cast<size_t>(2 * r + 1));
    float sum = 0.0f;
    for (int i = -r; i <= r; ++i) sum += k[i + r] = std::exp(-0.5f * (i * i) / (sigma * sigma));
    for (float& x : k) x /= sum;
    std::vector<float> tmp(l.v.size());
    const int ch = l.ch;
    for (int pass = 0; pass < 2; ++pass) {
        const std::vector<float>& src = pass == 0 ? l.v : tmp;
        std::vector<float>& dst = pass == 0 ? tmp : l.v;
        parallelForRows(static_cast<size_t>(l.h), [&](size_t y0, size_t y1) {
            for (int y = static_cast<int>(y0); y < static_cast<int>(y1); ++y)
                for (int x = 0; x < l.w; ++x) {
                    float acc[3] = {0, 0, 0};
                    for (int i = -r; i <= r; ++i) {
                        const int sx = pass == 0 ? std::min(std::max(x + i, 0), l.w - 1) : x;
                        const int sy = pass == 1 ? std::min(std::max(y + i, 0), l.h - 1) : y;
                        const float* s = &src[(static_cast<size_t>(sy) * l.w + sx) * ch];
                        for (int c = 0; c < ch; ++c) acc[c] += k[i + r] * s[c];
                    }
                    float* d = &dst[(static_cast<size_t>(y) * l.w + x) * ch];
                    for (int c = 0; c < ch; ++c) d[c] = acc[c];
                }
        });
    }
}

// Bilinear level sample at the full-res pixel centre (x, y).
inline void upsample(const Level& l, int x, int y, float* out) {
    const float fx = std::min(std::max((x + 0.5f) / l.f - 0.5f, 0.0f), static_cast<float>(l.w - 1));
    const float fy = std::min(std::max((y + 0.5f) / l.f - 0.5f, 0.0f), static_cast<float>(l.h - 1));
    const int x0 = static_cast<int>(fx), y0 = static_cast<int>(fy);
    const int x1 = std::min(x0 + 1, l.w - 1), y1 = std::min(y0 + 1, l.h - 1);
    const float tx = fx - x0, ty = fy - y0;
    for (int c = 0; c < l.ch; ++c) {
        auto at = [&](int xx, int yy) { return l.v[(static_cast<size_t>(yy) * l.w + xx) * l.ch + c]; };
        const float a = at(x0, y0) + (at(x1, y0) - at(x0, y0)) * tx;
        const float b = at(x0, y1) + (at(x1, y1) - at(x0, y1)) * tx;
        out[c] = a + (b - a) * ty;
    }
}

// Halation tint (DWG): the red layer re-exposed by light reflected off the
// film base, a little orange from the green layer's tail.
constexpr float kHalationTint[3] = {1.0f, 0.3f, 0.05f};

inline float opticsLuma(const float* dwg) { return 0.25f * dwg[0] + 0.6f * dwg[1] + 0.15f * dwg[2]; }

} // namespace

float filmGrainNoise(uint32_t seed, uint32_t frame, uint32_t channel, float gx, float gy) {
    const uint32_t base = filmGrainHash(seed ^ filmGrainHash(frame * 4U + channel));
    const float x0 = std::floor(gx), y0 = std::floor(gy);
    const int32_t ix = static_cast<int32_t>(x0), iy = static_cast<int32_t>(y0);
    float tx = gx - x0, ty = gy - y0;
    tx = tx * tx * (3.0f - 2.0f * tx);
    ty = ty * ty * (3.0f - 2.0f * ty);
    const float v00 = grainLattice(base, ix, iy), v10 = grainLattice(base, ix + 1, iy);
    const float v01 = grainLattice(base, ix, iy + 1), v11 = grainLattice(base, ix + 1, iy + 1);
    const float a = v00 + (v10 - v00) * tx;
    const float b = v01 + (v11 - v01) * tx;
    return a + (b - a) * ty;
}

float filmGrainCellsAcross(const FilmGrain& g) {
    return kFilmFrameWidthMm * 1000.0f / std::max(g.sizeUm, 1.0f);
}

void filmGrainPixel(const FilmSpatial& s, uint32_t x, uint32_t y, uint32_t w, float rgb[3]) {
    const FilmGrain& g = s.grain;
    if (!g.active() || w == 0) return;
    const float cells = filmGrainCellsAcross(g);
    const float gx = (static_cast<float>(x) + 0.5f) / static_cast<float>(w) * cells;
    const float gy = (static_cast<float>(y) + 0.5f) / static_cast<float>(w) * cells;
    const float atten = std::min(1.0f, static_cast<float>(w) / cells);
    const float lum = std::min(std::max((rgb[0] + rgb[1] + rgb[2]) / 3.0f, 0.0f), 1.0f);
    const float e = std::pow(lum, 1.0f / 2.4f);
    const float weight = 0.2f + 3.2f * e * (1.0f - e);
    const float amp = 0.5f * g.amount * atten * weight;
    const float nl = filmGrainNoise(s.seed, s.frameIndex, 0, gx, gy);
    for (uint32_t c = 0; c < 3; ++c) {
        const float n = g.chroma > 0.0f ? nl + (filmGrainNoise(s.seed, s.frameIndex, c + 1, gx, gy) - nl) * g.chroma : nl;
        rgb[c] *= std::exp2(n * amp);
    }
}

void applyFilmOptics(ImageF& img, const FilmSpatial& s, float exposureGain) {
    if (img.rgb.empty() || !s.optics()) return;
    const int W = static_cast<int>(img.w), H = static_cast<int>(img.h);
    const float pxPerMm = static_cast<float>(W) / kFilmFrameWidthMm;
    if (s.diffusion.active()) {
        const float sigma = s.diffusion.radiusMm * pxPerMm;
        Level l = reduce(img, pyramidFactor(sigma), 3, [&](size_t p, float* o) {
            o[0] = img.rgb[p * 3]; o[1] = img.rgb[p * 3 + 1]; o[2] = img.rgb[p * 3 + 2];
        });
        gaussian(l, sigma / l.f);
        const float a = std::min(s.diffusion.amount, 1.0f);
        parallelForRows(img.h, [&](size_t y0, size_t y1) {
            float up[3];
            for (int y = static_cast<int>(y0); y < static_cast<int>(y1); ++y)
                for (int x = 0; x < W; ++x) {
                    float* v = &img.rgb[(static_cast<size_t>(y) * W + x) * 3];
                    upsample(l, x, y, up);
                    for (int c = 0; c < 3; ++c) v[c] += (up[c] - v[c]) * a;
                }
        });
    }
    if (s.halation.active()) {
        const float sigma = s.halation.radiusMm * pxPerMm;
        // Threshold after the film exposure: max(Y*g - t, 0) / g in pre-exposure units.
        const float g = exposureGain > 0.0f ? exposureGain : 1.0f;
        const float thr = s.halation.threshold / g;
        Level l = reduce(img, pyramidFactor(sigma), 1, [&](size_t p, float* o) {
            o[0] = std::max(opticsLuma(&img.rgb[p * 3]) - thr, 0.0f);
        });
        gaussian(l, sigma / l.f);
        const float a = s.halation.amount;
        parallelForRows(img.h, [&](size_t y0, size_t y1) {
            float up;
            for (int y = static_cast<int>(y0); y < static_cast<int>(y1); ++y)
                for (int x = 0; x < W; ++x) {
                    upsample(l, x, y, &up);
                    if (!(up > 0.0f)) continue;
                    float* v = &img.rgb[(static_cast<size_t>(y) * W + x) * 3];
                    for (int c = 0; c < 3; ++c) v[c] += a * kHalationTint[c] * up;
                }
        });
    }
    (void)H;
}

void applyFilmStage(ImageF& img, const FilmParams& p) {
    if (!p.active() || img.rgb.empty()) return;
    const FilmSpatial& s = p.spatial;
    const bool optics = s.optics();
    const bool grain = s.grain.active();
    const size_t w = img.w;
    if (optics) {
        // The optics see the negative's exposure (scene-linear DWG), BEFORE the film table.
        parallelForRows(img.h, [&](size_t y0, size_t y1) {
            for (size_t px = y0 * w; px < y1 * w; ++px) {
                float* rgb = &img.rgb[px * 3];
                float dwg[3];
                linear709ToDwg(rgb, dwg);
                rgb[0] = dwg[0]; rgb[1] = dwg[1]; rgb[2] = dwg[2];
            }
        });
        applyFilmOptics(img, s, std::exp2(p.exposureEv));
    }
    parallelForRows(img.h, [&](size_t y0, size_t y1) {
        for (size_t y = y0; y < y1; ++y)
            for (size_t x = 0; x < w; ++x) {
                float* rgb = &img.rgb[(y * w + x) * 3];
                float dwg[3], film[3];
                if (optics) {
                    dwg[0] = rgb[0]; dwg[1] = rgb[1]; dwg[2] = rgb[2];
                } else {
                    linear709ToDwg(rgb, dwg);
                }
                filmPixelDwg(p, dwg, film);
                dwgToLinear709(film, rgb);
                // Grain in the print (display-referred linear 709), log2 = density domain.
                if (grain) filmGrainPixel(s, static_cast<uint32_t>(x), static_cast<uint32_t>(y),
                                          static_cast<uint32_t>(w), rgb);
            }
    });
}

} // namespace rawedit
