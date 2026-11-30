// test_preview_dims — the GPU preview develops at EXACTLY the CPU preview's
// tier size (GPU preview blit fix, 2026-11-30).
//
// Owner report: GPU backend preview pixelated next to the CPU backend. One
// suspicion was a lower GPU render tier. This pins the opposite: for the
// same request maxDim, gles::gpuPreviewDevelopDims (the dims the GPU seam
// uploads and the session develops, app/src/main/cpp/gles/PreviewDims.h)
// equals the dims of a REAL rawedit::developThumbnail run at the stride the
// CPU preview (jni_bridge developToArgb -> strideFor) picks, for the tiers
// the editor requests (480 scrub, 720 playback, 1280 paused/settle, 0 =
// SOURCE follow-up) and representative sensor sizes. The view size never
// enters either path (both develop by tier; the window pass / Compose Image
// scale the developed frame to the view afterwards), so no view size is a
// parameter here; the display filter is pinned by window_filter_gpu.cpp.
#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include "doctest.h"

#include "PreviewDims.h"

#include <rawedit/Develop.h>
#include <rawedit/Source.h>
#include <rawedit/Thumbnail.h>

#include <algorithm>
#include <cstdint>
#include <vector>

namespace {

rawedit::RawMeta flatMeta() {
    rawedit::RawMeta m;
    for (int i = 0; i < 4; ++i) m.black[i] = 64;
    m.white = 1023;
    return m;
}

// A CFA with some structure (the dims are what matters; content keeps the
// develop off any degenerate path).
std::vector<uint16_t> cfa(uint32_t w, uint32_t h) {
    std::vector<uint16_t> v(size_t(w) * h);
    for (uint32_t y = 0; y < h; ++y)
        for (uint32_t x = 0; x < w; ++x) v[size_t(y) * w + x] = uint16_t(64 + ((x * 7 + y * 3) % 900));
    return v;
}

struct Src { uint32_t w, h; };

}  // namespace

TEST_CASE("GPU preview develop dims == the CPU preview's developThumbnail dims, every tier") {
    // 1080p, MotionCam 4:3 binned, 16:9 4K, 12MP 4:3, an odd-cell width.
    const Src sources[] = {{1920, 1080}, {2028, 1520}, {3840, 2160}, {4032, 3024}, {1934, 1086}};
    const int tiers[] = {480, 720, 1280, 0};
    const rawedit::RawMeta meta = flatMeta();
    for (const Src& s : sources) {
        const std::vector<uint16_t> c = cfa(s.w, s.h);
        rawedit::FrameInfo info;
        info.width = s.w;
        info.height = s.h;
        for (int maxDim : tiers) {
            // The full-res develop of the large frames is slow on the CPU;
            // SOURCE is exercised on the 1080p-class sources only.
            if (maxDim == 0 && s.w * s.h > 2200u * 1600u) continue;
            const gles::PreviewDevelopDims gpu = gles::gpuPreviewDevelopDims(s.w, s.h, maxDim);
            const int cpuStride = gles::previewStrideFor(s.w, s.h, maxDim);
            const rawedit::Grade neutral;
            const rawedit::ImageF img = rawedit::developThumbnail(c.data(), info, meta, neutral, cpuStride);
            CAPTURE(s.w);
            CAPTURE(s.h);
            CAPTURE(maxDim);
            CHECK(gpu.stride == cpuStride);
            CHECK(img.w == gpu.width);
            CHECK(img.h == gpu.height);
            if (maxDim > 0) CHECK(std::max(gpu.width, gpu.height) <= uint32_t(maxDim));
            MESSAGE(s.w << "x" << s.h << " maxDim " << maxDim << " -> stride " << gpu.stride << " develop "
                        << gpu.width << "x" << gpu.height);
        }
    }
}

TEST_CASE("the paused tier on a 1080p source is 960x540 on BOTH backends (the owner's case)") {
    // The paused/settle request (PreviewTiers.PAUSED_MAX_DIM = 1280) on a
    // 1920x1080 frame bins by 2: a 960x540 develop that a ~1432x802 preview
    // box magnifies 1.49x. NEAREST at that ratio doubles every other texel
    // (the stair steps); the CPU Image draws the SAME 960x540 bilinearly.
    const gles::PreviewDevelopDims d = gles::gpuPreviewDevelopDims(1920, 1080, 1280);
    CHECK(d.stride == 2);
    CHECK(d.width == 960);
    CHECK(d.height == 540);
    // The SOURCE follow-up is the recorded size, untouched.
    const gles::PreviewDevelopDims full = gles::gpuPreviewDevelopDims(1920, 1080, 0);
    CHECK(full.stride == 1);
    CHECK(full.width == 1920);
    CHECK(full.height == 1080);
}

TEST_CASE("previewStrideFor is the smallest stride that fits") {
    for (uint32_t w : {1920u, 2028u, 3840u, 4032u}) {
        const uint32_t h = w * 9 / 16;
        for (int maxDim : {480, 720, 1280}) {
            const int n = gles::previewStrideFor(w, h, maxDim);
            CHECK(std::max(rawedit::thumbnailWidth(w, n), rawedit::thumbnailHeight(h, n)) <= uint32_t(maxDim));
            if (n > 1)
                CHECK(std::max(rawedit::thumbnailWidth(w, n - 1), rawedit::thumbnailHeight(h, n - 1)) >
                      uint32_t(maxDim));
        }
    }
    CHECK(gles::previewStrideFor(1920, 1080, 0) == 1);
    CHECK(gles::previewStrideFor(1000, 600, 1280) == 1);
}
