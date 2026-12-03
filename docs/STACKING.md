# Ritimcraw — RAW stacking / "Clean frame" (WP 10.1–10.3)

Plan: `FEATURE_EXPANSION_PLAN.md` F10, D13. Kotlin paths are relative to
`app/src/main/java/com/ritim/ritimcraw/`.

## 1. Core (WP 10.1, 10.2)

`core/include/rawedit/Stack.h`, `core/src/Stack.cpp`. The block matching is
shared with temporal NR (`core/include/rawedit/BlockMatch.h`). Runs on the CPU
with NEON + `parallelForRows`.

`stackCfa` merges N frames around a reference into one cleaner 16-bit CFA frame:

1. **Window**: `[ref − N/2, ref − N/2 + N)`, shifted to fit the clip.
   - Frames more than 1/3 EV from the reference are rejected
     (exposure = exposureNs × ISO). Frames with unknown exposure are kept.
   - Kept frames are gain-matched to the reference.
   - Frames that fail to decode or have a different size/CFA are rejected. Only a
     failure of the reference itself is fatal.
2. **Planes**: four half-resolution CFA planes, normalised with each frame's own
   black and white levels.
3. **Alignment** on the green proxy:
   - Pyramid of up to 4 levels, 16 px tiles, ±4 search.
   - SAD on the coarse levels; SSD + sub-pixel parabola on the finest.
   - Noise-band ties go to the predicted vector.
   - Forward/backward consistency check, then a bilinear vector field.
4. **Merge** per plane pixel:
   - `w = exp(−max(0, dm² − s²) / (2·robustness·s²))`, where `dm` is the **3×3
     same-plane mean of d** (`d = x − ref`) and `s² = 2σ²/m`. σ² comes from the
     reference noise profile (fallback 0.6 % of range).
   - w = 0 in F/B-inconsistent tiles, for samples warped outside the frame, and for
     clipped samples.
5. **Output**: black 0, white 65535. Pixels whose reference sample is clipped keep
   the reference value.
6. **Noise profile**: the reference profile divided by `N_eff = mean(1 + Σw)`.

- **Memory**: about **190 MB peak at 12 MP** (24 + 96 + 12 + 24 + 34 MB). Frames are
  decoded one at a time.
- Cancel is polled between frames and between stages.
- **ISO** comes from the MCRAW per-frame metadata key `"iso"` (`core/src/Source.cpp`;
  out-of-range or non-numeric values are ignored). Whether real MCRAW files carry
  this key is **unverified**. Without it, ISO = 1 and only the exposure time gates
  the window.

## 2. DNG output and UI (WP 10.3)

- `writeStackDng` (`Stack.h` → `core/.../DngWriter.h`) writes a 16-bit CFA DNG:
  - `ImageDescription "Ritimcraw stack: N frames (M used)"`;
  - NoiseProfile from the merged profile;
  - colour matrices, AsShotNeutral, orientation, ActiveArea and CFA pattern as in
    a single-frame export;
  - BlackLevel 0 / WhiteLevel 65535;
  - an active DCP, embedded only when its policy allows (`DCP.md`).
  - **No DefaultCrop** tag is written.
- `export/StackDngExporter.kt`: `StackDngSettings(frameCount = 8, robustness = 1.0)`,
  persisted on the export job (`ExportJob.stack`). After the run, the report holds
  the used/rejected counts and the rejected frame indices.
- Output name: **`<clip>-stack.dng`** (`AppNav`, `ExportQueue.displayOutputName`).
- `ui/editor/CleanFrameSheet.kt`, opened from the editor's frame tools or the
  photo export sheet:
  - frame count 4 / 8 / 16;
  - ghost-protection slider p ∈ [0, 1] → robustness **`4^(1 − 2p)`**: p = 0.5 →
    1.0 (core default), p = 1 → 0.25 (strongest ghost rejection), p = 0 → 4.0;
  - then the job state: progress, cancel, report.
  - There is no ML control here on purpose: the output is RAW, and the merge
    itself is the noise reduction.

## 3. Limits

- Output is a DNG only. A developed or Ultra HDR stacked output is not part of
  WP 10.3.
- CPU only; on large sensors and 16 frames it takes seconds and needs the memory
  above.
- Motion in the scene is handled only by weight rejection. Fast motion falls back
  towards the reference (less noise reduction there, no ghosting).

## 4. Verify on device

- [ ] 8-frame stack of a static scene: visible noise drop. NoiseProfile is lower by
      about N_eff.
- [ ] Handheld clip: alignment holds, with no double edges.
- [ ] Moving subject: the ghost slider at p = 1 shows no ghosts; at p = 0 it is
      smoother but may ghost.
- [ ] Clip whose exposure changes mid-window: the frames are rejected and the
      report lists them. Check whether the device's MCRAW carries `"iso"`.
- [ ] 12 MP / 16 frames: peak memory, time, cancel mid-run. The DNG opens in a
      desktop RAW developer with the expected crop (no DefaultCrop).
