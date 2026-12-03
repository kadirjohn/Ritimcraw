// DcpFixtureWriter — synthetic DNG camera profile (.dcp) bytes for desktop
// tests (feature-expansion WP 0.1; consumed by WP 6.1 parseDcp/solveDcp
// tests and the WP 6.2 golden tool). Test code only.
//
// File shape: little-endian "IIRC" header (II + magic 0x4352), one IFD,
// no image data. Every tag is optional except the profile name and
// ColorMatrix1; an absent field writes no tag.
//
// Tag set (DNG 1.7.1 numbering):
//   50708 UniqueCameraModel (ASCII)        50932 ProfileCalibrationSignature
//   50721/50722/52531 ColorMatrix1/2/3     50964/50965/52532 ForwardMatrix1/2/3
//   50778/50779/52529 CalibrationIlluminant1/2/3 (SHORT)
//   52533/52534/52535 IlluminantData1/2/3 (custom illuminant 255 only)
//   50936 ProfileName                      50941 ProfileEmbedPolicy (LONG)
//   50942 ProfileCopyright                 50940 ProfileToneCurve (FLOAT pairs)
//   50937 ProfileHueSatMapDims (LONG x3)   50938/50939/52537 ProfileHueSatMapData1/2/3
//   51107 ProfileHueSatMapEncoding         50981 ProfileLookTableDims
//   50982 ProfileLookTableData             51108 ProfileLookTableEncoding
//   51109 BaselineExposureOffset (SRATIONAL)
//   51110 DefaultBlackRender (LONG)
// Matrices and rationals use denominator 10000 (TiffFixtureBuilder.h), so
// fixture values that are multiples of 1e-4 round-trip exactly.
//
// IlluminantData layout (checked against the reference SDK 1.7.1
// dng_illuminant_data::Get in WP 6.1): UNDEFINED bytes = uint16 kind
// (0 = xy chromaticity) + RATIONAL x + RATIONAL y, no padding, 18 bytes,
// in file byte order.
//
// extraTags lets a test add any tag verbatim (e.g. RGBTables 52543 or
// ProfileGainTableMap 52525 to exercise the "unsupported" warning path).

#pragma once

#include <cstdint>
#include <functional>
#include <string>
#include <vector>

#include "TiffFixtureBuilder.h"

namespace rawedit::testfx {

namespace dcptag {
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
};
} // namespace dcptag

// EXIF LightSource codes used by CalibrationIlluminantN.
enum : uint16_t {
    kIllumStdA = 17,
    kIllumD55 = 20,
    kIllumD65 = 21,
    kIllumD50 = 23,
    kIllumOther = 255, // custom: xy from IlluminantDataN
};

// One HSV table (HueSatMap or LookTable). data holds hueDiv*satDiv*valDiv
// entries of {hueShiftDeg, satScale, valScale}; order outer value, middle
// hue, inner saturation (the DNG spec order).
struct HsvTableSpec {
    int hueDiv = 0, satDiv = 0, valDiv = 1;
    std::vector<float> data;
    bool empty() const { return hueDiv == 0; }
};

// Fills an HSV table from fn(v, h, s, out[3]). Defaults to identity
// ({0, 1, 1}) when fn is empty.
inline HsvTableSpec makeHsvTable(int hueDiv, int satDiv, int valDiv,
                                 const std::function<void(int, int, int, float*)>& fn = {}) {
    HsvTableSpec t;
    t.hueDiv = hueDiv;
    t.satDiv = satDiv;
    t.valDiv = valDiv;
    t.data.reserve(static_cast<size_t>(hueDiv) * satDiv * valDiv * 3);
    for (int v = 0; v < valDiv; ++v) {
        for (int h = 0; h < hueDiv; ++h) {
            for (int s = 0; s < satDiv; ++s) {
                float e[3] = {0.0f, 1.0f, 1.0f};
                if (fn) fn(v, h, s, e);
                t.data.insert(t.data.end(), e, e + 3);
            }
        }
    }
    return t;
}

struct DcpRawTag {
    uint16_t tag = 0;
    uint16_t type = kTiffUndefined;
    uint32_t count = 0;
    std::vector<uint8_t> bytes;
};

struct DcpFixtureSpec {
    std::string profileName = "Ritimcraw Fixture";
    std::string copyright;            // empty = omit
    std::string uniqueCameraModel;    // empty = omit
    std::string calibrationSignature; // empty = omit
    int embedPolicy = -1;             // -1 = omit
    int defaultBlackRender = -1;      // -1 = omit

    int illuminantCount = 2; // 1..3
    uint16_t illuminant[3] = {kIllumStdA, kIllumD65, kIllumD50};
    float customXy[3][2] = {{0, 0}, {0, 0}, {0, 0}}; // used when illuminant == 255
    // XYZ -> camera, row-major 3x3, one per illuminant.
    float colorMatrix[3][9] = {
        {0.8000f, -0.2000f, -0.0500f, -0.4000f, 1.2000f, 0.2000f, -0.0500f, 0.1500f, 0.6000f},
        {0.7000f, -0.1500f, -0.0700f, -0.4500f, 1.2500f, 0.2200f, -0.1000f, 0.2000f, 0.6500f},
        {0.7500f, -0.1800f, -0.0600f, -0.4200f, 1.2200f, 0.2100f, -0.0800f, 0.1800f, 0.6200f},
    };
    bool hasForward = false;
    float forwardMatrix[3][9] = {
        {0.6500f, 0.2500f, 0.0700f, 0.2500f, 0.8000f, -0.0500f, 0.0300f, -0.1500f, 0.9500f},
        {0.6800f, 0.2200f, 0.0700f, 0.2700f, 0.7800f, -0.0500f, 0.0200f, -0.1200f, 0.9300f},
        {0.6600f, 0.2400f, 0.0700f, 0.2600f, 0.7900f, -0.0500f, 0.0250f, -0.1300f, 0.9400f},
    };

    HsvTableSpec hueSat[3];  // empty = omit; all non-empty tables share dims
    int hueSatEncoding = -1; // -1 = omit, 0 linear, 1 sRGB
    HsvTableSpec look;       // empty = omit
    int lookEncoding = -1;

    std::vector<float> toneCurve; // (x, y) pairs; empty = omit
    bool hasBaselineExposureOffset = false;
    float baselineExposureOffset = 0.0f;

    std::vector<DcpRawTag> extraTags;
};

inline std::vector<uint8_t> writeDcpFixture(const DcpFixtureSpec& s) {
    TiffBuilder b(0x4352); // "IIRC"
    const int n = s.illuminantCount < 1 ? 1 : (s.illuminantCount > 3 ? 3 : s.illuminantCount);

    static const uint16_t kIllumTag[3] = {dcptag::CalibrationIlluminant1,
                                          dcptag::CalibrationIlluminant2,
                                          dcptag::CalibrationIlluminant3};
    static const uint16_t kCmTag[3] = {dcptag::ColorMatrix1, dcptag::ColorMatrix2,
                                       dcptag::ColorMatrix3};
    static const uint16_t kFmTag[3] = {dcptag::ForwardMatrix1, dcptag::ForwardMatrix2,
                                       dcptag::ForwardMatrix3};
    static const uint16_t kDataTag[3] = {dcptag::IlluminantData1, dcptag::IlluminantData2,
                                         dcptag::IlluminantData3};
    static const uint16_t kHsmTag[3] = {dcptag::ProfileHueSatMapData1,
                                        dcptag::ProfileHueSatMapData2,
                                        dcptag::ProfileHueSatMapData3};

    for (int i = 0; i < n; ++i) {
        b.addShorts(kIllumTag[i], {s.illuminant[i]});
        b.addSRationals(kCmTag[i], std::vector<float>(s.colorMatrix[i], s.colorMatrix[i] + 9));
        if (s.hasForward) {
            b.addSRationals(kFmTag[i],
                            std::vector<float>(s.forwardMatrix[i], s.forwardMatrix[i] + 9));
        }
        if (s.illuminant[i] == kIllumOther) {
            std::vector<uint8_t> d;
            putLe16(d, 0); // kind: xy chromaticity (no padding follows)
            for (float v : s.customXy[i]) {
                putLe32(d, static_cast<uint32_t>(std::lround(v * kRationalDen)));
                putLe32(d, static_cast<uint32_t>(kRationalDen));
            }
            b.addBytes(kDataTag[i], kTiffUndefined, d);
        }
        if (!s.hueSat[i].empty()) b.addFloats(kHsmTag[i], s.hueSat[i].data);
    }
    for (int i = 0; i < n; ++i) {
        const HsvTableSpec& t = s.hueSat[i];
        if (t.empty()) continue;
        b.addLongs(dcptag::ProfileHueSatMapDims,
                   {static_cast<uint32_t>(t.hueDiv), static_cast<uint32_t>(t.satDiv),
                    static_cast<uint32_t>(t.valDiv)});
        break;
    }
    if (s.hueSatEncoding >= 0) {
        b.addLongs(dcptag::ProfileHueSatMapEncoding, {static_cast<uint32_t>(s.hueSatEncoding)});
    }
    if (!s.look.empty()) {
        b.addLongs(dcptag::ProfileLookTableDims,
                   {static_cast<uint32_t>(s.look.hueDiv), static_cast<uint32_t>(s.look.satDiv),
                    static_cast<uint32_t>(s.look.valDiv)});
        b.addFloats(dcptag::ProfileLookTableData, s.look.data);
    }
    if (s.lookEncoding >= 0) {
        b.addLongs(dcptag::ProfileLookTableEncoding, {static_cast<uint32_t>(s.lookEncoding)});
    }

    b.addAscii(dcptag::ProfileName, s.profileName);
    if (!s.copyright.empty()) b.addAscii(dcptag::ProfileCopyright, s.copyright);
    if (!s.uniqueCameraModel.empty()) b.addAscii(dcptag::UniqueCameraModel, s.uniqueCameraModel);
    if (!s.calibrationSignature.empty()) {
        b.addAscii(dcptag::ProfileCalibrationSignature, s.calibrationSignature);
    }
    if (s.embedPolicy >= 0) {
        b.addLongs(dcptag::ProfileEmbedPolicy, {static_cast<uint32_t>(s.embedPolicy)});
    }
    if (s.defaultBlackRender >= 0) {
        b.addLongs(dcptag::DefaultBlackRender, {static_cast<uint32_t>(s.defaultBlackRender)});
    }
    if (!s.toneCurve.empty()) b.addFloats(dcptag::ProfileToneCurve, s.toneCurve);
    if (s.hasBaselineExposureOffset) {
        b.addSRationals(dcptag::BaselineExposureOffset, {s.baselineExposureOffset});
    }
    for (const DcpRawTag& t : s.extraTags) b.add(t.tag, t.type, t.count, t.bytes);
    return b.build();
}

} // namespace rawedit::testfx
