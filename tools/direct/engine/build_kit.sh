#!/usr/bin/env bash
# Lanner Direct: collect the .NET "kit" for a target: the runtime the engine loads and the framework and
# GodotSharp assemblies the game's own assemblies run against. Public packages only (NuGet); no game files.
#
#   tools/direct/engine/build_kit.sh android-arm64|android-x64|linux-x64 [OUT_DIR]
#
# android-*: Mono (Microsoft.NETCore.App.Runtime.Mono.android-*), the runtime Godot 4.5's Android export uses.
# linux-x64: the same runtime family for the desktop proof (UseMonoRuntime=true; its library is named
#            libcoreclr.so there). DIRECT_KIT_CORECLR=1 gives CoreCLR instead (linux-x64 only), for comparison.
# DIRECT_KIT_RUNTIME_VERSION pins the runtime pack version (default: the SDK's latest 9.0.x). Microsoft stopped
# publishing Mono packs for linux-x64 after 9.0.0-preview.7.24405.7, so a linux-x64 Mono kit needs that pin.
# Needs the .NET 9 SDK as `dotnet` (or DOTNET=<path>). Prints the kit folder last.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
RID=${1:?usage: build_kit.sh android-arm64|android-x64|linux-x64 [out]}
W=${DIRECT_WORK:-$HOME/.cache/lanner-direct}
flavor=mono; [ "${DIRECT_KIT_CORECLR:-0}" = 1 ] && flavor=coreclr
OUT=${2:-$W/out/kit-$RID-$flavor}
DOTNET=${DOTNET:-dotnet}
export DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_NOLOGO=1
S=$W/kit-build/$RID-$flavor
rm -rf "$S" "$OUT"; mkdir -p "$S" "$OUT"
cp "$HERE/kit/DirectKit.csproj" "$HERE/kit/Placeholder.cs" "$S/"
mono=true; [ "$flavor" = coreclr ] && mono=false
case "$RID" in android-*) [ "$mono" = true ] || { echo "build_kit.sh: CoreCLR kit is linux-x64 only here" >&2; exit 2; } ;; esac
( cd "$S" && "$DOTNET" publish DirectKit.csproj -c Release -r "$RID" --self-contained true \
    -p:UseMonoRuntime=$mono -p:PublishReadyToRun=false ${DIRECT_KIT_RUNTIME_VERSION:+-p:RuntimeFrameworkVersion=$DIRECT_KIT_RUNTIME_VERSION} -p:GodotTargetPlatform="${RID%%-*}" -o "$S/publish" ) | tail -3
find "$S/publish" -maxdepth 1 -type f ! -name 'DirectKit*' ! -name '*.pdb' ! -name '*.a' ! -name 'createdump' -exec cp {} "$OUT/" \;
# Our own pre-init assembly (tools/direct/mono-init/preinit, GPLv3, no game code): the runtime runs it as a startup hook
# before any game code (the composers set STARTUP_HOOKS when the kit has it); on Mono it reorders the game's generated
# model list (docs/direct/mono-init-1.md), on CoreCLR it does nothing. Built from a copy so the tree stays clean.
mkdir -p "$S/preinit" && cp "$HERE"/../mono-init/preinit/*.cs "$HERE"/../mono-init/preinit/*.csproj "$S/preinit/"
( cd "$S/preinit" && "$DOTNET" build Lanner.Direct.PreInit.csproj -c Release -o "$S/preinit/out" -v q ) | tail -3
cp "$S/preinit/out/Lanner.Direct.PreInit.dll" "$OUT/"
# The input buffer (tools/direct/mono-init/inputfeel, GPLv3, no game code, docs/direct/input-3.md): in every kit, a
# startup hook only when the host's input-buffer switch names it.
mkdir -p "$S/inputfeel" && cp "$HERE"/../mono-init/inputfeel/*.cs "$HERE"/../mono-init/inputfeel/*.csproj "$S/inputfeel/"
( cd "$S/inputfeel" && "$DOTNET" build Lanner.Direct.InputFeel.csproj -c Release -o "$S/inputfeel/out" -v q ) | tail -3
cp "$S/inputfeel/out/Lanner.Direct.InputFeel.dll" "$OUT/"
python3 - "$OUT" "$RID" "$flavor" "$S/publish" <<'PY'
import hashlib, json, os, sys
out, rid, flavor, pub = sys.argv[1:5]
names = sorted(os.listdir(out))
runtime = next((n for n in ("libmonosgen-2.0.so", "libcoreclr.so") if n in names), None)
ver = None
try:
    deps = json.load(open(os.path.join(pub, "DirectKit.deps.json")))
    for t in deps["targets"].values():
        for k in t:
            if k.startswith("runtimepack.Microsoft.NETCore.App.Runtime."):
                ver = k
except OSError:
    pass
h = hashlib.sha256()
for n in names:
    h.update(n.encode()); h.update(open(os.path.join(out, n), "rb").read())
preinit = "Lanner.Direct.PreInit.dll"
assert preinit in names, "no pre-init assembly in the kit"
feel = "Lanner.Direct.InputFeel.dll"
assert feel in names, "no input-buffer assembly in the kit"
json.dump({"rid": rid, "flavor": flavor, "runtime_library": runtime, "runtime_pack": ver, "files": len(names),
           "sha256": h.hexdigest(), "preinit": preinit,
           "preinit_sha256": hashlib.sha256(open(os.path.join(out, preinit), "rb").read()).hexdigest(),
           "input_feel": feel, "input_feel_sha256": hashlib.sha256(open(os.path.join(out, feel), "rb").read()).hexdigest()},
          open(os.path.join(out, "kit.json"), "w"), indent=1)
print("build_kit:", rid, flavor, runtime, ver, len(names), "files")
assert runtime, "no runtime library in the kit"
assert "GodotSharp.dll" in names and "System.Private.CoreLib.dll" in names
PY
echo "$OUT"
