# Ritimcraw — Layered render (WP 1.1–1.5, 3.1–3.3, 13.1–13.3)

Plan: `FEATURE_EXPANSION_PLAN.md` §3.2, D2–D5. This file describes what the code
does. Kotlin paths are relative to `app/src/main/java/com/ritim/ritimcraw/`.

## 1. Two render paths

`RenderPathSelector.select(project)` (`data/timeline/TimelineRenderPlan.kt`) is a
pure function of the project. It returns **LAYERED** when any of these is true,
otherwise **LEGACY**:

| Trigger | Since |
| --- | --- |
| More than one visible VIDEO track holds a clip | WP 1.1 |
| Video solo hides the one visible layer | WP 1.1 |
| A rendered clip's time map uses `frameInterp = BLEND` | WP 4.1 |
| `project.transitions` is not empty | WP 2.1 |
| A visible TEXT track holds a drawable title clip | WP 5.1 |
| A rendered clip has non-default `compositing` (opacity < 1 or a non-normal blend) | WP 3.1 |

LEGACY is the old single-cursor path (`TimelineExportPlan`). Projects that use
none of the features above produce the same bytes as before. Captions alone and
nearest-frame retime stay LEGACY.

## 2. Data flow (export)

```
TimelineRenderPlan (runs of fixed layer structure, TitleSpans)
  └─ LayeredFrameExecutor (export/LayeredFrameExecutor.kt), per output frame:
       for each LayerTrack bottom→top:
         LayerFrameCache hit, or LayerSourceSessions.develop/still → Working16 LayerFrame
         LayerCompositor.upload (skipped if the slot already holds that frame)
         drawLayer / drawTransition / drawBlendPair
       readWorking16 → POST_COMPOSITE → project stage (projectToDisplay / projectToHdr)
       → GraphicsOverStage (titles) → YUV / P010 tail → writer
```

- `TimelineRenderPlan` (WP 1.1): `runs` = stretches of output frames with the same
  layers; `LayerTrack.Clip | Still | Transition`; `FrameSamples` per run.
  Byte-identity rule (locked by test): for every LEGACY project, this plan and
  `TimelineExportPlan` give the same source answer on every frame.
- Compositor (WP 1.2): `app/src/main/cpp/gles/TimelineCompositor.{h,cpp}`,
  shaders in `CompositorShaders.h` and `TransitionShaders.h`, JNI
  `jni_compositor.cpp`, Kotlin wrapper `engine/NativeCompositor.kt` (one owner
  thread). It has its own EGL context and a CPU twin,
  `data/timeline/LayerCompositorRef.kt`.
- Blend (WP 3.1, `data/timeline/ClipCompositing.kt`): NORMAL and ADD run in scene
  linear. MULTIPLY, SCREEN, OVERLAY, SOFT_LIGHT, DIFFERENCE and LUMINOSITY run on
  DI-log codes clamped to 0..1 (`blendSpace "di-log-v1"`). The enum order is the
  native code; never reorder it. Clips with the default value write no wire key.
- Frame cache: `LayerFrameCache`, keyed by **(clipId, source frame)**, not by
  source (two clips on one source carry different grades). Budget
  `min(256 MB, maxMemory / 4)`.
- D5 per frame: when every drawn layer carries a clip film, the project film is
  skipped (display encode only).
- Errors: a layer that fails to open, develop, upload or draw is transparent for
  that frame (logged once per clip). A failed frame (begin/read/stage) is written
  black. The executor never fails the export.
- Decoder budget (WP 3.3, `export/DecoderAllocator.kt`): at export start, the
  peak number of compressed sources in one run is compared with the device
  budget (WP 0.3 profile). If the peak is over budget, sources after the first
  `N` are pinned to a software decoder. `openWithFallback` retries on the
  software decoder after `ERROR_INSUFFICIENT_RESOURCE`. MCRAW never counts.
- Graphics over (WP 1.5): `core/include/rawedit/GraphicsOver.h`,
  `export/NativeGraphicsOverStage.kt`. Sprites are drawn after the output
  transform, in display light, with graphics white at BT.2408 (203 nits). It is
  created only when the plan has titles. See `TITLES.md`.

## 3. Preview

`engine/LayeredPreviewExecutor.kt` runs the **same** `LayeredFrameExecutor` on a
canvas scaled to the preview tier. It uses its own thread,
`ritimcraw-layered-preview`, and keeps at most two executors and two
compositors.

- `PreviewSessionPool`: LRU pool of open sessions. Capacity is the decoder budget
  + 1 (3 without a profile). Pinned sessions are never closed; an open is
  refused instead (that layer is transparent for the frame).
- `PreviewPreRoll`: opens and warms the next run's sessions before the playhead
  reaches it.
- `LayeredTierPolicy`: decode cost is ENCODED = 1, MCRAW = 2, STILL = 0; blend
  pairs and transitions count both sides. While playing: cost ≤ budget → 960 px;
  ≤ 2× budget → 640 px; above that → 640 px at every second frame. Paused frames
  use the full tier.

## 4. Measurement

- **Stage timings (WP 13.2)**, `export/ExportStageClock.kt`: per-export totals for
  develop, ml, upload, composite, readback, project, graphics, geometry, yuv and
  encode. ML time is carved out of develop. The totals are saved on
  `ExportReport.stageTimings` and shown in the Exports screen. Systrace sections
  (`ritim:*`) are emitted only when tracing was enabled at export start.
- **GPU parity suite (WP 13.1)**, `engine/GpuParitySuite.kt`, runs from the
  Device report screen. Cases: `compositorParity` and `transitionParity`
  (Working16, max |diff| ≤ 2 LSB) and `dcpParity` (8-bit export codes).
- **Zero copy (WP 13.3)**: deferred. Layers still go through a CPU upload and a
  `glReadPixels` readback. Start this work only if device stage timings show
  upload + readback above 30 % of the frame budget.

## 5. Limits

- At most 4 video tracks (`TimelineTracks.MAX_VIDEO_TRACKS`). Track index
  ascending = bottom to top.
- Layers are composited on the GPU, but develop and project stages still use CPU
  buffers (one upload per layer and one readback per frame).
- The compositor, preview executor and stage clock are single-threaded by
  contract.

## 6. Verify on device

- [ ] GPU parity suite passes all three cases (Device report).
- [ ] A 2–4 track project exports with no black frames. Read the stage timings and
      note the upload + readback share (this decides WP 13.3).
- [ ] Each blend mode and opacity value looks the same in preview and in export.
- [ ] Layered preview playback: the tier steps down under load and there is no
      hitch at run boundaries (pre-roll).
- [ ] Decoder over-subscription: a software decoder takes over and the stage log
      says so.
- [ ] A LEGACY project (one track, no new features) exports byte-identical to
      before.
