#include <jni.h>

#include <algorithm>
#include <cstdint>
#include <vector>

namespace {

struct Span {
    int start;
    int end;
};

static inline std::vector<Span> buildSpans(int outLen, int srcLen, bool reverseOut) {
    std::vector<Span> spans(static_cast<size_t>(outLen));
    for (int o = 0; o < outLen; ++o) {
        const int idx = reverseOut ? (outLen - 1 - o) : o;
        const int s0 = static_cast<int>((static_cast<int64_t>(idx) * srcLen) / outLen);
        int s1 = static_cast<int>((static_cast<int64_t>(idx + 1) * srcLen) / outLen);
        if (s1 <= s0) s1 = s0 + 1;
        if (s1 > srcLen) s1 = srcLen;
        spans[static_cast<size_t>(o)] = {s0, s1};
    }
    return spans;
}

static inline const uint8_t* ptrWithCapCheck(
    JNIEnv* env, jobject buf, jint pos,
    int pw, int ph, int rowStride, int pixelStride, int bps
) {
    if (buf == nullptr || pos < 0 || pw <= 0 || ph <= 0 || rowStride < 0 || pixelStride < bps) {
        return nullptr;
    }
    auto* base = static_cast<const uint8_t*>(env->GetDirectBufferAddress(buf));
    const jlong cap = env->GetDirectBufferCapacity(buf);
    if (base == nullptr || cap <= 0) return nullptr;
    const size_t need = static_cast<size_t>(pos) +
        static_cast<size_t>(ph - 1) * static_cast<size_t>(rowStride) +
        static_cast<size_t>(pw - 1) * static_cast<size_t>(pixelStride) +
        static_cast<size_t>(bps);
    if (need > static_cast<size_t>(cap)) return nullptr;
    return base + pos;
}

static inline uint8_t* mutPtrWithCapCheck(
    JNIEnv* env, jobject buf, jint pos,
    int pw, int ph, int rowStride, int pixelStride, int bps
) {
    return const_cast<uint8_t*>(
        ptrWithCapCheck(env, buf, pos, pw, ph, rowStride, pixelStride, bps)
    );
}

template <bool SrcTenBit, bool DstTenBit>
static inline void writeSample(uint8_t* dstPtr, uint32_t avg) {
    if constexpr (SrcTenBit && DstTenBit) {
        *reinterpret_cast<uint16_t*>(dstPtr) = static_cast<uint16_t>(std::min(avg, 1023u) << 6);
    } else if constexpr (SrcTenBit && !DstTenBit) {
        *dstPtr = static_cast<uint8_t>(std::min((avg + 2u) >> 2, 255u));
    } else if constexpr (!SrcTenBit && DstTenBit) {
        *reinterpret_cast<uint16_t*>(dstPtr) = static_cast<uint16_t>((std::min(avg, 255u) << 2) << 6);
    } else {
        *dstPtr = static_cast<uint8_t>(std::min(avg, 255u));
    }
}

template <bool SrcTenBit, bool DstTenBit>
static void downscalePlane0(
    const uint8_t* src, int srcW, int srcH, int srcRowStride, int srcPixStride,
    uint8_t* dst, int dstW, int dstH, int dstRowStride, int dstPixStride
) {
    constexpr int srcBps = SrcTenBit ? 2 : 1;
    constexpr int dstBps = DstTenBit ? 2 : 1;
    // Fast exact 2:1 box path (e.g. 3840x2160 -> 1920x1080) when sample pointers match bps.
    if (srcW == dstW * 2 && srcH == dstH * 2 && srcPixStride == srcBps && dstPixStride == dstBps) {
        for (int oy = 0; oy < dstH; ++oy) {
            const uint8_t* r0 = src + static_cast<size_t>(oy * 2) * srcRowStride;
            const uint8_t* r1 = r0 + srcRowStride;
            uint8_t* drow = dst + static_cast<size_t>(oy) * dstRowStride;
            if constexpr (SrcTenBit && DstTenBit) {
                const auto* y0 = reinterpret_cast<const uint16_t*>(r0);
                const auto* y1 = reinterpret_cast<const uint16_t*>(r1);
                auto* dy = reinterpret_cast<uint16_t*>(drow);
                for (int ox = 0; ox < dstW; ++ox) {
                    const int sx = ox * 2;
                    const uint32_t s =
                        static_cast<uint32_t>(y0[sx] >> 6) +
                        static_cast<uint32_t>(y0[sx + 1] >> 6) +
                        static_cast<uint32_t>(y1[sx] >> 6) +
                        static_cast<uint32_t>(y1[sx + 1] >> 6);
                    dy[ox] = static_cast<uint16_t>(((s + 2u) >> 2) << 6);
                }
                continue;
            } else if constexpr (!SrcTenBit && !DstTenBit) {
                for (int ox = 0; ox < dstW; ++ox) {
                    const int sx = ox * 2;
                    const uint32_t s =
                        static_cast<uint32_t>(r0[sx]) +
                        static_cast<uint32_t>(r0[sx + 1]) +
                        static_cast<uint32_t>(r1[sx]) +
                        static_cast<uint32_t>(r1[sx + 1]);
                    drow[ox] = static_cast<uint8_t>((s + 2u) >> 2);
                }
                continue;
            }
        }
        if constexpr (SrcTenBit == DstTenBit) return;
    }

    const auto xSpans = buildSpans(dstW, srcW, false);
    const auto ySpans = buildSpans(dstH, srcH, false);
    for (int oy = 0; oy < dstH; ++oy) {
        const Span ys = ySpans[static_cast<size_t>(oy)];
        uint8_t* drow = dst + static_cast<size_t>(oy) * dstRowStride;
        for (int ox = 0; ox < dstW; ++ox) {
            const Span xs = xSpans[static_cast<size_t>(ox)];
            uint32_t sum = 0;
            uint32_t count = 0;
            for (int sy = ys.start; sy < ys.end; ++sy) {
                const uint8_t* srow = src + static_cast<size_t>(sy) * srcRowStride;
                for (int sx = xs.start; sx < xs.end; ++sx) {
                    if constexpr (SrcTenBit) {
                        const auto v = *reinterpret_cast<const uint16_t*>(
                            srow + static_cast<size_t>(sx) * srcPixStride);
                        sum += static_cast<uint32_t>(v >> 6);
                    } else {
                        sum += static_cast<uint32_t>(srow[static_cast<size_t>(sx) * srcPixStride]);
                    }
                    ++count;
                }
            }
            writeSample<SrcTenBit, DstTenBit>(
                drow + static_cast<size_t>(ox) * dstPixStride,
                (sum + (count >> 1)) / count);
        }
    }
}

template <bool SrcTenBit, bool DstTenBit>
static void downscalePlaneOriented(
    const uint8_t* src, int srcW, int srcH, int srcRowStride, int srcPixStride,
    uint8_t* dst, int dstW, int dstH, int dstRowStride, int dstPixStride,
    int orientationDeg
) {
    const int deg = ((orientationDeg % 360) + 360) % 360;
    if (deg == 0) {
        downscalePlane0<SrcTenBit, DstTenBit>(
            src, srcW, srcH, srcRowStride, srcPixStride,
            dst, dstW, dstH, dstRowStride, dstPixStride);
        return;
    }

    if (deg == 180) {
        const auto sxForOx = buildSpans(dstW, srcW, true);
        const auto syForOy = buildSpans(dstH, srcH, true);
        for (int oy = 0; oy < dstH; ++oy) {
            const Span ys = syForOy[static_cast<size_t>(oy)];
            uint8_t* drow = dst + static_cast<size_t>(oy) * dstRowStride;
            for (int ox = 0; ox < dstW; ++ox) {
                const Span xs = sxForOx[static_cast<size_t>(ox)];
                uint32_t sum = 0;
                uint32_t count = 0;
                for (int sy = ys.start; sy < ys.end; ++sy) {
                    const uint8_t* srow = src + static_cast<size_t>(sy) * srcRowStride;
                    for (int sx = xs.start; sx < xs.end; ++sx) {
                        if constexpr (SrcTenBit) {
                            sum += (*reinterpret_cast<const uint16_t*>(
                                srow + static_cast<size_t>(sx) * srcPixStride)) >> 6;
                        } else {
                            sum += srow[static_cast<size_t>(sx) * srcPixStride];
                        }
                        ++count;
                    }
                }
                writeSample<SrcTenBit, DstTenBit>(
                    drow + static_cast<size_t>(ox) * dstPixStride,
                    (sum + (count >> 1)) / count);
            }
        }
        return;
    }

    // 90 CW:  dst(ox, oy) <- src(sx <- oy, sy <- dstW - 1 - ox)
    // 270 CW: dst(ox, oy) <- src(sx <- dstH - 1 - oy, sy <- ox)
    const bool cw90 = (deg == 90);
    const auto sxForOy = buildSpans(dstH, srcW, !cw90);
    const auto syForOx = buildSpans(dstW, srcH, cw90);
    for (int oy = 0; oy < dstH; ++oy) {
        const Span xs = sxForOy[static_cast<size_t>(oy)];
        uint8_t* drow = dst + static_cast<size_t>(oy) * dstRowStride;
        for (int ox = 0; ox < dstW; ++ox) {
            const Span ys = syForOx[static_cast<size_t>(ox)];
            uint32_t sum = 0;
            uint32_t count = 0;
            for (int sy = ys.start; sy < ys.end; ++sy) {
                const uint8_t* srow = src + static_cast<size_t>(sy) * srcRowStride;
                for (int sx = xs.start; sx < xs.end; ++sx) {
                    if constexpr (SrcTenBit) {
                        sum += (*reinterpret_cast<const uint16_t*>(
                            srow + static_cast<size_t>(sx) * srcPixStride)) >> 6;
                    } else {
                        sum += srow[static_cast<size_t>(sx) * srcPixStride];
                    }
                    ++count;
                }
            }
            writeSample<SrcTenBit, DstTenBit>(
                drow + static_cast<size_t>(ox) * dstPixStride,
                (sum + (count >> 1)) / count);
        }
    }
}

template <bool SrcTenBit, bool DstTenBit>
static void downscaleFrame(
    const uint8_t* sY, const uint8_t* sU, const uint8_t* sV,
    int srcW, int srcH, int sYr, int sYp, int sUr, int sUp, int sVr, int sVp,
    uint8_t* dY, uint8_t* dU, uint8_t* dV,
    int dstW, int dstH, int dYr, int dYp, int dUr, int dUp, int dVr, int dVp,
    int orientationDeg
) {
    const int scw = (srcW + 1) / 2;
    const int sch = (srcH + 1) / 2;
    const int dcw = (dstW + 1) / 2;
    const int dch = (dstH + 1) / 2;
    downscalePlaneOriented<SrcTenBit, DstTenBit>(
        sY, srcW, srcH, sYr, sYp, dY, dstW, dstH, dYr, dYp, orientationDeg);
    downscalePlaneOriented<SrcTenBit, DstTenBit>(
        sU, scw, sch, sUr, sUp, dU, dcw, dch, dUr, dUp, orientationDeg);
    downscalePlaneOriented<SrcTenBit, DstTenBit>(
        sV, scw, sch, sVr, sVp, dV, dcw, dch, dVr, dVp, orientationDeg);
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_ritim_ritimcraw_engine_NativeSource_nativeDownscaleYuvDirect(
        JNIEnv* env, jclass,
        jobject srcYBuf, jint srcYPos, jint srcYRowStride, jint srcYPixStride,
        jobject srcUBuf, jint srcUPos, jint srcURowStride, jint srcUPixStride,
        jobject srcVBuf, jint srcVPos, jint srcVRowStride, jint srcVPixStride,
        jint srcW, jint srcH,
        jobject dstYBuf, jint dstYPos, jint dstYRowStride, jint dstYPixStride,
        jobject dstUBuf, jint dstUPos, jint dstURowStride, jint dstUPixStride,
        jobject dstVBuf, jint dstVPos, jint dstVRowStride, jint dstVPixStride,
        jint dstW, jint dstH,
        jint orientationDeg, jboolean srcTenBit, jboolean dstTenBit) {
    if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return JNI_FALSE;
    const int srcBps = srcTenBit ? 2 : 1;
    const int dstBps = dstTenBit ? 2 : 1;
    const int scw = (srcW + 1) / 2;
    const int sch = (srcH + 1) / 2;
    const int dcw = (dstW + 1) / 2;
    const int dch = (dstH + 1) / 2;

    const uint8_t* sY = ptrWithCapCheck(env, srcYBuf, srcYPos, srcW, srcH, srcYRowStride, srcYPixStride, srcBps);
    const uint8_t* sU = ptrWithCapCheck(env, srcUBuf, srcUPos, scw, sch, srcURowStride, srcUPixStride, srcBps);
    const uint8_t* sV = ptrWithCapCheck(env, srcVBuf, srcVPos, scw, sch, srcVRowStride, srcVPixStride, srcBps);
    uint8_t* dY = mutPtrWithCapCheck(env, dstYBuf, dstYPos, dstW, dstH, dstYRowStride, dstYPixStride, dstBps);
    uint8_t* dU = mutPtrWithCapCheck(env, dstUBuf, dstUPos, dcw, dch, dstURowStride, dstUPixStride, dstBps);
    uint8_t* dV = mutPtrWithCapCheck(env, dstVBuf, dstVPos, dcw, dch, dstVRowStride, dstVPixStride, dstBps);
    if (!sY || !sU || !sV || !dY || !dU || !dV) return JNI_FALSE;

    if (srcTenBit && dstTenBit) {
        downscaleFrame<true, true>(
            sY, sU, sV, srcW, srcH, srcYRowStride, srcYPixStride, srcURowStride, srcUPixStride, srcVRowStride, srcVPixStride,
            dY, dU, dV, dstW, dstH, dstYRowStride, dstYPixStride, dstURowStride, dstUPixStride, dstVRowStride, dstVPixStride,
            orientationDeg);
    } else if (srcTenBit && !dstTenBit) {
        downscaleFrame<true, false>(
            sY, sU, sV, srcW, srcH, srcYRowStride, srcYPixStride, srcURowStride, srcUPixStride, srcVRowStride, srcVPixStride,
            dY, dU, dV, dstW, dstH, dstYRowStride, dstYPixStride, dstURowStride, dstUPixStride, dstVRowStride, dstVPixStride,
            orientationDeg);
    } else if (!srcTenBit && dstTenBit) {
        downscaleFrame<false, true>(
            sY, sU, sV, srcW, srcH, srcYRowStride, srcYPixStride, srcURowStride, srcUPixStride, srcVRowStride, srcVPixStride,
            dY, dU, dV, dstW, dstH, dstYRowStride, dstYPixStride, dstURowStride, dstUPixStride, dstVRowStride, dstVPixStride,
            orientationDeg);
    } else {
        downscaleFrame<false, false>(
            sY, sU, sV, srcW, srcH, srcYRowStride, srcYPixStride, srcURowStride, srcUPixStride, srcVRowStride, srcVPixStride,
            dY, dU, dV, dstW, dstH, dstYRowStride, dstYPixStride, dstURowStride, dstUPixStride, dstVRowStride, dstVPixStride,
            orientationDeg);
    }
    return JNI_TRUE;
}

}  // extern "C"
