// Mi-Log transfer curves + encoded-frame develop. See rawedit/Transfer.h
// for the interface contract.

#include <rawedit/Transfer.h>

#include <algorithm>
#include <cmath>
#include <rawedit/Color.h>
#include <rawedit/Lut.h>

namespace rawedit {

// Constants copied verbatim from
// third_party/xiaomi-milog/Mi-Log_to_ACES_AP0.dctl, mlog_to_lin().
namespace {
const float kR0 = -0.09023729f;
const float kRt = 0.01974185f;
const float kA  = 0.09271529f;
const float kB  = 0.01384578f;
const float kG  = 0.67291850f;
const float kC  = 18.10531998f;
const float kPt = kC * (kRt - kR0) * (kRt - kR0); // c*(R_t - R_0)^2
} // namespace

float miLogToLinear(float x) {
    if (x < 0.0f) return kR0;
    if (x >= kPt) {
        return std::pow(2.0f, (x - kG) / kA) - kB;
    }
    return std::sqrt(x / kC) + kR0;
}

// ---- Samsung Log + Apple Log 2 (F-03 Group 1, night 2026-11-29) ----
// See rawedit/Transfer.h for the full provenance record (whitepaper pages,
// the Table anchors, the OCR verification). Constants at the paper's
// printed precision.
namespace {
constexpr float kSamX0 = -0.05f;
constexpr float kSamXt = 0.01f;
constexpr float kSamYt = 0.206561909f;
constexpr float kSamA1 = 0.258984868f;
constexpr float kSamB1 = 0.0003645f;
constexpr float kSamY1 = 0.720504856f;
constexpr float kSamA2 = -0.20942f;
constexpr float kSamB2 = 0.016904f;
constexpr float kSamY2 = -0.24597f;
} // namespace

float samsungLogToLinear(float y) {
    if (y < 0.0f) return kSamX0;
    if (y >= kSamYt) {
        return std::pow(10.0f, (y - kSamY1) / kSamA1) - kSamB1;
    }
    // Below the cut the paper's second piece is a2*log10(B2 - x) + Y2 —
    // the decode inverts to B2 - 10^((y - Y2)/a2). The subtraction (not
    // the upper piece's addition) is what makes the lower piece RISE with
    // x: a2 is negative and B2 - x shrinks, so the product climbs.
    return kSamB2 - std::pow(10.0f, (y - kSamY2) / kSamA2);
}

float linearToSamsungLog(float x) {
    if (x < kSamX0) return 0.0f;
    if (x >= kSamXt) {
        return kSamA1 * std::log10(x + kSamB1) + kSamY1;
    }
    return kSamA2 * std::log10(kSamB2 - x) + kSamY2;
}

namespace {
constexpr float kAp2R0 = -0.05641088f;
constexpr float kAp2Rt = 0.01f;
constexpr float kAp2C = 47.28711236f;
constexpr float kAp2Beta = 0.00964052f;
constexpr float kAp2Gamma = 0.08550479f;
constexpr float kAp2Delta = 0.69336945f;
constexpr float kAp2Pt = kAp2C * (kAp2Rt - kAp2R0) * (kAp2Rt - kAp2R0);
} // namespace

float appleLog2ToLinear(float p) {
    if (p < 0.0f) return kAp2R0;
    if (p >= kAp2Pt) {
        return std::pow(2.0f, (p - kAp2Delta) / kAp2Gamma) - kAp2Beta;
    }
    return std::sqrt(p / kAp2C) + kAp2R0;
}

float linearToAppleLog2(float r) {
    if (r < kAp2R0) return 0.0f;
    if (r >= kAp2Rt) {
        return kAp2Gamma * std::log2(r + kAp2Beta) + kAp2Delta;
    }
    return kAp2C * (r - kAp2R0) * (r - kAp2R0);
}

// ---- Insta360 I-Log (see Transfer.h; the white paper's June 2026 curves) ----
namespace {
constexpr float kInstaToeCut = 0.154402f;    // toe top, encoded
constexpr float kInstaToeBlack = 0.09055934f; // 0% anchor (code 93 of 1023)
constexpr float kInstaToeSlope = 5.77837328f;
constexpr float kInstaLogAnchor = 0.623992f;
constexpr float kInstaLogSpan = 0.280055f;
constexpr float kInstaLogOffset = 0.01f;
} // namespace

float instaLogToLinear(float y) {
    if (y < kInstaToeCut) {
        return (y - kInstaToeBlack) / kInstaToeSlope;
    }
    return std::pow(10.0f, (y - kInstaLogAnchor) / kInstaLogSpan) - kInstaLogOffset;
}

float linearToInstaLog(float x) {
    // The inverse of the two pieces: the toe's line, else the log segment.
    if (x <= (kInstaToeCut - kInstaToeBlack) / kInstaToeSlope) {
        return x * kInstaToeSlope + kInstaToeBlack;
    }
    return kInstaLogSpan * std::log10(x + kInstaLogOffset) + kInstaLogAnchor;
}

// ---- GoPro GP-Log2 (GoPro Labs' white paper: log base 600) ----
namespace {
constexpr float kGp2Base = 600.0f;
constexpr float kGp2Grey = 0.0517f;   // 18% grey in log units
constexpr float kGp2SceneGrey = 0.18f;
} // namespace

float gpLog2ToLinear(float v) {
    const float l = (std::pow(kGp2Base, v) - 1.0f) / (kGp2Base - 1.0f);
    return l * (kGp2SceneGrey / kGp2Grey);
}

float linearToGpLog2(float scene) {
    const float l = scene * (kGp2Grey / kGp2SceneGrey);
    return std::log(l * (kGp2Base - 1.0f) + 1.0f) / std::log(kGp2Base);
}

float linearToRec709(float lin) {
    if (lin < 0.018f) return 4.5f * lin;
    return 1.099f * std::pow(lin, 0.45f) - 0.099f;
}

// ---- MCRAW neutral develop proxy transfer (see Transfer.h) -----------
namespace {
// Version 1 constants: the toe covers [0, kCutLin] linear -> [0, kCutCode];
// the log segment above it never saturates.
constexpr float kMcrawProxyLinRef = 15.0f;  // log segment's reference span (lin 16 -> code 1)
constexpr float kMcrawProxyCutLin = 1.0f;   // toe top, linear
constexpr float kMcrawProxyCutCode = 0.5f;  // toe top, code
constexpr float kMcrawProxyLogSlope = 0.5f; // per log2 step (lin 1 -> 0.5; lin 16 -> 1.0)
} // namespace

float mcrawProxyTransferVersion() { return 1.0f; }

float linearToMcrawProxy(float lin) {
    if (!(lin > 0.0f)) return 0.0f; // negatives and NaN code to black (the miLog kR0 mirror)
    if (lin <= kMcrawProxyCutLin) {
        return std::sqrt(lin / kMcrawProxyCutLin) * kMcrawProxyCutCode;
    }
    return kMcrawProxyCutCode +
           kMcrawProxyLogSlope * std::log2(1.0f + (lin - kMcrawProxyCutLin) / kMcrawProxyLinRef);
}

float mcrawProxyToLinear(float code) {
    if (code <= 0.0f) return 0.0f;
    if (code <= kMcrawProxyCutCode) {
        // Exact inverse of the toe: (code / kCutCode)^2 * kCutLin.
        const float t = code / kMcrawProxyCutCode;
        return t * t * kMcrawProxyCutLin;
    }
    // Exact inverse of the log segment; code > 1 decodes ABOVE linear 16
    // (the encoder clamped at encode time — the decode never invents a cap).
    const float s = (code - kMcrawProxyCutCode) / kMcrawProxyLogSlope;
    return kMcrawProxyCutLin + kMcrawProxyLinRef * (std::pow(2.0f, s) - 1.0f);
}

// YCbCr -> RGB. The coefficients are the matrix's (Kr, Kb) standard forms:
//   BT.601 (JFIF-style) Kr .299  Kb .114   -> 1.402 / .344136 / .714136 / 1.772
//   BT.709            Kr .2126 Kb .0722  -> 1.5748 / .187324 / .468124 / 1.8556
//   BT.2020 NCL       Kr .2627 Kb .0593  -> 1.4746 / .164553 / .571353 / 1.8814
// y/u/v arrive as raw CODE values (8..16-bit); offsets and ranges are the
// frame's own (limited: 16/128 with 219/224 scaled to the depth; full: 0/
// 2^(bd-1) with 2^bd-1). With limited 8-bit the float arithmetic is the
// pre-E0 expression exactly, so legacy frames stay bit-identical.
namespace {
struct YuvCoeffs { float rV, gU, gV, bU; };
const YuvCoeffs kCoeff601  = {1.402f,  0.344136f, 0.714136f, 1.772f};
const YuvCoeffs kCoeff709  = {1.5748f, 0.187324f, 0.468124f, 1.8556f};
const YuvCoeffs kCoeff2020 = {1.4746f, 0.164553f, 0.571353f, 1.8814f};

struct YuvRange { float offY, rangeY, offC, rangeC; };

YuvRange rangeFor(int bitDepth, bool fullRange) {
    const float scale = static_cast<float>(1 << (bitDepth - 8));
    if (fullRange) {
        const float maxCode = static_cast<float>((1 << bitDepth) - 1);
        return {0.0f, maxCode, 128.0f * scale, maxCode};
    }
    return {16.0f * scale, 219.0f * scale, 128.0f * scale, 224.0f * scale};
}

void yuvToRgb(const YuvCoeffs& k, const YuvRange& rg, float y, float u, float v,
              float& r, float& g, float& b) {
    const float yc = (y - rg.offY) / rg.rangeY;
    const float cb = (u - rg.offC) / rg.rangeC;
    const float cr = (v - rg.offC) / rg.rangeC;
    r = yc                + k.rV * cr;
    g = yc - k.gU * cb - k.gV * cr;
    b = yc + k.bU * cb;
}

// One sample's CODE value: a byte (8-bit) or the high bits of a 16-bit LE
// word (P010-style MSB alignment).
inline float sampleAt(const std::vector<uint8_t>& buf, size_t byteIndex, bool wide, int shift) {
    if (!wide) return static_cast<float>(buf[byteIndex]);
    const unsigned word = static_cast<unsigned>(buf[byteIndex]) |
                          (static_cast<unsigned>(buf[byteIndex + 1]) << 8);
    return static_cast<float>(word >> shift);
}

} // namespace

// ---- BUG-03: the BT.2100 HDR input curves -----------------------------------
//
// PQ (ST.2084): the EOTF inverse — code 0..1 -> absolute nits — normalized
// into the working space at 1.0 = 203 nit BT.2408 reference white, so the
// working-space headroom above 1.0 carries the clip's real HDR range. The
// constants are BT.2100 Table 5 verbatim (the app's Kotlin reference
// Bt2100Pq carries the same). HLG (ARIB STD-B67): the inverse OETF —
// signal 0..1 -> scene light 0..1 (scene-referred; the BC-2115 OOTF belongs
// to the display leg, NOT the decode, so it is not applied here — the
// morning device tour will see an HLG clip's look and that is expected).
// Both clamp negative/NaN input to 0 (never a NaN out).
namespace {
// ST.2084 (BT.2100 Table 5), float precision.
constexpr float kPqM1 = 2610.0f / 16384.0f;
constexpr float kPqM2 = 2523.0f / 32.0f;
constexpr float kPqC1 = 3424.0f / 4096.0f;
constexpr float kPqC2 = 2413.0f / 128.0f;
constexpr float kPqC3 = 2392.0f / 128.0f;
// ARIB STD-B67 (BT.2100 Table 5), float precision.
constexpr float kHlgA = 0.17883277f;
constexpr float kHlgB = 0.28466892f;
constexpr float kHlgC = 0.55991073f;
} // namespace

// PQ code -> nits (the EOTF inverse's raw output, before the working-space
// scale). Public: the GPU shader and the tests mirror this math.
float pqDecodeNits(float code) {
    if (!(code >= 0.0f)) return 0.0f; // negative or NaN clamps to black
    if (code > 1.0f) code = 1.0f;
    const float nm = std::pow(code, 1.0f / kPqM2);
    const float num = nm - kPqC1;
    const float den = kPqC2 - kPqC3 * nm;
    // num < 0 (code below black) clamps to 0 nits; den stays positive on
    // the whole [0,1] domain (kPqC2/kPqC3 ~ 1.0096 > nm's ceiling 1.0),
    // the guard is defensive.
    if (num <= 0.0f || den <= 0.0f) return 0.0f;
    return 10000.0f * std::pow(num / den, 1.0f / kPqM1);
}

// HLG signal -> scene light (the inverse OETF, no OOTF — see above).
// Public: the GPU shader and the tests mirror this math.
float hlgDecodeScene(float signal) {
    if (!(signal >= 0.0f)) return 0.0f; // negative or NaN clamps to black
    if (signal > 1.0f) signal = 1.0f;
    if (signal < 0.5f) return signal * signal / 3.0f;
    return (std::exp((signal - kHlgC) / kHlgA) + kHlgB) / 12.0f;
}

float decodeEncodedTransfer(float x, EncodedTransfer t) {
    switch (t) {
        case EncodedTransfer::MiLog:  return miLogToLinear(x);
        case EncodedTransfer::Rec709: return decodeTransfer(x, TransferId::Rec709OETF);
        case EncodedTransfer::Srgb:   return decodeTransfer(x, TransferId::Srgb);
        case EncodedTransfer::Linear: return x;
        case EncodedTransfer::McrawProxy: return mcrawProxyToLinear(x);
        // A2 (12-parity): the Raw Log / Bypass input choice — the sample code
        // IS the working-space value; every later stage (the grade, the user's
        // own LUT/node CST, the tail) sees the flat log picture.
        case EncodedTransfer::MiLogBypass: return x;
        // F-03 Group 1: the two phone-log curves' encoded entrances.
        case EncodedTransfer::SamsungLog: return samsungLogToLinear(x);
        case EncodedTransfer::AppleLog2: return appleLog2ToLinear(x);
        // BUG-03: PQ -> nits scaled by 203 (1.0 = BT.2408 reference white);
        // HLG -> scene light as-is (1.0 = 1.0).
        case EncodedTransfer::Pq: return pqDecodeNits(x) / 203.0f;
        case EncodedTransfer::Hlg: return hlgDecodeScene(x);
        // (2026-12-05) the two new phone/action-cam log entrances.
        case EncodedTransfer::InstaLog: return instaLogToLinear(x);
        case EncodedTransfer::GpLog2: return gpLog2ToLinear(x);
    }
    return miLogToLinear(x);
}

// Noise reduction (DN-01..DN-08, spatial half), detail controls (COL-15)
// and tonemapping (COL-16), shared with the MCRAW path. All genuinely apply
// to a decoded, linearized encoded frame: denoise is a spatial operator on
// the developed RGB (the codec's noise lives in those pixels exactly like
// sensor noise lives in the MCRAW path — and the detail stages below would
// amplify it otherwise), sharpness/detail are spatial operators too (they
// do not care where the pixels came from), and tonemapping compresses the
// linear scene range the Mi-Log decode produced. The implementations live
// in Develop.cpp (denoiseChroma / denoiseLuma / unsharpLuma / tonemapFrame);
// see Develop.h for the full DN-01..08/COL-15/COL-16 record (radii, sigma_r,
// amount mapping, ACES/AgX versions, working space, target display).
namespace {
void encodedDenoiseStages(ImageF& img, const Grade& grade) {
    // Same guards and strength clamps as developCpu stages 7-8.
    if (grade.chromaDenoise != 0.0f)
        denoiseChroma(img, std::min(std::max(grade.chromaDenoise, 0.0f), 100.0f) / 100.0f);
    if (grade.noiseReduction != 0.0f)
        denoiseLuma(img, std::min(std::max(grade.noiseReduction, 0.0f), 100.0f) / 100.0f);
    if (grade.glitterSuppress)
        suppressGlitter(img);
}

void encodedDetailStages(ImageF& img, const Grade& grade) {
    if (grade.sharpness != 0.0f) {
        const float amount =
            std::min(std::max(0.5f * (grade.sharpness / 100.0f), -0.5f), 0.5f);
        unsharpLuma(img, 1.5f, amount);
    }
    if (grade.detail != 0.0f) {
        const float amount =
            std::min(std::max(0.5f * (grade.detail / 100.0f), -0.5f), 0.5f);
        unsharpLuma(img, 0.75f, amount);
    }
}

// The tonemap + LUT pair of developCpu stages 23/24, routed through
// applyManagedLutStage (rawedit/Color.h) so both pipelines stay in
// lockstep: with binding == nullptr (every existing call site and every
// pre-management record) the router runs the legacy pair verbatim —
// tonemapFrame then applyLut, byte-identical to the old sequence.
void encodedRenderStage(ImageF& img, const Grade& grade,
                        const Lut* lut, const CompiledLutBinding* binding) {
    applyManagedLutStage(img, lut, binding, grade.tonemap, grade.lutStrength);
}
} // namespace

// 12-parity (night 2026-11-28): whether this frame's develop runs the
// developCpu Stage 9-20 tone/color band. The ENCODED kinds (MiLog/Rec709/
// Srgb/Linear) keep the old contract — their grading is the per-pixel
// WB/exposure loop plus the node chain (EncodedToneBridge, the owner's
// 2026-11-25 decision) — so the band stays off for them, byte-identical to
// the pre-parity develop. A McrawProxy-tagged frame (an MCRAW clip's
// neutral develop proxy) is a DIFFERENT source: its play path is the
// app's OWN neutral develop re-decoded, and the original's session runs
// the FULL developCpu band, so the proxy path must too or every tone
// slider (Shadows/Highlights/Black/White/Midtones/Contrast/Saturation/
// wheels/split) shows only on Pause (the original) and never on Play
// (the proxy) — the owner's parity finding. Pure; JVM/core-pinned by
// test_transfer's mcraw_proxy cases.
bool encodedRunsToneBand(const YuvFrame& frame) {
    return frame.transfer == EncodedTransfer::McrawProxy;
}

ImageF developEncoded(const YuvFrame& frame, const Grade& grade, bool isBt709, const Lut* lut, const CompiledLutBinding* binding) {
    ImageF out;
    out.w = frame.width;
    out.h = frame.height;
    out.rgb.assign(static_cast<size_t>(out.w) * out.h * 3, 0.0f);
    if (frame.width == 0 || frame.height == 0) return out;

    const bool wide = frame.bitDepth > 8;
    const int bps = wide ? 2 : 1;                       // bytes per sample
    const int shift = wide ? (16 - frame.bitDepth) : 0; // MSB-aligned words
    const size_t cw = (static_cast<size_t>(frame.width) + 1) / 2;
    const int stride = frame.stride > 0 ? frame.stride
                                        : static_cast<int>(frame.width) * bps;
    const int uvStride = frame.uvStride > 0
        ? frame.uvStride
        : static_cast<int>(cw) * (frame.semiPlanar ? 2 : 1) * bps;

    const YuvRange range = rangeFor(wide ? frame.bitDepth : 8, frame.fullRange);
    const YuvCoeffs* coeffs = &kCoeff709;
    switch (frame.matrix) {
        case YuvMatrix::BT601:  coeffs = &kCoeff601; break;
        case YuvMatrix::BT709:  coeffs = &kCoeff709; break;
        case YuvMatrix::BT2020: coeffs = &kCoeff2020; break;
        case YuvMatrix::FromFlag: coeffs = isBt709 ? &kCoeff709 : &kCoeff601; break;
    }

    // BT.2020 -> Rec.709 working space, in linear light after the transfer
    // decode (the plan order YcbcrToRgb -> DecodeTransfer -> GamutToWorking).
    // F-03 Group 1: AppleWideGamut folds the same way — the same
    // gamutToGamut dataset Color.cpp pins (kPAppleWg), so the [R-T1] rule
    // (curve and gamut are separate fields, the fold happens once, after
    // the curve) holds for every encoded gamut.
    const bool gamut = frame.primaries == EncodedPrimaries::BT2020 ||
                       frame.primaries == EncodedPrimaries::AppleWideGamut;
    float gm[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    if (gamut) {
        const GamutId from = frame.primaries == EncodedPrimaries::AppleWideGamut
            ? GamutId::AppleWideGamut
            : GamutId::Rec2020;
        gamutToGamut(from, GamutId::Rec709, gm);
    }

    // WB/temp/tint gains: as-shot neutral gains plus the temp/tint offsets,
    // matching the Grade semantics of the MCRAW path (gains >= 1 scale the
    // channel; exposure is applied as 2^ev in the per-pixel loop below).
    float gains[3] = {1.0f, 1.0f, 1.0f};
    // temp/tint: +100 temp warms (R up, B down); +100 tint magenta (R/B up,
    // G down). Range in Grade is unbounded; the UI clamps.
    const float t = grade.tempK - 5600.0f;
    const float ti = grade.tint;
    gains[0] = 1.0f + t * 0.002f + ti * 0.002f;
    gains[1] = 1.0f - ti * 0.002f;
    gains[2] = 1.0f - t * 0.002f + ti * 0.002f;
    const float exposure = std::pow(2.0f, grade.exposureEv);

    for (size_t row = 0; row < out.h; ++row) {
        const size_t uvRow = row / 2;
        for (size_t col = 0; col < out.w; ++col) {
            const size_t uvCol = col / 2;
            const float yv = sampleAt(frame.y, row * stride + col * bps, wide, shift);
            float u = range.offC, v = range.offC;
            if (frame.semiPlanar) {
                const size_t at = uvRow * uvStride + uvCol * 2 * bps;
                u = sampleAt(frame.u, at, wide, shift);
                v = sampleAt(frame.u, at + bps, wide, shift);
            } else {
                const size_t at = uvRow * uvStride + uvCol * bps;
                u = sampleAt(frame.u, at, wide, shift);
                v = sampleAt(frame.v, at, wide, shift);
            }
            float r, g, b;
            yuvToRgb(*coeffs, range, yv, u, v, r, g, b);
            // Transfer decode per channel (Mi-Log unless the frame says otherwise).
            r = decodeEncodedTransfer(r, frame.transfer);
            g = decodeEncodedTransfer(g, frame.transfer);
            b = decodeEncodedTransfer(b, frame.transfer);
            if (gamut) {
                const float rr = gm[0] * r + gm[1] * g + gm[2] * b;
                const float gg = gm[3] * r + gm[4] * g + gm[5] * b;
                const float bb = gm[6] * r + gm[7] * g + gm[8] * b;
                r = rr; g = gg; b = bb;
            }
            // Grade: WB/temp/tint gains then exposure.
            r = r * gains[0] * exposure;
            g = g * gains[1] * exposure;
            b = b * gains[2] * exposure;
            float* px = &out.rgb[(row * out.w + col) * 3];
            px[0] = r;
            px[1] = g;
            px[2] = b;
        }
    }

    // ---- Noise reduction (DN-01..08), detail (COL-15), tonemap (COL-16),
    // LUT (COL-07). ----
    // The same stages 7-8 and 21-24 the MCRAW path runs, on the decoded and
    // graded RGB: chroma denoise (radius 2 px) and luma denoise (3x3
    // bilateral) FIRST — before the sharpening stages amplify what noise
    // survives — then sharpness (radius 1.5 px) and detail (radius 0.75 px)
    // as luminance-only unsharp masks, then the optional ACES/AgX tonemap,
    // then the optional .cube LUT. All genuinely apply to an encoded clip:
    // its pixels are ordinary linear RGB once the Mi-Log decode and grade
    // have run. The tone-band color stages (9-20: black/white point,
    // shadows/midtones/highlights, wheel, split tone, saturation) stay
    // MCRAW-only — the encoded path's per-pixel WB/exposure loop covers its
    // grading needs, so the wheel/split fields travel in Grade for
    // signature parity and are ignored here. Neutral grades skip every
    // stage (exact passthrough, the old look).
    //
    // 12-parity (night 2026-11-28): a McrawProxy-tagged frame (an MCRAW
    // clip's neutral develop proxy) breaks that MCRAW-only rule, and ONLY
    // that tag: its pixels are the app's OWN neutral develop re-decoded,
    // and the original clip's session runs the full developCpu band — so
    // the proxy's play path runs the SAME band (applyToneColorStagesCpu,
    // the developCpu body's own extracted function — SHARED, never a
    // re-implementation) at the SAME position (after the denoise stages,
    // before the detail stages, developCpu's own order). The bridge tail
    // (jni nativeEncodedDevelop / the GPU POST pass) applies the same
    // band for the transfer, and the jni YUV doors stop zeroing the tone
    // fields for it, so preview (CPU + GPU), proxy playback and export see
    // ONE shape. Every other transfer's develop is bit-identical to the
    // pre-parity code: the band call is gated on the tag and the encoded
    // kinds never carry it.
    //
    // DOUBLE-APPLICATION GUARD: the band's stages 14/16/17 (exposure,
    // temp, tint) are ALREADY applied — in THIS function's per-pixel loop
    // above (gains * exposure), exactly the same fields the GPU's YUV
    // pass applies for the jni doors — so the band copy neutralizes all
    // three (stage 14 via exposureEv 0, stages 16/17 via asShot true,
    // their own guard). The remaining band stages (9-13, 15, 18, 19, 20)
    // then run on the already-WB'd, already-exposed pixels, the order the
    // original's developCpu sees them in. The GPU POST pass reaches the
    // same shape natively: the jni doors pin g.exposureEv = 0 and
    // g.asShot = true for EVERY transfer, so the shader's stage 14 and
    // its 16/17 gate are no-ops there too.
    encodedDenoiseStages(out, grade);
    if (encodedRunsToneBand(frame)) {
        Grade bandGrade = grade;
        bandGrade.exposureEv = 0.0f; // applied in the per-pixel loop above
        bandGrade.asShot = true;     // the WB gains above are the applied WB
        applyToneColorStagesCpu(out, bandGrade);
    }
    encodedDetailStages(out, grade);
    encodedRenderStage(out, grade, lut, binding);

    return out;
}

// A7 night 2026-11-26: the striped emit plan (see Transfer.h). Row counts
// are floored to even (the chroma phase — an odd boundary would shift the
// chroma by one row) with a floor of 2; the ranges tile [0, height) exactly.
std::vector<std::pair<uint32_t, uint32_t>> planEncodedStripes(uint32_t height, uint32_t stripeRows) {
    std::vector<std::pair<uint32_t, uint32_t>> out;
    if (height == 0)
        return out;
    uint32_t rows = stripeRows & ~1u;
    if (rows < 2)
        rows = 2;
    for (uint32_t y0 = 0; y0 < height; y0 += rows)
        out.emplace_back(y0, std::min(y0 + rows, height));
    return out;
}

} // namespace rawedit
