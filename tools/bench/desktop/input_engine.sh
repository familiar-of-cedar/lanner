#!/usr/bin/env bash
# Lanner bench: how short a press and how tight a gap the game's own input code accepts. LOCAL-ONLY, owner's machine.
# Same harness as tools/direct/steam/tests/pad_engine.sh on direct/lab8 (docs/direct/input-2.md): the owner's installed
# game runs on the desktop Direct engine, headless, no Steam and no network (bwrap), the shim + proxy + TEST DOUBLE of
# the library standing in for Steam, real ~/.steam and the save folder hidden. Instead of one d-pad press this runs
# inputprobe/InputProbe.cs: series of pad and key presses with a given hold and gap (in frames) and counts the game's
# own action events (ui_select, ui_end_turn, mega_select_card_N, ...) that come out.
#
#   LAB8=<checkout or `git archive` of origin/direct/lab8 holding tools/direct> \
#   GAME="<Steam library>/steamapps/common/Slay the Spire 2" ENGINE=<godot binary> KIT=<kit folder> STEAM_OUT=<build.sh host OUT> \
#     tools/bench/desktop/input_engine.sh OUT NAME
#
# Never starts Steam. Game files are only read in place; everything written stays under OUT (outside the repository).
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
: "${LAB8:?set LAB8 to a tree holding tools/direct from origin/direct/lab8 (engine/compose.py)}"
: "${GAME:?set GAME to the installed game folder}" "${ENGINE:?set ENGINE to the Direct desktop engine binary}" "${KIT:?set KIT to a Direct kit folder}" "${STEAM_OUT:?set STEAM_OUT to the folder tools/direct/steam/build.sh wrote (host target)}"
OUT=$(realpath -m "${1:?usage: pad_engine.sh OUT NAME [K=V ...]}"); NAME=${2:?name}; shift 2
case $OUT in "$(cd "$HERE/../../.." && pwd)"/*) echo "OUT must be outside the repository" >&2; exit 2;; esac
DOTNET=${DOTNET:-dotnet}
SECS=${PROBE_SECONDS:-90}
SHIM=$STEAM_OUT/host/libsteam_api.so; MOCK=$STEAM_OUT/host/libsteam_api_mock.so; PROXY=$STEAM_OUT/host/lanner-steam-proxy
for f in "$SHIM" "$MOCK" "$PROXY"; do [ -f "$f" ] || { echo "missing $f (run tools/direct/steam/build.sh SDK $STEAM_OUT host)" >&2; exit 2; }; done
mkdir -p "$OUT/game" "$OUT/home/.local/share" "$OUT/home/.config" "$OUT/home/.cache" "$OUT/probe"
if [ -z "${PROBE_DLL:-}" ]; then
  command rm -rf "$OUT/probe-src"; mkdir -p "$OUT/probe-src"
  command cp -r "$HERE/inputprobe" "$OUT/probe-src/"
  ( cd "$OUT/probe-src/inputprobe" && "$DOTNET" build InputProbe.csproj -c Release -o "$OUT/probe" -v q "-p:GodotSharpDll=$KIT/GodotSharp.dll" >"$OUT/probe-build.log" 2>&1 ) || { tail -20 "$OUT/probe-build.log"; exit 1; }
  PROBE_DLL=$OUT/probe/InputProbe.dll
fi
ln -sfn "$GAME/SlayTheSpire2.pck" "$OUT/game/SlayTheSpire2.pck"
for d in "$GAME"/data_*_x86_64; do ln -sfn "$d" "$OUT/game/$(basename "$d")"; done
D=$OUT/dotnet-$NAME
python3 "$LAB8/tools/direct/engine/compose.py" --game-dir "$OUT/game" --kit "$KIT" --out "$D" --machine x64 --native "$SHIM:libsteam_api.so" > "$OUT/compose-$NAME.log"
python3 - "$D/direct.properties" "$PROBE_DLL" <<'PY'
import sys
p, probe = sys.argv[1:3]
lines = open(p).read().splitlines()
if any(l.startswith("STARTUP_HOOKS=") for l in lines):
    lines = [l + ":" + probe if l.startswith("STARTUP_HOOKS=") else l for l in lines]
else:
    lines.append("STARTUP_HOOKS=" + probe)
open(p, "w").write("\n".join(lines) + "\n")
PY
# a unix socket path is at most 107 bytes
S=$(mktemp -d "${XDG_RUNTIME_DIR:-/tmp}/lpad.XXXXXX")
SOCK=$S/s.sock; CONTROL=$S/control; GO=$S/go
LOG=$OUT/boot-$NAME.log; PLOG=$OUT/proxy-$NAME.log
command rm -f "$LOG" "$PLOG"
ppid=
pid=
cleanup() {
  [ -z "$ppid" ] || kill -- "-$ppid" 2>/dev/null || true
  [ -z "$pid" ] || kill -KILL -- "-$pid" 2>/dev/null || true
  command rm -rf "$S"
}
trap cleanup EXIT
SANDBOX=(bwrap --die-with-parent --unshare-net --dev-bind / / --tmpfs "$HOME/.steam" --tmpfs "$HOME/.local/share/SlayTheSpire2")
# each side in a process group of its own, so that all of it can be stopped (bwrap does not pass a signal on)
setsid "${SANDBOX[@]}" \
  env -i PATH=/usr/bin:/bin HOME="$OUT/home" XDG_DATA_HOME="$OUT/home/.local/share" XDG_CONFIG_HOME="$OUT/home/.config" \
  XDG_CACHE_HOME="$OUT/home/.cache" LANG=en_US.UTF-8 DROIDDECK_DIRECT_DOTNET_DIR="$D" DROIDDECK_NATIVE_LOG_TIME=1 \
  LANNER_STEAM_SOCKET="$SOCK" INPUTPROBE_GO="$GO" INPUTPROBE_RUN_MS="${PAD_RUN_MS:-6000}" "$@" \
  timeout --foreground -s KILL "$SECS" "$ENGINE" --main-pack "$OUT/game/SlayTheSpire2.pck" --audio-driver Dummy --headless > "$LOG" 2>&1 &
pid=$!
nap() { python3 -c "import time; time.sleep($1)"; }
# 1. the game's own start-up, with the shim and no proxy: its Steam error dialog
for _ in $(seq 120); do
  grep -q 'Falling back to standard input' "$LOG" 2>/dev/null && break
  kill -0 $pid 2>/dev/null || { echo "the engine exited before the game reached its Steam dialog" >&2; tail -30 "$LOG" >&2; exit 1; }
  nap 0.5
done
grep -q 'Failed to initialize Steam' "$LOG" || { echo "the game did not report its own Steam init failure" >&2; exit 1; }
nap 2
# 2. the proxy, with the test double as the library
if [ "${PAD_OVERLAY_NOTICE:-1}" = 1 ]; then
  # GameOverlayActivated_t { uint8 m_bActive = 1; bool m_bUserInitiated = 0; AppId_t m_nAppID = 2868840; uint32 m_dwOverlayPID = 4242 }
  printf 'postbytes 331 %s\n' "$(python3 -c 'import struct; print(struct.pack("<BBxxII", 1, 0, 2868840, 4242).hex())')" > "$CONTROL"
fi
setsid "${SANDBOX[@]}" env -i PATH=/usr/bin:/bin LANNER_STEAM_CENSUS=1 LANNER_MOCK_CONTROL="$CONTROL" \
  LANNER_MOCK_ANSWERS="SteamAPI_IsSteamRunning=1,SteamAPI_ISteamInput_Init=1,SteamAPI_ISteamInput_GetConnectedControllers=${PAD_CONTROLLERS:-0}" \
  "$PROXY" --socket "$SOCK" --lib "$MOCK" 2> "$PLOG" &
ppid=$!
for _ in $(seq 100); do [ -S "$SOCK" ] && break; nap 0.1; done
[ -S "$SOCK" ] || { echo "the proxy did not come up" >&2; cat "$PLOG" >&2; exit 1; }
# 3. the probe
: > "$GO"
for _ in $(seq $((SECS * 2))); do
  grep -q 'inputprobe: done' "$LOG" 2>/dev/null && break
  kill -0 $pid 2>/dev/null || break
  nap 0.5
done
nap 0.5
kill -KILL -- "-$pid" 2>/dev/null || true
wait $pid 2>/dev/null || true
pid=
# the proxy ends when the game's connection closes, and writes its census then
for _ in $(seq 100); do grep -q 'lanner-steam-proxy: exit' "$PLOG" 2>/dev/null && break; kill -0 $ppid 2>/dev/null || break; nap 0.1; done
kill -- "-$ppid" 2>/dev/null || true
wait $ppid 2>/dev/null || true
ppid=
echo "== $NAME"
grep -a -E 'inputprobe:|CONTROLLER DETECTED|MOUSE DETECTED|KEYBOARD' "$LOG" | sed -E 's/^\[[0-9.]+\] ?//' | cut -c1-400 || true
grep -q 'inputprobe: done, ok' "$LOG"
