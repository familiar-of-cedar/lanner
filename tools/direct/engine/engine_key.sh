#!/usr/bin/env bash
# Lanner Direct: the identity of an engine build (library, aar, kit) as a hash of everything that goes into it.
# Two trees with the same key produce the same engine artifact, so CI and tools/direct/dev.sh reuse a build by key
# instead of by run id.
#
#   tools/direct/engine/engine_key.sh [android|desktop]     prints 16 hex digits
#   tools/direct/engine/engine_key.sh --files [android|desktop]
#
# Not in the key: the .NET SDK's newest 9.0.x runtime pack (build_kit.sh takes whatever the SDK resolves; kit.json
# records the version) and the runner image. Bump SALT to force a rebuild for a reason the files do not show.
set -euo pipefail
REPO=$(cd "$(dirname "$0")/../../.." && pwd)
SALT=1
list=0; [ "${1:-}" = --files ] && { list=1; shift; }
kind=${1:-android}
cd "$REPO"
paths=(tools/direct/engine/build.sh tools/direct/engine/apply_patches.sh tools/direct/engine/engine_key.sh
       tools/direct/engine/patches tools/direct/engine/src tools/direct/engine/pacing
       tools/native-engine/modules tools/native-engine/patches)
case "$kind" in
  android) paths+=(tools/direct/engine/build_kit.sh tools/direct/engine/check_so.sh tools/direct/engine/kit tools/direct/mono-init/preinit) ;;
  desktop) ;;
  *) echo "engine_key.sh: android or desktop" >&2; exit 2 ;;
esac
files=$(find "${paths[@]}" -type f ! -name '*.pyc' ! -path '*/__pycache__/*' ! -path '*/bin/*' ! -path '*/obj/*' ! -path '*/tests/*' | LC_ALL=C sort)
if [ "$list" = 1 ]; then printf '%s\n' "$files"; exit 0; fi
{ echo "salt $SALT kind $kind"
  printf '%s\n' "$files" | while IFS= read -r f; do printf '%s %s\n' "$(sha256sum < "$f" | cut -d' ' -f1)" "$f"; done
} | sha256sum | cut -c1-16
