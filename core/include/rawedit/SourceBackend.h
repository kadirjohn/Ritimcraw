// rawedit::SourceBackend — abstract backend interface behind rawedit::Source
// plus the DNG/CinemaDNG sequence backend (feature-expansion WP 7.1).
//
// Source delegates every query/read to a SourceBackend instance:
//  - McrawBackend (internal to Source.cpp) wraps the vendored motioncam-decoder
//    with zero behavior change for MCRAW clips.
//  - DngSequenceBackend (DngSequenceBackend.cpp) serves a sequence of DNG CFA
//    frames via FrameFileProvider + DngFrameReader.
//
// WP 7.2 plugged the full DngReader (probeDng / readDngCfa / Lj92,
// rawedit/DngReader.h) into DngSequenceBackend through the DngFrameReader
// seam below (createDngFrameReader, the default).

#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

#include <rawedit/Result.h>
#include <rawedit/Source.h>

namespace rawedit {

class SourceBackend {
public:
    virtual ~SourceBackend() = default;

    virtual int reopenIndependentFd() const = 0;
    virtual size_t frameCount() const = 0;
    virtual FrameInfo frameInfo(size_t i) const = 0;
    virtual int sensorOrientationDeg() const = 0;
    virtual std::string orientationWarning() const = 0;
    virtual Result<std::vector<uint16_t>> readFrame(size_t i) = 0;
    virtual Result<AudioInfo> audioInfo() const = 0;
    virtual Result<std::vector<int16_t>> readAudio() = 0;
    virtual const RawMeta& rawMeta() const = 0;
    virtual const ContainerIdentity& containerIdentity() const = 0;
    virtual NoiseProfile noiseProfile(size_t i) const = 0;
};

// Metadata and geometry returned by probing one DNG frame.
// Filled from DngReader's probeDng (WP 7.2).
struct DngProbedFrame {
    FrameInfo frameInfo;
    RawMeta rawMeta;
    ContainerIdentity identity;
    NoiseProfile noiseProfile;
    int sensorOrientationDeg = 0;
};

// Frame-level DNG reader hook consumed by DngSequenceBackend.
// Implementations read from an open POSIX fd (never closing it; ownership
// stays with DngSequenceBackend).
struct DngFrameReader {
    virtual ~DngFrameReader() = default;
    virtual Result<DngProbedFrame> probe(int fd) = 0;
    virtual Result<std::vector<uint16_t>> readCfa(int fd) = 0;
};

// The DngReader-backed frame reader (WP 7.2: CFA, Compression 1 and 7,
// strips/tiles, 8..16 bit; defined in DngReader.cpp).
std::unique_ptr<DngFrameReader> createDngFrameReader();

// SourceBackend for a DNG/CinemaDNG frame sequence.
class DngSequenceBackend final : public SourceBackend {
public:
    // Opens and probes the first readable frame in the sequence.
    // When `reader` is null, createDngFrameReader() is used.
    static Result<std::unique_ptr<DngSequenceBackend>> open(
        std::unique_ptr<FrameFileProvider> provider,
        const DngSequenceSpec& spec,
        std::unique_ptr<DngFrameReader> reader = nullptr);

    ~DngSequenceBackend() override = default;

    int reopenIndependentFd() const override;
    size_t frameCount() const override;
    FrameInfo frameInfo(size_t i) const override;
    int sensorOrientationDeg() const override;
    std::string orientationWarning() const override;
    Result<std::vector<uint16_t>> readFrame(size_t i) override;
    Result<AudioInfo> audioInfo() const override;
    Result<std::vector<int16_t>> readAudio() override;
    const RawMeta& rawMeta() const override;
    const ContainerIdentity& containerIdentity() const override;
    NoiseProfile noiseProfile(size_t i) const override;

private:
    DngSequenceBackend() = default;

    Result<std::vector<uint16_t>> decodeCheckedFd(int fd);

    std::unique_ptr<FrameFileProvider> provider_;
    std::unique_ptr<DngFrameReader> reader_;
    double fps_ = 24.0;
    GapPolicy gaps_ = GapPolicy::Hold;
    std::vector<int32_t> slotToFile_;

    FrameInfo baseFrameInfo_{};
    RawMeta rawMeta_{};
    ContainerIdentity identity_{};
    NoiseProfile noiseProfile_{};
    int sensorOrientationDeg_ = 0;
};

} // namespace rawedit
