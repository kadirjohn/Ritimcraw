// DngFixtureWriter — CFA DNG fixtures for desktop tests (feature-expansion
// WP 0.1; consumed by the WP 7.2 DngReader/Lj92 tests). Test code only.
//
// Two routes:
//  1. writeCfaFixtureViaDngWriter: the PRODUCT writer (rawedit::DngWriter,
//     uncompressed, 16-bit, one strip) — "what Ritimcraw itself writes".
//  2. buildCfaDngFixture: a minimal own TIFF layout for what the product
//     writer does not produce: 8..16-bit uncompressed (DNG bit packing:
//     big-endian bit order, no padding at row ends; 8 = bytes, 16 = LE
//     words), Compression 7 (LJ92 via Lj92TestEncoder.h, 1/2/4 components,
//     any predictor), and strip or tile layout. Edge tiles are padded by
//     replicating the last valid column/row; a reader must crop them.
//
// Both routes write little-endian files with one IFD (IFD0 = the raw
// image, NewSubfileType 0) and a minimal colour set (ColorMatrix1,
// CalibrationIlluminant1 D65, AsShotNeutral) so they are valid DNGs.

#pragma once

#include <algorithm>
#include <cstdint>
#include <fstream>
#include <iterator>
#include <string>
#include <vector>

#include <rawedit/DngWriter.h>
#include <rawedit/Source.h>

#include "Lj92TestEncoder.h"
#include "TiffFixtureBuilder.h"

namespace rawedit::testfx {

struct CfaFixtureImage {
    int width = 0;
    int height = 0;
    int bits = 16;
    CfaPattern cfa = CfaPattern::RGGB;
    std::vector<uint16_t> samples; // width * height, row-major
};

// Deterministic CFA content in [0, 2^bits - 1]: a diagonal gradient, a
// per-CFA-slot offset and a small LCG texture (so LJ92 differences are
// neither all zero nor all large).
inline CfaFixtureImage makeCfaFixture(int width, int height, int bits, uint32_t seed = 1,
                                      CfaPattern cfa = CfaPattern::RGGB) {
    CfaFixtureImage img;
    img.width = width;
    img.height = height;
    img.bits = bits;
    img.cfa = cfa;
    img.samples.resize(static_cast<size_t>(width) * height);
    const uint32_t maxV = (1u << bits) - 1u;
    uint32_t lcg = seed;
    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            lcg = lcg * 1664525u + 1013904223u;
            const uint32_t slot = static_cast<uint32_t>((y & 1) * 2 + (x & 1));
            const uint64_t ramp = static_cast<uint64_t>(x + y) * maxV / static_cast<uint64_t>(width + height);
            uint64_t v = ramp / 2 + slot * (maxV / 16) + ((lcg >> 16) & 0x3F);
            if (v > maxV) v = maxV;
            img.samples[static_cast<size_t>(y) * width + x] = static_cast<uint16_t>(v);
        }
    }
    return img;
}

inline std::vector<uint8_t> readFixtureFile(const std::string& path) {
    std::ifstream in(path, std::ios::binary);
    return std::vector<uint8_t>((std::istreambuf_iterator<char>(in)),
                                std::istreambuf_iterator<char>());
}

inline bool writeFixtureFile(const std::string& path, const std::vector<uint8_t>& bytes) {
    std::ofstream out(path, std::ios::binary | std::ios::trunc);
    out.write(reinterpret_cast<const char*>(bytes.data()), static_cast<std::streamsize>(bytes.size()));
    return static_cast<bool>(out);
}

// Route 1: the product writer. The image must be 16-bit-container data
// (any bits <= 16; DngWriter always writes 16-bit samples).
inline Result<void> writeCfaFixtureViaDngWriter(const std::string& path,
                                                const CfaFixtureImage& img,
                                                uint16_t black = 64, uint16_t white = 0) {
    FrameInfo frame;
    frame.width = static_cast<uint32_t>(img.width);
    frame.height = static_cast<uint32_t>(img.height);
    frame.bitDepth = 16;
    frame.cfa = img.cfa;
    frame.activeArea = Rect{0, 0, img.width, img.height};
    RawMeta meta;
    for (uint16_t& b : meta.black) b = black;
    meta.white = white != 0 ? white : static_cast<uint16_t>((1u << img.bits) - 1u);
    return writeCfaDng(path, img.samples.data(), frame, meta);
}

struct DngFixtureSpec {
    int compression = 1;   // 1 uncompressed, 7 LJ92
    bool tiled = false;
    int tileWidth = 0;     // tiled: multiple of 16 per TIFF, even for CFA
    int tileHeight = 0;
    int rowsPerStrip = 0;  // strips: 0 = one strip for the whole image
    int ljComponents = 2;  // compression 7: 1, 2 or 4
    int ljPredictor = 1;   // compression 7: 1..7
    uint16_t black[4] = {64, 64, 64, 64};
    uint32_t white = 0;    // 0 = 2^bits - 1
    std::string uniqueCameraModel = "Ritimcraw Fixture";
};

namespace dngfxdetail {

inline uint8_t cfaColor(CfaPattern p, int i) {
    static const uint8_t k[4][4] = {{0, 1, 1, 2}, {1, 0, 2, 1}, {1, 2, 0, 1}, {2, 1, 1, 0}};
    return k[static_cast<int>(p)][i];
}

// Packs samples per the DNG uncompressed rule.
inline std::vector<uint8_t> packSamples(const std::vector<uint16_t>& s, int bits) {
    std::vector<uint8_t> out;
    if (bits == 16) {
        for (uint16_t v : s) putLe16(out, v);
        return out;
    }
    if (bits == 8) {
        for (uint16_t v : s) out.push_back(static_cast<uint8_t>(v));
        return out;
    }
    uint32_t acc = 0;
    int fill = 0;
    for (uint16_t v : s) {
        acc = (acc << bits) | (v & ((1u << bits) - 1u));
        fill += bits;
        while (fill >= 8) {
            out.push_back(static_cast<uint8_t>(acc >> (fill - 8)));
            fill -= 8;
        }
        acc &= (1u << fill) - 1u;
    }
    if (fill > 0) out.push_back(static_cast<uint8_t>(acc << (8 - fill)));
    return out;
}

// The w x h block at (x0, y0), edge-replicated beyond the image.
inline std::vector<uint16_t> block(const CfaFixtureImage& img, int x0, int y0, int w, int h) {
    std::vector<uint16_t> out(static_cast<size_t>(w) * h);
    for (int y = 0; y < h; ++y) {
        const int sy = std::min(y0 + y, img.height - 1);
        for (int x = 0; x < w; ++x) {
            const int sx = std::min(x0 + x, img.width - 1);
            out[static_cast<size_t>(y) * w + x] = img.samples[static_cast<size_t>(sy) * img.width + sx];
        }
    }
    return out;
}

inline std::vector<uint8_t> encodeBlock(const std::vector<uint16_t>& s, int w, int h,
                                        int bits, const DngFixtureSpec& spec) {
    if (spec.compression == 7) {
        const Lj92Frame f = lj92FrameForCfa(w, h, spec.ljComponents, bits, spec.ljPredictor);
        return encodeLj92(s.data(), f);
    }
    return packSamples(s, bits);
}

} // namespace dngfxdetail

// Route 2: own layout (see the file comment).
inline std::vector<uint8_t> buildCfaDngFixture(const CfaFixtureImage& img,
                                               const DngFixtureSpec& spec) {
    using namespace dngfxdetail;
    TiffBuilder b(42);
    const auto w = static_cast<uint32_t>(img.width);
    const auto h = static_cast<uint32_t>(img.height);
    b.addLongs(254, {0});                                     // NewSubfileType
    b.addLongs(256, {w});                                     // ImageWidth
    b.addLongs(257, {h});                                     // ImageLength
    b.addShorts(258, {static_cast<uint16_t>(img.bits)});      // BitsPerSample
    b.addShorts(259, {static_cast<uint16_t>(spec.compression)});
    b.addShorts(262, {32803});                                // CFA
    b.addShorts(274, {1});                                    // Orientation
    b.addShorts(277, {1});                                    // SamplesPerPixel
    b.addShorts(284, {1});                                    // PlanarConfiguration

    std::vector<std::vector<uint8_t>> blobs;
    if (spec.tiled) {
        const int tw = spec.tileWidth, th = spec.tileHeight;
        b.addLongs(322, {static_cast<uint32_t>(tw)});         // TileWidth
        b.addLongs(323, {static_cast<uint32_t>(th)});         // TileLength
        for (int ty = 0; ty < img.height; ty += th) {
            for (int tx = 0; tx < img.width; tx += tw) {
                blobs.push_back(encodeBlock(block(img, tx, ty, tw, th), tw, th, img.bits, spec));
            }
        }
        b.addBlobs(324, 325, std::move(blobs));               // TileOffsets/ByteCounts
    } else {
        const int rps = spec.rowsPerStrip > 0 ? spec.rowsPerStrip : img.height;
        b.addLongs(278, {static_cast<uint32_t>(rps)});        // RowsPerStrip
        for (int y = 0; y < img.height; y += rps) {
            const int rows = std::min(rps, img.height - y);
            blobs.push_back(encodeBlock(block(img, 0, y, img.width, rows), img.width, rows,
                                        img.bits, spec));
        }
        b.addBlobs(273, 279, std::move(blobs));               // StripOffsets/ByteCounts
    }

    b.addShorts(33421, {2, 2});                               // CFARepeatPatternDim
    b.addBytes(33422, kTiffByte,
               {cfaColor(img.cfa, 0), cfaColor(img.cfa, 1), cfaColor(img.cfa, 2),
                cfaColor(img.cfa, 3)});                       // CFAPattern
    b.addBytes(50706, kTiffByte, {1, 4, 0, 0});               // DNGVersion
    b.addBytes(50707, kTiffByte, {1, 1, 0, 0});               // DNGBackwardVersion
    b.addAscii(50708, spec.uniqueCameraModel);
    b.addBytes(50710, kTiffByte, {0, 1, 2});                  // CFAPlaneColor
    b.addShorts(50711, {1});                                  // CFALayout
    b.addShorts(50713, {2, 2});                               // BlackLevelRepeatDim
    b.addShorts(50714, {spec.black[0], spec.black[1], spec.black[2], spec.black[3]});
    b.addLongs(50717, {spec.white != 0 ? spec.white : (1u << img.bits) - 1u});
    b.addSRationals(50721, {0.8f, -0.2f, -0.05f, -0.4f, 1.2f, 0.2f, -0.05f, 0.15f, 0.6f});
    b.addRationals(50728, {0.5f, 1.0f, 0.6f});                // AsShotNeutral
    b.addShorts(50778, {21});                                 // CalibrationIlluminant1 D65
    return b.build();
}

} // namespace rawedit::testfx
