// WP 1.2 (docs/FEATURE_EXPANSION_PLAN.md §3.2, D3): the native layered
// composite — N Working16 layers (DWG / DI-log codes) placed on the project
// canvas, blended in scene linear (Normal, Add) or on DI-log codes (the
// artistic modes, blendSpace "di-log-v1"), re-encoded to a canvas-sized
// Working16 frame for the existing CPU project stage.
//
// Own EGL context (a 1x1 pbuffer through gles::EglSession, GlesPipeline.h);
// every pass renders into its own FBO. Shader text: CompositorShaders.h
// (single source, host-validated). CPU twin: data/timeline/
// LayerCompositorRef.kt (same math, double precision; the GpuParity
// harness's compositorParity case compares the two on a device).
//
// THREADING: single-thread contract (the engine rule). Create, use and
// destroy on ONE thread; every public call makes the context current on
// the calling thread first, so other GL sessions on the same thread are
// safe to interleave. The Kotlin wrapper (engine/NativeCompositor.kt)
// enforces the owner thread.
//
// Status vocabulary: compiles for Android; runtime behavior is
// DEVICE-TEST-PENDING (nothing calls it in the app until WP 1.3/1.4).

#pragma once

#include <cstdint>
#include <memory>
#include <string>
#include <vector>

#include <GLES3/gl31.h>

#include <rawedit/Result.h>

#include "GlesPipeline.h"

namespace rc {

using rawedit::Result;

// Ordinals are the wire between Kotlin (LayerCompositorRef.CompositeMode)
// and the shaders' uMode; never renumber.
enum class BlendMode : int {
    Normal = 0, Add = 1, Multiply = 2, Screen = 3, Overlay = 4, SoftLight = 5, Difference = 6, Luminosity = 7,
};

// The transition catalog (WP 2.2, TransitionShaders.h). Codes are the wire
// from Kotlin (TransitionRef.code = TransitionType's declaration order) and
// the shaders' uType; never renumber.
enum class TransitionKind : int {
    Crossfade = 0, DipBlack = 1, DipWhite = 2, AdditiveDissolve = 3, Flash = 4,
    WipeLeft = 5, WipeRight = 6, WipeUp = 7, WipeDown = 8,
    PushLeft = 9, PushRight = 10, PushUp = 11, PushDown = 12,
    IrisOpen = 13, IrisClose = 14, LumaWipe = 15,
    BlurDissolve = 16, WhipPanLeft = 17, WhipPanRight = 18,
};
constexpr int kTransitionKindCount = 19;

// The model's TransitionParams (data/timeline/TimelineTransition.kt); JNI
// unpacks TransitionRef.packParams' 8 floats into it.
struct TransitionParams {
    float softness = 0.02f;            // MASK edge softness (canvas fraction)
    float intensity = 1.0f;            // DIP_WHITE / FLASH white (scene linear)
    float radiusFraction = 0.025f;     // BLUR: largest radius (canvas height fraction)
    float blurLengthFraction = 0.35f;  // WHIP: largest motion-blur length (canvas fraction)
    bool logSpace = false;             // MixSpace.LOG
    bool lumaFromIncoming = true;
    bool invert = false;
};

// TransformMath.place's output, already in OUTPUT canvas pixels (the
// Kotlin side folds the preview-tier scale into the matrix).
struct Placement {
    float canvasToSource[9];         // row-major 3x3
    float clipL, clipT, clipR, clipB;  // sourceClip, buffer px
    int srcW, srcH;                  // the buffer this placement was made for
};

struct LayerDesc {
    int slot;
    Placement pl;
    float opacity;
    BlendMode mode;
};

struct TransitionDesc {
    int type;          // TransitionKind
    float p;           // eased progress 0..1
    TransitionParams params;
    int aSlot;         // < 0 = black (edge transition)
    int bSlot;         // < 0 = black
    Placement aPl, bPl;
    float opacity;
    BlendMode mode;
};

class TimelineCompositor {
public:
    // preferFloat32: RGBA32F accumulation when GL_EXT_color_buffer_float is
    // advertised (export); otherwise / when false, RGBA16F (preview).
    static Result<std::unique_ptr<TimelineCompositor>> create(int canvasW, int canvasH, int maxSlots,
                                                              bool preferFloat32 = true);

    // Working16: 3 interleaved uint16 per pixel (StageFrame.Working16), row 0 first.
    // PBO + glTexSubImage2D into an RGB16UI texture (re-allocated on a size change).
    Result<void> upload(int slot, const uint16_t* rgb, int w, int h);

    // Accumulation = background (DWG linear), alpha 1.
    Result<void> begin(const float bgLinear[3]);
    Result<void> drawLayer(const LayerDesc& d);
    Result<void> drawTransition(const TransitionDesc& d);  // the 19-type catalog (WP 2.2)
    // F3 frame blend: (1 - w) * A + w * B in linear, both through [pl].
    Result<void> drawBlendPair(int aSlot, int bSlot, float w, const Placement& pl, float opacity, BlendMode mode);

    // Canvas-sized Working16 (canvasW * canvasH * 3 values), DI-log re-encoded.
    Result<void> readWorking16(uint16_t* out);
    // Diagnostics only: the DI codes (clamped 0..1) as 8-bit grey-coded ARGB, nearest-resampled to w x h.
    Result<void> readArgbPreview(uint32_t* out, int w, int h);

    int canvasWidth() const { return canvasW_; }
    int canvasHeight() const { return canvasH_; }
    bool float32Accum() const { return float32_; }

    ~TimelineCompositor();
    TimelineCompositor(const TimelineCompositor&) = delete;
    TimelineCompositor& operator=(const TimelineCompositor&) = delete;

private:
    TimelineCompositor() = default;

    struct Slot {
        GLuint tex = 0;
        int w = 0;
        int h = 0;
    };
    struct Target {
        GLuint tex = 0;
        GLuint fbo = 0;
    };
    struct LayerProg {
        GLuint id = 0;
        GLint uSrc = -1, uM = -1, uClip = -1, uSpan = -1, uBlack = -1;
    };
    struct TransitionProg {
        GLuint id = 0;
        GLint uA = -1, uB = -1, uType = -1, uP = -1;
    };
    // The lazily linked transition programs (TransitionShaders.h); a missing
    // uniform stays -1 (glUniform* ignores it).
    enum TransitionProgram { kProgMix = 0, kProgMask, kProgPush, kProgWhip, kProgBlurDown, kProgBlurResolve, kProgCount };
    struct CatalogProg {
        GLuint id = 0;
        GLint uA = -1, uB = -1, uType = -1, uP = -1, uSize = -1, uLogSpace = -1, uIntensity = -1;
        GLint uSoft = -1, uDir = -1, uAspect = -1, uLumaFromB = -1, uInvert = -1, uQ = -1, uLen = -1;
        GLint uSrc = -1, uSrcSize = -1, uRatio = -1;
        GLint uL0 = -1, uL1 = -1, uSize0 = -1, uSize1 = -1, uScale0 = -1, uScale1 = -1, uW = -1;
    };
    static constexpr int kBlurLevels = 5;
    struct Level {
        Target t;
        int w = 0;
        int h = 0;
    };

    struct BlendProg {
        GLuint id = 0;
        GLint uLayer = -1, uBackdrop = -1, uOpacity = -1, uMode = -1;
    };
    struct StoreProg {
        GLuint id = 0;
        GLint uAccum = -1, uSize = -1;
    };

    Result<void> init(int canvasW, int canvasH, int maxSlots, bool preferFloat32);
    Result<void> makeCurrent();
    Result<void> checkSlot(int slot, const Placement& pl, const char* what) const;
    Result<void> sampleInto(const Target& dst, int slot, const Placement* pl);
    Result<void> mixInto(const Target& dst, const Target& a, const Target& b, int type, float p);
    Result<void> composite(const Target& layer, float opacity, BlendMode mode);
    Result<const CatalogProg*> catalog(int which);
    Result<void> catalogPass(int which, const Target& dst, const Target& a, const Target& b, const TransitionDesc& d,
                             float p, float q, float len);
    Result<void> ensurePyramid();
    Result<void> blurInto(const Target& dst, const Target& src, float radiusPx);
    Result<void> makeTarget(Target* t, int w, int h);
    Result<void> glStep(const char* op);
    void releaseGl();

    gles::EglSession egl_;
    int canvasW_ = 0;
    int canvasH_ = 0;
    bool float32_ = false;
    bool begun_ = false;
    int cur_ = 0;  // the accumulation's current ping-pong index

    std::vector<Slot> slots_;
    Target accum_[2];
    Target layerA_, layerB_, layerMix_;
    GLuint vao_ = 0;
    GLuint unpackPbo_ = 0;
    GLuint storeBuf_ = 0;
    LayerProg layer_;
    TransitionProg transition_;
    BlendProg blend_;
    StoreProg store_;
    CatalogProg catalog_[kProgCount];
    Level pyramid_[kBlurLevels];
    GLenum targetFormat_ = 0;
    std::vector<uint16_t> scratch_;  // readArgbPreview's Working16
};

}  // namespace rc
