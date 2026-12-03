// test_dcp — WP 6.1 DCP core: parse round-trip, white/weight solve sanity,
// HueSatMap hue-wrap continuity. Synthetic only (fixture writer).

#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include <doctest.h>

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <vector>

#include <rawedit/Dcp.h>
#include <rawedit/Develop.h>
#include <rawedit/DngWriter.h>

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

// ---- WP 6.3: DCP in the CPU develop path ----

namespace {

struct DevelopFixture {
    std::vector<uint16_t> cfa;
    FrameInfo info;
    RawMeta meta;
};

// 16x16 RGGB frame with deterministic varied colours, a few sites clipped
// (stage 3 runs), real-clip neutral and a ForwardMatrix normalised so it
// maps camera white onto D50 (what the profile solve normalises to).
DevelopFixture developFixture() {
    DevelopFixture f;
    const uint32_t w = 16, h = 16;
    f.info.width = w;
    f.info.height = h;
    f.info.bitDepth = 16;
    f.info.cfa = CfaPattern::RGGB;
    f.info.activeArea = Rect{0, 0, static_cast<int>(w), static_cast<int>(h)};
    for (int i = 0; i < 4; ++i) f.meta.black[i] = 64;
    f.meta.white = 1023;
    const float n[3] = {0.336914f, 1.0f, 0.568359f};
    for (int c = 0; c < 3; ++c) {
        f.meta.asShotNeutral[c] = n[c];
        f.meta.wbGains[c] = 1.0f / n[c];
    }
    const double fm[9] = {0.6328125, 0.109375, 0.21875, 0.21875, 0.7578125, 0.0234375,
                          -0.0390625, -0.453125, 1.3203125};
    const double d50[3] = {0.3457 / 0.3585, 1.0, (1.0 - 0.3457 - 0.3585) / 0.3585};
    for (int r = 0; r < 3; ++r) {
        const double sum = fm[r * 3] + fm[r * 3 + 1] + fm[r * 3 + 2];
        for (int c = 0; c < 3; ++c)
            f.meta.forwardMatrix[r * 3 + c] = static_cast<float>(fm[r * 3 + c] * d50[r] / sum);
    }
    std::memset(f.meta.colorMatrix, 0, sizeof(f.meta.colorMatrix));
    std::memset(f.meta.calibration, 0, sizeof(f.meta.calibration));
    for (int i = 0; i < 3; ++i) {
        f.meta.colorMatrix[i * 4] = 1.0f;
        f.meta.calibration[i * 4] = 1.0f;
    }
    f.cfa.resize(static_cast<size_t>(w) * h);
    uint32_t seed = 12345;
    for (size_t i = 0; i < f.cfa.size(); ++i) {
        seed = seed * 1664525u + 1013904223u;
        f.cfa[i] = static_cast<uint16_t>(64 + (seed >> 8) % 960);
    }
    f.cfa[5 * w + 6] = 1023; // clipped sites
    f.cfa[5 * w + 7] = 1023;
    return f;
}

// The "identity" profile for this camera: the camera's own matrices, one
// illuminant, no tables, no tone, no exposure offset — it must add nothing.
DcpProfile identityProfile(const RawMeta& meta) {
    DcpProfile p;
    p.illuminantCount = 1;
    p.illuminant[0].code = 21; // D65
    std::memcpy(p.colorMatrix[0], meta.colorMatrix, sizeof(float) * 9);
    p.hasForward = true;
    std::memcpy(p.forwardMatrix[0], meta.forwardMatrix, sizeof(float) * 9);
    return p;
}

} // namespace

TEST_CASE("dcp_identity_profile_matches_develop_within_1_lsb") {
    const DevelopFixture f = developFixture();
    Grade g;
    const ImageF base = developCpu(f.cfa.data(), f.info, f.meta, g);

    DcpRenderCache cache;
    auto params = cache.get("identity", identityProfile(f.meta), f.meta,
                            dcpWhiteForGrade(true, g.tempK, g.tint), DcpOptions{});
    REQUIRE(params.isOk());
    for (bool recovery : {false, true}) {
        Grade gr = g;
        gr.highlightRecovery = recovery;
        const ImageF ref = developCpu(f.cfa.data(), f.info, f.meta, gr);
        gr.dcp = params->get();
        const ImageF out = developCpu(f.cfa.data(), f.info, f.meta, gr);
        REQUIRE(out.rgb.size() == ref.rgb.size());
        float worst = 0.0f;
        for (size_t i = 0; i < ref.rgb.size(); ++i) {
            const float tol = std::max(1.0f, std::fabs(ref.rgb[i])) / 65535.0f;
            worst = std::max(worst, std::fabs(out.rgb[i] - ref.rgb[i]) / tol);
        }
        CHECK(worst <= 1.0f); // in 16-bit LSBs
    }
    // dcp = nullptr stays the byte-identical legacy path.
    Grade nullDcp = g;
    nullDcp.dcp = nullptr;
    const ImageF again = developCpu(f.cfa.data(), f.info, f.meta, nullDcp);
    CHECK(std::memcmp(again.rgb.data(), base.rgb.data(), base.rgb.size() * sizeof(float)) == 0);
}

TEST_CASE("dcp_render_cache_rounds_white_and_skips_user_wb") {
    const DevelopFixture f = developFixture();
    const DcpProfile p = identityProfile(f.meta);
    DcpRenderCache cache(2);
    auto a = cache.get("id", p, f.meta, dcpWhiteForGrade(false, 4300.2f, 10.04f), DcpOptions{});
    auto b = cache.get("id", p, f.meta, dcpWhiteForGrade(false, 4299.8f, 9.96f), DcpOptions{});
    REQUIRE(a.isOk());
    REQUIRE(b.isOk());
    CHECK(a->get() == b->get()); // same 1 K / 0.1 tint bucket
    CHECK(cache.size() == 1);
    CHECK((*a)->cct == doctest::Approx(4300.0).epsilon(1e-3));

    // With a DCP the user temperature/tint are the solve's white, so the
    // develop's own WB stages 16-17 do not run on top of it.
    Grade manual;
    manual.asShot = false;
    manual.tempK = 4300.0f;
    manual.tint = -10.0f;
    manual.dcp = a->get();
    Grade asShotGrade = manual;
    asShotGrade.asShot = true;
    const ImageF m = developCpu(f.cfa.data(), f.info, f.meta, manual);
    const ImageF s = developCpu(f.cfa.data(), f.info, f.meta, asShotGrade);
    CHECK(std::memcmp(m.rgb.data(), s.rgb.data(), m.rgb.size() * sizeof(float)) == 0);
}

// ---- WP 6.4: GPU texture layout (the one coordinate source) ----

namespace {

// GL_LINEAR + CLAMP_TO_EDGE along one axis of n texels.
void glLinearAxis(float u, int n, int& i0, int& i1, float& f) {
    const float x = u * static_cast<float>(n) - 0.5f;
    const float fl = std::floor(x);
    f = x - fl;
    i0 = std::min(std::max(static_cast<int>(fl), 0), n - 1);
    i1 = std::min(std::max(static_cast<int>(fl) + 1, 0), n - 1);
}

// What the shader's textureLod returns for the packed table at uvw.
void sampleGpu(const DcpGpuTexture& t, const float uvw[3], float out[3]) {
    int x0, x1, y0, y1, z0, z1;
    float fx, fy, fz;
    glLinearAxis(uvw[0], t.width, x0, x1, fx);
    glLinearAxis(uvw[1], t.height, y0, y1, fy);
    glLinearAxis(uvw[2], t.depth, z0, z1, fz);
    auto at = [&](int x, int y, int z, int c) {
        return t.texels[4 * ((static_cast<size_t>(z) * t.height + y) * t.width + x) + c];
    };
    for (int c = 0; c < 3; ++c) {
        auto lerpX = [&](int y, int z) { return at(x0, y, z, c) * (1 - fx) + at(x1, y, z, c) * fx; };
        auto lerpY = [&](int z) { return lerpX(y0, z) * (1 - fy) + lerpX(y1, z) * fy; };
        out[c] = lerpY(z0) * (1 - fz) + lerpY(z1) * fz;
    }
}

} // namespace

TEST_CASE("dcp_gpu_layout_matches_cpu_lookup") {
    // A non-trivial 6x3x3 linear table: every entry distinct, so a wrong
    // column/row/slice or a broken hue seam shows up in the result.
    HsvTable t;
    t.hueDiv = 6;
    t.satDiv = 3;
    t.valDiv = 3;
    for (int v = 0; v < 3; ++v)
        for (int h = 0; h < 6; ++h)
            for (int s = 0; s < 3; ++s)
                t.data.insert(t.data.end(), {7.0f * h - 20.0f + 2.0f * v, 0.8f + 0.05f * h + 0.1f * s,
                                             0.9f + 0.03f * s + 0.04f * v + 0.01f * h});
    const DcpGpuTexture tex = dcpGpuPackHsvTable(t);
    REQUIRE(tex.width == 6 + kDcpGpuHuePad);
    REQUIRE(tex.height == 3);
    REQUIRE(tex.depth == 3);

    // Pixels across the hue circle (both sides of the seam), saturations and values.
    const float px[][3] = {{0.9f, 0.1f, 0.12f}, {0.9f, 0.12f, 0.1f}, {0.2f, 0.7f, 0.3f},
                           {0.3f, 0.35f, 0.8f}, {0.5f, 0.5f, 0.05f}, {0.05f, 0.6f, 0.6f},
                           {0.4f, 0.41f, 0.405f}, {0.95f, 0.02f, 0.9f}, {0.6f, 0.0f, 0.0001f}};
    for (const auto& p : px) {
        float cpu[3] = {p[0], p[1], p[2]};
        applyHueSatMapProPhoto(t, cpu, 1);

        // The shader's steps: rgb -> hsv, coordinate, filtered fetch, apply, hsv -> rgb.
        const float r = p[0], g = p[1], b = p[2];
        const float v = std::max(r, std::max(g, b));
        const float gap = v - std::min(r, std::min(g, b));
        float h = 0.0f, s = 0.0f;
        if (gap > 0.0f) {
            if (r == v) {
                h = (g - b) / gap;
                if (h < 0.0f) h += 6.0f;
            } else if (g == v) {
                h = 2.0f + (b - r) / gap;
            } else {
                h = 4.0f + (r - g) / gap;
            }
            s = gap / v;
        }
        float uvw[3], e[3];
        dcpGpuHsvCoord(t, h, std::min(s, 1.0f), std::min(v, 1.0f), uvw);
        sampleGpu(tex, uvw, e);
        float hh = h + e[0] * (6.0f / 360.0f);
        const float ss = std::min(s * e[1], std::max(s, 1.0f));
        const float vv = v * e[2];
        if (hh < 0.0f) hh += 6.0f;
        if (hh >= 6.0f) hh -= 6.0f;
        const int i = std::min(5, std::max(0, static_cast<int>(hh)));
        const float f = hh - static_cast<float>(i);
        const float pp = vv * (1 - ss), q = vv * (1 - ss * f), tt = vv * (1 - ss * (1 - f));
        const float rgb[6][3] = {{vv, tt, pp}, {q, vv, pp}, {pp, vv, tt},
                                 {pp, q, vv}, {tt, pp, vv}, {vv, pp, q}};
        for (int c = 0; c < 3; ++c) CHECK(rgb[i][c] == doctest::Approx(cpu[c]).epsilon(1e-5));
    }

    // valDiv = 1 -> depth 1; tone LUT rows of kDcpGpuToneRowWidth with entry i at (i % W, i / W).
    HsvTable flat = t;
    flat.valDiv = 1;
    flat.data.resize(6 * 3 * 3);
    CHECK(dcpGpuPackHsvTable(flat).depth == 1);
    std::vector<float> lut(kDcpToneLutSize);
    for (size_t i = 0; i < lut.size(); ++i) lut[i] = static_cast<float>(i) / (lut.size() - 1);
    const DcpGpuTexture tone = dcpGpuPackToneLut(lut);
    CHECK(tone.width == kDcpGpuToneRowWidth);
    CHECK(static_cast<size_t>(tone.width) * tone.height >= lut.size());
    CHECK(tone.texels[(4000 / kDcpGpuToneRowWidth) * tone.width + 4000 % kDcpGpuToneRowWidth] == lut[4000]);
}

TEST_CASE("dng_writer_embeds_dcp_respecting_embed_policy") {
    DcpFixtureSpec spec;
    spec.profileName = "Ritim Test DCP";
    spec.uniqueCameraModel = "TestCam X1";
    spec.illuminantCount = 2;
    spec.hasForward = true;
    spec.hueSat[0] = makeHsvTable(4, 2, 1);
    spec.hueSat[1] = makeHsvTable(4, 2, 1);
    spec.look = makeHsvTable(3, 2, 1);
    spec.toneCurve = {0.0f, 0.0f, 0.5f, 0.55f, 1.0f, 1.0f};
    spec.hasBaselineExposureOffset = true;
    spec.baselineExposureOffset = 0.25f;
    spec.embedPolicy = 2; // allow embed in this file only

    const DcpProfile profAllow = parseSpec(spec);
    spec.embedPolicy = 3; // no copy -> must NOT be embedded
    const DcpProfile profForbid = parseSpec(spec);

    FrameInfo frame;
    frame.width = 4;
    frame.height = 4;
    frame.bitDepth = 16;
    frame.cfa = CfaPattern::RGGB;
    frame.activeArea = Rect{0, 0, 4, 4};
    RawMeta meta;
    for (int i = 0; i < 4; ++i) meta.black[i] = 64;
    meta.white = 1023;
    meta.asShotNeutral[0] = 0.5f; meta.asShotNeutral[1] = 1.0f; meta.asShotNeutral[2] = 0.6f;
    for (int i = 0; i < 9; ++i) meta.colorMatrix[i] = (i % 4 == 0) ? 1.0f : 0.0f;
    std::vector<uint16_t> cfa(16, 200);

    const auto tmpDir = std::filesystem::temp_directory_path();
    const std::string allowPath = (tmpDir / "ritim_dcp_embed_allow.dng").string();
    const std::string forbidPath = (tmpDir / "ritim_dcp_embed_forbid.dng").string();
    const std::string plainPath = (tmpDir / "ritim_dcp_embed_plain.dng").string();

    auto readAll = [](const std::string& p) {
        std::ifstream f(p, std::ios::binary);
        return std::vector<uint8_t>((std::istreambuf_iterator<char>(f)),
                                    std::istreambuf_iterator<char>());
    };

    DngExtraMeta extraAllow;
    extraAllow.dcpProfile = &profAllow;
    REQUIRE(writeCfaDng(allowPath, cfa.data(), frame, meta, extraAllow).isOk());

    DngExtraMeta extraForbid;
    extraForbid.dcpProfile = &profForbid;
    REQUIRE(writeCfaDng(forbidPath, cfa.data(), frame, meta, extraForbid).isOk());

    REQUIRE(writeCfaDng(plainPath, cfa.data(), frame, meta, DngExtraMeta{}).isOk());

    const auto allowBytes = readAll(allowPath);
    const auto forbidBytes = readAll(forbidPath);
    const auto plainBytes = readAll(plainPath);
    std::remove(allowPath.c_str());
    std::remove(forbidPath.c_str());
    std::remove(plainPath.c_str());

    // Policy 3 must produce bytes identical to no profile at all.
    CHECK(forbidBytes == plainBytes);

    // Policy 2 must embed the profile's tags and round-trip through profileFromDngIfd.
    auto hdr = readTiffHeader(allowBytes.data(), allowBytes.size());
    REQUIRE(hdr.isOk());
    auto ifd = readTiffIfd(allowBytes.data(), allowBytes.size(), hdr->ifd0Offset, hdr->bigEndian);
    REQUIRE(ifd.isOk());
    auto back = profileFromDngIfd(*ifd);
    REQUIRE(back.isOk());
    CHECK(back->name == "Ritim Test DCP");
    CHECK(back->uniqueCameraModel == "TestCam X1");
    CHECK(back->illuminantCount == 2);
    CHECK(back->hasForward);
    CHECK(!back->hueSat[0].empty());
    CHECK(!back->look.empty());
    CHECK(back->toneCurve.size() == 6);
    CHECK(back->baselineExposureOffset == doctest::Approx(0.25f).epsilon(1e-4));
    CHECK(back->embedPolicy == 2);
}
