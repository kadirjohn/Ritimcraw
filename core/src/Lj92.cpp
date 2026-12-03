// rawedit Lj92 — lossless JPEG decoder (see rawedit/Lj92.h).

#include <rawedit/Lj92.h>

#include <climits>
#include <cstring>
#include <string>

namespace rawedit {

namespace {

constexpr int kFastBits = 9;

struct HuffTable {
    bool present = false;
    // Fast lookup on the next kFastBits bits: (length << 8) | symbol, 0 = slow.
    uint16_t fast[1 << kFastBits] = {};
    int32_t maxcode[18] = {};
    int32_t valptr[17] = {};
    int32_t mincode[17] = {};
    uint8_t vals[256] = {};
};

bool buildHuff(const uint8_t counts[16], const uint8_t* vals, int nvals, HuffTable& h) {
    h = HuffTable{};
    std::memcpy(h.vals, vals, static_cast<size_t>(nvals));
    int32_t code = 0;
    int k = 0;
    for (int len = 1; len <= 16; ++len) {
        const int n = counts[len - 1];
        h.valptr[len] = k;
        h.mincode[len] = code;
        for (int i = 0; i < n; ++i) {
            if (len <= kFastBits) {
                const int shift = kFastBits - len;
                const int first = (code + i) << shift;
                const int last = first + (1 << shift);
                for (int f = first; f < last; ++f) {
                    h.fast[f] = static_cast<uint16_t>((len << 8) | vals[k + i]);
                }
            }
        }
        code += n;
        k += n;
        h.maxcode[len] = n > 0 ? code - 1 : -1;
        if (code > (1 << len)) return false; // over-subscribed code
        code <<= 1;
    }
    h.maxcode[17] = INT32_MAX;
    h.present = true;
    return true;
}

// MSB-first bit reader over the entropy-coded segment. Stops at a marker
// (0xFF followed by anything but 0x00) and feeds zero bytes from then on;
// `fake` counts those so an over-read is detectable.
struct BitReader {
    const uint8_t* p = nullptr;
    const uint8_t* end = nullptr;
    uint64_t buf = 0;
    int bits = 0;
    bool atMarker = false;
    uint64_t fake = 0;

    void fill() {
        while (bits <= 56) {
            uint8_t b = 0;
            if (atMarker || p >= end) {
                ++fake;
            } else {
                b = *p;
                if (b == 0xFF) {
                    if (p + 1 < end && p[1] == 0x00) {
                        p += 2;
                    } else {
                        atMarker = true;
                        b = 0;
                        ++fake;
                    }
                } else {
                    ++p;
                }
            }
            buf |= static_cast<uint64_t>(b) << (56 - bits);
            bits += 8;
        }
    }
    uint32_t peek(int n) const { return static_cast<uint32_t>(buf >> (64 - n)); }
    void skip(int n) {
        buf <<= n;
        bits -= n;
    }
    uint32_t get(int n) {
        const uint32_t v = peek(n);
        skip(n);
        return v;
    }
    // True when the decoder consumed bits that were not in the stream.
    bool overrun() const { return fake * 8 > static_cast<uint64_t>(bits); }
};

inline int decodeSymbol(BitReader& br, const HuffTable& h) {
    const uint16_t e = h.fast[br.peek(kFastBits)];
    if (e != 0) {
        br.skip(e >> 8);
        return e & 0xFF;
    }
    const uint32_t code16 = br.peek(16);
    for (int len = 1; len <= 16; ++len) {
        const int32_t c = static_cast<int32_t>(code16 >> (16 - len));
        if (c <= h.maxcode[len]) {
            br.skip(len);
            const int idx = h.valptr[len] + c - h.mincode[len];
            return idx >= 0 && idx < 256 ? h.vals[idx] : -1;
        }
    }
    return -1;
}

// Reads one difference; INT_MIN on a bad code.
inline int decodeDiff(BitReader& br, const HuffTable& h) {
    const int s = decodeSymbol(br, h);
    if (s == 0) return 0;
    if (s == 16) return 32768;
    if (s < 0 || s > 16) return INT_MIN;
    int v = static_cast<int>(br.get(s));
    if (v < (1 << (s - 1))) v -= (1 << s) - 1;
    return v;
}

struct Parsed {
    Lj92Info info;
    HuffTable tables[4];
    int compTable[4] = {0, 0, 0, 0}; // per scan component (frame order)
    size_t entropyStart = 0;
};

uint16_t be16(const uint8_t* p) { return static_cast<uint16_t>((p[0] << 8) | p[1]); }

Result<Parsed> fail(ErrorCode c, const std::string& d) {
    return Result<Parsed>::fail(c, "lj92: " + d);
}

Result<Parsed> parseHeaders(const uint8_t* data, size_t size) {
    if (!data || size < 4 || data[0] != 0xFF || data[1] != 0xD8)
        return fail(ErrorCode::BadHeader, "missing SOI");
    Parsed ps;
    bool haveSof = false;
    int frameIds[4] = {0, 0, 0, 0};
    size_t pos = 2;
    for (;;) {
        if (pos >= size || data[pos] != 0xFF) return fail(ErrorCode::BadHeader, "expected marker");
        while (pos < size && data[pos] == 0xFF) ++pos; // fill bytes
        if (pos >= size) return fail(ErrorCode::Truncated, "marker");
        const uint8_t m = data[pos++];
        if (m == 0xD8 || m == 0xD9 || (m >= 0xD0 && m <= 0xD7) || m == 0x01)
            return fail(ErrorCode::BadHeader, "unexpected marker before SOS");
        if (pos + 2 > size) return fail(ErrorCode::Truncated, "segment length");
        const size_t len = be16(data + pos);
        if (len < 2 || pos + len > size) return fail(ErrorCode::Truncated, "segment");
        const uint8_t* seg = data + pos + 2;
        const size_t segLen = len - 2;
        pos += len;

        if (m == 0xC4) { // DHT
            size_t q = 0;
            while (q < segLen) {
                if (q + 17 > segLen) return fail(ErrorCode::Truncated, "DHT");
                const int tc = seg[q] >> 4, th = seg[q] & 0x0F;
                if (tc != 0 || th > 3) return fail(ErrorCode::Unsupported, "DHT class/id");
                const uint8_t* counts = seg + q + 1;
                int total = 0;
                for (int i = 0; i < 16; ++i) total += counts[i];
                if (total > 256 || q + 17 + total > segLen)
                    return fail(ErrorCode::BadHeader, "DHT counts");
                if (!buildHuff(counts, seg + q + 17, total, ps.tables[th]))
                    return fail(ErrorCode::BadHeader, "DHT code");
                q += 17 + static_cast<size_t>(total);
            }
        } else if (m == 0xC3) { // SOF3
            if (segLen < 6) return fail(ErrorCode::Truncated, "SOF3");
            ps.info.precision = seg[0];
            ps.info.height = be16(seg + 1);
            ps.info.width = be16(seg + 3);
            ps.info.components = seg[5];
            const int nc = ps.info.components;
            if (nc < 1 || nc > 4) return fail(ErrorCode::Unsupported, "component count");
            if (segLen < 6 + 3u * nc) return fail(ErrorCode::Truncated, "SOF3 components");
            if (ps.info.precision < 2 || ps.info.precision > 16)
                return fail(ErrorCode::Unsupported, "precision");
            if (ps.info.width == 0 || ps.info.height == 0)
                return fail(ErrorCode::Unsupported, "zero dimension (DNL)");
            for (int c = 0; c < nc; ++c) {
                frameIds[c] = seg[6 + 3 * c];
                if (seg[7 + 3 * c] != 0x11)
                    return fail(ErrorCode::Unsupported, "sampling factors");
            }
            haveSof = true;
        } else if ((m >= 0xC0 && m <= 0xCF) && m != 0xC4 && m != 0xC8 && m != 0xCC) {
            return fail(ErrorCode::Unsupported, "not a lossless Huffman SOF3 stream");
        } else if (m == 0xDD) { // DRI
            if (segLen < 2) return fail(ErrorCode::Truncated, "DRI");
            ps.info.restartInterval = be16(seg);
        } else if (m == 0xDA) { // SOS
            if (!haveSof) return fail(ErrorCode::BadHeader, "SOS before SOF3");
            const int nc = ps.info.components;
            if (segLen < 1) return fail(ErrorCode::Truncated, "SOS");
            const int ns = seg[0];
            if (ns != nc) return fail(ErrorCode::Unsupported, "multi-scan stream");
            if (segLen < 4 + 2u * ns) return fail(ErrorCode::Truncated, "SOS components");
            bool used[4] = {false, false, false, false};
            for (int s = 0; s < ns; ++s) {
                const int cs = seg[1 + 2 * s];
                const int td = seg[2 + 2 * s] >> 4;
                int fi = -1;
                for (int c = 0; c < nc; ++c) {
                    if (frameIds[c] == cs && !used[c]) {
                        fi = c;
                        break;
                    }
                }
                // Scan order must be frame order for an interleaved scan.
                if (fi != s) return fail(ErrorCode::Unsupported, "scan component order");
                used[fi] = true;
                if (td > 3 || !ps.tables[td].present)
                    return fail(ErrorCode::BadHeader, "missing Huffman table");
                ps.compTable[s] = td;
            }
            const uint8_t* tail = seg + 1 + 2 * ns;
            ps.info.predictor = tail[0];
            ps.info.pointTransform = tail[2] & 0x0F;
            if (ps.info.predictor < 1 || ps.info.predictor > 7)
                return fail(ErrorCode::Unsupported, "predictor");
            if (ps.info.pointTransform >= ps.info.precision)
                return fail(ErrorCode::BadHeader, "point transform");
            ps.entropyStart = pos;
            return Result<Parsed>::ok(std::move(ps));
        }
        // APPn, COM, DQT, DNL, ...: skipped.
    }
}

template <int PRED>
inline int predict(int ra, int rb, int rc) {
    switch (PRED) {
        case 1: return ra;
        case 2: return rb;
        case 3: return rc;
        case 4: return ra + rb - rc;
        case 5: return ra + ((rb - rc) >> 1);
        case 6: return rb + ((ra - rc) >> 1);
        default: return (ra + rb) >> 1;
    }
}

template <int PRED>
Result<void> decodeScan(const uint8_t* data, size_t size, const Parsed& ps, uint16_t* out) {
    const Lj92Info& in = ps.info;
    const int nc = in.components;
    const int w = in.width;
    const size_t stride = static_cast<size_t>(w) * nc;
    const int initPred = 1 << (in.precision - in.pointTransform - 1);
    const HuffTable* tab[4];
    for (int c = 0; c < nc; ++c) tab[c] = &ps.tables[ps.compTable[c]];

    BitReader br;
    br.p = data + ps.entropyStart;
    br.end = data + size;
    br.fill();

    const int ri = in.restartInterval;
    int mcuLeft = ri;
    int nextRst = 0;
    bool resetPending = true; // first sample of the scan

    for (int y = 0; y < in.height; ++y) {
        uint16_t* row = out + static_cast<size_t>(y) * stride;
        const uint16_t* prev = y > 0 ? row - stride : row;
        bool firstLine = (y == 0);
        for (int x = 0; x < w; ++x) {
            if (ri > 0 && mcuLeft == 0) {
                // Restart: the marker must be next in the stream.
                if (br.overrun())
                    return Result<void>::fail(ErrorCode::Truncated, "lj92: entropy data ends early");
                br.fill();
                if (!br.atMarker) return Result<void>::fail(ErrorCode::BadHeader, "lj92: missing RST");
                const uint8_t* q = br.p;
                while (q < br.end && *q == 0xFF) ++q;
                if (q >= br.end || *q != 0xD0 + nextRst)
                    return Result<void>::fail(ErrorCode::BadHeader, "lj92: bad RST marker");
                br.p = q + 1;
                br.buf = 0;
                br.bits = 0;
                br.fake = 0;
                br.atMarker = false;
                br.fill();
                nextRst = (nextRst + 1) & 7;
                mcuLeft = ri;
                resetPending = true;
                firstLine = true;
            }
            for (int c = 0; c < nc; ++c) {
                if (br.bits < 32) br.fill();
                int pred;
                const size_t i = static_cast<size_t>(x) * nc + c;
                if (resetPending) {
                    pred = initPred;
                } else if (firstLine) {
                    pred = row[i - nc];
                } else if (x == 0) {
                    pred = prev[i];
                } else {
                    pred = predict<PRED>(row[i - nc], prev[i], prev[i - nc]);
                }
                const int diff = decodeDiff(br, *tab[c]);
                if (diff == INT_MIN) return Result<void>::fail(ErrorCode::BadHeader, "lj92: bad Huffman code");
                row[i] = static_cast<uint16_t>((pred + diff) & 0xFFFF);
            }
            resetPending = false;
            if (ri > 0) --mcuLeft;
        }
    }
    if (br.overrun()) return Result<void>::fail(ErrorCode::Truncated, "lj92: entropy data ends early");
    return Result<void>::ok();
}

} // namespace

Result<Lj92Info> lj92ReadHeader(const uint8_t* data, size_t size) {
    auto ps = parseHeaders(data, size);
    if (!ps.isOk()) return Result<Lj92Info>::fail(ps.code, ps.detail);
    return Result<Lj92Info>::ok(ps->info);
}

Result<Lj92Info> lj92Decode(const uint8_t* data, size_t size, uint16_t* out, size_t outCapacity) {
    auto ps = parseHeaders(data, size);
    if (!ps.isOk()) return Result<Lj92Info>::fail(ps.code, ps.detail);
    const Lj92Info info = ps->info;
    if (!out || outCapacity < info.sampleCount())
        return Result<Lj92Info>::fail(ErrorCode::Truncated, "lj92: output buffer too small");
    Result<void> r;
    switch (info.predictor) {
        case 1: r = decodeScan<1>(data, size, *ps, out); break;
        case 2: r = decodeScan<2>(data, size, *ps, out); break;
        case 3: r = decodeScan<3>(data, size, *ps, out); break;
        case 4: r = decodeScan<4>(data, size, *ps, out); break;
        case 5: r = decodeScan<5>(data, size, *ps, out); break;
        case 6: r = decodeScan<6>(data, size, *ps, out); break;
        default: r = decodeScan<7>(data, size, *ps, out); break;
    }
    if (!r.isOk()) return Result<Lj92Info>::fail(r.code, r.detail);
    if (info.pointTransform > 0) {
        const size_t n = info.sampleCount();
        const int pt = info.pointTransform;
        for (size_t i = 0; i < n; ++i) out[i] = static_cast<uint16_t>(out[i] << pt);
    }
    return Result<Lj92Info>::ok(info);
}

} // namespace rawedit
