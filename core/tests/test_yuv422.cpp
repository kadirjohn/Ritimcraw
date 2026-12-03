// doctests for rawedit/Yuv422.h (WP 8.2): the ProRes 10-bit 4:2:2 / 4:4:4
// converter. A grey ramp (neutral chroma, the limited-range luma line) and
// the BT.2020 matrix on the primaries, plus the [1,2,1] left co-sited filter.

#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include <doctest.h>

#include <rawedit/Yuv422.h>

#include <cmath>
#include <cstdint>
#include <vector>

using namespace rawedit;

namespace {

struct Frame {
    int w, h, cw;
    std::vector<uint16_t> y, cb, cr;
    Frame(int w_, int h_, bool is444) : w(w_), h(h_), cw(is444 ? w_ : (w_ + 1) / 2),
        y(static_cast<size_t>(w_) * h_), cb(static_cast<size_t>(cw) * h_), cr(static_cast<size_t>(cw) * h_) {}
};

long nearest(double v) { return std::lrint(v); }

}  // namespace

TEST_CASE("grey ramp: limited-range luma line, neutral chroma (8-bit and 16-bit, 4:2:2 and 4:4:4)") {
    // 8-bit: one row of 256 greys.
    const int w = 256;
    std::vector<uint8_t> rgb8(static_cast<size_t>(w) * 3);
    for (int x = 0; x < w; ++x) rgb8[x * 3] = rgb8[x * 3 + 1] = rgb8[x * 3 + 2] = static_cast<uint8_t>(x);
    for (Yuv422Matrix m : {Yuv422Matrix::Bt709, Yuv422Matrix::Bt2020Ncl}) {
        Frame f(w, 1, false);
        REQUIRE(rgb8ToYuv422p10(rgb8.data(), w, 1, m, Yuv422Range::Limited, f.y.data(), f.cb.data(), f.cr.data()));
        for (int x = 0; x < w; ++x) CHECK(f.y[x] == nearest(64.0 + 876.0 * x / 255.0));
        for (int x = 0; x < f.cw; ++x) {
            CHECK(f.cb[x] == 512);
            CHECK(f.cr[x] == 512);
        }
        CHECK(f.y[0] == 64);
        CHECK(f.y[255] == 940);
    }
    // 16-bit: a 4096-step ramp through the full code range, 4:4:4 too.
    const int w16 = 4096;
    std::vector<uint16_t> rgb16(static_cast<size_t>(w16) * 3);
    for (int x = 0; x < w16; ++x) {
        const uint16_t v = static_cast<uint16_t>(x * 65535 / (w16 - 1));
        rgb16[x * 3] = rgb16[x * 3 + 1] = rgb16[x * 3 + 2] = v;
    }
    Frame f422(w16, 1, false);
    Frame f444(w16, 1, true);
    REQUIRE(rgb16ToYuv422p10(rgb16.data(), w16, 1, Yuv422Matrix::Bt2020Ncl, Yuv422Range::Limited,
                             f422.y.data(), f422.cb.data(), f422.cr.data()));
    REQUIRE(rgb16ToYuv444p10(rgb16.data(), w16, 1, Yuv422Matrix::Bt2020Ncl, Yuv422Range::Limited,
                             f444.y.data(), f444.cb.data(), f444.cr.data()));
    for (int x = 0; x < w16; ++x) {
        const double expect = 64.0 + 876.0 * rgb16[x * 3] / 65535.0;
        CHECK(std::fabs(f422.y[x] - expect) <= 0.5 + 1e-3);
        CHECK(f444.y[x] == f422.y[x]);
        CHECK(f444.cb[x] == 512);
        CHECK(f444.cr[x] == 512);
    }
    for (int x = 0; x < f422.cw; ++x) {
        CHECK(f422.cb[x] == 512);
        CHECK(f422.cr[x] == 512);
    }
    // Monotonic.
    for (int x = 1; x < w16; ++x) CHECK(f422.y[x] >= f422.y[x - 1]);
}

TEST_CASE("BT.2020 NCL matrix on the 16-bit primaries (and BT.709 differs)") {
    struct P { uint16_t r, g, b; int y, cb, cr; };
    // Y = 64 + 876 Y', Cb = 512 + 896 (B'-Y') / 1.8814, Cr = 512 + 896 (R'-Y') / 1.4746 (Kr .2627, Kb .0593).
    const P prims[] = {
        {65535, 0, 0, 294, 387, 960},
        {0, 65535, 0, 658, 189, 100},
        {0, 0, 65535, 116, 960, 476},
        {65535, 65535, 65535, 940, 512, 512},
        {0, 0, 0, 64, 512, 512},
    };
    for (const P& p : prims) {
        // A 6x2 solid frame: the filter of a constant is the constant.
        const int w = 6, h = 2;
        std::vector<uint16_t> rgb(static_cast<size_t>(w) * h * 3);
        for (int i = 0; i < w * h; ++i) { rgb[i * 3] = p.r; rgb[i * 3 + 1] = p.g; rgb[i * 3 + 2] = p.b; }
        Frame f(w, h, false);
        REQUIRE(rgb16ToYuv422p10(rgb.data(), w, h, Yuv422Matrix::Bt2020Ncl, Yuv422Range::Limited,
                                 f.y.data(), f.cb.data(), f.cr.data()));
        for (int i = 0; i < w * h; ++i) CHECK(f.y[i] == p.y);
        for (int i = 0; i < f.cw * h; ++i) {
            CHECK(f.cb[i] == p.cb);
            CHECK(f.cr[i] == p.cr);
        }
    }
    // BT.709 red: Y = 64 + 876 * .2126 = 250.2 -> 250 (not 2020's 294).
    std::vector<uint16_t> red(6 * 3, 0);
    for (int i = 0; i < 6; ++i) red[i * 3] = 65535;
    Frame f709(6, 1, false);
    REQUIRE(rgb16ToYuv422p10(red.data(), 6, 1, Yuv422Matrix::Bt709, Yuv422Range::Limited,
                             f709.y.data(), f709.cb.data(), f709.cr.data()));
    CHECK(f709.y[0] == 250);
    CHECK(f709.cr[0] == 960);
}

TEST_CASE("4:2:2 chroma: [1,2,1]/4 left co-sited, edges clamped, odd width, strided planes") {
    // Width 9 (odd): cw = 5, chroma columns sample x = 0, 2, 4, 6, 8.
    // Row 0: one pure-blue pixel at x = 3. Row 1: one at x = 8 (the right edge).
    const int w = 9, h = 2;
    std::vector<uint8_t> rgb(static_cast<size_t>(w) * h * 3, 0);
    rgb[(0 * w + 3) * 3 + 2] = 255;
    rgb[(1 * w + 8) * 3 + 2] = 255;
    const int stride = 16;
    std::vector<uint16_t> y(stride * h), cb(stride * h, 0xFFFF), cr(stride * h, 0xFFFF);
    Yuv422Planes p{y.data(), cb.data(), cr.data(), stride, stride, stride};
    REQUIRE(rgb8ToYuv422p10(rgb.data(), w, h, Yuv422Matrix::Bt709, Yuv422Range::Limited, p));
    // Per-pixel centred Cb of pure blue = 448 (the (1 - Kb) * 896 / (2 (1 - Kb)) half swing).
    CHECK(cb[0] == 512);
    CHECK(cb[1] == 512 + 112);  // x = 2: right neighbour, weight 1/4
    CHECK(cb[2] == 512 + 112);  // x = 4: left neighbour, weight 1/4
    CHECK(cb[3] == 512);
    CHECK(cb[4] == 512);
    CHECK(cb[5] == 0xFFFF);     // past cw: untouched
    const uint16_t* cb1 = cb.data() + stride;
    CHECK(cb1[3] == 512);
    CHECK(cb1[4] == 512 + 336);  // x = 8: (0 + 2*448 + 448 clamped) / 4
    // Luma is untouched by the filter: the blue pixel alone carries it.
    CHECK(y[3] == nearest(64.0 + 876.0 * 0.0722));
    CHECK(y[2] == 64);
}

TEST_CASE("P210 packing (WP 8.3): 10 bits in the high bits of little-endian words, semi-planar chroma") {
    // 3x2 frame, cw = 2: distinct samples so every bit position is visible.
    const int w = 3, h = 2, cw = 2;
    std::vector<uint16_t> y = {0x3FF, 0x001, 0x200, 64, 940, 0x155};
    std::vector<uint16_t> cb = {0x2AA, 512, 0x001, 960};
    std::vector<uint16_t> cr = {0x155, 64, 0x3FF, 0x7FF /* bit 10 set: masked */};
    Yuv422Planes in{y.data(), cb.data(), cr.data(), w, cw, cw};
    const int yRow = 8, uvRow = 12;  // padded strides (bytes)
    std::vector<uint8_t> yBuf(static_cast<size_t>(yRow) * h, 0xEE), uvBuf(static_cast<size_t>(uvRow) * h, 0xEE);
    P210Plane yp{yBuf.data(), yRow, 2};
    P210Plane cbp{uvBuf.data(), uvRow, 4};
    P210Plane crp{uvBuf.data() + 2, uvRow, 4};
    REQUIRE(yuv422p10ToP210(in, w, h, yp, cbp, crp));
    auto word = [](const std::vector<uint8_t>& b, size_t at) { return static_cast<uint16_t>(b[at] | (b[at + 1] << 8)); };
    // Y: value << 6, low 6 bits zero, little-endian.
    CHECK(word(yBuf, 0) == 0xFFC0);
    CHECK(yBuf[0] == 0xC0);
    CHECK(yBuf[1] == 0xFF);
    CHECK(word(yBuf, 2) == 0x0040);
    CHECK(word(yBuf, 4) == 0x8000);
    CHECK(yBuf[6] == 0xEE);  // row padding untouched
    CHECK(word(yBuf, yRow + 0) == (64 << 6));
    CHECK(word(yBuf, yRow + 2) == (940 << 6));
    CHECK(word(yBuf, yRow + 4) == (0x155 << 6));
    // Chroma: Cb, Cr interleaved (Cb at +0, Cr at +2 of each 4-byte pair).
    CHECK(word(uvBuf, 0) == (0x2AA << 6));
    CHECK(word(uvBuf, 2) == (0x155 << 6));
    CHECK(word(uvBuf, 4) == (512 << 6));
    CHECK(word(uvBuf, 6) == (64 << 6));
    CHECK(uvBuf[8] == 0xEE);
    CHECK(word(uvBuf, uvRow + 0) == (0x001 << 6));
    CHECK(word(uvBuf, uvRow + 2) == 0xFFC0);
    CHECK(word(uvBuf, uvRow + 4) == (960 << 6));
    CHECK(word(uvBuf, uvRow + 6) == 0xFFC0);  // 0x7FF masked to 0x3FF
    for (uint16_t v : {uint16_t{0}, uint16_t{1}, uint16_t{0x3FF}}) CHECK((p210Word(v) & 0x3F) == 0);
    // A row stride too small for the plane is refused.
    P210Plane tight{yBuf.data(), 4, 2};
    CHECK_FALSE(yuv422p10ToP210(in, w, h, tight, cbp, crp));
}
