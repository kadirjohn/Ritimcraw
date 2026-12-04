// Software APV encoder (WP 8.3). See ApvSoftEncoder.h.

#include "ApvSoftEncoder.h"

#include <cstdlib>
#include <cstring>
#include <string>

#if RITIM_HAVE_OPENAPV
#include <oapv/oapv.h>
#endif

namespace ritim {

using rawedit::ErrorCode;
using rawedit::Result;
using rawedit::Yuv422Planes;

// ISOBMFF binding (OpenAPV readme/apv_isobmff.md): configurationVersion 1, one entry
// (primary frame), one frame-info variation.
std::vector<uint8_t> apvConfigRecord(const ApvFrameInfo& f) {
    std::vector<uint8_t> r;
    auto u8 = [&](int v) { r.push_back(static_cast<uint8_t>(v & 0xFF)); };
    auto u32 = [&](uint32_t v) {
        u8(static_cast<int>(v >> 24));
        u8(static_cast<int>(v >> 16));
        u8(static_cast<int>(v >> 8));
        u8(static_cast<int>(v));
    };
    u8(1);  // configurationVersion
    u8(1);  // number_of_configuration_entry
    u8(1);  // pbu_type: primary frame
    u8(1);  // number_of_frame_info
    // reserved_zero_6bits, color_description_present_flag, capture_time_distance_ignored (0)
    u8(f.colour ? 0x02 : 0x00);
    u8(f.profileIdc);
    u8(f.levelIdc);
    u8(f.bandIdc);
    u32(static_cast<uint32_t>(f.width));
    u32(static_cast<uint32_t>(f.height));
    u8(((f.chromaFormatIdc & 0x0F) << 4) | ((f.bitDepth - 8) & 0x0F));
    u8(f.captureTimeDistance);
    if (f.colour) {
        u8(f.primaries);
        u8(f.transfer);
        u8(f.matrix);
        u8(f.fullRange ? 0x80 : 0x00);  // full_range_flag, reserved_zero_7bits
    }
    return r;
}

#if RITIM_HAVE_OPENAPV

namespace {

std::string oapvErr(const char* what, int err) { return std::string(what) + " (OpenAPV error " + std::to_string(err) + ")"; }

int alignUp(int v, int a) { return (v + a - 1) / a * a; }

}  // namespace

struct ApvSoftEncoder::Impl {
    oapve_t enc = nullptr;
    oapvm_t meta = nullptr;
    oapv_imgb_t imgb[kSlots] = {};
    std::vector<uint8_t> bs;

    ~Impl() {
        if (enc != nullptr) oapve_delete(enc);
        if (meta != nullptr) oapvm_delete(meta);
        for (auto& im : imgb) {
            for (int c = 0; c < OAPV_MAX_CC; ++c) std::free(im.baddr[c]);
        }
    }
};

bool ApvSoftEncoder::available() { return true; }

ApvSoftEncoder::ApvSoftEncoder(const ApvConfig& cfg) : cfg_(cfg), impl_(std::make_unique<Impl>()) {}
ApvSoftEncoder::~ApvSoftEncoder() = default;

Result<std::unique_ptr<ApvSoftEncoder>> ApvSoftEncoder::open(const ApvConfig& cfg) {
    using R = Result<std::unique_ptr<ApvSoftEncoder>>;
    if (cfg.w <= 0 || cfg.h <= 0 || (cfg.w & 1) != 0) return R::fail(ErrorCode::Unsupported, "APV needs an even, non-empty frame");
    if (cfg.rateNum <= 0 || cfg.rateDen <= 0) return R::fail(ErrorCode::Unsupported, "bad APV frame rate");
    std::unique_ptr<ApvSoftEncoder> e(new ApvSoftEncoder(cfg));
    Impl& im = *e->impl_;

    // Two MB-aligned planar 4:2:2 10-bit image buffers (the encoder pads the alignment area itself).
    const int aw = alignUp(cfg.w, OAPV_MB_W), ah = alignUp(cfg.h, OAPV_MB_H);
    for (auto& b : im.imgb) {
        b.cs = OAPV_CS_YCBCR422_10LE;
        b.np = 3;
        for (int c = 0; c < 3; ++c) {
            b.w[c] = c == 0 ? cfg.w : cfg.w / 2;
            b.h[c] = cfg.h;
            b.aw[c] = c == 0 ? aw : aw / 2;
            b.ah[c] = ah;
            b.s[c] = b.aw[c] * 2;
            b.e[c] = ah;
            b.bsize[c] = b.s[c] * b.e[c];
            b.baddr[c] = std::calloc(static_cast<size_t>(b.bsize[c]), 1);
            if (b.baddr[c] == nullptr) return R::fail(ErrorCode::IoError, "APV frame buffer allocation failed");
            b.a[c] = b.baddr[c];
        }
    }

    oapve_cdesc_t cd;
    std::memset(&cd, 0, sizeof(cd));
    cd.max_num_frms = 1;
    cd.threads = cfg.threads > 0 ? cfg.threads : OAPV_CDESC_THREADS_AUTO;
    // Raw 4:2:2 10-bit is 4 bytes per pixel; a coded AU never needs more than that plus headers.
    const long long bsBytes = static_cast<long long>(aw) * ah * 4 + (1 << 20);
    if (bsBytes > (1LL << 30)) return R::fail(ErrorCode::Unsupported, "APV frame too large");
    cd.max_bs_buf_size = static_cast<int>(bsBytes);
    oapve_param_t& p = cd.param[0];
    int r = oapve_param_default(&p);
    if (OAPV_FAILED(r)) return R::fail(ErrorCode::Unsupported, oapvErr("APV parameters", r));
    p.profile_idc = OAPV_PROFILE_422_10;
    p.w = cfg.w;
    p.h = cfg.h;
    p.fps_num = cfg.rateNum;
    p.fps_den = cfg.rateDen;
    p.rc_type = OAPV_RC_ABR;
    p.qp = OAPVE_PARAM_QP_AUTO;
    p.bitrate = cfg.bitrateKbps;
    p.preset = OAPV_PRESET_FAST;
    p.color_description_present_flag = 1;
    p.color_primaries = static_cast<unsigned char>(cfg.primaries);
    p.transfer_characteristics = static_cast<unsigned char>(cfg.trc);
    p.matrix_coefficients = static_cast<unsigned char>(cfg.matrix);
    p.full_range_flag = 0;
    im.enc = oapve_create(&cd, &r);
    if (im.enc == nullptr || OAPV_FAILED(r)) return R::fail(ErrorCode::Unsupported, oapvErr("APV encoder create", r));
    int fmt = OAPV_CFG_VAL_AU_BS_FMT_NONE;
    int sz = sizeof(int);
    r = oapve_config(im.enc, OAPV_CFG_SET_AU_BS_FMT, &fmt, &sz);
    if (OAPV_FAILED(r)) return R::fail(ErrorCode::Unsupported, oapvErr("APV access-unit format", r));
    im.bs.resize(static_cast<size_t>(cd.max_bs_buf_size));

    if (cfg.hdrStatic) {
        oapvm_cdesc_t mcd;
        std::memset(&mcd, 0, sizeof(mcd));
        im.meta = oapvm_create(&mcd, &r);
        if (im.meta == nullptr) return R::fail(ErrorCode::Unsupported, oapvErr("APV metadata create", r));
        // OpenAPV MDCV order: [0] R, [1] G, [2] B; luminance in 0.0001 cd/m2.
        oapvm_payload_mdcv_t md;
        std::memset(&md, 0, sizeof(md));
        for (int c = 0; c < 3; ++c) {
            md.primary_chromaticity_x[c] = cfg.mdcv[c * 2];
            md.primary_chromaticity_y[c] = cfg.mdcv[c * 2 + 1];
        }
        md.white_point_chromaticity_x = cfg.mdcv[6];
        md.white_point_chromaticity_y = cfg.mdcv[7];
        md.max_mastering_luminance = static_cast<unsigned long>(cfg.mdcv[8]) * 10000UL;
        md.min_mastering_luminance = cfg.mdcv[9];
        unsigned char payload[64];
        int size = 0;
        r = oapvm_write_mdcv(&md, payload, &size);
        if (OAPV_SUCCEEDED(r)) r = oapvm_set(im.meta, kGroupId, OAPV_METADATA_MDCV, payload, size);
        if (OAPV_FAILED(r)) return R::fail(ErrorCode::Unsupported, oapvErr("APV mastering display metadata", r));
    }
    return R::ok(std::move(e));
}

Result<Yuv422Planes> ApvSoftEncoder::slotPlanes(int slot) {
    using R = Result<Yuv422Planes>;
    if (slot < 0 || slot >= kSlots) return R::fail(ErrorCode::Unsupported, "bad frame slot");
    const oapv_imgb_t& b = impl_->imgb[slot];
    Yuv422Planes p;
    p.y = static_cast<uint16_t*>(b.a[0]);
    p.cb = static_cast<uint16_t*>(b.a[1]);
    p.cr = static_cast<uint16_t*>(b.a[2]);
    p.yStride = b.s[0] / 2;
    p.cbStride = b.s[1] / 2;
    p.crStride = b.s[2] / 2;
    return R::ok(p);
}

Result<void> ApvSoftEncoder::encodeSlot(int slot) {
    using R = Result<void>;
    if (slot < 0 || slot >= kSlots) return R::fail(ErrorCode::Unsupported, "bad frame slot");
    Impl& im = *impl_;
    oapv_frms_t ifrms;
    std::memset(&ifrms, 0, sizeof(ifrms));
    ifrms.num_frms = 1;
    ifrms.frm[0].imgb = &im.imgb[slot];
    ifrms.frm[0].pbu_type = OAPV_PBU_TYPE_PRIMARY_FRAME;
    ifrms.frm[0].group_id = kGroupId;
    oapv_bitb_t bitb;
    std::memset(&bitb, 0, sizeof(bitb));
    bitb.addr = im.bs.data();
    bitb.bsize = static_cast<int>(im.bs.size());
    oapve_stat_t stat;
    std::memset(&stat, 0, sizeof(stat));
    const int r = oapve_encode(im.enc, &ifrms, im.meta, &bitb, &stat, nullptr);
    if (OAPV_FAILED(r)) return R::fail(ErrorCode::IoError, oapvErr("APV encode", r));
    if (stat.write <= 0) return R::fail(ErrorCode::IoError, "APV encoder wrote no access unit");
    au_.assign(im.bs.begin(), im.bs.begin() + stat.write);
    if (record_.empty() && stat.aui.num_frms > 0) {
        const oapv_frm_info_t& fi = stat.aui.frm_info[0];
        ApvFrameInfo f;
        f.profileIdc = fi.profile_idc;
        f.levelIdc = fi.level_idc;
        f.bandIdc = fi.band_idc;
        f.width = fi.w;
        f.height = fi.h;
        f.chromaFormatIdc = fi.chroma_format_idc;
        f.bitDepth = fi.bit_depth;
        f.captureTimeDistance = fi.capture_time_distance;
        f.colour = fi.color_description_present_flag != 0;
        f.primaries = fi.color_primaries;
        f.transfer = fi.transfer_characteristics;
        f.matrix = fi.matrix_coefficients;
        f.fullRange = fi.full_range_flag != 0;
        record_ = apvConfigRecord(f);
    }
    return R::ok();
}

#else  // !RITIM_HAVE_OPENAPV

namespace {
constexpr const char* kNoOpenApv = "this build has no OpenAPV (software APV export off)";
}

struct ApvSoftEncoder::Impl {};

bool ApvSoftEncoder::available() { return false; }
ApvSoftEncoder::ApvSoftEncoder(const ApvConfig& cfg) : cfg_(cfg) {}
ApvSoftEncoder::~ApvSoftEncoder() = default;
Result<std::unique_ptr<ApvSoftEncoder>> ApvSoftEncoder::open(const ApvConfig&) {
    return Result<std::unique_ptr<ApvSoftEncoder>>::fail(ErrorCode::Unsupported, kNoOpenApv);
}
Result<Yuv422Planes> ApvSoftEncoder::slotPlanes(int) { return Result<Yuv422Planes>::fail(ErrorCode::Unsupported, kNoOpenApv); }
Result<void> ApvSoftEncoder::encodeSlot(int) { return Result<void>::fail(ErrorCode::Unsupported, kNoOpenApv); }

#endif

}  // namespace ritim
