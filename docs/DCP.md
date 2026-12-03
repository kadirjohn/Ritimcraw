# Ritimcraw — DCP camera profiles (WP 6.1, 6.3–6.5)

Plan: `FEATURE_EXPANSION_PLAN.md` Faz 6, D8. Kotlin paths are relative to
`app/src/main/java/com/ritim/ritimcraw/`.

## 1. Core (WP 6.1, 6.3)

`core/include/rawedit/Dcp.h`, `core/src/Dcp.cpp`

- **Parse.** `.dcp` files (IIRC header, one IFD) and the colour tags of DNG IFD0
  both parse into `DcpProfile`. The minimal TIFF IFD reader is shared with the
  DNG input path (`DNG_SEQUENCE.md`).
- **Solve.** `solveDcp` turns a white point (AsShotNeutral, xy, or temp/tint) into
  camera RGB → XYZ D50 (white balance included), a weighted HueSatMap, an optional
  LookTable and ToneCurve, and the exposure gain.
  - The solve follows the reference DNG SDK 1.7.1:
    - Robertson isotherms;
    - 2- and 3-illuminant weights;
    - `NeutralToXY`: 30 passes, 1e-7 stop, averaged when it oscillates;
    - ForwardMatrix, with a Bradford fallback.
  - All solve math is double precision.
- **Processing order (D8, scene-referred):**
  camera → ProPhoto linear → HueSatMap → × exposure gain → [LookTable] →
  [ToneCurve] → ProPhoto → XYZ D50 → Bradford D50→D65 → working gamut.
- **CPU develop (WP 6.3)**:
  - `Grade::dcp` (`Develop.h`) replaces develop stages 5–6 (WB divide and camera
    matrix). `nullptr` = the old camera-matrix path, bit-identical.
  - Highlight reconstruction still runs in camera RGB, before the DCP.
  - While a DCP is active, the user temp/tint (stages 16–17) are **skipped**.
    Instead, the grade's white goes into the solve as `WhiteSpec::TempTint`.
    Grade tint is negated: Grade + = green, DNG + = magenta.
  - `DcpRenderCache`: a small thread-safe LRU keyed by (profile, white, options).
    Temperature is rounded to 1 K, tint to 0.1, neutral/xy to 1e-6.
- **Known deviations from the SDK** (kept on purpose):
  - The HueSatMap keeps V > 1 (scene-referred).
  - sRGB-encoded V uses the exact curve, not a table.
  - The ToneCurve input is clamped to [0, 1].
- **Not applied:** RGBTables, ProfileGainTableMap(2), and HDR-range profiles. They
  are flagged in `unsupported` and the sheet shows a warning. They never cause a
  parse failure.

## 2. GPU develop (WP 6.4)

- The `DCP_BLOCK` shader is in `engine/GlesShaderSources.kt`. Uploads are in
  `app/src/main/cpp/gles/GpuDevelopPipeline.cpp`.
- HSV tables use an RGBA16F 3D texture. Its width is `hueDiv + 1`: the hue-0
  column is copied at the end, so trilinear sampling crosses the hue wrap with no
  special wrap mode. Samples are taken at texel centres.
- The tone LUT uses an R32F texture read with `texelFetch`.
- The constants live once in `Dcp.h` and are locked by `DcpShaderTest`.
- Parity: the `dcpParity` case (`engine/DcpParity.kt`, `jni_dcp.cpp`), also part of
  the GPU parity suite (WP 13.1).

## 3. Store, selection, UI (WP 6.5)

- `data/CameraProfileStore.kt` stores profiles at
  `files/profiles/dcp/<sha256>.dcp` + `index.json`.
  - Files are content-addressed, so re-importing the same profile deduplicates.
  - Writes are atomic.
  - The native `parseDcp` validates a file before it is stored.
- `data/grade2/InputProfileSpec.kt` = `ClipGradeV2.inputProfile`:
  `{id, look, tone, exposureOffset}`. A `null` value means "Embedded (camera)" and
  writes no key.
- `app/src/main/cpp/gles/DcpRegistry.h`: process-wide parsed profiles.
  - A profile crosses JNI as a 1-based handle (0 = none) plus option bits: look,
    tone, exposure offset.
  - Handles are never reused.
- `ui/editor/CameraProfileSheet.kt`: a profile row above the Light tab, plus a
  sheet to pick, import, delete and toggle options. Unsupported features are
  listed in the sheet.
- DNG export (`export/DngExporter.kt`, `CinemaDngExporter.kt`,
  `core/.../DngWriter.h`): the selected profile is embedded only when its
  `ProfileEmbedPolicy` allows it (0–2). Policy 3 = never embedded.

## 4. Limits

- **WP 6.2 (DNG SDK golden tool) is not in the code.** There is no
  `tools/dng-sdk-golden/` and no `core/tests/fixtures/dcp-golden/`. The solver is
  tested against synthetic fixtures and closed-form values
  (`core/tests/test_dcp.cpp`, `DcpFixtureWriter.h`), not against SDK output. The
  plan's ≤ 1e-5 SDK comparison is still open.
- RAW sources only (MCRAW, DNG). A DCP acts on camera RGB, so encoded video
  clips never use it.

## 5. Verify on device

- [ ] Import a real camera `.dcp`. The sheet lists its name and any unsupported
      features.
- [ ] With "Embedded (camera)", the output is byte-identical to before.
- [ ] Preview (GPU) vs export (CPU) with a DCP: `dcpParity` passes, and a real clip
      looks the same.
- [ ] Look and tone toggles and exposure offset change the image as expected.
      Temp/tint sliders move the DCP white.
- [ ] DNG export with policy 0–2 embeds the profile; policy 3 does not.
