// rawedit graphics-over — WP 1.5. See rawedit/GraphicsOver.h.

#include <rawedit/GraphicsOver.h>

#include <algorithm>
#include <cmath>
#include <vector>

#include <rawedit/Transfer.h>

namespace rawedit {

const float kGraphicsRec709To2020[9] = {
    0.627403896f, 0.329283039f, 0.043313065f,
    0.069097289f, 0.919540395f, 0.011362316f,
    0.016391439f, 0.088013308f, 0.895595253f,
};

namespace {

float srgbToLinear(float v) {
    return v <= 0.04045f ? v / 12.92f : std::pow((v + 0.055f) / 1.055f, 2.4f);
}

float linearToSrgb(float l) {
    return l <= 0.0031308f ? 12.92f * l : 1.055f * std::pow(l, 1.0f / 2.4f) - 0.055f;
}

// Same curves as ProjectStage.cpp's (anonymous there): HLG OETF and the
// ST 2084 inverse EOTF.
float hlgOetf(float e) {
    if (e <= 1.0f / 12.0f) return std::sqrt(3.0f * e);
    return 0.17883277f * std::log(12.0f * e - 0.28466892f) + 0.55991073f;
}

float pqEncodeNits(float nits) {
    constexpr float kM1 = 2610.0f / 16384.0f, kM2 = 2523.0f / 32.0f;
    constexpr float kC1 = 3424.0f / 4096.0f, kC2 = 2413.0f / 128.0f, kC3 = 2392.0f / 128.0f;
    float y = nits / 10000.0f;
    if (!(y > 0.0f)) y = 0.0f;
    if (y > 1.0f) y = 1.0f;
    const float ym = std::pow(y, kM1);
    return std::pow((kC1 + kC2 * ym) / (1.0f + kC3 * ym), kM2);
}

// Signal 0..1 -> the transfer's linear domain.
float decode(DeliveryTransfer t, float v) {
    switch (t) {
    case DeliveryTransfer::Sdr709Gamma24: return std::pow(v, 2.4f);
    case DeliveryTransfer::SrgbGamma: return srgbToLinear(v);
    case DeliveryTransfer::Pq: return pqDecodeNits(v);
    case DeliveryTransfer::Hlg: return hlgDecodeScene(v);
    }
    return v;
}

// Linear -> signal 0..1 (clamped to the transfer's range first).
float encode(DeliveryTransfer t, float l) {
    if (!(l > 0.0f)) l = 0.0f;
    switch (t) {
    case DeliveryTransfer::Sdr709Gamma24: return std::pow(std::min(l, 1.0f), 1.0f / 2.4f);
    case DeliveryTransfer::SrgbGamma: return linearToSrgb(std::min(l, 1.0f));
    case DeliveryTransfer::Pq: return pqEncodeNits(l);
    case DeliveryTransfer::Hlg: return hlgOetf(std::min(l, 1.0f));
    }
    return l;
}

float whiteOf(DeliveryTransfer t, const GraphicsWhite& gw) {
    switch (t) {
    case DeliveryTransfer::Pq: return pqDecodeNits(gw.pqSignal);
    case DeliveryTransfer::Hlg: return hlgDecodeScene(gw.hlgSignal);
    default: return 1.0f;
    }
}

bool validSprite(const SpriteView& s) {
    return s.rgbaPremul != nullptr && s.w > 0 && s.h > 0 && s.stride >= s.w * 4;
}

bool validPlacement(const SpritePlacement& p) {
    return std::isfinite(p.x) && std::isfinite(p.y) && std::isfinite(p.scale) && std::isfinite(p.alpha) &&
           p.scale > 0.0f && p.alpha > 0.0f;
}

// One sprite texel as linear premultiplied RGBA (sRGB primaries).
struct Texel { float r, g, b, a; };

class SpriteSampler {
public:
    explicit SpriteSampler(const SpriteView& s) : s_(s) {
        for (int i = 0; i < 256; ++i) lut_[i] = srgbToLinear(static_cast<float>(i) / 255.0f);
    }

    Texel texel(int x, int y) const {
        if (x < 0 || y < 0 || x >= s_.w || y >= s_.h) return {0.0f, 0.0f, 0.0f, 0.0f};
        const uint8_t* q = s_.rgbaPremul + static_cast<size_t>(y) * s_.stride + static_cast<size_t>(x) * 4;
        const int a8 = q[3];
        if (a8 == 0) return {0.0f, 0.0f, 0.0f, 0.0f};
        const float a = static_cast<float>(a8) / 255.0f;
        auto lin = [&](int c) {
            const int u = std::min(255, (c * 255 + a8 / 2) / a8); // un-premultiply in code
            return lut_[u] * a;
        };
        return {lin(q[0]), lin(q[1]), lin(q[2]), a};
    }

    // Bilinear at sprite coordinate (u, v) in texel units (texel centres at integers).
    Texel sample(float u, float v) const {
        const float fu = std::floor(u), fv = std::floor(v);
        const int x0 = static_cast<int>(fu), y0 = static_cast<int>(fv);
        const float ax = u - fu, ay = v - fv;
        Texel out{0.0f, 0.0f, 0.0f, 0.0f};
        auto add = [&](int x, int y, float wgt) {
            if (wgt <= 0.0f) return;
            const Texel t = texel(x, y);
            out.r += t.r * wgt;
            out.g += t.g * wgt;
            out.b += t.b * wgt;
            out.a += t.a * wgt;
        };
        add(x0, y0, (1.0f - ax) * (1.0f - ay));
        add(x0 + 1, y0, ax * (1.0f - ay));
        add(x0, y0 + 1, (1.0f - ax) * ay);
        add(x0 + 1, y0 + 1, ax * ay);
        return out;
    }

private:
    const SpriteView& s_;
    float lut_[256];
};

// The destination rectangle that can receive coverage, clipped to the frame.
struct Rect { int x0, y0, x1, y1; };

Rect destRect(int w, int h, const SpriteView& s, const SpritePlacement& p) {
    // Sample u = (px + 0.5 - x) / scale - 0.5 is non-transparent for u in (-1, s.w).
    const float lx = p.x - 0.5f * p.scale - 0.5f;
    const float hx = p.x + (static_cast<float>(s.w) + 0.5f) * p.scale - 0.5f;
    const float ly = p.y - 0.5f * p.scale - 0.5f;
    const float hy = p.y + (static_cast<float>(s.h) + 0.5f) * p.scale - 0.5f;
    auto clampi = [](float v, int lo, int hi) {
        if (v < static_cast<float>(lo)) return lo;
        if (v > static_cast<float>(hi)) return hi;
        return static_cast<int>(v);
    };
    return {clampi(std::floor(lx), 0, w), clampi(std::floor(ly), 0, h),
            clampi(std::ceil(hx) + 1.0f, 0, w), clampi(std::ceil(hy) + 1.0f, 0, h)};
}

// Walks the destination rectangle; [over](px, py, rgbPremulLinear, alpha) is
// called only where the sampled coverage is non-zero.
template <typename Over>
void walk(int w, int h, const SpriteView& s, const SpritePlacement& p, Over over) {
    const SpriteSampler sampler(s);
    const Rect r = destRect(w, h, s, p);
    const float inv = 1.0f / p.scale;
    for (int py = r.y0; py < r.y1; ++py) {
        const float v = (static_cast<float>(py) + 0.5f - p.y) * inv - 0.5f;
        for (int px = r.x0; px < r.x1; ++px) {
            const float u = (static_cast<float>(px) + 0.5f - p.x) * inv - 0.5f;
            Texel t = sampler.sample(u, v);
            if (!(t.a > 0.0f) && !(t.r > 0.0f) && !(t.g > 0.0f) && !(t.b > 0.0f)) continue;
            const float k = p.alpha > 1.0f ? 1.0f : p.alpha;
            float rgb[3] = {t.r * k, t.g * k, t.b * k};
            float a = t.a * k;
            if (a > 1.0f) a = 1.0f;
            over(px, py, rgb, a);
        }
    }
}

} // namespace

void graphicsOver16(uint16_t* rgb, int w, int h, DeliveryTransfer t, const float rgbToOutPrimaries[9],
                    const GraphicsWhite& gw, const SpriteView& s, const SpritePlacement& p) {
    if (rgb == nullptr || w <= 0 || h <= 0 || !validSprite(s) || !validPlacement(p)) return;
    const float white = whiteOf(t, gw);
    const float* m = rgbToOutPrimaries;
    walk(w, h, s, p, [&](int px, int py, const float sp[3], float a) {
        float so[3];
        for (int i = 0; i < 3; ++i) {
            const float v = m == nullptr ? sp[i] : m[i * 3] * sp[0] + m[i * 3 + 1] * sp[1] + m[i * 3 + 2] * sp[2];
            so[i] = v * white;
        }
        uint16_t* d = rgb + (static_cast<size_t>(py) * w + px) * 3;
        for (int i = 0; i < 3; ++i) {
            const float b = decode(t, static_cast<float>(d[i]) / 65535.0f);
            float e = encode(t, so[i] + (1.0f - a) * b);
            if (e > 1.0f) e = 1.0f;
            d[i] = static_cast<uint16_t>(e * 65535.0f + 0.5f);
        }
    });
}

void graphicsOver8(uint8_t* rgb, int w, int h, const SpriteView& s, const SpritePlacement& p, DeliveryTransfer t) {
    if (t != DeliveryTransfer::Sdr709Gamma24 && t != DeliveryTransfer::SrgbGamma) return;
    if (rgb == nullptr || w <= 0 || h <= 0 || !validSprite(s) || !validPlacement(p)) return;
    float bgLut[256];
    for (int i = 0; i < 256; ++i) bgLut[i] = decode(t, static_cast<float>(i) / 255.0f);
    walk(w, h, s, p, [&](int px, int py, const float sp[3], float a) {
        uint8_t* d = rgb + (static_cast<size_t>(py) * w + px) * 3;
        for (int i = 0; i < 3; ++i) {
            float e = encode(t, sp[i] + (1.0f - a) * bgLut[d[i]]);
            if (e > 1.0f) e = 1.0f;
            d[i] = static_cast<uint8_t>(e * 255.0f + 0.5f);
        }
    });
}

// ---- WP 5.2 -----------------------------------------------------------------

void composeGlyphs(const SpriteView& sprite, const int* rects, int count, const float* alpha, const float* dy,
                   int reveal, uint8_t* out) {
    if (!validSprite(sprite) || rects == nullptr || count < 0 || out == nullptr) return;
    const int w = sprite.w, h = sprite.h;
    const int n = reveal < 0 ? count : std::min(count, reveal);
    for (int g = 0; g < n; ++g) {
        const float a = alpha == nullptr ? 1.0f : alpha[g];
        if (!(a > 0.0f)) continue; // also NaN
        const float ga = std::min(a, 1.0f);
        const float d = dy == nullptr ? 0.0f : dy[g];
        if (!std::isfinite(d)) continue;
        const int x0 = std::max(0, rects[4 * g]), y0 = std::max(0, rects[4 * g + 1]);
        const int x1 = std::min(w, rects[4 * g + 2]), y1 = std::min(h, rects[4 * g + 3]);
        if (x0 >= x1 || y0 >= y1) continue;
        const int oy0 = std::max(0, static_cast<int>(std::floor(static_cast<float>(y0) + d)));
        const int oy1 = std::min(h, static_cast<int>(std::ceil(static_cast<float>(y1) + d)));
        for (int oy = oy0; oy < oy1; ++oy) {
            const float fy = static_cast<float>(oy) - d;
            const int r0 = static_cast<int>(std::floor(fy));
            const float t = fy - static_cast<float>(r0);
            const uint8_t* row0 = (r0 >= y0 && r0 < y1) ? sprite.rgbaPremul + static_cast<size_t>(r0) * sprite.stride : nullptr;
            const int r1 = r0 + 1;
            const uint8_t* row1 =
                (t > 0.0f && r1 >= y0 && r1 < y1) ? sprite.rgbaPremul + static_cast<size_t>(r1) * sprite.stride : nullptr;
            if (row0 == nullptr && row1 == nullptr) continue;
            uint8_t* o = out + static_cast<size_t>(oy) * w * 4;
            for (int x = x0; x < x1; ++x) {
                float sp[4];
                for (int c = 0; c < 4; ++c) {
                    const float v0 = row0 == nullptr ? 0.0f : static_cast<float>(row0[x * 4 + c]);
                    const float v1 = row1 == nullptr ? 0.0f : static_cast<float>(row1[x * 4 + c]);
                    sp[c] = ((1.0f - t) * v0 + t * v1) * ga;
                }
                if (sp[3] <= 0.0f && sp[0] <= 0.0f && sp[1] <= 0.0f && sp[2] <= 0.0f) continue;
                const float keep = 1.0f - sp[3] / 255.0f;
                uint8_t* px = o + x * 4;
                for (int c = 0; c < 4; ++c) {
                    float v = sp[c] + keep * static_cast<float>(px[c]);
                    v = std::min(255.0f, std::max(0.0f, v));
                    px[c] = static_cast<uint8_t>(v + 0.5f);
                }
            }
        }
    }
}

namespace {

// One box pass over [n] RGBA pixels: dst[i] = mean of src[i - r .. i + r]
// (zero outside). src != dst.
void boxPass(const uint8_t* src, uint8_t* dst, int n, int r) {
    const int d = 2 * r + 1;
    int sum[4] = {0, 0, 0, 0};
    for (int k = 0; k <= std::min(r, n - 1); ++k) {
        for (int c = 0; c < 4; ++c) sum[c] += src[k * 4 + c];
    }
    for (int i = 0; i < n; ++i) {
        for (int c = 0; c < 4; ++c) dst[i * 4 + c] = static_cast<uint8_t>((sum[c] + d / 2) / d);
        const int add = i + r + 1;
        if (add < n) {
            for (int c = 0; c < 4; ++c) sum[c] += src[add * 4 + c];
        }
        const int rem = i - r;
        if (rem >= 0) {
            for (int c = 0; c < 4; ++c) sum[c] -= src[rem * 4 + c];
        }
    }
}

// Three box passes over one line held in [a] (result back in [a]).
void box3(std::vector<uint8_t>& a, std::vector<uint8_t>& b, int n, int r) {
    boxPass(a.data(), b.data(), n, r);
    boxPass(b.data(), a.data(), n, r);
    boxPass(a.data(), b.data(), n, r);
    std::copy(b.begin(), b.begin() + static_cast<size_t>(n) * 4, a.begin());
}

} // namespace

void boxBlur3(uint8_t* rgba, int w, int h, float radius) {
    if (rgba == nullptr || w <= 0 || h <= 0 || !std::isfinite(radius)) return;
    const int r = static_cast<int>(std::lround(std::min(radius, 4096.0f)));
    if (r <= 0) return;
    const size_t line = static_cast<size_t>(std::max(w, h)) * 4;
    std::vector<uint8_t> a(line), b(line);
    for (int y = 0; y < h; ++y) {
        uint8_t* row = rgba + static_cast<size_t>(y) * w * 4;
        std::copy(row, row + static_cast<size_t>(w) * 4, a.begin());
        box3(a, b, w, r);
        std::copy(a.begin(), a.begin() + static_cast<size_t>(w) * 4, row);
    }
    for (int x = 0; x < w; ++x) {
        for (int y = 0; y < h; ++y) {
            const uint8_t* p = rgba + (static_cast<size_t>(y) * w + x) * 4;
            std::copy(p, p + 4, a.begin() + static_cast<size_t>(y) * 4);
        }
        box3(a, b, h, r);
        for (int y = 0; y < h; ++y) {
            uint8_t* p = rgba + (static_cast<size_t>(y) * w + x) * 4;
            std::copy(a.begin() + static_cast<size_t>(y) * 4, a.begin() + static_cast<size_t>(y) * 4 + 4, p);
        }
    }
}

} // namespace rawedit
