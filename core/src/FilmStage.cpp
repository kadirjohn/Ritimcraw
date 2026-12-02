// rawedit film per-pixel stage — WP 6.3. See rawedit/FilmStage.h.

#include <rawedit/FilmStage.h>

#include <cmath>
#include <cstring>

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

void applyFilmStage(ImageF& img, const FilmParams& p) {
    if (!p.active() || img.rgb.empty()) return;
    const size_t w = img.w;
    parallelForRows(img.h, [&](size_t y0, size_t y1) {
        for (size_t px = y0 * w; px < y1 * w; ++px) {
            float* rgb = &img.rgb[px * 3];
            float dwg[3], film[3];
            linear709ToDwg(rgb, dwg);
            filmPixelDwg(p, dwg, film);
            dwgToLinear709(film, rgb);
        }
    });
}

} // namespace rawedit
