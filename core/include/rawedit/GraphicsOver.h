// rawedit graphics-over — feature-expansion WP 1.5 (plan D4).
//
// Title / graphic sprites are composited over the DELIVERY frame, after the
// one output transform, in display light (HLG: scene light, the signal's
// own linear domain). The sprite is an sRGB-coded, premultiplied RGBA8
// bitmap (the platform text/vector raster). Per destination pixel:
//
//   sprite texel: un-premultiply -> sRGB EOTF -> re-premultiply (linear)
//   bilinear sample (texels outside the sprite are transparent, so the
//     edges anti-alias; scale 1 at an integer offset samples exactly)
//   * placement alpha
//   -> output primaries (3x3, row-major; null = identity)
//   -> scale to graphics white (SDR 1.0; PQ: nits of the PQ signal
//      GraphicsWhite::pqSignal; HLG: scene light of hlgSignal)
//   background pixel: decode its transfer
//   c = s + (1 - a) * b   (premultiplied over)
//   -> re-encode, round, clamp
//
// Only the sprite's destination rectangle is visited; a pixel whose sampled
// coverage is zero is not touched (alpha 0 = the background bit-identical).
// Rotation is not part of v1.

#pragma once

#include <cstdint>

namespace rawedit {

// The delivery frame's transfer. 16-bit frames carry full-scale codes
// (signal * 65535, the quantizeSignal16 layout); 8-bit frames 0..255.
//   Sdr709Gamma24 : the Rec.709 SDR delivery shown on a BT.1886 display
//                   (decode = code^2.4, the display light of the frame)
//   SrgbGamma     : sRGB piecewise curve
//   Pq            : SMPTE ST 2084 (absolute nits)
//   Hlg           : ARIB STD-B67 (scene light 0..1)
enum class DeliveryTransfer : int { Sdr709Gamma24 = 0, SrgbGamma = 1, Pq = 2, Hlg = 3 };

// Graphics white (BT.2408 reference white, 203 cd/m2) as a signal level.
struct GraphicsWhite {
    float pqSignal = 0.5806f;
    float hlgSignal = 0.75f;
};

// sRGB-coded, premultiplied RGBA8; stride in BYTES (>= w * 4).
struct SpriteView {
    const uint8_t* rgbaPremul = nullptr;
    int w = 0, h = 0, stride = 0;
};

// Canvas-pixel top-left of the sprite, uniform scale (> 0), opacity 0..1.
struct SpritePlacement {
    float x = 0.0f, y = 0.0f;
    float scale = 1.0f;
    float alpha = 1.0f;
};

// Rec.709 -> Rec.2020 primaries (linear, D65; BT.2087), the HDR deliveries'
// rgbToOutPrimaries.
extern const float kGraphicsRec709To2020[9];

// Composites [s] over the 16-bit delivery frame [rgb] (w * h * 3 interleaved,
// full-scale codes) in place. Invalid arguments (null buffers, non-positive
// sizes, scale <= 0, non-finite placement) leave the frame unchanged.
void graphicsOver16(uint16_t* rgb, int w, int h, DeliveryTransfer t, const float rgbToOutPrimaries[9],
                    const GraphicsWhite& gw, const SpriteView& s, const SpritePlacement& p);

// The 8-bit SDR twin (RGB888 delivery, Rec.709 primaries = the sprite's own).
// Only the SDR transfers are accepted (Pq / Hlg leave the frame unchanged).
void graphicsOver8(uint8_t* rgb, int w, int h, const SpriteView& s, const SpritePlacement& p,
                   DeliveryTransfer t = DeliveryTransfer::Sdr709Gamma24);

// ---- WP 5.2: per-frame title composition on sprite-sized buffers ----------
//
// Both work in the sprite's own domain (sRGB-coded, premultiplied RGBA8,
// tightly packed, stride = w * 4) BEFORE graphicsOver16/8 places the result.

// Composites the grapheme tiles of [sprite] over [out] (same w x h as the
// sprite, premultiplied RGBA8, caller-initialised - normally cleared). Tile g
// is the sprite rectangle rects[4g..4g+3] = x0, y0, x1, y1 (half-open, sprite
// pixels); it lands at the same place shifted down by dy[g] sprite pixels
// (fractional: rows are linearly interpolated), scaled by alpha[g] (0..1) and
// composited premultiplied-over: o = s * a + o * (1 - s.a * a).
// [alpha] / [dy] may be null (1 / 0). Only tiles g < reveal are drawn
// (reveal < 0 = all). Empty tiles are skipped; alpha <= 0 leaves [out]
// bit-identical. Invalid arguments leave [out] unchanged.
void composeGlyphs(const SpriteView& sprite, const int* rects, int count, const float* alpha, const float* dy,
                   int reveal, uint8_t* out);

// In-place blur of a premultiplied RGBA8 buffer (stride w * 4): three box
// passes per axis of width 2r + 1, r = round(radius) (sigma ~ sqrt(r(r+1))
// ~ radius, a Gaussian approximation). Pixels outside the buffer count as
// transparent. r <= 0 or invalid arguments leave the buffer unchanged.
void boxBlur3(uint8_t* rgba, int w, int h, float radius);

} // namespace rawedit
