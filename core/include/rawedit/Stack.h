// rawedit::Stack — RAW frame stacking core (feature-expansion F10, WP 10.2;
// decision D13: CPU, NEON + Parallel.h, block matching shared with Temporal
// through rawedit/BlockMatch.h).
//
// stackCfa merges a window of frames around a reference frame into one
// cleaner 16-bit CFA frame (the DNG writing and UI are WP 10.3):
//
//  1. WINDOW: [ref - N/2, ref - N/2 + N) shifted to fit the source. A frame
//     whose exposure (exposureNs x ISO, ISO = 1 when the frame carries none)
//     is more than 1/3 EV away from the reference is rejected
//     (rejectExposureMismatch); a frame with unknown exposure is kept. Kept
//     frames are gain-matched to the reference by that same ratio (linear
//     RAW). Frames that fail to decode or differ in size/CFA pattern are
//     rejected too; only the reference is fatal.
//  2. PLANES: the CFA splits into four half-resolution planes by 2x2 cell
//     slot (the RawMeta::black / NoiseProfile slot order), each normalized
//     (x - black)/(white - black) with the frame's own (dynamic or container)
//     levels. A plane pixel is 2 sensor pixels, so every vector keeps the CFA
//     phase by construction.
//  3. ALIGNMENT on the green proxy (G1 + G2)/2: a Gaussian pyramid of up to 4
//     levels; per level a tilePx tile grid searched +-searchRadius around the
//     2x-upscaled vector of the coarser level. Coarse levels use SAD, the
//     finest SSD plus a per-axis parabola sub-pixel fit. Inside the search,
//     candidates within a noise band of the minimum (2 standard deviations of
//     the cost under the noise model) are ties and the one closest to the
//     prediction wins, so flat/noisy tiles keep the coarse (ultimately zero)
//     motion. Every finest-level tile is checked forward/backward
//     (bm::fbConsistent, 1 plane px). Tile vectors are bilinearly
//     interpolated between tile centres into a smooth per-pixel field.
//  4. MERGE per plane and pixel: reference r, warped sample x_i (bilinear in
//     the same plane), noise sigma^2 = S_c*r + O_c (reference frame's
//     Source::noiseProfile, normalized; fallback sigma 0.6% of range like
//     Temporal), d = x_i - r. The weight reads the 3x3 same-plane mean of d
//     (dm, m valid taps) against its model variance s^2 = 2*sigma^2/m:
//     w_i = exp(-max(0, dm^2 - s^2) / (2*robustness*s^2)). A single-pixel d
//     (variance 2*sigma^2) would down-weight plain noise and pull the merge
//     towards the noisy reference (measured: variance ratio 0.36 vs 1/8 on
//     the 8-frame test, 0.14 with the local mean). w_i = 0 in an
//     F/B-inconsistent tile, for a sample warped outside the frame or
//     touching a clipped sensor value. out = (r + sum w_i x_i)/(1 + sum w_i),
//     evaluated as r + sum(w_i d_i)/(1 + sum w_i) (same value, exact when
//     every d = 0).
//  5. OUTPUT: planes back to CFA, [0,1] -> [0,65535], black 0, white 65535.
//     A pixel whose reference sample is clipped keeps the reference.
//  6. NOISE: N_eff = mean(1 + sum w) over every plane pixel; the output
//     profile is the reference profile with S and O divided by N_eff.
//
// MEMORY: the reference CFA (reused in place as the output), the four
// sum(w d) and sum(w) accumulator planes, one d scratch plane, one streamed
// frame CFA and two green pyramids — about 24 + 96 + 12 + 24 + 34 MB at
// 12 MP. Frames are decoded one at a time, in window order.
//
// THREADING: one Source belongs to one thread (Source.h); stackCfa runs on
// the caller's thread and fans the per-row work out through
// parallelForRows. progress (may be empty) gets [0, 1]; cancel is polled
// between frames and between stages; a cancel returns ErrorCode::Cancelled.

#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <vector>

#include <rawedit/DngWriter.h>
#include <rawedit/Result.h>
#include <rawedit/Source.h>

namespace rawedit {

// Cooperative cancel flag: set from any thread, polled by the worker.
class CancelToken {
public:
    void cancel() { mFlag.store(true, std::memory_order_relaxed); }
    bool cancelled() const { return mFlag.load(std::memory_order_relaxed); }

private:
    std::atomic<bool> mFlag{false};
};

struct StackParams {
    int frameCount = 8;
    size_t refIndex = 0;
    int tilePx = 16;
    int searchRadius = 4;
    float robustness = 1.0f;
    bool rejectExposureMismatch = true;
};

struct StackStats {
    int used = 0;     // frames merged, reference included
    int rejected = 0; // frames of the window left out
    std::vector<size_t> rejectedFrames;
    float meanEffectiveFrames = 1;
    float alignMs = 0, mergeMs = 0;
};

struct StackResult {
    std::vector<uint16_t> cfa; // w*h, black 0, white 65535
    int w = 0, h = 0;
    RawMeta meta;      // container meta with black = 0, white = 65535
    FrameInfo info;    // reference frame info (pattern, orientation, ...)
    NoiseProfile noise; // reference profile / N_eff (valid as the reference)
    StackStats stats;
};

Result<StackResult> stackCfa(Source& src, const StackParams& params,
                             const std::function<void(float)>& progress,
                             const CancelToken& cancel);

// WP 10.3: writes a stack result as a 16-bit CFA DNG at path through
// writeCfaDng. The caller's extra carries the provenance it already knows
// (camera identity, capture time, forward matrix, the DCP when F5 is
// active — embedded only when its policy allows); this adds
//  - ImageDescription "Ritimcraw stack: N frames (M used)", N = used +
//    rejected (the window), M = stats.used;
//  - NoiseProfile from r.noise (reference profile / N_eff), remapped per
//    colour plane (omitted when the reference carried no profile).
// Colour matrix, AsShotNeutral, orientation, ActiveArea and CFA pattern
// come from r.meta / r.info exactly like a single-frame CFA export;
// BlackLevel 0 / WhiteLevel 65535 match the merged pixels.
Result<void> writeStackDng(const std::string& path, const StackResult& r,
                           DngExtraMeta extra);

// ---- exposed for tests ----

// Finest-level alignment field of one frame against the reference, in
// plane pixels: one vector per tile (tilesX x tilesY, tile (tx, ty) covers
// [tx*tilePx, tx*tilePx + tilePx) on each axis), plus the F/B verdict.
struct StackFlow {
    uint32_t tilesX = 0, tilesY = 0;
    int tilePx = 0;
    std::vector<float> dx, dy;
    std::vector<uint8_t> consistent;
};

// Aligns `frameProxy` to `refProxy` (both w x h green proxies, normalized
// signal) with the stack's pyramid search. Proxy noise variance is
// noiseS * signal + noiseO (pass the averaged green slots' S/4 and O/4).
StackFlow stackAlignProxy(const float* refProxy, const float* frameProxy,
                          uint32_t w, uint32_t h, const StackParams& params,
                          float noiseS, float noiseO);

} // namespace rawedit
