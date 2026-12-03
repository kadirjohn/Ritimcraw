// rawedit::DngSequenceBackend — SourceBackend for DNG/CinemaDNG sequences
// (feature-expansion WP 7.1, docs/FEATURE_EXPANSION_PLAN.md §4 WP 7.1 & D9).
//
// Ships with MinimalDngFrameReader (uncompressed 8..16-bit CFA DNG, strip or
// tile, built on Dcp.h's TiffIfd). WP 7.2 plugs DngReader::probeDng /
// readDngCfa (including LJ92 and LinearizationTable) into the DngFrameReader
// seam without touching Source or DngSequenceBackend's gap/timing logic.

#include <rawedit/SourceBackend.h>
#include <rawedit/Dcp.h>

#include <algorithm>
#include <cerrno>
#include <cmath>
#include <cstring>
#include <memory>
#include <string>
#include <unistd.h>
#include <utility>
#include <vector>

namespace rawedit {

namespace {

// RAII wrapper for caller-owned POSIX file descriptors returned by
// FrameFileProvider::openFrame().
class ScopedFd {
public:
    explicit ScopedFd(int fd) : fd_(fd) {}
    ~ScopedFd() {
        if (fd_ >= 0) ::close(fd_);
    }
    ScopedFd(const ScopedFd&) = delete;
    ScopedFd& operator=(const ScopedFd&) = delete;
    int get() const { return fd_; }

private:
    int fd_ = -1;
};

// TIFF / DNG tag numbers used by the minimal CFA reader.
namespace dng_tag {
constexpr uint16_t NewSubfileType = 254;
constexpr uint16_t ImageWidth = 256;
constexpr uint16_t ImageLength = 257;
constexpr uint16_t BitsPerSample = 258;
constexpr uint16_t Compression = 259;
constexpr uint16_t PhotometricInterpretation = 262;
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
constexpr uint16_t BlackLevel = 50714;
constexpr uint16_t WhiteLevel = 50717;
constexpr uint16_t ColorMatrix1 = 50721;
constexpr uint16_t CameraCalibration1 = 50723;
constexpr uint16_t AsShotNeutral = 50728;
constexpr uint16_t ActiveArea = 50829;
constexpr uint16_t ForwardMatrix1 = 50964;
constexpr uint16_t NoiseProfile = 51041;

constexpr uint16_t PhotometricCfa = 32803;
constexpr uint16_t PhotometricLinearRaw = 34892;
constexpr uint16_t CompressionNone = 1;
} // namespace dng_tag

constexpr size_t kMaxDngFileBytes = 256u * 1024u * 1024u;
constexpr uint32_t kMaxDngDimension = 65536u;
constexpr uint64_t kMaxDngPixels = 256ull * 1024ull * 1024ull;

Result<std::vector<uint8_t>> readAllFromFd(int fd) {
    if (fd < 0) {
        return Result<std::vector<uint8_t>>::fail(ErrorCode::IoError,
            "dng: invalid file descriptor");
    }
    if (::lseek(fd, 0, SEEK_SET) < 0) {
        return Result<std::vector<uint8_t>>::fail(ErrorCode::IoError,
            "dng: failed to seek to start of file");
    }

    std::vector<uint8_t> out;
    uint8_t chunk[65536];
    for (;;) {
        const ssize_t n = ::read(fd, chunk, sizeof(chunk));
        if (n < 0) {
            if (errno == EINTR) continue;
            return Result<std::vector<uint8_t>>::fail(ErrorCode::IoError,
                "dng: read failed");
        }
        if (n == 0) break;
        if (out.size() + static_cast<size_t>(n) > kMaxDngFileBytes) {
            return Result<std::vector<uint8_t>>::fail(ErrorCode::Unsupported,
                "dng: file exceeds maximum supported size");
        }
        out.insert(out.end(), chunk, chunk + n);
    }

    if (out.empty()) {
        return Result<std::vector<uint8_t>>::fail(ErrorCode::Truncated,
            "dng: empty file");
    }
    return Result<std::vector<uint8_t>>::ok(std::move(out));
}

int orientationDegFromTiff(int tiffOrientation) {
    switch (tiffOrientation) {
        case 6: return 90;
        case 3: return 180;
        case 8: return 270;
        default: return 0;
    }
}

bool decodeCfaPattern(const TiffIfd& ifd, CfaPattern& out) {
    std::vector<double> dim;
    if (ifd.numbers(dng_tag::CFARepeatPatternDim, dim)) {
        if (dim.size() != 2 || dim[0] != 2.0 || dim[1] != 2.0)
            return false;
    }
    const TiffEntry* e = ifd.find(dng_tag::CFAPattern);
    if (!e || e->raw.size() < 4)
        return false;
    const uint8_t c0 = e->raw[0];
    const uint8_t c1 = e->raw[1];
    const uint8_t c2 = e->raw[2];
    const uint8_t c3 = e->raw[3];
    if (c0 == 0 && c1 == 1 && c2 == 1 && c3 == 2) { out = CfaPattern::RGGB; return true; }
    if (c0 == 1 && c1 == 0 && c2 == 2 && c3 == 1) { out = CfaPattern::GRBG; return true; }
    if (c0 == 1 && c1 == 2 && c2 == 0 && c3 == 1) { out = CfaPattern::GBRG; return true; }
    if (c0 == 2 && c1 == 1 && c2 == 1 && c3 == 0) { out = CfaPattern::BGGR; return true; }
    return false;
}

bool readNumbers(const TiffIfd& primary, const TiffIfd& fallback,
                 uint16_t tag, std::vector<double>& out) {
    return primary.numbers(tag, out) || fallback.numbers(tag, out);
}

bool readNumber(const TiffIfd& primary, const TiffIfd& fallback,
                uint16_t tag, double& out) {
    return primary.number(tag, out) || fallback.number(tag, out);
}

bool readText(const TiffIfd& primary, const TiffIfd& fallback,
              uint16_t tag, std::string& out) {
    return primary.text(tag, out) || fallback.text(tag, out);
}

struct ParsedDngIfds {
    TiffHeader header;
    TiffIfd ifd0;
    TiffIfd rawIfd;
};

bool isFullResSubfile(const TiffIfd& ifd) {
    double subfile = 0.0;
    ifd.number(dng_tag::NewSubfileType, subfile);
    return subfile == 0.0;
}

bool isFullResCfaIfd(const TiffIfd& ifd) {
    if (!isFullResSubfile(ifd)) return false;
    double photo = 0.0;
    return ifd.number(dng_tag::PhotometricInterpretation, photo) &&
           photo == static_cast<double>(dng_tag::PhotometricCfa);
}

Result<ParsedDngIfds> parseDngIfds(const uint8_t* bytes, size_t size) {
    auto hdr = readTiffHeader(bytes, size);
    if (!hdr.isOk())
        return Result<ParsedDngIfds>::fail(hdr.code, hdr.detail);
    if (hdr.value->magic != 42) {
        return Result<ParsedDngIfds>::fail(ErrorCode::BadHeader,
            "dng: not a TIFF/DNG header");
    }

    auto ifd0Res = readTiffIfd(bytes, size, hdr.value->ifd0Offset, hdr.value->bigEndian);
    if (!ifd0Res.isOk())
        return Result<ParsedDngIfds>::fail(ifd0Res.code, ifd0Res.detail);

    ParsedDngIfds parsed;
    parsed.header = *hdr.value;
    parsed.ifd0 = *ifd0Res.value;
    parsed.rawIfd = parsed.ifd0;

    if (isFullResCfaIfd(parsed.ifd0))
        return Result<ParsedDngIfds>::ok(std::move(parsed));

    // Search SubIFDs of IFD0, then follow the IFD chain, preferring a
    // NewSubfileType == 0 CFA IFD (or falling back to any NewSubfileType == 0
    // IFD so LinearRaw/unsupported photometric errors are reported accurately).
    bool foundFullResNonCfa = isFullResSubfile(parsed.ifd0);

    auto inspectIfd = [&](const TiffIfd& candidate) -> bool {
        if (isFullResCfaIfd(candidate)) {
            parsed.rawIfd = candidate;
            return true;
        }
        if (!foundFullResNonCfa && isFullResSubfile(candidate)) {
            parsed.rawIfd = candidate;
            foundFullResNonCfa = true;
        }
        return false;
    };

    std::vector<double> subOffsets;
    if (parsed.ifd0.numbers(dng_tag::SubIFDs, subOffsets)) {
        for (double off : subOffsets) {
            if (off <= 0.0 || off > static_cast<double>(size)) continue;
            auto sub = readTiffIfd(bytes, size, static_cast<uint32_t>(off), parsed.header.bigEndian);
            if (sub.isOk() && inspectIfd(*sub.value))
                return Result<ParsedDngIfds>::ok(std::move(parsed));
        }
    }

    uint32_t nextOff = parsed.ifd0.nextIfdOffset;
    for (int hops = 0; hops < 16 && nextOff != 0; ++hops) {
        auto next = readTiffIfd(bytes, size, nextOff, parsed.header.bigEndian);
        if (!next.isOk()) break;
        if (inspectIfd(*next.value))
            return Result<ParsedDngIfds>::ok(std::move(parsed));
        nextOff = next.value->nextIfdOffset;
    }

    return Result<ParsedDngIfds>::ok(std::move(parsed));
}

struct MinimalLayout {
    uint32_t width = 0;
    uint32_t height = 0;
    uint16_t bitsPerSample = 0;
    CfaPattern cfa = CfaPattern::RGGB;
    bool tiled = false;
    uint32_t tileWidth = 0;
    uint32_t tileHeight = 0;
    uint32_t rowsPerStrip = 0;
    std::vector<uint64_t> offsets;
    std::vector<uint64_t> byteCounts;
};

Result<MinimalLayout> validateRawIfd(const TiffIfd& rawIfd) {
    double photo = 0.0;
    if (!rawIfd.number(dng_tag::PhotometricInterpretation, photo)) {
        return Result<MinimalLayout>::fail(ErrorCode::BadHeader,
            "dng: missing PhotometricInterpretation");
    }
    const int photoCode = static_cast<int>(std::llround(photo));
    if (photoCode == dng_tag::PhotometricLinearRaw) {
        return Result<MinimalLayout>::fail(ErrorCode::Unsupported,
            "dng: LinearRaw (PhotometricInterpretation=34892) is not supported");
    }
    if (photoCode != dng_tag::PhotometricCfa) {
        return Result<MinimalLayout>::fail(ErrorCode::Unsupported,
            "dng: unsupported PhotometricInterpretation " + std::to_string(photoCode));
    }

    double comp = static_cast<double>(dng_tag::CompressionNone);
    rawIfd.number(dng_tag::Compression, comp);
    const int compCode = static_cast<int>(std::llround(comp));
    if (compCode != dng_tag::CompressionNone) {
        return Result<MinimalLayout>::fail(ErrorCode::Unsupported,
            "dng: compression " + std::to_string(compCode) +
            " is not supported by the minimal reader");
    }

    double spp = 1.0;
    rawIfd.number(dng_tag::SamplesPerPixel, spp);
    if (static_cast<int>(std::llround(spp)) != 1) {
        return Result<MinimalLayout>::fail(ErrorCode::Unsupported,
            "dng: CFA SamplesPerPixel must be 1");
    }

    double wD = 0.0, hD = 0.0, bpsD = 0.0;
    if (!rawIfd.number(dng_tag::ImageWidth, wD) || !rawIfd.number(dng_tag::ImageLength, hD) ||
        wD <= 0.0 || hD <= 0.0 || wD > kMaxDngDimension || hD > kMaxDngDimension) {
        return Result<MinimalLayout>::fail(ErrorCode::BadHeader,
            "dng: invalid ImageWidth/ImageLength");
    }
    if (!rawIfd.number(dng_tag::BitsPerSample, bpsD) || bpsD < 8.0 || bpsD > 16.0 ||
        std::floor(bpsD) != bpsD) {
        return Result<MinimalLayout>::fail(ErrorCode::Unsupported,
            "dng: BitsPerSample must be an integer in 8..16");
    }

    MinimalLayout layout;
    layout.width = static_cast<uint32_t>(wD);
    layout.height = static_cast<uint32_t>(hD);
    if (static_cast<uint64_t>(layout.width) * layout.height > kMaxDngPixels) {
        return Result<MinimalLayout>::fail(ErrorCode::Unsupported,
            "dng: frame dimensions exceed maximum supported pixel count");
    }
    layout.bitsPerSample = static_cast<uint16_t>(bpsD);

    if (!decodeCfaPattern(rawIfd, layout.cfa)) {
        return Result<MinimalLayout>::fail(ErrorCode::Unsupported,
            "dng: unsupported or missing 2x2 CFAPattern");
    }

    std::vector<double> offs, cnts;
    if (rawIfd.has(dng_tag::TileOffsets)) {
        double twD = 0.0, thD = 0.0;
        if (!rawIfd.number(dng_tag::TileWidth, twD) || !rawIfd.number(dng_tag::TileLength, thD) ||
            twD <= 0.0 || thD <= 0.0 || twD > kMaxDngDimension || thD > kMaxDngDimension) {
            return Result<MinimalLayout>::fail(ErrorCode::BadHeader,
                "dng: invalid TileWidth/TileLength");
        }
        if (!rawIfd.numbers(dng_tag::TileOffsets, offs) ||
            !rawIfd.numbers(dng_tag::TileByteCounts, cnts) ||
            offs.size() != cnts.size() || offs.empty()) {
            return Result<MinimalLayout>::fail(ErrorCode::BadHeader,
                "dng: invalid TileOffsets/TileByteCounts");
        }
        layout.tiled = true;
        layout.tileWidth = static_cast<uint32_t>(twD);
        layout.tileHeight = static_cast<uint32_t>(thD);
    } else {
        double rpsD = static_cast<double>(layout.height);
        rawIfd.number(dng_tag::RowsPerStrip, rpsD);
        if (rpsD <= 0.0 || rpsD > static_cast<double>(layout.height))
            rpsD = static_cast<double>(layout.height);
        if (!rawIfd.numbers(dng_tag::StripOffsets, offs) ||
            !rawIfd.numbers(dng_tag::StripByteCounts, cnts) ||
            offs.size() != cnts.size() || offs.empty()) {
            return Result<MinimalLayout>::fail(ErrorCode::BadHeader,
                "dng: invalid StripOffsets/StripByteCounts");
        }
        layout.tiled = false;
        layout.rowsPerStrip = static_cast<uint32_t>(rpsD);
    }

    layout.offsets.reserve(offs.size());
    layout.byteCounts.reserve(cnts.size());
    for (size_t k = 0; k < offs.size(); ++k) {
        if (offs[k] < 0.0 || cnts[k] < 0.0) {
            return Result<MinimalLayout>::fail(ErrorCode::BadHeader,
                "dng: negative offset or byte count");
        }
        layout.offsets.push_back(static_cast<uint64_t>(offs[k]));
        layout.byteCounts.push_back(static_cast<uint64_t>(cnts[k]));
    }
    return Result<MinimalLayout>::ok(std::move(layout));
}

bool unpackUncompressedSamples(const uint8_t* src, size_t srcBytes,
                               size_t sampleCount, uint16_t bits,
                               bool bigEndian, uint16_t* dst) {
    if (bits == 16) {
        if (srcBytes < sampleCount * 2) return false;
        if (bigEndian) {
            for (size_t i = 0; i < sampleCount; ++i) {
                dst[i] = static_cast<uint16_t>(
                    (static_cast<uint16_t>(src[2 * i]) << 8) | src[2 * i + 1]);
            }
        } else {
            for (size_t i = 0; i < sampleCount; ++i) {
                dst[i] = static_cast<uint16_t>(
                    src[2 * i] | (static_cast<uint16_t>(src[2 * i + 1]) << 8));
            }
        }
        return true;
    }
    if (bits == 8) {
        if (srcBytes < sampleCount) return false;
        for (size_t i = 0; i < sampleCount; ++i)
            dst[i] = src[i];
        return true;
    }
    // DNG uncompressed bit packing: big-endian bit order, no row-end padding.
    const uint64_t neededBits = static_cast<uint64_t>(sampleCount) * bits;
    const uint64_t neededBytes = (neededBits + 7ull) / 8ull;
    if (srcBytes < neededBytes) return false;

    uint32_t acc = 0;
    int fill = 0;
    size_t pos = 0;
    const uint32_t mask = (1u << bits) - 1u;
    for (size_t i = 0; i < sampleCount; ++i) {
        while (fill < bits) {
            acc = (acc << 8) | src[pos++];
            fill += 8;
        }
        fill -= bits;
        dst[i] = static_cast<uint16_t>((acc >> fill) & mask);
        acc &= fill > 0 ? ((1u << fill) - 1u) : 0u;
    }
    return true;
}

class MinimalDngFrameReader final : public DngFrameReader {
public:
    Result<DngProbedFrame> probe(int fd) override {
        auto bytesRes = readAllFromFd(fd);
        if (!bytesRes.isOk())
            return Result<DngProbedFrame>::fail(bytesRes.code, bytesRes.detail);
        const auto& bytes = *bytesRes.value;

        auto ifdsRes = parseDngIfds(bytes.data(), bytes.size());
        if (!ifdsRes.isOk())
            return Result<DngProbedFrame>::fail(ifdsRes.code, ifdsRes.detail);
        const auto& ifd0 = ifdsRes.value->ifd0;
        const auto& rawIfd = ifdsRes.value->rawIfd;

        auto layoutRes = validateRawIfd(rawIfd);
        if (!layoutRes.isOk())
            return Result<DngProbedFrame>::fail(layoutRes.code, layoutRes.detail);
        const auto& layout = *layoutRes.value;

        DngProbedFrame probed{};
        probed.frameInfo.width = layout.width;
        probed.frameInfo.height = layout.height;
        probed.frameInfo.bitDepth = layout.bitsPerSample;
        probed.frameInfo.cfa = layout.cfa;
        probed.frameInfo.activeArea = Rect{
            0, 0, static_cast<int>(layout.width), static_cast<int>(layout.height)};

        std::vector<double> aa;
        if (rawIfd.numbers(dng_tag::ActiveArea, aa) && aa.size() == 4) {
            const int top = static_cast<int>(std::llround(aa[0]));
            const int left = static_cast<int>(std::llround(aa[1]));
            const int bottom = static_cast<int>(std::llround(aa[2]));
            const int right = static_cast<int>(std::llround(aa[3]));
            if (left >= 0 && top >= 0 && right > left && bottom > top &&
                right <= static_cast<int>(layout.width) &&
                bottom <= static_cast<int>(layout.height)) {
                probed.frameInfo.activeArea = Rect{left, top, right - left, bottom - top};
            }
        }

        double orientVal = 1.0;
        if (readNumber(ifd0, rawIfd, dng_tag::Orientation, orientVal)) {
            probed.sensorOrientationDeg =
                orientationDegFromTiff(static_cast<int>(std::llround(orientVal)));
        }
        probed.frameInfo.orientationDeg = probed.sensorOrientationDeg;

        // RawMeta
        std::vector<double> blackVals;
        if (readNumbers(rawIfd, ifd0, dng_tag::BlackLevel, blackVals) && !blackVals.empty()) {
            const auto clampU16 = [](double v) -> uint16_t {
                const long long r = std::llround(v);
                if (r <= 0) return 0;
                if (r >= 65535) return 65535;
                return static_cast<uint16_t>(r);
            };
            if (blackVals.size() == 1) {
                const uint16_t b = clampU16(blackVals[0]);
                for (int k = 0; k < 4; ++k) probed.rawMeta.black[k] = b;
            } else {
                for (int k = 0; k < 4 && k < static_cast<int>(blackVals.size()); ++k)
                    probed.rawMeta.black[k] = clampU16(blackVals[k]);
            }
        }

        double whiteVal = 0.0;
        if (readNumber(rawIfd, ifd0, dng_tag::WhiteLevel, whiteVal) && whiteVal > 0.0) {
            const long long w = std::llround(whiteVal);
            probed.rawMeta.white = static_cast<uint16_t>(
                std::min<long long>(std::max<long long>(w, 1), 65535));
        } else {
            probed.rawMeta.white = static_cast<uint16_t>((1u << layout.bitsPerSample) - 1u);
        }

        std::vector<double> cm1;
        if (readNumbers(ifd0, rawIfd, dng_tag::ColorMatrix1, cm1) && cm1.size() >= 9) {
            for (int k = 0; k < 9; ++k)
                probed.rawMeta.colorMatrix[k] = static_cast<float>(cm1[k]);
        }

        std::vector<double> fm1;
        if (readNumbers(ifd0, rawIfd, dng_tag::ForwardMatrix1, fm1) && fm1.size() >= 9) {
            for (int k = 0; k < 9; ++k)
                probed.rawMeta.forwardMatrix[k] = static_cast<float>(fm1[k]);
        }

        std::vector<double> cal1;
        if (readNumbers(ifd0, rawIfd, dng_tag::CameraCalibration1, cal1) && cal1.size() >= 9) {
            for (int k = 0; k < 9; ++k)
                probed.rawMeta.calibration[k] = static_cast<float>(cal1[k]);
        }

        std::vector<double> neutral;
        if (readNumbers(ifd0, rawIfd, dng_tag::AsShotNeutral, neutral) && neutral.size() >= 3) {
            for (int k = 0; k < 3; ++k) {
                probed.rawMeta.asShotNeutral[k] = static_cast<float>(neutral[k]);
                probed.rawMeta.wbGains[k] =
                    neutral[k] > 0.0 ? static_cast<float>(1.0 / neutral[k]) : 1.0f;
            }
        }

        double focal35 = 0.0;
        if (readNumber(ifd0, rawIfd, dng_tag::FocalLengthIn35mm, focal35) && focal35 > 0.0)
            probed.rawMeta.focalLengthMm = focal35;

        // ContainerIdentity
        readText(ifd0, rawIfd, dng_tag::UniqueCameraModel, probed.identity.uniqueCameraModel);
        readText(ifd0, rawIfd, dng_tag::Make, probed.identity.manufacturer);
        readText(ifd0, rawIfd, dng_tag::Model, probed.identity.deviceModel);
        double fnum = 0.0;
        if (readNumber(ifd0, rawIfd, dng_tag::FNumber, fnum) && fnum > 0.0)
            probed.identity.aperture = fnum;

        // Optional DNG NoiseProfile (tag 51041)
        std::vector<double> npVals;
        if (readNumbers(rawIfd, ifd0, dng_tag::NoiseProfile, npVals)) {
            if (npVals.size() == 2) {
                probed.noiseProfile.valid = true;
                for (int k = 0; k < 4; ++k) {
                    probed.noiseProfile.s[k] = static_cast<float>(npVals[0]);
                    probed.noiseProfile.o[k] = static_cast<float>(npVals[1]);
                }
            } else if (npVals.size() >= 8) {
                probed.noiseProfile.valid = true;
                for (int k = 0; k < 4; ++k) {
                    probed.noiseProfile.s[k] = static_cast<float>(npVals[2 * k]);
                    probed.noiseProfile.o[k] = static_cast<float>(npVals[2 * k + 1]);
                }
            }
        }

        return Result<DngProbedFrame>::ok(std::move(probed));
    }

    Result<std::vector<uint16_t>> readCfa(int fd) override {
        auto bytesRes = readAllFromFd(fd);
        if (!bytesRes.isOk())
            return Result<std::vector<uint16_t>>::fail(bytesRes.code, bytesRes.detail);
        const auto& bytes = *bytesRes.value;

        auto ifdsRes = parseDngIfds(bytes.data(), bytes.size());
        if (!ifdsRes.isOk())
            return Result<std::vector<uint16_t>>::fail(ifdsRes.code, ifdsRes.detail);
        const auto& rawIfd = ifdsRes.value->rawIfd;
        const bool bigEndian = ifdsRes.value->header.bigEndian;

        auto layoutRes = validateRawIfd(rawIfd);
        if (!layoutRes.isOk())
            return Result<std::vector<uint16_t>>::fail(layoutRes.code, layoutRes.detail);
        const auto& layout = *layoutRes.value;

        std::vector<uint16_t> out(static_cast<size_t>(layout.width) * layout.height, 0);

        if (layout.tiled) {
            const uint32_t tilesAcross =
                (layout.width + layout.tileWidth - 1) / layout.tileWidth;
            const uint32_t tilesDown =
                (layout.height + layout.tileHeight - 1) / layout.tileHeight;
            const size_t totalTiles = static_cast<size_t>(tilesAcross) * tilesDown;
            if (layout.offsets.size() < totalTiles) {
                return Result<std::vector<uint16_t>>::fail(ErrorCode::Truncated,
                    "dng: missing tile offsets");
            }
            const size_t tileSamples =
                static_cast<size_t>(layout.tileWidth) * layout.tileHeight;
            std::vector<uint16_t> tileBuf(tileSamples);

            size_t tileIdx = 0;
            for (uint32_t ty = 0; ty < layout.height; ty += layout.tileHeight) {
                for (uint32_t tx = 0; tx < layout.width; tx += layout.tileWidth) {
                    const uint64_t off = layout.offsets[tileIdx];
                    const uint64_t cnt = layout.byteCounts[tileIdx];
                    ++tileIdx;
                    if (off > bytes.size() || cnt > bytes.size() - off) {
                        return Result<std::vector<uint16_t>>::fail(ErrorCode::Truncated,
                            "dng: tile data out of bounds");
                    }
                    if (!unpackUncompressedSamples(bytes.data() + off,
                                                   static_cast<size_t>(cnt),
                                                   tileSamples,
                                                   layout.bitsPerSample,
                                                   bigEndian,
                                                   tileBuf.data())) {
                        return Result<std::vector<uint16_t>>::fail(ErrorCode::Truncated,
                            "dng: short tile payload");
                    }
                    const uint32_t copyW = std::min(layout.tileWidth, layout.width - tx);
                    const uint32_t copyH = std::min(layout.tileHeight, layout.height - ty);
                    for (uint32_t r = 0; r < copyH; ++r) {
                        std::memcpy(
                            out.data() + static_cast<size_t>(ty + r) * layout.width + tx,
                            tileBuf.data() + static_cast<size_t>(r) * layout.tileWidth,
                            static_cast<size_t>(copyW) * sizeof(uint16_t));
                    }
                }
            }
        } else {
            const uint32_t numStrips =
                (layout.height + layout.rowsPerStrip - 1) / layout.rowsPerStrip;
            if (layout.offsets.size() < numStrips) {
                return Result<std::vector<uint16_t>>::fail(ErrorCode::Truncated,
                    "dng: missing strip offsets");
            }
            size_t stripIdx = 0;
            for (uint32_t y = 0; y < layout.height; y += layout.rowsPerStrip) {
                const uint32_t rows = std::min(layout.rowsPerStrip, layout.height - y);
                const uint64_t off = layout.offsets[stripIdx];
                const uint64_t cnt = layout.byteCounts[stripIdx];
                ++stripIdx;
                if (off > bytes.size() || cnt > bytes.size() - off) {
                    return Result<std::vector<uint16_t>>::fail(ErrorCode::Truncated,
                        "dng: strip data out of bounds");
                }
                const size_t stripSamples = static_cast<size_t>(layout.width) * rows;
                if (!unpackUncompressedSamples(bytes.data() + off,
                                               static_cast<size_t>(cnt),
                                               stripSamples,
                                               layout.bitsPerSample,
                                               bigEndian,
                                               out.data() + static_cast<size_t>(y) * layout.width)) {
                    return Result<std::vector<uint16_t>>::fail(ErrorCode::Truncated,
                        "dng: short strip payload");
                }
            }
        }

        return Result<std::vector<uint16_t>>::ok(std::move(out));
    }
};

} // namespace

std::unique_ptr<DngFrameReader> createMinimalDngFrameReader() {
    return std::make_unique<MinimalDngFrameReader>();
}

Result<std::unique_ptr<DngSequenceBackend>> DngSequenceBackend::open(
    std::unique_ptr<FrameFileProvider> provider,
    const DngSequenceSpec& spec,
    std::unique_ptr<DngFrameReader> reader) {
    if (!provider) {
        return Result<std::unique_ptr<DngSequenceBackend>>::fail(ErrorCode::BadHeader,
            "openDngSequence: null FrameFileProvider");
    }
    if (!std::isfinite(spec.fps) || spec.fps <= 0.0) {
        return Result<std::unique_ptr<DngSequenceBackend>>::fail(ErrorCode::BadHeader,
            "openDngSequence: fps must be finite and positive");
    }

    const size_t fileCount = provider->count();
    std::vector<int32_t> slotToFile = spec.slotToFile;
    if (slotToFile.empty()) {
        if (fileCount == 0) {
            return Result<std::unique_ptr<DngSequenceBackend>>::fail(ErrorCode::BadHeader,
                "openDngSequence: sequence has no frames");
        }
        slotToFile.resize(fileCount);
        for (size_t i = 0; i < fileCount; ++i)
            slotToFile[i] = static_cast<int32_t>(i);
    } else {
        for (int32_t idx : slotToFile) {
            if (idx >= 0 && static_cast<size_t>(idx) >= fileCount) {
                return Result<std::unique_ptr<DngSequenceBackend>>::fail(ErrorCode::BadHeader,
                    "openDngSequence: slotToFile index out of range");
            }
        }
    }

    if (!reader)
        reader = createMinimalDngFrameReader();

    // Probe the first readable frame to populate sequence geometry & metadata.
    bool probedOk = false;
    DngProbedFrame probed{};
    for (int32_t fileIdx : slotToFile) {
        if (fileIdx < 0) continue;
        const int fd = provider->openFrame(static_cast<size_t>(fileIdx));
        if (fd < 0) continue;
        ScopedFd guard(fd);
        auto res = reader->probe(fd);
        if (!res.isOk())
            return Result<std::unique_ptr<DngSequenceBackend>>::fail(res.code, res.detail);
        probed = std::move(*res.value);
        probedOk = true;
        break;
    }

    if (!probedOk) {
        return Result<std::unique_ptr<DngSequenceBackend>>::fail(ErrorCode::BadHeader,
            "openDngSequence: no readable frame found in sequence");
    }

    auto backend = std::unique_ptr<DngSequenceBackend>(new DngSequenceBackend());
    backend->provider_ = std::move(provider);
    backend->reader_ = std::move(reader);
    backend->fps_ = spec.fps;
    backend->gaps_ = spec.gaps;
    backend->slotToFile_ = std::move(slotToFile);
    backend->baseFrameInfo_ = probed.frameInfo;
    backend->rawMeta_ = std::move(probed.rawMeta);
    backend->identity_ = std::move(probed.identity);
    backend->noiseProfile_ = probed.noiseProfile;
    backend->sensorOrientationDeg_ = probed.sensorOrientationDeg;

    return Result<std::unique_ptr<DngSequenceBackend>>::ok(std::move(backend));
}

int DngSequenceBackend::reopenIndependentFd() const {
    // A DNG sequence spans multiple files supplied on demand via FrameFileProvider.
    return -1;
}

size_t DngSequenceBackend::frameCount() const {
    return slotToFile_.size();
}

FrameInfo DngSequenceBackend::frameInfo(size_t i) const {
    if (i >= slotToFile_.size())
        return FrameInfo{};
    FrameInfo info = baseFrameInfo_;
    info.ptsUs = static_cast<int64_t>(
        std::llround(static_cast<double>(i) * 1000000.0 / fps_));
    return info;
}

int DngSequenceBackend::sensorOrientationDeg() const {
    return sensorOrientationDeg_;
}

std::string DngSequenceBackend::orientationWarning() const {
    return {};
}

Result<std::vector<uint16_t>> DngSequenceBackend::decodeCheckedFd(int fd) {
    ScopedFd guard(fd);
    auto pixels = reader_->readCfa(fd);
    if (!pixels.isOk())
        return pixels;
    const size_t expected =
        static_cast<size_t>(baseFrameInfo_.width) * baseFrameInfo_.height;
    if (pixels.value->size() != expected) {
        return Result<std::vector<uint16_t>>::fail(ErrorCode::Truncated,
            "readFrame: decoded CFA size does not match sequence dimensions");
    }
    return pixels;
}

Result<std::vector<uint16_t>> DngSequenceBackend::readFrame(size_t i) {
    if (i >= slotToFile_.size()) {
        return Result<std::vector<uint16_t>>::fail(ErrorCode::Unsupported,
            "readFrame: index " + std::to_string(i) + " out of range (frameCount="
            + std::to_string(slotToFile_.size()) + ", recovery: use an index < frameCount)");
    }

    const int32_t fileIdx = slotToFile_[i];
    if (fileIdx >= 0) {
        const int fd = provider_->openFrame(static_cast<size_t>(fileIdx));
        if (fd >= 0)
            return decodeCheckedFd(fd);
        // openFrame returned -1 ("missing file"): apply GapPolicy below.
    }

    if (gaps_ == GapPolicy::Black) {
        const size_t n = static_cast<size_t>(baseFrameInfo_.width) * baseFrameInfo_.height;
        return Result<std::vector<uint16_t>>::ok(std::vector<uint16_t>(n, 0));
    }

    // GapPolicy::Hold: search backwards for the nearest readable slot, then
    // forwards if this is a leading gap.
    for (size_t k = i; k > 0; --k) {
        const int32_t prevFile = slotToFile_[k - 1];
        if (prevFile < 0) continue;
        const int fd = provider_->openFrame(static_cast<size_t>(prevFile));
        if (fd >= 0)
            return decodeCheckedFd(fd);
    }
    for (size_t k = i + 1; k < slotToFile_.size(); ++k) {
        const int32_t nextFile = slotToFile_[k];
        if (nextFile < 0) continue;
        const int fd = provider_->openFrame(static_cast<size_t>(nextFile));
        if (fd >= 0)
            return decodeCheckedFd(fd);
    }

    return Result<std::vector<uint16_t>>::fail(ErrorCode::IoError,
        "readFrame: no readable frame available to satisfy Hold gap policy");
}

Result<AudioInfo> DngSequenceBackend::audioInfo() const {
    return Result<AudioInfo>::ok(AudioInfo{0, 0});
}

Result<std::vector<int16_t>> DngSequenceBackend::readAudio() {
    return Result<std::vector<int16_t>>::ok(std::vector<int16_t>{});
}

const RawMeta& DngSequenceBackend::rawMeta() const {
    return rawMeta_;
}

const ContainerIdentity& DngSequenceBackend::containerIdentity() const {
    return identity_;
}

NoiseProfile DngSequenceBackend::noiseProfile(size_t i) const {
    return i < slotToFile_.size() ? noiseProfile_ : NoiseProfile{};
}

} // namespace rawedit
