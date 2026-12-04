# rawedit core — CMake build for the later NDK integration (Task 3).
# The desktop build (tools/build-desktop.sh) does NOT use this file; it is
# here so app/src/main/cpp/CMakeLists.txt can add this directory and link
# `rawedit` from the JNI bridge.

cmake_minimum_required(VERSION 3.22.1)
project(rawedit CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Vendored motioncam-decoder (Apache-2.0, commit b931ec0), built from the
# three library sources; BUILD_TESTING stays OFF for the vendored tree.
set(MOTIONCAM_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../third_party/motioncam-decoder)
add_library(motioncam_decoder STATIC
    ${MOTIONCAM_DIR}/lib/Decoder.cpp
    ${MOTIONCAM_DIR}/lib/RawData.cpp
    ${MOTIONCAM_DIR}/lib/RawData_Legacy.cpp)
target_include_directories(motioncam_decoder PUBLIC
    ${MOTIONCAM_DIR}/lib/include
    ${MOTIONCAM_DIR}/thirdparty)
set_property(TARGET motioncam_decoder PROPERTY POSITION_INDEPENDENT_CODE ON)

# Vendored VQF orientation filter (MIT, commit 86ba56b), plain C++ version
# (vqf/cpp/) verbatim; consumer is core/src/OrientationEstimate.cpp
# (Phase 2 orientation estimation) and its tests. Registered as its own
# static lib so the app can link it alongside rawedit when the gyro path
# moves on-device.
set(VQF_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../third_party/vqf)
add_library(vqf STATIC ${VQF_DIR}/vqf.cpp)
target_include_directories(vqf PUBLIC ${VQF_DIR})
set_property(TARGET vqf PROPERTY POSITION_INDEPENDENT_CODE ON)

# rawedit core library.
# Thumbnail.cpp + Transfer.cpp are linked by the app's preview path
# (jni_bridge.cpp: developThumbnail + linearToRec709); DngWriter.cpp is
# linked by the app's DNG export path (jni_bridge.cpp: writeCfaDng);
# RawStats.cpp is linked by the app's RAW histogram scope path
# (jni_bridge.cpp: nativeRawHistogram → rawHistogramStats).
# Gyro.cpp stays desktop-only until the app calls it; Orientation.cpp
# (Phase 2 axis remap, header-only dep on Gyro.h) and
# OrientationEstimate.cpp (Phase 2 estimation, links vqf) are registered
# now so the lib compiles as the gyro pipeline grows. Sync.cpp (Phase 3
# frame↔IMU clock bridge) is pure arithmetic — no decoder dependency —
# but rides in the same lib so the Phase 4 JNI bridge reaches it.
add_library(rawedit STATIC
    src/Source.cpp
    src/DngSequenceBackend.cpp
    src/DngPrefetcher.cpp
    src/DngReader.cpp
    src/Lj92.cpp
    src/Develop.cpp
    src/Thumbnail.cpp
    src/Transfer.cpp
    src/Lut.cpp
    src/Color.cpp
    src/ColorModel.cpp
    src/OpenDrt.cpp
    src/OpenDrtAsync.cpp
    src/DngWriter.cpp
    src/Gyro.cpp
    src/Orientation.cpp
    src/OrientationEstimate.cpp
    src/Sync.cpp
    src/OpticalSync.cpp
    src/BlockMatch.cpp
    src/Temporal.cpp
    src/Stack.cpp
    src/Stabilization.cpp
    src/Warp.cpp
    src/RawStats.cpp
    src/Parallel.cpp
    src/ImageStab.cpp
    src/ImageStabSource.cpp
    src/ImageStabPlan.cpp
    src/Loudness.cpp
    src/Resample.cpp
    src/Dynamics.cpp
    src/Ducking.cpp
    src/Yuv.cpp
    src/Yuv422.cpp
    src/CubeExport.cpp
    src/ProjectStage.cpp
    src/FilmStage.cpp
    src/AudioNormalize.cpp
    src/AudioReshape.cpp
    src/DngSequenceWriter.cpp
    src/Dcp.cpp
    src/GraphicsOver.cpp
    src/MlTiling.cpp
    src/WavWriter.cpp)
# Yuv.cpp is the byte-exact twin of export/YuvConverter.kt: its chroma
# multiply-add chain must round exactly where the Kotlin float ops round,
# so this TU alone opts out of FMA contraction (-ffp-contract=off).
set_source_files_properties(src/Yuv.cpp PROPERTIES
    COMPILE_OPTIONS "-ffp-contract=off")
# Yuv422.cpp (WP 8.2, ProRes): NEON and scalar rows must give the same samples.
set_source_files_properties(src/Yuv422.cpp PROPERTIES
    COMPILE_OPTIONS "-ffp-contract=off")
# ImageStabPlan.cpp: a pure double-precision plan that must round the same
# on every target (preview == export == timeline); same opt-out.
set_source_files_properties(src/ImageStabPlan.cpp PROPERTIES
    COMPILE_OPTIONS "-ffp-contract=off")
# Loudness.cpp (E5-A): the BS.1770-4 meter is a numeric port of the
# filmcraft audio-dsp crate whose test vectors (test_loudness) pin exact
# values (1e-8 on the K-weighting coefficient table, bit-equality across
# feeding patterns). The desktop script already compiles this TU with the
# flag; the NDK build goes through THIS file, so without the same opt-out
# the device could contract multiplies into FMAs and drift off the port's
# expected numbers (Yuv.cpp precedent).
# Resample.cpp (E5-B, unwired): the interpolator's lerp
# (a + (b - a) * frac) is what filmcraft's f32 op sequence rounds; the
# default fp-contract collapses it into one FMA (measured: clang arm64
# emits two fmadd with the default, zero with the opt-out), one rounding
# where the crate has three. The crate-vector tests pin "the numbers
# filmcraft runs", and the one-source-sample-lag contract must round the
# same on desktop, phone and any later JNI wiring; same opt-out.
set_source_files_properties(src/Loudness.cpp PROPERTIES
    COMPILE_OPTIONS "-ffp-contract=off")
set_source_files_properties(src/Resample.cpp PROPERTIES
    COMPILE_OPTIONS "-ffp-contract=off")
# Dynamics.cpp + Ducking.cpp (E5-C core, unwired): same reasoning — the
# dynamics gain laws (one-pole envelopes, the sliding-min limiter, the
# moving average, the envelope prefix sums) chain multiplies into adds
# that fp-contract may fuse per target, and the block-size invariance
# tests pin bit-identical output across block cuts.
set_source_files_properties(src/Dynamics.cpp PROPERTIES
    COMPILE_OPTIONS "-ffp-contract=off")
set_source_files_properties(src/Ducking.cpp PROPERTIES
    COMPILE_OPTIONS "-ffp-contract=off")
# AudioNormalize.cpp (E5 normalize chain, night D2): the gain/requantize
# loop feeds the E5-A meter and pins bit-identical determinism in its
# tests; the NDK build must round the same way the desktop script does
# (the Loudness.cpp / Yuv.cpp precedent).
set_source_files_properties(src/AudioNormalize.cpp PROPERTIES
    COMPILE_OPTIONS "-ffp-contract=off")
# AudioReshape.cpp (E5-B 16-bit reshape boundary, night G1): the
# remix/resample pass over one clip's whole PCM at the JNI boundary; the
# quantize chain and the f32 boundary must round the same way the
# desktop script does (the AudioNormalize.cpp / Resample.cpp precedent).
set_source_files_properties(src/AudioReshape.cpp PROPERTIES
    COMPILE_OPTIONS "-ffp-contract=off")
target_include_directories(rawedit PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/include)
target_link_libraries(rawedit PUBLIC motioncam_decoder vqf)
set_property(TARGET rawedit PROPERTY POSITION_INDEPENDENT_CODE ON)

# Desktop tests + CLI, only when built standalone (not from the NDK tree).
if(PROJECT_NAME STREQUAL "rawedit" AND RAWEDIT_TESTS)
    set(DOCTEST_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../third_party/doctest-2.4.12)

    add_executable(test_source tests/test_source.cpp)
    target_include_directories(test_source PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_source PRIVATE rawedit)

    add_executable(test_dng_sequence_source tests/test_dng_sequence_source.cpp)
    target_include_directories(test_dng_sequence_source PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_dng_sequence_source PRIVATE rawedit)

    add_executable(test_develop tests/test_develop.cpp)
    target_include_directories(test_develop PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_develop PRIVATE rawedit)

    add_executable(test_noise tests/test_noise.cpp)
    target_include_directories(test_noise PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_noise PRIVATE rawedit)
    add_executable(test_temporal tests/test_temporal.cpp)
    target_include_directories(test_temporal PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_temporal PRIVATE rawedit)
    add_executable(test_stabilization tests/test_stabilization.cpp)
    target_include_directories(test_stabilization PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_stabilization PRIVATE rawedit)
    add_executable(test_warp tests/test_warp.cpp)
    target_include_directories(test_warp PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_warp PRIVATE rawedit)
    # test_optical_sync: GY-04 optical sync refinement; synthetic suites
    # always run, the real-clip evidence case is RAWEDIT_REALCLIP-gated
    # (mirrors tools/build-desktop.sh).
    add_executable(test_optical_sync tests/test_optical_sync.cpp)
    target_include_directories(test_optical_sync PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_optical_sync PRIVATE rawedit)
    # test_image_stab: image-based stabilization core (synthetic only).
    add_executable(test_image_stab tests/test_image_stab.cpp)
    target_include_directories(test_image_stab PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_image_stab PRIVATE rawedit)
    # test_scale_tool: the S11a scale-policy counterfactual layer's honesty
    # proofs (free == original plan, lock rewrites only logS, clamp band
    # edges, record round trip lossless). Synthetic only.
    add_executable(test_scale_tool tests/test_scale_tool.cpp)
    target_include_directories(test_scale_tool PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_scale_tool PRIVATE rawedit)
    # test_focus_fit: the effective-focal calibration layer's recovery proofs
    # (closed-form k, 1.0 pass-through, honest confidence windows). Synthetic
    # gyro walks only.
    add_executable(test_focus_fit tests/test_focus_fit.cpp)
    target_include_directories(test_focus_fit PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_focus_fit PRIVATE rawedit)
    # test_residual_analysis: the gyro-check residual decomposition legs'
    # proofs (region-fit edge stretch on a true rotation homography, the
    # per-pair sync-jitter probe's recovery and its no-jitter control).
    add_executable(test_residual_analysis tests/test_residual_analysis.cpp)
    target_include_directories(test_residual_analysis PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_residual_analysis PRIVATE rawedit)
    # test_yuv: byte-exact RGB888->I420 contract with export/YuvConverter.kt
    # (on arm64 hosts the NEON path runs, so NEON-vs-scalar is proven too).
    # -ffp-contract=off matches the Yuv.cpp build: the reference formulas in
    # the test must round exactly like the Kotlin float ops.
    add_executable(test_yuv tests/test_yuv.cpp)
    target_include_directories(test_yuv PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_yuv PRIVATE rawedit)
    target_compile_options(test_yuv PRIVATE -ffp-contract=off)
    add_executable(test_yuv422 tests/test_yuv422.cpp)
    target_include_directories(test_yuv422 PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_yuv422 PRIVATE rawedit)
    # test_color: managed LUT color model (gamuts, transfers, Bradford CAT,
    # compiled bindings, evaluateManagedLut) — synthetic fixtures only.
    add_executable(test_color tests/test_color.cpp)
    target_include_directories(test_color PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_color PRIVATE rawedit)
    # test_color_model: color model v2 (F1-1), synthetic only.
    add_executable(test_color_model tests/test_color_model.cpp)
    target_include_directories(test_color_model PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_color_model PRIVATE rawedit)
    # test_opendrt: OpenDRT C++ reference (F1-4); reads core/tests/data, so
    # the ctest entry runs from the repo root.
    add_executable(test_opendrt tests/test_opendrt.cpp)
    target_include_directories(test_opendrt PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_opendrt PRIVATE rawedit)
    add_executable(test_opendrt_async tests/test_opendrt_async.cpp)
    target_include_directories(test_opendrt_async PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_opendrt_async PRIVATE rawedit)
    # test_loudness: BS.1770-4 meter + true-peak port (E5-A first half);
    # filmcraft audio-dsp test vectors, synthetic signals only, no cwd needs.
    add_executable(test_loudness tests/test_loudness.cpp)
    target_include_directories(test_loudness PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_loudness PRIVATE rawedit)
    # test_resample: E5-B streaming resampler + stereo/mono downmix core
    # (unwired; filmcraft audio-dsp vectors) — synthetic only, no cwd needs.
    add_executable(test_resample tests/test_resample.cpp)
    target_include_directories(test_resample PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_resample PRIVATE rawedit)
    # test_dynamics: E5-C compressor/gate/limiter port (unwired; filmcraft
    # audio-dsp vectors) — the crate's dynamics.rs suite plus the port's
    # block-size invariance, NaN/silence safety and ceiling vectors.
    # -ffp-contract=off matches the Dynamics.cpp build (Yuv.cpp precedent).
    add_executable(test_dynamics tests/test_dynamics.cpp)
    target_include_directories(test_dynamics PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_dynamics PRIVATE rawedit)
    target_compile_options(test_dynamics PRIVATE -ffp-contract=off)
    # test_ducking: E5-C offline ducking analysis port (unwired;
    # filmcraft audio-dsp vectors) — envelope/activity/keyframes.
    add_executable(test_ducking tests/test_ducking.cpp)
    target_include_directories(test_ducking PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_ducking PRIVATE rawedit)
    target_compile_options(test_ducking PRIVATE -ffp-contract=off)
    # test_audio_fx: the E5-C skeleton (ParamSpec/ParamValues/Smoothed) —
    # the crate's smooth.rs suite plus sanitize semantics vectors.
    add_executable(test_audio_fx tests/test_audio_fx.cpp)
    target_include_directories(test_audio_fx PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_audio_fx PRIVATE rawedit)
    target_compile_options(test_audio_fx PRIVATE -ffp-contract=off)
    # test_cube_export: E7 grade -> .cube bake + writer — synthetic only.
    add_executable(test_cube_export tests/test_cube_export.cpp)
    target_include_directories(test_cube_export PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_cube_export PRIVATE rawedit)
    # test_golden_frames: WP 0.3 golden frame harness (synthetic frame ->
    # node / legacy-stage / LUT / OpenDRT paths vs tests/golden/data).
    add_executable(test_golden_frames tests/golden/test_golden_frames.cpp)
    target_include_directories(test_golden_frames PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_golden_frames PRIVATE rawedit)
    # test_audio_normalize: E5 loudness normalization chain (night D2) —
    # synthetic signals only, no cwd needs. The opt-out matches the
    # AudioNormalize.cpp build (desktop tools/build-desktop.sh parity).
    add_executable(test_audio_normalize tests/test_audio_normalize.cpp)
    target_include_directories(test_audio_normalize PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_audio_normalize PRIVATE rawedit)
    target_compile_options(test_audio_normalize PRIVATE -ffp-contract=off)
    # test_audio_reshape: the E5-B 16-bit remix/resample boundary (night
    # G1) — the desktop script already runs it; this registration (the
    # same opt-out) keeps the CMake build's test list honest too.
    add_executable(test_audio_reshape tests/test_audio_reshape.cpp)
    target_include_directories(test_audio_reshape PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_audio_reshape PRIVATE rawedit)
    target_compile_options(test_audio_reshape PRIVATE -ffp-contract=off)
    # test_film_stage: WP 6.3 film per-pixel stage (synthetic only, D13).
    add_executable(test_film_stage tests/test_film_stage.cpp)
    target_include_directories(test_film_stage PRIVATE ${DOCTEST_DIR})
    target_link_libraries(test_film_stage PRIVATE rawedit)
    # bench_develop: M1 developCpu serial-vs-parallel measurement on the
    # real clip (RAWEDIT_REALCLIP-gated, mirrors tools/build-desktop.sh);
    # asserts byte-exactness, reports (never asserts) the speedup.
    add_executable(bench_develop tests/bench_develop.cpp)
    target_include_directories(bench_develop PRIVATE ${DOCTEST_DIR})
    target_link_libraries(bench_develop PRIVATE rawedit)

    add_executable(rawcli ../cli/main.cpp)
    target_link_libraries(rawcli PRIVATE rawedit)

    enable_testing()
    add_test(NAME source COMMAND test_source)
    add_test(NAME dng_sequence_source COMMAND test_dng_sequence_source)
    add_test(NAME develop COMMAND test_develop)
    add_test(NAME noise COMMAND test_noise)
    add_test(NAME temporal COMMAND test_temporal)
    add_test(NAME stabilization COMMAND test_stabilization)
    add_test(NAME warp COMMAND test_warp)
    add_test(NAME optical_sync COMMAND test_optical_sync)
    add_test(NAME image_stab COMMAND test_image_stab)
    add_test(NAME scale_tool COMMAND test_scale_tool)
    add_test(NAME focus_fit COMMAND test_focus_fit)
    add_test(NAME residual_analysis COMMAND test_residual_analysis)
    add_test(NAME yuv COMMAND test_yuv)
    add_test(NAME color COMMAND test_color)
    add_test(NAME color_model COMMAND test_color_model)
    add_test(NAME opendrt COMMAND test_opendrt WORKING_DIRECTORY ${CMAKE_CURRENT_SOURCE_DIR}/..)
    add_test(NAME opendrt_async COMMAND test_opendrt_async)
    add_test(NAME loudness COMMAND test_loudness)
    add_test(NAME resample COMMAND test_resample)
    add_test(NAME dynamics COMMAND test_dynamics)
    add_test(NAME ducking COMMAND test_ducking)
    add_test(NAME audio_fx COMMAND test_audio_fx)
    add_test(NAME audio_normalize COMMAND test_audio_normalize)
    add_test(NAME audio_reshape COMMAND test_audio_reshape)
    add_test(NAME cube_export COMMAND test_cube_export)
    add_test(NAME golden_frames COMMAND test_golden_frames)
    add_test(NAME film_stage COMMAND test_film_stage)
    add_test(NAME bench_develop COMMAND bench_develop)
endif()
