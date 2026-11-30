#!/usr/bin/env bash
# Lanner Direct, mono-init: LOCAL-ONLY probe on the owner's machine. Boots the owner's installed game on the desktop
# build of the Direct engine (as tools/direct/engine/proof/run_local.sh does, headless), with our pre-init startup
# hook from the kit and the test-only probe hook, which then calls the game's own initialisation on the engine's
# main thread:
#
#   OneTimeInitialization.ExecuteVeryEarly -> ExecuteEssential (-> ModelDb.Init, the call that failed on the phone)
#   -> ExecuteDeferred
#
# What it does NOT do: no Steam. No Steamworks library is put in the launch folder, nothing pretends to be a Steam
# client; the game's own start-up stops at its "Steam Error" dialog as in the earlier proofs, and the probe calls the
# initialisation that start-up would have reached. Network-less sandbox (bwrap --unshare-net), scratch HOME, the real
# ~/.steam and the save folder hidden. Game files are only read in place; everything written stays under OUT.
#
#   GAME="<Steam library>/steamapps/common/Slay the Spire 2" ENGINE=<godot binary> KIT=<kit folder> \
#     tools/direct/mono-init/run_engine_probe.sh OUT NAME [K=V ...]
#
# K=V: extra environment for the engine (DROIDDECK_DIRECT_PREINIT=0 to see the failure, HARNESS_STACK=1 for stacks).
# PROBE_STEPS replaces the steps; PROBE_DLL is the built MonoInitProbe.dll (default: built here with `dotnet`).
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
: "${GAME:?set GAME to the installed game folder}" "${ENGINE:?set ENGINE to the Direct desktop engine binary}" "${KIT:?set KIT to a Direct kit folder}"
OUT=$(realpath -m "${1:?usage: run_engine_probe.sh OUT NAME [K=V ...]}"); NAME=${2:?name}; shift 2
case $OUT in "$(cd "$HERE/../../.." && pwd)"/*) echo "OUT must be outside the repository" >&2; exit 2;; esac
DOTNET=${DOTNET:-dotnet}
SECS=${PROBE_SECONDS:-120}
mkdir -p "$OUT/game" "$OUT/home/.local/share" "$OUT/home/.config" "$OUT/home/.cache" "$OUT/probe"
if [ -z "${PROBE_DLL:-}" ]; then
  command rm -rf "$OUT/probe-src"; mkdir -p "$OUT/probe-src"
  command cp -r "$HERE/probe" "$HERE/harness" "$HERE/preinit" "$OUT/probe-src/"
  ( cd "$OUT/probe-src/probe" && "$DOTNET" build MonoInitProbe.csproj -c Release -o "$OUT/probe" -v q >"$OUT/probe-build.log" 2>&1 ) || { tail -20 "$OUT/probe-build.log"; exit 1; }
  PROBE_DLL=$OUT/probe/MonoInitProbe.dll
fi
ln -sfn "$GAME/SlayTheSpire2.pck" "$OUT/game/SlayTheSpire2.pck"
for d in "$GAME"/data_*_x86_64; do ln -sfn "$d" "$OUT/game/$(basename "$d")"; done
D=$OUT/dotnet-$NAME
python3 "$HERE/../engine/compose.py" --game-dir "$OUT/game" --kit "$KIT" --out "$D" --machine x64 > "$OUT/compose-$NAME.log"
grep -q '^STARTUP_HOOKS=Lanner.Direct.PreInit$' "$D/direct.properties" || { echo "the kit has no pre-init assembly (STARTUP_HOOKS not set)" >&2; exit 1; }
# the probe is a second startup hook, by full path: test only, it is not in the kit
python3 - "$D/direct.properties" "$PROBE_DLL" <<'PY'
import sys
p, probe = sys.argv[1:3]
lines = [l if not l.startswith("STARTUP_HOOKS=") else l.rstrip("\n") + ":" + probe + "\n" for l in open(p)]
open(p, "w").writelines(lines)
PY
M=MegaCrit.Sts2.Core
STEPS=${PROBE_STEPS:-"call:sts2|$M.Helpers.OneTimeInitialization|ExecuteVeryEarly;call:sts2|$M.Helpers.OneTimeInitialization|ExecuteEssential;fingerprint:sts2|$M.Models.ModelDb|$OUT/fingerprint-$NAME.txt;call:sts2|$M.Helpers.OneTimeInitialization|ExecuteDeferred"}
LOG=$OUT/boot-$NAME.log
command rm -f "$LOG" "$OUT/fingerprint-$NAME.txt"
bwrap --unshare-net --dev-bind / / --tmpfs "$HOME/.steam" --tmpfs "$HOME/.local/share/SlayTheSpire2" \
  env -i PATH=/usr/bin:/bin HOME="$OUT/home" XDG_DATA_HOME="$OUT/home/.local/share" XDG_CONFIG_HOME="$OUT/home/.config" \
  XDG_CACHE_HOME="$OUT/home/.cache" LANG=en_US.UTF-8 DROIDDECK_DIRECT_DOTNET_DIR="$D" DROIDDECK_NATIVE_LOG_TIME=1 \
  MONOINIT_PROBE_STEPS="$STEPS" MONOINIT_PROBE_DELAY_MS="${PROBE_DELAY_MS:-5000}" "$@" \
  timeout -s KILL "$SECS" "$ENGINE" --main-pack "$OUT/game/SlayTheSpire2.pck" --audio-driver Dummy --headless > "$LOG" 2>&1 &
pid=$!
for _ in $(seq $((SECS * 2))); do
  grep -q 'monoinit-probe: done' "$LOG" 2>/dev/null && break
  kill -0 $pid 2>/dev/null || break
  python3 -c 'import time; time.sleep(0.5)'
done
python3 -c 'import time; time.sleep(1)'
kill -KILL $pid 2>/dev/null || true
wait $pid 2>/dev/null || true
grep -E 'direct: \.NET runtime|direct-preinit:|monoinit-probe:' "$LOG" | cut -c1-600 || true
grep -q 'monoinit-probe: done, 0 step(s) threw' "$LOG"
