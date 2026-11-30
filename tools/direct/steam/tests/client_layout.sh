#!/bin/sh
# Item 1 of docs/direct/steam-4.md against VALVE'S REAL LIBRARY (no Steam client): which vtable slot does each flat
# SteamAPI_ISteamClient_GetISteam* function call through, which SteamClient versions does SteamAPI_Init create, and do both
# agree with the SDK headers of that library and with the version the proxy creates for the game?
#   tests/client_layout.sh OUT_DIR LIBRARY_SDK_DIR VALVE_LIBSTEAM_API.so
set -eu
out=$(cd "$1" && pwd) libsdk=$2 valve=$3
bin=$out/host
here=$(cd "$(dirname "$0")" && pwd)
dir=$(mktemp -d "${LANNER_TEST_TMP:-${XDG_RUNTIME_DIR:-/tmp}}/lcl.XXXXXX")
trap 'rm -rf "$dir"' EXIT
mkdir "$dir/home"
export HOME="$dir/home" SteamAppId=480 SteamGameId=480 FAKE_CLIENT_LOG="$dir/created.txt"
unset STEAM_RUNTIME STEAM_COMPAT_CLIENT_INSTALL_PATH SteamPath 2>/dev/null || true

"$bin/steam-client-layout" "$valve" > "$dir/slots.txt"

# the first init attempt says where the library looks for steamclient.so; put the fake there and init again
set +e
"$bin/steam-init-probe" "$valve" > "$dir/probe1.txt" 2>&1
set -e
path=$(sed -n "s/.*Failed to load module '\\([^']*\\)'.*/\\1/p" "$dir/probe1.txt" | head -1)
if [ -z "$path" ]; then
    echo "FAIL client layout: the library did not name the steamclient.so it looks for; its output:"
    cat "$dir/probe1.txt"
    exit 1
fi
mkdir -p "$(dirname "$path")"
command cp -f "$bin/fake-steamclient.so" "$path"
set +e
"$bin/steam-init-probe" "$valve" > "$dir/probe2.txt" 2>&1
set -e
[ -s "$dir/created.txt" ] || { echo "FAIL client layout: the library never called CreateInterface on the fake client; its output:"; cat "$dir/probe2.txt"; exit 1; }
python3 "$here/client_layout_check.py" "$dir/slots.txt" "$dir/created.txt" "$libsdk" "$here/../src/proxy_main.cpp" "$(basename "$valve")"
