// ML denoise tiling, blend and domain transform (WP 11.1). See MlTiling.h.

#include "rawedit/MlTiling.h"

#include <algorithm>
#include <cmath>
#include <cstring>

#include "rawedit/Parallel.h"

namespace rawedit {

namespace {

constexpr float kPi = 3.14159265358979323846f;

// Rising raised-cosine taper for the d-th pixel (0-based) of an n-pixel ramp;
// strictly positive, so every covered position keeps a non-zero weight sum.
float taper(int d, int n) {
    return 0.5f - 0.5f * std::cos(kPi * (static_cast<float>(d) + 0.5f) / static_cast<float>(n));
}

} // namespace

std::vector<int> mlTileOrigins(int n, int tile, int overlap) {
    if (n <= 0 || tile <= 0) return {};
    if (n <= tile) return {0};
    overlap = std::clamp(overlap, 0, tile / 2);
    const int step = tile - overlap;
    const int count = 1 + (n - tile + step - 1) / step;   // fewest tiles with overlap >= overlap
    const int span = n - tile;
    std::vector<int> origins(count);
    for (int i = 0; i < count; ++i) {
        origins[i] = static_cast<int>((static_cast<long long>(i) * span + (count - 1) / 2) / (count - 1));
    }
    return origins;
}

std::vector<std::vector<float>> mlTileWeights(const std::vector<int>& origins, int n, int tile,
                                              int overlap) {
    overlap = std::clamp(overlap, 0, tile / 2);
    const size_t count = origins.size();
    std::vector<std::vector<float>> w(count, std::vector<float>(static_cast<size_t>(tile), 0.0f));
    std::vector<float> sum(static_cast<size_t>(std::max(n, 0)), 0.0f);
    for (size_t i = 0; i < count; ++i) {
        const int o = origins[i];
        const bool leftNeighbour = i > 0;
        const bool rightNeighbour = i + 1 < count;
        for (int p = 0; p < tile && o + p < n; ++p) {
            float v = 1.0f;
            if (leftNeighbour && overlap > 0 && p < overlap) v *= taper(p, overlap);
            const int q = tile - 1 - p;
            if (rightNeighbour && overlap > 0 && q < overlap) v *= taper(q, overlap);
            w[i][static_cast<size_t>(p)] = v;
            sum[static_cast<size_t>(o + p)] += v;
        }
    }
    for (size_t i = 0; i < count; ++i) {
        const int o = origins[i];
        for (int p = 0; p < tile && o + p < n; ++p) {
            w[i][static_cast<size_t>(p)] /= sum[static_cast<size_t>(o + p)];
        }
    }
    return w;
}

float mlSrgbEncode(float v) {
    if (v <= 0.0031308f) return 12.92f * v;
    return 1.055f * std::pow(v, 1.0f / 2.4f) - 0.055f;
}

float mlSrgbDecode(float v) {
    if (v < 0.0f) return -mlSrgbDecode(-v);
    if (v <= 0.04045f) return v / 12.92f;
    return std::pow((v + 0.055f) / 1.055f, 2.4f);
}

float mlHandBack(float m) {
    if (!(m > 0.9f)) return 1.0f;   // also NaN -> treated as in range
    if (m >= 1.0f) return 0.0f;
    return 0.5f + 0.5f * std::cos(kPi * (m - 0.9f) / 0.1f);
}

Result<void> mlDenoiseTiled(const float* rgbLinear, int w, int h, float strength,
                            const MlTileSpec& spec, const MlTileModelFn& model, float* out,
                            const MlProgressFn& progress) {
    if (!rgbLinear || !out || w <= 0 || h <= 0) {
        return Result<void>::fail(ErrorCode::BadHeader, "ml denoise: empty image");
    }
    if (rgbLinear == out) {
        return Result<void>::fail(ErrorCode::Unsupported, "ml denoise: out aliases the input");
    }
    if (spec.tileW <= 0 || spec.tileH <= 0 || !model) {
        return Result<void>::fail(ErrorCode::Unsupported, "ml denoise: no model or bad tile size");
    }
    const size_t pixels = static_cast<size_t>(w) * static_cast<size_t>(h);
    const float s = std::isfinite(strength) ? std::clamp(strength, 0.0f, 1.0f) : 0.0f;
    if (s == 0.0f) {
        std::memcpy(out, rgbLinear, pixels * 3 * sizeof(float));
        if (progress) progress(1.0f);
        return Result<void>::ok();
    }

    const int tw = spec.tileW, th = spec.tileH;
    const std::vector<int> ox = mlTileOrigins(w, tw, spec.overlap);
    const std::vector<int> oy = mlTileOrigins(h, th, spec.overlap);
    const auto wx = mlTileWeights(ox, w, tw, spec.overlap);
    const auto wy = mlTileWeights(oy, h, th, spec.overlap);

    // out accumulates the blended residual r = model(x') - x' first.
    std::fill(out, out + pixels * 3, 0.0f);
    const size_t tileFloats = static_cast<size_t>(tw) * static_cast<size_t>(th) * 3;
    std::vector<float> tin(tileFloats), tout(tileFloats);
    const size_t total = ox.size() * oy.size();
    size_t done = 0;
    for (size_t j = 0; j < oy.size(); ++j) {
        for (size_t i = 0; i < ox.size(); ++i) {
            const int x0 = ox[i], y0 = oy[j];
            for (int yy = 0; yy < th; ++yy) {
                const int sy = std::min(y0 + yy, h - 1);
                for (int xx = 0; xx < tw; ++xx) {
                    const int sx = std::min(x0 + xx, w - 1);
                    const float* src = rgbLinear + (static_cast<size_t>(sy) * w + sx) * 3;
                    float* dst = tin.data() + (static_cast<size_t>(yy) * tw + xx) * 3;
                    for (int c = 0; c < 3; ++c) {
                        const float v = src[c];
                        dst[c] = mlSrgbEncode(v > 0.0f ? std::min(v, 1.0f) : 0.0f);   // NaN -> 0
                    }
                }
            }
            if (!model(tin.data(), tout.data(), tw, th)) {
                return Result<void>::fail(ErrorCode::IoError, "ml denoise: model inference failed");
            }
            for (int yy = 0; yy < th && y0 + yy < h; ++yy) {
                const float wyv = wy[j][static_cast<size_t>(yy)];
                for (int xx = 0; xx < tw && x0 + xx < w; ++xx) {
                    const float wgt = wyv * wx[i][static_cast<size_t>(xx)];
                    const size_t t = (static_cast<size_t>(yy) * tw + xx) * 3;
                    float* acc = out + (static_cast<size_t>(y0 + yy) * w + (x0 + xx)) * 3;
                    for (int c = 0; c < 3; ++c) {
                        const float r = tout[t + c] - tin[t + c];
                        if (std::isfinite(r)) acc[c] += wgt * r;
                    }
                }
            }
            ++done;
            if (progress && !progress(static_cast<float>(done) / static_cast<float>(total))) {
                return Result<void>::fail(ErrorCode::Unsupported, kMlCancelled);
            }
        }
    }

    // Domain transform + hand-back, in place over the residual.
    parallelForRows(static_cast<size_t>(h), [&](size_t rowBegin, size_t rowEnd) {
        for (size_t y = rowBegin; y < rowEnd; ++y) {
            for (size_t x = 0; x < static_cast<size_t>(w); ++x) {
                const size_t k = (y * static_cast<size_t>(w) + x) * 3;
                const float* lin = rgbLinear + k;
                float* o = out + k;
                const float a = mlHandBack(std::max(lin[0], std::max(lin[1], lin[2])));
                for (int c = 0; c < 3; ++c) {
                    const float r = o[c];
                    if (a == 0.0f || r == 0.0f) {
                        o[c] = lin[c];
                        continue;
                    }
                    const float xe = mlSrgbEncode(lin[c] > 0.0f ? std::min(lin[c], 1.0f) : 0.0f);
                    const float d = mlSrgbDecode(xe + s * r) - mlSrgbDecode(xe);
                    o[c] = lin[c] + a * d;
                }
            }
        }
    });
    return Result<void>::ok();
}

} // namespace rawedit
