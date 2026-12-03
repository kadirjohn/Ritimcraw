// rawedit::DngSequenceBackend — SourceBackend for DNG/CinemaDNG sequences
// (feature-expansion WP 7.1, docs/FEATURE_EXPANSION_PLAN.md §4 WP 7.1 & D9).
//
// Frames are decoded by the DngFrameReader seam; the default is
// createDngFrameReader() (DngReader.cpp, WP 7.2: uncompressed + LJ92).

#include <rawedit/SourceBackend.h>

#include <algorithm>
#include <cerrno>
#include <cmath>
#include <cstring>
#include <memory>
#include <string>
#include <unistd.h>
#include <utility>
#include <vector>

namespace rawedit {

namespace {

// RAII wrapper for caller-owned POSIX file descriptors returned by
// FrameFileProvider::openFrame().
class ScopedFd {
public:
    explicit ScopedFd(int fd) : fd_(fd) {}
    ~ScopedFd() {
        if (fd_ >= 0) ::close(fd_);
    }
    ScopedFd(const ScopedFd&) = delete;
    ScopedFd& operator=(const ScopedFd&) = delete;
    int get() const { return fd_; }

private:
    int fd_ = -1;
};

} // namespace

Result<std::unique_ptr<DngSequenceBackend>> DngSequenceBackend::open(
    std::unique_ptr<FrameFileProvider> provider,
    const DngSequenceSpec& spec,
    std::unique_ptr<DngFrameReader> reader) {
    if (!provider) {
        return Result<std::unique_ptr<DngSequenceBackend>>::fail(ErrorCode::BadHeader,
            "openDngSequence: null FrameFileProvider");
    }
    if (!std::isfinite(spec.fps) || spec.fps <= 0.0) {
        return Result<std::unique_ptr<DngSequenceBackend>>::fail(ErrorCode::BadHeader,
            "openDngSequence: fps must be finite and positive");
    }

    const size_t fileCount = provider->count();
    std::vector<int32_t> slotToFile = spec.slotToFile;
    if (slotToFile.empty()) {
        if (fileCount == 0) {
            return Result<std::unique_ptr<DngSequenceBackend>>::fail(ErrorCode::BadHeader,
                "openDngSequence: sequence has no frames");
        }
        slotToFile.resize(fileCount);
        for (size_t i = 0; i < fileCount; ++i)
            slotToFile[i] = static_cast<int32_t>(i);
    } else {
        for (int32_t idx : slotToFile) {
            if (idx >= 0 && static_cast<size_t>(idx) >= fileCount) {
                return Result<std::unique_ptr<DngSequenceBackend>>::fail(ErrorCode::BadHeader,
                    "openDngSequence: slotToFile index out of range");
            }
        }
    }

    if (!reader)
        reader = createDngFrameReader();

    // Probe the first readable frame to populate sequence geometry & metadata.
    bool probedOk = false;
    DngProbedFrame probed{};
    for (int32_t fileIdx : slotToFile) {
        if (fileIdx < 0) continue;
        const int fd = provider->openFrame(static_cast<size_t>(fileIdx));
        if (fd < 0) continue;
        ScopedFd guard(fd);
        auto res = reader->probe(fd);
        if (!res.isOk())
            return Result<std::unique_ptr<DngSequenceBackend>>::fail(res.code, res.detail);
        probed = std::move(*res.value);
        probedOk = true;
        break;
    }

    if (!probedOk) {
        return Result<std::unique_ptr<DngSequenceBackend>>::fail(ErrorCode::BadHeader,
            "openDngSequence: no readable frame found in sequence");
    }

    auto backend = std::unique_ptr<DngSequenceBackend>(new DngSequenceBackend());
    backend->provider_ = std::move(provider);
    backend->reader_ = std::move(reader);
    backend->fps_ = spec.fps;
    backend->gaps_ = spec.gaps;
    backend->slotToFile_ = std::move(slotToFile);
    backend->baseFrameInfo_ = probed.frameInfo;
    backend->rawMeta_ = std::move(probed.rawMeta);
    backend->identity_ = std::move(probed.identity);
    backend->noiseProfile_ = probed.noiseProfile;
    backend->sensorOrientationDeg_ = probed.sensorOrientationDeg;

    return Result<std::unique_ptr<DngSequenceBackend>>::ok(std::move(backend));
}

int DngSequenceBackend::reopenIndependentFd() const {
    // A DNG sequence spans multiple files supplied on demand via FrameFileProvider.
    return -1;
}

size_t DngSequenceBackend::frameCount() const {
    return slotToFile_.size();
}

FrameInfo DngSequenceBackend::frameInfo(size_t i) const {
    if (i >= slotToFile_.size())
        return FrameInfo{};
    FrameInfo info = baseFrameInfo_;
    info.ptsUs = static_cast<int64_t>(
        std::llround(static_cast<double>(i) * 1000000.0 / fps_));
    return info;
}

int DngSequenceBackend::sensorOrientationDeg() const {
    return sensorOrientationDeg_;
}

std::string DngSequenceBackend::orientationWarning() const {
    return {};
}

Result<std::vector<uint16_t>> DngSequenceBackend::decodeCheckedFd(int fd) {
    ScopedFd guard(fd);
    auto pixels = reader_->readCfa(fd);
    if (!pixels.isOk())
        return pixels;
    const size_t expected =
        static_cast<size_t>(baseFrameInfo_.width) * baseFrameInfo_.height;
    if (pixels.value->size() != expected) {
        return Result<std::vector<uint16_t>>::fail(ErrorCode::Truncated,
            "readFrame: decoded CFA size does not match sequence dimensions");
    }
    return pixels;
}

Result<std::vector<uint16_t>> DngSequenceBackend::readFrame(size_t i) {
    if (i >= slotToFile_.size()) {
        return Result<std::vector<uint16_t>>::fail(ErrorCode::Unsupported,
            "readFrame: index " + std::to_string(i) + " out of range (frameCount="
            + std::to_string(slotToFile_.size()) + ", recovery: use an index < frameCount)");
    }

    const int32_t fileIdx = slotToFile_[i];
    if (fileIdx >= 0) {
        const int fd = provider_->openFrame(static_cast<size_t>(fileIdx));
        if (fd >= 0)
            return decodeCheckedFd(fd);
        // openFrame returned -1 ("missing file"): apply GapPolicy below.
    }

    if (gaps_ == GapPolicy::Black) {
        const size_t n = static_cast<size_t>(baseFrameInfo_.width) * baseFrameInfo_.height;
        return Result<std::vector<uint16_t>>::ok(std::vector<uint16_t>(n, 0));
    }

    // GapPolicy::Hold: search backwards for the nearest readable slot, then
    // forwards if this is a leading gap.
    for (size_t k = i; k > 0; --k) {
        const int32_t prevFile = slotToFile_[k - 1];
        if (prevFile < 0) continue;
        const int fd = provider_->openFrame(static_cast<size_t>(prevFile));
        if (fd >= 0)
            return decodeCheckedFd(fd);
    }
    for (size_t k = i + 1; k < slotToFile_.size(); ++k) {
        const int32_t nextFile = slotToFile_[k];
        if (nextFile < 0) continue;
        const int fd = provider_->openFrame(static_cast<size_t>(nextFile));
        if (fd >= 0)
            return decodeCheckedFd(fd);
    }

    return Result<std::vector<uint16_t>>::fail(ErrorCode::IoError,
        "readFrame: no readable frame available to satisfy Hold gap policy");
}

Result<AudioInfo> DngSequenceBackend::audioInfo() const {
    return Result<AudioInfo>::ok(AudioInfo{0, 0});
}

Result<std::vector<int16_t>> DngSequenceBackend::readAudio() {
    return Result<std::vector<int16_t>>::ok(std::vector<int16_t>{});
}

const RawMeta& DngSequenceBackend::rawMeta() const {
    return rawMeta_;
}

const ContainerIdentity& DngSequenceBackend::containerIdentity() const {
    return identity_;
}

NoiseProfile DngSequenceBackend::noiseProfile(size_t i) const {
    return i < slotToFile_.size() ? noiseProfile_ : NoiseProfile{};
}

} // namespace rawedit
