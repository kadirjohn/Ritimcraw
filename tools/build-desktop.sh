#!/bin/bash
# Desktop build for the rawedit core + CLI + tests (Sprint 1, Tasks 1-2).
#
# No cmake/ninja on PATH tonight, so this is a plain clang++ build.
# The core also has core/CMakeLists.txt for the later NDK build; this script
# does NOT use it.
#
# Usage: bash tools/build-desktop.sh [--no-tests]
# Set RAWEDIT_REALCLIP=1 to also run the real-clip tests (2 GB fixtures).

set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CXX="${CXX:-/usr/bin/clang++}"
BUILD="$ROOT/build/desktop"

DECODER_SRC="$ROOT/third_party/motioncam-decoder"
INCLUDES=(
  -I"$ROOT/core/include"
  -I"$DECODER_SRC/lib/include"
  -I"$DECODER_SRC/thirdparty"
  -I"$ROOT/third_party/doctest-2.4.12"
  -I"$ROOT/third_party/vqf"
)
FLAGS=(-std=c++17 -O2 -Wall -Wextra -Wno-unused-parameter -fvisibility=hidden)

mkdir -p "$BUILD"

echo "== building vqf (vendored, MIT) =="
# Orientation filter; linked into the binaries that need it
# (OrientationEstimate.cpp consumers, see test_orientation_estimate below).
"$CXX" "${FLAGS[@]}" -c "$ROOT/third_party/vqf/vqf.cpp" -o "$BUILD/third_vqf.o"
VQF_OBJS=("$BUILD/third_vqf.o")

echo "== building motioncam decoder =="
DECODED_OBJS=()
for src in Decoder.cpp RawData.cpp RawData_Legacy.cpp; do
  obj="$BUILD/decoder_${src%.cpp}.o"
  "$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" -c "$DECODER_SRC/lib/$src" -o "$obj"
  DECODED_OBJS+=("$obj")
done

echo "== building rawedit core =="
CORE_OBJS=()
for src in Source.cpp DngSequenceBackend.cpp DngPrefetcher.cpp DngReader.cpp Lj92.cpp Develop.cpp Transfer.cpp DngWriter.cpp DngSequenceWriter.cpp WavWriter.cpp Gyro.cpp Orientation.cpp OrientationEstimate.cpp Thumbnail.cpp Lut.cpp Color.cpp ColorModel.cpp OpenDrt.cpp OpenDrtAsync.cpp Sync.cpp OpticalSync.cpp BlockMatch.cpp Temporal.cpp Stack.cpp Stabilization.cpp Warp.cpp RawStats.cpp Parallel.cpp ImageStab.cpp ImageStabSource.cpp CubeExport.cpp ProjectStage.cpp FilmStage.cpp Dcp.cpp GraphicsOver.cpp MlTiling.cpp; do
  obj="$BUILD/core_${src%.cpp}.o"
  "$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" -c "$ROOT/core/src/$src" -o "$obj"
  CORE_OBJS+=("$obj")
done
# ImageStabPlan.cpp: the plan is a pure double-precision function that must
# round identically everywhere (preview == export == timeline), so this TU
# also opts out of FMA contraction (Yuv.cpp precedent).
"$CXX" "${FLAGS[@]}" -ffp-contract=off "${INCLUDES[@]}" -c "$ROOT/core/src/ImageStabPlan.cpp" -o "$BUILD/core_ImageStabPlan.o"
CORE_OBJS+=("$BUILD/core_ImageStabPlan.o")
# Loudness.cpp (E5-A first half): the BS.1770-4 meter is a numeric port of
# the filmcraft audio-dsp crate whose test vectors (carried into
# test_loudness) assert exact-agreement tolerances (1e-8 on coefficient
# matrices, bit-equality on the Rust reference for the block-feeding
# case). Keeping the derivation and filter state free of FMA contraction
# makes the desktop numbers reproducible on any target (Yuv.cpp precedent:
# the NDK build flags may differ from this script's).
"$CXX" "${FLAGS[@]}" -ffp-contract=off "${INCLUDES[@]}" -c "$ROOT/core/src/Loudness.cpp" -o "$BUILD/core_Loudness.o"
CORE_OBJS+=("$BUILD/core_Loudness.o")
# Resample.cpp (E5-B, unwired): the interpolator's lerp
# (a + (b - a) * frac) is what filmcraft's f32 op sequence rounds; the
# default fp-contract collapses it into one FMA (measured: clang arm64
# emits two fmadd with the default, zero with the opt-out), one rounding
# where the crate has three. The crate-vector tests pin "the numbers
# filmcraft runs", and the one-sample lag must round the same on
# desktop, phone and any later JNI wiring (ImageStabPlan precedent).
"$CXX" "${FLAGS[@]}" -ffp-contract=off "${INCLUDES[@]}" -c "$ROOT/core/src/Resample.cpp" -o "$BUILD/core_Resample.o"
CORE_OBJS+=("$BUILD/core_Resample.o")
# Dynamics.cpp + Ducking.cpp (E5-C core, unwired): the compressor/gate/
# limiter/ducking ports run in f32 like the crate's dynamics modules,
# but their gain laws (one-pole envelopes, the sliding-min limiter, the
# box-filter moving average, the envelope prefix sums) chain
# multiplies into adds that fp-contract may fuse differently per
# target. The block-size invariance tests (test_dynamics) pin
# bit-identical output across block cuts, so these TUs opt out of FMA
# contraction like Loudness/Resample above (same reasoning: the
# desktop numbers must reproduce on the NDK build, whose flags this
# script does not control).
"$CXX" "${FLAGS[@]}" -ffp-contract=off "${INCLUDES[@]}" -c "$ROOT/core/src/Dynamics.cpp" -o "$BUILD/core_Dynamics.o"
CORE_OBJS+=("$BUILD/core_Dynamics.o")
"$CXX" "${FLAGS[@]}" -ffp-contract=off "${INCLUDES[@]}" -c "$ROOT/core/src/Ducking.cpp" -o "$BUILD/core_Ducking.o"
CORE_OBJS+=("$BUILD/core_Ducking.o")
# AudioNormalize.cpp (E5 normalize chain, night D2): the gain apply /
# requantize loop must round the same on every target (its tests pin
# bit-identical determinism), and it feeds the E5-A meter (Loudness.cpp,
# already opted out). Same opt-out, same reason.
"$CXX" "${FLAGS[@]}" -ffp-contract=off "${INCLUDES[@]}" -c "$ROOT/core/src/AudioNormalize.cpp" -o "$BUILD/core_AudioNormalize.o"
CORE_OBJS+=("$BUILD/core_AudioNormalize.o")
# AudioReshape.cpp (E5-B 16-bit reshape boundary, night G1): the remix +
# resample pass over one clip's whole PCM; the quantize chain and the
# f32 boundary must round identically on every target, and it calls the
# already-opted-out Resample.cpp core (same opt-out so the JNI wiring
# and the desktop tests agree; the AudioNormalize precedent).
"$CXX" "${FLAGS[@]}" -ffp-contract=off "${INCLUDES[@]}" -c "$ROOT/core/src/AudioReshape.cpp" -o "$BUILD/core_AudioReshape.o"
CORE_OBJS+=("$BUILD/core_AudioReshape.o")
# Yuv.cpp is the byte-exact twin of export/YuvConverter.kt: its chroma
# multiply-add chain must round exactly where the Kotlin float ops round,
# so this TU alone opts out of FMA contraction (-ffp-contract=off).
# Everything else keeps the default (FMA where the target allows).
"$CXX" "${FLAGS[@]}" -ffp-contract=off "${INCLUDES[@]}" -c "$ROOT/core/src/Yuv.cpp" -o "$BUILD/core_Yuv.o"
CORE_OBJS+=("$BUILD/core_Yuv.o")
# Yuv422.cpp (WP 8.2, ProRes): the NEON and scalar rows must produce the same
# 10-bit samples, so the float multiply-adds stay unfused (Yuv.cpp precedent).
"$CXX" "${FLAGS[@]}" -ffp-contract=off "${INCLUDES[@]}" -c "$ROOT/core/src/Yuv422.cpp" -o "$BUILD/core_Yuv422.o"
CORE_OBJS+=("$BUILD/core_Yuv422.o")
# OrientationEstimate.cpp (in the core list) links against vqf, so every
# core consumer needs it — mirrors core/CMakeLists.txt's
# target_link_libraries(rawedit PUBLIC ... vqf).
CORE_OBJS+=("${VQF_OBJS[@]}")

echo "== building rawcli =="
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/cli/main.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/rawcli"

echo "== building tests =="
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_source.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_source"
# test_dng_sequence_source: SourceBackend split + DngSequenceBackend (WP 7.1)
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_dng_sequence_source.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_dng_sequence_source"
# test_dng_reader: DngReader + Lj92 (WP 7.2) - uncompressed 12/14/16-bit and
# LJ92 (predictors 1/6, 2/4 components, tiles/strips) read back bit-identical.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_dng_reader.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_dng_reader"
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_develop.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_develop"
# test_noise: denoise stages (DN-01..08) on synthetic fixtures — no cwd needs.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_noise.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_noise"
# test_transfer runs from the repo root so it finds the vendor cube LUT.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_transfer.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_transfer"
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_dng.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_dng"
# test_dng_sequence: the CinemaDNG sequence export core (night E-D3,
# docs/CINEMADNG_EXPORT_PLAN.md R1-2/R1-3/R1-4) — the optional TimeCodes
# (51043) / FrameRate (51044) tags with the byte-identical default, the
# SMPTE helpers, the sequence writer's partial-result/cancel/naming
# contracts, and the WAV writer's header/range/saturation math.
# Synthetic only, no cwd needs.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_dng_sequence.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_dng_sequence"
# test_fixture_writers: smoke checks for the test-only fixture writers in
# core/tests/fixtures (DCP, CFA DNG strip/tile, LJ92 test encoder;
# feature-expansion WP 0.1). Links the core for the DngWriter route.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_fixture_writers.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_fixture_writers"
# test_dcp: DCP camera profile core (feature-expansion WP 6.1) - parse
# round-trip via the fixture writer, white/weight solve, HueSatMap hue wrap.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_dcp.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_dcp"
# test_stack: RAW stacking core (feature-expansion WP 10.2) - identical
# copies stack to the input, known integer shifts align and the noise
# variance drops ~1/N. Synthetic in-memory source only.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_stack.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_stack"
# test_lut runs from the repo root so it finds the vendor cube fixture.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_lut.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_lut"
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_highlight_recovery.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_highlight_recovery"
# test_highlight_reconstruction: highlights round 4 - Recovery = highlight reconstruction on the CFA before the demosaic
# (warm LEDs + cool source + fully clipped patch + green-only clipped curtain folds, OKLCH hue / magenta / untouched band,
# two resolutions). Synthetic, no cwd needs.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_highlight_reconstruction.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_highlight_reconstruction"
# test_recovery_clip_levels: recoveryClipLevels unit contracts (night A2,
# 2026-11-26) — the sharp-peak/saturation gates on DCG-style synthetic
# frames. Pure logic, no cwd needs.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_recovery_clip_levels.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_recovery_clip_levels"
# test_raw_levels: the D1 per-clip RAW Levels override (night C4, report P1)
# — resolver equivalence with the pre-D1 stage-1 expression, bit-identity of
# the empty override, the SET override's stage-1 arithmetic, and the
# "Measure" candidate generator's gates. Pure logic, no cwd needs.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_raw_levels.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_raw_levels"
# test_highlight_knee: D3 adaptive Highlights knee (owner decision 2026-11-26) — knee clamp/legacy/gain
# re-derivation, P85 helpers, bit-identity of the unset/clamped knee. Pure logic, no cwd needs.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_highlight_knee.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_highlight_knee"
# test_screen_orientation: MotionCam orientation code -> degrees + Source use (real clips when present; run from the repo root).
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_screen_orientation.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_screen_orientation"
# test_gyro runs from the repo root so it finds the STEPS/media/test fixture.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_gyro.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_gyro"
# test_orientation: axis remap (Phase 2 deliverable 1); no cwd needs.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_orientation.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_orientation"
# test_orientation_estimate: estimation (Phase 2 deliverables 2-5); runs
# from the repo root so it finds the STEPS/media/test fixtures.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_orientation_estimate.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_orientation_estimate"
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_thumbnail.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_thumbnail"
# test_sync: frame↔IMU sync (Phase 3); runs from the repo root so it finds
# the STEPS/media/test fixtures.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_sync.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_sync"
# test_temporal's real-clip case is gated behind RAWEDIT_REALCLIP=1 (4K
# fixture); the synthetic suite always runs.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_temporal.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_temporal"
# test_stabilization: Phase 4 smoothing/homography/crop/clip API; runs
# from the repo root so it finds the STEPS/media/test fixtures.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_stabilization.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_stabilization"
# Stabilization measurement tools (round 3, not tests — run by hand):
#   stab_measure <log.gcsv> [strength] [zoomLimit]  — shake/crop numbers
#     (env: STAB_LEGACY, STAB_GYRO_ONLY, STAB_OFFSET_MS, STAB_DUMP)
#   sync_measure <clip.mcraw> <log.gcsv> [focalMm]  — anchor vs optical sync
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/stab_measure.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/stab_measure"
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/sync_measure.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/sync_measure"
#   bp_measure <clip.mcraw> [...] — A6 black-point k sweep (owner request
#     2026-11-23, guide A6): % fully black + mean luma for candidate k on
#     real fixtures; run by hand from the repo root, not a test.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/bp_measure.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/bp_measure"
# hl_measure <clip.mcraw> <frame> <prefix> [highlights] — Highlights local tone mapping measurement
# (lamp/curtain EV drop + local contrast + stage cost; see core/tests/hl_measure.cpp).
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/hl_measure.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/hl_measure"
# hl_dump_check <dir> — host side of the on-device Highlights CPU-vs-GPU dump (setprop debug.ritim.hldump 1;
# see core/tests/hl_dump_check.cpp for the adb steps).
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/hl_dump_check.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/hl_dump_check"
# hl_gpu_parity <shader dir> — the shipped Highlights shaders on the host GPU (macOS OpenGL 4.1) vs the CPU, driven
# by the device's own pass loop (app/src/main/cpp/gles/HighlightsPasses.h). Run by the Android unit test
# HighlightsHostGpuParityTest (it writes the shader texts); macOS only.
if [[ "$(uname)" == "Darwin" ]]; then
  "$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" -I"$ROOT/app/src/main/cpp/gles" "$ROOT/core/tests/hl_gpu_parity.cpp" \
    "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -framework OpenGL -o "$BUILD/hl_gpu_parity"
  # hlr_gpu_parity <shader dir> — Recovery (round 4, CFA highlight reconstruction): the shipped HLR_* shaders on the host
  # GPU vs reconstructHighlightsCfa, driven by app/src/main/cpp/gles/HlrPasses.h. Run by HlrHostGpuParityTest.
  "$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" -I"$ROOT/app/src/main/cpp/gles" "$ROOT/core/tests/hlr_gpu_parity.cpp" \
    "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -framework OpenGL -o "$BUILD/hlr_gpu_parity"
  # window_filter_gpu <shader dir> — the GPU preview's window present (WINDOW_FRAGMENT, uFilter 1) on the host GPU
  # vs its documented filter (GPU preview blit fix, 2026-11-30). Run by WindowFilterHostGpuTest; macOS only.
  "$CXX" "${FLAGS[@]}" "$ROOT/core/tests/window_filter_gpu.cpp" -framework OpenGL -o "$BUILD/window_filter_gpu"
fi
# test_preview_dims: the GPU preview develops at exactly the CPU preview tier's size
# (app/src/main/cpp/gles/PreviewDims.h vs real developThumbnail runs).
"$CXX" "${FLAGS[@]}" -I"$ROOT/app/src/main/cpp/gles" "${INCLUDES[@]}" "$ROOT/core/tests/test_preview_dims.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_preview_dims"

# hr_measure <clip.mcraw> <frame> — highlight-recovery M0 (docs/HIGHLIGHT_RECOVERY_PLAN.md): where the sensor
# channels really clip (raw code pile-up vs metadata white, stage-3 detection hits/misses) on a real frame.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/hr_measure.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/hr_measure"
# hk_measure <clip.mcraw> [gainEv] [frames] — D3 adaptive Highlights knee: clip luma P85 + Highlights +-100
# change of the brightest 5% / 0.5% (old fixed knee vs the measured one). Run by hand, not a test.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/hk_measure.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/hk_measure"
# orient_dump <clip.mcraw> [out.ppm] — orientation inventory: per-frame orientation values + an un-rotated neutral middle frame.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/orient_dump.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/orient_dump"
# hr_levels <clip.mcraw> [step] — recoveryClipLevels over a frame sweep (per-camera verification).
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/hr_levels.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/hr_levels"
# hr_headroom <clip.mcraw> <frame> [x,y,w,h] — recovery headroom-cap measurement (distribution of estimate / clipped value).
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/hr_headroom.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/hr_headroom"
# hr_trace <clip.mcraw> <frame> [x y] [ev hl chroma nr] — per-stage trace of one pixel (the lilac-streak measurement).
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/hr_trace.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/hr_trace"
# hr_equivalence record|verify <dir> / bench [w h r] / benchdev <clip> <f> — byte-equality oracle for the
# recovery CPU reference (night A6): pins recoverClippedHighlights output bit-by-bit across reworks.
# Run by hand (`record` a baseline, `verify` it after the change); not a self-contained test.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/hr_equivalence.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/hr_equivalence"
# p5_compare <clip.mcraw> <frame> <maxDim> <outPrefix> — P5 old-vs-binned preview reduction on a real frame
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/p5_compare.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/p5_compare"
# image_stab_measure: image-stab numbers (S1..S3): stage timings, analysis of
# a real clip, acceleration/jerk + zoom-rate A/B plan sweep (with pan-speed
# percentiles and the section 3.10 confidence components), raw-vs-developed
# luma check, and the gyro cross-check (gyrocheck, hand-held clips 2026-11-24).
# Run by hand: `image_stab_measure bench|analyze|plan|lumacheck|gyrocheck|residual`.
# scale-test (S11a counterfactual, 2026-11-24): scale-policy plan sweep on a
# stored .ristab — free/lock/clamp records rewrite + both modes; the numbers
# behind docs/S11_ROBUSTNESS_NOTES.md, now reproducible.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/image_stab_measure.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/image_stab_measure"
# test_scale_tool: the scale-policy layer's honesty proofs (sandwich free ==
# original plan, lock surgically rewrites only logS, clamp band edges,
# record round trip lossless, lock frees the budget on drift-shaped records).
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_scale_tool.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_scale_tool"
# focus-fit (effective-focal calibration, S10 input): gyro-predicted pair
# translations vs the image measurements with the sync offset scanned and
# the focal scale k solved in closed form (linear-in-f translation); the
# boxed 1.216-1.22 slope finding of the gyro cross-check becomes a measured
# number.
# temporal_measure: Temporal NR round-2 measurement harness
# (docs/TEMPORAL_NR.md) — real-clip temporal noise std on a static region
# + synthetic moving-edge ghost metrics with a clean reference. Run by
# hand: `temporal_measure noise <clip.mcraw> <center> [strength]` /
# `temporal_measure ghost [strength]`; not a test.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/temporal_measure.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/temporal_measure"
# temporal_bench: D4 (night-e6b) frame-cost bench for temporalMergeCfa —
# real clip + binned 1080p twin, serial vs parallel, median/p90 over N
# runs, with the serial/parallel checksum bit-identity tripwire. Run by
# hand: `temporal_bench <clip.mcraw> [center] [runs]`; not a test.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/temporal_bench.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/temporal_bench"
# test_focus_fit: the focal-fit layer's recovery proofs (closed form recovers
# a known k, 1.0 passes through, noise widens the honest window, prediction
# scaling is exactly linear, Lost/outside pairs are gated out).
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_focus_fit.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_focus_fit"
# test_residual_analysis: the residual-decomposition legs' proofs (the
# region-fit edge stretch on a true rotation homography, the per-pair
# sync-jitter probe, the no-jitter control). Synthetic only.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_residual_analysis.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_residual_analysis"
# test_warp: Phase 5 CPU warp (warpFrame); runs from the repo root so
# it finds the STEPS/media/test fixtures (the cost-evidence case).
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_warp.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_warp"
# test_chain_slots: the GPU chain's pure slot planner (header-only, no GL;
# 2026-11-23 warp-slot regression).
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_chain_slots.cpp" \
  -o "$BUILD/test_chain_slots"
# test_parity_diag: the A5 parity-diagnosis histogram planner
# (header-only, no GL; owner request 2026-11-23, guide A5 step 1 — the
# fragment parity harness's mismatch-population buckets and logcat line
# shapes run on desktop, no CORE_OBJS for the same reason the chain
# planner's test needs none).
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_parity_diag.cpp" \
  -o "$BUILD/test_parity_diag"
# test_stats_ring: the GPU preview stats readback 2-slot fence-ring planner
# (header-only, no GL; 2026-11-23 owner request, guide A1 — the async
# readback ring's decisions run on desktop, no CORE_OBJS for the same
# reason the chain planner's test needs none).
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_stats_ring.cpp" \
  -o "$BUILD/test_stats_ring"
# test_gpu_crop_map: the GPU window pass's crop/straighten frame plan
# (header-only, no GL; 2026-11-23 owner request, guide A2 — the cropped
# output dims, the auto-zoom and the cos/sin pair are pure, so their
# invariants run on desktop, no CORE_OBJS for the same reason the ring
# planner's test needs none).
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_gpu_crop_map.cpp" \
  -o "$BUILD/test_gpu_crop_map"
# test_optical_sync: GY-04 optical sync refinement; the synthetic
# ground-truth suite always runs, the real-clip evidence case is
# RAWEDIT_REALCLIP-gated (2 GB fixtures). Runs from the repo root so it
# finds the STEPS/media/test fixtures.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_optical_sync.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_optical_sync"
# test_image_stab: image-based stabilization core (S1 pairwise motion;
# synthetic ground truth only, no fixtures, no cwd needs).
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_image_stab.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_image_stab"
# test_rawstats: RAW histogram stats (feature N6) on synthetic CFA
# fixtures — no cwd needs.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_rawstats.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_rawstats"
# test_raw_diagnostics: D0 RAW diagnostics (levels, peaks, plateau verdict) on
# synthetic frames reproducing the hr_levels numbers. No cwd needs.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_raw_diagnostics.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_raw_diagnostics"
# test_yuv: byte-exact RGB888->I420 contract with export/YuvConverter.kt
# (NEON path runs on arm64 hosts, so NEON-vs-scalar is proven here too).
# -ffp-contract=off matches the Yuv.cpp build: the reference formulas in
# the test must round exactly like the Kotlin float ops.
"$CXX" "${FLAGS[@]}" -ffp-contract=off "${INCLUDES[@]}" "$ROOT/core/tests/test_yuv.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_yuv"
# test_yuv422: WP 8.2 ProRes 10-bit 4:2:2 / 4:4:4 converter (grey ramp, BT.2020).
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_yuv422.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_yuv422"
# test_color: managed LUT color model (gamuts, transfers, CAT, compiled
# bindings, evaluateManagedLut) on synthetic fixtures — no cwd needs.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_color.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_color"
# test_color_model: color model v2 (F1-1) — DI/DWG glue, the K1 gate
# (709->DWG->709 round trip, develop keeps negative values) and the CPU node
# reference. Synthetic only, no cwd needs.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_color_model.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_color_model"
# test_opendrt: OpenDRT v1.1.0 C++ reference (F1-4) against the Klipp
# reference vectors in core/tests/data (runs from the repo root).
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_opendrt.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_opendrt"
# test_opendrt_async: the async bake manager (F1-8e), synthetic only.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_opendrt_async.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_opendrt_async" -pthread
# test_gpu_nodes_logic: color model v2 F1-5's headless parity proofs - the
# NodeParcel decode, the shader-order node math on the parcel's packs, the
# curve-atlas sampling contract and the DI encode/decode pair, all against
# the CPU reference (the GPU pass itself is Android-only).
"$CXX" "${FLAGS[@]}" -I"$ROOT/app/src/main/cpp/gles" "${INCLUDES[@]}" \
  "$ROOT/core/tests/test_gpu_nodes_logic.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_gpu_nodes_logic"
# test_node_chain_wire: color model v2 F1-6's wire decode - the NodeChainWire
# mirror pair's C++ half (record-by-record fidelity, the honest refusals,
# and decode -> compileNode equality so the wire cannot change what the
# chain computes).
"$CXX" "${FLAGS[@]}" -I"$ROOT/app/src/main/cpp/gles" "${INCLUDES[@]}" \
  "$ROOT/core/tests/test_node_chain_wire.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_node_chain_wire"
# test_resample: E5-B streaming resampler + stereo/mono downmix core
# (unwired filmcraft audio-dsp port) — synthetic only, no cwd needs.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_resample.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_resample"
# test_dynamics: E5-C compressor/gate/limiter port (unwired filmcraft
# audio-dsp vectors) — the crate's dynamics.rs suite plus the port's
# block-size invariance, NaN/silence safety and ceiling vectors.
# -ffp-contract=off matches the Dynamics.cpp build so the test's
# expected values round the way the port does (Yuv.cpp precedent).
"$CXX" "${FLAGS[@]}" -ffp-contract=off "${INCLUDES[@]}" "$ROOT/core/tests/test_dynamics.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_dynamics"
# test_ducking: E5-C offline ducking analysis port (unwired filmcraft
# audio-dsp vectors) — envelope/activity/keyframes, synthetic only.
"$CXX" "${FLAGS[@]}" -ffp-contract=off "${INCLUDES[@]}" "$ROOT/core/tests/test_ducking.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_ducking"
# test_audio_fx: the E5-C skeleton (ParamSpec/ParamValues/Smoothed) —
# the crate's smooth.rs suite plus sanitize/clamp semantics vectors.
"$CXX" "${FLAGS[@]}" -ffp-contract=off "${INCLUDES[@]}" "$ROOT/core/tests/test_audio_fx.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_audio_fx"
# bench_develop: M1 developCpu serial-vs-parallel measurement on the real
# clip. The measured case is RAWEDIT_REALCLIP-gated (2 GB fixture, decode
# is slow); without the gate the doctest prints a SKIP line. Runs from the
# repo root so the default RAWEDIT_CLIP path resolves.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/bench_develop.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/bench_develop"
# test_loudness: BS.1770-4 / EBU R128 meter + true-peak port (E5-A first
# half, filmcraft audio-dsp vectors). Synthetic signals only, no cwd
# needs. -ffp-contract=off matches the Loudness.cpp build so the test's
# expected values round the same way the port does (Yuv.cpp precedent).
"$CXX" "${FLAGS[@]}" -ffp-contract=off "${INCLUDES[@]}" "$ROOT/core/tests/test_loudness.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_loudness"
# test_audio_normalize: E5 loudness normalization chain (night D2) —
# target convergence, honest skips, the peak-limited clamp and
# determinism, on synthetic signals. -ffp-contract=off matches the
# AudioNormalize.cpp build (the Loudness.cpp precedent).
"$CXX" "${FLAGS[@]}" -ffp-contract=off "${INCLUDES[@]}" "$ROOT/core/tests/test_audio_normalize.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_audio_normalize"
# test_audio_reshape: the E5-B 16-bit reshape boundary (night G1) — the
# identity copy, the BS.775 fold at the 16-bit seam, the rate-ratio
# frame counts and determinism, on synthetic signals. -ffp-contract=off
# matches the AudioReshape.cpp build.
"$CXX" "${FLAGS[@]}" -ffp-contract=off "${INCLUDES[@]}" "$ROOT/core/tests/test_audio_reshape.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_audio_reshape"
# test_develop_stripes: the striped encoded-develop proofs (night A7,
# 2026-11-26) — stripe plan coverage, stripes == whole frame bit-exact at
# every stripe size with the full windowed stage set, the margin's
# load-bearing proof, 10-bit P010, planar I420, LUT/chain tails. The 8K
# completion case is gated behind RAWEDIT_BIGSTRIPE=1 (minutes); the 8K
# equality + peak-RSS numbers live in stripe_measure's hand-run record.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_develop_stripes.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_develop_stripes"
# test_glitter: opt-in glitter suppression (stage 8b) - OFF bit-identical to
# main (frozen hashes, synthetic + real slice when the clip is on disk) and
# the ON behaviour proofs.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_glitter.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_glitter"
# stripe_measure <whole|striped|equal> [w h]: the A7 hand-run driver —
# synthetic 8K default, whole vs striped peak-RSS via /usr/bin/time -l,
# `equal` proves the byte-exact full pipeline at 8K. Run by hand from the
# repo root, like bp_measure/hr_measure.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/stripe_measure.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/stripe_measure"
# test_cube_export: E7 grade -> .cube bake + writer — format bytes,
# identity bake, baked-vs-direct error (exact lattice + trilinear),
# nodes/OpenDRT output, the honest refusals, determinism. Synthetic only.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_cube_export.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_cube_export"

# test_golden_frames: WP 0.3 golden frame harness - a fixed synthetic frame
# through the existing node / legacy-stage / LUT / OpenDRT paths, compared to
# core/tests/golden/data/*.golden (docs/GOLDEN_FRAMES.md). Normal mode only
# compares (a missing golden fails); RITIM_GOLDEN_UPDATE=1 regenerates.
# Synthetic only; the data dir is resolved from the source path, no cwd needs.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/golden/test_golden_frames.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_golden_frames"

# test_film_stage: WP 6.3 film per-pixel stage — the shared format vector's
# samples (the FilmLut3D.sample CPU reference), the knobs, the project
# stage's forced display encode. Synthetic only (D13); film_stage_eval is
# the gate helper that holds the stage to the local goldens (gpu tier).
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_film_stage.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_film_stage"
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/film_stage_eval.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/film_stage_eval"
# test_graphics_over: WP 1.5 graphics over the delivery frame (plan D4) -
# PQ graphics white and the alpha-0 bit-identity. Synthetic only.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_graphics_over.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_graphics_over"
# test_ml_tiling: WP 11.1 ML denoise tiling - blend weights sum to 1 and the
# identity model at strength 1 returns the input. Synthetic, no runtime.
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_ml_tiling.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_ml_tiling"

if [[ "${1:-}" == "--no-tests" ]]; then
  echo "== done (tests skipped): $BUILD/rawcli =="
  exit 0
fi

echo "== running test_source =="
"$BUILD/test_source"
echo "== running test_dng_sequence_source =="
"$BUILD/test_dng_sequence_source"
echo "== running test_dng_reader =="
"$BUILD/test_dng_reader"
# test_highlights_local: Highlights as local tone mapping (monotone, CPU == GLSL twin <= 1 LSB, halo, bypass).
"$CXX" "${FLAGS[@]}" "${INCLUDES[@]}" "$ROOT/core/tests/test_highlights_local.cpp" \
  "${CORE_OBJS[@]}" "${DECODED_OBJS[@]}" -o "$BUILD/test_highlights_local"
echo "== running test_develop =="
"$BUILD/test_develop"
echo "== running test_noise =="
"$BUILD/test_noise"
echo "== running test_transfer =="
(cd "$ROOT" && "$BUILD/test_transfer")
echo "== running test_dng =="
"$BUILD/test_dng"
echo "== running test_dng_sequence =="
"$BUILD/test_dng_sequence"
echo "== running test_fixture_writers =="
"$BUILD/test_fixture_writers"
echo "== running test_dcp =="
"$BUILD/test_dcp"
echo "== running test_lut =="
(cd "$ROOT" && "$BUILD/test_lut")
echo "== running test_highlight_recovery =="
"$BUILD/test_highlight_recovery"
echo "== running test_highlight_reconstruction =="
"$BUILD/test_highlight_reconstruction"
echo "== running test_recovery_clip_levels =="
"$BUILD/test_recovery_clip_levels"
echo "== running test_raw_levels =="
"$BUILD/test_raw_levels"
echo "== running test_highlight_knee =="
"$BUILD/test_highlight_knee"
echo "== running test_screen_orientation =="
(cd "$ROOT" && "$BUILD/test_screen_orientation")
echo "== running test_gyro =="
(cd "$ROOT" && "$BUILD/test_gyro")
echo "== running test_orientation =="
"$BUILD/test_orientation"
echo "== running test_orientation_estimate =="
(cd "$ROOT" && "$BUILD/test_orientation_estimate")
echo "== running test_thumbnail =="
(cd "$ROOT" && "$BUILD/test_thumbnail")
echo "== running test_sync =="
(cd "$ROOT" && "$BUILD/test_sync")
echo "== running test_temporal =="
"$BUILD/test_temporal"
echo "== running test_stabilization =="
(cd "$ROOT" && "$BUILD/test_stabilization")
echo "== running test_warp =="
(cd "$ROOT" && "$BUILD/test_warp")
echo "== running test_chain_slots =="
"$BUILD/test_chain_slots"
echo "== running test_parity_diag =="
"$BUILD/test_parity_diag"
echo "== running test_stats_ring =="
"$BUILD/test_stats_ring"
echo "== running test_gpu_crop_map =="
"$BUILD/test_gpu_crop_map"
echo "== running test_optical_sync =="
(cd "$ROOT" && "$BUILD/test_optical_sync")
echo "== running test_image_stab =="
"$BUILD/test_image_stab"
echo "== running test_scale_tool =="
"$BUILD/test_scale_tool"
echo "== running test_focus_fit =="
"$BUILD/test_focus_fit"
echo "== running test_residual_analysis =="
"$BUILD/test_residual_analysis"
echo "== running test_rawstats =="
"$BUILD/test_rawstats"
echo "== running test_raw_diagnostics =="
"$BUILD/test_raw_diagnostics"
echo "== running test_yuv =="
"$BUILD/test_yuv"
echo "== running test_yuv422 =="
"$BUILD/test_yuv422"
echo "== running test_color =="
"$BUILD/test_color"
echo "== running test_color_model =="
"$BUILD/test_color_model"
echo "== running test_opendrt =="
(cd "$ROOT" && "$BUILD/test_opendrt")
echo "== running test_opendrt_async =="
"$BUILD/test_opendrt_async"
echo "== running test_preview_dims =="
"$BUILD/test_preview_dims"
echo "== running test_gpu_nodes_logic =="
"$BUILD/test_gpu_nodes_logic"
echo "== running test_node_chain_wire =="
"$BUILD/test_node_chain_wire"
echo "== running test_loudness =="
"$BUILD/test_loudness"
echo "== running test_audio_normalize =="
"$BUILD/test_audio_normalize"
echo "== running test_audio_reshape =="
"$BUILD/test_audio_reshape"
echo "== running test_highlights_local =="
"$BUILD/test_highlights_local"

echo "== running test_develop_stripes =="
"$BUILD/test_develop_stripes"
echo "== running test_glitter =="
"$BUILD/test_glitter"
echo "== running test_resample =="
"$BUILD/test_resample"
echo "== running test_audio_normalize =="
"$BUILD/test_audio_normalize"
echo "== running test_audio_reshape =="
"$BUILD/test_audio_reshape"
echo "== running test_dng_sequence =="
"$BUILD/test_dng_sequence"
echo "== running test_dynamics =="
"$BUILD/test_dynamics"
echo "== running test_ducking =="
"$BUILD/test_ducking"
echo "== running test_audio_fx =="
"$BUILD/test_audio_fx"
echo "== running test_cube_export =="
"$BUILD/test_cube_export"
echo "== running test_golden_frames =="
"$BUILD/test_golden_frames"
echo "== running test_film_stage =="
"$BUILD/test_film_stage"
echo "== running test_stack =="
"$BUILD/test_stack"
echo "== running test_graphics_over =="
"$BUILD/test_graphics_over"
echo "== running test_ml_tiling =="
"$BUILD/test_ml_tiling"
echo "== running bench_develop (real-clip case needs RAWEDIT_REALCLIP=1) =="
(cd "$ROOT" && "$BUILD/bench_develop")
echo "== film reference (WP 6.1; skipped when no local reference) =="
FILM_STAGE_EVAL="$BUILD/film_stage_eval" bash "$ROOT/tools/film-ref/gate.sh"

echo
echo "ALL TESTS DONE. Binaries in $BUILD:"
ls -la "$BUILD" | grep -E "rawcli|test_"
