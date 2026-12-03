// test_stack — WP 10.2 RAW stacking core on synthetic in-memory sources:
// (1) eight copies of one frame stack to the input bit for bit;
// (2) a noisy sequence with known integer shifts aligns to those shifts,
//     rejects an exposure-mismatched frame, and the merged noise variance
//     drops to about 1/N.

#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include "doctest.h"

#include <rawedit/SourceBackend.h>
#include <rawedit/Stack.h>

#include <cmath>
#include <cstdio>
#include <memory>
#include <vector>

using namespace rawedit;

namespace {

struct Lcg {
    uint32_t s;
    explicit Lcg(uint32_t seed) : s(seed ? seed : 1u) {}
    float u() {
        s = 1664525u * s + 1013904223u;
        return static_cast<float>(s >> 8) / 16777216.0f;
    }
    float gauss(float sigma) { // var = sigma^2
        return (u() + u() + u() + u() - 2.0f) * sigma * 1.7320508f;
    }
};

constexpr uint16_t kBlack = 64, kWhite = 1023;
constexpr float kRange = static_cast<float>(kWhite - kBlack);

class MemBackend final : public SourceBackend {
public:
    std::vector<std::vector<uint16_t>> frames;
    std::vector<int64_t> exposureNs;
    uint32_t w = 0, h = 0;
    RawMeta meta;
    ContainerIdentity id;
    NoiseProfile np;

    int reopenIndependentFd() const override { return -1; }
    size_t frameCount() const override { return frames.size(); }
    FrameInfo frameInfo(size_t i) const override {
        FrameInfo f;
        f.width = w;
        f.height = h;
        f.cfa = CfaPattern::RGGB;
        f.ptsUs = static_cast<int64_t>(i) * 33333;
        f.exposureNs = exposureNs[i];
        f.iso = 100;
        return f;
    }
    int sensorOrientationDeg() const override { return 0; }
    std::string orientationWarning() const override { return {}; }
    Result<std::vector<uint16_t>> readFrame(size_t i) override {
        return Result<std::vector<uint16_t>>::ok(frames[i]);
    }
    Result<AudioInfo> audioInfo() const override { return Result<AudioInfo>::ok(AudioInfo{}); }
    Result<std::vector<int16_t>> readAudio() override {
        return Result<std::vector<int16_t>>::ok({});
    }
    const RawMeta& rawMeta() const override { return meta; }
    const ContainerIdentity& containerIdentity() const override { return id; }
    NoiseProfile noiseProfile(size_t) const override { return np; }
};

std::unique_ptr<MemBackend> makeBackend(uint32_t w, uint32_t h, float sigma) {
    auto b = std::make_unique<MemBackend>();
    b->w = w;
    b->h = h;
    for (int s = 0; s < 4; ++s)
        b->meta.black[s] = kBlack;
    b->meta.white = kWhite;
    b->np.valid = true;
    for (int s = 0; s < 4; ++s) {
        b->np.s[s] = 0.0f;
        b->np.o[s] = sigma * sigma;
    }
    return b;
}

// Clean scene on a plane grid (per 2x2 cell slot an offset so the four
// planes differ): smoothed white noise, every tile unique.
std::vector<float> makeScene(uint32_t pw, uint32_t ph, uint32_t seed) {
    Lcg g(seed);
    std::vector<float> raw(static_cast<size_t>(pw) * ph);
    for (float& v : raw)
        v = g.u();
    std::vector<float> out(raw.size());
    for (uint32_t y = 0; y < ph; ++y)
        for (uint32_t x = 0; x < pw; ++x) {
            float s = 0.0f;
            for (int dy = -1; dy <= 1; ++dy)
                for (int dx = -1; dx <= 1; ++dx) {
                    const int sx = std::min(std::max(static_cast<int>(x) + dx, 0), static_cast<int>(pw) - 1);
                    const int sy = std::min(std::max(static_cast<int>(y) + dy, 0), static_cast<int>(ph) - 1);
                    s += raw[static_cast<size_t>(sy) * pw + sx];
                }
            out[static_cast<size_t>(y) * pw + x] = 0.1f + 0.4f * (s / 9.0f);
        }
    return out;
}

const float kSlotGain[4] = {0.8f, 1.0f, 0.95f, 0.6f};

// CFA frame whose plane pixel (px, py) shows scene(px + ox, py + oy).
std::vector<uint16_t> renderFrame(const std::vector<float>& scene, uint32_t scenePw,
                                  uint32_t w, uint32_t h, int ox, int oy, float sigma,
                                  Lcg* noise, std::vector<float>* cleanNorm) {
    std::vector<uint16_t> cfa(static_cast<size_t>(w) * h);
    if (cleanNorm)
        cleanNorm->assign(cfa.size(), 0.0f);
    for (uint32_t y = 0; y < h; ++y)
        for (uint32_t x = 0; x < w; ++x) {
            const int s = static_cast<int>(((y & 1u) << 1) | (x & 1u));
            const size_t si = static_cast<size_t>(static_cast<int>(y / 2) + oy) * scenePw
                + static_cast<size_t>(static_cast<int>(x / 2) + ox);
            const float clean = scene[si] * kSlotGain[s];
            const float v = clean + (noise ? noise->gauss(sigma) : 0.0f);
            const float raw = std::round(static_cast<float>(kBlack) + v * kRange);
            cfa[static_cast<size_t>(y) * w + x] =
                static_cast<uint16_t>(std::min(std::max(raw, 0.0f), 65535.0f));
            if (cleanNorm)
                (*cleanNorm)[static_cast<size_t>(y) * w + x] = clean;
        }
    return cfa;
}

} // namespace

TEST_CASE("stack_of_identical_copies_equals_input") {
    constexpr uint32_t w = 256, h = 192;
    auto b = makeBackend(w, h, 0.01f);
    const std::vector<float> scene = makeScene(w / 2, h / 2, 7);
    Lcg noise(11);
    const std::vector<uint16_t> frame =
        renderFrame(scene, w / 2, w, h, 0, 0, 0.01f, &noise, nullptr);
    for (int i = 0; i < 8; ++i) {
        b->frames.push_back(frame);
        b->exposureNs.push_back(10000000);
    }
    std::unique_ptr<Source> src = Source::fromBackend(std::move(b));

    StackParams p;
    p.frameCount = 8;
    p.refIndex = 3;
    CancelToken cancel;
    float lastProgress = -1.0f;
    auto r = stackCfa(*src, p, [&](float f) { lastProgress = f; }, cancel);
    REQUIRE(r.isOk());
    CHECK(r->stats.used == 8);
    CHECK(r->stats.rejected == 0);
    CHECK(r->stats.meanEffectiveFrames == doctest::Approx(8.0f));
    CHECK(lastProgress == 1.0f);
    CHECK(r->meta.white == 65535);
    CHECK(r->meta.black[0] == 0);
    CHECK(r->noise.o[0] == doctest::Approx(0.01f * 0.01f / 8.0f));

    // "Output = input": the single frame in the output encoding.
    REQUIRE(r->cfa.size() == frame.size());
    size_t mismatches = 0;
    for (size_t i = 0; i < frame.size(); ++i) {
        float v = (static_cast<float>(frame[i]) - kBlack) * (1.0f / kRange);
        v = std::min(std::max(v, 0.0f), 1.0f);
        const uint16_t expect = static_cast<uint16_t>(std::lround(v * 65535.0f));
        if (r->cfa[i] != expect)
            ++mismatches;
    }
    CHECK(mismatches == 0);

    // A stack of one is the same bytes.
    p.frameCount = 1;
    auto one = stackCfa(*src, p, {}, cancel);
    REQUIRE(one.isOk());
    CHECK(one->cfa == r->cfa);

    cancel.cancel();
    auto c = stackCfa(*src, p, {}, cancel);
    CHECK(!c.isOk());
    CHECK(c.code == ErrorCode::Cancelled);
}

TEST_CASE("stack_aligns_known_shifts_and_reduces_noise") {
    constexpr uint32_t w = 512, h = 384, pw = w / 2, ph = h / 2;
    constexpr int kMargin = 16;
    constexpr float kSigma = 0.01f;
    const uint32_t scenePw = pw + 2 * kMargin, scenePh = ph + 2 * kMargin;
    const std::vector<float> scene = makeScene(scenePw, scenePh, 99);
    // Plane-pixel offsets per frame; frame 3 is the reference (0, 0).
    const int offX[9] = {3, -5, 7, 0, -2, 10, 1, -8, 4};
    const int offY[9] = {-2, 1, 4, 0, -6, -3, 1, 5, 2};

    auto b = makeBackend(w, h, kSigma);
    std::vector<float> cleanRef;
    Lcg noise(1234);
    for (int i = 0; i < 9; ++i) {
        b->frames.push_back(renderFrame(scene, scenePw, w, h, kMargin + offX[i],
                                        kMargin + offY[i], kSigma, &noise,
                                        i == 3 ? &cleanRef : nullptr));
        // Frame 6 is two stops brighter by metadata: rejected.
        b->exposureNs.push_back(i == 6 ? 40000000 : 10000000);
    }
    (void)scenePh;

    // Alignment vectors on the green proxy: x_i(p + f) = ref(p), so the
    // expected field is the negated frame offset.
    {
        auto proxy = [&](const std::vector<uint16_t>& cfa) {
            std::vector<float> g(static_cast<size_t>(pw) * ph);
            for (uint32_t y = 0; y < ph; ++y)
                for (uint32_t x = 0; x < pw; ++x) {
                    const float a = (cfa[(2 * y) * w + 2 * x + 1] - kBlack) / kRange;
                    const float c = (cfa[(2 * y + 1) * w + 2 * x] - kBlack) / kRange;
                    g[static_cast<size_t>(y) * pw + x] = 0.5f * (a + c);
                }
            return g;
        };
        const std::vector<float> refG = proxy(b->frames[3]);
        StackParams p;
        for (int i : {0, 2, 5, 7}) {
            const std::vector<float> fG = proxy(b->frames[static_cast<size_t>(i)]);
            const StackFlow f = stackAlignProxy(refG.data(), fG.data(), pw, ph, p, 0.0f,
                                                0.5f * kSigma * kSigma);
            REQUIRE(f.tilesX == pw / 16);
            REQUIRE(f.tilesY == ph / 16);
            size_t good = 0, consistent = 0, n = 0;
            for (uint32_t ty = 1; ty + 1 < f.tilesY; ++ty)
                for (uint32_t tx = 1; tx + 1 < f.tilesX; ++tx) {
                    const size_t ti = static_cast<size_t>(ty) * f.tilesX + tx;
                    ++n;
                    if (std::fabs(f.dx[ti] + static_cast<float>(offX[i])) < 0.25f
                        && std::fabs(f.dy[ti] + static_cast<float>(offY[i])) < 0.25f)
                        ++good;
                    consistent += f.consistent[ti];
                }
            INFO("frame " << i << " good " << good << "/" << n << " consistent " << consistent);
            CHECK(good == n);
            CHECK(consistent >= n * 95 / 100);
        }
    }

    std::unique_ptr<Source> src = Source::fromBackend(std::move(b));
    StackParams p;
    p.frameCount = 9;
    p.refIndex = 3;
    CancelToken cancel;
    auto r = stackCfa(*src, p, {}, cancel);
    REQUIRE(r.isOk());
    CHECK(r->stats.used == 8);
    CHECK(r->stats.rejected == 1);
    REQUIRE(r->stats.rejectedFrames.size() == 1);
    CHECK(r->stats.rejectedFrames[0] == 6);

    // Residual vs the clean reference in the interior (away from the
    // borders where shifted samples leave the frame).
    double sumIn = 0.0, sumOut = 0.0;
    size_t n = 0;
    auto refRead = src->readFrame(3);
    REQUIRE(refRead.isOk());
    const std::vector<uint16_t>& refRaw = *refRead;
    for (uint32_t y = 2 * kMargin; y < h - 2 * kMargin; ++y)
        for (uint32_t x = 2 * kMargin; x < w - 2 * kMargin; ++x) {
            const size_t i = static_cast<size_t>(y) * w + x;
            const double c = cleanRef[i];
            const double in = (static_cast<double>(refRaw[i]) - kBlack) / kRange;
            const double out = static_cast<double>(r->cfa[i]) / 65535.0;
            sumIn += (in - c) * (in - c);
            sumOut += (out - c) * (out - c);
            ++n;
        }
    const double varIn = sumIn / static_cast<double>(n);
    const double varOut = sumOut / static_cast<double>(n);
    const double ratio = varOut / varIn;
    const double nUsed = static_cast<double>(r->stats.used);
    std::printf("stack: used %d, N_eff %.2f, var ratio %.4f (1/N = %.4f), align %.1f ms, merge %.1f ms\n",
                r->stats.used, r->stats.meanEffectiveFrames, ratio, 1.0 / nUsed,
                r->stats.alignMs, r->stats.mergeMs);
    CHECK(ratio < 1.6 / nUsed);
    CHECK(ratio > 0.6 / nUsed);
}
