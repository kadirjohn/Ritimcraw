// hl_gpu_parity — the local Highlights stage on a REAL GPU vs the CPU reference (round 3, 2026-11-30).
//
// Owner, wedding clip: "GPU looks a bit more broken than CPU". The round-2 parity proof compared two C++ texts (the
// CPU code and a hand transcription of the GLSL). This harness instead compiles the SHIPPED shader texts
// (GlesShaderSources.FULLSCREEN_VERTEX / HIGHLIGHTS_BASE / DEVELOP_FRAGMENT_POST, written to files by
// HighlightsHostGpuParityTest) on the host GPU (macOS OpenGL 4.1 core via CGL, no window) and drives them with the
// SAME pass loop and uniforms the phone uses (app/src/main/cpp/gles/HighlightsPasses.h), RGBA32F everywhere like
// GpuDevelopPipeline. The output is compared with rawedit::applyToneColorStagesCpu: max |8-bit Rec.709 code| <= 1.
//
// Usage: hl_gpu_parity <dir with vertex.glsl base.glsl post.glsl>
// Exit 0 = PASS, 1 = a case over 1 LSB, 2 = no GL / compile / link failure (printed).
// The only text change is the version line (#version 300 es -> #version 410 core); everything else is verbatim.
#define GL_SILENCE_DEPRECATION
#include <OpenGL/OpenGL.h>
#include <OpenGL/gl3.h>

#include "HighlightsPasses.h"

#include <rawedit/Develop.h>

#include <algorithm>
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

GLuint makeTex(uint32_t w, uint32_t h, const float* rgba) {
    GLuint t = 0;
    glGenTextures(1, &t);
    glBindTexture(GL_TEXTURE_2D, t);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA32F, static_cast<GLsizei>(w), static_cast<GLsizei>(h), 0, GL_RGBA, GL_FLOAT, rgba);
    return t;
}

GLuint makeFbo(GLuint tex) {
    GLuint f = 0;
    glGenFramebuffers(1, &f);
    glBindFramebuffer(GL_FRAMEBUFFER, f);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
    return f;
}

uint8_t toByte(float lin) {
    lin = std::min(std::max(lin, 0.0f), 1.0f);
    const float e = lin < 0.018f ? 4.5f * lin : 1.099f * std::pow(lin, 0.45f) - 0.099f;
    return static_cast<uint8_t>(e * 255.0f + 0.5f);
}

// Scenes (pre-stage-9 linear RGB). kind 0: a frame with partial blocks, a textured clipped lamp, speckled rim, wall
// gradient. kind 1/2: the round-3 wedding geometry (warm lamp in front of a bright curtain, LED string on the
// outline, sensor ceiling 1.0) with Recovery OFF (1) / a blocky salmon "recovered" estimate above the clip (2).
ImageF scene(int kind, uint32_t w, uint32_t h) {
    ImageF im;
    im.w = w; im.h = h;
    im.rgb.assign(size_t(w) * h * 3, 0.0f);
    for (uint32_t y = 0; y < h; ++y)
        for (uint32_t x = 0; x < w; ++x) {
            float* p = &im.rgb[(size_t(y) * w + x) * 3];
            const float u = float(x) / float(w), v = float(y) / float(w);
            if (kind == 0) {
                const float vv = float(y) / float(h);
                float base = 0.04f + 0.5f * u;
                const bool lamp = u > 0.55f && u < 0.85f && vv > 0.2f && vv < 0.8f;
                if (lamp) base = 2.2f * (1.0f + 0.08f * std::sin(0.9f * float(x)) * std::cos(0.7f * float(y)));
                const float t = 0.5f + 0.5f * std::sin(0.37f * float(x) + 0.23f * float(y));
                p[0] = base * (1.0f + 0.10f * t); p[1] = base * 0.92f; p[2] = base * (0.80f + 0.10f * (1.0f - t));
                if (lamp && ((x * 7 + y * 13) % 11 == 0)) p[2] *= 0.3f;
                continue;
            }
            const float fold = 1.0f + 0.06f * std::sin(6.2832f * 14.0f * u + 1.3f * v);
            float c[3] = {0.80f * fold, 0.76f * fold, 0.66f * fold};
            const float dx = u - 0.40f, dy = v - 0.30f, rr = std::sqrt(dx * dx + dy * dy) / 0.13f;
            if (rr >= 1.0f) {
                const float gl = std::exp(-((rr - 1.0f) / 0.12f) * ((rr - 1.0f) / 0.12f));
                c[0] += 0.40f * gl; c[1] += 0.30f * gl; c[2] += 0.08f * gl;
            } else {
                const float e = 2.0f * (1.0f - 0.65f * rr * rr) * (1.0f + 0.05f * std::sin(250.0f * u) * std::sin(207.0f * v));
                c[0] = e; c[1] = 0.80f * e; c[2] = 0.38f * e;
            }
            for (int i = 0; i < 28; ++i) {
                const float a = -2.6f + 2.9f * float(i) / 27.0f;
                const float d = std::hypot(u - (0.40f + 0.13f * std::cos(a)), v - (0.30f + 0.13f * std::sin(a)));
                if (d < 0.0028f) { c[0] = 6.0f; c[1] = 4.6f; c[2] = 0.55f; }
                else {
                    const float k = 0.10f * std::exp(-(d - 0.0028f) * (d - 0.0028f) / (2.0f * 0.0025f * 0.0025f));
                    c[0] += k * 6.0f; c[1] += k * 4.6f; c[2] += k * 0.55f;
                }
            }
            uint32_t hs = (x * 1280u / w / 16u) * 73856093u ^ (y * 1280u / w / 16u) * 19349663u;
            hs ^= hs >> 13; hs *= 0x5bd1e995u; hs ^= hs >> 15;
            const float t = float(hs & 0xffu) / 255.0f;
            const float bias[3] = {1.0f + 0.4f * t, 1.0f - 0.1f * t, 1.0f};
            for (int ch = 0; ch < 3; ++ch) p[ch] = c[ch] > 1.0f ? (kind == 2 ? std::min(c[ch] * bias[ch], 4.0f) : 1.0f) : c[ch];
        }
    return im;
}

struct Gl {
    GLuint vao = 0, base = 0, post = 0;
    gles::HlBaseLocs bl;
    gles::HlPostLocs pl;
    GLint bExposure = -1, pSize = -1, pExposure = -1, pHighlights = -1;
};

// One case on the GPU: upload, the 5 base passes (shared loop), POST, readback.
std::vector<float> runGpu(const Gl& g, const ImageF& src, float highlights, float ev, float kneeRef) {
    const uint32_t w = src.w, h = src.h;
    const float exposure = std::pow(2.0f, ev);
    std::vector<float> rgba(size_t(w) * h * 4, 1.0f);
    for (size_t i = 0; i < size_t(w) * h; ++i)
        for (int c = 0; c < 3; ++c) rgba[i * 4 + c] = src.rgb[i * 3 + c];
    const GLuint srcTex = makeTex(w, h, rgba.data());
    const GLuint outTex = makeTex(w, h, nullptr);
    const GLuint outFbo = makeFbo(outTex);
    const HighlightsGeometry geo = highlightsGeometry(w, h);
    GLuint lt[3], lf[3];
    for (int i = 0; i < 3; ++i) { lt[i] = makeTex(geo.lw, geo.lh, nullptr); lf[i] = makeFbo(lt[i]); }

    glUseProgram(g.base);
    glUniform1f(g.bExposure, exposure);
    gles::hlDrawBasePasses(g.bl, geo, w, h, srcTex, lt, lf, [](int) { return glGetError() == GL_NO_ERROR; });

    glUseProgram(g.post);
    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_2D, srcTex);
    glBindFramebuffer(GL_FRAMEBUFFER, outFbo);
    glViewport(0, 0, static_cast<GLsizei>(w), static_cast<GLsizei>(h));
    glUniform2i(g.pSize, static_cast<GLint>(w), static_cast<GLint>(h));
    glUniform1f(g.pExposure, exposure);
    glUniform1f(g.pHighlights, highlights);
    gles::hlBindPost(g.pl, geo, kneeRef, exposure, lt);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    std::vector<float> out(size_t(w) * h * 4);
    glReadPixels(0, 0, static_cast<GLsizei>(w), static_cast<GLsizei>(h), GL_RGBA, GL_FLOAT, out.data());
    glDeleteFramebuffers(1, &outFbo);
    glDeleteTextures(1, &outTex);
    glDeleteTextures(1, &srcTex);
    for (int i = 0; i < 3; ++i) { glDeleteFramebuffers(1, &lf[i]); glDeleteTextures(1, &lt[i]); }
    return out;
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 2) { std::fprintf(stderr, "usage: hl_gpu_parity <shader dir>\n"); return 2; }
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
    const GLuint bfs = compile(GL_FRAGMENT_SHADER, toDesktop(readFile(dir + "/base.glsl")), "highlights-base");
    const GLuint pfs = compile(GL_FRAGMENT_SHADER, toDesktop(readFile(dir + "/post.glsl")), "develop-post");
    if (!vs || !bfs || !pfs) return 2;
    Gl g;
    g.base = link(vs, bfs, "highlights-base");
    g.post = link(vs, pfs, "develop-post");
    if (!g.base || !g.post) return 2;
    glGenVertexArrays(1, &g.vao);
    glBindVertexArray(g.vao);
    // Locations exactly as GpuDevelopPipeline looks them up; samplers pinned like its init.
    g.bl.size = glGetUniformLocation(g.base, "uSize");
    g.bl.low = glGetUniformLocation(g.base, "uLow");
    g.bl.radius = glGetUniformLocation(g.base, "uRadius");
    g.bl.block = glGetUniformLocation(g.base, "uBlock");
    g.bl.mode = glGetUniformLocation(g.base, "uMode");
    g.bExposure = glGetUniformLocation(g.base, "uExposure");
    glUseProgram(g.base);
    glUniform1i(glGetUniformLocation(g.base, "uSrc"), 1);
    g.pl.low = glGetUniformLocation(g.post, "uHlLow");
    g.pl.pivot = glGetUniformLocation(g.post, "uHlPivot");
    g.pl.block = glGetUniformLocation(g.post, "uHlBlock");
    g.pSize = glGetUniformLocation(g.post, "uSize");
    g.pExposure = glGetUniformLocation(g.post, "uExposure");
    g.pHighlights = glGetUniformLocation(g.post, "uHighlights");
    glUseProgram(g.post);
    glUniform1i(glGetUniformLocation(g.post, "uSrc"), 1);
    glUniform1i(glGetUniformLocation(g.post, "uHlBase"), gles::kHlBaseUnit);
    glUniform1i(glGetUniformLocation(g.post, "uHlGuide"), gles::kHlGuideUnit);
    if (g.bl.size < 0 || g.bl.low < 0 || g.bl.radius < 0 || g.bl.block < 0 || g.bl.mode < 0 || g.bExposure < 0 ||
        g.pl.low < 0 || g.pl.pivot < 0 || g.pl.block < 0 || g.pSize < 0 || g.pExposure < 0 || g.pHighlights < 0) {
        std::fprintf(stderr, "a uniform the device pipeline sets is missing from the shipped shaders\n");
        return 2;
    }

    struct Case { int kind; uint32_t w, h; float highlights, ev, knee; };
    const Case cases[] = {
        {0, 203, 157, -100.0f, 0.0f, 0.25f}, {0, 203, 157, -50.0f, 0.5f, 0.25f}, {0, 203, 157, 50.0f, 0.0f, 0.25f},
        {0, 203, 157, 100.0f, 0.5f, 0.0f},
        {1, 1280, 720, -100.0f, 0.0f, 0.0f}, {2, 1280, 720, -100.0f, 0.0f, 0.0f}, {2, 1280, 720, -100.0f, -0.1f, 0.0f},
        {1, 1920, 1080, -60.0f, 0.0f, 0.0f}, {2, 3840, 2160, -100.0f, 0.0f, 0.0f},
    };
    int worstAll = 0;
    for (const Case& cs : cases) {
        const ImageF src = scene(cs.kind, cs.w, cs.h);
        ImageF cpu = src;
        Grade gr;
        gr.highlights = cs.highlights; gr.exposureEv = cs.ev; gr.highlightKneeRef = cs.knee;
        applyToneColorStagesCpu(cpu, gr);
        const std::vector<float> gpu = runGpu(g, src, cs.highlights, cs.ev, cs.knee);
        const GLenum err = glGetError();
        int maxLsb = 0; long over0 = 0; double maxRel = 0.0;
        for (size_t i = 0; i < size_t(cs.w) * cs.h; ++i)
            for (int c = 0; c < 3; ++c) {
                const float a = cpu.rgb[i * 3 + c], b = gpu[i * 4 + c];
                const int d = std::abs(int(toByte(a)) - int(toByte(b)));
                if (d > 0) ++over0;
                maxLsb = std::max(maxLsb, d);
                maxRel = std::max(maxRel, double(std::abs(a - b)) / std::max(1e-3, double(std::abs(a))));
            }
        std::printf("scene %d %ux%u highlights %+.0f ev %+.1f knee %.2f: GPU vs CPU max %d LSB (%ld codes differ), max rel %.2e%s\n",
                    cs.kind, cs.w, cs.h, double(cs.highlights), double(cs.ev), double(cs.knee), maxLsb, over0, maxRel,
                    err != GL_NO_ERROR ? "  GL ERROR" : "");
        if (err != GL_NO_ERROR) maxLsb = 99;
        worstAll = std::max(worstAll, maxLsb);
    }
    std::printf(worstAll <= 1 ? "PASS (worst %d LSB)\n" : "FAIL (worst %d LSB)\n", worstAll);
    return worstAll <= 1 ? 0 : 1;
}
