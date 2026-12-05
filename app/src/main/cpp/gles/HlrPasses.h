// HlrPasses.h — the GL draw sequence of Recovery = highlight reconstruction on the CFA (highlights round 4,
// 2026-11-30), shared by the device pipeline (GpuDevelopPipeline.cpp, GLES 3) and the desktop GPU harness
// (core/tests/hlr_gpu_parity.cpp, macOS OpenGL 4.1 core), so the host test drives the SAME passes with the SAME
// uniforms the phone does. CPU reference: rawedit::reconstructHighlightsCfa (core/src/Develop.cpp).
//
// Six programs (GlesShaderSources.HLR_QUAD / _BLOCK / _GRID / _CHROMA / _FILL / _DEMOSAIC):
//   QUAD (qw x qh) -> BLOCK (bw x bh, MRT 2) -> GRID (gw x gh, MRT 2) -> CHROMA (gw x gh) -> FILL (w x h, .r)
//   -> DEMOSAIC (w x h, the PRE pass's slot).
// Texture units: the CFA on 0 and the shading map on 3 (bound by the caller, as for PRE); the pass inputs ride
// units 12/13 (kHlrUnitA/B) and FILL's output unit 1.
//
// GL-free on purpose: the caller includes its own GL header (GLES3/gl3.h or OpenGL/gl3.h) BEFORE this file.
#pragma once

#include <cstdint>
#include <string>

#include <rawedit/Develop.h>

namespace gles {

constexpr int kHlrUnitA = 12;
constexpr int kHlrUnitB = 13;

// The PRE uniform set QUAD and FILL share (stage 1 + 2 + the clip flags + WB).
struct HlrPreLocs {
    GLint cfa = -1, size = -1, cell = -1, black = -1, range = -1, hasShading = -1, shading = -1, shadingSize = -1,
          clipUse = -1, clipThr = -1, wb = -1;
};

struct HlrPrograms {
    GLuint quad = 0, block = 0, grid = 0, chroma = 0, fill = 0, demosaic = 0;
    HlrPreLocs q, f;
    GLint qQuads = -1;
    GLint bQuad = -1, bQuads = -1, bRing = -1;
    GLint gS = -1, gW = -1, gBlocks = -1, gBpc = -1;
    GLint cS = -1, cW = -1, cGrid = -1;
    GLint fChroma = -1, fGrid = -1, fCellPx = -1;
    GLint dSrc = -1, dSize = -1, dCell = -1, dWb = -1, dCam = -1, dHasProfile = -1;
};

// The per-resolution targets (RGBA32F, nearest, clamp): quad, block x2 (MRT), grid x2 (MRT), chroma.
struct HlrTargets {
    GLuint quadTex = 0, quadFbo = 0;
    GLuint blockTex[2] = {0, 0}, blockFbo = 0;
    GLuint gridTex[2] = {0, 0}, gridFbo = 0;
    GLuint chromaTex = 0, chromaFbo = 0;
    uint32_t w = 0, h = 0;
    rawedit::HlrGeometry geo;
};

// One frame's inputs (all CPU-computed exactly like the PRE pass's).
struct HlrFrame {
    uint32_t w = 0, h = 0;
    int cell[4] = {0, 1, 1, 2};
    float black[4] = {0, 0, 0, 0}, range[4] = {1, 1, 1, 1};
    bool applyShading = false;
    int shadingW = 1, shadingH = 1;
    float clipThr[3] = {1, 1, 1};
    float wb[3] = {1, 1, 1};
    float cam2rgb[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    bool hasProfile = false;
};

inline void hlrPreLocs(GLuint p, HlrPreLocs& l) {
    l.cfa = glGetUniformLocation(p, "uCfa");
    l.size = glGetUniformLocation(p, "uSize");
    l.cell = glGetUniformLocation(p, "uCell");
    l.black = glGetUniformLocation(p, "uBlack");
    l.range = glGetUniformLocation(p, "uRange");
    l.hasShading = glGetUniformLocation(p, "uHasShading");
    l.shading = glGetUniformLocation(p, "uShading");
    l.shadingSize = glGetUniformLocation(p, "uShadingSize");
    l.clipUse = glGetUniformLocation(p, "uClipUse");
    l.clipThr = glGetUniformLocation(p, "uClipThr");
    l.wb = glGetUniformLocation(p, "uWb");
}

inline bool hlrPreLocsOk(const HlrPreLocs& l) {
    return l.cfa >= 0 && l.size >= 0 && l.cell >= 0 && l.black >= 0 && l.range >= 0 && l.hasShading >= 0 &&
           l.shading >= 0 && l.shadingSize >= 0 && l.clipUse >= 0 && l.clipThr >= 0 && l.wb >= 0;
}

// Resolves every uniform the draw sets and pins the samplers. False (with the missing name in *detail) when a
// shipped shader lost a uniform the pipeline relies on.
inline bool hlrResolve(HlrPrograms& p, std::string* detail) {
    hlrPreLocs(p.quad, p.q);
    p.qQuads = glGetUniformLocation(p.quad, "uHlrQuads");
    p.bQuad = glGetUniformLocation(p.block, "uHlrQuad");
    p.bQuads = glGetUniformLocation(p.block, "uHlrQuads");
    p.bRing = glGetUniformLocation(p.block, "uHlrRing");
    p.gS = glGetUniformLocation(p.grid, "uHlrS");
    p.gW = glGetUniformLocation(p.grid, "uHlrW");
    p.gBlocks = glGetUniformLocation(p.grid, "uHlrBlocks");
    p.gBpc = glGetUniformLocation(p.grid, "uHlrBpc");
    p.cS = glGetUniformLocation(p.chroma, "uHlrS");
    p.cW = glGetUniformLocation(p.chroma, "uHlrW");
    p.cGrid = glGetUniformLocation(p.chroma, "uHlrGrid");
    hlrPreLocs(p.fill, p.f);
    p.fChroma = glGetUniformLocation(p.fill, "uHlrChroma");
    p.fGrid = glGetUniformLocation(p.fill, "uHlrGrid");
    p.fCellPx = glGetUniformLocation(p.fill, "uHlrCellPx");
    p.dSrc = glGetUniformLocation(p.demosaic, "uSrc");
    p.dSize = glGetUniformLocation(p.demosaic, "uSize");
    p.dCell = glGetUniformLocation(p.demosaic, "uCell");
    p.dWb = glGetUniformLocation(p.demosaic, "uWb");
    p.dCam = glGetUniformLocation(p.demosaic, "uCam2rgb");
    p.dHasProfile = glGetUniformLocation(p.demosaic, "uHasProfile");
    const struct { bool ok; const char* what; } checks[] = {
        {hlrPreLocsOk(p.q), "HLR_QUAD PRE set"}, {p.qQuads >= 0, "HLR_QUAD uHlrQuads"},
        {p.bQuad >= 0 && p.bQuads >= 0 && p.bRing >= 0, "HLR_BLOCK"},
        {p.gS >= 0 && p.gW >= 0 && p.gBlocks >= 0 && p.gBpc >= 0, "HLR_GRID"},
        {p.cS >= 0 && p.cW >= 0 && p.cGrid >= 0, "HLR_CHROMA"},
        {hlrPreLocsOk(p.f), "HLR_FILL PRE set"}, {p.fChroma >= 0 && p.fGrid >= 0 && p.fCellPx >= 0, "HLR_FILL"},
        {p.dSrc >= 0 && p.dSize >= 0 && p.dCell >= 0 && p.dWb >= 0 && p.dCam >= 0 && p.dHasProfile >= 0, "HLR_DEMOSAIC"},
    };
    for (const auto& c : checks) {
        if (!c.ok) {
            if (detail) *detail = std::string("recovery: shader-contract: missing uniform in ") + c.what;
            return false;
        }
    }
    glUseProgram(p.quad);
    glUniform1i(p.q.cfa, 0);
    glUniform1i(p.q.shading, 3);
    glUseProgram(p.block);
    glUniform1i(p.bQuad, kHlrUnitA);
    glUseProgram(p.grid);
    glUniform1i(p.gS, kHlrUnitA);
    glUniform1i(p.gW, kHlrUnitB);
    glUseProgram(p.chroma);
    glUniform1i(p.cS, kHlrUnitA);
    glUniform1i(p.cW, kHlrUnitB);
    glUseProgram(p.fill);
    glUniform1i(p.f.cfa, 0);
    glUniform1i(p.f.shading, 3);
    glUniform1i(p.fChroma, kHlrUnitA);
    glUseProgram(p.demosaic);
    glUniform1i(p.dSrc, 1);
    // (2026-12-05 merge) Default WP 6.4 DCP sampler units to 2/4/6 when present
    // so desktop OpenGL (hlr_gpu_parity) never leaves uHueSat/uLook/uToneLut
    // on unit 0/1 colliding with uCfa (2D integer) or uSrc (2D float).
    const GLint dDcpOn = glGetUniformLocation(p.demosaic, "uDcpOn");
    const GLint dDcpHs = glGetUniformLocation(p.demosaic, "uHueSat");
    const GLint dDcpLk = glGetUniformLocation(p.demosaic, "uLook");
    const GLint dDcpTn = glGetUniformLocation(p.demosaic, "uToneLut");
    if (dDcpOn >= 0) glUniform1i(dDcpOn, 0);
    if (dDcpHs >= 0) glUniform1i(dDcpHs, 2);
    if (dDcpLk >= 0) glUniform1i(dDcpLk, 4);
    if (dDcpTn >= 0) glUniform1i(dDcpTn, 6);
    glUseProgram(0);
    return true;
}

inline GLuint hlrMakeTex(uint32_t w, uint32_t h) {
    GLuint t = 0;
    glGenTextures(1, &t);
    glBindTexture(GL_TEXTURE_2D, t);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA32F, static_cast<GLsizei>(w), static_cast<GLsizei>(h), 0, GL_RGBA, GL_FLOAT,
                 nullptr);
    return t;
}

inline void hlrRelease(HlrTargets& t) {
    const GLuint fbos[4] = {t.quadFbo, t.blockFbo, t.gridFbo, t.chromaFbo};
    for (GLuint f : fbos)
        if (f != 0) glDeleteFramebuffers(1, &f);
    const GLuint texs[6] = {t.quadTex, t.blockTex[0], t.blockTex[1], t.gridTex[0], t.gridTex[1], t.chromaTex};
    for (GLuint x : texs)
        if (x != 0) glDeleteTextures(1, &x);
    t = HlrTargets();
}

// (Re)allocates the targets for a w x h frame. False when a framebuffer is incomplete (RGBA32F not renderable).
inline bool hlrEnsureTargets(HlrTargets& t, uint32_t w, uint32_t h, std::string* detail) {
    if (t.quadTex != 0 && t.w == w && t.h == h) return true;
    hlrRelease(t);
    t.geo = rawedit::hlrGeometry(w, h);
    glActiveTexture(GL_TEXTURE0 + kHlrUnitA);
    t.quadTex = hlrMakeTex(t.geo.qw, t.geo.qh);
    t.blockTex[0] = hlrMakeTex(t.geo.bw, t.geo.bh);
    t.blockTex[1] = hlrMakeTex(t.geo.bw, t.geo.bh);
    t.gridTex[0] = hlrMakeTex(t.geo.gw, t.geo.gh);
    t.gridTex[1] = hlrMakeTex(t.geo.gw, t.geo.gh);
    t.chromaTex = hlrMakeTex(t.geo.gw, t.geo.gh);
    const auto fbo = [&](GLuint* f, const GLuint* tex, int n) {
        glGenFramebuffers(1, f);
        glBindFramebuffer(GL_FRAMEBUFFER, *f);
        GLenum bufs[2] = {GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1};
        for (int i = 0; i < n; ++i)
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0 + i, GL_TEXTURE_2D, tex[i], 0);
        glDrawBuffers(n, bufs);
        return glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
    };
    const bool ok = fbo(&t.quadFbo, &t.quadTex, 1) && fbo(&t.blockFbo, t.blockTex, 2) && fbo(&t.gridFbo, t.gridTex, 2) &&
                    fbo(&t.chromaFbo, &t.chromaTex, 1);
    if (!ok) {
        if (detail) *detail = "recovery: target fbo incomplete (RGBA32F)";
        hlrRelease(t);
        return false;
    }
    t.w = w;
    t.h = h;
    return true;
}

inline void hlrSetPre(const HlrPreLocs& l, const HlrFrame& fr) {
    glUniform2i(l.size, static_cast<GLint>(fr.w), static_cast<GLint>(fr.h));
    glUniform4i(l.cell, fr.cell[0], fr.cell[1], fr.cell[2], fr.cell[3]);
    glUniform4f(l.black, fr.black[0], fr.black[1], fr.black[2], fr.black[3]);
    glUniform4f(l.range, fr.range[0], fr.range[1], fr.range[2], fr.range[3]);
    glUniform1i(l.hasShading, fr.applyShading ? 1 : 0);
    glUniform2i(l.shadingSize, fr.applyShading ? fr.shadingW : 1, fr.applyShading ? fr.shadingH : 1);
    glUniform1i(l.clipUse, 1);
    glUniform3f(l.clipThr, fr.clipThr[0], fr.clipThr[1], fr.clipThr[2]);
    glUniform3f(l.wb, fr.wb[0], fr.wb[1], fr.wb[2]);
}

// The six draws. The CFA (unit 0) and the shading map (unit 3) must be bound; fillTex/fillFbo is a full-res RGBA32F
// scratch target, outFbo the full-res RGBA32F destination (PRE's slot). afterDraw(name) returns false to abort.
template <typename AfterDraw>
bool hlrDraw(const HlrPrograms& p, const HlrTargets& t, const HlrFrame& fr, GLuint fillTex, GLuint fillFbo, GLuint outFbo,
             AfterDraw afterDraw) {
    const rawedit::HlrGeometry& g = t.geo;
    // 1. QUAD
    glUseProgram(p.quad);
    hlrSetPre(p.q, fr);
    glUniform2i(p.qQuads, static_cast<GLint>(g.qw), static_cast<GLint>(g.qh));
    glBindFramebuffer(GL_FRAMEBUFFER, t.quadFbo);
    glViewport(0, 0, static_cast<GLsizei>(g.qw), static_cast<GLsizei>(g.qh));
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    if (!afterDraw("hlr-quad")) return false;
    // 2. BLOCK
    glUseProgram(p.block);
    glActiveTexture(GL_TEXTURE0 + kHlrUnitA);
    glBindTexture(GL_TEXTURE_2D, t.quadTex);
    glUniform2i(p.bQuads, static_cast<GLint>(g.qw), static_cast<GLint>(g.qh));
    glUniform1i(p.bRing, g.ring);
    glBindFramebuffer(GL_FRAMEBUFFER, t.blockFbo);
    glViewport(0, 0, static_cast<GLsizei>(g.bw), static_cast<GLsizei>(g.bh));
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    if (!afterDraw("hlr-block")) return false;
    // 3. GRID
    glUseProgram(p.grid);
    glActiveTexture(GL_TEXTURE0 + kHlrUnitA);
    glBindTexture(GL_TEXTURE_2D, t.blockTex[0]);
    glActiveTexture(GL_TEXTURE0 + kHlrUnitB);
    glBindTexture(GL_TEXTURE_2D, t.blockTex[1]);
    glUniform2i(p.gBlocks, static_cast<GLint>(g.bw), static_cast<GLint>(g.bh));
    glUniform1i(p.gBpc, g.cellQ / 4);
    glBindFramebuffer(GL_FRAMEBUFFER, t.gridFbo);
    glViewport(0, 0, static_cast<GLsizei>(g.gw), static_cast<GLsizei>(g.gh));
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    if (!afterDraw("hlr-grid")) return false;
    // 4. CHROMA
    glUseProgram(p.chroma);
    glActiveTexture(GL_TEXTURE0 + kHlrUnitA);
    glBindTexture(GL_TEXTURE_2D, t.gridTex[0]);
    glActiveTexture(GL_TEXTURE0 + kHlrUnitB);
    glBindTexture(GL_TEXTURE_2D, t.gridTex[1]);
    glUniform2i(p.cGrid, static_cast<GLint>(g.gw), static_cast<GLint>(g.gh));
    glBindFramebuffer(GL_FRAMEBUFFER, t.chromaFbo);
    glViewport(0, 0, static_cast<GLsizei>(g.gw), static_cast<GLsizei>(g.gh));
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    if (!afterDraw("hlr-chroma")) return false;
    // 5. FILL
    glUseProgram(p.fill);
    hlrSetPre(p.f, fr);
    glActiveTexture(GL_TEXTURE0 + kHlrUnitA);
    glBindTexture(GL_TEXTURE_2D, t.chromaTex);
    glUniform2i(p.fGrid, static_cast<GLint>(g.gw), static_cast<GLint>(g.gh));
    glUniform1f(p.fCellPx, static_cast<float>(2 * g.cellQ));
    glBindFramebuffer(GL_FRAMEBUFFER, fillFbo);
    glViewport(0, 0, static_cast<GLsizei>(fr.w), static_cast<GLsizei>(fr.h));
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    if (!afterDraw("hlr-fill")) return false;
    // 6. DEMOSAIC (+ WB + camera matrix) into PRE's slot.
    glUseProgram(p.demosaic);
    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_2D, fillTex);
    glUniform2i(p.dSize, static_cast<GLint>(fr.w), static_cast<GLint>(fr.h));
    glUniform4i(p.dCell, fr.cell[0], fr.cell[1], fr.cell[2], fr.cell[3]);
    glUniform3f(p.dWb, fr.wb[0], fr.wb[1], fr.wb[2]);
    glUniformMatrix3fv(p.dCam, 1, GL_TRUE, fr.cam2rgb);
    glUniform1i(p.dHasProfile, fr.hasProfile ? 1 : 0);
    glBindFramebuffer(GL_FRAMEBUFFER, outFbo);
    glViewport(0, 0, static_cast<GLsizei>(fr.w), static_cast<GLsizei>(fr.h));
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    if (!afterDraw("hlr-demosaic")) return false;
    return true;
}

}  // namespace gles
