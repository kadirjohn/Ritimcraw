// WP 1.2 (docs/FEATURE_EXPANSION_PLAN.md): the GLSL ES sources of the
// native TimelineCompositor — the SINGLE source of the layered composite's
// shader text. The device compiles exactly these strings; the JVM test
// CompositorShadersTest reads THIS FILE, resolves the literals below and
// runs the static GlesShaderValidator contracts (COMPOSITOR_* kinds) on the
// result, so a rename here fails on the host before it can fail on a phone.
// The numeric twin is data/timeline/LayerCompositorRef.kt (same math,
// double precision).
//
// Format rules the host parser relies on (keep them):
//   * every shader piece is `#define RC_GLSL_<NAME> R"GLSL( ... )GLSL"`;
//   * every program text is `static const char* const k<Name> =` followed
//     ONLY by RC_GLSL_* names (adjacent-literal concatenation) and `;`.
//
// Layered pipeline (plan §3.2, D3):
//   LAYER_SAMPLE  Working16 codes (RGB16UI, texelFetch) -> manual bilinear
//                 over the CODES (CanvasCompositor.composeWorking16's map,
//                 clip test, span clamp and tap order) -> DI decode ->
//                 DWG linear, premultiplied, alpha 1 inside the clip and 0
//                 outside (the layer below shows through).
//   TRANSITION    two sampled layers -> one (CROSSFADE only in WP 1.2; the
//                 F3 frame-blend pair uses the same pass with p = w).
//   BLEND         layer over the ping-pong accumulation: premultiplied
//                 source-over (Normal), linear Add, and the W3C artistic
//                 modes evaluated on DI-log codes clamped to [0, 1]
//                 (blendSpace "di-log-v1"); Luminosity uses the DWG Y row.
//   STORE         accumulation -> DI encode -> Working16 code -> SSBO
//                 (2 uints per pixel: r | g << 16, b), the codebase's
//                 mapped-SSBO readback (no glReadPixels).

#pragma once

// ---- shared pieces ---------------------------------------------------------

#define RC_GLSL_VERSION_300 R"GLSL(#version 300 es
)GLSL"

#define RC_GLSL_VERSION_310 R"GLSL(#version 310 es
)GLSL"

// The fullscreen triangle strip (GlesShaderSources.kFullscreenBody, verbatim
// in meaning): 4 hard-coded corners indexed by gl_VertexID, no attributes,
// no uniforms; every fragment pass derives its pixel from gl_FragCoord.
#define RC_GLSL_FULLSCREEN_BODY R"GLSL(
// Fullscreen triangle-strip: 4 hard-coded NDC corners, no attributes,
// no varyings (the fragment passes use gl_FragCoord).

precision highp float;

const vec2 kPos[4] = vec2[4](vec2(0.0, 0.0), vec2(1.0, 0.0),
                             vec2(0.0, 1.0), vec2(1.0, 1.0));

void main() {
    gl_Position = vec4(kPos[gl_VertexID] * 2.0 - 1.0, 0.0, 1.0);
}
)GLSL"

#define RC_GLSL_PRECISION R"GLSL(
precision highp float;
precision highp int;
)GLSL"

// DI-log (Intermediate log) — core/src/Color.cpp's pinned constants
// (kDiA/kDiB/kDiC/kDiM/kDiLinCut/kDiLogCut) and ProjectStage.h's Working16
// span (kWorkingDiMin/kWorkingDiMax). CompositorShadersTest asserts these
// literals against the C++ sources and LayerCompositorRef.DiLog.
#define RC_GLSL_DI R"GLSL(
const float kDiA = 0.0075;
const float kDiB = 7.0;
const float kDiC = 0.07329248;
const float kDiM = 10.44426855;
const float kDiLinCut = 0.00262409;
const float kDiLogCut = 0.02740668;
const float kWorkingDiMin = -0.25;
const float kWorkingDiMax = 1.75;

float diEncode(float x) {
    return x <= kDiLinCut ? x * kDiM : kDiC * (log2(x + kDiA) + kDiB);
}

float diDecode(float c) {
    return c <= kDiLogCut ? c / kDiM : exp2(c / kDiC - kDiB) - kDiA;
}

vec3 diEncode3(vec3 v) { return vec3(diEncode(v.r), diEncode(v.g), diEncode(v.b)); }
vec3 diDecode3(vec3 v) { return vec3(diDecode(v.r), diDecode(v.g), diDecode(v.b)); }
)GLSL"

// ---- LAYER_SAMPLE ------------------------------------------------------------

#define RC_GLSL_LAYER_SAMPLE_MAIN R"GLSL(
uniform highp usampler2D uSrc;  // the layer's Working16 frame, RGB16UI (unit 0)
uniform mat3 uM;                // canvasToSource, row-major (transpose = GL_TRUE)
uniform vec4 uClip;             // sourceClip: left, top, right, bottom (buffer px)
uniform ivec4 uSpan;            // the clip's pixel span: minX, minY, maxX, maxY (inclusive)
uniform int uBlack;             // 1 = no source (an edge transition's black side)

out vec4 oCol;

void main() {
    if (uBlack != 0) {
        oCol = vec4(0.0, 0.0, 0.0, 1.0);
        return;
    }
    vec3 p = uM * vec3(gl_FragCoord.xy, 1.0);
    // Outside the clip (or an empty span): transparent, the layer below shows.
    if (uSpan.x > uSpan.z || uSpan.y > uSpan.w ||
        p.x < uClip.x || p.x >= uClip.z || p.y < uClip.y || p.y >= uClip.w) {
        oCol = vec4(0.0, 0.0, 0.0, 0.0);
        return;
    }
    // Manual bilinear over pixel centers on the CODES, clamped to the span.
    float fx = clamp(p.x - 0.5, float(uSpan.x), float(uSpan.z));
    float fy = clamp(p.y - 0.5, float(uSpan.y), float(uSpan.w));
    int x0 = int(floor(fx));
    int y0 = int(floor(fy));
    int x1 = x0 + 1 <= uSpan.z ? x0 + 1 : x0;
    int y1 = y0 + 1 <= uSpan.w ? y0 + 1 : y0;
    float ax = fx - float(x0);
    float ay = fy - float(y0);
    vec3 p00 = vec3(texelFetch(uSrc, ivec2(x0, y0), 0).rgb);
    vec3 p01 = vec3(texelFetch(uSrc, ivec2(x1, y0), 0).rgb);
    vec3 p10 = vec3(texelFetch(uSrc, ivec2(x0, y1), 0).rgb);
    vec3 p11 = vec3(texelFetch(uSrc, ivec2(x1, y1), 0).rgb);
    vec3 top = p00 + (p01 - p00) * ax;
    vec3 bot = p10 + (p11 - p10) * ax;
    vec3 code = top + (bot - top) * ay;
    vec3 di = kWorkingDiMin + code * ((kWorkingDiMax - kWorkingDiMin) / 65535.0);
    oCol = vec4(diDecode3(di), 1.0);
}
)GLSL"

// ---- TRANSITION --------------------------------------------------------------

#define RC_GLSL_TRANSITION_MAIN R"GLSL(
uniform highp sampler2D uA;  // outgoing side, premultiplied DWG linear (unit 0)
uniform highp sampler2D uB;  // incoming side (unit 1)
uniform int uType;           // 0 = CROSSFADE (WP 2.2 adds the catalog)
uniform float uP;            // eased progress 0..1

out vec4 oCol;

void main() {
    ivec2 g = ivec2(gl_FragCoord.xy);
    vec4 a = texelFetch(uA, g, 0);
    vec4 b = texelFetch(uB, g, 0);
    // CROSSFADE: the premultiplied linear mix.
    oCol = a + (b - a) * uP;
}
)GLSL"

// ---- BLEND -------------------------------------------------------------------

#define RC_GLSL_BLEND_MAIN R"GLSL(
uniform highp sampler2D uLayer;     // the layer, premultiplied DWG linear (unit 0)
uniform highp sampler2D uBackdrop;  // the accumulation so far (unit 1)
uniform float uOpacity;             // 0..1
uniform int uMode;                  // rc::BlendMode

out vec4 oCol;

// DWG luma (the Y row of the DWG -> XYZ matrix, Color.cpp kMDwgToXyz),
// "Luminosity (DWG)", not Rec.601.
const vec3 kDwgY = vec3(0.27411851, 0.87363190, -0.14775041);

float softLightD(float cb) {
    return cb <= 0.25 ? ((16.0 * cb - 12.0) * cb + 4.0) * cb : sqrt(cb);
}

float blendCh(int mode, float cb, float cs) {
    if (mode == 2) return cb * cs;                                   // Multiply
    if (mode == 3) return cb + cs - cb * cs;                         // Screen
    if (mode == 4) {                                                 // Overlay = HardLight(cs, cb)
        return cb <= 0.5 ? 2.0 * cb * cs : 1.0 - 2.0 * (1.0 - cb) * (1.0 - cs);
    }
    if (mode == 5) {                                                 // SoftLight
        return cs <= 0.5 ? cb - (1.0 - 2.0 * cs) * cb * (1.0 - cb)
                         : cb + (2.0 * cs - 1.0) * (softLightD(cb) - cb);
    }
    return abs(cb - cs);                                             // Difference (6)
}

vec3 clipColor(vec3 c) {
    float l = dot(kDwgY, c);
    float n = min(min(c.r, c.g), c.b);
    float x = max(max(c.r, c.g), c.b);
    if (n < 0.0) c = l + (c - l) * l / (l - n);
    if (x > 1.0) c = l + (c - l) * (1.0 - l) / (x - l);
    return c;
}

vec3 blendLog(int mode, vec3 cb, vec3 cs) {
    if (mode == 7) {                                                 // Luminosity (DWG): SetLum(cb, Lum(cs))
        float d = dot(kDwgY, cs) - dot(kDwgY, cb);
        return clipColor(cb + d);
    }
    return vec3(blendCh(mode, cb.r, cs.r), blendCh(mode, cb.g, cs.g), blendCh(mode, cb.b, cs.b));
}

void main() {
    ivec2 g = ivec2(gl_FragCoord.xy);
    vec4 s = texelFetch(uLayer, g, 0);
    vec4 b = texelFetch(uBackdrop, g, 0);
    float as = s.a * uOpacity;
    vec3 cs = s.rgb * uOpacity;
    if (as <= 0.0) {
        oCol = b;
        return;
    }
    if (uMode == 0) {
        // Normal: premultiplied source-over.
        oCol = vec4(cs + (1.0 - as) * b.rgb, as + (1.0 - as) * b.a);
        return;
    }
    vec3 sc = cs / as;
    vec3 bc = b.a > 0.0 ? b.rgb / b.a : vec3(0.0);
    vec3 mixed;
    if (uMode == 1) {
        mixed = bc + sc;                                             // Add, scene linear
    } else {
        vec3 lb = clamp(diEncode3(bc), 0.0, 1.0);
        vec3 ls = clamp(diEncode3(sc), 0.0, 1.0);
        mixed = diDecode3(blendLog(uMode, lb, ls));                  // di-log-v1
    }
    vec3 co = (1.0 - as) * b.rgb + as * (1.0 - b.a) * sc + as * b.a * mixed;
    oCol = vec4(co, as + (1.0 - as) * b.a);
}
)GLSL"

// ---- STORE -------------------------------------------------------------------

#define RC_GLSL_STORE_MAIN R"GLSL(
uniform highp sampler2D uAccum;  // the final accumulation (unit 0)
uniform ivec2 uSize;             // canvas width/height in pixels

// 2 uints per pixel, row-major: [r | g << 16, b]. Binding 0 = the C++
// glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, storeBuf).
layout(std430, binding = 0) writeonly buffer OutBuf { uint px[]; };

// Throwaway color output (the SSBO is the real output).
out vec4 oCol;

uint workingCode(float di) {
    float c = (di - kWorkingDiMin) / (kWorkingDiMax - kWorkingDiMin) * 65535.0 + 0.5;
    if (!(c > 0.0)) return 0u;
    if (c >= 65535.0) return 65535u;
    return uint(c);
}

void main() {
    ivec2 g = ivec2(gl_FragCoord.xy);
    if (g.x >= uSize.x || g.y >= uSize.y) return;
    vec4 a = texelFetch(uAccum, g, 0);
    // The accumulation starts opaque (begin), so alpha stays 1: no un-premultiply.
    vec3 di = diEncode3(a.rgb);
    int base = (g.y * uSize.x + g.x) * 2;
    px[base + 0] = workingCode(di.r) | (workingCode(di.g) << 16);
    px[base + 1] = workingCode(di.b);
    oCol = vec4(a.rgb, 1.0);
}
)GLSL"

namespace rc {

static const char* const kCompositorVertex300 = RC_GLSL_VERSION_300 RC_GLSL_FULLSCREEN_BODY;
static const char* const kCompositorVertex310 = RC_GLSL_VERSION_310 RC_GLSL_FULLSCREEN_BODY;
static const char* const kLayerSampleFs = RC_GLSL_VERSION_300 RC_GLSL_PRECISION RC_GLSL_DI RC_GLSL_LAYER_SAMPLE_MAIN;
static const char* const kTransitionFs = RC_GLSL_VERSION_300 RC_GLSL_PRECISION RC_GLSL_TRANSITION_MAIN;
static const char* const kBlendFs = RC_GLSL_VERSION_300 RC_GLSL_PRECISION RC_GLSL_DI RC_GLSL_BLEND_MAIN;
static const char* const kStoreFs = RC_GLSL_VERSION_310 RC_GLSL_PRECISION RC_GLSL_DI RC_GLSL_STORE_MAIN;

}  // namespace rc
