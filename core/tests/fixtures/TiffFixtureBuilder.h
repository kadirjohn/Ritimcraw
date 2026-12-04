// TiffFixtureBuilder — test-only little-endian single-IFD TIFF builder and
// reader (feature-expansion WP 0.1). Shared by DcpFixtureWriter.h and
// DngFixtureWriter.h; NOT product code (the product writer is
// rawedit::DngWriter, the product readers arrive with WP 6.1 / WP 7.2).
//
// Layout of build(): 8-byte header | IFD0 (entries sorted by tag) |
// external values (word aligned) | blobs (image strips/tiles). Blob offset
// tags are resolved after layout, so a caller only hands over the bytes.
//
// The magic is a parameter: 42 for TIFF/DNG, 0x4352 ("RC") for DCP
// ("IIRC" header).

#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <map>
#include <string>
#include <utility>
#include <vector>

namespace rawedit::testfx {

enum : uint16_t {
    kTiffByte = 1,
    kTiffAscii = 2,
    kTiffShort = 3,
    kTiffLong = 4,
    kTiffRational = 5,
    kTiffUndefined = 7,
    kTiffSRational = 10,
    kTiffFloat = 11,
};

inline size_t tiffTypeSize(uint16_t type) {
    switch (type) {
        case kTiffShort: return 2;
        case kTiffLong: case kTiffFloat: return 4;
        case kTiffRational: case kTiffSRational: return 8;
        default: return 1;
    }
}

inline void putLe16(std::vector<uint8_t>& b, uint16_t v) {
    b.push_back(static_cast<uint8_t>(v));
    b.push_back(static_cast<uint8_t>(v >> 8));
}

inline void putLe32(std::vector<uint8_t>& b, uint32_t v) {
    for (int i = 0; i < 4; ++i) b.push_back(static_cast<uint8_t>(v >> (8 * i)));
}

inline uint16_t getLe16(const uint8_t* p) {
    return static_cast<uint16_t>(p[0] | (p[1] << 8));
}

inline uint32_t getLe32(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) | (static_cast<uint32_t>(p[3]) << 24);
}

// Rationals are written with denominator 10000 (the convention of the
// reference SDK's DCP writer), so fixture values that are multiples of
// 1e-4 round-trip exactly.
constexpr int32_t kRationalDen = 10000;

class TiffBuilder {
public:
    explicit TiffBuilder(uint16_t magic = 42) : magic_(magic) {}

    void add(uint16_t tag, uint16_t type, uint32_t count, std::vector<uint8_t> bytes) {
        entries_[tag] = Entry{type, count, std::move(bytes), -1};
    }

    void addShorts(uint16_t tag, const std::vector<uint16_t>& v) {
        std::vector<uint8_t> b;
        for (uint16_t x : v) putLe16(b, x);
        add(tag, kTiffShort, static_cast<uint32_t>(v.size()), std::move(b));
    }

    void addLongs(uint16_t tag, const std::vector<uint32_t>& v) {
        std::vector<uint8_t> b;
        for (uint32_t x : v) putLe32(b, x);
        add(tag, kTiffLong, static_cast<uint32_t>(v.size()), std::move(b));
    }

    void addAscii(uint16_t tag, const std::string& s) {
        std::vector<uint8_t> b(s.begin(), s.end());
        b.push_back(0);
        add(tag, kTiffAscii, static_cast<uint32_t>(b.size()), std::move(b));
    }

    void addBytes(uint16_t tag, uint16_t type, const std::vector<uint8_t>& v) {
        add(tag, type, static_cast<uint32_t>(v.size()), v);
    }

    void addFloats(uint16_t tag, const std::vector<float>& v) {
        std::vector<uint8_t> b;
        for (float f : v) {
            uint32_t u;
            std::memcpy(&u, &f, 4);
            putLe32(b, u);
        }
        add(tag, kTiffFloat, static_cast<uint32_t>(v.size()), std::move(b));
    }

    void addSRationals(uint16_t tag, const std::vector<float>& v) {
        std::vector<uint8_t> b;
        for (float f : v) {
            putLe32(b, static_cast<uint32_t>(static_cast<int32_t>(std::lround(f * kRationalDen))));
            putLe32(b, static_cast<uint32_t>(kRationalDen));
        }
        add(tag, kTiffSRational, static_cast<uint32_t>(v.size()), std::move(b));
    }

    void addRationals(uint16_t tag, const std::vector<float>& v) {
        std::vector<uint8_t> b;
        for (float f : v) {
            putLe32(b, static_cast<uint32_t>(std::lround(f * kRationalDen)));
            putLe32(b, static_cast<uint32_t>(kRationalDen));
        }
        add(tag, kTiffRational, static_cast<uint32_t>(v.size()), std::move(b));
    }

    // Appends blobs (strips or tiles) after every IFD value and writes
    // their file offsets into offsetsTag and their sizes into countsTag
    // (both LONG, one value per blob).
    void addBlobs(uint16_t offsetsTag, uint16_t countsTag,
                  std::vector<std::vector<uint8_t>> blobs) {
        const auto n = static_cast<uint32_t>(blobs.size());
        std::vector<uint32_t> sizes;
        for (const auto& bl : blobs) sizes.push_back(static_cast<uint32_t>(bl.size()));
        addLongs(countsTag, sizes);
        add(offsetsTag, kTiffLong, n, std::vector<uint8_t>(4u * n, 0));
        entries_[offsetsTag].blobGroup = static_cast<int>(blobGroups_.size());
        blobGroups_.push_back(std::move(blobs));
    }

    std::vector<uint8_t> build() const {
        const uint32_t ifdOff = 8;
        const uint32_t ifdSize = 2 + 12 * static_cast<uint32_t>(entries_.size()) + 4;
        // External values.
        std::map<uint16_t, uint32_t> extOff;
        uint32_t cursor = ifdOff + ifdSize;
        for (const auto& [tag, e] : entries_) {
            if (e.bytes.size() > 4) {
                cursor += cursor & 1u;
                extOff[tag] = cursor;
                cursor += static_cast<uint32_t>(e.bytes.size());
            }
        }
        // Blob offsets.
        std::vector<std::vector<uint32_t>> blobOffsets(blobGroups_.size());
        for (size_t g = 0; g < blobGroups_.size(); ++g) {
            for (const auto& bl : blobGroups_[g]) {
                cursor += cursor & 1u;
                blobOffsets[g].push_back(cursor);
                cursor += static_cast<uint32_t>(bl.size());
            }
        }

        std::vector<uint8_t> out;
        out.reserve(cursor);
        out.push_back('I');
        out.push_back('I');
        putLe16(out, magic_);
        putLe32(out, ifdOff);
        putLe16(out, static_cast<uint16_t>(entries_.size()));
        for (const auto& [tag, e] : entries_) {
            std::vector<uint8_t> bytes = e.bytes;
            if (e.blobGroup >= 0) {
                bytes.clear();
                for (uint32_t o : blobOffsets[static_cast<size_t>(e.blobGroup)]) putLe32(bytes, o);
            }
            putLe16(out, tag);
            putLe16(out, e.type);
            putLe32(out, e.count);
            if (bytes.size() > 4) {
                putLe32(out, extOff.at(tag));
            } else {
                bytes.resize(4, 0);
                out.insert(out.end(), bytes.begin(), bytes.end());
            }
        }
        putLe32(out, 0); // no next IFD
        for (const auto& [tag, e] : entries_) {
            if (e.bytes.size() <= 4) continue;
            out.resize(extOff.at(tag), 0);
            if (e.blobGroup >= 0) {
                for (uint32_t o : blobOffsets[static_cast<size_t>(e.blobGroup)]) putLe32(out, o);
            } else {
                out.insert(out.end(), e.bytes.begin(), e.bytes.end());
            }
        }
        for (size_t g = 0; g < blobGroups_.size(); ++g) {
            for (size_t i = 0; i < blobGroups_[g].size(); ++i) {
                out.resize(blobOffsets[g][i], 0);
                out.insert(out.end(), blobGroups_[g][i].begin(), blobGroups_[g][i].end());
            }
        }
        return out;
    }

private:
    struct Entry {
        uint16_t type = 0;
        uint32_t count = 0;
        std::vector<uint8_t> bytes;
        int blobGroup = -1;
    };
    uint16_t magic_;
    std::map<uint16_t, Entry> entries_; // std::map keeps the IFD ascending
    std::vector<std::vector<std::vector<uint8_t>>> blobGroups_;
};

// --- reader (for fixture smoke tests) -------------------------------------

struct TiffTag {
    uint16_t type = 0;
    uint32_t count = 0;
    std::vector<uint8_t> value; // resolved bytes (inline or external)

    uint32_t u(size_t i = 0) const {
        if (type == kTiffShort) return getLe16(&value[2 * i]);
        if (type == kTiffLong) return getLe32(&value[4 * i]);
        return value[i];
    }
    float f(size_t i) const {
        uint32_t w = getLe32(&value[4 * i]);
        float out;
        std::memcpy(&out, &w, 4);
        return out;
    }
    double rational(size_t i) const {
        const uint32_t n = getLe32(&value[8 * i]);
        const uint32_t d = getLe32(&value[8 * i + 4]);
        if (type == kTiffSRational) {
            return static_cast<double>(static_cast<int32_t>(n)) / static_cast<int32_t>(d);
        }
        return static_cast<double>(n) / d;
    }
    std::string str() const {
        std::string s(value.begin(), value.end());
        while (!s.empty() && s.back() == '\0') s.pop_back();
        return s;
    }
};

struct TiffIfd0 {
    bool ok = false;
    uint16_t magic = 0;
    std::vector<uint16_t> order; // tags in file order
    std::map<uint16_t, TiffTag> tags;
};

// Parses the little-endian header and IFD0 only. ok=false on any bound
// violation (never reads out of range).
inline TiffIfd0 readTiffIfd0(const std::vector<uint8_t>& b) {
    TiffIfd0 r;
    if (b.size() < 8 || b[0] != 'I' || b[1] != 'I') return r;
    r.magic = getLe16(&b[2]);
    const uint32_t ifd = getLe32(&b[4]);
    if (ifd + 2 > b.size()) return r;
    const uint16_t n = getLe16(&b[ifd]);
    if (ifd + 2 + 12ull * n + 4 > b.size()) return r;
    for (uint16_t i = 0; i < n; ++i) {
        const uint8_t* e = &b[ifd + 2 + 12u * i];
        TiffTag t;
        const uint16_t tag = getLe16(e);
        t.type = getLe16(e + 2);
        t.count = getLe32(e + 4);
        const size_t len = tiffTypeSize(t.type) * t.count;
        if (len <= 4) {
            t.value.assign(e + 8, e + 8 + len);
        } else {
            const uint32_t off = getLe32(e + 8);
            if (off + len > b.size()) return r;
            t.value.assign(b.begin() + off, b.begin() + off + static_cast<long>(len));
        }
        r.order.push_back(tag);
        r.tags[tag] = std::move(t);
    }
    r.ok = true;
    return r;
}

} // namespace rawedit::testfx
