// Production GPU preview session — the live-view counterpart of the
// develop session, riding the SAME develop chain through the shared
// pipeline.
//
// THE DEVELOP CHAIN LIVES IN THE SHARED PIPELINE (gles/GpuDevelopPipeline.
// {h,cpp}): the twelve chain programs (pre/post/tail + the four unsharp
// passes + the three NR passes + warp + store), every chain uniform
// location, the static texture-unit map (0 CFA / 1 pass source, also store
// + window / 2 scratch / 3 shading / 4 guide / 5 LUT), the texA/texB/texC +
// fboOf[] threading, the CFA/shading/LUT upload caches, the CPU-side
// stage-1/5/6 uniform math, the per-grade gating, the once-per-resolution
// allocation, the ES 3.1 + GL_EXT_color_buffer_float gates (checked in
// pipeline.init, in THIS context), and the whole PRE -> [NR] -> POST ->
// [unsharp] -> [WARP] -> TAIL draw sequence with its upload/develop span
// measurement. The pipeline object is constructed with THIS session's
// context current and is drawn SYNCHRONOUSLY on THIS session's GL thread —
// the two sessions' GL contexts and resources are never shared; the shared
// thing is the CODE.
//
// WHAT THIS TU KEEPS (the session's own tail, everything the pipeline
// cannot own because it is preview-specific): the session's own window-
// capable EGL (raw display/config/context/pbufferSurface handles, the
// config KEPT for eglCreateWindowSurface), the GL thread + the bounded
// one-job handoff (Render + Surface kinds) with the latched failure
// semantics (Render failures latch, Surface failures never), the session's
// OWN window program (the pipeline's vertex shader is pipeline-private),
// the window present (best-effort, never fails the frame) — SINCE
// WHITE-WINDOW ROUND 6 the FBO-twin shape: the window draw lands in the
// session's RGBA8 twin (the stats path's proven-healthy destination) and
// a shader-less glBlitFramebuffer presents it to the window surface; no
// fragment shader executes against the window surface — the stats pack
// (the session's own small RGBA8 scratch pair + FBOs + SSBO readback +
// toByte quantize + row-flip pack; glReadPixels is used NOWHERE except
// the DEBUG probe's two 1x1 reads — the recorded baseline invariant),
// and the statsMode readback mode (Off skips the stats draws + readback
// and publishes the honest 1x1 empty fallback).
//
// THREADING (the contract in one paragraph): open() spawns the GL thread;
// every EGL/GL call for the session's lifetime — including teardown — runs
// on that thread. renderFrame()/setSurface() may be called from any one
// other thread at a time (the engine thread + the UI thread); each BLOCKS
// until the GL thread finishes the one job — in-flight is bounded at
// exactly one by construction, there is no queue to overflow, and the
// preview wakes ALL waiters (two waiter threads). close() drains and
// joins the thread; it is idempotent and the destructor calls it.
//
// COLOR CONTRACT: the math is the pipeline's — unchanged from the SPLIT
// shape the develop session proved (the three-way split recomposes the
// fused DEVELOP_FRAGMENT BYTE-IDENTICALLY, the host-checked invariant; the
// full stage-by-stage contract lives in GlesDevelopSession.h). The window
// pass samples the developed texture (linear sdr-rgb, the tail's OETF
// already applied) through the uOrientation fold; the stats pass renders
// the SAME window pass at the small dims into the stats texture and
// quantizes with the SAME toByte tail.
//
// FAILURE SEMANTICS: a GL failure mid-render returns ok=false with the
// step named in [detail] AND LATCHES the session unhealthy — later
// renderFrame() calls fail fast with the same detail. A surface failure
// (setSurface) NEVER latches (the context is fine — the window isn't).
//
// Status vocabulary (the mission's honesty rule): this code COMPILES for
// Android but its runtime behavior is DEVICE-TEST-PENDING — the owner's
// GPU preview is the production proof. The math it runs is the math the
// harness already proved on device (developFragmentParity PASS).

#include "GlesPreviewSession.h"

// Pure planner (A1 async stats, 2026-11-23): the stats readback mode's
// vocabulary + the 2-slot fence-ring state machine draw 3 consumes —
// header-only, no GL follows suit with the sibling includes below.
#include "StatsRing.h"
// Pure planner (A2 GPU crop/straighten, 2026-11-23, guide A2): the
// window pass's crop frame plan — the cropped output dims, the auto-zoom
// and the cos/sin pair the window + stats draws upload as the crop
// uniforms. Header-only, no GL, the StatsRing.h precedent.
#include "GpuCropMap.h"
// Color model v2 F1-5: the NODES chain's parcel decode (the borrowed
// rawedit values the pipeline folds; the same honest refusals the JVM
// mirror's validate rides). Header-only.
#include "NodeParcel.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdio>
#include <mutex>
#include <string>
#include <thread>
#include <utility>

#include <EGL/egl.h>
// EGL_RECORDABLE_ANDROID (the config-class flag the develop session's
// working encoder window rides) lives only in the extension header —
// egl.h does not define it.
#include <EGL/eglext.h>
#include <GLES3/gl31.h>
#include <android/log.h>

// GL_EXT_disjoint_timer_query tokens (ES 3.0 lets the extension's
// TIME_ELAPSED target ride the core glBeginQuery/glEndQuery/
// glGetQueryObjectuiv entry points, so no proc-address lookup is needed).
#ifndef GL_TIME_ELAPSED_EXT
#define GL_TIME_ELAPSED_EXT 0x88BF
#endif
#ifndef GL_GPU_DISJOINT_EXT
#define GL_GPU_DISJOINT_EXT 0x8FBB
#endif

namespace gles {
namespace {

// The app's cumulative GPU time on the preview path (system monitor strip,
// 2026-11-23): device GPU-busy sysfs nodes are SELinux-blocked for apps, so
// the strip shows the app's OWN GPU share — the sum of every preview frame's
// GL_TIME_ELAPSED query, read back non-blocking a few frames later. Kotlin
// samples the counter once a second and divides the delta by wall time.
std::atomic<uint64_t> gPreviewGpuNanos{0};
std::atomic<bool> gPreviewGpuTimerOk{false};

// ---- GL helpers — verbatim from GlesPipeline.cpp's anonymous namespace
// ---- (same keep-in-sync rule). -------------------------------------------

struct GlShader {
    GLuint id = 0;
    ~GlShader() { if (id != 0) glDeleteShader(id); }
};

struct GlProgram {
    GLuint id = 0;
    ~GlProgram() { if (id != 0) glDeleteProgram(id); }
};

// First GL error after [op], or GL_NO_ERROR. Used only to name a failed
// step honestly in the report.
GLenum glErrorAfter(const char* op, std::string* detail) {
    const GLenum err = glGetError();
    if (err != GL_NO_ERROR && detail != nullptr && detail->empty()) {
        char buf[64];
        snprintf(buf, sizeof(buf), "%s: gl error 0x%04x", op, (unsigned)err);
        *detail = buf;
    }
    return err;
}

// Compile one shader of [type] from [source] (the caller-provided Kotlin
// text). Returns the GL name on success; 0 on failure (no leaks: the
// caller wraps the name in GlShader).
GLuint compileShader(GLenum type, const std::string& source, const char* stage,
                     std::string* detail) {
    GLuint id = glCreateShader(type);
    if (id == 0) {
        if (detail != nullptr && detail->empty()) *detail = std::string("glCreateShader ") + stage;
        return 0;
    }
    const char* src = source.c_str();
    glShaderSource(id, 1, &src, nullptr);
    glCompileShader(id);
    GLint compiled = GL_FALSE;
    glGetShaderiv(id, GL_COMPILE_STATUS, &compiled);
    if (compiled != GL_TRUE) {
        char log[512] = {0};
        GLsizei len = 0;
        glGetShaderInfoLog(id, sizeof(log) - 1, &len, log);
        if (detail != nullptr && detail->empty()) {
            *detail = std::string(stage) + "-compile: " + log;
        }
        glDeleteShader(id);
        return 0;
    }
    return id;
}

// Link [vert]+[frag] into a program. Returns 0 on failure (the caller
// wraps the name).
GLuint linkProgram(GLuint vert, GLuint frag, const char* stage, std::string* detail) {
    GLuint id = glCreateProgram();
    if (id == 0) {
        if (detail != nullptr && detail->empty()) *detail = std::string("glCreateProgram ") + stage;
        return 0;
    }
    glAttachShader(id, vert);
    glAttachShader(id, frag);
    glLinkProgram(id);
    GLint linked = GL_FALSE;
    glGetProgramiv(id, GL_LINK_STATUS, &linked);
    if (linked != GL_TRUE) {
        char log[512] = {0};
        GLsizei len = 0;
        glGetProgramInfoLog(id, sizeof(log) - 1, &len, log);
        if (detail != nullptr && detail->empty()) {
            *detail = std::string(stage) + "-link: " + log;
        }
        glDeleteProgram(id);
        return 0;
    }
    return id;
}

// linearToRec709 output is unclamped; clamp then quantize to 0..255 — the
// toByte tail verbatim from jni_bridge.cpp (which owns the text). The
// shader already applied linearToRec709 (uOetf=1); this quantize is the
// ONLY CPU-side per-pixel work on the stats readback.
inline uint8_t toByte(float rec709) {
    float v = rec709;
    if (v < 0.0f) v = 0.0f;
    if (v > 1.0f) v = 1.0f;
    return static_cast<uint8_t>(v * 255.0f + 0.5f);
}

// The published frame's long edge (the small stats pack the Compose
// overlays — zebra, scopes — consume). ~256 keeps the pack at a few
// hundred KB while giving the scopes a stable grid; the WINDOW present
// is the full preview-tier frame and never crosses this constant.
constexpr uint32_t kStatsLongEdge = 256;

// Microseconds between two steady_clock points — the span arithmetic for
// the result's four timing fields (the jni_bridge.cpp elapsedMs precedent,
// at microsecond resolution because the per-frame spans are ms-scale).
inline double elapsedUs(const std::chrono::steady_clock::time_point& a,
                        const std::chrono::steady_clock::time_point& b) {
    return std::chrono::duration<double, std::micro>(b - a).count();
}

} // namespace

// ---- THE WINDOW PROBE GATE (white-window round 2) -----------------------------
//
// The debug gate for the one-shot window readback (see GlesPreviewSession.h's
// setWindowProbeEnabled comment for the full evidence chain). The atomic
// lives HERE — next to its only consumer — and the JNI bridge's
// nativeSetPreviewWindowProbe stores it (the jni_bridge.cpp gStabDebugLog
// precedent, relocated to the consumer's TU): NativeSource's companion init
// calls the setter with BuildConfig.DEBUG at library load, so a release
// build reads ONE relaxed load per window draw and never reads a pixel.
std::atomic<bool> gWindowProbe{false};

void setWindowProbeEnabled(bool enabled) {
    gWindowProbe.store(enabled, std::memory_order_relaxed);
}

bool windowProbeEnabled() {
    return gWindowProbe.load(std::memory_order_relaxed);
}

int64_t previewGpuNanosTotal() {
    return gPreviewGpuTimerOk.load(std::memory_order_relaxed)
        ? static_cast<int64_t>(gPreviewGpuNanos.load(std::memory_order_relaxed))
        : -1;
}

// ---- Impl -----------------------------------------------------------------

struct PreviewSession::Impl {
    // --- GL-thread-owned state (touched ONLY on the GL thread; the mutex
    // --- guards only the handoff/latch fields below) ----------------------
    // The session's OWN EGL (EglSession in GlesPipeline.h is pbuffer-only;
    // a window needs the config KEPT — see openEglOnGlThread).
    EGLDisplay display = EGL_NO_DISPLAY;
    EGLConfig config = nullptr;
    EGLContext context = EGL_NO_CONTEXT;
    EGLSurface pbufferSurface = EGL_NO_SURFACE;
    EGLSurface windowSurface = EGL_NO_SURFACE;

    // The shared develop chain, constructed with THIS session's context
    // current. The pipeline owns the twelve chain+store programs, every
    // chain uniform location, the static texture-unit map, the CFA/shading/
    // LUT upload caches, the CPU-side uniform math, the per-grade gating,
    // the once-per-resolution allocation, and the whole draw sequence —
    // drawn synchronously on THIS GL thread. The session reads ONLY the
    // pipeline's public accessors (developTex, storeProgram, storeSizeLoc)
    // for its own window + stats passes.
    GpuDevelopPipeline pipeline;

    // The session's OWN window program (the pipeline's vertex shader is
    // pipeline-private): developed texture -> the window surface.
    GLuint windowProgram = 0;
    GLint windowSrcLoc = -1, windowSrcSizeLoc = -1, windowRectLoc = -1,
          windowOrientationLoc = -1;
    // The A2 crop uniform group (owner request 2026-11-23, guide A2):
    // WINDOW_FRAGMENT's six crop uniforms, looked up beside the four
    // above and set (window + stats draws) from gles::planCrop's frame
    // plan.
    GLint windowCropOnLoc = -1, windowCropRectLoc = -1, windowCropOutLoc = -1,
          windowCropZoomLoc = -1, windowCropCosLoc = -1, windowCropSinLoc = -1;
    // The A3 zebra uniform group (owner request 2026-11-23, guide A3):
    // WINDOW_FRAGMENT's four zebra uniforms, looked up beside the crop
    // group (the same all-uniforms-present guard) and set by the window
    // draw from the request — the stats draw pins uZebraOn to 0 so the
    // scopes stay CLEAN.
    GLint windowZebraOnLoc = -1, windowZebraThresholdLoc = -1,
          windowZebraPeriodLoc = -1, windowZebraAlphaLoc = -1;
    // The present filter (GPU preview blit fix, 2026-11-30): 1 on the
    // window draw (WINDOW_FRAGMENT's filteredSample), 0 on the stats draw
    // (the NEAREST read, the pack stays byte-identical).
    GLint windowFilterLoc = -1;

    // The stats pack's resources (the ONLY readback on this path):
    // statsTex is the window pass's stats target; statsScratchTex is the
    // store pass's throwaway color target (NEVER statsFbo, whose texture
    // is the source — a feedback loop); statsBuf is the small SSBO PAIR —
    // A1 async stats (owner request 2026-11-23, guide A1(b)): frame N
    // draws its pack into buf[N&1] and fences it; the NEXT async frame
    // publishes the (N-1)&1 pack only when that fence already signaled
    // (glClientWaitSync timeout 0 — NEVER blocks). The shared window/
    // store targets (statsTex/statsScratchTex/fbos) are NOT double-buffered
    // — only the SSBO pair is, per the guide: the window pass's draw and
    // the store pass's SSBO write both complete before the fence, and the
    // one-frame-older pack lives in the OTHER SSBO. statsFence mirrors the
    // pair; the StatsRingState ring drives every decision (gles/StatsRing.h,
    // the pure planner the desktop doctest locks). GL-thread-only state:
    // created, fenced, drained and deleted on this thread.
    GLuint statsTex = 0, statsScratchTex = 0;
    GLuint statsFbo = 0, statsScratchFbo = 0;
    GLuint statsBuf[2] = {0, 0};
    GLsync statsFence[2] = {nullptr, nullptr};
    StatsRingState statsRing{};

    uint32_t statsAllocW = 0, statsAllocH = 0;
    uint64_t statsBytes = 0;

    // THE WINDOW TWIN (white-window round 6): the RGBA8 texture+FBO the
    // window pass draws into before the shader-less glBlitFramebuffer to
    // the window surface — the stats path's own proven-healthy shape (the
    // same WINDOW_FRAGMENT, the same uRect/orientation fold, the same
    // texture unit), with the destination being an FBO instead of the EGL
    // window surface. The allocation is the stats allocation's
    // once-per-dims shape (delete + realloc when the WINDOW dims change,
    // keyed on the per-frame eglQuerySurface pair): the twin is
    // context-owned, so a surface re-attach at the same dims reuses it
    // and a dims change mid-attach reallocates it.
    GLuint twinTex = 0, twinFbo = 0;
    uint32_t twinAllocW = 0, twinAllocH = 0;

    // THE PROBE'S DEVELOP-READ FBO (white-window round 7): a throwaway
    // framebuffer that attaches the PIPELINE'S develop texture itself as
    // its color attachment, so the probe's third read can glReadPixels
    // the develop texture's own center texel DIRECTLY — no draw, no
    // sampler, no filter, no orientation fold, no aspect-fit rect; a
    // different mechanism entirely from the window draw the twin and the
    // window both consume. THE ROUND-6 STOP CONDITION demanded it: the
    // replay read twin=(255,255,255) rgb=(255,255,255) — "impossible"
    // per the stats pack's same-frame health — and the round-7 brief's
    // two candidate readings (a binding-order readback bug in the probe;
    // a chain skip leaving the develop texture unwritten on realloc
    // frames) are both DEAD host-side (the twin read pins
    // GL_READ_FRAMEBUFFER=twinFbo BEFORE the blit ever touches the READ
    // binding, and draw() has NO chain skip — the TAIL pass always
    // writes developTex, ok=true proves it ran; see
    // GpuDevelopPipeline.h's DrawResult comment). The develop texture's
    // own pixel is therefore the ONE reading that can still discriminate:
    //   tex COLOR + twin WHITE -> the develop texture is healthy and the
    //     WINDOW draw itself produces white into FBOs on this driver
    //     despite the healthy stats pass — diff the twin draw against the
    //     stats draw (the round-8 job);
    //   tex WHITE -> the develop texture itself is white on the probe
    //     frames — the chain DID leave something undefined (or produced
    //     white), whatever the host-side reading said, and the realloc=
    //     flag on the line correlates the frames;
    //   tex COLOR + twin COLOR + rgb WHITE -> the blit/window-write path
    //     — round 8 goes to the Kotlin SurfaceView side.
    // The FBO is created lazily INSIDE the probe block (debug-only; a
    // release build never allocates it) and re-attached to the CURRENT
    // develop texture every probed frame — the pipeline's realloc hands
    // out a NEW texture name, and a stale attachment would read the
    // DELETED texture (a use-after-free the readback could not trust).
    // Teardown deletes it with the session's own objects.
    GLuint probeReadFbo = 0;

    // The window probe's one-shot latches (GL-thread state; the
    // white-window round-2 debug instrument — see setWindowProbeEnabled's
    // header comment). [probeGeometryLogged] fires the per-attach geometry
    // line once (runSurfaceJob resets it on every attach); [probeW/H]
    // re-arm the pixel line when the develop resolution changes — the
    // session is clip-agnostic (the clip rides each request), so the
    // resolution is the honest per-stream key: one probe line per clip
    // shape per attach, none per frame.
    bool probeGeometryLogged = false;
    uint32_t probeW = 0, probeH = 0;

    // GPU time measurement (system monitor): a ring of TIME_ELAPSED
    // queries, one per frame, harvested when their result is available —
    // never a blocking read. Only one TIME_ELAPSED query may be active at a
    // time; runJob's FrameGpuTimer scope owns it.
    static constexpr int kGpuQueryCount = 4;
    bool timerQueryOk = false;
    GLuint gpuQueries[kGpuQueryCount] = {};
    bool gpuQueryPending[kGpuQueryCount] = {};
    int gpuQueryNext = 0;
    void harvestGpuQueries();

    // A1 async stats (owner request 2026-11-23, guide A1(b)): the stats
    // ring's drain — deletes both fences and resets the pure state, so no
    // fence survives a non-async frame (off, sync, realloc, teardown).
    // GL-thread-only (like every stats resource); a leaked fence is a
    // crash later, the guide's pitfall.
    void drainStatsRing();

    // The first-frame fence's latch (white-window round 5, kept through
    // round 6, GL-thread state): the develop resolution whose first
    // window-bound write last paid the glFinish() in runJob (round 5:
    // the direct draw; round 6: the blit — the window-bound write
    // either way) — 0/0 means no frame has paid it on this attach
    // (runSurfaceJob resets it on every attach; a develop resolution
    // change re-arms it). Deliberately NOT the debug probe's latch: the
    // fence runs in RELEASE builds too — the probe is the instrument,
    // the fence is the fix (see runJob's window-pass block).
    uint32_t fencedW = 0, fencedH = 0;

    // The probe's second-shot latch (white-window round 5, GL-thread
    // state, DEBUG probe only — the fence above is the release-side fix).
    // [probeSecondShot] is true on exactly ONE frame after the first
    // pixel line of each attach/resolution has fired (the first line
    // sets it; the second line clears it), so the device replay shows
    // BOTH the first frame's rgb AND the second frame's rgb — the
    // first-present mechanism's on-device confirmation: a white/partial
    // FIRST line with a colored SECOND line is the broken-first-present
    // signature, whatever the display does. A resolution change re-arms
    // the whole ladder (probeW/H reset re-fires the first line).
    bool probeSecondShot = false;

    // GRADE-CHANGE RE-ARM (2026-11-23, owner report: the GPU preview does not
    // change when a develop slider moves; DEBUG probe only). [probeGradeHash]
    // is the hash of the develop controls the GPU actually decoded on the
    // last probed frame; a different hash re-arms BOTH probes (the pass
    // probe and the window probe) for that frame so one slider move leaves
    // a before/after pair of "pass probe:" + "window probe:" lines carrying
    // the grade summary. [probeGradeAt] rate-limits the re-arm to one per
    // kProbeGradeGapMs (a drag would otherwise pay six float readbacks per
    // frame).
    uint64_t probeGradeHash = 0;
    std::chrono::steady_clock::time_point probeGradeAt{};
    static constexpr int kProbeGradeGapMs = 150;

    // --- Handoff state (guarded by [mutex]) --------------------------------
    std::mutex mutex;
    std::condition_variable cvRequest;
    std::condition_variable cvDone;
    std::thread glThread;
    bool threadRunning = false;
    enum class JobKind { None, Render, Surface, InitNodes };
    // The ONE in-flight job (bounded by construction: both callers wait
    // for the slot to be free, fill it under the mutex, and block on
    // cvDone until the GL thread clears it — at most one job is ever in
    // flight, and waiting callers are contenders, not a queue).
    JobKind pendingKind = JobKind::None;
    const PreviewFrameRequest* pendingReq = nullptr;
    PreviewFrameResult* pendingRes = nullptr;
    ANativeWindow* pendingWindow = nullptr;      // attach: non-null; destroy: null
    bool* pendingSurfaceOk = nullptr;
    std::string* pendingSurfaceDetail = nullptr;
    // F1-5: the InitNodes job's posted arguments (the GL-thread compile
    // door; the sources are COPIES the job owns - the caller may return
    // before the job runs).
    std::string pendingNodesSource, pendingVertexSource, pendingTailDrtSource;
    bool* pendingNodesOk = nullptr;
    std::string* pendingNodesDetail = nullptr;
    GpuDevelopPipeline::NodesLimits* pendingNodesLimits = nullptr;
    // F1-5: the color model parcel's OWNED state (setColorModelParcel's
    // buffers - the F1-6 binding's chain lives here, swapped under the
    // mutex, read by renderFrame's request fold; the pipeline's request
    // borrows pointers into THESE, per the borrowed-chain contract).
    std::vector<rawedit::GradeNode> colorNodes;
    std::vector<float> colorDrtUniforms;
    uint64_t colorChainHash = 0;
    int colorOutputMode = 0;
    bool colorNodesActive = false;
    std::atomic<int> manualRotationDeg{0};
    bool closeRequested = false;
    // Latched RENDER failure (the header's failure semantics; surface
    // failures never touch this).
    bool healthyFlag = true;
    std::string failureDetail;

    // --- GL-thread methods (called only from the GL thread) ----------------
    bool openEglOnGlThread(std::string* detail);
    void releaseEglOnGlThread();
    bool initOnGlThread(const std::string& vertexSource,
                        const std::string& vertex310Source,
                        const std::string& preFragmentSource,
                        const std::string& postFragmentSource,
                        const std::string& tailFragmentSource,
                        const std::string& sharpnessHSource,
                        const std::string& sharpnessVSource,
                        const std::string& detailHSource,
                        const std::string& detailVSource,
                        const std::string& warpFragmentSource,
                        const std::string& nrChromaHSource,
                        const std::string& nrChromaVSource,
                        const std::string& nrLumaSource,
                        const std::string& storeFragmentSource,
                        const std::string& windowFragmentSource,
                        std::string* detail);
    void runSurfaceJob(ANativeWindow* window, bool& ok, std::string& detail);
    void runJob(const PreviewFrameRequest& req, PreviewFrameResult& out);
    void teardownOnGlThread();
    // The thread's whole life: serve jobs until close.
    void glThreadLoop();
};
// ---- The session's own EGL ---------------------------------------------------
//
// Mirrors EglSession::open/release (GlesPipeline.cpp — the grafika
// topology) with exactly two preview differences: EGL_SURFACE_TYPE asks
// for EGL_WINDOW_BIT | EGL_PBUFFER_BIT, and the CHOSEN CONFIG IS KEPT
// (eglCreateWindowSurface needs it later; EglSession discards it because
// a pbuffer-only session never creates a window surface).
//
// THE CONFIG MATCH (white-window round 4, 2026-11-17): the app has TWO
// EGL-window-surface draws and only one of them works on the failing
// Adreno — the develop session's encoder blit (the owner's exports are
// correct) and THIS session's window pass (white). Four rounds of device
// evidence narrowed the divergence to the CONFIG CLASS: round 2's probe
// read rgb=(255,255,255) at the uRect center PRE-swap (the DRAW produces
// white into the window surface, not composition), round 3's clean-entry
// fix + self-diagnosing probe replayed with the white UNCHANGED and the
// entry line reading
//   entry[scissor=0 box=(0,0,1,1) blend=0 depth=0 stencil=0
//   mask=(1,1,1,1)]  ->  all GL spec defaults
// — per the round-3 brief's own decision rule the entire GL-state class
// is ruled out. The one line-level difference left between the two
// window-surface paths is the config: the encoder blit's config carries
// EGL_RECORDABLE_ANDROID=1 (GlesPipeline.cpp EglSession::open,
// recordable=true — the grafika/MediaCodec convention), this one did
// not. The attrib is added HERE so the preview's window surface shares
// the encoder blit's proven config class; it is a config-selection
// attribute only (harmless for SurfaceView windows on modern Android —
// the same Xiaomi EGL that device-proves the encoder path accepted this
// exact attrib list in the develop session's config). The 1x1 pbuffer
// below is created from the SAME config on the working path — a
// recordable config still allocates it.

bool PreviewSession::Impl::openEglOnGlThread(std::string* detail) {
    const char* step = "eglGetDisplay";
    display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (display == EGL_NO_DISPLAY) goto fail;
    step = "eglInitialize";
    if (!eglInitialize(display, nullptr, nullptr)) goto fail;
    step = "eglChooseConfig";
    {
        const EGLint configAttribs[] = {
            EGL_RED_SIZE, 8,
            EGL_GREEN_SIZE, 8,
            EGL_BLUE_SIZE, 8,
            EGL_ALPHA_SIZE, 8,
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
            EGL_SURFACE_TYPE, EGL_WINDOW_BIT | EGL_PBUFFER_BIT,
            // THE CONFIG MATCH: the encoder blit's proven config class —
            // see the block comment above for the four-round evidence.
            EGL_RECORDABLE_ANDROID, EGL_TRUE,
            EGL_NONE,
        };
        EGLint n = 0;
        if (!eglChooseConfig(display, configAttribs, &config, 1, &n) || n < 1) {
            goto fail;
        }
        step = "eglCreateContext";
        const EGLint ctxAttribs[] = {
            EGL_CONTEXT_CLIENT_VERSION, 3,
            EGL_NONE,
        };
        context = eglCreateContext(display, config, EGL_NO_CONTEXT, ctxAttribs);
        if (context == EGL_NO_CONTEXT) goto fail;
        step = "eglCreatePbufferSurface";
        const EGLint surfAttribs[] = {
            EGL_WIDTH, 1,
            EGL_HEIGHT, 1,
            EGL_NONE,
        };
        pbufferSurface = eglCreatePbufferSurface(display, config, surfAttribs);
        if (pbufferSurface == EGL_NO_SURFACE) goto fail;
    }
    step = "eglMakeCurrent";
    if (!eglMakeCurrent(display, pbufferSurface, pbufferSurface, context)) goto fail;
    return true;
fail:
    if (detail != nullptr) *detail = step;
    return false;
}

void PreviewSession::Impl::releaseEglOnGlThread() {
    // Exact reverse of open (grafika release topology), extended for the
    // window surface. Safe on a partially-opened session: every handle
    // starts as its *_NO_* value.
    if (display != EGL_NO_DISPLAY) {
        eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (windowSurface != EGL_NO_SURFACE) eglDestroySurface(display, windowSurface);
        if (pbufferSurface != EGL_NO_SURFACE) eglDestroySurface(display, pbufferSurface);
        if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context);
        eglReleaseThread();
        eglTerminate(display);
    }
    windowSurface = EGL_NO_SURFACE;
    pbufferSurface = EGL_NO_SURFACE;
    context = EGL_NO_CONTEXT;
    display = EGL_NO_DISPLAY;
    config = nullptr;
}

// ---- The GL thread's whole life ----------------------------------------------

void PreviewSession::Impl::glThreadLoop() {
    // Entered with the context live (or already failed at init) and the
    // lock NOT held. open() waits for init's outcome before returning;
    // close() joins us. Every EGL/GL call for the session's lifetime —
    // including teardown — happens on THIS thread.
    std::unique_lock<std::mutex> lock(mutex);
    while (true) {
        cvRequest.wait(lock, [&]() {
            return closeRequested || pendingKind != JobKind::None;
        });
        if (closeRequested && pendingKind == JobKind::None) break;

        // Run the job with the lock RELEASED (healthy()/close() must stay
        // live from other threads during the render, and the render can
        // take tens of milliseconds). The pending pointers still point
        // into the blocked caller's frame — safe because that caller is
        // parked on cvDone until we clear the slot below.
        const JobKind kind = pendingKind;
        const PreviewFrameRequest* req = pendingReq;
        PreviewFrameResult* res = pendingRes;
        ANativeWindow* window = pendingWindow;
        bool* surfaceOk = pendingSurfaceOk;
        std::string* surfaceDetail = pendingSurfaceDetail;
        bool* nodesOk = pendingNodesOk;
        std::string* nodesDetail = pendingNodesDetail;
        GpuDevelopPipeline::NodesLimits* nodesLimits = pendingNodesLimits;
        // The InitNodes job takes the posted source copies BY MOVE (the
        // job owns them from here; the pending slots clear below).
        std::string nodesSource = std::move(pendingNodesSource);
        std::string vertexSource = std::move(pendingVertexSource);
        std::string tailDrtSource = std::move(pendingTailDrtSource);
        pendingNodesSource.clear();
        pendingVertexSource.clear();
        pendingTailDrtSource.clear();
        lock.unlock();
        if (kind == JobKind::Surface) {
            runSurfaceJob(window, *surfaceOk, *surfaceDetail);
        } else if (kind == JobKind::InitNodes) {
            *nodesOk = pipeline.initNodes(nodesSource, vertexSource,
                                          tailDrtSource, nodesLimits,
                                          nodesDetail);
        } else {
            runJob(*req, *res);
        }
        lock.lock();
        // Publish under the lock AND latch RENDER failures (the header's
        // semantics): a mid-render GL failure makes the session unhealthy
        // — later renderFrame() calls fail fast with the same detail, and
        // the Kotlin gate falls the preview back to CPU with this reason.
        // A SURFACE job's failure is NOT latched (the context is fine —
        // the surface isn't; the UI retries or falls back).
        if (kind == JobKind::Render && !res->ok) {
            healthyFlag = false;
            if (failureDetail.empty()) failureDetail = res->detail;
        }
        pendingKind = JobKind::None;
        pendingReq = nullptr;
        pendingRes = nullptr;
        pendingWindow = nullptr;
        pendingSurfaceOk = nullptr;
        pendingSurfaceDetail = nullptr;
        pendingNodesOk = nullptr;
        pendingNodesDetail = nullptr;
        pendingNodesLimits = nullptr;
        // notify_ALL, not notify_one: unlike M3's single-caller handoff,
        // TWO threads can be parked on cvDone at once (the engine thread
        // waiting for the slot in renderFrame, the UI thread waiting for
        // the slot in setSurface). notify_one could wake the wrong waiter
        // and leave the other asleep past a now-true predicate (a lost
        // wakeup until the next job — possibly forever). All waiters
        // re-check their predicates; the losers go back to sleep.
        cvDone.notify_all();
        // Loop: drain any close requested while the job ran.
    }
    // Exit path: closeRequested && the slot is free. Tear down the GL
    // state NOW, on this thread, in the lock-free window before close()
    // joins us (releaseEglOnGlThread is idempotent — safe for the Impl's
    // POD members afterwards).
    lock.unlock();
    teardownOnGlThread();
}

// ---- open -------------------------------------------------------------------

std::unique_ptr<PreviewSession> PreviewSession::open(
        const std::string& vertexSource,
        const std::string& vertex310Source,
        const std::string& preFragmentSource,
        const std::string& postFragmentSource,
        const std::string& tailFragmentSource,
        const std::string& sharpnessHSource,
        const std::string& sharpnessVSource,
        const std::string& detailHSource,
        const std::string& detailVSource,
        const std::string& warpFragmentSource,
        const std::string& nrChromaHSource,
        const std::string& nrChromaVSource,
        const std::string& nrLumaSource,
        const std::string& storeFragmentSource,
        const std::string& windowFragmentSource,
        std::string* detail) {
    std::unique_ptr<PreviewSession> session(new PreviewSession);
    session->impl_ = std::unique_ptr<Impl>(new Impl);
    Impl* impl = session->impl_.get();

    // The GL thread: opens the context + compiles on itself (EGL
    // confinement), reports the outcome through a dedicated init
    // handshake, then serves jobs until close. open() blocks until init
    // reports.
    std::mutex initMutex;
    std::condition_variable initCv;
    bool initReported = false;
    bool initOk = false;
    std::string initDetail;

    // Capture list is explicit on purpose: [impl] and the fifteen sources
    // BY VALUE (a `[&]` would dangle — this thread outlives open()'s frame),
    // the init-handshake locals by reference (safe: each is touched exactly
    // once, before the notify, and open() does not return until the
    // notification arrives).
    impl->glThread = std::thread(
        [impl, vertexSource, vertex310Source, preFragmentSource,
         postFragmentSource, tailFragmentSource, sharpnessHSource,
         sharpnessVSource, detailHSource, detailVSource, warpFragmentSource,
         nrChromaHSource, nrChromaVSource, nrLumaSource, storeFragmentSource,
         windowFragmentSource, &initMutex,
         &initCv, &initReported, &initOk, &initDetail]() {
            std::string d;
            const bool ok = impl->initOnGlThread(
                vertexSource, vertex310Source, preFragmentSource,
                postFragmentSource, tailFragmentSource, sharpnessHSource,
                sharpnessVSource, detailHSource, detailVSource,
                warpFragmentSource, nrChromaHSource, nrChromaVSource,
                nrLumaSource, storeFragmentSource, windowFragmentSource, &d);
            // Report init's outcome to open() FIRST, then serve the loop
            // (or exit it on failure — open() joins the thread below).
            {
                std::lock_guard<std::mutex> lock(initMutex);
                initOk = ok;
                initDetail = d;
                initReported = true;
            }
            initCv.notify_one();
            if (!ok) {
                // Latch the failure so the loop exits without ever serving
                // a job (nothing can be pending — renderFrame/setSurface
                // are unreachable until open returns success) and
                // healthy() reports false with the reason.
                std::lock_guard<std::mutex> lock(impl->mutex);
                impl->closeRequested = true;
                impl->healthyFlag = false;
                impl->failureDetail = d;
            }
            impl->glThreadLoop();
        });

    // Wait for init's outcome (the handshake locals are safe to capture
    // by reference precisely because of this wait).
    {
        std::unique_lock<std::mutex> lock(initMutex);
        initCv.wait(lock, [&]() { return initReported; });
    }
    if (!initOk) {
        if (detail != nullptr) *detail = initDetail;
        // The thread latched closeRequested itself; join it (its teardown
        // already ran inside glThreadLoop's exit path).
        if (impl->glThread.joinable()) impl->glThread.join();
        return nullptr;
    }
    {
        std::lock_guard<std::mutex> lock(impl->mutex);
        impl->threadRunning = true;
    }
    return session;
}

bool PreviewSession::Impl::initOnGlThread(
        const std::string& vertexSource,
        const std::string& vertex310Source,
        const std::string& preFragmentSource,
        const std::string& postFragmentSource,
        const std::string& tailFragmentSource,
        const std::string& sharpnessHSource,
        const std::string& sharpnessVSource,
        const std::string& detailHSource,
        const std::string& detailVSource,
        const std::string& warpFragmentSource,
        const std::string& nrChromaHSource,
        const std::string& nrChromaVSource,
        const std::string& nrLumaSource,
        const std::string& storeFragmentSource,
        const std::string& windowFragmentSource,
        std::string* detail) {
    // --- EGL (THIS context, not the probe's) ---------------------------------
    std::string d;
    if (!openEglOnGlThread(&d)) {
        *detail = "egl: " + d;
        return false;
    }
    // OES_texture_float_linear is a FILTER choice, not a gate: without it
    // RGBA32F is only NEAREST-filterable. Read HERE, in THIS context —
    // never trust a probe's throwaway one. THE NEAREST PIN (owner device
    // evidence 2026-11-15, the white window): the verdict is deliberately
    // NOT fed to the develop texture's filter anymore — the Config below
    // pins NEAREST unconditionally. The failing Adreno ADVERTISES the
    // extension (the probe reads true), yet the WINDOW pass's LINEAR
    // reads of the RGBA32F develop texture painted WHITE frame after
    // frame (771 renders, zero GL errors, healthy stats packs) while the
    // SAME texture through the SAME shader fed draw 3's stats pack real
    // content — the two draws differ ONLY in the destination framebuffer
    // (runJob draw 2: GL_FRAMEBUFFER 0, the window surface; draw 3:
    // statsFbo), and the destination-dependent sampler path is the one
    // leg LINEAR broke. NEAREST is the encoder blit's proven sampling
    // shape. The probe read stays as the honest capability record for
    // the day the pin lifts.
    const GLubyte* e = glGetString(GL_EXTENSIONS);
    const std::string extensions = e != nullptr ? reinterpret_cast<const char*>(e) : "";
    const bool floatLinearAdvertised =
        extensions.find("GL_OES_texture_float_linear") != std::string::npos;
    (void)floatLinearAdvertised;  // recorded above; never fed — the pin
    timerQueryOk = extensions.find("GL_EXT_disjoint_timer_query") != std::string::npos;
    if (timerQueryOk) {
        glGenQueries(kGpuQueryCount, gpuQueries);
        if (glGetError() != GL_NO_ERROR) timerQueryOk = false;
    }
    gPreviewGpuTimerOk.store(timerQueryOk, std::memory_order_relaxed);

    // --- the shared develop chain, compiled ONCE by the pipeline ------------
    // The pipeline owns the twelve chain+store programs, every chain uniform
    // location, the static texture-unit map, the upload caches, the CPU-side
    // uniform math, the per-grade gating, the once-per-resolution allocation,
    // and the whole draw sequence. This preview passes withStoreScratch=false:
    // its stats store pass runs at the SMALL dims against the session's OWN
    // stats scratch FBO + SSBO, so the pipeline's full-res store scratch is
    // never allocated.
    GpuDevelopPipeline::Config config;
    config.developLinearFilter = false;  // THE NEAREST PIN — see the probe
                                         // comment above; the LINEAR read of
                                         // the RGBA32F develop texture painted
                                         // the window WHITE on the failing
                                         // Adreno (device evidence
                                         // 2026-11-15), NEAREST is the blit's
                                         // proven shape
    config.withStoreScratch = false;  // the stats pack is session-owned
    config.asyncDrtBake = true;       // F1-8e: the interactive preview bakes the OpenDRT table off the GL thread
    if (!pipeline.init(vertexSource, vertex310Source, preFragmentSource,
                      postFragmentSource, tailFragmentSource, sharpnessHSource,
                      sharpnessVSource, detailHSource, detailVSource,
                      warpFragmentSource, nrChromaHSource, nrChromaVSource,
                      nrLumaSource, storeFragmentSource, config, detail)) {
        return false;
    }

    // --- the session's OWN window program, compiled ONCE --------------------
    // The pipeline's vertex shader is pipeline-private; the window pass
    // links against this session's own plain 300es vertex compile.
    GlShader vertShader;
    vertShader.id = compileShader(GL_VERTEX_SHADER, vertexSource, "vertex", detail);
    if (vertShader.id == 0) return false;
    GlShader windowFragShader;
    windowFragShader.id = compileShader(GL_FRAGMENT_SHADER, windowFragmentSource, "window-fragment", detail);
    if (windowFragShader.id == 0) return false;
    windowProgram = linkProgram(vertShader.id, windowFragShader.id, "window", detail);
    if (windowProgram == 0) return false;
    // Program ownership is already in the Impl; the GlShader guards
    // deleting the SHADER objects at scope exit is correct OpenGL — an
    // attached shader stays flagged-alive until its program dies.

    windowSrcLoc = glGetUniformLocation(windowProgram, "uSrc");
    windowSrcSizeLoc = glGetUniformLocation(windowProgram, "uSrcSize");
    windowRectLoc = glGetUniformLocation(windowProgram, "uRect");
    windowOrientationLoc = glGetUniformLocation(windowProgram, "uOrientation");
    // The A2 crop uniform group (2026-11-23, guide A2): looked up beside
    // the four above, inside the SAME all-uniforms-present guard — an
    // optimized-out crop uniform (a dead crop branch) must fail loudly,
    // exactly like the half-texel clamp's uSrcSize comment says.
    windowCropOnLoc = glGetUniformLocation(windowProgram, "uCropOn");
    windowCropRectLoc = glGetUniformLocation(windowProgram, "uCropRect");
    windowCropOutLoc = glGetUniformLocation(windowProgram, "uCropOut");
    windowCropZoomLoc = glGetUniformLocation(windowProgram, "uCropZoom");
    windowCropCosLoc = glGetUniformLocation(windowProgram, "uCropCos");
    windowCropSinLoc = glGetUniformLocation(windowProgram, "uCropSin");
    // The A3 zebra uniforms (2026-11-23, guide A3): looked up beside the
    // crop group, inside the SAME all-uniforms-present guard — an
    // optimized-out zebra uniform (a dead zebra branch) must fail loudly,
    // exactly like the crop uniforms above it.
    windowZebraOnLoc = glGetUniformLocation(windowProgram, "uZebraOn");
    windowZebraThresholdLoc = glGetUniformLocation(windowProgram, "uZebraThreshold");
    windowZebraPeriodLoc = glGetUniformLocation(windowProgram, "uZebraPeriod");
    windowZebraAlphaLoc = glGetUniformLocation(windowProgram, "uZebraAlpha");
    windowFilterLoc = glGetUniformLocation(windowProgram, "uFilter");
    if (windowSrcLoc < 0 || windowSrcSizeLoc < 0 || windowRectLoc < 0 ||
        windowOrientationLoc < 0 ||
        windowCropOnLoc < 0 || windowCropRectLoc < 0 || windowCropOutLoc < 0 ||
        windowCropZoomLoc < 0 || windowCropCosLoc < 0 || windowCropSinLoc < 0 ||
        windowZebraOnLoc < 0 || windowZebraThresholdLoc < 0 ||
        windowZebraPeriodLoc < 0 || windowZebraAlphaLoc < 0 ||
        windowFilterLoc < 0) {
        *detail = "shader-contract: missing a window uniform";
        return false;
    }

    // --- static texture-unit bindings (the unit assignment never changes) --
    // The chain's unit map (0 CFA / 1 pass source / 2 scratch / 3 shading /
    // 4 guide / 5 LUT) is pinned by pipeline.init. The preview pins ONLY its
    // own window program's uSrc: the same pass-source unit — the texture
    // bound there at draw time is the pipeline's develop texture.
    glUseProgram(windowProgram);
    glUniform1i(windowSrcLoc, 1); // window source: GL_TEXTURE1 (the same
                                    // "pass source texture" unit; the
                                    // texture bound there at draw time is
                                    // whichever pass reads it)
    glUseProgram(0);
    return true;
}

// ---- the surface job ------------------------------------------------------------
//
// OWNERSHIP: the caller transferred its ANativeWindow reference at
// setSurface() entry; THIS job is the served path, so the release happens
// here, on the GL thread, on EVERY attach path (success and failure —
// eglCreateWindowSurface acquires the window's own reference on success,
// so ours is redundant; on failure nothing else holds it). A DESTROY
// carries no reference. The fast-refusal paths (closed / unhealthy
// session) release on the CALLING thread instead — see setSurface().

void PreviewSession::Impl::runSurfaceJob(ANativeWindow* window,
                                         bool& ok, std::string& detail) {
    if (window == nullptr) {
        // DESTROY: always processes (even on a latched-unhealthy session —
        // teardown must be able to release the window whatever happened
        // to the render path). Honor the SurfaceHolder contract: by the
        // time this returns, the EGL window surface is gone.
        if (windowSurface != EGL_NO_SURFACE) {
            eglMakeCurrent(display, pbufferSurface, pbufferSurface, context);
            eglDestroySurface(display, windowSurface);
            windowSurface = EGL_NO_SURFACE;
        }
        ok = true;
        return;
    }
    // ATTACH (replace semantics when one is already attached).
    eglMakeCurrent(display, pbufferSurface, pbufferSurface, context);
    if (windowSurface != EGL_NO_SURFACE) {
        eglDestroySurface(display, windowSurface);
        windowSurface = EGL_NO_SURFACE;
    }
    EGLSurface created = eglCreateWindowSurface(display, config, window, nullptr);
    if (created == EGL_NO_SURFACE) {
        // NOT latched (the header's rule): the context is fine — the
        // surface isn't; the UI retries or falls back.
        detail = "eglCreateWindowSurface";
        ANativeWindow_release(window);
        ok = false;
        return;
    }
    if (!eglMakeCurrent(display, created, created, context)) {
        eglDestroySurface(display, created);
        detail = "eglMakeCurrent(window)";
        ANativeWindow_release(window);
        ok = false;
        return;
    }
    windowSurface = created;
    // VSYNC-ALIGNED PRESENTS (white-window round 5, 2026-11-17 — KEPT
    // through round 6; round 5's replay read shot=1 AND shot=2 both white,
    // so this fix's class is dead, but a vsync-aligned present stays the
    // honest present discipline and costs nothing against the tens-of-ms
    // develop chain). This
    // call used to read eglSwapInterval(display, 0) under the comment
    // "Non-blocking presents: the preview pump is the rate authority (the
    // bounded handoff must not park the engine thread on vsync); the
    // compositor latches the latest frame." That reasoning was wrong
    // about WHERE the pump's authority lives: the pump is the rate
    // authority for ISSUING renders, and it stays so — renderFrame()
    // blocks on the bounded one-job handoff, so at most one render is
    // ever in flight and no queue of presents can pile up behind vsync.
    // What interval 0 bought was presents that outrun vsync — and what it
    // cost is the owner's center-then-whole clue: on zebra toggling "once
    // the CENTER of the video (a square) renders, then everything" — the
    // FIRST present after an eligibility flip latches a buffer whose
    // rasterization has not completed (no vsync alignment; this driver's
    // interval-0 fast path skips the first-present fence discipline a
    // compliant queue would keep — the acquire-fence contract a
    // SurfaceFlinger latch waits on), so the compositor shows whatever
    // gralloc handed it: partial content (the center square) or the
    // buffer's initial contents (white). Subsequent presents converge
    // (the queue drains, the latches align) — exactly the observed
    // arrive-late behavior, which round 5's replay then REFUTED as the
    // mechanism (two consecutive whites): the observed healing moments
    // were RE-ATTACHES, not frame-index convergence. The five-dead-class
    // chain that ends in round 6's twin+blit rewrite: the filter class
    // (round 1's NEAREST pin — white persisted), the composition class
    // (round 2's probe read the white IN the back buffer, pre-swap), the
    // GL-state class (round 3's entry[...] read all spec defaults), the
    // config class (round 4's recordable=1 confirmed — white persisted),
    // and the timing class (round 5's shot=1 AND shot=2 both white).
    // Round 6's twin+blit rewrite (runJob's window-pass block) is what
    // the five-way elimination earned. A vsync-aligned present stays the
    // compositor's own latch contract regardless; the driver's internals
    // are unverifiable host-side — the device replay is the proof. The
    // pump's latency budget is unaffected in practice: the develop chain
    // already costs tens of ms per frame, so the pump never outpaced
    // vsync in the first place.
    eglSwapInterval(display, 1);
    // The window probe re-arms on every attach (white-window round 2): a
    // new surface is a new stream, so the first window pass after this
    // attach logs the geometry line and probes the twin + window pixel
    // pair again (round 6's two-read line). The latches are GL-thread
    // state and this runs on the GL thread. The round-5 second-shot
    // latch re-arms with them (a new attach's ladder starts at shot 1).
    probeGeometryLogged = false;
    probeW = 0;
    probeH = 0;
    probeSecondShot = false;
    // The first-frame fence re-arms with it: a new surface is a new
    // first present (see the fencedW/H field comment).
    fencedW = 0;
    fencedH = 0;
    ANativeWindow_release(window);
    ok = true;
}

// ---- the frame job ------------------------------------------------------------

void PreviewSession::Impl::harvestGpuQueries() {
    for (int i = 0; i < kGpuQueryCount; ++i) {
        if (!gpuQueryPending[i]) continue;
        GLuint available = 0;
        glGetQueryObjectuiv(gpuQueries[i], GL_QUERY_RESULT_AVAILABLE, &available);
        if (available == 0) continue;
        GLuint ns = 0;
        glGetQueryObjectuiv(gpuQueries[i], GL_QUERY_RESULT, &ns);
        gpuQueryPending[i] = false;
        GLint disjoint = 0;
        glGetIntegerv(GL_GPU_DISJOINT_EXT, &disjoint);
        if (disjoint == 0) {
            gPreviewGpuNanos.fetch_add(ns, std::memory_order_relaxed);
        }
    }
    while (glGetError() != GL_NO_ERROR) {}  // never leak into the frame's checks
}

void PreviewSession::Impl::drainStatsRing() {
    // A1 async stats (owner request 2026-11-23): StatsRing.h's drain
    // invariant, executed — every sync, off, and realloc frame calls this
    // BEFORE its own work, and teardown calls it before the SSBOs die, so
    // a fence never outlives the frame class that created it. Deleting a
    // sync object is spec-clean regardless of its signaled state.
    for (int i = 0; i < 2; ++i) {
        if (statsFence[i] != nullptr) {
            glDeleteSync(statsFence[i]);
            statsFence[i] = nullptr;
        }
    }
    statsRing = StatsRingState{};
}

void PreviewSession::Impl::runJob(const PreviewFrameRequest& req,
                                   PreviewFrameResult& out) {
    // The frame's GPU-time scope (system monitor): harvests finished
    // queries, begins this frame's TIME_ELAPSED query when its ring slot is
    // free, and ends it on EVERY exit path (destructor) — the whole frame's
    // GL work (chain, present, stats) lands inside it.
    struct FrameGpuTimer {
        Impl& s;
        bool active = false;
        explicit FrameGpuTimer(Impl& self) : s(self) {
            if (!s.timerQueryOk) return;
            s.harvestGpuQueries();
            const int slot = s.gpuQueryNext;
            if (s.gpuQueryPending[slot]) return;  // GPU >4 frames behind: skip
            glBeginQuery(GL_TIME_ELAPSED_EXT, s.gpuQueries[slot]);
            if (glGetError() != GL_NO_ERROR) return;
            active = true;
        }
        ~FrameGpuTimer() {
            if (!active) return;
            glEndQuery(GL_TIME_ELAPSED_EXT);
            while (glGetError() != GL_NO_ERROR) {}
            s.gpuQueryPending[s.gpuQueryNext] = true;
            s.gpuQueryNext = (s.gpuQueryNext + 1) % kGpuQueryCount;
        }
    } frameGpuTimer(*this);
    // The whole chain — the input contract, the CPU-side uniform math, the
    // once-per-resolution allocation, the shading + LUT upload caches, the
    // PRE -> [NR] -> POST -> [unsharp] -> [WARP] -> TAIL draw sequence with
    // the upload/develop span measurement — runs in the shared pipeline
    // (gles/GpuDevelopPipeline.cpp), synchronously on THIS GL thread with
    // this session's context current.
    // WW8 per-pass probe: armed on exactly the frames the window probe
    // below will log (same latch condition, keyed on the request's dims —
    // the develop dims draw() will report), so each "window probe: shot="
    // line is preceded by that frame's "pass probe:" lines. DEBUG-only via
    // the same windowProbeEnabled() gate; release builds never arm it.
    // GRADE-CHANGE RE-ARM (2026-11-23): see probeGradeHash. Computed once
    // per frame, DEBUG only (the gate short-circuits in release).
    bool gradeProbeFire = false;
    if (windowProbeEnabled() && windowSurface != EGL_NO_SURFACE) {
        const uint64_t gh = gradeProbeHash(req);
        const auto nowTp = std::chrono::steady_clock::now();
        if (gh != probeGradeHash &&
            nowTp - probeGradeAt >= std::chrono::milliseconds(kProbeGradeGapMs)) {
            gradeProbeFire = true;
            probeGradeHash = gh;
            probeGradeAt = nowTp;
        }
    }
    if (windowProbeEnabled() && windowSurface != EGL_NO_SURFACE &&
        (!probeGeometryLogged || probeW != req.info.width ||
         probeH != req.info.height || probeSecondShot || gradeProbeFire)) {
        pipeline.armPassProbe();
    }
    const GpuDevelopPipeline::DrawResult r = pipeline.draw(req);
    out.uploadUs = r.uploadUs;  // set right after the pipeline's CFA upload —
                               // survives a mid-chain draw failure, 0 only
                               // on the input-contract refusal (the original
                               // shape)
    if (!r.ok) {
        out.detail = r.detail;
        return;
    }
    const uint32_t w = r.width;
    const uint32_t h = r.height;
    out.developW = w;
    out.developH = h;
    out.developUs = r.developUs;
    // The pipeline's realloc flag — read here, near its ONLY consumer (the
    // debug probe pixel line, which prints realloc= on the line with the
    // three-way pixel pair). The "chain ran or skipped" question the
    // round-7 brief asked to thread: ok ITSELF is the ran flag (the TAIL
    // pass is unconditional — see GpuDevelopPipeline.h's DrawResult
    // comment); develReallocated is the real once-per-dims state worth
    // reporting, the frame the develop texture was deleted + re-created.
    const bool developReallocatedThisFrame = r.developReallocated;
    // The orientation fold's input: container orientation + manual rotation delta, normalized to
    // 0/90/180/270. Folding the manual delta here lets the SurfaceView present upright pixels directly
    // (Android's SurfaceView ignores Compose graphicsLayer rotationZ).
    const int orient =
        (((req.info.orientationDeg + manualRotationDeg.load(std::memory_order_relaxed)) % 360) + 360) % 360;
    // THE A2 CROP FRAME PLAN (owner request 2026-11-23, guide A2): the
    // pure planner's verdict for THIS frame — the cropped output dims,
    // the auto-zoom and the cos/sin pair every crop uniform below reads.
    // Computed ONCE, right after the develop dims are known, because
    // BOTH the window draw (aspect rect over the CROPPED dims) and the
    // stats draw (stats dims from the same cropped dims) consume the
    // plan; the params are already mapRect'ed (GpuCropMap.requestCrop
    // Kotlin-side — CropState's mapping, single-sourced JVM-side) and
    // the identity request plans the full upright dims with uCropOn 0 (a
    // crop-inactive frame stays byte-identical to the pre-A2 pass).
    const uint32_t uprightW0 = (orient == 90 || orient == 270) ? h : w;
    const uint32_t uprightH0 = (orient == 90 || orient == 270) ? w : h;
    const gles::CropFramePlan crop = gles::planCrop(
        uprightW0, uprightH0, req.cropActive, req.cropParams);
    // The timing spans' clock (the original's function-scope alias,
    // kept at the same scope the kept tail uses it in).
    using SteadyClock = std::chrono::steady_clock;

    // --- draw 2: the WINDOW present (only when a window surface is current)
    // --- — SINCE ROUND 6 THE FBO-TWIN + BLIT SHAPE: the draw lands in the
    // --- RGBA8 twin (the stats path's proven-healthy destination), the
    // --- twin blits to the window surface; BEST-EFFORT — never fails the
    // --- frame, never latches (the stats pack below is the render's
    // --- contract; a dead/dying surface is the UI's lifecycle signal, not
    // --- a pipeline error) ---------------------------------------------
    const SteadyClock::time_point tPresent0 = SteadyClock::now();
    if (windowSurface != EGL_NO_SURFACE) {
        EGLint winW = 0, winH = 0;
        if (eglQuerySurface(display, windowSurface, EGL_WIDTH, &winW) &&
            eglQuerySurface(display, windowSurface, EGL_HEIGHT, &winH) &&
            winW > 0 && winH > 0) {
            out.surfaceW = static_cast<uint32_t>(winW);
            out.surfaceH = static_cast<uint32_t>(winH);
            // Upright dims (90/270 swap), aspect-fit letterbox rect.
            // SINCE A2 (2026-11-23, guide A2): when the crop plan is
            // ACTIVE the rect fits the CROPPED output dims — the draw
            // covers exactly the selected region, aspect-fit, and the
            // crop uniforms below carry the map; the uOrientation fold
            // still runs (the source is still sensor-space). Crop-off
            // keeps today's upright math verbatim (planCrop's identity
            // arm fills the same upright dims, so reading the plan
            // unconditionally changes nothing there).
            const uint32_t uprightW = (orient == 90 || orient == 270) ? h : w;
            const uint32_t uprightH = (orient == 90 || orient == 270) ? w : h;
            const float fitW = static_cast<float>(crop.active ? crop.outW : uprightW);
            const float fitH = static_cast<float>(crop.active ? crop.outH : uprightH);
            const float scale = std::fmin(
                static_cast<float>(winW) / fitW,
                static_cast<float>(winH) / fitH);
            const float rectW = fitW * scale;
            const float rectH = fitH * scale;
            const float rectX = (static_cast<float>(winW) - rectW) * 0.5f;
            const float rectY = (static_cast<float>(winH) - rectH) * 0.5f;
            // THE ENTRY-STATE CAPTURE (white-window round 3, DEBUG-only,
            // the same gate and the same one-shot latches as the pixel
            // probe below): the brief's candidate (a) verdict —
            // glIsEnabled(GL_SCISSOR_TEST) + glGetIntegerv(GL_SCISSOR_BOX)
            // at draw-2 entry tells all — extended to every candidate
            // (blend, depth, stencil, the color write mask). Read BEFORE
            // the clean entry below resets anything, so the probe line
            // reports the state this draw INHERITED (the chain's TAIL +
            // whatever the driver left on the window-surface path), not
            // the state this pass pins. Runs ONLY on the frame the probe
            // will log (the latch condition is frozen into probeThisFrame;
            // the latches are written only inside the probe block below),
            // so a release build and a mid-playback frame pay nothing.
            // THE SECOND-SHOT ARM (white-window round 5): probeSecondShot
            // keeps the probe alive for exactly ONE frame after the first
            // pixel line of each attach/resolution — the round-5 replay
            // must show BOTH the first frame's rgb AND the second frame's
            // rgb (the first-present mechanism's on-device signature: a
            // white/partial first line with a colored second line).
            const bool probeThisFrame = windowProbeEnabled() &&
                (!probeGeometryLogged || probeW != w || probeH != h ||
                 probeSecondShot || gradeProbeFire);
            GLboolean entryScissor = GL_FALSE;
            GLboolean entryBlend = GL_FALSE;
            GLboolean entryDepth = GL_FALSE;
            GLboolean entryStencil = GL_FALSE;
            GLint entryScissorBox[4] = {0, 0, 0, 0};
            GLint entryColorMask[4] = {0, 0, 0, 0};
            if (probeThisFrame) {
                entryScissor = glIsEnabled(GL_SCISSOR_TEST);
                glGetIntegerv(GL_SCISSOR_BOX, entryScissorBox);
                entryBlend = glIsEnabled(GL_BLEND);
                entryDepth = glIsEnabled(GL_DEPTH_TEST);
                entryStencil = glIsEnabled(GL_STENCIL_TEST);
                glGetIntegerv(GL_COLOR_WRITEMASK, entryColorMask);
                while (glGetError() != GL_NO_ERROR) {}  // swallow the
                    // queries' own errors — the draw's error check below
                    // stays the only error the frame reports
            }
            // THE CLEAN ENTRY (white-window round 3, kept through round 6):
            // the probe read rgb=(255,255,255) at the uRect center from the
            // window's back buffer PRE-swap while the SAME windowProgram +
            // developTex + near-identical uniforms drew HEALTHY into the
            // stats FBO — the divergence was the DESTINATION, and the
            // round-3 fixes below pinned every state class dead. NOTHING
            // in app/src/main/cpp/ ever calls glEnable / glDisable /
            // glScissor / glColorMask (the grep is empty), so no app
            // code authors any poison candidate — the chain's TAIL
            // (GpuDevelopPipeline.cpp draw 11) leaves only program /
            // texture-unit / FBO / viewport state, ALL of which this
            // pass resets below. These five calls pin the GL spec
            // DEFAULTS explicitly, so no driver-level non-default state
            // can clip, blend, depth-test, stencil-test, or mask the
            // draw's writes into the twin or the blit's writes into the
            // window. Round 6 keeps them deliberately: the twin is a
            // fresh FBO destination (no undefined-initial-contents
            // concern the way an EGL window buffer has), but the blit
            // still writes the window surface, and any unwritten region
            // of either reads as its initial contents — the pins make
            // the twin's content exactly the draw's fragment output and
            // nothing else.
            glDisable(GL_SCISSOR_TEST);  // a stale scissor rect is the
                                        // one clip that leaves the
                                        // buffer's initial white showing
            glDisable(GL_BLEND);         // blending against the buffer's
                                        // undefined initial contents is
                                        // undefined output
            glDisable(GL_DEPTH_TEST);    // the pass has no depth buffer;
                                        // a leftover test discards
            glDisable(GL_STENCIL_TEST);  // same, the stencil leg
            glColorMask(GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);  // a masked
                                        // channel is an unwritten
                                        // channel
            // --- THE FBO TWIN (white-window round 6): the present path's
            // --- rewrite — the hammer the five-way elimination earned.
            // --- Five classes are PROVEN dead on-device, each with its
            // --- probe line: the filter class (round 1's NEAREST pin —
            // --- white persisted), the composition class (round 2's probe
            // --- read the white IN the back buffer, pre-swap), the
            // --- GL-state class (round 3's entry line read all spec
            // --- defaults), the config class (round 4's recordable=1
            // --- confirmed on the attach line — white persisted), and the
            // --- first-present timing class (round 5's shot=1 AND shot=2
            // --- BOTH white — the white persists across consecutive
            // --- frames; the healing moments the owner saw were
            // --- RE-ATTACHES, not frame-index convergence). THE CONSTANT:
            // --- the SAME windowProgram + developTex + uniform family
            // --- draws HEALTHY into the stats FBO (RGBA8 — the zebra
            // --- strip shows real content on the very frames the window
            // --- reads white) and WHITE into the EGL window surface. The
            // --- window pass's own execution against the window surface
            // --- is the only suspect left, so it never runs there again:
            // --- the pass draws into an RGBA8 FBO TWIN at the window's
            // --- dims — the stats path's own proven-healthy shape, the
            // --- ONLY difference from the old draw being the destination
            // --- — and the twin is then glBlitFramebuffer'd to the window
            // --- surface (shader-less, same dims, full-buffer rects, no
            // --- orientation fold — the fold already happened in the
            // --- draw). The allocation is the stats allocation's
            // --- once-per-dims shape keyed on the window dims (the
            // --- per-frame eglQuerySurface pair): a re-attach at the
            // --- same dims reuses the twin, a dims change reallocates.
            bool twinOk = true;
            if (twinAllocW != static_cast<uint32_t>(winW) ||
                twinAllocH != static_cast<uint32_t>(winH)) {
                if (twinTex != 0) { glDeleteTextures(1, &twinTex); twinTex = 0; }
                if (twinFbo != 0) { glDeleteFramebuffers(1, &twinFbo); twinFbo = 0; }
                twinAllocW = 0;
                twinAllocH = 0;
                glGenTextures(1, &twinTex);
                glActiveTexture(GL_TEXTURE1);
                glBindTexture(GL_TEXTURE_2D, twinTex);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8,
                               static_cast<GLsizei>(winW),
                               static_cast<GLsizei>(winH));
                if (glErrorAfter("glTexStorage2D(RGBA8 twin)", &out.detail) != GL_NO_ERROR) {
                    twinOk = false;
                } else {
                    glGenFramebuffers(1, &twinFbo);
                    glBindFramebuffer(GL_FRAMEBUFFER, twinFbo);
                    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0,
                                           GL_TEXTURE_2D, twinTex, 0);
                    if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
                        if (out.detail.empty()) {
                            out.detail = "window present: twin fbo incomplete";
                        }
                        twinOk = false;
                    } else {
                        twinAllocW = static_cast<uint32_t>(winW);
                        twinAllocH = static_cast<uint32_t>(winH);
                    }
                }
            }
            // The present legs run ONLY on a healthy twin — a failed
            // allocation leaves presented=false with the step named in
            // [detail] (the present is best-effort; the stats pass below
            // still publishes). The draw, the blit, the probe and the
            // swap all live inside the guard: nothing ever executes a
            // fragment shader with the window surface as its
            // framebuffer.
            if (twinOk) {
                // The window draw, INTO THE TWIN: the same
                // WINDOW_FRAGMENT, the same uRect/orientation fold, the
                // same texture unit — the letterbox rect is the SAME
                // rect (the twin is at the window's dims, so the blit
                // below is 1:1 and the window shows the identical
                // letterboxed image).
                glUseProgram(windowProgram);
                glActiveTexture(GL_TEXTURE1);
                glBindTexture(GL_TEXTURE_2D, pipeline.developTex());
                glBindFramebuffer(GL_FRAMEBUFFER, twinFbo);  // the twin, NOT the window
                glViewport(0, 0, winW, winH);
                glUniform2i(windowSrcSizeLoc,
                            static_cast<GLint>(w), static_cast<GLint>(h));
                glUniform4f(windowRectLoc, rectX, rectY, rectW, rectH);
                glUniform1i(windowOrientationLoc, orient);
                // THE A2 CROP UNIFORMS (2026-11-23, guide A2): the frame
                // plan's values, set beside the existing three on the
                // window draw. The identity plan carries the full rect +
                // zoom 1 — values uCropOn = 0 never reads, so a
                // crop-inactive frame stays byte-identical to the
                // pre-A2 pass.
                glUniform1i(windowCropOnLoc, crop.active ? 1 : 0);
                glUniform4f(windowCropRectLoc,
                            crop.rectX, crop.rectY, crop.rectW, crop.rectH);
                glUniform2f(windowCropOutLoc,
                            static_cast<GLfloat>(crop.outW),
                            static_cast<GLfloat>(crop.outH));
                glUniform1f(windowCropZoomLoc, crop.zoom);
                glUniform1f(windowCropCosLoc, crop.cos);
                glUniform1f(windowCropSinLoc, crop.sin);
                // THE A3 ZEBRA UNIFORMS (2026-11-23, guide A3): the four
                // knobs from the request, set on the WINDOW draw only —
                // the stripes live in the displayed pixels here, and the
                // request's values are single-sourced Kotlin-side
                // (ZebraOverlay/FrameHistogram threads them through the
                // JNI seam). zebraOn false keeps the frame byte-identical
                // to the pre-A3 pass (the shader's gate folds).
                glUniform1i(windowZebraOnLoc, req.zebraOn ? 1 : 0);
                glUniform1i(windowZebraThresholdLoc, req.zebraThreshold);
                glUniform1i(windowZebraPeriodLoc, req.zebraPeriod);
                glUniform1f(windowZebraAlphaLoc, req.zebraAlpha);
                // THE PRESENT FILTER (GPU preview blit fix, 2026-11-30):
                // the window draw resamples with manual bilinear (and a
                // footprint grid when minifying) instead of the NEAREST
                // read that stair-stepped the GPU preview next to the CPU
                // Image's bilinear draw of the SAME-size frame.
                glUniform1i(windowFilterLoc, 1);
                glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
                // The draw's own error check runs FIRST — the probe below
                // drains GL errors (its own), and a drain before this
                // check would swallow a draw error and fake drawOk.
                const bool drawOk =
                    glErrorAfter("glDrawArrays(window twin)", &out.detail) ==
                    GL_NO_ERROR;
                // THE PROBE'S TWIN READ (round 6): read the twin FIRST —
                // the pre-blit readback, what the draw PRODUCED. Same
                // 1x1-at-rect-center shape as the window read; the READ
                // binding is the twin (the draw left the twin bound as
                // the plain framebuffer). One read per probed frame per
                // side, and only on probed frames — a release build never
                // reads a pixel. The probe swallows its own GL error so
                // the blit's error check below stays the only error the
                // present reports.
                GLubyte twinPx[4] = {0, 0, 0, 0};
                if (probeThisFrame) {
                    const GLint probeX = static_cast<GLint>(rectX + rectW * 0.5f);
                    const GLint probeY = static_cast<GLint>(rectY + rectH * 0.5f);
                    // (a) THE TWIN READ, BINDING-PINNED (round 7's fix for
                    // reading 1, though the round-6 shape already had it):
                    // GL_READ_FRAMEBUFFER is EXPLICITLY pinned to the twin
                    // BEFORE this glReadPixels — and this read runs BEFORE
                    // the blit below, so no blit binding can leak into it
                    // (reading 1's "the twin read may have read the window"
                    // is dead: the pin is here, the blit is BELOW, and the
                    // window read re-pins READ=0 explicitly — every white
                    // observation is real, one per side).
                    glBindFramebuffer(GL_READ_FRAMEBUFFER, twinFbo);
                    glReadPixels(probeX, probeY, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE,
                                 twinPx);
                    while (glGetError() != GL_NO_ERROR) {}  // swallow the probe's own
                }
                // (c) THE DEVELOP TEXTURE'S OWN PIXEL (round 7's third
                // reading): attach the pipeline's develop texture to the
                // probe's throwaway FBO and read its CENTER texel
                // directly — GL_RGBA/GL_FLOAT from the RGBA32F texture,
                // the SAME toByte quantize the stats pack uses, no draw,
                // no sampler, no filter, no fold. Independent of BOTH the
                // window draw (which the twin consumes) and the stats
                // window pass (whose health the stats pack already
                // proved): this reading names the develop texture's TRUE
                // content on the probe frame. Runs AFTER the twin's read
                // under this Debug-only latch; the error drain last keeps
                // the draw's own error check above the only draw error.
                // A failed read reports tex=(-1,-1,-1) on the line (the
                // invalid-fbo sentinel), never a quiet white.
                GLubyte devPx[3] = {0, 0, 0};
                bool devReadOk = false;
                if (probeThisFrame) {
                    if (probeReadFbo == 0) {
                        glGenFramebuffers(1, &probeReadFbo);
                    }
                    glBindFramebuffer(GL_FRAMEBUFFER, probeReadFbo);
                    glFramebufferTexture2D(GL_FRAMEBUFFER,
                                           GL_COLOR_ATTACHMENT0,
                                           GL_TEXTURE_2D,
                                           pipeline.developTex(), 0);
                    devReadOk =
                        glCheckFramebufferStatus(GL_FRAMEBUFFER) ==
                            GL_FRAMEBUFFER_COMPLETE;
                    if (devReadOk) {
                        // The develop texture's dims are the developed
                        // frame's own w x h; center in ITS space. The
                        // read drains its own GL error (never into
                        // [out.detail] — the probe's discipline: the
                        // draw/blit error checks stay the only errors
                        // the frame reports). A FULL drain right before
                        // the read pins the queue empty, so the one
                        // glGetError after it reads the read's own
                        // error and nothing stale from the attach.
                        const GLint devX = static_cast<GLint>(w) / 2;
                        const GLint devY = static_cast<GLint>(h) / 2;
                        GLfloat devPxF[4] = {0.0f, 0.0f, 0.0f, 0.0f};
                        glBindFramebuffer(GL_READ_FRAMEBUFFER, probeReadFbo);
                        while (glGetError() != GL_NO_ERROR) {}  // pin the queue empty
                        glReadPixels(devX, devY, 1, 1, GL_RGBA, GL_FLOAT,
                                     devPxF);
                        devPx[0] = toByte(devPxF[0]);
                        devPx[1] = toByte(devPxF[1]);
                        devPx[2] = toByte(devPxF[2]);
                        devReadOk = glGetError() == GL_NO_ERROR;
                    } else {
                        while (glGetError() != GL_NO_ERROR) {}  // swallow the attach's
                    }
                }
                // THE FIRST-FRAME FENCE (white-window round 5, carried
                // into the round-6 present path): one glFinish() after
                // the FIRST window-bound write of each attach / develop
                // resolution, BEFORE the swap queues the buffer — so
                // the first present hands the compositor a buffer whose
                // writes are COMPLETE (the acquire fence it rides is
                // already signaled at queue time). In the round-6 path
                // the window-bound write is the BLIT (no fragment shader
                // ever executes against the window surface). The fence
                // runs BELOW, fused between the blit and the probe's
                // window read: the blit must land before the probe reads
                // it, and the whole raster must land before the swap.
                // Gated on the session-side fencedW/fencedH latch,
                // DELIBERATELY NOT the debug probe's latch: the fence
                // must run in RELEASE builds too — the probe is the
                // instrument, the fence is the fix. One flush per attach
                // per resolution — the once-per-clip-shape frequency of
                // the bug itself, free next to the tens-of-ms develop
                // chain already on that frame; every subsequent frame
                // pays nothing (GL command ordering within the context
                // already serializes the draws).
                //
                // THE PRESENT — the shader-less blit, twin -> the window
                // surface. Full-buffer rects on both sides (the
                // orientation fold already happened in the draw above —
                // the blit is a straight copy, no flip, no scaling), and
                // GL_NEAREST (a 1:1 copy — the filter argument is a
                // formality NEAREST satisfies exactly; the twin is at
                // the window's own dims). This is the round-6 verdict's
                // pivot: no shader, no sampler, no uniform — if the
                // window is still white after THIS, the divergence is
                // the driver's window-surface WRITE path (round 7: the
                // Kotlin SurfaceView side), if the window shows color
                // the shader-into-window execution was the culprit and
                // the twin becomes THE present path permanently.
                glBindFramebuffer(GL_READ_FRAMEBUFFER, twinFbo);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, 0);  // the window surface
                glBlitFramebuffer(0, 0, winW, winH,
                                  0, 0, winW, winH,
                                  GL_COLOR_BUFFER_BIT, GL_NEAREST);
                const bool blitOk =
                    glErrorAfter("glBlitFramebuffer(window)", &out.detail) ==
                    GL_NO_ERROR;
                if (fencedW != w || fencedH != h) {
                    glFinish();
                    fencedW = w;
                    fencedH = h;
                }
                // THE PROBE's window read + ONE LINE (white-window
                // rounds 2-6, DEBUG-only — the pragmatic one-pixel
                // exception to this path's no-readback rule; see
                // setWindowProbeEnabled's header comment). Since round 6
                // the line carries BOTH sides of the present on ONE
                // line: twin=(r,g,b) — the pre-blit readback above, what
                // the draw produced into the FBO twin — and rgb=(r,g,b)
                // — the ONE glReadPixels 1x1 at the rect center from the
                // WINDOW SURFACE's back buffer AFTER the blit, BEFORE
                // eglSwapBuffers (post-swap the back buffer is
                // undefined — the round-2 correction). The replay reads
                // the pair directly: twin color + window color -> fixed
                // (the shader-into-window execution was the culprit);
                // twin color + window white -> the blit's window write
                // is broken too (round 7: the Kotlin SurfaceView side);
                // twin white -> impossible per the stats pack's health
                // on the same frame — stop and re-examine the model. The
                // draw's own inputs still ride the line (rect/srcSize/
                // orientation, and the round-3 entry[...] capture) so a
                // broken replay diffs against a healthy one without a
                // second build. Both reads swallow their own GL errors —
                // the draw/blit error checks above stay the only errors
                // the frame reports.
                if (probeThisFrame) {
                    // The geometry line, once per attach: the pass's own
                    // values — the claimed uRect, the viewport, the
                    // surface's reported geometry and its dots-per-inch
                    // pair. Since round 4 the line ALSO carries the
                    // CHOSEN CONFIG's class (white-window round 4, the
                    // config-match fix): the four eglGetConfigAttrib
                    // reads that name what eglChooseConfig actually
                    // handed this session — RENDERABLE_TYPE,
                    // SURFACE_TYPE, NATIVE_VISUAL_ID and the
                    // EGL_RECORDABLE_ANDROID verdict — so the device
                    // replay CONFIRMS the config class changed
                    // (recordable=1) without a second build. Four
                    // one-shot int reads per attach; release builds never
                    // reach this block.
                    if (!probeGeometryLogged) {
                        EGLint dotsH = 0, dotsV = 0;
                        eglQuerySurface(display, windowSurface,
                                        EGL_HORIZONTAL_RESOLUTION, &dotsH);
                        eglQuerySurface(display, windowSurface,
                                        EGL_VERTICAL_RESOLUTION, &dotsV);
                        EGLint renderable = 0, surfaceBits = 0, visualId = 0,
                              recordable = 0;
                        eglGetConfigAttrib(display, config,
                                           EGL_RENDERABLE_TYPE, &renderable);
                        eglGetConfigAttrib(display, config,
                                           EGL_SURFACE_TYPE, &surfaceBits);
                        eglGetConfigAttrib(display, config,
                                           EGL_NATIVE_VISUAL_ID, &visualId);
                        eglGetConfigAttrib(display, config,
                                           EGL_RECORDABLE_ANDROID, &recordable);
                        __android_log_print(
                            ANDROID_LOG_INFO, "ritim-trace",
                            "window probe: attach win=%dx%d dots=(%d,%d) "
                            "cfg[renderable=0x%x surface=0x%x visual=%d "
                            "recordable=%d]",
                            static_cast<int>(winW), static_cast<int>(winH),
                            static_cast<int>(dotsH), static_cast<int>(dotsV),
                            static_cast<unsigned>(renderable),
                            static_cast<unsigned>(surfaceBits),
                            static_cast<int>(visualId),
                            static_cast<int>(recordable));
                        probeGeometryLogged = true;
                    }
                    // The pixel line, once per develop resolution PLUS
                    // the round-5 second shot (one frame later, shot=2 on
                    // the line): THREE readings on one line since round 7
                    // — tex= (the develop texture's own center texel,
                    // read directly through the probe's FBO, the true
                    // content independent of both destinations), twin=
                    // (the pre-blit twin readback, what the window draw
                    // produced) and rgb= (the post-blit, pre-swap window
                    // back buffer). The probe swallows its own GL errors;
                    // a failed develop read prints tex=(-1,-1,-1), never a
                    // quiet white.
                    const GLint probeX = static_cast<GLint>(rectX + rectW * 0.5f);
                    const GLint probeY = static_cast<GLint>(rectY + rectH * 0.5f);
                    glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);  // the window's back buffer
                    GLubyte probePx[4] = {0, 0, 0, 0};
                    glReadPixels(probeX, probeY, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE,
                                 probePx);
                    while (glGetError() != GL_NO_ERROR) {}  // swallow the probe's own
                    // The shot label: 1 when this is the first probed frame at
                    // this resolution (the first after attach included —
                    // probeW/H reset to 0 there), 2 when it is the armed
                    // second shot of the SAME resolution. A resolution flip
                    // mid-ladder restarts the new resolution at shot 1 (the
                    // label follows the resolution, not the arm state).
                    const bool probeResChanged = probeW != w || probeH != h;
                    __android_log_print(
                        ANDROID_LOG_INFO, "ritim-trace",
                        "window probe: shot=%d tex=(%d,%d,%d) twin=(%d,%d,%d) "
                        "rgb=(%d,%d,%d) realloc=%d "
                        "win=%dx%d vp=%dx%d "
                        "rect=(%.1f,%.1f,%.1f,%.1f) src=%ux%u orient=%d "
                        "entry[scissor=%d box=(%d,%d,%d,%d) blend=%d depth=%d "
                        "stencil=%d mask=(%d,%d,%d,%d)] grade[%s]",
                        probeResChanged ? 1 : 2,
                        devReadOk ? static_cast<int>(devPx[0]) : -1,
                        devReadOk ? static_cast<int>(devPx[1]) : -1,
                        devReadOk ? static_cast<int>(devPx[2]) : -1,
                        static_cast<int>(twinPx[0]), static_cast<int>(twinPx[1]),
                        static_cast<int>(twinPx[2]),
                        static_cast<int>(probePx[0]), static_cast<int>(probePx[1]),
                        static_cast<int>(probePx[2]),
                        developReallocatedThisFrame ? 1 : 0,
                        static_cast<int>(winW), static_cast<int>(winH),
                        static_cast<int>(winW), static_cast<int>(winH),
                        static_cast<double>(rectX), static_cast<double>(rectY),
                        static_cast<double>(rectW), static_cast<double>(rectH),
                        static_cast<unsigned>(w), static_cast<unsigned>(h),
                        orient,
                        entryScissor ? 1 : 0,
                        entryScissorBox[0], entryScissorBox[1],
                        entryScissorBox[2], entryScissorBox[3],
                        entryBlend ? 1 : 0,
                        entryDepth ? 1 : 0,
                        entryStencil ? 1 : 0,
                        entryColorMask[0], entryColorMask[1],
                        entryColorMask[2], entryColorMask[3],
                        gradeProbeSummary(req).c_str());
                    if (probeResChanged) {
                        // A new resolution's first line fired: arm the second
                        // shot so the NEXT frame at THIS resolution logs the
                        // same two-read pair one frame later (the round-5
                        // ladder, kept so the replay shows the pair on
                        // CONSECUTIVE frames — the timing class died by this
                        // very evidence, but the pair-on-two-frames shape
                        // still proves the blit's consistency). Stays armed
                        // if it already was: a flip mid-ladder restarts the
                        // new resolution's ladder.
                        probeSecondShot = true;
                    } else {
                        // The second line fired: the ladder is complete for
                        // this attach/resolution — disarm until the next
                        // re-arm (a new attach or a new resolution).
                        probeSecondShot = false;
                    }
                    probeW = w;
                    probeH = h;
                }
                // The swap comes AFTER the probe — the probe reads the
                // back buffer pre-swap (post-swap it is undefined, the
                // brief's own correction).
                const bool swapOk = eglSwapBuffers(display, windowSurface) == EGL_TRUE;
                out.presented = drawOk && blitOk && swapOk;
                if (!swapOk && out.detail.empty()) {
                    out.detail = "window present: eglSwapBuffers";
                }
            }
        } else if (out.detail.empty()) {
            out.detail = "window present: eglQuerySurface";
        }
    } else {
        out.detail = "window present: no attached surface";
    }
    const SteadyClock::time_point tPresent1 = SteadyClock::now();
    out.presentUs = elapsedUs(tPresent0, tPresent1);

    // --- draw 3: the stats pack — ALWAYS (the published frame the Compose
    // --- overlays consume). ~256 long edge, upright via the same fold. ------
    // --- THE READBACK MODE (A1 async stats, owner request 2026-11-23,
    // --- guide A1(b)): statsMode is the StatsRing.h StatsReadbackMode
    // --- vocabulary. Off (0) skips draw 3 + the readback ENTIRELY — the
    // --- honest 1x1 empty fallback publishes instead (the zebra/scopes
    // --- consumers degrade for the run; the trace line reads stats=off),
    // --- and the stats span stays 0. Sync (1, the default — the
    // --- trace-dims fix's 2026-11-14 behavior) runs today's blocking
    // --- mapped-SSBO readback with the ring drained. Async (2, playback)
    // --- draws into statsBuf[N&1], fences + flushes, and publishes the
    // --- (N-1)&1 pack ONLY when its fence already signaled —
    // --- glClientWaitSync with timeout 0, NEVER a blocking wait.
    if (req.statsMode == gles::StatsReadbackMode::Off) {
        // No fence may survive a non-async frame (StatsRing.h's drain
        // invariant): delete any live fences + clear the pending flags
        // BEFORE the early-out, so the off frame after a playback never
        // leaks the ring's fences.
        drainStatsRing();
        out.argb8888.assign(1, 0xFF000000u);
        out.width = 1;
        out.height = 1;
        out.ok = true;
        return;
    }
    // THE A2 CROPPED STATS BASE (owner request 2026-11-23, guide A2):
    // when the crop plan is ACTIVE the stats dims derive from the
    // CROPPED output dims — the scopes see the cropped region, exactly
    // the region the CPU path's PublishCrop-then-scopes chain analyses.
    // The cap shape is unchanged (the 256 long-edge tier); a crop change
    // is a dims change, so the existing realloc branch below fires and
    // DRAINS the A1 ring (the StatsRing.h invariant holds untouched — a
    // crop drag can never leak a fence). Crop-off keeps today's upright
    // derivation verbatim (planCrop's identity arm fills the full dims).
    const uint32_t uprightW = (orient == 90 || orient == 270) ? h : w;
    const uint32_t uprightH = (orient == 90 || orient == 270) ? w : h;
    const uint32_t baseW = crop.active
        ? static_cast<uint32_t>(crop.outW) : uprightW;
    const uint32_t baseH = crop.active
        ? static_cast<uint32_t>(crop.outH) : uprightH;
    const uint32_t longEdge = baseW > baseH ? baseW : baseH;
    uint32_t statsW = baseW;
    uint32_t statsH = baseH;
    if (longEdge > kStatsLongEdge) {
        const float scale =
            static_cast<float>(kStatsLongEdge) / static_cast<float>(longEdge);
        statsW = baseW > 0
            ? std::max<uint32_t>(1, static_cast<uint32_t>(baseW * scale + 0.5f))
            : 1;
        statsH = baseH > 0
            ? std::max<uint32_t>(1, static_cast<uint32_t>(baseH * scale + 0.5f))
            : 1;
    }

    // The stats span covers the WHOLE draw-3 stage: the once-per-dims
    // allocation branch (a tier change pays it on its first frame — the
    // honest cost for that frame), the window pass into the stats FBO, the
    // store pass, and the mapped-SSBO readback wait.
    const SteadyClock::time_point tStats0 = SteadyClock::now();
    if (statsAllocW != statsW || statsAllocH != statsH) {
        // REALLOC DRAINS FIRST (guide A1(b): a dims change drops pending
        // packs — the SSBO pair is about to be deleted out from under
        // them, and a fence whose buffer is gone must never be waited
        // on). The fences die BEFORE the buffers do.
        drainStatsRing();
        if (statsTex != 0) { glDeleteTextures(1, &statsTex); statsTex = 0; }
        if (statsScratchTex != 0) { glDeleteTextures(1, &statsScratchTex); statsScratchTex = 0; }
        if (statsFbo != 0) { glDeleteFramebuffers(1, &statsFbo); statsFbo = 0; }
        if (statsScratchFbo != 0) { glDeleteFramebuffers(1, &statsScratchFbo); statsScratchFbo = 0; }
        for (int i = 0; i < 2; ++i) {
            if (statsBuf[i] != 0) { glDeleteBuffers(1, &statsBuf[i]); statsBuf[i] = 0; }
        }
        statsBytes = 0;
        statsAllocW = 0; statsAllocH = 0;

        // The window pass's stats target: RGBA8 at the stats dims.
        glGenTextures(1, &statsTex);
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, statsTex);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8,
                       static_cast<GLsizei>(statsW), static_cast<GLsizei>(statsH));
        if (glErrorAfter("glTexStorage2D(RGBA8 stats)", &out.detail) != GL_NO_ERROR) return;
        glGenFramebuffers(1, &statsFbo);
        glBindFramebuffer(GL_FRAMEBUFFER, statsFbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D,
                               statsTex, 0);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
            out.detail = "stats fbo incomplete";
            return;
        }

        // The store pass's throwaway color target (NEVER the stats FBO,
        // whose texture is the source: a feedback loop). Its contents are
        // never read; the SSBO is the real output.
        glGenTextures(1, &statsScratchTex);
        glActiveTexture(GL_TEXTURE2);
        glBindTexture(GL_TEXTURE_2D, statsScratchTex);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8,
                       static_cast<GLsizei>(statsW), static_cast<GLsizei>(statsH));
        if (glErrorAfter("glTexStorage2D(RGBA8 statsScratch)", &out.detail) != GL_NO_ERROR) return;
        glGenFramebuffers(1, &statsScratchFbo);
        glBindFramebuffer(GL_FRAMEBUFFER, statsScratchFbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D,
                               statsScratchTex, 0);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
            out.detail = "stats store fbo incomplete";
            return;
        }

        // The small SSBO PAIR (A1 async stats, 2026-11-23): both created
        // TOGETHER, in the same branch, with the same shape —
        // statsW*statsH*3 floats each (a few hundred KB at 256x144 —
        // NEVER the frame-sized buffer; the audit's
        // no-full-frame-readback rule). The per-buffer error checks stay.
        const uint64_t bytes =
            static_cast<uint64_t>(statsW) * statsH * 3 * sizeof(float);
        for (int i = 0; i < 2; ++i) {
            glGenBuffers(1, &statsBuf[i]);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, statsBuf[i]);
            glBufferData(GL_SHADER_STORAGE_BUFFER, static_cast<GLsizeiptr>(bytes),
                         nullptr, GL_STREAM_READ);
            if (glErrorAfter("glBufferData(stats)", &out.detail) != GL_NO_ERROR) return;
        }
        statsBytes = bytes;
        statsAllocW = statsW;
        statsAllocH = statsH;
    }

    // The ASYNC plan (the pure planner's verdict for THIS frame): which
    // SSBO to draw into, which one-frame-old pack may publish, and
    // whether the draw slot still holds a never-published fence. Sync
    // frames drain instead — a pending pack may only survive across
    // CONSECUTIVE async frames (StatsRing.h's invariant). The drained
    // ring's plan pins the sync path's buffer index to slot 0.
    const bool asyncMode = req.statsMode == gles::StatsReadbackMode::Async;
    if (!asyncMode) {
        drainStatsRing();
    }
    const gles::AsyncFramePlan plan = asyncMode
        ? gles::planAsyncFrame(statsRing)
        : gles::AsyncFramePlan{};  // frame 0, drawSlot 0, publishSlot -1
    const int bufIndex = plan.drawSlot;

    // The window pass into the stats FBO: the SAME aspect-fit fold at the
    // stats dims (uRect covers the whole target — no letterbox bars; the
    // orientation fold makes it upright).
    // THE CLEAN ENTRY, belt and braces (white-window round 3): this pass
    // is HEALTHY on device today, but it survives either because draw 2's
    // entry above already pinned the state (the window-surface path) or
    // because it runs straight off the chain's TAIL with no window pass
    // in between (the no-surface / query-failed path) — and an FBO bind
    // does NOT reset enables or masks (the GL spec keeps them as context
    // state). Pinning the same minimal clean state here makes the stats
    // pack independent of whichever path ran before it.
    glDisable(GL_SCISSOR_TEST);
    glDisable(GL_BLEND);
    glDisable(GL_DEPTH_TEST);
    glDisable(GL_STENCIL_TEST);
    glColorMask(GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
    glUseProgram(windowProgram);
    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_2D, pipeline.developTex());
    glBindFramebuffer(GL_FRAMEBUFFER, statsFbo);
    glViewport(0, 0, static_cast<GLsizei>(statsW), static_cast<GLsizei>(statsH));
    glUniform2i(windowSrcSizeLoc, static_cast<GLint>(w), static_cast<GLint>(h));
    glUniform4f(windowRectLoc, 0.0f, 0.0f,
                static_cast<GLfloat>(statsW), static_cast<GLfloat>(statsH));
    glUniform1i(windowOrientationLoc, orient);
    // THE A2 CROP UNIFORMS ON THE STATS DRAW (2026-11-23, guide A2): the
    // SAME six uniforms the window draw sets, from the SAME frame plan —
    // the scopes analyse the cropped region (uRect stays the
    // whole-target rect: no letterbox bars at the stats dims, the crop
    // map does the selection).
    glUniform1i(windowCropOnLoc, crop.active ? 1 : 0);
    glUniform4f(windowCropRectLoc,
                crop.rectX, crop.rectY, crop.rectW, crop.rectH);
    glUniform2f(windowCropOutLoc,
                static_cast<GLfloat>(crop.outW),
                static_cast<GLfloat>(crop.outH));
    glUniform1f(windowCropZoomLoc, crop.zoom);
    glUniform1f(windowCropCosLoc, crop.cos);
    glUniform1f(windowCropSinLoc, crop.sin);
    // THE A3 ZEBRA UNIFORMS ON THE STATS DRAW (2026-11-23, guide A3):
    // the CLEAN-SCOPE binding — uZebraOn is FORCED to 0 (the other three
    // values ride so the shader never reads an optimized-out default);
    // a striped stats pack would corrupt the scopes AND the parity
    // sweep's byte-compare machinery. The stats-off early-return above
    // needs no change: zebra is window-side display work.
    glUniform1i(windowZebraOnLoc, 0);
    glUniform1i(windowZebraThresholdLoc, req.zebraThreshold);
    glUniform1i(windowZebraPeriodLoc, req.zebraPeriod);
    glUniform1f(windowZebraAlphaLoc, req.zebraAlpha);
    // The stats draw keeps the legacy NEAREST read (uFilter 0): the pack
    // the scopes and the parity sweeps consume stays byte-identical.
    glUniform1i(windowFilterLoc, 0);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    if (glErrorAfter("glDrawArrays(stats window)", &out.detail) != GL_NO_ERROR) return;

    // The store pass: statsTex -> SSBO (the same mapped-SSBO readback the
    // export session uses, at the SMALL dims only). The destination is
    // the planned ring slot in async mode, slot 0 in sync mode.
    glUseProgram(pipeline.storeProgram());
    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_2D, statsTex);
    glBindFramebuffer(GL_FRAMEBUFFER, statsScratchFbo);
    glViewport(0, 0, static_cast<GLsizei>(statsW), static_cast<GLsizei>(statsH));
    glUniform2i(pipeline.storeSizeLoc(),
                static_cast<GLint>(statsW), static_cast<GLint>(statsH));
    // Re-bind the SSBO to indexed binding 0 before EVERY store draw (the
    // M3 rule: a persistent session must not rely on the allocation
    // branch's binding surviving unrelated state changes).
    glBindBuffer(GL_SHADER_STORAGE_BUFFER, statsBuf[bufIndex]);
    glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, statsBuf[bufIndex]);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    if (glErrorAfter("glDrawArrays(stats store)", &out.detail) != GL_NO_ERROR) return;

    // ROW-FLIP PACK (shared by both readback legs). The stats FBO's
    // texture holds the upright image with row 0 = upright BOTTOM
    // (gl_FragCoord counts rows bottom-up); the store pass reads and
    // writes DIRECT (no flip either side), so SSBO row 0 = upright
    // bottom. The pack flips to the CPU convention the published frame's
    // consumers expect (developToArgb's shape): out row 0 = upright TOP:
    //   out[y][x] = ssbo[(statsH-1-y)*statsW + x]
    // with the SAME 0xFF000000|(r<<16)|(g<<8)|b pixel pack and the same
    // toByte quantize (the shader already applied linearToRec709 —
    // uOetf=1 — so this is the ONLY CPU-side per-pixel work).
    const auto packFromMapped = [&](const float* gpu) {
        out.argb8888.assign(static_cast<size_t>(statsW) * statsH, 0xFF000000u);
        for (uint32_t y = 0; y < statsH; ++y) {
            const uint32_t srcY = statsH - 1 - y;
            const float* row = gpu + static_cast<size_t>(srcY) * statsW * 3;
            uint32_t* dst = out.argb8888.data() + static_cast<size_t>(y) * statsW;
            for (uint32_t x = 0; x < statsW; ++x) {
                const uint32_t r = toByte(row[x * 3 + 0]);
                const uint32_t g = toByte(row[x * 3 + 1]);
                const uint32_t b = toByte(row[x * 3 + 2]);
                dst[x] = 0xFF000000u | (r << 16) | (g << 8) | b;
            }
        }
    };

    if (!asyncMode) {
        // MODE SYNC (settle/drag/first frame/after a mode or dims switch):
        // today's blocking readback, semantics unchanged — the paused-edit
        // exactness guarantee. The ring is already drained above.
        // --- readback: a MAPPED buffer at the SMALL dims, NEVER
        // --- glReadPixels.
        glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, statsBuf[bufIndex]);
        void* mapped = glMapBufferRange(
            GL_SHADER_STORAGE_BUFFER, 0, static_cast<GLsizeiptr>(statsBytes),
            GL_MAP_READ_BIT);
        if (mapped == nullptr) {
            glErrorAfter("glMapBufferRange", &out.detail);
            if (out.detail.empty()) out.detail = "glMapBufferRange returned null";
            return;
        }
        packFromMapped(static_cast<const float*>(mapped));
        glUnmapBuffer(GL_SHADER_STORAGE_BUFFER);
        const SteadyClock::time_point tStats1 = SteadyClock::now();
        out.statsUs = elapsedUs(tStats0, tStats1);
        out.width = statsW;
        out.height = statsH;
        out.ok = true;
        return;
    }

    // MODE ASYNC, frame N (A1(b), owner request 2026-11-23, spinning-GPU
    // guard added same day: a strictly non-blocking ring can starve the
    // scopes forever on a busy GPU, so the plan's mustPublish slot waits
    // with a bounded timeout while the normal N-1 publish stays try-only).
    //
    // The publish order comes from the planner (gles/StatsRing.h): rule 1
    // — the DRAW slot still holds a pending frame-N-2 pack that MUST be
    // consumed now, before the store draw overwrites its SSBO; the caller
    // waits for that fence with a BOUNDED timeout and publishes it. Rule
    // 2 — the frame-N-1 pack, try-only (skip on any not-ready verdict).
    // dropStaleFence is retired: no fence is ever deleted over an
    // unpublished pack, so no fence leaks and no pack is silently lost.
    const auto tryPublishSlot = [&](int slot, uint64_t timeoutNs) -> bool {
        // Returns true when the slot's pack was published into `out`.
        // timeoutNs == 0 is the try-only probe; a nonzero value is the
        // bounded wait for the mustPublish slot (the frame-N-2 pack).
        if (slot < 0 || statsFence[slot] == nullptr) return false;
        const GLenum wait = glClientWaitSync(statsFence[slot], 0, timeoutNs);
        if (wait != GL_ALREADY_SIGNALED && wait != GL_CONDITION_SATISFIED) {
            return false;  // not ready (or the wait failed): leave it pending
        }
        glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, statsBuf[slot]);
        void* mapped = glMapBufferRange(
            GL_SHADER_STORAGE_BUFFER, 0, static_cast<GLsizeiptr>(statsBytes),
            GL_MAP_READ_BIT);
        if (mapped == nullptr) {
            // Unmap never happened; the fence stays with the slot so the
            // drain path deletes it. Abort the whole stats leg loudly.
            glErrorAfter("glMapBufferRange(async)", &out.detail);
            if (out.detail.empty()) out.detail = "glMapBufferRange returned null";
            return false;
        }
        packFromMapped(static_cast<const float*>(mapped));
        glUnmapBuffer(GL_SHADER_STORAGE_BUFFER);
        glDeleteSync(statsFence[slot]);
        statsFence[slot] = nullptr;
        clearSlot(statsRing, slot);
        return true;
    };

    // The fence covers the two stats draws above. glFlush is REQUIRED for
    // the fence to ever signal: draw 2's swap already flushed the earlier
    // commands, but these draws were enqueued after it, and an unsignaled
    // fence means every later async frame publishes nothing.
    bool published = false;
    if (plan.mustPublish) {
        // Rule 1: bounded wait (~3 frames at 60fps) for the frame-N-2
        // pack. If even this fails (GPU wedged far beyond a frame), fall
        // through to the miss marker below rather than blocking forever.
        published = tryPublishSlot(plan.publishSlot, 50'000'000ull);
    }
    statsFence[plan.drawSlot] = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
    glFlush();
    commitAsyncDraw(statsRing, plan);
    if (!published) {
        // Rule 2: the frame-N-1 pack, only when its fence is ALREADY
        // signaled — glClientWaitSync with timeout 0 NEVER blocks. A
        // GL_TIMEOUT_EXPIRED / GL_WAIT_FAILED verdict means publish NO
        // pack this frame (the miss shape below; the Kotlin side keeps
        // the last scopes, guide A1(b).3).
        published = tryPublishSlot(plan.publishSlot, 0);
    }

    if (published) {
        // The published async pack is the slot's own frame (the ring
        // state's slot[publishSlot].frame) — the one-frame lag is BY
        // DESIGN and invisible on scopes at playback rate. The pack's
        // frame index is available there if a consumer ever needs it; the
        // JNI tail is deliberately NOT extended for it now.
        const SteadyClock::time_point tStats1 = SteadyClock::now();
        out.statsUs = elapsedUs(tStats0, tStats1);
        out.width = statsW;
        out.height = statsH;
        out.ok = true;
        return;
    }
    // The async miss: no pack this frame. The 1x1 shape is the SAME
    // placeholder the off path publishes — the JNI tail's statsMode=2 is
    // what distinguishes it Kotlin-side (keepsLastPublishedFrame), so
    // the scopes keep the last published pack instead of degrading.
    out.argb8888.assign(1, 0xFF000000u);
    out.width = 1;
    out.height = 1;
    const SteadyClock::time_point tStats1Miss = SteadyClock::now();
    out.statsUs = elapsedUs(tStats0, tStats1Miss);
    out.ok = true;
}

// ---- renderFrame / setSurface / close / health ---------------------------------

// GRADE PARCEL (commit a + b): the preview session's ONLY render entry —
// the grade arrives as the decoded parcel struct, folded onto a stack copy
// of the request via the GENERATED applyGradeToRequest (gles/GradeParcel.h
// — the schema's single source of truth; a schema field with no matching
// PreviewFrameRequest member fails the compile here, the honest catch).
// The [req] the caller builds carries ONLY the non-grade fields
// (cfa/info/meta, the LUT binding group, the warp pair); the temporal pair
// never reaches the request — the bridge consumed it at temporalMergedCfa
// before this call. The flat pre-folded overload died with commit (b):
// every door into the session threads the grade through the parcel.
PreviewFrameResult PreviewSession::renderFrame(
        const PreviewFrameRequest& req, const DevelopGrade& grade) {
    PreviewFrameRequest folded = req;
    applyGradeToRequest(grade, &folded);
    folded.rawLevels = rawLevelsFromGrade<rawedit::RawLevelsOverride>(grade);
    // F1-5: the color model chain's fold. The session's OWNED color-chain
    // state (setColorModelChain's deep copies, swapped under the mutex)
    // is what the request borrows — the engine thread's next edit cannot
    // race the render's reads. The Lut pointers inside colorNodes stay
    // the CALLER's resolved objects (the borrowed rule the request's
    // cfa/meta ride): the render blocks this call before the caller can
    // free them.
    if (impl_ != nullptr) {
        std::lock_guard<std::mutex> stateLock(impl_->mutex);
        if (impl_->colorNodesActive) {
            folded.nodesActive = true;
            folded.nodeCount = static_cast<int>(impl_->colorNodes.size());
            folded.outputMode = impl_->colorOutputMode;
            folded.nodeChain = impl_->colorNodes.empty()
                ? nullptr : impl_->colorNodes.data();
            folded.nodeChainHash = impl_->colorChainHash;
            folded.drtUniforms = impl_->colorDrtUniforms.empty()
                ? nullptr : impl_->colorDrtUniforms.data();
        }
    }
    PreviewFrameResult res;
    if (impl_ == nullptr) {
        res.detail = "session not open";
        return res;
    }
    std::unique_lock<std::mutex> lock(impl_->mutex);
    if (!impl_->threadRunning) {
        res.detail = "session closed";
        return res;
    }
    if (!impl_->healthyFlag) {
        res.detail = impl_->failureDetail.empty()
            ? std::string("session unhealthy") : impl_->failureDetail;
        return res;
    }
    // Wait for the single slot (a surface job may be in flight — the
    // UI thread's rare lifecycle event). Contenders WAIT, they do not
    // queue: the bound stays "at most one job in flight".
    impl_->cvDone.wait(lock, [&]() {
        return impl_->pendingKind == Impl::JobKind::None || !impl_->threadRunning;
    });
    if (!impl_->threadRunning) {
        res.detail = "session closed";
        return res;
    }
    // Post under the lock: atomic with the threadRunning check above, so
    // a concurrent close() either sees the job (and the GL thread serves
    // it before exiting — its exit condition requires the slot free) or
    // we saw it first and failed above. No posted job is ever abandoned.
    impl_->pendingKind = Impl::JobKind::Render;
    impl_->pendingReq = &folded;
    impl_->pendingRes = &res;
    impl_->cvRequest.notify_one();
    impl_->cvDone.wait(lock, [&]() {
        return impl_->pendingKind == Impl::JobKind::None || !impl_->threadRunning;
    });
    // [res] was filled by the GL thread while we held the wait; the
    // unique_lock releases on return.
    return res;
}

// F1-8e: the redraw hook for the async OpenDRT bake (forwarded to the pipeline; thread-safe).
void PreviewSession::setDrtReadyCallback(std::function<void()> cb) {
    if (impl_ == nullptr) return;
    impl_->pipeline.setDrtReadyCallback(std::move(cb));
}

// F1-5: the additive initNodes door (the GL-thread compile through the
// pipeline's own ADDITIVE init; see the header's doc). Posts one job on
// the existing single-slot handoff and blocks for it — the same bounded
// contract every other door rides.
bool PreviewSession::initNodes(const std::string& nodesSource,
                               const std::string& vertexSource,
                               const std::string& tailDrtSource,
                               GpuDevelopPipeline::NodesLimits* limits,
                               std::string* detail) {
    if (impl_ == nullptr) {
        if (detail != nullptr) *detail = "session not open";
        if (limits != nullptr) *limits = GpuDevelopPipeline::NodesLimits();
        return false;
    }
    std::unique_lock<std::mutex> lock(impl_->mutex);
    if (!impl_->threadRunning) {
        if (detail != nullptr) *detail = "session closed";
        if (limits != nullptr) *limits = GpuDevelopPipeline::NodesLimits();
        return false;
    }
    impl_->cvDone.wait(lock, [&]() {
        return impl_->pendingKind == Impl::JobKind::None || !impl_->threadRunning;
    });
    if (!impl_->threadRunning) {
        if (detail != nullptr) *detail = "session closed";
        if (limits != nullptr) *limits = GpuDevelopPipeline::NodesLimits();
        return false;
    }
    bool ok = false;
    std::string inner;
    GpuDevelopPipeline::NodesLimits lim;
    // Post under the lock (the renderFrame precedent: atomic with the
    // threadRunning check, so no posted job is ever abandoned).
    impl_->pendingKind = Impl::JobKind::InitNodes;
    impl_->pendingNodesSource = nodesSource;      // COPIES the job owns
    impl_->pendingVertexSource = vertexSource;
    impl_->pendingTailDrtSource = tailDrtSource;
    impl_->pendingNodesOk = &ok;
    impl_->pendingNodesDetail = &inner;
    impl_->pendingNodesLimits = &lim;
    impl_->cvRequest.notify_one();
    impl_->cvDone.wait(lock, [&]() {
        return impl_->pendingKind == Impl::JobKind::None || !impl_->threadRunning;
    });
    if (detail != nullptr) *detail = inner;
    if (limits != nullptr) *limits = lim;
    return ok;
}

// F1-5: the color model chain door — the C++-level seam the JNI binding
// (F1-6) wraps. The chain is BORROWED per the pipeline's request contract:
// the CALLER keeps the GradeNode vector (and its curve point vectors, and
// any node Lut objects) alive until the render that consumes them returns
// (renderFrame blocks on its job, so stack locals in the engine thread's
// frame are fine — the same contract as the request's cfa). The session
// OWNS only the DRT uniform block (copied — it is a flat float array).
//
// The chain's revision hash is the CALLER's cheap content key (the same
// values in the same order hash the same; the pipeline skips re-uploads
// when it matches an intact cache). outputMode 0 = the legacy 709 back
// (the v1 TAIL); 1 = the DRT variant (drtUniforms REQUIRED,
// GpuDevelopPipeline::kDrtUniformSlots floats). nodeCount 0 + mode 0
// CLEARS the state — the next render is the plain v1 chain (nodesActive
// false; the kPassNodes regression lock's shape).
bool PreviewSession::setColorModelChain(const rawedit::GradeNode* nodes,
                                       int nodeCount, int outputMode,
                                       const float* drtUniforms,
                                       uint64_t chainHash,
                                       std::string* detail) {
    if (impl_ == nullptr) {
        if (detail != nullptr) *detail = "session not open";
        return false;
    }
    if (nodeCount < 0 || nodeCount > static_cast<int>(rawedit::kMaxNodes)) {
        if (detail != nullptr)
            *detail = "color model chain: nodeCount " +
                      std::to_string(nodeCount) +
                      " outside the N1 cap 0..8 (recovery: the editor caps "
                      "the chain at 8)";
        return false;
    }
    // Validate the chain itself (the same caps the CPU reference and the
    // pipeline's own draw enforce — the door fails fast with the honest
    // message instead of mid-render).
    const std::string chainErr =
        rawedit::validateNodeChain(nodes, static_cast<size_t>(nodeCount));
    if (!chainErr.empty()) {
        if (detail != nullptr) *detail = "color model chain: " + chainErr;
        return false;
    }
    std::vector<float> drt;
    if (outputMode == 1) {
        if (drtUniforms == nullptr) {
            if (detail != nullptr)
                *detail = "color model chain: outputMode 1 needs the DRT "
                          "uniform block (recovery: the binding resolves "
                          "the OpenDRT presets with the request)";
            return false;
        }
        drt.assign(drtUniforms,
                   drtUniforms + GpuDevelopPipeline::kDrtUniformSlots);
    } else if (outputMode != 0) {
        if (detail != nullptr)
            *detail = "color model chain: outputMode " +
                      std::to_string(outputMode) + " is not 0 or 1";
        return false;
    }
    std::lock_guard<std::mutex> lock(impl_->mutex);
    // The owned COPIES the folded request borrows: the chain values are
    // deep-copied (GradeNode's curve points are vectors — shallow borrow
    // would alias the engine thread's memory racing the next edit) and
    // the pointers below point at THESE copies. The node Luts stay the
    // CALLER's (the same borrowed rule as the request's cfa/meta — the
    // render drains before the caller returns, so the caller's own
    // resolved Lut outlives it; the Lut POINTERS are re-borrowed at fold
    // time through the stored nodes again).
    impl_->colorNodes.assign(nodes, nodes + nodeCount);
    impl_->colorDrtUniforms = std::move(drt);
    impl_->colorChainHash = chainHash;
    impl_->colorOutputMode = outputMode;
    impl_->colorNodesActive = nodeCount > 0 || outputMode == 1;
    return true;
}

bool PreviewSession::setSurface(ANativeWindow* window, std::string* detail) {
    if (impl_ == nullptr) {
        // Ownership was transferred at entry: release it HERE (the only
        // paths where the session releases on the CALLING thread — the
        // GL thread never sees the window).
        if (window != nullptr) ANativeWindow_release(window);
        if (detail != nullptr) *detail = "session not open";
        return false;
    }
    std::unique_lock<std::mutex> lock(impl_->mutex);
    if (!impl_->threadRunning) {
        if (window != nullptr) ANativeWindow_release(window);
        if (detail != nullptr) *detail = "session closed";
        return false;
    }
    // An ATTACH on an unhealthy session fails fast with the latched
    // detail; a DESTROY always proceeds (teardown must be able to
    // release the window whatever happened to the render path).
    if (window != nullptr && !impl_->healthyFlag) {
        ANativeWindow_release(window);
        if (detail != nullptr) {
            *detail = impl_->failureDetail.empty()
                ? std::string("session unhealthy") : impl_->failureDetail;
        }
        return false;
    }
    // Wait for the single slot (a render may be in flight).
    impl_->cvDone.wait(lock, [&]() {
        return impl_->pendingKind == Impl::JobKind::None || !impl_->threadRunning;
    });
    if (!impl_->threadRunning) {
        if (window != nullptr) ANativeWindow_release(window);
        if (detail != nullptr) *detail = "session closed";
        return false;
    }
    bool ok = false;
    std::string surfaceDetail;
    impl_->pendingKind = Impl::JobKind::Surface;
    impl_->pendingWindow = window;
    impl_->pendingSurfaceOk = &ok;
    impl_->pendingSurfaceDetail = &surfaceDetail;
    impl_->cvRequest.notify_one();
    impl_->cvDone.wait(lock, [&]() {
        return impl_->pendingKind == Impl::JobKind::None || !impl_->threadRunning;
    });
    if (!ok && detail != nullptr) *detail = surfaceDetail;
    return ok;
}

void PreviewSession::close() {
    if (impl_ == nullptr) return;
    std::thread joiner;
    {
        std::lock_guard<std::mutex> lock(impl_->mutex);
        if (!impl_->threadRunning) return;  // already closed (idempotent)
        impl_->closeRequested = true;
        impl_->cvRequest.notify_one();
        // Wake every cvDone waiter too: their predicates include
        // !threadRunning, which just flipped — without this notify a
        // caller parked waiting for the job slot would sleep past the
        // flip and hang (the GL thread never notifies cvDone on its exit
        // path; it only notifies after serving a job).
        impl_->cvDone.notify_all();
        // Move the thread handle out so we can join WITHOUT the mutex
        // (joining while holding it would deadlock: the loop's lock
        // acquisition would block forever).
        joiner = std::move(impl_->glThread);
        impl_->threadRunning = false;
    }
    if (joiner.joinable()) joiner.join();
}

PreviewSession::~PreviewSession() {
    close();
    // impl_'s destruction now frees the PODs; every GL object was deleted
    // on the GL thread in teardownOnGlThread, and releaseEglOnGlThread is
    // idempotent with NO_* handles.
}

bool PreviewSession::healthy() const {
    if (impl_ == nullptr) return false;
    std::lock_guard<std::mutex> lock(impl_->mutex);
    return impl_->healthyFlag;
}

void PreviewSession::setManualRotation(int deg) {
    if (impl_ == nullptr) return;
    const int norm = ((deg % 360) + 360) % 360;
    impl_->manualRotationDeg.store(norm, std::memory_order_relaxed);
}

std::string PreviewSession::failureDetail() const {
    // By value (the header's contract): the GL thread may latch a new
    // detail under the mutex while a caller held a returned reference.
    if (impl_ == nullptr) return std::string();
    std::lock_guard<std::mutex> lock(impl_->mutex);
    return impl_->failureDetail;
}
void PreviewSession::Impl::teardownOnGlThread() {
    // Called from the GL thread's exit path (glThreadLoop); the reverse of
    // creation. Safe on a partially-initialized session: every handle
    // starts at 0/NO_*.
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    // The chain's own objects (the twelve programs, the CFA/shading/LUT/
    // develop textures, the texA/texB/texC + fboOf[] intermediates — the
    // pipeline's established order) are pipeline-owned: the pipeline
    // deletes them, on this same GL thread with this session's context
    // still current.
    pipeline.teardown();
    if (timerQueryOk) {
        glDeleteQueries(kGpuQueryCount, gpuQueries);
        timerQueryOk = false;
        gPreviewGpuTimerOk.store(false, std::memory_order_relaxed);
    }
    if (twinFbo != 0) { glDeleteFramebuffers(1, &twinFbo); twinFbo = 0; }
    if (twinTex != 0) { glDeleteTextures(1, &twinTex); twinTex = 0; }
    twinAllocW = 0;
    twinAllocH = 0;
    // The probe's develop-read FBO (round 7; created lazily inside the
    // DEBUG-only probe block, so a release build never allocates it and
    // this delete is a guarded no-op there — the twin's own pattern). It
    // deleted AFTER pipeline.teardown() above, which is legal: deleting
    // the pipeline's develop texture detached it from this FBO
    // automatically, and deleting an FBO whose attachment is already
    // gone is a spec-clean no-op. Kept in the session block with the twin
    // — the two throwaway FBOs are peers.
    if (probeReadFbo != 0) { glDeleteFramebuffers(1, &probeReadFbo); probeReadFbo = 0; }
    if (statsScratchFbo != 0) { glDeleteFramebuffers(1, &statsScratchFbo); statsScratchFbo = 0; }
    if (statsFbo != 0) { glDeleteFramebuffers(1, &statsFbo); statsFbo = 0; }
    if (statsScratchTex != 0) { glDeleteTextures(1, &statsScratchTex); statsScratchTex = 0; }
    if (statsTex != 0) { glDeleteTextures(1, &statsTex); statsTex = 0; }
    // A1 async stats (2026-11-23): the ring's fences die BEFORE the SSBOs
    // they cover (drainStatsRing deletes both + resets the pure state — a
    // leaked fence is a crash later, the guide's pitfall), then the pair.
    drainStatsRing();
    for (int i = 0; i < 2; ++i) {
        if (statsBuf[i] != 0) { glDeleteBuffers(1, &statsBuf[i]); statsBuf[i] = 0; }
    }
    if (windowProgram != 0) { glDeleteProgram(windowProgram); windowProgram = 0; }
    releaseEglOnGlThread();
}

} // namespace gles
