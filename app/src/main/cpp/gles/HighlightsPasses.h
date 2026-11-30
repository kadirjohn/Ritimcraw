// HighlightsPasses.h — the GL draw sequence of the local Highlights stage (stage 15), shared by the device
// pipeline (GpuDevelopPipeline.cpp, GLES 3) and the desktop GPU harness (core/tests/hl_gpu_parity.cpp, macOS
// OpenGL 4.1 core), so the host test drives the SAME passes with the SAME uniforms the phone does.
//
// Round 3 (2026-11-30, owner "GPU looks a bit more broken than CPU"): the twin test only compared two C++ texts;
// this header moves the draw order, the per-pass uniforms and the POST bindings out of the pipeline so a real GPU
// on the host runs them against the CPU reference (hl_gpu_parity, run by HighlightsHostGpuParityTest).
//
// GL-free on purpose: the caller includes its own GL header (GLES3/gl3.h or OpenGL/gl3.h) BEFORE this file.
#pragma once

#include <cstdint>

#include <rawedit/Develop.h>

namespace gles {

// HIGHLIGHTS_BASE uniform locations the pass loop sets (the stage 9-14 band uniforms are the caller's: they are the
// same raw grade values POST gets).
struct HlBaseLocs {
    GLint size = -1, low = -1, radius = -1, block = -1, mode = -1;
};

// POST's stage-15 uniforms (sampler units are pinned once at init: uHlBase = 7, uHlGuide = 8).
struct HlPostLocs {
    GLint low = -1, pivot = -1, block = -1;
};

constexpr int kHlBaseUnit = 7;   // POST: uHlBase (mean a, mean b)
constexpr int kHlGuideUnit = 8;  // POST: uHlGuide (I, reliable chroma .gba)

// The five low-res passes (mode, source, destination): 0 reads POST's own input (full res) -> tex[0]
// (I + chroma, kept for POST), then the guided filter ping-pongs tex[1] / tex[2]; tex[2] ends holding (mean a,
// mean b). The program must be bound and the band uniforms set. afterDraw(pass) returns false to abort (GL error).
template <typename AfterDraw>
bool hlDrawBasePasses(const HlBaseLocs& loc, const rawedit::HighlightsGeometry& geo, uint32_t w, uint32_t h,
                      GLuint postSrc, const GLuint tex[3], const GLuint fbo[3], AfterDraw afterDraw) {
    glUniform2i(loc.size, static_cast<GLint>(w), static_cast<GLint>(h));
    glUniform2i(loc.low, static_cast<GLint>(geo.lw), static_cast<GLint>(geo.lh));
    glUniform1i(loc.radius, geo.radius);
    glUniform1i(loc.block, geo.block);
    const struct { int mode; GLuint src; int dst; } passes[5] = {
        {0, postSrc, 0}, {1, tex[0], 1}, {2, tex[1], 2}, {3, tex[2], 1}, {4, tex[1], 2}};
    for (const auto& p : passes) {
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, p.src);
        glBindFramebuffer(GL_FRAMEBUFFER, fbo[p.dst]);
        glViewport(0, 0, static_cast<GLsizei>(geo.lw), static_cast<GLsizei>(geo.lh));
        glUniform1i(loc.mode, p.mode);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        if (!afterDraw(p.mode)) return false;
    }
    return true;
}

// POST's stage-15 uniforms + the two low-res planes on their units (POST must be the bound program).
inline void hlBindPost(const HlPostLocs& loc, const rawedit::HighlightsGeometry& geo, float kneeRef, float exposure,
                       const GLuint tex[3]) {
    glUniform2i(loc.low, static_cast<GLint>(geo.lw), static_cast<GLint>(geo.lh));
    glUniform1f(loc.pivot, rawedit::highlightsPivotLog2(kneeRef, exposure));
    glUniform1i(loc.block, geo.block);
    glActiveTexture(GL_TEXTURE0 + kHlBaseUnit);
    glBindTexture(GL_TEXTURE_2D, tex[2]);
    glActiveTexture(GL_TEXTURE0 + kHlGuideUnit);
    glBindTexture(GL_TEXTURE_2D, tex[0]);
}

}  // namespace gles
