// test_dng_sequence_source — WP 7.1 Source backend split + DngSequenceBackend
// acceptance tests (docs/FEATURE_EXPANSION_PLAN.md §4 WP 7.1).

#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include <doctest.h>

#include <rawedit/DngPrefetcher.h>
#include <rawedit/Source.h>
#include <rawedit/SourceBackend.h>

#include "fixtures/DngFixtureWriter.h"

#include <atomic>
#include <cstdio>
#include <fcntl.h>
#include <memory>
#include <string>
#include <unistd.h>
#include <vector>

using namespace rawedit;
using namespace rawedit::testfx;

namespace {

class TempDirFiles {
public:
    ~TempDirFiles() {
        for (const auto& p : paths_)
            std::remove(p.c_str());
    }

    std::string addBytes(const std::vector<uint8_t>& bytes, const std::string& tag) {
        static int seq = 0;
        const std::string path = "/tmp/ritimcraw_wp71_" + std::to_string(::getpid()) +
                                 "_" + std::to_string(seq++) + "_" + tag + ".dng";
        REQUIRE(writeFixtureFile(path, bytes));
        paths_.push_back(path);
        return path;
    }

    std::string reservePath(const std::string& tag) {
        static int seq = 0;
        const std::string path = "/tmp/ritimcraw_wp71_" + std::to_string(::getpid()) +
                                 "_" + std::to_string(seq++) + "_" + tag + ".dng";
        paths_.push_back(path);
        return path;
    }

private:
    std::vector<std::string> paths_;
};

class PathFrameProvider final : public FrameFileProvider {
public:
    PathFrameProvider(std::vector<std::string> paths, std::vector<int64_t> frameNums)
        : paths_(std::move(paths)), frameNums_(std::move(frameNums)) {}

    size_t count() const override { return paths_.size(); }

    int openFrame(size_t i) override {
        if (i >= paths_.size() || paths_[i].empty())
            return -1;
        return ::open(paths_[i].c_str(), O_RDONLY);
    }

    int64_t frameNumber(size_t i) const override {
        return i < frameNums_.size() ? frameNums_[i] : -1;
    }

private:
    std::vector<std::string> paths_;
    std::vector<int64_t> frameNums_;
};

} // namespace

TEST_CASE("dng_sequence_three_frames_plus_missing_slot_hold_and_black") {
    TempDirFiles files;

    const CfaFixtureImage img0 = makeCfaFixture(32, 16, 12, /*seed=*/101, CfaPattern::RGGB);
    const CfaFixtureImage img1 = makeCfaFixture(32, 16, 12, /*seed=*/202, CfaPattern::RGGB);
    const CfaFixtureImage img2 = makeCfaFixture(32, 16, 12, /*seed=*/303, CfaPattern::RGGB);
    REQUIRE(img0.samples != img1.samples);
    REQUIRE(img1.samples != img2.samples);

    DngFixtureSpec fx;
    fx.compression = 1;
    fx.tiled = false;
    fx.black[0] = fx.black[1] = fx.black[2] = fx.black[3] = 64;
    fx.white = 4095;
    fx.uniqueCameraModel = "Ritimcraw SeqCam";

    const std::vector<std::string> paths = {
        files.addBytes(buildCfaDngFixture(img0, fx), "f0"),
        files.addBytes(buildCfaDngFixture(img1, fx), "f1"),
        files.addBytes(buildCfaDngFixture(img2, fx), "f2"),
    };
    const std::vector<int64_t> nums = {1000, 1001, 1003};

    // 4 timeline slots: 0 -> file 0, 1 -> file 1, 2 -> missing, 3 -> file 2.
    {
        DngSequenceSpec spec;
        spec.fps = 24.0;
        spec.gaps = GapPolicy::Hold;
        spec.slotToFile = {0, 1, -1, 2};

        auto srcRes = Source::openDngSequence(
            std::make_unique<PathFrameProvider>(paths, nums), spec);
        REQUIRE(srcRes.isOk());
        Source& src = **srcRes.value;

        CHECK(src.frameCount() == 4);
        CHECK(src.reopenIndependentFd() == -1);
        CHECK(src.sensorOrientationDeg() == 0);
        CHECK(src.orientationWarning().empty());

        const auto audio = src.audioInfo();
        REQUIRE(audio.isOk());
        CHECK(audio->sampleRate == 0);
        CHECK(audio->channels == 0);
        const auto pcm = src.readAudio();
        REQUIRE(pcm.isOk());
        CHECK(pcm->empty());

        const RawMeta& meta = src.rawMeta();
        for (int k = 0; k < 4; ++k) CHECK(meta.black[k] == 64);
        CHECK(meta.white == 4095);
        CHECK(meta.asShotNeutral[0] == doctest::Approx(0.5f));
        CHECK(meta.asShotNeutral[1] == doctest::Approx(1.0f));
        CHECK(meta.asShotNeutral[2] == doctest::Approx(0.6f));
        CHECK(meta.wbGains[0] == doctest::Approx(2.0f));
        CHECK(src.containerIdentity().uniqueCameraModel == "Ritimcraw SeqCam");

        const FrameInfo fi0 = src.frameInfo(0);
        const FrameInfo fi1 = src.frameInfo(1);
        const FrameInfo fi2 = src.frameInfo(2);
        const FrameInfo fi3 = src.frameInfo(3);
        CHECK(fi0.width == 32);
        CHECK(fi0.height == 16);
        CHECK(fi0.bitDepth == 12);
        CHECK(fi0.cfa == CfaPattern::RGGB);
        CHECK(fi0.ptsUs == 0);
        CHECK(fi1.ptsUs == 41667);
        CHECK(fi2.ptsUs == 83333);
        CHECK(fi3.ptsUs == 125000);
        CHECK(src.frameInfo(99).width == 0);

        auto r0 = src.readFrame(0);
        auto r1 = src.readFrame(1);
        auto r2 = src.readFrame(2);
        auto r3 = src.readFrame(3);
        REQUIRE(r0.isOk());
        REQUIRE(r1.isOk());
        REQUIRE(r2.isOk());
        REQUIRE(r3.isOk());
        CHECK(*r0.value == img0.samples);
        CHECK(*r1.value == img1.samples);
        CHECK(*r2.value == img1.samples); // Hold repeats preceding frame (slot 1)
        CHECK(*r3.value == img2.samples);
    }

    // Same sequence with GapPolicy::Black -> missing slot 2 is all zeros.
    {
        DngSequenceSpec spec;
        spec.fps = 24.0;
        spec.gaps = GapPolicy::Black;
        spec.slotToFile = {0, 1, -1, 2};

        auto srcRes = Source::openDngSequence(
            std::make_unique<PathFrameProvider>(paths, nums), spec);
        REQUIRE(srcRes.isOk());
        Source& src = **srcRes.value;

        CHECK(src.frameCount() == 4);
        CHECK(src.frameInfo(2).ptsUs == 83333);

        auto r0 = src.readFrame(0);
        auto r2 = src.readFrame(2);
        auto r3 = src.readFrame(3);
        REQUIRE(r0.isOk());
        REQUIRE(r2.isOk());
        REQUIRE(r3.isOk());
        CHECK(*r0.value == img0.samples);
        CHECK(*r2.value == std::vector<uint16_t>(32u * 16u, 0));
        CHECK(*r3.value == img2.samples);
    }
}

TEST_CASE("dng_sequence_tiled_12bit_leading_gap_and_unsupported_rejection") {
    TempDirFiles files;

    // 12-bit packed tiled CFA (40x24 over 16x16 tiles -> crops edge tiles).
    const CfaFixtureImage img = makeCfaFixture(40, 24, 12, /*seed=*/7, CfaPattern::BGGR);
    DngFixtureSpec tiledFx;
    tiledFx.compression = 1;
    tiledFx.tiled = true;
    tiledFx.tileWidth = 16;
    tiledFx.tileHeight = 16;

    // Also test a product DngWriter 16-bit strip frame in the same sequence test.
    const std::string tiledPath = files.addBytes(buildCfaDngFixture(img, tiledFx), "tiled12");

    DngSequenceSpec spec;
    spec.fps = 25.0;
    spec.gaps = GapPolicy::Hold;
    spec.slotToFile = {-1, 0}; // leading gap falls forward to slot 1

    auto srcRes = Source::openDngSequence(
        std::make_unique<PathFrameProvider>(
            std::vector<std::string>{tiledPath}, std::vector<int64_t>{0}),
        spec);
    REQUIRE(srcRes.isOk());
    Source& src = **srcRes.value;

    CHECK(src.frameCount() == 2);
    CHECK(src.frameInfo(0).cfa == CfaPattern::BGGR);
    CHECK(src.frameInfo(0).ptsUs == 0);
    CHECK(src.frameInfo(1).ptsUs == 40000);

    auto r0 = src.readFrame(0);
    auto r1 = src.readFrame(1);
    REQUIRE(r0.isOk());
    REQUIRE(r1.isOk());
    CHECK(*r0.value == img.samples);
    CHECK(*r1.value == img.samples);

    // Product DngWriter 16-bit frame round-trips identically through openDngSequence.
    const CfaFixtureImage img16 = makeCfaFixture(24, 16, 16, /*seed=*/19, CfaPattern::GRBG);
    const std::string prodPath = files.reservePath("prod16");
    REQUIRE(writeCfaFixtureViaDngWriter(prodPath, img16, 128, 65535).isOk());
    DngSequenceSpec defaultSpec;
    defaultSpec.fps = 30.0; // empty slotToFile -> 1:1 identity
    auto prodRes = Source::openDngSequence(
        std::make_unique<PathFrameProvider>(
            std::vector<std::string>{prodPath}, std::vector<int64_t>{0}),
        defaultSpec);
    REQUIRE(prodRes.isOk());
    CHECK((*prodRes.value)->frameCount() == 1);
    CHECK((*prodRes.value)->rawMeta().black[0] == 128);
    CHECK((*prodRes.value)->frameInfo(0).cfa == CfaPattern::GRBG);
    auto prodFrame = (*prodRes.value)->readFrame(0);
    REQUIRE(prodFrame.isOk());
    CHECK(*prodFrame.value == img16.samples);

    // LJ92 (Compression 7) decodes through the default DngReader (WP 7.2).
    DngFixtureSpec ljFx;
    ljFx.compression = 7;
    ljFx.tiled = true;
    ljFx.tileWidth = 16;
    ljFx.tileHeight = 16;
    const std::string ljPath = files.addBytes(buildCfaDngFixture(img, ljFx), "lj92");
    auto ljRes = Source::openDngSequence(
        std::make_unique<PathFrameProvider>(
            std::vector<std::string>{ljPath}, std::vector<int64_t>{0}),
        defaultSpec);
    REQUIRE(ljRes.isOk());
    auto ljFrame = (*ljRes.value)->readFrame(0);
    REQUIRE(ljFrame.isOk());
    CHECK(*ljFrame.value == img.samples);

    // Unsupported compression (lossy JPEG, 34892) returns Unsupported cleanly.
    DngFixtureSpec lossyFx;
    lossyFx.compression = 34892;
    const std::string lossyPath = files.addBytes(buildCfaDngFixture(img, lossyFx), "lossy");
    auto badRes = Source::openDngSequence(
        std::make_unique<PathFrameProvider>(
            std::vector<std::string>{lossyPath}, std::vector<int64_t>{0}),
        defaultSpec);
    CHECK_FALSE(badRes.isOk());
    CHECK(badRes.code == ErrorCode::Unsupported);
}

// WP 7.4 acceptance: the read-ahead ring stays inside its byte budget, slides
// with playback, flips for reverse playback and is cleared on a seek.
TEST_CASE("DngPrefetcher ring budget, slide, reverse and seek with a fake reader") {
    constexpr size_t kFileBytes = 1000;
    std::atomic<int> reads{0};
    DngPrefetcher::ReadFn fake = [&](size_t f) {
        ++reads;
        return Result<DngPrefetcher::Bytes>::ok(std::make_shared<const std::vector<uint8_t>>(
            kFileBytes, static_cast<uint8_t>(f & 0xff)));
    };
    std::vector<int32_t> slots(100);
    for (size_t i = 0; i < slots.size(); ++i) slots[i] = static_cast<int32_t>(i);
    DngPrefetcher ring(fake, slots, 4500, 2); // room for 4 files

    ring.notePosition(0);
    ring.waitIdle();
    CHECK(ring.ringBytes() <= 4500);
    CHECK(ring.cachedFiles() == std::vector<size_t>{0, 1, 2, 3});

    const int readsBefore = reads.load();
    auto first = ring.fetch(0);
    REQUIRE(first.isOk());
    REQUIRE(*first.value);
    CHECK((**first.value)[0] == 0);
    CHECK(reads.load() == readsBefore); // served from the ring

    ring.notePosition(1); // playback: the window slides
    ring.waitIdle();
    CHECK(ring.cachedFiles() == std::vector<size_t>{1, 2, 3, 4});

    ring.notePosition(60); // seek: old window cleared
    ring.waitIdle();
    CHECK(ring.ringBytes() <= 4500);
    CHECK(ring.cachedFiles() == std::vector<size_t>{60, 61, 62, 63});

    ring.notePosition(59); // one step back: reverse playback
    ring.waitIdle();
    CHECK(ring.direction() == -1);
    CHECK(ring.cachedFiles() == std::vector<size_t>{56, 57, 58, 59});

    DngIoStats st;
    ring.addCounters(st);
    CHECK(st.hits == 1);
    CHECK(st.misses == 0);
    CHECK(st.wasted > 0);
}
