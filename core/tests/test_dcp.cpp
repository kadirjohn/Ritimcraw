// test_dcp — WP 6.1 DCP core: parse round-trip, white/weight solve sanity,
// HueSatMap hue-wrap continuity. Synthetic only (fixture writer).

#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include <doctest.h>

#include <cmath>
#include <vector>

#include <rawedit/Dcp.h>

#include "fixtures/DcpFixtureWriter.h"

using namespace rawedit;
using namespace rawedit::testfx;

namespace {

DcpProfile parseSpec(const DcpFixtureSpec& s) {
    const std::vector<uint8_t> bytes = writeDcpFixture(s);
    auto r = parseDcp(bytes.data(), bytes.size());
    REQUIRE(r.isOk());
    return *r;
}

} // namespace

TEST_CASE("dcp_parse_round_trip") {
    DcpFixtureSpec s;
    s.illuminantCount = 3;
    s.illuminant[2] = kIllumOther;
    s.customXy[2][0] = 0.3800f;
    s.customXy[2][1] = 0.3700f;
    s.hasForward = true;
    s.copyright = "c";
    s.uniqueCameraModel = "Cam";
    s.calibrationSignature = "sig";
    s.embedPolicy = 3;
    s.defaultBlackRender = 1;
    for (int i = 0; i < 3; ++i) {
        s.hueSat[i] = makeHsvTable(6, 3, 2, [i](int v, int h, int sat, float* e) {
            e[0] = 1.5f * h + i;
            e[1] = 1.0f + 0.1f * sat;
            e[2] = 1.0f - 0.05f * v;
        });
    }
    s.hueSatEncoding = 1;
    s.look = makeHsvTable(4, 2, 1);
    s.toneCurve = {0.0f, 0.0f, 0.5f, 0.6f, 1.0f, 1.0f};
    s.hasBaselineExposureOffset = true;
    s.baselineExposureOffset = -0.25f;
    s.extraTags.push_back({dcptag::RGBTables, kTiffUndefined, 4, {1, 2, 3, 4}});
    s.extraTags.push_back({dcptag::ProfileGainTableMap2, kTiffUndefined, 4, {1, 2, 3, 4}});

    const DcpProfile p = parseSpec(s);
    CHECK(p.name == "Ritimcraw Fixture");
    CHECK(p.copyright == "c");
    CHECK(p.uniqueCameraModel == "Cam");
    CHECK(p.calibrationSignature == "sig");
    CHECK(p.embedPolicy == 3);
    CHECK(p.defaultBlackRender == 1);
    REQUIRE(p.illuminantCount == 3);
    CHECK(p.illuminant[0].code == kIllumStdA);
    CHECK(p.illuminant[1].code == kIllumD65);
    CHECK(p.illuminant[2].code == kIllumOther);
    CHECK(p.illuminant[2].custom);
    CHECK(p.illuminant[2].customXy[0] == doctest::Approx(0.38));
    CHECK(p.illuminant[2].customXy[1] == doctest::Approx(0.37));
    REQUIRE(p.hasForward);
    for (int i = 0; i < 3; ++i) {
        for (int k = 0; k < 9; ++k) {
            CHECK(p.colorMatrix[i][k] == doctest::Approx(s.colorMatrix[i][k]).epsilon(1e-6));
            CHECK(p.forwardMatrix[i][k] == doctest::Approx(s.forwardMatrix[i][k]).epsilon(1e-6));
        }
        CHECK(p.hueSat[i].hueDiv == 6);
        CHECK(p.hueSat[i].satDiv == 3);
        CHECK(p.hueSat[i].valDiv == 2);
        CHECK(p.hueSat[i].encoding == 1);
        CHECK(p.hueSat[i].data == s.hueSat[i].data);
    }
    CHECK(p.look.hueDiv == 4);
    CHECK(p.look.data == s.look.data);
    CHECK(p.toneCurve == s.toneCurve);
    CHECK(p.baselineExposureOffset == doctest::Approx(-0.25));
    CHECK(p.unsupported == (kDcpUnsupportedRgbTables | kDcpUnsupportedPgtm2));

    // Not a DCP: TIFF magic is refused.
    std::vector<uint8_t> bad = writeDcpFixture(s);
    bad[2] = 42;
    bad[3] = 0;
    CHECK_FALSE(parseDcp(bad.data(), bad.size()).isOk());
}

TEST_CASE("dcp_white_and_weights") {
    // Robertson round trip near D65.
    double t = 0, tint = 0;
    dcpXyToTempTint({0.3127, 0.3290}, t, tint);
    CHECK(t == doctest::Approx(6504).epsilon(0.002));
    const DcpXy back = dcpTempTintToXy(t, tint);
    CHECK(back.x == doctest::Approx(0.3127).epsilon(1e-5));
    CHECK(back.y == doctest::Approx(0.3290).epsilon(1e-5));

    DcpFixtureSpec s; // 2 illuminants: StdA (2850 K) + D65 (6500 K)
    const DcpProfile p = parseSpec(s);
    double w[3];
    dcpIlluminantWeights(p, dcpTempTintToXy(2000, 0), w);
    CHECK(w[0] == 1.0);
    CHECK(w[1] == 0.0);
    dcpIlluminantWeights(p, dcpTempTintToXy(12000, 0), w);
    CHECK(w[0] == 0.0);
    CHECK(w[1] == 1.0);
    const double mid = 2.0 / (1.0 / 2850 + 1.0 / 6500); // half way in 1/T
    dcpIlluminantWeights(p, dcpTempTintToXy(mid, 0), w);
    CHECK(w[0] == doctest::Approx(0.5).epsilon(1e-3));
    CHECK(w[0] + w[1] == doctest::Approx(1.0));

    // A neutral rendered from the D65 white converges back to D65.
    const DcpXy d65{0.3127, 0.3290};
    double m[9];
    dcpXyzToCamera(p, d65, m);
    const double X = d65.x / d65.y, Z = (1 - d65.x - d65.y) / d65.y;
    double n[3];
    for (int i = 0; i < 3; ++i) n[i] = m[3 * i] * X + m[3 * i + 1] + m[3 * i + 2] * Z;
    const DcpXy xy = dcpNeutralToXy(p, n);
    CHECK(xy.x == doctest::Approx(d65.x).epsilon(1e-5));
    CHECK(xy.y == doctest::Approx(d65.y).epsilon(1e-5));

    // solveDcp: the solved camera -> XYZ D50 maps the neutral to D50 white.
    RawMeta meta;
    WhiteSpec ws;
    ws.kind = WhiteSpec::Kind::AsShotNeutral;
    for (int i = 0; i < 3; ++i) ws.neutral[i] = static_cast<float>(n[i]);
    for (bool fwd : {false, true}) {
        DcpFixtureSpec sf;
        sf.hasForward = fwd;
        const DcpProfile pf = parseSpec(sf);
        auto sol = solveDcp(pf, meta, ws, DcpOptions{});
        REQUIRE(sol.isOk());
        CHECK(sol->xy[0] == doctest::Approx(d65.x).epsilon(1e-4));
        const float* c = sol->cameraToXyzD50;
        double out[3];
        for (int i = 0; i < 3; ++i) out[i] = c[3 * i] * n[0] + c[3 * i + 1] * n[1] + c[3 * i + 2] * n[2];
        CHECK(out[0] / out[1] == doctest::Approx(0.3457 / 0.3585).epsilon(1e-4));
        CHECK(out[2] / out[1] == doctest::Approx((1 - 0.3457 - 0.3585) / 0.3585).epsilon(1e-4));
    }

    // Three illuminants: at the third light's own white it dominates.
    DcpFixtureSpec s3;
    s3.illuminantCount = 3; // StdA, D65, D50
    const DcpProfile p3 = parseSpec(s3);
    dcpIlluminantWeights(p3, {0.3457, 0.3585}, w);
    CHECK(w[2] == doctest::Approx(1.0).epsilon(1e-6));
    dcpIlluminantWeights(p3, dcpTempTintToXy(4000, 0), w);
    CHECK(w[0] + w[1] + w[2] == doctest::Approx(1.0));
    CHECK(w[0] > 0.0);
}

TEST_CASE("dcp_huesat_hue_wrap_is_continuous") {
    // Hue shift varies strongly with hue; the seam between the last hue
    // column and column 0 must interpolate, not jump.
    HsvTable t;
    t.hueDiv = 6;
    t.satDiv = 2;
    t.valDiv = 1;
    for (int h = 0; h < 6; ++h)
        for (int s = 0; s < 2; ++s) {
            t.data.push_back(10.0f * h); // degrees
            t.data.push_back(1.0f + 0.1f * h);
            t.data.push_back(1.0f);
        }
    // h = 5.999 and h = 0.001 at v = 1, s = 1.
    float a[3] = {1.0f, 0.0f, 0.001f};
    float b[3] = {1.0f, 0.001f, 0.0f};
    applyHueSatMapProPhoto(t, a, 1);
    applyHueSatMapProPhoto(t, b, 1);
    for (int c = 0; c < 3; ++c) CHECK(std::fabs(a[c] - b[c]) < 0.01f);

    // Identity table leaves pixels unchanged.
    HsvTable id;
    id.hueDiv = 6;
    id.satDiv = 2;
    for (int i = 0; i < 12; ++i) id.data.insert(id.data.end(), {0.0f, 1.0f, 1.0f});
    float px[6] = {0.2f, 0.5f, 0.1f, 2.0f, 1.0f, 0.5f};
    const float ref[6] = {0.2f, 0.5f, 0.1f, 2.0f, 1.0f, 0.5f};
    applyHueSatMapProPhoto(id, px, 2);
    for (int i = 0; i < 6; ++i) CHECK(px[i] == doctest::Approx(ref[i]).epsilon(1e-5));
}
