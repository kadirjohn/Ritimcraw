// Software APV encoder (feature-expansion WP 8.3, plan D10): the OpenAPV
// fallback behind the hardware MediaCodec APV encoder, API 36+ only (the
// Kotlin side gates it). It produces APV access units; the Kotlin writer
// muxes them with MediaMuxer (MPEG_4, "video/apv" + csd-0 = the APV decoder
// configuration record built here from the encoder's frame information).
//
// Shape: APV 422-10 profile, one primary frame per access unit, rate control
// ABR at the configured bitrate, 4:2:2 10-bit planar input (the core Yuv422
// layout, 10 bits in the LOW bits, MB-aligned planes owned here). The
// access unit is written WITHOUT the 4-byte raw-bitstream size prefix
// (OAPV_CFG_VAL_AU_BS_FMT_NONE): an MP4 sample starts at the 'aPv1'
// signature, the layout OpenAPV's own decoder takes.
//
// When the build has no OpenAPV (RITIM_HAVE_OPENAPV == 0) every entry point
// compiles to an "unsupported" failure and available() is false.
//
// Threading: like ProResEncoder — the Kotlin adapter converts into slot A
// (slotPlanes) on the caller thread while encodeSlot(slot B) runs on its
// single writer thread; the two never touch the same slot.
#pragma once

#include <cstdint>
#include <memory>
#include <vector>

#include <rawedit/Result.h>
#include <rawedit/Yuv422.h>

namespace ritim {

struct ApvConfig {
    int w = 0, h = 0;
    int rateNum = 30, rateDen = 1;
    int primaries = 1, trc = 1, matrix = 1;  // CICP: 1/1/1 BT.709 SDR, 9/18|16/9 BT.2020 HLG|PQ
    int bitrateKbps = 0;                     // ABR target; 0 = the level/band maximum
    int threads = 0;                         // 0 = OpenAPV auto
    bool hdrStatic = false;                  // PQ: write the MDCV metadata below
    // Mastering display (ProResConfig's layout): [0..5] R, G, B primaries x,y in 0.00002 units,
    // [6..7] white point x,y, [8] max luminance in cd/m2, [9] min luminance in 0.0001 cd/m2.
    uint16_t mdcv[10] = {};
};

class ApvSoftEncoder {
public:
    static constexpr int kSlots = 2;
    static constexpr int kGroupId = 1;

    // True when this build links OpenAPV.
    static bool available();

    static rawedit::Result<std::unique_ptr<ApvSoftEncoder>> open(const ApvConfig& cfg);

    ~ApvSoftEncoder();
    ApvSoftEncoder(const ApvSoftEncoder&) = delete;
    ApvSoftEncoder& operator=(const ApvSoftEncoder&) = delete;

    const ApvConfig& config() const { return cfg_; }
    rawedit::Yuv422Matrix yuvMatrix() const {
        return cfg_.matrix == 9 ? rawedit::Yuv422Matrix::Bt2020Ncl : rawedit::Yuv422Matrix::Bt709;
    }

    // The writable 4:2:2 planes of [slot] (10-bit samples in uint16, strides in elements).
    rawedit::Result<rawedit::Yuv422Planes> slotPlanes(int slot);
    // Encodes the frame in [slot] into one access unit ([accessUnit] until the next call).
    rawedit::Result<void> encodeSlot(int slot);
    const std::vector<uint8_t>& accessUnit() const { return au_; }
    // The APVDecoderConfigurationRecord (ISOBMFF apvC payload, csd-0) of the stream; empty until the
    // first encodeSlot succeeded.
    const std::vector<uint8_t>& configRecord() const { return record_; }

private:
    struct Impl;
    explicit ApvSoftEncoder(const ApvConfig& cfg);
    ApvConfig cfg_;
    std::unique_ptr<Impl> impl_;
    std::vector<uint8_t> au_;
    std::vector<uint8_t> record_;
};

// The APVDecoderConfigurationRecord for one primary-frame configuration (exposed for the record's
// field order; pure, no OpenAPV dependency). [colour] false omits the colour description fields.
struct ApvFrameInfo {
    int profileIdc = 33, levelIdc = 0, bandIdc = 0;
    int width = 0, height = 0;
    int chromaFormatIdc = 2, bitDepth = 10;
    int captureTimeDistance = 0;
    bool colour = false;
    int primaries = 2, transfer = 2, matrix = 2;
    bool fullRange = false;
};
std::vector<uint8_t> apvConfigRecord(const ApvFrameInfo& f);

}  // namespace ritim
