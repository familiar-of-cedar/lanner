#!/bin/sh
# The packing test: Windows-built Steamworks.NET (8-byte callback structs, binds steam_api64) against Valve's
# Linux layout (4 bytes), which is what the shim and Valve's Linux library deliver. Runs the managed side under
# dotnet on this machine, against the shim built by build.sh and a proxy over the TEST DOUBLE of Valve's library.
#
#   tests/packing.sh OUT_DIR [SWNET_DIR]
#     OUT_DIR   as built by `build.sh SDK OUT host` (needs host/libsteam_api.so, lanner-steam-proxy,
#               libsteam_api_mock.so and host/steam-layout)
#     SWNET_DIR from fetch-steamworks-net.sh (default: fetched into OUT_DIR/swnet)
#   env: DOTNET (default dotnet), GAME_DLL_DIR: a folder holding a real game's Steamworks.NET.dll (the owner's depot
#        copy): when set, the composed launch folder is also built from it and checked (never copied into the repo)
#
# Two launch folders are composed with tools/direct/engine/compose.py from a synthetic "game" whose Steamworks.NET.dll
# is the public Windows-x64 build (the stand-in for the Windows depot's copy):
#   before: as D1's composer did (the depot's assembly, shim as libsteam_api64.so)   -> must show the bug
#   after:  --managed <Linux build> + shim as libsteam_api.so                        -> must be clean
# Exit 0 only if "before" fails the layout and delivery checks AND "after" passes both (so the test has teeth).
set -eu
out=$(cd "$1" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../../../.." && pwd)
dotnet=${DOTNET:-dotnet}
sw=${2:-$out/swnet}
[ -f "$sw/linux-x64/Steamworks.NET.dll" ] || sh "$here/../fetch-steamworks-net.sh" "$sw"
sw=$(cd "$sw" && pwd)
work=$(mktemp -d "${LANNER_TEST_TMP:-${XDG_RUNTIME_DIR:-/tmp}}/lpk.XXXXXX")
trap 'rm -rf "$work"' EXIT
case $(uname -m) in aarch64|arm64) machine=arm64 ;; *) machine=x64 ;; esac
fail=0
say() { printf '%s\n' "$*"; }
need() { if "$@"; then :; else fail=1; fi; }

say "== build the managed tools"
$dotnet build "$here/managed/packtest.csproj" -c Release -o "$out/managed/packtest" -v q --nologo 2>&1 | grep -E "error|Warn|Elapsed" || true
(cd "$here/managed/asmdump" && $dotnet build -c Release -o "$out/managed/asmdump" -v q --nologo 2>&1 | grep -E "error|Elapsed" || true)
"$out/host/steam-layout" --json > "$out/layout.json"
say "layout reference: $(python3 -c "import json;d=json.load(open('$out/layout.json'));print(len(d),'structs,',sum(1 for x in d if x['id']),'callbacks')") from the C++ headers (steam-layout --json)"

say "== compose two launch folders"
game="$work/game"; mkdir -p "$game/data_sts2_windows_x86_64" "$work/kit"
cp "$out/managed/packtest/packtest.dll" "$game/data_sts2_windows_x86_64/sts2.dll"
cp "$sw/windows-x64/Steamworks.NET.dll" "$game/data_sts2_windows_x86_64/Steamworks.NET.dll"
echo kit > "$work/kit/kit.txt"
: > "$game/Game.pck"
python3 "$repo/tools/direct/engine/compose.py" --game-dir "$game" --kit "$work/kit" --out "$work/before" --machine "$machine" \
    --native "$out/host/libsteam_api.so:libsteam_api64.so" | sed 's/^/before: /'
python3 "$repo/tools/direct/engine/compose.py" --game-dir "$game" --kit "$work/kit" --out "$work/after" --machine "$machine" \
    --managed "$sw/linux-x64/Steamworks.NET.dll" --native "$out/host/libsteam_api.so:libsteam_api.so" | sed 's/^/after:  /'
python3 "$repo/tools/direct/engine/compose.py" --game-dir "$game" --kit "$work/kit" --out "$work/misnamed" --machine "$machine" \
    --managed "$sw/linux-x64/Steamworks.NET.dll" --native "$out/host/libsteam_api.so:libsteam_api64.so" >/dev/null
if python3 "$repo/tools/direct/engine/compose.py" --game-dir "$game" --kit "$work/kit" --out "$work/typo" --machine "$machine" \
    --managed "$sw/linux-x64/Steamworks.NETT.dll" >/dev/null 2>&1; then
    say "FAIL compose accepted --managed for an assembly the game does not have"; fail=1
else
    say "ok   compose refuses --managed for an assembly the game does not have"
fi

dump() { $dotnet "$out/managed/asmdump/asmdump.dll" dump "$1/Steamworks.NET.dll" | grep -E "^(pinvoke   steam_api|ClassLayout Pack=(4|8))" | tr '\n' ';'; echo; }
say "== metadata of the composed assemblies (asmdump)"
b=$(dump "$work/before"); a=$(dump "$work/after")
say "before: $b"; say "after:  $a"
case $b in *"Pack=8: 213"*"steam_api64"*|*"steam_api64"*"Pack=8: 213"*) say "ok   before: 213 types packed to 8, binds steam_api64" ;; *) say "FAIL before is not the Windows build"; fail=1 ;; esac
case $a in *"Pack=8"*) say "FAIL after still has types packed to 8"; fail=1 ;; *"Pack=4: 229 types"*) say "ok   after: all 229 packed types use 4 bytes, binds steam_api (no pack 8)" ;; *) say "FAIL after: unexpected packing"; fail=1 ;; esac
mvid() { $dotnet "$out/managed/asmdump/asmdump.dll" dump "$1" | grep '^mvid' | cut -d' ' -f1-7; }
[ "$(mvid "$work/after/Steamworks.NET.dll")" = "$(mvid "$sw/linux-x64/Steamworks.NET.dll")" ] && say "ok   after: the composed Steamworks.NET.dll is the Linux build (same MVID; only the PE machine field may be relabelled)" || { say "FAIL composed dll is not the Linux build"; fail=1; }

pt="$dotnet $out/managed/packtest/packtest.dll"
say "== library name the assembly binds vs the shim the folder carries (the host's P/Invoke probing)"
run() {  # label, expected exit (0/1), command...: prints the output indented, returns 0 if the exit code was the expected one
    label=$1 want=$2; shift 2
    rc=0; o=$("$@" 2>&1) || rc=$?
    printf '%s\n' "$o" | grep -v '^lanner-steam' | sed "s/^/$label: /"
    [ "$rc" = "$want" ]
}
run before 0 $pt info --dir "$work/before" && say "ok   before: the Windows build finds libsteam_api64.so" || { say "FAIL before"; fail=1; }
run after 0 $pt info --dir "$work/after" && say "ok   after: the Linux build finds libsteam_api.so" || { say "FAIL after"; fail=1; }
run misnamed 1 $pt info --dir "$work/misnamed" && say "ok   Linux assembly + shim named libsteam_api64.so is flagged (the name must follow the assembly)" || { say "FAIL a Linux assembly with libsteam_api64.so was not flagged"; fail=1; }

say "== layout: managed Marshal size/offsets vs the C++ headers"
run before 1 $pt layout --dir "$work/before" --layout "$out/layout.json" && say "ok   before: differs from Valve's Linux layout, as the bug predicts" || { say "FAIL before: expected the Windows build to differ from Valve's Linux layout"; fail=1; }
run after 0 $pt layout --dir "$work/after" --layout "$out/layout.json" && say "ok   after: every callback struct and field matches" || { say "FAIL after"; fail=1; }

deliver() {  # folder label: returns the exit code of packtest deliver (0 clean, 1 misread, 2 could not run)
    d=$(mktemp -d "${XDG_RUNTIME_DIR:-/tmp}/lpd.XXXXXX")
    LANNER_MOCK_CONTROL="$d/control" SteamAppId=480 "$out/host/lanner-steam-proxy" --socket "$d/s" --lib "$out/host/libsteam_api_mock.so" --wait-ms 60000 2>"$d/proxy.log" &
    pp=$!
    i=0; while [ ! -S "$d/s" ] && [ $i -lt 100 ]; do sleep 0.1; i=$((i+1)); done
    rc=0
    # every callback struct is delivered here, GameOverlayActivated_t too, which the shim keeps from a game by default
    # (docs/direct/input-2.md): this test is about layouts, so it asks for that one to be passed on
    LANNER_STEAM_SOCKET="$d/s" LANNER_STEAM_OVERLAY_NOTICES=pass $pt deliver --dir "$1" --layout "$out/layout.json" --control "$d/control" > "$d/out.txt" 2>&1 || rc=$?
    grep -v '^lanner-steam' "$d/out.txt" | sed "s/^/$2: /"
    wait $pp 2>/dev/null || true
    [ "$rc" != 2 ] || { tail -5 "$d/proxy.log"; }
    command rm -rf "$d"
    return $rc
}
say "== delivery: the library posts every callback, Callback<T> reads it back"
rc=0; deliver "$work/before" before || rc=$?
[ $rc = 1 ] && say "ok   before: callbacks are misread, as the bug predicts" || { say "FAIL before: expected misread callbacks (exit 1), got exit $rc"; fail=1; }
if deliver "$work/after" after; then say "ok   after: every callback field read back right through shim, socket and proxy"; else say "FAIL after"; fail=1; fi

if [ -n "${GAME_DLL_DIR:-}" ] && [ -f "$GAME_DLL_DIR/Steamworks.NET.dll" ]; then
    say "== the owner's installed copy (read only, not copied anywhere): can the Linux build replace it?"
    for f in "$GAME_DLL_DIR"/sts2.dll; do
        $dotnet "$out/managed/asmdump/asmdump.dll" refs "$f" Steamworks.NET "$sw/linux-x64/Steamworks.NET.dll" || fail=1
    done
    $dotnet "$out/managed/asmdump/asmdump.dll" diff "$GAME_DLL_DIR/Steamworks.NET.dll" "$sw/linux-x64/Steamworks.NET.dll" | tail -4
    # the game's own Steam code, JIT-compiled against the folder the composer would build (the game's managed files with the
    # Linux Steamworks.NET.dll swapped in): every reference must bind (CoreCLR here; Mono on the phone is the lab's check)
    (cd "$here/managed/bindprobe" && $dotnet build -c Release -o "$out/managed/bindprobe" -v q --nologo 2>&1 | grep -E "error" || true)
    mkdir -p "$work/swap"; for f in "$GAME_DLL_DIR"/*.dll; do ln -sf "$f" "$work/swap/"; done
    command rm -f "$work/swap/Steamworks.NET.dll"; cp "$sw/linux-x64/Steamworks.NET.dll" "$work/swap/"
    run bindprobe 0 $dotnet "$out/managed/bindprobe/bindprobe.dll" "$work/swap" && say "ok   the game's Steam code binds to the Linux Steamworks.NET.dll (referenced as 1.0.0.0, found as 2024.8.0.0)" || { say "FAIL bindprobe"; fail=1; }
    # and the game's own assembly (the Linux depot's: 4-byte packing, binds steam_api) through the same shim, as a control
    # that the shim carries what the game's real binding reads; the Windows depot's copy cannot be tested here
    if [ "$($dotnet "$out/managed/asmdump/asmdump.dll" dump "$GAME_DLL_DIR/Steamworks.NET.dll" | grep -c 'Pack=8')" = 0 ]; then
        mkdir -p "$work/owner"; cp "$GAME_DLL_DIR/Steamworks.NET.dll" "$work/owner/"; cp "$out/host/libsteam_api.so" "$work/owner/libsteam_api.so"
        run owner 0 $pt layout --dir "$work/owner" --layout "$out/layout.json" && say "ok   owner: the game's own Linux assembly matches the C++ layout" || { say "FAIL owner layout"; fail=1; }
        rc=0; deliver "$work/owner" owner || rc=$?
        [ $rc = 0 ] && say "ok   owner: the game's own assembly reads every callback back right through the shim" || { say "FAIL owner delivery (exit $rc)"; fail=1; }
    fi
fi
[ $fail = 0 ] && say "packing: all checks passed" || say "packing: FAILED"
exit $fail
