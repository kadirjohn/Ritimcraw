// hlr_gpu_parity — Recovery (highlight reconstruction on the CFA, highlights round 4, 2026-11-30) on a REAL GPU vs
// the CPU reference.
//
// Compiles the SHIPPED shader texts (GlesShaderSources.FULLSCREEN_VERTEX / HLR_QUAD / HLR_BLOCK / HLR_GRID /
// HLR_CHROMA / HLR_FILL / HLR_DEMOSAIC, written to files by HlrHostGpuParityTest) on the host GPU (macOS OpenGL 4.1
// core via CGL, no window) and drives them with the SAME pass loop and uniforms the phone uses
// (app/src/main/cpp/gles/HlrPasses.h, shared with GpuDevelopPipeline), RGBA32F everywhere. The CPU side is
// developCpu's own Recovery path: stage 1, pre-shading clip flags, stage 2 (rawedit::sampleShading),
// rawedit::reconstructHighlightsCfa, rawedit::demosaicBilinear, x 1/asShotNeutral (no camera matrix on either side).
// Compared per channel as an 8-bit Rec.709 code of (linear / 4) (the reconstruction goes up to 4x the clip) and of
// min(linear, 1): max <= 1 LSB passes. Also prints the 6 passes' GPU time per size (glFinish brackets).
//
// Usage: hlr_gpu_parity <dir with vertex.glsl quad.glsl block.glsl grid.glsl chroma.glsl fill.glsl demosaic.glsl>
// Exit 0 = PASS, 1 = a case over 1 LSB, 2 = no GL / compile / link failure (printed).
// The only text change is the version line (#version 300 es -> #version 410 core); everything else is verbatim.
#define GL_SILENCE_DEPRECATION
#include <OpenGL/OpenGL.h>
#include <OpenGL/gl3.h>

#include "HlrPasses.h"

#include <rawedit/Develop.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <fstream>
#include <sstream>
#include <string>
#include <vector>

using namespace rawedit;

namespace {

std::string readFile(const std::string& p) {
    std::ifstream f(p);
    std::stringstream ss;
    ss << f.rdbuf();
    return ss.str();
}

std::string toDesktop(std::string s) {
    const std::string es = "#version 300 es";
    const size_t at = s.find(es);
    if (at != std::string::npos) s.replace(at, es.size(), "#version 410 core");
    return s;
}

GLuint compile(GLenum type, const std::string& src, const char* name) {
    GLuint sh = glCreateShader(type);
    const char* p = src.c_str();
    glShaderSource(sh, 1, &p, nullptr);
    glCompileShader(sh);
    GLint ok = 0;
    glGetShaderiv(sh, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[8192];
        glGetShaderInfoLog(sh, sizeof log, nullptr, log);
        std::fprintf(stderr, "compile %s failed:\n%s\n", name, log);
        return 0;
    }
    return sh;
}

GLuint link(GLuint vs, GLuint fs, const char* name) {
    GLuint p = glCreateProgram();
    glAttachShader(p, vs);
    glAttachShader(p, fs);
    glLinkProgram(p);
    GLint ok = 0;
    glGetProgramiv(p, GL_LINK_STATUS, &ok);
    if (!ok) {
        char log[8192];
        glGetProgramInfoLog(p, sizeof log, nullptr, log);
        std::fprintf(stderr, "link %s failed:\n%s\n", name, log);
        return 0;
    }
    return p;
}

uint8_t toByte(float lin) {
    lin = std::min(std::max(lin, 0.0f), 1.0f);
    const float e = lin < 0.018f ? 4.5f * lin : 1.099f * std::pow(lin, 0.45f) - 0.099f;
    return static_cast<uint8_t>(e * 255.0f + 0.5f);
}

constexpr float kBlack = 64.0f, kWhite = 16383.0f;
constexpr float kNeutral[3] = {0.55f, 1.0f, 0.70f};

int siteColor(uint32_t x, uint32_t y) { return ((y & 1) == 0) ? ((x & 1) == 0 ? 0 : 1) : ((x & 1) == 0 ? 1 : 2); }

// Radiance after WB at (u, v) = (x, y) / W: the test_highlight_reconstruction scene, condensed (warm lamp with LED
// dots, cool clipped source, fully clipped patch, curtain whose folds clip green only), plus fine texture.
void scene(float u, float v, float c[3]) {
    c[0] = c[1] = c[2] = 0.06f + 0.10f * u;
    if (u > 0.62f) {
        const float fold = 0.5f + 0.5f * std::sin(2.0f * 3.14159265f * 9.0f * u + 2.0f * v);
        c[0] = c[1] = c[2] = 0.80f + 0.26f * fold * fold * fold * fold;
    }
    const float rr = std::hypot(u - 0.32f, v - 0.27f) / 0.12f;
    if (rr < 1.0f) {
        const float e = 2.2f * (1.0f - 0.55f * rr * rr) * (1.0f + 0.04f * std::sin(310.0f * u) * std::sin(270.0f * v));
        c[0] = e; c[1] = 0.8f * e; c[2] = 0.36f * e;
    } else {
        const float gl = std::exp(-((rr - 1.0f) / 0.25f) * ((rr - 1.0f) / 0.25f));
        c[0] += 0.9f * gl; c[1] += 0.72f * gl; c[2] += 0.32f * gl;
    }
    for (int i = 0; i < 24; ++i) {
        const float a = -2.8f + 3.4f * float(i) / 23.0f;
        const float d = std::hypot(u - (0.32f + 0.12f * std::cos(a)), v - (0.27f + 0.12f * std::sin(a)));
        if (d < 0.0035f) { c[0] = 5.2f; c[1] = 3.9f; c[2] = 0.5f; }
    }
    const float cd = std::hypot(u - 0.5f, v - 0.42f) / 0.045f;
    if (cd < 1.0f) { const float e = 2.6f * (1.0f - 0.4f * cd * cd); c[0] = 0.42f * e; c[1] = 0.8f * e; c[2] = e; }
    if (std::hypot(u - 0.12f, v - 0.48f) < 0.035f) { c[0] = 3.4f; c[1] = 3.1f; c[2] = 2.8f; }
}

struct Case {
    uint32_t w, h;
    bool shading;
};

struct Frame {
    std::vector<uint16_t> cfa;
    FrameInfo info;
    RawMeta meta;
};

Frame makeFrame(const Case& cs) {
    Frame f;
    f.info.width = cs.w; f.info.height = cs.h; f.info.bitDepth = 16; f.info.cfa = CfaPattern::RGGB;
    f.info.activeArea = Rect{0, 0, int(cs.w), int(cs.h)};
    for (int i = 0; i < 4; ++i) f.meta.black[i] = uint16_t(kBlack);
    f.meta.white = uint16_t(kWhite);
    for (int c = 0; c < 3; ++c) { f.meta.asShotNeutral[c] = kNeutral[c]; f.meta.wbGains[c] = 1.0f / kNeutral[c]; }
    if (cs.shading) {  // a 17x13 vignette-like gain map, 4 planes
        f.meta.shadingW = 17; f.meta.shadingH = 13;
        f.meta.lensShading.resize(size_t(17) * 13 * 4);
        for (int pl = 0; pl < 4; ++pl)
            for (int y = 0; y < 13; ++y)
                for (int x = 0; x < 17; ++x) {
                    const float dx = (float(x) / 16.0f - 0.5f), dy = (float(y) / 12.0f - 0.5f);
                    f.meta.lensShading[size_t(pl) * 17 * 13 + size_t(y) * 17 + x] = 1.0f + (1.2f + 0.05f * pl) * (dx * dx + dy * dy);
                }
    }
    f.cfa.resize(size_t(cs.w) * cs.h);
    for (uint32_t y = 0; y < cs.h; ++y)
        for (uint32_t x = 0; x < cs.w; ++x) {
            float c[3];
            scene((float(x) + 0.5f) / float(cs.w), (float(y) + 0.5f) / float(cs.w), c);
            const int col = siteColor(x, y);
            float n = std::min(c[col] * kNeutral[col], 1.0f);
            f.cfa[size_t(y) * cs.w + x] = uint16_t(kBlack + n * (kWhite - kBlack) + 0.5f);
        }
    return f;
}

// developCpu's Recovery path up to the camera matrix (identity here on both sides).
std::vector<float> cpuRef(const Frame& f, const float thr[3]) {
    const uint32_t w = f.info.width, h = f.info.height;
    std::vector<float> norm(size_t(w) * h);
    std::vector<uint8_t> clip(size_t(w) * h);
    const float range = kWhite - kBlack;
    for (uint32_t y = 0; y < h; ++y)
        for (uint32_t x = 0; x < w; ++x) {
            const size_t i = size_t(y) * w + x;
            norm[i] = std::min(std::max((float(f.cfa[i]) - kBlack) / range, 0.0f), 1.0f);
            clip[i] = norm[i] >= thr[siteColor(x, y)] ? 1 : 0;
        }
    if (!f.meta.lensShading.empty()) {
        const float du = w > 1 ? 1.0f / float(w - 1) : 0.0f, dv = h > 1 ? 1.0f / float(h - 1) : 0.0f;
        for (uint32_t y = 0; y < h; ++y)
            for (uint32_t x = 0; x < w; ++x)
                norm[size_t(y) * w + x] *= sampleShading(f.meta, float(x) * du, float(y) * dv, int(y & 1) * 2 + int(x & 1));
    }
    const float wb[3] = {1.0f / kNeutral[0], 1.0f, 1.0f / kNeutral[2]};
    reconstructHighlightsCfa(norm, clip, w, h, CfaPattern::RGGB, wb);
    ImageF img = demosaicBilinear(norm, w, h, CfaPattern::RGGB);
    for (size_t i = 0; i < img.rgb.size(); i += 3)
        for (int c = 0; c < 3; ++c) img.rgb[i + c] *= wb[c];
    return img.rgb;
}

double nowMs() {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now().time_since_epoch()).count();
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 2) { std::fprintf(stderr, "usage: hlr_gpu_parity <shader dir>\n"); return 2; }
    const std::string dir = argv[1];
    CGLPixelFormatAttribute attrs[] = {kCGLPFAOpenGLProfile, (CGLPixelFormatAttribute)kCGLOGLPVersion_3_2_Core,
                                       kCGLPFAAccelerated, (CGLPixelFormatAttribute)0};
    CGLPixelFormatObj pf = nullptr;
    GLint npf = 0;
    if (CGLChoosePixelFormat(attrs, &pf, &npf) != kCGLNoError || pf == nullptr) { std::fprintf(stderr, "no GL pixel format\n"); return 2; }
    CGLContextObj ctx = nullptr;
    if (CGLCreateContext(pf, nullptr, &ctx) != kCGLNoError) { std::fprintf(stderr, "no GL context\n"); return 2; }
    CGLSetCurrentContext(ctx);
    std::printf("GL: %s | %s\n", glGetString(GL_RENDERER), glGetString(GL_VERSION));

    const GLuint vs = compile(GL_VERTEX_SHADER, toDesktop(readFile(dir + "/vertex.glsl")), "vertex");
    const char* names[6] = {"quad", "block", "grid", "chroma", "fill", "demosaic"};
    GLuint progs[6] = {0, 0, 0, 0, 0, 0};
    if (!vs) return 2;
    for (int i = 0; i < 6; ++i) {
        const GLuint fs = compile(GL_FRAGMENT_SHADER, toDesktop(readFile(dir + "/" + names[i] + ".glsl")), names[i]);
        if (!fs) return 2;
        progs[i] = link(vs, fs, names[i]);
        if (!progs[i]) return 2;
    }
    gles::HlrPrograms P;
    P.quad = progs[0]; P.block = progs[1]; P.grid = progs[2]; P.chroma = progs[3]; P.fill = progs[4]; P.demosaic = progs[5];
    std::string detail;
    if (!gles::hlrResolve(P, &detail)) { std::fprintf(stderr, "%s\n", detail.c_str()); return 2; }
    // Optional: the plain PRE pass (DEVELOP_FRAGMENT_PRE, what Recovery replaces) for a relative cost.
    GLuint preProg = 0;
    {
        const std::string pre = readFile(dir + "/pre.glsl");
        if (!pre.empty()) {
            const GLuint fs = compile(GL_FRAGMENT_SHADER, toDesktop(pre), "pre");
            if (fs) preProg = link(vs, fs, "pre");
        }
    }
    GLuint vao = 0;
    glGenVertexArrays(1, &vao);
    glBindVertexArray(vao);

    const Case cases[] = {{203, 157, false}, {640, 360, true}, {960, 540, false}, {1920, 1080, true}, {3840, 2160, false}};
    int worstAll = 0;
    gles::HlrTargets T;
    for (const Case& cs : cases) {
        const Frame f = makeFrame(cs);
        const RecoveryClipLevels lv = recoveryClipLevels(f.cfa.data(), f.info, f.meta);
        const std::vector<float> cpu = cpuRef(f, lv.threshold);
        const uint32_t w = cs.w, h = cs.h;
        // CFA on unit 0 (R16UI), shading on unit 3 (R32F, 4 planes stacked vertically).
        GLuint cfaTex = 0, shTex = 0;
        glActiveTexture(GL_TEXTURE0);
        glGenTextures(1, &cfaTex);
        glBindTexture(GL_TEXTURE_2D, cfaTex);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_R16UI, GLsizei(w), GLsizei(h), 0, GL_RED_INTEGER, GL_UNSIGNED_SHORT, f.cfa.data());
        glActiveTexture(GL_TEXTURE3);
        glGenTextures(1, &shTex);
        glBindTexture(GL_TEXTURE_2D, shTex);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        if (cs.shading)
            glTexImage2D(GL_TEXTURE_2D, 0, GL_R32F, GLsizei(f.meta.shadingW), GLsizei(f.meta.shadingH * 4), 0, GL_RED, GL_FLOAT,
                         f.meta.lensShading.data());
        else {
            const float one = 1.0f;
            glTexImage2D(GL_TEXTURE_2D, 0, GL_R32F, 1, 1, 0, GL_RED, GL_FLOAT, &one);
        }
        if (!gles::hlrEnsureTargets(T, w, h, &detail)) { std::fprintf(stderr, "%s\n", detail.c_str()); return 2; }
        glActiveTexture(GL_TEXTURE1);
        const GLuint fillTex = gles::hlrMakeTex(w, h), outTex = gles::hlrMakeTex(w, h);
        GLuint fillFbo = 0, outFbo = 0;
        glGenFramebuffers(1, &fillFbo);
        glBindFramebuffer(GL_FRAMEBUFFER, fillFbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, fillTex, 0);
        glGenFramebuffers(1, &outFbo);
        glBindFramebuffer(GL_FRAMEBUFFER, outFbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, outTex, 0);

        gles::HlrFrame fr;
        fr.w = w; fr.h = h;
        for (int s = 0; s < 4; ++s) { fr.black[s] = kBlack; fr.range[s] = kWhite - kBlack; }
        fr.applyShading = cs.shading;
        fr.shadingW = int(f.meta.shadingW); fr.shadingH = int(f.meta.shadingH);
        for (int c = 0; c < 3; ++c) { fr.clipThr[c] = lv.threshold[c]; fr.wb[c] = 1.0f / kNeutral[c]; }
        fr.hasProfile = false;
        bool glOk = true;
        double best = 1e30;
        std::string passTimes;
        for (int rep = 0; rep < 3; ++rep) {  // first run warms the driver; report the best of the rest
            glFinish();
            const double t0 = nowMs();
            double tp = t0;
            std::string perPass;
            glOk = gles::hlrDraw(P, T, fr, fillTex, fillFbo, outFbo, [&](const char* name) {
                glFinish();
                const double tn = nowMs();
                char buf[64];
                std::snprintf(buf, sizeof buf, " %s %.2f", name + 4, tn - tp);
                perPass += buf;
                tp = tn;
                return glGetError() == GL_NO_ERROR;
            });
            glFinish();
            if (rep == 2) passTimes = perPass;
            if (rep > 0) best = std::min(best, nowMs() - t0);
            if (!glOk) break;
        }
        std::vector<float> gpu(size_t(w) * h * 4);
        glBindFramebuffer(GL_FRAMEBUFFER, outFbo);
        glReadPixels(0, 0, GLsizei(w), GLsizei(h), GL_RGBA, GL_FLOAT, gpu.data());
        int maxLsb = 0, maxLsbClamp = 0;
        long over0 = 0;
        double maxRel = 0.0;
        for (size_t i = 0; i < size_t(w) * h; ++i)
            for (int c = 0; c < 3; ++c) {
                const float a = cpu[i * 3 + c], b = gpu[i * 4 + c];
                const int d = std::abs(int(toByte(a * 0.25f)) - int(toByte(b * 0.25f)));
                const int d1 = std::abs(int(toByte(a)) - int(toByte(b)));
                if (d > 0 || d1 > 0) ++over0;
                maxLsb = std::max(maxLsb, d);
                maxLsbClamp = std::max(maxLsbClamp, d1);
                maxRel = std::max(maxRel, double(std::abs(a - b)) / std::max(1e-3, double(std::abs(a))));
            }
        const rawedit::HlrGeometry& g = T.geo;
        std::printf("hlr %ux%u shading %d (grid %ux%u cellQ %d ring %d): GPU vs CPU max %d LSB (/4) %d LSB (clamped), %ld codes "
                    "differ, max rel %.2e, GPU 6 passes %.2f ms%s\n",
                    w, h, cs.shading ? 1 : 0, g.gw, g.gh, g.cellQ, g.ring, maxLsb, maxLsbClamp, over0, maxRel, best,
                    glOk ? "" : "  GL ERROR");
        std::printf("    per pass (ms, glFinish each):%s\n", passTimes.c_str());
        if (preProg != 0) {  // the PRE pass it replaces, same frame, stage 3 on, into the same target
            glUseProgram(preProg);
            const auto L = [&](const char* n) { return glGetUniformLocation(preProg, n); };
            glUniform1i(L("uCfa"), 0);
            glUniform1i(L("uShading"), 3);
            glUniform2i(L("uSize"), GLint(w), GLint(h));
            glUniform4i(L("uCell"), 0, 1, 1, 2);
            glUniform4f(L("uBlack"), kBlack, kBlack, kBlack, kBlack);
            glUniform4f(L("uRange"), kWhite - kBlack, kWhite - kBlack, kWhite - kBlack, kWhite - kBlack);
            glUniform1i(L("uHasShading"), cs.shading ? 1 : 0);
            glUniform2i(L("uShadingSize"), cs.shading ? GLint(f.meta.shadingW) : 1, cs.shading ? GLint(f.meta.shadingH) : 1);
            glUniform1i(L("uHr"), 1);
            glUniform3f(L("uHrGain"), 1.0f / kNeutral[0], 1.0f, 1.0f / kNeutral[2]);
            glUniform1i(L("uClipUse"), 1);
            glUniform3f(L("uClipThr"), lv.threshold[0], lv.threshold[1], lv.threshold[2]);
            glUniform3f(L("uWb"), fr.wb[0], fr.wb[1], fr.wb[2]);
            glUniform1i(L("uHasProfile"), 0);
            // (2026-12-05 merge) DEVELOP_FRAGMENT_PRE carries WP 6.4's DCP_BLOCK: keep its
            // sampler3D uniforms off unit 0 (uCfa) and gated off so Apple GL never errors.
            if (L("uDcpOn") >= 0) glUniform1i(L("uDcpOn"), 0);
            if (L("uHueSat") >= 0) glUniform1i(L("uHueSat"), 2);
            if (L("uLook") >= 0) glUniform1i(L("uLook"), 4);
            if (L("uToneLut") >= 0) glUniform1i(L("uToneLut"), 6);
            glBindFramebuffer(GL_FRAMEBUFFER, outFbo);
            glViewport(0, 0, GLsizei(w), GLsizei(h));
            double bestPre = 1e30;
            for (int rep = 0; rep < 3; ++rep) {
                glFinish();
                const double t0 = nowMs();
                glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
                glFinish();
                if (rep > 0) bestPre = std::min(bestPre, nowMs() - t0);
            }
            std::printf("    plain PRE pass (stage 3 + demosaic, what Recovery replaces): %.2f ms\n", bestPre);
        }
        int worst = std::max(maxLsb, maxLsbClamp);
        if (!glOk) worst = 99;
        worstAll = std::max(worstAll, worst);
        glDeleteFramebuffers(1, &fillFbo);
        glDeleteFramebuffers(1, &outFbo);
        glDeleteTextures(1, &fillTex);
        glDeleteTextures(1, &outTex);
        glDeleteTextures(1, &cfaTex);
        glDeleteTextures(1, &shTex);
    }
    gles::hlrRelease(T);
    std::printf(worstAll <= 1 ? "PASS (worst %d LSB)\n" : "FAIL (worst %d LSB)\n", worstAll);
    return worstAll <= 1 ? 0 : 1;
}
