// test_dng_reader — WP 7.2 DngReader + Lj92 acceptance
// (docs/FEATURE_EXPANSION_PLAN.md §4 WP 7.2): uncompressed 12/14/16-bit and
// LJ92 (predictors 1 and 6, 2 and 4 components, tiled) read back bit-identical.

#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include <doctest.h>

#include <rawedit/DngReader.h>

#include "fixtures/DngFixtureWriter.h"

#include <cstdio>
#include <fcntl.h>
#include <string>
#include <unistd.h>
#include <vector>

using namespace rawedit;
using namespace rawedit::testfx;

namespace {

std::string tmpPath(const std::string& tag) {
    static int seq = 0;
    return "/tmp/ritimcraw_wp72_" + std::to_string(::getpid()) + "_" + std::to_string(seq++) +
           "_" + tag + ".dng";
}

// Reads `path` through both entry points (fd + memory) and returns the fd result.
std::vector<uint16_t> readBoth(const std::string& path, DngFrameLayout* layoutOut = nullptr) {
    const int fd = ::open(path.c_str(), O_RDONLY);
    REQUIRE(fd >= 0);
    DngColorTags color;
    DngTimeTags time;
    auto L = probeDng(fd, &color, &time);
    REQUIRE_MESSAGE(L.isOk(), L.detail);
    std::vector<uint16_t> viaFd;
    std::vector<uint8_t> scratch;
    auto r = readDngCfa(fd, *L, viaFd, scratch);
    ::close(fd);
    REQUIRE_MESSAGE(r.isOk(), r.detail);

    const std::vector<uint8_t> bytes = readFixtureFile(path);
    auto M = probeDngFromMemory(bytes.data(), bytes.size(), nullptr, nullptr);
    REQUIRE(M.isOk());
    std::vector<uint16_t> viaMem;
    REQUIRE(readDngCfaFromMemory(bytes.data(), bytes.size(), *M, viaMem).isOk());
    CHECK(viaMem == viaFd);
    if (layoutOut) *layoutOut = *L;
    return viaFd;
}

std::vector<uint16_t> readFixture(const CfaFixtureImage& img, const DngFixtureSpec& spec,
                                  DngFrameLayout* layoutOut = nullptr) {
    const std::string path = tmpPath("fx");
    REQUIRE(writeFixtureFile(path, buildCfaDngFixture(img, spec)));
    auto out = readBoth(path, layoutOut);
    std::remove(path.c_str());
    return out;
}

} // namespace

TEST_CASE("dng_reader_uncompressed_12_14_16_bit_identical") {
    // 12-bit strips (last strip short), 14-bit padded tiles.
    {
        const CfaFixtureImage img = makeCfaFixture(38, 22, 12, 3, CfaPattern::GRBG);
        DngFixtureSpec fx;
        fx.rowsPerStrip = 8;
        fx.black[0] = 60; fx.black[1] = 62; fx.black[2] = 64; fx.black[3] = 66;
        DngFrameLayout L;
        CHECK(readFixture(img, fx, &L) == img.samples);
        CHECK(L.bitsPerSample == 12);
        CHECK(L.cfa == CfaPattern::GRBG);
        CHECK(L.black[0] == 60.0f);
        CHECK(L.black[3] == 66.0f);
        CHECK(L.white == 4095.0f);
        CHECK(L.warnings == 0);
    }
    {
        const CfaFixtureImage img = makeCfaFixture(40, 24, 14, 5, CfaPattern::BGGR);
        DngFixtureSpec fx;
        fx.tiled = true;
        fx.tileWidth = 16;
        fx.tileHeight = 16;
        CHECK(readFixture(img, fx) == img.samples);
    }
    // 16-bit, written by the product DngWriter.
    {
        const CfaFixtureImage img = makeCfaFixture(36, 20, 16, 9, CfaPattern::RGGB);
        const std::string path = tmpPath("prod16");
        REQUIRE(writeCfaFixtureViaDngWriter(path, img, 128, 65535).isOk());
        DngFrameLayout L;
        CHECK(readBoth(path, &L) == img.samples);
        CHECK(L.black[0] == 128.0f);
        std::remove(path.c_str());
    }
}

TEST_CASE("dng_reader_lj92_predictors_components_tiles_bit_identical") {
    const CfaFixtureImage img12 = makeCfaFixture(40, 24, 12, 11, CfaPattern::RGGB);
    const CfaFixtureImage img16 = makeCfaFixture(40, 24, 16, 13, CfaPattern::GBRG);
    for (int predictor : {1, 6}) {
        for (int comps : {2, 4}) {
            CAPTURE(predictor);
            CAPTURE(comps);
            DngFixtureSpec tiled;
            tiled.compression = 7;
            tiled.tiled = true;
            tiled.tileWidth = 16;
            tiled.tileHeight = 16; // 40x24 -> padded edge tiles
            tiled.ljComponents = comps;
            tiled.ljPredictor = predictor;
            CHECK(readFixture(img12, tiled) == img12.samples);
            CHECK(readFixture(img16, tiled) == img16.samples);

            DngFixtureSpec strips = tiled;
            strips.tiled = false;
            strips.rowsPerStrip = 8;
            CHECK(readFixture(img12, strips) == img12.samples);
        }
    }
    // One component, one strip.
    DngFixtureSpec one;
    one.compression = 7;
    one.ljComponents = 1;
    one.ljPredictor = 6;
    CHECK(readFixture(img16, one) == img16.samples);
}
