// WP 1.5 — graphics over the delivery frame (rawedit/GraphicsOver.h).
// The plan's two acceptance checks: an opaque white sprite on a PQ frame
// lands on graphics white (10-bit narrow ~573), and alpha 0 leaves the
// background bit-identical. Synthetic only.

#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include <doctest.h>

#include <cmath>
#include <cstdint>
#include <vector>

#include <rawedit/GraphicsOver.h>

using namespace rawedit;

namespace {

std::vector<uint16_t> grayFrame16(int w, int h, uint16_t code) {
    return std::vector<uint16_t>(static_cast<size_t>(w) * h * 3, code);
}

} // namespace

TEST_CASE("opaque white sprite on a PQ frame lands on graphics white (10-bit narrow ~573)") {
    const int w = 16, h = 8;
    auto frame = grayFrame16(w, h, 12000);
    std::vector<uint8_t> sprite(4 * 4 * 4, 255); // 4x4 opaque white
    const SpriteView s{sprite.data(), 4, 4, 16};
    const SpritePlacement p{5.0f, 2.0f, 1.0f, 1.0f};
    graphicsOver16(frame.data(), w, h, DeliveryTransfer::Pq, kGraphicsRec709To2020, GraphicsWhite{}, s, p);

    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            const bool inside = x >= 5 && x < 9 && y >= 2 && y < 6;
            for (int c = 0; c < 3; ++c) {
                const uint16_t code = frame[(static_cast<size_t>(y) * w + x) * 3 + c];
                if (!inside) {
                    CHECK(code == 12000);
                    continue;
                }
                const double signal = code / 65535.0;
                const long narrow10 = std::lround(64.0 + 876.0 * signal);
                CHECK(narrow10 >= 572);
                CHECK(narrow10 <= 574);
            }
        }
    }
}

TEST_CASE("alpha 0 leaves the background bit-identical (16-bit HLG, scaled; 8-bit SDR)") {
    const int w = 12, h = 10;
    std::vector<uint16_t> frame16(static_cast<size_t>(w) * h * 3);
    std::vector<uint8_t> frame8(frame16.size());
    for (size_t i = 0; i < frame16.size(); ++i) {
        frame16[i] = static_cast<uint16_t>((i * 2654435761u) & 0xFFFF);
        frame8[i] = static_cast<uint8_t>((i * 40503u) & 0xFF);
    }
    const auto before16 = frame16;
    const auto before8 = frame8;

    // Fully transparent sprite (premultiplied: all zero) at a fractional, scaled placement.
    std::vector<uint8_t> clear(6 * 5 * 4, 0);
    const SpriteView sc{clear.data(), 6, 5, 24};
    const SpritePlacement scaled{2.3f, 1.7f, 1.5f, 1.0f};
    graphicsOver16(frame16.data(), w, h, DeliveryTransfer::Hlg, kGraphicsRec709To2020, GraphicsWhite{}, sc, scaled);
    graphicsOver8(frame8.data(), w, h, sc, scaled);
    CHECK(frame16 == before16);
    CHECK(frame8 == before8);

    // An opaque sprite at placement alpha 0.
    std::vector<uint8_t> white(6 * 5 * 4, 255);
    const SpriteView sw{white.data(), 6, 5, 24};
    const SpritePlacement hidden{2.0f, 2.0f, 1.0f, 0.0f};
    graphicsOver16(frame16.data(), w, h, DeliveryTransfer::Pq, kGraphicsRec709To2020, GraphicsWhite{}, sw, hidden);
    graphicsOver8(frame8.data(), w, h, sw, hidden);
    CHECK(frame16 == before16);
    CHECK(frame8 == before8);
}
