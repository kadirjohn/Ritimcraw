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

// WP 5.2 — per-frame title composition on sprite-sized buffers.
TEST_CASE("composeGlyphs alpha 0 and boxBlur3 radius 0 leave the buffer bit-identical; alpha 1 copies the tiles") {
    const int w = 8, h = 6;
    std::vector<uint8_t> sprite(static_cast<size_t>(w) * h * 4);
    for (size_t i = 0; i < sprite.size(); i += 4) {
        const uint8_t a = static_cast<uint8_t>(40 + (i * 7) % 200);
        sprite[i] = sprite[i + 1] = sprite[i + 2] = static_cast<uint8_t>(a / 2);
        sprite[i + 3] = a;
    }
    const SpriteView s{sprite.data(), w, h, w * 4};
    const int rects[8] = {0, 0, 4, 6, 4, 0, 8, 6}; // two tiles covering the sprite
    std::vector<uint8_t> out(sprite.size(), 17);
    const std::vector<uint8_t> before = out;

    const float zero[2] = {0.0f, 0.0f};
    const float dy[2] = {1.5f, -0.25f};
    composeGlyphs(s, rects, 2, zero, dy, -1, out.data());
    CHECK(out == before);

    const float one[2] = {1.0f, 1.0f};
    composeGlyphs(s, rects, 2, one, dy, 0, out.data()); // reveal 0: nothing drawn
    CHECK(out == before);

    boxBlur3(out.data(), w, h, 0.0f);
    boxBlur3(out.data(), w, h, 0.4f); // rounds to r = 0
    CHECK(out == before);

    std::vector<uint8_t> cleared(sprite.size(), 0);
    composeGlyphs(s, rects, 2, one, nullptr, -1, cleared.data());
    CHECK(cleared == sprite);

    // A blur keeps an opaque flat interior flat and stays premultiplied.
    std::vector<uint8_t> flat(static_cast<size_t>(32) * 32 * 4, 0);
    for (int y = 8; y < 24; ++y)
        for (int x = 8; x < 24; ++x)
            for (int c = 0; c < 4; ++c) flat[(static_cast<size_t>(y) * 32 + x) * 4 + c] = 255;
    boxBlur3(flat.data(), 32, 32, 1.0f);
    CHECK(flat[(static_cast<size_t>(16) * 32 + 16) * 4 + 3] == 255);
    for (size_t i = 0; i < flat.size(); i += 4) CHECK(flat[i] <= flat[i + 3]);
}
