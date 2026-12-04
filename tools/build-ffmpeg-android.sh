#!/usr/bin/env bash
# Build the minimal LGPL FFmpeg that Ritimcraw links for ProRes export
# (feature-expansion WP 8.1, decision D10).
#
# Only three libraries (avutil, avcodec, avformat), one video encoder
# (prores_ks), two audio encoders (pcm_s16le, pcm_s24le) and one muxer (mov).
# No --enable-gpl / --enable-version3 / --enable-nonfree: the result stays
# LGPL-2.1-or-later, which the script checks in the generated config.h.
#
# Sources are fetched into a cache outside the repository
# (${RITIMCRAW_DEV_CACHE:-~/.ritimcraw-dev}/ffmpeg); only the public headers,
# the static libraries, BUILD_INFO.txt and the LGPL text land in
# third_party/ffmpeg-min/. The script is idempotent: every run configures and
# builds from a clean build directory against the pinned commit and writes the
# same BUILD_INFO.txt (it carries no dates; the library sha256 values are
# part of it, so a second run also proves the build is reproducible).
#
# Usage: tools/build-ffmpeg-android.sh            (ANDROID_HOME or
#        ANDROID_NDK_HOME must point at the SDK / the NDK of app/build.gradle.kts)
# Needs: git, make, a host cc (configure runs a few host checks), network on
# the first run.
set -euo pipefail

FFMPEG_VERSION="8.0.4"
FFMPEG_TAG="n${FFMPEG_VERSION}"
FFMPEG_COMMIT="254f19d922331abe208bd4f0b7df0fb0d493fd4a"
FFMPEG_GIT="https://github.com/FFmpeg/FFmpeg.git"
ABI="arm64-v8a"

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
GRADLE_FILE="$REPO_ROOT/app/build.gradle.kts"
OUT="$REPO_ROOT/third_party/ffmpeg-min"

die() { echo "build-ffmpeg-android: $*" >&2; exit 1; }

# --- toolchain: the NDK version and minSdk the app itself builds with -------
NDK_VERSION="$(sed -n 's/^ *ndkVersion *= *"\([^"]*\)".*/\1/p' "$GRADLE_FILE" | head -n1)"
API_LEVEL="$(sed -n 's/^ *minSdk *= *\([0-9][0-9]*\).*/\1/p' "$GRADLE_FILE" | head -n1)"
[ -n "$NDK_VERSION" ] || die "no ndkVersion in $GRADLE_FILE"
[ -n "$API_LEVEL" ] || die "no minSdk in $GRADLE_FILE"

if [ -n "${ANDROID_NDK_HOME:-}" ] && [ -d "$ANDROID_NDK_HOME" ]; then
    NDK="$ANDROID_NDK_HOME"
else
    SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
    NDK="$SDK/ndk/$NDK_VERSION"
fi
[ -f "$NDK/source.properties" ] || die "NDK $NDK_VERSION not found at $NDK"
NDK_REVISION="$(sed -n 's/^Pkg.Revision *= *//p' "$NDK/source.properties" | tr -d '\r')"
[ "$NDK_REVISION" = "$NDK_VERSION" ] || die "NDK at $NDK is $NDK_REVISION, app needs $NDK_VERSION"

case "$(uname -s)" in
    Darwin) HOST_TAG="darwin-x86_64" ;;   # the NDK ships universal binaries here
    Linux)  HOST_TAG="linux-x86_64" ;;
    *) die "unsupported host $(uname -s)" ;;
esac
TOOLBIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
CC_NAME="aarch64-linux-android${API_LEVEL}-clang"
[ -x "$TOOLBIN/$CC_NAME" ] || die "missing $TOOLBIN/$CC_NAME"
# Tools are named, not given as absolute paths, so the configure line (which
# FFmpeg compiles into libavutil) carries no machine-specific path.
export PATH="$TOOLBIN:$PATH"

# --- sources: pinned commit in the cache -------------------------------------
CACHE="${RITIMCRAW_DEV_CACHE:-$HOME/.ritimcraw-dev}/ffmpeg"
SRC="$CACHE/ffmpeg-$FFMPEG_TAG"
mkdir -p "$CACHE"
if [ -d "$SRC/.git" ] && [ "$(git -C "$SRC" rev-parse HEAD 2>/dev/null)" = "$FFMPEG_COMMIT" ] \
        && [ -z "$(git -C "$SRC" status --porcelain)" ]; then
    echo "== source: cached $SRC"
else
    echo "== source: cloning $FFMPEG_TAG"
    rm -rf "$SRC"
    git -c advice.detachedHead=false clone --quiet --depth 1 --branch "$FFMPEG_TAG" "$FFMPEG_GIT" "$SRC"
fi
[ "$(git -C "$SRC" rev-parse HEAD)" = "$FFMPEG_COMMIT" ] \
    || die "tag $FFMPEG_TAG is not commit $FFMPEG_COMMIT"
[ "$(cat "$SRC/RELEASE")" = "$FFMPEG_VERSION" ] || die "RELEASE file is not $FFMPEG_VERSION"

# --- configure + build from a clean directory --------------------------------
BUILD="$CACHE/build-$ABI"
rm -rf "$BUILD"
mkdir -p "$BUILD"
# configure picks source_path=src (relative) when ./src/configure exists, so
# __FILE__ strings in the objects never contain the cache path.
ln -s "$SRC" "$BUILD/src"
cd "$BUILD"

CONFIGURE_ARGS=(
    --prefix=/ffmpeg-min
    --target-os=android
    --arch=aarch64
    --cpu=armv8-a
    --enable-cross-compile
    --cc="$CC_NAME"
    --cxx="${CC_NAME}++"
    --ar=llvm-ar
    --ranlib=llvm-ranlib
    --nm=llvm-nm
    --strip=llvm-strip
    --disable-everything
    --disable-programs
    --disable-doc
    --disable-network
    --disable-autodetect
    --disable-avdevice
    --disable-avfilter
    --disable-swscale
    --disable-swresample
    --disable-debug
    --enable-avcodec
    --enable-avformat
    --enable-avutil
    --enable-encoder=prores_ks,pcm_s16le,pcm_s24le
    --enable-muxer=mov
    --enable-neon
    --enable-pic
    --enable-static
    --disable-shared
)
echo "== configure"
./src/configure "${CONFIGURE_ARGS[@]}" > configure.out 2>&1 || { tail -n 40 ffbuild/config.log >&2; die "configure failed"; }

# License gate: LGPL only.
grep -q '^#define CONFIG_GPL 0' config.h || die "CONFIG_GPL is not 0"
grep -q '^#define CONFIG_VERSION3 0' config.h || die "CONFIG_VERSION3 is not 0"
grep -q '^#define CONFIG_NONFREE 0' config.h || die "CONFIG_NONFREE is not 0"
LICENSE_STR="$(sed -n 's/^#define FFMPEG_LICENSE "\(.*\)"$/\1/p' config.h)"
[ "$LICENSE_STR" = "LGPL version 2.1 or later" ] || die "unexpected license: $LICENSE_STR"
for c in PRORES_KS_ENCODER PCM_S16LE_ENCODER PCM_S24LE_ENCODER MOV_MUXER; do
    grep -q "^#define CONFIG_$c 1" config_components.h || die "CONFIG_$c is not enabled"
done
# Slice/frame threading (the encoder's thread count) needs pthreads, which
# --disable-autodetect would drop on targets where it is only autodetected.
grep -q '^#define HAVE_PTHREADS 1' config.h || die "pthreads are not enabled"

JOBS="$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)"
echo "== make -j$JOBS"
make -j"$JOBS" > make.out 2>&1 || { tail -n 40 make.out >&2; die "make failed"; }
make install DESTDIR="$BUILD/stage" > install.out 2>&1 || { tail -n 40 install.out >&2; die "make install failed"; }
STAGE="$BUILD/stage/ffmpeg-min"

# --- copy into the repository ------------------------------------------------
echo "== install into $OUT"
rm -rf "$OUT/include" "$OUT/lib"
mkdir -p "$OUT/lib/$ABI"
cp -R "$STAGE/include" "$OUT/include"
for l in avformat avcodec avutil; do
    cp "$STAGE/lib/lib$l.a" "$OUT/lib/$ABI/lib$l.a"
done
cp "$SRC/COPYING.LGPLv2.1" "$OUT/LICENSE.LGPL"

sha() { shasum -a 256 "$1" | cut -d' ' -f1; }
CC_VERSION="$("$CC_NAME" --version | head -n1)"
{
    echo "FFmpeg minimal build for Ritimcraw (tools/build-ffmpeg-android.sh)"
    echo
    echo "version:   $FFMPEG_VERSION"
    echo "tag:       $FFMPEG_TAG"
    echo "commit:    $FFMPEG_COMMIT"
    echo "source:    $FFMPEG_GIT"
    echo "license:   $LICENSE_STR (CONFIG_GPL 0, CONFIG_VERSION3 0, CONFIG_NONFREE 0)"
    echo "abi:       $ABI"
    echo "api level: $API_LEVEL"
    echo "ndk:       $NDK_VERSION"
    echo "compiler:  $CC_VERSION"
    echo
    echo "configure: ${CONFIGURE_ARGS[*]}"
    echo
    echo "sha256:"
    for l in avformat avcodec avutil; do
        echo "  $(sha "$OUT/lib/$ABI/lib$l.a")  lib/$ABI/lib$l.a"
    done
    echo "  $(sha "$OUT/LICENSE.LGPL")  LICENSE.LGPL"
} > "$OUT/BUILD_INFO.txt"

echo "== done"
cat "$OUT/BUILD_INFO.txt"
du -sh "$OUT/lib/$ABI"/*.a
