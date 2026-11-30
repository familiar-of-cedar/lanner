#!/usr/bin/env bash
# Check an Android engine library is what the host expects: right machine, bionic only, JNI entry points, our
# module, Swappy and the Vulkan Android surface path linked in. (Godot 4.5 has no JNI_OnLoad: GodotLib.initialize registers.)
#
#   check_so.sh libgodot_android.so NDK_TOOLCHAIN_DIR
set -euo pipefail
SO=${1:?library}; T=${2:?ndk toolchain dir}
RE=$T/bin/llvm-readelf; NM=$T/bin/llvm-nm
echo "check_so: $(basename "$SO") $(stat -c %s "$SO") bytes, $("$RE" -h "$SO" | awk -F: '/Machine/{gsub(/^ +/,"",$2); print $2}')"
needed=$("$RE" -d "$SO" | sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p' | sort | tr '\n' ' ')
echo "check_so: needs $needed"
for n in $needed; do
  case "$n" in
    libc.so|libm.so|libdl.so|liblog.so|libandroid.so|libEGL.so|libGLESv3.so|libOpenSLES.so|libc++_shared.so|libz.so|libvulkan.so|libnativewindow.so|libmediandk.so|libaaudio.so|libcamera2ndk.so) ;;
    *) echo "check_so: unexpected dependency $n" >&2; exit 1 ;;
  esac
done
fail=0
exports=$("$NM" -D --defined-only "$SO")
for s in Java_org_godotengine_godot_GodotLib_initialize Java_org_godotengine_godot_GodotLib_step \
         Java_org_godotengine_godot_GodotLib_setup Java_org_godotengine_godot_GodotLib_newcontext \
         Java_com_droiddeck_launcher_direct_DirectPacingNative_nativeSetTarget Java_com_droiddeck_launcher_direct_DirectPacingNative_nativeFlushFrameLog; do
  case "$exports" in *" T $s"*) ;; *) false ;; esac || { echo "check_so: missing export $s" >&2; fail=1; }
done
for s in "native_compat: module loaded" "vkCreateAndroidSurfaceKHR" "SwappyVk_" "libmonosgen-2.0.so" "DROIDDECK_DIRECT_DOTNET_DIR" \
         "DROIDDECK_DIRECT_FPS_TARGET" "DROIDDECK_DIRECT_FPS_CLAMP" "DROIDDECK_DIRECT_PACER" "DROIDDECK_DIRECT_FRAMELOG"; do
  grep -qa -- "$s" "$SO" || { echo "check_so: string not found: $s" >&2; fail=1; }
done
[ $fail = 0 ] && echo "check_so: ok"
exit $fail
