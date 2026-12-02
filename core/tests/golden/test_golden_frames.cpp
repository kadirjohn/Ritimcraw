// test_golden_frames - Faz 0 / WP 0.3: golden frame regression suite for the
// Ritimcraw C++ color core (desktop doctest). docs/GOLDEN_FRAMES.md.
//
// A fixed synthetic source frame (golden.hpp makeSourceFrame: grey ramps,
// saturated/muted/skin patches, dark toe, highlights above 1, two slightly
// out-of-gamut values) is pushed through the EXISTING core color paths and
// compared against stored goldens (core/tests/golden/data/*.golden). Every
// case pins what the core does TODAY; nothing here changes behavior and no
// color math is written here (only calls into applyNodes, applyOpenDrt,
// applyToneColorStagesCpu, tonemapFrame, applyLut).
//
// Normal run: compare only; a missing golden FAILS. Regenerate with
// RITIM_GOLDEN_UPDATE=1 (all) or RITIM_GOLDEN_UPDATE=<name substring>.
//
// Tolerances (see docs/GOLDEN_FRAMES.md): the stored value is the core's
// float32 output exactly; the tolerance only has to absorb the float
// difference between hosts (FMA contraction, libm), measured ~1e-7 relative.
// It is set 2-3 orders above that and still ~10x below a visible color step
// (1e-3 on a 0..1 code, 0.1 % of full scale), so a real change trips it.
// Linear / DWG scene-referred values reach 8.0, hence the relative term.

#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include <doctest.h>

#include <cmath>
#include <cstdlib>
#include <filesystem>
#include <string>
#include <vector>

#include <rawedit/Color.h>
#include <rawedit/ColorModel.h>
#include <rawedit/Develop.h>
#include <rawedit/Lut.h>
#include <rawedit/OpenDrt.h>
#include <rawedit/ProjectStage.h>
#include <rawedit/Transfer.h>

#include "golden.hpp"

using namespace rawedit;
using golden::ImageF;
using golden::Tolerance;

namespace {

// Linear-light stages (node chain back to linear 709, legacy tone stages,
// LUTs). atol 2e-4 + rtol 2e-4: 0.02 % of full scale / of the value.
const Tolerance kLinearTol{2e-4, 2e-4, 2e-5};
// Display-referred 0..1 code values (OpenDRT outputs): code differences of
// 1/1024 are the finest step the 10-bit / HDR paths resolve; stay below it.
const Tolerance kDisplayTol{5e-4, 0.0, 5e-5};

ImageF source() { return golden::makeSourceFrame(); }

GradeNode wheelNode() {
    GradeNode n;
    n.lift = {0.20f, -0.10f, 0.05f};
    n.gamma = {-0.10f, 0.15f, -0.10f};
    n.gain = {0.10f, 0.10f, 0.10f};
    n.offset = {0.05f, 0.00f, 0.01f};
    return n;
}

// A synthetic 17-point sRGB-encoded display look (teal-orange-ish split plus
// a gentle S): generated in code, so the test needs no .cube file.
Lut syntheticLook() {
    Lut l;
    l.n = 17;
    for (int k = 0; k < l.n; ++k)
        for (int j = 0; j < l.n; ++j)
            for (int i = 0; i < l.n; ++i) {
                const float r = static_cast<float>(i) / 16.0f;
                const float g = static_cast<float>(j) / 16.0f;
                const float b = static_cast<float>(k) / 16.0f;
                const float y = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                const float s = y * y * (3.0f - 2.0f * y) - y; // S-curve delta
                l.rgb.push_back(r + 0.6f * s + 0.04f * (y - 0.5f));
                l.rgb.push_back(g + 0.6f * s);
                l.rgb.push_back(b + 0.6f * s - 0.04f * (y - 0.5f));
            }
    l.title = "ritimcraw-golden-look";
    return l;
}

} // namespace

// ---- harness self-checks (no golden files involved) --------------------

TEST_CASE("golden harness: compareFloatImages measures and locates the worst sample") {
    const ImageF a = source();
    ImageF b = a;
    auto same = golden::compareFloatImages(a, b);
    CHECK(same.ok);
    CHECK(same.maxAbs == 0.0);
    CHECK(same.failing == 0);

    // one sample moved by 0.01: out of the default tolerance, located exactly
    const size_t idx = (static_cast<size_t>(40) * a.w + 13) * 3 + 1; // x=13 y=40 G
    b.rgb[idx] += 0.01f;
    auto r = golden::compareFloatImages(b, a);
    CHECK_FALSE(r.ok);
    CHECK(r.failing == 1);
    CHECK(r.worstX == 13);
    CHECK(r.worstY == 40);
    CHECK(r.worstCh == 1);
    CHECK(r.maxAbs == doctest::Approx(0.01).epsilon(1e-3));
    CHECK(r.summary.find("x=13 y=40 ch=G") != std::string::npos);

    // a loose tolerance accepts it
    golden::Tolerance loose;
    loose.atol = 0.02;
    loose.meanAtol = 1.0;
    CHECK(golden::compareFloatImages(b, a, loose).ok);

    // the mean criterion trips independently of the per-sample one
    ImageF c = a;
    for (float& v : c.rgb)
        v += 1e-4f;
    golden::Tolerance meanTight;
    meanTight.atol = 1e-3;
    meanTight.rtol = 0.0;
    meanTight.meanAtol = 1e-5;
    auto m = golden::compareFloatImages(c, a, meanTight);
    CHECK_FALSE(m.ok);
    CHECK(m.failing == 0);
}

TEST_CASE("golden harness: size mismatch and non-finite values are failures") {
    const ImageF a = source();
    ImageF small = golden::makeBlank(8, 8);
    auto sz = golden::compareFloatImages(small, a);
    CHECK_FALSE(sz.ok);
    CHECK(sz.sizeMismatch);

    ImageF nan = a;
    nan.rgb[7] = std::nanf("");
    auto n = golden::compareFloatImages(nan, a);
    CHECK_FALSE(n.ok);
    CHECK(n.nonFinite == 1);
    // NaN on both sides is "the same"
    ImageF nan2 = a;
    nan2.rgb[7] = std::nanf("");
    CHECK(golden::compareFloatImages(nan, nan2).ok);
}

TEST_CASE("golden harness: store round trip, missing / corrupt goldens fail, update rewrites") {
    namespace fs = std::filesystem;
    const fs::path dir = fs::temp_directory_path() / "ritim_golden_selftest";
    std::error_code ec;
    fs::remove_all(dir, ec);
    const std::string d = dir.string();
    const ImageF img = source();
    const Tolerance tol{1e-6, 0.0, 1e-7};

    // missing -> Missing (a failing status), no file created
    auto miss = golden::verifyGoldenIn(d, "selftest", img, tol, false);
    CHECK(miss.status == golden::GoldenStatus::Missing);
    CHECK_FALSE(miss.passed());
    CHECK(miss.message.find("RITIM_GOLDEN_UPDATE=selftest") != std::string::npos);
    CHECK_FALSE(fs::exists(dir / "selftest.golden"));

    // update writes, then the exact image matches
    auto up = golden::verifyGoldenIn(d, "selftest", img, tol, true);
    CHECK(up.status == golden::GoldenStatus::Updated);
    CHECK(up.passed());
    CHECK(fs::file_size(dir / "selftest.golden") < 100 * 1024);
    auto ok = golden::verifyGoldenIn(d, "selftest", img, tol, false);
    CHECK(ok.status == golden::GoldenStatus::Match);

    // a changed image mismatches and names the worst sample
    ImageF bad = img;
    bad.rgb[100] += 0.05f;
    auto mm = golden::verifyGoldenIn(d, "selftest", bad, tol, false);
    CHECK(mm.status == golden::GoldenStatus::Mismatch);
    CHECK_FALSE(mm.passed());
    CHECK(mm.message.find("worst at") != std::string::npos);

    // update is idempotent: rewriting the same image gives the same bytes
    const auto before = golden::encodeGolden(img);
    golden::verifyGoldenIn(d, "selftest", img, tol, true);
    std::ifstream f((dir / "selftest.golden").string(), std::ios::binary);
    const std::vector<uint8_t> disk((std::istreambuf_iterator<char>(f)), std::istreambuf_iterator<char>());
    CHECK(disk == before);

    // a flipped payload byte is caught by the checksum, a truncation by the size
    std::vector<uint8_t> corrupt = before;
    corrupt[corrupt.size() - 5] ^= 0x40;
    ImageF dummy;
    CHECK(golden::decodeGolden(corrupt, dummy).find("checksum") != std::string::npos);
    std::vector<uint8_t> shortBytes(before.begin(), before.end() - 4);
    CHECK_FALSE(golden::decodeGolden(shortBytes, dummy).empty());
    CHECK_FALSE(golden::decodeGolden({'x'}, dummy).empty());

    fs::remove_all(dir, ec);
}

TEST_CASE("golden harness: the source frame is deterministic and well formed") {
    const ImageF a = source(), b = source();
    CHECK(a.w == golden::kFrameW);
    CHECK(a.h == golden::kFrameH);
    CHECK(a.rgb == b.rgb);
    // anchors: mid grey patch (col 7, row 5) and the ramp ends
    auto px = [&a](uint32_t x, uint32_t y, int c) { return a.rgb[(static_cast<size_t>(y) * a.w + x) * 3 + c]; };
    CHECK(px(7 * 8 + 3, 16 + 5 * 8 + 3, 1) == doctest::Approx(0.18f));
    CHECK(px(0, 0, 0) == 0.0f);
    CHECK(px(63, 0, 0) == doctest::Approx(1.0f));
    CHECK(px(0, 8, 0) == doctest::Approx(std::exp2(-10.0f)));
    CHECK(px(63, 8, 0) == doctest::Approx(8.0f));
    // the highlight row really exceeds 1 and the out-of-gamut patch is negative
    CHECK(px(3 * 8 + 3, 16 + 4 * 8 + 3, 0) == doctest::Approx(8.0f));
    CHECK(px(4 * 8 + 3, 16 + 5 * 8 + 3, 0) < 0.0f);
}

// ---- golden cases ------------------------------------------------------

TEST_CASE("golden source frame: the generator output itself is pinned") {
    // Every other golden grades this frame; if the generator drifts, this
    // fails first and names the real cause instead of 12 downstream diffs.
    golden::checkGolden("source_frame", source(), Tolerance{1e-6, 1e-6, 1e-7});
}

TEST_CASE("golden (a): neutral node chain is the identity") {
    // Neutral node(s): applyNodes skips them, Rec709Linear output touches
    // nothing -> output == input. Compared to the INPUT, no golden file.
    ImageF img = source();
    const ImageF in = img;
    GradeNode neutral[2]; // two neutral nodes in a chain
    REQUIRE(applyNodes(img, neutral, 2));
    const auto same = golden::compareFloatImages(img, in, Tolerance{1e-7, 0.0, 1e-8});
    INFO(same.summary);
    CHECK(same.ok);

    // an empty chain too
    ImageF empty = source();
    REQUIRE(applyNodes(empty, nullptr, 0));
    CHECK(golden::compareFloatImages(empty, in, Tolerance{1e-7, 0.0, 1e-8}).ok);

    // The DWG round trip (709 -> DWG matrix -> 709) with a neutral chain is
    // the identity to matrix precision: pins the two gamut matrices.
    ImageF dwg = source();
    REQUIRE(applyNodes(dwg, neutral, 2, NodesOutput::DwgLinear));
    for (size_t i = 0; i < dwg.rgb.size(); i += 3) {
        float back[3];
        dwgToLinear709(&dwg.rgb[i], back);
        dwg.rgb[i] = back[0];
        dwg.rgb[i + 1] = back[1];
        dwg.rgb[i + 2] = back[2];
    }
    const auto rt = golden::compareFloatImages(dwg, in, Tolerance{2e-5, 2e-5, 2e-6});
    INFO(rt.summary);
    CHECK(rt.ok);
}

TEST_CASE("golden (b): lift / gamma / gain / offset wheels") {
    ImageF img = source();
    GradeNode n = wheelNode();
    REQUIRE(applyNodes(img, &n, 1));
    golden::checkGolden("nodes_lggo", img, kLinearTol);
}

TEST_CASE("golden (c): log wheels shadow / mid / high with default and custom range") {
    GradeNode n;
    n.logShadow = {0.20f, 0.10f, 0.30f};
    n.logMid = {-0.10f, 0.15f, -0.20f};
    n.logHi = {0.15f, -0.10f, 0.25f};
    {
        ImageF img = source();
        REQUIRE(applyNodes(img, &n, 1));
        golden::checkGolden("nodes_log_default_range", img, kLinearTol);
    }
    {
        // the range moves the zone boundaries (DI code values)
        GradeNode r = n;
        r.logLow = 0.20f;
        r.logHigh = 0.45f;
        ImageF img = source();
        REQUIRE(applyNodes(img, &r, 1));
        golden::checkGolden("nodes_log_custom_range", img, kLinearTol);
    }
}

TEST_CASE("golden (d): temp / tint + contrast / pivot + saturation") {
    GradeNode n;
    n.temp = 0.35f;
    n.tint = -0.25f;
    n.contrast = 1.30f;
    n.pivot = 0.40f;
    n.sat = 0.80f;
    ImageF img = source();
    REQUIRE(applyNodes(img, &n, 1));
    golden::checkGolden("nodes_temp_tint_contrast_sat", img, kLinearTol);
}

TEST_CASE("golden (d2): a three-node chain - order, enable, mix, hue") {
    GradeNode a;
    a.gain = {0.0f, 0.0f, 0.15f};
    a.sat = 1.15f;
    GradeNode off = wheelNode(); // a strong node that is DISABLED: must not show
    off.enabled = false;
    GradeNode c;
    c.hue = 20.0f;
    c.contrast = 1.2f;
    c.mix = 0.5f;
    const GradeNode chain[3] = {a, off, c};
    ImageF img = source();
    REQUIRE(applyNodes(img, chain, 3));
    // the disabled node is truly skipped: dropping it gives the same image
    ImageF dropped = source();
    const GradeNode two[2] = {a, c};
    REQUIRE(applyNodes(dropped, two, 2));
    CHECK(golden::compareFloatImages(img, dropped, Tolerance{1e-7, 0.0, 1e-8}).ok);
    golden::checkGolden("nodes_chain_order_enable_mix", img, kLinearTol);
}

TEST_CASE("golden (e1): curves (Y + per-channel)") {
    GradeNode n;
    n.curveY.points = {{0.0f, 0.02f}, {0.35f, 0.30f}, {0.65f, 0.72f}, {1.0f, 0.98f}};
    n.curveR.points = {{0.0f, 0.0f}, {0.5f, 0.56f}, {1.0f, 1.0f}};
    n.curveB.points = {{0.0f, 0.0f}, {0.5f, 0.45f}, {1.0f, 1.0f}};
    REQUIRE(n.hasCurves());
    ImageF img = source();
    REQUIRE(applyNodes(img, &n, 1));
    golden::checkGolden("nodes_curves", img, kLinearTol);
}

TEST_CASE("golden (e5): WP 5.8 HSL curves - neutral is bit-identical, one graded case") {
    // A node whose HSL curves are all on the 0.5 line is NEUTRAL: skipped,
    // the frame is bit-identical (the "neutral = same bytes" contract).
    {
        GradeNode flat;
        flat.hsl[kHslHueHue].points = {{0.1f, 0.5f}, {0.6f, 0.5f}};
        flat.hsl[kHslLumSat].points = {{0.5f, 0.5f}};
        CHECK_FALSE(flat.hasHsl());
        CHECK(flat.isNeutral());
        ImageF img = source();
        const ImageF in = img;
        REQUIRE(applyNodes(img, &flat, 1));
        CHECK(img.rgb == in.rgb);
        // ...and next to a live knob the flat curves change nothing either.
        GradeNode a;
        a.sat = 1.2f;
        GradeNode b = a;
        b.hsl[kHslHueSat].points = {{0.3f, 0.5f}};
        ImageF ia = source(), ib = source();
        REQUIRE(applyNodes(ia, &a, 1));
        REQUIRE(applyNodes(ib, &b, 1));
        CHECK(ia.rgb == ib.rgb);
    }
    // The graded case: all four curves live (periodic hue axes with a
    // point near the wrap, a clamped Lum axis).
    GradeNode n;
    n.hsl[kHslHueHue].points = {{0.02f, 0.62f}, {0.33f, 0.42f}, {0.66f, 0.5f}};
    n.hsl[kHslHueSat].points = {{0.0f, 0.5f}, {0.17f, 0.75f}, {0.5f, 0.3f}, {0.9f, 0.55f}};
    n.hsl[kHslHueLum].points = {{0.08f, 0.6f}, {0.6f, 0.4f}};
    n.hsl[kHslLumSat].points = {{0.0f, 0.2f}, {0.4f, 0.5f}, {1.0f, 0.35f}};
    REQUIRE(n.hasHsl());
    ImageF img = source();
    REQUIRE(applyNodes(img, &n, 1));
    golden::checkGolden("nodes_hsl_curves", img, kLinearTol);
}

TEST_CASE("golden (e2): node LUT through the managed binding (sRGB-encoded look)") {
    const Lut look = syntheticLook();
    GradeNode n;
    n.lut = &look;
    n.lutInterp.input = {GamutId::Rec709, TransferId::Srgb};
    n.lutInterp.output = {GamutId::Rec709, TransferId::Srgb};
    n.lutInterp.role = LutRole::DisplayLook;
    n.lutMix = 0.85f;
    REQUIRE(n.hasLut());
    ImageF img = source();
    REQUIRE(applyNodes(img, &n, 1));
    golden::checkGolden("nodes_lut_srgb_look", img, kLinearTol);
}

TEST_CASE("golden (e3): legacy tone/color stages 9-20 (applyToneColorStagesCpu)") {
    Grade g;
    g.exposureEv = 0.30f;
    g.contrast = 20.0f;
    g.shadows = 15.0f;
    g.midtones = -10.0f;
    g.highlights = 30.0f;
    g.blackPoint = 8.0f;
    g.whitePoint = -5.0f;
    g.saturation = 18.0f;
    g.asShot = false; // manual WB: stages 16-17 run
    g.tempK = 6800.0f;
    g.tint = 12.0f;
    g.wheelShadowX = -0.25f;
    g.wheelShadowY = 0.10f;
    g.wheelHighX = 0.30f;
    g.wheelHighY = -0.05f;
    g.splitShadowHue = 220.0f;
    g.splitHighlightHue = 40.0f;
    g.splitBalance = 10.0f;
    ImageF img = source();
    applyToneColorStagesCpu(img, g);
    golden::checkGolden("legacy_tone_color_stages", img, kLinearTol);

    // + the tonemapping stage 23 on top (ACES fit), still linear 709 out
    ImageF aces = img;
    tonemapFrame(aces, 1);
    golden::checkGolden("legacy_stage23_aces", aces, kDisplayTol);
}

TEST_CASE("golden (e4): legacy stage 24 .cube LUT (applyLut, linear 709 contract)") {
    // A cube generated in code, parsed by the real parser: exercises
    // parseCubeText + the trilinear sampler on a frame that goes past the
    // table domain (values > 1 clamp to the table edge).
    const Lut look = syntheticLook();
    std::string cube = "TITLE \"ritimcraw-golden-look\"\nLUT_3D_SIZE " + std::to_string(look.n) + "\n";
    char line[96];
    for (size_t i = 0; i < look.rgb.size(); i += 3) {
        std::snprintf(line, sizeof(line), "%.7f %.7f %.7f\n", look.rgb[i], look.rgb[i + 1], look.rgb[i + 2]);
        cube += line;
    }
    const auto parsed = parseCubeText(cube);
    REQUIRE(parsed.isOk());
    ImageF img = source();
    applyLut(img, *parsed, 0.75f);
    golden::checkGolden("legacy_lut_stage24", img, kLinearTol);
}

TEST_CASE("golden (f): OpenDRT output transforms from the node chain's DWG output") {
    // Node chain (a mild grade) -> DWG linear -> OpenDRT: the F1 product
    // path. One case per display target the plan's HDR/SDR work touches.
    GradeNode n;
    n.gain.master = 0.10f;
    n.sat = 1.10f;
    ImageF dwg = source();
    REQUIRE(applyNodes(dwg, &n, 1, NodesOutput::DwgLinear));

    OpenDrtSpec sdr; // Standard look, sRGB 2.2, 100 nit
    {
        ImageF img = dwg;
        applyOpenDrt(img, sdr);
        golden::checkGolden("drt_sdr_srgb22", img, kDisplayTol);
    }
    {
        OpenDrtSpec s = sdr;
        s.display = OpenDrtDisplay::Hlg1000;
        ImageF img = dwg;
        applyOpenDrt(img, s);
        golden::checkGolden("drt_hlg1000", img, kDisplayTol);
    }
    {
        OpenDrtSpec s = sdr;
        s.display = OpenDrtDisplay::Pq1000;
        ImageF img = dwg;
        applyOpenDrt(img, s);
        golden::checkGolden("drt_pq1000", img, kDisplayTol);
    }
    {
        // The baked (65^3, trilinear) route the GPU preview runs.
        const auto lut = bakedOpenDrtLut(sdr);
        REQUIRE(lut);
        ImageF img = dwg;
        applyOpenDrtBaked(img, *lut);
        golden::checkGolden("drt_baked_sdr_srgb22", img, kDisplayTol);
    }
}

TEST_CASE("golden (g): WP 5.2 project stage - clip grade, then project grade, ONE output transform") {
    // The split export path (docs/PROJECT_GRADE.md): the clip chain runs
    // WITHOUT its output (NodesOutput::Rec709Linear), the frame is packed
    // to the 16-bit working DI frame, and the project stage applies the
    // project chain plus the single output transform.
    GradeNode clip = wheelNode();
    GradeNode project;
    project.temp = 0.15f;
    project.sat = 0.85f;
    project.contrast = 1.10f;

    ImageF clipped = source();
    REQUIRE(applyNodes(clipped, &clip, 1)); // clip grade, output skipped
    std::vector<uint16_t> working(clipped.rgb.size());
    packWorkingDi16(clipped, working.data());
    const size_t n = clipped.rgb.size();

    auto bytes = [&](const ImageF& display) {
        std::vector<uint8_t> b(n);
        quantizeDisplayRgb888(display, b.data());
        return b;
    };
    auto maxDiff = [&](const std::vector<uint8_t>& a, const std::vector<uint8_t>& b) {
        int m = 0;
        for (size_t i = 0; i < n; ++i) m = std::max(m, std::abs(int(a[i]) - int(b[i])));
        return m;
    };

    for (const bool drt : {false, true}) {
        ProjectOutput out;
        out.mode = drt ? ProjectOutput::Mode::OpenDrt : ProjectOutput::Mode::Rec709Oetf;
        // The pre-5.2 single-call clip render (the export tail's math): clip nodes + its own output.
        ImageF direct = source();
        REQUIRE(applyNodes(direct, &clip, 1, drt ? NodesOutput::DwgLinear : NodesOutput::Rec709Linear));
        if (drt) applyOpenDrtBaked(direct, *bakedOpenDrtLut(out.drt));
        else for (float& v : direct.rgb) v = linearToRec709(v);
        const auto directBytes = bytes(direct);

        // (1) Empty project grade through the split path == the clip's own render
        //     (16-bit working quantization only): the output transform ran ONCE.
        ImageF empty = unpackWorkingDi16(working.data(), clipped.w, clipped.h);
        REQUIRE(applyProjectStage(empty, nullptr, 0, out));
        INFO("drt=" << drt);
        CHECK(maxDiff(bytes(empty), directBytes) <= 1);

        // (2) Negative control: a second output transform on top is far off.
        ImageF twice = empty;
        if (drt) {
            for (size_t i = 0; i < twice.rgb.size(); i += 3) linear709ToDwg(&direct.rgb[i], &twice.rgb[i]);
            applyOpenDrtBaked(twice, *bakedOpenDrtLut(out.drt));
        } else {
            for (float& v : twice.rgb) v = linearToRec709(v);
        }
        CHECK(maxDiff(bytes(twice), directBytes) > 8);

        // (3) Order: clip chain then project chain == ONE chain [clip, project] in a single pass.
        ImageF split = unpackWorkingDi16(working.data(), clipped.w, clipped.h);
        REQUIRE(applyProjectStage(split, &project, 1, out));
        ImageF joined = source();
        const GradeNode both[2] = {clip, project};
        REQUIRE(applyNodes(joined, both, 2, drt ? NodesOutput::DwgLinear : NodesOutput::Rec709Linear));
        if (drt) applyOpenDrtBaked(joined, *bakedOpenDrtLut(out.drt));
        else for (float& v : joined.rgb) v = linearToRec709(v);
        CHECK(maxDiff(bytes(split), bytes(joined)) <= 1);

        golden::checkGolden(drt ? "project_stage_drt_sdr" : "project_stage_rec709", split, kDisplayTol);
    }

    // Stills: a display code round trip through the working frame is exact for every grey byte.
    std::vector<uint8_t> grey(256 * 3);
    for (int i = 0; i < 256; ++i) grey[i * 3] = grey[i * 3 + 1] = grey[i * 3 + 2] = static_cast<uint8_t>(i);
    std::vector<uint16_t> gw(grey.size());
    displayRgb888ToWorkingDi16(grey.data(), 256, gw.data());
    ImageF g = unpackWorkingDi16(gw.data(), 256, 1);
    REQUIRE(applyProjectStage(g, nullptr, 0, ProjectOutput{}));
    std::vector<uint8_t> back(grey.size());
    quantizeDisplayRgb888(g, back.data());
    CHECK(back == grey);
}
