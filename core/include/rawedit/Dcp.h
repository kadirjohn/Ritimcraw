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
// working gamut. WP 6.3 wires this into developCpu (DcpRenderParams /
// DcpRenderCache below, Grade::dcp); the GPU twin is WP 6.4.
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
#include <list>
#include <map>
#include <memory>
#include <mutex>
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

// ---- Develop render params (WP 6.3, CPU develop path) ----
//
// What developCpu needs from one solved profile: the solve folded into the
// two matrices the stage-5/6 replacement runs, plus the tables. Built once
// per (profile, white, options) by DcpRenderCache and handed to developCpu
// through Grade::dcp (nullptr = today's camera-matrix path, byte-identical).
//
// Per pixel, on demosaiced camera RGB (NOT white-balanced; highlight
// reconstruction already ran in camera RGB):
//   ProPhoto = cameraToProPhoto * camera      (WB included)
//   HueSatMap -> x exposureGain -> [LookTable] -> [ToneCurve]
//   working  = proPhotoToWorking * ProPhoto   (ProPhoto -> XYZ D50 ->
//              Bradford D50->D65 -> linear Rec.709, the develop working
//              space stage 6 has always produced)
// The user temperature/tint (develop stages 16-17) are skipped while a DCP
// is active: the user's white goes into the solve as WhiteSpec::TempTint
// (dcpWhiteForGrade) so the profile's white balance is the DNG one.
struct DcpRenderParams {
    float cameraToProPhoto[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};  // row-major
    float proPhotoToWorking[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1}; // row-major
    HsvTable hueSat;
    HsvTable look;              // empty unless DcpOptions::useLook
    std::vector<float> toneLut; // empty unless DcpOptions::useTone
    float exposureGain = 1.0f;
    // The solved white (for UI readback) and the profile's unsupported bits.
    float xy[2] = {0, 0};
    float cct = 0, tint = 0;
    uint32_t unsupported = 0;
};

// The SDK ProPhoto (ROMM) RGB -> XYZ D50 matrix (dng_space_ProPhoto).
extern const float kDcpProPhotoToXyzD50[9];

// Folds a solution into render params (ProPhoto and working-space matrices
// computed in double, stored as float).
DcpRenderParams makeDcpRenderParams(const DcpSolution&);

// In place, interleaved RGB: camera RGB -> working space through the chain
// above. `cameraToProPhoto` overrides params.cameraToProPhoto when non-null
// (developCpu passes a column-scaled copy when highlight recovery already
// divided the image by the as-shot neutral).
void applyDcpCameraToWorking(const DcpRenderParams&, float* rgb, size_t pixelCount,
                             const float* cameraToProPhoto = nullptr);

// The develop grade's white for the solver: as-shot -> AsShotNeutral (the
// clip's neutral); manual -> TempTint with the grade's temperature and the
// grade tint negated (Grade tint + = green, DNG tint + = magenta; the
// slider's +-100 maps 1:1 onto DNG tint units).
WhiteSpec dcpWhiteForGrade(bool asShot, float tempK, float tint);

// Solve-once cache. Key: (profileId, white, options) with the white rounded
// before the solve — temperature to 1 K and tint to 0.1 (TempTint), neutral
// and xy to 1e-6 — so every white inside one bucket renders identically
// whichever one filled it. Small LRU, thread-safe; the returned params stay
// valid while the caller holds the pointer.
class DcpRenderCache {
public:
    explicit DcpRenderCache(size_t capacity = 8) : capacity_(capacity ? capacity : 1) {}
    Result<std::shared_ptr<const DcpRenderParams>> get(const std::string& profileId,
                                                       const DcpProfile& profile,
                                                       const RawMeta& meta,
                                                       const WhiteSpec& white,
                                                       const DcpOptions& options);
    size_t size() const;
    void clear();

private:
    struct Key {
        std::string profileId;
        int kind = 0;
        long long a = 0, b = 0, c = 0;
        unsigned options = 0;
        bool operator==(const Key& o) const {
            return kind == o.kind && a == o.a && b == o.b && c == o.c &&
                   options == o.options && profileId == o.profileId;
        }
    };
    size_t capacity_;
    mutable std::mutex mutex_;
    std::list<std::pair<Key, std::shared_ptr<const DcpRenderParams>>> entries_; // MRU first
};

// ---- GPU texture layout (WP 6.4, the GPU develop twin) ----
//
// The ONE source of the texture-coordinate constants. The GLSL DCP block
// (app GlesShaderSources.kt, DCP_* constants) prints the same values and
// the app test DcpShaderTest reads these three lines to lock them; the
// native uploads (GpuDevelopPipeline) pack with the functions below.
//
// HSV tables (HueSatMap, LookTable) ride an RGBA16F 3D texture, texel =
// (hueShiftDeg, satScale, valScale, 0): width hueDiv + kDcpGpuHuePad (the
// hue-0 column copied after the last one, so the hardware trilinear
// crosses the hue wrap seam with no wrap mode), height satDiv, depth
// valDiv (1 when the table has no value axis). GL_LINEAR + CLAMP_TO_EDGE.
// A table position (hS, sS, vS) — applyHueSatMapProPhoto's scaled indices
// — samples at
//   u = (hS + kDcpGpuTexelCenter) / (hueDiv + kDcpGpuHuePad)
//   v = (sS + kDcpGpuTexelCenter) / satDiv
//   w = (vS + kDcpGpuTexelCenter) / valDiv
// i.e. on texel centres, so GL_LINEAR's weights are the CPU's fractions.
constexpr int kDcpGpuHuePad = 1;
constexpr float kDcpGpuTexelCenter = 0.5f;
// The tone LUT (kDcpToneLutSize entries) rides an R32F texture
// kDcpGpuToneRowWidth texels wide, read with texelFetch and interpolated
// in-shader exactly like applyRgbTone: entry i sits at (i % W, i / W).
constexpr int kDcpGpuToneRowWidth = 64;

struct DcpGpuTexture {
    int width = 0, height = 0, depth = 0;
    int channels = 0;          // 4 (HSV tables) or 1 (tone LUT)
    std::vector<float> texels; // x fastest, then y, then z
    bool empty() const { return texels.empty(); }
};

// Empty when applyHueSatMapProPhoto would skip the table (empty, satDiv < 2,
// valDiv < 1, short data).
DcpGpuTexture dcpGpuPackHsvTable(const HsvTable&);
// Empty when applyRgbTone would skip the LUT (fewer than 2 entries).
DcpGpuTexture dcpGpuPackToneLut(const std::vector<float>& toneLut);
// The shader's texture coordinate (the formula above) for HSV h in [0, 6),
// the lookup saturation sLook = min(s, 1) and the lookup value vLook (the
// clamped, possibly sRGB-encoded V) — the CPU reference of the GLSL text.
void dcpGpuHsvCoord(const HsvTable&, float h, float sLook, float vLook, float uvw[3]);

} // namespace rawedit
