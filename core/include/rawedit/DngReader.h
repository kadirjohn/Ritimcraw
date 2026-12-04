// rawedit DngReader — DNG / CinemaDNG CFA frame reader (feature-expansion
// WP 7.2, docs/FEATURE_EXPANSION_PLAN.md §4 WP 7.2, decision D9).
//
// v1 scope (D9): PhotometricInterpretation 32803 (CFA, 2x2 RGB pattern),
// SamplesPerPixel 1, BitsPerSample 8..16, Compression 1 (uncompressed) and
// 7 (lossless JPEG, rawedit/Lj92.h), strips or tiles. LinearRaw (34892) and
// every other compression (8 Deflate, 34892 lossy JPEG, 52546 JPEG XL, ...)
// fail with ErrorCode::Unsupported and a message that names them.
//
// TIFF: II or MM, classic 32-bit offsets (no BigTIFF), IFD0 + its SubIFDs
// (330) + the IFD chain. The RAW IFD is the first with NewSubfileType 0
// and PhotometricInterpretation 32803. The colour and CinemaDNG time tags
// are read from IFD0 (falling back to the RAW IFD).
//
// Uncompressed packing (DNG rule): 8 = bytes, 16 = words in the file byte
// order, 9..15 = big-endian bit order with no padding at row ends (each
// strip/tile starts on a byte). 12 and 16 bit have NEON unpackers.
//
// LJ92: the decoded JPEG samples (jpegW * components per JPEG row) fill the
// tile/strip row-major — the CinemaDNG half width x 2 components (and half
// width x half height x 4 components) layouts are that mapping. Tile
// padding beyond the image is cropped. Tiles decode in parallel
// (Parallel.h); every tile writes only its own output rectangle, so the
// result is identical to a serial decode.
//
// Coordinates: everything in DngFrameLayout is relative to the decoded
// buffer (the full ImageWidth x ImageLength), NOT to the ActiveArea:
//   * cfa       = the 2x2 pattern at buffer (0, 0) (the DNG CFAPattern is
//                 relative to the ActiveArea origin; an odd origin shifts it);
//   * black[k]  = black level at buffer 2x2 position k = (y & 1) * 2 + (x & 1)
//                 (RawMeta::black order): BlackLevel over its repeat pattern
//                 plus the mean BlackLevelDeltaH / DeltaV of the columns /
//                 rows of that parity, all averaged per position;
//   * defaultCrop = DefaultCropOrigin/Size moved into buffer coordinates.
// readDngCfa returns the full buffer, LinearizationTable applied (values
// past the table end use its last entry); black is NOT subtracted.
// OpcodeList1/2/3 are not applied in v1: the layout carries
// kDngWarnOpcodeListsIgnored and the frame reader copies it into
// FrameInfo::dngWarnings.

#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

#include <rawedit/Dcp.h>
#include <rawedit/Result.h>
#include <rawedit/Source.h>

namespace rawedit {

struct DngFrameLayout {
    int width = 0, height = 0;
    int bitsPerSample = 0;
    int compression = 0; // 1 or 7
    bool tiled = false;
    // Tiles: TileWidth / TileLength. Strips: width / RowsPerStrip (the last
    // strip holds the remaining rows, unpadded).
    int tileW = 0, tileH = 0;
    std::vector<uint64_t> offsets, byteCounts; // per tile/strip, row-major
    CfaPattern cfa = CfaPattern::RGGB;
    Rect activeArea;  // buffer coordinates
    Rect defaultCrop; // buffer coordinates
    std::vector<uint16_t> linearization; // empty = none
    float black[4] = {0, 0, 0, 0};
    float white = 0;
    int photometric = 0;
    // Additions to the plan's list (needed to decode / report):
    bool bigEndian = false;   // file byte order (16-bit uncompressed samples)
    int orientationDeg = 0;   // TIFF Orientation as degrees CW (0/90/180/270)
    uint32_t warnings = 0;    // kDngWarn* bits (Source.h)
    uint64_t fileSize = 0;
};

// Colour + identity tags of the frame (IFD0, RAW IFD fallback).
struct DngColorTags {
    bool hasProfile = false;
    DcpProfile profile; // profileFromDngIfd(IFD0): matrices, illuminants, tables
    bool hasColorMatrix1 = false;
    float colorMatrix1[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    bool hasForwardMatrix1 = false;
    float forwardMatrix1[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    bool hasCameraCalibration1 = false;
    float cameraCalibration1[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    bool hasAsShotNeutral = false;
    float asShotNeutral[3] = {1, 1, 1};
    bool hasAsShotWhiteXy = false;
    float asShotWhiteXy[2] = {0, 0};
    float analogBalance[3] = {1, 1, 1};
    float baselineExposure = 0;
    std::string uniqueCameraModel, make, model;
    double fNumber = 0;          // 0 = absent
    double focalLength35mm = 0;  // 0 = absent
    NoiseProfile noise;
};

// CinemaDNG time tags (WP 7.3 / 7.5 consume them).
struct DngTimeTags {
    bool hasTimeCodes = false;
    uint8_t timeCodes[8] = {};  // TimeCodes 51043, raw SMPTE bytes
    bool hasFrameRate = false;
    double frameRate = 0;       // FrameRate 51044 (SRATIONAL n/d)
    int32_t frameRateNum = 0, frameRateDen = 0;
    std::string reelName;       // ReelName 51081
};

// Probes one DNG from an fd (pread only; the fd offset is not used and the
// fd is not closed). Reads a prefix first and the whole file only when the
// IFDs reach past it. colorOut / timeOut may be null.
Result<DngFrameLayout> probeDng(int fd, DngColorTags* colorOut, DngTimeTags* timeOut);
// Same, on a whole file already in memory (WP 7.4 prefetch ring).
Result<DngFrameLayout> probeDngFromMemory(const uint8_t* file, size_t size,
                                          DngColorTags* colorOut, DngTimeTags* timeOut);

// Decodes the CFA buffer (width * height) described by `layout` (which must
// come from a probe of the same file). `scratch` holds the compressed bytes
// between calls so a sequence reader reuses one allocation.
Result<void> readDngCfa(int fd, const DngFrameLayout&, std::vector<uint16_t>& out,
                        std::vector<uint8_t>& scratch);
Result<void> readDngCfaFromMemory(const uint8_t* file, size_t size, const DngFrameLayout&,
                                  std::vector<uint16_t>& out);

// DNG uncompressed sample unpack (see the file comment); false when `srcBytes`
// is too short. Exposed for tests and the WP 7.4 prefetcher.
bool unpackDngSamples(const uint8_t* src, size_t srcBytes, size_t count, int bits,
                      bool bigEndian, uint16_t* dst);

} // namespace rawedit
