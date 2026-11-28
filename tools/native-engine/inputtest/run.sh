#!/usr/bin/env bash
# Which frame answers a pad press, per input path and per setting of input_same_frame.py's switch.
#
#   tools/native-engine/inputtest/run.sh BINARY [OUT_DIR]
#
# BINARY is a Godot 4.5.1 template with tools/native-engine/patches/input_same_frame.py applied. Every arm runs at
# once against one virtual pad (/dev/uinput must be writable), headless by default: the main loop, the event
# buffer and the joypad poll are the display server's only part in this, and the headless one flushes in the same
# place as X11. INPUTTEST_DISPLAY=x11 runs them in windows on $DISPLAY instead, which also gives the time to the
# end of the answering frame's draw; with no spare X server, run this script from the config of a headless sway
# (WLR_BACKENDS=headless WLR_RENDERER=pixman, "xwayland enable", "exec .../run.sh ...") with
# VK_ICD_FILENAMES pointing at lavapipe. INPUTTEST_FPS (60) is the cap; INPUTTEST_THREAD=separate adds
# --render-thread separate.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
BIN=$(realpath "$1")
OUT=${2:-/tmp/inputtest-out}
mkdir -p "$OUT"
rm -f "$OUT"/*.txt "$OUT"/*.log
DISPLAY_ARGS=(--headless)
[ "${INPUTTEST_DISPLAY:-headless}" = x11 ] && DISPLAY_ARGS=(--display-driver x11 --rendering-driver vulkan)
[ -n "${INPUTTEST_THREAD:-}" ] && DISPLAY_ARGS+=(--render-thread "$INPUTTEST_THREAD")
SECONDS_TOTAL=${INPUTTEST_SECONDS:-22}
port=47310
ports=()
names=()
for mode in direct poll api; do
  for flush in off joypad process all; do
    name=$mode-$flush
    port=$((port + 1))
    ports+=(--port "$port")
    names+=("$name")
    INPUTTEST_MODE=$mode INPUTTEST_OUT="$OUT/$name.txt" INPUTTEST_PORT=$port INPUTTEST_SECONDS=$SECONDS_TOTAL \
      INPUTTEST_FPS=${INPUTTEST_FPS:-60} DROIDDECK_NATIVE_INPUT_FLUSH=$flush \
      timeout 120 "$BIN" --path "$HERE" "${DISPLAY_ARGS[@]}" > "$OUT/$name.log" 2>&1 &
  done
done
python3 "$HERE/pad.py" --out "$OUT/presses.txt" "${ports[@]}" --count ${INPUTTEST_COUNT:-40}
wait
args=()
for name in "${names[@]}"; do args+=("$name=$OUT/presses.txt,$OUT/$name.txt"); done
python3 "$HERE/analyze.py" "${args[@]}"
