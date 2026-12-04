// WP 6.3 — the film per-pixel stage (rawedit/FilmStage.h, docs/FILM_STAGE.md).
// Synthetic data only (D13): the shared format test vector's 2^3 tables
// (tools/film-ref/testvectors/filmpack_v1.txt, whose sample.* the Kotlin CPU
// reference FilmLut3D.sample matches to 1e-6 in FilmPackVectorTest) and
// tables built here from a closed form.

#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include <doctest.h>

#include <cmath>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <map>
#include <sstream>
#include <string>
#include <vector>

#include <rawedit/ColorModel.h>
#include <rawedit/Develop.h>
#include <rawedit/FilmStage.h>
#include <rawedit/ProjectStage.h>
#include <rawedit/Transfer.h>

using namespace rawedit;

namespace {

std::string vectorPath() {
    std::string f = __FILE__; // .../core/tests/test_film_stage.cpp
    const size_t cut = f.rfind("/core/tests/");
    return f.substr(0, cut) + "/tools/film-ref/testvectors/filmpack_v1.txt";
}

std::map<std::string, std::string> readVector() {
    std::map<std::string, std::string> kv;
    std::ifstream in(vectorPath());
    std::string line;
    while (std::getline(in, line)) {
        if (line.empty() || line[0] == '#') continue;
        const size_t eq = line.find('=');
        if (eq != std::string::npos) kv[line.substr(0, eq)] = line.substr(eq + 1);
    }
    return kv;
}

FilmLut tableFromHex(const std::string& hex, int size, bool log2Values) {
    std::vector<uint16_t> half;
    for (size_t i = 0; i + 3 < hex.size(); i += 4) {
        const unsigned lo = std::stoul(hex.substr(i, 2), nullptr, 16);
        const unsigned hi = std::stoul(hex.substr(i + 2, 2), nullptr, 16);
        half.push_back(static_cast<uint16_t>(lo | (hi << 8)));
    }
    FilmLut lut;
    REQUIRE(filmLutFromHalf(half.data(), half.size(), size, log2Values, &lut));
    return lut;
}

std::vector<float> parseTriple(const std::string& s) {
    std::vector<float> v;
    std::stringstream ss(s);
    std::string item;
    while (std::getline(ss, item, ',')) v.push_back(std::stof(item));
    return v;
}

// A float->half for the closed-form tables (round to nearest; normal range only).
uint16_t toHalf(float f) {
    uint32_t x;
    std::memcpy(&x, &f, 4);
    const uint32_t sign = (x >> 16) & 0x8000u;
    const int exp = static_cast<int>((x >> 23) & 0xFF) - 127 + 15;
    uint32_t mant = x & 0x7FFFFFu;
    if (exp <= 0) return static_cast<uint16_t>(sign);
    uint32_t h = (static_cast<uint32_t>(exp) << 10) | (mant >> 13);
    if ((mant & 0x1FFFu) > 0x1000u || ((mant & 0x1FFFu) == 0x1000u && (h & 1u))) ++h;
    return static_cast<uint16_t>(sign | h);
}

// The "transparent film": node value = log2(the DWG linear the node's code
// decodes to), so the lookup reproduces its input (up to interpolation and
// float16) inside the table's range.
FilmLut identityLut(int n) {
    std::vector<uint16_t> half(static_cast<size_t>(n) * n * n * 3);
    for (int b = 0; b < n; ++b)
        for (int g = 0; g < n; ++g)
            for (int r = 0; r < n; ++r) {
                const int idx[3] = {r, g, b};
                for (int c = 0; c < 3; ++c) {
                    const float lin = filmShaperDecode(static_cast<float>(idx[c]) / (n - 1));
                    half[((static_cast<size_t>(b) * n + g) * n + r) * 3 + c] =
                        toHalf(std::log2(std::fmax(lin, 1e-6f)));
                }
            }
    FilmLut lut;
    REQUIRE(filmLutFromHalf(half.data(), half.size(), n, true, &lut));
    return lut;
}

} // namespace

TEST_CASE("film lookup matches the shared vector (the FilmLut3D.sample CPU reference)") {
    const auto kv = readVector();
    REQUIRE(kv.count("table.VT-LIN.lut3d") == 1);
    const FilmLut lin = tableFromHex(kv.at("table.VT-LIN.lut3d"), 2, false);
    const FilmLut log = tableFromHex(kv.at("table.VT-LOG.lut3d"), 2, true);
    int checked = 0;
    for (const auto& kvp : kv) {
        const std::string& k = kvp.first;
        const std::string& v = kvp.second;
        if (k.rfind("sample.", 0) != 0) continue;
        const std::string body = v.substr(4); // "lin:" / "log:"
        const bool isLog = v.rfind("log:", 0) == 0;
        const size_t arrow = body.find("->");
        const auto in = parseTriple(body.substr(0, arrow));
        const auto want = parseTriple(body.substr(arrow + 2));
        float got[3];
        filmLutSample(isLog ? log : lin, in.data(), got);
        for (int c = 0; c < 3; ++c) {
            CAPTURE(k);
            CHECK(std::fabs(got[c] - want[c]) <= 1e-5f * std::fabs(want[c]) + 1e-7f);
        }
        ++checked;
    }
    CHECK(checked == 5);
}

TEST_CASE("film stage knobs: strength 0 is the identity, exposure is pre-shaper gain, strength mixes in DI") {
    const FilmLut lut = identityLut(33);
    const float in[3] = {0.18f, 0.05f, 0.9f};

    FilmParams off{&lut, 0.0f, 0.0f};
    float out[3];
    filmPixelDwg(off, in, out);
    CHECK(out[0] == in[0]);
    CHECK(out[2] == in[2]);

    // The transparent film reproduces mid tones within interpolation + half error.
    FilmParams full{&lut, 0.0f, 1.0f};
    filmPixelDwg(full, in, out);
    for (int c = 0; c < 3; ++c) CHECK(out[c] == doctest::Approx(in[c]).epsilon(0.01));

    // +1 EV == the lookup of the doubled input.
    FilmParams up{&lut, 1.0f, 1.0f};
    const float doubled[3] = {in[0] * 2, in[1] * 2, in[2] * 2};
    float a[3], b[3];
    filmPixelDwg(up, in, a);
    filmLutSample(lut, doubled, b);
    for (int c = 0; c < 3; ++c) CHECK(a[c] == doctest::Approx(b[c]).epsilon(1e-6));

    // Half strength: the DI midpoint of the input and the print.
    FilmParams half{&lut, 1.0f, 0.5f};
    filmPixelDwg(half, in, a);
    for (int c = 0; c < 3; ++c) {
        const float mid = 0.5f * (filmShaperEncode(in[c]) + filmShaperEncode(b[c]));
        CHECK(filmShaperEncode(a[c]) == doctest::Approx(mid).epsilon(1e-5));
    }
}

TEST_CASE("project stage: a film forces the display encode (no second tonemap) and runs after the nodes") {
    const FilmLut lut = identityLut(33);
    FilmParams film{&lut, 0.0f, 1.0f};
    ImageF img;
    img.w = 1;
    img.h = 1;
    img.rgb = {0.18f, 0.18f, 0.18f};
    ProjectOutput drt;
    drt.mode = ProjectOutput::Mode::OpenDrt; // asked for, but the film wins: display encode only
    REQUIRE(applyProjectStage(img, nullptr, 0, drt, &film));
    const float want = std::pow(0.18f, 1.0f / 2.4f);
    for (float v : img.rgb) CHECK(v == doctest::Approx(want).epsilon(0.01));

    // No film: the requested output is untouched (the WP 5.2 path).
    ImageF plain;
    plain.w = 1;
    plain.h = 1;
    plain.rgb = {0.18f, 0.18f, 0.18f};
    REQUIRE(applyProjectStage(plain, nullptr, 0, ProjectOutput{}, nullptr));
    CHECK(plain.rgb[0] == doctest::Approx(linearToRec709(0.18f)));

    // Inactive film (strength 0) == no film.
    FilmParams zero{&lut, 0.0f, 0.0f};
    ImageF z;
    z.w = 1;
    z.h = 1;
    z.rgb = {0.18f, 0.18f, 0.18f};
    REQUIRE(applyProjectStage(z, nullptr, 0, ProjectOutput{}, &zero));
    CHECK(z.rgb[0] == plain.rgb[0]);
}

// ---- WP 6.4 spatial passes ------------------------------------------------

TEST_CASE("grain: deterministic per seed+frame+coordinate, physical scale independent of resolution") {
    // The shared vector (FilmSpatialShaderTest transcribes FILM_GRAIN to the same numbers).
    CHECK(filmGrainHash(0u) == 0u);
    CHECK(filmGrainHash(1u) == 0x688990c0u);
    CHECK(filmGrainHash(0xdeadbeefu) == 0xe628c683u);
    const float n0 = filmGrainNoise(1234u, 7u, 0u, 3.25f, 9.5f);
    CHECK(n0 == doctest::Approx(-0.231340528f).epsilon(1e-6));
    CHECK(filmGrainNoise(99u, 42u, 2u, 0.125f, 17.75f) == doctest::Approx(0.408946037f).epsilon(1e-6));
    CHECK(n0 == filmGrainNoise(1234u, 7u, 0u, 3.25f, 9.5f));
    CHECK(n0 != filmGrainNoise(1234u, 8u, 0u, 3.25f, 9.5f)); // next frame: new grain
    CHECK(n0 != filmGrainNoise(1235u, 7u, 0u, 3.25f, 9.5f)); // other seed: new grain

    FilmSpatial s;
    s.seed = 99u;
    s.frameIndex = 42u;
    s.grain.amount = 1.0f;
    s.grain.chroma = 0.5f;
    // 50 cells across the frame: >= 1 px per cell at both widths (no attenuation).
    s.grain.sizeUm = kFilmFrameWidthMm * 1000.0f / 50.0f;
    auto at = [&](uint32_t x, uint32_t y, uint32_t w) {
        float rgb[3] = {0.18f, 0.18f, 0.18f};
        filmGrainPixel(s, x, y, w, rgb);
        return std::vector<float>{rgb[0], rgb[1], rgb[2]};
    };
    // Pixel (x, y) of a 100-wide render and (3x+1, 3y+1) of a 300-wide one share
    // the frame-normalized centre: the same grain value.
    int differs = 0;
    for (uint32_t y = 0; y < 50; y += 7)
        for (uint32_t x = 0; x < 100; x += 3) {
            const auto a = at(x, y, 100), b = at(3 * x + 1, 3 * y + 1, 300);
            for (int c = 0; c < 3; ++c) CHECK(a[c] == doctest::Approx(b[c]).epsilon(1e-5));
            if (std::fabs(a[0] - 0.18f) > 1e-4f) ++differs;
        }
    CHECK(differs > 100); // grain is really there

    // Finer than a pixel: a 200-wide render ~ the 1200-wide render box-downscaled
    // 6x (statistically: the same grain contrast). A non-integer cell count so
    // the pixel centres sweep every phase of the lattice.
    s.grain.sizeUm = kFilmFrameWidthMm * 1000.0f / 613.0f;
    s.grain.chroma = 0.0f;
    auto stdev = [](const std::vector<double>& v) {
        double m = 0, q = 0;
        for (double x : v) m += x;
        m /= v.size();
        for (double x : v) q += (x - m) * (x - m);
        return std::sqrt(q / v.size());
    };
    std::vector<double> small, big;
    for (uint32_t y = 0; y < 100; ++y)
        for (uint32_t x = 0; x < 200; ++x) small.push_back(std::log2(at(x, y, 200)[0]));
    for (uint32_t y = 0; y < 100; ++y)
        for (uint32_t x = 0; x < 200; ++x) {
            double acc = 0;
            for (uint32_t j = 0; j < 6; ++j)
                for (uint32_t i = 0; i < 6; ++i) acc += at(x * 6 + i, y * 6 + j, 1200)[0];
            big.push_back(std::log2(acc / 36.0));
        }
    const double ratio = stdev(small) / stdev(big);
    MESSAGE("grain contrast small/downscaled-big = " << ratio);
    CHECK(ratio > 0.75);
    CHECK(ratio < 1.33);
}

TEST_CASE("halation: energy of the blurred highlight mask, red-weighted, bounded; zero knobs = the 6.3 stage") {
    ImageF img;
    img.w = 64;
    img.h = 64;
    img.rgb.assign(64 * 64 * 3, 0.0f);
    for (int y = 30; y < 34; ++y)
        for (int x = 30; x < 34; ++x)
            for (int c = 0; c < 3; ++c) img.rgb[(y * 64 + x) * 3 + c] = 4.0f; // luma 4 vs threshold 1
    const ImageF before = img;
    FilmSpatial s;
    s.halation.amount = 0.5f;
    s.halation.radiusMm = 1.2f; // ~3.1 px sigma at 64 px wide
    applyFilmOptics(img, s, 1.0f);
    double added[3] = {0, 0, 0}, far = 0;
    for (int y = 0; y < 64; ++y)
        for (int x = 0; x < 64; ++x)
            for (int c = 0; c < 3; ++c) {
                const float d = img.rgb[(y * 64 + x) * 3 + c] - before.rgb[(y * 64 + x) * 3 + c];
                CHECK(d >= 0.0f);
                added[c] += d;
                if (std::abs(x - 32) > 16 || std::abs(y - 32) > 16) far += d;
            }
    const double mask = 16 * 3.0; // 16 px of (4 - 1)
    CHECK(added[0] == doctest::Approx(0.5 * mask).epsilon(0.05)); // the blur keeps the mask's energy
    CHECK(added[1] == doctest::Approx(0.3 * added[0]).epsilon(1e-3));
    CHECK(added[2] < added[1]);
    CHECK(far < 1e-3 * added[0]); // nothing beyond ~5 sigma

    // Below the threshold nothing changes; zero spatial knobs = the 6.3 per-pixel stage bit for bit.
    ImageF dim = before;
    for (float& v : dim.rgb) v *= 0.2f; // luma 0.8 < 1
    const ImageF dimBefore = dim;
    applyFilmOptics(dim, s, 1.0f);
    CHECK(dim.rgb == dimBefore.rgb);
    const FilmLut lut = identityLut(17);
    FilmParams p{&lut, 0.3f, 0.7f};
    ImageF a = dimBefore;
    applyFilmStage(a, p);
    for (size_t i = 0; i < dimBefore.rgb.size(); i += 3) {
        float dwg[3], film[3], back[3];
        linear709ToDwg(&dimBefore.rgb[i], dwg);
        filmPixelDwg(p, dwg, film);
        dwgToLinear709(film, back);
        for (int c = 0; c < 3; ++c) CHECK(a.rgb[i + c] == back[c]);
    }
}

// WP 5.9 (docs/HDR_DELIVERY.md): the HDR twins put SDR white on the BT.2408
// reference white — HLG 75 % signal, PQ 203 nits — for the legacy (scene)
// output and the film (display) output alike; black stays black.
TEST_CASE("hdr delivery: SDR white lands on the BT.2408 reference white (HLG 0.75, PQ 203 nits)") {
    const float pq203 = 0.5807f; // ST 2084 code of 203 nits
    for (int display = 0; display < 2; ++display) {
        float w[3] = {1.0f, 1.0f, 1.0f};
        float h[3] = {1.0f, 1.0f, 1.0f};
        float b[3] = {0.0f, 0.0f, 0.0f};
        if (display) {
            hdrFromDisplayLinear709(w, ProjectOutput::Hdr::Hlg);
            hdrFromDisplayLinear709(h, ProjectOutput::Hdr::Pq);
            hdrFromDisplayLinear709(b, ProjectOutput::Hdr::Hlg);
        } else {
            hdrFromSceneLinear709(w, ProjectOutput::Hdr::Hlg);
            hdrFromSceneLinear709(h, ProjectOutput::Hdr::Pq);
            hdrFromSceneLinear709(b, ProjectOutput::Hdr::Hlg);
        }
        for (int c = 0; c < 3; ++c) {
            CHECK(w[c] == doctest::Approx(0.75f).epsilon(0.002));
            CHECK(h[c] == doctest::Approx(pq203).epsilon(0.003));
            CHECK(b[c] == 0.0f);
        }
    }
    // The scene twin keeps highlight headroom (2x SDR white is brighter than reference white).
    float hi[3] = {2.0f, 2.0f, 2.0f};
    hdrFromSceneLinear709(hi, ProjectOutput::Hdr::Hlg);
    CHECK(hi[0] > 0.85f);
    CHECK(hi[0] < 1.0f);
}
