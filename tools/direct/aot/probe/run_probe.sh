#!/bin/bash
# AOT mechanism proof on the desktop: Mono 9.0 preview.7 (linux-x64 runtime pack), its own mono-aot-cross
# (Microsoft.NETCore.App.Runtime.AOT.linux-x64.Cross.android-x64 preview.7, same build 9.0.24.40507, targeted at
# x86_64-linux-gnu: the only x86 Mono cross compiler Microsoft publishes), the probe program and the game's own
# 0Harmony.dll (from the user's install). Nothing produced here leaves $OUT.
# ARCH=arm64 does the same with real arm64 code: the linux-arm64 Mono pack, the Cross.android-arm64 preview.7 compiler
# (target aarch64-linux-gnu, assembled and linked by clang+lld) and qemu-user (QEMU=path of qemu-aarch64, SYSROOT=an arm64
# glibc root such as Ubuntu's libc6-arm64-cross, both unpacked with dpkg -x into a private folder: no root needed).
#   run_probe.sh OUT_DIR HARMONY_DIR   (HARMONY_DIR holds 0Harmony.dll, MonoMod.Backports.dll, MonoMod.ILHelpers.dll)
set -eu
HERE=$(cd "$(dirname "$0")" && pwd)
OUT=$(realpath -m "$1"); HDIR=$(realpath "$2")
ARCH=${ARCH:-x64}
P7=$HOME/projects/droiddeck/output/direct/aot/monoaot/pkg7
if [ "$ARCH" = arm64 ]; then
  RT=$P7/rt-arm64/runtimes/linux-arm64; CROSS=${CROSS:-$P7/cross7-arm64/tools/mono-aot-cross}
  : "${QEMU:?QEMU=path of qemu-aarch64}" "${SYSROOT:?SYSROOT=arm64 glibc root}"
  RUNNER="env QEMU_LD_PREFIX=$SYSROOT DOTNET_SYSTEM_GLOBALIZATION_INVARIANT=1 $QEMU"
  TRIPLE="mtriple=aarch64-linux-gnu,tool-prefix=/usr/bin/,as-name=clang,as-options=--target=aarch64-linux-gnu -c -x assembler,ld-name=clang,ld-options=--target=aarch64-linux-gnu -fuse-ld=lld -Xlinker --no-relax -shared -nostdlib,"
else
  RT=$(ls -d "$HOME"/.nuget/packages/microsoft.netcore.app.runtime.mono.linux-x64/9.0.0-preview.7*/runtimes/linux-x64)
  CROSS=${CROSS:-$P7/x/tools/mono-aot-cross}; RUNNER=""; TRIPLE=""
fi
DOTNET=${DOTNET:-$HOME/.dotnet-direct/sdk/dotnet}
case $OUT in "$HERE"/*|*/projects/droiddeck-d2-wt/*) echo "OUT must not be inside the repo" >&2; exit 2;; esac
mkdir -p "$OUT/build" "$OUT/app" "$OUT/fw" "$OUT/logs"
"$DOTNET" build "$HERE/Probe.csproj" -c Release -o "$OUT/build" -p:HarmonyDll="$HDIR/0Harmony.dll" -nologo -v q >"$OUT/logs/build.log" 2>&1 || { tail -20 "$OUT/logs/build.log"; exit 1; }
if [ "$ARCH" = arm64 ]; then
  clang --target=aarch64-linux-gnu --sysroot="$SYSROOT" -fuse-ld=lld -nostartfiles -nodefaultlibs -O1 -o "$OUT/host" \
    "$SYSROOT/lib/crt1.o" "$SYSROOT/lib/crti.o" "$HERE/host.c" "$SYSROOT/lib/libc.so.6" "$SYSROOT/lib/libdl.so.2" "$SYSROOT/lib/crtn.o"
else clang -O1 -o "$OUT/host" "$HERE/host.c" -ldl; fi
for f in "$RT"/lib/net9.0/*.dll "$RT"/native/System.Private.CoreLib.dll "$RT"/native/*.so; do ln -f "$f" "$OUT/fw/" 2>/dev/null || cp -f "$f" "$OUT/fw/"; done
cp -f "$OUT/build/Probe.dll" "$OUT/build/Probe.runtimeconfig.json" "$OUT/app/" 2>/dev/null || cp -f "$OUT/build/Probe.dll" "$OUT/app/"
cp -f "$HDIR/0Harmony.dll" "$HDIR/MonoMod.Backports.dll" "$HDIR/MonoMod.ILHelpers.dll" "$OUT/app/"
rm -f "$OUT"/app/*.dll.so "$OUT"/fw/*.dll.so
run() {  # name, extra env...
  local name=$1; shift
  env MONO_LOG_LEVEL=debug MONO_LOG_MASK=aot "$@" $RUNNER "$OUT/host" "$OUT/fw/libcoreclr.so" "$OUT/app" "$OUT/fw" Probe.dll >"$OUT/logs/$name.out" 2>"$OUT/logs/$name.err" || true
}
run jit
run jit-mode1 HOST_AOT_MODE=1
# AOT: every assembly of both folders, bind-to-runtime-version, deterministic; one pass per mode in $MODES
aot() { f=$1; d=$(dirname "$f"); n=$(basename "$f")
  ( cd "$d" && MONO_PATH="$OUT/app:$OUT/fw" MONO_ENV_OPTIONS= "$CROSS" --debug "--aot=$TRIPLE$MODEOPT,bind-to-runtime-version,deterministic,nimt-trampolines=2000,ntrampolines=10000,nrgctx-fetch-trampolines=256,ngsharedvt-trampolines=4400,nftnptr-arg-trampolines=4000,nrgctx-trampolines=31000,outfile=$f.so" "$n" >"$OUT/logs/aot-$n.log" 2>&1 ) || echo "AOT FAILED $n"; }
export -f aot; export OUT CROSS TRIPLE
# mode:aot-option:runtime MonoAotMode (1 normal, 2 hybrid, 3 full, 5 full+interp)
for spec in ${MODES:-normal::1 hybrid:hybrid,:2 full:full,:3 fullinterp:full,interp,:5}; do
  mode=${spec%%:*}; rest=${spec#*:}; export MODEOPT=${rest%%:*}; rtmode=${rest##*:}
  rm -f "$OUT"/app/*.dll.so "$OUT"/fw/*.dll.so
  s=$(date +%s)
  ls "$OUT"/app/*.dll "$OUT"/fw/*.dll | xargs -P 6 -I{} bash -c 'aot {}'
  echo "mode $mode: compiled in $(( $(date +%s) - s )) s, $(du -sk "$OUT"/app/*.so "$OUT"/fw/*.so | awk '{t+=$1} END{print t/1024}') MB"
  run aot-$mode HOST_AOT_MODE=$rtmode
done
echo done
