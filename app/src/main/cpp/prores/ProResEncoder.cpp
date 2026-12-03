// ProRes .mov writer (WP 8.2). See ProResEncoder.h.

#include "ProResEncoder.h"

#include <algorithm>
#include <cerrno>
#include <cstring>
#include <string>

#include <sys/stat.h>
#include <unistd.h>

#if RITIM_HAVE_FFMPEG
extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/channel_layout.h>
#include <libavutil/error.h>
#include <libavutil/frame.h>
#include <libavutil/mastering_display_metadata.h>
#include <libavutil/mem.h>
#include <libavutil/opt.h>
}
#endif

namespace ritim {

using rawedit::ErrorCode;
using rawedit::Result;
using rawedit::Yuv422Planes;

#if RITIM_HAVE_FFMPEG

namespace {

std::string averr(const char* what, int err) {
    char buf[AV_ERROR_MAX_STRING_SIZE] = {};
    av_strerror(err, buf, sizeof(buf));
    return std::string(what) + ": " + buf;
}

constexpr int kIoBufferBytes = 1 << 20;

int fdWrite(void* opaque, const uint8_t* buf, int size) {
    const int fd = *static_cast<int*>(opaque);
    int done = 0;
    while (done < size) {
        const ssize_t n = ::write(fd, buf + done, static_cast<size_t>(size - done));
        if (n < 0) {
            if (errno == EINTR) continue;
            return AVERROR(errno);
        }
        done += static_cast<int>(n);
    }
    return size;
}

int64_t fdSeek(void* opaque, int64_t offset, int whence) {
    const int fd = *static_cast<int*>(opaque);
    if (whence & AVSEEK_SIZE) {
        struct stat st {};
        if (fstat(fd, &st) != 0) return AVERROR(errno);
        return static_cast<int64_t>(st.st_size);
    }
    const off_t r = ::lseek(fd, static_cast<off_t>(offset), whence & ~AVSEEK_FORCE);
    return r < 0 ? AVERROR(errno) : static_cast<int64_t>(r);
}

}  // namespace

struct ProResEncoder::Impl {
    int fd = -1;
    AVFormatContext* fmt = nullptr;
    AVIOContext* io = nullptr;
    AVCodecContext* video = nullptr;
    AVCodecContext* audio = nullptr;
    AVStream* vst = nullptr;
    AVStream* ast = nullptr;
    AVFrame* slots[kSlots] = {};
    AVPacket* pkt = nullptr;
    bool headerWritten = false;
    bool finished = false;
    int64_t lastVideoPts = -1;
    int64_t nextAudioPts = 0;

    ~Impl() {
        for (AVFrame*& f : slots) av_frame_free(&f);
        av_packet_free(&pkt);
        avcodec_free_context(&video);
        avcodec_free_context(&audio);
        if (fmt != nullptr) {
            fmt->pb = nullptr;
            avformat_free_context(fmt);
            fmt = nullptr;
        }
        if (io != nullptr) {
            av_freep(&io->buffer);
            avio_context_free(&io);
        }
        if (fd >= 0) ::close(fd);
    }

    // Moves every packet the encoder has ready into the muxer.
    Result<void> drain(AVCodecContext* ctx, AVStream* st) {
        for (;;) {
            const int r = avcodec_receive_packet(ctx, pkt);
            if (r == AVERROR(EAGAIN) || r == AVERROR_EOF) return Result<void>::ok();
            if (r < 0) return Result<void>::fail(ErrorCode::IoError, averr("encode", r));
            av_packet_rescale_ts(pkt, ctx->time_base, st->time_base);
            pkt->stream_index = st->index;
            const int w = av_interleaved_write_frame(fmt, pkt);  // takes the packet's reference
            if (w < 0) return Result<void>::fail(ErrorCode::IoError, averr("mux", w));
        }
    }
};

bool ProResEncoder::available() {
    return avcodec_find_encoder_by_name("prores_ks") != nullptr && av_guess_format("mov", nullptr, nullptr) != nullptr;
}

ProResEncoder::ProResEncoder(const ProResConfig& cfg) : cfg_(cfg), impl_(std::make_unique<Impl>()) {}

ProResEncoder::~ProResEncoder() = default;

Result<std::unique_ptr<ProResEncoder>> ProResEncoder::open(int fd, const ProResConfig& cfg) {
    using R = Result<std::unique_ptr<ProResEncoder>>;
    std::unique_ptr<ProResEncoder> enc(new ProResEncoder(cfg));
    Impl& m = *enc->impl_;
    m.fd = fd;  // owned from here: the destructor closes it on every path
    if (fd < 0) return R::fail(ErrorCode::IoError, "no output file descriptor");
    if (cfg.w <= 0 || cfg.h <= 0 || (cfg.w & 1) != 0 || cfg.rateNum <= 0 || cfg.rateDen <= 0 ||
        cfg.profile < 0 || cfg.profile > 5) {
        return R::fail(ErrorCode::Unsupported, "bad ProRes configuration (size must be even, rate positive)");
    }
    const bool wantAudio = cfg.audioRate > 0 && cfg.audioChannels > 0;
    if (wantAudio && cfg.audioBits != 16 && cfg.audioBits != 24) {
        return R::fail(ErrorCode::Unsupported, "audio bits must be 16 or 24");
    }

    const AVCodec* vcodec = avcodec_find_encoder_by_name("prores_ks");
    if (vcodec == nullptr) return R::fail(ErrorCode::Unsupported, "this build has no prores_ks encoder");
    int r = avformat_alloc_output_context2(&m.fmt, nullptr, "mov", nullptr);
    if (r < 0 || m.fmt == nullptr) return R::fail(ErrorCode::Unsupported, averr("mov muxer", r));

    auto* ioBuf = static_cast<unsigned char*>(av_malloc(kIoBufferBytes));
    if (ioBuf == nullptr) return R::fail(ErrorCode::IoError, "out of memory (io buffer)");
    m.io = avio_alloc_context(ioBuf, kIoBufferBytes, 1, &m.fd, nullptr, fdWrite, fdSeek);
    if (m.io == nullptr) {
        av_free(ioBuf);
        return R::fail(ErrorCode::IoError, "out of memory (io context)");
    }
    m.io->seekable = AVIO_SEEKABLE_NORMAL;
    m.fmt->pb = m.io;
    m.fmt->flags |= AVFMT_FLAG_CUSTOM_IO;

    // ---- video: prores_ks ----
    m.video = avcodec_alloc_context3(vcodec);
    if (m.video == nullptr) return R::fail(ErrorCode::IoError, "out of memory (video context)");
    AVCodecContext* v = m.video;
    v->width = cfg.w;
    v->height = cfg.h;
    v->pix_fmt = cfg.profile >= 4 ? AV_PIX_FMT_YUV444P10 : AV_PIX_FMT_YUV422P10;
    v->time_base = AVRational{cfg.rateDen, cfg.rateNum};
    v->framerate = AVRational{cfg.rateNum, cfg.rateDen};
    v->sample_aspect_ratio = AVRational{1, 1};
    v->color_primaries = static_cast<AVColorPrimaries>(cfg.primaries);
    v->color_trc = static_cast<AVColorTransferCharacteristic>(cfg.trc);
    v->colorspace = static_cast<AVColorSpace>(cfg.matrix);
    v->color_range = AVCOL_RANGE_MPEG;
    v->chroma_sample_location = AVCHROMA_LOC_LEFT;
    v->profile = cfg.profile;
    v->thread_count = cfg.threads;
    if (m.fmt->oformat->flags & AVFMT_GLOBALHEADER) v->flags |= AV_CODEC_FLAG_GLOBAL_HEADER;
    // prores_ks private options: the profile (also carried by AVCodecContext.profile) and the Apple vendor
    // tag; bits_per_mb stays the encoder's per-profile default.
    av_opt_set_int(v->priv_data, "profile", cfg.profile, 0);
    av_opt_set(v->priv_data, "vendor", "apl0", 0);
    r = avcodec_open2(v, vcodec, nullptr);
    if (r < 0) return R::fail(ErrorCode::Unsupported, averr("open prores_ks", r));
    m.vst = avformat_new_stream(m.fmt, nullptr);
    if (m.vst == nullptr) return R::fail(ErrorCode::IoError, "out of memory (video stream)");
    r = avcodec_parameters_from_context(m.vst->codecpar, v);
    if (r < 0) return R::fail(ErrorCode::IoError, averr("video parameters", r));
    m.vst->time_base = v->time_base;
    m.vst->avg_frame_rate = v->framerate;
    m.vst->r_frame_rate = v->framerate;

    // HDR static metadata as coded side data: the mov muxer writes mdcv / clli from it.
    if (cfg.hdrStatic) {
        size_t size = 0;
        AVMasteringDisplayMetadata* md = av_mastering_display_metadata_alloc_size(&size);
        if (md == nullptr) return R::fail(ErrorCode::IoError, "out of memory (mastering display)");
        for (int i = 0; i < 3; ++i) {
            md->display_primaries[i][0] = AVRational{cfg.mdcv[i * 2], 50000};
            md->display_primaries[i][1] = AVRational{cfg.mdcv[i * 2 + 1], 50000};
        }
        md->white_point[0] = AVRational{cfg.mdcv[6], 50000};
        md->white_point[1] = AVRational{cfg.mdcv[7], 50000};
        md->max_luminance = AVRational{cfg.mdcv[8], 1};
        md->min_luminance = AVRational{cfg.mdcv[9], 10000};
        md->has_primaries = 1;
        md->has_luminance = 1;
        if (av_packet_side_data_add(&m.vst->codecpar->coded_side_data, &m.vst->codecpar->nb_coded_side_data,
                                    AV_PKT_DATA_MASTERING_DISPLAY_METADATA, md, size, 0) == nullptr) {
            av_free(md);
            return R::fail(ErrorCode::IoError, "mastering display side data refused");
        }
        if (cfg.maxCll != 0 || cfg.maxFall != 0) {
            size_t lsize = 0;
            AVContentLightMetadata* cl = av_content_light_metadata_alloc(&lsize);
            if (cl == nullptr) return R::fail(ErrorCode::IoError, "out of memory (content light)");
            cl->MaxCLL = cfg.maxCll;
            cl->MaxFALL = cfg.maxFall;
            if (av_packet_side_data_add(&m.vst->codecpar->coded_side_data, &m.vst->codecpar->nb_coded_side_data,
                                        AV_PKT_DATA_CONTENT_LIGHT_LEVEL, cl, lsize, 0) == nullptr) {
                av_free(cl);
                return R::fail(ErrorCode::IoError, "content light side data refused");
            }
        }
    }

    // ---- audio: pcm_s24le (default) or pcm_s16le ----
    if (wantAudio) {
        const AVCodec* acodec = avcodec_find_encoder_by_name(cfg.audioBits == 24 ? "pcm_s24le" : "pcm_s16le");
        if (acodec == nullptr) return R::fail(ErrorCode::Unsupported, "this build has no PCM encoder");
        m.audio = avcodec_alloc_context3(acodec);
        if (m.audio == nullptr) return R::fail(ErrorCode::IoError, "out of memory (audio context)");
        AVCodecContext* a = m.audio;
        a->sample_fmt = cfg.audioBits == 24 ? AV_SAMPLE_FMT_S32 : AV_SAMPLE_FMT_S16;
        a->sample_rate = cfg.audioRate;
        av_channel_layout_default(&a->ch_layout, cfg.audioChannels);
        a->time_base = AVRational{1, cfg.audioRate};
        if (m.fmt->oformat->flags & AVFMT_GLOBALHEADER) a->flags |= AV_CODEC_FLAG_GLOBAL_HEADER;
        r = avcodec_open2(a, acodec, nullptr);
        if (r < 0) return R::fail(ErrorCode::Unsupported, averr("open pcm", r));
        m.ast = avformat_new_stream(m.fmt, nullptr);
        if (m.ast == nullptr) return R::fail(ErrorCode::IoError, "out of memory (audio stream)");
        r = avcodec_parameters_from_context(m.ast->codecpar, a);
        if (r < 0) return R::fail(ErrorCode::IoError, averr("audio parameters", r));
        m.ast->time_base = a->time_base;
    }

    // ---- the double-buffer slots ----
    for (AVFrame*& f : m.slots) {
        f = av_frame_alloc();
        if (f == nullptr) return R::fail(ErrorCode::IoError, "out of memory (frame)");
        f->format = v->pix_fmt;
        f->width = cfg.w;
        f->height = cfg.h;
        f->color_primaries = v->color_primaries;
        f->color_trc = v->color_trc;
        f->colorspace = v->colorspace;
        f->color_range = v->color_range;
        f->chroma_location = v->chroma_sample_location;
        r = av_frame_get_buffer(f, 0);
        if (r < 0) return R::fail(ErrorCode::IoError, averr("frame buffer", r));
    }
    m.pkt = av_packet_alloc();
    if (m.pkt == nullptr) return R::fail(ErrorCode::IoError, "out of memory (packet)");

    // 'colr' (nclc in MOV) from the stream's CICP tags.
    AVDictionary* opts = nullptr;
    av_dict_set(&opts, "movflags", "+write_colr", 0);
    r = avformat_write_header(m.fmt, &opts);
    av_dict_free(&opts);
    if (r < 0) return R::fail(ErrorCode::IoError, averr("write header", r));
    m.headerWritten = true;
    return R::ok(std::move(enc));
}

Result<Yuv422Planes> ProResEncoder::slotPlanes(int slot) {
    using R = Result<Yuv422Planes>;
    if (slot < 0 || slot >= kSlots) return R::fail(ErrorCode::Unsupported, "bad frame slot");
    AVFrame* f = impl_->slots[slot];
    // The encoder may still hold a reference to the last frame sent from this slot: never write under it.
    const int r = av_frame_make_writable(f);
    if (r < 0) return R::fail(ErrorCode::IoError, averr("frame writable", r));
    Yuv422Planes p;
    p.y = reinterpret_cast<uint16_t*>(f->data[0]);
    p.cb = reinterpret_cast<uint16_t*>(f->data[1]);
    p.cr = reinterpret_cast<uint16_t*>(f->data[2]);
    p.yStride = f->linesize[0] / 2;
    p.cbStride = f->linesize[1] / 2;
    p.crStride = f->linesize[2] / 2;
    return R::ok(p);
}

Result<void> ProResEncoder::writeSlot(int slot, int64_t ptsFrames) {
    if (slot < 0 || slot >= kSlots) return Result<void>::fail(ErrorCode::Unsupported, "bad frame slot");
    Impl& m = *impl_;
    if (m.finished) return Result<void>::fail(ErrorCode::IoError, "the ProRes file is already finished");
    AVFrame* f = m.slots[slot];
    // Strictly increasing: a duplicate pts (two source frames rounding to one period) would stop the muxer.
    f->pts = std::max(ptsFrames, m.lastVideoPts + 1);
    m.lastVideoPts = f->pts;
    const int r = avcodec_send_frame(m.video, f);
    if (r < 0) return Result<void>::fail(ErrorCode::IoError, averr("send frame", r));
    return m.drain(m.video, m.vst);
}

Result<void> ProResEncoder::writeVideo(const uint16_t* y, const uint16_t* cb, const uint16_t* cr, int64_t ptsFrames) {
    if (y == nullptr || cb == nullptr || cr == nullptr) return Result<void>::fail(ErrorCode::Unsupported, "no planes");
    auto planes = slotPlanes(0);
    if (!planes) return Result<void>::fail(planes.code, planes.detail);
    const int w = cfg_.w;
    const int cw = is444() ? w : rawedit::yuv422ChromaWidth(w);
    for (int row = 0; row < cfg_.h; ++row) {
        std::memcpy(planes->y + static_cast<size_t>(row) * planes->yStride, y + static_cast<size_t>(row) * w, w * 2);
        std::memcpy(planes->cb + static_cast<size_t>(row) * planes->cbStride, cb + static_cast<size_t>(row) * cw, cw * 2);
        std::memcpy(planes->cr + static_cast<size_t>(row) * planes->crStride, cr + static_cast<size_t>(row) * cw, cw * 2);
    }
    return writeSlot(0, ptsFrames);
}

Result<void> ProResEncoder::writeAudio(const int32_t* interleaved, int frames, int64_t ptsSamples) {
    Impl& m = *impl_;
    if (m.audio == nullptr) return Result<void>::fail(ErrorCode::Unsupported, "this file has no audio track");
    if (m.finished) return Result<void>::fail(ErrorCode::IoError, "the ProRes file is already finished");
    if (interleaved == nullptr || frames <= 0) return Result<void>::ok();
    AVFrame* af = av_frame_alloc();
    if (af == nullptr) return Result<void>::fail(ErrorCode::IoError, "out of memory (audio frame)");
    af->format = m.audio->sample_fmt;
    af->sample_rate = m.audio->sample_rate;
    af->nb_samples = frames;
    av_channel_layout_copy(&af->ch_layout, &m.audio->ch_layout);
    int r = av_frame_get_buffer(af, 0);
    if (r < 0) {
        av_frame_free(&af);
        return Result<void>::fail(ErrorCode::IoError, averr("audio buffer", r));
    }
    const size_t n = static_cast<size_t>(frames) * cfg_.audioChannels;
    if (cfg_.audioBits == 24) {
        // pcm_s24le reads the top 24 bits of each S32 sample.
        auto* dst = reinterpret_cast<int32_t*>(af->data[0]);
        for (size_t i = 0; i < n; ++i) dst[i] = static_cast<int32_t>(static_cast<uint32_t>(interleaved[i]) << 8);
    } else {
        auto* dst = reinterpret_cast<int16_t*>(af->data[0]);
        for (size_t i = 0; i < n; ++i) dst[i] = static_cast<int16_t>(interleaved[i] >> 8);
    }
    // Contiguous PCM: never overlap the previous block (a rounding step back would break the track).
    af->pts = std::max(ptsSamples, m.nextAudioPts);
    m.nextAudioPts = af->pts + frames;
    r = avcodec_send_frame(m.audio, af);
    av_frame_free(&af);
    if (r < 0) return Result<void>::fail(ErrorCode::IoError, averr("send audio", r));
    return m.drain(m.audio, m.ast);
}

Result<void> ProResEncoder::finish() {
    Impl& m = *impl_;
    if (m.finished) return Result<void>::ok();
    m.finished = true;
    int r = avcodec_send_frame(m.video, nullptr);
    if (r < 0 && r != AVERROR_EOF) return Result<void>::fail(ErrorCode::IoError, averr("flush video", r));
    auto d = m.drain(m.video, m.vst);
    if (!d) return d;
    if (m.audio != nullptr) {
        r = avcodec_send_frame(m.audio, nullptr);
        if (r < 0 && r != AVERROR_EOF) return Result<void>::fail(ErrorCode::IoError, averr("flush audio", r));
        d = m.drain(m.audio, m.ast);
        if (!d) return d;
    }
    r = av_write_trailer(m.fmt);
    if (r < 0) return Result<void>::fail(ErrorCode::IoError, averr("write trailer", r));
    avio_flush(m.io);
    if (m.io->error < 0) return Result<void>::fail(ErrorCode::IoError, averr("flush file", m.io->error));
    if (::fsync(m.fd) != 0 && errno != EINVAL) {
        return Result<void>::fail(ErrorCode::IoError, std::string("fsync: ") + std::strerror(errno));
    }
    return Result<void>::ok();
}

#else  // !RITIM_HAVE_FFMPEG: ProRes is unavailable in this build; every door says so.

struct ProResEncoder::Impl {
    int fd = -1;
    ~Impl() {
        if (fd >= 0) ::close(fd);
    }
};

namespace {
const char* kNoFfmpeg = "ProRes export is not available in this build (no FFmpeg)";
}

bool ProResEncoder::available() { return false; }

ProResEncoder::ProResEncoder(const ProResConfig& cfg) : cfg_(cfg), impl_(std::make_unique<Impl>()) {}

ProResEncoder::~ProResEncoder() = default;

Result<std::unique_ptr<ProResEncoder>> ProResEncoder::open(int fd, const ProResConfig&) {
    if (fd >= 0) ::close(fd);
    return Result<std::unique_ptr<ProResEncoder>>::fail(ErrorCode::Unsupported, kNoFfmpeg);
}

Result<Yuv422Planes> ProResEncoder::slotPlanes(int) {
    return Result<Yuv422Planes>::fail(ErrorCode::Unsupported, kNoFfmpeg);
}
Result<void> ProResEncoder::writeSlot(int, int64_t) { return Result<void>::fail(ErrorCode::Unsupported, kNoFfmpeg); }
Result<void> ProResEncoder::writeVideo(const uint16_t*, const uint16_t*, const uint16_t*, int64_t) {
    return Result<void>::fail(ErrorCode::Unsupported, kNoFfmpeg);
}
Result<void> ProResEncoder::writeAudio(const int32_t*, int, int64_t) {
    return Result<void>::fail(ErrorCode::Unsupported, kNoFfmpeg);
}
Result<void> ProResEncoder::finish() { return Result<void>::fail(ErrorCode::Unsupported, kNoFfmpeg); }

#endif

}  // namespace ritim
