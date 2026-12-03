// rawedit::DngSequenceBackend — SourceBackend for DNG/CinemaDNG sequences
// (feature-expansion WP 7.1, docs/FEATURE_EXPANSION_PLAN.md §4 WP 7.1 & D9).
//
// Frames are decoded by the DngFrameReader seam; the default is
// createDngFrameReader() (DngReader.cpp, WP 7.2: uncompressed + LJ92).
//
// WP 7.4: with DngSequenceSpec::prefetchBudgetBytes > 0 and a reader that
// decodes from memory, frame files come through a DngPrefetcher (2 IO
// threads reading ahead in the playback direction); the decode stays here,
// on the caller's engine thread, and is timed into DngIoStats.

#include <rawedit/SourceBackend.h>

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <cmath>
#include <cstring>
#include <memory>
#include <string>
#include <sys/stat.h>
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

uint64_t nowUs() {
    return static_cast<uint64_t>(std::chrono::duration_cast<std::chrono::microseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count());
}

// Whole-file read: pread to the fstat size for a regular file, a read loop
// to EOF otherwise (a provider may hand over a pipe).
bool readAll(int fd, std::vector<uint8_t>& out) {
    struct stat st {};
    if (::fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_size > 0) {
        out.resize(static_cast<size_t>(st.st_size));
        size_t got = 0;
        while (got < out.size()) {
            const ssize_t n = ::pread(fd, out.data() + got, out.size() - got,
                                      static_cast<off_t>(got));
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) return false;
            got += static_cast<size_t>(n);
        }
        return true;
    }
    out.clear();
    uint8_t buf[1 << 16];
    for (;;) {
        const ssize_t n = ::read(fd, buf, sizeof buf);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) return false;
        if (n == 0) return true;
        out.insert(out.end(), buf, buf + n);
    }
}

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

    if (spec.prefetchBudgetBytes > 0 && backend->reader_->decodesFromMemory()) {
        DngSequenceBackend* self = backend.get();
        backend->prefetch_ = std::make_unique<DngPrefetcher>(
            [self](size_t f) { return self->readWhole(f); }, backend->slotToFile_,
            spec.prefetchBudgetBytes, 2);
    }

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

Result<DngPrefetcher::Bytes> DngSequenceBackend::readWhole(size_t fileIdx) {
    using R = Result<DngPrefetcher::Bytes>;
    const uint64_t t0 = nowUs();
    const int fd = provider_->openFrame(fileIdx);
    const uint64_t t1 = nowUs();
    opens_ += 1;
    openUs_ += t1 - t0;
    if (fd < 0) return R::ok(nullptr); // missing file
    ScopedFd guard(fd);
    auto buf = std::make_shared<std::vector<uint8_t>>();
    if (!readAll(fd, *buf)) {
        return R::fail(ErrorCode::IoError,
            "readFrame: reading frame file " + std::to_string(fileIdx) + " failed");
    }
    readUs_ += nowUs() - t1;
    bytesRead_ += buf->size();
    return R::ok(std::move(buf));
}

bool DngSequenceBackend::readFile(size_t fileIdx, Result<std::vector<uint16_t>>& out) {
    if (!prefetch_) {
        const int fd = provider_->openFrame(fileIdx);
        if (fd < 0) return false;
        out = decodeCheckedFd(fd);
        return true;
    }
    auto bytes = prefetch_->fetch(fileIdx);
    if (!bytes.isOk()) {
        out = Result<std::vector<uint16_t>>::fail(bytes.code, bytes.detail);
        return true;
    }
    const DngPrefetcher::Bytes& b = *bytes.value;
    if (!b) return false;
    const uint64_t t0 = nowUs();
    out = checkSize(reader_->readCfaFromMemory(b->data(), b->size()));
    decodeUs_ += nowUs() - t0;
    decodes_ += 1;
    return true;
}

bool DngSequenceBackend::ioStats(DngIoStats& out) const {
    if (!prefetch_) return false;
    out = DngIoStats{};
    out.opens = opens_;
    out.openUs = openUs_;
    out.bytesRead = bytesRead_;
    out.readUs = readUs_;
    out.decodes = decodes_;
    out.decodeUs = decodeUs_;
    prefetch_->addCounters(out);
    return true;
}

Result<std::vector<uint16_t>> DngSequenceBackend::decodeCheckedFd(int fd) {
    ScopedFd guard(fd);
    return checkSize(reader_->readCfa(fd));
}

Result<std::vector<uint16_t>> DngSequenceBackend::checkSize(
    Result<std::vector<uint16_t>> pixels) const {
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

    if (prefetch_) prefetch_->notePosition(i);

    Result<std::vector<uint16_t>> out = Result<std::vector<uint16_t>>::fail(ErrorCode::IoError, "");
    const int32_t fileIdx = slotToFile_[i];
    if (fileIdx >= 0 && readFile(static_cast<size_t>(fileIdx), out))
        return out;
    // Missing file (or slot): apply GapPolicy below.

    if (gaps_ == GapPolicy::Black) {
        const size_t n = static_cast<size_t>(baseFrameInfo_.width) * baseFrameInfo_.height;
        return Result<std::vector<uint16_t>>::ok(std::vector<uint16_t>(n, 0));
    }

    // GapPolicy::Hold: search backwards for the nearest readable slot, then
    // forwards if this is a leading gap.
    for (size_t k = i; k > 0; --k) {
        const int32_t prevFile = slotToFile_[k - 1];
        if (prevFile < 0) continue;
        if (readFile(static_cast<size_t>(prevFile), out))
            return out;
    }
    for (size_t k = i + 1; k < slotToFile_.size(); ++k) {
        const int32_t nextFile = slotToFile_[k];
        if (nextFile < 0) continue;
        if (readFile(static_cast<size_t>(nextFile), out))
            return out;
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
