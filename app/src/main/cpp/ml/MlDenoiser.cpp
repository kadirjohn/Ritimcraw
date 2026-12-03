// ML noise reduction on LiteRT (WP 11.1). See MlDenoiser.h.

#include "MlDenoiser.h"

#include <cstring>
#include <utility>

#if RITIM_HAVE_LITERT
#include <android/log.h>
#include <dlfcn.h>

#include <mutex>

#include "litert/c/litert_common.h"
#include "litert/c/litert_compiled_model.h"
#include "litert/c/litert_environment.h"
#include "litert/c/litert_model.h"
#include "litert/c/litert_options.h"
#include "litert/c/litert_tensor_buffer.h"
#include "litert/c/litert_tensor_buffer_requirements.h"
#endif

using rawedit::ErrorCode;
using rawedit::Result;

namespace rc {

const char* mlBackendName(MlBackend b) { return b == MlBackend::Gpu ? "gpu" : "cpu"; }

#if RITIM_HAVE_LITERT

namespace {

#define RC_ML_LOG(...) __android_log_print(ANDROID_LOG_INFO, "ritim-ml", __VA_ARGS__)

// Every LiteRT C entry point this file calls, resolved from libLiteRt.so with
// dlsym; the pointer types come from the vendored headers' prototypes.
#define RC_LITERT_FNS(X)                                                                          \
    X(LiteRtCreateEnvironment) X(LiteRtDestroyEnvironment) X(LiteRtCreateModelFromBuffer)         \
    X(LiteRtDestroyModel) X(LiteRtGetNumModelSignatures) X(LiteRtGetModelSignature)               \
    X(LiteRtGetSignatureInputTensorByIndex) X(LiteRtGetSignatureOutputTensorByIndex)              \
    X(LiteRtGetRankedTensorType) X(LiteRtCreateOptions) X(LiteRtDestroyOptions)                   \
    X(LiteRtSetOptionsHardwareAccelerators) X(LiteRtCreateCompiledModel)                          \
    X(LiteRtDestroyCompiledModel) X(LiteRtGetCompiledModelInputBufferRequirements)                \
    X(LiteRtGetCompiledModelOutputBufferRequirements)                                             \
    X(LiteRtCreateManagedTensorBufferFromRequirements) X(LiteRtDestroyTensorBuffer)               \
    X(LiteRtGetTensorBufferPackedSize) X(LiteRtLockTensorBuffer) X(LiteRtUnlockTensorBuffer)      \
    X(LiteRtRunCompiledModel) X(LiteRtCompiledModelGetDelegationMetrics)                          \
    X(LiteRtGetDelegationMetricsTotalNodeCount) X(LiteRtGetNumDelegationMetricsAccelerators)      \
    X(LiteRtGetDelegationMetricsAccelerator) X(LiteRtGetAcceleratorDelegationMetricsHardwareType) \
    X(LiteRtGetAcceleratorDelegationMetricsDelegatedNodeCount)

struct LiteRtApi {
#define RC_FIELD(name) decltype(&::name) name = nullptr;
    RC_LITERT_FNS(RC_FIELD)
#undef RC_FIELD
};

// Opened once per process and never closed (the runtime registers its
// accelerators globally). nullptr + a reason when unavailable.
const LiteRtApi* liteRtApi(std::string* why) {
    static std::once_flag once;
    static LiteRtApi api;
    static bool ok = false;
    static std::string error;
    std::call_once(once, [] {
        void* h = dlopen("libLiteRt.so", RTLD_NOW | RTLD_LOCAL);
        if (!h) {
            const char* e = dlerror();
            error = std::string("dlopen libLiteRt.so: ") + (e ? e : "unknown");
            return;
        }
#define RC_RESOLVE(name)                                                         \
    api.name = reinterpret_cast<decltype(&::name)>(dlsym(h, #name));             \
    if (!api.name) {                                                             \
        error = "libLiteRt.so lacks " #name;                                     \
        return;                                                                  \
    }
        RC_LITERT_FNS(RC_RESOLVE)
#undef RC_RESOLVE
        ok = true;
    });
    if (!ok) {
        if (why) *why = error;
        return nullptr;
    }
    return &api;
}

bool isTile(const LiteRtRankedTensorType& t, int tw, int th) {
    return t.element_type == kLiteRtElementTypeFloat32 && t.layout.rank == 4 &&
           t.layout.dimensions[0] == 1 && t.layout.dimensions[1] == th &&
           t.layout.dimensions[2] == tw && t.layout.dimensions[3] == 3;
}

} // namespace

struct MlDenoiser::Runtime {
    const LiteRtApi* api = nullptr;
    LiteRtEnvironment env = nullptr;
    LiteRtModel model = nullptr;
    LiteRtCompiledModel compiled = nullptr;
    LiteRtTensorBuffer in = nullptr;
    LiteRtTensorBuffer out = nullptr;
    LiteRtRankedTensorType inType{};
    LiteRtRankedTensorType outType{};

    void releaseCompiled() {
        if (in) api->LiteRtDestroyTensorBuffer(in);
        if (out) api->LiteRtDestroyTensorBuffer(out);
        if (compiled) api->LiteRtDestroyCompiledModel(compiled);
        in = out = nullptr;
        compiled = nullptr;
    }
    ~Runtime() {
        if (!api) return;
        releaseCompiled();
        if (model) api->LiteRtDestroyModel(model);
        if (env) api->LiteRtDestroyEnvironment(env);
    }

    // Compiles for `accel` and allocates the tile buffers; false + why.
    bool compile(LiteRtHwAcceleratorSet accel, size_t tileBytes, std::string* why) {
        releaseCompiled();
        LiteRtOptions opts = nullptr;
        if (api->LiteRtCreateOptions(&opts) != kLiteRtStatusOk) {
            *why = "LiteRtCreateOptions failed";
            return false;
        }
        LiteRtStatus st = api->LiteRtSetOptionsHardwareAccelerators(opts, accel);
        if (st == kLiteRtStatusOk) st = api->LiteRtCreateCompiledModel(env, model, opts, &compiled);
        api->LiteRtDestroyOptions(opts);
        if (st != kLiteRtStatusOk) {
            compiled = nullptr;
            *why = "LiteRtCreateCompiledModel failed (status " + std::to_string(st) + ")";
            return false;
        }
        LiteRtTensorBufferRequirements rin = nullptr, rout = nullptr;
        if (api->LiteRtGetCompiledModelInputBufferRequirements(compiled, 0, 0, &rin) != kLiteRtStatusOk ||
            api->LiteRtGetCompiledModelOutputBufferRequirements(compiled, 0, 0, &rout) != kLiteRtStatusOk ||
            api->LiteRtCreateManagedTensorBufferFromRequirements(env, &inType, rin, &in) != kLiteRtStatusOk ||
            api->LiteRtCreateManagedTensorBufferFromRequirements(env, &outType, rout, &out) != kLiteRtStatusOk) {
            *why = "tensor buffer allocation failed";
            releaseCompiled();
            return false;
        }
        size_t inBytes = 0, outBytes = 0;
        api->LiteRtGetTensorBufferPackedSize(in, &inBytes);
        api->LiteRtGetTensorBufferPackedSize(out, &outBytes);
        if (inBytes != tileBytes || outBytes != tileBytes) {
            *why = "tensor buffer size mismatch";
            releaseCompiled();
            return false;
        }
        return true;
    }

    // Ops in the graph and ops delegated to an accelerator of `hw`; -1 unknown.
    std::pair<int, int> opCounts(LiteRtHwAcceleratorSet hw) const {
        LiteRtDelegationMetricsConst m = nullptr;
        if (api->LiteRtCompiledModelGetDelegationMetrics(compiled, &m) != kLiteRtStatusOk || !m) {
            return {-1, -1};
        }
        int total = -1;
        api->LiteRtGetDelegationMetricsTotalNodeCount(m, &total);
        LiteRtParamIndex n = 0;
        if (api->LiteRtGetNumDelegationMetricsAccelerators(m, &n) != kLiteRtStatusOk) return {total, -1};
        int delegated = 0;
        for (LiteRtParamIndex i = 0; i < n; ++i) {
            LiteRtAcceleratorDelegationMetricsConst a = nullptr;
            LiteRtHwAcceleratorSet type = kLiteRtHwAcceleratorNone;
            int count = 0;
            if (api->LiteRtGetDelegationMetricsAccelerator(m, i, &a) != kLiteRtStatusOk || !a) continue;
            if (api->LiteRtGetAcceleratorDelegationMetricsHardwareType(a, &type) != kLiteRtStatusOk) continue;
            if ((type & hw) == 0) continue;
            if (api->LiteRtGetAcceleratorDelegationMetricsDelegatedNodeCount(a, &count) == kLiteRtStatusOk) {
                delegated += count;
            }
        }
        return {total, delegated};
    }

    bool run(const float* tin, float* tout, size_t bytes) {
        void* p = nullptr;
        if (api->LiteRtLockTensorBuffer(in, &p, kLiteRtTensorBufferLockModeWrite) != kLiteRtStatusOk || !p) {
            return false;
        }
        std::memcpy(p, tin, bytes);
        api->LiteRtUnlockTensorBuffer(in);
        LiteRtTensorBuffer ins[1] = {in};
        LiteRtTensorBuffer outs[1] = {out};
        if (api->LiteRtRunCompiledModel(compiled, 0, 1, ins, 1, outs) != kLiteRtStatusOk) return false;
        p = nullptr;
        if (api->LiteRtLockTensorBuffer(out, &p, kLiteRtTensorBufferLockModeRead) != kLiteRtStatusOk || !p) {
            return false;
        }
        std::memcpy(tout, p, bytes);
        api->LiteRtUnlockTensorBuffer(out);
        return true;
    }
};

MlDenoiser::~MlDenoiser() = default;

Result<std::unique_ptr<MlDenoiser>> MlDenoiser::create(const uint8_t* model, size_t size,
                                                       MlBackend backend, const MlModelInfo& info) {
    using R = Result<std::unique_ptr<MlDenoiser>>;
    if (!model || size == 0) return R::fail(ErrorCode::BadHeader, "ml: empty model");
    if (info.domain != "srgb-0-1") return R::fail(ErrorCode::Unsupported, "ml: domain " + info.domain);
    if (info.tileW <= 0 || info.tileH <= 0) return R::fail(ErrorCode::Unsupported, "ml: bad tile size");
    std::string why;
    const LiteRtApi* api = liteRtApi(&why);
    if (!api) return R::fail(ErrorCode::Unsupported, "ml: " + why);

    std::unique_ptr<MlDenoiser> d(new MlDenoiser());
    d->model_.assign(model, model + size);
    d->info_ = info;
    d->rt_ = std::make_unique<Runtime>();
    Runtime& rt = *d->rt_;
    rt.api = api;
    if (api->LiteRtCreateEnvironment(0, nullptr, &rt.env) != kLiteRtStatusOk) {
        rt.env = nullptr;
        return R::fail(ErrorCode::Unsupported, "ml: LiteRtCreateEnvironment failed");
    }
    if (api->LiteRtCreateModelFromBuffer(rt.env, d->model_.data(), d->model_.size(), &rt.model) !=
        kLiteRtStatusOk) {
        rt.model = nullptr;
        return R::fail(ErrorCode::BadHeader, "ml: not a LiteRT model");
    }
    LiteRtParamIndex sigs = 0;
    LiteRtSignature sig = nullptr;
    LiteRtTensor tin = nullptr, tout = nullptr;
    if (api->LiteRtGetNumModelSignatures(rt.model, &sigs) != kLiteRtStatusOk || sigs < 1 ||
        api->LiteRtGetModelSignature(rt.model, 0, &sig) != kLiteRtStatusOk ||
        api->LiteRtGetSignatureInputTensorByIndex(sig, 0, &tin) != kLiteRtStatusOk ||
        api->LiteRtGetSignatureOutputTensorByIndex(sig, 0, &tout) != kLiteRtStatusOk ||
        api->LiteRtGetRankedTensorType(tin, &rt.inType) != kLiteRtStatusOk ||
        api->LiteRtGetRankedTensorType(tout, &rt.outType) != kLiteRtStatusOk) {
        return R::fail(ErrorCode::BadHeader, "ml: model has no readable signature");
    }
    if (!isTile(rt.inType, info.tileW, info.tileH) || !isTile(rt.outType, info.tileW, info.tileH)) {
        return R::fail(ErrorCode::Unsupported,
                       "ml: model input/output must be float32 [1," + std::to_string(info.tileH) + "," +
                           std::to_string(info.tileW) + ",3]");
    }
    const size_t tileBytes = static_cast<size_t>(info.tileW) * info.tileH * 3 * sizeof(float);

    // Backend chain: GPU (unsupported ops stay on the CPU) -> CPU only.
    if (backend == MlBackend::Gpu) {
        if (rt.compile(kLiteRtHwAcceleratorGpu | kLiteRtHwAcceleratorCpu, tileBytes, &why)) {
            const auto [total, gpuOps] = rt.opCounts(kLiteRtHwAcceleratorGpu);
            if (gpuOps != 0) {   // > 0, or unknown (-1): keep the GPU compile
                d->backend_ = MlBackend::Gpu;
                d->delegatedOps_ = gpuOps;
                d->totalOps_ = total;
                RC_ML_LOG("backend gpu, %d/%d ops delegated", gpuOps, total);
                return R::ok(std::move(d));
            }
            why = "no op delegated to the GPU";
        }
        RC_ML_LOG("gpu unavailable (%s), falling back to cpu", why.c_str());
    }
    if (!rt.compile(kLiteRtHwAcceleratorCpu, tileBytes, &why)) {
        return R::fail(ErrorCode::Unsupported, "ml: " + why);
    }
    const auto [total, cpuOps] = rt.opCounts(kLiteRtHwAcceleratorCpu);
    d->backend_ = MlBackend::Cpu;
    d->delegatedOps_ = cpuOps;
    d->totalOps_ = total;
    RC_ML_LOG("backend cpu, %d/%d ops delegated", cpuOps, total);
    return R::ok(std::move(d));
}

bool MlDenoiser::runTile(const float* in, float* out, int tw, int th) {
    return rt_ && rt_->compiled &&
           rt_->run(in, out, static_cast<size_t>(tw) * th * 3 * sizeof(float));
}

Result<void> MlDenoiser::denoise(const float* rgbLinear, int w, int h, float strength, float* out,
                                 const ProgressFn& progress) {
    const rawedit::MlTileSpec spec{info_.tileW, info_.tileH, 32};
    const rawedit::MlTileModelFn fn = [this](const float* a, float* b, int tw, int th) {
        return runTile(a, b, tw, th);
    };
    Result<void> r = rawedit::mlDenoiseTiled(rgbLinear, w, h, strength, spec, fn, out, progress);
    if (r.isOk() || backend_ != MlBackend::Gpu || r.code != ErrorCode::IoError) return r;

    // A GPU inference failure mid-run: recompile for the CPU and redo the image once.
    std::string why;
    const size_t tileBytes = static_cast<size_t>(info_.tileW) * info_.tileH * 3 * sizeof(float);
    RC_ML_LOG("gpu inference failed, retrying on cpu");
    if (!rt_->compile(kLiteRtHwAcceleratorCpu, tileBytes, &why)) {
        return Result<void>::fail(ErrorCode::Unsupported, "ml: cpu fallback: " + why);
    }
    const auto [total, cpuOps] = rt_->opCounts(kLiteRtHwAcceleratorCpu);
    backend_ = MlBackend::Cpu;
    delegatedOps_ = cpuOps;
    totalOps_ = total;
    return rawedit::mlDenoiseTiled(rgbLinear, w, h, strength, spec, fn, out, progress);
}

#else  // !RITIM_HAVE_LITERT

struct MlDenoiser::Runtime {};

MlDenoiser::~MlDenoiser() = default;

Result<std::unique_ptr<MlDenoiser>> MlDenoiser::create(const uint8_t*, size_t, MlBackend,
                                                       const MlModelInfo&) {
    return Result<std::unique_ptr<MlDenoiser>>::fail(ErrorCode::Unsupported,
                                                     "ml: LiteRT is not in this build");
}

bool MlDenoiser::runTile(const float*, float*, int, int) { return false; }

Result<void> MlDenoiser::denoise(const float*, int, int, float, float*, const ProgressFn&) {
    return Result<void>::fail(ErrorCode::Unsupported, "ml: LiteRT is not in this build");
}

#endif  // RITIM_HAVE_LITERT

} // namespace rc
