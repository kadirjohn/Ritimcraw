# Ritimcraw — ML noise reduction (WP 11.1–11.3)

Plan: `FEATURE_EXPANSION_PLAN.md` F7, D12. Kotlin paths are relative to
`app/src/main/java/com/ritim/ritimcraw/`.

## 1. Runtime (WP 11.1)

- **LiteRT 2.4.1** prebuilt, arm64 only (`third_party/litert/`, Apache-2.0; see
  `BUILD_INFO.txt`). Only the C API is used.
- `libLiteRt.so` is loaded with **`dlopen` on first ML use**, so the app never
  loads it unless ML runs. A missing or broken runtime is an `Unsupported`
  failure, not a crash. The runtime calls are compiled only when
  `RITIM_HAVE_LITERT=1`.
- `app/src/main/cpp/ml/MlDenoiser.{h,cpp}`:
  - One compiled model: 1×256×256×3 float RGB residual denoiser, trained on sRGB
    0–1.
  - Backend: **GPU → CPU**. The GPU accelerator is tried first; if compilation
    fails or no op lands on the GPU, it falls back to the CPU (XNNPACK).
    `activeBackend()` and `delegatedOps()` are recorded in the report.
  - Not thread-safe; one denoise at a time per instance.
- `core/include/rawedit/MlTiling.h` (desktop-tested with an identity model):
  - Even tile layout with overlap and raised-cosine blending.
  - sRGB-domain residual: `d = sRGBdec(x' + strength·r) − sRGBdec(x')`, then
    `out = lin + a(m)·d`.
  - `a` fades to 0 over scene values 0.9–1.0, so HDR highlights above 1 are left
    untouched.
  - Strength 0 returns the input exactly.

## 2. Model package and catalogue (WP 11.2)

- `ml/MlModelCatalog.kt`: a fixed list compiled into the app. Today it has one
  entry, `nafnet-sidd-w32-v1` (MIT).
  - Package URL: `github.com/<UPDATE_REPO>/releases/download/ml-models/<id>.rmlp`.
  - The package **sha256 and size are pinned** in the catalogue.
  - **The pin is still a placeholder** (`PENDING_SHA256` = 64 zeros, size 0), so
    `published == false` and a download fails cleanly. The owner must publish the
    asset and fill in the pin.
- The `ml-models` release **must not be marked "latest"**: the STABLE update check
  reads the latest release for `update.json`. Create it once, before the next app
  release. The PRERELEASE channel has a further catch; see `UPDATES.md` §5.
- `.rmlp` = zip with `model.tflite` + `manifest.json` (`ml/MlModelManifest.kt`):
  id, sha256 of the model, input `[1,256,256,3]`, float16/32, domain `srgb-0-1`,
  recommended strength.
- `ml/MlModelStore.kt`: `files/ml/<id>/`.
  - Only the two known zip entries are read.
  - The manifest id and the model sha256 are checked.
  - The package is unpacked into a staging directory and swapped in only when
    every check passes.
- `ml/MlModelController.kt` and `ui/settings/AiModelsScreen.kt` (Settings →
  AI models): download, delete, status.

## 3. Use points (WP 11.3)

| Where | What |
| --- | --- |
| Photo export sheet | JPEG and Ultra HDR only (developed working frame). Not for PNG, DNG or stack. |
| Video export sheet ("Quality mode: ML noise reduction (slow)") | Timeline export only. Off by default. Optional "selected clip only". |
| Light mode "ML preview" (`ml/MlPreview.kt`, `ui/timeline/MlPreviewSheet.kt`) | One-shot, not live: a centred 512² crop of the playhead frame at full resolution, before and after |
| Clean frame sheet | No control; a note explains that the stack is RAW |

- Job snapshot: `MlDenoiseSettings(strength = 0.7 default, modelId, clipIds?)` on
  `ExportJob.mlDenoise`. A null value = off, and the export is byte-identical to
  before. Shared preferences: `ml/MlDenoisePrefs.kt`.
- Video: `MlDenoiseStage` (`ml/MlDenoise.kt`) is a POST_CLIP render stage, placed
  **first** in POST_CLIP for the selected clips, for that run only.
  - **Film grain**: a **clip** film (with its grain) runs on the working frame
    **before** POST_CLIP, so in video the ML stage **smooths clip-film grain**.
    The project film runs later, in the project stage, and is not affected. On
    stills and the ML preview, the project film's grain lands after the denoise.
    Which order is right for clip films is an **open decision**.
- **A video ML failure does not fail the export.** If there is no model, no
  runtime or a refused frame, the stage stops for the rest of the run (so the
  output never flickers between denoised and raw frames). The frames render
  unchanged, and the report says why. A **still** job is different: if ML cannot
  start or a denoise fails, the job fails, with a recovery hint ("turn off ML
  noise reduction…"). The ML runs on the working frame, so the SDR and HDR
  renditions get the same denoised pixels.
- Timing: ML time is reported as the `ml` export stage, carved out of `develop`
  (WP 13.2).

## 4. Limits

- No published model yet (placeholder pin). There is no live ML preview during
  playback.
- arm64 only. GPU coverage depends on the device; the CPU fallback is slow at
  4K.
- The model is trained on sRGB 0–1. Scene values above 1 pass through unchanged.

## 5. Verify on device

- [ ] Publish the model asset, fill in the pin, then test download, install and
      a corrupted-download rejection.
- [ ] Backend in the export report: GPU and the number of delegated ops; on a
      device without GPU support, the CPU fallback.
- [ ] Video quality mode on one clip ("selected clip only"): only that clip is
      denoised; time per frame.
- [ ] Clip with a clip film + grain: judge whether smoothing the grain is
      acceptable (decides the open order question).
- [ ] Delete the model after queueing a job: the export still finishes and the
      report says ML did not run.
