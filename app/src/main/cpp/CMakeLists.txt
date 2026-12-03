# JNI bridge for librawedit_jni.so.
# Adds ../../../../core (which builds the vendored motioncam-decoder as a
# static lib) and links rawedit into the shared library.

cmake_minimum_required(VERSION 3.22.1)
project(rawedit_jni CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Always optimize the native pipeline, including Debug builds (owner finding
# 2026-11-10: AGP passes NO -O flag for the debug native build type — its
# CMAKE_CXX_FLAGS_DEBUG is empty in the cache — so clang defaults to -O0 and
# the develop/demosaic loops ran 5-10x slower than they should (device
# measure: 97-158 ms cached slider renders, ~1 fps playback at 720 px; the
# same Mac-side real-clip test: ~314 ms/frame at -O0 vs ~9.4 ms at -O2).
# Appended AFTER any existing flags so it wins over the empty debug set;
# debug info is unaffected (-O2 does not remove -g). The flag is set BEFORE
# add_subdirectory so the core and the vendored decoder targets inherit it.
add_compile_options(-O2)

# core/ builds rawedit + motioncam_decoder from third_party/.
add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../../../../core ${CMAKE_CURRENT_BINARY_DIR}/rawedit-core)

add_library(rawedit_jni SHARED jni_bridge.cpp)
# jni_bridge.cpp's nativeRgbRotateScale blends with the same double
# multiply-add chain as RgbScale.blend (Kotlin): a compiler FMA contraction
# would single-round where the Kotlin ops double-round and the twin would
# stop being byte-exact on arm64. This TU alone opts out (the core/src/
# Yuv.cpp precedent, core/CMakeLists.txt) — existing bridge functions keep
# their codegen unchanged.
set_source_files_properties(jni_bridge.cpp PROPERTIES
    COMPILE_OPTIONS "-ffp-contract=off")
# gles/ is the deliverable-C GPU groundwork: the EGL context (grafika
# EglCore topology), the capability probe and the single-frame demosaic
# parity harness, reached through the bridge's stateless probes. It is
# Android-only (EGL/GLES headers exist only in the NDK) — the desktop
# build never compiles this target.
target_sources(rawedit_jni PRIVATE gles/GlesPipeline.cpp)
# gles/GlesDevelopSession.cpp is M3 commit (a): the production develop
# session (persistent EGL context + programs on one dedicated GL thread,
# immutable storage, per-frame glTexSubImage2D uploads) beside the
# one-shot parity harness. Same Android-only rule as GlesPipeline.cpp.
target_sources(rawedit_jni PRIVATE gles/GlesDevelopSession.cpp)
# gles/GlesPreviewSession.cpp is M4 commit (a): the production preview
# session (the M3 develop session's pattern + a window-capable EGL config
# and the surface job, serving the SurfaceView preview). Same Android-only
# rule as GlesPipeline.cpp.
target_sources(rawedit_jni PRIVATE gles/GlesPreviewSession.cpp)
# gles/GpuDevelopPipeline.cpp is the shared GPU develop pipeline: the
# develop chain (the chain+store programs, their uniforms, the textures/
# FBOs, the LUT revision cache, the once-per-resolution allocation and the
# draw sequence) as ONE reusable object both production sessions own an
# instance of and delegate to — the chain body lives there and nowhere
# else. Same Android-only rule as GlesPipeline.cpp.
target_sources(rawedit_jni PRIVATE gles/GpuDevelopPipeline.cpp)
# gles/EncodedYuvPass.cpp (+ jni_encoded_yuv.cpp) is E0b-2: the GPU twin of developEncoded's first stage,
# headless, proven against the CPU oracle by an instrumentation test. Android-only like the rest of gles/.
target_sources(rawedit_jni PRIVATE gles/EncodedYuvPass.cpp jni_encoded_yuv.cpp jni_proxy_yuv.cpp)
# gles/TimelineCompositor.cpp (+ jni_compositor.cpp) is feature-expansion WP 1.2: the layered composite's
# own pbuffer context and passes (shader text: gles/CompositorShaders.h). Android-only like the rest of gles/.
target_sources(rawedit_jni PRIVATE gles/TimelineCompositor.cpp jni_compositor.cpp)
# jni_dcp.cpp is feature-expansion WP 6.4: the GpuParity dcpParity case (GPU develop with a DCP profile
# vs developCpu with Grade::dcp). Same Android-only rule as GlesPipeline.cpp.
target_sources(rawedit_jni PRIVATE jni_dcp.cpp)
# jni_graphics.cpp is feature-expansion WP 1.5: the CPU graphics-over pass on delivery frames
# (core GraphicsOver.h). Pure CPU, no GL.
target_sources(rawedit_jni PRIVATE jni_graphics.cpp)
# jni_prores.cpp + prores/ProResEncoder.cpp are feature-expansion WP 8.2: the ProRes .mov writer (prores_ks +
# PCM through the minimal FFmpeg below, a custom fd AVIOContext) and the core Yuv422 doors. Without FFmpeg
# for the ABI they compile to "unavailable" stubs (RITIM_HAVE_FFMPEG=0).
target_sources(rawedit_jni PRIVATE jni_prores.cpp prores/ProResEncoder.cpp)
# jni_apv.cpp + apv/ApvSoftEncoder.cpp are feature-expansion WP 8.3: the APV export's P210 packer (hardware
# MediaCodec input) and the OpenAPV software encoder (below). Without OpenAPV for the ABI the encoder compiles
# to "unavailable" stubs (RITIM_HAVE_OPENAPV=0); the packer has no dependency.
target_sources(rawedit_jni PRIVATE jni_apv.cpp apv/ApvSoftEncoder.cpp)
# log is the Android log library: the bridge's debug-gated "ritim-stab"
# stabilization measurement line (__android_log_print, audit fix
# 2026-11-12) needs it. Release builds never call it (the flag stays
# false), but the symbol must resolve in both build types. EGL + GLESv3
# carry the deliverable-C probes (EglSession + the compute dispatch).
# android carries ANativeWindow_fromSurface (M4 commit a: the preview
# session's window surface).
target_link_libraries(rawedit_jni PRIVATE rawedit log android EGL GLESv3)

# Minimal LGPL FFmpeg (feature-expansion WP 8.1, D10): avformat + avcodec +
# avutil with only the prores_ks / pcm_s16le / pcm_s24le encoders and the mov
# muxer, built by tools/build-ffmpeg-android.sh into third_party/ffmpeg-min
# (see its BUILD_INFO.txt). Linked statically; optional per ABI: when the
# libraries for ANDROID_ABI are absent the library builds without FFmpeg and
# RITIM_HAVE_FFMPEG is 0 (ProRes export off; prores/ProResEncoder.cpp then
# builds its stubs and NativeSource.proResAvailable() reports false).
set(RITIM_FFMPEG_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/ffmpeg-min)
set(RITIM_FFMPEG_LIBDIR ${RITIM_FFMPEG_DIR}/lib/${ANDROID_ABI})
if(EXISTS ${RITIM_FFMPEG_LIBDIR}/libavformat.a AND EXISTS ${RITIM_FFMPEG_LIBDIR}/libavcodec.a
        AND EXISTS ${RITIM_FFMPEG_LIBDIR}/libavutil.a)
    foreach(lib avformat avcodec avutil)
        add_library(ffmpeg_${lib} STATIC IMPORTED)
        set_target_properties(ffmpeg_${lib} PROPERTIES IMPORTED_LOCATION ${RITIM_FFMPEG_LIBDIR}/lib${lib}.a)
    endforeach()
    # avformat -> avcodec -> avutil: dependents first for the static link order.
    target_include_directories(rawedit_jni SYSTEM PRIVATE ${RITIM_FFMPEG_DIR}/include)
    target_link_libraries(rawedit_jni PRIVATE ffmpeg_avformat ffmpeg_avcodec ffmpeg_avutil m)
    target_compile_definitions(rawedit_jni PRIVATE RITIM_HAVE_FFMPEG=1)
    message(STATUS "Ritimcraw: FFmpeg (ProRes) linked for ${ANDROID_ABI}")
else()
    target_compile_definitions(rawedit_jni PRIVATE RITIM_HAVE_FFMPEG=0)
    message(STATUS "Ritimcraw: no FFmpeg libraries for ${ANDROID_ABI} - ProRes export off")
endif()

# OpenAPV 1.1.3.0 (feature-expansion WP 8.3, D10): the software APV encoder
# behind the hardware MediaCodec one (API 36+), BSD-3-Clause, built by
# tools/build-openapv-android.sh into third_party/openapv (see its
# BUILD_INFO.txt). Linked statically; optional per ABI like FFmpeg: without
# the library for ANDROID_ABI, RITIM_HAVE_OPENAPV is 0 and the software APV
# fallback reports unavailable (the hardware path is unaffected).
set(RITIM_OPENAPV_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/openapv)
if(EXISTS ${RITIM_OPENAPV_DIR}/lib/${ANDROID_ABI}/liboapv.a AND EXISTS ${RITIM_OPENAPV_DIR}/include/oapv/oapv.h)
    add_library(openapv STATIC IMPORTED)
    set_target_properties(openapv PROPERTIES IMPORTED_LOCATION ${RITIM_OPENAPV_DIR}/lib/${ANDROID_ABI}/liboapv.a)
    target_include_directories(rawedit_jni SYSTEM PRIVATE ${RITIM_OPENAPV_DIR}/include)
    target_link_libraries(rawedit_jni PRIVATE openapv m)
    target_compile_definitions(rawedit_jni PRIVATE RITIM_HAVE_OPENAPV=1 OAPV_STATIC_DEFINE)
    message(STATUS "Ritimcraw: OpenAPV (software APV) linked for ${ANDROID_ABI}")
else()
    target_compile_definitions(rawedit_jni PRIVATE RITIM_HAVE_OPENAPV=0)
    message(STATUS "Ritimcraw: no OpenAPV for ${ANDROID_ABI} - software APV export off")
endif()

# LiteRT 2.4.1 (feature-expansion WP 11.1, D12): ML noise reduction runtime,
# prebuilt and unmodified in third_party/litert (see its BUILD_INFO.txt).
# Only the C API headers are compiled against (an INTERFACE imported target);
# ml/MlDenoiser.cpp opens libLiteRt.so with dlopen on first ML use, so
# librawedit_jni.so has no link-time dependency on it and the app never loads
# it unless ML is used. The two .so files reach the APK as jniLibs
# (app/build.gradle.kts). Optional per ABI like FFmpeg: without the headers or
# the runtime for ANDROID_ABI, RITIM_HAVE_LITERT is 0 and MlDenoiser::create
# reports Unsupported.
set(RITIM_LITERT_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/litert)
target_sources(rawedit_jni PRIVATE ml/MlDenoiser.cpp)
# jni_ml.cpp is WP 11.3: the JNI door (create / denoise Working16, RGB888, float / info / release).
target_sources(rawedit_jni PRIVATE jni_ml.cpp)
if(EXISTS ${RITIM_LITERT_DIR}/include/litert/c/litert_compiled_model.h
        AND EXISTS ${RITIM_LITERT_DIR}/jni/${ANDROID_ABI}/libLiteRt.so)
    add_library(litert_c_api INTERFACE IMPORTED)
    set_target_properties(litert_c_api PROPERTIES
        INTERFACE_INCLUDE_DIRECTORIES ${RITIM_LITERT_DIR}/include)
    target_link_libraries(rawedit_jni PRIVATE litert_c_api dl)
    target_compile_definitions(rawedit_jni PRIVATE RITIM_HAVE_LITERT=1)
    message(STATUS "Ritimcraw: LiteRT (ML noise reduction) available for ${ANDROID_ABI}")
else()
    target_compile_definitions(rawedit_jni PRIVATE RITIM_HAVE_LITERT=0)
    message(STATUS "Ritimcraw: no LiteRT for ${ANDROID_ABI} - ML noise reduction off")
endif()
