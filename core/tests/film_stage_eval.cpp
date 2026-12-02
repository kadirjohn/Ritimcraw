// WP 6.3 gate helper (tools/film-ref/gate.sh): runs the C++ film stage —
// the twin of the GLES FILM_STAGE shader's math — over a patch image so
// compare.py can hold it to the `gpu` tier against the LOCAL reference
// goldens (D13: the tables and goldens never leave ~/.ritimcraw-dev).
//
//   film_stage_eval TABLE.f16 SIZE IN.f32 OUT.f32
//
// TABLE.f16: raw float16le table (log2 values, rgb_r_fastest); IN/OUT: raw
// float32le DWG linear rows. Strength 1, exposure 0 (the table tier's setup).
#include <cstdio>
#include <cstdint>
#include <cstdlib>
#include <fstream>
#include <iterator>
#include <vector>

#include <rawedit/FilmStage.h>

int main(int argc, char** argv) {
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
