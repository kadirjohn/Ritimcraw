// rawedit::bm — implementation of the out-of-line block-matching pieces
// (tile cost fast path, Gaussian pyramid). See BlockMatch.h.

#include <rawedit/BlockMatch.h>
#include <rawedit/Parallel.h>

#include <algorithm>
#include <cmath>

#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#define RAWEDIT_BM_NEON 1
#endif

namespace rawedit {
namespace bm {

namespace {

// Row cost over n contiguous samples (no clamping).
inline float rowCost(const float* a, const float* b, int n, Metric metric) {
    int x = 0;
    float acc = 0.0f;
#if defined(RAWEDIT_BM_NEON)
    float32x4_t v0 = vdupq_n_f32(0.0f);
    float32x4_t v1 = vdupq_n_f32(0.0f);
    if (metric == Metric::Sad) {
        for (; x + 8 <= n; x += 8) {
            v0 = vaddq_f32(v0, vabdq_f32(vld1q_f32(a + x), vld1q_f32(b + x)));
            v1 = vaddq_f32(v1, vabdq_f32(vld1q_f32(a + x + 4), vld1q_f32(b + x + 4)));
        }
    } else {
        for (; x + 8 <= n; x += 8) {
            const float32x4_t d0 = vsubq_f32(vld1q_f32(a + x), vld1q_f32(b + x));
            const float32x4_t d1 = vsubq_f32(vld1q_f32(a + x + 4), vld1q_f32(b + x + 4));
            v0 = vmlaq_f32(v0, d0, d0);
            v1 = vmlaq_f32(v1, d1, d1);
        }
    }
    acc = vaddvq_f32(vaddq_f32(v0, v1));
#endif
    if (metric == Metric::Sad) {
        for (; x < n; ++x)
            acc += std::fabs(a[x] - b[x]);
    } else {
        for (; x < n; ++x) {
            const float d = a[x] - b[x];
            acc += d * d;
        }
    }
    return acc;
}

} // namespace

float tileCost(const PlaneView& a, const PlaneView& b, uint32_t ax, uint32_t ay,
               int size, int dx, int dy, Metric metric) {
    const int bx0 = static_cast<int>(ax) + dx;
    const int by0 = static_cast<int>(ay) + dy;
    const bool interior = bx0 >= 0 && by0 >= 0
        && bx0 + size <= static_cast<int>(b.w)
        && by0 + size <= static_cast<int>(b.h);
    float acc = 0.0f;
    if (interior) {
        for (int y = 0; y < size; ++y) {
            const float* aRow = &a.v[static_cast<size_t>(ay + y) * a.w + ax];
            const float* bRow = &b.v[static_cast<size_t>(by0 + y) * b.w + bx0];
            acc += rowCost(aRow, bRow, size, metric);
        }
        return acc;
    }
    for (int y = 0; y < size; ++y) {
        const int sy = std::min(std::max(by0 + y, 0), static_cast<int>(b.h) - 1);
        const float* aRow = &a.v[static_cast<size_t>(ay + y) * a.w + ax];
        const float* bRow = &b.v[static_cast<size_t>(sy) * b.w];
        for (int x = 0; x < size; ++x) {
            const int sx = std::min(std::max(bx0 + x, 0), static_cast<int>(b.w) - 1);
            const float d = aRow[x] - bRow[sx];
            acc += metric == Metric::Sad ? std::fabs(d) : d * d;
        }
    }
    return acc;
}

void buildGaussPyramid(const float* base, uint32_t w, uint32_t h, int maxLevels,
                       uint32_t minDim, GaussPyramid& out) {
    out.data.clear();
    out.w.clear();
    out.h.clear();
    if (!base || w == 0 || h == 0 || maxLevels < 1)
        return;
    out.data.emplace_back(base, base + static_cast<size_t>(w) * h);
    out.w.push_back(w);
    out.h.push_back(h);
    std::vector<float> tmp;
    while (static_cast<int>(out.data.size()) < maxLevels) {
        const uint32_t sw = out.w.back(), sh = out.h.back();
        const uint32_t dw = (sw + 1) / 2, dh = (sh + 1) / 2;
        if (dw < minDim || dh < minDim)
            break;
        const std::vector<float>& src = out.data.back();
        // Horizontal pass at the decimated columns only: tmp is sh x dw.
        tmp.assign(static_cast<size_t>(sh) * dw, 0.0f);
        parallelForRows(sh, [&](size_t r0, size_t r1) {
            for (size_t y = r0; y < r1; ++y) {
                const float* s = &src[y * sw];
                float* d = &tmp[y * dw];
                for (uint32_t x = 0; x < dw; ++x) {
                    const int c = static_cast<int>(2 * x);
                    const int xm2 = std::max(c - 2, 0), xm1 = std::max(c - 1, 0);
                    const int xp1 = std::min(c + 1, static_cast<int>(sw) - 1);
                    const int xp2 = std::min(c + 2, static_cast<int>(sw) - 1);
                    d[x] = (s[xm2] + s[xp2] + 4.0f * (s[xm1] + s[xp1]) + 6.0f * s[c])
                         * (1.0f / 16.0f);
                }
            }
        });
        std::vector<float> dst(static_cast<size_t>(dw) * dh, 0.0f);
        parallelForRows(dh, [&](size_t r0, size_t r1) {
            for (size_t y = r0; y < r1; ++y) {
                const int c = static_cast<int>(2 * y);
                const int ym2 = std::max(c - 2, 0), ym1 = std::max(c - 1, 0);
                const int yp1 = std::min(c + 1, static_cast<int>(sh) - 1);
                const int yp2 = std::min(c + 2, static_cast<int>(sh) - 1);
                const float* t0 = &tmp[static_cast<size_t>(ym2) * dw];
                const float* t1 = &tmp[static_cast<size_t>(ym1) * dw];
                const float* t2 = &tmp[static_cast<size_t>(c) * dw];
                const float* t3 = &tmp[static_cast<size_t>(yp1) * dw];
                const float* t4 = &tmp[static_cast<size_t>(yp2) * dw];
                float* d = &dst[y * dw];
                for (uint32_t x = 0; x < dw; ++x)
                    d[x] = (t0[x] + t4[x] + 4.0f * (t1[x] + t3[x]) + 6.0f * t2[x])
                         * (1.0f / 16.0f);
            }
        });
        out.data.push_back(std::move(dst));
        out.w.push_back(dw);
        out.h.push_back(dh);
    }
}

} // namespace bm
} // namespace rawedit
