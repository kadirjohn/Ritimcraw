// See EncodedYuvPass.h.

#include "EncodedYuvPass.h"

#include "GlesPipeline.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>

#include <GLES3/gl3.h>

#include <rawedit/Color.h>

namespace gles {
namespace {

const char* kVertex = R"(#version 300 es
void main() {
    // One oversized triangle covering the viewport.
    vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}
)";

// The constants and branches below are core/src/Transfer.cpp and core/src/Color.cpp, line for line.
const char* kFragment = R"(#version 300 es
precision highp float;
precision highp int;
precision highp usampler2D;

uniform usampler2D uY;     // R8UI or R16UI: the raw luma code words
uniform usampler2D uC;     // RG8UI or RG16UI: the raw interleaved Cb,Cr code words
uniform int uShift;        // 16 - bitDepth for 16-bit words, 0 for bytes
uniform int uReduce;       // N >= 1: reduce by N first (box mean in the code domain, rounded)
uniform ivec2 uSrcSize;    // luma plane size
uniform ivec2 uChromaSize; // chroma plane size (ceil(w/2), ceil(h/2))
uniform vec4 uRange;       // offY, rangeY, offC, rangeC (code units)
uniform vec4 uCoef;        // rV, gU, gV, bU
uniform int uTransfer;     // 0 MiLog, 1 Rec709, 2 Srgb, 3 Linear, 4 McrawProxy (the neutral develop proxy's curve), 5 MiLogBypass (the Raw Log/Bypass input choice — passthrough), 6 SamsungLog, 7 AppleLog2, 8 Pq (ST.2084 EOTF inverse, 1.0 = 203 nit reference white), 9 Hlg (ARIB STD-B67 inverse OETF, scene light), 10 InstaLog (Insta360 I-Log), 11 GpLog2 (GoPro GP-Log2)
uniform int uGamut;        // 1 = BT.2020 -> Rec.709 matrix, 2 = Apple Wide Gamut -> Rec.709
uniform mat3 uGm;          // row-major (uploaded with transpose)
uniform vec3 uGain;        // WB/temp/tint gains
uniform float uExposure;   // 2^ev

out vec4 oCol;

const float kR0 = -0.09023729;
const float kRt = 0.01974185;
const float kA  = 0.09271529;
const float kB  = 0.01384578;
const float kG  = 0.67291850;
const float kC  = 18.10531998;

float miLogToLinear(float x) {
    float kPt = kC * (kRt - kR0) * (kRt - kR0);
    if (x < 0.0) return kR0;
    if (x >= kPt) return pow(2.0, (x - kG) / kA) - kB;
    return sqrt(x / kC) + kR0;
}

// The MCRAW neutral develop proxy's curve, version 1 (core/src/Transfer.cpp
// mcrawProxyToLinear — the constants are the header's own): toe below code
// 0.5, log2 segment above, exact inverse on both sides. The anchors are
// EXACT: code 0.5 -> linear 1.0, code 1.0 -> linear 16.0 (linRef 15: the log
// segment spans one octave). A code above 1.0 decodes above linear 16
// (the encoder clamped; the decode never invents a cap).
float mcrawProxyToLinear(float code) {
    const float cutLin = 1.0, cutCode = 0.5, linRef = 15.0, logSlope = 0.5;
    if (code <= 0.0) return 0.0;
    if (code <= cutCode) {
        float t = code / cutCode;
        return t * t * cutLin;
    }
    float s = (code - cutCode) / logSlope;
    return cutLin + linRef * (pow(2.0, s) - 1.0);
}

// F-03 Group 1 (night 2026-11-29): Samsung Log decode — core/src/Transfer.cpp
// samsungLogToLinear, line for line. The whitepaper's lower piece is
// a2*log10(B2 - x) + Y2 (the MINUS is the load-bearing detail), so the
// inverse subtracts: B2 - 10^((y - Y2)/a2). Constants at the paper's
// printed precision (Table 1 anchors reproduced by test_transfer).
const float kSamX0 = -0.05;
const float kSamYt = 0.206561909;
const float kSamA1 = 0.258984868;
const float kSamB1 = 0.0003645;
const float kSamY1 = 0.720504856;
const float kSamA2 = -0.20942;
const float kSamB2 = 0.016904;
const float kSamY2 = -0.24597;

float samsungLogToLinear(float y) {
    if (y < 0.0) return kSamX0;
    if (y >= kSamYt) return pow(10.0, (y - kSamY1) / kSamA1) - kSamB1;
    return kSamB2 - pow(10.0, (y - kSamY2) / kSamA2);
}

// F-03 Group 1: Apple Log 2 decode — core/src/Transfer.cpp appleLog2ToLinear
// (the same math the LUT side's TransferId::AppleLog pins in Color.cpp).
const float kAp2R0 = -0.05641088;
const float kAp2C = 47.28711236;
const float kAp2Beta = 0.00964052;
const float kAp2Gamma = 0.08550479;
const float kAp2Delta = 0.69336945;
// The toe's top, PRE-COMPUTED: 47.28711236 * (0.01 - (-0.05641088))^2.
// A const-from-const initializer is NOT a constant expression on every
// driver (the Adreno of the 29-11 device tour rejected the multiplied
// form at shader compile — "assigning non-constant to 'const float'"
// at this line — while the JVM validator and other GPUs accept it);
// the literal keeps the value byte-identical and every driver happy.
const float kAp2Pt = 0.208555316;

float appleLog2ToLinear(float p) {
    if (p < 0.0) return kAp2R0;
    if (p >= kAp2Pt) return pow(2.0, (p - kAp2Delta) / kAp2Gamma) - kAp2Beta;
    return sqrt(p / kAp2C) + kAp2R0;
}

float spowf(float x, float e) {
    return x < 0.0 ? -pow(-x, e) : pow(x, e);
}

// BUG-03: the BT.2100 HDR input curves, core/src/Transfer.cpp's own math
// (pqDecodeNits / hlgDecodeScene) in GLSL float — the constants are BT.2100
// Table 5. PQ is the ST.2084 EOTF inverse (code -> nits) scaled into the
// working space at 1.0 = 203 nit BT.2408 reference white; HLG is the ARIB
// STD-B67 inverse OETF (signal -> scene light, NO OOTF — the display leg's
// own). Negative/NaN input clamps to black in both.
float pqDecodeNits(float code) {
    if (!(code >= 0.0)) return 0.0;
    if (code > 1.0) code = 1.0;
    // LOCAL floats, never const: the initializer depends on the PARAMETER
    // (pow(code, ...)), which is not a constant expression — the Adreno of
    // the 29-11 device tour rejected the const form at compile ("assigning
    // non-constant to 'const float'"); the m1/m2/c1/c2/c3 literals stay
    // const (pure literal arithmetic), the derived values are plain floats.
    const float m1 = 2610.0 / 16384.0, m2 = 2523.0 / 32.0;
    const float c1 = 3424.0 / 4096.0, c2 = 2413.0 / 128.0, c3 = 2392.0 / 128.0;
    float nm = pow(code, 1.0 / m2);
    float num = nm - c1;
    float den = c2 - c3 * nm;
    if (num <= 0.0 || den <= 0.0) return 0.0;
    return 10000.0 * pow(num / den, 1.0 / m1);
}

float hlgDecodeScene(float signal) {
    if (!(signal >= 0.0)) return 0.0;
    if (signal > 1.0) signal = 1.0;
    const float a = 0.17883277, b = 0.28466892, c = 0.55991073;
    if (signal < 0.5) return signal * signal / 3.0;
    return (exp((signal - c) / a) + b) / 12.0;
}

// (2026-12-05 fix) GLSL twins of core/src/Transfer.cpp instaLogToLinear /
// gpLog2ToLinear: commit a80ff9a4 wired ordinals 10/11 in EncodedColorSpec
// and Transfer.cpp, leaving uTransfer == 10/11 to fall through to the
// passthrough `return x;` below on GPU. Plain const-literal constants only
// (no const-from-param / const-from-const; Adreno driver legality rule).
const float kInstaToeCut = 0.154402;
const float kInstaToeBlack = 0.09055934;
const float kInstaToeSlope = 5.77837328;
const float kInstaLogAnchor = 0.623992;
const float kInstaLogSpan = 0.280055;
const float kInstaLogOffset = 0.01;

float instaLogToLinear(float y) {
    if (y < kInstaToeCut) return (y - kInstaToeBlack) / kInstaToeSlope;
    return pow(10.0, (y - kInstaLogAnchor) / kInstaLogSpan) - kInstaLogOffset;
}

const float kGp2Base = 600.0;
const float kGp2Grey = 0.0517;
const float kGp2SceneGrey = 0.18;

float gpLog2ToLinear(float v) {
    float l = (pow(kGp2Base, v) - 1.0) / (kGp2Base - 1.0);
    return l * (kGp2SceneGrey / kGp2Grey);
}

float decodeOne(float x) {
    if (uTransfer == 0) return miLogToLinear(x);
    if (uTransfer == 1) return x <= 0.081 ? x / 4.5 : spowf((x + 0.099) / 1.099, 1.0 / 0.45);
    if (uTransfer == 2) return x <= 0.040449936 ? x / 12.92 : spowf((x + 0.055) / 1.055, 2.4);
    if (uTransfer == 4) return mcrawProxyToLinear(x);
    // F-03 Group 1: the two phone-log curves' encoded entrances (the same
    // piecewise math as core, pure pow/exp — no transcendental parity risk
    // beyond the pow the MiLog leg already carries).
    if (uTransfer == 6) return samsungLogToLinear(x);
    if (uTransfer == 7) return appleLog2ToLinear(x);
    // BUG-03: the real BT.2100 HDR curves — PQ scaled to the 203-nit
    // reference-white working space, HLG the scene-light inverse OETF.
    // Ordinals re-anchored 8/9 in the rebase onto the F-03 merge.
    if (uTransfer == 8) return pqDecodeNits(x) / 203.0;
    if (uTransfer == 9) return hlgDecodeScene(x);
    // (2026-12-05 fix) Insta360 I-Log (10) and GoPro GP-Log2 (11) — must
    // match EncodedColorSpec.nativeTransfer and jni_bridge.cpp encodedTransferOf.
    if (uTransfer == 10) return instaLogToLinear(x);
    if (uTransfer == 11) return gpLog2ToLinear(x);
    // A2 (12-parity): uTransfer 5 (MiLogBypass) and 3 (Linear) both fall
    // through to the passthrough — the sample code IS the working-space value
    // (the Raw Log / Bypass input choice; Linear was always this shape).
    return x;
}

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    // Reduce first: Y = rounded mean of this pixel's N x N luma block; CbCr = rounded mean of the
    // N x N chroma block of this pixel's 2x2 pixel group (edge blocks average what exists).
    // N = 1 is the identity (one sample, mean = itself), exactly the full-size pass.
    float ySum = 0.0;
    float yCnt = 0.0;
    for (int j = 0; j < uReduce; ++j) {
        for (int i = 0; i < uReduce; ++i) {
            ivec2 s = p * uReduce + ivec2(i, j);
            if (s.x < uSrcSize.x && s.y < uSrcSize.y) {
                ySum += float(texelFetch(uY, s, 0).r >> uint(uShift));
                yCnt += 1.0;
            }
        }
    }
    float uSum = 0.0;
    float vSum = 0.0;
    float cCnt = 0.0;
    ivec2 cg = p / 2;
    for (int j = 0; j < uReduce; ++j) {
        for (int i = 0; i < uReduce; ++i) {
            ivec2 c = cg * uReduce + ivec2(i, j);
            if (c.x < uChromaSize.x && c.y < uChromaSize.y) {
                uvec2 cw = texelFetch(uC, c, 0).rg;
                uSum += float(cw.r >> uint(uShift));
                vSum += float(cw.g >> uint(uShift));
                cCnt += 1.0;
            }
        }
    }
    float yv = floor(ySum / yCnt + 0.5);
    float u = floor(uSum / cCnt + 0.5);
    float v = floor(vSum / cCnt + 0.5);
    float yc = (yv - uRange.x) / uRange.y;
    float cb = (u - uRange.z) / uRange.w;
    float cr = (v - uRange.z) / uRange.w;
    float r = yc + uCoef.x * cr;
    float g = yc - uCoef.y * cb - uCoef.z * cr;
    float b = yc + uCoef.w * cb;
    r = decodeOne(r);
    g = decodeOne(g);
    b = decodeOne(b);
    vec3 rgb = vec3(r, g, b);
    if (uGamut == 1 || uGamut == 2) rgb = uGm * rgb;
    rgb = rgb * uGain * uExposure;
    oCol = vec4(rgb, 1.0);
}
)";

GLuint compile(GLenum type, const char* src, std::string* detail) {
    GLuint s = glCreateShader(type);
    glShaderSource(s, 1, &src, nullptr);
    glCompileShader(s);
    GLint ok = 0;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[1024] = {0};
        glGetShaderInfoLog(s, sizeof(log), nullptr, log);
        if (detail) *detail = std::string("shader compile: ") + log;
        glDeleteShader(s);
        return 0;
    }
    return s;
}

}  // namespace

const char* encodedYuvFragmentSource() { return kFragment; }

void setEncodedYuvUniforms(unsigned int program, const EncodedYuvPassParams& pr) {
    const GLuint prog = program;
    const bool wide = pr.bitDepth > 8;
    const int cw = (pr.width + 1) / 2;
    const int ch = (pr.height + 1) / 2;
        // The oracle's constants (core/src/Transfer.cpp rangeFor / kCoeff*, the WB gain formula).
        const float scale = static_cast<float>(1 << (pr.bitDepth - 8));
        float offY, rangeY, offC, rangeC;
        if (pr.fullRange) {
            const float maxCode = static_cast<float>((1 << pr.bitDepth) - 1);
            offY = 0.0f; rangeY = maxCode; offC = 128.0f * scale; rangeC = maxCode;
        } else {
            offY = 16.0f * scale; rangeY = 219.0f * scale; offC = 128.0f * scale; rangeC = 224.0f * scale;
        }
        float coef[4] = {1.5748f, 0.187324f, 0.468124f, 1.8556f};  // BT.709
        if (pr.matrix == 0) { coef[0] = 1.402f;  coef[1] = 0.344136f; coef[2] = 0.714136f; coef[3] = 1.772f; }
        if (pr.matrix == 2) { coef[0] = 1.4746f; coef[1] = 0.164553f; coef[2] = 0.571353f; coef[3] = 1.8814f; }
        float gm[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
        const bool gamut = pr.primaries == 1 || pr.primaries == 2;
        if (gamut) {
            // F-03 Group 1: Apple Wide Gamut folds through the same
            // gamutToGamut dataset Color.cpp pins (kPAppleWg).
            const rawedit::GamutId from = pr.primaries == 2
                ? rawedit::GamutId::AppleWideGamut
                : rawedit::GamutId::Rec2020;
            rawedit::gamutToGamut(from, rawedit::GamutId::Rec709, gm);
        }
        const float t = pr.tempK - 5600.0f;
        const float gains[3] = {1.0f + t * 0.002f + pr.tint * 0.002f,
                                1.0f - pr.tint * 0.002f,
                                1.0f - t * 0.002f + pr.tint * 0.002f};
        const float exposure = std::pow(2.0f, pr.exposureEv);

        glUniform1i(glGetUniformLocation(prog, "uY"), 0);
        glUniform1i(glGetUniformLocation(prog, "uC"), 1);
        glUniform1i(glGetUniformLocation(prog, "uShift"), wide ? 16 - pr.bitDepth : 0);
        glUniform1i(glGetUniformLocation(prog, "uReduce"), pr.reduce);
        glUniform2i(glGetUniformLocation(prog, "uSrcSize"), pr.width, pr.height);
        glUniform2i(glGetUniformLocation(prog, "uChromaSize"), cw, ch);
        glUniform4f(glGetUniformLocation(prog, "uRange"), offY, rangeY, offC, rangeC);
        glUniform4f(glGetUniformLocation(prog, "uCoef"), coef[0], coef[1], coef[2], coef[3]);
        glUniform1i(glGetUniformLocation(prog, "uTransfer"), pr.transfer);
        glUniform1i(glGetUniformLocation(prog, "uGamut"),
                    gamut ? (pr.primaries == 2 ? 2 : 1) : 0);
        glUniformMatrix3fv(glGetUniformLocation(prog, "uGm"), 1, GL_TRUE, gm);
        glUniform3f(glGetUniformLocation(prog, "uGain"), gains[0], gains[1], gains[2]);
        glUniform1f(glGetUniformLocation(prog, "uExposure"), exposure);
}

namespace {

// One headless pass: EGL context, program, plane textures, a reduced RGBA32F target. Built once;
// [upload] and [draw] can then run per frame (the bench) or once (the parity run).
struct Pass {
    EglSession egl;
    GLuint prog = 0;
    GLuint tex[3] = {0, 0, 0};  // luma, chroma, target
    GLuint fbo = 0;
    bool wide = false;
    int bps = 1, cw = 0, ch = 0, stride = 0, uvStride = 0, outW = 0, outH = 0;
    EncodedYuvPassParams pr;
    const uint8_t* yPlane = nullptr;
    const uint8_t* cPlane = nullptr;

    ~Pass() {
        if (fbo) glDeleteFramebuffers(1, &fbo);
        if (tex[0]) glDeleteTextures(3, tex);
        if (prog) glDeleteProgram(prog);
    }

    bool init(const uint8_t* y, size_t yLen, const uint8_t* c, size_t cLen,
              const EncodedYuvPassParams& params, std::string* detail) {
        auto fail = [&](const std::string& why) { if (detail) *detail = why; return false; };
        pr = params;
        yPlane = y;
        cPlane = c;
        if (pr.width <= 0 || pr.height <= 0 || y == nullptr || c == nullptr) return fail("bad arguments");
        if (pr.bitDepth != 8 && pr.bitDepth != 10) return fail("bit depth is not 8 or 10");
        if (pr.reduce < 1 || pr.reduce > 32) return fail("reduce must be 1..32");
        wide = pr.bitDepth > 8;
        bps = wide ? 2 : 1;
        cw = (pr.width + 1) / 2;
        ch = (pr.height + 1) / 2;
        stride = pr.stride > 0 ? pr.stride : pr.width * bps;
        uvStride = pr.uvStride > 0 ? pr.uvStride : cw * 2 * bps;
        outW = (pr.width + pr.reduce - 1) / pr.reduce;
        outH = (pr.height + pr.reduce - 1) / pr.reduce;
        if (stride % bps != 0 || uvStride % (2 * bps) != 0) return fail("stride is not a whole number of texels");
        const long long yNeed = static_cast<long long>(pr.height - 1) * stride + static_cast<long long>(pr.width) * bps;
        const long long cNeed = static_cast<long long>(ch - 1) * uvStride + static_cast<long long>(cw) * 2 * bps;
        if (static_cast<long long>(yLen) < yNeed || static_cast<long long>(cLen) < cNeed)
            return fail("planes are smaller than the frame");

        std::string eglDetail;
        if (!egl.open(&eglDetail)) return fail("egl: " + eglDetail);
        const char* ext = reinterpret_cast<const char*>(glGetString(GL_EXTENSIONS));
        if (ext == nullptr || std::string(ext).find("GL_EXT_color_buffer_float") == std::string::npos)
            return fail("no EXT_color_buffer_float (RGBA32F not renderable)");

        GLuint vs = compile(GL_VERTEX_SHADER, kVertex, detail);
        if (!vs) return false;
        GLuint fs = compile(GL_FRAGMENT_SHADER, kFragment, detail);
        if (!fs) { glDeleteShader(vs); return false; }
        prog = glCreateProgram();
        glAttachShader(prog, vs);
        glAttachShader(prog, fs);
        glLinkProgram(prog);
        glDeleteShader(vs);
        glDeleteShader(fs);
        GLint linked = 0;
        glGetProgramiv(prog, GL_LINK_STATUS, &linked);
        if (!linked) return fail("program link failed");

        glGenTextures(3, tex);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
        glBindTexture(GL_TEXTURE_2D, tex[0]);
        glTexStorage2D(GL_TEXTURE_2D, 1, wide ? GL_R16UI : GL_R8UI, pr.width, pr.height);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glBindTexture(GL_TEXTURE_2D, tex[1]);
        glTexStorage2D(GL_TEXTURE_2D, 1, wide ? GL_RG16UI : GL_RG8UI, cw, ch);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glBindTexture(GL_TEXTURE_2D, tex[2]);
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA32F, outW, outH);
        glGenFramebuffers(1, &fbo);
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex[2], 0);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) return fail("framebuffer incomplete");
        return true;
    }

    void upload() {
        auto sub = [&](GLuint t, GLenum fmt, int w, int h, int rowTexels, const uint8_t* data) {
            glBindTexture(GL_TEXTURE_2D, t);
            glPixelStorei(GL_UNPACK_ROW_LENGTH, rowTexels);
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, fmt, wide ? GL_UNSIGNED_SHORT : GL_UNSIGNED_BYTE, data);
            glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
        };
        sub(tex[0], GL_RED_INTEGER, pr.width, pr.height, stride / bps, yPlane);
        sub(tex[1], GL_RG_INTEGER, cw, ch, uvStride / (2 * bps), cPlane);
    }

    void draw() {
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glViewport(0, 0, outW, outH);
        glUseProgram(prog);
        glActiveTexture(GL_TEXTURE0); glBindTexture(GL_TEXTURE_2D, tex[0]);
        glActiveTexture(GL_TEXTURE1); glBindTexture(GL_TEXTURE_2D, tex[1]);
        setEncodedYuvUniforms(prog, pr);
        glDisable(GL_BLEND);
        glDisable(GL_DEPTH_TEST);
        glDrawArrays(GL_TRIANGLES, 0, 3);
    }
};

double nowMsLocal() {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now().time_since_epoch()).count();
}

}  // namespace

bool runEncodedYuvPassHeadless(const uint8_t* yPlane, size_t yLen,
                               const uint8_t* cPlane, size_t cLen,
                               const EncodedYuvPassParams& params,
                               std::vector<float>* out, std::string* detail) {
    if (out == nullptr) { if (detail) *detail = "bad arguments"; return false; }
    Pass pass;
    if (!pass.init(yPlane, yLen, cPlane, cLen, params, detail)) return false;
    pass.upload();
    pass.draw();
    std::vector<float> rgba(static_cast<size_t>(pass.outW) * pass.outH * 4);
    glReadPixels(0, 0, pass.outW, pass.outH, GL_RGBA, GL_FLOAT, rgba.data());
    const GLenum err = glGetError();
    if (err != GL_NO_ERROR) {
        if (detail) { char b[48]; std::snprintf(b, sizeof(b), "gl error 0x%x", err); *detail = b; }
        return false;
    }
    const size_t n = static_cast<size_t>(pass.outW) * pass.outH;
    out->assign(n * 3, 0.0f);
    for (size_t i = 0; i < n; ++i) {
        (*out)[i * 3 + 0] = rgba[i * 4 + 0];
        (*out)[i * 3 + 1] = rgba[i * 4 + 1];
        (*out)[i * 3 + 2] = rgba[i * 4 + 2];
    }
    return true;
}

bool benchEncodedYuvPassHeadless(const uint8_t* yPlane, size_t yLen,
                                 const uint8_t* cPlane, size_t cLen,
                                 const EncodedYuvPassParams& params, int frames,
                                 double* uploadMs, double* drawMs, std::string* detail) {
    if (frames < 1 || uploadMs == nullptr || drawMs == nullptr) { if (detail) *detail = "bad arguments"; return false; }
    Pass pass;
    if (!pass.init(yPlane, yLen, cPlane, cLen, params, detail)) return false;
    double up = 0.0, dr = 0.0;
    for (int f = 0; f < frames; ++f) {
        const double t0 = nowMsLocal();
        pass.upload();
        glFinish();
        const double t1 = nowMsLocal();
        pass.draw();
        glFinish();
        const double t2 = nowMsLocal();
        up += t1 - t0;
        dr += t2 - t1;
    }
    *uploadMs = up / frames;
    *drawMs = dr / frames;
    return glGetError() == GL_NO_ERROR;
}

}  // namespace gles
