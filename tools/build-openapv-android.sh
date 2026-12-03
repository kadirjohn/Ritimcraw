#!/usr/bin/env bash
# Build the OpenAPV static library that Ritimcraw links for the software APV
# encoder (feature-expansion WP 8.3, decision D10: APV on API 36+, the
# hardware MediaCodec encoder first, this library as the fallback).
#
# OpenAPV is BSD-3-Clause. Only the encoder/decoder library is built (no
# command-line apps, no shared library); arm64-v8a only, NEON kernels on.
#
# Sources are fetched into a cache outside the repository
# (${RITIMCRAW_DEV_CACHE:-~/.ritimcraw-dev}/openapv); only the public header,
# the static library, BUILD_INFO.txt and the license text land in
# third_party/openapv/. The script is idempotent: every run configures and
# builds from a clean build directory against the pinned commit and writes the
# same BUILD_INFO.txt (no dates; the library sha256 is part of it, so a second
# run also proves the build is reproducible).
#
# Usage: tools/build-openapv-android.sh           (ANDROID_HOME or
#        ANDROID_NDK_HOME must point at the SDK / the NDK of app/build.gradle.kts)
# Needs: git, the SDK's CMake (the version app/build.gradle.kts pins), network
# on the first run.
set -euo pipefail

OAPV_VERSION="1.1.3.0"
OAPV_TAG="v${OAPV_VERSION}"
OAPV_COMMIT="b4ff69856b4c3e8849df431ee3db54fd535f9bf3"
OAPV_GIT="https://github.com/AcademySoftwareFoundation/openapv.git"
ABI="arm64-v8a"

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
GRADLE_FILE="$REPO_ROOT/app/build.gradle.kts"
OUT="$REPO_ROOT/third_party/openapv"

die() { echo "build-openapv-android: $*" >&2; exit 1; }

# --- toolchain: the NDK, minSdk and CMake the app itself builds with ---------
NDK_VERSION="$(sed -n 's/^ *ndkVersion *= *"\([^"]*\)".*/\1/p' "$GRADLE_FILE" | head -n1)"
API_LEVEL="$(sed -n 's/^ *minSdk *= *\([0-9][0-9]*\).*/\1/p' "$GRADLE_FILE" | head -n1)"
CMAKE_VERSION="$(sed -n 's/^ *version *= *"\([0-9.]*\)".*/\1/p' "$GRADLE_FILE" | head -n1)"
[ -n "$NDK_VERSION" ] || die "no ndkVersion in $GRADLE_FILE"
[ -n "$API_LEVEL" ] || die "no minSdk in $GRADLE_FILE"
[ -n "$CMAKE_VERSION" ] || die "no cmake version in $GRADLE_FILE"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
if [ -n "${ANDROID_NDK_HOME:-}" ] && [ -d "$ANDROID_NDK_HOME" ]; then
    NDK="$ANDROID_NDK_HOME"
else
    NDK="$SDK/ndk/$NDK_VERSION"
fi
[ -f "$NDK/source.properties" ] || die "NDK $NDK_VERSION not found at $NDK"
NDK_REVISION="$(sed -n 's/^Pkg.Revision *= *//p' "$NDK/source.properties" | tr -d '\r')"
[ "$NDK_REVISION" = "$NDK_VERSION" ] || die "NDK at $NDK is $NDK_REVISION, app needs $NDK_VERSION"
CMAKE="$SDK/cmake/$CMAKE_VERSION/bin/cmake"
[ -x "$CMAKE" ] || CMAKE="$(command -v cmake || true)"
[ -n "$CMAKE" ] || die "no cmake (SDK cmake/$CMAKE_VERSION or PATH)"

# --- sources: pinned commit in the cache -------------------------------------
CACHE="${RITIMCRAW_DEV_CACHE:-$HOME/.ritimcraw-dev}/openapv"
SRC="$CACHE/openapv-$OAPV_TAG"
mkdir -p "$CACHE"
if [ -d "$SRC/.git" ] && [ "$(git -C "$SRC" rev-parse HEAD 2>/dev/null)" = "$OAPV_COMMIT" ] \
        && [ -z "$(git -C "$SRC" status --porcelain)" ]; then
    echo "== source: cached $SRC"
else
    echo "== source: cloning $OAPV_TAG"
    rm -rf "$SRC"
    git -c advice.detachedHead=false clone --quiet --depth 1 --branch "$OAPV_TAG" "$OAPV_GIT" "$SRC"
fi
[ "$(git -C "$SRC" rev-parse HEAD)" = "$OAPV_COMMIT" ] || die "tag $OAPV_TAG is not commit $OAPV_COMMIT"
HDR_VERSION="$(sed -nE 's/^#define OAPV_VER_(APISET|MAJOR|MINOR|PATCH) +\(([0-9]+)\).*/\2/p' "$SRC/inc/oapv.h" | paste -sd. -)"
[ "$HDR_VERSION" = "$OAPV_VERSION" ] || die "inc/oapv.h says $HDR_VERSION, expected $OAPV_VERSION"
grep -q "Redistribution and use in source and binary forms" "$SRC/LICENSE" || die "LICENSE is not BSD-3"

# --- configure + build from a clean directory --------------------------------
BUILD="$CACHE/build-$ABI"
rm -rf "$BUILD"
mkdir -p "$BUILD"

# The source and build paths are mapped away so no machine path lands in the
# objects (reproducible library bytes across checkouts / users).
PREFIX_MAP="-ffile-prefix-map=$SRC=openapv -ffile-prefix-map=$BUILD=build -ffile-prefix-map=$NDK=ndk"
CMAKE_ARGS=(
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake"
    -DANDROID_ABI="$ABI"
    -DANDROID_PLATFORM="android-$API_LEVEL"
    -DCMAKE_BUILD_TYPE=Release
    -DOAPV_BUILD_APPS=OFF
    -DOAPV_BUILD_SHARED_LIB=OFF
    -DOAPV_BUILD_STATIC_LIB=ON
    -DARM=TRUE
)
echo "== configure"
"$CMAKE" -S "$SRC" -B "$BUILD" -G "Unix Makefiles" "${CMAKE_ARGS[@]}" \
    -DCMAKE_C_FLAGS="$PREFIX_MAP" > "$BUILD/configure.out" 2>&1 \
    || { tail -n 40 "$BUILD/configure.out" >&2; die "configure failed"; }

JOBS="$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)"
echo "== build -j$JOBS"
"$CMAKE" --build "$BUILD" --target oapv -j "$JOBS" > "$BUILD/make.out" 2>&1 \
    || { tail -n 40 "$BUILD/make.out" >&2; die "build failed"; }
LIB="$BUILD/lib/liboapv.a"
[ -f "$LIB" ] || die "no $LIB"
# NEON kernels must be in (the ARM path of src/CMakeLists.txt).
"$NDK/toolchains/llvm/prebuilt/"*/bin/llvm-nm "$LIB" 2>/dev/null | grep -qi "neon" || die "no NEON kernels in liboapv.a"

# --- copy into the repository ------------------------------------------------
echo "== install into $OUT"
rm -rf "$OUT/include" "$OUT/lib"
mkdir -p "$OUT/include/oapv" "$OUT/lib/$ABI"
cp "$SRC/inc/oapv.h" "$OUT/include/oapv/oapv.h"
# Debug info is dropped (the app links release objects; the NDK adds -g by default).
"$NDK/toolchains/llvm/prebuilt/"*/bin/llvm-strip --strip-debug -o "$OUT/lib/$ABI/liboapv.a" "$LIB"
cp "$SRC/LICENSE" "$OUT/LICENSE"

sha() { shasum -a 256 "$1" | cut -d' ' -f1; }
CC_VERSION="$("$NDK/toolchains/llvm/prebuilt/"*/bin/clang --version | head -n1)"
{
    echo "OpenAPV build for Ritimcraw (tools/build-openapv-android.sh)"
    echo
    echo "version:   $OAPV_VERSION"
    echo "tag:       $OAPV_TAG"
    echo "commit:    $OAPV_COMMIT"
    echo "source:    $OAPV_GIT"
    echo "license:   BSD-3-Clause"
    echo "abi:       $ABI"
    echo "api level: $API_LEVEL"
    echo "ndk:       $NDK_VERSION"
    echo "compiler:  $CC_VERSION"
    echo
    echo "cmake:     ${CMAKE_ARGS[*]}" | sed "s#$NDK#\$NDK#g"
    echo "consumers: compile with -DOAPV_STATIC_DEFINE (static library, no export header)"
    echo
    echo "sha256:"
    echo "  $(sha "$OUT/lib/$ABI/liboapv.a")  lib/$ABI/liboapv.a"
    echo "  $(sha "$OUT/include/oapv/oapv.h")  include/oapv/oapv.h"
    echo "  $(sha "$OUT/LICENSE")  LICENSE"
} > "$OUT/BUILD_INFO.txt"

echo "== done"
cat "$OUT/BUILD_INFO.txt"
du -sh "$OUT/lib/$ABI"/*.a
