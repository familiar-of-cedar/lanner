#!/usr/bin/env bash
# Lanner Direct, off-phone boot proof: run the game's own pack on the desktop build of the Direct engine (same
# source and patches as the Android library), with the game's C# loaded through the Direct folder, and take a
# screenshot of what it draws.
#
#   GAME="<Steam library>/steamapps/common/Slay the Spire 2" tools/direct/engine/proof/run_local.sh [shim]
#
# What it will not do: it never loads Valve's libsteam_api.so and never reaches a Steam client. The game runs in
# a network-less sandbox (bwrap --unshare-net) with HOME and user:// in a scratch folder and the real ~/.steam
# and save folder hidden, so the owner's Steam session, saves and settings are untouched and nothing is reported
# anywhere. Without Steamworks the game stops at its own "Steam Error!" dialog; that dialog, drawn by the game's
# scenes, fonts and textures from C#, is the proof. `shim` adds proof/steam_absent_shim.c (reports "Steam is not
# running", never success) to show the Direct folder is where the Steamworks library is found.
#
# Needs: build.sh linux-x86_64, build_kit.sh linux-x64 (DIRECT_KIT_CORECLR=1), bwrap, sway, grim, lavapipe.
# Game files are only read in place (symlinks); outputs stay under $DIRECT_WORK/proof (outside the repository).
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
W=${DIRECT_WORK:-$HOME/.cache/lanner-direct}
GAME=${GAME:?set GAME to the installed game folder}
P=$W/proof
KIT=${DIRECT_KIT:-$W/out/kit-linux-x64-coreclr}
ENGINE=$W/out/linux-x86_64/godot
SECS=${PROOF_SECONDS:-45}
mkdir -p "$P/game" "$P/home/.local/share" "$P/home/.config" "$P/home/.cache" "$P/xdg"
chmod 700 "$P/xdg"
ln -sfn "$GAME/SlayTheSpire2.pck" "$P/game/SlayTheSpire2.pck"
for d in "$GAME"/data_*_x86_64; do ln -sfn "$d" "$P/game/$(basename "$d")"; done
name=${PROOF_NAME:-plain}; native=()
if [ "${1:-}" = shim ]; then
  name=${PROOF_NAME:-shim}
  cc -shared -fPIC -O1 -fvisibility=hidden -o "$P/libsteam_absent_test_shim.so" "$HERE/steam_absent_shim.c"
  native=(--native "$P/libsteam_absent_test_shim.so:libsteam_api.so" --native "$P/libsteam_absent_test_shim.so:libsteam_api64.so")
fi
python3 "$HERE/../compose.py" --game-dir "$P/game" --kit "$KIT" --out "$P/dotnet-$name" --machine x64 "${native[@]}"

# A headless Wayland compositor with Xwayland, so nothing opens on the person's screen.
if ! ls "$P/xdg" | grep -q '^wayland-[0-9]*$'; then
  printf 'output HEADLESS-1 resolution 1920x1080\nxwayland enable\n' > "$P/sway.conf"
  ( cd "$P" && env -u DISPLAY -u WAYLAND_DISPLAY XDG_RUNTIME_DIR="$P/xdg" WLR_BACKENDS=headless WLR_LIBINPUT_NO_DEVICES=1 \
      WLR_RENDERER=pixman setsid sway --unsupported-gpu -c "$P/sway.conf" > "$P/sway.log" 2>&1 & )
  for _ in $(seq 40); do ls "$P/xdg" | grep -q '^wayland-[0-9]*$' && break; python3 -c 'import time; time.sleep(0.25)'; done
fi
WL=$(ls "$P/xdg" | grep '^wayland-[0-9]*$' | head -1)
DISPLAY_NUM=${PROOF_DISPLAY:-:1}
LVP=$(ls /usr/share/vulkan/icd.d/lvp_icd*.json | head -1)
LOG=$P/boot-$name.log
bwrap --unshare-net --dev-bind / / --tmpfs "$HOME/.steam" --tmpfs "$HOME/.local/share/SlayTheSpire2" \
  env -i PATH=/usr/bin:/bin HOME="$P/home" XDG_DATA_HOME="$P/home/.local/share" XDG_CONFIG_HOME="$P/home/.config" \
  XDG_CACHE_HOME="$P/home/.cache" LANG=en_US.UTF-8 DISPLAY="$DISPLAY_NUM" VK_ICD_FILENAMES="$LVP" VK_DRIVER_FILES="$LVP" \
  DROIDDECK_DIRECT_DOTNET_DIR="$P/dotnet-$name" DROIDDECK_NATIVE_LOG_TIME=1 DROIDDECK_NATIVE_RENDERING_METHOD=mobile \
  timeout -s KILL "$SECS" "$ENGINE" --main-pack "$P/game/SlayTheSpire2.pck" --audio-driver Dummy --rendering-driver vulkan \
  --print-fps --resolution 1920x1080 > "$LOG" 2>&1 &
for _ in $(seq $((SECS * 2))); do
  [ "$(grep -c 'Project FPS' "$LOG" 2>/dev/null || true)" -ge 12 ] && break
  python3 -c 'import time; time.sleep(0.5)'
done
XDG_RUNTIME_DIR="$P/xdg" WAYLAND_DISPLAY="$WL" grim "$P/shot-$name.png"
wait || true
fail=0
check() { grep -q -- "$1" "$LOG" || { echo "run_local: missing in the log: $1"; fail=1; }; }
check "direct: .NET runtime"
check "direct: .NET assemblies from"
check "direct: starting the runtime with"
check "Vulkan .* Forward Mobile"
check "native_compat: fmod bank loaded"
check "Failed to initialize Steam! Attempting to show error popup"
check "Project FPS"
[ "${1:-}" = shim ] && check "steam-absent test shim, never ships\] SteamAPI_IsSteamRunning"
echo "run_local: $name: $(grep -c 'Project FPS' "$LOG") FPS lines, screenshot $P/shot-$name.png, log $LOG"
[ $fail = 0 ] && echo "run_local: ok (the game reached its own Steam error dialog on the Direct engine)"
exit $fail
