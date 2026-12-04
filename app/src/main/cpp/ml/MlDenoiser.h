// ML noise reduction on LiteRT (feature-expansion WP 11.1, F7, plan D12).
//
// One compiled model (a 1x256x256x3 float RGB residual denoiser trained on
// sRGB 0-1, delivered later by the WP 11.2 model package) run tile by tile
// over a scene-linear RGB float image. The tiling, raised-cosine blend and
// sRGB-domain transform live in core (rawedit/MlTiling.h) so they are tested
// on the desktop with an identity model; this class only adds the runtime.
//
// Runtime: LiteRT 2.4.1 C API (third_party/litert). libLiteRt.so is opened
// with dlopen on the first create(), so the app never loads it unless ML is
// used and a missing or broken runtime is an honest Unsupported failure, not
// a crash at System.loadLibrary. The build compiles the runtime calls only
// when RITIM_HAVE_LITERT is 1 (CMake sets it when third_party/litert is
// present); otherwise create() always fails with Unsupported.
//
// Backend chain: MlBackend::Gpu tries the GPU accelerator (libLiteRt's own
// probe loads libLiteRtClGlAccelerator.so) and falls back to the CPU
// (XNNPACK) when compilation fails or no op lands on the GPU; MlBackend::Cpu
// goes straight to the CPU. activeBackend() and delegatedOps() say what was
// actually used, for the export report.
//
// Not thread-safe: one denoise at a time per instance.
#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

#include <rawedit/MlTiling.h>
#include <rawedit/Result.h>

namespace rc {

enum class MlBackend { Gpu, Cpu };

struct MlModelInfo {
    int tileW = 256, tileH = 256;
    bool fp16 = true;                     // weights/activations the model was exported for (report only)
    std::string domain = "srgb-0-1";      // the only domain WP 11.1 accepts
};

using ProgressFn = rawedit::MlProgressFn;

class MlDenoiser {
public:
    // model/size: the .tflite bytes (copied; the caller may free them).
    static rawedit::Result<std::unique_ptr<MlDenoiser>> create(const uint8_t* model, size_t size,
                                                               MlBackend backend,
                                                               const MlModelInfo& info);

    // Scene-linear RGB float (working gamut), w * h interleaved; out the same
    // size, not aliasing the input. Tile 256, overlap 32, raised-cosine blend.
    rawedit::Result<void> denoise(const float* rgbLinear, int w, int h, float strength, float* out,
                                  const ProgressFn& progress);

    MlBackend activeBackend() const { return backend_; }
    // Ops placed on the active backend's accelerator (GPU, or XNNPACK on the
    // CPU) and ops in the graph, from LiteRT's delegation metrics; -1 = unknown.
    int delegatedOps() const { return delegatedOps_; }
    int totalOps() const { return totalOps_; }
    const MlModelInfo& info() const { return info_; }

    ~MlDenoiser();
    MlDenoiser(const MlDenoiser&) = delete;
    MlDenoiser& operator=(const MlDenoiser&) = delete;

private:
    struct Runtime;   // LiteRT handles (opaque here so the header needs no LiteRT include)
    MlDenoiser() = default;
    bool runTile(const float* in, float* out, int tw, int th);

    std::vector<uint8_t> model_;   // LiteRT requires the buffer to outlive the model
    MlModelInfo info_;
    MlBackend backend_ = MlBackend::Cpu;
    int delegatedOps_ = -1;
    int totalOps_ = -1;
    std::unique_ptr<Runtime> rt_;
};

const char* mlBackendName(MlBackend b);

} // namespace rc
