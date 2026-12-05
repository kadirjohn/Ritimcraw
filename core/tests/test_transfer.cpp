// test_transfer — Mi-Log curve + encoded develop.
//
// milog_matches_vendor_lut samples the vendored 65^3 cube
// (third_party/xiaomi-milog/Mi-LogTo709_3DLUT.cube) and compares
// linearToRec709(miLogToLinear(x)) against the LUT's R output. The LUT
// composes curve + Rec.2020->709 gamut + OETF, so exactness is not
// expected (tolerance 2e-2; see the DCTL for the intended composition).

#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include <doctest.h>

#include <rawedit/Color.h>
#include <rawedit/Develop.h>
#include <rawedit/Transfer.h>

#include <cmath>
#include <cstdio>
#include <algorithm>
#include <fstream>
#include <sstream>
#include <string>
#include <vector>

using namespace rawedit;

namespace {

// Minimal .cube parser: LUT_3D_SIZE N then N^3 RGB triplets, red fastest.
// Index order in .cube: data[i + N*j + N^2*k] = (r=i/N, g=j/N, b=k/N).
struct Cube {
    int n = 0;
    std::vector<float> rgb; // n^3 * 3
};

Cube loadCube(const char* path) {
    Cube c;
    std::ifstream in(path);
    REQUIRE(in);
    std::string line;
    while (std::getline(in, line)) {
        if (line.rfind("LUT_3D_SIZE", 0) == 0) {
            std::istringstream ls(line.substr(11));
            ls >> c.n;
            break;
        }
    }
    REQUIRE(c.n > 0);
    c.rgb.reserve(static_cast<size_t>(c.n) * c.n * c.n * 3);
    float r, g, b;
    while (in >> r >> g >> b)
        c.rgb.push_back(r), c.rgb.push_back(g), c.rgb.push_back(b);
    return c;
}

} // namespace

TEST_CASE("milog_matches_vendor_lut") {
    // What the vendored cube actually contains (measured against the
    // whitepaper + DCTL): per-channel Mi-Log decode, then an UNDOCUMENTED
    // filmic tone S-curve (toe lift below 0.018 linear, hard clip at 1.0
    // video for codes >= 0.875, i.e. ~+4.65 stops over 18%), then a slight
    // per-channel display-space gain (G/R ~= 0.988, B/R ~= 0.978 on gray),
    // then the Rec.709 OETF. It is NOT a plain curve+OETF composition, so a
    // whole-domain comparison cannot hold. The whitepaper (Mi-Log_Whitepaper
    // .pdf, Table 1) documents the curve anchors; the cube's baked tone
    // curve is near-identity only for codes in [0.23, 0.36].
    //
    // This test therefore checks, in order:
    //  (a) the whitepaper Table 1 anchors: miLogToLinear(code) equals the
    //      documented scene reflection (0%, 18%, 90%, 1152%) — the curve
    //      itself is the documented, load-bearing part;
    //  (b) 9 points in the cube's near-identity mid region (x in
    //      [0.2344, 0.3594], diagonal): linearToRec709(miLogToLinear(x))
    //      matches the LUT's R output within 2e-2.

    // Whitepaper Table 1 (Mi-Log_Whitepaper.pdf, "Xiaomi Log Curve's
    // encoded signal with scene reflection").
    CHECK(miLogToLinear(0.14742742f) == doctest::Approx(0.0f).epsilon(1e-4));
    CHECK(miLogToLinear(0.45345968f) == doctest::Approx(0.18f).epsilon(1e-4));
    CHECK(miLogToLinear(0.66086763f) == doctest::Approx(0.90f).epsilon(1e-4));
    CHECK(miLogToLinear(1.0f) == doctest::Approx(11.52f).epsilon(1e-4));

    // The cube lives in third_party/; tests run from the repo root.
    Cube cube;
    const char* paths[] = {
        "third_party/xiaomi-milog/Mi-LogTo709_3DLUT.cube",
        "../third_party/xiaomi-milog/Mi-LogTo709_3DLUT.cube",
    };
    bool loaded = false;
    for (const char* p : paths) {
        std::ifstream probe(p);
        if (probe) {
            cube = loadCube(p);
            loaded = true;
            break;
        }
    }
    if (!loaded) {
        WARN_MESSAGE(false, "vendor cube not found — skipping LUT comparison");
        return;
    }
    REQUIRE(cube.n == 65);
    REQUIRE(cube.rgb.size() == static_cast<size_t>(65) * 65 * 65 * 3);

    // 9 grid points on the diagonal, codes 0.2344..0.3594 (indices 15..23
    // of 64), where the LUT's baked tone curve is near-identity.
    int checked = 0;
    for (int i = 15; i <= 23; ++i) {
        const float x = static_cast<float>(i) / 64.0f;
        const size_t idx =
            (static_cast<size_t>(i) + static_cast<size_t>(cube.n) * i +
             static_cast<size_t>(cube.n) * cube.n * i) * 3;
        const float lutR = cube.rgb[idx];
        const float ours = linearToRec709(
            std::max(miLogToLinear(x), 0.0f));
        CHECK_MESSAGE(std::fabs(ours - lutR) < 2e-2f,
                      "x=", x, " ours=", ours, " lut=", lutR);
        ++checked;
    }
    CHECK(checked == 9);

    // The LUT's display output must be monotonic on the diagonal (sanity
    // for the composed transform we model).
    float prev = -1.0f;
    for (int i = 0; i < 65; ++i) {
        const size_t idx =
            (static_cast<size_t>(i) + static_cast<size_t>(cube.n) * i +
             static_cast<size_t>(cube.n) * cube.n * i) * 3;
        CHECK(cube.rgb[idx] >= prev);
        prev = cube.rgb[idx];
    }
}

TEST_CASE("inverse_roundtrip_monotonic") {
    float prev = -1e9f;
    for (int i = 0; i <= 32; ++i) {
        const float x = static_cast<float>(i) / 32.0f;
        const float y = linearToRec709(miLogToLinear(x));
        CHECK(y >= prev);
        prev = y;
    }
}

TEST_CASE("negative_input_clamps_to_R_0") {
    const float r0 = -0.09023729f;
    CHECK(miLogToLinear(-1.0f) == doctest::Approx(r0));
    CHECK(miLogToLinear(-0.001f) == doctest::Approx(r0));
    // Just above zero enters the toe (sqrt(x/c) + R_0 > R_0).
    CHECK(miLogToLinear(0.0f) == doctest::Approx(r0));
    CHECK(miLogToLinear(0.0001f) > r0);
}

TEST_CASE("developEncoded_grade_and_range") {
    // 4x2 semi-planar NV12 frame, neutral gray (limited-range Y=128 -> mid).
    YuvFrame f;
    f.width = 4;
    f.height = 2;
    f.semiPlanar = true;
    f.y.assign(8, 128);
    f.u.assign(4, 128); // interleaved UV, all neutral
    Grade neutral;
    ImageF img = developEncoded(f, neutral, true);
    CHECK(img.w == 4);
    CHECK(img.h == 2);
    // Limited-range Y=128 expands to full-range (128-16)/219 = 0.512, then
    // the Mi-Log curve decodes it.
    const float mid = img.rgb[0];
    CHECK(mid == doctest::Approx(miLogToLinear((128.0f - 16.0f) / 219.0f))
                              .epsilon(1e-5));
    // All pixels equal (neutral chroma).
    for (size_t i = 0; i < img.rgb.size(); ++i)
        CHECK(img.rgb[i] == doctest::Approx(mid).epsilon(1e-6));

    // +2 EV quadruples the output (2^2).
    Grade ev2;
    ev2.exposureEv = 2.0f;
    ImageF img2 = developEncoded(f, ev2, true);
    CHECK(img2.rgb[0] == doctest::Approx(mid * 4.0f).epsilon(1e-4));

    // Warm temp raises R, lowers B.
    Grade warm;
    warm.tempK = 6600.0f;
    ImageF imgW = developEncoded(f, warm, true);
    CHECK(imgW.rgb[0] > mid);
    CHECK(imgW.rgb[2] < mid);
}

TEST_CASE("developEncoded_detail_and_tonemap_stages") {
    // COL-15/COL-16 on the encoded (Mi-Log) path: the same stages 19-21 the
    // MCRAW pipeline runs apply to a decoded, graded encoded frame. On a
    // FLAT frame every stage is a no-op (a flat region's blur equals its
    // value; tonemap off is passthrough), so the neutral look is preserved
    // exactly — the binding requirement.
    YuvFrame f;
    f.width = 8;
    f.height = 8;
    f.semiPlanar = true;
    f.y.assign(64, 128);
    f.u.assign(64, 128);

    Grade neutral;
    ImageF base = developEncoded(f, neutral, true);

    Grade detail;
    detail.sharpness = 100.0f;
    detail.detail = 100.0f;
    detail.tonemap = 0;
    ImageF flat = developEncoded(f, detail, true);
    for (size_t i = 0; i < base.rgb.size(); ++i)
        CHECK(flat.rgb[i] == doctest::Approx(base.rgb[i]).epsilon(1e-7));

    // Tonemap 0 vs the pre-stage output: bit-for-bit.
    Grade off;
    off.tonemap = 0;
    ImageF offImg = developEncoded(f, off, true);
    for (size_t i = 0; i < base.rgb.size(); ++i)
        CHECK(offImg.rgb[i] == base.rgb[i]);

    // ACES and AgX genuinely apply: the flat frame's linear value is
    // miLogToLinear((128-16)/219) ~= 0.28512 (limited-range Y=128 through
    // the Mi-Log curve), and the fits evaluated at that value are the
    // anchors: ACES 0.42036064, AgX 0.58001508 (computed in float64 from
    // the same definitions test_develop locks for the MCRAW path; a flat
    // linear patch through ACES/AgX depends only on the value, not on
    // where the pixels came from).
    Grade aces;
    aces.tonemap = 1;
    ImageF acesImg = developEncoded(f, aces, true);
    CHECK(acesImg.rgb[0] == doctest::Approx(0.42036064f).epsilon(1e-3));
    CHECK(acesImg.rgb[0] > 0.0f);
    CHECK(acesImg.rgb[0] < 1.0f);

    Grade agx;
    agx.tonemap = 2;
    ImageF agxImg = developEncoded(f, agx, true);
    CHECK(agxImg.rgb[0] == doctest::Approx(0.58001508f).epsilon(1e-3));
    CHECK(agxImg.rgb[0] < 1.0f);

    // And a TEXTURED frame really sharpens: a vertical edge in the luma
    // plane gains local contrast with sharpness on, flat rows untouched.
    YuvFrame e;
    e.width = 16;
    e.height = 16;
    e.semiPlanar = true;
    e.y.assign(256, 0);
    e.u.assign(256, 128);
    for (uint32_t row = 0; row < 16; ++row)
        for (uint32_t col = 0; col < 16; ++col)
            e.y[row * 16 + col] = static_cast<uint8_t>(col < 8 ? 96 : 160);
    ImageF edgePlain = developEncoded(e, Grade{}, true);
    Grade sharp;
    sharp.sharpness = 100.0f;
    ImageF edgeSharp = developEncoded(e, sharp, true);
    auto rowRange = [&](const ImageF& img, uint32_t row) {
        float lo = 1e9f, hi = -1e9f;
        for (uint32_t col = 0; col < 16; ++col) {
            const float v = img.rgb[(size_t(row) * 16 + col) * 3 + 1];
            lo = std::min(lo, v);
            hi = std::max(hi, v);
        }
        return hi - lo;
    };
    CHECK(rowRange(edgeSharp, 8) > rowRange(edgePlain, 8) + 0.005f);
    // Flat interior column far from the edge: unchanged to float rounding
    // (the luma sum and blur normalization round, so a flat region can
    // shift by an ulp or two — visually zero, exactly the old look).
    const size_t left = (size_t(8) * 16 + 2) * 3;
    CHECK(std::abs(edgeSharp.rgb[left + 0] - edgePlain.rgb[left + 0]) < 1e-6f);
    CHECK(std::abs(edgeSharp.rgb[left + 1] - edgePlain.rgb[left + 1]) < 1e-6f);
    CHECK(std::abs(edgeSharp.rgb[left + 2] - edgePlain.rgb[left + 2]) < 1e-6f);
}

// ---------------------------------------------------------------------
// E0: bit depth / range / matrix / transfer / primaries are explicit.
// The oracle below is an independent double-precision implementation of
// the SPEC (ITU-R BT.2020 NCL matrix, P010 code extraction, full/limited
// expansion, the Mi-Log DCTL constants, the BT.2020 -> BT.709 matrix of
// ITU-R BT.2087) - it shares no code with Transfer.cpp.
// ---------------------------------------------------------------------
namespace e0 {

double miLogOracle(double x) {
    const double R0 = -0.09023729, Rt = 0.01974185, A = 0.09271529,
                 B = 0.01384578, G = 0.67291850, C = 18.10531998;
    const double Pt = C * (Rt - R0) * (Rt - R0);
    if (x < 0) return R0;
    if (x >= Pt) return std::pow(2.0, (x - G) / A) - B;
    return std::sqrt(x / C) + R0;
}

// BT.2020 NCL: Kr 0.2627, Kb 0.0593 (derived coefficients, not copied).
void ycc2020(double y, double cb, double cr, double rgb[3]) {
    const double Kr = 0.2627, Kb = 0.0593, Kg = 1.0 - Kr - Kb;
    rgb[0] = y + 2.0 * (1.0 - Kr) * cr;
    rgb[2] = y + 2.0 * (1.0 - Kb) * cb;
    rgb[1] = (y - Kr * rgb[0] - Kb * rgb[2]) / Kg;
}

// Linear BT.2020 -> BT.709 (shared D65 white), ITU-R BT.2087 (6 dp).
const double M2020to709[9] = {
     1.660491, -0.587641, -0.072850,
    -0.124550,  1.132900, -0.008349,
    -0.018151, -0.100579,  1.118730};

// Develop one pixel by the spec. codeY/Cb/Cr are 10-bit CODES.
void oraclePixel10(int codeY, int codeCb, int codeCr, bool full, bool gamut,
                   double out[3]) {
    double y, cb, cr;
    if (full) {
        y = codeY / 1023.0;
        cb = (codeCb - 512.0) / 1023.0;
        cr = (codeCr - 512.0) / 1023.0;
    } else {
        y = (codeY - 64.0) / 876.0;
        cb = (codeCb - 512.0) / 896.0;
        cr = (codeCr - 512.0) / 896.0;
    }
    double rgb[3];
    ycc2020(y, cb, cr, rgb);
    for (int i = 0; i < 3; ++i) rgb[i] = miLogOracle(rgb[i]);
    if (gamut) {
        double t[3];
        for (int i = 0; i < 3; ++i)
            t[i] = M2020to709[i * 3] * rgb[0] + M2020to709[i * 3 + 1] * rgb[1] +
                   M2020to709[i * 3 + 2] * rgb[2];
        for (int i = 0; i < 3; ++i) out[i] = t[i];
    } else {
        for (int i = 0; i < 3; ++i) out[i] = rgb[i];
    }
}

void put16(std::vector<uint8_t>& buf, size_t sample, int code10, int lowGarbage = 0) {
    const unsigned word = (static_cast<unsigned>(code10) << 6) | static_cast<unsigned>(lowGarbage & 63);
    buf[sample * 2] = static_cast<uint8_t>(word & 0xFF);
    buf[sample * 2 + 1] = static_cast<uint8_t>(word >> 8);
}

// A P010 frame: w x h luma + (w/2 x h/2) interleaved CbCr, deterministic
// "image" (gradient + chroma patches), 16-bit LE MSB-aligned words.
struct Frame10 {
    YuvFrame f;
    std::vector<int> Y, Cb, Cr; // codes, per luma pixel / per chroma sample
};

Frame10 makeP010(uint32_t w, uint32_t h, bool full, int lowGarbage = 0) {
    Frame10 o;
    o.f.width = w;
    o.f.height = h;
    o.f.semiPlanar = true;
    o.f.bitDepth = 10;
    o.f.fullRange = full;
    o.f.matrix = YuvMatrix::BT2020;
    o.f.transfer = EncodedTransfer::MiLog;
    o.f.primaries = EncodedPrimaries::BT2020;
    o.f.stride = static_cast<int>(w) * 2;
    o.f.uvStride = static_cast<int>(w / 2) * 4;
    o.f.y.assign(static_cast<size_t>(w) * h * 2, 0);
    o.f.u.assign(static_cast<size_t>(w / 2) * (h / 2) * 4, 0);
    const int lo = full ? 0 : 64, hi = full ? 1023 : 940;
    o.Y.resize(static_cast<size_t>(w) * h);
    for (uint32_t r = 0; r < h; ++r)
        for (uint32_t c = 0; c < w; ++c) {
            const int code = lo + static_cast<int>((hi - lo) * (c * 7 + r * 3) / (7 * (w - 1) + 3 * (h - 1)));
            o.Y[r * w + c] = code;
            put16(o.f.y, r * w + c, code, lowGarbage);
        }
    o.Cb.resize(static_cast<size_t>(w / 2) * (h / 2));
    o.Cr.resize(o.Cb.size());
    for (uint32_t r = 0; r < h / 2; ++r)
        for (uint32_t c = 0; c < w / 2; ++c) {
            const int cb = 512 + static_cast<int>(((c * 5 + r * 11) % 17) * 16) - 128;
            const int cr = 512 + static_cast<int>(((c * 13 + r * 3) % 19) * 14) - 126;
            o.Cb[r * (w / 2) + c] = cb;
            o.Cr[r * (w / 2) + c] = cr;
            put16(o.f.u, (r * (w / 2) + c) * 2, cb, lowGarbage);
            put16(o.f.u, (r * (w / 2) + c) * 2 + 1, cr, lowGarbage);
        }
    return o;
}

Grade neutralGrade() {
    Grade g; // tempK 5600, tint 0, exposure 0: unit gains
    return g;
}

} // namespace e0

TEST_CASE("e0_p010_full_bt2020_milog_matches_oracle") {
    for (bool full : {true, false}) {
        auto fr = e0::makeP010(32, 16, full);
        ImageF img = developEncoded(fr.f, e0::neutralGrade(), true);
        REQUIRE(img.w == 32);
        REQUIRE(img.h == 16);
        double worst = 0;
        for (uint32_t r = 0; r < 16; ++r)
            for (uint32_t c = 0; c < 32; ++c) {
                double want[3];
                e0::oraclePixel10(fr.Y[r * 32 + c], fr.Cb[(r / 2) * 16 + c / 2],
                                  fr.Cr[(r / 2) * 16 + c / 2], full, true, want);
                for (int ch = 0; ch < 3; ++ch) {
                    const double got = img.rgb[(r * 32 + c) * 3 + ch];
                    // float vs double; the limit is core's pinned 4-dp sRGB matrix (Color.cpp)
                    // vs the exact BT.2087 matrix (~1e-4 per entry) times the LARGEST channel,
                    // since off-diagonal terms mix a bright neighbour channel (Mi-Log reaches 11.5)
                    const double wmax = std::max({std::fabs(want[0]), std::fabs(want[1]), std::fabs(want[2])});
                    const double tol = 1.5e-3 + 1.2e-3 * wmax;
                    worst = std::max(worst, std::fabs(got - want[ch]) / tol);
                    CHECK_MESSAGE(std::fabs(got - want[ch]) <= tol,
                                  "full=", full, " r=", r, " c=", c, " ch=", ch,
                                  " got=", got, " want=", want[ch]);
                }
            }
        MESSAGE("e0 oracle worst error / tolerance, full=", full, ": ", worst);
    }
}

TEST_CASE("e0_p010_low_bits_are_ignored_and_codes_are_msb_aligned") {
    auto clean = e0::makeP010(16, 8, true, 0);
    auto dirty = e0::makeP010(16, 8, true, 63); // the 6 padding bits set
    ImageF a = developEncoded(clean.f, e0::neutralGrade(), true);
    ImageF b = developEncoded(dirty.f, e0::neutralGrade(), true);
    REQUIRE(a.rgb.size() == b.rgb.size());
    for (size_t i = 0; i < a.rgb.size(); ++i) CHECK(a.rgb[i] == b.rgb[i]);

    // A 10-bit white (full range, code 1023, neutral chroma) is 1.0, NOT
    // 1023/255: the word is read as 10 bits.
    YuvFrame f;
    f.width = 2; f.height = 2; f.bitDepth = 10; f.fullRange = true;
    f.matrix = YuvMatrix::BT2020;
    f.transfer = EncodedTransfer::Linear;
    f.y.assign(8, 0); f.u.assign(8, 0);
    for (int i = 0; i < 4; ++i) e0::put16(f.y, i, 1023);
    e0::put16(f.u, 0, 512); e0::put16(f.u, 1, 512);
    ImageF img = developEncoded(f, e0::neutralGrade(), true);
    for (float v : img.rgb) CHECK(v == doctest::Approx(1.0f).epsilon(1e-5));
}

TEST_CASE("e0_range_expansion_limited_vs_full") {
    // Limited 10-bit: 64 -> 0, 940 -> 1. Full 10-bit: 0 -> 0, 1023 -> 1.
    // Linear transfer so the expansion is observable directly.
    auto gray = [](int code, bool full) {
        YuvFrame f;
        f.width = 2; f.height = 2; f.bitDepth = 10; f.fullRange = full;
        f.matrix = YuvMatrix::BT709;
        f.transfer = EncodedTransfer::Linear;
        f.y.assign(8, 0); f.u.assign(8, 0);
        for (int i = 0; i < 4; ++i) e0::put16(f.y, i, code);
        e0::put16(f.u, 0, 512); e0::put16(f.u, 1, 512);
        return developEncoded(f, e0::neutralGrade(), true).rgb[0];
    };
    CHECK(gray(64, false) == doctest::Approx(0.0f).epsilon(1e-5));
    CHECK(gray(940, false) == doctest::Approx(1.0f).epsilon(1e-5));
    CHECK(gray(0, true) == doctest::Approx(0.0f).epsilon(1e-5));
    CHECK(gray(1023, true) == doctest::Approx(1.0f).epsilon(1e-5));
    CHECK(gray(512, true) == doctest::Approx(512.0f / 1023.0f).epsilon(1e-5));
    CHECK(gray(512, false) == doctest::Approx((512.0f - 64.0f) / 876.0f).epsilon(1e-5));
}

TEST_CASE("e0_gray_stays_gray_through_the_2020_gamut_step") {
    // The BT.2020 -> 709 matrix rows sum to 1 (shared D65 white): neutral
    // stays neutral.
    auto fr = e0::makeP010(8, 8, true);
    for (size_t i = 0; i < fr.f.u.size() / 2; ++i) e0::put16(fr.f.u, i, 512);
    ImageF img = developEncoded(fr.f, e0::neutralGrade(), true);
    for (size_t p = 0; p < img.rgb.size(); p += 3) {
        CHECK(img.rgb[p] == doctest::Approx(img.rgb[p + 1]).epsilon(1e-3));
        CHECK(img.rgb[p] == doctest::Approx(img.rgb[p + 2]).epsilon(1e-3));
    }
}

TEST_CASE("e0_legacy_defaults_are_bit_identical_to_pre_e0") {
    // 8-bit limited NV12, BT.709 flag, defaults: the exact pre-E0 math.
    YuvFrame f;
    f.width = 6; f.height = 4; f.semiPlanar = true;
    f.y.resize(24); f.u.resize(12);
    for (size_t i = 0; i < f.y.size(); ++i) f.y[i] = static_cast<uint8_t>(16 + (i * 9) % 220);
    for (size_t i = 0; i < f.u.size(); ++i) f.u[i] = static_cast<uint8_t>(40 + (i * 23) % 180);
    for (bool bt709 : {true, false}) {
        ImageF img = developEncoded(f, e0::neutralGrade(), bt709);
        for (uint32_t r = 0; r < 4; ++r)
            for (uint32_t c = 0; c < 6; ++c) {
                const float y = f.y[r * 6 + c];
                const float u = f.u[(r / 2) * 6 + (c / 2) * 2];
                const float v = f.u[(r / 2) * 6 + (c / 2) * 2 + 1];
                const float yc = (y - 16.0f) / 219.0f;
                const float cb = (u - 128.0f) / 224.0f;
                const float cr = (v - 128.0f) / 224.0f;
                float rr, gg, bb;
                if (bt709) {
                    rr = yc + 1.5748f * cr;
                    gg = yc - 0.187324f * cb - 0.468124f * cr;
                    bb = yc + 1.8556f * cb;
                } else {
                    rr = yc + 1.402f * cr;
                    gg = yc - 0.344136f * cb - 0.714136f * cr;
                    bb = yc + 1.772f * cb;
                }
                const float want[3] = {miLogToLinear(rr), miLogToLinear(gg), miLogToLinear(bb)};
                for (int ch = 0; ch < 3; ++ch)
                    CHECK(img.rgb[(r * 6 + c) * 3 + ch] == want[ch]);
            }
    }
}

TEST_CASE("e0_sdr_transfers_decode_through_color_h") {
    // A Rec.709-tagged SDR clip must NOT get the Mi-Log inverse.
    YuvFrame f;
    f.width = 2; f.height = 2; f.y.assign(4, 128); f.u.assign(2, 128);
    f.matrix = YuvMatrix::BT709;
    f.transfer = EncodedTransfer::Rec709;
    const float code = (128.0f - 16.0f) / 219.0f;
    ImageF img = developEncoded(f, e0::neutralGrade(), true);
    CHECK(img.rgb[0] == doctest::Approx(decodeTransfer(code, TransferId::Rec709OETF)).epsilon(1e-6));
    f.transfer = EncodedTransfer::Srgb;
    img = developEncoded(f, e0::neutralGrade(), true);
    CHECK(img.rgb[0] == doctest::Approx(decodeTransfer(code, TransferId::Srgb)).epsilon(1e-6));
}

TEST_CASE("mcraw_proxy_transfer_anchors_and_exact_inverse") {
    // The MCRAW neutral develop proxy's curve, version 1 (the 2026-11-28
    // brief's color decision): the two EXACT design anchors and the
    // exact-inverse contract on both segments.
    // Anchor 1: linear 1.0 codes exactly 0.5 (the toe's top — half the
    // code range for the log segment above).
    CHECK(linearToMcrawProxy(1.0f) == doctest::Approx(0.5f).epsilon(1e-6));
    // Anchor 2: linear 16.0 codes exactly 1.0 (four stops of highlight
    // above mid grey reach full code; the log segment spans one octave
    // over its reference 15).
    CHECK(linearToMcrawProxy(16.0f) == doctest::Approx(1.0f).epsilon(1e-6));
    // Negative and zero code to black (the miLog kR0 mirror).
    CHECK(linearToMcrawProxy(-1.0f) == 0.0f);
    CHECK(linearToMcrawProxy(0.0f) == 0.0f);
    // Monotonic over the whole domain (0 .. 32 linear).
    float prev = -1.0f;
    for (int i = 0; i <= 128; ++i) {
        const float c = linearToMcrawProxy(static_cast<float>(i) * 32.0f / 128.0f);
        CHECK(c >= prev);
        prev = c;
    }
    // Exact inverse on both segments (decode(encode(x)) == x): the
    // quantization (the encoder's code depth) is the ONLY loss the proxy
    // carries — the CPU decode reference is exact.
    for (float lin : {0.0f, 1e-4f, 0.01f, 0.1f, 0.25f, 0.5f, 0.9f, 1.0f,
                      1.5f, 2.0f, 4.0f, 8.0f, 16.0f, 24.0f, 32.0f}) {
        CHECK(mcrawProxyToLinear(linearToMcrawProxy(lin)) == doctest::Approx(lin).epsilon(1e-5));
    }
    // The decode never invents a cap: a code above 1.0 decodes above the
    // full-code anchor 16 (the encoder clamps, the decode stays exact).
    CHECK(mcrawProxyToLinear(1.25f) > 16.0f);
    // And that above-full-code linear round-trips too (the same exact
    // inverse, one more octave up the log segment).
    const float above = mcrawProxyToLinear(1.25f);
    CHECK(linearToMcrawProxy(above) == doctest::Approx(1.25f).epsilon(1e-5));
    // The version constant (ProxySignature.mcrawTransferVersion's source).
    CHECK(mcrawProxyTransferVersion() == 1.0f);
}

TEST_CASE("mcraw_proxy_transfer_decodes_through_developEncoded") {
    // The proxy MP4's samples carry the proxy transfer: a
    // McrawProxy-tagged frame decodes through the SAME develop chain an
    // encoded clip rides (the CPU reference of the GPU YUV pass's
    // uTransfer=4). A neutral gray code of 0.5 (the toe's top — the
    // proxy's linear 1.0) round-trips to exactly linear 1.0 after the
    // range expansion + matrix.
    YuvFrame f;
    f.width = 2; f.height = 2; f.y.assign(4, 128); f.u.assign(2, 128);
    f.matrix = YuvMatrix::BT709;
    f.transfer = EncodedTransfer::McrawProxy;
    f.fullRange = true;
    const float code = 128.0f / 255.0f; // full-range gray 128 -> code 0.50196
    ImageF img = developEncoded(f, e0::neutralGrade(), true);
    CHECK(img.rgb[0] == doctest::Approx(mcrawProxyToLinear(code)).epsilon(1e-5));
    // The tag matters: the SAME samples tagged MiLog decode differently
    // (the two curves are never aliases).
    f.transfer = EncodedTransfer::MiLog;
    img = developEncoded(f, e0::neutralGrade(), true);
    CHECK(img.rgb[0] == doctest::Approx(miLogToLinear(code)).epsilon(1e-5));
    CHECK(mcrawProxyToLinear(code) != doctest::Approx(miLogToLinear(code)).epsilon(1e-3));
}

// ---- 12-parity (night 2026-11-28): the McrawProxy Stage 9-20 band -----------

TEST_CASE("parity_encodedRunsToneBand_gates_on_the_tag_only") {
    // The pure gate: ONLY the McrawProxy transfer runs the developCpu band;
    // every encoded kind answers false (the pre-parity contract, bit-identical).
    YuvFrame f;
    f.width = 1; f.height = 1; f.y.assign(1, 128); f.u.assign(1, 128);
    CHECK(encodedRunsToneBand(f) == false); // default transfer = MiLog
    f.transfer = EncodedTransfer::Rec709;
    CHECK(encodedRunsToneBand(f) == false);
    f.transfer = EncodedTransfer::Srgb;
    CHECK(encodedRunsToneBand(f) == false);
    f.transfer = EncodedTransfer::Linear;
    CHECK(encodedRunsToneBand(f) == false);
    f.transfer = EncodedTransfer::MiLog;
    CHECK(encodedRunsToneBand(f) == false);
    f.transfer = EncodedTransfer::McrawProxy;
    CHECK(encodedRunsToneBand(f) == true);
}

TEST_CASE("parity_mcraw_proxy_runs_the_tone_band_and_encoded_kinds_do_not") {
    // The owner's parity finding, CPU-pinned: on a McrawProxy-tagged frame
    // (an MCRAW clip's neutral develop proxy) the Stage 9-20 controls MOVE
    // the developed pixels — the proxy's play path runs the SAME band the
    // original's session runs (applyToneColorStagesCpu, shared). The SAME
    // grade on the SAME samples tagged MiLog does NOTHING (the encoded
    // band stays off; its grading rides the per-pixel loop + the node
    // chain), which is the pre-parity behavior bit-identical.
    auto frame = [](EncodedTransfer t) {
        YuvFrame f;
        f.width = 4; f.height = 4;
        f.matrix = YuvMatrix::BT709;
        f.transfer = t;
        f.fullRange = true;
        f.y.assign(16, 0);
        f.u.assign(8, 128);
        // A ramp through the SHADOWS band: the proxy's toe maps gray codes
        // 12..59 to linear 0.009..0.21 (code 0.5 = linear 1.0 — the curve
        // is steep), so smoothstepf(0.18, 0, mx) is non-zero for the first
        // rows; codes 60+ are above the band (weight 0).
        for (int i = 0; i < 16; ++i) f.y[static_cast<size_t>(i)] = static_cast<uint8_t>(12 + i * 3);
        return f;
    };

    // shadows +40 lifts the dark pixels only (smoothstep-weighted gain);
    // on the McrawProxy frame the dark samples must move.
    Grade toned = e0::neutralGrade();
    toned.shadows = 40.0f;

    {
        ImageF neutral = developEncoded(frame(EncodedTransfer::McrawProxy), e0::neutralGrade(), true);
        ImageF lifted = developEncoded(frame(EncodedTransfer::McrawProxy), toned, true);
        float moved = 0.0f;
        for (size_t i = 0; i < neutral.rgb.size(); i += 3) {
            const float d = std::fabs(lifted.rgb[i] - neutral.rgb[i]);
            if (d > moved) moved = d;
        }
        CHECK(moved > 0.01f); // the shadows control acted on the proxy path
    }
    {
        // The SAME grade on the SAME samples tagged MiLog: bit-identical
        // (shadows rides the node chain for the encoded kinds, never here).
        ImageF neutral = developEncoded(frame(EncodedTransfer::MiLog), e0::neutralGrade(), true);
        ImageF same = developEncoded(frame(EncodedTransfer::MiLog), toned, true);
        for (size_t i = 0; i < neutral.rgb.size(); ++i)
            CHECK(same.rgb[i] == neutral.rgb[i]);
    }
}

TEST_CASE("parity_mcraw_proxy_band_double_application_guard") {
    // exposure/temp/tint are applied in developEncoded's per-pixel loop;
    // the band call must NOT re-apply them (stages 14/16/17). Pinned here:
    // a +1 EV exposure on the proxy path moves the pixels by exactly 2x
    // (the loop's own gain), not 4x (2^1 * 2^1 — the double-application
    // signature), and the band's stages 9-13/15/18-20 still ride on top.
    YuvFrame f;
    f.width = 4; f.height = 4;
    f.matrix = YuvMatrix::BT709;
    f.transfer = EncodedTransfer::McrawProxy;
    f.fullRange = true;
    f.y.assign(16, 0);
    f.u.assign(8, 128);
    for (int i = 0; i < 16; ++i) f.y[static_cast<size_t>(i)] = static_cast<uint8_t>(64 + i * 8);

    ImageF neutral = developEncoded(f, e0::neutralGrade(), true);
    Grade ev = e0::neutralGrade();
    ev.exposureEv = 1.0f;
    ImageF exposed = developEncoded(f, ev, true);
    for (size_t i = 0; i < neutral.rgb.size(); ++i)
        CHECK(exposed.rgb[i] == doctest::Approx(neutral.rgb[i] * 2.0f).epsilon(1e-3));

    // asShot-pinned WB (the band copy's pin): a temp grade with asShot TRUE
    // applies the loop's own gains (which are temp-derived); the band must
    // add NOTHING on top. With asShot true the band's 16/17 are skipped by
    // their own gate, so the loop's gains are the only WB: the value is the
    // loop's formula, pinned exactly.
    Grade warm = e0::neutralGrade();
    warm.tempK = 8000.0f; // asShot stays true (neutralGrade's default)
    ImageF warmed = developEncoded(f, warm, true);
    const float t = 8000.0f - 5600.0f;
    const float gainR = 1.0f + t * 0.002f;
    const float gainG = 1.0f;
    const float gainB = 1.0f - t * 0.002f;
    for (size_t i = 0; i < neutral.rgb.size(); i += 3) {
        CHECK(warmed.rgb[i + 0] == doctest::Approx(neutral.rgb[i + 0] * gainR).epsilon(1e-3));
        CHECK(warmed.rgb[i + 1] == doctest::Approx(neutral.rgb[i + 1] * gainG).epsilon(1e-3));
        CHECK(warmed.rgb[i + 2] == doctest::Approx(neutral.rgb[i + 2] * gainB).epsilon(1e-3));
    }
}

TEST_CASE("parity_mcraw_proxy_full_band_matches_developCpus_stage_math") {
    // The parity contract's core: a black-point + contrast + saturation
    // grade on a McrawProxy frame applies the SAME per-pixel math
    // applyToneColorStagesCpu runs for the ORIGINAL's session. The
    // reference here is the function itself (the E7 reuse contract: the
    // band is SHARED, never re-implemented), evaluated on the same
    // decoded pixels developEncoded handed over.
    YuvFrame f;
    f.width = 4; f.height = 4;
    f.matrix = YuvMatrix::BT709;
    f.transfer = EncodedTransfer::McrawProxy;
    f.fullRange = true;
    f.y.assign(16, 0);
    f.u.assign(8, 128);
    for (int i = 0; i < 16; ++i) f.y[static_cast<size_t>(i)] = static_cast<uint8_t>(64 + i * 8);

    Grade toned = e0::neutralGrade();
    toned.blackPoint = 25.0f;
    toned.contrast = 30.0f;
    toned.saturation = 50.0f;

    ImageF img = developEncoded(f, toned, true);

    // The reference: neutral decode (the same per-pixel loop), then the
    // shared band on the copy the develop itself uses (the band's own
    // stage order, its own float ops — this is the same call the
    // production path made, so the check is order-pinning, not a
    // re-derivation).
    ImageF ref = developEncoded(f, e0::neutralGrade(), true);
    Grade bandGrade = toned;
    bandGrade.exposureEv = 0.0f; // the same neutralization the develop applies
    bandGrade.asShot = true;     // (stages 14/16/17 ride the loop, not the band)
    applyToneColorStagesCpu(ref, bandGrade);

    for (size_t i = 0; i < img.rgb.size(); ++i)
        CHECK(img.rgb[i] == doctest::Approx(ref.rgb[i]).epsilon(1e-5));
}

// ---- A2 (12-parity): the Raw Log / Bypass input choice ---------------------

TEST_CASE("a2_miLogBypass_passes_sample_codes_straight_through") {
    // The bypass contract: a MiLogBypass-tagged frame's transfer decode is a
    // NO-OP — the sample code IS the working-space value (the flat log
    // picture the user grades with their own LUT / node CST). The SAME
    // samples tagged MiLog decode through miLogToLinear (the two are never
    // aliases); tagged Linear they are the bypass's exact twin.
    YuvFrame f;
    f.width = 2; f.height = 2; f.y.assign(4, 128); f.u.assign(2, 128);
    f.matrix = YuvMatrix::BT709;
    f.fullRange = true;
    const float code = 128.0f / 255.0f; // full-range neutral gray's expanded code
    f.transfer = EncodedTransfer::MiLogBypass;
    ImageF bypassed = developEncoded(f, e0::neutralGrade(), true);
    CHECK(bypassed.rgb[0] == doctest::Approx(code).epsilon(1e-5)); // no curve, no clamp
    // The Linear tag is the bypass's exact twin (both are passthroughs).
    f.transfer = EncodedTransfer::Linear;
    ImageF linear = developEncoded(f, e0::neutralGrade(), true);
    CHECK(linear.rgb[0] == doctest::Approx(bypassed.rgb[0]).epsilon(1e-6));
    // The MiLog tag decodes differently (the curves are never aliases).
    f.transfer = EncodedTransfer::MiLog;
    ImageF milog = developEncoded(f, e0::neutralGrade(), true);
    CHECK(milog.rgb[0] == doctest::Approx(miLogToLinear(code)).epsilon(1e-5));
    CHECK(milog.rgb[0] != doctest::Approx(bypassed.rgb[0]).epsilon(1e-3));
}

TEST_CASE("a2_miLogBypass_keeps_the_tone_band_off") {
    // The bypass is an ENCODED-kind input choice, not an MCRAW proxy: the
    // Stage 9-20 band stays OFF exactly like every other encoded kind (the
    // pre-parity contract; the band is the McrawProxy path's own).
    YuvFrame f;
    f.width = 4; f.height = 4;
    f.matrix = YuvMatrix::BT709;
    f.transfer = EncodedTransfer::MiLogBypass;
    f.fullRange = true;
    f.y.assign(16, 0);
    f.u.assign(8, 128);
    for (int i = 0; i < 16; ++i) f.y[static_cast<size_t>(i)] = static_cast<uint8_t>(12 + i * 3);
    CHECK(encodedRunsToneBand(f) == false);
    Grade toned = e0::neutralGrade();
    toned.shadows = 40.0f;
    ImageF neutral = developEncoded(f, e0::neutralGrade(), true);
    ImageF lifted = developEncoded(f, toned, true);
    for (size_t i = 0; i < neutral.rgb.size(); ++i)
        CHECK(lifted.rgb[i] == neutral.rgb[i]); // the band never ran
}

// ---- F-03 Group 1 (night 2026-11-29): Samsung Log + Apple Log 2 -------------
//
// The two phone-log curves' encoded entrances. The Samsung whitepaper's
// equations are IMAGES in the PDF (pp. 5-6); the constants were extracted
// by rendering the pages at 400-600 dpi + OCR and then LOCKED against the
// paper's own Table 1 (p. 6) anchors — every TEST_CASE below that checks
// a printed table value is that lock. The Apple Log 2 whitepaper is
// text-extractable (pp. 4-5, constants verbatim).

TEST_CASE("f03_samsung_log_whitepaper_table_1_anchors") {
    // Samsung Log White Paper_En.pdf Table 1 (p. 6): scene reflection ->
    // float encoded value. The paper prints six digits; the curve
    // reproduces them exactly at the constants' printed precision.
    // x=0 (Black level, -12 stops): 0.125124
    CHECK(linearToSamsungLog(0.0f) == doctest::Approx(0.125124f).epsilon(1e-5));
    // x=0.01 (1% Black, -4.17 stops): 0.206562 — the branch cut x_t itself;
    // the UPPER piece (a1/B1/Y1 at 9 significant digits) owns it.
    CHECK(linearToSamsungLog(0.01f) == doctest::Approx(0.206562f).epsilon(1e-5));
    // x=0.18 (Middle Gray, 0 stops): 0.527859
    CHECK(linearToSamsungLog(0.18f) == doctest::Approx(0.527859f).epsilon(1e-5));
    // x=0.90 (90% White, +2.32 stops): 0.708700
    CHECK(linearToSamsungLog(0.90f) == doctest::Approx(0.708700f).epsilon(1e-5));
    // x=12.0 (White limit, +6 stops): 1.0 — the log segment is unbounded,
    // 12.0 is the paper's own top anchor.
    CHECK(linearToSamsungLog(12.0f) == doctest::Approx(1.0f).epsilon(1e-5));
}

TEST_CASE("f03_samsung_log_decode_matches_the_encode_anchors") {
    // The DECODE side (samsungLogToLinear — the encoded-source entrance
    // developEncoded actually runs) inverts the same table: feeding the
    // Table 1 float codes back must return the scene reflectances.
    CHECK(samsungLogToLinear(0.125124f) == doctest::Approx(0.0f).epsilon(1e-4));
    CHECK(samsungLogToLinear(0.206562f) == doctest::Approx(0.01f).epsilon(1e-4));
    CHECK(samsungLogToLinear(0.527859f) == doctest::Approx(0.18f).epsilon(1e-4));
    CHECK(samsungLogToLinear(0.708700f) == doctest::Approx(0.90f).epsilon(1e-4));
    CHECK(samsungLogToLinear(1.0f) == doctest::Approx(12.0f).epsilon(1e-4));
    // Below code 0 the decode clamps to the paper's x0 = -0.05 (the
    // inverse's own third branch, "x = x_0, if y < 0").
    CHECK(samsungLogToLinear(-0.25f) == -0.05f);
}

TEST_CASE("f03_samsung_log_roundtrip_and_branch_seam_both_sides") {
    // The round trip the brief pins (decode side, code domain):
    // encode(decode(y)) == y over [0, 1.2] (two stops past full code) —
    // the DECODE is the load-bearing direction (developEncoded consumes
    // codes), and it round-trips at float precision (<= 1e-7, the brief's
    // 1e-6 bound with room). The paper prints a2/B2/Y2 at 5-6 significant
    // digits (a1/B1/Y1 at 9), so the pieces meet at the cut with a ~4e-6
    // seam in the OTHER direction (see the scene-domain check below).
    {
        float worst = 0.0f;
        for (int i = 0; i <= 2000; ++i) {
            const float y = (1.2f * i) / 2000.0f;
            const float err = std::fabs(linearToSamsungLog(samsungLogToLinear(y)) - y);
            if (err > worst) worst = err;
        }
        CHECK(worst < 1e-6f);
    }
    // The scene-domain loop (decode(encode(x)) == x over x in [x0, 16]):
    // exact to float through the whole toe, and on the log segment the
    // 10^ / log10 float pair accumulates ~1e-5 at 16 (two stops past the
    // paper's own 12.0 anchor) — the documented float bound, still 4x
    // tighter than the code step (1/64 = 1.6e-2) any 10-bit pipeline
    // ever sees.
    {
        float worst = 0.0f;
        for (int i = 0; i <= 2000; ++i) {
            const float x = -0.05f + (16.05f * i) / 2000.0f;
            const float err = std::fabs(samsungLogToLinear(linearToSamsungLog(x)) - x);
            if (err > worst) worst = err;
        }
        CHECK(worst < 2e-5f);
    }
    // Branch seam y_t = 0.206561909 — BOTH sides. The upper piece at the
    // cut (x_t = 0.01 exactly):
    CHECK(linearToSamsungLog(0.01f) == doctest::Approx(0.206561909f).epsilon(1e-6));
    // The lower piece's limit as x -> x_t from BELOW decodes back to x_t:
    // the decode's cut uses the paper's full-precision y_t, so decoding
    // y_t - 1e-9 (lower branch) must land near 0.01 — continuity of the
    // DECODE (what the pipeline consumes), seam <= 1e-3 in x.
    CHECK(std::fabs(samsungLogToLinear(0.206561909f - 1e-9f) - 0.01f) < 1e-3f);
    // Monotonic decode over the full code range INCLUDING the seam: a
    // 65-step sweep (the same grid the vendor cube samples) never
    // decreases — the load-bearing property the 65³ LUT oracle pins.
    {
        float prev = -1e9f;
        for (int i = 0; i <= 64; ++i) {
            const float y = static_cast<float>(i) / 64.0f;
            const float x = samsungLogToLinear(y);
            CHECK(x >= prev);
            prev = x;
        }
    }
}

TEST_CASE("f03_samsung_log_out_of_range_and_negatives_preserved") {
    // >1 codes decode ABOVE scene 12 (the white limit) — the delivery
    // policy owns clamping, the decode never invents a cap.
    CHECK(samsungLogToLinear(1.2f) > 12.0f);
    // Negative CODES clamp to x0 (the paper's third branch); negative
    // SCENE LINEAR (x < x0 = -0.05) codes to 0 — the encode's own floor.
    CHECK(linearToSamsungLog(-0.06f) == 0.0f);
    CHECK(linearToSamsungLog(-0.05f) == doctest::Approx(0.0f).epsilon(1e-4));
}

TEST_CASE("f03_samsung_log_develops_through_developEncoded_with_bt2020_fold") {
    // The curve's encoded entrance as developEncoded consumes it: a
    // SamsungLog-tagged frame with BT2020 primaries (the whitepaper's
    // Table 2, p. 7) decodes through samsungLogToLinear and folds to the
    // Rec.709 working space in linear light — the same order the Mi-Log
    // path runs (YcbcrToRgb -> DecodeTransfer -> GamutToWorking).
    YuvFrame f;
    f.width = 2; f.height = 2; f.y.assign(4, 128); f.u.assign(2, 128);
    f.matrix = YuvMatrix::BT709;
    f.fullRange = true;
    const float code = 128.0f / 255.0f;
    f.transfer = EncodedTransfer::SamsungLog;
    f.primaries = EncodedPrimaries::BT2020;
    ImageF img = developEncoded(f, e0::neutralGrade(), true);
    // Reference: decode then the gamut fold, both by the same core calls
    // (the test pins the ORDER, not a second implementation).
    float gm[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    gamutToGamut(GamutId::Rec2020, GamutId::Rec709, gm);
    const float lin = samsungLogToLinear(code);
    const float want = gm[0] * lin + gm[1] * lin + gm[2] * lin;
    CHECK(img.rgb[0] == doctest::Approx(want).epsilon(1e-5));
    // And the curve tag actually matters: the same frame tagged MiLog
    // decodes differently (the curves are never aliases).
    f.transfer = EncodedTransfer::MiLog;
    ImageF milog = developEncoded(f, e0::neutralGrade(), true);
    CHECK(milog.rgb[0] != doctest::Approx(img.rgb[0]).epsilon(1e-3));
}

TEST_CASE("f03_samsung_log_matches_the_65_cube_oracle_on_the_gray_axis") {
    // The vendor 65^3 oracle (Samsung Log to Rec709 3DLUT v1.0, vendored
    // under third_party/samsung-log/). MEASURED against this codebase: the
    // cube composes Samsung Log decode + a CREATIVE LOOK (a ~+0.5 stop
    // exposure lift at gray and a warm channel split — R != G != B on the
    // NEUTRAL axis, lut[32] R-B = -1.2e-4, lut[50] R-B = -1.0e-3), not a
    // pure curve + gamut + OETF chain — so an ABSOLUTE value comparison
    // against a technical chain cannot hold (the Mi-Log cube carries the
    // same baked look; test_transfer's milog_matches_vendor_lut records
    // the analogous finding and narrows to the near-identity band).
    //
    // What the oracle CAN pin — and what this test pins — is the DECODE's
    // ordering and continuity: every one of the 65 gray-axis inputs
    // decodes STRICTLY monotonic (the look never reorders), the decoded
    // values bracket the branch cut x_t = 0.01 smoothly (a wrong lower
    // piece — e.g. log10(x + B2) instead of log10(B2 - x) — produces a
    // DECREASING lower segment and fails here), and the cube's own output
    // is monotonic in the decoded scene value (the composed transform is
    // a function of the decode, so the decode's ordering is the shared
    // property). Tolerance note: the cube's 65-step quantization (1/64
    // code steps, ~1/255 display steps after the look) is the only
    // numeric wiggle the ordering checks could see; no value tolerance is
    // asserted at all because the look forbids it.
    Cube cube;
    const char* paths[] = {
        "third_party/samsung-log/SamsungLog_to_Rec709_3DLUT_v1.0.cube",
        "../third_party/samsung-log/SamsungLog_to_Rec709_3DLUT_v1.0.cube",
    };
    bool loaded = false;
    for (const char* p : paths) {
        std::ifstream probe(p);
        if (probe) {
            cube = loadCube(p);
            loaded = true;
            break;
        }
    }
    if (!loaded) {
        WARN_MESSAGE(false, "samsung cube not found — skipping LUT comparison");
        return;
    }
    REQUIRE(cube.n == 65);
    REQUIRE(cube.rgb.size() == static_cast<size_t>(65) * 65 * 65 * 3);

    // (a) the decode is strictly monotonic over the cube's input grid,
    //     bracketing the branch cut (idx 13/14 straddle y_t = 0.2066);
    float prevX = -1e9f;
    for (int i = 0; i < 65; ++i) {
        const float y = static_cast<float>(i) / 64.0f;
        const float x = samsungLogToLinear(y);
        CHECK(x > prevX);
        prevX = x;
    }
    // the cut brackets: idx 13 (y = 0.203125) decodes below x_t = 0.01,
    // idx 14 (y = 0.21875) above it.
    CHECK(samsungLogToLinear(13.0f / 64.0f) < 0.01f);
    CHECK(samsungLogToLinear(14.0f / 64.0f) > 0.01f);
    // (b) the cube's gray-axis output is monotonic in the decoded scene
    //     value: compose L(x) with our decode and the pair stays ordered.
    float prevOut = -1e9f;
    for (int i = 0; i < 65; ++i) {
        const size_t idx =
            (static_cast<size_t>(i) + static_cast<size_t>(cube.n) * i +
             static_cast<size_t>(cube.n) * cube.n * i) * 3;
        const float g = cube.rgb[idx + 1]; // G: the axis's neutral channel
        CHECK(g >= prevOut);
        prevOut = g;
    }
    // (c) the look is real (the reason no absolute comparison is honest):
    //     R != B on the neutral axis at the top of the cube.
    {
        const size_t idx =
            (static_cast<size_t>(64) + static_cast<size_t>(cube.n) * 64 +
             static_cast<size_t>(cube.n) * cube.n * 64) * 3;
        CHECK(std::fabs(cube.rgb[idx] - cube.rgb[idx + 2]) > 1e-4f);
    }
}

TEST_CASE("f03_apple_log_2_whitepaper_table_anchors") {
    // Apple_Log_2_White_Paper.pdf p. 4 table: scene reflection -> float
    // encoded value. All four anchors at the paper's six printed digits.
    CHECK(linearToAppleLog2(0.0f) == doctest::Approx(0.150477f).epsilon(1e-5));
    CHECK(linearToAppleLog2(0.18f) == doctest::Approx(0.488272f).epsilon(1e-5));
    CHECK(linearToAppleLog2(0.90f) == doctest::Approx(0.681686f).epsilon(1e-5));
    // 1200% white (12.0) codes 1.0 exactly.
    CHECK(linearToAppleLog2(12.0f) == doctest::Approx(1.0f).epsilon(1e-5));
}

TEST_CASE("f03_apple_log_2_decode_matches_the_encode_anchors") {
    // The decode side inverts the table's own codes.
    CHECK(appleLog2ToLinear(0.150477f) == doctest::Approx(0.0f).epsilon(1e-4));
    CHECK(appleLog2ToLinear(0.488272f) == doctest::Approx(0.18f).epsilon(1e-4));
    CHECK(appleLog2ToLinear(0.681686f) == doctest::Approx(0.90f).epsilon(1e-4));
    CHECK(appleLog2ToLinear(1.0f) == doctest::Approx(12.0f).epsilon(1e-4));
    // P < 0 clamps to R0 (the whitepaper's third decode branch).
    CHECK(appleLog2ToLinear(-0.25f) == -0.05641088f);
}

TEST_CASE("f03_apple_log_2_roundtrip_and_branch_seam_both_sides") {
    // The round trip the brief pins (decode side, code domain):
    // encode(decode(P)) == P over [0, 1.2] — the load-bearing direction,
    // float precision (<= 1e-7).
    {
        float worst = 0.0f;
        for (int i = 0; i <= 2000; ++i) {
            const float p = (1.2f * i) / 2000.0f;
            const float err = std::fabs(linearToAppleLog2(appleLog2ToLinear(p)) - p);
            if (err > worst) worst = err;
        }
        CHECK(worst < 1e-6f);
    }
    // The scene-domain loop (decode(encode(R)) == R over R in [R0, 16]):
    // exact through the toe; the pow/log2 float pair accumulates ~1e-5
    // near 16 (above the paper's 12.0 anchor) — the documented float
    // bound, 4x tighter than any code step the pipeline sees.
    {
        float worst = 0.0f;
        for (int i = 0; i <= 2000; ++i) {
            const float r = -0.05641088f + (16.05641088f * i) / 2000.0f;
            const float err = std::fabs(appleLog2ToLinear(linearToAppleLog2(r)) - r);
            if (err > worst) worst = err;
        }
        CHECK(worst < 2e-5f);
    }
    // The seam P_t = c*(R_t - R_0)^2: BOTH sides agree. The constants are
    // printed at full precision so the two pieces are continuous at the
    // cut (encode(0.01) == P_t and decode(P_t) == 0.01 exactly).
    const float pt = 47.28711236f * (0.01f - -0.05641088f) * (0.01f - -0.05641088f);
    CHECK(linearToAppleLog2(0.01f) == doctest::Approx(pt).epsilon(1e-6));
    CHECK(appleLog2ToLinear(pt) == doctest::Approx(0.01f).epsilon(1e-6));
    // Just below the cut (the parabola side) and just above (the log side)
    // both decode near 0.01 — no seam, both directions.
    CHECK(std::fabs(appleLog2ToLinear(pt * (1.0f - 1e-6f)) - 0.01f) < 1e-4f);
    CHECK(std::fabs(appleLog2ToLinear(pt * (1.0f + 1e-6f)) - 0.01f) < 1e-4f);
    // Monotonic decode over the full code range.
    {
        float prev = -1e9f;
        for (int i = 0; i <= 64; ++i) {
            const float p = static_cast<float>(i) / 64.0f;
            const float r = appleLog2ToLinear(p);
            CHECK(r >= prev);
            prev = r;
        }
    }
}

TEST_CASE("f03_apple_log_2_out_of_range_and_negatives") {
    // >1 codes decode above the 1200% anchor (no invented cap).
    CHECK(appleLog2ToLinear(1.2f) > 12.0f);
    // R < R0 codes 0 (the encode floor); R0 itself codes ~0.
    CHECK(linearToAppleLog2(-0.057f) == 0.0f);
    CHECK(linearToAppleLog2(-0.05641088f) == doctest::Approx(0.0f).epsilon(1e-6));
}

TEST_CASE("f03_apple_log_2_develops_through_developEncoded_with_apple_wg_fold") {
    // The encoded entrance as developEncoded consumes it: an AppleLog2
    // frame with AppleWideGamut primaries (the whitepaper p. 6) decodes
    // through appleLog2ToLinear and folds to the Rec.709 working space
    // through the Apple Wide Gamut dataset Color.cpp pins.
    YuvFrame f;
    f.width = 2; f.height = 2; f.y.assign(4, 128); f.u.assign(2, 128);
    f.matrix = YuvMatrix::BT709;
    f.fullRange = true;
    const float code = 128.0f / 255.0f;
    f.transfer = EncodedTransfer::AppleLog2;
    f.primaries = EncodedPrimaries::AppleWideGamut;
    ImageF img = developEncoded(f, e0::neutralGrade(), true);
    float gm[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    gamutToGamut(GamutId::AppleWideGamut, GamutId::Rec709, gm);
    const float lin = appleLog2ToLinear(code);
    const float want = gm[0] * lin + gm[1] * lin + gm[2] * lin;
    CHECK(img.rgb[0] == doctest::Approx(want).epsilon(1e-5));
    // The fold is the Apple one, not the BT.2020 one (different matrices —
    // the gamut field is independent of the curve, [R-T1]).
    float gm2020[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    gamutToGamut(GamutId::Rec2020, GamutId::Rec709, gm2020);
    CHECK(std::fabs(gm[0] - gm2020[0]) > 1e-3f);
}

TEST_CASE("f03_apple_log_2_matches_the_lut_side_apple_log_pinning") {
    // The encoded entrance and the LUT side's TransferId::AppleLog are the
    // SAME curve (Apple's one Log 2 curve; Color.cpp pins it for the
    // managed-LUT side, Transfer.cpp for the source side) — the two
    // implementations must agree at every code, or a Samsung/Apple LUT
    // workflow that mixes the two legs would see two different curves.
    for (int i = 0; i <= 64; ++i) {
        const float p = static_cast<float>(i) / 64.0f;
        CHECK(appleLog2ToLinear(p) ==
              doctest::Approx(decodeTransfer(p, TransferId::AppleLog)).epsilon(1e-6));
    }
}

TEST_CASE("f03_new_transfers_route_through_the_enum_plumbing") {
    // The enum plumbing: a SamsungLog/AppleLog2-tagged FRAME's per-sample
    // decode is the dedicated entry point exactly (decodeEncodedTransfer
    // is internal to Transfer.cpp, but it is a pure dispatch — the frame
    // leg below reaches it through developEncoded's single-sample shape:
    // full-range neutral gray, one sample, neutral grade, no stages).
    auto sampleDecode = [](EncodedTransfer t) {
        YuvFrame f;
        f.width = 1; f.height = 1; f.y.assign(1, 128); f.u.assign(2, 128);
        f.matrix = YuvMatrix::BT709;
        f.fullRange = true;
        f.transfer = t;
        f.primaries = EncodedPrimaries::BT709;
        return developEncoded(f, e0::neutralGrade(), true).rgb[0];
    };
    CHECK(sampleDecode(EncodedTransfer::SamsungLog) ==
          doctest::Approx(samsungLogToLinear(128.0f / 255.0f)).epsilon(1e-6));
    CHECK(sampleDecode(EncodedTransfer::AppleLog2) ==
          doctest::Approx(appleLog2ToLinear(128.0f / 255.0f)).epsilon(1e-6));
}

// ---- BUG-03: HLG/PQ input clips decode with the real BT.2100 curves --------
//
// The encoded develop used to fold HLG/PQ clips onto the Rec.709 inverse
// (EncodedColorSpec mapped SourceTransfer.Hlg/Pq -> nativeTransfer 1, and
// core had no such cases at all): every HDR input clip previewed and
// exported with SDR gamma — the BUG-03 finding. The fix gives EncodedTransfer
// two append-only ordinals (Pq=8, Hlg=9 after the F-03 rebase re-anchored them) and real curves: PQ = ST.2084 EOTF
// inverse into the working-space scale 1.0 = 203 nit BT.2408 reference
// white; HLG = the ARIB STD-B67 inverse OETF (scene light, no OOTF — the
// OOTF belongs to the display leg, not the decode). The vectors below are
// the ones the app's own Kotlin references pin (Bt2100PqTest / Bt2100HlgTest
//  — the double-precision source; see those files for the derivations).

namespace bug03 {

// ST.2084 constants (BT.2100 Table 5), double precision.
const double kPqM1 = 2610.0 / 16384.0;
const double kPqM2 = 2523.0 / 32.0;
const double kPqC1 = 3424.0 / 4096.0;
const double kPqC2 = 2413.0 / 128.0;
const double kPqC3 = 2392.0 / 128.0;

// The decode oracle: PQ code -> nits (Bt2100Pq.eotf's shape).
double pqEotfOracle(double code) {
    const double n = code < 0.0 ? 0.0 : (code > 1.0 ? 1.0 : code);
    const double nm = std::pow(n, 1.0 / kPqM2);
    const double num = std::max(nm - kPqC1, 0.0);
    const double den = std::max(kPqC2 - kPqC3 * nm, 1e-12);
    return 10000.0 * std::pow(num / den, 1.0 / kPqM1);
}

// ARIB STD-B67 constants (BT.2100 Table 5), double precision.
const double kHlgA = 0.17883277;
const double kHlgB = 0.28466892;
const double kHlgC = 0.55991073;

// The decode oracle: HLG signal -> scene light (Bt2100Hlg.inverseOetf).
double hlgInverseOetfOracle(double signal) {
    const double s = signal < 0.0 ? 0.0 : (signal > 1.0 ? 1.0 : signal);
    if (s < 0.5) return s * s / 3.0;
    return (std::exp((s - kHlgC) / kHlgA) + kHlgB) / 12.0;
}

// A small YuvFrame carrying ONE neutral full-range gray code on every
// pixel (the transfer decode is per-channel, so a gray frame isolates it).
YuvFrame grayFrame(float grayCode, EncodedTransfer t) {
    YuvFrame f;
    f.width = 2; f.height = 2;
    f.matrix = YuvMatrix::BT709;
    f.transfer = t;
    f.fullRange = true;
    f.primaries = EncodedPrimaries::BT709;
    f.y.assign(4, static_cast<uint8_t>(static_cast<int>(grayCode * 255.0f + 0.5f)));
    f.u.assign(2, 128);
    return f;
}

} // namespace bug03

TEST_CASE("bug03_pq_decode_st2084_vectors") {
    // The PQ vectors Bt2100PqTest pins (research §4.2): the codes that
    // 0.005 / 203 / 1000 / 10000 nit light encodes to, decoded back
    // through the working-space scale — decodeEncodedTransfer returns
    // nits / 203, so 203 nit (BT.2408 reference white) is LINEAR 1.0.
    const double tol = 1e-3;
    CHECK(decodeEncodedTransfer(0.015076f, EncodedTransfer::Pq) ==
          doctest::Approx(0.005 / 203.0).epsilon(tol));
    CHECK(decodeEncodedTransfer(0.580689f, EncodedTransfer::Pq) ==
          doctest::Approx(1.0).epsilon(tol));
    CHECK(decodeEncodedTransfer(0.751827f, EncodedTransfer::Pq) ==
          doctest::Approx(1000.0 / 203.0).epsilon(tol));
    CHECK(decodeEncodedTransfer(1.0f, EncodedTransfer::Pq) ==
          doctest::Approx(10000.0 / 203.0).epsilon(tol));
    // Black stays black, negatives clamp to 0, never NaN.
    CHECK(decodeEncodedTransfer(0.0f, EncodedTransfer::Pq) == 0.0f);
    CHECK(decodeEncodedTransfer(-0.5f, EncodedTransfer::Pq) == 0.0f);
    CHECK(std::isfinite(decodeEncodedTransfer(-0.5f, EncodedTransfer::Pq)));
}

TEST_CASE("bug03_hlg_inverse_oetf_vectors") {
    // The HLG vectors Bt2100HlgTest pins: the 0.75 diffuse-white signal's
    // scene light 0.26496255978640015 (the test's own exact value), the
    // 0.5 knee (both branches agree, C1-continuous), the sqrt toe, the 1.0
    // peak (scene light 1.0) and the clamps.
    CHECK(decodeEncodedTransfer(0.75f, EncodedTransfer::Hlg) ==
          doctest::Approx(0.26496255978640015).epsilon(1e-4));
    CHECK(decodeEncodedTransfer(0.5f, EncodedTransfer::Hlg) ==
          doctest::Approx(1.0 / 12.0).epsilon(1e-4));
    CHECK(decodeEncodedTransfer(0.3f, EncodedTransfer::Hlg) ==
          doctest::Approx(0.03).epsilon(1e-4)); // sqrt toe: 0.09/3
    CHECK(decodeEncodedTransfer(1.0f, EncodedTransfer::Hlg) ==
          doctest::Approx(1.0).epsilon(1e-4));
    // 8-bit full-range neutral gray through the curve, against the oracle.
    const double gray = 128.0 / 255.0;
    CHECK(decodeEncodedTransfer(static_cast<float>(gray), EncodedTransfer::Hlg) ==
          doctest::Approx(bug03::hlgInverseOetfOracle(gray)).epsilon(1e-4));
    // Negative input clamps to 0, never NaN.
    CHECK(decodeEncodedTransfer(-0.25f, EncodedTransfer::Hlg) == 0.0f);
    CHECK(std::isfinite(decodeEncodedTransfer(-0.25f, EncodedTransfer::Hlg)));
}

TEST_CASE("bug03_pq_hlg_decode_through_developEncoded") {
    // The BUG-03 regression proof: the SAME frame decodes DIFFERENTLY
    // through Pq/Hlg than through Rec709 (the pre-fix approximation), and
    // the Pq/Hlg values are the real curves' — a small YuvFrame driven
    // through the full develop, transfer per frame.
    const float code = 128.0f / 255.0f; // full-range neutral gray's code
    YuvFrame f = bug03::grayFrame(code, EncodedTransfer::Rec709);
    ImageF sdr = developEncoded(f, e0::neutralGrade(), true);
    CHECK(sdr.rgb[0] == doctest::Approx(
        decodeTransfer(code, TransferId::Rec709OETF)).epsilon(1e-5));
    // PQ: the real curve, not the Rec709 stand-in.
    f.transfer = EncodedTransfer::Pq;
    ImageF pq = developEncoded(f, e0::neutralGrade(), true);
    CHECK(pq.rgb[0] == doctest::Approx(
        static_cast<float>(bug03::pqEotfOracle(code) / 203.0)).epsilon(1e-4));
    CHECK(pq.rgb[0] != doctest::Approx(sdr.rgb[0]).epsilon(1e-2));
    // HLG: the real inverse OETF, not the Rec709 stand-in.
    f.transfer = EncodedTransfer::Hlg;
    ImageF hlg = developEncoded(f, e0::neutralGrade(), true);
    CHECK(hlg.rgb[0] == doctest::Approx(
        static_cast<float>(bug03::hlgInverseOetfOracle(code))).epsilon(1e-4));
    CHECK(hlg.rgb[0] != doctest::Approx(sdr.rgb[0]).epsilon(1e-2));
    // PQ and HLG are their own curves too (never aliases of each other).
    CHECK(pq.rgb[0] != doctest::Approx(hlg.rgb[0]).epsilon(1e-2));
}

// ---- Insta360 I-Log + GoPro GP-Log2 (2026-12-05) ----------------------------
//
// Insta360 I-Log (I-Log White Paper, June 2026): a straight toe below the
// encoded cut 0.154402, then a log10 segment. Anchors of 1023: 0% at code 93
// (0.0905593), 18% grey at code 432 (0.422003), 2200% at code 1.0.
TEST_CASE("insta_ilog_whitepaper_anchors") {
    // The 18% grey anchor: the log segment owns it.
    CHECK(instaLogToLinear(0.422003f) == doctest::Approx(0.18f).epsilon(1e-4));
    // The toe's bottom anchor (0% = code 93): code 0.0905593 decodes 0.
    CHECK(instaLogToLinear(0.0905593f) == doctest::Approx(0.0f).epsilon(1e-6));
    // The top: code 1.0 decodes to 2200% = 22.0 scene.
    CHECK(instaLogToLinear(1.0f) == doctest::Approx(22.0f).epsilon(1e-3));
    // The toe is straight: the cut itself is the two pieces' meeting point.
    const float atCut = instaLogToLinear(0.154402f);
    const float toeAtCut = (0.154402f - 0.09055934f) / 5.77837328f;
    CHECK(atCut == doctest::Approx(toeAtCut).epsilon(1e-6));
}

TEST_CASE("insta_ilog_roundtrip_and_encode") {
    float worst = 0.0f;
    for (int i = 0; i <= 2000; ++i) {
        const float y = (1.2f * i) / 2000.0f;
        const float err = std::fabs(linearToInstaLog(instaLogToLinear(y)) - y);
        if (err > worst) worst = err;
    }
    CHECK(worst <= 1e-6f);
    // The two pieces are each the other's exact inverse (both closed forms).
    CHECK(linearToInstaLog(0.18f) == doctest::Approx(0.422003f).epsilon(1e-5));
    CHECK(linearToInstaLog(0.0f) == doctest::Approx(0.0905593f).epsilon(1e-5));
}

// GoPro GP-Log2 (GoPro Labs' white paper: log base 600; 18% grey at log-unit
// L = 0.0517, i.e. code 0.542 of 1.0 — printed as 554 of 1023).
TEST_CASE("gopro_gplog2_whitepaper_anchors") {
    // 18% grey: code 0.542 (554/1023) decodes to 0.18 scene.
    CHECK(gpLog2ToLinear(0.542f) == doctest::Approx(0.18f).epsilon(1e-3));
    // The log-unit form: v such that L = 0.0517.
    const float vGrey = std::log(0.0517f * 599.0f + 1.0f) / std::log(600.0f);
    CHECK(gpLog2ToLinear(vGrey) == doctest::Approx(0.18f).epsilon(1e-5));
    // 0 codes black, 1.0 codes the top: L = 1.0 -> 0.18/0.0517 ≈ 3.48 scene.
    CHECK(gpLog2ToLinear(0.0f) == doctest::Approx(0.0f).epsilon(1e-7));
    CHECK(gpLog2ToLinear(1.0f) == doctest::Approx(0.18f / 0.0517f).epsilon(1e-4));
}

TEST_CASE("gopro_gplog2_roundtrip") {
    float worst = 0.0f;
    for (int i = 0; i <= 2000; ++i) {
        const float v = (1.2f * i) / 2000.0f;
        const float err = std::fabs(linearToGpLog2(gpLog2ToLinear(v)) - v);
        if (err > worst) worst = err;
    }
    CHECK(worst <= 1e-5f);
}

TEST_CASE("new_log_entrances_through_decodeEncodedTransfer") {
    // The ordinals route through the shared decode switch.
    CHECK(decodeEncodedTransfer(0.422003f, EncodedTransfer::InstaLog)
          == doctest::Approx(0.18f).epsilon(1e-4));
    CHECK(decodeEncodedTransfer(0.542f, EncodedTransfer::GpLog2)
          == doctest::Approx(0.18f).epsilon(1e-3));
    // And they are their own curves, never aliases.
    CHECK(std::fabs(decodeEncodedTransfer(0.42f, EncodedTransfer::InstaLog)
          - decodeEncodedTransfer(0.42f, EncodedTransfer::GpLog2)) > 1e-2f);
}
