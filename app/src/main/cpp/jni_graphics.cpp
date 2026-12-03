// WP 1.5: JNI entry for rawedit::graphicsOver16 / graphicsOver8 (core
// GraphicsOver.h, plan D4). Kept out of jni_bridge.cpp (the jni_compositor.cpp
// precedent): the symbols resolve by name on NativeSource, the Kotlin side is
// export/NativeGraphicsOverStage.kt.
//
// Contract: the delivery frame is edited in place. Boolean returns: false =
// refused arguments (sizes do not match, unknown transfer), the frame is
// untouched. Pure CPU, any thread.

#include <jni.h>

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

}  // extern "C"
