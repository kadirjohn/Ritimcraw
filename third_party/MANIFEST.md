# third_party manifest

Acquired 2026-11-10 (network available this session). All paths relative to repo root.

| path | version / commit | sha256 | license | source URL |
|---|---|---|---|---|
| third_party/motioncam-decoder | commit b931ec0e2466c8217c49f13df925531b78f76e33 (2026-10-15, main HEAD) | — (git clone, .git removed) | Apache-2.0 | https://github.com/mirsadm/motioncam-decoder |
| third_party/doctest-2.4.12/doctest.h | 2.4.12 | 94029a7d32da24a56249658147dbd2b33ff0b9ed665295cbbaf19aafff5b0ced | MIT | https://raw.githubusercontent.com/doctest/doctest/v2.4.12/doctest/doctest.h |
| third_party/vqf | commit 86ba56bdd3158b9b05f9f9fe5596866ba326438c (vqf/cpp/vqf.cpp + vqf.hpp verbatim) | vqf.cpp fb035248ebeccc16897476c7afca5e912f3ad77f0faebd16ff4d5f94b44c614b, vqf.hpp ef15c074bce16adb76e7f191970ea589bc6d7ce01027130e5233041c0e11eb24 | MIT (LICENSE file corrected to carry the upstream copyright holder — the source headers are the authority) | https://github.com/dlaidig/vqf |
| third_party/sonic | commit b93885dcb70aae50c6f76b0fe4e0868f029a077e (Sonic.java + LICENSE verbatim, acquired 2026-12-03) | Sonic.java c23fb313fafa9cdab4c9aa291bfdc2426f33a42d0e19e3e8d1cfd3f85258d7df, LICENSE cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30 | Apache-2.0 | https://github.com/waywardgeek/sonic |
| third_party/ffmpeg-min | FFmpeg 8.0.4, tag n8.0.4, commit 254f19d922331abe208bd4f0b7df0fb0d493fd4a (built 2026-12-03 by tools/build-ffmpeg-android.sh; headers + arm64-v8a static libs, unmodified sources) | per file in third_party/ffmpeg-min/BUILD_INFO.txt (reproducible: a rebuild writes the same file) | LGPL-2.1-or-later (LICENSE.LGPL = COPYING.LGPLv2.1) | https://github.com/FFmpeg/FFmpeg |
| third_party/litert | LiteRT 2.4.1 (release v2.4.1, 2026-11-28; acquired 2026-12-03): android_arm64 `libLiteRt.so` + `libLiteRtClGlAccelerator.so` from https://storage.googleapis.com/litert/binaries/2.4.1/litert_prebuilts.zip, C API headers from the release's litert_cc_sdk.zip, unmodified | archive 6d4516017488f9e1927dbb818ac7ce8c5a9a0bb7f9b28c760cda17fa73988d90; sdk zip 80e0151c7787874f9c990757de74387d662141fe7a9e8e09bc1a7750297ff0b4; per file in third_party/litert/BUILD_INFO.txt | Apache-2.0 (LICENSE from tag v2.4.1) | https://github.com/google-ai-edge/LiteRT |
| third_party/openapv | OpenAPV 1.1.3.0, tag v1.1.3.0, commit b4ff69856b4c3e8849df431ee3db54fd535f9bf3 (built 2026-12-03 by tools/build-openapv-android.sh; `oapv.h` + arm64-v8a static lib `liboapv.a`, debug info stripped, unmodified sources) | per file in third_party/openapv/BUILD_INFO.txt (reproducible: a rebuild writes the same file) | BSD-3-Clause (LICENSE from tag v1.1.3.0) | https://github.com/AcademySoftwareFoundation/openapv |
| third_party/xiaomi-milog/Mi-Log_Whitepaper.pdf | 2025-02-25 | d80d9a237e7602d5896092bb8e935095dd5d9d6fd46aca60a57470846d92c340 | Xiaomi Mi-Log developer pack (redistribution per pack terms) | owner-provided (STEPS/media/test/) |
| third_party/xiaomi-milog/Mi-Log_to_ACES_AP0.dctl | 2025-03-12 | 00103d1f7c5de33a4d0cf1d81bc02dd12d2f068457bf947c37498e78a0ef9ea2 | Xiaomi Mi-Log developer pack | owner-provided (STEPS/media/test/) |
| third_party/xiaomi-milog/Mi-LogTo709_3DLUT.cube | 2025-02-28 (65³ LUT_3D_SIZE) | 35c610b97de85666c184a7fd5a7315ce5c4d28644262d7a761b4a07c4fde4069 | Xiaomi Mi-Log developer pack | owner-provided (STEPS/media/test/) |
| third_party/xiaomi-milog/Recommended_ACES_Workflow_for_Mi_Log.pdf | 2025-02-25 | e81d8c57c446e9f44683c57a5630fb7380a7a3c09842ff33e9bc11793718c1cb | Xiaomi Mi-Log developer pack | owner-provided (STEPS/media/test/) |
| third_party/samsung-log/Samsung_Log_White_Paper_En.pdf | 2025 | a85e7723bcdfa31b32e727c1f0a4f4053885d2dea3f3fa10148bcc30ce71065f | Samsung (redistribution per whitepaper terms) | owner-provided (STEPS/ritimcraw potential features/feature candidate screenshots/) |
| third_party/samsung-log/Apple_Log_2_White_Paper.pdf | September 2025 | 030d2441248bd5be2c2e7e766c08f41808ada8aa15fccd7bd5bb877657bf8688 | Apple (redistribution per whitepaper terms) | owner-provided (STEPS/ritimcraw potential features/feature candidate screenshots/) |
| third_party/samsung-log/SamsungLog_to_Rec709_3DLUT_v1.0.cube | v1.0 (65³ LUT_3D_SIZE) | 9a77cba1db1eebf39d324a74663c221a8bb01ef501f84c3476134187ff2cb696 | Samsung Log developer pack (redistribution per pack terms) | owner-provided (STEPS/ritimcraw potential features/feature candidate screenshots/) |

The Samsung Log / Apple Log 2 rows above were added by the owner on 2026-11-10
(they previously sat under the toolchain table below). Material Symbols are
no longer missing: they ship as vector drawables (`app/src/main/res/drawable/ic_*.xml`).

## Ported, not vendored (no files copied; recorded in NOTICE part A)

| what | license | NOTICE |
|---|---|---|
| OpenDRT v1.1.0 C++ port (`core/src/OpenDrt*.cpp`) | GPL-3.0-or-later | A5 |
| Color node arithmetic port (`core/src/ColorModel.cpp`) | GPL-3.0-only (source project) | A6 |
| audio-dsp C++ port (`core/src/{Loudness,Resample,Dynamics,Ducking,AudioNormalize,AudioReshape}.cpp`) | MIT OR Apache-2.0 | A7 |

License texts not shipped by a vendored component live in `licenses/` (GPL-3.0, MIT, BSD-3-Clause, OFL-1.1, LLVM exception).

## Still missing (recorded per owner instruction)

| name | version | purpose | source |
|---|---|---|---|
| exiftool | latest | DNG output verification | https://exiftool.org (ffprobe already present via homebrew) |

## Installed by owner during the session (2026-11-10)

| name | version | note |
|---|---|---|
| Android NDK | 30.0.16248370 | newer than the readiness report's 28.2 recommendation; 16 KB page alignment supported — pin ndkVersion to this |
| SDK CMake | 4.1.2 | newer than the 3.22.1 recommendation; AGP 8.13 compatible |
