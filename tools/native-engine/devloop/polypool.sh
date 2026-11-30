#!/usr/bin/env bash
# Per-frame polygon buffers, stock against pooled (DROIDDECK_NATIVE_CANVAS_POLY_POOL=1), on lavapipe with the
# phone's Vulkan call counter: buffers created and destroyed per steady frame, and whether the picture is the same.
#
#   tools/native-engine/devloop/polypool.sh BINARY
#
# Project: tools/native-engine/polytest (Spine stand-in skeletons, polygons that change every frame, static panels).
# Arms: stock-a and stock-b (the renderer must be deterministic here), pool, poly (canvas polygon batching) and
# poolpoly (both). pool must equal stock-a to the byte and poolpoly must equal poly. Logs, frames and the counts go
# to $DEVLOOP_OUT (default /tmp/polypool-out). Exits 1 on any failure.
set -euo pipefail
REPO=$(cd "$(dirname "$0")/../../.." && pwd)
BIN=$(realpath "$1")
PROJ=$REPO/tools/native-engine/polytest
OUT=${DEVLOOP_OUT:-/tmp/polypool-out}
mkdir -p "$OUT"
rm -f "$OUT"/*.raw "$OUT"/*.log
LVP=$(ls /usr/share/vulkan/icd.d/lvp_icd*.json | head -1)
L=$OUT/layer
VKH=${DEVLOOP_VULKAN_INCLUDE:-${DEVLOOP_WORK:-$HOME/.cache/droiddeck-devloop}/godot/thirdparty/vulkan/include}
if [ ! -f "$L/libVkLayer_droiddeck_vkcount.so" ] || [ "$REPO/tools/linuxfs/vkcount-layer/vkcount_layer.c" -nt "$L/libVkLayer_droiddeck_vkcount.so" ]; then
  mkdir -p "$L"
  cc -shared -fPIC -O2 -fvisibility=hidden -pthread -I "$VKH" -o "$L/libVkLayer_droiddeck_vkcount.so" \
    "$REPO/tools/linuxfs/vkcount-layer/vkcount_layer.c"
  cp "$REPO/tools/linuxfs/vkcount-layer/VkLayer_droiddeck_vkcount.json" "$L/"
fi
run() { # name, then env assignments
  local n=$1; shift
  env "$@" VK_ICD_FILENAMES="$LVP" VK_ADD_LAYER_PATH="$L" VK_INSTANCE_LAYERS=VK_LAYER_DROIDDECK_vkcount \
    DROIDDECK_VKCOUNT_SECONDS=1 BATCHTEST_SECONDS=${DEVLOOP_SECONDS:-3} \
    BATCHTEST_OUT="$OUT" BATCHTEST_NAME="$n" DROIDDECK_NATIVE_RENDER_CENSUS=0.5 \
    timeout 180 xvfb-run -a -s "-screen 0 ${DEVLOOP_SCREEN:-640x480}x24" "$BIN" --path "$PROJ" --rendering-method mobile \
    --rendering-driver vulkan --verbose > "$OUT/$n.log" 2>&1 || { echo "$n exit $?"; tail -20 "$OUT/$n.log"; return 1; }
}
run stock-a & run stock-b & run pool DROIDDECK_NATIVE_CANVAS_POLY_POOL=1 &
run poly DROIDDECK_NATIVE_CANVAS_POLY_BATCH=256 & run poolpoly DROIDDECK_NATIVE_CANVAS_POLY_BATCH=256 DROIDDECK_NATIVE_CANVAS_POLY_POOL=1 &
fail=0; for j in 1 2 3 4 5; do wait -n || fail=1; done
[ $fail = 0 ] || exit 1
exec python3 "$REPO/tools/native-engine/devloop/polypool_report.py" "$OUT"
