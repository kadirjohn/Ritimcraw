// PreviewDims.h — the preview tier's develop dimensions, single-sourced for
// the CPU and the GPU preview (GPU preview blit fix, 2026-11-30).
//
// Owner report: the GPU editor preview looked pixelated next to the CPU one.
// The suspicion was a lower GPU render tier. It is not: both backends take
// the SAME request maxDim, pick the SAME CFA stride and develop the SAME
// reduced mosaic size. This header holds that rule once, so it cannot drift:
//   - previewStrideFor: the smallest stride N whose binned thumbnail fits
//     maxDim on its long edge (moved verbatim from jni_bridge.cpp strideFor);
//   - gpuPreviewDevelopDims: the dims the GPU preview seam uploads and the
//     session develops (nativePreviewSessionRenderFrameParcel) and the dims
//     the warp resolvers build H for.
// The CPU preview's dims are rawedit::developThumbnail's output at the same
// stride; core/tests/test_preview_dims.cpp pins the two equal on real
// developThumbnail runs.
//
// Header-only, no GL and no JNI: the desktop build compiles it into that test.
#pragma once

#include <rawedit/Thumbnail.h>

#include <algorithm>
#include <cstdint>

namespace gles {

// Smallest strideEvery N (>= 1) whose thumbnail fits inside maxDim on the
// long edge, per the thumbnail math (outW = 2*ceil(width/2/N)). N = 1 is the
// identity full-res develop (maxDim <= 0 = SOURCE, or a frame already small).
inline int previewStrideFor(uint32_t width, uint32_t height, int maxDim) {
    const long long w = width;
    const long long h = height;
    const long long longEdge = std::max(w, h);
    if (maxDim <= 0 || longEdge <= maxDim) return 1;
    // N cells of the source map to 1 cell of the thumbnail, so the long edge
    // shrinks by ~N; start from the exact ratio and walk up until it fits.
    int n = static_cast<int>((longEdge + maxDim - 1) / maxDim);
    if (n < 1) n = 1;
    while (n < 64) {
        const uint32_t outW = rawedit::thumbnailWidth(width, n);
        const uint32_t outH = rawedit::thumbnailHeight(height, n);
        if (outW == 0 || outH == 0) break;
        if (static_cast<long long>(std::max(outW, outH)) <= maxDim) return n;
        ++n;
    }
    return n;
}

struct PreviewDevelopDims {
    uint32_t width = 0;
    uint32_t height = 0;
    int stride = 1;
};

// The GPU preview's develop dims for a frame of width x height at maxDim:
// the full frame at stride 1 (the decoded CFA passes through untouched),
// else the binned thumbnail dims (rawedit::reduceCfaBinned's output).
inline PreviewDevelopDims gpuPreviewDevelopDims(uint32_t width, uint32_t height, int maxDim) {
    PreviewDevelopDims d;
    d.stride = previewStrideFor(width, height, maxDim);
    if (d.stride <= 1) {
        d.width = width;
        d.height = height;
    } else {
        d.width = rawedit::thumbnailWidth(width, d.stride);
        d.height = rawedit::thumbnailHeight(height, d.stride);
    }
    return d;
}

}  // namespace gles
