// WP 2.2 (docs/FEATURE_EXPANSION_PLAN.md, F1): the GLSL ES sources of the
// transition catalog — all 19 TransitionType kinds, in six programs that the
// TimelineCompositor links lazily (program cache) on first use. Same format
// rules as CompositorShaders.h (the host parser TransitionShadersTest reads
// THIS FILE plus the shared pieces of CompositorShaders.h and runs the static
// GlesShaderValidator contracts, COMPOSITOR_TRANSITION_* kinds):
//   * every shader piece is `#define RC_GLSL_<NAME> R"GLSL( ... )GLSL"`;
//   * every program text is `static const char* const k<Name> =` followed
//     ONLY by RC_GLSL_* names and `;`.
// The numeric twin is data/timeline/TransitionRef.kt (MIX / MASK / MOTION
// families pixel-exact in double precision; HEAVY: level selection and
// weights only).
//
// Inputs of every transition pass: side A (outgoing) and side B (incoming),
// each already sampled through its own placement into a canvas-sized float
// target (LAYER_SAMPLE: premultiplied DWG linear; a black side is opaque
// black). uv = (pixel + 0.5) / canvas, y DOWN (canvas row 0 = FBO row 0, the
// STORE pass's order). p = the eased progress.
//
// Programs (rc::TransitionKind codes in brackets; the C++ dispatch picks one):
//   MIX    [0 CROSSFADE, 1 DIP_BLACK, 2 DIP_WHITE, 3 ADDITIVE_DISSOLVE,
//           4 FLASH, 16 BLUR_DISSOLVE's final mix of the blurred sides]
//   MASK   [5..8 WIPE_*, 13 IRIS_OPEN, 14 IRIS_CLOSE, 15 LUMA_WIPE]
//   PUSH   [9..12 PUSH_*] — the C++ samples A / B with SHIFTED placements
//          (exact layer bilinear, no second filter), this pass only selects.
//   WHIP   [17, 18 WHIP_PAN_*] — 24 fixed taps along the motion, manual
//          bilinear on the sampled sides.
//   BLUR_DOWN / BLUR_RESOLVE — BLUR_DISSOLVE's dual-Kawase-style pyramid:
//          5 levels, a fixed 13-tap downsample per level, a radius r (px)
//          picks level L = log2(max(r, 1) / r0) (r0 = 1 px) with a linear
//          blend between floor(L) and the next level.
// MixSpace.LOG (uLogSpace = 1, MIX and MASK only): the same formula runs on
// premultiplied DI-log codes (rgb = DI(c / a) * a), then decodes back.
// Directions are the motion of the edge / of the picture: RIGHT = (1, 0),
// LEFT = (-1, 0), DOWN = (0, 1), UP = (0, -1).

#pragma once

#include "CompositorShaders.h"

// ---- shared transition pieces ------------------------------------------------

#define RC_GLSL_TRANSITION_COMMON R"GLSL(
uniform highp sampler2D uA;  // side A, premultiplied DWG linear (unit 0)
uniform highp sampler2D uB;  // side B (unit 1)
uniform int uType;           // rc::TransitionKind
uniform float uP;            // eased progress 0..1
uniform ivec2 uSize;         // canvas width/height in pixels

out vec4 oCol;

vec2 uvOf(ivec2 g) { return (vec2(g) + 0.5) / vec2(uSize); }
)GLSL"

#define RC_GLSL_TRANSITION_SPACE R"GLSL(
uniform int uLogSpace;  // 1 = MixSpace.LOG: mix premultiplied DI-log codes

vec4 toSpace(vec4 c) {
    if (uLogSpace == 0) return c;
    if (c.a <= 0.0) return vec4(0.0);
    return vec4(diEncode3(c.rgb / c.a) * c.a, c.a);
}

vec4 fromSpace(vec4 c) {
    if (uLogSpace == 0) return c;
    if (c.a <= 0.0) return vec4(0.0);
    return vec4(diDecode3(c.rgb / c.a) * c.a, c.a);
}
)GLSL"

// Manual bilinear over pixel centers with an edge clamp (float targets are
// not filterable everywhere; texelFetch keeps it identical on every GPU).
#define RC_GLSL_TRANSITION_BILINEAR R"GLSL(
vec4 bilin(highp sampler2D t, ivec2 size, vec2 pos) {
    vec2 f = clamp(pos - 0.5, vec2(0.0), vec2(size - 1));
    ivec2 i0 = ivec2(floor(f));
    ivec2 i1 = min(i0 + 1, size - 1);
    vec2 w = f - vec2(i0);
    vec4 c00 = texelFetch(t, i0, 0);
    vec4 c10 = texelFetch(t, ivec2(i1.x, i0.y), 0);
    vec4 c01 = texelFetch(t, ivec2(i0.x, i1.y), 0);
    vec4 c11 = texelFetch(t, i1, 0);
    vec4 top = c00 + (c10 - c00) * w.x;
    vec4 bot = c01 + (c11 - c01) * w.x;
    return top + (bot - top) * w.y;
}
)GLSL"

// ---- MIX ---------------------------------------------------------------------

#define RC_GLSL_TRANSITION_MIX_MAIN R"GLSL(
uniform float uIntensity;  // DIP_WHITE / FLASH white (scene linear, 1.0 = diffuse white)

void main() {
    ivec2 g = ivec2(gl_FragCoord.xy);
    vec4 a = toSpace(texelFetch(uA, g, 0));
    vec4 b = toSpace(texelFetch(uB, g, 0));
    vec4 o;
    if (uType == 1 || uType == 2) {
        // DIP_BLACK / DIP_WHITE: A fades out, an opaque black / white frame, B fades in.
        float wa = clamp(1.0 - 2.0 * uP, 0.0, 1.0);
        float wb = clamp(2.0 * uP - 1.0, 0.0, 1.0);
        float w = uType == 2 ? uIntensity : 0.0;
        o = wa * a + wb * b + (1.0 - wa - wb) * toSpace(vec4(w, w, w, 1.0));
    } else if (uType == 3) {
        // ADDITIVE_DISSOLVE.
        o = min(1.0, 2.0 * (1.0 - uP)) * a + min(1.0, 2.0 * uP) * b;
        o.a = min(o.a, 1.0);
    } else if (uType == 4) {
        // FLASH: hard cut at the middle under a Gaussian white pulse (scaled by coverage).
        vec4 base = uP < 0.5 ? a : b;
        float z = (uP - 0.5) / 0.12;
        float f = uIntensity * exp(-z * z);
        o = vec4(base.rgb + f * toSpace(vec4(1.0)).rgb * base.a, base.a);
    } else {
        // CROSSFADE (0) and BLUR_DISSOLVE's final mix (16).
        o = a + (b - a) * uP;
    }
    oCol = fromSpace(o);
}
)GLSL"

// ---- MASK --------------------------------------------------------------------

#define RC_GLSL_TRANSITION_MASK_MAIN R"GLSL(
uniform float uSoft;     // edge softness (canvas fraction), >= 1e-4
uniform vec2 uDir;       // WIPE direction (unit, y down)
uniform float uAspect;   // canvas W / H
uniform int uLumaFromB;  // LUMA_WIPE: 1 = luma of the incoming side
uniform int uInvert;     // LUMA_WIPE: 1 = 1 - luma

// The DWG Y row (Color.cpp kMDwgToXyz), as the blend pass's Luminosity.
const vec3 kLumaY = vec3(0.27411851, 0.87363190, -0.14775041);

void main() {
    ivec2 g = ivec2(gl_FragCoord.xy);
    vec2 uv = uvOf(g);
    vec4 a = texelFetch(uA, g, 0);
    vec4 b = texelFetch(uB, g, 0);
    float s = max(uSoft, 0.0001);
    float e = uP * (1.0 + 2.0 * s) - s;
    float mB;
    if (uType == 13 || uType == 14) {
        // IRIS: radius normalized to 1 at the canvas corner.
        vec2 k = vec2(uAspect, 1.0);
        float r = length((uv - 0.5) * k) / length(k * 0.5);
        if (uType == 13) {
            mB = 1.0 - smoothstep(e - s, e + s, r);
        } else {
            float ec = (1.0 - uP) * (1.0 + 2.0 * s) - s;
            mB = smoothstep(ec - s, ec + s, r);
        }
    } else if (uType == 15) {
        // LUMA_WIPE: the DI-log code of one side's DWG luma drives the edge.
        vec4 src = uLumaFromB != 0 ? b : a;
        vec3 col = src.a > 0.0 ? src.rgb / src.a : vec3(0.0);
        float l = clamp(diEncode(dot(kLumaY, col)), 0.0, 1.0);
        if (uInvert != 0) l = 1.0 - l;
        mB = 1.0 - smoothstep(e - s, e + s, l);
    } else {
        // WIPE_*: the edge moves along uDir.
        float c = dot(uv - 0.5, uDir) + 0.5;
        mB = 1.0 - smoothstep(e - s, e + s, c);
    }
    vec4 ta = toSpace(a);
    vec4 tb = toSpace(b);
    oCol = fromSpace(ta + (tb - ta) * mB);
}
)GLSL"

// ---- PUSH --------------------------------------------------------------------

#define RC_GLSL_TRANSITION_PUSH_MAIN R"GLSL(
uniform vec2 uDir;  // motion direction (unit, y down)

void main() {
    ivec2 g = ivec2(gl_FragCoord.xy);
    vec2 uv = uvOf(g);
    // A moves by uDir * p; B follows right behind it (both already shifted by the C++).
    vec2 qa = uv - uDir * uP;
    bool inA = qa.x >= 0.0 && qa.x <= 1.0 && qa.y >= 0.0 && qa.y <= 1.0;
    oCol = inA ? texelFetch(uA, g, 0) : texelFetch(uB, g, 0);
}
)GLSL"

// ---- WHIP --------------------------------------------------------------------

#define RC_GLSL_TRANSITION_WHIP_MAIN R"GLSL(
uniform vec2 uDir;   // motion direction (unit, y down)
uniform float uQ;    // the push offset: EASE_IN_OUT(p)
uniform float uLen;  // the blur length: blurLengthFraction * sin(pi * p)

void main() {
    ivec2 g = ivec2(gl_FragCoord.xy);
    vec2 uv = uvOf(g);
    vec2 px = vec2(uSize);
    vec4 acc = vec4(0.0);
    for (int j = 0; j < 24; ++j) {
        float t = (float(j) + 0.5) / 24.0 - 0.5;
        vec2 u = uv + uDir * (t * uLen);
        vec2 qa = u - uDir * uQ;
        bool inA = qa.x >= 0.0 && qa.x <= 1.0 && qa.y >= 0.0 && qa.y <= 1.0;
        acc += inA ? bilin(uA, uSize, qa * px) : bilin(uB, uSize, (u + uDir * (1.0 - uQ)) * px);
    }
    oCol = acc / 24.0;
}
)GLSL"

// ---- BLUR_DISSOLVE pyramid -----------------------------------------------------

#define RC_GLSL_TRANSITION_BLUR_DOWN_MAIN R"GLSL(
uniform highp sampler2D uSrc;  // the finer level (unit 0)
uniform ivec2 uSrcSize;        // its size
uniform vec2 uRatio;           // source size / this level's size

out vec4 oCol;

void main() {
    vec2 c = (vec2(ivec2(gl_FragCoord.xy)) + 0.5) * uRatio;
    // Fixed 13-tap downsample (weights sum to 1).
    vec4 e = bilin(uSrc, uSrcSize, c);
    vec4 a = bilin(uSrc, uSrcSize, c + vec2(-2.0, -2.0));
    vec4 b = bilin(uSrc, uSrcSize, c + vec2(0.0, -2.0));
    vec4 cc = bilin(uSrc, uSrcSize, c + vec2(2.0, -2.0));
    vec4 d = bilin(uSrc, uSrcSize, c + vec2(-2.0, 0.0));
    vec4 f = bilin(uSrc, uSrcSize, c + vec2(2.0, 0.0));
    vec4 gg = bilin(uSrc, uSrcSize, c + vec2(-2.0, 2.0));
    vec4 h = bilin(uSrc, uSrcSize, c + vec2(0.0, 2.0));
    vec4 i = bilin(uSrc, uSrcSize, c + vec2(2.0, 2.0));
    vec4 j = bilin(uSrc, uSrcSize, c + vec2(-1.0, -1.0));
    vec4 k = bilin(uSrc, uSrcSize, c + vec2(1.0, -1.0));
    vec4 l = bilin(uSrc, uSrcSize, c + vec2(-1.0, 1.0));
    vec4 m = bilin(uSrc, uSrcSize, c + vec2(1.0, 1.0));
    oCol = e * 0.125 + (a + cc + gg + i) * 0.03125 + (b + d + f + h) * 0.0625 + (j + k + l + m) * 0.125;
}
)GLSL"

#define RC_GLSL_TRANSITION_BLUR_RESOLVE_MAIN R"GLSL(
uniform highp sampler2D uL0;  // level floor(L) (unit 0; level 0 = the sampled side)
uniform highp sampler2D uL1;  // the next level (unit 1)
uniform ivec2 uSize0;
uniform ivec2 uSize1;
uniform vec2 uScale0;         // level size / canvas size
uniform vec2 uScale1;
uniform float uW;             // frac(L)

out vec4 oCol;

void main() {
    vec2 c = vec2(ivec2(gl_FragCoord.xy)) + 0.5;
    vec4 x0 = bilin(uL0, uSize0, c * uScale0);
    vec4 x1 = bilin(uL1, uSize1, c * uScale1);
    oCol = x0 + (x1 - x0) * uW;
}
)GLSL"

namespace rc {

static const char* const kTransitionMixFs =
    RC_GLSL_VERSION_300 RC_GLSL_PRECISION RC_GLSL_DI RC_GLSL_TRANSITION_COMMON RC_GLSL_TRANSITION_SPACE
        RC_GLSL_TRANSITION_MIX_MAIN;
static const char* const kTransitionMaskFs =
    RC_GLSL_VERSION_300 RC_GLSL_PRECISION RC_GLSL_DI RC_GLSL_TRANSITION_COMMON RC_GLSL_TRANSITION_SPACE
        RC_GLSL_TRANSITION_MASK_MAIN;
static const char* const kTransitionPushFs =
    RC_GLSL_VERSION_300 RC_GLSL_PRECISION RC_GLSL_TRANSITION_COMMON RC_GLSL_TRANSITION_PUSH_MAIN;
static const char* const kTransitionWhipFs =
    RC_GLSL_VERSION_300 RC_GLSL_PRECISION RC_GLSL_TRANSITION_COMMON RC_GLSL_TRANSITION_BILINEAR
        RC_GLSL_TRANSITION_WHIP_MAIN;
static const char* const kTransitionBlurDownFs =
    RC_GLSL_VERSION_300 RC_GLSL_PRECISION RC_GLSL_TRANSITION_BILINEAR RC_GLSL_TRANSITION_BLUR_DOWN_MAIN;
static const char* const kTransitionBlurResolveFs =
    RC_GLSL_VERSION_300 RC_GLSL_PRECISION RC_GLSL_TRANSITION_BILINEAR RC_GLSL_TRANSITION_BLUR_RESOLVE_MAIN;

}  // namespace rc
