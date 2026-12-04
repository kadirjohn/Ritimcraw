// rawedit film per-pixel stage — WP 6.3 (docs/FILM_STAGE.md, plan D2/D4/D5/D13).
//
// One film table of a Ritimcraw film pack (docs/FILM_PACK_FORMAT.md, v1):
// an N^3 RGB float16 3D LUT addressed by the DaVinci Intermediate shaper of
// DWG scene-linear input, storing log2(DWG linear display-referred print).
// The per-pixel stage, per pixel:
//
//   working (DWG, DI) -> DWG linear -> * 2^exposure -> DI shaper
//     -> tetrahedral lookup (stored log2 values) -> exp2 -> DWG linear print
//     -> strength mix with the (pre-exposure) input, in DI (the working space)
//     -> back to the caller's space
//
// The output is DISPLAY-referred (the print): the timeline's single output
// transform must then be a display encode only, never a second tonemap
// (ProjectOutput::Mode::DisplayEncode, rawedit/ProjectStage.h).
//
// The lookup is the C++ twin of the app's CPU reference FilmLut3D.sample
// (app/.../film/FilmLut3D.kt) and of the GLES FILM_STAGE shader
// (GlesShaderSources.FILM_STAGE): same shaper constants, same axis
// index/fraction clamp, same tetrahedron choice and weights, exp2 AFTER the
// interpolation. NO film data lives in the repo (D13): the table arrives at
// run time from a user-imported pack (JNI) or, in tests, synthetic bits.

#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

namespace rawedit {

struct ImageF; // Develop.h

// One decoded table: [values] are the STORED (still encoded) values as
// floats, table order ((b*N)+g)*N+r, RGB interleaved: N^3*3.
struct FilmLut {
    int size = 0;
    bool log2Values = true; // value_encoding log2 (else linear)
    std::vector<float> values;
};

// IEEE 754 binary16 bits -> float (subnormals, +-inf, NaN).
float filmHalfToFloat(uint16_t h);

// [count] half values (must be size^3 * 3, 2 <= size <= 129) -> [out].
// False (out untouched) on a bad size.
bool filmLutFromHalf(const uint16_t* half, size_t count, int size, bool log2Values,
                     FilmLut* out);

// The pack's input shaper (DaVinci Intermediate), the FilmShaper constants.
float filmShaperEncode(float x);
float filmShaperDecode(float c);

// FilmLut3D.sample twin: DWG scene-linear -> shaper -> tetrahedral -> value
// decode -> DWG linear (display-referred). Codes outside [0, 1] clamp to the
// table edge.
void filmLutSample(const FilmLut& lut, const float dwgIn[3], float dwgOut[3]);

// ---- WP 6.4 spatial passes (docs/FILM_STAGE.md §9) ----------------------
//
// Physical scale: every size is in millimetres of film, on a Super 35 frame
// [kFilmFrameWidthMm] wide that spans the image WIDTH. So a radius/grain
// size covers the same fraction of the frame at any resolution (preview,
// clip working frame, 4K export).
constexpr float kFilmFrameWidthMm = 24.89f;

struct FilmGrain {
    float amount = 0.0f; // 0..1; 1 = +-0.5 stop peak in the print's log2 (density) domain
    float sizeUm = 18.0f; // grain cell, micrometres of film
    float chroma = 0.3f;  // 0 = luminance grain only, 1 = independent per channel
    bool active() const { return amount > 0.0001f; }
};

struct FilmHalation {
    float amount = 0.0f;    // 0..1: red-weighted re-exposure of the blurred highlight mask
    float radiusMm = 0.25f; // Gaussian sigma in mm of film
    float threshold = 1.0f; // scene-linear luminance (after the film exposure) where it starts
    bool active() const { return amount > 0.0001f; }
};

struct FilmDiffusion {
    float amount = 0.0f;    // 0..1: energy-preserving mix with the blurred image (a lens diffusion filter)
    float radiusMm = 0.6f;  // Gaussian sigma in mm of film
    bool active() const { return amount > 0.0001f; }
};

struct FilmSpatial {
    FilmGrain grain;
    FilmHalation halation;
    FilmDiffusion diffusion;
    uint32_t seed = 0;       // filmSeed (stored, or derived from the clip id by the caller)
    uint32_t frameIndex = 0; // the project output frame: same frame -> same grain (pause/seek/export)
    bool optics() const { return halation.active() || diffusion.active(); }
    bool any() const { return optics() || grain.active(); }
};

// The per-pixel knobs of a FilmSpec (data/grade2/FilmSpec.kt).
struct FilmParams {
    const FilmLut* lut = nullptr;
    float exposureEv = 0.0f; // EV applied to the input before the shaper
    float strength = 1.0f;   // 0..1: DI mix of the print with the input
    FilmSpatial spatial;     // WP 6.4; all zero = the 6.3 stage, byte for byte
    FilmParams() = default;
    FilmParams(const FilmLut* l, float ev, float s, const FilmSpatial& sp = FilmSpatial())
        : lut(l), exposureEv(ev), strength(s), spatial(sp) {}
    bool active() const { return lut != nullptr && lut->size >= 2 && strength > 0.0001f; }
};

// Grain noise (the GLES FILM_GRAIN twin, uint math bit-exact): lowbias32.
uint32_t filmGrainHash(uint32_t x);

// Smooth value noise in [-1, 1] at grain-lattice coordinates (gx, gy) for
// one channel (0 = luminance, 1..3 = R/G/B chroma).
float filmGrainNoise(uint32_t seed, uint32_t frame, uint32_t channel, float gx, float gy);

// Grain cells across the frame width (resolution independent).
float filmGrainCellsAcross(const FilmGrain& g);

// Grain on one linear Rec.709 display-referred pixel at pixel (x, y) of a
// width-[w] image: log2-domain (density) multiplicative noise, mid-tone
// weighted; amplitude scaled by min(1, cell size in px) so a smaller render
// is statistically the downscaled larger one.
void filmGrainPixel(const FilmSpatial& s, uint32_t x, uint32_t y, uint32_t w, float rgb[3]);

// Diffusion then halation on a DWG scene-linear image (pre-exposure; the
// halation threshold is compared after [exposureGain]). Gaussian at a half
// or quarter resolution pyramid level, bilinear back up.
void applyFilmOptics(ImageF& dwgLinear, const FilmSpatial& s, float exposureGain);

// One pixel, DWG linear in -> DWG linear out (the stage above). Inactive
// params copy the input.
void filmPixelDwg(const FilmParams& p, const float in[3], float out[3]);

// The stage on a whole image in linear Rec.709 (develop's space and what
// unpackWorkingDi16 returns): 709 -> DWG -> [optics] -> filmPixelDwg -> DWG
// -> 709 -> [grain]. Inactive params leave the image untouched.
void applyFilmStage(ImageF& linear709, const FilmParams& p);

} // namespace rawedit
