// rawedit project stage — WP 5.2 (docs/PROJECT_GRADE.md, plan D2/D4).
//
// The timeline's processing order (plan D4):
//
//   decode + input -> CLIP grade -> clip film/spatial -> transform + composite
//     -> PROJECT grade -> the ONE output transform
//
// Before WP 5.2 every clip render ended with its own output transform (the
// Rec.709 OETF, or OpenDRT for an "opendrt" grade) inside the export frame
// door, so nothing could run between the composite and the output. When a
// timeline carries a project grade the clips are rendered WITHOUT their
// output transform into the WORKING frame defined here, composed in that
// space, and this stage applies the project's node chain and then the
// single output transform. A timeline without a project grade never comes
// here: its frames stay byte-identical to the pre-5.2 export.
//
// WORKING FRAME (D2: the working space is DaVinci Wide Gamut, encoded as
// DaVinci Intermediate): three uint16 code values per pixel, row-major,
// RGB interleaved. code = round((di - kWorkingDiMin) / (kWorkingDiMax -
// kWorkingDiMin) * 65535), clamped. The span [-0.25, 1.75] DI covers DWG
// linear from about -0.024 up to about 1.2e5, so every value a develop
// produces inside the DWG gamut survives; one code step is 3.05e-5 DI,
// i.e. 0.029 % of the linear value above the DI log break (far below the
// 8-bit display step of ~0.4 %). 16 bits instead of float halve the
// buffer (a 4K working frame is 50 MB, not 100 MB) and keep the composite
// a plain integer resampler.
//
// The node math is the SAME as the clip path (rawedit::applyNodes, the
// NodesOutput the output asks for); the OpenDRT output is the SAME baked
// table the export's clip path samples (applyOpenDrtBaked), and the Rec.709
// output is the SAME linearToRec709 + clamp + round the JNI tail runs. So a
// project stage with an empty chain reproduces the clip's own output to
// within the 16-bit working quantization (golden: at most one 8-bit code).

#pragma once

#include <cstddef>
#include <cstdint>

#include <rawedit/ColorModel.h>
#include <rawedit/Develop.h>
#include <rawedit/FilmStage.h>
#include <rawedit/OpenDrt.h>

namespace rawedit {

// The DI span of the 16-bit working code (see the header comment).
constexpr float kWorkingDiMin = -0.25f;
constexpr float kWorkingDiMax = 1.75f;

// One DI value <-> one working code. NaN encodes as the code of linear 0
// (never a stray extreme); +-inf clamp to the span ends.
uint16_t encodeWorkingDi16(float di);
float decodeWorkingDi16(uint16_t code);

// The working code of linear 0 (DWG black): the canvas background of the
// working composite and the gap frames of the project stage.
uint16_t workingBlackCode();

// Linear Rec.709 image (develop's space, after the clip's nodes) -> packed
// working codes (img.w * img.h * 3 values into [out]).
void packWorkingDi16(const ImageF& linear709, uint16_t* out);

// Packed working codes -> linear Rec.709 image (the input applyNodes takes).
ImageF unpackWorkingDi16(const uint16_t* codes, uint32_t w, uint32_t h);

// A display-referred 8-bit RGB frame (Rec.709 OETF code values: a decoded
// still, a fallback clip render) -> packed working codes: the inverse
// Rec.709 OETF, then 709 -> DWG -> DI. [pixels] RGB triplets.
void displayRgb888ToWorkingDi16(const uint8_t* rgb, size_t pixels, uint16_t* out);

// The single output transform of the project stage.
struct ProjectOutput {
    enum class Mode {
        Rec709Oetf, // the legacy tail: linearToRec709 (unclamped; the quantize clamps)
        OpenDrt,    // nodes -> DWG linear -> the baked OpenDRT table
        // WP 6.3 (docs/FILM_STAGE.md): a film print is DISPLAY-referred
        // linear light, so the output is a display encode only — Rec.709
        // primaries, clamp to [0, 1], the inverse BT.1886 EOTF (x^(1/2.4)).
        // No tonemap, no OETF. Forced whenever a film ran on the frame.
        DisplayEncode,
    };
    Mode mode = Mode::Rec709Oetf;
    OpenDrtSpec drt; // read only for Mode::OpenDrt
    // WP 5.9 (docs/HDR_DELIVERY.md): the project's HDR delivery. None = the
    // SDR outputs above, unchanged. Hlg/Pq = the output is a BT.2100 signal
    // (BT.2020 primaries, HLG or PQ code values 0..1):
    //   OpenDrt       -> the same OpenDRT at its Hlg1000 / Pq1000 display;
    //   Rec709Oetf    -> hdrFromSceneLinear709 (BT.2408 scene light);
    //   DisplayEncode -> hdrFromDisplayLinear709 (film print at 203 nits).
    enum class Hdr { None, Hlg, Pq };
    Hdr hdr = Hdr::None;
};

// BT.2408 reference white: the SDR 100 % level in an HDR signal.
constexpr float kHdrReferenceWhiteNits = 203.0f;
// HLG scene light of the 75 % signal (BT.2408 reference white), = 203 nits
// through the 1000-nit reference OOTF.
constexpr float kHlgReferenceWhiteScene = 0.26496256f;

// WP 5.9: the HDR twin of the legacy Rec.709 OETF. [rgb] is SCENE-linear
// Rec.709 (1.0 = the SDR clip level); scaled so 1.0 lands on the BT.2408
// reference white (HLG scene 0.265 = 75 % signal), primaries to BT.2020,
// clamped to the HLG scene range (highlights up to ~3.8x SDR white survive),
// then the HLG OETF — or, for PQ, the BT.2100 HLG reference OOTF at
// 1000 nits followed by the PQ encode (SDR white = 203 nits). In place.
void hdrFromSceneLinear709(float rgb[3], ProjectOutput::Hdr hdr);

// WP 5.9: a DISPLAY-referred linear Rec.709 value (a film print, 0..1 =
// the SDR display range) placed in the HDR signal at the BT.2408 reference
// white: clamp, BT.2020 primaries, x 203 nits, then the PQ encode or (HLG)
// the inverse 1000-nit reference OOTF + the HLG OETF. In place.
void hdrFromDisplayLinear709(float rgb[3], ProjectOutput::Hdr hdr);

// An HDR signal image (0..1) -> 16-bit full-scale codes (clamp, x 65535,
// round half up), RGB interleaved: the timeline's 10-bit encode tail input.
void quantizeSignal16(const ImageF& signal, uint16_t* out);

// The project stage on one working frame: [img] is linear Rec.709 (as
// unpackWorkingDi16 returns it); the project's node chain runs (in DI,
// applyNodes), then the project FILM ([film], WP 6.3; null/inactive = no
// film), then the ONE output transform; [img] ends as display code values
// (unclamped floats; quantizeDisplayRgb888 clamps). An active film forces
// the DisplayEncode output (the print is display-referred: no second
// tonemap). An empty chain with Rec709Oetf and no film touches the pixels
// only through the OETF. Returns false (image untouched) when the chain
// exceeds the N1 limits.
bool applyProjectStage(ImageF& img, const GradeNode* nodes, size_t n, const ProjectOutput& out,
                       const FilmParams* film = nullptr);

// The DisplayEncode output on one linear Rec.709 value (clamp + 1/2.4).
float displayEncodeBt1886(float linear);

// Display code values -> RGB888, the export tail's own clamp + round
// (v < 0 -> 0, v > 1 -> 1, byte = v * 255 + 0.5 truncated).
void quantizeDisplayRgb888(const ImageF& display, uint8_t* out);

// The same quantization for one value (tests and the bridge share it).
uint8_t displayCodeToByte(float v);

} // namespace rawedit
