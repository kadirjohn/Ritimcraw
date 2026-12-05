// hl_measure — Highlights local-tone-map measurement (feat-highlights-local-tonemap, 2026-11-30).
// Usage: hl_measure <clip.mcraw> <frame> <outPrefix> [highlights=-100]
// Env: HL_REGIONS="lamp:x,y,w,h;curtain:x,y,w,h;..." (full-res pixels of the developed frame)
//      HL_TONEMAP=<0..5> (default 0), HL_EV=<exposure ev>, HL_SAVE=1 writes PPMs (8-bit, Rec.709 OETF)
// Prints, per region: mean log2(norm) before/after (EV), std of log2(norm) before/after (local contrast),
// and the stage timings (applyHighlightsLocal alone, whole developCpu delta).
#include <rawedit/Develop.h>
#include <rawedit/Source.h>
#include <rawedit/Thumbnail.h>

#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <sstream>
#include <string>
#include <vector>

using namespace rawedit;

static double ms(std::chrono::steady_clock::time_point a, std::chrono::steady_clock::time_point b) {
    return std::chrono::duration<double, std::milli>(b - a).count();
}
static float oetf(float v) {
    v = std::min(std::max(v, 0.0f), 1.0f);
    return v < 0.018f ? 4.5f * v : 1.099f * std::pow(v, 0.45f) - 0.099f;
}
static void savePpm(const ImageF& im, const std::string& path, uint32_t step) {
    FILE* f = std::fopen(path.c_str(), "wb");
    if (!f) return;
    const uint32_t w = im.w / step, h = im.h / step;
    std::fprintf(f, "P6\n%u %u\n255\n", w, h);
    for (uint32_t y = 0; y < h; ++y)
        for (uint32_t x = 0; x < w; ++x)
            for (int c = 0; c < 3; ++c) {
                const float v = im.rgb[(size_t(y * step) * im.w + x * step) * 3 + c];
                std::fputc(int(oetf(v) * 255.0f + 0.5f), f);
            }
    std::fclose(f);
}
static float normOf(const float* p) {
    const float y = 0.2126f * p[0] + 0.7152f * p[1] + 0.0722f * p[2];
    return 0.5f * (y + std::max(p[0], std::max(p[1], p[2])));
}
struct Reg { std::string name; int x, y, w, h; };
// Log-luma plane + its box-blurred copy (radius 6 px): detail = L - blur is the texture the stage must keep.
struct Plane { uint32_t w = 0, h = 0; std::vector<float> L, D; };
static Plane makePlane(const ImageF& im) {
    Plane p; p.w = im.w; p.h = im.h;
    p.L.resize(size_t(im.w) * im.h); p.D.resize(p.L.size());
    for (size_t i = 0; i < p.L.size(); ++i) p.L[i] = std::log2(std::max(normOf(&im.rgb[i * 3]), 1e-6f));
    const int R = 6; const int W = int(im.w), H = int(im.h);
    std::vector<double> ii(size_t(W + 1) * (H + 1), 0.0);
    for (int y = 0; y < H; ++y) { double row = 0; for (int x = 0; x < W; ++x) { row += p.L[size_t(y) * W + x]; ii[size_t(y + 1) * (W + 1) + x + 1] = ii[size_t(y) * (W + 1) + x + 1] + row; } }
    for (int y = 0; y < H; ++y) for (int x = 0; x < W; ++x) {
        const int x0 = std::max(0, x - R), x1 = std::min(W, x + R + 1), y0 = std::max(0, y - R), y1 = std::min(H, y + R + 1);
        const double s = ii[size_t(y1) * (W + 1) + x1] - ii[size_t(y0) * (W + 1) + x1] - ii[size_t(y1) * (W + 1) + x0] + ii[size_t(y0) * (W + 1) + x0];
        p.D[size_t(y) * W + x] = p.L[size_t(y) * W + x] - float(s / (double(x1 - x0) * (y1 - y0)));
    }
    return p;
}
static void stats(const Plane& a, const Plane& b, const Reg& r, double lampT) {
    double sa = 0, sb = 0, da = 0, db = 0, qa = 0, qb = 0;
    size_t n = 0, nl = 0;
    double la_ = 0, lb_ = 0, dla = 0, dlb = 0;
    for (int y = r.y; y < r.y + r.h && y < int(a.h); ++y)
        for (int x = r.x; x < r.x + r.w && x < int(a.w); ++x) {
            const size_t i = size_t(y) * a.w + x;
            sa += a.L[i]; sb += b.L[i]; qa += double(a.D[i]) * a.D[i]; qb += double(b.D[i]) * b.D[i]; ++n;
            if (a.L[i] > lampT) { la_ += a.L[i]; lb_ += b.L[i]; dla += double(a.D[i]) * a.D[i]; dlb += double(b.D[i]) * b.D[i]; ++nl; }
        }
    if (!n) return;
    std::printf("region %-10s n=%zu meanEV %.3f -> %.3f (delta %.3f) | detail std %.4f -> %.4f (ratio %.3f)", r.name.c_str(), n,
                sa / n, sb / n, (sb - sa) / n, std::sqrt(qa / n), std::sqrt(qb / n), std::sqrt(qb / n) / std::max(1e-9, std::sqrt(qa / n)));
    if (nl) std::printf(" || bright(>%.1f EV) n=%zu meanEV %.3f -> %.3f (delta %.3f) detail std %.4f -> %.4f (ratio %.3f)", lampT, nl,
                        la_ / nl, lb_ / nl, (lb_ - la_) / nl, std::sqrt(dla / nl), std::sqrt(dlb / nl), std::sqrt(dlb / nl) / std::max(1e-9, std::sqrt(dla / nl)));
    std::printf("\n");
}

int main(int argc, char** argv) {
    if (argc < 4) { std::fprintf(stderr, "usage: hl_measure <clip> <frame> <outPrefix> [highlights]\n"); return 2; }
    auto opened = Source::open(argv[1]);
    if (!opened.isOk()) { std::fprintf(stderr, "open: %s\n", opened.detail.c_str()); return 1; }
    Source& src = **opened.value;
    const size_t fi = std::strtoull(argv[2], nullptr, 10);
    const float hl = argc > 4 ? float(std::atof(argv[4])) : -100.0f;
    auto dec = src.readFrame(fi);
    if (!dec.isOk()) { std::fprintf(stderr, "decode: %s\n", dec.detail.c_str()); return 1; }
    const FrameInfo info = src.frameInfo(fi);
    const RawMeta meta = src.rawMeta();
    Grade g0;
    if (const char* e = std::getenv("HL_EV")) g0.exposureEv = float(std::atof(e));
    if (const char* e = std::getenv("HL_TONEMAP")) g0.tonemap = std::atoi(e);
    const bool ref = !std::getenv("HL_NOREF");
    if (ref) g0.highlightKneeRef = measureHighlightKneeRef(src);
    std::printf("clip=%s frame=%zu %ux%u kneeRef=%.5f knee=%.5f\n", argv[1], fi, info.width, info.height,
                g0.highlightKneeRef, highlightKnee(g0.highlightKneeRef, std::pow(2.0f, g0.exposureEv)));
    const auto t0 = std::chrono::steady_clock::now();
    const ImageF before = developCpu(dec.value->data(), info, meta, g0);
    const auto t1 = std::chrono::steady_clock::now();
    Grade g1 = g0; g1.highlights = hl;
    const ImageF after = developCpu(dec.value->data(), info, meta, g1);
    const auto t2 = std::chrono::steady_clock::now();
    std::printf("developCpu %ux%u: hl=0 %.1f ms, hl=%.0f %.1f ms (delta %.1f ms)\n", before.w, before.h, ms(t0, t1), hl,
                ms(t1, t2), ms(t1, t2) - ms(t0, t1));
    // The stage alone on the post-develop image (tone-neutral grade: stage 14 already folded in).
    ImageF tmp = before;
    Grade gs = g1; gs.exposureEv = 0.0f;
    double best = 1e9;
    for (int i = 0; i < 5; ++i) {
        tmp = before;
        const auto a = std::chrono::steady_clock::now();
        applyHighlightsLocal(tmp, gs, nullptr);
        best = std::min(best, ms(a, std::chrono::steady_clock::now()));
    }
    std::vector<float> base, guide; HighlightsGeometry geo;
    const auto b0 = std::chrono::steady_clock::now();
    highlightsBaseLayer(before, base, guide, &geo);
    const double baseMs = ms(b0, std::chrono::steady_clock::now());
    std::printf("applyHighlightsLocal alone (best of 5): %.1f ms; low-res guided-filter coefficients %ux%u radius %d: %.1f ms\n", best, geo.lw, geo.lh,
                geo.radius, baseMs);
    if (const char* r = std::getenv("HL_REGIONS")) {
        const Plane pa = makePlane(before), pb = makePlane(after);
        const double lampT = std::getenv("HL_LAMP_T") ? std::atof(std::getenv("HL_LAMP_T")) : -1.0;
        std::stringstream ss(r);
        std::string item;
        while (std::getline(ss, item, ';')) {
            Reg R; char nm[64];
            if (std::sscanf(item.c_str(), "%63[^:]:%d,%d,%d,%d", nm, &R.x, &R.y, &R.w, &R.h) == 5) { R.name = nm; stats(pa, pb, R, lampT); }
        }
    }
    if (std::getenv("HL_SAVE")) {
        const uint32_t step = std::getenv("HL_STEP") ? uint32_t(std::atoi(std::getenv("HL_STEP"))) : 4;
        savePpm(before, std::string(argv[3]) + "_0.ppm", step);
        savePpm(after, std::string(argv[3]) + "_hl.ppm", step);
    }
    return 0;
}
