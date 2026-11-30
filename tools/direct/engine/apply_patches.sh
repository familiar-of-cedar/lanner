#!/usr/bin/env bash
# Apply the engine patches to a clean Godot 4.5.1 tree, in the order native-engine-build.yml uses, then the
# Direct-only ones. docs/direct/engine-1.md lists each patch and why it is kept or dropped on Android.
#
#   apply_patches.sh GODOT_SRC TARGET        TARGET: android-arm64 | android-x86_64 | linux-x86_64 | aar
set -euo pipefail
REPO=$(cd "$(dirname "$0")/../../.." && pwd)
G=${1:?godot source}; TARGET=${2:?target}
P=$REPO/tools/native-engine/patches
D=$REPO/tools/direct/engine/patches
run() { python3 "$@" > /dev/null; }

# Shared with the container engine (arch-neutral C++).
run "$P/csharp_compat_classes.py" "$G" "$REPO/tools/native-engine/modules/native_compat/register_types.cpp"
run "$P/rd_skip_redundant_set_binds.py" "$G"
run "$P/rd_pipeline_cache_save.py" "$G"
run "$P/main_rendering_method_env.py" "$G"
run "$P/logger_time_prefix.py" "$G"
run "$P/canvas_poly_batch.py" "$G"       # before the census, which labels its batch starts
run "$P/canvas_texture_slots.py" "$G"    # before the census too
run "$P/canvas_quad_merge.py" "$G"
run "$P/canvas_group_hoist.py" "$G"
run "$P/canvas_batch_census.py" "$G"
run "$P/canvas_reorder.py" "$G"
run "$P/canvas_trace.py" "$G"
# Squad D4's input patch (docs/direct/interfaces.md, I1); Direct turns on its "process" part with
# DROIDDECK_NATIVE_INPUT_FLUSH (DirectEngine.environment). Not optional any more (lab 7 ran an engine without it because
# this line was conditional): a missing file fails the build.
run "$P/input_same_frame.py" "$G"
# X11 only (STEAM_GAME window property for gamescope): there is no X server and no gamescope in Direct. Kept for
# the desktop proof build so that build is the container engine plus the Direct patches.
case "$TARGET" in linux-*) run "$P/x11_steam_game.py" "$G" ;; esac

# Direct-only.
for p in "$D"/*.py; do
  [ -e "$p" ] || continue
  run "$p" "$G"
done
