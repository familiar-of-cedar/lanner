#!/bin/sh
# Runs the test suite of one build (default: the host build) against the TEST DOUBLE of Valve's library.
#   tests/run.sh OUT_DIR [host|linux-arm64] [extra steam-roundtrip arguments]
set -eu
out=$(cd "$1" && pwd)
target=${2:-host}
shift
[ $# -eq 0 ] || shift
# a unix socket path is at most 107 bytes: keep the directory short
dir=$(mktemp -d "${LANNER_TEST_TMP:-${XDG_RUNTIME_DIR:-/tmp}}/lst.XXXXXX")
trap 'rm -rf "$dir"' EXIT
"$out/$target/steam-roundtrip" --shim "$out/$target/libsteam_api.so" --mock "$out/$target/libsteam_api_mock.so" \
    --proxy "$out/$target/lanner-steam-proxy" --probe "$out/$target/steam-init-probe" --run "$out/$target/lanner-steam-run" --dir "$dir" --report "$out/$target/test-report.json" "$@" || {
    code=$?
    echo "--- proxy log (last 40 lines)"
    tail -40 "$dir/proxy.log" 2>/dev/null || true
    exit $code
}
