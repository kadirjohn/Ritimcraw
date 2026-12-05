// hl_dump_check — host side of the on-device Highlights CPU-vs-GPU check (round 3, 2026-11-30).
//
// On a debug build, `adb shell setprop debug.ritim.hldump 1` makes the next Highlights frame dump (app cache,
// <cache>/hldump/):
//   params.txt, in.f32, out.f32  — GpuDevelopPipeline: the POST pass's input and output (RGB float, image order)
//                                  and every grade value POST used, at the resolution the GPU really ran;
//   cpu.txt, cpu.f32             — the CPU preview door: its developed linear frame (developThumbnail output).
// Usage: hl_dump_check <dir with the pulled files>
//  1. POST parity ON THE DEVICE GPU: runs rawedit stages (8b) 9-20 on in.f32 with the dumped grade and compares with
//     out.f32 (max 8-bit Rec.709 LSB, count). <= 1 LSB means stage 15 on the phone's GPU equals the CPU reference.
//  2. If cpu.f32 is there: the CPU preview frame vs the GPU frame (sizes, and when equal the per-pixel difference)
//     -> tells whether the two backends differ BEFORE stage 15 (input / tier / Recovery implementation).
//  Writes gpu_out.ppm, cpu_ref.ppm (stage-9-20 CPU on the GPU input), cpu_preview.ppm and diff.ppm (|gpu-cpu| x8).
//
// adb (debug APK, package com.kadirjohn.ritimcraw.debug):
//   adb shell setprop debug.ritim.hldump 1
//   (show the frame: GPU preview, then switch Render backend to CPU and show it again; one dump per backend)
//   adb logcat -d -s ritim-hl                                   # the tier each backend developed at
//   adb exec-out run-as com.kadirjohn.ritimcraw.debug tar cf - cache/hldump > hldump.tar && tar xf hldump.tar
//   adb shell setprop debug.ritim.hldump 0
//   build/desktop/hl_dump_check cache/hldump
#include <rawedit/Develop.h>

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <map>
#include <sstream>
#include <string>
#include <vector>

using namespace rawedit;

namespace {

std::map<std::string, double> readParams(const std::string& path) {
    std::map<std::string, double> m;
    std::ifstream f(path);
    std::string k;
    double v;
    while (f >> k >> v) m[k] = v;
    return m;
}

bool readF32(const std::string& path, size_t n, std::vector<float>& out) {
    out.assign(n, 0.0f);
    FILE* f = std::fopen(path.c_str(), "rb");
    if (!f) return false;
    const size_t got = std::fread(out.data(), sizeof(float), n, f);
    std::fclose(f);
    return got == n;
}

uint8_t toByte(float lin) {
    lin = std::min(std::max(lin, 0.0f), 1.0f);
    const float e = lin < 0.018f ? 4.5f * lin : 1.099f * std::pow(lin, 0.45f) - 0.099f;
    return static_cast<uint8_t>(e * 255.0f + 0.5f);
}

void savePpm(const std::string& path, const float* rgb, uint32_t w, uint32_t h, float scale = 1.0f, bool linearCodes = false) {
    FILE* f = std::fopen(path.c_str(), "wb");
    if (!f) return;
    std::fprintf(f, "P6\n%u %u\n255\n", w, h);
    for (size_t i = 0; i < size_t(w) * h * 3; ++i) {
        const float v = rgb[i] * scale;
        std::fputc(linearCodes ? int(std::min(std::max(v, 0.0f), 255.0f)) : toByte(v), f);
    }
    std::fclose(f);
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 2) { std::fprintf(stderr, "usage: hl_dump_check <hldump dir>\n"); return 2; }
    const std::string dir = argv[1];
    auto p = readParams(dir + "/params.txt");
    if (p.empty()) { std::fprintf(stderr, "no params.txt in %s\n", dir.c_str()); return 2; }
    const uint32_t w = uint32_t(p["w"]), h = uint32_t(p["h"]);
    const size_t n = size_t(w) * h * 3;
    std::vector<float> in, out;
    if (!readF32(dir + "/in.f32", n, in) || !readF32(dir + "/out.f32", n, out)) {
        std::fprintf(stderr, "in.f32 / out.f32 missing or short (expected %ux%u RGB float)\n", w, h);
        return 2;
    }
    Grade g;
    g.exposureEv = float(p["exposureEv"]); g.highlights = float(p["highlights"]); g.highlightKneeRef = float(p["highlightKneeRef"]);
    g.blackPoint = float(p["blackPoint"]); g.whitePoint = float(p["whitePoint"]); g.shadows = float(p["shadows"]);
    g.midtones = float(p["midtones"]); g.contrast = float(p["contrast"]); g.asShot = p["asShot"] != 0.0;
    g.tempK = float(p["tempK"]); g.tint = float(p["tint"]);
    g.wheelShadowX = float(p["wheelShadowX"]); g.wheelShadowY = float(p["wheelShadowY"]);
    g.wheelMidX = float(p["wheelMidX"]); g.wheelMidY = float(p["wheelMidY"]);
    g.wheelHighX = float(p["wheelHighX"]); g.wheelHighY = float(p["wheelHighY"]);
    g.splitShadowHue = float(p["splitShadowHue"]); g.splitHighlightHue = float(p["splitHighlightHue"]);
    g.splitBalance = float(p["splitBalance"]); g.saturation = float(p["saturation"]);
    g.glitterSuppress = p["glitterSuppress"] != 0.0;
    const HighlightsGeometry geo = highlightsGeometry(w, h);
    std::printf("GPU frame %ux%u (block %d, grid %ux%u, radius %d; device said block %g grid %gx%g) highlights %g ev %g recovery %g\n",
                w, h, geo.block, geo.lw, geo.lh, geo.radius, p["block"], p["lw"], p["lh"], double(g.highlights),
                double(g.exposureEv), p["highlightRecovery"]);

    ImageF img;
    img.w = w; img.h = h; img.rgb = in;
    ImageF pre;
    if (g.glitterSuppress) { pre = img; suppressGlitter(img); }
    applyToneColorStagesCpu(img, g, g.glitterSuppress ? &pre : nullptr);
    int maxLsb = 0; long diff = 0, over1 = 0;
    for (size_t i = 0; i < n; ++i) {
        const int d = std::abs(int(toByte(img.rgb[i])) - int(toByte(out[i])));
        if (d > 0) ++diff;
        if (d > 1) ++over1;
        maxLsb = std::max(maxLsb, d);
    }
    std::printf("1. device GPU POST vs CPU stages 9-20 on the same input: max %d LSB, %ld codes differ, %ld by > 1 LSB -> %s\n",
                maxLsb, diff, over1, maxLsb <= 1 ? "PARITY" : "MISMATCH (stage 9-20 on the device GPU differs)");
    savePpm(dir + "/gpu_out.ppm", out.data(), w, h);
    savePpm(dir + "/cpu_ref.ppm", img.rgb.data(), w, h);

    auto c = readParams(dir + "/cpu.txt");
    if (!c.empty()) {
        const uint32_t cw = uint32_t(c["w"]), ch = uint32_t(c["h"]);
        std::vector<float> cpu;
        if (readF32(dir + "/cpu.f32", size_t(cw) * ch * 3, cpu)) {
            savePpm(dir + "/cpu_preview.ppm", cpu.data(), cw, ch);
            std::printf("2. CPU preview frame %ux%u (stride %g, maxDim %g) vs GPU frame %ux%u\n", cw, ch, c["stride"], c["maxDim"], w, h);
            if (cw == w && ch == h) {
                std::vector<float> dimg(n);
                int mx = 0; long d1 = 0;
                for (size_t i = 0; i < n; ++i) {
                    const int d = std::abs(int(toByte(cpu[i])) - int(toByte(out[i])));
                    mx = std::max(mx, d);
                    if (d > 1) ++d1;
                    dimg[i] = float(d * 8);
                }
                savePpm(dir + "/diff.ppm", dimg.data(), w, h, 1.0f, true);
                std::printf("   same size: max %d LSB, %ld codes > 1 LSB (diff.ppm = |cpu - gpu| x8). Large values with a\n"
                            "   PARITY verdict in 1. mean the backends differ BEFORE stage 15 (Recovery / PRE / tier).\n", mx, d1);
            } else {
                std::printf("   DIFFERENT SIZES: the two previews do not develop at the same tier, so the block/cell\n"
                            "   geometry and the Recovery path (full res: Recovery; binned: reconstruct-before-bin) differ.\n");
            }
        }
    }
    return maxLsb <= 1 ? 0 : 1;
}
