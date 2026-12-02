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

// The per-pixel knobs of a FilmSpec (data/grade2/FilmSpec.kt).
struct FilmParams {
    const FilmLut* lut = nullptr;
    float exposureEv = 0.0f; // EV applied to the input before the shaper
    float strength = 1.0f;   // 0..1: DI mix of the print with the input
    bool active() const { return lut != nullptr && lut->size >= 2 && strength > 0.0001f; }
};

// One pixel, DWG linear in -> DWG linear out (the stage above). Inactive
// params copy the input.
void filmPixelDwg(const FilmParams& p, const float in[3], float out[3]);

// The stage on a whole image in linear Rec.709 (develop's space and what
// unpackWorkingDi16 returns): 709 -> DWG -> filmPixelDwg -> DWG -> 709.
// Inactive params leave the image untouched.
void applyFilmStage(ImageF& linear709, const FilmParams& p);

} // namespace rawedit
