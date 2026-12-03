// rawedit RGB -> 10-bit 4:2:2 / 4:4:4 Y'CbCr (WP 8.2). See Yuv422.h for the
// contract. Builds with -ffp-contract=off (core/CMakeLists.txt,
// tools/build-desktop.sh): the NEON and scalar paths run the same float
// multiplies and adds in the same order, so they produce the same samples.

#include <rawedit/Yuv422.h>

#include <rawedit/Parallel.h>

#include <cmath>
#include <vector>

#if defined(__ARM_NEON) && defined(__aarch64__)
#define RAWEDIT_YUV422_NEON 1
#include <arm_neon.h>
#else
#define RAWEDIT_YUV422_NEON 0
#endif

namespace rawedit {
namespace {

// Code-scale coefficients: value = c0*R + c1*G + c2*B (+ offset) on the RAW
// input codes, so one multiply per channel carries the 1/255 or 1/65535 scale.
struct Coeffs {
    float y[3];
    float cb[3];
    float cr[3];
};

Coeffs coeffsFor(Yuv422Matrix m, float maxCode) {
    const double kr = m == Yuv422Matrix::Bt709 ? 0.2126 : 0.2627;
    const double kb = m == Yuv422Matrix::Bt709 ? 0.0722 : 0.0593;
    const double kg = 1.0 - kr - kb;
    const double inv = 1.0 / maxCode;
    const double sb = 896.0 / (2.0 * (1.0 - kb));
    const double sr = 896.0 / (2.0 * (1.0 - kr));
    Coeffs c{};
    c.y[0] = static_cast<float>(876.0 * kr * inv);
    c.y[1] = static_cast<float>(876.0 * kg * inv);
    c.y[2] = static_cast<float>(876.0 * kb * inv);
    c.cb[0] = static_cast<float>(-kr * sb * inv);
    c.cb[1] = static_cast<float>(-kg * sb * inv);
    c.cb[2] = static_cast<float>((1.0 - kb) * sb * inv);
    c.cr[0] = static_cast<float>((1.0 - kr) * sr * inv);
    c.cr[1] = static_cast<float>(-kg * sr * inv);
    c.cr[2] = static_cast<float>(-kb * sr * inv);
    return c;
}

constexpr float kYOffset = 64.0f;
constexpr float kCOffset = 512.0f;

inline uint16_t quant(float v, int lo, int hi) {
    const long i = std::lrint(v);  // nearest-even (default rounding mode) == vcvtnq_s32_f32
    return static_cast<uint16_t>(i < lo ? lo : (i > hi ? hi : i));
}

inline float dot3(const float* k, float r, float g, float b) {
    float v = k[0] * r;
    v = v + k[1] * g;
    v = v + k[2] * b;
    return v;
}

// One row: luma quantized into yRow, the centred per-pixel chroma (no offset) into cbF/crF.
template <class T>
void rowScalar(const T* rgb, int x0, int w, const Coeffs& c, uint16_t* yRow, float* cbF, float* crF) {
    for (int x = x0; x < w; ++x) {
        const float r = static_cast<float>(rgb[x * 3]);
        const float g = static_cast<float>(rgb[x * 3 + 1]);
        const float b = static_cast<float>(rgb[x * 3 + 2]);
        yRow[x] = quant(dot3(c.y, r, g, b) + kYOffset, 64, 940);
        cbF[x] = dot3(c.cb, r, g, b);
        crF[x] = dot3(c.cr, r, g, b);
    }
}

#if RAWEDIT_YUV422_NEON
inline float32x4_t dot3v(const float* k, float32x4_t r, float32x4_t g, float32x4_t b) {
    float32x4_t v = vmulq_n_f32(r, k[0]);
    v = vaddq_f32(v, vmulq_n_f32(g, k[1]));
    v = vaddq_f32(v, vmulq_n_f32(b, k[2]));
    return v;
}

inline uint16x4_t quantY(float32x4_t v) {
    int32x4_t i = vcvtnq_s32_f32(vaddq_f32(v, vdupq_n_f32(kYOffset)));
    i = vmaxq_s32(vminq_s32(i, vdupq_n_s32(940)), vdupq_n_s32(64));
    return vmovn_u32(vreinterpretq_u32_s32(i));
}

inline void pixels4(float32x4_t r, float32x4_t g, float32x4_t b, const Coeffs& c,
                    uint16_t* y, float* cb, float* cr) {
    vst1_u16(y, quantY(dot3v(c.y, r, g, b)));
    vst1q_f32(cb, dot3v(c.cb, r, g, b));
    vst1q_f32(cr, dot3v(c.cr, r, g, b));
}

// Returns the first column the scalar tail must still do.
int rowNeon(const uint8_t* rgb, int w, const Coeffs& c, uint16_t* yRow, float* cbF, float* crF) {
    int x = 0;
    for (; x + 8 <= w; x += 8) {
        const uint8x8x3_t px = vld3_u8(rgb + x * 3);
        const uint16x8_t r16 = vmovl_u8(px.val[0]);
        const uint16x8_t g16 = vmovl_u8(px.val[1]);
        const uint16x8_t b16 = vmovl_u8(px.val[2]);
        for (int half = 0; half < 2; ++half) {
            const uint16x4_t r4 = half == 0 ? vget_low_u16(r16) : vget_high_u16(r16);
            const uint16x4_t g4 = half == 0 ? vget_low_u16(g16) : vget_high_u16(g16);
            const uint16x4_t b4 = half == 0 ? vget_low_u16(b16) : vget_high_u16(b16);
            const int o = x + half * 4;
            pixels4(vcvtq_f32_u32(vmovl_u16(r4)), vcvtq_f32_u32(vmovl_u16(g4)), vcvtq_f32_u32(vmovl_u16(b4)), c,
                    yRow + o, cbF + o, crF + o);
        }
    }
    return x;
}

int rowNeon(const uint16_t* rgb, int w, const Coeffs& c, uint16_t* yRow, float* cbF, float* crF) {
    int x = 0;
    for (; x + 8 <= w; x += 8) {
        const uint16x8x3_t px = vld3q_u16(rgb + x * 3);
        for (int half = 0; half < 2; ++half) {
            const uint16x4_t r4 = half == 0 ? vget_low_u16(px.val[0]) : vget_high_u16(px.val[0]);
            const uint16x4_t g4 = half == 0 ? vget_low_u16(px.val[1]) : vget_high_u16(px.val[1]);
            const uint16x4_t b4 = half == 0 ? vget_low_u16(px.val[2]) : vget_high_u16(px.val[2]);
            const int o = x + half * 4;
            pixels4(vcvtq_f32_u32(vmovl_u16(r4)), vcvtq_f32_u32(vmovl_u16(g4)), vcvtq_f32_u32(vmovl_u16(b4)), c,
                    yRow + o, cbF + o, crF + o);
        }
    }
    return x;
}
#endif

template <class T>
void row(const T* rgb, int w, const Coeffs& c, uint16_t* yRow, float* cbF, float* crF) {
#if RAWEDIT_YUV422_NEON
    const int x0 = rowNeon(rgb, w, c, yRow, cbF, crF);
#else
    const int x0 = 0;
#endif
    rowScalar(rgb, x0, w, c, yRow, cbF, crF);
}

// [1, 2, 1] / 4 on the even columns, edges clamped (left co-sited 4:2:2).
inline float filter121(const float* f, int x, int w) {
    const float l = f[x > 0 ? x - 1 : 0];
    const float m = f[x];
    const float r = f[x + 1 < w ? x + 1 : w - 1];
    return ((l + m) + (m + r)) * 0.25f;
}

bool planesOk(const Yuv422Planes& o, int w, int cw) {
    return o.y != nullptr && o.cb != nullptr && o.cr != nullptr && o.yStride >= w && o.cbStride >= cw &&
           o.crStride >= cw;
}

template <class T>
bool convert(const T* rgb, int w, int h, Yuv422Matrix m, bool is444, const Yuv422Planes& out, float maxCode) {
    if (rgb == nullptr || w <= 0 || h <= 0) return false;
    const int cw = is444 ? w : yuv422ChromaWidth(w);
    if (!planesOk(out, w, cw)) return false;
    const Coeffs c = coeffsFor(m, maxCode);
    parallelForRows(static_cast<size_t>(h), [&](size_t y0, size_t y1) {
        std::vector<float> cbF(static_cast<size_t>(w));
        std::vector<float> crF(static_cast<size_t>(w));
        for (size_t yy = y0; yy < y1; ++yy) {
            const T* src = rgb + yy * static_cast<size_t>(w) * 3;
            uint16_t* yRow = out.y + yy * static_cast<size_t>(out.yStride);
            uint16_t* cbRow = out.cb + yy * static_cast<size_t>(out.cbStride);
            uint16_t* crRow = out.cr + yy * static_cast<size_t>(out.crStride);
            row(src, w, c, yRow, cbF.data(), crF.data());
            if (is444) {
                for (int x = 0; x < w; ++x) {
                    cbRow[x] = quant(cbF[x] + kCOffset, 64, 960);
                    crRow[x] = quant(crF[x] + kCOffset, 64, 960);
                }
            } else {
                for (int cx = 0; cx < cw; ++cx) {
                    const int x = cx * 2;
                    cbRow[cx] = quant(filter121(cbF.data(), x, w) + kCOffset, 64, 960);
                    crRow[cx] = quant(filter121(crF.data(), x, w) + kCOffset, 64, 960);
                }
            }
        }
    });
    return true;
}

}  // namespace

bool rgb16ToYuv422p10(const uint16_t* rgb, int w, int h, Yuv422Matrix m, Yuv422Range,
                      const Yuv422Planes& out) {
    return convert(rgb, w, h, m, false, out, 65535.0f);
}

bool rgb8ToYuv422p10(const uint8_t* rgb, int w, int h, Yuv422Matrix m, Yuv422Range,
                     const Yuv422Planes& out) {
    return convert(rgb, w, h, m, false, out, 255.0f);
}

bool rgb16ToYuv444p10(const uint16_t* rgb, int w, int h, Yuv422Matrix m, Yuv422Range,
                      const Yuv422Planes& out) {
    return convert(rgb, w, h, m, true, out, 65535.0f);
}

bool rgb8ToYuv444p10(const uint8_t* rgb, int w, int h, Yuv422Matrix m, Yuv422Range,
                     const Yuv422Planes& out) {
    return convert(rgb, w, h, m, true, out, 255.0f);
}

namespace {
// Chroma row y / 2 for every luma row; 4:4:4 also repeats each chroma column (x / 2).
template <class T, int Shift>
bool from420(const T* yIn, const T* uIn, const T* vIn, int w, int h, bool is444, const Yuv422Planes& out) {
    const int cw420 = yuv422ChromaWidth(w);
    const int cwOut = is444 ? w : cw420;
    if (yIn == nullptr || w <= 0 || h <= 0 || !planesOk(out, w, cwOut)) return false;
    for (int y = 0; y < h; ++y) {
        const T* ys = yIn + static_cast<size_t>(y) * w;
        uint16_t* yd = out.y + static_cast<size_t>(y) * out.yStride;
        for (int x = 0; x < w; ++x) yd[x] = static_cast<uint16_t>(ys[x] << Shift);
        const T* us = uIn + static_cast<size_t>(y / 2) * cw420;
        const T* vs = vIn + static_cast<size_t>(y / 2) * cw420;
        uint16_t* ud = out.cb + static_cast<size_t>(y) * out.cbStride;
        uint16_t* vd = out.cr + static_cast<size_t>(y) * out.crStride;
        for (int x = 0; x < cwOut; ++x) {
            const int sx = is444 ? x / 2 : x;
            ud[x] = static_cast<uint16_t>(us[sx] << Shift);
            vd[x] = static_cast<uint16_t>(vs[sx] << Shift);
        }
    }
    return true;
}
}  // namespace

bool i420ToYuv422p10(const uint8_t* i420, int w, int h, const Yuv422Planes& out, bool is444) {
    if (i420 == nullptr || w <= 0 || h <= 0) return false;
    const size_t cw = static_cast<size_t>(yuv422ChromaWidth(w));
    const size_t ch = static_cast<size_t>((h + 1) / 2);
    const uint8_t* u = i420 + static_cast<size_t>(w) * h;
    return from420<uint8_t, 2>(i420, u, u + cw * ch, w, h, is444, out);
}

bool yuv420p10ToYuv422p10(const uint16_t* yuv, int w, int h, const Yuv422Planes& out, bool is444) {
    if (yuv == nullptr || w <= 0 || h <= 0) return false;
    const size_t cw = static_cast<size_t>(yuv422ChromaWidth(w));
    const size_t ch = static_cast<size_t>((h + 1) / 2);
    const uint16_t* u = yuv + static_cast<size_t>(w) * h;
    return from420<uint16_t, 0>(yuv, u, u + cw * ch, w, h, is444, out);
}

bool yuv422p10ToP210(const Yuv422Planes& in, int w, int h, const P210Plane& y, const P210Plane& cb,
                     const P210Plane& cr) {
    const int cw = yuv422ChromaWidth(w);
    if (w <= 0 || h <= 0 || !planesOk(in, w, cw)) return false;
    auto ok = [](const P210Plane& p, int pw) {
        return p.base != nullptr && p.pixelStride >= 2 &&
               static_cast<long long>(p.rowStride) >= static_cast<long long>(pw - 1) * p.pixelStride + 2;
    };
    if (!ok(y, w) || !ok(cb, cw) || !ok(cr, cw)) return false;
    // Little-endian bytes written explicitly: the layout never depends on the host.
    auto packRow = [](const uint16_t* src, int n, uint8_t* dst, int pixelStride) {
        for (int x = 0; x < n; ++x) {
            const uint16_t v = p210Word(src[x]);
            dst[0] = static_cast<uint8_t>(v & 0xFF);
            dst[1] = static_cast<uint8_t>(v >> 8);
            dst += pixelStride;
        }
    };
    parallelForRows(static_cast<size_t>(h), [&](size_t r0, size_t r1) {
        for (size_t r = r0; r < r1; ++r) {
            packRow(in.y + r * in.yStride, w, y.base + r * y.rowStride,
                    y.pixelStride);
            packRow(in.cb + r * in.cbStride, cw, cb.base + r * cb.rowStride,
                    cb.pixelStride);
            packRow(in.cr + r * in.crStride, cw, cr.base + r * cr.rowStride,
                    cr.pixelStride);
        }
    });
    return true;
}

}  // namespace rawedit
