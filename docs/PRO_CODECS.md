# Ritimcraw — ProRes and APV export (WP 8.1–8.4)

Plan: `FEATURE_EXPANSION_PLAN.md` Faz 8, D10. Licences: `LICENSE_INVENTORY.md`
§7.2. Kotlin paths are relative to `app/src/main/java/com/ritim/ritimcraw/`.

## 1. FFmpeg (WP 8.1)

- `third_party/ffmpeg-min/` holds **FFmpeg 8.0.4**, a minimal static
  **LGPL-2.1-or-later** build (no GPL, version3 or nonfree), **arm64-v8a only**.
  Built by `tools/build-ffmpeg-android.sh`; configure line and sha256 values are
  in `BUILD_INFO.txt`.
- Components: `prores_ks`, `pcm_s16le`, `pcm_s24le` and the `mov` muxer. There is
  no decoder, no swscale and no network.
- `app/src/main/cpp/CMakeLists.txt` sets `RITIM_HAVE_FFMPEG=1` when the libraries
  are present. Otherwise every ProRes entry point compiles to "unsupported", and
  the sheet hides ProRes (`NativeSource.jniProResAvailable`). The core library
  never links FFmpeg.

## 2. ProRes .mov (WP 8.2)

- Native: `app/src/main/cpp/prores/ProResEncoder.{h,cpp}`, `jni_prores.cpp`. A
  custom AVIOContext writes to the caller's fd; the mov muxer seeks back to write
  the moov.
- `export/ProResMediaWriter.kt`: the same exporter loop as the MP4 writer.
  - Writes into `out.partial`, then renames.
  - Double buffer: frame N converts on the caller thread while frame N−1 encodes
    on the writer thread.
  - Audio is PCM, 24-bit by default.
- **4:2:2 through the RGB hook.** The writer takes the delivery frame itself
  (`takesRgbFrames`): SDR RGB888, or the HDR path's 16-bit signal RGB.
  `core/include/rawedit/Yuv422.h` converts it to 10-bit Y'CbCr:
  - BT.709 or BT.2020 NCL, **limited range**;
  - 4:2:2 chroma left co-sited with a [1,2,1] filter; 4:4:4 for the 4444 family;
  - NEON and scalar paths give identical results.
  Pre-converted gap/black frames (I420 / 4:2:0) are accepted; their chroma rows
  are repeated.
- Profiles (`export/ProResRates.kt`): Proxy, LT, 422, HQ (default), 4444, 4444 XQ.
  The sheet offers LT, 422, HQ and 4444. Size estimates use the published target
  data rates, scaled by pixels per second.

## 3. APV (WP 8.3, 8.4)

- `export/ApvSupport.kt`:
  - API **36+** only.
  - APV 422-10 (HDR10 profile for PQ), 10-bit 4:2:2, all-intra, in MP4.
  - Fixed rate: **2.0 bits per pixel** (≈ 124 Mb/s at 1080p30).
- Encoder choice is decided by an **encoder trial**, never by MediaCodec facts.
  `Apv.candidates` order:
  1. hardware MediaCodec APV encoders;
  2. the Ritimcraw OpenAPV encoder (`third_party/openapv`, BSD-3-Clause, arm64;
     `app/src/main/cpp/apv/ApvSoftEncoder.*`, `export/ApvSoftMediaWriter.kt`);
  3. platform software MediaCodec APV encoders.
  The first one that passes the trial wins (`ApvEncoderChoice`).
- `export/ApvTrialRunner.kt`:
  - Runs once per process when the export sheet opens.
  - Trial shape: **1920×1080 @ 30 SDR** 422-10.
  - Verdicts are cached in `EncoderTrialStore` (`files/device/encoder-trials.json`,
    keyed by the build fingerprint).
  - `ApvEncoderRegistry` holds the one device verdict that the sheet badge, the
    planner and the writer read.
  - No verdict = the APV plan fails with `NO_ENCODER`. An unverified encoder is
    never used.
- Hardware/MediaCodec path: `MediaCodecMp4Writer` in P210 buffer mode (no Surface
  input).

## 4. Dynamic range rules

- **Timeline export:** ProRes and APV carry HLG/PQ only when the 16-bit delivery
  frame exists (`ExportContext.tenBitPathAvailable`). Otherwise the range
  resolves to SDR, with the usual issue on the report.
- **Single-clip (library) export:** ProRes and APV HDR requests always plan
  **SDR**. That path has no 16-bit delivery frame for them, and the writer
  converts the 8-bit RGB frame (`Mp4Exporter`, the `proRes` guard). The file is
  still 10-bit.

## 5. Limits and obligations

- ProRes runs in software only (no hardware ProRes), so it is slower than
  real time on large frames. OpenAPV is slow too (an `ENCODER_SOFTWARE` note).
- arm64-v8a only (the app's only ABI).
- One APV verdict per device, taken at 1080p30 SDR. An export at another size or
  in HDR can still be refused by the encoder, and then fails honestly.
- **LGPL obligation (open, release process).** Every release that ships FFmpeg must
  offer:
  - the full FFmpeg source and build script;
  - **relinking materials**: either the Ritimcraw native sources and build files
    at the release commit, or the `librawedit_jni.so` object files and link
    command;
  - the LGPL notice.
  This is not automated yet; see `LICENSE_INVENTORY.md` §7.2.

## 6. Verify on device

- [ ] ProRes 422 HQ and 4444 .mov export: playback in a desktop editor, correct
      colour tags, and an audio track. Compare the size estimate with the real
      file.
- [ ] Timeline ProRes/APV HLG and PQ: the HDR flags are present. The same request
      from the single-clip export plans SDR, and the report says so.
- [ ] APV trial on an API 36 device: which encoder wins, the cached verdict after
      restart, and the sheet badge.
- [ ] OpenAPV fallback on a device with no hardware APV: the export finishes and
      the file decodes.
- [ ] A build without FFmpeg hides ProRes.
