// JNI bridge: rawedit (core/) <-> Kotlin engine/NativeSource.kt.
//
// Handle-based: nativeOpenSource dups the caller's fd, constructs a
// rawedit::Source and returns an opaque handle; every other call takes that
// handle. The Kotlin side keeps one handle per clip and confines all calls
// to a single engine thread (one motioncam decoder instance is not safe for
// concurrent use).
//
// Errors: no rawedit exception ever crosses the boundary. Calls return
// "empty" values (0 / nullptr) and the caller reads nativeLastError() for a
// stage + cause + recovery message (spec SYS-02).

#include <jni.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <new>
#include <map>
#include <unordered_map>
#include <optional>
#include <sstream>
#include <string>
#include <utility>
#include <vector>

#include <android/log.h>
#include <sys/stat.h>
#include <sys/system_properties.h>

#include <rawedit/Develop.h>
#include <rawedit/DngWriter.h>
#include <rawedit/AudioNormalize.h>
#include <rawedit/AudioReshape.h>
#include <rawedit/Gyro.h>
#include <rawedit/ImageStab.h>
#include <rawedit/Lut.h>
#include <rawedit/OpenDrt.h>
#include <rawedit/FilmStage.h>
#include <rawedit/ProjectStage.h>
#include <rawedit/Orientation.h>
#include <rawedit/OrientationEstimate.h>
#include <rawedit/OpticalSync.h>
#include <rawedit/Result.h>
#include <rawedit/RawStats.h>
#include <rawedit/ScreenOrientation.h>
#include <rawedit/Source.h>
#include <rawedit/DngReader.h>
#include <rawedit/DngPrefetcher.h>
#include <rawedit/Stabilization.h>
#include <rawedit/Stack.h>
#include <rawedit/CubeExport.h>
#include <thread>
#include <unistd.h>
#include <rawedit/Sync.h>
#include <rawedit/Temporal.h>
#include <rawedit/Thumbnail.h>
#include <rawedit/Transfer.h>
#include <rawedit/Warp.h>
#include <rawedit/Yuv.h>

#include "gles/DcpRegistry.h"
#include "gles/GlesDevelopSession.h"
#include "gles/GradeParcel.h"
#include "gles/GlesPipeline.h"
#include "gles/GlesPreviewSession.h"
#include "gles/NodeChainWire.h"
#include "gles/PreviewDims.h"
// Pure planner (A1 async stats, 2026-11-23): the statsMode clamp the
// render door's kill-switch fold uses — header-only, no GL.
#include "gles/StatsRing.h"

#include <android/native_window.h>
#include <android/native_window_jni.h>

namespace {

// Last error detail for the most recent failed call on this thread.
thread_local std::string gLastError;

// Numeric rawedit::ErrorCode of the most recent failed call on this thread
// (0 ok, 1 truncated, 2 badHeader, 3 ioError, 4 unsupported), plus the
// pipeline stage token, so the Kotlin PreviewErrors mapper can name the
// stage + cause + recovery per ErrorCode without re-parsing detail strings.
// All three are thread-local: read them from the same engine thread that
// failed. Updated by the preview setError only on failure paths.
thread_local int gLastErrorCode = 0;

// Stage tokens (shared contract with PreviewRenderer.kt / DngExporter.kt).
constexpr int kStageOpen = 0;
constexpr int kStageFrameRead = 1;
constexpr int kStageDevelop = 2;
constexpr int kStageDngWrite = 3;

thread_local int gLastErrorStage = kStageOpen;

// Debug measurement logging (audit fix 2026-11-12, stabilization round 2):
// one logcat line per settle-class render describing the stabilization
// actually applied — mode, strength, per-frame max angle, requiredZoom vs
// appliedZoom, the correction-scale numbers (audit fix 2026-11-13: the
// fraction of the correction actually applied when the zoom limit cannot
// cover the full need — scale/minScale/meanScale per frame/clip, plus the
// invalid-sample counter), IMU overlap, or the skip reason when nothing
// was applied.
// Tag "ritim-stab" (the "ritim-pm" / "ritim-scope" precedent):
//
//   adb logcat -s ritim-stab        (live)
//   adb logcat -d -s ritim-stab     (dump after a run)
//
// gStabDebugLog defaults OFF; NativeSource's companion init sets it from
// BuildConfig.DEBUG at library load, so release builds compile the checks
// away to a single relaxed load and never write a line. The per-render cost
// when on is one snprintf + one __android_log_print — the plan is already
// computed at that point, nothing is re-run for the log.
//
// Second tag, "ritim-stab-timing" (2026-11-13, the plan-cache round): one
// line per RENDERED frame at EVERY tier —
//
//   ritim-stab-timing: frame=N planMs=..(cache-hit|computed) warpMs=.. totalMs=..
//
// planMs is the stabilizationFrameFor span (plan lookup or compute), warpMs
// the warpFrame span, totalMs the two combined. Unlike "ritim-stab" (which
// fires on settle-class renders only), this fires per render including
// playback — it is the line the owner's ON/OFF playback comparison reads:
// after the first frame of a key, planMs should collapse to a cache-hit
// rounding to ~0 while warpMs stays the real per-frame warp cost. Same
// gate (gStabDebugLog), same adb filter shape:
//
//   adb logcat -s ritim-stab-timing    (live)
//   adb logcat -d -s ritim-stab-timing (dump after a run)
std::atomic<bool> gStabDebugLog{false};

// Optical sync refinement toggle (M5 commit b, GY-04 exposure): a RUNTIME
// user toggle, unlike the two BuildConfig gates above — the UI's stab sheet
// owns it (nativeSetSyncRefine), the companion init never touches it, and
// the default stays FALSE until the owner's device A/B proves the refined
// offset reduces the vibration. When on, a stab plan whose sync estimate is
// Anchored runs rawedit::refineOffsetOptically ONCE per (handle, request
// key) inside the plan cache's miss branch — the refine is a ~seconds-class
// cost on the host and must never run per rendered frame. The toggle rides
// the StabRequest (stabRequestOf reads it here) so all three render paths
// and the export pick it up without widening the six flat JNI params.
// Stabilization round 3 (2026-11-23): ON by default. The anchored offset
// alone was measured 83-135 ms off on the owner's device (see
// kReceiveLagPriorMs), and a sync error that size turns the warp into a
// shake amplifier; the optical refine measured the true offset on every
// handheld clip tried, with 1-13 ms bounds.
std::atomic<bool> gSyncRefine{true};

// The measured frame-delivery lag prior for the anchored estimate
// (Sync.h estimateOffsetFromAnchors receiveLagMs): MotionCam Pro 5.0.9 on
// the Xiaomi 25010PN30G, optical sync vs anchor on six clips: 83, 119,
// 125, 129, 135 ms (+ a 64 ms fixture) late — mean ~112 ms. The prior
// recenters the anchor; the bound covers the observed spread. Device/app
// specific — the optical refine (default on) replaces it whenever it
// succeeds, and its search window is widened to cover a prior miss.
constexpr double kReceiveLagPriorMs = 110.0;
constexpr double kReceiveLagBoundMs = 50.0;
constexpr double kOpticalSearchRangeMs = 300.0;

// Preview stats-readback toggle (trace-dims fix 2026-11-14): the A/B
// instrument for the GPU preview's synchronous glMapBufferRange cost.
// DEFAULT TRUE = today's behavior (the stats pack publishes every frame);
// false makes the preview session skip draw 3 + the readback entirely and
// publish the honest 1x1 empty fallback — the zebra/scopes consumers
// degrade for the measurement run, and the ritim-trace line reads
// stats=off. Like gSyncRefine this is a RUNTIME toggle (jni wrapper, not
// the companion init): the owner's device A/B flips it between two
// playback runs of the 12MP clip; release builds never flip it, so the
// pack always publishes there. The flag rides the PreviewFrameRequest
// (copied below in nativePreviewSessionRenderFrameParcel) so the session
// reads it per render without a second native call.
std::atomic<bool> gPreviewStatsEnabled{true};

// Export sub-stage timing (commit (d), owner request 2026-11-13): the
// export frame's native wall time splits into its six internals so the
// owner's "native=472ms" sample line becomes
// "native=472ms(decode=.. temporal=.. develop=.. warp=.. oetf=.. copy=..)".
// Collection is gated by the SAME BuildConfig.DEBUG flag as gStabDebugLog
// (set at library load) — a release build reads one relaxed atomic per
// branch and collects nothing. The slots are thread-local: the export
// engine owns one thread, and the getter is read from that thread right
// after the call (the error accessors' thread contract).
struct ExportFrameTiming {
    double decodeMs = 0;
    double temporalMs = 0;
    double developMs = 0;
    double warpMs = 0;
    double oetfPackMs = 0;
    double jniCopyMs = 0;
};
std::atomic<bool> gExportTiming{false};
thread_local ExportFrameTiming gExportFrameTiming;

// Milliseconds between two steady_clock points — the only arithmetic the
// sub-stage boundaries do (kept out of nativeExportFrameParcel's body).
inline double elapsedMs(const std::chrono::steady_clock::time_point& a,
                        const std::chrono::steady_clock::time_point& b) {
    return std::chrono::duration<double, std::milli>(b - a).count();
}

// Microseconds between two steady_clock points — the preview spans are
// ms-scale or below, so the trace-dims fix (2026-11-14) carries them at
// microsecond resolution through the jint array tail (the GlesPreviewSession
// twin of the same helper).
inline double elapsedUs(const std::chrono::steady_clock::time_point& a,
                        const std::chrono::steady_clock::time_point& b) {
    return std::chrono::duration<double, std::micro>(b - a).count();
}

void setError(const std::string& message) {
    gLastError = message;
}

void setError(int code, int stage, const std::string& message) {
    gLastErrorCode = code;
    gLastErrorStage = stage;
    gLastError = message;
}

// Stage-22 LUT cache (COL-07) -------------------------------------------------
//
// The preview engine thread and the export engine thread each call the
// develop entry points per frame; both hand the selected .cube's path as a
// jstring. Parsing a cube is expensive (up to 128^3 * 3 floats), so each
// thread keeps ONE parsed table: the path of the last parse and the table
// itself. Same path = reuse; different path = reparse; null/empty path =
// no LUT. A parse failure clears the cache and reports through the
// thread-local error state like every other pipeline failure.
thread_local std::string gLutPath;
thread_local std::unique_ptr<rawedit::Lut> gLut;

// Resolves the Kotlin lutPath argument into a table for this render.
// Returns false ONLY on a parse failure (error state set, cache cleared —
// the render fails loudly rather than silently dropping stage 24). Returns
// true with *out == nullptr when no LUT is selected (null or empty path —
// the old no-LUT look) or the path's file is missing (IoError is treated
// as no-LUT: LutStore.pathFor already checked existence, but a file
// removed between the Kotlin check and the open renders as no LUT rather
// than failing the whole clip — the grade still loads and the user can
// re-import the cube).
bool resolveLut(JNIEnv* env, jstring lutPath, const rawedit::Lut** out) {
    *out = nullptr;
    if (lutPath == nullptr) return true;
    const char* chars = env->GetStringUTFChars(lutPath, nullptr);
    if (chars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 "lut: out of memory reading the path (recovery: free memory and retry)");
        return false;
    }
    const std::string path(chars);
    env->ReleaseStringUTFChars(lutPath, chars);
    if (path.empty()) return true;

    if (gLut != nullptr && path == gLutPath) {
        *out = gLut.get();
        return true;
    }

    auto parsed = rawedit::parseCubeFile(path);
    if (!parsed.isOk()) {
        // Clear the stale cache so the next call with a good path reparses.
        gLut.reset();
        gLutPath.clear();
        setError(static_cast<int>(parsed.code), kStageDevelop,
                 std::string("lut: ") + rawedit::errorName(parsed.code) +
                     " — " + parsed.detail +
                     " (recovery: pick a valid .cube file)");
        return false;
    }
    gLut = std::make_unique<rawedit::Lut>(std::move(*parsed.value));
    gLutPath = path;
    *out = gLut.get();
    return true;
}

// Managed LUT binding cache (owner request 2026-11-13) ----------------------
//
// The gLut pattern mirrored for the compiled interpretation: compiling a
// binding (gamut-conversion matrices + transfer curves) is cheap next to
// parsing a cube, but it is per-frame work when done inline, so each engine
// thread keeps ONE compiled binding keyed by the SAME key the parsed table
// uses (the path) plus the interpretation's ordinal tuple — the Kotlin
// LutInterpK.signature() mirrored verbatim. Same key = reuse; any change =
// recompile; all-five -1 = no binding (the legacy stage-24 pair, the old
// look byte-identical).
//
// The binding is compiled FROM the ordinals the Kotlin side passes straight
// through (the rawedit enum ordinals — LutInterpK's values are pinned to the
// C++ order by LutInterpTest), so the bridge holds no lookup table and a
// future C++ enum extension can never wedge an older UI into a wrong role:
// an ordinal the core does not know falls back to the legacy interpretation
// (compileLutBinding clamps), never a silent mis-render.
struct BindingKey {
    std::string path;
    int role = -1;
    int inGamut = -1;
    int inTransfer = -1;
    int outGamut = -1;
    int outTransfer = -1;

    bool matches(const std::string& p, int r, int ig, int it, int og, int ot) const {
        return role == r && inGamut == ig && inTransfer == it &&
               outGamut == og && outTransfer == ot && path == p;
    }
};

thread_local BindingKey gBindingKey;
thread_local rawedit::CompiledLutBinding gBinding;

// Resolves the Kotlin lutRole..lutOutTransfer arguments into a compiled
// binding for this render. Returns true with *out == nullptr when there is
// no managed binding (all five -1, or lutRole alone -1 — a malformed call)
// or when no LUT is resolved (the caller passes the resolveLut result: no
// table means the grade develops through the legacy pair, which a null
// binding reproduces byte-identically). Always true: a binding resolution
// cannot fail — an out-of-range ordinal is clamped by compileLutBinding to
// the legacy interpretation, and the table itself was already resolved.
void resolveBinding(
    const rawedit::Lut* lut,
    int role, int inGamut, int inTransfer, int outGamut, int outTransfer,
    const rawedit::CompiledLutBinding** out) {
    *out = nullptr;
    if (lut == nullptr || role < 0) return;
    // The default key (role = -1) can never match a live call (role >= 0
    // here), so the first call always compiles.
    if (gBindingKey.matches(gLutPath, role, inGamut, inTransfer, outGamut, outTransfer)) {
        *out = &gBinding;
        return;
    }
    rawedit::LutInterpretation interp;
    interp.role = static_cast<rawedit::LutRole>(role);
    interp.input.gamut = static_cast<rawedit::GamutId>(inGamut);
    interp.input.transfer = static_cast<rawedit::TransferId>(inTransfer);
    interp.output.gamut = static_cast<rawedit::GamutId>(outGamut);
    interp.output.transfer = static_cast<rawedit::TransferId>(outTransfer);
    gBinding = rawedit::compileLutBinding(interp);
    gBindingKey = BindingKey{gLutPath, role, inGamut, inTransfer, outGamut, outTransfer};
    *out = &gBinding;
}

// Gyro stabilization cache (gyro Phase 5) ------------------------------------------------
//
// The gLut pattern mirrored for the sidecar .gcsv: parsing the log + running
// the VQF orientation filter is expensive, so each engine thread keeps ONE
// resolved artifact set keyed by path — same path = reuse, different path =
// reparse, null/empty path = no stabilization. The artifacts hold only the
// path-invariant work (parsed ImuData, axis-remapped sample streams, VQF
// orientation series); the clip-wide stabilization plan is NOT here — it
// depends on the request's mode/strength/focal/trim, the warp buffer's dims
// and the Source's frame timestamps, so it caches per HANDLE in the
// session's Entry (StabPlanCache below), keyed on exactly that tuple. The
// old per-render recompute was the choppy-playback bug: a slider step
// recomputes once per step now, and playback between steps is all cache
// hits — the churn argument that kept the plan out of a cache held only
// for drags, never for playback. [path] is the parse identity that plan
// key borrows: the artifacts cached under a path are the ones every plan
// built from that same path used.
struct GyroArtifacts {
    std::string path;                        // parse identity (the plan cache key)
    rawedit::ImuData imu;                    // parsed log (logStartWallMs anchor)
    std::vector<rawedit::ImuSample> gyro;   // canonical camera frame
    std::vector<rawedit::ImuSample> accel;  // canonical camera frame
    rawedit::VqfOrientation orientation;     // VQF series + camera gravity
    // Round 3: the bias-corrected PURE gyro integration (VQF's final bias
    // estimate subtracted, no accelerometer tilt corrections). Smooth and
    // LockFirstFrame only need relative rotation, and the VQF series
    // carries accel-driven tilt corrections that are not camera motion —
    // measured: a 5-23 deg start-up convergence swing on most real clips
    // (required crop up to 128x) and an accel-correction wobble during
    // walking. Horizon lock keeps the VQF series (it needs gravity).
    rawedit::OrientationSeries gyroOnly;
};

thread_local std::string gGyroPath;
thread_local std::unique_ptr<GyroArtifacts> gGyro;

// Resolves the Kotlin gyroPath argument into the cached artifacts for this
// render. Returns false ONLY on a parse failure (error state set, cache
// cleared — a corrupt .gcsv fails the render loudly like a corrupt .cube).
// Returns true with *out == nullptr when no log is attached (null/empty
// path — no warp) or the file went missing since the attach probe (IoError
// degrades to the unstabilized frame rather than failing the whole clip;
// the honest no-op, never a fabricated warp).
bool resolveGyro(JNIEnv* env, jstring gyroPath, const GyroArtifacts** out) {
    *out = nullptr;
    if (gyroPath == nullptr) return true;
    const char* chars = env->GetStringUTFChars(gyroPath, nullptr);
    if (chars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 "gyro: out of memory reading the path (recovery: free memory and retry)");
        return false;
    }
    const std::string path(chars);
    env->ReleaseStringUTFChars(gyroPath, chars);
    if (path.empty()) return true;

    if (gGyro != nullptr && path == gGyroPath) {
        *out = gGyro.get();
        return true;
    }

    auto parsed = rawedit::parseGcsv(path);
    if (!parsed.isOk()) {
        gGyro.reset();
        gGyroPath.clear();
        if (parsed.code == rawedit::ErrorCode::IoError) return true; // no log
        setError(static_cast<int>(parsed.code), kStageDevelop,
                 std::string("gyro: ") + rawedit::errorName(parsed.code) +
                     " — " + parsed.detail +
                     " (recovery: re-attach the clip's sidecar .gcsv)");
        return false;
    }

    // Canonical composition (core/tests/test_orientation_estimate.cpp
    // loadFixture): parse -> axisRemapForImu -> apply per gyro AND accel
    // sample -> estimateOrientationVqf. The identity+unknown fallback remap
    // is still applied when the metadata is absent — the documented
    // fallback, never a silent guess.
    auto artifacts = std::make_unique<GyroArtifacts>();
    artifacts->imu = std::move(*parsed.value);
    const rawedit::AxisRemap remap = rawedit::axisRemapForImu(artifacts->imu);
    artifacts->gyro.reserve(artifacts->imu.gyro.size());
    for (const rawedit::ImuSample& s : artifacts->imu.gyro) {
        float x = s.x, y = s.y, z = s.z;
        remap.apply(x, y, z);
        rawedit::ImuSample c;
        c.timestampNs = s.timestampNs;
        c.x = x;
        c.y = y;
        c.z = z;
        artifacts->gyro.push_back(c);
    }
    artifacts->accel.reserve(artifacts->imu.accel.size());
    for (const rawedit::ImuSample& s : artifacts->imu.accel) {
        float x = s.x, y = s.y, z = s.z;
        remap.apply(x, y, z);
        rawedit::ImuSample c;
        c.timestampNs = s.timestampNs;
        c.x = x;
        c.y = y;
        c.z = z;
        artifacts->accel.push_back(c);
    }
    artifacts->orientation = rawedit::estimateOrientationVqf(
        artifacts->gyro, artifacts->accel);
    {
        std::vector<rawedit::ImuSample> unbiased = artifacts->gyro;
        for (rawedit::ImuSample& s : unbiased) {
            s.x -= static_cast<float>(artifacts->orientation.gyroBias[0]);
            s.y -= static_cast<float>(artifacts->orientation.gyroBias[1]);
            s.z -= static_cast<float>(artifacts->orientation.gyroBias[2]);
        }
        artifacts->gyroOnly = rawedit::integrateGyro(unbiased);
    }
    gGyro = std::move(artifacts);
    gGyroPath = path;
    *out = gGyro.get();
    return true;
}

// The stabilization request as the six flat JNI params resolve it (gyro
// Phase 5). Built only when a gyro log resolved: the Kotlin layer already
// gated off / no-attachment down to a null gyroPath (the tier gate passes
// at every tier since the 2026-11-12 audit fix — the warp applies at drag,
// playback, paused and the full-res follow-up alike), so the C++ side
// never sees a request it should not run. Mode ints are GradeK's
// 0 = Smooth, 1 = LockFirstFrame, 2 = HorizonLock (the StabilizationMode
// enum order minus Off); strength is already 0..1 (GradeK percent / 100 at
// the Kotlin boundary, the lutStrength precedent); focalMm 0 = use the
// container value; trimMs is the manual sync trim over the anchored
// estimate. syncRefine is the M5 commit-b optical-refinement flag: it rides
// the REQUEST (not the six flat JNI params) so the cache key, the refine
// gate and the export path all see it without any signature widening.
struct StabRequest {
    rawedit::StabilizationMode mode = rawedit::StabilizationMode::Smooth;
    double strength = 0.5;
    double zoomLimit = 1.3;
    double focalMmOverride = 0.0;
    double trimMs = 0.0;
    bool syncRefine = false;
    // Round 3: preview paths run the optical refine on a background thread
    // and render with the (lag-prior) anchor until it lands; export paths
    // leave this false and wait for it (every exported frame must ride the
    // same offset). Not a plan-cache key: both converge to the same plan.
    bool asyncRefine = false;
};

StabRequest stabRequestOf(jint mode, jfloat strength, jfloat zoomLimit,
                          jfloat focalMm, jfloat trimMs) {
    StabRequest r;
    r.mode = mode == 1 ? rawedit::StabilizationMode::LockFirstFrame
            : mode == 2 ? rawedit::StabilizationMode::HorizonLock
            : rawedit::StabilizationMode::Smooth;
    r.strength = strength;
    r.zoomLimit = zoomLimit;
    r.focalMmOverride = static_cast<double>(focalMm);
    r.trimMs = static_cast<double>(trimMs);
    r.syncRefine = gSyncRefine.load(std::memory_order_relaxed);
    return r;
}

// Warp decision from the plan's per-frame status: Ok / IntrinsicsAssumed /
// LowOverlap warp (LowOverlap still warps from the clamped orientation —
// the flag tells the UI which frames are held); Off / NoImu / Unsynced
// carry identity H + zoom 1 and MUST NOT pay the warp cost (Stabilization.h
// OFF-mode contract; Unsynced is the honest refusal to guess the clock
// bridge).
inline bool stabWarps(const rawedit::StabilizationFrame& f) {
    return f.status == rawedit::StabilizationStatus::Ok ||
           f.status == rawedit::StabilizationStatus::IntrinsicsAssumed ||
           f.status == rawedit::StabilizationStatus::LowOverlap;
}

// What one render's measurement line reports (audit fix 2026-11-12):
// the request as logged, the plan's clip-wide numbers, the overlap, and
// the per-frame slice at the rendered index. The correction-scale fields
// (audit fix 2026-11-13) carry the crop-budget honesty readout: the
// fraction of the correction actually applied — per rendered frame
// (frameScale), the clip-wide constant baseline (clipScale) and the
// effective-reduction min/mean over the plan (minScale/meanScale), plus
// the invalidSampleFrames counter (frames whose final warp still samples
// outside the source — expected 0; any other value is a bug, never a
// silently clamped edge). Filled by stabilizationFrameFor next to the
// frame it returns; logged by applyStabilization when gStabDebugLog is on.
struct StabMeasure {
    rawedit::StabilizationStatus status =
        rawedit::StabilizationStatus::Unsynced; // the frame's own status
    double requiredZoom = 1.0;
    double appliedZoom = 1.0;
    double frameAngleDeg = 0.0;  // |q_rel| at the rendered frame
    double maxAngleDeg = 0.0;    // worst |q_rel| over the clip plan
    size_t framesInside = 0;     // frames whose imuTs is inside the gyro span
    size_t framesTotal = 0;
    bool anchored = false;       // the sync estimate carried real anchors
    double frameScale = 1.0;     // correctionScale at the rendered frame
    double clipScale = 1.0;      // clip-wide constant baseline a
    double minScale = 1.0;       // effective reduction, worst frame
    double meanScale = 1.0;     // effective reduction, clip mean
    size_t invalidSamples = 0;   // final-warp out-of-source frames (exp. 0)
    // Sync verdict (M5 commit b): which offset the plan actually rode, and
    // its numbers for the timing line + the zoom probe. 0 = manual trim /
    // no anchor (the pre-refine spelling), 1 = the anchored estimate, 2 =
    // the optically refined offset (only when syncRefine ran and the core
    // accepted it — a rejected refine keeps 1 and the anchor's offset).
    int syncKind = 0;
    double syncOffsetMs = 0.0;  // the offset the plan rode, ms
    double syncBoundMs = 0.0;   // the estimate's error bound, ms
};

// The syncKind spelling for the timing line + the probe contract (M5
// commit b). One source for the token so the log line, the applied line's
// trailing verdict and the Kotlin mirror can never drift apart.
inline const char* stabSyncKindName(int kind) {
    return kind == 2 ? "refined" : kind == 1 ? "anchored" : "manual";
}

// 3x3 inverse through the adjugate — a DOCUMENTED COPY of rawedit::matInv
// (core/src/Warp.cpp; the same copy note Stabilization.cpp's own helper
// carries: the core helper is anonymous-namespace, so it is transcribed
// here verbatim rather than exposed through an internal header for one
// caller). Returns false when the matrix is numerically singular; out is
// untouched then. Used by the GPU warp resolver (nativeStabWarpResolve)
// to compose M = Hinv * S without calling into warpFrame itself.
bool stabMatInv(const double m[9], double out[9]) {
    const double c00 = m[4] * m[8] - m[5] * m[7];
    const double c01 = m[5] * m[6] - m[3] * m[8];
    const double c02 = m[3] * m[7] - m[4] * m[6];
    const double det = m[0] * c00 + m[1] * c01 + m[2] * c02;
    if (!std::isfinite(det) || std::fabs(det) < 1e-12)
        return false;
    const double inv = 1.0 / det;
    out[0] = c00 * inv;
    out[1] = (m[2] * m[7] - m[1] * m[8]) * inv;
    out[2] = (m[1] * m[5] - m[2] * m[4]) * inv;
    out[3] = c01 * inv;
    out[4] = (m[0] * m[8] - m[2] * m[6]) * inv;
    out[5] = (m[2] * m[3] - m[0] * m[5]) * inv;
    out[6] = c02 * inv;
    out[7] = (m[1] * m[6] - m[0] * m[7]) * inv;
    out[8] = (m[0] * m[4] - m[1] * m[3]) * inv;
    return true;
}

// Forward declaration: the refine helper below shares the preview's
// thumbnail-stride rule, which is defined with the develop pipeline below.
int strideFor(const rawedit::FrameInfo& info, int maxDim);

// The optical sync refinement (M5 commit b, GY-04): decodes a bounded,
// evenly-spaced frame subset, develops each at the ~480px thumbnail tier
// with a NEUTRAL grade (the sync measurement must not depend on the user's
// grade — a default Grade runs exactly the linear stages 1+2+3+4+5), and
// hands the frames + the RAW orientation series to the core refinement.
// The core splits WHAT IT IS GIVEN into thirds, so the cap is the full
// window budget: 3 windows x maxPairsPerWindow(24) pairs = 75 frames.
// NEVER a render failure: any decode/develop refusal returns the anchor
// estimate untouched (the honest skip — the plan rides the anchored
// offset, exactly the pre-M5 behavior), and the core's own rejections
// (weak texture, no curvature improvement, windows disagreeing, unsorted
// stamps, non-positive focal) come back not-refined through
// applyOpticalRefinement, which also keeps the anchor. The refine cost is
// the reason it runs ONCE per plan-cache key, never per frame.
// A frame's representative time (round 3): the content is centered at
// capture + 0.5*exposure (+ 0.5*readout — not in the container; a constant
// the optical sync absorbs). Frames without an exposure key fall back to
// the documented half-interval. The optical refine and the plan MUST use
// this same formation (OpticalSync.h's mapping contract).
int64_t repTimeNs(const rawedit::FrameInfo& info, int64_t frameIntervalNs) {
    const int64_t capture = info.ptsUs * 1000;
    return capture + (info.exposureNs > 0 ? info.exposureNs / 2 : frameIntervalNs / 2);
}

rawedit::SyncEstimate refineSyncEstimate(rawedit::Source& src,
                                         const rawedit::OrientationSeries& series,
                                         const rawedit::SyncEstimate& anchor,
                                         int64_t frameIntervalNs,
                                         double focalMm) {
    constexpr size_t kRefineMaxFrames = 75;
    const size_t frames = src.frameCount();
    if (frames < 2) return anchor;

    const size_t count = std::min(frames, kRefineMaxFrames);
    const rawedit::FrameInfo info0 = src.frameInfo(0);
    const int strideEvery = strideFor(info0, 480);
    const rawedit::RawMeta meta = src.rawMeta();
    const rawedit::Grade grade{}; // neutral: stages 1+2+3+4+5 only

    std::vector<rawedit::OpticalSyncFrame> syncFrames;
    syncFrames.reserve(count);
    for (size_t k = 0; k < count; ++k) {
        // Evenly spaced over the clip: strictly increasing indices (the
        // core requires time-ordered frames), whole-clip coverage for the
        // thirds the core will split.
        const size_t idx = (k * (frames - 1)) / (count - 1);
        auto cfa = src.readFrame(idx);
        if (!cfa.isOk()) return anchor; // honest skip, never a failure
        const rawedit::FrameInfo info = src.frameInfo(idx);
        rawedit::ImageF img = rawedit::developThumbnail(
            cfa.value->data(), info, meta, grade, strideEvery,
            /*lut=*/nullptr, /*binding=*/nullptr);
        if (img.w == 0 || img.h == 0) return anchor;
        rawedit::OpticalSyncFrame f;
        f.captureNs = info.ptsUs * 1000;
        // The documented representative-time fallback (the container
        // carries no exposure/readout keys): capture + half the uniform
        // interval — the SAME formation the plan's mapping-contract
        // composition below uses, as OpticalSync.h requires.
        f.repTimeNs = repTimeNs(info, frameIntervalNs);
        f.image = std::move(img);
        syncFrames.push_back(std::move(f));
    }

    rawedit::OpticalSyncIntrinsics intrinsics;
    intrinsics.focalLengthPx = rawedit::focalLengthPxFromEquivalent(
        focalMm, static_cast<int>(syncFrames[0].image.w));
    rawedit::OpticalSyncOpts opts;
    opts.searchRangeMs = kOpticalSearchRangeMs;
    opts.repTimeSource = "capture+0.5*exposure (frame exposureTime; "
                         "capture+0.5*interval when absent)";
    const rawedit::OpticalSyncResult result = rawedit::refineOffsetOptically(
        anchor, syncFrames, series, intrinsics, opts);
    return rawedit::applyOpticalRefinement(anchor, result);
}

// The clip-wide stabilization plan cache (the choppy-playback fix,
// 2026-11-13). The plan — sync estimate + the whole-clip frameTs walk +
// computeStabilization — is a pure function of (request, buffer dims,
// gyro artifacts, the Source's frame series), NONE of which changes frame
// to frame during playback. The old code recomputed all of it per
// DISPLAYED frame: a 576-frame clip paid 576 metadata JSON parses (the
// frameTs walk) + a full clip plan per rendered frame — the measured
// choppy-with-stab smoking gun (stabilization OFF never enters this
// path, hence OFF = smooth).
//
// KEY (what invalidates): mode, strength, zoomLimit, focalMmOverride,
// trimMs (the StabRequest — a slider step changes exactly one of these
// and recomputes ONCE per step, not per frame), bufW/bufH (the pixel
// focal derives from the buffer width, so a tier change is a different
// plan), the gyro artifacts' PATH (the parse identity: a re-attached
// log is a different series even at the same settings) and frameCount
// (the frame series identity — a different clip is a different Source,
// and the cache lives inside the clip's own Entry, so a reopen starts
// empty by construction). Sync inputs need no key slots of their own:
// the frame-0 anchors come from THIS Source and the wall-clock anchor
// from the SAME gyro artifacts the path key already pins — EXCEPT the
// M5 syncRefine flag, which IS a key slot: the toggle changes the offset
// the plan rode (anchored vs optically refined), so flipping it must
// invalidate the plan and re-run the once-per-key refine.
//
// VALUE: the StabilizationResult (per-frame homographies + zooms + the
// angle list + the correction-scale fields of the 2026-11-13 audit fix —
// correctionScale per frame, clipCorrectionScale, min/mean
// correctionScale, invalidSampleFrames; all of them plan OUTPUT, so they
// ride the result wholesale and the cache key needs no new slots: the
// scale is a pure function of the key's own inputs) plus the plan-level
// measure numbers that are not per-frame slices (anchored / maxAngleDeg /
// framesInside / the sync verdict trio), so a cache hit serves the
// per-frame tail AND the debug measure line identically to a fresh
// compute. The frameTs vector and the sync model are NOT stored: they are
// compute inputs only (the measure path's framesToImu overlap is folded
// into framesInside at store time). ~61 KB for a 576-frame clip —
// trivial next to the Entry's CFA caches.
//
// THREADING: the cache lives in the session's Entry, whose access
// contract is the owner session's engine thread only (identical to
// cachedCfa/ring/mafdByPairEnd above/below); the registry mutex guards
// slot bookkeeping, not per-render reads. The export path opens its OWN
// handle (a fresh Entry) so preview and export never share a cache.
struct StabPlanSlot {
    // Key.
    rawedit::StabilizationMode mode = rawedit::StabilizationMode::Smooth;
    double strength = 0.5;
    double zoomLimit = 1.3;
    double focalMmOverride = 0.0;
    double trimMs = 0.0;
    bool syncRefine = false;
    int bufW = 0;
    int bufH = 0;
    std::string gyroPath;
    size_t frameCount = 0;
    // Value.
    bool valid = false;
    rawedit::StabilizationResult result{};
    bool anchored = false;
    double maxAngleDeg = 0.0;
    size_t framesInside = 0;
    int syncKind = 0;          // 0 manual, 1 anchored, 2 refined (StabMeasure)
    double syncOffsetMs = 0.0;
    double syncBoundMs = 0.0;
};

// A background optical refine (round 3). Owns everything it touches; the
// Entry may close while it runs (the result is then simply dropped).
struct RefineJob {
    std::atomic<bool> done{false};
    rawedit::SyncEstimate result{};  // written before done (release)
    // Key it was launched for (a toggle/focal/log change ignores it).
    std::string gyroPath;
    size_t frameCount = 0;
    double focalMm = 0.0;
};

// Round 3 stutter fix (2026-11-23): the preview flips buffer dims on every
// play/pause/drag (1280 settle, 640 drag, 1280 playback, full-res
// follow-up), and the single slot keyed on bufW/bufH rebuilt the WHOLE plan
// on each flip — measured 2.3-2.6 s per rebuild on device once the optical
// refine became the default, for the SAME offset every time. Now:
//  - a small round-robin set of plan slots (one per recent dims/settings),
//  - the sync estimate cached separately (it depends on the clip, the log,
//    the refine flag and the focal — never on the buffer dims), with the
//    optical refine on a background thread for preview paths,
//  - the frames' representative times cached (one metadata JSON parse per
//    frame per clip, not per plan).
struct StabPlanCache {
    static constexpr int kSlots = 4;
    StabPlanSlot slots[kSlots];
    int next = 0;

    bool syncValid = false;
    bool syncProvisional = false;  // anchor in use, a refine is pending
    std::string syncGyroPath;
    size_t syncFrameCount = 0;
    bool syncRefine = false;
    double syncFocalMm = 0.0;
    rawedit::SyncEstimate syncEst{};
    int64_t syncIntervalNs = 0;
    std::shared_ptr<RefineJob> refineJob;

    std::vector<int64_t> repTimes;

    void invalidatePlans() {
        for (StabPlanSlot& c : slots) c.valid = false;
    }
};

// The clip-wide stabilization plan evaluated at [frameIndex], for the
// buffer being warped ([bufW] x [bufH] — thumbnail dims on the preview
// path, full dims on the export path; the homography scales with the
// buffer because the pixel focal is derived from its width). Self-contained
// per render: the sync estimate comes from THIS Source's frame-0 anchors
// (the probe's exact idiom), so the export path — a fresh session over the
// same file — resolves the same offset as the preview. The trim composes
// per Sync.h: an anchored estimate keeps its verdict (trimOffsetMs over
// it); an unanchored one with a non-zero trim becomes the manual offset; an
// unanchored one with no trim stays honestly Unsynced — offsetKnown false,
// computeStabilization returns Unsynced identity frames and the caller
// skips the warp. Never a fabricated zero offset.
// [planCache], when non-null, is the handle's Entry cache (see
// StabPlanCache): a key match serves the plan without the frameTs walk or
// computeStabilization; a mismatch recomputes ONCE and stores. Null keeps
// the old always-compute behavior for callers without an Entry.
// [measure], when non-null, receives the debug line's numbers (Fix 4 of the
// 2026-11-12 audit): status/zooms/overlap as computed for THIS render —
// no extra work, the plan is already in hand.
// [fromCache], when non-null, reports whether the plan came from the cache
// (the debug timing line's cache-hit|computed split).
void stabilizationFrameFor(const StabRequest& req,
                          rawedit::Source& src,
                          int frameIndex,
                          int bufW, int bufH,
                          const GyroArtifacts* gyro,
                          rawedit::StabilizationFrame* out,
                          StabMeasure* measure = nullptr,
                          StabPlanCache* planCache = nullptr,
                          bool* fromCache = nullptr) {
    *out = rawedit::StabilizationFrame(); // identity + Off until proven
    if (measure != nullptr) {
        measure->anchored = false;
        measure->syncKind = 0;
        measure->syncOffsetMs = 0.0;
        measure->syncBoundMs = 0.0;
    }
    if (fromCache != nullptr) *fromCache = false;
    if (gyro == nullptr || bufW <= 0 || bufH <= 0) return;

    // Cache lookup: the key is the full request + buffer + gyro identity
    // (StabPlanCache above). A hit skips the sync estimate, the frameTs
    // walk AND computeStabilization — everything up to the per-frame
    // tail, which is the only part that varies frame to frame.
    // A finished background refine lands here (one atomic load per
    // frame): it replaces the provisional anchor and drops the plans built
    // on it, so the next lookup rebuilds — cheaply, sync and frame times
    // are cached — on the refined offset.
    if (planCache != nullptr && planCache->refineJob &&
        planCache->refineJob->done.load(std::memory_order_acquire)) {
        const std::shared_ptr<RefineJob> job = std::move(planCache->refineJob);
        planCache->refineJob.reset();
        if (planCache->syncValid && planCache->syncProvisional &&
            job->gyroPath == planCache->syncGyroPath &&
            job->frameCount == planCache->syncFrameCount &&
            job->focalMm == planCache->syncFocalMm && planCache->syncRefine) {
            planCache->syncEst = job->result;
            planCache->syncProvisional = false;
            planCache->invalidatePlans();
        }
    }

    StabPlanSlot* slot = nullptr;
    if (planCache != nullptr) {
        for (StabPlanSlot& c : planCache->slots) {
            if (c.valid &&
                c.mode == req.mode &&
                c.strength == req.strength &&
                c.zoomLimit == req.zoomLimit &&
                c.focalMmOverride == req.focalMmOverride &&
                c.trimMs == req.trimMs &&
                c.syncRefine == req.syncRefine &&
                c.bufW == bufW && c.bufH == bufH &&
                c.gyroPath == gyro->path &&
                c.frameCount == src.frameCount()) {
                slot = &c;
                break;
            }
        }
    }
    // A blocking (export) caller never rides a provisional anchor.
    if (slot != nullptr && !req.asyncRefine && planCache->syncProvisional) {
        slot = nullptr;
    }
    const bool hit = slot != nullptr;
    if (hit && fromCache != nullptr) *fromCache = true;

    // The plan in hand, whichever way it was obtained. A local keeps the
    // no-cache (legacy) path alive; with a cache the pointer pins the
    // Entry's copy so a store below is move-free.
    rawedit::StabilizationResult local;
    const rawedit::StabilizationResult* plan = nullptr;
    bool anchored = false;
    double maxAngleDeg = 0.0;
    size_t framesInside = 0;
    int syncKind = 0;
    double syncOffsetMs = 0.0;
    double syncBoundMs = 0.0;

    if (hit) {
        plan = &slot->result;
        anchored = slot->anchored;
        maxAngleDeg = slot->maxAngleDeg;
        framesInside = slot->framesInside;
        syncKind = slot->syncKind;
        syncOffsetMs = slot->syncOffsetMs;
        syncBoundMs = slot->syncBoundMs;
    } else {
        // Focal: the grade's override wins; 0 = the container's 35mm-equiv
        // value. Resolved FIRST so the optical refine below uses the same
        // focal the plan will (the refine's intrinsics and the plan's
        // pixel focal must be the same 35mm-equivalence assumption).
        // focalLengthPxFromEquivalent is the one documented, FLAGGED
        // fallback (f_px = width * mm / 36) — assumedFocal below wires
        // the IntrinsicsAssumed status so the assumption is visible,
        // never silent.
        const double focalMm = req.focalMmOverride > 0.0
            ? req.focalMmOverride
            : src.rawMeta().focalLengthMm;

        // Sync — cached per clip/log/refine-flag/focal (never per buffer
        // dims). The anchor is instant; the optical refine is seconds-class:
        // preview callers launch it on a background thread and ride the
        // lag-prior anchor meanwhile (the plan is rebuilt when it lands),
        // export callers wait for it.
        rawedit::SyncEstimate est;
        int64_t frameIntervalNs = 0;
        const bool syncHit = planCache != nullptr && planCache->syncValid &&
            planCache->syncGyroPath == gyro->path &&
            planCache->syncFrameCount == src.frameCount() &&
            planCache->syncRefine == req.syncRefine &&
            planCache->syncFocalMm == focalMm &&
            (req.asyncRefine || !planCache->syncProvisional);
        if (syncHit) {
            est = planCache->syncEst;
            frameIntervalNs = planCache->syncIntervalNs;
        } else {
            const rawedit::FrameInfo first = src.frameInfo(0);
            est = rawedit::estimateOffsetFromAnchors(
                first.recvdMs, gyro->imu.logStartWallMs, first.ptsUs * 1000,
                kReceiveLagPriorMs, kReceiveLagBoundMs);
            const size_t frames = src.frameCount();
            if (frames >= 2) {
                const int64_t firstTs = first.ptsUs * 1000;
                const int64_t lastTs = src.frameInfo(frames - 1).ptsUs * 1000;
                if (lastTs > firstTs) {
                    frameIntervalNs =
                        (lastTs - firstTs) / static_cast<int64_t>(frames - 1);
                }
            }
            bool provisional = false;
            if (req.syncRefine && est.isAnchored() && frameIntervalNs > 0) {
                // The refine measures against the bias-corrected gyro-only
                // series (round 3): with VQF's accel corrections in the
                // series it was rejected on two of four real handheld clips
                // that gyro-only synced.
                const int bgFd = req.asyncRefine && planCache != nullptr
                    ? src.reopenIndependentFd() : -1;
                if (bgFd >= 0) {
                    auto job = std::make_shared<RefineJob>();
                    job->gyroPath = gyro->path;
                    job->frameCount = frames;
                    job->focalMm = focalMm;
                    const rawedit::SyncEstimate anchorCopy = est;
                    const rawedit::OrientationSeries seriesCopy = gyro->gyroOnly;
                    const int64_t interval = frameIntervalNs;
                    const double fmm = focalMm;
                    std::thread([job, bgFd, anchorCopy, seriesCopy, interval, fmm]() {
                        rawedit::SyncEstimate out = anchorCopy;
                        auto opened = rawedit::Source::open(bgFd);
                        ::close(bgFd);
                        if (opened.isOk()) {
                            out = refineSyncEstimate(**opened.value, seriesCopy,
                                                     anchorCopy, interval, fmm);
                        }
                        job->result = out;
                        job->done.store(true, std::memory_order_release);
                    }).detach();
                    planCache->refineJob = job;
                    provisional = true;
                } else {
                    est = refineSyncEstimate(src, gyro->gyroOnly,
                                             est, frameIntervalNs, focalMm);
                }
            }
            if (planCache != nullptr) {
                planCache->syncValid = true;
                planCache->syncProvisional = provisional;
                planCache->syncGyroPath = gyro->path;
                planCache->syncFrameCount = src.frameCount();
                planCache->syncRefine = req.syncRefine;
                planCache->syncFocalMm = focalMm;
                planCache->syncEst = est;
                planCache->syncIntervalNs = frameIntervalNs;
                planCache->invalidatePlans();  // new sync -> old plans stale
            }
        }

        rawedit::SyncModel model = est.model;
        bool offsetKnown = false;
        if (est.confidence == rawedit::SyncConfidence::Refined) {
            // MAPPING CONTRACT (OpticalSync.h, binding): refinedOffsetNs
            // maps t_imu = repTimeNs + refinedOffsetNs. Since round 3 the
            // plan's frameTs ARE those representative times (repTimeNs()
            // above, shared with the refine), so no half-interval shift
            // is composed in. The trim composes MANUALLY over it (the core
            // trim helper would trim the anchor's model, which a refined
            // estimate never touched).
            // Round 3: frameTs below ARE the representative times the
            // refine measured against, so the refined offset applies as is.
            offsetKnown = true;
            model.offsetNs = est.refinedOffsetNs +
                             static_cast<int64_t>(
                                 req.trimMs * 1000000.0);
        } else if (est.isAnchored()) {
            offsetKnown = true;
            if (req.trimMs != 0.0) {
                model = rawedit::trimOffsetMs(est, req.trimMs).model;
            }
        } else if (req.trimMs != 0.0) {
            offsetKnown = true;
            model = rawedit::manualOffsetMs(req.trimMs).model;
        }
        // else: unanchored + no trim -> offsetKnown stays false (Unsynced).
        anchored = est.isAnchored() ||
                   est.confidence == rawedit::SyncConfidence::Refined;
        syncBoundMs = est.errorBoundMs;
        syncOffsetMs = static_cast<double>(model.offsetNs) / 1000000.0;
        syncKind = est.confidence == rawedit::SyncConfidence::Refined ? 2
                 : est.isAnchored() ? 1 : 0;

        // Focal: resolved above the sync block so the refine shares it.
        const double focalPx = rawedit::focalLengthPxFromEquivalent(
            focalMm, bufW);

        rawedit::StabilizationParams params;
        params.mode = req.mode;
        params.strength = req.strength;
        params.zoomLimit = req.zoomLimit;
        params.focalLengthPx = focalPx;
        params.width = bufW;
        params.height = bufH;
        // principalPoint keeps the {0,0} sentinel -> the buffer center;
        // the warp's cx/cy must match that resolution exactly
        // (width/2, height/2).

        // Frame timestamps: the develop's frame clock (ptsUs) for the
        // whole clip — frameInfo is metadata-only, so this walk adds no
        // decode, but each call parses the frame's metadata JSON, which
        // is exactly why the plan is cached now (once per key change,
        // not once per displayed frame).
        const size_t frames = src.frameCount();
        // Representative times (capture + 0.5*exposure — round 3): the
        // instant each frame's content was seen, the same formation the
        // optical refine used.
        std::vector<int64_t> frameTs;
        if (planCache != nullptr && planCache->repTimes.size() == frames) {
            frameTs = planCache->repTimes;
        } else {
            frameTs.resize(frames);
            for (size_t i = 0; i < frames; ++i) {
                frameTs[i] = repTimeNs(src.frameInfo(i), frameIntervalNs);
            }
            if (planCache != nullptr) planCache->repTimes = frameTs;
        }

        // Smooth / LockFirstFrame ride the gyro-only series; HorizonLock
        // needs the VQF series (its gravityCamera pairs with VQF's last
        // quaternion).
        const rawedit::OrientationSeries& stabSeries =
            req.mode == rawedit::StabilizationMode::HorizonLock || gyro->gyroOnly.empty()
                ? gyro->orientation.series
                : gyro->gyroOnly;
        rawedit::StabilizationResult computed = rawedit::computeStabilization(
            stabSeries, model, frameTs,
            gyro->orientation.gravityCamera, offsetKnown,
            /*assumedFocal=*/true, params);
        for (double a : computed.relativeAngleDeg)
            maxAngleDeg = std::fmax(maxAngleDeg, a);
        // IMU overlap: the same framesToImu the plan's LowOverlap flags
        // come from — frames mapped inside the gyro span (samples in the
        // window). Cheap: one pass over the already-mapped timestamps,
        // and folded into the cache so a hit never re-walks it.
        const rawedit::FrameSync overlap = rawedit::framesToImu(
            frameTs, model, gyro->orientation.series.firstTs(),
            gyro->orientation.series.lastTs());
        framesInside = overlap.frameCount - overlap.beforeGyroStart -
                       overlap.afterGyroEnd;

        if (planCache != nullptr) {
            StabPlanSlot& dst = planCache->slots[planCache->next];
            planCache->next = (planCache->next + 1) % StabPlanCache::kSlots;
            dst.mode = req.mode;
            dst.strength = req.strength;
            dst.zoomLimit = req.zoomLimit;
            dst.focalMmOverride = req.focalMmOverride;
            dst.trimMs = req.trimMs;
            dst.syncRefine = req.syncRefine;
            dst.bufW = bufW;
            dst.bufH = bufH;
            dst.gyroPath = gyro->path;
            dst.frameCount = frames;
            dst.valid = true;
            dst.anchored = anchored;
            dst.maxAngleDeg = maxAngleDeg;
            dst.framesInside = framesInside;
            dst.syncKind = syncKind;
            dst.syncOffsetMs = syncOffsetMs;
            dst.syncBoundMs = syncBoundMs;
            dst.result = std::move(computed);
            plan = &dst.result;
        } else {
            local = std::move(computed);
            plan = &local;
        }
    }

    // Per-frame tail: identical for a cache hit and a fresh compute —
    // the plan is in hand either way.
    if (frameIndex >= 0 &&
        static_cast<size_t>(frameIndex) < plan->frames.size()) {
        *out = plan->frames[static_cast<size_t>(frameIndex)];
    }
    if (measure != nullptr) {
        measure->status = out->status;
        measure->requiredZoom = plan->requiredZoom;
        measure->appliedZoom = plan->appliedZoom;
        measure->framesTotal = plan->frames.size();
        if (static_cast<size_t>(frameIndex) <
            plan->relativeAngleDeg.size()) {
            measure->frameAngleDeg = plan->relativeAngleDeg[
                static_cast<size_t>(std::max(0, frameIndex))];
        }
        measure->maxAngleDeg = maxAngleDeg;
        measure->framesInside = framesInside;
        measure->anchored = anchored;
        measure->syncKind = syncKind;
        measure->syncOffsetMs = syncOffsetMs;
        measure->syncBoundMs = syncBoundMs;
        // Correction-scale honesty (audit fix 2026-11-13): the numbers ride
        // the plan wholesale (cache value or fresh compute — the fields are
        // StabilizationResult members, so a cache hit serves them without
        // any extra walk). The refusing plans zero them in the core, so a
        // skip line never carries a fabricated scale; a plan inside budget
        // carries all-1.0 scales and the reduction is visible exactly when
        // the budget demanded it.
        measure->clipScale = plan->clipCorrectionScale;
        measure->minScale = plan->minCorrectionScale;
        measure->meanScale = plan->meanCorrectionScale;
        measure->invalidSamples = plan->invalidSampleFrames;
        if (static_cast<size_t>(frameIndex) <
            plan->correctionScale.size()) {
            measure->frameScale = plan->correctionScale[
                static_cast<size_t>(std::max(0, frameIndex))];
        }
    }
}

// ---- Image-based stabilization (package S4, docs/IMAGE_STAB_PLAN.md) ----
//
// The per-handle state of the image engine: the clip's raw pair records
// (loaded once from the analysis file) and a tiny cache of built plans. The
// plan is a pure function of (records, mode, strength, zoomLimit, range,
// aspect); it is NORMALIZED (heights), so the preview tiers and the export
// share one plan and only the final matrix is composed per buffer size
// (ImageStabPlan::frame -> frameWarpM). Same threading contract as
// StabPlanCache: the owner session's engine thread only.
struct ImageStabRequest {
    int mode = 0;            // 0 Smooth, 1 Lock (anything else = Smooth)
    double strength = 0.5;   // 0..1
    double zoomLimit = 1.15;
    long rangeStart = 0;
    long rangeEnd = -1;      // < 0 = through the last frame
};

struct ImagePlanSlot {
    bool valid = false;
    ImageStabRequest req;
    size_t rs = 0, re = 0;
    uint64_t aspectBits = 0;
    std::shared_ptr<const rawedit::ImageStabPlan> plan;
};

struct ImageStabEntry {
    std::shared_ptr<const rawedit::ImagePath> path;
    ImagePlanSlot slots[2];
    int next = 0;
};

// The CPU render calls carry the image engine through the existing
// gyroPath string argument as "ristab-image:<rangeStart>:<rangeEnd>" (the
// ten CPU JNI entries keep their signatures; mode/strength/zoomLimit ride
// the ordinary stab args). A real gyro path never starts with this prefix.
constexpr const char kImageStabPrefix[] = "ristab-image:";

bool parseImageStabArg(const std::string& arg, ImageStabRequest* out) {
    const size_t plen = sizeof(kImageStabPrefix) - 1;
    if (arg.compare(0, plen, kImageStabPrefix) != 0) return false;
    long a = 0, b = -1;
    if (std::sscanf(arg.c_str() + plen, "%ld:%ld", &a, &b) < 1) return false;
    out->rangeStart = a;
    out->rangeEnd = b;
    return true;
}

// The plan for [r] on this handle, or nullptr when no analysis is loaded.
const rawedit::ImageStabPlan* imagePlanFor(ImageStabEntry& e,
                                           const ImageStabRequest& r,
                                           double aspect) {
    if (!e.path || e.path->recs.empty()) return nullptr;
    const size_t n = e.path->recs.size();
    size_t rs = r.rangeStart < 0 ? 0 : static_cast<size_t>(r.rangeStart);
    size_t re = (r.rangeEnd < 0 || static_cast<size_t>(r.rangeEnd) >= n)
        ? n - 1 : static_cast<size_t>(r.rangeEnd);
    if (rs >= n) rs = n - 1;
    if (re < rs) re = rs;
    uint64_t ab;
    std::memcpy(&ab, &aspect, sizeof ab);
    for (const ImagePlanSlot& c : e.slots) {
        if (c.valid && c.req.mode == r.mode && c.req.strength == r.strength &&
            c.req.zoomLimit == r.zoomLimit && c.rs == rs && c.re == re &&
            c.aspectBits == ab)
            return c.plan.get();
    }
    rawedit::ImageStabParams p;
    p.mode = r.mode;
    p.strength = std::isfinite(r.strength) ? std::min(1.0, std::max(0.0, r.strength)) : 0.5;
    p.zoomLimit = std::isfinite(r.zoomLimit) ? std::min(1.5, std::max(1.0, r.zoomLimit)) : 1.15;
    ImagePlanSlot& slot = e.slots[e.next];
    e.next = (e.next + 1) % 2;
    slot.plan = std::make_shared<const rawedit::ImageStabPlan>(
        rawedit::ImageStabPlan::build(e.path->recs, p, rs, re, aspect));
    slot.req = r;
    slot.rs = rs;
    slot.re = re;
    slot.aspectBits = ab;
    slot.valid = true;
    return slot.plan.get();
}

// One frame's verdict: the correction frame, or false when there is no
// plan / the frame is out of range.
bool imageFrameFor(ImageStabEntry& e, const ImageStabRequest& r,
                   rawedit::Source& src, int frameIndex,
                   const rawedit::ImageStabFrame** out) {
    if (frameIndex < 0) return false;
    const rawedit::FrameInfo info = src.frameInfo(static_cast<size_t>(frameIndex));
    if (info.width == 0 || info.height == 0) return false;
    const double aspect = static_cast<double>(info.width) / static_cast<double>(info.height);
    const rawedit::ImageStabPlan* plan = imagePlanFor(e, r, aspect);
    if (plan == nullptr || static_cast<size_t>(frameIndex) >= plan->size()) return false;
    *out = &plan->frame(static_cast<size_t>(frameIndex));
    return true;
}

// The warp input for one render (gyro Phase 5). gyro == nullptr is the
// no-warp default: the Kotlin layer already gated off / no-attachment down
// to a null gyroPath (the tier gate passes at every tier since the
// 2026-11-12 audit fix), and a log that went missing since the attach
// probe degrades the same way — so a default StabInput warps nothing and
// costs nothing. planCache is the handle's Entry plan cache (nullptr for
// callers without an Entry — the legacy always-compute behavior): it is
// resolved here, once per render, so applyStabilization's call into
// stabilizationFrameFor carries it.
struct StabInput {
    StabRequest request;
    rawedit::Source* source = nullptr;
    int frameIndex = -1;
    const GyroArtifacts* gyro = nullptr;
    StabPlanCache* planCache = nullptr;
    // Image engine (S4): non-null = warp from the handle's analysis.
    ImageStabEntry* image = nullptr;
    ImageStabRequest imageReq;
};

// resolveStabilization's result: ok=false is a .gcsv parse failure (error
// state set — the render must fail like a LUT parse failure); input.gyro ==
// nullptr means this render simply does not warp.
struct StabResolution {
    bool ok = true;
    StabInput input;
};

// Resolves the six flat JNI stabilization params into the warp input for
// this render. The Kotlin boundary already did the gating (stabilization
// off or no attachment -> null gyroPath; every tier passes the tier gate
// since the 2026-11-12 audit fix), so the ONLY decisions left here are
// the cache lookup and the honest failure. strength arrives already in
// rawedit's 0..1 scale (GradeK percent / 100 at the Kotlin boundary, the
// lutStrength precedent). [planCache] is the handle's Entry cache,
// forwarded into the input (nullptr = the legacy uncached path).
StabResolution resolveStabilization(JNIEnv* env, jstring gyroPath,
                                    jint stabMode, jfloat stabStrength,
                                    jfloat stabZoomLimit, jfloat stabFocalMm,
                                    jfloat stabTrimMs,
                                    rawedit::Source* src, int frameIndex,
                                    StabPlanCache* planCache = nullptr,
                                    bool asyncRefine = false,
                                    ImageStabEntry* image = nullptr) {
    StabResolution r;
    if (gyroPath != nullptr && image != nullptr) {
        // The image-engine sentinel (see kImageStabPrefix): no gyro log.
        const char* chars = env->GetStringUTFChars(gyroPath, nullptr);
        if (chars != nullptr) {
            const std::string arg(chars);
            env->ReleaseStringUTFChars(gyroPath, chars);
            ImageStabRequest ir;
            if (parseImageStabArg(arg, &ir)) {
                ir.mode = static_cast<int>(stabMode);
                ir.strength = static_cast<double>(stabStrength);
                ir.zoomLimit = static_cast<double>(stabZoomLimit);
                r.input.source = src;
                r.input.frameIndex = frameIndex;
                r.input.image = image;
                r.input.imageReq = ir;
                return r;
            }
        }
    }
    const GyroArtifacts* gyro = nullptr;
    if (!resolveGyro(env, gyroPath, &gyro)) {
        r.ok = false;
        return r;
    }
    if (gyro == nullptr) return r; // off / no log: the no-warp default
    r.input.request = stabRequestOf(stabMode, stabStrength, stabZoomLimit,
                                    stabFocalMm, stabTrimMs);
    r.input.request.asyncRefine = asyncRefine;
    r.input.source = src;
    r.input.frameIndex = frameIndex;
    r.input.gyro = gyro;
    r.input.planCache = planCache;
    return r;
}

// The shared warp step (gyro Phase 5): evaluates the clip plan at the
// buffer's OWN dims and warps [img] in place when the plan says this frame
// warps. Placement (binding decision): BEFORE the upright rotation, on the
// developed STORED-ORIENTATION buffer, identically on the preview and
// export paths — the homography is computed in the stored frame, and the
// export path rotates in Kotlin AFTER the native return
// (RotationState.rotateRgb888), so the warp composes with the rotation
// either way. No-op on the default input or a refusing status (Off / NoImu
// / Unsynced carry identity H and MUST NOT pay the warp cost).
//
// [maxDim] is the render's preview tier (0 = full res, the export path and
// the full-res follow-up). It gates ONLY the "ritim-stab" line (audit fix
// 2026-11-12): the warp itself applies at EVERY tier (the Fix 1 rule), but
// that log fires on settle-class renders only — the paused/settle tier
// (>= 1280) and full res — so a slider drag or playback does not spam one
// line per frame. One line per settle render, tag "ritim-stab". The
// "ritim-stab-timing" line (2026-11-13) is NOT tier-gated: it fires per
// rendered frame at every tier, because the owner's ON/OFF playback
// comparison happens during playback, not at the settle.
void applyStabilization(const StabInput& in, rawedit::ImageF& img,
                        int maxDim = 0) {
    if (in.image != nullptr && in.source != nullptr) {
        // Image engine (S4): the CPU reference of the GPU draw 10 — the
        // same plan frame, the same H/zoom composition, warpFrame resamples.
        if (img.w == 0 || img.h == 0) return;
        const rawedit::ImageStabFrame* f = nullptr;
        if (!imageFrameFor(*in.image, in.imageReq, *in.source, in.frameIndex, &f)) return;
        double m[9];
        bool active = false;
        if (!rawedit::frameWarpM(*f, static_cast<int>(img.w), static_cast<int>(img.h), m, &active) ||
            !active)
            return;
        double h[9];
        rawedit::simToHomographyPx(f->corr, static_cast<int>(img.w), static_cast<int>(img.h), h);
        img = rawedit::warpFrame(img, h, f->zoom,
                                 static_cast<double>(img.w) / 2.0,
                                 static_cast<double>(img.h) / 2.0);
        return;
    }
    if (in.gyro == nullptr || in.source == nullptr) return;
    if (img.w == 0 || img.h == 0) return;
    const bool debug = gStabDebugLog.load(std::memory_order_relaxed);
    const bool wantLog = debug && maxDim != 480 && maxDim != 720;
    rawedit::StabilizationFrame frame;
    StabMeasure measure;
    bool planFromCache = false;
    const auto planStart = std::chrono::steady_clock::now();
    stabilizationFrameFor(in.request, *in.source, in.frameIndex,
                          static_cast<int>(img.w), static_cast<int>(img.h),
                          in.gyro, &frame, debug ? &measure : nullptr,
                          in.planCache, debug ? &planFromCache : nullptr);
    const auto planEnd = std::chrono::steady_clock::now();
    if (wantLog) {
        // 320: the applied line's worst case (long status name, 6-digit
        // frame/overlap counts) is ~244 chars; the margin keeps the
        // correction-scale fields from ever truncating mid-number.
        char line[320];
        // Skip reasons read honestly: off/no-imu/unsynced say WHY nothing
        // was applied; the warp statuses carry the numbers that were.
        if (in.request.mode == rawedit::StabilizationMode::Off) {
            std::snprintf(line, sizeof line,
                "skip: mode off (frame %d, %dx%d)", in.frameIndex,
                static_cast<int>(img.w), static_cast<int>(img.h));
        } else if (!stabWarps(frame)) {
            std::snprintf(line, sizeof line,
                "skip: %s (frame %d, %dx%d)",
                rawedit::stabilizationStatusName(frame.status), in.frameIndex,
                static_cast<int>(img.w), static_cast<int>(img.h));
        } else {
            // scale/minScale/meanScale: the correction actually applied as
            // a fraction of the full correction (audit fix 2026-11-13).
            // 1.000 everywhere = the budget covered the full correction;
            // below 1.0 = the correction was honestly reduced to fit the
            // zoom limit (the alternative was clamped edge pixels). The
            // owner's device re-test reads exactly these: at high strength
            // with the limit raised, scale=1.000 and no edge tearing; at a
            // tight limit, scale<1 and the correction visibly reduced.
            std::snprintf(line, sizeof line,
                "applied: mode=%d strength=%.2f frame=%d angle=%.3fdeg "
                "maxAngle=%.3fdeg requiredZoom=%.4f appliedZoom=%.4f "
                "scale=%.4f minScale=%.4f meanScale=%.4f invalid=%zu "
                "imuOverlap=%zu/%zu status=%s %s",
                static_cast<int>(in.request.mode), in.request.strength,
                in.frameIndex, measure.frameAngleDeg, measure.maxAngleDeg,
                measure.requiredZoom, measure.appliedZoom,
                measure.frameScale, measure.minScale, measure.meanScale,
                measure.invalidSamples,
                measure.framesInside, measure.framesTotal,
                rawedit::stabilizationStatusName(frame.status),
                measure.syncKind == 2
                    ? "refined"
                    : measure.anchored ? "anchored" : "manual-trim");
        }
        __android_log_print(ANDROID_LOG_INFO, "ritim-stab", "%s", line);
    }
    if (!stabWarps(frame)) {
        if (debug) {
            // A refusing frame (Off / NoImu / Unsynced) still pays the plan
            // span; the warp is what it skipped. Same line shape as the
            // applied case — a skip simply reads warpMs=0.000 — so the
            // owner's parser sees one uniform format per rendered frame.
            // The sync token (M5 commit b) is APPEND-ONLY: a pre-M5 log
            // parser reading the first five fields keeps working, and the
            // token names which offset the plan rode.
            const double planMs = std::chrono::duration<double, std::milli>(
                planEnd - planStart).count();
            __android_log_print(ANDROID_LOG_INFO, "ritim-stab-timing",
                "frame=%d planMs=%.3f(%s) warpMs=0.000 totalMs=%.3f "
                "sync=%s offsetMs=%.3f backend=cpu",
                in.frameIndex, planMs,
                planFromCache ? "cache-hit" : "computed", planMs,
                stabSyncKindName(measure.syncKind), measure.syncOffsetMs);
        }
        return;
    }
    // cx/cy resolve the principalPoint sentinel exactly the way the core
    // plan resolves it ({0,0} sentinel -> the buffer center): the warp and
    // the plan must agree or the crop drifts off the intended center.
    const double cx = static_cast<double>(img.w) / 2.0;
    const double cy = static_cast<double>(img.h) / 2.0;
    const auto warpStart = std::chrono::steady_clock::now();
    img = rawedit::warpFrame(img, frame.h, frame.zoom, cx, cy);
    const auto warpEnd = std::chrono::steady_clock::now();
    if (debug) {
        const double planMs = std::chrono::duration<double, std::milli>(
            planEnd - planStart).count();
        const double warpMs = std::chrono::duration<double, std::milli>(
            warpEnd - warpStart).count();
        // The sync token (M5 commit b) is APPEND-ONLY: the first five
        // fields keep their pre-M5 shape and the appended trio names which
        // offset the plan rode — the owner's ON/OFF A/B reads
        // sync=refined vs sync=anchored directly off this line. The
        // backend marker (the GPU warp port's commit b) is appended the
        // same way: backend=cpu here, backend=gpu on the resolver's line,
        // so the A/B parser tells the two apart without a format change.
        __android_log_print(ANDROID_LOG_INFO, "ritim-stab-timing",
            "frame=%d planMs=%.3f(%s) warpMs=%.3f totalMs=%.3f "
            "sync=%s offsetMs=%.3f backend=cpu",
            in.frameIndex, planMs,
            planFromCache ? "cache-hit" : "computed", warpMs,
            planMs + warpMs,
            stabSyncKindName(measure.syncKind), measure.syncOffsetMs);
    }
}

// Handle registry: a small fixed table keeps the bridge simple and avoids
// passing raw pointers over JNI. Each session confines ITS calls to one
// engine thread (one motioncam decoder is not concurrency-safe), but the
// preview engine thread and the export engine thread share THIS table —
// insert/close from both must not race on slot bookkeeping (the owner's
// "too many open clips" class of failure), so the table itself is guarded.
constexpr int kMaxSources = 8;

// One immutable decoded CFA. Every decoded frame is wrapped in a shared
// const buffer the moment readFrame returns it, and the interactive cache,
// the temporal ring and the merge input all hold shared_ptrs to the SAME
// allocation: a frame is decoded at most once per eviction cycle and never
// copied between caches. Const-by-construction also enforces the Temporal.h
// "pristine inputs" contract — nothing can write a merged frame back into a
// buffer the ring still shares.
using CfaBuffer = std::shared_ptr<const std::vector<uint16_t>>;

// One decoded CFA in the temporal neighbor ring, keyed by frame index.
// PRISTINE by contract: the ring stores only what readFrame returned —
// temporal OUTPUT is never fed back as temporal INPUT (Temporal.h "what the
// caller owns"), so a merged frame can never become another merge's input.
struct RingFrame {
    int index = -1;
    CfaBuffer cfa;
};

// Temporal neighbor ring capacity (DN-09): center + prev + next is 3; the
// 4th slot lets a one-frame scrub back-and-forth stay cached. A 4K CFA is
// ~16.6 MB (uint16), so the ring bound is ~66 MB per open clip at 4K — the
// documented worst case (the ring is cleared on close/reopen and emptied
// when temporal NR turns off).
constexpr size_t kTemporalRingCapacity = 4;

struct Entry {
    std::unique_ptr<rawedit::Source> source;
    bool inUse = false;
    // Interactive slider cache (owner request 2026-11-10 section 1): the
    // last decoded CFA for THIS handle, so a grade-only re-render skips the
    // decode. Frame-keyed; a new handle (reopen) starts with an empty cache.
    // All access is confined to the owner session's engine thread except
    // slot bookkeeping, which the registry mutex already guards.
    CfaBuffer cachedCfa;
    rawedit::FrameInfo cachedInfo{};
    int cachedFrameIndex = -1;
    // Temporal NR state (spec DN-05..DN-09), same threading contract as the
    // interactive cache above (owner session's engine thread only):
    //   ring           — LRU of pristine decoded CFAs, see RingFrame;
    //   mergedCfa      — the last temporal merge OUTPUT, non-null while
    //                    mergedFrameIndex/mergedStrength match the request
    //                    (the merge is a pure function of the pristine
    //                    window + strength, so a grade-only re-render — any
    //                    non-temporal slider — reuses it instead of
    //                    re-merging).
    std::vector<RingFrame> ring;
    // Per-pair MAFD scene scores (source-comparison item #8, the trend
    // gate's memory): pair (a, a+1) is keyed by its END index a+1. The
    // score is a pure function of the PRISTINE decoded pair, so entries
    // never go stale for a given clip; the map is cleared whenever the
    // temporal caches are (off toggle, close) so a clip with temporal NR
    // off never holds temporal memory between renders. Bounded by the
    // prune in temporalMergedCfa (keys stay within +-2 of the rendered
    // frame). Same threading contract as the ring: owner engine thread.
    std::map<int, float> mafdByPairEnd;
    int mergedFrameIndex = -1;
    float mergedStrength = -1.0f;
    CfaBuffer mergedCfa;
    // Stabilization plan cache (the choppy-playback fix, 2026-11-13):
    // the clip-wide plan — sync estimate + frameTs walk +
    // computeStabilization — is a pure function of the request + buffer
    // dims + gyro artifacts + this Source's frame series, so it computes
    // ONCE per key change instead of once per displayed frame (the old
    // per-render recompute was the choppy-with-stab bug; a 576-frame clip
    // paid 576 metadata JSON parses per frame). Same threading contract
    // as the caches above: owner session's engine thread only. See
    // StabPlanCache for the key/invalidation rules.
    StabPlanCache stabPlan;
    // Image-based stabilization (S4): the loaded analysis + plan cache.
    ImageStabEntry imageStab;
};

Entry gEntries[kMaxSources];
std::mutex gRegistryMutex;

// Drops every per-session cache of one Entry (interactive + temporal). Call
// sites hold the registry mutex. The shared_ptr resets drop the Entry's
// references so the buffers free with the last owner — a closed 4K clip's
// ~66 MB ring must not stay resident.
void clearEntryCaches(Entry& e) {
    e.cachedCfa = nullptr;
    e.cachedInfo = rawedit::FrameInfo{};
    e.cachedFrameIndex = -1;
    e.ring.clear();
    e.ring.shrink_to_fit();
    e.mafdByPairEnd.clear();
    e.mergedFrameIndex = -1;
    e.mergedStrength = -1.0f;
    e.mergedCfa = nullptr;
    e.stabPlan = StabPlanCache{}; // a reopened handle starts planless
    e.imageStab = ImageStabEntry{};
}

int64_t insertSource(std::unique_ptr<rawedit::Source> src) {
    std::lock_guard<std::mutex> lock(gRegistryMutex);
    for (int i = 0; i < kMaxSources; ++i) {
        if (!gEntries[i].inUse) {
            gEntries[i].source = std::move(src);
            gEntries[i].inUse = true;
            // A reopened slot starts with empty caches.
            clearEntryCaches(gEntries[i]);
            // Handle packs slot index; slots are tiny so this is exact.
            return static_cast<int64_t>(i) + 1;
        }
    }
    setError("openSource: too many open clips (recovery: close a clip and retry)");
    return 0;
}

rawedit::Source* sourceFor(int64_t handle) {
    if (handle <= 0 || handle > kMaxSources) {
        setError("invalid clip handle (recovery: reopen the clip)");
        return nullptr;
    }
    // Only the bookkeeping read is guarded: the returned Source* stays valid
    // because a handle is closed solely from the session's own engine thread
    // (drained after that session's renders), never from another thread.
    std::lock_guard<std::mutex> lock(gRegistryMutex);
    Entry& e = gEntries[handle - 1];
    if (!e.inUse || !e.source) {
        setError("clip is closed (recovery: reopen the clip)");
        return nullptr;
    }
    return e.source.get();
}

jstring toJavaString(JNIEnv* env, const std::string& s) {
    return env->NewStringUTF(s.c_str());
}

// Preview pipeline helpers -----------------------------------------------------
//
// Decode -> developThumbnail (CFA decimation + the unchanged developCpu
// reference pipeline, core/Thumbnail.h) -> linearToRec709 -> clamp [0,1]
// -> 8-bit ARGB. Stage tokens + ErrorCode travel through thread-locals so
// the Kotlin layer can map stage + cause + recovery (spec SYS-02).

// Smallest strideEvery N (>= 1) whose thumbnail fits inside maxDim on the
// long edge, per the thumbnail math (outW = 2*ceil(width/2/N)). N = 1 is the
// identity full-res develop.
int strideFor(const rawedit::FrameInfo& info, int maxDim) {
    // Single-sourced in gles/PreviewDims.h (GPU preview blit fix,
    // 2026-11-30): the CPU and GPU previews and the warp resolvers all
    // read the same rule; core/tests/test_preview_dims.cpp pins it.
    return gles::previewStrideFor(info.width, info.height, maxDim);
}

// GradeK -> rawedit::Grade: identity field mapping, floats as-is. The grade
// floats travel as flat jfloat parameters (same style as the original four):
// the calls are per-frame and the JVM passes floats in registers, so a
// jfloatArray would only add a GetFloatArrayElements copy per render with no
// safety gain. The three RAW booleans (asShot, highlightReconstruction,
// keepVignetting) follow the same flat-register style as jbooleans; the
// detail/tonemap package (COL-15/COL-16) appends two floats and the tonemap
// selector int in the same style; temporal NR (DN-05..DN-09) appends its
// toggle + strength the same way. Parameter order = GradeK field order
// (Develop.h Grade order): exposureEv, highlights, tempK, tint, saturation,
// blackPoint, whitePoint, shadows, midtones, contrast, asShot,
// highlightReconstruction, keepVignetting, sharpness, detail, tonemap. The
// LUT package (COL-07) appends the strength blend float in the same style;
// the Kotlin layer maps GradeK's 0..100 percent to rawedit's 0..1 blend
// before the call, so the jfloat here is already native-scale. The noise
// package (DN-01..08) appends its two floats, and the temporal package
// (DN-05..09) its bool+float, last, in rawedit's native scale. The color
// package (COL-13) appends its nine floats after temporalStrength in Grade
// order: six wheel offsets (unit-disc [-1,1], (0,0) neutral) and three
// split-tone scalars (two hue degrees with -1 = off, balance -100..100).
// developCpu
// itself ignores the temporal fields (the bridge applies the stage to the
// CFA before developCpu); they ride Grade so the whole grade pipeline
// carries them like any other control.
rawedit::Grade gradeFromKotlin(float exposureEv, float highlights, float tempK, float tint,
                               float saturation, float blackPoint, float whitePoint,
                               float shadows, float midtones, float contrast,
                               bool asShot, bool highlightReconstruction, bool keepVignetting,
                               bool highlightRecovery, bool glitterSuppress,
                               float sharpness, float detail, int tonemap,
                               float lutStrength,
                               float noiseReduction, float chromaDenoise,
                               bool temporalNr, float temporalStrength,
                               float wheelShadowX, float wheelShadowY,
                               float wheelMidX, float wheelMidY,
                               float wheelHighX, float wheelHighY,
                               float splitShadowHue, float splitHighlightHue,
                               float splitBalance,
                               float highlightKneeRef = 0.0f) {
    rawedit::Grade g;
    g.exposureEv = exposureEv;
    g.highlights = highlights;
    g.tempK = tempK;
    g.tint = tint;
    g.saturation = saturation;
    g.blackPoint = blackPoint;
    g.whitePoint = whitePoint;
    g.shadows = shadows;
    g.midtones = midtones;
    g.contrast = contrast;
    g.asShot = asShot;
    g.highlightReconstruction = highlightReconstruction;
    g.keepVignetting = keepVignetting;
    g.highlightRecovery = highlightRecovery;
    g.glitterSuppress = glitterSuppress;
    g.sharpness = sharpness;
    g.detail = detail;
    g.tonemap = tonemap;
    g.lutStrength = lutStrength;
    g.noiseReduction = noiseReduction;
    g.chromaDenoise = chromaDenoise;
    g.temporalNr = temporalNr;
    g.temporalStrength = temporalStrength;
    g.wheelShadowX = wheelShadowX;
    g.wheelShadowY = wheelShadowY;
    g.wheelMidX = wheelMidX;
    g.wheelMidY = wheelMidY;
    g.wheelHighX = wheelHighX;
    g.wheelHighY = wheelHighY;
    g.splitShadowHue = splitShadowHue;
    g.splitHighlightHue = splitHighlightHue;
    g.splitBalance = splitBalance;
    g.highlightKneeRef = highlightKneeRef;  // D3 (0 = unmeasured = legacy knee 0.18)
    return g;
}

// D1 (docs/DCG_PLAN.md, report P1): the RAW Levels override from the
// decoded grade parcel's eight appended slots. The -1 sentinel crosses
// verbatim (the parcel's negatives-preserved rule), and an all-sentinel
// result is the EMPTY override — resolveRawLevels then resolves exactly
// the way the pre-D1 pipeline did, so the develop output is bit-identical.
// The fold is hand-written here (not generated) for the same reason
// lutStrength is: the override is a rawedit::RawLevelsOverride, a value
// type SEPARATE from rawedit::Grade, carried by developCpu's own appended
// parameter rather than a Grade member.
rawedit::RawLevelsOverride rawLevelsFromParcel(const gles::DevelopGrade& g) {
    return gles::rawLevelsFromGrade<rawedit::RawLevelsOverride>(g);  // one construction, shared with the GPU session folds
}

// The same fold from the flat preview doors' eight trailing jfloat
// arguments (the "JNI flat argument AT THE END" rule; the parcel doors
// come through rawLevelsFromParcel above — one construction, two arrival
// shapes, the lutStrength precedent).
rawedit::RawLevelsOverride rawLevelsFromArgs(float white, float blackR,
                                              float blackGr, float blackGb,
                                              float blackB, float clipR,
                                              float clipG, float clipB) {
    rawedit::RawLevelsOverride lv;
    lv.white = white;
    lv.black[0] = blackR;
    lv.black[1] = blackGr;
    lv.black[2] = blackGb;
    lv.black[3] = blackB;
    lv.threshold[0] = clipR;
    lv.threshold[1] = clipG;
    lv.threshold[2] = clipB;
    return lv;
}

// linearToRec709 output is unclamped; clamp then quantize to 0..255.
inline uint8_t toByte(float rec709) {
    float v = rec709;
    if (v < 0.0f) v = 0.0f;
    if (v > 1.0f) v = 1.0f;
    // Round-to-nearest with ties resolved up, matching the DNG path's
    // integer quantization style.
    return static_cast<uint8_t>(v * 255.0f + 0.5f);
}

// An unrecognised MotionCam orientation code is never a silent "no rotation": say so (owner decision 2026-11-27).
static void logOrientationWarning(const rawedit::Source& src) {
    const std::string warn = src.orientationWarning();
    if (!warn.empty()) {
        __android_log_print(ANDROID_LOG_WARN, "ritim-orient", "%s", warn.c_str());
    }
}

// ---- color model v2 F1-6: the CPU legs' shared pieces ----------------------
// (Outside the extern "C" block: these are C++ statics. The chain-wire
// decode, the applyNodes/applyOpenDrt consume the four CPU doors ride
// below; the preview session nodes doors reuse the decode.)

// The shared chain-wire decode: reads the FloatArray ONCE into the
// rawedit::GradeNode values. Returns false with the honest message in
// [error] (setError at the caller); never misreads.
static bool readNodeChainWire(JNIEnv* env, jfloatArray wire,
                              gles::NodeChainDecoded* out, std::string* error) {
    const jsize len = wire == nullptr ? 0 : env->GetArrayLength(wire);
    if (len <= 0 || len > 8 * 1024) {
        *error = "node chain wire: empty or oversize (recovery: re-encode the chain with NodeChainWire.encode)";
        return false;
    }
    std::vector<float> buf(static_cast<size_t>(len));
    env->GetFloatArrayRegion(wire, 0, len, buf.data());
    if (!gles::decodeNodeChainWire(buf.data(), len, out)) {
        *error = out->error;
        return false;
    }
    return true;
}

// The CPU legs' shared v2 consume (F1-6): rawedit::applyNodes (the CPU
// reference, NodesOutput selected by the wire's mode) and, for the
// OpenDRT output, rawedit::applyOpenDrt. PLACEMENT: the caller runs this
// AFTER the warp (plan §3.2 stage 6 — the NODES pass sits between the
// warp and the TAIL on the GPU; the CPU reference composes the same
// order against the warp the bridge already applied). K2: [chain] ==
// nullptr is the LEGACY fast path — nothing here runs, the frame is
// bit-identical to the pre-F1-6 develop.
//
// [drt] receives the display-code verdict: true when the wire declares
// the OpenDRT output — the caller then SKIPS the bridge's Rec.709 OETF +
// clamp (the plan §3.4 note: the DRT output is display-coded already),
// quantizing the code values directly.
static bool applyV2ChainCpu(const gles::NodeChainDecoded* chain, rawedit::ImageF& img,
                            bool* drt) {
    *drt = false;
    if (chain == nullptr || (chain->nodeCount == 0 && chain->outputMode == 0)) {
        return true;  // legacy: no work, bit-identical
    }
    const rawedit::NodesOutput out = chain->outputMode == 1
        ? rawedit::NodesOutput::DwgLinear
        : rawedit::NodesOutput::Rec709Linear;
    if (!rawedit::applyNodes(img,
                             chain->nodes.empty() ? nullptr : chain->nodes.data(),
                             static_cast<size_t>(chain->nodeCount), out)) {
        return false;  // the N1 caps (the wire re-checks; the honest refusal)
    }
    if (chain->outputMode == 1) {
        rawedit::OpenDrtSpec spec;
        spec.look = chain->drtLook;
        spec.tonescale = chain->drtTonescale;
        spec.cwp = chain->drtCwp;
        spec.cwpLimit = chain->drtCwpLimit;
        spec.grey = chain->drtGrey;
        spec.display = chain->drtDisplay == 2 ? rawedit::OpenDrtDisplay::Hlg1000
            : chain->drtDisplay == 3 ? rawedit::OpenDrtDisplay::Pq1000
            : chain->drtDisplay == 1 ? rawedit::OpenDrtDisplay::SdrRec1886
            : rawedit::OpenDrtDisplay::SdrSrgb22;
        // The baked route: the SAME table the GPU's DRT TAIL samples (cached per spec).
        rawedit::applyOpenDrtBaked(img, *rawedit::bakedOpenDrtLut(spec));
        *drt = true;
    }
    return true;
}

// One CPU door's [chainWire] decode: null (the legacy default) stays a
// null chain; a decode failure returns false with the error set.
static bool v2ChainFor(JNIEnv* env, jfloatArray wire,
                       std::unique_ptr<gles::NodeChainDecoded>* out) {
    if (wire == nullptr) {
        out->reset();
        return true;
    }
    out->reset(new gles::NodeChainDecoded());
    std::string err;
    if (!readNodeChainWire(env, wire, out->get(), &err)) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop, err);
        return false;
    }
    return true;
}

// Develop a decoded CFA into the preview's ARGB_8888 jint array
// ([width, height, pixels...], rotated upright per FrameInfo.orientationDeg).
// Shared by the plain preview render and the cached interactive render so the
// two paths stay pixel-identical. lut is the already-resolved stage-22 table
// (nullptr = no LUT). stab is the resolved gyro stabilization input (gyro ==
// nullptr = no warp — the default-constructed StabInput); the warp runs on
// the developed STORED-ORIENTATION thumbnail, BEFORE the upright rotation
// below (binding placement decision: the homography is computed in the
// stored frame). Returns nullptr (error state set) on a
// develop failure; a NewIntArray failure propagates as nullptr with a
// pending JNI exception, which the Kotlin wrapper already maps to a render
// failure.
// F1-6: [chain] is the decoded v2 node chain — null = the LEGACY fast
// path, bit-identical (the K2 lock); a NODES/DRT chain runs
// applyV2ChainCpu after the warp and, for the OpenDRT output, the ARGB
// tail quantizes the display code values (the bridge OETF SKIPPED,
// plan §3.4).
// DEBUG (setprop debug.ritim.hldump 1, debug builds only): the Highlights CPU-vs-GPU check. Logs the tier each
// preview door actually develops at (tag "ritim-hl") and, one shot per arming, writes the CPU preview's developed
// linear frame to <cache>/hldump/cpu.f32 (+ cpu.txt: w h stride). The GPU side dumps POST in/out from
// GpuDevelopPipeline (same property). Compiled out of release builds.
bool hlDumpPropOn() {
#ifdef NDEBUG
    return false;
#else
    char v[PROP_VALUE_MAX] = {0};
    return __system_property_get("debug.ritim.hldump", v) > 0 && v[0] == '1';
#endif
}
void hlDebugCpuPreview(const rawedit::ImageF& img, const rawedit::Grade& grade, int strideEvery, int maxDim,
                       const rawedit::FrameInfo& info) {
#ifdef NDEBUG
    (void)img; (void)grade; (void)strideEvery; (void)maxDim; (void)info;
#else
    static bool armed = true;
    if (!hlDumpPropOn()) { armed = true; return; }
    const rawedit::HighlightsGeometry geo = rawedit::highlightsGeometry(img.w, img.h);
    __android_log_print(ANDROID_LOG_INFO, "ritim-hl",
                        "cpu-preview %ux%u (src %ux%u stride %d maxDim %d) block %d grid %ux%u highlights %.1f recovery %d",
                        img.w, img.h, info.width, info.height, strideEvery, maxDim, geo.block, geo.lw, geo.lh,
                        static_cast<double>(grade.highlights), grade.highlightRecovery ? 1 : 0);
    if (!armed || grade.highlights == 0.0f) return;
    armed = false;
    char dir[PROP_VALUE_MAX] = {0};
    std::string base = "/data/data/com.kadirjohn.ritimcraw.debug/cache";
    if (__system_property_get("debug.ritim.hldump.dir", dir) > 0) base = dir;
    const std::string out = base + "/hldump";
    ::mkdir(out.c_str(), 0770);
    if (FILE* f = std::fopen((out + "/cpu.f32").c_str(), "wb")) {
        std::fwrite(img.rgb.data(), sizeof(float), img.rgb.size(), f);
        std::fclose(f);
    }
    if (FILE* f = std::fopen((out + "/cpu.txt").c_str(), "w")) {
        std::fprintf(f, "w %u\nh %u\nstride %d\nmaxDim %d\nsrcW %u\nsrcH %u\n", img.w, img.h, strideEvery, maxDim,
                     info.width, info.height);
        std::fclose(f);
    }
#endif
}

jintArray developToArgb(JNIEnv* env,
                        const std::vector<uint16_t>& cfa,
                        const rawedit::FrameInfo& info,
                        const rawedit::RawMeta& meta,
                        const rawedit::Grade& grade,
                        const gles::NodeChainDecoded* chain,
                        const rawedit::Lut* lut,
                        const rawedit::CompiledLutBinding* binding,
                        const StabInput& stab,
                        int maxDim,
                        const rawedit::RawLevelsOverride& rawLevels) {
    const int strideEvery = strideFor(info, maxDim);
    rawedit::ImageF img = rawedit::developThumbnail(
        cfa.data(), info, meta, grade, strideEvery, lut, binding, rawLevels);
    if (img.w == 0 || img.h == 0 || img.rgb.empty()) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 "develop: unsupported — the frame is too small to develop "
                 "(recovery: re-import the clip)");
        return nullptr;
    }
    hlDebugCpuPreview(img, grade, strideEvery, maxDim, info);

    // Gyro warp on the stored-orientation thumbnail (no-op without a
    // resolved log; identity/Unsynced frames cost nothing). maxDim rides
    // along only for the debug log's settle-tier gate (audit fix
    // 2026-11-12): the warp itself applies at every tier.
    applyStabilization(stab, img, maxDim);

    // F1-6: the v2 chain after the warp (plan §3.2 stage 6); null = the
    // legacy fast path, nothing runs (K2). The DRT flag gates the OETF
    // below (the plan §3.4 bridge skip).
    bool drtOutput = false;
    if (!applyV2ChainCpu(chain, img, &drtOutput)) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 "develop: the v2 node chain exceeds the N1 limits "
                 "(recovery: cap the chain at 8 nodes)");
        return nullptr;
    }

    const jsize w = static_cast<jsize>(img.w);
    const jsize h = static_cast<jsize>(img.h);
    const int orient = ((info.orientationDeg % 360) + 360) % 360;
    jsize outW = w;
    jsize outH = h;
    if (orient == 90 || orient == 270) {
        outW = h;
        outH = w;
    }
    const jsize n = outW * outH;
    // [width, height, then n ARGB pixels].
    std::vector<jint> out(static_cast<size_t>(n) + 2);
    out[0] = outW;
    out[1] = outH;
    jint* px = out.data() + 2;
    for (jsize y = 0; y < outH; ++y) {
        for (jsize x = 0; x < outW; ++x) {
            // Source pixel under destination (x, y) after the rotation.
            jsize si;
            switch (orient) {
                case 90:  si = static_cast<jsize>(h - 1 - x) * w + y; break;
                case 180: si = static_cast<jsize>(h - 1 - y) * w + (w - 1 - x); break;
                case 270: si = x * w + (w - 1 - y); break;
                default:  si = y * w + x; break;
            }
            const float r = drtOutput ? img.rgb[static_cast<size_t>(si) * 3 + 0]
                : rawedit::linearToRec709(img.rgb[static_cast<size_t>(si) * 3 + 0]);
            const float g = drtOutput ? img.rgb[static_cast<size_t>(si) * 3 + 1]
                : rawedit::linearToRec709(img.rgb[static_cast<size_t>(si) * 3 + 1]);
            const float b = drtOutput ? img.rgb[static_cast<size_t>(si) * 3 + 2]
                : rawedit::linearToRec709(img.rgb[static_cast<size_t>(si) * 3 + 2]);
            px[static_cast<size_t>(y) * outW + x] =
                0xFF000000 |
                (static_cast<jint>(toByte(r)) << 16) |
                (static_cast<jint>(toByte(g)) << 8) |
                static_cast<jint>(toByte(b));
        }
    }
    jintArray arr = env->NewIntArray(n + 2);
    if (arr == nullptr) return nullptr;
    env->SetIntArrayRegion(arr, 0, n + 2, out.data());
    return arr;
}

// Temporal NR window assembly (spec DN-05..DN-09) ------------------------------
//
// Everything the JNI entry points need from Temporal.h, gathered behind one
// helper so the preview, cached-preview and export paths run the SAME logic:
//   - an LRU ring of pristine decoded CFAs (kTemporalRingCapacity entries,
//     newest first) so sequential playback/scrub amortizes to ~1 decode per
//     frame (DN-09);
//   - PTS-window eligibility via temporalNeighborEligible against the LOCAL
//     frame duration (median of the center frame's immediate neighbors'
//     PTS deltas; falls back to 1/fps-style spacing from pts[0] when the
//     clip has fewer than three frames);
//   - dimension + CFA-pattern agreement with the center frame (a neighbor
//     from a format change inside the clip is rejected, never blended);
//   - per-frame noise profiles via Source::noiseProfile (the temporal stage
//     itself falls back to its documented fallback sigma when invalid);
//   - a (frameIndex, strength)-keyed merge cache: the merge is a pure
//     function of the pristine window + strength, so a grade-only re-render
//     (any non-temporal slider moved) reuses the previous merge output
//     instead of re-running motion estimation.
//
// Returns the CFA to develop: the merged frame when temporal NR produced
// one, or the PRISTINE center otherwise. NEVER mutates the ring (the ring
// is inputs-only). A nullptr source ring entry (decode failure) is treated
// as "no such neighbor" — the merge then proceeds with the other side, the
// conservative behavior.

// Returns frame i's pristine CFA from the ring, decoding it once on a miss.
// The buffer is shared-const (CfaBuffer), so the returned pointer stays valid
// no matter what later loads do to the ring (eviction frees the RingFrame,
// not a buffer someone else still holds). MRU order is maintained by moving
// a hit to the back. Returns nullptr on a decode failure (error already set).
CfaBuffer loadRingFrame(rawedit::Source& s, Entry& e, int frameIndex) {
    for (size_t i = 0; i < e.ring.size(); ++i) {
        if (e.ring[i].index != frameIndex) continue;
        // Move the hit to the back (MRU) — cheap: shared_ptr swap.
        if (i + 1 != e.ring.size()) {
            RingFrame hit = std::move(e.ring[i]);
            e.ring.erase(e.ring.begin() + static_cast<long>(i));
            e.ring.push_back(std::move(hit));
        }
        return e.ring.back().cfa;
    }
    auto frame = s.readFrame(static_cast<size_t>(frameIndex));
    if (!frame.isOk()) {
        setError(static_cast<int>(frame.code), kStageFrameRead,
                 std::string("frame read: ") + rawedit::errorName(frame.code) +
                     " — " + frame.detail);
        return nullptr;
    }
    RingFrame nf;
    nf.index = frameIndex;
    nf.cfa = CfaBuffer(new std::vector<uint16_t>(std::move(*frame.value)));
    e.ring.push_back(std::move(nf));
    while (e.ring.size() > kTemporalRingCapacity) e.ring.erase(e.ring.begin());
    return e.ring.back().cfa;
}

// Ensures the ALREADY-DECODED center buffer is in the ring WITHOUT a decode:
// a hit just refreshes MRU order; a miss pushes the shared buffer (no copy).
// Used by temporalMergedCfa so a cache-hit center (the interactive cache
// survived, but the ring was cleared by an off->on toggle or evicted during
// a scrub) rejoins its neighbors at zero decode cost.
CfaBuffer ensureRingFrame(Entry& e, int frameIndex, CfaBuffer cfa) {
    for (size_t i = 0; i < e.ring.size(); ++i) {
        if (e.ring[i].index != frameIndex) continue;
        if (i + 1 != e.ring.size()) {
            RingFrame hit = std::move(e.ring[i]);
            e.ring.erase(e.ring.begin() + static_cast<long>(i));
            e.ring.push_back(std::move(hit));
        }
        return e.ring.back().cfa;
    }
    RingFrame nf;
    nf.index = frameIndex;
    nf.cfa = std::move(cfa);
    e.ring.push_back(std::move(nf));
    while (e.ring.size() > kTemporalRingCapacity) e.ring.erase(e.ring.begin());
    return e.ring.back().cfa;
}

// True when neighbor info can be blended with center info: same CFA
// geometry (dimensions + pattern). Orientation change inside one clip would
// also land here; FrameInfo has no per-frame orientation change in this
// container, so geometry is the full check.
bool temporalNeighborCompatible(const rawedit::FrameInfo& center,
                                const rawedit::FrameInfo& neighbor) {
    return center.width == neighbor.width && center.height == neighbor.height &&
           center.cfa == neighbor.cfa;
}

// Local median frame duration around the center frame (microseconds):
// median of {pts[i] - pts[i-1], pts[i+1] - pts[i]} — the local spacing, not
// a whole-clip average, so a VFR clip with a slow intro still uses the
// spacing around THIS frame. 0 when unknown (fewer than two frames); the
// caller then skips the distance decay (dPts fields stay 0 = no decay).
int64_t localFrameDurationUs(rawedit::Source& s, int frameIndex) {
    const size_t n = s.frameCount();
    if (n < 2) return 0;
    const int i = frameIndex;
    int64_t deltas[2] = {0, 0};
    int k = 0;
    if (i - 1 >= 0) deltas[k++] = s.frameInfo(static_cast<size_t>(i)).ptsUs -
                                  s.frameInfo(static_cast<size_t>(i - 1)).ptsUs;
    if (i + 1 < static_cast<int>(n))
        deltas[k++] = s.frameInfo(static_cast<size_t>(i + 1)).ptsUs -
                      s.frameInfo(static_cast<size_t>(i)).ptsUs;
    if (k == 2) return (deltas[0] + deltas[1]) / 2; // median of 2 = mean
    return deltas[0];
}

// The assembled window. Prev/next are shared-const buffers: eviction frees
// the RingFrame, never a buffer this window still holds. Null when that
// side is missing or ineligible. Noise profiles travel by value (8 floats
// each); the temporal stage ignores them when .valid is false (fallback
// sigma).
struct TemporalWindow {
    CfaBuffer prev;
    CfaBuffer next;
    rawedit::NoiseProfile prevNoise{};
    rawedit::NoiseProfile nextNoise{};
    rawedit::NoiseProfile centerNoise{};
    int64_t prevDPtsUs = 0;
    int64_t nextDPtsUs = 0;
    int64_t frameDurationUs = 0;
};

// Loads the eligible temporal neighbors of frameIndex into the ring and
// assembles the window. Returns false ONLY on a hard decode failure of a
// neighbor (error set); missing/ineligible neighbors just leave their side
// null. The center CFA itself is NOT loaded here — the caller routes it
// through loadRingFrame too (the ring is the complete temporal window
// store; sequential playback then decodes only the new frontier frame,
// because frame i+1's prefetch is frame i's neighbor).
bool assembleTemporalWindow(rawedit::Source& s, Entry& e, int frameIndex,
                            const rawedit::FrameInfo& centerInfo,
                            TemporalWindow& w) {
    const int n = static_cast<int>(s.frameCount());
    w.frameDurationUs = localFrameDurationUs(s, frameIndex);
    w.centerNoise = s.noiseProfile(static_cast<size_t>(frameIndex));
    for (int side = 0; side < 2; ++side) {
        const int ni = side == 0 ? frameIndex - 1 : frameIndex + 1;
        if (ni < 0 || ni >= n) continue;
        const rawedit::FrameInfo niInfo = s.frameInfo(static_cast<size_t>(ni));
        const int64_t dPts = niInfo.ptsUs - centerInfo.ptsUs;
        if (!rawedit::temporalNeighborEligible(dPts, w.frameDurationUs)) continue;
        if (!temporalNeighborCompatible(centerInfo, niInfo)) continue;
        const CfaBuffer cfa = loadRingFrame(s, e, ni);
        if (cfa == nullptr) return false; // decode failed: hard error
        if (side == 0) {
            w.prev = cfa;
            w.prevNoise = s.noiseProfile(static_cast<size_t>(ni));
            w.prevDPtsUs = dPts;
        } else {
            w.next = cfa;
            w.nextNoise = s.noiseProfile(static_cast<size_t>(ni));
            w.nextDPtsUs = dPts;
        }
    }
    return true;
}

// Trend-gate cache accessors (source-comparison item #8): the bridge owns
// the per-pair MAFD memory so the merge stays stateless. Pair (a, a+1) is
// keyed by END index a+1; a miss (scrub start, first pair, cleared cache)
// returns negative = "unknown", which leaves only the absolute MAFD gate
// active — the designed conservative degradation.
float cachedPairMafd(const Entry& e, int pairEndIndex) {
    const auto it = e.mafdByPairEnd.find(pairEndIndex);
    return it == e.mafdByPairEnd.end() ? -1.0f : it->second;
}

// Records this render's pair scores and prunes the map to pairs adjacent
// to the rendered frame (the trend gate never reads beyond frameIndex-1 ..
// frameIndex+1, so keys outside [frameIndex - 2, frameIndex + 2] are dead).
// rep.*.present is exactly "a buffer was passed"; the merge computes the
// score (and reports it) even when a gate then rejects the pair.
void storePairMafds(Entry& e, int frameIndex, const rawedit::TemporalReport& rep) {
    if (rep.prev.present)
        e.mafdByPairEnd[frameIndex] = rep.prev.mafd;      // pair (i-1, i)
    if (rep.next.present)
        e.mafdByPairEnd[frameIndex + 1] = rep.next.mafd;  // pair (i, i+1)
    e.mafdByPairEnd.erase(e.mafdByPairEnd.begin(),
                          e.mafdByPairEnd.lower_bound(frameIndex - 2));
    e.mafdByPairEnd.erase(e.mafdByPairEnd.upper_bound(frameIndex + 2),
                          e.mafdByPairEnd.end());
}

// Produces the CFA for developCpu with temporal NR applied when enabled:
//   strength <= 0 or temporalNr off  -> the pristine center, untouched, and
//   the temporal caches are emptied (an off->on toggle starts clean);
//   cache hit (frame + strength)     -> the previous merge output;
//   otherwise                        -> temporalMergeCfa over the window,
//   output cached in mergedCfa.
// centerCfa is the ALREADY-DECODED center (the interactive cache or a fresh
// readFrame — the caller routes it through loadRingFrame too, so the ring
// holds every frame of the window). On a neighbor decode failure returns
// nullptr (error already set) so the caller fails the render; the
// conservative alternative (merge with the other side only) would hide a
// broken clip behind a slow render.
CfaBuffer temporalMergedCfa(
        rawedit::Source& s, Entry& e, int frameIndex,
        CfaBuffer centerCfa,
        const rawedit::FrameInfo& centerInfo,
        bool temporalNr, float strength) {
    if (!temporalNr || strength <= 0.0f) {
        // Zero-cost when off: no neighbor decodes, no merge. Drop any
        // temporal caches — including this render's center ring entry, so
        // a clip with temporal NR off never holds temporal memory between
        // renders (the interactive cachedCfa is untouched).
        e.mergedFrameIndex = -1;
        e.mergedStrength = -1.0f;
        e.mergedCfa = nullptr;
        e.ring.clear();
        e.ring.shrink_to_fit();
        e.mafdByPairEnd.clear();
        return centerCfa;
    }
    if (e.mergedFrameIndex == frameIndex && e.mergedStrength == strength &&
        e.mergedCfa != nullptr) {
        return e.mergedCfa; // grade-only re-render: same merge, reuse
    }
    // The center joins the ring FIRST (no decode: the buffer is shared), so
    // the window assembly below and any same-frame retry read it from there.
    centerCfa = ensureRingFrame(e, frameIndex, std::move(centerCfa));
    TemporalWindow w;
    const std::chrono::steady_clock::time_point tSplit0 = std::chrono::steady_clock::now();
    if (!assembleTemporalWindow(s, e, frameIndex, centerInfo, w)) {
        return nullptr;
    }
    const std::chrono::steady_clock::time_point tSplit1 = std::chrono::steady_clock::now();
    if (w.prev == nullptr && w.next == nullptr) {
        // No eligible neighbor: both-rejected/edge frame. Output is the
        // center bit for bit (the shared pristine buffer itself — no copy);
        // cached so a grade-only re-render reuses it.
        e.mergedFrameIndex = frameIndex;
        e.mergedStrength = strength;
        e.mergedCfa = centerCfa;
        return e.mergedCfa;
    }
    rawedit::TemporalSettings ts;
    ts.strength = strength;
    ts.centerNoise = &w.centerNoise;
    ts.prevNoise = &w.prevNoise;
    ts.nextNoise = &w.nextNoise;
    ts.prevDPtsUs = w.prevDPtsUs;
    ts.nextDPtsUs = w.nextDPtsUs;
    ts.frameDurationUs = w.frameDurationUs;
    // Trend gate (item #8): the PREVIOUS pair-in-time's score for each
    // side. Prev side's pair is (i-2, i-1) -> key i-1; next side's pair is
    // (i-1, i) -> key i. A miss passes negative (absolute gate only).
    ts.prevPairMafd = cachedPairMafd(e, frameIndex - 1);
    ts.nextPairMafd = cachedPairMafd(e, frameIndex);
    auto merged = std::make_shared<std::vector<uint16_t>>(centerCfa->size(), 0);
    rawedit::TemporalReport rep;
    rawedit::temporalMergeCfa(centerCfa->data(), centerInfo,
                              w.prev ? w.prev->data() : nullptr,
                              w.next ? w.next->data() : nullptr,
                              s.rawMeta(), ts, merged->data(), &rep);
    if (gStabDebugLog.load(std::memory_order_relaxed)) {
        // Debug-only split of the temporal stage (export CPU bottleneck, 2026-11-25): assembling the
        // window (neighbor decode through the ring + the noise profiles) vs the merge itself.
        static std::atomic<long long> sumAssemble{0}, sumMerge{0}, sumProxy{0}, sumMatch{0}, sumMergeLoop{0};
        static std::atomic<int> n{0};
        const std::chrono::steady_clock::time_point tSplit2 = std::chrono::steady_clock::now();
        sumAssemble += static_cast<long long>(elapsedUs(tSplit0, tSplit1));
        sumMerge += static_cast<long long>(elapsedUs(tSplit1, tSplit2));
        // temporalMergeCfa's own phase clocks (core/Temporal.h TemporalReport), ms -> us.
        sumProxy += static_cast<long long>(rep.proxyMs * 1000.0);
        sumMatch += static_cast<long long>(rep.matchMs * 1000.0);
        sumMergeLoop += static_cast<long long>(rep.mergeMs * 1000.0);
        const int k = ++n;
        if (k % 100 == 0) {
            __android_log_print(
                ANDROID_LOG_INFO, "ritim-export",
                "export temporal split over %d frames: assemble-window=%.1fms (neighbor decode + noise profiles) "
                "merge=%.1fms (temporalMergeCfa) = proxies %.1fms + block matching/gates %.1fms + full-res merge loop %.1fms",
                k, sumAssemble.load() / 1000.0 / k, sumMerge.load() / 1000.0 / k,
                sumProxy.load() / 1000.0 / k, sumMatch.load() / 1000.0 / k, sumMergeLoop.load() / 1000.0 / k);
        }
    }
    storePairMafds(e, frameIndex, rep);
    e.mergedFrameIndex = frameIndex;
    e.mergedStrength = strength;
    e.mergedCfa = CfaBuffer(std::move(merged));
    return e.mergedCfa;
}

// GPU develop session registry (M3 commit a) ---------------------------------
//
// The production seam's whole native side. The Kotlin dispatcher (commit b)
// opens ONE session per export job when the grade is fragment-covered and
// renderBackend=GPU_EXPERIMENTAL, renders every frame through it, then
// closes it. The registry mirrors the clip handle registry's shape: a fixed
// slot array + a mutex for slot bookkeeping ONLY. The session pointer itself
// is confined to the export engine thread (the same thread that calls
// nativeDevelopSessionOpen / RenderFrame / Close — Source's own threading
// rule: one Source belongs to one thread, and the session is opened and
// served from that same thread), so the slot read after open is unguarded
// exactly like sourceFor's returned pointer.
//
// A session is NOT tied to a clip handle on purpose: the session owns only
// GL state (programs/textures/FBOs keyed by resolution + the shading map);
// the clip's bytes flow through it per frame. One session could serve two
// clips back-to-back; the registry keeps slots anyway so a leaked session
// (an export job that never closed) is visible in the slot array, not
// silent. Slots are never reused while occupied — the fixed size bounds the
// leak to kMaxDevelopSessions.
constexpr int kMaxDevelopSessions = 4;
std::unique_ptr<gles::DevelopSession> gDevelopSessions[kMaxDevelopSessions];

// GPU preview session registry (M4 commit a) ----------------------------------
//
// Same registry shape as the develop sessions above (fixed slot array +
// mutex for slot bookkeeping ONLY), for the preview counterpart of the
// M3 seam: the editor opens ONE session per clip preview while
// renderBackend=GPU_EXPERIMENTAL (the Kotlin gate, commit c, decides),
// attaches the SurfaceView's window to it, renders the preview-tier
// frames through it, and closes it on teardown. The session pointer is
// confined to the engine thread that opened it — the same
// one-thread-serves-the-session rule the clip registry rides (the GL
// work marshals onto the session's own GL thread inside renderFrame;
// setSurface likewise). A session is NOT tied to a clip handle on
// purpose (the session owns only GL state; the clip's bytes flow
// through it per frame). Slots are never reused while occupied — the
// fixed size bounds the leak surface to kMaxPreviewSessions.
constexpr int kMaxPreviewSessions = 4;
std::unique_ptr<gles::PreviewSession> gPreviewSessions[kMaxPreviewSessions];

// DNG sequence frame provider (feature-expansion WP 7.3) ---------------------
//
// rawedit::FrameFileProvider over the Kotlin DngSequenceFdProvider: openFrame(i)
// calls back into Kotlin (ContentResolver.openFileDescriptor(uri, "r").detachFd()),
// which hands over ownership of a fresh fd (the Source closes it), or -1 when
// the document is gone. Frame numbers are copied at open. The callback may run
// on any thread (the engine thread today, the WP 7.4 prefetch IO threads
// later): it attaches when needed. The provider object is held by a global ref
// released in the destructor (thread-attached, the DrtListenerRef rule).
class JniFrameFileProvider final : public rawedit::FrameFileProvider {
public:
    JniFrameFileProvider(JavaVM* vm, jobject provider, jmethodID openFrame,
                         std::vector<int64_t> frameNumbers)
        : vm_(vm), provider_(provider), openFrame_(openFrame),
          frameNumbers_(std::move(frameNumbers)) {}

    ~JniFrameFileProvider() override {
        withEnv([this](JNIEnv* env) { env->DeleteGlobalRef(provider_); });
    }

    size_t count() const override { return frameNumbers_.size(); }

    int openFrame(size_t i) override {
        if (i >= frameNumbers_.size()) return -1;
        int fd = -1;
        withEnv([&](JNIEnv* env) {
            fd = env->CallIntMethod(provider_, openFrame_, static_cast<jint>(i));
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                fd = -1;
            }
        });
        return fd < 0 ? -1 : fd;
    }

    int64_t frameNumber(size_t i) const override {
        return i < frameNumbers_.size() ? frameNumbers_[i] : -1;
    }

private:
    template <typename F>
    void withEnv(F&& f) const {
        JNIEnv* env = nullptr;
        bool attached = false;
        if (vm_->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
            if (vm_->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
            attached = true;
        }
        f(env);
        if (attached) vm_->DetachCurrentThread();
    }

    JavaVM* vm_;
    jobject provider_;
    jmethodID openFrame_;
    std::vector<int64_t> frameNumbers_;
};

// WP 7.3 / 7.6: a DNG sequence Source over a Kotlin DngSequenceFdProvider.
// Shared by nativeOpenDngSequence and the index-fd route (openClipFd).
rawedit::Result<std::unique_ptr<rawedit::Source>> openDngFromProvider(
        JNIEnv* env, jobject provider, jlongArray frameNumbers, jdouble fps,
        jint gapPolicy, jintArray slotToFile, jlong prefetchBudget) {
    using R = rawedit::Result<std::unique_ptr<rawedit::Source>>;
    if (provider == nullptr || frameNumbers == nullptr) {
        return R::fail(rawedit::ErrorCode::BadHeader, "no frames (recovery: re-index the folder)");
    }
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK) return R::fail(rawedit::ErrorCode::IoError, "no JavaVM");
    jclass cls = env->GetObjectClass(provider);
    jmethodID openFrame = env->GetMethodID(cls, "openFrame", "(I)I");
    env->DeleteLocalRef(cls);
    if (openFrame == nullptr) {
        env->ExceptionClear();
        return R::fail(rawedit::ErrorCode::Unsupported, "provider has no openFrame(int)");
    }
    const jsize n = env->GetArrayLength(frameNumbers);
    std::vector<int64_t> numbers(static_cast<size_t>(n));
    if (n > 0) {
        env->GetLongArrayRegion(frameNumbers, 0, n, reinterpret_cast<jlong*>(numbers.data()));
    }
    rawedit::DngSequenceSpec spec;
    spec.fps = fps;
    spec.gaps = gapPolicy == 1 ? rawedit::GapPolicy::Black : rawedit::GapPolicy::Hold;
    spec.prefetchBudgetBytes = prefetchBudget > 0 ? static_cast<size_t>(prefetchBudget) : 0;
    if (slotToFile != nullptr) {
        const jsize m = env->GetArrayLength(slotToFile);
        spec.slotToFile.resize(static_cast<size_t>(m));
        if (m > 0) {
            env->GetIntArrayRegion(slotToFile, 0, m, reinterpret_cast<jint*>(spec.slotToFile.data()));
        }
    }
    jobject global = env->NewGlobalRef(provider);
    auto jniProvider = std::make_unique<JniFrameFileProvider>(vm, global, openFrame, std::move(numbers));
    return rawedit::Source::openDngSequence(std::move(jniProvider), spec);
}

// WP 7.6: the DNG sequence clip fd. A DNG_SEQUENCE source's uri is its
// index file (file://.../sources/<id>/dngseq.idx), so every existing
// fd-based open (preview, sessions, export, CinemaDNG, proxy, metadata)
// hands this bridge the INDEX fd. openClipFd recognises the index magic
// with one pread (the fd offset is untouched; an MCRAW fd fails the magic
// and takes Source::open exactly as before) and asks the installed Kotlin
// DngClipOpener for the frame provider + spec.
struct DngOpenerRef {
    JavaVM* vm = nullptr;
    jobject opener = nullptr;
    jmethodID method = nullptr;
    jfieldID provider = nullptr, frameNumbers = nullptr, fps = nullptr, gapPolicy = nullptr,
             slotToFile = nullptr, prefetchBudget = nullptr;
};
DngOpenerRef gDngOpener;
std::mutex gDngOpenerMutex;

bool isDngIndexFd(int fd) {
    char magic[4] = {};
    const ssize_t n = ::pread(fd, magic, sizeof magic, 0);
    return n == 4 && std::memcmp(magic, "RCDQ", 4) == 0;
}

rawedit::Result<std::unique_ptr<rawedit::Source>> openDngIndexFd(int fd, const DngOpenerRef& ref) {
    using R = rawedit::Result<std::unique_ptr<rawedit::Source>>;
    JNIEnv* env = nullptr;
    bool attached = false;
    if (ref.vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (ref.vm->AttachCurrentThread(&env, nullptr) != JNI_OK) {
            return R::fail(rawedit::ErrorCode::IoError, "DNG sequence: no JNI thread");
        }
        attached = true;
    }
    R result = R::fail(rawedit::ErrorCode::BadHeader,
                       "DNG sequence index unreadable (recovery: re-import the folder)");
    jobject req = env->CallObjectMethod(ref.opener, ref.method, static_cast<jint>(fd));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        req = nullptr;
    }
    if (req != nullptr) {
        jobject provider = env->GetObjectField(req, ref.provider);
        auto numbers = static_cast<jlongArray>(env->GetObjectField(req, ref.frameNumbers));
        auto slots = static_cast<jintArray>(env->GetObjectField(req, ref.slotToFile));
        result = openDngFromProvider(env, provider, numbers, env->GetDoubleField(req, ref.fps),
                                     env->GetIntField(req, ref.gapPolicy), slots,
                                     env->GetLongField(req, ref.prefetchBudget));
        if (provider) env->DeleteLocalRef(provider);
        if (numbers) env->DeleteLocalRef(numbers);
        if (slots) env->DeleteLocalRef(slots);
        env->DeleteLocalRef(req);
    }
    if (attached) ref.vm->DetachCurrentThread();
    return result;
}

// Every fd-based clip open in this bridge: a DNG sequence index fd opens the
// sequence, anything else is Source::open (MCRAW) unchanged.
rawedit::Result<std::unique_ptr<rawedit::Source>> openClipFd(int fd) {
    DngOpenerRef ref;
    {
        std::lock_guard<std::mutex> lock(gDngOpenerMutex);
        ref = gDngOpener;
    }
    if (ref.opener != nullptr && isDngIndexFd(fd)) return openDngIndexFd(fd, ref);
    return rawedit::Source::open(fd);
}

} // namespace

extern "C" {

// rawedit::Source* lifecycle -------------------------------------------------

JNIEXPORT jlong JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeOpenSource(JNIEnv*, jclass, jint fd) {
    auto result = openClipFd(static_cast<int>(fd));
    if (!result.isOk()) {
        setError(std::string("openSource: ") + rawedit::errorName(result.code) +
                 " — " + result.detail);
        return 0;
    }
    return insertSource(std::move(*result.value));
}

// WP 7.3: opens a DNG / CinemaDNG sequence as a Source. `provider` is the
// Kotlin DngSequenceFdProvider (int openFrame(int)); frameNumbers[i] is file
// i's slot number; slotToFile maps timeline slots onto files (-1 = missing,
// empty = 1:1); gapPolicy 0 = Hold, 1 = Black; prefetchBudget = the WP 7.4
// read-ahead ring budget in bytes (0 = off). Returns the clip handle, 0 on
// failure (detail in nativeLastError).
JNIEXPORT jlong JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeOpenDngSequence(
        JNIEnv* env, jclass, jobject provider, jlongArray frameNumbers, jdouble fps,
        jint gapPolicy, jintArray slotToFile, jlong prefetchBudget) {
    auto result = openDngFromProvider(env, provider, frameNumbers, fps, gapPolicy, slotToFile,
                                      prefetchBudget);
    if (!result.isOk()) {
        setError(std::string("openDngSequence: ") + rawedit::errorName(result.code) +
                 " — " + result.detail);
        return 0;
    }
    return insertSource(std::move(*result.value));
}

// WP 7.6: installs the Kotlin DngClipOpener (requestForIndexFd(int) ->
// DngOpenRequest). From then on every fd-based clip open in this bridge
// (openClipFd) recognises a DNG sequence index fd and opens the sequence.
JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeInstallDngOpener(
        JNIEnv* env, jclass, jobject opener, jclass req) {
    if (opener == nullptr || req == nullptr) return;
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK) return;
    jclass cls = env->GetObjectClass(opener);
    jmethodID m = env->GetMethodID(cls, "requestForIndexFd",
                                   "(I)Lcom/ritim/ritimcraw/engine/DngOpenRequest;");
    env->DeleteLocalRef(cls);
    if (m == nullptr) {
        env->ExceptionClear();
        return;
    }
    DngOpenerRef ref;
    ref.vm = vm;
    ref.method = m;
    ref.provider = env->GetFieldID(req, "provider", "Lcom/ritim/ritimcraw/engine/DngSequenceFdProvider;");
    ref.frameNumbers = env->GetFieldID(req, "frameNumbers", "[J");
    ref.fps = env->GetFieldID(req, "fps", "D");
    ref.gapPolicy = env->GetFieldID(req, "gapPolicy", "I");
    ref.slotToFile = env->GetFieldID(req, "slotToFile", "[I");
    ref.prefetchBudget = env->GetFieldID(req, "prefetchBudget", "J");
    if (!ref.provider || !ref.frameNumbers || !ref.fps || !ref.gapPolicy || !ref.slotToFile ||
        !ref.prefetchBudget) {
        env->ExceptionClear();
        return;
    }
    ref.opener = env->NewGlobalRef(opener);
    std::lock_guard<std::mutex> lock(gDngOpenerMutex);
    if (gDngOpener.opener != nullptr) env->DeleteGlobalRef(gDngOpener.opener);
    gDngOpener = ref;
}

// WP 7.3: probes one DNG frame (the indexer's first / middle / last check).
// Does not close `fd`. Returns null on failure (detail in nativeLastError),
// else int[24]: width, height, bitsPerSample, compression, cfa, tiled,
// orientationDeg, warnings, activeArea x, y, w, h, hasFrameRate, frameRateNum,
// frameRateDen, hasTimeCodes, timeCodes[0..7] (one byte per slot).
JNIEXPORT jintArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeProbeDng(JNIEnv* env, jclass, jint fd) {
    rawedit::DngTimeTags time;
    auto r = rawedit::probeDng(static_cast<int>(fd), nullptr, &time);
    if (!r.isOk()) {
        setError(std::string("probeDng: ") + rawedit::errorName(r.code) + " — " + r.detail);
        return nullptr;
    }
    const rawedit::DngFrameLayout& l = *r.value;
    jint out[24] = {
        l.width, l.height, l.bitsPerSample, l.compression, static_cast<jint>(l.cfa),
        l.tiled ? 1 : 0, l.orientationDeg, static_cast<jint>(l.warnings),
        l.activeArea.x, l.activeArea.y, l.activeArea.w, l.activeArea.h,
        time.hasFrameRate ? 1 : 0, time.frameRateNum, time.frameRateDen,
        time.hasTimeCodes ? 1 : 0,
    };
    for (int k = 0; k < 8; ++k) out[16 + k] = time.timeCodes[k];
    jintArray arr = env->NewIntArray(24);
    if (arr == nullptr) return nullptr;
    env->SetIntArrayRegion(arr, 0, 24, out);
    return arr;
}

// WP 7.5: the ReelName (51081) of one DNG frame; null when absent or the
// probe fails. Does not close `fd`.
JNIEXPORT jstring JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeProbeDngReelName(JNIEnv* env, jclass, jint fd) {
    rawedit::DngTimeTags time;
    auto r = rawedit::probeDng(static_cast<int>(fd), nullptr, &time);
    if (!r.isOk() || time.reelName.empty()) return nullptr;
    return env->NewStringUTF(time.reelName.c_str());
}

JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeCloseSource(JNIEnv*, jclass, jlong handle) {
    if (handle > 0 && handle <= kMaxSources) {
        std::lock_guard<std::mutex> lock(gRegistryMutex);
        Entry& e = gEntries[handle - 1];
        e.source.reset();
        e.inUse = false;
        // Drop the caches with the Source they belong to (a reopened handle
        // starts fresh) and return their memory.
        clearEntryCaches(e);
    }
}

// WP 7.4: the DNG sequence prefetch counters, long[9] = opens, openUs,
// bytesRead, readUs, decodes, decodeUs, hits, misses, wasted; null for a
// source without the ring (MCRAW, prefetch off) or a closed handle. Thread
// safe (atomics + the ring's own lock): callable off the engine thread.
JNIEXPORT jlongArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeIoStats(JNIEnv* env, jclass, jlong handle) {
    rawedit::Source* s = sourceFor(handle);
    if (!s) return nullptr;
    rawedit::DngIoStats st;
    if (!s->ioStats(st)) return nullptr;
    const jlong v[9] = {
        static_cast<jlong>(st.opens), static_cast<jlong>(st.openUs),
        static_cast<jlong>(st.bytesRead), static_cast<jlong>(st.readUs),
        static_cast<jlong>(st.decodes), static_cast<jlong>(st.decodeUs),
        static_cast<jlong>(st.hits), static_cast<jlong>(st.misses),
        static_cast<jlong>(st.wasted)};
    jlongArray out = env->NewLongArray(9);
    if (out) env->SetLongArrayRegion(out, 0, 9, v);
    return out;
}

JNIEXPORT jint JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeFrameCount(JNIEnv*, jclass, jlong handle) {
    rawedit::Source* s = sourceFor(handle);
    if (!s) return -1;
    return static_cast<jint>(s->frameCount());
}

// FrameInfo -> FrameInfoK -----------------------------------------------------

JNIEXPORT jobject JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeFrameInfo(JNIEnv* env, jclass, jlong handle, jint index) {
    rawedit::Source* s = sourceFor(handle);
    if (!s) return nullptr;
    try {
        const rawedit::FrameInfo info = s->frameInfo(static_cast<size_t>(index));

        jclass rectCls = env->FindClass("android/graphics/Rect");
        if (rectCls == nullptr) return nullptr;
        jmethodID rectCtor = env->GetMethodID(rectCls, "<init>", "(IIII)V");
        if (rectCtor == nullptr) return nullptr;
        jobject active = env->NewObject(
            rectCls, rectCtor,
            static_cast<jint>(info.activeArea.x),
            static_cast<jint>(info.activeArea.y),
            static_cast<jint>(info.activeArea.w),
            static_cast<jint>(info.activeArea.h));

        jclass cls = env->FindClass("com/ritim/ritimcraw/engine/FrameInfoK");
        if (cls == nullptr) return nullptr;
        jmethodID ctor = env->GetMethodID(
            cls, "<init>", "(JIIIILandroid/graphics/Rect;I)V");
        if (ctor == nullptr) return nullptr;
        return env->NewObject(
            cls, ctor,
            static_cast<jlong>(info.ptsUs),
            static_cast<jint>(info.width),
            static_cast<jint>(info.height),
            static_cast<jint>(info.bitDepth),
            static_cast<jint>(static_cast<int>(info.cfa)),
            active,
            static_cast<jint>(info.orientationDeg));
    } catch (const std::exception& e) {
        setError(std::string("frameInfo: ") + e.what() + " (recovery: reopen the clip)");
        return nullptr;
    }
}

// Frames / audio ---------------------------------------------------------------

JNIEXPORT jshortArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeReadFrame(JNIEnv* env, jclass, jlong handle, jint index) {
    rawedit::Source* s = sourceFor(handle);
    if (!s) return nullptr;
    try {
        auto result = s->readFrame(static_cast<size_t>(index));
        if (!result.isOk()) {
            setError(std::string("readFrame: ") + rawedit::errorName(result.code) +
                     " — " + result.detail);
            return nullptr;
        }
        const std::vector<uint16_t>& frame = *result.value;
        const jsize n = static_cast<jsize>(frame.size());
        jshortArray out = env->NewShortArray(n);
        if (out == nullptr) return nullptr;
        // uint16 samples reinterpreted as int16: bit pattern preserved.
        env->SetShortArrayRegion(
            out, 0, n, reinterpret_cast<const jshort*>(frame.data()));
        return out;
    } catch (const std::bad_alloc&) {
        setError("readFrame: out of memory decoding the frame (recovery: free memory and retry)");
        return nullptr;
    } catch (const std::exception& e) {
        setError(std::string("readFrame: ") + e.what() + " (recovery: reopen the clip)");
        return nullptr;
    }
}

JNIEXPORT jshortArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeReadAudio(JNIEnv* env, jclass, jlong handle) {
    rawedit::Source* s = sourceFor(handle);
    if (!s) return nullptr;
    try {
        auto result = s->readAudio();
        if (!result.isOk()) {
            setError(std::string("readAudio: ") + rawedit::errorName(result.code) +
                     " — " + result.detail);
            return nullptr;
        }
        const std::vector<int16_t>& audio = *result.value;
        const jsize n = static_cast<jsize>(audio.size());
        jshortArray out = env->NewShortArray(n);
        if (out == nullptr) return nullptr;
        env->SetShortArrayRegion(out, 0, n, audio.data());
        return out;
    } catch (const std::exception& e) {
        setError(std::string("readAudio: ") + e.what() + " (recovery: reopen the clip)");
        return nullptr;
    }
}

JNIEXPORT jstring JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeLastError(JNIEnv* env, jclass) {
    if (gLastError.empty()) return nullptr;
    return toJavaString(env, gLastError);
}

// Debug measurement logging toggle (audit fix 2026-11-12): NativeSource's
// companion init calls this once at library load with BuildConfig.DEBUG, so
// the "ritim-stab" per-settle-render line and the "ritim-stab-timing"
// per-render timing line exist only in debug builds — release keeps the
// flag's default false and stays silent.
JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeSetStabDebugLog(
        JNIEnv*, jclass, jboolean enabled) {
    gStabDebugLog.store(enabled == JNI_TRUE, std::memory_order_relaxed);
}

// Highlight recovery shader texts (GlesShaderSources.HLR_*): registered once from the companion init so
// the GPU pipelines can compile them lazily on the first recovery draw (no session open signature changes).
JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeRegisterRecoveryShaders(
        JNIEnv* env, jclass, jstring quad, jstring block, jstring grid, jstring chroma, jstring fill, jstring demosaic) {
    const auto text = [&](jstring j) {
        const char* c = env->GetStringUTFChars(j, nullptr);
        std::string out = c != nullptr ? c : "";
        if (c != nullptr) env->ReleaseStringUTFChars(j, c);
        return out;
    };
    gles::setRecoveryShaderSources(text(quad), text(block), text(grid), text(chroma), text(fill), text(demosaic));
}

// F1-8d node LUTs: registers (parses once, cached by path) the .cube at [path] and returns its handle for the
// node chain wire's LUT slot, or 0 when the file does not parse (the reason lands in the last-error channel).
JNIEXPORT jint JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeRegisterNodeLut(JNIEnv* env, jclass, jstring path) {
    if (path == nullptr) return 0;
    const char* c = env->GetStringUTFChars(path, nullptr);
    if (c == nullptr) return 0;
    const std::string p(c);
    env->ReleaseStringUTFChars(path, c);
    std::string error;
    const int handle = gles::NodeLutRegistry::add(p, &error);
    if (handle == 0) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 "node LUT: " + error + " (recovery: re-import the .cube file)");
    }
    return handle;
}

// Glitter suppression's encode shader text (GlesShaderSources.GLITTER_ENCODE): registered once from the companion
// init; the GPU pipelines compile it lazily on the first glitter frame.
JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeRegisterGlitterShader(
        JNIEnv* env, jclass, jstring encode) {
    const char* c = env->GetStringUTFChars(encode, nullptr);
    const std::string text = c != nullptr ? c : "";
    if (c != nullptr) env->ReleaseStringUTFChars(encode, c);
    gles::setGlitterShaderSource(text);
}

// Highlights local tone map's base-layer shader text (GlesShaderSources.HIGHLIGHTS_BASE), registered once from the
// companion init; the GPU pipelines compile it lazily on the first Highlights frame.
JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeRegisterHighlightsShader(
        JNIEnv* env, jclass, jstring base) {
    const char* c = env->GetStringUTFChars(base, nullptr);
    const std::string text = c != nullptr ? c : "";
    if (c != nullptr) env->ReleaseStringUTFChars(base, c);
    gles::setHighlightsShaderSource(text);
}

// Export sub-stage timing toggle (commit (d)): same companion-init pattern
// as nativeSetStabDebugLog — the gate flips on only in debug builds, and a
// release build reads it once per boundary as a relaxed load.
JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeSetExportTiming(
        JNIEnv*, jclass, jboolean enabled) {
    gExportTiming.store(enabled == JNI_TRUE, std::memory_order_relaxed);
}

// Optical sync refinement toggle (M5 commit b): UNLIKE the two gates above
// this is a RUNTIME user toggle — the stab sheet's sync-refine switch owns
// it (jniSetSyncRefine), not the companion init. Default FALSE: the owner
// A/Bs the refined offset on device before it becomes a default. When on,
// stabRequestOf copies it onto every stab request and the plan cache's
// miss branch runs the once-per-key optical refinement.
JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeSetSyncRefine(
        JNIEnv*, jclass, jboolean enabled) {
    gSyncRefine.store(enabled == JNI_TRUE, std::memory_order_relaxed);
}

// Preview stats-readback toggle (trace-dims fix 2026-11-14): the same
// store-relaxed pattern as the three toggles above, but a RUNTIME one —
// the Kotlin jniSetPreviewStatsEnabled wrapper owns it (the
// jniSetSyncRefine precedent), not the companion init. Default TRUE (the
// atomic's initializer) = today's behavior; the owner's device A/B flips
// it between two playback runs.
JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeSetPreviewStatsEnabled(
        JNIEnv*, jclass, jboolean enabled) {
    gPreviewStatsEnabled.store(enabled == JNI_TRUE, std::memory_order_relaxed);
}

// Window probe gate (white-window round 2, 2026-11-15): the DEBUG-ONLY
// one-shot readback of the GPU preview's window pass — the pragmatic
// one-pixel exception to that path's no-readback rule. The gate's atomic
// lives in GlesPreviewSession.cpp (next to its consumer, the window
// pass); this setter is the gStabDebugLog precedent — NativeSource's
// companion init calls it once with BuildConfig.DEBUG at library load,
// so release builds keep the native default (off) and the window pass
// reads one relaxed load per draw, never a pixel. The probe's two
// logcat lines ("window probe: ..." under the ritim-trace tag) are the
// owner's replay instrument for the aspect-dependent white window (the
// WIDE clips paint white, the 4:3 healthy; zoom-proof; stats-healthy).
JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeSetPreviewWindowProbe(
        JNIEnv*, jclass, jboolean enabled) {
    gles::setWindowProbeEnabled(enabled == JNI_TRUE);
}

// The system monitor's GPU reading: the app's cumulative preview GPU time
// (ns) from the preview session's TIME_ELAPSED queries, or -1 when no
// timer-capable preview session is live. Any thread.
JNIEXPORT jlong JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativePreviewGpuNanos(JNIEnv*, jclass) {
    // The app's GPU time is the preview session's plus the export session's (2026-11-25: the strip
    // showed "-" during an export because only the preview counter was read). Unknown (-1) only when
    // neither session has a working timer.
    const int64_t preview = gles::previewGpuNanosTotal();
    const int64_t exportNs = gles::exportGpuNanosTotal();
    if (preview < 0 && exportNs < 0) return static_cast<jlong>(-1);
    return static_cast<jlong>((preview > 0 ? preview : 0) + (exportNs > 0 ? exportNs : 0));
}

// The six sub-stage slots of the frame nativeExportFrameParcel just
// produced, in the fixed order the Kotlin side renders:
//   [decode, temporal, develop, warp, oetf_pack, jni_copy] (milliseconds).
// Thread-local like the error accessors: call on the export thread right
// after a successful nativeExportFrameParcel — that is the only writer. Null when
// the gate is off (nothing was collected); the Kotlin side treats that as
// "no sub-stage data" and keeps the plain "native=..ms" line.
JNIEXPORT jdoubleArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeExportFrameTimingMs(
        JNIEnv* env, jclass) {
    if (!gExportTiming.load(std::memory_order_relaxed)) return nullptr;
    const ExportFrameTiming& t = gExportFrameTiming;
    const double slots[6] = {t.decodeMs, t.temporalMs, t.developMs,
                             t.warpMs, t.oetfPackMs, t.jniCopyMs};
    jdoubleArray out = env->NewDoubleArray(6);
    if (out == nullptr) return nullptr;
    env->SetDoubleArrayRegion(out, 0, 6, slots);
    return out;
}

// Preview pipeline -------------------------------------------------------------

JNIEXPORT jintArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativePreviewOpen(
        JNIEnv* env, jclass, jint fd) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageOpen;
    auto result = openClipFd(static_cast<int>(fd));
    if (!result.isOk()) {
        setError(static_cast<int>(result.code), kStageOpen,
                 std::string("open: ") + rawedit::errorName(result.code) +
                     " — " + result.detail);
        return nullptr;
    }
    std::unique_ptr<rawedit::Source> src = std::move(*result.value);
    const size_t frames = src->frameCount();
    if (frames == 0) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                 "open: unsupported — the clip holds no video frames "
                 "(recovery: re-import the clip)");
        return nullptr;
    }
    const rawedit::FrameInfo first = src->frameInfo(0);
    logOrientationWarning(*src);
    // Read before insertSource takes ownership (owner request 2026-11-11
    // section 2/3): the container RAW white level feeds the clip info sheet
    // ("RAW white level: 1023"). It is the fallback calibration — the
    // per-frame dynamic levels ride FrameInfo into the render/DNG calls.
    const uint16_t containerWhite = src->rawMeta().white;
    const int64_t handle = insertSource(std::move(src));
    if (handle == 0) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                 gLastError);
        return nullptr;
    }
    // [handle, frameCount, firstWidth, firstHeight, firstCfa,
    //  firstOrientation, containerWhiteLevel]
    jint out[7] = {
        static_cast<jint>(handle),
        static_cast<jint>(frames),
        static_cast<jint>(first.width),
        static_cast<jint>(first.height),
        static_cast<jint>(static_cast<int>(first.cfa)),
        static_cast<jint>(first.orientationDeg),
        static_cast<jint>(containerWhite),
    };
    jintArray arr = env->NewIntArray(7);
    if (arr == nullptr) return nullptr;
    env->SetIntArrayRegion(arr, 0, 7, out);
    return arr;
}

JNIEXPORT jintArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativePreviewRender(
        JNIEnv* env, jclass, jlong handle, jint frameIndex,
        jfloat exposureEv, jfloat highlights, jfloat tempK, jfloat tint,
        jfloat saturation, jfloat blackPoint, jfloat whitePoint,
        jfloat shadows, jfloat midtones, jfloat contrast,
        jboolean asShot, jboolean highlightReconstruction, jboolean keepVignetting,
        jboolean highlightRecovery, jboolean glitterSuppress,
        jfloat sharpness, jfloat detail, jint tonemap,
        jstring lutPath, jfloat lutStrength,
        jfloat noiseReduction, jfloat chromaDenoise,
        jboolean temporalNr, jfloat temporalStrength,
        jfloat wheelShadowX, jfloat wheelShadowY,
        jfloat wheelMidX, jfloat wheelMidY,
        jfloat wheelHighX, jfloat wheelHighY,
        jfloat splitShadowHue, jfloat splitHighlightHue,
        jfloat splitBalance,
        jstring gyroPath, jint stabMode, jfloat stabStrength,
        jfloat stabZoomLimit, jfloat stabFocalMm, jfloat stabTrimMs,
        jint maxDim,
        jint lutRole, jint lutInGamut, jint lutInTransfer,
        jint lutOutGamut, jint lutOutTransfer,
        jfloatArray chainWire,
        jfloat rawLevelsWhite, jfloat rawLevelsBlackR, jfloat rawLevelsBlackGr,
        jfloat rawLevelsBlackGb, jfloat rawLevelsBlackB,
        jfloat rawLevelsClipR, jfloat rawLevelsClipG, jfloat rawLevelsClipB,
        jfloat highlightKneeRef,
        jint dcpHandle, jint dcpFlags) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageFrameRead;
    // 0. Resolve the stage-24 LUT first (COL-07): a parse failure fails the
    // render with the lut error instead of a frame-read error.
    const rawedit::Lut* lut = nullptr;
    if (!resolveLut(env, lutPath, &lut)) return nullptr;
    // 0a. Resolve the managed binding (2026-11-13): all five -1 = the
    //     legacy stage-24 pair, byte-identical.
    const rawedit::CompiledLutBinding* binding = nullptr;
    resolveBinding(lut, lutRole, lutInGamut, lutInTransfer,
                   lutOutGamut, lutOutTransfer, &binding);
    rawedit::Source* s = sourceFor(handle);
    if (!s) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 gLastError);
        return nullptr;
    }
    try {
        // 0b. Resolve the gyro stabilization input (gyro Phase 5): a .gcsv
        //     parse failure fails the render; a null path (off / tier skip /
        //     no attachment — the Kotlin gate) warps nothing. The handle's
        //     Entry carries the plan cache (the 2026-11-13 perf fix): the
        //     clip-wide plan computes once per key change, not per frame.
        Entry& e = gEntries[handle - 1];
        const StabResolution stab =
            resolveStabilization(env, gyroPath, stabMode, stabStrength,
                                 stabZoomLimit, stabFocalMm, stabTrimMs,
                                 s, frameIndex, &e.stabPlan,
                                 /*asyncRefine=*/true, &e.imageStab);
        if (!stab.ok) return nullptr;

        // 1. Frame read — through the ring, so with temporal NR on the
        //    center joins its neighbors in one LRU (the merge reads them
        //    all back from it; with NR off the ring is cleared by
        //    temporalMergedCfa and this was a plain decode).
        const CfaBuffer center = loadRingFrame(*s, e, frameIndex);
        if (center == nullptr) return nullptr; // decode failed (error set)
        const rawedit::FrameInfo info = s->frameInfo(static_cast<size_t>(frameIndex));
        const rawedit::RawMeta& meta = s->rawMeta();

        // 2. Temporal NR on the CFA (pristine buffer back when off).
        const CfaBuffer cfa = temporalMergedCfa(
            *s, e, frameIndex, center, info,
            temporalNr == JNI_TRUE, temporalStrength);
        if (cfa == nullptr) return nullptr; // neighbor decode failed

        // 3-4. Develop with CFA decimation + warp + ARGB (shared preview
        //      tail; the warp is a no-op without a resolved log).
        std::unique_ptr<gles::NodeChainDecoded> chain;
        if (!v2ChainFor(env, chainWire, &chain)) return nullptr;
        auto dcpParams = gles::DcpRegistry::resolve(
            dcpHandle, dcpFlags, meta, asShot == JNI_TRUE, tempK, tint);
        rawedit::Grade cg = gradeFromKotlin(exposureEv, highlights, tempK, tint,
                                            saturation, blackPoint, whitePoint,
                                            shadows, midtones, contrast,
                                            asShot, highlightReconstruction,
                                            keepVignetting, highlightRecovery == JNI_TRUE, glitterSuppress == JNI_TRUE,
                                            sharpness, detail,
                                            tonemap, lutStrength,
                                            noiseReduction, chromaDenoise,
                                            temporalNr == JNI_TRUE,
                                            temporalStrength,
                                            wheelShadowX, wheelShadowY,
                                            wheelMidX, wheelMidY,
                                            wheelHighX, wheelHighY,
                                            splitShadowHue, splitHighlightHue,
                                            splitBalance, highlightKneeRef);
        cg.dcp = dcpParams.get();
        return developToArgb(env, *cfa, info, meta, cg,
                             chain.get(), lut, binding, stab.input, maxDim,
                             rawLevelsFromArgs(rawLevelsWhite, rawLevelsBlackR,
                                               rawLevelsBlackGr, rawLevelsBlackGb,
                                               rawLevelsBlackB,
                                               rawLevelsClipR, rawLevelsClipG,
                                               rawLevelsClipB));
    } catch (const std::bad_alloc&) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 "develop: out of memory decoding the frame "
                 "(recovery: free memory and retry)");
        return nullptr;
    } catch (const std::exception& e) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 std::string("develop: ") + e.what() + " (recovery: reopen the clip)");
        return nullptr;
    }
}

// Interactive slider render (owner request 2026-11-10 section 1): same output
// contract as nativePreviewRender, but the handle's Entry caches the last
// decoded CFA. When frameIndex matches the cache the DECODE is skipped and
// only the develop+ARGB tail runs — a grade-only re-render during a slider
// drag. A frameIndex change (or a reopened handle, whose cache starts empty)
// decodes and replaces the cache. Same thread as the session's other calls
// (the single preview engine thread), so the cache needs no extra locking
// beyond the registry's slot bookkeeping.
JNIEXPORT jintArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativePreviewSessionRenderCached(
        JNIEnv* env, jclass, jlong handle, jint frameIndex,
        jfloat exposureEv, jfloat highlights, jfloat tempK, jfloat tint,
        jfloat saturation, jfloat blackPoint, jfloat whitePoint,
        jfloat shadows, jfloat midtones, jfloat contrast,
        jboolean asShot, jboolean highlightReconstruction, jboolean keepVignetting,
        jboolean highlightRecovery, jboolean glitterSuppress,
        jfloat sharpness, jfloat detail, jint tonemap,
        jstring lutPath, jfloat lutStrength,
        jfloat noiseReduction, jfloat chromaDenoise,
        jboolean temporalNr, jfloat temporalStrength,
        jfloat wheelShadowX, jfloat wheelShadowY,
        jfloat wheelMidX, jfloat wheelMidY,
        jfloat wheelHighX, jfloat wheelHighY,
        jfloat splitShadowHue, jfloat splitHighlightHue,
        jfloat splitBalance,
        jstring gyroPath, jint stabMode, jfloat stabStrength,
        jfloat stabZoomLimit, jfloat stabFocalMm, jfloat stabTrimMs,
        jint maxDim,
        jint lutRole, jint lutInGamut, jint lutInTransfer,
        jint lutOutGamut, jint lutOutTransfer,
        jfloatArray chainWire,
        jfloat rawLevelsWhite, jfloat rawLevelsBlackR, jfloat rawLevelsBlackGr,
        jfloat rawLevelsBlackGb, jfloat rawLevelsBlackB,
        jfloat rawLevelsClipR, jfloat rawLevelsClipG, jfloat rawLevelsClipB,
        jfloat highlightKneeRef,
        jint dcpHandle, jint dcpFlags) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageFrameRead;
    // 0. Resolve the stage-24 LUT first (COL-07): a parse failure fails the
    // render with the lut error instead of a frame-read error.
    const rawedit::Lut* lut = nullptr;
    if (!resolveLut(env, lutPath, &lut)) return nullptr;
    // 0a. Resolve the managed binding (2026-11-13): all five -1 = the
    //     legacy stage-24 pair, byte-identical.
    const rawedit::CompiledLutBinding* binding = nullptr;
    resolveBinding(lut, lutRole, lutInGamut, lutInTransfer,
                   lutOutGamut, lutOutTransfer, &binding);
    if (handle <= 0 || handle > kMaxSources) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 "invalid clip handle (recovery: reopen the clip)");
        return nullptr;
    }
    Entry& e = gEntries[handle - 1];
    rawedit::Source* s = sourceFor(handle);
    if (!s) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 gLastError);
        return nullptr;
    }
    try {
        // 0b. Resolve the gyro stabilization input (gyro Phase 5): a .gcsv
        //     parse failure fails the render; a null path (off / tier skip /
        //     no attachment — the Kotlin gate) warps nothing. The handle's
        //     Entry carries the plan cache (the 2026-11-13 perf fix).
        const StabResolution stab =
            resolveStabilization(env, gyroPath, stabMode, stabStrength,
                                 stabZoomLimit, stabFocalMm, stabTrimMs,
                                 s, frameIndex, &e.stabPlan,
                                 /*asyncRefine=*/true, &e.imageStab);
        if (!stab.ok) return nullptr;

        // 1. Decode only when the requested frame is not the cached one —
        //    through the ring, so a neighbor prefetched during the previous
        //    frame's merge becomes this frame's center with no decode (with
        //    temporal NR off the ring is cleared right after; the shared
        //    buffer survives in the interactive cache).
        if (frameIndex != e.cachedFrameIndex) {
            const CfaBuffer buf = loadRingFrame(*s, e, frameIndex);
            if (buf == nullptr) return nullptr; // decode failed (error set)
            e.cachedCfa = buf;
            e.cachedInfo = s->frameInfo(static_cast<size_t>(frameIndex));
            e.cachedFrameIndex = frameIndex;
        }
        const rawedit::RawMeta& meta = s->rawMeta();

        // 2. Temporal NR on the CFA. The interactive cache stays PRISTINE
        //    (temporal output never re-enters as input); the merge reads
        //    the center from the cache's shared buffer via the ring.
        const CfaBuffer cfa = temporalMergedCfa(
            *s, e, frameIndex, e.cachedCfa, e.cachedInfo,
            temporalNr == JNI_TRUE, temporalStrength);
        if (cfa == nullptr) return nullptr; // neighbor decode failed

        // 3-4. Develop the (possibly merged) CFA + warp + ARGB (shared
        //      preview tail; the warp is a no-op without a resolved log).
        std::unique_ptr<gles::NodeChainDecoded> chain;
        if (!v2ChainFor(env, chainWire, &chain)) return nullptr;
        auto dcpParams = gles::DcpRegistry::resolve(
            dcpHandle, dcpFlags, meta, asShot == JNI_TRUE, tempK, tint);
        rawedit::Grade cg = gradeFromKotlin(exposureEv, highlights, tempK, tint,
                                            saturation, blackPoint, whitePoint,
                                            shadows, midtones, contrast,
                                            asShot, highlightReconstruction,
                                            keepVignetting, highlightRecovery == JNI_TRUE, glitterSuppress == JNI_TRUE,
                                            sharpness, detail,
                                            tonemap, lutStrength,
                                            noiseReduction, chromaDenoise,
                                            temporalNr == JNI_TRUE,
                                            temporalStrength,
                                            wheelShadowX, wheelShadowY,
                                            wheelMidX, wheelMidY,
                                            wheelHighX, wheelHighY,
                                            splitShadowHue, splitHighlightHue,
                                            splitBalance, highlightKneeRef);
        cg.dcp = dcpParams.get();
        return developToArgb(env, *cfa, e.cachedInfo, meta, cg,
                             chain.get(), lut, binding, stab.input, maxDim,
                             rawLevelsFromArgs(rawLevelsWhite, rawLevelsBlackR,
                                               rawLevelsBlackGr, rawLevelsBlackGb,
                                               rawLevelsBlackB,
                                               rawLevelsClipR, rawLevelsClipG,
                                               rawLevelsClipB));
    } catch (const std::bad_alloc&) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 "develop: out of memory decoding the frame "
                 "(recovery: free memory and retry)");
        return nullptr;
    } catch (const std::exception& e) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 std::string("develop: ") + e.what() + " (recovery: reopen the clip)");
        return nullptr;
    }
}

// RAW histogram stats (feature N6) ------------------------------------------------
//
// PRE-DEVELOP CFA statistics for the RAW histogram mode: one compact
// jintArray describing the sensor domain of one frame — what the sensor
// captured, BEFORE develop. The stats therefore do NOT move with
// exposure/WB/LUT/grade sliders (they act after the sensor data); the
// array changes only with the frame. The processed histogram
// (FrameHistogram on the rendered ARGB) keeps tracking the displayed
// result; the two clip domains are NEVER compared (owner request
// rgb-histogram-request.md line 21).
//
// jintArray LAYOUT (fixed, 815 ints; slots 0..786 are the original v1 layout,
// 787..814 the D0 diagnostics appended at the END):
//   [0]      = layout version (1 today; the Kotlin mapper rejects
//              anything else)
//   [1]      = frameIndex the stats describe (the stale guard: the
//              caller drops a result whose index is not the frame it
//              asked for)
//   [2]      = width,  [3] = height (the CFA dims, for reference)
//   [4..771] = bins: 3 channels x 256 bins, channel-major —
//              [4 + ch*256 + b] = R/G/B histogram count (ch 0=R, 1=G
//              with both green sites combined, 2=B; normalized to [0,1]
//              against that site's [black, white] range, exactly the
//              develop stage's stage-1 mapping). 4 + 3*256 = 772, so
//              the trailer starts at 772 — count it before packing.
//   [772..774] = RAW white-clip counts per channel (samples >= white)
//   [775..777] = RAW black-clip counts per channel (samples <= black)
//   [778..780] = samples per channel (the G count covers both green
//               sites; the clip thresholds' denominator)
//   [781..784] = the black levels actually used, 2x2 cell-slot order
//                (r, g, g, b) — the frame's dynamic levels when it
//                carried them, the container fallback otherwise
//   [785]     = the white level actually used
//   [786]     = reserved (0)
//   D0 diagnostics (core RawDiagnostics, appended; position order R,Gr,Gb,B,
//   channel order R,G,B):
//   [787]      = diagnostics present (1) / absent (0)
//   [788..791] = declared black per position R,Gr,Gb,B
//   [792]      = declared white
//   [793..796] = peak raw code per position R,Gr,Gb,B
//   [797..799] = peak raw code per channel R,G,B
//   [800..802] = sites exactly at the channel peak
//   [803..805] = plateau support: sites within 0.4% (normalized) of the peak
//   [806..808] = sites above the declared white (raw > white)
//   [809..811] = reliable plateau per channel (recoveryClipLevels), 0/1
//   [812..814] = its clip threshold x 1e6 (1000000 = no plateau)
//
// CACHE REUSE: the decoded pristine CFA is never decoded twice — the
// entry's interactive cache (cachedCfa/cachedInfo/cachedFrameIndex)
// serves the frame when it matches, else the frame decodes through the
// ring exactly like the render path (loadRingFrame) and replaces the
// cache. The 16 MB CFA never crosses JNI; only this compact array does.
//
// THREADING: same single preview engine thread as
// nativePreviewSessionRenderCached — the Kotlin layer routes the call
// through the session's engine executor (EditorPreviewSession.rawHistogram),
// so the cache needs no locking beyond the registry's slot bookkeeping.
//
// Errors: the existing setError + null-return pattern (the Kotlin layer
// reads nativePreviewErrorCode/Stage/LastError). An invalid handle, a
// missing frame or a decode failure returns nullptr; the UI shows the
// RAW mode empty, never fabricated data.

// D3 (adaptive Highlights knee): the clip's luma P85 at unit gain, measured ONCE per clip (core
// measureHighlightKneeRef: 8 evenly spaced frames, binned thumbnail develop with a neutral grade,
// pooled P85). Returns the ref (> 0), 0 when nothing could be measured, -1 on a bad handle / error.
// Engine thread only; reads frames straight from the Source (never touches the interactive cache).
JNIEXPORT jfloat JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeMeasureHighlightKnee(
        JNIEnv*, jclass, jlong handle) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageFrameRead;
    if (handle <= 0 || handle > kMaxSources) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 "invalid clip handle (recovery: reopen the clip)");
        return -1.0f;
    }
    rawedit::Source* s = sourceFor(handle);
    if (!s) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead, gLastError);
        return -1.0f;
    }
    try {
        return rawedit::measureHighlightKneeRef(*s, 8, 480);
    } catch (const std::exception& ex) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 std::string("highlight knee measure failed: ") + ex.what());
        return -1.0f;
    }
}

JNIEXPORT jintArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeRawHistogram(
        JNIEnv* env, jclass, jlong handle, jint frameIndex) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageFrameRead;
    if (handle <= 0 || handle > kMaxSources) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 "invalid clip handle (recovery: reopen the clip)");
        return nullptr;
    }
    Entry& e = gEntries[handle - 1];
    rawedit::Source* s = sourceFor(handle);
    if (!s) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 gLastError);
        return nullptr;
    }
    if (frameIndex < 0 ||
        static_cast<size_t>(frameIndex) >= s->frameCount()) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageFrameRead,
                 std::string("rawHistogram: frame index ") +
                     std::to_string(frameIndex) + " out of range (frameCount=" +
                     std::to_string(s->frameCount()) +
                     ", recovery: use the current frame index)");
        return nullptr;
    }
    try {
        // 1. The pristine CFA through the interactive cache — the same
        //    reuse the render path performs. A cache miss decodes and
        //    stores via the ring (never a second decode for the same
        //    frame). The cache holds PRISTINE frames (temporal merge
        //    output never re-enters as input), which is exactly the
        //    pre-develop sensor domain this feature reads.
        if (frameIndex != e.cachedFrameIndex) {
            const CfaBuffer buf = loadRingFrame(*s, e, frameIndex);
            if (buf == nullptr) return nullptr; // decode failed (error set)
            e.cachedCfa = buf;
            e.cachedInfo = s->frameInfo(static_cast<size_t>(frameIndex));
            e.cachedFrameIndex = frameIndex;
        }
        const rawedit::FrameInfo& info = e.cachedInfo;
        const rawedit::RawMeta& meta = s->rawMeta();

        // 2. The pure stats pass (core/src/RawStats.cpp; the level
        //    resolution mirrors Develop stage 1, -1 sentinels included).
        //    The container fallback levels widen uint16 -> int32 here
        //    (the core signature takes int32 so the -1 sentinel is in
        //    range).
        const int32_t blackFallback[4] = {
            static_cast<int32_t>(meta.black[0]),
            static_cast<int32_t>(meta.black[1]),
            static_cast<int32_t>(meta.black[2]),
            static_cast<int32_t>(meta.black[3]),
        };
        const rawedit::RawHistogramStats stats = rawedit::rawHistogramStats(
            e.cachedCfa->data(), info.width, info.height, info.cfa,
            info.dynamicBlack, blackFallback, info.dynamicWhite,
            static_cast<int32_t>(meta.white));

        // 3. Pack the compact array (layout above). The trailer offsets
        //    are derived, not restated: 4 header + 3*256 bins = 772, and
        //    each trailer block starts where the previous one ends.
        constexpr int kOut = 815;
        constexpr int kTrailer = 772; // 4 + 3 * 256
        std::vector<jint> out(kOut, 0);
        out[0] = 1; // layout version
        out[1] = frameIndex;
        out[2] = static_cast<jint>(info.width);
        out[3] = static_cast<jint>(info.height);
        for (int ch = 0; ch < 3; ++ch)
            for (int b = 0; b < rawedit::RawHistogramStats::kBins; ++b)
                out[4 + ch * 256 + b] = static_cast<jint>(stats.bins[ch][b]);
        for (int ch = 0; ch < 3; ++ch) out[kTrailer + ch] = stats.whiteClips[ch];
        for (int ch = 0; ch < 3; ++ch) out[kTrailer + 3 + ch] = stats.blackClips[ch];
        for (int ch = 0; ch < 3; ++ch) out[kTrailer + 6 + ch] = stats.samples[ch];
        for (int slot = 0; slot < 4; ++slot) out[kTrailer + 9 + slot] = stats.blackUsed[slot];
        out[kTrailer + 13] = stats.whiteUsed;
        out[kTrailer + 14] = 0; // reserved
        // D0 diagnostics at the END (slot 787 on): same resolver as develop.
        const rawedit::RawDiagnostics dg = rawedit::rawDiagnostics(
            e.cachedCfa->data(), info, meta);
        const auto clampI = [](uint64_t v) {
            return static_cast<jint>(v > 0x7fffffffu ? 0x7fffffffu : v);
        };
        out[787] = dg.valid ? 1 : 0;
        for (int i = 0; i < 4; ++i) {
            out[788 + i] = dg.blackDeclared[i];
            out[793 + i] = dg.peakRawPos[i];
        }
        out[792] = dg.whiteDeclared;
        for (int c = 0; c < 3; ++c) {
            out[797 + c] = dg.peakRaw[c];
            out[800 + c] = clampI(dg.atPeak[c]);
            out[803 + c] = clampI(dg.nearPeak[c]);
            out[806 + c] = clampI(dg.aboveWhite[c]);
            out[809 + c] = dg.reliablePlateau[c] ? 1 : 0;
            out[812 + c] = static_cast<jint>(dg.plateauThreshold[c] * 1000000.0f + 0.5f);
        }
        jintArray arr = env->NewIntArray(kOut);
        if (arr == nullptr) return nullptr;
        env->SetIntArrayRegion(arr, 0, kOut, out.data());
        return arr;
    } catch (const std::bad_alloc&) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 "rawHistogram: out of memory decoding the frame "
                 "(recovery: free memory and retry)");
        return nullptr;
    } catch (const std::exception& e) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 std::string("rawHistogram: ") + e.what() +
                     " (recovery: reopen the clip)");
        return nullptr;
    }
}

// P2 RAW sensor clipping map ------------------------------------------------
//
// The zebra's SENSOR-domain sibling (owner feature draft §3, "RAW sensör
// clipping haritası"): ONE byte per CFA site — the channel bit(s) of the
// photosite(s) that saturated at the RAW white level (R=1, G=2, B=4; the
// layout, the level resolution and the >= white predicate are core
// rawedit::rawClipMap's, RawStats.cpp). Where the zebra flags what the
// DEVELOPED display clips, this map flags what the SENSOR captured — a
// highlight-recovered window keeps its sensor saturation HERE (the two
// domains never mix, the RawHistogram's own rule).
//
// RETURNS: the mask bytes ONLY, w*h of them in the CFA's own row-major
// layout (the caller knows the frame's dims from the same interactive
// cache this call serves; a length mismatch is the Kotlin layer's
// honest rejection). The FIRST byte is a HEADER carrying the two facts
// the Kotlin side cannot derive itself:
//   [0] = (levelsValid ? 1 : 0) | (whiteUsed > 0x7F ? 0x7F-encoding: ...)
// The header is TWO bytes, actually — keep it simple and NEVER pack:
//   byte[0] = levelsValid (1) / invalid (0)
//   byte[1..2] = whiteUsed, little-endian int16-clamped (the RAW white is
//                <= 65535; the honest clamp keeps the wire format fixed)
//   byte[3] = the CfaPattern ordinal (0..3) — the UI's geometric folds
//             need the Bayer arrangement, and the Kotlin seam exposes no
//                frameInfo for the CACHED frame
//   byte[4..7] = the CFA width, little-endian int32 (the dims the mask
//                describes — the stale guard the Kotlin side runs)
//   byte[8..11] = the CFA height, little-endian int32
//   byte[12 .. 12+w*h-1] = the per-site bits
// The trailer is the mask proper; the header is FIXED at 12 bytes so the
// Kotlin mapper's offsets never depend on the frame.
//
// CACHE REUSE: nativeRawHistogram's own discipline — the entry's
// interactive cache serves the frame (never a second decode), the same
// engine thread, the same error surface. A levels-invalid frame still
// returns the header (levelsValid 0) with an EMPTY trailer: the Kotlin
// layer surfaces "no data", never a fabricated clean map.
//
// Errors: the setError + null-return pattern, exactly
// nativeRawHistogram's (the Kotlin layer reads the same accessors).
JNIEXPORT jbyteArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeRawClipMap(
        JNIEnv* env, jclass, jlong handle, jint frameIndex) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageFrameRead;
    if (handle <= 0 || handle > kMaxSources) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 "invalid clip handle (recovery: reopen the clip)");
        return nullptr;
    }
    Entry& e = gEntries[handle - 1];
    rawedit::Source* s = sourceFor(handle);
    if (!s) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead, gLastError);
        return nullptr;
    }
    if (frameIndex < 0 ||
        static_cast<size_t>(frameIndex) >= s->frameCount()) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageFrameRead,
                 std::string("rawClipMap: frame index ") +
                     std::to_string(frameIndex) + " out of range (frameCount=" +
                     std::to_string(s->frameCount()) +
                     ", recovery: use the current frame index)");
        return nullptr;
    }
    try {
        // 1. The pristine CFA through the interactive cache — the same
        //    reuse every nativeRaw* call performs.
        if (frameIndex != e.cachedFrameIndex) {
            const CfaBuffer buf = loadRingFrame(*s, e, frameIndex);
            if (buf == nullptr) return nullptr; // decode failed (error set)
            e.cachedCfa = buf;
            e.cachedInfo = s->frameInfo(static_cast<size_t>(frameIndex));
            e.cachedFrameIndex = frameIndex;
        }
        const rawedit::FrameInfo& info = e.cachedInfo;
        const rawedit::RawMeta& meta = s->rawMeta();

        // 2. The pure map pass (core/src/RawStats.cpp). The container
        //    fallback levels widen uint16 -> int32 here, the same
        //    widening nativeRawHistogram's call site performs.
        const int32_t blackFallback[4] = {
            static_cast<int32_t>(meta.black[0]),
            static_cast<int32_t>(meta.black[1]),
            static_cast<int32_t>(meta.black[2]),
            static_cast<int32_t>(meta.black[3]),
        };
        const rawedit::RawClipMap map = rawedit::rawClipMap(
            e.cachedCfa->data(), info.width, info.height, info.cfa,
            info.dynamicBlack, blackFallback, info.dynamicWhite,
            static_cast<int32_t>(meta.white));

        // 3. Pack the fixed 12-byte header + the trailer. The white is
        //    clamped to int16 range for the wire (RAW whites are <= 65535
        //    in every container; a value above 0x7FFF is the honest
        //    saturation of the WIRE, never of the sensor).
        constexpr size_t kHeader = 12;
        const size_t maskBytes =
            map.levelsValid ? map.bits.size() : 0;
        const size_t total = kHeader + maskBytes;
        std::vector<jbyte> out(total, 0);
        out[0] = map.levelsValid ? 1 : 0;
        const int32_t whiteWire = map.whiteUsed > 0x7FFF
            ? 0x7FFF
            : (map.whiteUsed < 0 ? 0 : map.whiteUsed);
        out[1] = static_cast<jbyte>(whiteWire & 0xFF);
        out[2] = static_cast<jbyte>((whiteWire >> 8) & 0xFF);
        out[3] = static_cast<jbyte>(static_cast<int>(info.cfa));
        const uint32_t w = info.width, h = info.height;
        out[4] = static_cast<jbyte>(w & 0xFF);
        out[5] = static_cast<jbyte>((w >> 8) & 0xFF);
        out[6] = static_cast<jbyte>((w >> 16) & 0xFF);
        out[7] = static_cast<jbyte>((w >> 24) & 0xFF);
        out[8] = static_cast<jbyte>(h & 0xFF);
        out[9] = static_cast<jbyte>((h >> 8) & 0xFF);
        out[10] = static_cast<jbyte>((h >> 16) & 0xFF);
        out[11] = static_cast<jbyte>((h >> 24) & 0xFF);
        for (size_t i = 0; i < maskBytes; ++i)
            out[kHeader + i] = static_cast<jbyte>(map.bits[i]);
        jbyteArray arr = env->NewByteArray(static_cast<jsize>(total));
        if (arr == nullptr) return nullptr;
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(total),
                                out.data());
        return arr;
    } catch (const std::bad_alloc&) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 "rawClipMap: out of memory decoding the frame "
                 "(recovery: free memory and retry)");
        return nullptr;
    } catch (const std::exception& e) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 std::string("rawClipMap: ") + e.what() +
                     " (recovery: reopen the clip)");
        return nullptr;
    }
}

JNIEXPORT jint JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativePreviewErrorCode(JNIEnv*, jclass) {
    return gLastErrorCode;
}

JNIEXPORT jint JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativePreviewErrorStage(JNIEnv*, jclass) {
    return gLastErrorStage;
}

// LUT probe (COL-07) -----------------------------------------------------------
//
// Stateless validation for the import flow: parses the .cube at path and
// returns its TITLE (a non-null jstring, possibly empty when the file has
// no TITLE line), or nullptr on a parse failure with the error state set
// — the Kotlin layer reads nativeLastError() for the cause. No handle, no
// cache: the render-path cache (gLut/gLutPath) is deliberately untouched,
// so probing never poisons a render and is safe to call from any thread
// (the screen probes on the import click; the render threads keep their
// own parsed tables).

JNIEXPORT jstring JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeLutProbe(
        JNIEnv* env, jclass, jstring path) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageDevelop;
    const char* chars = env->GetStringUTFChars(path, nullptr);
    if (chars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 "lut: out of memory reading the path (recovery: free memory and retry)");
        return nullptr;
    }
    const std::string file(chars);
    env->ReleaseStringUTFChars(path, chars);
    if (file.empty()) {
        setError(static_cast<int>(rawedit::ErrorCode::BadHeader), kStageDevelop,
                 "lut: bad header — the path is empty "
                 "(recovery: pick a valid .cube file)");
        return nullptr;
    }
    auto parsed = rawedit::parseCubeFile(file);
    if (!parsed.isOk()) {
        setError(static_cast<int>(parsed.code), kStageDevelop,
                 std::string("lut: ") + rawedit::errorName(parsed.code) +
                     " — " + parsed.detail +
                     " (recovery: pick a valid .cube file)");
        return nullptr;
    }
    return toJavaString(env, parsed.value->title);
}

// Gyro sync probe (GYRO PHASE 5) ------------------------------------------------
//
// Stateless validation + status estimate for the .gcsv attach flow: opens a
// THROWAWAY Source from the clip's fd (Source::open dup's the fd, so the
// caller's handle is untouched), reads frame 0's sync anchors + the
// container's 35mm-equivalent focal length, parses the .gcsv at gyroPath,
// and runs estimateOffsetFromAnchors. Returns a double array:
//
//   [0] anchored flag (1.0 = Anchored, 0.0 = ManualRequired)
//   [1] offsetMs    (the estimate; 0 when manual-required)
//   [2] errorBoundMs (symmetric bound; 0 when unknown)
//   [3] focalLengthMm (container 35mm-equiv; 0 = absent)
//   [4] sampleCount (gyro samples; 0 when the parse yielded none)
//
// or nullptr on failure with the error state set (the Kotlin layer reads
// nativeLastError()). No handle, no cache, no render-path state touched —
// the screen probes on the attach click, so it is safe from any thread and
// never poisons a render (the nativeLutProbe contract).

// Sidecar .gcsv gravity orientation (owner decision 2026-11-27, ScreenOrientation.h).
// Priority: 1. .gcsv accelerometer gravity (first second), 2. MotionCam screen-orientation code fallback.
// Takes the clip's fd and a prefix (header + first ~1-2 s) of the matching .gcsv text so the caller
// never copies files into GyroStore or depends on the gyro-stabilization feature flag.
// Returns the manual-rotation DELTA (0/90/180/270) turning the clip's metadata fallback rotation into
// what gravity says, or -1 when gravity is not decidable (caller keeps the metadata fallback).
JNIEXPORT jint JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeGcsvGravityDelta(
        JNIEnv* env, jclass, jint fd, jstring gcsvText) {
    if (gcsvText == nullptr) return -1;
    const char* chars = env->GetStringUTFChars(gcsvText, nullptr);
    if (chars == nullptr) return -1;
    const std::string text(chars);
    env->ReleaseStringUTFChars(gcsvText, chars);
    if (text.empty()) return -1;

    auto opened = openClipFd(static_cast<int>(fd));
    if (!opened.isOk()) return -1;
    std::unique_ptr<rawedit::Source> src = std::move(*opened.value);
    const int own = src->frameInfo(0).orientationDeg;
    logOrientationWarning(*src);

    std::istringstream stream(text);
    auto parsed = rawedit::parseGcsv(stream);
    if (!parsed.isOk()) {
        __android_log_print(ANDROID_LOG_WARN, "ritim-orient",
                            "gcsv gravity: log unreadable (%s): keeping metadata fallback %d",
                            parsed.detail.c_str(), own);
        return -1;
    }

    const rawedit::ResolvedOrientation g =
        rawedit::gravityRotationFromImu(*parsed.value, src->sensorOrientationDeg());
    const int delta = rawedit::orientationDeltaFromGravity(own, g);
    if (delta < 0) {
        __android_log_print(ANDROID_LOG_INFO, "ritim-orient",
                            "gcsv gravity: not decidable (flat/front/no-accel): keeping metadata fallback %d",
                            own);
        return -1;
    }
    __android_log_print(ANDROID_LOG_INFO, "ritim-orient",
                        "gcsv gravity: gravity=%d metadataFallback=%d -> manualDelta=%d",
                        g.rotationDeg, own, delta);
    return delta;
}

JNIEXPORT jdoubleArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeGyroSyncProbe(
        JNIEnv* env, jclass, jint fd, jstring gyroPath) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageOpen;
    const char* chars = env->GetStringUTFChars(gyroPath, nullptr);
    if (chars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "gyro: out of memory reading the path (recovery: free memory and retry)");
        return nullptr;
    }
    const std::string path(chars);
    env->ReleaseStringUTFChars(gyroPath, chars);
    if (path.empty()) {
        setError(static_cast<int>(rawedit::ErrorCode::BadHeader), kStageOpen,
                 "gyro: bad header — the path is empty "
                 "(recovery: pick the clip's sidecar .gcsv)");
        return nullptr;
    }

    // 1. Throwaway Source from the dup'd fd: frame 0's anchors + focal.
    auto opened = openClipFd(static_cast<int>(fd));
    if (!opened.isOk()) {
        setError(static_cast<int>(opened.code), kStageOpen,
                 std::string("gyro: ") + rawedit::errorName(opened.code) +
                     " — " + opened.detail +
                     " (recovery: reopen the clip and retry)");
        return nullptr;
    }
    std::unique_ptr<rawedit::Source> src = std::move(*opened.value);
    const rawedit::FrameInfo first = src->frameInfo(0);
    logOrientationWarning(*src);
    const int64_t frame0WallMs = first.recvdMs;
    const int64_t frame0CaptureNs = first.ptsUs * 1000;
    const double focalMm = src->rawMeta().focalLengthMm;

    // 2. Parse the sidecar log.
    auto parsed = rawedit::parseGcsv(path);
    if (!parsed.isOk()) {
        setError(static_cast<int>(parsed.code), kStageOpen,
                 std::string("gyro: ") + rawedit::errorName(parsed.code) +
                     " — " + parsed.detail +
                     " (recovery: pick the clip's sidecar .gcsv)");
        return nullptr;
    }
    const rawedit::ImuData& imu = *parsed.value;
    const int64_t gyroStartWallMs = imu.logStartWallMs;
    const double samples = static_cast<double>(imu.sampleCount());

    // 3. Anchored estimate (ManualRequired — never fabricated — when either
    //    anchor is absent; the UI shows the manual path then).
    const rawedit::SyncEstimate est = rawedit::estimateOffsetFromAnchors(
        frame0WallMs, gyroStartWallMs, frame0CaptureNs,
        kReceiveLagPriorMs, kReceiveLagBoundMs);
    const double out[5] = {
        est.isAnchored() ? 1.0 : 0.0,
        est.model.offsetMs(),
        est.errorBoundMs,
        focalMm,
        samples,
    };
    jdoubleArray result = env->NewDoubleArray(5);
    if (result == nullptr) return nullptr;
    env->SetDoubleArrayRegion(result, 0, 5, out);
    return result;
}

// Container identity probe (IN-13 metadata extraction) --------------------------
//
// STATELESS (the nativeGyroSyncProbe contract): no handle, no cache, no
// render-path state; the fd is dup'd inside Source::open so the caller's
// copy is untouched; safe from any thread (the import flow probes right
// after a copy, off the render path). Opens a throwaway Source and reads
// the container's camera/lens identity keys — the fields no develop or
// export consumer touches, so this probe is their ONLY exposure (the
// mission's "add a native function only if a field is genuinely
// unreachable" rule: every other IN-13 fact reuses an existing seam).
//
// Returns a ContainerIdentityK with the container's own spellings:
//   uniqueCameraModel, deviceModel (deviceSpecificProfile.deviceModel),
//   manufacturer + buildModel (extraData.postProcessSettings.metadata
//   "build.manufacturer"/"build.model"), apertureMm (apertures[0]),
//   focalLengthMm (RawMeta's 35mm-equivalent; 0 = absent) — absent keys
//   arrive as ""/0, and the Kotlin layer maps that to UNKNOWN, never a
//   guess. nullptr = the open itself failed (error state set).

JNIEXPORT jobject JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeContainerIdentity(
        JNIEnv* env, jclass, jint fd) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageOpen;
    auto opened = openClipFd(static_cast<int>(fd));
    if (!opened.isOk()) {
        setError(static_cast<int>(opened.code), kStageOpen,
                 std::string("identity: ") + rawedit::errorName(opened.code) +
                     " — " + opened.detail +
                     " (recovery: reopen the clip and retry)");
        return nullptr;
    }
    std::unique_ptr<rawedit::Source> src = std::move(*opened.value);
    const rawedit::ContainerIdentity& id = src->containerIdentity();

    jclass cls = env->FindClass("com/ritim/ritimcraw/engine/ContainerIdentityK");
    if (cls == nullptr) return nullptr;
    jmethodID ctor = env->GetMethodID(
        cls, "<init>",
        "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;"
        "Ljava/lang/String;DD)V");
    if (ctor == nullptr) return nullptr;
    auto str = [&](const std::string& s) -> jstring {
        return env->NewStringUTF(s.c_str());
    };
    const jstring ucm = str(id.uniqueCameraModel);
    const jstring dm = str(id.deviceModel);
    const jstring man = str(id.manufacturer);
    const jstring bm = str(id.buildModel);
    if (ucm == nullptr || dm == nullptr || man == nullptr || bm == nullptr)
        return nullptr;
    return env->NewObject(
        cls, ctor,
        ucm, dm, man, bm,
        static_cast<jdouble>(id.aperture),
        static_cast<jdouble>(src->rawMeta().focalLengthMm));
}

// GLES capability probe + single-frame demosaic parity (owner request
// 2026-11-12, deliverable C) ---------------------------------------------------
//
// Both are STATELESS probes (the nativeGyroSyncProbe contract): no
// handle, no render-cache state, no session, safe from any thread; any
// fd is dup'd by Source::open so the caller's copy is untouched. The
// device entry point is the debug Measure harness (PreviewMetrics leg 4);
// nothing here changes a render decision on its own — the numbers feed
// BackendGates (engine/RenderBackend.kt) in a later deliverable.
//
// nativeGlesProbe: creates a throwaway GLES context (grafika EglCore
// topology, gles/GlesPipeline.cpp), reads what the device reports,
// releases the context, and returns
//
//   [0] contextOk      1 when the EGL context + pbuffer came up
//   [1] glesMajor      parsed from glGetString(GL_VERSION) (0 = unknown)
//   [2] glesMinor
//   [3] computeOk      ES 3.1+ context with a nonzero dispatch limit
//   [4] floatFboOk     GL_EXT_color_buffer_float advertised
//   [5] maxTextureSize
//
// A device with NO context is an honest report, not an error: the array
// returns with contextOk=0 and the failing EGL step in the error detail
// (read nativeLastError from the same thread). nullptr is reserved for
// JNI-level failure (error state set).

JNIEXPORT jdoubleArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeGlesProbe(
        JNIEnv* env, jclass) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageOpen;
    std::string detail;
    const gles::Capabilities caps = gles::probeCapabilities(&detail);
    if (!caps.contextOk) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                 "gles probe: no context at " + detail +
                     " (recovery: the CPU render path stays the default)");
    }
    const double out[6] = {
        caps.contextOk ? 1.0 : 0.0,
        static_cast<double>(caps.glesMajor),
        static_cast<double>(caps.glesMinor),
        caps.computeOk ? 1.0 : 0.0,
        caps.floatFboOk ? 1.0 : 0.0,
        static_cast<double>(caps.maxTextureSize),
    };
    jdoubleArray result = env->NewDoubleArray(6);
    if (result == nullptr) return nullptr;
    env->SetDoubleArrayRegion(result, 0, 6, out);
    return result;
}

// nativeGlesInfo (WP 0.3, DeviceCapabilityProfile): the SAME throwaway
// probe as nativeGlesProbe (one context, read, release), returned as a
// String[14] so the vendor/renderer/version/extension strings travel too.
// nativeGlesProbe itself is untouched (its 6-double contract stays):
//
//   [0] contextOk "1"/"0"   [1] glesMajor   [2] glesMinor
//   [3] computeOk "1"/"0"   [4] floatFboOk "1"/"0"   [5] maxTextureSize
//   [6] GL_VENDOR   [7] GL_RENDERER   [8] GL_VERSION
//   [9] GL_EXTENSIONS   [10] EGL_EXTENSIONS
//   [11] GL_EXT_color_buffer_half_float "1"/"0"
//   [12] EGL_ANDROID_get_native_client_buffer "1"/"0"
//   [13] EGL_ANDROID_recordable "1"/"0"
//
// contextOk=0 is an honest report (failing EGL step in nativeLastError);
// nullptr only on a JNI-level failure. Stateless, safe from any thread.

JNIEXPORT jobjectArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeGlesInfo(
        JNIEnv* env, jclass) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageOpen;
    std::string detail;
    const gles::Capabilities caps = gles::probeCapabilities(&detail);
    if (!caps.contextOk) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                 "gles info: no context at " + detail +
                     " (recovery: the CPU render path stays the default)");
    }
    const auto flag = [](bool b) { return std::string(b ? "1" : "0"); };
    const std::string values[14] = {
        flag(caps.contextOk),
        std::to_string(caps.glesMajor),
        std::to_string(caps.glesMinor),
        flag(caps.computeOk),
        flag(caps.floatFboOk),
        std::to_string(caps.maxTextureSize),
        caps.vendor,
        caps.renderer,
        caps.version,
        caps.extensions,
        caps.eglExtensions,
        flag(caps.halfFloatFboOk),
        flag(caps.nativeClientBufferOk),
        flag(caps.recordableOk),
    };
    jclass stringClass = env->FindClass("java/lang/String");
    if (stringClass == nullptr) return nullptr;
    jobjectArray result = env->NewObjectArray(14, stringClass, nullptr);
    if (result == nullptr) return nullptr;
    for (int i = 0; i < 14; ++i) {
        jstring js = env->NewStringUTF(values[i].c_str());
        if (js == nullptr) return nullptr;
        env->SetObjectArrayElement(result, i, js);
        env->DeleteLocalRef(js);
    }
    return result;
}

// nativeGlesParity: opens the clip behind [fd], decodes frame 0, and runs
// the CALLER-PROVIDED GLSL ES 3.10 compute source [computeSource] — the
// Kotlin single source of truth (GlesShaderSources.DEMOSAIC_COMPUTE; the
// device compiles the exact text the host validator checked) — on a
// throwaway GLES 3.1 context, against rawedit::developLinear: the DNG
// path's own reference, on the same frame. Returns
//
//   [0] ran           1 when the GPU pass produced real numbers
//   [1] maxDiffLsb    largest |gpu - cpu| in 16-bit LSB units
//   [2] mismatchCount samples whose 16-bit outputs differ
//   [3] samples       w * h * 3
//
// ran=0: a GPU stage failed (EGL, compile, dispatch, map) — the error
// detail carries the step or the compile log (nativeLastError). nullptr:
// clip-level failure (open/decode; error state set). The PASS VERDICT is
// Kotlin's (GpuParityRules) — this reports the raw numbers only, never a
// claim. Runtime behavior is device-test-pending: no phone has run it.

JNIEXPORT jdoubleArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeGlesParity(
        JNIEnv* env, jclass, jint fd, jstring computeSource) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageOpen;
    const char* chars = env->GetStringUTFChars(computeSource, nullptr);
    if (chars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "gles parity: out of memory reading the shader source "
                 "(recovery: free memory and retry)");
        return nullptr;
    }
    const std::string source(chars);
    env->ReleaseStringUTFChars(computeSource, chars);

    auto opened = openClipFd(static_cast<int>(fd));
    if (!opened.isOk()) {
        setError(static_cast<int>(opened.code), kStageOpen,
                 std::string("gles parity: ") + rawedit::errorName(opened.code) +
                     " — " + opened.detail +
                     " (recovery: reopen the clip and retry)");
        return nullptr;
    }
    std::unique_ptr<rawedit::Source> src = std::move(*opened.value);
    const rawedit::FrameInfo info = src->frameInfo(0);
    auto frame = src->readFrame(0);
    if (!frame.isOk()) {
        setError(static_cast<int>(frame.code), kStageFrameRead,
                 std::string("gles parity: frame 0 decode — ") +
                     rawedit::errorName(frame.code) + " — " + frame.detail +
                     " (recovery: reopen the clip and retry)");
        return nullptr;
    }
    const gles::ParityReport rep =
        gles::demosaicParity(source, *frame.value, info, src->rawMeta());
    if (!rep.ran) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 "gles parity: " + rep.detail +
                     " (recovery: the CPU render path stays the default)");
    }
    const double out[4] = {
        rep.ran ? 1.0 : 0.0,
        static_cast<double>(rep.maxDiffLsb),
        static_cast<double>(rep.mismatchCount),
        static_cast<double>(rep.samples),
    };
    jdoubleArray result = env->NewDoubleArray(4);
    if (result == nullptr) return nullptr;
    env->SetDoubleArrayRegion(result, 0, 4, out);
    return result;
}

// nativeGlesFragmentParity (deliverable D): the FRAGMENT develop parity —
// the first REAL GPU render path. Opens the clip behind [fd] (dup'd),
// decodes frame 0, and runs the CALLER-PROVIDED four-shader fragment chain
// (the Kotlin single source of truth: FULLSCREEN_VERTEX,
// FULLSCREEN_VERTEX_310, DEVELOP_FRAGMENT, STORE_FRAGMENT — the device
// compiles the exact text the host validator checked):
//
//   GL_R16UI CFA texture -> fused develop fragment pass (stages 1+2+3+4+5
//   behind uniform gates: uHasProfile=0, uExposure=1.0, uOetf=0) into an
//   RGBA32F attachment (EXT_color_buffer_float, gated in-context) -> store
//   fragment pass -> SSBO -> glMapBufferRange (never glReadPixels) ->
//   clamp + uint16 quantize exactly like the developLinear tail.
//
// [caseIndex] selects the parity case (gles/GlesPipeline.h documents all
// three):
//   0 — the developLinear shape (uHasShading=0, uHr=0): the reference is
//       rawedit::developLinear itself, same frame, byte-honest regardless
//       of the clip's real metadata (the Measure leg keeps this case).
//   1 — the DEFAULT grade's real stage list (uHasShading = the clip's
//       map-present gate with the real 4-plane map uploaded, uHr=1 with
//       uHrGain = meta.wbGains with the >0 guard): the reference is
//       computed C++-side from the exported rawedit primitives.
//   2 — the TONEMAP sweep (stage 23): uTonemap runs modes 1 (ACES) through
//       5 (AgX Base), one develop+store+readback pass per mode; each
//       mode's reference is rawedit::developCpu itself with a default
//       Grade (tonemap=mode only) and an identity-matrices meta copy, so
//       the reference is the real exported stage list (1+2+3+4+5+23).
//       The report carries the WORST case across the five modes and
//       samples = 5 * w * h * 3.
// Returns
//
//   [0] ran           1 when the GPU pass produced real numbers
//   [1] maxDiffLsb    largest |gpu - cpu| in 16-bit LSB units
//   [2] mismatchCount samples whose 16-bit outputs differ
//   [3] samples       w * h * 3
//
// ran=0: a GPU stage failed (EGL, extension gate, compile, link, FBO
// completeness, draw, map) — the error detail names it (nativeLastError).
// nullptr: clip-level failure (open/decode; error state set). The PASS
// VERDICT is Kotlin's (GpuParityRules) — raw numbers only, never a
// claim. The fragment path needs NO compute (contextOk + floatFboOk
// gates it, not computeOk). Device-test-pending: no phone has run it.
//
// A5 step 1 (owner request 2026-11-23, guide A5): the TWO doors below
// share one body (fragmentParityBody — the exportFrameBody precedent).
// The 4-double plain door is byte-identical to its pre-extraction shape;
// the NEW string door nativeGlesFragmentParityDiag returns the same run's
// diagnosis (the ParityDiag histograms gles/ParityDiag.h shapes) as text.
// The 4-value array contract does NOT grow a field: GlesParityResult's
// require(size == 4) is a deliberately loud contract and the diagnosis
// rides its own door instead (guide A5: instrumentation only, no verdict
// or gate change on this path).

// The shared fragment-parity body: the four shader-string reads, the
// clip open, frame 0's info+decode, the developFragmentParity call and
// the !rep.ran setError path. Returns nothing (error state set) on any
// clip-level/JNI failure — same error stages, same message strings, same
// doubles for the plain door as before the extraction (T-qt-02: the
// extraction is mechanical only; any error-text drift is contract drift
// and fails the GpuParityTest-pinned seam).
static std::optional<gles::ParityReport> fragmentParityBody(
        JNIEnv* env, jint fd, jstring vertexSource, jstring vertex310Source,
        jstring fragmentSource, jstring storeFragmentSource, jint caseIndex) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageOpen;

    // Read the four shader sources (each GetStringUTFChars pair follows the
    // nativeGlesParity pattern; a null return is the JNI OOM path).
    const char* v300Chars = env->GetStringUTFChars(vertexSource, nullptr);
    if (v300Chars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "gles fragment parity: out of memory reading the vertex source "
                 "(recovery: free memory and retry)");
        return std::nullopt;
    }
    const std::string v300(v300Chars);
    env->ReleaseStringUTFChars(vertexSource, v300Chars);

    const char* v310Chars = env->GetStringUTFChars(vertex310Source, nullptr);
    if (v310Chars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "gles fragment parity: out of memory reading the 310 vertex source "
                 "(recovery: free memory and retry)");
        return std::nullopt;
    }
    const std::string v310(v310Chars);
    env->ReleaseStringUTFChars(vertex310Source, v310Chars);

    const char* fragChars = env->GetStringUTFChars(fragmentSource, nullptr);
    if (fragChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "gles fragment parity: out of memory reading the develop source "
                 "(recovery: free memory and retry)");
        return std::nullopt;
    }
    const std::string frag(fragChars);
    env->ReleaseStringUTFChars(fragmentSource, fragChars);

    const char* storeChars = env->GetStringUTFChars(storeFragmentSource, nullptr);
    if (storeChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "gles fragment parity: out of memory reading the store source "
                 "(recovery: free memory and retry)");
        return std::nullopt;
    }
    const std::string store(storeChars);
    env->ReleaseStringUTFChars(storeFragmentSource, storeChars);

    auto opened = openClipFd(static_cast<int>(fd));
    if (!opened.isOk()) {
        setError(static_cast<int>(opened.code), kStageOpen,
                 std::string("gles fragment parity: ") + rawedit::errorName(opened.code) +
                     " — " + opened.detail +
                     " (recovery: reopen the clip and retry)");
        return std::nullopt;
    }
    std::unique_ptr<rawedit::Source> src = std::move(*opened.value);
    const rawedit::FrameInfo info = src->frameInfo(0);
    auto frame = src->readFrame(0);
    if (!frame.isOk()) {
        setError(static_cast<int>(frame.code), kStageFrameRead,
                 std::string("gles fragment parity: frame 0 decode — ") +
                     rawedit::errorName(frame.code) + " — " + frame.detail +
                     " (recovery: reopen the clip and retry)");
        return std::nullopt;
    }
    const gles::ParityReport rep =
        gles::developFragmentParity(v300, v310, frag, store, caseIndex,
                                     *frame.value, info, src->rawMeta());
    if (!rep.ran) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 "gles fragment parity: " + rep.detail +
                     " (recovery: the CPU render path stays the default)");
    }
    return rep;
}

// The plain door (deliverable D): a thin formatter over the shared body —
// the returned doubles and every error stage/string are byte-identical
// to the pre-extraction shape (see the shared-body comment above).
JNIEXPORT jdoubleArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeGlesFragmentParity(
        JNIEnv* env, jclass, jint fd, jstring vertexSource, jstring vertex310Source,
        jstring fragmentSource, jstring storeFragmentSource, jint caseIndex) {
    const std::optional<gles::ParityReport> rep =
        fragmentParityBody(env, fd, vertexSource, vertex310Source,
                           fragmentSource, storeFragmentSource, caseIndex);
    if (!rep.has_value()) return nullptr;
    const double out[4] = {
        rep->ran ? 1.0 : 0.0,
        static_cast<double>(rep->maxDiffLsb),
        static_cast<double>(rep->mismatchCount),
        static_cast<double>(rep->samples),
    };
    jdoubleArray result = env->NewDoubleArray(4);
    if (result == nullptr) return nullptr;
    env->SetDoubleArrayRegion(result, 0, 4, out);
    return result;
}

// The diagnosis door (A5 step 1, owner request 2026-11-23, guide A5):
// the SAME shared body as the plain door (its own one-shot EGL context —
// a second full-frame parity pass, exactly what makes it a separate door
// rather than a widened array), formatted as TEXT for the debug Measure
// block: the diagHeaderLine (the plain door's four numbers as one line)
// plus, when the run produced real numbers, the ParityDiag histograms
// (value / boundary / mag+ch). A !ran result returns the header line
// only — the setError detail already named the failing step through
// nativeLastError, the Kotlin leg logs it beside the block. nullptr on
// the body's clip-level/JNI failures (error state set, same as the plain
// door). No new logging, no verdict: the owner reads the histograms and
// decides (guide A5 step 2). Device-test-pending: no phone has run it.
JNIEXPORT jstring JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeGlesFragmentParityDiag(
        JNIEnv* env, jclass, jint fd, jstring vertexSource, jstring vertex310Source,
        jstring fragmentSource, jstring storeFragmentSource, jint caseIndex) {
    const std::optional<gles::ParityReport> rep =
        fragmentParityBody(env, fd, vertexSource, vertex310Source,
                           fragmentSource, storeFragmentSource, caseIndex);
    if (!rep.has_value()) return nullptr;
    std::string text = gles::diagHeaderLine(
        rep->ran, rep->maxDiffLsb, rep->mismatchCount, rep->samples);
    if (rep->ran) {
        text += "\n";
        text += gles::formatParityDiag(rep->diag);
    }
    return env->NewStringUTF(text.c_str());  // null on the JNI OOM path (the existing convention)
}

// MP4 export pipeline ----------------------------------------------------------
//
// The exporter opens a session with nativePreviewOpen (same handle registry,
// same [handle, frameCount, w, h, cfa, orient] contract) and then calls
// nativeExportFrameParcel per frame: full-res developCpu (NO thumbnail
// downscale) -> linearToRec709 -> clamp [0,1] -> quantize 8-bit RGB888.
// The clamp is inherent to 8-bit quantization (linearToRec709 itself is
// unclamped); values above 1.0 clip at 255, below 0 at 0. A 4K frame is
// ~25 MB of RGB — acceptable for the CPU reference path (a GPU path lands
// later). PTS comes from nativeFramePtsUs; audio description from
// nativeAudioInfo, samples from nativeReadAudio (all existing entry points
// except the two new ones below).
//
// The grade parcel crossing (commit a + b): the per-frame SCALAR grade set
// crosses as ONE flat FloatArray. The ONE front door is
// nativeExportFrameParcel (decodes the parcel ONCE into
// gles::DevelopGrade, folds it onto rawedit::Grade via the GENERATED
// applyGradeToRawedit, sets lutStrength from its own flat param — the LUT
// binding group is deliberately not parcel fields). The temporal pair
// rides the parcel like every other scalar and dies at temporalMergedCfa
// below, exactly as the flat path's jboolean/jfloat pair always did. The
// flat nativeExportFrame door died with commit (b) — its Kotlin decl is
// gone, so no caller can reach this body with per-field params.

// The shared export body: everything except the grade's arrival shape.
// grade is the job's grade snapshot (lutStrength already folded in);
// the LUT binding and stabilization params are per-job/plan data that
// stay flat. [chain] (F1-6) is the decoded v2 node chain — null = the
// LEGACY fast path, bit-identical; a NODES/DRT grade's chain runs
// applyV2ChainCpu after the warp. Returns nullptr (error state set) on
// any failure.
// [working] (WP 5.2, docs/PROJECT_GRADE.md): false = the RGB888 door
// above, byte-identical; true = the WORKING-FRAME door — the same develop,
// warp and clip chain, but the output transform is SKIPPED (the chain must
// not carry the OpenDRT output) and the frame returns as the 16-bit
// DWG/DI working codes (rawedit/ProjectStage.h) in a jshortArray, for the
// timeline's project stage to apply the single output transform after the
// composite.
jarray exportFrameBody(JNIEnv* env, jlong handle, jint frameIndex,
                           const rawedit::Grade& grade,
                           const gles::NodeChainDecoded* chain,
                           jstring lutPath,
                           jstring gyroPath, jint stabMode, jfloat stabStrength,
                           jfloat stabZoomLimit, jfloat stabFocalMm, jfloat stabTrimMs,
                           jint lutRole, jint lutInGamut, jint lutInTransfer,
                           jint lutOutGamut, jint lutOutTransfer,
                           const rawedit::RawLevelsOverride& rawLevels,
                           bool working = false,
                           int dcpHandle = 0, int dcpFlags = 0) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageFrameRead;
    // 0. Resolve the stage-24 LUT first (COL-07): a parse failure fails the
    // export frame with the lut error instead of a frame-read error.
    const rawedit::Lut* lut = nullptr;
    if (!resolveLut(env, lutPath, &lut)) return nullptr;
    // 0a. Resolve the managed binding (2026-11-13): all five -1 = the
    //     legacy stage-24 pair, byte-identical.
    const rawedit::CompiledLutBinding* binding = nullptr;
    resolveBinding(lut, lutRole, lutInGamut, lutInTransfer,
                   lutOutGamut, lutOutTransfer, &binding);
    rawedit::Source* s = sourceFor(handle);
    if (!s) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 gLastError);
        return nullptr;
    }
    try {
        // 0b. Resolve the gyro stabilization input (gyro Phase 5): the
        //     Kotlin exporter passes the clip's gyro path when stabilization
        //     is on (export is NEVER tier-gated — the temporal NR
        //     precedent: export always applies at full quality); a .gcsv
        //     parse failure fails the frame; a null path warps nothing.
        //     The export handle's OWN Entry carries its plan cache (the
        //     2026-11-13 perf fix): sequential export frames hit it after
        //     the first frame.
        Entry& e = gEntries[handle - 1];
        const StabResolution stab =
            resolveStabilization(env, gyroPath, stabMode, stabStrength,
                                 stabZoomLimit, stabFocalMm, stabTrimMs,
                                 s, frameIndex, &e.stabPlan,
                                 /*asyncRefine=*/false, &e.imageStab);
        if (!stab.ok) return nullptr;

        // Sub-stage timing (commit (d)): one steady_clock read at each of
        // the six boundaries, collected only when the debug gate is on.
        // Release builds pay one relaxed atomic load per boundary and
        // nothing else (the gStabDebugLog pattern). The slots are read by
        // nativeExportFrameTimingMs on this same thread right after a
        // SUCCESSFUL call; a failure return leaves the previous frame's
        // numbers, which the Kotlin side never reads on a failed frame.
        const bool timing = gExportTiming.load(std::memory_order_relaxed);
        using SteadyClock = std::chrono::steady_clock;
        SteadyClock::time_point tDecode0{}, tTemporal0{}, tDevelop0{},
            tWarp0{}, tOetf0{}, tCopy0{};
        if (timing) tDecode0 = SteadyClock::now();

        // 1. Frame read — through the ring, like the preview paths (sequential
        //    export amortizes to ~1 decode per frame with temporal NR on).
        const CfaBuffer center = loadRingFrame(*s, e, frameIndex);
        if (center == nullptr) return nullptr; // decode failed (error set)
        const rawedit::FrameInfo info = s->frameInfo(static_cast<size_t>(frameIndex));
        const rawedit::RawMeta& meta = s->rawMeta();
        if (timing) {
            tTemporal0 = SteadyClock::now();
            gExportFrameTiming.decodeMs = elapsedMs(tDecode0, tTemporal0);
        }

        // 2. Temporal NR on the CFA (pristine buffer back when off).
        const CfaBuffer cfa = temporalMergedCfa(
            *s, e, frameIndex, center, info,
            grade.temporalNr, grade.temporalStrength);
        if (cfa == nullptr) return nullptr; // neighbor decode failed
        if (timing) {
            tDevelop0 = SteadyClock::now();
            gExportFrameTiming.temporalMs = elapsedMs(tTemporal0, tDevelop0);
        }

        // 3. Full-res develop with the job's grade snapshot (core/Develop.h).
        //    D1: the RAW Levels override rides developCpu's appended last
        //    parameter — an empty override keeps the stage-1 resolution
        //    bit-identical to the pre-D1 export.
        gLastErrorStage = kStageDevelop;
        auto dcpParams = gles::DcpRegistry::resolve(
            dcpHandle, dcpFlags, meta, grade.asShot, grade.tempK, grade.tint);
        rawedit::Grade effectiveGrade = grade;
        effectiveGrade.dcp = dcpParams.get();
        rawedit::ImageF img = rawedit::developCpu(cfa->data(), info, meta, effectiveGrade,
                                                  lut, binding, rawLevels);
        if (img.w == 0 || img.h == 0 || img.rgb.empty()) {
            setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                     "develop: unsupported — the frame is too small to develop "
                     "(recovery: re-import the clip)");
            return nullptr;
        }
        if (timing) {
            tWarp0 = SteadyClock::now();
            gExportFrameTiming.developMs = elapsedMs(tDevelop0, tWarp0);
        }

        // 3b. Full-res gyro warp on the STORED-ORIENTATION buffer (gyro
        //     Phase 5): measured 44.9832 ms/frame at 3840x2160 (commit b's
        //     warpFrame doctest) on top of the existing export frame time —
        //     acceptable for the offline CPU reference path (a GPU warp is
        //     the N4 follow-up). The upright rotation happens in Kotlin
        //     AFTER this return (RotationState.rotateRgb888), so warping
        //     the non-rotated buffer composes with it exactly like the
        //     preview path's pre-rotation placement. maxDim 0 = full res:
        //     the debug log line fires per export frame (settle-class).
        applyStabilization(stab.input, img, /*maxDim=*/0);
        if (timing) {
            tOetf0 = SteadyClock::now();
            gExportFrameTiming.warpMs = elapsedMs(tWarp0, tOetf0);
        }

        // 3a. Color model v2 (F1-6): the node chain + the OpenDRT output,
        //     AFTER the warp (plan §3.2 stage 6 — the GPU chain's slot
        //     order composed against the CPU's own warp). Null chain = the
        //     legacy fast path, nothing runs (K2: bit-identical).
        bool drtOutput = false;
        if (!applyV2ChainCpu(chain, img, &drtOutput)) {
            setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                     "develop: the v2 node chain exceeds the N1 limits "
                     "(recovery: cap the chain at 8 nodes)");
            return nullptr;
        }

        if (working) {
            // WP 5.2: the working frame — no output transform here (the
            // project stage applies the ONE output after the composite).
            if (drtOutput) {
                setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                         "develop: a working-space frame cannot carry the OpenDRT output "
                         "(recovery: encode the clip chain with the legacy output mode)");
                return nullptr;
            }
            const jsize wn = static_cast<jsize>(img.w) * static_cast<jsize>(img.h) * 3;
            std::vector<uint16_t> codes(static_cast<size_t>(wn));
            rawedit::packWorkingDi16(img, codes.data());
            jshortArray warr = env->NewShortArray(wn);
            if (warr == nullptr) return nullptr;
            env->SetShortArrayRegion(warr, 0, wn, reinterpret_cast<const jshort*>(codes.data()));
            return warr;
        }

        // 3. linearToRec709 -> clamp -> 8-bit RGB888, row-major, 3 bytes
        //    per pixel, NOT rotated here: the Kotlin exporter rotates the
        //    pixels upright (RotationState.rotateRgb888) before crop/YUV,
        //    so the muxer's orientation hint stays 0 — the pixels are
        //    already upright. (F1-6: the OpenDRT output is display-CODED
        //    already — the bridge SKIPS the OETF there, plan §3.4; the
        //    clamp stays, it is the 8-bit quantization's own.)
        const jsize w = static_cast<jsize>(img.w);
        const jsize h = static_cast<jsize>(img.h);
        const jsize n = w * h * 3;
        std::vector<jbyte> out(static_cast<size_t>(n));
        for (jsize i = 0; i < w * h; ++i) {
            const float r = drtOutput ? img.rgb[static_cast<size_t>(i) * 3 + 0]
                                      : rawedit::linearToRec709(img.rgb[static_cast<size_t>(i) * 3 + 0]);
            const float g = drtOutput ? img.rgb[static_cast<size_t>(i) * 3 + 1]
                                      : rawedit::linearToRec709(img.rgb[static_cast<size_t>(i) * 3 + 1]);
            const float b = drtOutput ? img.rgb[static_cast<size_t>(i) * 3 + 2]
                                      : rawedit::linearToRec709(img.rgb[static_cast<size_t>(i) * 3 + 2]);
            out[static_cast<size_t>(i) * 3 + 0] = static_cast<jbyte>(toByte(r));
            out[static_cast<size_t>(i) * 3 + 1] = static_cast<jbyte>(toByte(g));
            out[static_cast<size_t>(i) * 3 + 2] = static_cast<jbyte>(toByte(b));
        }
        if (timing) {
            tCopy0 = SteadyClock::now();
            gExportFrameTiming.oetfPackMs = elapsedMs(tOetf0, tCopy0);
        }
        jbyteArray arr = env->NewByteArray(n);
        if (arr == nullptr) return nullptr;
        env->SetByteArrayRegion(arr, 0, n, out.data());
        if (timing) {
            gExportFrameTiming.jniCopyMs = elapsedMs(tCopy0, SteadyClock::now());
        }
        return arr;
    } catch (const std::bad_alloc&) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 "develop: out of memory decoding the frame "
                 "(recovery: free memory and retry)");
        return nullptr;
    } catch (const std::exception& e) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 std::string("develop: ") + e.what() + " (recovery: reopen the clip)");
        return nullptr;
    }
}

// Decodes the grade parcel (one flat FloatArray, SLOT_COUNT floats) into
// [out]. Returns false with the honest message in [error] on any refusal
// (unknown length, non-finite value, boolean outside strict 0/1) — the
// caller rides setError; no exception ever crosses the boundary.
bool readGradeParcel(JNIEnv* env, jfloatArray parcel, gles::DevelopGrade* out,
                     std::string* error) {
    const jsize len = parcel == nullptr ? 0 : env->GetArrayLength(parcel);
    float buf[gles::kGradeParcelSlotCount];
    if (len == gles::kGradeParcelSlotCount) {
        env->GetFloatArrayRegion(parcel, 0, len, buf);
    }
    return gles::decodeGradeParcel(buf, len, out, error);
}

// .cube LUT export (E7 core + G5 wiring) ---------------------------------------
//
// Bakes the CURRENT grade's color chain into an n x n x n .cube and returns
// the file's bytes — the stateless shape of nativeLutProbe (no handle, no
// CFA, no render cache; the thread-local gLut/gBinding caches are reused
// verbatim, so a cube export after a render with the same stage-24 LUT is a
// cache hit). The WRITE is the Kotlin adapter's (SAF): this door only
// produces bytes, so a failed save leaves no partial file.
//
// The bake itself is rawedit::exportGradeCube (core/include/rawedit/CubeExport.h
// — E7). WHAT IS BAKED: the legacy tone stages 9-20 (applyToneColorStagesCpu,
// the same code developCpu runs), the v2 node chain (applyNodes over the
// wire's decoded GradeNodes), and the output the WIRE declares: outputMode 0 =
// the legacy tonemap+LUT pair (applyManagedLutStage with this door's
// lutPath/binding), outputMode 1 = the OpenDRT transform (the wire's tail
// block). NOT carried (the bake zeroes them): denoise, sharpening, geometry —
// a 3D LUT cannot represent spatial work, stated in the UI note.
//
// INPUT SPACE: inputMode 0 = scene-referred LINEAR Rec.709 (the default, the
// space developCpu hands stage 9 — the E7 owner decision), 1 = display-encoded
// Rec.709 (CubeExportInput::Rec709Code, the video convention for consumers
// that expect it).
JNIEXPORT jbyteArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeExportGradeCube(
        JNIEnv* env, jclass,
        jfloatArray gradeParcel,
        jint n, jint inputMode,
        jfloatArray chainWire,
        jstring lutPath, jfloat lutStrength,
        jint lutRole, jint lutInGamut, jint lutInTransfer,
        jint lutOutGamut, jint lutOutTransfer,
        jstring title) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageDevelop;
    // 1. The grade parcel — the same decode + fold as nativeExportFrameParcel
    //    (a refusal fails the export honestly, never a silent neutral bake).
    gles::DevelopGrade decoded;
    std::string parcelError;
    if (!readGradeParcel(env, gradeParcel, &decoded, &parcelError)) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 parcelError);
        return nullptr;
    }
    rawedit::Grade grade;
    gles::applyGradeToRawedit(decoded, &grade);
    grade.lutStrength = lutStrength;
    // 2. The v2 chain — null = the legacy fast path (a v1 grade's cube);
    //    a decode failure refuses (the honest error, the same door as ever).
    std::unique_ptr<gles::NodeChainDecoded> chain;
    if (!v2ChainFor(env, chainWire, &chain)) return nullptr;
    // 3. The stage-24 LUT + binding (only the legacy output reads them; the
    //    resolveLut/resolveBinding pair IS the render's own cache seam).
    const rawedit::Lut* lut = nullptr;
    if (!resolveLut(env, lutPath, &lut)) return nullptr;
    const rawedit::CompiledLutBinding* binding = nullptr;
    resolveBinding(lut, lutRole, lutInGamut, lutInTransfer,
                   lutOutGamut, lutOutTransfer, &binding);
    // 4. The spec: the core's own struct, fed from the decoded pieces.
    rawedit::CubeExportSpec spec;
    spec.grade = grade;
    spec.input = inputMode == 1 ? rawedit::CubeExportInput::Rec709Code
                                : rawedit::CubeExportInput::Rec709Linear;
    spec.output = (chain != nullptr && chain->outputMode == 1)
        ? rawedit::CubeExportOutput::OpenDrt
        : rawedit::CubeExportOutput::LegacyTonemapLut;
    spec.lut = lut;
    spec.binding = binding;
    if (spec.output == rawedit::CubeExportOutput::OpenDrt) {
        spec.drt.look = chain->drtLook;
        spec.drt.tonescale = chain->drtTonescale;
        spec.drt.cwp = chain->drtCwp;
        spec.drt.cwpLimit = chain->drtCwpLimit;
        spec.drt.grey = chain->drtGrey;
        spec.drt.display = chain->drtDisplay == 2 ? rawedit::OpenDrtDisplay::Hlg1000
            : chain->drtDisplay == 3 ? rawedit::OpenDrtDisplay::Pq1000
            : chain->drtDisplay == 1 ? rawedit::OpenDrtDisplay::SdrRec1886
            : rawedit::OpenDrtDisplay::SdrSrgb22;
    }
    if (title != nullptr) {
        const char* chars = env->GetStringUTFChars(title, nullptr);
        if (chars != nullptr) {
            spec.title = chars;
            env->ReleaseStringUTFChars(title, chars);
        }
    }
    // 5. Bake + render. An EMPTY text is the bake's own honest refusal
    //    (an invalid grid, a chain past the N1 caps — bakeGradeCube
    //    returns n = 0), surfaced with the recovery message; never a
    //    silent empty file.
    std::string text = rawedit::exportGradeCube(spec, n);
    if (text.empty()) {
        char buf[96];
        std::snprintf(buf, sizeof(buf),
                      "cube export: the bake refused (grid %d) "
                      "(recovery: pick the 33 or 65 grid, cap the chain at 8 nodes)",
                      static_cast<int>(n));
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 std::string(buf));
        return nullptr;
    }
    // 6. The bytes out (the whole .cube is ASCII; one copy at the seam).
    jbyteArray out = env->NewByteArray(static_cast<jsize>(text.size()));
    if (out == nullptr) return nullptr; // OOM pending exception propagates
    if (!text.empty()) {
        env->SetByteArrayRegion(out, 0, static_cast<jsize>(text.size()),
                                reinterpret_cast<const jbyte*>(text.data()));
    }
    return out;
}

// The CPU export's frame develop (GRADE PARCEL, commit a + b): the 29
// scalar grade fields as ONE flat FloatArray. 16 parameters: handle,
// frameIndex, gradeParcel + lutPath, lutStrength + the six stabilization
// plan values + the five LUT-binding ordinals. The decode is ONCE per
// call; a refusal fails the frame honestly (setError + nullptr), never a
// silent misread. Commit (b): the CPU export rides THIS door — the flat
// nativeExportFrame died with its Kotlin decl.
// F1-6 APPENDS the chain wire: [chainWire] (null = the legacy fast path,
// bit-identical; the v2 nodes/DRT grade's wire) — the same append-only
// widening A1/A2/A3 rode on the preview render door.
JNIEXPORT jbyteArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeExportFrameParcel(
        JNIEnv* env, jclass, jlong handle, jint frameIndex,
        jfloatArray gradeParcel,
        jstring lutPath, jfloat lutStrength,
        jstring gyroPath, jint stabMode, jfloat stabStrength,
        jfloat stabZoomLimit, jfloat stabFocalMm, jfloat stabTrimMs,
        jint lutRole, jint lutInGamut, jint lutInTransfer,
        jint lutOutGamut, jint lutOutTransfer,
        jfloatArray chainWire) {
    gles::DevelopGrade decoded;
    std::string parcelError;
    if (!readGradeParcel(env, gradeParcel, &decoded, &parcelError)) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageFrameRead,
                 parcelError);
        return nullptr;
    }
    std::unique_ptr<gles::NodeChainDecoded> chain;
    if (!v2ChainFor(env, chainWire, &chain)) return nullptr;
    rawedit::Grade grade;
    gles::applyGradeToRawedit(decoded, &grade);
    grade.lutStrength = lutStrength;
    return static_cast<jbyteArray>(exportFrameBody(env, handle, frameIndex, grade, chain.get(),
                           lutPath, gyroPath, stabMode, stabStrength,
                           stabZoomLimit, stabFocalMm, stabTrimMs,
                           lutRole, lutInGamut, lutInTransfer,
                           lutOutGamut, lutOutTransfer,
                           rawLevelsFromParcel(decoded), /*working=*/false,
                           decoded.dcpHandle, decoded.dcpFlags));
}

// WP 5.2 (docs/PROJECT_GRADE.md): the WORKING-FRAME twin of
// nativeExportFrameParcel — same parameters, same develop / warp / clip
// chain, NO output transform; returns the 16-bit DWG/DI working codes
// (w * h * 3 shorts, row-major, NOT rotated). The chain wire must carry the
// legacy output mode (the Kotlin side strips the clip's OpenDRT: the
// project stage owns the single output). Null on failure (error state set).
JNIEXPORT jshortArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeExportFrameWorkingParcel(
        JNIEnv* env, jclass, jlong handle, jint frameIndex,
        jfloatArray gradeParcel,
        jstring lutPath, jfloat lutStrength,
        jstring gyroPath, jint stabMode, jfloat stabStrength,
        jfloat stabZoomLimit, jfloat stabFocalMm, jfloat stabTrimMs,
        jint lutRole, jint lutInGamut, jint lutInTransfer,
        jint lutOutGamut, jint lutOutTransfer,
        jfloatArray chainWire) {
    gles::DevelopGrade decoded;
    std::string parcelError;
    if (!readGradeParcel(env, gradeParcel, &decoded, &parcelError)) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageFrameRead,
                 parcelError);
        return nullptr;
    }
    std::unique_ptr<gles::NodeChainDecoded> chain;
    if (!v2ChainFor(env, chainWire, &chain)) return nullptr;
    rawedit::Grade grade;
    gles::applyGradeToRawedit(decoded, &grade);
    grade.lutStrength = lutStrength;
    return static_cast<jshortArray>(exportFrameBody(env, handle, frameIndex, grade, chain.get(),
                           lutPath, gyroPath, stabMode, stabStrength,
                           stabZoomLimit, stabFocalMm, stabTrimMs,
                           lutRole, lutInGamut, lutInTransfer,
                           lutOutGamut, lutOutTransfer,
                           rawLevelsFromParcel(decoded), /*working=*/true,
                           decoded.dcpHandle, decoded.dcpFlags));
}

// WP 6.3 (docs/FILM_STAGE.md): film tables loaded from a user-imported pack
// (FilmPackStore -> FilmLut3D.halfBuffer, D13: never bundled). A handle is
// an opaque id; the export frees it when the run ends. 0 = no table.
namespace {
std::mutex gFilmLutMutex;
std::unordered_map<jlong, std::unique_ptr<rawedit::FilmLut>> gFilmLuts;
jlong gNextFilmLut = 1;

const rawedit::FilmLut* filmLutFor(jlong handle) {
    if (handle == 0) return nullptr;
    std::lock_guard<std::mutex> lock(gFilmLutMutex);
    auto it = gFilmLuts.find(handle);
    return it == gFilmLuts.end() ? nullptr : it->second.get();
}

// WP 6.4: the spatial knobs wire (FilmSpatialArgs.wire, 8 floats: grain
// amount/sizeUm/chroma, halation amount/radiusMm/threshold, diffusion
// amount/radiusMm) + filmSeed + the project output frame. null = all off.
rawedit::FilmSpatial filmSpatialFrom(JNIEnv* env, jfloatArray wire, jint seed, jint frameIndex) {
    rawedit::FilmSpatial s;
    s.seed = static_cast<uint32_t>(seed);
    s.frameIndex = static_cast<uint32_t>(frameIndex);
    if (wire == nullptr || env->GetArrayLength(wire) < 8) return s;
    float v[8];
    env->GetFloatArrayRegion(wire, 0, 8, v);
    s.grain.amount = v[0];
    s.grain.sizeUm = v[1];
    s.grain.chroma = v[2];
    s.halation.amount = v[3];
    s.halation.radiusMm = v[4];
    s.halation.threshold = v[5];
    s.diffusion.amount = v[6];
    s.diffusion.radiusMm = v[7];
    return s;
}
} // namespace

// [halfBuffer]: a DIRECT buffer of size^3*3 float16 values (native order,
// table order, RGB interleaved). Returns the handle, 0 on a bad table.
JNIEXPORT jlong JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeFilmLutLoad(
        JNIEnv* env, jclass, jobject halfBuffer, jint size, jboolean log2Values) {
    if (halfBuffer == nullptr) return 0;
    const auto* data = static_cast<const uint16_t*>(env->GetDirectBufferAddress(halfBuffer));
    const jlong bytes = env->GetDirectBufferCapacity(halfBuffer);
    if (data == nullptr || bytes <= 0) return 0;
    try {
        auto lut = std::make_unique<rawedit::FilmLut>();
        if (!rawedit::filmLutFromHalf(data, static_cast<size_t>(bytes / 2), size,
                                      log2Values == JNI_TRUE, lut.get())) {
            return 0;
        }
        std::lock_guard<std::mutex> lock(gFilmLutMutex);
        const jlong h = gNextFilmLut++;
        gFilmLuts[h] = std::move(lut);
        return h;
    } catch (const std::bad_alloc&) {
        return 0;
    }
}

JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeFilmLutFree(JNIEnv*, jclass, jlong handle) {
    std::lock_guard<std::mutex> lock(gFilmLutMutex);
    gFilmLuts.erase(handle);
}

// The CLIP film on one clip working frame (w * h * 3 working codes), IN
// PLACE: after the clip's nodes (the working door), before the composite
// (plan D4). False when the frame/handle is bad (the frame stays as is).
JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeFilmStageWorking(
        JNIEnv* env, jclass, jshortArray workingFrame, jint w, jint h,
        jlong filmLut, jfloat exposureEv, jfloat strength,
        jfloatArray spatial, jint seed, jint frameIndex) {
    const jsize n = workingFrame == nullptr ? 0 : env->GetArrayLength(workingFrame);
    if (w <= 0 || h <= 0 || n != static_cast<jsize>(w) * static_cast<jsize>(h) * 3) return JNI_FALSE;
    const rawedit::FilmParams film{filmLutFor(filmLut), exposureEv, strength,
                                   filmSpatialFrom(env, spatial, seed, frameIndex)};
    if (film.lut == nullptr) return JNI_FALSE;
    if (!film.active()) return JNI_TRUE;
    try {
        std::vector<uint16_t> codes(static_cast<size_t>(n));
        env->GetShortArrayRegion(workingFrame, 0, n, reinterpret_cast<jshort*>(codes.data()));
        rawedit::ImageF img = rawedit::unpackWorkingDi16(codes.data(), static_cast<uint32_t>(w),
                                                         static_cast<uint32_t>(h));
        rawedit::applyFilmStage(img, film);
        rawedit::packWorkingDi16(img, codes.data());
        env->SetShortArrayRegion(workingFrame, 0, n, reinterpret_cast<const jshort*>(codes.data()));
        return JNI_TRUE;
    } catch (const std::bad_alloc&) {
        return JNI_FALSE;
    }
}

namespace {
// WP 5.2 / 5.9: the shared body of the project-stage doors: unpacks the
// working frame, runs the project chain + film + the ONE output (SDR, or
// the [hdr] delivery's signal), leaving [img] as display / signal values.
// False = the error state is set (the caller returns null).
bool runProjectStage(JNIEnv* env, jshortArray workingFrame, jint w, jint h,
                     jfloatArray projectChainWire,
                     jlong filmLut, jfloat filmExposureEv, jfloat filmStrength, jboolean displayEncode,
                     jfloatArray filmSpatial, jint filmSeed, jint frameIndex,
                     rawedit::ProjectOutput::Hdr hdr, rawedit::ImageF* img, jsize* nOut) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageDevelop;
    const jsize n = workingFrame == nullptr ? 0 : env->GetArrayLength(workingFrame);
    if (w <= 0 || h <= 0 || n != static_cast<jsize>(w) * static_cast<jsize>(h) * 3) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 "project stage: the working frame does not match its size "
                 "(recovery: re-render the frame)");
        return false;
    }
    *nOut = n;
    std::unique_ptr<gles::NodeChainDecoded> chain;
    if (!v2ChainFor(env, projectChainWire, &chain)) return false;
    try {
        std::vector<uint16_t> codes(static_cast<size_t>(n));
        env->GetShortArrayRegion(workingFrame, 0, n, reinterpret_cast<jshort*>(codes.data()));
        *img = rawedit::unpackWorkingDi16(codes.data(),
                                          static_cast<uint32_t>(w),
                                          static_cast<uint32_t>(h));
        rawedit::ProjectOutput out;
        out.hdr = hdr;
        if (chain && chain->outputMode == 1) {
            out.mode = rawedit::ProjectOutput::Mode::OpenDrt;
            out.drt.look = chain->drtLook;
            out.drt.tonescale = chain->drtTonescale;
            out.drt.cwp = chain->drtCwp;
            out.drt.cwpLimit = chain->drtCwpLimit;
            out.drt.grey = chain->drtGrey;
            out.drt.display = chain->drtDisplay == 2 ? rawedit::OpenDrtDisplay::Hlg1000
                : chain->drtDisplay == 3 ? rawedit::OpenDrtDisplay::Pq1000
                : chain->drtDisplay == 1 ? rawedit::OpenDrtDisplay::SdrRec1886
                : rawedit::OpenDrtDisplay::SdrSrgb22;
        }
        // WP 6.3 (docs/FILM_STAGE.md): the project film (0 = none) after the
        // project nodes; [displayEncode] = a film already ran on this frame
        // (a clip film, D5) — the output is the display encode either way.
        if (displayEncode) out.mode = rawedit::ProjectOutput::Mode::DisplayEncode;
        rawedit::FilmParams film{filmLutFor(filmLut), filmExposureEv, filmStrength,
                                 filmSpatialFrom(env, filmSpatial, filmSeed, frameIndex)};
        const size_t nodeCount = chain ? static_cast<size_t>(chain->nodeCount) : 0;
        if (!rawedit::applyProjectStage(*img, nodeCount == 0 ? nullptr : chain->nodes.data(),
                                        nodeCount, out, film.lut != nullptr ? &film : nullptr)) {
            setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                     "project stage: the project node chain exceeds the N1 limits "
                     "(recovery: cap the chain at 8 nodes)");
            return false;
        }
        return true;
    } catch (const std::bad_alloc&) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 "project stage: out of memory (recovery: free memory and retry)");
        return false;
    }
}
} // namespace

// WP 5.2: the PROJECT STAGE on one composed working frame (w * h * 3
// shorts): the project node chain (null wire = no nodes, the Rec.709 OETF
// output; a wire's outputMode 1 = the OpenDRT output) and then the ONE
// output transform, quantized to RGB888 exactly like the export tail
// (rawedit::applyProjectStage + quantizeDisplayRgb888). Null on failure.
JNIEXPORT jbyteArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeProjectStage(
        JNIEnv* env, jclass, jshortArray workingFrame, jint w, jint h,
        jfloatArray projectChainWire,
        jlong filmLut, jfloat filmExposureEv, jfloat filmStrength, jboolean displayEncode,
        jfloatArray filmSpatial, jint filmSeed, jint frameIndex) {
    rawedit::ImageF img;
    jsize n = 0;
    if (!runProjectStage(env, workingFrame, w, h, projectChainWire, filmLut, filmExposureEv, filmStrength,
                         displayEncode, filmSpatial, filmSeed, frameIndex,
                         rawedit::ProjectOutput::Hdr::None, &img, &n)) {
        return nullptr;
    }
    try {
        std::vector<jbyte> bytes(static_cast<size_t>(n));
        rawedit::quantizeDisplayRgb888(img, reinterpret_cast<uint8_t*>(bytes.data()));
        jbyteArray arr = env->NewByteArray(n);
        if (arr == nullptr) return nullptr;
        env->SetByteArrayRegion(arr, 0, n, bytes.data());
        return arr;
    } catch (const std::bad_alloc&) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 "project stage: out of memory (recovery: free memory and retry)");
        return nullptr;
    }
}

// WP 5.9 (docs/HDR_DELIVERY.md): the project stage with the HDR delivery's
// output ([hdrMode] 1 = HLG, 2 = PQ): BT.2100 signal values (BT.2020
// primaries) as 16-bit full-scale RGB codes (w * h * 3 shorts). Null on
// failure.
JNIEXPORT jshortArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeProjectStageHdr(
        JNIEnv* env, jclass, jshortArray workingFrame, jint w, jint h,
        jfloatArray projectChainWire,
        jlong filmLut, jfloat filmExposureEv, jfloat filmStrength, jboolean displayEncode,
        jfloatArray filmSpatial, jint filmSeed, jint frameIndex, jint hdrMode) {
    if (hdrMode != 1 && hdrMode != 2) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 "project stage: unknown HDR delivery (recovery: re-select the delivery)");
        return nullptr;
    }
    rawedit::ImageF img;
    jsize n = 0;
    if (!runProjectStage(env, workingFrame, w, h, projectChainWire, filmLut, filmExposureEv, filmStrength,
                         displayEncode, filmSpatial, filmSeed, frameIndex,
                         hdrMode == 1 ? rawedit::ProjectOutput::Hdr::Hlg : rawedit::ProjectOutput::Hdr::Pq,
                         &img, &n)) {
        return nullptr;
    }
    try {
        std::vector<uint16_t> codes(static_cast<size_t>(n));
        rawedit::quantizeSignal16(img, codes.data());
        jshortArray arr = env->NewShortArray(n);
        if (arr == nullptr) return nullptr;
        env->SetShortArrayRegion(arr, 0, n, reinterpret_cast<const jshort*>(codes.data()));
        return arr;
    } catch (const std::bad_alloc&) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 "project stage: out of memory (recovery: free memory and retry)");
        return nullptr;
    }
}

// WP 5.2: a display-referred RGB888 frame (a decoded still, a fallback
// render; Rec.709 OETF code values) -> the 16-bit working codes.
JNIEXPORT jshortArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeDisplayToWorking(
        JNIEnv* env, jclass, jbyteArray rgb) {
    const jsize n = rgb == nullptr ? 0 : env->GetArrayLength(rgb);
    if (n <= 0 || n % 3 != 0) return nullptr;
    std::vector<jbyte> in(static_cast<size_t>(n));
    env->GetByteArrayRegion(rgb, 0, n, in.data());
    std::vector<uint16_t> codes(static_cast<size_t>(n));
    rawedit::displayRgb888ToWorkingDi16(reinterpret_cast<const uint8_t*>(in.data()),
                                        static_cast<size_t>(n / 3), codes.data());
    jshortArray arr = env->NewShortArray(n);
    if (arr == nullptr) return nullptr;
    env->SetShortArrayRegion(arr, 0, n, reinterpret_cast<const jshort*>(codes.data()));
    return arr;
}

JNIEXPORT jlong JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeFramePtsUs(
        JNIEnv*, jclass, jlong handle, jint index) {
    rawedit::Source* s = sourceFor(handle);
    if (!s) return -1;
    // frameInfo returns a zeroed FrameInfo for out-of-range indices (no
    // throw), so this is always safe; the exporter only walks 0..frameCount.
    return static_cast<jlong>(s->frameInfo(static_cast<size_t>(index)).ptsUs);
}

// GPU develop session entry points (M3 commit a) ------------------------------
//
// The production counterpart of nativeGlesFragmentParity: where that
// function built the whole pipeline one-shot per call, these hold it. The
// Kotlin exporter (commit b) drives one session per export job:
//
//   nativeDevelopSessionOpen(vertex, vertex310, pre, post, tail,
//                           sharpnessH, sharpnessV, detailH, detailV,
//                           warp, nrChromaH, nrChromaV, nrLuma, store,
//                           blit) -> handle
//   nativeDevelopSessionRenderFrameParcel(handle, clipHandle, frameIndex,
//                                         gradeParcel,
//                                         lutPath, lutStrength, lutRole,
//                                         lutInGamut, lutInTransfer,
//                                         lutOutGamut, lutOutTransfer,
//                                         warpActive, warpM) -> RGB888 bytes
//   nativeDevelopSessionSetEncoderSurface(handle, surface) -> ok
//   nativeDevelopSessionRenderFrameToEncoderParcel(handle, clipHandle,
//                                                  frameIndex, ptsUs,
//                                                  gradeParcel,
//                                                  lutPath, lutStrength,
//                                                  lutRole, lutInGamut,
//                                                  lutInTransfer,
//                                                  lutOutGamut,
//                                                  lutOutTransfer,
//                                                  warpActive, warpM,
//                                                  rotationDeg,
//                                                  mcrawProxy,
//                                                  strideN) -> ok
//   nativeDevelopSessionClose(handle)
//
// GRADE PARCEL (commit a + b): the 29 fragment-covered scalar grade
// controls cross as ONE flat gradeParcel FloatArray — GENERATED from
// tools/gen-grade-parcel.py's schema on both sides of the seam (the
// flat 41/43-parameter doors died with commit (b); the parcel is the
// ONLY render shape). The parcel is decoded ONCE at the top of each
// door (a refusal fails the render honestly with setError + null/false,
// never a silent misread).
//
// Open compiles the caller-provided Kotlin shader texts (the single source
// of truth, host-validated — the same contract the parity harness rides).
// RenderFrame reuses the export handle's OWN Source on the CALLING thread
// for the decode (loadRingFrame — the ring amortizes sequential frames),
// then hands the decoded CFA to the session's GL thread: only the GL work
// marshals. Close is idempotent; the destructor also closes.
//
// The encoder-surface seams (M5) hand the MediaCodec input Surface to the
// session: SetEncoderSurface wraps it in an EGL window surface ONCE per
// export (the session's own config, opened recordable), RenderFrameToEncoder
// develops on the GPU and blits straight to it — no readback on that path.
// The surface ownership follows nativePreviewSessionSetSurface's shape
// (ANativeWindow_fromSurface at entry, release on the GL thread on every
// path); a refusal returns false with the reason in the last-error slot —
// the Kotlin dispatcher falls back with ONE honest line, never a crash.
//
// The parcel covers the fragment-covered grade controls — the five base
// ones (exposure, highlights, highlight reconstruction, vignetting,
// tonemap), the two spatial-NR stages' raw values since the NR port
// (chroma denoise, noise reduction — stages 7/8), the two unsharp stages'
// raw values since the sharpness/detail port (sharpness, detail —
// stages 21/22, the four-pass unsharp chain), plus the ten pointwise
// stages' raw values (black point, white point, shadows, midtones,
// contrast, temperature, tint, the color wheel, split tone, saturation)
// with asShot as the 16/17 gate's input. The temporal pair (temporalNr,
// temporalStrength — the same raw values nativeExportFrameParcel
// receives) rides the SAME rule the CPU path rides: the pair dies at
// this bridge (the session never sees it), consumed by
// temporalMergedCfa to produce the CFA the request uploads — routing,
// not porting; the merge math stays core/Temporal.cpp's, frozen. Every
// parcel slot names a stage the shader covers OR a pre-stage the
// bridge's own merge covers.

// The one open path behind both JNI doors (E1d): [tenBit] asks for the
// RGBA1010102 + window + recordable EGL config (found by query). The
// RGBA8888 door passes false and is byte-identical to before.
static jlong developSessionOpenImpl(
        JNIEnv* env, jstring vertexSource, jstring vertex310Source,
        jstring preFragmentSource, jstring postFragmentSource,
        jstring tailFragmentSource, jstring sharpnessHSource,
        jstring sharpnessVSource, jstring detailHSource, jstring detailVSource,
        jstring warpFragmentSource, jstring nrChromaHSource,
        jstring nrChromaVSource,
        jstring nrLumaSource, jstring storeFragmentSource,
        jstring blitFragmentSource,
        jstring cllReduceFragmentSource, bool tenBit) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageOpen;

    // The sixteen sources, each read with the nativeGlesFragmentParity pattern
    // (GetStringUTFChars -> std::string copy -> Release; null = JNI OOM).
    const char* v300Chars = env->GetStringUTFChars(vertexSource, nullptr);
    if (v300Chars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "develop session: out of memory reading the vertex source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string v300(v300Chars);
    env->ReleaseStringUTFChars(vertexSource, v300Chars);

    const char* v310Chars = env->GetStringUTFChars(vertex310Source, nullptr);
    if (v310Chars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "develop session: out of memory reading the 310 vertex source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string v310(v310Chars);
    env->ReleaseStringUTFChars(vertex310Source, v310Chars);

    const char* preChars = env->GetStringUTFChars(preFragmentSource, nullptr);
    if (preChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "develop session: out of memory reading the pre source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string pre(preChars);
    env->ReleaseStringUTFChars(preFragmentSource, preChars);

    const char* postChars = env->GetStringUTFChars(postFragmentSource, nullptr);
    if (postChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "develop session: out of memory reading the post source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string post(postChars);
    env->ReleaseStringUTFChars(postFragmentSource, postChars);

    const char* tailChars = env->GetStringUTFChars(tailFragmentSource, nullptr);
    if (tailChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "develop session: out of memory reading the tail source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string tail(tailChars);
    env->ReleaseStringUTFChars(tailFragmentSource, tailChars);

    const char* sharpnessHChars = env->GetStringUTFChars(sharpnessHSource, nullptr);
    if (sharpnessHChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "develop session: out of memory reading the sharpness-h source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string sharpnessH(sharpnessHChars);
    env->ReleaseStringUTFChars(sharpnessHSource, sharpnessHChars);

    const char* sharpnessVChars = env->GetStringUTFChars(sharpnessVSource, nullptr);
    if (sharpnessVChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "develop session: out of memory reading the sharpness-v source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string sharpnessV(sharpnessVChars);
    env->ReleaseStringUTFChars(sharpnessVSource, sharpnessVChars);

    const char* detailHChars = env->GetStringUTFChars(detailHSource, nullptr);
    if (detailHChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "develop session: out of memory reading the detail-h source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string detailH(detailHChars);
    env->ReleaseStringUTFChars(detailHSource, detailHChars);

    const char* detailVChars = env->GetStringUTFChars(detailVSource, nullptr);
    if (detailVChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "develop session: out of memory reading the detail-v source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string detailV(detailVChars);
    env->ReleaseStringUTFChars(detailVSource, detailVChars);

    const char* warpChars = env->GetStringUTFChars(warpFragmentSource, nullptr);
    if (warpChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "develop session: out of memory reading the warp source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string warp(warpChars);
    env->ReleaseStringUTFChars(warpFragmentSource, warpChars);

    const char* nrChromaHChars = env->GetStringUTFChars(nrChromaHSource, nullptr);
    if (nrChromaHChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "develop session: out of memory reading the nr-chroma-h source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string nrChromaH(nrChromaHChars);
    env->ReleaseStringUTFChars(nrChromaHSource, nrChromaHChars);

    const char* nrChromaVChars = env->GetStringUTFChars(nrChromaVSource, nullptr);
    if (nrChromaVChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "develop session: out of memory reading the nr-chroma-v source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string nrChromaV(nrChromaVChars);
    env->ReleaseStringUTFChars(nrChromaVSource, nrChromaVChars);

    const char* nrLumaChars = env->GetStringUTFChars(nrLumaSource, nullptr);
    if (nrLumaChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "develop session: out of memory reading the nr-luma source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string nrLuma(nrLumaChars);
    env->ReleaseStringUTFChars(nrLumaSource, nrLumaChars);

    const char* storeChars = env->GetStringUTFChars(storeFragmentSource, nullptr);
    if (storeChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "develop session: out of memory reading the store source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string store(storeChars);
    env->ReleaseStringUTFChars(storeFragmentSource, storeChars);

    const char* blitChars = env->GetStringUTFChars(blitFragmentSource, nullptr);
    if (blitChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "develop session: out of memory reading the blit source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string blit(blitChars);
    env->ReleaseStringUTFChars(blitFragmentSource, blitChars);

    // BUG-07b (night 2026-11-29): the CLL reduction source, APPEND-ONLY
    // last — the MaxCLL/MaxFALL measurement pass the encoder leg draws.
    const char* cllChars =
        env->GetStringUTFChars(cllReduceFragmentSource, nullptr);
    if (cllChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "develop session: out of memory reading the cll-reduce source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string cllReduce(cllChars);
    env->ReleaseStringUTFChars(cllReduceFragmentSource, cllChars);

    // Find a free slot (the registry's fixed array bounds the leak surface).
    int slot = -1;
    {
        std::lock_guard<std::mutex> lock(gRegistryMutex);
        for (int i = 0; i < kMaxDevelopSessions; ++i) {
            if (gDevelopSessions[i] == nullptr) {
                slot = i;
                break;
            }
        }
    }
    if (slot < 0) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "develop session: too many open sessions "
                 "(recovery: close a session and retry)");
        return 0;
    }

    std::string detail;
    std::unique_ptr<gles::DevelopSession> session =
        gles::DevelopSession::open(v300, v310, pre, post, tail, sharpnessH,
                                   sharpnessV, detailH, detailV, warp,
                                   nrChromaH, nrChromaV, nrLuma, store, blit,
                                   cllReduce, &detail, tenBit);
    if (session == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                 "develop session: " + detail +
                     " (recovery: the CPU develop path stays the default)");
        return 0;
    }
    {
        std::lock_guard<std::mutex> lock(gRegistryMutex);
        gDevelopSessions[slot] = std::move(session);
    }
    return static_cast<jlong>(slot) + 1;
}

JNIEXPORT jlong JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeDevelopSessionOpen(
        JNIEnv* env, jclass, jstring vertexSource, jstring vertex310Source,
        jstring preFragmentSource, jstring postFragmentSource,
        jstring tailFragmentSource, jstring sharpnessHSource,
        jstring sharpnessVSource, jstring detailHSource, jstring detailVSource,
        jstring warpFragmentSource, jstring nrChromaHSource,
        jstring nrChromaVSource,
        jstring nrLumaSource, jstring storeFragmentSource,
        jstring blitFragmentSource,
        jstring cllReduceFragmentSource) {
    return developSessionOpenImpl(
        env, vertexSource, vertex310Source, preFragmentSource,
        postFragmentSource, tailFragmentSource, sharpnessHSource,
        sharpnessVSource, detailHSource, detailVSource, warpFragmentSource,
        nrChromaHSource, nrChromaVSource, nrLumaSource, storeFragmentSource,
        blitFragmentSource, cllReduceFragmentSource, /*tenBit=*/false);
}

// E1d: the same session on an RGBA1010102 config (10-bit encoder surface).
JNIEXPORT jlong JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeDevelopSessionOpenTenBit(
        JNIEnv* env, jclass, jstring vertexSource, jstring vertex310Source,
        jstring preFragmentSource, jstring postFragmentSource,
        jstring tailFragmentSource, jstring sharpnessHSource,
        jstring sharpnessVSource, jstring detailHSource, jstring detailVSource,
        jstring warpFragmentSource, jstring nrChromaHSource,
        jstring nrChromaVSource,
        jstring nrLumaSource, jstring storeFragmentSource,
        jstring blitFragmentSource,
        jstring cllReduceFragmentSource) {
    return developSessionOpenImpl(
        env, vertexSource, vertex310Source, preFragmentSource,
        postFragmentSource, tailFragmentSource, sharpnessHSource,
        sharpnessVSource, detailHSource, detailVSource, warpFragmentSource,
        nrChromaHSource, nrChromaVSource, nrLumaSource, storeFragmentSource,
        blitFragmentSource, cllReduceFragmentSource, /*tenBit=*/true);
}

// BUG-07b (night 2026-11-29): the encoder leg's MaxCLL/MaxFALL snapshot.
// Returns the last encoder render's measured pair as [measured, peakNits,
// averageNits] — null when the session handle is bad (the honest absence,
// the same shape every registry lookup rides). measured = 0.0 means the
// frame was not the HDR10 PQ arm (SDR/HLG never arm the reduction): the
// caller folds NOTHING and the finalize leaves the CTA codes at 0.
JNIEXPORT jdoubleArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeDevelopSessionCllSnapshot(
        JNIEnv* env, jclass, jlong sessionHandle) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageDevelop;
    if (sessionHandle <= 0 || sessionHandle > kMaxDevelopSessions) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 "develop session cll: invalid session handle "
                 "(recovery: reopen the export)");
        return nullptr;
    }
    gles::DevelopSession* session = nullptr;
    {
        std::lock_guard<std::mutex> lock(gRegistryMutex);
        session = gDevelopSessions[sessionHandle - 1].get();
    }
    if (session == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 "develop session cll: session is closed "
                 "(recovery: reopen the export)");
        return nullptr;
    }
    const bool measured = session->lastCllMeasured();
    const double peak = session->lastCllPeakNits();
    const double average = session->lastCllAverageNits();
    jdoubleArray out = env->NewDoubleArray(3);
    if (out == nullptr) return nullptr;  // OOM: the caller reads null, folds nothing
    const jdouble vals[3] = {measured ? 1.0 : 0.0, peak, average};
    env->SetDoubleArrayRegion(out, 0, 3, vals);
    return out;
}

// E1d: can this device make an RGBA1010102 + pbuffer + window + recordable
// ES3 config? A throwaway EGL open on the calling thread; the failing step
// lands in the error state's detail (previewLastError) when false.
JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeDevelopTenBitProbe(
        JNIEnv*, jclass) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageOpen;
    std::string detail;
    const bool ok = gles::DevelopSession::probeTenBitConfig(&detail);
    if (!ok) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                 "ten-bit probe: " + detail +
                     " (recovery: 10-bit export stays unavailable on this device)");
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

// The develop session's render door (GRADE PARCEL, commit a + b): the 29
// scalar grade fields as ONE flat FloatArray. 13 parameters:
// sessionHandle, clipHandle, frameIndex, gradeParcel, lutPath,
// lutStrength + the five LUT-binding ordinals + warpActive, warpM. The
// parcel is decoded ONCE at the top (a refusal fails the render honestly
// with setError + nullptr, never a silent misread), the temporal pair
// feeds temporalMergedCfa from the decoded struct, and the request
// carries ONLY the non-grade fields — the grade rides the struct-taking
// session overload (the GENERATED applyGradeToRequest fold, no
// hand-mirrored field list at this seam). Commit (b): the flat
// nativeDevelopSessionRenderFrame died with its Kotlin decl — this is
// the ONLY render door.
JNIEXPORT jbyteArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeDevelopSessionRenderFrameParcel(
        JNIEnv* env, jclass, jlong sessionHandle, jlong clipHandle,
        jint frameIndex, jfloatArray gradeParcel,
        jstring lutPath, jfloat lutStrength,
        jint lutRole, jint lutInGamut, jint lutInTransfer,
        jint lutOutGamut, jint lutOutTransfer,
        jboolean warpActive, jfloatArray warpM) {
    gles::DevelopGrade grade;
    std::string parcelError;
    if (!readGradeParcel(env, gradeParcel, &grade, &parcelError)) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageFrameRead,
                 parcelError);
        return nullptr;
    }
    gLastErrorCode = 0;
    gLastErrorStage = kStageFrameRead;
    if (sessionHandle <= 0 || sessionHandle > kMaxDevelopSessions) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 "develop session: invalid session handle "
                 "(recovery: reopen the export)");
        return nullptr;
    }
    gles::DevelopSession* session = nullptr;
    {
        std::lock_guard<std::mutex> lock(gRegistryMutex);
        session = gDevelopSessions[sessionHandle - 1].get();
    }
    if (session == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 "develop session: session is closed "
                 "(recovery: reopen the export)");
        return nullptr;
    }
    rawedit::Source* s = sourceFor(clipHandle);
    if (!s) return nullptr;
    try {
        // Same shape nativeExportFrameParcel rides: decode + frame info on
        // the CALLING thread, the ring amortizing sequential export frames.
        Entry& e = gEntries[clipHandle - 1];
        const CfaBuffer center = loadRingFrame(*s, e, frameIndex);
        if (center == nullptr) return nullptr; // decode failed (error set)
        const rawedit::FrameInfo info = s->frameInfo(static_cast<size_t>(frameIndex));
        const rawedit::RawMeta& meta = s->rawMeta();

        // Temporal NR — the temporal pair arrives IN the parcel here (the
        // decoded struct), consumed by the merge before the request
        // exists, exactly like the flat jboolean/jfloat pair once did.
        const CfaBuffer cfa = temporalMergedCfa(
            *s, e, frameIndex, center, info,
            grade.temporalNr, grade.temporalStrength);
        if (cfa == nullptr) return nullptr; // neighbor decode failed

        gles::DevelopFrameRequest req;
        req.cfa = cfa.get();
        req.info = info;
        req.meta = &meta;
        if (grade.dcpHandle > 0) {
            req.dcp = gles::DcpRegistry::resolve(
                grade.dcpHandle, grade.dcpFlags, meta, grade.asShot, grade.tempK, grade.tint);
        }
        // Stage 24 LUT: the resolved .cube path + the [0,1] strength + the
        // five interpretation ordinals (-1 = the legacy shape). A null
        // jstring = no LUT.
        req.lutStrength = lutStrength;
        if (lutPath != nullptr) {
            const char* lutChars = env->GetStringUTFChars(lutPath, nullptr);
            if (lutChars != nullptr) {
                req.lutPath.assign(lutChars);
                env->ReleaseStringUTFChars(lutPath, lutChars);
            }
        }
        req.lutRole = lutRole;
        req.lutInGamut = lutInGamut;
        req.lutInTransfer = lutInTransfer;
        req.lutOutGamut = lutOutGamut;
        req.lutOutTransfer = lutOutTransfer;
        // Gyro warp: the caller-resolved (warpActive, warpM) pair; warpM
        // may be null when inactive.
        req.warpActive = warpActive == JNI_TRUE;
        if (warpM != nullptr && env->GetArrayLength(warpM) >= 9) {
            env->GetFloatArrayRegion(warpM, 0, 9, req.warpM);
        }
        const gles::DevelopFrameResult res = session->renderFrame(req, grade);
        if (!res.ok) {
            setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                     "develop session render: " + res.detail +
                         " (recovery: the export falls back to the CPU develop)");
            return nullptr;
        }
        const jsize n = static_cast<jsize>(res.rgb888.size());
        if (n <= 0 || static_cast<size_t>(n) != res.rgb888.size()) {
            setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                     "develop session render: empty output "
                     "(recovery: reopen the export)");
            return nullptr;
        }
        jbyteArray arr = env->NewByteArray(n);
        if (arr == nullptr) return nullptr;
        env->SetByteArrayRegion(arr, 0, n,
            reinterpret_cast<const jbyte*>(res.rgb888.data()));
        return arr;
    } catch (const std::bad_alloc&) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 "develop session render: out of memory decoding the frame "
                 "(recovery: free memory and retry)");
        return nullptr;
    } catch (const std::exception& e) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 std::string("develop session render: ") + e.what() +
                     " (recovery: reopen the export)");
        return nullptr;
    }
}

// E0b-4b: the develop session's ENCODED-frame door. The decoded Y plane and the interleaved CbCr plane
// (8-bit or P010 words) go straight to the shared chain's pass 1 (gles/EncodedYuvPass, optionally
// reduced first); everything after it is the unchanged develop chain. The grade parcel is the same
// wire as every other door. The encoded CPU path applies exposure/temp/tint with ITS OWN gains and
// ignores the tone-band stages (9-20), the wheels and the split tone, so this door hands exposure/temp/
// tint to the YUV pass and ZEROES those fields (and the temporal NR pair, which has no frame to merge)
// before the chain sees the grade: the two paths then run the same stages, the parity contract.
// Returns the RGB888 of the reduced frame (ceil(width/reduce) x ceil(height/reduce)), like the CFA door.
// Shared body of the two encoded-YUV doors. [toEncoder] false = the RGB888 readback of the reduced frame
// (returned as a byte array); true = develop AND blit to the encoder surface (E0b-5: no readback, no RGB
// buffer ever exists; reduce is forced to 1 by the caller, ptsUs/rotationDeg ride to the session's encoder
// door) and the return is always nullptr with *encoderOk telling the outcome.
static jbyteArray developEncodedYuv(
        JNIEnv* env, jlong sessionHandle,
        jbyteArray yPlane, jbyteArray cPlane,
        jint width, jint height, jint stride, jint uvStride, jint bitDepth, jboolean fullRange,
        jint matrix, jint transfer, jint primaries, jint reduce,
        jfloatArray gradeParcel,
        jstring lutPath, jfloat lutStrength,
        jint lutRole, jint lutInGamut, jint lutInTransfer,
        jint lutOutGamut, jint lutOutTransfer,
        bool toEncoder, jlong ptsUs, jint rotationDeg, int outputOetf, bool* encoderOk) {
    if (encoderOk != nullptr) *encoderOk = false;
    gles::DevelopGrade grade;
    std::string parcelError;
    if (!readGradeParcel(env, gradeParcel, &grade, &parcelError)) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageFrameRead, parcelError);
        return nullptr;
    }
    gLastErrorCode = 0;
    gLastErrorStage = kStageFrameRead;
    if (sessionHandle <= 0 || sessionHandle > kMaxDevelopSessions) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 "develop session: invalid session handle (recovery: reopen the export)");
        return nullptr;
    }
    gles::DevelopSession* session = nullptr;
    {
        std::lock_guard<std::mutex> lock(gRegistryMutex);
        session = gDevelopSessions[sessionHandle - 1].get();
    }
    if (session == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 "develop session: session is closed (recovery: reopen the export)");
        return nullptr;
    }
    if (yPlane == nullptr || cPlane == nullptr || width <= 0 || height <= 0 || reduce < 1) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageFrameRead,
                 "develop session: the decoded planes are missing (recovery: reopen the clip)");
        return nullptr;
    }
    const jsize yLen = env->GetArrayLength(yPlane);
    const jsize cLen = env->GetArrayLength(cPlane);
    std::string lutPathStr;
    if (lutPath != nullptr) {
        const char* lutChars = env->GetStringUTFChars(lutPath, nullptr);
        if (lutChars != nullptr) { lutPathStr.assign(lutChars); env->ReleaseStringUTFChars(lutPath, lutChars); }
    }
    // GetPrimitiveArrayCritical: the planes are tens of MB (8K: 50 MB) and a copying Get was ~10 ms of the
    // call. No JNI call may happen between the two Critical calls, so the RGB result is built in a vector
    // and turned into a Java array after the planes are released.
    jbyte* y = static_cast<jbyte*>(env->GetPrimitiveArrayCritical(yPlane, nullptr));
    if (y == nullptr) return nullptr;
    jbyte* c = static_cast<jbyte*>(env->GetPrimitiveArrayCritical(cPlane, nullptr));
    if (c == nullptr) {
        env->ReleasePrimitiveArrayCritical(yPlane, y, JNI_ABORT);
        return nullptr;
    }
    std::vector<uint8_t> rgbOut;
    std::string errDetail;
    int errCode = 0;
    jbyteArray result = nullptr;
    try {
        static const rawedit::RawMeta kNoMeta{};
        gles::EncodedYuvInput in;
        in.y = reinterpret_cast<const uint8_t*>(y);
        in.yLen = static_cast<size_t>(yLen);
        in.c = reinterpret_cast<const uint8_t*>(c);
        in.cLen = static_cast<size_t>(cLen);
        in.params.width = width; in.params.height = height;
        in.params.stride = stride; in.params.uvStride = uvStride;
        in.params.bitDepth = bitDepth; in.params.fullRange = fullRange != JNI_FALSE;
        in.params.matrix = matrix; in.params.transfer = transfer; in.params.primaries = primaries;
        in.params.reduce = reduce;
        // The YUV pass owns WB + exposure; the chain must not apply them again.
        in.params.exposureEv = grade.exposureEv;
        in.params.tempK = grade.tempK;
        in.params.tint = grade.tint;
        gles::DevelopGrade g = grade;
        g.exposureEv = 0.0f; g.tempK = 5600.0f; g.tint = 0.0f; g.asShot = true;
        g.temporalNr = false; g.temporalStrength = 0.0f;
        // 12-parity (night 2026-11-28): the tone-band Stage 9-20 zeroing is the ENCODED
        // paths' contract (the encoded develop's per-pixel WB/exposure loop covers their
        // grading; EncodedToneBridge drives highlights/shadows through the node chain
        // Kotlin-side) — but a McrawProxy-tagged frame (an MCRAW clip's neutral develop
        // proxy, transfer 4) now runs the SAME Stage 9-20 math the original's own session
        // runs: core developEncoded calls applyToneColorStagesCpu for that transfer, so
        // the fields must arrive intact or the sliders vanish on proxy playback. Every
        // other transfer keeps the zeroing verbatim (byte-identical to the pre-parity
        // behavior, the EncodedYuvPassParityTest contract).
        if (transfer != 4) {
            g.highlights = 0.0f; g.blackPoint = 0.0f; g.whitePoint = 0.0f; g.shadows = 0.0f;
            g.midtones = 0.0f; g.contrast = 0.0f; g.saturation = 0.0f;
            g.wheelShadowX = 0.0f; g.wheelShadowY = 0.0f; g.wheelMidX = 0.0f; g.wheelMidY = 0.0f;
            g.wheelHighX = 0.0f; g.wheelHighY = 0.0f;
            g.splitShadowHue = -1.0f; g.splitHighlightHue = -1.0f; g.splitBalance = 0.0f;
        }

        gles::DevelopFrameRequest req;
        req.yuv = &in;
        // BULGU 2: the bypass tail — the log codes pass the TAIL unchanged
        // (uOetf 0), never a second gamma.
        req.logBypassTail = transfer == 5;
        req.meta = &kNoMeta;
        req.info.width = static_cast<uint32_t>((width + reduce - 1) / reduce);
        req.info.height = static_cast<uint32_t>((height + reduce - 1) / reduce);
        req.lutStrength = lutStrength;
        req.lutPath = lutPathStr;
        req.lutRole = lutRole;
        req.lutInGamut = lutInGamut;
        req.lutInTransfer = lutInTransfer;
        req.lutOutGamut = lutOutGamut;
        req.lutOutTransfer = lutOutTransfer;
        // BUG-08 (night 2026-11-29): the export's HDR output OETF rides the
        // SAME slot the RAW encoder door threads (outputOetf: -1 = the
        // Rec.709 default, byte-identical; 3 = BT.2020 PQ; 4 = BT.2020
        // HLG). The encoded YUV door never carried it, so the resolvedOetf
        // fold in GpuDevelopPipeline always fell to Rec.709 — dormant (an
        // encoded HDR plan degrades to SDR at the plan step today) but a
        // silent wrong-color seam the day that wall opens.
        const gles::DevelopFrameResult res = toEncoder
            ? session->renderFrameToEncoder(req, g, static_cast<int64_t>(ptsUs), static_cast<int>(rotationDeg),
                                            false, static_cast<int>(outputOetf))
            : session->renderFrame(req, g);
        if (!res.ok) {
            errCode = 1;
            errDetail = (toEncoder ? "develop session encoder render (encoded): " : "develop session render (encoded): ") + res.detail +
                        " (recovery: the CPU develop takes the frame)";
        } else if (toEncoder) {
            if (encoderOk != nullptr) *encoderOk = true;
        } else if (res.rgb888.empty()) {
            errCode = 1;
            errDetail = "develop session render (encoded): empty output (recovery: reopen the clip)";
        } else {
            rgbOut.assign(res.rgb888.begin(), res.rgb888.end());
        }
    } catch (const std::bad_alloc&) {
        errCode = 2;
        errDetail = "develop session render (encoded): out of memory (recovery: free memory and retry)";
    } catch (const std::exception& e) {
        errCode = 2;
        errDetail = std::string("develop session render (encoded): ") + e.what() + " (recovery: reopen the clip)";
    }
    env->ReleasePrimitiveArrayCritical(cPlane, c, JNI_ABORT);
    env->ReleasePrimitiveArrayCritical(yPlane, y, JNI_ABORT);
    if (errCode != 0) {
        setError(errCode == 2 ? static_cast<int>(rawedit::ErrorCode::IoError) : static_cast<int>(rawedit::ErrorCode::Unsupported),
                 kStageDevelop, errDetail);
    } else if (!rgbOut.empty()) {
        const jsize n = static_cast<jsize>(rgbOut.size());
        result = env->NewByteArray(n);
        if (result != nullptr) env->SetByteArrayRegion(result, 0, n, reinterpret_cast<const jbyte*>(rgbOut.data()));
    }
    return result;
}


JNIEXPORT jbyteArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeDevelopSessionRenderYuvParcel(
        JNIEnv* env, jclass, jlong sessionHandle,
        jbyteArray yPlane, jbyteArray cPlane,
        jint width, jint height, jint stride, jint uvStride, jint bitDepth, jboolean fullRange,
        jint matrix, jint transfer, jint primaries, jint reduce,
        jfloatArray gradeParcel,
        jstring lutPath, jfloat lutStrength,
        jint lutRole, jint lutInGamut, jint lutInTransfer,
        jint lutOutGamut, jint lutOutTransfer) {
    return developEncodedYuv(env, sessionHandle, yPlane, cPlane, width, height, stride, uvStride, bitDepth,
                             fullRange, matrix, transfer, primaries, reduce, gradeParcel, lutPath, lutStrength,
                             lutRole, lutInGamut, lutInTransfer, lutOutGamut, lutOutTransfer,
                             false, 0, 0, -1, nullptr);
}

// E0b-5 (encoded 8K export): the same encoded YUV pass at FULL size (reduce 1), but the developed texture is
// blitted straight onto the encoder's input Surface (setEncoderSurface first); no RGB buffer, no readback.
// [ptsUs] is the frame's normalized encoder pts, [rotationDeg] the blit's 0/90/180/270 fold. True = the frame
// was queued to the encoder; false = refused (the error slot names the step; the session latches unhealthy on a
// GL failure, exactly like the MCRAW encoder door).
// [outputOetf] (BUG-08, APPEND-ONLY last): the export's HDR output OETF override — the SAME slot the RAW
// encoder parcel door carries (-1 = the Rec.709 default, byte-identical; 3 = BT.2020 PQ; 4 = BT.2020 HLG).
JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeDevelopSessionRenderYuvToEncoderParcel(
        JNIEnv* env, jclass, jlong sessionHandle,
        jbyteArray yPlane, jbyteArray cPlane,
        jint width, jint height, jint stride, jint uvStride, jint bitDepth, jboolean fullRange,
        jint matrix, jint transfer, jint primaries,
        jfloatArray gradeParcel,
        jstring lutPath, jfloat lutStrength,
        jint lutRole, jint lutInGamut, jint lutInTransfer,
        jint lutOutGamut, jint lutOutTransfer,
        jlong ptsUs, jint rotationDeg, jint outputOetf) {
    bool ok = false;
    developEncodedYuv(env, sessionHandle, yPlane, cPlane, width, height, stride, uvStride, bitDepth,
                      fullRange, matrix, transfer, primaries, 1, gradeParcel, lutPath, lutStrength,
                      lutRole, lutInGamut, lutInTransfer, lutOutGamut, lutOutTransfer,
                      true, ptsUs, rotationDeg, static_cast<int>(outputOetf), &ok);
    return ok ? JNI_TRUE : JNI_FALSE;
}

// ENCODER SURFACE (M5). The MediaCodec input Surface reaches the session
// through the same ownership shape as nativePreviewSessionSetSurface: the
// ANativeWindow_fromSurface reference transfers to the session at call
// entry (the session releases it on the GL thread on every path, so this
// layer NEVER releases it after a successful fromSurface); a null surface
// detaches. A refusal is honest — false with the step in the last-error
// slot — and the Kotlin dispatcher turns it into ONE fallback line.

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeDevelopSessionSetEncoderSurface(
        JNIEnv* env, jclass, jlong sessionHandle, jobject surface) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageOpen;
    if (sessionHandle <= 0 || sessionHandle > kMaxDevelopSessions) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "develop session: invalid session handle "
                 "(recovery: reopen the export)");
        return JNI_FALSE;
    }
    gles::DevelopSession* session = nullptr;
    {
        std::lock_guard<std::mutex> lock(gRegistryMutex);
        session = gDevelopSessions[sessionHandle - 1].get();
    }
    if (session == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "develop session: session is closed "
                 "(recovery: reopen the export)");
        return JNI_FALSE;
    }
    ANativeWindow* window = nullptr;
    if (surface != nullptr) {
        window = ANativeWindow_fromSurface(env, surface);
        if (window == nullptr) {
            setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                     "develop session: could not acquire the encoder surface "
                     "(recovery: the export falls back to the CPU develop)");
            return JNI_FALSE;
        }
    }
    std::string detail;
    if (!session->setEncoderSurface(window, &detail)) {
        // Ownership already transferred at entry (even on refusal — the
        // session released the window); the reason lands in the error slot.
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                 "develop session encoder surface: " + detail +
                     " (recovery: the export falls back to the CPU develop)");
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// ENCODER RENDER (M5). The same decode-on-the-calling-thread shape as
// nativeDevelopSessionRenderFrameParcel (Source's one-thread rule; the ring
// amortizes sequential export frames), but the GL thread develops AND
// blits straight to the encoder window surface — no readback bytes ever
// cross the seam, so the return is a boolean, not a byte array. [ptsUs]
// is the frame's normalized encoder presentation timestamp (the same
// value the writer path's PtsTimeline would stamp); the session
// multiplies it to nanoseconds media time. [rotationDeg] is the frame's
// effective orientation (container + manual, normalized): the blit
// applies it through the uRotation fold — the session fast-refuses
// anything outside 0/90/180/270. ok=false means the export falls back
// per the dispatcher's one-line rule.

// The encoder-surface render door (GRADE PARCEL, commit a + b): 17
// parameters — the 29-field grade block collapsed into gradeParcel,
// ptsUs/rotationDeg kept (job mechanics, not grade scalars), the
// MCRAW proxy flag, and the CFA reduction stride (append-only, last):
// true = the frame is the NEUTRAL develop of the MCRAW proxy build
// coded through the proxy transfer (the TAIL applies
// linearToMcrawProxy instead of the Rec.709 OETF, so the >1.0
// highlight range survives the encode); strideN > 1 = the frame's CFA
// is decimated to the caller's target INSIDE this door (the preview
// seam's own cell-aligned binning, reduceCfaBinned — the 2026-11-28
// audit finding 1: the session's blit is 1:1-pixels only, so the
// develop must render the REDUCED mosaic for the blit to land it on
// the smaller encoder surface the MCRAW proxy configures; strideN 1
// is the identity, byte-identical for the export). The parcel
// is decoded ONCE at the top (a refusal fails the render honestly with
// setError + JNI_FALSE, never a silent misread); the grade rides the
// struct-taking session overload (the GENERATED fold). Commit (b): the
// flat nativeDevelopSessionRenderFrameToEncoder died with its Kotlin
// decl — this is the ONLY encoder door.
JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeDevelopSessionRenderFrameToEncoderParcel(
        JNIEnv* env, jclass, jlong sessionHandle, jlong clipHandle,
        jint frameIndex, jlong ptsUs, jfloatArray gradeParcel,
        jstring lutPath, jfloat lutStrength,
        jint lutRole, jint lutInGamut, jint lutInTransfer,
        jint lutOutGamut, jint lutOutTransfer,
        jboolean warpActive, jfloatArray warpM, jint rotationDeg,
        jboolean mcrawProxy, jint strideN, jint outputOetf) {
    gles::DevelopGrade grade;
    std::string parcelError;
    if (!readGradeParcel(env, gradeParcel, &grade, &parcelError)) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageFrameRead,
                 parcelError);
        return JNI_FALSE;
    }
    gLastErrorCode = 0;
    gLastErrorStage = kStageFrameRead;
    if (sessionHandle <= 0 || sessionHandle > kMaxDevelopSessions) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 "develop session: invalid session handle "
                 "(recovery: reopen the export)");
        return JNI_FALSE;
    }
    gles::DevelopSession* session = nullptr;
    {
        std::lock_guard<std::mutex> lock(gRegistryMutex);
        session = gDevelopSessions[sessionHandle - 1].get();
    }
    if (session == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 "develop session: session is closed "
                 "(recovery: reopen the export)");
        return JNI_FALSE;
    }
    rawedit::Source* s = sourceFor(clipHandle);
    if (!s) return JNI_FALSE;
    try {
        Entry& e = gEntries[clipHandle - 1];
        // Stage timing (debug-only log, 2026-11-25 export CPU bottleneck measurement): decode of
        // the centre frame, the temporal merge, the GPU session call, per frame, accumulated in
        // file-static counters (one export thread) and logged every 100 frames.
        const std::chrono::steady_clock::time_point tStage0 = std::chrono::steady_clock::now();
        const CfaBuffer center = loadRingFrame(*s, e, frameIndex);
        if (center == nullptr) return JNI_FALSE; // decode failed (error set)
        const std::chrono::steady_clock::time_point tStage1 = std::chrono::steady_clock::now();
        const rawedit::FrameInfo info = s->frameInfo(static_cast<size_t>(frameIndex));
        const rawedit::RawMeta& meta = s->rawMeta();

        // Temporal NR — the temporal pair arrives IN the parcel here,
        // consumed by the merge before the request exists.
        const CfaBuffer cfa = temporalMergedCfa(
            *s, e, frameIndex, center, info,
            grade.temporalNr, grade.temporalStrength);
        if (cfa == nullptr) return JNI_FALSE; // neighbor decode failed
        const std::chrono::steady_clock::time_point tStage2 = std::chrono::steady_clock::now();

        // The MCRAW proxy's CFA reduction (2026-11-28 audit finding 1): the
        // session's blit is 1:1-PIXELS ONLY, so the develop must render the
        // REDUCED mosaic for the frame to land on the smaller encoder surface
        // the caller configured — the preview seam's own cell-aligned binning
        // (reduceCfaBinned, the same math the preview render door runs at
        // 5170, keeping the 2x2 Bayer pattern so per-channel black levels and
        // the shading plane stay valid). strideN 1 is the IDENTITY (the
        // export's own value — this branch is skipped, byte-identical). A
        // refusal (a frame too small to reduce) fails the render honestly.
        const bool reduce = strideN > 1;
        uint32_t reducedW = 0;
        uint32_t reducedH = 0;
        const std::vector<uint16_t>* srcCfa = cfa.get();
        rawedit::FrameInfo effectiveInfo = info;
        gles::DevelopGrade effectiveGrade = grade;
        if (reduce) {
            reducedW = rawedit::thumbnailWidth(info.width, strideN);
            reducedH = rawedit::thumbnailHeight(info.height, strideN);
            thread_local std::vector<uint16_t> scratch;
            const bool reconstructBeforeBin =
                grade.highlightReconstruction || grade.highlightRecovery;
            const bool reducedOk = reconstructBeforeBin
                ? rawedit::reduceCfaBinnedReconstructed(
                      cfa->data(), info, meta, strideN, grade.keepVignetting,
                      rawLevelsFromParcel(grade), scratch)
                : rawedit::reduceCfaBinned(
                      cfa->data(), info.width, info.height, strideN, scratch);
            if (!reducedOk) {
                setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                         "develop: unsupported — the frame is too small to reduce "
                         "(recovery: re-import the clip)");
                return JNI_FALSE;
            }
            if (reconstructBeforeBin) {
                effectiveGrade.highlightReconstruction = false;
                effectiveGrade.highlightRecovery = false;
            }
            srcCfa = &scratch;
            effectiveInfo.width = reducedW;
            effectiveInfo.height = reducedH;
        }

        gles::DevelopFrameRequest req;
        req.cfa = srcCfa;
        req.info = effectiveInfo;
        req.meta = &meta;
        if (effectiveGrade.dcpHandle > 0) {
            req.dcp = gles::DcpRegistry::resolve(
                effectiveGrade.dcpHandle, effectiveGrade.dcpFlags, meta,
                effectiveGrade.asShot, effectiveGrade.tempK, effectiveGrade.tint);
        }
        // Stage 24 LUT + gyro warp (the caller-resolved pair; warpM may be
        // null when inactive).
        req.lutStrength = lutStrength;
        if (lutPath != nullptr) {
            const char* lutChars = env->GetStringUTFChars(lutPath, nullptr);
            if (lutChars != nullptr) {
                req.lutPath.assign(lutChars);
                env->ReleaseStringUTFChars(lutPath, lutChars);
            }
        }
        req.lutRole = lutRole;
        req.lutInGamut = lutInGamut;
        req.lutInTransfer = lutInTransfer;
        req.lutOutGamut = lutOutGamut;
        req.lutOutTransfer = lutOutTransfer;
        req.warpActive = warpActive == JNI_TRUE;
        if (warpM != nullptr && env->GetArrayLength(warpM) >= 9) {
            env->GetFloatArrayRegion(warpM, 0, 9, req.warpM);
        }
        const gles::DevelopFrameResult res =
            session->renderFrameToEncoder(req, effectiveGrade,
                                          static_cast<int64_t>(ptsUs),
                                          static_cast<int>(rotationDeg),
                                          mcrawProxy == JNI_TRUE,
                                          static_cast<int>(outputOetf));
        if (!res.ok) {
            setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                     "develop session encoder render: " + res.detail +
                         " (recovery: the export falls back to the CPU develop)");
            return JNI_FALSE;
        }
        if (gStabDebugLog.load(std::memory_order_relaxed)) {
            static std::atomic<long long> sumDec{0}, sumMerge{0}, sumGpu{0};
            static std::atomic<int> frames{0};
            const std::chrono::steady_clock::time_point tStage3 = std::chrono::steady_clock::now();
            sumDec += static_cast<long long>(elapsedUs(tStage0, tStage1));
            sumMerge += static_cast<long long>(elapsedUs(tStage1, tStage2));
            sumGpu += static_cast<long long>(elapsedUs(tStage2, tStage3));
            const int n = ++frames;
            if (n % 100 == 0) {
                __android_log_print(
                    ANDROID_LOG_INFO, "ritim-export",
                    "export native stages avg over %d frames: decode=%.1fms temporal=%.1fms gpu-session=%.1fms "
                    "(decode = MCRAW read + ring cache, temporal = CFA merge, gpu-session = upload+draws+blit+swap, "
                    "synchronous on the export thread)",
                    n, sumDec.load() / 1000.0 / n, sumMerge.load() / 1000.0 / n, sumGpu.load() / 1000.0 / n);
            }
        }
        return JNI_TRUE;
    } catch (const std::bad_alloc&) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 "develop session encoder render: out of memory decoding the "
                 "frame (recovery: free memory and retry)");
        return JNI_FALSE;
    } catch (const std::exception& e) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 std::string("develop session encoder render: ") + e.what() +
                     " (recovery: reopen the export)");
        return JNI_FALSE;
    }
}

JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeDevelopSessionClose(
        JNIEnv*, jclass, jlong sessionHandle) {
    if (sessionHandle <= 0 || sessionHandle > kMaxDevelopSessions) return;
    std::lock_guard<std::mutex> lock(gRegistryMutex);
    gDevelopSessions[sessionHandle - 1].reset();
}

// GPU preview session (M4 commit a) -------------------------------------------
//
// The preview counterpart of the M3 develop-session seam, wired to the
// SurfaceView the editor mounts (commit b). One session per clip preview:
//
//   nativePreviewSessionOpen(vertex, vertex310, pre, post, tail, sharpnessH,
//                            sharpnessV, detailH, detailV, nrChromaH,
//                            nrChromaV, nrLuma, store, window) -> handle
//   nativePreviewSessionSetSurface(handle, surface|null) -> boolean
//   nativePreviewSessionRenderFrameParcel(handle, clipHandle, frameIndex,
//       maxDim, gradeParcel, lutPath, lutStrength, lutRole, lutInGamut,
//       lutInTransfer, lutOutGamut, lutOutTransfer, warpActive, warpM,
//       statsMode, cropActive, cropParams, zebraOn, zebraThreshold,
//       zebraPeriod, zebraAlpha)
//       -> [w, h, pixels...] int array (the small published stats pack)
//   nativePreviewSessionClose(handle)
//
// Open compiles the same single-source-of-truth Kotlin shader texts
// (host-validated) plus the window pass's own WINDOW_FRAGMENT. SetSurface
// carries the SurfaceHolder's lifecycle: a non-null surface attaches the
// window (the ANativeWindow_fromSurface reference transfers to the session
// at call entry — the session releases it on every path, so the JNI layer
// NEVER releases it after a successful fromSurface), null detaches.
// RenderFrame decodes + decimates on the CALLING thread (Source's
// one-thread rule; the decimation is Thumbnail.h's cell-aligned math,
// copied per the documented-copy rule — core/ is READ-ONLY; the reduced
// mosaic keeps the 2x2 Bayer pattern, so uCell/uBlack/uRange and the
// shading plane order stay valid at the preview tier), then hands the
// request to the session's GL thread: develop -> window present
// (best-effort) -> the small stats pack readback. NO full-frame readback
// exists on this path — the audit's explicit rule; glReadPixels is used
// NOWHERE.
//
// The grade controls cross as the ONE flat grade parcel (GRADE PARCEL,
// commit a + b: the 29 fragment-covered scalar knobs as one FloatArray,
// GENERATED from tools/gen-grade-parcel.py's schema on both sides of the
// seam — the same parcel the export and develop-session doors ride, so
// a new grade field is a schema row, not a signature widening). The
// temporal pair rides the parcel like every other scalar and dies at
// this bridge, consumed by temporalMergedCfa BEFORE the CFA reduction,
// so the reduced mosaic samples the MERGED CFA (the merge math stays
// core/Temporal.cpp's, frozen — routing, not porting).

JNIEXPORT jlong JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativePreviewSessionOpen(
        JNIEnv* env, jclass, jstring vertexSource, jstring vertex310Source,
        jstring preFragmentSource, jstring postFragmentSource,
        jstring tailFragmentSource, jstring sharpnessHSource,
        jstring sharpnessVSource, jstring detailHSource, jstring detailVSource,
        jstring warpFragmentSource, jstring nrChromaHSource,
        jstring nrChromaVSource,
        jstring nrLumaSource, jstring storeFragmentSource,
        jstring windowFragmentSource) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageOpen;

    // The fifteen sources, each read with the nativeGlesFragmentParity pattern
    // (GetStringUTFChars -> std::string copy -> Release; null = JNI OOM).
    const char* v300Chars = env->GetStringUTFChars(vertexSource, nullptr);
    if (v300Chars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "preview session: out of memory reading the vertex source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string v300(v300Chars);
    env->ReleaseStringUTFChars(vertexSource, v300Chars);

    const char* v310Chars = env->GetStringUTFChars(vertex310Source, nullptr);
    if (v310Chars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "preview session: out of memory reading the 310 vertex source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string v310(v310Chars);
    env->ReleaseStringUTFChars(vertex310Source, v310Chars);

    const char* preChars = env->GetStringUTFChars(preFragmentSource, nullptr);
    if (preChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "preview session: out of memory reading the pre source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string pre(preChars);
    env->ReleaseStringUTFChars(preFragmentSource, preChars);

    const char* postChars = env->GetStringUTFChars(postFragmentSource, nullptr);
    if (postChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "preview session: out of memory reading the post source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string post(postChars);
    env->ReleaseStringUTFChars(postFragmentSource, postChars);

    const char* tailChars = env->GetStringUTFChars(tailFragmentSource, nullptr);
    if (tailChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "preview session: out of memory reading the tail source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string tail(tailChars);
    env->ReleaseStringUTFChars(tailFragmentSource, tailChars);

    const char* sharpnessHChars = env->GetStringUTFChars(sharpnessHSource, nullptr);
    if (sharpnessHChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "preview session: out of memory reading the sharpness-h source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string sharpnessH(sharpnessHChars);
    env->ReleaseStringUTFChars(sharpnessHSource, sharpnessHChars);

    const char* sharpnessVChars = env->GetStringUTFChars(sharpnessVSource, nullptr);
    if (sharpnessVChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "preview session: out of memory reading the sharpness-v source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string sharpnessV(sharpnessVChars);
    env->ReleaseStringUTFChars(sharpnessVSource, sharpnessVChars);

    const char* detailHChars = env->GetStringUTFChars(detailHSource, nullptr);
    if (detailHChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "preview session: out of memory reading the detail-h source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string detailH(detailHChars);
    env->ReleaseStringUTFChars(detailHSource, detailHChars);

    const char* detailVChars = env->GetStringUTFChars(detailVSource, nullptr);
    if (detailVChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "preview session: out of memory reading the detail-v source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string detailV(detailVChars);
    env->ReleaseStringUTFChars(detailVSource, detailVChars);

    const char* warpChars = env->GetStringUTFChars(warpFragmentSource, nullptr);
    if (warpChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "preview session: out of memory reading the warp source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string warp(warpChars);
    env->ReleaseStringUTFChars(warpFragmentSource, warpChars);

    const char* nrChromaHChars = env->GetStringUTFChars(nrChromaHSource, nullptr);
    if (nrChromaHChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "preview session: out of memory reading the nr-chroma-h source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string nrChromaH(nrChromaHChars);
    env->ReleaseStringUTFChars(nrChromaHSource, nrChromaHChars);

    const char* nrChromaVChars = env->GetStringUTFChars(nrChromaVSource, nullptr);
    if (nrChromaVChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "preview session: out of memory reading the nr-chroma-v source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string nrChromaV(nrChromaVChars);
    env->ReleaseStringUTFChars(nrChromaVSource, nrChromaVChars);

    const char* nrLumaChars = env->GetStringUTFChars(nrLumaSource, nullptr);
    if (nrLumaChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "preview session: out of memory reading the nr-luma source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string nrLuma(nrLumaChars);
    env->ReleaseStringUTFChars(nrLumaSource, nrLumaChars);

    const char* storeChars = env->GetStringUTFChars(storeFragmentSource, nullptr);
    if (storeChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "preview session: out of memory reading the store source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string store(storeChars);
    env->ReleaseStringUTFChars(storeFragmentSource, storeChars);

    const char* windowChars = env->GetStringUTFChars(windowFragmentSource, nullptr);
    if (windowChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "preview session: out of memory reading the window source "
                 "(recovery: free memory and retry)");
        return 0;
    }
    const std::string window(windowChars);
    env->ReleaseStringUTFChars(windowFragmentSource, windowChars);

    // Find a free slot (the registry's fixed array bounds the leak surface).
    int slot = -1;
    {
        std::lock_guard<std::mutex> lock(gRegistryMutex);
        for (int i = 0; i < kMaxPreviewSessions; ++i) {
            if (gPreviewSessions[i] == nullptr) {
                slot = i;
                break;
            }
        }
    }
    if (slot < 0) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "preview session: too many open sessions "
                 "(recovery: close a session and retry)");
        return 0;
    }

    std::string detail;
    std::unique_ptr<gles::PreviewSession> session =
        gles::PreviewSession::open(v300, v310, pre, post, tail, sharpnessH,
                                   sharpnessV, detailH, detailV, warp,
                                   nrChromaH, nrChromaV, nrLuma, store, window,
                                   &detail);
    if (session == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                 "preview session: " + detail +
                     " (recovery: the CPU preview path stays the default)");
        return 0;
    }
    {
        std::lock_guard<std::mutex> lock(gRegistryMutex);
        gPreviewSessions[slot] = std::move(session);
    }
    return static_cast<jlong>(slot) + 1;
}

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativePreviewSessionSetSurface(
        JNIEnv* env, jclass, jlong sessionHandle, jobject surface) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageOpen;
    if (sessionHandle <= 0 || sessionHandle > kMaxPreviewSessions) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "preview session: invalid session handle "
                 "(recovery: reopen the preview)");
        return JNI_FALSE;
    }
    gles::PreviewSession* session = nullptr;
    {
        std::lock_guard<std::mutex> lock(gRegistryMutex);
        session = gPreviewSessions[sessionHandle - 1].get();
    }
    if (session == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "preview session: session is closed "
                 "(recovery: reopen the preview)");
        return JNI_FALSE;
    }
    // Ownership transfer at call entry: a non-null surface acquires the
    // ANativeWindow reference HERE and hands the raw pointer to the session
    // (which releases it on every path — refusal, failure, replace,
    // teardown). The JNI layer never releases it after a successful
    // fromSurface. A null surface is the destroy signal (no reference).
    ANativeWindow* window = nullptr;
    if (surface != nullptr) {
        window = ANativeWindow_fromSurface(env, surface);
        if (window == nullptr) {
            setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                     "preview session: ANativeWindow_fromSurface failed "
                     "(recovery: the preview retries on the next surface "
                     "callback, or falls back to CPU)");
            return JNI_FALSE;
        }
    }
    std::string detail;
    const bool ok = session->setSurface(window, &detail);
    if (!ok) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                 "preview session surface: " + detail +
                     " (recovery: the preview retries on the next surface "
                     "callback, or falls back to CPU)");
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// The preview session's render door (GRADE PARCEL, commit a + b): 17
// parameters — the 29-field grade block collapsed into gradeParcel
// (maxDim stays: job mechanics, not a grade scalar). The parcel is
// decoded ONCE at the top (a refusal fails the render honestly with
// setError + null, never a silent misread); the grade rides the
// struct-taking session overload (the GENERATED fold). Commit (b): the
// flat nativePreviewSessionRenderFrame died with its Kotlin decl — this
// is the ONLY preview render door. A1 async stats (2026-11-23) added
// jint statsMode: the Kotlin-computed per-request readback mode (0=off
// 1=sync 2=async, the StatsRing.h StatsReadbackMode vocabulary), folded
// below with the master kill switch. A2 GPU crop/straighten (2026-11-23,
// guide A2) APPENDED the crop pair AFTER statsMode — append-only, never
// interleaved (a mismatched order is an immediate crash; the
// signature-lock test is the guard): jboolean cropActive + jfloatArray
// cropParams, the GpuCropMap.requestCrop parcel ([rectX, rectY, rectW,
// rectH, straightenDeg], the rect ALREADY mapRect'ed container-upright).
// A3 GPU zebra (2026-11-23, guide A3) APPENDED the zebra quad AFTER the
// crop pair — the same append-only rule: jboolean zebraOn + jint
// zebraThreshold + jint zebraPeriod + jfloat zebraAlpha, the
// single-sourced KOTLIN values (ZebraOverlay.STRIPE_PERIOD /
// ZebraOverlay.STRIPE_ALPHA / FrameHistogram.WHITE_CLIP_VALUE — 253/12/
// 200 live nowhere in this bridge). The session's window draw paints the
// stripes; the stats draw pins uZebraOn=0 (CLEAN scopes).
// NO new tail fields — the 13-int measurement tail is unchanged.
JNIEXPORT jintArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativePreviewSessionRenderFrameParcel(
        JNIEnv* env, jclass, jlong sessionHandle, jlong clipHandle,
        jint frameIndex, jint maxDim, jfloatArray gradeParcel,
        jstring lutPath, jfloat lutStrength,
        jint lutRole, jint lutInGamut, jint lutInTransfer,
        jint lutOutGamut, jint lutOutTransfer,
        jboolean warpActive, jfloatArray warpM, jint statsMode,
        jboolean cropActive, jfloatArray cropParams,
        jboolean zebraOn, jint zebraThreshold, jint zebraPeriod,
        jfloat zebraAlpha) {
    gles::DevelopGrade grade;
    std::string parcelError;
    if (!readGradeParcel(env, gradeParcel, &grade, &parcelError)) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageFrameRead,
                 parcelError);
        return nullptr;
    }
    gLastErrorCode = 0;
    gLastErrorStage = kStageFrameRead;
    if (sessionHandle <= 0 || sessionHandle > kMaxPreviewSessions) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 "preview session: invalid session handle "
                 "(recovery: reopen the preview)");
        return nullptr;
    }
    gles::PreviewSession* session = nullptr;
    {
        std::lock_guard<std::mutex> lock(gRegistryMutex);
        session = gPreviewSessions[sessionHandle - 1].get();
    }
    if (session == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 "preview session: session is closed "
                 "(recovery: reopen the preview)");
        return nullptr;
    }
    rawedit::Source* s = sourceFor(clipHandle);
    if (!s) return nullptr;
    try {
        // Decode + frame info on the CALLING thread, the per-stage timing
        // spans ALWAYS collected.
        using SteadyClock = std::chrono::steady_clock;
        const SteadyClock::time_point tDecode0 = SteadyClock::now();
        Entry& e = gEntries[clipHandle - 1];
        const CfaBuffer center = loadRingFrame(*s, e, frameIndex);
        if (center == nullptr) return nullptr; // decode failed (error set)
        const rawedit::FrameInfo info = s->frameInfo(static_cast<size_t>(frameIndex));
        const rawedit::RawMeta& meta = s->rawMeta();
        // Temporal NR — the temporal pair arrives IN the parcel here (the
        // decoded struct), consumed by the merge BEFORE the reduction
        // below, so the reduced mosaic samples the MERGED CFA (the honest
        // placement, decUs covers the merge).
        const CfaBuffer cfa = temporalMergedCfa(
            *s, e, frameIndex, center, info,
            grade.temporalNr, grade.temporalStrength);
        if (cfa == nullptr) return nullptr; // neighbor decode failed
        const SteadyClock::time_point tDecode1 = SteadyClock::now();
        const double decodeUs = elapsedUs(tDecode0, tDecode1);

        // The preview CFA reduction: the SAME function developThumbnail uses
        // (rawedit::reduceCfaBinned, Thumbnail.h; P5 2026-11-25 replaced the
        // old verbatim-cell copy that lived here with the shared binning, so
        // the CPU and GPU previews cannot drift apart). N = 1 hands the
        // decoded frame through untouched (the export guarantee).
        const SteadyClock::time_point tCfa0 = SteadyClock::now();
        // The develop dims: gles::gpuPreviewDevelopDims, the SAME rule the
        // CPU preview's developThumbnail lands on (test_preview_dims).
        const gles::PreviewDevelopDims dims =
            gles::gpuPreviewDevelopDims(info.width, info.height, maxDim);
        const int strideN = dims.stride;
        const uint32_t reducedW = dims.width;
        const uint32_t reducedH = dims.height;
        const std::vector<uint16_t>* reducedCfa = nullptr;
        gles::DevelopGrade effectiveGrade = grade;
        if (strideN <= 1) {
            reducedCfa = cfa.get();
        } else {
            thread_local std::vector<uint16_t> scratch;
            const bool reconstructBeforeBin =
                grade.highlightReconstruction || grade.highlightRecovery;
            const bool reducedOk = reconstructBeforeBin
                ? rawedit::reduceCfaBinnedReconstructed(
                      cfa->data(), info, meta, strideN, grade.keepVignetting,
                      rawLevelsFromParcel(grade), scratch)
                : rawedit::reduceCfaBinned(
                      cfa->data(), info.width, info.height, strideN, scratch);
            if (!reducedOk) {
                setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                         "develop: unsupported — the frame is too small to reduce "
                         "(recovery: re-import the clip)");
                return nullptr;
            }
            if (reconstructBeforeBin) {
                effectiveGrade.highlightReconstruction = false;
                effectiveGrade.highlightRecovery = false;
            }
            reducedCfa = &scratch;
        }
        rawedit::FrameInfo reducedInfo = info;
        reducedInfo.width = reducedW;
        reducedInfo.height = reducedH;
        if (hlDumpPropOn())
            __android_log_print(ANDROID_LOG_INFO, "ritim-hl",
                                "gpu-preview %ux%u (src %ux%u stride %d maxDim %d) recovery %d reconstructBeforeBin %d",
                                reducedW, reducedH, info.width, info.height, strideN, static_cast<int>(maxDim),
                                grade.highlightRecovery ? 1 : 0, strideN > 1 && (grade.highlightReconstruction || grade.highlightRecovery) ? 1 : 0);
        const SteadyClock::time_point tCfa1 = SteadyClock::now();
        const double cfaUs = elapsedUs(tCfa0, tCfa1);

        gles::PreviewFrameRequest req;
        req.cfa = reducedCfa;
        req.info = reducedInfo;
        req.meta = &meta;
        if (effectiveGrade.dcpHandle > 0) {
            req.dcp = gles::DcpRegistry::resolve(
                effectiveGrade.dcpHandle, effectiveGrade.dcpFlags, meta,
                effectiveGrade.asShot, effectiveGrade.tempK, effectiveGrade.tint);
        }
        // Stage 24 LUT + gyro warp: the resolved .cube path (per request,
        // the lutPathFor resolution), the [0,1] strength and the five
        // interpretation ordinals (-1 = the legacy shape); warpActive
        // false = the session skips draw 10 entirely (warpM may be null
        // when inactive).
        req.lutStrength = lutStrength;
        if (lutPath != nullptr) {
            const char* lutChars = env->GetStringUTFChars(lutPath, nullptr);
            if (lutChars != nullptr) {
                req.lutPath.assign(lutChars);
                env->ReleaseStringUTFChars(lutPath, lutChars);
            }
        }
        req.lutRole = lutRole;
        req.lutInGamut = lutInGamut;
        req.lutInTransfer = lutInTransfer;
        req.lutOutGamut = lutOutGamut;
        req.lutOutTransfer = lutOutTransfer;
        req.warpActive = warpActive == JNI_TRUE;
        if (warpM != nullptr && env->GetArrayLength(warpM) >= 9) {
            env->GetFloatArrayRegion(warpM, 0, 9, req.warpM);
        }
        // The stats-readback MODE (A1 async stats, 2026-11-23): the
        // MASTER KILL SWITCH folds here, natively — the toggle can only
        // ever force OFF, never upgrade. The Kotlin side computes the
        // mode per request from scope demand + render class
        // (statsModeFor); clampStatsMode folds any out-of-range jint
        // (negative, >2) to Sync — the safe default and today's behavior.
        req.statsMode = gPreviewStatsEnabled.load(std::memory_order_relaxed)
            ? gles::clampStatsMode(statsMode)
            : gles::StatsReadbackMode::Off;
        // The A2 crop pair (2026-11-23, guide A2): the mapRect'ed parcel
        // copies onto the request beside the statsMode fold — the
        // session's planCrop reads it per render (the dims-dependent
        // geometry is native-only). A null array wears the request's
        // neutral defaults (cropActive false — the identity path), never
        // a misread: the Kotlin seam's non-null rule means null is a
        // caller contract break, and the honest answer is uncropped.
        req.cropActive = cropActive == JNI_TRUE;
        if (cropParams != nullptr) {
            env->GetFloatArrayRegion(cropParams, 0, 5, req.cropParams);
        }
        // The A3 zebra quad (2026-11-23, guide A3): copied onto the
        // request beside the crop pair — the values are Kotlin's own
        // single-sourced constants (ZebraOverlay/FrameHistogram), so
        // this bridge never edits or clamps them; the session's window
        // draw consumes the quad, the stats draw's uZebraOn=0 pin is
        // session-side. zebraOn false renders exactly the pre-A3 frame.
        req.zebraOn = zebraOn == JNI_TRUE;
        req.zebraThreshold = zebraThreshold;
        req.zebraPeriod = zebraPeriod;
        req.zebraAlpha = zebraAlpha;
        const gles::PreviewFrameResult res = session->renderFrame(req, effectiveGrade);
        // The editor suppresses its CPU Image on success. A stats pack
        // (or the stats-off black 1x1 marker) cannot substitute for a
        // presented window frame. Route a failed present to CPU too.
        if (!res.ok || !res.presented) {
            setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                     "preview session render: " + res.detail +
                         " (recovery: the preview falls back to the CPU develop)");
            return nullptr;
        }
        // The published stats pack: [w, h, pixels...] (the SAME shape the
        // CPU preview publishes, so the Compose overlays consume either
        // path unchanged) + the 13-int measurement tail.
        const jsize n = static_cast<jsize>(res.argb8888.size());
        if (res.width == 0 || res.height == 0 ||
            n <= 0 || static_cast<size_t>(n) != res.argb8888.size()) {
            setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                     "preview session render: empty output "
                     "(recovery: reopen the preview)");
            return nullptr;
        }
        // Clamp each span into jint range: a microsecond double from a
        // stalled frame can exceed 2^31, and a negative cast into jint is
        // UB — saturate instead (the trace prints the saturated value,
        // which is itself an honest "this span blew up" signal).
        auto spanToJint = [](double us) -> jint {
            if (!(us > 0.0)) return 0; // covers <= 0 and NaN
            constexpr double kMaxJint = 2147483647.0;
            if (us > kMaxJint) return static_cast<jint>(kMaxJint);
            return static_cast<jint>(us);
        };
        jint tail[13] = {
            static_cast<jint>(info.width), static_cast<jint>(info.height),
            static_cast<jint>(res.developW), static_cast<jint>(res.developH),
            static_cast<jint>(res.surfaceW), static_cast<jint>(res.surfaceH),
            req.statsMode,
            spanToJint(decodeUs), spanToJint(cfaUs),
            spanToJint(res.uploadUs), spanToJint(res.developUs),
            spanToJint(res.presentUs), spanToJint(res.statsUs),
        };
        constexpr jsize kTailLen = 13;
        jintArray arr = env->NewIntArray(n + 2 + kTailLen);
        if (arr == nullptr) return nullptr;
        jint head[2] = {static_cast<jint>(res.width), static_cast<jint>(res.height)};
        env->SetIntArrayRegion(arr, 0, 2, head);
        env->SetIntArrayRegion(arr, 2, n,
            reinterpret_cast<const jint*>(res.argb8888.data()));
        env->SetIntArrayRegion(arr, 2 + n, kTailLen, tail);
        return arr;
    } catch (const std::bad_alloc&) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 "preview session render: out of memory decoding the frame "
                 "(recovery: free memory and retry)");
        return nullptr;
    } catch (const std::exception& e) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 std::string("preview session render: ") + e.what() +
                     " (recovery: reopen the preview)");
        return nullptr;
    }
}

// E0b-4b follow-up: the ENCODED twin of nativePreviewSessionRenderFrameParcel (see the comment inside).
JNIEXPORT jintArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativePreviewSessionRenderYuvParcel(
        JNIEnv* env, jclass, jlong sessionHandle,
        jbyteArray yPlane, jbyteArray cPlane,
        jint width, jint height, jint stride, jint uvStride, jint bitDepth, jboolean fullRange,
        jint matrix, jint transfer, jint primaries, jint reduce,
        jfloatArray gradeParcel,
        jstring lutPath, jfloat lutStrength,
        jint lutRole, jint lutInGamut, jint lutInTransfer,
        jint lutOutGamut, jint lutOutTransfer,
        jboolean warpActive, jfloatArray warpM, jint statsMode,
        jboolean cropActive, jfloatArray cropParams,
        jboolean zebraOn, jint zebraThreshold, jint zebraPeriod,
        jfloat zebraAlpha) {
    gles::DevelopGrade grade;
    std::string parcelError;
    if (!readGradeParcel(env, gradeParcel, &grade, &parcelError)) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageFrameRead,
                 parcelError);
        return nullptr;
    }
    gLastErrorCode = 0;
    gLastErrorStage = kStageFrameRead;
    if (sessionHandle <= 0 || sessionHandle > kMaxPreviewSessions) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 "preview session: invalid session handle "
                 "(recovery: reopen the preview)");
        return nullptr;
    }
    gles::PreviewSession* session = nullptr;
    {
        std::lock_guard<std::mutex> lock(gRegistryMutex);
        session = gPreviewSessions[sessionHandle - 1].get();
    }
    if (session == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 "preview session: session is closed "
                 "(recovery: reopen the preview)");
        return nullptr;
    }
    if (yPlane == nullptr || cPlane == nullptr || width <= 0 || height <= 0 || reduce < 1) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageFrameRead,
                 "preview session (encoded): the decoded planes are missing "
                 "(recovery: the preview falls back to the CPU develop)");
        return nullptr;
    }
    // E0b-4b follow-up (2026-11-25): the ENCODED frame's door into the PREVIEW session, so an encoded clip can
    // present through the GPU window (SurfaceView) like MCRAW does instead of reading the frame back into a
    // bitmap. Same chain, same window/stats/crop/zebra passes (the session's runJob is source-agnostic: it calls
    // pipeline.draw(req)); only the input differs: the YUV planes replace the CFA. Exposure/temp/tint ride the
    // YUV pass and the tone-band fields are zeroed exactly like nativeDevelopSessionRenderYuvParcel (the encoded
    // chain ignores stages 9-20; EncodedToneBridge drives highlights/shadows through the node chain instead).
    const jsize yLen = env->GetArrayLength(yPlane);
    const jsize cLen = env->GetArrayLength(cPlane);
    std::string lutPathStr;
    if (lutPath != nullptr) {
        const char* lutChars = env->GetStringUTFChars(lutPath, nullptr);
        if (lutChars != nullptr) { lutPathStr.assign(lutChars); env->ReleaseStringUTFChars(lutPath, lutChars); }
    }
    jfloat warpCopy[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    if (warpM != nullptr) env->GetFloatArrayRegion(warpM, 0, 9, warpCopy);
    jfloat cropCopy[5] = {0, 0, 1, 1, 0};
    if (cropParams != nullptr) env->GetFloatArrayRegion(cropParams, 0, 5, cropCopy);
    jbyte* y = static_cast<jbyte*>(env->GetPrimitiveArrayCritical(yPlane, nullptr));
    if (y == nullptr) return nullptr;
    jbyte* c = static_cast<jbyte*>(env->GetPrimitiveArrayCritical(cPlane, nullptr));
    if (c == nullptr) {
        env->ReleasePrimitiveArrayCritical(yPlane, y, JNI_ABORT);
        return nullptr;
    }
    gles::PreviewFrameResult res;
    std::string errDetail;
    int errCode = 0;
    gles::PreviewFrameRequest req;
    try {
        static const rawedit::RawMeta kNoMeta{};
        gles::EncodedYuvInput in;
        in.y = reinterpret_cast<const uint8_t*>(y);
        in.yLen = static_cast<size_t>(yLen);
        in.c = reinterpret_cast<const uint8_t*>(c);
        in.cLen = static_cast<size_t>(cLen);
        in.params.width = width; in.params.height = height;
        in.params.stride = stride; in.params.uvStride = uvStride;
        in.params.bitDepth = bitDepth; in.params.fullRange = fullRange != JNI_FALSE;
        in.params.matrix = matrix; in.params.transfer = transfer; in.params.primaries = primaries;
        in.params.reduce = reduce;
        in.params.exposureEv = grade.exposureEv;
        in.params.tempK = grade.tempK;
        in.params.tint = grade.tint;
        gles::DevelopGrade g = grade;
        g.exposureEv = 0.0f; g.tempK = 5600.0f; g.tint = 0.0f; g.asShot = true;
        g.temporalNr = false; g.temporalStrength = 0.0f;
        // 12-parity (night 2026-11-28): see developEncodedYuv's comment — a McrawProxy
        // frame (transfer 4, an MCRAW clip's neutral develop proxy) keeps its Stage 9-20
        // fields so the preview window door runs the same tone math the original's own
        // session runs; every other transfer keeps the encoded zeroing verbatim.
        if (transfer != 4) {
            g.highlights = 0.0f; g.blackPoint = 0.0f; g.whitePoint = 0.0f; g.shadows = 0.0f;
            g.midtones = 0.0f; g.contrast = 0.0f; g.saturation = 0.0f;
            g.wheelShadowX = 0.0f; g.wheelShadowY = 0.0f; g.wheelMidX = 0.0f; g.wheelMidY = 0.0f;
            g.wheelHighX = 0.0f; g.wheelHighY = 0.0f;
            g.splitShadowHue = -1.0f; g.splitHighlightHue = -1.0f; g.splitBalance = 0.0f;
        }
        req.yuv = &in;
        // BULGU 2: the bypass tail — the log codes pass the TAIL unchanged
        // (uOetf 0), never a second gamma (see developEncodedYuv's comment).
        req.logBypassTail = transfer == 5;
        req.meta = &kNoMeta;
        req.info.width = static_cast<uint32_t>((width + reduce - 1) / reduce);
        req.info.height = static_cast<uint32_t>((height + reduce - 1) / reduce);
        req.lutStrength = lutStrength;
        req.lutPath = lutPathStr;
        req.lutRole = lutRole;
        req.lutInGamut = lutInGamut;
        req.lutInTransfer = lutInTransfer;
        req.lutOutGamut = lutOutGamut;
        req.lutOutTransfer = lutOutTransfer;
        req.warpActive = false;  // an encoded clip has no gyro warp
        req.statsMode = gPreviewStatsEnabled.load(std::memory_order_relaxed)
            ? gles::clampStatsMode(statsMode)
            : gles::StatsReadbackMode::Off;
        req.cropActive = cropActive == JNI_TRUE;
        for (int i = 0; i < 5; ++i) req.cropParams[i] = cropCopy[i];
        req.zebraOn = zebraOn == JNI_TRUE;
        req.zebraThreshold = zebraThreshold;
        req.zebraPeriod = zebraPeriod;
        req.zebraAlpha = zebraAlpha;
        res = session->renderFrame(req, g);
    } catch (const std::bad_alloc&) {
        errCode = 2;
        errDetail = "preview session render (encoded): out of memory (recovery: free memory and retry)";
    } catch (const std::exception& e) {
        errCode = 2;
        errDetail = std::string("preview session render (encoded): ") + e.what() + " (recovery: reopen the preview)";
    }
    env->ReleasePrimitiveArrayCritical(cPlane, c, JNI_ABORT);
    env->ReleasePrimitiveArrayCritical(yPlane, y, JNI_ABORT);
    if (errCode != 0) {
        setError(errCode == 2 ? static_cast<int>(rawedit::ErrorCode::IoError) : static_cast<int>(rawedit::ErrorCode::Unsupported),
                 kStageDevelop, errDetail);
        return nullptr;
    }
    if (!res.ok || !res.presented) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 "preview session render (encoded): " + res.detail +
                     " (recovery: the preview falls back to the CPU develop)");
        return nullptr;
    }
    const jsize n = static_cast<jsize>(res.argb8888.size());
    if (res.width == 0 || res.height == 0 || n <= 0 || static_cast<size_t>(n) != res.argb8888.size()) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 "preview session render (encoded): empty output (recovery: reopen the preview)");
        return nullptr;
    }
    auto spanToJint = [](double us) -> jint {
        if (!(us > 0.0)) return 0;
        constexpr double kMaxJint = 2147483647.0;
        if (us > kMaxJint) return static_cast<jint>(kMaxJint);
        return static_cast<jint>(us);
    };
    jint tail[13] = {
        static_cast<jint>(width), static_cast<jint>(height),
        static_cast<jint>(res.developW), static_cast<jint>(res.developH),
        static_cast<jint>(res.surfaceW), static_cast<jint>(res.surfaceH),
        req.statsMode,
        0, 0,  // decode / CFA spans: the encoded decode happens on the Kotlin side
        spanToJint(res.uploadUs), spanToJint(res.developUs),
        spanToJint(res.presentUs), spanToJint(res.statsUs),
    };
    constexpr jsize kTailLen = 13;
    jintArray arr = env->NewIntArray(n + 2 + kTailLen);
    if (arr == nullptr) return nullptr;
    jint head[2] = {static_cast<jint>(res.width), static_cast<jint>(res.height)};
    env->SetIntArrayRegion(arr, 0, 2, head);
    env->SetIntArrayRegion(arr, 2, n, reinterpret_cast<const jint*>(res.argb8888.data()));
    env->SetIntArrayRegion(arr, 2 + n, kTailLen, tail);
    return arr;
}

JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativePreviewSessionClose(
        JNIEnv*, jclass, jlong sessionHandle) {
    if (sessionHandle <= 0 || sessionHandle > kMaxPreviewSessions) return;
    std::lock_guard<std::mutex> lock(gRegistryMutex);
    gPreviewSessions[sessionHandle - 1].reset();
}

// ---- color model v2 F1-6: the NODES/DRT doors (preview session) ---------------
//
// The JNI wrappers around the F1-5 session doors (GlesPreviewSession.h):
//   nativePreviewSessionInitNodes(handle, nodesSource, vertexSource,
//                                 tailDrtSource) -> [ok(0/1),
//     fragmentUniformVectors, textureImageUnits]
//   nativePreviewSessionSetColorModelChain(handle, chainWire, drtUniforms)
//       -> boolean
//
// InitNodes compiles the two F1-5 programs (the Kotlin single-source-of-
// truth texts, host-validated BEFORE the session ever opens) and answers
// the two device limits F1-5 queried (GL_MAX_FRAGMENT_UNIFORM_VECTORS /
// GL_MAX_TEXTURE_IMAGE_UNITS — the inventory §1.3's finding was that no
// existing pass queried them). The limits ride the answer even on
// failure (zeros then — NodesLimits' own shape), so one call is the
// whole capability verdict.
//
// SetColorModelChain carries the grade's node chain on the WIRE (the flat
// FloatArray NodeChainWire.kt encodes: raw knobs + curve control points
// + the output block header) plus, for the OpenDRT output, the
// pre-resolved 77-float uniform block (the Kotlin OpenDrtPacks resolver —
// the same pre-compiled-packs rule the compiled node packs ride; the
// ".so does not resolve presets" seam the F1-5 header documents). The
// wire decodes into rawedit::GradeNode values HERE (one decode, the
// GradeParcel rule) and the session deep-copies them; nodeCount 0 +
// mode 0 CLEARS the chain state — the legacy fast path, the K2 lock.
// A node-LUT-carrying chain is refused HERE honestly as well: the wire
// refuses it Kotlin-side first, and this second lock keeps a fabricated
// call from smuggling a LUT-bearing chain into the borrowed-pointer
// contract (the Lut objects stay the caller's; none were resolved).

JNIEXPORT jintArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativePreviewSessionInitNodes(
        JNIEnv* env, jclass, jlong sessionHandle,
        jstring nodesSource, jstring vertexSource, jstring tailDrtSource) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageOpen;
    gles::PreviewSession* session = nullptr;
    {
        std::lock_guard<std::mutex> lock(gRegistryMutex);
        if (sessionHandle > 0 && sessionHandle <= kMaxPreviewSessions) {
            session = gPreviewSessions[sessionHandle - 1].get();
        }
    }
    if (session == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "preview session nodes init: session is closed "
                 "(recovery: reopen the preview)");
        return nullptr;
    }
    // The three sources, the nativePreviewSessionOpen pattern (copy then
    // release; null chars = JNI OOM).
    const char* chars[3] = {nullptr, nullptr, nullptr};
    std::string texts[3];
    jstring sources[3] = {nodesSource, vertexSource, tailDrtSource};
    const char* names[3] = {"nodes", "vertex", "tail-drt"};
    for (int i = 0; i < 3; ++i) {
        chars[i] = env->GetStringUTFChars(sources[i], nullptr);
        if (chars[i] == nullptr) {
            setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                     std::string("preview session nodes init: out of memory reading the ") +
                         names[i] + " source (recovery: free memory and retry)");
            // Release the ones acquired before the OOM (chars[i] failed —
            // nothing acquired there).
            for (int j = 0; j < i; ++j) env->ReleaseStringUTFChars(sources[j], chars[j]);
            return nullptr;
        }
        texts[i] = chars[i];
    }
    for (int i = 0; i < 3; ++i) {
        env->ReleaseStringUTFChars(sources[i], chars[i]);
    }
    gles::GpuDevelopPipeline::NodesLimits limits;
    std::string detail;
    const bool ok = session->initNodes(texts[0], texts[1], texts[2], &limits, &detail);
    if (!ok) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                 "preview session nodes init: " + (detail.empty() ? std::string("compile failed") : detail) +
                     " (recovery: the preview falls back to the CPU path)");
    }
    jint out[3] = {ok ? 1 : 0, limits.fragmentUniformVectors, limits.textureImageUnits};
    jintArray arr = env->NewIntArray(3);
    if (arr == nullptr) return nullptr;
    env->SetIntArrayRegion(arr, 0, 3, out);
    return arr;
}

// F1-8e: the async OpenDRT bake's redraw hook. [listener] is a java.lang.Runnable the bake thread runs
// ONCE per table the async bake published (post-only: the Kotlin side posts one redraw to the main
// thread). Null clears it. The global ref lives exactly as long as the callback object (the pipeline
// drops the callback on clear/close), and is released through a thread-attached deleter.
namespace {
struct DrtListenerRef {
    JavaVM* vm = nullptr;
    jobject runnable = nullptr;
    jmethodID run = nullptr;
    ~DrtListenerRef() {
        if (vm == nullptr || runnable == nullptr) return;
        JNIEnv* env = nullptr;
        bool attached = false;
        if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
            if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
            attached = true;
        }
        env->DeleteGlobalRef(runnable);
        if (attached) vm->DetachCurrentThread();
    }
};
}  // namespace

JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativePreviewSessionSetDrtReadyListener(
        JNIEnv* env, jclass, jlong sessionHandle, jobject listener) {
    gles::PreviewSession* session = nullptr;
    {
        std::lock_guard<std::mutex> lock(gRegistryMutex);
        if (sessionHandle > 0 && sessionHandle <= kMaxPreviewSessions) {
            session = gPreviewSessions[sessionHandle - 1].get();
        }
    }
    if (session == nullptr) return;
    if (listener == nullptr) {
        session->setDrtReadyCallback({});
        return;
    }
    auto ref = std::make_shared<DrtListenerRef>();
    if (env->GetJavaVM(&ref->vm) != JNI_OK) return;
    jclass cls = env->GetObjectClass(listener);
    ref->run = env->GetMethodID(cls, "run", "()V");
    env->DeleteLocalRef(cls);
    if (ref->run == nullptr) return;
    ref->runnable = env->NewGlobalRef(listener);
    session->setDrtReadyCallback([ref]() {
        JNIEnv* cbEnv = nullptr;
        bool attached = false;
        if (ref->vm->GetEnv(reinterpret_cast<void**>(&cbEnv), JNI_VERSION_1_6) != JNI_OK) {
            if (ref->vm->AttachCurrentThread(&cbEnv, nullptr) != JNI_OK) return;
            attached = true;
        }
        cbEnv->CallVoidMethod(ref->runnable, ref->run);
        if (cbEnv->ExceptionCheck()) cbEnv->ExceptionClear();
        if (attached) ref->vm->DetachCurrentThread();
    });
}

JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativePreviewSessionSetManualRotation(
        JNIEnv*, jclass, jlong sessionHandle, jint rotationDeg) {
    gles::PreviewSession* session = nullptr;
    {
        std::lock_guard<std::mutex> lock(gRegistryMutex);
        if (sessionHandle > 0 && sessionHandle <= kMaxPreviewSessions) {
            session = gPreviewSessions[sessionHandle - 1].get();
        }
    }
    if (session != nullptr) {
        session->setManualRotation(static_cast<int>(rotationDeg));
    }
}

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativePreviewSessionSetColorModelChain(
        JNIEnv* env, jclass, jlong sessionHandle, jfloatArray chainWire,
        jfloatArray drtUniforms) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageOpen;
    gles::PreviewSession* session = nullptr;
    {
        std::lock_guard<std::mutex> lock(gRegistryMutex);
        if (sessionHandle > 0 && sessionHandle <= kMaxPreviewSessions) {
            session = gPreviewSessions[sessionHandle - 1].get();
        }
    }
    if (session == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "preview session color chain: session is closed "
                 "(recovery: reopen the preview)");
        return JNI_FALSE;
    }
    gles::NodeChainDecoded decoded;
    std::string wireError;
    if (!readNodeChainWire(env, chainWire, &decoded, &wireError)) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                 "preview session color chain: " + wireError);
        return JNI_FALSE;
    }
    // WP 5.8: HSL curves have no GPU leg yet; refuse so the caller's CPU arm renders the chain.
    if (gles::nodeChainNeedsCpu(decoded)) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                 "preview session color chain: HSL curves render on the CPU path "
                 "(recovery: the CPU arm serves this frame)");
        return JNI_FALSE;
    }
    // The DRT uniform block: required for outputMode 1 (the pipeline's
    // own contract; the session re-checks), ignored for legacy.
    std::vector<float> drt;
    if (decoded.outputMode == 1) {
        if (drtUniforms == nullptr) {
            setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                     "preview session color chain: the OpenDRT output needs "
                     "its uniform pack (recovery: resolve it with OpenDrtPacks.resolve)");
            return JNI_FALSE;
        }
        const jsize drtLen = env->GetArrayLength(drtUniforms);
        if (drtLen != gles::GpuDevelopPipeline::kDrtPackSlots) {
            setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                     "preview session color chain: the DRT uniform pack has " +
                         std::to_string(drtLen) + " floats, needs " +
                         std::to_string(gles::GpuDevelopPipeline::kDrtPackSlots));
            return JNI_FALSE;
        }
        drt.assign(static_cast<size_t>(drtLen), 0.0f);
        env->GetFloatArrayRegion(drtUniforms, 0, drtLen, drt.data());
        // The baked route: the pack carries the OpenDRT spec after the Kotlin floats (look, tonescale, cwp,
        // cwpLimit, grey, display) so the pipeline can bake its table from core's own transform.
        drt.push_back(static_cast<float>(decoded.drtLook));
        drt.push_back(static_cast<float>(decoded.drtTonescale));
        drt.push_back(static_cast<float>(decoded.drtCwp));
        drt.push_back(decoded.drtCwpLimit);
        drt.push_back(decoded.drtGrey);
        drt.push_back(static_cast<float>(decoded.drtDisplay));
    }
    // The chain hash: the DECODED values' content key (the session's
    // revision cache key; matching setColorModelChain's contract — "the
    // same values in the same order hash the same"). Computed from the
    // canonical wire floats so it agrees with the Kotlin-side
    // NodeChainWire.chainHash (both hash the SAME bytes).
    const jsize wireLen = env->GetArrayLength(chainWire);
    std::vector<float> wireBuf(static_cast<size_t>(wireLen));
    env->GetFloatArrayRegion(chainWire, 0, wireLen, wireBuf.data());
    uint64_t h = 1469598103934665603ull;
    for (float f : wireBuf) {
        uint32_t bits;
        std::memcpy(&bits, &f, sizeof(bits));
        for (int i = 0; i < 4; ++i) {
            h ^= (bits >> (8 * i)) & 0xffu;
            h *= 1099511628211ull;
        }
    }
    std::string detail;
    const bool ok = session->setColorModelChain(
        decoded.nodes.empty() ? nullptr : decoded.nodes.data(),
        decoded.nodeCount, decoded.outputMode,
        drt.empty() ? nullptr : drt.data(), h, &detail);
    if (!ok) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                 "preview session color chain: " + detail);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// E0b-4b follow-up: the develop session's NODES chain doors (the preview session's pair, mirrored).
// InitNodes compiles the NODES / TAIL-DRT programs on the session's GL thread; SetColorModelChain carries the
// grade's node chain on the same wire the preview session reads, so the encoded GPU door keeps nodes on the GPU.

JNIEXPORT jintArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeDevelopSessionInitNodes(
        JNIEnv* env, jclass, jlong sessionHandle,
        jstring nodesSource, jstring vertexSource, jstring tailDrtSource) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageOpen;
    gles::DevelopSession* session = nullptr;
    {
        std::lock_guard<std::mutex> lock(gRegistryMutex);
        if (sessionHandle > 0 && sessionHandle <= kMaxDevelopSessions) {
            session = gDevelopSessions[sessionHandle - 1].get();
        }
    }
    if (session == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "develop session nodes init: session is closed "
                 "(recovery: reopen the export)");
        return nullptr;
    }
    // The three sources, the nativePreviewSessionOpen pattern (copy then
    // release; null chars = JNI OOM).
    const char* chars[3] = {nullptr, nullptr, nullptr};
    std::string texts[3];
    jstring sources[3] = {nodesSource, vertexSource, tailDrtSource};
    const char* names[3] = {"nodes", "vertex", "tail-drt"};
    for (int i = 0; i < 3; ++i) {
        chars[i] = env->GetStringUTFChars(sources[i], nullptr);
        if (chars[i] == nullptr) {
            setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                     std::string("develop session nodes init: out of memory reading the ") +
                         names[i] + " source (recovery: free memory and retry)");
            // Release the ones acquired before the OOM (chars[i] failed —
            // nothing acquired there).
            for (int j = 0; j < i; ++j) env->ReleaseStringUTFChars(sources[j], chars[j]);
            return nullptr;
        }
        texts[i] = chars[i];
    }
    for (int i = 0; i < 3; ++i) {
        env->ReleaseStringUTFChars(sources[i], chars[i]);
    }
    gles::GpuDevelopPipeline::NodesLimits limits;
    std::string detail;
    const bool ok = session->initNodes(texts[0], texts[1], texts[2], &limits, &detail);
    if (!ok) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                 "develop session nodes init: " + (detail.empty() ? std::string("compile failed") : detail) +
                     " (recovery: the CPU develop takes the frame)");
    }
    jint out[3] = {ok ? 1 : 0, limits.fragmentUniformVectors, limits.textureImageUnits};
    jintArray arr = env->NewIntArray(3);
    if (arr == nullptr) return nullptr;
    env->SetIntArrayRegion(arr, 0, 3, out);
    return arr;
}

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeDevelopSessionSetColorModelChain(
        JNIEnv* env, jclass, jlong sessionHandle, jfloatArray chainWire,
        jfloatArray drtUniforms) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageOpen;
    gles::DevelopSession* session = nullptr;
    {
        std::lock_guard<std::mutex> lock(gRegistryMutex);
        if (sessionHandle > 0 && sessionHandle <= kMaxDevelopSessions) {
            session = gDevelopSessions[sessionHandle - 1].get();
        }
    }
    if (session == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageOpen,
                 "develop session color chain: session is closed "
                 "(recovery: reopen the export)");
        return JNI_FALSE;
    }
    gles::NodeChainDecoded decoded;
    std::string wireError;
    if (!readNodeChainWire(env, chainWire, &decoded, &wireError)) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                 "develop session color chain: " + wireError);
        return JNI_FALSE;
    }
    // WP 5.8: HSL curves have no GPU leg yet; refuse so the caller's CPU arm renders the chain.
    if (gles::nodeChainNeedsCpu(decoded)) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                 "develop session color chain: HSL curves render on the CPU path "
                 "(recovery: the CPU arm serves this frame)");
        return JNI_FALSE;
    }
    // The DRT uniform block: required for outputMode 1 (the pipeline's
    // own contract; the session re-checks), ignored for legacy.
    std::vector<float> drt;
    if (decoded.outputMode == 1) {
        if (drtUniforms == nullptr) {
            setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                     "develop session color chain: the OpenDRT output needs "
                     "its uniform pack (recovery: resolve it with OpenDrtPacks.resolve)");
            return JNI_FALSE;
        }
        const jsize drtLen = env->GetArrayLength(drtUniforms);
        if (drtLen != gles::GpuDevelopPipeline::kDrtPackSlots) {
            setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                     "develop session color chain: the DRT uniform pack has " +
                         std::to_string(drtLen) + " floats, needs " +
                         std::to_string(gles::GpuDevelopPipeline::kDrtPackSlots));
            return JNI_FALSE;
        }
        drt.assign(static_cast<size_t>(drtLen), 0.0f);
        env->GetFloatArrayRegion(drtUniforms, 0, drtLen, drt.data());
        // The baked route: the pack carries the OpenDRT spec after the Kotlin floats (look, tonescale, cwp,
        // cwpLimit, grey, display) so the pipeline can bake its table from core's own transform.
        drt.push_back(static_cast<float>(decoded.drtLook));
        drt.push_back(static_cast<float>(decoded.drtTonescale));
        drt.push_back(static_cast<float>(decoded.drtCwp));
        drt.push_back(decoded.drtCwpLimit);
        drt.push_back(decoded.drtGrey);
        drt.push_back(static_cast<float>(decoded.drtDisplay));
    }
    // The chain hash: the DECODED values' content key (the session's
    // revision cache key; matching setColorModelChain's contract — "the
    // same values in the same order hash the same"). Computed from the
    // canonical wire floats so it agrees with the Kotlin-side
    // NodeChainWire.chainHash (both hash the SAME bytes).
    const jsize wireLen = env->GetArrayLength(chainWire);
    std::vector<float> wireBuf(static_cast<size_t>(wireLen));
    env->GetFloatArrayRegion(chainWire, 0, wireLen, wireBuf.data());
    uint64_t h = 1469598103934665603ull;
    for (float f : wireBuf) {
        uint32_t bits;
        std::memcpy(&bits, &f, sizeof(bits));
        for (int i = 0; i < 4; ++i) {
            h ^= (bits >> (8 * i)) & 0xffu;
            h *= 1099511628211ull;
        }
    }
    std::string detail;
    const bool ok = session->setColorModelChain(
        decoded.nodes.empty() ? nullptr : decoded.nodes.data(),
        decoded.nodeCount, decoded.outputMode,
        drt.empty() ? nullptr : drt.data(), h, &detail);
    if (!ok) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageOpen,
                 "develop session color chain: " + detail);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// Stabilization zoom probe (audit fix 2026-11-12, Fix 5) -----------------------
//
// The zoom-limit honesty readout behind the Stabilization group's status
// line: evaluates the CLIP-WIDE plan for the six flat request params —
// the identical stabilizationFrameFor the renders run — and returns the
// plan's numbers WITHOUT warping anything:
//
//   [0] requiredZoom  (unclamped static-crop need, >= 1.0)
//   [1] appliedZoom   (after the user's zoomLimit clamp)
//   [2] statusInt     (frame 0's StabilizationStatus: Ok=0, Off=1, NoImu=2,
//                      Unsynced=3, LowOverlap=4, IntrinsicsAssumed=5 — the
//                      core Stabilization.h enum order; the Kotlin mirror
//                      documents the same list)
//   [3] syncKind      (the sync verdict the plan rode, M5 commit b:
//                      0 = manual trim / no anchor, 1 = the anchored
//                      estimate, 2 = the optically refined offset — the
//                      stabSyncKindName mirror; the pre-M5 array ended
//                      here at [2], so existing `size >= 3` readers keep
//                      working unchanged)
//   [4] syncOffsetMs  (the offset the plan rode, ms — the timing line's
//                      offsetMs, the same number)
//   [5] syncBoundMs   (the estimate's error bound, ms — the "±N" the
//                      status line renders)
//
// or nullptr when there is no verdict to show: a bad handle (the
// nativeFramePtsUs silent-null precedent), no gyro log attached (null/empty
// path — resolveGyro's honest no-op), or a .gcsv parse failure (error state
// set, like a failing render — the next native call resets it per the
// entry-point convention). The UI shows NO readout on null — never a
// fabricated zoom.
//
// WHY THE PROBE IS CHEAP AND TIER-FREE: the plan evaluation is the same
// one the renders pay (~0.2 ms on the 4K fixture, PreviewTiers' measured
// table) and the zooms are BUFFER-INDEPENDENT — focalLengthPxFromEquivalent
// scales the pixel focal linearly with the buffer width and staticCropZoom
// is a dimensionless corner-coverage ratio, so evaluating at the clip's
// RECORDED CFA dims (frameInfo(0).width/height) yields the same
// required/applied zooms any preview tier or the full-res export would.
// One probe per settle covers every tier. THE M5 EXCEPTION: with the
// sync-refine toggle on, a probe MISS pays the once-per-key optical
// refinement (~seconds class host) — deliberately, because the probe is
// the settle-time plan builder; the renders after it serve the warmed
// cache, and the probe's [3..5] fields are exactly how the UI reads the
// refined verdict without re-running anything.
//
// THREADING (binding): like every session native call this MUST run on the
// session's engine thread — resolveGyro's gyro cache and the error state
// are thread_local. The Kotlin seam (PreviewSession.stabZoomProbe) confines
// it via engine.execute exactly like framePtsUs; the probe never runs from
// any other thread.

JNIEXPORT jdoubleArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeStabZoomProbe(
        JNIEnv* env, jclass, jlong handle, jstring gyroPath,
        jint stabMode, jfloat stabStrength, jfloat stabZoomLimit,
        jfloat stabFocalMm, jfloat stabTrimMs) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageDevelop;
    rawedit::Source* s = sourceFor(handle);
    if (!s) return nullptr; // dead session: no verdict, silently

    // The gyro resolves exactly like a render's: the thread-local cache
    // (warm after the first render), false only on a parse failure.
    const GyroArtifacts* gyro = nullptr;
    if (!resolveGyro(env, gyroPath, &gyro)) return nullptr; // error set
    if (gyro == nullptr) return nullptr; // no log attached: no verdict

    // The clip's recorded CFA dims as the evaluation buffer: any dims give
    // the same zooms (the scale invariant above), so the source's own
    // dimensions are the honest choice. frameInfo is metadata-only — no
    // decode, no cache touch.
    const rawedit::FrameInfo info0 = s->frameInfo(0);
    const int bufW = info0.width;
    const int bufH = info0.height;

    // The full plan evaluation the renders run, frame 0, measure filled:
    // requiredZoom/appliedZoom are clip-wide (the static crop is one
    // number over the whole q_rel list), status is frame 0's own verdict.
    // The handle's Entry plan cache rides along (the 2026-11-13 perf
    // fix): a probe at the same request + recorded dims as a previous
    // probe or render SERVES from it, and a first probe WARMS it for the
    // renders that follow — the probe is the settle-time plan builder.
    StabRequest req = stabRequestOf(stabMode, stabStrength, stabZoomLimit,
                                    stabFocalMm, stabTrimMs);
    req.asyncRefine = true;  // UI readout: never block
    rawedit::StabilizationFrame frame;
    StabMeasure measure;
    stabilizationFrameFor(req, *s, /*frameIndex=*/0, bufW, bufH, gyro,
                          &frame, &measure, &gEntries[handle - 1].stabPlan);

    const double out[6] = {
        measure.requiredZoom,
        measure.appliedZoom,
        static_cast<double>(static_cast<int>(measure.status)),
        static_cast<double>(measure.syncKind),
        measure.syncOffsetMs,
        measure.syncBoundMs,
    };
    jdoubleArray result = env->NewDoubleArray(6);
    if (result == nullptr) return nullptr;
    env->SetDoubleArrayRegion(result, 0, 6, out);
    return result;
}

// Gyro warp resolver (the GPU port's commit b) ----------------------------------
//
// The dispatch-side half of the gyro warp port: the CPU path resolves the
// plan and warps inside applyStabilization, but the GPU sessions consume the
// warp as a fragment pass whose only inputs are (warpActive, warpM[9]). This
// entry resolves the frame's stabilization plan — the IDENTICAL
// stabilizationFrameFor evaluation the CPU renders run, riding the handle's
// Entry plan cache — and returns the fragment pass's two inputs pre-folded:
//
//   [0]  active  (1.0 = draw the warp pass with M; 0.0 = skip it — the
//                 session's identity no-draw rule)
//   [1..9]  M    (row-major composite M = Hinv * S, narrowed to floats —
//                 the upload layout the session's transpose=GL_TRUE tap
//                 reproduces the CPU row-major composition with)
//
// THE FOLDS (every CPU no-op in warpFrame's fast paths, resolved here so
// the session never draws a resample that the CPU would have skipped):
// stabWarps false (Off / NoImu / Unsynced — identity H + zoom 1), a
// non-finite zoom, the byte-identical identity case (H exactly identity AND
// zoom == 1 — the CPU returns src untouched), and a singular H (matInv
// fails) all fold into active=0.0 with an identity M, exactly the honest
// no-ops applyStabilization takes. A zoom below 1 clamps to 1 (a warp may
// not magnify the frame — the CPU's own clamp).
//
// [maxDim] is the render's buffer tier (0 = full res, the export path and
// the develop readback; the preview path passes the tier's own maxDim). The
// resolver computes the dims the session will ACTUALLY warp — strideFor on
// the frame's recorded info, then the preview seam's own reduction math —
// because the pixel focal (and therefore H) derives from the buffer width:
// evaluating the plan at any other dims would hand the pass a homography
// for a different buffer. frameInfo is metadata-only — no decode, no cache
// touch.
//
// Returns nullptr when there is no verdict: a dead handle (silently — the
// caller's session render will fail on its own handle check), a null gyro
// path (stabilization off / no attachment — resolveGyro's honest no-log
// degrade) or a .gcsv parse failure (error state set, like a failing
// render). The Kotlin dispatch folds null into warpActive=false with the
// identity M — never a fabricated warp.
//
// THREADING (binding): like every session native call this MUST run on the
// session's engine thread — resolveGyro's gyro cache and the error state
// are thread_local, and the Entry plan cache it warms rides the same
// one-thread contract. The Kotlin seam confines it exactly like the render
// calls themselves.

JNIEXPORT jfloatArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeStabWarpResolve(
        JNIEnv* env, jclass, jlong handle, jstring gyroPath,
        jint stabMode, jfloat stabStrength, jfloat stabZoomLimit,
        jfloat stabFocalMm, jfloat stabTrimMs,
        jint frameIndex, jint maxDim, jboolean asyncRefine) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageDevelop;
    rawedit::Source* s = sourceFor(handle);
    if (!s) return nullptr; // dead session: no verdict, silently

    // The gyro resolves exactly like a render's (the probe's idiom): the
    // thread-local cache, false only on a parse failure (error set — null
    // return, the caller folds inactive), null artifacts = no log
    // attached = inactive.
    const GyroArtifacts* gyro = nullptr;
    if (!resolveGyro(env, gyroPath, &gyro)) return nullptr; // error set
    if (gyro == nullptr) return nullptr; // no log: inactive, no verdict

    // The dims the session will warp: the preview seam's own reduction
    // math over the frame's recorded info, so H is computed at the buffer
    // the fragment pass samples (the pixel focal scales with width).
    const rawedit::FrameInfo info = s->frameInfo(static_cast<size_t>(frameIndex));
    // gles::gpuPreviewDevelopDims: the exact dims the preview session
    // develops (single-sourced, GPU preview blit fix 2026-11-30).
    const gles::PreviewDevelopDims dims =
        gles::gpuPreviewDevelopDims(info.width, info.height, maxDim);
    const int bufW = static_cast<int>(dims.width);
    const int bufH = static_cast<int>(dims.height);
    if (bufW <= 0 || bufH <= 0) return nullptr; // no recorded dims: inactive

    // The full plan evaluation the CPU renders run, at the session's own
    // dims, riding the handle's Entry plan cache (once per key change, the
    // 2026-11-13 perf fix — the resolver runs per frame, so the cache is
    // what keeps it cheap).
    StabRequest req = stabRequestOf(stabMode, stabStrength, stabZoomLimit,
                                    stabFocalMm, stabTrimMs);
    req.asyncRefine = asyncRefine == JNI_TRUE;
    rawedit::StabilizationFrame frame;
    StabMeasure measure;
    bool planFromCache = false;
    const bool debug = gStabDebugLog.load(std::memory_order_relaxed);
    const auto planStart = std::chrono::steady_clock::now();
    stabilizationFrameFor(req, *s, frameIndex, bufW, bufH, gyro, &frame,
                         debug ? &measure : nullptr,
                         &gEntries[handle - 1].stabPlan,
                         debug ? &planFromCache : nullptr);
    const auto planEnd = std::chrono::steady_clock::now();

    // The CPU fold, decided here so the session never draws what the CPU
    // would have skipped: refusing status, non-finite zoom, the exact
    // identity (H == I AND zoom == 1 — warpFrame's byte-identical fast
    // path), and a singular H all mean no draw.
    bool active = stabWarps(frame);
    double zoom = frame.zoom;
    bool identity = true;
    for (int i = 0; i < 9; ++i) {
        const double want = i == 0 || i == 4 || i == 8 ? 1.0 : 0.0;
        if (frame.h[i] != want) {
            identity = false;
            break;
        }
    }
    if (identity && zoom == 1.0) active = false;
    if (!std::isfinite(zoom)) active = false;
    if (zoom < 1.0) zoom = 1.0; // a warp may not magnify (the CPU clamp)

    double m[9] = {1.0, 0.0, 0.0,
                   0.0, 1.0, 0.0,
                   0.0, 0.0, 1.0};
    if (active) {
        // M = Hinv * S composed once per frame in double — a documented
        // copy of rawedit::warpFrame's own composition (core/ is READ-ONLY;
        // the helper is anonymous-namespace there, so the seam transcribes
        // it rather than exposing an internal header for one caller). The
        // adjugate inverse carries the same copy note.
        double hInv[9];
        if (!stabMatInv(frame.h, hInv)) {
            active = false; // degenerate plan: the CPU's honest no-op
        } else {
            const double cx = static_cast<double>(bufW) / 2.0;
            const double cy = static_cast<double>(bufH) / 2.0;
            const double sc = 1.0 / zoom;
            for (int i = 0; i < 3; ++i) {
                m[i * 3 + 0] = hInv[i * 3 + 0] * sc;
                m[i * 3 + 1] = hInv[i * 3 + 1] * sc;
                m[i * 3 + 2] = hInv[i * 3 + 0] * (cx - cx * sc)
                             + hInv[i * 3 + 1] * (cy - cy * sc)
                             + hInv[i * 3 + 2];
            }
        }
    }

    // The honest backend marker (the same ritim-stab-timing line the CPU
    // path logs, backend=gpu): the resolver pays the plan span but ZERO
    // warp span — the resample itself runs as the session's draw 10, whose
    // cost lives in the session's developUs span, not here. warpMs=0.000
    // is the honest spelling of that split.
    if (debug) {
        const double planMs = std::chrono::duration<double, std::milli>(
            planEnd - planStart).count();
        __android_log_print(ANDROID_LOG_INFO, "ritim-stab-timing",
            "frame=%d planMs=%.3f(%s) warpMs=0.000 totalMs=%.3f "
            "sync=%s offsetMs=%.3f backend=gpu",
            frameIndex, planMs,
            planFromCache ? "cache-hit" : "computed", planMs,
            stabSyncKindName(measure.syncKind), measure.syncOffsetMs);
    }

    const float out[10] = {
        active ? 1.0f : 0.0f,
        static_cast<float>(m[0]), static_cast<float>(m[1]),
        static_cast<float>(m[2]), static_cast<float>(m[3]),
        static_cast<float>(m[4]), static_cast<float>(m[5]),
        static_cast<float>(m[6]), static_cast<float>(m[7]),
        static_cast<float>(m[8]),
    };
    jfloatArray result = env->NewFloatArray(10);
    if (result == nullptr) return nullptr;
    env->SetFloatArrayRegion(result, 0, 10, out);
    return result;
}

// ---- Image-based stabilization (package S4) ---------------------------------
//
// nativeImageStabLoad loads a COMPLETE analysis file into the handle's Entry
// (once; every later resolve/render reads it). nativeImageStabWarpResolve is
// the image twin of nativeStabWarpResolve: the SAME [active, M x 9] layout
// (M = H^-1 * S(zoom), row-major, float-narrowed from double), so the Kotlin
// consumers and the GPU warp pass are unchanged. nativeImageStabProbe feeds
// the UI. nativeImageStabAnalyze runs the whole analysis on the CALLER's
// thread (the Kotlin service owns the coroutine), cancellable and
// resumable through a job slot; see ImageStabAnalysisService.kt.

namespace {

constexpr int kMaxImageJobs = 4;
struct ImageStabJob {
    std::atomic<bool> inUse{false};
    std::atomic<bool> cancel{false};
    std::atomic<int64_t> done{0};
    std::atomic<int64_t> total{0};
};
ImageStabJob gImageJobs[kMaxImageJobs];

// Push-mode analysis sessions (audit item 3-1, encoded/MP4 sources): the
// frames arrive from the Kotlin side (MediaCodec decode + a Y-plane
// downscale), so the analyzer cannot read a Source itself. A session owns
// the ImageStabAnalyzer, the checkpoint file and its job slot's progress.
// One mutex covers all four slots: the pushes are serialized by the
// service anyway (ONE analysis at a time), the lock only keeps two
// sessions from ever sharing a slot.
struct PushSession {
    bool inUse = false;
    int job = -1;
    std::string finalFile;
    std::unique_ptr<rawedit::ImageStabAnalyzer> analyzer;
    rawedit::StageTimes times;
    size_t pushed = 0;
};
PushSession gPushSessions[kMaxImageJobs];
std::mutex gPushMutex;

}  // namespace

// Returns 0 = loaded; 1 = bad handle; 2 = file missing/unreadable/stale
// (BadMagic/BadVersion/Truncated/BadCrc/Mismatch); 3 = incomplete analysis;
// 4 = the analysis does not match this clip (frame count).
JNIEXPORT jint JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeImageStabLoad(
        JNIEnv* env, jclass, jlong handle, jstring analysisPath) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageDevelop;
    rawedit::Source* s = sourceFor(handle);
    if (!s || analysisPath == nullptr) return 1;
    const char* chars = env->GetStringUTFChars(analysisPath, nullptr);
    if (chars == nullptr) return 2;
    const std::string file(chars);
    env->ReleaseStringUTFChars(analysisPath, chars);
    auto path = std::make_shared<rawedit::ImagePath>();
    if (rawedit::readImagePathFile(file, *path) != rawedit::PathParse::Ok) return 2;
    if (!path->complete) return 3;
    if (path->frameCount != s->frameCount() || path->recs.size() != s->frameCount()) return 4;
    ImageStabEntry& e = gEntries[handle - 1].imageStab;
    e = ImageStabEntry{};
    e.path = std::move(path);
    return 0;
}

JNIEXPORT jfloatArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeImageStabWarpResolve(
        JNIEnv* env, jclass, jlong handle, jint mode, jfloat strength,
        jfloat zoomLimit, jint rangeStart, jint rangeEnd, jint frameIndex,
        jint maxDim) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageDevelop;
    rawedit::Source* s = sourceFor(handle);
    if (!s) return nullptr;  // dead session: no verdict, silently
    ImageStabRequest req;
    req.mode = mode;
    req.strength = strength;
    req.zoomLimit = zoomLimit;
    req.rangeStart = rangeStart;
    req.rangeEnd = rangeEnd;
    const rawedit::ImageStabFrame* f = nullptr;
    if (!imageFrameFor(gEntries[handle - 1].imageStab, req, *s, frameIndex, &f))
        return nullptr;  // no analysis loaded / out of range: no verdict
    // The dims the session will warp (the gyro resolver's own reduction).
    const rawedit::FrameInfo info = s->frameInfo(static_cast<size_t>(frameIndex));
    // gles::gpuPreviewDevelopDims: the exact dims the preview session
    // develops (single-sourced, GPU preview blit fix 2026-11-30).
    const gles::PreviewDevelopDims dims =
        gles::gpuPreviewDevelopDims(info.width, info.height, maxDim);
    const int bufW = static_cast<int>(dims.width);
    const int bufH = static_cast<int>(dims.height);
    if (bufW <= 0 || bufH <= 0) return nullptr;
    double m[9];
    bool active = false;
    if (!rawedit::frameWarpM(*f, bufW, bufH, m, &active)) active = false;  // singular: honest no-op
    if (!active) {
        for (int i = 0; i < 9; ++i) m[i] = (i % 4 == 0) ? 1.0 : 0.0;
    }
    const float out[10] = {
        active ? 1.0f : 0.0f,
        static_cast<float>(m[0]), static_cast<float>(m[1]), static_cast<float>(m[2]),
        static_cast<float>(m[3]), static_cast<float>(m[4]), static_cast<float>(m[5]),
        static_cast<float>(m[6]), static_cast<float>(m[7]), static_cast<float>(m[8]),
    };
    jfloatArray result = env->NewFloatArray(10);
    if (result == nullptr) return nullptr;
    env->SetFloatArrayRegion(result, 0, 10, out);
    return result;
}

// [frames, meanZoom, maxZoom, meanA, limitedFraction, maxZoomRate,
//  invalidSampleFrames, hardFallbackFrames, okFraction, weakFraction,
//  lostFraction, medianInlierRatio]; null when no analysis is loaded.
JNIEXPORT jdoubleArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeImageStabProbe(
        JNIEnv* env, jclass, jlong handle, jint mode, jfloat strength,
        jfloat zoomLimit, jint rangeStart, jint rangeEnd) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageDevelop;
    rawedit::Source* s = sourceFor(handle);
    if (!s) return nullptr;
    ImageStabEntry& e = gEntries[handle - 1].imageStab;
    if (!e.path || e.path->recs.empty()) return nullptr;
    ImageStabRequest req;
    req.mode = mode;
    req.strength = strength;
    req.zoomLimit = zoomLimit;
    req.rangeStart = rangeStart;
    req.rangeEnd = rangeEnd;
    const rawedit::FrameInfo info = s->frameInfo(0);
    if (info.width == 0 || info.height == 0) return nullptr;
    const rawedit::ImageStabPlan* plan = imagePlanFor(
        e, req, static_cast<double>(info.width) / static_cast<double>(info.height));
    if (plan == nullptr) return nullptr;
    const rawedit::ImageStabPlanStats& st = plan->stats();
    const std::vector<rawedit::PairRecord>& recs = e.path->recs;
    double ok = 0, weak = 0, lost = 0;
    std::vector<uint8_t> ratios;
    for (size_t i = 1; i < recs.size(); ++i) {
        const uint8_t c = recs[i].status;
        if (c == 0) ++ok; else if (c == 1) ++weak; else ++lost;
        ratios.push_back(recs[i].inlierRatio8);
    }
    const double pairs = std::max<double>(1.0, static_cast<double>(recs.size() - 1));
    double med = 0.0;
    if (!ratios.empty()) {
        std::nth_element(ratios.begin(), ratios.begin() + ratios.size() / 2, ratios.end());
        med = ratios[ratios.size() / 2] / 255.0;
    }
    const double out[12] = {
        static_cast<double>(recs.size()), st.meanZoom, st.maxZoom, st.meanA,
        st.limitedFraction, st.maxZoomRate,
        static_cast<double>(st.invalidSampleFrames),
        static_cast<double>(st.hardFallbackFrames),
        ok / pairs, weak / pairs, lost / pairs, med,
    };
    jdoubleArray result = env->NewDoubleArray(12);
    if (result == nullptr) return nullptr;
    env->SetDoubleArrayRegion(result, 0, 12, out);
    return result;
}

// Job slots: a slot carries the cancel flag in and the progress out.
// Returns the slot (>= 0) or -1 when all are busy.
JNIEXPORT jint JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeImageStabJobNew(JNIEnv*, jclass) {
    for (int i = 0; i < kMaxImageJobs; ++i) {
        bool expect = false;
        if (gImageJobs[i].inUse.compare_exchange_strong(expect, true)) {
            gImageJobs[i].cancel.store(false);
            gImageJobs[i].done.store(0);
            gImageJobs[i].total.store(0);
            return i;
        }
    }
    return -1;
}

JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeImageStabJobCancel(JNIEnv*, jclass, jint job) {
    if (job >= 0 && job < kMaxImageJobs) gImageJobs[job].cancel.store(true);
}

JNIEXPORT jlongArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeImageStabJobProgress(JNIEnv* env, jclass, jint job) {
    if (job < 0 || job >= kMaxImageJobs) return nullptr;
    const jlong v[2] = {static_cast<jlong>(gImageJobs[job].done.load()),
                        static_cast<jlong>(gImageJobs[job].total.load())};
    jlongArray r = env->NewLongArray(2);
    if (r == nullptr) return nullptr;
    env->SetLongArrayRegion(r, 0, 2, v);
    return r;
}

JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeImageStabJobFree(JNIEnv*, jclass, jint job) {
    if (job >= 0 && job < kMaxImageJobs) gImageJobs[job].inUse.store(false);
}

// Analyzes the clip behind [fd] (dup'ed; the caller closes its own) into
// [finalFile]. Progress checkpoints go to "<finalFile>.part" and a later call
// resumes from it bit-exactly. Blocking: runs on the caller's thread plus
// one decode thread when [threads] >= 2. Returns 0 = Done (final file
// written atomically, partial removed), 1 = Cancelled (partial kept),
// 2 = Failed (decode/open), 3 = I/O failure writing the result.
JNIEXPORT jint JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeImageStabAnalyze(
        JNIEnv* env, jclass, jint fd, jstring finalFile, jint job, jint threads) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageDevelop;
    if (finalFile == nullptr || job < 0 || job >= kMaxImageJobs) return 2;
    const char* chars = env->GetStringUTFChars(finalFile, nullptr);
    if (chars == nullptr) return 2;
    const std::string file(chars);
    env->ReleaseStringUTFChars(finalFile, chars);
    auto opened = openClipFd(static_cast<int>(fd));
    if (!opened.isOk()) {
        setError(std::string("imageStabAnalyze: open: ") + rawedit::errorName(opened.code) +
                 " — " + opened.detail);
        return 2;
    }
    rawedit::Source& src = **opened.value;
    ImageStabJob& j = gImageJobs[job];
    rawedit::AnalyzeControl ctl;
    ctl.cancelled = [&j]() { return j.cancel.load(std::memory_order_relaxed); };
    ctl.progress = [&j](size_t done, size_t total) {
        j.done.store(static_cast<int64_t>(done), std::memory_order_relaxed);
        j.total.store(static_cast<int64_t>(total), std::memory_order_relaxed);
    };
    ctl.checkpointFile = file + ".part";
    ctl.threads = threads >= 2 ? 2 : 1;
    rawedit::ImagePath path;
    const rawedit::AnalyzeResult r =
        rawedit::analyzeSource(src, rawedit::ImageStabOptions(), ctl, path, nullptr);
    if (r == rawedit::AnalyzeResult::Cancelled) return 1;
    if (r != rawedit::AnalyzeResult::Done || !path.complete) return 2;
    if (!rawedit::writeImagePathFile(file, path)) return 3;
    std::remove(ctl.checkpointFile.c_str());
    return 0;
}

// Push-mode analysis (audit item 3-1, the encoded/MP4 leg). The Kotlin
// side owns the decoder (MediaCodec) and hands each frame's DOWNSCALED
// 8-bit luma here; the native side owns the analyzer, the checkpoint and
// the final atomic write. The luma is produced on the Kotlin side from
// the decoder's Y plane (area average to ~640 long side — never a
// full-frame RGB readback), so the core stays decoder-free exactly like
// the MCRAW analyzer contract.
//
// Contract:
//   nativeImageStabPushAnalyzeBegin(finalFile, expectedFrames, job)
//       -> slot index >= 0, or -1 (the job slot was never allocated
//          through nativeImageStabJobNew, or a push session is already
//          open on it). The caller OWNS [job] first (jobNew set its
//          inUse) — an unallocated slot is refused, an allocated one is
//          expected. Resumes from the "<finalFile>.part" checkpoint when
//          one exists: the FIRST push is then the frame at index
//          pushedCount (the begin returns it in the progress slot:
//          done = frames already analyzed).
//   nativeImageStabPushAnalyzeFrame(slot, luma, w, h, ptsUs)
//       -> 0 pushed; 1 cancelled (the job's cancel flag); 2 bad
//          args/slot; 3 checkpoint write failure (session aborted).
//   nativeImageStabPushAnalyzeEnd(slot)
//       -> 0 Done (final file written atomically, partial removed);
//          1 Cancelled (partial kept); 2 incomplete (fewer frames than
//          expected — the file is NOT written); 3 I/O failure. The slot
//          is freed on EVERY non-zero path and on Done.
JNIEXPORT jint JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeImageStabPushAnalyzeBegin(
        JNIEnv* env, jclass, jstring finalFile, jint expectedFrames, jint job) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageDevelop;
    if (finalFile == nullptr || job < 0 || job >= kMaxImageJobs || expectedFrames < 1)
        return -1;
    const char* chars = env->GetStringUTFChars(finalFile, nullptr);
    if (chars == nullptr) return -1;
    const std::string file(chars);
    env->ReleaseStringUTFChars(finalFile, chars);

    std::lock_guard<std::mutex> lk(gPushMutex);
    PushSession& s = gPushSessions[job];
    // The slot's job MUST already be owned: the Kotlin service allocated
    // it through nativeImageStabJobNew (which set inUse=true) right before
    // this call. Requiring inUse==false here would reject the ONLY legal
    // caller shape (jobNew -> pushBegin) — the bug this line had: the
    // slot it itself owned read as busy, so every encoded analysis died
    // with -1 (CODE_NO_JOB_SLOT) before its first frame. The honest
    // refusals that remain: the JOB slot was never allocated (a push
    // without a jobNew) and a push SESSION already open on this slot
    // (two feeders sharing one slot — the service serializes its runs,
    // the mutex plus this check keep the rest honest).
    if (s.inUse || !gImageJobs[job].inUse.load()) return -1;
    s.inUse = true;
    s.job = job;
    s.finalFile = file;
    s.pushed = 0;
    s.times = rawedit::StageTimes{};
    s.analyzer = std::make_unique<rawedit::ImageStabAnalyzer>(
        rawedit::ImageStabOptions(), static_cast<uint32_t>(expectedFrames));
    // Resume: the checkpoint holds the partial path (bit-exact contract,
    // the MCRAW leg's analyzeSource). The Kotlin feeder re-seeds the
    // analyzer with the LAST analyzed frame first — the begin reports how
    // many frames the resumed path already holds through the progress slot.
    size_t resumed = 0;
    const std::string part = file + ".part";
    rawedit::ImagePath partial;
    if (rawedit::readImagePathFile(part, partial) == rawedit::PathParse::Ok &&
        partial.frameCount == static_cast<uint32_t>(expectedFrames) &&
        partial.recs.size() < static_cast<size_t>(expectedFrames) &&
        s.analyzer->resume(partial)) {
        resumed = partial.recs.size();
    }
    gImageJobs[job].cancel.store(false);
    gImageJobs[job].done.store(static_cast<int64_t>(resumed));
    gImageJobs[job].total.store(expectedFrames);
    s.pushed = resumed;
    return job;
}

JNIEXPORT jint JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeImageStabPushAnalyzeFrame(
        JNIEnv* env, jclass, jint slot, jbyteArray luma, jint w, jint h,
        jlong ptsUs) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageDevelop;
    std::lock_guard<std::mutex> lk(gPushMutex);
    if (slot < 0 || slot >= kMaxImageJobs || !gPushSessions[slot].inUse ||
        luma == nullptr || w < 16 || h < 16)
        return 2;
    PushSession& s = gPushSessions[slot];
    if (gImageJobs[s.job].cancel.load(std::memory_order_relaxed)) return 1;
    if (static_cast<jsize>(w) * h > env->GetArrayLength(luma)) return 2;
    jboolean isCopy = JNI_FALSE;
    jbyte* data = env->GetByteArrayElements(luma, &isCopy);
    if (data == nullptr) return 2;
    const rawedit::LumaFrame f{w, h, w,
                               reinterpret_cast<const uint8_t*>(data)};
    s.analyzer->push(f, ptsUs);
    env->ReleaseByteArrayElements(luma, data, JNI_ABORT);
    ++s.pushed;
    gImageJobs[s.job].done.store(static_cast<int64_t>(s.pushed),
                                 std::memory_order_relaxed);
    // Checkpoint every 256 frames (the MCRAW leg's cadence).
    if (s.pushed % 256 == 0) {
        if (!rawedit::writeImagePathFile(s.finalFile + ".part", s.analyzer->path()))
            return 3;
    }
    return 0;
}

// Resumes a paused push session: re-seeds the analyzer with the LAST
// analyzed frame's luma (the Kotlin feeder kept it or re-decodes it),
// then pushes continue from index pushedCount. 0 ok; 2 bad slot/args.
JNIEXPORT jint JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeImageStabPushAnalyzeSeed(
        JNIEnv* env, jclass, jint slot, jbyteArray luma, jint w, jint h) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageDevelop;
    std::lock_guard<std::mutex> lk(gPushMutex);
    if (slot < 0 || slot >= kMaxImageJobs || !gPushSessions[slot].inUse ||
        luma == nullptr || w < 16 || h < 16)
        return 2;
    PushSession& s = gPushSessions[slot];
    if (static_cast<jsize>(w) * h > env->GetArrayLength(luma)) return 2;
    jboolean isCopy = JNI_FALSE;
    jbyte* data = env->GetByteArrayElements(luma, &isCopy);
    if (data == nullptr) return 2;
    s.analyzer->seed(rawedit::LumaFrame{w, h, w,
                                        reinterpret_cast<const uint8_t*>(data)});
    env->ReleaseByteArrayElements(luma, data, JNI_ABORT);
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeImageStabPushAnalyzeEnd(
        JNIEnv*, jclass, jint slot) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageDevelop;
    std::lock_guard<std::mutex> lk(gPushMutex);
    if (slot < 0 || slot >= kMaxImageJobs || !gPushSessions[slot].inUse) return 2;
    PushSession& s = gPushSessions[slot];
    jint out = 0;
    const bool cancelled = gImageJobs[s.job].cancel.load(std::memory_order_relaxed);
    if (cancelled) {
        // Keep the checkpoint (the service resumes from it).
        rawedit::writeImagePathFile(s.finalFile + ".part", s.analyzer->path());
        out = 1;
    } else if (!s.analyzer->path().complete) {
        out = 2;
    } else if (!rawedit::writeImagePathFile(s.finalFile, s.analyzer->path())) {
        out = 3;
    } else {
        std::remove((s.finalFile + ".part").c_str());
    }
    s.analyzer.reset();
    s.inUse = false;
    s.job = -1;
    s.finalFile.clear();
    s.pushed = 0;
    return out;
}

// Stateless file-backed plan resolve + the ARGB warp (the encoded/MP4
// leg's render side, audit item 3-1). The MCRAW leg resolves through the
// clip handle's Entry; the encoded leg has no handle registry, so the
// analysis file is the ONLY state. A one-entry cache keeps an export's
// per-frame calls from re-reading the file (the Kotlin side serializes
// its callers on the export engine thread; the mutex covers the rest).
namespace {
std::mutex gFilePlanMutex;
std::string gFilePlanPath;
std::shared_ptr<rawedit::ImagePath> gFilePlanPathCache;
struct FilePlanSlot {
    ImageStabRequest req;
    std::shared_ptr<const rawedit::ImageStabPlan> plan;
};
std::map<std::string, FilePlanSlot> gFilePlans;
}  // namespace

// [active, M x 9] with the SAME layout as nativeImageStabWarpResolve,
// for a clip with NO handle: (analysisFile, mode, strength, zoomLimit,
// rangeStart, rangeEnd, frameIndex, w, h). null = no verdict (missing /
// stale file, out of range) — never a fabricated warp. (w, h) are the
// frame the caller will warp (the developed frame's CODED-orientation
// dims — the analysis luma was built the same way, so the normalized
// plan maps straight).
JNIEXPORT jfloatArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeImageStabWarpResolveFile(
        JNIEnv* env, jclass, jstring analysisFile, jint mode, jfloat strength,
        jfloat zoomLimit, jint rangeStart, jint rangeEnd, jint frameIndex,
        jint w, jint h) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageDevelop;
    if (analysisFile == nullptr || w <= 0 || h <= 0 || frameIndex < 0) return nullptr;
    const char* chars = env->GetStringUTFChars(analysisFile, nullptr);
    if (chars == nullptr) return nullptr;
    const std::string file(chars);
    env->ReleaseStringUTFChars(analysisFile, chars);

    std::lock_guard<std::mutex> lk(gFilePlanMutex);
    if (gFilePlanPath != file || !gFilePlanPathCache) {
        auto path = std::make_shared<rawedit::ImagePath>();
        if (rawedit::readImagePathFile(file, *path) != rawedit::PathParse::Ok ||
            !path->complete) {
            gFilePlanPath.clear();
            gFilePlanPathCache.reset();
            gFilePlans.clear();
            return nullptr;
        }
        gFilePlanPath = file;
        gFilePlanPathCache = path;
        gFilePlans.clear();  // a new file never inherits another's plans
    }
    const rawedit::ImagePath& path = *gFilePlanPathCache;
    if (static_cast<size_t>(frameIndex) >= path.recs.size()) return nullptr;
    ImageStabRequest req;
    req.mode = mode;
    req.strength = strength;
    req.zoomLimit = zoomLimit;
    req.rangeStart = rangeStart;
    req.rangeEnd = rangeEnd;
    // Cache key: the parameters + the file (the file's plans were cleared
    // above when it changed).
    char key[96];
    std::snprintf(key, sizeof key, "%d|%g|%g|%d|%d",
                  mode, static_cast<double>(strength),
                  static_cast<double>(zoomLimit), rangeStart, rangeEnd);
    std::string kkey(key);
    auto it = gFilePlans.find(kkey);
    if (it == gFilePlans.end() || it->second.req.rangeStart != req.rangeStart ||
        it->second.req.rangeEnd != req.rangeEnd ||
        it->second.req.strength != req.strength || it->second.req.mode != req.mode ||
        it->second.req.zoomLimit != req.zoomLimit) {
        // Build the plan (the SAME pure function the handle leg uses).
        const double aspect = static_cast<double>(w) / static_cast<double>(h);
        rawedit::ImageStabParams p;
        p.mode = req.mode;
        p.strength = req.strength;
        p.zoomLimit = req.zoomLimit;
        FilePlanSlot slot;
        slot.req = req;
        const size_t rs = req.rangeStart < 0 ? 0
            : std::min<size_t>(static_cast<size_t>(req.rangeStart), path.recs.size() - 1);
        const size_t re = req.rangeEnd < 0 ? path.recs.size() - 1
            : std::min<size_t>(static_cast<size_t>(req.rangeEnd), path.recs.size() - 1);
        slot.plan = std::make_shared<const rawedit::ImageStabPlan>(
            rawedit::ImageStabPlan::build(path.recs, p, rs, re, aspect));
        gFilePlans[kkey] = slot;
        it = gFilePlans.find(kkey);
    }
    const rawedit::ImageStabFrame& f = it->second.plan->frame(
        static_cast<size_t>(frameIndex));
    double m[9];
    bool active = false;
    if (!rawedit::frameWarpM(f, w, h, m, &active)) active = false;
    if (!active) {
        for (int i = 0; i < 9; ++i) m[i] = (i % 4 == 0) ? 1.0 : 0.0;
    }
    const float out[10] = {
        active ? 1.0f : 0.0f,
        static_cast<float>(m[0]), static_cast<float>(m[1]), static_cast<float>(m[2]),
        static_cast<float>(m[3]), static_cast<float>(m[4]), static_cast<float>(m[5]),
        static_cast<float>(m[6]), static_cast<float>(m[7]), static_cast<float>(m[8]),
    };
    jfloatArray result = env->NewFloatArray(10);
    if (result == nullptr) return nullptr;
    env->SetFloatArrayRegion(result, 0, 10, out);
    return result;
}

// Warps one packed ARGB frame (IntArray, row-major, w*h) by the verdict
// of nativeImageStabWarpResolveFile on the SAME analysis + parameters:
// identity / inactive verdict = the input is returned untouched (the
// caller checks active, but the door stays honest). Returns the warped
// array, or null on malformed input.
JNIEXPORT jintArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeImageStabWarpArgb(
        JNIEnv* env, jclass, jintArray argb, jint w, jint h, jfloatArray verdict) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageDevelop;
    if (argb == nullptr || verdict == nullptr || w <= 0 || h <= 0) return nullptr;
    const jsize n = env->GetArrayLength(argb);
    if (n < static_cast<jsize>(w) * h) return nullptr;
    if (env->GetArrayLength(verdict) < 10) return nullptr;
    jfloat vf[10];
    env->GetFloatArrayRegion(verdict, 0, 10, vf);
    if (vf[0] == 0.0f) return argb;  // inactive: no warp, no copy
    double M[9];
    for (int i = 0; i < 9; ++i) M[i] = static_cast<double>(vf[i + 1]);
    jint* src = env->GetIntArrayElements(argb, nullptr);
    if (src == nullptr) return nullptr;
    std::vector<uint32_t> outV(static_cast<size_t>(w) * h);
    rawedit::warpArgbFrame(reinterpret_cast<const uint32_t*>(src), outV.data(),
                           w, h, M);
    env->ReleaseIntArrayElements(argb, src, JNI_ABORT);
    jintArray result = env->NewIntArray(n);
    if (result == nullptr) return nullptr;
    env->SetIntArrayRegion(result, 0, n, reinterpret_cast<const jint*>(outV.data()));
    return result;
}

JNIEXPORT jintArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeAudioInfo(
        JNIEnv* env, jclass, jlong handle) {
    rawedit::Source* s = sourceFor(handle);
    if (!s) return nullptr;
    try {
        auto info = s->audioInfo();
        if (!info.isOk()) {
            setError(static_cast<int>(info.code), kStageFrameRead,
                     std::string("audio info: ") + rawedit::errorName(info.code) +
                         " — " + info.detail);
            return nullptr;
        }
        jint out[2] = {static_cast<jint>(info.value->sampleRate),
                       static_cast<jint>(info.value->channels)};
        jintArray arr = env->NewIntArray(2);
        if (arr == nullptr) return nullptr;
        env->SetIntArrayRegion(arr, 0, 2, out);
        return arr;
    } catch (const std::exception& e) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageFrameRead,
                 std::string("audio info: ") + e.what() + " (recovery: reopen the clip)");
        return nullptr;
    }
}

// E5 loudness normalization (night D2) -----------------------------------------
//
// The two-pass measure -> gain -> clip -> verify chain over one clip's
// whole PCM (core/src/AudioNormalize.cpp; the measurement reuses the E5-A
// BS.1770-4 port, Loudness.cpp). Stateless entry points like
// nativeRgbToI420: no handle, the PCM travels by value. Two functions,
// one report slot:
//  - nativeAudioNormalize(pcm, rate, channels, targetLufs, tpDbtp)
//    returns the normalized interleaved 16-bit PCM, or null on a
//    malformed request (the error state says why).
//  - nativeAudioNormalizeReport() then returns [measuredLufs,
//    measuredDbtp, finalLufs, finalDbtp, appliedGainDb, iterations,
//    skipped] — read from the SAME thread, like the error accessors.
//    Unmeasurable values travel as -HUGE_VAL (Java: Double.NEGATIVE_
//    INFINITY), never a guess.
thread_local rawedit::NormalizeReport gLastNormalize;

JNIEXPORT jshortArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeAudioNormalize(
        JNIEnv* env, jclass, jshortArray pcm, jint sampleRate, jint channels,
        jfloat targetLufs, jfloat tpDbtp) {
    if (pcm == nullptr || sampleRate <= 0 || channels <= 0) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageFrameRead,
                 "audio normalize: empty clip or bad audio description");
        return nullptr;
    }
    const jsize n = env->GetArrayLength(pcm);
    if (n <= 0 || n % channels != 0) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageFrameRead,
                 "audio normalize: the PCM does not match its channel count");
        return nullptr;
    }
    std::vector<int16_t> in(static_cast<size_t>(n));
    env->GetShortArrayRegion(pcm, 0, n, in.data());
    const size_t frames = static_cast<size_t>(n) / static_cast<size_t>(channels);
    try {
        rawedit::NormalizeResult r = rawedit::normalizePcm(
            in.data(), frames, sampleRate, channels,
            static_cast<double>(targetLufs), static_cast<double>(tpDbtp));
        gLastNormalize = r.report;
        const jsize outN = static_cast<jsize>(r.pcm.size());
        jshortArray out = env->NewShortArray(outN);
        if (out == nullptr) return nullptr;
        env->SetShortArrayRegion(out, 0, outN, r.pcm.data());
        return out;
    } catch (const std::bad_alloc&) {
        setError("audio normalize: out of memory (recovery: free memory and retry)");
        return nullptr;
    } catch (const std::exception& e) {
        setError(std::string("audio normalize: ") + e.what() +
                 " (recovery: export again)");
        return nullptr;
    }
}

JNIEXPORT jdoubleArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeAudioNormalizeReport(
        JNIEnv* env, jclass) {
    // [7] = shortfall (0 none, 1 gain capped at +12 dB, 2 ceiling),
    // [8] = 1 when the final true peak is above the ceiling.
    jdouble out[9] = {
        gLastNormalize.measured_lufs, gLastNormalize.measured_dbtp,
        gLastNormalize.final_lufs, gLastNormalize.final_dbtp,
        gLastNormalize.applied_gain_db,
        static_cast<jdouble>(gLastNormalize.iterations),
        static_cast<jdouble>(static_cast<int>(gLastNormalize.skipped)),
        static_cast<jdouble>(static_cast<int>(gLastNormalize.shortfall)),
        gLastNormalize.ceiling_exceeded ? 1.0 : 0.0,
    };
    jdoubleArray arr = env->NewDoubleArray(9);
    if (arr == nullptr) return nullptr;
    env->SetDoubleArrayRegion(arr, 0, 9, out);
    return arr;
}

// E5-B audio reshape (night G1) --------------------------------------------
//
// The remix + resample of one clip's WHOLE PCM (core/src/AudioReshape.cpp;
// the BS.775 remix and the StreamResampler are the E5-B planar-f32 cores
// in Resample.cpp). Stateless entry like nativeAudioNormalize above: the
// PCM travels by value, no handle, no report slot.
//  - nativeAudioReshape(pcm, rate, channels, toRate, toChannels) returns
//    the reshaped interleaved 16-bit PCM (frames follow the rate ratio;
//    samples follow the channel count), or null on a malformed request
//    (the error state says why). toRate/toChannels 0 = keep the source's
//    own (the identity request the Kotlin seam never sends — the core
//    copies untouched in that case anyway, the second lock).
JNIEXPORT jshortArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeAudioReshape(
        JNIEnv* env, jclass, jshortArray pcm, jint sampleRate, jint channels,
        jint toRate, jint toChannels) {
    if (pcm == nullptr || channels <= 0 || sampleRate <= 0 ||
            toRate < 0 || toChannels < 0) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageFrameRead,
                 "audio reshape: empty clip or bad audio description");
        return nullptr;
    }
    const jsize n = env->GetArrayLength(pcm);
    if (n <= 0 || n % channels != 0) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageFrameRead,
                 "audio reshape: the PCM does not match its channel count");
        return nullptr;
    }
    std::vector<int16_t> in(static_cast<size_t>(n));
    env->GetShortArrayRegion(pcm, 0, n, in.data());
    const size_t frames = static_cast<size_t>(n) / static_cast<size_t>(channels);
    try {
        rawedit::ReshapeResult r = rawedit::reshapePcm(
            in.data(), frames, sampleRate, channels, toRate, toChannels);
        const jsize outN = static_cast<jsize>(r.pcm.size());
        jshortArray out = env->NewShortArray(outN);
        if (out == nullptr) return nullptr;
        if (outN > 0) env->SetShortArrayRegion(out, 0, outN, r.pcm.data());
        return out;
    } catch (const std::bad_alloc&) {
        setError("audio reshape: out of memory (recovery: free memory and retry)");
        return nullptr;
    } catch (const std::exception& e) {
        setError(std::string("audio reshape: ") + e.what() + " (recovery: export again)");
        return nullptr;
    }
}

// RGB888 -> I420 (MP4 export YUV step) -----------------------------------------
//
// Stateless entry (the nativeEncodedDevelop precedent — no handle registry):
// converts one packed row-major RGB888 frame into the tightly packed I420
// layout YuvConverter.toI420 produces (Y plane, then U, then V), via the
// byte-exact native twin in core/src/Yuv.cpp (the contract lives in
// core/include/rawedit/Yuv.h). This library links rawedit, and Yuv.cpp's
// per-source-file -ffp-contract=off (core/CMakeLists.txt) is inherited
// unchanged — the FMA hazard the header documents cannot reappear here.
// matrix is the Kotlin YuvMatrix ordinal: 0 = BT.601, else BT.709.
//
// The pipeline calls this per frame AFTER the upright rotation and crop
// (the Kotlin side owns those), so the frame is stateless input. Returns
// null only on a malformed request (empty frame / short rgb buffer) with
// the error state set; the Kotlin dispatcher then falls back to
// YuvConverter.toI420, which produces the same bytes — or the same
// require() failure — the export always had, so a native refusal never
// changes the encoded output or the failure mode. No C++ allocations on
// this path (the converter writes straight into the output array), so
// there is no bad_alloc case; JNI OOM surfaces as a null return with the
// pending Java exception.

JNIEXPORT jbyteArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeRgbToI420(
        JNIEnv* env, jclass, jbyteArray rgb, jint width, jint height,
        jint matrix) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageDevelop;
    if (rgb == nullptr || width <= 0 || height <= 0) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 "rgbToI420: unsupported — the frame is empty or malformed "
                 "(recovery: re-export the clip)");
        return nullptr;
    }
    if (static_cast<long long>(env->GetArrayLength(rgb)) <
        static_cast<long long>(width) * height * 3) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 "rgbToI420: unsupported — the rgb buffer is smaller than the "
                 "frame (recovery: re-export the clip)");
        return nullptr;
    }
    // BUG-05: matrix is the YuvMatrix ordinal — 0 BT.601, 1 BT.709,
    // 2 BT.2020 (an HDR container's BT.2020-tagged encode converts with
    // its own weights, never BT.709's). The same fold the EncodedTransfer
    // mappings below already use.
    const rawedit::RgbToYuvMatrix& m =
        matrix == 0 ? rawedit::kYuvMatrixBt601
                    : matrix == 2 ? rawedit::kYuvMatrixBt2020
                                  : rawedit::kYuvMatrixBt709;
    const jsize outLen = static_cast<jsize>(rawedit::i420PackedSize(width, height));
    jbyte* in = env->GetByteArrayElements(rgb, nullptr);
    if (in == nullptr) return nullptr; // OOM pending
    jbyteArray out = env->NewByteArray(outLen);
    if (out == nullptr) {
        env->ReleaseByteArrayElements(rgb, in, JNI_ABORT);
        return nullptr; // OOM pending
    }
    jbyte* dst = env->GetByteArrayElements(out, nullptr);
    if (dst == nullptr) {
        env->ReleaseByteArrayElements(rgb, in, JNI_ABORT);
        return nullptr; // OOM pending
    }
    rawedit::rgb888ToI420Packed(
        reinterpret_cast<const uint8_t*>(in), width, height, m,
        reinterpret_cast<uint8_t*>(dst));
    env->ReleaseByteArrayElements(out, dst, 0); // write back / unpin
    env->ReleaseByteArrayElements(rgb, in, JNI_ABORT);
    return out;
}

// RGB888 -> I420, direct into the encoder Image's planes (commit (c)) ------
//
// The same byte-exact twin as nativeRgbToI420 above, writing STRAIGHT into
// the MediaCodec input Image's plane ByteBuffers (GetDirectBufferAddress —
// zero copies, zero intermediates: the per-frame packed I420 allocation and
// the Kotlin plane copy both disappear). Kotlin hands over the buffers the
// writer dequeued and the strides it read from Image.Plane; the C++ side
// fills a rawedit::YuvPlanes and calls rgb888ToI420, whose scalar/NEON
// kernels honor any rowStride/pixelStride pair (planar, NV12, padded).
//
// Returns JNI_TRUE when the planes hold the frame, JNI_FALSE when Kotlin
// must take the packed fallback (which produces the same bytes through
// YuvConverter.toI420 + the writer's copy): null/non-direct buffers,
// library-level refusals (empty frame / short rgb), or a stride geometry
// the converter cannot address (row/pixel strides < the frame's row bytes).
// A JNI_FALSE is NOT an error state: the fallback is the designed path for
// every refusal, so the error accessors stay untouched.

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeRgbToI420Planes(
        JNIEnv* env, jclass, jbyteArray rgb, jint width, jint height,
        jint matrix, jobject yBuf, jint yStride,
        jobject uBuf, jint uStride, jint uPixelStride,
        jobject vBuf, jint vStride, jint vPixelStride) {
    if (rgb == nullptr || width <= 0 || height <= 0) return JNI_FALSE;
    if (static_cast<long long>(env->GetArrayLength(rgb)) <
        static_cast<long long>(width) * height * 3) {
        return JNI_FALSE;
    }
    uint8_t* y = static_cast<uint8_t*>(env->GetDirectBufferAddress(yBuf));
    uint8_t* u = static_cast<uint8_t*>(env->GetDirectBufferAddress(uBuf));
    uint8_t* v = static_cast<uint8_t*>(env->GetDirectBufferAddress(vBuf));
    if (y == nullptr || u == nullptr || v == nullptr) return JNI_FALSE;
    const int cw = (width + 1) / 2;
    const int ch = (height + 1) / 2;
    // Stride sanity: each row must fit inside its plane buffer, and the
    // last sample of the last row must be addressable. The writer hands
    // over the Image's strides unvalidated (they come from MediaCodec and
    // are trusted there), so this check is the single gate — a refusal is
    // the designed fallback, never an error.
    if (yStride < width || uStride < cw * uPixelStride ||
        vStride < cw * vPixelStride) {
        return JNI_FALSE;
    }
    jbyte* in = env->GetByteArrayElements(rgb, nullptr);
    if (in == nullptr) return JNI_FALSE; // OOM: take the packed fallback
    rawedit::YuvPlanes planes;
    planes.y = y;
    planes.yStride = yStride;
    planes.u = u;
    planes.uStride = uStride;
    planes.uPixelStride = uPixelStride;
    planes.v = v;
    planes.vStride = vStride;
    planes.vPixelStride = vPixelStride;
    // BUG-05: the ordinal fold of nativeRgbToI420 above (0 BT.601,
    // 1 BT.709, 2 BT.2020).
    const rawedit::RgbToYuvMatrix& m =
        matrix == 0 ? rawedit::kYuvMatrixBt601
                    : matrix == 2 ? rawedit::kYuvMatrixBt2020
                                  : rawedit::kYuvMatrixBt709;
    rawedit::rgb888ToI420(
        reinterpret_cast<const uint8_t*>(in), width, height, m, planes);
    env->ReleaseByteArrayElements(rgb, in, JNI_ABORT);
    return JNI_TRUE;
}

// RGB888 rotate + aspect-fill, fused (the timeline export's frame loop) --------
//
// The byte-exact native twin of the Kotlin pair the timeline exporter's frame
// loop runs per frame: RotationState.rotateRgb888 (sensor-oriented ->
// upright, deg 0/90/180/270 CW) followed by RgbScale.aspectFill (aspect-fill
// center-crop bilinear to the plan's output frame). Those two Kotlin passes
// are the remaining per-frame allocations + walks after the YUV seam moved
// native; this entry removes both by FUSING them into one bilinear pass
// with no intermediate upright buffer:
//
//  1. Compute the aspect-fill sample position in UPRIGHT space exactly the
//     way RgbScale.bilinear does (cover scale, symmetric crop window,
//     center-of-pixel inverse mapping, clamp-to-edge via y0/y1, x0/x1 and
//     the fractional fx/fy).
//  2. Inverse-map the four integer tap coordinates through the rotation
//     into SOURCE space (the rotation is an exact lattice permutation, so
//     an integer upright tap lands on an integer source pixel — the four
//     taps and the blend are the only per-pixel work, no rotated copy).
//  3. Blend one channel per tap pair with DOUBLE math in the same order
//     Kotlin blends (top = v00 + (v01-v00)*fx; bottom likewise; v = top +
//     (bottom-top)*fy; truncate toward zero, clamp 0..255).
//
// BYTE-EXACTNESS CONTRACT vs the Kotlin pair, every rule load-bearing:
//  - normalize(deg) = ((deg % 360) + 360) % 360; 0 and any value outside
//    {0,90,180,270} are IDENTITY (RotationState's else branch returns the
//    input by reference).
//  - Upright dims swap for quarter turns (90/270), not for 0/180.
//  - scale = max(outW/uw, outH/uh) in double; scaledW = outW/scale;
//    scaledH = outH/scale; cropX = (uw - scaledW)/2; cropY likewise —
//    RgbScale.aspectFill's exact expressions.
//  - sy = cropY + (y+0.5)*scaledH/outH - 0.5 in double; y0 = (int)sy
//    clamped to [0, uh-1]; y1 = y0+1 clamped; fy = sy - y0 clamped to
//    [0,1] — same shape for sx/x0/x1/fx. (int) truncates toward zero
//    exactly like Kotlin toInt() on these never-NaN values.
//  - The 2x2 taps are computed in UPRIGHT space FIRST, then inverse-mapped;
//    the rotation maps the upright lattice onto the source lattice
//    bijectively, so a clamped upright tap always lands on a valid source
//    pixel — no second clamp is needed and none may be added (a clamp here
//    would diverge from the Kotlin pair on degenerate sizes).
//  - The blend's multiply-add chain must round EXACTLY where the Kotlin
//    double ops round: this TU is compiled with -ffp-contract=off (the
//    core/src/Yuv.cpp precedent, app/src/main/cpp/CMakeLists.txt), so the
//    compiler cannot contract v00 + (v01-v00)*fx into a single-rounding FMA
//    on arm64.
//  - Reads are unsigned (uint8_t); the final value truncates toward zero
//    and clamps to [0,255] before the byte store.
//
// mode is the reconcile policy: 0 = aspect-fill center-crop (the only
// policy v1 ships; any other value is a refusal, never a guess). The
// degenerate pass — identity rotation AND upright dims equal to the
// output frame — returns the INPUT array object (the Kotlin pair's
// by-reference identity, matched so the caller's aliasing stays identical).
//
// Returns null only on a malformed request (null rgb, non-positive dims,
// short rgb buffer, unknown mode) with the error state set; the Kotlin
// dispatcher then falls back to the unchanged Kotlin pair, which produces
// the same bytes — or the same require() failure the export always had.
// No C++ allocations on the hot path beyond the output array itself; JNI
// OOM surfaces as a null return with the pending Java exception.

// Upright (ux,uy) -> source (sx,sy) for each rotation; the inverse of the
// forward index math in RotationState.rotateRgb888. Rotation is a lattice
// bijection, so integer in stays integer out and bounds-clamped upright
// taps map to valid source pixels.
static inline void rgbRotateScaleInverseMap(
        int deg, int inW, int inH, int ux, int uy, int* sx, int* sy) {
    switch (deg) {
        case 90:  *sx = uy;         *sy = inH - 1 - ux; break;
        case 180: *sx = inW - 1 - ux; *sy = inH - 1 - uy; break;
        case 270: *sx = inW - 1 - uy; *sy = ux;         break;
        default:  *sx = ux;        *sy = uy;           break;
    }
}

// One channel's bilinear blend, the exact RgbScale.blend order and rounding.
static inline uint8_t rgbRotateScaleBlend(
        const uint8_t* rgb, int inW,
        int s00x, int s00y, int s01x, int s01y,
        int s10x, int s10y, int s11x, int s11y,
        int channel, double fx, double fy) {
    const int p00 = (s00y * inW + s00x) * 3 + channel;
    const int p01 = (s01y * inW + s01x) * 3 + channel;
    const int p10 = (s10y * inW + s10x) * 3 + channel;
    const int p11 = (s11y * inW + s11x) * 3 + channel;
    const double v00 = rgb[p00];
    const double v01 = rgb[p01];
    const double v10 = rgb[p10];
    const double v11 = rgb[p11];
    const double top = v00 + (v01 - v00) * fx;
    const double bottom = v10 + (v11 - v10) * fx;
    const double v = top + (bottom - top) * fy;
    int iv = static_cast<int>(v); // truncation toward zero, like toInt()
    if (iv < 0) iv = 0;
    if (iv > 255) iv = 255;
    return static_cast<uint8_t>(iv);
}

JNIEXPORT jbyteArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeRgbRotateScale(
        JNIEnv* env, jclass, jbyteArray rgb, jint inW, jint inH,
        jint orientationDeg, jint outW, jint outH, jint mode) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageDevelop;
    if (rgb == nullptr || inW <= 0 || inH <= 0 || outW <= 0 || outH <= 0) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 "rgbRotateScale: unsupported — the frame is empty or malformed "
                 "(recovery: re-export the clip)");
        return nullptr;
    }
    if (mode != 0) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 "rgbRotateScale: unsupported — unknown scale mode "
                 "(recovery: re-export the clip)");
        return nullptr;
    }
    if (static_cast<long long>(env->GetArrayLength(rgb)) <
        static_cast<long long>(inW) * inH * 3) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 "rgbRotateScale: unsupported — the rgb buffer is smaller than "
                 "the frame (recovery: re-export the clip)");
        return nullptr;
    }
    // RotationState.normalize, then identity for anything but quarter/half
    // turns (the Kotlin else branch is identity too).
    int deg = orientationDeg % 360;
    if (deg < 0) deg += 360;
    const bool quarter = (deg == 90 || deg == 270);
    const bool half = (deg == 180);
    // Upright dims: swapped for quarter turns (RotationState.rotatedDims).
    const int uw = quarter ? inH : inW;
    const int uh = quarter ? inW : inH;
    // Degenerate pass: identity rotation AND exact size — the Kotlin pair
    // returns the input by reference at BOTH steps (rotateRgb888's 0/else
    // branch, then aspectFill's identity fast path), so the native twin
    // hands the SAME array object back (no copy, no allocation).
    if (!quarter && !half && uw == outW && uh == outH) {
        return rgb;
    }
    // Non-degenerate: real rotation or a real scale (or both).
    const jsize outLen = static_cast<jsize>(
        static_cast<long long>(outW) * outH * 3);
    jbyte* in = env->GetByteArrayElements(rgb, nullptr);
    if (in == nullptr) return nullptr; // OOM pending
    jbyteArray out = env->NewByteArray(outLen);
    if (out == nullptr) {
        env->ReleaseByteArrayElements(rgb, in, JNI_ABORT);
        return nullptr; // OOM pending
    }
    jbyte* dst = env->GetByteArrayElements(out, nullptr);
    if (dst == nullptr) {
        env->ReleaseByteArrayElements(rgb, in, JNI_ABORT);
        return nullptr; // OOM pending
    }
    const uint8_t* src = reinterpret_cast<const uint8_t*>(in);
    uint8_t* o = reinterpret_cast<uint8_t*>(dst);
    // RgbScale.aspectFill's cover scale and symmetric crop window, in
    // UPRIGHT dims, all double math.
    const double scale = std::max(
        static_cast<double>(outW) / uw, static_cast<double>(outH) / uh);
    const double scaledW = outW / scale;
    const double scaledH = outH / scale;
    const double cropX = (uw - scaledW) / 2.0;
    const double cropY = (uh - scaledH) / 2.0;
    int oi = 0;
    for (int y = 0; y < outH; y++) {
        const double sy = cropY + (y + 0.5) * scaledH / outH - 0.5;
        int uy0 = static_cast<int>(sy);
        if (uy0 < 0) uy0 = 0;
        if (uy0 > uh - 1) uy0 = uh - 1;
        int uy1 = uy0 + 1;
        if (uy1 < 0) uy1 = 0;
        if (uy1 > uh - 1) uy1 = uh - 1;
        double fy = sy - uy0;
        if (fy < 0.0) fy = 0.0;
        if (fy > 1.0) fy = 1.0;
        for (int x = 0; x < outW; x++) {
            const double sx = cropX + (x + 0.5) * scaledW / outW - 0.5;
            int ux0 = static_cast<int>(sx);
            if (ux0 < 0) ux0 = 0;
            if (ux0 > uw - 1) ux0 = uw - 1;
            int ux1 = ux0 + 1;
            if (ux1 < 0) ux1 = 0;
            if (ux1 > uw - 1) ux1 = uw - 1;
            double fx = sx - ux0;
            if (fx < 0.0) fx = 0.0;
            if (fx > 1.0) fx = 1.0;
            // Inverse-map the four upright taps into source coords.
            int s00x, s00y, s01x, s01y, s10x, s10y, s11x, s11y;
            rgbRotateScaleInverseMap(deg, inW, inH, ux0, uy0, &s00x, &s00y);
            rgbRotateScaleInverseMap(deg, inW, inH, ux1, uy0, &s01x, &s01y);
            rgbRotateScaleInverseMap(deg, inW, inH, ux0, uy1, &s10x, &s10y);
            rgbRotateScaleInverseMap(deg, inW, inH, ux1, uy1, &s11x, &s11y);
            o[oi++] = rgbRotateScaleBlend(
                src, inW, s00x, s00y, s01x, s01y, s10x, s10y, s11x, s11y, 0, fx, fy);
            o[oi++] = rgbRotateScaleBlend(
                src, inW, s00x, s00y, s01x, s01y, s10x, s10y, s11x, s11y, 1, fx, fy);
            o[oi++] = rgbRotateScaleBlend(
                src, inW, s00x, s00y, s01x, s01y, s10x, s10y, s11x, s11y, 2, fx, fy);
        }
    }
    env->ReleaseByteArrayElements(out, dst, 0); // write back / unpin
    env->ReleaseByteArrayElements(rgb, in, JNI_ABORT);
    return out;
}

// DNG export -------------------------------------------------------------------
//
// One-shot: open the clip from fd, decode frame [frameIndex], write the raw
// CFA mosaic as a DNG 1.4 file at outPath (the Kotlin layer passes its
// out.partial staging path in app cache; writeCfaDng already removes a
// partially written file on failure). No grade fields: a CFA DNG is the raw
// mosaic — developCpu is not part of this path. The handle registry is not
// used (the Source lives only for this call), so the function is safe to
// call from any single engine thread.

// RAW-09 crop cut: the Kotlin layer passes the crop rect as fractions of
// the EFFECTIVE-upright frame (the space the user sees and crops in). The
// CFA pixels live in SOURCE space, and effective = source rotated CW by
// effectiveDeg (the same convention the DNG Orientation tag uses), so the
// fractions map through the rotation exactly like the JVM-tested
// CropState.mapRect: a rect in effective space becomes
//   90:  (y, 1-x-w, h, w)   180: (1-x-w, 1-y-h, w, h)
//   270: (1-y-h, x, h, w)   else: unchanged
// The mapped rect is then snapped to the 2x2 Bayer grid (even offsets and
// sizes keep the CFA pattern phase intact — the same contract as
// CropState.pixelRect(align = 2)) and the decoded CFA is cut to the window:
// a plain copy, never a resample. Returns true when the cut was applied;
// full-frame fractions leave the buffer untouched.
static bool dngCropCut(std::vector<uint16_t>& cfa, rawedit::FrameInfo& info,
                       int effectiveDeg,
                       float cropX, float cropY, float cropW, float cropH) {
    const bool full = cropX <= 0.0f && cropY <= 0.0f &&
                      cropW >= 1.0f && cropH >= 1.0f;
    if (full) return false;

    const int width = static_cast<int>(info.width);
    const int height = static_cast<int>(info.height);
    if (width <= 0 || height <= 0) return false;

    // Effective-space fractions -> source-space fractions (CropState.mapRect).
    int deg = ((effectiveDeg % 360) + 360) % 360;
    float fx = cropX, fy = cropY, fw = cropW, fh = cropH;
    switch (deg) {
        case 90:  fx = cropY; fy = 1.0f - cropX - cropW; fw = cropH; fh = cropW; break;
        case 180: fx = 1.0f - cropX - cropW; fy = 1.0f - cropY - cropH; fw = cropW; fh = cropH; break;
        case 270: fx = 1.0f - cropY - cropH; fy = cropX; fw = cropH; fh = cropW; break;
        default: break;
    }

    // Source-space pixel window on the 2x2 Bayer grid (mirrors
    // CropState.pixelRect with align = 2: round, align, clamp inside).
    int x = static_cast<int>(std::lround(fx * width));
    int y = static_cast<int>(std::lround(fy * height));
    int w = static_cast<int>(std::lround(fw * width));
    int h = static_cast<int>(std::lround(fh * height));
    x -= x % 2; y -= y % 2;
    w = std::max(w - w % 2, 2);
    h = std::max(h - h % 2, 2);
    if (x + w > width) x = std::max(width - w, 0);
    if (y + h > height) y = std::max(height - h, 0);
    w = std::min(w, width - x);
    h = std::min(h, height - y);
    if (w <= 0 || h <= 0) return false;

    // Plain window copy: the selected region at native resolution, never
    // stretched and never resampled (a raw mosaic must not be interpolated).
    std::vector<uint16_t> cut(static_cast<size_t>(w * h));
    for (int row = 0; row < h; ++row) {
        const uint16_t* srcRow = cfa.data() + static_cast<size_t>(y + row) * width + x;
        std::copy(srcRow, srcRow + w, cut.data() + static_cast<size_t>(row) * w);
    }
    cfa = std::move(cut);

    // The cut frame is a whole "sensor" of its own: the DNG's dimensions and
    // ActiveArea describe the cropped buffer from (0,0) — a reader must not
    // see the original frame geometry. The orientation tag keeps the
    // effective rotation (the reader still turns the pixels upright).
    info.width = static_cast<uint32_t>(w);
    info.height = static_cast<uint32_t>(h);
    info.activeArea = rawedit::Rect{0, 0, w, h};
    return true;
}

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeDngExport(
        JNIEnv* env, jclass, jint fd, jint frameIndex,
        jint manualRotationDeg,
        jfloat cropX, jfloat cropY, jfloat cropW, jfloat cropH,
        jstring outPath, jint dcpHandle) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageOpen;
    const char* pathChars = env->GetStringUTFChars(outPath, nullptr);
    if (pathChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDngWrite,
                 "dng export: out of memory reading the output path "
                 "(recovery: free memory and retry)");
        return JNI_FALSE;
    }
    const std::string path(pathChars);
    env->ReleaseStringUTFChars(outPath, pathChars);

    // 1. Open the clip from the SAF fd (the bridge dups it; the caller's fd
    //    is untouched).
    auto opened = openClipFd(static_cast<int>(fd));
    if (!opened.isOk()) {
        setError(static_cast<int>(opened.code), kStageOpen,
                 std::string("open: ") + rawedit::errorName(opened.code) +
                     " — " + opened.detail);
        return JNI_FALSE;
    }
    std::unique_ptr<rawedit::Source> src = std::move(*opened.value);

    // 2. Decode the frame (the expensive step — seconds on a 4K frame).
    gLastErrorStage = kStageFrameRead;
    auto frame = src->readFrame(static_cast<size_t>(frameIndex));
    if (!frame.isOk()) {
        setError(static_cast<int>(frame.code), kStageFrameRead,
                 std::string("frame read: ") + rawedit::errorName(frame.code) +
                     " — " + frame.detail);
        return JNI_FALSE;
    }
    // Section 5 (owner request 2026-11-11): the frame's orientationDeg is
    // the CONTAINER orientation (the per-frame override when the source
    // declares one — see Source.cpp frameInfo). The Kotlin layer snapshots
    // the user's manual rotation delta (job.manualRotationDeg) and passes
    // it here; the DNG's Orientation tag must carry the EFFECTIVE rotation
    // (container + manual) while the CFA itself stays unrotated — a DNG is
    // the raw mosaic, rotation belongs to the reader. The tag mapping lives
    // in DngWriter.cpp tiffOrientation (90->6, 180->3, 270->8, else 1) and
    // is mirrored in the JVM-tested data/RotationState.dngOrientationTag.
    rawedit::FrameInfo info = src->frameInfo(static_cast<size_t>(frameIndex));
    const int effectiveDeg =
        (((info.orientationDeg + manualRotationDeg) % 360) + 360) % 360;
    info.orientationDeg = effectiveDeg;
    const rawedit::RawMeta& meta = src->rawMeta();

    // 2b. RAW-09: cut the selected region from the decoded CFA before the
    //     write. The fractions arrive in effective-upright space; the cut
    //     maps them into source space, aligns to the 2x2 Bayer grid and
    //     copies the window — native resolution, never stretched. The
    //     straighten dial is deliberately NOT applied here: the raw mosaic
    //     must not be resampled (documented RAW-09 skip).
    dngCropCut(*frame.value, info, effectiveDeg,
               cropX, cropY, cropW, cropH);

    // 3. Write the CFA DNG to the staging path (writeCfaDng removes a
    //    partial file on failure, so the staging file exists only on
    //    success — the Kotlin layer renames it into place).
    gLastErrorStage = kStageDngWrite;
    rawedit::DngExtraMeta extra;
    extra.dcpProfile = gles::DcpRegistry::get(dcpHandle);
    rawedit::Result<void> written = rawedit::writeCfaDng(
        path, frame.value->data(), info, meta, extra);
    if (!written.isOk()) {
        setError(static_cast<int>(written.code), kStageDngWrite,
                 std::string("dng write: ") + rawedit::errorName(written.code) +
                     " — " + written.detail);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// Stacked "Clean frame" DNG export (feature-expansion WP 10.3) ----------------
//
// Same one-shot shape as nativeDngExport (open from fd, no handle
// registry, runs on the export engine thread): rawedit::stackCfa merges
// frameCount frames around frameIndex (robustness = the sheet's ghost
// protection), the result is cut by the job's crop (RAW-09, the same
// dngCropCut) and written by rawedit::writeStackDng — 16-bit CFA, black 0 /
// white 65535, NoiseProfile / N_eff, ImageDescription "Ritimcraw stack: N
// frames (M used)", the container's camera identity, and the DCP when F5
// is active and its policy allows embedding.
//
// progress (may be null) is a java.util.function.DoublePredicate: test(f)
// hears [0, 1] on THIS thread (stackCfa reports on the caller's thread);
// false — or a thrown exception — sets the CancelToken, and the stack stops
// at its next poll with ErrorCode::Cancelled (code 5, stage frame read).
// Returns float[] {used, rejected, meanEffectiveFrames, rejected frame
// indices...} on success, null on failure (code/stage/detail as usual).
JNIEXPORT jfloatArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeStackDngExport(
        JNIEnv* env, jclass, jint fd, jint frameIndex, jint frameCount,
        jfloat robustness, jint manualRotationDeg,
        jfloat cropX, jfloat cropY, jfloat cropW, jfloat cropH,
        jstring outPath, jint dcpHandle, jobject progress) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageOpen;
    const char* pathChars = env->GetStringUTFChars(outPath, nullptr);
    if (pathChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDngWrite,
                 "stack dng export: out of memory reading the output path "
                 "(recovery: free memory and retry)");
        return nullptr;
    }
    const std::string path(pathChars);
    env->ReleaseStringUTFChars(outPath, pathChars);

    auto opened = openClipFd(static_cast<int>(fd));
    if (!opened.isOk()) {
        setError(static_cast<int>(opened.code), kStageOpen,
                 std::string("open: ") + rawedit::errorName(opened.code) +
                     " — " + opened.detail);
        return nullptr;
    }
    std::unique_ptr<rawedit::Source> src = std::move(*opened.value);

    jmethodID test = nullptr;
    if (progress != nullptr) {
        jclass cls = env->GetObjectClass(progress);
        test = env->GetMethodID(cls, "test", "(D)Z");
        env->DeleteLocalRef(cls);
        if (test == nullptr) env->ExceptionClear();
    }
    rawedit::CancelToken token;
    auto onProgress = [&](float f) {
        if (test == nullptr || token.cancelled()) return;
        const jboolean keepGoing =
            env->CallBooleanMethod(progress, test, static_cast<jdouble>(f));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            token.cancel();
        } else if (!keepGoing) {
            token.cancel();
        }
    };

    gLastErrorStage = kStageFrameRead;
    rawedit::StackParams params;
    params.frameCount = std::max(2, static_cast<int>(frameCount));
    params.refIndex = static_cast<size_t>(std::max(0, static_cast<int>(frameIndex)));
    params.robustness = std::max(0.05f, static_cast<float>(robustness));
    auto stacked = rawedit::stackCfa(*src, params, onProgress, token);
    if (!stacked.isOk()) {
        setError(static_cast<int>(stacked.code), kStageFrameRead,
                 std::string("stack: ") + rawedit::errorName(stacked.code) +
                     " — " + stacked.detail);
        return nullptr;
    }
    rawedit::StackResult& r = *stacked.value;

    // Orientation and crop: the single-frame export's rules (section 5 +
    // RAW-09) applied to the merged mosaic.
    const int effectiveDeg =
        (((r.info.orientationDeg + manualRotationDeg) % 360) + 360) % 360;
    r.info.orientationDeg = effectiveDeg;
    r.info.width = static_cast<uint32_t>(r.w);
    r.info.height = static_cast<uint32_t>(r.h);
    if (dngCropCut(r.cfa, r.info, effectiveDeg, cropX, cropY, cropW, cropH)) {
        r.w = static_cast<int>(r.info.width);
        r.h = static_cast<int>(r.info.height);
    }

    // Camera identity: only what the container really carries (the
    // DngExtraMeta honesty rule — absent stays absent).
    gLastErrorStage = kStageDngWrite;
    rawedit::DngExtraMeta extra;
    const rawedit::ContainerIdentity& id = src->containerIdentity();
    extra.make = id.manufacturer;
    extra.model = !id.buildModel.empty() ? id.buildModel : id.deviceModel;
    extra.uniqueCameraModel = id.uniqueCameraModel;
    extra.fNumber = id.aperture;
    extra.focalLength35mm = src->rawMeta().focalLengthMm;
    extra.captureTimeUtc = rawedit::dngDateTimeUtc(r.info.recvdMs);
    extra.dcpProfile = gles::DcpRegistry::get(dcpHandle);
    rawedit::Result<void> written = rawedit::writeStackDng(path, r, extra);
    if (!written.isOk()) {
        setError(static_cast<int>(written.code), kStageDngWrite,
                 std::string("dng write: ") + rawedit::errorName(written.code) +
                     " — " + written.detail);
        return nullptr;
    }

    std::vector<jfloat> report;
    report.push_back(static_cast<jfloat>(r.stats.used));
    report.push_back(static_cast<jfloat>(r.stats.rejected));
    report.push_back(static_cast<jfloat>(r.stats.meanEffectiveFrames));
    for (size_t i : r.stats.rejectedFrames) report.push_back(static_cast<jfloat>(i));
    jfloatArray out = env->NewFloatArray(static_cast<jsize>(report.size()));
    if (out == nullptr) return nullptr;
    env->SetFloatArrayRegion(out, 0, static_cast<jsize>(report.size()), report.data());
    return out;
}

// Linear DNG export ---------------------------------------------------------------
//
// RAW-13 (owner spec section 3): the demosaiced, LINEAR scene-referred
// deliverable, a separate file contract from the CFA DNG above. Same
// one-shot shape as nativeDngExport (open from fd, decode frame, write to
// the staging path; no handle registry, safe from any single engine
// thread), with the minimal develop between read and write:
//   developLinear (Develop.cpp) = stage 1 black/white normalization
//   (frame-preferred levels) + stage 4 bilinear demosaic + stage 5 as-shot
//   white balance, nothing else — the linear output and the display tone
//   map are separate paths ("Görüntüleme ton eşlemesi ile lineer veri
//   çıkışı ayrı yollar"). The exact stage list is recorded in the file's
//   ImageDescription tag (270) by writeLinearDng.
//
// The metadata decisions (writeLinearDng): BlackLevel 0 / WhiteLevel 65535
// (stage 1 already mapped the sensor range to 0..1), AsShotNeutral
// (1,1,1) (the WB multiply is baked into the pixels — a reader must not
// double-apply), ColorMatrix1 kept as-is (the pixels stay in the
// camera-native primaries). Rotation: same contract as the CFA export —
// the Orientation tag carries container + manual while the pixels stay
// unrotated (rotation belongs to the reader).

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeLinearDngExport(
        JNIEnv* env, jclass, jint fd, jint frameIndex,
        jint manualRotationDeg,
        jfloat cropX, jfloat cropY, jfloat cropW, jfloat cropH,
        jstring outPath, jint dcpHandle) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageOpen;
    const char* pathChars = env->GetStringUTFChars(outPath, nullptr);
    if (pathChars == nullptr) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDngWrite,
                 "linear dng export: out of memory reading the output path "
                 "(recovery: free memory and retry)");
        return JNI_FALSE;
    }
    const std::string path(pathChars);
    env->ReleaseStringUTFChars(outPath, pathChars);

    // 1. Open the clip from the SAF fd (the bridge dups it; the caller's fd
    //    is untouched).
    auto opened = openClipFd(static_cast<int>(fd));
    if (!opened.isOk()) {
        setError(static_cast<int>(opened.code), kStageOpen,
                 std::string("open: ") + rawedit::errorName(opened.code) +
                     " — " + opened.detail);
        return JNI_FALSE;
    }
    std::unique_ptr<rawedit::Source> src = std::move(*opened.value);

    // 2. Decode the frame (the expensive step — seconds on a 4K frame).
    gLastErrorStage = kStageFrameRead;
    auto frame = src->readFrame(static_cast<size_t>(frameIndex));
    if (!frame.isOk()) {
        setError(static_cast<int>(frame.code), kStageFrameRead,
                 std::string("frame read: ") + rawedit::errorName(frame.code) +
                     " — " + frame.detail);
        return JNI_FALSE;
    }
    rawedit::FrameInfo info = src->frameInfo(static_cast<size_t>(frameIndex));
    // Same effective-rotation contract as the CFA export (owner request
    // 2026-11-11 section 5): the tag carries container + manual, the pixels
    // stay unrotated.
    const int effectiveDeg =
        (((info.orientationDeg + manualRotationDeg) % 360) + 360) % 360;
    info.orientationDeg = effectiveDeg;
    const rawedit::RawMeta& meta = src->rawMeta();

    // 2b. RAW-09: the crop cut runs BEFORE developLinear, so the demosaic
    //     works on the selected region only (a cut after the demosaic would
    //     leave the RGB buffer at full size). Same Bayer-aligned plain
    //     window copy as the CFA arm; straighten is a documented skip.
    dngCropCut(*frame.value, info, effectiveDeg,
               cropX, cropY, cropW, cropH);

    // 3. The minimal linear develop (stage 1 + demosaic + WB; the stage list
    //    is recorded in the file's ImageDescription). A camera failure here
    //    is a develop-stage failure, not a write failure.
    gLastErrorStage = kStageDevelop;
    const std::vector<uint16_t> rgb =
        rawedit::developLinear(frame.value->data(), info, meta);
    if (rgb.empty()) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported),
                 kStageDevelop,
                 "linear develop: empty frame (recovery: reopen the clip)");
        return JNI_FALSE;
    }

    // 4. Write the Linear DNG to the staging path (writeLinearDng removes a
    //    partial file on failure, so the staging file exists only on
    //    success — the Kotlin layer renames it into place).
    gLastErrorStage = kStageDngWrite;
    rawedit::DngExtraMeta extra;
    extra.dcpProfile = gles::DcpRegistry::get(dcpHandle);
    rawedit::Result<void> written = rawedit::writeLinearDng(
        path, rgb.data(), info, meta, extra);
    if (!written.isOk()) {
        setError(static_cast<int>(written.code), kStageDngWrite,
                 std::string("linear dng write: ") +
                     rawedit::errorName(written.code) + " — " + written.detail);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// CinemaDNG sequence frame export ------------------------------------------------
//
// (docs/CINEMADNG_EXPORT_PLAN.md R1-2/R1-3, night E-F 2026-11-27): the
// sequence exporter writes each frame's DNG straight into the user's SAF
// folder — ContentResolver.openFileDescriptor(childUri, "w") hands a RAW
// POSIX fd, and this door writes the frame to it. No byte[] ever crosses
// the seam (a 4K CFA frame is ~16-17 MB; a Java byte copy per frame would
// double the allocation churn for nothing).
//
// THE CONTRACT (one call = one sequence frame, the Kotlin CinemaDngExporter
// owns the loop):
//   - sourceFd: the clip's read-only fd (dup'd by Source::open — the
//     caller's fd is untouched; the whole call is one-shot, no handle
//     registry, safe from the single export engine thread);
//   - frameIndex: the CLIP-relative frame index (the caller derived the
//     output index already);
//   - fpsNum/fpsDen: the sequence's EXACT fps rational (30000/1001 for
//     29.97 — never a 1e6 approximation; the FrameRate tag and the SMPTE
//     arithmetic share the one value);
//   - tcHour/tcMinute/tcSecond/tcFrame: the sequence's START timecode
//     (frame 0's SMPTE code; default 00:00:00:00 — the owner's open
//     question, a parameter, never a guess);
//   - frameOffset: how many frames THIS output frame sits after frame 0
//     (the caller's output index; the per-frame code derives here);
//   - outFd: the SAF child document's WRITE fd, owned and closed by the
//     caller (writeCfaDngToFd never dups or closes it).
//
// True on success. On false the thread-local error accessors say why
// (stage 0 open, 1 frame read, 3 dng write); whatever was written to outFd
// stays — the CALLER deletes the SAF document (the sequence's
// partial-result rule: written frames are preserved, never silently
// deleted).
//
// NO GRADE (the feature's own scope note): the CFA is the raw mosaic —
// grade/develop/NR/geometry are NOT applied, by owner decision ("çıktı ham
// CFA; arayüzde bir satırla anlatılır").

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeCinemaDngExportFrame(
        JNIEnv* env, jclass, jint sourceFd, jint frameIndex,
        jint fpsNum, jint fpsDen,
        jint tcHour, jint tcMinute, jint tcSecond, jint tcFrame,
        jint frameOffset, jint outFd, jint dcpHandle) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageOpen;

    // 1. Open the clip from the SAF fd (the bridge dups it).
    auto opened = openClipFd(static_cast<int>(sourceFd));
    if (!opened.isOk()) {
        setError(static_cast<int>(opened.code), kStageOpen,
                 std::string("open: ") + rawedit::errorName(opened.code) +
                     " — " + opened.detail);
        return JNI_FALSE;
    }
    std::unique_ptr<rawedit::Source> src = std::move(*opened.value);

    // 2. Decode the frame (the expensive step — seconds on a 4K frame).
    //    No grade: the CFA is the raw mosaic.
    gLastErrorStage = kStageFrameRead;
    auto frame = src->readFrame(static_cast<size_t>(frameIndex));
    if (!frame.isOk()) {
        setError(static_cast<int>(frame.code), kStageFrameRead,
                 std::string("frame read: ") + rawedit::errorName(frame.code) +
                     " — " + frame.detail);
        return JNI_FALSE;
    }
    const rawedit::FrameInfo info = src->frameInfo(static_cast<size_t>(frameIndex));
    const rawedit::RawMeta& meta = src->rawMeta();

    // 3. The per-frame sequence meta: this frame's SMPTE code (start +
    //    frameOffset under the exact fps) and the exact FrameRate rational.
    //    A zero/invalid rational is a caller bug — refuse honestly before
    //    the write, never a guessed tag.
    if (fpsNum <= 0 || fpsDen <= 0) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDngWrite,
                 "cinema dng: fps rational must be positive "
                 "(recovery: re-queue the export)");
        return JNI_FALSE;
    }
    rawedit::DngSequenceMeta seq;
    seq.hasTimeCodes = true;
    rawedit::smpteTimeCodes(tcHour, tcMinute, tcSecond, tcFrame, frameOffset,
                            static_cast<double>(fpsNum) / static_cast<double>(fpsDen),
                            seq.timeCodes);
    seq.hasFrameRate = true;
    seq.frameRateNum = static_cast<uint32_t>(fpsNum);
    seq.frameRateDen = static_cast<uint32_t>(fpsDen);

    // 4. Write the DNG bytes straight to the SAF write fd (no path, no
    //    byte[] copy — writeCfaDngToFd). Whatever was written stays on a
    //    failure; the caller deletes the document.
    gLastErrorStage = kStageDngWrite;
    rawedit::DngExtraMeta extra;
    extra.dcpProfile = gles::DcpRegistry::get(dcpHandle);
    const rawedit::Result<void> written = rawedit::writeCfaDngToFd(
        static_cast<int>(outFd), frame.value->data(), info, meta,
        extra, seq);
    if (!written.isOk()) {
        setError(static_cast<int>(written.code), kStageDngWrite,
                 std::string("dng write: ") + rawedit::errorName(written.code) +
                     " — " + written.detail);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// CinemaDNG sequence audio (night E-F): the sequence exporter writes the
// WAV itself (CinemaDngWav on the Kotlin side frames the PCM bytes), but
// the PCM still comes from the decoder — and unlike the MP4 exporter the
// sequence path is ONE-SHOT (a raw fd, no session handle), so these two
// doors open their own throwaway Source per call. The fd is dup'd by
// Source::open (the caller's copy is untouched), and each call is
// self-contained — safe from the single export engine thread.

JNIEXPORT jintArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeAudioInfoForFd(
        JNIEnv* env, jclass, jint fd) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageOpen;
    auto opened = openClipFd(static_cast<int>(fd));
    if (!opened.isOk()) {
        setError(static_cast<int>(opened.code), kStageOpen,
                 std::string("open: ") + rawedit::errorName(opened.code) +
                     " — " + opened.detail);
        return nullptr;
    }
    std::unique_ptr<rawedit::Source> src = std::move(*opened.value);
    const auto infoResult = src->audioInfo();
    const rawedit::AudioInfo info = infoResult.isOk()
        ? *infoResult.value : rawedit::AudioInfo{};
    jint out[2] = {info.sampleRate, info.channels};
    jintArray arr = env->NewIntArray(2);
    if (arr == nullptr) return nullptr;
    env->SetIntArrayRegion(arr, 0, 2, out);
    return arr;
}

JNIEXPORT jshortArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeReadAudioForFd(
        JNIEnv* env, jclass, jint fd) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageFrameRead;
    auto opened = openClipFd(static_cast<int>(fd));
    if (!opened.isOk()) {
        setError(static_cast<int>(opened.code), kStageOpen,
                 std::string("open: ") + rawedit::errorName(opened.code) +
                     " — " + opened.detail);
        return nullptr;
    }
    std::unique_ptr<rawedit::Source> src = std::move(*opened.value);
    auto result = src->readAudio();
    if (!result.isOk()) {
        setError(static_cast<int>(result.code), kStageFrameRead,
                 std::string("readAudio: ") + rawedit::errorName(result.code) +
                     " — " + result.detail);
        return nullptr;
    }
    const std::vector<int16_t>& audio = *result.value;
    const jsize n = static_cast<jsize>(audio.size());
    jshortArray out = env->NewShortArray(n);
    if (out == nullptr) return nullptr;
    env->SetShortArrayRegion(out, 0, n, audio.data());
    return out;
}

// Encoded (Mi-Log MP4) develop ---------------------------------------------------
//
// The encoded decode path (sprint plan Task 6): the Kotlin EncodedSource
// state machine decodes a frame via MediaCodec (MediaExtractor/MediaCodec
// adapters on the Kotlin side), packs it as NV12 (or I420), and hands it
// here. This entry develops it with the same preview tail as the MCRAW path —
// developEncoded (limited-range YUV -> RGB -> Mi-Log decode -> WB/temp/tint/
// exposure -> sharpness/detail/tonemap, the shared COL-15/COL-16 stages,
// then the optional stage-22 LUT, COL-07) ->
// linearToRec709 -> clamp -> 8-bit ARGB, rotated upright by the container's
// rotation hint — the same [width, height, then w*h ARGB_8888 ints] contract
// as nativePreviewRender, so the preview UI is identical for both source
// kinds. No handle registry: the frame is stateless input.
//
// The frame bytes arrive as three flat arrays (mirroring rawedit::YuvFrame):
//   semiPlanar true  = NV12: yPlane + interleaved UV in uPlane (vPlane unused)
//   semiPlanar false = I420: y, u, v planes
// stride/uvStride are bytes per luma/chroma row (0 = width / width/2). The
// develop uses tempK/tint/exposureEv of the grade plus the detail/tonemap
// stages (developEncoded's contract); the other grade fields travel anyway
// (flat-register style, one signature for every develop entry point).

// (2026-12-05 fix) Shared ordinal mapper for EncodedColorSpec.nativeTransfer:
// both nativeEncodedDevelop and the striped path previously duplicated the
// ternary up to 9 (Hlg), silently falling back to MiLog for InstaLog (10) and
// GpLog2 (11) added in commit a80ff9a4. Keep this in sync with Transfer.h and
// gles/EncodedYuvPass.cpp.
static inline rawedit::EncodedTransfer encodedTransferOf(jint transfer) {
    switch (transfer) {
        case 1:  return rawedit::EncodedTransfer::Rec709;
        case 2:  return rawedit::EncodedTransfer::Srgb;
        case 3:  return rawedit::EncodedTransfer::Linear;
        case 4:  return rawedit::EncodedTransfer::McrawProxy;
        case 5:  return rawedit::EncodedTransfer::MiLogBypass;
        case 6:  return rawedit::EncodedTransfer::SamsungLog;
        case 7:  return rawedit::EncodedTransfer::AppleLog2;
        case 8:  return rawedit::EncodedTransfer::Pq;       // BUG-03: real BT.2100 HDR curves (8/9 after the F-03 rebase)
        case 9:  return rawedit::EncodedTransfer::Hlg;
        case 10: return rawedit::EncodedTransfer::InstaLog; // (2026-12-05) Insta360 I-Log
        case 11: return rawedit::EncodedTransfer::GpLog2;   // (2026-12-05) GoPro GP-Log2
        default: return rawedit::EncodedTransfer::MiLog;
    }
}

JNIEXPORT jintArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeEncodedDevelop(
        JNIEnv* env, jclass,
        jbyteArray yPlane, jbyteArray uPlane, jbyteArray vPlane,
        jint width, jint height, jint stride, jint uvStride,
        jboolean semiPlanar, jboolean isBt709, jint orientationDeg,
        jint bitDepth, jboolean fullRange, jint matrix, jint transfer, jint primaries,
        jfloat exposureEv, jfloat highlights, jfloat tempK, jfloat tint,
        jfloat saturation, jfloat blackPoint, jfloat whitePoint,
        jfloat shadows, jfloat midtones, jfloat contrast,
        jboolean asShot, jboolean highlightReconstruction, jboolean keepVignetting,
        jboolean highlightRecovery, jboolean glitterSuppress,
        jfloat sharpness, jfloat detail, jint tonemap,
        jstring lutPath, jfloat lutStrength,
        jfloat noiseReduction, jfloat chromaDenoise,
        jboolean temporalNr, jfloat temporalStrength,
        jfloat wheelShadowX, jfloat wheelShadowY,
        jfloat wheelMidX, jfloat wheelMidY,
        jfloat wheelHighX, jfloat wheelHighY,
        jfloat splitShadowHue, jfloat splitHighlightHue,
        jfloat splitBalance,
        jint lutRole, jint lutInGamut, jint lutInTransfer,
        jint lutOutGamut, jint lutOutTransfer,
        jfloatArray chainWire) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageDevelop;
    // F1-6 (plan §8, K11: nodes open for encoded too — the CPU side): the
    // appended chain wire; null = the legacy fast path, byte-identical.
    std::unique_ptr<gles::NodeChainDecoded> chain;
    if (!v2ChainFor(env, chainWire, &chain)) return nullptr;
    // Resolve the stage-24 LUT first (COL-07): a parse failure fails the
    // develop with the lut error.
    const rawedit::Lut* lut = nullptr;
    if (!resolveLut(env, lutPath, &lut)) return nullptr;
    // Resolve the managed binding (2026-11-13): all five -1 = the legacy
    // stage-24 pair, byte-identical.
    const rawedit::CompiledLutBinding* binding = nullptr;
    resolveBinding(lut, lutRole, lutInGamut, lutInTransfer,
                   lutOutGamut, lutOutTransfer, &binding);
    // Temporal NR (DN-05..DN-09) is a CFA-frame stage; the encoded path has
    // no CFA and no neighbor frames available at this seam, so the two
    // fields travel for signature parity (one signature across every
    // develop entry point) and are ignored here. developEncoded never reads
    // them; the encoded UI keeps the control MCRAW-gated. The color wheel /
    // split-tone fields (COL-13) travel the same way: tone-band stages are
    // MCRAW-only (the encoded path grades via its WB/temp/tint/exposure
    // loop), so they ride the signature for parity and are ignored here.

    if (width <= 0 || height <= 0 || yPlane == nullptr || uPlane == nullptr ||
        (semiPlanar == JNI_FALSE && vPlane == nullptr)) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 "develop: unsupported — the decoded frame is empty or malformed "
                 "(recovery: re-import the clip)");
        return nullptr;
    }

    // Copy the plane bytes (GetByteArrayElements may pin/copy; the release
    // mode below is abort for read-only use, so no writeback is expected).
    const jsize yLen = env->GetArrayLength(yPlane);
    const jsize uLen = env->GetArrayLength(uPlane);
    const jsize vLen = vPlane != nullptr ? env->GetArrayLength(vPlane) : 0;
    // E0: 10-bit frames carry 16-bit little-endian MSB-aligned words, so
    // every sample is two bytes and strides stay in BYTES.
    if (bitDepth != 8 && bitDepth != 10) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 "develop: unsupported — the decoded frame's bit depth is not 8 or 10 "
                 "(recovery: re-import the clip)");
        return nullptr;
    }
    const int bps = bitDepth > 8 ? 2 : 1;
    const int s = stride > 0 ? stride : width * bps;
    const int us = uvStride > 0 ? uvStride : ((width + 1) / 2) * (semiPlanar != JNI_FALSE ? 2 : 1) * bps;

    rawedit::YuvFrame frame;
    frame.width = static_cast<uint32_t>(width);
    frame.height = static_cast<uint32_t>(height);
    frame.semiPlanar = semiPlanar != JNI_FALSE;
    frame.stride = s;
    frame.uvStride = us;
    frame.bitDepth = bitDepth;
    frame.fullRange = fullRange != JNI_FALSE;
    frame.matrix = matrix == 0 ? rawedit::YuvMatrix::BT601
                 : matrix == 2 ? rawedit::YuvMatrix::BT2020
                 : rawedit::YuvMatrix::BT709;
    // (2026-12-05 fix) route through encodedTransferOf so InstaLog (10) and GpLog2 (11) do not fall back to MiLog.
    frame.transfer = encodedTransferOf(transfer);
    frame.primaries = primaries == 1 ? rawedit::EncodedPrimaries::BT2020
                   : primaries == 2 ? rawedit::EncodedPrimaries::AppleWideGamut
                                     : rawedit::EncodedPrimaries::BT709;

    // Size check before any copy: the develop indexes y up to
    // (height-1)*stride + width-1 and the chroma grid up to
    // (ch-1)*uvStride + (cw-1)*2 (+1 for the interleaved V byte).
    const long long cw = (static_cast<long long>(width) + 1) / 2;
    const long long ch = (static_cast<long long>(height) + 1) / 2;
    const long long yNeed = static_cast<long long>(height - 1) * s + static_cast<long long>(width) * bps;
    const long long cNeed = frame.semiPlanar
        ? static_cast<long long>(ch - 1) * us + ((cw - 1) * 2 + 2) * bps
        : static_cast<long long>(ch - 1) * us + cw * bps;
    if (yLen < yNeed || uLen < cNeed ||
        (!frame.semiPlanar && (vLen < cNeed))) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 "develop: unsupported — the decoded frame's planes are smaller "
                 "than its dimensions (recovery: re-import the clip)");
        return nullptr;
    }

    {
        jbyte* yBytes = env->GetByteArrayElements(yPlane, nullptr);
        if (yBytes == nullptr) return nullptr;
        frame.y.assign(reinterpret_cast<const uint8_t*>(yBytes),
                       reinterpret_cast<const uint8_t*>(yBytes) + yLen);
        env->ReleaseByteArrayElements(yPlane, yBytes, JNI_ABORT);

        jbyte* uBytes = env->GetByteArrayElements(uPlane, nullptr);
        if (uBytes == nullptr) return nullptr;
        frame.u.assign(reinterpret_cast<const uint8_t*>(uBytes),
                       reinterpret_cast<const uint8_t*>(uBytes) + uLen);
        env->ReleaseByteArrayElements(uPlane, uBytes, JNI_ABORT);

        if (vPlane != nullptr) {
            jbyte* vBytes = env->GetByteArrayElements(vPlane, nullptr);
            if (vBytes == nullptr) return nullptr;
            frame.v.assign(reinterpret_cast<const uint8_t*>(vBytes),
                           reinterpret_cast<const uint8_t*>(vBytes) + vLen);
            env->ReleaseByteArrayElements(vPlane, vBytes, JNI_ABORT);
        }
    }

    try {
        // 1. developEncoded: limited-range YUV -> RGB -> Mi-Log decode ->
        //    WB/temp/tint/exposure -> sharpness/detail/tonemap
        //    (core/Transfer.h).
        rawedit::ImageF img = rawedit::developEncoded(
            frame,
            gradeFromKotlin(exposureEv, highlights, tempK, tint,
                            saturation, blackPoint, whitePoint,
                            shadows, midtones, contrast,
                            asShot, highlightReconstruction, keepVignetting,
                            highlightRecovery == JNI_TRUE, glitterSuppress == JNI_TRUE,
                            sharpness, detail, tonemap, lutStrength,
                            noiseReduction, chromaDenoise,
                            temporalNr == JNI_TRUE, temporalStrength,
                            wheelShadowX, wheelShadowY,
                            wheelMidX, wheelMidY,
                            wheelHighX, wheelHighY,
                            splitShadowHue, splitHighlightHue,
                            splitBalance),
            isBt709 != JNI_FALSE, lut, binding);
        if (img.w == 0 || img.h == 0 || img.rgb.empty()) {
            setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                     "develop: unsupported — the frame is too small to develop "
                     "(recovery: re-import the clip)");
            return nullptr;
        }

        // 1b. The v2 node chain (F1-6, plan §8/K11): the encoded path has
        //     no warp, so the chain composes directly after developEncoded
        //     (the plan's "nodes are a new feature for encoded" — the same
        //     CPU reference). Null chain = the legacy fast path.
        bool drtOutput = false;
        if (!applyV2ChainCpu(chain.get(), img, &drtOutput)) {
            setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                     "develop: the v2 node chain exceeds the N1 limits "
                     "(recovery: cap the chain at 8 nodes)");
            return nullptr;
        }

        // BULGU 2 (12-parity review, night 2026-11-28): a MiLogBypass frame's
        // pixels are LOG CODES (the decode was skipped — the sample code IS
        // the working-space value), so the tail's linearToRec709 would stack
        // a SECOND gamma on a gamma-like code (mid-grey 0.453 -> 0.670). The
        // bypass route hands the flat log picture straight to the 8-bit
        // quantize — exactly like the drtOutput leg above, whose output is
        // already display-coded (plan §3.4). Every other transfer (MiLog/
        // Rec709/Srgb/Linear/McrawProxy) keeps the OETF verbatim.
        const bool bypassTail = transfer == 5;
        // 2. linearToRec709 -> clamp -> 8-bit ARGB, rotated upright (the
        //    same rotation math as developToArgb, so an encoded clip and an
        //    MCRAW clip of the same scene show identical orientation).
        //    (F1-6: the OpenDRT output is display-CODED — the OETF is
        //    skipped there, plan §3.4. BULGU 2: the MiLogBypass output is
        //    log-CODED — the OETF is skipped there too, never a double
        //    gamma on the flat log picture the user chose.)
        const jsize w = static_cast<jsize>(img.w);
        const jsize h = static_cast<jsize>(img.h);
        const int orient = ((orientationDeg % 360) + 360) % 360;
        jsize outW = w;
        jsize outH = h;
        if (orient == 90 || orient == 270) {
            outW = h;
            outH = w;
        }
        const jsize n = outW * outH;
        std::vector<jint> out(static_cast<size_t>(n) + 2);
        out[0] = outW;
        out[1] = outH;
        jint* px = out.data() + 2;
        for (jsize y = 0; y < outH; ++y) {
            for (jsize x = 0; x < outW; ++x) {
                jsize si;
                switch (orient) {
                    case 90:  si = static_cast<jsize>(h - 1 - x) * w + y; break;
                    case 180: si = static_cast<jsize>(h - 1 - y) * w + (w - 1 - x); break;
                    case 270: si = x * w + (w - 1 - y); break;
                    default:  si = y * w + x; break;
                }
                const float r = (drtOutput || bypassTail) ? img.rgb[static_cast<size_t>(si) * 3 + 0]
                    : rawedit::linearToRec709(img.rgb[static_cast<size_t>(si) * 3 + 0]);
                const float g = (drtOutput || bypassTail) ? img.rgb[static_cast<size_t>(si) * 3 + 1]
                    : rawedit::linearToRec709(img.rgb[static_cast<size_t>(si) * 3 + 1]);
                const float b = (drtOutput || bypassTail) ? img.rgb[static_cast<size_t>(si) * 3 + 2]
                    : rawedit::linearToRec709(img.rgb[static_cast<size_t>(si) * 3 + 2]);
                px[static_cast<size_t>(y) * outW + x] =
                    0xFF000000 |
                    (static_cast<jint>(toByte(r)) << 16) |
                    (static_cast<jint>(toByte(g)) << 8) |
                    static_cast<jint>(toByte(b));
            }
        }
        jintArray arr = env->NewIntArray(n + 2);
        if (arr == nullptr) return nullptr;
        env->SetIntArrayRegion(arr, 0, n + 2, out.data());
        return arr;
    } catch (const std::bad_alloc&) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 "develop: out of memory developing the frame "
                 "(recovery: free memory and retry)");
        return nullptr;
    } catch (const std::exception& e) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 std::string("develop: ") + e.what() + " (recovery: reopen the clip)");
        return nullptr;
    }
}

// A7 (night 2026-11-26): the striped CPU oracle — the encoded export's
// bounded-memory develop, the fallback for frames the whole-frame path
// cannot hold on the JVM heap (8K: planes + ARGB + RGB888 ~= 281 MB). The
// develop math is IDENTICAL to nativeEncodedDevelop above — the same
// gradeFromKotlin, the same developEncoded, the same v2 chain and the same
// linearToRec709+toByte tail — but the frame is consumed in horizontal
// stripes (rawedit::planEncodedStripes): each stripe copies ONLY its
// luma+chroma rows out of the JVM plane arrays (GetByteArrayRegion, bounded
// by the stripe), develops the stripe view with kEncodedStripeMargin rows
// of context, runs the tail for the emitted rows and writes them into the
// one full-frame RGB888 output (SetByteArrayRegion per stripe). Peak
// native memory is one stripe's ImageF + stage planes (the whole-frame
// path holds the full 33 MP ImageF plus its stage planes at once); peak
// JVM memory is the decoded planes (passed in place, no copy) + the output
// bytes — exactly what the caller's guard (EncodedExportPlanner) counts.
// Bit-exactness with the whole-frame path is locked by
// core/tests/test_develop_stripes.cpp. The output is NOT rotated (the
// export pipeline rotates pixels itself; the whole-frame caller passes
// orientation 0 for the same reason). Null + error accessors on failure.
// The plane bytes, layouts and strides arrive exactly like
// nativeEncodedDevelop's (vPlane null for semi-planar).
JNIEXPORT jbyteArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeEncodedDevelopStriped(
        JNIEnv* env, jclass,
        jbyteArray yPlane, jbyteArray uPlane, jbyteArray vPlane,
        jint width, jint height, jint stride, jint uvStride,
        jboolean semiPlanar, jboolean isBt709,
        jint bitDepth, jboolean fullRange, jint matrix, jint transfer, jint primaries,
        jfloat exposureEv, jfloat highlights, jfloat tempK, jfloat tint,
        jfloat saturation, jfloat blackPoint, jfloat whitePoint,
        jfloat shadows, jfloat midtones, jfloat contrast,
        jboolean asShot, jboolean highlightReconstruction, jboolean keepVignetting,
        jboolean highlightRecovery, jboolean glitterSuppress,
        jfloat sharpness, jfloat detail, jint tonemap,
        jstring lutPath, jfloat lutStrength,
        jfloat noiseReduction, jfloat chromaDenoise,
        jboolean temporalNr, jfloat temporalStrength,
        jfloat wheelShadowX, jfloat wheelShadowY,
        jfloat wheelMidX, jfloat wheelMidY,
        jfloat wheelHighX, jfloat wheelHighY,
        jfloat splitShadowHue, jfloat splitHighlightHue, jfloat splitBalance,
        jint lutRole, jint lutInGamut, jint lutInTransfer,
        jint lutOutGamut, jint lutOutTransfer,
        jfloatArray chainWire, jint stripeRows) {
    gLastErrorCode = 0;
    gLastErrorStage = kStageDevelop;
    // The v2 chain decodes ONCE (the same decode as nativeEncodedDevelop);
    // it is applied per stripe, like the develop itself.
    std::unique_ptr<gles::NodeChainDecoded> chain;
    if (!v2ChainFor(env, chainWire, &chain)) return nullptr;
    const rawedit::Lut* lut = nullptr;
    if (!resolveLut(env, lutPath, &lut)) return nullptr;
    const rawedit::CompiledLutBinding* binding = nullptr;
    resolveBinding(lut, lutRole, lutInGamut, lutInTransfer,
                   lutOutGamut, lutOutTransfer, &binding);
    const rawedit::Grade grade = gradeFromKotlin(
        exposureEv, highlights, tempK, tint,
        saturation, blackPoint, whitePoint,
        shadows, midtones, contrast,
        asShot, highlightReconstruction, keepVignetting,
        highlightRecovery == JNI_TRUE, glitterSuppress == JNI_TRUE,
        sharpness, detail, tonemap, lutStrength,
        noiseReduction, chromaDenoise,
        temporalNr == JNI_TRUE, temporalStrength,
        wheelShadowX, wheelShadowY,
        wheelMidX, wheelMidY,
        wheelHighX, wheelHighY,
        splitShadowHue, splitHighlightHue, splitBalance);

    if (width <= 0 || height <= 0 || yPlane == nullptr || uPlane == nullptr ||
        (semiPlanar == JNI_FALSE && vPlane == nullptr)) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 "develop: unsupported — the decoded frame is empty or malformed "
                 "(recovery: re-import the clip)");
        return nullptr;
    }
    if (bitDepth != 8 && bitDepth != 10) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 "develop: unsupported — the decoded frame's bit depth is not 8 or 10 "
                 "(recovery: re-import the clip)");
        return nullptr;
    }
    const jsize yLen = env->GetArrayLength(yPlane);
    const jsize uLen = env->GetArrayLength(uPlane);
    const jsize vLen = vPlane != nullptr ? env->GetArrayLength(vPlane) : 0;
    const int bps = bitDepth > 8 ? 2 : 1;
    const int s = stride > 0 ? stride : width * bps;
    const int us = uvStride > 0 ? uvStride
        : ((width + 1) / 2) * (semiPlanar != JNI_FALSE ? 2 : 1) * bps;
    // Full-plane bounds (the stripes below read sub-ranges of these):
    // the develop indexes y up to (height-1)*stride + width-1 and the
    // chroma grid up to (ch-1)*uvStride + (cw-1)*2 (+1 for the V word).
    const long long cw = (static_cast<long long>(width) + 1) / 2;
    const long long ch = (static_cast<long long>(height) + 1) / 2;
    const long long yNeed = static_cast<long long>(height - 1) * s
                          + static_cast<long long>(width) * bps;
    const long long cNeed = semiPlanar != JNI_FALSE
        ? static_cast<long long>(ch - 1) * us + ((cw - 1) * 2 + 2) * bps
        : static_cast<long long>(ch - 1) * us + cw * bps;
    if (yLen < yNeed || uLen < cNeed || (semiPlanar == JNI_FALSE && vLen < cNeed)) {
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 "develop: unsupported — the decoded frame's planes are smaller "
                 "than its dimensions (recovery: re-import the clip)");
        return nullptr;
    }

    // The one full-frame output (counted in the caller's heap budget; the
    // bridge writes it stripe by stripe, never a second full copy).
    const size_t outBytes = static_cast<size_t>(width) * static_cast<size_t>(height) * 3;
    if (outBytes > 0x7fffff00LL) { // jsize safety: >2 GB impossible for real clips
        setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                 "develop: unsupported — the frame is too large for a Java array "
                 "(recovery: export at a smaller size)");
        return nullptr;
    }
    jbyteArray out = env->NewByteArray(static_cast<jsize>(outBytes));
    if (out == nullptr) return nullptr; // OOM pending exception propagates

    const uint32_t margin = rawedit::kEncodedStripeMargin;
    const auto plan = rawedit::planEncodedStripes(static_cast<uint32_t>(height),
                                                  static_cast<uint32_t>(stripeRows));
    // The stripe view's buffers (capacity reused across stripes) and the
    // emitted-rows RGB slab.
    rawedit::YuvFrame view;
    view.width = static_cast<uint32_t>(width);
    view.semiPlanar = semiPlanar != JNI_FALSE;
    view.stride = s;
    view.uvStride = us;
    view.bitDepth = bitDepth;
    view.fullRange = fullRange != JNI_FALSE;
    view.matrix = matrix == 0 ? rawedit::YuvMatrix::BT601
                 : matrix == 2 ? rawedit::YuvMatrix::BT2020
                 : rawedit::YuvMatrix::BT709;
    // (2026-12-05 fix) route through encodedTransferOf so InstaLog (10) and GpLog2 (11) do not fall back to MiLog.
    view.transfer = encodedTransferOf(transfer);
    view.primaries = primaries == 1 ? rawedit::EncodedPrimaries::BT2020
                   : primaries == 2 ? rawedit::EncodedPrimaries::AppleWideGamut
                                   : rawedit::EncodedPrimaries::BT709;
    std::vector<uint8_t> rgbRows;

    try {
        for (const auto& range : plan) {
            const uint32_t y0 = range.first, y1 = range.second;
            const uint32_t inTop = y0 > margin ? y0 - margin : 0;
            const uint32_t inBot = std::min(static_cast<uint32_t>(height), y1 + margin);
            const uint32_t rows = inBot - inTop;
            const uint32_t cTop = inTop / 2, cBot = (inBot + 1) / 2;
            const size_t cRows = cBot - cTop;
            view.height = rows;
            // Bounded per-stripe copies: only this stripe's context rows
            // ever exist on the native side.
            view.y.resize(static_cast<size_t>(rows) * static_cast<size_t>(s));
            env->GetByteArrayRegion(yPlane, static_cast<jsize>(static_cast<size_t>(inTop) * s),
                                    static_cast<jsize>(view.y.size()),
                                    reinterpret_cast<jbyte*>(view.y.data()));
            view.u.resize(static_cast<size_t>(cRows) * static_cast<size_t>(us));
            env->GetByteArrayRegion(uPlane, static_cast<jsize>(static_cast<size_t>(cTop) * us),
                                    static_cast<jsize>(view.u.size()),
                                    reinterpret_cast<jbyte*>(view.u.data()));
            if (semiPlanar != JNI_FALSE) {
                view.v.clear();
            } else {
                view.v.resize(static_cast<size_t>(cRows) * static_cast<size_t>(us));
                env->GetByteArrayRegion(vPlane, static_cast<jsize>(static_cast<size_t>(cTop) * us),
                                        static_cast<jsize>(view.v.size()),
                                        reinterpret_cast<jbyte*>(view.v.data()));
            }

            rawedit::ImageF img = rawedit::developEncoded(view, grade,
                                                          isBt709 != JNI_FALSE, lut, binding);
            if (img.w == 0 || img.h == 0 || img.rgb.empty()) {
                setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                         "develop: unsupported — the frame is too small to develop "
                         "(recovery: re-import the clip)");
                return nullptr;
            }
            bool drtOutput = false;
            if (!applyV2ChainCpu(chain.get(), img, &drtOutput)) {
                setError(static_cast<int>(rawedit::ErrorCode::Unsupported), kStageDevelop,
                         "develop: the v2 node chain exceeds the N1 limits "
                         "(recovery: cap the chain at 8 nodes)");
                return nullptr;
            }

            // The tail for the EMITTED rows only (linearToRec709 -> clamp ->
            // round, the whole-frame path's exact per-pixel math).
            // BULGU 2: a MiLogBypass frame's pixels are LOG CODES — the
            // transfer decode was skipped — so the OETF is skipped here too
            // (the whole-frame path's own bypassTail rule; never a double
            // gamma on the flat log picture).
            const bool bypassTail = transfer == 5;
            const uint32_t emitOff = y0 - inTop;
            const size_t outRows = y1 - y0;
            rgbRows.resize(static_cast<size_t>(width) * outRows * 3);
            for (size_t r = 0; r < outRows; ++r) {
                const float* src = &img.rgb[(static_cast<size_t>(emitOff) + r)
                                            * static_cast<size_t>(width) * 3];
                uint8_t* dst = &rgbRows[static_cast<size_t>(r) * static_cast<size_t>(width) * 3];
                for (jsize x = 0; x < width; ++x) {
                    const float r0 = (drtOutput || bypassTail) ? src[x * 3 + 0]
                        : rawedit::linearToRec709(src[x * 3 + 0]);
                    const float g0 = (drtOutput || bypassTail) ? src[x * 3 + 1]
                        : rawedit::linearToRec709(src[x * 3 + 1]);
                    const float b0 = (drtOutput || bypassTail) ? src[x * 3 + 2]
                        : rawedit::linearToRec709(src[x * 3 + 2]);
                    dst[x * 3 + 0] = toByte(r0);
                    dst[x * 3 + 1] = toByte(g0);
                    dst[x * 3 + 2] = toByte(b0);
                }
            }
            env->SetByteArrayRegion(out,
                                    static_cast<jsize>(static_cast<size_t>(y0) * width * 3),
                                    static_cast<jsize>(rgbRows.size()),
                                    reinterpret_cast<const jbyte*>(rgbRows.data()));
        }
        return out;
    } catch (const std::bad_alloc&) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 "develop: out of memory developing the frame "
                 "(recovery: free memory and retry)");
        return nullptr;
    } catch (const std::exception& e) {
        setError(static_cast<int>(rawedit::ErrorCode::IoError), kStageDevelop,
                 std::string("develop: ") + e.what() + " (recovery: reopen the clip)");
        return nullptr;
    }
}

} // extern "C"
