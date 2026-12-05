// window_filter_gpu — the GPU preview's WINDOW present on a REAL GPU (GPU preview blit fix, 2026-11-30).
//
// Owner report: with the GPU render backend the editor preview looked pixelated / stair-stepped (curtain lines)
// while the CPU backend looked smooth. Both backends develop the SAME frame size (test_preview_dims); the
// difference was the present: the window pass read the NEAREST-pinned RGBA32F develop texture with texture(), so a
// 960x540 paused frame magnified into a ~1432x802 box doubled every other texel, and the full-res settle frame
// drawn smaller skipped texels. The CPU backend's Compose Image draws its bitmap bilinearly.
//
// This harness compiles the SHIPPED GlesShaderSources.FULLSCREEN_VERTEX + WINDOW_FRAGMENT texts (written to files by
// WindowFilterHostGpuTest; only the version line changes) on the host GPU (macOS OpenGL 4.1 via CGL, no window),
// uploads an RGBA32F NEAREST texture like GpuDevelopPipeline's develop texture, draws exactly like
// GlesPreviewSession's window draw (aspect-fit letterbox rect, uFilter = 1) into an RGBA8 target like the FBO twin,
// and checks:
//   1. parity with the documented filter (bilinear on [0,1]-clamped taps; an n x n tap grid when minifying past
//      2:1), transcribed below in C++: max 1 LSB over the whole window, for a magnified paused-tier frame, a
//      minified full-res frame and a 90-degree-folded frame;
//   2. the filter really filters: a 1-px column grating minified 2.7x lands near its 0.5 mean (NEAREST shows 0/1);
//   3. liveness: the stats draw's uFilter = 0 (the legacy NEAREST read) is far from the reference on the same
//      thin-line scene, so a PASS above cannot come from a harness that sees no difference.
//
// Usage: window_filter_gpu <dir with vertex.glsl window.glsl>
// Exit 0 = PASS, 1 = a check failed, 2 = no GL / compile / link / uniform failure (printed).
#define GL_SILENCE_DEPRECATION
#include <OpenGL/OpenGL.h>
#include <OpenGL/gl3.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <fstream>
#include <sstream>
#include <string>
#include <vector>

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

struct Img {
    int w = 0, h = 0;
    std::vector<float> rgba;  // top-row-first, like the develop texture
    const float* at(int x, int y) const { return &rgba[(size_t(y) * w + x) * 4]; }
};

// Scenes (display-referred floats, like the develop texture's content). kind 0: thin 1-px diagonal lines (the
// curtain), a clipped lamp at 3.0 with a coloured rim, a gradient. kind 1: a 1-px column grating 0/1.
Img scene(int kind, int w, int h) {
    Img im;
    im.w = w; im.h = h;
    im.rgba.assign(size_t(w) * h * 4, 1.0f);
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x) {
            float* p = &im.rgba[(size_t(y) * w + x) * 4];
            if (kind == 1) {
                const float v = (x & 1) ? 1.0f : 0.0f;
                p[0] = p[1] = p[2] = v;
                continue;
            }
            float r = 0.25f + 0.3f * float(x) / float(w), g = 0.24f + 0.2f * float(y) / float(h), b = 0.22f;
            if (((x * 3 + y) % 23) == 0) { r = 0.95f; g = 0.93f; b = 0.9f; }  // thin steep lines
            if (((x + y * 5) % 41) == 0) { r = 0.05f; g = 0.05f; b = 0.06f; } // thin dark lines
            const float dx = float(x) - 0.62f * float(w), dy = float(y) - 0.4f * float(h);
            const float rr = std::sqrt(dx * dx + dy * dy) / (0.12f * float(w));
            if (rr < 1.0f) { r = 3.0f; g = 2.6f; b = 1.4f; }                   // clipped lamp (> 1.0)
            else if (rr < 1.05f) { r = 0.9f; g = 0.5f; b = 0.1f; }            // rim
            p[0] = r; p[1] = g; p[2] = b;
        }
    return im;
}

// --- the documented filter, transcribed from WINDOW_FRAGMENT (bilinearTap / filteredSample / the fold) --------
void bilinearTap(const Img& s, float spx, float spy, float out[3]) {
    const int x0 = std::min(std::max(int(std::floor(spx - 0.5f)), 0), s.w - 1);
    const int y0 = std::min(std::max(int(std::floor(spy - 0.5f)), 0), s.h - 1);
    const int x1 = std::min(x0 + 1, s.w - 1), y1 = std::min(y0 + 1, s.h - 1);
    const float fx = std::min(std::max(spx - 0.5f - float(x0), 0.0f), 1.0f);
    const float fy = std::min(std::max(spy - 0.5f - float(y0), 0.0f), 1.0f);
    for (int c = 0; c < 3; ++c) {
        auto cl = [](float v) { return std::min(std::max(v, 0.0f), 1.0f); };
        const float c00 = cl(s.at(x0, y0)[c]), c10 = cl(s.at(x1, y0)[c]);
        const float c01 = cl(s.at(x0, y1)[c]), c11 = cl(s.at(x1, y1)[c]);
        const float t = c00 + (c10 - c00) * fx, b = c01 + (c11 - c01) * fx;
        out[c] = t + (b - t) * fy;
    }
}

struct Rect { float x, y, w, h; };

// The session's aspect-fit rect (GlesPreviewSession draw 2, crop off).
Rect fitRect(int srcW, int srcH, int orient, int winW, int winH) {
    const float uw = float((orient == 90 || orient == 270) ? srcH : srcW);
    const float uh = float((orient == 90 || orient == 270) ? srcW : srcH);
    const float scale = std::fmin(float(winW) / uw, float(winH) / uh);
    const float rw = uw * scale, rh = uh * scale;
    return {(float(winW) - rw) * 0.5f, (float(winH) - rh) * 0.5f, rw, rh};
}

// The reference 8-bit window, rows bottom-up like glReadPixels.
std::vector<uint8_t> reference(const Img& s, int orient, int winW, int winH, const Rect& r) {
    std::vector<uint8_t> out(size_t(winW) * winH * 4, 255);
    const bool swap = orient == 90 || orient == 270;
    const float fpx = float(s.w) / (swap ? r.h : r.w), fpy = float(s.h) / (swap ? r.w : r.h);
    const int nx = std::min(std::max(int(std::ceil(fpx * 0.5f)), 1), 4);
    const int ny = std::min(std::max(int(std::ceil(fpy * 0.5f)), 1), 4);
    for (int y = 0; y < winH; ++y)
        for (int x = 0; x < winW; ++x) {
            uint8_t* o = &out[(size_t(y) * winW + x) * 4];
            const float u = (float(x) + 0.5f - r.x) / r.w, v = (float(y) + 0.5f - r.y) / r.h;
            float c[3] = {0, 0, 0};
            if (!(u < 0.0f || u > 1.0f || v < 0.0f || v > 1.0f)) {
                float st[2];
                if (orient == 90) { st[0] = 1.0f - v; st[1] = 1.0f - u; }
                else if (orient == 180) { st[0] = 1.0f - u; st[1] = v; }
                else if (orient == 270) { st[0] = v; st[1] = u; }
                else { st[0] = u; st[1] = 1.0f - v; }
                const float spx = st[0] * float(s.w), spy = st[1] * float(s.h);
                for (int j = 0; j < ny; ++j)
                    for (int i = 0; i < nx; ++i) {
                        const float ox = (float(i) + 0.5f) / float(nx) - 0.5f;
                        const float oy = (float(j) + 0.5f) / float(ny) - 0.5f;
                        float t[3];
                        bilinearTap(s, spx + ox * fpx, spy + oy * fpy, t);
                        for (int k = 0; k < 3; ++k) c[k] += t[k];
                    }
                for (int k = 0; k < 3; ++k) c[k] /= float(nx * ny);
            }
            for (int k = 0; k < 3; ++k)
                o[k] = uint8_t(std::lround(std::min(std::max(c[k], 0.0f), 1.0f) * 255.0f));
        }
    return out;
}

struct Gl {
    GLuint prog = 0;
    GLint srcSize = -1, rect = -1, orient = -1, cropOn = -1, cropRect = -1, cropOut = -1, cropZoom = -1,
          cropCos = -1, cropSin = -1, zebraOn = -1, zebraThr = -1, zebraPer = -1, zebraAlpha = -1, filter = -1;
};

std::vector<uint8_t> runGpu(const Gl& g, const Img& s, int orient, int winW, int winH, const Rect& r, int filter) {
    GLuint src = 0;
    glGenTextures(1, &src);
    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_2D, src);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);  // the white-window pin
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA32F, s.w, s.h, 0, GL_RGBA, GL_FLOAT, s.rgba.data());
    GLuint dst = 0, fbo = 0;
    glActiveTexture(GL_TEXTURE0);
    glGenTextures(1, &dst);
    glBindTexture(GL_TEXTURE_2D, dst);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, winW, winH, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
    glGenFramebuffers(1, &fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, dst, 0);
    glViewport(0, 0, winW, winH);
    glUseProgram(g.prog);
    glUniform2i(g.srcSize, s.w, s.h);
    glUniform4f(g.rect, r.x, r.y, r.w, r.h);
    glUniform1i(g.orient, orient);
    glUniform1i(g.cropOn, 0);
    glUniform4f(g.cropRect, 0.0f, 0.0f, 1.0f, 1.0f);
    glUniform2f(g.cropOut, r.w, r.h);
    glUniform1f(g.cropZoom, 1.0f);
    glUniform1f(g.cropCos, 1.0f);
    glUniform1f(g.cropSin, 0.0f);
    glUniform1i(g.zebraOn, 0);
    glUniform1i(g.zebraThr, 253);
    glUniform1i(g.zebraPer, 8);
    glUniform1f(g.zebraAlpha, 0.78f);
    glUniform1i(g.filter, filter);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    std::vector<uint8_t> out(size_t(winW) * winH * 4);
    glReadPixels(0, 0, winW, winH, GL_RGBA, GL_UNSIGNED_BYTE, out.data());
    glDeleteFramebuffers(1, &fbo);
    glDeleteTextures(1, &dst);
    glDeleteTextures(1, &src);
    return out;
}

int maxDiff(const std::vector<uint8_t>& a, const std::vector<uint8_t>& b, long* count) {
    int m = 0;
    long n = 0;
    for (size_t i = 0; i < a.size(); ++i) {
        if ((i & 3) == 3) continue;
        const int d = std::abs(int(a[i]) - int(b[i]));
        if (d > 0) ++n;
        m = std::max(m, d);
    }
    if (count) *count = n;
    return m;
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 2) { std::fprintf(stderr, "usage: window_filter_gpu <shader dir>\n"); return 2; }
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
    const GLuint fs = compile(GL_FRAGMENT_SHADER, toDesktop(readFile(dir + "/window.glsl")), "window");
    if (!vs || !fs) return 2;
    Gl g;
    g.prog = glCreateProgram();
    glAttachShader(g.prog, vs);
    glAttachShader(g.prog, fs);
    glLinkProgram(g.prog);
    GLint ok = 0;
    glGetProgramiv(g.prog, GL_LINK_STATUS, &ok);
    if (!ok) { std::fprintf(stderr, "link window failed\n"); return 2; }
    GLuint vao = 0;
    glGenVertexArrays(1, &vao);
    glBindVertexArray(vao);
    // Locations exactly as GlesPreviewSession looks them up (its all-uniforms guard).
    g.srcSize = glGetUniformLocation(g.prog, "uSrcSize");
    g.rect = glGetUniformLocation(g.prog, "uRect");
    g.orient = glGetUniformLocation(g.prog, "uOrientation");
    g.cropOn = glGetUniformLocation(g.prog, "uCropOn");
    g.cropRect = glGetUniformLocation(g.prog, "uCropRect");
    g.cropOut = glGetUniformLocation(g.prog, "uCropOut");
    g.cropZoom = glGetUniformLocation(g.prog, "uCropZoom");
    g.cropCos = glGetUniformLocation(g.prog, "uCropCos");
    g.cropSin = glGetUniformLocation(g.prog, "uCropSin");
    g.zebraOn = glGetUniformLocation(g.prog, "uZebraOn");
    g.zebraThr = glGetUniformLocation(g.prog, "uZebraThreshold");
    g.zebraPer = glGetUniformLocation(g.prog, "uZebraPeriod");
    g.zebraAlpha = glGetUniformLocation(g.prog, "uZebraAlpha");
    g.filter = glGetUniformLocation(g.prog, "uFilter");
    const GLint srcLoc = glGetUniformLocation(g.prog, "uSrc");
    if (srcLoc < 0 || g.srcSize < 0 || g.rect < 0 || g.orient < 0 || g.cropOn < 0 || g.cropRect < 0 ||
        g.cropOut < 0 || g.cropZoom < 0 || g.cropCos < 0 || g.cropSin < 0 || g.zebraOn < 0 || g.zebraThr < 0 ||
        g.zebraPer < 0 || g.zebraAlpha < 0 || g.filter < 0) {
        std::fprintf(stderr, "a uniform GlesPreviewSession sets is missing from the shipped window shader\n");
        return 2;
    }
    glUseProgram(g.prog);
    glUniform1i(srcLoc, 1);  // GL_TEXTURE1, like the session

    bool pass = true;
    // 1. Parity with the documented filter. The owner's box is ~1432x802 (1440-wide screen minus the border).
    struct Case { const char* name; int kind, srcW, srcH, orient, winW, winH; };
    const Case cases[] = {
        {"paused tier 960x540 magnified", 0, 960, 540, 0, 1432, 802},
        {"full-res 1920x1080 minified 1.34x", 0, 1920, 1080, 0, 1432, 802},
        {"4K 3840x2160 minified 2.7x (tap grid)", 0, 3840, 2160, 0, 1432, 802},
        {"portrait sensor 540x960, fold 90", 0, 540, 960, 90, 1432, 802},
        {"fold 270, odd dims 721x403", 0, 721, 403, 270, 802, 1432},
    };
    for (const Case& c : cases) {
        const Img s = scene(c.kind, c.srcW, c.srcH);
        const Rect r = fitRect(c.srcW, c.srcH, c.orient, c.winW, c.winH);
        const std::vector<uint8_t> ref = reference(s, c.orient, c.winW, c.winH, r);
        const std::vector<uint8_t> gpu = runGpu(g, s, c.orient, c.winW, c.winH, r, 1);
        const GLenum err = glGetError();
        long n = 0;
        const int d = maxDiff(gpu, ref, &n);
        const bool ok1 = err == GL_NO_ERROR && d <= 1;
        std::printf("%-42s window filter vs reference: max %d LSB (%ld codes differ)%s %s\n", c.name, d, n,
                    err != GL_NO_ERROR ? " GL ERROR" : "", ok1 ? "ok" : "FAIL");
        pass = pass && ok1;
    }

    // 2. It really filters: a 1-px grating minified 2.7x averages toward 0.5 (NEAREST reads pure 0/1).
    {
        const Img s = scene(1, 3840, 2160);
        const Rect r = fitRect(3840, 2160, 0, 1432, 802);
        const std::vector<uint8_t> f = runGpu(g, s, 0, 1432, 802, r, 1);
        const std::vector<uint8_t> nn = runGpu(g, s, 0, 1432, 802, r, 0);
        int devF = 0, devN = 0;
        for (int y = 8; y < 802 - 8; ++y)
            for (int x = 8; x < 1432 - 8; ++x) {
                devF = std::max(devF, std::abs(int(f[(size_t(y) * 1432 + x) * 4]) - 128));
                devN = std::max(devN, std::abs(int(nn[(size_t(y) * 1432 + x) * 4]) - 128));
            }
        const bool ok2 = devF <= 51 && devN >= 115;
        std::printf("1-px grating minified 2.7x: filtered max |v - mean| %d codes, NEAREST %d codes %s\n", devF, devN,
                    ok2 ? "ok" : "FAIL");
        pass = pass && ok2;
    }

    // 3. Liveness: the legacy NEAREST read (the stats draw's uFilter 0) is far from the reference on thin lines.
    {
        const Img s = scene(0, 960, 540);
        const Rect r = fitRect(960, 540, 0, 1432, 802);
        const std::vector<uint8_t> ref = reference(s, 0, 1432, 802, r);
        const std::vector<uint8_t> nn = runGpu(g, s, 0, 1432, 802, r, 0);
        long n = 0;
        const int d = maxDiff(nn, ref, &n);
        const bool ok3 = d >= 64;
        std::printf("liveness: NEAREST (uFilter 0) vs filter reference max %d LSB (%ld codes differ) %s\n", d, n,
                    ok3 ? "ok" : "FAIL (the harness cannot tell NEAREST from the filter)");
        pass = pass && ok3;
    }
    std::printf(pass ? "PASS\n" : "FAIL\n");
    return pass ? 0 : 1;
}
