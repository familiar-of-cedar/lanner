#!/usr/bin/env bash
# Lanner Direct, the pad with Steam present: LOCAL-ONLY proof on the owner's machine (docs/direct/input-2.md).
# Boots the owner's installed game on the desktop build of the Direct engine (headless, as tools/direct/mono-init/
# run_engine_probe.sh does) with the Steam shim in its launch folder, lets the game's own controller code run against
# the shim, the proxy and the TEST DOUBLE of Valve's library, and sends a synthetic pad press through the engine.
#
#   1. The game starts with the shim and NO proxy: its own Steam init fails ("no Steam proxy"), it shows its own
#      "Steam Error" dialog. Nothing pretends to be Steam for the game's start-up.
#   2. The proxy is started with the test double as "the library" (never Valve's library, never a Steam client), told to
#      answer "Steam is running" and "N Steam Input controllers", and optionally to post GameOverlayActivated_t
#      (active) at the first callback frame, which is what lab 7's census says the phone's Steam did.
#   3. The test-only startup hook (tests/managed/padprobe) calls the game's own Steam init and controller-manager init
#      and injects joypad 15 events; the game's per-frame controller code does the rest.
#
# What it does NOT do: no Steam, no Valve binary, no network (bwrap --unshare-net), the real ~/.steam and the save
# folder hidden, scratch HOME. Game files are only read in place; everything written stays under OUT.
#
#   GAME="<Steam library>/steamapps/common/Slay the Spire 2" ENGINE=<godot binary> KIT=<kit folder> STEAM_OUT=<build.sh OUT> \
#     tools/direct/steam/tests/pad_engine.sh OUT NAME [K=V ...]
#
# K=V: environment for the engine process, i.e. for the shim (LANNER_STEAM_OVERLAY_NOTICES=pass, LANNER_STEAM_INPUT=none).
# PAD_OVERLAY_NOTICE=1 (default 1): the double posts GameOverlayActivated_t active=1 for app 2868840.
# PAD_CONTROLLERS=N (default 0): what the double answers to ISteamInput::GetConnectedControllers.
# Prints the probe's lines, the game's own CONTROLLER DETECTED line if any, and the proxy's census of Steam Input calls.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
: "${GAME:?set GAME to the installed game folder}" "${ENGINE:?set ENGINE to the Direct desktop engine binary}" "${KIT:?set KIT to a Direct kit folder}" "${STEAM_OUT:?set STEAM_OUT to the folder tools/direct/steam/build.sh wrote (host target)}"
OUT=$(realpath -m "${1:?usage: pad_engine.sh OUT NAME [K=V ...]}"); NAME=${2:?name}; shift 2
case $OUT in "$(cd "$HERE/../../../.." && pwd)"/*) echo "OUT must be outside the repository" >&2; exit 2;; esac
DOTNET=${DOTNET:-dotnet}
SECS=${PROBE_SECONDS:-90}
SHIM=$STEAM_OUT/host/libsteam_api.so; MOCK=$STEAM_OUT/host/libsteam_api_mock.so; PROXY=$STEAM_OUT/host/lanner-steam-proxy
for f in "$SHIM" "$MOCK" "$PROXY"; do [ -f "$f" ] || { echo "missing $f (run tools/direct/steam/build.sh SDK $STEAM_OUT host)" >&2; exit 2; }; done
mkdir -p "$OUT/game" "$OUT/home/.local/share" "$OUT/home/.config" "$OUT/home/.cache" "$OUT/probe"
if [ -z "${PROBE_DLL:-}" ]; then
  command rm -rf "$OUT/probe-src"; mkdir -p "$OUT/probe-src"
  command cp -r "$HERE/managed/padprobe" "$OUT/probe-src/"
  ( cd "$OUT/probe-src/padprobe" && "$DOTNET" build PadProbe.csproj -c Release -o "$OUT/probe" -v q "-p:GodotSharpDll=$KIT/GodotSharp.dll" >"$OUT/probe-build.log" 2>&1 ) || { tail -20 "$OUT/probe-build.log"; exit 1; }
  PROBE_DLL=$OUT/probe/PadProbe.dll
fi
ln -sfn "$GAME/SlayTheSpire2.pck" "$OUT/game/SlayTheSpire2.pck"
for d in "$GAME"/data_*_x86_64; do ln -sfn "$d" "$OUT/game/$(basename "$d")"; done
D=$OUT/dotnet-$NAME
python3 "$HERE/../../engine/compose.py" --game-dir "$OUT/game" --kit "$KIT" --out "$D" --machine x64 --native "$SHIM:libsteam_api.so" > "$OUT/compose-$NAME.log"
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
  LANNER_STEAM_SOCKET="$SOCK" PADPROBE_GO="$GO" PADPROBE_RUN_MS="${PAD_RUN_MS:-6000}" "$@" \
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
  grep -q 'padprobe: done' "$LOG" 2>/dev/null && break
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
echo "== $NAME: overlay notice posted ${PAD_OVERLAY_NOTICE:-1}, Steam Input controllers ${PAD_CONTROLLERS:-0}, shim environment: ${*:-(defaults)}"
grep -a -E 'padprobe:|lanner-steam: (Steam |SteamAPI_ISteamInput)|CONTROLLER DETECTED|Steam Input' "$LOG" | sed -E 's/^\[[0-9.]+\] ?//' | cut -c1-400 || true
echo "-- the proxy's census (calls that reached \"Steam\", callbacks it posted)"
grep -q 'lanner-steam-proxy: exit' "$PLOG" || echo "(the proxy did not write its census: it was still running)"
grep -E 'census: [0-9]+ (SteamAPI_ISteamInput|of callback 331)' "$PLOG" | sed 's/^lanner-steam-proxy: //' || echo "(no Steam Input call reached the proxy)"
python3 - "$LOG" "$PLOG" <<'PY'
import re, sys
log, plog = (open(p, errors="replace").read() for p in sys.argv[1:3])
m = re.search(r"summary: .*?frames=(\d+) ms=(\d+)", log)
if m:
    frames, ms = int(m.group(1)), int(m.group(2))
    per = {n: int(c) for c, n in re.findall(r"census: (\d+) SteamAPI_ISteamInput_(\w+)", plog)}
    total = sum(per.values())
    print("-- %d Steam Input round trips in about %.1f s and %d frames after the game's controller init: %.2f a frame"
          % (total, ms / 1000.0, frames, total / max(frames, 1)))
PY
grep -q 'padprobe: done, ok' "$LOG"
