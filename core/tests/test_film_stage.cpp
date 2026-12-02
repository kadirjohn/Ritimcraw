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
