// WP 1.2: the native layered composite. See TimelineCompositor.h for the
// contract and CompositorShaders.h for the per-pass math.

#include "TimelineCompositor.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>

#include "CompositorShaders.h"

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

    Target* targets[5] = {&accum_[0], &accum_[1], &layerA_, &layerB_, &layerMix_};
    for (Target* t : targets) {
        glGenTextures(1, &t->tex);
        glBindTexture(GL_TEXTURE_2D, t->tex);
        glTexStorage2D(GL_TEXTURE_2D, 1, accumFormat, canvasW, canvasH);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glGenFramebuffers(1, &t->fbo);
        glBindFramebuffer(GL_FRAMEBUFFER, t->fbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t->tex, 0);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
            return fail(float32_ ? "RGBA32F target incomplete" : "RGBA16F target incomplete");
        }
    }
    glBindFramebuffer(GL_FRAMEBUFFER, 0);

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

Result<void> TimelineCompositor::drawTransition(const TransitionDesc& d) {
    Result<void> r = makeCurrent();
    if (!r) return r;
    if (!begun_) return fail("drawTransition before begin");
    if (d.type != static_cast<int>(TransitionKind::Crossfade)) {
        return Result<void>::fail(ErrorCode::Unsupported, "transition type not implemented (WP 2.2)");
    }
    if (d.aSlot >= 0 && !(r = checkSlot(d.aSlot, d.aPl, "transition A"))) return r;
    if (d.bSlot >= 0 && !(r = checkSlot(d.bSlot, d.bPl, "transition B"))) return r;
    if (!(r = sampleInto(layerA_, d.aSlot, d.aSlot >= 0 ? &d.aPl : nullptr))) return r;
    if (!(r = sampleInto(layerB_, d.bSlot, d.bSlot >= 0 ? &d.bPl : nullptr))) return r;
    if (!(r = mixInto(layerMix_, layerA_, layerB_, d.type, d.p))) return r;
    return composite(layerMix_, d.opacity, d.mode);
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
