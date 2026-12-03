// feature-expansion WP 6.4: the GpuParity harness's dcpParity case — the GPU
// develop chain with a DCP camera profile (the PRE pass's DCP_BLOCK: camera ->
// ProPhoto -> HueSatMap -> gain -> LookTable -> ToneCurve -> working) against
// its CPU reference, developCpu with Grade::dcp (rawedit::applyDcpCameraToWorking).
// Kept out of jni_bridge.cpp (the jni_compositor.cpp precedent); the Kotlin
// side is engine/DcpParity.kt.
//
// One fixed synthetic scene, no clip: a 64 x 48 RGGB frame with varied colours
// (every hue sector, a few clipped sites) and a synthetic profile built on the
// frame's own matrices with every table the chain supports — an 8x3x2
// sRGB-encoded HueSatMap whose hue shift varies around the circle (the hue
// seam included), a 6x2 LookTable, a tone curve and an exposure offset. Both
// sides develop the same request (neutral grade, the export OETF, 8-bit) and
// the 8-bit outputs are compared. The verdict is Kotlin's
// (GpuParityRules.runtimeVerdict); this reports raw numbers only. Runs on a
// device only (the Measure block): DEVICE-TEST-PENDING.

#include <jni.h>

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <string>
#include <vector>

#include <rawedit/Dcp.h>
#include <rawedit/Develop.h>
#include <rawedit/Transfer.h>

#include "gles/DcpRegistry.h"
#include "gles/GlesDevelopSession.h"
#include "gles/GradeParcel.h"

namespace {

thread_local std::string tDcpParityDetail;
thread_local std::string tDcpLastError;

constexpr jsize kSourceCount = 16;  // DevelopSession::open's sixteen sources, in order
constexpr uint32_t kW = 64;
constexpr uint32_t kH = 48;

struct Scene {
    std::vector<uint16_t> cfa;
    rawedit::FrameInfo info;
    rawedit::RawMeta meta;
};

Scene scene() {
    Scene s;
    s.info.width = kW;
    s.info.height = kH;
    s.info.bitDepth = 16;
    s.info.cfa = rawedit::CfaPattern::RGGB;
    s.info.activeArea = rawedit::Rect{0, 0, static_cast<int>(kW), static_cast<int>(kH)};
    for (int i = 0; i < 4; ++i) s.meta.black[i] = 64;
    s.meta.white = 1023;
    const float n[3] = {0.336914f, 1.0f, 0.568359f};
    for (int c = 0; c < 3; ++c) {
        s.meta.asShotNeutral[c] = n[c];
        s.meta.wbGains[c] = 1.0f / n[c];
    }
    // A real-camera ForwardMatrix normalised so camera white maps onto D50.
    const double fm[9] = {0.6328125, 0.109375, 0.21875, 0.21875, 0.7578125, 0.0234375,
                          -0.0390625, -0.453125, 1.3203125};
    const double d50[3] = {0.3457 / 0.3585, 1.0, (1.0 - 0.3457 - 0.3585) / 0.3585};
    for (int r = 0; r < 3; ++r) {
        const double sum = fm[r * 3] + fm[r * 3 + 1] + fm[r * 3 + 2];
        for (int c = 0; c < 3; ++c)
            s.meta.forwardMatrix[r * 3 + c] = static_cast<float>(fm[r * 3 + c] * d50[r] / sum);
    }
    std::memset(s.meta.colorMatrix, 0, sizeof(s.meta.colorMatrix));
    std::memset(s.meta.calibration, 0, sizeof(s.meta.calibration));
    for (int i = 0; i < 3; ++i) {
        s.meta.colorMatrix[i * 4] = 1.0f;
        s.meta.calibration[i * 4] = 1.0f;
    }
    // Smooth per-channel ramps in 8x8 patches (every hue sector, the demosaic
    // stays well-behaved), a few clipped sites for stage 3.
    s.cfa.resize(static_cast<size_t>(kW) * kH);
    for (uint32_t y = 0; y < kH; ++y) {
        for (uint32_t x = 0; x < kW; ++x) {
            const int site = (y & 1) == 0 ? ((x & 1) == 0 ? 0 : 1) : ((x & 1) == 0 ? 1 : 2);
            const int patch = static_cast<int>((y / 8) * (kW / 8) + x / 8);
            const float phase = 0.37f * patch + 2.094f * site;
            const float level = 0.15f + 0.6f * (0.5f + 0.5f * std::sin(phase)) * (0.4f + 0.6f * x / kW);
            s.cfa[y * kW + x] = static_cast<uint16_t>(64 + level * (1023 - 64));
        }
    }
    s.cfa[20 * kW + 30] = 1023;
    s.cfa[20 * kW + 31] = 1023;
    s.cfa[21 * kW + 30] = 1023;
    return s;
}

rawedit::DcpProfile profile(const rawedit::RawMeta& meta) {
    rawedit::DcpProfile p;
    p.name = "dcp-parity";
    p.illuminantCount = 1;
    p.illuminant[0].code = 21;  // D65
    std::memcpy(p.colorMatrix[0], meta.colorMatrix, sizeof(float) * 9);
    p.hasForward = true;
    std::memcpy(p.forwardMatrix[0], meta.forwardMatrix, sizeof(float) * 9);
    rawedit::HsvTable& hs = p.hueSat[0];
    hs.hueDiv = 8;
    hs.satDiv = 3;
    hs.valDiv = 2;
    hs.encoding = 1;
    for (int v = 0; v < hs.valDiv; ++v)
        for (int h = 0; h < hs.hueDiv; ++h)
            for (int s = 0; s < hs.satDiv; ++s)
                hs.data.insert(hs.data.end(), {12.0f * std::sin(0.785f * h) + 3.0f * v,
                                               0.85f + 0.06f * s + 0.02f * h, 0.92f + 0.05f * v + 0.01f * s});
    rawedit::HsvTable& lk = p.look;
    lk.hueDiv = 6;
    lk.satDiv = 2;
    lk.valDiv = 1;
    for (int h = 0; h < lk.hueDiv; ++h)
        for (int s = 0; s < lk.satDiv; ++s)
            lk.data.insert(lk.data.end(), {-4.0f + 1.5f * h, 1.0f + 0.05f * s, 1.0f - 0.01f * h});
    p.toneCurve = {0.0f, 0.0f, 0.25f, 0.3f, 0.5f, 0.58f, 0.75f, 0.82f, 1.0f, 1.0f};
    p.baselineExposureOffset = 0.25f;
    return p;
}

uint8_t toByte(float rec709) {  // jni_bridge.cpp's export quantizer
    float v = rec709;
    if (v < 0.0f) v = 0.0f;
    if (v > 1.0f) v = 1.0f;
    return static_cast<uint8_t>(v * 255.0f + 0.5f);
}

jobjectArray packDcpProbe(JNIEnv* env, const rawedit::DcpProfile& p) {
    jclass strClass = env->FindClass("java/lang/String");
    if (strClass == nullptr) return nullptr;
    jobjectArray arr = env->NewObjectArray(8, strClass, nullptr);
    env->DeleteLocalRef(strClass);
    if (arr == nullptr) return nullptr;
    char evBuf[32];
    std::snprintf(evBuf, sizeof(evBuf), "%.6g", p.baselineExposureOffset);
    const std::string fields[8] = {
        p.name,
        p.uniqueCameraModel,
        std::to_string(p.illuminantCount),
        p.look.empty() ? "0" : "1",
        p.toneCurve.empty() ? "0" : "1",
        std::to_string(p.embedPolicy),
        std::to_string(p.unsupported),
        std::string(evBuf),
    };
    for (jsize i = 0; i < 8; ++i) {
        jstring s = env->NewStringUTF(fields[i].c_str());
        if (s == nullptr) return nullptr;
        env->SetObjectArrayElement(arr, i, s);
        env->DeleteLocalRef(s);
    }
    return arr;
}

}  // namespace

extern "C" {

// [ran, maxDiffLsb (8-bit), mismatchCount, samples, sumAbsDiff (8-bit)]; the
// fifth value (WP 13.1) gives the suite its mean error. ran = 0 with the detail
// in nativeGlesDcpParityLastError when a GPU step failed. nullptr = a JNI
// contract failure (wrong source count / OOM), detail set too.
JNIEXPORT jdoubleArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeGlesDcpParity(JNIEnv* env, jclass, jobjectArray sources) {
    tDcpParityDetail.clear();
    if (sources == nullptr || env->GetArrayLength(sources) != kSourceCount) {
        tDcpParityDetail = "dcp parity: 16 shader sources expected";
        return nullptr;
    }
    std::vector<std::string> src(kSourceCount);
    for (jsize i = 0; i < kSourceCount; ++i) {
        auto js = static_cast<jstring>(env->GetObjectArrayElement(sources, i));
        if (js == nullptr) {
            tDcpParityDetail = "dcp parity: null shader source";
            return nullptr;
        }
        const char* chars = env->GetStringUTFChars(js, nullptr);
        if (chars == nullptr) {
            tDcpParityDetail = "dcp parity: out of memory reading the shader sources";
            return nullptr;
        }
        src[static_cast<size_t>(i)] = chars;
        env->ReleaseStringUTFChars(js, chars);
        env->DeleteLocalRef(js);
    }

    const Scene sc = scene();
    rawedit::DcpOptions opt;
    opt.useLook = true;
    opt.useTone = true;
    opt.useExposureOffset = true;
    rawedit::DcpRenderCache cache;
    auto params = cache.get("dcp-parity", profile(sc.meta), sc.meta,
                            rawedit::dcpWhiteForGrade(true, 5600.0f, 0.0f), opt);

    double out[5] = {0.0, 0.0, 0.0, 0.0, 0.0};
    if (!params) {
        tDcpParityDetail = "dcp parity: profile solve failed — " + params.detail;
    } else {
        const gles::DevelopGrade grade;  // neutral; asShot white
        // GPU: the production develop session (PRE carries the DCP_BLOCK).
        std::string detail;
        auto session = gles::DevelopSession::open(src[0], src[1], src[2], src[3], src[4], src[5], src[6],
                                                  src[7], src[8], src[9], src[10], src[11], src[12],
                                                  src[13], src[14], src[15], &detail);
        gles::DevelopFrameResult gpu;
        if (session == nullptr) {
            tDcpParityDetail = "dcp parity: session open — " + detail;
        } else {
            gles::DevelopFrameRequest req;
            req.cfa = &sc.cfa;
            req.info = sc.info;
            req.meta = &sc.meta;
            req.dcp = *params;
            gpu = session->renderFrame(req, grade);
            session->close();
            if (!gpu.ok) tDcpParityDetail = "dcp parity: gpu render — " + gpu.detail;
        }
        // CPU: developCpu with Grade::dcp -> the export's OETF + 8-bit quantizer.
        rawedit::Grade cg;
        gles::applyGradeToRawedit(grade, &cg);
        cg.dcp = params->get();
        const rawedit::ImageF img = rawedit::developCpu(
            sc.cfa.data(), sc.info, sc.meta, cg, nullptr, nullptr,
            gles::rawLevelsFromGrade<rawedit::RawLevelsOverride>(grade));
        const size_t samples = static_cast<size_t>(kW) * kH * 3;
        if (gpu.ok && gpu.rgb888.size() == samples && img.rgb.size() == samples) {
            int maxDiff = 0;
            long long mismatch = 0;
            long long sumAbs = 0;
            for (size_t i = 0; i < samples; ++i) {
                const int cpu = toByte(rawedit::linearToRec709(img.rgb[i]));
                const int d = std::abs(cpu - static_cast<int>(gpu.rgb888[i]));
                if (d != 0) ++mismatch;
                sumAbs += d;
                maxDiff = std::max(maxDiff, d);
            }
            out[0] = 1.0;
            out[1] = maxDiff;
            out[2] = static_cast<double>(mismatch);
            out[3] = static_cast<double>(samples);
            out[4] = static_cast<double>(sumAbs);
        } else if (gpu.ok) {
            tDcpParityDetail = "dcp parity: output size mismatch";
        }
    }
    jdoubleArray result = env->NewDoubleArray(5);
    if (result == nullptr) return nullptr;
    env->SetDoubleArrayRegion(result, 0, 5, out);
    return result;
}

JNIEXPORT jstring JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeGlesDcpParityLastError(JNIEnv* env, jclass) {
    if (tDcpParityDetail.empty()) return nullptr;
    return env->NewStringUTF(tDcpParityDetail.c_str());
}

// feature-expansion WP 6.5: parse a .dcp buffer in memory and return its
// metadata fields [name, uniqueCameraModel, illuminants, hasLook, hasTone,
// embedPolicy, unsupported, baselineExposureOffset], or nullptr on failure
// (detail in nativeDcpLastError).
JNIEXPORT jobjectArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeDcpProbeBytes(JNIEnv* env, jclass, jbyteArray bytes) {
    tDcpLastError.clear();
    if (bytes == nullptr) {
        tDcpLastError = "dcp probe: empty input";
        return nullptr;
    }
    const jsize len = env->GetArrayLength(bytes);
    if (len <= 0) {
        tDcpLastError = "dcp probe: empty file";
        return nullptr;
    }
    std::vector<uint8_t> buf(static_cast<size_t>(len));
    env->GetByteArrayRegion(bytes, 0, len, reinterpret_cast<jbyte*>(buf.data()));
    auto parsed = rawedit::parseDcp(buf.data(), buf.size());
    if (!parsed.isOk()) {
        tDcpLastError = parsed.detail.empty() ? "invalid DCP profile" : parsed.detail;
        return nullptr;
    }
    return packDcpProbe(env, *parsed.value);
}

JNIEXPORT jobjectArray JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeDcpProbe(JNIEnv* env, jclass, jstring path) {
    tDcpLastError.clear();
    if (path == nullptr) {
        tDcpLastError = "dcp probe: null path";
        return nullptr;
    }
    const char* chars = env->GetStringUTFChars(path, nullptr);
    if (chars == nullptr) {
        tDcpLastError = "dcp probe: out of memory reading path";
        return nullptr;
    }
    const std::string p(chars);
    env->ReleaseStringUTFChars(path, chars);
    auto parsed = gles::DcpRegistry::parseFile(p);
    if (!parsed.isOk()) {
        tDcpLastError = parsed.detail.empty() ? "invalid DCP profile" : parsed.detail;
        return nullptr;
    }
    return packDcpProbe(env, *parsed.value);
}

JNIEXPORT jint JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeRegisterDcpProfile(JNIEnv* env, jclass, jstring path) {
    tDcpLastError.clear();
    if (path == nullptr) return 0;
    const char* chars = env->GetStringUTFChars(path, nullptr);
    if (chars == nullptr) {
        tDcpLastError = "dcp register: out of memory reading path";
        return 0;
    }
    const std::string p(chars);
    env->ReleaseStringUTFChars(path, chars);
    std::string err;
    const int h = gles::DcpRegistry::add(p, &err);
    if (h <= 0 && !err.empty()) tDcpLastError = err;
    return static_cast<jint>(h);
}

JNIEXPORT jstring JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeDcpLastError(JNIEnv* env, jclass) {
    if (tDcpLastError.empty()) return nullptr;
    return env->NewStringUTF(tDcpLastError.c_str());
}

}  // extern "C"
