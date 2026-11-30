#!/usr/bin/env bash
# Lanner Direct: every off-phone harness in one command, before a build goes to the phone.
#
#   tools/direct/preflight.sh [--list] [--only a,b] [--skip a,b] [--build] [--host] [--keep] [--jobs N]
#
#   --list   the checks and what each needs, then exit
#   --only   run these (and what they depend on); --skip leaves these out
#   --build  build the desktop engine and its CoreCLR kit when they are missing (tools/direct/engine/build.sh, long)
#   --host   also run the Gradle checks (host unit tests; compile against the aar when aar and kit exist)
#   --keep   keep every check's work folder (default: logs only)
#   --jobs   checks at once (default 1, at most 6: a shared machine; above 1 a probe's two game runs also overlap)
#
# Environment (all optional):
#   DIRECT_WORK                  engine work folder (default ~/.cache/lanner-direct), as tools/direct/engine/build.sh
#   DIRECT_PREFLIGHT_GODOT       desktop engine binary (default $DIRECT_WORK/out/linux-x86_64/godot; no other fallback)
#   DIRECT_PREFLIGHT_ANDROID_SO  libgodot_android.so to inspect (default: android-arm64/ beside the desktop build)
#   DIRECT_PREFLIGHT_ROOTS       more folders laid out like DIRECT_WORK (out/kit-*, venv/, dotnet/), colon separated
#   DIRECT_PREFLIGHT_KIT_CORECLR, DIRECT_PREFLIGHT_KIT_MONO   desktop kits (CoreCLR; Mono 9.0.23 for the game probes)
#   DIRECT_PREFLIGHT_MONO_FW     desktop Mono framework folder for mono-init (default: its own NuGet preview.7)
#   DIRECT_PREFLIGHT_BENCH       folder with NativeBench.pck and data_NativeBench_windows_x86_64 (the CI export)
#   DIRECT_PREFLIGHT_AAR, DIRECT_PREFLIGHT_KIT_ANDROID        for --host's compile check
#   DIRECT_PREFLIGHT_MIN_FREE_MB the checks that run the engine are skipped below this much available memory
#   DIRECT_GAME_DIR              the installed game (default: found in the Steam libraries); only ever read
#   DIRECT_PREFLIGHT_CACHE       downloads kept between runs (default $DIRECT_WORK/preflight)
#   DIRECT_PREFLIGHT_OUT         logs and work (default: a new folder under the cache's runs/, the last five kept; on
#                                disk because /tmp is often memory)
#   DOTNET, JAVA_HOME, ANDROID_HOME, DIRECT_SCONS             tools; found on PATH or in the roots otherwise
#
# Never touches a phone, a Steam client, the game folder or the save folder. Anything that draws runs under
# xvfb-run or a headless sway. Exit 1 if a check fails.
set -uo pipefail
export LC_ALL=C
REPO=$(cd "$(dirname "$0")/../.." && pwd)
T=$REPO/tools/direct
W=${DIRECT_WORK:-$HOME/.cache/lanner-direct}
NDK_VER=28.1.13356709

LIST=0 BUILD=0 HOST=0 KEEP=0 JOBS=1 ONLY= SKIPS=
while [ $# -gt 0 ]; do
  case $1 in
    --list) LIST=1 ;;
    --build) BUILD=1 ;;
    --host) HOST=1 ;;
    --keep) KEEP=1 ;;
    --only) ONLY=${2:?--only needs names}; shift ;;
    --skip) SKIPS=${2:?--skip needs names}; shift ;;
    --jobs) JOBS=${2:?--jobs needs a number}; shift ;;
    -h|--help) sed -n '2,/^set /p' "$0" | sed '$d; s/^# \{0,1\}//'; exit 0 ;;
    *) echo "preflight: unknown argument $1" >&2; exit 64 ;;
  esac
  shift
done
[ "$JOBS" -ge 1 ] 2>/dev/null || { echo "preflight: --jobs needs a number" >&2; exit 64; }
[ "$JOBS" -le 6 ] || JOBS=6

# ---- what is on this machine ----
MAIN=$(git -C "$REPO" worktree list --porcelain 2>/dev/null | sed -n '1s/^worktree //p')
ROOTS=("$W")
IFS=: read -r -a extra_roots <<< "${DIRECT_PREFLIGHT_ROOTS:-}"
for r in "${extra_roots[@]}"; do [ -n "$r" ] && ROOTS+=("$r"); done
[ -n "$MAIN" ] && ROOTS+=("$MAIN/output/direct/engine")

first_exec() { local c; for c in "$@"; do [ -n "$c" ] && [ -x "$c" ] && { echo "$c"; return 0; }; done; return 1; }
first_with() { local f=$1 d; shift; for d in "$@"; do [ -n "$d" ] && [ -e "$d/$f" ] && { echo "$d"; return 0; }; done; return 1; }
in_roots() { local sub=$1 r; for r in "${ROOTS[@]}"; do echo "$r/$sub"; done; }

mapfile -t c < <(in_roots dotnet/dotnet)
DOTNET_BIN=$(first_exec "${DOTNET:-}" "$(command -v dotnet 2>/dev/null)" "$HOME/.dotnet-direct/sdk/dotnet" "${c[@]}" "$HOME/.dotnet/dotnet") || DOTNET_BIN=
mapfile -t c < <(in_roots venv/bin/scons)
SCONS_BIN=$(first_exec "${DIRECT_SCONS:-}" "$(command -v scons 2>/dev/null)" "${c[@]}") || SCONS_BIN=
JAVA17=
for j in "${JAVA_HOME:-}" /usr/lib/jvm/java-17-openjdk-amd64 /usr/lib/jvm/java-17-openjdk /usr/lib/jvm/temurin-17-jdk-amd64; do
  [ -n "$j" ] && [ -x "$j/bin/java" ] && "$j/bin/java" -version 2>&1 | grep -q 'version "17' && { JAVA17=$j; break; }
done
SDK=${ANDROID_HOME:-$HOME/Android/Sdk}
NDK=$SDK/ndk/$NDK_VER; [ -d "$NDK" ] || NDK=

GODOT=${DIRECT_PREFLIGHT_GODOT:-$W/out/linux-x86_64/godot}
ENGINE_ROOT=$(cd "$(dirname "$GODOT")/../.." 2>/dev/null && pwd) || ENGINE_ROOT=$W
ANDROID_SO=${DIRECT_PREFLIGHT_ANDROID_SO:-$ENGINE_ROOT/out/android-arm64/libgodot_android.so}
mapfile -t c < <(in_roots out/kit-linux-x64-coreclr)
KIT_CORECLR=$(first_with libcoreclr.so "${DIRECT_PREFLIGHT_KIT_CORECLR:-}" "${c[@]}") || KIT_CORECLR=
mapfile -t c < <(in_roots out/kit-linux-x64-mono)
KIT_MONO=$(first_with libcoreclr.so "${DIRECT_PREFLIGHT_KIT_MONO:-}" "${c[@]}" "${MAIN:+$MAIN/output/direct/mono-init/kits/mono-9023}") || KIT_MONO=
MONO_FW_DIR=$(first_with libcoreclr.so "${DIRECT_PREFLIGHT_MONO_FW:-}" "${MONO_FW:-}" "${MAIN:+$MAIN/output/direct/mono-init/fw-mono23}") || MONO_FW_DIR=
mapfile -t c < <(in_roots out/aar)
AAR_DIR=$(first_with godot-lib.template_release.aar "$(dirname "${DIRECT_PREFLIGHT_AAR:-/nonexistent/x}")" "$ENGINE_ROOT/out/aar" "${c[@]}") || AAR_DIR=
mapfile -t c < <(in_roots out/kit-android-arm64-mono)
KIT_ANDROID=$(first_with libmonosgen-2.0.so "${DIRECT_PREFLIGHT_KIT_ANDROID:-}" "$ENGINE_ROOT/out/kit-android-arm64-mono" "${c[@]}") || KIT_ANDROID=
BENCH=${DIRECT_PREFLIGHT_BENCH:-}

find_game() {
  local d lib
  if [ -n "${DIRECT_GAME_DIR:-}" ]; then [ -f "$DIRECT_GAME_DIR/SlayTheSpire2.pck" ] && echo "$DIRECT_GAME_DIR"; return; fi
  { for d in "$HOME/.local/share/Steam" "$HOME/.steam/steam"; do
      echo "$d"
      [ -f "$d/steamapps/libraryfolders.vdf" ] && sed -n 's/^[[:space:]]*"path"[[:space:]]*"\(.*\)"$/\1/p' "$d/steamapps/libraryfolders.vdf"
    done; ls -d /mnt/* 2>/dev/null; } | awk '!seen[$0]++' | while read -r lib; do
    for d in "$lib/steamapps/common/Slay the Spire 2" "$lib/SteamLibrary/steamapps/common/Slay the Spire 2"; do
      [ -f "$d/SlayTheSpire2.pck" ] && { echo "$d"; return; }
    done
  done | head -1
}
GAME_DIR=$(find_game)
GAME_DATA=; [ -n "$GAME_DIR" ] && GAME_DATA=$(ls -d "$GAME_DIR"/data_*_x86_64 2>/dev/null | head -1)

# ---- the checks ----
ORDER=(); declare -A DEPS DESC LOCKOF OPTIN
reg() { ORDER+=("$1"); DEPS[$1]=$2; DESC[$1]=$3; }
reg save-time       ""               "stock Android file-time code against android_direct_mtime.py (g++, network or GODOT_SRC)"
reg pacing-math     ""               "pacing arithmetic and simulation, frame log, frame-log report (g++)"
reg pacing-patch    ""               "the pacing patches' anchors on Godot 4.5.1 (network or GODOT_SRC)"
reg stall-watchdog  ""               "direct_diag.cpp alone: stall dump and timeline (g++)"
reg texpack         ""               "ASTC converter built, direct_texpack.py unit tests"
reg steam           ""               "shim, proxy and test double built; round-trip suite with scripted answers"
reg steam-managed   "steam"          "Steamworks.NET packing and interface routes (dotnet)"
reg steam-valve     "steam"          "Valve's real library behind the proxy, client vtable layout (no Steam client; nupkg download)"
reg agent-reap      ""               "the guest agent reaps adopted orphans"
reg mono-init       ""               "pre-init assembly on CoreCLR and desktop Mono, synthetic hazard; the game's assemblies if installed (dotnet)"
reg engine          ""               "the desktop engine binary exists (--build builds it)"
reg engine-switches "engine"         "every patch's switch is in the desktop binary (and the patch names in its tree)"
reg textest         "engine texpack" "forced no-BC texture path, half size, ASTC overlay, shader cache folder, stall dump (xvfb, lavapipe)"
reg limiter         "engine"         "the host's frame target against the game's own limit, four cases, from the frame log"
reg desktop-bench   "engine"         "CI's C# bench from a composed Direct folder (needs DIRECT_PREFLIGHT_BENCH)"
reg game-boot       "engine"         "the installed game on the desktop engine to its own Steam dialog (headless sway, lavapipe, sandbox)"
reg mono-probe      "engine mono-init" "the game's own initialisation in the engine on Mono, pre-init off and on (sandbox)"
reg pad-probe       "engine steam"   "the game's controller code against shim, proxy and test double, lab 7's case and the fix (sandbox)"
reg android-so      ""               "check_so.sh, switches and 16 KiB alignment of libgodot_android.so; the Android kit's parts"
reg host            ""               "Gradle: direct.* and ExperimentsTest unit tests (--host)"
reg host-compile    ""               "Gradle: the host compiles against the aar and kit, manifest and assets (--host)"
# lavapipe takes every core, and each copy of the game some memory: one of each kind at a time
LOCKOF[textest]=render; LOCKOF[game-boot]=render; LOCKOF[mono-probe]=game; LOCKOF[pad-probe]=game
OPTIN[host]=--host; OPTIN[host-compile]=--host

if [ $LIST = 1 ]; then
  for n in "${ORDER[@]}"; do printf '%-16s %s%s\n' "$n" "${DESC[$n]}" "${DEPS[$n]:+ [after: ${DEPS[$n]}]}"; done
  exit 0
fi

CACHE=$(realpath -m "${DIRECT_PREFLIGHT_CACHE:-$W/preflight}")
if [ -n "${DIRECT_PREFLIGHT_OUT:-}" ]; then
  OUT=$(realpath -m "$DIRECT_PREFLIGHT_OUT")
else
  OUT=$CACHE/runs/$(date +%Y%m%d-%H%M%S)-$$
  ls -d "$CACHE"/runs/*/ 2>/dev/null | sort | head -n -4 | while read -r old; do command rm -rf "$old"; done
fi
case $OUT/ in "$REPO"/*) echo "preflight: the output folder must be outside the repository" >&2; exit 64 ;; esac
LOGS=$OUT/logs; WORK=$OUT/work; ST=$OUT/status
mkdir -p "$LOGS" "$WORK" "$ST" "$CACHE"
export DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_NOLOGO=1 DOTNET_SKIP_FIRST_TIME_EXPERIENCE=1
[ -n "$DOTNET_BIN" ] && export DOTNET="$DOTNET_BIN"
renice -n 10 -p $$ > /dev/null 2>&1 || true

skip() { printf '%s\n' "$*" > "$ST/$NAME.skip"; echo "SKIP: $*"; exit 77; }
need_dotnet() { [ -n "$DOTNET_BIN" ] || skip "no .NET 9 SDK (set DOTNET=<path to dotnet>)"; }
need_game() { [ -n "$GAME_DIR" ] || skip "the game is not installed here (set DIRECT_GAME_DIR to the folder with SlayTheSpire2.pck)"; }
need_mem() {  # MB the check wants free; DIRECT_PREFLIGHT_MIN_FREE_MB=0 turns the guard off
  local want=${DIRECT_PREFLIGHT_MIN_FREE_MB:-$1} have
  have=$(awk '/MemAvailable/{print int($2 / 1024)}' /proc/meminfo)
  [ "$have" -ge "$want" ] || skip "only $have MB of memory available, this check wants $want (DIRECT_PREFLIGHT_MIN_FREE_MB=0 to run anyway)"
}
need_tools() { local t; for t in "$@"; do command -v "$t" > /dev/null || skip "$t is not installed"; done; }
fetch() {  # url, sha256, destination (kept in the cache)
  [ -f "$3" ] && echo "$2  $3" | sha256sum -c - > /dev/null 2>&1 && return 0
  curl -fsSL --retry 2 -o "$3.part" "$1" && echo "$2  $3.part" | sha256sum -c - > /dev/null && mv -f "$3.part" "$3"
}
tree_hash() { ( cd "$1" && find . -type f -print0 | sort -z | xargs -0 sha256sum | sha256sum | cut -c1-16 ); }
has_all() {  # file, strings...: each must be in the file
  local f=$1 s bad=0; shift
  for s in "$@"; do grep -q -a -F -- "$s" "$f" || { echo "missing in $(basename "$f"): $s"; bad=1; }; done
  return $bad
}

c_save_time() { python3 "$T/engine/tests/test_save_time.py"; }

c_pacing_math() {
  python3 "$T/engine/tests/test_pacing_math.py"
  python3 "$T/engine/tests/test_framelog.py"
  python3 "$T/engine/tests/test_framelog_report.py"
}

c_pacing_patch() { python3 "$T/engine/tests/test_pacing_patch.py"; }

c_stall_watchdog() {
  g++ -std=c++17 -O1 -fno-omit-frame-pointer -pthread -Wall -Wextra -I"$T/engine/src" -o "$D/diag_test" \
    "$T/engine/tests/diag_test.cpp" "$T/engine/src/direct_diag.cpp"
  "$D/diag_test" "$D" 2> "$D/stderr.txt"
}

ctex_tool() { echo "$CACHE/ctex-astc-$(tree_hash "$REPO/tools/linuxfs/texpack")"; }
c_texpack() {
  local tool; tool=$(ctex_tool)
  if [ ! -x "$tool" ]; then "$REPO/tools/linuxfs/texpack/build.sh" "$tool.$$" && mv -f "$tool.$$" "$tool"; fi
  ( cd "$REPO" && CTEX_ASTC="$tool" python3 -W ignore -m unittest tools/direct/tex/tests/test_texpack.py )
}

steam_sdk() {  # game|library -> cached folder
  local d=$CACHE/sdk-$1
  [ -f "$d/steam/steam_api.json" ] || "$T/steam/fetch-sdk.sh" "$d" "$1" >&2 || return 1
  echo "$d"
}
c_steam() {
  local game lib targets=host
  game=$(steam_sdk game) && lib=$(steam_sdk library) || skip "the Steamworks SDK headers could not be fetched (network) and are not in $CACHE"
  [ -n "$NDK" ] && targets="host android-arm64"
  ${NDK:+env ANDROID_NDK_HOME="$NDK"} env LIB_SDK_DIR="$lib" JOBS=4 sh "$T/steam/build.sh" "$game" "$D/out" $targets
  sh "$T/steam/tests/run.sh" "$D/out" host | tee "$D/out/host/test-output.txt" | tail -n 25
}

c_steam_managed() {
  need_dotnet
  local so=$WORK/steam/out sw=$CACHE/swnet
  [ -f "$sw/linux-x64/Steamworks.NET.dll" ] || sh "$T/steam/fetch-steamworks-net.sh" "$sw" || skip "Steamworks.NET could not be fetched (network) and is not in $CACHE"
  sh "$T/steam/tests/packing.sh" "$so" "$sw" | grep -E '^(ok|FAIL|packing)|deliver:|layout:' | grep -v '^before:   '
  GAME_SDK_DIR="$CACHE/sdk-game" ${GAME_DATA:+env GAME_DLL_DIR="$GAME_DATA"} sh "$T/steam/tests/ifaces.sh" "$so" "$CACHE/sdk-library" "$sw" | tail -n 6 | cut -c1-400
}

c_steam_valve() {
  local so=$WORK/steam/out pkg=$CACHE/steamworks.net.anycpu.2026.165.3.nupkg url sum lib
  url=$(sed -n 's/^  NUPKG_URL: //p' "$REPO/.github/workflows/direct-steam.yml")
  sum=$(sed -n 's/^  NUPKG_SHA256: //p' "$REPO/.github/workflows/direct-steam.yml")
  lib=$(sed -n 's/^  LIB_X64_SHA256: //p' "$REPO/.github/workflows/direct-steam.yml")
  [ -n "$url" ] && [ -n "$sum" ] && [ -n "$lib" ] || { echo "direct-steam.yml no longer names the package"; return 1; }
  fetch "$url" "$sum" "$pkg" || skip "Valve's library (Steamworks.NET.AnyCPU package) could not be fetched and is not in $CACHE"
  unzip -q -j -o "$pkg" "runtimes/linux-x64/native/libsteam_api.so" -d "$D/valve"
  echo "$lib  $D/valve/libsteam_api.so" | sha256sum -c -
  sh "$T/steam/tests/real_library.sh" "$so" host "$D/valve/libsteam_api.so"
  sh "$T/steam/tests/client_layout.sh" "$so" "$CACHE/sdk-library" "$D/valve/libsteam_api.so" | tail -n 6 | cut -c1-400
}

c_agent_reap() { ( cd "$REPO" && python3 -m unittest tools/tests/test_droiddeck_agent.py -k adopted ); }

c_mono_init() {
  need_dotnet
  [ -n "$MONO_FW_DIR" ] && echo "Mono framework: $MONO_FW_DIR" || echo "Mono framework: the NuGet preview.7 pack (no 9.0.23 build found; set DIRECT_PREFLIGHT_MONO_FW)"
  [ -n "$GAME_DATA" ] || echo "the game is not installed: synthetic part only"
  ${MONO_FW_DIR:+env MONO_FW="$MONO_FW_DIR"} "$T/mono-init/run_tests.sh" "$D" ${GAME_DATA:+"$GAME_DATA"} \
    || { tail -n 30 "$D"/logs/s-*.log "$D"/logs/g-*.log 2>/dev/null | cut -c1-600; return 1; }
}

c_engine() {
  if [ -x "$GODOT" ]; then echo "$GODOT ($(date -r "$GODOT" '+%F %R'))"; return 0; fi
  [ $BUILD = 1 ] || skip "no desktop engine at $GODOT: run tools/direct/engine/build.sh linux-x86_64 (or pass --build, or set DIRECT_PREFLIGHT_GODOT)"
  [ "$GODOT" = "$W/out/linux-x86_64/godot" ] || skip "--build writes $W/out/linux-x86_64/godot, but DIRECT_PREFLIGHT_GODOT names $GODOT"
  [ -n "$SCONS_BIN" ] || skip "--build needs scons (set DIRECT_SCONS)"
  DIRECT_SCONS="$SCONS_BIN" DIRECT_JOBS="${DIRECT_JOBS:-6}" nice -n 10 "$T/engine/build.sh" linux-x86_64 > "$D/build.log" 2>&1 || { tail -n 40 "$D/build.log"; return 1; }
  tail -n 2 "$D/build.log"
  if [ -z "$KIT_CORECLR" ] && [ -n "$DOTNET_BIN" ]; then
    DIRECT_KIT_CORECLR=1 "$T/engine/build_kit.sh" linux-x64 > "$D/kit.log" 2>&1 || { tail -n 20 "$D/kit.log"; return 1; }
  fi
}

# The strings CI greps in libgodot_android.so, less the ones only Android code has.
SWITCHES_ALL=(DROIDDECK_DIRECT_STALL_DUMP DROIDDECK_DIRECT_TIMELINE DROIDDECK_DIRECT_OVERLAY_PACKS DROIDDECK_DIRECT_TEX_HALF_ABOVE
  DROIDDECK_DIRECT_LOAD_PUMP DROIDDECK_DIRECT_RENDER_CACHE_DIR DROIDDECK_DIRECT_FORCE_NO_BC DROIDDECK_NATIVE_INPUT_FLUSH
  "input events delivered in their own frame" DROIDDECK_DIRECT_FPS_TARGET DROIDDECK_DIRECT_FPS_CLAMP DROIDDECK_DIRECT_FRAMELOG
  DROIDDECK_DIRECT_SWAPPY DROIDDECK_DIRECT_PACER DROIDDECK_DIRECT_DOTNET_DIR "native_compat: module loaded")
SWITCHES_ANDROID=(DirectStall Java_com_droiddeck_launcher_direct_DirectPacingNative_nativeSetTarget DROIDDECK_DIRECT_CTIME_FLOOR)
tree_patches() {  # godot tree: the patch names CI greps
  local g=$1 bad=0 pair
  for pair in android_direct_mtime.py:drivers/unix/file_access_unix.cpp direct_diag.py:main/main.cpp direct_tex.py:scene/resources/compressed_texture.cpp \
      direct_overlay_packs.py:core/config/project_settings.cpp direct_load_pump.py:core/io/resource_loader.cpp \
      direct_render_cache_dir.py:servers/rendering/rendering_device.cpp input_same_frame.py:main/main.cpp input_same_frame.py:core/input/input.cpp \
      direct_pacing_target.py:core/config/engine.cpp direct_pacing_env.py:servers/rendering/rendering_device.cpp direct_framelog.py:main/main.cpp; do
    grep -q -F "${pair%%:*}" "$g/${pair#*:}" || { echo "not in the tree: ${pair%%:*} in ${pair#*:}"; bad=1; }
  done
  return $bad
}
stale_note() {  # binary: say so when the engine sources changed after it was built
  local b=$1 t dirty
  t=$(git -C "$REPO" log -1 --format=%ct -- tools/direct/engine/patches tools/direct/engine/src tools/direct/engine/pacing \
      tools/direct/engine/apply_patches.sh tools/direct/engine/build.sh tools/native-engine/patches tools/native-engine/modules 2>/dev/null) || return 0
  dirty=$(git -C "$REPO" status --porcelain -- tools/direct/engine/patches tools/direct/engine/src tools/direct/engine/pacing tools/native-engine/patches tools/native-engine/modules 2>/dev/null | head -1)
  [ -n "$t" ] && [ "$(stat -c %Y "$b")" -lt "$t" ] && echo "note: $(basename "$b") was built $(date -r "$b" '+%F %R'), before the last commit to the engine sources ($(date -d "@$t" '+%F %R'))"
  [ -n "$dirty" ] && echo "note: uncommitted changes in the engine sources; the binary may not have them"
  return 0
}

c_engine_switches() {
  local bad=0
  stale_note "$GODOT"
  has_all "$GODOT" "${SWITCHES_ALL[@]}" || bad=1
  if [ -d "$ENGINE_ROOT/godot/main" ]; then tree_patches "$ENGINE_ROOT/godot" || bad=1; else echo "no source tree at $ENGINE_ROOT/godot: binary only"; fi
  return $bad
}

c_textest() {
  need_tools xvfb-run; need_mem 2000
  ls /usr/share/vulkan/icd.d/lvp_icd*.json > /dev/null 2>&1 || skip "no lavapipe (mesa-vulkan-drivers)"
  nice -n 10 "$T/tex/tests/run_textest.sh" "$GODOT" "$(ctex_tool)" "$D" 3 > "$D/harness.txt" 2>&1 || { tail -n 6 "$D"/t/*.log | cut -c1-300; cat "$D/harness.txt"; return 1; }
  cat "$D/harness.txt"
}

run_limited() {  # name, the game's limit, env...
  local name=$1 limit=$2; shift 2
  mkdir -p "$D/fl-$name"
  if [ -n "$BENCH" ]; then
    env "$@" BENCH_GAME_MAX_FPS="$limit" DROIDDECK_DIRECT_FRAMELOG="$D/fl-$name" DROIDDECK_DIRECT_DOTNET_DIR="$WORK/desktop-bench/dotnet" \
      DOTNET_SYSTEM_GLOBALIZATION_INVARIANT=1 timeout 300 "$GODOT" --main-pack "$BENCH/NativeBench.pck" --headless > "$D/run-$name.log" 2>&1 || true
  else
    env "$@" BENCH_GAME_MAX_FPS="$limit" DROIDDECK_DIRECT_FRAMELOG="$D/fl-$name" HOME="$D/home" XDG_DATA_HOME="$D/home/data" \
      timeout 120 "$GODOT" --path "$D/project" --headless > "$D/run-$name.log" 2>&1 || true
  fi
}
c_limiter() {
  if [ -n "$BENCH" ]; then
    [ -f "$WORK/desktop-bench/dotnet/direct.properties" ] || skip "DIRECT_PREFLIGHT_BENCH is set but desktop-bench did not run first"
  else
    echo "no bench export: a GDScript stand-in sets Engine.max_fps in _ready, as the bench's Main.cs does"
    mkdir -p "$D/project" "$D/home"
    printf '[application]\nconfig/name="DirectLimiter"\nrun/main_scene="res://main.tscn"\n' > "$D/project/project.godot"
    printf '[gd_scene load_steps=2 format=3]\n[ext_resource type="Script" path="res://main.gd" id="1"]\n[node name="Main" type="Node"]\nscript = ExtResource("1")\n' > "$D/project/main.tscn"
    cat > "$D/project/main.gd" <<'GD'
extends Node
var frames := 0
func _ready():
	var limit := OS.get_environment("BENCH_GAME_MAX_FPS")
	if limit != "":
		Engine.max_fps = int(limit)
func _process(_delta):
	frames += 1
	if frames >= 520:
		get_tree().quit()
GD
  fi
  run_limited force240 240 DROIDDECK_DIRECT_FPS_TARGET=40 &
  run_limited raise25 25 DROIDDECK_DIRECT_FPS_TARGET=50 &
  run_limited off25 25 DROIDDECK_DIRECT_FPS_TARGET=100 DROIDDECK_DIRECT_FPS_CLAMP=off &
  run_limited min25 25 DROIDDECK_DIRECT_FPS_TARGET=100 DROIDDECK_DIRECT_FPS_CLAMP=min &
  wait
  local bad=0 c
  grep -q "direct: frame pacing: target 40 fps, clamp force" "$D/run-force240.log" || { echo "force240: no 'direct: frame pacing: target 40 fps, clamp force' line"; bad=1; }
  for c in "force240 25 2.5" "raise25 20 3" "off25 40 4" "min25 40 4"; do
    set -- $c
    printf '%-9s ' "$1"
    python3 "$T/engine/tests/check_framelog_run.py" "$D/fl-$1" "$2" "$3" 2>&1 || { bad=1; tail -n 5 "$D/run-$1.log" | cut -c1-300; }
  done
  return $bad
}

c_desktop_bench() {
  [ -n "$BENCH" ] || skip "no bench export: set DIRECT_PREFLIGHT_BENCH to a folder with NativeBench.pck (exported as CI's desktop job does, with the official 4.5.1 mono editor)"
  [ -f "$BENCH/NativeBench.pck" ] && [ -d "$BENCH/data_NativeBench_windows_x86_64" ] || { echo "$BENCH has no NativeBench.pck and data_NativeBench_windows_x86_64"; return 1; }
  [ -n "$KIT_CORECLR" ] || skip "no CoreCLR kit: DIRECT_KIT_CORECLR=1 tools/direct/engine/build_kit.sh linux-x64"
  python3 "$T/engine/compose.py" --game-dir "$BENCH" --kit "$KIT_CORECLR" --out "$D/dotnet" --machine x64
  test -s "$D/dotnet/Lanner.Direct.PreInit.dll"
  grep -qx 'STARTUP_HOOKS=Lanner.Direct.PreInit' "$D/dotnet/direct.properties"
  DROIDDECK_DIRECT_DOTNET_DIR="$D/dotnet" DOTNET_SYSTEM_GLOBALIZATION_INVARIANT=1 timeout 300 \
    "$GODOT" --main-pack "$BENCH/NativeBench.pck" --headless --verbose > "$D/run.log" 2>&1 || echo "exit $?"
  grep -E "direct:|native_compat: module|BENCH|ERROR|\.NET" "$D/run.log" | head -n 40
  local bad=0 s
  for s in "native_compat: module loaded" "direct: .NET assemblies from" "direct: .NET runtime .*libcoreclr.so (CoreCLR)" "direct: starting the runtime with [0-9]* assemblies" "BENCH"; do
    grep -q "$s" "$D/run.log" || { echo "missing in the log: $s"; bad=1; }
  done
  return $bad
}

c_game_boot() {
  need_game; need_tools bwrap sway grim; need_mem 4000
  ls /usr/share/vulkan/icd.d/lvp_icd*.json > /dev/null 2>&1 || skip "no lavapipe (mesa-vulkan-drivers)"
  [ -n "$KIT_CORECLR" ] || skip "no CoreCLR kit: DIRECT_KIT_CORECLR=1 tools/direct/engine/build_kit.sh linux-x64"
  # run_local.sh reads its engine from $DIRECT_WORK/out and keeps its sway socket under $DIRECT_WORK/proof/xdg: give it a work
  # folder of its own; a short one, because the socket path ($DIRECT_WORK/proof/xdg/wayland-1) is at most 107 bytes.
  local disp rc=0
  w=$(mktemp -d "${XDG_CACHE_HOME:-$HOME/.cache}/dpf.XXXXXX"); p=$w/proof; rt=$p/xdg; sway_pid=
  trap '[ -z "$sway_pid" ] || { kill "$sway_pid"; pkill -s "$sway_pid"; } 2>/dev/null || true; [ $KEEP = 1 ] || command rm -rf "$w"' EXIT
  [ ${#rt} -le 90 ] || skip "no short enough folder for the compositor's socket ($rt)"
  mkdir -p "$w/out/linux-x86_64" "$rt"; chmod 700 "$rt"
  ln -sfn "$GODOT" "$w/out/linux-x86_64/godot"
  ln -sfn "$w" "$D/w"
  # Our own headless sway, started as run_local.sh would, so that the X display its Xwayland got is known: the game's
  # window must not land on a display a person is looking at.
  printf 'output HEADLESS-1 resolution 1920x1080\nxwayland enable\nexec sh -c '"'"'echo "$DISPLAY" > %s/display'"'"'\n' "$rt" > "$p/sway.conf"
  ( cd "$p" && exec env -u DISPLAY -u WAYLAND_DISPLAY XDG_RUNTIME_DIR="$rt" WLR_BACKENDS=headless WLR_LIBINPUT_NO_DEVICES=1 \
      WLR_RENDERER=pixman setsid sway --unsupported-gpu -c "$p/sway.conf" > "$p/sway.log" 2>&1 ) &
  sway_pid=$!
  for _ in $(seq 60); do [ -s "$rt/display" ] && break; sleep 0.25; done
  disp=$(cat "$rt/display" 2>/dev/null || true)
  case $disp in :[0-9]*) ;; *) echo "the headless sway gave no X display"; tail -n 5 "$p/sway.log"; return 1 ;; esac
  [ "$disp" != "${DISPLAY:-}" ] || { echo "sway's display is the session's own ($disp)"; return 1; }
  echo "headless sway, X display $disp"
  GAME="$GAME_DIR" DIRECT_WORK="$w" DIRECT_KIT="$KIT_CORECLR" PROOF_DISPLAY="$disp" PROOF_SECONDS="${DIRECT_PREFLIGHT_BOOT_SECONDS:-45}" \
    nice -n 10 "$T/engine/proof/run_local.sh" || rc=$?
  [ $rc = 0 ] || tail -n 15 "$p/boot-plain.log" | cut -c1-300
  if [ -f "$p/shot-plain.png" ]; then command cp -f "$p/shot-plain.png" "$LOGS/game-boot.png"; echo "screenshot: $LOGS/game-boot.png"; fi
  return $rc
}

mono_kit() {  # the Mono kit with the pre-init assembly built from this tree by mono-init
  [ -n "$KIT_MONO" ] || skip "no desktop Mono kit (set DIRECT_PREFLIGHT_KIT_MONO; docs/direct/mono-init-1.md section 2 says how 9.0.23 was built)"
  local k=$D/kit pre=$WORK/mono-init/harness/Lanner.Direct.PreInit.dll
  mkdir -p "$k"
  command cp -rs "$KIT_MONO"/. "$k"/
  if [ -f "$pre" ]; then command rm -f "$k/Lanner.Direct.PreInit.dll"; command cp -f "$pre" "$k/Lanner.Direct.PreInit.dll"; fi
  echo "Mono kit: $KIT_MONO ($(strings -a "$KIT_MONO/libcoreclr.so" 2>/dev/null | grep -m1 -E '^9\.0\.[0-9]+(-[a-z0-9.]+)?\+[0-9a-f]{40}$' || echo "version not read")), pre-init from this tree: $([ -f "$pre" ] && echo yes || echo "no, the kit's own")" >&2
  echo "$k"
}

c_mono_probe() {
  need_game; need_dotnet; need_tools bwrap; need_mem 4000
  local k bad=0; k=$(mono_kit)
  GAME="$GAME_DIR" ENGINE="$GODOT" KIT="$k" "$T/mono-init/run_engine_probe.sh" "$D/on" on > "$D/on.log" 2>&1 &
  local on_pid=$!
  [ "$JOBS" -gt 1 ] || wait $on_pid || true
  # the same engine and game with the pre-init off must fail the way the phone did (lab 6)
  GAME="$GAME_DIR" ENGINE="$GODOT" KIT="$k" "$T/mono-init/run_engine_probe.sh" "$D/off" off DROIDDECK_DIRECT_PREINIT=0 > "$D/off.log" 2>&1 || true
  [ "$JOBS" -gt 1 ] && { wait $on_pid || true; }
  cut -c1-240 "$D/on.log"
  grep -q "direct: .NET runtime .*(Mono)" "$D/on.log" || { echo "the runtime in the kit is not Mono"; bad=1; }
  grep -q "direct-preinit: sts2: model list reordered for Mono" "$D/on.log" || { echo "missing: direct-preinit: sts2: model list reordered for Mono"; bad=1; }
  grep -q "monoinit-probe: done, 0 step(s) threw" "$D/on.log" || bad=1
  grep "monoinit-probe: " "$D/off.log" | cut -c1-240
  grep -q "ExecuteEssential: THREW .*KeyNotFoundException: The given key 'ENCHANTMENT.SHARP'" "$D/off.log" \
    || { echo "with the pre-init off the game's ModelDb.Init did not fail as on the phone: the probe has lost its teeth"; bad=1; }
  if [ -f "$WORK/mono-init/fp-g-coreclr-plain.txt" ]; then
    python3 "$T/mono-init/compare_fingerprints.py" "$WORK/mono-init/fp-g-coreclr-plain.txt" "$D/on/fingerprint-on.txt" \
      --allow-order All --allow-order AllAbstractModelSubtypes --allow-order _contentById || { echo "the model database differs from CoreCLR's"; bad=1; }
  fi
  return $bad
}

c_pad_probe() {
  need_game; need_dotnet; need_tools bwrap; need_mem 4000
  local k bad=0; k=$(mono_kit)
  local common=(env GAME="$GAME_DIR" ENGINE="$GODOT" KIT="$k" STEAM_OUT="$WORK/steam/out")
  "${common[@]}" "$T/steam/tests/pad_engine.sh" "$D/fix" fix > "$D/fix.log" 2>&1 &
  local fix_pid=$!
  [ "$JOBS" -gt 1 ] || wait $fix_pid || true
  "${common[@]}" "$T/steam/tests/pad_engine.sh" "$D/lab7" lab7 LANNER_STEAM_OVERLAY_NOTICES=pass > "$D/lab7.log" 2>&1 || { echo "lab7 run failed"; bad=1; }
  [ "$JOBS" -gt 1 ] && { wait $fix_pid || true; }
  grep -q "padprobe: done, ok" "$D/fix.log" || { echo "fix run failed"; bad=1; }
  cut -c1-300 "$D/fix.log"; cut -c1-300 "$D/lab7.log"
  # docs/direct/input-2.md section 4: with the shim's default the press comes back as the game's own action; with the
  # overlay notice passed on (lab 7) the game hears nothing.
  grep -q "not passed to the game" "$D/fix.log" || { echo "fix: the shim did not drop the overlay notice"; bad=1; }
  grep -Eq "summary: button_actions=[1-9][0-9]* stick_actions=[1-9]" "$D/fix.log" || { echo "fix: button and stick did not both arrive as the game's actions"; bad=1; }
  grep -q "passed to the game" "$D/lab7.log" && ! grep -q "not passed to the game" "$D/lab7.log" || { echo "lab7: the overlay notice was not passed on"; bad=1; }
  grep -q "summary: button_actions=0 stick_actions=0" "$D/lab7.log" || { echo "lab7: with the overlay notice passed on the pad should be dead, as on the phone: the reproduction is gone"; bad=1; }
  return $bad
}

c_android_so() {
  [ -f "$ANDROID_SO" ] || skip "no $ANDROID_SO: tools/direct/engine/build.sh android-arm64 (or set DIRECT_PREFLIGHT_ANDROID_SO)"
  [ -n "$NDK" ] || skip "no NDK $NDK_VER under $SDK"
  local tc=$NDK/toolchains/llvm/prebuilt/linux-x86_64 bad=0 f a
  echo "$ANDROID_SO ($(date -r "$ANDROID_SO" '+%F %R'))"
  stale_note "$ANDROID_SO"
  "$T/engine/check_so.sh" "$ANDROID_SO" "$tc" || bad=1
  has_all "$ANDROID_SO" "${SWITCHES_ALL[@]}" "${SWITCHES_ANDROID[@]}" || bad=1
  aligned() { a=$("$tc/bin/llvm-readelf" -lW "$1" | awk '$1=="LOAD"{print $NF}' | sort -u | tr '\n' ' '); [ "$a" = "0x4000 " ] || { echo "$(basename "$1"): LOAD alignment $a(16 KiB pages need 0x4000)"; bad=1; }; }
  aligned "$ANDROID_SO"
  if [ -n "$KIT_ANDROID" ]; then
    echo "kit: $KIT_ANDROID"
    for f in libmonosgen-2.0.so libmono-component-marshal-ilgen.so libSystem.Native.so GodotSharp.dll System.Private.CoreLib.dll Lanner.Direct.PreInit.dll; do
      [ -s "$KIT_ANDROID/$f" ] || { echo "the Android kit has no $f"; bad=1; }
    done
    grep -q '"preinit": "Lanner.Direct.PreInit.dll"' "$KIT_ANDROID/kit.json" || { echo "kit.json does not name the pre-init assembly"; bad=1; }
    grep -q 'Runtime.Mono.android-arm64/9\.0\.' "$KIT_ANDROID/kit.json" || { echo "kit.json: not a Mono android-arm64 9.0 runtime pack"; bad=1; }
    for f in "$KIT_ANDROID"/*.so; do aligned "$f"; done
    ! ls "$KIT_ANDROID" | grep -i steam || { echo "the kit holds a Steam file"; bad=1; }
  else
    echo "no Android kit found (tools/direct/engine/build_kit.sh android-arm64): library only"
  fi
  return $bad
}

gradle_env() {
  [ $HOST = 1 ] || skip "opt-in: pass --host (Gradle, minutes; writes app/build)"
  [ -n "$JAVA17" ] || skip "no JDK 17 (set JAVA_HOME)"
  [ -d "$SDK/platforms" ] || skip "no Android SDK at $SDK (set ANDROID_HOME)"
  [ -n "$(ls -A "$REPO/external/MaliBridge" 2>/dev/null)" ] || skip "external/MaliBridge is empty: git submodule update --init external/MaliBridge"
  export JAVA_HOME="$JAVA17" ANDROID_HOME="$SDK" GITHUB_ACTIONS=false
  cd "$REPO"
}
c_host() {
  gradle_env
  # one Gradle at a time in this tree
  flock "$OUT/gradle.lock" nice -n 10 ./gradlew --no-daemon --console=plain :app:testDebugUnitTest --tests 'com.droiddeck.launcher.direct.*' \
    --tests 'com.droiddeck.launcher.session.ExperimentsTest' > "$D/host-test.log" 2>&1 || { grep -v '^w: ' "$D/host-test.log" | tail -n 80; return 1; }
  tail -n 5 "$D/host-test.log"
  python3 - "$REPO/app/build/test-results/testDebugUnitTest" <<'PY'
import glob, sys, xml.etree.ElementTree as ET
t = f = 0
for p in glob.glob(sys.argv[1] + "/TEST-*.xml"):
    r = ET.parse(p).getroot(); t += int(r.get("tests")); f += int(r.get("failures")) + int(r.get("errors"))
print("%d tests, %d failed" % (t, f))
PY
}
c_host_compile() {
  gradle_env
  [ -n "$AAR_DIR" ] || skip "no godot-lib.template_release.aar: tools/direct/engine/build.sh aar (or set DIRECT_PREFLIGHT_AAR)"
  [ -n "$KIT_ANDROID" ] || skip "no Android kit: tools/direct/engine/build_kit.sh android-arm64 (or set DIRECT_PREFLIGHT_KIT_ANDROID)"
  [ -n "$NDK" ] || skip "no NDK $NDK_VER under $SDK"
  local sw=$CACHE/swnet m a
  [ -f "$sw/steamworks-net.json" ] || sh "$T/steam/fetch-steamworks-net.sh" "$sw" || skip "Steamworks.NET could not be fetched (network)"
  flock "$OUT/gradle.lock" nice -n 10 ./gradlew --no-daemon --console=plain :app:compileDebugKotlin :app:processDebugMainManifest :app:mergeDebugAssets \
    -PdirectEngineAar="$AAR_DIR/godot-lib.template_release.aar" -PdirectKitDir="$KIT_ANDROID" -PdirectSteamworksNetDir="$sw" -PndkVersion="$NDK_VER" \
    > "$D/host-compile.log" 2>&1 || { grep -v '^w: ' "$D/host-compile.log" | tail -n 80; return 1; }
  tail -n 5 "$D/host-compile.log"
  m=$(find app/build/intermediates -name AndroidManifest.xml -path '*merged_manifest*' | head -1)
  grep -q 'com.droiddeck.launcher.direct.DirectEngineActivity' "$m"
  a=$(find app/build/intermediates -type d -name 'direct' -path '*mergeDebugAssets*' | head -1)/managed
  test -s "$a/Steamworks.NET.dll"; test -s "$a/Steamworks.NET.LICENSE.txt"
  grep -q "$(sha256sum "$a/Steamworks.NET.dll" | cut -d' ' -f1)" "$a/managed.json"
}

# ---- which to run ----
declare -A WANT STATE SECS
in_list() { case ",$1," in *",$2,"*) return 0 ;; esac; return 1; }
for n in ${ONLY//,/ } ${SKIPS//,/ }; do [ -n "${DESC[$n]:-}" ] || { echo "preflight: no check named $n (see --list)" >&2; exit 64; }; done
for n in "${ORDER[@]}"; do
  WANT[$n]=1
  [ -n "$ONLY" ] && ! in_list "$ONLY" "$n" && WANT[$n]=0
  in_list "$SKIPS" "$n" && WANT[$n]=0
done
in_list "$ONLY" host || in_list "$ONLY" host-compile && HOST=1
if [ -n "$ONLY" ]; then
  changed=1
  while [ $changed = 1 ]; do
    changed=0
    for n in "${ORDER[@]}"; do
      [ "${WANT[$n]}" = 1 ] || continue
      for d in ${DEPS[$n]}; do
        [ "${WANT[$d]}" = 1 ] || in_list "$SKIPS" "$d" || { WANT[$d]=1; changed=1; }
      done
    done
  done
fi
# desktop-bench composes the folder the limiter's bench runs use
[ -n "$BENCH" ] && DEPS[limiter]="engine desktop-bench"

now_ms() { local t=${EPOCHREALTIME/[.,]/}; echo $((t / 1000)); }
fmt_s() { printf '%d.%ds' $(($1 / 1000)) $(($1 % 1000 / 100)); }
report() {  # name, state, ms, note
  STATE[$1]=$2
  case $2 in
    pass) printf 'PASS  %-16s %7s\n' "$1" "$(fmt_s "$3")"; SECS[$1]=$3 ;;
    fail) printf 'FAIL  %-16s %7s  %s\n' "$1" "$(fmt_s "$3")" "$LOGS/$1.log"; SECS[$1]=$3 ;;
    skip) printf 'SKIP  %-16s %7s  %s\n' "$1" "-" "$4" ;;
  esac
}
run_check() {
  NAME=$1; D=$WORK/$1
  mkdir -p "$D"
  ( set -e; cd "$D"; "c_${1//-/_}" ) > "$LOGS/$1.log" 2>&1
}

echo "preflight: $(git -C "$REPO" rev-parse --short HEAD 2>/dev/null) $(git -C "$REPO" branch --show-current 2>/dev/null), load$(uptime | sed 's/.*load average://'), $JOBS at once"
echo "preflight: engine $([ -x "$GODOT" ] && echo "$GODOT" || echo "(none at $GODOT)"); game $([ -n "$GAME_DIR" ] && echo "installed" || echo "not found"); dotnet ${DOTNET_BIN:-none}"
echo "preflight: logs in $LOGS"
T0=$(now_ms)
declare -A PIDNAME START HELD
running=0
trap 'kill $(jobs -p) 2>/dev/null' INT TERM
for n in "${ORDER[@]}"; do
  [ "${WANT[$n]}" = 1 ] && STATE[$n]=pending || STATE[$n]=off
done
while :; do
  pending=0
  for n in "${ORDER[@]}"; do
    [ "${STATE[$n]}" = pending ] || continue
    blocked= ready=1
    for d in ${DEPS[$n]}; do
      case ${STATE[$d]} in
        pass) ;;
        fail) blocked="needs $d, which failed" ;;
        skip) blocked="needs $d, which was skipped" ;;
        off) blocked="needs $d, which was left out" ;;
        *) ready=0 ;;
      esac
    done
    if [ -n "$blocked" ]; then report "$n" skip 0 "$blocked"; continue; fi
    pending=$((pending + 1))
    [ $ready = 1 ] && [ $running -lt "$JOBS" ] || continue
    l=${LOCKOF[$n]:-}
    [ -z "$l" ] || [ -z "${HELD[$l]:-}" ] || continue
    [ -z "$l" ] || HELD[$l]=$n
    START[$n]=$(now_ms); STATE[$n]=running
    run_check "$n" &
    PIDNAME[$!]=$n; running=$((running + 1)); pending=$((pending - 1))
  done
  [ $running -gt 0 ] || break
  pid=; rc=0
  wait -n -p pid || rc=$?
  [ -n "$pid" ] || break
  n=${PIDNAME[$pid]}; running=$((running - 1))
  l=${LOCKOF[$n]:-}; [ -z "$l" ] || HELD[$l]=
  ms=$(( $(now_ms) - START[$n] ))
  case $rc in
    0) report "$n" pass $ms ;;
    77) report "$n" skip 0 "$(cat "$ST/$n.skip" 2>/dev/null || echo "skipped")" ;;
    *) report "$n" fail $ms ;;
  esac
done

passed=0 failed=0 skipped=0
for n in "${ORDER[@]}"; do
  case ${STATE[$n]} in pass) passed=$((passed + 1)) ;; fail) failed=$((failed + 1)) ;; skip) skipped=$((skipped + 1)) ;; esac
done
for n in "${ORDER[@]}"; do
  [ "${STATE[$n]}" = fail ] || continue
  echo "---- $n (last lines of $LOGS/$n.log)"
  tail -n 25 "$LOGS/$n.log" | cut -c1-400
done
if [ $KEEP = 0 ]; then
  for n in "${ORDER[@]}"; do [ "${STATE[$n]}" = fail ] || command rm -rf "${WORK:?}/$n"; done
fi
echo "preflight: $passed passed, $failed failed, $skipped skipped in $(( ($(now_ms) - T0 + 500) / 1000 ))s; logs in $LOGS$([ $KEEP = 1 ] && echo ", work in $WORK")"
[ $failed = 0 ]
