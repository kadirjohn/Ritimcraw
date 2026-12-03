#include <rawedit/Source.h>
#include <rawedit/SourceBackend.h>
#include <rawedit/ScreenOrientation.h>

#include <motioncam/Decoder.hpp>

#include <algorithm>
#include <climits>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <memory>
#include <string>
#include <unistd.h>
#include <utility>

namespace rawedit {

namespace {

// Maps a caught decoder exception onto an ErrorCode with a stage-prefixed
// detail (spec SYS-02: name the stage, the cause and the recovery).
// The decoder throws IOException for: bad container id/version, corrupt
// index, short reads, invalid offsets. Distinguish header-level failures
// (BadHeader) from mid-file data failures (Truncated) so callers can tell
// "not an MCRAW at all" from "an MCRAW cut short".
ErrorCode classifyError(const std::string& what) {
    if (what.find("Invalid header id") != std::string::npos
        || what.find("Invalid container version") != std::string::npos
        || what.find("Invalid camera metadata") != std::string::npos
        || what.find("Failed to open") != std::string::npos
        || what.find("Invalid file descriptor") != std::string::npos
        || what.find("failed to open") != std::string::npos) {
        return ErrorCode::BadHeader;
    }
    return ErrorCode::Truncated;
}

// Reads one JSON key into `out`, leaving it unchanged when the key is absent.
template <class T>
void getJson(const nlohmann::json& j, const char* key, T& out) {
    const auto it = j.find(key);
    if (it != j.end() && !it->is_null())
        out = it->get<T>();
}

// One McrawBackend owns one motioncam::Decoder. The decoder is not safe for
// concurrent use, so neither is a Source (see Source.h).
class McrawBackend final : public SourceBackend {
public:
    std::unique_ptr<motioncam::Decoder> decoder;
    RawMeta meta;
    ContainerIdentity identity;
    CfaPattern cfa = CfaPattern::RGGB;
    int sensorOrientation = 0;
    mutable std::string orientationWarningMsg; // first unrecognised per-frame orientation code, see Source.h
    int fd = -1; // the dup'd descriptor the decoder's FILE* wraps

    // Populates meta / cfa / sensorOrientation from container metadata and
    // the first frame's metadata. Returns false when the sensor arrangement is
    // not one of the four supported patterns (the caller maps that to
    // ErrorCode::Unsupported).
    bool initMeta() {
        const nlohmann::json& cm = decoder->getContainerMetadata();

        // CFA pattern. The key is "sensorArrangment" — the typo is in the format.
        std::string arrangement = "rggb";
        getJson(cm, "sensorArrangment", arrangement);
        ErrorCode code = ErrorCode::Ok;
        cfa = parseCfaPattern(arrangement, code);
        if (code != ErrorCode::Ok)
            return false;

        // Levels.
        std::vector<double> black;
        getJson(cm, "blackLevel", black);
        for (int i = 0; i < 4 && i < static_cast<int>(black.size()); ++i)
            meta.black[i] = static_cast<uint16_t>(black[i]);

        double white = 0.0;
        getJson(cm, "whiteLevel", white);
        meta.white = static_cast<uint16_t>(white);

        // Color matrix (3x3 row-major, DNG direction XYZ -> camera RGB).
        std::vector<double> m1;
        getJson(cm, "colorMatrix1", m1);
        for (int i = 0; i < 9 && i < static_cast<int>(m1.size()); ++i)
            meta.colorMatrix[i] = static_cast<float>(m1[i]);

        // Forward matrix (3x3 row-major, DNG direction camera RGB normalized by
        // asShotNeutral -> XYZ D50). Preferred by the DNG spec over the
        // ColorMatrix path when present; the develop stage needs it to build
        // the camera -> display transform correctly.
        std::vector<double> fm1;
        getJson(cm, "forwardMatrix1", fm1);
        for (int i = 0; i < 9 && i < static_cast<int>(fm1.size()); ++i)
            meta.forwardMatrix[i] = static_cast<float>(fm1[i]);

        // Calibration matrix (3x3 row-major, DNG CalibrationMatrix1; usually
        // near-diagonal per-illuminant calibration).
        std::vector<double> cal1;
        getJson(cm, "calibrationMatrix1", cal1);
        for (int i = 0; i < 9 && i < static_cast<int>(cal1.size()); ++i)
            meta.calibration[i] = static_cast<float>(cal1[i]);

        // Sensor orientation (container level; per-frame orientation overrides
        // it in frameInfo()).
        int orient = 0;
        getJson(cm, "sensorOrientation", orient);
        sensorOrientation = orient;

        // 35mm-equivalent focal length ("focalLengths" array, first lens; the
        // container documents a per-lens array — MotionCam phones have one).
        // 0 stays 0 when the key is absent: unknown, never a guess. A pixel
        // focal CANNOT be derived from this (no sensor pitch/crop factor in
        // the container); Stabilization.h's focalLengthPxFromEquivalent is the
        // one flagged conversion and the UI focal control is the honest path.
        std::vector<double> focalLengths;
        getJson(cm, "focalLengths", focalLengths);
        if (!focalLengths.empty() && focalLengths[0] > 0.0)
            meta.focalLengthMm = focalLengths[0];

        // Camera identity (IN-13): read-only container keys no develop/export
        // consumer touches. Absent keys leave the field empty/0 — unknown,
        // never a guess. The dotted names are literal JSON keys, and the
        // nested objects are read defensively (a missing parent leaves the
        // string empty, matching getJson's leave-unchanged policy).
        getJson(cm, "uniqueCameraModel", identity.uniqueCameraModel);
        if (const auto it = cm.find("deviceSpecificProfile");
            it != cm.end() && it->is_object()) {
            getJson(*it, "deviceModel", identity.deviceModel);
        }
        if (const auto it = cm.find("extraData");
            it != cm.end() && it->is_object()) {
            const auto post = it->find("postProcessSettings");
            if (post != it->end() && post->is_object()) {
                const auto metaObj = post->find("metadata");
                if (metaObj != post->end() && metaObj->is_object()) {
                    getJson(*metaObj, "build.manufacturer", identity.manufacturer);
                    getJson(*metaObj, "build.model", identity.buildModel);
                }
            }
        }
        std::vector<double> apertures;
        getJson(cm, "apertures", apertures);
        if (!apertures.empty() && apertures[0] > 0.0)
            identity.aperture = apertures[0];

        // White balance from the first frame's asShotNeutral: gains are the
        // reciprocal of the neutral vector (DNG semantics). Each field is parsed
        // and type-checked independently, so one malformed field cannot silently
        // discard the rest.
        const auto& frames = decoder->getFrames();
        if (!frames.empty()) {
            nlohmann::json fm;
            try {
                decoder->loadFrameMetadata(frames[0], fm);
            } catch (...) {
                // First-frame metadata is optional for rawMeta();
                // frameInfo()/readFrame() surface their own errors.
                fm = nlohmann::json::object();
            }

            if (const auto it = fm.find("asShotNeutral");
                it != fm.end() && it->is_array()) {
                const auto neutral = it->get<std::vector<double>>();
                for (int i = 0; i < 3 && i < static_cast<int>(neutral.size()); ++i) {
                    const double n = neutral[i];
                    meta.asShotNeutral[i] = static_cast<float>(n);
                    meta.wbGains[i] = n > 0.0 ? static_cast<float>(1.0 / n) : 1.0f;
                }
            }

            // Lens shading map: 4 planes, each shadingH x shadingW, row-major.
            // The container stores it as a nested array — [plane][row*sw+col]
            // — so it must be flattened plane by plane.
            int sw = 0, sh = 0;
            getJson(fm, "lensShadingMapWidth", sw);
            getJson(fm, "lensShadingMapHeight", sh);
            const size_t plane = static_cast<size_t>(sw) * static_cast<size_t>(sh);
            const auto shadingIt = fm.find("lensShadingMap");
            if (sw > 0 && sh > 0 && shadingIt != fm.end() && shadingIt->is_array()) {
                const auto& planes = *shadingIt;
                if (planes.size() >= 4 && planes[0].is_array()
                    && planes[0].size() == plane) {
                    meta.shadingW = static_cast<uint32_t>(sw);
                    meta.shadingH = static_cast<uint32_t>(sh);
                    meta.lensShading.assign(4 * plane, 0.0f);
                    for (int p = 0; p < 4; ++p) {
                        const auto& row = planes[static_cast<size_t>(p)];
                        if (!row.is_array())
                            continue;
                        const size_t n = std::min(plane, row.size());
                        for (size_t k = 0; k < n; ++k)
                            if (row[k].is_number())
                                meta.lensShading[static_cast<size_t>(p) * plane + k] =
                                    row[k].get<float>();
                    }
                }
            }
        }

        return true;
    }

    int reopenIndependentFd() const override {
        if (fd < 0)
            return -1;
#if defined(__APPLE__)
        char path[PATH_MAX];
        if (::fcntl(fd, F_GETPATH, path) == -1)
            return -1;
        return ::open(path, O_RDONLY | O_CLOEXEC);
#else
        const std::string path = "/proc/self/fd/" + std::to_string(fd);
        return ::open(path.c_str(), O_RDONLY | O_CLOEXEC);
#endif
    }

    int sensorOrientationDeg() const override { return sensorOrientation; }

    std::string orientationWarning() const override { return orientationWarningMsg; }

    size_t frameCount() const override {
        return decoder->getFrames().size();
    }

    FrameInfo frameInfo(size_t i) const override {
        FrameInfo info{};

        const auto& frames = decoder->getFrames();
        if (i >= frames.size())
            return info;

        nlohmann::json fm;
        try {
            decoder->loadFrameMetadata(frames[i], fm);
        } catch (...) {
            // Metadata-only load failed; report a zeroed frame rather than
            // throwing. readFrame() will surface the real error for this frame.
            return info;
        }

        int width = 0, height = 0;
        getJson(fm, "width", width);
        getJson(fm, "height", height);
        info.width = static_cast<uint32_t>(width);
        info.height = static_cast<uint32_t>(height);
        info.bitDepth = 16;

        // Frame timestamps are nanoseconds (Container BufferOffset.timestamp);
        // FrameInfo carries microseconds.
        info.ptsUs = frames[i] / 1000;

        info.cfa = cfa;

        // QA-02: the container format has no separate active rect — the recorded
        // CFA is already the crop the recorder wrote (e.g. 3840x2160 out of a
        // 4096x3072 sensor; originalWidth/originalHeight stay in the frame JSON).
        // Use the full frame until a real padded fixture lands.
        info.activeArea = Rect{0, 0, width, height};

        // The frame's "orientation" is MotionCam's screen-orientation code, not degrees (ScreenOrientation.h).
        // No key: the container's sensorOrientation, as before. An unknown code falls back to the same value and
        // is reported through orientationWarning() so the caller logs it; it never becomes a silent "no rotation".
        int orientation = sensorOrientation;
        if (fm.contains("orientation")) {
            int code = 0;
            getJson(fm, "orientation", code);
            const ResolvedOrientation r = resolveMotionCamOrientation(code, sensorOrientation);
            if (r.recognised) {
                orientation = r.rotationDeg;
            } else if (orientationWarningMsg.empty()) {
                orientationWarningMsg = "unknown MotionCam orientation code " + std::to_string(code) +
                                        " (sensorOrientation " + std::to_string(sensorOrientation) +
                                        "): using the container sensorOrientation";
            }
        }
        info.orientationDeg = orientation;

        // Per-frame RAW levels (owner request 2026-11-11 section 3): Android
        // Camera2 defines dynamic black/white levels as per-frame RAW
        // calibration. The frame JSON carries them as plain integers; the
        // sentinel -1 (FrameInfo's default) means "this frame did not report a
        // level" and the consumers (develop stage, DNG writer) fall back to the
        // container RawMeta values. Invalid values (negative, or a white at or
        // below black) also leave the sentinel in place — a bogus level never
        // reaches the develop stage.
        std::vector<double> dynBlack;
        getJson(fm, "dynamicBlackLevel", dynBlack);
        if (dynBlack.size() == 4) {
            bool valid = true;
            for (double v : dynBlack) {
                if (v < 0.0 || v > 65535.0) {
                    valid = false;
                    break;
                }
            }
            if (valid)
                for (int k = 0; k < 4; ++k)
                    info.dynamicBlack[k] = static_cast<int32_t>(dynBlack[k]);
        }
        double dynWhite = -1.0;
        getJson(fm, "dynamicWhiteLevel", dynWhite);
        if (dynWhite > 0.0 && dynWhite <= 65535.0)
            info.dynamicWhite = static_cast<int32_t>(dynWhite);
        // A white at or below the (frame or container) black is invalid RAW
        // calibration, not a level to trust: drop it back to the sentinel.
        const int32_t blackFloor = info.dynamicBlack[0] >= 0
            ? info.dynamicBlack[0]
            : static_cast<int32_t>(meta.black[0]);
        if (info.dynamicWhite >= 0 && info.dynamicWhite <= blackFloor)
            info.dynamicWhite = -1;

        // Frame-anchored wall clock (stabilization Phase 3/5): the JSON key
        // is a string in the real containers and a number in some synthetics
        // — both are read, mirroring the sync tests' container-clock helper.
        // Unparseable / non-positive keeps the -1 sentinel (absent, never a
        // fabricated anchor; sync degrades to ManualRequired downstream).
        if (fm.contains("recvdTimestampMs") && !fm["recvdTimestampMs"].is_null()) {
            long long recvd = -1;
            bool ok = false;
            if (fm["recvdTimestampMs"].is_string()) {
                try {
                    recvd = std::stoll(fm["recvdTimestampMs"].get<std::string>());
                    ok = true;
                } catch (...) {
                }
            } else if (fm["recvdTimestampMs"].is_number()) {
                recvd = fm["recvdTimestampMs"].get<long long>();
                ok = true;
            }
            if (ok && recvd > 0)
                info.recvdMs = recvd;
        }

        // Exposure time (ns) — present in the MotionCam frame JSON as a number
        // ("exposureTime": 20000000.0). Out-of-range keeps the -1 sentinel.
        double exposure = -1.0;
        getJson(fm, "exposureTime", exposure);
        if (exposure > 0.0 && exposure < 10e9)
            info.exposureNs = static_cast<int64_t>(exposure);

        // Sensitivity ("iso": 100) — the stack's exposure-match gate
        // (WP 10.2). Out-of-range keeps the -1 sentinel.
        // A non-number value is ignored (never throws out of frameInfo).
        const auto isoIt = fm.find("iso");
        if (isoIt != fm.end() && isoIt->is_number()) {
            const double iso = isoIt->get<double>();
            if (iso > 0.0 && iso < 1.0e7)
                info.iso = static_cast<int32_t>(iso);
        }

        return info;
    }

    NoiseProfile noiseProfile(size_t i) const override {
        NoiseProfile np{};

        const auto& frames = decoder->getFrames();
        if (i >= frames.size())
            return np; // valid=false: out-of-range degrades to the fallback sigma

        nlohmann::json fm;
        try {
            decoder->loadFrameMetadata(frames[i], fm);
        } catch (...) {
            // Same policy as frameInfo: a metadata-only failure reports the
            // absence (valid=false) instead of throwing; the consumer's
            // fallback sigma keeps the render alive.
            return np;
        }

        // "noiseProfile": [S0,O0, S1,O1, S2,O2, S3,O3] — Camera2
        // SENSOR_NOISE_PROFILE per CFA slot, normalized-signal domain, in the
        // slot order of RawMeta::black (r, g, g, b). Requires all 8 numbers;
        // anything short or malformed stays valid=false (fallback sigma).
        std::vector<double> prof;
        getJson(fm, "noiseProfile", prof);
        if (prof.size() == 8) {
            np.valid = true;
            for (int k = 0; k < 4; ++k) {
                np.s[k] = static_cast<float>(prof[2 * k]);
                np.o[k] = static_cast<float>(prof[2 * k + 1]);
            }
        }
        return np;
    }

    Result<std::vector<uint16_t>> readFrame(size_t i) override {
        const auto& frames = decoder->getFrames();
        if (i >= frames.size())
            return Result<std::vector<uint16_t>>::fail(ErrorCode::Unsupported,
                "readFrame: index " + std::to_string(i) + " out of range (frameCount="
                + std::to_string(frames.size()) + ", recovery: use an index < frameCount)");

        std::vector<uint8_t> data;
        nlohmann::json fm;
        try {
            decoder->loadFrame(frames[i], data, fm);
        } catch (const std::exception& e) {
            return Result<std::vector<uint16_t>>::fail(classifyError(e.what()),
                std::string("readFrame: ") + e.what() + " (recovery: re-record or re-transfer the clip)");
        } catch (...) {
            return Result<std::vector<uint16_t>>::fail(ErrorCode::IoError,
                "readFrame: unknown decoder error (recovery: re-record or re-transfer the clip)");
        }

        // loadFrame returns a w*h uint16 CFA buffer; copy out as uint16.
        std::vector<uint16_t> pixels(data.size() / sizeof(uint16_t));
        if (!data.empty())
            std::memcpy(pixels.data(), data.data(), data.size());
        return Result<std::vector<uint16_t>>::ok(std::move(pixels));
    }

    Result<AudioInfo> audioInfo() const override {
        AudioInfo info{};
        try {
            info.sampleRate = decoder->audioSampleRateHz();
            info.channels = decoder->numAudioChannels();
        } catch (const std::exception& e) {
            return Result<AudioInfo>::fail(classifyError(e.what()),
                std::string("audioInfo: ") + e.what() + " (recovery: the clip may have no audio track)");
        } catch (...) {
            return Result<AudioInfo>::fail(ErrorCode::IoError, "audioInfo: unknown decoder error");
        }
        return Result<AudioInfo>::ok(info);
    }

    Result<std::vector<int16_t>> readAudio() override {
        std::vector<motioncam::AudioChunk> chunks;
        try {
            decoder->loadAudio(chunks);
        } catch (const std::exception& e) {
            return Result<std::vector<int16_t>>::fail(classifyError(e.what()),
                std::string("readAudio: ") + e.what() + " (recovery: re-record or re-transfer the clip)");
        } catch (...) {
            return Result<std::vector<int16_t>>::fail(ErrorCode::IoError,
                "readAudio: unknown decoder error (recovery: re-record or re-transfer the clip)");
        }

        size_t total = 0;
        for (const auto& c : chunks)
            total += c.second.size();

        std::vector<int16_t> samples;
        samples.reserve(total);
        for (auto& c : chunks)
            samples.insert(samples.end(), c.second.begin(), c.second.end());
        return Result<std::vector<int16_t>>::ok(std::move(samples));
    }

    const RawMeta& rawMeta() const override { return meta; }

    const ContainerIdentity& containerIdentity() const override { return identity; }
};

} // namespace

CfaPattern parseCfaPattern(const std::string& sensorArrangment, ErrorCode& code) {
    code = ErrorCode::Ok;
    if (sensorArrangment == "rggb") return CfaPattern::RGGB;
    if (sensorArrangment == "grbg") return CfaPattern::GRBG;
    if (sensorArrangment == "gbrg") return CfaPattern::GBRG;
    if (sensorArrangment == "bggr") return CfaPattern::BGGR;
    code = ErrorCode::Unsupported;
    return CfaPattern::RGGB;
}

Source::Source(std::unique_ptr<SourceBackend> backend)
    : mBackend(std::move(backend)) {}

Source::~Source() = default;

std::unique_ptr<Source> Source::fromBackend(std::unique_ptr<SourceBackend> backend) {
    if (!backend)
        return nullptr;
    return std::unique_ptr<Source>(new Source(std::move(backend)));
}

Result<std::unique_ptr<Source>> Source::open(int fd) {
    if (fd < 0)
        return Result<std::unique_ptr<Source>>::fail(ErrorCode::BadHeader,
            "open: invalid file descriptor (recovery: pass a descriptor opened for reading)");

    // dup() shares the open-file-description, so the dup's file offset is
    // whatever offset the caller's fd arrives with — a caller may hand us an
    // fd whose offset was advanced by an earlier consumer (the GPU->CPU
    // export restart re-opens the same fd attempt 1's decoder already read
    // through). Rewind after fdopen so every open is position-independent,
    // like the path-based overload is by construction; the decoder reads the
    // container header from the current offset and would otherwise parse
    // mid-file bytes as the header ("Invalid container version"). Because
    // the offset is shared, the caller's position is saved first and
    // restored after init — the polite contract is that we never move the
    // caller's own fd offset.
    const off_t callerOffset = ::lseek(fd, 0, SEEK_CUR);

    const int dupFd = ::dup(fd);
    if (dupFd < 0)
        return Result<std::unique_ptr<Source>>::fail(ErrorCode::IoError,
            "open: could not duplicate file descriptor (recovery: check the descriptor is open)");

    FILE* file = ::fdopen(dupFd, "rb");
    if (!file) {
        ::close(dupFd);
        return Result<std::unique_ptr<Source>>::fail(ErrorCode::IoError,
            "open: fdopen failed (recovery: check available file descriptors)");
    }

    if (std::fseek(file, 0, SEEK_SET) != 0) {
        std::fclose(file);
        return Result<std::unique_ptr<Source>>::fail(ErrorCode::IoError,
            "open: could not rewind file descriptor (recovery: a non-seekable stream is not a usable source)");
    }

    std::unique_ptr<McrawBackend> backend;
    try {
        backend = std::make_unique<McrawBackend>();
        // Decoder(FILE*) takes ownership of `file` on success AND on failure
        // (its catch block closes the FILE* before rethrowing).
        backend->fd = dupFd;
        backend->decoder = std::make_unique<motioncam::Decoder>(file);
        if (!backend->initMeta()) {
            return Result<std::unique_ptr<Source>>::fail(ErrorCode::Unsupported,
                "open: unsupported sensor arrangement (recovery: this build supports rggb/grbg/gbrg/bggr)");
        }
    } catch (const std::exception& e) {
        return Result<std::unique_ptr<Source>>::fail(classifyError(e.what()),
            std::string("open: ") + e.what() + " (recovery: verify the file is a complete MotionCam recording)");
    } catch (...) {
        return Result<std::unique_ptr<Source>>::fail(ErrorCode::IoError,
            "open: unknown decoder error (recovery: verify the file is a complete MotionCam recording)");
    }

    // init() is done; every decoder read from here on seeks explicitly, so
    // put the shared offset back where the caller left it.
    if (callerOffset >= 0)
        ::lseek(fd, callerOffset, SEEK_SET);

    return Result<std::unique_ptr<Source>>::ok(Source::fromBackend(std::move(backend)));
}

Result<std::unique_ptr<Source>> Source::open(const std::string& path) {
    FILE* file = std::fopen(path.c_str(), "rb");
    if (!file)
        return Result<std::unique_ptr<Source>>::fail(ErrorCode::BadHeader,
            "open: failed to open " + path + " (recovery: check the path and read permission)");
    const int fd = ::fileno(file);

    auto res = Source::open(fd);
    // Source::open duped the fd; close the original FILE* either way.
    std::fclose(file);
    return res;
}

Result<std::unique_ptr<Source>> Source::openDngSequence(
    std::unique_ptr<FrameFileProvider> provider,
    const DngSequenceSpec& spec) {
    auto backend = DngSequenceBackend::open(std::move(provider), spec);
    if (!backend.isOk())
        return Result<std::unique_ptr<Source>>::fail(backend.code, backend.detail);
    return Result<std::unique_ptr<Source>>::ok(Source::fromBackend(std::move(*backend.value)));
}

int Source::reopenIndependentFd() const {
    return mBackend ? mBackend->reopenIndependentFd() : -1;
}

int Source::sensorOrientationDeg() const { return mBackend->sensorOrientationDeg(); }

std::string Source::orientationWarning() const { return mBackend->orientationWarning(); }

size_t Source::frameCount() const { return mBackend->frameCount(); }

FrameInfo Source::frameInfo(size_t i) const { return mBackend->frameInfo(i); }

NoiseProfile Source::noiseProfile(size_t i) const { return mBackend->noiseProfile(i); }

bool Source::ioStats(DngIoStats& out) const { return mBackend->ioStats(out); }

Result<std::vector<uint16_t>> Source::readFrame(size_t i) { return mBackend->readFrame(i); }

Result<AudioInfo> Source::audioInfo() const { return mBackend->audioInfo(); }

Result<std::vector<int16_t>> Source::readAudio() { return mBackend->readAudio(); }

const RawMeta& Source::rawMeta() const { return mBackend->rawMeta(); }

const ContainerIdentity& Source::containerIdentity() const { return mBackend->containerIdentity(); }

} // namespace rawedit
