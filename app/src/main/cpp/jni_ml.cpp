// feature-expansion WP 11.3 (F7): the JNI door of the ML noise reduction
// (ml/MlDenoiser, WP 11.1). Kept out of jni_bridge.cpp (the jni_compositor.cpp
// precedent); the Kotlin side is engine/MlDenoiseNative.kt through the
// NativeSource externals.
//
// A handle owns one MlDenoiser (one compiled model). Three pixel doors, all
// in place:
//   - Working16: the timeline/still working codes (rawedit/ProjectStage.h) ->
//     linear Rec.709 -> denoise -> codes. The export's POST_CLIP stage and
//     the still sheets use this one.
//   - Rgb888: a display-referred frame (the flat export's POST_CLIP frame,
//     the preview's crop). Bytes are read as sRGB-encoded 0-1 and decoded
//     with the same curve MlTiling encodes with, so the model sees the bytes
//     exactly; the result is re-encoded with that curve and rounded.
//   - Float: scene-linear RGB float in, float out (no conversion).
// A handle is not thread-safe (MlDenoiser's rule); every door locks it.

#include <jni.h>

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include <rawedit/MlTiling.h>
#include <rawedit/ProjectStage.h>

#include "ml/MlDenoiser.h"

namespace {

thread_local std::string tMlLastError;

struct MlHandle {
    std::unique_ptr<rc::MlDenoiser> denoiser;
    std::mutex lock;
};

MlHandle* fromHandle(jlong h) { return reinterpret_cast<MlHandle*>(h); }

bool readFile(const char* path, std::vector<uint8_t>& out) {
    FILE* f = std::fopen(path, "rb");
    if (f == nullptr) return false;
    bool ok = std::fseek(f, 0, SEEK_END) == 0;
    long size = ok ? std::ftell(f) : -1;
    ok = ok && size > 0 && std::fseek(f, 0, SEEK_SET) == 0;
    if (ok) {
        out.resize(static_cast<size_t>(size));
        ok = std::fread(out.data(), 1, out.size(), f) == out.size();
    }
    std::fclose(f);
    return ok;
}

bool run(MlHandle* h, const float* in, int w, int ht, float strength, float* out) {
    auto r = h->denoiser->denoise(in, w, ht, strength, out, nullptr);
    if (!r) {
        tMlLastError = std::string("ml denoise: ") + rawedit::errorName(r.code) + " " + r.detail;
        return false;
    }
    return true;
}

bool sizesOk(int w, int h, jsize len, int perPixel) {
    if (w <= 0 || h <= 0) return false;
    const long long need = static_cast<long long>(w) * h * perPixel;
    return need == len;
}

}  // namespace

extern "C" {

// The model file (model.tflite of an installed package) compiled for the
// backend chain GPU -> CPU (preferGpu) or the CPU only. 0 = failure (detail
// in nativeMlLastError: an unreadable file, no LiteRT runtime, a model the
// runtime refused).
JNIEXPORT jlong JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeMlCreate(JNIEnv* env, jclass, jstring jpath,
                                                            jboolean preferGpu, jint tileW,
                                                            jint tileH, jboolean fp16) {
    tMlLastError.clear();
    if (jpath == nullptr) {
        tMlLastError = "ml create: no model path";
        return 0;
    }
    const char* path = env->GetStringUTFChars(jpath, nullptr);
    std::vector<uint8_t> bytes;
    const bool read = path != nullptr && readFile(path, bytes);
    if (path != nullptr) env->ReleaseStringUTFChars(jpath, path);
    if (!read) {
        tMlLastError = "ml create: the model file could not be read";
        return 0;
    }
    rc::MlModelInfo info;
    info.tileW = tileW;
    info.tileH = tileH;
    info.fp16 = fp16 == JNI_TRUE;
    auto r = rc::MlDenoiser::create(bytes.data(), bytes.size(),
                                    preferGpu == JNI_TRUE ? rc::MlBackend::Gpu : rc::MlBackend::Cpu, info);
    if (!r.value || !*r.value) {
        tMlLastError = std::string("ml create: ") + rawedit::errorName(r.code) + " " + r.detail;
        return 0;
    }
    auto* h = new MlHandle();
    h->denoiser = std::move(*r.value);
    return reinterpret_cast<jlong>(h);
}

JNIEXPORT jstring JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeMlLastError(JNIEnv* env, jclass) {
    return tMlLastError.empty() ? nullptr : env->NewStringUTF(tMlLastError.c_str());
}

// [backend (0 = GPU, 1 = CPU), delegatedOps, totalOps]; -1 = unknown.
JNIEXPORT jintArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeMlInfo(JNIEnv* env, jclass, jlong handle) {
    auto* h = fromHandle(handle);
    if (h == nullptr) return nullptr;
    std::lock_guard<std::mutex> g(h->lock);
    const jint v[3] = {h->denoiser->activeBackend() == rc::MlBackend::Gpu ? 0 : 1,
                       h->denoiser->delegatedOps(), h->denoiser->totalOps()};
    jintArray out = env->NewIntArray(3);
    if (out != nullptr) env->SetIntArrayRegion(out, 0, 3, v);
    return out;
}

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeMlDenoiseWorking16(JNIEnv* env, jclass, jlong handle,
                                                                      jshortArray jcodes, jint w, jint ht,
                                                                      jfloat strength) {
    tMlLastError.clear();
    auto* h = fromHandle(handle);
    if (h == nullptr || jcodes == nullptr || !sizesOk(w, ht, env->GetArrayLength(jcodes), 3)) {
        tMlLastError = "ml denoise: bad working frame";
        return JNI_FALSE;
    }
    const size_t n = static_cast<size_t>(w) * ht * 3;
    std::vector<uint16_t> codes(n);
    env->GetShortArrayRegion(jcodes, 0, static_cast<jsize>(n), reinterpret_cast<jshort*>(codes.data()));
    rawedit::ImageF lin = rawedit::unpackWorkingDi16(codes.data(), w, ht);
    rawedit::ImageF out;
    out.w = lin.w;
    out.h = lin.h;
    out.rgb.resize(lin.rgb.size());
    {
        std::lock_guard<std::mutex> g(h->lock);
        if (!run(h, lin.rgb.data(), w, ht, strength, out.rgb.data())) return JNI_FALSE;
    }
    rawedit::packWorkingDi16(out, codes.data());
    env->SetShortArrayRegion(jcodes, 0, static_cast<jsize>(n), reinterpret_cast<const jshort*>(codes.data()));
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeMlDenoiseRgb888(JNIEnv* env, jclass, jlong handle,
                                                                   jbyteArray jrgb, jint w, jint ht,
                                                                   jfloat strength) {
    tMlLastError.clear();
    auto* h = fromHandle(handle);
    if (h == nullptr || jrgb == nullptr || !sizesOk(w, ht, env->GetArrayLength(jrgb), 3)) {
        tMlLastError = "ml denoise: bad RGB frame";
        return JNI_FALSE;
    }
    const size_t n = static_cast<size_t>(w) * ht * 3;
    std::vector<uint8_t> bytes(n);
    env->GetByteArrayRegion(jrgb, 0, static_cast<jsize>(n), reinterpret_cast<jbyte*>(bytes.data()));
    float decode[256];
    for (int i = 0; i < 256; ++i) decode[i] = rawedit::mlSrgbDecode(i / 255.0f);
    std::vector<float> in(n), out(n);
    for (size_t i = 0; i < n; ++i) in[i] = decode[bytes[i]];
    {
        std::lock_guard<std::mutex> g(h->lock);
        if (!run(h, in.data(), w, ht, strength, out.data())) return JNI_FALSE;
    }
    for (size_t i = 0; i < n; ++i) {
        const float e = rawedit::mlSrgbEncode(std::clamp(out[i], 0.0f, 1.0f));
        bytes[i] = static_cast<uint8_t>(std::lround(std::clamp(e, 0.0f, 1.0f) * 255.0f));
    }
    env->SetByteArrayRegion(jrgb, 0, static_cast<jsize>(n), reinterpret_cast<const jbyte*>(bytes.data()));
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeMlDenoiseFloat(JNIEnv* env, jclass, jlong handle,
                                                                  jfloatArray jin, jint w, jint ht,
                                                                  jfloat strength, jfloatArray jout) {
    tMlLastError.clear();
    auto* h = fromHandle(handle);
    if (h == nullptr || jin == nullptr || jout == nullptr || !sizesOk(w, ht, env->GetArrayLength(jin), 3) ||
        env->GetArrayLength(jout) != env->GetArrayLength(jin)) {
        tMlLastError = "ml denoise: bad float frame";
        return JNI_FALSE;
    }
    const size_t n = static_cast<size_t>(w) * ht * 3;
    std::vector<float> in(n), out(n);
    env->GetFloatArrayRegion(jin, 0, static_cast<jsize>(n), in.data());
    {
        std::lock_guard<std::mutex> g(h->lock);
        if (!run(h, in.data(), w, ht, strength, out.data())) return JNI_FALSE;
    }
    env->SetFloatArrayRegion(jout, 0, static_cast<jsize>(n), out.data());
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeMlRelease(JNIEnv*, jclass, jlong handle) {
    delete fromHandle(handle);
}

}  // extern "C"
