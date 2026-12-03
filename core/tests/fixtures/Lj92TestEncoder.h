// Lj92TestEncoder — tiny lossless-JPEG (ITU T.81 process 14, "LJ92")
// encoder for DNG Compression=7 fixtures (feature-expansion WP 0.1; the
// WP 7.2 Lj92 decoder is tested against its output). Test code only:
// correctness over speed, no restart intervals, point transform 0.
//
// Stream: SOI, DHT (one table, class 0 id 0, shared by every component),
// SOF3, SOS (Ss = predictor, Se = 0, Ah/Al = 0), entropy data with 0xFF
// byte stuffing and 1-bit padding, EOI.
//
// Predictors 1..7 per T.81 H.1.2.1 (WP 0.1 needs 1; WP 7.2 also uses 6).
// First row uses Ra, first column uses Rb, the very first sample uses
// 2^(P-1). Arithmetic is modulo 2^16; a difference of 32768 is SSSS 16
// with no extra bits.
//
// Huffman table: fixed canonical code over SSSS 0..16 with lengths
// 2 (x1), 3 (x4), 4 (x2), 7 (x10) — variable lengths on purpose, so a
// decoder's canonical-code build is exercised; never an all-ones code.
//
// CFA tile/strip -> JPEG grid mapping (lj92FrameForCfa): the decoded JPEG
// samples, row-major (jpegW * components per JPEG row), fill the CFA
// tile row-major. 1 component: W x H. 2 components: W/2 x H (one JPEG
// row = one CFA row, the common CinemaDNG layout). 4 components:
// W/2 x H/2 (one JPEG row = two consecutive CFA rows). So the encoder
// input for a tile is simply the tile's samples in row-major order.

#pragma once

#include <cstdint>
#include <cstdlib>
#include <vector>

namespace rawedit::testfx {

struct Lj92Frame {
    int width = 0;      // JPEG samples per line (per component)
    int height = 0;     // JPEG lines
    int components = 1; // 1..4
    int precision = 16; // 2..16
    int predictor = 1;  // 1..7
};

inline Lj92Frame lj92FrameForCfa(int cfaW, int cfaH, int components, int precision,
                                 int predictor = 1) {
    Lj92Frame f;
    f.components = components;
    f.precision = precision;
    f.predictor = predictor;
    if (components == 2) {
        f.width = cfaW / 2;
        f.height = cfaH;
    } else if (components == 4) {
        f.width = cfaW / 2;
        f.height = cfaH / 2;
    } else {
        f.components = 1;
        f.width = cfaW;
        f.height = cfaH;
    }
    return f;
}

namespace lj92detail {

// BITS[1..16] and HUFFVAL for the fixed table (see the file comment).
inline const uint8_t* bits() {
    static const uint8_t b[16] = {0, 1, 4, 2, 0, 0, 10, 0, 0, 0, 0, 0, 0, 0, 0, 0};
    return b;
}

struct Code {
    uint16_t code = 0;
    uint8_t len = 0;
};

// Canonical code assignment (T.81 Annex C), symbol order = HUFFVAL = 0..16.
inline void buildCodes(Code out[17]) {
    const uint8_t* b = bits();
    uint16_t code = 0;
    int sym = 0;
    for (int len = 1; len <= 16; ++len) {
        for (int i = 0; i < b[len - 1]; ++i) {
            out[sym].code = code++;
            out[sym].len = static_cast<uint8_t>(len);
            ++sym;
        }
        code <<= 1;
    }
}

class BitWriter {
public:
    explicit BitWriter(std::vector<uint8_t>& out) : out_(out) {}
    void put(uint32_t value, int n) {
        for (int i = n - 1; i >= 0; --i) {
            acc_ = static_cast<uint8_t>((acc_ << 1) | ((value >> i) & 1u));
            if (++fill_ == 8) emit();
        }
    }
    void flush() {
        while (fill_ != 0) {
            acc_ = static_cast<uint8_t>((acc_ << 1) | 1u);
            if (++fill_ == 8) emit();
        }
    }

private:
    void emit() {
        out_.push_back(acc_);
        if (acc_ == 0xFF) out_.push_back(0x00);
        acc_ = 0;
        fill_ = 0;
    }
    std::vector<uint8_t>& out_;
    uint8_t acc_ = 0;
    int fill_ = 0;
};

inline void marker(std::vector<uint8_t>& o, uint8_t m) {
    o.push_back(0xFF);
    o.push_back(m);
}

inline void be16(std::vector<uint8_t>& o, int v) {
    o.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
    o.push_back(static_cast<uint8_t>(v & 0xFF));
}

} // namespace lj92detail

// samples: f.height rows of f.width * f.components interleaved samples.
inline std::vector<uint8_t> encodeLj92(const uint16_t* samples, const Lj92Frame& f) {
    using namespace lj92detail;
    std::vector<uint8_t> o;
    const int nc = f.components;

    marker(o, 0xD8); // SOI

    marker(o, 0xC4); // DHT
    be16(o, 2 + 1 + 16 + 17);
    o.push_back(0x00); // Tc = 0 (DC/lossless), Th = 0
    for (int i = 0; i < 16; ++i) o.push_back(bits()[i]);
    for (int s = 0; s <= 16; ++s) o.push_back(static_cast<uint8_t>(s));

    marker(o, 0xC3); // SOF3
    be16(o, 8 + 3 * nc);
    o.push_back(static_cast<uint8_t>(f.precision));
    be16(o, f.height);
    be16(o, f.width);
    o.push_back(static_cast<uint8_t>(nc));
    for (int c = 0; c < nc; ++c) {
        o.push_back(static_cast<uint8_t>(c)); // Ci
        o.push_back(0x11);                    // H = V = 1
        o.push_back(0x00);                    // Tq
    }

    marker(o, 0xDA); // SOS
    be16(o, 6 + 2 * nc);
    o.push_back(static_cast<uint8_t>(nc));
    for (int c = 0; c < nc; ++c) {
        o.push_back(static_cast<uint8_t>(c)); // Cs
        o.push_back(0x00);                    // Td = Ta = 0
    }
    o.push_back(static_cast<uint8_t>(f.predictor)); // Ss
    o.push_back(0x00);                              // Se
    o.push_back(0x00);                              // Ah = Al = 0

    Code codes[17];
    buildCodes(codes);
    BitWriter bw(o);
    const int stride = f.width * nc;
    auto at = [&](int x, int y, int c) -> int {
        return samples[static_cast<size_t>(y) * stride + static_cast<size_t>(x) * nc + c];
    };
    for (int y = 0; y < f.height; ++y) {
        for (int x = 0; x < f.width; ++x) {
            for (int c = 0; c < nc; ++c) {
                int pred;
                if (x == 0 && y == 0) {
                    pred = 1 << (f.precision - 1);
                } else if (y == 0) {
                    pred = at(x - 1, y, c);
                } else if (x == 0) {
                    pred = at(x, y - 1, c);
                } else {
                    const int ra = at(x - 1, y, c);
                    const int rb = at(x, y - 1, c);
                    const int rc = at(x - 1, y - 1, c);
                    switch (f.predictor) {
                        case 2: pred = rb; break;
                        case 3: pred = rc; break;
                        case 4: pred = ra + rb - rc; break;
                        case 5: pred = ra + ((rb - rc) >> 1); break;
                        case 6: pred = rb + ((ra - rc) >> 1); break;
                        case 7: pred = (ra + rb) >> 1; break;
                        default: pred = ra; break;
                    }
                }
                int diff = (at(x, y, c) - pred) & 0xFFFF;
                if (diff >= 32768) diff -= 65536;
                const int mag = std::abs(diff);
                int ssss = 0;
                while ((mag >> ssss) != 0) ++ssss;
                bw.put(codes[ssss].code, codes[ssss].len);
                if (ssss > 0 && ssss < 16) {
                    const int extra = diff > 0 ? diff : diff + (1 << ssss) - 1;
                    bw.put(static_cast<uint32_t>(extra), ssss);
                }
            }
        }
    }
    bw.flush();

    marker(o, 0xD9); // EOI
    return o;
}

} // namespace rawedit::testfx
