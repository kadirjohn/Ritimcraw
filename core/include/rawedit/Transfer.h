// rawedit transfer curves — Mi-Log decode and display encode.
//
// Mi-Log is Xiaomi's log curve carried by encoded (Mi-Log) clips. The
// constants below are copied verbatim from the vendored Xiaomi DCTL
// third_party/xiaomi-milog/Mi-Log_to_ACES_AP0.dctl (mlog_to_lin function);
// the same constants appear in the Mi-Log whitepaper PDF. Per that DCTL,
// Mi-Log samples are encoded in the Rec.2020 primaries — the DCTL converts
// Rec.2020 -> XYZ -> D60 CAT02 -> ACES AP0 after the curve. The full gamut
// conversion lands with the ACES pass (sprint item 5); this header only
// covers the curve and the Rec.709 display OETF.

#pragma once

#include <cstdint>
#include <utility>
#include <vector>

#include <rawedit/Develop.h>

namespace rawedit {

// Mi-Log encoded value -> scene linear exposure.
// Piecewise (constants from the DCTL above):
//   x >= P_t : 2^((x - g)/a) - b          (log segment)
//   0 <= x < P_t : sqrt(x/c) + R_0        (linear toe)
//   x < 0 : R_0
float miLogToLinear(float x);

// ---- Samsung Log + Apple Log 2 (F-03 Group 1, night 2026-11-29) ----
//
// ENCODED-SOURCE curves for phone-log clips that arrive as ordinary video
// files (Samsung Galaxy Log video, Apple Log 2 ProRes). Two functions each,
// named profiles — the curve and the gamut stay SEPARATE fields per the
// F-03 rules [R-T1]: Samsung Log carries BT.2020/D65 primaries (Table 2,
// p. 7), Apple Log 2 carries Apple Wide Gamut/D65 (p. 6); both map onto
// EncodedPrimaries below and fold to the Rec.709 working space in linear
// light exactly like Mi-Log's BT.2020.
//
// Samsung Log (Samsung Log White Paper_En.pdf, "Samsung Log transfer
// function", pp. 5-6; the equations are images in the PDF — extracted by
// OCR and VERIFIED against the paper's own Table 1 anchors, every value
// below reproduces Table 1 to its printed precision):
//   forward (x = scene reflectance, y = encoded [0,1]):
//     y = a1*log10(x + B1) + Y1   if x >= x_t
//     y = a2*log10(B2 - x) + Y2   if x0 <= x < x_t   (NOTE: B2 MINUS x)
//     y = 0                       if x < x0
//   inverse (the decode this file carries):
//     x = 10^((y - Y1)/a1) - B1   if y >= y_t
//     x = B2 - 10^((y - Y2)/a2)   if 0 <= y < y_t
//     x = x0                      if y < 0
//   constants (the paper's printed precision):
//     x0 = -0.05, x_t = 0.01, y_t = 0.206561909
//     a1 = 0.258984868, B1 = 0.0003645, Y1 = 0.720504856
//     a2 = -0.20942,    B2 = 0.016904,  Y2 = -0.24597
//   Table 1 verification (p. 6): f(0)=0.125124, f(0.01)=0.206562,
//   f(0.18)=0.527859, f(0.90)=0.708700, f(12)=1.0 — all exact to the
//   printed digits. The a2/B2/Y2 triple is printed at 5-6 significant
//   digits (the a1 triple at 9), so the branch values carry a ~4e-6
//   continuity seam at y_t; the decode side is continuous and monotonic
//   regardless (test_pinned: the 65-step sweep).
float samsungLogToLinear(float y);
// The forward curve (scene linear -> encoded), for the round-trip test
// and any future Samsung Log ENCODE target. Mirrors the paper's piecewise
// exactly; x < x0 codes 0.
float linearToSamsungLog(float x);

// Apple Log 2 (Apple_Log_2_White_Paper.pdf pp. 4-5, "Encoding function" /
// "Decoding function" — text-extractable, constants verbatim):
//   forward: P = gamma*log2(R + beta) + delta  if R >= R_t
//            P = c*(R - R0)^2                  if R0 <= R < R_t
//            P = 0                             if R < R0
//   inverse: R = 2^((P - delta)/gamma) - beta  if P >= Pt
//            R = sqrt(P/c) + R0                if 0 <= P < Pt
//            R = R0                            if P < 0
//   with Pt = c*(Rt - R0)^2.
//   The DECODE here is the same math core's Color.cpp already pins for
//   the LUT-side TransferId::AppleLog (commit (e)); this is the
//   encoded-source ENTRANCE of the same curve. Table verification
//   (p. 4): f(0)=0.150477, f(0.18)=0.488272, f(0.90)=0.681686,
//   f(12)=1.0 (1200% white).
float appleLog2ToLinear(float p);
// The forward curve, for round-trip tests and a future encode target.
float linearToAppleLog2(float r);

// ---- Insta360 I-Log + GoPro GP-Log2 (2026-12-05) ----
//
// Two more ENCODED-SOURCE phone/action-cam log curves, both Rec.2020/D65
// primaries. Like Mi-Log / Samsung Log: never container-declared on Android —
// the clip's Kotlin-side input profile (or the import probe's tag) resolves
// them.
//
// Insta360 I-Log (Insta360's I-Log White Paper, June 2026; the X6 / Luna
// 10-bit log). Inverse (the decode this file carries):
//   x = (y - 0.09055934) / 5.77837328          if y < 0.154402   (linear toe)
//   x = 10^((y - 0.623992) / 0.280055) - 0.01  otherwise          (log segment)
// Anchors (of 1023): 0% at code 93, 18% grey at code 432, 2200% at 1.0.
float instaLogToLinear(float y);
// The forward curve (scene linear -> encoded), for round-trip tests.
float linearToInstaLog(float x);

// GoPro GP-Log2 (GoPro Labs' GP-Log2 white paper: log base 600).
//   forward:  L = (600^v - 1) / 599     (v = encoded 0..1; L = "log units")
//            scene = L * 0.18 / 0.0517  (18% grey sits at L = 0.0517, code 0.542)
//   inverse (the decode): the same two steps reversed.
float gpLog2ToLinear(float v);
// The forward curve, for round-trip tests.
float linearToGpLog2(float scene);

// Scene linear -> Rec.709 display code (standard Rec.709 OETF).
// lin < 0.018 : 4.5*lin, else 1.099 * lin^0.45 - 0.099. Output is not
// clamped; callers clamp to [0,1] for display.
float linearToRec709(float lin);

// ---- MCRAW neutral develop proxy transfer (docs/PROXY_PLAN.md section 2.2) ----
//
// The MCRAW proxy is a NEUTRAL develop (demosaic + as-shot WB + the
// LinearRec709 working space, no grade) coded through a FIXED log-like
// transfer the app owns — so one proxy serves every grade and the decode
// back to the linear working space never clips highlights the way a
// Rec.709 OETF would (the OETF saturates at 1.0; a raw highlight above
// 1.0 would be irrecoverable and the exposure slider would desync proxy
// and original).
//
// The curve (version 1, "mcrawProxyTransferVersion=1" in ProxySignature):
// a two-segment LOG-LIKE map of SCENE LINEAR to the code domain [0,1]:
//   lin <= cut : sqrt(lin / kCutLin) * kCutCode           (sqrt toe, exact inverse)
//   lin >  cut : kCutCode + kLogSlope * log2(1 + lin/kLinRef)
// with the segments' VALUES AND SLOPES matched at the cut so the curve is
// C1-continuous, and the knee placed so the whole sensor highlight range
// (linear > 1.0 included) codes monotonically without ever saturating:
//   kLinRef  = 15.0    the log segment's reference span: linear 16.0 ->
//   kCutLin  = 1.0     the toe covers the [0, 1] linear range exactly
//   kCutCode = 0.5     the toe's top: mid-code, half the code range left
//                      for the log segment (linear 1.0 -> 0.5)
//   kLogSlope = 0.5    per log2 step (linear 1.0 -> 0.5; 16.0 -> 1.0)
// Slope at the cut: the toe's slope there is kCutCode / (2*kCutLin) =
// 0.25; the log's is kLogSlope/(ln2*(kCutLin + kLinRef)) = 0.0462.
// The slopes do NOT match — the curve is C0-continuous with a slope
// BREAK at the cut, mirroring Mi-Log's own toe/segment break (kPt). A
// slope break is honest for an encode: it costs no bits and the decode
// is exact on both sides. Documented, not hidden.
//
// Domain and range: lin < 0 codes to 0 (the mirror of miLogToLinear's
// kR0 clamp); lin = 0 codes to 0; lin = kCutLin codes to kCutCode; the
// log segment is UNBOUNDED above (linear 16.0 codes EXACTLY 1.0, linear
// 32 codes ~1.054 — the ENCODER clamps to the code range, the DECODE never does:
// decodeEncodedTransfer returns the exact inverse on both segments, so
// the quantization is the only loss).
float mcrawProxyTransferVersion();
float linearToMcrawProxy(float lin);
float mcrawProxyToLinear(float code);

// ---- BUG-03: the BT.2100 HDR input curves ----
//
// PQ (ST.2084) decode: PQ code 0..1 -> absolute nits, the EOTF inverse
// (BT.2100 Table 5 constants; the app's Kotlin reference Bt2100Pq carries
// the same). The develop normalizes into the working space as nits / 203
// (1.0 = BT.2408 reference white). Negative/NaN input clamps to 0.
float pqDecodeNits(float code);

// HLG (ARIB STD-B67) decode: HLG signal 0..1 -> scene light 0..1, the
// inverse OETF — scene-referred, NO OOTF (BC-2115's OOTF belongs to the
// display leg, not the decode). Negative/NaN input clamps to 0.
float hlgDecodeScene(float signal);

// How an encoded clip's YCbCr samples are to be read (E0). The container
// (MediaFormat KEY_COLOR_STANDARD / RANGE / TRANSFER + the track profile)
// declares these; the Kotlin side maps them to this vocabulary ONCE
// (EncodedColorSpec) and preview and export hand the same values down.
enum class YuvMatrix : int {
    FromFlag = -1,  // legacy: developEncoded's isBt709 argument decides (601/709)
    BT601 = 0,
    BT709 = 1,
    BT2020 = 2,     // BT.2020 non-constant-luminance (Mi-Log: matrix 9)
};

// The transfer curve the decoded RGB carries. MiLog and Linear are handled
// here; the SDR curves map onto Color.h decodeTransfer.
enum class EncodedTransfer : int {
    MiLog = 0,    // Xiaomi Mi-Log (the app's encoded default; see miLogToLinear)
    Rec709 = 1,   // BT.709 / BT.601 / BT.2020 SDR OETF (Color.h Rec709OETF)
    Srgb = 2,
    Linear = 3,
    // The MCRAW neutral develop proxy's own curve (see
    // linearToMcrawProxy): an ENCODED clip whose samples are the neutral
    // develop of a RAW clip coded through the proxy transfer. The CPU
    // decode (developEncoded) and the GPU YUV pass (EncodedYuvPass) both
    // carry the ordinal; version-bumped in the proxy signature.
    McrawProxy = 4,
    // A2 (12-parity, night 2026-11-28): the user's Raw Log / Bypass INPUT
    // choice — the decoded sample codes pass STRAIGHT into the working
    // space (no transfer decode, no gamut fold on this leg): the flat log
    // picture the user grades with their own LUT / node CST. Never a
    // container-declared curve (the container has no such tag) — only the
    // clip's Kotlin-side input profile resolves it; matrix/range/primaries
    // stay the container's own.
    MiLogBypass = 5,
    // F-03 Group 1 (night 2026-11-29): Samsung Log — the encoded entrance
    // of the Galaxy Log curve (samsungLogToLinear above). BT.2020/D65
    // primaries per the whitepaper (p. 7), so a SamsungLog frame pairs
    // with EncodedPrimaries::BT2020. Like MiLog, never container-declared
    // on Android (MediaFormat has no tag) — the Kotlin-side input profile
    // resolves it.
    SamsungLog = 6,
    // F-03 Group 1: Apple Log 2 — the encoded entrance of the Apple Log 2
    // curve (appleLog2ToLinear above; the same math the LUT side's
    // TransferId::AppleLog already pins). Apple Wide Gamut/D65 primaries
    // per the whitepaper (p. 6), so an AppleLog2 frame pairs with
    // EncodedPrimaries::AppleWideGamut.
    AppleLog2 = 7,
    // BUG-03 (night 2026-11-29): the HDR input curves — PQ = ST.2084 /
    // BT.2100 PQ, HLG = ARIB STD-B67. HLG is SCENE-referred: the decode is
    // the inverse OETF (signal 0..1 -> scene light, 1.0 = 1.0; NO OOTF —
    // BC-2115's OOTF belongs to the display leg, not the decode). PQ is
    // DISPLAY-referred: the decode is the ST.2084 EOTF inverse (code 0..1
    // -> nits), normalized into the working space at the 1.0 = 203 nit
    // BT.2408 reference-white scale. Ordinals re-anchored 8/9 in the
    // rebase onto the F-03 merge (SamsungLog/AppleLog2 took 6/7 first).
    Pq = 8,
    Hlg = 9,
    // (2026-12-05) Insta360 I-Log — instaLogToLinear above. Rec.2020/D65
    // primaries, so an InstaLog frame pairs with EncodedPrimaries::BT2020.
    // Never container-declared on Android — the Kotlin-side input profile
    // or the import probe's Insta360 trailer tag resolves it.
    InstaLog = 10,
    // (2026-12-05) GoPro GP-Log2 — gpLog2ToLinear above. Rec.2020 primaries
    // (GoPro Labs' white paper), so a GpLog2 frame pairs with
    // EncodedPrimaries::BT2020. The GPMF PTCL tag names it on files GoPro
    // made ("GPLOG2"); re-saved clips resolve it by hand.
    GpLog2 = 11,
};

// The per-channel transfer decode of an encoded clip's expanded RGB samples
// (developEncoded and the GPU YUV pass both route through the frame's
// EncodedTransfer). Public since BUG-03: the tests and the shader mirror it.
float decodeEncodedTransfer(float x, EncodedTransfer t);

enum class EncodedPrimaries : int {
    BT709 = 0,    // already the working space: no gamut step
    BT2020 = 1,   // converted to the Rec.709 working space in linear light
    // F-03 Group 1: Apple Wide Gamut (whitepaper p. 6: R 0.725/0.301,
    // G 0.221/0.814, B 0.068/-0.076, D65) — the same GamutId::AppleWideGamut
    // dataset Color.cpp already pins (kPAppleWg, commit (e)); folded to
    // the Rec.709 working space in linear light exactly like BT2020.
    AppleWideGamut = 2,
};

// One decoded frame of an encoded (Mi-Log) clip: planar or semi-planar YUV.
//
// Sample layout: bitDepth == 8 -> one byte per sample. bitDepth > 8 -> one
// 16-bit LITTLE-ENDIAN word per sample with the value in the HIGH bits (MSB
// aligned: exactly MediaCodec's P010), so a 10-bit code is word >> 6.
// Strides are always BYTES per row. Range: limited (SMPTE 16-235 luma /
// 16-240 chroma, scaled to the depth) unless fullRange; the develop expands
// either to full before the matrix.
//
// The defaults (8-bit, limited, matrix from the legacy isBt709 flag,
// Mi-Log, BT.709 primaries) are bit-identical to the pre-E0 develop, so
// every older caller is untouched.
struct YuvFrame {
    uint32_t width = 0;   // luma width
    uint32_t height = 0;  // luma height
    bool semiPlanar = true; // true: Y + interleaved UV; false: Y, U, V planes
    std::vector<uint8_t> y;
    std::vector<uint8_t> u;
    std::vector<uint8_t> v;  // semiPlanar: interleaved UV in u, v unused
    int stride = 0;        // bytes per luma row (0 = width * bytesPerSample)
    int uvStride = 0;      // bytes per chroma row (0 = packed: chroma width * (2 if semiPlanar) * bytesPerSample)
    int bitDepth = 8;      // 8, or 10/12/16 as 16-bit MSB-aligned words
    bool fullRange = false;
    YuvMatrix matrix = YuvMatrix::FromFlag;
    EncodedTransfer transfer = EncodedTransfer::MiLog;
    EncodedPrimaries primaries = EncodedPrimaries::BT709;
};

// Develops one decoded Mi-Log frame: range expansion (limited or full, 8 or
// 10+ bit, per the frame's own fields) -> YUV->RGB with the frame's matrix
// (BT.601/709/2020; FromFlag defers to isBt709) -> the frame's transfer
// decode (Mi-Log by default) -> BT.2020 primaries to the Rec.709 working
// space (E0), then WB/temp/tint + exposure grade, and after the
// grade the same denoise stages, detail stages, optional tonemapping and
// optional LUT the MCRAW path runs (Grade.chromaDenoise radius 2 px and
// Grade.noiseReduction 3x3 bilateral FIRST — the codec's noise is in the
// decoded pixels and the detail stages would amplify it; then
// Grade.sharpness radius 1.5 px, Grade.detail radius 0.75 px —
// luminance-only unsharp masks — then Grade.tonemap ACES/AgX, then the
// COL-07 .cube LUT; see Develop.h and rawedit/Lut.h for the records).
// All genuinely apply to an encoded clip: its decoded pixels are
// ordinary linear RGB. Neutral grades skip every new stage (exact
// passthrough, the old look). Mi-Log clips carry Rec.2020 primaries (see
// the DCTL): a frame that declares EncodedPrimaries::BT2020 is converted to
// the Rec.709 working space after the transfer decode (E0); the default
// BT709 declaration keeps the pre-E0 behavior (the RGB IS the working space).
//   lut: optional stage-22 LUT (COL-07). nullptr = no LUT selected — the
//   stage is skipped entirely, so every existing call site stays
//   bit-identical to the pre-LUT pipeline.
//   binding: optional managed-LUT interpretation (owner request
//   2026-11-13, rawedit/Color.h) compiled ahead of time. nullptr = the
//   legacy tonemap+LUT sequence, byte-identical. When present, the pair
//   routes through applyManagedLutStage exactly like developCpu's stages
//   23/24 (same roles, same ordering, same strength semantics), so the
//   two pipelines stay in lockstep. Appended AFTER lut with a nullptr
//   default so no existing call site changes.
ImageF developEncoded(const YuvFrame& frame, const Grade& grade, bool isBt709, const Lut* lut = nullptr, const CompiledLutBinding* binding = nullptr);

// ---- Striped (row-streaming) encoded develop, A7 night 2026-11-26 ----
//
// developEncoded develops exactly the rows its YuvFrame holds, so a frame
// handed over in horizontal STRIPES develops with peak memory bounded by
// the stripe, not the frame — the export CPU fallback's 8K path (a whole
// 7680x4320 develop holds a 33 MP ImageF plus its stage planes at once; a
// stripe holds stripeRows + 2*margin rows of the same). The stripe must
// carry the vertical context the windowed stages read. The stacked reach
// (the stage CHAIN, each stage reading the previous one's rows — derived
// and then measured, A7 night sweep, core/tests/test_develop_stripes.cpp):
// the per-pixel grade loop is row-local; denoiseChroma's separable
// Gaussian reaches 4 rows (step 2, taps at +-2*step); denoiseLuma's 3x3
// reads post-chroma rows (+-1 -> reach 5); the opt-in glitter-suppression
// 3x3 median reads post-luma rows (+-1 -> reach 6); the sharpness unsharp mask
// reads post-glitter rows (+-2 -> reach 8); the detail unsharp mask reads
// post-sharp rows (+-2 -> reach 10). The margin must cover the FULL chain:
// >= 10 (9 without glitter suppression; the value 10 is unchanged) — and EVEN (chroma row r serves luma rows 2r and 2r+1, so an odd
// view top y0 - M with y0 even shifts the chroma phase by one row: the
// measured sweep fails at EVERY odd margin, all fixtures). 10 is the
// smallest even value >= 9. Margins below 10 can pass on CONTENT LUCK (the
// deep-chain taps only sometimes round to a different float — the sweep's
// small fixtures passed at 6, the 960-wide ones failed there); the
// equality suite with adversarial fixtures locks the honest bound.
//
// Bit-exactness contract (locked by core/tests/test_develop_stripes.cpp):
// a stripe view holding source rows [max(0,y0-M), min(H,y1+M)) develops
// rows [y0,y1) BIT-IDENTICALLY to the same rows of the whole-frame
// developEncoded — every emitted row's +-4 neighborhood lies inside the
// view, so no windowed tap and no edge clamp differs; the margin rows are
// context the caller discards. Stripe row boundaries must be EVEN (the
// chroma phase; see the margin record above); the view's chroma starts at
// the chroma row of its first luma row.
constexpr uint32_t kEncodedStripeMargin = 10;

// Partitions [0, height) into emit ranges [y0, y1): every y0 even (the
// chroma phase), y1 - y0 <= stripeRows (clamped even, at least 2), the
// ranges cover the frame exactly with no gap or overlap. The caller
// develops each range with kEncodedStripeMargin rows of context above and
// below and keeps exactly the range's rows.
std::vector<std::pair<uint32_t, uint32_t>> planEncodedStripes(uint32_t height, uint32_t stripeRows);

// 12-parity (night 2026-11-28): true when this frame's developEncoded runs
// the developCpu Stage 9-20 tone/color band (applyToneColorStagesCpu). Only
// a McrawProxy-tagged frame (an MCRAW clip's neutral develop proxy) answers
// true — the original's own session runs the band, so the proxy's play path
// must too; every encoded kind (MiLog/Rec709/Srgb/Linear) keeps the band OFF
// exactly as before, byte-identical. Pinned by test_transfer.
bool encodedRunsToneBand(const YuvFrame& frame);

} // namespace rawedit
