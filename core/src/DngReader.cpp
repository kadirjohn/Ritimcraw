// rawedit DngReader — DNG / CinemaDNG CFA reader (see rawedit/DngReader.h)
// plus the full DngFrameReader that DngSequenceBackend uses by default.

#include <rawedit/DngReader.h>
#include <rawedit/Lj92.h>
#include <rawedit/Parallel.h>
#include <rawedit/SourceBackend.h>

#include <algorithm>
#include <cerrno>
#include <cmath>
#include <cstring>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include <utility>

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#define RAWEDIT_DNG_NEON 1
#endif

namespace rawedit {

namespace {

namespace tag {
constexpr uint16_t NewSubfileType = 254;
constexpr uint16_t ImageWidth = 256;
constexpr uint16_t ImageLength = 257;
constexpr uint16_t BitsPerSample = 258;
constexpr uint16_t Compression = 259;
constexpr uint16_t Photometric = 262;
constexpr uint16_t Make = 271;
constexpr uint16_t Model = 272;
constexpr uint16_t StripOffsets = 273;
constexpr uint16_t Orientation = 274;
constexpr uint16_t SamplesPerPixel = 277;
constexpr uint16_t RowsPerStrip = 278;
constexpr uint16_t StripByteCounts = 279;
constexpr uint16_t TileWidth = 322;
constexpr uint16_t TileLength = 323;
constexpr uint16_t TileOffsets = 324;
constexpr uint16_t TileByteCounts = 325;
constexpr uint16_t SubIFDs = 330;
constexpr uint16_t CFARepeatPatternDim = 33421;
constexpr uint16_t CFAPattern = 33422;
constexpr uint16_t FNumber = 33437;
constexpr uint16_t FocalLengthIn35mm = 41989;
constexpr uint16_t UniqueCameraModel = 50708;
constexpr uint16_t CFAPlaneColor = 50710;
constexpr uint16_t CFALayout = 50711;
constexpr uint16_t LinearizationTable = 50712;
constexpr uint16_t BlackLevelRepeatDim = 50713;
constexpr uint16_t BlackLevel = 50714;
constexpr uint16_t BlackLevelDeltaH = 50715;
constexpr uint16_t BlackLevelDeltaV = 50716;
constexpr uint16_t WhiteLevel = 50717;
constexpr uint16_t DefaultCropOrigin = 50719;
constexpr uint16_t DefaultCropSize = 50720;
constexpr uint16_t ColorMatrix1 = 50721;
constexpr uint16_t CameraCalibration1 = 50723;
constexpr uint16_t AnalogBalance = 50727;
constexpr uint16_t AsShotNeutral = 50728;
constexpr uint16_t AsShotWhiteXY = 50729;
constexpr uint16_t BaselineExposure = 50730;
constexpr uint16_t ActiveArea = 50829;
constexpr uint16_t ForwardMatrix1 = 50964;
constexpr uint16_t OpcodeList1 = 51008;
constexpr uint16_t OpcodeList2 = 51009;
constexpr uint16_t OpcodeList3 = 51022;
constexpr uint16_t NoiseProfile = 51041;
constexpr uint16_t TimeCodes = 51043;
constexpr uint16_t FrameRate = 51044;
constexpr uint16_t ReelName = 51081;
} // namespace tag

constexpr int kPhotometricCfa = 32803;
constexpr int kPhotometricLinearRaw = 34892;
constexpr uint32_t kMaxDimension = 65535u;
constexpr uint64_t kMaxPixels = 256ull * 1024ull * 1024ull;
constexpr uint64_t kMaxFileBytes = 1024ull * 1024ull * 1024ull;
constexpr size_t kProbePrefixBytes = 512u * 1024u;
constexpr int kMaxIfdHops = 32;

template <class T>
Result<T> failT(ErrorCode c, const std::string& d) {
    return Result<T>::fail(c, "dng: " + d);
}

// ---------------------------------------------------------------------
// File IO
// ---------------------------------------------------------------------

Result<uint64_t> fileSizeOf(int fd) {
    struct stat st {};
    if (fd < 0 || ::fstat(fd, &st) != 0 || st.st_size <= 0)
        return failT<uint64_t>(ErrorCode::IoError, "cannot stat file");
    return Result<uint64_t>::ok(static_cast<uint64_t>(st.st_size));
}

Result<void> preadFull(int fd, uint8_t* dst, size_t n, uint64_t offset) {
    size_t done = 0;
    while (done < n) {
        const ssize_t r = ::pread(fd, dst + done, n - done, static_cast<off_t>(offset + done));
        if (r < 0) {
            if (errno == EINTR) continue;
            return Result<void>::fail(ErrorCode::IoError, "dng: read failed");
        }
        if (r == 0) return Result<void>::fail(ErrorCode::Truncated, "dng: file ends early");
        done += static_cast<size_t>(r);
    }
    return Result<void>::ok();
}

Result<void> readWholeFile(int fd, std::vector<uint8_t>& out) {
    auto size = fileSizeOf(fd);
    if (!size.isOk()) return Result<void>::fail(size.code, size.detail);
    if (*size > kMaxFileBytes)
        return Result<void>::fail(ErrorCode::Unsupported, "dng: file exceeds 1 GB");
    out.resize(static_cast<size_t>(*size));
    return preadFull(fd, out.data(), out.size(), 0);
}

// ---------------------------------------------------------------------
// Probe
// ---------------------------------------------------------------------

bool isFullRes(const TiffIfd& ifd) {
    double v = 0;
    ifd.number(tag::NewSubfileType, v);
    return v == 0.0;
}

int photometricOf(const TiffIfd& ifd) {
    double v = -1;
    ifd.number(tag::Photometric, v);
    return static_cast<int>(std::llround(v));
}

int orientationDeg(int tiff) {
    switch (tiff) {
        case 6: return 90;
        case 3: return 180;
        case 8: return 270;
        default: return 0;
    }
}

bool cfaFromColors(const uint8_t c[4], CfaPattern& out) {
    if (c[0] == 0 && c[1] == 1 && c[2] == 1 && c[3] == 2) { out = CfaPattern::RGGB; return true; }
    if (c[0] == 1 && c[1] == 0 && c[2] == 2 && c[3] == 1) { out = CfaPattern::GRBG; return true; }
    if (c[0] == 1 && c[1] == 2 && c[2] == 0 && c[3] == 1) { out = CfaPattern::GBRG; return true; }
    if (c[0] == 2 && c[1] == 1 && c[2] == 1 && c[3] == 0) { out = CfaPattern::BGGR; return true; }
    return false;
}

uint8_t cfaColorAt(CfaPattern p, int k) {
    static const uint8_t t[4][4] = {{0, 1, 1, 2}, {1, 0, 2, 1}, {1, 2, 0, 1}, {2, 1, 1, 0}};
    return t[static_cast<int>(p)][k];
}

bool readMatrix9(const TiffIfd& a, const TiffIfd& b, uint16_t t, float out[9]) {
    std::vector<double> v;
    if (!(a.numbers(t, v) || b.numbers(t, v)) || v.size() < 9) return false;
    for (int i = 0; i < 9; ++i) out[i] = static_cast<float>(v[i]);
    return true;
}

bool num2(const TiffIfd& a, const TiffIfd& b, uint16_t t, double& out) {
    return a.number(t, out) || b.number(t, out);
}

bool nums2(const TiffIfd& a, const TiffIfd& b, uint16_t t, std::vector<double>& out) {
    return a.numbers(t, out) || b.numbers(t, out);
}

void readColorTags(const TiffIfd& ifd0, const TiffIfd& raw, const DngFrameLayout& L,
                   DngColorTags& c) {
    c = DngColorTags{};
    auto prof = profileFromDngIfd(ifd0);
    if (prof.isOk()) {
        c.hasProfile = true;
        c.profile = std::move(*prof.value);
    }
    c.hasColorMatrix1 = readMatrix9(ifd0, raw, tag::ColorMatrix1, c.colorMatrix1);
    c.hasForwardMatrix1 = readMatrix9(ifd0, raw, tag::ForwardMatrix1, c.forwardMatrix1);
    c.hasCameraCalibration1 =
        readMatrix9(raw, ifd0, tag::CameraCalibration1, c.cameraCalibration1);
    std::vector<double> v;
    if (nums2(ifd0, raw, tag::AsShotNeutral, v) && v.size() >= 3) {
        c.hasAsShotNeutral = true;
        for (int k = 0; k < 3; ++k) c.asShotNeutral[k] = static_cast<float>(v[k]);
    }
    if (nums2(ifd0, raw, tag::AsShotWhiteXY, v) && v.size() >= 2) {
        c.hasAsShotWhiteXy = true;
        c.asShotWhiteXy[0] = static_cast<float>(v[0]);
        c.asShotWhiteXy[1] = static_cast<float>(v[1]);
    }
    if (nums2(ifd0, raw, tag::AnalogBalance, v) && v.size() >= 3) {
        for (int k = 0; k < 3; ++k) c.analogBalance[k] = static_cast<float>(v[k]);
    }
    double d = 0;
    if (num2(ifd0, raw, tag::BaselineExposure, d)) c.baselineExposure = static_cast<float>(d);
    if (!ifd0.text(tag::UniqueCameraModel, c.uniqueCameraModel))
        raw.text(tag::UniqueCameraModel, c.uniqueCameraModel);
    if (!ifd0.text(tag::Make, c.make)) raw.text(tag::Make, c.make);
    if (!ifd0.text(tag::Model, c.model)) raw.text(tag::Model, c.model);
    if (num2(ifd0, raw, tag::FNumber, d) && d > 0) c.fNumber = d;
    if (num2(ifd0, raw, tag::FocalLengthIn35mm, d) && d > 0) c.focalLength35mm = d;

    if (nums2(raw, ifd0, tag::NoiseProfile, v)) {
        if (v.size() == 2) {
            c.noise.valid = true;
            for (int k = 0; k < 4; ++k) {
                c.noise.s[k] = static_cast<float>(v[0]);
                c.noise.o[k] = static_cast<float>(v[1]);
            }
        } else if (v.size() >= 8) {
            c.noise.valid = true;
            for (int k = 0; k < 4; ++k) {
                c.noise.s[k] = static_cast<float>(v[2 * k]);
                c.noise.o[k] = static_cast<float>(v[2 * k + 1]);
            }
        } else if (v.size() >= 6) { // one (S, O) per colour plane R, G, B
            c.noise.valid = true;
            for (int k = 0; k < 4; ++k) {
                const int plane = cfaColorAt(L.cfa, k);
                c.noise.s[k] = static_cast<float>(v[2 * plane]);
                c.noise.o[k] = static_cast<float>(v[2 * plane + 1]);
            }
        }
    }
}

void readTimeTags(const TiffIfd& ifd0, const TiffIfd& raw, DngTimeTags& t) {
    t = DngTimeTags{};
    const TiffEntry* tc = ifd0.find(tag::TimeCodes);
    if (!tc) tc = raw.find(tag::TimeCodes);
    if (tc && tc->raw.size() >= 8) {
        t.hasTimeCodes = true;
        std::memcpy(t.timeCodes, tc->raw.data(), 8);
    }
    const TiffIfd* fi = ifd0.has(tag::FrameRate) ? &ifd0 : (raw.has(tag::FrameRate) ? &raw : nullptr);
    if (fi) {
        const TiffEntry* e = fi->find(tag::FrameRate);
        if ((e->type == kTiffTypeSRational || e->type == kTiffTypeRational) && e->raw.size() >= 8) {
            t.frameRateNum = static_cast<int32_t>(fi->u32(e->raw.data()));
            t.frameRateDen = static_cast<int32_t>(fi->u32(e->raw.data() + 4));
            if (t.frameRateDen != 0) {
                t.hasFrameRate = true;
                t.frameRate = static_cast<double>(t.frameRateNum) / t.frameRateDen;
            }
        } else {
            double d = 0;
            if (fi->number(tag::FrameRate, d) && d > 0) {
                t.hasFrameRate = true;
                t.frameRate = d;
            }
        }
    }
    if (!ifd0.text(tag::ReelName, t.reelName)) raw.text(tag::ReelName, t.reelName);
}

// Black per buffer 2x2 position (see DngReader.h "Coordinates").
void computeBlack(const TiffIfd& raw, const Rect& aa, float black[4]) {
    for (int k = 0; k < 4; ++k) black[k] = 0;
    std::vector<double> lv, dim;
    int R = 1, C = 1;
    if (raw.numbers(tag::BlackLevelRepeatDim, dim) && dim.size() >= 2 && dim[0] >= 1 &&
        dim[1] >= 1 && dim[0] <= 64 && dim[1] <= 64) {
        R = static_cast<int>(dim[0]);
        C = static_cast<int>(dim[1]);
    }
    if (raw.numbers(tag::BlackLevel, lv) && !lv.empty()) {
        if (lv.size() < static_cast<size_t>(R) * C) {
            R = 1;
            C = 1;
        }
        const int RR = (R % 2) ? 2 * R : R; // whole pattern periods of both parities
        const int CC = (C % 2) ? 2 * C : C;
        for (int py = 0; py < 2; ++py) {
            for (int px = 0; px < 2; ++px) {
                double sum = 0;
                int n = 0;
                for (int r = 0; r < RR; ++r) {
                    if (((aa.y + r) & 1) != py) continue;
                    for (int c = 0; c < CC; ++c) {
                        if (((aa.x + c) & 1) != px) continue;
                        sum += lv[static_cast<size_t>(r % R) * C + (c % C)];
                        ++n;
                    }
                }
                black[py * 2 + px] = n ? static_cast<float>(sum / n) : 0.0f;
            }
        }
    }
    std::vector<double> dv, dh;
    if (raw.numbers(tag::BlackLevelDeltaV, dv) && !dv.empty()) {
        for (int py = 0; py < 2; ++py) {
            double sum = 0;
            int n = 0;
            for (size_t r = 0; r < dv.size(); ++r) {
                if (((aa.y + static_cast<int>(r)) & 1) != py) continue;
                sum += dv[r];
                ++n;
            }
            if (n) {
                black[py * 2] += static_cast<float>(sum / n);
                black[py * 2 + 1] += static_cast<float>(sum / n);
            }
        }
    }
    if (raw.numbers(tag::BlackLevelDeltaH, dh) && !dh.empty()) {
        for (int px = 0; px < 2; ++px) {
            double sum = 0;
            int n = 0;
            for (size_t c = 0; c < dh.size(); ++c) {
                if (((aa.x + static_cast<int>(c)) & 1) != px) continue;
                sum += dh[c];
                ++n;
            }
            if (n) {
                black[px] += static_cast<float>(sum / n);
                black[2 + px] += static_cast<float>(sum / n);
            }
        }
    }
}

Result<DngFrameLayout> layoutFromRawIfd(const TiffIfd& raw, bool bigEndian, uint64_t fileSize) {
    using R = DngFrameLayout;
    DngFrameLayout L;
    L.bigEndian = bigEndian;
    L.fileSize = fileSize;
    L.photometric = photometricOf(raw);

    double comp = 1;
    raw.number(tag::Compression, comp);
    L.compression = static_cast<int>(std::llround(comp));
    if (L.compression != 1 && L.compression != 7) {
        std::string what;
        switch (L.compression) {
            case 8: case 32946: what = " (Deflate)"; break;
            case 34892: what = " (lossy JPEG)"; break;
            case 52546: what = " (JPEG XL)"; break;
            default: break;
        }
        return failT<R>(ErrorCode::Unsupported, "compression " + std::to_string(L.compression) +
                                                    what + " is not supported in v1");
    }

    double spp = 1;
    raw.number(tag::SamplesPerPixel, spp);
    if (std::llround(spp) != 1) return failT<R>(ErrorCode::Unsupported, "CFA SamplesPerPixel must be 1");

    double w = 0, h = 0, bps = 0;
    if (!raw.number(tag::ImageWidth, w) || !raw.number(tag::ImageLength, h) || w < 1 || h < 1 ||
        w > kMaxDimension || h > kMaxDimension)
        return failT<R>(ErrorCode::BadHeader, "invalid ImageWidth/ImageLength");
    L.width = static_cast<int>(w);
    L.height = static_cast<int>(h);
    if (static_cast<uint64_t>(L.width) * static_cast<uint64_t>(L.height) > kMaxPixels)
        return failT<R>(ErrorCode::Unsupported, "frame exceeds the maximum pixel count");
    if (!raw.number(tag::BitsPerSample, bps) || bps < 8 || bps > 16 || std::floor(bps) != bps)
        return failT<R>(ErrorCode::Unsupported, "BitsPerSample must be 8..16");
    L.bitsPerSample = static_cast<int>(bps);

    // CFA pattern (2x2, R/G/B planes).
    std::vector<double> dim;
    if (raw.numbers(tag::CFARepeatPatternDim, dim) && (dim.size() != 2 || dim[0] != 2 || dim[1] != 2))
        return failT<R>(ErrorCode::Unsupported, "only a 2x2 CFA repeat pattern is supported");
    std::vector<double> plane;
    if (raw.numbers(tag::CFAPlaneColor, plane) &&
        (plane.size() != 3 || plane[0] != 0 || plane[1] != 1 || plane[2] != 2))
        return failT<R>(ErrorCode::Unsupported, "CFAPlaneColor must be R, G, B");
    double layoutTag = 1;
    if (raw.number(tag::CFALayout, layoutTag) && layoutTag != 1)
        return failT<R>(ErrorCode::Unsupported, "only a rectangular CFALayout is supported");
    const TiffEntry* pat = raw.find(tag::CFAPattern);
    if (!pat || pat->raw.size() < 4)
        return failT<R>(ErrorCode::Unsupported, "missing CFAPattern");
    CfaPattern activeCfa;
    if (!cfaFromColors(pat->raw.data(), activeCfa))
        return failT<R>(ErrorCode::Unsupported, "unsupported CFAPattern");

    // ActiveArea (top, left, bottom, right).
    L.activeArea = Rect{0, 0, L.width, L.height};
    std::vector<double> aa;
    if (raw.numbers(tag::ActiveArea, aa) && aa.size() == 4) {
        const int top = static_cast<int>(aa[0]), left = static_cast<int>(aa[1]);
        const int bottom = static_cast<int>(aa[2]), right = static_cast<int>(aa[3]);
        if (top >= 0 && left >= 0 && bottom > top && right > left && bottom <= L.height &&
            right <= L.width)
            L.activeArea = Rect{left, top, right - left, bottom - top};
    }
    // The CFAPattern is relative to the ActiveArea origin; move it to (0, 0).
    {
        uint8_t c[4];
        for (int y = 0; y < 2; ++y)
            for (int x = 0; x < 2; ++x)
                c[y * 2 + x] = cfaColorAt(activeCfa, ((y + L.activeArea.y) & 1) * 2 +
                                                         ((x + L.activeArea.x) & 1));
        cfaFromColors(c, L.cfa);
    }

    // Strips / tiles.
    std::vector<double> offs, cnts;
    size_t blocks = 0;
    if (raw.has(tag::TileOffsets)) {
        double tw = 0, th = 0;
        if (!raw.number(tag::TileWidth, tw) || !raw.number(tag::TileLength, th) || tw < 1 ||
            th < 1 || tw > kMaxDimension || th > kMaxDimension ||
            tw * th > static_cast<double>(kMaxPixels))
            return failT<R>(ErrorCode::BadHeader, "invalid TileWidth/TileLength");
        L.tiled = true;
        L.tileW = static_cast<int>(tw);
        L.tileH = static_cast<int>(th);
        raw.numbers(tag::TileOffsets, offs);
        raw.numbers(tag::TileByteCounts, cnts);
        blocks = static_cast<size_t>((L.width + L.tileW - 1) / L.tileW) *
                 static_cast<size_t>((L.height + L.tileH - 1) / L.tileH);
    } else {
        double rps = L.height;
        raw.number(tag::RowsPerStrip, rps);
        if (rps < 1 || rps > L.height) rps = L.height;
        L.tiled = false;
        L.tileW = L.width;
        L.tileH = static_cast<int>(rps);
        raw.numbers(tag::StripOffsets, offs);
        raw.numbers(tag::StripByteCounts, cnts);
        blocks = static_cast<size_t>((L.height + L.tileH - 1) / L.tileH);
    }
    if (offs.size() < blocks || cnts.size() < blocks)
        return failT<R>(ErrorCode::BadHeader, "missing strip/tile offsets or byte counts");
    L.offsets.resize(blocks);
    L.byteCounts.resize(blocks);
    for (size_t b = 0; b < blocks; ++b) {
        if (offs[b] < 0 || cnts[b] < 0) return failT<R>(ErrorCode::BadHeader, "negative offset");
        L.offsets[b] = static_cast<uint64_t>(offs[b]);
        L.byteCounts[b] = static_cast<uint64_t>(cnts[b]);
        if (L.offsets[b] > fileSize || L.byteCounts[b] > fileSize - L.offsets[b])
            return failT<R>(ErrorCode::Truncated, "strip/tile data past the end of the file");
    }

    // Levels.
    std::vector<double> lin;
    if (raw.numbers(tag::LinearizationTable, lin) && !lin.empty()) {
        if (lin.size() > 65536) return failT<R>(ErrorCode::BadHeader, "LinearizationTable too long");
        L.linearization.resize(lin.size());
        for (size_t i = 0; i < lin.size(); ++i)
            L.linearization[i] = static_cast<uint16_t>(std::min(std::max(lin[i], 0.0), 65535.0));
    }
    computeBlack(raw, L.activeArea, L.black);
    double white = 0;
    L.white = raw.number(tag::WhiteLevel, white) && white > 0
                  ? static_cast<float>(white)
                  : static_cast<float>((1u << L.bitsPerSample) - 1u);

    // DefaultCrop (relative to the ActiveArea) -> buffer coordinates.
    L.defaultCrop = L.activeArea;
    std::vector<double> co, cs;
    if (raw.numbers(tag::DefaultCropOrigin, co) && raw.numbers(tag::DefaultCropSize, cs) &&
        co.size() >= 2 && cs.size() >= 2 && co[0] >= 0 && co[1] >= 0 && cs[0] >= 1 && cs[1] >= 1) {
        const int x = static_cast<int>(co[0]), y = static_cast<int>(co[1]);
        const int cw = static_cast<int>(cs[0]), ch = static_cast<int>(cs[1]);
        if (x + cw <= L.activeArea.w && y + ch <= L.activeArea.h)
            L.defaultCrop = Rect{L.activeArea.x + x, L.activeArea.y + y, cw, ch};
    }

    if (raw.has(tag::OpcodeList1) || raw.has(tag::OpcodeList2) || raw.has(tag::OpcodeList3))
        L.warnings |= kDngWarnOpcodeListsIgnored;
    return Result<DngFrameLayout>::ok(std::move(L));
}

// `partial`: `bytes` is only a prefix of the file; an IFD that reaches past
// it sets needMore instead of failing.
Result<DngFrameLayout> probeImpl(const uint8_t* bytes, size_t n, uint64_t fileSize, bool partial,
                                 bool& needMore, DngColorTags* colorOut, DngTimeTags* timeOut) {
    using R = DngFrameLayout;
    needMore = false;
    auto hdr = readTiffHeader(bytes, n);
    if (!hdr.isOk()) {
        needMore = partial;
        return failT<R>(hdr.code, "bad TIFF header");
    }
    if (hdr->magic != 42) return failT<R>(ErrorCode::BadHeader, "not a TIFF/DNG file");
    const bool be = hdr->bigEndian;

    auto readIfd = [&](uint64_t off, TiffIfd& out) -> bool {
        if (off == 0 || off >= fileSize) return false;
        auto r = readTiffIfd(bytes, n, static_cast<uint32_t>(off), be);
        if (!r.isOk()) {
            if (partial) needMore = true;
            return false;
        }
        out = std::move(*r.value);
        return true;
    };

    TiffIfd ifd0;
    if (!readIfd(hdr->ifd0Offset, ifd0)) {
        return needMore ? failT<R>(ErrorCode::Truncated, "IFD0 past the prefix")
                        : failT<R>(ErrorCode::BadHeader, "cannot read IFD0");
    }

    // Candidate order: IFD0, its SubIFDs (one nested level), then the chain.
    const TiffIfd* rawIfd = nullptr;
    bool sawLinearRaw = false;
    std::vector<TiffIfd> pool;
    pool.reserve(64);
    auto consider = [&](const TiffIfd& ifd) -> bool {
        if (!isFullRes(ifd)) return false;
        const int ph = photometricOf(ifd);
        if (ph == kPhotometricCfa) return true;
        if (ph == kPhotometricLinearRaw) sawLinearRaw = true;
        return false;
    };
    auto visitSubIfds = [&](const TiffIfd& parent, int depth, auto& self) -> const TiffIfd* {
        std::vector<double> subs;
        if (!parent.numbers(tag::SubIFDs, subs)) return nullptr;
        for (double off : subs) {
            if (pool.size() >= 64) return nullptr;
            TiffIfd sub;
            if (!readIfd(static_cast<uint64_t>(off), sub)) {
                if (needMore) return nullptr;
                continue;
            }
            pool.push_back(std::move(sub));
            const TiffIfd* p = &pool.back();
            if (consider(*p)) return p;
            if (depth < 1) {
                if (const TiffIfd* q = self(*p, depth + 1, self)) return q;
                if (needMore) return nullptr;
            }
        }
        return nullptr;
    };

    if (consider(ifd0)) rawIfd = &ifd0;
    if (!rawIfd) rawIfd = visitSubIfds(ifd0, 0, visitSubIfds);
    uint64_t next = ifd0.nextIfdOffset;
    for (int hop = 0; !rawIfd && !needMore && next != 0 && hop < kMaxIfdHops; ++hop) {
        TiffIfd ifd;
        if (!readIfd(next, ifd)) break;
        if (pool.size() >= 64) break;
        pool.push_back(std::move(ifd));
        const TiffIfd* p = &pool.back();
        next = p->nextIfdOffset;
        if (consider(*p)) {
            rawIfd = p;
            break;
        }
        rawIfd = visitSubIfds(*p, 0, visitSubIfds);
    }
    if (needMore) return failT<R>(ErrorCode::Truncated, "IFDs past the prefix");
    if (!rawIfd) {
        if (sawLinearRaw)
            return failT<R>(ErrorCode::Unsupported,
                            "LinearRaw (PhotometricInterpretation 34892) is not supported in v1");
        return failT<R>(ErrorCode::Unsupported, "no full-resolution CFA image (Photometric 32803)");
    }

    auto L = layoutFromRawIfd(*rawIfd, be, fileSize);
    if (!L.isOk()) return L;
    double orient = 1;
    if (num2(ifd0, *rawIfd, tag::Orientation, orient))
        L->orientationDeg = orientationDeg(static_cast<int>(std::llround(orient)));
    if (colorOut) readColorTags(ifd0, *rawIfd, *L, *colorOut);
    if (timeOut) readTimeTags(ifd0, *rawIfd, *timeOut);
    return L;
}

// ---------------------------------------------------------------------
// Decode
// ---------------------------------------------------------------------

void unpackGeneric(const uint8_t* p, size_t count, int bits, uint16_t* dst) {
    const uint32_t mask = (1u << bits) - 1u;
    uint32_t acc = 0;
    int fill = 0;
    for (size_t i = 0; i < count; ++i) {
        while (fill < bits) {
            acc = (acc << 8) | *p++;
            fill += 8;
        }
        fill -= bits;
        dst[i] = static_cast<uint16_t>((acc >> fill) & mask);
        acc &= (1u << fill) - 1u;
    }
}

void unpack12(const uint8_t* p, size_t count, uint16_t* dst) {
    size_t i = 0;
#ifdef RAWEDIT_DNG_NEON
    const uint16x8_t lo4 = vdupq_n_u16(0x0F);
    for (; i + 16 <= count; i += 16, p += 24) {
        const uint8x8x3_t v = vld3_u8(p);
        const uint16x8_t b0 = vmovl_u8(v.val[0]);
        const uint16x8_t b1 = vmovl_u8(v.val[1]);
        const uint16x8_t b2 = vmovl_u8(v.val[2]);
        uint16x8x2_t o;
        o.val[0] = vorrq_u16(vshlq_n_u16(b0, 4), vshrq_n_u16(b1, 4));
        o.val[1] = vorrq_u16(vshlq_n_u16(vandq_u16(b1, lo4), 8), b2);
        vst2q_u16(dst + i, o);
    }
#endif
    for (; i + 2 <= count; i += 2, p += 3) {
        dst[i] = static_cast<uint16_t>((p[0] << 4) | (p[1] >> 4));
        dst[i + 1] = static_cast<uint16_t>(((p[1] & 0x0F) << 8) | p[2]);
    }
    if (i < count) dst[i] = static_cast<uint16_t>((p[0] << 4) | (p[1] >> 4));
}

void unpack16(const uint8_t* p, size_t count, bool bigEndian, uint16_t* dst) {
    size_t i = 0;
    if (bigEndian) {
#ifdef RAWEDIT_DNG_NEON
        for (; i + 8 <= count; i += 8)
            vst1q_u16(dst + i, vreinterpretq_u16_u8(vrev16q_u8(vld1q_u8(p + 2 * i))));
#endif
        for (; i < count; ++i)
            dst[i] = static_cast<uint16_t>((p[2 * i] << 8) | p[2 * i + 1]);
    } else {
#if defined(__BYTE_ORDER__) && __BYTE_ORDER__ == __ORDER_LITTLE_ENDIAN__
        std::memcpy(dst, p, count * 2);
#else
        for (; i < count; ++i)
            dst[i] = static_cast<uint16_t>(p[2 * i] | (p[2 * i + 1] << 8));
#endif
    }
}

Result<void> decodeBlock(const DngFrameLayout& L, const uint8_t* src, size_t srcBytes,
                         size_t need, uint16_t* dst, std::vector<uint16_t>& tmp) {
    if (L.compression == 1) {
        if (!unpackDngSamples(src, srcBytes, need, L.bitsPerSample, L.bigEndian, dst))
            return Result<void>::fail(ErrorCode::Truncated, "dng: short strip/tile payload");
        return Result<void>::ok();
    }
    auto hdr = lj92ReadHeader(src, srcBytes);
    if (!hdr.isOk()) return Result<void>::fail(hdr.code, hdr.detail);
    const size_t total = hdr->sampleCount();
    if (total < need)
        return Result<void>::fail(ErrorCode::Truncated, "dng: LJ92 stream smaller than its tile/strip");
    uint16_t* target = dst;
    if (total > need) {
        tmp.resize(total);
        target = tmp.data();
    }
    auto r = lj92Decode(src, srcBytes, target, total);
    if (!r.isOk()) return Result<void>::fail(r.code, r.detail);
    if (target != dst) std::memcpy(dst, target, need * sizeof(uint16_t));
    return Result<void>::ok();
}

Result<void> decodeAll(const DngFrameLayout& L, const std::vector<const uint8_t*>& ptrs,
                       std::vector<uint16_t>& out) {
    if (L.width < 1 || L.height < 1 || L.tileW < 1 || L.tileH < 1 ||
        (L.compression != 1 && L.compression != 7))
        return Result<void>::fail(ErrorCode::BadHeader, "dng: invalid layout");
    const int across = (L.width + L.tileW - 1) / L.tileW;
    const int down = (L.height + L.tileH - 1) / L.tileH;
    const size_t n = static_cast<size_t>(across) * down;
    if (ptrs.size() < n || L.byteCounts.size() < n)
        return Result<void>::fail(ErrorCode::BadHeader, "dng: layout block count");
    const size_t W = static_cast<size_t>(L.width);
    out.resize(W * static_cast<size_t>(L.height));

    std::vector<Result<void>> status(n, Result<void>::ok());
    parallelForRows(n, [&](size_t b0, size_t b1) {
        std::vector<uint16_t> block, tmp;
        for (size_t b = b0; b < b1; ++b) {
            const int x0 = static_cast<int>(b % across) * L.tileW;
            const int y0 = static_cast<int>(b / across) * L.tileH;
            const int rows = L.tiled ? L.tileH : std::min(L.tileH, L.height - y0);
            const int copyW = std::min(L.tileW, L.width - x0);
            const int copyH = std::min(rows, L.height - y0);
            const size_t need = static_cast<size_t>(L.tileW) * rows;
            const bool direct = L.tileW == L.width && copyH == rows;
            uint16_t* dst = out.data() + static_cast<size_t>(y0) * W;
            if (!direct) {
                block.resize(need);
                dst = block.data();
            }
            status[b] = decodeBlock(L, ptrs[b], static_cast<size_t>(L.byteCounts[b]), need, dst, tmp);
            if (!status[b].isOk() || direct) continue;
            for (int r = 0; r < copyH; ++r) {
                std::memcpy(out.data() + static_cast<size_t>(y0 + r) * W + x0,
                            block.data() + static_cast<size_t>(r) * L.tileW,
                            static_cast<size_t>(copyW) * sizeof(uint16_t));
            }
        }
    });
    for (auto& s : status)
        if (!s.isOk()) return s;

    if (!L.linearization.empty()) {
        const uint16_t* lut = L.linearization.data();
        const uint32_t last = static_cast<uint32_t>(L.linearization.size() - 1);
        parallelForRows(static_cast<size_t>(L.height), [&](size_t r0, size_t r1) {
            uint16_t* p = out.data() + r0 * W;
            const size_t cnt = (r1 - r0) * W;
            for (size_t i = 0; i < cnt; ++i) p[i] = lut[std::min<uint32_t>(p[i], last)];
        });
    }
    return Result<void>::ok();
}

// ---------------------------------------------------------------------
// DngFrameReader for DngSequenceBackend
// ---------------------------------------------------------------------

uint16_t clampU16(double v) {
    const long long r = std::llround(v);
    return static_cast<uint16_t>(std::min<long long>(std::max<long long>(r, 0), 65535));
}

class FullDngFrameReader final : public DngFrameReader {
public:
    Result<DngProbedFrame> probe(int fd) override {
        DngColorTags c;
        auto L = probeDng(fd, &c, nullptr);
        if (!L.isOk()) return Result<DngProbedFrame>::fail(L.code, L.detail);
        DngProbedFrame p;
        FrameInfo& fi = p.frameInfo;
        fi.width = static_cast<uint32_t>(L->width);
        fi.height = static_cast<uint32_t>(L->height);
        fi.bitDepth = static_cast<uint16_t>(L->linearization.empty() ? L->bitsPerSample : 16);
        fi.cfa = L->cfa;
        fi.activeArea = L->activeArea;
        fi.orientationDeg = L->orientationDeg;
        fi.dngWarnings = L->warnings;
        p.sensorOrientationDeg = L->orientationDeg;

        RawMeta& m = p.rawMeta;
        for (int k = 0; k < 4; ++k) m.black[k] = clampU16(L->black[k]);
        m.white = std::max<uint16_t>(1, clampU16(L->white));
        if (c.hasColorMatrix1) std::memcpy(m.colorMatrix, c.colorMatrix1, sizeof m.colorMatrix);
        if (c.hasForwardMatrix1) std::memcpy(m.forwardMatrix, c.forwardMatrix1, sizeof m.forwardMatrix);
        if (c.hasCameraCalibration1)
            std::memcpy(m.calibration, c.cameraCalibration1, sizeof m.calibration);
        if (c.hasAsShotNeutral) {
            for (int k = 0; k < 3; ++k) {
                m.asShotNeutral[k] = c.asShotNeutral[k];
                m.wbGains[k] = c.asShotNeutral[k] > 0 ? 1.0f / c.asShotNeutral[k] : 1.0f;
            }
        }
        m.focalLengthMm = c.focalLength35mm;

        p.identity.uniqueCameraModel = c.uniqueCameraModel;
        p.identity.manufacturer = c.make;
        p.identity.deviceModel = c.model;
        p.identity.aperture = c.fNumber;
        p.noiseProfile = c.noise;
        return Result<DngProbedFrame>::ok(std::move(p));
    }

    Result<std::vector<uint16_t>> readCfa(int fd) override {
        using R = std::vector<uint16_t>;
        // One sequential read per frame, then probe + decode from memory.
        auto rd = readWholeFile(fd, file_);
        if (!rd.isOk()) return Result<R>::fail(rd.code, rd.detail);
        return readCfaFromMemory(file_.data(), file_.size());
    }

    bool decodesFromMemory() const override { return true; }

    // WP 7.4: the prefetch ring hands over whole files; probe + decode here.
    Result<std::vector<uint16_t>> readCfaFromMemory(const uint8_t* file, size_t size) override {
        using R = std::vector<uint16_t>;
        auto L = probeDngFromMemory(file, size, nullptr, nullptr);
        if (!L.isOk()) return Result<R>::fail(L.code, L.detail);
        std::vector<uint16_t> out;
        auto r = readDngCfaFromMemory(file, size, *L, out);
        if (!r.isOk()) return Result<R>::fail(r.code, r.detail);
        return Result<R>::ok(std::move(out));
    }

private:
    std::vector<uint8_t> file_;
};

} // namespace

// ---------------------------------------------------------------------
// Public API
// ---------------------------------------------------------------------

bool unpackDngSamples(const uint8_t* src, size_t srcBytes, size_t count, int bits,
                      bool bigEndian, uint16_t* dst) {
    if (bits < 8 || bits > 16 || (!src && count)) return false;
    const uint64_t needBytes = (static_cast<uint64_t>(count) * bits + 7) / 8;
    if (srcBytes < needBytes) return false;
    switch (bits) {
        case 8:
            for (size_t i = 0; i < count; ++i) dst[i] = src[i];
            break;
        case 12: unpack12(src, count, dst); break;
        case 16: unpack16(src, count, bigEndian, dst); break;
        default: unpackGeneric(src, count, bits, dst); break;
    }
    return true;
}

Result<DngFrameLayout> probeDngFromMemory(const uint8_t* file, size_t size,
                                          DngColorTags* colorOut, DngTimeTags* timeOut) {
    if (!file || size < 8) return failT<DngFrameLayout>(ErrorCode::Truncated, "file too small");
    bool needMore = false;
    return probeImpl(file, size, size, false, needMore, colorOut, timeOut);
}

Result<DngFrameLayout> probeDng(int fd, DngColorTags* colorOut, DngTimeTags* timeOut) {
    auto size = fileSizeOf(fd);
    if (!size.isOk()) return Result<DngFrameLayout>::fail(size.code, size.detail);
    if (*size < 8) return failT<DngFrameLayout>(ErrorCode::Truncated, "file too small");
    std::vector<uint8_t> buf(static_cast<size_t>(std::min<uint64_t>(*size, kProbePrefixBytes)));
    auto rd = preadFull(fd, buf.data(), buf.size(), 0);
    if (!rd.isOk()) return Result<DngFrameLayout>::fail(rd.code, rd.detail);
    bool needMore = false;
    auto r = probeImpl(buf.data(), buf.size(), *size, buf.size() < *size, needMore, colorOut,
                       timeOut);
    if (!needMore) return r;
    // The IFDs reach past the prefix: read the whole file.
    auto all = readWholeFile(fd, buf);
    if (!all.isOk()) return Result<DngFrameLayout>::fail(all.code, all.detail);
    return probeImpl(buf.data(), buf.size(), buf.size(), false, needMore, colorOut, timeOut);
}

Result<void> readDngCfaFromMemory(const uint8_t* file, size_t size, const DngFrameLayout& L,
                                  std::vector<uint16_t>& out) {
    if (!file) return Result<void>::fail(ErrorCode::IoError, "dng: null buffer");
    std::vector<const uint8_t*> ptrs(L.offsets.size());
    for (size_t b = 0; b < L.offsets.size(); ++b) {
        if (b >= L.byteCounts.size() || L.offsets[b] > size || L.byteCounts[b] > size - L.offsets[b])
            return Result<void>::fail(ErrorCode::Truncated, "dng: strip/tile data out of bounds");
        ptrs[b] = file + L.offsets[b];
    }
    return decodeAll(L, ptrs, out);
}

Result<void> readDngCfa(int fd, const DngFrameLayout& L, std::vector<uint16_t>& out,
                        std::vector<uint8_t>& scratch) {
    const size_t n = L.offsets.size();
    if (n == 0 || L.byteCounts.size() < n)
        return Result<void>::fail(ErrorCode::BadHeader, "dng: layout has no strips/tiles");
    uint64_t minOff = UINT64_MAX, maxEnd = 0, total = 0;
    for (size_t b = 0; b < n; ++b) {
        minOff = std::min(minOff, L.offsets[b]);
        maxEnd = std::max(maxEnd, L.offsets[b] + L.byteCounts[b]);
        total += L.byteCounts[b];
    }
    if (total > kMaxFileBytes) return Result<void>::fail(ErrorCode::Unsupported, "dng: image data exceeds 1 GB");
    std::vector<const uint8_t*> ptrs(n);
    const uint64_t span = maxEnd - minOff;
    if (span <= total + total / 4 + 65536) {
        // Contiguous enough: one read covering every block.
        scratch.resize(static_cast<size_t>(span));
        auto r = preadFull(fd, scratch.data(), scratch.size(), minOff);
        if (!r.isOk()) return r;
        for (size_t b = 0; b < n; ++b) ptrs[b] = scratch.data() + (L.offsets[b] - minOff);
    } else {
        scratch.resize(static_cast<size_t>(total));
        size_t pos = 0;
        for (size_t b = 0; b < n; ++b) {
            auto r = preadFull(fd, scratch.data() + pos, static_cast<size_t>(L.byteCounts[b]),
                               L.offsets[b]);
            if (!r.isOk()) return r;
            ptrs[b] = scratch.data() + pos;
            pos += static_cast<size_t>(L.byteCounts[b]);
        }
    }
    return decodeAll(L, ptrs, out);
}

std::unique_ptr<DngFrameReader> createDngFrameReader() {
    return std::make_unique<FullDngFrameReader>();
}

} // namespace rawedit
