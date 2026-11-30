#!/bin/sh
# Item 1 of docs/direct/steam-3.md: how does the game's Steamworks.NET obtain each Steam interface, and does the steam
# bridge (the library the proxy loads) map every one that needs it? Reads the metadata and IL of the 2024.8.0 Linux
# build (nothing is run) with `asmdump ifaces`. Needs dotnet.
#   GAME_SDK_DIR=... tests/ifaces.sh OUT_DIR LIBRARY_SDK_DIR [SWNET_DIR]
#   env GAME_DLL_DIR: the owner's game folder: also checks that the game's own code fetches no interface itself
set -eu
out=$(cd "$1" && pwd) libsdk=$2
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../../../.." && pwd)
dotnet=${DOTNET:-dotnet}
sw=${3:-$out/swnet}
[ -f "$sw/linux-x64/Steamworks.NET.dll" ] || sh "$here/../fetch-steamworks-net.sh" "$sw"
[ -f "$out/managed/asmdump/asmdump.dll" ] ||
    (cd "$here/managed/asmdump" && $dotnet build -c Release -o "$out/managed/asmdump" -v q --nologo 2>&1 | grep -E "error" || true)
$dotnet "$out/managed/asmdump/asmdump.dll" ifaces "$sw/linux-x64/Steamworks.NET.dll" > "$out/ifaces-routes.txt"
echo "$(grep -c '^ROUTE' "$out/ifaces-routes.txt") interface-handing calls found in Steamworks.NET 2024.8.0 (Linux build)"
gamesdk=${GAME_SDK_DIR:?GAME_SDK_DIR: the SDK 1.60 directory (fetch-sdk.sh ... game)}
python3 "$here/ifaces_check.py" "$out/ifaces-routes.txt" "$libsdk" "$gamesdk" "$repo/tools/native-engine/steam-bridge/steam_bridge.c" "$here/../src/proxy_main.cpp" --selftest | tee "$out/ifaces-output.txt"
if [ -n "${GAME_DLL_DIR:-}" ]; then
    own=$($dotnet "$out/managed/asmdump/asmdump.dll" ifaces "$GAME_DLL_DIR/sts2.dll" | grep '^EXTREF' | grep -v FindOrCreateLeaderboard || true)
    if [ -n "$own" ]; then echo "FAIL the game's own code names interface accessors: $own"; exit 1; fi
    echo "ok   the game's own assembly (sts2.dll) fetches no interface itself: every fetch is Steamworks.NET's CSteamAPIContext.Init"
fi
