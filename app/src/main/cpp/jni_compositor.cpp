// WP 1.2: JNI entry for the native TimelineCompositor (gles/TimelineCompositor).
// Kept out of jni_bridge.cpp (the jni_encoded_yuv.cpp precedent): the symbols
// resolve by name on NativeSource, the Kotlin wrapper is engine/NativeCompositor.kt.
//
// Contract: a handle is a TimelineCompositor* (0 = create failed); every call
// on a handle comes from the ONE thread that created it (NativeCompositor
// enforces it). Boolean returns: false = the step failed, the detail is in
// nativeCompositorLastError (per-thread, so two compositors on two threads
// never read each other's detail).
//
// Placement arrays: 15 floats [canvasToSource row-major 3x3 (9), clipL, clipT,
// clipR, clipB, srcW, srcH] (CompositorPlacement.toFloatArray).

#include <jni.h>

#include <string>

#include "gles/TimelineCompositor.h"

namespace {

thread_local std::string tLastDetail;

constexpr jsize kPlacementFloats = 15;

rc::TimelineCompositor* fromHandle(jlong handle) {
    return reinterpret_cast<rc::TimelineCompositor*>(static_cast<intptr_t>(handle));
}

bool record(const rawedit::Result<void>& r) {
    if (!r) {
        tLastDetail = r.detail.empty() ? "compositor step failed" : r.detail;
        return false;
    }
    return true;
}

bool readPlacement(JNIEnv* env, jfloatArray arr, rc::Placement* out) {
    if (arr == nullptr || env->GetArrayLength(arr) != kPlacementFloats) {
        tLastDetail = "placement must hold 15 floats";
        return false;
    }
    float v[kPlacementFloats];
    env->GetFloatArrayRegion(arr, 0, kPlacementFloats, v);
    for (int i = 0; i < 9; ++i) out->canvasToSource[i] = v[i];
    out->clipL = v[9];
    out->clipT = v[10];
    out->clipR = v[11];
    out->clipB = v[12];
    out->srcW = static_cast<int>(v[13]);
    out->srcH = static_cast<int>(v[14]);
    return true;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeCompositorCreate(
        JNIEnv*, jclass, jint canvasW, jint canvasH, jint maxSlots, jboolean preferFloat32) {
    tLastDetail.clear();
    auto r = rc::TimelineCompositor::create(canvasW, canvasH, maxSlots, preferFloat32 != JNI_FALSE);
    if (!r) {
        tLastDetail = r.detail.empty() ? "compositor create failed" : r.detail;
        return 0;
    }
    return static_cast<jlong>(reinterpret_cast<intptr_t>(r.value->release()));
}

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeCompositorIsFloat32(JNIEnv*, jclass, jlong handle) {
    rc::TimelineCompositor* c = fromHandle(handle);
    return c != nullptr && c->float32Accum() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeCompositorUpload(
        JNIEnv* env, jclass, jlong handle, jint slot, jshortArray codes, jint w, jint h) {
    rc::TimelineCompositor* c = fromHandle(handle);
    if (c == nullptr || codes == nullptr) { tLastDetail = "null handle/frame"; return JNI_FALSE; }
    if (w <= 0 || h <= 0 || env->GetArrayLength(codes) < static_cast<jlong>(w) * h * 3) {
        tLastDetail = "frame does not fit the array";
        return JNI_FALSE;
    }
    jshort* p = env->GetShortArrayElements(codes, nullptr);
    if (p == nullptr) { tLastDetail = "could not pin the frame"; return JNI_FALSE; }
    const bool ok = record(c->upload(slot, reinterpret_cast<const uint16_t*>(p), w, h));
    env->ReleaseShortArrayElements(codes, p, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeCompositorBegin(
        JNIEnv*, jclass, jlong handle, jfloat r, jfloat g, jfloat b) {
    rc::TimelineCompositor* c = fromHandle(handle);
    if (c == nullptr) { tLastDetail = "null handle"; return JNI_FALSE; }
    const float bg[3] = {r, g, b};
    return record(c->begin(bg)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeCompositorDrawLayer(
        JNIEnv* env, jclass, jlong handle, jint slot, jfloatArray placement, jfloat opacity, jint mode) {
    rc::TimelineCompositor* c = fromHandle(handle);
    if (c == nullptr) { tLastDetail = "null handle"; return JNI_FALSE; }
    rc::LayerDesc d{};
    if (!readPlacement(env, placement, &d.pl)) return JNI_FALSE;
    d.slot = slot;
    d.opacity = opacity;
    d.mode = static_cast<rc::BlendMode>(mode);
    return record(c->drawLayer(d)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeCompositorDrawTransition(
        JNIEnv* env, jclass, jlong handle, jint type, jfloat p, jfloatArray params,
        jint aSlot, jfloatArray aPlacement, jint bSlot, jfloatArray bPlacement, jfloat opacity, jint mode) {
    rc::TimelineCompositor* c = fromHandle(handle);
    if (c == nullptr) { tLastDetail = "null handle"; return JNI_FALSE; }
    rc::TransitionDesc d{};
    d.type = type;
    d.p = p;
    if (params != nullptr) {
        // TransitionRef.packParams: [softness, intensity, radiusFraction, blurLengthFraction,
        // logSpace, lumaFromIncoming, invert, reserved]; a short array keeps the defaults.
        float v[8] = {d.params.softness, d.params.intensity, d.params.radiusFraction, d.params.blurLengthFraction,
                      d.params.logSpace ? 1.0f : 0.0f, d.params.lumaFromIncoming ? 1.0f : 0.0f,
                      d.params.invert ? 1.0f : 0.0f, 0.0f};
        const jsize n = env->GetArrayLength(params);
        env->GetFloatArrayRegion(params, 0, n < 8 ? n : 8, v);
        d.params.softness = v[0];
        d.params.intensity = v[1];
        d.params.radiusFraction = v[2];
        d.params.blurLengthFraction = v[3];
        d.params.logSpace = v[4] != 0.0f;
        d.params.lumaFromIncoming = v[5] != 0.0f;
        d.params.invert = v[6] != 0.0f;
    }
    d.aSlot = aSlot;
    d.bSlot = bSlot;
    if (aSlot >= 0 && !readPlacement(env, aPlacement, &d.aPl)) return JNI_FALSE;
    if (bSlot >= 0 && !readPlacement(env, bPlacement, &d.bPl)) return JNI_FALSE;
    d.opacity = opacity;
    d.mode = static_cast<rc::BlendMode>(mode);
    return record(c->drawTransition(d)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeCompositorDrawBlendPair(
        JNIEnv* env, jclass, jlong handle, jint aSlot, jint bSlot, jfloat w, jfloatArray placement,
        jfloat opacity, jint mode) {
    rc::TimelineCompositor* c = fromHandle(handle);
    if (c == nullptr) { tLastDetail = "null handle"; return JNI_FALSE; }
    rc::Placement pl{};
    if (!readPlacement(env, placement, &pl)) return JNI_FALSE;
    return record(c->drawBlendPair(aSlot, bSlot, w, pl, opacity, static_cast<rc::BlendMode>(mode)))
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeCompositorReadWorking16(
        JNIEnv* env, jclass, jlong handle, jshortArray out) {
    rc::TimelineCompositor* c = fromHandle(handle);
    if (c == nullptr || out == nullptr) { tLastDetail = "null handle/output"; return JNI_FALSE; }
    const jsize n = static_cast<jsize>(c->canvasWidth()) * c->canvasHeight() * 3;
    if (env->GetArrayLength(out) < n) { tLastDetail = "output smaller than the canvas"; return JNI_FALSE; }
    jshort* p = env->GetShortArrayElements(out, nullptr);
    if (p == nullptr) { tLastDetail = "could not pin the output"; return JNI_FALSE; }
    const bool ok = record(c->readWorking16(reinterpret_cast<uint16_t*>(p)));
    env->ReleaseShortArrayElements(out, p, ok ? 0 : JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeCompositorReadArgb(
        JNIEnv* env, jclass, jlong handle, jintArray out, jint w, jint h) {
    rc::TimelineCompositor* c = fromHandle(handle);
    if (c == nullptr || out == nullptr) { tLastDetail = "null handle/output"; return JNI_FALSE; }
    if (w <= 0 || h <= 0 || env->GetArrayLength(out) < static_cast<jlong>(w) * h) {
        tLastDetail = "output does not fit";
        return JNI_FALSE;
    }
    jint* p = env->GetIntArrayElements(out, nullptr);
    if (p == nullptr) { tLastDetail = "could not pin the output"; return JNI_FALSE; }
    const bool ok = record(c->readArgbPreview(reinterpret_cast<uint32_t*>(p), w, h));
    env->ReleaseIntArrayElements(out, p, ok ? 0 : JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeCompositorDestroy(JNIEnv*, jclass, jlong handle) {
    delete fromHandle(handle);
}

JNIEXPORT jstring JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeCompositorLastError(JNIEnv* env, jclass) {
    return tLastDetail.empty() ? nullptr : env->NewStringUTF(tLastDetail.c_str());
}

}  // extern "C"
