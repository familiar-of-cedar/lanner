#!/usr/bin/env bash
# Lanner Direct input buffer: LOCAL-ONLY check of the shipping assembly inside the Direct desktop engine with the
# owner's installed game (docs/direct/input-3.md, section 7). The harness is tools/direct/steam/tests/pad_engine.sh's
# (headless, no Steam, no network, the shim + proxy + TEST DOUBLE of the library standing in for Steam, the real
# ~/.steam and the save folder hidden); see that file for what each step is. Differences: the kit gets the freshly
# built Lanner.Direct.InputFeel.dll, compose.py names it in STARTUP_HOOKS (DROIDDECK_DIRECT_INPUT_BUFFER=1, as the
# phone's host does), and probe/FeelProbe.cs runs the checks. The last check delivers a held select press to the
# game's own Steam dialog, whose button quits the game: the run passes when the engine then exits by itself.
#
#   GAME="<Steam library>/steamapps/common/Slay the Spire 2" ENGINE=<godot binary> KIT=<kit folder> STEAM_OUT=<build.sh host OUT> \
#     tools/direct/mono-init/inputfeel/probe/run_engine_probe.sh OUT
#
# Never starts Steam. Game files are only read in place; everything written stays under OUT (outside the repository).
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../../../../.." && pwd)
: "${GAME:?set GAME to the installed game folder}" "${ENGINE:?set ENGINE to the Direct desktop engine binary}" "${KIT:?set KIT to a Direct kit folder}" "${STEAM_OUT:?set STEAM_OUT to the folder tools/direct/steam/build.sh wrote (host target)}"
OUT=$(realpath -m "${1:?usage: run_engine_probe.sh OUT}")
case $OUT in "$ROOT"/*) echo "OUT must be outside the repository" >&2; exit 2;; esac
DOTNET=${DOTNET:-dotnet}
SECS=${PROBE_SECONDS:-120}
export DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_NOLOGO=1
SHIM=$STEAM_OUT/host/libsteam_api.so; MOCK=$STEAM_OUT/host/libsteam_api_mock.so; PROXY=$STEAM_OUT/host/lanner-steam-proxy
for f in "$SHIM" "$MOCK" "$PROXY"; do [ -f "$f" ] || { echo "missing $f (run tools/direct/steam/build.sh SDK $STEAM_OUT host)" >&2; exit 2; }; done
command rm -rf "$OUT/src" "$OUT/kit" "$OUT/feel" "$OUT/probe"
mkdir -p "$OUT/game" "$OUT/home/.local/share" "$OUT/home/.config" "$OUT/home/.cache" "$OUT/src" "$OUT/kit"
command cp -r "$HERE/.." "$OUT/src/inputfeel"
( cd "$OUT/src/inputfeel" && "$DOTNET" build Lanner.Direct.InputFeel.csproj -c Release -o "$OUT/feel" -v q > "$OUT/build-feel.log" 2>&1 ) || { tail -20 "$OUT/build-feel.log"; exit 1; }
( cd "$OUT/src/inputfeel/probe" && "$DOTNET" build FeelProbe.csproj -c Release -o "$OUT/probe" -v q "-p:GodotSharpDll=$KIT/GodotSharp.dll" "-p:FeelDll=$OUT/feel/Lanner.Direct.InputFeel.dll" > "$OUT/build-probe.log" 2>&1 ) || { tail -20 "$OUT/build-probe.log"; exit 1; }
for f in "$KIT"/*; do [ -f "$f" ] && ln -sfn "$f" "$OUT/kit/$(basename "$f")"; done
command cp -f "$OUT/feel/Lanner.Direct.InputFeel.dll" "$OUT/kit/"
ln -sfn "$GAME/SlayTheSpire2.pck" "$OUT/game/SlayTheSpire2.pck"
for d in "$GAME"/data_*_x86_64; do ln -sfn "$d" "$OUT/game/$(basename "$d")"; done
D=$OUT/dotnet
DROIDDECK_DIRECT_INPUT_BUFFER=1 python3 "$ROOT/tools/direct/engine/compose.py" --game-dir "$OUT/game" --kit "$OUT/kit" --out "$D" --machine x64 --native "$SHIM:libsteam_api.so" > "$OUT/compose.log"
grep -q '^STARTUP_HOOKS=.*Lanner.Direct.InputFeel' "$D/direct.properties" || { echo "compose.py did not name the input buffer in STARTUP_HOOKS" >&2; exit 1; }
python3 - "$D/direct.properties" "$OUT/probe/FeelProbe.dll" <<'PY'
import sys
p, probe = sys.argv[1:3]
lines = [l + ":" + probe if l.startswith("STARTUP_HOOKS=") else l for l in open(p).read().splitlines()]
open(p, "w").write("\n".join(lines) + "\n")
PY
grep '^STARTUP_HOOKS=' "$D/direct.properties"
S=$(mktemp -d "${XDG_RUNTIME_DIR:-/tmp}/lfeel.XXXXXX")
SOCK=$S/s.sock; CONTROL=$S/control; GO=$S/go
LOG=$OUT/boot.log; PLOG=$OUT/proxy.log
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
setsid "${SANDBOX[@]}" \
  env -i PATH=/usr/bin:/bin HOME="$OUT/home" XDG_DATA_HOME="$OUT/home/.local/share" XDG_CONFIG_HOME="$OUT/home/.config" \
  XDG_CACHE_HOME="$OUT/home/.cache" LANG=en_US.UTF-8 DROIDDECK_DIRECT_DOTNET_DIR="$D" DROIDDECK_NATIVE_LOG_TIME=1 \
  DROIDDECK_NATIVE_INPUT_FLUSH="${INPUT_FLUSH:-process}" DROIDDECK_DIRECT_INPUT_BUFFER=1 LANNER_STEAM_SOCKET="$SOCK" PADPROBE_GO="$GO" \
  timeout --foreground -s KILL "$SECS" "$ENGINE" --main-pack "$OUT/game/SlayTheSpire2.pck" --audio-driver Dummy --headless > "$LOG" 2>&1 &
pid=$!
nap() { python3 -c "import time; time.sleep($1)"; }
for _ in $(seq 120); do
  grep -q 'Falling back to standard input' "$LOG" 2>/dev/null && break
  kill -0 $pid 2>/dev/null || { echo "the engine exited before the game reached its Steam dialog" >&2; tail -30 "$LOG" >&2; exit 1; }
  nap 0.5
done
grep -q 'Failed to initialize Steam' "$LOG" || { echo "the game did not report its own Steam init failure" >&2; exit 1; }
nap 2
printf 'postbytes 331 %s\n' "$(python3 -c 'import struct; print(struct.pack("<BBxxII", 1, 0, 2868840, 4242).hex())')" > "$CONTROL"
setsid "${SANDBOX[@]}" env -i PATH=/usr/bin:/bin LANNER_MOCK_CONTROL="$CONTROL" \
  LANNER_MOCK_ANSWERS="SteamAPI_IsSteamRunning=1,SteamAPI_ISteamInput_Init=1,SteamAPI_ISteamInput_GetConnectedControllers=0" \
  "$PROXY" --socket "$SOCK" --lib "$MOCK" 2> "$PLOG" &
ppid=$!
for _ in $(seq 100); do [ -S "$SOCK" ] && break; nap 0.1; done
[ -S "$SOCK" ] || { echo "the proxy did not come up" >&2; cat "$PLOG" >&2; exit 1; }
: > "$GO"
quit=no
for _ in $(seq $((SECS * 2))); do
  grep -q 'padprobe: STILL-RUNNING\|padprobe: done, .*\(THREW\|FAILED\|never\|could not\)' "$LOG" 2>/dev/null && break
  if ! kill -0 $pid 2>/dev/null; then quit=yes; break; fi
  nap 0.5
done
kill -KILL -- "-$pid" 2>/dev/null || true
wait $pid 2>/dev/null || true
pid=
kill -- "-$ppid" 2>/dev/null || true
wait $ppid 2>/dev/null || true
ppid=
grep -a -E 'padprobe:|direct-inputfeel:|direct-preinit: (Mono|sts2: model)|native_compat: input' "$LOG" | sed -E 's/^\[[0-9.]+\] ?//' | cut -c1-420 || true
grep -q 'padprobe: done, ok' "$LOG" || { echo "run_engine_probe: FAILED (no 'done, ok')"; exit 1; }
if [ "$quit" = yes ] && ! grep -q 'padprobe: STILL-RUNNING' "$LOG"; then
  echo "padprobe: ok   4. the delivered select reached the game's own dialog: the game quit by itself"
  echo "run_engine_probe: PASS"
else
  echo "run_engine_probe: FAILED (the game did not quit after the delivered select)"; exit 1
fi
