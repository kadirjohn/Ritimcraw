// ML denoise tiling, blend and domain transform (feature-expansion WP 11.1, F7).
//
// The part of the ML noise reduction that does not need an inference runtime:
// the tile plan, the raised-cosine blend weights and the sRGB-domain residual
// transform. The model itself is injected as a TileModelFn, so the desktop
// tests run this with an identity "model" and app/src/main/cpp/ml/MlDenoiser
// runs it with LiteRT.
//
// Domain (research H3: the models are trained on display-referred sRGB 0-1):
//   x' = sRGBenc(clamp(lin, 0, 1))
//   r  = model(x') - x'                      (blended across tiles)
//   d  = sRGBdec(x' + strength * r) - sRGBdec(x')
//   out = lin + a(m) * d,  m = max(lin.r, lin.g, lin.b)
// a(m) is 1 for m <= 0.9, 0 for m >= 1.0 and a raised-cosine ramp between, so
// the result hands back to the original over [0.9, 1.0] and scene values above
// 1 (HDR highlights) are untouched. Applying the residual as a linear delta
// equals the plan's out = sRGBdec(x' + strength * r) for lin in [0, 1] up to
// float rounding, keeps negative (out-of-gamut) values, and makes strength 0
// or a zero residual return the input exactly.
#pragma once

#include <cstddef>
#include <functional>
#include <vector>

#include "rawedit/Result.h"

namespace rawedit {

struct MlTileSpec {
    int tileW = 256;
    int tileH = 256;
    int overlap = 32;   // minimum overlap between neighbouring tiles, also the blend ramp length
};

// Runs the model on one tile in place of the caller: `in` and `out` are
// tileW * tileH interleaved RGB floats (HWC, sRGB-encoded 0-1). Returns false
// on an inference failure (the denoise then fails).
using MlTileModelFn = std::function<bool(const float* in, float* out, int tileW, int tileH)>;

// Progress in [0, 1] after each tile; returning false cancels the denoise,
// which then fails with detail kMlCancelled.
using MlProgressFn = std::function<bool(float)>;
inline constexpr const char* kMlCancelled = "cancelled";

// Tile origins along one axis of length n: the fewest tiles of size `tile`
// whose neighbours overlap by at least `overlap`, spread evenly so the first
// starts at 0 and the last ends at n. n <= tile gives one tile at 0 (the tile
// is filled past the image edge by edge replication).
std::vector<int> mlTileOrigins(int n, int tile, int overlap);

// Normalised 1-D blend weights for every tile on an axis: result[i][p] is the
// weight of tile i at image position origins[i] + p (p in [0, tile), positions
// past n are 0). Each tile's raw weight is a raised-cosine taper over
// `overlap` pixels at its interior edges (flat 1 at the image edges and in
// the middle); dividing by the per-position sum makes the weights of all
// tiles covering a position sum to 1. The 2-D weight of a tile is the product
// of its x and y weights, so it also sums to 1.
std::vector<std::vector<float>> mlTileWeights(const std::vector<int>& origins, int n, int tile,
                                              int overlap);

float mlSrgbEncode(float lin);   // IEC 61966-2-1, input expected in [0, 1]
float mlSrgbDecode(float enc);   // inverse, any input (negative mirrors)

// a(m) above: 1 below 0.9, 0 above 1.0, raised cosine between.
float mlHandBack(float maxLinear);

// The whole tiled denoise: rgbLinear and out are w * h interleaved RGB floats
// (scene-linear working gamut); out may not alias rgbLinear. strength is
// clamped to [0, 1]; 0 copies the input without running the model. A
// non-finite model output counts as a zero residual for that sample.
Result<void> mlDenoiseTiled(const float* rgbLinear, int w, int h, float strength,
                            const MlTileSpec& spec, const MlTileModelFn& model, float* out,
                            const MlProgressFn& progress);

} // namespace rawedit
