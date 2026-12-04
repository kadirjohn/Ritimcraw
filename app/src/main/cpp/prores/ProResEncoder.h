// ProRes .mov writer (feature-expansion WP 8.2, plan D10): prores_ks video +
// PCM audio through the minimal LGPL FFmpeg (third_party/ffmpeg-min) into a
// caller-owned file descriptor via a custom AVIOContext (write + seek on the
// fd; the mov muxer seeks back to finish the moov). Android-only: the core
// library never links FFmpeg. When the build has no FFmpeg
// (RITIM_HAVE_FFMPEG == 0) every entry point compiles to an "unsupported"
// failure and available() is false.
//
// Threading: one thread at a time per call family. The double buffer the
// Kotlin adapter runs converts into slot A (slotPlanes) on the caller thread
// while writeSlot(slot B) encodes on the writer thread; the two never touch
// the same slot. Encoding, audio and finish() are serialized by the caller
// (one writer thread).
#pragma once

#include <cstdint>
#include <memory>

#include <rawedit/Result.h>
#include <rawedit/Yuv422.h>

namespace ritim {

struct ProResConfig {
    int w = 0, h = 0;
    int rateNum = 30, rateDen = 1;
    int profile = 3;  // 0 Proxy, 1 LT, 2 Standard, 3 HQ, 4 4444, 5 4444 XQ (AV_PROFILE_PRORES_*)
    int primaries = 1, trc = 1, matrix = 1;  // CICP (ISO/IEC 23091-2): 1/1/1 BT.709, 9/18|16/9 BT.2020 HLG|PQ
    bool hdrStatic = false;
    // Mastering display (SMPTE ST 2086): [0..5] R, G, B primaries x,y in 0.00002 units,
    // [6..7] white point x,y in 0.00002 units, [8] max luminance in cd/m2, [9] min luminance in 0.0001 cd/m2.
    uint16_t mdcv[10] = {};
    uint32_t maxCll = 0, maxFall = 0;  // 0/0 = no clli box
    int audioRate = 0, audioChannels = 0, audioBits = 24;  // rate/channels 0 = video only; bits 16 | 24
    int threads = 0;  // 0 = FFmpeg auto
};

class ProResEncoder {
public:
    static constexpr int kSlots = 2;

    // True when this build carries FFmpeg with the prores_ks encoder and the mov muxer.
    static bool available();

    // Takes ownership of [fd] (closed by the destructor); the fd must be seekable.
    static rawedit::Result<std::unique_ptr<ProResEncoder>> open(int fd, const ProResConfig& cfg);

    ~ProResEncoder();
    ProResEncoder(const ProResEncoder&) = delete;
    ProResEncoder& operator=(const ProResEncoder&) = delete;

    const ProResConfig& config() const { return cfg_; }
    bool is444() const { return cfg_.profile >= 4; }
    rawedit::Yuv422Matrix yuvMatrix() const {
        return cfg_.matrix == 9 ? rawedit::Yuv422Matrix::Bt2020Ncl : rawedit::Yuv422Matrix::Bt709;
    }

    // The writable planes of [slot] (10-bit samples in uint16, strides in elements).
    // Ok = planes; a failure leaves the slot untouched.
    rawedit::Result<rawedit::Yuv422Planes> slotPlanes(int slot);
    // Encodes the frame in [slot] at [ptsFrames] (frame periods of rateDen/rateNum).
    rawedit::Result<void> writeSlot(int slot, int64_t ptsFrames);
    // The plan's copy-in door: copies tightly packed planes (cw = w/2 rounded up, or w for 4444) and encodes.
    rawedit::Result<void> writeVideo(const uint16_t* y, const uint16_t* cb, const uint16_t* cr, int64_t ptsFrames);
    // [interleaved] = [frames] x channels samples, 24-bit values (-2^23 .. 2^23-1) sign-extended in int32.
    rawedit::Result<void> writeAudio(const int32_t* interleaved, int frames, int64_t ptsSamples);
    // Flushes both encoders and writes the trailer. The file is complete only after an ok finish().
    rawedit::Result<void> finish();

private:
    struct Impl;
    explicit ProResEncoder(const ProResConfig& cfg);
    ProResConfig cfg_;
    std::unique_ptr<Impl> impl_;
};

}  // namespace ritim
