#!/bin/sh
# Valve's REAL libsteam_api.so behind the proxy, with no Steam client reachable: the proxy must load it and resolve
# the generated functions, and SteamAPI_InitFlat through the shim must fail exactly as it does when the game loads
# Valve's library itself (same ESteamAPIInitResult, same message). Nothing talks to a Steam client: HOME is an
# empty directory, so the library finds no Steam installation, and the app id is Valve's public test app 480.
#   tests/real_library.sh OUT_DIR TARGET VALVE_LIBSTEAM_API.so
set -eu
out=$(cd "$1" && pwd) target=$2 valve=$3
bin=$out/$target
dir=$(mktemp -d "${LANNER_TEST_TMP:-${XDG_RUNTIME_DIR:-/tmp}}/lsr.XXXXXX")
trap 'kill "$proxy" 2>/dev/null || true; rm -rf "$dir"' EXIT
mkdir "$dir/home"
export HOME="$dir/home" SteamAppId=480 SteamGameId=480
unset STEAM_RUNTIME STEAM_COMPAT_CLIENT_INSTALL_PATH SteamPath 2>/dev/null || true

set +e
direct=$("$bin/steam-init-probe" "$valve" 2>"$dir/direct.err")
direct_rc=$?
set -e
echo "Valve's library loaded directly:  $direct (exit $direct_rc)"

"$bin/lanner-steam-proxy" --socket "$dir/s" --lib "$valve" --wait-ms 20000 2>"$dir/proxy.log" &
proxy=$!
i=0
while [ ! -S "$dir/s" ] && [ $i -lt 200 ]; do
    i=$((i + 1))
    kill -0 "$proxy" 2>/dev/null || break
    perl -e 'select undef, undef, undef, 0.05'
done
set +e
viaproxy=$(LANNER_STEAM_SOCKET="$dir/s" "$bin/steam-init-probe" "$bin/libsteam_api.so" 2>"$dir/shim.err")
via_rc=$?
wait "$proxy"
proxy_rc=$?
set -e
echo "through the shim and the proxy:   $viaproxy (exit $via_rc)"
echo "--- proxy log"
cat "$dir/proxy.log"
echo "--- shim log"
cat "$dir/shim.err"
grep -q "functions resolved" "$dir/proxy.log" || { echo "FAIL: the proxy did not load the library"; exit 1; }
[ "$direct_rc" -ne 0 ] || { echo "FAIL: init succeeded with no Steam client: this test must run without Steam"; exit 1; }
[ "$direct" = "$viaproxy" ] && [ "$direct_rc" = "$via_rc" ] ||
    { echo "FAIL: the shim's init result differs from Valve's library's"; exit 1; }
echo "ok   real library: the proxy loads it; with no Steam client, init through the shim fails as Valve's does (proxy exit $proxy_rc)"

# lanner-steam-run's bridge check against the real files: Valve's library alone is refused (65), the library with the
# steam bridge in front is accepted and the proxy it starts loads it and waits for a game that never comes (3).
if [ -x "$bin/lanner-steam-run" ]; then
    if grep -q 'steam-bridge: ' "$valve"; then want=3; what="has the steam bridge in front: accepted"; else want=65; what="is Valve's library alone: refused"; fi
    set +e
    "$bin/lanner-steam-run" --app 480 --socket "$dir/r.sock" --lib "$valve" --proxy "$bin/lanner-steam-proxy" --wait-ms 600 \
        --log "$dir/run.log" --pidfile "$dir/run.pid" >"$dir/run.out" 2>&1
    run_rc=$?
    set -e
    cat "$dir/run.out"
    [ "$run_rc" = "$want" ] || { echo "FAIL launcher: $valve $what; expected exit $want, got $run_rc"; cat "$dir/run.log" 2>/dev/null; exit 1; }
    echo "ok   launcher: $(basename "$valve") $what (exit $run_rc)"
fi
