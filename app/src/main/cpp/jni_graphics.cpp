// WP 1.5: JNI entry for rawedit::graphicsOver16 / graphicsOver8 (core
// GraphicsOver.h, plan D4); WP 5.2 adds composeGlyphs / boxBlur3. Kept out of jni_bridge.cpp (the jni_compositor.cpp
// precedent): the symbols resolve by name on NativeSource, the Kotlin side is
// export/NativeGraphicsOverStage.kt.
//
// Contract: the delivery frame is edited in place. Boolean returns: false =
// refused arguments (sizes do not match, unknown transfer), the frame is
// untouched. Pure CPU, any thread.

#include <jni.h>

#include <vector>

#include <rawedit/GraphicsOver.h>

namespace {

bool spriteOk(JNIEnv* env, jbyteArray sprite, jint sw, jint sh) {
    if (sprite == nullptr || sw <= 0 || sh <= 0) return false;
    return static_cast<long long>(env->GetArrayLength(sprite)) >= static_cast<long long>(sw) * sh * 4;
}

}  // namespace

extern "C" {

// [transfer] = DeliveryTransfer code (0 709/2.4, 1 sRGB, 2 PQ, 3 HLG);
// [primaries] 0 = identity (Rec.709 out), 1 = Rec.709 -> Rec.2020.
JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeGraphicsOver16(
        JNIEnv* env, jclass, jshortArray frame, jint w, jint h, jint transfer, jint primaries,
        jfloat pqWhite, jfloat hlgWhite, jbyteArray sprite, jint sw, jint sh,
        jfloat x, jfloat y, jfloat scale, jfloat alpha) {
    if (frame == nullptr || w <= 0 || h <= 0 || transfer < 0 || transfer > 3 || primaries < 0 || primaries > 1) {
        return JNI_FALSE;
    }
    if (static_cast<long long>(env->GetArrayLength(frame)) != static_cast<long long>(w) * h * 3) return JNI_FALSE;
    if (!spriteOk(env, sprite, sw, sh)) return JNI_FALSE;
    rawedit::GraphicsWhite gw;
    gw.pqSignal = pqWhite;
    gw.hlgSignal = hlgWhite;
    const rawedit::SpritePlacement p{x, y, scale, alpha};
    auto* rgb = static_cast<uint16_t*>(env->GetPrimitiveArrayCritical(frame, nullptr));
    if (rgb == nullptr) return JNI_FALSE;
    auto* px = static_cast<uint8_t*>(env->GetPrimitiveArrayCritical(sprite, nullptr));
    if (px == nullptr) {
        env->ReleasePrimitiveArrayCritical(frame, rgb, JNI_ABORT);
        return JNI_FALSE;
    }
    const rawedit::SpriteView s{px, sw, sh, sw * 4};
    rawedit::graphicsOver16(rgb, w, h, static_cast<rawedit::DeliveryTransfer>(transfer),
                            primaries == 1 ? rawedit::kGraphicsRec709To2020 : nullptr, gw, s, p);
    env->ReleasePrimitiveArrayCritical(sprite, px, JNI_ABORT);
    env->ReleasePrimitiveArrayCritical(frame, rgb, 0);
    return JNI_TRUE;
}

// The SDR RGB888 delivery; [transfer] 0 = 709/2.4, 1 = sRGB.
JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeGraphicsOver8(
        JNIEnv* env, jclass, jbyteArray frame, jint w, jint h, jint transfer,
        jbyteArray sprite, jint sw, jint sh, jfloat x, jfloat y, jfloat scale, jfloat alpha) {
    if (frame == nullptr || w <= 0 || h <= 0 || transfer < 0 || transfer > 1) return JNI_FALSE;
    if (static_cast<long long>(env->GetArrayLength(frame)) != static_cast<long long>(w) * h * 3) return JNI_FALSE;
    if (!spriteOk(env, sprite, sw, sh)) return JNI_FALSE;
    const rawedit::SpritePlacement p{x, y, scale, alpha};
    auto* rgb = static_cast<uint8_t*>(env->GetPrimitiveArrayCritical(frame, nullptr));
    if (rgb == nullptr) return JNI_FALSE;
    auto* px = static_cast<uint8_t*>(env->GetPrimitiveArrayCritical(sprite, nullptr));
    if (px == nullptr) {
        env->ReleasePrimitiveArrayCritical(frame, rgb, JNI_ABORT);
        return JNI_FALSE;
    }
    const rawedit::SpriteView s{px, sw, sh, sw * 4};
    rawedit::graphicsOver8(rgb, w, h, s, p, static_cast<rawedit::DeliveryTransfer>(transfer));
    env->ReleasePrimitiveArrayCritical(sprite, px, JNI_ABORT);
    env->ReleasePrimitiveArrayCritical(frame, rgb, 0);
    return JNI_TRUE;
}

// WP 5.2: rawedit::composeGlyphs over [out] (same w x h as the sprite, RGBA8
// premultiplied, tightly packed). [rects] = 4 ints per grapheme; [alpha] /
// [dy] null or one float per grapheme. false = refused sizes, [out] untouched.
JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeComposeGlyphs(
        JNIEnv* env, jclass, jbyteArray sprite, jint sw, jint sh, jintArray rects,
        jfloatArray alpha, jfloatArray dy, jint reveal, jbyteArray out) {
    if (!spriteOk(env, sprite, sw, sh) || rects == nullptr || out == nullptr) return JNI_FALSE;
    if (static_cast<long long>(env->GetArrayLength(out)) != static_cast<long long>(sw) * sh * 4) return JNI_FALSE;
    const jsize n4 = env->GetArrayLength(rects);
    if (n4 % 4 != 0) return JNI_FALSE;
    const jsize n = n4 / 4;
    if (alpha != nullptr && env->GetArrayLength(alpha) < n) return JNI_FALSE;
    if (dy != nullptr && env->GetArrayLength(dy) < n) return JNI_FALSE;
    std::vector<jint> r(static_cast<size_t>(n4));
    if (n4 > 0) env->GetIntArrayRegion(rects, 0, n4, r.data());
    std::vector<jfloat> a, d;
    if (alpha != nullptr) {
        a.resize(static_cast<size_t>(n));
        if (n > 0) env->GetFloatArrayRegion(alpha, 0, n, a.data());
    }
    if (dy != nullptr) {
        d.resize(static_cast<size_t>(n));
        if (n > 0) env->GetFloatArrayRegion(dy, 0, n, d.data());
    }
    auto* src = static_cast<uint8_t*>(env->GetPrimitiveArrayCritical(sprite, nullptr));
    if (src == nullptr) return JNI_FALSE;
    auto* dst = static_cast<uint8_t*>(env->GetPrimitiveArrayCritical(out, nullptr));
    if (dst == nullptr) {
        env->ReleasePrimitiveArrayCritical(sprite, src, JNI_ABORT);
        return JNI_FALSE;
    }
    const rawedit::SpriteView s{src, sw, sh, sw * 4};
    rawedit::composeGlyphs(s, r.data(), n, alpha != nullptr ? a.data() : nullptr,
                           dy != nullptr ? d.data() : nullptr, reveal, dst);
    env->ReleasePrimitiveArrayCritical(out, dst, 0);
    env->ReleasePrimitiveArrayCritical(sprite, src, JNI_ABORT);
    return JNI_TRUE;
}

// WP 5.2: rawedit::boxBlur3 in place on a w x h RGBA8 premultiplied buffer.
JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeBoxBlur3(
        JNIEnv* env, jclass, jbyteArray rgba, jint w, jint h, jfloat radius) {
    if (!spriteOk(env, rgba, w, h)) return JNI_FALSE;
    if (static_cast<long long>(env->GetArrayLength(rgba)) != static_cast<long long>(w) * h * 4) return JNI_FALSE;
    auto* px = static_cast<uint8_t*>(env->GetPrimitiveArrayCritical(rgba, nullptr));
    if (px == nullptr) return JNI_FALSE;
    rawedit::boxBlur3(px, w, h, radius);
    env->ReleasePrimitiveArrayCritical(rgba, px, 0);
    return JNI_TRUE;
}

}  // extern "C"
