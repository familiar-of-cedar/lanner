#!/usr/bin/env bash
# Direct texture path on the desktop engine, with synthetic textures only (no game assets):
#   plain     the device samples BC (lavapipe does): nothing is converted
#   no-bc     DROIDDECK_DIRECT_FORCE_NO_BC=1: the phone's path, every texture expanded to RGBA8 on a loader thread
#   half      the same with DROIDDECK_DIRECT_TEX_HALF_ABOVE: the big ones at half size
#   quiet     no-bc with the warning off, textures queued for the render thread and the main-thread load pump on
#   overlay   no-bc plus the ASTC overlay pack: nothing is converted, memory as BC
#   stall     the main thread blocks: the watchdog's dump, named by symbolize_stall.py from godot.syms
# Each arm runs the load / free / reload cycles of make_project.py's main.gd under the stall watchdog and must end
# with "textest: done" and no stall dump.
#
#   run_textest.sh ENGINE CONVERTER WORK_DIR [CYCLES]
# Needs xvfb-run and a software Vulkan driver (lavapipe).
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ENGINE=${1:?engine binary}; TOOL=${2:?droiddeck-ctex-astc}; W=${3:?work dir}; CYCLES=${4:-3}
rm -rf "$W/t" && mkdir -p "$W/t"
python3 "$HERE/make_project.py" "$W/t" --textures 48 --pack > /dev/null
python3 "$HERE/../direct_texpack.py" build --pack "$W/t/main.pck" --out-dir "$W/t/overlay" --tool "$TOOL" --threads 4
OVERLAY=$(ls "$W/t/overlay"/astc-*.pck)
python3 "$HERE/../direct_texpack.py" check --pack "$W/t/main.pck" --overlay "$OVERLAY"
# A second overlay with one changed text file shows the mount order by itself.
python3 - "$W/t" "$HERE/.." <<'PY'
import sys
sys.path.insert(0, sys.argv[2])
import direct_texpack as tp
tp.write_pack(sys.argv[1] + "/marker.pck", [("res://marker.txt", b"overlay pack\n")])
PY
LVP=$(ls /usr/share/vulkan/icd.d/lvp_icd*.json | head -1)
fail=0
run() { # name, then env assignments
  local name=$1; shift
  env "$@" HOME="$W/t/home-$name" XDG_DATA_HOME="$W/t/home-$name/data" VK_ICD_FILENAMES="$LVP" VK_DRIVER_FILES="$LVP" \
    DROIDDECK_NATIVE_RENDERING_METHOD=mobile DROIDDECK_DIRECT_TIMELINE=1 DROIDDECK_DIRECT_STALL_DUMP=20 \
    DROIDDECK_DIRECT_STALL_FILE="$W/t/stall-$name.txt" \
    timeout -s KILL 300 xvfb-run -a "$ENGINE" --main-pack "$W/t/main.pck" --audio-driver Dummy --rendering-driver vulkan \
    -- --cycles="$CYCLES" > "$W/t/$name.log" 2>&1 || true
}
want() { grep -q -- "$2" "$W/t/$1.log" || { echo "textest: $1: missing: $2"; fail=1; }; }
wantnot() { ! grep -q -- "$2" "$W/t/$1.log" || { echo "textest: $1: unexpected: $2"; fail=1; }; }
mem() { grep "cycle $CYCLES complete" "$W/t/$1.log" | sed 's/.*video memory \([0-9.]*\) MB/\1/'; }

run plain
run no-bc DROIDDECK_DIRECT_FORCE_NO_BC=1
run quiet DROIDDECK_DIRECT_FORCE_NO_BC=1 DROIDDECK_DIRECT_TEX_WARN=0 DROIDDECK_DIRECT_TEX_QUEUE=1 DROIDDECK_DIRECT_LOAD_PUMP=1
run half DROIDDECK_DIRECT_FORCE_NO_BC=1 DROIDDECK_DIRECT_TEX_HALF_ABOVE=1024
run overlay DROIDDECK_DIRECT_FORCE_NO_BC=1 DROIDDECK_DIRECT_OVERLAY_PACKS="$OVERLAY:$W/t/marker.pck:$W/t/missing.pck" \
  DROIDDECK_DIRECT_RENDER_CACHE_DIR="$W/t/render-cache"

# A main thread that stops for 5 s with the watchdog at 2 s: one dump (the second would come at 6 s), placed and named.
env HOME="$W/t/home-stall" XDG_DATA_HOME="$W/t/home-stall/data" VK_ICD_FILENAMES="$LVP" VK_DRIVER_FILES="$LVP" DROIDDECK_NATIVE_RENDERING_METHOD=mobile \
  DROIDDECK_DIRECT_STALL_DUMP=2 DROIDDECK_DIRECT_STALL_FILE="$W/t/stall-block.txt" \
  timeout -s KILL 120 xvfb-run -a "$ENGINE" --main-pack "$W/t/main.pck" --audio-driver Dummy --rendering-driver vulkan \
  -- --cycles=2 --block=5000 > "$W/t/stall.log" 2>&1 || true
want stall "textest: done"
python3 "$HERE/../../engine/symbolize_stall.py" "$W/t/stall-block.txt" "$(dirname "$ENGINE")/godot.syms" "$(basename "$ENGINE")" > "$W/t/stall-named.txt" || fail=1
for line in "no frame for 2\.[0-9] s (dump 1 of 2)" "frames resumed after" "OS_Unix::delay_usec" "Main::iteration" "== threads, innermost named frames first =="; do
  grep -q -- "$line" "$W/t/stall-named.txt" || { echo "textest: stall: missing in the named dump: $line"; fail=1; }
done
! grep -q "dump 2 of 2" "$W/t/stall-block.txt" || { echo "textest: stall: a second dump for a 5 s block"; fail=1; }

for arm in plain no-bc quiet half overlay; do
  want $arm "textest: done"
  want $arm "direct: timeline: .* first frame done"
  want $arm "direct: stall watchdog: dump after 20.0 s"
  [ ! -s "$W/t/stall-$arm.txt" ] || { echo "textest: $arm: a stall was dumped"; fail=1; }
done
wantnot plain "converting to RGBA8"
want plain "tex convert 0 (0 ms)"
want plain "textest: marker main pack"
want no-bc "Image format BPTC_RGBA not supported by hardware, converting to RGBA8"
want no-bc "Image format DXT5 RGBA8 not supported by hardware, converting to RGBA8"
wantnot quiet "converting to RGBA8"
want quiet "tex convert [1-9][0-9]* ("
want half "first is 1024x512, gpu format .*, image 512x256"
want no-bc "first is 1024x512, gpu format .*, image 1024x512"
want overlay "direct: overlay pack .*astc-.*pck mounted over the main pack"
want overlay "direct: overlay pack .*missing.pck could not be opened; skipped"
want overlay "textest: marker overlay pack"
want overlay "direct: shader cache in $W/t/render-cache"
wantnot overlay "Image format \(BPTC_RGBA\|DXT5 RGBA8\) not supported"
# A desktop software driver may not sample ASTC either; then the engine says so, which still shows whose file it read.
astc_sampled=1
if grep -q "Image format ASTC_4x4 not supported by hardware" "$W/t/overlay.log"; then astc_sampled=0; else want overlay "tex convert 0 (0 ms)"; fi
ls "$W/t/render-cache/shader_cache" > /dev/null 2>&1 || { echo "textest: overlay: no shader cache in the render cache folder"; fail=1; }
[ ! -e "$W/t/home-overlay/data/godot/app_userdata/DirectTexTest/shader_cache" ] || { echo "textest: overlay: a shader cache was still written to user://"; fail=1; }
# The same picture, whichever way the texture got to the GPU.
for arm in no-bc half overlay; do
  a=$(grep "centre pixel" "$W/t/plain.log"); b=$(grep "centre pixel" "$W/t/$arm.log")
  python3 - "$a" "$b" "$arm" <<'PY' || fail=1
import sys
a, b = ([int(x) for x in s.split("pixel ")[1].split()] for s in sys.argv[1:3])
if max(abs(x - y) for x, y in zip(a, b)) > 12:
    print("textest: %s: centre pixel %s, plain has %s" % (sys.argv[3], b, a)); sys.exit(1)
PY
done
p=$(mem plain); n=$(mem no-bc); h=$(mem half); o=$(mem overlay)
echo "textest: texture memory after $CYCLES cycles: plain (BC) $p MB, no-bc (RGBA8) $n MB, half $h MB, overlay (ASTC$([ $astc_sampled = 1 ] || echo ", which this driver cannot sample: RGBA8")) $o MB"
python3 - "$p" "$n" "$h" "$o" "$astc_sampled" <<'PY' || fail=1
import sys
p, n, h, o = map(float, sys.argv[1:5])
ok = n > 2.5 * p and h < 0.75 * n and (o < 1.1 * p if sys.argv[5] == "1" else True)
if not ok:
    print("textest: memory is not what the formats predict"); sys.exit(1)
PY
[ $fail = 0 ] && echo "textest: all passed"
exit $fail
