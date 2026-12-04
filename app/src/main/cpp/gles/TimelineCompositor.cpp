// WP 1.2: the native layered composite. See TimelineCompositor.h for the
// contract and CompositorShaders.h for the per-pass math. WP 2.2: the
// transition catalog (TransitionShaders.h; CPU twin data/timeline/TransitionRef.kt).

#include "TimelineCompositor.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>

#include "CompositorShaders.h"
#include "TransitionShaders.h"

namespace rc {

namespace {

using rawedit::ErrorCode;

bool hasExtension(const char* list, const char* name) {
    if (list == nullptr) return false;
    const std::string all(list);
    const std::string token(name);
    size_t pos = 0;
    while ((pos = all.find(token, pos)) != std::string::npos) {
        const bool startOk = pos == 0 || all[pos - 1] == ' ';
        const size_t end = pos + token.size();
        const bool endOk = end == all.size() || all[end] == ' ';
        if (startOk && endOk) return true;
        pos = end;
    }
    return false;
}

GLuint compile(GLenum type, const char* src, const char* stage, std::string* detail) {
    GLuint id = glCreateShader(type);
    if (id == 0) {
        *detail = std::string("glCreateShader ") + stage;
        return 0;
    }
    glShaderSource(id, 1, &src, nullptr);
    glCompileShader(id);
    GLint ok = GL_FALSE;
    glGetShaderiv(id, GL_COMPILE_STATUS, &ok);
    if (ok != GL_TRUE) {
        char log[512] = {0};
        GLsizei len = 0;
        glGetShaderInfoLog(id, sizeof(log) - 1, &len, log);
        *detail = std::string(stage) + "-compile: " + log;
        glDeleteShader(id);
        return 0;
    }
    return id;
}

GLuint link(const char* vs, const char* fs, const char* stage, std::string* detail) {
    GLuint v = compile(GL_VERTEX_SHADER, vs, stage, detail);
    if (v == 0) return 0;
    GLuint f = compile(GL_FRAGMENT_SHADER, fs, stage, detail);
    if (f == 0) {
        glDeleteShader(v);
        return 0;
    }
    GLuint p = glCreateProgram();
    if (p != 0) {
        glAttachShader(p, v);
        glAttachShader(p, f);
        glLinkProgram(p);
        GLint ok = GL_FALSE;
        glGetProgramiv(p, GL_LINK_STATUS, &ok);
        if (ok != GL_TRUE) {
            char log[512] = {0};
            GLsizei len = 0;
            glGetProgramInfoLog(p, sizeof(log) - 1, &len, log);
            *detail = std::string(stage) + "-link: " + log;
            glDeleteProgram(p);
            p = 0;
        }
    } else {
        *detail = std::string("glCreateProgram ") + stage;
    }
    glDeleteShader(v);
    glDeleteShader(f);
    return p;
}

// TransformMath.pixelSpan: the whole-pixel index span [lo, hi) covers inside 0 until size.
void pixelSpan(float lo, float hi, int size, int* first, int* last) {
    *first = std::max(0, static_cast<int>(std::floor(static_cast<double>(lo))));
    *last = std::min(size - 1, static_cast<int>(std::ceil(static_cast<double>(hi))) - 1);
}

Result<void> fail(std::string detail) { return Result<void>::fail(ErrorCode::IoError, std::move(detail)); }

// ---- WP 2.2 catalog helpers (TransitionRef.kt mirrors every number) ----

// The motion / edge direction of a directional kind (y down); (0, 0) otherwise.
void directionOf(TransitionKind k, float* dx, float* dy) {
    *dx = 0.0f;
    *dy = 0.0f;
    switch (k) {
        case TransitionKind::WipeLeft: case TransitionKind::PushLeft: case TransitionKind::WhipPanLeft:
            *dx = -1.0f; break;
        case TransitionKind::WipeRight: case TransitionKind::PushRight: case TransitionKind::WhipPanRight:
            *dx = 1.0f; break;
        case TransitionKind::WipeUp: case TransitionKind::PushUp: *dy = -1.0f; break;
        case TransitionKind::WipeDown: case TransitionKind::PushDown: *dy = 1.0f; break;
        default: break;
    }
}

// EasingMath SMOOTH / EASE_IN_OUT (TimelineTransition.kt), on 0..1.
double smoothCurve(double x) { return 3.0 * x * x - 2.0 * x * x * x; }
double easeInOut(double x) {
    if (x < 0.5) return 4.0 * x * x * x;
    const double u = -2.0 * x + 2.0;
    return 1.0 - u * u * u / 2.0;
}

// The pyramid level pick: L = log2(max(r, 1) / r0), r0 = 1 px, clamped to the
// 5 levels; level 0 = the unblurred side. k1 == k0 when w == 0.
struct LevelPick {
    int k0;
    int k1;
    float w;
};
LevelPick pickLevel(double radiusPx, int levels) {
    double l = std::log2(std::max(radiusPx, 1.0) / 1.0);
    l = std::min(std::max(l, 0.0), static_cast<double>(levels));
    const int k0 = static_cast<int>(std::floor(l));
    const double w = l - k0;
    if (k0 >= levels || w <= 0.0) return {k0, k0, 0.0f};
    return {k0, k0 + 1, static_cast<float>(w)};
}

// [pl] seen from a canvas shifted by (tx, ty) output pixels: source(x) = pl(x + t).
Placement shifted(const Placement& pl, float tx, float ty) {
    Placement o = pl;
    o.canvasToSource[2] = pl.canvasToSource[0] * tx + pl.canvasToSource[1] * ty + pl.canvasToSource[2];
    o.canvasToSource[5] = pl.canvasToSource[3] * tx + pl.canvasToSource[4] * ty + pl.canvasToSource[5];
    return o;
}

}  // namespace

Result<std::unique_ptr<TimelineCompositor>> TimelineCompositor::create(int canvasW, int canvasH, int maxSlots,
                                                                       bool preferFloat32) {
    using R = Result<std::unique_ptr<TimelineCompositor>>;
    if (canvasW <= 0 || canvasH <= 0 || maxSlots <= 0) {
        return R::fail(ErrorCode::Unsupported, "bad canvas/slot count");
    }
    std::unique_ptr<TimelineCompositor> c(new TimelineCompositor());
    Result<void> r = c->init(canvasW, canvasH, maxSlots, preferFloat32);
    if (!r) return R::fail(r.code, r.detail);
    return R::ok(std::move(c));
}

Result<void> TimelineCompositor::glStep(const char* op) {
    const GLenum err = glGetError();
    if (err == GL_NO_ERROR) return Result<void>::ok();
    char buf[96];
    snprintf(buf, sizeof(buf), "%s: gl error 0x%04x", op, static_cast<unsigned>(err));
    return fail(buf);
}

Result<void> TimelineCompositor::init(int canvasW, int canvasH, int maxSlots, bool preferFloat32) {
    std::string detail;
    if (!egl_.open(&detail)) return fail("egl: " + detail);
    canvasW_ = canvasW;
    canvasH_ = canvasH;

    GLint major = 0, minor = 0;
    glGetIntegerv(GL_MAJOR_VERSION, &major);
    glGetIntegerv(GL_MINOR_VERSION, &minor);
    if (major < 3 || (major == 3 && minor < 1)) return fail("needs GLES 3.1 (fragment SSBO store)");
    GLint fragSsbo = 0;
    glGetIntegerv(GL_MAX_FRAGMENT_SHADER_STORAGE_BLOCKS, &fragSsbo);
    if (fragSsbo < 1) return fail("no fragment shader storage blocks");
    GLint maxTex = 0;
    glGetIntegerv(GL_MAX_TEXTURE_SIZE, &maxTex);
    if (canvasW > maxTex || canvasH > maxTex) return fail("canvas exceeds GL_MAX_TEXTURE_SIZE");

    const char* ext = reinterpret_cast<const char*>(glGetString(GL_EXTENSIONS));
    const bool floatOk = hasExtension(ext, "GL_EXT_color_buffer_float");
    const bool halfOk = floatOk || hasExtension(ext, "GL_EXT_color_buffer_half_float") || minor >= 2 || major > 3;
    if (preferFloat32 && floatOk) {
        float32_ = true;
    } else if (halfOk) {
        float32_ = false;
    } else {
        return fail("no float color attachment (EXT_color_buffer_float / half_float)");
    }
    const GLenum accumFormat = float32_ ? GL_RGBA32F : GL_RGBA16F;

    layer_.id = link(kCompositorVertex300, kLayerSampleFs, "layer", &detail);
    transition_.id = layer_.id ? link(kCompositorVertex300, kTransitionFs, "transition", &detail) : 0;
    blend_.id = transition_.id ? link(kCompositorVertex300, kBlendFs, "blend", &detail) : 0;
    store_.id = blend_.id ? link(kCompositorVertex310, kStoreFs, "store", &detail) : 0;
    if (store_.id == 0) return fail(detail);
    layer_.uSrc = glGetUniformLocation(layer_.id, "uSrc");
    layer_.uM = glGetUniformLocation(layer_.id, "uM");
    layer_.uClip = glGetUniformLocation(layer_.id, "uClip");
    layer_.uSpan = glGetUniformLocation(layer_.id, "uSpan");
    layer_.uBlack = glGetUniformLocation(layer_.id, "uBlack");
    transition_.uA = glGetUniformLocation(transition_.id, "uA");
    transition_.uB = glGetUniformLocation(transition_.id, "uB");
    transition_.uType = glGetUniformLocation(transition_.id, "uType");
    transition_.uP = glGetUniformLocation(transition_.id, "uP");
    blend_.uLayer = glGetUniformLocation(blend_.id, "uLayer");
    blend_.uBackdrop = glGetUniformLocation(blend_.id, "uBackdrop");
    blend_.uOpacity = glGetUniformLocation(blend_.id, "uOpacity");
    blend_.uMode = glGetUniformLocation(blend_.id, "uMode");
    store_.uAccum = glGetUniformLocation(store_.id, "uAccum");
    store_.uSize = glGetUniformLocation(store_.id, "uSize");

    targetFormat_ = accumFormat;
    Target* targets[5] = {&accum_[0], &accum_[1], &layerA_, &layerB_, &layerMix_};
    for (Target* t : targets) {
        Result<void> tr = makeTarget(t, canvasW, canvasH);
        if (!tr) return tr;
    }

    slots_.assign(static_cast<size_t>(maxSlots), Slot{});
    glGenVertexArrays(1, &vao_);
    glGenBuffers(1, &unpackPbo_);
    glGenBuffers(1, &storeBuf_);
    glBindBuffer(GL_SHADER_STORAGE_BUFFER, storeBuf_);
    glBufferData(GL_SHADER_STORAGE_BUFFER,
                 static_cast<GLsizeiptr>(canvasW) * canvasH * 2 * sizeof(uint32_t), nullptr, GL_DYNAMIC_READ);
    glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
    glDisable(GL_BLEND);
    glDisable(GL_DEPTH_TEST);
    glDisable(GL_SCISSOR_TEST);
    return glStep("init");
}

Result<void> TimelineCompositor::makeTarget(Target* t, int w, int h) {
    glGenTextures(1, &t->tex);
    glBindTexture(GL_TEXTURE_2D, t->tex);
    glTexStorage2D(GL_TEXTURE_2D, 1, targetFormat_, w, h);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glGenFramebuffers(1, &t->fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, t->fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t->tex, 0);
    const bool complete = glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    if (!complete) return fail(float32_ ? "RGBA32F target incomplete" : "RGBA16F target incomplete");
    return Result<void>::ok();
}

Result<void> TimelineCompositor::makeCurrent() {
    if (egl_.display == EGL_NO_DISPLAY) return fail("compositor closed");
    if (eglGetCurrentContext() == egl_.context) return Result<void>::ok();
    if (!eglMakeCurrent(egl_.display, egl_.surface, egl_.surface, egl_.context)) {
        return fail("eglMakeCurrent");
    }
    return Result<void>::ok();
}

Result<void> TimelineCompositor::upload(int slot, const uint16_t* rgb, int w, int h) {
    Result<void> r = makeCurrent();
    if (!r) return r;
    if (slot < 0 || slot >= static_cast<int>(slots_.size())) return fail("upload: bad slot");
    if (rgb == nullptr || w <= 0 || h <= 0) return fail("upload: empty frame");
    Slot& s = slots_[static_cast<size_t>(slot)];
    if (s.tex == 0 || s.w != w || s.h != h) {
        if (s.tex != 0) glDeleteTextures(1, &s.tex);
        glGenTextures(1, &s.tex);
        glBindTexture(GL_TEXTURE_2D, s.tex);
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGB16UI, w, h);
        // Integer textures are only complete with NEAREST; the shader filters by hand anyway.
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        s.w = w;
        s.h = h;
    }
    const size_t bytes = static_cast<size_t>(w) * h * 3 * sizeof(uint16_t);
    glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpackPbo_);
    glBufferData(GL_PIXEL_UNPACK_BUFFER, static_cast<GLsizeiptr>(bytes), nullptr, GL_STREAM_DRAW);
    void* mapped = glMapBufferRange(GL_PIXEL_UNPACK_BUFFER, 0, static_cast<GLsizeiptr>(bytes),
                                    GL_MAP_WRITE_BIT | GL_MAP_INVALIDATE_BUFFER_BIT);
    if (mapped == nullptr) {
        glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
        return fail("upload: glMapBufferRange returned null");
    }
    std::memcpy(mapped, rgb, bytes);
    glUnmapBuffer(GL_PIXEL_UNPACK_BUFFER);
    glBindTexture(GL_TEXTURE_2D, s.tex);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 2);
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGB_INTEGER, GL_UNSIGNED_SHORT, nullptr);
    glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
    return glStep("upload");
}

Result<void> TimelineCompositor::begin(const float bgLinear[3]) {
    Result<void> r = makeCurrent();
    if (!r) return r;
    cur_ = 0;
    glBindFramebuffer(GL_FRAMEBUFFER, accum_[cur_].fbo);
    glViewport(0, 0, canvasW_, canvasH_);
    glClearColor(bgLinear[0], bgLinear[1], bgLinear[2], 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);
    begun_ = true;
    return glStep("begin");
}

Result<void> TimelineCompositor::checkSlot(int slot, const Placement& pl, const char* what) const {
    if (slot < 0 || slot >= static_cast<int>(slots_.size())) return fail(std::string(what) + ": bad slot");
    const Slot& s = slots_[static_cast<size_t>(slot)];
    if (s.tex == 0) return fail(std::string(what) + ": slot not uploaded");
    if (pl.srcW != s.w || pl.srcH != s.h) {
        return fail(std::string(what) + ": placement made for another frame size");
    }
    return Result<void>::ok();
}

Result<void> TimelineCompositor::sampleInto(const Target& dst, int slot, const Placement* pl) {
    glBindFramebuffer(GL_FRAMEBUFFER, dst.fbo);
    glViewport(0, 0, canvasW_, canvasH_);
    glUseProgram(layer_.id);
    glBindVertexArray(vao_);
    if (pl == nullptr) {
        glUniform1i(layer_.uBlack, 1);
    } else {
        const Slot& s = slots_[static_cast<size_t>(slot)];
        int x0, x1, y0, y1;
        pixelSpan(pl->clipL, pl->clipR, s.w, &x0, &x1);
        pixelSpan(pl->clipT, pl->clipB, s.h, &y0, &y1);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, s.tex);
        glUniform1i(layer_.uSrc, 0);
        glUniform1i(layer_.uBlack, 0);
        glUniformMatrix3fv(layer_.uM, 1, GL_TRUE, pl->canvasToSource);
        glUniform4f(layer_.uClip, pl->clipL, pl->clipT, pl->clipR, pl->clipB);
        glUniform4i(layer_.uSpan, x0, y0, x1, y1);
    }
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    return glStep("sample");
}

Result<void> TimelineCompositor::mixInto(const Target& dst, const Target& a, const Target& b, int type, float p) {
    glBindFramebuffer(GL_FRAMEBUFFER, dst.fbo);
    glViewport(0, 0, canvasW_, canvasH_);
    glUseProgram(transition_.id);
    glBindVertexArray(vao_);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, a.tex);
    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_2D, b.tex);
    glUniform1i(transition_.uA, 0);
    glUniform1i(transition_.uB, 1);
    glUniform1i(transition_.uType, type);
    glUniform1f(transition_.uP, p);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    return glStep("transition");
}

Result<void> TimelineCompositor::composite(const Target& layer, float opacity, BlendMode mode) {
    const int mi = static_cast<int>(mode);
    if (mi < 0 || mi > static_cast<int>(BlendMode::Luminosity)) return fail("unknown blend mode");
    const int next = 1 - cur_;
    glBindFramebuffer(GL_FRAMEBUFFER, accum_[next].fbo);
    glViewport(0, 0, canvasW_, canvasH_);
    glUseProgram(blend_.id);
    glBindVertexArray(vao_);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, layer.tex);
    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_2D, accum_[cur_].tex);
    glUniform1i(blend_.uLayer, 0);
    glUniform1i(blend_.uBackdrop, 1);
    glUniform1f(blend_.uOpacity, std::min(1.0f, std::max(0.0f, opacity)));
    glUniform1i(blend_.uMode, mi);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    cur_ = next;
    return glStep("blend");
}

Result<void> TimelineCompositor::drawLayer(const LayerDesc& d) {
    Result<void> r = makeCurrent();
    if (!r) return r;
    if (!begun_) return fail("drawLayer before begin");
    r = checkSlot(d.slot, d.pl, "drawLayer");
    if (!r) return r;
    r = sampleInto(layerA_, d.slot, &d.pl);
    if (!r) return r;
    return composite(layerA_, d.opacity, d.mode);
}

Result<const TimelineCompositor::CatalogProg*> TimelineCompositor::catalog(int which) {
    using R = Result<const CatalogProg*>;
    if (which < 0 || which >= kProgCount) return R::fail(ErrorCode::Unsupported, "unknown transition program");
    CatalogProg& c = catalog_[which];
    if (c.id != 0) return R::ok(&c);
    static const char* const kSources[kProgCount] = {
        kTransitionMixFs, kTransitionMaskFs, kTransitionPushFs,
        kTransitionWhipFs, kTransitionBlurDownFs, kTransitionBlurResolveFs,
    };
    static const char* const kNames[kProgCount] = {
        "transition-mix", "transition-mask", "transition-push",
        "transition-whip", "transition-blur-down", "transition-blur-resolve",
    };
    std::string detail;
    const GLuint id = link(kCompositorVertex300, kSources[which], kNames[which], &detail);
    if (id == 0) return R::fail(ErrorCode::IoError, detail);
    c.id = id;
    c.uA = glGetUniformLocation(id, "uA");
    c.uB = glGetUniformLocation(id, "uB");
    c.uType = glGetUniformLocation(id, "uType");
    c.uP = glGetUniformLocation(id, "uP");
    c.uSize = glGetUniformLocation(id, "uSize");
    c.uLogSpace = glGetUniformLocation(id, "uLogSpace");
    c.uIntensity = glGetUniformLocation(id, "uIntensity");
    c.uSoft = glGetUniformLocation(id, "uSoft");
    c.uDir = glGetUniformLocation(id, "uDir");
    c.uAspect = glGetUniformLocation(id, "uAspect");
    c.uLumaFromB = glGetUniformLocation(id, "uLumaFromB");
    c.uInvert = glGetUniformLocation(id, "uInvert");
    c.uQ = glGetUniformLocation(id, "uQ");
    c.uLen = glGetUniformLocation(id, "uLen");
    c.uSrc = glGetUniformLocation(id, "uSrc");
    c.uSrcSize = glGetUniformLocation(id, "uSrcSize");
    c.uRatio = glGetUniformLocation(id, "uRatio");
    c.uL0 = glGetUniformLocation(id, "uL0");
    c.uL1 = glGetUniformLocation(id, "uL1");
    c.uSize0 = glGetUniformLocation(id, "uSize0");
    c.uSize1 = glGetUniformLocation(id, "uSize1");
    c.uScale0 = glGetUniformLocation(id, "uScale0");
    c.uScale1 = glGetUniformLocation(id, "uScale1");
    c.uW = glGetUniformLocation(id, "uW");
    return R::ok(&c);
}

Result<void> TimelineCompositor::catalogPass(int which, const Target& dst, const Target& a, const Target& b,
                                             const TransitionDesc& d, float p, float q, float len) {
    auto pr = catalog(which);
    if (!pr) return Result<void>::fail(pr.code, pr.detail);
    const CatalogProg& c = **pr.value;
    float dx, dy;
    directionOf(static_cast<TransitionKind>(d.type), &dx, &dy);
    glBindFramebuffer(GL_FRAMEBUFFER, dst.fbo);
    glViewport(0, 0, canvasW_, canvasH_);
    glUseProgram(c.id);
    glBindVertexArray(vao_);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, a.tex);
    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_2D, b.tex);
    glUniform1i(c.uA, 0);
    glUniform1i(c.uB, 1);
    glUniform1i(c.uType, d.type);
    glUniform1f(c.uP, p);
    glUniform2i(c.uSize, canvasW_, canvasH_);
    glUniform1i(c.uLogSpace, d.params.logSpace ? 1 : 0);
    glUniform1f(c.uIntensity, d.params.intensity);
    glUniform1f(c.uSoft, d.params.softness);
    glUniform2f(c.uDir, dx, dy);
    glUniform1f(c.uAspect, static_cast<float>(canvasW_) / static_cast<float>(canvasH_));
    glUniform1i(c.uLumaFromB, d.params.lumaFromIncoming ? 1 : 0);
    glUniform1i(c.uInvert, d.params.invert ? 1 : 0);
    glUniform1f(c.uQ, q);
    glUniform1f(c.uLen, len);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    return glStep("transition catalog");
}

Result<void> TimelineCompositor::ensurePyramid() {
    if (pyramid_[0].t.tex != 0) return Result<void>::ok();
    int w = canvasW_;
    int h = canvasH_;
    for (Level& lv : pyramid_) {
        w = std::max(1, (w + 1) / 2);
        h = std::max(1, (h + 1) / 2);
        Result<void> r = makeTarget(&lv.t, w, h);
        if (!r) return r;
        lv.w = w;
        lv.h = h;
    }
    return glStep("pyramid");
}

// BLUR_DISSOLVE: [src] (a sampled side, canvas sized) blurred by [radiusPx]
// into [dst]: the 13-tap levels up to the pick's k1, then the level blend.
Result<void> TimelineCompositor::blurInto(const Target& dst, const Target& src, float radiusPx) {
    const LevelPick pick = pickLevel(radiusPx, kBlurLevels);
    if (pick.k1 > 0) {
        Result<void> r = ensurePyramid();
        if (!r) return r;
        auto down = catalog(kProgBlurDown);
        if (!down) return Result<void>::fail(down.code, down.detail);
        const CatalogProg& c = **down.value;
        glUseProgram(c.id);
        glBindVertexArray(vao_);
        for (int k = 1; k <= pick.k1; ++k) {
            const Level& lv = pyramid_[k - 1];
            const GLuint from = k == 1 ? src.tex : pyramid_[k - 2].t.tex;
            const int fw = k == 1 ? canvasW_ : pyramid_[k - 2].w;
            const int fh = k == 1 ? canvasH_ : pyramid_[k - 2].h;
            glBindFramebuffer(GL_FRAMEBUFFER, lv.t.fbo);
            glViewport(0, 0, lv.w, lv.h);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, from);
            glUniform1i(c.uSrc, 0);
            glUniform2i(c.uSrcSize, fw, fh);
            glUniform2f(c.uRatio, static_cast<float>(fw) / lv.w, static_cast<float>(fh) / lv.h);
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        }
        if (!(r = glStep("blur down"))) return r;
    }
    auto res = catalog(kProgBlurResolve);
    if (!res) return Result<void>::fail(res.code, res.detail);
    const CatalogProg& c = **res.value;
    auto level = [&](int k, GLuint* tex, int* w, int* h) {
        if (k == 0) {
            *tex = src.tex;
            *w = canvasW_;
            *h = canvasH_;
        } else {
            *tex = pyramid_[k - 1].t.tex;
            *w = pyramid_[k - 1].w;
            *h = pyramid_[k - 1].h;
        }
    };
    GLuint t0, t1;
    int w0, h0, w1, h1;
    level(pick.k0, &t0, &w0, &h0);
    level(pick.k1, &t1, &w1, &h1);
    glBindFramebuffer(GL_FRAMEBUFFER, dst.fbo);
    glViewport(0, 0, canvasW_, canvasH_);
    glUseProgram(c.id);
    glBindVertexArray(vao_);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, t0);
    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_2D, t1);
    glUniform1i(c.uL0, 0);
    glUniform1i(c.uL1, 1);
    glUniform2i(c.uSize0, w0, h0);
    glUniform2i(c.uSize1, w1, h1);
    glUniform2f(c.uScale0, static_cast<float>(w0) / canvasW_, static_cast<float>(h0) / canvasH_);
    glUniform2f(c.uScale1, static_cast<float>(w1) / canvasW_, static_cast<float>(h1) / canvasH_);
    glUniform1f(c.uW, pick.w);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    return glStep("blur resolve");
}

Result<void> TimelineCompositor::drawTransition(const TransitionDesc& d) {
    Result<void> r = makeCurrent();
    if (!r) return r;
    if (!begun_) return fail("drawTransition before begin");
    if (d.type < 0 || d.type >= kTransitionKindCount) {
        return Result<void>::fail(ErrorCode::Unsupported, "unknown transition type");
    }
    if (d.aSlot >= 0 && !(r = checkSlot(d.aSlot, d.aPl, "transition A"))) return r;
    if (d.bSlot >= 0 && !(r = checkSlot(d.bSlot, d.bPl, "transition B"))) return r;
    const TransitionKind kind = static_cast<TransitionKind>(d.type);
    const float p = std::min(1.0f, std::max(0.0f, d.p));
    const Placement* aPl = d.aSlot >= 0 ? &d.aPl : nullptr;
    const Placement* bPl = d.bSlot >= 0 ? &d.bPl : nullptr;

    switch (kind) {
        case TransitionKind::PushLeft: case TransitionKind::PushRight:
        case TransitionKind::PushUp: case TransitionKind::PushDown: {
            // A moves by dir * p, B follows behind: both sampled through shifted placements.
            float dx, dy;
            directionOf(kind, &dx, &dy);
            const float w = static_cast<float>(canvasW_);
            const float h = static_cast<float>(canvasH_);
            Placement as{}, bs{};
            if (aPl != nullptr) { as = shifted(*aPl, -dx * p * w, -dy * p * h); aPl = &as; }
            if (bPl != nullptr) { bs = shifted(*bPl, dx * (1.0f - p) * w, dy * (1.0f - p) * h); bPl = &bs; }
            if (!(r = sampleInto(layerA_, d.aSlot, aPl))) return r;
            if (!(r = sampleInto(layerB_, d.bSlot, bPl))) return r;
            if (!(r = catalogPass(kProgPush, layerMix_, layerA_, layerB_, d, p, 0.0f, 0.0f))) return r;
            return composite(layerMix_, d.opacity, d.mode);
        }
        case TransitionKind::BlurDissolve: {
            const double maxR = static_cast<double>(d.params.radiusFraction) * canvasH_;
            const float rA = static_cast<float>(maxR * smoothCurve(p));
            const float rB = static_cast<float>(maxR * (1.0 - p));
            // A -> layerA_ -> blurred into layerMix_; B reuses layerA_ -> blurred into layerB_;
            // the MIX pass (type 16 = the final crossfade) writes layerA_.
            if (!(r = sampleInto(layerA_, d.aSlot, aPl))) return r;
            if (!(r = blurInto(layerMix_, layerA_, rA))) return r;
            if (!(r = sampleInto(layerA_, d.bSlot, bPl))) return r;
            if (!(r = blurInto(layerB_, layerA_, rB))) return r;
            if (!(r = catalogPass(kProgMix, layerA_, layerMix_, layerB_, d, p, 0.0f, 0.0f))) return r;
            return composite(layerA_, d.opacity, d.mode);
        }
        case TransitionKind::WhipPanLeft: case TransitionKind::WhipPanRight: {
            const float q = static_cast<float>(easeInOut(p));
            const float len = static_cast<float>(d.params.blurLengthFraction * std::sin(3.14159265358979323846 * p));
            if (!(r = sampleInto(layerA_, d.aSlot, aPl))) return r;
            if (!(r = sampleInto(layerB_, d.bSlot, bPl))) return r;
            if (!(r = catalogPass(kProgWhip, layerMix_, layerA_, layerB_, d, p, q, len))) return r;
            return composite(layerMix_, d.opacity, d.mode);
        }
        default: {
            const bool mask = (d.type >= static_cast<int>(TransitionKind::WipeLeft) &&
                               d.type <= static_cast<int>(TransitionKind::WipeDown)) ||
                              (d.type >= static_cast<int>(TransitionKind::IrisOpen) &&
                               d.type <= static_cast<int>(TransitionKind::LumaWipe));
            if (!(r = sampleInto(layerA_, d.aSlot, aPl))) return r;
            if (!(r = sampleInto(layerB_, d.bSlot, bPl))) return r;
            if (!(r = catalogPass(mask ? kProgMask : kProgMix, layerMix_, layerA_, layerB_, d, p, 0.0f, 0.0f))) {
                return r;
            }
            return composite(layerMix_, d.opacity, d.mode);
        }
    }
}

Result<void> TimelineCompositor::drawBlendPair(int aSlot, int bSlot, float w, const Placement& pl, float opacity,
                                               BlendMode mode) {
    Result<void> r = makeCurrent();
    if (!r) return r;
    if (!begun_) return fail("drawBlendPair before begin");
    if (!(r = checkSlot(aSlot, pl, "blend pair A"))) return r;
    if (!(r = checkSlot(bSlot, pl, "blend pair B"))) return r;
    if (!(r = sampleInto(layerA_, aSlot, &pl))) return r;
    if (!(r = sampleInto(layerB_, bSlot, &pl))) return r;
    if (!(r = mixInto(layerMix_, layerA_, layerB_, static_cast<int>(TransitionKind::Crossfade), w))) return r;
    return composite(layerMix_, opacity, mode);
}

Result<void> TimelineCompositor::readWorking16(uint16_t* out) {
    Result<void> r = makeCurrent();
    if (!r) return r;
    if (!begun_) return fail("read before begin");
    if (out == nullptr) return fail("read: null output");
    // The store pass's throwaway color output lands in the idle ping-pong target.
    glBindFramebuffer(GL_FRAMEBUFFER, accum_[1 - cur_].fbo);
    glViewport(0, 0, canvasW_, canvasH_);
    glUseProgram(store_.id);
    glBindVertexArray(vao_);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, accum_[cur_].tex);
    glUniform1i(store_.uAccum, 0);
    glUniform2i(store_.uSize, canvasW_, canvasH_);
    glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, storeBuf_);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    if (!(r = glStep("store"))) return r;
    glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
    const size_t pixels = static_cast<size_t>(canvasW_) * canvasH_;
    glBindBuffer(GL_SHADER_STORAGE_BUFFER, storeBuf_);
    const void* mapped = glMapBufferRange(GL_SHADER_STORAGE_BUFFER, 0,
                                          static_cast<GLsizeiptr>(pixels * 2 * sizeof(uint32_t)), GL_MAP_READ_BIT);
    if (mapped == nullptr) {
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
        return fail("read: glMapBufferRange returned null");
    }
    const uint32_t* px = static_cast<const uint32_t*>(mapped);
    for (size_t i = 0; i < pixels; ++i) {
        const uint32_t rg = px[i * 2];
        out[i * 3 + 0] = static_cast<uint16_t>(rg & 0xFFFFu);
        out[i * 3 + 1] = static_cast<uint16_t>(rg >> 16);
        out[i * 3 + 2] = static_cast<uint16_t>(px[i * 2 + 1] & 0xFFFFu);
    }
    glUnmapBuffer(GL_SHADER_STORAGE_BUFFER);
    glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
    return glStep("read");
}

Result<void> TimelineCompositor::readArgbPreview(uint32_t* out, int w, int h) {
    if (out == nullptr || w <= 0 || h <= 0) return fail("preview: bad output");
    scratch_.resize(static_cast<size_t>(canvasW_) * canvasH_ * 3);
    Result<void> r = readWorking16(scratch_.data());
    if (!r) return r;
    const float step = (1.75f - (-0.25f)) / 65535.0f;
    for (int y = 0; y < h; ++y) {
        const int sy = static_cast<int>(static_cast<long long>(y) * canvasH_ / h);
        for (int x = 0; x < w; ++x) {
            const int sx = static_cast<int>(static_cast<long long>(x) * canvasW_ / w);
            const uint16_t* c = &scratch_[(static_cast<size_t>(sy) * canvasW_ + sx) * 3];
            uint32_t argb = 0xFF000000u;
            for (int ch = 0; ch < 3; ++ch) {
                float di = -0.25f + static_cast<float>(c[ch]) * step;
                di = std::min(1.0f, std::max(0.0f, di));
                argb |= static_cast<uint32_t>(di * 255.0f + 0.5f) << (16 - 8 * ch);
            }
            out[static_cast<size_t>(y) * w + x] = argb;
        }
    }
    return Result<void>::ok();
}

void TimelineCompositor::releaseGl() {
    if (egl_.display == EGL_NO_DISPLAY) return;
    if (!makeCurrent()) return;  // the context is gone with the display; nothing to delete
    for (Slot& s : slots_) {
        if (s.tex != 0) glDeleteTextures(1, &s.tex);
        s = Slot{};
    }
    Target* targets[5] = {&accum_[0], &accum_[1], &layerA_, &layerB_, &layerMix_};
    for (Target* t : targets) {
        if (t->fbo != 0) glDeleteFramebuffers(1, &t->fbo);
        if (t->tex != 0) glDeleteTextures(1, &t->tex);
        *t = Target{};
    }
    for (Level& lv : pyramid_) {
        if (lv.t.fbo != 0) glDeleteFramebuffers(1, &lv.t.fbo);
        if (lv.t.tex != 0) glDeleteTextures(1, &lv.t.tex);
        lv = Level{};
    }
    for (CatalogProg& c : catalog_) {
        if (c.id != 0) glDeleteProgram(c.id);
        c = CatalogProg{};
    }
    if (vao_ != 0) glDeleteVertexArrays(1, &vao_);
    if (unpackPbo_ != 0) glDeleteBuffers(1, &unpackPbo_);
    if (storeBuf_ != 0) glDeleteBuffers(1, &storeBuf_);
    GLuint progs[4] = {layer_.id, transition_.id, blend_.id, store_.id};
    for (GLuint p : progs) {
        if (p != 0) glDeleteProgram(p);
    }
    vao_ = unpackPbo_ = storeBuf_ = 0;
    layer_ = LayerProg{};
    transition_ = TransitionProg{};
    blend_ = BlendProg{};
    store_ = StoreProg{};
}

TimelineCompositor::~TimelineCompositor() {
    releaseGl();
    egl_.release();
}

}  // namespace rc
