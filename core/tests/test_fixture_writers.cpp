// test_fixture_writers — one smoke/round-trip check per test fixture
// writer (feature-expansion WP 0.1): DCP, DNG (product DngWriter route +
// own tiled layout) and the LJ92 test encoder's marker structure.

#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include <doctest.h>

#include <cstdio>
#include <string>
#include <vector>

#include "fixtures/DcpFixtureWriter.h"
#include "fixtures/DngFixtureWriter.h"
#include "fixtures/Lj92TestEncoder.h"

using namespace rawedit;
using namespace rawedit::testfx;

TEST_CASE("dcp_fixture_round_trips_through_ifd0") {
    DcpFixtureSpec s;
    s.illuminantCount = 2;
    s.hasForward = true;
    s.hueSat[0] = makeHsvTable(6, 3, 1, [](int, int h, int, float* e) { e[0] = 1.5f * h; });
    s.hueSat[1] = makeHsvTable(6, 3, 1);
    s.hueSatEncoding = 1;
    s.toneCurve = {0.0f, 0.0f, 0.5f, 0.6f, 1.0f, 1.0f};
    s.hasBaselineExposureOffset = true;
    s.baselineExposureOffset = -0.25f;

    const std::vector<uint8_t> bytes = writeDcpFixture(s);
    REQUIRE(bytes.size() > 8);
    CHECK(bytes[0] == 'I');
    CHECK(bytes[1] == 'I');
    CHECK(bytes[2] == 'R');
    CHECK(bytes[3] == 'C');

    const TiffIfd0 ifd = readTiffIfd0(bytes);
    REQUIRE(ifd.ok);
    for (size_t i = 1; i < ifd.order.size(); ++i) CHECK(ifd.order[i - 1] < ifd.order[i]);

    CHECK(ifd.tags.at(dcptag::ProfileName).str() == "Ritimcraw Fixture");
    CHECK(ifd.tags.at(dcptag::CalibrationIlluminant1).u() == kIllumStdA);
    CHECK(ifd.tags.at(dcptag::CalibrationIlluminant2).u() == kIllumD65);
    CHECK(ifd.tags.count(dcptag::CalibrationIlluminant3) == 0);
    const TiffTag& cm2 = ifd.tags.at(dcptag::ColorMatrix2);
    REQUIRE(cm2.count == 9);
    for (int i = 0; i < 9; ++i) CHECK(cm2.rational(i) == doctest::Approx(s.colorMatrix[1][i]).epsilon(1e-6));
    CHECK(ifd.tags.at(dcptag::ForwardMatrix1).count == 9);

    const TiffTag& dims = ifd.tags.at(dcptag::ProfileHueSatMapDims);
    CHECK(dims.u(0) == 6);
    CHECK(dims.u(1) == 3);
    CHECK(dims.u(2) == 1);
    const TiffTag& hsm1 = ifd.tags.at(dcptag::ProfileHueSatMapData1);
    REQUIRE(hsm1.count == 6 * 3 * 1 * 3);
    CHECK(hsm1.f(3 * 3 * 2) == doctest::Approx(3.0f)); // h = 2, s = 0: hue shift 3 deg
    CHECK(ifd.tags.at(dcptag::ProfileHueSatMapEncoding).u() == 1);
    CHECK(ifd.tags.at(dcptag::ProfileToneCurve).count == 6);
    CHECK(ifd.tags.at(dcptag::BaselineExposureOffset).rational(0) == doctest::Approx(-0.25));
}

TEST_CASE("dng_fixtures_carry_the_cfa_samples") {
    // Route 1: the product writer, 16-bit strip.
    const CfaFixtureImage img16 = makeCfaFixture(32, 16, 12);
    const char* path = "/tmp/ritimcraw-fixture-writer.dng";
    REQUIRE(writeCfaFixtureViaDngWriter(path, img16).isOk());
    const std::vector<uint8_t> file = readFixtureFile(path);
    std::remove(path);
    const TiffIfd0 a = readTiffIfd0(file);
    REQUIRE(a.ok);
    const uint32_t strip = a.tags.at(273).u();
    REQUIRE(strip + img16.samples.size() * 2 <= file.size());
    bool same = true;
    for (size_t i = 0; i < img16.samples.size(); ++i) {
        same = same && getLe16(&file[strip + 2 * i]) == img16.samples[i];
    }
    CHECK(same);

    // Route 2: own layout, 12-bit packed, 16x16 tiles over 40x24 (3x2 tiles).
    const CfaFixtureImage img12 = makeCfaFixture(40, 24, 12, 7);
    DngFixtureSpec spec;
    spec.tiled = true;
    spec.tileWidth = 16;
    spec.tileHeight = 16;
    const std::vector<uint8_t> tiled = buildCfaDngFixture(img12, spec);
    const TiffIfd0 b = readTiffIfd0(tiled);
    REQUIRE(b.ok);
    CHECK(b.tags.at(258).u() == 12);
    CHECK(b.tags.at(259).u() == 1);
    REQUIRE(b.tags.at(324).count == 6);
    CHECK(b.tags.at(325).u(0) == 16 * 16 * 12 / 8);
    const uint32_t t0 = b.tags.at(324).u(0);
    const uint16_t s0 = img12.samples[0], s1 = img12.samples[1];
    CHECK(tiled[t0] == (s0 >> 4));
    CHECK(tiled[t0 + 1] == (((s0 & 0xF) << 4) | (s1 >> 8)));
    CHECK(tiled[t0 + 2] == (s1 & 0xFF));
}

namespace {

// Marker codes in stream order up to SOS, then the last marker (EOI).
std::vector<uint8_t> markerOrder(const std::vector<uint8_t>& j) {
    std::vector<uint8_t> out;
    if (j.size() < 4 || j[0] != 0xFF || j[1] != 0xD8) return out;
    out.push_back(0xD8);
    size_t p = 2;
    while (p + 4 <= j.size() && j[p] == 0xFF) {
        const uint8_t m = j[p + 1];
        out.push_back(m);
        const size_t len = (static_cast<size_t>(j[p + 2]) << 8) | j[p + 3];
        if (m == 0xDA) break;
        p += 2 + len;
    }
    if (j[j.size() - 2] == 0xFF) out.push_back(j[j.size() - 1]);
    return out;
}

size_t findMarker(const std::vector<uint8_t>& j, uint8_t m) {
    for (size_t i = 0; i + 1 < j.size(); ++i) {
        if (j[i] == 0xFF && j[i + 1] == m) return i;
    }
    return j.size();
}

} // namespace

TEST_CASE("lj92_encoder_writes_soi_dht_sof3_sos_eoi") {
    const CfaFixtureImage img = makeCfaFixture(16, 8, 14, 3);

    const Lj92Frame f2 = lj92FrameForCfa(16, 8, 2, 14);
    const std::vector<uint8_t> j = encodeLj92(img.samples.data(), f2);
    CHECK(markerOrder(j) == std::vector<uint8_t>{0xD8, 0xC4, 0xC3, 0xDA, 0xD9});
    const size_t sof = findMarker(j, 0xC3);
    REQUIRE(sof + 10 < j.size());
    CHECK(j[sof + 4] == 14);                               // precision
    CHECK(((j[sof + 5] << 8) | j[sof + 6]) == 8);          // lines
    CHECK(((j[sof + 7] << 8) | j[sof + 8]) == 8);          // samples per line (16 / 2)
    CHECK(j[sof + 9] == 2);                                // components
    const size_t sos = findMarker(j, 0xDA);
    CHECK(j[sos + 4] == 2);                                // Ns
    CHECK(j[sos + 4 + 1 + 2 * 2] == 1);                    // Ss = predictor 1

    const Lj92Frame f4 = lj92FrameForCfa(16, 8, 4, 14);
    CHECK(f4.width == 8);
    CHECK(f4.height == 4);
    const std::vector<uint8_t> j4 = encodeLj92(img.samples.data(), f4);
    CHECK(j4[findMarker(j4, 0xC3) + 9] == 4);

    // Tiled LJ92 DNG: every tile is its own complete stream.
    const CfaFixtureImage big = makeCfaFixture(40, 24, 14, 5);
    DngFixtureSpec spec;
    spec.compression = 7;
    spec.tiled = true;
    spec.tileWidth = 16;
    spec.tileHeight = 16;
    spec.ljComponents = 2;
    const std::vector<uint8_t> dng = buildCfaDngFixture(big, spec);
    const TiffIfd0 ifd = readTiffIfd0(dng);
    REQUIRE(ifd.ok);
    CHECK(ifd.tags.at(259).u() == 7);
    const TiffTag& offs = ifd.tags.at(324);
    const TiffTag& cnts = ifd.tags.at(325);
    REQUIRE(offs.count == 6);
    for (uint32_t i = 0; i < offs.count; ++i) {
        const uint32_t o = offs.u(i), n = cnts.u(i);
        REQUIRE(o + n <= dng.size());
        CHECK(dng[o] == 0xFF);
        CHECK(dng[o + 1] == 0xD8);
        CHECK(dng[o + n - 2] == 0xFF);
        CHECK(dng[o + n - 1] == 0xD9);
    }
}
