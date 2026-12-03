// WP 11.1 — ML denoise tiling (rawedit/MlTiling.h). The plan's two
// acceptance checks, without a runtime: the tile blend weights sum to 1 at
// every pixel, and an identity "model" at strength 1 returns the input.

#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include <doctest.h>

#include <cmath>
#include <cstring>
#include <vector>

#include <rawedit/MlTiling.h>

using namespace rawedit;

TEST_CASE("tile blend weights sum to 1 at every pixel") {
    // Sizes below, at, just above and well above the tile, including one
    // where three tiles would overlap with naive end alignment (481).
    for (int n : {1, 100, 256, 257, 300, 481, 1000, 4032}) {
        const auto origins = mlTileOrigins(n, 256, 32);
        REQUIRE(!origins.empty());
        CHECK(origins.front() == 0);
        CHECK(origins.back() + 256 >= n);
        const auto w = mlTileWeights(origins, n, 256, 32);
        std::vector<double> sum(static_cast<size_t>(n), 0.0);
        for (size_t i = 0; i < origins.size(); ++i) {
            if (i > 0) CHECK(origins[i - 1] + 256 - origins[i] >= 32);   // overlap kept
            for (int p = 0; p < 256 && origins[i] + p < n; ++p) sum[origins[i] + p] += w[i][p];
        }
        // 2-D weight = wx * wy, so the 2-D sum is the product of the 1-D sums.
        for (int x = 0; x < n; ++x) CHECK(sum[x] * sum[x] == doctest::Approx(1.0).epsilon(1e-5));
    }
}

TEST_CASE("identity model at strength 1 returns the input") {
    const int w = 300, h = 270;   // 2 x 2 tiles with overlap, plus edge padding
    std::vector<float> in(static_cast<size_t>(w) * h * 3), out(in.size(), -7.0f);
    for (size_t k = 0; k < in.size(); ++k) {
        // Shadows, mid-tones, the hand-back band, HDR highlights and negatives.
        in[k] = -0.05f + 1.6f * static_cast<float>((k * 2654435761u) % 10007u) / 10007.0f;
    }
    const MlTileModelFn identity = [](const float* a, float* b, int tw, int th) {
        std::memcpy(b, a, static_cast<size_t>(tw) * th * 3 * sizeof(float));
        return true;
    };
    int calls = 0;
    const auto r = mlDenoiseTiled(in.data(), w, h, 1.0f, MlTileSpec{}, identity, out.data(),
                                  [&](float) { ++calls; return true; });
    REQUIRE(r.isOk());
    CHECK(calls == 4);
    CHECK(std::memcmp(in.data(), out.data(), in.size() * sizeof(float)) == 0);
}
