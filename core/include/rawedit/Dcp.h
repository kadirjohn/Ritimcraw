// rawedit DCP camera profiles — parse + colour solve (feature-expansion
// WP 6.1, docs/FEATURE_EXPANSION_PLAN.md §4 Faz 6, decision D8).
//
// A DNG camera profile (.dcp: "IIRC" header, one IFD) or the colour tags of
// a DNG IFD0 are parsed into DcpProfile. solveDcp resolves one white point
// (as-shot neutral, xy, or temperature/tint) into everything a develop pass
// needs: camera RGB -> XYZ D50 (white balance included), the illuminant-
// weighted HueSatMap, optional LookTable / ToneCurve and the exposure gain.
//
// The math follows the reference DNG SDK 1.7.1 (dng_color_spec,
// dng_temperature, dng_xy_coord, dng_reference): Robertson isotherms with
// tint scale -3000, 2-illuminant inverse-CCT weights clamped at the ends,
// the 3-illuminant (tint/200, min(1500/T, 1)) distance weights with
// SmoothStep and 0.02 suppression, NeutralToXY (30 passes, 1e-7, averaged
// on oscillation), the ForwardMatrix path and the Bradford fallback. All
// solver math runs in double; the pieces are exposed so the WP 6.2 golden
// comparison can check each intermediate value.
//
// Processing order (D8, scene-referred) for the later Develop wiring:
// camera -> XYZ D50 -> linear ProPhoto -> HueSatMap -> x exposureGain ->
// [LookTable] -> [ToneCurve] -> ProPhoto -> XYZ D50 -> Bradford D50->D65 ->
// working gamut. Nothing here is wired into Develop yet (WP 6.3 / 6.4).
//
// Known deviations from the SDK (overrange-preserving, scene-referred):
//   * applyHueSatMapProPhoto keeps V > 1 (the SDK pins V to [0, 1]); the
//     table is looked up at min(V, 1) and ValueScale multiplies linearly
//     above 1. Pixels with V <= 0 pass through unchanged.
//   * sRGB-encoded V uses the exact sRGB curve, not a 4096-entry table.
//   * applyRgbTone clamps its input to [0, 1] (the tone curve is a display
//     curve; it is opt-in).
// Not applied (flagged in `unsupported`, never a parse failure):
// RGBTables, ProfileGainTableMap, ProfileGainTableMap2, HDR overrange
// profiles (ProfileDynamicRange = HDR).

#pragma once

#include <cstddef>
#include <cstdint>
#include <map>
#include <string>
#include <vector>

#include <rawedit/Result.h>
#include <rawedit/Source.h>

namespace rawedit {

// ---- Minimal TIFF IFD reader (shared with the DNG input path, WP 7.2) ----

enum : uint16_t {
    kTiffTypeByte = 1,
    kTiffTypeAscii = 2,
    kTiffTypeShort = 3,
    kTiffTypeLong = 4,
    kTiffTypeRational = 5,
    kTiffTypeSByte = 6,
    kTiffTypeUndefined = 7,
    kTiffTypeSShort = 8,
    kTiffTypeSLong = 9,
    kTiffTypeSRational = 10,
    kTiffTypeFloat = 11,
    kTiffTypeDouble = 12,
    kTiffTypeIfd = 13,
};

size_t tiffTypeBytes(uint16_t type); // 0 for an unknown type

struct TiffEntry {
    uint16_t type = 0;
    uint32_t count = 0;
    std::vector<uint8_t> raw; // value bytes, still in the file byte order
};

struct TiffIfd {
    bool bigEndian = false;
    std::map<uint16_t, TiffEntry> entries;
    uint32_t nextIfdOffset = 0;

    const TiffEntry* find(uint16_t tag) const;
    bool has(uint16_t tag) const { return find(tag) != nullptr; }
    // Typed reads; false when the tag is absent or not numeric/ASCII.
    // Every numeric type (BYTE..DOUBLE, rationals as n/d) reads as double.
    bool numbers(uint16_t tag, std::vector<double>& out) const;
    bool number(uint16_t tag, double& out) const; // first value
    bool text(uint16_t tag, std::string& out) const;
    uint16_t u16(const uint8_t* p) const;
    uint32_t u32(const uint8_t* p) const;
};

struct TiffHeader {
    bool bigEndian = false;
    uint16_t magic = 0; // 42 TIFF/DNG, 0x4352 DCP
    uint32_t ifd0Offset = 0;
};

Result<TiffHeader> readTiffHeader(const uint8_t* bytes, size_t size);
// Reads one IFD at `offset`; values that live outside the entry are copied
// in. Never reads out of range (Truncated / BadHeader on a bad offset).
Result<TiffIfd> readTiffIfd(const uint8_t* bytes, size_t size, uint32_t offset,
                            bool bigEndian);

// ---- DCP tags (DNG 1.7.1 numbering) ----

namespace dcp_tag {
enum : uint16_t {
    UniqueCameraModel = 50708,
    ColorMatrix1 = 50721,
    ColorMatrix2 = 50722,
    CalibrationIlluminant1 = 50778,
    CalibrationIlluminant2 = 50779,
    ProfileCalibrationSignature = 50932,
    ProfileName = 50936,
    ProfileHueSatMapDims = 50937,
    ProfileHueSatMapData1 = 50938,
    ProfileHueSatMapData2 = 50939,
    ProfileToneCurve = 50940,
    ProfileEmbedPolicy = 50941,
    ProfileCopyright = 50942,
    ForwardMatrix1 = 50964,
    ForwardMatrix2 = 50965,
    ProfileLookTableDims = 50981,
    ProfileLookTableData = 50982,
    ProfileHueSatMapEncoding = 51107,
    ProfileLookTableEncoding = 51108,
    BaselineExposureOffset = 51109,
    DefaultBlackRender = 51110,
    ProfileGainTableMap = 52525,
    CalibrationIlluminant3 = 52529,
    ColorMatrix3 = 52531,
    ForwardMatrix3 = 52532,
    IlluminantData1 = 52533,
    IlluminantData2 = 52534,
    IlluminantData3 = 52535,
    ProfileHueSatMapData3 = 52537,
    RGBTables = 52543,
    ProfileGainTableMap2 = 52544,
    ProfileDynamicRange = 52551,
};
} // namespace dcp_tag

// `unsupported` bits.
enum : uint32_t {
    kDcpUnsupportedRgbTables = 1u << 0,
    kDcpUnsupportedPgtm = 1u << 1,
    kDcpUnsupportedPgtm2 = 1u << 2,
    kDcpUnsupportedHdrOverrange = 1u << 3,
};

// EXIF LightSource code for a custom (IlluminantData) illuminant.
constexpr int kDcpIlluminantOther = 255;

// ---- Profile ----

struct HsvTable { // DNG ProfileHueSatMap / ProfileLookTable
    int hueDiv = 0, satDiv = 0, valDiv = 1;
    int encoding = 0; // 0 linear, 1 sRGB (V axis)
    // Per entry {hueShiftDeg, satScale, valScale}; spec order (outer:
    // value, middle: hue, inner: saturation).
    std::vector<float> data;
    bool empty() const { return hueDiv == 0; }
};

struct DcpIlluminant { // CalibrationIlluminantN + IlluminantDataN
    int code = 0;
    float customXy[2] = {0, 0};
    bool custom = false;
};

struct DcpProfile {
    std::string name, copyright, calibrationSignature, uniqueCameraModel;
    int embedPolicy = 0, defaultBlackRender = 0;
    int illuminantCount = 0; // 1, 2 or 3
    DcpIlluminant illuminant[3];
    float colorMatrix[3][9] = {};   // XYZ -> camera, row-major
    bool hasForward = false;
    float forwardMatrix[3][9] = {}; // white-balanced camera -> XYZ D50
    HsvTable hueSat[3];
    HsvTable look;
    std::vector<float> toneCurve; // (x, y) pairs
    float baselineExposureOffset = 0.0f;
    uint32_t unsupported = 0; // kDcpUnsupported* bits
};

// "IIRC" (or "MMCR") header + IFD0.
Result<DcpProfile> parseDcp(const uint8_t* bytes, size_t size);
// The colour tags of a DNG IFD0 (same tag set; F6 embedded profiles).
Result<DcpProfile> profileFromDngIfd(const TiffIfd& ifd0);

// ---- Solve ----

struct WhiteSpec {
    enum class Kind { AsShotNeutral, Xy, TempTint } kind = Kind::AsShotNeutral;
    float neutral[3] = {0, 0, 0}; // AsShotNeutral; all 0 = RawMeta::asShotNeutral
    float xy[2] = {0, 0};
    float tempK = 5000.0f, tint = 0.0f;
};

struct DcpOptions {
    bool useLook = false, useTone = false, useExposureOffset = true;
};

struct DcpSolution {
    float xy[2] = {0, 0};
    float cct = 0, tint = 0;
    float weights[3] = {0, 0, 0};
    // Camera RGB (not white-balanced) -> XYZ D50, row-major, white balance
    // included: Develop must NOT divide by asShotNeutral again.
    float cameraToXyzD50[9] = {};
    HsvTable hueSat;            // illuminant-weighted single table
    HsvTable look;              // copy of the profile LookTable when useLook (else empty)
    std::vector<float> toneLut; // kDcpToneLutSize samples at i/(size-1) when useTone
    float exposureGain = 1.0f;  // 2^BaselineExposureOffset when enabled
    uint32_t unsupported = 0;
};

constexpr size_t kDcpToneLutSize = 4097; // SDK dng_1d_table: 4096 steps + end

Result<DcpSolution> solveDcp(const DcpProfile&, const RawMeta& meta, const WhiteSpec&,
                             const DcpOptions&);

// In place, interleaved RGB linear ProPhoto (RefBaselineHueSatMap).
void applyHueSatMapProPhoto(const HsvTable&, float* rgbLinearProPhoto, size_t pixelCount);
// In place, interleaved RGB (RefBaselineRGBTone); toneLut sampled at
// i/(size-1) over [0, 1].
void applyRgbTone(const std::vector<float>& toneLut, float* rgb, size_t pixelCount);

// ---- Exposed pieces (tests, WP 6.2 golden comparison) ----

struct DcpXy {
    double x = 0, y = 0;
};
constexpr DcpXy kDcpD50Xy{0.3457, 0.3585};

// dng_temperature: xy <-> (CCT K, tint).
void dcpXyToTempTint(DcpXy xy, double& tempK, double& tint);
DcpXy dcpTempTintToXy(double tempK, double tint);
// Calibration temperature of an illuminant (0 = unknown) and its xy.
double dcpIlluminantTemperature(const DcpIlluminant&);
DcpXy dcpIlluminantXy(const DcpIlluminant&);
// Illuminant weights for a white point (1/2/3 illuminants).
void dcpIlluminantWeights(const DcpProfile&, DcpXy white, double w[3]);
// The weighted XYZ -> camera matrix for a white point (SDK FindXYZtoCamera).
void dcpXyzToCamera(const DcpProfile&, DcpXy white, double out[9]);
// SDK NeutralToXY.
DcpXy dcpNeutralToXy(const DcpProfile&, const double neutral[3]);

} // namespace rawedit
