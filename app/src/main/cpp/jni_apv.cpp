// WP 8.3: JNI doors of the APV export (API 36+, the Kotlin side gates it).
//
//  - The P210 packer (hardware path): a frame (RGB888, 16-bit RGB, I420,
//    10-bit 4:2:0 or planar 10-bit 4:2:2) -> core Yuv422 planes (native
//    scratch) -> P210 words written straight into the MediaCodec input
//    Image planes (direct ByteBuffers, the Image's own strides).
//  - The OpenAPV software encoder (apv/ApvSoftEncoder.h): the same frame
//    kinds into a double-buffer slot, encodeSlot -> one access unit, plus
//    the APV decoder configuration record (csd-0).
//
// The Kotlin side is export/ApvMediaWriters.kt through NativeSource (the
// only class with external functions). Boolean doors: false = failure, the
// reason is nativeApvLastError() read on the SAME thread (thread-local).

#include <jni.h>

#include <memory>
#include <string>
#include <vector>

#include <rawedit/Yuv422.h>

#include "apv/ApvSoftEncoder.h"

namespace {

thread_local std::string tLastError;

jboolean fail(const std::string& why) {
    tLastError = why;
    return JNI_FALSE;
}

// Frame kinds of the convert doors (ApvNative.KIND_* in Kotlin).
constexpr int kRgb8 = 0;      // byte[] w*h*3
constexpr int kI420 = 2;      // byte[] packed I420
constexpr int kRgb16 = 1;     // short[] w*h*3
constexpr int kYuv10 = 3;     // short[] planar 4:2:0 10-bit (export Yuv10 layout)
constexpr int kPlanar422 = 4; // short[] planar 4:2:2 10-bit: Y w*h, Cb cw*h, Cr cw*h

rawedit::Yuv422Matrix matrixOf(int cicpMatrix) {
    return cicpMatrix == 9 ? rawedit::Yuv422Matrix::Bt2020Ncl : rawedit::Yuv422Matrix::Bt709;
}

bool convertBytes(JNIEnv* env, int kind, jbyteArray arr, int w, int h, rawedit::Yuv422Matrix m,
                  const rawedit::Yuv422Planes& out, std::string& why) {
    if (arr == nullptr) { why = "no frame"; return false; }
    const long long n = env->GetArrayLength(arr);
    const long long cw = (w + 1) / 2, ch = (h + 1) / 2;
    if (kind == kRgb8 && n != static_cast<long long>(w) * h * 3) { why = "rgb frame size mismatch"; return false; }
    if (kind == kI420 && n < static_cast<long long>(w) * h + 2 * cw * ch) { why = "i420 frame too small"; return false; }
    if (kind != kRgb8 && kind != kI420) { why = "bad byte frame kind"; return false; }
    auto* px = static_cast<uint8_t*>(env->GetPrimitiveArrayCritical(arr, nullptr));
    if (px == nullptr) { why = "frame not accessible"; return false; }
    const bool ok = kind == kRgb8 ? rawedit::rgb8ToYuv422p10(px, w, h, m, rawedit::Yuv422Range::Limited, out)
                                  : rawedit::i420ToYuv422p10(px, w, h, out, false);
    env->ReleasePrimitiveArrayCritical(arr, px, JNI_ABORT);
    if (!ok) why = "frame -> yuv422 refused";
    return ok;
}

bool copyPlanar422(const uint16_t* src, int w, int h, const rawedit::Yuv422Planes& out) {
    const int cw = rawedit::yuv422ChromaWidth(w);
    const uint16_t* cb = src + static_cast<size_t>(w) * h;
    const uint16_t* cr = cb + static_cast<size_t>(cw) * h;
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) out.y[static_cast<size_t>(y) * out.yStride + x] = src[static_cast<size_t>(y) * w + x] & 0x3FF;
        for (int x = 0; x < cw; ++x) {
            out.cb[static_cast<size_t>(y) * out.cbStride + x] = cb[static_cast<size_t>(y) * cw + x] & 0x3FF;
            out.cr[static_cast<size_t>(y) * out.crStride + x] = cr[static_cast<size_t>(y) * cw + x] & 0x3FF;
        }
    }
    return true;
}

bool convertShorts(JNIEnv* env, int kind, jshortArray arr, int w, int h, rawedit::Yuv422Matrix m,
                   const rawedit::Yuv422Planes& out, std::string& why) {
    if (arr == nullptr) { why = "no frame"; return false; }
    const long long n = env->GetArrayLength(arr);
    const long long cw = (w + 1) / 2, ch = (h + 1) / 2;
    if (kind == kRgb16 && n != static_cast<long long>(w) * h * 3) { why = "rgb16 frame size mismatch"; return false; }
    if (kind == kYuv10 && n < static_cast<long long>(w) * h + 2 * cw * ch) { why = "yuv10 frame too small"; return false; }
    if (kind == kPlanar422 && n < static_cast<long long>(w) * h + 2 * cw * h) { why = "4:2:2 frame too small"; return false; }
    if (kind != kRgb16 && kind != kYuv10 && kind != kPlanar422) { why = "bad short frame kind"; return false; }
    auto* px = static_cast<uint16_t*>(env->GetPrimitiveArrayCritical(arr, nullptr));
    if (px == nullptr) { why = "frame not accessible"; return false; }
    bool ok;
    if (kind == kRgb16) ok = rawedit::rgb16ToYuv422p10(px, w, h, m, rawedit::Yuv422Range::Limited, out);
    else if (kind == kYuv10) ok = rawedit::yuv420p10ToYuv422p10(px, w, h, out, false);
    else ok = copyPlanar422(px, w, h, out);
    env->ReleasePrimitiveArrayCritical(arr, px, JNI_ABORT);
    if (!ok) why = "frame -> yuv422 refused";
    return ok;
}

// The hardware path's scratch: one 4:2:2 10-bit frame, tightly packed.
struct P210Packer {
    int w, h, cw;
    rawedit::Yuv422Matrix matrix;
    std::vector<uint16_t> y, cb, cr;
    P210Packer(int w_, int h_, int cicpMatrix)
        : w(w_), h(h_), cw(rawedit::yuv422ChromaWidth(w_)), matrix(matrixOf(cicpMatrix)),
          y(static_cast<size_t>(w_) * h_), cb(static_cast<size_t>(cw) * h_), cr(static_cast<size_t>(cw) * h_) {}
    rawedit::Yuv422Planes planes() { return rawedit::Yuv422Planes{y.data(), cb.data(), cr.data(), w, cw, cw}; }
};

P210Packer* packer(jlong h) { return reinterpret_cast<P210Packer*>(h); }
ritim::ApvSoftEncoder* soft(jlong h) { return reinterpret_cast<ritim::ApvSoftEncoder*>(h); }

// The config wire (ApvSoftNative.configWire): 20 ints.
constexpr int kCfgLen = 20;

jbyteArray toJava(JNIEnv* env, const std::vector<uint8_t>& v) {
    jbyteArray out = env->NewByteArray(static_cast<jsize>(v.size()));
    if (out != nullptr && !v.empty()) {
        env->SetByteArrayRegion(out, 0, static_cast<jsize>(v.size()), reinterpret_cast<const jbyte*>(v.data()));
    }
    return out;
}

}  // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeApvLastError(JNIEnv* env, jclass) {
    return tLastError.empty() ? nullptr : env->NewStringUTF(tLastError.c_str());
}

// ---- P210 packer (hardware MediaCodec input) ----

JNIEXPORT jlong JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeApvPackerCreate(JNIEnv*, jclass, jint w, jint h, jint cicpMatrix) {
    if (w <= 0 || h <= 0) {
        fail("empty APV frame");
        return 0;
    }
    return reinterpret_cast<jlong>(new P210Packer(w, h, cicpMatrix));
}

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeApvPackerConvertBytes(
        JNIEnv* env, jclass, jlong h, jint kind, jbyteArray frame) {
    P210Packer* p = packer(h);
    if (p == nullptr) return fail("no P210 packer");
    std::string why;
    return convertBytes(env, kind, frame, p->w, p->h, p->matrix, p->planes(), why) ? JNI_TRUE : fail(why);
}

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeApvPackerConvertShorts(
        JNIEnv* env, jclass, jlong h, jint kind, jshortArray frame) {
    P210Packer* p = packer(h);
    if (p == nullptr) return fail("no P210 packer");
    std::string why;
    return convertShorts(env, kind, frame, p->w, p->h, p->matrix, p->planes(), why) ? JNI_TRUE : fail(why);
}

// Writes the converted frame as P210 words into the three Image planes (direct buffers, byte strides).
JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeApvPackerWrite(
        JNIEnv* env, jclass, jlong h,
        jobject yBuf, jint yRow, jint yPix, jobject uBuf, jint uRow, jint uPix, jobject vBuf, jint vRow, jint vPix) {
    P210Packer* p = packer(h);
    if (p == nullptr) return fail("no P210 packer");
    auto plane = [&](jobject buf, jint row, jint pix, int pw, int ph, rawedit::P210Plane& out) {
        auto* base = buf == nullptr ? nullptr : static_cast<uint8_t*>(env->GetDirectBufferAddress(buf));
        const jlong cap = buf == nullptr ? -1 : env->GetDirectBufferCapacity(buf);
        if (base == nullptr || cap < 0) return false;
        // The last sample's two bytes must sit inside the buffer.
        const long long need = static_cast<long long>(ph - 1) * row + static_cast<long long>(pw - 1) * pix + 2;
        if (need > cap) return false;
        out = rawedit::P210Plane{base, row, pix};
        return true;
    };
    rawedit::P210Plane yp, up, vp;
    if (!plane(yBuf, yRow, yPix, p->w, p->h, yp)) return fail("P210 luma plane too small or not direct");
    if (!plane(uBuf, uRow, uPix, p->cw, p->h, up)) return fail("P210 Cb plane too small or not direct");
    if (!plane(vBuf, vRow, vPix, p->cw, p->h, vp)) return fail("P210 Cr plane too small or not direct");
    return rawedit::yuv422p10ToP210(p->planes(), p->w, p->h, yp, up, vp) ? JNI_TRUE : fail("P210 packing refused");
}

JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeApvPackerRelease(JNIEnv*, jclass, jlong h) {
    delete packer(h);
}

// ---- OpenAPV software encoder ----

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeApvSoftAvailable(JNIEnv*, jclass) {
    return ritim::ApvSoftEncoder::available() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeApvSoftOpen(JNIEnv* env, jclass, jintArray wire) {
    if (wire == nullptr || env->GetArrayLength(wire) != kCfgLen) {
        fail("bad APV config wire");
        return 0;
    }
    jint c[kCfgLen];
    env->GetIntArrayRegion(wire, 0, kCfgLen, c);
    ritim::ApvConfig cfg;
    cfg.w = c[0];
    cfg.h = c[1];
    cfg.rateNum = c[2];
    cfg.rateDen = c[3];
    cfg.primaries = c[4];
    cfg.trc = c[5];
    cfg.matrix = c[6];
    cfg.bitrateKbps = c[7];
    cfg.threads = c[8];
    cfg.hdrStatic = c[9] != 0;
    for (int i = 0; i < 10; ++i) cfg.mdcv[i] = static_cast<uint16_t>(c[10 + i]);
    auto r = ritim::ApvSoftEncoder::open(cfg);
    if (!r) {
        fail(r.detail);
        return 0;
    }
    return reinterpret_cast<jlong>(r.value->release());
}

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeApvSoftConvertBytes(
        JNIEnv* env, jclass, jlong h, jint slot, jint kind, jbyteArray frame) {
    ritim::ApvSoftEncoder* e = soft(h);
    if (e == nullptr) return fail("no APV encoder");
    auto planes = e->slotPlanes(slot);
    if (!planes) return fail(planes.detail);
    std::string why;
    return convertBytes(env, kind, frame, e->config().w, e->config().h, e->yuvMatrix(), *planes, why) ? JNI_TRUE : fail(why);
}

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeApvSoftConvertShorts(
        JNIEnv* env, jclass, jlong h, jint slot, jint kind, jshortArray frame) {
    ritim::ApvSoftEncoder* e = soft(h);
    if (e == nullptr) return fail("no APV encoder");
    auto planes = e->slotPlanes(slot);
    if (!planes) return fail(planes.detail);
    std::string why;
    return convertShorts(env, kind, frame, e->config().w, e->config().h, e->yuvMatrix(), *planes, why) ? JNI_TRUE : fail(why);
}

// Encodes [slot]; returns the access unit (null = failure, see nativeApvLastError).
JNIEXPORT jbyteArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeApvSoftEncodeSlot(JNIEnv* env, jclass, jlong h, jint slot) {
    ritim::ApvSoftEncoder* e = soft(h);
    if (e == nullptr) {
        fail("no APV encoder");
        return nullptr;
    }
    auto r = e->encodeSlot(slot);
    if (!r) {
        fail(r.detail);
        return nullptr;
    }
    return toJava(env, e->accessUnit());
}

// The APV decoder configuration record (csd-0); null before the first encoded frame.
JNIEXPORT jbyteArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeApvSoftConfigRecord(JNIEnv* env, jclass, jlong h) {
    ritim::ApvSoftEncoder* e = soft(h);
    if (e == nullptr || e->configRecord().empty()) return nullptr;
    return toJava(env, e->configRecord());
}

JNIEXPORT void JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeApvSoftRelease(JNIEnv*, jclass, jlong h) {
    delete soft(h);
}

}  // extern "C"
