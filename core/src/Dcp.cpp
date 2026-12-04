// rawedit DCP camera profiles — see rawedit/Dcp.h (feature-expansion
// WP 6.1). Solver math in double, following the reference DNG SDK 1.7.1.

#include <rawedit/Dcp.h>
#include <rawedit/Develop.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstring>

namespace rawedit {

// ===================================================================
// TIFF IFD reader
// ===================================================================

size_t tiffTypeBytes(uint16_t type) {
    switch (type) {
        case kTiffTypeByte: case kTiffTypeAscii: case kTiffTypeSByte:
        case kTiffTypeUndefined:
            return 1;
        case kTiffTypeShort: case kTiffTypeSShort:
            return 2;
        case kTiffTypeLong: case kTiffTypeSLong: case kTiffTypeFloat: case kTiffTypeIfd:
            return 4;
        case kTiffTypeRational: case kTiffTypeSRational: case kTiffTypeDouble:
            return 8;
        default:
            return 0;
    }
}

namespace {

uint16_t rd16(const uint8_t* p, bool be) {
    return be ? static_cast<uint16_t>((p[0] << 8) | p[1])
              : static_cast<uint16_t>(p[0] | (p[1] << 8));
}

uint32_t rd32(const uint8_t* p, bool be) {
    if (be) {
        return (static_cast<uint32_t>(p[0]) << 24) | (static_cast<uint32_t>(p[1]) << 16) |
               (static_cast<uint32_t>(p[2]) << 8) | static_cast<uint32_t>(p[3]);
    }
    return static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) | (static_cast<uint32_t>(p[3]) << 24);
}

uint64_t rd64(const uint8_t* p, bool be) {
    const uint64_t a = rd32(p, be), b = rd32(p + 4, be);
    return be ? (a << 32) | b : (b << 32) | a;
}

} // namespace

const TiffEntry* TiffIfd::find(uint16_t tag) const {
    auto it = entries.find(tag);
    return it == entries.end() ? nullptr : &it->second;
}

uint16_t TiffIfd::u16(const uint8_t* p) const { return rd16(p, bigEndian); }
uint32_t TiffIfd::u32(const uint8_t* p) const { return rd32(p, bigEndian); }

bool TiffIfd::numbers(uint16_t tag, std::vector<double>& out) const {
    out.clear();
    const TiffEntry* e = find(tag);
    if (!e) return false;
    const size_t sz = tiffTypeBytes(e->type);
    if (sz == 0 || e->type == kTiffTypeAscii || e->type == kTiffTypeUndefined) return false;
    if (e->raw.size() < sz * e->count) return false;
    out.reserve(e->count);
    for (uint32_t i = 0; i < e->count; ++i) {
        const uint8_t* p = e->raw.data() + sz * i;
        double v = 0.0;
        switch (e->type) {
            case kTiffTypeByte: v = p[0]; break;
            case kTiffTypeSByte: v = static_cast<int8_t>(p[0]); break;
            case kTiffTypeShort: v = rd16(p, bigEndian); break;
            case kTiffTypeSShort: v = static_cast<int16_t>(rd16(p, bigEndian)); break;
            case kTiffTypeLong: case kTiffTypeIfd: v = rd32(p, bigEndian); break;
            case kTiffTypeSLong: v = static_cast<int32_t>(rd32(p, bigEndian)); break;
            case kTiffTypeRational: {
                const uint32_t n = rd32(p, bigEndian), d = rd32(p + 4, bigEndian);
                v = d == 0 ? 0.0 : static_cast<double>(n) / d;
                break;
            }
            case kTiffTypeSRational: {
                const auto n = static_cast<int32_t>(rd32(p, bigEndian));
                const auto d = static_cast<int32_t>(rd32(p + 4, bigEndian));
                v = d == 0 ? 0.0 : static_cast<double>(n) / d;
                break;
            }
            case kTiffTypeFloat: {
                const uint32_t w = rd32(p, bigEndian);
                float f;
                std::memcpy(&f, &w, 4);
                v = f;
                break;
            }
            case kTiffTypeDouble: {
                const uint64_t w = rd64(p, bigEndian);
                double d;
                std::memcpy(&d, &w, 8);
                v = d;
                break;
            }
            default: return false;
        }
        out.push_back(v);
    }
    return true;
}

bool TiffIfd::number(uint16_t tag, double& out) const {
    std::vector<double> v;
    if (!numbers(tag, v) || v.empty()) return false;
    out = v[0];
    return true;
}

bool TiffIfd::text(uint16_t tag, std::string& out) const {
    const TiffEntry* e = find(tag);
    if (!e || (e->type != kTiffTypeAscii && e->type != kTiffTypeByte &&
               e->type != kTiffTypeUndefined)) {
        return false;
    }
    out.assign(e->raw.begin(), e->raw.end());
    const size_t nul = out.find('\0');
    if (nul != std::string::npos) out.resize(nul);
    return true;
}

Result<TiffHeader> readTiffHeader(const uint8_t* bytes, size_t size) {
    if (!bytes || size < 8) return Result<TiffHeader>::fail(ErrorCode::Truncated, "tiff: header");
    TiffHeader h;
    if (bytes[0] == 'I' && bytes[1] == 'I') {
        h.bigEndian = false;
    } else if (bytes[0] == 'M' && bytes[1] == 'M') {
        h.bigEndian = true;
    } else {
        return Result<TiffHeader>::fail(ErrorCode::BadHeader, "tiff: byte order");
    }
    h.magic = rd16(bytes + 2, h.bigEndian);
    h.ifd0Offset = rd32(bytes + 4, h.bigEndian);
    return Result<TiffHeader>::ok(h);
}

Result<TiffIfd> readTiffIfd(const uint8_t* bytes, size_t size, uint32_t offset,
                            bool bigEndian) {
    if (!bytes || static_cast<uint64_t>(offset) + 2 > size) {
        return Result<TiffIfd>::fail(ErrorCode::Truncated, "tiff: ifd offset");
    }
    TiffIfd ifd;
    ifd.bigEndian = bigEndian;
    const uint16_t n = rd16(bytes + offset, bigEndian);
    const uint64_t end = static_cast<uint64_t>(offset) + 2 + 12ull * n + 4;
    if (end > size) return Result<TiffIfd>::fail(ErrorCode::Truncated, "tiff: ifd entries");
    for (uint16_t i = 0; i < n; ++i) {
        const uint8_t* e = bytes + offset + 2 + 12u * i;
        const uint16_t tag = rd16(e, bigEndian);
        TiffEntry t;
        t.type = rd16(e + 2, bigEndian);
        t.count = rd32(e + 4, bigEndian);
        const size_t sz = tiffTypeBytes(t.type);
        if (sz == 0) continue; // unknown type: skip (TIFF rule)
        const uint64_t len = static_cast<uint64_t>(sz) * t.count;
        if (len <= 4) {
            t.raw.assign(e + 8, e + 8 + len);
        } else {
            const uint32_t off = rd32(e + 8, bigEndian);
            if (static_cast<uint64_t>(off) + len > size) {
                return Result<TiffIfd>::fail(ErrorCode::Truncated, "tiff: value out of range");
            }
            t.raw.assign(bytes + off, bytes + off + len);
        }
        ifd.entries[tag] = std::move(t);
    }
    ifd.nextIfdOffset = rd32(bytes + offset + 2 + 12u * n, bigEndian);
    return Result<TiffIfd>::ok(std::move(ifd));
}

// ===================================================================
// Profile parse
// ===================================================================

namespace {

bool readMatrix9(const TiffIfd& ifd, uint16_t tag, float out[9], bool& wrongSize) {
    std::vector<double> v;
    if (!ifd.numbers(tag, v)) return false;
    if (v.size() != 9) {
        wrongSize = true;
        return false;
    }
    for (int i = 0; i < 9; ++i) out[i] = static_cast<float>(v[i]);
    return true;
}

// Dims + data; a malformed table is dropped (left empty).
HsvTable readHsvTable(const TiffIfd& ifd, uint16_t dimsTag, uint16_t dataTag,
                      uint16_t encodingTag) {
    HsvTable t;
    std::vector<double> dims, data;
    if (!ifd.numbers(dimsTag, dims) || dims.size() < 2 || !ifd.numbers(dataTag, data)) return t;
    const int h = static_cast<int>(dims[0]);
    const int s = static_cast<int>(dims[1]);
    const int v = dims.size() >= 3 ? static_cast<int>(dims[2]) : 1;
    if (h < 1 || s < 2 || v < 1 || h > 4096 || s > 4096 || v > 4096) return t;
    const size_t need = static_cast<size_t>(h) * s * v * 3;
    if (data.size() != need) return t;
    t.hueDiv = h;
    t.satDiv = s;
    t.valDiv = v;
    t.data.assign(data.begin(), data.end());
    double enc = 0;
    if (ifd.number(encodingTag, enc)) t.encoding = enc == 1.0 ? 1 : 0;
    return t;
}

void readIlluminantData(const TiffIfd& ifd, uint16_t tag, DcpIlluminant& il) {
    // SDK dng_illuminant_data::Get: uint16 type, then for type 0 (xy) two
    // RATIONALs, 18 bytes, no padding. Type 1 (spectrum) is not converted
    // here: the illuminant stays "unknown" (temperature 0).
    const TiffEntry* e = ifd.find(tag);
    if (!e || e->raw.size() < 18) return;
    const uint8_t* p = e->raw.data();
    if (ifd.u16(p) != 0) return;
    const uint32_t xn = ifd.u32(p + 2), xd = ifd.u32(p + 6);
    const uint32_t yn = ifd.u32(p + 10), yd = ifd.u32(p + 14);
    if (xd == 0 || yd == 0) return;
    const double x = static_cast<double>(xn) / xd, y = static_cast<double>(yn) / yd;
    if (x < 0.000001 || x > 0.999999 || y < 0.000001 || y > 0.999999) return;
    il.customXy[0] = static_cast<float>(x);
    il.customXy[1] = static_cast<float>(y);
    il.custom = true;
}

Result<DcpProfile> profileFromIfd(const TiffIfd& ifd) {
    DcpProfile p;
    ifd.text(dcp_tag::ProfileName, p.name);
    ifd.text(dcp_tag::ProfileCopyright, p.copyright);
    ifd.text(dcp_tag::ProfileCalibrationSignature, p.calibrationSignature);
    ifd.text(dcp_tag::UniqueCameraModel, p.uniqueCameraModel);
    double d = 0;
    if (ifd.number(dcp_tag::ProfileEmbedPolicy, d)) p.embedPolicy = static_cast<int>(d);
    if (ifd.number(dcp_tag::DefaultBlackRender, d)) p.defaultBlackRender = static_cast<int>(d);

    static const uint16_t kCm[3] = {dcp_tag::ColorMatrix1, dcp_tag::ColorMatrix2,
                                    dcp_tag::ColorMatrix3};
    static const uint16_t kFm[3] = {dcp_tag::ForwardMatrix1, dcp_tag::ForwardMatrix2,
                                    dcp_tag::ForwardMatrix3};
    static const uint16_t kIl[3] = {dcp_tag::CalibrationIlluminant1,
                                    dcp_tag::CalibrationIlluminant2,
                                    dcp_tag::CalibrationIlluminant3};
    static const uint16_t kIlData[3] = {dcp_tag::IlluminantData1, dcp_tag::IlluminantData2,
                                        dcp_tag::IlluminantData3};
    static const uint16_t kHsm[3] = {dcp_tag::ProfileHueSatMapData1,
                                     dcp_tag::ProfileHueSatMapData2,
                                     dcp_tag::ProfileHueSatMapData3};

    bool wrongSize = false;
    if (!readMatrix9(ifd, kCm[0], p.colorMatrix[0], wrongSize)) {
        if (wrongSize) {
            return Result<DcpProfile>::fail(ErrorCode::Unsupported,
                                            "dcp: only 3-channel ColorMatrix is supported");
        }
        return Result<DcpProfile>::fail(ErrorCode::BadHeader, "dcp: ColorMatrix1 missing");
    }
    p.illuminantCount = 1;
    // Illuminant N counts only with its ColorMatrixN and CalibrationIlluminantN
    // (and every lower one).
    for (int i = 1; i < 3; ++i) {
        if (!ifd.has(kIl[i])) break;
        if (!readMatrix9(ifd, kCm[i], p.colorMatrix[i], wrongSize)) break;
        p.illuminantCount = i + 1;
    }
    for (int i = 0; i < p.illuminantCount; ++i) {
        if (ifd.number(kIl[i], d)) p.illuminant[i].code = static_cast<int>(d);
        if (p.illuminant[i].code == kDcpIlluminantOther) readIlluminantData(ifd, kIlData[i], p.illuminant[i]);
    }
    // ForwardMatrix family: all present or ignored.
    bool fmAll = true;
    for (int i = 0; i < p.illuminantCount; ++i) {
        bool ws = false;
        fmAll = fmAll && readMatrix9(ifd, kFm[i], p.forwardMatrix[i], ws);
    }
    p.hasForward = fmAll;
    if (!fmAll) std::memset(p.forwardMatrix, 0, sizeof(p.forwardMatrix));

    for (int i = 0; i < p.illuminantCount; ++i) {
        p.hueSat[i] = readHsvTable(ifd, dcp_tag::ProfileHueSatMapDims, kHsm[i],
                                   dcp_tag::ProfileHueSatMapEncoding);
    }
    p.look = readHsvTable(ifd, dcp_tag::ProfileLookTableDims, dcp_tag::ProfileLookTableData,
                          dcp_tag::ProfileLookTableEncoding);

    std::vector<double> tc;
    if (ifd.numbers(dcp_tag::ProfileToneCurve, tc) && tc.size() >= 4 && tc.size() % 2 == 0) {
        p.toneCurve.assign(tc.begin(), tc.end());
    }
    if (ifd.number(dcp_tag::BaselineExposureOffset, d)) {
        p.baselineExposureOffset = static_cast<float>(d);
    }

    if (ifd.has(dcp_tag::RGBTables)) p.unsupported |= kDcpUnsupportedRgbTables;
    if (ifd.has(dcp_tag::ProfileGainTableMap)) p.unsupported |= kDcpUnsupportedPgtm;
    if (ifd.has(dcp_tag::ProfileGainTableMap2)) p.unsupported |= kDcpUnsupportedPgtm2;
    if (const TiffEntry* e = ifd.find(dcp_tag::ProfileDynamicRange)) {
        // {uint16 version, uint16 dynamicRange (1 = HDR), float hintMax}
        if (e->raw.size() >= 4 && ifd.u16(e->raw.data() + 2) == 1) {
            p.unsupported |= kDcpUnsupportedHdrOverrange;
        }
    }
    return Result<DcpProfile>::ok(std::move(p));
}

} // namespace

Result<DcpProfile> parseDcp(const uint8_t* bytes, size_t size) {
    auto h = readTiffHeader(bytes, size);
    if (!h) return Result<DcpProfile>::fail(h.code, h.detail);
    if (h->magic != 0x4352) return Result<DcpProfile>::fail(ErrorCode::BadHeader, "dcp: magic");
    auto ifd = readTiffIfd(bytes, size, h->ifd0Offset, h->bigEndian);
    if (!ifd) return Result<DcpProfile>::fail(ifd.code, ifd.detail);
    return profileFromIfd(*ifd);
}

Result<DcpProfile> profileFromDngIfd(const TiffIfd& ifd0) { return profileFromIfd(ifd0); }

// ===================================================================
// Colour math (double)
// ===================================================================

namespace {

using M3 = std::array<double, 9>;
using V3 = std::array<double, 3>;

M3 mul(const M3& a, const M3& b) {
    M3 r{};
    for (int i = 0; i < 3; ++i)
        for (int j = 0; j < 3; ++j)
            r[3 * i + j] = a[3 * i] * b[j] + a[3 * i + 1] * b[3 + j] + a[3 * i + 2] * b[6 + j];
    return r;
}

V3 mul(const M3& a, const V3& v) {
    return {a[0] * v[0] + a[1] * v[1] + a[2] * v[2], a[3] * v[0] + a[4] * v[1] + a[5] * v[2],
            a[6] * v[0] + a[7] * v[1] + a[8] * v[2]};
}

M3 scale(const M3& a, double s) {
    M3 r = a;
    for (double& x : r) x *= s;
    return r;
}

M3 add(const M3& a, const M3& b) {
    M3 r{};
    for (int i = 0; i < 9; ++i) r[i] = a[i] + b[i];
    return r;
}

M3 diag(const V3& v) { return {v[0], 0, 0, 0, v[1], 0, 0, 0, v[2]}; }

M3 identity() { return {1, 0, 0, 0, 1, 0, 0, 0, 1}; }

bool invert(const M3& m, M3& out) {
    const double c00 = m[4] * m[8] - m[5] * m[7];
    const double c01 = m[5] * m[6] - m[3] * m[8];
    const double c02 = m[3] * m[7] - m[4] * m[6];
    const double det = m[0] * c00 + m[1] * c01 + m[2] * c02;
    if (std::fabs(det) < 1e-300) return false;
    const double k = 1.0 / det;
    out = {c00 * k, (m[2] * m[7] - m[1] * m[8]) * k, (m[1] * m[5] - m[2] * m[4]) * k,
           c01 * k, (m[0] * m[8] - m[2] * m[6]) * k, (m[2] * m[3] - m[0] * m[5]) * k,
           c02 * k, (m[1] * m[6] - m[0] * m[7]) * k, (m[0] * m[4] - m[1] * m[3]) * k};
    return true;
}

M3 invertOrIdentity(const M3& m) {
    M3 r;
    return invert(m, r) ? r : identity();
}

double maxEntry(const V3& v) { return std::max(v[0], std::max(v[1], v[2])); }

M3 fromFloat(const float* f) {
    M3 r{};
    for (int i = 0; i < 9; ++i) r[i] = f[i];
    return r;
}

double pin(double lo, double x, double hi) { return std::min(hi, std::max(lo, x)); }

// SDK XYtoXYZ (with its xy restriction) and XYZtoXY.
V3 xyToXyz(DcpXy c) {
    double x = pin(0.000001, c.x, 0.999999);
    double y = pin(0.000001, c.y, 0.999999);
    if (x + y > 0.999999) {
        const double s = 0.999999 / (x + y);
        x *= s;
        y *= s;
    }
    return {x / y, 1.0, (1.0 - x - y) / y};
}

DcpXy xyzToXy(const V3& v) {
    const double t = v[0] + v[1] + v[2];
    if (t > 0.0) return {v[0] / t, v[1] / t};
    return kDcpD50Xy;
}

// SDK MapWhiteMatrix: linearised Bradford from white1 to white2.
M3 mapWhiteMatrix(DcpXy w1xy, DcpXy w2xy) {
    const M3 mb = {0.8951, 0.2664, -0.1614, -0.7502, 1.7135, 0.0367, 0.0389, -0.0685, 1.0296};
    V3 w1 = mul(mb, xyToXyz(w1xy));
    V3 w2 = mul(mb, xyToXyz(w2xy));
    for (int i = 0; i < 3; ++i) {
        w1[i] = std::max(w1[i], 0.0);
        w2[i] = std::max(w2[i], 0.0);
    }
    M3 a{};
    for (int i = 0; i < 3; ++i) a[4 * i] = pin(0.1, w1[i] > 0.0 ? w2[i] / w1[i] : 10.0, 10.0);
    return mul(mul(invertOrIdentity(mb), a), mb);
}

// SDK dng_camera_profile::NormalizeColorMatrix (scale so D50 maps to a max
// of 1, then round to 4 decimals).
M3 normalizeColorMatrix(M3 m) {
    const V3 c = mul(m, xyToXyz(kDcpD50Xy));
    const double mx = maxEntry(c);
    if (mx > 0.0 && (mx < 0.99 || mx > 1.01)) m = scale(m, 1.0 / mx);
    for (double& x : m) x = std::round(x * 10000.0) / 10000.0;
    return m;
}

// SDK NormalizeForwardMatrix: FM * (1,1,1) == XYZ D50.
M3 normalizeForwardMatrix(const M3& m) {
    const V3 xyz = mul(m, V3{1, 1, 1});
    for (double v : xyz)
        if (v == 0.0) return m;
    const V3 d50 = xyToXyz(kDcpD50Xy);
    return mul(mul(diag(d50), diag({1.0 / xyz[0], 1.0 / xyz[1], 1.0 / xyz[2]})), m);
}

// Robertson isotherms (SDK dng_temperature.cpp, Wyszecki & Stiles p. 228).
struct Ruvt {
    double r, u, v, t;
};
constexpr Ruvt kTempTable[31] = {
    {0, 0.18006, 0.26352, -0.24341},   {10, 0.18066, 0.26589, -0.25479},
    {20, 0.18133, 0.26846, -0.26876},  {30, 0.18208, 0.27119, -0.28539},
    {40, 0.18293, 0.27407, -0.30470},  {50, 0.18388, 0.27709, -0.32675},
    {60, 0.18494, 0.28021, -0.35156},  {70, 0.18611, 0.28342, -0.37915},
    {80, 0.18740, 0.28668, -0.40955},  {90, 0.18880, 0.28997, -0.44278},
    {100, 0.19032, 0.29326, -0.47888}, {125, 0.19462, 0.30141, -0.58204},
    {150, 0.19962, 0.30921, -0.70471}, {175, 0.20525, 0.31647, -0.84901},
    {200, 0.21142, 0.32312, -1.0182},  {225, 0.21807, 0.32909, -1.2168},
    {250, 0.22511, 0.33439, -1.4512},  {275, 0.23247, 0.33904, -1.7298},
    {300, 0.24010, 0.34308, -2.0637},  {325, 0.24702, 0.34655, -2.4681},
    {350, 0.25591, 0.34951, -2.9641},  {375, 0.26400, 0.35200, -3.5814},
    {400, 0.27218, 0.35407, -4.3633},  {425, 0.28039, 0.35577, -5.3762},
    {450, 0.28863, 0.35714, -6.7262},  {475, 0.29685, 0.35823, -8.5955},
    {500, 0.30505, 0.35907, -11.324},  {525, 0.31320, 0.35968, -15.628},
    {550, 0.32129, 0.36011, -23.325},  {575, 0.32931, 0.36038, -40.770},
    {600, 0.33724, 0.36051, -116.45},
};
constexpr double kTintScale = -3000.0;

} // namespace

void dcpXyToTempTint(DcpXy xy, double& tempK, double& tint) {
    const double den = 1.5 - xy.x + 6.0 * xy.y;
    const double u = 2.0 * xy.x / den;
    const double v = 3.0 * xy.y / den;
    double lastDt = 0.0, lastDu = 0.0, lastDv = 0.0;
    tempK = 0.0;
    tint = 0.0;
    for (int index = 1; index <= 30; ++index) {
        double du = 1.0;
        double dv = kTempTable[index].t;
        double len = std::sqrt(1.0 + dv * dv);
        du /= len;
        dv /= len;
        double uu = u - kTempTable[index].u;
        double vv = v - kTempTable[index].v;
        double dt = -uu * dv + vv * du;
        if (dt <= 0.0 || index == 30) {
            if (dt > 0.0) dt = 0.0;
            dt = -dt;
            const double f = index == 1 ? 0.0 : dt / (lastDt + dt);
            tempK = 1.0e6 / (kTempTable[index - 1].r * f + kTempTable[index].r * (1.0 - f));
            uu = u - (kTempTable[index - 1].u * f + kTempTable[index].u * (1.0 - f));
            vv = v - (kTempTable[index - 1].v * f + kTempTable[index].v * (1.0 - f));
            du = du * (1.0 - f) + lastDu * f;
            dv = dv * (1.0 - f) + lastDv * f;
            len = std::sqrt(du * du + dv * dv);
            du /= len;
            dv /= len;
            tint = (uu * du + vv * dv) * kTintScale;
            break;
        }
        lastDt = dt;
        lastDu = du;
        lastDv = dv;
    }
}

DcpXy dcpTempTintToXy(double tempK, double tint) {
    DcpXy result{};
    const double r = 1.0e6 / tempK;
    const double offset = tint * (1.0 / kTintScale);
    for (int index = 0; index <= 29; ++index) {
        if (r < kTempTable[index + 1].r || index == 29) {
            const double f = (kTempTable[index + 1].r - r) /
                             (kTempTable[index + 1].r - kTempTable[index].r);
            double u = kTempTable[index].u * f + kTempTable[index + 1].u * (1.0 - f);
            double v = kTempTable[index].v * f + kTempTable[index + 1].v * (1.0 - f);
            double uu1 = 1.0, vv1 = kTempTable[index].t;
            double uu2 = 1.0, vv2 = kTempTable[index + 1].t;
            const double len1 = std::sqrt(1.0 + vv1 * vv1);
            const double len2 = std::sqrt(1.0 + vv2 * vv2);
            uu1 /= len1;
            vv1 /= len1;
            uu2 /= len2;
            vv2 /= len2;
            double uu3 = uu1 * f + uu2 * (1.0 - f);
            double vv3 = vv1 * f + vv2 * (1.0 - f);
            const double len3 = std::sqrt(uu3 * uu3 + vv3 * vv3);
            uu3 /= len3;
            vv3 /= len3;
            u += uu3 * offset;
            v += vv3 * offset;
            result.x = 1.5 * u / (u - 4.0 * v + 2.0);
            result.y = v / (u - 4.0 * v + 2.0);
            break;
        }
    }
    return result;
}

// SDK dng_camera_profile::IlluminantToTemperature (EXIF LightSource codes).
double dcpIlluminantTemperature(const DcpIlluminant& il) {
    switch (il.code) {
        case 17: case 3: return 2850.0;                 // StdA, Tungsten
        case 24: return 3200.0;                         // ISO studio tungsten
        case 23: return 5000.0;                         // D50
        case 20: case 1: case 9: case 4: case 18:       // D55, Daylight, Fine, Flash, StdB
            return 5500.0;
        case 21: case 19: case 10: return 6500.0;       // D65, StdC, Cloudy
        case 22: case 11: return 7500.0;                // D75, Shade
        case 12: return (5700.0 + 7100.0) * 0.5;        // Daylight fluorescent
        case 13: return (4600.0 + 5500.0) * 0.5;        // Day white fluorescent
        case 14: case 2: return (3800.0 + 4500.0) * 0.5; // Cool white, Fluorescent
        case 15: return (3250.0 + 3800.0) * 0.5;        // White fluorescent
        case 16: return (2600.0 + 3250.0) * 0.5;        // Warm white fluorescent
        case kDcpIlluminantOther: {
            if (!il.custom) return 0.0;
            double t, tint;
            dcpXyToTempTint(xyzToXy(xyToXyz({il.customXy[0], il.customXy[1]})), t, tint);
            return t;
        }
        default: return 0.0;
    }
}

// The illuminant's white for the 3-illuminant distance (SDK
// dng_illuminant_data built from a light code). Named standard lights use
// the SDK xy constants; the rest go through their temperature at tint 0.
// To be confirmed by the WP 6.2 golden run.
DcpXy dcpIlluminantXy(const DcpIlluminant& il) {
    switch (il.code) {
        case 17: return {0.4476, 0.4074}; // StdA
        case 23: return {0.3457, 0.3585}; // D50
        case 20: return {0.3324, 0.3474}; // D55
        case 21: return {0.3127, 0.3290}; // D65
        case 22: return {0.2990, 0.3149}; // D75
        case kDcpIlluminantOther:
            if (il.custom) return xyzToXy(xyToXyz({il.customXy[0], il.customXy[1]}));
            return kDcpD50Xy;
        default: {
            const double t = dcpIlluminantTemperature(il);
            return t > 0.0 ? dcpTempTintToXy(t, 0.0) : kDcpD50Xy;
        }
    }
}

namespace {

double smoothStep(double x) {
    x = pin(0.0, x, 1.0);
    return x * x * (3.0 - 2.0 * x);
}

// Two-illuminant weight of the LOWER-temperature illuminant (SDK g), with
// the indices of the low/high illuminants. Returns false when the
// temperatures are unusable (single-illuminant behaviour).
bool dualWeights(const DcpProfile& p, DcpXy white, double w[3]) {
    double t1 = dcpIlluminantTemperature(p.illuminant[0]);
    double t2 = dcpIlluminantTemperature(p.illuminant[1]);
    int lo = 0, hi = 1;
    if (t1 <= 0.0 || t2 <= 0.0 || t1 == t2) return false;
    if (t1 > t2) {
        std::swap(t1, t2);
        std::swap(lo, hi);
    }
    double temp, tint;
    dcpXyToTempTint(white, temp, tint);
    double g;
    if (temp <= t1) {
        g = 1.0;
    } else if (temp >= t2) {
        g = 0.0;
    } else {
        const double invT = 1.0 / temp;
        g = (invT - 1.0 / t2) / (1.0 / t1 - 1.0 / t2);
    }
    w[lo] = g;
    w[hi] = 1.0 - g;
    w[2] = 0.0;
    return true;
}

// SDK CalculateTripleIlluminantWeights (dng_xy_coord.cpp).
void tripleWeights(const DcpProfile& p, DcpXy white, double w[3]) {
    auto point = [](DcpXy xy, double& a, double& b) {
        double t, tint;
        dcpXyToTempTint(xy, t, tint);
        a = tint * (1.0 / 200.0);
        b = std::min(1500.0 / t, 1.0);
    };
    double pa, pb;
    point(white, pa, pb);
    double u[3];
    for (int i = 0; i < 3; ++i) {
        double a, b;
        point(dcpIlluminantXy(p.illuminant[i]), a, b);
        const double d2 = (pa - a) * (pa - a) + (pb - b) * (pb - b);
        u[i] = 1.0 / (d2 + 1.0e-8);
    }
    double sum = u[0] + u[1] + u[2];
    for (double& x : u) x /= sum;
    const double kMinWeight = 0.02;
    const double sc = 1.0 / (1.0 - kMinWeight);
    for (double& x : u) x = pin(0.0, (smoothStep(x) - kMinWeight) * sc, 1.0);
    sum = u[0] + u[1] + u[2];
    w[0] = u[0] / sum;
    w[1] = u[1] / sum;
    w[2] = std::max(1.0 - w[0] - w[1], 0.0);
}

M3 blend(const DcpProfile& p, const float (*mats)[9], const double w[3], bool forward) {
    M3 r{};
    for (int i = 0; i < p.illuminantCount; ++i) {
        if (w[i] == 0.0) continue;
        M3 m = fromFloat(mats[i]);
        m = forward ? normalizeForwardMatrix(m) : normalizeColorMatrix(m);
        if (w[i] == 1.0) return m;
        r = add(r, scale(m, w[i]));
    }
    return r;
}

} // namespace

void dcpIlluminantWeights(const DcpProfile& p, DcpXy white, double w[3]) {
    w[0] = 1.0;
    w[1] = w[2] = 0.0;
    if (p.illuminantCount == 2) {
        dualWeights(p, white, w);
    } else if (p.illuminantCount >= 3) {
        tripleWeights(p, white, w);
    }
}

void dcpXyzToCamera(const DcpProfile& p, DcpXy white, double out[9]) {
    double w[3];
    dcpIlluminantWeights(p, white, w);
    // AnalogBalance and CameraCalibration are identity: RawMeta carries no
    // CameraCalibrationSignature, so the signature rule never matches.
    const M3 m = blend(p, p.colorMatrix, w, false);
    for (int i = 0; i < 9; ++i) out[i] = m[i];
}

DcpXy dcpNeutralToXy(const DcpProfile& p, const double neutral[3]) {
    const int kMaxPasses = 30;
    const V3 n = {neutral[0], neutral[1], neutral[2]};
    DcpXy last = kDcpD50Xy;
    for (int pass = 0; pass < kMaxPasses; ++pass) {
        double m[9];
        dcpXyzToCamera(p, last, m);
        M3 mm;
        std::copy(m, m + 9, mm.begin());
        DcpXy next = xyzToXy(mul(invertOrIdentity(mm), n));
        if (std::fabs(next.x - last.x) + std::fabs(next.y - last.y) < 0.0000001) return next;
        if (pass == kMaxPasses - 1) {
            next.x = (last.x + next.x) * 0.5;
            next.y = (last.y + next.y) * 0.5;
        }
        last = next;
    }
    return last;
}

// ===================================================================
// Solve
// ===================================================================

namespace {

HsvTable blendTables(const DcpProfile& p, const double w[3]) {
    int present[3], n = 0;
    for (int i = 0; i < p.illuminantCount; ++i)
        if (!p.hueSat[i].empty()) present[n++] = i;
    if (n == 0) return {};
    if (n == 1) return p.hueSat[present[0]];
    const HsvTable& first = p.hueSat[present[0]];
    double sum = 0.0;
    for (int k = 0; k < n; ++k) {
        const HsvTable& t = p.hueSat[present[k]];
        if (t.hueDiv != first.hueDiv || t.satDiv != first.satDiv || t.valDiv != first.valDiv) {
            return first; // mismatched dims: not blendable
        }
        sum += w[present[k]];
    }
    if (sum <= 0.0) return first;
    HsvTable out = first;
    for (size_t j = 0; j < out.data.size(); ++j) {
        double v = 0.0;
        for (int k = 0; k < n; ++k) v += w[present[k]] / sum * p.hueSat[present[k]].data[j];
        out.data[j] = static_cast<float>(v);
    }
    return out;
}

// SDK dng_spline_solver.
struct Spline {
    std::vector<double> x, y, s;

    void solve() {
        const int count = static_cast<int>(x.size());
        const int start = 0, end = count;
        double a = x[start + 1] - x[start];
        double b = (y[start + 1] - y[start]) / a;
        s.assign(count, 0.0);
        s[start] = b;
        for (int j = start + 2; j < end; ++j) {
            const double c = x[j] - x[j - 1];
            const double d = (y[j] - y[j - 1]) / c;
            s[j - 1] = (b * c + d * a) / (a + c);
            a = c;
            b = d;
        }
        s[end - 1] = 2.0 * b - s[end - 2];
        s[start] = 2.0 * s[start] - s[start + 1];
        if (end - start > 2) {
            std::vector<double> e(count), f(count), g(count);
            f[start] = 0.5;
            e[end - 1] = 0.5;
            g[start] = 0.75 * (s[start] + s[start + 1]);
            g[end - 1] = 0.75 * (s[end - 2] + s[end - 1]);
            for (int j = start + 1; j < end - 1; ++j) {
                a = (x[j + 1] - x[j - 1]) * 2.0;
                e[j] = (x[j + 1] - x[j]) / a;
                f[j] = (x[j] - x[j - 1]) / a;
                g[j] = 1.5 * s[j];
            }
            for (int j = start + 1; j < end; ++j) {
                a = 1.0 - f[j - 1] * e[j];
                if (j != end - 1) f[j] /= a;
                g[j] = (g[j] - g[j - 1] * e[j]) / a;
            }
            for (int j = end - 2; j >= start; --j) g[j] = g[j] - f[j] * g[j + 1];
            for (int j = start; j < end; ++j) s[j] = g[j];
        }
    }

    double eval(double v) const {
        const int count = static_cast<int>(x.size());
        if (v <= x[0]) return y[0];
        if (v >= x[count - 1]) return y[count - 1];
        int lower = 1, upper = count - 1;
        while (upper > lower) {
            const int mid = (lower + upper) >> 1;
            if (v == x[mid]) return y[mid];
            if (v > x[mid]) lower = mid + 1;
            else upper = mid;
        }
        const int j = lower;
        const double x0 = x[j - 1], y0 = y[j - 1], s0 = s[j - 1];
        const double x1 = x[j], y1 = y[j], s1 = s[j];
        const double A = x1 - x0;
        const double B = (v - x0) / A;
        const double C = (x1 - v) / A;
        return ((y0 * (2.0 - C + B) + (s0 * A * B)) * (C * C)) +
               ((y1 * (2.0 - B + C) - (s1 * A * C)) * (B * B));
    }
};

std::vector<float> buildToneLut(const std::vector<float>& curve) {
    Spline sp;
    for (size_t i = 0; i + 1 < curve.size(); i += 2) {
        if (!sp.x.empty() && curve[i] <= sp.x.back()) return {}; // not increasing
        sp.x.push_back(curve[i]);
        sp.y.push_back(curve[i + 1]);
    }
    if (sp.x.size() < 2) return {};
    sp.solve();
    std::vector<float> lut(kDcpToneLutSize);
    const double step = 1.0 / static_cast<double>(kDcpToneLutSize - 1);
    for (size_t i = 0; i < kDcpToneLutSize; ++i) lut[i] = static_cast<float>(sp.eval(i * step));
    return lut;
}

} // namespace

Result<DcpSolution> solveDcp(const DcpProfile& p, const RawMeta& meta, const WhiteSpec& ws,
                             const DcpOptions& opt) {
    if (p.illuminantCount < 1 || p.illuminantCount > 3) {
        return Result<DcpSolution>::fail(ErrorCode::BadHeader, "dcp: no illuminant");
    }
    DcpXy white{};
    switch (ws.kind) {
        case WhiteSpec::Kind::AsShotNeutral: {
            const float* src = ws.neutral;
            if (src[0] == 0.0f && src[1] == 0.0f && src[2] == 0.0f) src = meta.asShotNeutral;
            if (!(src[0] > 0.0f && src[1] > 0.0f && src[2] > 0.0f)) {
                return Result<DcpSolution>::fail(ErrorCode::BadHeader, "dcp: bad neutral");
            }
            const double n[3] = {src[0], src[1], src[2]};
            white = dcpNeutralToXy(p, n);
            break;
        }
        case WhiteSpec::Kind::Xy:
            white = {ws.xy[0], ws.xy[1]};
            break;
        case WhiteSpec::Kind::TempTint:
            if (!(ws.tempK > 0.0f)) {
                return Result<DcpSolution>::fail(ErrorCode::BadHeader, "dcp: bad temperature");
            }
            white = dcpTempTintToXy(ws.tempK, ws.tint);
            break;
    }

    DcpSolution s;
    double w[3];
    dcpIlluminantWeights(p, white, w);
    double temp, tint;
    dcpXyToTempTint(white, temp, tint);
    s.xy[0] = static_cast<float>(white.x);
    s.xy[1] = static_cast<float>(white.y);
    s.cct = static_cast<float>(temp);
    s.tint = static_cast<float>(tint);
    for (int i = 0; i < 3; ++i) s.weights[i] = static_cast<float>(w[i]);

    // SDK dng_color_spec::SetWhiteXY.
    const M3 colorMatrix = blend(p, p.colorMatrix, w, false);
    V3 cameraWhite = mul(colorMatrix, xyToXyz(white));
    const double mx = maxEntry(cameraWhite);
    for (double& c : cameraWhite) c = pin(0.001, mx > 0.0 ? c / mx : 1.0, 1.0);
    M3 cameraToPcs;
    if (p.hasForward) {
        // AB * CC = identity (see dcpXyzToCamera).
        const M3 fm = blend(p, p.forwardMatrix, w, true);
        cameraToPcs = mul(fm, diag({1.0 / cameraWhite[0], 1.0 / cameraWhite[1],
                                    1.0 / cameraWhite[2]}));
    } else {
        M3 pcsToCamera = mul(colorMatrix, mapWhiteMatrix(kDcpD50Xy, white));
        const double sc = maxEntry(mul(pcsToCamera, xyToXyz(kDcpD50Xy)));
        if (sc > 0.0) pcsToCamera = scale(pcsToCamera, 1.0 / sc);
        if (!invert(pcsToCamera, cameraToPcs)) {
            return Result<DcpSolution>::fail(ErrorCode::BadHeader, "dcp: singular matrix");
        }
    }
    for (int i = 0; i < 9; ++i) s.cameraToXyzD50[i] = static_cast<float>(cameraToPcs[i]);

    s.hueSat = blendTables(p, w);
    if (opt.useLook) s.look = p.look;
    if (opt.useTone && !p.toneCurve.empty()) s.toneLut = buildToneLut(p.toneCurve);
    s.exposureGain = opt.useExposureOffset ? std::exp2(p.baselineExposureOffset) : 1.0f;
    s.unsupported = p.unsupported;
    return Result<DcpSolution>::ok(std::move(s));
}

// ===================================================================
// Pixel ops
// ===================================================================

namespace {

inline void rgbToHsv(float r, float g, float b, float& h, float& s, float& v) {
    v = std::max(r, std::max(g, b));
    const float gap = v - std::min(r, std::min(g, b));
    if (gap > 0.0f) {
        if (r == v) {
            h = (g - b) / gap;
            if (h < 0.0f) h += 6.0f;
        } else if (g == v) {
            h = 2.0f + (b - r) / gap;
        } else {
            h = 4.0f + (r - g) / gap;
        }
        s = gap / v;
    } else {
        h = 0.0f;
        s = 0.0f;
    }
}

inline void hsvToRgb(float h, float s, float v, float& r, float& g, float& b) {
    if (s > 0.0f) {
        if (h < 0.0f) h += 6.0f;
        if (h >= 6.0f) h -= 6.0f;
        const int i = std::min(5, std::max(0, static_cast<int>(h)));
        const float f = h - static_cast<float>(i);
        const float p = v * (1.0f - s);
        const float q = v * (1.0f - s * f);
        const float t = v * (1.0f - s * (1.0f - f));
        switch (i) {
            case 0: r = v; g = t; b = p; break;
            case 1: r = q; g = v; b = p; break;
            case 2: r = p; g = v; b = t; break;
            case 3: r = p; g = q; b = v; break;
            case 4: r = t; g = p; b = v; break;
            default: r = v; g = p; b = q; break;
        }
    } else {
        r = g = b = v;
    }
}

inline float srgbEncode(float x) {
    return x <= 0.0031308f ? 12.92f * x : 1.055f * std::pow(x, 1.0f / 2.4f) - 0.055f;
}

inline float srgbDecode(float x) {
    return x <= 0.04045f ? x / 12.92f : std::pow((x + 0.055f) / 1.055f, 2.4f);
}

} // namespace

void applyHueSatMapProPhoto(const HsvTable& t, float* rgb, size_t pixelCount) {
    if (t.empty() || t.satDiv < 2 || t.valDiv < 1 ||
        t.data.size() < static_cast<size_t>(t.hueDiv) * t.satDiv * t.valDiv * 3) {
        return;
    }
    const int hueDiv = t.hueDiv, satDiv = t.satDiv, valDiv = t.valDiv;
    const float hScale = hueDiv < 2 ? 0.0f : hueDiv * (1.0f / 6.0f);
    const float sScale = static_cast<float>(satDiv - 1);
    const float vScale = static_cast<float>(valDiv - 1);
    const int maxHueIndex0 = hueDiv - 1;
    const int maxSatIndex0 = satDiv - 2;
    const int maxValIndex0 = valDiv - 2;
    const bool encoded = valDiv > 1 && t.encoding == 1;
    const int hueStep = satDiv;
    const int valStep = hueDiv * hueStep;
    const float* base = t.data.data();

    for (size_t px = 0; px < pixelCount; ++px) {
        float* p = rgb + 3 * px;
        float h, s, v;
        rgbToHsv(p[0], p[1], p[2], h, s, v);
        if (!(v > 0.0f)) continue; // non-positive (or NaN): untouched

        const float sLook = std::min(s, 1.0f);
        const float vLin = std::min(v, 1.0f);
        const float vLook = encoded ? srgbEncode(vLin) : vLin;

        const float hScaled = h * hScale;
        const float sScaled = sLook * sScale;
        int hIndex0 = static_cast<int>(hScaled);
        int sIndex0 = std::min(static_cast<int>(sScaled), maxSatIndex0);
        int hIndex1 = hIndex0 + 1;
        if (hIndex0 >= maxHueIndex0) {
            hIndex0 = maxHueIndex0;
            hIndex1 = 0;
        }
        const float hFract1 = hScaled - static_cast<float>(hIndex0);
        const float sFract1 = sScaled - static_cast<float>(sIndex0);
        const float hFract0 = 1.0f - hFract1;
        const float sFract0 = 1.0f - sFract1;

        int vIndex0 = 0;
        float vFract1 = 0.0f;
        if (valDiv > 1) {
            const float vScaled = vLook * vScale;
            vIndex0 = std::min(static_cast<int>(vScaled), maxValIndex0);
            vFract1 = vScaled - static_cast<float>(vIndex0);
        }
        const float vFract0 = 1.0f - vFract1;

        float out[3] = {0, 0, 0}; // hueShift, satScale, valScale
        const float* e00 = base + 3 * (vIndex0 * valStep + hIndex0 * hueStep + sIndex0);
        const float* e01 = e00 + 3 * (hIndex1 - hIndex0) * hueStep;
        for (int si = 0; si < 2; ++si) {
            const float sw = si == 0 ? sFract0 : sFract1;
            const float* a = e00 + 3 * si;
            const float* b = e01 + 3 * si;
            for (int c = 0; c < 3; ++c) {
                float val = hFract0 * a[c] + hFract1 * b[c];
                if (valDiv > 1) {
                    const float* a1 = a + 3 * valStep;
                    const float* b1 = b + 3 * valStep;
                    val = vFract0 * val + vFract1 * (hFract0 * a1[c] + hFract1 * b1[c]);
                }
                out[c] += sw * val;
            }
        }

        h += out[0] * (6.0f / 360.0f);
        s = std::min(s * out[1], std::max(s, 1.0f));
        if (v <= 1.0f) {
            if (encoded) {
                v = srgbDecode(std::min(std::max(vLook * out[2], 0.0f), 1.0f));
            } else {
                v *= out[2];
            }
        } else {
            v *= out[2]; // overrange: linear (the SDK pins to 1)
        }
        hsvToRgb(h, s, v, p[0], p[1], p[2]);
    }
}

void applyRgbTone(const std::vector<float>& lut, float* rgb, size_t pixelCount) {
    if (lut.size() < 2) return;
    const float n = static_cast<float>(lut.size() - 1);
    auto table = [&](float x) {
        x = std::min(std::max(x, 0.0f), 1.0f) * n;
        const size_t i = std::min(static_cast<size_t>(x), lut.size() - 2);
        const float f = x - static_cast<float>(i);
        return lut[i] * (1.0f - f) + lut[i + 1] * f;
    };
    // Hue-preserving: the largest and smallest channels go through the
    // curve, the middle keeps its relative position (SDK RefBaselineRGBTone).
    auto tone = [&](float hi, float mid, float lo, float& oh, float& om, float& ol) {
        oh = table(hi);
        ol = table(lo);
        om = ol + (oh - ol) * (mid - lo) / (hi - lo);
    };
    for (size_t px = 0; px < pixelCount; ++px) {
        float* p = rgb + 3 * px;
        const float r = p[0], g = p[1], b = p[2];
        float rr, gg, bb;
        if (r >= g) {
            if (g > b) tone(r, g, b, rr, gg, bb);
            else if (b > r) tone(b, r, g, bb, rr, gg);
            else if (b > g) tone(r, b, g, rr, bb, gg);
            else {
                rr = table(r);
                gg = table(g);
                bb = gg;
            }
        } else {
            if (r >= b) tone(g, r, b, gg, rr, bb);
            else if (b > g) tone(b, g, r, bb, gg, rr);
            else tone(g, b, r, gg, bb, rr);
        }
        p[0] = rr;
        p[1] = gg;
        p[2] = bb;
    }
}

// ===================================================================
// Develop render params + cache (WP 6.3)
// ===================================================================

const float kDcpProPhotoToXyzD50[9] = {
    0.7977f, 0.1352f, 0.0313f,
    0.2880f, 0.7119f, 0.0001f,
    0.0000f, 0.0000f, 0.8249f,
};

DcpRenderParams makeDcpRenderParams(const DcpSolution& s) {
    DcpRenderParams r;
    const M3 pp = fromFloat(kDcpProPhotoToXyzD50);
    const M3 cam = fromFloat(s.cameraToXyzD50);
    const M3 camToPp = mul(invertOrIdentity(pp), cam);
    float rec[9];
    xyzD50ToRec709Matrix(rec);
    const M3 ppToWork = mul(fromFloat(rec), pp);
    for (int i = 0; i < 9; ++i) {
        r.cameraToProPhoto[i] = static_cast<float>(camToPp[i]);
        r.proPhotoToWorking[i] = static_cast<float>(ppToWork[i]);
    }
    r.hueSat = s.hueSat;
    r.look = s.look;
    r.toneLut = s.toneLut;
    r.exposureGain = s.exposureGain;
    r.xy[0] = s.xy[0];
    r.xy[1] = s.xy[1];
    r.cct = s.cct;
    r.tint = s.tint;
    r.unsupported = s.unsupported;
    return r;
}

void applyDcpCameraToWorking(const DcpRenderParams& d, float* rgb, size_t pixelCount,
                             const float* cameraToProPhoto) {
    const float* m = cameraToProPhoto != nullptr ? cameraToProPhoto : d.cameraToProPhoto;
    for (size_t i = 0; i < pixelCount; ++i) {
        float* p = rgb + 3 * i;
        const float r = p[0], g = p[1], b = p[2];
        p[0] = m[0] * r + m[1] * g + m[2] * b;
        p[1] = m[3] * r + m[4] * g + m[5] * b;
        p[2] = m[6] * r + m[7] * g + m[8] * b;
    }
    applyHueSatMapProPhoto(d.hueSat, rgb, pixelCount);
    if (d.exposureGain != 1.0f) {
        for (size_t i = 0; i < 3 * pixelCount; ++i) rgb[i] *= d.exposureGain;
    }
    applyHueSatMapProPhoto(d.look, rgb, pixelCount);
    applyRgbTone(d.toneLut, rgb, pixelCount);
    const float* o = d.proPhotoToWorking;
    for (size_t i = 0; i < pixelCount; ++i) {
        float* p = rgb + 3 * i;
        const float r = p[0], g = p[1], b = p[2];
        p[0] = o[0] * r + o[1] * g + o[2] * b;
        p[1] = o[3] * r + o[4] * g + o[5] * b;
        p[2] = o[6] * r + o[7] * g + o[8] * b;
    }
}

WhiteSpec dcpWhiteForGrade(bool asShot, float tempK, float tint) {
    WhiteSpec w;
    if (asShot) {
        w.kind = WhiteSpec::Kind::AsShotNeutral; // neutral all 0 = meta.asShotNeutral
    } else {
        w.kind = WhiteSpec::Kind::TempTint;
        w.tempK = tempK;
        w.tint = -tint;
    }
    return w;
}

Result<std::shared_ptr<const DcpRenderParams>> DcpRenderCache::get(
    const std::string& profileId, const DcpProfile& profile, const RawMeta& meta,
    const WhiteSpec& white, const DcpOptions& options) {
    using Out = Result<std::shared_ptr<const DcpRenderParams>>;
    // Round the white first; the solve uses the rounded value.
    WhiteSpec ws = white;
    Key key;
    key.profileId = profileId;
    key.kind = static_cast<int>(ws.kind);
    key.options = (options.useLook ? 1u : 0u) | (options.useTone ? 2u : 0u) |
                  (options.useExposureOffset ? 4u : 0u);
    auto q6 = [](float v) { return std::llround(static_cast<double>(v) * 1e6); };
    switch (ws.kind) {
        case WhiteSpec::Kind::AsShotNeutral: {
            const float* src = ws.neutral;
            if (src[0] == 0.0f && src[1] == 0.0f && src[2] == 0.0f) src = meta.asShotNeutral;
            key.a = q6(src[0]);
            key.b = q6(src[1]);
            key.c = q6(src[2]);
            ws.neutral[0] = static_cast<float>(key.a * 1e-6);
            ws.neutral[1] = static_cast<float>(key.b * 1e-6);
            ws.neutral[2] = static_cast<float>(key.c * 1e-6);
            break;
        }
        case WhiteSpec::Kind::Xy:
            key.a = q6(ws.xy[0]);
            key.b = q6(ws.xy[1]);
            ws.xy[0] = static_cast<float>(key.a * 1e-6);
            ws.xy[1] = static_cast<float>(key.b * 1e-6);
            break;
        case WhiteSpec::Kind::TempTint:
            key.a = std::llround(static_cast<double>(ws.tempK));
            key.b = std::llround(static_cast<double>(ws.tint) * 10.0);
            ws.tempK = static_cast<float>(key.a);
            ws.tint = static_cast<float>(key.b * 0.1);
            break;
    }
    {
        std::lock_guard<std::mutex> lock(mutex_);
        for (auto it = entries_.begin(); it != entries_.end(); ++it) {
            if (it->first == key) {
                entries_.splice(entries_.begin(), entries_, it);
                return Out::ok(entries_.front().second);
            }
        }
    }
    // Solve outside the lock; a racing duplicate solve is harmless.
    auto solved = solveDcp(profile, meta, ws, options);
    if (!solved) return Out::fail(solved.code, solved.detail);
    auto params = std::make_shared<const DcpRenderParams>(makeDcpRenderParams(*solved));
    std::lock_guard<std::mutex> lock(mutex_);
    for (auto it = entries_.begin(); it != entries_.end(); ++it) {
        if (it->first == key) {
            entries_.splice(entries_.begin(), entries_, it);
            return Out::ok(entries_.front().second);
        }
    }
    entries_.emplace_front(std::move(key), params);
    while (entries_.size() > capacity_) entries_.pop_back();
    return Out::ok(std::move(params));
}

size_t DcpRenderCache::size() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return entries_.size();
}

void DcpRenderCache::clear() {
    std::lock_guard<std::mutex> lock(mutex_);
    entries_.clear();
}

// ===================================================================
// GPU texture layout (WP 6.4)
// ===================================================================

DcpGpuTexture dcpGpuPackHsvTable(const HsvTable& t) {
    DcpGpuTexture out;
    if (t.empty() || t.satDiv < 2 || t.valDiv < 1 ||
        t.data.size() < static_cast<size_t>(t.hueDiv) * t.satDiv * t.valDiv * 3) {
        return out;
    }
    out.width = t.hueDiv + kDcpGpuHuePad;
    out.height = t.satDiv;
    out.depth = t.valDiv;
    out.channels = 4;
    out.texels.assign(static_cast<size_t>(out.width) * out.height * out.depth * 4, 0.0f);
    for (int v = 0; v < t.valDiv; ++v) {
        for (int s = 0; s < t.satDiv; ++s) {
            for (int x = 0; x < out.width; ++x) {
                const int h = x % t.hueDiv; // the pad column repeats hue 0
                const float* e =
                    t.data.data() + 3 * ((static_cast<size_t>(v) * t.hueDiv + h) * t.satDiv + s);
                float* o = out.texels.data() +
                           4 * ((static_cast<size_t>(v) * out.height + s) * out.width + x);
                o[0] = e[0];
                o[1] = e[1];
                o[2] = e[2];
            }
        }
    }
    return out;
}

DcpGpuTexture dcpGpuPackToneLut(const std::vector<float>& lut) {
    DcpGpuTexture out;
    if (lut.size() < 2) return out;
    out.width = kDcpGpuToneRowWidth;
    out.height = static_cast<int>((lut.size() + kDcpGpuToneRowWidth - 1) / kDcpGpuToneRowWidth);
    out.depth = 1;
    out.channels = 1;
    out.texels.assign(static_cast<size_t>(out.width) * out.height, lut.back());
    std::copy(lut.begin(), lut.end(), out.texels.begin());
    return out;
}

void dcpGpuHsvCoord(const HsvTable& t, float h, float sLook, float vLook, float uvw[3]) {
    // applyHueSatMapProPhoto's scaled indices, same float expressions.
    const float hScale = t.hueDiv < 2 ? 0.0f : t.hueDiv * (1.0f / 6.0f);
    const float hS = h * hScale;
    const float sS = sLook * static_cast<float>(t.satDiv - 1);
    const float vS = t.valDiv > 1 ? vLook * static_cast<float>(t.valDiv - 1) : 0.0f;
    uvw[0] = (hS + kDcpGpuTexelCenter) / static_cast<float>(t.hueDiv + kDcpGpuHuePad);
    uvw[1] = (sS + kDcpGpuTexelCenter) / static_cast<float>(t.satDiv);
    uvw[2] = (vS + kDcpGpuTexelCenter) / static_cast<float>(t.valDiv);
}

} // namespace rawedit
