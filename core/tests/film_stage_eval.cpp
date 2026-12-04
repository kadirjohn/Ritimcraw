// WP 6.3 gate helper (tools/film-ref/gate.sh): runs the C++ film stage —
// the twin of the GLES FILM_STAGE shader's math — over a patch image so
// compare.py can hold it to the `gpu` tier against the LOCAL reference
// goldens (D13: the tables and goldens never leave ~/.ritimcraw-dev).
//
//   film_stage_eval TABLE.f16 SIZE IN.f32 OUT.f32
//
// TABLE.f16: raw float16le table (log2 values, rgb_r_fastest); IN/OUT: raw
// float32le DWG linear rows. Strength 1, exposure 0 (the table tier's setup).
//
//   film_stage_eval --bench W H   (WP 6.4: one frame's film stage time with
//   and without the spatial passes, synthetic 49^3 table; not run by the gate)
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdint>
#include <cstdlib>
#include <fstream>
#include <iterator>
#include <string>
#include <vector>

#include <rawedit/Develop.h>
#include <rawedit/FilmStage.h>

static int bench(int w, int h) {
    const int n = 49;
    std::vector<uint16_t> half(static_cast<size_t>(n) * n * n * 3, 0x3c00); // log2 value 1.0 (synthetic)
    rawedit::FilmLut lut;
    if (!rawedit::filmLutFromHalf(half.data(), half.size(), n, true, &lut)) return 2;
    rawedit::ImageF base;
    base.w = static_cast<uint32_t>(w);
    base.h = static_cast<uint32_t>(h);
    base.rgb.resize(static_cast<size_t>(w) * h * 3);
    for (size_t i = 0; i < base.rgb.size(); ++i) base.rgb[i] = 0.02f + 2.0f * static_cast<float>((i * 2654435761u) % 1000) / 1000.0f;
    auto run = [&](const char* name, const rawedit::FilmSpatial& s) {
        double best = 1e9;
        for (int rep = 0; rep < 3; ++rep) {
            rawedit::ImageF img = base;
            const auto t0 = std::chrono::steady_clock::now();
            rawedit::applyFilmStage(img, rawedit::FilmParams(&lut, 0.0f, 1.0f, s));
            const double ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
            if (ms < best) best = ms;
        }
        std::printf("%-22s %8.1f ms\n", name, best);
    };
    rawedit::FilmSpatial none, grain, optics, all;
    grain.grain.amount = 0.5f;
    optics.halation.amount = 0.5f;
    optics.diffusion.amount = 0.3f;
    all = optics;
    all.grain = grain.grain;
    std::printf("film stage %dx%d (best of 3)\n", w, h);
    run("6.3 (no spatial)", none);
    run("+ grain", grain);
    run("+ halation+diffusion", optics);
    run("+ all three", all);
    return 0;
}

int main(int argc, char** argv) {
    if (argc == 4 && std::string(argv[1]) == "--bench") return bench(std::atoi(argv[2]), std::atoi(argv[3]));
    if (argc != 5) {
        std::fprintf(stderr, "usage: film_stage_eval TABLE.f16 SIZE IN.f32 OUT.f32\n");
        return 2;
    }
    const int size = std::atoi(argv[2]);
    std::ifstream tf(argv[1], std::ios::binary);
    std::vector<char> tb((std::istreambuf_iterator<char>(tf)), std::istreambuf_iterator<char>());
    std::vector<uint16_t> half(tb.size() / 2);
    for (size_t i = 0; i < half.size(); ++i)
        half[i] = static_cast<uint16_t>(static_cast<uint8_t>(tb[2 * i]) |
                                        (static_cast<uint8_t>(tb[2 * i + 1]) << 8));
    rawedit::FilmLut lut;
    if (!rawedit::filmLutFromHalf(half.data(), half.size(), size, true, &lut)) {
        std::fprintf(stderr, "film_stage_eval: bad table (%zu halves for size %d)\n", half.size(), size);
        return 2;
    }
    std::ifstream in(argv[3], std::ios::binary);
    std::vector<float> rows;
    float v;
    while (in.read(reinterpret_cast<char*>(&v), sizeof v)) rows.push_back(v);
    if (rows.empty() || rows.size() % 3 != 0) {
        std::fprintf(stderr, "film_stage_eval: bad input (%zu floats)\n", rows.size());
        return 2;
    }
    const rawedit::FilmParams p{&lut, 0.0f, 1.0f};
    std::vector<float> out(rows.size());
    for (size_t i = 0; i < rows.size(); i += 3) rawedit::filmPixelDwg(p, &rows[i], &out[i]);
    std::ofstream o(argv[4], std::ios::binary);
    o.write(reinterpret_cast<const char*>(out.data()), static_cast<std::streamsize>(out.size() * sizeof(float)));
    return o ? 0 : 1;
}
