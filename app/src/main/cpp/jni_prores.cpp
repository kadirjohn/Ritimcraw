// WP 8.2: JNI doors of the ProRes .mov writer (prores/ProResEncoder.h) and the
// core Yuv422 converter. The Kotlin side is export/ProResMediaWriter.kt through
// NativeSource (the only class with external functions).
//
// Handle = a heap ProResEncoder*. Boolean doors: false = failure, the reason
// is nativeProResLastError() read on the SAME thread (thread-local).
// Threading: convert* writes one slot (caller thread) while encodeSlot /
// writeAudio / finish run on the adapter's single writer thread on the other
// slot (see ProResEncoder.h).

#include <jni.h>

#include <string>
#include <vector>

#include <unistd.h>

#include <rawedit/Yuv422.h>

#include "prores/ProResEncoder.h"

namespace {

thread_local std::string tLastError;

ritim::ProResEncoder* enc(jlong h) { return reinterpret_cast<ritim::ProResEncoder*>(h); }

jboolean fail(const std::string& why) {
    tLastError = why;
    return JNI_FALSE;
}

// The config wire (ProResMediaWriter.configWire): 25 ints.
constexpr int kCfgLen = 25;

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeProResAvailable(JNIEnv*, jclass) {
    return ritim::ProResEncoder::available() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeProResLastError(JNIEnv* env, jclass) {
    return tLastError.empty() ? nullptr : env->NewStringUTF(tLastError.c_str());
}

// [fd] is owned by the native side from here on (closed on every path).
JNIEXPORT jlong JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeProResOpen(JNIEnv* env, jclass, jint fd, jintArray wire) {
    if (wire == nullptr || env->GetArrayLength(wire) != kCfgLen) {
        if (fd >= 0) close(fd);
        fail("bad ProRes config wire");
        return 0;
    }
    jint c[kCfgLen];
    env->GetIntArrayRegion(wire, 0, kCfgLen, c);
    ritim::ProResConfig cfg;
    cfg.w = c[0];
    cfg.h = c[1];
    cfg.rateNum = c[2];
    cfg.rateDen = c[3];
    cfg.profile = c[4];
    cfg.primaries = c[5];
    cfg.trc = c[6];
    cfg.matrix = c[7];
    cfg.hdrStatic = c[8] != 0;
    cfg.maxCll = static_cast<uint32_t>(c[9]);
    cfg.maxFall = static_cast<uint32_t>(c[10]);
    cfg.audioRate = c[11];
    cfg.audioChannels = c[12];
    cfg.audioBits = c[13];
    cfg.threads = c[14];
    for (int i = 0; i < 10; ++i) cfg.mdcv[i] = static_cast<uint16_t>(c[15 + i]);
    auto r = ritim::ProResEncoder::open(fd, cfg);
    if (!r) {
        fail(r.detail);
        return 0;
    }
    return reinterpret_cast<jlong>(r.value->release());
}

// RGB888 (packed, w*h*3) -> the slot's 10-bit planes (4:2:2, or 4:4:4 for the 4444 profiles).
JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeProResConvertRgb8(
        JNIEnv* env, jclass, jlong h, jint slot, jbyteArray rgb, jint w, jint hgt) {
    ritim::ProResEncoder* e = enc(h);
    if (e == nullptr || rgb == nullptr) return fail("no ProRes writer");
    if (w != e->config().w || hgt != e->config().h) return fail("frame size differs from the ProRes stream");
    if (static_cast<long long>(env->GetArrayLength(rgb)) != static_cast<long long>(w) * hgt * 3) {
        return fail("rgb frame size mismatch");
    }
    auto planes = e->slotPlanes(slot);
    if (!planes) return fail(planes.detail);
    auto* px = static_cast<uint8_t*>(env->GetPrimitiveArrayCritical(rgb, nullptr));
    if (px == nullptr) return fail("rgb frame not accessible");
    const bool ok = e->is444()
        ? rawedit::rgb8ToYuv444p10(px, w, hgt, e->yuvMatrix(), rawedit::Yuv422Range::Limited, *planes)
        : rawedit::rgb8ToYuv422p10(px, w, hgt, e->yuvMatrix(), rawedit::Yuv422Range::Limited, *planes);
    env->ReleasePrimitiveArrayCritical(rgb, px, JNI_ABORT);
    return ok ? JNI_TRUE : fail("rgb -> yuv refused");
}

// 16-bit RGB (full-scale codes, w*h*3) -> the slot's 10-bit planes.
JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeProResConvertRgb16(
        JNIEnv* env, jclass, jlong h, jint slot, jshortArray rgb, jint w, jint hgt) {
    ritim::ProResEncoder* e = enc(h);
    if (e == nullptr || rgb == nullptr) return fail("no ProRes writer");
    if (w != e->config().w || hgt != e->config().h) return fail("frame size differs from the ProRes stream");
    if (static_cast<long long>(env->GetArrayLength(rgb)) != static_cast<long long>(w) * hgt * 3) {
        return fail("rgb16 frame size mismatch");
    }
    auto planes = e->slotPlanes(slot);
    if (!planes) return fail(planes.detail);
    auto* px = static_cast<uint16_t*>(env->GetPrimitiveArrayCritical(rgb, nullptr));
    if (px == nullptr) return fail("rgb16 frame not accessible");
    const bool ok = e->is444()
        ? rawedit::rgb16ToYuv444p10(px, w, hgt, e->yuvMatrix(), rawedit::Yuv422Range::Limited, *planes)
        : rawedit::rgb16ToYuv422p10(px, w, hgt, e->yuvMatrix(), rawedit::Yuv422Range::Limited, *planes);
    env->ReleasePrimitiveArrayCritical(rgb, px, JNI_ABORT);
    return ok ? JNI_TRUE : fail("rgb16 -> yuv refused");
}

// Packed I420 (YuvConverter layout) -> the slot (chroma rows repeated, 8 -> 10 bits).
JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeProResConvertI420(
        JNIEnv* env, jclass, jlong h, jint slot, jbyteArray i420, jint w, jint hgt) {
    ritim::ProResEncoder* e = enc(h);
    if (e == nullptr || i420 == nullptr) return fail("no ProRes writer");
    if (w != e->config().w || hgt != e->config().h) return fail("frame size differs from the ProRes stream");
    const long long cw = (w + 1) / 2, ch = (hgt + 1) / 2;
    if (env->GetArrayLength(i420) < static_cast<long long>(w) * hgt + 2 * cw * ch) return fail("i420 frame too small");
    auto planes = e->slotPlanes(slot);
    if (!planes) return fail(planes.detail);
    auto* px = static_cast<uint8_t*>(env->GetPrimitiveArrayCritical(i420, nullptr));
    if (px == nullptr) return fail("i420 frame not accessible");
    const bool ok = rawedit::i420ToYuv422p10(px, w, hgt, *planes, e->is444());
    env->ReleasePrimitiveArrayCritical(i420, px, JNI_ABORT);
    return ok ? JNI_TRUE : fail("i420 -> yuv422 refused");
}

// Planar 4:2:0 10-bit (export Yuv10 layout) -> the slot.
JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeProResConvertYuv10(
        JNIEnv* env, jclass, jlong h, jint slot, jshortArray yuv, jint w, jint hgt) {
    ritim::ProResEncoder* e = enc(h);
    if (e == nullptr || yuv == nullptr) return fail("no ProRes writer");
    if (w != e->config().w || hgt != e->config().h) return fail("frame size differs from the ProRes stream");
    const long long cw = (w + 1) / 2, ch = (hgt + 1) / 2;
    if (env->GetArrayLength(yuv) < static_cast<long long>(w) * hgt + 2 * cw * ch) return fail("yuv10 frame too small");
    auto planes = e->slotPlanes(slot);
    if (!planes) return fail(planes.detail);
    auto* px = static_cast<uint16_t*>(env->GetPrimitiveArrayCritical(yuv, nullptr));
    if (px == nullptr) return fail("yuv10 frame not accessible");
    const bool ok = rawedit::yuv420p10ToYuv422p10(px, w, hgt, *planes, e->is444());
    env->ReleasePrimitiveArrayCritical(yuv, px, JNI_ABORT);
    return ok ? JNI_TRUE : fail("yuv10 -> yuv422 refused");
}

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeProResEncodeSlot(JNIEnv*, jclass, jlong h, jint slot, jlong pts) {
    ritim::ProResEncoder* e = enc(h);
    if (e == nullptr) return fail("no ProRes writer");
    auto r = e->writeSlot(slot, pts);
    return r ? JNI_TRUE : fail(r.detail);
}

// 16-bit interleaved PCM -> the 24-bit (or 16-bit) track.
JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeProResWriteAudio(
        JNIEnv* env, jclass, jlong h, jshortArray pcm, jint frames, jlong ptsSamples) {
    ritim::ProResEncoder* e = enc(h);
    if (e == nullptr || pcm == nullptr) return fail("no ProRes writer");
    const int ch = e->config().audioChannels;
    if (ch <= 0) return fail("this file has no audio track");
    const long long n = static_cast<long long>(frames) * ch;
    if (frames < 0 || env->GetArrayLength(pcm) < n) return fail("pcm block too small");
    std::vector<jshort> s(static_cast<size_t>(n));
    env->GetShortArrayRegion(pcm, 0, static_cast<jsize>(n), s.data());
    std::vector<int32_t> wide(static_cast<size_t>(n));
    for (size_t i = 0; i < wide.size(); ++i) wide[i] = static_cast<int32_t>(s[i]) * 256;  // 16 -> 24 bits
    auto r = e->writeAudio(wide.data(), frames, ptsSamples);
    return r ? JNI_TRUE : fail(r.detail);
}

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeProResFinish(JNIEnv*, jclass, jlong h) {
    ritim::ProResEncoder* e = enc(h);
    if (e == nullptr) return fail("no ProRes writer");
    auto r = e->finish();
    return r ? JNI_TRUE : fail(r.detail);
}

JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeProResRelease(JNIEnv*, jclass, jlong h) {
    delete enc(h);
}

}  // extern "C"
