#!/usr/bin/env bash
# Lanner Direct: build the patched Godot 4.5.1 engine (with .NET and our native_compat module).
#
#   tools/direct/engine/build.sh android-arm64      libgodot_android.so for the phone (bionic, Vulkan on the system driver)
#   tools/direct/engine/build.sh android-x86_64     the same for the emulator
#   tools/direct/engine/build.sh linux-x86_64       desktop template (same source and patches) for the off-phone boot proof
#   tools/direct/engine/build.sh aar                Godot's Android Java library (godot-lib.template_release.aar) from
#                                                   whichever Android ABIs were built before
#
# Environment:
#   DIRECT_WORK        work folder (default ~/.cache/lanner-direct): Godot checkout, SCons cache, swappy, outputs
#   DIRECT_JOBS        parallel jobs (default: cores, at most 6; this is a shared machine)
#   DIRECT_SCU         1 (default) = single-compilation-unit build, about three times faster; 0 = plain
#   ANDROID_HOME       Android SDK with NDK 28.1.13356709 (default ~/Android/Sdk)
#   JAVA_HOME          JDK 17 for the aar step
#
# Outputs under $DIRECT_WORK/out/<target>/. Prints the main output's path last.
# No game files are read or written here.
set -euo pipefail
REPO=$(cd "$(dirname "$0")/../../.." && pwd)
TARGET=${1:?usage: build.sh android-arm64|android-x86_64|linux-x86_64|aar}
W=${DIRECT_WORK:-$HOME/.cache/lanner-direct}
JOBS=${DIRECT_JOBS:-$(n=$(nproc); [ "$n" -gt 6 ] && n=6; echo "$n")}
SCU=${DIRECT_SCU:-1}
GODOT_TAG=4.5.1-stable
GODOT_COMMIT=f62fdbde15035c5576dad93e586201f4d41ef0cb
SWAPPY_URL=https://github.com/godotengine/godot-swappy/releases/download/from-source-2025-01-31/godot-swappy.zip
SWAPPY_SHA256=${DIRECT_SWAPPY_SHA256:-}
export ANDROID_HOME=${ANDROID_HOME:-$HOME/Android/Sdk}
NDK_VER=28.1.13356709
SCONS=${DIRECT_SCONS:-scons}

G=$W/godot
mkdir -p "$W/out"
if [ ! -d "$G/.git" ]; then
  git clone -q --depth 1 --branch "$GODOT_TAG" https://github.com/godotengine/godot.git "$G"
fi
test "$(git -C "$G" rev-parse HEAD)" = "$GODOT_COMMIT" || { echo "build.sh: $G is not Godot $GODOT_TAG ($GODOT_COMMIT)" >&2; exit 1; }

# Every patch starts from the clean tree, so a patch that changed is re-applied whole. SCons hashes contents, so
# only what really changed recompiles.
git -C "$G" checkout -q -- .
"$REPO/tools/direct/engine/apply_patches.sh" "$G" "$TARGET"
# Link unstripped so a symbol map (godot.syms, read by DROIDDECK_NATIVE_PROF) can be written; the binary is
# stripped right after, as native-engine-build.yml does.
grep -q 'env.AppendUnique(LINKFLAGS=\["-s"\])' "$G/SConstruct"
sed -i 's/env.AppendUnique(LINKFLAGS=\["-s"\])/pass  # lanner direct: stripped after the symbol map is written/' "$G/SConstruct"

scu=(); [ "$SCU" = 1 ] && scu=(scu_build=yes)
export SCONS_CACHE=$W/scons-cache SCONS_CACHE_LIMIT=${DIRECT_SCONS_CACHE_MB:-16384}

swappy() {
  local d=$G/thirdparty/swappy-frame-pacing
  [ -f "$d/arm64-v8a/libswappy_static.a" ] && return 0
  mkdir -p "$W/dl"
  [ -f "$W/dl/godot-swappy.zip" ] || curl -fsSL -o "$W/dl/godot-swappy.zip" "$SWAPPY_URL"
  local got; got=$(sha256sum "$W/dl/godot-swappy.zip" | cut -d' ' -f1)
  if [ -n "$SWAPPY_SHA256" ] && [ "$got" != "$SWAPPY_SHA256" ]; then echo "build.sh: swappy sha256 $got, expected $SWAPPY_SHA256" >&2; exit 1; fi
  echo "build.sh: godot-swappy sha256 $got"
  mkdir -p "$d" && unzip -oq "$W/dl/godot-swappy.zip" -d "$d"
  test -f "$d/arm64-v8a/libswappy_static.a"
}

syms() { # binary, out: the symbol map DROIDDECK_NATIVE_PROF reads, then strip
  local nm=$3 strip=$4
  { echo "# buildid $(readelf -n "$1" 2>/dev/null | awk '/Build ID/{print $3}')"
    "$nm" -C -n -S --defined-only "$1" | awk '$2 ~ /^[tTwW]$/ || $3 ~ /^[tTwW]$/'; } > "$2"
  "$strip" "$1"
}

case "$TARGET" in
  android-arm64|android-x86_64)
    arch=${TARGET#android-}; abi=arm64-v8a; [ "$arch" = x86_64 ] && abi=x86_64
    test -d "$ANDROID_HOME/ndk/$NDK_VER" || { echo "build.sh: install the NDK: sdkmanager 'ndk;$NDK_VER'" >&2; exit 1; }
    swappy
    cd "$G"
    # debug_symbols=no still links unstripped on Android (gradle strips); we keep a symbol map and strip ourselves.
    nice "$SCONS" platform=android arch="$arch" target=template_release module_mono_enabled=yes swappy=yes \
      custom_modules="$REPO/tools/native-engine/modules" debug_symbols=no "${scu[@]}" -j"$JOBS" 2>&1 | tail -${DIRECT_TAIL:-25}
    so=$G/platform/android/java/lib/libs/release/$abi/libgodot_android.so
    test -f "$so"
    O=$W/out/$TARGET; mkdir -p "$O"
    T=$ANDROID_HOME/ndk/$NDK_VER/toolchains/llvm/prebuilt/linux-x86_64
    command cp -f "$so" "$O/libgodot_android.so"
    syms "$O/libgodot_android.so" "$O/godot.syms" "$T/bin/llvm-nm" "$T/bin/llvm-strip"
    triple=aarch64-linux-android; [ "$arch" = x86_64 ] && triple=x86_64-linux-android
    command cp -f "$T/sysroot/usr/lib/$triple/libc++_shared.so" "$O/libc++_shared.so"
    "$T/bin/llvm-strip" "$O/libc++_shared.so"
    "$REPO/tools/direct/engine/check_so.sh" "$O/libgodot_android.so" "$T"
    ( cd "$O" && sha256sum libgodot_android.so libc++_shared.so > SHA256SUMS )
    echo "$O/libgodot_android.so"
    ;;
  linux-x86_64)
    cd "$G"
    nice "$SCONS" platform=linuxbsd arch=x86_64 target=template_release module_mono_enabled=yes \
      custom_modules="$REPO/tools/native-engine/modules" debug_symbols=no linker=lld "${scu[@]}" -j"$JOBS" 2>&1 | tail -${DIRECT_TAIL:-25}
    O=$W/out/$TARGET; mkdir -p "$O"
    command cp -f "$G/bin/godot.linuxbsd.template_release.x86_64.mono" "$O/godot"
    syms "$O/godot" "$O/godot.syms" nm strip
    echo "$O/godot"
    ;;
  aar)
    # Godot's Java half (org.godotengine.godot.*), built from the same patched tree, with the .so files already in
    # platform/android/java/lib/libs/release/<abi>/. The host module consumes this aar.
    cd "$G/platform/android/java"
    ls lib/libs/release/*/libgodot_android.so
    # Godot's gradle file would run scons itself with its own options; the libraries are already built, so that
    # task is left out. It still looks for a scons executable while configuring.
    PATH=$(dirname "$(command -v "$SCONS")"):$PATH ./gradlew --no-daemon -q :lib:assembleTemplateRelease \
      -x :lib:compileGodotNativeLibsTemplateReleaseArm64 -Pperform_signing=false
    O=$W/out/aar; mkdir -p "$O"
    command cp -f lib/build/outputs/aar/godot-lib.template_release.aar "$O/godot-lib.template_release.aar"
    # The host app links its own libc++_shared.so (ANDROID_STL=c++_shared) and an APK holds one file of that name.
    # The app's must be from this NDK or a newer one; app/build.gradle checks that.
    zip -q -d "$O/godot-lib.template_release.aar" 'jni/*/libc++_shared.so'
    ( cd "$O" && sha256sum godot-lib.template_release.aar > SHA256SUMS )
    echo "$O/godot-lib.template_release.aar"
    ;;
  *) echo "build.sh: unknown target $TARGET" >&2; exit 2 ;;
esac
